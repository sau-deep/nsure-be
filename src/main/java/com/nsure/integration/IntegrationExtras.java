package com.nsure.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nsure.audit.evidence.EvidenceChain;
import com.nsure.common.exception.ConflictException;
import com.nsure.common.exception.InvalidFieldException;
import com.nsure.common.exception.NotFoundException;
import com.nsure.security.domain.AppUser;
import com.nsure.security.exception.NoAuthorizationException;
import com.nsure.security.service.PlatformSecurityContext;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Integration contracts beyond the batch manifest and the outbox:
 *
 * <ul>
 *   <li>NS-SH12-002 file encryption: batch files may arrive encrypted with AES-256-GCM under the partner file key
 *       ({@code nsure.integration.batch-file-key}); the gateway decrypts before validating the manifest, and a file
 *       that fails authentication is refused.</li>
 *   <li>NS-SH12-002 webhooks: the mock partner receiver ({@code POST /public/mock-partner/webhooks}) stands in for a
 *       partner's endpoint; it checks the HMAC signature and keeps what it received, so an installation can show
 *       real HTTP delivery end to end until partners are connected.</li>
 *   <li>NS-SH12-006 mapping versions: each interface's field mapping is versioned; a new version is checked against
 *       the one in force for backward compatibility (a field removed or retyped is a breaking change and needs a new
 *       major version), and a sample payload can be contract-tested against a version.</li>
 * </ul>
 */
@Service
public class IntegrationExtras {

    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;
    private final EvidenceChain audit;
    private final ObjectMapper mapper;
    private final byte[] fileKey;
    private final byte[] webhookSecret;
    private final SecureRandom random = new SecureRandom();

    public IntegrationExtras(JdbcTemplate jdbc, PlatformSecurityContext security, EvidenceChain audit,
            ObjectMapper mapper,
            @Value("${nsure.integration.batch-file-key:REVNTy1PTkxZLWJhdGNoLWZpbGUta2V5LTMyYnl0ZXM=}") String fileKey,
            @Value("${nsure.integration.webhook-signing-secret:local-partner-webhook-secret}") String webhookSecret) {
        this.jdbc = jdbc;
        this.security = security;
        this.audit = audit;
        this.mapper = mapper;
        byte[] key = Base64.getDecoder().decode(fileKey);
        if (key.length != 32) {
            throw new IllegalStateException("nsure.integration.batch-file-key must be 32 bytes, base64.");
        }
        this.fileKey = key;
        this.webhookSecret = webhookSecret.getBytes(StandardCharsets.UTF_8);
    }

    // ── file encryption (NS-SH12-002) ────────────────────────────────────────────────────────────

    /** "base64(iv):base64(ciphertext+tag)" for the plain text, under the partner file key. */
    public String encrypt(String plain) {
        try {
            byte[] iv = new byte[12];
            random.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(fileKey, "AES"), new GCMParameterSpec(128, iv));
            byte[] out = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(iv) + ":" + Base64.getEncoder().encodeToString(out);
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The plain text of an encrypted file; refused when it was altered or encrypted under another key. */
    public String decrypt(String sealed) {
        try {
            String[] parts = sealed.trim().split(":");
            if (parts.length != 2) {
                throw new InvalidFieldException("encryptedCsv", "An encrypted file is iv:ciphertext, both base64.");
            }
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(fileKey, "AES"),
                    new GCMParameterSpec(128, Base64.getDecoder().decode(parts[0])));
            return new String(c.doFinal(Base64.getDecoder().decode(parts[1])), StandardCharsets.UTF_8);
        } catch (javax.crypto.AEADBadTagException e) {
            throw new InvalidFieldException("encryptedCsv", "The file failed its integrity check: it was altered or"
                    + " encrypted under another key.");
        } catch (java.security.GeneralSecurityException | IllegalArgumentException e) {
            throw new InvalidFieldException("encryptedCsv", "The file could not be decrypted.");
        }
    }

    /** {text}: the partner-side tool (test installations): encrypts a file as a partner would. */
    public Map<String, Object> encryptForPartner(JsonNode body) {
        security.authenticatedUser().validateHasPermissionTo("READ_INTEGRATION");
        String text = body == null ? null : body.path("text").asText(null);
        if (text == null) {
            throw new InvalidFieldException("text", "text is required.");
        }
        return Map.of("encrypted", encrypt(text), "algorithm", "AES-256-GCM");
    }

    // ── mock partner webhook receiver (NS-SH12-002) ──────────────────────────────────────────────

