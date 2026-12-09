package com.nsure.portfolio;

import com.nsure.audit.evidence.EvidenceChain;
import com.nsure.common.Money;
import com.nsure.rating.RateTable;
import com.nsure.rating.RateTableItem;
import com.nsure.rating.RateTableVersion;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Nsure 02 (NS-02): a plan's saleable terms change only as an explicit, reviewed revision.
 *
 * <p>Releasing CFG-007 onto Family Funeral Bronze silently changed the plan's cover from BWP 25,000 to BWP 300,000
 * while it stayed priced from RT-00001, rated for 25,000. Now a release compares what it proposes with the plan's
 * terms on sale (its baseline), a rate table must be priced for the cover the configuration offers (the main
 * insured's cover in its published version), any change to an existing plan needs an impact review by someone who did
 * not make the configuration, and each release records the plan revision it puts on sale. Issued policies keep the
 * cover, premium and terms they were sold with; nothing here changes them.
 */
@Service
public class PlanChangeControl {

    static final String ACTIVE = "ACTIVE";
    static final String VOID = "VOID";

    /** A plan's saleable terms: cover, premium and frequency, and the rate table version it is priced from. */
    public record Terms(int cover, int premium, String frequency, String rateTable, String rateVersion,
            List<BigDecimal> coverBasis) {
    }

    /** The impact review that allows one change to an existing plan, for one content version of a configuration. */
    public record Review(long id, int versionNo, String changeHash, String summary, long issuedPolicies, String note,
            String reviewedBy, LocalDateTime reviewedAt) {
    }

    /**
     * What a release would do to the plan it targets: the terms on sale now (null for a new plan), the terms
     * proposed, the differences, how many issued policies the plan has (they keep their terms), and whether an impact
     * review is needed and recorded for exactly this change.
     */
    public record PlanChange(String product, String plan, boolean existingPlan, Integer baselineRevision, Terms active,
            Terms proposed, List<String> changes, long issuedPolicies, String changeHash, boolean requiresReview,
            boolean reviewed, Review review) {
    }

    /** The terms on sale a release is compared with, and the plan revision they are (null when never recorded). */
    public record Baseline(Integer revision, Terms terms) {
    }

    private final EntityManager em;
    private final JdbcTemplate jdbc;
    private final EvidenceChain evidence;

    public PlanChangeControl(EntityManager em, JdbcTemplate jdbc, EvidenceChain evidence) {
        this.em = em;
        this.jdbc = jdbc;
        this.evidence = evidence;
    }

    // ── terms ────────────────────────────────────────────────────────────────────────────────────

    /**
     * The terms a release is compared with: the plan as it is on sale, unless this very configuration version put
     * those terms on sale, in which case the revision it replaced (so an active configuration still shows the change
     * it made, and its manifest stays as approved).
     */
    Optional<Baseline> baseline(CoverTier tier, String configRef, int configVersion) {
        if (tier == null) {
            return Optional.empty();
        }
        List<Object[]> revisions = jdbc.query("select revision_no, cover_amount, premium, premium_frequency,"
                + " rate_table_ref, rate_version, config_ref, config_version from prod_plan_revision where tier_id = ?"
                + " order by revision_no desc", (rs, n) -> new Object[] {rs.getInt(1), rs.getInt(2), rs.getInt(3),
                        rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7),
                        rs.getObject(8) == null ? null : rs.getInt(8)}, tier.getId());
        if (!revisions.isEmpty() && configRef != null && configRef.equals(revisions.get(0)[6])
                && Objects.equals(configVersion, revisions.get(0)[7])) {
            if (revisions.size() == 1) {
                return Optional.empty();
            }
            Object[] r = revisions.get(1);
            Optional<RateTable> table = rateTableFor(tier);
            return Optional.of(new Baseline((Integer) r[0], new Terms((int) r[1], (int) r[2], (String) r[3], (String) r[4],
                    (String) r[5], table.flatMap(this::published).map(this::coverBasis).orElse(List.of()))));
        }
        Integer latest = revisions.isEmpty() ? null : (Integer) revisions.get(0)[0];
        Optional<RateTable> table = rateTableFor(tier);
        Optional<RateTableVersion> live = table.flatMap(this::published);
        return Optional.of(new Baseline(latest, new Terms(tier.getCoverAmount(), tier.getPremium(),
                tier.getPremiumFrequency(), table.map(RateTable::getRef).orElse(null),
                live.map(RateTableVersion::getLabel).orElse(null), live.map(this::coverBasis).orElse(List.of()))));
    }

    /** The main insured's cover in a rate version: the cover its rates were priced for. */
    List<BigDecimal> coverBasis(RateTableVersion version) {
        List<BigDecimal> covers = new ArrayList<>();
        for (RateTableItem item : em.createQuery("select i from RateTableItem i where i.version = :v and"
                + " i.lifeType.selfRelationship = true order by i.displayOrder", RateTableItem.class)
                .setParameter("v", version).getResultList()) {
            BigDecimal cover = item.getCoverAmount() == null ? null : item.getCoverAmount().stripTrailingZeros();
            if (cover != null && covers.stream().noneMatch(c -> c.compareTo(cover) == 0)) {
                covers.add(cover);
            }
        }
        return covers;
    }

    /** Whether a cover is one the rate version was priced for (no main insured rows: nothing to compare). */
    static boolean pricedFor(List<BigDecimal> basis, int cover) {
        return basis.isEmpty() || basis.stream().anyMatch(b -> b.compareTo(BigDecimal.valueOf(cover)) == 0);
    }

    static String basisText(List<BigDecimal> basis) {
        return basis.stream().map(Money::display).reduce((a, b) -> a + " / " + b).orElse("—");
    }

    Optional<RateTable> rateTableFor(CoverTier tier) {
        return em.createQuery("select t from RateTable t where t.tier = :t order by t.id", RateTable.class)
                .setParameter("t", tier).setMaxResults(1).getResultStream().findFirst();
    }

    Optional<RateTableVersion> published(RateTable table) {
        return em.createQuery("select v from RateTableVersion v where v.rateTable = :t and v.status = :s order by"
                + " v.versionNo desc", RateTableVersion.class).setParameter("t", table)
                .setParameter("s", RateTableVersion.PUBLISHED).setMaxResults(1).getResultStream().findFirst();
    }

    /** The differences between the plan on sale and the proposal, as sentences. */
    static List<String> differences(String plan, Terms active, Terms proposed) {
        List<String> changes = new ArrayList<>();
        if (active == null) {
            return changes;
        }
        if (active.cover() != proposed.cover()) {
            changes.add(plan + " cover " + Money.display(BigDecimal.valueOf(active.cover())) + " → "
                    + Money.display(BigDecimal.valueOf(proposed.cover())));
        }
        if (active.premium() != proposed.premium()) {
            changes.add(plan + " premium " + Money.display(BigDecimal.valueOf(active.premium())) + " → "
                    + Money.display(BigDecimal.valueOf(proposed.premium())));
        }
        if (!Objects.equals(active.frequency(), proposed.frequency())) {
            changes.add(plan + " frequency " + active.frequency() + " → " + proposed.frequency());
        }
        if (!Objects.equals(active.rateTable(), proposed.rateTable())) {
            changes.add(plan + " rates " + (active.rateTable() == null ? "flat premium" : active.rateTable()) + " → "
                    + (proposed.rateTable() == null ? "flat premium" : proposed.rateTable()));
        } else if (active.rateTable() != null && !Objects.equals(active.rateVersion(), proposed.rateVersion())) {
            changes.add(plan + " rate version " + active.rateVersion() + " → " + proposed.rateVersion());
        }
        return changes;
    }

    long issuedPolicies(String product, String plan) {
        return em.createQuery("select count(p) from InsurancePolicy p where p.product = :p and p.tier = :t", Long.class)
                .setParameter("p", product).setParameter("t", plan).getSingleResult();
    }

    // ── impact reviews ───────────────────────────────────────────────────────────────────────────

    Optional<Review> currentReview(String configRef) {
        if (configRef == null) {
            return Optional.empty();
        }
        return jdbc.query("select id, version_no, change_hash, change_summary, issued_policies, note, reviewed_by,"
                + " reviewed_at from prod_plan_impact_review where config_ref = ? and status = ? order by id desc",
                (rs, n) -> new Review(rs.getLong(1), rs.getInt(2), rs.getString(3), rs.getString(4), rs.getLong(5),
                        rs.getString(6), rs.getString(7), rs.getTimestamp(8).toLocalDateTime()),
                configRef, ACTIVE).stream().findFirst();
    }

    /** Records the review of exactly this change; an earlier review of the configuration no longer counts. */
    Review record(ProductConfiguration row, PlanChange change, String note, String actor) {
        invalidate(row.getRef(), "Superseded by a new impact review", actor);
        String summary = clip(String.join("; ", change.changes()), 1000);
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("insert into prod_plan_impact_review (config_ref, version_no, change_hash, change_summary,"
                + " issued_policies, note, reviewed_by, reviewed_at, status) values (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                row.getRef(), row.getVersionNo(), change.changeHash(), summary, change.issuedPolicies(),
                clip(note, 1000), actor, Timestamp.valueOf(now), ACTIVE);
        evidence.record(actor, "Reviewed plan change impact", "ProductConfiguration", row.getRef(),
                "v" + row.getVersionNo() + ": " + summary + "; " + change.issuedPolicies()
                        + " issued policy(ies) keep their terms. " + clip(note, 300));
        return currentReview(row.getRef()).orElseThrow();
    }

    /** The content or the plan changed: an impact review describes the change as reviewed, not as it is now. */
    void invalidate(String configRef, String reason, String actor) {
        if (configRef == null) {
            return;
        }
        int closed = jdbc.update("update prod_plan_impact_review set status = ?, closed_reason = ? where config_ref = ?"
                + " and status = ?", VOID, clip(reason, 500), configRef, ACTIVE);
        if (closed > 0) {
            evidence.record(actor, "Voided plan impact review", "ProductConfiguration", configRef, reason);
        }
    }

    // ── plan revisions ───────────────────────────────────────────────────────────────────────────

    /** Records the terms a release or a plan edit puts on sale as the plan's next revision. */
    int recordRevision(CoverTier tier, Terms terms, String source, ProductConfiguration row, String checksum,
            Long reviewId, String summary, String actor) {
        Integer latest = jdbc.queryForObject("select max(revision_no) from prod_plan_revision where tier_id = ?",
                Integer.class, tier.getId());
        int next = latest == null ? 1 : latest + 1;
        jdbc.update("insert into prod_plan_revision (tier_id, revision_no, product, plan_name, cover_amount, premium,"
                + " premium_frequency, rate_table_ref, rate_version, source, config_ref, config_version,"
                + " manifest_checksum, impact_review_id, change_summary, recorded_by, recorded_at)"
                + " values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", tier.getId(), next,
                tier.getProduct().getName(), tier.getName(), terms.cover(), terms.premium(), terms.frequency(),
                terms.rateTable(), terms.rateVersion(), source, row == null ? null : row.getRef(),
                row == null ? null : row.getVersionNo(), checksum, reviewId, clip(summary, 500), actor,
                Timestamp.valueOf(LocalDateTime.now()));
        return next;
    }

    private static String clip(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
