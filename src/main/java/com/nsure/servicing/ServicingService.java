package com.nsure.servicing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nsure.audit.evidence.EvidenceChain;
import com.nsure.common.Money;
import com.nsure.common.exception.ConflictException;
import com.nsure.common.exception.NotFoundException;
import com.nsure.integration.Events;
import com.nsure.integration.Outbox;
import com.nsure.portfolio.CoverTier;
import com.nsure.portfolio.CustomerAccount;
import com.nsure.portfolio.InsuranceClaim;
import com.nsure.portfolio.InsurancePolicy;
import com.nsure.portfolio.PolicyLifeCover;
import com.nsure.portfolio.PolicyWorkflow;
import com.nsure.portfolio.ReferenceNumbers;
import com.nsure.portfolio.WorkflowHistory;
import com.nsure.rating.RateTableService;
import com.nsure.reinsurance.Treaty;
import com.nsure.security.domain.AppUser;
import com.nsure.security.exception.NoAuthorizationException;
import com.nsure.security.service.PlatformSecurityContext;
import com.nsure.servicing.ServicingRecords.BenefitEvent;
import com.nsure.servicing.ServicingRecords.BenefitRule;
import com.nsure.servicing.ServicingRecords.Endorsement;
import com.nsure.servicing.ServicingRecords.LifeReview;
import com.nsure.servicing.ServicingRecords.ServicingRule;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.Period;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * IL03 policy administration and IL04 family administration (Nsure Life NS-IL03-002..006, NS-IL04-001..006).
 *
 * <p>An endorsement is previewed before it changes anything: old and new cover, the premium adjustment and the
 * commission and reinsurance effects. A material increase in risk goes to underwriting, a backdated or ownership
 * change needs a second person, and a backdated change that crosses a paid claim is held for impact review.
 * Contractual benefits (cashback, return of premium, maturity, surrender, paid-up) exist only where the product has
 * a rule for them; the benefit run raises each one when it falls due. Insured lives are dated: a removed life keeps
 * its history, and a life added again keeps its original waiting-period start.
 */
@Service
public class ServicingService {

    public static final String PAYER = "PAYER";
    public static final String OWNERSHIP = "OWNERSHIP";
    public static final String SUM_ASSURED = "SUM_ASSURED";
    public static final String FREQUENCY = "FREQUENCY";
    public static final String ADD_LIFE = "ADD_LIFE";
    public static final String REMOVE_LIFE = "REMOVE_LIFE";
    public static final String REPLACE_LIFE = "REPLACE_LIFE";
    /** NS-IL03-002: the policyholder's contact details (email, mobile) changed as an effective-dated endorsement. */
    public static final String CONTACT = "CONTACT";
    /** NS-IL03-002: a rider added through the endorsement flow. */
    public static final String RIDER = "RIDER";
    /** NS-IL03-002: a beneficiary change kept as an endorsement, optionally linked to a party. */
    public static final String BENEFICIARY = "BENEFICIARY";
    static final List<String> TYPES = List.of(PAYER, OWNERSHIP, SUM_ASSURED, FREQUENCY, ADD_LIFE, REMOVE_LIFE,
            REPLACE_LIFE, CONTACT, RIDER, BENEFICIARY);

    static final String APPLIED = "APPLIED";
    static final String PENDING_APPROVAL = "PENDING_APPROVAL";
    static final String REFERRED_UNDERWRITING = "REFERRED_UNDERWRITING";
    static final String IMPACT_REVIEW = "IMPACT_REVIEW";
    static final String REJECTED = "REJECTED";
    private static final Set<String> HELD = Set.of(PENDING_APPROVAL, REFERRED_UNDERWRITING, IMPACT_REVIEW);

    static final String CASHBACK = "CASHBACK";
    static final String RETURN_OF_PREMIUM = "RETURN_OF_PREMIUM";
    static final String MATURITY = "MATURITY";
    static final String SURRENDER = "SURRENDER";
    static final String PAID_UP = "PAID_UP";
    static final Set<String> BENEFIT_TYPES = Set.of(CASHBACK, RETURN_OF_PREMIUM, MATURITY, SURRENDER, PAID_UP);

    static final String DUE = "DUE";
    static final String APPROVED = "APPROVED";
    static final String DECLINED = "DECLINED";
    static final String PAID = "PAID";

    private static final Map<String, Integer> FREQUENCY_MONTHS = Map.of("MONTHLY", 1, "QUARTERLY", 3,
            "SEMI_ANNUAL", 6, "ANNUAL", 12);
    private static final Set<String> IN_FORCE = PolicyWorkflow.IN_FORCE;
    /** Causes a reasoned termination may give (IL03 records and workspace). */
    static final List<String> TERMINATION_CAUSES = List.of("DEATH", "CANCELLATION", "EXPIRY", "MATURITY", "OTHER");
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private final EntityManager em;
    private final PlatformSecurityContext security;
    private final Outbox outbox;
    private final ReferenceNumbers numbers;
    private final EvidenceChain audit;
    private final WorkflowHistory history;
    private final PolicyWorkflow workflow;
    private final RateTableService rates;
    private final ObjectMapper mapper;
    /** Endorsement premium adjustments are billed on the next instalment (NS-IL04-003). */
    private final com.nsure.collections.BillingService billing;
    private final com.nsure.portfolio.LifeConsents consents;
    private final org.springframework.beans.factory.ObjectProvider<com.nsure.underwriting.UnderwritingService> underwriting;
    /** NS-IL03-005: contractual benefits are assessed through the SH05 claims service's event-date cover check. */
    private final org.springframework.beans.factory.ObjectProvider<com.nsure.portfolio.ClaimWorkflow> claims;
    /** NS-IL03-005: benefit rule changes need a second person's approval ({@code nsure.servicing.benefit-rule-approval}). */
    private final boolean benefitRuleApproval;

    public ServicingService(EntityManager em, PlatformSecurityContext security, Outbox outbox,
            ReferenceNumbers numbers, EvidenceChain audit, WorkflowHistory history, PolicyWorkflow workflow,
            RateTableService rates, ObjectMapper mapper, com.nsure.collections.BillingService billing,
            com.nsure.portfolio.LifeConsents consents,
            org.springframework.beans.factory.ObjectProvider<com.nsure.underwriting.UnderwritingService> underwriting,
            org.springframework.beans.factory.ObjectProvider<com.nsure.portfolio.ClaimWorkflow> claims,
            @org.springframework.beans.factory.annotation.Value("${nsure.servicing.benefit-rule-approval:true}")
            boolean benefitRuleApproval) {
        this.claims = claims;
        this.benefitRuleApproval = benefitRuleApproval;
        this.underwriting = underwriting;
        this.billing = billing;
        this.consents = consents;
        this.em = em;
        this.security = security;
        this.outbox = outbox;
        this.numbers = numbers;
        this.audit = audit;
        this.history = history;
        this.workflow = workflow;
        this.rates = rates;
        this.mapper = mapper;
    }

