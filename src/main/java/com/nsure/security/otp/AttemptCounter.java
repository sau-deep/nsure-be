package com.nsure.security.otp;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Duration;
import java.time.LocalDateTime;

/**
 * A fixed-window counter for one account and one purpose (NS-13), such as wrong sign-in codes for {@code admin}. Kept
 * in the database, so every backend instance counts against the same row, and changed only under a row lock
 * ({@link AttemptCounters#lock}), so two requests at once cannot both slip under the limit.
 */
@Entity
@Table(name = "sec_attempt_counter")
public class AttemptCounter {

    @Id
    @Column(name = "counter_key", length = 160)
    private String key;

    @Column(name = "window_started_at", nullable = false)
    private LocalDateTime windowStartedAt;

    @Column(nullable = false)
    private int attempts;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    protected AttemptCounter() {
    }

    AttemptCounter(String key, LocalDateTime now) {
        this.key = key;
        this.windowStartedAt = now;
        this.updatedAt = now;
    }

    /** Starts a fresh window when the current one is over. */
    void roll(Duration window, LocalDateTime now) {
        if (!now.isBefore(windowStartedAt.plus(window))) {
            windowStartedAt = now;
            attempts = 0;
            updatedAt = now;
        }
    }

    void count(LocalDateTime now) {
        attempts++;
        updatedAt = now;
    }

    void clear(LocalDateTime now) {
        attempts = 0;
        windowStartedAt = now;
        updatedAt = now;
    }

    /** Seconds until the window ends, at least 1. */
    long secondsLeft(Duration window, LocalDateTime now) {
        return Math.max(1, Duration.between(now, windowStartedAt.plus(window)).toSeconds());
    }

    public String getKey() {
        return key;
    }

    public int getAttempts() {
        return attempts;
    }

    public LocalDateTime getWindowStartedAt() {
        return windowStartedAt;
    }
}
