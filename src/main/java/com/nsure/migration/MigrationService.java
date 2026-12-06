package com.nsure.migration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nsure.audit.evidence.EvidenceChain;
import com.nsure.common.exception.ConflictException;
import com.nsure.common.exception.InvalidFieldException;
import com.nsure.common.exception.NotFoundException;
import com.nsure.portfolio.CoverEpisodes;
import com.nsure.portfolio.CustomerAccount;
import com.nsure.portfolio.InsuranceClaim;
import com.nsure.portfolio.InsurancePolicy;
import com.nsure.portfolio.PortfolioService;
import com.nsure.portfolio.ReferenceNumbers;
import com.nsure.security.domain.AppUser;
import com.nsure.security.exception.NoAuthorizationException;
import com.nsure.security.service.PlatformSecurityContext;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * NS-DAT-001 / NS-MIG-001: the external identifier cross-reference and staged legacy data loads.
 *
 * <p>Cross-reference: a source system's identifier for a customer, policy or other record maps to exactly one Nsure
 * reference ({@code ref_external_id}, unique per system, entity type and id), so a legacy number is looked up, never
 * re-keyed, and a Nsure number is never reused for another record.
 *
 * <p>Migration: a batch of legacy rows is staged and validated row by row (staging is the rehearsal: it reports how
 * many rows would load and how many are already mapped from an earlier run, and changes nothing live). A different
 * person commits it; the commit loads each valid row through the same service a user would (so every rule applies),
 * records the cross-reference, skips rows already mapped (a re-run loads nothing twice) and returns the
 * reconciliation: source rows = loaded + skipped + rejected.
 */
@Service
public class MigrationService {

    static final Set<String> ENTITY_TYPES = Set.of("CUSTOMER", "POLICY", "CLAIM", "INTERMEDIARY", "SCHEME", "MEMBER");
    static final Set<String> LOADABLE = Set.of("CUSTOMER", "POLICY", "CLAIM");
    private static final DateTimeFormatter DISPLAY = DateTimeFormatter.ofPattern("dd MMM yyyy", Locale.ENGLISH);
    private static final Set<String> POLICY_STATUSES = Set.of("Active", "Lapsed", "Cancelled", "Expired",
            "Pending Payment", "Grace", "Terminated");
    private static final Set<String> CLAIM_STATUSES = Set.of("Closed", "Notified", "Paid", "Approved", "Rejected",
            "Under Review");
    private static final Pattern SYSTEM = Pattern.compile("[A-Z0-9_-]{2,40}");
    private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    private static final int MAX_ROWS = 5000;

    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;
    private final EvidenceChain audit;
    private final PortfolioService portfolio;
    private final ObjectMapper mapper;
    private final EntityManager em;
    private final ReferenceNumbers references;
    private final CoverEpisodes episodes;

    public MigrationService(JdbcTemplate jdbc, PlatformSecurityContext security, EvidenceChain audit,
            PortfolioService portfolio, ObjectMapper mapper, EntityManager em, ReferenceNumbers references,
            CoverEpisodes episodes) {
        this.jdbc = jdbc;
        this.security = security;
        this.audit = audit;
        this.portfolio = portfolio;
        this.mapper = mapper;
        this.em = em;
        this.references = references;
        this.episodes = episodes;
    }

    // ── external identifiers ──────────────────────────────────────────────────────────────────────

    /** By {system, externalId[, entityType]} (what does this legacy id map to) or by {entityRef} (all its ids). */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> externalIds(String system, String externalId, String entityType, String entityRef) {
        user("MIGRATE_DATA", "READ_CUSTOMER");
        if (entityRef != null && !entityRef.isBlank()) {
            return rows(jdbc.queryForList("select * from ref_external_id where entity_ref = ? order by id",
                    entityRef.trim().toUpperCase(Locale.ROOT)));
        }
        if (system == null || externalId == null) {
            throw new IllegalArgumentException("Look up by system and externalId, or by entityRef.");
        }
        return rows(entityType == null || entityType.isBlank()
                ? jdbc.queryForList("select * from ref_external_id where source_system = ? and external_id = ?",
                        system.trim().toUpperCase(Locale.ROOT), externalId.trim())
                : jdbc.queryForList("select * from ref_external_id where source_system = ? and external_id = ? and"
                        + " entity_type = ?", system.trim().toUpperCase(Locale.ROOT), externalId.trim(),
                        entityType.trim().toUpperCase(Locale.ROOT)));
    }

