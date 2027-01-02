/*
 *   Copyright 2026 Spicule Ltd
 *
 *   Licensed under the Apache License, Version 2.0 (the "License");
 *   you may not use this file except in compliance with the License.
 *   You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 *   Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *   See the License for the specific language governing permissions and
 *   limitations under the License.
 */
package org.saiku.service.user;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.saiku.repository.AclEntry;
import org.saiku.repository.RepositoryException;
import org.saiku.service.datasource.IDatasourceManager;

/**
 * Where a user's preferences live in the repository, and the rules for merging an update into them.
 *
 * <p>saiku#1868: the UI had no account-level place to remember a per-user decision, so things like
 * "I have seen the onboarding tour" lived in {@code localStorage} and replayed on every new browser,
 * machine or private window. That is per-BROWSER, not per-person.
 *
 * <p>Kept deliberately small and dumb: a flat JSON object of client-defined keys, stored per user.
 * The server does not interpret the contents — it owns only *whose* preferences these are, which is
 * the part a client cannot be trusted with.
 */
public final class UserPreferences {

    /** Hard ceiling on the stored document, so a client cannot use this as free storage. */
    public static final int MAX_BYTES = 64 * 1024;

    private UserPreferences() {}

    /**
     * Repository path holding {@code username}'s preferences.
     *
     * <p>The username is NOT taken from the request — the caller resolves it from the security
     * context — but it is still sanitised here, because a username containing {@code ../} would
     * otherwise let one account's preferences escape its own home.
     */
    public static String pathFor(String username) {
        return "/homes/" + encode(username) + "/.preferences.json";
    }

    /**
     * The document to read for {@code username}, or null if there is none. Versions before saiku#2786
     * mapped every unusual character to {@code _}; such a document is still found, unless its path is
     * the home of the user who really has that name.
     */
    public static String read(IDatasourceManager repository, String username) {
        String data = readFile(repository, pathFor(username));
        String earlier = earlierName(username);
        if ((data != null && !data.isBlank()) || earlier.equals(encode(username)) || earlier.isEmpty()) {
            return data;
        }
        AclEntry home = repository.getACL("/homes/" + earlier, "admin", List.of("ROLE_ADMIN"));
        if (home != null && home.getOwner() != null) {
            return data;
        }
        return readFile(repository, "/homes/" + earlier + "/.preferences.json");
    }

    private static String readFile(IDatasourceManager repository, String path) {
        try {
            return repository.getInternalFileData(path);
        } catch (RepositoryException e) {
            return null; // absent: every account before its first write
        }
    }

    /**
     * Percent-encodes everything outside a conservative allowlist, so the result is a single path
     * segment and two usernames never share one. Dots are allowed because email logins need them, but
     * not first or repeated: no segment may read as a parent reference.
     */
    static String encode(String username) {
        if (username == null || username.isBlank()) {
            throw new IllegalArgumentException("username is required to resolve preferences");
        }
        if (username.chars().noneMatch(c -> isSafe((char) c) && c != '_' && c != '.')) {
            throw new IllegalArgumentException("username has no usable characters");
        }
        StringBuilder out = new StringBuilder(username.length());
        char previous = '.';
        for (char c : username.toCharArray()) {
            if (isSafe(c) && !(c == '.' && previous == '.')) {
                out.append(c);
            } else {
                for (byte b : String.valueOf(c).getBytes(StandardCharsets.UTF_16BE)) {
                    out.append(String.format("%%%02X", b));
                }
            }
            previous = c;
        }
        return out.toString();
    }

    private static String earlierName(String username) {
        StringBuilder out = new StringBuilder(username.length());
        for (char c : username.toCharArray()) {
            out.append(isSafe(c) ? c : '_');
        }
        return out.toString().replaceAll("\\.{2,}", ".").replaceAll("^\\.+", "");
    }

    private static boolean isSafe(char c) {
        return (c >= 'a' && c <= 'z')
                || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9')
                || c == '-'
                || c == '_'
                || c == '.'
                || c == '@';
    }
}
