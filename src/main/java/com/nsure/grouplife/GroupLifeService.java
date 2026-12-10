package com.nsure.grouplife;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nsure.audit.evidence.EvidenceChain;
import com.nsure.common.Money;
import com.nsure.common.exception.ConflictException;
import com.nsure.common.exception.NotFoundException;
import com.nsure.group.GroupClaim;
import com.nsure.group.GroupSchemeService;
import com.nsure.group.SchemeLifecycle;
import com.nsure.group.SchemeInvoice;
import com.nsure.group.SchemeMember;
import com.nsure.grouplife.GroupLifeRecords.Benefit;
import com.nsure.grouplife.GroupLifeRecords.CreditLoan;
import com.nsure.grouplife.GroupLifeRecords.Quote;
import com.nsure.grouplife.GroupLifeRecords.SchemeEvent;
import com.nsure.integration.Events;
import com.nsure.integration.Outbox;
import com.nsure.portfolio.GroupScheme;
import com.nsure.portfolio.ReferenceNumbers;
import com.nsure.security.domain.AppUser;
import com.nsure.security.exception.NoAuthorizationException;
import com.nsure.security.service.PlatformSecurityContext;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.Period;
import java.time.format.DateTimeFormatter;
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
 * The Group scheme lifecycle around membership and billing (Nsure Life GL01, GL02, GL05, GL06).
 *
 * <p>A scheme starts as a quotation: versions are kept, an underwriter approves, the sponsor accepts, and only then
 * is the master policy activated, with its wording and free-cover limit confirmed. Each scheme lists the benefits it
 * provides, each with its own definition and the product's maximums. Renewal, suspension and closure are requested
 * with an impact preview and decided by a second person; a scheme is never deleted. Lender schemes take loan
 * bordereaux: each loan gets a certificate once, above-cap loans are referred, and an early settlement refunds once.
 */
@Service
public class GroupLifeService {

    static final Set<String> BENEFIT_TYPES = Set.of("GLA", "LUMP_SUM_DISABILITY", "CRITICAL_ILLNESS", "FAMILY",
            "INCOME_PROTECTION", "CREDIT");
    /** The product's maximums a scheme cannot override (specification section 08). */
    static final Map<String, BigDecimal> PRODUCT_MAXIMUM = Map.of(
            "FAMILY", new BigDecimal("40000"),
            "CREDIT", new BigDecimal("750000"),
            "CRITICAL_ILLNESS", new BigDecimal("350000"));
    private static final BigDecimal THOUSAND = BigDecimal.valueOf(1000);
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final DateTimeFormatter DISPLAY = DateTimeFormatter.ofPattern("dd MMM yyyy", Locale.ENGLISH);

    private final EntityManager em;
    private final PlatformSecurityContext security;
    private final Outbox outbox;
    private final ReferenceNumbers numbers;
    private final EvidenceChain audit;
    private final GroupSchemeService schemes;
    private final ObjectMapper mapper;
    private final SchemeLifecycle lifecycle;

    public GroupLifeService(EntityManager em, PlatformSecurityContext security, Outbox outbox, ReferenceNumbers numbers,
            EvidenceChain audit, GroupSchemeService schemes, ObjectMapper mapper, SchemeLifecycle lifecycle) {
        this.lifecycle = lifecycle;
        this.em = em;
        this.security = security;
        this.outbox = outbox;
        this.numbers = numbers;
        this.audit = audit;
        this.schemes = schemes;
        this.mapper = mapper;
    }

    /**
     * NS-28: an approved rate-change renewal takes effect on the scheme anniversary (the due-work run applies it then),
     * never on approval; the current policy year keeps its rates until then. Off only for legacy tests.
     */
    @org.springframework.beans.factory.annotation.Value("${nsure.group.renewal.on-anniversary:true}")
    boolean renewOnAnniversary = true;
    /** NS-28: a rate change of at least this size (up or down, percent) also needs an actuary's sign-off. */
    @org.springframework.beans.factory.annotation.Value("${nsure.group.renewal.actuarial-threshold-percent:25}")
    BigDecimal actuarialThreshold = BigDecimal.valueOf(25);
    /** NS-28: the largest rate change a renewal request may carry, either way (a cut cannot reach 100%). */
    @org.springframework.beans.factory.annotation.Value("${nsure.group.renewal.max-rate-change-percent:90}")
    BigDecimal maxRateChange = BigDecimal.valueOf(90);

    static final String AWAITING_ACTUARIAL = "AWAITING_ACTUARIAL";
    static final String SCHEDULED = "SCHEDULED";
    static final String APPLIED = "APPLIED";

    /** Renewal application (WP g, NS-GL05-005): category versions and scheme-year records. */
    private com.nsure.group.SchemeRenewalService renewals;

    @org.springframework.beans.factory.annotation.Autowired
    void renewalService(com.nsure.group.SchemeRenewalService renewals) {
        this.renewals = renewals;
    }

