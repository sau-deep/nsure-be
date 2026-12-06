package com.nsure.servicing;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsure.audit.evidence.EvidenceChain;
import com.nsure.common.Money;
import com.nsure.common.exception.ConflictException;
import com.nsure.common.exception.InvalidFieldException;
import com.nsure.common.exception.NotFoundException;
import com.nsure.integration.Events;
import com.nsure.integration.Outbox;
import com.nsure.portfolio.InsurancePolicy;
import com.nsure.portfolio.PolicyWorkflow;
import com.nsure.portfolio.WorkflowHistory;
import com.nsure.security.domain.AppUser;
import com.nsure.security.exception.NoAuthorizationException;
import com.nsure.security.service.PlatformSecurityContext;
import com.nsure.servicing.ServicingRecords.BenefitEvent;
import com.nsure.servicing.ServicingRecords.Endorsement;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * NS-IL03-006: corrective events. An applied endorsement or a paid contractual benefit that was wrong is never edited
 * or deleted. Instead one person asks for a correction with the reason and someone else approves it. Approval:
 *
 * <ul>
 *   <li>Endorsement: everything it changed goes back, from the values it recorded when it was applied: the sum
 *       assured, premium and plan, the payer, owner, payment frequency or contact details, and any life, rider or
 *       beneficiary it added or ended (see ServicingService.undo). Each is restored only when nothing has changed it
 *       since. A billed pro-rata adjustment is billed back with the opposite sign, and a PolicyChanged event names the
 *       endorsement it corrects. The endorsement is marked REVERSED and stays readable. An endorsement applied before
 *       these values were recorded can only have its sum assured and premium put back; any other type is refused
 *       with a reason rather than marked reversed while the change stays.</li>
 *   <li>Benefit payment: the benefit is marked REVERSED and a reversing ContractualBenefitPaid event (negative amount)
 *       posts the opposite subledger journal, so the books reconcile to the correction.</li>
 * </ul>
 *
 * Issued documents are kept as they were; a new schedule is produced by the policy change event as for any change.
 */
@Service
public class ServicingCorrections {

    static final Set<String> TARGETS = Set.of("ENDORSEMENT", "BENEFIT_PAYMENT");

    private final JdbcTemplate jdbc;
    private final EntityManager em;
    private final PlatformSecurityContext security;
    private final EvidenceChain audit;
    private final Outbox outbox;
    private final WorkflowHistory history;
    private final PolicyWorkflow workflow;
    private final com.nsure.collections.BillingService billing;
    private final ServicingService servicing;

