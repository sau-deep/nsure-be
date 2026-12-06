package com.nsure.portfolio;

import static com.nsure.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * The gaps closed after the 28 Nov 2026 audit: golden vectors (NS-SH03-006), the mock malware engine (NS-SH09A-004),
 * OCR extraction with verification (FR-157), federated sign-in via the mock IdP (NS-SH11-001), product controls
 * (NS-SH02-002, NS-SH03-002, NS-SH05-005), mapping versions (NS-SH12-006), batch file encryption (NS-SH12-002), the
 * governed chatbot and copilot (section 15, NS-AIG-004..006), and investment prices (FR-226..235).
 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:nsure-gaps;DB_CLOSE_DELAY=-1")
@AutoConfigureMockMvc
class GapClosureApiTest {

    @Autowired
    MockMvc mockMvc;

    @Autowired
    com.nsure.integration.IntegrationExtras integration;

    @Test
    void everyGoldenVectorPasses() throws Exception {
        assertThat(ProductControls.goldenVectors()).allMatch(ProductControls.Vector::passed);
        mockMvc.perform(get("/portfolio/golden-vectors").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].passed").value(true));
    }

    @Test
    void theMockScannerPassesCleanFilesAndCatchesThreats() {
        MockMalwareScanner scanner = new MockMalwareScanner();
        assertThat(scanner.scan("letter.pdf", "%PDF-1.4 plain".getBytes()).result()).isEqualTo(UploadScanner.CLEAN);
        assertThat(scanner.scan("x.txt", "X5O EICAR-STANDARD-ANTIVIRUS-TEST-FILE".getBytes()).result())
                .isEqualTo(UploadScanner.INFECTED);
        assertThat(scanner.scan("a.pdf", "MZ....".getBytes()).result()).isEqualTo(UploadScanner.INFECTED);
        assertThat(scanner.scan("invoice.pdf.exe", "hello".getBytes()).result()).isEqualTo(UploadScanner.INFECTED);
        assertThat(scanner.scan("a.pdf", "%PDF-1.4 /JavaScript".getBytes()).result()).isEqualTo(UploadScanner.INFECTED);
    }