    // ── quotations (NS-GL01-001..004) ─────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<Map<String, Object>> quotes() {
        user("READ_SCHEME");
        return em.createQuery("select q from SchemeQuote q order by q.ref desc, q.versionNo desc", Quote.class)
                .getResultList().stream().map(this::quoteView).toList();
    }

    /**
     * {sponsorName, sector, lives, salaryRoll, benefits [..], ratingBasis, salaryMultiple, ratePerMille,
     * freeCoverLimit?, notes?}: a new quotation, version 1.
     */
    @Transactional
    public Map<String, Object> quote(JsonNode body) {
        AppUser user = user("MANAGE_SCHEME");
        Quote q = fill(new Quote(), body);
        q.ref = numbers.next("GQ-", 4, () -> 0);
        q.versionNo = 1;
        q.status = "DRAFT";
        q.createdBy = user.getUsername();
        q.createdAt = LocalDateTime.now();
        em.persist(q);
        // NS-GL01-001/002: census version, rate source, pricing and terms of this version (SchemeSetup).
        setup.price(q, body, null, user);
        return quoteView(q);
    }

    /** A negotiated revision: a new version beside the earlier ones, which stay as they were offered. */
    @Transactional
    public Map<String, Object> revise(String ref, JsonNode body) {
        AppUser user = user("MANAGE_SCHEME");
        Quote latest = latest(ref);
        if (Set.of("ACTIVATED").contains(latest.status)) {
            throw new ConflictException(ref + " has been activated as " + latest.schemeRef + ".");
        }
        if (Set.of("DRAFT", "SUBMITTED", "APPROVED").contains(latest.status)) {
            latest.status = "SUPERSEDED";
        }
        ObjectNode merged = mapper.createObjectNode();
        merged.put("sponsorName", latest.sponsorName).put("sector", latest.sector).put("lives", latest.lives)
                .put("salaryRoll", latest.salaryRoll).put("ratingBasis", latest.ratingBasis)
                .put("salaryMultiple", latest.salaryMultiple).put("ratePerMille", latest.ratePerMille)
                .put("benefits", latest.benefits);
        if (latest.freeCoverLimit != null) {
            merged.put("freeCoverLimit", latest.freeCoverLimit);
        }
        body.fields().forEachRemaining(f -> merged.set(f.getKey(), f.getValue()));
        Quote q = fill(new Quote(), merged);
        q.ref = ref;
        q.versionNo = latest.versionNo + 1;
        q.status = "DRAFT";
        q.createdBy = user.getUsername();
        q.createdAt = LocalDateTime.now();
        em.persist(q);
        setup.price(q, body, latest, user);
        return quoteView(q);
    }

    /** {action SUBMIT|APPROVE|DECLINE|ACCEPT, note?}: moves the latest version through approval and acceptance. */
    @Transactional
    public Map<String, Object> progress(String ref, JsonNode body) {
        AppUser user = security.authenticatedUser();
        Quote q = latest(ref);
        String action = required(body, "action").toUpperCase(Locale.ROOT);
        switch (action) {
            case "SUBMIT" -> {
                user.validateHasPermissionTo("MANAGE_SCHEME");
                expect(q, "DRAFT");
                setup.requireRated(q);
                q.status = "SUBMITTED";
            }
            case "APPROVE", "DECLINE" -> {
                user.validateHasPermissionTo("UNDERWRITE_MEMBER");
                expect(q, "SUBMITTED");
                if (user.getUsername().equalsIgnoreCase(q.createdBy)) {
                    throw new NoAuthorizationException("You prepared " + ref + ", so another underwriter must decide it.");
                }
                q.status = "APPROVE".equals(action) ? "APPROVED" : "DECLINED";
                q.decidedBy = user.getUsername();
                q.decidedAt = LocalDateTime.now();
                q.decisionNote = optional(body, "note");
                if ("APPROVED".equals(q.status)) {
                    outbox.publish(Events.SCHEME_QUOTED, ref, Map.of("quoteRef", ref, "version", q.versionNo,
                            "sponsor", q.sponsorName, "annualPremium", q.annualPremium), user.getUsername());
                }
            }
            case "ACCEPT" -> {
                user.validateHasPermissionTo("MANAGE_SCHEME");
                expect(q, "APPROVED");
                if (q.validUntil.isBefore(com.nsure.common.BusinessTime.today())) {
                    throw new IllegalArgumentException(ref + " v" + q.versionNo + " expired on " + q.validUntil
                            + ". Revise it to quote again.");
                }
                q.status = "ACCEPTED";
            }
            default -> throw new IllegalArgumentException("action must be SUBMIT, APPROVE, DECLINE or ACCEPT.");
        }
        audit.record(user.getUsername(), "Scheme quote " + q.status.toLowerCase(Locale.ROOT), "SchemeQuote", ref,
                "v" + q.versionNo);
        return quoteView(q);
    }

    /** Contract set-up and activation (NS-GL01-003/004, AT-GL01-01): see {@link SchemeSetup}. */
    @org.springframework.beans.factory.annotation.Autowired
    private SchemeSetup setup;

    /**
     * {inceptionDate, wordingRef, wordingVersion?, conditions [..], categories [..]?, sponsorRef?, payerName?,
     * brokerRef?, billingMethod?, billingDueDay?, aawRule?, partialCoverAllowed?}: activates the master policy from the
     * accepted quote. Refused without an approved group wording, the inception conditions or free-cover rules.
     */
    @Transactional
    public Map<String, Object> activate(String ref, JsonNode body) {
        AppUser user = user("MANAGE_SCHEME");
        Quote q = latest(ref);
        setup.activateQuote(q, body, user);
        return quoteView(q);
    }

    private Quote fill(Quote q, JsonNode body) {
        q.sponsorName = required(body, "sponsorName");
        q.sector = required(body, "sector");
        List<String> benefits = new ArrayList<>();
        JsonNode list = body.get("benefits");
        if (list != null && list.isArray()) {
            list.forEach(b -> benefits.add(b.asText().trim().toUpperCase(Locale.ROOT)));
        } else if (list != null) {
            for (String b : list.asText().split(",")) {
                benefits.add(b.trim().toUpperCase(Locale.ROOT));
            }
        }
        if (benefits.isEmpty() || !BENEFIT_TYPES.containsAll(benefits)) {
            throw new IllegalArgumentException("Choose the scheme's benefits from " + BENEFIT_TYPES.stream().sorted()
                    .toList() + ".");
        }
        q.benefits = String.join(",", benefits);
        // NS-GL01-002: the rating basis is stated, never assumed; the premium is set from the census and the
        // approved rate tables or a negotiated rate once the version exists (SchemeSetup.price).
        setup.basis(q, body);
        q.notes = optional(body, "notes");
        return q;
    }

    // ── scheme benefits (NS-GL02-002..005) ────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<Map<String, Object>> benefits(String schemeRef) {
        user("READ_SCHEME");
        return em.createQuery("select b from SchemeBenefit b where b.schemeRef = :ref order by b.benefitType",
                Benefit.class).setParameter("ref", schemeRef).getResultList().stream().map(this::benefitView).toList();
    }

    /** {benefitType, basis, multiple?, fixedAmount?, waitingMonths?, terms?}: defines or amends one benefit. */
    @Transactional
    public Map<String, Object> saveBenefit(String schemeRef, JsonNode body) {
        AppUser user = user("MANAGE_SCHEME");
        if ("CLOSED".equals(scheme(schemeRef).getStatus())) {
            throw new IllegalArgumentException("Scheme " + schemeRef + " is closed; its benefits can no longer change.");
        }
        String type = required(body, "benefitType").toUpperCase(Locale.ROOT);
        if (!BENEFIT_TYPES.contains(type)) {
            throw new IllegalArgumentException("benefitType must be one of " + BENEFIT_TYPES.stream().sorted().toList());
        }
        String basis = required(body, "basis").toUpperCase(Locale.ROOT);
        if (!Set.of("SALARY_MULTIPLE", "FIXED", "MONTHLY_INCOME_PERCENT", "LOAN_BALANCE").contains(basis)) {
            throw new IllegalArgumentException("basis must be SALARY_MULTIPLE, FIXED, MONTHLY_INCOME_PERCENT or"
                    + " LOAN_BALANCE.");
        }
        BigDecimal fixed = optional(body, "fixedAmount") == null ? null
                : Money.of(new BigDecimal(optional(body, "fixedAmount")));
        // AT-GL02-01: a scheme may not go above the product's maximums for the benefit (grp_product_rule).
        setup.checkBenefit(type, basis, optional(body, "multiple") == null ? null : new BigDecimal(optional(body,
                "multiple")), fixed, optional(body, "waitingMonths") == null ? null : Integer.valueOf(optional(body,
                "waitingMonths")));
        Benefit b = em.createQuery("select b from SchemeBenefit b where b.schemeRef = :ref and b.benefitType = :t",
                Benefit.class).setParameter("ref", schemeRef).setParameter("t", type).getResultStream().findFirst()
                .orElseGet(Benefit::new);
        b.schemeRef = schemeRef;
        b.benefitType = type;
        b.basis = basis;
        b.multiple = optional(body, "multiple") == null ? null
                : new BigDecimal(optional(body, "multiple")).setScale(2, RoundingMode.HALF_UP);
        b.fixedAmount = fixed;
        b.waitingMonths = optional(body, "waitingMonths") == null ? null : Integer.valueOf(optional(body, "waitingMonths"));
        b.terms = optional(body, "terms") == null ? defaultTerms(type) : optional(body, "terms");
        b.updatedBy = user.getUsername();
        b.updatedAt = LocalDateTime.now();
        // GL02: a changed benefit waits for a second person to approve the plan; only that publishes SchemePlanApproved.
        b.approvalStatus = "PENDING";
        b.approvedBy = null;
        b.approvedAt = null;
        em.persist(b);
        return benefitView(b);
    }

    /** {note}: approves every benefit change waiting on the scheme; not by the person who made any of them. */
    @Transactional
    public List<Map<String, Object>> approvePlan(String schemeRef, JsonNode body) {
        AppUser user = user("UNDERWRITE_MEMBER");
        scheme(schemeRef);
        String note = required(body, "note");
        List<Benefit> pending = em.createQuery("select b from SchemeBenefit b where b.schemeRef = :ref"
                + " and b.approvalStatus = 'PENDING' order by b.benefitType", Benefit.class)
                .setParameter("ref", schemeRef).getResultList();
        if (pending.isEmpty()) {
            throw new ConflictException(schemeRef + " has no benefit change waiting for approval.");
        }
        if (pending.stream().anyMatch(b -> user.getUsername().equalsIgnoreCase(b.updatedBy))) {
            throw new NoAuthorizationException("You changed this plan, so someone else must approve it.");
        }
        for (Benefit b : pending) {
            b.approvalStatus = "APPROVED";
            b.approvedBy = user.getUsername();
            b.approvedAt = LocalDateTime.now();
        }
        outbox.publish(Events.SCHEME_PLAN_APPROVED, schemeRef, Map.of("schemeRef", schemeRef, "benefits",
                pending.stream().map(b -> b.benefitType).toList(), "approvedBy", user.getUsername(), "source", note),
                user.getUsername());
        audit.record(user.getUsername(), "Scheme plan approved", "Scheme", schemeRef, note);
        return benefits(schemeRef);
    }

    static String defaultTerms(String type) {
        return switch (type) {
            case "GLA" -> "Death benefit as a multiple of annual salary. Actively-at-work and free-cover rules apply.";
            case "LUMP_SUM_DISABILITY" -> "Own-occupation disability after a 6-month assessment period; 50% partial"
                    + " benefit for limited duties.";
            case "CRITICAL_ILLNESS" -> "Core condition set; 30-day survival period; unrelated claims capped at 100%"
                    + " per condition.";
            case "FAMILY" -> "Member 40,000; spouse and child 20,000 plus 2,000 funeral support; up to two spouses;"
                    + " stillbirth from 26 weeks.";
            case "INCOME_PROTECTION" -> "75% of monthly income after a 3-month deferred period, to retirement (GIP) or"
                    + " for up to 24 months (TIP); reviewed every 12 months.";
            default -> "Death and disability up to 750,000; critical illness up to 350,000; temporary disability up"
                    + " to 15,000 a month. Early settlement refunds the unearned premium.";
        };
    }

    // ── renewal, suspension, closure, transfer (NS-GL01-006, NS-GL05-005/006) ─────────────────────

    static final Set<String> EVENT_TYPES = Set.of("RENEWAL", "SUSPENSION", "CLOSURE", "TRANSFER", "REACTIVATION");

    /**
     * What the event would touch before anyone approves it (AT-GL01-03): the members affected (listed), unpaid
     * invoices and the premium already invoiced past the effective date, pending claims and income benefits in
     * payment, borrower certificates, and for a transfer anything that stops the members moving.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> impact(String schemeRef, String eventType, String effectiveDate, String targetSchemeRef) {
        return impact(schemeRef, eventType, effectiveDate, targetSchemeRef, null);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> impact(String schemeRef, String eventType, String effectiveDate, String targetSchemeRef,
            String rateChangePercent) {
        user("READ_SCHEME");
        GroupScheme s = scheme(schemeRef);
        String type = eventType.toUpperCase(Locale.ROOT);
        if (!EVENT_TYPES.contains(type)) {
            throw new IllegalArgumentException("eventType must be RENEWAL, SUSPENSION, CLOSURE, TRANSFER or REACTIVATION.");
        }
        return impactOf(s, type, effective(s, type, effectiveDate), targetSchemeRef == null || targetSchemeRef.isBlank()
                ? null : scheme(targetSchemeRef.trim()), rateChangePercent == null || rateChangePercent.isBlank() ? null
                : new BigDecimal(rateChangePercent.trim()));
    }

    private Map<String, Object> impactOf(GroupScheme s, String type, LocalDate effective, GroupScheme target,
            BigDecimal rateChangePercent) {
        List<SchemeMember> members = em.createQuery("select m from SchemeMember m where m.scheme = :s",
                SchemeMember.class).setParameter("s", s).getResultList();
        List<SchemeInvoice> unpaid = em.createQuery("select i from SchemeInvoice i where i.scheme = :s"
                + " and i.status <> 'PAID'", SchemeInvoice.class).setParameter("s", s).getResultList();
        LocalDate today = com.nsure.common.BusinessTime.today();
        long active = members.stream().filter(m -> Set.of(SchemeMember.ACTIVE, SchemeMember.PARTIALLY_ACCEPTED)
                .contains(m.getStatus())).count();
        long pending = members.stream().filter(m -> SchemeMember.UNDERWRITING_PENDING.equals(m.getStatus())).count();
        long overAge = members.stream().filter(m -> m.getDateOfBirth() != null && !SchemeMember.CEASED.equals(
                m.getStatus()) && Period.between(m.getDateOfBirth(), today).getYears() >= 65).count();
        BigDecimal outstanding = unpaid.stream().map(SchemeInvoice::getOutstanding).reduce(BigDecimal.ZERO,
                BigDecimal::add);
        long loans = em.createQuery("select count(l) from GroupCreditLoan l where l.schemeRef = :ref"
                + " and l.status = 'ACTIVE'", Long.class).setParameter("ref", s.getRef()).getSingleResult();
        List<Map<String, Object>> affected = lifecycle.affectedMembers(s, type);
        List<Map<String, Object>> pendingClaims = lifecycle.claims(s, GroupClaim.PENDING);
        List<Map<String, Object>> inPayment = lifecycle.claims(s, Set.of(GroupClaim.IN_PAYMENT));
        boolean endsCover = Set.of("SUSPENSION", "CLOSURE", "TRANSFER").contains(type);
        BigDecimal invoicedAfter = endsCover ? lifecycle.premiumInvoicedFrom(s, effective) : BigDecimal.ZERO.setScale(2);
        Map<String, Object> impact = new LinkedHashMap<>();
        impact.put("schemeRef", s.getRef());
        impact.put("schemeName", s.getName());
        impact.put("eventType", type);
        impact.put("effectiveDate", effective);
        impact.put("activeMembers", active);
        impact.put("pendingUnderwriting", pending);
        impact.put("membersAtOrOverCoverAge", overAge);
        impact.put("affectedMembers", affected.size());
        impact.put("members", affected);
        impact.put("unpaidInvoices", unpaid.size());
        impact.put("outstandingAmount", outstanding);
        impact.put("invoices", lifecycle.unpaidInvoices(s));
        impact.put("premiumInvoicedAfterEffective", invoicedAfter);
        impact.put("pendingClaims", pendingClaims.size());
        impact.put("claims", pendingClaims);
        impact.put("claimsInPayment", inPayment.size());
        impact.put("incomeClaims", inPayment);
        impact.put("activeCreditLoans", loans);
        impact.put("policyYear", s.getPolicyYear());
        impact.put("renewalDate", s.getRenewalDate());
        List<String> blockers = new ArrayList<>();
        if ("TRANSFER".equals(type)) {
            impact.put("targetSchemeRef", target == null ? null : target.getRef());
            blockers.addAll(lifecycle.transferBlockers(s, target));
            if (loans > 0) {
                blockers.add(loans + " borrower certificate(s) are in force; group credit loans do not transfer."
                        + " Settle or close them first.");
            }
        }
        impact.put("blockers", blockers);
        List<String> notes = new ArrayList<>();
        if ("RENEWAL".equals(type)) {
            impact.put("nextRenewalDate", s.getRenewalDate().plusYears(1));
            impact.put("rateChangePercent", rateChangePercent == null ? BigDecimal.ZERO : rateChangePercent);
            impact.put("comparison", lifecycle.renewalComparison(s, rateChangePercent));
            boolean actuarial = materialRateChange(rateChangePercent);
            impact.put("actuarialSignOffRequired", actuarial);
            impact.put("actuarialThresholdPercent", actuarialThreshold);
            if (renewOnAnniversary) {
                notes.add("The renewal takes effect on the anniversary, " + s.getRenewalDate() + "; the current year"
                        + " keeps its rates until then.");
            }
            if (actuarial) {
                notes.add("A rate change of " + rateChangePercent.stripTrailingZeros().toPlainString() + "% is at or"
                        + " beyond " + actuarialThreshold.stripTrailingZeros().toPlainString() + "%: an actuary must sign"
                        + " it off after approval.");
            }
            notes.add("Policy year " + s.getPolicyYear() + " ends " + s.getRenewalDate() + "; year "
                    + (s.getPolicyYear() + 1) + " follows with no gap or overlap.");
            notes.add("Approved income-protection claims in payment continue across the renewal.");
            if (overAge > 0) {
                notes.add(overAge + " member(s) are at or past the cover age and need review before renewal.");
            }
            if (pending > 0) {
                notes.add(pending + " member(s) have underwriting outstanding; their evidence stays valid.");
            }
        } else if ("REACTIVATION".equals(type)) {
            notes.add(affected.size() + " suspended member(s) return to cover from " + effective
                    + " in the status they had before; the suspended days stay uncovered and unbilled.");
        } else {
            String verb = "SUSPENSION".equals(type) ? "have cover suspended" : "TRANSFER".equals(type)
                    ? "move to " + (target == null ? "the target scheme" : target.getRef()) : "lose cover";
            notes.add(affected.size() + " member(s) " + verb + " from " + effective + "; their cover history is kept.");
            if ("CLOSURE".equals(type) && pending > 0) {
                notes.add(pending + " member(s) have cover pending underwriting; the pending amounts lapse.");
            }
            if (invoicedAfter.signum() > 0) {
                notes.add(Money.text(invoicedAfter) + " of premium is already invoiced for cover from " + effective
                        + " and is due back to the sponsor.");
            }
            if (loans > 0 && !"TRANSFER".equals(type)) {
                notes.add(loans + " borrower certificate(s) are in force under this scheme and stay in force until their"
                        + " loans end or settle; no new loans are accepted.");
            }
        }
        if (!unpaid.isEmpty()) {
            notes.add(unpaid.size() + " invoice(s) totalling " + Money.text(outstanding) + " stay receivable.");
        }
        if (!pendingClaims.isEmpty()) {
            notes.add(pendingClaims.size() + " claim(s) are pending a decision or payment ("
                    + String.join(", ", pendingClaims.stream().map(c -> (String) c.get("ref")).toList())
                    + "); they are decided on the cover in force on their event date.");
        }
        if (!inPayment.isEmpty() && !"RENEWAL".equals(type)) {
            notes.add(inPayment.size() + " income benefit(s) in payment continue under their own review and cessation"
                    + " terms.");
        }
        if ("RENEWAL".equals(type) && renewals != null) {
            // NS-GL05-006: a rate-change renewal goes through the same renewal checks as a renewal quotation.
            Map<String, Object> checks = renewals.previewChecks(s);
            impact.put("renewalChecks", checks);
            @SuppressWarnings("unchecked")
            List<String> checkNotes = (List<String>) checks.getOrDefault("notes", List.of());
            checkNotes.stream().filter(n -> !notes.contains(n)).forEach(n -> notes.add("Renewal check: " + n));
        }
        notes.addAll(blockers);
        impact.put("notes", notes);
        return impact;
    }

    private static LocalDate effective(GroupScheme s, String type, String text) {
        if ("RENEWAL".equals(type)) {
            return s.getRenewalDate();
        }
        return text == null || text.isBlank() ? com.nsure.common.BusinessTime.today() : LocalDate.parse(text.trim());
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> events(String schemeRef) {
        user("READ_SCHEME");
        return em.createQuery("select e from SchemeEvent e order by e.id desc", SchemeEvent.class).getResultList()
                .stream().filter(e -> schemeRef == null || schemeRef.equals(e.schemeRef)).map(this::eventView).toList();
    }

    /**
     * {eventType RENEWAL|SUSPENSION|CLOSURE|TRANSFER|REACTIVATION, effectiveDate?, rateChangePercent?, targetSchemeRef?,
     * reason}: raised with its impact for a second person to decide.
     */
    @Transactional
    public Map<String, Object> requestEvent(String schemeRef, JsonNode body) {
        AppUser user = user("MANAGE_SCHEME");
        GroupScheme s = scheme(schemeRef);
        String type = required(body, "eventType").toUpperCase(Locale.ROOT);
        if (!EVENT_TYPES.contains(type)) {
            throw new IllegalArgumentException("eventType must be RENEWAL, SUSPENSION, CLOSURE, TRANSFER or REACTIVATION.");
        }
        if ("CLOSED".equals(s.getStatus())) {
            throw new ConflictException(schemeRef + " is closed.");
        }
        if ("REACTIVATION".equals(type) != "SUSPENDED".equals(s.getStatus())) {
            throw new IllegalArgumentException("REACTIVATION".equals(type) ? schemeRef + " is not suspended."
                    : schemeRef + " is suspended; reactivate it first.");
        }
        if (em.createQuery("select count(e) from SchemeEvent e where e.schemeRef = :ref and e.status in :open",
                Long.class).setParameter("ref", schemeRef)
                .setParameter("open", Set.of("PENDING", AWAITING_ACTUARIAL)).getSingleResult() > 0) {
            throw new ConflictException(schemeRef + " already has a request awaiting a decision.");
        }
        if ("RENEWAL".equals(type)) {
            // NS-28: one renewal per anniversary; the scheduled one applies on its date.
            if (em.createQuery("select count(e) from SchemeEvent e where e.schemeRef = :ref and e.eventType = 'RENEWAL'"
                    + " and e.status = :s", Long.class).setParameter("ref", schemeRef).setParameter("s", SCHEDULED)
                    .getSingleResult() > 0) {
                throw new ConflictException(schemeRef + " already has a renewal scheduled for " + s.getRenewalDate()
                        + ".");
            }
            String asked = optional(body, "effectiveDate");
            if (asked != null) {
                LocalDate date;
                try {
                    date = LocalDate.parse(asked.trim());
                } catch (java.time.format.DateTimeParseException ex) {
                    throw new IllegalArgumentException("The effective date must be a valid date (yyyy-mm-dd).");
                }
                if (!date.equals(s.getRenewalDate())) {
                    throw new IllegalArgumentException("A renewal takes effect on the scheme anniversary, "
                            + s.getRenewalDate() + ", not " + date + ".");
                }
            }
            String rate = optional(body, "rateChangePercent");
            if (rate != null) {
                BigDecimal change;
                try {
                    change = new BigDecimal(rate.trim());
                } catch (NumberFormatException ex) {
                    throw new IllegalArgumentException("The rate change must be a percentage, such as 5 or -10.");
                }
                if (change.abs().compareTo(maxRateChange) > 0) {
                    throw new IllegalArgumentException("A renewal rate change must be within ±"
                            + maxRateChange.stripTrailingZeros().toPlainString() + "%.");
                }
            }
        }
        LocalDate effective = effective(s, type, optional(body, "effectiveDate"));
        if (!"RENEWAL".equals(type) && effective.isBefore(s.getInceptionDate())) {
            throw new IllegalArgumentException("The effective date cannot be before the scheme's inception on "
                    + s.getInceptionDate() + ".");
        }
        GroupScheme target = null;
        if ("TRANSFER".equals(type)) {
            target = scheme(required(body, "targetSchemeRef"));
        }
        BigDecimal ratePercent = optional(body, "rateChangePercent") == null ? null
                : new BigDecimal(optional(body, "rateChangePercent"));
        Map<String, Object> impact = impactOf(s, type, effective, target, ratePercent);
        @SuppressWarnings("unchecked")
        List<String> blockers = (List<String>) impact.get("blockers");
        if (!blockers.isEmpty()) {
            throw new IllegalArgumentException(String.join(" ", blockers));
        }
        SchemeEvent e = new SchemeEvent();
        e.ref = numbers.next("GEV-", 5, () -> 0);
        e.schemeRef = schemeRef;
        e.eventType = type;
        e.status = "PENDING";
        e.effectiveDate = effective;
        e.targetSchemeRef = target == null ? null : target.getRef();
        e.rateChangePercent = optional(body, "rateChangePercent") == null ? null
                : new BigDecimal(optional(body, "rateChangePercent")).setScale(2, RoundingMode.HALF_UP);
        @SuppressWarnings("unchecked")
        String summary = String.join("\n", (List<String>) impact.get("notes"));
        e.impact = summary.length() <= 2000 ? summary : summary.substring(0, 1997) + "...";
        try {
            e.impactDetail = mapper.writeValueAsString(impact);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalStateException(ex);
        }
        e.reason = required(body, "reason");
        e.requestedBy = user.getUsername();
        e.requestedAt = LocalDateTime.now();
        em.persist(e);
        return eventView(e);
    }

    /** {approve, note}: decided by someone other than the requester; approval applies the event to member cover. */
    @Transactional
    public Map<String, Object> decideEvent(String ref, JsonNode body) {
        AppUser user = user("UNDERWRITE_MEMBER");
        SchemeEvent e = em.createQuery("select e from SchemeEvent e where e.ref = :ref", SchemeEvent.class)
                .setParameter("ref", ref).getResultStream().findFirst()
                .orElseThrow(() -> new NotFoundException("Request " + ref + " not found"));
        if (!"PENDING".equals(e.status)) {
            throw new ConflictException(ref + " is already " + e.status.toLowerCase(Locale.ROOT) + ".");
        }
        if (user.getUsername().equalsIgnoreCase(e.requestedBy)) {
            throw new NoAuthorizationException("You requested " + ref + ", so someone else must decide it.");
        }
        e.decidedBy = user.getUsername();
        e.decidedAt = LocalDateTime.now();
        e.decisionNote = required(body, "note");
        if (!body.path("approve").asBoolean(false)) {
            e.status = "REJECTED";
            return eventView(e);
        }
        e.status = "APPROVED";
        GroupScheme s = scheme(e.schemeRef);
        em.lock(s, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        String actor = user.getUsername();
        if ("RENEWAL".equals(e.eventType) && renewOnAnniversary) {
            // NS-28: approval schedules the renewal for the anniversary; a material rate change first goes to an
            // actuary. The current year's rates and premium are untouched until the renewal date.
            e.status = materialRateChange(e.rateChangePercent) ? AWAITING_ACTUARIAL : SCHEDULED;
            audit.record(actor, "Scheme renewal approved", "Scheme", s.getRef(), ref + (SCHEDULED.equals(e.status)
                    ? " scheduled for " + e.effectiveDate : " awaits actuarial sign-off") + ": " + e.decisionNote);
            return eventView(e);
        }
        switch (e.eventType) {
            case "RENEWAL" -> {
                // NS-GL05-005: the rate change applies to every category from the renewal date (dated versions).
                renewals.renewByRateChange(s, e.rateChangePercent, ref, actor);
                LocalDate next = s.getRenewalDate();
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("schemeRef", s.getRef());
                data.put("policyYear", s.getPolicyYear());
                data.put("renewalDate", next.toString());
                data.put("rateChangePercent", e.rateChangePercent == null ? BigDecimal.ZERO : e.rateChangePercent);
                if (s.getBrokerRef() != null) {
                    data.put("intermediaryRef", s.getBrokerRef()); // NS-SH09B-001: the scheme broker gets the notice
                }
                outbox.publish(Events.SCHEME_RENEWED, s.getRef(), data, actor);
            }
            case "SUSPENSION" -> {
                s.setStatus("SUSPENDED");
                lifecycle.suspend(s, e.effectiveDate, actor, ref);
            }
            case "REACTIVATION" -> {
                s.setStatus("ACTIVE");
                lifecycle.reactivate(s, e.effectiveDate, actor, ref);
            }
            case "TRANSFER" -> {
                GroupScheme target = scheme(e.targetSchemeRef);
                em.lock(target, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
                int moved = lifecycle.transfer(s, target, e.effectiveDate, actor, ref);
                s.setStatus("CLOSED");
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("schemeRef", s.getRef());
                data.put("closedOn", e.effectiveDate.toString());
                data.put("reason", e.reason);
                data.put("transferredTo", target.getRef());
                data.put("membersTransferred", moved);
                outbox.publish(Events.SCHEME_CLOSED, s.getRef(), data, actor);
            }
            default -> {
                int ceased = lifecycle.close(s, e.effectiveDate, actor, ref);
                s.setStatus("CLOSED");
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("schemeRef", s.getRef());
                data.put("closedOn", e.effectiveDate.toString());
                data.put("reason", e.reason);
                data.put("membersCeased", ceased);
                outbox.publish(Events.SCHEME_CLOSED, s.getRef(), data, actor);
            }
        }
        audit.record(actor, "Scheme " + e.eventType.toLowerCase(Locale.ROOT) + " approved", "Scheme",
                s.getRef(), ref + ": " + e.decisionNote);
        return eventView(e);
    }

    /** NS-28: a rate change at or beyond the actuarial threshold, up or down. */
    boolean materialRateChange(BigDecimal ratePercent) {
        return ratePercent != null && actuarialThreshold != null && actuarialThreshold.signum() > 0
                && ratePercent.abs().compareTo(actuarialThreshold) >= 0;
    }

    /**
     * NS-28 {approve, note}: an actuary (the rate publishing authority) signs off a material renewal rate change. The
     * actuary is neither the requester nor the approver. Approval schedules the renewal for the anniversary.
     */
    @Transactional
    public Map<String, Object> actuarialDecision(String ref, JsonNode body) {
        AppUser user = user("PUBLISH_RATE_TABLE");
        SchemeEvent e = em.createQuery("select e from SchemeEvent e where e.ref = :ref", SchemeEvent.class)
                .setParameter("ref", ref).setLockMode(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
                .getResultStream().findFirst()
                .orElseThrow(() -> new NotFoundException("Request " + ref + " not found"));
        if (!AWAITING_ACTUARIAL.equals(e.status)) {
            throw new ConflictException(ref + " is " + e.status.toLowerCase(Locale.ROOT).replace('_', ' ')
                    + "; only a renewal awaiting actuarial sign-off can be signed off.");
        }
        if (user.getUsername().equalsIgnoreCase(e.requestedBy) || user.getUsername().equalsIgnoreCase(e.decidedBy)) {
            throw new NoAuthorizationException("You requested or approved " + ref
                    + ", so another actuary must sign off the rate change.");
        }
        String note = required(body, "note");
        if (note.length() < 5) {
            throw new IllegalArgumentException("Give the actuarial basis for the decision.");
        }
        e.actuarialBy = user.getUsername();
        e.actuarialAt = LocalDateTime.now();
        e.actuarialNote = note.length() <= 500 ? note : note.substring(0, 500);
        e.status = body.path("approve").asBoolean(false) ? SCHEDULED : "REJECTED";
        audit.record(user.getUsername(), "Renewal rate change " + (SCHEDULED.equals(e.status) ? "signed off"
                : "rejected") + " by actuary", "Scheme", e.schemeRef, ref + " (" + e.rateChangePercent + "%): " + note);
        return eventView(e);
    }

    /** NS-28: scheduled renewals whose anniversary has come. */
    @Transactional(readOnly = true)
    public List<String> dueScheduledRenewals(LocalDate today) {
        return em.createQuery("select e.ref from SchemeEvent e where e.eventType = 'RENEWAL' and e.status = :s"
                        + " and e.effectiveDate <= :today order by e.effectiveDate, e.id", String.class)
                .setParameter("s", SCHEDULED).setParameter("today", today).getResultList();
    }

    /**
     * NS-28: applies a scheduled renewal on the anniversary, in the caller's transaction under the scheme lock: the
     * new rates start with the new policy year and earlier months keep their dated rates. Only an approved (and where
     * material, actuarially signed-off) renewal for this anniversary is applied; anything else is refused.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public String applyScheduledRenewal(String ref, String actor) {
        SchemeEvent e = em.createQuery("select e from SchemeEvent e where e.ref = :ref", SchemeEvent.class)
                .setParameter("ref", ref).getResultStream().findFirst()
                .orElseThrow(() -> new NotFoundException("Request " + ref + " not found"));
        GroupScheme s = scheme(e.schemeRef);
        em.lock(s, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        em.refresh(e, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        if (!SCHEDULED.equals(e.status)) {
            return ref + " is " + e.status.toLowerCase(Locale.ROOT) + "; nothing to do";
        }
        if (e.effectiveDate.isAfter(com.nsure.common.BusinessTime.today())) {
            return ref + " is not due until " + e.effectiveDate;
        }
        if (materialRateChange(e.rateChangePercent) && e.actuarialBy == null) {
            throw new ConflictException(ref + " changes rates by " + e.rateChangePercent
                    + "% without an actuary's sign-off; it was not applied.");
        }
        if (!e.effectiveDate.equals(s.getRenewalDate())) {
            throw new ConflictException(ref + " was approved for the anniversary of " + e.effectiveDate + " but "
                    + s.getRef() + " now renews on " + s.getRenewalDate() + "; it was not applied.");
        }
        if (!"ACTIVE".equals(s.getStatus())) {
            throw new ConflictException(s.getRef() + " is " + s.getStatus().toLowerCase(Locale.ROOT) + "; renewal "
                    + ref + " was not applied.");
        }
        renewals.renewByRateChange(s, e.rateChangePercent, ref, actor);
        e.status = APPLIED;
        e.appliedAt = LocalDateTime.now();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("schemeRef", s.getRef());
        data.put("policyYear", s.getPolicyYear());
        data.put("renewalDate", s.getRenewalDate().toString());
        data.put("rateChangePercent", e.rateChangePercent == null ? BigDecimal.ZERO : e.rateChangePercent);
        if (s.getBrokerRef() != null) {
            data.put("intermediaryRef", s.getBrokerRef());
        }
        outbox.publish(Events.SCHEME_RENEWED, s.getRef(), data, actor);
        audit.record(actor, "Scheme renewal applied", "Scheme", s.getRef(), ref + " from " + e.effectiveDate);
        return ref + " renewed " + s.getRef() + " from " + e.effectiveDate;
    }

    // ── workspace views: master-policy timeline, resolved rules, bordereau history ─────────────────

    /**
     * The master-policy timeline (GL01 workspace): quote versions and their decisions, activation, plan approvals and
     * every renewal, suspension, reactivation, transfer or closure request with its decision, in date order.
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> timeline(String schemeRef) {
        user("READ_SCHEME");
        GroupScheme s = scheme(schemeRef);
        List<Map<String, Object>> out = new ArrayList<>();
        if (s.getQuoteRef() != null) {
            for (Quote q : em.createQuery("select q from SchemeQuote q where q.ref = :ref order by q.versionNo",
                    Quote.class).setParameter("ref", s.getQuoteRef()).getResultList()) {
                out.add(entry(q.createdAt, "QUOTE", q.ref + " v" + q.versionNo + " prepared", Money.text(q.annualPremium)
                        + " a year at " + q.ratePerMille.stripTrailingZeros().toPlainString() + " per mille", q.createdBy));
                if (q.decidedAt != null) {
                    out.add(entry(q.decidedAt, "QUOTE", q.ref + " v" + q.versionNo + " "
                            + ("DECLINED".equals(q.status) ? "declined" : "approved"), q.decisionNote, q.decidedBy));
                }
            }
        }
        em.createQuery("select e from OutboxEvent e where e.eventType = :t and e.aggregateRef = :ref order by e.id",
                        com.nsure.integration.OutboxEvent.class)
                .setParameter("t", Events.SCHEME_ACTIVATED).setParameter("ref", schemeRef).getResultList()
                .forEach(e -> out.add(entry(e.getOccurredAt(), "ACTIVATION", "Master policy activated",
                        "In force from " + s.getInceptionDate() + (s.getQuoteRef() == null ? "" : " on the accepted terms of "
                                + s.getQuoteRef()), e.getPublishedBy())));
        em.createQuery("select b from SchemeBenefit b where b.schemeRef = :ref and b.approvedAt is not null",
                        Benefit.class).setParameter("ref", schemeRef).getResultList()
                .forEach(b -> out.add(entry(b.approvedAt, "PLAN", label(b.benefitType) + " approved", b.terms,
                        b.approvedBy)));
        for (SchemeEvent e : em.createQuery("select e from SchemeEvent e where e.schemeRef = :ref order by e.id",
                SchemeEvent.class).setParameter("ref", schemeRef).getResultList()) {
            out.add(entry(e.requestedAt, e.eventType, label(e.eventType) + " requested (" + e.ref + ")",
                    "Effective " + e.effectiveDate + ": " + e.reason, e.requestedBy));
            if (e.decidedAt != null) {
                out.add(entry(e.decidedAt, e.eventType, label(e.eventType) + " " + e.status.toLowerCase(Locale.ROOT)
                        + " (" + e.ref + ")", e.decisionNote, e.decidedBy));
            }
        }
        out.sort(java.util.Comparator.comparing(m -> (LocalDateTime) m.get("at"),
                java.util.Comparator.nullsFirst(java.util.Comparator.naturalOrder())));
        return out;
    }

    private static Map<String, Object> entry(LocalDateTime at, String kind, String title, String detail, String actor) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("at", at);
        v.put("kind", kind);
        v.put("title", title);
        v.put("detail", detail);
        v.put("actor", actor);
        return v;
    }

    /**
     * The resolved rule set (NS-GL02-002, GL02 workspace): for each category, the cover formula, free-cover limit, rate,
     * entry ages and late-entry window it applies, and for each scheme benefit its definition against the product's
     * non-overridable maximum, with where each value comes from.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> resolvedRules(String schemeRef) {
        user("READ_SCHEME");
        GroupScheme s = scheme(schemeRef);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("schemeRef", schemeRef);
        out.put("policyYear", s.getPolicyYear());
        out.put("acceptedTerms", s.getQuoteRef());
        List<Map<String, Object>> categories = new ArrayList<>();
        for (com.nsure.group.GroupViews.CategoryView c : schemes.scheme(schemeRef).categories()) {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("category", c.code());
            v.put("name", c.name());
            v.put("cover", "SALARY_MULTIPLE".equals(c.benefitBasis()) ? c.salaryMultiple().stripTrailingZeros()
                    .toPlainString() + " x annual salary" : Money.text(c.fixedCover()) + " fixed");
            v.put("freeCoverLimit", c.freeCoverLimit());
            v.put("ratePerMille", c.ratePerMille());
            v.put("entryAges", c.minEntryAge() + "-" + c.maxEntryAge());
            v.put("lateEntryDays", c.lateEntryDays());
            v.put("source", "Category terms (override the scheme and product defaults)");
            v.put("members", c.activeMembers());
            categories.add(v);
        }
        out.put("categories", categories);
        List<Map<String, Object>> benefits = new ArrayList<>();
        for (Benefit b : em.createQuery("select b from SchemeBenefit b where b.schemeRef = :ref order by b.benefitType",
                Benefit.class).setParameter("ref", schemeRef).getResultList()) {
            Map<String, Object> v = benefitView(b);
            BigDecimal max = setup.productMaximum(b.benefitType);
            v.put("source", max != null && b.fixedAmount != null && b.fixedAmount.compareTo(max) < 0
                    ? "Scheme override below the product maximum" : b.terms != null && b.terms.equals(defaultTerms(
                    b.benefitType)) ? "Product default terms" : "Scheme terms");
            v.put("withinProductMaximum", max == null || b.fixedAmount == null || b.fixedAmount.compareTo(max) <= 0);
            benefits.add(v);
        }
        out.put("benefits", benefits);
        return out;
    }

    /** The lender's bordereau history (GL06 workspace): each loan file with its counts, premium and exceptions. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> bordereaux(String schemeRef) {
        user("READ_SCHEME");
        Map<String, Map<String, Object>> byBatch = new LinkedHashMap<>();
        for (CreditLoan l : em.createQuery("select l from GroupCreditLoan l where l.schemeRef = :ref order by l.id",
                CreditLoan.class).setParameter("ref", schemeRef).getResultList()) {
            Map<String, Object> v = byBatch.computeIfAbsent(l.batchRef, k -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("batchReference", k);
                m.put("receivedAt", l.createdAt);
                m.put("loans", 0);
                m.put("active", 0);
                m.put("referred", 0);
                m.put("settled", 0);
                m.put("coverAmount", BigDecimal.ZERO);
                m.put("premium", BigDecimal.ZERO);
                return m;
            });
            v.merge("loans", 1, (a, b) -> (Integer) a + (Integer) b);
            String key = "ACTIVE".equals(l.status) ? "active" : "REFERRED".equals(l.status) ? "referred" : "settled";
            v.merge(key, 1, (a, b) -> (Integer) a + (Integer) b);
            v.merge("coverAmount", l.coverAmount, (a, b) -> ((BigDecimal) a).add((BigDecimal) b));
            if (!"REFERRED".equals(l.status)) {
                v.merge("premium", l.premium, (a, b) -> ((BigDecimal) a).add((BigDecimal) b));
            }
        }
        List<Map<String, Object>> out = new ArrayList<>(byBatch.values());
        java.util.Collections.reverse(out);
        return out;
    }

    // ── certificates (NS-GL01-005) ────────────────────────────────────────────────────────────────

    /** A certificate per covered member: what is accepted, and what is still pending and so not yet covered. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> certificates(String schemeRef) {
        user("READ_SCHEME");
        return certificatesOf(scheme(schemeRef));
    }

    /**
     * The sponsor's own certificates for the employer portal (NS-GL01-005, role "its own scheme's members, invoices
     * and certificates"). The caller passes the one scheme the partner login is tied to; nothing else is reachable.
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> sponsorCertificates(String schemeRef) {
        user("USE_PARTNER_PORTAL");
        return certificatesOf(scheme(schemeRef));
    }

    private List<Map<String, Object>> certificatesOf(GroupScheme s) {
        String schemeRef = s.getRef();
        List<String> benefits = em.createQuery("select b.benefitType from SchemeBenefit b where b.schemeRef = :ref"
                + " order by b.benefitType", String.class).setParameter("ref", schemeRef).getResultList();
        return em.createQuery("select m from SchemeMember m where m.scheme = :s order by m.lastName, m.firstName",
                        SchemeMember.class).setParameter("s", s).getResultList().stream()
                // A member awaiting underwriting is certified for the free cover already in force (AT-GL03-01).
                .filter(m -> SchemeMember.ON_COVER.contains(m.getStatus()) && m.getAcceptedCover().signum() > 0)
                .map(m -> {
                    Map<String, Object> c = new LinkedHashMap<>();
                    c.put("certificateNo", s.getRef() + "-" + m.getMemberKey());
                    c.put("scheme", s.getName());
                    c.put("schemeRef", s.getRef());
                    c.put("policyYear", s.getPolicyYear());
                    c.put("member", m.getFirstName() + " " + m.getLastName());
                    c.put("memberKey", m.getMemberKey());
                    c.put("category", m.getCategory() == null ? null : m.getCategory().getName());
                    c.put("coverFrom", m.getJoinDate());
                    c.put("coverTo", s.getRenewalDate());
                    // AT-GL03-01: only accepted cover is certified; cover awaiting underwriting is shown as pending.
                    c.put("acceptedCover", m.getAcceptedCover());
                    c.put("pendingCover", m.getPendingCover());
                    // AT-GL01-02: the member's category benefits only, stamped with the terms they came from.
                    c.put("benefits", setup.certificateBenefits(s, m, benefits));
                    c.putAll(setup.certificateTerms(s, m));
                    return c;
                }).toList();
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────

    private GroupScheme scheme(String ref) {
        return em.createQuery("select s from GroupScheme s where s.ref = :ref", GroupScheme.class)
                .setParameter("ref", ref).getResultStream().findFirst()
                .orElseThrow(() -> new NotFoundException("Scheme " + ref + " not found"));
    }

    private Quote latest(String ref) {
        return em.createQuery("select q from SchemeQuote q where q.ref = :ref order by q.versionNo desc", Quote.class)
                .setParameter("ref", ref).setMaxResults(1).getResultStream().findFirst()
                .orElseThrow(() -> new NotFoundException("Quote " + ref + " not found"));
    }

    private static void expect(Quote q, String status) {
        if (!status.equals(q.status)) {
            throw new ConflictException(q.ref + " v" + q.versionNo + " is " + q.status.toLowerCase(Locale.ROOT)
                    + "; it must be " + status.toLowerCase(Locale.ROOT) + " for this step.");
        }
    }

    private Map<String, Object> quoteView(Quote q) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("ref", q.ref);
        v.put("version", q.versionNo);
        v.put("sponsorName", q.sponsorName);
        v.put("sector", q.sector);
        v.put("lives", q.lives);
        v.put("salaryRoll", q.salaryRoll);
        v.put("benefits", List.of(q.benefits.split(",")));
        v.put("ratingBasis", q.ratingBasis);
        v.put("salaryMultiple", q.salaryMultiple);
        v.put("ratePerMille", q.ratePerMille);
        v.put("sumAssured", Money.of(q.salaryRoll.multiply(q.salaryMultiple)));
        v.put("annualPremium", q.annualPremium);
        v.put("freeCoverLimit", q.freeCoverLimit);
        v.put("validUntil", q.validUntil);
        v.put("status", q.status);
        v.put("notes", q.notes);
        v.put("schemeRef", q.schemeRef);
        v.put("createdBy", q.createdBy);
        v.put("createdAt", q.createdAt);
        v.put("decidedBy", q.decidedBy);
        v.put("decisionNote", q.decisionNote);
        v.putAll(setup.termsView(q));
        return v;
    }

    private Map<String, Object> benefitView(Benefit b) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("benefitType", b.benefitType);
        v.put("basis", b.basis);
        v.put("multiple", b.multiple);
        v.put("fixedAmount", b.fixedAmount);
        v.put("waitingMonths", b.waitingMonths);
        v.put("terms", b.terms);
        v.put("productMaximum", setup.productMaximum(b.benefitType));
        v.put("updatedBy", b.updatedBy);
        v.put("updatedAt", b.updatedAt);
        v.put("approvalStatus", b.approvalStatus);
        v.put("approvedBy", b.approvedBy);
        v.put("approvedAt", b.approvedAt);
        return v;
    }

    private Map<String, Object> eventView(SchemeEvent e) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("ref", e.ref);
        v.put("schemeRef", e.schemeRef);
        v.put("eventType", e.eventType);
        v.put("status", e.status);
        v.put("effectiveDate", e.effectiveDate);
        v.put("rateChangePercent", e.rateChangePercent);
        v.put("impact", List.of(e.impact.split("\n")));
        v.put("reason", e.reason);
        v.put("requestedBy", e.requestedBy);
        v.put("requestedAt", e.requestedAt);
        v.put("decidedBy", e.decidedBy);
        v.put("decisionNote", e.decisionNote);
        v.put("targetSchemeRef", e.targetSchemeRef);
        v.put("actuarialBy", e.actuarialBy);
        v.put("actuarialAt", e.actuarialAt);
        v.put("actuarialNote", e.actuarialNote);
        v.put("appliedAt", e.appliedAt);
        v.put("actuarialSignOffRequired", "RENEWAL".equals(e.eventType) && materialRateChange(e.rateChangePercent));
        try {
            v.put("impactDetail", e.impactDetail == null ? null : mapper.readTree(e.impactDetail));
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            v.put("impactDetail", null);
        }
        return v;
    }

    private static String label(String code) {
        String t = code.toLowerCase(Locale.ROOT).replace('_', ' ');
        return t.substring(0, 1).toUpperCase(Locale.ROOT) + t.substring(1);
    }

    private AppUser user(String permission) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo(permission);
        return user;
    }

    private static String required(JsonNode body, String field) {
        String v = optional(body, field);
        if (v == null) {
            throw new com.nsure.common.exception.InvalidFieldException(field, field + " is required.");
        }
        return v;
    }

    private static String optional(JsonNode body, String field) {
        if (body == null || !body.hasNonNull(field)) {
            return null;
        }
        String v = body.get(field).asText().trim();
        return v.isEmpty() ? null : v;
    }
}
