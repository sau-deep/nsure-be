package com.nsure.group;

import static com.nsure.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import com.nsure.integration.OutboxDispatcher;
import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Controls &amp; extensions findings of 4–5 Dec 2026: a rehabilitation requirement can be added and its "holds approval"
 * flag is what was sent; a scheme invoice's member cessions add up to the scheme-level cession; the exit export does
 * not carry the secret box's data key or its encrypted secrets.
 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:nsure-controls-fixes;DB_CLOSE_DELAY=-1")
@AutoConfigureMockMvc
class ControlsExtensionsFixesApiTest {

    private static final String HEADER = SchemeLifecycleApiTest.HEADER;

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper mapper;
    @Autowired
    private OutboxDispatcher dispatcher;

    @Test
    void aRehabilitationRequirementIsAddedAsSentAndOnlyABlockingOneHoldsApproval() throws Exception {
        String scheme = scheme("Rehab");
        ok(post("/group/schemes/" + scheme + "/categories"), category("STAFF", "100000"));
        ok(put("/group-life/schemes/" + scheme + "/benefits"),
                "{\"benefitType\":\"INCOME_PROTECTION\",\"basis\":\"MONTHLY_INCOME_PERCENT\",\"multiple\":75,\"waitingMonths\":3}");
        commit(upload(scheme, "RH-1", "R1,Rea,Hab,1985-01-01,STAFF,,JOIN,2026-01-01"));
        String claim = JsonPath.read(mockMvc.perform(json(post("/group/schemes/" + scheme + "/claims"), "admin",
                        body(Map.of("memberKey", "R1", "benefitType", "INCOME_PROTECTION", "eventDate", "2026-02-01",
                                "amount", "4000"))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.ref");
        String due = LocalDate.now().plusDays(30).toString();
        String rehab = "/group/claims/" + claim + "/rehabilitation";

        mockMvc.perform(json(post(rehab), "admin", "{\"requirement\":\"Review the GP report\",\"dueDate\":\"" + due
                        + "\",\"blocking\":false}"))
                .andExpect(status().isOk());
        mockMvc.perform(json(post("/group/claims/" + claim + "/decision"), "secadmin",
                        "{\"action\":\"APPROVE\",\"note\":\"Unable to work\"}"))
                .andExpect(status().isOk());

        // A requirement on a claim that is not disability or income protection is refused in words, not a 500.
        ok(put("/group-life/schemes/" + scheme + "/benefits"), "{\"benefitType\":\"GLA\",\"basis\":\"FIXED\",\"fixedAmount\":100000}");
        commit(upload(scheme, "RH-2", "R2,Rob,Gla,1985-01-01,STAFF,,JOIN,2026-01-01"));
        String gla = JsonPath.read(mockMvc.perform(json(post("/group/schemes/" + scheme + "/claims"), "admin",
                        body(Map.of("memberKey", "R2", "benefitType", "GLA", "eventDate", "2026-03-01", "amount", "100000"))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.ref");
        mockMvc.perform(json(post("/group/claims/" + gla + "/rehabilitation"), "admin",
                        "{\"requirement\":\"Death certificate\",\"dueDate\":\"" + due + "\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("disability and income-protection")));

        commit(upload(scheme, "RH-3", "R3,Ria,Held,1985-01-01,STAFF,,JOIN,2026-01-01"));
        String held = JsonPath.read(mockMvc.perform(json(post("/group/schemes/" + scheme + "/claims"), "admin",
                        body(Map.of("memberKey", "R3", "benefitType", "INCOME_PROTECTION", "eventDate", "2026-02-01",
                                "amount", "4000"))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.ref");
        String added = mockMvc.perform(json(post("/group/claims/" + held + "/rehabilitation"), "admin",
                        "{\"requirement\":\"Occupational therapist assessment\",\"dueDate\":\"" + due + "\",\"blocking\":true}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        mockMvc.perform(json(post("/group/claims/" + held + "/decision"), "secadmin",
                        "{\"action\":\"APPROVE\",\"note\":\"Unable to work\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("open rehabilitation requirement")));
        List<Integer> ids = JsonPath.read(mockMvc.perform(get("/group/claims/" + held + "/rehabilitation")
                        .with(signedIn("admin", "password"))).andReturn().getResponse().getContentAsString(), "$[*].id");
        mockMvc.perform(json(post("/group/claims/" + held + "/rehabilitation/" + ids.get(0) + "/close"), "admin",
                        "{\"status\":\"COMPLETED\",\"note\":\"Assessment received\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(json(post("/group/claims/" + held + "/decision"), "secadmin",
                        "{\"action\":\"APPROVE\",\"note\":\"Unable to work\"}"))
                .andExpect(status().isOk());
        assertThat(added).isNotBlank();
    }

    @Test
    void aSchemeInvoicesMemberCessionsAddUpToTheSchemeLevelCession() throws Exception {
        String treaty = JsonPath.read(mockMvc.perform(json(post("/reinsurance/treaties"), "admin",
                        "{\"name\":\"Group Life QS 25 fixes\",\"reinsurer\":\"Test Re\",\"treatyType\":\"QUOTA_SHARE\","
                                + "\"products\":\"Group Life\",\"cededPercent\":25,\"effectiveFrom\":\"2020-01-01\","
                                + "\"effectiveTo\":\"2035-12-31\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.ref");
        mockMvc.perform(post("/reinsurance/treaties/" + treaty + "/approve").with(signedIn("secadmin", "password")))
                .andExpect(status().isOk());
        String scheme = scheme("Cession");
        ok(post("/group/schemes/" + scheme + "/categories"), category("STAFF", "97300"));
        commit(upload(scheme, "CS-1", "C1,Cee,One,1985-01-01,STAFF,,JOIN,2026-01-01\n"
                + "C2,Cee,Two,1980-01-01,STAFF,,JOIN,2026-01-01\nC3,Cee,Three,1975-01-01,STAFF,,JOIN,2026-01-01"));
        String invoice = mockMvc.perform(json(post("/group/schemes/" + scheme + "/invoices"), "admin",
                        "{\"period\":\"2026-02\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String invoiceRef = JsonPath.read(invoice, "$.ref");
        dispatcher.dispatch();
        dispatcher.dispatch();

        String rows = mockMvc.perform(get("/reinsurance/member-cessions?schemeRef=" + scheme)
                        .with(signedIn("admin", "password")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        List<Object> gross = JsonPath.read(rows, "$[?(@.sourceRef == '" + invoiceRef + "')].grossAmount");
        List<Object> ceded = JsonPath.read(rows, "$[?(@.sourceRef == '" + invoiceRef + "')].cededAmount");
        assertThat(ceded).hasSize(3);
        BigDecimal premium = sum(gross);
        BigDecimal expected = premium.multiply(new BigDecimal("0.25")).setScale(2, RoundingMode.HALF_UP);
        assertThat(sum(ceded)).isEqualByComparingTo(expected);
    }

    @Test
    void theExitExportLeavesOutTheSecretBoxKeyAndItsSecrets() throws Exception {
        mockMvc.perform(json(post("/platform/secrets"), "admin",
                        "{\"name\":\"TEST_PROVIDER_API_KEY\",\"value\":\"not-a-real-key-1234\"}"))
                .andExpect(status().isOk());
        byte[] zip = mockMvc.perform(get("/ops/exit-export").with(signedIn("admin", "password")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        List<String> names = new ArrayList<>();
        StringBuilder manifest = new StringBuilder();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (ZipEntry e; (e = in.getNextEntry()) != null; ) {
                names.add(e.getName());
                if (e.getName().equals("manifest.json")) {
                    manifest.append(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
                }
            }
        }
        assertThat(names).contains("manifest.json", "tables/app_user.csv")
                .doesNotContain("tables/ops_data_key.csv", "tables/ops_secret.csv");
        assertThat(manifest.toString()).doesNotContain("ops_data_key").doesNotContain("ops_secret");
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────────

    private static BigDecimal sum(List<Object> values) {
        return values.stream().map(v -> new BigDecimal(String.valueOf(v))).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private String scheme(String name) throws Exception {
        return JsonPath.read(mockMvc.perform(json(post("/group/schemes"), "admin", body(Map.of("name",
                        name + " fixes scheme " + System.nanoTime(), "sector", "Retail", "inceptionDate", "2026-01-01",
                        "renewalDate", "2027-01-01"))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.scheme.ref");
    }

    private String category(String code, String fixedCover) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("name", code + " category");
        body.put("benefitBasis", "FIXED");
        body.put("fixedCover", fixedCover);
        body.put("freeCoverLimit", "500000");
        body.put("ratePerMille", "1.37");
        body.put("minEntryAge", "18");
        body.put("maxEntryAge", 64);
        return body(body);
    }

    private String upload(String scheme, String externalId, String rows) throws Exception {
        com.nsure.testsupport.GroupSchemeSetup.activate(mockMvc, scheme);
        return JsonPath.read(mockMvc.perform(json(post("/group/schemes/" + scheme + "/census-batches"), "admin",
                        body(Map.of("externalBatchId", externalId, "mode", "PARTIAL", "csv", HEADER + "\n" + rows))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.ref");
    }

    private void commit(String batch) throws Exception {
        mockMvc.perform(post("/group/census-batches/" + batch + "/commit").with(signedIn("admin", "password")))
                .andExpect(status().isOk());
    }

    private void ok(MockHttpServletRequestBuilder request, String body) throws Exception {
        mockMvc.perform(json(request, "admin", body)).andExpect(status().isOk());
    }

    private String body(Map<String, ?> value) throws Exception {
        return mapper.writeValueAsString(value);
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String user, String body) {
        return request.with(signedIn(user, "password")).contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
