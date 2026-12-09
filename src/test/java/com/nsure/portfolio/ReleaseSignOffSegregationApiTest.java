package com.nsure.portfolio;

import static com.nsure.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.time.LocalDate;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * NS-03 (UI test report 2026-12-07): one Super Admin approved CFG-005, gave all three Finance, Legal and Commercial
 * sign-offs and activated it. Now each sign-off belongs to the approved revision, each function is given by a
 * different person who holds that function's permission and neither made nor approved the release, a material change
 * or a return to draft voids the sign-offs, and which functions sign off is itself a maker-checker setting.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:nsure-release-signoffs;DB_CLOSE_DELAY=-1",
        "nsure.product.release-signoffs=true"})
@AutoConfigureMockMvc
class ReleaseSignOffSegregationApiTest {

    private static final String RULES = """
            {"ageBasis":"LAST_BIRTHDAY","cessationAge":70,"lapseAfterMissedPremiums":2,"coolingOffDays":30,
             "refundOnCancellation":"FULL_WITHIN_COOLING_OFF","maxBeneficiaries":3}""";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private ProductRelease release;

    @Test
    void oneAdministratorCannotApproveSignOffAndActivateAlone() throws Exception {
        String ref = approved("Segregated Life", "SG-01");

        // The approved release lists its outstanding sign-offs; Activate is not offered yet.
        mockMvc.perform(get("/portfolio/product-configs/" + ref + "/checklist").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.passed").value(false))
                .andExpect(jsonPath("$.actions").value(Matchers.hasItem("signoff")))
                .andExpect(jsonPath("$.actions").value(Matchers.not(Matchers.hasItem("activate"))))
                .andExpect(jsonPath("$.items[?(@.key == 'signoffs')].ok").value(false))
                .andExpect(jsonPath("$.items[?(@.key == 'signoffs')].detail")
                        .value(Matchers.hasItem(Matchers.containsString("finance.signoff"))))
                .andExpect(jsonPath("$.signOffs.outstanding.length()").value(3))
                .andExpect(jsonPath("$.signOffs.approvedBy").value("admin"))
                .andExpect(jsonPath("$.signOffs.allowedActions.length()").value(0));
        mockMvc.perform(get("/portfolio/product-configs/" + ref + "/signoff-status")
                        .with(signedIn("finance.signoff", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.allowedActions").value(Matchers.contains("SIGN_OFF_FINANCE")))
                .andExpect(jsonPath("$.functions[?(@.function == 'LEGAL')].youCannotSignBecause")
                        .value(Matchers.hasItem(Matchers.containsString("Legal Sign-off"))))
                .andExpect(jsonPath("$.blockers[*].code").value(Matchers.hasItem("MISSING_SIGNOFF")));

        // Super Admin no longer holds the sign-off codes (migration 240 gave it all three).
        signOff(ref, "admin", "FINANCE").andExpect(status().isForbidden());
        // Even holding every code, the approver cannot sign their own approval ...
        grant("admin", "SIGN_OFF_FINANCE", "SIGN_OFF_LEGAL", "SIGN_OFF_COMMERCIAL");
        for (String function : new String[] {"FINANCE", "LEGAL", "COMMERCIAL"}) {
            signOff(ref, "admin", function)
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.message").value(Matchers.containsString("You approved")));
        }
        // ... the maker cannot sign their own release ...
        grant("configurator", "SIGN_OFF_LEGAL");
        signOff(ref, "configurator", "LEGAL")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("You made")));
        // ... and one person holding every code signs only one function.
        grant("secadmin", "SIGN_OFF_FINANCE", "SIGN_OFF_LEGAL", "SIGN_OFF_COMMERCIAL");
        signOff(ref, "secadmin", "FINANCE").andExpect(status().isOk());
        signOff(ref, "secadmin", "LEGAL")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("each function is signed by a"
                        + " different person")));
        // A function decides once per revision.
        signOff(ref, "finance.signoff", "FINANCE")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("final for the revision")));
        // A function's role signs only its own function.
        signOff(ref, "legal.signoff", "COMMERCIAL").andExpect(status().isForbidden());

        mockMvc.perform(post("/portfolio/product-configs/" + ref + "/activate").with(signedIn("admin", "password")))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("needs the legal, commercial")));

        signOff(ref, "legal.signoff", "LEGAL").andExpect(status().isOk());
        signOff(ref, "commercial.signoff", "COMMERCIAL").andExpect(status().isOk());

        // A signer does not activate what they signed off.
        mockMvc.perform(post("/portfolio/product-configs/" + ref + "/activate").with(signedIn("secadmin", "password")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("You gave the Finance sign-off")));
        mockMvc.perform(get("/portfolio/product-configs/" + ref + "/checklist").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.items[?(@.key == 'signoffs')].ok").value(true))
                .andExpect(jsonPath("$.actions").value(Matchers.hasItem("activate")))
                .andExpect(jsonPath("$.signOffs.allowedActions").value(Matchers.contains("ACTIVATE")));
        mockMvc.perform(post("/portfolio/product-configs/" + ref + "/activate").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("Active"));

        // Evidence: one decision per function on the revision, by three different user ids, and the audit trail.
        assertThat(jdbc.queryForObject("select count(distinct signed_by_id) from prod_release_signoff s join"
                + " prod_release_revision r on r.id = s.revision_id where r.config_ref = ? and r.status = 'RELEASED'",
                Integer.class, ref)).isEqualTo(3);
        assertThat(jdbc.queryForObject("select count(*) from audit_evidence where entity_ref = ? and action in"
                + " ('Release revision opened', 'Finance sign-off given', 'Legal sign-off given',"
                + " 'Commercial sign-off given', 'Release sign-offs verified')", Integer.class, ref)).isEqualTo(5);
        // The database refuses a second decision for a function of the same revision, whatever the caller.
        Long revision = jdbc.queryForObject("select id from prod_release_revision where config_ref = ?", Long.class,
                ref);
        assertThatThrownBy(() -> jdbc.update("insert into prod_release_signoff (config_ref, version_no, function_code,"
                + " manifest_checksum, signed_by, signed_at, decision, revision_id) values (?, 1, 'FINANCE', 'x', 'x',"
                + " CURRENT_TIMESTAMP, 'APPROVED', ?)", ref, revision))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void distinctAssignedSignatoriesCompleteTheRelease() throws Exception {
        String ref = approved("Signatory Life", "SG-02");
        signOff(ref, "finance.signoff", "FINANCE").andExpect(status().isOk());
        signOff(ref, "legal.signoff", "LEGAL").andExpect(status().isOk());
        signOff(ref, "commercial.signoff", "COMMERCIAL")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.functionCode == 'COMMERCIAL')].signedBy").value(Matchers.hasItem(
                        "commercial.signoff")));
        mockMvc.perform(post("/portfolio/product-configs/" + ref + "/activate").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("Active"));
        mockMvc.perform(get("/portfolio/product-configs/" + ref + "/signoff-status").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.revisionStatus").value("RELEASED"))
                .andExpect(jsonPath("$.complete").value(true));
    }

    @Test
    void aMaterialChangeOrReturnToDraftVoidsTheSignOffs() throws Exception {
        String ref = approved("Revised Life", "SG-03");
        signOff(ref, "finance.signoff", "FINANCE").andExpect(status().isOk());

        // Saving straight to Active skips the sign-offs, so it is refused.
        mockMvc.perform(json(put("/portfolio/product-configs/" + ref), "admin",
                        body("Revised Life", "SG-03", RULES, 300, "Active")))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("cannot be saved as Active")));

        // A manifest component changes after approval (a new formula version): no sign-off is taken against it.
        String formula = mockMvc.perform(json(post("/portfolio/formulas"), "configurator",
                        "{\"formulaCode\":\"LOADING\",\"expression\":\"base x (1 + loading / 100), rounded per life\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        int version = JsonPath.read(formula, "$.versionNo");
        mockMvc.perform(post("/portfolio/formulas/LOADING/versions/" + version + "/approve")
                        .with(signedIn("admin", "password")))
                .andExpect(status().isOk());
        signOff(ref, "legal.signoff", "LEGAL")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("changed since admin approved it")));
        mockMvc.perform(get("/portfolio/product-configs/" + ref + "/signoff-status").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.manifestMatches").value(false))
                .andExpect(jsonPath("$.blockers[*].code").value(Matchers.hasItem("MANIFEST_CHANGED")));

        // Returned to draft and approved again: a new revision, and the earlier Finance sign-off no longer counts.
        mockMvc.perform(json(post("/portfolio/product-configs/" + ref + "/reject"), "admin",
                        "{\"reason\":\"Formula changed\"}"))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("select status from prod_release_revision where config_ref = ? order by id"
                + " limit 1", String.class, ref)).isEqualTo("INVALIDATED");
        mockMvc.perform(post("/portfolio/product-configs/" + ref + "/submit").with(signedIn("configurator", "password")))
                .andExpect(status().isOk());
        mockMvc.perform(json(post("/portfolio/product-configs/" + ref + "/approve"), "admin", "{\"note\":\"Again\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/portfolio/product-configs/" + ref + "/signoff-status").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.revisionStatus").value("OPEN"))
                .andExpect(jsonPath("$.outstanding").value(Matchers.contains("FINANCE", "LEGAL", "COMMERCIAL")));
        assertThat(jdbc.queryForObject("select count(*) from prod_release_revision where config_ref = ?",
                Integer.class, ref)).isEqualTo(2);
        assertThat(jdbc.queryForObject("select count(*) from audit_evidence where entity_ref = ? and action ="
                + " 'Release sign-offs invalidated'", Integer.class, ref)).isEqualTo(1);
    }

    @Test
    void aRejectedSignOffNeedsAReasonAndBlocksActivation() throws Exception {
        String ref = approved("Rejected Life", "SG-04");
        mockMvc.perform(json(post("/portfolio/product-configs/" + ref + "/signoffs"), "legal.signoff",
                        "{\"function\":\"LEGAL\",\"decision\":\"REJECTED\"}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(json(post("/portfolio/product-configs/" + ref + "/signoffs"), "legal.signoff",
                        "{\"function\":\"LEGAL\",\"decision\":\"REJECTED\",\"note\":\"Wording lacks the cooling-off clause\"}"))
                .andExpect(status().isOk());
        signOff(ref, "finance.signoff", "FINANCE").andExpect(status().isOk());
        signOff(ref, "commercial.signoff", "COMMERCIAL").andExpect(status().isOk());
        mockMvc.perform(post("/portfolio/product-configs/" + ref + "/activate").with(signedIn("admin", "password")))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("Legal rejected")));
        mockMvc.perform(get("/portfolio/product-configs/" + ref + "/signoff-status").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.complete").value(false))
                .andExpect(jsonPath("$.blockers[*].code").value(Matchers.hasItem("REJECTED")));
    }

    @Test
    void theSignOffRequirementChangesOnlyWithASecondPersonsApproval() throws Exception {
        String product = "Policy Life";
        String proposal = "{\"scopeType\":\"PRODUCT\",\"scopeValue\":\"" + product + "\",\"functions\":[\"FINANCE\"],"
                + "\"reason\":\"Low-risk funeral top-up: finance only\"}";
        // Only the policy permission proposes; nobody approves their own proposal, the administrator included.
        mockMvc.perform(json(post("/portfolio/signoff-policies"), "compliance", proposal))
                .andExpect(status().isForbidden());
        mockMvc.perform(json(post("/portfolio/signoff-policies"), "admin",
                        "{\"scopeType\":\"PRODUCT\",\"scopeValue\":\"" + product + "\",\"functions\":[],\"reason\":\"x\"}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(json(post("/portfolio/signoff-policies"), "admin",
                        "{\"scopeType\":\"PRODUCT\",\"scopeValue\":\"" + product + "\",\"functions\":[\"ACTUARY\"],"
                                + "\"reason\":\"x\"}"))
                .andExpect(status().isBadRequest());
        String created = mockMvc.perform(json(post("/portfolio/signoff-policies"), "admin", proposal))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andReturn().getResponse().getContentAsString();
        long id = ((Number) JsonPath.read(created, "$.id")).longValue();
        mockMvc.perform(json(post("/portfolio/signoff-policies"), "admin", proposal))
                .andExpect(status().isConflict());
        // Pending: a release of the product still needs all three.
        String ref = approvedAs(product, "SG-05");
        mockMvc.perform(get("/portfolio/product-configs/" + ref + "/signoff-status").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.outstanding.length()").value(3));

        mockMvc.perform(json(post("/portfolio/signoff-policies/" + id + "/decision"), "admin", "{\"approve\":true}"))
                .andExpect(status().isForbidden());
        grant("admin", "APPROVE_SIGNOFF_POLICY");
        mockMvc.perform(json(post("/portfolio/signoff-policies/" + id + "/decision"), "admin", "{\"approve\":true}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("You proposed")));
        mockMvc.perform(json(post("/portfolio/signoff-policies/" + id + "/decision"), "compliance",
                        "{\"approve\":true,\"note\":\"Agreed for the top-up product\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.decidedBy").value("compliance"));
        mockMvc.perform(json(post("/portfolio/signoff-policies/" + id + "/decision"), "compliance", "{\"approve\":true}"))
                .andExpect(status().isConflict());

        // A loosened policy does not reach a revision approved under the stricter one ...
        mockMvc.perform(get("/portfolio/product-configs/" + ref + "/signoff-status").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.outstanding.length()").value(3));
        // ... but the next approval needs only Finance, still from someone who neither made nor approved it.
        mockMvc.perform(json(post("/portfolio/product-configs/" + ref + "/reject"), "admin", "{\"reason\":\"Re-run\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/portfolio/product-configs/" + ref + "/submit").with(signedIn("configurator", "password")))
                .andExpect(status().isOk());
        mockMvc.perform(json(post("/portfolio/product-configs/" + ref + "/approve"), "admin", "{}"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/portfolio/product-configs/" + ref + "/signoff-status").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.policy.scopeType").value("PRODUCT"))
                .andExpect(jsonPath("$.outstanding").value(Matchers.contains("FINANCE")));
        signOff(ref, "legal.signoff", "LEGAL")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("not required")));
        signOff(ref, "finance.signoff", "FINANCE").andExpect(status().isOk());
        mockMvc.perform(post("/portfolio/product-configs/" + ref + "/activate").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("Active"));

        mockMvc.perform(get("/portfolio/signoff-policies").with(signedIn("compliance", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.scopeType == 'DEFAULT')].functions[*]")
                        .value(Matchers.contains("FINANCE", "LEGAL", "COMMERCIAL")));
        assertThat(jdbc.queryForObject("select count(*) from audit_evidence where entity_type = 'SignOffPolicy'",
                Integer.class)).isEqualTo(2);
    }

    @Test
    void theScheduledPromotionJobDoesNotReleaseWithoutVerifiedSignOffs() throws Exception {
        String ref = approved("Scheduled Life", "SG-06");
        // A row forced to Scheduled behind the release workflow's back (no verified revision).
        jdbc.update("update ins_product_config set status = 'Scheduled', effective_on = ? where record_ref = ?",
                LocalDate.now().minusDays(1).toString(), ref);
        release.promoteDue();
        assertThat(jdbc.queryForObject("select status from ins_product_config where record_ref = ?", String.class, ref))
                .isEqualTo("Scheduled");
        assertThat(jdbc.queryForObject("select count(*) from audit_evidence where entity_ref = ? and action ="
                + " 'Scheduled release held'", Integer.class, ref)).isEqualTo(1);
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────────

    /** A configuration made by configurator, with an actuary-approved golden case, approved by admin. */
    private String approved(String name, String code) throws Exception {
        return approvedAs(name, code);
    }

    private String approvedAs(String name, String code) throws Exception {
        String created = mockMvc.perform(json(post("/portfolio/product-configs"), "configurator",
                        body(name, code, RULES, 300, "Draft")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String ref = JsonPath.read(created, "$.id");
        mockMvc.perform(post("/portfolio/product-configs/" + ref + "/submit").with(signedIn("configurator", "password")))
                .andExpect(status().isOk());
        LocalDate dob = LocalDate.now().minusYears(30);
        String golden = mockMvc.perform(json(post("/portfolio/product-configs/" + ref + "/golden-cases"), "configurator",
                        "{\"label\":\"Born " + dob + "\",\"dateOfBirth\":\"" + dob + "\",\"expectedPremium\":\"300.00\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        long id = ((Number) JsonPath.read(golden, "$.id")).longValue();
        mockMvc.perform(post("/portfolio/product-configs/" + ref + "/golden-cases/" + id + "/approve")
                        .with(signedIn("actuary", "password")))
                .andExpect(status().isOk());
        mockMvc.perform(json(post("/portfolio/product-configs/" + ref + "/approve"), "admin", "{\"note\":\"Checked\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("Approved"));
        return ref;
    }

    private org.springframework.test.web.servlet.ResultActions signOff(String ref, String user, String function)
            throws Exception {
        return mockMvc.perform(json(post("/portfolio/product-configs/" + ref + "/signoffs"), user,
                "{\"function\":\"" + function + "\",\"note\":\"Reviewed\"}"));
    }

    /** Gives a login extra codes through a test-only role (as an administrator could in Access admin). */
    private void grant(String username, String... codes) {
        String role = "Test sign-off grant " + username;
        jdbc.update("INSERT INTO app_role (name, description, disabled) SELECT ?, 'Test-only role.', FALSE "
                + "WHERE NOT EXISTS (SELECT 1 FROM app_role WHERE name = ?)", role, role);
        for (String code : codes) {
            jdbc.update("INSERT INTO app_role_permission (role_id, permission_id) SELECT r.id, p.id FROM app_role r "
                    + "JOIN app_permission p ON p.code = ? WHERE r.name = ? AND NOT EXISTS (SELECT 1 FROM "
                    + "app_role_permission x WHERE x.role_id = r.id AND x.permission_id = p.id)", code, role);
        }
        jdbc.update("INSERT INTO app_user_role (user_id, role_id) SELECT u.id, r.id FROM app_user u JOIN app_role r "
                + "ON r.name = ? WHERE u.username = ? AND NOT EXISTS (SELECT 1 FROM app_user_role x WHERE "
                + "x.user_id = u.id AND x.role_id = r.id)", role, username);
    }

    private static String body(String name, String code, String rules, int premium, String status) {
        return "{\"name\":\"" + name + "\",\"code\":\"" + code + "\",\"status\":\"" + status + "\",\"premium\":" + premium
                + ",\"cover\":500000,\"minAge\":18,\"maxAge\":65,\"waiting\":3,\"grace\":30,\"benefits\":[\"Death benefit\"],"
                + "\"channels\":[\"Customer portal\"],\"rules\":" + rules + "}";
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String user, String body) {
        return request.with(signedIn(user, "password")).contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
