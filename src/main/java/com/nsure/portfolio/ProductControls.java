package com.nsure.portfolio;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nsure.audit.evidence.EvidenceChain;
import com.nsure.common.MoneyRounding;
import com.nsure.common.exception.ConflictException;
import com.nsure.common.exception.InvalidFieldException;
import com.nsure.common.exception.NotFoundException;
import com.nsure.security.domain.AppUser;
import com.nsure.security.exception.NoAuthorizationException;
import com.nsure.security.service.PlatformSecurityContext;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Product controls that sit beside the release workflow:
 *
 * <ul>
 *   <li>NS-SH02-001: the typed catalogue of product settings, each with its unit, bounds and owning function.</li>
 *   <li>NS-SH02-002: versioned calculation formulas; a release manifest names the approved version of each.</li>
 *   <li>NS-SH02-003: the Finance, Legal and Commercial sign-offs a release needs before activation, each by a
 *       different person from the maker, against the frozen manifest; and the wording test (every merge field in the
 *       wording resolves).</li>
 *   <li>NS-SH03-002: discount, fee and tax price components applied by the one calculation path quotes use.</li>
 *   <li>NS-SH03-005: persisted calculation traces (loading, proration, refund, price components) that can be replayed
 *       to show the same inputs give the same result.</li>
 *   <li>NS-SH05-005: per-event claim limits by product and claim type, with an accident multiplier.</li>
 * </ul>
 */
@Service
public class ProductControls {

    public static final Set<String> SIGN_OFF_FUNCTIONS = Set.of("FINANCE", "LEGAL", "COMMERCIAL");
    static final Set<String> COMPONENT_TYPES = Set.of("DISCOUNT", "FEE", "TAX");
    static final Set<String> BASES = Set.of("PERCENT", "FIXED");
    static final Set<String> CALC_TYPES = Set.of("LOADING", "PRORATION", "REFUND", "PRICE_COMPONENTS");
    private static final Pattern MERGE_FIELD = Pattern.compile("\\{\\{\\s*([a-zA-Z][a-zA-Z0-9_.]*)\\s*}}");
    /** The merge fields a wording may use; anything else fails the wording test. */
    static final Set<String> WORDING_FIELDS = Set.of("policyNumber", "customerName", "product", "plan", "coverAmount",
            "premium", "coverStartDate", "waitingPeriodDays", "gracePeriodDays", "insurerName", "currency",
            "beneficiaries", "issueDate");

    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;
    private final EvidenceChain audit;
    private final ObjectMapper mapper;

    public ProductControls(JdbcTemplate jdbc, PlatformSecurityContext security, EvidenceChain audit,
            ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.security = security;
        this.audit = audit;
        this.mapper = mapper;
    }

