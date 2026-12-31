/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.olap;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * In-flight query coalescer (saiku#946). When a dashboard with N tiles loads
 * (or all tiles auto-refresh together), identical queries fire concurrently and
 * each re-executes the same MDX, stressing the Mondrian segment cache + the
 * connection pool. This deduplicates by an opaque key for a short window: the
 * FIRST caller for a key runs the supplier; concurrent callers for the same key
 * block and receive that same result, and the result is reused for a brief TTL.
 *
 * <p>It is NOT a result cache — it's single-flight + a tiny TTL window. A query
 * never runs inside Caffeine's {@code get(key, mappingFunction)}: that locks a
 * whole bucket, so a slow query also held up unrelated ones (saiku#2747). The key is the caller's responsibility and MUST encode
 * everything that distinguishes a result — including the user's role-set — so a
 * role-masked result is never shared across roles (the saiku#1114 hazard).
 *
 * <p>Generic + dependency-light so it's unit-testable without a live olap
 * connection. {@code enabled=false} makes {@link #coalesce} a pure pass-through.
 */
public final class QueryCoalescer {

    private static final Logger log = LoggerFactory.getLogger(QueryCoalescer.class);

    private final Cache<String, Object> cache;

    /** Queries running now. Callers wait on the future, outside every lock. */
    private final Map<String, CompletableFuture<Object>> inFlight = new ConcurrentHashMap<>();

    private final boolean enabled;

    /** Default: enabled, 5-second window, modest cap. */
    public QueryCoalescer() {
        this(true, Duration.ofSeconds(5), 500);
    }

    public QueryCoalescer(boolean enabled, Duration ttl, long maxSize) {
        this.enabled = enabled;
        this.cache = Caffeine.newBuilder()
                .expireAfterWrite(ttl == null ? Duration.ofSeconds(5) : ttl)
                .maximumSize(maxSize)
                .build();
        log.info(
                "QueryCoalescer initialised: enabled={} ttl={} maxSize={}", enabled, ttl == null ? "5s" : ttl, maxSize);
    }

    public boolean isEnabled() {
        return enabled;
    }

    /**
     * Run {@code exec} under single-flight for {@code key}: the first caller
     * computes, concurrent callers for the same key await + share the result,
     * and it is reused for the TTL window. With coalescing disabled (or a blank
     * key), this is a direct pass-through to {@code exec}.
     *
     * <p>If {@code exec} throws, its caller gets the exception, nothing is cached, and
     * the waiting callers try again, one at a time.
     */
    @SuppressWarnings("unchecked")
    public <T> T coalesce(String key, Supplier<T> exec) {
        if (!enabled || key == null || key.isEmpty()) {
            return exec.get();
        }
        while (true) {
            CompletableFuture<Object> mine = new CompletableFuture<>();
            CompletableFuture<Object> running = inFlight.putIfAbsent(key, mine);
            if (running == null) {
                return (T) lead(key, mine, exec);
            }
            try {
                return (T) running.join();
            } catch (CompletionException e) {
                log.debug("The query this caller waited for failed; trying again", e);
            }
        }
    }

    private Object lead(String key, CompletableFuture<Object> mine, Supplier<?> exec) {
        try {
            // Also finds the result of a query that ended just before this one registered.
            Object result = cache.getIfPresent(key);
            if (result == null) {
                result = exec.get();
                store(key, mine, result);
            }
            inFlight.remove(key, mine);
            mine.complete(result);
            return result;
        } catch (RuntimeException | Error e) {
            inFlight.remove(key, mine);
            mine.completeExceptionally(e);
            throw e;
        }
    }

    /** Skipped when {@link #clear} ran meanwhile: the result may be from before a reload. */
    private synchronized void store(String key, CompletableFuture<Object> mine, Object result) {
        if (result != null && inFlight.get(key) == mine) {
            cache.put(key, result);
        }
    }

    /** Drop all coalesced entries (explicit cache clear / schema reload). */
    public synchronized void clear() {
        inFlight.clear();
        cache.invalidateAll();
    }

    /** Approximate number of live entries (diagnostics / tests). */
    public long size() {
        return cache.estimatedSize();
    }
}
