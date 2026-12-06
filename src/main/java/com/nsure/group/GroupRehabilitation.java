package com.nsure.group;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsure.audit.evidence.EvidenceChain;
import com.nsure.common.exception.ConflictException;
import com.nsure.common.exception.NotFoundException;
import com.nsure.security.domain.AppUser;
import com.nsure.security.service.PlatformSecurityContext;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * NS-GL02-004: rehabilitation and review requirements on a disability or income-protection claim (a vocational
 * assessment, a treatment plan, a return-to-work programme). Each is due by a date and is completed or waived with a
 * note. A requirement marked blocking holds the claim's approval while it is open, so a disability benefit is not
 * a generic death claim paid on notification.
 */
@Service
public class GroupRehabilitation {

    static final Set<String> BENEFITS = Set.of("LUMP_SUM_DISABILITY", "INCOME_PROTECTION");

    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;
    private final EvidenceChain audit;

    public GroupRehabilitation(JdbcTemplate jdbc, PlatformSecurityContext security, EvidenceChain audit) {
        this.jdbc = jdbc;
        this.security = security;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> requirements(String claimRef) {
        security.authenticatedUser().validateHasPermissionTo("READ_SCHEME");
        return jdbc.queryForList("select * from grp_claim_rehab where claim_ref = ? order by id", claimRef).stream()
                .map(GroupRehabilitation::view).toList();
    }

    /** {requirement, dueDate, blocking?}: adds a requirement to an open disability or income-protection claim. */
    @Transactional
    public Map<String, Object> add(String claimRef, JsonNode body) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("ASSESS_CLAIM");
        List<Map<String, Object>> claim = jdbc.queryForList("select benefit_type, claim_status from grp_claim where"
                + " record_ref = ?", claimRef);
        if (claim.isEmpty()) {
            throw new NotFoundException("Claim " + claimRef + " not found");
        }
        String benefit = String.valueOf(col(claim.get(0), "benefit_type"));
        if (!BENEFITS.contains(benefit)) {
            throw new IllegalArgumentException("Rehabilitation requirements apply to disability and income-protection"
                    + " claims; " + claimRef + " is " + benefit.toLowerCase(Locale.ROOT).replace('_', ' ') + ".");
        }
        String requirement = GroupRecords.requiredText(body, "requirement", "Requirement", 300);
        LocalDate due = GroupRecords.date(body, "dueDate", "Due date");
        if (due == null || due.isBefore(com.nsure.common.BusinessTime.today())) {
            throw new IllegalArgumentException("Give a due date that is today or later.");
        }
        boolean blocking = body.path("blocking").asBoolean(true);
        jdbc.update("insert into grp_claim_rehab (claim_ref, requirement, due_date, blocking, status, created_by,"
                        + " created_at) values (?, ?, ?, ?, 'OPEN', ?, ?)", claimRef, requirement, due, blocking,
                user.getUsername(), LocalDateTime.now());
        audit.record(user.getUsername(), "Rehabilitation requirement added", "GroupClaim", claimRef, requirement
                + " by " + due + (blocking ? " (holds approval)" : ""));
        return Map.of("claimRef", claimRef, "requirements", requirements(claimRef));
    }

    /** {status COMPLETED|WAIVED, note}: closes a requirement. */
    @Transactional
    public Map<String, Object> close(String claimRef, long id, JsonNode body) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("ASSESS_CLAIM");
        List<Map<String, Object>> rows = jdbc.queryForList("select * from grp_claim_rehab where id = ? and claim_ref = ?",
                id, claimRef);
        if (rows.isEmpty()) {
            throw new NotFoundException("That requirement is not on " + claimRef + ".");
        }
        if (!"OPEN".equals(col(rows.get(0), "status"))) {
            throw new ConflictException("That requirement is already closed.");
        }
        String status = GroupRecords.requiredText(body, "status", "Status", 20).toUpperCase(Locale.ROOT);
        if (!Set.of("COMPLETED", "WAIVED").contains(status)) {
            throw new IllegalArgumentException("status must be COMPLETED or WAIVED.");
        }
        String note = GroupRecords.requiredText(body, "note", "Note", 500);
        jdbc.update("update grp_claim_rehab set status = ?, note = ?, closed_by = ?, closed_at = ? where id = ?", status,
                note, user.getUsername(), LocalDateTime.now(), id);
        audit.record(user.getUsername(), "Rehabilitation requirement " + status.toLowerCase(Locale.ROOT), "GroupClaim",
                claimRef, col(rows.get(0), "requirement") + ": " + note);
        return Map.of("claimRef", claimRef, "requirements", requirements(claimRef));
    }

    /** Refuses approval while a blocking requirement is open. */
    public void requireNoneBlocking(String claimRef) {
        Integer open = jdbc.queryForObject("select count(*) from grp_claim_rehab where claim_ref = ? and status = 'OPEN'"
                + " and blocking = ?", Integer.class, claimRef, true);
        if (open != null && open > 0) {
            throw new IllegalArgumentException(claimRef + " has " + open + " open rehabilitation requirement(s) that"
                    + " must be completed or waived before approval.");
        }
    }

    private static Map<String, Object> view(Map<String, Object> r) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("id", col(r, "id"));
        v.put("requirement", col(r, "requirement"));
        v.put("dueDate", col(r, "due_date"));
        v.put("blocking", col(r, "blocking"));
        v.put("status", col(r, "status"));
        v.put("note", col(r, "note"));
        v.put("createdBy", col(r, "created_by"));
        v.put("closedBy", col(r, "closed_by"));
        v.put("closedAt", col(r, "closed_at"));
        return v;
    }

    private static Object col(Map<String, Object> row, String name) {
        Object v = row.get(name);
        return v != null ? v : row.get(name.toUpperCase(Locale.ROOT));
    }
}
