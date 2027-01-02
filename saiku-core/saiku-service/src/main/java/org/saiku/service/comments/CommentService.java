/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.comments;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.saiku.service.datasource.DatasourceService;
import org.saiku.service.util.DashboardSidecars;
import org.saiku.service.util.KeyedLocks;
import org.saiku.service.util.RepositoryPaths;
import org.saiku.service.util.StorageLimits;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Per-tile dashboard comments (issue #942), persisted as one JSONL file per
 * dashboard under an internal {@code comments/} area.
 *
 * <p>Mechanics only — read / append / soft-delete + @-mention parsing. The
 * REST layer ({@code CommentResource}) owns identity + authorisation: it calls
 * {@link #canReadDashboard} to gate every operation on the caller's ability to
 * READ the dashboard (reusing the #940 ACL), and checks author/admin before
 * {@link #softDelete}. Storage uses the internal-file API (no ACL of its own),
 * so access is governed solely by that dashboard check — not by where the
 * comments file happens to sit.
 *
 * <p>Writes are full-file read-modify-write (no append primitive exists), under a
 * lock per dashboard (saiku#2749). Safe on one node; nothing guards several nodes
 * that share a datadir.
 */
public class CommentService {

    private static final Logger log = LoggerFactory.getLogger(CommentService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern MENTION = Pattern.compile("@([A-Za-z0-9._-]+)");

    /** Held from reading a dashboard's comments to writing them back. */
    private final KeyedLocks locks = new KeyedLocks();

    private DatasourceService datasourceService;

    public void setDatasourceService(DatasourceService s) {
        this.datasourceService = s;
    }

    /** True if {@code user} can READ {@code dashboardPath} — the gate for every
     *  comment operation. Uses a successful dashboard read as the canRead proxy
     *  (getResourceACL can't be used: it returns null unless canGrant). */
    public boolean canReadDashboard(String dashboardPath, String user, List<String> roles) {
        if (dashboardPath == null || !dashboardPath.endsWith(".saikudash")) {
            return false;
        }
        try {
            String d = datasourceService.getFileData(dashboardPath, user, roles);
            return d != null && !d.isEmpty();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Live (non-deleted) comments for one tile, in insertion order. */
    public List<Comment> list(String dashboardPath, String tileId) {
        List<Comment> out = new ArrayList<>();
        for (Comment c : readAll(dashboardPath)) {
            if (!c.deleted && tileId != null && tileId.equals(c.tileId)) {
                out.add(c);
            }
        }
        return out;
    }

    /** Append a comment authored by {@code author}; @-mentions parsed from body.
     *
     *  <p>#2535: an oversized body ({@code saiku.comments.maxBodyBytes}) or a
     *  dashboard that already holds the configured maximum of live comments
     *  ({@code saiku.comments.maxCount}) raises {@link CommentLimitExceededException}
     *  instead of letting the per-dashboard JSONL file grow without bound.
     *
     *  @throws CommentLimitExceededException when either cap is breached. */
    public Comment add(String dashboardPath, String tileId, String author, String body) {
        synchronized (locks.forKey(RepositoryPaths.normalize(dashboardPath))) {
            return addLocked(dashboardPath, tileId, author, body);
        }
    }

    private Comment addLocked(String dashboardPath, String tileId, String author, String body) {
        long maxBodyBytes = StorageLimits.commentBodyBytes();
        long bodyBytes = body == null ? 0 : body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        if (bodyBytes > maxBodyBytes) {
            throw new CommentLimitExceededException(
                    CommentLimitExceededException.Kind.BODY_TOO_LARGE,
                    "comment exceeds the " + maxBodyBytes + "-byte limit (saiku.comments.maxBodyBytes)");
        }
        List<Comment> existing = readAll(dashboardPath);
        int liveCount = 0;
        for (Comment c : existing) {
            if (!c.deleted) {
                liveCount++;
            }
        }
        int maxCount = StorageLimits.commentMaxCount();
        if (liveCount >= maxCount) {
            throw new CommentLimitExceededException(
                    CommentLimitExceededException.Kind.COUNT_REACHED,
                    "comment count limit reached for this dashboard (" + maxCount + ", saiku.comments.maxCount)");
        }
        Comment c = new Comment();
        c.id = UUID.randomUUID().toString();
        c.tileId = tileId;
        c.author = author;
        c.body = body;
        c.mentions = parseMentions(body);
        c.createdAt = System.currentTimeMillis();
        c.deleted = false;

        existing.add(c);
        writeAll(dashboardPath, existing);
        return c;
    }

    /** Find a comment by id (incl. soft-deleted), or null. */
    public Comment findById(String dashboardPath, String commentId) {
        for (Comment c : readAll(dashboardPath)) {
            if (c.id != null && c.id.equals(commentId)) {
                return c;
            }
        }
        return null;
    }

    /** Soft-delete a comment. Returns false if not found. */
    public boolean softDelete(String dashboardPath, String commentId) {
        synchronized (locks.forKey(RepositoryPaths.normalize(dashboardPath))) {
            return softDeleteLocked(dashboardPath, commentId);
        }
    }

    private boolean softDeleteLocked(String dashboardPath, String commentId) {
        List<Comment> all = readAll(dashboardPath);
        boolean found = false;
        for (Comment c : all) {
            if (c.id != null && c.id.equals(commentId) && !c.deleted) {
                c.deleted = true;
                found = true;
            }
        }
        if (found) {
            writeAll(dashboardPath, all);
        }
        return found;
    }

    /** Delete this dashboard's entire comment file — called when the dashboard
     *  itself is removed so the sidecar JSONL isn't orphaned (#942 cleanup). */
    public void purge(String dashboardPath) {
        try {
            DashboardSidecars.purge(datasourceService, KIND, dashboardPath);
        } catch (RuntimeException e) {
            log.warn("could not purge comments for {}", dashboardPath, e);
        }
    }

    /* --------------------------- internals --------------------------- */

    /** Sidecar kind — the prefix DashboardSidecars names our file with. */
    public static final String KIND = "comments";

    /** Sidecar file for a dashboard. saiku#2550d: keyed by a hash of the exact
     *  path (DashboardSidecars), not the old sanitised flattening that collapsed
     *  {@code a_b/x} and {@code a/b/x} onto one file. Kept for logging + tests. */
    static String commentsPath(String dashboardPath) {
        return DashboardSidecars.path(KIND, dashboardPath);
    }

    static List<String> parseMentions(String body) {
        Set<String> out = new LinkedHashSet<>();
        if (body != null) {
            Matcher m = MENTION.matcher(body);
            while (m.find()) {
                out.add(m.group(1));
            }
        }
        return new ArrayList<>(out);
    }

    private List<Comment> readAll(String dashboardPath) {
        List<Comment> out = new ArrayList<>();
        String raw = DashboardSidecars.read(datasourceService, KIND, dashboardPath);
        if (raw == null || raw.isBlank()) {
            return out;
        }
        for (String line : raw.split("\n")) {
            if (line.isBlank()) {
                continue;
            }
            try {
                out.add(MAPPER.readValue(line, Comment.class));
            } catch (Exception e) {
                log.warn("Skipping unparseable comment line in {}", commentsPath(dashboardPath), e);
            }
        }
        return out;
    }

    private void writeAll(String dashboardPath, List<Comment> comments) {
        StringBuilder sb = new StringBuilder();
        for (Comment c : comments) {
            try {
                sb.append(MAPPER.writeValueAsString(c)).append('\n');
            } catch (Exception e) {
                log.error("Failed to serialise comment {}", c.id, e);
            }
        }
        DashboardSidecars.write(datasourceService, KIND, dashboardPath, sb.toString());
    }
}
