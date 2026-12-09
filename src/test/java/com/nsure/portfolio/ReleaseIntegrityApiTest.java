package com.nsure.portfolio;

import static com.nsure.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.nsure.common.BusinessTime;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Nsure 02 (UI test report 2026-12-07, tested BE b708f9f / FE 054063a): product release integrity and catalogue
 * versioning. Each test names the finding it reproduces; each shows the refused path first, then the permitted one.
 *
 * <ul>
 *   <li>NS-02: CFG-007 released onto Family Funeral Bronze changed its cover from BWP 25,000 to BWP 300,000 at the
 *       rates of RT-00001 (priced for 25,000), and the checklist said "updates the plan".</li>
 *   <li>NS-04: the checklist said "passes" and offered Activate while the sign-offs it did not list refused it.</li>
 *   <li>NS-05: "Approve release" was never disabled; the API now says which actions this user may take.</li>
 *   <li>NS-06: the effective date defaulted to 2026-10-01.</li>
 *   <li>NS-07: a rate table of another product was accepted on save and only caught at release.</li>
 *   <li>NS-08: the version number rose on every lifecycle step for the same content.</li>
 * </ul>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:nsure-release-integrity;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000",
        "nsure.product.release-signoffs=true"})
@AutoConfigureMockMvc
class ReleaseIntegrityApiTest {

    private static final String RULES = """
            {"ageBasis":"LAST_BIRTHDAY","cessationAge":70,"lapseAfterMissedPremiums":2,"coolingOffDays":30,
             "refundOnCancellation":"FULL_WITHIN_COOLING_OFF","maxBeneficiaries":3}""";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    // ── NS-02 ────────────────────────────────────────────────────────────────────────────────────

