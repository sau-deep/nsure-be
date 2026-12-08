package com.nsure.security;

import static org.assertj.core.api.Assertions.assertThat;
import static com.nsure.testsupport.SignIn.signedIn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** The API access matrix in ApiAccessRules, exercised through the real security filter chain. */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:nsure-api-access;DB_CLOSE_DELAY=-1")
@AutoConfigureMockMvc
class ApiAccessIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper json;

    @Test
    void superAdminRoleAloneOpensEveryApi() throws Exception {
        // Only the "Super Admin" role. It opens these through its explicit grants, not by its name (NS-SH11-002).
        String username = createUser("superadmin" + suffix(), roleId("Super Admin"));
        for (String path : new String[] {
                "/portfolio/claims", "/portfolio/customers", "/portfolio/policies", "/portfolio/applications",
                "/portfolio/product-configs", "/admin/rate-tables", "/admin/controls", "/audits",
                "/users", "/roles", "/permissions", "/admin/emergency-access"}) {
            send(username, get(path), 200);
        }
    }

    @Test
    void thereIsOneTopRoleAndItHoldsEveryPermission() throws Exception {
        JsonNode roles = json.readTree(mockMvc.perform(get("/roles").with(signedIn("admin", "password")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        JsonNode permissions = json.readTree(mockMvc.perform(get("/permissions").with(signedIn("admin", "password")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        JsonNode superAdmin = null;
        for (JsonNode role : roles) {
            assertThat(role.get("name").asText()).isNotEqualToIgnoringCase("Super user");
            if ("Super Admin".equals(role.get("name").asText())) {
                superAdmin = role;
            }
        }
        assertThat(superAdmin).isNotNull();
        // Every code as an explicit grant except the break-glass ones, which no role holds (spec 12 C-9, C-10) and come
        // only through time-limited emergency access, and reviewing that access, which stays with Compliance
        // (Nsure Life NS-SH11-003), and the segregated function codes (NS-03: release sign-offs and approving a
        // sign-off requirement change belong to their own roles). There is no wildcard code.
        assertThat(superAdmin.get("permissions").size())
                .isEqualTo(permissions.size() - com.nsure.security.domain.PermissionCatalog.BREAK_GLASS.size() - 1
                        - com.nsure.security.domain.PermissionCatalog.SEGREGATED.size());
        assertThat(superAdmin.get("permissions").toString()).doesNotContain("REVIEW_EMERGENCY_ACCESS", "ALL_FUNCTIONS");
        assertThat(superAdmin.get("permissions").toString())
                .doesNotContain("SIGN_OFF_FINANCE", "SIGN_OFF_LEGAL", "SIGN_OFF_COMMERCIAL", "APPROVE_SIGNOFF_POLICY");
        assertThat(superAdmin.get("permissions").toString()).doesNotContain("OVERRIDE_CLAIM_FOUR_EYES");
    }

    @Test
    void onlyTheRolesInTheNsureSpecAreShipped() throws Exception {
        JsonNode roles = json.readTree(mockMvc.perform(get("/roles").with(signedIn("admin", "password")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        java.util.List<String> names = new java.util.ArrayList<>();
        roles.forEach(role -> names.add(role.get("name").asText()));
        assertThat(names).doesNotContain("Group Administrator", "Finance Controller", "Distribution Administrator",
                "Reinsurance Officer", "Service Agent", "Operations Manager");
        assertThat(names).contains("Super Admin", "Policyholder / End User", "Product Configurator", "Actuary",
                "Onboarding Specialist", "Claims Assessor", "Customer Support Representative",
                "Compliance & Auditor");
    }

    @Test
    void customerSupportServicesPoliciesButCannotDecideClaims() throws Exception {
        send("support", get("/portfolio/customers"), 200);
        send("support", get("/portfolio/policies"), 200);
        send("support", get("/portfolio/receipts"), 200);
        send("support", get("/portfolio/claims"), 200);
        send("support", get("/service/cases"), 200);
        send("support", get("/communications/messages"), 200);
        send("support", post("/portfolio/claims/CLM-1/assess").content("{}"), 403);
        send("support", post("/portfolio/claims/CLM-1/approve").content("{}"), 403);
        send("support", post("/portfolio/customers/CUS-1/kyc").content("{}"), 403);
        send("support", post("/communications/templates/1/approve").content("{}"), 403);
        send("support", get("/audits"), 403);
        send("support", get("/finance/periods"), 403);
        send("support", get("/roles"), 403);
    }

    @Test
    void complianceReadsEverythingItAuditsAndWritesNothingButTheGlExport() throws Exception {
        send("compliance", get("/portfolio/customers"), 200);
        send("compliance", get("/portfolio/policies"), 200);
        send("compliance", get("/portfolio/claims"), 200);
        send("compliance", get("/audits"), 200);
        send("compliance", get("/admin/rate-tables"), 200);
        send("compliance", get("/admin/controls"), 200);
        send("compliance", get("/reports/management"), 200);
        send("compliance", get("/finance/periods"), 200);
        send("compliance", post("/portfolio/policies").content("{}"), 403);
        send("compliance", post("/portfolio/claims").content("{}"), 403);
        send("compliance", post("/portfolio/claims/CLM-1/approve").content("{}"), 403);
        send("compliance", put("/admin/rate-tables/1/grid").content("{}"), 403);
        send("compliance", post("/finance/periods/2026-01/close").content("{}"), 403);
        send("compliance", get("/users"), 403);
    }

    @Test
    void claimsAssessorReachesClaimsButNotAdministration() throws Exception {
        send("assessor", get("/portfolio/claims"), 200);
        send("assessor", get("/portfolio/policies"), 200);
        // Spec 04 §4: Claims Assessor holds no customer.read; a claim carries the customer it needs (A-17).
        send("assessor", get("/portfolio/customers"), 403);
        send("assessor", get("/admin/controls"), 200);
        send("assessor", get("/admin/rate-tables"), 403);
        send("assessor", get("/portfolio/product-configs"), 403);
        send("assessor", get("/audits"), 403);
        send("assessor", get("/users"), 403);
        send("assessor", get("/roles"), 403);
    }

    @Test
    void onboardingSpecialistReachesCustomersOnly() throws Exception {
        send("onboarding", get("/portfolio/customers"), 200);
        send("onboarding", get("/portfolio/claims"), 403);
        send("onboarding", get("/portfolio/policies"), 403);
        send("onboarding", post("/portfolio/policies").content("{}"), 403);
        send("onboarding", post("/portfolio/claims/CLM-1/approve").content("{}"), 403);
        send("onboarding", get("/admin/rate-tables"), 403);
    }

    @Test
    void customerReachesThePortalOnly() throws Exception {
        send("customer", get("/me"), 200);
        send("customer", get("/portfolio/shop"), 200);
        send("customer", get("/portfolio/claims"), 403);
        send("customer", get("/portfolio/products"), 403);
    }

    @Test
    void anyRoleGrantedAPermissionGetsItsEndpoints() throws Exception {
        long roleId = send("admin", post("/roles").content(roleBody("Claims Viewer " + suffix())), 201)
                .get("resourceId").asLong();
        String username = createUser("viewer" + suffix(), roleId);
        send(username, get("/portfolio/claims"), 403);

        JsonNode pending = send("admin", put("/roles/" + roleId + "/permissions")
                .content("{\"permissions\":{\"READ_CLAIM\":true}}"), 202);
        // A second administrator approves the grant (no self-approval, NS-UX-004).
        send("secadmin", post("/audits/" + pending.get("commandId").asLong() + "/approve"), 200);
        send(username, get("/portfolio/claims"), 200);
        send(username, get("/portfolio/history/claim/CLM-1"), 200);
        send(username, get("/portfolio/policies"), 403);
        send(username, post("/portfolio/claims/CLM-1/assess").content("{}"), 403);
    }

    @Test
    void anEndpointWithNoRuleIsDenied() throws Exception {
        send("admin", get("/no-such-endpoint"), 403);
        mockMvc.perform(get("/no-such-endpoint")).andExpect(status().isUnauthorized());
    }

    private String createUser(String username, long roleId) throws Exception {
        ObjectNode body = json.createObjectNode();
        body.put("username", username);
        body.put("password", "password");
        body.put("enabled", true);
        body.putArray("roleIds").add(roleId);
        // A user given access waits for a second administrator (D-03).
        JsonNode pending = send("admin", post("/users").content(body.toString()), 202);
        send("secadmin", post("/audits/" + pending.get("commandId").asLong() + "/approve"), 200);
        return username;
    }

    private long roleId(String name) throws Exception {
        for (JsonNode role : send("admin", get("/roles"), 200)) {
            if (name.equals(role.get("name").asText())) {
                return role.get("id").asLong();
            }
        }
        throw new AssertionError("Missing role " + name);
    }

    private String roleBody(String name) {
        ObjectNode body = json.createObjectNode();
        body.put("name", name);
        body.put("description", "Created by the API access test");
        return body.toString();
    }

    private JsonNode send(String username, MockHttpServletRequestBuilder request, int expectedStatus) throws Exception {
        MvcResult result = mockMvc.perform(request
                        .with(signedIn(username, "password"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().is(expectedStatus))
                .andReturn();
        String body = result.getResponse().getContentAsString();
        return body == null || body.isBlank() ? json.createObjectNode() : json.readTree(body);
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
