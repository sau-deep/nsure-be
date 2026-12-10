package com.nsure.servicing;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/** IL03/IL04 policy servicing records. Fields are read and written by {@link ServicingService}. */
public final class ServicingRecords {

    private ServicingRecords() {
    }

    /** A requested change to an in-force policy, with the effect it was previewed to have (NS-IL03-002/003). */
    @Entity(name = "Endorsement")
    @Table(name = "pol_endorsement")
    public static class Endorsement {
        @Id
        @GeneratedValue(strategy = GenerationType.IDENTITY)
        Long id;
        @Column(name = "record_ref", nullable = false, length = 20)
        String ref;
        @Column(name = "policy_ref", nullable = false, length = 20)
        String policyRef;
        @Column(name = "endorsement_type", nullable = false, length = 30)
        String type;
        @Column(name = "effective_date", nullable = false)
        LocalDate effectiveDate;
        @Column(nullable = false)
        boolean backdated;
        @Column(nullable = false, length = 30)
        String status;
        @Column(nullable = false, length = 500)
        String reason;
        @Column(name = "changes_json", nullable = false, length = 4000)
        String changesJson;
        @Column(name = "before_summary", length = 1000)
        String beforeSummary;
        @Column(name = "after_summary", length = 1000)
        String afterSummary;
        @Column(name = "old_sum_assured", precision = 19, scale = 2)
        BigDecimal oldSumAssured;
        @Column(name = "new_sum_assured", precision = 19, scale = 2)
        BigDecimal newSumAssured;
        @Column(name = "old_premium", precision = 19, scale = 2)
        BigDecimal oldPremium;
        @Column(name = "new_premium", precision = 19, scale = 2)
        BigDecimal newPremium;
        @Column(name = "premium_adjustment", precision = 19, scale = 2)
        BigDecimal premiumAdjustment;
        @Column(name = "commission_effect", precision = 19, scale = 2)
        BigDecimal commissionEffect;
        @Column(name = "reinsurance_effect", precision = 19, scale = 2)
        BigDecimal reinsuranceEffect;
        @Column(name = "hold_reason", length = 500)
        String holdReason;
        /**
         * What the endorsement replaced, recorded when it is applied (old payer, owner, frequency, contact details or
         * plan, and the life, rider or beneficiary rows it created or ended), so a correction can put it all back.
         * Null for an endorsement applied before these values were recorded.
         */
        @Column(name = "restore_json", length = 4000)
        String restoreJson;
        @Column(name = "requested_by", nullable = false, length = 100)
        String requestedBy;
        @Column(name = "requested_at", nullable = false)
        LocalDateTime requestedAt;
        @Column(name = "decided_by", length = 100)
        String decidedBy;
        @Column(name = "decided_at")
        LocalDateTime decidedAt;
        @Column(name = "decision_note", length = 500)
        String decisionNote;
        @Column(name = "applied_at")
        LocalDateTime appliedAt;
        /** NS-31: the preview this endorsement was confirmed against. */
        @Column(name = "preview_ref", length = 20)
        String previewRef;
        /** NS-30: the underwriting loading the new premium kept, and the rate version it was priced on. */
        @Column(name = "loading_percent", precision = 7, scale = 2)
        BigDecimal loadingPercent;
        @Column(name = "rate_table_version", length = 60)
        String rateTableVersion;
        /** NS-30: the underwriter who accepted a cover increase; a different person then approves it. */
        @Column(name = "underwritten_by", length = 100)
        String underwrittenBy;
        @Column(name = "underwritten_at")
        LocalDateTime underwrittenAt;
        @Column(name = "underwriting_note", length = 500)
        String underwritingNote;
        @Version
        @Column(name = "row_version", nullable = false)
        long version;
    }

    /**
     * NS-31: what a preview showed, fixed when it was shown. A confirmation must name an unexpired, unused preview of
     * the same request on the same policy revision; anything else is refused as stale.
     */
    @Entity(name = "EndorsementPreview")
    @Table(name = "pol_endorsement_preview")
    public static class EndorsementPreview {
        @Id
        @GeneratedValue(strategy = GenerationType.IDENTITY)
        Long id;
        @Column(name = "record_ref", nullable = false, length = 20)
        String ref;
        @Column(name = "policy_ref", nullable = false, length = 20)
        String policyRef;
        @Column(name = "policy_revision", nullable = false)
        long policyRevision;
        @Column(name = "request_hash", nullable = false, length = 64)
        String requestHash;
        @Column(name = "preview_json", nullable = false, length = 8000)
        String previewJson;
        @Column(name = "created_by", nullable = false, length = 100)
        String createdBy;
        @Column(name = "created_at", nullable = false)
        LocalDateTime createdAt;
        @Column(name = "expires_at", nullable = false)
        LocalDateTime expiresAt;
        @Column(name = "used_by", length = 20)
        String usedBy;
    }

