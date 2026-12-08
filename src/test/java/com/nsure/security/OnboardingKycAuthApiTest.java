package com.nsure.security;

import static com.nsure.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.nsure.security.invite.PortalInviteService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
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
 * Nsure 05, customer onboarding, KYC and portal authentication (UI test report 2026-12-07).
 *
 * <ul>
 *   <li><b>NS-13</b>: the sign-in code check is limited per account, so colleagues behind one office address can all
 *       sign in, while one account's wrong codes are capped across all its challenges.</li>
 *   <li><b>NS-14</b>: KYC needs released identity evidence and a verifier other than who added the customer or
 *       uploaded the evidence; the only way past missing evidence is a break-glass grant with a reason.</li>
 *   <li><b>NS-15</b>: staff cannot set a customer's portal password. The customer gets a single-use, expiring
 *       invitation (only its hash stored, never shown to staff), and a resend revokes the earlier link.</li>
 * </ul>
 * The controls are on by default; the shared test configuration switches them off for older tests, so they are
 * switched back on here.
 */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:nsure-ns05;DB_CLOSE_DELAY=-1",
        "nsure.kyc.evidence-required=true", "nsure.kyc.independent-verification=true",
        "nsure.portal.staff-set-passwords=false"})
@AutoConfigureMockMvc
class OnboardingKycAuthApiTest {

    private static final String DEMO_CODE = "123456";
    private static final AtomicInteger SEQ = new AtomicInteger(500);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PortalInviteService invites;

