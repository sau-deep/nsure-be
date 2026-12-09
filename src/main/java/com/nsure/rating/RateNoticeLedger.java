package com.nsure.rating;

import com.nsure.controls.ControlKey;
import com.nsure.controls.ControlService;
import com.nsure.security.domain.AppUser;
import com.nsure.security.service.PlatformSecurityContext;
import jakarta.persistence.EntityManager;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import org.springframework.stereotype.Component;

/**
 * NS-10 / NS-11: what a version's approval rests on and who may do what with it. The content hash identifies a
 * version's exact rates; a notice or a notice exception counts only for the rates it was recorded against. The same
 * rules answer the screen (permitted and blocked actions for the signed-in user) and the services that enforce them.
 */
@Component
public class RateNoticeLedger {

    private final EntityManager em;
    private final ControlService controls;
    private final PlatformSecurityContext security;

    public RateNoticeLedger(EntityManager em, ControlService controls, PlatformSecurityContext security) {
        this.em = em;
        this.controls = controls;
        this.security = security;
    }

    /** SHA-256 over the sorted rows (life type, ages, cover, premium): equal for equal rates, whatever the order. */
    public static String contentHash(List<RateTableItem> items) {
        TreeSet<String> rows = new TreeSet<>();
        for (RateTableItem item : items) {
            rows.add(item.getLifeType().getId() + "|" + item.getAgeFrom() + "|" + item.getAgeTo() + "|"
                    + item.getCoverAmount().setScale(2, RoundingMode.HALF_UP).toPlainString() + "|"
                    + item.getMonthlyPremium().setScale(2, RoundingMode.HALF_UP).toPlainString());
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(String.join("\n", rows).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** The re-rate notice period in days, from the approved operational control. */
    public int noticeDays() {
        return controls.valueOf(ControlKey.RATE_NOTICE_DAYS.key()).intValue();
    }

    /** How many days after its issue date a notice may still be recorded. */
    public int recordWindowDays() {
        return controls.valueOf(ControlKey.RATE_NOTICE_RECORD_DAYS.key()).intValue();
    }

    /** The business date (insurer's calendar) on which the version's rates were last written. */
    public static LocalDate contentDate(RateTableVersion version) {
        java.time.LocalDateTime at = version.getContentAt();
        return at == null ? version.getValidFrom() : com.nsure.common.BusinessTime.toLocal(at).toLocalDate();
    }

    public Optional<RateNotice> notice(RateTableVersion version, String hash) {
        return em.createQuery("select n from RateNotice n where n.version = :v and n.contentHash = :h", RateNotice.class)
                .setParameter("v", version).setParameter("h", hash).getResultStream().findFirst();
    }

    public List<RateNoticeException> exceptions(RateTableVersion version) {
        return em.createQuery("select e from RateNoticeException e where e.version = :v order by e.id desc",
                RateNoticeException.class).setParameter("v", version).getResultList();
    }

    /** The latest exception for these exact rates that is still requested or was approved. */
    public Optional<RateNoticeException> liveException(RateTableVersion version, String hash) {
        return exceptions(version).stream().filter(e -> e.getContentHash().equals(hash))
                .filter(e -> !RateNoticeException.REJECTED.equals(e.getStatus())).findFirst();
    }

    public Optional<RateNoticeException> approvedException(RateTableVersion version, String hash) {
        return liveException(version, hash).filter(e -> RateNoticeException.APPROVED.equals(e.getStatus()));
    }

    /** The earliest date the version may take effect, or null when it cannot be approved yet (no notice). */
    public LocalDate earliestEffective(boolean reRate, Optional<RateNotice> notice, boolean exception, LocalDate today) {
        if (!reRate || exception) {
            return today;
        }
        if (notice.isEmpty()) {
            return null;
        }
        LocalDate due = notice.get().getIssuedOn().plusDays(noticeDays());
        return due.isAfter(today) ? due : today;
    }

    /** True when {@code user} wrote or submitted the version (four-eyes, E-24, NS-11). */
    public static boolean authored(AppUser user, RateTableVersion version) {
        return user != null && (user.getUsername().equalsIgnoreCase(nz(version.getCreatedBy()))
                || user.getUsername().equalsIgnoreCase(nz(version.getSubmittedBy())));
    }

    public boolean fourEyes() {
        return controls.isEnabled(ControlKey.RATE_FOUR_EYES.key());
    }

    /** NS-04 style: the version actions the signed-in user may take, and why the others are blocked. */
    public Actions actions(RateTableVersion version, List<RateTableItem> items, boolean reRate, List<String> gaps) {
        AppUser user = security.getAuthenticatedUserIfPresent();
        List<String> permitted = new ArrayList<>();
        Map<String, String> blocked = new LinkedHashMap<>();
        if (user == null) {
            return new Actions(permitted, blocked);
        }
        String status = version.getStatus();
        boolean write = user.hasPermissionTo("UPDATE_RATE_TABLE");
        boolean publish = user.hasPermissionTo("PUBLISH_RATE_TABLE");
        String hash = contentHash(items);
        Optional<RateNotice> notice = reRate ? notice(version, hash) : Optional.empty();
        Optional<RateNoticeException> exception = reRate ? liveException(version, hash) : Optional.empty();
        boolean draft = version.isEditable();
        boolean pending = RateTableVersion.PENDING_APPROVAL.equals(status);

        if (draft) {
            gate(permitted, blocked, "edit", write ? null : "Needs rate.write.");
            gate(permitted, blocked, "submit", !write ? "Needs rate.write."
                    : items.isEmpty() ? "The draft has no rates." : null);
        }
        if (reRate && (draft || pending)) {
            gate(permitted, blocked, "recordNotice", !write ? "Needs rate.write."
                    : notice.isPresent() ? "Notice " + notice.get().getEvidenceRef() + " is recorded for these rates."
                    : null);
        }
        if (reRate && pending) {
            gate(permitted, blocked, "requestNoticeException", !(write || publish) ? "Needs rate.write or rate.publish."
                    : exception.isPresent() ? "An exception is already " + exception.get().getStatus().toLowerCase()
                            + " for these rates."
                    : null);
            exception.filter(e -> RateNoticeException.REQUESTED.equals(e.getStatus())).ifPresent(e ->
                    gate(permitted, blocked, "decideNoticeException",
                            !user.hasPermissionTo("APPROVE_RATE_NOTICE_EXCEPTION") ? "Compliance decides notice exceptions."
                            : user.getUsername().equalsIgnoreCase(e.getRequestedBy()) ? "You requested this exception."
                            : authored(user, version) ? "You authored or submitted this rate version."
                            : null));
        }
        if (pending) {
            boolean exceptionApproved = exception.filter(e -> RateNoticeException.APPROVED.equals(e.getStatus())).isPresent();
            String approve = !publish ? "Needs rate.publish."
                    : fourEyes() && authored(user, version) && !user.hasPermissionTo("PUBLISH_OWN_RATE_TABLE")
                            ? "You authored or submitted this rate version, so a second approver must action it."
                    : !gaps.isEmpty() ? "The rates have gaps: " + gaps.get(0)
                    : reRate && notice.isEmpty() && !exceptionApproved
                            ? "Record the written notice to policyholders, or have an exception approved, first."
                    : exception.filter(e -> RateNoticeException.APPROVED.equals(e.getStatus())
                            && user.getUsername().equalsIgnoreCase(e.getDecidedBy())).isPresent()
                            ? "You approved the notice exception, so someone else approves the version."
                    : null;
            gate(permitted, blocked, "approve", approve);
            gate(permitted, blocked, "reject", publish ? null : "Needs rate.publish.");
        }
        if (RateTableVersion.SCHEDULED.equals(status)) {
            gate(permitted, blocked, "cancel", publish ? null : "Needs rate.publish.");
        }
        return new Actions(permitted, blocked);
    }

    private static void gate(List<String> permitted, Map<String, String> blocked, String action, String reason) {
        if (reason == null) {
            permitted.add(action);
        } else {
            blocked.put(action, reason);
        }
    }

    private static String nz(String value) {
        return value == null ? "" : value;
    }

    public record Actions(List<String> permitted, Map<String, String> blocked) {
    }
}
