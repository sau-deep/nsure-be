package com.nsure.servicing;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsure.audit.evidence.EvidenceChain;
import com.nsure.common.BusinessTime;
import com.nsure.common.Money;
import com.nsure.common.exception.ConflictException;
import com.nsure.common.exception.NotFoundException;
import com.nsure.integration.Events;
import com.nsure.integration.Outbox;
import com.nsure.portfolio.InsurancePolicy;
import com.nsure.portfolio.PolicyWorkflow;
import com.nsure.portfolio.ReferenceNumbers;
import com.nsure.portfolio.WorkflowHistory;
import com.nsure.security.domain.AppUser;
import com.nsure.security.exception.NoAuthorizationException;
import com.nsure.security.service.PlatformSecurityContext;
import com.nsure.servicing.ServicingRecords.PolicyRenewal;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Nsure 08 (NS-27): individual term policies renew or mature at the end of their term.
 *
 * <p>The daily due-work run proposes a renewal for each in-force policy on a renewable product whose term ends within
 * the product's lead time (one per policy and term end), priced at the ages on the renewal date with the underwriting
 * loading kept, and sends a reminder. Staff record the policyholder's acceptance with its evidence; that consent
 * expires. A second person approves. On the renewal date the run extends the cover, only if the renewal is approved,
 * the consent is still valid on that date and the price is still the one approved; otherwise nothing changes and the
 * item goes to the exception queue. A term that is not renewed ends at its date (maturity or expiry); the policy's
 * earlier term and its claims stay on record.
 */
@Service
public class PolicyRenewalService {

    static final String PROPOSED = "PROPOSED";
    static final String ACCEPTED = "ACCEPTED";
    static final String APPROVED = "APPROVED";
    static final String APPLIED = "APPLIED";
    static final String DECLINED = "DECLINED";
    static final String NOT_RENEWABLE = "NOT_RENEWABLE";
    static final String CONSENT_EXPIRED = "CONSENT_EXPIRED";
    static final String LAPSED = "LAPSED";

    private final EntityManager em;
    private final PlatformSecurityContext security;
    private final ServicingService servicing;
    private final PolicyWorkflow workflow;
    private final ReferenceNumbers numbers;
    private final Outbox outbox;
    private final EvidenceChain audit;
    private final WorkflowHistory history;
    private final int consentValidDays;

    public PolicyRenewalService(EntityManager em, PlatformSecurityContext security, ServicingService servicing,
            PolicyWorkflow workflow, ReferenceNumbers numbers, Outbox outbox, EvidenceChain audit,
            WorkflowHistory history, @Value("${nsure.servicing.renewal.consent-valid-days:90}") int consentValidDays) {
        this.em = em;
        this.security = security;
        this.servicing = servicing;
        this.workflow = workflow;
        this.numbers = numbers;
        this.outbox = outbox;
        this.audit = audit;
        this.history = history;
        this.consentValidDays = consentValidDays;
    }

    // ── candidates and proposals (run by the due-work runner) ──────────────────────────────────────

    /** {policyRef, termEnd} of in-force policies whose term ends within their product's renewal lead time. */
    @Transactional(readOnly = true)
    public List<Object[]> candidates(LocalDate today) {
        return em.createQuery("select p.ref, p.coverEndDate, p.product from InsurancePolicy p"
                        + " where p.coverEndDate is not null and p.coverEndDate >= :today and p.status in :live"
                        + " order by p.coverEndDate, p.ref", Object[].class)
                .setParameter("today", today).setParameter("live", PolicyWorkflow.IN_FORCE).getResultList().stream()
                .filter(row -> {
                    int lead = servicing.renewalLeadDays((String) row[2]);
                    return lead >= 0 && !((LocalDate) row[1]).isAfter(today.plusDays(lead));
                })
                .filter(row -> em.createQuery("select count(r) from PolicyRenewal r where r.policyRef = :ref"
                                + " and r.termEnd = :end", Long.class)
                        .setParameter("ref", row[0]).setParameter("end", row[1]).getSingleResult() == 0)
                .map(row -> new Object[] {row[0], row[1]})
                .toList();
    }

