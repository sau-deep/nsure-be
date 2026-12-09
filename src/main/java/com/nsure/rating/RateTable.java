package com.nsure.rating;

import com.nsure.portfolio.CoverTier;
import com.nsure.portfolio.InsuranceProduct;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;

/** The rate table for one product plan (cover tier); its prices live in immutable versions. */
@Entity
@Table(name = "ins_rate_table")
public class RateTable {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "record_ref", nullable = false, unique = true, length = 20)
    private String ref;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "product_id", nullable = false)
    private InsuranceProduct product;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "tier_id", nullable = false)
    private CoverTier tier;

    @Column(nullable = false)
    private boolean active = true;

    /** NS-09: the currency the premiums and cover are in (the installation's). */
    @Column(nullable = false, length = 3, updatable = false)
    private String currency = "BWP";

    /** NS-09: the main insured cover the table is priced for, declared when it was created. */
    @Column(name = "cover_basis", precision = 12, scale = 2, updatable = false)
    private java.math.BigDecimal coverBasis;

    @Column(name = "created_by", length = 100, updatable = false)
    private String createdBy;

    @Column(name = "created_at", updatable = false)
    private java.time.LocalDateTime createdAt;

    protected RateTable() {
    }

    /** NS-09: a new table for one product plan; its rates come in the first draft, created with it. */
    RateTable(String ref, InsuranceProduct product, CoverTier tier, String currency, java.math.BigDecimal coverBasis,
            String createdBy) {
        this.ref = ref;
        this.product = product;
        this.tier = tier;
        this.currency = currency;
        this.coverBasis = coverBasis;
        this.createdBy = createdBy;
        this.createdAt = java.time.LocalDateTime.now();
    }

    public Long getId() {
        return id;
    }

    public String getRef() {
        return ref;
    }

    public InsuranceProduct getProduct() {
        return product;
    }

    public CoverTier getTier() {
        return tier;
    }

    public boolean isActive() {
        return active;
    }

    public String getCurrency() {
        return currency;
    }

    public java.math.BigDecimal getCoverBasis() {
        return coverBasis;
    }

    public String getCreatedBy() {
        return createdBy;
    }

    public java.time.LocalDateTime getCreatedAt() {
        return createdAt;
    }

    /** "{product} – {plan}", as the demo server titles its rate tables. */
    public String getTitle() {
        return product.getName() + " – " + tier.getName();
    }
}