    /** {system, entityType, externalId, entityRef}: maps one identifier by hand (e.g. a reinsurer's policy number). */
    @Transactional
    public Map<String, Object> mapExternalId(JsonNode body) {
        AppUser user = user("MIGRATE_DATA");
        String system = system(required(body, "system"));
        String type = entityType(required(body, "entityType"));
        String externalId = required(body, "externalId");
        String entityRef = required(body, "entityRef").toUpperCase(Locale.ROOT);
        requireEntity(type, entityRef);
        record(system, type, externalId, entityRef, "MANUAL", user.getUsername());
        audit.record(user.getUsername(), "External identifier mapped", "ExternalId", entityRef,
                system + " " + type + " " + externalId);
        return externalIds(system, externalId, type, null).get(0);
    }

    private void record(String system, String type, String externalId, String entityRef, String origin, String actor) {
        try {
            jdbc.update("insert into ref_external_id (source_system, entity_type, external_id, entity_ref, origin,"
                    + " recorded_by, recorded_at) values (?, ?, ?, ?, ?, ?, ?)", system, type, externalId, entityRef,
                    origin, actor, LocalDateTime.now());
        } catch (DuplicateKeyException taken) {
            String existing = jdbc.queryForObject("select entity_ref from ref_external_id where source_system = ? and"
                    + " entity_type = ? and external_id = ?", String.class, system, type, externalId);
            throw new ConflictException(system + " " + type.toLowerCase(Locale.ROOT) + " " + externalId
                    + " is already mapped to " + existing + ".");
        }
    }

    private String mapped(String system, String type, String externalId) {
        List<String> refs = jdbc.queryForList("select entity_ref from ref_external_id where source_system = ? and"
                + " entity_type = ? and external_id = ?", String.class, system, type, externalId);
        return refs.isEmpty() ? null : refs.get(0);
    }

