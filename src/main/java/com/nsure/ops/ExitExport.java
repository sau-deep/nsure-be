package com.nsure.ops;

import com.nsure.audit.evidence.EvidenceChain;
import com.nsure.security.domain.AppUser;
import com.nsure.security.service.PlatformSecurityContext;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * NS-NFR-009: the insurer's full exit export. Every business table of this installation is written as a CSV (header
 * row, RFC 4180 quoting) into one ZIP with a manifest of each table's row count and SHA-256, so the insurer can leave
 * with all of its data in an open format and check that nothing is missing. Secrets (password hashes, session and
 * one-time-code hashes) are left out. The export is audited.
 */
@RestController
public class ExitExport {

    /**
     * Tables never exported: credentials, transient security state, and the stand-in secret box. Its data key
     * (ops_data_key) decrypts every stored secret (ops_secret), so exporting the two together would hand out the
     * installation's provider credentials in clear.
     */
    static final Set<String> EXCLUDED = Set.of("app_user_password", "auth_session", "sec_one_time_code",
            "one_time_code", "databasechangelog", "databasechangeloglock", "ops_data_key", "ops_secret");
    /** Columns never exported, in any table. */
    static final Set<String> SECRET_COLUMNS = Set.of("password", "password_hash", "token_hash", "code_hash",
            "challenge_hash", "secret", "secret_key", "cipher_text");

    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;
    private final EvidenceChain audit;

    public ExitExport(JdbcTemplate jdbc, PlatformSecurityContext security, EvidenceChain audit) {
        this.jdbc = jdbc;
        this.security = security;
        this.audit = audit;
    }

    @GetMapping("/ops/exit-export")
    public void export(HttpServletResponse response) throws IOException {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("MANAGE_INTEGRATION");
        List<String> tables = tables();
        response.setContentType("application/zip");
        response.setHeader("Content-Disposition", "attachment; filename=\"nsure-exit-export-"
                + com.nsure.common.BusinessTime.today() + ".zip\"");
        List<Map<String, Object>> manifest = new ArrayList<>();
        try (ZipOutputStream zip = new ZipOutputStream(response.getOutputStream())) {
            for (String table : tables) {
                MessageDigest digest = sha256();
                long[] rows = {0};
                zip.putNextEntry(new ZipEntry("tables/" + table + ".csv"));
                OutputStream out = new java.io.FilterOutputStream(zip) {
                    @Override
                    public void write(byte[] b, int off, int len) throws IOException {
                        digest.update(b, off, len);
                        zip.write(b, off, len);
                    }
                };
                jdbc.query("select * from " + table, rs -> {
                    try {
                        java.sql.ResultSetMetaData md = rs.getMetaData();
                        List<Integer> keep = new ArrayList<>();
                        StringBuilder header = new StringBuilder();
                        for (int i = 1; i <= md.getColumnCount(); i++) {
                            if (!SECRET_COLUMNS.contains(md.getColumnLabel(i).toLowerCase(Locale.ROOT))) {
                                keep.add(i);
                                header.append(header.isEmpty() ? "" : ",").append(csv(md.getColumnLabel(i)
                                        .toLowerCase(Locale.ROOT)));
                            }
                        }
                        out.write((header + "\r\n").getBytes(StandardCharsets.UTF_8));
                        do {
                            StringBuilder line = new StringBuilder();
                            for (int k = 0; k < keep.size(); k++) {
                                Object v = rs.getObject(keep.get(k));
                                line.append(k == 0 ? "" : ",").append(v == null ? "" : csv(String.valueOf(v)));
                            }
                            out.write((line + "\r\n").getBytes(StandardCharsets.UTF_8));
                            rows[0]++;
                        } while (rs.next());
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                });
                zip.closeEntry();
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("table", table);
                m.put("rows", rows[0]);
                m.put("sha256", HexFormat.of().formatHex(digest.digest()));
                manifest.add(m);
            }
            zip.putNextEntry(new ZipEntry("manifest.json"));
            StringBuilder json = new StringBuilder("{\"exportedAt\":\"" + LocalDateTime.now() + "\",\"exportedBy\":\""
                    + user.getUsername() + "\",\"tables\":[");
            for (int i = 0; i < manifest.size(); i++) {
                Map<String, Object> m = manifest.get(i);
                json.append(i == 0 ? "" : ",").append("{\"table\":\"").append(m.get("table")).append("\",\"rows\":")
                        .append(m.get("rows")).append(",\"sha256\":\"").append(m.get("sha256")).append("\"}");
            }
            json.append("]}");
            zip.write(json.toString().getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        audit.record(user.getUsername(), "Exit export", "Installation", "ALL", tables.size() + " tables");
    }

    /** The business tables of this schema, excluding credentials and migration bookkeeping. */
    List<String> tables() {
        return jdbc.queryForList("select table_name from information_schema.tables where table_schema in"
                        + " (select schema()) or table_schema = database() or table_schema = 'PUBLIC'", String.class)
                .stream().map(t -> t.toLowerCase(Locale.ROOT)).distinct()
                .filter(t -> !EXCLUDED.contains(t) && t.matches("[a-z0-9_]+")).sorted().toList();
    }

    private static String csv(String v) {
        return v.contains(",") || v.contains("\"") || v.contains("\n") || v.contains("\r")
                ? "\"" + v.replace("\"", "\"\"") + "\"" : v;
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