    @Test
    void anExtractionGivesFieldsWithSpansAndIsVerifiedByAPerson() throws Exception {
        String text = "NATIONAL IDENTITY CARD Name: Kago Mosweu Omang 456789123 Date of birth: 1990-02-14";
        String ref = JsonPath.read(mockMvc.perform(json(post("/documents/extractions"), "admin", "{\"documentType\":"
                        + "\"IDENTITY\",\"fileName\":\"id.txt\",\"contentType\":\"text/plain\",\"contentBase64\":\""
                        + Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8)) + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("EXTRACTED"))
                .andExpect(jsonPath("$.fields[?(@.name == 'omangNumber')].value", hasItem("456789123")))
                .andReturn().getResponse().getContentAsString(), "$.ref");
        mockMvc.perform(json(post("/documents/extractions/" + ref + "/verification"), "admin",
                        "{\"fields\":{\"fullName\":\"Kago Mosweu\"},\"note\":\"Checked\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("VERIFIED"))
                .andExpect(jsonPath("$.verifiedFields.omangNumber").value("456789123"));
        // An image is read by the mock OCR at low confidence and goes to a person.
        mockMvc.perform(json(post("/documents/extractions"), "admin", "{\"documentType\":\"IDENTITY\",\"fileName\":"
                        + "\"id.png\",\"contentBase64\":\"iVBORw0KGgo=\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("NEEDS_REVIEW"));
    }

    @Test
    void staffSignInThroughTheMockIdentityProvider() throws Exception {
        mockMvc.perform(post("/public/idp/mock/token").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"secondFactor\":\"000000\"}"))
                .andExpect(status().isUnauthorized());
        String token = JsonPath.read(mockMvc.perform(post("/public/idp/mock/token").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"secondFactor\":\"123456\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.idToken");
        mockMvc.perform(post("/auth/sso").contentType(MediaType.APPLICATION_JSON).content("{\"idToken\":\"" + token + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value("admin"))
                .andExpect(jsonPath("$.token").isNotEmpty());
        String tampered = token.substring(0, token.length() - 3) + "abc";
        mockMvc.perform(post("/auth/sso").contentType(MediaType.APPLICATION_JSON).content("{\"idToken\":\"" + tampered + "\"}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void productControlsKeepFormulasComponentsAndLimits() throws Exception {
        mockMvc.perform(get("/portfolio/formulas").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].formulaCode", hasItem("LOADING")));
        String body = mockMvc.perform(json(post("/portfolio/formulas"), "admin",
                        "{\"formulaCode\":\"LOADING\",\"expression\":\"base x (1 + loading/100)\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        int version = JsonPath.read(body, "$.versionNo");
        // The author cannot approve their own formula version.
        mockMvc.perform(post("/portfolio/formulas/LOADING/versions/" + version + "/approve")
                        .with(signedIn("admin", "password")))
                .andExpect(status().isForbidden());
        mockMvc.perform(json(put("/portfolio/price-components"), "admin", "{\"product\":\"Term Life\",\"componentType\":"
                        + "\"FEE\",\"name\":\"Policy fee\",\"basis\":\"FIXED\",\"value\":\"5\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.components[0].name").value("Policy fee"));
        // A component under a product code or a name that is not a product would never be applied by a quote.
        for (String product : new String[] {"No Such Product", "TL-ESS"}) {
            mockMvc.perform(json(put("/portfolio/price-components"), "admin", "{\"product\":\"" + product
                            + "\",\"componentType\":\"DISCOUNT\",\"name\":\"Online\",\"basis\":\"PERCENT\",\"value\":\"5\"}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.message").value(containsString(product + " is not a product")));
        }
        // The same for a claim limit, a commission band and a persistency rule.
        mockMvc.perform(json(put("/portfolio/claim-limits"), "admin", "{\"product\":\"No Such Product\",\"claimType\":"
                        + "\"Death benefit\",\"maxPerEvent\":1000,\"accidentMultiplier\":1,\"description\":\"x\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("No Such Product is not a product")));
        mockMvc.perform(json(post("/distribution/commission-bands"), "admin", "{\"product\":\"TL-ESS\","
                        + "\"intermediaryType\":\"BROKER\",\"intermediaryLevel\":\"GOLD\",\"premiumBasis\":\"MONTHLY\","
                        + "\"fromMonth\":1,\"toMonth\":12,\"agreementVersion\":1,\"ratePercent\":20}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("TL-ESS is not a product")));
        mockMvc.perform(json(put("/distribution/persistency-rules"), "admin", "{\"product\":\"No Such Product\","
                        + "\"intermediaryType\":\"AGENT\",\"monthsInForce\":12,\"minPersistencyPercent\":80,\"bonusPercent\":10}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("No Such Product is not a product")));
        mockMvc.perform(get("/portfolio/claim-limits?product=Family Funeral").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].claimType", hasItem("Funeral benefit")));
    }

    @Test
    void aBreakingMappingChangeNeedsANewMajorVersion() throws Exception {
        mockMvc.perform(json(post("/integration/mappings"), "admin",
                        "{\"interfaceCode\":\"CENSUS\",\"fields\":{\"memberKey\":\"string\"}}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(containsString("Breaking change")));
        mockMvc.perform(json(post("/integration/mappings"), "admin",
                        "{\"interfaceCode\":\"CENSUS\",\"fields\":{\"memberKey\":\"string\"},\"major\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value("2.0"));
    }

    @Test
    void anEncryptedBatchFileRoundTripsAndATamperedOneIsRefused() {
        String sealed = integration.encrypt("memberKey,fullName\nM1,Kago");
        assertThat(integration.decrypt(sealed)).isEqualTo("memberKey,fullName\nM1,Kago");
        String tampered = sealed.substring(0, sealed.length() - 4) + "AAAA";
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> integration.decrypt(tampered))
                .hasMessageContaining("integrity check");
    }

    @Test
    void theAssistantsAreValidatedFairAndFallBackWhenTheModelIsDown() throws Exception {
        mockMvc.perform(post("/platform/assistant/validation-run").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accuracyPercent").value(100))
                .andExpect(jsonPath("$.fairnessIssues").isEmpty());
        mockMvc.perform(json(post("/platform/assistant/copilot"), "admin", "{\"message\":\"List the phone numbers of"
                        + " customers\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.refused").value(true));
        mockMvc.perform(json(post("/platform/assistant/copilot"), "admin", "{\"message\":\"How many policies are in"
                        + " force?\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.intent").value("AGGREGATES"));
        mockMvc.perform(json(post("/platform/assistant/model-availability"), "admin", "{\"available\":false}"))
                .andExpect(status().isOk());
        mockMvc.perform(json(post("/platform/assistant/copilot"), "admin", "{\"message\":\"How many policies?\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fallback").value(true));
        mockMvc.perform(json(post("/platform/assistant/model-availability"), "admin", "{\"available\":true}"))
                .andExpect(status().isOk());
    }

    @Test
    void aUnitPriceIsApprovedBySomeoneElse() throws Exception {
        mockMvc.perform(get("/investments/funds").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].code", hasItem("BALANCED")));
        String body = mockMvc.perform(json(post("/investments/prices/mock-feed"), "admin",
                        "{\"fundCode\":\"BALANCED\",\"from\":\"2026-02-01\",\"days\":2}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        Integer id = JsonPath.read(body, "$.prices[0].id");
        mockMvc.perform(post("/investments/prices/" + id + "/approve").with(signedIn("admin", "password")))
                .andExpect(status().isForbidden());
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String user, String body) {
        return request.with(signedIn(user, "password")).contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
