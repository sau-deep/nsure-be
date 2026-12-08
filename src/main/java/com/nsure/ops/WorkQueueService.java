package com.nsure.ops;

import com.nsure.audit.evidence.EvidenceChain;
import com.nsure.common.exception.ConflictException;
import com.nsure.common.exception.NotFoundException;
import com.nsure.integration.Events;
import com.nsure.integration.Outbox;
import com.nsure.security.domain.AppUser;
import com.nsure.security.domain.PermissionCatalog;
import com.nsure.security.exception.NoAuthorizationException;
import com.nsure.security.repository.AppUserRepository;
import com.nsure.security.service.PlatformSecurityContext;
import com.nsure.servicedesk.ServiceDeskService;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The work queue (Nsure Life SH10, NS-SH10-002): every open piece of work across the modules, each with its team,
 * priority, age, working-hours due time, owner, linked contract and next action.
 *
 * <ul>
 *   <li>Each user sees the work their permissions let them act on (D-24): the codes the module's own endpoint checks
 *       for that step, and never an approval they made themselves (every module refuses self-approval). A holder of
 *       {@value #ASSIGN_PERMISSION} (a supervisor) sees everything, to hand it out.</li>
 *   <li>Ownership is taken atomically and only by someone who may act on the item; an unknown key is refused. A
 *       supervisor assigns work to someone else who may act on it. {@link WorkOwnershipGuard} makes the module's own
 *       actions respect the owner.</li>
 *   <li>Items are views over domain status: closing or releasing a queue item never changes a record's status.</li>
 *   <li>TaskAssigned is published when work is taken or assigned, SlaBreached once when open work passes its due
 *       time (spec SH10 events).</li>
 * </ul>
 */
@Service
public class WorkQueueService {

    /** Assign work to someone else, and see every team's work (a supervisor). */
    public static final String ASSIGN_PERMISSION = "ASSIGN_WORK";

    private static final List<String> PRIORITIES = List.of("HIGH", "NORMAL", "LOW");

    /**
     * Work that is a decision on someone else's request (a second person approves): together they are the one
     * approval screen across the modules (SH10 workspace).
     */
    private static final Set<String> APPROVALS = Set.of("ENDORSEMENT", "BENEFIT", "CARE_CASH", "SCHEME_EVENT",
            "GROUP_QUOTE", "CLAIM_DECISION", "MANUAL_JOURNAL", "TREATY", "TEMPLATE", "ACCESS_APPROVAL", "PARTY_MERGE",
            "CONTACT_CHANGE");

    /**
     * One kind of open work: the workflow definition it follows, the page that handles it, the query that finds it
     * (columns ref, subject, detail, opened, status, and optionally contract_ref, maker, item_priority, module_owner,
     * module_due), who may act on an item and what comes next.
     *
     * @param ownedInModule ownership lives in the module itself (service desk cases), not in the queue
     */
    private record Source(String workflow, String page, String sql, Function<Map<String, Object>, List<String>> actors,
            Function<Map<String, Object>, String> nextAction, boolean ownedInModule) {
    }

    private static Source source(String workflow, String page, String sql, List<String> actors,
            Map<String, String> next) {
        return new Source(workflow, page, sql, item -> actors, item -> next.getOrDefault(status(item), "Act on it"),
                false);
    }

    private static final List<Source> SOURCES = List.of(
            source("UNDERWRITING", "underwriting", "select record_ref as ref, customer_name as subject, product as"
                    + " detail, created_at as opened, status, application_ref as contract_ref from uw_case where status"
                    + " in ('REFERRED', 'EVIDENCE_PENDING')", List.of("UNDERWRITE_APPLICATION"),
                    Map.of("REFERRED", "Decide within authority", "EVIDENCE_PENDING", "Chase or record the evidence")),
            new Source("ENDORSEMENT", "servicing", "select record_ref as ref, policy_ref as subject, endorsement_type as"
                    + " detail, requested_at as opened, status, policy_ref as contract_ref, requested_by as maker from"
                    + " pol_endorsement where status in ('PENDING_APPROVAL', 'REFERRED_UNDERWRITING', 'IMPACT_REVIEW')",
                    item -> "REFERRED_UNDERWRITING".equals(status(item)) ? List.of("UNDERWRITE_APPLICATION")
                            : List.of("APPROVE_ENDORSEMENT"),
                    item -> switch (status(item)) {
                        case "REFERRED_UNDERWRITING" -> "Underwriting decides the change";
                        case "IMPACT_REVIEW" -> "Review the impact, then approve or reject";
                        default -> "Approve or reject the change";
                    }, false),
            source("BENEFIT", "servicing", "select record_ref as ref, policy_ref as subject, benefit_type as detail,"
                    + " created_at as opened, status, policy_ref as contract_ref from pol_benefit_event where status ="
                    + " 'DUE'", List.of("APPROVE_BENEFIT"),
                    Map.of("DUE", "Confirm the policy was in force, then approve or decline")),
            source("CARE_CASH", "care-cash", "select record_ref as ref, life_name as subject, event_type as detail,"
                    + " created_at as opened, status, policy_ref as contract_ref, created_by as maker from cc_event"
                    + " where status = 'ASSESSED'", List.of("APPROVE_CLAIM"),
                    Map.of("ASSESSED", "Check the benefit trace, then approve or decline")),
            source("SCHEME_EVENT", "scheme-lifecycle", "select record_ref as ref, scheme_ref as subject, event_type as"
                    + " detail, requested_at as opened, status, scheme_ref as contract_ref, requested_by as maker from"
                    + " grp_scheme_event where status = 'PENDING'", List.of("UNDERWRITE_MEMBER"),
                    Map.of("PENDING", "Review the impact and decide")),
            // GL03 workspace: a group member whose cover above the free-cover limit waits for an underwriting decision.
            source("GROUP_MEMBER_UW", "schemes", "select concat('MEM-', m.id) as ref,"
                    + " concat(m.first_name, concat(' ', m.last_name)) as subject, m.member_key as detail,"
                    + " m.updated_at as opened, m.member_status as status, s.record_ref as contract_ref from grp_member m"
                    + " join ins_scheme s on s.id = m.scheme_id where m.member_status = 'UNDERWRITING_PENDING'",
                    List.of("UNDERWRITE_MEMBER"),
                    Map.of("UNDERWRITING_PENDING", "Decide the cover above the free-cover limit")),
            // AT-SH09B-03: a reply from an unverified sender is an identity-verification task before anyone answers it.
            source("SENDER_VERIFICATION", "communications", "select concat('INB-', id) as ref,"
                    + " sender as subject, channel as detail, received_at as opened, verification_status as status"
                    + " from com_inbound where verification_status = 'REQUIRED'", List.of("MANAGE_COMMUNICATION"),
                    Map.of("REQUIRED", "Verify the sender, then link the reply to the customer")),
            // SH01: KYC reviews ready to decide (evidence sent or screening run), screening hits for authorised review
            // by someone other than who screened, verifications due for periodic review, merges for a data steward
            // and verified contact changes for a second person.
            source("KYC_REVIEW", "customers", "select c.record_ref as ref, c.name as subject,"
                    + " coalesce(k.screening_status, 'NOT_SCREENED') as detail, coalesce((select max(d.uploaded_at) from"
                    + " pty_identity_document d where d.customer_ref = c.record_ref), k.screened_at) as opened,"
                    + " c.kyc_status as status, c.record_ref as contract_ref, c.onboarded_by as maker from ins_customer c"
                    + " left join pty_kyc k on k.customer_ref = c.record_ref where c.kyc_status = 'PENDING' and (k.screening_status is null or"
                    + " k.screening_status not in ('HIT', 'HIT_CONFIRMED')) and (k.id is not null or exists (select 1"
                    + " from pty_identity_document d2 where d2.customer_ref = c.record_ref))", List.of("KYC_CUSTOMER"),
                    Map.of("PENDING", "Check the evidence and screening, then verify or reject")),
            source("SCREENING_HIT", "customers", "select k.customer_ref as ref, c.name as subject, k.screening_detail as"
                    + " detail, k.screened_at as opened, k.screening_status as status, k.customer_ref as contract_ref,"
                    + " k.screened_by as maker from pty_kyc k join ins_customer c on c.record_ref = k.customer_ref"
                    + " where k.screening_status = 'HIT'", List.of("EDD_CUSTOMER"),
                    Map.of("HIT", "Clear a false match or confirm it, with a reason")),
            source("KYC_RENEWAL", "customers", "select k.customer_ref as ref, c.name as subject, k.expires_on as detail,"
                    + " k.review_due_at as opened, c.kyc_status as status, k.customer_ref as contract_ref from pty_kyc k"
                    + " join ins_customer c on c.record_ref = k.customer_ref where c.kyc_status = 'VERIFIED' and"
                    + " k.review_due_at <= CURRENT_TIMESTAMP", List.of("KYC_CUSTOMER"),
                    Map.of("VERIFIED", "Collect current evidence, screen again and re-verify before expiry")),
            source("PARTY_MERGE", "customers", "select record_ref as ref, concat(merged_ref, concat(' into ',"
                    + " surviving_ref)) as subject, match_detail as detail, requested_at as opened, status,"
                    + " surviving_ref as contract_ref, requested_by as maker from pty_merge_request where status ="
                    + " 'PENDING'", List.of("APPROVE_PARTY_MERGE"),
                    Map.of("PENDING", "Compare both records, then approve or reject the merge")),
            source("CONTACT_CHANGE", "customers", "select record_ref as ref, customer_ref as subject, field as detail,"
                    + " verified_at as opened, status, customer_ref as contract_ref, requested_by as maker from"
                    + " pty_contact_change where status = 'AWAITING_APPROVAL'", List.of("KYC_CUSTOMER"),
                    Map.of("AWAITING_APPROVAL", "Approve or reject the verified contact change")),
            source("GROUP_QUOTE", "scheme-lifecycle", "select record_ref as ref, sponsor_name as subject, benefits as"
                    + " detail, created_at as opened, status, scheme_ref as contract_ref from grp_quote where status ="
                    + " 'SUBMITTED'", List.of("MANAGE_SCHEME", "UNDERWRITE_MEMBER"),
                    Map.of("SUBMITTED", "Check the census and rate, then approve or decline")),
            new Source("PORTAL_REQUEST", "work-queue", "select record_ref as ref, created_by as subject, request_type as"
                    + " detail, created_at as opened, status, scope_ref as contract_ref, portal_type from portal_request"
                    + " where status = 'OPEN'",
                    // The module that owns the partner actions it: distribution, group administration or credit life.
                    item -> switch (String.valueOf(item.get("portalType"))) {
                        case "AGENT" -> List.of("MANAGE_DISTRIBUTION");
                        case "EMPLOYER" -> List.of("MANAGE_SCHEME");
                        default -> List.of("MANAGE_CREDIT");
                    },
                    item -> "Action it in the owning module, then close it with a note", false),
            source("CLAIM", "claims", "select record_ref as ref, customer_name as subject, product as detail, lodged_at"
                    + " as opened, status, policy_ref as contract_ref from ins_claim where status in ('Notified', 'Initiated', 'Evidence Pending',"
                    + " 'Under Review')", List.of("ASSESS_CLAIM", "REJECT_CLAIM"),
                    Map.of("Notified", "Confirm and register the notification", "Initiated", "Run the checks and assess",
                            "Under Review", "Complete the assessment",
                            "Evidence Pending", "Chase the requested evidence")),
            source("CLAIM_DECISION", "claims", "select record_ref as ref, customer_name as subject, product as detail,"
                    + " lodged_at as opened, status, policy_ref as contract_ref, recommended_by as maker from ins_claim"
                    + " where status = 'Recommended'", List.of("APPROVE_CLAIM", "REJECT_CLAIM"),
                    Map.of("Recommended", "Approve or reject the recommendation")),
            source("CLAIM_PAYOUT", "claims", "select record_ref as ref, customer_name as subject, product as detail,"
                    + " lodged_at as opened, status, policy_ref as contract_ref from ins_claim where status in"
                    + " ('Approved', 'Payout Sent', 'Payout Failed')", List.of("SETTLE_CLAIM"),
                    // NS-SH10-006: a failed payout stays here as retryable work, never as a completed claim.
                    Map.of("Approved", "Send the payout", "Payout Sent", "Confirm the payout or record that it failed",
                            "Payout Failed", "Retry the failed payout")),
            new Source("SERVICE_REQUEST", "service-desk", serviceCases("SERVICE_REQUEST"),
                    item -> List.of("MANAGE_SERVICE_CASE"), WorkQueueService::serviceCaseNext, true),
            new Source("COMPLAINT", "service-desk", serviceCases("COMPLAINT"),
                    item -> List.of("MANAGE_SERVICE_CASE"), WorkQueueService::serviceCaseNext, true),
            source("MANUAL_JOURNAL", "finance", "select record_ref as ref, description as subject, amount as detail,"
                    + " made_at as opened, status, made_by as maker from fin_manual_journal where status = 'PENDING'",
                    List.of("APPROVE_JOURNAL"), Map.of("PENDING", "Approve or reject the journal")),
            source("TREATY", "reinsurance", "select record_ref as ref, name as subject, reinsurer as detail, created_at"
                    + " as opened, status, created_by as maker from ri_treaty where status = 'DRAFT'",
                    List.of("APPROVE_TREATY"), Map.of("DRAFT", "Approve the treaty")),
            // NS-SH07-006: recoveries still due from the reinsurer, disputed, or with a write-off waiting for approval.
            source("RI_RECOVERY", "reinsurance", "select record_ref as ref, claim_ref as subject, status as detail,"
                    + " created_at as opened, status, write_off_requested_by as maker from ri_recovery"
                    + " where status in ('EXPECTED', 'DISPUTED', 'WRITE_OFF_PENDING')",
                    List.of("MANAGE_REINSURANCE", "APPROVE_TREATY"), Map.of("EXPECTED", "Record the reinsurer's payment",
                            "DISPUTED", "Resolve the dispute", "WRITE_OFF_PENDING", "Approve or reject the write-off")),
            source("TEMPLATE", "communications", "select id as ref, code as subject, channel as detail, created_at as"
                    + " opened, status, created_by as maker from com_template where status = 'DRAFT'",
                    List.of("APPROVE_TEMPLATE"), Map.of("DRAFT", "Approve the template version")),
            new Source("ACCESS_APPROVAL", "access", "select c.id as ref, c.action_name, c.entity_name, c.resource_id,"
                    + " c.made_on as opened, c.status, u.username as maker from command_source c left join app_user u on"
                    + " u.id = c.maker_id where c.status = 'AWAITING_APPROVAL'",
                    item -> List.of("CHECKER_" + item.get("actionName") + "_" + item.get("entityName")),
                    item -> "Approve or reject the change", false));

    private static String serviceCases(String type) {
        return "select record_ref as ref, customer_name as subject, category as detail, opened_at as opened, status,"
                + " linked_ref as contract_ref, priority as item_priority, owner as module_owner, due_at as module_due"
                + " from svc_case where case_type = '" + type + "' and status in ('OPEN', 'IN_PROGRESS', 'PAUSED')";
    }

    private static String serviceCaseNext(Map<String, Object> item) {
        return switch (status(item)) {
            case "OPEN" -> "Take it and acknowledge the customer";
            case "PAUSED" -> "Resume when the pause reason clears";
            default -> "Resolve it with the customer";
        };
    }

    private static final RowMapper<Map<String, Object>> ROW = WorkQueueService::row;

    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;
    private final AppUserRepository users;
    private final ServiceDeskService serviceDesk;
    private final Outbox outbox;
    private final EvidenceChain audit;

    public WorkQueueService(JdbcTemplate jdbc, PlatformSecurityContext security, AppUserRepository users,
            ServiceDeskService serviceDesk, Outbox outbox, EvidenceChain audit) {
        this.jdbc = jdbc;
        this.security = security;
        this.users = users;
        this.serviceDesk = serviceDesk;
        this.outbox = outbox;
        this.audit = audit;
    }

    /** The open work the signed-in user may act on (all of it for a supervisor), most urgent first. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> queue() {
        AppUser user = staff();
        boolean supervisor = user.hasPermissionTo(ASSIGN_PERMISSION);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Item item : items()) {
            boolean canAct = canAct(user, item);
            if (canAct || supervisor || user.getUsername().equals(item.view().get("owner"))) {
                Map<String, Object> view = new LinkedHashMap<>(item.view());
                view.put("canAct", canAct);
                out.add(view);
            }
        }
        return out;
    }

    /** Takes ownership of one item. Two people cannot both take it: the second is told who has it. */
    @Transactional
    public Map<String, Object> claim(String key) {
        AppUser user = staff();
        Item item = find(key);
        if (!canAct(user, item)) {
            throw new NoAuthorizationException("You cannot act on " + item.label() + ", so you cannot take it.");
        }
        assign(item, user.getUsername(), user.getUsername(), false);
        return Map.of("key", item.key(), "owner", user.getUsername());
    }

    /** A supervisor hands an item to someone who may act on it, taking it from its current owner if need be. */
    @Transactional
    public Map<String, Object> assignTo(String key, String username) {
        AppUser supervisor = staff();
        supervisor.validateHasPermissionTo(ASSIGN_PERMISSION);
        Item item = find(key);
        AppUser assignee = users.findByUsername(username == null ? "" : username.trim())
                .orElseThrow(() -> new NotFoundException("User " + username + " not found"));
        if (!isStaff(assignee) || !assignee.isEnabled() || !canAct(assignee, item)) {
            throw new IllegalArgumentException(assignee.getUsername() + " cannot act on " + item.label() + ".");
        }
        assign(item, assignee.getUsername(), supervisor.getUsername(), true);
        return Map.of("key", item.key(), "owner", assignee.getUsername());
    }

    /** Who a supervisor may assign an item to: enabled staff who may act on it. */
    @Transactional(readOnly = true)
    public List<String> assignees(String key) {
        staff().validateHasPermissionTo(ASSIGN_PERMISSION);
        Item item = find(key);
        return users.findAll().stream()
                .filter(u -> u.isEnabled() && isStaff(u) && canAct(u, item))
                .map(AppUser::getUsername).sorted().toList();
    }

    /** The owner gives the item back; a supervisor may release anyone's. */
    @Transactional
    public Map<String, Object> release(String key) {
        AppUser user = staff();
        if (user.hasPermissionTo(ASSIGN_PERMISSION)) {
            jdbc.update("delete from wf_assignment where item_key = ?", key);
        } else {
            jdbc.update("delete from wf_assignment where item_key = ? and owner = ?", key, user.getUsername());
        }
        return Map.of("key", key);
    }

    /**
     * Who owns these queue keys, if anyone: the module guard ({@link WorkOwnershipGuard}) refuses an action on work
     * someone else has taken.
     */
    @Transactional(readOnly = true)
    public Map<String, String> owners(List<String> keys) {
        Map<String, String> owners = new LinkedHashMap<>();
        for (String key : keys) {
            jdbc.query("select owner from wf_assignment where item_key = ?", rs -> {
                owners.put(key, rs.getString(1));
            }, key);
        }
        return owners;
    }

    /**
     * SlaBreached, once per item, when open work passes its due time (spec SH10). Also forgets ownership and breach
     * records of work that is no longer open, so work that comes back starts clean.
     */
    @Scheduled(cron = "${nsure.workflow.sla-check-cron:0 */10 * * * *}")
    @Transactional
    public int detectBreaches() {
        List<Item> open = items();
        Set<String> openKeys = open.stream().map(Item::key).collect(Collectors.toSet());
        Set<String> recorded = new HashSet<>(jdbc.queryForList("select item_key from wf_sla_breach", String.class));
        int raised = 0;
        LocalDateTime now = LocalDateTime.now();
        for (Item item : open) {
            if (!Boolean.TRUE.equals(item.view().get("breached")) || recorded.contains(item.key())) {
                continue;
            }
            try {
                jdbc.update("insert into wf_sla_breach (item_key, due_at, detected_at) values (?, ?, ?)", item.key(),
                        item.view().get("dueAt"), now);
            } catch (DuplicateKeyException alreadyRaised) {
                continue;
            }
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("key", item.key());
            event.put("workflow", item.workflow());
            event.put("ref", item.ref());
            event.put("team", item.view().get("team"));
            event.put("owner", item.view().get("owner"));
            event.put("dueAt", String.valueOf(item.view().get("dueAt")));
            outbox.publish(Events.SLA_BREACHED, item.key(), event, "system");
            raised++;
        }
        for (String key : recorded) {
            if (!openKeys.contains(key)) {
                jdbc.update("delete from wf_sla_breach where item_key = ?", key);
            }
        }
        for (String key : jdbc.queryForList("select item_key from wf_assignment", String.class)) {
            if (!openKeys.contains(key)) {
                jdbc.update("delete from wf_assignment where item_key = ?", key);
            }
        }
        return raised;
    }

    // ── internals ─────────────────────────────────────────────────────────────────────────────────

    /** An open item: its key, workflow, reference, who may act on it, who made it (if an approval) and its view. */
    private record Item(String key, String workflow, String ref, Source source, List<String> actors, String maker,
            Map<String, Object> view) {

        String label() {
            return view.get("workflowName") + " " + ref;
        }
    }

    /**
     * NS-SH10-001: the SLA of the definition version in force when the item was opened (the latest version changed
     * on or before that moment); the current SLA when no earlier version is recorded.
     */
    static Integer slaWhenOpened(List<Map<String, Object>> versions, LocalDateTime opened, Integer current) {
        if (versions == null || opened == null) {
            return current;
        }
        for (Map<String, Object> v : versions) {
            Object at = v.get("changedAt");
            LocalDateTime changed = at instanceof LocalDateTime t ? t
                    : at instanceof java.sql.Timestamp ts ? ts.toLocalDateTime() : null;
            if (changed != null && !changed.isAfter(opened) && v.get("slaHours") instanceof Number hours) {
                return hours.intValue();
            }
        }
        return current;
    }

    /** Every open item across the modules, most urgent first: past SLA, then priority, then due time. */
    private List<Item> items() {
        Map<String, Map<String, Object>> definitions = jdbc.query("select * from wf_definition", ROW).stream()
                .collect(Collectors.toMap(d -> (String) d.get("code"), d -> d));
        Map<String, Object> calendar = jdbc.query("select * from wf_calendar where id = 1", ROW).stream().findFirst()
                .orElse(null);
        // NS-SH10-001: every version of each definition, newest first, so an item keeps the SLA that applied when it
        // was opened even after the definition changes.
        Map<String, List<Map<String, Object>>> versions = jdbc.query("select code, version_no, sla_hours, changed_at"
                        + " from wf_definition_version order by code, version_no desc", ROW).stream()
                .collect(Collectors.groupingBy(v -> (String) v.get("code"), LinkedHashMap::new, Collectors.toList()));
        Map<String, String[]> owners = new LinkedHashMap<>();
        jdbc.query("select item_key, owner, assigned_by from wf_assignment", rs -> {
            owners.put(rs.getString(1), new String[] {rs.getString(2), rs.getString(3)});
        });
        LocalDateTime now = LocalDateTime.now();
        List<Item> items = new ArrayList<>();
        for (Source source : SOURCES) {
            Map<String, Object> d = definitions.get(source.workflow());
            if (d == null) {
                continue;
            }
            for (Map<String, Object> r : jdbc.query(source.sql(), ROW)) {
                // NS-SH10-001: the definition's entry criteria decide which items belong in this workflow's queue.
                if (!WorkflowRules.meets(d.get("entryCriteria"), r)) {
                    continue;
                }
                String ref = String.valueOf(r.get("ref"));
                String key = source.workflow() + ":" + ref;
                LocalDateTime opened = (LocalDateTime) r.get("opened");
                Integer sla = slaWhenOpened(versions.get(source.workflow()), opened, (Integer) d.get("slaHours"));
                LocalDateTime due = r.get("moduleDue") instanceof LocalDateTime moduleDue ? moduleDue
                        : opened == null || calendar == null ? null
                        : OpsService.addWorkingHours(opened, sla, calendar);
                boolean paused = "PAUSED".equals(r.get("status"));
                String[] assignment = owners.get(key);
                String owner = source.ownedInModule() ? (String) r.get("moduleOwner")
                        : assignment == null ? null : assignment[0];
                Map<String, Object> view = new LinkedHashMap<>();
                view.put("key", key);
                view.put("workflow", source.workflow());
                view.put("workflowName", d.get("name"));
                view.put("team", d.get("team"));
                view.put("page", source.page());
                view.put("ref", ref);
                view.put("subject", subject(source.workflow(), r));
                view.put("detail", r.get("detail") == null ? null : String.valueOf(r.get("detail")));
                view.put("status", r.get("status"));
                view.put("contractRef", r.get("contractRef"));
                view.put("priority", priority(r.get("itemPriority"), d.get("priority")));
                view.put("opened", opened);
                view.put("ageHours", opened == null ? null : ChronoUnit.HOURS.between(opened, now));
                view.put("slaHours", sla);
                view.put("dueAt", due);
                view.put("breached", due != null && !paused && now.isAfter(due));
                view.put("owner", owner);
                view.put("assignedBy", source.ownedInModule() || assignment == null ? null : assignment[1]);
                view.put("nextAction", source.nextAction().apply(r));
                view.put("approval", APPROVALS.contains(source.workflow()));
                view.put("steps", d.get("steps"));
                // NS-SH10-001/003: who may act (roles), up to what amount, and the evidence the step needs.
                view.put("roles", d.get("roles"));
                view.put("authorityLimit", d.get("authorityLimit"));
                view.put("requiredEvidence", WorkflowRules.list(d.get("requiredEvidence")));
                view.put("amount", r.get("amount"));
                items.add(new Item(key, source.workflow(), ref, source, source.actors().apply(r),
                        (String) r.get("maker"), view));
            }
        }
        items.sort(Comparator
                .comparing((Item i) -> !Boolean.TRUE.equals(i.view().get("breached")))
                .thenComparing(i -> PRIORITIES.indexOf(String.valueOf(i.view().get("priority"))))
                .thenComparing(i -> (LocalDateTime) i.view().get("dueAt"),
                        Comparator.nullsLast(Comparator.naturalOrder())));
        return items;
    }

    private static String subject(String workflow, Map<String, Object> r) {
        if ("ACCESS_APPROVAL".equals(workflow)) {
            return r.get("actionName") + " " + r.get("entityName")
                    + (r.get("resourceId") == null ? "" : " #" + r.get("resourceId"));
        }
        return r.get("subject") == null ? null : String.valueOf(r.get("subject"));
    }

    /** The item's own priority (a service case has one), else its workflow's. */
    private static String priority(Object own, Object definition) {
        String value = own != null ? String.valueOf(own) : definition != null ? String.valueOf(definition) : "NORMAL";
        value = value.toUpperCase(Locale.ROOT);
        return PRIORITIES.contains(value) ? value : "NORMAL";
    }

    private Item find(String key) {
        for (Item item : items()) {
            if (item.key().equals(key)) {
                return item;
            }
        }
        throw new NotFoundException("There is no open work " + key + ".");
    }

    /** Holds a code the module's own action checks for this step, and did not make the change it approves. */
    private boolean canAct(AppUser user, Item item) {
        if (item.maker() != null && item.maker().equalsIgnoreCase(user.getUsername())) {
            return false;
        }
        // NS-SH10-001: the definition's roles, when named, limit who may act on the step.
        if (!WorkflowRules.inRoles(user, item.view().get("roles"))) {
            return false;
        }
        // NS-SH10-003: amount authority for any workflow: above the step's limit, only a role whose own authority
        // (wf_authority) covers the amount may act; the item escalates to them.
        if (!WorkflowRules.withinAuthority(jdbc, user, item.workflow(), item.view().get("amount"),
                item.view().get("authorityLimit"))) {
            return false;
        }
        for (String code : item.actors()) {
            if (PermissionCatalog.isKnown(code) && user.hasPermissionTo(code)) {
                return true;
            }
        }
        return false;
    }

    private void assign(Item item, String owner, String by, boolean supervisor) {
        if (item.source().ownedInModule()) {
            // A service case keeps its owner on the case itself, with its own history.
            serviceDesk.assignFromQueue(item.ref(), owner, by, supervisor);
        } else if (supervisor) {
            jdbc.update("delete from wf_assignment where item_key = ?", item.key());
            jdbc.update("insert into wf_assignment (item_key, owner, claimed_at, assigned_by) values (?, ?, ?, ?)",
                    item.key(), owner, LocalDateTime.now(), by);
        } else {
            try {
                jdbc.update("insert into wf_assignment (item_key, owner, claimed_at, assigned_by) values (?, ?, ?, ?)",
                        item.key(), owner, LocalDateTime.now(), by);
            } catch (DuplicateKeyException taken) {
                String current = jdbc.queryForObject("select owner from wf_assignment where item_key = ?",
                        String.class, item.key());
                if (owner.equals(current)) {
                    return;
                }
                throw new ConflictException("This work is already owned by " + current + ".");
            }
        }
        if (supervisor) {
            audit.record(by, "Work assigned", "Work item", item.key(), "Assigned to " + owner);
        }
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("key", item.key());
        event.put("workflow", item.workflow());
        event.put("ref", item.ref());
        event.put("owner", owner);
        event.put("assignedBy", by);
        outbox.publish(Events.TASK_ASSIGNED, item.key(), event, by);
    }

    /** The insurer's own staff: a desk role, and not a partner portal login. */
    private static boolean isStaff(AppUser user) {
        return user.isStaffUser() && !user.isPartnerLogin()
                && !(user.hasPermissionTo("USE_PARTNER_PORTAL") && !user.hasPermissionTo("READ_DASHBOARD"));
    }

    private AppUser staff() {
        AppUser user = security.authenticatedUser();
        if (!isStaff(user)) {
            throw new NoAuthorizationException("This is for the insurer's own staff.");
        }
        return user;
    }

    private static String status(Map<String, Object> item) {
        return String.valueOf(item.get("status"));
    }

    /** A row as a map with camelCase keys, dates as local java.time values. */
    private static Map<String, Object> row(ResultSet rs, int n) throws SQLException {
        ResultSetMetaData meta = rs.getMetaData();
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 1; i <= meta.getColumnCount(); i++) {
            String[] parts = meta.getColumnLabel(i).toLowerCase(Locale.ROOT).split("_");
            StringBuilder key = new StringBuilder(parts[0]);
            for (int p = 1; p < parts.length; p++) {
                key.append(Character.toUpperCase(parts[p].charAt(0))).append(parts[p].substring(1));
            }
            Object v = rs.getObject(i);
            if (v instanceof java.sql.Timestamp t) {
                v = t.toLocalDateTime();
            } else if (v instanceof java.time.OffsetDateTime o) {
                v = o.atZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime();
            } else if (v instanceof Long l && meta.getColumnType(i) == java.sql.Types.INTEGER) {
                v = l.intValue();
            }
            m.put(key.toString(), v);
        }
        return m;
    }
}
