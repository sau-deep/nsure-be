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
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * NS-10: written notice of a re-rate, recorded by the server against one version's exact rates (the content hash).
 * Immutable: every column is insert-only, and a version whose rates change after the notice needs a new notice. The
 * notice period runs from {@code issuedOn}, which the service bounds by when the rates were written, today, and the
 * recording window ({@code rate.notice_record_days}).
 */
@Entity
@Table(name = "ins_rate_notice")
public class RateNotice {

    public static final java.util.Set<String> CHANNELS = java.util.Set.of("LETTER", "EMAIL", "SMS", "PORTAL");

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "version_id", nullable = false, updatable = false)
    private RateTableVersion version;

    @Column(name = "content_hash", nullable = false, length = 64, updatable = false)
    private String contentHash;

    @Column(name = "evidence_ref", nullable = false, length = 60, updatable = false)
    private String evidenceRef;

    @Column(nullable = false, length = 20, updatable = false)
    private String channel;

    @Column(name = "issued_on", nullable = false, updatable = false)
    private LocalDate issuedOn;

    @Column(name = "recorded_by", nullable = false, length = 100, updatable = false)
    private String recordedBy;

    @Column(name = "recorded_by_id", updatable = false)
    private Long recordedById;

    @Column(name = "recorded_at", nullable = false, updatable = false)
    private LocalDateTime recordedAt;

    protected RateNotice() {
    }

    RateNotice(RateTableVersion version, String contentHash, String evidenceRef, String channel, LocalDate issuedOn,
            String recordedBy, Long recordedById) {
        this.version = version;
        this.contentHash = contentHash;
        this.evidenceRef = evidenceRef;
        this.channel = channel;
        this.issuedOn = issuedOn;
        this.recordedBy = recordedBy;
        this.recordedById = recordedById;
        this.recordedAt = LocalDateTime.now();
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

    public String getEvidenceRef() {
        return evidenceRef;
    }

    public String getChannel() {
        return channel;
    }

    public LocalDate getIssuedOn() {
        return issuedOn;
    }

    public String getRecordedBy() {
        return recordedBy;
    }

    public LocalDateTime getRecordedAt() {
        return recordedAt;
    }
}
