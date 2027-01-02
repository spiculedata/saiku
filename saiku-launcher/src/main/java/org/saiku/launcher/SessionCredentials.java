/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.launcher;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.saiku.service.security.SecretFileStore;

/**
 * Removes the stored sessions when the users they were made for have changed (saiku#2782). A session
 * file holds the roles of a login, so without this it outlives a new admin password or the demo mode.
 */
final class SessionCredentials {

    private static final String MARKER = "sessions.users";

    private SessionCredentials() {}

    /**
     * @param usersFile the external users file, or {@code null} for the one inside the WAR
     * @return the number of removed sessions
     * @throws IOException if sessions of other users may be left; the server must not start with them
     */
    static int removeStale(Path saikuHome, Path usersFile, boolean demoMode) throws IOException {
        Path marker = saikuHome.resolve(MARKER);
        String current = fingerprint(usersFile, demoMode);
        if (Files.isRegularFile(marker) && Files.readString(marker).trim().equals(current)) {
            return 0;
        }
        int removed = 0;
        Path sessions = saikuHome.resolve("sessions");
        if (Files.isDirectory(sessions)) {
            List<Path> files;
            try (Stream<Path> listing = Files.list(sessions)) {
                files = listing.filter(Files::isRegularFile).toList();
            }
            for (Path file : files) {
                Files.delete(file);
                removed++;
            }
        }
        Files.createDirectories(saikuHome);
        Files.writeString(marker, current);
        SecretFileStore.restrict(marker, false);
        return removed;
    }

    /** Comments and the order of the rows do not count. */
    private static String fingerprint(Path usersFile, boolean demoMode) throws IOException {
        Properties users = new Properties();
        if (usersFile != null) {
            try (InputStream in = Files.newInputStream(usersFile)) {
                users.load(in);
            }
        }
        String text = new TreeMap<>(users) + "|" + (usersFile == null ? "bundled" : "external") + "|" + demoMode;
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM without SHA-256", e);
        }
    }
}
