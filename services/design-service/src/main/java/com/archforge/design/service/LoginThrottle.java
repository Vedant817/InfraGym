package com.archforge.design.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Per-account brute-force protection for sign-in.
 *
 * <p>The gateway's rate limiter keys anonymous requests by socket address, and behind the
 * frontend proxy every browser shares one address -- a limit tight enough to stop guessing
 * would lock out everybody. Counting <em>failed attempts per account</em> is the control
 * that actually matches the attack, and it works the same however many gateway instances or
 * proxies sit in front.
 *
 * <p>Backed by Valkey so the count is shared across design-service instances; an
 * in-memory counter would multiply the allowed guesses by the replica count. Ten failures
 * in fifteen minutes marks that username as locked, and a successful sign-in clears it.
 *
 * <p>Locked is not "refuse to check": the caller still verifies a presented password and
 * only refuses a <em>wrong</em> one with 429. Otherwise anyone who knows a username could
 * keep its owner signed out by failing ten times, which is a denial of service dressed as
 * a security feature.
 *
 * <p>If Valkey is unreachable the throttle logs and allows the attempt. A store outage
 * should not take sign-in down for everyone, and the gateway's per-address limit still
 * applies; the trade is deliberate.
 */
@Slf4j
@Component
public class LoginThrottle {

    static final int MAX_FAILURES = 10;
    static final Duration WINDOW = Duration.ofMinutes(15);

    private final StringRedisTemplate redis;

    public LoginThrottle(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /** Whether this account has spent its guesses in the current window. */
    public boolean isLocked(String usernameKey) {
        try {
            String stored = redis.opsForValue().get(key(usernameKey));
            return stored != null && Long.parseLong(stored) >= MAX_FAILURES;
        } catch (RuntimeException e) {
            log.warn("Login throttle is unavailable; allowing the attempt: {}", e.getMessage());
            return false;
        }
    }

    public void recordFailure(String usernameKey) {
        try {
            Long count = redis.opsForValue().increment(key(usernameKey));
            if (count != null && count == 1) {
                redis.expire(key(usernameKey), WINDOW);
            }
        } catch (RuntimeException e) {
            log.warn("Could not record a failed sign-in: {}", e.getMessage());
        }
    }

    public void recordSuccess(String usernameKey) {
        try {
            redis.delete(key(usernameKey));
        } catch (RuntimeException e) {
            log.warn("Could not clear the sign-in failure count: {}", e.getMessage());
        }
    }

    private static String key(String usernameKey) {
        return "archforge:auth:failures:" + usernameKey;
    }
}
