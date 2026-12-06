package com.nsure.compliance;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsure.audit.evidence.EvidenceChain;
import com.nsure.common.exception.ConflictException;
import com.nsure.common.exception.InvalidFieldException;
import com.nsure.common.exception.NotFoundException;
import com.nsure.portfolio.CustomerAccount;
import com.nsure.portfolio.InsuranceClaim;
import com.nsure.portfolio.InsurancePolicy;
import com.nsure.security.domain.AppUser;
import com.nsure.security.exception.NoAuthorizationException;
import com.nsure.security.service.PlatformSecurityContext;
import jakarta.persistence.EntityManager;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * NS-SH11-006: privacy requests and fraud review routing.
 *
 * <p>Privacy (data-subject) requests: access, portability, correction, erasure, restriction or objection, logged with
 * the channel and a due date ({@code nsure.privacy.response-days}, demo 30, pending the insurer's legal basis), the
 * requester's identity verified before anything is disclosed, and decided (fulfilled or refused with the legal reason,
 * e.g. records the insurer must keep) by someone other than the person who logged it. An access or portability
 * request produces the data package from the customer's own records.
 *
 * <p>Fraud referrals: any staff member with the authority may refer a claim, policy, application or party with the
 * indicators seen. While a claim's referral is open or under investigation the claim cannot be approved; the outcome
 * (cleared or confirmed) is recorded by someone other than the referrer.
 */
@Service
public class ComplianceService {

    /** Request types whose fulfilment changes the customer's data, so the change that did it is named. */
    static final Set<String> EVIDENCED_TYPES = Set.of("ERASURE", "CORRECTION");
    static final Set<String> PRIVACY_TYPES = Set.of("ACCESS", "PORTABILITY", "CORRECTION", "ERASURE", "RESTRICTION",
            "OBJECTION");
    static final Set<String> CHANNELS = Set.of("PORTAL", "EMAIL", "PHONE", "WALK_IN", "LETTER");
    static final Set<String> SUBJECTS = Set.of("CLAIM", "POLICY", "APPLICATION", "PARTY");
    static final Set<String> OPEN_FRAUD = Set.of("OPEN", "INVESTIGATING");

    private final JdbcTemplate jdbc;
    private final EntityManager em;
    private final PlatformSecurityContext security;
    private final EvidenceChain audit;
    private final int responseDays;
    private final com.nsure.portfolio.ReferenceNumbers references;

    public ComplianceService(JdbcTemplate jdbc, EntityManager em, PlatformSecurityContext security, EvidenceChain audit,
            com.nsure.portfolio.ReferenceNumbers references,
            @Value("${nsure.privacy.response-days:30}") int responseDays) {
        this.jdbc = jdbc;
        this.em = em;
        this.security = security;
        this.audit = audit;
        this.references = references;
        this.responseDays = responseDays;
    }

