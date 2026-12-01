package com.example.bff.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Per-session (per-{@code jti}) refresh lock, backed by a single Redis key with an expiry
 * ({@code SET bff:session:<jti>:refresh-lock <owner-token> NX PX ...}).
 * <p>
 * {@link com.example.bff.filter.TokenRefreshFilter} uses this to make sure only one request -
 * across every BFF instance, not just this JVM - actually calls Keycloak's token endpoint to
 * refresh a given session's tokens at a time. This matters once refresh token rotation is
 * enabled in the realm ({@code revokeRefreshToken=true}, {@code refreshTokenMaxReuse=0}): a
 * refresh token can only be redeemed once, so two concurrent requests racing to refresh the same
 * expiring session would otherwise have their second request rejected with {@code invalid_grant}
 * (and, worse, could otherwise race to store stale tokens over fresh ones).
 * <p>
 * Each lock acquisition uses a unique random owner token and releases via an atomic compare-and-delete
 * Lua script so a slow holder whose TTL expired never accidentally deletes another node's lock.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class RefreshLockService {

    private static final String LOCK_KEY_PREFIX = "bff:session:";
    private static final String LOCK_KEY_SUFFIX = ":refresh-lock";

    private static final DefaultRedisScript<Long> RELEASE_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    /**
     * Safety-net expiry: long enough to cover a real (slow) Keycloak round trip, short enough
     * that a crashed holder never blocks other nodes for more than a few seconds.
     */
    private static final Duration LOCK_TTL = Duration.ofMillis(5000);

    /** How often a non-holder re-checks whether the lock has been released. */
    private static final Duration POLL_INTERVAL = Duration.ofMillis(50);

    /** Longest a non-holder will wait before giving up and moving on regardless. */
    private static final Duration MAX_WAIT = Duration.ofMillis(3000);

    private final StringRedisTemplate stringRedisTemplate;

    /**
     * Attempts to become the single holder of the refresh lock for {@code jti}.
     *
     * @return the unique owner token if this call acquired the lock (caller must refresh, then
     *         pass it to {@link #release(String, String)}); {@link Optional#empty()} if another holder owns it.
     */
    public Optional<String> tryAcquire(String jti) {
        String ownerToken = UUID.randomUUID().toString();
        Boolean acquired = stringRedisTemplate.opsForValue()
                .setIfAbsent(lockKey(jti), ownerToken, LOCK_TTL);
        return Boolean.TRUE.equals(acquired) ? Optional.of(ownerToken) : Optional.empty();
    }

    /** Releases the lock only if the stored value still matches {@code ownerToken}. */
    public void release(String jti, String ownerToken) {
        if (ownerToken == null) {
            return;
        }
        stringRedisTemplate.execute(RELEASE_SCRIPT, List.of(lockKey(jti)), ownerToken);
    }

    /**
     * Blocks the calling thread, polling every {@value #POLL_INTERVAL}ms, until the lock for
     * {@code jti} disappears (the holder finished and released it, or its TTL expired) or
     * {@value #MAX_WAIT}ms have passed, whichever comes first. Never throws for a timeout - the
     * caller simply proceeds afterwards and reloads the session to see whatever state the holder
     * (or nobody) left behind.
     */
    public void waitForRelease(String jti) {
        String key = lockKey(jti);
        long deadline = System.currentTimeMillis() + MAX_WAIT.toMillis();

        while (System.currentTimeMillis() < deadline) {
            if (!Boolean.TRUE.equals(stringRedisTemplate.hasKey(key))) {
                return;
            }
            try {
                Thread.sleep(POLL_INTERVAL.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        log.warn("Timed out waiting for concurrent token refresh lock on jti={} to release", jti);
    }

    private static String lockKey(String jti) {
        return LOCK_KEY_PREFIX + jti + LOCK_KEY_SUFFIX;
    }
}
