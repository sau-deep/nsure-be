package com.nsure.servicing;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/** NS-IL03-002: a rider added by endorsement, kept with the endorsement that added it. */
@Entity
@Table(name = "pol_rider")
public class PolicyRider {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "policy_ref", nullable = false, length = 20)
    private String policyRef;

    @Column(name = "rider_code", nullable = false, length = 40)
    private String riderCode;

    @Column(name = "monthly_premium", nullable = false, precision = 12, scale = 2)
    private BigDecimal monthlyPremium;

    @Column(name = "cover_amount", precision = 19, scale = 2)
    private BigDecimal coverAmount;

    @Column(name = "effective_from", nullable = false)
    private LocalDate effectiveFrom;

    @Column(name = "endorsement_ref", length = 20)
    private String endorsementRef;

    @Column(name = "recorded_at", nullable = false)
    private LocalDateTime recordedAt;

    /** When a correction took the rider off (the row stays as history), and why. */
    @Column(name = "ended_on")
    private LocalDate endedOn;

    @Column(name = "end_reason", length = 300)
    private String endReason;

    protected PolicyRider() {
    }

    Long getId() {
        return id;
    }

    BigDecimal getMonthlyPremium() {
        return monthlyPremium;
    }

    String getRiderCode() {
        return riderCode;
    }

    boolean isEnded() {
        return endedOn != null;
    }

    /** Takes the rider off the policy from {@code on}; its row stays readable. */
    void end(LocalDate on, String reason) {
        this.endedOn = on;
        this.endReason = reason;
    }

    PolicyRider(String policyRef, String riderCode, BigDecimal monthlyPremium, BigDecimal coverAmount,
            LocalDate effectiveFrom, String endorsementRef) {
        this.policyRef = policyRef;
        this.riderCode = riderCode;
        this.monthlyPremium = monthlyPremium;
        this.coverAmount = coverAmount;
        this.effectiveFrom = effectiveFrom;
        this.endorsementRef = endorsementRef;
        this.recordedAt = LocalDateTime.now().withNano(0);
    }
}
