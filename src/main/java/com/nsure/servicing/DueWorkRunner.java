package com.nsure.servicing;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsure.common.BusinessTime;
import com.nsure.common.exception.ConflictException;
import com.nsure.common.exception.NotFoundException;
import com.nsure.security.domain.AppUser;
import com.nsure.security.service.PlatformSecurityContext;
import com.nsure.servicing.ServicingRecords.DueWork;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.net.InetAddress;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Nsure 08: the effective-date work of the daily servicing run, on the insurer's business date
 * ({@code nsure.business.time-zone}, Africa/Gaborone in production):
 * <ul>
 * <li>renewal proposals for term policies coming up to their term end (NS-27), with a reminder;</li>
 * <li>approved renewals whose date has come (NS-27);</li>
 * <li>approved endorsements whose effective date has come (NS-30);</li>
 * <li>approved group rate-change renewals on the scheme anniversary (NS-28).</li>
 * </ul>
 * Each unit of work has a key naming the policy (or scheme), the action and the record revision it acts on. It runs in
 * its own transaction under the policy (or scheme) lock, and its key row is written in that same transaction, so a
 * repeated run, a restart or a second node finds it done and does nothing. A failure rolls the work back, is recorded
 * with the error, and is retried on later runs with backoff; after the last attempt, or when the work is refused for a
 * business reason (consent expired, price changed), it waits in the exception queue for a person. The run only carries
 * out changes that authorised people already approved; it never approves anything itself. The job-level lock and run
 * history are the {@code ops_job_run} registry around {@link ServicingJobs}.
 */
@Component
public class DueWorkRunner {

    private static final Logger LOG = LoggerFactory.getLogger(DueWorkRunner.class);

    static final String DONE = "DONE";
    static final String FAILED = "FAILED";
    static final String EXCEPTION = "EXCEPTION";
    static final String RESOLVED = "RESOLVED";

    static final String RENEWAL_PROPOSE = "RENEWAL_PROPOSE";
    static final String RENEWAL_APPLY = "RENEWAL_APPLY";
    static final String ENDORSEMENT_APPLY = "ENDORSEMENT_APPLY";
    static final String GROUP_RENEWAL = "GROUP_RENEWAL";

    private final EntityManager em;
    private final TransactionTemplate own;
    private final PolicyRenewalService renewals;
    private final ServicingService servicing;
    private final ObjectProvider<com.nsure.grouplife.GroupLifeService> group;
    private final PlatformSecurityContext security;
    private final int maxAttempts;
    private final int backoffMinutes;
    private final String node;