    /**
     * Proposes the renewal of one policy's term (in the caller's transaction, under the policy lock). A second call for
     * the same policy and term end does nothing. A policy that cannot renew gets a NOT_RENEWABLE record saying why.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public String propose(String policyRef, LocalDate termEnd, String actor) {
        InsurancePolicy policy = workflow.policy(policyRef);
        em.lock(policy, LockModeType.PESSIMISTIC_WRITE);
        PolicyRenewal existing = find(policyRef, termEnd);
        if (existing != null) {
            return existing.ref + " already proposed";
        }
        if (!PolicyWorkflow.IN_FORCE.contains(policy.getStatus()) || !termEnd.equals(policy.getCoverEndDate())) {
            return policyRef + " is no longer a renewal candidate for " + termEnd;
        }
        ServicingService.RenewalTerms terms = servicing.renewalTerms(policy, termEnd);
        PolicyRenewal r = new PolicyRenewal();
        r.ref = numbers.next("REN-", 6, () -> 0);
        r.policyRef = policyRef;
        r.termEnd = termEnd;
        r.effectiveDate = termEnd.plusDays(1);
        r.termYears = terms.termYears();
        r.newCoverEnd = terms.endOn() == null ? termEnd : terms.endOn();
        r.sumAssured = policy.getAmount();
        r.oldPremium = policy.getPremium();
        r.proposedPremium = terms.premium();
        r.loadingPercent = terms.loadingPercent();
        r.rateTableVersion = terms.rateTableVersion();
        r.basis = clip(terms.basis(), 1000);
        r.status = terms.endOn() == null ? NOT_RENEWABLE : PROPOSED;
        r.createdBy = actor;
        r.createdAt = LocalDateTime.now();
        em.persist(r);
        if (PROPOSED.equals(r.status)) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("policyRef", policyRef);
            data.put("customerName", policy.getCustomerName());
            data.put("renewalRef", r.ref);
            data.put("termEnd", termEnd.toString());
            data.put("effectiveDate", r.effectiveDate.toString());
            data.put("currentPremium", r.oldPremium);
            data.put("proposedPremium", r.proposedPremium);
            outbox.publish(Events.POLICY_RENEWAL_DUE, policyRef, data, actor);
        }
        history.record(WorkflowHistory.POLICY, policyRef, policy.getCustomerName(),
                PROPOSED.equals(r.status) ? "Renewal proposed" : "Not renewable", policy.getStatus(),
                policy.getStatus(), r.ref + " · " + r.basis, actor);
        return r.ref + (PROPOSED.equals(r.status) ? " proposed for " : " not renewable: ") + policyRef;
    }

    // ── staff steps ─────────────────────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<ServicingViews.RenewalView> renewals(String status, String policyRef) {
        user("READ_SERVICING");
        return em.createQuery("select r from PolicyRenewal r order by r.effectiveDate, r.id", PolicyRenewal.class)
                .getResultList().stream()
                .filter(r -> status == null || status.isBlank() || status.equalsIgnoreCase(r.status))
                .filter(r -> policyRef == null || policyRef.isBlank() || policyRef.equals(r.policyRef))
                .map(this::view).toList();
    }

    /**
     * {consentEvidence, consentGivenOn?}: the policyholder accepted the renewal terms. The consent is valid for
     * {@code nsure.servicing.renewal.consent-valid-days} from the day it was given.
     */
    @Transactional
    public ServicingViews.RenewalView accept(String ref, JsonNode body) {
        AppUser user = user("MANAGE_SERVICING");
        PolicyRenewal r = locked(ref);
        if (!PROPOSED.equals(r.status)) {
            throw new ConflictException(ref + " is " + label(r.status) + "; only a proposed renewal can be accepted.");
        }
        String evidence = text(body, "consentEvidence");
        if (evidence == null || evidence.length() < 5) {
            throw new IllegalArgumentException("Record how the policyholder accepted the renewal (for example the"
                    + " signed form or call reference).");
        }
        LocalDate today = BusinessTime.today();
        LocalDate given = today;
        if (text(body, "consentGivenOn") != null) {
            try {
                given = LocalDate.parse(text(body, "consentGivenOn"));
            } catch (DateTimeParseException ex) {
                throw new IllegalArgumentException("The consent date must be a valid date (yyyy-mm-dd).");
            }
        }
        if (given.isAfter(today)) {
            throw new IllegalArgumentException("The consent date cannot be in the future.");
        }
        if (given.isAfter(r.effectiveDate)) {
            throw new IllegalArgumentException("Consent must be given before the renewal date of " + r.effectiveDate + ".");
        }
        LocalDate expires = given.plusDays(consentValidDays);
        if (expires.isBefore(r.effectiveDate)) {
            throw new IllegalArgumentException("Consent given on " + given + " expires on " + expires
                    + ", before the renewal date of " + r.effectiveDate + ". Record a newer consent.");
        }
        r.consentGivenAt = given.atStartOfDay();
        r.consentExpiresOn = expires;
        r.consentEvidence = clip(evidence, 300);
        r.consentRecordedBy = user.getUsername();
        r.status = ACCEPTED;
        audit.record(user.getUsername(), "Renewal accepted by policyholder", "Policy", r.policyRef,
                ref + ": " + r.consentEvidence);
        return view(r);
    }

