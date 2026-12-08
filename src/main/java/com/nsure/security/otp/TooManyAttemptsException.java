package com.nsure.security.otp;

/**
 * An account has used up its one-time-code attempts or code requests for now (NS-13): answered 429 with
 * {@code Retry-After}, in the same words as the per-address limit, so the answer says nothing about the account.
 */
public class TooManyAttemptsException extends RuntimeException {

    private final long retryAfterSeconds;

    public TooManyAttemptsException(long retryAfterSeconds) {
        super("Too many attempts. Please wait " + Math.max(1, (retryAfterSeconds + 59) / 60)
                + " minute(s) and try again.");
        this.retryAfterSeconds = Math.max(1, retryAfterSeconds);
    }

    public long getRetryAfterSeconds() {
        return retryAfterSeconds;
    }
}