    // ── migration batches ─────────────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<Map<String, Object>> batches() {
        user("MIGRATE_DATA");
        return jdbc.queryForList("select * from mig_batch order by id desc").stream().map(MigrationService::batchView)
                .toList();
    }

    @Transactional(readOnly = true)
    public Map<String, Object> batch(String ref) {
        user("MIGRATE_DATA");
        Map<String, Object> b = find(ref);
        Map<String, Object> v = batchView(b);
        v.put("rows", rows(jdbc.queryForList("select line_no, legacy_id, status, error, target_ref from mig_row where"
                + " batch_id = ? order by line_no", col(b, "id"))));
        return v;
    }

    /**
     * {entityType, sourceSystem, externalBatchId, rows:[…]}: stages and validates a batch without changing anything
     * live. CUSTOMER rows: {legacyId, name, email, phone, dateOfBirth?, poiType?, poiNumber?, partyKind?}. POLICY rows:
     * {legacyId, customerRef|customerLegacyId, product, sumAssured, premium, status?, inceptionDate?}. CLAIM rows:
     * {legacyId, policyRef|policyLegacyId, claimType, amount, status?, eventDate?, description?}. The same system
     * and batch id again returns the batch already staged.
     */
    @Transactional
    public Map<String, Object> stage(JsonNode body) {
        AppUser user = user("MIGRATE_DATA");
        String type = entityType(required(body, "entityType"));
        if (!LOADABLE.contains(type)) {
            throw new IllegalArgumentException("Loading " + type.toLowerCase(Locale.ROOT) + " records is not available"
                    + " yet: map their identifiers with /migration/external-ids. Loadable: " + String.join(", ", LOADABLE)
                    + ".");
        }
        String system = system(required(body, "sourceSystem"));
        String externalBatchId = required(body, "externalBatchId");
        List<String> existing = jdbc.queryForList("select record_ref from mig_batch where source_system = ? and"
                + " external_batch_id = ?", String.class, system, externalBatchId);
        if (!existing.isEmpty()) {
            return batch(existing.get(0));
        }
        JsonNode rows = body.path("rows");
        if (!rows.isArray() || rows.isEmpty()) {
            throw new InvalidFieldException("rows", "A batch needs at least one row.");
        }
        if (rows.size() > MAX_ROWS) {
            throw new IllegalArgumentException("A batch holds at most " + MAX_ROWS + " rows; split the file.");
        }
        List<Object[]> staged = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int valid = 0;
        int invalid = 0;
        int mapped = 0;
        int line = 0;
        for (JsonNode row : rows) {
            line++;
            String legacyId = row.path("legacyId").asText("").trim();
            String error = validate(type, system, row, legacyId, seen);
            String status;
            String target = null;
            if (error != null) {
                status = "INVALID";
                invalid++;
            } else {
                target = mapped(system, type, legacyId);
                status = target == null ? "VALID" : "ALREADY_MAPPED";
                if (target == null) {
                    valid++;
                } else {
                    mapped++;
                }
            }
            String payload;
            try {
                payload = mapper.writeValueAsString(row);
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException(e);
            }
            staged.add(new Object[] {line, legacyId.isEmpty() ? null : legacyId,
                    payload.length() > 2000 ? payload.substring(0, 2000) : payload, status, error, target});
        }
        String hash = sha256(rows.toString());
        Integer count = jdbc.queryForObject("select count(*) from mig_batch", Integer.class);
        String ref = String.format("MIG-%05d", (count == null ? 0 : count) + 1);
        jdbc.update("insert into mig_batch (record_ref, entity_type, source_system, external_batch_id, status, row_count,"
                        + " valid_count, invalid_count, already_mapped_count, content_hash, staged_by, staged_at)"
                        + " values (?, ?, ?, ?, 'STAGED', ?, ?, ?, ?, ?, ?, ?)", ref, type, system, externalBatchId,
                rows.size(), valid, invalid, mapped, hash, user.getUsername(), LocalDateTime.now());
        Long id = jdbc.queryForObject("select id from mig_batch where record_ref = ?", Long.class, ref);
        for (Object[] r : staged) {
            jdbc.update("insert into mig_row (batch_id, line_no, legacy_id, payload, status, error, target_ref)"
                    + " values (?, ?, ?, ?, ?, ?, ?)", id, r[0], r[1], r[2], r[3], r[4], r[5]);
        }
        audit.record(user.getUsername(), "Migration batch staged", "MigrationBatch", ref, system + " " + type + " "
                + externalBatchId + ": " + rows.size() + " rows, " + valid + " to load, " + mapped + " already mapped, "
                + invalid + " rejected");
        return batch(ref);
    }

    /** Commits a staged batch: a different person loads the valid rows and records their cross-references. */
    @Transactional
    public Map<String, Object> commit(String ref) {
        AppUser user = user("MIGRATE_DATA");
        Map<String, Object> b = find(ref);
        if (!"STAGED".equals(col(b, "status"))) {
            throw new ConflictException(ref + " is already " + String.valueOf(col(b, "status")).toLowerCase(Locale.ROOT)
                    + ".");
        }
        if (user.getUsername().equalsIgnoreCase(String.valueOf(col(b, "staged_by")))) {
            throw new NoAuthorizationException("You staged " + ref + ", so someone else must commit it.");
        }
        String system = (String) col(b, "source_system");
        String type = (String) col(b, "entity_type");
        int loaded = 0;
        int skipped = 0;
        for (Map<String, Object> row : jdbc.queryForList("select id, legacy_id, payload, status from mig_row where"
                + " batch_id = ? and status in ('VALID', 'ALREADY_MAPPED') order by line_no", col(b, "id"))) {
            String legacyId = (String) col(row, "legacy_id");
            String already = mapped(system, type, legacyId);
            if (already != null) {
                jdbc.update("update mig_row set status = 'SKIPPED_EXISTING', target_ref = ? where id = ?", already,
                        col(row, "id"));
                skipped++;
                continue;
            }
            ObjectNode create;
            try {
                create = (ObjectNode) mapper.readTree((String) col(row, "payload"));
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException(e);
            }
            create.remove("legacyId");
            String target = switch (type) {
                case "POLICY" -> loadPolicy(system, create);
                case "CLAIM" -> loadClaim(system, create);
                default -> {
                    user.validateHasPermissionTo("CREATE_CUSTOMER");
                    // A legacy identity number someone already holds is loaded and referred for duplicate review.
                    create.put("duplicateReason", "Migrated from " + system + " " + legacyId + " (" + ref + ")");
                    yield portfolio.createCustomer(create).id();
                }
            };
            record(system, type, legacyId, target, ref, user.getUsername());
            jdbc.update("update mig_row set status = 'LOADED', target_ref = ? where id = ?", target, col(row, "id"));
            loaded++;
        }
        jdbc.update("update mig_batch set status = 'COMMITTED', loaded_count = ?, skipped_count = ?, committed_by = ?,"
                + " committed_at = ? where record_ref = ?", loaded, skipped, user.getUsername(), LocalDateTime.now(), ref);
        audit.record(user.getUsername(), "Migration batch committed", "MigrationBatch", ref, loaded + " loaded, "
                + skipped + " already present, " + col(b, "invalid_count") + " rejected");
        return batch(ref);
    }

    /**
     * D17: the source system's opening premium, sum assured and claims against what this system loaded for that
     * source. A zero difference is BALANCED. Any difference is BREAK and is kept.
     */
    @Transactional
    public Map<String, Object> reconcileOpening(JsonNode body) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("MIGRATE_DATA");
        String system = body.path("system").asText("").trim().toUpperCase(Locale.ROOT);
        if (!SYSTEM.matcher(system).matches()) {
            throw new InvalidFieldException("system", "system is required (2-40 letters, digits, _ or -).");
        }
        BigDecimal expectedPremium = moneyOrZero(body, "expectedPremium");
        BigDecimal expectedSum = moneyOrZero(body, "expectedSumAssured");
        BigDecimal expectedClaims = moneyOrZero(body, "expectedClaims");
        BigDecimal premium = sum("InsurancePolicy", "premium", system, "POLICY");
        BigDecimal sumAssured = sum("InsurancePolicy", "amount", system, "POLICY");
        BigDecimal claims = sum("InsuranceClaim", "amount", system, "CLAIM");
        BigDecimal premiumGap = premium.subtract(expectedPremium);
        BigDecimal sumGap = sumAssured.subtract(expectedSum);
        BigDecimal claimGap = claims.subtract(expectedClaims);
        String status = premiumGap.signum() == 0 && sumGap.signum() == 0 && claimGap.signum() == 0 ? "BALANCED" : "BREAK";
        jdbc.update("insert into mig_opening_balance (source_system, expected_premium, actual_premium, premium_gap,"
                + " expected_sum_assured, actual_sum_assured, sum_gap, expected_claims, actual_claims, claim_gap,"
                + " status, recorded_by, recorded_at) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                system, expectedPremium, premium, premiumGap, expectedSum, sumAssured, sumGap, expectedClaims, claims,
                claimGap, status, user.getUsername(), LocalDateTime.now());
        audit.record(user.getUsername(), "Opening balance " + status.toLowerCase(Locale.ROOT), "Migration", system,
                "premium " + premiumGap.toPlainString() + ", sum assured " + sumGap.toPlainString() + ", claims "
                        + claimGap.toPlainString());
        return openingView(system, expectedPremium, premium, premiumGap, expectedSum, sumAssured, sumGap, expectedClaims,
                claims, claimGap, status, user.getUsername());
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> openingBalances() {
        security.authenticatedUser().validateHasPermissionTo("MIGRATE_DATA");
        return jdbc.query("select * from mig_opening_balance order by id desc", (rs, n) -> openingView(
                rs.getString("source_system"), rs.getBigDecimal("expected_premium"), rs.getBigDecimal("actual_premium"),
                rs.getBigDecimal("premium_gap"), rs.getBigDecimal("expected_sum_assured"),
                rs.getBigDecimal("actual_sum_assured"), rs.getBigDecimal("sum_gap"), rs.getBigDecimal("expected_claims"),
                rs.getBigDecimal("actual_claims"), rs.getBigDecimal("claim_gap"), rs.getString("status"),
                rs.getString("recorded_by")));
    }

    private BigDecimal sum(String entity, String field, String system, String type) {
        List<String> refs = jdbc.queryForList("select entity_ref from ref_external_id where source_system = ? and"
                + " entity_type = ?", String.class, system, type);
        if (refs.isEmpty()) {
            return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        }
        BigDecimal total = em.createQuery("select coalesce(sum(e." + field + "), 0) from " + entity
                + " e where e.ref in :refs", BigDecimal.class).setParameter("refs", refs).getSingleResult();
        return total == null ? BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP) : total.setScale(2, RoundingMode.HALF_UP);
    }

    private static BigDecimal moneyOrZero(JsonNode body, String field) {
        String text = body.path(field).asText("").trim();
        if (text.isEmpty()) {
            return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        }
        try {
            return new BigDecimal(text).setScale(2, RoundingMode.HALF_UP);
        } catch (NumberFormatException ex) {
            throw new InvalidFieldException(field, field + " must be an amount.");
        }
    }

    private static Map<String, Object> openingView(String system, BigDecimal expectedPremium, BigDecimal premium,
            BigDecimal premiumGap, BigDecimal expectedSum, BigDecimal sumAssured, BigDecimal sumGap,
            BigDecimal expectedClaims, BigDecimal claims, BigDecimal claimGap, String status, String by) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("system", system);
        row.put("expectedPremium", expectedPremium);
        row.put("actualPremium", premium);
        row.put("premiumGap", premiumGap);
        row.put("expectedSumAssured", expectedSum);
        row.put("actualSumAssured", sumAssured);
        row.put("sumGap", sumGap);
        row.put("expectedClaims", expectedClaims);
        row.put("actualClaims", claims);
        row.put("claimGap", claimGap);
        row.put("status", status);
        row.put("recordedBy", by);
        return row;
    }

    private String validate(String type, String system, JsonNode row, String legacyId, Set<String> seen) {
        String common = legacy(legacyId, seen);
        if (common != null) {
            return common;
        }
        return switch (type) {
            case "POLICY" -> validatePolicy(system, row);
            case "CLAIM" -> validateClaim(system, row);
            default -> validateCustomer(row);
        };
    }

    private static String legacy(String legacyId, Set<String> seen) {
        if (legacyId.isEmpty()) {
            return "legacyId is required";
        }
        if (legacyId.length() > 80) {
            return "legacyId is longer than 80 characters";
        }
        if (!seen.add(legacyId)) {
            return "legacyId " + legacyId + " appears more than once in the batch";
        }
        return null;
    }

    private static String validateCustomer(JsonNode row) {
        if (row.path("name").asText("").isBlank()) {
            return "name is required";
        }
        String dob = row.path("dateOfBirth").asText("").trim();
        if (!dob.isEmpty()) {
            try {
                if (LocalDate.parse(dob).isAfter(com.nsure.common.BusinessTime.today())) {
                    return "dateOfBirth is in the future";
                }
            } catch (java.time.format.DateTimeParseException e) {
                return "dateOfBirth must be yyyy-MM-dd";
            }
        }
        // The same fields a customer record needs when staff create one, so a row that stages also loads.
        String email = row.path("email").asText("").trim();
        if (email.isEmpty()) {
            return "email is required";
        }
        if (!EMAIL.matcher(email).matches()) {
            return "email is not a valid address";
        }
        if (row.path("phone").asText("").isBlank()) {
            return "phone is required";
        }
        String kind = row.path("partyKind").asText("").trim();
        if (!kind.isEmpty() && !kind.equalsIgnoreCase("PERSON") && !kind.equalsIgnoreCase("ORGANISATION")) {
            return "partyKind must be PERSON or ORGANISATION";
        }
        if ("ORGANISATION".equalsIgnoreCase(kind) && !dob.isEmpty()) {
            return "an organisation has no date of birth";
        }
        return null;
    }

    private String validatePolicy(String system, JsonNode row) {
        if (customerOf(system, row) == null) {
            return unresolved(system, row, "Customer", "customerRef", "customerLegacyId", "customers");
        }
        String product = row.path("product").asText("").trim();
        if (product.isEmpty()) {
            return "product is required";
        }
        // A policy sells a catalogue product by its name; one that is not a product would never price or service.
        Integer products = jdbc.queryForObject("select count(*) from ins_product where name = ?", Integer.class, product);
        if (products == null || products == 0) {
            return product + " is not a product. Use the product's name, e.g. Term Life";
        }
        if (money(row, "sumAssured") == null || money(row, "premium") == null) {
            return "sumAssured and premium are required amounts";
        }
        String status = row.path("status").asText("").trim();
        if (!status.isEmpty() && !POLICY_STATUSES.contains(status)) {
            return "status must be one of " + String.join(", ", POLICY_STATUSES);
        }
        return date(row, "inceptionDate");
    }

    private String validateClaim(String system, JsonNode row) {
        if (policyOf(system, row) == null) {
            return unresolved(system, row, "Policy", "policyRef", "policyLegacyId", "policies");
        }
        if (row.path("claimType").asText("").isBlank()) {
            return "claimType is required";
        }
        if (money(row, "amount") == null) {
            return "amount is required";
        }
        String status = row.path("status").asText("").trim();
        if (!status.isEmpty() && !CLAIM_STATUSES.contains(status)) {
            return "status must be one of " + String.join(", ", CLAIM_STATUSES);
        }
        String dated = date(row, "eventDate");
        return dated;
    }

    private String loadPolicy(String system, ObjectNode row) {
        CustomerAccount customer = em.createQuery("select c from CustomerAccount c where c.ref = :ref",
                        CustomerAccount.class)
                .setParameter("ref", customerOf(system, row)).getSingleResult();
        InsurancePolicy policy = new InsurancePolicy();
        policy.setRef(references.next("POL-", 5, () -> references.highest("InsurancePolicy", "POL-")));
        policy.setCustomerRef(customer.getRef());
        policy.setCustomerName(customer.getName());
        policy.setProduct(row.path("product").asText().trim());
        policy.setAmount(money(row, "sumAssured"));
        policy.setPremium(money(row, "premium"));
        String status = row.path("status").asText("").trim();
        policy.setStatus(status.isEmpty() ? "Active" : status);
        LocalDate inception = row.path("inceptionDate").asText("").isBlank() ? com.nsure.common.BusinessTime.today()
                : LocalDate.parse(row.path("inceptionDate").asText().trim());
        policy.setCoverStartDate(inception);
        policy.setRecordDate(inception.format(DISPLAY));
        policy.setDisplayOrder(0);
        policy.setPremiumFrequency("MONTHLY");
        em.persist(policy);
        customer.setPolicyCount(customer.getPolicyCount() + 1);
        if (customer.getProduct() == null || customer.getProduct().isBlank()) {
            customer.setProduct(policy.getProduct());
        }
        if ("Active".equals(policy.getStatus()) || "Grace".equals(policy.getStatus())) {
            episodes.opened(policy, "Migrated opening cover");
        }
        return policy.getRef();
    }

    private String loadClaim(String system, ObjectNode row) {
        String policyRef = policyOf(system, row);
        InsurancePolicy policy = em.createQuery("select p from InsurancePolicy p where p.ref = :ref",
                InsurancePolicy.class).setParameter("ref", policyRef).getSingleResult();
        InsuranceClaim claim = new InsuranceClaim();
        claim.setRef(references.next("CLM-", 5, () -> references.highest("InsuranceClaim", "CLM-")));
        claim.setCustomerRef(policy.getCustomerRef());
        claim.setCustomerName(policy.getCustomerName());
        claim.setProduct(policy.getProduct());
        claim.setPolicyRef(policy.getRef());
        claim.setAmount(money(row, "amount"));
        claim.setPremium(BigDecimal.ZERO.setScale(2));
        String status = row.path("status").asText("").trim();
        claim.setStatus(status.isEmpty() ? "Closed" : status);
        claim.setClaimType(row.path("claimType").asText().trim());
        String description = row.path("description").asText("").trim();
        claim.setDescription(description.isEmpty() ? "Migrated claim" : description);
        String event = row.path("eventDate").asText("").trim();
        claim.setEventDate(event.isEmpty() ? com.nsure.common.BusinessTime.today().toString() : event);
        claim.setRecordDate(com.nsure.common.BusinessTime.today().format(DISPLAY));
        claim.setDisplayOrder(0);
        claim.setProcessingType("Migrated");
        claim.setLodgedAt(LocalDateTime.now().withNano(0));
        em.persist(claim);
        return claim.getRef();
    }

    /** The Nsure customer a policy row names, or null when it names neither a reference nor a mapped legacy id. */
    /** Why a customer or policy the row names was not found: not given, not in Nsure, or not loaded yet. */
    private static String unresolved(String system, JsonNode row, String what, String refField, String legacyField,
            String plural) {
        String ref = row.path(refField).asText("").trim();
        if (!ref.isEmpty()) {
            return what + " " + ref + " is not in Nsure";
        }
        String legacy = row.path(legacyField).asText("").trim();
        if (!legacy.isEmpty()) {
            return what + " " + legacy + " from " + system + " is not loaded yet; load and commit the " + plural
                    + " first";
        }
        return refField + " or " + legacyField + " is required";
    }

    private String customerOf(String system, JsonNode row) {
        String ref = row.path("customerRef").asText("").trim();
        if (!ref.isEmpty()) {
            Integer n = jdbc.queryForObject("select count(*) from ins_customer where record_ref = ?", Integer.class, ref);
            return n != null && n > 0 ? ref : null;
        }
        String legacy = row.path("customerLegacyId").asText("").trim();
        return legacy.isEmpty() ? null : mapped(system, "CUSTOMER", legacy);
    }

    private String policyOf(String system, JsonNode row) {
        String ref = row.path("policyRef").asText("").trim();
        if (!ref.isEmpty()) {
            Integer n = jdbc.queryForObject("select count(*) from ins_policy where record_ref = ?", Integer.class, ref);
            return n != null && n > 0 ? ref : null;
        }
        String legacy = row.path("policyLegacyId").asText("").trim();
        return legacy.isEmpty() ? null : mapped(system, "POLICY", legacy);
    }

    private static BigDecimal money(JsonNode row, String field) {
        String raw = row.path(field).asText("").trim();
        if (raw.isEmpty() || !raw.matches("\\d+(\\.\\d{1,2})?")) {
            return null;
        }
        BigDecimal amount = new BigDecimal(raw).setScale(2, RoundingMode.HALF_UP);
        return amount.signum() < 0 ? null : amount;
    }

    /** Null when the date is absent or valid; an error when it is present and not a date. */
    private static String date(JsonNode row, String field) {
        String raw = row.path(field).asText("").trim();
        if (raw.isEmpty()) {
            return null;
        }
        try {
            LocalDate.parse(raw);
            return null;
        } catch (java.time.format.DateTimeParseException ex) {
            return field + " must be yyyy-MM-dd";
        }
    }

    private void requireEntity(String type, String ref) {
        String table = switch (type) {
            case "CUSTOMER" -> "ins_customer";
            case "POLICY" -> "ins_policy";
            case "CLAIM" -> "ins_claim";
            case "INTERMEDIARY" -> "dist_intermediary";
            case "SCHEME" -> "ins_scheme";
            default -> null;
        };
        if (table == null) {
            return;
        }
        Integer n = jdbc.queryForObject("select count(*) from " + table + " where record_ref = ?", Integer.class, ref);
        if (n == null || n == 0) {
            throw new NotFoundException(type.toLowerCase(Locale.ROOT) + " " + ref + " not found");
        }
    }

    private Map<String, Object> find(String ref) {
        List<Map<String, Object>> rows = jdbc.queryForList("select * from mig_batch where record_ref = ?", ref);
        if (rows.isEmpty()) {
            throw new NotFoundException("Migration batch " + ref + " not found");
        }
        return rows.get(0);
    }

    private static Map<String, Object> batchView(Map<String, Object> b) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("ref", col(b, "record_ref"));
        v.put("entityType", col(b, "entity_type"));
        v.put("sourceSystem", col(b, "source_system"));
        v.put("externalBatchId", col(b, "external_batch_id"));
        v.put("status", col(b, "status"));
        v.put("contentHash", col(b, "content_hash"));
        v.put("stagedBy", col(b, "staged_by"));
        v.put("committedBy", col(b, "committed_by"));
        Map<String, Object> rec = new LinkedHashMap<>();
        int rows = ((Number) col(b, "row_count")).intValue();
        int invalid = ((Number) col(b, "invalid_count")).intValue();
        rec.put("sourceRows", rows);
        rec.put("rejected", invalid);
        rec.put("wouldLoad", col(b, "valid_count"));
        rec.put("alreadyMapped", col(b, "already_mapped_count"));
        Object loaded = col(b, "loaded_count");
        Object skipped = col(b, "skipped_count");
        rec.put("loaded", loaded);
        rec.put("skipped", skipped);
        if (loaded != null && skipped != null) {
            int accounted = ((Number) loaded).intValue() + ((Number) skipped).intValue() + invalid;
            rec.put("balanced", accounted == rows);
        }
        v.put("reconciliation", rec);
        return v;
    }

    private static List<Map<String, Object>> rows(List<Map<String, Object>> raw) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : raw) {
            Map<String, Object> m = new LinkedHashMap<>();
            r.forEach((k, v) -> m.put(camel(k), v instanceof java.sql.Timestamp t ? t.toLocalDateTime() : v));
            out.add(m);
        }
        return out;
    }

    private static String camel(String column) {
        String[] parts = column.toLowerCase(Locale.ROOT).split("_");
        StringBuilder key = new StringBuilder(parts[0]);
        for (int i = 1; i < parts.length; i++) {
            key.append(Character.toUpperCase(parts[i].charAt(0))).append(parts[i].substring(1));
        }
        return key.toString();
    }

    private static Object col(Map<String, Object> row, String name) {
        Object v = row.get(name);
        return v != null ? v : row.get(name.toUpperCase(Locale.ROOT));
    }

    private static String system(String value) {
        String s = value.trim().toUpperCase(Locale.ROOT);
        if (!SYSTEM.matcher(s).matches()) {
            throw new InvalidFieldException("system", "A source system code is 2–40 letters, digits, - or _.");
        }
        return s;
    }

    private static String entityType(String value) {
        String t = value.trim().toUpperCase(Locale.ROOT);
        if (!ENTITY_TYPES.contains(t)) {
            throw new InvalidFieldException("entityType", "entityType must be one of " + String.join(", ", ENTITY_TYPES)
                    + ".");
        }
        return t;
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
        String v = body == null || !body.hasNonNull(field) ? null : body.get(field).asText().trim();
        if (v == null || v.isEmpty()) {
            throw new InvalidFieldException(field, field + " is required.");
        }
        return v;
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
