package com.nsure.portfolio;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsure.audit.evidence.EvidenceChain;
import com.nsure.common.exception.ConflictException;
import com.nsure.common.exception.InvalidFieldException;
import com.nsure.common.exception.NotFoundException;
import com.nsure.security.domain.AppUser;
import com.nsure.security.exception.NoAuthorizationException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * NS-03: the functional sign-offs a product release needs before activation, and who may give them.
 *
 * <p>Approving a release opens an immutable <em>revision</em>: the frozen manifest checksum, the maker and the
 * approver (by user id), and the functions the sign-off policy requires. Each required function decides once per
 * revision (a unique revision/function key), approve or reject, by a person who holds that function's permission and
 * is neither the maker, nor the approver, nor anyone who already signed another function of the same revision.
 * Activation re-checks all of it inside its transaction with the revision row locked and its lock version bumped.
 * A content change, a return to draft or a new approval closes the revision, so its sign-offs stop counting.
 *
 * <p>The policy (which functions, by product or domain) is configurable, but only through a versioned proposal that
 * someone other than the proposer approves. The separation rules above are not settings: no toggle, role or
 * permission turns them off.
 */
@Service
public class ReleaseSignOffControl {

    public static final List<String> FUNCTIONS = List.of("FINANCE", "LEGAL", "COMMERCIAL");
    public static final List<String> SCOPES = List.of("PRODUCT", "DOMAIN", "DEFAULT");
    static final String OPEN = "OPEN";
    static final String INVALIDATED = "INVALIDATED";
    static final String RELEASED = "RELEASED";
    static final String APPROVED = "APPROVED";
    static final String REJECTED = "REJECTED";

    private final JdbcTemplate jdbc;
    private final EvidenceChain audit;

