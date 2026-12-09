package com.nsure.rating;

import com.nsure.common.exception.ConflictException;
import com.nsure.common.exception.NotFoundException;
import com.nsure.controls.ControlKey;
import com.nsure.controls.ControlService;
import com.nsure.portfolio.CoverTier;
import com.nsure.portfolio.InsurancePolicy;
import com.nsure.portfolio.PolicyLifeCover;
import com.nsure.security.domain.AppUser;
import com.nsure.security.exception.NoAuthorizationException;
import com.nsure.security.service.PlatformSecurityContext;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Rate version workflow (spec 11): submit, approve with four-eyes and notice (E-24…E-26), reject, cancel, scheduled
 * publish, readable diff, in-force impact preview (E-20, E-21), CSV export and import with a dry-run diff (E-17…E-19),
 * across-the-board scaling (E-10), and partial cell patches with an optimistic-concurrency token (E-30).
 */
@Service
public class RateVersionService {

    private static final String CSV_HEADER =
            "product_code,plan,life_type,age_from,age_to,cover_amount,monthly_premium";

    private final RateTableService rates;
    @org.springframework.beans.factory.annotation.Autowired
    private RatingBasisService ratingBasis;
    private final ControlService controls;
    private final PlatformSecurityContext security;
    private final EntityManager em;

    /** NS-SH03-006: golden cases of product configurations priced from a table gate its publication. */
    private final org.springframework.beans.factory.ObjectProvider<com.nsure.portfolio.ProductRelease> releases;

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(RateVersionService.class);

    private final RateNoticeLedger ledger;
    private final com.nsure.integration.Outbox outbox;
    private final com.nsure.audit.evidence.EvidenceChain evidence;
    /** NS-10: each scheduled publication commits on its own, so one failing table never holds back the rest. */
    private final org.springframework.transaction.support.TransactionTemplate eachRow;
    private final String currency;

    public RateVersionService(RateTableService rates, ControlService controls, PlatformSecurityContext security,
            EntityManager em, org.springframework.beans.factory.ObjectProvider<com.nsure.portfolio.ProductRelease> releases,
            RateNoticeLedger ledger, com.nsure.integration.Outbox outbox, com.nsure.audit.evidence.EvidenceChain evidence,
            org.springframework.transaction.PlatformTransactionManager transactions,
            @org.springframework.beans.factory.annotation.Value("${nsure.insurer.currency:BWP}") String currency) {
        this.releases = releases;
        this.rates = rates;
        this.controls = controls;
        this.security = security;
        this.em = em;
        this.ledger = ledger;
        this.outbox = outbox;
        this.evidence = evidence;
        this.eachRow = new org.springframework.transaction.support.TransactionTemplate(transactions);
        this.eachRow.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.currency = currency == null || currency.isBlank() ? "BWP" : currency.trim().toUpperCase(java.util.Locale.ROOT);
    }

    // ── creation (NS-09) ────────────────────────────────────────────────────────────────────────────────