    @Test
    void ns02BronzeCannotBecome300kAtRatesPricedFor25k() throws Exception {
        int bronzeCover = bronze("cover_amount");
        assertThat(bronzeCover).isEqualTo(25000);

        // Reproduction of CFG-007: Family Funeral Bronze, RT-00001, benefit limit 300,000. Refused as saved.
        mockMvc.perform(json(post("/portfolio/product-configs"), "configurator",
                        funeral("QA Funeral Rated 2", "QA-FR2", 300000, 105, "RT-00001")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("cover"))
                .andExpect(jsonPath("$.message").value(Matchers.containsString("priced for main insured cover of")))
                .andExpect(jsonPath("$.message").value(Matchers.containsString("25,000")))
                .andExpect(jsonPath("$.message").value(Matchers.containsString("300,000")));

        // Direct API / data bypass: a row that already holds 300,000 (saved before this check existed) is refused at
        // submit, and its checklist names the cover basis problem.
        String ref = create(funeral("QA Funeral Rated 3", "QA-FR3", 25000, 105, "RT-00001"));
        jdbc.update("update ins_product_config set cover_amount = 300000 where record_ref = ?", ref);
        mockMvc.perform(get("/portfolio/product-configs/" + ref + "/checklist").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.items[?(@.key == 'rates')].ok").value(false))
                .andExpect(jsonPath("$.items[?(@.key == 'rates')].detail")
                        .value(Matchers.hasItem(Matchers.containsString("priced for main insured cover"))))
                .andExpect(jsonPath("$.items[?(@.key == 'plan')].ok").value(false))
                .andExpect(jsonPath("$.planChange.active.cover").value(25000))
                .andExpect(jsonPath("$.planChange.proposed.cover").value(300000))
                .andExpect(jsonPath("$.planChange.changes[0]").value(Matchers.containsString("Bronze cover")))
                .andExpect(jsonPath("$.passed").value(false));
        mockMvc.perform(post("/portfolio/product-configs/" + ref + "/submit").with(signedIn("configurator", "password")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("cover"));
        assertThat(bronze("cover_amount")).isEqualTo(25000);
    }

    @Test
    void ns02AChangeToAPlanOnSaleNeedsAnImpactReviewAndBecomesARecordedRevision() throws Exception {
        List<Map<String, Object>> issuedBefore = jdbc.queryForList("select record_ref, amount, premium from ins_policy"
                + " where product = 'Family Funeral' and tier = 'Bronze' order by record_ref");
        // Same cover as RT-00001 is priced for, but a different flat premium: a change to the plan on sale.
        String ref = create(funeral("Bronze Repriced", "BR-01", 25000, 110, "RT-00001"));
        submitWithGolden(ref, LocalDate.now().minusYears(32).minusDays(10), "17.50");

        mockMvc.perform(get("/portfolio/product-configs/" + ref + "/checklist").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.stage").value("review"))
                .andExpect(jsonPath("$.planChange.existingPlan").value(true))
                .andExpect(jsonPath("$.planChange.baselineRevision").value(1))
                .andExpect(jsonPath("$.planChange.changes[0]").value(Matchers.containsString("premium")))
                .andExpect(jsonPath("$.planChange.issuedPolicies").value(issuedBefore.size()))
                .andExpect(jsonPath("$.planChange.requiresReview").value(true))
                .andExpect(jsonPath("$.planChange.reviewed").value(false))
                .andExpect(jsonPath("$.items[?(@.key == 'plan')].ok").value(false))
                .andExpect(jsonPath("$.readyToApprove").value(false))
                .andExpect(jsonPath("$.permittedActions").value(Matchers.hasItem("impactReview")))
                .andExpect(jsonPath("$.permittedActions").value(Matchers.not(Matchers.hasItem("approve"))))
                .andExpect(jsonPath("$.blockedActions.approve[0]").value(Matchers.containsString("plan on sale")));
        mockMvc.perform(json(post("/portfolio/product-configs/" + ref + "/approve"), "admin", "{\"note\":\"x\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("impact review")));

        // The maker cannot review the impact of their own change; a note is required.
        mockMvc.perform(json(post("/portfolio/product-configs/" + ref + "/impact-review"), "configurator",
                        "{\"note\":\"Looks fine to me\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(json(post("/portfolio/product-configs/" + ref + "/impact-review"), "admin", "{\"note\":\"ok\"}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(json(post("/portfolio/product-configs/" + ref + "/impact-review"), "admin",
                        "{\"note\":\"Premium 105 to 110 agreed by pricing committee; rates RT-00001 unchanged\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.planChange.reviewed").value(true))
                .andExpect(jsonPath("$.planChange.review.reviewedBy").value("admin"))
                .andExpect(jsonPath("$.items[?(@.key == 'plan')].ok").value(true))
                .andExpect(jsonPath("$.permittedActions").value(Matchers.hasItem("approve")));

        // Any content change voids the review.
        String edited = funeral("Bronze Repriced", "BR-01", 25000, 115, "RT-00001");
        mockMvc.perform(json(put("/portfolio/product-configs/" + ref), "configurator", edited.replace("\"status\":\"Draft\"",
                        "\"status\":\"In review\"")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(2));
        mockMvc.perform(get("/portfolio/product-configs/" + ref + "/checklist").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.planChange.reviewed").value(false))
                .andExpect(jsonPath("$.permittedActions").value(Matchers.not(Matchers.hasItem("approve"))));
        mockMvc.perform(json(post("/portfolio/product-configs/" + ref + "/impact-review"), "admin",
                        "{\"note\":\"Premium 105 to 115 agreed by pricing committee; rates RT-00001 unchanged\"}"))
                .andExpect(status().isOk());
        approve(ref);
        signOffAll(ref);
        mockMvc.perform(post("/portfolio/product-configs/" + ref + "/activate").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("Active"));

        // The plan's new terms are an explicit revision with the review that allowed it; issued policies unchanged.
        assertThat(bronze("premium")).isEqualTo(115);
        assertThat(bronze("cover_amount")).isEqualTo(25000);
        Map<String, Object> revision = jdbc.queryForMap("select r.revision_no, r.premium, r.config_ref,"
                + " r.impact_review_id, r.source from prod_plan_revision r join ins_cover_tier t on t.id = r.tier_id"
                + " join ins_product p on p.id = t.product_id where p.name = 'Family Funeral' and t.name = 'Bronze'"
                + " order by r.revision_no desc limit 1");
        assertThat(revision.get("REVISION_NO")).isEqualTo(2);
        assertThat(revision.get("PREMIUM")).isEqualTo(115);
        assertThat(revision.get("CONFIG_REF")).isEqualTo(ref);
        assertThat(revision.get("IMPACT_REVIEW_ID")).isNotNull();
        assertThat(revision.get("SOURCE")).isEqualTo("RELEASE");
        assertThat(jdbc.queryForList("select record_ref, amount, premium from ins_policy where product ="
                + " 'Family Funeral' and tier = 'Bronze' and record_ref in (" + refs(issuedBefore) + ") order by"
                + " record_ref")).isEqualTo(issuedBefore);
        // Once active, the release still shows the change it made against the plan it replaced, unchanged manifest.
        mockMvc.perform(get("/portfolio/product-configs/" + ref + "/checklist").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.stage").value("released"))
                .andExpect(jsonPath("$.planChange.baselineRevision").value(1))
                .andExpect(jsonPath("$.planChange.active.premium").value(105))
                .andExpect(jsonPath("$.manifestMatches").value(true));

        // The plan screen cannot move a rate-priced plan's cover away from its rates either.
        mockMvc.perform(json(put("/portfolio/products/{p}/tiers/{t}", "Family Funeral", "Bronze"), "admin",
                        "{\"cover\":300000,\"premium\":115}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("priced from RT-00001")));
        assertThat(bronze("cover_amount")).isEqualTo(25000);
    }

    // ── NS-07 ────────────────────────────────────────────────────────────────────────────────────

    @Test
    void ns07ARateTableOfAnotherProductIsRefusedWhenSaved() throws Exception {
        mockMvc.perform(json(post("/portfolio/product-configs"), "configurator",
                        funeral("QA Cross Rated", "QA-XR1", 25000, 105, "RT-00004")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("rateTableRef"))
                .andExpect(jsonPath("$.message").value(Matchers.containsString("RT-00004 is for Individual Credit")))
                .andExpect(jsonPath("$.message").value(Matchers.containsString("priced from RT-00001")));
        mockMvc.perform(json(post("/portfolio/product-configs"), "configurator",
                        funeral("QA Unknown Rated", "QA-XR2", 25000, 105, "RT-99999")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("rateTableRef"));
        mockMvc.perform(json(post("/portfolio/product-configs"), "configurator",
                        funeral("QA Unknown Product", "QA-XR3", 25000, 105, "").replace("Family Funeral", "No Such Product")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("catalogueProduct"));
        assertThat(jdbc.queryForObject("select count(*) from ins_product_config where code like 'QA-XR%'", Integer.class))
                .isZero();
        // The picker offers only the plan's own table, with the cover its rates are priced for.
        mockMvc.perform(get("/portfolio/product-rate-tables").param("product", "Family Funeral").param("plan", "Bronze")
                        .with(signedIn("configurator", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].ref").value("RT-00001"))
                .andExpect(jsonPath("$[0].coverBasis[0]").value(25000));
        // An update of a saved configuration onto another product's table is refused the same way.
        String ref = create(funeral("QA Own Rated", "QA-XR4", 25000, 105, "RT-00001"));
        mockMvc.perform(json(put("/portfolio/product-configs/" + ref), "configurator",
                        funeral("QA Own Rated", "QA-XR4", 25000, 105, "RT-00004")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("rateTableRef"));
    }

    // ── NS-06 ────────────────────────────────────────────────────────────────────────────────────

    @Test
    void ns06TheEffectiveDateDefaultsToTodayAndCannotBeBackDated() throws Exception {
        String created = mockMvc.perform(json(post("/portfolio/product-configs"), "configurator",
                        body("Dated Life", "DT-01", 300, null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.effective").value(BusinessTime.today().toString()))
                .andReturn().getResponse().getContentAsString();
        String ref = JsonPath.read(created, "$.id");
        mockMvc.perform(json(post("/portfolio/product-configs"), "configurator", body("Dated Life 2", "DT-02", 300,
                        "2026-10-01")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("effective"));
        mockMvc.perform(json(put("/portfolio/product-configs/" + ref), "configurator", body("Dated Life", "DT-01", 300,
                        BusinessTime.today().minusDays(1).toString())))
                .andExpect(status().isBadRequest());
        mockMvc.perform(json(put("/portfolio/product-configs/" + ref), "configurator", body("Dated Life", "DT-01", 300,
                        "not-a-date")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("effective"));
    }

    // ── NS-08 ────────────────────────────────────────────────────────────────────────────────────

    @Test
    void ns08LifecycleStepsKeepOneContentVersionAndStaleEditsAreRefused() throws Exception {
        String ref = create(body("Versioned Life", "VL-01", 300, null));
        // A stale edit (made on a version that is no longer current) is refused; the current one is accepted.
        mockMvc.perform(json(put("/portfolio/product-configs/" + ref), "configurator",
                        withExpected(body("Versioned Life", "VL-01", 310, null), 0)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("now at v1")));
        mockMvc.perform(json(put("/portfolio/product-configs/" + ref), "configurator",
                        withExpected(body("Versioned Life", "VL-01", 300, null), 1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1));
        submitWithGolden(ref, LocalDate.now().minusYears(30), "300.00");
        approve(ref);
        signOffAll(ref);
        mockMvc.perform(post("/portfolio/product-configs/" + ref + "/activate").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("Active"))
                .andExpect(jsonPath("$.version").value(1));
        // One content version, with its status changes.
        String versions = mockMvc.perform(get("/portfolio/product-configs/" + ref + "/versions")
                        .with(signedIn("admin", "password")))
                .andReturn().getResponse().getContentAsString();
        List<Integer> numbers = JsonPath.read(versions, "$[*].version");
        List<String> statuses = JsonPath.read(versions, "$[*].status");
        assertThat(numbers).containsOnly(1);
        assertThat(statuses).contains("Draft", "In review", "Approved", "Active");
        mockMvc.perform(get("/portfolio/product-configs").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$[?(@.id == '" + ref + "')].version").value(Matchers.contains(1)));
        mockMvc.perform(get("/portfolio/product-configs/" + ref + "/checklist").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.version").value(1));
    }

    @Test
    void ns08TwoConcurrentActivationsReleaseOnce() throws Exception {
        String ref = create(body("Concurrent Life", "CL-01", 300, null));
        submitWithGolden(ref, LocalDate.now().minusYears(30), "300.00");
        approve(ref);
        signOffAll(ref);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        Callable<Integer> activate = () -> {
            start.await();
            return mockMvc.perform(post("/portfolio/product-configs/" + ref + "/activate")
                    .with(signedIn("admin", "password"))).andReturn().getResponse().getStatus();
        };
        List<Future<Integer>> results = new ArrayList<>(List.of(pool.submit(activate), pool.submit(activate)));
        start.countDown();
        List<Integer> codes = new ArrayList<>();
        for (Future<Integer> f : results) {
            codes.add(f.get());
        }
        pool.shutdown();
        assertThat(codes).containsOnlyOnce(200);
        assertThat(codes.stream().filter(c -> c != 200).findFirst().orElseThrow()).isIn(409, 422);
        assertThat(jdbc.queryForObject("select count(*) from int_outbox_event where event_type = 'ProductActivated' and"
                + " aggregate_ref = ?", Integer.class, ref)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from prod_plan_revision where config_ref = ?", Integer.class,
                ref)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from ins_product_version where product_name = 'Concurrent Life'",
                Integer.class)).isEqualTo(1);
    }

    // ── NS-04 / NS-05 ────────────────────────────────────────────────────────────────────────────

    @Test
    void ns04And05TheChecklistListsEverythingActivationNeedsAndOnlyOffersWhatThisUserMayDo() throws Exception {
        String ref = create(body("Gated Life", "GT-01", 300, null));
        mockMvc.perform(post("/portfolio/product-configs/" + ref + "/submit").with(signedIn("configurator", "password")))
                .andExpect(status().isOk());
        // In review with no golden case: Approve is not offered to anyone, and the reasons are given (NS-05).
        mockMvc.perform(get("/portfolio/product-configs/" + ref + "/checklist").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.stage").value("review"))
                .andExpect(jsonPath("$.passed").value(false))
                .andExpect(jsonPath("$.readyToApprove").value(false))
                .andExpect(jsonPath("$.missing").value(Matchers.hasItem(Matchers.containsString("Golden cases"))))
                .andExpect(jsonPath("$.permittedActions").value(Matchers.not(Matchers.hasItem("approve"))))
                .andExpect(jsonPath("$.blockedActions.approve").value(
                        Matchers.hasItem(Matchers.containsString("Golden cases"))))
                // NS-04: the sign-offs activation will need are listed from the start.
                .andExpect(jsonPath("$.items[?(@.key == 'signoffs')].blocking").value(Matchers.contains(false)))
                .andExpect(jsonPath("$.items[?(@.key == 'signoffs')].detail").value(
                        Matchers.hasItem(Matchers.containsString("Needed after approval"))));
        mockMvc.perform(json(post("/portfolio/product-configs/" + ref + "/approve"), "admin", "{}"))
                .andExpect(status().isUnprocessableEntity());
        long golden = golden(ref, LocalDate.now().minusYears(30), "300.00");
        mockMvc.perform(post("/portfolio/product-configs/" + ref + "/golden-cases/" + golden + "/approve")
                .with(signedIn("actuary", "password"))).andExpect(status().isOk());
        // The maker is told why they cannot approve; a checker is offered it.
        mockMvc.perform(get("/portfolio/product-configs/" + ref + "/checklist").with(signedIn("configurator", "password")))
                .andExpect(jsonPath("$.readyToApprove").value(true))
                .andExpect(jsonPath("$.permittedActions").value(Matchers.not(Matchers.hasItem("approve"))))
                .andExpect(jsonPath("$.blockedActions.approve").value(Matchers.hasItem(Matchers.containsString("You made"))));
        mockMvc.perform(get("/portfolio/product-configs/" + ref + "/checklist").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.passed").value(true))
                .andExpect(jsonPath("$.permittedActions").value(Matchers.hasItem("approve")));
        approve(ref);
        // Approved, sign-offs outstanding: the checklist does not pass, lists them, and Activate is not offered.
        mockMvc.perform(get("/portfolio/product-configs/" + ref + "/checklist").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.stage").value("approved"))
                .andExpect(jsonPath("$.passed").value(false))
                .andExpect(jsonPath("$.readyToActivate").value(false))
                .andExpect(jsonPath("$.missing").value(Matchers.hasItem(Matchers.containsString("Functional sign-offs"))))
                .andExpect(jsonPath("$.permittedActions").value(Matchers.not(Matchers.hasItem("activate"))))
                .andExpect(jsonPath("$.blockedActions.activate").value(
                        Matchers.hasItem(Matchers.containsString("Finance"))));
        mockMvc.perform(get("/portfolio/product-configs/" + ref + "/checklist")
                        .with(signedIn("finance.signoff", "password")))
                .andExpect(jsonPath("$.permittedActions").value(Matchers.hasItem("signoff")));
        mockMvc.perform(post("/portfolio/product-configs/" + ref + "/activate").with(signedIn("admin", "password")))
                .andExpect(status().isUnprocessableEntity());
        signOffAll(ref);
        mockMvc.perform(get("/portfolio/product-configs/" + ref + "/checklist").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.passed").value(true))
                .andExpect(jsonPath("$.readyToActivate").value(true))
                .andExpect(jsonPath("$.missing.length()").value(0))
                .andExpect(jsonPath("$.permittedActions").value(Matchers.hasItem("activate")));
        // A signer is not offered Activate, and the server agrees.
        mockMvc.perform(get("/portfolio/product-configs/" + ref + "/checklist")
                        .with(signedIn("finance.signoff", "password")))
                .andExpect(jsonPath("$.permittedActions").value(Matchers.not(Matchers.hasItem("activate"))));
        mockMvc.perform(post("/portfolio/product-configs/" + ref + "/activate").with(signedIn("admin", "password")))
                .andExpect(status().isOk());
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────────

    private int bronze(String column) {
        return jdbc.queryForObject("select t." + column + " from ins_cover_tier t join ins_product p on p.id ="
                + " t.product_id where p.name = 'Family Funeral' and t.name = 'Bronze'", Integer.class);
    }

    private static String refs(List<Map<String, Object>> rows) {
        return rows.isEmpty() ? "''" : String.join(",", rows.stream().map(r -> "'" + r.get("RECORD_REF") + "'").toList());
    }

    private String create(String body) throws Exception {
        String created = mockMvc.perform(json(post("/portfolio/product-configs"), "configurator", body))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(created, "$.id");
    }

    private void submitWithGolden(String ref, LocalDate dob, String expected) throws Exception {
        mockMvc.perform(post("/portfolio/product-configs/" + ref + "/submit").with(signedIn("configurator", "password")))
                .andExpect(status().isOk());
        long id = golden(ref, dob, expected);
        mockMvc.perform(post("/portfolio/product-configs/" + ref + "/golden-cases/" + id + "/approve")
                .with(signedIn("actuary", "password"))).andExpect(status().isOk());
    }

    private long golden(String ref, LocalDate dob, String expected) throws Exception {
        String body = mockMvc.perform(json(post("/portfolio/product-configs/" + ref + "/golden-cases"), "configurator",
                        "{\"label\":\"Born " + dob + "\",\"dateOfBirth\":\"" + dob + "\",\"expectedPremium\":\""
                                + expected + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(body, "$.id")).longValue();
    }

    private void approve(String ref) throws Exception {
        mockMvc.perform(json(post("/portfolio/product-configs/" + ref + "/approve"), "admin", "{\"note\":\"Checked\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("Approved"));
    }

    private void signOffAll(String ref) throws Exception {
        for (String[] s : new String[][] {{"finance.signoff", "FINANCE"}, {"legal.signoff", "LEGAL"},
                {"commercial.signoff", "COMMERCIAL"}}) {
            signOff(ref, s[0], s[1]).andExpect(status().isOk());
        }
    }

    private ResultActions signOff(String ref, String user, String function) throws Exception {
        return mockMvc.perform(json(post("/portfolio/product-configs/" + ref + "/signoffs"), user,
                "{\"function\":\"" + function + "\",\"note\":\"Reviewed\"}"));
    }

    /** A Family Funeral configuration sold as plan Bronze, priced from {@code rateTable} (blank: flat premium). */
    private static String funeral(String name, String code, int cover, int premium, String rateTable) {
        return "{\"name\":\"" + name + "\",\"code\":\"" + code + "\",\"status\":\"Draft\",\"premium\":" + premium
                + ",\"cover\":" + cover + ",\"benefits\":[\"Funeral benefit\"],\"channels\":[\"Customer portal\"],"
                + "\"catalogueProduct\":\"Family Funeral\",\"plan\":\"Bronze\",\"rateTableRef\":\"" + rateTable
                + "\",\"rules\":" + RULES + "}";
    }

    private static String body(String name, String code, int premium, String effective) {
        return "{\"name\":\"" + name + "\",\"code\":\"" + code + "\",\"status\":\"Draft\",\"premium\":" + premium
                + ",\"cover\":500000,\"minAge\":18,\"maxAge\":65,\"waiting\":3,\"grace\":30,\"benefits\":[\"Death benefit\"],"
                + "\"channels\":[\"Customer portal\"],\"rules\":" + RULES
                + (effective == null ? "" : ",\"effective\":\"" + effective + "\"") + "}";
    }

    private static String withExpected(String body, int version) {
        return body.substring(0, body.length() - 1) + ",\"expectedVersion\":" + version + "}";
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String user, String body) {
        return request.with(signedIn(user, "password")).contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
