package com.nsure.portfolio;

import com.nsure.common.Money;
import com.nsure.common.lifecycle.Lifecycle;
import com.nsure.common.exception.NotFoundException;
import com.nsure.controls.ControlKey;
import com.nsure.controls.ControlService;
import com.nsure.controls.FourEyesControl;
import com.nsure.controls.ProductStpPolicy;
import com.nsure.controls.ProductStpPolicyRepository;
import com.nsure.security.approval.ApprovalAuthorityService;
import com.nsure.integration.Events;
import com.nsure.integration.Outbox;
import com.nsure.payment.PayoutInstruction;
import com.nsure.payment.PayoutService;
import com.nsure.security.domain.AppUser;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Claim lifecycle, ported from the demo server (claims/state_machine.py, claim_validator.py, payee.py and
 * api.py _lodge_claim / admin_update_claim):
 *
 * <pre>
 *   lodge ─▶ INITIATED ─five checks─┬─ all pass and STP-eligible ─▶ APPROVED (STP, no adjudicator)
 *                                    └─ otherwise ───────────────▶ UNDER REVIEW
 *   INITIATED / UNDER REVIEW ──assess──▶ RECOMMENDED ──approve (four-eyes)──▶ APPROVED
 *   APPROVED / PAYOUT FAILED ──pay──▶ PAYOUT SENT ─┬─ confirm-payout / bank settles ─▶ PAID (ClaimPaid)
 *                                                  └─ payout-failed / bank rejects ─▶ PAYOUT FAILED
 *   PAID ──bank returns the settled payment──▶ PAYOUT FAILED (consumption reversed, amount reserved again)
 *   INITIATED / UNDER REVIEW / RECOMMENDED ──reject (reason required)──▶ REJECTED
 *   REJECTED / APPROVED (not yet sent) ──reopen (reason, senior)──▶ UNDER REVIEW
 *   PAID ──close (financial and recovery tasks resolved or retained)──▶ CLOSED
 *   CLOSED ──reopen (reason, senior)──▶ PAID          CLOSED ──bank returns the payment──▶ PAYOUT FAILED
 * </pre>
 *
 * {@link #LIFECYCLE} is the whole table, person and system moves alike; every status write goes through it.
 *
 * A payout is Paid only when the provider or bank confirms it settled (NS-SH05-007, AT-SH05-03): sending the
 * instruction leaves it in flight, and a failed or returned payout waits for corrected, re-verified details. The
 * payment instruction itself ({@link PayoutInstruction}) is created and approved in the approval's transaction
 * (NS-TXN-003) and carries its own state machine and exception queue in {@link PayoutService}.
 *
 * The system transitions (straight-through approval and routing to review) are reachable only from lodging,
 * never from an action a person sends.
 */
@Service
public class ClaimWorkflow {

    public static final String INITIATED = "Initiated";
    public static final String UNDER_REVIEW = "Under Review";
    public static final String RECOMMENDED = "Recommended";
    public static final String APPROVED = "Approved";
    public static final String REJECTED = "Rejected";
    public static final String PAID = "Paid";
    public static final String PAYOUT_SENT = "Payout Sent";
    public static final String PAYOUT_FAILED = "Payout Failed";
    /** §09: a settled claim whose financial and recovery tasks are resolved or retained apart from it. */
    public static final String CLOSED = "Closed";
    /**
     * §09-CLAIM EvidencePending: the assessor has asked for evidence the claim cannot be assessed without; the claim
     * waits, and goes back to Under Review when it arrives. (§09's ApprovalPending is Recommended here, and its
     * PaymentPending is Payout Sent.)
     */
    public static final String EVIDENCE_PENDING = "Evidence Pending";
    /** §09-CLAIM Notified: a notification recorded but not yet registered (no reserve, checks or decision). */
    public static final String NOTIFIED = "Notified";

    public static final Set<String> OPEN_STATES = Set.of(NOTIFIED, INITIATED, UNDER_REVIEW, EVIDENCE_PENDING, RECOMMENDED);
    /** The payout settled: Paid, whether or not the claim has since been closed. */
    public static final Set<String> SETTLED = Set.of(PAID, CLOSED);

    static final String STP = "STP";
    static final String MANUAL_REVIEW = "Manual Review";
    static final String PASS = "Pass";
    static final String FAIL = "Fail";
    static final String SYSTEM_VERIFIER = "System (registered beneficiary)";

    /** The claim state machine (§09-CLAIM): person moves with the permission each needs, and system moves. */
    public static final Lifecycle LIFECYCLE = Lifecycle.of("Claim")
            .initial(INITIATED, NOTIFIED)
            .person("register", "CREATE_CLAIM", INITIATED, NOTIFIED)
            .system("auto-approve", APPROVED, INITIATED)
            .system("route-to-review", UNDER_REVIEW, INITIATED)
            .person("assess", "ASSESS_CLAIM", RECOMMENDED, INITIATED, UNDER_REVIEW)
            .person("approve", "APPROVE_CLAIM", APPROVED, RECOMMENDED)
            // NS-SH10-003: beyond the approver's limit, the recommendation is referred up and waits for a senior approver.
            .person("refer-up", "APPROVE_CLAIM", RECOMMENDED, RECOMMENDED)
            .person("request-evidence", "ASSESS_CLAIM", EVIDENCE_PENDING, INITIATED, UNDER_REVIEW)
            .person("evidence-received", "ASSESS_CLAIM", UNDER_REVIEW, EVIDENCE_PENDING)
            .person("reject", "REJECT_CLAIM", REJECTED, NOTIFIED, INITIATED, UNDER_REVIEW, EVIDENCE_PENDING, RECOMMENDED)
            .person("pay", "SETTLE_CLAIM", PAYOUT_SENT, APPROVED, PAYOUT_FAILED)
            .person("confirm-payout", "SETTLE_CLAIM", PAID, PAYOUT_SENT)
            .person("payout-failed", "SETTLE_CLAIM", PAYOUT_FAILED, PAYOUT_SENT)
            .system("bank-settled", PAID, PAYOUT_SENT)
            .system("bank-failed", PAYOUT_FAILED, PAYOUT_SENT)
            .system("bank-returned", PAYOUT_FAILED, PAID, CLOSED)
            // A decision is reopened before anything is paid; a paid claim is corrected by a corrective transaction.
            .person("reopen", "APPROVE_CLAIM", UNDER_REVIEW, REJECTED, APPROVED)
            // NS-SH05-007: closed once financial and recovery tasks are done or retained; reopened to finish them.
            .person("close", "SETTLE_CLAIM", CLOSED, PAID)
            .person("reopen", "APPROVE_CLAIM", PAID, CLOSED)
            .build();

    private static final DateTimeFormatter DISPLAY = DateTimeFormatter.ofPattern("dd MMM yyyy", Locale.ENGLISH);

    private final EntityManager em;
    private final ControlService controls;
    private final FourEyesControl fourEyes;
    private final PolicyWorkflow policies;
    private final WorkflowHistory history;
    private final Outbox outbox;
    private final ApprovalAuthorityService approvalLimits;
    private final ProductStpPolicyRepository stpPolicies;
    private final ReferenceNumbers references;
    private final ClaimFinancials financials;
    private final PayoutService payouts;

    /** Payout instructions for claims are of this source type. */
    public static final String PAYOUT_SOURCE = "CLAIM";

    private com.nsure.compliance.ComplianceService fraudReferrals;

    @org.springframework.beans.factory.annotation.Autowired
    void fraudReferrals(@org.springframework.context.annotation.Lazy com.nsure.compliance.ComplianceService fraudReferrals) {
        this.fraudReferrals = fraudReferrals;
    }

    private final PortfolioScope portfolioScope;

    public ClaimWorkflow(EntityManager em, ControlService controls, FourEyesControl fourEyes,
            PolicyWorkflow policies, WorkflowHistory history, Outbox outbox,
            ApprovalAuthorityService approvalLimits, ProductStpPolicyRepository stpPolicies,
            ReferenceNumbers references, ClaimFinancials financials, PayoutService payouts,
            PortfolioScope portfolioScope) {
        this.portfolioScope = portfolioScope;
        this.payouts = payouts;
        this.references = references;
        this.financials = financials;
        this.approvalLimits = approvalLimits;
        this.stpPolicies = stpPolicies;
        this.em = em;
        this.controls = controls;
        this.fourEyes = fourEyes;
        this.policies = policies;
        this.history = history;
        this.outbox = outbox;
    }

    /** Actions a person may take from `state`, ignoring who is acting. */
    /** NS-IL04-005: the product's stillbirth rule. */
    private com.nsure.servicing.DependantRules dependantRules;

    @org.springframework.beans.factory.annotation.Autowired
    void setDependantRules(com.nsure.servicing.DependantRules dependantRules) {
        this.dependantRules = dependantRules;
    }

    public static List<String> allowedActions(String state) {
        return LIFECYCLE.personActionsFrom(state);
    }

    /** Actions a person may take on this claim now. */
    public static List<String> allowedActions(InsuranceClaim claim) {
        return allowedActions(claim.getStatus());
    }

    /** Every status write: refused (409) unless the claim lifecycle has the move. */
    private static void move(InsuranceClaim claim, String to) {
        LIFECYCLE.check(claim.getRef(), claim.getStatus(), to);
        claim.setStatus(to);
    }

    /** What a claim is lodged with: who claims, what happened, and when. */
    public record Lodgement(String policyRef, String claimantName, String claimantMobile,
            String claimantRelationship, String eventDate, String description, String claimType,
            String coveredLife) {

        /** A claim for the policyholder's own life. */
        public Lodgement(String policyRef, String claimantName, String claimantMobile, String claimantRelationship,
                String eventDate, String description, String claimType) {
            this(policyRef, claimantName, claimantMobile, claimantRelationship, eventDate, description, claimType,
                    null);
        }
    }

    /**
     * Creates the claim, runs the checks, and moves it to its first resting state: Approved straight through, or
     * Under Review. The caller has already decided the actor may claim on this policy.
     */
    @Transactional
    public InsuranceClaim lodge(Lodgement input, String actor) {
        return lodge(input, "STAFF", actor);
    }

    /** Where a notification may come from (NS-SH05-001). */
    public static final Set<String> SOURCES = Set.of("STAFF", "PHONE", "EMAIL", "BRANCH", "PORTAL", "INTERMEDIARY",
            "EMPLOYER", "LENDER");

    /** As {@link #lodge(Lodgement, String)}, recording where the notification came from. */
    @Transactional
    public InsuranceClaim lodge(Lodgement input, String source, String actor) {
        InsuranceClaim claim = create(input, source, INITIATED, actor);
        return registerChecks(claim, policies.policy(claim.getPolicyRef()), actor);
    }

    /**
     * §09-CLAIM Notified: records a claim notification (from a phone call, email, branch, intermediary, employer or
     * lender) without registering it: no reserve, no checks, no decision. The claims desk registers it
     * ({@link #register}) once the notification is confirmed, or rejects it with a reason.
     */
    @Transactional
    public InsuranceClaim notifyClaim(Lodgement input, String source, String actor) {
        return create(input, source, NOTIFIED, actor);
    }

    /** Registers a notified claim: the case reserve is set and the five checks and straight-through rules run. */
    @Transactional
    public InsuranceClaim register(String ref, AppUser actor) {
        InsuranceClaim claim = claim(ref);
        String previous = guard(claim, "register", actor);
        move(claim, INITIATED);
        history.record(WorkflowHistory.CLAIM, ref, claim.getCustomerName(), "Registered", previous, INITIATED,
                "Notification confirmed and registered", actor.getUsername());
        return registerChecks(claim, policies.policy(claim.getPolicyRef()), actor.getUsername());
    }

    private InsuranceClaim create(Lodgement input, String source, String initialState, String actor) {
        String channel = source == null || source.isBlank() ? "STAFF" : source.trim().toUpperCase(Locale.ROOT);
        if (!SOURCES.contains(channel)) {
            throw new com.nsure.common.exception.InvalidFieldException("source", "source must be one of "
                    + String.join(", ", new java.util.TreeSet<>(SOURCES)) + ".");
        }
        InsurancePolicy policy = policies.policy(required(input.policyRef(), "policy"));
        // NS-IL05-005: a credit life policy pays on its loan (balance, lender and surplus payee), never its sum assured
        // through the general claims route.
        if (!em.createQuery("select l.ref from Loan l where l.policyRef = :ref", String.class)
                .setParameter("ref", policy.getRef()).getResultList().isEmpty()) {
            throw new IllegalArgumentException(policy.getRef() + " is a credit life policy: claims are made on its loan"
                    + " (Credit life > loan > Claim), which pays the outstanding balance to the lender.");
        }
        String claimant = required(input.claimantName(), "claimantName");
        String mobile = required(input.claimantMobile(), "claimantMobile");
        String relationship = required(input.claimantRelationship(), "claimantRelationship");
        String description = required(input.description(), "description");
        LocalDate event = eventDate(input.eventDate());
        if (claimant.length() > 200 || mobile.length() > 40 || relationship.length() > 80 || description.length() > 1000) {
            throw new IllegalArgumentException("Claim details are too long.");
        }

        InsuranceClaim claim = new InsuranceClaim();
        claim.setRef(nextRef());
        claim.setCustomerName(policy.getCustomerName());
        claim.setCustomerRef(policy.getCustomerRef());
        claim.setProduct(policy.getProduct());
        claim.setPolicyRef(policy.getRef());
        // A claim pays the cover in force on the event date (NS-SH05-002), not what the policy says today; an
        // assessor may approve a partial amount.
        claim.setAmount(financials.sumAssuredOn(policy, event));
        claim.setNotificationSource(channel);
        coveredLife(claim, policy, input.coveredLife());
        claim.setPremium(BigDecimal.ZERO);
        move(claim, initialState);
        claim.setRecordDate(com.nsure.common.BusinessTime.today().format(DISPLAY));
        claim.setDisplayOrder(0);
        claim.setLodgedAt(LocalDateTime.now());
        claim.setFourEyesApplied(Boolean.FALSE);
        claim.setClaimantName(claimant);
        claim.setClaimantMobile(mobile);
        claim.setClaimantRelationship(relationship);
        claim.setEventDate(event.toString());
        claim.setDescription(description);
        claim.setClaimType(input.claimType() == null || input.claimType().isBlank() ? "Death benefit" : input.claimType().trim());
        // NS-IL04-005: a stillbirth is a claimable event only where the product supplies the rule, at its share of
        // the cover claimed.
        if (dependantRules != null && claim.getClaimType().toLowerCase(Locale.ROOT).contains("stillbirth")) {
            java.math.BigDecimal share = dependantRules.stillbirthShare(policy.getProduct());
            claim.setAmount(com.nsure.common.Money.of(claim.getAmount().multiply(share)
                    .divide(java.math.BigDecimal.valueOf(100), 10, java.math.RoundingMode.HALF_UP)));
        }
        // NS-SH05-005: the product's per-event monetary limit for this claim type caps what one event can pay.
        // Section 06 double accidental benefit: an "Accidental …" claim uses the base type's limit and its multiplier.
        boolean accidental = claim.getClaimType().toLowerCase(Locale.ROOT).startsWith("accidental");
        String baseType = accidental ? claim.getClaimType().replaceFirst("(?i)^accidental\\s*", "")
                : claim.getClaimType();
        List<?> limits = em.createNativeQuery("select max_per_event, accident_multiplier from prod_claim_limit where"
                        + " product = ? and (lower(claim_type) = lower(?) or claim_type = '*') and active = ? order by"
                        + " case when claim_type = '*' then 1 else 0 end")
                .setParameter(1, policy.getProduct()).setParameter(2, baseType).setParameter(3, true)
                .getResultList();
        if (!limits.isEmpty() && claim.getAmount() != null) {
            Object[] limit = (Object[]) limits.get(0);
            BigDecimal perEvent = limit[0] == null ? null : new BigDecimal(limit[0].toString());
            BigDecimal multiplier = limit[1] == null ? null : new BigDecimal(limit[1].toString());
            BigDecimal amount = claim.getAmount();
            if (perEvent != null && amount.compareTo(perEvent) > 0) {
                amount = perEvent;
            }
            if (accidental && multiplier != null && multiplier.compareTo(BigDecimal.ONE) > 0) {
                amount = amount.multiply(multiplier);
                if (perEvent != null) {
                    amount = amount.min(perEvent.multiply(multiplier));
                }
            }
            claim.setAmount(com.nsure.common.Money.of(amount));
        }
        payeeFromBeneficiary(claim, policy);
        em.persist(claim);
        history.record(WorkflowHistory.CLAIM, claim.getRef(), claim.getCustomerName(),
                NOTIFIED.equals(initialState) ? "Notified" : "Lodged", null, initialState,
                "On " + policy.getRef() + " by " + claimant + " (" + relationship + "), event " + event + " · via "
                        + channel.toLowerCase(Locale.ROOT) + (claim.getAmount().compareTo(policy.getAmount()) == 0 ? ""
                        : " · cover on the event date " + Money.display(claim.getAmount()) + " (today "
                                + Money.display(policy.getAmount()) + ")"), actor);
        return claim;
    }

    /** Registration: the case reserve, the five checks, then straight-through approval or review. */
    private InsuranceClaim registerChecks(InsuranceClaim claim, InsurancePolicy policy, String actor) {
        financials.reserve(claim, claim.getAmount(), "Initial case reserve on lodging", actor);

        boolean allPassed = runChecks(claim, policy);
        StpDecision stp = allPassed
                ? stpDecision(claim, policy)
                : new StpDecision(STP_CHECKS_FAILED, "Failed: " + String.join(", ", failedChecks(claim)));
        String ineligible = stp == null ? null : stp.text();
        // Spec 12 C-12: every claim records whether it was STP-eligible and, if not, which gate stopped it.
        claim.setStpEligible(stp == null);
        claim.setStpIneligibleCode(stp == null ? null : stp.code());
        outbox.publish(Events.CLAIM_RECEIVED, claim.getRef(), decisionPayload(claim, null), actor);
        Map<String, Object> registered = decisionPayload(claim, null);
        registered.put("claimType", claim.getClaimType());
        registered.put("eventDate", claim.getEventDate());
        outbox.publish(Events.CLAIM_REGISTERED, claim.getRef(), registered, actor);
        if (stp == null) {
            if (!claim.isPayoutVerified()) {
                claim.verifyPayout(SYSTEM_VERIFIER);
            }
            move(claim, APPROVED);
            claim.setProcessingType(STP);
            ClaimFinancials.Calculation calc = financials.calculation(claim, policy);
            claim.setPayoutAmount(calc.mostPayable());
            claim.resolve(null);
            financials.reserveLimit(claim, policy, calc.mostPayable(), WorkflowHistory.SYSTEM);
            payouts.authorise(payoutRequest(claim), WorkflowHistory.SYSTEM);
            history.record(WorkflowHistory.CLAIM, claim.getRef(), claim.getCustomerName(), "Auto Approved", INITIATED,
                    APPROVED, "Straight-through: all five checks passed · payout " + Money.display(calc.mostPayable()),
                    WorkflowHistory.SYSTEM);
            recordDecision(claim, calc.mostPayable().compareTo(claim.getAmount()) < 0 ? ClaimDecision.PARTIALLY_APPROVED
                    : ClaimDecision.APPROVED, "Straight-through", calc.mostPayable(), WorkflowHistory.SYSTEM,
                    trace(claim, calc, calc.mostPayable()));
            outbox.publish(Events.CLAIM_APPROVED, claim.getRef(), decisionPayload(claim, null), WorkflowHistory.SYSTEM);
        } else {
            move(claim, UNDER_REVIEW);
            claim.setProcessingType(MANUAL_REVIEW);
            claim.setStpIneligibleReason(allPassed ? ineligible : null);
            history.record(WorkflowHistory.CLAIM, claim.getRef(), claim.getCustomerName(), "Review", INITIATED,
                    UNDER_REVIEW, "[" + stp.code() + "] " + ineligible, WorkflowHistory.SYSTEM);
        }
        return claim;
    }

    // ── STP eligibility (spec 12 §4.1) ────────────────────────────────────────────────────────────────────

    static final String STP_CHECKS_FAILED = "CHECKS_FAILED";
    static final String STP_DISABLED = "STP_DISABLED";
    static final String STP_OVER_CEILING = "OVER_CEILING";
    static final String STP_NO_VERIFIED_PAYOUT = "NO_VERIFIED_PAYOUT";
    static final String STP_PRODUCT_OPT_OUT = "PRODUCT_OPT_OUT";
    static final String STP_CLAIM_LIMIT = "CLAIM_LIMIT";
    static final String STP_OVER_LIMIT = "OVER_LIMIT";
    static final String STP_UNDERWRITING_TERMS = "UNDERWRITING_TERMS";

    /** Why a claim whose checks all passed may not be approved straight through. */
    record StpDecision(String code, String text) {
    }

    /**
     * Null when the claim may be approved straight through. Each gate resolves product value, then the global
     * control, then deny (C-15) — never a hardcoded fallback.
     */
    private StpDecision stpDecision(InsuranceClaim claim, InsurancePolicy policy) {
        ProductStpPolicy product = stpPolicies.findByProductId(policies.product(policy).getId()).orElse(null);
        if (policy.getUwTerms() != null && !policy.getUwTerms().isBlank()) {
            return new StpDecision(STP_UNDERWRITING_TERMS, "The policy carries underwriting terms (" + policy.getUwTerms()
                    + "); a person checks the event against them");
        }
        if (product != null && !product.isStpEnabled()) {
            return new StpDecision(STP_PRODUCT_OPT_OUT, "Straight-through processing is switched off for "
                    + policy.getProduct());
        }
        if (!controls.isEnabled(ControlKey.CLAIM_STP_ENABLED.key())) {
            return new StpDecision(STP_DISABLED, "Straight-through processing is switched off");
        }
        BigDecimal ceiling = product != null && product.getStpCeiling() != null
                ? product.getStpCeiling()
                : controls.valueOf(ControlKey.CLAIM_STP_CEILING.key());
        if (claim.getAmount().compareTo(ceiling) > 0) {
            return new StpDecision(STP_OVER_CEILING, "Payout of " + Money.display(claim.getAmount())
                    + " is over the straight-through ceiling of " + Money.display(ceiling));
        }
        boolean needsVerifiedPayout = controls.isEnabled(ControlKey.CLAIM_STP_REQUIRES_VERIFIED_PAYOUT.key())
                && (product == null || product.isRequiresVerifiedPayout());
        if (needsVerifiedPayout && !claim.isPayoutVerified()) {
            return new StpDecision(STP_NO_VERIFIED_PAYOUT, hasPayoutDetails(claim)
                    ? "The registered beneficiary's payout account has not been verified by someone other than who entered it"
                    : "No registered beneficiary with payout details to pay");
        }
        ClaimFinancials.Limits limits = financials.limits(claim, policy);
        if (claim.getAmount().compareTo(limits.lifeRemaining().min(limits.policyRemaining())) > 0) {
            return new StpDecision(STP_OVER_LIMIT, "Payout of " + Money.display(claim.getAmount())
                    + " is more than what is left of the benefit limit ("
                    + Money.display(limits.lifeRemaining().min(limits.policyRemaining())) + ")");
        }
        if (product != null && product.getMaxClaimsPerPolicyPerYear() != null) {
            long recent = em.createQuery("select count(c) from InsuranceClaim c where c.policyRef = :policy"
                            + " and c.id <> :id and c.status <> :rejected and c.eventDate >= :since", Long.class)
                    .setParameter("policy", policy.getRef())
                    .setParameter("id", claim.getId())
                    .setParameter("rejected", REJECTED)
                    .setParameter("since", com.nsure.common.BusinessTime.today().minusYears(1).toString())
                    .getSingleResult();
            if (recent >= product.getMaxClaimsPerPolicyPerYear()) {
                return new StpDecision(STP_CLAIM_LIMIT, "Policy " + policy.getRef() + " already has " + recent
                        + " claim(s) this year; the straight-through limit is "
                        + product.getMaxClaimsPerPolicyPerYear());
            }
        }
        return null;
    }

    private Map<String, Object> decisionPayload(InsuranceClaim claim, String reason) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("claimRef", claim.getRef());
        payload.put("policyRef", claim.getPolicyRef());
        payload.put("customerName", claim.getCustomerName());
        payload.put("product", claim.getProduct());
        payload.put("amount", (claim.getPayoutAmount() != null ? claim.getPayoutAmount() : claim.getAmount()).toPlainString());
        payload.put("reason", reason == null ? "" : reason);
        if (claim.getCustomerRef() != null) {
            payload.put("customerRef", claim.getCustomerRef());
        }
        return payload;
    }

    private void publishDecision(String eventType, InsuranceClaim claim, String reason, AppUser actor) {
        outbox.publish(eventType, claim.getRef(), decisionPayload(claim, reason), actor.getUsername());
    }

    /** Re-evaluates the checks on an open claim; never moves it (demo server rerun_checks). */
    @Transactional
    public InsuranceClaim rerunChecks(String ref, AppUser actor) {
        actor.validateHasPermissionTo("UPDATE_CLAIM");
        InsuranceClaim claim = claim(ref);
        requireOpen(claim, "Checks can only be re-run while the claim is open");
        if (claim.getPolicyRef() == null) {
            throw new IllegalArgumentException(ref + " is not linked to a policy, so its checks cannot run.");
        }
        Map<String, String> before = results(claim);
        runChecks(claim, policies.policy(claim.getPolicyRef()));
        Map<String, String> after = results(claim);
        List<String> changed = new ArrayList<>();
        after.forEach((name, result) -> {
            if (!result.equals(before.get(name))) {
                changed.add(name + ": " + before.get(name) + " → " + result);
            }
        });
        history.record(WorkflowHistory.CLAIM, ref, claim.getCustomerName(), "Checks Re-run", claim.getStatus(),
                claim.getStatus(), changed.isEmpty() ? "No change" : String.join("; ", changed), actor.getUsername());
        return claim;
    }

    /** Payee and payout details; `verified` confirms them against the claim documents (demo admin_set_claim_payee). */
    public record Payee(String name, String relationship, String mobile, String payoutMethod, String accountRef,
            boolean verified) {
    }

    @Transactional
    public InsuranceClaim setPayee(String ref, Payee payee, AppUser actor) {
        if (!actor.hasPermissionTo("UPDATE_CLAIM") && !actor.hasPermissionTo("ASSESS_CLAIM")) {
            actor.validateHasPermissionTo("UPDATE_CLAIM");
        }
        InsuranceClaim claim = claim(ref);
        com.nsure.common.ExpectedVersion.check("Claim " + ref, claim.getRowVersion());
        if (!PAYOUT_FAILED.equals(claim.getStatus())) {
            requireOpen(claim, "The payee can only be changed while the claim is open or its payout has failed");
        }
        String name = trim(payee.name());
        String method = trim(payee.payoutMethod());
        String account = trim(payee.accountRef());
        if (name.isEmpty() || method.isEmpty() || account.isEmpty()) {
            throw new IllegalArgumentException("Payee name, payout method and account / wallet number are required");
        }
        boolean changed = !name.equals(trim(claim.getPayeeName())) || !method.equals(trim(claim.getPayeePayoutMethod()))
                || !account.equals(trim(claim.getPayeeAccountRef()))
                || !trim(payee.relationship()).equals(trim(claim.getPayeeRelationship()))
                || !trim(payee.mobile()).equals(trim(claim.getPayeeMobile()));
        claim.setPayeeName(name);
        claim.setPayeeRelationship(blankToNull(payee.relationship()));
        claim.setPayeeMobile(blankToNull(payee.mobile()));
        claim.setPayeePayoutMethod(method);
        claim.setPayeeAccountRef(account);
        if (changed) {
            claim.setPayeeSource("Entered by Assessor");
            claim.clearPayoutVerification();
            claim.payeeChangedBy(actor.getUsername());
        }
        // NS-SH01-005: a sensitive payment-detail change is verified by someone other than whoever entered it. When the
        // same save enters or changes the details, they are kept unverified for someone else to check (the answer's
        // payee shows it), rather than the whole save being refused and the details lost.
        if (payee.verified() && !changed) {
            if (actor.getUsername().equalsIgnoreCase(claim.getPayeeChangedBy())) {
                throw new com.nsure.security.exception.NoAuthorizationException("You entered these payout details, so"
                        + " someone else verifies them against the claim documents.");
            }
            claim.verifyPayout(actor.getUsername());
        }
        history.record(WorkflowHistory.CLAIM, ref, claim.getCustomerName(), "Payee Updated", claim.getStatus(),
                claim.getStatus(), (claim.isPayoutVerified() ? "Payout details verified: " : "Payee updated: ")
                        + name + " · " + method + " " + mask(account), actor.getUsername());
        return claim;
    }

    /** Assessor recommends the claim. Needs complete payout details, which the assessor thereby confirms. */
    @Transactional
    public InsuranceClaim assess(String ref, String note, AppUser actor) {
        InsuranceClaim claim = claim(ref);
        String previous = guard(claim, "assess", actor);
        requireCover(claim, "recommend");
        if (!hasPayoutDetails(claim)) {
            throw new IllegalArgumentException("This claim has no complete payout details. Add the payee's name, "
                    + "payout method and account / wallet number first.");
        }
        if (!claim.isPayoutVerified()) {
            claim.verifyPayout(actor.getUsername());
        }
        claim.recommend(actor.getUsername(), actor.getId());
        move(claim, RECOMMENDED);
        // NS-SH05-003: outstanding mandatory evidence does not stop the recommendation, but it is on the record and
        // the approver must give a reason to approve without it.
        List<String> missing = financials.missingMandatory(claim);
        history.record(WorkflowHistory.CLAIM, ref, claim.getCustomerName(), "Assessed", previous, RECOMMENDED,
                "Recommended for payout of " + Money.display(claim.getAmount()) + (trim(note).isEmpty() ? "" : " · " + trim(note))
                        + (missing.isEmpty() ? "" : " · evidence outstanding: " + String.join(", ", missing)),
                actor.getUsername());
        Map<String, Object> assessed = decisionPayload(claim, trim(note).isEmpty() ? null : trim(note));
        assessed.put("evidenceOutstanding", missing.size());
        outbox.publish(Events.CLAIM_ASSESSED, ref, assessed, actor.getUsername());
        return claim;
    }

    /**
     * Approves a recommended claim. Four-eyes: the assessor may not approve their own recommendation. The payout
     * defaults to the full cover; a partial payout must be more than zero and no more than the cover. A failed hard
     * check blocks it; a failed soft check needs {@code overrideReason}, which is kept with the claim.
     */
    @Transactional
    public InsuranceClaim approve(String ref, BigDecimal requestedPayout, String overrideReason, AppUser actor) {
        return approve(ref, requestedPayout, overrideReason, null, null, actor);
    }

    @Transactional
    public InsuranceClaim approve(String ref, BigDecimal requestedPayout, String overrideReason,
            String fourEyesOverrideReason, AppUser actor) {
        return approve(ref, requestedPayout, overrideReason, fourEyesOverrideReason, null, actor);
    }

    /**
     * Guard order (spec 10 §2.3, 06 §8.1): legal from this state, permission, four-eyes, then a verified payout
     * account, the payout amount, and the approver's authority limit (04 §5.3). Mandatory evidence that is not yet on
     * file does not block approval, but needs {@code evidenceOverrideReason}, which is kept with the claim
     * (NS-SH05-003; whether it should block is for the insurer to decide).
     */
    @Transactional
    public InsuranceClaim approve(String ref, BigDecimal requestedPayout, String overrideReason,
            String fourEyesOverrideReason, String evidenceOverrideReason, AppUser actor) {
        return approve(ref, requestedPayout, overrideReason, fourEyesOverrideReason, evidenceOverrideReason, null, null,
                actor);
    }

    /**
     * As above, with the benefit calculation separate from the decision (NS-SH03-004, NS-SH05-004): the payout
     * defaults to the most payable (eligible amount after deductions, within the limits), never more than the eligible
     * amount; less than the most payable is a partial approval that needs {@code decisionReason}; a policy with
     * underwriting terms needs {@code exclusionNote} saying the event is not excluded (NS-SH05-002). The calculation
     * is kept with the decision as an immutable trace (NS-SH03-005).
     */
    @Transactional
    public InsuranceClaim approve(String ref, BigDecimal requestedPayout, String overrideReason,
            String fourEyesOverrideReason, String evidenceOverrideReason, String decisionReason, String exclusionNote,
            AppUser actor) {
        InsuranceClaim claim = claim(ref);
        // §10-CLAIM-APPROVE: the approver says which version of the claim they decided on, and always why; the
        // amount is revalidated below against the server's own benefit calculation, never taken on trust.
        com.nsure.common.ExpectedVersion.require("Claim " + ref, claim.getRowVersion());
        if (com.nsure.common.ExpectedVersion.contractsEnforced() && trim(decisionReason).length() < 5) {
            throw new com.nsure.common.exception.InvalidFieldException("reason",
                    "Give the reason for approving " + ref + " (at least 5 characters); it is kept with the decision.");
        }
        String previous = guard(claim, "approve", actor);
        String fourEyesReason = trim(fourEyesOverrideReason);
        if (fourEyesReason.length() > 500) {
            throw new IllegalArgumentException("Keep the four-eyes override reason to 500 characters.");
        }
        FourEyesControl.Outcome separation =
                fourEyes.assertClaimApproval(claim.getRecommendedById(), actor, fourEyesReason);
        requireCover(claim, "approve");
        List<String> softFailed = failedSoftChecks(claim);
        String reason = trim(overrideReason);
        if (!softFailed.isEmpty() && reason.isEmpty()) {
            throw new IllegalArgumentException(String.join(" and ", softFailed) + " failed on " + ref
                    + ". Enter a reason for approving it anyway; the reason is kept with the claim.");
        }
        if (reason.length() > 500) {
            throw new IllegalArgumentException("Keep the reason to 500 characters.");
        }
        claim.setCheckOverrideReason(softFailed.isEmpty() ? null : reason);
        boolean fourEyesOverride = separation == FourEyesControl.Outcome.OVERRIDDEN;
        claim.setFourEyesApplied(separation.applied());
        claim.setFourEyesOverrideReason(fourEyesOverride ? fourEyesReason : null);
        if (!hasPayoutDetails(claim)) {
            throw new IllegalArgumentException("This claim has no complete payout details. Add the payee's name, "
                    + "payout method and account / wallet number on the claim first.");
        }
        if (!claim.isPayoutVerified()) {
            throw new IllegalArgumentException(
                    "Please verify the payee's payout details against the claim documents before approving.");
        }
        InsurancePolicy policy = policies.policy(claim.getPolicyRef());
        ClaimFinancials.Calculation calc = financials.calculation(claim, policy);
        BigDecimal payout = requestedPayout == null ? calc.mostPayable() : requestedPayout;
        if (payout.signum() <= 0) {
            throw new IllegalArgumentException("Payout amount must be greater than zero");
        }
        if (payout.compareTo(claim.getAmount()) > 0) {
            throw new IllegalArgumentException(
                    "Payout of " + Money.display(payout) + " exceeds the policy cover of " + Money.display(claim.getAmount()));
        }
        if (payout.compareTo(calc.eligible()) > 0) {
            throw new IllegalArgumentException("Payout of " + Money.display(payout) + " is more than the eligible amount of "
                    + Money.display(calc.eligible()) + " after deductions (" + Money.display(calc.deductions()) + ").");
        }
        String partialReason = trim(decisionReason);
        boolean discretionary = payout.compareTo(calc.mostPayable()) < 0;
        if (discretionary && partialReason.isEmpty()) {
            throw new IllegalArgumentException("A payout of " + Money.display(payout) + " is less than the "
                    + Money.display(calc.mostPayable()) + " the claim is eligible for. Give the reason for the partial"
                    + " approval; the claimant is told it.");
        }
        if (partialReason.length() > 500) {
            throw new IllegalArgumentException("Keep the reason to 500 characters.");
        }
        String exclusion = trim(exclusionNote);
        if (calc.exclusions() != null && exclusion.length() < 5) {
            throw new IllegalArgumentException("The policy carries underwriting terms (" + calc.exclusions() + "). Say why"
                    + " this event is not excluded by them before approving.");
        }
        claim.setExclusionNote(calc.exclusions() == null ? null : clip(exclusion));
        approvalLimits.assertWithinLimit(actor, payout);
        // NS-SH11-006: an open fraud referral holds the approval until compliance concludes it.
        String fraud = fraudReferrals == null ? null : fraudReferrals.openReferralOnClaim(ref);
        if (fraud != null) {
            throw new com.nsure.common.exception.ConflictException("Claim " + ref + " is under fraud review (" + fraud
                    + "); it can be approved only once compliance has concluded the referral.");
        }
        List<String> missing = financials.missingMandatory(claim);
        String evidenceReason = trim(evidenceOverrideReason);
        if (!missing.isEmpty() && evidenceReason.isEmpty()) {
            throw new IllegalArgumentException("Required evidence is not yet on file for " + ref + ": "
                    + String.join(", ", missing) + ". Enter a reason for approving without it; the reason is kept with"
                    + " the claim.");
        }
        if (evidenceReason.length() > 500) {
            throw new IllegalArgumentException("Keep the reason for approving without the evidence to 500 characters.");
        }
        claim.setEvidenceOverrideReason(missing.isEmpty() ? null : evidenceReason);
        financials.reserveLimit(claim, policy, payout, actor.getUsername());
        claim.setPayoutAmount(payout);
        financials.reserve(claim, payout, "Set to the approved payout", actor.getUsername());
        move(claim, APPROVED);
        claim.referUp(null, null, null);
        claim.resolve(actor.getUsername());
        // NS-TXN-003: the payment instruction is created and approved with the decision, in this transaction.
        PayoutInstruction instruction = payouts.authorise(payoutRequest(claim), actor.getUsername());
        boolean partial = payout.compareTo(claim.getAmount()) < 0;
        String recorded = partialReason.isEmpty() ? null : (discretionary ? "Partial: " : "") + partialReason;
        if (!softFailed.isEmpty()) {
            recorded = recorded == null ? reason : recorded + " · " + reason;
        }
        if (calc.deductions().signum() > 0) {
            String deducted = "Deducted " + Money.display(calc.deductions()) + " outstanding premium";
            recorded = recorded == null ? deducted : recorded + " · " + deducted;
        }
        if (calc.exclusions() != null) {
            String checked = "Not excluded by " + calc.exclusions() + ": " + exclusion;
            recorded = recorded == null ? checked : recorded + " · " + checked;
        }
        if (!missing.isEmpty()) {
            String withoutEvidence = "Approved without " + String.join(", ", missing) + ": " + evidenceReason;
            recorded = recorded == null ? withoutEvidence : recorded + " · " + withoutEvidence;
        }
        recordDecision(claim, partial ? ClaimDecision.PARTIALLY_APPROVED : ClaimDecision.APPROVED, recorded, payout,
                actor.getUsername(), trace(claim, calc, payout));
        history.record(WorkflowHistory.CLAIM, ref, claim.getCustomerName(), "Approved", previous, APPROVED,
                clip("Payout: " + Money.display(payout) + (partial ? " (partial approval of the "
                        + Money.display(claim.getAmount()) + " claimed)" : "") + (softFailed.isEmpty() ? ""
                        : " · approved despite " + String.join(", ", softFailed) + ": " + reason) + switch (separation) {
                            case OVERRIDDEN -> " · FOUR-EYES OVERRIDDEN by the assessor: " + fourEyesReason;
                            case CONTROL_OFF -> " · four-eyes control OFF: separation not enforced";
                            case ENFORCED -> " · four-eyes: assessed by " + claim.getRecommendedBy();
                        } + (missing.isEmpty() ? "" : " · evidence outstanding: " + String.join(", ", missing)
                                + " · approved without it: " + evidenceReason)),
                actor.getUsername());
        Map<String, Object> approved = decisionPayload(claim, null);
        approved.put("outcome", partial ? ClaimDecision.PARTIALLY_APPROVED : ClaimDecision.APPROVED);
        approved.put("claimed", claim.getAmount().toPlainString());
        approved.put("instructionRef", instruction.getRef());
        outbox.publish(Events.CLAIM_APPROVED, ref, approved, actor.getUsername());
        return claim;
    }

    /**
     * NS-SH10-003: an approver whose limit is below the payout refers the recommended claim up ({reason}), instead of
     * only being refused: the claim records the payout authority it needs, and the work queue shows it to approvers.
     * The claim stays Recommended; an approver whose limit covers it decides it.
     */
    @Transactional
    public InsuranceClaim referUp(String ref, String reason, AppUser actor) {
        InsuranceClaim claim = claim(ref);
        String previous = guard(claim, "refer-up", actor);
        String text = trim(reason);
        if (text.length() < 5) {
            throw new IllegalArgumentException("Say why the claim is referred (at least 5 characters).");
        }
        InsurancePolicy policy = policies.policy(claim.getPolicyRef());
        BigDecimal needed = financials.calculation(claim, policy).mostPayable();
        java.util.Optional<BigDecimal> own = approvalLimits.limitFor(actor);
        if (own.isPresent() && needed.compareTo(own.get()) <= 0) {
            throw new IllegalArgumentException("The payout of " + Money.display(needed) + " is within your own approval"
                    + " limit; decide the claim yourself.");
        }
        claim.referUp(needed, actor.getUsername(), text.length() <= 500 ? text : text.substring(0, 500));
        history.record(WorkflowHistory.CLAIM, ref, claim.getCustomerName(), "Referred to a higher authority", previous,
                previous, "Needs approval authority of at least " + Money.display(needed) + ": " + text,
                actor.getUsername());
        return claim;
    }

    /**
     * §09-CLAIM: the assessor asks for evidence the claim cannot be assessed without ({reason}: what is needed). The
     * claim waits in Evidence Pending; nothing is decided or reserved differently meanwhile.
     */
    @Transactional
    public InsuranceClaim requestEvidence(String ref, String reason, AppUser actor) {
        InsuranceClaim claim = claim(ref);
        String previous = guard(claim, "request-evidence", actor);
        String text = trim(reason);
        if (text.length() < 5) {
            throw new IllegalArgumentException("Say what evidence is needed (at least 5 characters).");
        }
        if (text.length() > 500) {
            throw new IllegalArgumentException("Keep the evidence request to 500 characters.");
        }
        move(claim, EVIDENCE_PENDING);
        history.record(WorkflowHistory.CLAIM, ref, claim.getCustomerName(), "Evidence requested", previous,
                EVIDENCE_PENDING, text, actor.getUsername());
        return claim;
    }

    /** The evidence asked for has arrived ({note}: what was received); the claim goes back to Under Review. */
    @Transactional
    public InsuranceClaim evidenceReceived(String ref, String note, AppUser actor) {
        InsuranceClaim claim = claim(ref);
        String previous = guard(claim, "evidence-received", actor);
        String text = trim(note);
        if (text.length() < 5) {
            throw new IllegalArgumentException("Say what evidence was received (at least 5 characters).");
        }
        move(claim, UNDER_REVIEW);
        history.record(WorkflowHistory.CLAIM, ref, claim.getCustomerName(), "Evidence received", previous,
                UNDER_REVIEW, text.length() <= 500 ? text : text.substring(0, 500), actor.getUsername());
        return claim;
    }

    @Transactional
    public InsuranceClaim reject(String ref, String reason, AppUser actor) {
        InsuranceClaim claim = claim(ref);
        String previous = guard(claim, "reject", actor);
        String text = trim(reason);
        if (text.isEmpty()) {
            throw new IllegalArgumentException("Please enter a reason for rejecting this claim. The customer is told why.");
        }
        if (text.length() > 500) {
            throw new IllegalArgumentException("Keep the reason to 500 characters.");
        }
        claim.setRejectionReason(text);
        move(claim, REJECTED);
        claim.referUp(null, null, null);
        claim.resolve(actor.getUsername());
        recordDecision(claim, ClaimDecision.REJECTED, text, null, actor.getUsername());
        financials.reserve(claim, BigDecimal.ZERO, "Released: claim rejected", actor.getUsername());
        history.record(WorkflowHistory.CLAIM, ref, claim.getCustomerName(), "Rejected", previous, REJECTED,
                "Reason: " + text, actor.getUsername());
        publishDecision(Events.CLAIM_REJECTED, claim, text, actor);
        publishDecision(Events.CLAIM_DECLINED, claim, text, actor);
        return claim;
    }

    /**
     * Sends the payout instruction for an approved claim (or resends one that failed) to the payout rail. The claim
     * waits in Payout Sent: nothing is paid, posted or reinsured until the provider confirms settlement.
     */
    @Transactional
    public InsuranceClaim pay(String ref, AppUser actor) {
        InsuranceClaim claim = claim(ref);
        String previous = guard(claim, "pay", actor);
        if (!hasPayoutDetails(claim)) {
            throw new IllegalArgumentException("This claim has no payout details to pay to.");
        }
        if (PAYOUT_FAILED.equals(previous) && !claim.isPayoutVerified()) {
            throw new IllegalArgumentException("The last payout failed. Correct and verify the payee's payout details"
                    + " before sending it again.");
        }
        // The approved instruction is sent; a failed or returned one is replaced by a new instruction to the
        // corrected, re-verified payee, approved by whoever sends it (it names the instruction it replaces).
        PayoutInstruction instruction = payouts.of(PAYOUT_SOURCE, ref).stream()
                .filter(i -> PayoutInstruction.APPROVED.equals(i.getStatus())).findFirst()
                .orElseGet(() -> payouts.authorise(payoutRequest(claim), actor.getUsername()));
        payouts.submit(instruction, actor.getUsername());
        String reference = instruction.getRef();
        claim.sendPayout(reference);
        move(claim, PAYOUT_SENT);
        history.record(WorkflowHistory.CLAIM, ref, claim.getCustomerName(),
                PAYOUT_FAILED.equals(previous) ? "Payout Resent" : "Payout Sent", previous, PAYOUT_SENT,
                Money.display(claim.getPayoutAmount()) + " to " + claim.getPayeeName() + " by "
                        + claim.getPayeePayoutMethod() + " " + mask(claim.getPayeeAccountRef()) + " · " + reference
                        + " (bank " + instruction.getProviderReference() + ") · awaiting the provider's confirmation",
                actor.getUsername());
        return claim;
    }

    /**
     * A rejected claim, or an approved one whose payout has not been sent, is reviewed again (NS-SH05-004, §09): a
     * senior decision with a written reason. The earlier decision stays in the decision record and the history; an
     * approval's limit reservation is released and the case reserve is re-established at the cover.
     */
    @Transactional
    public InsuranceClaim reopen(String ref, String reason, AppUser actor) {
        InsuranceClaim claim = claim(ref);
        String previous = guard(claim, "reopen", actor);
        String text = trim(reason);
        if (text.length() < 10) {
            throw new IllegalArgumentException("Give the reason for reopening this claim (at least 10 characters).");
        }
        if (text.length() > 500) {
            throw new IllegalArgumentException("Keep the reason to 500 characters.");
        }
        if (CLOSED.equals(previous)) {
            return reopenClosed(claim, text, actor);
        }
        // The decision being set aside is kept in full (§09: reopening preserves the prior outcome), with the
        // reopening recorded against it, before the claim row is cleared for the new review.
        ClaimDecision setAside = decisions(ref).stream().filter(d -> d.getSupersededBy() == null)
                .reduce((first, second) -> second).orElse(null);
        ClaimDecision reopening = recordDecision(claim, ClaimDecision.REOPENED, text, null, actor.getUsername());
        if (setAside != null) {
            setAside.supersededBy(reopening.getSequenceNo());
        }
        if (APPROVED.equals(previous)) {
            // The approval is set aside before anything was sent: its limit reservation is given back and its
            // unsent payment instruction cancelled.
            financials.releaseLimit(claim, actor.getUsername());
            payouts.cancelUnsent(PAYOUT_SOURCE, ref, "Approval set aside on reopening: " + text, actor.getUsername());
        }
        claim.reopen();
        move(claim, UNDER_REVIEW);
        financials.reserve(claim, claim.getAmount(), "Re-established on reopening", actor.getUsername());
        history.record(WorkflowHistory.CLAIM, ref, claim.getCustomerName(), "Reopened", previous, UNDER_REVIEW,
                "Reason: " + text + (setAside == null ? "" : " · setting aside the " + setAside.getDecision().toLowerCase(Locale.ROOT)
                        + " of " + setAside.getDecidedAt().toLocalDate() + " by " + setAside.getDecidedBy()
                        + (setAside.getReason() == null ? "" : ": " + setAside.getReason())), actor.getUsername());
        return claim;
    }

    /**
     * §09-CLAIM: a closed claim is reopened to Paid so financial or recovery work can continue on it. The payment and
     * the decision stand; the close and why it is set aside stay in the history.
     */
    private InsuranceClaim reopenClosed(InsuranceClaim claim, String reason, AppUser actor) {
        String closed = (claim.getClosedAt() == null ? "" : " · closed " + claim.getClosedAt().toLocalDate()
                + (claim.getClosedBy() == null ? "" : " by " + claim.getClosedBy()));
        claim.reopenClosed();
        move(claim, PAID);
        history.record(WorkflowHistory.CLAIM, claim.getRef(), claim.getCustomerName(), "Reopened", CLOSED, PAID,
                "Reason: " + reason + closed + " · the payment and decision stand", actor.getUsername());
        return claim;
    }

    /**
     * Closes a settled claim (§09, NS-SH05-007). It needs no case reserve or limit reservation left, and no
     * reinsurance recovery still expected unless {@code retainRecovery} keeps it open apart from the claim, with
     * {@code note} saying why. The claim moves to Closed and drops out of the open work.
     */
    @Transactional
    public InsuranceClaim close(String ref, String note, boolean retainRecovery, AppUser actor) {
        InsuranceClaim claim = claim(ref);
        String previous = guard(claim, "close", actor);
        if (claim.getClosedAt() != null) {
            throw new IllegalArgumentException(ref + " is already closed.");
        }
        String text = trim(note);
        if (text.length() > 500) {
            throw new IllegalArgumentException("Keep the note to 500 characters.");
        }
        List<String> open = new ArrayList<>();
        if (claim.getReserveAmount() != null && claim.getReserveAmount().signum() != 0) {
            open.add("a case reserve of " + Money.display(claim.getReserveAmount()));
        }
        if (financials.reservedLimit(ref).signum() > 0) {
            open.add("a benefit-limit reservation of " + Money.display(financials.reservedLimit(ref)));
        }
        for (PayoutInstruction instruction : payouts.of(PAYOUT_SOURCE, ref)) {
            if (instruction.isExceptionOpen()) {
                open.add("payout exception " + instruction.getRef() + " (" + instruction.getStatus().toLowerCase(Locale.ROOT)
                        + ")");
            }
        }
        if (!open.isEmpty()) {
            throw new IllegalArgumentException("Cannot close " + ref + " while it still holds " + String.join(" and ", open)
                    + ".");
        }
        List<String> recoveries = em.createQuery("select r.ref from Recovery r where r.claimRef = :ref"
                + " and r.status = 'EXPECTED'", String.class).setParameter("ref", ref).getResultList();
        if (!recoveries.isEmpty() && (!retainRecovery || text.isEmpty())) {
            throw new IllegalArgumentException("Reinsurance recovery " + String.join(", ", recoveries) + " on " + ref
                    + " is still expected. Close once it is received, or keep it open on its own (retainRecovery)"
                    + " with a note saying why.");
        }
        claim.close(actor.getUsername(), text.isEmpty() ? null : text);
        move(claim, CLOSED);
        history.record(WorkflowHistory.CLAIM, ref, claim.getCustomerName(), "Closed", previous, CLOSED,
                "Financial tasks resolved" + (recoveries.isEmpty() ? "" : " · recovery " + String.join(", ", recoveries)
                        + " retained apart from the claim") + (text.isEmpty() ? "" : " · " + text),
                actor.getUsername());
        return claim;
    }

    /**
     * Links another claim on the same policy as the same event or a separate benefit (NS-SH05-001), with a note. The
     * link is kept for both claims; a separate benefit is no longer shown as a possible duplicate.
     */
    @Transactional
    public InsuranceClaim link(String ref, String relatedRef, String type, String note, AppUser actor) {
        if (!actor.hasPermissionTo("ASSESS_CLAIM")) {
            actor.validateHasPermissionTo("UPDATE_CLAIM");
        }
        InsuranceClaim claim = claim(ref);
        InsuranceClaim other = claim(required(relatedRef, "relatedRef"));
        String kind = trim(type).toUpperCase(Locale.ROOT);
        if (!Set.of(ClaimLedgers.Link.SAME_EVENT, ClaimLedgers.Link.SEPARATE_BENEFIT).contains(kind)) {
            throw new com.nsure.common.exception.InvalidFieldException("type", "type must be SAME_EVENT or SEPARATE_BENEFIT.");
        }
        if (claim.getRef().equals(other.getRef()) || claim.getPolicyRef() == null
                || !claim.getPolicyRef().equals(other.getPolicyRef())) {
            throw new IllegalArgumentException("Only two different claims on the same policy can be linked.");
        }
        String text = trim(note);
        if (text.length() < 5 || text.length() > 300) {
            throw new IllegalArgumentException("Say why the claims are linked (5 to 300 characters).");
        }
        if (financials.link(claim.getRef(), other.getRef()) != null) {
            throw new com.nsure.common.exception.ConflictException(ref + " and " + other.getRef() + " are already linked.");
        }
        em.persist(new ClaimLedgers.Link(claim.getRef(), other.getRef(), kind, text, actor.getUsername()));
        String label = ClaimLedgers.Link.SAME_EVENT.equals(kind) ? "the same event as" : "a separate benefit from";
        history.record(WorkflowHistory.CLAIM, ref, claim.getCustomerName(), "Linked", claim.getStatus(),
                claim.getStatus(), "Recorded as " + label + " " + other.getRef() + ": " + text, actor.getUsername());
        history.record(WorkflowHistory.CLAIM, other.getRef(), other.getCustomerName(), "Linked", other.getStatus(),
                other.getStatus(), "Recorded as " + label + " " + ref + ": " + text, actor.getUsername());
        return claim;
    }

    /** Every decision ever made on the claim, oldest first; a superseded one names the decision that set it aside. */
    public List<ClaimDecision> decisions(String claimRef) {
        return em.createQuery("select d from ClaimDecision d where d.claimRef = :ref order by d.sequenceNo",
                ClaimDecision.class).setParameter("ref", claimRef).getResultList();
    }

    private ClaimDecision recordDecision(InsuranceClaim claim, String decision, String reason, BigDecimal amount,
            String actor) {
        return recordDecision(claim, decision, reason, amount, actor, null);
    }

    /** Records a decision with the calculation it was made on; the trace is written once, with the row. */
    private ClaimDecision recordDecision(InsuranceClaim claim, String decision, String reason, BigDecimal amount,
            String actor, String calculation) {
        int next = decisions(claim.getRef()).stream().mapToInt(ClaimDecision::getSequenceNo).max().orElse(0) + 1;
        ClaimDecision row = new ClaimDecision(claim.getRef(), next, decision, reason, amount, actor);
        row.calculation(calculation);
        em.persist(row);
        return row;
    }

    /**
     * The covered life a claim is for (NS-SH05-001): by its id or name on the policy, defaulting to the policyholder.
     * A claim for another covered life pays that life's cover.
     */
    private void coveredLife(InsuranceClaim claim, InsurancePolicy policy, String requested) {
        String wanted = trim(requested);
        if (wanted.isEmpty()) {
            claim.coveredLife(null, policy.getCustomerName());
            return;
        }
        for (PolicyLifeCover life : financials.lives(policy)) {
            if (String.valueOf(life.getId()).equals(wanted) || wanted.equalsIgnoreCase(trim(life.getFullName()))) {
                claim.coveredLife(life.getId(), life.getFullName());
                if (life.getCoverAmount() != null && life.getCoverAmount().signum() > 0) {
                    claim.setAmount(life.getCoverAmount());
                }
                return;
            }
        }
        throw new IllegalArgumentException("Nobody called " + wanted + " is covered by policy " + policy.getRef() + ".");
    }

    /** The provider or bank failed or returned the payout: the claim waits for corrected, re-verified details. */
    @Transactional
    public InsuranceClaim payoutFailed(String ref, String reason, AppUser actor) {
        InsuranceClaim claim = claim(ref);
        String previous = guard(claim, "payout-failed", actor);
        String text = trim(reason);
        if (text.isEmpty()) {
            throw new IllegalArgumentException("Give the reason the provider gave for the failed or returned payout.");
        }
        if (text.length() > 500) {
            throw new IllegalArgumentException("The reason is too long.");
        }
        payouts.byReference(claim.getPayoutReference())
                .ifPresent(instruction -> payouts.failManually(instruction, text, actor.getUsername()));
        claim.clearPayoutVerification();
        move(claim, PAYOUT_FAILED);
        history.record(WorkflowHistory.CLAIM, ref, claim.getCustomerName(), "Payout Failed", previous, PAYOUT_FAILED,
                claim.getPayoutReference() + " · " + text + " · payout details need verifying again",
                actor.getUsername());
        return claim;
    }

    /**
     * The provider confirms the payout settled: only now is the claim Paid and ClaimPaid raised. A confirmation that
     * names another payout reference is refused, so an old instruction cannot settle a resent one.
     */
    @Transactional
    public InsuranceClaim confirmPayout(String ref, String providerReference, AppUser actor) {
        InsuranceClaim claim = claim(ref);
        String previous = guard(claim, "confirm-payout", actor);
        String confirmed = trim(providerReference);
        boolean sameInstruction = confirmed.isEmpty() || confirmed.equals(claim.getPayoutReference())
                || payouts.byReference(confirmed).map(i -> i.getRef().equals(claim.getPayoutReference())).orElse(false);
        if (!sameInstruction) {
            throw new IllegalArgumentException("This confirmation is for " + confirmed + ", but the payout in flight"
                    + " on " + ref + " is " + claim.getPayoutReference() + ".");
        }
        String reference = claim.getPayoutReference();
        payouts.byReference(reference).ifPresent(instruction -> payouts.settleManually(instruction, actor.getUsername()));
        settle(claim, previous, reference, actor.getUsername());
        return claim;
    }

    /** The settlement's effects, whoever confirmed it: limit consumed, reserve released, Paid, ClaimPaid. */
    private void settle(InsuranceClaim claim, String previous, String reference, String actor) {
        String ref = claim.getRef();
        claim.confirmPayout();
        financials.consume(claim, actor);
        financials.reserve(claim, BigDecimal.ZERO, "Released: payout settled", actor);
        move(claim, PAID);
        history.record(WorkflowHistory.CLAIM, ref, claim.getCustomerName(), "Paid", previous, PAID,
                Money.display(claim.getPayoutAmount()) + " to " + claim.getPayeeName() + " by "
                        + claim.getPayeePayoutMethod() + " " + mask(claim.getPayeeAccountRef()) + " · " + reference
                        + " · settlement confirmed",
                actor);
        Map<String, Object> paid = new LinkedHashMap<>();
        paid.put("claimRef", ref);
        paid.put("policyRef", claim.getPolicyRef());
        paid.put("customerName", claim.getCustomerName());
        paid.put("product", claim.getProduct());
        paid.put("amount", claim.getPayoutAmount().toPlainString());
        paid.put("payoutRef", reference);
        outbox.publish(Events.CLAIM_PAID, ref, paid, actor);
        outbox.publish(Events.CLAIM_PAYMENT_SETTLED, ref, paid, actor);
        if (claim.getPolicyRef() != null) {
            policies.terminateIfClaimEndsCover(policies.policy(claim.getPolicyRef()), claim, actor);
        }
    }

    // ── the payout rail's answers (PayoutService → ClaimPayoutHandler) ────────────────────────────

    /** The bank settled the instruction in flight: the claim is Paid, exactly as a confirmed settlement. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void settledByRail(PayoutInstruction instruction, String actor) {
        InsuranceClaim claim = claim(instruction.getSourceRef());
        if (!PAYOUT_SENT.equals(claim.getStatus()) || !instruction.getRef().equals(claim.getPayoutReference())) {
            history.record(WorkflowHistory.CLAIM, claim.getRef(), claim.getCustomerName(), "Payout Notice",
                    claim.getStatus(), claim.getStatus(), "Bank settled " + instruction.getRef()
                            + ", which is not the payout in flight; see the payout exception queue", actor);
            return;
        }
        settle(claim, PAYOUT_SENT, instruction.getRef(), actor);
    }

    /** The bank refused the instruction in flight: unpaid, payee details to be corrected and re-verified. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void failedByRail(PayoutInstruction instruction, String reason, String actor) {
        InsuranceClaim claim = claim(instruction.getSourceRef());
        if (!PAYOUT_SENT.equals(claim.getStatus()) || !instruction.getRef().equals(claim.getPayoutReference())) {
            return;
        }
        claim.clearPayoutVerification();
        move(claim, PAYOUT_FAILED);
        history.record(WorkflowHistory.CLAIM, claim.getRef(), claim.getCustomerName(), "Payout Failed", PAYOUT_SENT,
                PAYOUT_FAILED, instruction.getRef() + " · " + reason + " · payout details need verifying again", actor);
    }

    /**
     * A settled payout came back (§09): the claim is unpaid again. The limit consumption is reversed by a corrective
     * entry, the amount reserved again and the case reserve re-established; a new instruction to verified details is
     * needed. ClaimPaymentReturned is raised so finance and reinsurance can follow the reversal.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void returnedByRail(PayoutInstruction instruction, String reason, String actor) {
        InsuranceClaim claim = claim(instruction.getSourceRef());
        if (!SETTLED.contains(claim.getStatus()) || !instruction.getRef().equals(claim.getPayoutReference())) {
            return;
        }
        String previous = claim.getStatus();
        financials.reverseConsumption(claim, instruction.getRef(), actor);
        financials.reserve(claim, claim.getPayoutAmount(), "Re-established: payout " + instruction.getRef()
                + " returned by the bank", actor);
        claim.payoutReturned();
        claim.clearPayoutVerification();
        move(claim, PAYOUT_FAILED);
        history.record(WorkflowHistory.CLAIM, claim.getRef(), claim.getCustomerName(), "Payout Returned", previous,
                PAYOUT_FAILED, instruction.getRef() + " returned after settlement" + (CLOSED.equals(previous)
                        ? " (the claim is no longer closed)" : "") + " · " + reason
                        + " · limit consumption reversed; a new instruction to verified details is needed", actor);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("claimRef", claim.getRef());
        data.put("policyRef", claim.getPolicyRef());
        data.put("amount", claim.getPayoutAmount().toPlainString());
        data.put("instructionRef", instruction.getRef());
        data.put("reason", reason.length() <= 200 ? reason : reason.substring(0, 200));
        outbox.publish(Events.CLAIM_PAYMENT_RETURNED, claim.getRef(), data, actor);
    }

    /** The benefit calculation as kept with a decision: steps, amounts, version and an input hash (NS-SH03-005). */
    private static String trace(InsuranceClaim claim, ClaimFinancials.Calculation calc, BigDecimal payout) {
        StringBuilder lines = new StringBuilder();
        for (ClaimFinancials.CalcLine line : calc.lines()) {
            if (!lines.isEmpty()) {
                lines.append(',');
            }
            lines.append("{\"label\":").append(json(line.label())).append(",\"amount\":\"")
                    .append(line.amount().toPlainString()).append("\",\"reason\":").append(json(line.reason())).append('}');
        }
        String inputs = claim.getRef() + "|" + claim.getPolicyRef() + "|" + calc.eventDate() + "|"
                + calc.sumAssured().toPlainString() + "|" + calc.deductions().toPlainString() + "|"
                + calc.limitRemaining().toPlainString() + "|" + calc.version();
        return "{\"version\":" + json(calc.version()) + ",\"eventDate\":" + json(String.valueOf(calc.eventDate()))
                + ",\"lines\":[" + lines + "],\"eligible\":\"" + calc.eligible().toPlainString()
                + "\",\"limitRemaining\":\"" + calc.limitRemaining().toPlainString() + "\",\"mostPayable\":\""
                + calc.mostPayable().toPlainString() + "\",\"payout\":\"" + payout.toPlainString()
                + "\",\"exclusions\":" + json(calc.exclusions()) + ",\"inputHash\":\"" + ProductRelease.sha256(inputs)
                + "\",\"calculatedAt\":\"" + LocalDateTime.now().withNano(0) + "\"}";
    }

    private static String json(String value) {
        if (value == null) {
            return "null";
        }
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ") + "\"";
    }

    private PayoutService.Request payoutRequest(InsuranceClaim claim) {
        return new PayoutService.Request(PAYOUT_SOURCE, claim.getRef(), claim.getPolicyRef(), claim.getPayeeName(),
                claim.getPayeePayoutMethod(), claim.getPayeeAccountRef(),
                claim.getPayoutAmount() == null ? claim.getAmount() : claim.getPayoutAmount(), com.nsure.common.InsurerCurrency.code());
    }

    InsuranceClaim claim(String ref) {
        InsuranceClaim claim = em.createQuery("select c from InsuranceClaim c where c.ref = :ref", InsuranceClaim.class)
                .setParameter("ref", ref)
                .getResultStream()
                .findFirst()
                .orElseThrow(() -> new NotFoundException("Claim " + ref + " not found"));
        portfolioScope.access().requireClaim(claim);
        return claim;
    }

    /** The guard order of the demo server's state machine: known action, legal from here, then permission. */
    private String guard(InsuranceClaim claim, String action, AppUser actor) {
        com.nsure.common.ExpectedVersion.require("Claim " + claim.getRef(), claim.getRowVersion());
        String state = claim.getStatus();
        Lifecycle.Transition transition = LIFECYCLE.find(action, state);
        if (transition == null || transition.bySystem()) {
            List<String> allowed = allowedActions(state);
            throw new IllegalArgumentException("Cannot " + action + " a claim that is " + state
                    + ". Allowed from here: " + (allowed.isEmpty() ? "nothing" : String.join(", ", allowed)));
        }
        actor.validateHasPermissionTo(transition.permission());
        return state;
    }

    // ── the five checks (demo server claim_validator / stp_checks DEFAULT_CHECKS) ──────────────────

    private boolean runChecks(InsuranceClaim claim, InsurancePolicy policy) {
        LocalDate event;
        try {
            event = LocalDate.parse(trim(claim.getEventDate()));
        } catch (DateTimeParseException e) {
            // Claims recorded before the workflow existed may have no event date to check against.
            throw new IllegalArgumentException(claim.getRef() + " has no valid date of the event, so its checks cannot run.");
        }
        LocalDate start = policy.getCoverStartDate();
        // 1. Policy Active: cover was in force on the date of the event (NS-SH05-002, AT-SH05-01). It is judged on
        //    the event date, not on the policy's status today, so a claim reported after a lapse or cancellation is
        //    assessed on the cover that applied when the event happened.
        boolean active = coverInForceOn(policy, event);
        // NS-IL04-003/004: a claim for a named insured life needs that life covered on the event date, and its
        // waiting period runs from the life's own start (a dependant added mid-term waits from when they joined).
        PolicyLifeCover life = claim.getCoveredLifeId() == null ? null : em.find(PolicyLifeCover.class, claim.getCoveredLifeId());
        if (life != null && !life.coveredOn(event)) {
            active = false;
        }
        LocalDate waitingFrom = start;
        if (life != null && life.getWaitingPeriodStart() != null && start != null
                && life.getWaitingPeriodStart().isAfter(start)) {
            waitingFrom = life.getWaitingPeriodStart();
        }
        // 2. Waiting Period: the event is at least the product's waiting period after cover (or the life's) started.
        boolean waited = waitingFrom != null
                && ChronoUnit.DAYS.between(waitingFrom, event) >= policies.terms(policy).getWaitingPeriodDays();
        // 3. Premiums Paid: the event is on or after the cover start (premiums paid before then bought no cover
        //    for it), and the policy was paid up to it or the event fell within the grace period.
        boolean paid = start != null && !event.isBefore(start)
                && ((policy.getNextPremiumDue() != null && !policy.getNextPremiumDue().isBefore(event))
                        || (policy.getGracePeriodEnd() != null && !policy.getGracePeriodEnd().isBefore(event)));
        // 4. Beneficiary Match: the claimant was a beneficiary registered on the policy on the event date
        //    (NS-SH05-002): someone added after the event does not match, someone removed after it still does.
        String claimant = normalise(claim.getClaimantName());
        boolean beneficiary = policies.beneficiariesOn(policy, event).stream()
                .anyMatch(row -> normalise(row.getFullName()).equals(claimant));
        // 5. No Duplicate: no earlier claim, not rejected, on this policy for the same event (same date and claim
        //    type). Two hospital stays on one policy are two events, so both pass; a later duplicate never makes
        //    the earlier claim fail.
        boolean unique = em.createQuery(
                        "select count(c) from InsuranceClaim c where c.policyRef = :policy and c.status <> :rejected"
                                + " and c.eventDate = :event and c.claimType = :type and c.id < :id", Long.class)
                .setParameter("policy", policy.getRef())
                .setParameter("rejected", REJECTED)
                .setParameter("event", claim.getEventDate())
                .setParameter("type", claim.getClaimType())
                .setParameter("id", claim.getId())
                .getSingleResult() == 0;
        claim.setCheckPolicyActive(result(active));
        claim.setCheckWaitingPeriod(result(waited));
        claim.setCheckPremiumsPaid(result(paid));
        claim.setCheckBeneficiaryMatch(result(beneficiary));
        claim.setCheckNoDuplicate(result(unique));
        claim.setCheckRulesVersion(CHECK_RULES_VERSION);
        return active && waited && paid && beneficiary && unique;
    }

    /**
     * Whether cover was in force on {@code event}: cover had started by then, and no change that ends cover
     * (cancelled, lapsed, no cover, expired, claimed) is recorded before that day, unless a later change before the
     * event restored it. Cover that ends on a day still covers events that day; cover restored on a day covers events
     * from that day. Policies with no recorded changes fall back to having started cover.
     */
    private boolean coverInForceOn(InsurancePolicy policy, LocalDate event) {
        LocalDate start = policy.getCoverStartDate();
        if (start == null || start.isAfter(event)) {
            return false;
        }
        String last = stateOn(policy, event);
        return last == null || PolicyWorkflow.IN_COVER.contains(last);
    }

    /**
     * Whether the policy's cover was in force on {@code day}, judged on its effective-dated history rather than its
     * status today (NS-SH05-002): for other benefit engines, e.g. Care Cash admissions.
     */
    public boolean coverInForceOnDate(InsurancePolicy policy, LocalDate day) {
        return coverInForceOn(policy, day);
    }

    /** The policy's state in force on {@code day} (Active when no change is recorded since cover started). */
    public String policyStateOn(InsurancePolicy policy, LocalDate day) {
        LocalDate start = policy.getCoverStartDate();
        if (start == null || start.isAfter(day)) {
            return "Not yet in cover";
        }
        String state = stateOn(policy, day);
        return state == null ? PolicyWorkflow.ACTIVE : state;
    }

    /**
     * The policy state in force on {@code event}: the last change effective on or before it, or null when no change
     * is recorded (the policy has simply been in force since cover started).
     */
    private String stateOn(InsurancePolicy policy, LocalDate event) {
        // NS-DAT-002: the state in force on the event date is the last change *effective* on or before it, whenever
        // it was recorded. A cover end recorded late (a returned premium noticed weeks after grace ran out) still
        // applies from the day it took effect, and a reinstatement after the event does not reach back to it.
        List<WorkflowLog> changes = new ArrayList<>(em.createQuery("select h from WorkflowLog h where h.entityType = :type"
                        + " and h.entityRef = :ref", WorkflowLog.class)
                .setParameter("type", WorkflowHistory.POLICY)
                .setParameter("ref", policy.getRef())
                .getResultList());
        changes.sort(java.util.Comparator.comparing(WorkflowLog::getEffectiveDate)
                .thenComparing(WorkflowLog::getPerformedAt).thenComparing(WorkflowLog::getId));
        String last = null;
        for (WorkflowLog change : changes) {
            String to = change.getNewState();
            if (to == null || to.equals(change.getPreviousState()) || change.getPerformedAt() == null) {
                continue;
            }
            if (!change.getEffectiveDate().isAfter(event)) {
                last = to;
            }
        }
        return last;
    }

    /**
     * The cover reconstructed as at the claim's event date (NS-SH05-002, SH05 event-date cover view): the policy's
     * state then, cover start and waiting period, the cover amount claimed, the premium position and the
     * beneficiaries designated on that day. Null when the claim has no policy or no valid event date.
     */
    public PortfolioViews.EventCoverView eventCover(InsuranceClaim claim) {
        if (trim(claim.getPolicyRef()).isEmpty()) {
            return null;
        }
        LocalDate event;
        try {
            event = LocalDate.parse(trim(claim.getEventDate()));
        } catch (DateTimeParseException e) {
            return null;
        }
        InsurancePolicy policy = policies.policy(claim.getPolicyRef());
        LocalDate start = policy.getCoverStartDate();
        String state = start == null || start.isAfter(event) ? "Not yet in cover" : stateOn(policy, event);
        int waiting = policies.terms(policy).getWaitingPeriodDays();
        return new PortfolioViews.EventCoverView(event.toString(), state == null ? PolicyWorkflow.ACTIVE : state,
                coverInForceOn(policy, event), start == null ? null : start.toString(), waiting,
                start == null ? null : start.plusDays(waiting).toString(), claim.getAmount(),
                policy.getNextPremiumDue() == null ? null : policy.getNextPremiumDue().toString(),
                policy.getGracePeriodEnd() == null ? null : policy.getGracePeriodEnd().toString(),
                policies.beneficiariesOn(policy, event).stream().map(PolicyBeneficiary::getFullName).toList());
    }

    /** Checks that decide whether there was valid cover for the event. A failure cannot be overridden. */
    static final List<String> HARD_CHECKS = List.of("Policy Active", "Waiting Period", "Premiums Paid");
    /** Checks with real exceptions; a claim may be approved despite a failure, with a recorded reason. */
    static final List<String> SOFT_CHECKS = List.of("Beneficiary Match", "No Duplicate");

    /** The hard checks that stop this claim being recommended or approved: failed, or never run. */
    static List<String> blockingChecks(InsuranceClaim claim) {
        Map<String, String> results = results(claim);
        return HARD_CHECKS.stream().filter(name -> !PASS.equals(results.get(name))).toList();
    }

    /** The soft checks that failed, so approving needs a reason. */
    static List<String> failedSoftChecks(InsuranceClaim claim) {
        Map<String, String> results = results(claim);
        return SOFT_CHECKS.stream().filter(name -> FAIL.equals(results.get(name))).toList();
    }

    /**
     * Why an approved or paid claim needs an audit: it went through although a hard check failed, or with no
     * checks run at all. Null otherwise (a soft-check override with its reason is the rule working, not a flag).
     */
    static String auditFlag(InsuranceClaim claim) {
        if (!APPROVED.equals(claim.getStatus()) && !SETTLED.contains(claim.getStatus())) {
            return null;
        }
        Map<String, String> results = results(claim);
        String done = SETTLED.contains(claim.getStatus()) ? "Paid" : "Approved";
        if (results.values().stream().allMatch(r -> NOT_RUN.equals(r) || "Pending".equals(r))) {
            return done + " without checks";
        }
        List<String> failed = HARD_CHECKS.stream().filter(name -> FAIL.equals(results.get(name))).toList();
        return failed.isEmpty() ? null : done + " despite failed checks: " + String.join(", ", failed);
    }

    /** Refuses to move a claim towards payout while a hard check has failed or not run. */
    private static void requireCover(InsuranceClaim claim, String action) {
        List<String> blocking = blockingChecks(claim);
        if (blocking.isEmpty()) {
            return;
        }
        Map<String, String> results = results(claim);
        if (blocking.stream().allMatch(name -> "Pending".equals(results.get(name)))) {
            throw new IllegalArgumentException("Cannot " + action + " " + claim.getRef() + ": its checks have not "
                    + "run. Re-run the checks first.");
        }
        throw new IllegalArgumentException("Cannot " + action + " " + claim.getRef() + ": " + String.join(", ", blocking)
                + " failed, so there was no valid cover for this event and the "
                + "claim can only be rejected. If the policy or claim details were wrong, correct them and re-run the checks.");
    }

    /**
     * The check rules in force; bump it when a check changes so stored results are re-run once (ClaimCheckRefresh).
     * 2: Premiums Paid fails an event before cover started; No Duplicate means an earlier claim for the same event.
     */
    static final int CHECK_RULES_VERSION = 2;

    /** A check with no result on a decided claim: it never ran, and now never will. */
    static final String NOT_RUN = "Not run";

    /**
     * Each check's result. One that has not run is "Pending" while the claim is open, and "Not run" once it is
     * decided (claims recorded before the checks existed, with no event date to check against).
     */
    static Map<String, String> results(InsuranceClaim claim) {
        String none = claim.getStatus() == null || OPEN_STATES.contains(claim.getStatus()) ? "Pending" : NOT_RUN;
        Map<String, String> results = new LinkedHashMap<>();
        results.put("Policy Active", orElse(claim.getCheckPolicyActive(), none));
        results.put("Waiting Period", orElse(claim.getCheckWaitingPeriod(), none));
        results.put("Premiums Paid", orElse(claim.getCheckPremiumsPaid(), none));
        results.put("Beneficiary Match", orElse(claim.getCheckBeneficiaryMatch(), none));
        results.put("No Duplicate", orElse(claim.getCheckNoDuplicate(), none));
        return results;
    }

    /**
     * Re-runs the checks on a claim whose stored results came from older check rules, in any state, and records
     * what changed. Never moves the claim: a decided claim keeps its decision, and an audit flag shows if the
     * corrected results say it should not have gone through. Returns the changes, or nothing if there was nothing
     * to re-run (no event date or no policy).
     */
    @Transactional
    public List<String> refreshChecks(Long claimId) {
        InsuranceClaim claim = em.find(InsuranceClaim.class, claimId);
        if (claim == null || claim.getCheckRulesVersion() >= CHECK_RULES_VERSION
                || trim(claim.getEventDate()).isEmpty() || trim(claim.getPolicyRef()).isEmpty()) {
            return List.of();
        }
        InsurancePolicy policy = em.createQuery("select p from InsurancePolicy p where p.ref = :ref", InsurancePolicy.class)
                .setParameter("ref", claim.getPolicyRef())
                .getResultStream()
                .findFirst()
                .orElse(null);
        if (policy == null) {
            return List.of();
        }
        Map<String, String> before = results(claim);
        runChecks(claim, policy);
        Map<String, String> after = results(claim);
        List<String> changed = new ArrayList<>();
        after.forEach((name, result) -> {
            if (!result.equals(before.get(name))) {
                changed.add(name + ": " + before.get(name) + " → " + result);
            }
        });
        history.record(WorkflowHistory.CLAIM, claim.getRef(), claim.getCustomerName(), "Checks Re-run",
                claim.getStatus(), claim.getStatus(), "Check rules updated · "
                        + (changed.isEmpty() ? "no change" : String.join("; ", changed)), WorkflowHistory.SYSTEM);
        return changed;
    }

    /** Claims whose stored check results came from older rules and can be re-run, for ClaimCheckRefresh. */
    @Transactional(readOnly = true)
    public List<Long> claimsWithOldCheckResults() {
        return em.createQuery("select c.id from InsuranceClaim c where c.checkRulesVersion < :version"
                        + " and c.eventDate is not null and c.eventDate <> '' and c.policyRef is not null"
                        + " and c.policyRef <> '' order by c.id", Long.class)
                .setParameter("version", CHECK_RULES_VERSION)
                .getResultList();
    }

    private static List<String> failedChecks(InsuranceClaim claim) {
        return results(claim).entrySet().stream()
                .filter(entry -> FAIL.equals(entry.getValue()))
                .map(Map.Entry::getKey)
                .toList();
    }

    /** The beneficiary named as the claimant, else the primary one, else the first (demo server payee.py). */
    private void payeeFromBeneficiary(InsuranceClaim claim, InsurancePolicy policy) {
        // The beneficiaries designated when the event happened, not any added since (NS-SH05-002).
        List<PolicyBeneficiary> rows = policies.beneficiariesOn(policy, LocalDate.parse(claim.getEventDate()));
        String claimant = normalise(claim.getClaimantName());
        rows.stream().filter(row -> normalise(row.getFullName()).equals(claimant)).findFirst()
                .or(() -> rows.stream().filter(PolicyBeneficiary::isPrimary).findFirst())
                .or(() -> rows.stream().findFirst())
                .ifPresent(row -> {
                    claim.setPayeeName(row.getFullName());
                    claim.setPayeeRelationship(row.getRelationship());
                    claim.setPayeeMobile(row.getMobile());
                    claim.setPayeePayoutMethod(row.getPayoutMethod());
                    claim.setPayeeAccountRef(row.getAccountRef());
                    claim.setPayeeSource("Registered Beneficiary");
                    if (row.payoutIndependentlyVerified()) {
                        claim.verifyPayout(row.getPayoutVerifiedBy());
                    } else if (!trim(row.getAccountRef()).isEmpty()) {
                        // Entered by staff and not yet confirmed: the claim must not treat the copy as verified.
                        claim.clearPayoutVerification();
                        claim.payeeChangedBy(trim(row.getPayoutEnteredBy()).isEmpty() ? "staff" : row.getPayoutEnteredBy());
                    }
                });
    }

    static boolean hasPayoutDetails(InsuranceClaim claim) {
        return !trim(claim.getPayeeName()).isEmpty() && !trim(claim.getPayeePayoutMethod()).isEmpty()
                && !trim(claim.getPayeeAccountRef()).isEmpty();
    }

    private static void requireOpen(InsuranceClaim claim, String message) {
        if (!OPEN_STATES.contains(claim.getStatus())) {
            throw new IllegalArgumentException(message + "; " + claim.getRef() + " is " + claim.getStatus() + ".");
        }
    }

    /** Race-free claim reference (spec 01 BR-59). */
    private String nextRef() {
        return references.next("CLM-", 4, () -> references.highest("InsuranceClaim", "CLM-"));
    }

    private static LocalDate eventDate(String value) {
        LocalDate date;
        try {
            date = LocalDate.parse(required(value, "eventDate"));
        } catch (DateTimeParseException e) {
            throw new com.nsure.common.exception.InvalidFieldException("eventDate",
                    "Date of the event must be a date like 2026-04-12.");
        }
        if (date.isAfter(com.nsure.common.BusinessTime.today())) {
            throw new IllegalArgumentException("The date of the event cannot be in the future");
        }
        return date;
    }

    private static String required(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new com.nsure.common.exception.InvalidFieldException(field, field + " is required");
        }
        return value.trim();
    }

    private static String result(boolean passed) {
        return passed ? PASS : FAIL;
    }

    private static String orElse(String value, String none) {
        return value == null ? none : value;
    }

    private static String normalise(String text) {
        return String.join(" ", trim(text).toLowerCase(Locale.ROOT).split("\\s+"));
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private static String blankToNull(String value) {
        return trim(value).isEmpty() ? null : value.trim();
    }

    /** The workflow log keeps up to 1,000 characters of detail; the full reasons are on the claim. */
    private static String clip(String details) {
        return details.length() <= 1000 ? details : details.substring(0, 999) + "…";
    }

    /** Account numbers in the log show only their last four characters. */
    private static String mask(String account) {
        String value = trim(account);
        return value.length() <= 4 ? value : "•••" + value.substring(value.length() - 4);
    }
}
