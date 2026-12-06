package com.nsure.migration;

import static com.nsure.testsupport.SignIn.signedIn;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * NS-MIG-001 / NS-DAT-001: a staged legacy load validates rows, rehearses what would load, is committed by a second
 * person, records the legacy cross-reference, reconciles, and a re-run loads nothing twice.
 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:nsure-migration;DB_CLOSE_DELAY=-1")
@AutoConfigureMockMvc
class MigrationApiTest {

    @Autowired
    MockMvc mockMvc;

    private static final String ROWS = "\"rows\":["
            + "{\"legacyId\":\"L-1001\",\"name\":\"Legacy One\",\"dateOfBirth\":\"1980-02-01\",\"email\":\"one@example.com\",\"phone\":\"+267 71 100 001\"},"
            + "{\"legacyId\":\"L-1002\",\"name\":\"Legacy Two\",\"dateOfBirth\":\"1985-07-15\",\"email\":\"two@example.com\",\"phone\":\"+267 71 100 002\"},"
            + "{\"legacyId\":\"L-1002\",\"name\":\"Duplicate Line\"},"
            + "{\"legacyId\":\"L-1003\",\"name\":\"\"},"
            + "{\"legacyId\":\"L-1004\",\"name\":\"Bad Date\",\"dateOfBirth\":\"15/07/1985\"}]";

    @Test
    void aLegacyLoadIsRehearsedCommittedBySomeoneElseReconciledAndNeverLoadedTwice() throws Exception {
        String ref = JsonPath.read(mockMvc.perform(json(post("/migration/batches"), "admin",
                        "{\"entityType\":\"CUSTOMER\",\"sourceSystem\":\"legacy-pas\",\"externalBatchId\":\"CUST-2026-01\"," + ROWS + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("STAGED"))
                .andExpect(jsonPath("$.reconciliation.sourceRows").value(5))
                .andExpect(jsonPath("$.reconciliation.wouldLoad").value(2))
                .andExpect(jsonPath("$.reconciliation.rejected").value(3))
                .andExpect(jsonPath("$.rows[2].error").value(containsString("more than once")))
                .andReturn().getResponse().getContentAsString(), "$.ref");
        // Nothing is live before the commit.
        mockMvc.perform(get("/migration/external-ids").param("system", "LEGACY-PAS").param("externalId", "L-1001")
                        .with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.length()").value(0));
        mockMvc.perform(post("/migration/batches/" + ref + "/commit").with(signedIn("admin", "password")))
                .andExpect(status().isForbidden());
        String committed = mockMvc.perform(post("/migration/batches/" + ref + "/commit").with(signedIn("secadmin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMMITTED"))
                .andExpect(jsonPath("$.reconciliation.loaded").value(2))
                .andExpect(jsonPath("$.reconciliation.balanced").value(true))
                .andReturn().getResponse().getContentAsString();
        String customer = JsonPath.read(committed, "$.rows[0].targetRef");
        mockMvc.perform(get("/migration/external-ids").param("system", "LEGACY-PAS").param("externalId", "L-1001")
                        .with(signedIn("admin", "password")))
                .andExpect(jsonPath("$[0].entityRef").value(customer))
                .andExpect(jsonPath("$[0].origin").value(ref));
        mockMvc.perform(post("/migration/batches/" + ref + "/commit").with(signedIn("secadmin", "password")))
                .andExpect(status().isConflict());

        // The same file under a new batch id: both rows are already mapped, so nothing loads twice.
        String rerun = JsonPath.read(mockMvc.perform(json(post("/migration/batches"), "admin",
                        "{\"entityType\":\"CUSTOMER\",\"sourceSystem\":\"LEGACY-PAS\",\"externalBatchId\":\"CUST-2026-01-R\"," + ROWS + "}"))
                .andExpect(jsonPath("$.reconciliation.wouldLoad").value(0))
                .andExpect(jsonPath("$.reconciliation.alreadyMapped").value(2))
                .andReturn().getResponse().getContentAsString(), "$.ref");
        mockMvc.perform(post("/migration/batches/" + rerun + "/commit").with(signedIn("secadmin", "password")))
                .andExpect(jsonPath("$.reconciliation.loaded").value(0))
                .andExpect(jsonPath("$.reconciliation.skipped").value(2))
                .andExpect(jsonPath("$.reconciliation.balanced").value(true));
        // A mapped legacy id cannot be mapped to a second record.
        mockMvc.perform(json(post("/migration/external-ids"), "admin", "{\"system\":\"LEGACY-PAS\",\"entityType\":\"CUSTOMER\","
                        + "\"externalId\":\"L-1001\",\"entityRef\":\"" + customer + "\"}"))
                .andExpect(status().isConflict());
        mockMvc.perform(json(post("/migration/batches"), "admin",
                        "{\"entityType\":\"POLICY\",\"sourceSystem\":\"LEGACY-PAS\",\"externalBatchId\":\"POL-1\",\"rows\":[{}]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reconciliation.rejected").value(1))
                .andExpect(jsonPath("$.rows[0].error").value(containsString("legacyId")));
    }

    @Test
    void aPolicyRowNeedsACatalogueProductAndSaysWhichReferenceIsNotLoaded() throws Exception {
        mockMvc.perform(json(post("/migration/batches"), "admin", "{\"entityType\":\"POLICY\",\"sourceSystem\":\"LEGACY-X\","
                        + "\"externalBatchId\":\"POL-CHECKS\",\"rows\":["
                        + "{\"legacyId\":\"PX-1\",\"customerRef\":\"CUS-1001\",\"product\":\"No Such Product\","
                        + "\"sumAssured\":\"1000\",\"premium\":\"10\",\"inceptionDate\":\"2024-01-01\"},"
                        + "{\"legacyId\":\"PX-2\",\"customerLegacyId\":\"CX-404\",\"product\":\"Term Life\","
                        + "\"sumAssured\":\"1000\",\"premium\":\"10\",\"inceptionDate\":\"2024-01-01\"},"
                        + "{\"legacyId\":\"PX-3\",\"customerRef\":\"CUS-NOPE\",\"product\":\"Term Life\","
                        + "\"sumAssured\":\"1000\",\"premium\":\"10\",\"inceptionDate\":\"2024-01-01\"},"
                        + "{\"legacyId\":\"PX-4\",\"product\":\"Term Life\",\"sumAssured\":\"1000\",\"premium\":\"10\"}]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reconciliation.rejected").value(4))
                .andExpect(jsonPath("$.rows[0].error").value("No Such Product is not a product. Use the product's name,"
                        + " e.g. Term Life"))
                .andExpect(jsonPath("$.rows[1].error").value("Customer CX-404 from LEGACY-X is not loaded yet; load and"
                        + " commit the customers first"))
                .andExpect(jsonPath("$.rows[2].error").value("Customer CUS-NOPE is not in Nsure"))
                .andExpect(jsonPath("$.rows[3].error").value("customerRef or customerLegacyId is required"));
        mockMvc.perform(json(post("/migration/batches"), "admin", "{\"entityType\":\"CLAIM\",\"sourceSystem\":\"LEGACY-X\","
                        + "\"externalBatchId\":\"CLM-CHECKS\",\"rows\":[{\"legacyId\":\"CX-C1\",\"policyLegacyId\":\"PX-404\","
                        + "\"claimType\":\"Death\",\"amount\":\"100\"}]}"))
                .andExpect(jsonPath("$.rows[0].error").value("Policy PX-404 from LEGACY-X is not loaded yet; load and"
                        + " commit the policies first"));
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String user, String body) {
        return request.with(signedIn(user, "password")).contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
