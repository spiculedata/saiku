/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.web.rest.resources;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.security.RolesAllowed;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.olap4j.CellSet;
import org.saiku.olap.dto.resultset.AbstractBaseCell;
import org.saiku.olap.dto.resultset.CellDataSet;
import org.saiku.olap.dto.resultset.MemberCell;
import org.saiku.olap.query2.ThinQuery;
import org.saiku.olap.util.OlapResultSetUtil;
import org.saiku.olap.util.SaikuProperties;
import org.saiku.service.async.AsyncQueryHandle;
import org.saiku.service.async.AsyncQueryService;
import org.saiku.service.mail.MailSender;
import org.saiku.service.olap.ThinQueryService;
import org.saiku.service.olap.ai.AiCell;
import org.saiku.service.olap.ai.AiCubeMetadataService;
import org.saiku.service.olap.ai.AiCubeRef;
import org.saiku.service.olap.ai.AiCubeSummary;
import org.saiku.service.olap.ai.AiFilterSelection;
import org.saiku.service.olap.ai.AiPiiException;
import org.saiku.service.olap.ai.AiQueryMetadata;
import org.saiku.service.olap.ai.AiQueryRequest;
import org.saiku.service.olap.ai.AiQueryResponse;
import org.saiku.service.olap.ai.AiReturnsResolver;
import org.saiku.service.olap.ai.AiSchema;
import org.saiku.service.olap.ai.AiSchemaConverter;
import org.saiku.service.olap.ai.AiValidationException;
import org.saiku.service.olap.ai.OlapAiCubeMetadataService;
import org.saiku.service.olap.ai.ask.AiAskApi;
import org.saiku.service.olap.ai.ask.AiAskService;
import org.saiku.service.olap.ai.ask.DashboardSpec;
import org.saiku.web.security.ratelimit.ClientIpResolver;
import org.saiku.web.util.JdbcCleanup;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * Phase-1 AI-friendly query endpoint. Agent posts a typed
 * {@link AiQueryRequest}; the converter validates names against the live
 * schema, builds an MDX-mode ThinQuery, and ThinQueryService executes it.
 * Agents never see MDX directly (the generated MDX is echoed back in
 * {@code metadata.generatedMdx} for human debugging, but normal agent
 * flows ignore it).
 */
@Path("/saiku/api/ai")
public class AiQueryResource {

    private static final Logger log = LoggerFactory.getLogger(AiQueryResource.class);
    private static final ObjectMapper MAPPER =
            new ObjectMapper().setSerializationInclusion(JsonInclude.Include.NON_NULL);

    private ThinQueryService thinQueryService;
    private AiCubeMetadataService cubeMetadataService;
    private AsyncQueryService asyncQueryService;
    /** Wired for the saved-query resolver (POST /query/saved). The
     *  resolver loads a .saiku file from the JCR, deserialises it to a
     *  ThinQuery, executes it, and returns the same AiQueryResponse
     *  shape inline tiles already render. */
    private org.saiku.service.datasource.DatasourceService datasourceService;

    private org.saiku.web.service.SessionService sessionService;
    /** saiku#1920 — gates the full (unredacted) agent-space record. */
    private org.saiku.service.user.UserService userService;

    public void setUserService(org.saiku.service.user.UserService s) {
        this.userService = s;
    }
    /**
     * Phase 2: optional natural-language ask layer. When set, {@code POST /ai/ask} is enabled
     * (otherwise it returns 503 "not configured"). Held as {@code null} when no Spring wiring
     * supplies one — the rest of the resource is unaffected.
     */
    private AiAskService askService;

    public void setAskService(AiAskService s) {
        this.askService = s;
    }

    /**
     * saiku#1430 — certified-query catalogue backing {@code GET /ai/certified} and {@code POST
     * /ai/certified/{id}/run}. Held as {@code null} when unwired; every certified endpoint then
     * answers with an empty catalogue rather than 500, mirroring the skills / spaces posture.
     */
    private org.saiku.service.olap.ai.ask.CertifiedQueryRegistry certifiedQueries;

    public void setCertifiedQueries(org.saiku.service.olap.ai.ask.CertifiedQueryRegistry registry) {
        this.certifiedQueries = registry;
    }

    /**
     * Task 3 (NL email-draft slice): mail-configured gate for the {@code EMAIL_DRAFT} ask outcome.
     * Wired to the same {@code mailSender} bean {@link org.saiku.web.email.EmailResource} uses for
     * its own health check — held as {@code null} when no Spring wiring supplies one, in which
     * case {@link #mailConfigured()} fails closed (never hands the user an un-sendable draft).
     */
    private MailSender mailSender;

    public void setMailSender(MailSender mailSender) {
        this.mailSender = mailSender;
    }

    /** True only when a real mail transport is wired and configured — mirrors {@code
     *  EmailResource#health()}'s check exactly, so the two surfaces can never disagree. */
    private boolean mailConfigured() {
        return mailSender != null && mailSender.isConfigured();
    }

    /**
     * saiku#1151: per-caller call-rate cap on the cost-bearing ask endpoint.
     * Default budget; replace via {@link #setAskRateLimiter} (Spring wiring or
     * tests). Size caps live in {@code AiAskGuard}.
     *
     * <p>saiku#1913: production injects the {@code aiQueryAskRateLimiter} SINGLETON (a
     * {@code shared(...)} store) — this per-request bean holding a per-request limiter is exactly
     * the shape that made the cap silently never trip.
     */
    private org.saiku.web.security.ratelimit.AiRateLimiter askRateLimiter =
            new org.saiku.web.security.ratelimit.AiRateLimiter();

    public void setAskRateLimiter(org.saiku.web.security.ratelimit.AiRateLimiter l) {
        this.askRateLimiter = l;
    }

    /**
     * saiku#1918 (17d, CWE-770): daily cost budget layered ON TOP of the per-minute call limiter.
     * The limiter bounds request frequency; this bounds the money, from the token usage the
     * provider actually reports, per principal and per instance. Sits here rather than inside
     * {@link AiAskService} because only the web layer knows the authenticated principal, and
     * because the SSE endpoints need the chain-concurrency permit that the service can't take.
     */
    private org.saiku.web.security.ratelimit.AiCostBudget aiCostBudget =
            new org.saiku.web.security.ratelimit.AiCostBudget();

    public void setAiCostBudget(org.saiku.web.security.ratelimit.AiCostBudget b) {
        this.aiCostBudget = b;
    }

    private final AiSchemaConverter converter = new AiSchemaConverter();
    /** Phase 2: JSON-Schema-driven shape validator. Runs first so an
     *  agent gets one structured 400 per shape failure instead of a
     *  cascading wall of converter-layer errors. Same schema doc embedded
     *  in /schema/{cubeId}.requestSchema for client-side use, so the
     *  server-side and client-side rules can't drift. */
    private final org.saiku.service.olap.ai.AiRequestSchemaValidator schemaValidator =
            new org.saiku.service.olap.ai.AiRequestSchemaValidator();

    /** saiku#903 — gates which data tier may leave the box. Defaults to a
     *  permissive (FULL) no-op so existing tests / un-wired contexts behave as
     *  before; the Spring bean (saiku-beans.xml) injects the real config-driven
     *  guard, whose default is schema-only. */
    private org.saiku.service.olap.ai.AiPolicyGuard aiPolicyGuard =
            new org.saiku.service.olap.ai.AiPolicyGuard(org.saiku.service.olap.ai.AiPolicy.FULL);

    public void setAiPolicyGuard(org.saiku.service.olap.ai.AiPolicyGuard g) {
        this.aiPolicyGuard = g;
    }

    /** saiku#905 — k-anonymity small-cell suppression. Defaults to disabled
     *  (k=0) so existing tests / un-wired contexts behave as before; the Spring
     *  bean injects the real config-driven filter (default k=5). */
    private org.saiku.service.olap.ai.KAnonymityFilter kAnonymityFilter =
            new org.saiku.service.olap.ai.KAnonymityFilter(0, null);

    public void setKAnonymityFilter(org.saiku.service.olap.ai.KAnonymityFilter f) {
        this.kAnonymityFilter = f;
    }

    /** saiku#909 — Tier-1 tile-title/description suggestion. {@code null} (default)
     *  means the feature is unwired; {@link #describeQuery} then 503s with a clear
     *  "not configured" message rather than NPEing. */
    private org.saiku.service.olap.ai.describe.TileDescriber describeService;

    public void setDescribeService(org.saiku.service.olap.ai.describe.TileDescriber s) {
        this.describeService = s;
    }

    /**
     * saiku#905 / #1324 — apply k-anonymity small-cell suppression to a
     * records-format payload using an in-result count measure (a measure column
     * whose caption names a count on a word boundary, e.g. Mondrian's "Fact
     * Count"): any row whose count is below k has all its measure cells masked.
     * No-op when suppression is disabled, there's no count column, or the payload
     * is empty. The shadow-count query for cubes that don't surface a count
     * measure is the saiku#905 follow-up. Package-private so the wiring is
     * unit-testable without standing up a CellDataSet.
     */
    void applyKAnonymity(java.util.List<java.util.Map<String, Object>> records) {
        if (!kAnonymityFilter.enabled() || records == null || records.isEmpty()) {
            return;
        }
        java.util.LinkedHashSet<String> measureKeys = new java.util.LinkedHashSet<>();
        for (java.util.Map<String, Object> r : records) {
            for (java.util.Map.Entry<String, Object> e : r.entrySet()) {
                if (e.getValue() instanceof org.saiku.service.olap.ai.AiCell) {
                    measureKeys.add(e.getKey());
                }
            }
        }
        String countKey = null;
        for (String k : measureKeys) {
            if (org.saiku.service.olap.ai.KAnonymityFilter.COUNT_MEASURE
                    .matcher(k)
                    .find()) {
                countKey = k;
                break;
            }
        }
        if (countKey != null) {
            kAnonymityFilter.applyToRecords(records, countKey, measureKeys);
        }
    }

    /**
     * saiku#1324 — apply k-anonymity to the {@code format=matrix} payload,
     * closing the egress bypass where small cells previously returned unmasked
     * just because the caller asked for matrix output. Matrix cells are
     * index-keyed ("0","1",…), so the count column is located via
     * {@code columnCaptions} (index → caption, captured as the matrix is built)
     * using the same whole-word detection as the records path; then every cell in
     * a sub-k row is masked. No-op when disabled, empty, or there's no count
     * column. Package-private for unit-testing without a CellDataSet.
     */
    void applyKAnonymityMatrix(
            java.util.List<java.util.Map<String, AiCell>> matrix, java.util.List<String> columnCaptions) {
        if (!kAnonymityFilter.enabled() || matrix == null || matrix.isEmpty() || columnCaptions == null) {
            return;
        }
        String countKey = null;
        java.util.LinkedHashSet<String> measureKeys = new java.util.LinkedHashSet<>();
        for (int i = 0; i < columnCaptions.size(); i++) {
            String key = String.valueOf(i);
            measureKeys.add(key);
            String caption = columnCaptions.get(i);
            if (countKey == null
                    && caption != null
                    && org.saiku.service.olap.ai.KAnonymityFilter.COUNT_MEASURE
                            .matcher(caption)
                            .find()) {
                countKey = key;
            }
        }
        if (countKey != null) {
            kAnonymityFilter.applyToMatrix(matrix, countKey, measureKeys);
        }
    }

    public void setThinQueryService(ThinQueryService tqs) {
        this.thinQueryService = tqs;
    }

    public void setCubeMetadataService(AiCubeMetadataService svc) {
        this.cubeMetadataService = svc;
    }

    /** saiku#scenario — raw olap4j connection for Mondrian write-back (what-if) scenarios. */
    private org.saiku.service.olap.OlapDiscoverService olapDiscoverService;

    public void setOlapDiscoverService(org.saiku.service.olap.OlapDiscoverService s) {
        this.olapDiscoverService = s;
    }

    public void setAsyncQueryService(AsyncQueryService a) {
        this.asyncQueryService = a;
    }

    /**
     * Resolve the current caller's principal name (the async-handle owner) from
     * the Spring Security context. {@code null} when unauthenticated / no
     * context — kept in lockstep with {@link AsyncQueryService#currentPrincipal()}
     * so submit-time and access-time identity are derived the same way.
     */
    private static String currentPrincipal() {
        return AsyncQueryService.currentPrincipal();
    }

    /** saiku#2542: the uniform 403 body for admin-only AI catalogue surfaces. */
    private static Response adminOnly() {
        return Response.status(Response.Status.FORBIDDEN)
                .entity(java.util.Map.of("error", "this AI catalogue surface is admin-only"))
                .type(MediaType.APPLICATION_JSON)
                .build();
    }

    /** True when the current caller holds {@code ROLE_ADMIN}. */
    private static boolean currentUserIsAdmin() {
        try {
            org.springframework.security.core.Authentication auth =
                    org.springframework.security.core.context.SecurityContextHolder.getContext()
                            .getAuthentication();
            if (auth == null) {
                return false;
            }
            for (org.springframework.security.core.GrantedAuthority ga : auth.getAuthorities()) {
                if ("ROLE_ADMIN".equals(ga.getAuthority())) {
                    return true;
                }
            }
        } catch (RuntimeException ignore) {
            // No / broken security context — treat as non-admin.
        }
        return false;
    }

    public void setDatasourceService(org.saiku.service.datasource.DatasourceService s) {
        this.datasourceService = s;
    }

    public void setSessionService(org.saiku.web.service.SessionService s) {
        this.sessionService = s;
    }

