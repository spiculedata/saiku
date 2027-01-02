/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.web.rest.resources.embed;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.saiku.repository.AclEntry;
import org.saiku.service.datasource.DatasourceService;
import org.saiku.service.user.UserService;
import org.saiku.service.util.security.Usernames;
import org.saiku.web.embed.EmbedAuthoringScope;
import org.saiku.web.embed.EmbedPublicGrant;
import org.saiku.web.embed.EmbedPublicRegistry;
import org.saiku.web.embed.EmbedToken;
import org.saiku.web.embed.EmbedTokenStore;
import org.saiku.web.schedule.OwnerIdentityResolver;
import org.saiku.web.service.SessionService;
import org.saiku.web.share.ContentBinding;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Owner-facing CRUD for the {@code <saiku-embed>} surface:
 *
 * <ul>
 *   <li>{@code POST /saiku/api/embed/tokens} — mint a token for one query or
 *       dashboard. Requires a logged-in user who can GRANT the target.</li>
 *   <li>{@code GET /saiku/api/embed/tokens} — list the caller's tokens (or
 *       all, if admin).</li>
 *   <li>{@code DELETE /saiku/api/embed/tokens/{id}} — revoke a token (creator
 *       / admin / current-GRANT holder may revoke).</li>
 *   <li>{@code POST /saiku/api/embed/public} — flip a resource publicly
 *       embeddable.</li>
 *   <li>{@code GET /saiku/api/embed/public} — list the caller's public
 *       grants (or all, if admin).</li>
 *   <li>{@code DELETE /saiku/api/embed/public} — revoke a public grant.</li>
 * </ul>
 *
 * <p>Everything here sits behind {@code isFullyAuthenticated()} — the guest
 * read surface ({@link EmbedViewResource}) is the only place tokens / public
 * grants are consumed. Mirrors {@code ShareTokenResource} (saiku#941) in
 * authorisation posture: only a user with GRANT on the resource may mint /
 * publicly-grant, only the creator / admin / current-GRANT holder may revoke.
 */
@Path("/saiku/api/embed")
public class EmbedTokenResource {

    private static final Logger log = LoggerFactory.getLogger(EmbedTokenResource.class);

    // Same conservative defaults as share: leaked links should expire on a
    // human timescale, and an account can't be allowed to mint forever.
    private static final long DEFAULT_TTL_HOURS = 72; // 3 days
    private static final long MAX_TTL_HOURS = 720; // 30 days
    private static final int MAX_ACTIVE_TOKENS_PER_USER = 200;
    private static final int MAX_PUBLIC_GRANTS_PER_USER = 200;

    private EmbedTokenStore tokenStore;
    private EmbedPublicRegistry publicRegistry;
    private DatasourceService datasourceService;
    private SessionService sessionService;
    private UserService userService;
    /** saiku-cloud#940. Resolves a resource's bound cubes + walks their
     *  AiSchemas for {@code saiku.semantic.pii=true} annotations. Optional —
     *  when null (Spring bean missing, stub context), the PII gate is a
     *  no-op and the surrounding GRANT check remains the load-bearing
     *  security check. */
    private org.saiku.web.embed.EmbedPiiInspector piiInspector;

    public void setTokenStore(EmbedTokenStore s) {
        this.tokenStore = s;
    }

    public void setPublicRegistry(EmbedPublicRegistry r) {
        this.publicRegistry = r;
    }

    public void setDatasourceService(DatasourceService s) {
        this.datasourceService = s;
    }

    public void setSessionService(SessionService s) {
        this.sessionService = s;
    }

    public void setUserService(UserService s) {
        this.userService = s;
    }

    public void setPiiInspector(org.saiku.web.embed.EmbedPiiInspector i) {
        this.piiInspector = i;
    }

    /* ---------------------------- tokens ---------------------------- */

    /** Resolves the owner the way the guest filter does each time a link is opened. */
    private OwnerIdentityResolver ownerResolver;

    public void setOwnerResolver(OwnerIdentityResolver r) {
        this.ownerResolver = r;
    }

    /** The guest filter refuses a embed token whose owner is not an enabled account in the user list. */
    private Response ownerError(String username) {
        if (ownerResolver == null || ownerResolver.resolve(username).present()) {
            return null;
        }
        return Response.status(Response.Status.CONFLICT)
                .entity(Map.of(
                        "status",
                        "NO_ACCOUNT",
                        "error",
                        "Embed tokens need an account in the user list. Ask an administrator to add one"
                                + " with your username."))
                .type(MediaType.APPLICATION_JSON)
                .build();
    }

    /** Repository paths start with a slash, and the guest filter compares them that way. A cube id does not. */
    private static String storedPath(String kind, String path) {
        boolean file = "query".equals(kind) || "dashboard".equals(kind) || "app".equals(kind);
        return file && path != null && !path.isBlank() && !path.startsWith("/") ? "/" + path : path;
    }

    public static class MintRequest {
        public String resourceKind;
        public String resourcePath;
        public Integer ttlHours;
        public String label;
        /** saiku#1435 — required for {@code resourceKind="authoring"}: the
         *  tenant whose folder the token's bearer may create objects in. The
         *  scope is derived from it server-side, so a bad value fails the mint
         *  rather than silently widening (or sharing) a write scope. */
        public String tenantId;
    }

    @POST
    @Path("/tokens")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response mint(MintRequest body) {
        if (body == null) {
            return badRequest("body", "request body required");
        }
        String kind = body.resourceKind;
        String path = storedPath(kind, body.resourcePath);
        // saiku#1435: an authoring token without a usable tenantId has no
        // derivable write scope, so the mint fails HERE rather than at request
        // time — a token that cannot scope itself should never reach the store.
        if ("authoring".equals(kind) && !EmbedAuthoringScope.isValidTenantId(body.tenantId)) {
            return badRequest(
                    "tenantId", "authoring tokens require a tenantId (letters, digits, '-' and '_'; max 64 chars)");
        }
        Response kindError = validateKindAndPath(kind, path);
        if (kindError != null) return kindError;

        String username = currentUsername();
        List<String> roles = currentRoles();

        // AI-kind tokens pin a cube (not a repository file), so the file-ACL grant check
        // doesn't apply. Gate on admin only for v1 — a follow-up can add cube-level ACLs.
        // saiku#1435: authoring tokens pin a cube too, and are the writing kind,
        // so they stay admin-only until cube-level ACLs exist.
        if ("ai".equals(kind) || "authoring".equals(kind)) {
            if (!isAdmin(roles)) {
                return forbidden(kind + " embed tokens require admin privileges");
            }
        } else if (!hasGrant(path, username, roles)) {
            return forbidden("You don't have permission to embed this resource");
        }

        Response ownerError = ownerError(username);
        if (ownerError != null) {
            return ownerError;
        }

        long ttlHours = body.ttlHours == null ? DEFAULT_TTL_HOURS : body.ttlHours;
        if (ttlHours <= 0) {
            return badRequest("ttlHours", "ttlHours must be positive");
        }
        ttlHours = Math.min(ttlHours, MAX_TTL_HOURS);

        long active = tokenStore.listByOwner(username).stream()
                .filter(t -> t.isValid(System.currentTimeMillis()))
                .count();
        if (active >= MAX_ACTIVE_TOKENS_PER_USER) {
            return Response.status(429)
                    .entity(Map.of("status", "LIMIT", "error", "Too many active embed tokens; revoke some first"))
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        }

        // saiku-cloud#940 mint-time PII gate. Determines the redaction
        // posture the read path will apply. PII-touching resources get
        // FORCE_ON so a token minted at a workspace's relaxed default tier
        // still gets max-strength redaction on individual sensitive
        // resources. Non-PII resources stay TENANT_DEFAULT — the surrounding
        // tier setting controls the policy as before.
        EmbedToken.RedactionPolicy redaction = EmbedToken.RedactionPolicy.TENANT_DEFAULT;
        if (piiInspector != null) {
            org.saiku.web.embed.EmbedPiiInspector.Result inspection = piiInspector.inspect(kind, path, username, roles);
            if (inspection.referencesPii) {
                redaction = EmbedToken.RedactionPolicy.FORCE_ON;
                log.info(
                        "embed-token mint elevated to FORCE_ON (PII on {}): kind={} path={} by={} cubes={}",
                        inspection.fellOpenForUnresolvable ? "unresolvable resource" : "annotated columns",
                        kind,
                        path,
                        username,
                        inspection.cubeIds);
            }
        }
        ContentBinding.Snapshot binding = mintedContent(kind, path, username, roles);
        EmbedToken t = tokenStore.create(
                kind,
                path,
                username,
                roles,
                ttlHours * 3600_000L,
                body.label,
                redaction,
                body.tenantId,
                binding.contentSha256(),
                binding.referenceSha256());
        log.info(
                "embed-token minted token=<redacted:{}> kind={} path={} by={} ttlHours={} redaction={}",
                t.token.length(),
                kind,
                path,
                username,
                ttlHours,
                t.redactionPolicy);
        return Response.ok(Map.of(
                        "status",
                        "OK",
                        "token",
                        t.token,
                        "resourceKind",
                        kind,
                        "resourcePath",
                        path,
                        "redactionPolicy",
                        t.redactionPolicy.name(),
                        "tenantId",
                        t.tenantId == null ? "" : t.tenantId,
                        "expiresAt",
                        t.expiresAt))
                .type(MediaType.APPLICATION_JSON)
                .build();
    }

    @GET
    @Path("/tokens")
    @Produces(MediaType.APPLICATION_JSON)
    public Response listTokens(@QueryParam("all") @DefaultValue("false") boolean all) {
        String username = currentUsername();
        List<EmbedToken> tokens =
                (all && isAdmin(currentRoles())) ? tokenStore.listAll() : tokenStore.listByOwner(username);
        List<Map<String, Object>> out = new ArrayList<>();
        for (EmbedToken t : tokens) {
            // "token" is the id to revoke it with, not the token (saiku#2802). Never return the
            // owner role snapshot — internal data-scope state, not API data.
            // 10 entries — Map.of's max overload. New fields go through
            // Map.ofEntries below.
            out.add(Map.of(
                    "token", t.token,
                    "resourceKind", t.resourceKind,
                    "resourcePath", t.resourcePath,
                    "createdBy", t.createdBy,
                    "createdAt", t.createdAt,
                    "expiresAt", t.expiresAt,
                    "revoked", t.revoked,
                    "label", t.label == null ? "" : t.label,
                    "active", t.isValid(System.currentTimeMillis()),
                    // saiku-cloud#940. So admins can audit which tokens have
                    // FORCE_ON without re-running the inspector.
                    "redactionPolicy",
                            t.redactionPolicy == null
                                    ? EmbedToken.RedactionPolicy.TENANT_DEFAULT.name()
                                    : t.redactionPolicy.name()));
        }
        return Response.ok(out).type(MediaType.APPLICATION_JSON).build();
    }

    @DELETE
    @Path("/tokens/{id}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response revokeToken(@PathParam("id") String id) {
        EmbedToken t = tokenStore.find(id);
        if (t == null) {
            return Response.status(Response.Status.NOT_FOUND)
                    .entity(Map.of("status", "NOT_FOUND", "error", "Unknown embed token"))
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        }
        String username = currentUsername();
        List<String> roles = currentRoles();
        boolean canManage = Usernames.sameUser(username, t.createdBy)
                || isAdmin(roles)
                || hasGrant(t.resourcePath, username, roles);
        if (!canManage) {
            return forbidden("You can't revoke this embed token");
        }
        tokenStore.revoke(id);
        log.info("embed-token revoked kind={} path={} by={}", t.resourceKind, t.resourcePath, username);
        return Response.ok(Map.of("status", "OK"))
                .type(MediaType.APPLICATION_JSON)
                .build();
    }

    /* --------------------------- public ----------------------------- */

    public static class GrantRequest {
        public String resourceKind;
        public String resourcePath;
        public String label;
    }

    @POST
    @Path("/public")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response grantPublic(GrantRequest body) {
        // saiku#1305 — fail closed: when the deployment disables anonymous public
        // embeds (saiku.embed.allowPublic=false), refuse to mint any new public
        // grant. Pairs with EmbedAuthFilter ignoring existing grants while off.
        if (!EmbedPublicRegistry.publicEmbedsEnabled()) {
            return forbidden("Public embed grants are disabled on this deployment (saiku.embed.allowPublic=false).");
        }
        if (body == null) {
            return badRequest("body", "request body required");
        }
        String kind = body.resourceKind;
        String path = storedPath(kind, body.resourcePath);
        // saiku#1435: Creator Mode is never public. An authoring grant would hand
        // anonymous visitors a write scope with no tenant to attribute it to.
        if ("authoring".equals(kind)) {
            return forbidden("Authoring embeds cannot be made public — mint a scoped token instead.");
        }
        Response kindError = validateKindAndPath(kind, path);
        if (kindError != null) return kindError;

        String username = currentUsername();
        List<String> roles = currentRoles();
        if (!hasGrant(path, username, roles)) {
            return forbidden("You don't have permission to make this resource public");
        }
        Response ownerError = ownerError(username);
        if (ownerError != null) {
            return ownerError;
        }

        // saiku-cloud#940 — refuse public grants on PII-touching resources.
        // Anonymous-public read is the highest-blast-radius surface on the
        // embed: a public-grant means literally anyone with the URL can
        // read the cellset on an attacker-controlled host page. We
        // categorically refuse rather than try to redact post-hoc.
        if (piiInspector != null) {
            org.saiku.web.embed.EmbedPiiInspector.Result inspection = piiInspector.inspect(kind, path, username, roles);
            if (inspection.referencesPii) {
                log.info(
                        "embed-public REFUSED (PII on {}): kind={} path={} by={} cubes={}",
                        inspection.fellOpenForUnresolvable ? "unresolvable resource" : "annotated columns",
                        kind,
                        path,
                        username,
                        inspection.cubeIds);
                return badRequest(
                        "resourcePath",
                        "Resource references PII-annotated columns; public grants are forbidden. "
                                + "Mint a scoped token (POST /tokens) instead — its redaction policy "
                                + "is automatically elevated to FORCE_ON for PII resources.");
            }
        }

        // Cap public grants per user too — leaked anonymous read is the most
        // dangerous surface and we shouldn't let one account flood the
        // registry.
        long owned = publicRegistry.listByOwner(username).size();
        if (owned >= MAX_PUBLIC_GRANTS_PER_USER) {
            return Response.status(429)
                    .entity(Map.of("status", "LIMIT", "error", "Too many public grants; revoke some first"))
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        }

        ContentBinding.Snapshot binding = mintedContent(kind, path, username, roles);
        EmbedPublicGrant g = publicRegistry.grant(
                kind, path, username, roles, body.label, binding.contentSha256(), binding.referenceSha256());
        log.info("embed-public granted kind={} path={} by={}", kind, path, username);
        return Response.ok(Map.of(
                        "status", "OK",
                        "resourceKind", g.resourceKind,
                        "resourcePath", g.resourcePath,
                        "grantedAt", g.grantedAt))
                .type(MediaType.APPLICATION_JSON)
                .build();
    }

    @GET
    @Path("/public")
    @Produces(MediaType.APPLICATION_JSON)
    public Response listPublic(@QueryParam("all") @DefaultValue("false") boolean all) {
        String username = currentUsername();
        List<EmbedPublicGrant> grants =
                (all && isAdmin(currentRoles())) ? publicRegistry.listAll() : publicRegistry.listByOwner(username);
        List<Map<String, Object>> out = new ArrayList<>();
        for (EmbedPublicGrant g : grants) {
            out.add(Map.of(
                    "resourceKind", g.resourceKind,
                    "resourcePath", g.resourcePath,
                    "grantedBy", g.grantedBy,
                    "grantedAt", g.grantedAt,
                    "label", g.label == null ? "" : g.label));
        }
        return Response.ok(out).type(MediaType.APPLICATION_JSON).build();
    }

    @DELETE
    @Path("/public")
    @Produces(MediaType.APPLICATION_JSON)
    public Response revokePublic(@QueryParam("kind") String kind, @QueryParam("path") String path) {
        Response kindError = validateKindAndPath(kind, path);
        if (kindError != null) return kindError;
        // A grant made before 4.13.3 can still be stored without the leading slash.
        if (publicRegistry.lookup(kind, path) == null) {
            path = storedPath(kind, path);
        }
        EmbedPublicGrant existing = publicRegistry.lookup(kind, path);
        if (existing == null) {
            return Response.status(Response.Status.NOT_FOUND)
                    .entity(Map.of("status", "NOT_FOUND", "error", "No public grant for that resource"))
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        }
        String username = currentUsername();
        List<String> roles = currentRoles();
        boolean canManage =
                Usernames.sameUser(username, existing.grantedBy) || isAdmin(roles) || hasGrant(path, username, roles);
        if (!canManage) {
            return forbidden("You can't revoke this public grant");
        }
        publicRegistry.revoke(kind, path);
        log.info("embed-public revoked kind={} path={} by={}", kind, path, username);
        return Response.ok(Map.of("status", "OK"))
                .type(MediaType.APPLICATION_JSON)
                .build();
    }

    /* --------------------------- helpers ---------------------------- */

    /**
     * saiku#2536 — the mint-time content binding: SHA-256 of the pinned
     * content as read under the minter's scope. The token/grant is then bound
     * to WHAT was shared, not only to its path — content written by anyone
     * else is refused at the guest read instead of executed under the
     * minter's roles. Cube-pinned kinds ({@code ai}, {@code authoring}) have
     * no file content to bind; unreadable content binds null (the record
     * behaves like a legacy one: it binds on first use).
     */
    private ContentBinding.Snapshot mintedContent(String kind, String path, String username, List<String> roles) {
        if ("ai".equals(kind) || "authoring".equals(kind)) {
            return new ContentBinding.Snapshot(null, null);
        }
        try {
            String raw = datasourceService.getFileData(path, username, roles);
            return ContentBinding.snapshot(
                    kind, raw, reference -> datasourceService.getFileData(reference, username, roles));
        } catch (RuntimeException e) {
            log.warn("could not read {} at embed mint — record starts unbound", path, e);
            return new ContentBinding.Snapshot(null, null);
        }
    }

    /** Common kind+path validation for mint, grant, revoke. */
    private static Response validateKindAndPath(String kind, String path) {
        if (kind == null || kind.isBlank()) {
            return badRequest("resourceKind", "resourceKind required");
        }
        if (!"query".equals(kind)
                && !"dashboard".equals(kind)
                && !"ai".equals(kind)
                && !"app".equals(kind)
                && !"authoring".equals(kind)) {
            return badRequest("resourceKind", "resourceKind must be 'query', 'dashboard', 'ai', 'app', or 'authoring'");
        }
        if (path == null || path.isBlank()) {
            return badRequest("resourcePath", "resourcePath required");
        }
        // Defence-in-depth: a query token must end .saiku, a dashboard token
        // .saikudash, an app token .saikuapp. The view endpoint also checks this
        // but the mint layer is the right place to reject bad data before it
        // ever lands in the store.
        if ("query".equals(kind) && !path.endsWith(".saiku")) {
            return badRequest("resourcePath", "query resourcePath must end .saiku");
        }
        if ("dashboard".equals(kind) && !path.endsWith(".saikudash")) {
            return badRequest("resourcePath", "dashboard resourcePath must end .saikudash");
        }
        if ("app".equals(kind) && !path.endsWith(".saikuapp")) {
            return badRequest("resourcePath", "app resourcePath must end .saikuapp");
        }
        // For kind="ai" the resourcePath is a cube ID — connection/catalog/schema/cubeName.
        // Sanity-check the shape so the view endpoint's downstream parseCubeId can't be
        // handed something that would look like a file path (with slashes) but isn't a cube.
        // saiku#1435: kind="authoring" pins a cube the same way.
        if ("ai".equals(kind) || "authoring".equals(kind)) {
            String[] parts = path.split("/");
            if (parts.length != 4 || java.util.Arrays.stream(parts).anyMatch(String::isBlank)) {
                return badRequest("resourcePath", "ai resourcePath must be connection/catalog/schema/cubeName");
            }
            if (path.endsWith(".saiku") || path.endsWith(".saikudash")) {
                return badRequest("resourcePath", "cube reference resourcePath must not carry a file extension");
            }
        }
        return null;
    }

    private boolean hasGrant(String path, String username, List<String> roles) {
        // datasourceService.getResourceACL returns null unless the caller can
        // GRANT the resource — same gate the share-token mint uses (#940 +
        // #941). Treating the ACL surface uniformly here means a future
        // permission-system change ports automatically.
        if (datasourceService == null) return false;
        try {
            AclEntry acl = datasourceService.getResourceACL(path, username, roles);
            return acl != null;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private boolean isAdmin(List<String> roles) {
        if (roles == null || userService == null) return false;
        List<String> admin = userService.getAdminRoles();
        if (admin == null) return false;
        for (String r : roles) {
            if (admin.contains(r)) return true;
        }
        return false;
    }

    private String currentUsername() {
        if (sessionService == null) return null;
        Object u = sessionService.getAllSessionObjects().get("username");
        // A plain Basic request has no Saiku session, so the session has no username for it.
        return u == null ? org.saiku.web.rest.util.SessionRoles.currentUsername() : u.toString();
    }

    // saiku#1752: roles come from the single authoritative SecurityContextHolder reader, not the
    // lazily-seeded session "roles" map (see SessionRoles / saiku#1747). ROLE_EMBED_GUEST is carried
    // as a SecurityContextHolder authority on the guest principal, so it resolves here identically.
    private List<String> currentRoles() {
        return org.saiku.web.rest.util.SessionRoles.currentRoles();
    }

    private static Response badRequest(String field, String message) {
        return Response.status(Response.Status.BAD_REQUEST)
                .entity(Map.of("status", "VALIDATION_ERROR", "field", field, "error", message))
                .type(MediaType.APPLICATION_JSON)
                .build();
    }

    private static Response forbidden(String message) {
        return Response.status(Response.Status.FORBIDDEN)
                .entity(Map.of("status", "FORBIDDEN", "error", message))
                .type(MediaType.APPLICATION_JSON)
                .build();
    }
}