    public ServicingCorrections(JdbcTemplate jdbc, EntityManager em, PlatformSecurityContext security,
            EvidenceChain audit, Outbox outbox, WorkflowHistory history, PolicyWorkflow workflow,
            com.nsure.collections.BillingService billing, ServicingService servicing) {
        this.jdbc = jdbc;
        this.em = em;
        this.security = security;
        this.audit = audit;
        this.outbox = outbox;
        this.history = history;
        this.workflow = workflow;
        this.billing = billing;
        this.servicing = servicing;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> corrections(String policyRef) {
        security.authenticatedUser().validateHasPermissionTo("READ_SERVICING");
        List<Map<String, Object>> rows = policyRef == null || policyRef.isBlank()
                ? jdbc.queryForList("select * from srv_correction order by id desc")
                : jdbc.queryForList("select * from srv_correction where policy_ref = ? order by id desc", policyRef);
        return rows.stream().map(ServicingCorrections::view).toList();
    }

    /** {targetType ENDORSEMENT|BENEFIT_PAYMENT, targetRef, reason}: asks for a corrective event. */
    @Transactional
    public Map<String, Object> request(JsonNode body) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("MANAGE_SERVICING");
        String type = required(body, "targetType").toUpperCase(Locale.ROOT);
        if (!TARGETS.contains(type)) {
            throw new InvalidFieldException("targetType", "targetType must be ENDORSEMENT or BENEFIT_PAYMENT.");
        }
        String target = required(body, "targetRef");
        String reason = required(body, "reason");
        if (reason.length() < 10) {
            throw new InvalidFieldException("reason", "Say what was wrong (at least 10 characters).");
        }
        String policyRef;
        if ("ENDORSEMENT".equals(type)) {
            Endorsement e = endorsement(target);
            if (!ServicingService.APPLIED.equals(e.status)) {
                throw new ConflictException(target + " is " + e.status.toLowerCase(Locale.ROOT).replace('_', ' ')
                        + "; only an applied endorsement can be corrected.");
            }
            requireRestorable(e);
            policyRef = e.policyRef;
        } else {
            BenefitEvent b = benefit(target);
            if (!ServicingService.PAID.equals(b.status)) {
                throw new ConflictException(target + " is " + b.status.toLowerCase(Locale.ROOT)
                        + "; only a paid benefit can be reversed.");
            }
            policyRef = b.policyRef;
        }
        Integer open = jdbc.queryForObject("select count(*) from srv_correction where target_ref = ? and status ="
                + " 'REQUESTED'", Integer.class, target);
        if (open != null && open > 0) {
            throw new ConflictException(target + " already has a correction waiting for approval.");
        }
        Integer count = jdbc.queryForObject("select count(*) from srv_correction", Integer.class);
        String ref = String.format("COR-%05d", (count == null ? 0 : count) + 1);
        jdbc.update("insert into srv_correction (record_ref, target_type, target_ref, policy_ref, reason, status,"
                        + " requested_by, requested_at) values (?, ?, ?, ?, ?, 'REQUESTED', ?, ?)",
                ref, type, target, policyRef, clip(reason, 1000), user.getUsername(), LocalDateTime.now());
        audit.record(user.getUsername(), "Correction requested", "Policy", policyRef, ref + " " + type + " " + target
                + ": " + reason);
        return view(row(ref));
    }

    /** {approve, note}: approved by someone other than the requester, with the authority for the original action. */
    @Transactional
    public Map<String, Object> decide(String ref, JsonNode body) {
        AppUser user = security.authenticatedUser();
        Map<String, Object> row = row(ref);
        String type = (String) col(row, "target_type");
        user.validateHasPermissionTo("ENDORSEMENT".equals(type) ? "APPROVE_ENDORSEMENT" : "APPROVE_BENEFIT");
        if (!"REQUESTED".equals(col(row, "status"))) {
            throw new ConflictException(ref + " is already " + String.valueOf(col(row, "status")).toLowerCase(Locale.ROOT)
                    + ".");
        }
        if (user.getUsername().equalsIgnoreCase((String) col(row, "requested_by"))) {
            throw new NoAuthorizationException("You asked for " + ref + ", so someone else must approve it.");
        }
        String note = required(body, "note");
        boolean approve = body.path("approve").asBoolean(false);
        String effect = null;
        if (approve) {
            effect = "ENDORSEMENT".equals(type) ? reverseEndorsement((String) col(row, "target_ref"), ref, user)
                    : reverseBenefit((String) col(row, "target_ref"), ref, user);
        }
        jdbc.update("update srv_correction set status = ?, decided_by = ?, decided_at = ?, decision_note = ?, effect = ?"
                        + " where record_ref = ?", approve ? "APPLIED" : "REJECTED", user.getUsername(),
                LocalDateTime.now(), clip(note, 1000), effect == null ? null : clip(effect, 1000), ref);
        audit.record(user.getUsername(), "Correction " + (approve ? "applied" : "rejected"), "Policy",
                (String) col(row, "policy_ref"), ref + (effect == null ? "" : ": " + effect));
        return view(row(ref));
    }

    /**
     * An endorsement records what it replaced when it is applied, so a correction can put every type back. One applied
     * before that record existed holds only its old sum assured and premium: any other type of change is refused here,
     * with the reason, rather than accepted and later marked reversed while the change stays on the policy.
     */
    private static void requireRestorable(Endorsement e) {
        if (e.restoreJson == null && !ServicingService.SUM_ASSURED.equals(e.type)) {
            throw new ConflictException(e.ref + " was applied before the values it replaced were recorded, so a"
                    + " correction cannot put them back. Make a new endorsement on " + e.policyRef
                    + " to change it back.");
        }
    }

