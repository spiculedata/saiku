/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.olap.ai.ask;

import java.time.Duration;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * saiku#2585: in-memory hold for model-chosen outbound MCP tool calls awaiting user confirmation.
 * When the chained-ask loop pauses on a tool the MODEL picked (and the server is not pre-trusted),
 * the call's payload and the chain's continuation state park here under an opaque id; the ask
 * response carries that id to the client, and the approve/decline endpoints resolve it.
 *
 * <p>Bounded by design — a pending call is a held request state, not durable data:
 *
 * <ul>
 *   <li><strong>TTL:</strong> an entry older than {@code ttl} (default 15 minutes) is dead; the
 *       approve/decline endpoints answer "unknown or expired". A chain whose user walked away must
 *       not keep server memory — or the option to fire an old tool call — alive indefinitely.</li>
 *   <li><strong>Owner binding:</strong> every entry records the principal whose ask parked it.
 *       {@link #take} resolves an id only for that same principal; anyone else gets exactly the
 *       answer a missing id gets, and the entry stays put, so a wrong-user probe can neither learn
 *       that the id exists nor approve or decline someone else's call. Admins get no bypass.</li>
 *   <li><strong>Per-principal cap:</strong> at most {@code perPrincipalCapacity} live entries per
 *       principal (default 10), checked first, so one user cannot fill the store and block
 *       everyone else's confirmations.</li>
 *   <li><strong>Global cap:</strong> at most {@code capacity} entries at once (default 100), kept
 *       as a backstop. A full store refuses the new pending state (fail-closed: the call is never
 *       sent) rather than evicting an older one that a user may be about to approve.</li>
 *   <li><strong>One decision:</strong> {@link #take} removes the entry, so a payload is decided
 *       exactly once — approve-after-decline (or vice versa) is simply "unknown".</li>
 * </ul>
 *
 * <p>Thread-safe (concurrent map + per-entry expiry). Not clustered: a pending id resolved against
 * a different instance answers "unknown", which is the honest answer for a state that only ever
 * existed on the instance that served the original ask.
 *
 * @param <T> the parked payload (the pending call plus its chain-continuation state).
 */
final class McpPendingCallStore<T> {

    private static final Duration DEFAULT_TTL = Duration.ofMinutes(15);
    private static final int DEFAULT_CAPACITY = 100;
    private static final int DEFAULT_PER_PRINCIPAL_CAPACITY = 10;

    private final Duration ttl;
    private final int capacity;
    private final int perPrincipalCapacity;
    private final java.util.function.LongSupplier nanoClock;

    private final ConcurrentHashMap<String, Entry<T>> entries = new ConcurrentHashMap<>();

    private record Entry<T>(T payload, String owner, long expiresAtNanos) {}

    McpPendingCallStore() {
        this(DEFAULT_TTL, DEFAULT_CAPACITY, DEFAULT_PER_PRINCIPAL_CAPACITY, System::nanoTime);
    }

    /** Injectable ttl / caps / clock — tests drive expiry and capacity deterministically. */
    McpPendingCallStore(
            Duration ttl, int capacity, int perPrincipalCapacity, java.util.function.LongSupplier nanoClock) {
        this.ttl = ttl == null ? DEFAULT_TTL : ttl;
        this.capacity = Math.max(1, capacity);
        this.perPrincipalCapacity = Math.max(1, perPrincipalCapacity);
        this.nanoClock = nanoClock == null ? (java.util.function.LongSupplier) System::nanoTime : nanoClock;
    }

    /**
     * Park {@code payload} for {@code owner} under a fresh opaque id. Returns the id, or {@code null}
     * when the owner already holds {@code perPrincipalCapacity} live entries, the store is at its
     * global capacity, or the owner is blank. The caller must treat null as "confirmation
     * unavailable, call not sent".
     */
    synchronized String put(String owner, T payload) {
        if (owner == null || owner.isBlank()) {
            return null;
        }
        purge();
        long owned =
                entries.values().stream().filter(e -> e.owner().equals(owner)).count();
        if (owned >= perPrincipalCapacity) {
            return null;
        }
        if (entries.size() >= capacity) {
            return null;
        }
        String id = java.util.UUID.randomUUID().toString();
        entries.put(id, new Entry<>(payload, owner, nanoClock.getAsLong() + ttl.toNanos()));
        return id;
    }

    /**
     * Remove and return the payload for {@code id} if {@code owner} parked it. Returns null when
     * the id is unknown, expired, already decided, or belongs to another principal. A mismatched
     * owner leaves the entry in place, so the real owner can still decide it.
     */
    synchronized T take(String id, String owner) {
        if (id == null || id.isBlank() || owner == null || owner.isBlank()) {
            return null;
        }
        Entry<T> e = entries.get(id);
        if (e == null || !e.owner().equals(owner)) {
            return null; // another principal's id answers exactly like a missing one
        }
        entries.remove(id);
        if (nanoClock.getAsLong() >= e.expiresAtNanos()) {
            return null; // expired between park and decision — same answer as "unknown"
        }
        return e.payload();
    }

    /** Number of live (unexpired) entries — diagnostics and tests. */
    synchronized int size() {
        purge();
        return entries.size();
    }

    /** Drop every expired entry. Called on put/size; lazy so no timer thread is needed. */
    private void purge() {
        long now = nanoClock.getAsLong();
        Iterator<Map.Entry<String, Entry<T>>> it = entries.entrySet().iterator();
        while (it.hasNext()) {
            if (now >= it.next().getValue().expiresAtNanos()) {
                it.remove();
            }
        }
    }
}
