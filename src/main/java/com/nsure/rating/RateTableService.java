package com.nsure.rating;

import com.nsure.common.exception.ConflictException;
import com.nsure.common.exception.NotFoundException;
import com.nsure.portfolio.CoverTier;
import com.nsure.reference.RelationshipType;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.NumberFormat;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Rate tables in the demo server's format (docs/spec/03 section 3-6): a table per product plan, immutable
 * versions, and a grid of life type x inclusive age band. Rows are per month; frequency is applied later (R-17).
 */
@Service
public class RateTableService {

    private static final int MAX_ERRORS = 12;
    /** The column precisions (decimal(10,2) and decimal(12,2)). */
    private static final BigDecimal MAX_PREMIUM = new BigDecimal("99999999.99");
    private static final BigDecimal MAX_COVER = new BigDecimal("9999999999.99");

    private final EntityManager em;
    /** D02: the approved rating basis (age basis and factors) of each product. */
    private final RatingBasisService ratingBasis;

    /** NS-10 / NS-11: notices, exceptions and the signed-in user's permitted actions on each version. */
    private final RateNoticeLedger ledger;

    public RateTableService(EntityManager em, RatingBasisService ratingBasis, RateNoticeLedger ledger) {
        this.em = em;
        this.ratingBasis = ratingBasis;
        this.ledger = ledger;
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();
    private static final Set<String> AGE_BASES = Set.of("LAST_BIRTHDAY", "NEAREST_BIRTHDAY", "NEXT_BIRTHDAY");

    /**
     * NS-SH03-001: the age basis the tier's active product configuration states (its {@code ageBasis} rule), the same
     * one entry-age eligibility uses; else the age basis of the product's approved rating basis (D02) in force on
     * {@code day}; LAST_BIRTHDAY when neither states one. Rate bands are read on this basis.
     */
    @Transactional(readOnly = true)
    public String ageBasis(CoverTier tier, LocalDate day) {
        if (tier == null || tier.getId() == null) {
            return "LAST_BIRTHDAY";
        }
        String configured = configuredAgeBasis(tier);
        if (configured != null) {
            return configured;
        }
        return ratingBasis.basisFor(tier.getProduct().getName(), day).map(RatingBasisService.Basis::ageBasis)
                .filter(AGE_BASES::contains).orElse("LAST_BIRTHDAY");
    }

    @Transactional(readOnly = true)
    public String ageBasis(CoverTier tier) {
        return ageBasis(tier, com.nsure.common.BusinessTime.today());
    }

    private String configuredAgeBasis(CoverTier tier) {
        List<String> rules = em.createQuery("select c.rules from ProductConfiguration c where c.publishedTierId = :id"
                        + " and c.status = :active order by c.id desc", String.class)
                .setParameter("id", tier.getId()).setParameter("active", "Active").setMaxResults(1).getResultList();
        if (rules.isEmpty() || rules.get(0) == null || rules.get(0).isBlank()) {
            return null;
        }
        try {
            String basis = JSON.readTree(rules.get(0)).path("ageBasis").asText("").trim().toUpperCase(Locale.ROOT);
            return AGE_BASES.contains(basis) ? basis : null;
        } catch (com.fasterxml.jackson.core.JsonProcessingException unreadable) {
            return null;
        }
    }

    /** The label a quote states for the basis, e.g. AGE_LAST_BIRTHDAY. */
    public String ageBasisLabel(CoverTier tier) {
        return "AGE_" + ageBasis(tier);
    }

    /** D02: the product's approved rating basis in force on {@code day}, if it has one. */
    public Optional<RatingBasisService.Basis> ratingBasis(CoverTier tier, LocalDate day) {
        return tier == null ? Optional.empty() : ratingBasis.basisFor(tier.getProduct().getName(), day);
    }

    @Transactional(readOnly = true)
    public List<RateTableViews.Summary> list() {
        List<RateTableViews.Summary> rows = new ArrayList<>();
        for (RateTable table : tables()) {
            Optional<RateTableVersion> current = currentVersion(table);
            List<RateTableItem> items = current.map(this::items).orElse(List.of());
            rows.add(new RateTableViews.Summary(
                    table.getRef(), table.getTitle(), table.getProduct().getName(),
                    blank(table.getProduct().getProductType()), table.getTier().getName(),
                    table.getTier().getCoverAmount(), blank(table.getProduct().getCoverUnit()), table.isActive(),
                    current.map(v -> "v" + v.getVersionNo()).orElse(""),
                    current.map(v -> v.getValidFrom().toString()).orElse(""),
                    items.size(),
                    items.stream().map(i -> i.getLifeType().getRelationshipName()).distinct().toList(),
                    fromPrice(items), table.getCurrency(),
                    versions(table).stream().findFirst().map(RateTableVersion::getStatus).orElse("")));
        }
        return rows;
    }

    @Transactional(readOnly = true)
    public RateTableViews.Detail detail(String ref, Integer versionNo) {
        RateTable table = table(ref);
        List<RateTableVersion> versions = versions(table);
        RateTableVersion shown = versionNo == null
                ? currentVersion(table).orElse(null)
                : versions.stream().filter(v -> v.getVersionNo() == versionNo).findFirst()
                        .orElseThrow(() -> new NotFoundException("Version v" + versionNo + " of " + ref + " not found"));
        return detail(table, versions, shown);
    }

    /**
     * Saves the editor's grid. Only a genuine price or band change cuts a new version (spec 03 section 6.1);
     * the current version is closed, never edited.
     */
    @Transactional
    public RateTableViews.Detail saveGrid(String ref, RateTableViews.GridSave body) {
        return saveDraft(ref, body, "MANUAL");
    }

    /**
     * Spec 11 E-13: a live version is never edited in place. Saving writes the table's DRAFT (cut from the live
     * version if there is none yet); a DRAFT is mutable until it is submitted. The live price changes only when an
     * approved version is published.
     */
    @Transactional
    public RateTableViews.Detail saveDraft(String ref, RateTableViews.GridSave body, String source) {
        RateTable table = table(ref);
        RateTableVersion published = currentVersion(table).orElse(null);
        RateTableVersion draft = openDraft(table).orElse(null);
        RateTableVersion base = draft != null ? draft : published;
        if (body.baseVersion() != null && base != null && body.baseVersion() != base.getVersionNo()) {
            throw new ConflictException(table.getTitle() + " changed to v" + base.getVersionNo()
                    + " while you were editing v" + body.baseVersion() + ". Reload to see the latest rates.");
        }
        List<LifeAssuredRule> rules = rules(table.getTier());
        List<Row> rows = validate(table, rules, body.rows() == null ? List.of() : body.rows());
        List<RateTableItem> live = published == null ? List.of() : items(published);
        if (draft == null && published != null && signature(live).equals(signature(rows))) {
            return detail(table, versions(table), published);
        }
        inFlight(table).ifPresent(pending -> {
            throw new ConflictException(pending.getLabel() + " is " + pending.getStatus().toLowerCase().replace('_', ' ')
                    + ". Reject or cancel it before starting another change.");
        });
        LocalDate today = com.nsure.common.BusinessTime.today();
        int next = versions(table).stream().mapToInt(RateTableVersion::getVersionNo).max().orElse(0) + 1;
        RateTableVersion version;
        if (draft == null) {
            version = new RateTableVersion(table, next, today, username(), changeSummary(published, live, next, rows));
            version.touch();
            version.source(source);
            em.persist(version);
        } else {
            version = draft;
            em.createQuery("delete from RateTableItem i where i.version = :version")
                    .setParameter("version", version).executeUpdate();
            version.edited(changeSummary(published, live, version.getVersionNo(), rows), username());
            version.source(source);
        }
        Map<String, Integer> order = new HashMap<>();
        for (LifeAssuredRule rule : rules) {
            order.put(rule.getRelationship().getRelationshipName(), rule.getDisplayOrder());
        }
        rows.sort(Comparator.comparing((Row r) -> order.getOrDefault(r.lifeType().getRelationshipName(), 99))
                .thenComparingInt(Row::ageFrom));
        int position = 0;
        for (Row row : rows) {
            em.persist(new RateTableItem(version, row.lifeType(), row.ageFrom(), row.ageTo(),
                    row.cover(), row.premium(), ++position));
        }
        em.flush();
        return detail(table, versions(table), version);
    }

    /**
     * Prices every covered life on a rate-table-priced plan (spec 03 sections 4.2-4.3) from the current version,
     * after checking the lives against the plan's life assured rules (R-7): relationship allowed, age in range,
     * at most max_count of each. Empty when the plan has no active rate table, so the caller falls back to the
     * tier's flat premium (R-13). Every problem is reported at once, like a rejected rate grid.
     */
    @Transactional(readOnly = true)
    public Optional<PolicyPrice> pricePolicy(CoverTier tier, List<LifeToPrice> lives, LocalDate onDate) {
        Optional<RateTableVersion> version = activeTable(tier).flatMap(this::currentVersion);
        if (version.isEmpty()) {
            return Optional.empty();
        }
        return priceWith(tier, lives, onDate, version);
    }

    /**
     * Prices against the version a quote was given (NS-SH03-005): a replay under the original version must reproduce
     * the amount, whatever is published now. Empty when no version of the tier's tables has that label.
     */
    @Transactional(readOnly = true)
    public Optional<PolicyPrice> priceAtVersion(CoverTier tier, List<LifeToPrice> lives, LocalDate onDate,
            String versionLabel) {
        Optional<RateTableVersion> version = em.createQuery("select v from RateTableVersion v join fetch v.rateTable t"
                        + " where t.tier.id = :tier order by v.versionNo desc", RateTableVersion.class)
                .setParameter("tier", tier.getId())
                .getResultStream()
                .filter(v -> v.getLabel().equals(versionLabel))
                .findFirst();
        if (version.isEmpty()) {
            return Optional.empty();
        }
        return priceWith(tier, lives, onDate, version);
    }

    /**
     * Prices against one given version. The impact preview (spec 11 E-21) uses this same function against a draft,
     * so the preview can never drift from the price it predicts.
     */
    Optional<PolicyPrice> priceWith(CoverTier tier, List<LifeToPrice> lives, LocalDate onDate,
            Optional<RateTableVersion> version) {
        String plan = tier.getName();
        LocalDate today = onDate == null ? com.nsure.common.BusinessTime.today() : onDate;
        Map<String, LifeAssuredRule> rules = new LinkedHashMap<>();
        rules(tier).forEach(rule -> rules.put(rule.getRelationship().getRelationshipName(), rule));
        List<RateTableItem> rows = items(version.get());
        String basis = ageBasis(tier, today);
        // D02: gender, tobacco use and occupation class multiply the main insured's band rate when the product's
        // approved rating basis prices them; other lives are priced on the band alone.
        Optional<RatingBasisService.Basis> factors = ratingBasis.basisFor(tier.getProduct().getName(), today)
                .filter(RatingBasisService.Basis::hasFactors);
        List<String> errors = new ArrayList<>();
        Map<String, Integer> counts = new LinkedHashMap<>();
        List<PricedLife> lines = new ArrayList<>();
        for (LifeToPrice life : lives) {
            String relationship = life.relationship() == null ? "" : life.relationship().trim();
            String who = life.fullName() == null || life.fullName().isBlank()
                    ? relationship : life.fullName().trim() + " (" + relationship + ")";
            LifeAssuredRule rule = rules.get(relationship);
            if (rule == null) {
                errors.add("'" + relationship + "' is not covered on the " + plan + " plan. Allowed: "
                        + String.join(", ", rules.keySet()));
                continue;
            }
            counts.merge(relationship, 1, Integer::sum);
            if (life.fullName() == null || life.fullName().isBlank()) {
                errors.add("A name is required for each " + relationship + " life.");
            }
            if (life.dateOfBirth() == null) {
                errors.add("Date of birth is required to calculate the premium for " + who + ".");
                continue;
            }
            if (life.dateOfBirth().isAfter(today)) {
                errors.add(who + ": date of birth cannot be in the future.");
                continue;
            }
            // NS-SH03-001: the product's configured age basis, never an assumed one.
            int age = com.nsure.portfolio.ProductRules.age(basis, life.dateOfBirth(), today);
            if ((rule.getMinAge() != null && age < rule.getMinAge()) || (rule.getMaxAge() != null && age > rule.getMaxAge())) {
                errors.add(who + " is " + age + "; the " + plan + " plan covers " + relationship + " lives aged "
                        + ageRange(rule) + ".");
                continue;
            }
            // R-14 / R-15: inclusive bands, matched on the relationship itself rather than its name.
            Long typeId = rule.getRelationship().getId();
            Optional<RateTableItem> row = rows.stream()
                    .filter(item -> item.getLifeType().getId().equals(typeId))
                    .filter(item -> item.getAgeFrom() <= age && age <= item.getAgeTo())
                    .findFirst();
            if (row.isEmpty()) {
                errors.add("No premium available for " + relationship + " aged " + age + " on the " + plan + " plan.");
                continue;
            }
            BigDecimal band = row.get().getMonthlyPremium();
            BigDecimal premium = band;
            String rating = null;
            if (factors.isPresent() && rule.getRelationship().isSelfRelationship()) {
                try {
                    RatingBasisService.Applied applied = ratingBasis.apply(factors.get(), life.profile(), band);
                    premium = applied.premium();
                    rating = applied.text();
                } catch (IllegalArgumentException unrated) {
                    errors.add(who + ": " + unrated.getMessage());
                    continue;
                }
            }
            lines.add(new PricedLife(rule.getRelationship(), life.fullName().trim(), life.dateOfBirth(), age,
                    row.get().getCoverAmount(), premium, band, rating));
        }
        counts.forEach((relationship, count) -> {
            int max = rules.get(relationship).getMaxCount();
            if (count > max) {
                errors.add("The " + plan + " plan covers at most " + max + " " + relationship
                        + (max == 1 ? " life" : " lives") + "; " + count + " were added.");
            }
        });
        if (!errors.isEmpty()) {
            List<String> shown = errors.size() > MAX_ERRORS ? errors.subList(0, MAX_ERRORS) : errors;
            String more = errors.size() > MAX_ERRORS ? "\n…and " + (errors.size() - MAX_ERRORS) + " more." : "";
            throw new IllegalArgumentException(String.join("\n", shown) + more);
        }
        BigDecimal total = lines.stream().map(PricedLife::monthlyPremium)
                .reduce(BigDecimal.ZERO, BigDecimal::add).setScale(2, RoundingMode.HALF_UP);
        return Optional.of(new PolicyPrice(version.get().getLabel(), lines, total,
                factors.map(RatingBasisService.Basis::versionLabel).orElse(null), basis));
    }

    /** Each tier's life assured rules, keyed by tier id: who its "add a life" screen may offer (R-7). */
    @Transactional(readOnly = true)
    public Map<Long, List<RateTableViews.LifeRule>> lifeRules() {
        Map<Long, List<RateTableViews.LifeRule>> byTier = new HashMap<>();
        for (LifeAssuredRule rule : em.createQuery(
                "select r from LifeAssuredRule r join fetch r.relationship order by r.displayOrder, r.id",
                LifeAssuredRule.class).getResultList()) {
            byTier.computeIfAbsent(rule.getTier().getId(), id -> new ArrayList<>()).add(new RateTableViews.LifeRule(
                    rule.getRelationship().getRelationshipName(), rule.getMinAge(), rule.getMaxAge(), rule.getMaxCount()));
        }
        return byTier;
    }

    /** One plan's life assured rules (R-7): each relationship it covers, its entry ages and how many may be covered. */
    @Transactional(readOnly = true)
    public List<RateTableViews.LifeRule> lifeRules(CoverTier tier) {
        return rules(tier).stream().map(rule -> new RateTableViews.LifeRule(rule.getRelationship().getRelationshipName(),
                rule.getMinAge(), rule.getMaxAge(), rule.getMaxCount())).toList();
    }

    /**
     * A life to price: its relationship to the main insured (a Relationship Type name), name, birth date and, for the
     * main insured, the rating details (gender, tobacco use, occupation) a factor-rated product needs.
     */
    public record LifeToPrice(String relationship, String fullName, LocalDate dateOfBirth, RatingProfile profile) {

        public LifeToPrice(String relationship, String fullName, LocalDate dateOfBirth) {
            this(relationship, fullName, dateOfBirth, null);
        }
    }

    /**
     * One rated life (spec 03 section 4.3 lines[]); maps 1:1 onto a Policy Life Cover row (R-16). {@code bandPremium}
     * is the age-band rate before rating factors; {@code rating} says which factors applied (null when none did).
     */
    public record PricedLife(RelationshipType relationship, String fullName, LocalDate dateOfBirth, int age,
                             BigDecimal coverAmount, BigDecimal monthlyPremium, BigDecimal bandPremium, String rating) {

        public PricedLife(RelationshipType relationship, String fullName, LocalDate dateOfBirth, int age,
                BigDecimal coverAmount, BigDecimal monthlyPremium) {
            this(relationship, fullName, dateOfBirth, age, coverAmount, monthlyPremium, monthlyPremium, null);
        }
    }

    /**
     * A rate-table price: the version stamped on the record, a line per life and their monthly total, the rating basis
     * whose factors applied (null when none) and the age basis the bands were read on.
     */
    public record PolicyPrice(String rateTableVersion, List<PricedLife> lines, BigDecimal monthlyTotal,
            String ratingBasis, String ageBasis) {

        public PolicyPrice(String rateTableVersion, List<PricedLife> lines, BigDecimal monthlyTotal) {
            this(rateTableVersion, lines, monthlyTotal, null, "LAST_BIRTHDAY");
        }
    }

    private static String ageRange(LifeAssuredRule rule) {
        if (rule.getMinAge() != null && rule.getMaxAge() != null) {
            return range(rule.getMinAge(), rule.getMaxAge());
        }
        return rule.getMinAge() != null ? rule.getMinAge() + " and over" : "up to " + rule.getMaxAge();
    }

    /**
     * "From" prices for plan cards (spec 03 section 4.4): per rate-table-priced tier, the cheapest Main Insured
     * rate, or the cheapest of all rows when the table has no Main Insured rows. Keyed by tier id.
     */
    @Transactional(readOnly = true)
    public Map<Long, Priced> pricedTiers() {
        Map<Long, Priced> priced = new HashMap<>();
        for (RateTable table : tables()) {
            if (!table.isActive()) {
                continue;
            }
            currentVersion(table).ifPresent(version -> {
                BigDecimal from = fromPrice(items(version));
                if (from != null) {
                    priced.put(table.getTier().getId(), new Priced(table.getRef(), version.getLabel(), from));
                }
            });
        }
        return priced;
    }

    /** A tier priced from a rate table: its table, current version and "from" premium. */
    public record Priced(String rateTable, String version, BigDecimal fromPremium) {
    }

    RateTableViews.Detail detail(RateTable table, List<RateTableVersion> versions, RateTableVersion shown) {
        List<LifeAssuredRule> rules = rules(table.getTier());
        RateTableVersion current = versions.stream()
                .filter(v -> RateTableVersion.PUBLISHED.equals(v.getStatus()))
                .max(Comparator.comparingInt(RateTableVersion::getVersionNo)).orElse(null);
        List<RateTableViews.VersionSummary> history = new ArrayList<>();
        LocalDate today = com.nsure.common.BusinessTime.today();
        int noticeDays = ledger.noticeDays();
        for (RateTableVersion version : versions) {
            List<RateTableItem> rows = items(version);
            boolean reRate = (current != null && current != version) || version.getNoticeId() != null;
            String hash = RateNoticeLedger.contentHash(rows);
            Optional<RateNotice> notice = reRate ? ledger.notice(version, hash) : Optional.empty();
            Optional<RateNoticeException> exception = reRate ? ledger.liveException(version, hash)
                    .or(() -> ledger.exceptions(version).stream().filter(e -> e.getContentHash().equals(hash)).findFirst())
                    : Optional.empty();
            boolean open = version.isEditable() || RateTableVersion.PENDING_APPROVAL.equals(version.getStatus());
            LocalDate earliest = open ? ledger.earliestEffective(reRate, notice,
                    exception.filter(e -> RateNoticeException.APPROVED.equals(e.getStatus())).isPresent(), today) : null;
            RateNoticeLedger.Actions actions = ledger.actions(version, rows, reRate, open ? gaps(rows, rules) : List.of());
            history.add(new RateTableViews.VersionSummary(
                    version.getVersionNo(), version.getLabel(), version.getValidFrom().toString(),
                    version.getValidTo() == null ? "" : version.getValidTo().toString(),
                    version.getSource(), blank(version.getCreatedBy()), blank(version.getChangeSummary()),
                    rows.size(), version == current, version.getStatus(),
                    version.getEffectiveFrom() == null ? "" : version.getEffectiveFrom().toString(),
                    blank(version.getSubmittedBy()), blank(version.getApprovedBy()),
                    blank(version.getRejectionReason()), blank(version.getOverrideReason()),
                    version.getUpdatedAt() == null ? "" : version.getUpdatedAt().toString(),
                    wallClock(version.getCreatedAt()), wallClock(version.getContentAt()), reRate, noticeDays,
                    notice.map(n -> new RateTableViews.Notice(n.getId(), n.getEvidenceRef(), n.getChannel(),
                            n.getIssuedOn().toString(), n.getRecordedBy(), wallClock(n.getRecordedAt()))).orElse(null),
                    exception.map(e -> new RateTableViews.NoticeExceptionView(e.getId(), e.getStatus(), e.getReason(),
                            e.getRequestedBy(), wallClock(e.getRequestedAt()), blank(e.getDecidedBy()),
                            wallClock(e.getDecidedAt()), blank(e.getDecisionNote()))).orElse(null),
                    earliest == null ? "" : earliest.toString(), actions.permitted(), actions.blocked()));
        }
        return new RateTableViews.Detail(
                table.getRef(), table.getTitle(), table.getProduct().getName(),
                blank(table.getProduct().getProductType()), table.getTier().getName(),
                table.getTier().getCoverAmount(), blank(table.getProduct().getCoverUnit()),
                table.getTier().getPremium(), table.isActive(),
                rules.stream().map(rule -> new RateTableViews.LifeRule(
                        rule.getRelationship().getRelationshipName(), rule.getMinAge(), rule.getMaxAge(),
                        rule.getMaxCount())).toList(),
                shown == null ? null : grid(shown, rules, shown == current),
                history, table.getCurrency(), table.getCoverBasis(), blank(table.getCreatedBy()));
    }

    private static String wallClock(java.time.LocalDateTime serverClock) {
        return serverClock == null ? "" : com.nsure.common.BusinessTime.toLocal(serverClock).withNano(0).toString();
    }

    private RateTableViews.Grid grid(RateTableVersion version, List<LifeAssuredRule> rules, boolean current) {
        List<RateTableItem> items = items(version);
        Set<String> lifeTypes = new LinkedHashSet<>();
        rules.forEach(rule -> lifeTypes.add(rule.getRelationship().getRelationshipName()));
        items.forEach(item -> lifeTypes.add(item.getLifeType().getRelationshipName()));
        Map<String, BigDecimal> cover = new LinkedHashMap<>();
        TreeMap<String, Map<String, BigDecimal>> bands = new TreeMap<>();
        Map<String, int[]> bandAges = new HashMap<>();
        for (RateTableItem item : items) {
            String lifeType = item.getLifeType().getRelationshipName();
            cover.putIfAbsent(lifeType, item.getCoverAmount());
            String key = String.format("%04d-%04d", item.getAgeFrom(), item.getAgeTo());
            bandAges.put(key, new int[] {item.getAgeFrom(), item.getAgeTo()});
            bands.computeIfAbsent(key, k -> new LinkedHashMap<>()).put(lifeType, item.getMonthlyPremium());
        }
        List<RateTableViews.Band> rows = bands.entrySet().stream()
                .map(e -> new RateTableViews.Band(bandAges.get(e.getKey())[0], bandAges.get(e.getKey())[1], e.getValue()))
                .toList();
        return new RateTableViews.Grid(version.getVersionNo(), version.getLabel(), current,
                List.copyOf(lifeTypes), cover, rows, java.util.stream.Stream.concat(
                        gaps(items, rules).stream(), warnings(items).stream()).toList());
    }

    /** Ages a life type's rule allows that no band prices; they would fail at quote time (spec 03 section 5 note). */
    List<String> gaps(List<RateTableItem> items, List<LifeAssuredRule> rules) {
        List<String> issues = new ArrayList<>();
        for (LifeAssuredRule rule : rules) {
            String lifeType = rule.getRelationship().getRelationshipName();
            List<int[]> bands = items.stream()
                    .filter(item -> item.getLifeType().getRelationshipName().equals(lifeType))
                    .map(item -> new int[] {item.getAgeFrom(), item.getAgeTo()})
                    .sorted(Comparator.comparingInt(b -> b[0]))
                    .toList();
            if (bands.isEmpty()) {
                issues.add(lifeType + ": no rates, so this life cannot be priced on the plan.");
                continue;
            }
            int from = rule.getMinAge() == null ? bands.get(0)[0] : rule.getMinAge();
            int to = rule.getMaxAge() == null ? bands.get(bands.size() - 1)[1] : rule.getMaxAge();
            int next = from;
            for (int[] band : bands) {
                if (band[0] > next && next <= to) {
                    issues.add(lifeType + ": no band covers ages " + range(next, Math.min(band[0] - 1, to)) + ".");
                }
                next = Math.max(next, band[1] + 1);
            }
            if (next <= to) {
                issues.add(lifeType + ": no band covers ages " + range(next, to) + ".");
            }
        }
        return issues;
    }

    /**
     * Spec 11 V10 (cover consistency) and V11 (monotonicity): warnings only, never errors — a banded cover structure or
     * a deliberately flat young-age curve are legitimate. The system flags; the Actuary decides (E-23).
     */
    List<String> warnings(List<RateTableItem> items) {
        List<String> warnings = new ArrayList<>();
        Map<String, List<RateTableItem>> byType = new LinkedHashMap<>();
        items.forEach(item -> byType.computeIfAbsent(item.getLifeType().getRelationshipName(), k -> new ArrayList<>())
                .add(item));
        byType.forEach((lifeType, rows) -> {
            Set<String> covers = new java.util.TreeSet<>();
            rows.forEach(row -> covers.add(pula(row.getCoverAmount())));
            if (covers.size() > 1) {
                warnings.add("Warning: " + lifeType + " has rows with differing cover amounts (" + String.join(", ", covers)
                        + "). Confirm this is intended.");
            }
            List<RateTableItem> sorted = rows.stream().sorted(Comparator.comparingInt(RateTableItem::getAgeFrom)).toList();
            for (int i = 1; i < sorted.size(); i++) {
                RateTableItem before = sorted.get(i - 1);
                RateTableItem after = sorted.get(i);
                if (after.getMonthlyPremium().compareTo(before.getMonthlyPremium()) < 0) {
                    warnings.add("Warning: " + lifeType + ": premium falls from " + pula(before.getMonthlyPremium())
                            + " to " + pula(after.getMonthlyPremium()) + " between bands "
                            + range(before.getAgeFrom(), before.getAgeTo()) + " and "
                            + range(after.getAgeFrom(), after.getAgeTo()) + ".");
                }
            }
        });
        return warnings;
    }

    /** Rules V3-V8 (spec 03 section 5) plus a positive cover amount. Collects every error before refusing. */
    List<Row> validate(RateTable table, List<LifeAssuredRule> rules, List<RateTableViews.RowInput> input) {
        String plan = table.getTier().getName();
        if (rules.isEmpty()) {
            throw new IllegalArgumentException("Plan '" + plan
                    + "' has no Life Assured Rules. Add them to the plan on the Products page first.");
        }
        if (input.isEmpty()) {
            throw new IllegalArgumentException("A rate table needs at least one rate row.");
        }
        Map<String, RelationshipType> allowed = new LinkedHashMap<>();
        rules.forEach(rule -> allowed.put(rule.getRelationship().getRelationshipName(), rule.getRelationship()));
        List<String> errors = new ArrayList<>();
        List<Row> rows = new ArrayList<>();
        for (int i = 0; i < input.size(); i++) {
            RateTableViews.RowInput in = input.get(i);
            String label = "Row " + (i + 1) + ": ";
            String lifeType = in.lifeType() == null ? "" : in.lifeType().trim();
            RelationshipType type = allowed.get(lifeType);
            if (type == null) {
                errors.add(label + "'" + lifeType + "' is not in the Life Assured Rules of plan '" + plan
                        + "'. Allowed: " + String.join(", ", allowed.keySet()));
            }
            if (in.ageFrom() == null || in.ageTo() == null || in.ageFrom() > in.ageTo()) {
                errors.add(label + "'Age From' must be less than or equal to 'Age To'");
            } else if (in.ageFrom() < 0) {
                errors.add(label + "age cannot be negative");
            }
            if (in.monthlyPremium() == null || in.monthlyPremium().signum() <= 0) {
                errors.add(label + "premium must be greater than 0");
            } else if (in.monthlyPremium().stripTrailingZeros().scale() > 2
                    || in.monthlyPremium().compareTo(MAX_PREMIUM) > 0) {
                errors.add(label + "premium must be an amount with at most two decimals, up to " + MAX_PREMIUM.toPlainString());
            }
            if (in.coverAmount() == null || in.coverAmount().signum() <= 0) {
                errors.add(label + "cover amount must be greater than 0");
            } else if (in.coverAmount().stripTrailingZeros().scale() > 2 || in.coverAmount().compareTo(MAX_COVER) > 0) {
                errors.add(label + "cover amount must be an amount with at most two decimals, up to " + MAX_COVER.toPlainString());
            }
            if (type != null && in.ageFrom() != null && in.ageTo() != null && in.monthlyPremium() != null
                    && in.coverAmount() != null) {
                rows.add(new Row(type, in.ageFrom(), in.ageTo(), money(in.coverAmount()), money(in.monthlyPremium())));
            }
        }
        Map<String, List<Row>> byType = rows.stream()
                .collect(Collectors.groupingBy(r -> r.lifeType().getRelationshipName(), LinkedHashMap::new, Collectors.toList()));
        byType.forEach((lifeType, list) -> {
            List<Row> sorted = list.stream().sorted(Comparator.comparingInt(Row::ageFrom)).toList();
            for (int i = 1; i < sorted.size(); i++) {
                Row a = sorted.get(i - 1);
                Row b = sorted.get(i);
                if (b.ageFrom() <= a.ageTo()) {
                    errors.add(lifeType + ": age band " + range(b.ageFrom(), b.ageTo()) + " overlaps with "
                            + range(a.ageFrom(), a.ageTo()));
                }
            }
        });
        if (!errors.isEmpty()) {
            List<String> shown = errors.size() > MAX_ERRORS ? errors.subList(0, MAX_ERRORS) : errors;
            String more = errors.size() > MAX_ERRORS ? "\n…and " + (errors.size() - MAX_ERRORS) + " more." : "";
            throw new IllegalArgumentException(String.join("\n", shown) + more);
        }
        return rows;
    }

    /** The human-readable rate diff (R-20), e.g. "Main Insured 40–44 premium: P12.95 → P13.40". */
    private String changeSummary(RateTableVersion current, List<RateTableItem> before, int next, List<Row> after) {
        List<String> lines = new ArrayList<>();
        lines.add(current == null ? "Version v" + next : "Version v" + current.getVersionNo() + " → v" + next);
        Map<String, Row> old = new LinkedHashMap<>();
        for (RateTableItem item : before) {
            old.put(key(item.getLifeType().getRelationshipName(), item.getAgeFrom(), item.getAgeTo()),
                    new Row(item.getLifeType(), item.getAgeFrom(), item.getAgeTo(),
                            money(item.getCoverAmount()), money(item.getMonthlyPremium())));
        }
        Map<String, Row> fresh = new LinkedHashMap<>();
        after.forEach(row -> fresh.put(key(row.lifeType().getRelationshipName(), row.ageFrom(), row.ageTo()), row));
        fresh.forEach((key, row) -> {
            Row was = old.get(key);
            String band = row.lifeType().getRelationshipName() + " " + range(row.ageFrom(), row.ageTo());
            if (was == null) {
                lines.add("Added " + band + ": cover " + pula(row.cover()) + ", " + pula(row.premium()));
                return;
            }
            if (was.premium().compareTo(row.premium()) != 0) {
                lines.add(band + " premium: " + pula(was.premium()) + " → " + pula(row.premium()));
            }
            if (was.cover().compareTo(row.cover()) != 0) {
                lines.add(band + " cover: " + pula(was.cover()) + " → " + pula(row.cover()));
            }
        });
        old.forEach((key, row) -> {
            if (!fresh.containsKey(key)) {
                lines.add("Removed " + row.lifeType().getRelationshipName() + " " + range(row.ageFrom(), row.ageTo()));
            }
        });
        String summary = String.join("\n", lines);
        return summary.length() > 4000 ? summary.substring(0, 3990) + "\n…" : summary;
    }

    private static Set<String> signature(List<?> rows) {
        Set<String> signature = new java.util.TreeSet<>();
        for (Object row : rows) {
            if (row instanceof RateTableItem item) {
                signature.add(key(item.getLifeType().getRelationshipName(), item.getAgeFrom(), item.getAgeTo())
                        + "|" + money(item.getCoverAmount()) + "|" + money(item.getMonthlyPremium()));
            } else if (row instanceof Row r) {
                signature.add(key(r.lifeType().getRelationshipName(), r.ageFrom(), r.ageTo())
                        + "|" + r.cover() + "|" + r.premium());
            }
        }
        return signature;
    }

    private static BigDecimal fromPrice(List<RateTableItem> items) {
        List<RateTableItem> main = items.stream().filter(item -> item.getLifeType().isSelfRelationship()).toList();
        return (main.isEmpty() ? items : main).stream()
                .map(RateTableItem::getMonthlyPremium)
                .min(Comparator.naturalOrder())
                .orElse(null);
    }

    private List<RateTable> tables() {
        return em.createQuery(
                "select t from RateTable t join fetch t.product join fetch t.tier order by t.ref", RateTable.class)
                .getResultList();
    }

    RateTable table(String ref) {
        return em.createQuery(
                        "select t from RateTable t join fetch t.product join fetch t.tier where t.ref = :ref", RateTable.class)
                .setParameter("ref", ref)
                .getResultStream()
                .findFirst()
                .orElseThrow(() -> new NotFoundException("Rate table " + ref + " not found"));
    }

    /** NS-09: the one table of a plan, active or not (a plan has at most one; uk_ins_rate_table_tier). */
    Optional<RateTable> tableOf(CoverTier tier) {
        return em.createQuery("select t from RateTable t where t.tier.id = :tier", RateTable.class)
                .setParameter("tier", tier.getId()).getResultStream().findFirst();
    }

    /** NS-09: the next free RT-nnnnn reference. */
    String nextRef() {
        int max = 0;
        for (String ref : em.createQuery("select t.ref from RateTable t", String.class).getResultList()) {
            if (ref != null && ref.matches("RT-[0-9]{1,9}")) {
                max = Math.max(max, Integer.parseInt(ref.substring(3)));
            }
        }
        return String.format("RT-%05d", max + 1);
    }

    private Optional<RateTable> activeTable(CoverTier tier) {
        return em.createQuery(
                        "select t from RateTable t where t.tier.id = :tier and t.active = true order by t.id", RateTable.class)
                .setParameter("tier", tier.getId())
                .getResultStream()
                .findFirst();
    }

    List<RateTableVersion> versions(RateTable table) {
        return em.createQuery(
                        "select v from RateTableVersion v where v.rateTable = :table order by v.versionNo desc",
                        RateTableVersion.class)
                .setParameter("table", table)
                .getResultList();
    }

    /** The live version: the one PUBLISHED version that quotes use (spec 11 E-14). */
    Optional<RateTableVersion> currentVersion(RateTable table) {
        return versions(table).stream().filter(v -> RateTableVersion.PUBLISHED.equals(v.getStatus())).findFirst();
    }

    /** The version being edited: a DRAFT, or a REJECTED one returned to its author. */
    Optional<RateTableVersion> openDraft(RateTable table) {
        return versions(table).stream().filter(RateTableVersion::isEditable).findFirst();
    }

    /** A version submitted or approved but not yet live. */
    Optional<RateTableVersion> inFlight(RateTable table) {
        return versions(table).stream()
                .filter(v -> RateTableVersion.PENDING_APPROVAL.equals(v.getStatus())
                        || RateTableVersion.SCHEDULED.equals(v.getStatus()))
                .findFirst();
    }

    List<RateTableItem> items(RateTableVersion version) {
        return em.createQuery(
                        "select i from RateTableItem i join fetch i.lifeType where i.version = :version"
                                + " order by i.displayOrder, i.id", RateTableItem.class)
                .setParameter("version", version)
                .getResultList();
    }

    List<LifeAssuredRule> rules(CoverTier tier) {
        return em.createQuery(
                        "select r from LifeAssuredRule r join fetch r.relationship where r.tier.id = :tier"
                                + " order by r.displayOrder, r.id", LifeAssuredRule.class)
                .setParameter("tier", tier.getId())
                .getResultList();
    }

    private static String username() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth == null ? "system" : auth.getName();
    }

    private static String key(String lifeType, int from, int to) {
        return lifeType + "|" + from + "|" + to;
    }

    private static String range(int from, int to) {
        return from + "–" + to;
    }

    private static BigDecimal money(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP);
    }

    private static String pula(BigDecimal value) {
        NumberFormat format = NumberFormat.getNumberInstance(Locale.ENGLISH);
        format.setMinimumFractionDigits(value.stripTrailingZeros().scale() > 0 ? 2 : 0);
        format.setMaximumFractionDigits(2);
        return "P" + format.format(value);
    }

    private static String blank(String value) {
        return Objects.requireNonNullElse(value, "");
    }

    record Row(RelationshipType lifeType, int ageFrom, int ageTo, BigDecimal cover, BigDecimal premium) {
    }
}
