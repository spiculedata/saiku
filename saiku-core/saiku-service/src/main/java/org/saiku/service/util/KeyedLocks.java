/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.util;

import java.util.Objects;

/**
 * Locks for a read-change-write of one stored document, chosen by its key. Equal keys always share
 * a lock; different keys rarely do. Guards callers in this JVM only.
 */
public final class KeyedLocks {

    private final Object[] locks = new Object[64];

    public KeyedLocks() {
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new Object();
        }
    }

    /** The monitor to synchronize on for {@code key}. Never hold two at once. */
    public Object forKey(String key) {
        return locks[Math.floorMod(Objects.hashCode(key), locks.length)];
    }
}
