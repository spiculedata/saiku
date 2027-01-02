/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.schedule.delivery;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * Ties an export job to the content of its query (saiku#2793). The job runs with its owner's rights, so
 * it must not run what someone else has written into the file since an administrator scheduled it.
 */
public final class ExportSourcePin {

    static final String FIELD = "savedQuerySha256";

    private ExportSourcePin() {}

    /**
     * A copy of the payload that names the content the query has now.
     *
     * @param read reads a repository file as the caller
     * @throws IllegalArgumentException if the payload names no query that the caller can read
     */
    public static Map<String, Object> pin(Map<String, Object> payload, UnaryOperator<String> read) {
        Object source = payload == null ? null : payload.get("source");
        String path = ExportSourceSpec.fromPayload(source).savedQueryPath();
        String content;
        try {
            content = read.apply(path);
        } catch (RuntimeException e) {
            content = null;
        }
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("the saved query at " + path + " cannot be read");
        }
        Map<String, Object> pinnedSource = new HashMap<>();
        ((Map<?, ?>) source).forEach((key, value) -> pinnedSource.put(String.valueOf(key), value));
        pinnedSource.put(FIELD, sha256(content));
        Map<String, Object> pinned = new HashMap<>(payload);
        pinned.put("source", pinnedSource);
        return pinned;
    }

    static boolean matches(ExportSourceSpec spec, String content) {
        return sha256(content).equals(spec.savedQuerySha256());
    }

    private static String sha256(String content) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM without SHA-256", e);
        }
    }
}
