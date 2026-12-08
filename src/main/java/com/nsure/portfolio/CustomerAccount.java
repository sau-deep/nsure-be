package com.nsure.portfolio;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.LocalDate;

@Entity
@Table(name = "ins_customer")
public class CustomerAccount {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "record_ref", nullable = false, unique = true, length = 20)
    private String ref;

    @Column(nullable = false, length = 100)
    private String name;

    @Column(nullable = false, length = 150)
    private String email;

    @Column(nullable = false, length = 40)
    private String phone;

    @Column(length = 100)
    private String product;

    @Column(name = "policy_count", nullable = false)
    private int policyCount;

    @Column(nullable = false, length = 40)
    private String status;

    @Column(nullable = false, length = 20)
    private String color;

    @Column(name = "display_order", nullable = false)
    private int displayOrder;

    @Column(name = "kyc_status", nullable = false, length = 20)
    private String kycStatus = "PENDING";

    @Column(name = "login_username", unique = true, length = 100)
    private String loginUsername;

    /** PERSON or ORGANISATION (NS-SH01-001). */
    @Column(name = "party_kind", nullable = false, length = 20)
    private String partyKind = "PERSON";

    @Column(name = "poi_type", length = 20)
    private String poiType;

    @Column(name = "poi_number", length = 40)
    private String poiNumber;

    @Column(name = "date_of_birth")
    private LocalDate dateOfBirth;

    @Column(name = "edd_status", length = 20)
    private String eddStatus;

    // Why staff rejected the KYC or EDD review; shown to the customer, cleared on approval.
    @Column(name = "kyc_rejection_reason", length = 500)
    private String kycRejectionReason;

    @Column(name = "edd_rejection_reason", length = 500)
    private String eddRejectionReason;

    // Created although another customer holds the same identity number: who it matched and why staff kept it
    // (NS-SH01-002). Listed in the duplicate-review queue; empty for an ordinary record.
    @Column(name = "duplicate_review", length = 500)
    private String duplicateReview;

    // Optimistic locking (NS-ARC-005): a write based on a stale copy fails with 409 instead of overwriting.
    @jakarta.persistence.Version
    @Column(name = "row_version", nullable = false)
    private long rowVersion;

    protected CustomerAccount() {
    }

    public Long getId() {
        return id;
    }

    public String getRef() {
        return ref;
    }

    public void setRef(String ref) {
        this.ref = ref;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getEmail() {
        return email;
    }

    public void setEmail(String email) {
        this.email = email;
    }

    public String getPhone() {
        return phone;
    }

    public void setPhone(String phone) {
        this.phone = phone;
    }

    public String getProduct() {
        return product;
    }

    public void setProduct(String product) {
        this.product = product;
    }

    public int getPolicyCount() {
        return policyCount;
    }

    public void setPolicyCount(int policyCount) {
        this.policyCount = policyCount;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getColor() {
        return color;
    }

    public void setColor(String color) {
        this.color = color;
    }

    public int getDisplayOrder() {
        return displayOrder;
    }

    public void setDisplayOrder(int displayOrder) {
        this.displayOrder = displayOrder;
    }

    public String getKycStatus() {
        return kycStatus;
    }

    public void setKycStatus(String kycStatus) {
        this.kycStatus = kycStatus;
    }

    public String getLoginUsername() {
        return loginUsername;
    }

    public void setLoginUsername(String loginUsername) {
        this.loginUsername = loginUsername;
    }

    public String getPoiType() {
        return poiType;
    }

    public String getPartyKind() {
        return partyKind == null ? "PERSON" : partyKind;
    }

    public void setPartyKind(String partyKind) {
        this.partyKind = partyKind;
    }

    public void setPoiType(String poiType) {
        this.poiType = poiType;
    }

    public String getPoiNumber() {
        return poiNumber;
    }

    public void setPoiNumber(String poiNumber) {
        this.poiNumber = poiNumber;
    }

    public LocalDate getDateOfBirth() {
        return dateOfBirth;
    }

    public void setDateOfBirth(LocalDate dateOfBirth) {
        this.dateOfBirth = dateOfBirth;
    }

    public String getEddStatus() {
        return eddStatus;
    }

    public void setEddStatus(String eddStatus) {
        this.eddStatus = eddStatus;
    }

    public String getKycRejectionReason() {
        return kycRejectionReason;
    }

    public void setKycRejectionReason(String kycRejectionReason) {
        this.kycRejectionReason = kycRejectionReason;
    }

    public String getEddRejectionReason() {
        return eddRejectionReason;
    }

    public void setEddRejectionReason(String eddRejectionReason) {
        this.eddRejectionReason = eddRejectionReason;
    }

    public String getDuplicateReview() {
        return duplicateReview;
    }

    /** NS-14: who added the record (a staff username, or the customer's own login for self sign-up). */
    @Column(name = "onboarded_by", length = 100)
    private String onboardedBy;

    public String getOnboardedBy() {
        return onboardedBy;
    }

    public void setOnboardedBy(String onboardedBy) {
        this.onboardedBy = onboardedBy;
    }

    /** NS-15: INVITED until the customer sets their own password from the invite, then ACTIVE; null with no login. */
    @Column(name = "portal_access", length = 20)
    private String portalAccess;

    public String getPortalAccess() {
        return portalAccess;
    }

    public void setPortalAccess(String portalAccess) {
        this.portalAccess = portalAccess;
    }

    public void setDuplicateReview(String duplicateReview) {
        this.duplicateReview = duplicateReview;
    }

    public long getRowVersion() {
        return rowVersion;
    }
}
