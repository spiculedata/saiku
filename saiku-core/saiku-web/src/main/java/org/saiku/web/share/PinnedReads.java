/*
 *   Copyright 2027 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.web.share;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

/**
 * The files one guest request has read, by normalised path. Each file is read once, so the text that
 * is checked against the link's hash is the text that is parsed and run (saiku#2783). Belongs to one
 * request, which one thread serves.
 */
public final class PinnedReads {

    private final Map<String, String> contents = new HashMap<>();
    private boolean bound;

    /** Forget what was read before the check of the binding. */
    public void restart() {
        contents.clear();
        bound = false;
    }

    /** From here on only files that have been checked may be used. */
    public void bind() {
        bound = true;
    }

    /** The text of {@code path}, or null if it cannot be read. */
    public String read(String path, Function<String, String> reader) {
        String key = ContentBinding.normalizePath(path);
        if (contents.containsKey(key)) {
            return contents.get(key);
        }
        String content;
        try {
            content = reader.apply(path);
        } catch (RuntimeException e) {
            content = null;
        }
        contents.put(key, content);
        return content;
    }

    /** True if {@code path} may be run: it was checked and readable, or nothing binds this request. */
    public boolean isUsable(String path) {
        return !bound || contents.get(ContentBinding.normalizePath(path)) != null;
    }

    /** What was read from {@code path}, or null. */
    public String get(String path) {
        return contents.get(ContentBinding.normalizePath(path));
    }
}