    // ── NS-13 ─────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void colleaguesBehindOneAddressCanEachSignInBeyondTheOldPerAddressLimit() throws Exception {
        // The report: about 30 sign-ins in 15 minutes from one machine locked out a user who had not signed in at all.
        List<String> office = List.of("admin", "secadmin", "actuary", "configurator", "compliance", "support",
                "assessor", "assessor2", "credit", "onboarding", "onboarding2");
        int verified = 0;
        for (int round = 0; round < 3; round++) {
            for (String user : office) {
                String challenge = challenge(user);
                verify(challenge, DEMO_CODE).andExpect(status().isOk()).andExpect(jsonPath("$.token").exists());
                verified++;
            }
        }
        assertThat(verified).isGreaterThan(30);
    }

    @Test
    void wrongCodesAreCappedPerAccountAcrossChallengesWithoutLockingOutColleagues() throws Exception {
        // Two challenges, five wrong answers each: the account has used its ten wrong answers for the window.
        for (int c = 0; c < 2; c++) {
            String challenge = challenge("underwriter");
            for (int i = 0; i < 5; i++) {
                verify(challenge, "000000").andExpect(status().isUnprocessableEntity());
            }
        }
        // Even the right code on a fresh challenge is refused now, with the same words as the address limit.
        verify(challenge("underwriter"), DEMO_CODE)
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.startsWith("Too many attempts.")));
        // A colleague at the same address is not affected.
        verify(challenge("auditadmin"), DEMO_CODE).andExpect(status().isOk());
        // The count is shared through the database (one row per account and purpose), keyed on the lower-case name.
        Integer failures = jdbc.queryForObject("select attempts from sec_attempt_counter where counter_key = ?",
                Integer.class, "verify|STAFF_SIGN_IN|underwriter");
        assertThat(failures).isEqualTo(10);
    }

    @Test
    void aNewCodeCancelsTheEarlierOneAndAnUnknownChallengeSaysNothingAboutAccounts() throws Exception {
        String first = challenge("configurator");
        String second = challenge("configurator");
        verify(first, DEMO_CODE).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value("This code has expired or was already used. Request a new code."));
        verify(second, DEMO_CODE).andExpect(status().isOk());
        verify(second, DEMO_CODE).andExpect(status().isUnprocessableEntity());
        verify("no-such-challenge-for-anyone", DEMO_CODE).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value("This code has expired or was already used. Request a new code."));
    }

    @Test
    void accountRecoveryNeverRevealsAnAccountThroughItsLimit() throws Exception {
        // A known customer past the per-account request limit gets the same answer as an unknown username.
        for (int i = 0; i < 23; i++) {
            for (String username : List.of("customer", "nobody-has-this-login")) {
                mockMvc.perform(post("/public/password-reset/otp").contentType(MediaType.APPLICATION_JSON)
                                .content("{\"username\":\"" + username + "\"}"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.challenge").exists());
            }
        }
        List<Integer> counted = jdbc.queryForList("select attempts from sec_attempt_counter where counter_key = ?",
                Integer.class, "issue|ACCOUNT_RECOVERY|customer");
        assertThat(counted).allSatisfy(n -> assertThat(n).isLessThanOrEqualTo(20));
    }

    // ── NS-14 ─────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void theUserWhoAddedACustomerCannotAlsoVerifyTheirKyc() throws Exception {
        String ref = addCustomer("onboarding", null);
        evidence(ref, "Omang", "onboarding");
        kyc(ref, "onboarding", "{}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("someone else")));
        assertThat(kycStatus(ref)).isEqualTo("PENDING");
        // The record says what it is waiting for, and who added it.
        mockMvc.perform(get("/portfolio/customers/" + ref + "/kyc-record").with(signedIn("onboarding2", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.onboardedBy").value("onboarding"))
                .andExpect(jsonPath("$.identityEvidenceOnFile").value(true))
                .andExpect(jsonPath("$.waitingFor").value("INDEPENDENT_REVIEW"));

        // A second person verifies; the maker, verifier and the document relied on are recorded.
        kyc(ref, "onboarding2", "{}").andExpect(status().isOk()).andExpect(jsonPath("$.kycStatus").value("VERIFIED"));
        Map<String, Object> row = jdbc.queryForMap("select verified_by, onboarded_by, evidence_document_id,"
                + " evidence_sha256, verification_reference from pty_kyc where customer_ref = ?", ref);
        assertThat(row.get("VERIFIED_BY")).isEqualTo("onboarding2");
        assertThat(row.get("ONBOARDED_BY")).isEqualTo("onboarding");
        assertThat(row.get("EVIDENCE_DOCUMENT_ID")).isNotNull();
        assertThat((String) row.get("EVIDENCE_SHA256")).hasSize(64);
        assertThat((String) row.get("VERIFICATION_REFERENCE")).contains("Omang");
    }

    @Test
    void kycWithoutIdentityEvidenceIsRefusedAndProofOfAddressIsNotIdentity() throws Exception {
        String ref = addCustomer("onboarding", null);
        mockMvc.perform(get("/portfolio/customers/" + ref + "/kyc-record").with(signedIn("onboarding2", "password")))
                .andExpect(jsonPath("$.waitingFor").value("EVIDENCE"));
        kyc(ref, "onboarding2", "{}").andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.startsWith("KYC needs identity evidence")));
        Long address = evidence(ref, "Proof of address", "onboarding");
        kyc(ref, "onboarding2", "{}").andExpect(status().isUnprocessableEntity());
        kyc(ref, "onboarding2", "{\"evidenceDocumentId\":" + address + "}")
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("does not prove")));
        assertThat(kycStatus(ref)).isEqualTo("PENDING");
    }

    @Test
    void whoeverUploadedTheEvidenceCannotVerifyIt() throws Exception {
        String ref = addCustomer("onboarding", null);
        evidence(ref, "Passport", "onboarding2");
        kyc(ref, "onboarding2", "{}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("You uploaded")));
        kyc(ref, "admin", "{}").andExpect(status().isOk());
    }

    @Test
    void verifyingWithoutEvidenceNeedsBreakGlassAndAReasonButNeverWaivesIndependence() throws Exception {
        String ref = addCustomer("onboarding", null);
        String reason = "Omang seen at the branch; scanner down, copy to follow";
        kyc(ref, "onboarding2", "{\"evidenceException\":\"" + reason + "\"}").andExpect(status().isForbidden());
        mockMvc.perform(post("/admin/emergency-access").with(signedIn("secadmin", "password"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"onboarding2\",\"permission\":\"OVERRIDE_KYC_EVIDENCE\",\"hours\":1,"
                                + "\"reason\":\"Branch scanner outage today\"}"))
                .andExpect(status().isCreated());
        kyc(ref, "onboarding2", "{\"evidenceException\":\"too short\"}").andExpect(status().isUnprocessableEntity());
        kyc(ref, "onboarding2", "{\"evidenceException\":\"" + reason + "\"}").andExpect(status().isOk());
        assertThat(jdbc.queryForObject("select evidence_exception from pty_kyc where customer_ref = ?", String.class,
                ref)).isEqualTo(reason);

        // The grant does not let the maker verify their own customer.
        String own = addCustomer("onboarding2", null);
        kyc(own, "onboarding2", "{\"evidenceException\":\"" + reason + "\"}").andExpect(status().isConflict());
    }

    // ── NS-15 ─────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void staffCannotChooseACustomersPortalPassword() throws Exception {
        int n = SEQ.incrementAndGet();
        mockMvc.perform(post("/portfolio/customers").with(signedIn("onboarding", "password"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(customerJson(n, "qa.pw" + n, "\"password\":\"password123\",")))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.startsWith(
                        "Staff do not choose a customer's password")));
        assertThat(jdbc.queryForObject("select count(*) from app_user where username = ?", Integer.class,
                "qa.pw" + n)).isZero();
    }

    @Test
    void theCustomerSetsTheirOwnPasswordWithASingleUseInvitation() throws Exception {
        int n = SEQ.incrementAndGet();
        String username = "qa.invite" + n;
        String created = mockMvc.perform(post("/portfolio/customers").with(signedIn("onboarding", "password"))
                        .contentType(MediaType.APPLICATION_JSON).content(customerJson(n, username, "")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.portalAccess").value("INVITED"))
                .andExpect(jsonPath("$.portalInvite.channel").value("EMAIL"))
                .andExpect(jsonPath("$.portalInvite.messageStatus").value("QUEUED"))
                .andReturn().getResponse().getContentAsString();
        String ref = JsonPath.read(created, "$.id");
        String token = tokenOf(JsonPath.read(created, "$.portalInvite.demoLink"));
        String messageRef = JsonPath.read(created, "$.portalInvite.messageRef");

        // Nobody can sign in to the login before the customer chooses a password (it is switched off).
        mockMvc.perform(post("/auth/session").with(httpBasic(username, "password123")))
                .andExpect(status().isUnauthorized());
        // Only the token's hash is stored, and staff never see the token in the message log.
        assertThat(jdbc.queryForObject("select count(*) from sec_portal_invite where token_hash = ?", Integer.class,
                sha256(token))).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from sec_portal_invite where token_hash = ?", Integer.class,
                token)).isZero();
        String messages = mockMvc.perform(get("/communications/messages").with(signedIn("admin", "password")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(messages).contains(messageRef).contains("token=[hidden]").doesNotContain(token);

        mockMvc.perform(post("/public/portal-invite/check").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + token + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value(username));
        accept(token, "short").andExpect(status().isUnprocessableEntity());
        accept(token, "my-own-secret-9").andExpect(status().isOk()).andExpect(jsonPath("$.username").value(username));

        // The customer signs in with their own password; the link works only once and is gone from the log.
        mockMvc.perform(post("/auth/session").with(httpBasic(username, "my-own-secret-9")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token").exists());
        accept(token, "another-secret-9").andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.startsWith(
                        "This invitation link has expired or was already used")));
        assertThat(jdbc.queryForObject("select body from com_message where record_ref = ?", String.class, messageRef))
                .contains("token=[removed: used]").doesNotContain(token);
        mockMvc.perform(get("/portfolio/customers").with(signedIn("onboarding", "password")))
                .andExpect(jsonPath("$[?(@.id == '" + ref + "')].portalAccess").value(
                        org.hamcrest.Matchers.hasItem("ACTIVE")));
        // Once active, staff cannot send a new invitation (the customer uses Forgot password).
        mockMvc.perform(post("/portfolio/customers/" + ref + "/portal-invite").with(signedIn("onboarding", "password")))
                .andExpect(status().isConflict());
    }

    @Test
    void resendingRevokesTheEarlierLinkAndExpiredLinksAreCleanedUp() throws Exception {
        int n = SEQ.incrementAndGet();
        String username = "qa.resend" + n;
        String created = mockMvc.perform(post("/portfolio/customers").with(signedIn("onboarding", "password"))
                        .contentType(MediaType.APPLICATION_JSON).content(customerJson(n, username, "")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String ref = JsonPath.read(created, "$.id");
        String first = tokenOf(JsonPath.read(created, "$.portalInvite.demoLink"));

        String resent = mockMvc.perform(post("/portfolio/customers/" + ref + "/portal-invite")
                        .with(signedIn("onboarding", "password")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String second = tokenOf(JsonPath.read(resent, "$.demoLink"));
        assertThat(second).isNotEqualTo(first);
        accept(first, "my-own-secret-9").andExpect(status().isUnprocessableEntity());
        mockMvc.perform(get("/portfolio/customers/" + ref + "/portal-invites").with(signedIn("onboarding", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].status").value("OPEN"))
                .andExpect(jsonPath("$[1].status").value("REVOKED"))
                .andExpect(jsonPath("$[1].revokedReason").value("Replaced by a newer invitation"))
                .andExpect(jsonPath("$[0].token").doesNotExist());

        // An expired invitation stops working, and the cleanup closes it and removes its link from the log.
        jdbc.update("update sec_portal_invite set expires_at = ? where token_hash = ?",
                LocalDateTime.now().minusDays(1), sha256(second));
        accept(second, "my-own-secret-9").andExpect(status().isUnprocessableEntity());
        assertThat(invites.cleanup()).isGreaterThanOrEqualTo(1);
        String messageRef = JsonPath.read(resent, "$.messageRef");
        assertThat(jdbc.queryForObject("select body from com_message where record_ref = ?", String.class, messageRef))
                .contains("token=[removed: expired]");
        assertThat(jdbc.queryForObject("select revoked_reason from sec_portal_invite where token_hash = ?",
                String.class, sha256(second))).isEqualTo("Expired");
        // The login is still switched off: nothing but an invitation can open it.
        mockMvc.perform(post("/auth/session").with(httpBasic(username, "my-own-secret-9")))
                .andExpect(status().isUnauthorized());
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────────

    private String challenge(String user) throws Exception {
        String body = mockMvc.perform(post("/auth/session").with(httpBasic(user, "password")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.challenge");
    }

    private ResultActions verify(String challenge, String code) throws Exception {
        return mockMvc.perform(post("/auth/session/verify").contentType(MediaType.APPLICATION_JSON)
                .content("{\"challenge\":\"" + challenge + "\",\"code\":\"" + code + "\"}"));
    }

    private ResultActions accept(String token, String password) throws Exception {
        return mockMvc.perform(post("/public/portal-invite/accept").contentType(MediaType.APPLICATION_JSON)
                .content("{\"token\":\"" + token + "\",\"password\":\"" + password + "\"}"));
    }

    private ResultActions kyc(String ref, String user, String body) throws Exception {
        MockHttpServletRequestBuilder request = post("/portfolio/customers/" + ref + "/kyc")
                .with(signedIn(user, "password")).contentType(MediaType.APPLICATION_JSON).content(body);
        return mockMvc.perform(request);
    }

    private String addCustomer(String staff, String username) throws Exception {
        int n = SEQ.incrementAndGet();
        String body = mockMvc.perform(post("/portfolio/customers").with(signedIn(staff, "password"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(customerJson(n, username, "")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.kycStatus").value("PENDING"))
                .andExpect(jsonPath("$.onboardedBy").value(staff))
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.id");
    }

    private static String customerJson(int n, String username, String extra) {
        return "{\"name\":\"Qa Onboard " + letters(n) + "\",\"email\":\"qa" + n + "@example.com\","
                + "\"phone\":\"+267 71 " + (100000 + n) + "\",\"poiType\":\"Omang\",\"poiNumber\":\""
                + String.format("%09d", 731000000 + n) + "\",\"dateOfBirth\":\"1988-03-0" + (1 + n % 9) + "\","
                + extra + (username == null ? "" : "\"username\":\"" + username + "\",") + "\"pep\":false}";
    }

    /** A name per customer that no simulated watchlist entry resembles. */
    private static String letters(int n) {
        StringBuilder out = new StringBuilder();
        for (char c : String.valueOf(n).toCharArray()) {
            out.append((char) ('A' + (c - '0')));
        }
        return out.toString();
    }

    /** A released identity document, as quarantine files it once a second person has released it. */
    private Long evidence(String ref, String type, String uploadedBy) throws Exception {
        jdbc.update("insert into pty_identity_document (customer_ref, document_type, file_name, content_type,"
                + " size_bytes, storage_path, sha256, uploaded_by, uploaded_at, status, row_version) values"
                + " (?, ?, ?, 'application/pdf', 1024, ?, ?, ?, ?, 'CURRENT', 0)", ref, type,
                type.toLowerCase().replace(' ', '-') + ".pdf", "test/" + ref + "/" + type, sha256(ref + type),
                uploadedBy, LocalDateTime.now());
        return jdbc.queryForObject("select max(id) from pty_identity_document where customer_ref = ?", Long.class, ref);
    }

    private String kycStatus(String ref) {
        return jdbc.queryForObject("select kyc_status from ins_customer where record_ref = ?", String.class, ref);
    }

    private static String tokenOf(String link) {
        assertThat(link).contains("/#/activate?token=");
        return link.substring(link.indexOf("token=") + 6);
    }

    private static String sha256(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
