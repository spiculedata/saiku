/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.olap.ai.ask;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

/** saiku#2585: owner binding, per-principal cap and global cap of the pending-call store. */
public class McpPendingCallStoreTest {

    private static final Duration TTL = Duration.ofMinutes(15);

    private final AtomicLong clock = new AtomicLong(0);

    private McpPendingCallStore<String> store(int capacity, int perPrincipal) {
        return new McpPendingCallStore<>(TTL, capacity, perPrincipal, clock::get);
    }

    @Test
    public void ownerTakesTheirOwnEntryExactlyOnce() {
        McpPendingCallStore<String> s = store(100, 10);
        String id = s.put("alice", "payload");
        assertNotNull(id);
        assertEquals("payload", s.take(id, "alice"));
        assertNull("a decided entry is gone", s.take(id, "alice"));
    }

    @Test
    public void anotherPrincipalGetsUnknownAndTheEntryStaysForTheOwner() {
        McpPendingCallStore<String> s = store(100, 10);
        String id = s.put("alice", "payload");

        assertNull("bob must get the same answer as a missing id", s.take(id, "bob"));
        assertNull("a missing id answers null too", s.take("no-such-id", "bob"));
        assertEquals("bob's probe must not remove alice's entry", 1, s.size());
        assertEquals("payload", s.take(id, "alice"));
    }

    @Test
    public void perPrincipalCapRefusesTheEleventhParkWhileAnotherUserCanStillPark() {
        McpPendingCallStore<String> s = store(100, 10);
        for (int i = 0; i < 10; i++) {
            assertNotNull("park " + i + " fits under the per-principal cap", s.put("alice", "p" + i));
        }
        assertNull("the 11th park for alice is refused (fail closed)", s.put("alice", "p10"));
        assertNotNull("bob is not blocked by alice's pending calls", s.put("bob", "b0"));
        assertEquals(11, s.size());
    }

    @Test
    public void globalCapStillAppliesAsABackstop() {
        McpPendingCallStore<String> s = store(3, 10);
        assertNotNull(s.put("alice", "a"));
        assertNotNull(s.put("bob", "b"));
        assertNotNull(s.put("carol", "c"));
        assertNull("the global cap refuses a fourth park from anyone", s.put("dave", "d"));
    }

    @Test
    public void blankOwnerCannotPark() {
        McpPendingCallStore<String> s = store(100, 10);
        assertNull(s.put(null, "p"));
        assertNull(s.put(" ", "p"));
    }

    @Test
    public void expiredEntriesFreeThePerPrincipalSlotsAndAnswerUnknown() {
        McpPendingCallStore<String> s = store(100, 1);
        String id = s.put("alice", "p");
        assertNull("alice is at her cap", s.put("alice", "q"));
        clock.addAndGet(TTL.toNanos());
        assertNull("an expired entry answers unknown", s.take(id, "alice"));
        assertNotNull("expiry frees alice's slot", s.put("alice", "q"));
    }
}