    /**
     * NS-27: an individual policy's renewal at the end of its term. Proposed by the daily job, accepted by the
     * policyholder (consent that expires), approved by a second person, and applied on its effective date only.
     */
    @Entity(name = "PolicyRenewal")
    @Table(name = "pol_renewal")
    public static class PolicyRenewal {
        @Id
        @GeneratedValue(strategy = GenerationType.IDENTITY)
        Long id;
        @Column(name = "record_ref", nullable = false, length = 20)
        String ref;
        @Column(name = "policy_ref", nullable = false, length = 20)
        String policyRef;
        @Column(name = "term_end", nullable = false)
        LocalDate termEnd;
        @Column(name = "effective_date", nullable = false)
        LocalDate effectiveDate;
        @Column(name = "term_years", nullable = false)
        int termYears;
        @Column(name = "new_cover_end", nullable = false)
        LocalDate newCoverEnd;
        @Column(name = "sum_assured", nullable = false, precision = 19, scale = 2)
        BigDecimal sumAssured;
        @Column(name = "old_premium", nullable = false, precision = 19, scale = 2)
        BigDecimal oldPremium;
        @Column(name = "proposed_premium", nullable = false, precision = 19, scale = 2)
        BigDecimal proposedPremium;
        @Column(name = "loading_percent", precision = 7, scale = 2)
        BigDecimal loadingPercent;
        @Column(name = "rate_table_version", length = 60)
        String rateTableVersion;
        @Column(nullable = false, length = 1000)
        String basis;
        @Column(nullable = false, length = 30)
        String status;
        @Column(name = "consent_given_at")
        LocalDateTime consentGivenAt;
        @Column(name = "consent_expires_on")
        LocalDate consentExpiresOn;
        @Column(name = "consent_evidence", length = 300)
        String consentEvidence;
        @Column(name = "consent_recorded_by", length = 100)
        String consentRecordedBy;
        @Column(name = "decided_by", length = 100)
        String decidedBy;
        @Column(name = "decided_at")
        LocalDateTime decidedAt;
        @Column(name = "decision_note", length = 500)
        String decisionNote;
        @Column(name = "applied_at")
        LocalDateTime appliedAt;
        @Column(name = "outcome_note", length = 500)
        String outcomeNote;
        @Column(name = "created_by", nullable = false, length = 100)
        String createdBy;
        @Column(name = "created_at", nullable = false)
        LocalDateTime createdAt;
        @Version
        @Column(name = "row_version", nullable = false)
        long version;
    }

    /**
     * Effective-date work done once per policy/action/revision key ({@code actionKey}). DONE rows make a repeated or
     * concurrent run a no-op; FAILED rows retry with backoff; EXCEPTION rows wait for a person.
     */
    @Entity(name = "DueWork")
    @Table(name = "svc_due_work")
    public static class DueWork {
        @Id
        @GeneratedValue(strategy = GenerationType.IDENTITY)
        Long id;
        @Column(name = "action_key", nullable = false, length = 160)
        String actionKey;
        @Column(nullable = false, length = 40)
        String action;
        @Column(name = "subject_ref", nullable = false, length = 40)
        String subjectRef;
        @Column(name = "business_date", nullable = false)
        LocalDate businessDate;
        @Column(nullable = false, length = 20)
        String status;
        @Column(nullable = false)
        int attempts;
        @Column(length = 1000)
        String outcome;
        @Column(name = "next_attempt_at")
        LocalDateTime nextAttemptAt;
        @Column(length = 100)
        String node;
        @Column(name = "created_at", nullable = false)
        LocalDateTime createdAt;
        @Column(name = "updated_at", nullable = false)
        LocalDateTime updatedAt;
        @Column(name = "resolved_by", length = 100)
        String resolvedBy;
        @Column(name = "resolved_at")
        LocalDateTime resolvedAt;
    }

    /** A contractual benefit a product defines (NS-IL03-005). A product without a rule does not offer the benefit. */
    @Entity(name = "BenefitRule")
    @Table(name = "prod_benefit_rule")
    public static class BenefitRule {
        @Id
        @GeneratedValue(strategy = GenerationType.IDENTITY)
        Long id;
        @Column(nullable = false, length = 60)
        String product;
        @Column(name = "benefit_type", nullable = false, length = 30)
        String benefitType;
        @Column(name = "interval_months")
        Integer intervalMonths;
        @Column(name = "premium_multiple", precision = 7, scale = 2)
        BigDecimal premiumMultiple;
        @Column(precision = 7, scale = 2)
        BigDecimal percent;
        @Column(name = "min_months")
        Integer minMonths;
        @Column(name = "term_years")
        Integer termYears;
        @Column(nullable = false, length = 500)
        String description;
        @Column(nullable = false)
        boolean active;
        @Column(name = "updated_by", length = 100)
        String updatedBy;
        @Column(name = "updated_at")
        LocalDateTime updatedAt;
    }

