package com.nsure.integration.live;

import static com.nsure.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.nsure.finance.CorporateGl;
import com.nsure.payment.HttpPaymentGateway;
import com.nsure.payment.PaymentGateway;
import com.nsure.payment.PaymentGateways;
import com.nsure.portfolio.UploadScanner;
import com.nsure.security.otp.OneTimeCodeSender;
import com.nsure.security.otp.OneTimeCodes;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** OCR, signing, identity, card payments and monitoring call a contracted HTTP provider. */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:nsure-live-providers;DB_CLOSE_DELAY=-1")
@AutoConfigureMockMvc
class LiveProvidersApiTest {

    private static final String SECRET = "live-token";
    private static final HttpServer SERVER = start();

    @DynamicPropertySource
    static void providers(DynamicPropertyRegistry registry) {
        String base = "http://127.0.0.1:" + SERVER.getAddress().getPort();
        registry.add("nsure.documents.ocr", () -> "LIVE");
        registry.add("nsure.providers.ocr.url", () -> base + "/ocr");
        registry.add("nsure.providers.ocr.token", () -> SECRET);
        registry.add("nsure.documents.sign", () -> "LIVE");
        registry.add("nsure.providers.sign.url", () -> base + "/sign");
        registry.add("nsure.providers.sign.token", () -> SECRET);
        registry.add("nsure.idp.mode", () -> "LIVE");
        registry.add("nsure.idp.token-url", () -> base + "/idp/token");
        registry.add("nsure.idp.issuer", () -> "https://idp.live.test");
        registry.add("nsure.idp.audience", () -> "nsure-staff");
        registry.add("nsure.idp.client-secret", () -> SECRET);
        registry.add("nsure.payments.card-gateway", () -> "LIVE");
        registry.add("nsure.providers.payments.url", () -> base + "/payments");
        registry.add("nsure.providers.payments.token", () -> SECRET);
        registry.add("nsure.providers.monitoring.url", () -> base + "/monitoring");
        registry.add("nsure.providers.monitoring.token", () -> SECRET);
        registry.add("nsure.documents.scanner", () -> "LIVE");
        registry.add("nsure.providers.malware.url", () -> base + "/malware");
        registry.add("nsure.providers.malware.token", () -> SECRET);
        registry.add("nsure.otp.sender", () -> "LIVE");
        registry.add("nsure.providers.messaging.url", () -> base + "/messages");
        registry.add("nsure.providers.messaging.token", () -> SECRET);
        registry.add("nsure.finance.gl", () -> "LIVE");
        registry.add("nsure.providers.gl.url", () -> base + "/gl");
        registry.add("nsure.providers.gl.token", () -> SECRET);
        registry.add("nsure.providers.kyc.url", () -> base + "/kyc");
        registry.add("nsure.providers.kyc.token", () -> SECRET);
    }

    @AfterAll
    static void stop() {
        SERVER.stop(0);
    }

    @Autowired
    MockMvc mockMvc;

    @Autowired
    PaymentGateways gateways;

    @Autowired
    UploadScanner scanner;

    @Autowired
    OneTimeCodeSender codes;

    @Autowired
    CorporateGl ledger;