    // ── the servicing view ────────────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public ServicingViews.ServicingView view(String policyRef) {
        user("READ_SERVICING");
        InsurancePolicy policy = workflow.policy(policyRef);
        List<BenefitRule> rules = benefitRules(policy.getProduct());
        List<String> offered = rules.stream().map(r -> r.benefitType).sorted().toList();
        com.nsure.portfolio.InceptionSnapshot inception = em.createQuery("select s from InceptionSnapshot s"
                + " where s.policyRef = :ref", com.nsure.portfolio.InceptionSnapshot.class)
                .setParameter("ref", policyRef).getResultStream().findFirst().orElse(null);
        return new ServicingViews.ServicingView(
                policyView(policy),
                lives(policy).stream().map(this::lifeView).toList(),
                em.createQuery("select e from Endorsement e where e.policyRef = :ref order by e.id desc", Endorsement.class)
                        .setParameter("ref", policyRef).getResultList().stream().map(e -> endorsementView(e, policy))
                        .toList(),
                offered,
                offered.contains(SURRENDER),
                offered.contains(PAID_UP),
                schedule(policy, rules),
                em.createQuery("select b from BenefitEvent b where b.policyRef = :ref order by b.dueDate desc",
                                BenefitEvent.class)
                        .setParameter("ref", policyRef).getResultList().stream().map(this::benefitView).toList(),
                em.createQuery("select r from LifeReview r where r.policyRef = :ref order by r.dueDate", LifeReview.class)
                        .setParameter("ref", policyRef).getResultList().stream().map(this::reviewView).toList(),
                TYPES,
                roster(policy),
                em.createQuery("select b from PolicyBeneficiary b where b.policy = :policy order by b.effectiveFrom,"
                                + " b.id", com.nsure.portfolio.PolicyBeneficiary.class)
                        .setParameter("policy", policy).getResultList().stream()
                        .map(b -> new ServicingViews.BeneficiaryEpisode(b.getFullName(), b.getRelationship(),
                                b.isPrimary(), b.getEffectiveFrom(), b.getRemovedFrom(), b.getRemovedBy()))
                        .toList(),
                consentViews(policy),
                inception == null ? null : readTree(inception.getSnapshot()),
                inception == null ? null : inception.getSha256(),
                inception == null ? null : inception.getTakenAt());
    }

    private JsonNode readTree(String json) {
        try {
            return mapper.readTree(json);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalStateException(ex);
        }
    }

    // ── cover ending at the selected term (section 06 Term Life) ──────────────────────────────────

    @Transactional
    public ServicingViews.RunResult endCoverAtTermNow() {
        AppUser user = user("MANAGE_SERVICING");
        return endCoverAtTerm(user.getUsername());
    }

    /**
     * Every in-force policy whose cover end date (the selected term or the cessation age, whichever is earlier) has
     * passed is terminated for EXPIRY from the day after; runs daily with {@link ServicingJobs}.
     */
    @Transactional
    public ServicingViews.RunResult endCoverAtTerm(String actor) {
        LocalDate today = com.nsure.common.BusinessTime.today();
        List<String> ended = new ArrayList<>();
        for (InsurancePolicy policy : em.createQuery("select p from InsurancePolicy p where p.coverEndDate is not null"
                        + " and p.coverEndDate < :today and p.status in :live", InsurancePolicy.class)
                .setParameter("today", today)
                .setParameter("live", PolicyWorkflow.IN_FORCE)
                .getResultList()) {
            workflow.terminate(policy.getRef(), "EXPIRY", "Cover ended on " + policy.getCoverEndDate()
                    + (policy.getTermYears() == null ? "" : ": the " + policy.getTermYears()
                            + "-year term or the cessation age, whichever came first"),
                    policy.getCoverEndDate().plusDays(1), actor);
            ended.add(policy.getRef());
        }
        return new ServicingViews.RunResult(ended.size(), ended);
    }

    // ── relationship-specific consent (NS-IL04-006) ───────────────────────────────────────────────

    /** {status GRANTED|WITHDRAWN, evidence}: the insured life's own decision about sharing their medical evidence. */
    @Transactional
    public ServicingViews.ServicingView recordConsent(String policyRef, Long lifeId, JsonNode body) {
        AppUser user = user("MANAGE_SERVICING");
        InsurancePolicy policy = workflow.policy(policyRef);
        PolicyLifeCover life = life(policy, lifeId);
        String status = required(body, "status", 20).toUpperCase(Locale.ROOT);
        consents.record(policy, life, status, optional(body, "evidence"), user.getUsername());
        history.record(WorkflowHistory.POLICY, policy.getRef(), policy.getCustomerName(), "Consent recorded",
                policy.getStatus(), policy.getStatus(), life.getFullName() + ": medical evidence "
                        + (com.nsure.portfolio.LifeConsent.GRANTED.equals(status) ? "may" : "may not")
                        + " be shared with the policyholder", user.getUsername());
        audit.record(user.getUsername(), "Insured life consent " + status.toLowerCase(Locale.ROOT), "Policy",
                policy.getRef(), life.getFullName());
        return view(policyRef);
    }

    private List<ServicingViews.ConsentView> consentViews(InsurancePolicy policy) {
        Map<Long, PolicyLifeCover> byId = new LinkedHashMap<>();
        lives(policy).forEach(l -> byId.put(l.getId(), l));
        return consents.history(policy.getRef()).stream().map(c -> {
            PolicyLifeCover l = byId.get(c.getLifeId());
            return new ServicingViews.ConsentView(c.getId(), c.getLifeId(), l == null ? null : l.getFullName(),
                    l != null && consents.isAdult(l), c.getScope(), c.getStatus(), c.getEvidence(), c.getRecordedBy(),
                    c.getRecordedAt());
        }).toList();
    }

    // ── the family roster (IL04 records and workspace) ────────────────────────────────────────────

    /**
     * Per-life and policy limits with what claims have used of them (as the claim limit check counts them), each
     * life's claims and underwriting outcome, and eligibility warnings: ages approaching or past the product's review
     * and cessation ages, plan count limits reached, limits used up and open age reviews.
     */
    private ServicingViews.Roster roster(InsurancePolicy policy) {
        List<PolicyLifeCover> all = lives(policy);
        Map<String, BigDecimal> used = new LinkedHashMap<>();
        for (Object[] row : em.createQuery("select e.lifeKey, e.entry, sum(e.amount) from ClaimLimitEntry e"
                        + " where e.policyRef = :ref group by e.lifeKey, e.entry", Object[].class)
                .setParameter("ref", policy.getRef()).getResultList()) {
            BigDecimal sum = (BigDecimal) row[2];
            used.merge((String) row[0], "RELEASED".equals(row[1]) ? sum.negate() : sum, BigDecimal::add);
        }
        BigDecimal policyUsed = used.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal livesTotal = all.stream().map(l -> l.getCoverAmount() == null ? BigDecimal.ZERO : l.getCoverAmount())
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal policyLimit = policy.getAmount().max(livesTotal);

        ServicingRule rule = servicingRule(policy.getProduct());
        LocalDate today = com.nsure.common.BusinessTime.today();
        LocalDate horizon = today.plusDays(rule.reviewLeadDays);
        List<String> policyWarnings = new ArrayList<>();
        if (policyLimit.subtract(policyUsed).signum() <= 0 && policyUsed.signum() > 0) {
            policyWarnings.add("The policy's aggregate benefit limit is used up.");
        }
        if (!agesConfigured(rule)) {
            // NS-IL04-002: no invented ages; the roster says so instead of reviewing against a guess.
            policyWarnings.add("No child review or cover cessation age is configured for " + policy.getProduct()
                    + ", so age reviews are not raised. Configure the product's servicing rule.");
        }
        List<com.nsure.rating.RateTableViews.LifeRule> planRules = List.of();
        if (policy.getTier() != null) {
            try {
                planRules = rates.lifeRules(tier(policy.getProduct(), policy.getTier()));
            } catch (IllegalArgumentException retiredPlan) {
                planRules = List.of();
            }
        }
        for (com.nsure.rating.RateTableViews.LifeRule plan : planRules) {
            long covered = all.stream().filter(l -> l.isActiveLife() && plan.lifeType().equalsIgnoreCase(l.getLifeType()))
                    .count();
            if (plan.maxCount() > 0 && covered > plan.maxCount()) {
                policyWarnings.add(covered + " " + plan.lifeType() + " lives are covered; the plan allows "
                        + plan.maxCount() + ".");
            } else if (plan.maxCount() > 0 && covered == plan.maxCount() && !"self".equalsIgnoreCase(plan.lifeType())) {
                policyWarnings.add("At the plan's limit of " + plan.maxCount() + " " + plan.lifeType()
                        + (plan.maxCount() == 1 ? " life" : " lives") + ": another cannot be added.");
            }
        }
        Map<Long, List<LifeReview>> openReviews = new LinkedHashMap<>();
        em.createQuery("select r from LifeReview r where r.policyRef = :ref and r.status = 'OPEN'", LifeReview.class)
                .setParameter("ref", policy.getRef()).getResultList()
                .forEach(r -> openReviews.computeIfAbsent(r.lifeId, k -> new ArrayList<>()).add(r));
        String issueOutcome = issueUnderwriting(policy);
        List<Endorsement> lifeEndorsements = em.createQuery("select e from Endorsement e where e.policyRef = :ref"
                        + " and e.type in ('ADD_LIFE', 'REPLACE_LIFE') and e.status = 'APPLIED' order by e.id",
                        Endorsement.class)
                .setParameter("ref", policy.getRef()).getResultList();

        List<ServicingViews.LifeStanding> standing = new ArrayList<>();
        for (PolicyLifeCover life : all) {
            BigDecimal limit = life.getCoverAmount() != null && life.getCoverAmount().signum() > 0
                    ? life.getCoverAmount() : policy.getAmount();
            // NS-IL04-004: a re-added person's use is counted on their first cover row (one person, one counter).
            BigDecimal lifeUsed = used.getOrDefault("LIFE-" + life.getPersonId(), BigDecimal.ZERO)
                    .add(life.isMainInsured() ? used.getOrDefault("PRINCIPAL", BigDecimal.ZERO) : BigDecimal.ZERO);
            long claims = em.createQuery("select count(c) from InsuranceClaim c where c.policyRef = :ref and"
                            + (life.isMainInsured() ? " (c.coveredLifeId = :id or c.coveredLifeId is null)"
                                    : " c.coveredLifeId = :id"), Long.class)
                    .setParameter("ref", policy.getRef()).setParameter("id", life.getId()).getSingleResult();
            List<String> warnings = new ArrayList<>();
            if (life.isActiveLife()) {
                if (lifeUsed.signum() > 0 && limit.subtract(lifeUsed).signum() <= 0) {
                    warnings.add("Benefit limit used up.");
                }
                if (life.getDateOfBirth() != null && agesConfigured(rule)) {
                    boolean child = life.getLifeType() != null
                            && life.getLifeType().toLowerCase(Locale.ROOT).contains("child");
                    if (child) {
                        ageWarning(warnings, life.getDateOfBirth().plusYears(rule.childReviewAge), today, horizon,
                                "the child review age of " + rule.childReviewAge);
                    }
                    ageWarning(warnings, life.getDateOfBirth().plusYears(rule.maxCoverAge), today, horizon,
                            "the cover cessation age of " + rule.maxCoverAge);
                }
                for (LifeReview r : openReviews.getOrDefault(life.getId(), List.of())) {
                    warnings.add("Open review (" + r.reviewType.toLowerCase(Locale.ROOT).replace('_', ' ') + ") due "
                            + r.dueDate + ".");
                }
            }
            standing.add(new ServicingViews.LifeStanding(life.getId(), limit, lifeUsed, limit.subtract(lifeUsed).max(
                    BigDecimal.ZERO), claims, lifeUnderwriting(life, lifeEndorsements, issueOutcome), warnings));
        }
        return new ServicingViews.Roster(policyLimit, policyUsed, policyLimit.subtract(policyUsed).max(BigDecimal.ZERO),
                policyWarnings, standing);
    }

    private static void ageWarning(List<String> warnings, LocalDate reaches, LocalDate today, LocalDate horizon,
            String what) {
        if (!reaches.isAfter(today)) {
            warnings.add("Past " + what + " (on " + reaches + ").");
        } else if (!reaches.isAfter(horizon)) {
            warnings.add("Reaches " + what + " on " + reaches + ".");
        }
    }

    /** The underwriting outcome of the application the policy was issued from, if it had a case. */
    private String issueUnderwriting(InsurancePolicy policy) {
        if (policy.getApplicationRef() == null) {
            return "Issued without an underwriting case";
        }
        return em.createQuery("select c.decision, c.status, c.decidedBy from UwCase c where c.applicationRef = :ref"
                        + " order by c.id desc", Object[].class)
                .setParameter("ref", policy.getApplicationRef()).setMaxResults(1).getResultStream().findFirst()
                .map(row -> {
                    String outcome = row[0] != null ? (String) row[0] : (String) row[1];
                    String label = outcome == null ? "Unknown" : outcome.charAt(0)
                            + outcome.substring(1).toLowerCase(Locale.ROOT).replace('_', ' ');
                    return "At issue: " + label + (row[2] == null ? "" : " by " + row[2]);
                })
                .orElse("Issued without an underwriting case");
    }

    /** A life added by endorsement carries that endorsement's decision; the others, the outcome at issue. */
    private String lifeUnderwriting(PolicyLifeCover life, List<Endorsement> endorsements, String issueOutcome) {
        for (Endorsement e : endorsements) {
            JsonNode changes;
            try {
                changes = mapper.readTree(e.changesJson);
            } catch (com.fasterxml.jackson.core.JsonProcessingException unreadable) {
                continue;
            }
            // The life the endorsement created: same name, covered from the endorsement's effective date.
            if (life.getFullName().equalsIgnoreCase(changes.path("fullName").asText())
                    && e.effectiveDate.equals(life.getEffectiveFrom())) {
                return e.decidedBy == null ? "Added by " + e.ref + " without referral"
                        : "Added by " + e.ref + ": approved by " + e.decidedBy
                                + (e.decisionNote == null || e.decisionNote.isBlank() ? "" : " (" + e.decisionNote + ")");
            }
        }
        return issueOutcome;
    }

    @Transactional(readOnly = true)
    public ServicingViews.Summary summary() {
        user("READ_SERVICING");
        return new ServicingViews.Summary(
                em.createQuery("select count(e) from Endorsement e where e.status in :held", Long.class)
                        .setParameter("held", HELD).getSingleResult(),
                em.createQuery("select count(p) from InsurancePolicy p where p.status = :s", Long.class)
                        .setParameter("s", PolicyWorkflow.REINSTATEMENT_PENDING).getSingleResult(),
                count("select count(b) from BenefitEvent b where b.status = 'DUE'"),
                count("select count(b) from BenefitEvent b where b.status = 'APPROVED'"),
                count("select count(r) from LifeReview r where r.status = 'OPEN'"));
    }

    // ── endorsements (NS-IL03-002/003) ────────────────────────────────────────────────────────────

    /** What the endorsement would do. Nothing is stored or changed. */
    @Transactional(readOnly = true)
    public ServicingViews.Preview preview(String policyRef, JsonNode body) {
        AppUser user = user("MANAGE_SERVICING");
        return plan(workflow.policy(policyRef), body, user).preview;
    }

    /** Requests the endorsement: applied at once, or held for the review its preview named. */
    @Transactional
    public ServicingViews.EndorsementView request(String policyRef, JsonNode body) {
        AppUser user = user("MANAGE_SERVICING");
        InsurancePolicy policy = workflow.policy(policyRef);
        em.lock(policy, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        Plan plan = plan(policy, body, user);
        String reason = required(body, "reason", 500);
        if (reason.length() < 5) {
            throw new IllegalArgumentException("Give the reason for the change.");
        }
        ServicingViews.Preview p = plan.preview;
        Endorsement e = new Endorsement();
        e.ref = numbers.next("END-", 6, () -> 0);
        e.policyRef = policyRef;
        e.type = p.type();
        e.effectiveDate = p.effectiveDate();
        e.backdated = p.backdated();
        e.reason = reason;
        e.changesJson = plan.changes.toString();
        e.beforeSummary = p.before();
        e.afterSummary = p.after();
        e.oldSumAssured = p.oldSumAssured();
        e.newSumAssured = p.newSumAssured();
        e.oldPremium = p.oldPremium();
        e.newPremium = p.newPremium();
        e.premiumAdjustment = p.premiumAdjustment();
        e.commissionEffect = p.commissionEffect();
        e.reinsuranceEffect = p.reinsuranceEffect();
        e.holdReason = p.holdReason();
        e.requestedBy = user.getUsername();
        e.requestedAt = LocalDateTime.now();
        e.status = switch (p.route()) {
            case "APPLY" -> APPLIED;
            case "UNDERWRITING" -> REFERRED_UNDERWRITING;
            case "IMPACT_REVIEW" -> IMPACT_REVIEW;
            default -> PENDING_APPROVAL;
        };
        em.persist(e);
        if (APPLIED.equals(e.status)) {
            apply(policy, e, plan.changes, user.getUsername());
        } else {
            audit.record(user.getUsername(), "Endorsement held: " + e.status, "Policy", policyRef,
                    e.ref + " " + e.type + ": " + e.holdReason);
        }
        return endorsementView(e, policy);
    }

    @Transactional(readOnly = true)
    public List<ServicingViews.EndorsementView> endorsements(String status) {
        user("READ_SERVICING");
        Map<String, InsurancePolicy> policies = new LinkedHashMap<>();
        return em.createQuery("select e from Endorsement e order by e.id desc", Endorsement.class).getResultList()
                .stream()
                .filter(e -> status == null || status.isBlank() || ("HELD".equalsIgnoreCase(status)
                        ? HELD.contains(e.status) : status.equalsIgnoreCase(e.status)))
                .map(e -> endorsementView(e, policies.computeIfAbsent(e.policyRef, workflow::policy)))
                .toList();
    }

    /** {approve true|false, note}: decides a held endorsement. Nobody decides their own request. */
    @Transactional
    public ServicingViews.EndorsementView decide(String ref, JsonNode body) {
        AppUser user = security.authenticatedUser();
        Endorsement e = em.createQuery("select e from Endorsement e where e.ref = :ref", Endorsement.class)
                .setParameter("ref", ref).getResultStream().findFirst()
                .orElseThrow(() -> new NotFoundException("Endorsement " + ref + " not found"));
        if (!HELD.contains(e.status)) {
            throw new ConflictException(ref + " is already " + e.status.toLowerCase(Locale.ROOT).replace('_', ' ') + ".");
        }
        // NS-IL03-003: a material increase in risk is decided by underwriting; everything else by an approver.
        user.validateHasPermissionTo(REFERRED_UNDERWRITING.equals(e.status) ? "UNDERWRITE_APPLICATION"
                : "APPROVE_ENDORSEMENT");
        if (user.getUsername().equalsIgnoreCase(e.requestedBy)) {
            throw new NoAuthorizationException("You requested " + ref + ", so someone else must decide it.");
        }
        String note = required(body, "note", 500);
        if (note.length() < 5) {
            throw new IllegalArgumentException("Give a note for the decision.");
        }
        InsurancePolicy policy = workflow.policy(e.policyRef);
        em.lock(policy, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        if (REFERRED_UNDERWRITING.equals(e.status) && body.path("approve").asBoolean(false)) {
            // NS-IL03-003: a risk increase is approved only within the underwriter's authority (total cover after it).
            BigDecimal added = e.newSumAssured != null && e.oldSumAssured != null
                    ? e.newSumAssured.subtract(e.oldSumAssured) : BigDecimal.ZERO;
            underwriting.getObject().requireAuthority(user, policy.getCustomerRef(), added);
        }
        e.decidedBy = user.getUsername();
        e.decidedAt = LocalDateTime.now();
        e.decisionNote = note;
        if (body.path("approve").asBoolean(false)) {
            JsonNode changes;
            try {
                changes = mapper.readTree(e.changesJson);
            } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
                throw new IllegalStateException("Stored endorsement " + ref + " is unreadable", ex);
            }
            // The policy may have changed since the request: plan it again against what is true now.
            Plan plan = plan(policy, changes, null);
            e.newPremium = plan.preview.newPremium();
            e.newSumAssured = plan.preview.newSumAssured();
            e.afterSummary = plan.preview.after();
            e.status = APPLIED;
            apply(policy, e, changes, user.getUsername());
        } else {
            e.status = REJECTED;
            audit.record(user.getUsername(), "Endorsement rejected", "Policy", e.policyRef, ref + ": " + note);
        }
        return endorsementView(e, policy);
    }

    private record Plan(ServicingViews.Preview preview, JsonNode changes) {
    }

    /** Validates the request and works out its effect. {@code requester} is null when re-planning at approval. */
    private Plan plan(InsurancePolicy policy, JsonNode body, AppUser requester) {
        if (!IN_FORCE.contains(policy.getStatus())) {
            throw new IllegalArgumentException("Policy " + policy.getRef() + " is " + policy.getStatus()
                    + "; only an in-force policy can be endorsed.");
        }
        String type = required(body, "type", 30).toUpperCase(Locale.ROOT);
        if (!TYPES.contains(type)) {
            throw new IllegalArgumentException("type must be one of " + String.join(", ", TYPES) + ".");
        }
        LocalDate today = com.nsure.common.BusinessTime.today();
        LocalDate effective = optional(body, "effectiveDate") == null ? today : LocalDate.parse(optional(body, "effectiveDate"));
        boolean backdated = effective.isBefore(today);
        ServicingRule rule = servicingRule(policy.getProduct());
        if (requester != null) {
            if (effective.isAfter(today.plusYears(1))) {
                throw new IllegalArgumentException("The effective date cannot be more than a year ahead.");
            }
            if (policy.getCoverStartDate() != null && effective.isBefore(policy.getCoverStartDate())) {
                throw new IllegalArgumentException("The effective date cannot be before cover started on "
                        + policy.getCoverStartDate() + ".");
            }
            if (backdated) {
                // NS-IL03-003: backdating needs explicit authority, and only as far back as the product allows.
                if (!requester.hasPermissionTo("BACKDATE_ENDORSEMENT")) {
                    throw new NoAuthorizationException("Backdating an endorsement needs the BACKDATE_ENDORSEMENT"
                            + " authority.");
                }
                if (effective.isBefore(today.minusDays(rule.maxBackdateDays))) {
                    throw new IllegalArgumentException(policy.getProduct() + " endorsements can be backdated at most "
                            + rule.maxBackdateDays + " days.");
                }
            }
        }

        BigDecimal oldSa = policy.getAmount();
        BigDecimal oldPremium = policy.getPremium();
        BigDecimal newSa = oldSa;
        BigDecimal newPremium = oldPremium;
        String before;
        String after;
        boolean riskIncrease = false;
        com.fasterxml.jackson.databind.node.ObjectNode changes = mapper.createObjectNode();
        changes.put("type", type);
        changes.put("effectiveDate", effective.toString());
        switch (type) {
            case CONTACT -> {
                CustomerAccount holder = customer(policy.getCustomerRef());
                String email = optional(body, "email");
                String phone = optional(body, "phone");
                if (email == null && phone == null) {
                    throw new IllegalArgumentException("Give the new email address, mobile number, or both.");
                }
                if (email != null && !email.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+")) {
                    throw new IllegalArgumentException(email + " is not an email address.");
                }
                if (phone != null && phone.replaceAll("\\D", "").length() < 7) {
                    throw new IllegalArgumentException("Give a mobile number with at least 7 digits.");
                }
                before = "Contact: " + holder.getEmail() + " · " + holder.getPhone();
                after = "Contact: " + (email == null ? holder.getEmail() : email) + " · "
                        + (phone == null ? holder.getPhone() : phone);
                if (email != null) {
                    changes.put("email", clip(email, 150));
                }
                if (phone != null) {
                    changes.put("phone", clip(phone, 40));
                }
            }
            case PAYER -> {
                String name = required(body, "payerName", 100);
                String relationship = required(body, "payerRelationship", 60);
                before = "Payer: " + (policy.getPayerName() == null ? "the policyholder"
                        : policy.getPayerName() + " (" + policy.getPayerRelationship() + ")");
                after = "Payer: " + name + " (" + relationship + ")";
                changes.put("payerName", name).put("payerRelationship", relationship);
            }
            case OWNERSHIP -> {
                CustomerAccount owner = customer(required(body, "newCustomerRef", 40));
                if (owner.getRef().equals(policy.getCustomerRef())) {
                    throw new IllegalArgumentException(owner.getName() + " already owns this policy.");
                }
                if (!"VERIFIED".equals(owner.getKycStatus())) {
                    throw new IllegalArgumentException(owner.getName() + " must be KYC verified before owning a policy.");
                }
                before = "Owner: " + policy.getCustomerName() + " (" + policy.getCustomerRef() + ")";
                after = "Owner: " + owner.getName() + " (" + owner.getRef() + ")";
                changes.put("newCustomerRef", owner.getRef());
            }
            case SUM_ASSURED -> {
                String tierName = optional(body, "tier");
                if (tierName != null) {
                    CoverTier tier = tier(policy.getProduct(), tierName);
                    newSa = Money.of(BigDecimal.valueOf(tier.getCoverAmount()));
                    // The other lives keep their premiums; the plan's own premium moves with the tier.
                    BigDecimal otherLives = lives(policy).stream()
                            .filter(l -> l.isActiveLife() && !l.isMainInsured())
                            .map(PolicyLifeCover::getMonthlyPremium).reduce(BigDecimal.ZERO, BigDecimal::add);
                    // A plan priced at its flat premium moves to the new plan's premium; a rated or loaded premium
                    // moves in proportion to the cover, so its loading is kept.
                    BigDecimal main = oldPremium.subtract(otherLives);
                    boolean flat = policy.getTier() != null && em.createQuery("select t from CoverTier t where"
                                    + " t.product.name = :product and t.name = :tier", CoverTier.class)
                            .setParameter("product", policy.getProduct()).setParameter("tier", policy.getTier())
                            .getResultStream().findFirst()
                            .map(t -> main.compareTo(Money.of(BigDecimal.valueOf(t.getPremium()))) == 0).orElse(false);
                    newPremium = (flat || oldSa.signum() == 0 ? Money.of(BigDecimal.valueOf(tier.getPremium()))
                            : main.multiply(newSa).divide(oldSa, 2, RoundingMode.HALF_UP)).add(otherLives);
                    changes.put("tier", tier.getName());
                    before = "Plan " + (policy.getTier() == null ? "—" : policy.getTier()) + ", sum assured "
                            + Money.text(oldSa);
                    after = "Plan " + tier.getName() + ", sum assured " + Money.text(newSa);
                } else {
                    newSa = Money.of(new BigDecimal(required(body, "amount", 20)));
                    if (newSa.signum() <= 0) {
                        throw new IllegalArgumentException("The sum assured must be above zero.");
                    }
                    newPremium = oldSa.signum() == 0 ? oldPremium
                            : oldPremium.multiply(newSa).divide(oldSa, 2, RoundingMode.HALF_UP);
                    changes.put("amount", newSa.toPlainString());
                    before = "Sum assured " + Money.text(oldSa);
                    after = "Sum assured " + Money.text(newSa);
                }
                if (newSa.compareTo(oldSa) == 0) {
                    throw new IllegalArgumentException("That is already the policy's sum assured.");
                }
                riskIncrease = newSa.compareTo(oldSa) > 0;
            }
            case FREQUENCY -> {
                String frequency = required(body, "frequency", 20).toUpperCase(Locale.ROOT);
                if (!FREQUENCY_MONTHS.containsKey(frequency)) {
                    throw new IllegalArgumentException("frequency must be MONTHLY, QUARTERLY, SEMI_ANNUAL or ANNUAL.");
                }
                if (frequency.equals(policy.getPremiumFrequency())) {
                    throw new IllegalArgumentException("The policy is already paid " + label(frequency) + ".");
                }
                before = "Premium paid " + label(policy.getPremiumFrequency()) + ": "
                        + Money.text(modal(oldPremium, policy.getPremiumFrequency()));
                after = "Premium paid " + label(frequency) + ": " + Money.text(modal(oldPremium, frequency));
                changes.put("frequency", frequency);
            }
            case RIDER -> {
                String code = required(body, "riderCode", 40).toUpperCase(Locale.ROOT);
                BigDecimal riderPremium = Money.of(new BigDecimal(required(body, "monthlyPremium", 20)));
                if (riderPremium.signum() <= 0) {
                    throw new IllegalArgumentException("A rider premium must be above zero.");
                }
                newPremium = oldPremium.add(riderPremium);
                before = "Premium " + Money.text(oldPremium);
                after = "Adds rider " + code + " for " + Money.text(riderPremium) + " a month";
                changes.put("riderCode", code).put("monthlyPremium", riderPremium.toPlainString());
                if (body.hasNonNull("coverAmount") && !body.get("coverAmount").asText().isBlank()) {
                    changes.put("coverAmount", Money.of(new BigDecimal(body.get("coverAmount").asText().trim()))
                            .toPlainString());
                }
                riskIncrease = true;
            }
            case BENEFICIARY -> {
                String name = required(body, "fullName", 200);
                String relationship = required(body, "relationship", 80);
                String party = optional(body, "partyRef");
                if (party != null) {
                    customer(party);
                    changes.put("partyRef", party.trim().toUpperCase(Locale.ROOT));
                }
                before = "Beneficiaries as they stand";
                after = "Adds " + name + " (" + relationship + ")"
                        + (party == null ? "" : " linked to party " + party.trim().toUpperCase(Locale.ROOT));
                changes.put("fullName", name).put("relationship", relationship);
                changes.put("primary", body.path("primary").asBoolean(false));
            }
            case ADD_LIFE -> {
                RateTableService.PricedLife line = priceNewLife(policy, body, null, effective);
                newPremium = oldPremium.add(line.monthlyPremium());
                before = activeLives(policy) + " insured lives, premium " + Money.text(oldPremium);
                after = "Adds " + line.fullName() + " (" + line.relationship().getRelationshipName() + ", age "
                        + line.age() + ") with cover " + Money.text(line.coverAmount()) + " for "
                        + Money.text(line.monthlyPremium()) + " a month";
                copyLife(changes, body);
                riskIncrease = true;
            }
            case REMOVE_LIFE -> {
                PolicyLifeCover life = life(policy, body.path("lifeId").asLong(0));
                newPremium = oldPremium.subtract(life.getMonthlyPremium()).max(BigDecimal.ZERO);
                before = life.getFullName() + " (" + life.getLifeType() + ") covered for "
                        + Money.text(life.getCoverAmount());
                after = life.getFullName() + "'s cover ceases on " + effective + "; claims and limits already used stay"
                        + " on the record";
                changes.put("lifeId", life.getId());
            }
            default -> {
                PolicyLifeCover life = life(policy, body.path("lifeId").asLong(0));
                RateTableService.PricedLife line = priceNewLife(policy, body, life, effective);
                newPremium = oldPremium.subtract(life.getMonthlyPremium()).add(line.monthlyPremium());
                before = life.getFullName() + " (" + life.getLifeType() + ") covered for "
                        + Money.text(life.getCoverAmount());
                after = "Replaced by " + line.fullName() + " (" + line.relationship().getRelationshipName() + ", age "
                        + line.age() + "); waiting periods for the new life start on " + effective;
                changes.put("lifeId", life.getId());
                copyLife(changes, body);
                riskIncrease = true;
            }
        }
        newPremium = Money.of(newPremium);

        // AT-IL03-01: a backdated change across a paid claim is not applied until its impact has been reviewed.
        String route = "APPLY";
        String hold = null;
        Optional<InsuranceClaim> crossed = backdated ? claimPaidSince(policy.getRef(), effective) : Optional.empty();
        if (crossed.isPresent()) {
            route = "IMPACT_REVIEW";
            hold = "Backdated to " + effective + ", before claim " + crossed.get().getRef()
                    + " was paid: the effect on that claim must be reviewed first.";
        } else if (riskIncrease) {
            route = "UNDERWRITING";
            hold = "A material increase in risk is decided by underwriting.";
        } else if (backdated || OWNERSHIP.equals(type)) {
            route = "APPROVAL";
            hold = backdated ? "A backdated change needs a second person's approval."
                    : "A change of ownership needs a second person's approval.";
        } else if (REMOVE_LIFE.equals(type) && "ALWAYS".equals(rule.removalApproval)) {
            // NS-IL04-003: the product says every removal of a life is approved by a second person.
            route = "APPROVAL";
            hold = "Removing a life from a " + policy.getProduct() + " policy needs a second person's approval.";
        }

        BigDecimal premiumChange = newPremium.subtract(oldPremium);
        ServicingViews.Preview preview = new ServicingViews.Preview(type, effective, backdated, before, after, oldSa,
                newSa, oldPremium, newPremium, proRata(policy, premiumChange, effective),
                commissionEffect(policy.getProduct(), premiumChange), reinsuranceEffect(policy.getProduct(), oldSa, newSa,
                        effective),
                route, hold, premiumChange.signum() == 0 && newSa.compareTo(oldSa) == 0
                        ? List.of("Endorsement letter") : List.of("Endorsement letter", "Revised policy schedule"));
        return new Plan(preview, changes);
    }

    /** Makes the change, records it on the policy's history and publishes PolicyChanged. */
    private void apply(InsurancePolicy policy, Endorsement e, JsonNode changes, String actor) {
        // NS-IL03-006: what this change replaces, kept so an approved correction can put it back (see undo).
        com.fasterxml.jackson.databind.node.ObjectNode restore = mapper.createObjectNode();
        switch (e.type) {
            case PAYER -> restore.put("payerName", policy.getPayerName())
                    .put("payerRelationship", policy.getPayerRelationship());
            case CONTACT -> {
                CustomerAccount holder = customer(policy.getCustomerRef());
                restore.put("holderRef", holder.getRef()).put("email", holder.getEmail()).put("phone", holder.getPhone());
            }
            case OWNERSHIP -> restore.put("customerRef", policy.getCustomerRef())
                    .put("customerName", policy.getCustomerName());
            case SUM_ASSURED -> restore.put("tier", policy.getTier());
            case FREQUENCY -> restore.put("frequency", policy.getPremiumFrequency());
            case BENEFICIARY -> currentBeneficiaries(policy).stream()
                    .filter(com.nsure.portfolio.PolicyBeneficiary::isPrimary).findFirst()
                    .ifPresent(b -> restore.put("primaryBeneficiaryId", b.getId()));
            default -> {
            }
        }
        switch (e.type) {
            case PAYER -> policy.setPayer(changes.path("payerName").asText(), changes.path("payerRelationship").asText());
            case CONTACT -> {
                CustomerAccount holder = customer(policy.getCustomerRef());
                if (changes.hasNonNull("email")) {
                    holder.setEmail(changes.get("email").asText());
                }
                if (changes.hasNonNull("phone")) {
                    holder.setPhone(changes.get("phone").asText());
                }
            }
            case OWNERSHIP -> {
                CustomerAccount owner = customer(changes.path("newCustomerRef").asText());
                policy.setCustomerRef(owner.getRef());
                policy.setCustomerName(owner.getName());
            }
            case SUM_ASSURED -> {
                policy.setAmount(e.newSumAssured);
                policy.setPremium(e.newPremium);
                if (changes.hasNonNull("tier")) {
                    policy.setTier(changes.get("tier").asText());
                }
            }
            case FREQUENCY -> policy.setPremiumFrequency(changes.path("frequency").asText());
            case ADD_LIFE -> {
                restore.put("addedLifeId", addLife(policy, changes, null, e.effectiveDate, actor).getId());
                policy.setPremium(e.newPremium);
            }
            case RIDER -> {
                policy.setPremium(e.newPremium);
                BigDecimal cover = changes.hasNonNull("coverAmount")
                        ? new BigDecimal(changes.get("coverAmount").asText()) : null;
                PolicyRider rider = new PolicyRider(policy.getRef(), changes.path("riderCode").asText(),
                        new BigDecimal(changes.path("monthlyPremium").asText()), cover, e.effectiveDate, e.ref);
                em.persist(rider);
                em.flush();
                restore.put("riderId", rider.getId());
            }
            case BENEFICIARY -> restore.put("beneficiaryId", workflow.addBeneficiary(policy.getRef(),
                    new PolicyWorkflow.BeneficiaryInput(changes.path("fullName").asText(),
                            changes.path("relationship").asText(), null, null, null, null,
                            changes.path("primary").asBoolean(false),
                            changes.hasNonNull("partyRef") ? changes.get("partyRef").asText() : null), actor).getId());
            case REMOVE_LIFE -> {
                PolicyLifeCover removed = life(policy, changes.path("lifeId").asLong());
                restore.put("removedLifeId", removed.getId());
                ceaseLife(policy, removed, e.effectiveDate, e.reason, actor);
                policy.setPremium(e.newPremium);
            }
            default -> {
                PolicyLifeCover old = life(policy, changes.path("lifeId").asLong());
                restore.put("removedLifeId", old.getId());
                restore.put("addedLifeId", addLife(policy, changes, old, e.effectiveDate, actor).getId());
                ceaseLife(policy, old, e.effectiveDate, "Replaced: " + e.reason, actor);
                policy.setPremium(e.newPremium);
            }
        }
        e.restoreJson = restore.toString();
        e.appliedAt = LocalDateTime.now();
        billAdjustment(policy, e, actor);
        history.record(WorkflowHistory.POLICY, policy.getRef(), policy.getCustomerName(), "Endorsed",
                policy.getStatus(), policy.getStatus(), e.ref + " · " + e.afterSummary
                        + (e.newPremium.compareTo(e.oldPremium) == 0 ? ""
                                : " · premium " + Money.text(e.oldPremium) + " to " + Money.text(e.newPremium)),
                actor, e.effectiveDate);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("policyRef", policy.getRef());
        data.put("customerName", policy.getCustomerName());
        data.put("product", policy.getProduct());
        data.put("endorsementRef", e.ref);
        data.put("endorsementType", e.type);
        data.put("effectiveDate", e.effectiveDate.toString());
        data.put("before", e.beforeSummary);
        data.put("after", e.afterSummary);
        data.put("oldPremium", e.oldPremium);
        data.put("newPremium", e.newPremium);
        data.put("oldSumAssured", e.oldSumAssured);
        data.put("newSumAssured", e.newSumAssured);
        outbox.publish(Events.POLICY_CHANGED, policy.getRef(), data, actor);
        audit.record(actor, "Endorsement applied", "Policy", policy.getRef(), e.ref + " " + e.type);
    }

    /**
     * NS-IL04-003, NS-IL03-003: the previewed pro-rata adjustment for the period already paid is put on the policy's
     * next instalment (issued now at the new premium if not yet issued) as a signed adjustment: a charge is collected
     * with the next premium, a credit reduces it (never below nothing; any rest is recorded on the endorsement).
     */
    private void billAdjustment(InsurancePolicy policy, Endorsement e, String actor) {
        if (e.premiumAdjustment == null || e.premiumAdjustment.signum() == 0 || policy.getNextPremiumDue() == null
                || !PolicyWorkflow.IN_COVER.contains(policy.getStatus())) {
            return;
        }
        PolicyWorkflow.Period period = workflow.nextPeriod(policy);
        com.nsure.collections.Instalment instalment = billing.instalmentFor(policy, period.start(), period.end(),
                period.purpose(), actor);
        BigDecimal amount = e.premiumAdjustment;
        BigDecimal outstanding = billing.outstandingFor(policy, period.start());
        if (amount.signum() < 0 && outstanding.add(amount).signum() < 0) {
            amount = outstanding.negate();
        }
        if (amount.signum() == 0) {
            return;
        }
        billing.adjust(instalment.getRef(), amount, clip("Endorsement " + e.ref + " (" + e.type
                + "): pro-rata premium adjustment for the period already paid", 500), actor);
        e.decisionNote = clip((e.decisionNote == null ? "" : e.decisionNote + " ") + "Adjustment of "
                + Money.text(amount) + " billed on " + instalment.getRef() + ".", 500);
    }

    // ── insured lives (NS-IL04-001..005) ──────────────────────────────────────────────────────────

    /** Prices the life to add beside the lives that stay, which also checks relationship, age and count limits. */
    private RateTableService.PricedLife priceNewLife(InsurancePolicy policy, JsonNode body, PolicyLifeCover replacing,
            LocalDate onDate) {
        if (policy.getTier() == null) {
            throw new IllegalArgumentException("Policy " + policy.getRef() + " has no plan, so lives cannot be added.");
        }
        String name = required(body, "fullName", 150);
        String relationship = required(body, "relationship", 60);
        LocalDate dob = LocalDate.parse(required(body, "dateOfBirth", 10));
        List<RateTableService.LifeToPrice> all = new ArrayList<>();
        for (PolicyLifeCover l : lives(policy)) {
            if (l.isActiveLife() && (replacing == null || !l.getId().equals(replacing.getId()))) {
                if (l.getFullName().equalsIgnoreCase(name) && dob.equals(l.getDateOfBirth())) {
                    throw new IllegalArgumentException(name + " is already covered on this policy.");
                }
                all.add(new RateTableService.LifeToPrice(l.getLifeType(), l.getFullName(), l.getDateOfBirth()));
            }
        }
        all.add(new RateTableService.LifeToPrice(relationship, name, dob));
        RateTableService.PolicyPrice price = rates.pricePolicy(tier(policy.getProduct(), policy.getTier()), all, onDate)
                .orElseThrow(() -> new IllegalArgumentException("The " + policy.getTier() + " plan has a flat premium and"
                        + " covers the main insured only, so lives cannot be added to it."));
        return price.lines().get(price.lines().size() - 1);
    }

    /** NS-IL04-001: insured lives as parties. */
    private com.nsure.portfolio.InsuredParties insuredParties;
    /** NS-IL04-005: the dependant rules the product supplies. */
    private DependantRules dependantRules;

    @org.springframework.beans.factory.annotation.Autowired
    void setDependants(com.nsure.portfolio.InsuredParties insuredParties, DependantRules dependantRules) {
        this.insuredParties = insuredParties;
        this.dependantRules = dependantRules;
    }

    private void requireDependantRules(InsurancePolicy policy, RateTableService.PricedLife line, LocalDate effective) {
        dependantRules.checkNewLife(policy.getProduct(), line.relationship().getRelationshipName(), line.dateOfBirth(),
                effective);
    }

    /**
     * NS-IL03-006: puts back what an applied endorsement changed, from the values it recorded when applied: the payer,
     * owner, payment frequency, contact details or plan, and the life, rider or beneficiary it added or ended. It
     * first checks that nothing has changed the same thing since, so a later change is never silently undone. The sum
     * assured, premium and billing are restored by the correction itself. Returns what was put back, in words.
     */
    String undo(InsurancePolicy policy, Endorsement e, String correctionRef, String actor) {
        if (e.restoreJson == null) {
            if (SUM_ASSURED.equals(e.type)) {
                return ""; // recorded before restore data: its sum assured and premium are still put back
            }
            throw new ConflictException(e.ref + " was applied before the values it replaced were recorded, so a"
                    + " correction cannot put them back. Make a new endorsement on " + e.policyRef
                    + " to change it back.");
        }
        JsonNode was = read(e.restoreJson);
        JsonNode made = read(e.changesJson);
        String reason = clip("Correction " + correctionRef + " of " + e.ref + ": " + e.reason, 300);
        switch (e.type) {
            case PAYER -> {
                unchanged(e, java.util.Objects.equals(policy.getPayerName(), made.path("payerName").asText())
                        && java.util.Objects.equals(policy.getPayerRelationship(),
                                made.path("payerRelationship").asText()), "the payer");
                String name = optional(was, "payerName");
                policy.setPayer(name, optional(was, "payerRelationship"));
                return "Payer restored: " + (name == null ? "the policyholder"
                        : name + " (" + optional(was, "payerRelationship") + ")") + ".";
            }
            case CONTACT -> {
                CustomerAccount holder = customer(was.path("holderRef").asText());
                unchanged(e, (!made.hasNonNull("email") || made.get("email").asText().equals(holder.getEmail()))
                        && (!made.hasNonNull("phone") || made.get("phone").asText().equals(holder.getPhone())),
                        "the contact details");
                if (made.hasNonNull("email")) {
                    holder.setEmail(optional(was, "email"));
                }
                if (made.hasNonNull("phone")) {
                    holder.setPhone(optional(was, "phone"));
                }
                return "Contact details restored: " + holder.getEmail() + " · " + holder.getPhone() + ".";
            }
            case OWNERSHIP -> {
                unchanged(e, made.path("newCustomerRef").asText().equals(policy.getCustomerRef()), "the owner");
                CustomerAccount owner = customer(was.path("customerRef").asText());
                policy.setCustomerRef(owner.getRef());
                policy.setCustomerName(owner.getName());
                return "Owner restored: " + owner.getName() + " (" + owner.getRef() + ").";
            }
            case SUM_ASSURED -> {
                if (!made.hasNonNull("tier")) {
                    return "";
                }
                unchanged(e, made.get("tier").asText().equals(policy.getTier()), "the plan");
                policy.setTier(optional(was, "tier"));
                return "Plan restored: " + (policy.getTier() == null ? "none" : policy.getTier()) + ".";
            }
            case FREQUENCY -> {
                unchanged(e, made.path("frequency").asText().equals(policy.getPremiumFrequency()),
                        "the payment frequency");
                policy.setPremiumFrequency(was.path("frequency").asText());
                return "Premium paid " + label(policy.getPremiumFrequency()) + " again.";
            }
            case ADD_LIFE -> {
                PolicyLifeCover added = anyLife(policy, was.path("addedLifeId").asLong());
                unchanged(e, added.isActiveLife(), "the life it added");
                ceaseLife(policy, added, e.effectiveDate, reason, actor);
                return added.getFullName() + " taken off cover from " + e.effectiveDate + ".";
            }
            case REMOVE_LIFE -> {
                PolicyLifeCover removed = anyLife(policy, was.path("removedLifeId").asLong());
                unchanged(e, !removed.isActiveLife(), "the life it removed");
                reinstateLife(policy, removed, correctionRef, actor);
                return removed.getFullName() + " back on cover.";
            }
            case RIDER -> {
                PolicyRider rider = em.find(PolicyRider.class, was.path("riderId").asLong());
                unchanged(e, rider != null && !rider.isEnded(), "the rider it added");
                rider.end(e.effectiveDate, reason);
                return "Rider " + rider.getRiderCode() + " taken off the policy.";
            }
            case BENEFICIARY -> {
                Long id = was.path("beneficiaryId").asLong();
                com.nsure.portfolio.PolicyBeneficiary added = currentBeneficiaries(policy).stream()
                        .filter(b -> b.getId().equals(id)).findFirst().orElse(null);
                unchanged(e, added != null, "the beneficiary it added");
                workflow.removeBeneficiary(policy.getRef(), id, actor);
                if (was.hasNonNull("primaryBeneficiaryId")) {
                    Long primary = was.get("primaryBeneficiaryId").asLong();
                    currentBeneficiaries(policy).forEach(b -> b.setPrimary(b.getId().equals(primary)));
                }
                return added.getFullName() + " removed as a beneficiary"
                        + (was.hasNonNull("primaryBeneficiaryId") ? "; the earlier primary beneficiary restored" : "")
                        + ".";
            }
            default -> {
                PolicyLifeCover added = anyLife(policy, was.path("addedLifeId").asLong());
                PolicyLifeCover removed = anyLife(policy, was.path("removedLifeId").asLong());
                unchanged(e, added.isActiveLife() && !removed.isActiveLife(), "the lives it replaced");
                ceaseLife(policy, added, e.effectiveDate, reason, actor);
                reinstateLife(policy, removed, correctionRef, actor);
                return added.getFullName() + " taken off cover; " + removed.getFullName() + " back on cover.";
            }
        }
    }

    /** A correction only undoes the latest state of what the endorsement changed. */
    private static void unchanged(Endorsement e, boolean stillAsLeft, String what) {
        if (!stillAsLeft) {
            throw new ConflictException(e.policyRef + ": " + what + " changed again after " + e.ref
                    + ". Correct the later change first.");
        }
    }

    /** Any life of the policy, active or ceased (a correction may put a ceased one back). */
    private PolicyLifeCover anyLife(InsurancePolicy policy, long id) {
        return lives(policy).stream().filter(l -> l.getId().equals(id)).findFirst()
                .orElseThrow(() -> new NotFoundException("That life is not on " + policy.getRef() + "."));
    }

    private void reinstateLife(InsurancePolicy policy, PolicyLifeCover life, String correctionRef, String actor) {
        life.reinstate();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("policyRef", policy.getRef());
        data.put("lifeId", life.getId());
        data.put("fullName", life.getFullName());
        data.put("reinstatedBy", correctionRef);
        outbox.publish(Events.INSURED_LIFE_ADDED, policy.getRef(), data, actor);
    }

    private List<com.nsure.portfolio.PolicyBeneficiary> currentBeneficiaries(InsurancePolicy policy) {
        return em.createQuery("select b from PolicyBeneficiary b where b.policy = :policy and b.removedFrom is null"
                + " order by b.displayOrder, b.id", com.nsure.portfolio.PolicyBeneficiary.class)
                .setParameter("policy", policy).getResultList();
    }

    private JsonNode read(String json) {
        try {
            return mapper.readTree(json == null ? "{}" : json);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalStateException("Unreadable endorsement record", ex);
        }
    }

    private PolicyLifeCover addLife(InsurancePolicy policy, JsonNode changes, PolicyLifeCover replacing,
            LocalDate effective, String actor) {
        RateTableService.PricedLife line = priceNewLife(policy, changes, replacing, effective);
        requireDependantRules(policy, line, effective);
        // NS-IL04-001: the person is known by their party (named, or found by identity number). Only a life with no
        // party information falls back to the same name and date of birth.
        String knownParty = optional(changes, "partyRef");
        if (knownParty == null && optional(changes, "identityNumber") != null) {
            knownParty = insuredParties.byIdentity(optional(changes, "identityNumber"));
        }
        final String party = knownParty;
        // NS-IL04-004, AT-IL04-02: a person covered here before continues their first cover row: claims and limits
        // already used stay counted, whatever the continuity rule says.
        List<PolicyLifeCover> earlier = lives(policy).stream()
                .filter(l -> !l.isActiveLife() && (party != null ? party.equals(l.getPartyRef())
                        : l.getFullName().equalsIgnoreCase(line.fullName())
                                && line.dateOfBirth().equals(l.getDateOfBirth())))
                .toList();
        Long person = earlier.stream().map(PolicyLifeCover::getPersonId).min(Long::compareTo).orElse(null);
        // NS-IL04-003: whether their waiting period continues is the product's continuity rule (KEEP_EARLIEST keeps
        // the first start; RESTART starts it again on the effective date).
        ServicingRule rule = servicingRule(policy.getProduct());
        LocalDate waitingFrom = "RESTART".equals(rule.lifeContinuity) ? effective : earlier.stream()
                .map(l -> l.getWaitingPeriodStart() != null ? l.getWaitingPeriodStart()
                        : l.getEffectiveFrom() != null ? l.getEffectiveFrom() : policy.getCoverStartDate())
                .filter(java.util.Objects::nonNull)
                .min(LocalDate::compareTo).orElse(effective);
        int order = lives(policy).stream().mapToInt(PolicyLifeCover::getDisplayOrder).max().orElse(0) + 1;
        PolicyLifeCover life = new PolicyLifeCover(policy, line, order, effective, waitingFrom);
        life.setContinuityOf(person);
        if (changes.hasNonNull("dobEvidence")) {
            life.setDobEvidence(clip(changes.get("dobEvidence").asText(), 150));
        }
        String earlierParty = earlier.stream().map(PolicyLifeCover::getPartyRef).filter(java.util.Objects::nonNull)
                .findFirst().orElse(party);
        insuredParties.link(life, policy.getCustomerRef(), earlierParty, optional(changes, "identityType"),
                optional(changes, "identityNumber"), actor);
        em.persist(life);
        em.flush();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("policyRef", policy.getRef());
        data.put("lifeId", life.getId());
        data.put("fullName", line.fullName());
        data.put("relationship", line.relationship().getRelationshipName());
        data.put("effectiveFrom", effective.toString());
        data.put("waitingPeriodStart", waitingFrom.toString());
        data.put("coverAmount", line.coverAmount());
        if (person != null) {
            data.put("continuityOf", person);
        }
        outbox.publish(Events.INSURED_LIFE_ADDED, policy.getRef(), data, actor);
        return life;
    }

    private void ceaseLife(InsurancePolicy policy, PolicyLifeCover life, LocalDate on, String reason, String actor) {
        ceaseLife(policy, life, on, reason, actor, null);
    }

    private void ceaseLife(InsurancePolicy policy, PolicyLifeCover life, LocalDate on, String reason, String actor,
            String correlationId) {
        life.cease(on, clip(reason, 300));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("policyRef", policy.getRef());
        data.put("lifeId", life.getId());
        data.put("fullName", life.getFullName());
        data.put("ceasedOn", on.toString());
        data.put("reason", reason);
        outbox.publish(Events.INSURED_LIFE_CEASED, policy.getRef(), data, actor, correlationId);
    }

    // ── insured lives following the policy (IL04 events) ──────────────────────────────────────────

    /**
     * On PolicyIssued: the lives captured at application are insured from issue, so each is announced with
     * InsuredLifeAdded (source ISSUE). A life already announced is skipped, so a replayed event adds nothing.
     */
    @Transactional
    public void announceLivesAtIssue(String policyRef, String correlationId) {
        InsurancePolicy policy = em.createQuery("select p from InsurancePolicy p where p.ref = :ref", InsurancePolicy.class)
                .setParameter("ref", policyRef).getResultStream().findFirst().orElse(null);
        if (policy == null) {
            return;
        }
        for (PolicyLifeCover life : lives(policy)) {
            if (!life.isActiveLife() || announced(policyRef, life.getId())) {
                continue;
            }
            // NS-IL04-001: lives captured at application enter cover, and start their waiting periods, with the policy.
            if (policy.getCoverStartDate() != null) {
                life.startWithPolicy(policy.getCoverStartDate());
            }
            LocalDate from = life.getEffectiveFrom() != null ? life.getEffectiveFrom() : policy.getCoverStartDate();
            LocalDate waiting = life.getWaitingPeriodStart() != null ? life.getWaitingPeriodStart() : from;
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("policyRef", policyRef);
            data.put("lifeId", life.getId());
            data.put("fullName", life.getFullName());
            data.put("relationship", life.getLifeType());
            data.put("effectiveFrom", from == null ? null : from.toString());
            data.put("waitingPeriodStart", waiting == null ? null : waiting.toString());
            data.put("coverAmount", life.getCoverAmount());
            data.put("source", "ISSUE");
            outbox.publish(Events.INSURED_LIFE_ADDED, policyRef, data, WorkflowHistory.SYSTEM, correlationId);
        }
    }

    private boolean announced(String policyRef, Long lifeId) {
        return em.createQuery("select count(e) from OutboxEvent e where e.eventType = :type and e.aggregateRef = :ref"
                        + " and e.payload like :life", Long.class)
                .setParameter("type", Events.INSURED_LIFE_ADDED).setParameter("ref", policyRef)
                .setParameter("life", "%\"lifeId\":" + lifeId + ",%").getSingleResult() > 0;
    }

    /**
     * On PolicyTerminated (termination, cancellation, lapse or a claim that ends the policy): the lives still covered
     * cease with it, each with InsuredLifeCeased. Lives already ceased are left alone, so a replay changes nothing.
     */
    @Transactional
    public void ceaseLivesWithPolicy(String policyRef, String cause, String endedOn, String correlationId) {
        InsurancePolicy policy = em.createQuery("select p from InsurancePolicy p where p.ref = :ref", InsurancePolicy.class)
                .setParameter("ref", policyRef).getResultStream().findFirst().orElse(null);
        if (policy == null || IN_FORCE.contains(policy.getStatus())
                || PolicyWorkflow.PENDING_PAYMENT.equals(policy.getStatus())) {
            return;
        }
        LocalDate on = policy.getTerminatedOn() != null ? policy.getTerminatedOn()
                : endedOn != null && !"null".equals(endedOn) ? LocalDate.parse(endedOn) : com.nsure.common.BusinessTime.today();
        String reason = "Policy ended: " + (cause == null ? policy.getStatus()
                : cause.charAt(0) + cause.substring(1).toLowerCase(Locale.ROOT).replace('_', ' '));
        for (PolicyLifeCover life : lives(policy)) {
            if (life.isActiveLife()) {
                ceaseLife(policy, life, on, reason, WorkflowHistory.SYSTEM, correlationId);
            }
        }
    }

    /** Raises a review task for every active life that reaches an age limit within the next 90 days. */
    @Transactional
    public ServicingViews.RunResult runLifeReviews() {
        AppUser user = user("MANAGE_SERVICING");
        return runLifeReviews(user.getUsername());
    }

    /**
     * Raises age reviews and cessation tasks each product's review lead time ahead (NS-IL04-005); runs daily
     * ({@code nsure.servicing.review-cron}). A dependant whose cover cessation date has passed while the cessation
     * task is still open is ceased on that date (cover cannot outlive the product's cessation age).
     */
    @Transactional
    public ServicingViews.RunResult runLifeReviews(String actor) {
        List<String> created = new ArrayList<>();
        LocalDate today = com.nsure.common.BusinessTime.today();
        for (LifeReview r : em.createQuery("select r from LifeReview r where r.status = 'OPEN'"
                + " and r.reviewType = 'AGE_CESSATION' and r.dueDate < :today", LifeReview.class)
                .setParameter("today", today).getResultList()) {
            PolicyLifeCover life = em.find(PolicyLifeCover.class, r.lifeId);
            if (life == null || !life.isActiveLife() || life.isMainInsured()) {
                continue;
            }
            InsurancePolicy policy = workflow.policy(r.policyRef);
            ceaseLife(policy, life, r.dueDate, "Reached the cover cessation age", actor);
            policy.setPremium(Money.of(policy.getPremium().subtract(life.getMonthlyPremium()).max(BigDecimal.ZERO)));
            r.status = "CEASED";
            r.note = clip(r.note + " Ceased automatically on " + r.dueDate + ".", 500);
            r.closedBy = actor;
            r.closedAt = LocalDateTime.now();
            created.add(policy.getRef() + " · " + life.getFullName() + " ceased");
        }
        for (PolicyLifeCover life : em.createQuery("select l from PolicyLifeCover l where l.policy is not null"
                + " and l.lifeStatus = 'ACTIVE'", PolicyLifeCover.class).getResultList()) {
            InsurancePolicy policy = life.getPolicy();
            if (!IN_FORCE.contains(policy.getStatus()) || life.getDateOfBirth() == null) {
                continue;
            }
            ServicingRule rule = servicingRule(policy.getProduct());
            if (!agesConfigured(rule)) {
                continue; // NS-IL04-002: no configured ages, no review against an invented one
            }
            LocalDate horizon = today.plusDays(rule.reviewLeadDays);
            boolean child = life.getLifeType() != null && life.getLifeType().toLowerCase(Locale.ROOT).contains("child");
            if (child) {
                raiseReview(policy, life, "CHILD_AGE_LIMIT", life.getDateOfBirth().plusYears(rule.childReviewAge),
                        horizon, "Reaches " + rule.childReviewAge + ": confirm student or dependency status, or cease"
                                + " cover.", created, actor);
            }
            raiseReview(policy, life, "AGE_CESSATION", life.getDateOfBirth().plusYears(rule.maxCoverAge), horizon,
                    "Reaches the cover cessation age of " + rule.maxCoverAge + ".", created, actor);
            // NS-IL04-005: a student or disability extension ends on its date unless renewed with new evidence.
            for (Map<String, Object> ext : dependantRules.extensions(life.getId())) {
                Object until = ext.get("valid_until");
                LocalDate end = until instanceof java.sql.Date d ? d.toLocalDate()
                        : until instanceof LocalDate d2 ? d2 : until == null ? null : LocalDate.parse(until.toString());
                if (end != null && end.getYear() < 9999) {
                    raiseReview(policy, life, "EXTENSION_END", end, horizon, "The " + String.valueOf(ext.get("rule_type"))
                            .toLowerCase(Locale.ROOT).replace('_', ' ') + " extension ends: renew it with new evidence"
                            + " or cease cover.", created, actor);
                }
                break;
            }
        }
        return new ServicingViews.RunResult(created.size(), created);
    }

    private void raiseReview(InsurancePolicy policy, PolicyLifeCover life, String type, LocalDate due, LocalDate horizon,
            String note, List<String> created, String actor) {
        if (due.isAfter(horizon) || count("select count(r) from LifeReview r where r.lifeId = " + life.getId()
                + " and r.reviewType = '" + type + "'") > 0) {
            return;
        }
        LifeReview r = new LifeReview();
        r.policyRef = policy.getRef();
        r.lifeId = life.getId();
        r.lifeName = life.getFullName();
        r.reviewType = type;
        r.dueDate = due;
        r.status = "OPEN";
        r.note = note;
        r.createdAt = LocalDateTime.now();
        em.persist(r);
        created.add(policy.getRef() + " · " + life.getFullName());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("policyRef", policy.getRef());
        data.put("lifeId", life.getId());
        data.put("fullName", life.getFullName());
        data.put("reviewType", type);
        data.put("dueDate", due.toString());
        outbox.publish(Events.DEPENDANT_ELIGIBILITY_CHANGED, policy.getRef(), data, actor);
    }

    @Transactional(readOnly = true)
    public List<ServicingViews.LifeReviewView> lifeReviews() {
        user("READ_SERVICING");
        return em.createQuery("select r from LifeReview r order by r.status desc, r.dueDate", LifeReview.class)
                .getResultList().stream().map(this::reviewView).toList();
    }

    /** {outcome CONTINUE|CEASE, note}: closes a review; CEASE ends the life's cover from the due date or today. */
    @Transactional
    public ServicingViews.LifeReviewView closeReview(Long id, JsonNode body) {
        AppUser user = user("MANAGE_SERVICING");
        LifeReview r = em.find(LifeReview.class, id);
        if (r == null) {
            throw new NotFoundException("Review not found");
        }
        if (!"OPEN".equals(r.status)) {
            throw new ConflictException("This review is already closed.");
        }
        String outcome = required(body, "outcome", 20).toUpperCase(Locale.ROOT);
        String note = required(body, "note", 400);
        if (!Set.of("CONTINUE", "CEASE").contains(outcome)) {
            throw new IllegalArgumentException("Choose the outcome: continue cover or cease it.");
        }
        if ("CONTINUE".equals(outcome) && Set.of("CHILD_AGE_LIMIT", "EXTENSION_END").contains(r.reviewType)) {
            // NS-IL04-005: a child continues past the age limit only on a student or disability rule the product
            // supplies, with its evidence; the extension's end raises its own review.
            InsurancePolicy policy = workflow.policy(r.policyRef);
            PolicyLifeCover life = em.find(PolicyLifeCover.class, r.lifeId);
            LocalDate until = dependantRules.recordExtension(r.policyRef, policy.getProduct(), r.lifeId,
                    life == null ? null : life.getDateOfBirth(), optional(body, "basis"), optional(body, "evidence"),
                    user.getUsername());
            note = note + " Continued as " + optional(body, "basis").toLowerCase(Locale.ROOT).replace('_', ' ')
                    + (until.getYear() == 9999 ? "" : " until " + until) + ".";
        }
        if ("CEASE".equals(outcome)) {
            InsurancePolicy policy = workflow.policy(r.policyRef);
            PolicyLifeCover life = em.find(PolicyLifeCover.class, r.lifeId);
            if (life != null && life.isActiveLife()) {
                if (life.isMainInsured()) {
                    throw new IllegalArgumentException("The main insured's cover ends by terminating the policy.");
                }
                LocalDate on = r.dueDate.isAfter(com.nsure.common.BusinessTime.today()) ? r.dueDate : com.nsure.common.BusinessTime.today();
                ceaseLife(policy, life, on, "Age review: " + note, user.getUsername());
                policy.setPremium(Money.of(policy.getPremium().subtract(life.getMonthlyPremium()).max(BigDecimal.ZERO)));
                history.record(WorkflowHistory.POLICY, policy.getRef(), policy.getCustomerName(), "Life Ceased",
                        policy.getStatus(), policy.getStatus(), life.getFullName() + " ceased after age review: " + note,
                        user.getUsername(), on);
            }
        }
        r.status = "CEASE".equals(outcome) ? "CEASED" : "CONTINUED";
        r.note = clip(r.note + " Outcome: " + note, 500);
        r.closedBy = user.getUsername();
        r.closedAt = LocalDateTime.now();
        // IL04: the review's outcome changes (or confirms) the dependant's eligibility.
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("policyRef", r.policyRef);
        data.put("lifeId", r.lifeId);
        data.put("fullName", r.lifeName);
        data.put("reviewType", r.reviewType);
        data.put("dueDate", r.dueDate.toString());
        data.put("outcome", r.status);
        outbox.publish(Events.DEPENDANT_ELIGIBILITY_CHANGED, r.policyRef, data, user.getUsername());
        return reviewView(r);
    }

    // ── contractual benefits (NS-IL03-005) ────────────────────────────────────────────────────────

    /** Raises every benefit that has fallen due by today. Running it again raises nothing twice. */
    @Transactional
    public ServicingViews.RunResult runBenefits() {
        AppUser user = user("MANAGE_SERVICING");
        return runBenefits(user.getUsername());
    }

    /** Raises every benefit that has fallen due by today; also run daily by {@link ServicingJobs} (NS-IL03-005). */
    @Transactional
    public ServicingViews.RunResult runBenefits(String actor) {
        LocalDate today = com.nsure.common.BusinessTime.today();
        List<String> created = new ArrayList<>();
        for (InsurancePolicy policy : em.createQuery("select p from InsurancePolicy p where p.status in :s"
                + " and p.coverStartDate is not null", InsurancePolicy.class)
                .setParameter("s", PolicyWorkflow.IN_COVER).getResultList()) {
            for (ServicingViews.ScheduledBenefit due : dueBenefits(policy, benefitRules(policy.getProduct()), today)) {
                if (em.createQuery("select count(b) from BenefitEvent b where b.policyRef = :ref and b.benefitType = :type"
                                + " and b.dueDate = :due", Long.class)
                        .setParameter("ref", policy.getRef()).setParameter("type", due.benefitType())
                        .setParameter("due", due.dueDate()).getSingleResult() > 0) {
                    continue;
                }
                BenefitEvent b = benefitEvent(policy, due.benefitType(), due.dueDate(), due.amount(), due.basis());
                created.add(b.ref);
                publishDue(b, actor);
            }
        }
        return new ServicingViews.RunResult(created.size(), created);
    }

    @Transactional(readOnly = true)
    public List<ServicingViews.BenefitEventView> benefitEvents(String status) {
        user("READ_SERVICING");
        return em.createQuery("select b from BenefitEvent b order by b.id desc", BenefitEvent.class).getResultList()
                .stream().filter(b -> status == null || status.isBlank() || status.equalsIgnoreCase(b.status))
                .map(this::benefitView).toList();
    }

    /** {approve true|false, note}: assesses a benefit that has fallen due. */
    @Transactional
    public ServicingViews.BenefitEventView decideBenefit(String ref, JsonNode body) {
        AppUser user = user("APPROVE_BENEFIT");
        BenefitEvent b = benefit(ref);
        if (!DUE.equals(b.status)) {
            throw new ConflictException(ref + " is already " + b.status.toLowerCase(Locale.ROOT) + ".");
        }
        String note = required(body, "note", 500);
        b.decidedBy = user.getUsername();
        b.decidedAt = LocalDateTime.now();
        b.decisionNote = note;
        boolean approve = body.path("approve").asBoolean(false);
        if (approve) {
            // NS-IL03-005: the benefit is assessed like any benefit event (SH05): the cover must have been in force on
            // the date the benefit fell due, as the claims service decides it.
            InsurancePolicy policy = workflow.policy(b.policyRef);
            com.nsure.portfolio.ClaimWorkflow assessor = claims.getIfAvailable();
            if (assessor != null && b.dueDate != null) {
                // A maturity or return of premium falls due as the term ends: the cover must have run to that day.
                LocalDate on = Set.of(MATURITY, RETURN_OF_PREMIUM).contains(b.benefitType) ? b.dueDate.minusDays(1)
                        : b.dueDate;
                if (!SURRENDER.equals(b.benefitType) && !assessor.coverInForceOnDate(policy, on)) {
                    throw new IllegalArgumentException(ref + " cannot be approved: on " + on + " the policy was "
                            + assessor.policyStateOn(policy, on) + ", not in cover.");
                }
                b.basis = clip(b.basis + " Assessed (SH05): policy " + assessor.policyStateOn(policy, on) + " on " + on
                        + ".", 1000);
            }
        }
        b.status = approve ? APPROVED : DECLINED;
        if (approve && SURRENDER.equals(b.benefitType)) {
            // The contract ends when its surrender is approved; the value is then paid like any other benefit.
            workflow.terminate(b.policyRef, "SURRENDER", "Surrendered for " + Money.text(b.amount) + " (" + ref + ")",
                    com.nsure.common.BusinessTime.today(), user.getUsername());
        }
        audit.record(user.getUsername(), "Benefit " + b.status.toLowerCase(Locale.ROOT), "Policy", b.policyRef,
                ref + " " + b.benefitType + " " + Money.text(b.amount) + ": " + note);
        return benefitView(b);
    }

    /** {paymentReference}: records the payout of an approved benefit; the subledger posts it from the event. */
    @Transactional
    public ServicingViews.BenefitEventView payBenefit(String ref, JsonNode body) {
        AppUser user = user("APPROVE_BENEFIT");
        BenefitEvent b = benefit(ref);
        if (!APPROVED.equals(b.status)) {
            throw new ConflictException(ref + " must be approved before it is paid; it is "
                    + b.status.toLowerCase(Locale.ROOT) + ".");
        }
        b.status = PAID;
        b.paidBy = user.getUsername();
        b.paidAt = LocalDateTime.now();
        b.paymentReference = required(body, "paymentReference", 60);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("policyRef", b.policyRef);
        data.put("customerName", b.customerName == null ? "" : b.customerName);
        data.put("product", b.product);
        data.put("benefitRef", b.ref);
        data.put("benefitType", b.benefitType);
        data.put("amount", b.amount.toPlainString());
        data.put("paymentReference", b.paymentReference);
        outbox.publish(Events.BENEFIT_PAID, b.ref, data, user.getUsername());
        InsurancePolicy policy = workflow.policy(b.policyRef);
        history.record(WorkflowHistory.POLICY, b.policyRef, policy.getCustomerName(), "Benefit Paid",
                policy.getStatus(), policy.getStatus(), label(b.benefitType) + " of " + Money.text(b.amount) + " paid ("
                        + ref + ", " + b.paymentReference + ")", user.getUsername());
        if (Set.of(RETURN_OF_PREMIUM, MATURITY).contains(b.benefitType) && IN_FORCE.contains(policy.getStatus())) {
            workflow.terminate(b.policyRef, "MATURITY", label(b.benefitType) + " paid at the end of the term (" + ref
                    + ")", com.nsure.common.BusinessTime.today(), user.getUsername());
        }
        return benefitView(b);
    }

    /** The surrender value, only for a product with an approved surrender rule (AT-IL03-03). */
    @Transactional(readOnly = true)
    public ServicingViews.SurrenderQuote surrenderQuote(String policyRef) {
        user("READ_SERVICING");
        return surrenderValue(workflow.policy(policyRef));
    }

    /** {reason}: asks to surrender; the value is raised as a benefit for approval and payment. */
    @Transactional
    public ServicingViews.BenefitEventView surrender(String policyRef, JsonNode body) {
        AppUser user = user("MANAGE_SERVICING");
        InsurancePolicy policy = workflow.policy(policyRef);
        ServicingViews.SurrenderQuote quote = surrenderValue(policy);
        String reason = required(body, "reason", 300);
        if (em.createQuery("select count(b) from BenefitEvent b where b.policyRef = :ref"
                        + " and b.benefitType = 'SURRENDER' and b.status in ('DUE', 'APPROVED')", Long.class)
                .setParameter("ref", policyRef).getSingleResult() > 0) {
            throw new ConflictException(policyRef + " already has a surrender in progress.");
        }
        BenefitEvent b = benefitEvent(policy, SURRENDER, com.nsure.common.BusinessTime.today(), quote.value(), quote.basis()
                + " Requested: " + reason);
        publishDue(b, user.getUsername());
        return benefitView(b);
    }

    /** {reason}: stops premiums and reduces the sum assured, only for a product with a paid-up rule. */
    @Transactional
    public ServicingViews.ServicingView makePaidUp(String policyRef, JsonNode body) {
        AppUser user = user("APPROVE_ENDORSEMENT");
        InsurancePolicy policy = workflow.policy(policyRef);
        BenefitRule rule = benefitRules(policy.getProduct()).stream().filter(r -> PAID_UP.equals(r.benefitType))
                .findFirst().orElseThrow(() -> new IllegalArgumentException(policy.getProduct()
                        + " has no approved paid-up rule, so its policies cannot be made paid-up."));
        if (!PolicyWorkflow.ACTIVE.equals(policy.getStatus())) {
            throw new IllegalArgumentException("Only an active policy can be made paid-up.");
        }
        long months = monthsInForce(policy);
        if (rule.minMonths != null && months < rule.minMonths) {
            throw new IllegalArgumentException("A paid-up value is available after " + rule.minMonths
                    + " months in force; this policy has " + months + ".");
        }
        String reason = required(body, "reason", 300);
        // NS-IL03-005: the paid-up value is worked out over the product's own term, never an invented one.
        if (rule.termYears == null || rule.termYears < 1) {
            throw new IllegalArgumentException(policy.getProduct() + "'s paid-up rule has no term, so a paid-up value"
                    + " cannot be worked out.");
        }
        int termMonths = rule.termYears * 12;
        BigDecimal reduced = policy.getAmount().multiply(BigDecimal.valueOf(Math.min(months, termMonths)))
                .divide(BigDecimal.valueOf(termMonths), 2, RoundingMode.HALF_UP);
        BigDecimal before = policy.getAmount();
        policy.setAmount(reduced);
        policy.setPremium(Money.of(BigDecimal.ZERO));
        policy.setPremiumFrequency("PAID_UP");
        history.record(WorkflowHistory.POLICY, policyRef, policy.getCustomerName(), "Made Paid-up", policy.getStatus(),
                policy.getStatus(), "Premiums stop; sum assured reduced from " + Money.text(before) + " to "
                        + Money.text(reduced) + " (" + months + " of " + termMonths + " months paid): " + reason,
                user.getUsername(), com.nsure.common.BusinessTime.today());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("policyRef", policyRef);
        data.put("endorsementType", PAID_UP);
        data.put("oldSumAssured", before);
        data.put("newSumAssured", reduced);
        outbox.publish(Events.POLICY_CHANGED, policyRef, data, user.getUsername());
        return view(policyRef);
    }

    private ServicingViews.SurrenderQuote surrenderValue(InsurancePolicy policy) {
        BenefitRule rule = benefitRules(policy.getProduct()).stream().filter(r -> SURRENDER.equals(r.benefitType))
                .findFirst().orElseThrow(() -> new IllegalArgumentException(policy.getProduct()
                        + " has no approved surrender rule, so its policies have no surrender value."));
        if (!IN_FORCE.contains(policy.getStatus())) {
            throw new IllegalArgumentException("Policy " + policy.getRef() + " is " + policy.getStatus()
                    + " and cannot be surrendered.");
        }
        long months = monthsInForce(policy);
        if (rule.minMonths != null && months < rule.minMonths) {
            throw new IllegalArgumentException("A surrender value is available after " + rule.minMonths
                    + " months in force; this policy has " + months + ".");
        }
        BigDecimal paid = premiumsPaid(policy.getRef())[1];
        BigDecimal percent = rule.percent == null ? BigDecimal.ZERO : rule.percent;
        BigDecimal value = paid.multiply(percent).divide(HUNDRED, 2, RoundingMode.HALF_UP);
        return new ServicingViews.SurrenderQuote(policy.getRef(), value, percent.stripTrailingZeros().toPlainString()
                + "% of premiums paid " + Money.text(paid) + " after " + months + " months in force.", months);
    }

    /** Benefits whose due date has passed and which the policy qualifies for. */
    private List<ServicingViews.ScheduledBenefit> dueBenefits(InsurancePolicy policy, List<BenefitRule> rules,
            LocalDate asOf) {
        return scheduleUpTo(policy, rules, asOf, true);
    }

    /** What the product's rules will make due next: shown on the policy before anything is owed. */
    private List<ServicingViews.ScheduledBenefit> schedule(InsurancePolicy policy, List<BenefitRule> rules) {
        if (policy.getCoverStartDate() == null || !IN_FORCE.contains(policy.getStatus())) {
            return List.of();
        }
        return scheduleUpTo(policy, rules, null, false);
    }

    private List<ServicingViews.ScheduledBenefit> scheduleUpTo(InsurancePolicy policy, List<BenefitRule> rules,
            LocalDate asOf, boolean dueOnly) {
        LocalDate start = policy.getCoverStartDate();
        LocalDate today = com.nsure.common.BusinessTime.today();
        List<ServicingViews.ScheduledBenefit> out = new ArrayList<>();
        for (BenefitRule rule : rules) {
            if (CASHBACK.equals(rule.benefitType) && rule.intervalMonths != null && rule.premiumMultiple != null) {
                BigDecimal amount = Money.of(policy.getPremium().multiply(rule.premiumMultiple));
                String basis = rule.premiumMultiple.stripTrailingZeros().toPlainString() + " × monthly premium "
                        + Money.text(policy.getPremium()) + " after every " + rule.intervalMonths
                        + " months in force (cover from " + start + ").";
                if (dueOnly) {
                    for (LocalDate due = start.plusMonths(rule.intervalMonths); !due.isAfter(asOf);
                            due = due.plusMonths(rule.intervalMonths)) {
                        out.add(new ServicingViews.ScheduledBenefit(CASHBACK, due, amount, basis));
                    }
                } else {
                    LocalDate next = start.plusMonths(rule.intervalMonths);
                    while (!next.isAfter(today)) {
                        next = next.plusMonths(rule.intervalMonths);
                    }
                    out.add(new ServicingViews.ScheduledBenefit(CASHBACK, next, amount, basis));
                }
            } else if (Set.of(RETURN_OF_PREMIUM, MATURITY).contains(rule.benefitType)
                    && (policy.getTermYears() != null || rule.termYears != null)) {
                // Section 06 Term Life: a policy with a selected term pays at the end of its own term.
                int term = policy.getTermYears() != null ? policy.getTermYears() : rule.termYears;
                LocalDate due = start.plusYears(term);
                BigDecimal percent = rule.percent == null ? HUNDRED : rule.percent;
                if (dueOnly) {
                    if (!due.isAfter(asOf)) {
                        BigDecimal paid = premiumsPaid(policy.getRef())[1];
                        out.add(new ServicingViews.ScheduledBenefit(rule.benefitType, due,
                                paid.multiply(percent).divide(HUNDRED, 2, RoundingMode.HALF_UP),
                                percent.stripTrailingZeros().toPlainString() + "% of premiums paid " + Money.text(paid)
                                        + " on survival to the end of the " + term + "-year term."));
                    }
                } else if (due.isAfter(today)) {
                    BigDecimal projected = policy.getPremium().multiply(BigDecimal.valueOf(12L * term))
                            .multiply(percent).divide(HUNDRED, 2, RoundingMode.HALF_UP);
                    out.add(new ServicingViews.ScheduledBenefit(rule.benefitType, due, projected,
                            percent.stripTrailingZeros().toPlainString() + "% of the premiums paid by then, on survival"
                                    + " to the end of the " + term + "-year term (shown if every premium is"
                                    + " paid at today's premium)."));
                }
            }
        }
        out.sort(java.util.Comparator.comparing(ServicingViews.ScheduledBenefit::dueDate));
        return out;
    }

    private BenefitEvent benefitEvent(InsurancePolicy policy, String type, LocalDate due, BigDecimal amount,
            String basis) {
        BenefitEvent b = new BenefitEvent();
        b.ref = numbers.next("BEN-", 6, () -> 0);
        b.policyRef = policy.getRef();
        b.customerName = policy.getCustomerName();
        b.product = policy.getProduct();
        b.benefitType = type;
        b.dueDate = due;
        b.amount = Money.of(amount);
        b.basis = clip(basis, 1000);
        b.status = DUE;
        b.createdAt = LocalDateTime.now();
        em.persist(b);
        return b;
    }

    private void publishDue(BenefitEvent b, String actor) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("policyRef", b.policyRef);
        data.put("customerName", b.customerName == null ? "" : b.customerName);
        data.put("product", b.product);
        data.put("benefitRef", b.ref);
        data.put("benefitType", b.benefitType);
        data.put("dueDate", b.dueDate.toString());
        data.put("amount", b.amount.toPlainString());
        outbox.publish(Events.BENEFIT_DUE, b.ref, data, actor);
    }

    // ── reinstatement and termination (NS-IL03-004) ───────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<ServicingViews.PolicyView> reinstatements() {
        user("READ_SERVICING");
        return em.createQuery("select p from InsurancePolicy p where p.status = :s order by p.id desc",
                        InsurancePolicy.class)
                .setParameter("s", PolicyWorkflow.REINSTATEMENT_PENDING).getResultList().stream()
                .map(this::policyView).toList();
    }

    /** §09-POLICY {reason, healthDeclaration}: asks to reinstate a lapsed policy; someone else decides it. */
    @Transactional
    public ServicingViews.PolicyView requestReinstatement(String policyRef, JsonNode body) {
        AppUser user = user("MANAGE_SERVICING");
        String reason = body == null || !body.hasNonNull("reason") ? null : body.get("reason").asText();
        InsurancePolicy policy = workflow.requestReinstatement(policyRef, reason,
                body != null && body.path("healthDeclaration").asBoolean(false), user.getUsername());
        return policyView(policy);
    }

    /** {approve true|false, note} */
    @Transactional
    public ServicingViews.PolicyView decideReinstatement(String policyRef, JsonNode body) {
        AppUser user = user("APPROVE_ENDORSEMENT");
        String note = required(body, "note", 400);
        InsurancePolicy policy = body.path("approve").asBoolean(false)
                ? workflow.approveReinstatement(policyRef, note, user.getUsername())
                : workflow.declineReinstatement(policyRef, note, user.getUsername());
        audit.record(user.getUsername(), "Reinstatement decided", "Policy", policyRef, policy.getStatus() + ": " + note);
        return policyView(policy);
    }

    /** {reason DEATH|MATURITY|OTHER, note, effectiveDate?}: ends the contract for a stated cause. */
    @Transactional
    public ServicingViews.PolicyView terminate(String policyRef, JsonNode body) {
        AppUser user = user("APPROVE_ENDORSEMENT");
        String cause = required(body, "reason", 30).toUpperCase(Locale.ROOT);
        // IL03: the cause distinguishes death, cancellation, expiry and other approved causes. Lapse and surrender
        // keep their own processes (the premium sweep and the product's surrender benefit).
        if (!TERMINATION_CAUSES.contains(cause)) {
            throw new IllegalArgumentException("Choose the cause: death, cancellation, expiry, maturity or other. Lapse"
                    + " and surrender have their own processes.");
        }
        String note = required(body, "note", 400);
        LocalDate on = optional(body, "effectiveDate") == null ? com.nsure.common.BusinessTime.today()
                : LocalDate.parse(optional(body, "effectiveDate"));
        // A cancellation goes through the cancellation process: cooling-off is flagged, PolicyCancelled is published,
        // and cover runs to the end of today.
        InsurancePolicy policy = "CANCELLATION".equals(cause)
                ? workflow.cancel(policyRef, note, user.getUsername())
                : workflow.terminate(policyRef, cause, note, on, user.getUsername());
        audit.record(user.getUsername(), "Policy terminated", "Policy", policyRef, cause + ": " + note);
        return policyView(policy);
    }

    // ── rules ─────────────────────────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<ServicingViews.BenefitRuleView> benefitRuleViews() {
        user("READ_SERVICING");
        return em.createQuery("select r from BenefitRule r order by r.product, r.benefitType", BenefitRule.class)
                .getResultList().stream().map(this::ruleView).toList();
    }

    /** {product, benefitType, intervalMonths?, premiumMultiple?, percent?, minMonths?, termYears?, description, active} */
    @Transactional
    public ServicingViews.BenefitRuleView saveBenefitRule(JsonNode body) {
        AppUser user = user("MANAGE_BENEFIT_RULE");
        if (benefitRuleApproval) {
            // NS-IL03-005: the change is checked now and held; it takes effect when someone else approves it.
            BenefitRule proposed = new BenefitRule();
            validateBenefitRule(body, proposed);
            Number count = (Number) em.createNativeQuery("select count(*) from srv_benefit_rule_change").getSingleResult();
            String ref = String.format("BRC-%05d", count.intValue() + 1);
            em.createNativeQuery("insert into srv_benefit_rule_change (record_ref, product, benefit_type, payload, status,"
                            + " requested_by, requested_at) values (?, ?, ?, ?, 'REQUESTED', ?, ?)")
                    .setParameter(1, ref).setParameter(2, proposed.product).setParameter(3, proposed.benefitType)
                    .setParameter(4, body.toString()).setParameter(5, user.getUsername())
                    .setParameter(6, LocalDateTime.now()).executeUpdate();
            audit.record(user.getUsername(), "Benefit rule change requested", "Product", proposed.product,
                    ref + " " + proposed.benefitType);
            proposed.updatedBy = user.getUsername();
            proposed.updatedAt = LocalDateTime.now();
            ServicingViews.BenefitRuleView v = ruleView(proposed);
            return new ServicingViews.BenefitRuleView(v.id(), v.product(), v.benefitType(), v.intervalMonths(),
                    v.premiumMultiple(), v.percent(), v.minMonths(), v.termYears(), v.description(), v.active(),
                    v.updatedBy(), v.updatedAt(), ref);
        }
        return applyBenefitRule(body, user.getUsername());
    }

    /** Applies a benefit rule change (directly, or once approved); {@code actor} is who made it take effect. */
    @Transactional
    public ServicingViews.BenefitRuleView applyBenefitRule(JsonNode body, String actor) {
        String product = required(body, "product", 60);
        String type0 = required(body, "benefitType", 30).toUpperCase(Locale.ROOT);
        BenefitRule r = em.createQuery("select r from BenefitRule r where r.product = :p and r.benefitType = :t",
                BenefitRule.class).setParameter("p", product).setParameter("t", type0).getResultStream().findFirst()
                .orElseGet(BenefitRule::new);
        validateBenefitRule(body, r);
        r.updatedBy = actor;
        r.updatedAt = LocalDateTime.now();
        em.persist(r);
        em.flush();
        audit.record(actor, "Benefit rule saved", "Product", product, type0 + (r.active ? "" : " (inactive)"));
        return ruleView(r);
    }

    /** Checks a benefit rule body and copies it onto {@code r} (which may be a transient copy). */
    private void validateBenefitRule(JsonNode body, BenefitRule r) {
        String product = required(body, "product", 60);
        String type = required(body, "benefitType", 30).toUpperCase(Locale.ROOT);
        if (!BENEFIT_TYPES.contains(type)) {
            throw new IllegalArgumentException("benefitType must be one of " + String.join(", ",
                    BENEFIT_TYPES.stream().sorted().toList()) + ".");
        }
        if (em.createQuery("select count(p) from InsuranceProduct p where p.name = :name", Long.class)
                .setParameter("name", product).getSingleResult() == 0) {
            throw new IllegalArgumentException(product + " is not a product.");
        }
        r.product = product;
        r.benefitType = type;
        r.intervalMonths = integer(body, "intervalMonths");
        r.premiumMultiple = decimal(body, "premiumMultiple");
        r.percent = decimal(body, "percent");
        r.minMonths = integer(body, "minMonths");
        r.termYears = integer(body, "termYears");
        r.description = required(body, "description", 500);
        r.active = !body.has("active") || body.path("active").asBoolean(true);
        if (CASHBACK.equals(type) && (r.intervalMonths == null || r.intervalMonths < 1 || r.premiumMultiple == null)) {
            throw new IllegalArgumentException("A cashback rule needs intervalMonths and premiumMultiple.");
        }
        if (Set.of(RETURN_OF_PREMIUM, MATURITY).contains(type) && (r.termYears == null || r.termYears < 1)) {
            throw new IllegalArgumentException("A return-of-premium or maturity rule needs termYears.");
        }
        if (SURRENDER.equals(type) && (r.percent == null || r.percent.signum() <= 0)) {
            throw new IllegalArgumentException("A surrender rule needs the percent of premiums paid that is returned.");
        }
        // NS-IL03-005: a paid-up value needs the product's own term; there is no invented default.
        if (PAID_UP.equals(type) && (r.termYears == null || r.termYears < 1)) {
            throw new IllegalArgumentException("A paid-up rule needs termYears (the premium-paying term the paid-up"
                    + " value is worked out over).");
        }
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> benefitRuleChanges() {
        user("READ_SERVICING");
        return jdbcRows("select record_ref, product, benefit_type, payload, status, requested_by, requested_at,"
                + " decided_by, decided_at, decision_note from srv_benefit_rule_change order by id desc");
    }

    /** {approve, note}: a second person approves (and applies) or rejects a benefit rule change. */
    @Transactional
    public Map<String, Object> decideBenefitRuleChange(String ref, JsonNode body) {
        AppUser user = user("MANAGE_BENEFIT_RULE");
        List<Map<String, Object>> rows = jdbcRows("select record_ref, product, benefit_type, payload, status,"
                + " requested_by, requested_at, decided_by, decided_at, decision_note from srv_benefit_rule_change"
                + " where record_ref = ?", ref);
        if (rows.isEmpty()) {
            throw new NotFoundException("Benefit rule change " + ref + " not found");
        }
        Map<String, Object> row = rows.get(0);
        if (!"REQUESTED".equals(row.get("status"))) {
            throw new ConflictException(ref + " is already " + String.valueOf(row.get("status")).toLowerCase(Locale.ROOT)
                    + ".");
        }
        if (user.getUsername().equalsIgnoreCase(String.valueOf(row.get("requestedBy")))) {
            throw new NoAuthorizationException("You asked for " + ref + ", so someone else must approve it.");
        }
        String note = required(body, "note", 1000);
        boolean approve = body.path("approve").asBoolean(false);
        if (approve) {
            try {
                applyBenefitRule(mapper.readTree(String.valueOf(row.get("payload"))), user.getUsername());
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException("Stored rule change " + ref + " is unreadable", e);
            }
        }
        em.createNativeQuery("update srv_benefit_rule_change set status = ?, decided_by = ?, decided_at = ?,"
                        + " decision_note = ? where record_ref = ?")
                .setParameter(1, approve ? "APPROVED" : "REJECTED").setParameter(2, user.getUsername())
                .setParameter(3, LocalDateTime.now()).setParameter(4, note).setParameter(5, ref).executeUpdate();
        audit.record(user.getUsername(), "Benefit rule change " + (approve ? "approved" : "rejected"), "Product",
                String.valueOf(row.get("product")), ref + ": " + note);
        return jdbcRows("select record_ref, product, benefit_type, payload, status, requested_by, requested_at,"
                + " decided_by, decided_at, decision_note from srv_benefit_rule_change where record_ref = ?", ref).get(0);
    }

    /** Native rows as camelCase maps (record_ref is "ref"). */
    private List<Map<String, Object>> jdbcRows(String sql, Object... params) {
        String[] cols = sql.substring(sql.indexOf("select") + 6, sql.indexOf(" from ")).split(",");
        jakarta.persistence.Query query = em.createNativeQuery(sql);
        for (int i = 0; i < params.length; i++) {
            query.setParameter(i + 1, params[i]);
        }
        List<?> raw = query.getResultList();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : raw) {
            Object[] values = o instanceof Object[] a ? a : new Object[] {o};
            Map<String, Object> m = new LinkedHashMap<>();
            for (int i = 0; i < cols.length && i < values.length; i++) {
                String c = cols[i].trim();
                m.put("record_ref".equals(c) ? "ref" : camel(c), values[i] instanceof java.sql.Timestamp t
                        ? t.toLocalDateTime() : values[i]);
            }
            out.add(m);
        }
        return out;
    }

    private static String camel(String snake) {
        StringBuilder b = new StringBuilder();
        boolean up = false;
        for (char ch : snake.toCharArray()) {
            if (ch == '_') {
                up = true;
            } else {
                b.append(up ? Character.toUpperCase(ch) : ch);
                up = false;
            }
        }
        return b.toString();
    }

    @Transactional(readOnly = true)
    public List<ServicingViews.ServicingRuleView> servicingRules() {
        user("READ_SERVICING");
        return em.createQuery("select r from ServicingRule r order by r.product", ServicingRule.class).getResultList()
                .stream().map(this::servicingRuleView).toList();
    }

    /** {reinstatementNeedsApproval, maxBackdateDays, childReviewAge, maxCoverAge} */
    @Transactional
    public ServicingViews.ServicingRuleView saveServicingRule(Long id, JsonNode body) {
        AppUser user = user("MANAGE_BENEFIT_RULE");
        ServicingRule r = em.find(ServicingRule.class, id);
        if (r == null) {
            throw new NotFoundException("Servicing rule not found");
        }
        r.reinstatementNeedsApproval = body.path("reinstatementNeedsApproval").asBoolean(r.reinstatementNeedsApproval);
        r.maxBackdateDays = body.path("maxBackdateDays").asInt(r.maxBackdateDays);
        r.childReviewAge = body.path("childReviewAge").asInt(r.childReviewAge);
        r.maxCoverAge = body.path("maxCoverAge").asInt(r.maxCoverAge);
        if (r.maxBackdateDays < 0 || r.maxBackdateDays > 3650 || r.childReviewAge < 1 || r.maxCoverAge < r.childReviewAge
                || r.maxCoverAge > 120) {
            throw new IllegalArgumentException("Backdating is 0–3650 days and ages must satisfy 1 ≤ child review age ≤"
                    + " cover cessation age ≤ 120.");
        }
        // NS-IL04-003/005, NS-IL03-004: continuity, removal approval, review lead time, lapse and cooling-off.
        String continuity = optional(body, "lifeContinuity");
        if (continuity != null) {
            continuity = continuity.toUpperCase(Locale.ROOT);
            if (!Set.of("KEEP_EARLIEST", "RESTART").contains(continuity)) {
                throw new IllegalArgumentException("lifeContinuity must be KEEP_EARLIEST or RESTART.");
            }
            r.lifeContinuity = continuity;
        }
        String removal = optional(body, "removalApproval");
        if (removal != null) {
            removal = removal.toUpperCase(Locale.ROOT);
            if (!Set.of("BACKDATED", "ALWAYS").contains(removal)) {
                throw new IllegalArgumentException("removalApproval must be BACKDATED or ALWAYS.");
            }
            r.removalApproval = removal;
        }
        if (body.has("termOptions")) {
            String terms = optional(body, "termOptions");
            if (terms != null && !terms.matches("\\s*\\d{1,2}(\\s*,\\s*\\d{1,2})*\\s*")) {
                throw new IllegalArgumentException("termOptions is a list of terms in years, e.g. 10,12,15.");
            }
            r.termOptions = terms == null ? null : terms.replace(" ", "");
        }
        r.reviewLeadDays = body.path("reviewLeadDays").asInt(r.reviewLeadDays);
        r.noCoverMonths = body.path("noCoverMonths").asInt(r.noCoverMonths);
        r.coolingOffDays = body.path("coolingOffDays").asInt(r.coolingOffDays);
        if (r.reviewLeadDays < 0 || r.reviewLeadDays > 365 || r.noCoverMonths < 0 || r.noCoverMonths > 24
                || r.coolingOffDays < 0 || r.coolingOffDays > 90) {
            throw new IllegalArgumentException("Review lead time is 0–365 days, the period without cover 0–24 months and"
                    + " cooling-off 0–90 days.");
        }
        r.updatedBy = user.getUsername();
        r.updatedAt = LocalDateTime.now();
        audit.record(user.getUsername(), "Servicing rule saved", "Product", r.product, null);
        return servicingRuleView(r);
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────

    private BigDecimal proRata(InsurancePolicy policy, BigDecimal monthlyChange, LocalDate effective) {
        if (monthlyChange.signum() == 0 || policy.getNextPremiumDue() == null) {
            return Money.of(BigDecimal.ZERO);
        }
        LocalDate periodEnd = policy.getNextPremiumDue();
        LocalDate periodStart = periodEnd.minusMonths(1);
        LocalDate from = effective.isBefore(periodStart) ? periodStart : effective;
        if (!from.isBefore(periodEnd)) {
            return Money.of(BigDecimal.ZERO);
        }
        long days = ChronoUnit.DAYS.between(periodStart, periodEnd);
        long remaining = ChronoUnit.DAYS.between(from, periodEnd);
        // A backdated change also owes (or refunds) every whole month since it took effect.
        long wholeMonths = effective.isBefore(periodStart) ? ChronoUnit.MONTHS.between(effective, periodStart) : 0;
        return monthlyChange.multiply(BigDecimal.valueOf(remaining)).divide(BigDecimal.valueOf(days), 2,
                RoundingMode.HALF_UP).add(monthlyChange.multiply(BigDecimal.valueOf(wholeMonths)));
    }

    /** The change in monthly commission at the product's renewal rate, when a rule exists. */
    private BigDecimal commissionEffect(String product, BigDecimal premiumChange) {
        BigDecimal rate = em.createQuery("select r.renewalRatePercent from CommissionRule r where r.product = :p"
                        + " order by r.effectiveFrom desc", BigDecimal.class)
                .setParameter("p", product).setMaxResults(1).getResultStream().findFirst().orElse(null);
        return rate == null ? Money.of(BigDecimal.ZERO)
                : premiumChange.multiply(rate).divide(HUNDRED, 2, RoundingMode.HALF_UP);
    }

    /** The change in sum assured ceded under the treaty in force for the product. */
    private BigDecimal reinsuranceEffect(String product, BigDecimal oldSa, BigDecimal newSa, LocalDate on) {
        Treaty treaty = em.createQuery("select t from Treaty t where t.status = :s", Treaty.class)
                .setParameter("s", Treaty.APPROVED).getResultList().stream()
                .filter(t -> t.covers(product) && t.inForceOn(on)).findFirst().orElse(null);
        if (treaty == null) {
            return Money.of(BigDecimal.ZERO);
        }
        if (Treaty.SURPLUS.equals(treaty.getTreatyType())) {
            BigDecimal retention = treaty.getRetention();
            return newSa.subtract(retention).max(BigDecimal.ZERO).subtract(oldSa.subtract(retention).max(BigDecimal.ZERO));
        }
        return newSa.subtract(oldSa).multiply(treaty.getCededPercent()).divide(HUNDRED, 2, RoundingMode.HALF_UP);
    }

    private Optional<InsuranceClaim> claimPaidSince(String policyRef, LocalDate effective) {
        return em.createQuery("select c from InsuranceClaim c where c.policyRef = :ref", InsuranceClaim.class)
                .setParameter("ref", policyRef).getResultList().stream()
                .filter(c -> com.nsure.portfolio.ClaimWorkflow.SETTLED.contains(c.getStatus()))
                .filter(c -> {
                    try {
                        return !LocalDate.parse(c.getEventDate().trim()).isBefore(effective);
                    } catch (RuntimeException unparseable) {
                        return true;
                    }
                })
                .findFirst();
    }

    private long monthsInForce(InsurancePolicy policy) {
        return policy.getCoverStartDate() == null ? 0
                : ChronoUnit.MONTHS.between(policy.getCoverStartDate(), com.nsure.common.BusinessTime.today());
    }

    /** {count, total} of premiums received and not reversed. */
    private BigDecimal[] premiumsPaid(String policyRef) {
        Object[] row = em.createQuery("select count(p), coalesce(sum(p.amount), 0) from PremiumPayment p"
                        + " where p.policyRef = :ref and p.status <> 'REVERSED'", Object[].class)
                .setParameter("ref", policyRef).getSingleResult();
        return new BigDecimal[] {BigDecimal.valueOf((Long) row[0]), Money.of(new BigDecimal(row[1].toString()))};
    }

    private List<PolicyLifeCover> lives(InsurancePolicy policy) {
        return em.createQuery("select l from PolicyLifeCover l where l.policy = :policy order by l.displayOrder",
                PolicyLifeCover.class).setParameter("policy", policy).getResultList();
    }

    private long activeLives(InsurancePolicy policy) {
        return lives(policy).stream().filter(PolicyLifeCover::isActiveLife).count();
    }

    private PolicyLifeCover life(InsurancePolicy policy, long id) {
        PolicyLifeCover life = lives(policy).stream().filter(l -> l.getId().equals(id)).findFirst()
                .orElseThrow(() -> new NotFoundException("That life is not on " + policy.getRef() + "."));
        if (!life.isActiveLife()) {
            throw new ConflictException(life.getFullName() + "'s cover has already ceased.");
        }
        if (life.isMainInsured()) {
            throw new IllegalArgumentException("The main insured cannot be removed; their cover ends with the policy.");
        }
        return life;
    }

    private static void copyLife(com.fasterxml.jackson.databind.node.ObjectNode changes, JsonNode body) {
        changes.put("fullName", body.path("fullName").asText().trim());
        changes.put("relationship", body.path("relationship").asText().trim());
        changes.put("dateOfBirth", body.path("dateOfBirth").asText().trim());
        if (body.hasNonNull("dobEvidence") && !body.get("dobEvidence").asText().isBlank()) {
            changes.put("dobEvidence", body.get("dobEvidence").asText().trim());
        }
    }

    private CoverTier tier(String product, String tierName) {
        return em.createQuery("select t from CoverTier t where t.product.name = :product and t.name = :tier"
                        + " and t.active = true", CoverTier.class)
                .setParameter("product", product).setParameter("tier", tierName.trim()).getResultStream().findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Plan " + tierName + " is not available for " + product
                        + "."));
    }

    private CustomerAccount customer(String ref) {
        return em.createQuery("select c from CustomerAccount c where c.ref = :ref", CustomerAccount.class)
                .setParameter("ref", ref).getResultStream().findFirst()
                .orElseThrow(() -> new NotFoundException("Customer " + ref + " not found"));
    }

    private List<BenefitRule> benefitRules(String product) {
        return em.createQuery("select r from BenefitRule r where r.product = :p and r.active = true", BenefitRule.class)
                .setParameter("p", product).getResultList();
    }

    private ServicingRule servicingRule(String product) {
        return em.createQuery("select r from ServicingRule r where r.product = :p", ServicingRule.class)
                .setParameter("p", product).getResultStream().findFirst().orElseGet(() -> {
                    // NS-IL04-002: without a configured rule there are no ages (0 = not configured); the spec forbids
                    // invented age defaults, so nothing is reviewed or ceased against a guess.
                    ServicingRule fallback = new ServicingRule();
                    fallback.product = product;
                    fallback.maxBackdateDays = 90;
                    fallback.childReviewAge = 0;
                    fallback.maxCoverAge = 0;
                    return fallback;
                });
    }

    /** True when the product's servicing rule states its child review and cover cessation ages. */
    static boolean agesConfigured(ServicingRule rule) {
        return rule.childReviewAge > 0 && rule.maxCoverAge > 0;
    }

    private BenefitEvent benefit(String ref) {
        return em.createQuery("select b from BenefitEvent b where b.ref = :ref", BenefitEvent.class)
                .setParameter("ref", ref).getResultStream().findFirst()
                .orElseThrow(() -> new NotFoundException("Benefit " + ref + " not found"));
    }

    private long count(String jpql) {
        return em.createQuery(jpql, Long.class).getSingleResult();
    }

    private static BigDecimal modal(BigDecimal monthly, String frequency) {
        return Money.of(monthly.multiply(BigDecimal.valueOf(FREQUENCY_MONTHS.getOrDefault(frequency, 1))));
    }

    private static String label(String code) {
        String text = code.toLowerCase(Locale.ROOT).replace('_', ' ');
        return text.substring(0, 1).toUpperCase(Locale.ROOT) + text.substring(1);
    }

    private ServicingViews.PolicyView policyView(InsurancePolicy p) {
        LocalDate today = com.nsure.common.BusinessTime.today();
        String status = p.getStatus();
        String cover = PolicyWorkflow.ACTIVE.equals(status) ? "In cover"
                : PolicyWorkflow.GRACE.equals(status) ? "In cover (grace)"
                : Set.of(PolicyWorkflow.ACTIVE_NO_COVER, PolicyWorkflow.REINSTATEMENT_PENDING).contains(status)
                        ? "No cover" : PolicyWorkflow.PENDING_PAYMENT.equals(status) ? "Not started" : "Ended";
        String payment;
        if (PolicyWorkflow.PENDING_PAYMENT.equals(status)) {
            payment = "Awaiting first premium";
        } else if (!IN_FORCE.contains(status)) {
            payment = "Closed";
        } else if ("PAID_UP".equals(p.getPremiumFrequency())) {
            payment = "Paid-up";
        } else if (p.getNextPremiumDue() == null || !p.getNextPremiumDue().isBefore(today)) {
            payment = "Up to date";
        } else if (p.getGracePeriodEnd() != null && !p.getGracePeriodEnd().isBefore(today)) {
            payment = "In grace";
        } else {
            payment = "Overdue";
        }
        BigDecimal[] paid = premiumsPaid(p.getRef());
        // A contract that has ended has no premium due and no grace period (test C-37).
        boolean billed = IN_FORCE.contains(status) || PolicyWorkflow.PENDING_PAYMENT.equals(status);
        return new ServicingViews.PolicyView(p.getRef(), p.getCustomerRef(), p.getCustomerName(), p.getProduct(),
                p.getTier(), p.getAmount(), p.getPremium(), p.getPremiumFrequency(),
                modal(p.getPremium(), p.getPremiumFrequency()), status, cover, payment, p.getCoverStartDate(),
                billed ? p.getNextPremiumDue() : null, billed ? p.getGracePeriodEnd() : null,
                p.getTerminationReason(), p.getTerminatedOn(),
                p.getPayerName(), p.getPayerRelationship(), p.getUwTerms(), paid[0].longValue(), paid[1],
                p.getTermYears(), p.getCoverEndDate());
    }

    private ServicingViews.LifeView lifeView(PolicyLifeCover l) {
        return new ServicingViews.LifeView(l.getId(), l.getFullName(), l.getLifeType(), l.isMainInsured(),
                l.getDateOfBirth(), l.getAgeAtEntry(),
                l.getDateOfBirth() == null ? null : Period.between(l.getDateOfBirth(), com.nsure.common.BusinessTime.today()).getYears(),
                l.getCoverAmount(), l.getMonthlyPremium(), l.getLifeStatus(), l.getEffectiveFrom(), l.getEffectiveTo(),
                l.getWaitingPeriodStart(), l.getCeaseReason(), l.getContinuityOf(), l.getDobEvidence());
    }

    private ServicingViews.EndorsementView endorsementView(Endorsement e, InsurancePolicy policy) {
        return new ServicingViews.EndorsementView(e.ref, e.policyRef, policy.getCustomerName(), policy.getProduct(),
                e.type, e.effectiveDate, e.backdated, e.status, e.reason, e.beforeSummary, e.afterSummary,
                e.oldSumAssured, e.newSumAssured, e.oldPremium, e.newPremium, e.premiumAdjustment, e.commissionEffect,
                e.reinsuranceEffect, e.holdReason, e.requestedBy, e.requestedAt, e.decidedBy, e.decidedAt,
                e.decisionNote, e.appliedAt);
    }

    private ServicingViews.BenefitEventView benefitView(BenefitEvent b) {
        return new ServicingViews.BenefitEventView(b.ref, b.policyRef, b.customerName, b.product, b.benefitType,
                b.dueDate, b.amount, b.basis, b.status, b.createdAt, b.decidedBy, b.decidedAt, b.decisionNote, b.paidBy,
                b.paidAt, b.paymentReference);
    }

    private ServicingViews.LifeReviewView reviewView(LifeReview r) {
        return new ServicingViews.LifeReviewView(r.id, r.policyRef, r.lifeId, r.lifeName, r.reviewType, r.dueDate,
                r.status, r.note, r.closedBy, r.closedAt);
    }

    private ServicingViews.BenefitRuleView ruleView(BenefitRule r) {
        return new ServicingViews.BenefitRuleView(r.id, r.product, r.benefitType, r.intervalMonths, r.premiumMultiple,
                r.percent, r.minMonths, r.termYears, r.description, r.active, r.updatedBy, r.updatedAt, null);
    }

    private ServicingViews.ServicingRuleView servicingRuleView(ServicingRule r) {
        return new ServicingViews.ServicingRuleView(r.id, r.product, r.reinstatementNeedsApproval, r.maxBackdateDays,
                r.childReviewAge, r.maxCoverAge, r.updatedBy, r.updatedAt, r.lifeContinuity, r.removalApproval,
                r.reviewLeadDays, r.noCoverMonths, r.coolingOffDays, r.termOptions);
    }

    private AppUser user(String permission) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo(permission);
        return user;
    }

    private static Integer integer(JsonNode body, String field) {
        String value = optional(body, field);
        return value == null ? null : Integer.valueOf(value);
    }

    private static BigDecimal decimal(JsonNode body, String field) {
        String value = optional(body, field);
        return value == null ? null : new BigDecimal(value).setScale(2, RoundingMode.HALF_UP);
    }

    /** Plain-language names for request fields, so a refusal never shows an API field name (test C-42). */
    private static final Map<String, String> FIELD_LABELS = Map.ofEntries(Map.entry("amount", "the amount"),
            Map.entry("benefitType", "the benefit type"), Map.entry("dateOfBirth", "the date of birth"),
            Map.entry("description", "a description"), Map.entry("frequency", "the premium frequency"),
            Map.entry("fullName", "the person's full name"), Map.entry("newCustomerRef", "the new owner"),
            Map.entry("note", "a note"), Map.entry("outcome", "the outcome"),
            Map.entry("payerName", "the payer's name"),
            Map.entry("payerRelationship", "the payer's relationship to the policyholder"),
            Map.entry("paymentReference", "the payment reference"), Map.entry("product", "the product"),
            Map.entry("reason", "a reason"), Map.entry("relationship", "the relationship"),
            Map.entry("type", "the type of change"));

    private static String required(JsonNode body, String field, int max) {
        String value = optional(body, field);
        if (value == null) {
            throw new IllegalArgumentException("Enter " + FIELD_LABELS.getOrDefault(field, field) + ".");
        }
        return clip(value, max);
    }

    private static String optional(JsonNode body, String field) {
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