    /** The mock partner endpoint: verifies X-Nsure-Signature and keeps the delivery. */
    @Transactional
    public Map<String, Object> receiveWebhook(String signature, String rawBody) {
        String expected = "sha256=" + hmac(rawBody);
        boolean valid = signature != null && MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                signature.getBytes(StandardCharsets.UTF_8));
        String eventId = null;
        try {
            eventId = mapper.readTree(rawBody).path("eventId").asText(null);
        } catch (java.io.IOException ignored) {
            // kept as received; the signature check already says whether it can be trusted
        }
        jdbc.update("insert into int_mock_webhook_receipt (event_id, signature_valid, body_sha256, received_at) values"
                + " (?, ?, ?, ?)", eventId, valid, sha256(rawBody), LocalDateTime.now());
        if (!valid) {
            throw new NoAuthorizationException("Signature does not match.");
        }
        return Map.of("received", true, "eventId", String.valueOf(eventId));
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> webhookReceipts() {
        security.authenticatedUser().validateHasPermissionTo("READ_INTEGRATION");
        return jdbc.queryForList("select * from int_mock_webhook_receipt order by id desc limit 200").stream()
                .map(com.nsure.portfolio.ProductControlsSupport::camel).toList();
    }

    /** What the mock messaging provider has "delivered" (one-time codes, messages), newest first. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> mockMessages() {
        security.authenticatedUser().validateHasPermissionTo("READ_INTEGRATION");
        return jdbc.queryForList("select * from int_mock_message order by id desc limit 200").stream()
                .map(com.nsure.portfolio.ProductControlsSupport::camel).toList();
    }

    // ── mapping versions (NS-SH12-006) ───────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<Map<String, Object>> mappings(String interfaceCode) {
        security.authenticatedUser().validateHasPermissionTo("READ_INTEGRATION");
        return (interfaceCode == null || interfaceCode.isBlank()
                ? jdbc.queryForList("select * from int_mapping_version order by interface_code, major_version desc,"
                        + " minor_version desc")
                : jdbc.queryForList("select * from int_mapping_version where interface_code = ? order by major_version"
                        + " desc, minor_version desc", interfaceCode)).stream().map(this::mappingView).toList();
    }

    /**
     * {interfaceCode, fields: {name: type}, major?}: proposes a mapping version. Against the active version a
     * compatible change (fields added) is the next minor; a breaking one (a field removed or retyped) is refused
     * unless {@code major} is true, which starts the next major version.
     */
    @Transactional
    public Map<String, Object> proposeMapping(JsonNode body) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("MANAGE_INTEGRATION");
        String code = body == null ? null : body.path("interfaceCode").asText(null);
        JsonNode fields = body == null ? null : body.get("fields");
        if (code == null || fields == null || !fields.isObject() || fields.isEmpty()) {
            throw new InvalidFieldException("fields", "interfaceCode and fields {name: type} are required.");
        }
        List<Map<String, Object>> active = jdbc.queryForList("select * from int_mapping_version where interface_code = ?"
                + " and status = 'ACTIVE'", code);
        int major = 1;
        int minor = 0;
        List<String> breaking = new ArrayList<>();
        if (!active.isEmpty()) {
            Map<String, Object> a = active.get(0);
            JsonNode before = read(String.valueOf(col(a, "fields_json")));
            Iterator<Map.Entry<String, JsonNode>> it = before.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> f = it.next();
                if (!fields.has(f.getKey())) {
                    breaking.add(f.getKey() + " removed");
                } else if (!fields.get(f.getKey()).asText().equalsIgnoreCase(f.getValue().asText())) {
                    breaking.add(f.getKey() + " retyped " + f.getValue().asText() + " → " + fields.get(f.getKey()).asText());
                }
            }
            major = ((Number) col(a, "major_version")).intValue();
            minor = ((Number) col(a, "minor_version")).intValue() + 1;
            if (!breaking.isEmpty()) {
                if (!body.path("major").asBoolean(false)) {
                    throw new ConflictException("Breaking change for " + code + ": " + String.join(", ", breaking)
                            + ". Propose it as a new major version (major: true) so partners can move deliberately.");
                }
                major++;
                minor = 0;
            }
        }
        jdbc.update("insert into int_mapping_version (interface_code, major_version, minor_version, fields_json, checksum,"
                        + " status, breaking_changes, created_by, created_at) values (?, ?, ?, ?, ?, 'PROPOSED', ?, ?, ?)",
                code, major, minor, fields.toString(), sha256(fields.toString()), breaking.isEmpty() ? null
                        : String.join("; ", breaking), user.getUsername(), LocalDateTime.now());
        audit.record(user.getUsername(), "Mapping version proposed", "Interface", code, major + "." + minor);
        return mappingView(jdbc.queryForList("select * from int_mapping_version where interface_code = ? and"
                + " major_version = ? and minor_version = ?", code, major, minor).get(0));
    }

    /** Activates a proposed version (someone other than its author); the previous active one is retired. */
    @Transactional
    public Map<String, Object> activateMapping(long id) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("MANAGE_INTEGRATION");
        Map<String, Object> m = mapping(id);
        if (!"PROPOSED".equals(col(m, "status"))) {
            throw new ConflictException("Mapping " + id + " is " + col(m, "status") + ".");
        }
        if (user.getUsername().equalsIgnoreCase(String.valueOf(col(m, "created_by")))) {
            throw new NoAuthorizationException("You proposed this mapping, so someone else activates it.");
        }
        jdbc.update("update int_mapping_version set status = 'RETIRED' where interface_code = ? and status = 'ACTIVE'",
                col(m, "interface_code"));
        jdbc.update("update int_mapping_version set status = 'ACTIVE', activated_by = ?, activated_at = ? where id = ?",
                user.getUsername(), LocalDateTime.now(), id);
        audit.record(user.getUsername(), "Mapping version activated", "Interface", String.valueOf(col(m,
                "interface_code")), col(m, "major_version") + "." + col(m, "minor_version"));
        return mappingView(mapping(id));
    }

    /** {payload}: the contract test of a sample payload against a mapping version. */
    @Transactional(readOnly = true)
    public Map<String, Object> contractTest(long id, JsonNode body) {
        security.authenticatedUser().validateHasPermissionTo("READ_INTEGRATION");
        Map<String, Object> m = mapping(id);
        JsonNode fields = read(String.valueOf(col(m, "fields_json")));
        JsonNode payload = body == null ? null : body.get("payload");
        List<String> problems = new ArrayList<>();
        if (payload == null || !payload.isObject()) {
            problems.add("payload must be an object");
        } else {
            Iterator<Map.Entry<String, JsonNode>> it = fields.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> f = it.next();
                JsonNode v = payload.get(f.getKey());
                String type = f.getValue().asText().toLowerCase(Locale.ROOT);
                if (v == null || v.isNull()) {
                    problems.add(f.getKey() + " is missing");
                } else if (("number".equals(type) || "decimal".equals(type)) && !v.isNumber()
                        && !v.asText().matches("-?\\d+(\\.\\d+)?")) {
                    problems.add(f.getKey() + " is not a number");
                } else if ("date".equals(type) && !v.asText().matches("\\d{4}-\\d{2}-\\d{2}")) {
                    problems.add(f.getKey() + " is not a yyyy-MM-dd date");
                } else if ("boolean".equals(type) && !v.isBoolean()) {
                    problems.add(f.getKey() + " is not true or false");
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mapping", col(m, "interface_code") + " " + col(m, "major_version") + "." + col(m, "minor_version"));
        out.put("passed", problems.isEmpty());
        out.put("problems", problems);
        return out;
    }

    private Map<String, Object> mapping(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("select * from int_mapping_version where id = ?", id);
        if (rows.isEmpty()) {
            throw new NotFoundException("Mapping " + id + " not found");
        }
        return rows.get(0);
    }

    private Map<String, Object> mappingView(Map<String, Object> r) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("id", col(r, "id"));
        v.put("interfaceCode", col(r, "interface_code"));
        v.put("version", col(r, "major_version") + "." + col(r, "minor_version"));
        v.put("fields", read(String.valueOf(col(r, "fields_json"))));
        v.put("checksum", col(r, "checksum"));
        v.put("status", col(r, "status"));
        v.put("breakingChanges", col(r, "breaking_changes"));
        v.put("createdBy", col(r, "created_by"));
        v.put("activatedBy", col(r, "activated_by"));
        return v;
    }

    private JsonNode read(String json) {
        try {
            return mapper.readTree(json);
        } catch (java.io.IOException e) {
            return mapper.createObjectNode();
        }
    }

    private String hmac(String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(webhookSecret, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Object col(Map<String, Object> row, String name) {
        Object v = row.get(name);
        return v != null ? v : row.get(name.toUpperCase(Locale.ROOT));
    }
}
