package com.nsure.security.otp;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Locale;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Per-account attempt counters shared by every backend instance (NS-13). Sign-in code checks are limited per account
 * here rather than per client address, so colleagues behind one office address do not use up each other's attempts;
 * the per-address limit in {@code RateLimitFilter} is only a much higher abuse ceiling.
 */
@Service
public class AttemptCounters {

    private final EntityManager em;
    private final TransactionTemplate separately;

    public AttemptCounters(EntityManager em, PlatformTransactionManager transactions) {
        this.em = em;
        this.separately = new TransactionTemplate(transactions);
        this.separately.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** The counter key for an account: the purpose, then the identifier trimmed and lower-cased. */
    public static String key(String kind, String purpose, String subject) {
        String who = subject == null ? "" : subject.trim().toLowerCase(Locale.ROOT);
        String key = kind + "|" + purpose + "|" + who;
        return key.length() > 160 ? key.substring(0, 160) : key;
    }

    /**
     * Locks the counter for {@code key} until the caller's transaction ends, creating it first if needed, and starts
     * a fresh window when the last one is over.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public AttemptCounter lock(String key, Duration window) {
        LocalDateTime now = LocalDateTime.now();
        AttemptCounter counter = em.find(AttemptCounter.class, key, LockModeType.PESSIMISTIC_WRITE);
        if (counter == null) {
            create(key, now);
            counter = em.find(AttemptCounter.class, key, LockModeType.PESSIMISTIC_WRITE);
            if (counter == null) {
                throw new IllegalStateException("Attempt counter " + key + " could not be created.");
            }
        }
        counter.roll(window, now);
        return counter;
    }

    /** Drops counters nobody has touched for a day. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void forgetQuiet() {
        em.createQuery("delete from AttemptCounter c where c.updatedAt < :cutoff")
                .setParameter("cutoff", LocalDateTime.now().minusDays(1))
                .executeUpdate();
    }

    /** Inserts the row in its own transaction; when another request or node created it first, theirs is used. */
    private void create(String key, LocalDateTime now) {
        try {
            separately.executeWithoutResult(status -> {
                if (em.find(AttemptCounter.class, key) == null) {
                    em.persist(new AttemptCounter(key, now));
                    em.flush();
                }
            });
        } catch (DataAccessException | PersistenceException ex) {
            // Created at the same moment elsewhere: the lock below waits for that row.
        }
    }
}
