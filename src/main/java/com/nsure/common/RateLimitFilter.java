package com.nsure.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nsure.common.exception.ApiError;
import com.nsure.common.exception.ApiErrorWriter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Deque;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Throttles the endpoints that guess passwords or send messages (NS-API-001: 429 for rate limit). Signing in is
 * limited per client address and username, so one person mistyping does not lock out a whole office. The public
 * sign-up and code-request endpoints are limited per address. Over the limit the answer is 429 with
 * {@code Retry-After}.
 *
 * <p>NS-13: the sign-in code check is limited per account in {@code OneTimeCodes} (shared by every instance, through
 * the database). Here it, and signing in, only have a per-address abuse ceiling, set high enough that an office of
 * colleagues behind one address can all sign in. The per-address counts here are kept in memory per instance.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class RateLimitFilter extends OncePerRequestFilter {

    private record Rule(String method, String path, int limit, Duration window, boolean perUser) {
    }

    private final Rule[] rules;
    private final ObjectMapper mapper;
    private final Map<String, Deque<Long>> hits = new ConcurrentHashMap<>();

    public RateLimitFilter(ObjectMapper mapper,
            @Value("${nsure.rate-limit.sign-in-per-15-minutes:20}") int signIn,
            @Value("${nsure.rate-limit.signup-code-per-15-minutes:10}") int signupCode,
            @Value("${nsure.rate-limit.signup-per-15-minutes:20}") int signup,
            @Value("${nsure.rate-limit.sign-in-per-address-per-15-minutes:300}") int signInPerAddress,
            @Value("${nsure.rate-limit.sign-in-code-per-address-per-15-minutes:300}") int signInCodePerAddress) {
        this.mapper = mapper;
        Duration window = Duration.ofMinutes(15);
        this.rules = new Rule[] {
            new Rule("POST", "/auth/session", signIn, window, true),
            // NS-13: abuse ceilings per address only; the real limits are per account.
            new Rule("POST", "/auth/session", signInPerAddress, window, false),
            new Rule("POST", "/auth/session/verify", signInCodePerAddress, window, false),
            // NS-15: invitation links cannot be guessed (256 bits), but checking them is still limited per address.
            new Rule("POST", "/public/portal-invite/check", signup, window, false),
            new Rule("POST", "/public/portal-invite/accept", signup, window, false),
            new Rule("POST", "/public/signup/otp", signupCode, window, false),
            new Rule("POST", "/public/signup", signup, window, false),
        };
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        for (Rule rule : rulesFor(request)) {
            String key = rule.path() + "|" + request.getRemoteAddr() + (rule.perUser() ? "|" + username(request) : "|*");
            long retryAfter = take(key, rule);
            if (retryAfter > 0) {
                response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfter));
                ApiErrorWriter.write(response, mapper, 429, ApiError.RATE_LIMITED,
                        "Too many attempts. Please wait " + Math.max(1, (retryAfter + 59) / 60)
                                + " minute(s) and try again.");
                return;
            }
        }
        chain.doFilter(request, response);
    }

    /** Every rule for this request, the narrowest first. */
    private java.util.List<Rule> rulesFor(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        java.util.List<Rule> matching = new java.util.ArrayList<>(2);
        for (Rule rule : rules) {
            if (rule.limit() > 0 && rule.method().equalsIgnoreCase(request.getMethod()) && rule.path().equals(path)) {
                matching.add(rule);
            }
        }
        return matching;
    }

    /** Seconds until another attempt is allowed, or 0 when this one is within the limit (and counted). */
    private long take(String key, Rule rule) {
        long now = System.currentTimeMillis();
        long windowStart = now - rule.window().toMillis();
        if (hits.size() > 10_000) {
            // Forget addresses that have gone quiet, so the map cannot grow without bound.
            hits.entrySet().removeIf(e -> { synchronized (e.getValue()) { return e.getValue().isEmpty()
                    || e.getValue().peekLast() <= windowStart; } });
        }
        Deque<Long> times = hits.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (times) {
            while (!times.isEmpty() && times.peekFirst() <= windowStart) {
                times.pollFirst();
            }
            if (times.size() >= rule.limit()) {
                return Math.max(1, (times.peekFirst() + rule.window().toMillis() - now) / 1000);
            }
            times.addLast(now);
            return 0;
        }
    }

    /** The username in a Basic header, lower-cased; empty when there is none. Never the password. */
    private static String username(HttpServletRequest request) {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header == null || !header.regionMatches(true, 0, "Basic ", 0, 6)) {
            return "";
        }
        try {
            String decoded = new String(Base64.getDecoder().decode(header.substring(6).trim()), StandardCharsets.UTF_8);
            int colon = decoded.indexOf(':');
            return (colon < 0 ? decoded : decoded.substring(0, colon)).trim().toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException ex) {
            return "";
        }
    }
}
