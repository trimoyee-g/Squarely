package com.squarely.auth.service;

import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.Locale;

@Component
public class LoginThrottle {

    /** Wrong passwords allowed before the delays start. */
    private static final int FREE_ATTEMPTS = 5;
    /**
     * How long failures are remembered. Renewed on each failure, so it is a sliding
     * window.
     */
    private static final Duration COUNTER_TTL = Duration.ofMinutes(15);
    private static final Duration FIRST_BACKOFF = Duration.ofSeconds(30);
    private static final Duration MAX_BACKOFF = Duration.ofMinutes(15);

    private final StringRedisTemplate redis;

    public LoginThrottle(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /**
     * Rejects with 429 while the account is backing off, or 503 if Redis can't be
     * reached.
     */
    public void check(String email) {
        Long ttl;
        try {
            ttl = redis.getExpire(blockKey(email));
        } catch (DataAccessException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Login temporarily unavailable", e);
        }
        // getExpire returns -2 when the key is gone (not blocked) and -1 when it has no
        // TTL.
        if (ttl != null && ttl > 0) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                    "Too many failed attempts. Try again in " + ttl + "s");
        }
    }

    /**
     * Escalates the backoff after a wrong password. Never throws: the caller is
     * already on
     * its way to a 401, and a Redis blip must not turn "wrong password" into
     * "server error".
     */
    public void recordFailure(String email) {
        try {
            Long failures = redis.opsForValue().increment(counterKey(email));
            redis.expire(counterKey(email), COUNTER_TTL);
            if (failures != null && failures > FREE_ATTEMPTS) {
                redis.opsForValue().set(blockKey(email), "1", backoff(failures));
            }
        } catch (DataAccessException ignored) {
            // Best-effort. check() is the gate, and it fails closed on the next attempt.
        }
    }

    /**
     * A correct password clears the slate — the attacker's failures don't stack
     * forever.
     */
    public void recordSuccess(String email) {
        try {
            redis.delete(java.util.List.of(counterKey(email), blockKey(email)));
        } catch (DataAccessException ignored) {
            // A stale counter costs the user a delay at worst; not worth failing the login.
        }
    }

    /**
     * 30s after the 6th failure, doubling to a 15-minute ceiling. Escalating delay,
     * not a
     * hard lockout, on purpose: a hard lockout hands anyone a griefing DoS — type a
     * wrong
     * password at someone six times and they can't log in. A delay that decays is
     * annoying
     * for the victim and useless for the attacker.
     */
    private static Duration backoff(long failures) {
        long steps = failures - FREE_ATTEMPTS - 1; // 0 on the first blocked attempt
        if (steps >= 62)
            return MAX_BACKOFF; // guard the shift below
        Duration backoff = FIRST_BACKOFF.multipliedBy(1L << steps);
        return backoff.compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : backoff;
    }

    // Emails are hashed: Redis holds no PII, and someone who dumps the keyspace
    // learns no
    // addresses. Lowercased first so Alice@x.com and alice@x.com share one counter.
    private static String counterKey(String email) {
        return "login:fail:" + hash(email);
    }

    private static String blockKey(String email) {
        return "login:block:" + hash(email);
    }

    private static String hash(String email) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(email.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (Exception e) {
            throw new IllegalStateException(e); // SHA-256 always present
        }
    }
}