    public ReleaseSignOffControl(JdbcTemplate jdbc, EvidenceChain audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    public record Policy(Long id, String scopeType, String scopeValue, int version, List<String> functions) {
    }

    public record Revision(long id, String configRef, int versionNo, String manifestChecksum, List<String> required,
            Long policyId, String maker, Long makerId, String approvedBy, Long approvedById, LocalDateTime approvedAt,
            String status, int lockVersion) {
    }

    public record Decision(String function, String decision, String signedBy, Long signedById,
            LocalDateTime signedAt, String note) {
    }

    /** A reason the release cannot move on, for the UI: a stable code and a sentence. */
    public record Blocker(String code, String function, String message) {
    }

    public record FunctionView(String function, String permission, boolean required, String decision,
            String signedBy, LocalDateTime signedAt, String note, List<String> eligibleUsers, List<String> roles,
            boolean youCanSign, String youCannotSignBecause) {
    }

    /**
     * The sign-off state of one configuration as the signed-in user sees it: what is required, what is given, what
     * is outstanding, who could still give it, and what this user may do now.
     */
    public record Status(String configRef, boolean enforced, Long revisionId, Integer revisionVersion,
            String revisionStatus, String manifestChecksum, boolean manifestMatches, String madeBy,
            String approvedBy, Policy policy, List<FunctionView> functions, List<String> outstanding,
            boolean complete, List<Blocker> blockers, List<String> allowedActions) {
    }

    // ── policy ───────────────────────────────────────────────────────────────────────────────────

    /** The active policy for a product: its own, else its domain's, else the default (all three if none). */
    @Transactional(readOnly = true)
    public Policy policyFor(String product, String domain) {
        for (String[] scope : new String[][] {{"PRODUCT", product}, {"DOMAIN", domain}, {"DEFAULT", "*"}}) {
            if (scope[1] == null || scope[1].isBlank()) {
                continue;
            }
            List<Policy> found = jdbc.query("select * from prod_signoff_policy where scope_type = ? and"
                    + " lower(scope_value) = lower(?) and status = 'ACTIVE' order by version_no desc",
                    (rs, n) -> policy(rs), scope[0], scope[1].trim());
            if (!found.isEmpty()) {
                return found.get(0);
            }
        }
        // Fails closed: with no policy at all, every function signs.
        return new Policy(null, "DEFAULT", "*", 0, FUNCTIONS);
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> policies(AppUser viewer) {
        viewer.validateHasAnyPermission("READ_PRODUCT", "READ_CONTROL", "MANAGE_SIGNOFF_POLICY",
                "APPROVE_SIGNOFF_POLICY");
        return jdbc.query("select * from prod_signoff_policy order by scope_type, scope_value, version_no desc",
                (rs, n) -> policyRow(rs, viewer));
    }

    /** {scopeType PRODUCT|DOMAIN|DEFAULT, scopeValue, functions [..], reason}: a change waiting for a second person. */
    @Transactional
    public Map<String, Object> propose(JsonNode body, AppUser actor) {
        actor.validateHasPermissionTo("MANAGE_SIGNOFF_POLICY");
        String scopeType = upper(text(body, "scopeType"));
        if (scopeType == null || !SCOPES.contains(scopeType)) {
            throw new InvalidFieldException("scopeType", "scopeType must be PRODUCT, DOMAIN or DEFAULT.");
        }
        String scopeValue = "DEFAULT".equals(scopeType) ? "*" : text(body, "scopeValue");
        if (scopeValue == null) {
            throw new InvalidFieldException("scopeValue", "Name the " + scopeType.toLowerCase(Locale.ROOT)
                    + " this requirement applies to.");
        }
        if (scopeValue.length() > 100) {
            throw new InvalidFieldException("scopeValue", "Keep the scope to 100 characters.");
        }
        List<String> functions = functions(body.get("functions"));
        String reason = text(body, "reason");
        if (reason == null) {
            throw new InvalidFieldException("reason", "Say why the sign-off requirement changes; it is kept with"
                    + " the change.");
        }
        if (reason.length() > 1000) {
            throw new InvalidFieldException("reason", "Keep the reason to 1000 characters.");
        }
        Integer pending = jdbc.queryForObject("select count(*) from prod_signoff_policy where scope_type = ? and"
                + " lower(scope_value) = lower(?) and status = 'PENDING'", Integer.class, scopeType, scopeValue);
        if (pending != null && pending > 0) {
            throw new ConflictException("A change to the " + label(scopeType, scopeValue) + " sign-off requirement"
                    + " is already waiting for approval. Approve or reject it first.");
        }
        List<Policy> active = jdbc.query("select * from prod_signoff_policy where scope_type = ? and"
                + " lower(scope_value) = lower(?) and status = 'ACTIVE'", (rs, n) -> policy(rs), scopeType,
                scopeValue);
        if (!active.isEmpty() && Set.copyOf(active.get(0).functions()).equals(Set.copyOf(functions))) {
            throw new IllegalArgumentException("Nothing to change: the " + label(scopeType, scopeValue)
                    + " requirement is already " + String.join(", ", functions) + ".");
        }
        Integer last = jdbc.queryForObject("select max(version_no) from prod_signoff_policy where scope_type = ? and"
                + " lower(scope_value) = lower(?)", Integer.class, scopeType, scopeValue);
        int version = last == null ? 1 : last + 1;
        LocalDateTime now = LocalDateTime.now();
        long id = insert("insert into prod_signoff_policy (scope_type, scope_value, version_no, required_functions,"
                + " status, reason, proposed_by, proposed_by_id, proposed_at, lock_version) values (?, ?, ?, ?,"
                + " 'PENDING', ?, ?, ?, ?, 0)", scopeType, scopeValue, version, String.join(",", functions), reason,
                actor.getUsername(), actor.getId(), Timestamp.valueOf(now));
        audit.record(actor.getUsername(), "Sign-off requirement proposed", "SignOffPolicy",
                label(scopeType, scopeValue) + " v" + version, String.join(", ", functions) + ". " + reason);
        return policyById(id, actor);
    }

    /** {approve, note}: by someone other than the proposer; a rejection needs a note. */
    @Transactional
    public Map<String, Object> decide(long id, boolean approve, String note, AppUser actor) {
        actor.validateHasPermissionTo("APPROVE_SIGNOFF_POLICY");
        List<Map<String, Object>> rows = jdbc.queryForList("select * from prod_signoff_policy where id = ? for update",
                id);
        if (rows.isEmpty()) {
            throw new NotFoundException("Sign-off requirement change " + id + " not found");
        }
        Map<String, Object> row = rows.get(0);
        String scopeType = String.valueOf(row.get("scope_type"));
        String scopeValue = String.valueOf(row.get("scope_value"));
        if (!"PENDING".equals(row.get("status"))) {
            throw new ConflictException("This change is already " + row.get("status") + ".");
        }
        if (same(asLong(row.get("proposed_by_id")), String.valueOf(row.get("proposed_by")), actor.getId(),
                actor.getUsername())
                || actor.getUsername().equalsIgnoreCase(String.valueOf(row.get("proposed_by")))) {
            throw new NoAuthorizationException("You proposed this change, so another person approves or rejects it"
                    + " (maker-checker).");
        }
        String why = note == null ? null : note.trim();
        if (!approve && (why == null || why.isEmpty())) {
            throw new InvalidFieldException("note", "Say why the change is rejected.");
        }
        if (why != null && why.length() > 1000) {
            throw new InvalidFieldException("note", "Keep the note to 1000 characters.");
        }
        LocalDateTime now = LocalDateTime.now();
        if (approve) {
            jdbc.update("update prod_signoff_policy set status = 'SUPERSEDED', lock_version = lock_version + 1 where"
                    + " scope_type = ? and lower(scope_value) = lower(?) and status = 'ACTIVE'", scopeType, scopeValue);
        }
        int changed = jdbc.update("update prod_signoff_policy set status = ?, decided_by = ?, decided_by_id = ?,"
                + " decided_at = ?, decision_note = ?, lock_version = lock_version + 1 where id = ? and lock_version = ?",
                approve ? "ACTIVE" : "REJECTED", actor.getUsername(), actor.getId(), Timestamp.valueOf(now), why, id,
                ((Number) row.get("lock_version")).intValue());
        if (changed != 1) {
            throw new ConflictException("Someone else changed this request at the same time. Reload it.");
        }
        audit.record(actor.getUsername(), approve ? "Sign-off requirement approved" : "Sign-off requirement rejected",
                "SignOffPolicy", label(scopeType, scopeValue) + " v" + row.get("version_no"),
                row.get("required_functions") + (why == null ? "" : ". " + why));
        return policyById(id, actor);
    }

    // ── revisions ────────────────────────────────────────────────────────────────────────────────

    /**
     * The approval of {@code row} (already moved to Approved, with its frozen manifest) opens a new revision; any
     * revision still open for the configuration is closed first.
     */
    @Transactional
    public Revision openRevision(ProductConfiguration row, String product, String maker, AppUser approver) {
        LocalDateTime now = LocalDateTime.now();
        close(row.getRef(), "Superseded by the approval of v" + row.getVersionNo(), approver.getUsername());
        Policy policy = policyFor(product, row.getDomain());
        long id = insert("insert into prod_release_revision (config_ref, version_no, manifest_checksum,"
                + " required_functions, policy_id, maker_username, maker_id, approved_by, approved_by_id, approved_at,"
                + " status, lock_version) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'OPEN', 0)", row.getRef(),
                row.getVersionNo(), row.getManifestChecksum(), String.join(",", policy.functions()), policy.id(),
                maker, userId(maker), approver.getUsername(), approver.getId(), Timestamp.valueOf(now));
        audit.record(approver.getUsername(), "Release revision opened", "ProductConfiguration", row.getRef(),
                "revision " + id + ", v" + row.getVersionNo() + ", manifest " + row.getManifestChecksum()
                        + "; sign-offs required: " + String.join(", ", policy.functions()) + " ("
                        + label(policy.scopeType(), policy.scopeValue()) + " v" + policy.version() + ")");
        return revision(id, false);
    }

    /** A material change or a return to draft: the open revision and its sign-offs no longer count. */
    @Transactional
    public void invalidate(String configRef, String reason, String actor) {
        if (close(configRef, reason, actor) > 0) {
            audit.record(actor, "Release sign-offs invalidated", "ProductConfiguration", configRef, reason);
        }
    }

    /**
     * Records one function's decision on the open revision. {@code currentChecksum} is the manifest as it stands now:
     * a release that changed since approval cannot be signed off.
     */
    @Transactional
    public void signOff(ProductConfiguration row, AppUser actor, String function, String decision, String note,
            String currentChecksum, String maker, String product) {
        String fn = upper(function);
        if (fn == null || !FUNCTIONS.contains(fn)) {
            throw new InvalidFieldException("function", "function must be FINANCE, LEGAL or COMMERCIAL.");
        }
        String dec = decision == null ? APPROVED : upper(decision);
        if (!APPROVED.equals(dec) && !REJECTED.equals(dec)) {
            throw new InvalidFieldException("decision", "decision must be APPROVED or REJECTED.");
        }
        actor.validateHasPermissionTo("SIGN_OFF_" + fn);
        Revision rev = lockedOpenRevision(row);
        if (rev == null) {
            throw new ConflictException(row.getRef() + " has no approved revision to sign off. Approve it first.");
        }
        if (!rev.manifestChecksum().equals(currentChecksum)) {
            throw new ConflictException("Something in " + row.getRef() + " changed since " + rev.approvedBy()
                    + " approved it. Sign-offs are given against the release as approved: return it to draft and"
                    + " approve it again.");
        }
        List<String> required = required(rev, product, row.getDomain());
        if (!required.contains(fn)) {
            throw new InvalidFieldException("function", title(fn) + " sign-off is not required for " + row.getRef()
                    + " (it needs " + titles(required) + ").");
        }
        List<Decision> decisions = decisions(rev.id());
        String refused = separation(rev, actor.getId(), actor.getUsername(), maker, decisions, fn);
        if (refused != null) {
            throw new NoAuthorizationException(refused);
        }
        for (Decision d : decisions) {
            if (d.function().equals(fn)) {
                throw new ConflictException(title(fn) + " has already " + (APPROVED.equals(d.decision())
                        ? "signed off" : "rejected") + " this revision of " + row.getRef() + " (" + d.signedBy()
                        + "). A decision is final for the revision.");
            }
        }
        String why = note == null ? null : note.trim();
        if (REJECTED.equals(dec) && (why == null || why.isEmpty())) {
            throw new InvalidFieldException("note", "Say why " + title(fn) + " rejects the release.");
        }
        if (why != null && why.length() > 500) {
            throw new InvalidFieldException("note", "Keep the note to 500 characters.");
        }
        try {
            jdbc.update("insert into prod_release_signoff (config_ref, version_no, function_code, manifest_checksum,"
                    + " note, signed_by, signed_by_id, signed_at, decision, revision_id) values (?, ?, ?, ?, ?, ?, ?, ?,"
                    + " ?, ?)", row.getRef(), rev.versionNo(), fn, rev.manifestChecksum(), why, actor.getUsername(),
                    actor.getId(), Timestamp.valueOf(LocalDateTime.now()), dec, rev.id());
        } catch (DuplicateKeyException ex) {
            throw new ConflictException(title(fn) + " has already decided this revision of " + row.getRef() + ".");
        }
        bump(rev);
        audit.record(actor.getUsername(), title(fn) + (APPROVED.equals(dec) ? " sign-off given" : " sign-off rejected"),
                "ProductConfiguration", row.getRef(), "revision " + rev.id() + ", v" + rev.versionNo() + ", manifest "
                        + rev.manifestChecksum() + (why == null ? "" : ": " + why));
    }

    /**
     * Activation: inside the caller's transaction, with the revision locked, every required function has approved
     * this manifest, each by a different eligible person, and the activator gave none of them. The revision is then
     * closed as released.
     */
    @Transactional
    public void requireReleasable(ProductConfiguration row, AppUser actor, String currentChecksum, String maker,
            String product) {
        Revision rev = lockedOpenRevision(row);
        if (rev == null) {
            throw new IllegalArgumentException(row.getRef() + " has no approved revision with sign-offs. Approve it,"
                    + " then collect the " + titles(required(null, product, row.getDomain())).toLowerCase(Locale.ROOT)
                    + " sign-off(s).");
        }
        if (!rev.manifestChecksum().equals(currentChecksum)) {
            throw new IllegalArgumentException("Something in " + row.getRef() + " changed since its sign-offs."
                    + " Return it to draft and approve it again.");
        }
        List<String> required = required(rev, product, row.getDomain());
        List<Decision> decisions = decisions(rev.id());
        for (Decision d : decisions) {
            if (REJECTED.equals(d.decision()) && required.contains(d.function())) {
                throw new IllegalArgumentException(title(d.function()) + " rejected " + row.getRef() + " ("
                        + d.signedBy() + ": " + d.note() + "). Return it to draft and approve a corrected release.");
            }
        }
        List<String> missing = new ArrayList<>(required);
        decisions.stream().filter(d -> APPROVED.equals(d.decision())).forEach(d -> missing.remove(d.function()));
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException(row.getRef() + " needs the " + String.join(", ", missing)
                    .toLowerCase(Locale.ROOT) + " sign-off(s) of the approved release before it is activated, each by"
                    + " a different person who did not make or approve it.");
        }
        // Defence in depth: the rules held when each was given; re-check them all now.
        Set<String> signers = new LinkedHashSet<>();
        for (Decision d : decisions) {
            if (!required.contains(d.function())) {
                continue;
            }
            String key = d.signedById() == null ? "u:" + d.signedBy().toLowerCase(Locale.ROOT) : "#" + d.signedById();
            if (!signers.add(key) || same(d.signedById(), d.signedBy(), rev.approvedById(), rev.approvedBy())
                    || same(d.signedById(), d.signedBy(), rev.makerId(), rev.maker())
                    || (maker != null && d.signedBy().equalsIgnoreCase(maker))) {
                throw new IllegalArgumentException("The sign-offs of " + row.getRef() + " are not independent ("
                        + title(d.function()) + " by " + d.signedBy() + "). Return it to draft and approve it again.");
            }
            if (same(d.signedById(), d.signedBy(), actor.getId(), actor.getUsername())) {
                throw new NoAuthorizationException("You gave the " + title(d.function()) + " sign-off of "
                        + row.getRef() + ", so another person activates it.");
            }
        }
        bump(rev);
        jdbc.update("update prod_release_revision set status = 'RELEASED', closed_by = ?, closed_at = ?, closed_reason ="
                + " 'Activated' where id = ?", actor.getUsername(), Timestamp.valueOf(LocalDateTime.now()), rev.id());
        audit.record(actor.getUsername(), "Release sign-offs verified", "ProductConfiguration", row.getRef(),
                "revision " + rev.id() + ": " + decisions.stream().filter(d -> required.contains(d.function()))
                        .map(d -> title(d.function()) + " by " + d.signedBy()).reduce((a, b) -> a + ", " + b)
                        .orElse("none"));
    }

    /** For the scheduled promotion job: the release went through {@link #requireReleasable} for this manifest. */
    @Transactional(readOnly = true)
    public boolean isReleased(String configRef, String manifestChecksum) {
        Integer n = jdbc.queryForObject("select count(*) from prod_release_revision where config_ref = ? and"
                + " manifest_checksum = ? and status = 'RELEASED'", Integer.class, configRef, manifestChecksum);
        return n != null && n > 0;
    }

    /** What {@code viewer} sees for the configuration; {@code viewer} may be null (no per-user actions). */
    @Transactional(readOnly = true)
    public Status status(ProductConfiguration row, AppUser viewer, String currentChecksum, String maker,
            String product, boolean enforced) {
        Revision rev = openRevision(row.getRef());
        List<Revision> latestReleased = rev != null ? List.of() : jdbc.query("select * from prod_release_revision"
                + " where config_ref = ? and status = 'RELEASED' and manifest_checksum = ? order by id desc",
                (rs, n) -> revision(rs), row.getRef(), row.getManifestChecksum() == null ? "" : row.getManifestChecksum());
        Revision shown = rev != null ? rev : latestReleased.isEmpty() ? null : latestReleased.get(0);
        Policy policy = policyFor(product, row.getDomain());
        List<String> required = required(shown, product, row.getDomain());
        List<Decision> decisions = shown == null ? List.of() : decisions(shown.id());
        boolean matches = shown != null && shown.manifestChecksum().equals(currentChecksum);
        boolean approved = ProductRelease.APPROVED.equals(row.getStatus());
        boolean released = shown != null && RELEASED.equals(shown.status());
        List<Blocker> blockers = new ArrayList<>();
        if (!approved && !released) {
            blockers.add(new Blocker("NOT_APPROVED", null, "Sign-offs are given once the release is approved."));
        } else if (approved && rev == null) {
            blockers.add(new Blocker("NO_REVISION", null, "No open approval to sign off: approve the release again."));
        } else if (approved && !matches) {
            blockers.add(new Blocker("MANIFEST_CHANGED", null, "Something changed since approval: return it to draft"
                    + " and approve it again; the sign-offs no longer apply."));
        }
        List<FunctionView> views = new ArrayList<>();
        List<String> outstanding = new ArrayList<>();
        List<String> allowed = new ArrayList<>();
        for (String fn : FUNCTIONS) {
            boolean isRequired = required.contains(fn);
            Decision d = decisions.stream().filter(x -> x.function().equals(fn)).findFirst().orElse(null);
            if (isRequired && d == null) {
                outstanding.add(fn);
                if (approved) {
                    blockers.add(new Blocker("MISSING_SIGNOFF", fn, title(fn) + " has not signed off yet."));
                }
            } else if (isRequired && REJECTED.equals(d.decision())) {
                blockers.add(new Blocker("REJECTED", fn, title(fn) + " rejected the release (" + d.signedBy() + ": "
                        + d.note() + "). Return it to draft."));
            }
            List<Holder> holders = holders("SIGN_OFF_" + fn);
            List<String> eligible = new ArrayList<>();
            Set<String> roles = new LinkedHashSet<>();
            for (Holder h : holders) {
                roles.add(h.role());
                if (shown == null || separation(shown, h.id(), h.username(), maker, decisions, fn) == null) {
                    if (!eligible.contains(h.username())) {
                        eligible.add(h.username());
                    }
                }
            }
            String cannot = null;
            boolean canSign = false;
            if (viewer != null && isRequired && d == null) {
                if (!viewer.hasPermissionTo("SIGN_OFF_" + fn)) {
                    cannot = "Needs the " + title(fn) + " sign-off permission (role: " + (roles.isEmpty() ? "none yet"
                            : String.join(", ", roles)) + ").";
                } else if (rev == null || !approved) {
                    cannot = "Nothing to sign off yet: the release is not approved.";
                } else if (!matches) {
                    cannot = "The release changed since approval.";
                } else {
                    cannot = separation(rev, viewer.getId(), viewer.getUsername(), maker, decisions, fn);
                    canSign = cannot == null;
                }
            }
            if (canSign) {
                allowed.add("SIGN_OFF_" + fn);
            }
            views.add(new FunctionView(fn, "SIGN_OFF_" + fn, isRequired, d == null ? null : d.decision(),
                    d == null ? null : d.signedBy(), d == null ? null : d.signedAt(), d == null ? null : d.note(),
                    isRequired && d == null ? eligible : List.of(), List.copyOf(roles), canSign, cannot));
        }
        boolean complete = !enforced || released || approved && rev != null && matches && blockers.isEmpty();
        if (approved && complete && viewer != null && viewer.hasPermissionTo("ACTIVATE_PRODUCT")
                && !(maker != null && maker.equalsIgnoreCase(viewer.getUsername()))
                && decisions.stream().noneMatch(d -> same(d.signedById(), d.signedBy(), viewer.getId(),
                        viewer.getUsername()))) {
            allowed.add("ACTIVATE");
        }
        if (!enforced) {
            blockers.clear();
        }
        return new Status(row.getRef(), enforced, shown == null ? null : shown.id(),
                shown == null ? null : shown.versionNo(), shown == null ? null : shown.status(),
                shown == null ? null : shown.manifestChecksum(), matches, maker,
                shown == null ? row.getApprovedBy() : shown.approvedBy(), policy, views, outstanding, complete,
                blockers, allowed);
    }

    // ── internals ────────────────────────────────────────────────────────────────────────────────

    /** Why this person cannot give {@code function}'s decision on the revision, or null when they can. */
    private static String separation(Revision rev, Long userId, String username, String maker,
            List<Decision> decisions, String function) {
        if (same(userId, username, rev.makerId(), rev.maker())
                || (maker != null && maker.equalsIgnoreCase(username))) {
            return "You made " + rev.configRef() + ", so another person signs it off.";
        }
        if (same(userId, username, rev.approvedById(), rev.approvedBy())) {
            return "You approved " + rev.configRef() + ", so you cannot also sign it off (independent sign-off).";
        }
        for (Decision d : decisions) {
            if (!d.function().equals(function) && same(userId, username, d.signedById(), d.signedBy())) {
                return "You already gave the " + title(d.function()) + " sign-off of this revision; each function is"
                        + " signed by a different person.";
            }
        }
        return null;
    }

    /** The same person: by user id when both are known, else by username. */
    private static boolean same(Long aId, String aName, Long bId, String bName) {
        if (aId != null && bId != null) {
            return aId.equals(bId);
        }
        return aName != null && bName != null && aName.equalsIgnoreCase(bName);
    }

    /** The revision's own requirement and today's policy together: tightening applies at once, loosening does not. */
    private List<String> required(Revision rev, String product, String domain) {
        Set<String> needed = new LinkedHashSet<>(policyFor(product, domain).functions());
        if (rev != null) {
            needed.addAll(rev.required());
        }
        return FUNCTIONS.stream().filter(needed::contains).toList();
    }

    private Revision openRevision(String configRef) {
        List<Revision> open = jdbc.query("select * from prod_release_revision where config_ref = ? and status = 'OPEN'"
                + " order by id desc", (rs, n) -> revision(rs), configRef);
        return open.isEmpty() ? null : open.get(0);
    }

    /** The open revision for this approved version and manifest, locked for the rest of the transaction. */
    private Revision lockedOpenRevision(ProductConfiguration row) {
        Revision open = openRevision(row.getRef());
        if (open == null) {
            return null;
        }
        Revision locked = revision(open.id(), true);
        if (!OPEN.equals(locked.status()) || locked.versionNo() != row.getVersionNo()
                || !locked.manifestChecksum().equals(row.getManifestChecksum())) {
            return null;
        }
        return locked;
    }

    private Revision revision(long id, boolean forUpdate) {
        return jdbc.queryForObject("select * from prod_release_revision where id = ?" + (forUpdate ? " for update" : ""),
                (rs, n) -> revision(rs), id);
    }

    private void bump(Revision rev) {
        int changed = jdbc.update("update prod_release_revision set lock_version = lock_version + 1 where id = ? and"
                + " lock_version = ? and status = 'OPEN'", rev.id(), rev.lockVersion());
        if (changed != 1) {
            throw new ConflictException("Someone else changed the sign-offs of " + rev.configRef()
                    + " at the same time. Reload and try again.");
        }
    }

    private int close(String configRef, String reason, String actor) {
        return jdbc.update("update prod_release_revision set status = 'INVALIDATED', closed_by = ?, closed_at = ?,"
                + " closed_reason = ?, lock_version = lock_version + 1 where config_ref = ? and status = 'OPEN'",
                actor, Timestamp.valueOf(LocalDateTime.now()), clip(reason, 500), configRef);
    }

    private List<Decision> decisions(long revisionId) {
        return jdbc.query("select * from prod_release_signoff where revision_id = ? order by id", (rs, n) ->
                new Decision(rs.getString("function_code"), rs.getString("decision"), rs.getString("signed_by"),
                        rs.getObject("signed_by_id", Long.class), time(rs, "signed_at"), rs.getString("note")),
                revisionId);
    }

    private record Holder(long id, String username, String role) {
    }

    /** Every enabled user holding the code through an enabled role, with that role. */
    private List<Holder> holders(String code) {
        return jdbc.query("select distinct u.id, u.username, r.name from app_user u join app_user_role ur on"
                + " ur.user_id = u.id join app_role r on r.id = ur.role_id join app_role_permission rp on rp.role_id ="
                + " r.id join app_permission p on p.id = rp.permission_id where p.code = ? and u.enabled = TRUE and"
                + " (r.disabled is null or r.disabled = FALSE) order by u.username", (rs, n) -> new Holder(rs.getLong(1),
                        rs.getString(2), rs.getString(3)), code);
    }

    private Long userId(String username) {
        if (username == null) {
            return null;
        }
        List<Long> ids = jdbc.queryForList("select id from app_user where lower(username) = lower(?)", Long.class,
                username);
        return ids.isEmpty() ? null : ids.get(0);
    }

    private long insert(String sql, Object... args) {
        KeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(sql, new String[] {"id"});
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            return ps;
        }, keys);
        Number key = keys.getKeys() != null && keys.getKeys().get("id") != null ? (Number) keys.getKeys().get("id")
                : keys.getKeys() != null && keys.getKeys().get("ID") != null ? (Number) keys.getKeys().get("ID")
                : keys.getKey();
        return key.longValue();
    }

    private Map<String, Object> policyById(long id, AppUser viewer) {
        return jdbc.queryForObject("select * from prod_signoff_policy where id = ?", (rs, n) -> policyRow(rs, viewer),
                id);
    }

    private static Map<String, Object> policyRow(ResultSet rs, AppUser viewer) throws SQLException {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", rs.getLong("id"));
        row.put("scopeType", rs.getString("scope_type"));
        row.put("scopeValue", rs.getString("scope_value"));
        row.put("version", rs.getInt("version_no"));
        row.put("functions", split(rs.getString("required_functions")));
        row.put("status", rs.getString("status"));
        row.put("reason", rs.getString("reason"));
        row.put("proposedBy", rs.getString("proposed_by"));
        row.put("proposedAt", time(rs, "proposed_at"));
        row.put("decidedBy", rs.getString("decided_by"));
        row.put("decidedAt", time(rs, "decided_at"));
        row.put("decisionNote", rs.getString("decision_note"));
        boolean pending = "PENDING".equals(rs.getString("status"));
        Long proposer = rs.getObject("proposed_by_id", Long.class);
        boolean own = same(viewer.getId(), viewer.getUsername(), proposer, rs.getString("proposed_by"));
        row.put("youCanDecide", pending && !own && viewer.hasPermissionTo("APPROVE_SIGNOFF_POLICY"));
        return row;
    }

    private static Policy policy(ResultSet rs) throws SQLException {
        return new Policy(rs.getLong("id"), rs.getString("scope_type"), rs.getString("scope_value"),
                rs.getInt("version_no"), split(rs.getString("required_functions")));
    }

    private static Revision revision(ResultSet rs) throws SQLException {
        return new Revision(rs.getLong("id"), rs.getString("config_ref"), rs.getInt("version_no"),
                rs.getString("manifest_checksum"), split(rs.getString("required_functions")),
                rs.getObject("policy_id", Long.class), rs.getString("maker_username"),
                rs.getObject("maker_id", Long.class), rs.getString("approved_by"),
                rs.getObject("approved_by_id", Long.class), time(rs, "approved_at"), rs.getString("status"),
                rs.getInt("lock_version"));
    }

    private static List<String> functions(JsonNode node) {
        List<String> raw = new ArrayList<>();
        if (node != null && node.isArray()) {
            node.forEach(n -> raw.add(n.asText()));
        } else if (node != null && node.isTextual()) {
            raw.addAll(Arrays.asList(node.asText().split(",")));
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String f : raw) {
            String fn = upper(f);
            if (fn == null) {
                continue;
            }
            if (!FUNCTIONS.contains(fn)) {
                throw new InvalidFieldException("functions", fn + " is not a sign-off function (FINANCE, LEGAL or"
                        + " COMMERCIAL).");
            }
            seen.add(fn);
        }
        if (seen.isEmpty()) {
            throw new InvalidFieldException("functions", "At least one function must sign off a release.");
        }
        return FUNCTIONS.stream().filter(seen::contains).toList();
    }

    private static List<String> split(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        return Arrays.stream(csv.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    private static LocalDateTime time(ResultSet rs, String column) throws SQLException {
        Timestamp t = rs.getTimestamp(column);
        return t == null ? null : t.toLocalDateTime();
    }

    private static Long asLong(Object value) {
        return value == null ? null : ((Number) value).longValue();
    }

    private static String text(JsonNode body, String field) {
        if (body == null || !body.hasNonNull(field)) {
            return null;
        }
        String v = body.get(field).asText().trim();
        return v.isEmpty() ? null : v;
    }

    private static String upper(String value) {
        return value == null || value.isBlank() ? null : value.trim().toUpperCase(Locale.ROOT);
    }

    static String title(String function) {
        return function.charAt(0) + function.substring(1).toLowerCase(Locale.ROOT);
    }

    private static String titles(List<String> functions) {
        return String.join(", ", functions.stream().map(ReleaseSignOffControl::title).toList());
    }

    private static String label(String scopeType, String scopeValue) {
        return "DEFAULT".equals(scopeType) ? "default" : scopeType.toLowerCase(Locale.ROOT) + " " + scopeValue;
    }

    private static String clip(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
