package com.nsure.servicing;

import static com.nsure.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Nsure 08: policy renewal and endorsement lifecycle with effective-date jobs (report findings NS-27, NS-28, NS-29,
 * NS-30, NS-31), with the controls on as they are by default.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:nsure-renewal-endorsement;DB_CLOSE_DELAY=-1",
        "nsure.servicing.endorsement.preview-required=true",
        "nsure.servicing.endorsement.independent-approval=true",
        "nsure.group.renewal.on-anniversary=true",
        "nsure.group.renewal.actuarial-threshold-percent=25"})
@AutoConfigureMockMvc
class RenewalEndorsementLifecycleTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private DueWorkRunner dueWork;

    // ── NS-30 (POL-10843): Bronze to Gold keeps the loading, is underwritten and then approved by someone else ─────

    @Test
    void ns30_aLoadedBronzeToGoldChangeKeepsTheLoadingIsUnderwrittenThenApprovedAndMovesNoPhantomCommission()
            throws Exception {
        String plain = activePolicy("Kagiso Plain", "Family Funeral", "Bronze");
        String loaded = activePolicy("Naledi Loaded", "Family Funeral", "Bronze");
        // POL-10843 as reported: issued on an accepted offer with a 50% loading, the policy row showing 300,000 while
        // the covered life shows the plan's own cover.
        BigDecimal bronzePremium = jdbc.queryForObject("select premium from ins_policy where record_ref = ?",
                BigDecimal.class, loaded);
        loadPolicy(loaded, "50.00");
        jdbc.update("update ins_policy set amount = 300000, premium = ? where record_ref = ?",
                bronzePremium.multiply(new BigDecimal("1.5")).setScale(2, RoundingMode.HALF_UP), loaded);

        // NS-29: only this product's plans are offered, and the change types have readable names.
        String options = mockMvc.perform(get("/servicing/policies/" + loaded + "/endorsement-options")
                        .with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.product").value("Family Funeral"))
                .andExpect(jsonPath("$.loadingPercent").value(50.0))
                .andExpect(jsonPath("$.plans[*].name", hasItem("Gold")))
                .andExpect(jsonPath("$.types[?(@.code == 'RIDER')].label").value("Add a rider"))
                .andExpect(jsonPath("$.types[?(@.code == 'BENEFICIARY')].label").value("Add a beneficiary"))
                .andReturn().getResponse().getContentAsString();
        List<String> planNames = JsonPath.read(options, "$.plans[*].name");
        List<String> catalogue = jdbc.queryForList("select t.name from ins_cover_tier t join ins_product p"
                + " on p.id = t.product_id where p.name = 'Family Funeral' and t.active = true", String.class);
        assertThat(planNames).containsExactlyInAnyOrderElementsOf(catalogue);
        Double goldCover = ((List<Double>) JsonPath.read(options, "$.plans[?(@.name == 'Gold')].coverAmount")).get(0);

        String gold = "{\"type\":\"SUM_ASSURED\",\"tier\":\"Gold\",\"reason\":\"Customer upgrades to Gold\"}";
        String unloadedPreview = preview(plain, gold);
        BigDecimal unloaded = new BigDecimal(JsonPath.read(unloadedPreview, "$.newPremium").toString());

        String shown = mockMvc.perform(json(post("/servicing/policies/" + loaded + "/endorsements/preview"), "admin", gold))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.newSumAssured").value(goldCover))
                .andExpect(jsonPath("$.loadingPercent").value(50.0))
                .andExpect(jsonPath("$.route").value("UNDERWRITING"))
                .andExpect(jsonPath("$.approvals[0]").value("Underwriting"))
                .andExpect(jsonPath("$.approvals[1]").value("Second-person approval"))
                // No intermediary on the policy: no commission effect at all.
                .andExpect(jsonPath("$.commissionEffect").value(0.0))
                .andExpect(jsonPath("$.commissionBasis").value(containsString("no intermediary")))
                .andExpect(jsonPath("$.after").value(containsString("50% underwriting loading")))
                .andReturn().getResponse().getContentAsString();
        BigDecimal loadedPremium = new BigDecimal(JsonPath.read(shown, "$.newPremium").toString());
        assertThat(loadedPremium).isEqualByComparingTo(unloaded.multiply(new BigDecimal("1.5"))
                .setScale(2, RoundingMode.HALF_UP));
        String previewRef = JsonPath.read(shown, "$.previewRef");

        // NS-31: no confirmation without the preview it confirms.
        mockMvc.perform(json(post("/servicing/policies/" + loaded + "/endorsements"), "admin", gold))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("Preview the change")));
        String ref = JsonPath.read(mockMvc.perform(json(post("/servicing/policies/" + loaded + "/endorsements"), "admin",
                                withPreview(gold, previewRef)))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.status").value("REFERRED_UNDERWRITING"))
                        .andExpect(jsonPath("$.previewRef").value(previewRef))
                        .andExpect(jsonPath("$.typeLabel").value("Change of cover"))
                        .andReturn().getResponse().getContentAsString(), "$.ref");
        // A preview confirms once.
        mockMvc.perform(json(post("/servicing/policies/" + loaded + "/endorsements"), "admin", withPreview(gold, previewRef)))
                .andExpect(status().isConflict());
        assertPolicy(loaded, "300000", "Bronze");

        // Underwriting accepts the risk; the policy is still unchanged and the underwriter cannot also approve.
        mockMvc.perform(json(post("/servicing/endorsements/" + ref + "/decision"), "underwriter",
                        "{\"approve\":true,\"note\":\"Cover increase acceptable on existing evidence\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING_APPROVAL"))
                .andExpect(jsonPath("$.underwrittenBy").value("underwriter"));
        assertPolicy(loaded, "300000", "Bronze");
        mockMvc.perform(json(post("/servicing/endorsements/" + ref + "/decision"), "underwriter",
                        "{\"approve\":true,\"note\":\"Approving my own underwriting\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(json(post("/servicing/endorsements/" + ref + "/decision"), "admin",
                        "{\"approve\":true,\"note\":\"Approving my own request\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(json(post("/servicing/endorsements/" + ref + "/decision"), "secadmin",
                        "{\"approve\":true,\"note\":\"Second approval of the Gold upgrade\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPLIED"))
                .andExpect(jsonPath("$.commissionEffect").value(0.0))
                .andExpect(jsonPath("$.loadingPercent").value(50.0));

        // One sum assured everywhere: the policy and its covered life carry the Gold cover; the loading is kept.
        mockMvc.perform(get("/servicing/policies/" + loaded).with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.policy.tier").value("Gold"))
                .andExpect(jsonPath("$.policy.sumAssured").value(goldCover))
                .andExpect(jsonPath("$.policy.premium").value(loadedPremium.doubleValue()))
                .andExpect(jsonPath("$.lives[?(@.mainInsured == true)].coverAmount").value(goldCover));
        assertThat(new BigDecimal(JsonPath.read(mockMvc.perform(get("/servicing/policies/" + loaded
                                + "/endorsement-options").with(signedIn("admin", "password")))
                        .andReturn().getResponse().getContentAsString(), "$.loadingPercent").toString()))
                .isEqualByComparingTo("50");
    }

    // ── NS-31: a failed or stale preview cannot be confirmed; invalid dates are refused in words ────────────────

    @Test
    void ns31_aFailedStaleOrDifferentPreviewCannotBeConfirmed() throws Exception {
        String policy = activePolicy("Thato Stale", "Term Life", "Bronze");
        String start = jdbc.queryForObject("select cover_start_date from ins_policy where record_ref = ?", String.class,
                policy);
        String beforeCover = "{\"type\":\"FREQUENCY\",\"frequency\":\"ANNUAL\",\"effectiveDate\":\""
                + LocalDate.parse(start).minusDays(5) + "\",\"reason\":\"Pay yearly\"}";
        mockMvc.perform(json(post("/servicing/policies/" + policy + "/endorsements/preview"), "admin", beforeCover))
                .andExpect(status().is4xxClientError());
        // The failed preview gave no reference; confirming without one is refused.
        mockMvc.perform(json(post("/servicing/policies/" + policy + "/endorsements"), "admin", beforeCover))
                .andExpect(status().is4xxClientError());
        mockMvc.perform(json(post("/servicing/policies/" + policy + "/endorsements/preview"), "admin",
                        "{\"type\":\"FREQUENCY\",\"frequency\":\"ANNUAL\",\"effectiveDate\":\"2026-02-31\",\"reason\":\"Bad date\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value("The effective date must be a valid date (yyyy-mm-dd)."));

        String annual = "{\"type\":\"FREQUENCY\",\"frequency\":\"ANNUAL\",\"reason\":\"Pay yearly\"}";
        String previewRef = JsonPath.read(preview(policy, annual), "$.previewRef");
        // A different request cannot ride on this preview.
        mockMvc.perform(json(post("/servicing/policies/" + policy + "/endorsements"), "admin",
                        withPreview(annual.replace("ANNUAL", "QUARTERLY"), previewRef)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(containsString("not the one previewed")));
        // The policy changes after the preview: the preview is stale.
        jdbc.update("update ins_policy set row_version = row_version + 1 where record_ref = ?", policy);
        mockMvc.perform(json(post("/servicing/policies/" + policy + "/endorsements"), "admin", withPreview(annual, previewRef)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(containsString("has changed since preview")));
        // An expired preview is refused too.
        String expiring = JsonPath.read(preview(policy, annual), "$.previewRef");
        jdbc.update("update pol_endorsement_preview set expires_at = ? where record_ref = ?",
                java.sql.Timestamp.valueOf(java.time.LocalDateTime.now().minusDays(1)), expiring);
        mockMvc.perform(json(post("/servicing/policies/" + policy + "/endorsements"), "admin", withPreview(annual, expiring)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(containsString("expired")));
        // A fresh preview confirms.
        String freshPreview = preview(policy, annual);
        String fresh = JsonPath.read(freshPreview, "$.previewRef");
        // The screen times expiry from this zone-free figure rather than the server's local clock.
        assertThat(((Number) JsonPath.read(freshPreview, "$.validSeconds")).intValue()).isEqualTo(30 * 60);
        mockMvc.perform(json(post("/servicing/policies/" + policy + "/endorsements"), "admin", withPreview(annual, fresh)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPLIED"))
                .andExpect(jsonPath("$.typeLabel").value("Change of premium frequency"));
        // The same preview cannot be confirmed twice.
        mockMvc.perform(json(post("/servicing/policies/" + policy + "/endorsements"), "admin", withPreview(annual, fresh)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(containsString("already confirmed")));
    }

    // ── NS-29: custom cover on a single-plan product; fixed plans elsewhere; never another product's plan ─────────

    @Test
    void ns29_aSinglePlanProductTakesACustomAmountWithinItsLimitsAndOtherProductsKeepTheirOwnPlans() throws Exception {
        String funeral = activePolicy("Lesedi Plans", "Family Funeral", "Bronze");
        mockMvc.perform(json(post("/servicing/policies/" + funeral + "/endorsements/preview"), "admin",
                        "{\"type\":\"SUM_ASSURED\",\"tier\":\"Platinum Shield\",\"reason\":\"Not this product's plan\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("not available for Family Funeral")));
        mockMvc.perform(json(post("/servicing/policies/" + funeral + "/endorsements/preview"), "admin",
                        "{\"type\":\"SUM_ASSURED\",\"amount\":\"60000\",\"reason\":\"Custom amount\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("fixed plans only")));

        // A single-plan product: its only plan's rates price any amount within the limits.
        String single = activePolicy("Mpho Single", "Term Life", "Bronze");
        jdbc.update("update ins_cover_tier set active = false where name <> 'Bronze' and product_id ="
                + " (select id from ins_product where name = 'Term Life')");
        try {
            String options = mockMvc.perform(get("/servicing/policies/" + single + "/endorsement-options")
                            .with(signedIn("admin", "password")))
                    .andExpect(jsonPath("$.customCoverAllowed").value(true))
                    .andExpect(jsonPath("$.plans.length()").value(1))
                    .andReturn().getResponse().getContentAsString();
            BigDecimal max = new BigDecimal(JsonPath.read(options, "$.customCoverMax").toString());
            BigDecimal sa = jdbc.queryForObject("select amount from ins_policy where record_ref = ?", BigDecimal.class,
                    single);
            BigDecimal premium = jdbc.queryForObject("select premium from ins_policy where record_ref = ?",
                    BigDecimal.class, single);
            BigDecimal doubled = sa.multiply(BigDecimal.valueOf(2));
            mockMvc.perform(json(post("/servicing/policies/" + single + "/endorsements/preview"), "admin",
                            "{\"type\":\"SUM_ASSURED\",\"amount\":\"" + doubled.toPlainString() + "\",\"reason\":\"Twice the cover\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.newSumAssured").value(doubled.doubleValue()))
                    .andExpect(jsonPath("$.route").value("UNDERWRITING"))
                    .andExpect(jsonPath("$.after").value(containsString("custom cover")))
                    .andExpect(jsonPath("$.newPremium").value(not(premium.doubleValue())));
            mockMvc.perform(json(post("/servicing/policies/" + single + "/endorsements/preview"), "admin",
                            "{\"type\":\"SUM_ASSURED\",\"amount\":\"" + max.add(BigDecimal.ONE).toPlainString()
                                    + "\",\"reason\":\"Above the limit\"}"))
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.message").value(containsString("must be from")));
            // A decrease is not applied on the requester's word: a second person approves it.
            mockMvc.perform(json(post("/servicing/policies/" + single + "/endorsements/preview"), "admin",
                            "{\"type\":\"SUM_ASSURED\",\"amount\":\"" + sa.divide(BigDecimal.valueOf(2)).toPlainString()
                                    + "\",\"reason\":\"Half the cover\"}"))
                    .andExpect(jsonPath("$.route").value("APPROVAL"));
        } finally {
            jdbc.update("update ins_cover_tier set active = true where product_id ="
                    + " (select id from ins_product where name = 'Term Life')");
        }
    }

    // ── NS-27: individual renewal at the term end, only with valid consent and a second person's approval ──────

    @Test
    void ns27_aTermPolicyIsProposedOnceRenewsOnItsDateWithConsentAndApprovalAndOtherwiseExpires() throws Exception {
        String policy = activePolicy("Boitumelo Renew", "Term Life", "Bronze");
        LocalDate today = LocalDate.now();
        LocalDate termEnd = today.plusDays(20);
        jdbc.update("update ins_policy set term_years = 10, cover_end_date = ? where record_ref = ?", termEnd, policy);

        runDueWork();
        String listed = mockMvc.perform(get("/servicing/renewals?policyRef=" + policy).with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].status").value("PROPOSED"))
                .andExpect(jsonPath("$[0].termEnd").value(termEnd.toString()))
                .andExpect(jsonPath("$[0].effectiveDate").value(termEnd.plusDays(1).toString()))
                .andExpect(jsonPath("$[0].newCoverEnd").value(termEnd.plusYears(10).toString()))
                .andReturn().getResponse().getContentAsString();
        String renewal = JsonPath.read(listed, "$[0].ref");
        assertThat(events("PolicyRenewalDue", policy)).isEqualTo(1);
        // Repeated runs propose nothing twice.
        runDueWork();
        runDueWork();
        assertThat(jdbc.queryForObject("select count(*) from pol_renewal where policy_ref = ?", Long.class, policy))
                .isEqualTo(1);
        assertThat(events("PolicyRenewalDue", policy)).isEqualTo(1);

        // No decision before the policyholder accepts; the recorder of the consent does not decide it.
        mockMvc.perform(json(post("/servicing/renewals/" + renewal + "/decision"), "secadmin",
                        "{\"approve\":true,\"note\":\"Too early to approve\"}"))
                .andExpect(status().isConflict());
        mockMvc.perform(json(post("/servicing/renewals/" + renewal + "/acceptance"), "admin",
                        "{\"consentGivenOn\":\"" + today.plusDays(1) + "\",\"consentEvidence\":\"Signed renewal form\"}"))
                .andExpect(status().isUnprocessableEntity());
        mockMvc.perform(json(post("/servicing/renewals/" + renewal + "/acceptance"), "admin",
                        "{\"consentEvidence\":\"Signed renewal form RF-1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"));
        mockMvc.perform(json(post("/servicing/renewals/" + renewal + "/decision"), "admin",
                        "{\"approve\":true,\"note\":\"Approving my own consent\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(json(post("/servicing/renewals/" + renewal + "/decision"), "secadmin",
                        "{\"approve\":true,\"note\":\"Renewal terms checked\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));

        // Approved but not yet due: nothing changes.
        runDueWork();
        assertThat(jdbc.queryForObject("select cover_end_date from ins_policy where record_ref = ?", LocalDate.class,
                policy)).isEqualTo(termEnd);

        // The renewal date comes (the term ended yesterday). Two nodes run the work at once: it is applied once.
        moveTermEnd(policy, renewal, today.minusDays(1));
        concurrently(2, () -> dueWork.run("system"));
        mockMvc.perform(json(post("/servicing/term-ends/run"), "admin", "{}")).andExpect(status().isOk());
        mockMvc.perform(get("/servicing/policies/" + policy).with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.policy.contractStatus").value("Active"))
                .andExpect(jsonPath("$.policy.coverEndDate").value(today.minusDays(1).plusYears(10).toString()));
        mockMvc.perform(get("/servicing/renewals?policyRef=" + policy).with(signedIn("admin", "password")))
                .andExpect(jsonPath("$[0].status").value("APPLIED"));
        assertThat(events("PolicyRenewed", policy)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from svc_due_work where action_key = ? and status = 'DONE'",
                Long.class, "RENEWAL_APPLY:" + renewal)).isEqualTo(1);
        runDueWork();
        assertThat(events("PolicyRenewed", policy)).isEqualTo(1);
    }

    @Test
    void ns27_aRenewalWhoseConsentExpiredIsNotAppliedAndTheTermEnds() throws Exception {
        String policy = activePolicy("Onkemetse Consent", "Term Life", "Bronze");
        LocalDate today = LocalDate.now();
        jdbc.update("update ins_policy set term_years = 10, cover_end_date = ? where record_ref = ?", today.plusDays(10),
                policy);
        runDueWork();
        String renewal = jdbc.queryForObject("select record_ref from pol_renewal where policy_ref = ?", String.class, policy);
        mockMvc.perform(json(post("/servicing/renewals/" + renewal + "/acceptance"), "admin",
                        "{\"consentEvidence\":\"Call recording CR-77\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(json(post("/servicing/renewals/" + renewal + "/decision"), "secadmin",
                        "{\"approve\":true,\"note\":\"Renewal terms checked\"}"))
                .andExpect(jsonPath("$.status").value("APPROVED"));
        moveTermEnd(policy, renewal, today.minusDays(1));
        // The consent lapsed before the renewal date.
        jdbc.update("update pol_renewal set consent_expires_on = ? where record_ref = ?", today.minusDays(2), renewal);

        runDueWork();
        mockMvc.perform(get("/servicing/renewals?policyRef=" + policy).with(signedIn("admin", "password")))
                .andExpect(jsonPath("$[0].status").value("CONSENT_EXPIRED"))
                .andExpect(jsonPath("$[0].outcomeNote").value(containsString("consent expired")));
        mockMvc.perform(get("/servicing/due-work?status=OPEN").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$[?(@.actionKey == 'RENEWAL_APPLY:" + renewal + "')].status").value("EXCEPTION"));
        assertThat(events("PolicyRenewed", policy)).isZero();
        mockMvc.perform(json(post("/servicing/term-ends/run"), "admin", "{}")).andExpect(status().isOk());
        mockMvc.perform(get("/servicing/policies/" + policy).with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.policy.contractStatus").value("Terminated"))
                .andExpect(jsonPath("$.policy.terminationReason").value("EXPIRY"));

        // The exception is closed by a person with a note.
        Integer id = ((List<Integer>) JsonPath.read(mockMvc.perform(get("/servicing/due-work?status=OPEN")
                        .with(signedIn("admin", "password"))).andReturn().getResponse().getContentAsString(),
                "$[?(@.actionKey == 'RENEWAL_APPLY:" + renewal + "')].id")).get(0);
        mockMvc.perform(json(post("/servicing/due-work/" + id + "/action"), "admin",
                        "{\"action\":\"RESOLVE\",\"note\":\"Customer told; policy expired\"}"))
                .andExpect(jsonPath("$.status").value("RESOLVED"))
                .andExpect(jsonPath("$.resolvedBy").value("admin"));
    }

    @Test
    void ns30_anApprovedFutureDatedChangeWaitsForItsDateAndIsAppliedOnce() throws Exception {
        String policy = activePolicy("Gaone Scheduled", "Term Life", "Bronze");
        String change = "{\"type\":\"PAYER\",\"payerName\":\"Kabo Payer\",\"payerRelationship\":\"Spouse\","
                + "\"effectiveDate\":\"" + LocalDate.now().plusDays(5) + "\",\"reason\":\"Spouse pays from next month\"}";
        String ref = JsonPath.read(mockMvc.perform(json(post("/servicing/policies/" + policy + "/endorsements"), "admin",
                                withPreview(change, JsonPath.read(preview(policy, change), "$.previewRef"))))
                        .andExpect(jsonPath("$.status").value("SCHEDULED"))
                        .andReturn().getResponse().getContentAsString(), "$.ref");
        runDueWork();
        assertThat(jdbc.queryForObject("select payer_name from ins_policy where record_ref = ?", String.class, policy))
                .isNull();
        jdbc.update("update pol_endorsement set effective_date = ? where record_ref = ?", LocalDate.now(), ref);
        concurrently(3, () -> dueWork.run("system"));
        assertThat(jdbc.queryForObject("select payer_name from ins_policy where record_ref = ?", String.class, policy))
                .isEqualTo("Kabo Payer");
        assertThat(jdbc.queryForObject("select status from pol_endorsement where record_ref = ?", String.class, ref))
                .isEqualTo("APPLIED");
        assertThat(events("PolicyChanged", policy)).isEqualTo(1);
    }

    // ── NS-28: group renewal on the anniversary; a large cut needs an actuary; the current year is kept ─────────

    @Test
    void ns28_aGroupRenewalIsScheduledForTheAnniversaryAndALargeCutNeedsAnActuary() throws Exception {
        String scheme = "SCH-001";
        LocalDate anniversary = jdbc.queryForObject("select renewal_date from ins_scheme where record_ref = ?",
                LocalDate.class, scheme);
        int premium = jdbc.queryForObject("select premium from ins_scheme where record_ref = ?", Integer.class, scheme);
        int year = jdbc.queryForObject("select policy_year from ins_scheme where record_ref = ?", Integer.class, scheme);

        mockMvc.perform(json(post("/group-life/schemes/" + scheme + "/events"), "admin",
                        "{\"eventType\":\"RENEWAL\",\"rateChangePercent\":-60,\"effectiveDate\":\"" + LocalDate.now()
                                + "\",\"reason\":\"Renewal today\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("anniversary")));
        mockMvc.perform(json(post("/group-life/schemes/" + scheme + "/events"), "admin",
                        "{\"eventType\":\"RENEWAL\",\"rateChangePercent\":-95,\"reason\":\"Too deep a cut\"}"))
                .andExpect(status().isUnprocessableEntity());
        String ref = JsonPath.read(mockMvc.perform(json(post("/group-life/schemes/" + scheme + "/events"), "admin",
                                "{\"eventType\":\"RENEWAL\",\"rateChangePercent\":-60,\"reason\":\"Claims experience\"}"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.effectiveDate").value(anniversary.toString()))
                        .andExpect(jsonPath("$.actuarialSignOffRequired").value(true))
                        .andReturn().getResponse().getContentAsString(), "$.ref");
        mockMvc.perform(json(post("/group-life/events/" + ref + "/decision"), "secadmin",
                        "{\"approve\":true,\"note\":\"Commercially agreed\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("AWAITING_ACTUARIAL"));
        // Nothing has changed yet: same premium, same policy year.
        assertScheme(scheme, premium, year);
        runDueWork();
        assertScheme(scheme, premium, year);
        // Neither the requester nor the approver signs off; an actuary does.
        mockMvc.perform(json(post("/group-life/events/" + ref + "/actuarial-decision"), "admin",
                        "{\"approve\":true,\"note\":\"My own request\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(json(post("/group-life/events/" + ref + "/actuarial-decision"), "actuary",
                        "{\"approve\":true,\"note\":\"Experience supports the cut\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SCHEDULED"))
                .andExpect(jsonPath("$.actuarialBy").value("actuary"));
        runDueWork();
        assertScheme(scheme, premium, year);

        // The anniversary comes: the renewal applies once, from that date.
        jdbc.update("update ins_scheme set renewal_date = ? where record_ref = ?", LocalDate.now(), scheme);
        jdbc.update("update grp_scheme_event set effective_date = ? where record_ref = ?", LocalDate.now(), ref);
        jdbc.update("update grp_scheme_year set end_date = ? where year_status = 'CURRENT' and scheme_id ="
                + " (select id from ins_scheme where record_ref = ?)", LocalDate.now().minusDays(1), scheme);
        concurrently(2, () -> dueWork.run("system"));
        assertThat(jdbc.queryForObject("select policy_year from ins_scheme where record_ref = ?", Integer.class, scheme))
                .isEqualTo(year + 1);
        assertThat(jdbc.queryForObject("select status from grp_scheme_event where record_ref = ?", String.class, ref))
                .isEqualTo("APPLIED");
        assertThat(events("SchemeRenewed", scheme)).isEqualTo(1);
        runDueWork();
        assertThat(jdbc.queryForObject("select policy_year from ins_scheme where record_ref = ?", Integer.class, scheme))
                .isEqualTo(year + 1);
    }

    // ── helpers ────────────────────────────────────────────────────────────────────────────────────────────

    private String activePolicy(String name, String product, String tier) throws Exception {
        String customer = JsonPath.read(mockMvc.perform(json(post("/portfolio/customers"), "admin", "{\"name\":\"" + name
                                + "\",\"email\":\"r" + Math.abs(name.hashCode()) + "@example.com\",\"phone\":\"+267 71 900 002\","
                                + "\"dateOfBirth\":\"" + LocalDate.now().minusYears(36) + "\"}"))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(post("/portfolio/customers/" + customer + "/kyc").with(signedIn("admin", "password")))
                .andExpect(status().isOk());
        String policy = JsonPath.read(mockMvc.perform(json(post("/portfolio/policies"), "admin", "{\"customerRef\":\""
                                + customer + "\",\"product\":\"" + product + "\",\"tier\":\"" + tier + "\"}"))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(json(post("/portfolio/policies/" + policy + "/payments"), "admin", "{\"method\":\"Bank EFT\"}"))
                .andExpect(status().isOk());
        return policy;
    }

    /** The policy was issued on an accepted offer carrying this loading (as POL-10843 was). */
    private void loadPolicy(String policy, String loading) {
        String app = "APP-T" + policy.substring(4);
        jdbc.update("update ins_policy set application_ref = ? where record_ref = ?", app, policy);
        jdbc.update("insert into uw_case (record_ref, application_ref, product, sum_assured, applied_premium,"
                        + " aggregate_exposure, rule_set_version, status, decision, loading_percent, offer_version,"
                        + " offer_status, created_at, updated_at, row_version) values (?, ?, 'Family Funeral', 25000, 25,"
                        + " 25000, 'v1', 'ACCEPTED', 'ACCEPT_WITH_TERMS', ?, 1, 'ACCEPTED', current_timestamp,"
                        + " current_timestamp, 0)",
                "UW-T" + policy.substring(4), app, new BigDecimal(loading));
    }

    private String preview(String policy, String body) throws Exception {
        return mockMvc.perform(json(post("/servicing/policies/" + policy + "/endorsements/preview"), "admin", body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.previewRef").exists())
                .andReturn().getResponse().getContentAsString();
    }

    private static String withPreview(String body, String previewRef) {
        return body.substring(0, body.length() - 1) + ",\"previewRef\":\"" + previewRef + "\"}";
    }

    private void assertPolicy(String policy, String amount, String tier) {
        assertThat(jdbc.queryForObject("select amount from ins_policy where record_ref = ?", BigDecimal.class, policy))
                .isEqualByComparingTo(amount);
        assertThat(jdbc.queryForObject("select tier from ins_policy where record_ref = ?", String.class, policy))
                .isEqualTo(tier);
    }

    private void assertScheme(String scheme, int premium, int year) {
        assertThat(jdbc.queryForObject("select premium from ins_scheme where record_ref = ?", Integer.class, scheme))
                .isEqualTo(premium);
        assertThat(jdbc.queryForObject("select policy_year from ins_scheme where record_ref = ?", Integer.class, scheme))
                .isEqualTo(year);
    }

    /** The renewal date arrives: the term ended on {@code end}. */
    private void moveTermEnd(String policy, String renewal, LocalDate end) {
        jdbc.update("update ins_policy set cover_end_date = ? where record_ref = ?", end, policy);
        jdbc.update("update pol_renewal set term_end = ?, effective_date = ?, new_cover_end = ? where record_ref = ?",
                end, end.plusDays(1), end.plusYears(10), renewal);
    }

    private void runDueWork() throws Exception {
        mockMvc.perform(json(post("/servicing/due-work/run"), "admin", "{}")).andExpect(status().isOk());
    }

    /** Runs the same work on several threads at once, as several nodes (or a restart overlapping a run) would. */
    private static void concurrently(int threads, Runnable work) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> runs = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            runs.add(pool.submit(() -> {
                start.await();
                work.run();
                return null;
            }));
        }
        start.countDown();
        for (Future<?> run : runs) {
            run.get(60, TimeUnit.SECONDS);
        }
        pool.shutdown();
    }

    private long events(String type, String aggregate) {
        return jdbc.queryForObject("select count(*) from int_outbox_event where event_type = ? and aggregate_ref = ?",
                Long.class, type, aggregate);
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String user, String body) {
        return request.with(signedIn(user, "password")).contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