    private String reverseEndorsement(String endorsementRef, String correctionRef, AppUser user) {
        Endorsement e = endorsement(endorsementRef);
        if (!ServicingService.APPLIED.equals(e.status)) {
            throw new ConflictException(endorsementRef + " is no longer applied.");
        }
        requireRestorable(e);
        InsurancePolicy policy = workflow.policy(e.policyRef);
        em.lock(policy, LockModeType.PESSIMISTIC_WRITE);
        // Only a correction of the latest state: a later change would be silently undone otherwise.
        if (e.newSumAssured != null && policy.getAmount() != null && policy.getAmount().compareTo(e.newSumAssured) != 0
                || e.newPremium != null && policy.getPremium() != null
                        && policy.getPremium().compareTo(e.newPremium) != 0) {
            throw new ConflictException(e.policyRef + " has changed since " + endorsementRef + ". Correct the later"
                    + " change first.");
        }
        BigDecimal sumBefore = policy.getAmount();
        BigDecimal premiumBefore = policy.getPremium();
        // Everything else the endorsement changed (payer, owner, frequency, contact, plan, lives, rider, beneficiary).
        String restored = servicing.undo(policy, e, correctionRef, user.getUsername());
        if (e.oldSumAssured != null) {
            policy.setAmount(e.oldSumAssured);
        }
        if (e.oldPremium != null) {
            policy.setPremium(e.oldPremium);
        }
        String billed = "";
        if (e.premiumAdjustment != null && e.premiumAdjustment.signum() != 0 && policy.getNextPremiumDue() != null
                && PolicyWorkflow.IN_COVER.contains(policy.getStatus())) {
            PolicyWorkflow.Period period = workflow.nextPeriod(policy);
            com.nsure.collections.Instalment instalment = billing.instalmentFor(policy, period.start(), period.end(),
                    period.purpose(), user.getUsername());
            billing.adjust(instalment.getRef(), e.premiumAdjustment.negate(), clip("Correction " + correctionRef
                    + " reverses the adjustment of endorsement " + endorsementRef, 500), user.getUsername());
            billed = " Adjustment " + Money.text(e.premiumAdjustment.negate()) + " billed on " + instalment.getRef() + ".";
        }
        e.status = "REVERSED";
        e.decisionNote = clip((e.decisionNote == null ? "" : e.decisionNote + " ") + "Reversed by " + correctionRef
                + ".", 500);
        // Says what was put back; the sum assured and premium are named only when they moved.
        List<String> parts = new java.util.ArrayList<>();
        if (!restored.isBlank()) {
            parts.add(restored);
        }
        if (sumBefore != null && policy.getAmount() != null && sumBefore.compareTo(policy.getAmount()) != 0) {
            parts.add("Sum assured " + Money.text(sumBefore) + " → " + Money.text(policy.getAmount()) + ".");
        }
        if (premiumBefore != null && policy.getPremium() != null && premiumBefore.compareTo(policy.getPremium()) != 0) {
            parts.add("Premium " + Money.text(premiumBefore) + " → " + Money.text(policy.getPremium()) + ".");
        }
        String effect = (parts.isEmpty() ? "Nothing left to restore." : String.join(" ", parts)) + billed;
        history.record(WorkflowHistory.POLICY, e.policyRef, policy.getCustomerName(), "Endorsement Reversed",
                policy.getStatus(), policy.getStatus(), endorsementRef + " reversed by " + correctionRef + ": " + effect,
                user.getUsername());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("policyRef", e.policyRef);
        data.put("endorsementType", e.type);
        data.put("correctionOf", endorsementRef);
        data.put("correctionRef", correctionRef);
        data.put("oldSumAssured", sumBefore);
        data.put("newSumAssured", policy.getAmount());
        outbox.publish(Events.POLICY_CHANGED, e.policyRef, data, user.getUsername());
        return effect;
    }