    /** {approve, note}: a second person, not the one who recorded the consent, approves or declines the renewal. */
    @Transactional
    public ServicingViews.RenewalView decide(String ref, JsonNode body) {
        AppUser user = user("APPROVE_ENDORSEMENT");
        PolicyRenewal r = locked(ref);
        if (!ACCEPTED.equals(r.status)) {
            throw new ConflictException(ref + " is " + label(r.status) + "; a renewal is decided after the"
                    + " policyholder accepts it.");
        }
        if (user.getUsername().equalsIgnoreCase(r.consentRecordedBy)) {
            throw new NoAuthorizationException("You recorded the acceptance of " + ref + ", so someone else must"
                    + " decide it.");
        }
        String note = text(body, "note");
        if (note == null || note.length() < 5) {
            throw new IllegalArgumentException("Give a note for the decision.");
        }
        r.decidedBy = user.getUsername();
        r.decidedAt = LocalDateTime.now();
        r.decisionNote = clip(note, 500);
        if (body.path("approve").asBoolean(false)) {
            if (r.consentExpiresOn == null || r.consentExpiresOn.isBefore(r.effectiveDate)) {
                throw new ConflictException("The policyholder's consent to " + ref + " expires before the renewal date;"
                        + " record a newer consent first.");
            }
            r.status = APPROVED;
            audit.record(user.getUsername(), "Renewal approved", "Policy", r.policyRef, ref + " applies on "
                    + r.effectiveDate + ": " + note);
        } else {
            r.status = DECLINED;
            audit.record(user.getUsername(), "Renewal declined", "Policy", r.policyRef, ref + ": " + note);
        }
        return view(r);
    }

    // ── applying on the renewal date (run by the due-work runner) ──────────────────────────────────

    /** Approved renewals whose date has come. */
    @Transactional(readOnly = true)
    public List<String> dueApprovals(LocalDate today) {
        return em.createQuery("select r.ref from PolicyRenewal r where r.status = :s and r.effectiveDate <= :today"
                + " order by r.effectiveDate, r.id", String.class)
                .setParameter("s", APPROVED).setParameter("today", today).getResultList();
    }

    /** What applying a renewal did: applied, or refused for a reason a person must look at (nothing changed). */
    public record Outcome(boolean applied, String message) {
    }