    @Test
    void contractedProvidersAnswerOcrSigningIdentityPaymentsAndMonitoring() throws Exception {
        mockMvc.perform(get("/ops/providers").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ocr").value("LIVE"))
                .andExpect(jsonPath("$.signing").value("LIVE"))
                .andExpect(jsonPath("$.identity").value("LIVE"))
                .andExpect(jsonPath("$.payments").value("LIVE"))
                .andExpect(jsonPath("$.monitoring").value("LIVE"));

        String document = java.util.Base64.getEncoder().encodeToString("identity card".getBytes(StandardCharsets.UTF_8));
        String extraction = mockMvc.perform(post("/documents/extractions").with(signedIn("admin", "password"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"documentType\":\"IDENTITY\",\"fileName\":\"id.txt\",\"contentType\":\"text/plain\","
                                + "\"contentBase64\":\"" + document + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.engine").value("Live OCR"))
                .andExpect(jsonPath("$.method").value("Live OCR"))
                .andExpect(jsonPath("$.textExcerpt").value(org.hamcrest.Matchers.containsString("Live Person")))
                .andReturn().getResponse().getContentAsString();
        String documentRef = com.jayway.jsonpath.JsonPath.read(extraction, "$.ref");

        mockMvc.perform(post("/documents/signatures").with(signedIn("admin", "password"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"documentRef\":\"" + documentRef + "\",\"signerName\":\"Live Person\","
                                + "\"signerEmail\":\"live.person@example.com\",\"purpose\":\"Proposal\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.provider").value("LIVE_SIGN"))
                .andExpect(jsonPath("$.providerRef").value("SIG-LIVE-1"));

        mockMvc.perform(post("/auth/sso/exchange").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"secondFactor\":\"123456\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token").isNotEmpty())
                .andExpect(jsonPath("$.username").value("admin"));

        PaymentGateway cards = gateways.forMethod("Card");
        assertThat(cards.provider()).isEqualTo(HttpPaymentGateway.PROVIDER);
        PaymentGateway.TokenResult token = cards.createToken(new PaymentGateway.PaymentRequest("PAY-1", "POL-1",
                new BigDecimal("10.00"), "BWP", "Card", "Premium"));
        assertThat(token).isInstanceOf(PaymentGateway.TokenResult.Redirect.class);
        PaymentGateway.Verification paid = cards.verify("PAY-1", "tok-live-1");
        assertThat(paid.isPaid()).isTrue();
        assertThat(paid.matches(new BigDecimal("10.00"), "BWP")).isTrue();
        assertThat(gateways.forMethod("Orange Money").provider()).isEqualTo(HttpPaymentGateway.PROVIDER);
        assertThat(scanner.scan("note.txt", "hello".getBytes(java.nio.charset.StandardCharsets.UTF_8)).result())
                .isEqualTo(UploadScanner.CLEAN);
        codes.send(OneTimeCodes.Purpose.STAFF_SIGN_IN, "ops@example.com", "654321");
        CorporateGl.Ack posted = ledger.send(new CorporateGl.ExportFile("BAT-1", 1, 1, new BigDecimal("10.00"),
                new BigDecimal("10.00"), "BWP", java.util.List.of()), null);
        assertThat(posted.status()).isEqualTo("POSTED");
        assertThat(posted.glReference()).isEqualTo("GL-1");
        CorporateGl.Ack held = ledger.status("BAT-1");
        assertThat(held.status()).isEqualTo("POSTED");
        assertThat(held.debitTotal()).isEqualByComparingTo("10.00");
        assertThat(held.creditTotal()).isEqualByComparingTo("10.00");
        // A lost answer from the connected GL is no answer: the batch is then checked by batch id.
        assertThat(ledger.send(new CorporateGl.ExportFile("BAT-2", 1, 1, new BigDecimal("10.00"),
                new BigDecimal("10.00"), "BWP", java.util.List.of()), "TIMEOUT")).isNull();

        mockMvc.perform(post("/ops/monitoring/publish").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("LIVE"))
                .andExpect(jsonPath("$.accepted").value(true))
                .andExpect(jsonPath("$.providerRef").value("MON-1"));
    }

    private static HttpServer start() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/ocr", exchange -> json(exchange, 200,
                    "{\"text\":\"Name: Live Person Omang 123456789\",\"confidence\":0.91,\"method\":\"Live OCR\"}"));
            server.createContext("/sign/complete", exchange -> json(exchange, 200, "{\"accepted\":true}"));
            server.createContext("/sign", exchange -> json(exchange, 200, "{\"providerRef\":\"SIG-LIVE-1\"}"));
            server.createContext("/idp/token", exchange -> json(exchange, 200, "{\"idToken\":\"" + idToken() + "\"}"));
            server.createContext("/payments/charges/verify", exchange -> json(exchange, 200,
                    "{\"outcome\":\"PAID\",\"amount\":10.00,\"currency\":\"BWP\",\"resultCode\":\"000\","
                            + "\"resultText\":\"Live provider\"}"));
            server.createContext("/payments/charges", exchange -> json(exchange, 200,
                    "{\"token\":\"tok-live-1\",\"status\":\"PENDING\",\"redirectUrl\":\"http://127.0.0.1/pay\"}"));
            server.createContext("/monitoring", exchange -> json(exchange, 200,
                    "{\"accepted\":true,\"providerRef\":\"MON-1\"}"));
            server.createContext("/malware", exchange -> json(exchange, 200,
                    "{\"result\":\"CLEAN\",\"detail\":\"Live scanner\"}"));
            server.createContext("/messages", exchange -> json(exchange, 200, "{\"accepted\":true}"));
            server.createContext("/gl/batches/status", exchange -> json(exchange, 200,
                    "{\"status\":\"POSTED\",\"glReference\":\"GL-1\",\"debitTotal\":10.00,\"creditTotal\":10.00}"));
            server.createContext("/gl/batches", exchange -> {
                String sent = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                json(exchange, 200, sent.contains("\"TIMEOUT\"") ? "{\"status\":\"NO_ANSWER\"}"
                        : "{\"status\":\"POSTED\",\"glReference\":\"GL-1\"}");
            });
            server.createContext("/kyc", exchange -> json(exchange, 200,
                    "{\"outcome\":\"CLEAR\",\"evidenceRef\":\"KYC-1\"}"));
            server.start();
            return server;
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static void json(HttpExchange exchange, int status, String body) throws IOException {
        exchange.getRequestBody().readAllBytes();
        if (!("Bearer " + SECRET).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
            byte[] denied = "{\"error\":\"unauthorised\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(401, denied.length);
            exchange.getResponseBody().write(denied);
            exchange.close();
            return;
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static String idToken() {
        try {
            String header = b64("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
            long now = Instant.now().getEpochSecond();
            String payload = b64(("{\"iss\":\"https://idp.live.test\",\"aud\":\"nsure-staff\",\"sub\":\"admin\","
                    + "\"iat\":" + now + ",\"exp\":" + (now + 300) + ",\"amr\":[\"otp\"]}").getBytes(
                    StandardCharsets.UTF_8));
            String data = header + "." + payload;
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return data + "." + b64(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String b64(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
