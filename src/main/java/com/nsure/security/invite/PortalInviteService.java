package com.nsure.security.invite;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsure.audit.evidence.EvidenceChain;
import com.nsure.common.exception.ConflictException;
import com.nsure.common.exception.NotFoundException;
import com.nsure.communication.CommunicationService;
import com.nsure.portfolio.CustomerAccount;
import com.nsure.security.domain.AppUser;
import com.nsure.security.domain.Role;
import com.nsure.security.otp.OneTimeCodes;
import com.nsure.security.repository.AppUserRepository;
import com.nsure.security.repository.RoleRepository;
import com.nsure.security.service.PlatformSecurityContext;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Customer portal access without a staff-chosen password (NS-15).
 *
 * <p>Staff who add a customer with a sign-in username create the login <b>disabled</b>, with a random password nobody
 * knows. The customer is sent a single-use invitation link (through the normal message queue) and chooses their own
 * password with it; only then can the login sign in. The token is 32 random bytes, kept only as its SHA-256 hash,
 * valid for {@code nsure.portal.invite-ttl-hours}. Sending a new invite revokes the earlier one. Using an invite takes
 * a row lock, so a link works exactly once, and every other open invite for the login is revoked. Expired invites are
 * revoked and their links removed from the message log on {@code nsure.portal.invite-cleanup-cron}.
 *
 * <p>In a dev or demo installation (never with {@code prod}), where no message leaves the building, the link is also
 * returned to the screen, as the one-time demo code is ({@link OneTimeCodes#demoCodeIn}).
 */
@Service
public class PortalInviteService {

    public static final String INVITED = "INVITED";
    public static final String ACTIVE = "ACTIVE";

    /** What staff see after sending an invite: where it went, never the link (except {@code demoLink} in a demo). */
    public record InviteView(String customerRef, String username, String channel, String sentTo, String messageRef,
            String messageStatus, String heldReason, LocalDateTime expiresAt, String demoLink) {
    }

    private static final String GONE = "This invitation link has expired or was already used. Ask us to send you a"
            + " new one.";

    private final EntityManager em;
    private final AppUserRepository users;
    private final RoleRepository roles;
    private final PasswordEncoder passwords;
    private final CommunicationService communications;
    private final EvidenceChain audit;
    private final PlatformSecurityContext security;
    private final Duration ttl;
    private final String portalLink;
    private final int retentionDays;
    private final boolean demoLinks;
    private final SecureRandom random = new SecureRandom();

    public PortalInviteService(EntityManager em, AppUserRepository users, RoleRepository roles,
            PasswordEncoder passwords, CommunicationService communications, EvidenceChain audit,
            PlatformSecurityContext security, Environment environment,
            @Value("${nsure.portal.invite-ttl-hours:72}") long ttlHours,
            @Value("${nsure.communications.portal-link:http://127.0.0.1:5180}") String portalLink,
            @Value("${nsure.portal.invite-retention-days:30}") int retentionDays,
            @Value("${nsure.portal.show-demo-invite-link:true}") boolean showDemoLink) {
        this.em = em;
        this.users = users;
        this.roles = roles;
        this.passwords = passwords;
        this.communications = communications;
        this.audit = audit;
        this.security = security;
        this.ttl = Duration.ofHours(ttlHours);
        this.portalLink = portalLink == null ? "" : portalLink.replaceAll("/+$", "");
        this.retentionDays = retentionDays;
        this.demoLinks = showDemoLink && OneTimeCodes.demoCodeIn(environment);
    }

    /**
     * A portal login waiting for its invite: disabled, with a random password that is never shown or kept anywhere
     * else. Returns the normalised username.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public String createInvitedLogin(String username) {
        String login = normalise(username);
        if (users.findByUsername(login).isPresent()) {
            throw new IllegalArgumentException("Username " + login + " is already in use.");
        }
        Role policyholder = roles.findByName(AppUser.PORTAL_ROLE)
                .orElseThrow(() -> new IllegalArgumentException("Policyholder role is not available."));
        AppUser user = new AppUser();
        user.setUsername(login);
        user.setPassword(passwords.encode(token()));
        user.setEnabled(false);
        user.replaceRoles(Set.of(policyholder));
        users.save(user);
        return login;
    }

    /** Sends a new invite for the customer's login, revoking any earlier open one. */
    @Transactional(propagation = Propagation.MANDATORY)
    public InviteView issue(CustomerAccount customer, String actor) {
        String username = customer.getLoginUsername();
        LocalDateTime now = LocalDateTime.now();
        revokeOpen(username, now, "Replaced by a newer invitation");
        String token = token();
        PortalInvite invite = new PortalInvite(sha256(token), username, customer.getRef(), actor, now, now.plus(ttl));
        em.persist(invite);
        String link = portalLink + "/#/activate?token=" + token;
        CommunicationService.AccountMessage sent = communications.queueAccountInvite(customer, username, link,
                invite.getExpiresAt(), actor);
        invite.sentAs(sent.messageRef());
        customer.setPortalAccess(INVITED);
        audit.record(actor, "Portal invitation sent", "Customer", customer.getRef(), username + " · "
                + sent.channel().toLowerCase(Locale.ROOT) + " " + sent.status().toLowerCase(Locale.ROOT)
                + " · expires " + invite.getExpiresAt().withNano(0));
        return new InviteView(customer.getRef(), username, sent.channel(), sent.sentTo(), sent.messageRef(),
                sent.status(), sent.reason(), invite.getExpiresAt(), demoLinks ? link : null);
    }

    /**
     * Staff send the invite again (or give an existing customer portal access with {@code {username}}). Refused once
     * the customer has set their password: they use Forgot password from then on.
     */
    @Transactional
    public InviteView resend(String customerRef, JsonNode body) {
        AppUser staff = security.authenticatedUser();
        staff.validateHasAnyPermission("CREATE_CUSTOMER", "UPDATE_CUSTOMER");
        CustomerAccount customer = em.createQuery("select c from CustomerAccount c where c.ref = :ref",
                        CustomerAccount.class)
                .setParameter("ref", customerRef == null ? "" : customerRef.trim().toUpperCase(Locale.ROOT))
                .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                .getResultStream().findFirst()
                .orElseThrow(() -> new NotFoundException("Customer " + customerRef + " not found"));
        if (customer.getLoginUsername() == null || customer.getLoginUsername().isBlank()) {
            String username = body == null || body.path("username").isMissingNode() || body.path("username").isNull()
                    ? null : body.path("username").asText();
            if (username == null || username.isBlank()) {
                throw new IllegalArgumentException(customer.getName() + " has no portal login yet: give the sign-in"
                        + " username to invite them with.");
            }
            customer.setLoginUsername(createInvitedLogin(username));
        } else {
            AppUser login = users.findByUsername(customer.getLoginUsername()).orElse(null);
            if (login != null && login.isEnabled()) {
                throw new ConflictException(customer.getName() + " has already set their portal password. If they"
                        + " forgot it, they use Forgot password on the customer sign-in.");
            }
            if (login == null || login.isStaffUser() || !INVITED.equals(customer.getPortalAccess())) {
                throw new ConflictException(customer.getName() + "'s portal login is switched off. An administrator"
                        + " must review it before an invitation can be sent.");
            }
        }
        return issue(customer, staff.getUsername());
    }

    /** Public: whether a link still works, and for which username (so the page can say whose password is set). */
    @Transactional(readOnly = true)
    public Map<String, Object> check(JsonNode body) {
        PortalInvite invite = find(text(body, "token"), false);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("username", invite.getUsername());
        out.put("expiresAt", String.valueOf(invite.getExpiresAt().withNano(0)));
        return out;
    }

    /**
     * Public: the customer chooses their password with the invite. The invite is used up, every other open invite for
     * the login is revoked, the login is switched on and the link is removed from the message log.
     */
    @Transactional
    public Map<String, Object> accept(JsonNode body) {
        String password = text(body, "password");
        if (password == null || password.length() < 8 || password.length() > 128) {
            throw new IllegalArgumentException("Choose a password of 8 to 128 characters.");
        }
        PortalInvite invite = find(text(body, "token"), true);
        AppUser user = users.findByUsername(invite.getUsername()).orElse(null);
        if (user == null || user.isStaffUser()) {
            throw new IllegalArgumentException(GONE);
        }
        LocalDateTime now = LocalDateTime.now();
        user.setPassword(passwords.encode(password));
        user.setEnabled(true);
        users.save(user);
        invite.use(now);
        revokeOpen(invite.getUsername(), now, "Account set up with another invitation");
        communications.redactAccountMessage(invite.getMessageRef(), "used");
        em.createQuery("update CustomerAccount c set c.portalAccess = :active where c.loginUsername = :login")
                .setParameter("active", ACTIVE)
                .setParameter("login", invite.getUsername())
                .executeUpdate();
        audit.record(invite.getUsername(), "Portal password set from invitation", "Customer", invite.getCustomerRef(),
                "Invitation sent by " + invite.getCreatedBy() + " on " + invite.getCreatedAt().withNano(0));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("username", invite.getUsername());
        return out;
    }

    /** The customer's invites, newest first, without any token (staff record view). */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> history(String customerRef) {
        security.authenticatedUser().validateHasPermissionTo("READ_CUSTOMER");
        LocalDateTime now = LocalDateTime.now();
        return em.createQuery("select i from PortalInvite i where i.customerRef = :ref order by i.id desc",
                        PortalInvite.class)
                .setParameter("ref", customerRef == null ? "" : customerRef.trim().toUpperCase(Locale.ROOT))
                .getResultList().stream().map(i -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("username", i.getUsername());
                    m.put("sentBy", i.getCreatedBy());
                    m.put("sentAt", String.valueOf(i.getCreatedAt().withNano(0)));
                    m.put("expiresAt", String.valueOf(i.getExpiresAt().withNano(0)));
                    m.put("status", i.getUsedAt() != null ? "USED" : i.getRevokedAt() != null ? "REVOKED"
                            : i.open(now) ? "OPEN" : "EXPIRED");
                    m.put("revokedReason", i.getRevokedReason() == null ? "" : i.getRevokedReason());
                    m.put("messageRef", i.getMessageRef() == null ? "" : i.getMessageRef());
                    return m;
                }).toList();
    }

    /**
     * Housekeeping on a schedule: an invite past its expiry is closed and its link removed from the message log;
     * closed invites older than {@code nsure.portal.invite-retention-days} are deleted. Touches nothing else.
     */
    @Scheduled(cron = "${nsure.portal.invite-cleanup-cron:0 */30 * * * *}")
    @Transactional
    public int cleanup() {
        LocalDateTime now = LocalDateTime.now();
        List<PortalInvite> expired = em.createQuery("select i from PortalInvite i where i.usedAt is null and"
                + " i.revokedAt is null and i.expiresAt <= :now", PortalInvite.class)
                .setParameter("now", now).getResultList();
        for (PortalInvite invite : expired) {
            invite.revoke(now, "Expired");
            communications.redactAccountMessage(invite.getMessageRef(), "expired");
        }
        em.createQuery("delete from PortalInvite i where i.createdAt < :cutoff and (i.usedAt is not null or"
                        + " i.revokedAt is not null)")
                .setParameter("cutoff", now.minusDays(retentionDays))
                .executeUpdate();
        return expired.size();
    }

    private void revokeOpen(String username, LocalDateTime now, String reason) {
        for (PortalInvite earlier : em.createQuery("select i from PortalInvite i where i.username = :username and"
                        + " i.usedAt is null and i.revokedAt is null", PortalInvite.class)
                .setParameter("username", username)
                .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                .getResultList()) {
            earlier.revoke(now, reason);
            communications.redactAccountMessage(earlier.getMessageRef(), "replaced");
        }
    }

    private PortalInvite find(String token, boolean lock) {
        if (token == null || token.isBlank() || token.length() > 200) {
            throw new IllegalArgumentException(GONE);
        }
        var query = em.createQuery("select i from PortalInvite i where i.tokenHash = :hash", PortalInvite.class)
                .setParameter("hash", sha256(token.trim()));
        if (lock) {
            query.setLockMode(LockModeType.PESSIMISTIC_WRITE);
        }
        PortalInvite invite = query.getResultStream().findFirst().orElse(null);
        if (invite == null || !PortalInvite.PORTAL_ACTIVATION.equals(invite.getPurpose())
                || !invite.open(LocalDateTime.now())) {
            throw new IllegalArgumentException(GONE);
        }
        return invite;
    }

    static String normalise(String username) {
        String login = username == null ? "" : username.trim().toLowerCase(Locale.ROOT);
        if (!login.matches("[a-z0-9._-]{3,100}")) {
            throw new IllegalArgumentException("Username must be 3–100 letters, numbers, dots, or hyphens.");
        }
        return login;
    }

    private String token() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String text(JsonNode body, String field) {
        if (body == null || body.get(field) == null || body.get(field).isNull()) {
            return null;
        }
        return body.get(field).asText();
    }

    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