    /**
     * Resolve a saved-query reference (a {@code .saiku} file in the JCR
     * repository) to a runnable {@link ThinQuery}, execute it, and
     * return the result in the same {@link AiQueryResponse} shape
     * inline-query tiles already render.
     *
     * <p>Body: {@code {"path": "homes/smith/foo.saiku"}}. The path
     * matches the storage key {@code BasicRepositoryResource2} uses;
     * permissions inherit from the JCR.
     *
     * <p>Used by the dashboard layer to support
     * {@code TileQuery.kind == "reference"} — see
     * {@code docs/plans/2026-05-16-dashboards-design.md}. Saved
     * queries are stored as serialised {@link ThinQuery} JSON; this
     * endpoint is the bridge to the AI response surface.
     */
    @POST
    @Path("/query/saved")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response executeSaved(
            org.saiku.service.olap.ai.AiSavedQueryRequest body,
            @QueryParam("format") @DefaultValue("records") String format) {
        aiPolicyGuard.assertCanSend(org.saiku.service.olap.ai.AiDataKind.AGGREGATED_RESULT_VALUES);
        if (datasourceService == null || sessionService == null) {
            return error("saved-query resolver requires repository wiring");
        }
        String path = body == null ? null : body.getPath();
        if (path == null || path.isBlank()) {
            return badRequest("path", "path required (repository location of the .saiku file)", null);
        }
        long start = System.currentTimeMillis();
        String username =
                java.util.Objects.toString(sessionService.getAllSessionObjects().get("username"), null);
        // saiku#1752: roles come from the single authoritative SecurityContextHolder reader, not the
        // lazily-seeded session "roles" map (see SessionRoles / saiku#1747).
        java.util.List<String> roles = org.saiku.web.rest.util.SessionRoles.currentRoles();
        String raw;
        try {
            raw = body.getCheckedContent() != null
                    ? body.getCheckedContent()
                    : datasourceService.getFileData(path, username, roles);
        } catch (RuntimeException e) {
            log.warn("saved-query load failed for {} (user={})", path, username, e);
            return badRequest("path", "Saved query not found or not readable: " + path, null);
        }
        if (raw == null || raw.isEmpty()) {
            return badRequest("path", "Saved query is empty or missing: " + path, null);
        }
        ThinQuery tq;
        try {
            tq = MAPPER.readValue(raw, ThinQuery.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            log.error("saved-query {} is not a valid ThinQuery JSON", path, e);
            return badRequest("path", "Saved query is not valid ThinQuery JSON", null);
        }
        // Saved queries written by older builds stored the file path in
        // tq.name, which contains slashes. Jetty 12's strict URI rules
        // reject %2F in path segments — clobber any unsafe name with a
        // fresh UUID before handing the query to the executor (mirrors
        // saiku-ui's withSafeName helper).
        if (tq.getName() == null || tq.getName().contains("/")) {
            tq.setName(java.util.UUID.randomUUID().toString());
        }

        // saiku#2540: the audit entry for this call carries the cube.
        auditEnrichCube(
                tq.getCube() == null
                        ? null
                        : new AiCubeRef(
                                tq.getCube().getConnection(),
                                tq.getCube().getCatalog(),
                                tq.getCube().getSchema(),
                                tq.getCube().getName()));

        // saiku#1911: a client/dashboard filter on the SAME hierarchy as a forced RLS filter must
        // never ride alongside it — merged together, saiku-query UNIONs the member sets and widens
        // the RLS slice (exploit (a), even via a different level of the hierarchy). Strip such client
        // filters BEFORE the merge so the forced filter is the only selection on that hierarchy.
        // Fail-closed: if the schema can't be resolved to compare hierarchies, drop ALL client
        // filters (the forced-filter block below then fails closed too when its own lookup fails).
        if (body.getFilters() != null
                && !body.getFilters().isEmpty()
                && body.getForcedFilters() != null
                && !body.getForcedFilters().isEmpty()) {
            AiSchema decollideSchema = null;
            if (tq.getCube() != null && cubeMetadataService != null) {
                try {
                    org.saiku.olap.dto.SaikuCube cube = tq.getCube();
                    decollideSchema = cubeMetadataService.getSchema(
                            new AiCubeRef(cube.getConnection(), cube.getCatalog(), cube.getSchema(), cube.getName()));
                } catch (RuntimeException e) {
                    log.warn("saved-query {} client/forced de-collision schema lookup failed", path, e);
                }
            }
            if (decollideSchema == null) {
                body.setFilters(new java.util.ArrayList<>());
            } else {
                body.setFilters(org.saiku.service.olap.ai.ThinQueryFilterMerge.dropClientFiltersCollidingWithForced(
                        body.getFilters(), body.getForcedFilters(), decollideSchema));
            }
        }

        // Merge best-effort dashboard runtime filters FIRST. Skipped silently when the request
        // carries no filters (the historical path), when the query is MDX-mode (can't splice
        // safely), or when the cube schema can't be loaded. See ThinQueryFilterMerge for the
        // precedence + axis-rewrite rules.
        if (body.getFilters() != null
                && !body.getFilters().isEmpty()
                && tq.getType() == ThinQuery.Type.QUERYMODEL
                && tq.getCube() != null
                && cubeMetadataService != null) {
            try {
                org.saiku.olap.dto.SaikuCube cube = tq.getCube();
                AiCubeRef ref =
                        new AiCubeRef(cube.getConnection(), cube.getCatalog(), cube.getSchema(), cube.getName());
                AiSchema schema = cubeMetadataService.getSchema(ref);
                org.saiku.service.olap.ai.ThinQueryFilterMerge.apply(tq, body.getFilters(), schema);
            } catch (RuntimeException ve) {
                // Schema lookup failures shouldn't poison the saved-query
                // execution path — fall through with the un-merged query
                // and let it run as-authored.
                log.warn("Dashboard filter merge skipped for saved query {}: {}", path, ve.getMessage());
            }
        }

        // saiku#1104 — forced RLS filters apply LAST (after any client/dashboard filters) so they
        // always win: a client filter on the same dimension can't loosen the row-level restriction.
        // They MUST apply or the request fails closed — a forced filter that can't be spliced
        // (MDX-mode query, unresolvable dimension, schema lookup failure) means the query would run
        // UNFILTERED, the exact RLS bypass we refuse. Only the embed surface sets these.
        if (body.getForcedFilters() != null && !body.getForcedFilters().isEmpty()) {
            AiSchema forcedSchema = null;
            if (tq.getCube() != null && cubeMetadataService != null) {
                try {
                    org.saiku.olap.dto.SaikuCube cube = tq.getCube();
                    forcedSchema = cubeMetadataService.getSchema(
                            new AiCubeRef(cube.getConnection(), cube.getCatalog(), cube.getSchema(), cube.getName()));
                } catch (RuntimeException e) {
                    log.warn("saved-query {} forced-filter schema lookup failed — failing closed", path, e);
                }
            }
            java.util.List<org.saiku.service.olap.ai.AiFilterSelection> unapplied =
                    org.saiku.service.olap.ai.ThinQueryFilterMerge.applyReportingUnapplied(
                            tq, body.getForcedFilters(), forcedSchema);
            if (!unapplied.isEmpty()) {
                log.warn(
                        "saved-query {} refused: {} forced RLS filter(s) could not be applied (fail-closed)",
                        path,
                        unapplied.size());
                return Response.status(Response.Status.FORBIDDEN)
                        .entity(java.util.Map.of(
                                "status",
                                "RLS_UNAPPLIED",
                                "error",
                                "Row-level security filters could not be applied to this saved query."))
                        .type(MediaType.APPLICATION_JSON)
                        .build();
            }
        }

        CellDataSet cds;
        try {
            cds = thinQueryService.execute(tq);
        } catch (RuntimeException e) {
            log.error("saved-query execution failed for {}", path, e);
            return error("execute failed");
        }
        AiQueryResponse resp = buildResponse(tq, cds, start, format);
        return Response.ok(resp).type(MediaType.APPLICATION_JSON).build();
    }

    @POST
    @Path("/query")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response executeAi(AiQueryRequest req, @QueryParam("format") @DefaultValue("records") String format) {
        aiPolicyGuard.assertCanSend(org.saiku.service.olap.ai.AiDataKind.AGGREGATED_RESULT_VALUES);
        long start = System.currentTimeMillis();
        AiSchema schema;
        ThinQuery tq;
        try {
            if (req == null) {
                return badRequest("body", "request body required", null);
            }
            // Phase 2: JSON Schema shape check before any other validation.
            // Catches missing required fields / shape errors with a
            // structured envelope; the converter's domain-resolution layer
            // still runs for resolved-name errors (missing measure, etc.).
            schemaValidator.assertValid(MAPPER.valueToTree(req));
            if (req.getCube() == null) {
                return badRequest("cube", "cube ref required", null);
            }
            // saiku#2540: the audit entry for this call carries the cube.
            auditEnrichCube(req.getCube());
            schema = cubeMetadataService.getSchema(req.getCube());
            tq = converter.convert(req, schema);
        } catch (AiValidationException e) {
            return badRequest(e.getField(), e.getMessage(), e.getAvailable());
        } catch (RuntimeException e) {
            log.error("AI query validation failed", e);
            return error("validation failed");
        }

        CellDataSet cds;
        try {
            cds = thinQueryService.execute(tq);
        } catch (RuntimeException e) {
            // Translate well-known Mondrian "MDX object not found" errors into
            // a clean 400 VALIDATION_ERROR pointing at the offending member.
            // Without this, agents that supply a member ref the schema accepts
            // shape-wise but Mondrian can't resolve (typo, removed product,
            // wrong hierarchy depth) get an opaque 500 with no actionable field.
            Response translated = translateMondrianLookupError(e);
            if (translated != null) return translated;
            // Detect the "dimension has no resolvable physical path to the
            // cube's fact table" NPE pattern (saiku#808). Walk the cause
            // chain — the wrapper ThinQueryService throws is opaque
            // ("Can't execute query: <uuid>") and the deepest cause is the
            // useful one.
            Response pathErr = translatePhysPathNpe(e);
            if (pathErr != null) return pathErr;
            log.error("AI query execution failed", e);
            return error("execute failed");
        }

        // saiku#915 / saiku-cloud MCP smoke-test 2026-05-23: a follow-up
        // drillthrough call lands on a different session than this sync
        // execute (very common via MCP, which gets a fresh JSESSIONID per
        // request when the client doesn't keep a cookie jar). The
        // session-scoped ThinQueryService context that holds the
        // (ThinQuery, CellSet) pair is empty on the new session and
        // drillthrough's resolver path surfaces "Unknown queryId" even
        // though the result is still hot.
        //
        // Mirror the async submission path: register a pre-completed
        // AsyncQueryHandle keyed on the ThinQuery name. The drillthrough
        // resource's existing fallback already calls
        // asyncQueryService.get(queryId) and re-attaches via
        // ThinQueryService.registerExternalContext — so sync queries get
        // the same cross-session reachability for free.
        if (asyncQueryService != null && tq.getName() != null) {
            try {
                org.olap4j.CellSet cellSet =
                        thinQueryService.getContext(tq.getName()).getOlapResult();
                org.saiku.service.async.AsyncQueryHandle handle =
                        new org.saiku.service.async.AsyncQueryHandle(tq.getName(), tq, currentPrincipal());
                handle.setFuture(java.util.concurrent.CompletableFuture.completedFuture(cellSet));
                handle.compareAndSetStatus(
                        org.saiku.service.async.AsyncQueryHandle.Status.PENDING,
                        org.saiku.service.async.AsyncQueryHandle.Status.DONE);
                asyncQueryService.register(handle);
            } catch (RuntimeException registerErr) {
                // Never fail the query response over the registration —
                // drillthrough simply won't be reachable from a different
                // session, which is the pre-fix behaviour.
                log.debug("AI sync handle registration failed for {}: {}", tq.getName(), registerErr.toString());
            }
        }

        // saiku#1780: pass the requested measure labels + slicer dimensions so
        // buildResponse can surface any measure Mondrian dropped for lack of a
        // join path to a filtered dimension (instead of silently omitting it).
        AiQueryResponse resp = buildResponse(
                tq, cds, start, format, requestedMeasureLabelGroups(req, schema), filterDimensionLabels(req));
        return Response.ok(resp).type(MediaType.APPLICATION_JSON).build();
    }

    /**
     * saiku#1780 — for EACH requested measure, collect every label an agent
     * might recognise it by: the raw name the caller sent, plus (resolved via
     * the schema) the canonical name and the display-name rename. The labels
     * are GROUPED per measure — one inner list per requested measure — so
     * {@link #detectDroppedMeasures} can treat a measure as present if ANY of
     * its labels matches a result column. A flat label list would falsely flag
     * a PRESENT measure requested via a synonym (#818) or carrying a display
     * rename (Phase-3 <datasource>.generated.json) as "unavailable" under its
     * non-caption label.
     *
     * <p>The first entry of each group is the label we surface the "unavailable"
     * cell under when the measure really was dropped: the canonical name when we
     * could resolve one, else the raw requested name.
     */
    private static List<List<String>> requestedMeasureLabelGroups(AiQueryRequest req, AiSchema schema) {
        List<List<String>> groups = new ArrayList<>();
        if (req == null || req.getMeasures() == null) return groups;
        for (org.saiku.service.olap.ai.AiMeasureSelection m : req.getMeasures()) {
            if (m == null || m.getName() == null || m.getName().trim().isEmpty()) continue;
            String requested = m.getName().trim();

            AiSchema.Measure resolved = null;
            if (schema != null) {
                resolved = schema.measures.get(AiSchema.key(requested));
                if (resolved == null) {
                    String canonKey = schema.measureAliases.get(AiSchema.key(requested));
                    if (canonKey != null) resolved = schema.measures.get(canonKey);
                }
            }

            // Primary/surfacing label first: canonical name when resolvable,
            // else the raw requested name.
            java.util.LinkedHashSet<String> labels = new java.util.LinkedHashSet<>();
            if (resolved != null
                    && resolved.name != null
                    && !resolved.name.trim().isEmpty()) {
                labels.add(resolved.name.trim());
            } else {
                labels.add(requested);
            }
            labels.add(requested);
            if (resolved != null) {
                if (resolved.name != null && !resolved.name.trim().isEmpty()) labels.add(resolved.name.trim());
                if (resolved.displayName != null && !resolved.displayName.trim().isEmpty()) {
                    labels.add(resolved.displayName.trim());
                }
            }
            groups.add(new ArrayList<>(labels));
        }
        return groups;
    }

    /** saiku#1780 — the dimension names on the slicer, for the drop reason. */
    private static List<String> filterDimensionLabels(AiQueryRequest req) {
        List<String> dims = new ArrayList<>();
        if (req == null || req.getFilters() == null) return dims;
        for (org.saiku.service.olap.ai.AiFilterSelection f : req.getFilters()) {
            if (f == null || f.getDimension() == null || f.getDimension().trim().isEmpty()) continue;
            String d = f.getDimension().trim();
            if (!dims.contains(d)) dims.add(d);
        }
        return dims;
    }

    /**
     * saiku#909 — Tier-1 (schema-only) tile-naming assistant. Given the same
     * {@link AiQueryRequest} body {@code /ai/query} accepts, suggests a short
     * title + one-line description for the dashboard tile it will render as.
     *
     * <p>Body: {@code {"query": {...AiQueryRequest...}}}. The request is
     * validated and resolved against the live schema exactly like {@code
     * /ai/query} (same shape validator + {@link AiSchemaConverter}), but the
     * query is never executed — no cell values or aggregated results are
     * computed or sent anywhere. Only the query's *structure* (measures, row /
     * column axes, slicer) leaves the box, via
     * {@link org.saiku.service.olap.ai.describe.QueryStructureSummarizer}, which
     * redacts member captions on any saiku#902 PII-flagged level before they
     * reach the prompt.
     *
     * <p>Gated at {@link org.saiku.service.olap.ai.AiDataKind#SCHEMA_METADATA} —
     * the lowest tier, so it stays available whenever any AI policy is active.
     * When no LLM upstream is configured ({@link #describeService} unwired or
     * {@link org.saiku.service.olap.ai.describe.TileDescribeService#isConfigured()}
     * false), returns 503 with a clear "AI not configured" message rather than a
     * 500. An upstream failure (transport error, bad response shape) maps to 502.
     */
    @POST
    @Path("/describe-query")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response describeQuery(org.saiku.service.olap.ai.describe.DescribeQueryApiRequest body) {
        aiPolicyGuard.assertCanSend(org.saiku.service.olap.ai.AiDataKind.SCHEMA_METADATA);
        if (body == null || body.getQuery() == null) {
            return badRequest("query", "query body required", null);
        }
        AiQueryRequest req = body.getQuery();
        AiSchema schema;
        try {
            schemaValidator.assertValid(MAPPER.valueToTree(req));
            if (req.getCube() == null) {
                return badRequest("cube", "cube ref required", null);
            }
            // saiku#2540: the audit entry for this call carries the cube.
            auditEnrichCube(req.getCube());
            schema = cubeMetadataService.getSchema(req.getCube());
            // Validates every name resolves against the live schema — same check
            // /ai/query runs before execution. The returned ThinQuery is discarded:
            // this endpoint never executes the query.
            try {
                converter.convert(req, schema);
            } catch (AiPiiException pii) {
                // A filter on a PII-flagged level is refused when a query is EXECUTED, but this
                // endpoint never executes: it only describes the structure, and the summarizer
                // replaces the member captions with a redaction sentinel before anything reaches the
                // provider. Describing such a query is therefore safe, and refusing it would break
                // saved queries that merely carry a filter. (/ai/query still refuses, as it must.)
                log.debug("describe-query: PII-flagged filter present, captions will be redacted");
            }
        } catch (AiValidationException e) {
            return badRequest(e.getField(), e.getMessage(), e.getAvailable());
        } catch (RuntimeException e) {
            log.error("AI describe-query validation failed", e);
            return error("validation failed");
        }

        if (describeService == null || !describeService.isConfigured()) {
            return Response.status(Response.Status.SERVICE_UNAVAILABLE)
                    .entity(java.util.Map.of("status", "AI_NOT_CONFIGURED", "error", "AI not configured"))
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        }

        // saiku#2529: describe-query reaches the paid provider with the query structure, so it
        // sits behind the same per-minute limiter and daily cost budget as /ai/ask. Until now it
        // had neither — an agent priced out of /ai/ask could describe-query for free.
        if (!askRateLimiter.tryAcquire(askRateKey())) {
            return askLimitResponse(
                    429,
                    "Too many AI ask requests — limit is " + askRateLimiter.getMaxCalls() + " per "
                            + (askRateLimiter.getWindowMs() / 1000) + "s. Please retry shortly.");
        }
        org.saiku.web.security.ratelimit.AiCostBudget.Denial budgetDenial =
                aiCostBudget.tryStartCall(askBudgetPrincipal());
        if (budgetDenial != org.saiku.web.security.ratelimit.AiCostBudget.Denial.ALLOWED) {
            return askLimitResponse(429, costBudgetReason(budgetDenial));
        }

        String structureJson = org.saiku.service.olap.ai.describe.QueryStructureSummarizer.summarize(req, schema);
        org.saiku.service.olap.ai.describe.DescribeQueryResult result = describeService.describe(structureJson);
        if (result.degraded()) {
            log.warn("AI describe-query upstream degraded: {}", result.reason());
            return Response.status(Response.Status.BAD_GATEWAY)
                    .entity(java.util.Map.of("status", "AI_UPSTREAM_ERROR", "error", "AI describe-query failed"))
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        }
        // saiku#2529: charge the provider-reported usage for the turn — or the nominal amount when
        // the provider reported none — so this endpoint costs the budget like every other one.
        aiCostBudget.recordUsage(askBudgetPrincipal(), result.promptTokens(), result.responseTokens());

        org.saiku.service.olap.ai.describe.DescribeQueryApiResponse resp =
                new org.saiku.service.olap.ai.describe.DescribeQueryApiResponse();
        resp.setSuggestedTitle(result.title());
        resp.setSuggestedDescription(result.description());
        return Response.ok(resp).type(MediaType.APPLICATION_JSON).build();
    }

    /**
     * Server-side statistical anomaly detection over a time-series query
     * (saiku#907). Tier-3: NO LLM, NO external model — all computation runs
     * in-JVM via {@link org.saiku.service.olap.ai.anomaly.AnomalyDetector}.
     *
     * <p>Body: {@code { query: {<AiQueryRequest>}, method: "zscore"|"mad"|"stl",
     * threshold: number, timeAxis: "<axis unique name>" }}. The {@code query}
     * is executed through the exact same path {@code /ai/query} uses (validate →
     * convert → {@link ThinQueryService#execute}); the numeric series is then
     * extracted per measure column (rows = time members in order) and the chosen
     * detector flags anomalous points. The response is the standard
     * {@link AiQueryResponse} (records format) AUGMENTED with an
     * {@code anomaly:{score,expected,direction}} object on each flagged cell,
     * plus a top-level {@code anomalyCount} so "no anomalies" is an explicit
     * {@code 0}, never a missing field.
     *
     * <p>Validation errors (unknown method, bad threshold, missing query/cube,
     * STL stub, or a non-numeric time axis) reuse the same
     * {@link AiValidationException} → {@code badRequest} envelope as the rest of
     * this resource, with {@code field} + {@code available} for self-correction.
     */
    @POST
    @Path("/anomaly")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response detectAnomalies(org.saiku.service.olap.ai.anomaly.AiAnomalyRequest body) {
        aiPolicyGuard.assertCanSend(org.saiku.service.olap.ai.AiDataKind.AGGREGATED_RESULT_VALUES);
        long start = System.currentTimeMillis();
        if (body == null) {
            return badRequest("body", "request body required", null);
        }
        AiQueryRequest req = body.getQuery();
        if (req == null) {
            return badRequest("query", "query (an AiQueryRequest) is required", null);
        }
        String timeAxis = body.getTimeAxis();
        if (timeAxis == null || timeAxis.isBlank()) {
            return badRequest("timeAxis", "timeAxis (the time axis unique name) is required", null);
        }

        // Resolve the detector + threshold up-front so bad method / threshold
        // fail fast with a clean 400 before we execute the (expensive) query.
        org.saiku.service.olap.ai.anomaly.AnomalyDetector detector;
        try {
            detector = org.saiku.service.olap.ai.anomaly.AnomalyDetectors.forMethod(body.getMethod());
        } catch (AiValidationException e) {
            return badRequest(e.getField(), e.getMessage(), e.getAvailable());
        }
        double threshold = detector.defaultThreshold();
        if (body.getThreshold() != null) {
            double t = body.getThreshold();
            if (Double.isNaN(t) || Double.isInfinite(t) || t <= 0) {
                return badRequest("threshold", "threshold must be a positive number", null);
            }
            threshold = t;
        }

        // Execute the query through the SAME path /ai/query uses.
        AiSchema schema;
        ThinQuery tq;
        try {
            schemaValidator.assertValid(MAPPER.valueToTree(req));
            if (req.getCube() == null) {
                return badRequest("query.cube", "cube ref required", null);
            }
            schema = cubeMetadataService.getSchema(req.getCube());
            tq = converter.convert(req, schema);
        } catch (AiValidationException e) {
            return badRequest(e.getField(), e.getMessage(), e.getAvailable());
        } catch (RuntimeException e) {
            log.error("AI anomaly query validation failed", e);
            return error("validation failed");
        }

        CellDataSet cds;
        try {
            cds = thinQueryService.execute(tq);
        } catch (RuntimeException e) {
            Response translated = translateMondrianLookupError(e);
            if (translated != null) return translated;
            Response pathErr = translatePhysPathNpe(e);
            if (pathErr != null) return pathErr;
            log.error("AI anomaly query execution failed", e);
            return error("execute failed");
        }

        // Always build in records format — that is the shape the augmenter and
        // the chart tiles consume.
        AiQueryResponse resp = buildResponse(tq, cds, start, "records");
        try {
            org.saiku.service.olap.ai.anomaly.AnomalyAugmenter.augment(resp, detector, threshold, timeAxis);
        } catch (AiValidationException e) {
            return badRequest(e.getField(), e.getMessage(), e.getAvailable());
        } catch (RuntimeException e) {
            // STL stub throws AiValidationException (handled above); any other
            // failure here is a real bug in the detector — surface it as a 500.
            log.error("AI anomaly detection failed", e);
            return error("anomaly detection failed");
        }

        // saiku#1482 — the /anomaly surface previously bypassed k-anonymity, leaking small-cell
        // values /ai/query would have masked. Detection ran on the real values above (accurate
        // flags); we mask the small-cell values in the observed records before they leave. Reuses
        // the exact filter /ai/query uses — no-op without a count measure or when disabled.
        applyKAnonymity(resp.getData());

        int anomalyCount = org.saiku.service.olap.ai.anomaly.AnomalyAugmenter.countAnomalies(resp);
        resp.setRuntimeMs(System.currentTimeMillis() - start);

        // Echo the typed response plus a compact anomaly summary block. We wrap
        // in a LinkedHashMap rather than mutating AiQueryResponse so the /query
        // shape stays untouched for other callers; clients read resp fields as
        // usual and check the sibling anomaly summary for counts/params.
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("response", resp);
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("method", detector.method());
        summary.put("threshold", threshold);
        summary.put("timeAxis", timeAxis);
        summary.put("anomalyCount", anomalyCount);
        out.put("anomaly", summary);
        return Response.ok(out).type(MediaType.APPLICATION_JSON).build();
    }

    /**
     * Server-side statistical forecast over a time-series query (saiku#908),
     * Tier-3: in-JVM via {@link org.saiku.service.olap.ai.forecast.Forecaster},
     * NO LLM / NO external model. Runs {@code body.query} through the SAME path
     * {@code /ai/query} uses, extracts each measure series in time order, and
     * projects {@code horizon} future points with prediction intervals at the
     * requested {@code confidence}.
     *
     * <p>Echoes the typed {@link AiQueryResponse} (records, observed data
     * untouched) plus a sibling {@code forecast} block keyed by measure caption
     * — {@code {method, horizon, confidence, timeAxis, series:{caption:[{value,
     * lower,upper,forecast}]}}} — which the chart tile appends as a dashed
     * continuation with a confidence band. Unknown method / bad horizon /
     * confidence return the self-correcting 400 envelope; {@code arima} and
     * {@code prophet} are registered stubs that 400 until impls land.
     */
    @POST
    @Path("/forecast")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response forecast(org.saiku.service.olap.ai.forecast.AiForecastRequest body) {
        aiPolicyGuard.assertCanSend(org.saiku.service.olap.ai.AiDataKind.AGGREGATED_RESULT_VALUES);
        long start = System.currentTimeMillis();
        if (body == null) {
            return badRequest("body", "request body required", null);
        }
        AiQueryRequest req = body.getQuery();
        if (req == null) {
            return badRequest("query", "query (an AiQueryRequest) is required", null);
        }
        String timeAxis = body.getTimeAxis();
        if (timeAxis == null || timeAxis.isBlank()) {
            return badRequest("timeAxis", "timeAxis (the time axis unique name) is required", null);
        }

        // Resolve forecaster + params up-front so bad inputs fail fast with a
        // clean 400 before we execute the (expensive) query.
        org.saiku.service.olap.ai.forecast.Forecaster forecaster;
        try {
            forecaster = org.saiku.service.olap.ai.forecast.Forecasters.forMethod(body.getMethod());
        } catch (AiValidationException e) {
            return badRequest(e.getField(), e.getMessage(), e.getAvailable());
        }
        int horizon = body.getHorizon() == null ? 6 : body.getHorizon();
        if (horizon < 1 || horizon > 365) {
            return badRequest("horizon", "horizon must be between 1 and 365", null);
        }
        double confidence = body.getConfidence() == null ? 0.95 : body.getConfidence();
        if (confidence <= 0 || confidence >= 1 || Double.isNaN(confidence)) {
            return badRequest("confidence", "confidence must be between 0 and 1 (exclusive)", null);
        }

        AiSchema schema;
        ThinQuery tq;
        try {
            schemaValidator.assertValid(MAPPER.valueToTree(req));
            if (req.getCube() == null) {
                return badRequest("query.cube", "cube ref required", null);
            }
            schema = cubeMetadataService.getSchema(req.getCube());
            tq = converter.convert(req, schema);
        } catch (AiValidationException e) {
            return badRequest(e.getField(), e.getMessage(), e.getAvailable());
        } catch (RuntimeException e) {
            log.error("AI forecast query validation failed", e);
            return error("validation failed");
        }

        CellDataSet cds;
        try {
            cds = thinQueryService.execute(tq);
        } catch (RuntimeException e) {
            Response translated = translateMondrianLookupError(e);
            if (translated != null) return translated;
            Response pathErr = translatePhysPathNpe(e);
            if (pathErr != null) return pathErr;
            log.error("AI forecast query execution failed", e);
            return error("execute failed");
        }

        AiQueryResponse resp = buildResponse(tq, cds, start, "records");
        Map<String, List<org.saiku.service.olap.ai.forecast.ForecastPoint>> series;
        try {
            series = org.saiku.service.olap.ai.forecast.ForecastAssembler.assemble(
                    resp, forecaster, horizon, confidence, timeAxis);
        } catch (AiValidationException e) {
            return badRequest(e.getField(), e.getMessage(), e.getAvailable());
        } catch (RuntimeException e) {
            // arima/prophet stubs throw AiValidationException (handled above);
            // anything else here is a real forecaster bug → 500.
            log.error("AI forecast failed", e);
            return error("forecast failed");
        }

        // saiku#1482 — mask small-cell values in the observed records before egress, same as
        // /ai/query. The forecast projections above were computed on the real series (they're
        // derived aggregates, not raw cells); this closes the raw small-cell leak on the observed
        // half of the response. No-op without a count measure or when disabled.
        applyKAnonymity(resp.getData());

        resp.setRuntimeMs(System.currentTimeMillis() - start);

        // Echo the typed response plus a sibling forecast block (observed data
        // untouched), mirroring the /anomaly envelope.
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("response", resp);
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("method", forecaster.method());
        summary.put("horizon", horizon);
        summary.put("confidence", confidence);
        summary.put("timeAxis", timeAxis);
        summary.put("series", series);
        out.put("forecast", summary);
        return Response.ok(out).type(MediaType.APPLICATION_JSON).build();
    }

    /**
     * Natural-language ask endpoint.
     *
     * <p>Body: {@code {question: string, cube: AiCubeRef, history?: [{role, content}]}}.
     * Translates {@code question} to an {@link AiQueryRequest} via the configured
     * {@link AiAskService} (Anthropic / OpenAI tool-use), executes the resulting request through
     * the same path {@code /ai/query} uses, and returns an {@link AiAskApi.AskResponse} envelope
     * carrying:
     *
     * <ul>
     *   <li>{@code request} — the structured query the model emitted (handy for the UI's "edit in
     *       canvas" flow);
     *   <li>{@code response} — the full {@link AiQueryResponse} from executing it;
     *   <li>{@code generatedMdx} — convenience mirror of {@code response.metadata.generatedMdx}.
     * </ul>
     *
     * <p>Status codes:
     *
     * <ul>
     *   <li>200 — translation succeeded; {@code response} carries the executed query envelope
     *       (which itself may report VALIDATION_ERROR if the model named something invalid — the
     *       UI surfaces those candidate lists as clickable suggestions).
     *   <li>400 — malformed request body (missing question / cube).
     *   <li>503 — {@link AiAskService} not wired (provider=noop). Body is an
     *       {@link AiAskApi.AskResponse} with {@code degraded=true, reason=...} so the UI can
     *       render a clear "AI ask is not configured" message.
     * </ul>
     */
    /**
     * Cheap configuration probe used by the workspace to decide whether to render the "Ask the AI"
     * toolbar button. Returns {@code {"configured": true|false}} — never throws, never depends on a
     * cube selection. The body is intentionally tiny so the client can call it on app load.
     *
     * <p>Returns {@code configured:false} when:
     * <ul>
     *   <li>the {@link AiAskService} bean wasn't wired (no provider configured at all), or
     *   <li>the bean wraps a {@link org.saiku.service.olap.ai.ask.NoopNlAskProvider}.
     * </ul>
     */
    @GET
    @Path("/ask/health")
    @Produces(MediaType.APPLICATION_JSON)
    public Response askHealth() {
        boolean configured = askService != null && askService.isConfigured();
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("configured", configured);
        return Response.ok(body).type(MediaType.APPLICATION_JSON).build();
    }

    /**
     * Skill catalogue (saiku#1426): admin-authored markdown workflows under {@code
     * saiku-home/skills/}. Returned as compact summaries so a site with dozens of skills stays
     * light on the wire. Pass {@code ?errors=true} to include parse failures so operators can fix
     * bad frontmatter without reading server logs.
     */
    @GET
    @Path("/skills")
    @Produces(MediaType.APPLICATION_JSON)
    public Response listSkills(@QueryParam("errors") @DefaultValue("false") boolean includeErrors) {
        if (includeErrors && !currentUserIsAdmin()) {
            // saiku#2542: parse/IO messages are server-side diagnostics for the authoring operator,
            // not user data (paths, frontmatter text, filesystem errors).
            return adminOnly();
        }
        if (askService == null || askService.skills() == null) {
            return Response.ok(java.util.Map.of("skills", List.of()))
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        }
        var registry = askService.skills();
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        List<Object> out = new ArrayList<>();
        for (var skill : registry.list()) {
            out.add(skill.asSummary());
        }
        body.put("skills", out);
        if (includeErrors) {
            body.put("errors", registry.errors());
        }
        return Response.ok(body).type(MediaType.APPLICATION_JSON).build();
    }

    /**
     * One skill's full body — used by the UI when the user picks a slash-menu entry so it can
     * preview the workflow before dispatching.
     */
    @GET
    @Path("/skills/{name}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response getSkill(@PathParam("name") String name) {
        // saiku#2542: the skill BODY and its sourcePath are admin-authored server-side content —
        // the same posture the ?errors=true list carries. Non-admins keep the summary list.
        if (!currentUserIsAdmin()) {
            return adminOnly();
        }
        if (askService == null || askService.skills() == null) {
            return Response.status(Response.Status.NOT_FOUND)
                    .entity(java.util.Map.of("error", "skill not found"))
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        }
        return askService
                .skills()
                .get(name)
                .<Response>map(skill ->
                        Response.ok(skill).type(MediaType.APPLICATION_JSON).build())
                .orElseGet(() -> Response.status(Response.Status.NOT_FOUND)
                        .entity(java.util.Map.of("error", "skill '" + name + "' not found"))
                        .type(MediaType.APPLICATION_JSON)
                        .build());
    }

    /**
     * Force-refresh the skill catalogue. Called by admin/refresh (or manually while iterating on
     * skills). Returns the fresh catalogue counts so operators can eyeball the reload.
     */
    @POST
    @Path("/skills/refresh")
    @Produces(MediaType.APPLICATION_JSON)
    public Response refreshSkills() {
        // saiku#2542: forcing a rescan is an operator action.
        if (!currentUserIsAdmin()) {
            return adminOnly();
        }
        if (askService == null || askService.skills() == null) {
            return Response.ok(java.util.Map.of("skills", 0, "errors", 0))
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        }
        var registry = askService.skills();
        registry.forceRefresh();
        return Response.ok(java.util.Map.of(
                        "skills", registry.list().size(),
                        "errors", registry.errors().size()))
                .type(MediaType.APPLICATION_JSON)
                .build();
    }

    /**
     * Agent-space catalogue (saiku#1440). Returned as compact summaries — id, name, description,
     * suggested prompts. The system prompt and cube allowlist are deliberately omitted so an
     * unauthenticated embed can't scrape the persona routing.
     */
    @GET
    @Path("/spaces")
    @Produces(MediaType.APPLICATION_JSON)
    public Response listSpaces(@QueryParam("errors") @DefaultValue("false") boolean includeErrors) {
        if (includeErrors && !currentUserIsAdmin()) {
            // saiku#2542: parse/IO messages are server-side diagnostics.
            return adminOnly();
        }
        if (askService == null || askService.spaces() == null) {
            return Response.ok(java.util.Map.of("spaces", List.of()))
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        }
        var registry = askService.spaces();
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        List<Object> out = new ArrayList<>();
        for (var space : registry.list()) {
            out.add(space.asSummary());
        }
        body.put("spaces", out);
        if (includeErrors) {
            body.put("errors", registry.errors());
        }
        return Response.ok(body).type(MediaType.APPLICATION_JSON).build();
    }

    /**
     * One space's full record — used by the admin UI when editing a persona. Includes the system
     * prompt and cube allowlist that {@link #listSpaces} omits.
     */
    /**
     * One space's record (saiku#1920).
     *
     * <p>Previously this returned the whole {@code AgentSpace} — {@code systemPrompt},
     * {@code cubeAllowlist}, {@code skillAllowlist}, {@code sourcePath} — to <i>any</i>
     * authenticated caller, which undid the redaction {@link #listSpaces} performs one
     * line up: a caller could just walk the ids and read every persona and routing
     * allowlist on the server. The system prompt is the routing/guardrail text and the
     * allowlist maps which cubes an AI agent can reach, so both are server-side
     * configuration, not user data.
     *
     * <p>Now the same compact {@code AgentSpace.asSummary()} projection {@code /ai/spaces}
     * returns is the default. The full record is still available for authoring, but only
     * behind an explicit {@code ?full=true} <i>and</i> {@code userService.isAdmin()}.
     */
    @GET
    @Path("/spaces/{id}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response getSpace(@PathParam("id") String id, @QueryParam("full") @DefaultValue("false") boolean full) {
        if (askService == null || askService.spaces() == null) {
            return Response.status(Response.Status.NOT_FOUND)
                    .entity(java.util.Map.of("error", "space not found"))
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        }
        boolean admin = full && userService != null && userService.isAdmin();
        if (full && !admin) {
            // 403 discloses nothing beyond what /ai/spaces already does, and unlike a
            // 404 it can't be used to probe which spaces exist.
            return Response.status(Response.Status.FORBIDDEN)
                    .entity(java.util.Map.of("error", "full agent-space records are admin-only"))
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        }
        return askService
                .spaces()
                .get(id)
                .<Response>map(space -> Response.ok(admin ? space : space.asSummary())
                        .type(MediaType.APPLICATION_JSON)
                        .build())
                .orElseGet(() -> Response.status(Response.Status.NOT_FOUND)
                        .entity(java.util.Map.of("error", "space '" + id + "' not found"))
                        .type(MediaType.APPLICATION_JSON)
                        .build());
    }

    @POST
    @Path("/spaces/refresh")
    @Produces(MediaType.APPLICATION_JSON)
    public Response refreshSpaces() {
        // saiku#2542: forcing a rescan is an operator action.
        if (!currentUserIsAdmin()) {
            return adminOnly();
        }
        if (askService == null || askService.spaces() == null) {
            return Response.ok(java.util.Map.of("spaces", 0, "errors", 0))
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        }
        var registry = askService.spaces();
        registry.forceRefresh();
        return Response.ok(java.util.Map.of(
                        "spaces", registry.list().size(),
                        "errors", registry.errors().size()))
                .type(MediaType.APPLICATION_JSON)
                .build();
    }

    /* ------------------------------------------------------------------
     * Certified query catalogue (saiku#1430)
     *
     * Admin-approved saved queries under saiku-home/certified/*.json that the
     * agent runs VERBATIM instead of re-deriving. See docs/CERTIFIED-QUERIES-SPEC.md.
     * ------------------------------------------------------------------ */

    /**
     * The certified catalogue. Summaries only — id, description, intent phrasings — so an embed can
     * discover "there is an approved answer for this" without scraping the approved MDX and running
     * it itself. Pass {@code ?errors=true} to include parse failures so an operator can fix a
     * mistyped entry without reading server logs.
     */
    @GET
    @Path("/certified")
    @Produces(MediaType.APPLICATION_JSON)
    public Response listCertified(@QueryParam("errors") @DefaultValue("false") boolean includeErrors) {
        if (includeErrors && !currentUserIsAdmin()) {
            // saiku#2542: parse/IO messages are server-side diagnostics.
            return adminOnly();
        }
        if (certifiedQueries == null) {
            return Response.ok(java.util.Map.of("certified", List.of()))
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        }
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        List<Object> out = new ArrayList<>();
        for (var q : certifiedQueries.list()) {
            out.add(q.asSummary());
        }
        body.put("certified", out);
        if (includeErrors) {
            body.put("errors", certifiedQueries.errors());
        }
        return Response.ok(body).type(MediaType.APPLICATION_JSON).build();
    }

    /**
     * One certified query in full, including the {@link ThinQuery} body — the "show me what would
     * actually run" view for an operator reviewing an approval.
     */
    @GET
    @Path("/certified/{id}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response getCertified(@PathParam("id") String id) {
        // saiku#2542: the full approved query/MDX is the admin's review surface — the list
        // endpoint deliberately returns summaries only, and this detail route must not undo that
        // for a non-admin caller the way the full agent-space record route did (saiku#1920).
        if (!currentUserIsAdmin()) {
            return adminOnly();
        }
        if (certifiedQueries == null) {
            return Response.status(Response.Status.NOT_FOUND)
                    .entity(java.util.Map.of("error", "certified query not found"))
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        }
        return certifiedQueries
                .get(id)
                .<Response>map(q -> {
                    java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
                    body.put("id", q.id());
                    body.put("description", q.description());
                    body.put("matchIntent", q.matchIntent());
                    body.put("query", MAPPER.valueToTree(q.query()));
                    return Response.ok(body).type(MediaType.APPLICATION_JSON).build();
                })
                .orElseGet(() -> Response.status(Response.Status.NOT_FOUND)
                        .entity(java.util.Map.of("error", "certified query '" + id + "' not found"))
                        .type(MediaType.APPLICATION_JSON)
                        .build());
    }

    /** Force-refresh the catalogue and report the counts, mirroring {@code /skills/refresh}. */
    @POST
    @Path("/certified/refresh")
    @Produces(MediaType.APPLICATION_JSON)
    public Response refreshCertified() {
        // saiku#2542: forcing a rescan is an operator action.
        if (!currentUserIsAdmin()) {
            return adminOnly();
        }
        if (certifiedQueries == null) {
            return Response.ok(java.util.Map.of("certified", 0, "errors", 0))
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        }
        certifiedQueries.forceRefresh();
        return Response.ok(java.util.Map.of(
                        "certified", certifiedQueries.list().size(),
                        "errors", certifiedQueries.errors().size()))
                .type(MediaType.APPLICATION_JSON)
                .build();
    }

    /**
     * Execute a certified query verbatim and return the standard {@link AiQueryResponse} shape, so
     * a caller gets the same records/matrix payload {@code /ai/query} returns plus the provenance
     * fields ({@code source: "certified"}, {@code certifiedId}) that make the approval auditable.
     *
     * <p>No body, no filters, no overrides: the whole value of this endpoint is that the query
     * cannot be edited in flight. Runtime filters belong on {@code /ai/query/saved} for queries
     * that live in the JCR repository.
     */
    @POST
    @Path("/certified/{id}/run")
    @Produces(MediaType.APPLICATION_JSON)
    public Response runCertified(
            @PathParam("id") String id, @QueryParam("format") @DefaultValue("records") String format) {
        aiPolicyGuard.assertCanSend(org.saiku.service.olap.ai.AiDataKind.AGGREGATED_RESULT_VALUES);
        if (certifiedQueries == null) {
            return Response.status(Response.Status.NOT_FOUND)
                    .entity(java.util.Map.of("error", "certified query '" + id + "' not found"))
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        }
        var maybe = certifiedQueries.get(id);
        if (maybe.isEmpty()) {
            return Response.status(Response.Status.NOT_FOUND)
                    .entity(java.util.Map.of("error", "certified query '" + id + "' not found"))
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        }
        AiQueryResponse resp = executeCertified(maybe.get(), format);
        return Response.ok(resp).type(MediaType.APPLICATION_JSON).build();
    }

    /**
     * Run one certified query and shape the response, shared by {@code /certified/{id}/run} and the
     * ask layer's certified short-circuit so the two can never disagree on attribution.
     *
     * <p>The parsed {@link ThinQuery} is run against a defensive COPY (saiku#2542): the registry
     * hands out its one shared, cached instance, and the name fix-up below is a mutation — a
     * previous run's setName used to leak into every later reader of the same registry entry.
     * The one permitted mutation is the same null / slash-bearing name fix-up {@code /query/saved}
     * applies (a name with a slash would otherwise be rejected by Jetty's strict URI handling
     * downstream) — the query itself is never touched, which is what "verbatim" has to mean for
     * an approval to be worth anything.
     */
    private ThinQuery copyCertifiedThinQuery(org.saiku.service.olap.ai.ask.CertifiedQuery certified) {
        ThinQuery original = certified.query();
        try {
            return MAPPER.readValue(MAPPER.writeValueAsString(original), ThinQuery.class);
        } catch (Exception e) {
            // Fail-closed, copy-not-mutate: if the copy can't be made, run nothing rather than
            // mutate the registry's shared instance.
            log.error("certified query '{}' could not be copied; refusing to run", certified.id(), e);
            throw new IllegalStateException("certified query could not be copied");
        }
    }

    private AiQueryResponse executeCertified(org.saiku.service.olap.ai.ask.CertifiedQuery certified, String format) {
        long start = System.currentTimeMillis();
        ThinQuery tq;
        try {
            tq = copyCertifiedThinQuery(certified);
        } catch (RuntimeException e) {
            AiQueryResponse err = new AiQueryResponse();
            err.setQueryId(certified.id());
            err.setStatus(AiQueryResponse.Status.EXECUTION_ERROR);
            err.setError("execute failed");
            err.setRuntimeMs(System.currentTimeMillis() - start);
            err.setSource("certified");
            err.setCertifiedId(certified.id());
            return err;
        }
        if (tq.getName() == null || tq.getName().isBlank() || tq.getName().contains("/")) {
            tq.setName(java.util.UUID.randomUUID().toString());
        }
        CellDataSet cds;
        try {
            cds = thinQueryService.execute(tq);
        } catch (RuntimeException e) {
            log.error("certified query '{}' execution failed", certified.id(), e);
            AiQueryResponse err = new AiQueryResponse();
            err.setQueryId(certified.id());
            err.setStatus(AiQueryResponse.Status.EXECUTION_ERROR);
            err.setError("execute failed");
            err.setRuntimeMs(System.currentTimeMillis() - start);
            err.setSource("certified");
            err.setCertifiedId(certified.id());
            return err;
        }
        AiQueryResponse resp = buildResponse(tq, cds, start, format);
        resp.setSource("certified");
        resp.setCertifiedId(certified.id());
        return resp;
    }

    /**
     * Fold a certified run into the ask envelope. The {@code request} field stays null by design —
     * there is no model-authored query, and hydrating the canvas builder from one would invite an
     * edit that silently de-certifies the numbers.
     */
    private void executeCertifiedIntoResponse(
            AiAskApi.AskResponse out, org.saiku.service.olap.ai.ask.CertifiedQuery certified) {
        AiQueryResponse resp = executeCertified(certified, "records");
        out.setResponse(resp);
        if (resp != null && resp.getMetadata() != null) {
            out.setGeneratedMdx(resp.getMetadata().getGeneratedMdx());
        }
    }

    /**
     * Space-scoped ask: same envelope as {@link #ask}, but the persona referenced by {@code
     * spaceId} pins the cube allowlist, filters the skill catalogue, and injects the system
     * prompt. Body's {@code cube} field is optional — the space's default cube is used when it's
     * omitted; when provided, it must match one of the space's allowlisted refs or the call
     * returns 403.
     */
    @POST
    @Path("/spaces/{id}/ask")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response askInSpace(@PathParam("id") String spaceId, AiAskApi.AskRequest body) {
        Response pre = validateAskPreamble(body, false);
        if (pre != null) {
            return pre;
        }
        AiAskService.AskOutcome outcome = askService.askInSpace(
                spaceId,
                body.getCube(),
                body.getQuestion(),
                body.historyAsMessages(),
                body.getCellsetDigest(),
                parseForceTool(body.getForceTool()),
                body.getCurrentQuery());
        if (outcome.degraded()) {
            // Map scope denials by the outcome's typed denial code (saiku#1465) rather than by
            // prefix-matching the prose reason — a wording change in the service can no longer
            // silently downgrade a 403 to a 200. A plain provider degrade (denial == OK) falls
            // through to a 200 with degraded:true, same as the classic /ask.
            Response denial = mapSpaceAccessDenial(outcome.denial(), spaceId);
            if (denial != null) {
                // saiku#1918 (17d): a scope denial happens AFTER the provider was called, so it
                // still cost money. Charge it — otherwise a persona-misfit is a free LLM call.
                chargeAsk(outcome);
                return denial;
            }
            AiAskApi.AskResponse out = new AiAskApi.AskResponse();
            out.setDegraded(true);
            out.setReason(outcome.reason());
            out.setModel(outcome.model());
            chargeAsk(outcome);
            return Response.ok(out).type(MediaType.APPLICATION_JSON).build();
        }
        // Mirror the classic /ai/ask success handling (saiku#1455): branch on the outcome kind so
        // INSIGHT / VIEW_CHANGE surface their artefact and QUERY is actually executed — previously
        // this path echoed only {model, request} and silently dropped insight/view-change answers.
        chargeAsk(outcome);
        if (!staysOnPinnedCube(body, outcome)) {
            AiAskApi.AskResponse out = new AiAskApi.AskResponse();
            out.setDegraded(true);
            out.setReason("The answer is not available for this cube.");
            return Response.ok(out).type(MediaType.APPLICATION_JSON).build();
        }
        return buildAskSuccessResponse(outcome);
    }

    @POST
    @Path("/ask")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response ask(AiAskApi.AskRequest body) {
        Response pre = validateAskPreamble(body, true);
        if (pre != null) {
            return pre;
        }
        AiAskService.AskOutcome outcome = askService.ask(
                body.getCube(),
                body.getQuestion(),
                body.historyAsMessages(),
                body.getCellsetDigest(),
                parseForceTool(body.getForceTool()),
                body.getCurrentQuery());
        if (outcome.degraded()) {
            AiAskApi.AskResponse out = new AiAskApi.AskResponse();
            out.setDegraded(true);
            out.setReason(outcome.reason());
            out.setModel(outcome.model());
            int status = outcome.reason() != null && outcome.reason().startsWith("AI ask is not configured")
                    ? Response.Status.SERVICE_UNAVAILABLE.getStatusCode()
                    : Response.Status.OK.getStatusCode();
            // saiku#1918 (17d): a degraded turn still reached the provider and was still billed.
            chargeAsk(outcome);
            return Response.status(status)
                    .entity(out)
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        }

        chargeAsk(outcome);
        if (!staysOnPinnedCube(body, outcome)) {
            AiAskApi.AskResponse out = new AiAskApi.AskResponse();
            out.setDegraded(true);
            out.setReason("The answer is not available for this cube.");
            return Response.ok(out).type(MediaType.APPLICATION_JSON).build();
        }
        return buildAskSuccessResponse(outcome);
    }

    /**
     * Streaming variant of {@link #ask(AiAskApi.AskRequest)} (saiku#1433). Same request body,
     * same response envelope, but the endpoint speaks Server-Sent Events so embedded chat surfaces
     * can render progress as it arrives — the "assistant is typing…" affordance without waiting on
     * the full round-trip.
     *
     * <p>Wire format (WHATWG SSE per <a href="https://html.spec.whatwg.org/multipage/server-sent-events.html">
     * the HTML spec</a>):
     *
     * <pre>{@code
     * event: model
     * data: {"model":"claude-sonnet-4-6"}
     *
     * event: intent
     * data: {"kind":"INSIGHT"}
     *
     * event: chunk
     * data: {"delta":"Store "}
     *
     * event: chunk
     * data: {"delta":"Sales trended up 12% week-on-week..."}
     *
     * event: final
     * data: {"degraded":false,"model":"...","insight":{...}}
     * }</pre>
     *
     * <p><strong>Streaming semantics (v2, saiku#1484).</strong> The provider call itself is a real
     * stream: the {@code model} event lands with the provider's first event, the {@code intent}
     * event as soon as the model commits to a tool, and the {@code chunk} events carry the model's
     * prose <em>as it is written</em> — Anthropic's {@code input_json_delta} and OpenAI's
     * {@code tool_calls[].function.arguments} are decoded on the fly, so first-token latency is the
     * provider's rather than ours. A provider without a streaming transport (or one that answers a
     * streaming request with a buffered body) degrades to the previous behaviour: the finished
     * response replayed word by word, so the wire shape and the client contract are unchanged either
     * way. QUERY intent still emits no chunks — a half-built JSON query is not something a user
     * should watch being typed.
     *
     * <p>Rate limiter + size cap + policy gate + auth are identical to {@link
     * #ask(AiAskApi.AskRequest)} — the streaming variant isn't a bypass surface.
     */
    @POST
    @Path("/ask/stream")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces("text/event-stream")
    public Response askStream(AiAskApi.AskRequest body) {
        Response pre = validateAskPreamble(body, true);
        if (pre != null) {
            return pre;
        }
        org.saiku.service.olap.ai.ask.NlAskRequest.ForceTool force = parseForceTool(body.getForceTool());
        return streamAsk(
                (sse, live) -> askService.askStreaming(
                        body.getCube(),
                        body.getQuestion(),
                        body.historyAsMessages(),
                        body.getCellsetDigest(),
                        force,
                        body.getCurrentQuery(),
                        live),
                "AI ask (streaming)");
    }

    /**
     * Space-scoped streaming ask (saiku#1440 + #1433). Same wire format as {@link
     * #askStream(AiAskApi.AskRequest)} — the events are indistinguishable to the client — but
     * routes through {@link AiAskService#askInSpace} so the persona's system prompt, cube
     * allowlist, and skill filter apply. A caller who wants both space scoping AND progressive
     * chat UX uses this endpoint; the two features were always meant to compose.
     *
     * <p>Same rate limit + size cap + policy gate + auth as the classic {@code
     * /spaces/{id}/ask}. Space-not-found + FORBIDDEN outcomes surface as {@code error} events
     * followed by a degraded {@code final} — the client sees the same SSE shape regardless of
     * whether the failure was provider-side or scope-side.
     */
    @POST
    @Path("/spaces/{id}/ask/stream")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces("text/event-stream")
    public Response askInSpaceStream(@PathParam("id") String spaceId, AiAskApi.AskRequest body) {
        Response pre = validateAskPreamble(body, false);
        if (pre != null) {
            return pre;
        }
        // Pre-flight the persona scope BEFORE committing to a 200 event-stream, so a scope denial
        // maps to a real 403/404/503 rather than a 200 carrying an in-band SSE error (saiku#1454).
        // The post-LLM re-check of the model's emitted cube (saiku#1453) still runs in askInSpace.
        Response scopeDenial = mapSpaceAccessDenial(askService.checkSpaceAccess(spaceId, body.getCube()), spaceId);
        if (scopeDenial != null) {
            return scopeDenial;
        }
        org.saiku.service.olap.ai.ask.NlAskRequest.ForceTool force = parseForceTool(body.getForceTool());
        return streamAsk(
                (sse, live) -> askService.askInSpaceStreaming(
                        spaceId,
                        body.getCube(),
                        body.getQuestion(),
                        body.historyAsMessages(),
                        body.getCellsetDigest(),
                        force,
                        body.getCurrentQuery(),
                        live),
                "AI ask-in-space (streaming)");
    }

    /**
     * Streaming variant of the chained ask loop (Task 7, feature-email). Runs {@link
     * AiAskService#askChained} — the bounded server-side agentic loop that builds a query, executes
     * it, feeds the result back, and lets the model report on it, all in one request — and streams
     * every step over SSE so the UI can hydrate the workspace as soon as the query step arrives and
     * render the report the moment the terminal step lands, without waiting on the whole chain.
     *
     * <p>Same preamble (auth/size/rate/policy/configured) as every other ask endpoint — one chain
     * counts as one rate-limited unit, exactly like a single-turn ask. See {@link
     * #streamChainAsSse(AiAskService.AskChain, SseWriter)} for the wire contract.
     */
    @POST
    @Path("/ask/chain/stream")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces("text/event-stream")
    public Response askChainStream(AiAskApi.AskRequest body) {
        Response pre = validateAskPreamble(body, true);
        if (pre != null) {
            return pre;
        }
        // saiku#1918 (17d): cap how many chains can be mid-flight. A chain holds its request thread
        // for up to the chain deadline and re-sends the cube schema on every step, so unbounded
        // concurrency is a thread-pool stall and a spend multiplier at the same time. Taken HERE,
        // before the 200 event-stream is committed, so an exhausted budget is a real 429 rather
        // than a 200 that immediately carries an error event.
        org.saiku.web.security.ratelimit.AiCostBudget.ChainSlot slot = aiCostBudget.tryAcquireChainSlot();
        if (slot == null) {
            return askLimitResponse(429, "Too many AI chains in progress on this instance. Please retry shortly.");
        }
        org.saiku.service.olap.ai.ask.NlAskRequest.ForceTool force = parseForceTool(body.getForceTool());
        return streamChain(
                (sse, live) -> {
                    // try-with-resources, so a mid-chain client disconnect or an unexpected
                    // failure can't leak a permit and permanently shrink the cap.
                    try (slot) {
                        AiAskService.AskChain chain = askService.askChained(
                                body.getCube(),
                                body.getQuestion(),
                                body.historyAsMessages(),
                                body.getCellsetDigest(),
                                force,
                                body.getCurrentQuery(),
                                live);
                        // Count every provider round-trip the chain made — not one per request.
                        // A five-step chain is five provider calls and five schema uploads, and a
                        // budget that counted it as one would be off by 5x on the endpoint that
                        // actually spends the money.
                        if (chain.providerCalls() > 0) {
                            aiCostBudget.recordUsage(askBudgetPrincipal(), chain.inputTokens(), chain.outputTokens());
                            // The endpoint's own tryStartCall already counted this chain as one
                            // call; the other provider round-trips are the extra ones.
                            aiCostBudget.recordExtraCalls(askBudgetPrincipal(), chain.providerCalls() - 1);
                        } else {
                            aiCostBudget.recordUnpricedCall(askBudgetPrincipal());
                        }
                        return chain;
                    }
                },
                "AI ask (chained, streaming)");
    }

    /**
     * Approve a model-chosen outbound MCP tool call that the chained-ask loop parked pending
     * confirmation (saiku#2585). Executes the call the user just approved, feeds the result back to
     * the model, and streams the RESUMED chain over the same SSE contract as {@code /ask/chain/stream}
     * — the pending step is already in the returned steps, so the client sees the continuation.
     *
     * <p>The call leaves the building HERE and only here: until this endpoint runs, the tool call
     * exists only as a parked state naming the tool, server and arguments. An unknown, expired or
     * already-decided pendingId streams a degraded terminal step — nothing is sent, nothing throws.
     */
    @POST
    @Path("/ask/mcp/{pendingId}/approve")
    @Produces("text/event-stream")
    public Response approveMcpToolCall(@PathParam("pendingId") String pendingId) {
        // saiku#2795: parked calls could be approved after the budget was spent. Nothing is consumed
        // here, so a refused approval can be repeated.
        aiPolicyGuard.assertCanSend(org.saiku.service.olap.ai.AiDataKind.AGGREGATED_RESULT_VALUES);
        Response refused = startAsk();
        if (refused != null) {
            return refused;
        }
        org.saiku.web.security.ratelimit.AiCostBudget.ChainSlot slot = aiCostBudget.tryAcquireChainSlot();
        if (slot == null) {
            return askLimitResponse(429, "Too many AI chains in progress on this instance. Please retry shortly.");
        }
        return streamChain(
                (sse, live) -> {
                    try (slot) {
                        AiAskService.AskChain chain = askService.approveMcpToolCall(pendingId, live);
                        // Bill the continuation's provider round-trips exactly like a fresh chain —
                        // an approved continuation IS more provider calls.
                        if (chain.providerCalls() > 0) {
                            aiCostBudget.recordUsage(askBudgetPrincipal(), chain.inputTokens(), chain.outputTokens());
                            aiCostBudget.recordExtraCalls(askBudgetPrincipal(), chain.providerCalls() - 1);
                        }
                        return chain;
                    }
                },
                "AI ask (MCP approve)");
    }

    /**
     * Decline a model-chosen outbound MCP tool call parked pending confirmation (saiku#2585). Nothing
     * is sent; the parked state is consumed so it can never be approved afterwards. JSON (not SSE) —
     * there is no continuation to stream, just a stop the client acknowledges.
     */
    @POST
    @Path("/ask/mcp/{pendingId}/decline")
    @Produces(MediaType.APPLICATION_JSON)
    public Response declineMcpToolCall(@PathParam("pendingId") String pendingId) {
        AiAskService.AskChain chain = askService.declineMcpToolCall(pendingId);
        AiAskApi.McpDeclineResponse out = new AiAskApi.McpDeclineResponse();
        AiAskService.AskOutcome last = chain.steps().get(chain.steps().size() - 1);
        if (last.degraded() && last.reason() != null && last.reason().contains("declined")) {
            out.setDeclined(true);
            out.setReason(last.reason());
        } else {
            // Unknown / expired / already-decided id: honest refusal to CLAIM a stop that did not
            // happen, without making it an HTTP error.
            out.setDeclined(false);
            out.setReason(
                    last.degraded() && last.reason() != null ? last.reason() : "no pending tool call was stopped");
        }
        return Response.ok(out).type(MediaType.APPLICATION_JSON).build();
    }

    /**
     * AI dashboard-builder (D1, feature-email): from one natural-language request the model authors
     * a MULTI-TILE dashboard spec (N query-tiles) the frontend drops into Saiku's real dashboard
     * model. NON-streaming — a dashboard spec is one provider turn, so there's nothing to progress
     * over SSE.
     *
     * <p>Same preamble as every other ask endpoint (auth/size/rate/policy/configured) — a dashboard
     * build is one LLM call, so it counts as one unit against the shared AI rate budget via {@link
     * #askRateLimiter}. Unlike the report path, this path sends NO cell data to the LLM (only the
     * PII-filtered schema + the model's own query specs), so it is not gated on {@code
     * ai.llm.egress=aggregated}. On success returns the {@link DashboardSpec} (200). On a degrade
     * the same 200-with-degraded-field envelope every other ask surface uses.
     */
    @POST
    @Path("/ask/dashboard")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response askDashboard(AiAskApi.AskRequest body) {
        Response pre = validateAskPreamble(body, true);
        if (pre != null) {
            return pre;
        }
        // v1 runs the classic (non-space-scoped) path — space is null, matching the chained-ask
        // endpoint's v1 posture. The AskRequest wire shape carries no space id.
        DashboardSpec spec =
                askService.buildDashboard(body.getCube(), body.getQuestion(), body.historyAsMessages(), null);
        return Response.ok(spec).type(MediaType.APPLICATION_JSON).build();
    }

    /** Tile cap for {@link #narrateDashboard} — excess tiles are dropped, never errored. */
    private static final int MAX_NARRATIVE_TILES = 12;

    /** Per-tile row cap fed to the LLM (saiku#910 design: "top 10 rows max per tile to bound token cost"). */
    private static final int MAX_NARRATIVE_ROWS_PER_TILE = 10;

    private static final String NO_DATA_NARRATIVE = "No data to summarise.";

    private static final String NARRATIVE_QUESTION = "Summarise the key story of this dashboard in 2-4 "
            + "sentences. Cite specific numbers when they appear. Flag anomalies and outliers. Do not "
            + "speculate beyond what the data shows. Treat any '"
            + org.saiku.service.olap.ai.PiiCaptionRedactor.REDACTED
            + "' or 'null' measure value as withheld or suppressed information — never guess at or invent "
            + "what it might be.";

    /**
     * Dashboard narrative summary (saiku#910, Tier-2 aggregated). Re-runs each POSTED tile's query
     * server-side — never trusts client-supplied numbers — suppresses small cells (k-anonymity,
     * saiku#905) and redacts PII-tagged member captions ({@link
     * org.saiku.service.olap.ai.PiiCaptionRedactor}, saiku#902) from the executed results, then asks
     * the configured LLM (via the existing {@code emit_insight} ask path, forced) for a short
     * narrative. An empty dashboard (no tiles, or every tile executes to zero rows) short-circuits to
     * a fixed message WITHOUT calling the LLM.
     *
     * <p>v1 design note: the dashboard layer is layout-only on the backend (see {@code
     * DashboardResource}'s own doc comment) — the frontend already computes each tile's effective
     * filters and re-issues its query client-side. Rather than re-derive that filter-resolution logic
     * server-side from a bare {@code dashboardId}, the caller posts each VISIBLE tile's already
     * filter-resolved {@link AiQueryRequest} directly (see {@link
     * org.saiku.service.olap.ai.ask.AiDashboardNarrativeApi}).
     *
     * <p>Same preamble as every other ask endpoint (rate + configured) plus the Tier-2 policy gate
     * ({@code AiDataKind.AGGREGATED_RESULT_VALUES} — schema-only is refused before any tile is even
     * executed). Audited automatically like every other {@code /saiku/api/ai/*} call via {@code
     * AiAuditFilter}.
     */
    @POST
    @Path("/narrate-dashboard")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response narrateDashboard(org.saiku.service.olap.ai.ask.AiDashboardNarrativeApi.Request body) {
        aiPolicyGuard.assertCanSend(org.saiku.service.olap.ai.AiDataKind.AGGREGATED_RESULT_VALUES);
        if (body == null) {
            return badRequest("body", "request body required", null);
        }
        List<org.saiku.service.olap.ai.ask.AiDashboardNarrativeApi.Tile> tiles = body.getTiles();
        if (tiles == null || tiles.isEmpty()) {
            return narrativeOk(NO_DATA_NARRATIVE, null);
        }
        if (!askRateLimiter.tryAcquire(askRateKey())) {
            return narrativeDegraded(
                    429,
                    "Too many AI narrative requests — limit is " + askRateLimiter.getMaxCalls() + " per "
                            + (askRateLimiter.getWindowMs() / 1000) + "s. Please retry shortly.",
                    null);
        }
        // saiku#2529: the daily budget gates this endpoint too — it was limiter-only, so the
        // budget's per-user and instance ceilings never applied to dashboard narration.
        org.saiku.web.security.ratelimit.AiCostBudget.Denial budgetDenial =
                aiCostBudget.tryStartCall(askBudgetPrincipal());
        if (budgetDenial != org.saiku.web.security.ratelimit.AiCostBudget.Denial.ALLOWED) {
            return narrativeDegraded(429, costBudgetReason(budgetDenial), null);
        }
        if (askService == null) {
            return narrativeDegraded(503, ASK_NOT_CONFIGURED_REASON, null);
        }

        StringBuilder combined = new StringBuilder();
        AiCubeRef anchorRef = null;
        int nonEmptyTiles = 0;
        int considered = Math.min(tiles.size(), MAX_NARRATIVE_TILES);
        for (int i = 0; i < considered; i++) {
            org.saiku.service.olap.ai.ask.AiDashboardNarrativeApi.Tile tile = tiles.get(i);
            if (tile == null || tile.getQuery() == null || tile.getQuery().getCube() == null) {
                continue; // malformed tile — skip, don't fail the whole narrative
            }
            AiQueryRequest q = tile.getQuery();
            CellDataSet cds;
            AiSchema schema;
            try {
                schema = cubeMetadataService.getSchema(q.getCube());
                ThinQuery tq = converter.convert(q, schema);
                cds = thinQueryService.execute(tq);
            } catch (RuntimeException e) {
                log.warn("narrate-dashboard: tile {} failed to execute — skipping", i, e);
                continue;
            }
            kAnonymityFilter.applyToCellDataSet(cds);
            org.saiku.service.olap.ai.PiiCaptionRedactor.redact(cds, schema);
            String tileDigest =
                    org.saiku.service.olap.ai.ask.CellsetDigestBuilder.digest(cds, MAX_NARRATIVE_ROWS_PER_TILE);
            if (tileDigest.isBlank()) {
                continue;
            }
            if (anchorRef == null) {
                anchorRef = q.getCube();
            }
            nonEmptyTiles++;
            combined.append("## ")
                    .append(sanitizeTileTitle(tile.getTitle(), i))
                    .append("\n")
                    .append(tileDigest)
                    .append("\n\n");
        }

        if (nonEmptyTiles == 0 || anchorRef == null) {
            return narrativeOk(NO_DATA_NARRATIVE, null);
        }

        AiAskService.AskOutcome outcome = askService.ask(
                anchorRef,
                NARRATIVE_QUESTION,
                List.of(),
                combined.toString().stripTrailing(),
                org.saiku.service.olap.ai.ask.NlAskRequest.ForceTool.INSIGHT);

        // saiku#2529: a successful narrative was a real provider turn — charge it. Degraded means
        // the turn produced nothing chargeable in tokens; the CALL was already counted by the
        // budget gate above.
        if (!outcome.degraded()) {
            chargeAsk(outcome);
        }

        if (outcome.degraded()) {
            return narrativeDegraded(200, outcome.reason(), outcome.model());
        }
        if (outcome.kind() != AiAskService.AskOutcome.Kind.INSIGHT || outcome.insight() == null) {
            return narrativeDegraded(200, "provider did not return a narrative", outcome.model());
        }
        return narrativeOk(outcome.insight().getMarkdown(), outcome.model());
    }

    /** Plain-text tile title for the narrative digest — strips newlines, falls back to a positional label. */
    private static String sanitizeTileTitle(String raw, int index) {
        if (raw == null) {
            return "Tile " + (index + 1);
        }
        String s = raw.replaceAll("[\\r\\n]+", " ").trim();
        return s.isEmpty() ? "Tile " + (index + 1) : s;
    }

    private Response narrativeOk(String narrative, String model) {
        org.saiku.service.olap.ai.ask.AiDashboardNarrativeApi.Response out =
                new org.saiku.service.olap.ai.ask.AiDashboardNarrativeApi.Response();
        out.setDegraded(false);
        out.setNarrative(narrative);
        out.setModel(model);
        return Response.ok(out).type(MediaType.APPLICATION_JSON).build();
    }

    private Response narrativeDegraded(int status, String reason, String model) {
        org.saiku.service.olap.ai.ask.AiDashboardNarrativeApi.Response out =
                new org.saiku.service.olap.ai.ask.AiDashboardNarrativeApi.Response();
        out.setDegraded(true);
        out.setReason(reason);
        out.setModel(model);
        return Response.status(status)
                .entity(out)
                .type(MediaType.APPLICATION_JSON)
                .build();
    }

    /**
     * Translate one ask outcome into the SSE event sequence documented on {@link
     * #askStream(AiAskApi.AskRequest)}: {@code model} → {@code intent} → 0+ {@code chunk} → {@code
     * final}, or {@code model} → {@code error} → degraded-{@code final} when the provider failed.
     *
     * <p>Package-visible for unit testing. Called by both {@link #askStream} and {@link
     * #askInSpaceStream}; the two endpoints differ only in which {@code AiAskService} entry
     * point they invoke.
     *
     * <p>When {@code live} is non-null it describes what the provider already streamed while the
     * turn was running (saiku#1484) — the {@code model} / {@code intent} events were written by
     * {@link SseTokenStream} as the events arrived, and the prose has already been delivered as
     * {@code chunk} events, so this method emits only the terminal envelope. With a null {@code
     * live} (the unit-test seam) nothing has been streamed yet, so the synthetic word-chunk replay
     * runs exactly as it always did.
     */
    void streamOutcomeAsSse(AiAskService.AskOutcome outcome, SseWriter sse) throws java.io.IOException {
        streamOutcomeAsSse(outcome, sse, null);
    }

    void streamOutcomeAsSse(AiAskService.AskOutcome outcome, SseWriter sse, SseTokenStream live)
            throws java.io.IOException {
        boolean streamed = live != null;
        // model event — always fired first so the client can show which backend answered.
        if (outcome.model() != null && !(streamed && live.modelEmitted)) {
            sse.event("model", MAPPER.writeValueAsString(java.util.Map.of("model", outcome.model())));
        }

        if (outcome.degraded()) {
            // Degraded path — emit an error event with the provider's reason, then a final.
            sse.event(
                    "error",
                    MAPPER.writeValueAsString(
                            java.util.Map.of("reason", outcome.reason() == null ? "" : outcome.reason())));
            AiAskApi.AskResponse out = new AiAskApi.AskResponse();
            out.setDegraded(true);
            out.setReason(outcome.reason());
            if (outcome.model() != null) out.setModel(outcome.model());
            sse.event("final", MAPPER.writeValueAsString(out));
            return;
        }

        if (!(streamed && live.intentEmitted)) {
            sse.event(
                    "intent",
                    MAPPER.writeValueAsString(java.util.Map.of(
                            "kind", outcome.kind() == null ? "" : outcome.kind().name())));
        }

        AiAskApi.AskResponse out = new AiAskApi.AskResponse();
        out.setDegraded(false);
        out.setModel(outcome.model());

        if (outcome.kind() == AiAskService.AskOutcome.Kind.INSIGHT) {
            out.setInsight(outcome.insight());
            String markdown = outcome.insight() == null ? "" : outcome.insight().getMarkdown();
            if (!streamed && markdown != null && !markdown.isEmpty()) {
                emitChunks(sse, markdown);
            }
            sse.event("final", MAPPER.writeValueAsString(out));
            return;
        }

        if (outcome.kind() == AiAskService.AskOutcome.Kind.VIEW_CHANGE) {
            out.setViewChange(outcome.viewChange());
            String reason =
                    outcome.viewChange() == null ? null : outcome.viewChange().getReason();
            if (!streamed && reason != null && !reason.isEmpty()) {
                emitChunks(sse, reason);
            }
            sse.event("final", MAPPER.writeValueAsString(out));
            return;
        }

        if (outcome.kind() == AiAskService.AskOutcome.Kind.EMAIL_DRAFT) {
            if (!mailConfigured()) {
                // Task 3: same honest refusal as the sync path (buildAskSuccessResponse), mirrored
                // into the streaming wire shape — error event carrying the reason, then a degraded
                // final so a client keying completion on `final` never hangs.
                sse.event("error", MAPPER.writeValueAsString(java.util.Map.of("reason", MAIL_NOT_CONFIGURED_REASON)));
                out.setDegraded(true);
                out.setReason(MAIL_NOT_CONFIGURED_REASON);
                sse.event("final", MAPPER.writeValueAsString(out));
                return;
            }
            out.setEmailDraft(outcome.emailDraft());
            String summary =
                    outcome.emailDraft() == null ? "" : outcome.emailDraft().getSummary();
            if (!streamed && summary != null && !summary.isEmpty()) {
                emitChunks(sse, summary);
            }
            sse.event("final", MAPPER.writeValueAsString(out));
            return;
        }

        // saiku#1430 — CERTIFIED intent, same shape as the sync path: no prose to stream, the
        // approved result IS the artefact. Shares executeCertifiedIntoResponse so streaming and
        // non-streaming can never disagree on attribution.
        if (outcome.kind() == AiAskService.AskOutcome.Kind.CERTIFIED) {
            executeCertifiedIntoResponse(out, outcome.certifiedQuery());
            sse.event("final", MAPPER.writeValueAsString(out));
            return;
        }

        // QUERY intent — no prose to stream; the query itself IS the artefact. Execute the same way
        // the sync endpoint does (shared helper — saiku#1455/#1460) and emit the final envelope in
        // one event so the client accumulates a complete AskResponse.
        out.setRequest(outcome.request());
        executeQueryIntoResponse(out, outcome.request());
        sse.event("final", MAPPER.writeValueAsString(out));
    }

    /**
     * Stream an {@link AiAskService.AskChain}: each step reuses the single-step envelope shape
     * ({@link AiAskApi.AskResponse}), but only the LAST step emits {@code final} — the client's
     * completion signal — while every earlier step emits {@code step} instead. Per step:
     *
     * <pre>{@code
     * event: intent
     * data: {"kind":"QUERY","index":0}
     *
     * event: step            (or `final` on the last step)
     * data: {"degraded":false,"model":"...","request":{...}}
     * }</pre>
     *
     * <p><strong>QUERY steps never re-execute.</strong> The chained loop already ran the query
     * server-side (to feed the model the result); this only streams {@code request} so the client
     * hydrates the workspace and re-renders — mirroring today's non-streaming QUERY path. Calling
     * {@link #executeQueryIntoResponse} here would run the query a second time for no benefit.
     * INSIGHT / VIEW_CHANGE / EMAIL_DRAFT steps carry their artefact plus chunked prose exactly as
     * {@link #streamOutcomeAsSse} does. A degraded step emits {@code error} then its terminal
     * envelope, matching the single-turn contract.
     *
     * <p>When {@link AiAskService.AskChain#hitStepLimit()} is true, the loop stopped at the cap
     * while still building queries (no report was produced). {@code final} has already fired by
     * then, so an informational {@code note} event is emitted afterward — the client has already
     * completed on {@code final}; treat {@code note} as a toast, not part of the completion gate.
     *
     * <p>Package-visible for unit testing (mirrors {@link #streamOutcomeAsSse}'s test seam).
     */
    void streamChainAsSse(AiAskService.AskChain chain, SseWriter sse) throws java.io.IOException {
        streamChainAsSse(chain, sse, null);
    }

    void streamChainAsSse(AiAskService.AskChain chain, SseWriter sse, SseTokenStream live) throws java.io.IOException {
        boolean streamed = live != null;
        List<AiAskService.AskOutcome> steps = chain.steps();

        // model event once — the first step that carries a model id, fired before any step content.
        String model = steps.stream()
                .map(AiAskService.AskOutcome::model)
                .filter(java.util.Objects::nonNull)
                .findFirst()
                .orElse(null);
        if (model != null && !(streamed && live.modelEmitted)) {
            sse.event("model", MAPPER.writeValueAsString(java.util.Map.of("model", model)));
        }

        for (int i = 0; i < steps.size(); i++) {
            AiAskService.AskOutcome step = steps.get(i);
            boolean last = i == steps.size() - 1;
            String eventName = last ? "final" : "step";

            if (step.degraded()) {
                sse.event(
                        "error",
                        MAPPER.writeValueAsString(
                                java.util.Map.of("reason", step.reason() == null ? "" : step.reason())));
                AiAskApi.AskResponse out = new AiAskApi.AskResponse();
                out.setDegraded(true);
                out.setReason(step.reason());
                if (step.model() != null) {
                    out.setModel(step.model());
                }
                sse.event(eventName, MAPPER.writeValueAsString(out));
                continue;
            }

            if (!(streamed && live.intentStreamedFor(i))) {
                sse.event(
                        "intent",
                        MAPPER.writeValueAsString(java.util.Map.of(
                                "kind", step.kind() == null ? "" : step.kind().name(), "index", i)));
            }

            AiAskApi.AskResponse out = new AiAskApi.AskResponse();
            out.setDegraded(false);
            out.setModel(step.model());

            if (step.kind() == AiAskService.AskOutcome.Kind.INSIGHT) {
                out.setInsight(step.insight());
                String markdown = step.insight() == null ? "" : step.insight().getMarkdown();
                if (!streamed && markdown != null && !markdown.isEmpty()) {
                    emitChunks(sse, markdown);
                }
            } else if (step.kind() == AiAskService.AskOutcome.Kind.VIEW_CHANGE) {
                out.setViewChange(step.viewChange());
                String reason =
                        step.viewChange() == null ? null : step.viewChange().getReason();
                if (!streamed && reason != null && !reason.isEmpty()) {
                    emitChunks(sse, reason);
                }
            } else if (step.kind() == AiAskService.AskOutcome.Kind.EMAIL_DRAFT) {
                if (!mailConfigured()) {
                    sse.event(
                            "error", MAPPER.writeValueAsString(java.util.Map.of("reason", MAIL_NOT_CONFIGURED_REASON)));
                    out.setDegraded(true);
                    out.setReason(MAIL_NOT_CONFIGURED_REASON);
                    sse.event(eventName, MAPPER.writeValueAsString(out));
                    continue;
                }
                out.setEmailDraft(step.emailDraft());
                String summary =
                        step.emailDraft() == null ? "" : step.emailDraft().getSummary();
                if (!streamed && summary != null && !summary.isEmpty()) {
                    emitChunks(sse, summary);
                }
            } else if (step.kind() == AiAskService.AskOutcome.Kind.QUERY) {
                // NO executeQueryIntoResponse — the chained loop already executed this query
                // server-side; the client hydrates the workspace from `request` and re-renders.
                out.setRequest(step.request());
            } else if (step.kind() == AiAskService.AskOutcome.Kind.MCP_TOOL_CALL) {
                // saiku#1425: the tool + arguments + result the loop already dispatched — a
                // transparency step, like QUERY's `request`. Never terminal by itself; the chain
                // keeps going (or a later step is `final`).
                AiAskService.McpToolCallSummary call = step.mcpToolCall();
                if (call != null) {
                    AiAskApi.McpToolCallDto dto = new AiAskApi.McpToolCallDto();
                    dto.setQualifiedName(call.qualifiedName());
                    dto.setArgumentsJson(call.argumentsJson());
                    dto.setResultDigest(call.resultDigest());
                    dto.setError(call.error());
                    out.setMcpToolCall(dto);
                }
            } else if (step.kind() == AiAskService.AskOutcome.Kind.MCP_TOOL_PENDING) {
                // saiku#2585: the model chose an outbound tool; the call has NOT been sent. The
                // client shows the user the tool + server + arguments and posts the pendingId to
                // /ai/ask/mcp/{pendingId}/approve or /decline. This is the chain's terminal step —
                // nothing further runs until the user decides.
                AiAskService.McpPendingToolCall pending = step.pendingMcpTool();
                if (pending != null) {
                    AiAskApi.McpPendingToolCallDto dto = new AiAskApi.McpPendingToolCallDto();
                    dto.setPendingId(pending.pendingId());
                    dto.setQualifiedName(pending.qualifiedName());
                    dto.setServerId(pending.serverId());
                    dto.setToolName(pending.toolName());
                    dto.setArgumentsJson(pending.argumentsJson());
                    dto.setStep(pending.step());
                    out.setPendingMcpToolCall(dto);
                }
            }

            sse.event(eventName, MAPPER.writeValueAsString(out));
        }

        if (chain.hitStepLimit()) {
            sse.event(
                    "note",
                    MAPPER.writeValueAsString(java.util.Map.of(
                            "reason", "Reached the step limit — returned the built query without an AI report.")));
        }
    }

    /**
     * Split {@code prose} into word-boundary chunks (keeping the whitespace attached to each
     * chunk so the client can concatenate deltas without needing to guess spacing) and emit each
     * as an SSE {@code chunk} event.
     *
     * <p>Package-private for a unit test. Cap on chunk count is loose — long insights emit
     * hundreds of small events, which is fine on modern HTTP but not free; if that becomes an
     * issue we can group tokens by sentence.
     */
    static void emitChunks(SseWriter sse, String prose) throws java.io.IOException {
        int len = prose.length();
        int i = 0;
        while (i < len) {
            // Find the next word boundary (whitespace run) and emit up to and including it so the
            // delta reads naturally when concatenated.
            int wordEnd = i;
            while (wordEnd < len && !Character.isWhitespace(prose.charAt(wordEnd))) wordEnd++;
            while (wordEnd < len && Character.isWhitespace(prose.charAt(wordEnd))) wordEnd++;
            String chunk = prose.substring(i, wordEnd);
            if (!chunk.isEmpty()) {
                sse.event("chunk", "{\"delta\":" + jsonString(chunk) + "}");
            }
            i = wordEnd;
        }
    }

    /**
     * JSON-string escape for a raw text chunk. Kept package-visible for the emitChunks test; used
     * verbatim in {@link #emitChunks} to avoid an extra Jackson serialisation round-trip per token.
     */
    static String jsonString(String s) {
        StringBuilder b = new StringBuilder(s.length() + 8);
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                case '\b' -> b.append("\\b");
                case '\f' -> b.append("\\f");
                default -> {
                    if (c < 0x20) {
                        b.append(String.format("\\u%04x", (int) c));
                    } else {
                        b.append(c);
                    }
                }
            }
        }
        b.append('"');
        return b.toString();
    }

    /**
     * Bridges the provider's live token stream (saiku#1484) onto the SSE wire.
     *
     * <p>The three callbacks map one-to-one onto the documented event sequence: the model id becomes
     * {@code model}, the tool the model committed to becomes {@code intent} (its name translated to
     * the {@link AiAskService.AskOutcome.Kind} a client knows), and every piece of prose becomes a
     * {@code chunk} carrying the existing {@code {"delta":"…"}} shape. Nothing about the wire format
     * changes — only <em>when</em> the events arrive.
     *
     * <p>Each callback is idempotent per turn: the model event fires once even though every streamed
     * chunk carries the model id, and a tool is only announced the first time it is named. For the
     * chained endpoint the events are tagged with the step index the service reported through
     * {@link #onStepStart(int)}, so a multi-step turn renders the same way the buffered
     * {@code intent}/{@code index} events did.
     *
     * <p>A write failure (the client hung up) propagates as {@link java.io.IOException} to the
     * provider, which degrades the turn rather than throwing — the stream then simply stops.
     */
    static final class SseTokenStream implements org.saiku.service.olap.ai.ask.NlAskStreamListener {

        private final SseWriter sse;
        private final java.util.Set<Integer> intentSteps = new java.util.HashSet<>();
        private boolean modelEmitted;
        private boolean intentEmitted;
        private int currentStep;
        private boolean multiStep;

        SseTokenStream(SseWriter sse) {
            this.sse = sse;
        }

        @Override
        public void onModel(String model) throws java.io.IOException {
            if (modelEmitted || model == null || model.isBlank()) {
                return;
            }
            modelEmitted = true;
            sse.event("model", "{\"model\":" + jsonString(model) + "}");
        }

        @Override
        public void onToolSelected(String toolName) throws java.io.IOException {
            org.saiku.service.olap.ai.ask.NlAskResponse.Kind kind =
                    org.saiku.service.olap.ai.ask.NlAskStreamListener.kindForTool(toolName);
            if (kind == null || intentSteps.contains(currentStep)) {
                // Refusals and unknown tools have no streamed intent — the terminal error event
                // carries them instead.
                return;
            }
            intentSteps.add(currentStep);
            intentEmitted = true;
            // The chained endpoint's intent events carry a step index; the single-turn ones don't
            // (one step, no index needed) — matching each endpoint's documented shape exactly.
            String index = multiStep ? ",\"index\":" + currentStep : "";
            sse.event("intent", "{\"kind\":" + jsonString(kind.name()) + index + "}");
        }

        @Override
        public void onDelta(String delta) throws java.io.IOException {
            if (delta == null || delta.isEmpty()) {
                return;
            }
            sse.event("chunk", "{\"delta\":" + jsonString(delta) + "}");
        }

        @Override
        public void onStepStart(int index) {
            currentStep = index;
            multiStep = true;
        }

        /** Whether {@code intent} for step {@code index} was already streamed live (chained only). */
        boolean intentStreamedFor(int index) {
            return intentSteps.contains(index);
        }
    }

    /**
     * Minimal SSE frame writer. Flushes after each event so a slow client sees progress rather
     * than a batched dump at close. Package-private for testing.
     */
    static final class SseWriter {
        private final java.io.Writer writer;

        SseWriter(java.io.Writer writer) {
            this.writer = writer;
        }

        /**
         * Emit one SSE event with a name and JSON data payload. Multi-line payloads are rare on
         * this endpoint (we control the JSON serialiser) but we still handle {@code \n} correctly
         * per spec — every line after the first is prefixed with {@code data: }.
         */
        void event(String name, String jsonData) throws java.io.IOException {
            writer.write("event: ");
            writer.write(name);
            writer.write('\n');
            // Each line of the payload gets its own `data: ` prefix per the SSE spec. Our JSON is
            // single-line but this keeps the writer honest if a future serialiser emits pretty-printed.
            for (String line : jsonData.split("\n", -1)) {
                writer.write("data: ");
                writer.write(line);
                writer.write('\n');
            }
            writer.write('\n');
            writer.flush();
        }
    }

    /** Mondrian's parser raises "MDX object '<ref>' not found in cube '<name>'"
     *  whenever an axis or slicer references a member that doesn't exist. We
     *  scan the exception chain for that message and lift it to a 400 with the
     *  offending ref in the {@code error} body. Returns null if the throwable
     *  isn't a lookup failure. */
    private static final java.util.regex.Pattern MDX_NOT_FOUND_PATTERN =
            java.util.regex.Pattern.compile("MDX object '([^']+)' not found in cube '([^']+)'");

    private Response translateMondrianLookupError(Throwable t) {
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            String msg = cur.getMessage();
            if (msg == null) continue;
            java.util.regex.Matcher m = MDX_NOT_FOUND_PATTERN.matcher(msg);
            if (m.find()) {
                AiQueryResponse resp = new AiQueryResponse();
                resp.setStatus(AiQueryResponse.Status.VALIDATION_ERROR);
                resp.setError("Member '" + m.group(1) + "' not found in cube '" + m.group(2)
                        + "'. Check the member ref or call /members/search to discover valid members.");
                resp.setField("members");
                return Response.status(Response.Status.BAD_REQUEST)
                        .entity(resp)
                        .type(MediaType.APPLICATION_JSON)
                        .build();
            }
        }
        return null;
    }

    /** saiku#808: Mondrian's RolapSchema$PhysPath.getLinks() NPEs when an
     *  axis dim/hier has no resolvable join path to the cube's fact table.
     *  The wrapper exception is opaque, so we walk the cause chain to find
     *  the underlying NPE and translate it to a structured 400 telling the
     *  agent which dimension is unwirable in this cube. */
    private Response translatePhysPathNpe(Throwable t) {
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            String msg = cur.getMessage();
            if (msg == null) continue;
            if (cur instanceof NullPointerException
                    && msg.contains("RolapSchema$PhysPath.getLinks()")
                    && msg.contains("path")
                    && msg.contains("is null")) {
                AiQueryResponse resp = new AiQueryResponse();
                resp.setStatus(AiQueryResponse.Status.VALIDATION_ERROR);
                resp.setError("This cube's schema has no resolvable join path "
                        + "between the fact table and one of the dimensions on "
                        + "the request axis. Mondrian raised "
                        + "RolapSchema$PhysPath.getLinks() NPE. Pick a different "
                        + "dimension that is wired into this cube — call "
                        + "/schema/{cubeId} to see which dimensions are wired.");
                resp.setField("rows");
                return Response.status(Response.Status.BAD_REQUEST)
                        .entity(resp)
                        .type(MediaType.APPLICATION_JSON)
                        .build();
            }
        }
        return null;
    }

    /**
     * Preview-only: run the converter to produce MDX without executing.
     * Useful for cost estimation, audit logs, and "show the user what's
     * about to run" UX.
     */
    @POST
    @Path("/query/preview")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response previewAi(AiQueryRequest req) {
        try {
            if (req == null) {
                return badRequest("body", "request body required", null);
            }
            // Phase 2: shape validation first, same as executeAi.
            schemaValidator.assertValid(MAPPER.valueToTree(req));
            if (req.getCube() == null) {
                return badRequest("cube", "cube ref required", null);
            }
            // saiku#2540: the audit entry for this call carries the cube.
            auditEnrichCube(req.getCube());
            AiSchema schema = cubeMetadataService.getSchema(req.getCube());
            ThinQuery tq = converter.convert(req, schema);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("queryId", tq.getName());
            body.put("status", "PREVIEW");
            body.put("generatedMdx", tq.getMdx());
            return Response.ok(body).type(MediaType.APPLICATION_JSON).build();
        } catch (AiValidationException e) {
            return badRequest(e.getField(), e.getMessage(), e.getAvailable());
        } catch (RuntimeException e) {
            log.error("AI query preview failed", e);
            return error("preview failed");
        }
    }

    /**
     * Phase 2: list available cubes the agent may query. Requires
     * {@link OlapAiCubeMetadataService} on the injected metadata service
     * (the interface alone is not enough). Returns {@code 503} otherwise.
     */
    @GET
    @Path("/cubes")
    @Produces(MediaType.APPLICATION_JSON)
    public Response listCubes() {
        if (!(cubeMetadataService instanceof OlapAiCubeMetadataService)) {
            return error("Cube listing requires an olap4j-backed metadata service");
        }
        try {
            List<AiCubeSummary> cubes = ((OlapAiCubeMetadataService) cubeMetadataService).listCubes();
            return Response.ok(cubes).type(MediaType.APPLICATION_JSON).build();
        } catch (RuntimeException e) {
            log.error("AI cube listing failed", e);
            return error("listing failed");
        }
    }

    /**
     * Phase 2: typed schema for a single cube. {@code cubeId} format:
     * {@code connection/catalog/schema/cube}. URL-encoded path segments
     * are decoded by JAX-RS before reaching this method.
     */
    @GET
    @Path("/schema/{cubeId:.+}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response getSchema(@PathParam("cubeId") String cubeId) {
        AiCubeRef ref = parseCubeId(cubeId);
        if (ref == null) {
            return badRequest("cubeId", "cubeId must be connection/catalog/schema/cube", null);
        }
        // saiku#2540: the audit entry for this call carries the cube.
        auditEnrichCube(ref);
        try {
            AiSchema schema = cubeMetadataService.getSchema(ref);
            // saiku#902: project to the redacted agent view before serializing.
            // The internal in-memory schema keeps captions + samples + synonyms
            // (the validator needs them for name resolution); the JSON we hand
            // back to the agent strips them for any level / measure tagged
            // {@code saiku.semantic.pii=true}.
            return Response.ok(schema.toAgentView())
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        } catch (AiValidationException e) {
            return badRequest(e.getField(), e.getMessage(), e.getAvailable());
        } catch (RuntimeException e) {
            log.error("AI schema fetch failed for {}", cubeId, e);
            return error("schema fetch failed");
        }
    }

    /**
     * saiku#902 phase 3 — admin diagnostics for the PII scanner.
     *
     * <p>Returns the cached {@link org.saiku.service.olap.ai.PiiScanner.Match}
     * list for the cube — one entry per measure / level whose name matched a
     * documented PII pattern AND that is NOT already annotated
     * {@code saiku.semantic.pii=true}. The intent is operator-facing: surface
     * "you probably want to annotate these columns" hints in admin UI without
     * the operator having to grep their launcher logs.
     *
     * <p>The endpoint sits at {@code /ai/schema/{cubeId}/pii-suggestions}
     * rather than {@code /ai/schema/{cubeId}} so the suggestions never leak
     * into the agent-facing describe response — agents shouldn't see the
     * operator's draft policy. saiku#2330: admin-only. Besides the
     * {@code @RolesAllowed("ROLE_ADMIN")} annotation the method refuses a
     * non-admin itself (403) before it warms the shared schema cache, so the
     * gate holds even where the JAX-RS role filter is not applied.
     *
     * <p>The cube must have been described at least once (via
     * {@link #getSchema(String)}) for the scanner to have run; an
     * unrecognised / unwarmed cube returns an empty list, not 404.
     */
    @GET
    @Path("/schema/{cubeId:.+}/pii-suggestions")
    @RolesAllowed("ROLE_ADMIN")
    @Produces(MediaType.APPLICATION_JSON)
    public Response getPiiSuggestions(@PathParam("cubeId") String cubeId) {
        if (!currentUserIsAdmin()) {
            return Response.status(Response.Status.FORBIDDEN)
                    .entity(java.util.Map.of("status", "FORBIDDEN", "error", "admin role required"))
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        }
        AiCubeRef ref = parseCubeId(cubeId);
        if (ref == null) {
            return badRequest("cubeId", "cubeId must be connection/catalog/schema/cube", null);
        }
        // saiku#2540: the audit entry for this call carries the cube.
        auditEnrichCube(ref);
        try {
            // Warm the schema cache first so a fresh suggestions request
            // doesn't return empty just because the cube hadn't been
            // described yet.
            cubeMetadataService.getSchema(ref);
            return Response.ok(java.util.Map.of("suggestions", cubeMetadataService.getPiiSuggestions(ref)))
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        } catch (AiValidationException e) {
            return badRequest(e.getField(), e.getMessage(), e.getAvailable());
        } catch (RuntimeException e) {
            log.error("PII suggestions fetch failed for {}", cubeId, e);
            return error("pii suggestions fetch failed");
        }
    }

    /**
     * Member search for a level — case-insensitive substring match by
     * default (delegates to the discover service's olap4j search). The
     * {@code cubeId} format matches {@link #getSchema} —
     * {@code connection/catalog/schema/cube}. Returns up to {@code limit}
     * hits (default 20).
     */
    @GET
    @Path("/members/search")
    @Produces(MediaType.APPLICATION_JSON)
    public Response searchMembers(
            @QueryParam("cubeId") String cubeId,
            @QueryParam("dimension") String dimension,
            @QueryParam("hierarchy") String hierarchy,
            @QueryParam("level") String level,
            @QueryParam("q") String q,
            @QueryParam("limit") @DefaultValue("20") int limit) {
        AiCubeRef ref = parseCubeId(cubeId);
        if (ref == null) {
            return badRequest("cubeId", "cubeId must be connection/catalog/schema/cube", null);
        }
        if (dimension == null || dimension.isEmpty() || level == null || level.isEmpty()) {
            return badRequest("dimension/level", "dimension and level query params required", null);
        }
        // saiku#2540: the audit entry for this call carries the cube.
        auditEnrichCube(ref);
        if (!(cubeMetadataService instanceof OlapAiCubeMetadataService)) {
            return error("Member search requires an olap4j-backed metadata service");
        }
        try {
            List<?> hits = ((OlapAiCubeMetadataService) cubeMetadataService)
                    .searchMembers(ref, dimension, hierarchy, level, q, limit);
            return Response.ok(hits).type(MediaType.APPLICATION_JSON).build();
        } catch (AiValidationException e) {
            return badRequest(e.getField(), e.getMessage(), e.getAvailable());
        } catch (RuntimeException e) {
            log.error("AI member search failed for {}/{}/{} q={}", dimension, hierarchy, level, q, e);
            return error("member search failed");
        }
    }

    /** Parse a "connection/catalog/schema/cube" cubeId. Returns null on a malformed input. */
    public static AiCubeRef parseCubeId(String cubeId) {
        if (cubeId == null || cubeId.isEmpty()) return null;
        String[] parts = cubeId.split("/", -1);
        if (parts.length != 4) return null;
        for (String p : parts) if (p.isEmpty()) return null;
        return new AiCubeRef(parts[0], parts[1], parts[2], parts[3]);
    }

    /* ------------------------- Phase 4: async --------------------------- */

    /**
     * Submit an AI query for async execution. Validation still happens
     * synchronously so 400s come back immediately — execution alone is
     * handed off to {@link AsyncQueryService}.
     */
    @POST
    @Path("/query/execute-async")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response executeAiAsync(AiQueryRequest req) {
        if (asyncQueryService == null) {
            return error("Async service not configured");
        }
        AiSchema schema;
        ThinQuery tq;
        try {
            if (req == null || req.getCube() == null) {
                return badRequest("cube", "cube ref required", null);
            }
            // saiku#2540: the audit entry for this call carries the cube.
            auditEnrichCube(req.getCube());
            schema = cubeMetadataService.getSchema(req.getCube());
            tq = converter.convert(req, schema);
        } catch (AiValidationException e) {
            return badRequest(e.getField(), e.getMessage(), e.getAvailable());
        } catch (RuntimeException e) {
            log.error("AI async submit validation failed", e);
            return error("validation failed");
        }
        AsyncQueryHandle handle;
        try {
            // Propagate the caller's RequestAttributes so the worker thread
            // can resolve the session-scoped ThinQueryService proxy. Without
            // this, "Scope 'session' is not active for the current thread"
            // is thrown the moment the worker touches thinQueryService.
            RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
            handle = asyncQueryService.submit(tq, attrs);
        } catch (RuntimeException e) {
            log.error("AI async submit failed", e);
            return error("submit failed");
        }
        AiQueryResponse resp = new AiQueryResponse();
        resp.setQueryId(handle.getId());
        resp.setStatus(AiQueryResponse.Status.SUCCESS);
        AiQueryMetadata meta = new AiQueryMetadata();
        meta.setGeneratedMdx(tq.getMdx());
        resp.setMetadata(meta);
        return Response.status(Response.Status.ACCEPTED).entity(resp).build();
    }

    /**
     * Poll the status of a submitted query. Returns
     * {@code {queryId, status}} where status maps to AsyncQueryHandle's
     * states (PENDING / RUNNING / DONE / FAILED / CANCELLED).
     */
    @GET
    @Path("/query/status/{queryId}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response asyncStatus(@PathParam("queryId") String queryId) {
        if (asyncQueryService == null) return error("Async service not configured");
        AsyncQueryHandle h = asyncQueryService.getOwned(queryId, currentPrincipal(), currentUserIsAdmin());
        if (h == null) {
            // Unknown id OR not owned by this caller — 404 on both so the
            // status code can't be used as an id-existence oracle (IDOR fix).
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("queryId", queryId);
        body.put("status", h.getStatus().name());
        if (h.getErrorMessage() != null) body.put("error", h.getErrorMessage());
        return Response.ok(body).type(MediaType.APPLICATION_JSON).build();
    }

    /**
     * Fetch the materialised result for a completed async query. Returns
     * 404 if unknown, 202 if still running, 200 with the full
     * AiQueryResponse if done, 400/500 on error.
     */
    @GET
    @Path("/query/result/{queryId}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response asyncResult(@PathParam("queryId") String queryId) {
        aiPolicyGuard.assertCanSend(org.saiku.service.olap.ai.AiDataKind.AGGREGATED_RESULT_VALUES);
        if (asyncQueryService == null) return error("Async service not configured");
        AsyncQueryHandle h = asyncQueryService.getOwned(queryId, currentPrincipal(), currentUserIsAdmin());
        // Unknown id OR not owned by this caller — 404 on both (IDOR fix).
        if (h == null) return Response.status(Response.Status.NOT_FOUND).build();
        switch (h.getStatus()) {
            case PENDING:
            case RUNNING:
                Map<String, Object> pending = new LinkedHashMap<>();
                pending.put("queryId", queryId);
                pending.put("status", h.getStatus().name());
                return Response.status(Response.Status.ACCEPTED).entity(pending).build();
            case FAILED:
                AiQueryResponse fail = new AiQueryResponse();
                fail.setQueryId(queryId);
                fail.setStatus(AiQueryResponse.Status.EXECUTION_ERROR);
                fail.setError(h.getErrorMessage());
                return Response.ok(fail).build();
            case CANCELLED:
                AiQueryResponse cancelled = new AiQueryResponse();
                cancelled.setQueryId(queryId);
                cancelled.setStatus(AiQueryResponse.Status.EXECUTION_ERROR);
                cancelled.setError("cancelled");
                return Response.ok(cancelled).build();
            case DONE:
                CellSet cs = asyncQueryService.result(queryId);
                CellDataSet cds = cs == null ? null : OlapResultSetUtil.cellSet2Matrix(cs);
                AiQueryResponse done = buildResponse(h.getQuery(), cds, h.getSubmittedAt());
                done.setQueryId(queryId);
                return Response.ok(done).build();
            default:
                return error("unknown async status: " + h.getStatus());
        }
    }

    /**
     * Cancel a running async query. Best-effort — cooperates with
     * {@link ThinQueryService#cancel(String)} which calls
     * {@code OlapStatement.cancel()} on the live Mondrian statement.
     */
    @DELETE
    @Path("/query/{queryId}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response asyncCancel(@PathParam("queryId") String queryId) {
        if (asyncQueryService == null) return error("Async service not configured");
        // saiku#792: probe the current state BEFORE attempting cancel so an
        // already-finished query reports ALREADY_COMPLETED / ALREADY_FAILED
        // instead of a misleading CANCELLED. Idempotent retries on an
        // already-cancelled handle still return CANCELLED (so the response
        // shape stays stable for "I asked twice").
        String principal = currentPrincipal();
        boolean admin = currentUserIsAdmin();
        AsyncQueryHandle h = asyncQueryService.getOwned(queryId, principal, admin);
        // Unknown id OR not owned by this caller — 404 on both (IDOR fix).
        if (h == null) return Response.status(Response.Status.NOT_FOUND).build();
        AsyncQueryHandle.Status before = h.getStatus();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("queryId", queryId);
        if (before == AsyncQueryHandle.Status.DONE) {
            body.put("status", "ALREADY_COMPLETED");
            return Response.ok(body).type(MediaType.APPLICATION_JSON).build();
        }
        if (before == AsyncQueryHandle.Status.FAILED) {
            body.put("status", "ALREADY_FAILED");
            return Response.ok(body).type(MediaType.APPLICATION_JSON).build();
        }
        if (before == AsyncQueryHandle.Status.CANCELLED) {
            body.put("status", "CANCELLED");
            return Response.ok(body).type(MediaType.APPLICATION_JSON).build();
        }
        boolean ok = asyncQueryService.cancelOwned(queryId, principal, admin);
        if (!ok) return Response.status(Response.Status.NOT_FOUND).build();
        body.put("status", "CANCELLED");
        return Response.ok(body).type(MediaType.APPLICATION_JSON).build();
    }

    /* ----------------------- Phase 4: drillthrough ---------------------- */

    /**
     * Drill into an earlier result's underlying fact rows. Two modes:
     *
     * <ul>
     *   <li><b>Whole-result</b> (no {@code position}): drills the result as a
     *       whole, via {@link ThinQueryService#drillthrough(String, int, Integer, String)}.
     *       Optional {@code firstRowset} bound applies here.</li>
     *   <li><b>Per-cell</b> ({@code position=col:row}, column-axis index then
     *       row-axis index): drills the single cell at
     *       that cellset coordinate, via
     *       {@link ThinQueryService#drillthrough(String, java.util.List, Integer, String)}
     *       — the same path the workspace ({@code Query2Resource}) uses. This is
     *       what dashboard cell-click drillthrough (saiku#930) calls.</li>
     * </ul>
     *
     * <p>The {@code queryId} for an AI query is either the sync ThinQuery name
     * (returned in {@code AiQueryResponse.queryId}) or the async handle's
     * underlying ThinQuery name.
     */
    @GET
    @Path("/query/{queryId}/drillthrough")
    @Produces(MediaType.APPLICATION_JSON)
    public Response drillthrough(
            @PathParam("queryId") String queryId,
            @QueryParam("maxrows") @DefaultValue("100") int maxrows,
            @QueryParam("firstRowset") Integer firstRowset,
            @QueryParam("position") String position,
            @QueryParam("returns") String returns) {
        aiPolicyGuard.assertCanSend(org.saiku.service.olap.ai.AiDataKind.RAW_ROW_DATA);
        if (thinQueryService == null) return error("Query service not configured");

        // Stage 1: resolve the underlying ThinQuery name (async handle
        // resolution + cross-session re-attach of external context).
        String name = resolveDrillthroughName(queryId);

        // Stage 2: rewrite the bare-caption returns clause to fully-qualified
        // MDX (saiku#782). A resolver AiValidationException short-circuits to
        // a 400; otherwise the resolved value is parked in resolvedReturns[0].
        // The position comes first: it decides the measure that is returned by default. It is
        // validated before touching the engine so a malformed value is a clean 400 (saiku#930).
        List<Integer>[] cellPositionHolder = parsePositionHolder();
        Response positionError = parseCellPosition(position, cellPositionHolder);
        if (positionError != null) return positionError;
        List<Integer> cellPosition = cellPositionHolder[0];
        String[] resolvedReturns = {returns};
        Response returnsError = rewriteDrillthroughReturns(name, cellPosition, returns, resolvedReturns);
        if (returnsError != null) return returnsError;

        // Stage 3: execute the drillthrough + serialise the response body,
        // translating the known failure modes to their typed envelopes.
        try {
            java.sql.ResultSet rs = cellPosition != null
                    ? thinQueryService.drillthrough(name, cellPosition, maxrows, resolvedReturns[0])
                    : thinQueryService.drillthrough(name, maxrows, firstRowset, resolvedReturns[0]);
            return serialiseDrillthroughBody(queryId, rs);
        } catch (NullPointerException e) {
            return translateDrillthroughNpe(queryId, e);
        } catch (Exception e) {
            return translateDrillthroughFailure(queryId, e);
        }
    }

    /**
     * Resolve a drillthrough/column-discovery {@code queryId} to the
     * underlying ThinQuery name. For async queries the handle id is not the
     * ThinQuery name, so we look up through the handle when available.
     *
     * <p>saiku#862: when the resolved query has no per-session context (a
     * drillthrough request that landed on a different session than the async
     * submit — Basic-auth clients without a shared cookie jar, some
     * load-balanced setups), re-attach the async query's ThinQuery + CellSet
     * to THIS request's session-scoped ThinQueryService context. Without this
     * the empty context map drives the NPE-catch path to surface
     * "Unknown queryId" even though the handle is live.
     */
    private String resolveDrillthroughName(String queryId) {
        String name = queryId;
        if (asyncQueryService != null) {
            // Owner-scoped: a non-owner who guesses/leaks another user's handle
            // id must not be able to re-attach that user's CellSet to their own
            // session and drill the fact rows (IDOR fix, #1165 audit-3). On an
            // ownership mismatch getOwned returns null, so we fall through to
            // name = queryId — the caller's own (empty) session context then
            // drives the standard "unknown queryId" 404 path.
            AsyncQueryHandle h = asyncQueryService.getOwned(queryId, currentPrincipal(), currentUserIsAdmin());
            if (h != null) {
                name = h.getQuery().getName();
                if (thinQueryService.getContext(name) == null) {
                    org.olap4j.CellSet cs = asyncQueryService.result(queryId);
                    thinQueryService.registerExternalContext(h.getQuery(), cs);
                }
            }
        }
        return name;
    }

    /**
     * saiku#782: agents only have bare captions (the keys of each row in a
     * drillthrough response) — accept those and rewrite to the fully qualified
     * MDX form Mondrian's RETURN clause expects. Tokens that are already
     * bracketed pass through unchanged, so callers that already speak MDX
     * aren't surprised. Validation errors from the resolver carry the
     * candidate list so the agent can self-correct without scraping /schema.
     *
     * <p>Writes the resolved value into {@code out[0]} (left as the raw
     * {@code returns} when no resolution applies). Returns a 400 Response when
     * the resolver raises {@link AiValidationException}; otherwise null.
     */
    private Response rewriteDrillthroughReturns(String name, List<Integer> cellPosition, String returns, String[] out) {
        org.saiku.service.util.QueryContext qc = thinQueryService.getContext(name);
        // An unknown query has its own error later on.
        if (qc == null) return null;
        try {
            if (qc.getOlapQuery() != null && qc.getOlapQuery().getCube() != null) {
                org.saiku.olap.dto.SaikuCube cube = qc.getOlapQuery().getCube();
                AiCubeRef ref =
                        new AiCubeRef(cube.getConnection(), cube.getCatalog(), cube.getSchema(), cube.getName());
                AiSchema schema = cubeMetadataService.getSchema(ref);
                if (schema == null) throw new IllegalStateException("no schema");
                out[0] = AiReturnsResolver.resolveForCell(
                        returns, schema, thinQueryService.drillthroughMeasure(name, cellPosition));
            }
        } catch (AiPiiException pe) {
            // saiku#902: distinguish PII refusal from a regular validation
            // error in the audit log + structured response. Status is still
            // VALIDATION_ERROR (the agent's self-correction path is uniform —
            // look at field, pick from available); the log line carries the
            // explicit reason so a CISO reading the audit can confirm the
            // gate fired correctly. The candidate list here ALREADY excludes
            // PII columns (built by AiReturnsResolver.nonPiiCandidates).
            log.info("drillthrough returns= refused (PII column): name={} message={}", name, pe.getMessage());
            AiQueryResponse resp = new AiQueryResponse();
            resp.setStatus(AiQueryResponse.Status.VALIDATION_ERROR);
            resp.setError(pe.getMessage());
            resp.setField(pe.getField());
            if (pe.getAvailable() != null) resp.setAvailable(pe.getAvailable());
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(resp)
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        } catch (AiValidationException ve) {
            AiQueryResponse resp = new AiQueryResponse();
            resp.setStatus(AiQueryResponse.Status.VALIDATION_ERROR);
            resp.setError(ve.getMessage());
            resp.setField(ve.getField());
            if (ve.getAvailable() != null) resp.setAvailable(ve.getAvailable());
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(resp)
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        } catch (RuntimeException e) {
            // Without the schema we cannot tell which columns are PII, so return no rows.
            log.error("AI drillthrough: could not read the schema for {}", name, e);
            return error("drillthrough failed");
        }
        return null;
    }

    /** Allocate the single-element holder for the parsed cell position. */
    @SuppressWarnings("unchecked")
    private static List<Integer>[] parsePositionHolder() {
        return (List<Integer>[]) new List[1];
    }

    /**
     * saiku#930: per-cell drillthrough. {@code position} is "col:row" cellset
     * coordinates — component i indexes cellset axis i (axis 0 = columns,
     * axis 1 = rows), matching {@link ThinQueryService#drillthrough}. Parsed +
     * validated before touching the engine so a malformed value is a clean
     * 400.
     *
     * <p>Writes the parsed coordinates into {@code out[0]} (left null when no
     * position is supplied — whole-result mode). Returns a 400 Response on a
     * non-numeric coordinate; otherwise null.
     */
    private Response parseCellPosition(String position, List<Integer>[] out) {
        if (position == null || position.trim().isEmpty()) {
            return null;
        }
        List<Integer> cellPosition = new ArrayList<>();
        for (String p : position.split(":")) {
            try {
                cellPosition.add(Integer.parseInt(p.trim()));
            } catch (NumberFormatException nfe) {
                AiQueryResponse resp = new AiQueryResponse();
                resp.setStatus(AiQueryResponse.Status.VALIDATION_ERROR);
                resp.setError(
                        "Malformed position '" + position
                                + "'. Expected \"col:row\" cell coordinates (column-axis index then row-axis index), e.g. \"2:1\".");
                resp.setField("position");
                return Response.status(Response.Status.BAD_REQUEST)
                        .entity(resp)
                        .type(MediaType.APPLICATION_JSON)
                        .build();
            }
        }
        out[0] = cellPosition;
        return null;
    }

    /**
     * Serialise a drillthrough {@link java.sql.ResultSet} into the typed
     * response body — keys {@code queryId}, {@code rowCount}, {@code columns},
     * {@code rows}. The ResultSet is fully drained and closed here.
     *
     * <p>saiku#800: Mondrian's drillthrough sometimes returns the same
     * {@code getColumnLabel()} for multiple columns within a hierarchy (e.g.
     * Year + Quarter + Month all labelled "Quarter"). Disambiguated keys are
     * pre-computed ONCE before the row loop so the first occurrence keeps its
     * raw label (back-compat) and subsequent duplicates fall back to
     * {@code getColumnName(c)} when it differs, else a positional suffix
     * _2, _3, … Without this every row's Map.put silently overwrote the
     * earlier column, leaving the first column labelled with the LAST column's
     * value — silent data corruption. The explicit {@code columns[]} lets
     * agents read by position when the label heuristic still leaves ambiguity.
     */
    private Response serialiseDrillthroughBody(String queryId, java.sql.ResultSet rs) throws java.sql.SQLException {
        List<Map<String, AiCell>> rows = new ArrayList<>();
        List<String> columnLabels = new ArrayList<>();
        if (rs != null) {
            try {
                java.sql.ResultSetMetaData md = rs.getMetaData();
                int colCount = md.getColumnCount();
                columnLabels = disambiguateColumnLabels(md);
                while (rs.next()) {
                    Map<String, AiCell> row = new LinkedHashMap<>();
                    for (int c = 1; c <= colCount; c++) {
                        Object v = rs.getObject(c);
                        row.put(columnLabels.get(c - 1), toCellFromObject(v));
                    }
                    rows.add(row);
                }
            } finally {
                // Close on the failure path too, so a read error does not keep the statement open.
                JdbcCleanup.closeQuietly(rs);
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("queryId", queryId);
        body.put("rowCount", rows.size());
        body.put("columns", columnLabels);
        body.put("rows", rows);
        return Response.ok(body).type(MediaType.APPLICATION_JSON).build();
    }

    /**
     * saiku#783: {@link ThinQueryService#drillthrough} dereferences the
     * internal QueryContext map without a present-check; an unknown queryId
     * leaks an NPE with internal class names. Translate to a clean 404 with
     * the typed AiQueryResponse envelope (field=queryId).
     */
    private Response translateDrillthroughNpe(String queryId, NullPointerException e) {
        log.warn("AI drillthrough on unknown queryId {} — translated to 404", queryId);
        AiQueryResponse resp = new AiQueryResponse();
        resp.setStatus(AiQueryResponse.Status.VALIDATION_ERROR);
        resp.setError("Unknown queryId '" + queryId
                + "'. The queryId must come from a previous /query or "
                + "/query/execute-async response and must not have been evicted.");
        resp.setField("queryId");
        return Response.status(Response.Status.NOT_FOUND)
                .entity(resp)
                .type(MediaType.APPLICATION_JSON)
                .build();
    }

    /**
     * Translate a non-NPE drillthrough engine failure to its typed envelope:
     *
     * <ul>
     *   <li>saiku#794: an empty source cellset (drillthrough defaults to the
     *       (0,0) cell; "Cell coordinates (0, 0) fall outside CellSet bounds
     *       (0, 0)") surfaces as an empty drillthrough — 200 + rowCount=0 —
     *       rather than a generic 500.</li>
     *   <li>saiku#795: a bad {@code returns=} param surfaces as
     *       "Can't perform drillthrough operation on unknown member '&lt;ref&gt;'
     *       in RETURN clause" — lifted to a 400 with field=returns.</li>
     *   <li>anything else: a generic 500 via {@link #error}.</li>
     * </ul>
     */
    private Response translateDrillthroughFailure(String queryId, Exception e) {
        String m = e.getMessage();
        if (m != null && m.contains("fall outside CellSet bounds")) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("queryId", queryId);
            body.put("rowCount", 0);
            body.put("rows", new ArrayList<>());
            return Response.ok(body).type(MediaType.APPLICATION_JSON).build();
        }
        if (m != null && m.contains("in RETURN clause")) {
            AiQueryResponse resp = new AiQueryResponse();
            resp.setStatus(AiQueryResponse.Status.VALIDATION_ERROR);
            resp.setError(m.replaceFirst("^.*Mondrian Error:", "").trim());
            resp.setField("returns");
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(resp)
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        }
        log.error("AI drillthrough failed for {}", queryId, e);
        return error("drillthrough failed");
    }

    /**
     * CSV export of a drillthrough (saiku#1051). Streams the same underlying
     * fact rows the JSON {@link #drillthrough} endpoint returns, but rendered
     * as an RFC-4180 CSV file with a {@code Content-Disposition: attachment}
     * header so a browser triggers a download.
     *
     * <p>Honours the exact same params as the JSON endpoint:
     * <ul>
     *   <li>{@code position=col:row} — per-cell drillthrough (saiku#930);
     *       omit for whole-result.</li>
     *   <li>{@code returns} — the projection (DRILLTHROUGH ... RETURN ...).
     *       Bare captions are resolved to qualified MDX exactly as the JSON
     *       path does (saiku#782).</li>
     *   <li>{@code maxrows} — row cap (defaults 100).</li>
     * </ul>
     *
     * <p>The CSV bytes are produced by {@link ThinQueryService#exportResultSetCsv(java.sql.ResultSet)}
     * — the SAME service path the workspace export ({@code Query2Resource.getDrillthroughExport})
     * uses — so quoting/escaping behaviour stays identical across the product.
     *
     * <p>Auth: inherits the {@code /rest/**} = isFullyAuthenticated rule; no
     * permitAll, not reachable by share guests.
     */
    @GET
    @Path("/query/{queryId}/drillthrough/export/csv")
    @Produces({"text/csv"})
    public Response drillthroughExportCsv(
            @PathParam("queryId") String queryId,
            @QueryParam("maxrows") @DefaultValue("100") int maxrows,
            @QueryParam("firstRowset") Integer firstRowset,
            @QueryParam("position") String position,
            @QueryParam("returns") String returns) {
        aiPolicyGuard.assertCanSend(org.saiku.service.olap.ai.AiDataKind.RAW_ROW_DATA);
        if (thinQueryService == null) return error("Query service not configured");
        // Resolve async handle id -> underlying ThinQuery name, re-attaching the
        // async cellset to this session's context (saiku#862). Routed through the
        // shared OWNER-SCOPED resolver (getOwned) so a non-owner can't export
        // another user's drillthrough via a leaked/guessed queryId — the inlined
        // copy here used the unowned get() and re-attached cross-user (IDOR,
        // saiku#1284; mirrors the JSON + columns endpoints' #1208/#1165-audit-3 fix).
        String name = resolveDrillthroughName(queryId);
        // Same checks as the JSON endpoint: position (saiku#930), then returns (saiku#782).
        List<Integer>[] cellPositionHolder = parsePositionHolder();
        Response positionError = parseCellPosition(position, cellPositionHolder);
        if (positionError != null) return positionError;
        List<Integer> cellPosition = cellPositionHolder[0];
        String[] resolvedReturns = {returns};
        Response returnsError = rewriteDrillthroughReturns(name, cellPosition, returns, resolvedReturns);
        if (returnsError != null) return returnsError;
        java.sql.ResultSet rs = null;
        try {
            rs = cellPosition != null
                    ? thinQueryService.drillthrough(name, cellPosition, maxrows, resolvedReturns[0])
                    : thinQueryService.drillthrough(name, maxrows, firstRowset, resolvedReturns[0]);
            byte[] doc = thinQueryService.exportResultSetCsv(rs);
            String fileName = SaikuProperties.webExportCsvName + "-drillthrough.csv";
            return Response.ok(doc, "text/csv")
                    .header("content-disposition", "attachment; filename=" + fileName)
                    .header("content-length", doc.length)
                    .build();
        } catch (NullPointerException e) {
            // Unknown queryId leaks an NPE on the internal QueryContext lookup
            // — translate to a clean 404 (same as the JSON path, saiku#783).
            log.warn("AI drillthrough CSV export on unknown queryId {} — translated to 404", queryId);
            AiQueryResponse resp = new AiQueryResponse();
            resp.setStatus(AiQueryResponse.Status.VALIDATION_ERROR);
            resp.setError("Unknown queryId '" + queryId
                    + "'. The queryId must come from a previous /query or "
                    + "/query/execute-async response and must not have been evicted.");
            resp.setField("queryId");
            return Response.status(Response.Status.NOT_FOUND)
                    .entity(resp)
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        } catch (Exception e) {
            String m = e.getMessage();
            // Empty source cellset — drillthrough at (0,0) falls outside an
            // empty cellset. Return an empty (header-less) CSV rather than a
            // 500, matching the JSON endpoint's empty-result handling.
            if (m != null && m.contains("fall outside CellSet bounds")) {
                byte[] doc = new byte[0];
                String fileName = SaikuProperties.webExportCsvName + "-drillthrough.csv";
                return Response.ok(doc, "text/csv")
                        .header("content-disposition", "attachment; filename=" + fileName)
                        .header("content-length", doc.length)
                        .build();
            }
            if (m != null && m.contains("in RETURN clause")) {
                AiQueryResponse resp = new AiQueryResponse();
                resp.setStatus(AiQueryResponse.Status.VALIDATION_ERROR);
                resp.setError(m.replaceFirst("^.*Mondrian Error:", "").trim());
                resp.setField("returns");
                return Response.status(Response.Status.BAD_REQUEST)
                        .entity(resp)
                        .type(MediaType.APPLICATION_JSON)
                        .build();
            }
            log.error("AI drillthrough CSV export failed for {}", queryId, e);
            return error("drillthrough CSV export failed");
        } finally {
            JdbcCleanup.closeQuietly(rs);
        }
    }

    /**
     * Column discovery for drillthrough (saiku#774). Returns the list of
     * drillthrough columns available for a previously-executed query so
     * the agent / UI can populate a {@code returns=} clause without
     * trial-and-error.
     *
     * <p>Response shape:
     * <pre>{@code
     *   { "queryId": "...", "columns": [ { "name": "[Time].[Time].[Year]", "type": "VARCHAR" }, ... ] }
     * }</pre>
     *
     * <p>The {@code name} values are the MDX-qualified labels the
     * downstream {@code DRILLTHROUGH ... RETURN ...} clause accepts.
     */
    @GET
    @Path("/query/{queryId}/drillthrough/columns")
    @Produces(MediaType.APPLICATION_JSON)
    public Response drillthroughColumns(@PathParam("queryId") String queryId) {
        aiPolicyGuard.assertCanSend(org.saiku.service.olap.ai.AiDataKind.AGGREGATED_RESULT_VALUES);
        if (thinQueryService == null) return error("Query service not configured");
        // saiku#862: same async-handle resolution + cross-session re-attach as
        // drillthrough() so column discovery resolves on a different session.
        String name = resolveDrillthroughName(queryId);
        try {
            String[] returns = {null};
            Response returnsError = rewriteDrillthroughReturns(name, null, null, returns);
            if (returnsError != null) return returnsError;
            List<Map<String, String>> cols = returns[0] == null
                    ? thinQueryService.drillthroughColumns(name)
                    : thinQueryService.drillthroughColumns(name, returns[0]);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("queryId", queryId);
            body.put("columns", cols);
            return Response.ok(body).type(MediaType.APPLICATION_JSON).build();
        } catch (NullPointerException e) {
            // Same translation path as drillthrough above — unknown queryId
            // leaks an NPE on the internal QueryContext lookup.
            log.warn("AI drillthrough column discovery on unknown queryId {} — translated to 404", queryId);
            AiQueryResponse resp = new AiQueryResponse();
            resp.setStatus(AiQueryResponse.Status.VALIDATION_ERROR);
            resp.setError("Unknown queryId '" + queryId
                    + "'. The queryId must come from a previous /query or "
                    + "/query/execute-async response and must not have been evicted.");
            resp.setField("queryId");
            return Response.status(Response.Status.NOT_FOUND)
                    .entity(resp)
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        } catch (Exception e) {
            String m = e.getMessage();
            if (m != null && m.contains("fall outside CellSet bounds")) {
                // Empty source cellset — no columns to discover. Return an
                // empty list so the agent can decide whether to proceed.
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("queryId", queryId);
                body.put("columns", new ArrayList<>());
                return Response.ok(body).type(MediaType.APPLICATION_JSON).build();
            }
            log.error("AI drillthrough column discovery failed for {}", queryId, e);
            return error("drillthrough column discovery failed");
        }
    }

    /* ------------------------------------------------------------------ */

    private AiQueryResponse buildResponse(ThinQuery tq, CellDataSet cds, long startedAt) {
        return buildResponse(tq, cds, startedAt, "records");
    }

    /**
     * saiku#1435 — public so the embed Creator Mode surface
     * ({@code EmbedAuthoringResource}) formats its preview with the exact same
     * envelope every other query surface returns, instead of a second
     * records/matrix serialiser that would drift from this one.
     */
    public AiQueryResponse buildResponse(ThinQuery tq, CellDataSet cds, long startedAt, String format) {
        return buildResponse(
                tq, cds, startedAt, format, java.util.Collections.emptyList(), java.util.Collections.emptyList());
    }

    /**
     * @param requestedMeasureLabelGroups one label-group per measure the caller
     *     asked for; each group holds every label that measure is known by
     *     (canonical name, display-name rename, raw requested name/synonym),
     *     with the surfacing label first. GROUPED (not flat) so a present
     *     measure requested via a synonym or display rename isn't falsely
     *     flagged unavailable. Used to detect requested-but-absent measures
     *     (saiku#1780) — a measure with no join path to a filtered dimension is
     *     dropped from the result by Mondrian, and would otherwise vanish
     *     silently.
     * @param filterDimensions dimensions on the slicer, used to phrase the
     *     "no join path" reason. May be empty.
     */
    private AiQueryResponse buildResponse(
            ThinQuery tq,
            CellDataSet cds,
            long startedAt,
            String format,
            List<List<String>> requestedMeasureLabelGroups,
            List<String> filterDimensions) {
        boolean useMatrix = "matrix".equalsIgnoreCase(format);
        AiQueryResponse resp = new AiQueryResponse();
        resp.setQueryId(tq.getName());
        resp.setStatus(AiQueryResponse.Status.SUCCESS);
        resp.setFormat(useMatrix ? "matrix" : "records");

        AiQueryMetadata meta = new AiQueryMetadata();
        meta.setGeneratedMdx(tq.getMdx());
        meta.setFreshness(new AiQueryMetadata.Freshness(System.currentTimeMillis(), false));
        resp.setMetadata(meta);

        if (cds != null) {
            AbstractBaseCell[][] headers = cds.getCellSetHeaders();
            AbstractBaseCell[][] body = cds.getCellSetBody();
            int totalWidth = body != null && body.length > 0 ? body[0].length : 0;
            int rowHeaderCount = countRowHeaderColumns(body);

            // Column captions: walk ALL header rows and join each column's
            // segment with " | ", filling down spanning captions (olap4j leaves
            // the cells beyond the first one of a span empty). The previous
            // "last row only" path collapsed multi-axis columns (e.g.
            // measures × quarters) into ambiguous "Q1 Q2 Q3 Q4 Q1 Q2 Q3 Q4" —
            // colliding keys in records format silently dropped the first
            // measure's cells (saiku#789).
            List<AiQueryMetadata.Caption> cols = new ArrayList<>();
            if (headers != null && headers.length > 0) {
                int colCount = headers[headers.length - 1].length;
                // Pre-compute fill-down per header row.
                String[][] filled = new String[headers.length][colCount];
                for (int hRow = 0; hRow < headers.length; hRow++) {
                    String last = "";
                    for (int c = 0; c < colCount; c++) {
                        if (headers[hRow] == null || c >= headers[hRow].length) {
                            filled[hRow][c] = "";
                            continue;
                        }
                        String segment = headers[hRow][c] == null ? "" : safe(headers[hRow][c].getFormattedValue());
                        if (!segment.isEmpty()) last = segment;
                        filled[hRow][c] = last;
                    }
                }
                for (int c = rowHeaderCount; c < colCount; c++) {
                    StringBuilder cap = new StringBuilder();
                    for (int hRow = 0; hRow < headers.length; hRow++) {
                        String segment = filled[hRow][c];
                        if (segment == null || segment.isEmpty()) continue;
                        if (cap.length() > 0) cap.append(" | ");
                        cap.append(segment);
                    }
                    String caption = cap.toString();
                    cols.add(new AiQueryMetadata.Caption(caption, caption));
                }
            }
            meta.setColumns(cols);

            // Walk body building both row captions + the per-row payload.
            List<AiQueryMetadata.Caption> rows = new ArrayList<>();
            List<Map<String, AiCell>> matrix = new ArrayList<>();
            List<Map<String, Object>> records = new ArrayList<>();
            // saiku#1324: index -> caption for the matrix payload, captured as
            // the matrix is built, so k-anon can find the count column (matrix
            // cells are keyed by index, not caption).
            List<String> matrixColumnCaptions = new ArrayList<>();

            // Row-header column captions (e.g. ["Product Family"] or
            // ["Product Family", "Year"] for multi-axis rows). We pull
            // them from the last header row's row-header section.
            List<String> rowHeaderCaptions = new ArrayList<>();
            if (headers != null && headers.length > 0) {
                AbstractBaseCell[] lastHeader = headers[headers.length - 1];
                for (int c = 0; c < rowHeaderCount && c < lastHeader.length; c++) {
                    String cap = lastHeader[c] == null ? "" : safe(lastHeader[c].getFormattedValue());
                    if (cap.isEmpty()) cap = "row" + c;
                    rowHeaderCaptions.add(cap);
                }
            }

            // saiku#803: measures-only queries (no rows axis on the request)
            // render with the measure captions as a header row that lands in
            // body[0] and the values in body[1]. The standard renderer below
            // treats both as row-headers, producing the awkward
            // {row0:"Unit Sales", row1:"Store Sales"} / {row0:"266,773"}
            // shape. Detect that case and flatten to a single record keyed by
            // measure caption with typed AiCell values — matching every other
            // query shape on the API.
            boolean measuresOnly = body != null
                    && body.length == 2
                    && rowHeaderCount == totalWidth
                    && totalWidth > 0
                    && body[0] != null
                    && body[1] != null
                    && allMemberCells(body[0])
                    && allDataCells(body[1]);
            if (measuresOnly) {
                if (useMatrix) {
                    Map<String, AiCell> cells = new LinkedHashMap<>();
                    for (int c = 0; c < totalWidth; c++) {
                        cells.put(String.valueOf(c), toCell(body[1][c]));
                        if (matrixColumnCaptions.size() <= c) {
                            String cap = body[0][c] == null ? ("col" + c) : safe(body[0][c].getFormattedValue());
                            matrixColumnCaptions.add(cap.isEmpty() ? ("col" + c) : cap);
                        }
                    }
                    matrix.add(cells);
                    rows.add(new AiQueryMetadata.Caption("", ""));
                } else {
                    Map<String, Object> record = new LinkedHashMap<>();
                    for (int c = 0; c < totalWidth; c++) {
                        String key = body[0][c] == null ? ("col" + c) : safe(body[0][c].getFormattedValue());
                        if (key.isEmpty()) key = "col" + c;
                        record.put(key, toCell(body[1][c]));
                    }
                    records.add(record);
                    rows.add(new AiQueryMetadata.Caption("", ""));
                }
            } else if (body != null) {
                for (AbstractBaseCell[] row : body) {
                    rows.add(new AiQueryMetadata.Caption(
                            rowName(row, rowHeaderCount),
                            rowCaption(row, rowHeaderCount),
                            rowProperties(row, rowHeaderCount)));

                    if (useMatrix) {
                        Map<String, AiCell> cells = new LinkedHashMap<>();
                        // saiku#1780: guard row[c] — a ragged/short row (fewer
                        // cells than totalWidth) must not throw AIOOBE.
                        for (int c = rowHeaderCount; c < totalWidth && c < row.length; c++) {
                            int colIdx = c - rowHeaderCount;
                            cells.put(String.valueOf(colIdx), toCell(row[c]));
                            if (matrixColumnCaptions.size() <= colIdx) {
                                matrixColumnCaptions.add(
                                        colIdx < cols.size() ? cols.get(colIdx).getCaption() : ("col" + colIdx));
                            }
                        }
                        matrix.add(cells);
                    } else {
                        Map<String, Object> record = new LinkedHashMap<>();
                        // Row-header columns first, named by their captions.
                        for (int c = 0; c < rowHeaderCount && c < row.length; c++) {
                            String key = c < rowHeaderCaptions.size() ? rowHeaderCaptions.get(c) : ("row" + c);
                            record.put(key, row[c] == null ? "" : safe(row[c].getFormattedValue()));
                        }
                        // Data cells next, named by column caption. saiku#1780:
                        // guard row[c] — a short row must not throw AIOOBE.
                        for (int c = rowHeaderCount; c < totalWidth && c < row.length; c++) {
                            int colIdx = c - rowHeaderCount;
                            String colKey =
                                    colIdx < cols.size() ? cols.get(colIdx).getCaption() : ("col" + colIdx);
                            record.put(colKey, toCell(row[c]));
                        }
                        records.add(record);
                    }
                }
            }
            meta.setRows(rows);
            if (useMatrix) resp.setMatrix(matrix);
            else resp.setData(records);
            resp.setTotalRows(rows.size());

            List<String> measureNames = new ArrayList<>();
            for (AiQueryMetadata.Caption c : cols) measureNames.add(c.getCaption());

            // saiku#1780: a requested measure with no join path to a filtered
            // dimension is dropped from the result by Mondrian — it never
            // becomes a column. Previously it vanished silently: the agent got
            // fewer columns than it asked for with no explanation. Detect those
            // and surface each explicitly with a null-valued, self-describing
            // "unavailable" cell (VALIDATION-style reason) so the caller can act
            // on it. Additive: normal queries (nothing dropped) are unchanged.
            //
            // Present columns come from the ACTUAL emitted payload (record keys
            // minus row-headers / matrix captions), not just header-derived
            // `cols` — the measures-only shape puts measure captions in the
            // record keys with an empty header, so `cols` would be empty there.
            List<String> presentColumns = new ArrayList<>();
            if (useMatrix) {
                presentColumns.addAll(matrixColumnCaptions);
            } else {
                java.util.Set<String> rowHeaderKeys = new java.util.HashSet<>(rowHeaderCaptions);
                java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
                for (Map<String, Object> record : records) {
                    for (String k : record.keySet()) {
                        if (!rowHeaderKeys.contains(k)) seen.add(k);
                    }
                }
                presentColumns.addAll(seen);
            }
            Map<String, AiCell> dropped =
                    detectDroppedMeasures(requestedMeasureLabelGroups, presentColumns, filterDimensions);
            if (!dropped.isEmpty()) {
                // Record the dropped names in metadata.measures too, so the
                // measures list reflects everything requested, not just what
                // produced a column.
                for (String d : dropped.keySet()) {
                    if (!measureNames.contains(d)) measureNames.add(d);
                }
                if (useMatrix) {
                    // Matrix cells are keyed by column index; append the dropped
                    // measures as fresh trailing columns on every row.
                    int base = matrixColumnCaptions.size();
                    for (Map.Entry<String, AiCell> e : dropped.entrySet()) {
                        matrixColumnCaptions.add(e.getKey());
                    }
                    if (matrix.isEmpty()) matrix.add(new LinkedHashMap<>());
                    for (Map<String, AiCell> rowCells : matrix) {
                        int idx = base;
                        for (Map.Entry<String, AiCell> e : dropped.entrySet()) {
                            rowCells.put(String.valueOf(idx++), e.getValue());
                        }
                    }
                } else {
                    if (records.isEmpty()) records.add(new LinkedHashMap<>());
                    for (Map<String, Object> record : records) {
                        for (Map.Entry<String, AiCell> e : dropped.entrySet()) {
                            record.putIfAbsent(e.getKey(), e.getValue());
                        }
                    }
                }
            }
            meta.setMeasures(measureNames);

            // saiku#905 / #1324: k-anonymity small-cell suppression on BOTH
            // egress shapes (mutates cells in place; resp already holds the
            // list). The matrix path was the #1324 bypass — it's now suppressed
            // too, via the index->caption map captured above.
            if (useMatrix) {
                applyKAnonymityMatrix(matrix, matrixColumnCaptions);
            } else {
                applyKAnonymity(records);
            }
        }
        resp.setRuntimeMs(System.currentTimeMillis() - startedAt);
        return resp;
    }

    /**
     * saiku#1780 — compare the measures the caller requested against the
     * columns that actually came back, and build a self-describing
     * "unavailable" cell for every requested measure that produced no column.
     *
     * <p>A measure with no join path to a filtered/sliced dimension is dropped
     * from the result by Mondrian, so it never appears as a result column.
     *
     * <p>Labels are GROUPED per measure: each inner list holds every label a
     * single requested measure is known by (canonical name, display-name
     * rename, raw requested name/synonym), surfacing label first. A measure is
     * "dropped" ONLY IF NONE of its labels appears in the present-column set —
     * matched normalised (trim + case-insensitive). This is the load-bearing
     * correctness rule: a PRESENT measure requested via a synonym (#818) or
     * carrying a display rename (Phase-3 <datasource>.generated.json) must NOT
     * be flagged just because one of its non-caption labels isn't a column.
     * Each dropped measure yields exactly ONE unavailable cell, keyed by its
     * surfacing label; a present measure yields ZERO, no matter how many labels
     * it carries.
     *
     * <p>Package-private + static for unit-testability.
     *
     * @return an insertion-ordered map of dropped measure label → unavailable
     *     cell. Empty (never null) when nothing was dropped — the common case.
     */
    static Map<String, AiCell> detectDroppedMeasures(
            List<List<String>> requestedMeasureLabelGroups,
            List<String> presentColumns,
            List<String> filterDimensions) {
        Map<String, AiCell> dropped = new LinkedHashMap<>();
        if (requestedMeasureLabelGroups == null || requestedMeasureLabelGroups.isEmpty()) return dropped;

        java.util.Set<String> present = new java.util.HashSet<>();
        if (presentColumns != null) {
            for (String col : presentColumns) {
                if (col != null) present.add(col.trim().toLowerCase(java.util.Locale.ROOT));
            }
        }

        String reason = droppedMeasureReason(filterDimensions);

        for (List<String> group : requestedMeasureLabelGroups) {
            if (group == null || group.isEmpty()) continue;

            // A measure is present if ANY of its labels matches a column.
            boolean anyPresent = false;
            String surfacingLabel = null;
            for (String label : group) {
                if (label == null || label.trim().isEmpty()) continue;
                String trimmed = label.trim();
                if (surfacingLabel == null) surfacingLabel = trimmed; // first non-blank = surfacing label
                if (present.contains(trimmed.toLowerCase(java.util.Locale.ROOT))) {
                    anyPresent = true;
                    break;
                }
            }
            if (anyPresent || surfacingLabel == null) continue;

            // Dropped: emit exactly one cell, keyed by the surfacing label.
            dropped.putIfAbsent(surfacingLabel, AiCell.unavailable(reason));
        }
        return dropped;
    }

    /** Phrase the "no join path" reason from the filtered dimensions. */
    private static String droppedMeasureReason(List<String> filterDimensions) {
        if (filterDimensions == null || filterDimensions.isEmpty()) {
            return "no join path to a filtered dimension";
        }
        java.util.LinkedHashSet<String> dims = new java.util.LinkedHashSet<>();
        for (String d : filterDimensions) {
            if (d != null && !d.trim().isEmpty()) dims.add(d.trim());
        }
        if (dims.isEmpty()) return "no join path to a filtered dimension";
        return "no join path to filtered dimension(s): " + String.join(", ", dims);
    }

    /**
     * Convert a raw JDBC column value (from a drillthrough ResultSet) into
     * an {@link AiCell}. Numeric column types come back as native Numbers;
     * everything else (strings, dates) populates {@code formatted} only.
     */
    private static AiCell toCellFromObject(Object v) {
        if (v == null) return new AiCell(null, "", null);
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            return new AiCell(d, v.toString(), null);
        }
        String s = v.toString();
        Double parsed = AiCell.parseValueFromFormatted(s);
        String unit = AiCell.sniffUnit(s);
        return new AiCell(parsed, s, unit);
    }

    /**
     * saiku#800: build a per-column key list that survives Mondrian's habit
     * of returning the same {@code getColumnLabel(c)} for multiple drill-
     * through columns within a hierarchy (e.g. Year/Quarter/Month all
     * labelled "Quarter"). First occurrence keeps its raw label; subsequent
     * collisions try {@code getColumnName(c)} as a tiebreaker and finally
     * fall back to a {@code _N} positional suffix. Order-preserving so the
     * returned list aligns with column indexes 1..colCount.
     */
    static List<String> disambiguateColumnLabels(java.sql.ResultSetMetaData md) throws java.sql.SQLException {
        int colCount = md.getColumnCount();
        List<String> out = new ArrayList<>(colCount);
        java.util.Set<String> seen = new java.util.LinkedHashSet<>();
        for (int c = 1; c <= colCount; c++) {
            String label = md.getColumnLabel(c);
            if (label == null || label.isEmpty()) label = "col_" + c;
            String chosen = label;
            if (seen.contains(chosen)) {
                String alt = null;
                try {
                    alt = md.getColumnName(c);
                } catch (java.sql.SQLException ignore) {
                    // Some drivers don't implement getColumnName — fall through.
                }
                if (alt != null && !alt.isEmpty() && !seen.contains(alt) && !alt.equals(label)) {
                    chosen = alt;
                } else {
                    int n = 2;
                    String candidate;
                    do {
                        candidate = label + "_" + n;
                        n++;
                    } while (seen.contains(candidate));
                    chosen = candidate;
                }
            }
            seen.add(chosen);
            out.add(chosen);
        }
        return out;
    }

    /** Convert a raw {@link AbstractBaseCell} into an {@link AiCell}. */
    private static AiCell toCell(AbstractBaseCell c) {
        if (c == null) return new AiCell(null, "", null);
        String formatted = safe(c.getFormattedValue());
        // Prefer the engine's raw numeric when DataCell carries one.
        Double value = null;
        java.util.Map<String, String> props = null;
        if (c instanceof org.saiku.olap.dto.resultset.DataCell) {
            org.saiku.olap.dto.resultset.DataCell dc = (org.saiku.olap.dto.resultset.DataCell) c;
            Number raw = dc.getRawNumber();
            if (raw != null) value = raw.doubleValue();
            // saiku#773: thread the cellset's olap4j StandardCellProperty
            // values out to the agent. Empty -> stays null and Jackson
            // drops the field per AiCell's NON_EMPTY include policy.
            java.util.Map<String, String> p = dc.getProperties();
            if (p != null && !p.isEmpty()) props = p;
        }
        if (value == null) value = AiCell.parseValueFromFormatted(formatted);
        String unit = AiCell.sniffUnit(formatted);
        return new AiCell(value, formatted, unit, props);
    }

    /**
     * Number of leading columns in the body matrix that are MemberCells
     * (i.e. row-header columns). Computed from the first row; defaults to
     * 0 when the body is empty.
     */
    private static int countRowHeaderColumns(AbstractBaseCell[][] body) {
        if (body == null || body.length == 0) return 0;
        AbstractBaseCell[] first = body[0];
        int n = 0;
        while (n < first.length && first[n] instanceof MemberCell) n++;
        return n;
    }

    /** saiku#803: every cell in the row is a MemberCell (caption). Used to
     *  detect the measures-only header-leaked-into-body shape. */
    private static boolean allMemberCells(AbstractBaseCell[] row) {
        if (row == null || row.length == 0) return false;
        for (AbstractBaseCell c : row) {
            if (!(c instanceof MemberCell)) return false;
        }
        return true;
    }

    /** saiku#803: every cell in the row is a DataCell. Paired with
     *  {@link #allMemberCells} to identify the measures-only flatten case. */
    private static boolean allDataCells(AbstractBaseCell[] row) {
        if (row == null || row.length == 0) return false;
        for (AbstractBaseCell c : row) {
            if (!(c instanceof org.saiku.olap.dto.resultset.DataCell)) return false;
        }
        return true;
    }

    private static String rowName(AbstractBaseCell[] row, int rowHeaderCount) {
        StringBuilder s = new StringBuilder();
        for (int c = 0; c < rowHeaderCount && c < row.length; c++) {
            if (s.length() > 0) s.append(" | ");
            s.append(row[c] == null ? "" : safe(row[c].getFormattedValue()));
        }
        return s.toString();
    }

    private static String rowCaption(AbstractBaseCell[] row, int rowHeaderCount) {
        // Same as rowName for the DTO matrix the API exposes — caption and
        // name converge once headers are formatted.
        return rowName(row, rowHeaderCount);
    }

    /**
     * saiku#827: merge the olap4j member properties {@code MemberCell}
     * carries (custom hierarchy properties, description, member key, ...;
     * see {@code MemberPropertyExtractor}) across every row-header column,
     * so a multi-axis row (e.g. Product Family + Year) surfaces properties
     * from all of its header members. Later columns win on key collisions.
     * Returns {@code null} (not an empty map) when nothing was set, so the
     * caller's {@code NON_EMPTY} caption field stays absent on the wire.
     */
    private static Map<String, String> rowProperties(AbstractBaseCell[] row, int rowHeaderCount) {
        Map<String, String> merged = null;
        for (int c = 0; c < rowHeaderCount && c < row.length; c++) {
            if (!(row[c] instanceof MemberCell)) continue;
            Map<String, String> props = row[c].getProperties();
            if (props == null || props.isEmpty()) continue;
            if (merged == null) merged = new LinkedHashMap<>();
            merged.putAll(props);
        }
        return merged;
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    /**
     * saiku#scenario — Mondrian write-back "what-if". Given a level and a target member on that
     * level, write a new value for one member's measure cell into a fresh Mondrian scenario
     * ({@code cell.setValue(v, allocationPolicy)}), then re-run the same query under the scenario so
     * the engine re-allocates the delta and every sibling/total reflects it. Returns actual vs
     * what-if per member. The cube must be declared {@code enableScenarios="true"}.
     *
     * <p>Body: {@code {connection, cube, level, measure, member, value, policy?}} where
     * {@code level}/{@code member} are MDX unique names and {@code value} is the new absolute
     * measure value for {@code member}. {@code policy} defaults to {@code EQUAL_ALLOCATION}.
     */
    @POST
    @Path("/scenario/whatif")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response scenarioWhatIf(java.util.Map<String, Object> body) {
        aiPolicyGuard.assertCanSend(org.saiku.service.olap.ai.AiDataKind.AGGREGATED_RESULT_VALUES);
        if (body == null) return badRequest("body", "request body required", null);
        String connection = str(body.get("connection"));
        String cube = str(body.get("cube"));
        String level = str(body.get("level"));
        String measure = str(body.get("measure"));
        String member = str(body.get("member"));
        Object rawValue = body.get("value");
        if (connection == null) return badRequest("connection", "connection is required", null);
        if (cube == null || level == null || measure == null || member == null || rawValue == null) {
            return badRequest("body", "cube, level, measure, member and value are required", null);
        }
        double newValue;
        try {
            newValue = Double.parseDouble(String.valueOf(rawValue));
        } catch (NumberFormatException e) {
            return badRequest("value", "value must be numeric", null);
        }
        org.olap4j.AllocationPolicy policy;
        try {
            policy = org.olap4j.AllocationPolicy.valueOf(
                    str(body.get("policy")) == null
                            ? "EQUAL_ALLOCATION"
                            : str(body.get("policy")).toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            policy = org.olap4j.AllocationPolicy.EQUAL_ALLOCATION;
        }

        // saiku#2550j: every client-supplied identifier below is CONCATENATED into MDX, so each
        // is validated before it reaches a query — measure and cube as plain names (they are
        // bracketed here), level/member/payerLevel/trendLevel as full MDX unique names, and the
        // member checked against the level's actual query rows below. MDX member unique names
        // contain hierarchy and ancestor members, not the level's unique name.
        // A name like "Foo] ON COLUMNS, {[]} --" is now a 400, not a different query.
        String invalid = validateWhatIfNames(
                cube, level, measure, member, str(body.get("payerLevel")), str(body.get("trendLevel")));
        if (invalid != null) {
            return badRequest(invalid, "not a valid MDX name for this request", null);
        }

        if (!askRateLimiter.tryAcquire(askRateKey())) {
            AiQueryResponse limited = new AiQueryResponse();
            limited.setStatus(AiQueryResponse.Status.VALIDATION_ERROR);
            limited.setError("Too many requests. Please retry shortly.");
            return Response.status(429)
                    .entity(limited)
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        }
        String payerLevel = str(body.get("payerLevel"));
        String trendLevel = str(body.get("trendLevel"));
        String measureName;
        // The names come from the AI schema, so that the caller's role and the PII marks apply.
        try {
            AiSchema schema = cubeMetadataService.getSchema(new AiCubeRef(connection, null, null, cube));
            measureName = whatIfMeasure(schema, measure);
            level = whatIfLevel(schema, "level", level);
            if (payerLevel != null) payerLevel = whatIfLevel(schema, "payerLevel", payerLevel);
            if (trendLevel != null) trendLevel = whatIfLevel(schema, "trendLevel", trendLevel);
            // Query the cube that was checked: its connection may be stored under another spelling.
            if (schema.canonicalCube != null) connection = schema.canonicalCube.getConnectionName();
            cube = schema.getCubeName();
        } catch (AiValidationException e) {
            return badRequest(e.getField(), e.getMessage(), e.getAvailable());
        } catch (RuntimeException e) {
            return whatIfError(e);
        }

        // A workspace alias can resolve to the same native connection as another name.
        // Lock the resolved connection itself, so both spellings serialize scenario state.
        org.olap4j.OlapConnection con;
        try {
            con = olapDiscoverService.getNativeConnection(connection);
        } catch (RuntimeException e) {
            return whatIfError(e);
        }
        synchronized (con) {
            org.olap4j.Scenario prior = null;
            try {
                prior = con.getScenario();
                org.olap4j.Scenario scenario = con.createScenario();
                con.setScenario(scenario);
                // The query MUST be scoped to the scenario member in the WHERE clause, or it just
                // reads actuals — the write-back lives on [Scenario].[<id>].
                String mdx = "SELECT {" + measureName + "} ON COLUMNS, " + level
                        + ".Members ON ROWS FROM [" + cube + "] WHERE [Scenario].[Scenario].[" + scenario.getId()
                        + "]";
                log.info("Scenario what-if MDX: {}", mdx);
                try (org.olap4j.OlapStatement st = con.createStatement()) {
                    // saiku#1914: server-enforced statement timeout on this execute path too.
                    org.saiku.olap.util.QueryGuardrails.applyQueryTimeout(st);
                    // 1) actuals under the (empty) scenario
                    org.olap4j.CellSet actual = st.executeOlapQuery(mdx);
                    java.util.List<org.olap4j.Position> rows =
                            actual.getAxes().get(1).getPositions();
                    java.util.List<java.util.Map<String, Object>> out = new java.util.ArrayList<>();
                    int targetRow = -1;
                    for (int i = 0; i < rows.size(); i++) {
                        org.olap4j.metadata.Member m = rows.get(i).getMembers().get(0);
                        double a = cellDouble(actual.getCell(
                                actual.getAxes().get(0).getPositions().get(0), rows.get(i)));
                        java.util.Map<String, Object> row = new java.util.LinkedHashMap<>();
                        row.put("member", m.getUniqueName());
                        row.put("caption", m.getCaption());
                        row.put("actual", a);
                        out.add(row);
                        if (m.getUniqueName().equals(member)) targetRow = i;
                    }
                    if (targetRow < 0) {
                        return badRequest(
                                "member",
                                "member not found on the level",
                                out.stream().map(r -> (String) r.get("member")).toList());
                    }
                    // Secondary breakdowns (payer type + month). Capture the portfolio actuals AND
                    // the changed member's OWN mix now (scenario still empty). Mondrian's scenario
                    // re-allocation reflects in the write-back's own dimension but not in
                    // cross-dimension aggregates, so we distribute the portfolio delta across payer /
                    // month in proportion to the changed member's mix — which is exactly where the
                    // re-allocated value lands.
                    String memberSlicer = "(" + member + ")";
                    java.util.LinkedHashMap<String, Double> payerAct =
                            payerLevel == null ? null : queryLevelAgg(st, measureName, payerLevel, cube, null);
                    java.util.LinkedHashMap<String, Double> payerMix =
                            payerLevel == null ? null : queryLevelAgg(st, measureName, payerLevel, cube, memberSlicer);
                    java.util.LinkedHashMap<String, Double> trendAct =
                            trendLevel == null ? null : queryLevelAgg(st, measureName, trendLevel, cube, null);
                    java.util.LinkedHashMap<String, Double> trendMix =
                            trendLevel == null ? null : queryLevelAgg(st, measureName, trendLevel, cube, memberSlicer);

                    // 2) write the new value into the scenario (engine re-allocates the delta)
                    actual.getCell(actual.getAxes().get(0).getPositions().get(0), rows.get(targetRow))
                            .setValue(newValue, policy);

                    // 3) re-run the main breakdown under the scenario — reflects the write-back
                    org.olap4j.CellSet whatif = st.executeOlapQuery(mdx);
                    java.util.List<org.olap4j.Position> wrows =
                            whatif.getAxes().get(1).getPositions();
                    double actualTotal = 0, whatifTotal = 0;
                    for (int i = 0; i < wrows.size(); i++) {
                        double w = cellDouble(whatif.getCell(
                                whatif.getAxes().get(0).getPositions().get(0), wrows.get(i)));
                        out.get(i).put("whatif", w);
                        actualTotal += (double) out.get(i).get("actual");
                        whatifTotal += w;
                    }
                    double delta = whatifTotal - actualTotal;
                    suppressSmallCounts(measure, out);
                    java.util.Map<String, Object> resp = new java.util.LinkedHashMap<>();
                    resp.put("measure", measure);
                    resp.put("policy", policy.name());
                    resp.put("member", member);
                    resp.put("rows", out);
                    resp.put("actualTotal", actualTotal);
                    resp.put("whatifTotal", whatifTotal);
                    if (payerAct != null) {
                        List<Map<String, Object>> payer = distributeDelta(payerAct, payerMix, delta);
                        suppressSmallCounts(measure, payer);
                        resp.put("payer", payer);
                    }
                    if (trendAct != null) {
                        List<Map<String, Object>> trend = distributeDelta(trendAct, trendMix, delta);
                        suppressSmallCounts(measure, trend);
                        resp.put("trend", trend);
                    }
                    return Response.ok(resp).type(MediaType.APPLICATION_JSON).build();
                }
            } catch (RuntimeException | java.sql.SQLException e) {
                return whatIfError(e);
            } finally {
                try {
                    con.setScenario(prior);
                } catch (Exception ignore) {
                    // best-effort reset
                }
            }
        }
    }

    /** MDX full unique name: one or more bracketed segments joined by dots, with no
     *  brackets inside a segment — a client value that doesn't match cannot change the
     *  structure of the query it is concatenated into. */
    private static final java.util.regex.Pattern MDX_UNIQUE_NAME =
            java.util.regex.Pattern.compile("\\[[^\\[\\]]*\\](?:\\.\\[[^\\[\\]]*\\])*");

    /** Plain name (bracketed as-is when the MDX is built): no brackets of its own. */
    private static final java.util.regex.Pattern MDX_PLAIN_NAME = java.util.regex.Pattern.compile("[^\\[\\]]+");

    /** Null when every name is acceptable; otherwise the offending body field. */
    private static String validateWhatIfNames(
            String cube, String level, String measure, String member, String payerLevel, String trendLevel) {
        if (cube != null && !MDX_PLAIN_NAME.matcher(cube).matches()) return "cube";
        if (measure != null && !MDX_PLAIN_NAME.matcher(measure).matches()) return "measure";
        if (level != null && !MDX_UNIQUE_NAME.matcher(level).matches()) return "level";
        if (member != null && !MDX_UNIQUE_NAME.matcher(member).matches()) return "member";
        if (payerLevel != null && !MDX_UNIQUE_NAME.matcher(payerLevel).matches()) return "payerLevel";
        if (trendLevel != null && !MDX_UNIQUE_NAME.matcher(trendLevel).matches()) return "trendLevel";
        return null;
    }

    /** Logs the exception under a reference, which is all that the caller gets. */
    private Response whatIfError(Exception e) {
        String reference = java.util.UUID.randomUUID().toString().substring(0, 8);
        log.warn("Scenario what-if failed (reference {})", reference, e);
        return error("what-if failed (reference " + reference + ")");
    }

    /** The unique name of a level of the cube that is not PII. */
    private static String whatIfLevel(AiSchema schema, String field, String uniqueName) {
        List<String> available = new ArrayList<>();
        for (AiSchema.Dimension dimension : schema.dimensions.values()) {
            for (AiSchema.Hierarchy hierarchy : dimension.hierarchies.values()) {
                for (AiSchema.Level l : hierarchy.levels.values()) {
                    if (l.pii) continue;
                    if (uniqueName.equalsIgnoreCase(l.uniqueName)) return l.uniqueName;
                    available.add(l.uniqueName);
                }
            }
        }
        throw new AiValidationException(field, "unknown level, or one that holds personal data", available);
    }

    /** The unique name of a measure of the cube that is not PII. */
    private static String whatIfMeasure(AiSchema schema, String name) {
        List<String> available = new ArrayList<>();
        for (AiSchema.Measure m : schema.measures.values()) {
            if (m.pii) continue;
            if (name.equalsIgnoreCase(m.name) || ("[Measures].[" + name + "]").equalsIgnoreCase(m.uniqueName)) {
                return m.uniqueName;
            }
            available.add(m.name);
        }
        throw new AiValidationException("measure", "unknown measure, or one that holds personal data", available);
    }

    /**
     * The k-anonymity rule of {@code /ai/query} for rows of plain numbers: if the measure is a count,
     * a row with a small one gets no numbers.
     */
    private void suppressSmallCounts(String measure, List<Map<String, Object>> rows) {
        if (!org.saiku.service.olap.ai.KAnonymityFilter.COUNT_MEASURE
                .matcher(measure)
                .find()) return;
        for (Map<String, Object> row : rows) {
            if (kAnonymityFilter.shouldSuppress((int) Math.ceil((double) row.get("actual")))) {
                row.put("actual", null);
                row.put("whatif", null);
                row.put("suppressed", true);
            }
        }
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o).isBlank() ? null : String.valueOf(o);
    }

    /**
     * Run a single-measure level query, summing by member caption. {@code whereClause} (the
     * content after {@code WHERE}, e.g. {@code ([Product].[Product].[Oncology])}) is appended when
     * non-null — used to slice a breakdown to the changed member. Null = portfolio actuals.
     */
    private java.util.LinkedHashMap<String, Double> queryLevelAgg(
            org.olap4j.OlapStatement st, String measure, String levelUnique, String cube, String whereClause)
            throws java.sql.SQLException {
        String mdx = "SELECT {" + measure + "} ON COLUMNS, " + levelUnique + ".Members ON ROWS FROM [" + cube + "]"
                + (whereClause == null ? "" : " WHERE " + whereClause);
        org.olap4j.CellSet cs = st.executeOlapQuery(mdx);
        java.util.List<org.olap4j.Position> rows = cs.getAxes().get(1).getPositions();
        org.olap4j.Position col0 = cs.getAxes().get(0).getPositions().get(0);
        java.util.LinkedHashMap<String, Double> m = new java.util.LinkedHashMap<>();
        for (org.olap4j.Position rp : rows) {
            m.merge(rp.getMembers().get(0).getCaption(), cellDouble(cs.getCell(col0, rp)), Double::sum);
        }
        return m;
    }

    /**
     * Build {caption, actual, whatif} rows by distributing {@code delta} across the actuals in
     * proportion to {@code mix} (the changed member's own breakdown at this level). Where the
     * changed member concentrates, the what-if moves most — matching how the write-back re-allocates.
     */
    private static java.util.List<java.util.Map<String, Object>> distributeDelta(
            java.util.LinkedHashMap<String, Double> act, java.util.LinkedHashMap<String, Double> mix, double delta) {
        double mixTotal = 0;
        if (mix != null) {
            for (double v : mix.values()) mixTotal += v;
        }
        java.util.List<java.util.Map<String, Object>> out = new java.util.ArrayList<>();
        for (java.util.Map.Entry<String, Double> e : act.entrySet()) {
            double share = (mix != null && mixTotal != 0) ? mix.getOrDefault(e.getKey(), 0.0) / mixTotal : 0;
            java.util.Map<String, Object> r = new java.util.LinkedHashMap<>();
            r.put("caption", e.getKey());
            r.put("actual", e.getValue());
            r.put("whatif", e.getValue() + delta * share);
            out.add(r);
        }
        return out;
    }

    private static double cellDouble(org.olap4j.Cell c) {
        if (c == null || c.isNull()) return 0d;
        Object v = c.getValue();
        return v instanceof Number ? ((Number) v).doubleValue() : 0d;
    }

    private Response badRequest(String field, String message, List<String> available) {
        AiQueryResponse resp = new AiQueryResponse();
        resp.setStatus(AiQueryResponse.Status.VALIDATION_ERROR);
        resp.setError(message);
        resp.setField(field);
        if (available != null) resp.setAvailable(available);
        return Response.status(Response.Status.BAD_REQUEST)
                .entity(resp)
                .type(MediaType.APPLICATION_JSON)
                .build();
    }

    private Response error(String message) {
        AiQueryResponse resp = new AiQueryResponse();
        resp.setStatus(AiQueryResponse.Status.EXECUTION_ERROR);
        resp.setError(message);
        return Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                .entity(resp)
                .type(MediaType.APPLICATION_JSON)
                .build();
    }

    /**
     * saiku#1151: a degraded {@link AiAskApi.AskResponse} for a size/rate
     * rejection at the given HTTP status (413 oversize, 400 bad shape, 429 rate).
     * Reuses the same envelope the configured/degraded paths use so the UI
     * renders a clear message rather than choking on an unexpected shape.
     */
    private Response askLimitResponse(int status, String reason) {
        AiAskApi.AskResponse out = new AiAskApi.AskResponse();
        out.setDegraded(true);
        out.setReason(reason);
        return Response.status(status)
                .entity(out)
                .type(MediaType.APPLICATION_JSON)
                .build();
    }

    /**
     * saiku#1918 (17d): the client-facing reason for a daily-budget refusal.
     *
     * <p>The per-user denial is deliberately specific ("your" budget) because the user can act on
     * it — stop, or ask an admin. The instance-wide denial is deliberately NOT: it would tell a
     * tenant that other tenants are spending, and the only actionable answer for them is "try later".
     * Neither message carries a token count, so the endpoint can't be used to read the ceiling back
     * out of the API.
     */
    private String costBudgetReason(org.saiku.web.security.ratelimit.AiCostBudget.Denial denial) {
        return aiCostBudget.clientReason(denial);
    }

    /**
     * saiku#1918 (17d): charge the daily budget for a completed ask. Every ask endpoint funnels
     * its result through here so no surface can forget to charge — the whole point of the budget is
     * that it counts what was actually spent, and an endpoint that skipped it would be a free one.
     */
    private void chargeAsk(AiAskService.AskOutcome outcome) {
        if (outcome != null && outcome.totalTokens() > 0) {
            aiCostBudget.recordUsage(askBudgetPrincipal(), outcome.inputTokens(), outcome.outputTokens());
        } else {
            // No reported usage: still a real, billed provider turn. Charge the nominal amount
            // rather than nothing, so a provider that stops returning usage can't go free.
            aiCostBudget.recordUnpricedCall(askBudgetPrincipal());
        }
    }

    /** Standard client-facing reason for a 503 when no LLM provider is wired. */
    private static final String ASK_NOT_CONFIGURED_REASON =
            "AI ask is not configured. Set saiku.ai.ask.provider to 'anthropic' or 'openai' and "
                    + "supply the matching API key (env: ANTHROPIC_API_KEY or OPENAI_API_KEY) to "
                    + "enable the feature.";

    /**
     * Task 3 (NL email-draft slice): client-facing reason when the model picked {@code
     * EMAIL_DRAFT} but this server has no mail transport wired ({@link #mailConfigured()} false).
     * An honest refusal, not a 503 — the ask itself succeeded, only delivery isn't available.
     */
    private static final String MAIL_NOT_CONFIGURED_REASON = "Email isn't set up on this server.";

    /**
     * Shared validation preamble for every ask endpoint (sync + streaming, classic + space).
     * Runs the policy gate, shape checks, size cap, rate limit and provider-configured check in
     * one place so a guard change can't drift across the four copies (saiku#1460). Returns a
     * ready-to-send error {@link Response} to short-circuit, or {@code null} when the request may
     * proceed.
     *
     * @param requireCube true for the classic endpoints (cube ref mandatory); false for space
     *     endpoints, where the cube is optional and defaults to the persona's default cube.
     */
    private Response validateAskPreamble(AiAskApi.AskRequest body, boolean requireCube) {
        aiPolicyGuard.assertCanSend(org.saiku.service.olap.ai.AiDataKind.AGGREGATED_RESULT_VALUES);
        if (body == null) {
            return badRequest("body", "request body required", null);
        }
        if (body.getQuestion() == null || body.getQuestion().isBlank()) {
            return badRequest("question", "question must be non-blank", null);
        }
        if (requireCube && (body.getCube() == null || body.getCube().getCubeName() == null)) {
            return badRequest("cube", "cube ref required", null);
        }
        // saiku#1151: cap request size + call rate before reaching the paid LLM provider. Oversize
        // questions/histories inflate per-call token spend; unbounded call frequency is a cost-DoS.
        org.saiku.web.security.ratelimit.AiAskGuard.Violation sizeViolation =
                org.saiku.web.security.ratelimit.AiAskGuard.checkSize(body);
        if (sizeViolation != null) {
            return askLimitResponse(sizeViolation.isPayloadTooLarge() ? 413 : 400, sizeViolation.getMessage());
        }
        return startAsk();
    }

    /** The part of the preamble that also holds for a resumed chain: rate, daily budget, provider. */
    private Response startAsk() {
        if (!askRateLimiter.tryAcquire(askRateKey())) {
            return askLimitResponse(
                    429,
                    "Too many AI ask requests — limit is " + askRateLimiter.getMaxCalls() + " per "
                            + (askRateLimiter.getWindowMs() / 1000) + "s. Please retry shortly.");
        }
        // saiku#1918 (17d): the daily budget gate, after the cheap per-minute frequency check and
        // before anything touches the provider — so an over-budget caller is refused before a
        // token is spent, and the refusal is about the budget rather than about whatever the
        // instance would have said next.
        org.saiku.web.security.ratelimit.AiCostBudget.Denial denial = aiCostBudget.tryStartCall(askBudgetPrincipal());
        if (denial != org.saiku.web.security.ratelimit.AiCostBudget.Denial.ALLOWED) {
            return askLimitResponse(429, costBudgetReason(denial));
        }
        if (askService == null) {
            AiAskApi.AskResponse notConfigured = new AiAskApi.AskResponse();
            notConfigured.setDegraded(true);
            notConfigured.setReason(ASK_NOT_CONFIGURED_REASON);
            return Response.status(Response.Status.SERVICE_UNAVAILABLE)
                    .entity(notConfigured)
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        }
        return null;
    }

    /**
     * Keep the answer to a pinned ask on its cube. A query that the model wrote is set to that cube,
     * as the dashboard builder does; an approved query on another cube is not run.
     */
    private static boolean staysOnPinnedCube(AiAskApi.AskRequest body, AiAskService.AskOutcome outcome) {
        if (!body.isCubePinned()) {
            return true;
        }
        AiCubeRef pinned = body.getCube();
        if (outcome.kind() == AiAskService.AskOutcome.Kind.CERTIFIED) {
            org.saiku.olap.dto.SaikuCube cube = outcome.certifiedQuery().query().getCube();
            return cube != null
                    && pinned.getConnectionName().equalsIgnoreCase(cube.getConnection())
                    && pinned.getCatalog().equalsIgnoreCase(cube.getCatalog())
                    && pinned.getSchema().equalsIgnoreCase(cube.getSchema())
                    && pinned.getCubeName().equalsIgnoreCase(cube.getName());
        }
        if (outcome.request() != null) {
            outcome.request().setCube(pinned);
        }
        return true;
    }

    /**
     * True if {@code target} is on the hierarchy that {@code forced} restricts, whatever names or
     * aliases the two use. Also true if the cube cannot be read, so that the caller stays careful.
     */
    public boolean isOnForcedHierarchy(AiCubeRef cube, AiFilterSelection target, AiFilterSelection forced) {
        try {
            return org.saiku.service.olap.ai.ThinQueryFilterMerge.dropClientFiltersCollidingWithForced(
                            List.of(target), List.of(forced), cubeMetadataService.getSchema(cube))
                    .isEmpty();
        } catch (RuntimeException e) {
            log.warn("could not compare a member list with the token's filters", e);
            return true;
        }
    }

    /**
     * Build the success response envelope for a non-degraded ask outcome, shared by the sync
     * classic ({@link #ask}) and space ({@link #askInSpace}) endpoints so every ask surface returns
     * the same shape (saiku#1455). INSIGHT and VIEW_CHANGE short-circuit with the model's artefact;
     * QUERY is converted + executed the same way {@code /ai/query} does.
     */
    private Response buildAskSuccessResponse(AiAskService.AskOutcome outcome) {
        AiAskApi.AskResponse out = new AiAskApi.AskResponse();
        out.setDegraded(false);
        out.setModel(outcome.model());

        // Insight and view-change intents skip the converter / execution entirely — the model
        // already produced the final artefact (markdown analysis / view target).
        if (outcome.kind() == AiAskService.AskOutcome.Kind.INSIGHT) {
            out.setInsight(outcome.insight());
            return Response.ok(out).type(MediaType.APPLICATION_JSON).build();
        }
        if (outcome.kind() == AiAskService.AskOutcome.Kind.VIEW_CHANGE) {
            out.setViewChange(outcome.viewChange());
            return Response.ok(out).type(MediaType.APPLICATION_JSON).build();
        }
        if (outcome.kind() == AiAskService.AskOutcome.Kind.EMAIL_DRAFT) {
            if (!mailConfigured()) {
                // Task 3: honest refusal — mail isn't wired on this deployment, so don't hand the
                // user a draft they have no way to send. Mirrors the classic degraded AskResponse
                // shape (degraded=true + reason, model already set above) rather than inventing a
                // new envelope.
                out.setDegraded(true);
                out.setReason(MAIL_NOT_CONFIGURED_REASON);
                return Response.ok(out).type(MediaType.APPLICATION_JSON).build();
            }
            out.setEmailDraft(outcome.emailDraft());
            return Response.ok(out).type(MediaType.APPLICATION_JSON).build();
        }

        // saiku#1430 — CERTIFIED intent: the ask matched an admin-approved query, which runs
        // verbatim. Same records payload as QUERY, plus source/certifiedId so the caller can audit
        // that the number came from an approval rather than from a generation.
        if (outcome.kind() == AiAskService.AskOutcome.Kind.CERTIFIED) {
            executeCertifiedIntoResponse(out, outcome.certifiedQuery());
            return Response.ok(out).type(MediaType.APPLICATION_JSON).build();
        }

        // QUERY intent — convert + execute.
        out.setRequest(outcome.request());
        executeQueryIntoResponse(out, outcome.request());
        return Response.ok(out).type(MediaType.APPLICATION_JSON).build();
    }

    /**
     * Convert + execute the model's {@link AiQueryRequest} through the same path {@code /ai/query}
     * uses, folding the result (or a structured validation / execution error) into {@code out}.
     * Shared by the sync success path ({@link #buildAskSuccessResponse}) and the streaming QUERY
     * branch ({@link #streamOutcomeAsSse}) so the two can't diverge. Errors are captured into the
     * response envelope rather than thrown, so the UI can show "the model proposed this, but it
     * failed at &lt;stage&gt;" instead of a 500.
     */
    private void executeQueryIntoResponse(AiAskApi.AskResponse out, AiQueryRequest req) {
        long start = System.currentTimeMillis();
        try {
            // Phase 2 shape-validate before the converter sees the request — same as /ai/query.
            schemaValidator.assertValid(MAPPER.valueToTree(req));
            AiSchema schema = cubeMetadataService.getSchema(req.getCube());
            ThinQuery tq = converter.convert(req, schema);
            // Surface the converted ThinQueryModel so the UI's "edit in canvas" can hydrate the
            // workbench's chip builder directly instead of pasting opaque MDX.
            out.setQueryModel(tq.getQueryModel());
            CellDataSet cds = thinQueryService.execute(tq);
            AiQueryResponse aiResp = buildResponse(tq, cds, start, "records");
            out.setResponse(aiResp);
            if (aiResp != null && aiResp.getMetadata() != null) {
                out.setGeneratedMdx(aiResp.getMetadata().getGeneratedMdx());
            }
        } catch (AiValidationException e) {
            // Surface the converter's structured validation as the response envelope so the UI can
            // render candidate-list suggestions just like a direct /ai/query call would.
            AiQueryResponse aiResp = new AiQueryResponse();
            aiResp.setStatus(org.saiku.service.olap.ai.AiQueryResponse.Status.VALIDATION_ERROR);
            aiResp.setError(e.getMessage());
            aiResp.setField(e.getField());
            aiResp.setAvailable(e.getAvailable() == null ? null : new java.util.ArrayList<>(e.getAvailable()));
            aiResp.setRuntimeMs(System.currentTimeMillis() - start);
            out.setResponse(aiResp);
        } catch (RuntimeException e) {
            log.warn("AI ask execution failed after successful translation", e);
            AiQueryResponse aiResp = new AiQueryResponse();
            aiResp.setStatus(org.saiku.service.olap.ai.AiQueryResponse.Status.EXECUTION_ERROR);
            aiResp.setError("execute failed");
            aiResp.setRuntimeMs(System.currentTimeMillis() - start);
            out.setResponse(aiResp);
        }
    }

    /**
     * Translate the wire-shape {@code forceTool} string into the service enum. Unknown / null →
     * {@link org.saiku.service.olap.ai.ask.NlAskRequest.ForceTool#AUTO} so a bad client value
     * silently degrades to auto-routing rather than 400ing the whole turn. Uses {@link Locale#ROOT}
     * so the uppercase is locale-independent — a tr-TR JVM must not turn {@code "insight"} into
     * {@code "İNSİGHT"} and drop the user's explicit pick (saiku#1458).
     */
    static org.saiku.service.olap.ai.ask.NlAskRequest.ForceTool parseForceTool(String raw) {
        if (raw == null) {
            return org.saiku.service.olap.ai.ask.NlAskRequest.ForceTool.AUTO;
        }
        try {
            return org.saiku.service.olap.ai.ask.NlAskRequest.ForceTool.valueOf(raw.toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return org.saiku.service.olap.ai.ask.NlAskRequest.ForceTool.AUTO;
        }
    }

    /**
     * Map a space-access pre-flight (saiku#1454) to an HTTP error {@link Response}, or {@code null}
     * when access is granted. Lets the streaming space endpoint return a real 403/404/503
     * <em>before</em> it commits to a 200 event-stream, honouring the documented "cube refs outside
     * the allowlist return 403 FORBIDDEN" contract instead of burying the denial in an SSE event.
     */
    private Response mapSpaceAccessDenial(AiAskService.SpaceAccess access, String spaceId) {
        switch (access) {
            case OK:
                return null;
            case SPACES_NOT_CONFIGURED:
                return askLimitResponse(503, "agent spaces are not configured on this instance");
            case SPACE_NOT_FOUND:
                return askLimitResponse(404, "space not found: " + spaceId);
            case FORBIDDEN:
                return askLimitResponse(403, "FORBIDDEN: requested cube is not in space '" + spaceId + "' allowlist");
            default:
                return null;
        }
    }

    /**
     * Shared SSE runner for the streaming ask endpoints (saiku#1460). Builds the WHATWG SSE stream,
     * invokes {@code ask} with the token stream attached so the provider's model / intent / chunk
     * events reach the client as they happen (saiku#1484), and pipes the resulting outcome through
     * {@link #streamOutcomeAsSse} for the terminal envelope. Centralises the failure handling so
     * both endpoints get identical, correct behaviour:
     *
     * <ul>
     *   <li>{@link com.fasterxml.jackson.core.JsonProcessingException} (a serialisation failure of
     *       the outcome payload) is caught <em>before</em> the {@link java.io.IOException} branch —
     *       it is NOT a client disconnect, so it must surface as an error to the still-connected
     *       client, not vanish at DEBUG (saiku#1457).
     *   <li>Every error path emits an {@code error} event <em>followed by</em> a terminal degraded
     *       {@code final} event, matching the documented wire contract (saiku#1456).
     * </ul>
     */
    private Response streamAsk(
            java.util.function.BiFunction<SseWriter, SseTokenStream, AiAskService.AskOutcome> ask, String logLabel) {
        jakarta.ws.rs.core.StreamingOutput stream = outputStream -> {
            java.io.Writer writer =
                    new java.io.OutputStreamWriter(outputStream, java.nio.charset.StandardCharsets.UTF_8);
            SseWriter sse = new SseWriter(writer);
            try {
                // The token stream writes model / intent / chunk events as the provider emits them;
                // the outcome is only known once the turn is over, and carries the terminal
                // envelope (final, or error + a degraded final).
                SseTokenStream live = new SseTokenStream(sse);
                // saiku#1918 (17d): charge the budget for what this turn actually cost. The
                // streaming variants are not a bypass surface for the budget — the provider was
                // called and billed whether or not the client stayed connected to read the result.
                // Resolved ONCE: the ask is a paid provider call, not a getter.
                AiAskService.AskOutcome outcome = ask.apply(sse, live);
                chargeAsk(outcome);
                streamOutcomeAsSse(outcome, sse, live);
            } catch (com.fasterxml.jackson.core.JsonProcessingException jpe) {
                // Serialising the outcome failed — the client is still connected. Surface an error
                // (NOT the disconnect branch below, which JsonProcessingException would fall into
                // as an IOException subclass) so the turn terminates visibly. (saiku#1457)
                log.warn("{}: failed to serialise SSE payload", logLabel, jpe);
                emitStreamError(sse);
            } catch (java.io.IOException ioe) {
                // Genuine client disconnect — the connection is already dead, nothing to emit.
                log.debug("{}: client disconnected: {}", logLabel, ioe.getMessage());
            } catch (RuntimeException e) {
                log.warn("{}: unexpected failure", logLabel, e);
                emitStreamError(sse);
            }
        };
        return Response.ok(stream)
                .type("text/event-stream")
                .header("Cache-Control", "no-cache")
                .header("X-Accel-Buffering", "no") // Nginx: disable buffering so events flush.
                .build();
    }

    /**
     * Shared SSE runner for the chained streaming endpoint ({@link #askChainStream}) — twin of
     * {@link #streamAsk} but wraps {@link AiAskService.AskChain} through {@link
     * #streamChainAsSse(AiAskService.AskChain, SseWriter)} instead of a single {@code AskOutcome}.
     * Same failure handling: a serialisation failure surfaces as an in-band error (not silently
     * swallowed as a disconnect), a genuine client disconnect logs at DEBUG and stops, and any other
     * runtime failure emits the terminal error/final pair so a client keying completion on {@code
     * final} never hangs.
     */
    private Response streamChain(
            java.util.function.BiFunction<SseWriter, SseTokenStream, AiAskService.AskChain> ask, String logLabel) {
        jakarta.ws.rs.core.StreamingOutput stream = outputStream -> {
            java.io.Writer writer =
                    new java.io.OutputStreamWriter(outputStream, java.nio.charset.StandardCharsets.UTF_8);
            SseWriter sse = new SseWriter(writer);
            try {
                SseTokenStream live = new SseTokenStream(sse);
                streamChainAsSse(ask.apply(sse, live), sse, live);
            } catch (com.fasterxml.jackson.core.JsonProcessingException jpe) {
                log.warn("{}: failed to serialise SSE payload", logLabel, jpe);
                emitStreamError(sse);
            } catch (java.io.IOException ioe) {
                log.debug("{}: client disconnected: {}", logLabel, ioe.getMessage());
            } catch (RuntimeException e) {
                log.warn("{}: unexpected failure", logLabel, e);
                emitStreamError(sse);
            }
        };
        return Response.ok(stream)
                .type("text/event-stream")
                .header("Cache-Control", "no-cache")
                .header("X-Accel-Buffering", "no")
                .build();
    }

    /**
     * Emit the terminal error pair — an {@code error} event followed by a degraded {@code final} —
     * so a client keying completion on {@code final} (per the documented contract) never hangs
     * (saiku#1456). Best-effort: if even this write fails the client is already gone.
     */
    private static void emitStreamError(SseWriter sse) {
        try {
            sse.event("error", MAPPER.writeValueAsString(java.util.Map.of("reason", "internal error")));
            AiAskApi.AskResponse out = new AiAskApi.AskResponse();
            out.setDegraded(true);
            out.setReason("internal error");
            sse.event("final", MAPPER.writeValueAsString(out));
        } catch (java.io.IOException swallow) {
            // best-effort — the client is already gone.
        }
    }

    /**
     * saiku#1151: rate-limit identity = caller principal. Falls back to the client IP when the
     * request carries no principal, and to a constant when no request is bound to the thread (unit
     * tests), so those callers share a single bucket.
     *
     * <p>saiku#1918 (17d): the client IP is no longer part of an AUTHENTICATED caller's key. It
     * used to be {@code user:ip}, which meant a caller who changed address — a new NAT egress, a
     * VPN, a load balancer with per-request source NAT — got a brand-new bucket and could run the
     * per-minute allowance several times over. Keying on the principal alone makes the per-minute
     * and per-day budgets mean what they say. Unauthenticated traffic still buckets by IP, which is
     * the only identity it has.
     */
    private String askRateKey() {
        // saiku#2529 (review of PR #2556): an embed AI guest is limited to the EMBED's own
        // bucket, never the token owner's — the embed path runs under runAs(owner), so the
        // security context names the owner, and without this the owner's per-minute
        // allowance could be exhausted by any viewer of the widget.
        String embed = org.saiku.web.security.ratelimit.AiRequestPrincipal.currentEmbedBucket();
        if (embed != null) {
            return embed;
        }
        // saiku#2529: the principal comes from the Spring Security context FIRST — the request's
        // getRemoteUser() can be null on the unwrapped container request, which used to send every
        // authenticated caller behind one address to the shared IP bucket.
        String user = org.saiku.web.security.ratelimit.AiRequestPrincipal.currentName();
        if (user != null) {
            return user;
        }
        jakarta.servlet.http.HttpServletRequest req = currentRequest();
        if (req == null) {
            return "anon:unknown";
        }
        String ip = ClientIpResolver.resolve(req);
        return "ip:" + (ip == null ? "unknown" : ip);
    }

    /**
     * saiku#1918 (17d): the identity the daily cost budget is charged to. The principal alone —
     * never the IP — for the same reason {@link #askRateKey()} dropped it. Returns {@code null}
     * when no principal can be derived, which the budget treats as fail-open.
     *
     * <p>saiku#2529: the name is resolved from the Spring Security context first (see
     * {@link org.saiku.web.security.ratelimit.AiRequestPrincipal}); the unwrapped container
     * request often has no {@code getRemoteUser()}, which used to leave the budget principal null
     * — and a null principal is fail-open — even though the caller was fully authenticated.
     */
    private String askBudgetPrincipal() {
        // saiku#2529 (review of PR #2556): embed guests are charged to the embed's own bucket
        // ("embed:token:…" / "embed:grant:…") so viewers of a shared AI embed cannot exhaust
        // the token owner's personal daily allowance. The instance ceiling still bounds them.
        String embed = org.saiku.web.security.ratelimit.AiRequestPrincipal.currentEmbedBucket();
        if (embed != null) {
            return embed;
        }
        return org.saiku.web.security.ratelimit.AiRequestPrincipal.currentName();
    }

    /**
     * The {@link jakarta.servlet.http.HttpServletRequest} bound to the current
     * thread via Spring, or {@code null} when none is bound. Mirrors how this
     * resource already reaches request state ({@code RequestContextHolder}),
     * which works for the Spring-singleton wiring (a {@code @Context} field
     * would not).
     */
    private static jakarta.servlet.http.HttpServletRequest currentRequest() {
        org.springframework.web.context.request.RequestAttributes attrs =
                org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
        if (attrs instanceof org.springframework.web.context.request.ServletRequestAttributes) {
            return ((org.springframework.web.context.request.ServletRequestAttributes) attrs).getRequest();
        }
        return null;
    }

    /**
     * saiku#2540 — publish the cube this call targeted as AI-audit enrichment.
     * {@link AiAuditFilter} folds it into the entry it writes for this request,
     * so the audit trail names the cube, not just the endpoint. The resource is
     * a Spring singleton and cannot reach the JAX-RS request context, so the
     * enrichment crosses as a servlet request attribute (the filter reads the
     * {@code P_*} keys off the {@code RequestContextHolder}-bound request).
     * Never throws — a missing enrichment degrades the entry gracefully, it
     * must never break the call being audited.
     */
    private static void auditEnrichCube(org.saiku.service.olap.ai.AiCubeRef cube) {
        if (cube != null) {
            auditEnrich(AiAuditFilter.P_CUBE, cube.toString());
        }
    }

    /** saiku#2540 companion to {@link #auditEnrichCube}: set any audit
     *  enrichment key on the bound request. */
    private static void auditEnrich(String key, String value) {
        jakarta.servlet.http.HttpServletRequest req = currentRequest();
        if (req != null) {
            req.setAttribute(key, value);
        }
    }
}
