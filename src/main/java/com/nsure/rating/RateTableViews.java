package com.nsure.rating;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

public final class RateTableViews {

    private RateTableViews() {
    }

    /** One row of the rate table list (spec 11 section 4.1). */
    public record Summary(
            String ref,
            String title,
            String product,
            String productType,
            String plan,
            int planCover,
            String coverUnit,
            boolean active,
            String version,
            String validFrom,
            int rows,
            List<String> lifeTypes,
            BigDecimal fromPremium,
            // NS-09: the table's currency and the status of its newest version (a new table may have only a draft).
            String currency,
            String latestStatus
    ) {
    }

    public record Detail(
            String ref,
            String title,
            String product,
            String productType,
            String plan,
            int planCover,
            String coverUnit,
            int flatPremium,
            boolean active,
            List<LifeRule> rules,
            Grid version,
            List<VersionSummary> versions,
            // NS-09: declared when the table was created.
            String currency,
            BigDecimal coverBasis,
            String createdBy
    ) {
    }

    /** A life the plan may cover; these are the grid's columns (spec 11, E-16). */
    public record LifeRule(String lifeType, Integer minAge, Integer maxAge, int maxCount) {
    }

    public record VersionSummary(
            int versionNo,
            String label,
            String validFrom,
            String validTo,
            String source,
            String createdBy,
            String changeSummary,
            int rows,
            boolean current,
            // Spec 11 §3: DRAFT, PENDING_APPROVAL, SCHEDULED, PUBLISHED, SUPERSEDED or REJECTED.
            String status,
            String effectiveFrom,
            String submittedBy,
            String approvedBy,
            String rejectionReason,
            String overrideReason,
            // E-30: the optimistic-concurrency token for PATCH .../cells.
            String updatedAt,
            // NS-10: when the draft was created and its rates last written (insurer's wall clock).
            String createdAt,
            String contentAt,
            // NS-10: a re-rate (the table already has a published version) needs notice; the period in days.
            boolean reRate,
            int noticeDays,
            Notice notice,
            NoticeExceptionView noticeException,
            // The earliest effective date an approval may choose now; empty while notice is missing.
            String earliestEffectiveFrom,
            // NS-11: what the signed-in user may do with this version, and why the rest is blocked.
            List<String> permittedActions,
            Map<String, String> blockedActions
    ) {
    }

    /** NS-10: the recorded notice for this version's current rates (null when none). */
    public record Notice(Long id, String evidenceRef, String channel, String issuedOn, String recordedBy,
            String recordedAt) {
    }

    /** NS-10: the latest notice exception for this version's current rates. */
    public record NoticeExceptionView(Long id, String status, String reason, String requestedBy, String requestedAt,
            String decidedBy, String decidedAt, String decisionNote) {
    }

    /**
     * NS-09: a new table for an existing product plan with its first draft, given as rows or as the canonical CSV.
     * currency defaults to the installation's; coverBasis is the main insured cover the rates are priced for.
     */
    public record Create(String product, String plan, String currency, BigDecimal coverBasis, List<RowInput> rows,
            String csv) {
    }

    /** One version's rates, pivoted: age bands down, life types across. */
    public record Grid(
            int versionNo,
            String label,
            boolean current,
            List<String> lifeTypes,
            Map<String, BigDecimal> cover,
            List<Band> bands,
            List<String> issues
    ) {
    }

    /** An age band; a life type with no rate in this band is absent from premiums. */
    public record Band(int ageFrom, int ageTo, Map<String, BigDecimal> premiums) {
    }

    /** One rate row as the canonical flat format carries it (spec 11 section 4.3). */
    public record RowInput(
            String lifeType,
            Integer ageFrom,
            Integer ageTo,
            BigDecimal coverAmount,
            BigDecimal monthlyPremium
    ) {
    }

    /** A saved grid; baseVersion is the version the editor loaded, so a stale save is refused. */
    public record GridSave(Integer baseVersion, List<RowInput> rows) {
    }
}
