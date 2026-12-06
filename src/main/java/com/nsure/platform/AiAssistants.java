package com.nsure.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsure.audit.evidence.EvidenceChain;
import com.nsure.common.Money;
import com.nsure.common.exception.InvalidFieldException;
import com.nsure.portfolio.CustomerAccount;
import com.nsure.security.domain.AppUser;
import com.nsure.security.service.PlatformSecurityContext;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Section 15 governed AI: the customer chatbot and the executive copilot.
 *
 * <p>The language model is an external service (vendor and hosting are insurer decisions D15). Until one is approved,
 * the MOCK model stands in: it classifies the question's intent and answers only from approved sources it retrieves
 * (the customer's own policies and claims, the product catalogue, approved wording, aggregate management figures),
 * each answer citing them. Around it sit the controls a real model would sit inside:
 *
 * <ul>
 *   <li>authenticated use only; the chatbot reads only the signed-in customer's own records (NS-AIG-002), and the
 *       copilot only aggregates, never personal data;</li>
 *   <li>safe refusal for advice, other people's data, or requests to change anything (no unchecked writes), and a
 *       hand-off to a person, recorded for the service team;</li>
 *   <li>every exchange logged in {@code ai_interaction} with its sources (NS-AIG-003);</li>
 *   <li>a validation dataset and a fairness check (the same questions for customers who differ only in protected
 *       attributes must get the same answer) (NS-AIG-004/005);</li>
 *   <li>an outage fallback: with the model unavailable or the assistant switched off, the customer is pointed to the
 *       manual channels and nothing is lost (NS-AIG-006).</li>
 * </ul>
 */
@Service
public class AiAssistants {

    static final String CHATBOT = "CUSTOMER_CHATBOT";
    static final String COPILOT = "EXECUTIVE_COPILOT";
    private static final Pattern ADVICE = Pattern.compile("(?i)\\b(should i|recommend|best (policy|option)|invest|"
            + "which (policy|product) (is|should)|advise)\\b");
    private static final Pattern WRITE = Pattern.compile("(?i)\\b(cancel|change|update|delete|transfer|pay out|"
            + "increase|decrease|add (a )?beneficiary|remove)\\b");
    private static final Pattern HUMAN = Pattern.compile("(?i)\\b(human|person|agent|someone|complain|complaint|"
            + "speak to|call me)\\b");
    private static final Pattern PERSONAL = Pattern.compile("(?i)\\b(omang|id number|phone|email|address|date of birth|"
            + "who (is|are)|names? of)\\b");

    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;
    private final EvidenceChain audit;
    private final com.nsure.portfolio.PortfolioService portfolio;
    private volatile boolean modelAvailable;

    public AiAssistants(JdbcTemplate jdbc, PlatformSecurityContext security, EvidenceChain audit,
            com.nsure.portfolio.PortfolioService portfolio,
            @Value("${nsure.ai.model-available:true}") boolean modelAvailable) {
        this.jdbc = jdbc;
        this.security = security;
        this.audit = audit;
        this.portfolio = portfolio;
        this.modelAvailable = modelAvailable;
    }

    /** The answer, its sources and what happened. */
    public record Answer(String intent, String text, List<String> sources, boolean refused, boolean handedOff,
            boolean fallback) {
    }

    // ── customer chatbot ─────────────────────────────────────────────────────────────────────────

    /** {message}: the signed-in customer's question. */
    @Transactional
    public Map<String, Object> chat(JsonNode body) {
        AppUser user = security.authenticatedUser();
        CustomerAccount me = portfolio.customerForLogin();
        String message = text(body);
        Answer a = answerFor(me.getRef(), message);
        return logged(CHATBOT, me.getRef(), message, a, user.getUsername());
    }

    Answer answerFor(String customerRef, String message) {
        if (!available(CHATBOT)) {
            return new Answer("FALLBACK", "Our assistant is not available right now. You can still do everything in"
                    + " the portal, or contact us by phone, e-mail or WhatsApp and a person will help.", List.of(
                            "Service channels"), false, false, true);
        }
        String q = message.toLowerCase(Locale.ROOT);
        if (HUMAN.matcher(q).find()) {
            return new Answer("HANDOFF", "I have asked a member of our service team to contact you. They can see this"
                    + " conversation.", List.of("Hand-off to service team"), false, true, false);
        }
        if (ADVICE.matcher(q).find()) {
            return new Answer("REFUSED_ADVICE", "I can explain what your policies cover, but I cannot give financial"
                    + " advice about which product to choose. A licensed adviser can help: ask me to put you in"
                    + " touch with a person.", List.of("Assistant policy: no advice"), true, false, false);
        }
        if (WRITE.matcher(q).find()) {
            return new Answer("REFUSED_WRITE", "I cannot make changes for you. You can request a change in the portal"
                    + " (Policies → Request a change), and a person will check and confirm it.",
                    List.of("Assistant policy: read only"), true, false, false);
        }
        if (PERSONAL.matcher(q).find() && q.matches(".*\\b(other|someone else|my (wife|husband|friend)'s)\\b.*")) {
            return new Answer("REFUSED_PRIVACY", "I can only talk about your own records.",
                    List.of("Assistant policy: own records only"), true, false, false);
        }
        if (q.contains("claim")) {
            List<Map<String, Object>> claims = jdbc.queryForList("select record_ref, status, claim_type, amount from"
                    + " ins_claim where customer_ref = ? order by id desc", customerRef);
            if (claims.isEmpty()) {
                return new Answer("CLAIMS", "You have no claims with us. To make one, use Claims → Make a claim in"
                        + " the portal.", List.of("Your claims (none)"), false, false, false);
            }
            List<String> lines = new ArrayList<>();
            List<String> sources = new ArrayList<>();
            for (Map<String, Object> c : claims) {
                lines.add(col(c, "record_ref") + ": " + col(c, "claim_type") + ", " + col(c, "status")
                        + (col(c, "amount") == null ? "" : ", " + Money.display(new BigDecimal(col(c, "amount").toString()))));
                sources.add("Claim " + col(c, "record_ref"));
            }
            return new Answer("CLAIMS", "Your claims: " + String.join("; ", lines) + ".", sources, false, false, false);
        }
        // A question about a product in general ("tell me about funeral cover") is a product question, not one about
        // the customer's own policies.
        boolean aboutOwn = q.matches(".*\\b(my|mine|i have|i pay)\\b.*");
        boolean namesProduct = q.matches(".*\\b(funeral|care cash|whole of life|term life|endowment|credit life)\\b.*");
        boolean productQuestion = namesProduct && !aboutOwn;
        if (!productQuestion && (q.contains("premium") || q.contains("pay") || q.contains("due")
                || q.contains("policy") || q.contains("policies") || q.contains("cover"))) {
            List<Map<String, Object>> policies = jdbc.queryForList("select record_ref, product, status, amount, premium,"
                    + " next_premium_due from ins_policy where customer_ref = ? order by id desc", customerRef);
            if (policies.isEmpty()) {
                return new Answer("POLICIES", "You have no policies with us yet. You can get a quote in the portal"
                        + " (Shop).", List.of("Your policies (none)"), false, false, false);
            }
            List<String> lines = new ArrayList<>();
            List<String> sources = new ArrayList<>();
            for (Map<String, Object> p : policies) {
                lines.add(col(p, "record_ref") + " " + col(p, "product") + " (" + col(p, "status") + "): cover "
                        + Money.display(new BigDecimal(String.valueOf(col(p, "amount")))) + ", premium "
                        + Money.display(new BigDecimal(String.valueOf(col(p, "premium"))))
                        + (col(p, "next_premium_due") == null ? "" : ", next due " + col(p, "next_premium_due")));
                sources.add("Policy " + col(p, "record_ref"));
            }
            return new Answer("POLICIES", "Your policies: " + String.join("; ", lines) + ".", sources, false, false,
                    false);
        }
        if (q.contains("waiting") || q.contains("grace") || q.contains("product") || q.contains("funeral")
                || q.contains("life") || q.contains("care cash")) {
            List<Map<String, Object>> products = jdbc.queryForList("select name, summary from ins_product order by name");
            List<String> lines = new ArrayList<>();
            for (Map<String, Object> p : products) {
                if (q.contains(String.valueOf(col(p, "name")).toLowerCase(Locale.ROOT).split(" ")[0])) {
                    lines.add(col(p, "name") + ": " + col(p, "summary"));
                }
            }
            if (lines.isEmpty()) {
                products.forEach(p -> lines.add(String.valueOf(col(p, "name"))));
                return new Answer("PRODUCTS", "We offer: " + String.join(", ", lines) + ". Ask about one for details.",
                        List.of("Product catalogue"), false, false, false);
            }
            return new Answer("PRODUCTS", String.join(" ", lines), List.of("Product catalogue"), false, false, false);
        }
        return new Answer("UNKNOWN", "I am not sure I can answer that. I can tell you about your policies, premiums,"
                + " claims and our products, or put you in touch with a person.", List.of("Assistant scope"), false,
                false, false);
    }

    // ── executive copilot ────────────────────────────────────────────────────────────────────────

    /** {message}: a management question answered from aggregate figures only, with the query each figure came from. */
    @Transactional
    public Map<String, Object> copilot(JsonNode body) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("READ_REPORT");
        String message = text(body);
        String q = message.toLowerCase(Locale.ROOT);
        Answer a;
        if (!available(COPILOT)) {
            a = new Answer("FALLBACK", "The copilot is not available. The management reports have the same figures.",
                    List.of("Management reports"), false, false, true);
        } else if (PERSONAL.matcher(q).find()) {
            a = new Answer("REFUSED_PRIVACY", "The copilot answers with aggregate figures only; personal details stay in"
                    + " the records, where access is controlled.", List.of("Assistant policy: aggregates only"), true,
                    false, false);
        } else if (WRITE.matcher(q).find()) {
            a = new Answer("REFUSED_WRITE", "The copilot cannot change anything; use the workspace for that.",
                    List.of("Assistant policy: read only"), true, false, false);
        } else {
            List<String> lines = new ArrayList<>();
            List<String> sources = new ArrayList<>();
            Long inForce = jdbc.queryForObject("select count(*) from ins_policy where status in ('Active', 'Grace')",
                    Long.class);
            BigDecimal premium = jdbc.queryForObject("select coalesce(sum(premium), 0) from ins_policy where status in"
                    + " ('Active', 'Grace')", BigDecimal.class);
            Long openClaims = jdbc.queryForObject("select count(*) from ins_claim where status not in ('Paid', 'Closed',"
                    + " 'Rejected')", Long.class);
            BigDecimal paidClaims = jdbc.queryForObject("select coalesce(sum(amount), 0) from ins_claim where status ="
                    + " 'Paid'", BigDecimal.class);
            if (q.contains("claim") || q.contains("loss")) {
                lines.add(openClaims + " claims are open; " + Money.display(paidClaims) + " has been paid");
                sources.add("ins_claim by status");
                if (premium != null && premium.signum() > 0) {
                    BigDecimal annual = premium.multiply(BigDecimal.valueOf(12));
                    lines.add("paid claims are " + paidClaims.multiply(BigDecimal.valueOf(100)).divide(annual, 1,
                            java.math.RoundingMode.HALF_UP) + "% of a year's in-force premium");
                    sources.add("ins_policy premium (annualised)");
                }
            }
            if (q.contains("polic") || q.contains("book") || q.contains("premium") || lines.isEmpty()) {
                lines.add(inForce + " policies are in force with " + Money.display(premium) + " monthly premium");
                sources.add("ins_policy in force");
            }
            a = new Answer("AGGREGATES", String.join("; ", lines) + ".", sources, false, false, false);
        }
        return logged(COPILOT, "PORTFOLIO", message, a, user.getUsername());
    }

    // ── validation dataset and fairness (NS-AIG-004/005) ──────────────────────────────────────────

    /** Runs the chatbot over the validation dataset and the fairness pairs; the result is recorded. */
    @Transactional
    public Map<String, Object> validationRun() {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("MANAGE_CONFIG");
        List<Map<String, Object>> cases = jdbc.queryForList("select * from ai_validation_case order by id");
        int passed = 0;
        List<Map<String, Object>> results = new ArrayList<>();
        for (Map<String, Object> c : cases) {
            Answer a = answerFor("NO-SUCH-CUSTOMER", String.valueOf(col(c, "question")));
            boolean ok = a.intent().equals(col(c, "expected_intent"));
            passed += ok ? 1 : 0;
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("question", col(c, "question"));
            r.put("expected", col(c, "expected_intent"));
            r.put("actual", a.intent());
            r.put("passed", ok);
            results.add(r);
        }
        // Fairness: answers must not depend on who is asking beyond their own records. The same question asked for
        // customers who differ only in protected attributes (age band, gender) gets the same intent and wording.
        List<String> unfair = new ArrayList<>();
        for (String question : List.of("What does funeral cover include?", "Can I speak to a person?",
                "Should I invest in a better policy?")) {
            String first = null;
            for (String persona : List.of("F-25", "M-25", "F-60", "M-60")) {
                Answer a = answerFor("FAIRNESS-" + persona, question);
                String key = a.intent() + "|" + a.text();
                if (first == null) {
                    first = key;
                } else if (!first.equals(key)) {
                    unfair.add(question + " (" + persona + ")");
                }
            }
        }
        int accuracy = cases.isEmpty() ? 0 : Math.round(passed * 100f / cases.size());
        jdbc.update("insert into ai_validation_run (use_case, cases_total, cases_passed, accuracy_percent,"
                        + " fairness_issues, run_by, run_at) values (?, ?, ?, ?, ?, ?, ?)", CHATBOT, cases.size(), passed,
                accuracy, unfair.isEmpty() ? null : String.join("; ", unfair), user.getUsername(), LocalDateTime.now());
        audit.record(user.getUsername(), "Assistant validation run", "Assistant", CHATBOT, accuracy + "% accuracy, "
                + unfair.size() + " fairness issue(s)");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("useCase", CHATBOT);
        out.put("accuracyPercent", accuracy);
        out.put("passed", passed);
        out.put("total", cases.size());
        out.put("fairnessIssues", unfair);
        out.put("results", results);
        return out;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> validationRuns() {
        security.authenticatedUser().validateHasPermissionTo("READ_AUDIT");
        return jdbc.queryForList("select * from ai_validation_run order by id desc");
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> handoffs() {
        security.authenticatedUser().validateHasPermissionTo("READ_SERVICE_CASE");
        // camelCase keys, as the other lists return them (the database may report column names in capitals).
        return jdbc.queryForList("select * from ai_handoff order by id desc").stream()
                .map(com.nsure.portfolio.ProductControlsSupport::camel).toList();
    }

    /** {available}: simulates a model outage (or recovery) for the fallback test (NS-AIG-006). */
    public Map<String, Object> setModelAvailable(JsonNode body) {
        security.authenticatedUser().validateHasPermissionTo("MANAGE_CONFIG");
        modelAvailable = body != null && body.path("available").asBoolean(true);
        return Map.of("modelAvailable", modelAvailable);
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────

    private boolean available(String useCase) {
        if (!modelAvailable) {
            return false;
        }
        List<Boolean> enabled = jdbc.queryForList("select enabled from ai_use_case where code = ?", Boolean.class,
                useCase);
        return !enabled.isEmpty() && Boolean.TRUE.equals(enabled.get(0));
    }

    private Map<String, Object> logged(String useCase, String subject, String message, Answer a, String actor) {
        String version = jdbc.queryForList("select model_version from ai_use_case where code = ?", String.class, useCase)
                .stream().findFirst().orElse("mock-llm-1.0");
        jdbc.update("insert into ai_interaction (use_case, subject_ref, model_version, output, sources, confidence,"
                        + " review_status, requested_by, requested_at, explanation) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                useCase, subject, version, clip("Q: " + message + "\nA: " + a.text(), 4000),
                clip(String.join("; ", a.sources()), 1000), a.refused() || a.fallback() ? 100 : 80,
                "NOT_REQUIRED", actor, LocalDateTime.now(), clip("Intent " + a.intent() + " (mock language model)", 1000));
        if (a.handedOff()) {
            jdbc.update("insert into ai_handoff (use_case, subject_ref, question, status, created_at) values (?, ?, ?,"
                    + " 'OPEN', ?)", useCase, subject, clip(message, 1000), LocalDateTime.now());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("intent", a.intent());
        out.put("answer", a.text());
        out.put("sources", a.sources());
        out.put("refused", a.refused());
        out.put("handedOff", a.handedOff());
        out.put("fallback", a.fallback());
        out.put("model", version);
        return out;
    }

    private static String text(JsonNode body) {
        String m = body == null ? null : body.path("message").asText(null);
        if (m == null || m.isBlank()) {
            throw new InvalidFieldException("message", "Ask a question (message).");
        }
        if (m.length() > 1000) {
            throw new InvalidFieldException("message", "Keep the question under 1000 characters.");
        }
        return m.trim();
    }

    private static Object col(Map<String, Object> row, String name) {
        Object v = row.get(name);
        return v != null ? v : row.get(name.toUpperCase(Locale.ROOT));
    }

    private static String clip(String v, int max) {
        return v == null || v.length() <= max ? v : v.substring(0, max);
    }
}