    // ── privacy requests ──────────────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<Map<String, Object>> privacyRequests(String status) {
        user("MANAGE_PRIVACY_REQUEST", "DECIDE_PRIVACY_REQUEST");
        List<Map<String, Object>> rows = status == null || status.isBlank()
                ? jdbc.queryForList("select * from cmp_privacy_request order by id desc")
                : jdbc.queryForList("select * from cmp_privacy_request where status = ? order by id desc",
                        status.trim().toUpperCase(Locale.ROOT));
        return rows.stream().map(ComplianceService::privacyView).toList();
    }

    /** {customerRef, requestType, channel, detail?, receivedOn?}: logs a request and its statutory due date. */
    @Transactional
    public Map<String, Object> logPrivacyRequest(JsonNode body) {
        AppUser user = user("MANAGE_PRIVACY_REQUEST");
        CustomerAccount customer = customer(required(body, "customerRef"));
        String type = required(body, "requestType").toUpperCase(Locale.ROOT);
        if (!PRIVACY_TYPES.contains(type)) {
            throw new InvalidFieldException("requestType", "requestType must be one of " + String.join(", ", PRIVACY_TYPES)
                    + ".");
        }
        String channel = required(body, "channel").toUpperCase(Locale.ROOT);
        if (!CHANNELS.contains(channel)) {
            throw new InvalidFieldException("channel", "channel must be one of " + String.join(", ", CHANNELS) + ".");
        }
        LocalDate received = optionalDate(body, "receivedOn");
        LocalDate today = com.nsure.common.BusinessTime.today();
        if (received == null) {
            received = today;
        } else if (received.isAfter(today)) {
            throw new IllegalArgumentException("A request cannot be received in the future.");
        }
        String ref = nextRef("cmp_privacy_request", "PRV-");
        jdbc.update("insert into cmp_privacy_request (record_ref, customer_ref, request_type, channel, detail, received_on,"
                        + " due_on, status, created_by, created_at) values (?, ?, ?, ?, ?, ?, ?, 'OPEN', ?, ?)",
                ref, customer.getRef(), type, channel, clip(text(body, "detail"), 1000), received,
                received.plusDays(responseDays), user.getUsername(), LocalDateTime.now());
        audit.record(user.getUsername(), "Privacy request logged", "PrivacyRequest", ref, type + " for "
                + customer.getRef() + " via " + channel);
        return privacyView(privacy(ref));
    }

    /** {method}: the requester's identity was verified (e.g. ID document seen, verified contact, portal sign-in). */
    @Transactional
    public Map<String, Object> verifyIdentity(String ref, JsonNode body) {
        AppUser user = user("MANAGE_PRIVACY_REQUEST");
        Map<String, Object> row = privacy(ref);
        requireOpen(row, ref);
        String method = required(body, "method");
        if (method.length() < 5) {
            throw new IllegalArgumentException("Say how the identity was verified (at least 5 characters).");
        }
        jdbc.update("update cmp_privacy_request set identity_method = ?, identity_verified_by = ?, identity_verified_at = ?,"
                + " status = 'IN_PROGRESS' where record_ref = ?", clip(method, 60), user.getUsername(), LocalDateTime.now(),
                ref);
        audit.record(user.getUsername(), "Privacy requester verified", "PrivacyRequest", ref, method);
        return privacyView(privacy(ref));
    }

    /**
     * The data package for an access or portability request: the customer's own record, policies, claims and
     * messages. Only once the requester's identity is verified; every release is audit evidence.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> dataPackage(String ref) {
        AppUser user = user("MANAGE_PRIVACY_REQUEST", "DECIDE_PRIVACY_REQUEST");
        Map<String, Object> row = privacy(ref);
        String type = (String) col(row, "request_type");
        if (!Set.of("ACCESS", "PORTABILITY").contains(type)) {
            throw new IllegalArgumentException(ref + " is a " + type.toLowerCase(Locale.ROOT)
                    + " request; only access and portability requests release a data package.");
        }
        if (col(row, "identity_verified_by") == null) {
            throw new ConflictException("Verify the requester's identity before releasing any data for " + ref + ".");
        }
        CustomerAccount c = customer((String) col(row, "customer_ref"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("request", ref);
        out.put("generatedAt", LocalDateTime.now());
        Map<String, Object> person = new LinkedHashMap<>();
        person.put("customerRef", c.getRef());
        person.put("name", c.getName());
        person.put("email", c.getEmail());
        person.put("phone", c.getPhone());
        person.put("dateOfBirth", c.getDateOfBirth());
        person.put("status", c.getStatus());
        person.put("kycStatus", c.getKycStatus());
        out.put("customer", person);
        List<Map<String, Object>> policies = new ArrayList<>();
        List<String> policyRefs = new ArrayList<>();
        for (InsurancePolicy p : em.createQuery("select p from InsurancePolicy p where p.customerRef = :c order by p.id",
                InsurancePolicy.class).setParameter("c", c.getRef()).getResultList()) {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("policyRef", p.getRef());
            v.put("product", p.getProduct());
            v.put("plan", p.getTier());
            v.put("status", p.getStatus());
            v.put("coverStart", p.getCoverStartDate());
            v.put("sumAssured", p.getAmount());
            v.put("premium", p.getPremium());
            policies.add(v);
            policyRefs.add(p.getRef());
        }
        out.put("policies", policies);
        List<Map<String, Object>> claims = new ArrayList<>();
        if (!policyRefs.isEmpty()) {
            for (InsuranceClaim cl : em.createQuery("select c from InsuranceClaim c where c.policyRef in :refs"
                    + " order by c.id", InsuranceClaim.class).setParameter("refs", policyRefs).getResultList()) {
                Map<String, Object> v = new LinkedHashMap<>();
                v.put("claimRef", cl.getRef());
                v.put("policyRef", cl.getPolicyRef());
                v.put("claimType", cl.getClaimType());
                v.put("eventDate", cl.getEventDate());
                v.put("status", cl.getStatus());
                v.put("amount", cl.getAmount());
                claims.add(v);
            }
        }
        out.put("claims", claims);
        out.put("messages", jdbc.queryForList("select record_ref, channel, subject, status, created_at from com_message"
                + " where customer_ref = ? order by id", c.getRef()));
        out.put("note", "Medical evidence and third parties' data are released only through the secure portal after a"
                + " separate review; they are not part of this package.");
        audit.record(user.getUsername(), "Privacy data package released", "PrivacyRequest", ref, policies.size()
                + " policies, " + claims.size() + " claims for " + c.getRef());
        return out;
    }

    /** {outcome FULFILLED|REFUSED|PARTLY_FULFILLED, reason}: decided by someone other than the person who logged it. */
    @Transactional
    public Map<String, Object> decidePrivacyRequest(String ref, JsonNode body) {
        AppUser user = user("DECIDE_PRIVACY_REQUEST");
        Map<String, Object> row = privacy(ref);
        requireOpen(row, ref);
        if (user.getUsername().equalsIgnoreCase((String) col(row, "created_by"))) {
            throw new NoAuthorizationException("You logged " + ref + ", so someone else must decide it.");
        }
        String outcome = required(body, "outcome").toUpperCase(Locale.ROOT);
        if (!Set.of("FULFILLED", "REFUSED", "PARTLY_FULFILLED").contains(outcome)) {
            throw new InvalidFieldException("outcome", "outcome must be FULFILLED, PARTLY_FULFILLED or REFUSED.");
        }
        if (!"REFUSED".equals(outcome) && col(row, "identity_verified_by") == null) {
            throw new ConflictException("The requester's identity is not verified, so " + ref + " can only be refused.");
        }
        String reason = required(body, "reason");
        if (reason.length() < 10) {
            throw new IllegalArgumentException("Give the reason and legal basis for the decision (at least 10 characters).");
        }
        // An erasure or correction is carried out through the usual controlled changes (a contact change, an
        // endorsement, a data clean-up), not by this case. Fulfilling one names that change, and an erasure also says
        // what was removed and what the law requires the insurer to keep, so the decision can be checked.
        String type = String.valueOf(col(row, "request_type"));
        String actionRef = text(body, "actionRef");
        String retained = text(body, "retained");
        boolean changesData = EVIDENCED_TYPES.contains(type) && !"REFUSED".equals(outcome);
        if (changesData && (actionRef == null || actionRef.isBlank())) {
            throw new InvalidFieldException("actionRef", "Name the change that carried out this " + type.toLowerCase(Locale.ROOT)
                    + " (e.g. the contact change or endorsement reference) before marking it " + outcome.toLowerCase(Locale.ROOT)
                    .replace('_', ' ') + ".");
        }
        if (changesData && "ERASURE".equals(type) && (retained == null || retained.trim().length() < 10)) {
            throw new InvalidFieldException("retained", "Say what was removed and what is kept by law (at least 10"
                    + " characters), e.g. marketing consent removed; policy and claim records kept for the retention period.");
        }
        jdbc.update("update cmp_privacy_request set status = 'CLOSED', outcome = ?, decision_reason = ?, decided_by = ?,"
                + " decided_at = ?, action_ref = ?, retained_note = ? where record_ref = ?", outcome, clip(reason, 1000),
                user.getUsername(), LocalDateTime.now(), changesData ? clip(actionRef.trim(), 60) : null,
                changesData && retained != null ? clip(retained.trim(), 1000) : null, ref);
        audit.record(user.getUsername(), "Privacy request decided", "PrivacyRequest", ref, outcome + ": " + reason
                + (changesData ? " [carried out by " + actionRef.trim() + "]" : ""));
        return privacyView(privacy(ref));
    }

    // ── fraud referrals ───────────────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<Map<String, Object>> fraudReferrals(String subjectRef) {
        user("MANAGE_FRAUD_REFERRAL");
        List<Map<String, Object>> rows = subjectRef == null || subjectRef.isBlank()
                ? jdbc.queryForList("select * from cmp_fraud_referral order by id desc")
                : jdbc.queryForList("select * from cmp_fraud_referral where subject_ref = ? order by id desc",
                        subjectRef.trim());
        return rows.stream().map(ComplianceService::fraudView).toList();
    }

    /** {subjectType CLAIM|POLICY|APPLICATION|PARTY, subjectRef, indicators}: refers a case for fraud review. */
    @Transactional
    public Map<String, Object> refer(JsonNode body) {
        AppUser user = security.authenticatedUser();
        if (!user.hasPermissionTo("MANAGE_FRAUD_REFERRAL") && !user.hasPermissionTo("ASSESS_CLAIM")
                && !user.hasPermissionTo("UNDERWRITE_APPLICATION")) {
            throw new NoAuthorizationException("You may not raise fraud referrals.");
        }
        String type = required(body, "subjectType").toUpperCase(Locale.ROOT);
        if (!SUBJECTS.contains(type)) {
            throw new InvalidFieldException("subjectType", "subjectType must be CLAIM, POLICY, APPLICATION or PARTY.");
        }
        String subject = required(body, "subjectRef").toUpperCase(Locale.ROOT);
        String table = switch (type) {
            case "CLAIM" -> "ins_claim";
            case "POLICY" -> "ins_policy";
            case "APPLICATION" -> "ins_application";
            default -> "ins_customer";
        };
        Integer exists = jdbc.queryForObject("select count(*) from " + table + " where record_ref = ?", Integer.class,
                subject);
        if (exists == null || exists == 0) {
            throw new NotFoundException(type.toLowerCase(Locale.ROOT) + " " + subject + " not found");
        }
        Integer open = jdbc.queryForObject("select count(*) from cmp_fraud_referral where subject_type = ? and"
                + " subject_ref = ? and status in ('OPEN', 'INVESTIGATING')", Integer.class, type, subject);
        if (open != null && open > 0) {
            throw new ConflictException(subject + " already has an open fraud referral.");
        }
        String indicators = required(body, "indicators");
        if (indicators.length() < 10) {
            throw new IllegalArgumentException("Describe the indicators seen (at least 10 characters).");
        }
        String ref = nextRef("cmp_fraud_referral", "FRD-");
        jdbc.update("insert into cmp_fraud_referral (record_ref, subject_type, subject_ref, indicators, status, raised_by,"
                + " raised_at) values (?, ?, ?, ?, 'OPEN', ?, ?)", ref, type, subject, clip(indicators, 1000),
                user.getUsername(), LocalDateTime.now());
        audit.record(user.getUsername(), "Fraud referral raised", "FraudReferral", ref, type + " " + subject);
        return fraudView(fraud(ref));
    }

    /** {assignedTo?}: an investigator takes the referral. */
    @Transactional
    public Map<String, Object> investigate(String ref, JsonNode body) {
        AppUser user = user("MANAGE_FRAUD_REFERRAL");
        Map<String, Object> row = fraud(ref);
        if (!"OPEN".equals(col(row, "status"))) {
            throw new ConflictException(ref + " is " + col(row, "status") + ".");
        }
        String assignee = text(body, "assignedTo");
        jdbc.update("update cmp_fraud_referral set status = 'INVESTIGATING', assigned_to = ? where record_ref = ?",
                assignee == null ? user.getUsername() : clip(assignee, 100), ref);
        return fraudView(fraud(ref));
    }

    /** {outcome CLEARED|CONFIRMED, note}: concluded by someone other than the referrer. */
    @Transactional
    public Map<String, Object> conclude(String ref, JsonNode body) {
        AppUser user = user("MANAGE_FRAUD_REFERRAL");
        Map<String, Object> row = fraud(ref);
        if (!OPEN_FRAUD.contains(String.valueOf(col(row, "status")))) {
            throw new ConflictException(ref + " is already " + col(row, "status") + ".");
        }
        if (user.getUsername().equalsIgnoreCase((String) col(row, "raised_by"))) {
            throw new NoAuthorizationException("You raised " + ref + ", so someone else must conclude it.");
        }
        String outcome = required(body, "outcome").toUpperCase(Locale.ROOT);
        if (!Set.of("CLEARED", "CONFIRMED").contains(outcome)) {
            throw new InvalidFieldException("outcome", "outcome must be CLEARED or CONFIRMED.");
        }
        String note = required(body, "note");
        if (note.length() < 10) {
            throw new IllegalArgumentException("Record the investigation outcome (at least 10 characters).");
        }
        jdbc.update("update cmp_fraud_referral set status = ?, outcome_note = ?, decided_by = ?, decided_at = ?"
                + " where record_ref = ?", outcome, clip(note, 1000), user.getUsername(), LocalDateTime.now(), ref);
        audit.record(user.getUsername(), "Fraud referral " + outcome.toLowerCase(Locale.ROOT), "FraudReferral", ref, note);
        return fraudView(fraud(ref));
    }

    /** The open fraud referral that holds a claim, or null (used by claim approval). */
    public String openReferralOnClaim(String claimRef) {
        List<String> refs = jdbc.queryForList("select record_ref from cmp_fraud_referral where subject_type = 'CLAIM'"
                + " and subject_ref = ? and status in ('OPEN', 'INVESTIGATING')", String.class, claimRef);
        return refs.isEmpty() ? null : refs.get(0);
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────

    private Map<String, Object> privacy(String ref) {
        List<Map<String, Object>> rows = jdbc.queryForList("select * from cmp_privacy_request where record_ref = ?", ref);
        if (rows.isEmpty()) {
            throw new NotFoundException("Privacy request " + ref + " not found");
        }
        return rows.get(0);
    }

    private Map<String, Object> fraud(String ref) {
        List<Map<String, Object>> rows = jdbc.queryForList("select * from cmp_fraud_referral where record_ref = ?", ref);
        if (rows.isEmpty()) {
            throw new NotFoundException("Fraud referral " + ref + " not found");
        }
        return rows.get(0);
    }

    private static void requireOpen(Map<String, Object> row, String ref) {
        if ("CLOSED".equals(col(row, "status"))) {
            throw new ConflictException(ref + " is already decided.");
        }
    }

    private CustomerAccount customer(String ref) {
        return em.createQuery("select c from CustomerAccount c where c.ref = :ref", CustomerAccount.class)
                .setParameter("ref", ref.trim().toUpperCase(Locale.ROOT)).getResultStream().findFirst()
                .orElseThrow(() -> new NotFoundException("Customer " + ref + " not found"));
    }

    private static Map<String, Object> privacyView(Map<String, Object> r) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("ref", col(r, "record_ref"));
        v.put("customerRef", col(r, "customer_ref"));
        v.put("requestType", col(r, "request_type"));
        v.put("channel", col(r, "channel"));
        v.put("detail", col(r, "detail"));
        v.put("receivedOn", String.valueOf(col(r, "received_on")));
        v.put("dueOn", String.valueOf(col(r, "due_on")));
        Object due = col(r, "due_on");
        v.put("overdue", !"CLOSED".equals(col(r, "status")) && due != null
                && java.sql.Date.valueOf(com.nsure.common.BusinessTime.today()).after((java.util.Date) due));
        v.put("status", col(r, "status"));
        v.put("identityMethod", col(r, "identity_method"));
        v.put("identityVerifiedBy", col(r, "identity_verified_by"));
        v.put("outcome", col(r, "outcome"));
        v.put("decisionReason", col(r, "decision_reason"));
        v.put("decidedBy", col(r, "decided_by"));
        v.put("actionRef", col(r, "action_ref"));
        v.put("retained", col(r, "retained_note"));
        v.put("createdBy", col(r, "created_by"));
        return v;
    }

    private static Map<String, Object> fraudView(Map<String, Object> r) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("ref", col(r, "record_ref"));
        v.put("subjectType", col(r, "subject_type"));
        v.put("subjectRef", col(r, "subject_ref"));
        v.put("indicators", col(r, "indicators"));
        v.put("status", col(r, "status"));
        v.put("assignedTo", col(r, "assigned_to"));
        v.put("outcomeNote", col(r, "outcome_note"));
        v.put("raisedBy", col(r, "raised_by"));
        v.put("decidedBy", col(r, "decided_by"));
        return v;
    }

    private static Object col(Map<String, Object> row, String name) {
        Object v = row.get(name);
        return v != null ? v : row.get(name.toUpperCase(Locale.ROOT));
    }

    private String nextRef(String table, String prefix) {
        return references.next(prefix, 5, () -> {
            Integer count = jdbc.queryForObject("select count(*) from " + table, Integer.class);
            return count == null ? 0 : count;
        });
    }

    private AppUser user(String... anyOf) {
        AppUser user = security.authenticatedUser();
        for (String code : anyOf) {
            if (user.hasPermissionTo(code)) {
                return user;
            }
        }
        user.validateHasPermissionTo(anyOf[0]);
        return user;
    }

    private static String required(JsonNode body, String field) {
        String v = text(body, field);
        if (v == null) {
            throw new InvalidFieldException(field, field + " is required.");
        }
        return v;
    }

    private static String text(JsonNode body, String field) {
        if (body == null || !body.hasNonNull(field)) {
            return null;
        }
        String v = body.get(field).asText().trim();
        return v.isEmpty() ? null : v;
    }

    private static LocalDate optionalDate(JsonNode body, String field) {
        String v = text(body, field);
        if (v == null) {
            return null;
        }
        try {
            return LocalDate.parse(v);
        } catch (java.time.format.DateTimeParseException e) {
            throw new InvalidFieldException(field, field + " must be yyyy-MM-dd.");
        }
    }

    private static String clip(String v, int max) {
        return v == null || v.length() <= max ? v : v.substring(0, max);
    }
}