    public DueWorkRunner(EntityManager em, PlatformTransactionManager transactions, PolicyRenewalService renewals,
            ServicingService servicing, ObjectProvider<com.nsure.grouplife.GroupLifeService> group,
            PlatformSecurityContext security,
            @Value("${nsure.servicing.due-work.max-attempts:3}") int maxAttempts,
            @Value("${nsure.servicing.due-work.backoff-minutes:15}") int backoffMinutes) {
        this.em = em;
        this.own = new TransactionTemplate(transactions);
        this.own.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.renewals = renewals;
        this.servicing = servicing;
        this.group = group;
        this.security = security;
        this.maxAttempts = Math.max(1, maxAttempts);
        this.backoffMinutes = Math.max(0, backoffMinutes);
        String host;
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            host = "unknown";
        }
        this.node = host;
    }

    /** One unit of work: returns what it did, or null when it was refused for a person to look at. */
    @FunctionalInterface
    interface Work {
        Result run();
    }

    record Result(boolean done, String message) {
    }

    /** Runs every unit of due work once (the daily job, or a person through the API). */
    public ServicingViews.DueRun run(String actor) {
        LocalDate today = BusinessTime.today();
        Tally tally = new Tally();
        // Renewals are applied before new proposals and before term ends, so an approved renewal extends the cover
        // on the very day the old term would otherwise end.
        for (String ref : renewals.dueApprovals(today)) {
            item(RENEWAL_APPLY + ":" + ref, RENEWAL_APPLY, ref, today, tally, () -> {
                PolicyRenewalService.Outcome o = renewals.apply(ref, actor);
                return new Result(o.applied() || o.message().contains("nothing to do"), o.message());
            });
        }
        for (Object[] candidate : renewals.candidates(today)) {
            String policy = (String) candidate[0];
            LocalDate termEnd = (LocalDate) candidate[1];
            item(RENEWAL_PROPOSE + ":" + policy + ":" + termEnd, RENEWAL_PROPOSE, policy, today, tally,
                    () -> new Result(true, renewals.propose(policy, termEnd, actor)));
        }
        for (String ref : servicing.dueEndorsements(today)) {
            item(ENDORSEMENT_APPLY + ":" + ref, ENDORSEMENT_APPLY, ref, today, tally,
                    () -> new Result(true, servicing.applyScheduled(ref, actor)));
        }
        com.nsure.grouplife.GroupLifeService groups = group.getIfAvailable();
        if (groups != null) {
            for (String ref : groups.dueScheduledRenewals(today)) {
                item(GROUP_RENEWAL + ":" + ref, GROUP_RENEWAL, ref, today, tally,
                        () -> new Result(true, groups.applyScheduledRenewal(ref, actor)));
            }
        }
        if (tally.done + tally.failed > 0) {
            LOG.info("servicing due work on {}: {} done, {} skipped, {} failed {}", today, tally.done, tally.skipped,
                    tally.failed, tally.refs);
        }
        return new ServicingViews.DueRun(today, tally.done, tally.skipped, tally.failed, tally.refs);
    }

    private static final class Tally {
        int done;
        int skipped;
        int failed;
        final List<String> refs = new ArrayList<>();
    }

    private void item(String key, String action, String subject, LocalDate today, Tally tally, Work work) {
        String outcome;
        try {
            outcome = own.execute(status -> {
                DueWork row = em.createQuery("select w from DueWork w where w.actionKey = :key", DueWork.class)
                        .setParameter("key", key).setLockMode(LockModeType.PESSIMISTIC_WRITE)
                        .getResultStream().findFirst().orElse(null);
                LocalDateTime now = LocalDateTime.now();
                if (row != null && (!FAILED.equals(row.status)
                        || (row.nextAttemptAt != null && row.nextAttemptAt.isAfter(now)))) {
                    return null; // done, waiting for a person, or not yet due for a retry
                }
                if (row == null) {
                    // The key is claimed in the same transaction as the work: a concurrent run on another node
                    // blocks on it and then finds it taken.
                    row = new DueWork();
                    row.actionKey = key;
                    row.action = action;
                    row.subjectRef = subject;
                    row.createdAt = now;
                    row.attempts = 0;
                    row.status = FAILED;
                    row.businessDate = today;
                    row.updatedAt = now;
                    em.persist(row);
                    em.flush();
                }
                Result result = work.run();
                row.attempts++;
                row.status = result.done() ? DONE : EXCEPTION;
                row.outcome = clip(result.message(), 1000);
                row.businessDate = today;
                row.nextAttemptAt = null;
                row.node = node;
                row.updatedAt = LocalDateTime.now();
                return row.status + " " + result.message();
            });
        } catch (RuntimeException failure) {
            if (duplicate(failure)) {
                tally.skipped++;
                return; // another run claimed the key first
            }
            recordFailure(key, action, subject, today, failure);
            tally.failed++;
            tally.refs.add(subject + ": " + message(failure));
            return;
        }
        if (outcome == null) {
            tally.skipped++;
        } else if (outcome.startsWith(DONE)) {
            tally.done++;
            tally.refs.add(subject);
        } else {
            tally.failed++;
            tally.refs.add(subject + ": " + outcome.substring(EXCEPTION.length() + 1));
        }
    }

    /** The failure is recorded in its own transaction (the work itself rolled back) with the next retry time. */
    private void recordFailure(String key, String action, String subject, LocalDate today, RuntimeException failure) {
        try {
            own.executeWithoutResult(status -> {
                DueWork row = em.createQuery("select w from DueWork w where w.actionKey = :key", DueWork.class)
                        .setParameter("key", key).setLockMode(LockModeType.PESSIMISTIC_WRITE)
                        .getResultStream().findFirst().orElse(null);
                LocalDateTime now = LocalDateTime.now();
                if (row == null) {
                    row = new DueWork();
                    row.actionKey = key;
                    row.action = action;
                    row.subjectRef = subject;
                    row.createdAt = now;
                    em.persist(row);
                } else if (DONE.equals(row.status)) {
                    return;
                }
                row.attempts++;
                boolean business = failure instanceof ConflictException || failure instanceof IllegalArgumentException
                        || failure instanceof NotFoundException;
                row.status = business || row.attempts >= maxAttempts ? EXCEPTION : FAILED;
                row.nextAttemptAt = EXCEPTION.equals(row.status) ? null
                        : now.plusMinutes((long) backoffMinutes << Math.min(row.attempts - 1, 10));
                row.outcome = clip(message(failure), 1000);
                row.businessDate = today;
                row.node = node;
                row.updatedAt = now;
            });
        } catch (RuntimeException unrecorded) {
            LOG.error("servicing due work {} failed and could not be recorded", key, unrecorded);
        }
        LOG.warn("servicing due work {} failed: {}", key, message(failure));
    }

    private static boolean duplicate(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof org.springframework.dao.DataIntegrityViolationException
                    || t instanceof org.hibernate.exception.ConstraintViolationException
                    || t instanceof java.sql.SQLIntegrityConstraintViolationException) {
                return true;
            }
        }
        return false;
    }

    private static String message(Throwable failure) {
        return failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
    }

    private static String clip(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }

    // ── the exception queue through the API ────────────────────────────────────────────────────────

    /** Runs the due work now, as the signed-in user (MANAGE_SERVICING); it does only what was approved. */
    public ServicingViews.DueRun runNow() {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("MANAGE_SERVICING");
        return run(user.getUsername());
    }

    @Transactional(readOnly = true)
    public List<ServicingViews.DueWorkView> list(String status) {
        security.authenticatedUser().validateHasPermissionTo("READ_SERVICING");
        return em.createQuery("select w from DueWork w order by w.updatedAt desc, w.id desc", DueWork.class)
                .getResultList().stream()
                .filter(w -> status == null || status.isBlank() || ("OPEN".equalsIgnoreCase(status)
                        ? FAILED.equals(w.status) || EXCEPTION.equals(w.status) : status.equalsIgnoreCase(w.status)))
                .map(DueWorkRunner::view).toList();
    }

    /** {action RETRY|RESOLVE, note}: a person sends an exception back for another attempt or closes it. */
    @Transactional
    public ServicingViews.DueWorkView act(Long id, JsonNode body) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("MANAGE_SERVICING");
        DueWork w = em.find(DueWork.class, id, LockModeType.PESSIMISTIC_WRITE);
        if (w == null) {
            throw new NotFoundException("Due work " + id + " not found");
        }
        if (!FAILED.equals(w.status) && !EXCEPTION.equals(w.status)) {
            throw new ConflictException("This work is " + w.status.toLowerCase(Locale.ROOT) + "; nothing to retry.");
        }
        String action = body.path("action").asText("").trim().toUpperCase(Locale.ROOT);
        String note = body.path("note").asText("").trim();
        if (note.length() < 5) {
            throw new IllegalArgumentException("Give a note for what was done.");
        }
        if ("RETRY".equals(action)) {
            w.status = FAILED;
            w.nextAttemptAt = null;
        } else if ("RESOLVE".equals(action)) {
            w.status = RESOLVED;
        } else {
            throw new IllegalArgumentException("Choose to retry the work or mark it resolved.");
        }
        w.resolvedBy = user.getUsername();
        w.resolvedAt = LocalDateTime.now();
        w.outcome = clip((w.outcome == null ? "" : w.outcome + " ") + "[" + action.toLowerCase(Locale.ROOT) + " by "
                + user.getUsername() + ": " + note + "]", 1000);
        w.updatedAt = LocalDateTime.now();
        return view(w);
    }

    private static ServicingViews.DueWorkView view(DueWork w) {
        return new ServicingViews.DueWorkView(w.id, w.actionKey, w.action, w.subjectRef, w.businessDate, w.status,
                w.attempts, w.outcome, w.nextAttemptAt, w.node, w.updatedAt, w.resolvedBy, w.resolvedAt);
    }
}
