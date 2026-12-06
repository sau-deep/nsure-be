package com.nsure.reinsurance;

import com.nsure.common.Money;
import com.nsure.group.InvoiceLine;
import com.nsure.security.service.PlatformSecurityContext;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * NS-SH07-003: a scheme cession is also kept per member and benefit, so a later endorsement does not replace the
 * history of who was ceded. Premium rows follow the invoice lines; a paid group claim follows the member and benefit
 * on the payment. No approved treaty means no row (the scheme-level rule is unchanged).
 */
@Service
public class MemberCessions {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private final EntityManager em;
    private final PlatformSecurityContext security;

    public MemberCessions(EntityManager em, PlatformSecurityContext security) {
        this.em = em;
        this.security = security;
    }

    @Transactional
    public void splitPremium(String invoiceRef, String schemeRef, Treaty treaty, LocalDate on) {
        if (invoiceRef == null || treaty == null || treaty.getCededPercent() == null || treaty.getCededPercent().signum() <= 0) {
            return;
        }
        BigDecimal share = treaty.getCededPercent().divide(HUNDRED, 6, RoundingMode.HALF_UP);
        List<InvoiceLine> lines = em.createQuery("select l from InvoiceLine l where l.invoice.ref = :ref", InvoiceLine.class)
                .setParameter("ref", invoiceRef).getResultList();
        // Each member's share is rounded to the cent; the rounding left over is put on the largest line so the member
        // rows add up to the scheme-level cession (premium × share, rounded once), not a cent or two either side.
        List<InvoiceLine> priced = lines.stream().filter(l -> l.getPremium() != null && l.getPremium().signum() != 0)
                .toList();
        BigDecimal total = priced.stream().map(InvoiceLine::getPremium).reduce(BigDecimal.ZERO, BigDecimal::add)
                .multiply(share).setScale(2, RoundingMode.HALF_UP);
        Map<InvoiceLine, BigDecimal> ceded = new LinkedHashMap<>();
        for (InvoiceLine line : priced) {
            ceded.put(line, line.getPremium().multiply(share).setScale(2, RoundingMode.HALF_UP));
        }
        BigDecimal leftOver = total.subtract(ceded.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add));
        if (leftOver.signum() != 0 && !priced.isEmpty()) {
            InvoiceLine largest = priced.stream().max(java.util.Comparator.comparing(InvoiceLine::getPremium)).get();
            ceded.merge(largest, leftOver, BigDecimal::add);
        }
        for (Map.Entry<InvoiceLine, BigDecimal> e : ceded.entrySet()) {
            InvoiceLine line = e.getKey();
            // The line's own benefit: today the invoice charges per category (one rate for the category's cover).
            String benefit = line.getBenefitCode() != null ? line.getBenefitCode()
                    : line.getCategoryCode() != null ? line.getCategoryCode() : "GLA";
            write("PREMIUM", invoiceRef, schemeRef, line.getMemberKey(), benefit, treaty.getRef(), line.getPremium(),
                    e.getValue(), share, on);
        }
    }

    @Transactional
    public void recordClaim(String claimRef, String schemeRef, String memberKey, String benefit, BigDecimal gross,
            Treaty treaty, LocalDate on) {
        if (claimRef == null || schemeRef == null || memberKey == null || treaty == null
                || treaty.getCededPercent() == null || treaty.getCededPercent().signum() <= 0 || gross == null) {
            return;
        }
        BigDecimal share = treaty.getCededPercent().divide(HUNDRED, 6, RoundingMode.HALF_UP);
        write("CLAIM", claimRef, schemeRef, memberKey, benefit == null ? "GLA" : benefit, treaty.getRef(), gross,
                gross.multiply(share).setScale(2, RoundingMode.HALF_UP), share, on);
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list(String schemeRef) {
        security.authenticatedUser().validateHasPermissionTo("READ_REINSURANCE");
        String jpql = "select c from MemberCession c" + (schemeRef == null || schemeRef.isBlank() ? "" : " where c.schemeRef = :s")
                + " order by c.id desc";
        var query = em.createQuery(jpql, MemberCession.class);
        if (schemeRef != null && !schemeRef.isBlank()) {
            query.setParameter("s", schemeRef.trim());
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (MemberCession c : query.setMaxResults(200).getResultList()) {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("ref", c.getRef());
            v.put("schemeRef", c.getSchemeRef());
            v.put("memberKey", c.getMemberKey());
            v.put("benefit", c.getBenefitCode());
            v.put("treatyRef", c.getTreatyRef());
            v.put("sourceKind", c.getSourceKind());
            v.put("sourceRef", c.getSourceRef());
            v.put("grossAmount", c.getGrossAmount());
            v.put("cededAmount", c.getCededAmount());
            v.put("cededShare", c.getCededShare());
            v.put("eventDate", c.getEventDate());
            out.add(v);
        }
        return out;
    }

    private void write(String kind, String sourceRef, String schemeRef, String memberKey, String benefit, String treatyRef,
            BigDecimal gross, BigDecimal ceded, BigDecimal share, LocalDate on) {
        boolean exists = !em.createQuery("select c.id from MemberCession c where c.sourceKind = :k and c.sourceRef = :s"
                        + " and c.memberKey = :m and c.benefitCode = :b", Long.class)
                .setParameter("k", kind).setParameter("s", sourceRef).setParameter("m", memberKey)
                .setParameter("b", benefit).setMaxResults(1).getResultList().isEmpty();
        if (exists || gross == null || gross.signum() == 0) {
            return;
        }
        MemberCession row = new MemberCession(schemeRef, memberKey, benefit, treatyRef, kind, sourceRef, Money.of(gross),
                ceded, share, on == null ? LocalDate.now() : on);
        em.persist(row);
        em.flush();
        row.numbered();
    }

    /** One member's share of one premium invoice line or one paid group claim. */
    @jakarta.persistence.Entity(name = "MemberCession")
    @jakarta.persistence.Table(name = "ri_member_cession")
    public static class MemberCession {
        @jakarta.persistence.Id
        @jakarta.persistence.GeneratedValue(strategy = jakarta.persistence.GenerationType.IDENTITY)
        private Long id;

        @jakarta.persistence.Column(name = "record_ref", nullable = false, unique = true, length = 20)
        private String ref;

        @jakarta.persistence.Column(name = "scheme_ref", nullable = false, length = 20)
        private String schemeRef;

        @jakarta.persistence.Column(name = "member_key", nullable = false, length = 40)
        private String memberKey;

        @jakarta.persistence.Column(name = "benefit_code", nullable = false, length = 40)
        private String benefitCode;

        @jakarta.persistence.Column(name = "treaty_ref", nullable = false, length = 20)
        private String treatyRef;

        @jakarta.persistence.Column(name = "source_kind", nullable = false, length = 20)
        private String sourceKind;

        @jakarta.persistence.Column(name = "source_ref", nullable = false, length = 20)
        private String sourceRef;

        @jakarta.persistence.Column(name = "gross_amount", nullable = false, precision = 19, scale = 2)
        private BigDecimal grossAmount;

        @jakarta.persistence.Column(name = "ceded_amount", nullable = false, precision = 19, scale = 2)
        private BigDecimal cededAmount;

        @jakarta.persistence.Column(name = "ceded_share", nullable = false, precision = 9, scale = 6)
        private BigDecimal cededShare;

        @jakarta.persistence.Column(name = "event_date", nullable = false)
        private LocalDate eventDate;

        @jakarta.persistence.Column(name = "created_at", nullable = false)
        private LocalDateTime createdAt;

        protected MemberCession() {
        }

        MemberCession(String schemeRef, String memberKey, String benefitCode, String treatyRef, String sourceKind,
                String sourceRef, BigDecimal grossAmount, BigDecimal cededAmount, BigDecimal cededShare, LocalDate eventDate) {
            this.ref = "TMP-" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            this.schemeRef = schemeRef;
            this.memberKey = memberKey;
            this.benefitCode = benefitCode;
            this.treatyRef = treatyRef;
            this.sourceKind = sourceKind;
            this.sourceRef = sourceRef;
            this.grossAmount = grossAmount;
            this.cededAmount = cededAmount;
            this.cededShare = cededShare;
            this.eventDate = eventDate;
            this.createdAt = LocalDateTime.now();
        }

        void numbered() {
            this.ref = String.format("MCS-%05d", id);
        }

        public String getRef() {
            return ref;
        }

        public String getSchemeRef() {
            return schemeRef;
        }

        public String getMemberKey() {
            return memberKey;
        }

        public String getBenefitCode() {
            return benefitCode;
        }

        public String getTreatyRef() {
            return treatyRef;
        }

        public String getSourceKind() {
            return sourceKind;
        }

        public String getSourceRef() {
            return sourceRef;
        }

        public BigDecimal getGrossAmount() {
            return grossAmount;
        }

        public BigDecimal getCededAmount() {
            return cededAmount;
        }

        public BigDecimal getCededShare() {
            return cededShare;
        }

        public LocalDate getEventDate() {
            return eventDate;
        }
    }
}
