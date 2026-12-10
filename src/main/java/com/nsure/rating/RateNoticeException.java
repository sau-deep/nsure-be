package com.nsure.rating;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.LocalDateTime;

/**
 * NS-10: an exception to the re-rate notice period for one version's exact rates. Requested by one person with a
 * reason and decided once by Compliance (APPROVE_RATE_NOTICE_EXCEPTION), who may be neither the requester nor the
 * version's author or submitter. Only an approved exception for the current rates lets an approval go ahead early.
 */
@Entity
@Table(name = "ins_rate_notice_exception")
public class RateNoticeException {

    public static final String REQUESTED = "REQUESTED";
    public static final String APPROVED = "APPROVED";
    public static final String REJECTED = "REJECTED";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "version_id", nullable = false, updatable = false)
    private RateTableVersion version;

    @Column(name = "content_hash", nullable = false, length = 64, updatable = false)
    private String contentHash;

    @Column(nullable = false, length = 1000, updatable = false)
    private String reason;

    @Column(nullable = false, length = 20)
    private String status = REQUESTED;

    @Column(name = "requested_by", nullable = false, length = 100, updatable = false)
    private String requestedBy;

    @Column(name = "requested_at", nullable = false, updatable = false)
    private LocalDateTime requestedAt;

    @Column(name = "decided_by", length = 100)
    private String decidedBy;

    @Column(name = "decided_at")
    private LocalDateTime decidedAt;

    @Column(name = "decision_note", length = 1000)
    private String decisionNote;

    @Version
    @Column(name = "lock_version", nullable = false)
    private int lockVersion;

    protected RateNoticeException() {
    }

    RateNoticeException(RateTableVersion version, String contentHash, String reason, String requestedBy) {
        this.version = version;
        this.contentHash = contentHash;
        this.reason = reason;
        this.requestedBy = requestedBy;
        this.requestedAt = LocalDateTime.now();
    }

    void decide(boolean approve, String by, String note) {
        if (!REQUESTED.equals(status)) {
            throw new IllegalStateException("Exception " + id + " is already " + status);
        }
        this.status = approve ? APPROVED : REJECTED;
        this.decidedBy = by;
        this.decidedAt = LocalDateTime.now();
        this.decisionNote = note;
    }

    public Long getId() {
        return id;
    }

    public RateTableVersion getVersion() {
        return version;
    }

    public String getContentHash() {
        return contentHash;
    }

    public String getReason() {
        return reason;
    }

    public String getStatus() {
        return status;
    }

    public String getRequestedBy() {
        return requestedBy;
    }

    public LocalDateTime getRequestedAt() {
        return requestedAt;
    }

    public String getDecidedBy() {
        return decidedBy;
    }

    public LocalDateTime getDecidedAt() {
        return decidedAt;
    }

    public String getDecisionNote() {
        return decisionNote;
    }
}