    // ── settings catalogue (NS-SH02-001) ─────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<Map<String, Object>> settingCatalogue() {
        user("READ_PRODUCT");
        return jdbc.queryForList("select * from prod_setting_catalogue order by id").stream().map(ProductControls::camel)
                .toList();
    }

    // ── formula versions (NS-SH02-002) ───────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<Map<String, Object>> formulas() {
        user("READ_PRODUCT");
        return jdbc.queryForList("select * from prod_formula_version order by formula_code, version_no desc").stream()
                .map(ProductControls::camel).toList();
    }

    /** {formulaCode, expression}: a new version, DRAFT until someone other than its author approves it. */
    @Transactional
    public Map<String, Object> proposeFormula(JsonNode body) {
        AppUser user = user("UPDATE_PRODUCT");
        String code = required(body, "formulaCode").toUpperCase(Locale.ROOT);
        String expression = required(body, "expression");
        Integer last = jdbc.queryForObject("select max(version_no) from prod_formula_version where formula_code = ?",
                Integer.class, code);
        int version = last == null ? 1 : last + 1;
        jdbc.update("insert into prod_formula_version (formula_code, version_no, expression, checksum, status, created_by)"
                + " values (?, ?, ?, ?, 'DRAFT', ?)", code, version, clip(expression, 1000), sha256(code + "|" + version
                + "|" + expression), user.getUsername());
        audit.record(user.getUsername(), "Formula version proposed", "Formula", code, "v" + version);
        return formula(code, version);
    }

    @Transactional
    public Map<String, Object> approveFormula(String code, int version) {
        AppUser user = user("ACTIVATE_PRODUCT");
        Map<String, Object> f = formula(code, version);
        if (!"DRAFT".equals(f.get("status"))) {
            throw new ConflictException(code + " v" + version + " is already " + f.get("status") + ".");
        }
        if (user.getUsername().equalsIgnoreCase(String.valueOf(f.get("createdBy")))) {
            throw new NoAuthorizationException("You wrote " + code + " v" + version + ", so someone else approves it.");
        }
        jdbc.update("update prod_formula_version set status = 'SUPERSEDED' where formula_code = ? and status = 'APPROVED'",
                code);
        jdbc.update("update prod_formula_version set status = 'APPROVED', approved_by = ?, approved_at = ? where"
                + " formula_code = ? and version_no = ?", user.getUsername(), LocalDateTime.now(), code, version);
        audit.record(user.getUsername(), "Formula version approved", "Formula", code, "v" + version);
        return formula(code, version);
    }

    /** The approved version of every formula, for the release manifest. */
    public List<Map<String, Object>> approvedFormulas() {
        return jdbc.queryForList("select formula_code, version_no, checksum from prod_formula_version where status ="
                + " 'APPROVED' order by formula_code").stream().map(ProductControls::camel).toList();
    }

    private Map<String, Object> formula(String code, int version) {
        List<Map<String, Object>> rows = jdbc.queryForList("select * from prod_formula_version where formula_code = ?"
                + " and version_no = ?", code.toUpperCase(Locale.ROOT), version);
        if (rows.isEmpty()) {
            throw new NotFoundException("Formula " + code + " v" + version + " not found");
        }
        return camel(rows.get(0));
    }

    // ── release sign-offs and wording test (NS-SH02-003) ─────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<Map<String, Object>> signOffs(String configRef) {
        user("READ_PRODUCT");
        return jdbc.queryForList("select * from prod_release_signoff where config_ref = ? order by id", configRef)
                .stream().map(ProductControls::camel).toList();
    }

    /** {function FINANCE|LEGAL|COMMERCIAL, note}: one function's sign-off of the release as approved. */
    @Transactional
    public List<Map<String, Object>> signOff(ProductConfiguration row, String maker, JsonNode body) {
        String function = required(body, "function").toUpperCase(Locale.ROOT);
        if (!SIGN_OFF_FUNCTIONS.contains(function)) {
            throw new InvalidFieldException("function", "function must be FINANCE, LEGAL or COMMERCIAL.");
        }
        AppUser user = user("SIGN_OFF_" + function);
        if (row.getManifestChecksum() == null) {
            throw new ConflictException(row.getRef() + " must be approved before it is signed off.");
        }
        if (maker != null && user.getUsername().equalsIgnoreCase(maker)) {
            throw new NoAuthorizationException("You made " + row.getRef() + ", so another person signs it off.");
        }
        jdbc.update("delete from prod_release_signoff where config_ref = ? and version_no = ? and function_code = ?",
                row.getRef(), row.getVersionNo(), function);
        jdbc.update("insert into prod_release_signoff (config_ref, version_no, function_code, manifest_checksum, note,"
                        + " signed_by, signed_at) values (?, ?, ?, ?, ?, ?, ?)", row.getRef(), row.getVersionNo(), function,
                row.getManifestChecksum(), clip(text(body, "note"), 500), user.getUsername(), LocalDateTime.now());
        audit.record(user.getUsername(), function + " sign-off", "ProductConfiguration", row.getRef(),
                "v" + row.getVersionNo() + " manifest " + row.getManifestChecksum());
        return signOffs(row.getRef());
    }

    /** The functions still to sign off this version's frozen manifest; empty when the release may be activated. */
    public List<String> missingSignOffs(ProductConfiguration row) {
        List<String> missing = new ArrayList<>();
        for (String function : List.of("FINANCE", "LEGAL", "COMMERCIAL")) {
            Integer n = jdbc.queryForObject("select count(*) from prod_release_signoff where config_ref = ? and"
                    + " version_no = ? and function_code = ? and manifest_checksum = ?", Integer.class, row.getRef(),
                    row.getVersionNo(), function, row.getManifestChecksum());
            if (n == null || n == 0) {
                missing.add(function);
            }
        }
        return missing;
    }

    /** The merge fields in the wording that would not resolve at issue; empty when the wording test passes. */
    public static List<String> wordingProblems(String wording) {
        List<String> problems = new ArrayList<>();
        if (wording == null) {
            return problems;
        }
        Matcher m = MERGE_FIELD.matcher(wording);
        while (m.find()) {
            if (!WORDING_FIELDS.contains(m.group(1))) {
                problems.add("{{" + m.group(1) + "}}");
            }
        }
        if (wording.contains("{{") && problems.isEmpty() && !MERGE_FIELD.matcher(wording).find()) {
            problems.add("an unclosed merge field");
        }
        return problems;
    }

    // ── price components (NS-SH03-002) ───────────────────────────────────────────────────────────

    public record AppliedPrice(BigDecimal riskPremium, BigDecimal premium, List<Map<String, Object>> lines) {
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> priceComponents(String product) {
        user("READ_PRODUCT");
        return (product == null || product.isBlank()
                ? jdbc.queryForList("select * from prod_price_component order by product, id")
                : jdbc.queryForList("select * from prod_price_component where product = ? order by id", product))
                .stream().map(ProductControls::camel).toList();
    }

    /** {product, componentType DISCOUNT|FEE|TAX, name, basis PERCENT|FIXED, value, channel?, effectiveFrom?} */
    /**
     * The product's name, checked against the catalogue. Price components, claim limits, commission bands and
     * persistency rules are looked up by this name, so one saved under a product code or a typo would never apply.
     */
    public static String requireProduct(JdbcTemplate jdbc, String product) {
        String name = product == null ? "" : product.trim();
        Integer known = jdbc.queryForObject("select count(*) from ins_product where name = ?", Integer.class, name);
        if (known == null || known == 0) {
            throw new InvalidFieldException("product", name + " is not a product. Use the product's name, e.g. Term"
                    + " Life.");
        }
        return name;
    }

    @Transactional
    public Map<String, Object> savePriceComponent(JsonNode body) {
        AppUser user = user("UPDATE_PRODUCT");
        String product = requireProduct(jdbc, required(body, "product"));
        String type = required(body, "componentType").toUpperCase(Locale.ROOT);
        String basis = required(body, "basis").toUpperCase(Locale.ROOT);
        if (!COMPONENT_TYPES.contains(type) || !BASES.contains(basis)) {
            throw new InvalidFieldException("componentType", "componentType is DISCOUNT, FEE or TAX; basis is PERCENT or"
                    + " FIXED.");
        }
        BigDecimal value = new BigDecimal(required(body, "value"));
        if (value.signum() < 0 || ("PERCENT".equals(basis) && value.compareTo(BigDecimal.valueOf(100)) > 0)) {
            throw new InvalidFieldException("value", "value must be 0 or more (a percentage at most 100).");
        }
        LocalDate from = text(body, "effectiveFrom") == null ? com.nsure.common.BusinessTime.today()
                : LocalDate.parse(text(body, "effectiveFrom"));
        jdbc.update("insert into prod_price_component (product, component_type, name, basis, component_value, channel,"
                        + " effective_from, active, updated_by, updated_at) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", product,
                type, clip(required(body, "name"), 80), basis, value, text(body, "channel"), from, true,
                user.getUsername(), LocalDateTime.now());
        audit.record(user.getUsername(), "Price component saved", "Product", product, type + " " + basis + " " + value);
        return Map.of("product", product, "components", priceComponents(product));
    }

    /** {active false}: ends a component today (kept for the history of quotes priced with it). */
    @Transactional
    public Map<String, Object> endPriceComponent(long id) {
        AppUser user = user("UPDATE_PRODUCT");
        int n = jdbc.update("update prod_price_component set active = ?, effective_to = ?, updated_by = ?, updated_at = ?"
                + " where id = ?", false, com.nsure.common.BusinessTime.today(), user.getUsername(), LocalDateTime.now(), id);
        if (n == 0) {
            throw new NotFoundException("Price component " + id + " not found");
        }
        return Map.of("id", id, "active", false);
    }

    /**
     * The premium after the product's components in force on {@code on}: discounts first (off the risk premium),
     * then fees, then taxes on the discounted premium plus fees. Each line is rounded per the installation's stage.
     */
    public AppliedPrice apply(String product, String channel, BigDecimal riskPremium, LocalDate on) {
        List<Map<String, Object>> rows = jdbc.queryForList("select * from prod_price_component where product = ? and"
                + " active = ? and effective_from <= ? and (effective_to is null or effective_to >= ?) and (channel is null"
                + " or channel = ?) order by case component_type when 'DISCOUNT' then 1 when 'FEE' then 2 else 3 end, id",
                product, true, on, on, channel == null ? "" : channel);
        List<Map<String, Object>> lines = new ArrayList<>();
        BigDecimal running = riskPremium;
        BigDecimal taxBase = null;
        for (Map<String, Object> r : rows) {
            String type = String.valueOf(col(r, "component_type"));
            String basis = String.valueOf(col(r, "basis"));
            BigDecimal value = new BigDecimal(String.valueOf(col(r, "component_value")));
            if ("TAX".equals(type) && taxBase == null) {
                taxBase = running;
            }
            BigDecimal base = "TAX".equals(type) ? taxBase : "DISCOUNT".equals(type) ? riskPremium : running;
            BigDecimal amount = "PERCENT".equals(basis) ? base.multiply(value).divide(BigDecimal.valueOf(100), 10,
                    RoundingMode.HALF_UP) : value;
            amount = MoneyRounding.line(amount);
            BigDecimal signed = "DISCOUNT".equals(type) ? amount.negate() : amount;
            running = running.add(signed);
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("type", type);
            line.put("name", col(r, "name"));
            line.put("basis", basis);
            line.put("value", value);
            line.put("amount", MoneyRounding.round(signed));
            lines.add(line);
        }
        return new AppliedPrice(riskPremium, MoneyRounding.round(running.max(BigDecimal.ZERO)), lines);
    }

    // ── per-event claim limits (NS-SH05-005) ─────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<Map<String, Object>> claimLimits(String product) {
        user("READ_PRODUCT");
        return (product == null || product.isBlank()
                ? jdbc.queryForList("select * from prod_claim_limit order by product, claim_type")
                : jdbc.queryForList("select * from prod_claim_limit where product = ? order by claim_type", product))
                .stream().map(ProductControls::camel).toList();
    }

    /** {product, claimType, maxPerEvent?, accidentMultiplier?, description?, active?} */
    @Transactional
    public Map<String, Object> saveClaimLimit(JsonNode body) {
        AppUser user = user("UPDATE_PRODUCT");
        String product = requireProduct(jdbc, required(body, "product"));
        String type = required(body, "claimType");
        BigDecimal max = text(body, "maxPerEvent") == null ? null : new BigDecimal(text(body, "maxPerEvent"));
        BigDecimal mult = text(body, "accidentMultiplier") == null ? null : new BigDecimal(text(body, "accidentMultiplier"));
        if (max != null && max.signum() <= 0 || mult != null && mult.compareTo(BigDecimal.ONE) < 0) {
            throw new InvalidFieldException("maxPerEvent", "The limit must be above zero and a multiplier at least 1.");
        }
        jdbc.update("delete from prod_claim_limit where product = ? and lower(claim_type) = lower(?)", product, type);
        jdbc.update("insert into prod_claim_limit (product, claim_type, max_per_event, accident_multiplier, description,"
                        + " active, updated_by, updated_at) values (?, ?, ?, ?, ?, ?, ?, ?)", product, clip(type, 60), max,
                mult, clip(text(body, "description"), 300), !body.has("active") || body.path("active").asBoolean(true),
                user.getUsername(), LocalDateTime.now());
        audit.record(user.getUsername(), "Claim limit saved", "Product", product, type + " max " + max);
        return Map.of("product", product, "limits", claimLimits(product));
    }

    // ── calculation traces and replay (NS-SH03-005) ──────────────────────────────────────────────

    /** Records a calculation with its inputs and result; joins the caller's transaction. */
    @Transactional(propagation = Propagation.REQUIRED)
    public String trace(String type, String subjectRef, String formulaCode, Map<String, Object> inputs,
            BigDecimal result, String text, String actor) {
        String inputsJson;
        try {
            inputsJson = mapper.writeValueAsString(inputs);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        Integer version = formulaCode == null ? null : jdbc.queryForList("select version_no from prod_formula_version"
                + " where formula_code = ? and status = 'APPROVED'", Integer.class, formulaCode).stream().findFirst()
                .orElse(null);
        Integer count = jdbc.queryForObject("select count(*) from calc_trace", Integer.class);
        String ref = String.format("CT-%07d", (count == null ? 0 : count) + 1);
        jdbc.update("insert into calc_trace (trace_ref, calc_type, subject_ref, formula_code, formula_version, inputs_json,"
                        + " result, trace_text, input_hash, created_by, created_at) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                ref, type, subjectRef, formulaCode, version, clip(inputsJson, 4000), result, clip(text, 2000),
                sha256(type + "|" + inputsJson), actor == null ? "system" : actor, LocalDateTime.now());
        return ref;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> traces(String subjectRef) {
        user("READ_RATE_TABLE");
        return (subjectRef == null || subjectRef.isBlank()
                ? jdbc.queryForList("select * from calc_trace order by id desc limit 200")
                : jdbc.queryForList("select * from calc_trace where subject_ref = ? order by id desc", subjectRef))
                .stream().map(ProductControls::camel).toList();
    }

    /** Recomputes a traced calculation from its stored inputs and says whether it reproduces. */
    @Transactional(readOnly = true)
    public Map<String, Object> replay(String traceRef) {
        user("READ_RATE_TABLE");
        List<Map<String, Object>> rows = jdbc.queryForList("select * from calc_trace where trace_ref = ?", traceRef);
        if (rows.isEmpty()) {
            throw new NotFoundException("Trace " + traceRef + " not found");
        }
        Map<String, Object> r = rows.get(0);
        JsonNode in;
        try {
            in = mapper.readTree(String.valueOf(col(r, "inputs_json")));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("Trace " + traceRef + " has unreadable inputs", e);
        }
        String type = String.valueOf(col(r, "calc_type"));
        BigDecimal recomputed = recompute(type, in);
        BigDecimal stored = col(r, "result") == null ? null : new BigDecimal(String.valueOf(col(r, "result")));
        Map<String, Object> v = camel(r);
        v.put("recomputed", recomputed);
        v.put("reproduced", stored != null && recomputed != null && stored.compareTo(recomputed) == 0);
        return v;
    }

    static BigDecimal recompute(String type, JsonNode in) {
        return switch (type) {
            case "LOADING" -> com.nsure.rating.Loadings.apply(new BigDecimal(in.path("basePremium").asText()),
                    new BigDecimal(in.path("loadingPercent").asText())).premium();
            case "PRORATION" -> MoneyRounding.round(new BigDecimal(in.path("difference").asText())
                    .multiply(BigDecimal.valueOf(in.path("daysRemaining").asLong()))
                    .divide(BigDecimal.valueOf(Math.max(1, in.path("daysInPeriod").asLong())), 10, RoundingMode.HALF_UP));
            case "REFUND" -> {
                BigDecimal unearned = new BigDecimal(in.path("singlePremium").asText())
                        .multiply(BigDecimal.valueOf(in.path("remainingMonths").asLong()))
                        .divide(BigDecimal.valueOf(Math.max(1, in.path("termMonths").asLong())), 2, RoundingMode.HALF_UP);
                yield unearned.multiply(BigDecimal.valueOf(100).subtract(new BigDecimal(in.path("deductionPercent")
                        .asText()))).divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
            }
            case "PRICE_COMPONENTS" -> {
                BigDecimal running = new BigDecimal(in.path("riskPremium").asText());
                for (JsonNode line : in.path("lines")) {
                    running = running.add(new BigDecimal(line.path("amount").asText()));
                }
                yield MoneyRounding.round(running.max(BigDecimal.ZERO));
            }
            default -> null;
        };
    }

    // ── golden vectors (NS-SH03-006) ──────────────────────────────────────────────────────────────

    /** One built-in calculation vector: what it checks, the expected and the actual value. */
    public record Vector(String name, String expected, String actual, boolean passed) {
    }

    /**
     * Edge vectors every installation must reproduce: leap-year birthdays, the day before and on a birthday,
     * rounding at the half, loading, proration and refund formulas. Run at start-up by {@link GoldenVectorGate} (the
     * deployment gate) and on demand.
     */
    public static List<Vector> goldenVectors() {
        List<Vector> out = new ArrayList<>();
        LocalDate leap = LocalDate.of(2000, 2, 29);
        out.add(vector("Leap-year birthday: age on 28 Feb 2021 (last birthday)", "20",
                String.valueOf(java.time.Period.between(leap, LocalDate.of(2021, 2, 28)).getYears())));
        out.add(vector("Leap-year birthday: age on 1 Mar 2021 (last birthday)", "21",
                String.valueOf(java.time.Period.between(leap, LocalDate.of(2021, 3, 1)).getYears())));
        out.add(vector("Day before the 18th birthday", "17",
                String.valueOf(java.time.Period.between(LocalDate.of(2008, 6, 15), LocalDate.of(2026, 6, 14)).getYears())));
        out.add(vector("On the 18th birthday", "18",
                String.valueOf(java.time.Period.between(LocalDate.of(2008, 6, 15), LocalDate.of(2026, 6, 15)).getYears())));
        out.add(vector("Loading 50% on 230.00", "345.00",
                com.nsure.rating.Loadings.apply(new BigDecimal("230.00"), new BigDecimal("50")).premium().toPlainString()));
        out.add(vector("Loading 12.5% on 99.99 (rounds once)", "112.49",
                com.nsure.rating.Loadings.apply(new BigDecimal("99.99"), new BigDecimal("12.5")).premium().toPlainString()));
        ObjectNode pr = new ObjectMapper().createObjectNode().put("difference", "30.00").put("daysRemaining", 15)
                .put("daysInPeriod", 30);
        out.add(vector("Proration of 30.00 for 15 of 30 days", "15.00", recompute("PRORATION", pr).toPlainString()));
        ObjectNode rf = new ObjectMapper().createObjectNode().put("singlePremium", "1200.00").put("remainingMonths", 6)
                .put("termMonths", 12).put("deductionPercent", "10");
        out.add(vector("Refund of 1200.00 single premium, 6 of 12 months, 10% deduction", "540.00",
                recompute("REFUND", rf).toPlainString()));
        return out;
    }

    private static Vector vector(String name, String expected, String actual) {
        return new Vector(name, expected, actual, expected.equals(actual));
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────

    private AppUser user(String permission) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo(permission);
        return user;
    }

    static Map<String, Object> camel(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        row.forEach((k, v) -> {
            StringBuilder b = new StringBuilder();
            boolean up = false;
            for (char ch : k.toLowerCase(Locale.ROOT).toCharArray()) {
                if (ch == '_') {
                    up = true;
                } else {
                    b.append(up ? Character.toUpperCase(ch) : ch);
                    up = false;
                }
            }
            out.put(b.toString(), v);
        });
        return out;
    }

    private static Object col(Map<String, Object> row, String name) {
        Object v = row.get(name);
        return v != null ? v : row.get(name.toUpperCase(Locale.ROOT));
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

    private static String clip(String v, int max) {
        return v == null || v.length() <= max ? v : v.substring(0, max);
    }

    static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
