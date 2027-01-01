/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.web.rest.resources.share;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.List;
import java.util.Map;
import org.saiku.service.datasource.DatasourceService;
import org.saiku.service.olap.ai.AiSavedQueryRequest;
import org.saiku.web.rest.resources.AiQueryResource;
import org.saiku.web.rest.resources.dashboards.Dashboard;
import org.saiku.web.rest.resources.dashboards.DashboardTile;
import org.saiku.web.rest.resources.dashboards.TileQuery;
import org.saiku.web.security.share.ShareTokenAuthFilter.ShareGuestDetails;
import org.saiku.web.service.SessionService;
import org.saiku.web.share.ContentBinding;
import org.saiku.web.share.ShareToken;
import org.saiku.web.share.ShareTokenStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * The ONLY data surface an account-free share guest can reach (issue #941).
 * Reachable only with a valid {@code ROLE_SHARE_GUEST} established by
 * {@link ShareTokenAuthFilter}; the Spring Security rules forbid that role
 * everywhere else, so a guest cannot hit {@code /ai/query}, drill-through,
 * other dashboards, the repository, or the mint endpoints.
 *
 * <p>The dashboard the guest may see is pinned by the token (read from the
 * Authentication details, never from client input). Tile queries run under the
 * share owner's data scope via {@link SessionService#runAs} — a delegation by
 * someone who held GRANT — so the guest sees exactly what was shared, but with
 * no ability to author a query or widen the cube.
 *
 * <p><b>saiku#2536 — the link binds CONTENT, not only a path.</b> The pinned
 * dashboard is re-read on every view and its tile queries run under the
 * minter's roles, so a collaborator with {@code WRITE} on the shared object
 * could otherwise swap a tile for a saved query the minter can read and read
 * the result through the link. The mint-time content hash (plus the
 * changed-by-other flag recorded by the repository save hook) is enforced
 * before anything is served or executed: content that no longer matches the
 * binding, or that anyone other than the minter has written since minting,
 * is refused with {@code 409 CONTENT_CHANGED}. The minter's own edits re-arm
 * the binding (see {@code SharedContentBindingListener}), so iterating on a
 * shared dashboard never breaks its links.
 */
@Path("/saiku/share/view")
public class ShareViewResource {

    private static final Logger log = LoggerFactory.getLogger(ShareViewResource.class);
    private static final ObjectMapper MAPPER =
            new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    /** Settings the back end does not interpret but the guest's page draws with. Not the refresh
     *  interval: the page loads each tile once. */
    private static final List<String> DISPLAY_SETTINGS =
            List.of("chartOptions", "conditionalFormat", "columnFormats", "sparkline");

    private DatasourceService datasourceService;
    private SessionService sessionService;
    private AiQueryResource aiQueryResource;
    /** saiku#2536 — resolves the minted record the token names, for the
     *  content binding (and the legacy first-use binding). */
    private ShareTokenStore shareTokenStore;

    public void setDatasourceService(DatasourceService s) {
        this.datasourceService = s;
    }

    public void setSessionService(SessionService s) {
        this.sessionService = s;
    }

    public void setAiQueryResource(AiQueryResource r) {
        this.aiQueryResource = r;
    }

    public void setShareTokenStore(ShareTokenStore s) {
        this.shareTokenStore = s;
    }

    /** The pinned dashboard's layout, so the viewer can render its tiles. */
    @GET
    @Path("/dashboard")
    @Produces(MediaType.APPLICATION_JSON)
    public Response dashboard() {
        ShareGuestDetails g = guest();
        if (g == null) {
            return invalid();
        }
        Response conflict = contentBindingError(g);
        if (conflict != null) {
            return harden(conflict);
        }
        JsonNode dash = loadLayout(g);
        if (dash == null) {
            return harden(Response.status(Response.Status.NOT_FOUND)
                    .entity(Map.of("status", "NOT_FOUND", "error", "Shared dashboard is no longer available"))
                    .type(MediaType.APPLICATION_JSON)
                    .build());
        }
        return harden(Response.ok(dash).type(MediaType.APPLICATION_JSON).build());
    }

    /** Run a single tile's authored query under the owner's scope. The guest
     *  supplies no query body — only the tile id, which must belong to the
     *  pinned dashboard. */
    @POST
    @Path("/tile/{tileId}/query")
    @Produces(MediaType.APPLICATION_JSON)
    public Response tileQuery(@PathParam("tileId") String tileId) {
        ShareGuestDetails g = guest();
        if (g == null) {
            return invalid();
        }
        Response conflict = contentBindingError(g);
        if (conflict != null) {
            return harden(conflict);
        }
        Dashboard dash = loadDashboard(g);
        if (dash == null || dash.layout == null || dash.layout.tiles == null) {
            return invalid();
        }
        DashboardTile tile = null;
        for (DashboardTile t : dash.layout.tiles) {
            if (tileId.equals(t.id)) {
                tile = t;
                break;
            }
        }
        if (tile == null || tile.query == null) {
            return harden(Response.status(Response.Status.NOT_FOUND)
                    .entity(Map.of("status", "NOT_FOUND", "error", "No such queryable tile"))
                    .type(MediaType.APPLICATION_JSON)
                    .build());
        }
        final TileQuery q = tile.query;
        try {
            // Execute under the share owner's identity (Mondrian role + JCR
            // file ACL). The query comes from the stored dashboard, never the
            // client, so the guest cannot pivot the cube or read raw data.
            Response result = sessionService.runAs(g.ownerUser, g.ownerRoles, () -> {
                if ("inline".equals(q.kind) && q.body != null) {
                    return aiQueryResource.executeAi(q.body, "records");
                } else if ("reference".equals(q.kind) && q.path != null) {
                    if (!g.reads.isUsable(q.path)) {
                        return ContentBinding.conflict();
                    }
                    AiSavedQueryRequest sreq = new AiSavedQueryRequest();
                    sreq.setPath(q.path);
                    sreq.setCheckedContent(g.reads.get(q.path));
                    return aiQueryResource.executeSaved(sreq, "records");
                }
                return Response.status(Response.Status.BAD_REQUEST)
                        .entity(Map.of("status", "VALIDATION_ERROR", "error", "Tile has no runnable query"))
                        .type(MediaType.APPLICATION_JSON)
                        .build();
            });
            return harden(result);
        } catch (RuntimeException e) {
            log.warn("share-view tile query failed for {}", tileId, e);
            return harden(Response.serverError()
                    .entity(Map.of("status", "ERROR", "error", "Tile query failed"))
                    .type(MediaType.APPLICATION_JSON)
                    .build());
        }
    }

    /* --------------------------- helpers ---------------------------- */

    /**
     * saiku#2536 — enforce the mint-time content binding BEFORE anything from
     * the pinned dashboard is served or executed. Reads the content once (as
     * the owner) and compares it against the binding recorded on the token:
     * <ul>
     *   <li>{@code contentChangedByOther} — a non-minter has saved the shared
     *       object since minting → 409, even if the bytes now match the
     *       pinned hash again;</li>
     *   <li>{@code contentSha256} set and the hash differs → 409;</li>
     *   <li>{@code contentSha256} null (a legacy record, minted before the
     *       binding existed) → if the file has not been written since,
     *       bind it to the current content once, then
     *       serve. This closes the window for pre-upgrade links on their
     *       first post-upgrade read.</li>
     * </ul>
     * Returns null when the read may proceed (or when the content itself is
     * unreadable — the caller's existing null-content handling applies).
     */
    private Response contentBindingError(ShareGuestDetails g) {
        ShareToken t = shareTokenStore == null ? null : shareTokenStore.load(g.token);
        if (t == null) {
            // The filter validated this token a moment ago; a concurrent
            // revoke must not turn a missing record into a data read. Refuse.
            return ContentBinding.conflict();
        }
        if (t.contentChangedByOther) {
            log.warn(
                    "refusing share read of {} — content was written by someone other than the minter"
                            + " (saiku#2536)",
                    t.dashboardPath);
            return ContentBinding.conflict();
        }
        // Read the content as the owner; loadDashboard gets this same text (saiku#2783).
        g.reads.restart();
        g.reads.bind();
        String raw = read(g, g.dashboardPath);
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        if (t.contentSha256 == null) {
            // Made before the binding existed.
            if (!ContentBinding.unchangedSince(
                    datasourceService, g.dashboardPath, t.createdAt, g.ownerUser, g.ownerRoles)) {
                log.warn(
                        "refusing share read of {} - the link has no content hash and the file has been written"
                                + " since it was made (saiku#2783)",
                        t.dashboardPath);
                return ContentBinding.conflict();
            }
            shareTokenStore.bindContentSha256(g.token, ContentBinding.sha256Hex(raw));
        } else if (!ContentBinding.matches(t.contentSha256, raw)) {
            log.warn(
                    "refusing share read of {} — content no longer matches the minted binding (saiku#2536)",
                    t.dashboardPath);
            return ContentBinding.conflict();
        }
        if (t.referenceSha256 == null) {
            final long mintedAt = t.createdAt;
            shareTokenStore.bindReferences(
                    g.token,
                    ContentBinding.legacyReferenceHashes(
                            "dashboard",
                            raw,
                            path -> read(g, path),
                            path -> ContentBinding.unchangedSince(
                                    datasourceService, path, mintedAt, g.ownerUser, g.ownerRoles)));
            t = shareTokenStore.load(g.token);
        }
        if (t.referencesChangedByOther != null && !t.referencesChangedByOther.isEmpty()) {
            return ContentBinding.conflict();
        }
        if (!ContentBinding.referencesMatch(t.referenceSha256, path -> read(g, path))) {
            return ContentBinding.conflict();
        }
        return null;
    }

    /** The dashboard as the guest gets it: the fields the back end knows, plus the display settings. */
    private JsonNode loadLayout(ShareGuestDetails g) {
        String raw = readDashboard(g);
        Dashboard dash = parseDashboard(g, raw);
        if (dash == null) {
            return null;
        }
        JsonNode layout = MAPPER.valueToTree(dash);
        try {
            JsonNode stored = MAPPER.readTree(raw).path("layout").path("tiles");
            JsonNode tiles = layout.path("layout").path("tiles");
            for (int i = 0; i < tiles.size(); i++) {
                for (String setting : DISPLAY_SETTINGS) {
                    if (tiles.get(i) instanceof ObjectNode tile
                            && stored.path(i).hasNonNull(setting)) {
                        tile.set(setting, stored.get(i).get(setting));
                    }
                }
            }
        } catch (JsonProcessingException e) {
            return null; // cannot happen: the same text has just been parsed
        }
        return layout;
    }

    private Dashboard loadDashboard(ShareGuestDetails g) {
        return parseDashboard(g, readDashboard(g));
    }

    /** The stored text of the pinned dashboard, or null. */
    private String readDashboard(ShareGuestDetails g) {
        // Defence-in-depth: re-assert the pinned path is a dashboard at the
        // trust boundary. The suffix is enforced at mint time, but the guest
        // read path must not blindly read+parse an arbitrary stored path even
        // though it's server-held (token-pinned) and traversal-guarded
        // downstream by resolveWithinDatadir (#941 hardening).
        if (g.dashboardPath == null || !g.dashboardPath.endsWith(".saikudash")) {
            return null;
        }
        // Read the dashboard file as the owner — the token authorises viewing
        // exactly this one dashboard, so the owner's ACL is the right scope.
        return read(g, g.dashboardPath);
    }

    private static Dashboard parseDashboard(ShareGuestDetails g, String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        try {
            return MAPPER.readValue(raw, Dashboard.class);
        } catch (Exception e) {
            log.error("shared dashboard {} is unparseable", g.dashboardPath, e);
            return null;
        }
    }

    /** A file as the owner sees it; the same text for the whole request. */
    private String read(ShareGuestDetails g, String path) {
        return g.reads.read(path, p -> datasourceService.getFileData(p, g.ownerUser, g.ownerRoles));
    }

    /** The guest details the filter pinned to the request, or null if absent. */
    private ShareGuestDetails guest() {
        Authentication auth = SecurityContextHolder.getContext() == null
                ? null
                : SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getDetails() instanceof ShareGuestDetails) {
            return (ShareGuestDetails) auth.getDetails();
        }
        return null;
    }

    private static Response invalid() {
        return harden(Response.status(Response.Status.UNAUTHORIZED)
                .entity(Map.of("status", "SHARE_INVALID", "error", "Share link is invalid or expired."))
                .type(MediaType.APPLICATION_JSON)
                .build());
    }

    /**
     * Defence-in-depth response headers on EVERY guest reply (issue #941
     * hardening). Share links are account-free and render owner-authored
     * content, so we:
     * <ul>
     *   <li>{@code X-Content-Type-Options: nosniff} — a browser must not MIME-
     *       sniff a JSON body (which can carry text-tile HTML, image URLs,
     *       member captions) and execute it as HTML → blocks stored XSS at the
     *       guest;</li>
     *   <li>{@code X-Frame-Options: DENY} + {@code CSP frame-ancestors 'none'}
     *       — no clickjacking of the guest viewer;</li>
     *   <li>{@code Referrer-Policy: no-referrer} — the share token lives in the
     *       viewer URL; never leak it via {@code Referer} on outbound links/
     *       images;</li>
     *   <li>{@code Cache-Control: no-store} — shared business data is never
     *       cached by proxies or browser history.</li>
     * </ul>
     */
    private static Response harden(Response r) {
        return Response.fromResponse(r)
                .header("X-Content-Type-Options", "nosniff")
                .header("X-Frame-Options", "DENY")
                .header("Content-Security-Policy", "frame-ancestors 'none'")
                .header("Referrer-Policy", "no-referrer")
                .header("Cache-Control", "no-store, max-age=0")
                .build();
    }
}
