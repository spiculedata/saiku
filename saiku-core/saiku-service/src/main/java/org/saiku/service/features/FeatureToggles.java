/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.features;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Per-role on/off switches for the main UI features (saiku#2618).
 *
 * <p>One JSON document at {@code ${saiku.home}/feature-toggles.json} holds, per
 * {@link FeatureCatalogue feature key}, the list of Spring roles the feature is
 * granted to. The semantics are restriction-only, so an absent config file means
 * "everything on for everyone" and an existing install keeps working until an
 * admin turns something down:
 *
 * <ul>
 *   <li>feature absent from the config, or a null grant — <b>unrestricted</b>:
 *       every authenticated user;</li>
 *   <li>{@code "roles": []} — <b>admins only</b>;</li>
 *   <li>{@code "roles": ["ROLE_X", ...]} — admins plus the listed roles.</li>
 * </ul>
 *
 * <p>ROLE_ADMIN (the wired {@code adminRoles} list of {@code UserService}) always
 * passes every check — the admin panel must stay reachable for an admin — and the
 * feature toggles can only ever narrow what the Spring Security chain already
 * granted: they never grant a role the caller does not hold.
 *
 * <p>Reads re-scan the file when its mtime changes (the {@code AgentSpaceRegistry}
 * pattern); writes are atomic (temp file + move) and sorted, so the diff in git or
 * in an ops review is stable. {@link #isEnabled} is called on every gated REST
 * request, so the cached snapshot is swapped atomically and never re-read on the
 * hot path unless the file changed.
 */
public final class FeatureToggles {

    private static final Logger log = LoggerFactory.getLogger(FeatureToggles.class);

    private static final ObjectMapper WRITE_MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final FileTime UNREADABLE_MTIME = FileTime.fromMillis(Long.MIN_VALUE);

    /** The admin superuser authority — the wired {@code adminRoles} of {@code UserService}
     *  is exactly {@code ROLE_ADMIN}; admins are never feature-denied. */
    public static final String ADMIN_AUTHORITY = "ROLE_ADMIN";

    private static final class Snapshot {
        final Map<String, List<String>> grants;
        final FileTime mtime;
        final boolean unreadable;

        Snapshot(Map<String, List<String>> grants, FileTime mtime, boolean unreadable) {
            this.grants = grants;
            this.mtime = mtime;
            this.unreadable = unreadable;
        }
    }

    private final Path file;
    private final AtomicReference<Snapshot> snapshot = new AtomicReference<>(new Snapshot(Map.of(), null, false));

    public FeatureToggles(Path file) {
        this.file = Objects.requireNonNull(file, "file");
    }

    public FeatureToggles(String file) {
        this(Path.of(Objects.requireNonNull(file, "file")));
    }

    public Path getFile() {
        return file;
    }

    /* ------------------------------- reads ------------------------------- */

    /**
     * The stored grant for a feature key: {@code null} when the feature is
     * unrestricted (absent from the config or null roles), otherwise the
     * (unmodifiable, possibly empty) role list. Unknown keys read as
     * unrestricted — the stored config can never accidentally disable a
     * feature the catalogue doesn't know.
     */
    public List<String> grantOf(String key) {
        if (FeatureCatalogue.of(key) == null) {
            return null;
        }
        Snapshot current = refresh();
        if (current.unreadable) {
            return List.of();
        }
        List<String> roles = current.grants.get(key);
        if (roles == null) {
            return null;
        }
        return Collections.unmodifiableList(roles);
    }

    /** Every configured grant, keyed by feature key (unmodifiable; unrestricted keys are absent). */
    public Map<String, List<String>> allGrants() {
        Snapshot current = refresh();
        if (current.unreadable) {
            Map<String, List<String>> denied = new LinkedHashMap<>();
            for (FeatureCatalogue feature : FeatureCatalogue.values()) {
                denied.put(feature.key, List.of());
            }
            return Collections.unmodifiableMap(denied);
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(current.grants));
    }

    /**
     * Whether the caller's Spring authorities see the feature. Admins always
     * pass — {@code ROLE_ADMIN} is the wired {@code adminRoles} list of
     * {@code UserService}, and the admin panel must stay reachable for an
     * admin. An unrestricted feature passes for everyone. Otherwise the caller
     * must hold at least one granted role. Never grants on a null or empty
     * authority set beyond the unrestricted case.
     */
    public boolean isEnabled(String key, Set<String> authorities) {
        List<String> roles = grantOf(key);
        if (roles == null) {
            return true;
        }
        if (authorities == null || authorities.isEmpty()) {
            return false;
        }
        if (authorities.contains(ADMIN_AUTHORITY)) {
            return true;
        }
        for (String role : roles) {
            if (authorities.contains(role)) {
                return true;
            }
        }
        return false;
    }

    /* ------------------------------- writes ------------------------------ */

    /**
     * Replace the whole grant map. Keys not in {@link FeatureCatalogue} are
     * rejected by the caller (the admin resource validates); this layer stores
     * what it is given, atomically, and rescans. {@code grants} maps a feature
     * key to its role list or {@code null} for unrestricted; null-valued and
     * absent keys are dropped from the file so an unrestricted install carries
     * no dead config.
     *
     * @return the grants actually stored (sorted, null-free)
     * @throws IOException when the file cannot be written (the caller answers
     *     500 and nothing is half-applied — the previous file still stands)
     */
    public synchronized Map<String, List<String>> save(Map<String, List<String>> grants) throws IOException {
        Map<String, List<String>> clean = new TreeMap<>();
        if (grants != null) {
            for (Map.Entry<String, List<String>> e : grants.entrySet()) {
                if (e.getValue() == null) {
                    continue;
                }
                List<String> sorted = new ArrayList<>(new TreeSet<>(e.getValue()));
                clean.put(e.getKey(), sorted);
            }
        }
        Map<String, Object> features = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> entry : clean.entrySet()) {
            features.put(entry.getKey(), Map.of("roles", entry.getValue()));
        }
        Map<String, Object> doc = Map.of("features", features);
        Path parent = file.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        Path tmp = Files.createTempFile(parent, file.getFileName().toString() + ".", ".tmp");
        try {
            Files.writeString(tmp, WRITE_MAPPER.writeValueAsString(doc), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
        // Force the next read to pick the new file up even if its mtime granularity
        // hides the write from the signature check.
        snapshot.set(scan());
        log.info("Feature toggles saved ({} configured) -> {}", clean.size(), file);
        return Collections.unmodifiableMap(clean);
    }

    /* ------------------------------- scanning ---------------------------- */

    private Snapshot refresh() {
        Snapshot current = snapshot.get();
        FileTime mtime = mtimeOf();
        if (mtime == null) {
            // No file: unrestricted. Cache that only if we previously had a file
            // (it was deleted) or never loaded one — cheap no-op otherwise.
            if (current.mtime != null) {
                Snapshot empty = new Snapshot(Map.of(), null, false);
                snapshot.compareAndSet(current, empty);
                return empty;
            }
            return current;
        }
        if (current.mtime != null && current.mtime.equals(mtime)) {
            return current;
        }
        Snapshot next = scan();
        snapshot.compareAndSet(current, next);
        return snapshot.get();
    }

    private FileTime mtimeOf() {
        try {
            return Files.getLastModifiedTime(file);
        } catch (NoSuchFileException e) {
            return null;
        } catch (IOException | SecurityException e) {
            return UNREADABLE_MTIME;
        }
    }

    private Snapshot scan() {
        FileTime mtime = mtimeOf();
        if (mtime == null) {
            return new Snapshot(Map.of(), null, false);
        }
        if (UNREADABLE_MTIME.equals(mtime)) {
            log.error("Feature toggles file metadata unreadable; denying non-admins: {}", file);
            return new Snapshot(Map.of(), mtime, true);
        }
        try {
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            JsonNode doc = WRITE_MAPPER.readTree(raw);
            Map<String, List<String>> grants = new LinkedHashMap<>();
            JsonNode features = doc == null ? null : doc.get("features");
            if (features == null || !features.isObject()) {
                throw new IOException("Expected an object at features");
            }
            var fields = features.fields();
            while (fields.hasNext()) {
                var e = fields.next();
                if (e.getValue() == null || e.getValue().isNull()) {
                    continue;
                }
                if (!e.getValue().isObject()) {
                    throw new IOException("Expected grant object for " + e.getKey());
                }
                JsonNode roles = e.getValue().get("roles");
                if (roles == null) {
                    throw new IOException("Missing roles for " + e.getKey());
                }
                if (roles.isNull()) {
                    continue;
                }
                if (!roles.isArray()) {
                    throw new IOException("Expected roles array for " + e.getKey());
                }
                List<String> list = new ArrayList<>();
                for (JsonNode role : roles) {
                    if (role != null && role.isTextual()) {
                        String value = role.asText();
                        if (value != null && !value.isBlank()) {
                            list.add(value.trim());
                        }
                    } else {
                        throw new IOException("Expected role string for " + e.getKey());
                    }
                }
                grants.put(e.getKey(), List.copyOf(list));
            }
            return new Snapshot(Collections.unmodifiableMap(grants), mtime, false);
        } catch (IOException | RuntimeException e) {
            log.error("Feature toggles file unreadable; denying non-admins: {} ({})", file, e.toString());
            return new Snapshot(Map.of(), mtime, true);
        }
    }
}