    /**
     * NS-09: a new rate table for an existing product plan and its first DRAFT, in one transaction. One table per plan;
     * the currency is the installation's; the main insured rows must be priced for the declared cover basis; life types
     * come from the plan's life assured rules; bands may not overlap. Rows come as a grid or as the canonical CSV (the
     * import format, whose product and plan columns must name this plan). Nothing is live until the draft is approved.
     */
    @Transactional
    public RateTableViews.Detail create(RateTableViews.Create body) {
        AppUser actor = actor("CREATE_RATE_TABLE");
        if (body == null) {
            throw new IllegalArgumentException("Send the product, plan, cover basis and rates of the new table.");
        }
        String productName = body.product() == null ? "" : body.product().trim();
        String planName = body.plan() == null ? "" : body.plan().trim();
        if (productName.isEmpty()) {
            throw new com.nsure.common.exception.InvalidFieldException("product", "Choose the product the table prices.");
        }
        com.nsure.portfolio.InsuranceProduct product = em.createQuery(
                        "select p from InsuranceProduct p where p.name = :name", com.nsure.portfolio.InsuranceProduct.class)
                .setParameter("name", productName).getResultStream().findFirst()
                .orElseThrow(() -> new com.nsure.common.exception.InvalidFieldException("product", "Product "
                        + productName + " does not exist. Release the product first; its plans can then be rate-priced."));
        if (planName.isEmpty()) {
            throw new com.nsure.common.exception.InvalidFieldException("plan", "Choose the plan the table prices.");
        }
        CoverTier tier = em.createQuery("select t from CoverTier t where t.product = :p and t.name = :name", CoverTier.class)
                .setParameter("p", product).setParameter("name", planName).getResultStream().findFirst()
                .orElseThrow(() -> new com.nsure.common.exception.InvalidFieldException("plan", productName
                        + " has no plan " + planName + "."));
        String money = body.currency() == null || body.currency().isBlank() ? currency
                : body.currency().trim().toUpperCase(java.util.Locale.ROOT);
        if (!currency.equals(money)) {
            throw new com.nsure.common.exception.InvalidFieldException("currency", "This installation prices in "
                    + currency + "; a rate table in " + money + " cannot be used.");
        }
        BigDecimal basis = body.coverBasis();
        if (basis == null || basis.signum() <= 0 || basis.stripTrailingZeros().scale() > 2) {
            throw new com.nsure.common.exception.InvalidFieldException("coverBasis", "Enter the main insured cover the"
                    + " rates are priced for, for example 25000.");
        }
        // Serialise creation per plan; the unique tier constraint is the backstop across nodes.
        em.lock(tier, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        rates.tableOf(tier).ifPresent(existing -> {
            throw new ConflictException(productName + " – " + planName + " already has rate table " + existing.getRef()
                    + ". Change its rates with a new version instead.");
        });
        List<RateTableViews.RowInput> rows;
        String source;
        if (body.csv() != null && !body.csv().isBlank()) {
            if (body.rows() != null && !body.rows().isEmpty()) {
                throw new IllegalArgumentException("Send the rates either as rows or as a CSV file, not both.");
            }
            List<String> issues = new ArrayList<>(foreignRows(body.csv(), productName, planName));
            rows = parse(body.csv(), issues);
            if (!issues.isEmpty()) {
                throw new IllegalArgumentException(String.join("\n", issues));
            }
            source = "IMPORT";
        } else {
            rows = body.rows() == null ? List.of() : body.rows();
            source = "MANUAL";
        }
        RateTable table = new RateTable(rates.nextRef(), product, tier, money, basis.setScale(2, RoundingMode.HALF_UP),
                actor.getUsername());
        List<RateTableService.Row> valid = rates.validate(table, rates.rules(tier), rows);
        List<String> offBasis = valid.stream().filter(r -> r.lifeType().isSelfRelationship())
                .filter(r -> r.cover().compareTo(basis) != 0)
                .map(r -> r.lifeType().getRelationshipName() + " " + r.ageFrom() + "–" + r.ageTo() + ": cover "
                        + r.cover().toPlainString())
                .toList();
        if (!offBasis.isEmpty()) {
            throw new IllegalArgumentException("Main insured rows must be priced for the cover basis "
                    + basis.stripTrailingZeros().toPlainString() + ":\n" + String.join("\n", offBasis));
        }
        try {
            em.persist(table);
            em.flush();
        } catch (jakarta.persistence.PersistenceException clash) {
            throw new ConflictException(productName + " – " + planName + " was given a rate table at the same time."
                    + " Reload to see it.");
        }
        RateTableViews.Detail detail = rates.saveDraft(table.getRef(), new RateTableViews.GridSave(null, rows), source);
        evidence.record(actor.getUsername(), "Created rate table", "Rate table", table.getRef(), table.getTitle()
                + ", " + money + ", cover basis " + basis.stripTrailingZeros().toPlainString() + ", draft v1 ("
                + rows.size() + " rows, " + source.toLowerCase(java.util.Locale.ROOT) + ")");
        return detail;
    }

    // ── notice evidence and exceptions (NS-10) ──────────────────────────────────────────────────────────

    /**
     * NS-10: records the written notice of a re-rate against the version's current rates. The server stamps who and
     * when; the issue date (default today) may not be after today, before the rates were written, or older than the
     * recording window. One notice per set of rates and per evidence reference; it can never be changed.
     */
    @Transactional
    public RateTableViews.Detail recordNotice(String ref, int versionNo, String evidenceRef, String channel,
            LocalDate issuedOn) {
        AppUser actor = actor("UPDATE_RATE_TABLE");
        RateTable table = lock(rates.table(ref));
        RateTableVersion version = version(table, versionNo);
        if (!version.isEditable() && !RateTableVersion.PENDING_APPROVAL.equals(version.getStatus())) {
            throw new IllegalArgumentException(version.getLabel() + " is " + version.getStatus()
                    + "; notice is recorded before approval.");
        }
        if (rates.currentVersion(table).isEmpty()) {
            throw new IllegalArgumentException(version.getLabel() + " is the table's first version, not a re-rate;"
                    + " it needs no notice to policyholders.");
        }
        String evidenceText = evidenceRef == null ? "" : evidenceRef.trim();
        if (evidenceText.length() < 3 || evidenceText.length() > 60) {
            throw new com.nsure.common.exception.InvalidFieldException("evidenceRef", "Enter the reference of the notice"
                    + " sent (the letter, mailing batch or message reference), 3 to 60 characters.");
        }
        String via = channel == null || channel.isBlank() ? "LETTER" : channel.trim().toUpperCase(java.util.Locale.ROOT);
        if (!RateNotice.CHANNELS.contains(via)) {
            throw new com.nsure.common.exception.InvalidFieldException("channel", "Channel must be one of "
                    + String.join(", ", new java.util.TreeSet<>(RateNotice.CHANNELS)) + ".");
        }
        LocalDate today = com.nsure.common.BusinessTime.today();
        LocalDate issued = issuedOn == null ? today : issuedOn;
        if (issued.isAfter(today)) {
            throw new com.nsure.common.exception.InvalidFieldException("issuedOn", "A notice cannot be dated after today ("
                    + today + ").");
        }
        LocalDate written = RateNoticeLedger.contentDate(version);
        if (issued.isBefore(written)) {
            throw new com.nsure.common.exception.InvalidFieldException("issuedOn", "A notice dated " + issued
                    + " predates the rates it gives notice of: " + version.getLabel() + " was last written on " + written
                    + ".");
        }
        int window = ledger.recordWindowDays();
        if (issued.isBefore(today.minusDays(window))) {
            throw new com.nsure.common.exception.InvalidFieldException("issuedOn", "A notice must be recorded within "
                    + window + " days of being issued; one dated " + issued + " is too old to record now.");
        }
        String hash = RateNoticeLedger.contentHash(rates.items(version));
        ledger.notice(version, hash).ifPresent(existing -> {
            throw new ConflictException("Notice " + existing.getEvidenceRef() + " (issued " + existing.getIssuedOn()
                    + ") is already recorded for these rates. A recorded notice cannot be changed.");
        });
        List<String> reused = em.createQuery("select concat(n.version.rateTable.ref, '-v', n.version.versionNo)"
                        + " from RateNotice n where lower(n.evidenceRef) = :e", String.class)
                .setParameter("e", evidenceText.toLowerCase(java.util.Locale.ROOT)).getResultList();
        if (!reused.isEmpty()) {
            throw new ConflictException("Evidence " + evidenceText + " is already the notice for " + reused.get(0)
                    + "; each re-rate needs its own notice.");
        }
        RateNotice notice = new RateNotice(version, hash, evidenceText, via, issued, actor.getUsername(), actor.getId());
        em.persist(notice);
        em.flush();
        evidence.record(actor.getUsername(), "Recorded re-rate notice", "Rate table", table.getRef(),
                version.getLabel() + ": " + via + " " + evidenceText + " issued " + issued);
        return rates.detail(table, rates.versions(table), version);
    }

    /** NS-10: asks for an exception to the notice period for a submitted re-rate, with a reason (rate.write or rate.publish). */
    @Transactional
    public RateTableViews.Detail requestNoticeException(String ref, int versionNo, String reason) {
        AppUser actor = security.authenticatedUser();
        if (!actor.hasPermissionTo("PUBLISH_RATE_TABLE")) {
            actor.validateHasPermissionTo("UPDATE_RATE_TABLE");
        }
        RateTable table = lock(rates.table(ref));
        RateTableVersion version = version(table, versionNo);
        if (!RateTableVersion.PENDING_APPROVAL.equals(version.getStatus())) {
            throw new IllegalArgumentException("A notice exception is requested for a submitted version; "
                    + version.getLabel() + " is " + version.getStatus() + ".");
        }
        if (rates.currentVersion(table).isEmpty()) {
            throw new IllegalArgumentException(version.getLabel() + " is not a re-rate; it needs no notice.");
        }
        String why = required(reason, "why the notice period cannot be given");
        if (why.length() < 10) {
            throw new IllegalArgumentException("Explain the exception in a sentence (at least 10 characters).");
        }
        String hash = RateNoticeLedger.contentHash(rates.items(version));
        ledger.liveException(version, hash).ifPresent(existing -> {
            throw new ConflictException("Exception #" + existing.getId() + " is already "
                    + existing.getStatus().toLowerCase(java.util.Locale.ROOT) + " for these rates.");
        });
        RateNoticeException exception = new RateNoticeException(version, hash, why, actor.getUsername());
        em.persist(exception);
        em.flush();
        evidence.record(actor.getUsername(), "Requested re-rate notice exception", "Rate table", table.getRef(),
                version.getLabel() + " (#" + exception.getId() + "): " + why);
        return rates.detail(table, rates.versions(table), version);
    }

    /**
     * NS-10: Compliance (APPROVE_RATE_NOTICE_EXCEPTION) decides a requested exception, with a note. The decider is
     * neither the requester nor the version's author or submitter; the version approver must be someone else again.
     */
    @Transactional
    public RateTableViews.Detail decideNoticeException(String ref, int versionNo, boolean approve, String note) {
        AppUser actor = actor("APPROVE_RATE_NOTICE_EXCEPTION");
        RateTable table = lock(rates.table(ref));
        RateTableVersion version = version(table, versionNo);
        String hash = RateNoticeLedger.contentHash(rates.items(version));
        RateNoticeException exception = ledger.liveException(version, hash)
                .filter(e -> RateNoticeException.REQUESTED.equals(e.getStatus()))
                .orElseThrow(() -> new NotFoundException("No notice exception is waiting for " + version.getLabel()));
        if (actor.getUsername().equalsIgnoreCase(exception.getRequestedBy())) {
            throw new NoAuthorizationException("You requested this notice exception, so someone else must decide it.");
        }
        if (RateNoticeLedger.authored(actor, version)) {
            throw new NoAuthorizationException("You authored or submitted " + version.getLabel()
                    + ", so you cannot decide its notice exception.");
        }
        String why = required(note, "the reason for your decision");
        exception.decide(approve, actor.getUsername(), why);
        evidence.record(actor.getUsername(), approve ? "Approved re-rate notice exception" : "Rejected re-rate notice exception",
                "Rate table", table.getRef(), version.getLabel() + " (#" + exception.getId() + "): " + why);
        return rates.detail(table, rates.versions(table), version);
    }

    // ── workflow ────────────────────────────────────────────────────────────────────────────────────────

    /** DRAFT → PENDING_APPROVAL (rate.write). */
    @Transactional
    public RateTableViews.Detail submit(String ref, int versionNo) {
        AppUser actor = actor("UPDATE_RATE_TABLE");
        RateTable table = rates.table(ref);
        RateTableVersion version = version(table, versionNo);
        if (!RateTableVersion.DRAFT.equals(version.getStatus())) {
            throw new IllegalArgumentException("Only a draft can be submitted; " + version.getLabel() + " is "
                    + version.getStatus() + ".");
        }
        if (rates.items(version).isEmpty()) {
            throw new IllegalArgumentException(version.getLabel() + " has no rates to submit.");
        }
        version.submit(actor.getUsername());
        return rates.detail(table, rates.versions(table), version);
    }

    /**
     * PENDING_APPROVAL → SCHEDULED, or PUBLISHED when effective today (rate.publish). Four-eyes (E-24, NS-11): neither
     * the author nor the submitter may approve, unless the control is off or they hold the break-glass
     * PUBLISH_OWN_RATE_TABLE and give a reason. V9 band completeness is an error here (E-22). A re-rate (NS-10) needs
     * the notice recorded for these exact rates, effective no earlier than its issue date + rate.notice_days; only an
     * exception approved by Compliance for these rates allows an earlier date. A notice date typed at approval is
     * refused: the approval relies on the recorded evidence alone.
     */
    @Transactional
    public RateTableViews.Detail approve(String ref, int versionNo, LocalDate effectiveFrom, LocalDate noticeIssuedAt,
            String overrideReason) {
        AppUser actor = actor("PUBLISH_RATE_TABLE");
        if (noticeIssuedAt != null) {
            throw new com.nsure.common.exception.InvalidFieldException("noticeIssuedAt", "A notice date typed at"
                    + " approval is not accepted. Record the notice and its evidence on the version first"
                    + " (POST /admin/rate-tables/" + ref + "/versions/" + versionNo + "/notice).");
        }
        RateTable table = lock(rates.table(ref));
        RateTableVersion version = version(table, versionNo);
        if (!RateTableVersion.PENDING_APPROVAL.equals(version.getStatus())) {
            throw new IllegalArgumentException("Only a submitted version can be approved. " + version.getLabel()
                    + " is " + version.getStatus() + ".");
        }
        String reason = overrideReason == null ? "" : overrideReason.trim();
        boolean breakGlass = false;
        if (ledger.fourEyes() && RateNoticeLedger.authored(actor, version)) {
            if (!(actor.hasPermissionTo("PUBLISH_OWN_RATE_TABLE") && !reason.isEmpty())) {
                throw new NoAuthorizationException("You authored this rate version, so you cannot also publish it. "
                        + "A second approver must action it.");
            }
            breakGlass = true;
        }
        List<RateTableItem> items = rates.items(version);
        List<String> gaps = rates.gaps(items, rates.rules(table.getTier()));
        if (!gaps.isEmpty()) {
            throw new IllegalArgumentException("A version with gaps cannot be published:\n" + String.join("\n", gaps));
        }
        // NS-SH03-006: a rate change that alters validated golden results needs an approved baseline revision first.
        List<String> golden = releases.getObject().goldenFailures(table, version);
        if (!golden.isEmpty()) {
            throw new IllegalArgumentException(version.getLabel() + " changes validated golden results. Approve a"
                    + " revised baseline for each before publishing:\n" + String.join("\n", golden));
        }
        if (!reason.isEmpty() && !breakGlass) {
            throw new com.nsure.common.exception.InvalidFieldException("overrideReason", "An override reason is only"
                    + " for a break-glass self-publish. A shorter notice period needs a notice exception approved by"
                    + " Compliance.");
        }
        LocalDate today = com.nsure.common.BusinessTime.today();
        LocalDate effective = effectiveFrom == null ? today : effectiveFrom;
        if (effective.isBefore(today)) {
            throw new IllegalArgumentException("The effective date cannot be in the past.");
        }
        boolean reRate = rates.currentVersion(table).isPresent();
        RateNotice notice = null;
        Integer days = null;
        Long exceptionId = null;
        String override = null;
        if (reRate) {
            days = ledger.noticeDays();
            String hash = RateNoticeLedger.contentHash(items);
            Optional<RateNotice> recorded = ledger.notice(version, hash);
            notice = recorded.orElse(null);
            LocalDate due = recorded.map(n -> n.getIssuedOn().plusDays(ledger.noticeDays())).orElse(null);
            boolean enough = due != null && !effective.isBefore(due);
            if (!enough) {
                Optional<RateNoticeException> exception = ledger.approvedException(version, hash);
                if (exception.isEmpty()) {
                    throw new ConflictException("A re-rate needs " + days + " days' written notice: "
                            + (due == null ? "no notice is recorded for these rates"
                                    : "effective from " + effective + " is before " + due + " (notice "
                                            + notice.getEvidenceRef() + " issued " + notice.getIssuedOn() + ")")
                            + ". Record the notice and choose " + (due == null ? "a date " + days + " days after it"
                                    : due + " or later") + ", or have a notice exception approved by Compliance.");
                }
                if (actor.getUsername().equalsIgnoreCase(exception.get().getDecidedBy())) {
                    throw new NoAuthorizationException("You approved the notice exception for " + version.getLabel()
                            + ", so someone else must approve the version.");
                }
                exceptionId = exception.get().getId();
                override = "Notice exception #" + exceptionId + " approved by " + exception.get().getDecidedBy() + ": "
                        + exception.get().getReason();
            }
        }
        if (breakGlass) {
            override = (override == null ? "" : override + " · ") + "Self-publish (break-glass): " + reason;
        }
        if (override != null && override.length() > 500) {
            override = override.substring(0, 497) + "…";
        }
        version.approve(actor.getUsername(), effective, notice, days, exceptionId, override);
        evidence.record(actor.getUsername(), "Approved rate version", "Rate table", table.getRef(),
                version.getLabel() + " effective " + effective + (notice == null ? "" : ", notice "
                        + notice.getEvidenceRef() + " issued " + notice.getIssuedOn())
                        + (exceptionId == null ? "" : ", notice exception #" + exceptionId)
                        + (breakGlass ? ", break-glass self-publish" : ""));
        if (!effective.isAfter(today)) {
            publish(table, version, today, actor.getUsername());
        }
        return rates.detail(table, rates.versions(table), version);
    }

    /** PENDING_APPROVAL → REJECTED, back to the author with a reason (rate.publish). */
    @Transactional
    public RateTableViews.Detail reject(String ref, int versionNo, String reason) {
        actor("PUBLISH_RATE_TABLE");
        RateTable table = rates.table(ref);
        RateTableVersion version = version(table, versionNo);
        if (!RateTableVersion.PENDING_APPROVAL.equals(version.getStatus())) {
            throw new IllegalArgumentException("Only a submitted version can be rejected.");
        }
        version.reject(required(reason, "a reason for rejecting"));
        return rates.detail(table, rates.versions(table), version);
    }

    /** SCHEDULED → REJECTED before it takes effect (rate.publish). */
    @Transactional
    public RateTableViews.Detail cancel(String ref, int versionNo, String reason) {
        actor("PUBLISH_RATE_TABLE");
        RateTable table = rates.table(ref);
        RateTableVersion version = version(table, versionNo);
        if (!RateTableVersion.SCHEDULED.equals(version.getStatus())) {
            throw new IllegalArgumentException("Only a scheduled version can be cancelled.");
        }
        version.reject("Cancelled before it took effect: " + required(reason, "a reason for cancelling"));
        return rates.detail(table, rates.versions(table), version);
    }

    /**
     * Daily (E-25, NS-10): publishes every SCHEDULED version whose effective date has arrived on the insurer's business
     * calendar ({@code nsure.business.time-zone}, Africa/Gaborone). Each version is published in its own transaction
     * under a lock on its table and re-checked there (still scheduled, due, approved by someone other than its author,
     * no gaps, notice or exception still matching its rates). A rerun, or a second node, finds it already published and
     * does nothing; a version that fails stays SCHEDULED for the next run, and the run reports the failure.
     */
    @Scheduled(cron = "${nsure.rating.publish-cron:0 5 0 * * *}")
    public List<String> publishDue() {
        return publishDue(com.nsure.common.BusinessTime.today());
    }

    /** Publishes what is due on {@code businessDay}; the scheduled run passes the business date of today. */
    public List<String> publishDue(LocalDate businessDay) {
        if (businessDay == null) {
            throw new IllegalArgumentException("The business date to publish for is required.");
        }
        List<Long> due = eachRow.execute(status -> em.createQuery("select v.id from RateTableVersion v where"
                        + " v.status = :status and v.effectiveFrom <= :day order by v.effectiveFrom, v.id", Long.class)
                .setParameter("status", RateTableVersion.SCHEDULED)
                .setParameter("day", businessDay)
                .getResultList());
        List<String> published = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        for (Long id : due == null ? List.<Long>of() : due) {
            try {
                String label = eachRow.execute(status -> publishScheduled(id, businessDay));
                if (label != null) {
                    published.add(label);
                }
            } catch (RuntimeException ex) {
                LOG.warn("Rate version {} not published on {}; it stays scheduled: {}", id, businessDay, ex.getMessage());
                failed.add("version " + id + ": " + ex.getMessage());
            }
        }
        if (!failed.isEmpty()) {
            throw new IllegalStateException("Rate publication on " + businessDay + ": " + published.size()
                    + " published, " + failed.size() + " left scheduled for retry.\n" + String.join("\n", failed));
        }
        return published;
    }

    /** One due version, under its table's lock. Null when there is nothing (left) to do. */
    private String publishScheduled(Long versionId, LocalDate businessDay) {
        RateTableVersion version = em.find(RateTableVersion.class, versionId);
        if (version == null) {
            return null;
        }
        RateTable table = lock(version.getRateTable());
        em.refresh(version);
        if (!RateTableVersion.SCHEDULED.equals(version.getStatus()) || version.getEffectiveFrom() == null
                || version.getEffectiveFrom().isAfter(businessDay)) {
            return null;
        }
        List<String> problems = eligibility(table, version);
        if (!problems.isEmpty()) {
            throw new IllegalStateException(version.getLabel() + " is no longer eligible: " + String.join("; ", problems)
                    + ". Cancel it, or correct and approve it again.");
        }
        publish(table, version, businessDay, "system");
        return version.getLabel();
    }

    /** The approval a scheduled version rests on, re-checked at publication (jobs never approve or bypass anything). */
    private List<String> eligibility(RateTable table, RateTableVersion version) {
        List<String> problems = new ArrayList<>();
        if (version.getApprovedBy() == null || version.getApprovedAt() == null) {
            problems.add("it has no recorded approval");
        } else if (ledger.fourEyes() && (version.getApprovedBy().equalsIgnoreCase(String.valueOf(version.getCreatedBy()))
                || version.getApprovedBy().equalsIgnoreCase(String.valueOf(version.getSubmittedBy())))
                && (version.getOverrideReason() == null || !version.getOverrideReason().contains("Self-publish (break-glass)"))) {
            problems.add("it was approved by its own author");
        }
        List<RateTableItem> items = rates.items(version);
        List<String> gaps = rates.gaps(items, rates.rules(table.getTier()));
        if (!gaps.isEmpty()) {
            problems.add("its rates have gaps (" + gaps.get(0) + ")");
        }
        boolean reRate = rates.currentVersion(table).filter(live -> live != version).isPresent();
        if (reRate) {
            String hash = RateNoticeLedger.contentHash(items);
            if (version.getNoticeExceptionId() != null) {
                RateNoticeException exception = em.find(RateNoticeException.class, version.getNoticeExceptionId());
                if (exception == null || !RateNoticeException.APPROVED.equals(exception.getStatus())
                        || !exception.getContentHash().equals(hash)) {
                    problems.add("its notice exception no longer matches its rates");
                }
            } else {
                RateNotice notice = version.getNoticeId() == null ? null : em.find(RateNotice.class, version.getNoticeId());
                int days = version.getNoticeDays() == null ? ledger.noticeDays() : version.getNoticeDays();
                if (notice == null || !notice.getContentHash().equals(hash)) {
                    problems.add("no recorded notice matches its rates");
                } else if (version.getEffectiveFrom().isBefore(notice.getIssuedOn().plusDays(days))) {
                    problems.add("its effective date is inside the " + days + "-day notice period");
                }
            }
        }
        return problems;
    }

    /**
     * Makes an approved version live, once: the live version is closed and the event carries the version's unique key
     * (the database refuses a second). Existing policies keep their premiums; only new business is priced from it.
     */
    private void publish(RateTable table, RateTableVersion version, LocalDate on, String actor) {
        String key = "rate-version-published:" + version.getLabel();
        rates.currentVersion(table).filter(live -> live != version).ifPresent(live -> live.close(on));
        em.flush();
        version.publish(on, key);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("eventKey", key);
        data.put("rateTable", table.getRef());
        data.put("version", version.getLabel());
        data.put("product", table.getProduct().getName());
        data.put("plan", table.getTier().getName());
        data.put("effectiveFrom", on.toString());
        data.put("approvedBy", version.getApprovedBy());
        data.put("noticeId", version.getNoticeId());
        data.put("noticeExceptionId", version.getNoticeExceptionId());
        outbox.publish(com.nsure.integration.Events.RATE_VERSION_PUBLISHED, version.getLabel(), data, actor);
        evidence.record(actor, "Published rate version", "Rate table", table.getRef(), version.getLabel()
                + " live from " + on + " (approved by " + version.getApprovedBy() + ")");
        em.flush();
    }

    /** Serialises every change to a table's versions (approval, notice, publication) across requests and nodes. */
    private RateTable lock(RateTable table) {
        em.lock(table, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        return table;
    }

    // ── analysis ────────────────────────────────────────────────────────────────────────────────────────

    /** Structured and readable diff between two versions (spec 11 §8, R-20). */
    @Transactional(readOnly = true)
    public Diff diff(String ref, int from, int to) {
        actor("READ_RATE_TABLE");
        RateTable table = rates.table(ref);
        return diff(rows(rates.items(version(table, from))), rows(rates.items(version(table, to))));
    }

    /**
     * In-force book impact (E-20): every active policy on the plan re-priced through the live pricing function against
     * the chosen version (E-21), compared with what it pays now.
     */
    @Transactional(readOnly = true)
    public Impact impact(String ref, int versionNo) {
        actor("READ_RATE_TABLE");
        RateTable table = rates.table(ref);
        RateTableVersion version = version(table, versionNo);
        CoverTier tier = table.getTier();
        List<InsurancePolicy> book = em.createQuery("select p from InsurancePolicy p where p.product = :product"
                        + " and p.tier = :tier and p.status in ('Active', 'Grace', 'Active - No Cover')", InsurancePolicy.class)
                .setParameter("product", table.getProduct().getName())
                .setParameter("tier", tier.getName())
                .getResultList();
        String self = em.createQuery(
                        "select r.relationshipName from RelationshipType r where r.selfRelationship = true", String.class)
                .setMaxResults(1).getResultStream().findFirst().orElse("Main Insured");
        BigDecimal current = BigDecimal.ZERO;
        BigDecimal projected = BigDecimal.ZERO;
        long over10 = 0;
        List<String> unrateable = new ArrayList<>();
        for (InsurancePolicy policy : book) {
            List<RateTableService.LifeToPrice> lives = new ArrayList<>();
            List<LocalDate> birth = policy.getCustomerRef() == null ? List.of() : em.createQuery(
                            "select c.dateOfBirth from CustomerAccount c where c.ref = :ref", LocalDate.class)
                    .setParameter("ref", policy.getCustomerRef()).getResultList();
            // D02: the main insured is projected on the rating details on record, as a quote would price them.
            lives.add(new RateTableService.LifeToPrice(self, policy.getCustomerName(), birth.isEmpty() ? null : birth.get(0),
                    ratingBasis == null ? null : ratingBasis.profile(policy.getCustomerRef())));
            for (PolicyLifeCover life : em.createQuery("select l from PolicyLifeCover l where l.policy = :policy",
                    PolicyLifeCover.class).setParameter("policy", policy).getResultList()) {
                if (!self.equalsIgnoreCase(life.getLifeType())) {
                    lives.add(new RateTableService.LifeToPrice(life.getLifeType(), life.getFullName(), life.getDateOfBirth()));
                }
            }
            BigDecimal now = policy.getPremium() == null ? BigDecimal.ZERO : policy.getPremium();
            try {
                BigDecimal next = rates.priceWith(tier, lives, null, Optional.of(version))
                        .map(RateTableService.PolicyPrice::monthlyTotal).orElse(now);
                current = current.add(now);
                projected = projected.add(next);
                if (now.signum() > 0 && next.subtract(now).multiply(BigDecimal.TEN).compareTo(now) > 0) {
                    over10++;
                }
            } catch (IllegalArgumentException unpriceable) {
                current = current.add(now);
                unrateable.add(policy.getRef() + ": " + unpriceable.getMessage());
            }
        }
        BigDecimal movement = projected.subtract(current);
        return new Impact(version.getLabel(), book.size(), current.setScale(2, RoundingMode.HALF_UP),
                projected.setScale(2, RoundingMode.HALF_UP), movement.setScale(2, RoundingMode.HALF_UP),
                current.signum() == 0 ? BigDecimal.ZERO
                        : movement.multiply(BigDecimal.valueOf(100)).divide(current, 2, RoundingMode.HALF_UP),
                over10, unrateable, LocalDateTime.now().withNano(0));
    }

    // ── import / export / bulk edits ────────────────────────────────────────────────────────────────────

    /** The canonical flat format (spec 11 §4.3), which round-trips exactly. Default: the live version. */
    @Transactional(readOnly = true)
    public String export(String ref, Integer versionNo) {
        actor("READ_RATE_TABLE");
        RateTable table = rates.table(ref);
        RateTableVersion version = versionNo == null
                ? rates.currentVersion(table).orElseThrow(() -> new NotFoundException(ref + " has no published version"))
                : version(table, versionNo);
        StringBuilder csv = new StringBuilder(CSV_HEADER).append('\n');
        String code = table.getProduct().getName();
        for (RateTableItem item : rates.items(version)) {
            csv.append(csvCell(code)).append(',').append(csvCell(table.getTier().getName())).append(',')
                    .append(csvCell(item.getLifeType().getRelationshipName())).append(',')
                    .append(item.getAgeFrom()).append(',').append(item.getAgeTo()).append(',')
                    .append(item.getCoverAmount().stripTrailingZeros().toPlainString()).append(',')
                    .append(item.getMonthlyPremium().setScale(2, RoundingMode.HALF_UP).toPlainString()).append('\n');
        }
        return csv.toString();
    }

    /**
     * Upload → parse → validate → dry-run diff against the live version (E-18): nothing is written. Errors come back
     * with their line numbers; a clean dry run returns the token that confirms it.
     */
    @Transactional(readOnly = true)
    public ImportDryRun importDryRun(String ref, String csv) {
        actor("UPDATE_RATE_TABLE");
        RateTable table = rates.table(ref);
        List<String> issues = new ArrayList<>(foreignRows(csv, table.getProduct().getName(), table.getTier().getName()));
        List<RateTableViews.RowInput> rows = parse(csv, issues);
        if (issues.isEmpty()) {
            try {
                rates.validate(table, rates.rules(table.getTier()), rows);
            } catch (IllegalArgumentException invalid) {
                issues.addAll(List.of(invalid.getMessage().split("\n")));
            }
        }
        List<RateTableItem> live = rates.currentVersion(table).map(rates::items).orElse(List.of());
        Diff diff = diff(rows(live), inputRows(rows));
        return new ImportDryRun(diff.added(), diff.removed(), diff.changed(), diff.averageMovementPct(), diff.lines(),
                issues, issues.isEmpty() ? token(csv) : null);
    }

    /** Applies a clean dry run as a DRAFT (never live; E-18). */
    @Transactional
    public RateTableViews.Detail importConfirm(String ref, String csv, String dryRunToken) {
        actor("UPDATE_RATE_TABLE");
        if (dryRunToken == null || !dryRunToken.equals(token(csv))) {
            throw new ConflictException("The file changed since its dry run. Run the import again to see the new diff.");
        }
        RateTable table = rates.table(ref);
        List<String> issues = new ArrayList<>(foreignRows(csv, table.getProduct().getName(), table.getTier().getName()));
        List<RateTableViews.RowInput> rows = parse(csv, issues);
        if (!issues.isEmpty()) {
            throw new IllegalArgumentException(String.join("\n", issues));
        }
        return rates.saveDraft(ref, new RateTableViews.GridSave(null, rows), "IMPORT");
    }

    /** Applies a factor (e.g. 1.05) to every premium, or to one life type's, as a DRAFT (E-10). */
    @Transactional
    public RateTableViews.Detail scale(String ref, BigDecimal factor, String lifeType) {
        actor("UPDATE_RATE_TABLE");
        if (factor == null || factor.signum() <= 0 || factor.compareTo(BigDecimal.TEN) > 0) {
            throw new IllegalArgumentException("The factor must be above 0 and at most 10, for example 1.05.");
        }
        RateTable table = rates.table(ref);
        RateTableVersion base = rates.openDraft(table).or(() -> rates.currentVersion(table))
                .orElseThrow(() -> new NotFoundException(ref + " has no rates to scale"));
        List<RateTableViews.RowInput> rows = new ArrayList<>();
        for (RateTableItem item : rates.items(base)) {
            boolean hit = lifeType == null || lifeType.isBlank()
                    || item.getLifeType().getRelationshipName().equalsIgnoreCase(lifeType.trim());
            rows.add(new RateTableViews.RowInput(item.getLifeType().getRelationshipName(), item.getAgeFrom(),
                    item.getAgeTo(), item.getCoverAmount(), hit
                            ? item.getMonthlyPremium().multiply(factor).setScale(2, RoundingMode.HALF_UP)
                            : item.getMonthlyPremium()));
        }
        return rates.saveDraft(ref, new RateTableViews.GridSave(base.getVersionNo(), rows), "MANUAL");
    }

    /**
     * Partial cell update on a DRAFT (E-3, E-30). {@code baseUpdatedAt} is the version's updatedAt the editor loaded;
     * a stale token is a 409 so concurrent edits never silently clobber each other.
     */
    @Transactional
    public RateTableViews.Detail patchCells(String ref, int versionNo, String baseUpdatedAt,
            List<RateTableViews.RowInput> cells) {
        actor("UPDATE_RATE_TABLE");
        RateTable table = rates.table(ref);
        RateTableVersion version = version(table, versionNo);
        if (!version.isEditable()) {
            throw new IllegalArgumentException(version.getLabel() + " is " + version.getStatus()
                    + "; only a draft can be edited.");
        }
        String current = version.getUpdatedAt() == null ? "" : version.getUpdatedAt().toString();
        if (baseUpdatedAt == null || !baseUpdatedAt.equals(current)) {
            throw new ConflictException(version.getLabel() + " was changed by someone else since you loaded it. "
                    + "Reload to see the current grid.");
        }
        Map<String, RateTableViews.RowInput> rows = new LinkedHashMap<>();
        for (RateTableItem item : rates.items(version)) {
            rows.put(key(item.getLifeType().getRelationshipName(), item.getAgeFrom(), item.getAgeTo()),
                    new RateTableViews.RowInput(item.getLifeType().getRelationshipName(), item.getAgeFrom(),
                            item.getAgeTo(), item.getCoverAmount(), item.getMonthlyPremium()));
        }
        for (RateTableViews.RowInput cell : cells == null ? List.<RateTableViews.RowInput>of() : cells) {
            String key = key(cell.lifeType(), cell.ageFrom() == null ? -1 : cell.ageFrom(),
                    cell.ageTo() == null ? -1 : cell.ageTo());
            if (cell.monthlyPremium() == null) {
                rows.remove(key);
            } else {
                RateTableViews.RowInput old = rows.get(key);
                rows.put(key, new RateTableViews.RowInput(cell.lifeType(), cell.ageFrom(), cell.ageTo(),
                        cell.coverAmount() != null ? cell.coverAmount() : old == null ? null : old.coverAmount(),
                        cell.monthlyPremium()));
            }
        }
        return rates.saveDraft(ref, new RateTableViews.GridSave(versionNo, List.copyOf(rows.values())), "MANUAL");
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────────

    private record Cell(BigDecimal cover, BigDecimal premium) {
    }

    private static Map<String, Cell> rows(List<RateTableItem> items) {
        Map<String, Cell> rows = new LinkedHashMap<>();
        items.forEach(item -> rows.put(key(item.getLifeType().getRelationshipName(), item.getAgeFrom(), item.getAgeTo()),
                new Cell(item.getCoverAmount(), item.getMonthlyPremium())));
        return rows;
    }

    private static Map<String, Cell> inputRows(List<RateTableViews.RowInput> input) {
        Map<String, Cell> rows = new LinkedHashMap<>();
        input.forEach(row -> rows.put(key(row.lifeType(), row.ageFrom() == null ? -1 : row.ageFrom(),
                row.ageTo() == null ? -1 : row.ageTo()), new Cell(row.coverAmount(), row.monthlyPremium())));
        return rows;
    }

    /** E-19: "Main Insured 40–44: P12.95 → P13.40 (+3.5 %)", counts, and the average premium movement. */
    private static Diff diff(Map<String, Cell> before, Map<String, Cell> after) {
        List<String> lines = new ArrayList<>();
        long added = 0;
        long removed = 0;
        long changed = 0;
        BigDecimal totalMovement = BigDecimal.ZERO;
        long moved = 0;
        for (Map.Entry<String, Cell> entry : after.entrySet()) {
            Cell was = before.get(entry.getKey());
            Cell now = entry.getValue();
            String band = label(entry.getKey());
            if (was == null) {
                added++;
                lines.add("Added " + band + ": " + pula(now.premium()));
            } else if (now.premium() != null && was.premium().compareTo(now.premium()) != 0) {
                changed++;
                BigDecimal pct = was.premium().signum() == 0 ? BigDecimal.ZERO
                        : now.premium().subtract(was.premium()).multiply(BigDecimal.valueOf(100))
                                .divide(was.premium(), 1, RoundingMode.HALF_UP);
                totalMovement = totalMovement.add(pct);
                moved++;
                lines.add(band + ": " + pula(was.premium()) + " → " + pula(now.premium()) + " ("
                        + (pct.signum() >= 0 ? "+" : "") + pct.toPlainString() + " %)");
            } else if (now.cover() != null && was.cover() != null && was.cover().compareTo(now.cover()) != 0) {
                changed++;
                lines.add(band + " cover: " + pula(was.cover()) + " → " + pula(now.cover()));
            }
        }
        for (String key : before.keySet()) {
            if (!after.containsKey(key)) {
                removed++;
                lines.add("Removed " + label(key));
            }
        }
        BigDecimal average = moved == 0 ? BigDecimal.ZERO
                : totalMovement.divide(BigDecimal.valueOf(moved), 1, RoundingMode.HALF_UP);
        String summary = changed + " of " + after.size() + " rows changed, " + added + " added, " + removed
                + " removed. Average movement " + (average.signum() >= 0 ? "+" : "") + average.toPlainString() + " %.";
        return new Diff(added, removed, changed, average, lines, summary);
    }

    private List<RateTableViews.RowInput> parse(String csv, List<String> issues) {
        List<RateTableViews.RowInput> rows = new ArrayList<>();
        if (csv == null || csv.isBlank()) {
            issues.add("The file is empty.");
            return rows;
        }
        String[] lines = csv.replace("\r", "").split("\n");
        int start = lines[0].trim().toLowerCase().startsWith("product_code") ? 1 : 0;
        for (int i = start; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty()) {
                continue;
            }
            String[] cells = line.split(",", -1);
            if (cells.length != 7) {
                issues.add("Line " + (i + 1) + ": expected 7 columns (" + CSV_HEADER + "), found " + cells.length + ".");
                continue;
            }
            try {
                rows.add(new RateTableViews.RowInput(unquote(cells[2]), Integer.valueOf(cells[3].trim()),
                        Integer.valueOf(cells[4].trim()), new BigDecimal(cells[5].trim()), new BigDecimal(cells[6].trim())));
            } catch (NumberFormatException ex) {
                issues.add("Line " + (i + 1) + ": ages must be whole numbers and amounts must be numbers.");
            }
        }
        if (rows.isEmpty() && issues.isEmpty()) {
            issues.add("The file has no rate rows.");
        }
        return rows;
    }

    /** NS-09: rows of the canonical CSV whose product_code or plan name another plan, by line number. */
    private static List<String> foreignRows(String csv, String product, String plan) {
        List<String> issues = new ArrayList<>();
        if (csv == null) {
            return issues;
        }
        String[] lines = csv.replace("\r", "").split("\n");
        int start = lines.length > 0 && lines[0].trim().toLowerCase().startsWith("product_code") ? 1 : 0;
        for (int i = start; i < lines.length; i++) {
            String[] cells = lines[i].trim().split(",", -1);
            if (cells.length != 7) {
                continue;
            }
            String rowProduct = unquote(cells[0]);
            String rowPlan = unquote(cells[1]);
            if (!rowProduct.equalsIgnoreCase(product) || !rowPlan.equalsIgnoreCase(plan)) {
                issues.add("Line " + (i + 1) + ": the row is for " + rowProduct + " – " + rowPlan + ", not " + product
                        + " – " + plan + ".");
            }
        }
        return issues;
    }

    private RateTableVersion version(RateTable table, int versionNo) {
        return rates.versions(table).stream().filter(v -> v.getVersionNo() == versionNo).findFirst()
                .orElseThrow(() -> new NotFoundException("Version v" + versionNo + " of " + table.getRef() + " not found"));
    }

    private AppUser actor(String permission) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo(permission);
        return user;
    }

    private static String required(String value, String what) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Enter " + what + ".");
        }
        if (value.length() > 450) {
            throw new IllegalArgumentException("Keep the reason to 450 characters.");
        }
        return value.trim();
    }

    private static String key(String lifeType, int from, int to) {
        return lifeType + "|" + from + "|" + to;
    }

    private static String label(String key) {
        String[] parts = key.split("\\|");
        return parts[0] + " " + parts[1] + "–" + parts[2];
    }

    private static String pula(BigDecimal value) {
        return value == null ? "—" : "P" + value.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    private static String csvCell(String value) {
        return value.contains(",") ? "\"" + value.replace("\"", "\"\"") + "\"" : value;
    }

    private static String unquote(String value) {
        String trimmed = value.trim();
        return trimmed.startsWith("\"") && trimmed.endsWith("\"") ? trimmed.substring(1, trimmed.length() - 1) : trimmed;
    }

    private static String token(String csv) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(csv.replace("\r", "").trim().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    public record Diff(long added, long removed, long changed, BigDecimal averageMovementPct, List<String> lines,
            String summary) {
    }

    /** Spec 11 §8 ImpactReport. */
    public record Impact(String version, long policiesAffected, BigDecimal currentMonthlyIncome,
            BigDecimal projectedMonthlyIncome, BigDecimal movementAmount, BigDecimal movementPct,
            long policiesIncreasingOver10Pct, List<String> policiesBecomingUnrateable, LocalDateTime asOf) {
    }

    /** Spec 11 §8 ImportDryRun. */
    public record ImportDryRun(long addedRows, long removedRows, long changedRows, BigDecimal averageMovementPct,
            List<String> diff, List<String> issues, String dryRunToken) {
    }
}