    /**
     * Applies an approved renewal on its date, in the caller's transaction, under the policy lock. Refused (and marked)
     * when the consent is missing or has expired by the renewal date, the policy is no longer in force on that term,
     * or the price would now differ from the one approved: a renewal never changes the rate silently.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Outcome apply(String ref, String actor) {
        PolicyRenewal r = byRef(ref);
        InsurancePolicy policy = workflow.policy(r.policyRef);
        em.lock(policy, LockModeType.PESSIMISTIC_WRITE);
        em.refresh(r, LockModeType.PESSIMISTIC_WRITE);
        if (!APPROVED.equals(r.status)) {
            return new Outcome(false, ref + " is " + label(r.status) + "; nothing to do");
        }
        if (r.effectiveDate.isAfter(BusinessTime.today())) {
            return new Outcome(false, ref + " is not due until " + r.effectiveDate);
        }
        if (r.consentGivenAt == null || r.consentExpiresOn == null || r.consentExpiresOn.isBefore(r.effectiveDate)) {
            r.status = CONSENT_EXPIRED;
            r.outcomeNote = "Not renewed: the policyholder's consent " + (r.consentExpiresOn == null ? "is missing"
                    : "expired on " + r.consentExpiresOn) + ", before the renewal date of " + r.effectiveDate + ".";
            return new Outcome(false, r.outcomeNote);
        }
        if (!PolicyWorkflow.IN_FORCE.contains(policy.getStatus()) || !r.termEnd.equals(policy.getCoverEndDate())) {
            throw new ConflictException(ref + ": " + policy.getRef() + " is " + policy.getStatus() + " with cover to "
                    + policy.getCoverEndDate() + ", not the term ending " + r.termEnd + " that was approved.");
        }
        ServicingService.RenewalTerms now = servicing.renewalTerms(policy, r.termEnd);
        if (now.endOn() == null || now.premium().compareTo(r.proposedPremium) != 0) {
            throw new ConflictException(ref + " was approved at " + Money.text(r.proposedPremium) + " but would now be "
                    + Money.text(now.premium()) + "; it was not applied. Decline it and propose it again.");
        }
        java.math.BigDecimal before = policy.getPremium();
        LocalDate previousEnd = policy.getCoverEndDate();
        policy.setCoverEndDate(r.newCoverEnd);
        policy.setTermYears(r.termYears);
        policy.setPremium(r.proposedPremium);
        if (r.rateTableVersion != null && !r.rateTableVersion.startsWith("Flat premium")) {
            policy.setRateTableVersion(r.rateTableVersion);
        }
        r.status = APPLIED;
        r.appliedAt = LocalDateTime.now();
        r.outcomeNote = "Renewed from " + r.effectiveDate + " to " + r.newCoverEnd + "; the term to " + previousEnd
                + " and its claims stay on record.";
        history.record(WorkflowHistory.POLICY, policy.getRef(), policy.getCustomerName(), "Renewed",
                policy.getStatus(), policy.getStatus(), ref + " · cover to " + r.newCoverEnd
                        + (before.compareTo(r.proposedPremium) == 0 ? ""
                                : " · premium " + Money.text(before) + " to " + Money.text(r.proposedPremium)),
                actor, r.effectiveDate);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("policyRef", policy.getRef());
        data.put("customerName", policy.getCustomerName());
        data.put("renewalRef", ref);
        data.put("effectiveDate", r.effectiveDate.toString());
        data.put("coverEndDate", r.newCoverEnd.toString());
        data.put("oldPremium", before);
        data.put("premium", r.proposedPremium);
        outbox.publish(Events.POLICY_RENEWED, policy.getRef(), data, actor);
        audit.record(actor, "Renewal applied", "Policy", policy.getRef(), ref + " from " + r.effectiveDate);
        return new Outcome(true, ref + " renewed " + policy.getRef() + " to " + r.newCoverEnd);
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

    private PolicyRenewal find(String policyRef, LocalDate termEnd) {
        return em.createQuery("select r from PolicyRenewal r where r.policyRef = :ref and r.termEnd = :end",
                        PolicyRenewal.class)
                .setParameter("ref", policyRef).setParameter("end", termEnd).getResultStream().findFirst().orElse(null);
    }

    private PolicyRenewal byRef(String ref) {
        return em.createQuery("select r from PolicyRenewal r where r.ref = :ref", PolicyRenewal.class)
                .setParameter("ref", ref).getResultStream().findFirst()
                .orElseThrow(() -> new NotFoundException("Renewal " + ref + " not found"));
    }

    private PolicyRenewal locked(String ref) {
        PolicyRenewal r = byRef(ref);
        em.lock(r, LockModeType.PESSIMISTIC_WRITE);
        return r;
    }

    private ServicingViews.RenewalView view(PolicyRenewal r) {
        InsurancePolicy p = workflow.policy(r.policyRef);
        return new ServicingViews.RenewalView(r.ref, r.policyRef, p.getCustomerName(), p.getProduct(), p.getTier(),
                r.termEnd, r.effectiveDate, r.termYears, r.newCoverEnd, r.sumAssured, r.oldPremium, r.proposedPremium,
                r.loadingPercent, r.rateTableVersion, r.basis, r.status, r.consentGivenAt, r.consentExpiresOn,
                r.consentEvidence, r.consentRecordedBy, r.decidedBy, r.decidedAt, r.decisionNote, r.appliedAt,
                r.outcomeNote);
    }

    private AppUser user(String permission) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo(permission);
        return user;
    }

    private static String label(String status) {
        return status.toLowerCase(Locale.ROOT).replace('_', ' ');
    }

    private static String text(JsonNode body, String field) {
        if (body == null || !body.hasNonNull(field)) {
            return null;
        }
        String value = body.get(field).asText().trim();
        return value.isEmpty() ? null : value;
    }

    private static String clip(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
