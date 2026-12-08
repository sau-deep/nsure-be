package com.nsure.security.invite;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.LocalDateTime;

/**
 * A single-use invitation for a customer to choose their own portal password (NS-15). Only the SHA-256 hash of the
 * token is kept; the token itself exists only in the link sent to the customer. An invite is open until it is used,
 * replaced by a newer one (revoked) or expires.
 */
@Entity
@Table(name = "sec_portal_invite")
public class PortalInvite {

    public static final String PORTAL_ACTIVATION = "PORTAL_ACTIVATION";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "token_hash", nullable = false, unique = true, length = 64)
    private String tokenHash;

    @Column(nullable = false, length = 30)
    private String purpose;

    @Column(nullable = false, length = 100)
    private String username;

    @Column(name = "customer_ref", nullable = false, length = 20)
    private String customerRef;

    @Column(name = "created_by", nullable = false, length = 100)
    private String createdBy;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "expires_at", nullable = false)
    private LocalDateTime expiresAt;

    @Column(name = "used_at")
    private LocalDateTime usedAt;

    @Column(name = "revoked_at")
    private LocalDateTime revokedAt;

    @Column(name = "revoked_reason", length = 200)
    private String revokedReason;

    @Column(name = "message_ref", length = 20)
    private String messageRef;

    protected PortalInvite() {
    }

    PortalInvite(String tokenHash, String username, String customerRef, String createdBy, LocalDateTime now,
            LocalDateTime expiresAt) {
        this.tokenHash = tokenHash;
        this.purpose = PORTAL_ACTIVATION;
        this.username = username;
        this.customerRef = customerRef;
        this.createdBy = createdBy;
        this.createdAt = now;
        this.expiresAt = expiresAt;
    }

    boolean open(LocalDateTime now) {
        return usedAt == null && revokedAt == null && now.isBefore(expiresAt);
    }

    void use(LocalDateTime now) {
        usedAt = now;
    }

    void revoke(LocalDateTime now, String reason) {
        if (usedAt == null && revokedAt == null) {
            revokedAt = now;
            revokedReason = reason;
        }
    }

    void sentAs(String messageRef) {
        this.messageRef = messageRef;
    }

    public Long getId() {
        return id;
    }

    public String getUsername() {
        return username;
    }

    public String getCustomerRef() {
        return customerRef;
    }

    public String getCreatedBy() {
        return createdBy;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public LocalDateTime getExpiresAt() {
        return expiresAt;
    }

    public LocalDateTime getUsedAt() {
        return usedAt;
    }

    public LocalDateTime getRevokedAt() {
        return revokedAt;
    }

    public String getRevokedReason() {
        return revokedReason;
    }

    public String getMessageRef() {
        return messageRef;
    }

    public String getPurpose() {
        return purpose;
    }
}
