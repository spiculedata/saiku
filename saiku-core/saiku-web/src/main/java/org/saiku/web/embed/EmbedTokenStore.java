/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.web.embed;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.saiku.service.security.SecretFileStore;
import org.saiku.service.util.KeyedLocks;
import org.saiku.service.util.security.Usernames;
import org.saiku.web.share.ContentBinding;
import org.saiku.web.share.TokenIds;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * File-backed store for embed tokens (the {@code <saiku-embed>} Web Component
 * flow), persisted as {@code ${saiku.home}/embed-tokens/<SHA-256 of the token>.json}.
 *
 * <p>Security posture mirrors {@code ShareTokenStore} (saiku#941):
 * <ul>
 *   <li>Token ids are 256-bit {@link SecureRandom} values, Base64URL-encoded —
 *       unguessable; the id is the only secret and carries no claims.</li>
 *   <li>Every id is regex-validated <b>before</b> any filesystem use and the
 *       resolved path is asserted to stay within the token dir — a crafted id
 *       ({@code ../}, separators, encoded slashes) can never escape.</li>
 *   <li>Writes are atomic (temp file + {@code ATOMIC_MOVE}) so a concurrent
 *       read never sees a torn record during a mint/revoke race.</li>
 *   <li>When there is no {@code saiku.home} to persist to (unit tests), it
 *       falls back to an in-memory map.</li>
 * </ul>
 */
public class EmbedTokenStore {

    private static final Logger log = LoggerFactory.getLogger(EmbedTokenStore.class);

    /** URL-safe Base64 alphabet, min length guards against trivially short ids. */
    private static final Pattern TOKEN_ID = Pattern.compile("^[A-Za-z0-9_-]{16,64}$");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Resource kinds the embed surface understands. The mint endpoint rejects
     *  anything outside this set so a typo can never persist a "ghost" kind
     *  that the view endpoint silently ignores. */
    private static final Set<String> ALLOWED_KINDS = Set.of("query", "dashboard", "app", "authoring");

    /** Non-null when persisting to disk; null → use {@link #memory}. */
    private final Path dir;

    /** In-memory fallback for test/no-home runs. */
    private final Map<String, byte[]> memory = new ConcurrentHashMap<>();

    /** One lock per token. A change reads the whole record and writes it back, so changes must not overlap. */
    private final KeyedLocks locks = new KeyedLocks();

    public EmbedTokenStore() {
        this(System.getProperty("saiku.home"));
    }

    /** Visible for tests — pass an explicit home (or null for in-memory). */
    public EmbedTokenStore(String saikuHome) {
        Path d = null;
        if (saikuHome != null && !saikuHome.isBlank()) {
            try {
                d = Paths.get(saikuHome).toAbsolutePath().normalize().resolve("embed-tokens");
                Files.createDirectories(d);
            } catch (IOException e) {
                log.warn("Could not create embed-tokens dir under {} — using in-memory store", saikuHome, e);
                d = null;
            }
        }
        this.dir = d;
        if (d != null) {
            TokenIds.convert(d);
        }
    }

    /**
     * Mint a new token. {@code resourceKind} must be {@code "query"} or
     * {@code "dashboard"}; anything else throws {@link IllegalArgumentException}
     * so a malformed mint cannot land in the store. Defaults the token's
     * {@link EmbedToken#redactionPolicy} to {@code TENANT_DEFAULT} — back-
     * compat overload kept so existing callers don't have to think about
     * the saiku-cloud#940 policy field.
     */
    public EmbedToken create(
            String resourceKind,
            String resourcePath,
            String createdBy,
            List<String> ownerRoles,
            long ttlMillis,
            String label) {
        return create(
                resourceKind,
                resourcePath,
                createdBy,
                ownerRoles,
                ttlMillis,
                label,
                EmbedToken.RedactionPolicy.TENANT_DEFAULT);
    }

    /**
     * saiku-cloud#940 overload — explicit redaction policy. Used by the
     * embed-token mint when the inspector detected PII columns on the
     * resource and the policy must be FORCE_ON.
     */
    public EmbedToken create(
            String resourceKind,
            String resourcePath,
            String createdBy,
            List<String> ownerRoles,
            long ttlMillis,
            String label,
            EmbedToken.RedactionPolicy redactionPolicy) {
        return create(resourceKind, resourcePath, createdBy, ownerRoles, ttlMillis, label, redactionPolicy, null);
    }

    /**
     * saiku#1435 overload — authoring tokens additionally pin a tenant id, which
     * derives the only folder their bearer may create objects in. Required (and
     * shape-validated) for {@code resourceKind == "authoring"}; ignored for
     * every read-only kind so a read token can never be turned into a writer by
     * smuggling a tenantId into the mint request.
     */
    public EmbedToken create(
            String resourceKind,
            String resourcePath,
            String createdBy,
            List<String> ownerRoles,
            long ttlMillis,
            String label,
            EmbedToken.RedactionPolicy redactionPolicy,
            String tenantId) {
        return create(
                resourceKind, resourcePath, createdBy, ownerRoles, ttlMillis, label, redactionPolicy, tenantId, null);
    }

    /** saiku#2536 — mint with the mint-time content binding: {@code
     *  contentSha256} is the hash of the pinned content as read under the
     *  minter's scope (null for cube-pinned kinds — nothing to bind). */
    public EmbedToken create(
            String resourceKind,
            String resourcePath,
            String createdBy,
            List<String> ownerRoles,
            long ttlMillis,
            String label,
            EmbedToken.RedactionPolicy redactionPolicy,
            String tenantId,
            String contentSha256) {
        return create(
                resourceKind,
                resourcePath,
                createdBy,
                ownerRoles,
                ttlMillis,
                label,
                redactionPolicy,
                tenantId,
                contentSha256,
                null);
    }

    public EmbedToken create(
            String resourceKind,
            String resourcePath,
            String createdBy,
            List<String> ownerRoles,
            long ttlMillis,
            String label,
            EmbedToken.RedactionPolicy redactionPolicy,
            String tenantId,
            String contentSha256,
            Map<String, String> referenceSha256) {
        if (resourceKind == null || !ALLOWED_KINDS.contains(resourceKind)) {
            // ALLOWED_KINDS.contains(null) throws NPE on Set.of immutables, so
            // null-check first — defends both the API and the runtime.
            throw new IllegalArgumentException("Unknown resourceKind: " + resourceKind);
        }
        if (resourcePath == null || resourcePath.isBlank()) {
            throw new IllegalArgumentException("resourcePath is required");
        }
        if ("authoring".equals(resourceKind) && !EmbedAuthoringScope.isValidTenantId(tenantId)) {
            // Fail closed at the store boundary: an authoring token with an
            // unusable tenantId would have no derivable scope, and a
            // best-effort fallback would put two tenants in one folder.
            throw new IllegalArgumentException("authoring tokens require a valid tenantId");
        }
        EmbedToken t = new EmbedToken();
        t.token = generateId();
        t.resourceKind = resourceKind;
        t.resourcePath = resourcePath;
        t.createdBy = createdBy;
        t.ownerRolesSnapshot = ownerRoles == null ? List.of() : new ArrayList<>(ownerRoles);
        t.createdAt = System.currentTimeMillis();
        t.redactionPolicy = redactionPolicy == null ? EmbedToken.RedactionPolicy.TENANT_DEFAULT : redactionPolicy;
        t.expiresAt = t.createdAt + ttlMillis;
        t.revoked = false;
        t.label = label;
        t.tenantId = "authoring".equals(resourceKind) ? tenantId : null;
        t.contentSha256 = contentSha256;
        t.referenceSha256 = referenceSha256 == null ? null : new HashMap<>(referenceSha256);
        persist(t);
        return t;
    }

    /** saiku#2536 — bind (or re-arm) a record's content hash. Used by the guest
     *  read path to bind a legacy unbound record on first use. No-op when the
     *  id is unknown. */
    public void bindContentSha256(String id, String sha256Hex) {
        change(id, t -> {
            t.contentSha256 = sha256Hex;
            t.contentChangedByOther = false;
        });
    }

    public void bindReferences(String id, Map<String, String> hashes) {
        change(id, t -> {
            if (t.referenceSha256 == null) {
                t.referenceSha256 = new HashMap<>(hashes);
            }
        });
    }

    /** saiku#2536 — repository save hook (called by
     *  {@code SharedContentBindingListener} after every successful
     *  {@code saveFile}). Cube-pinned kinds ({@code ai}, {@code authoring})
     *  are skipped — their resourcePath names a cube, not a file. When the
     *  writer is the minter, re-arm the binding to the freshly written
     *  content; when anyone else wrote, poison the record. */
    public void onContentSaved(String path, String newSha256Hex, String writer) {
        onContentSaved(path, newSha256Hex, writer, null, (reference, token) -> null);
    }

    public void onContentSaved(
            String path,
            String newSha256Hex,
            String writer,
            String content,
            BiFunction<String, EmbedToken, String> readReference) {
        if (path == null) {
            return;
        }
        String normalized = ContentBinding.normalizePath(path);
        for (EmbedToken t : listAll()) {
            if ("authoring".equals(t.resourceKind) || "ai".equals(t.resourceKind)) {
                continue;
            }
            boolean primary = normalized.equals(ContentBinding.normalizePath(t.resourcePath));
            boolean referenced = t.referenceSha256 != null && t.referenceSha256.containsKey(normalized);
            if (!primary && !referenced) {
                continue;
            }
            change(t.token, fresh -> applySave(fresh, normalized, path, newSha256Hex, writer, content, readReference));
        }
    }

    private static void applySave(
            EmbedToken t,
            String normalized,
            String path,
            String newSha256Hex,
            String writer,
            String content,
            BiFunction<String, EmbedToken, String> readReference) {
        boolean primary = normalized.equals(ContentBinding.normalizePath(t.resourcePath));
        boolean referenced = t.referenceSha256 != null && t.referenceSha256.containsKey(normalized);
        boolean owner = Usernames.sameUser(writer, t.createdBy);
        if (primary && owner) {
            t.contentSha256 = newSha256Hex;
            t.contentChangedByOther = false;
            if (content != null && ("dashboard".equals(t.resourceKind) || "app".equals(t.resourceKind))) {
                t.referenceSha256 = ContentBinding.refreshReferenceHashes(
                        t.resourceKind, content, t.referenceSha256, reference -> readReference.apply(reference, t));
                if (t.referencesChangedByOther != null) {
                    t.referencesChangedByOther.retainAll(t.referenceSha256.keySet());
                }
            }
        } else if (primary) {
            t.contentChangedByOther = true;
            log.warn(
                    "Embedded content {} was written by '{}' but its token was minted by '{}' — the token"
                            + " is refused until re-minted (saiku#2536)",
                    path,
                    writer,
                    t.createdBy);
        }
        if (referenced) {
            if (owner) {
                t.referenceSha256 = new HashMap<>(t.referenceSha256);
                t.referenceSha256.put(normalized, newSha256Hex);
                if (t.referencesChangedByOther != null) {
                    t.referencesChangedByOther.remove(normalized);
                }
            } else {
                if (t.referencesChangedByOther == null) {
                    t.referencesChangedByOther = new HashSet<>();
                }
                t.referencesChangedByOther.add(normalized);
            }
        }
    }

    /** Apply {@code edit} to the current record and store it. False if the id is unknown. */
    private boolean change(String id, Consumer<EmbedToken> edit) {
        if (!isValidId(id)) {
            return false;
        }
        synchronized (locks.forKey(TokenIds.of(id))) {
            EmbedToken t = find(id);
            if (t == null) {
                return false;
            }
            edit.accept(t);
            persist(t);
            return true;
        }
    }

    /** A successful delete or move can replace a bound path without a save event. */
    public void onContentChangedWithoutSave(String path, String writer) {
        if (path == null) {
            return;
        }
        String normalized = ContentBinding.normalizePath(path);
        for (EmbedToken t : listAll()) {
            if ("authoring".equals(t.resourceKind) || "ai".equals(t.resourceKind)) {
                continue;
            }
            if (Usernames.sameUser(writer, t.createdBy)) {
                continue;
            }
            boolean primary = normalized.equals(ContentBinding.normalizePath(t.resourcePath));
            boolean referenced = t.referenceSha256 != null && t.referenceSha256.containsKey(normalized);
            if (primary || referenced) {
                change(t.token, fresh -> {
                    if (primary) {
                        fresh.contentChangedByOther = true;
                    }
                    if (referenced) {
                        if (fresh.referencesChangedByOther == null) {
                            fresh.referencesChangedByOther = new HashSet<>();
                        }
                        fresh.referencesChangedByOther.add(normalized);
                    }
                });
            }
        }
    }

    /** The record of a token that somebody presents, or null if it is malformed, unknown or unreadable. */
    public EmbedToken load(String token) {
        if (TokenIds.isId(token)) {
            return null; // an id is not a token
        }
        EmbedToken found = find(token);
        if (found != null) {
            found.token = token;
        }
        return found;
    }

    /** The record of a token, or of an id from {@link #listAll}; for managing tokens, not for access. */
    public EmbedToken find(String tokenOrId) {
        if (!isValidId(tokenOrId)) {
            return null;
        }
        String id = TokenIds.of(tokenOrId);
        try {
            byte[] stored = null;
            if (dir == null) {
                stored = memory.get(id);
            } else {
                Path f = safeResolve(id);
                if (f != null && Files.exists(f)) {
                    stored = Files.readAllBytes(f);
                }
            }
            return stored == null ? null : MAPPER.readValue(stored, EmbedToken.class);
        } catch (IOException e) {
            log.warn("Unreadable embed-token record {}", id, e);
            return null;
        }
    }

    /** All tokens minted by {@code owner} (includes revoked/expired — caller filters). */
    public List<EmbedToken> listByOwner(String owner) {
        List<EmbedToken> all = listAll();
        List<EmbedToken> out = new ArrayList<>();
        for (EmbedToken t : all) {
            if (Usernames.sameUser(owner, t.createdBy)) {
                out.add(t);
            }
        }
        return out;
    }

    /** Every token in the store (admin view). Their {@code token} is the id, for {@link #revoke}. */
    public List<EmbedToken> listAll() {
        List<EmbedToken> out = new ArrayList<>();
        if (dir == null) {
            memory.keySet().forEach(id -> out.add(find(id)));
            return out;
        }
        try (var stream = Files.list(dir)) {
            stream.filter(p -> p.getFileName().toString().endsWith(".json")).forEach(p -> {
                try {
                    out.add(MAPPER.readValue(p.toFile(), EmbedToken.class));
                } catch (IOException e) {
                    log.warn("Skipping unreadable embed-token {}", p, e);
                }
            });
        } catch (IOException e) {
            log.warn("Could not list embed-tokens dir {}", dir, e);
        }
        return out;
    }

    /** Soft-revoke a token. Returns false if the id is unknown. Idempotent. */
    public boolean revoke(String id) {
        return change(id, t -> t.revoked = true);
    }

    /* --------------------------- internals --------------------------- */

    private void persist(EmbedToken t) {
        String id = TokenIds.of(t.token);
        try {
            byte[] stored = TokenIds.stored(t, id);
            if (dir == null) {
                memory.put(id, stored);
                return;
            }
            Path target = safeResolve(id);
            if (target == null) {
                throw new IllegalStateException("Refusing to persist token with unsafe id");
            }
            SecretFileStore.writeOwnerOnly(target, stored);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to persist embed token", e);
        }
    }

    /** Resolve {@code <id>.json} strictly within {@link #dir}; null if it escapes. */
    private Path safeResolve(String id) {
        Path resolved = dir.resolve(id + ".json").normalize();
        if (!resolved.startsWith(dir)) {
            log.warn("Refusing embed-token path that escapes the store dir: {}", id);
            return null;
        }
        return resolved;
    }

    private static boolean isValidId(String id) {
        return id != null && TOKEN_ID.matcher(id).matches();
    }

    private static String generateId() {
        byte[] buf = new byte[32];
        new SecureRandom().nextBytes(buf);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(buf);
    }
}
