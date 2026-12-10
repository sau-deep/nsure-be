package com.nsure.rating;

import static com.nsure.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.nsure.common.BusinessTime;
import com.nsure.portfolio.CoverTier;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Nsure 03 (UI test report 2026-12-07): NS-09 rate table creation, NS-10 notice evidence and scheduled publication,
 * NS-11 author-aware actions. Each test works on its own seeded table, so they are independent of order.
 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:nsure-rate-ns03;DB_CLOSE_DELAY=-1")
@AutoConfigureMockMvc
class RateTableCreationNoticeApiTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private RateVersionService versions;

    @Autowired
    private RateTableService rates;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private EntityManager em;

    @Autowired
    private TransactionTemplate tx;

    private static final LocalDate TODAY = BusinessTime.today();

    // ── NS-09 ───────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void aNewProductGetsItsOwnAgeBandedRateTable() throws Exception {
        newProduct("QA Term Shield", "Standard");
        String body = """
                {"product":"QA Term Shield","plan":"Standard","currency":"BWP","coverBasis":100000,"rows":[
                  {"lifeType":"Main Insured","ageFrom":18,"ageTo":39,"coverAmount":100000,"monthlyPremium":42.50},
                  {"lifeType":"Main Insured","ageFrom":40,"ageTo":65,"coverAmount":100000,"monthlyPremium":96.25},
                  {"lifeType":"Spouse","ageFrom":18,"ageTo":65,"coverAmount":50000,"monthlyPremium":30}
                ]}""";
        // Read-only Compliance cannot create one.
        mockMvc.perform(json(post("/admin/rate-tables"), "compliance", body)).andExpect(status().isForbidden());
        String ref = com.jayway.jsonpath.JsonPath.read(mockMvc.perform(json(post("/admin/rate-tables"), "configurator", body))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", Matchers.startsWith("/admin/rate-tables/RT-")))
                .andExpect(jsonPath("$.title").value("QA Term Shield – Standard"))
                .andExpect(jsonPath("$.currency").value("BWP"))
                .andExpect(jsonPath("$.coverBasis").value(100000.0))
                .andExpect(jsonPath("$.versions.length()").value(1))
                .andExpect(jsonPath("$.versions[0].status").value("DRAFT"))
                .andExpect(jsonPath("$.versions[0].createdBy").value("configurator"))
                .andExpect(jsonPath("$.versions[0].reRate").value(false))
                .andExpect(jsonPath("$.versions[0].permittedActions").value(Matchers.hasItem("submit")))
                .andReturn().getResponse().getContentAsString(), "$.ref");
        // One table per plan.
        mockMvc.perform(json(post("/admin/rate-tables"), "configurator", body))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("already has rate table " + ref)));
        // A draft is not live: the plan is still flat-priced.
        assertThat(price("QA Term Shield", "Standard", 30)).isNull();

        mockMvc.perform(post("/admin/rate-tables/" + ref + "/versions/1/submit").with(signedIn("configurator", "password")))
                .andExpect(status().isOk());
        // NS-11: the author sees approve blocked, with the reason; the actuary may approve.
        mockMvc.perform(get("/admin/rate-tables/" + ref).with(signedIn("actuary", "password")))
                .andExpect(jsonPath("$.versions[0].permittedActions").value(Matchers.hasItem("approve")));
        // A first version is not a re-rate: no notice, live at once.
        mockMvc.perform(json(post("/admin/rate-tables/" + ref + "/versions/1/approve"), "actuary", "{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.versions[0].status").value("PUBLISHED"));
        assertThat(price("QA Term Shield", "Standard", 30)).isEqualByComparingTo("42.50");
        assertThat(price("QA Term Shield", "Standard", 50)).isEqualByComparingTo("96.25");
        mockMvc.perform(get("/admin/rate-tables").with(signedIn("compliance", "password")))
                .andExpect(jsonPath("$[?(@.ref == '" + ref + "')].latestStatus").value("PUBLISHED"));
        assertThat(events("RateVersionPublished", ref + "-v1")).isEqualTo(1);
    }

    @Test
    void creationValidatesThePlanCurrencyBandsAndAmountsAndCreatesNothingWhenRefused() throws Exception {
        newProduct("QA Validation Cover", "Basic");
        int before = tables();
        String rows = "[{\"lifeType\":\"Main Insured\",\"ageFrom\":18,\"ageTo\":65,\"coverAmount\":20000,\"monthlyPremium\":10}]";
        mockMvc.perform(json(post("/admin/rate-tables"), "configurator",
                        "{\"product\":\"No Such Product\",\"plan\":\"Basic\",\"coverBasis\":20000,\"rows\":" + rows + "}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.fieldErrors[0].field").value("product"));
        mockMvc.perform(json(post("/admin/rate-tables"), "configurator",
                        "{\"product\":\"QA Validation Cover\",\"plan\":\"Gold\",\"coverBasis\":20000,\"rows\":" + rows + "}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.fieldErrors[0].field").value("plan"));
        mockMvc.perform(json(post("/admin/rate-tables"), "configurator",
                        "{\"product\":\"QA Validation Cover\",\"plan\":\"Basic\",\"currency\":\"USD\",\"coverBasis\":20000,\"rows\":" + rows + "}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.fieldErrors[0].field").value("currency"));
        mockMvc.perform(json(post("/admin/rate-tables"), "configurator",
                        "{\"product\":\"QA Validation Cover\",\"plan\":\"Basic\",\"rows\":" + rows + "}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.fieldErrors[0].field").value("coverBasis"));
        // Overlapping bands, a life type the plan does not cover, three decimals, all reported together.
        mockMvc.perform(json(post("/admin/rate-tables"), "configurator", """
                        {"product":"QA Validation Cover","plan":"Basic","coverBasis":20000,"rows":[
                          {"lifeType":"Main Insured","ageFrom":18,"ageTo":40,"coverAmount":20000,"monthlyPremium":10.125},
                          {"lifeType":"Main Insured","ageFrom":35,"ageTo":65,"coverAmount":20000,"monthlyPremium":12},
                          {"lifeType":"Child","ageFrom":0,"ageTo":17,"coverAmount":5000,"monthlyPremium":2}
                        ]}"""))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(Matchers.allOf(
                        Matchers.containsString("at most two decimals"),
                        Matchers.containsString("overlaps"),
                        Matchers.containsString("'Child' is not in the Life Assured Rules"))));
        // Main insured rows priced for a different cover than declared.
        mockMvc.perform(json(post("/admin/rate-tables"), "configurator",
                        "{\"product\":\"QA Validation Cover\",\"plan\":\"Basic\",\"coverBasis\":30000,\"rows\":" + rows + "}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(Matchers.startsWith("Main insured rows must be priced for the cover basis 30000")));
        // An import whose rows name another plan.
        mockMvc.perform(json(post("/admin/rate-tables"), "configurator", "{\"product\":\"QA Validation Cover\","
                        + "\"plan\":\"Basic\",\"coverBasis\":20000,\"csv\":\"product_code,plan,life_type,age_from,age_to,"
                        + "cover_amount,monthly_premium\\nFamily Funeral,Bronze,Main Insured,18,65,20000,10\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("Line 2: the row is for Family Funeral – Bronze")));
        assertThat(tables()).isEqualTo(before);
        // The same plan from the canonical CSV: an IMPORT draft.
        mockMvc.perform(json(post("/admin/rate-tables"), "configurator", "{\"product\":\"QA Validation Cover\","
                        + "\"plan\":\"Basic\",\"coverBasis\":20000,\"csv\":\"product_code,plan,life_type,age_from,age_to,"
                        + "cover_amount,monthly_premium\\nQA Validation Cover,Basic,Main Insured,18,65,20000,10\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.versions[0].source").value("IMPORT"))
                .andExpect(jsonPath("$.versions[0].rows").value(1));
        assertThat(tables()).isEqualTo(before + 1);
    }

    // ── NS-10 ───────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void aBackdatedOrTypedNoticeIsRefusedAndAFutureVersionIsNotLiveEarly() throws Exception {
        // Report step: actuary changes RT-00001 Main Insured 30–34 from 17.50 to 25.00 and submits v2.
        draftAndSubmit("RT-00001", "actuary", "Main Insured", 30, 34, "25.00");
        List<Object[]> policies = policies("Family Funeral", "Bronze");
        // The tested bypass: {noticeIssuedAt: 2026-09-01} at approval.
        mockMvc.perform(json(post("/admin/rate-tables/RT-00001/versions/2/approve"), "admin",
                        "{\"noticeIssuedAt\":\"2026-09-01\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("noticeIssuedAt"));
        mockMvc.perform(json(post("/admin/rate-tables/RT-00001/versions/2/approve"), "admin", "{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("no notice is recorded for these rates")));
        // A reason alone no longer overrides the notice period.
        mockMvc.perform(json(post("/admin/rate-tables/RT-00001/versions/2/approve"), "admin",
                        "{\"overrideReason\":\"Board approved\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("overrideReason"));
        // Notice dated before the rates existed, in the future, or without evidence.
        mockMvc.perform(json(post("/admin/rate-tables/RT-00001/versions/2/notice"), "configurator",
                        "{\"evidenceRef\":\"LTR-0001\",\"issuedOn\":\"" + TODAY.minusDays(1) + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("predates the rates")));
        mockMvc.perform(json(post("/admin/rate-tables/RT-00001/versions/2/notice"), "configurator",
                        "{\"evidenceRef\":\"LTR-0001\",\"issuedOn\":\"2026-09-01\"}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(json(post("/admin/rate-tables/RT-00001/versions/2/notice"), "configurator",
                        "{\"evidenceRef\":\"LTR-0001\",\"issuedOn\":\"" + TODAY.plusDays(1) + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("after today")));
        mockMvc.perform(json(post("/admin/rate-tables/RT-00001/versions/2/notice"), "configurator", "{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("evidenceRef"));
        mockMvc.perform(json(post("/admin/rate-tables/RT-00001/versions/2/notice"), "compliance",
                        "{\"evidenceRef\":\"LTR-0001\"}"))
                .andExpect(status().isForbidden());
        // Recorded today, server-stamped; it cannot be recorded again or replaced.
        mockMvc.perform(json(post("/admin/rate-tables/RT-00001/versions/2/notice"), "configurator",
                        "{\"evidenceRef\":\"LTR-0001\",\"channel\":\"letter\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.versions[0].notice.evidenceRef").value("LTR-0001"))
                .andExpect(jsonPath("$.versions[0].notice.channel").value("LETTER"))
                .andExpect(jsonPath("$.versions[0].notice.recordedBy").value("configurator"))
                .andExpect(jsonPath("$.versions[0].earliestEffectiveFrom").value(TODAY.plusDays(90).toString()));
        mockMvc.perform(json(post("/admin/rate-tables/RT-00001/versions/2/notice"), "configurator",
                        "{\"evidenceRef\":\"LTR-0002\"}"))
                .andExpect(status().isConflict());
        // 90 days from the recorded notice, not from a typed date.
        mockMvc.perform(json(post("/admin/rate-tables/RT-00001/versions/2/approve"), "admin",
                        "{\"effectiveFrom\":\"" + TODAY.plusDays(89) + "\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("is before " + TODAY.plusDays(90))));
        mockMvc.perform(json(post("/admin/rate-tables/RT-00001/versions/2/approve"), "admin",
                        "{\"effectiveFrom\":\"" + TODAY.plusDays(90) + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.versions[0].status").value("SCHEDULED"))
                .andExpect(jsonPath("$.versions[0].effectiveFrom").value(TODAY.plusDays(90).toString()));

        // Not live early: quotes still price from v1, and the job does nothing until the business date arrives.
        assertThat(price("Family Funeral", "Bronze", 32)).isEqualByComparingTo("17.50");
        assertThat(versions.publishDue(TODAY.plusDays(89))).isEmpty();
        assertThat(versions.publishDue(TODAY.plusDays(90))).containsExactly("RT-00001-v2");
        assertThat(price("Family Funeral", "Bronze", 32)).isEqualByComparingTo("25.00");
        // A rerun (restart) publishes nothing twice.
        assertThat(versions.publishDue(TODAY.plusDays(90))).isEmpty();
        assertThat(versions.publishDue(TODAY.plusDays(91))).isEmpty();
        assertThat(events("RateVersionPublished", "RT-00001-v2")).isEqualTo(1);
        assertThat(jdbc.queryForObject("select published_event_key from ins_rate_table_version v join ins_rate_table t"
                + " on t.id = v.rate_table_id where t.record_ref = 'RT-00001' and v.version_no = 2", String.class))
                .isEqualTo("rate-version-published:RT-00001-v2");
        // Existing policies keep their premiums and their rate version: publication reprices new business only.
        assertThat(policies("Family Funeral", "Bronze")).usingRecursiveComparison().isEqualTo(policies);
        // The evidence can never be reused for another re-rate.
        draftAndSubmit("RT-00003", "actuary", "Main Insured", 30, 34, "99.00");
        mockMvc.perform(json(post("/admin/rate-tables/RT-00003/versions/2/notice"), "configurator",
                        "{\"evidenceRef\":\"ltr-0001\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("already the notice for RT-00001-v2")));
    }

    @Test
    void aNoticeExceptionNeedsASeparateComplianceApproval() throws Exception {
        draftAndSubmit("RT-00002", "actuary", "Main Insured", 30, 34, "40.00");
        // Compliance cannot decide what nobody requested; the admin cannot request on behalf of Compliance and decide.
        mockMvc.perform(json(post("/admin/rate-tables/RT-00002/versions/2/notice-exception/decision"), "compliance",
                        "{\"approve\":true,\"note\":\"ok\"}"))
                .andExpect(status().isNotFound());
        mockMvc.perform(json(post("/admin/rate-tables/RT-00002/versions/2/notice-exception"), "admin",
                        "{\"reason\":\"short\"}"))
                .andExpect(status().isUnprocessableEntity());
        mockMvc.perform(json(post("/admin/rate-tables/RT-00002/versions/2/notice-exception"), "admin",
                        "{\"reason\":\"Regulator-directed correction of an underpriced band\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.versions[0].noticeException.status").value("REQUESTED"));
        // Not decidable by the requester, the author, or anyone without the Compliance code (the Super Admin included).
        mockMvc.perform(json(post("/admin/rate-tables/RT-00002/versions/2/notice-exception/decision"), "admin",
                        "{\"approve\":true,\"note\":\"self\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(json(post("/admin/rate-tables/RT-00002/versions/2/notice-exception/decision"), "actuary",
                        "{\"approve\":true,\"note\":\"self\"}"))
                .andExpect(status().isForbidden());
        // Until it is decided the version cannot be approved early.
        mockMvc.perform(json(post("/admin/rate-tables/RT-00002/versions/2/approve"), "admin", "{}"))
                .andExpect(status().isConflict());
        mockMvc.perform(get("/admin/rate-tables/RT-00002").with(signedIn("compliance", "password")))
                .andExpect(jsonPath("$.versions[0].permittedActions").value(Matchers.hasItem("decideNoticeException")));
        mockMvc.perform(json(post("/admin/rate-tables/RT-00002/versions/2/notice-exception/decision"), "compliance",
                        "{\"approve\":true}"))
                .andExpect(status().isUnprocessableEntity());
        mockMvc.perform(json(post("/admin/rate-tables/RT-00002/versions/2/notice-exception/decision"), "compliance",
                        "{\"approve\":true,\"note\":\"Regulator letter REG-77 on file\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.versions[0].noticeException.status").value("APPROVED"))
                .andExpect(jsonPath("$.versions[0].noticeException.decidedBy").value("compliance"))
                .andExpect(jsonPath("$.versions[0].earliestEffectiveFrom").value(TODAY.toString()));
        // A different person approves the version; the exception is on its record.
        mockMvc.perform(json(post("/admin/rate-tables/RT-00002/versions/2/approve"), "admin", "{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.versions[0].status").value("PUBLISHED"))
                .andExpect(jsonPath("$.versions[0].overrideReason").value(Matchers.startsWith("Notice exception #")));
        assertThat(jdbc.queryForObject("select count(*) from audit_evidence where entity_ref = 'RT-00002'"
                + " and action like '%notice exception%'", Integer.class)).isEqualTo(2);
    }

    // ── NS-11 ───────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void theAuthorIsNotOfferedApprovalAndCannotApprove() throws Exception {
        draftAndSubmit("RT-00102", "actuary", "Main Insured", 30, 34, "9.95");
        mockMvc.perform(json(post("/admin/rate-tables/RT-00102/versions/2/notice"), "actuary", "{\"evidenceRef\":\"TC-NOTICE-9\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/admin/rate-tables/RT-00102").with(signedIn("actuary", "password")))
                .andExpect(jsonPath("$.versions[0].permittedActions").value(Matchers.not(Matchers.hasItem("approve"))))
                .andExpect(jsonPath("$.versions[0].blockedActions.approve").value(Matchers.containsString("second approver")));
        mockMvc.perform(get("/admin/rate-tables/RT-00102").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.versions[0].permittedActions").value(Matchers.hasItems("approve", "reject")));
        mockMvc.perform(get("/admin/rate-tables/RT-00102").with(signedIn("configurator", "password")))
                .andExpect(jsonPath("$.versions[0].blockedActions.approve").value("Needs rate.publish."));
        mockMvc.perform(json(post("/admin/rate-tables/RT-00102/versions/2/approve"), "actuary",
                        "{\"effectiveFrom\":\"" + TODAY.plusDays(90) + "\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(Matchers.startsWith("You authored this rate version")));
    }

    // ── scheduled publication: concurrency and retry ───────────────────────────────────────────────────

    @Test
    void concurrentRunsPublishOnceAndAFailedRowStaysScheduledForRetry() throws Exception {
        scheduled("RT-00103", "Main Insured", 30, 34, "12.07", "TC-GOLD-1");
        scheduled("RT-00104", "Main Insured", 30, 34, "20.37", "TC-PLAT-1");
        LocalDate due = TODAY.plusDays(90);
        // RT-00104-v2's rates are changed behind the approval: its notice no longer matches, so it must not go live.
        Long item = jdbc.queryForObject("select min(i.id) from ins_rate_table_item i join ins_rate_table_version v on"
                + " v.id = i.version_id join ins_rate_table t on t.id = v.rate_table_id where t.record_ref = 'RT-00104'"
                + " and v.version_no = 2", Long.class);
        BigDecimal original = jdbc.queryForObject("select monthly_premium from ins_rate_table_item where id = ?",
                BigDecimal.class, item);
        jdbc.update("update ins_rate_table_item set monthly_premium = 1.00 where id = ?", item);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<List<String>>> runs = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            Callable<List<String>> run = () -> {
                start.await();
                try {
                    return versions.publishDue(due);
                } catch (IllegalStateException partial) {
                    assertThat(partial.getMessage()).contains("left scheduled for retry").contains("no recorded notice matches");
                    return List.of();
                }
            };
            runs.add(pool.submit(run));
        }
        start.countDown();
        List<String> published = new ArrayList<>();
        for (Future<List<String>> run : runs) {
            published.addAll(run.get());
        }
        pool.shutdown();
        // A partial run reports failure but keeps what it published; together the two runs published RT-00103 once.
        assertThat(events("RateVersionPublished", "RT-00103-v2")).isEqualTo(1);
        assertThat(versionStatus("RT-00103", 2)).isEqualTo("PUBLISHED");
        assertThat(versionStatus("RT-00104", 2)).isEqualTo("SCHEDULED");
        assertThat(events("RateVersionPublished", "RT-00104-v2")).isZero();
        assertThat(published).doesNotContain("RT-00104-v2");
        // Retry after the rates are restored: published once, on the business day it actually went live.
        jdbc.update("update ins_rate_table_item set monthly_premium = ? where id = ?", original, item);
        assertThat(versions.publishDue(due.plusDays(1))).containsExactly("RT-00104-v2");
        assertThat(versions.publishDue(due.plusDays(1))).isEmpty();
        assertThat(events("RateVersionPublished", "RT-00104-v2")).isEqualTo(1);
        assertThat(jdbc.queryForObject("select v.valid_from from ins_rate_table_version v join ins_rate_table t on"
                + " t.id = v.rate_table_id where t.record_ref = 'RT-00104' and v.version_no = 2", LocalDate.class))
                .isEqualTo(due.plusDays(1));
    }

    @Test
    void aRunWithoutABusinessDateIsRefused() {
        assertThatThrownBy(() -> versions.publishDue(null)).isInstanceOf(IllegalArgumentException.class);
    }

    // ── Botswana business date ─────────────────────────────────────────────────────────────────────────

    @Test
    void rateWrittenJustAfterGaboroneMidnightIsDatedThatBusinessDay() {
        ZoneId previous = BusinessTime.zone();
        try {
            new BusinessTime("Africa/Gaborone");
            // 22:30 UTC is 00:30 the next day in Gaborone (UTC+2): the content date, and so the earliest notice date.
            LocalDateTime afterMidnight = LocalDateTime.ofInstant(Instant.parse("2027-03-31T22:30:00Z"), ZoneId.systemDefault());
            LocalDateTime beforeMidnight = LocalDateTime.ofInstant(Instant.parse("2027-03-31T21:59:00Z"), ZoneId.systemDefault());
            assertThat(BusinessTime.toLocal(afterMidnight).toLocalDate()).isEqualTo(LocalDate.of(2027, 4, 1));
            assertThat(BusinessTime.toLocal(beforeMidnight).toLocalDate()).isEqualTo(LocalDate.of(2027, 3, 31));
            assertThat(LocalDate.now(BusinessTime.zone())).isEqualTo(BusinessTime.today());
        } finally {
            new BusinessTime(previous.getId());
        }
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────────

    /** v2 of {@code ref} with one band repriced, saved and submitted by {@code author}. */
    private void draftAndSubmit(String ref, String author, String lifeType, int from, int to, String premium)
            throws Exception {
        String csv = mockMvc.perform(get("/admin/rate-tables/" + ref + "/export").with(signedIn("admin", "password")))
                .andReturn().getResponse().getContentAsString();
        StringBuilder rows = new StringBuilder();
        for (String line : csv.lines().skip(1).toList()) {
            String[] cells = line.split(",");
            String price = cells[2].equals(lifeType) && cells[3].equals(String.valueOf(from))
                    && cells[4].equals(String.valueOf(to)) ? premium : cells[6];
            rows.append(rows.length() == 0 ? "" : ",").append("{\"lifeType\":\"").append(cells[2])
                    .append("\",\"ageFrom\":").append(cells[3]).append(",\"ageTo\":").append(cells[4])
                    .append(",\"coverAmount\":").append(cells[5]).append(",\"monthlyPremium\":").append(price).append('}');
        }
        mockMvc.perform(json(put("/admin/rate-tables/" + ref + "/grid"), author, "{\"baseVersion\":1,\"rows\":[" + rows + "]}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/admin/rate-tables/" + ref + "/versions/2/submit").with(signedIn(author, "password")))
                .andExpect(status().isOk());
    }

    private void scheduled(String ref, String lifeType, int from, int to, String premium, String evidence) throws Exception {
        draftAndSubmit(ref, "configurator", lifeType, from, to, premium);
        mockMvc.perform(json(post("/admin/rate-tables/" + ref + "/versions/2/notice"), "configurator",
                        "{\"evidenceRef\":\"" + evidence + "\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(json(post("/admin/rate-tables/" + ref + "/versions/2/approve"), "actuary",
                        "{\"effectiveFrom\":\"" + TODAY.plusDays(90) + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.versions[0].status").value("SCHEDULED"));
    }

    /** A released new product: its plan with Main Insured and Spouse lives, as a release leaves it (flat-priced). */
    private void newProduct(String name, String plan) {
        Long source = jdbc.queryForObject("select id from ins_product where name = 'Term Life'", Long.class);
        copy("ins_product", source, Map.of("name", name));
        Long product = jdbc.queryForObject("select id from ins_product where name = ?", Long.class, name);
        Long tierSource = jdbc.queryForObject("select min(id) from ins_cover_tier where product_id = ?", Long.class, source);
        copy("ins_cover_tier", tierSource, Map.of("product_id", product, "name", plan));
        Long tier = jdbc.queryForObject("select id from ins_cover_tier where product_id = ? and name = ?", Long.class,
                product, plan);
        Long self = jdbc.queryForObject("select id from relationship_type where is_self_relationship = true", Long.class);
        Long spouse = jdbc.queryForObject("select id from relationship_type where relationship_name = 'Spouse'", Long.class);
        jdbc.update("insert into ins_life_assured_rule (tier_id, relationship_type_id, min_age, max_age, max_count,"
                + " display_order) values (?, ?, 18, 65, 1, 1)", tier, self);
        jdbc.update("insert into ins_life_assured_rule (tier_id, relationship_type_id, min_age, max_age, max_count,"
                + " display_order) values (?, ?, 18, 65, 1, 2)", tier, spouse);
    }

    /** Copies a row, overriding some columns (the id is generated). */
    private void copy(String table, Long id, Map<String, Object> overrides) {
        List<String> columns = jdbc.queryForList("select lower(column_name) from information_schema.columns where"
                + " lower(table_name) = ? and lower(column_name) <> 'id' order by ordinal_position", String.class, table);
        List<Object> args = new ArrayList<>();
        StringBuilder select = new StringBuilder();
        for (String column : columns) {
            select.append(select.length() == 0 ? "" : ", ");
            if (overrides.containsKey(column)) {
                select.append('?');
                args.add(overrides.get(column));
            } else {
                select.append(column);
            }
        }
        args.add(id);
        jdbc.update("insert into " + table + " (" + String.join(", ", columns) + ") select " + select + " from " + table
                + " where id = ?", args.toArray());
    }

    private BigDecimal price(String product, String plan, int age) {
        return tx.execute(s -> {
            CoverTier tier = em.createQuery("select t from CoverTier t where t.product.name = :p and t.name = :n",
                    CoverTier.class).setParameter("p", product).setParameter("n", plan).getSingleResult();
            return rates.pricePolicy(tier, List.of(new RateTableService.LifeToPrice("Main Insured", "A",
                    TODAY.minusYears(age).minusDays(10))), TODAY).map(RateTableService.PolicyPrice::monthlyTotal).orElse(null);
        });
    }

    private List<Object[]> policies(String product, String plan) {
        return tx.execute(s -> em.createQuery("select p.ref, p.premium, p.rateTableVersion from InsurancePolicy p"
                        + " where p.product = :p and p.tier = :t order by p.ref", Object[].class)
                .setParameter("p", product).setParameter("t", plan).getResultList());
    }

    private int events(String type, String aggregate) {
        return jdbc.queryForObject("select count(*) from int_outbox_event where event_type = ? and aggregate_ref = ?",
                Integer.class, type, aggregate);
    }

    private int tables() {
        return jdbc.queryForObject("select count(*) from ins_rate_table", Integer.class);
    }

    private String versionStatus(String ref, int version) {
        return jdbc.queryForObject("select v.status from ins_rate_table_version v join ins_rate_table t on"
                + " t.id = v.rate_table_id where t.record_ref = ? and v.version_no = ?", String.class, ref, version);
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String user, String body) {
        return request.with(signedIn(user, "password")).contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