    private String reverseBenefit(String benefitRef, String correctionRef, AppUser user) {
        BenefitEvent b = benefit(benefitRef);
        if (!ServicingService.PAID.equals(b.status)) {
            throw new ConflictException(benefitRef + " is no longer paid.");
        }
        b.status = "REVERSED";
        b.decisionNote = clip((b.decisionNote == null ? "" : b.decisionNote + " ") + "Payment reversed by "
                + correctionRef + ".", 500);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("policyRef", b.policyRef);
        data.put("customerName", b.customerName == null ? "" : b.customerName);
        data.put("product", b.product);
        data.put("benefitRef", b.ref);
        data.put("benefitType", b.benefitType);
        // A negative amount posts the opposite journal (debit and credit swapped).
        data.put("amount", b.amount.negate().toPlainString());
        data.put("paymentReference", "REV-" + (b.paymentReference == null ? b.ref : b.paymentReference));
        data.put("reversalOf", b.ref);
        outbox.publish(Events.BENEFIT_PAID, correctionRef, data, user.getUsername());
        InsurancePolicy policy = workflow.policy(b.policyRef);
        history.record(WorkflowHistory.POLICY, b.policyRef, policy.getCustomerName(), "Benefit Reversed",
                policy.getStatus(), policy.getStatus(), benefitRef + " (" + Money.text(b.amount) + ") reversed by "
                        + correctionRef, user.getUsername());
        return "Benefit " + benefitRef + " of " + Money.text(b.amount) + " reversed; reversing journal posted.";
    }

    private Endorsement endorsement(String ref) {
        return em.createQuery("select e from Endorsement e where e.ref = :ref", Endorsement.class)
                .setParameter("ref", ref).getResultStream().findFirst()
                .orElseThrow(() -> new NotFoundException("Endorsement " + ref + " not found"));
    }

    private BenefitEvent benefit(String ref) {
        return em.createQuery("select b from BenefitEvent b where b.ref = :ref", BenefitEvent.class)
                .setParameter("ref", ref).getResultStream().findFirst()
                .orElseThrow(() -> new NotFoundException("Benefit " + ref + " not found"));
    }

    private Map<String, Object> row(String ref) {
        List<Map<String, Object>> rows = jdbc.queryForList("select * from srv_correction where record_ref = ?", ref);
        if (rows.isEmpty()) {
            throw new NotFoundException("Correction " + ref + " not found");
        }
        return rows.get(0);
    }

    static Map<String, Object> view(Map<String, Object> r) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("ref", col(r, "record_ref"));
        v.put("targetType", col(r, "target_type"));
        v.put("targetRef", col(r, "target_ref"));
        v.put("policyRef", col(r, "policy_ref"));
        v.put("reason", col(r, "reason"));
        v.put("status", col(r, "status"));
        v.put("effect", col(r, "effect"));
        v.put("requestedBy", col(r, "requested_by"));
        v.put("requestedAt", col(r, "requested_at"));
        v.put("decidedBy", col(r, "decided_by"));
        v.put("decidedAt", col(r, "decided_at"));
        v.put("decisionNote", col(r, "decision_note"));
        return v;
    }

    private static Object col(Map<String, Object> row, String name) {
        Object v = row.get(name);
        return v != null ? v : row.get(name.toUpperCase(Locale.ROOT));
    }

    private static String required(JsonNode body, String field) {
        if (body == null || !body.hasNonNull(field) || body.get(field).asText().isBlank()) {
            throw new InvalidFieldException(field, switch (field) {
                case "targetType" -> "Choose what to correct.";
                case "targetRef" -> "Give the reference of the record to correct.";
                case "reason" -> "Say what was wrong.";
                case "note" -> "Add a note for the decision.";
                default -> "This field is required.";
            });
        }
        return body.get(field).asText().trim();
    }

    private static String clip(String v, int max) {
        return v == null || v.length() <= max ? v : v.substring(0, max);
    }
}