    /** How a product's policies are serviced: reinstatement, backdating and age limits for insured lives. */
    @Entity(name = "ServicingRule")
    @Table(name = "prod_servicing_rule")
    public static class ServicingRule {
        @Id
        @GeneratedValue(strategy = GenerationType.IDENTITY)
        Long id;
        @Column(nullable = false, length = 60)
        String product;
        @Column(name = "reinstatement_needs_approval", nullable = false)
        boolean reinstatementNeedsApproval;
        @Column(name = "max_backdate_days", nullable = false)
        int maxBackdateDays;
        @Column(name = "child_review_age", nullable = false)
        int childReviewAge;
        @Column(name = "max_cover_age", nullable = false)
        int maxCoverAge;
        /** KEEP_EARLIEST or RESTART: a re-added life's waiting period (NS-IL04-003). */
        @Column(name = "life_continuity", nullable = false, length = 20)
        String lifeContinuity = "KEEP_EARLIEST";
        /** BACKDATED or ALWAYS: when removing a life needs a second person (NS-IL04-003). */
        @Column(name = "removal_approval", nullable = false, length = 20)
        String removalApproval = "BACKDATED";
        /** Days ahead an age review or cessation task is raised (NS-IL04-005). */
        @Column(name = "review_lead_days", nullable = false)
        int reviewLeadDays = 90;
        /** Months a policy stays in force without cover before it lapses (NS-IL03-004). */
        @Column(name = "no_cover_months", nullable = false)
        int noCoverMonths = 3;
        /** Days after cover starts within which a cancellation is a cooling-off cancellation (NS-IL03-004). */
        @Column(name = "cooling_off_days", nullable = false)
        int coolingOffDays = 30;
        /** Comma-separated saleable policy terms in years; null when the product has no selected term (section 06). */
        @Column(name = "term_options", length = 60)
        String termOptions;
        /** NS-27: a policy on a term product may renew at the end of its term; proposed this many days ahead. */
        @Column(name = "renewal_allowed", nullable = false)
        boolean renewalAllowed;
        @Column(name = "renewal_lead_days", nullable = false)
        int renewalLeadDays = 60;
        /** NS-29: whether a custom sum assured may be chosen; null lets a single-plan product take one. */
        @Column(name = "custom_cover_allowed")
        Boolean customCoverAllowed;
        @Column(name = "custom_cover_min", precision = 19, scale = 2)
        BigDecimal customCoverMin;
        @Column(name = "custom_cover_max", precision = 19, scale = 2)
        BigDecimal customCoverMax;
        @Column(name = "updated_by", length = 100)
        String updatedBy;
        @Column(name = "updated_at")
        LocalDateTime updatedAt;
    }

    /** A contractual payout that has fallen due on a policy (cashback, return of premium, maturity, surrender). */
    @Entity(name = "BenefitEvent")
    @Table(name = "pol_benefit_event")
    public static class BenefitEvent {
        @Id
        @GeneratedValue(strategy = GenerationType.IDENTITY)
        Long id;
        @Column(name = "record_ref", nullable = false, length = 20)
        String ref;
        @Column(name = "policy_ref", nullable = false, length = 20)
        String policyRef;
        @Column(name = "customer_name", length = 150)
        String customerName;
        @Column(nullable = false, length = 60)
        String product;
        @Column(name = "benefit_type", nullable = false, length = 30)
        String benefitType;
        @Column(name = "due_date", nullable = false)
        LocalDate dueDate;
        @Column(nullable = false, precision = 19, scale = 2)
        BigDecimal amount;
        @Column(nullable = false, length = 1000)
        String basis;
        @Column(nullable = false, length = 20)
        String status;
        @Column(name = "created_at", nullable = false)
        LocalDateTime createdAt;
        @Column(name = "decided_by", length = 100)
        String decidedBy;
        @Column(name = "decided_at")
        LocalDateTime decidedAt;
        @Column(name = "decision_note", length = 500)
        String decisionNote;
        @Column(name = "paid_by", length = 100)
        String paidBy;
        @Column(name = "paid_at")
        LocalDateTime paidAt;
        @Column(name = "payment_reference", length = 60)
        String paymentReference;
    }

    /** A dated task to review an insured life approaching an age limit (NS-IL04-005). */
    @Entity(name = "LifeReview")
    @Table(name = "pol_life_review")
    public static class LifeReview {
        @Id
        @GeneratedValue(strategy = GenerationType.IDENTITY)
        Long id;
        @Column(name = "policy_ref", nullable = false, length = 20)
        String policyRef;
        @Column(name = "life_id", nullable = false)
        Long lifeId;
        @Column(name = "life_name", nullable = false, length = 150)
        String lifeName;
        @Column(name = "review_type", nullable = false, length = 30)
        String reviewType;
        @Column(name = "due_date", nullable = false)
        LocalDate dueDate;
        @Column(nullable = false, length = 20)
        String status;
        @Column(length = 500)
        String note;
        @Column(name = "created_at", nullable = false)
        LocalDateTime createdAt;
        @Column(name = "closed_by", length = 100)
        String closedBy;
        @Column(name = "closed_at")
        LocalDateTime closedAt;
    }
}
