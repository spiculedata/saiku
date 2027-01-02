/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.web.rest.resources;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.saiku.datasources.connection.ISaikuConnection;
import org.saiku.olap.dto.SaikuConnection;
import org.saiku.olap.dto.resultset.AbstractBaseCell;
import org.saiku.olap.dto.resultset.CellDataSet;
import org.saiku.olap.dto.resultset.DataCell;
import org.saiku.olap.dto.resultset.MemberCell;
import org.saiku.olap.query2.OssieQueryModel;
import org.saiku.olap.query2.ThinQuery;
import org.saiku.service.olap.OlapDiscoverService;
import org.saiku.service.olap.ai.KAnonymityFilter;
import org.saiku.service.ossie.OssieDiscoverService;
import org.saiku.service.ossie.OssieModelDto;
import org.saiku.service.ossie.OssieQueryService;
import org.saiku.service.ossie.OssieRoleContext;
import org.saiku.service.ossie.ai.OssieAiQueryRequest;
import org.saiku.service.ossie.ai.OssieAiQueryResponse;
import org.saiku.service.ossie.ai.OssieAiSchema;
import org.saiku.service.ossie.ai.OssieAiSchemaProjector;
import org.saiku.service.ossie.ai.OssieAiValidationException;
import org.saiku.service.ossie.ai.OssieAiValidator;
import org.saiku.service.ossie.ai.OssieAsyncQueryService;
import org.saiku.service.util.exception.SaikuAccessDeniedException;
import org.saiku.web.rest.util.SessionRoles;
import org.saiku.web.security.ratelimit.ClientIpResolver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Ossie-side AI Query API — parallel to {@link AiQueryResource} but for the semantic-YAML
 * models rather than MDX cubes. Three-endpoint R1 core (see #1394):
 *
 * <pre>
 *   GET  /saiku/api/ai/ossie/models                          - list Ossie connections
 *   GET  /saiku/api/ai/ossie/schema/{connection}/{model}     - self-describing schema
 *   POST /saiku/api/ai/ossie/query                           - execute a typed shelf state
 * </pre>
 *
 * <p>Every endpoint validates names against the live semantic model and returns a typed
 * {@code VALIDATION_ERROR} on any mismatch — same self-correcting shape MDX's AI API uses.
 * Records-format response body by default; matrix format ({@code ?format=matrix}) comes in
 * R2.
 *
 * <p>Wiring lives in {@code saiku-webapp/src/main/webapp/WEB-INF/saiku-beans.xml} next to
 * the existing AI resource. All three collaborators ({@link OssieDiscoverService},
 * {@link OssieQueryService}, and the connection manager) are the same beans the workbench
 * already uses; nothing new to provision.
 */
@Path("/saiku/api/ai/ossie")
@JsonInclude(JsonInclude.Include.NON_NULL)
public class AiOssieResource {

    private static final Logger log = LoggerFactory.getLogger(AiOssieResource.class);
    private static final ObjectMapper MAPPER =
            new ObjectMapper().setSerializationInclusion(JsonInclude.Include.NON_NULL);

    private OssieDiscoverService ossieDiscoverService;
    private OssieQueryService ossieQueryService;
    private org.saiku.service.ossie.OssieGraphService ossieGraphService;
    private OlapDiscoverService olapDiscoverService;
    private OssieAsyncQueryService asyncQueryService;
    /**
     * Optional k-anonymity filter. When set + enabled, records-format responses suppress metric
     * values on rows whose count-shaped metric falls below the configured k. Kept null in unit
     * tests so behaviour is opt-in.
     */
    private KAnonymityFilter kAnonymityFilter;
    /** R5: natural-language ask layer. Null when the deployment hasn't wired one — /ask returns 503. */
    private org.saiku.service.ossie.ai.OssieAiAskService askService;

    private final OssieAiSchemaProjector projector = new OssieAiSchemaProjector();
    private final OssieAiValidator validator = new OssieAiValidator();
    /** Semantic Layer Sync (saiku#1427) — stateless, no Spring wiring needed (like the two above). */
    private final org.saiku.service.export.semantic.SemanticExportService semanticExportService =
            new org.saiku.service.export.semantic.SemanticExportService();

    public void setOssieDiscoverService(OssieDiscoverService s) {
        this.ossieDiscoverService = s;
    }

    public void setOssieQueryService(OssieQueryService s) {
        this.ossieQueryService = s;
    }

    public void setOssieGraphService(org.saiku.service.ossie.OssieGraphService s) {
        this.ossieGraphService = s;
    }

    public void setOlapDiscoverService(OlapDiscoverService s) {
        this.olapDiscoverService = s;
    }

    public void setAsyncQueryService(OssieAsyncQueryService s) {
        this.asyncQueryService = s;
    }

    public void setKAnonymityFilter(KAnonymityFilter f) {
        this.kAnonymityFilter = f;
    }

    public void setAskService(org.saiku.service.ossie.ai.OssieAiAskService s) {
        this.askService = s;
    }

    /**
     * saiku#1459: the same cost-DoS + policy guards the MDX ask endpoints carry. Without these the
     * Ossie {@code /ask} was a bypass surface — a client 429'd or 413'd on {@code /ai/ask} could
     * switch to {@code /ai/ossie/ask} and reach the paid LLM provider unbounded. Production wires
     * the {@code aiOssieAskRateLimiter} SINGLETON (saiku#1913); a per-request limiter would never
     * trip.
     *
     * <p>saiku#2322: the pre-wiring guard default FAILS CLOSED at {@link AiPolicy#DEFAULT}
     * (schema-only) — the previous {@code FULL} initialiser made an unwired instance a policy
     * no-op, and every production wiring (launcher, Docker, WAR) forgot to inject the shared
     * {@code aiPolicyGuard} bean, so {@code SAIKU_AI_POLICY} was silently ignored on this class.
     * The {@code saiku-beans.xml} {@code aiOssieResource} definition now injects the singleton,
     * and an unwired instance refuses aggregated data instead of serving it.
     */
    private org.saiku.service.olap.ai.AiPolicyGuard aiPolicyGuard =
            new org.saiku.service.olap.ai.AiPolicyGuard(org.saiku.service.olap.ai.AiPolicy.DEFAULT);

    private org.saiku.web.security.ratelimit.AiRateLimiter askRateLimiter =
            new org.saiku.web.security.ratelimit.AiRateLimiter();

    /**
     * saiku#2529: the shared daily cost budget, injected from {@code saiku-beans.xml} like
     * {@code askRateLimiter} above. The default per-request instance exists only for hand-built
     * resources (tests) — it can never trip, which is exactly why production must inject the
     * singleton.
     */
    private org.saiku.web.security.ratelimit.AiCostBudget aiCostBudget =
            new org.saiku.web.security.ratelimit.AiCostBudget();

    public void setAiPolicyGuard(org.saiku.service.olap.ai.AiPolicyGuard g) {
        this.aiPolicyGuard = g;
    }

    public void setAskRateLimiter(org.saiku.web.security.ratelimit.AiRateLimiter l) {
        this.askRateLimiter = l;
    }

    public void setAiCostBudget(org.saiku.web.security.ratelimit.AiCostBudget b) {
        this.aiCostBudget = b;
    }

    /** A degraded JSON error at the given status (413 oversize, 400 bad shape, 429 rate). */
    private Response askLimitResponse(int status, String reason) {
        String code = status == 429 ? "RATE_LIMITED" : status == 413 ? "REQUEST_TOO_LARGE" : "BAD_REQUEST";
        return Response.status(status)
                .entity(Map.of("error", code, "message", reason))
                .type(MediaType.APPLICATION_JSON)
                .build();
    }

    /**
     * saiku#2540 — publish the Ossie model this call targeted as AI-audit
     * enrichment ({@code AiAuditFilter.P_MODEL}), so the audit entry names the
     * model, not just the endpoint. The resource is a Spring singleton and
     * cannot reach the JAX-RS request context, so the enrichment crosses as a
     * servlet request attribute (the filter reads the {@code P_*} keys off the
     * {@code RequestContextHolder}-bound request). Never throws — a missing
     * enrichment degrades the entry gracefully, it must never break the call
     * being audited. Written as {@code connection/model} when both are known,
     * else whichever is.
     */
    private static void auditEnrichModel(String connection, String model) {
        if (connection == null && model == null) {
            return;
        }
        String target = (connection != null && model != null)
                ? connection + "/" + model
                : connection != null ? connection : model;
        try {
            org.springframework.web.context.request.RequestAttributes attrs =
                    org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
            if (attrs instanceof org.springframework.web.context.request.ServletRequestAttributes sra) {
                sra.getRequest().setAttribute(org.saiku.web.rest.resources.AiAuditFilter.P_MODEL, target);
            }
        } catch (RuntimeException ignore) {
            // No request bound (tests) — the entry just carries no model.
        }
    }

    /**
     * Rate-limit identity = the authenticated principal alone; falls back to the client IP only
     * for genuinely anonymous traffic, matching {@link AiQueryResource#askRateKey()} so a
     * caller's spend across the MDX and Ossie ask endpoints keys the same way.
     *
     * <p>saiku#2529: the key used to be {@code user:ip}, built from the request's
     * {@code getRemoteUser()} — which can be null on the unwrapped container request even when the
     * caller is authenticated, sending users behind one NAT egress to the shared IP bucket. The
     * principal now comes from the Spring Security context first (see
     * {@link org.saiku.web.security.ratelimit.AiRequestPrincipal}).
     */
    private String askRateKey() {
        String user = org.saiku.web.security.ratelimit.AiRequestPrincipal.currentName();
        if (user != null) {
            return user;
        }
        String ip = null;
        org.springframework.web.context.request.RequestAttributes attrs =
                org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
        if (attrs instanceof org.springframework.web.context.request.ServletRequestAttributes sra) {
            ip = ClientIpResolver.resolve(sra.getRequest());
        }
        return "anon:" + (ip == null ? "unknown" : ip);
    }

    /**
     * saiku#2529: the identity the daily cost budget is charged to — the authenticated principal
     * alone, never the IP. {@code null} (unauthenticated) is fail-open in the budget, but still
     * consumes the shared instance token ceiling.
     */
    private String budgetPrincipal() {
        return org.saiku.web.security.ratelimit.AiRequestPrincipal.currentName();
    }

    // -------------------------------------------------------------------
    // GET /models
    // -------------------------------------------------------------------

    /**
     * List Ossie models the caller can access. Iterates the connection registry, keeps the
     * OSSIE-typed connections, resolves each to its {@link OssieModelDto} so callers see the
     * inner {@code semantic_model} name (which is what {@code POST /query} needs) not just the
     * connection name.
     */
    @GET
    @Path("/models")
    @Produces(MediaType.APPLICATION_JSON)
    public Response listModels() {
        if (olapDiscoverService == null) {
            return error("olap discover not wired");
        }
        try {
            List<Map<String, Object>> out = new ArrayList<>();
            for (SaikuConnection c : olapDiscoverService.getAllConnections()) {
                if (!SaikuConnection.TYPE_OSSIE.equals(c.getType())) continue;
                Map<String, Object> summary = new LinkedHashMap<>();
                summary.put("connectionName", c.getName());
                try {
                    OssieModelDto model = visibleModel(c.getName());
                    summary.put("modelName", model.getName());
                    summary.put("description", model.getDescription());
                    // Fact dataset — first dataset whose name starts with fact_, else first
                    // dataset. Kept in sync with the projector's heuristic.
                    String fact = null;
                    for (OssieModelDto.Dataset ds : model.getDatasets()) {
                        if (ds.getName().toLowerCase().startsWith("fact")) {
                            fact = ds.getName();
                            break;
                        }
                    }
                    if (fact == null && !model.getDatasets().isEmpty()) {
                        fact = model.getDatasets().get(0).getName();
                    }
                    summary.put("factDataset", fact);
                    summary.put("datasetCount", model.getDatasets().size());
                    summary.put("metricCount", model.getMetrics().size());
                } catch (Exception e) {
                    log.warn("listing Ossie model failed for connection '{}': {}", c.getName(), e.getMessage());
                    // saiku#1920: detail stays in the log above; the caller sees only that it failed.
                    summary.put("error", "model unavailable");
                }
                out.add(summary);
            }
            return Response.ok(out).type(MediaType.APPLICATION_JSON).build();
        } catch (RuntimeException e) {
            log.error("Ossie models listing failed", e);
            return error("model listing failed");
        }
    }

    // -------------------------------------------------------------------
    // GET /graph/{connection}/{model}?root=&depth=
    // -------------------------------------------------------------------

    /**
     * Walk the ownership graph up from a root entity. Where {@link #query} aggregates, this
     * traverses the relationships the model declares — a recursive walk executed over the same
     * DuckDB/Quack warehouse the aggregate queries use. Returns {@code {rootId, nodes[], edges[],
     * maxDepth, hasCycle}}. The Ossie spec is untouched; this is a traversal capability on top of
     * the semantic model's relationships.
     */
    @GET
    @Path("/graph/{connection}/{model}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response graph(
            @PathParam("connection") String connectionName,
            @PathParam("model") String modelName,
            @jakarta.ws.rs.QueryParam("root") String root,
            @jakarta.ws.rs.DefaultValue("4") @jakarta.ws.rs.QueryParam("depth") int depth) {
        aiPolicyGuard.assertCanSend(org.saiku.service.olap.ai.AiDataKind.RAW_ROW_DATA);
        auditEnrichModel(connectionName, modelName);
        if (ossieGraphService == null) {
            return error("Ossie graph not wired");
        }
        if (root == null || root.isBlank()) {
            return badRequest("root", "root entity id required (?root=…)", List.of());
        }
        try {
            Response unknown = unknownModel(connectionName, modelName);
            if (unknown != null) return unknown;
            org.saiku.service.ossie.OssieGraphService.GraphResult g =
                    ossieGraphService.ownershipGraph(connectionName, root, depth);
            return Response.ok(g).type(MediaType.APPLICATION_JSON).build();
        } catch (IllegalArgumentException e) {
            return badRequest("root", e.getMessage(), List.of());
        } catch (Exception e) {
            log.warn("Ossie graph traversal failed (connection='{}', root='{}')", connectionName, root, e);
            return serverError("graph traversal", e);
        }
    }

    /**
     * Search entities by name over the Ossie datasource's warehouse (FTS-ranked, ILIKE fallback).
     * Returns {@code [{id, name, jurisdiction, status}, …]}.
     */
    @GET
    @Path("/search/{connection}/{model}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response search(
            @PathParam("connection") String connectionName,
            @PathParam("model") String modelName,
            @jakarta.ws.rs.QueryParam("q") String q,
            @jakarta.ws.rs.DefaultValue("12") @jakarta.ws.rs.QueryParam("limit") int limit) {
        aiPolicyGuard.assertCanSend(org.saiku.service.olap.ai.AiDataKind.RAW_ROW_DATA);
        auditEnrichModel(connectionName, modelName);
        if (ossieGraphService == null) {
            return error("Ossie graph not wired");
        }
        if (q == null || q.trim().length() < 2) {
            return Response.ok(List.of()).type(MediaType.APPLICATION_JSON).build();
        }
        try {
            Response unknown = unknownModel(connectionName, modelName);
            if (unknown != null) return unknown;
            return Response.ok(ossieGraphService.searchEntities(connectionName, q.trim(), limit))
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        } catch (Exception e) {
            log.warn("Ossie entity search failed (connection='{}', q='{}')", connectionName, q, e);
            return serverError("search", e);
        }
    }

    /**
     * Per-entity profile — attributes + risk + opacity in one call, resolved from the model and
     * served over the Ossie datasource's warehouse connection directly. Aggregate metrics
     * on 1:1 dimension datasets don't fit the shelf translator; a direct lookup is the right shape.
     */
    @GET
    @Path("/entity/{connection}/{model}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response entity(
            @PathParam("connection") String connectionName,
            @PathParam("model") String modelName,
            @jakarta.ws.rs.QueryParam("id") String id) {
        aiPolicyGuard.assertCanSend(org.saiku.service.olap.ai.AiDataKind.RAW_ROW_DATA);
        auditEnrichModel(connectionName, modelName);
        if (ossieGraphService == null) {
            return error("Ossie graph not wired");
        }
        if (id == null || id.isBlank()) {
            return badRequest("id", "entity id required (?id=…)", List.of());
        }
        try {
            Response unknown = unknownModel(connectionName, modelName);
            if (unknown != null) return unknown;
            Map<String, Object> profile = ossieGraphService.entityProfile(connectionName, id);
            if (profile.isEmpty()) {
                return Response.status(Response.Status.NOT_FOUND)
                        .entity(Map.of("error", "entity not found", "id", id))
                        .type(MediaType.APPLICATION_JSON)
                        .build();
            }
            return Response.ok(profile).type(MediaType.APPLICATION_JSON).build();
        } catch (IllegalArgumentException e) {
            return badRequest("id", e.getMessage(), List.of());
        } catch (Exception e) {
            log.warn("Ossie entity profile failed (connection='{}', id='{}')", connectionName, id, e);
            return serverError("entity profile", e);
        }
    }

    /**
     * Signals radar — headline screening/risk stats, the sanctions-first screening feed, a matched
     * category tally, and the high-risk company leaderboard, in one call. Same model-resolved,
     * warehouse-direct shape as {@link #entity}: the aggregates here (top-N by risk, category
     * histogram over a multi-valued column) don't fit the shelf translator, so a direct read is
     * the right tool. {@code flags} caps the screening feed, {@code risk} the leaderboard.
     */
    @GET
    @Path("/signals/{connection}/{model}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response signals(
            @PathParam("connection") String connectionName,
            @PathParam("model") String modelName,
            @jakarta.ws.rs.QueryParam("flags") @jakarta.ws.rs.DefaultValue("60") int flagLimit,
            @jakarta.ws.rs.QueryParam("risk") @jakarta.ws.rs.DefaultValue("20") int riskLimit) {
        aiPolicyGuard.assertCanSend(org.saiku.service.olap.ai.AiDataKind.RAW_ROW_DATA);
        auditEnrichModel(connectionName, modelName);
        if (ossieGraphService == null) {
            return error("Ossie graph not wired");
        }
        try {
            Response unknown = unknownModel(connectionName, modelName);
            if (unknown != null) return unknown;
            return Response.ok(ossieGraphService.signals(connectionName, flagLimit, riskLimit))
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        } catch (IllegalStateException e) {
            return badRequest("model", e.getMessage(), List.of());
        } catch (Exception e) {
            log.warn("Ossie signals failed (connection='{}')", connectionName, e);
            return serverError("signals", e);
        }
    }

    // -------------------------------------------------------------------
    // GET /schema/{connection}/{model}
    // -------------------------------------------------------------------

    /**
     * Return the agent-facing schema for one Ossie model. Uses a two-segment path (rather than a
     * slash-joined single param) because Ossie identifiers are much simpler than MDX cube IDs —
     * connection + model is enough.
     */
    @GET
    @Path("/schema/{connection}/{model}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response getSchema(
            @PathParam("connection") String connectionName,
            @PathParam("model") String modelName,
            @jakarta.ws.rs.QueryParam("refresh") Boolean refresh) {
        // saiku#2322: schema metadata is the schema-only tier — never blocks, recorded for
        // symmetry with AiQueryResource's /ai/schema gate (AiQueryResource.java:670).
        aiPolicyGuard.assertCanSend(org.saiku.service.olap.ai.AiDataKind.SCHEMA_METADATA);
        // saiku#2540: the audit entry for this call carries the model.
        auditEnrichModel(connectionName, modelName);
        if (ossieDiscoverService == null) {
            return error("Ossie discover not wired");
        }
        try {
            OssieModelDto semantic = visibleModel(connectionName);
            if (semantic.getName() == null || !semantic.getName().equalsIgnoreCase(modelName)) {
                return badRequest(
                        "model",
                        "model '" + modelName + "' not found on connection '" + connectionName + "'",
                        List.of(semantic.getName()));
            }
            // saiku#1393 — strip fields/metrics the caller's roles deny before the agent-facing
            // schema is built, same as the workbench discover endpoint.
            Set<String> callerRoles = Set.copyOf(SessionRoles.currentRoles());
            // #1404 — ?refresh=true drops the projector's cached samples for this model so the
            // next fetch re-runs the SELECT DISTINCTs against the warehouse.
            if (Boolean.TRUE.equals(refresh)) {
                projector.invalidateSampleCache(connectionName, semantic.getName());
            }
            Connection jdbc = openWarehouseConnection(connectionName);
            OssieAiSchema schema = projector.project(connectionName, semantic, jdbc, callerRoles);
            return Response.ok(schema).type(MediaType.APPLICATION_JSON).build();
        } catch (IllegalArgumentException e) {
            return badRequest("connection", e.getMessage(), List.of());
        } catch (Exception e) {
            return serverError("schema fetch", e);
        }
    }

    // -------------------------------------------------------------------
    // GET /ontology
    // -------------------------------------------------------------------

    /**
     * Return the OSI {@code ontology:} block for a connection's document — the knowledge-graph
     * shape (concepts + relationships) that some Ossie documents declare alongside the
     * SQL-adjacent {@code semantic_model:}. Empty response body {@code {"ontology": []}} when
     * the document has none.
     *
     * <p>Same shape agents get through the {@code describe_ossie_ontology} MCP tool — the tool
     * wraps this endpoint.
     */
    @GET
    @Path("/ontology/{connection}/{model}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response getOntology(@PathParam("connection") String connectionName, @PathParam("model") String modelName) {
        // saiku#2322: ontology is schema metadata — same symmetry gate as /schema.
        aiPolicyGuard.assertCanSend(org.saiku.service.olap.ai.AiDataKind.SCHEMA_METADATA);
        // saiku#2540: the audit entry for this call carries the model.
        auditEnrichModel(connectionName, modelName);
        if (ossieDiscoverService == null) {
            return error("Ossie discover not wired");
        }
        try {
            // modelName is currently informational — the ontology block sits at the document
            // level, not the semantic-model level. Kept as a path param for parity with /schema
            // and to leave room for future spec revisions that scope ontologies per model.
            // saiku#2526 — resolve the caller's role-filtered view first, same as /schema: the
            // ontology block itself carries concept/relationship metadata with no physical
            // columns, but this surface must never become a side door to the unfiltered model.
            OssieModelDto semantic = visibleModel(connectionName);
            if (semantic.getName() == null || !semantic.getName().equalsIgnoreCase(modelName)) {
                return badRequest(
                        "model",
                        "model '" + modelName + "' not found on connection '" + connectionName + "'",
                        List.of(semantic.getName()));
            }
            var ontology = ossieDiscoverService.getOntology(connectionName);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("connection", connectionName);
            body.put("model", modelName);
            body.put("ontology", ontology);
            return Response.ok(body).type(MediaType.APPLICATION_JSON).build();
        } catch (IllegalArgumentException e) {
            return badRequest("connection", e.getMessage(), List.of());
        } catch (Exception e) {
            return serverError("ontology fetch", e);
        }
    }

    // -------------------------------------------------------------------
    // GET /export/{connection}/{tool} — Semantic Layer Sync (saiku#1427)
    // -------------------------------------------------------------------

    /**
     * Render a connection's Ossie model into a downloadable BI-tool artefact — {@code tool} is
     * {@code tableau} (a {@code .tds} datasource file) or {@code superset} (a dataset-export
     * {@code .zip}, the same shape {@code superset import-datasources} consumes). See
     * {@link org.saiku.service.export.semantic.TableauTdsExporter} and
     * {@link org.saiku.service.export.semantic.SupersetDatasetYamlExporter} for exactly what each
     * format does and does not carry over (notably: no live warehouse credentials — the analyst
     * completes the connection locally).
     */
    @GET
    @Path("/export/{connection}/{tool}")
    @Produces({MediaType.APPLICATION_XML, "application/zip"})
    public Response exportSemanticModel(
            @PathParam("connection") String connectionName, @PathParam("tool") String tool) {
        // saiku#2526 — the artefact carries the model's fields/metrics verbatim, so it is schema
        // metadata: same tier gate as GET /ai/ossie/schema, and the model is rendered through the
        // caller's role filter so hidden fields and their physical column names stay out.
        aiPolicyGuard.assertCanSend(org.saiku.service.olap.ai.AiDataKind.SCHEMA_METADATA);
        if (ossieDiscoverService == null) {
            return error("Ossie discover not wired");
        }
        try {
            OssieModelDto semantic = visibleModel(connectionName);
            org.saiku.service.export.semantic.SemanticExportResult result =
                    semanticExportService.export(semantic, tool);
            return Response.ok(result.getContent())
                    .type(result.getContentType())
                    .header("Content-Disposition", "attachment; filename=\"" + result.getFilename() + "\"")
                    .build();
        } catch (org.saiku.service.export.semantic.SemanticExportException e) {
            return badRequest("tool", e.getMessage(), List.of("tableau", "superset"));
        } catch (IllegalArgumentException e) {
            return badRequest("connection", e.getMessage(), List.of());
        } catch (Exception e) {
            log.error("Ossie semantic export failed for connection='{}' tool='{}'", connectionName, tool, e);
            return serverError("semantic export", e);
        }
    }

    // -------------------------------------------------------------------
    // POST /query
    // -------------------------------------------------------------------

    /**
     * Execute a typed Ossie query. Records-format response by default; matrix format is R2.
     * On validation failure returns 400 with the {@code VALIDATION_ERROR} envelope carrying
     * {@code field} + {@code available} so the agent self-corrects.
     */
    @POST
    @Path("/query")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response executeAi(OssieAiQueryRequest req, @jakarta.ws.rs.QueryParam("format") String format) {
        // saiku#2322: aggregated result values require the aggregated tier. Before the try so
        // AiPolicyViolation reaches AiPolicyViolationMapper (403), not the generic catch (500).
        aiPolicyGuard.assertCanSend(org.saiku.service.olap.ai.AiDataKind.AGGREGATED_RESULT_VALUES);
        if (req != null) {
            // saiku#2540: the audit entry for this call carries the model.
            auditEnrichModel(req.getConnection(), req.getModel());
        }
        checkRawRows(req);
        try {
            if (req == null) {
                return badRequest("body", "request body required", List.of());
            }
            if (req.getConnection() == null || req.getConnection().isBlank()) {
                return badRequest("connection", "connection is required", List.of());
            }
            OssieModelDto semantic = visibleModel(req.getConnection());
            if (req.getModel() == null || req.getModel().isBlank()) {
                req.setModel(semantic.getName());
            } else if (!req.getModel().equalsIgnoreCase(semantic.getName())) {
                return badRequest(
                        "model",
                        "model '" + req.getModel() + "' does not match connection '" + req.getConnection()
                                + "' (its model is '" + semantic.getName() + "')",
                        List.of(semantic.getName()));
            }

            // 1. Validate against the schema. Schema built without warehouse-side sample values —
            //    the validator doesn't need them and skipping the connect-and-query saves a hop.
            OssieAiSchema schema = projector.project(req.getConnection(), semantic, null);
            validator.validate(req, schema);

            // 2. Translate the AI request into the internal OssieQueryModel the query service expects.
            OssieQueryModel internal = toInternal(req, semantic);

            // 3. Execute — reuse ThinQueryService's Ossie branch via a synthetic ThinQuery envelope.
            ThinQuery tq = new ThinQuery();
            tq.setName("ossie-ai-" + UUID.randomUUID().toString().substring(0, 8));
            tq.setQueryType("OSSIE");
            internal.setConnection(req.getConnection());
            internal.setModel(req.getModel());
            tq.setOssieQueryModel(internal);

            long t0 = System.currentTimeMillis();
            CellDataSet cds = ossieQueryService.execute(tq);
            long runtime = System.currentTimeMillis() - t0;

            if ("matrix".equalsIgnoreCase(format)) {
                Map<String, Object> body = toMatrixResponse(tq.getName(), runtime, cds, schema, req);
                return Response.ok(body).type(MediaType.APPLICATION_JSON).build();
            }
            OssieAiQueryResponse resp = toRecordsResponse(tq.getName(), runtime, cds, schema, req);
            return Response.ok(resp).type(MediaType.APPLICATION_JSON).build();
        } catch (OssieAiValidationException e) {
            return badRequest(e.getField(), e.getMessage(), e.getAvailable());
        } catch (IllegalArgumentException e) {
            return badRequest("body", e.getMessage(), List.of());
        } catch (Exception e) {
            log.error("Ossie AI query failed", e);
            return serverError("query", e);
        }
    }

    // -------------------------------------------------------------------
    // R5: /ask + /ask/health — natural-language ask layer
    // -------------------------------------------------------------------

    /**
     * Signals whether the ask layer is configured. Enabled when {@code askService.isConfigured()}
     * is true — the ClaudeDesktop-style UIs use this to hide the ask button on servers that
     * haven't wired an LLM key.
     */
    @GET
    @Path("/ask/health")
    @Produces(MediaType.APPLICATION_JSON)
    public Response askHealth() {
        Map<String, Object> body = new LinkedHashMap<>();
        boolean ok = askService != null && askService.isConfigured();
        body.put("configured", ok);
        body.put("provider", askService != null ? askService.describe() : "not wired");
        return Response.ok(body).type(MediaType.APPLICATION_JSON).build();
    }

    /**
     * Natural-language endpoint. Body: {@code {connection, model, question}}. The LLM produces a
     * JSON {@link OssieAiQueryRequest}; the resource executes it and returns the records with a
     * copy of the LLM's structured output so callers can trace what happened.
     */
    @POST
    @Path("/ask")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response ask(Map<String, Object> body) {
        // saiku#1459: same policy gate the MDX ask endpoints carry — this reaches the same paid LLM
        // provider and must not be a bypass surface for the AGGREGATED_RESULT_VALUES data policy.
        aiPolicyGuard.assertCanSend(org.saiku.service.olap.ai.AiDataKind.AGGREGATED_RESULT_VALUES);
        if (askService == null || !askService.isConfigured()) {
            return Response.status(Response.Status.SERVICE_UNAVAILABLE)
                    .entity(
                            Map.of(
                                    "error",
                                    "NOT_CONFIGURED",
                                    "message",
                                    "The Ossie ask layer is not configured. Set saiku.ai.ask.provider (anthropic|openai) and the matching API key."))
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        }
        if (body == null) return badRequest("body", "request body required", List.of());
        String connection = strOr(body.get("connection"));
        String modelName = strOr(body.get("model"));
        String question = strOr(body.get("question"));
        if (connection == null) return badRequest("connection", "connection is required", List.of());
        if (question == null) return badRequest("question", "question is required", List.of());

        // saiku#1459: cap request size + call rate before reaching the paid LLM provider, same as
        // /ai/ask. Extract the history contents up front so an oversize payload is rejected before
        // any model call.
        List<String> historyContents = new ArrayList<>();
        Object rawHistoryForSize = body.get("history");
        if (rawHistoryForSize instanceof List<?> hlist) {
            for (Object h : hlist) {
                if (h instanceof Map<?, ?> hmap) {
                    historyContents.add(strOr(hmap.get("content")));
                }
            }
        }
        org.saiku.web.security.ratelimit.AiAskGuard.Violation sizeViolation =
                org.saiku.web.security.ratelimit.AiAskGuard.checkSize(question, historyContents);
        if (sizeViolation != null) {
            return askLimitResponse(sizeViolation.isPayloadTooLarge() ? 413 : 400, sizeViolation.getMessage());
        }
        if (!askRateLimiter.tryAcquire(askRateKey())) {
            return askLimitResponse(
                    429,
                    "Too many AI ask requests — limit is " + askRateLimiter.getMaxCalls() + " per "
                            + (askRateLimiter.getWindowMs() / 1000) + "s. Please retry shortly.");
        }
        // saiku#2529: the daily cost budget gates this endpoint too — it was limiter-only, so the
        // budget's per-user and instance ceilings never applied to the Ossie ask surface.
        org.saiku.web.security.ratelimit.AiCostBudget.Denial budgetDenial =
                aiCostBudget.tryStartCall(budgetPrincipal());
        if (budgetDenial != org.saiku.web.security.ratelimit.AiCostBudget.Denial.ALLOWED) {
            return askLimitResponse(429, aiCostBudget.clientReason(budgetDenial));
        }
        // #1398 — optional history: [{role, content}] for multi-turn conversations.
        // saiku#1918 (17c, CWE-74): `role` is a closed enum, not free text. It used to be forwarded
        // to the provider verbatim, and on an OpenAI-compatible endpoint a role:"system" turn IS a
        // system prompt — appended after this service's own guardrails, so the client got the last
        // word on the model's instructions. Refused here, alongside the other shape guards and
        // BEFORE any model or warehouse work, so the caller gets a real 400 listing the legal
        // values. OssieAiAskService.ChatTurn#wireRole() is the second line of defence for every
        // other caller.
        List<org.saiku.service.ossie.ai.OssieAiAskService.ChatTurn> history = new ArrayList<>();
        Object rawHistory = body.get("history");
        if (rawHistory instanceof List<?> hlist) {
            for (int hi = 0; hi < hlist.size(); hi++) {
                if (hlist.get(hi) instanceof Map<?, ?> hmap) {
                    String role = strOr(hmap.get("role"));
                    String content = strOr(hmap.get("content"));
                    if (role == null || content == null) continue;
                    if (!isAllowedOssieRole(role)) {
                        return badRequest(
                                "history",
                                "history[" + hi + "].role must be 'user' or 'assistant'; got '" + role + "'.",
                                List.of("user", "assistant"));
                    }
                    history.add(new org.saiku.service.ossie.ai.OssieAiAskService.ChatTurn(role, content));
                }
            }
        }
        try {
            OssieModelDto semantic = visibleModel(connection);
            if (modelName == null || modelName.isBlank()) modelName = semantic.getName();
            // saiku#2324 — same role scoping as GET /schema: denied fields (and their sample
            // values) must not reach the LLM prompt, and samples honour the row predicates.
            Set<String> callerRoles = Set.copyOf(SessionRoles.currentRoles());
            OssieAiSchema schema =
                    projector.project(connection, semantic, openWarehouseConnection(connection), callerRoles);

            org.saiku.service.ossie.ai.OssieAiAskService.AskResult ar =
                    askService.ask(question, schema, connection, modelName, history);
            // saiku#2529: the ask reached the provider — charge the budget. AskResult does not
            // carry the provider's usage report, so this is the nominal unpriced charge (the
            // per-minute limiter and the call ceiling still bound the spend).
            if (ar.error() == null) {
                aiCostBudget.recordUnpricedCall(budgetPrincipal());
            }
            if (ar.error() != null) {
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("error", "ASK_FAILED");
                // saiku#1920: the provider's own error text and raw completion are NOT
                // echoed. They carry vendor request ids, quota state, masked key fragments
                // and — for a content-policy refusal — an echo of the prompt. The detail is
                // in the server log; the caller gets a stable, generic reason.
                log.warn("Ossie AI ask rejected by the provider: {}", ar.error());
                err.put("message", "the AI provider could not answer that question");
                return Response.status(Response.Status.BAD_REQUEST)
                        .entity(err)
                        .type(MediaType.APPLICATION_JSON)
                        .build();
            }
            OssieAiQueryRequest req = ar.request();
            checkRawRows(req);
            long t0 = System.currentTimeMillis();
            OssieAiQueryResponse resp = runInternalQuery(req, t0);
            Map<String, Object> wrapped = new LinkedHashMap<>();
            wrapped.put("question", question);
            wrapped.put("connection", connection);
            wrapped.put("model", modelName);
            wrapped.put("queryUsed", req);
            // saiku#1920: rawLlmResponse dropped — the vendor completion can echo prompt
            // content and sample values back at the caller. The parsed request + response
            // above are the useful, non-leaky contract.
            wrapped.put("response", resp);
            return Response.ok(wrapped).type(MediaType.APPLICATION_JSON).build();
        } catch (OssieAiValidationException e) {
            return badRequest(e.getField(), e.getMessage(), e.getAvailable());
        } catch (org.saiku.service.olap.ai.AiPolicyViolation e) {
            throw e;
        } catch (Exception e) {
            // saiku#1920: JDBC/warehouse exception text names the driver, the URL, the
            // schema and sometimes the failing SQL — none of which belongs in a client
            // response. Log it in full, return a generic reason.
            return serverError("ask", e);
        }
    }

    private static String strOr(Object v) {
        if (v == null) return null;
        String s = v.toString();
        return s.isBlank() ? null : s;
    }

    /**
     * saiku#1918 (17c): the closed set of conversation roles the ask surface accepts. Case- and
     * whitespace-insensitive so a chat UI that sends {@code "User"} still works; anything else is
     * refused rather than coerced, so the caller learns their history shape is wrong instead of
     * silently having one of their turns reinterpreted.
     */
    private static boolean isAllowedOssieRole(String role) {
        if (role == null) return false;
        String r = role.trim();
        return "user".equalsIgnoreCase(r) || "assistant".equalsIgnoreCase(r);
    }

    // -------------------------------------------------------------------
    // R4: /anomaly, /forecast, /row-detail
    // -------------------------------------------------------------------

    /**
     * Anomaly detection over an Ossie query. Runs the query, extracts each metric series along
     * the requested time axis, applies the selected detector, and attaches
     * {@code anomaly:{score, expected, direction}} to each flagged cell.
     */
    @POST
    @Path("/anomaly")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response detectAnomalies(org.saiku.service.ossie.ai.OssieAiAnomalyRequest body) {
        // saiku#2322: anomaly series carry aggregated values — aggregated tier or higher.
        aiPolicyGuard.assertCanSend(org.saiku.service.olap.ai.AiDataKind.AGGREGATED_RESULT_VALUES);
        checkRawRows(body == null ? null : body.getQuery());
        long start = System.currentTimeMillis();
        try {
            if (body == null) return badRequest("body", "request body required", List.of());
            if (body.getQuery() == null) {
                return badRequest("query", "query (OssieAiQueryRequest) is required", List.of());
            }
            if (body.getTimeAxis() == null || body.getTimeAxis().isBlank()) {
                return badRequest("timeAxis", "timeAxis (dataset.field key) is required", List.of());
            }
            org.saiku.service.olap.ai.anomaly.AnomalyDetector detector;
            try {
                detector = org.saiku.service.olap.ai.anomaly.AnomalyDetectors.forMethod(body.getMethod());
            } catch (org.saiku.service.olap.ai.AiValidationException e) {
                return badRequest(e.getField(), e.getMessage(), e.getAvailable());
            }
            double threshold = body.getThreshold() != null ? body.getThreshold() : detector.defaultThreshold();
            if (threshold <= 0 || Double.isNaN(threshold) || Double.isInfinite(threshold)) {
                return badRequest("threshold", "threshold must be a positive number", List.of());
            }
            OssieAiQueryRequest qreq = body.getQuery();
            // Validate timeAxis against schema + query shape (#1399) before we execute — the
            // augmenter would silently sort by a phantom key otherwise.
            OssieModelDto anomSemantic = visibleModel(qreq.getConnection());
            if (qreq.getModel() == null || qreq.getModel().isBlank()) qreq.setModel(anomSemantic.getName());
            OssieAiSchema anomSchema = projector.project(qreq.getConnection(), anomSemantic, null);
            validator.validateTimeAxis(body.getTimeAxis(), qreq, anomSchema);
            OssieAiQueryResponse resp = runInternalQuery(qreq, start);
            org.saiku.service.ossie.ai.OssieAiAnomalyAugmenter.augment(resp, detector, threshold, body.getTimeAxis());
            return Response.ok(resp).type(MediaType.APPLICATION_JSON).build();
        } catch (OssieAiValidationException e) {
            return badRequest(e.getField(), e.getMessage(), e.getAvailable());
        } catch (Exception e) {
            log.error("Ossie AI anomaly failed", e);
            return serverError("anomaly detection", e);
        }
    }

    /**
     * Forecast projections over an Ossie query. Runs the query, extracts each metric series
     * along the requested time axis, and returns projected points + confidence intervals in the
     * top-level {@code forecast} block.
     */
    @POST
    @Path("/forecast")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response forecast(org.saiku.service.ossie.ai.OssieAiForecastRequest body) {
        // saiku#2322: forecast series carry aggregated values — aggregated tier or higher.
        aiPolicyGuard.assertCanSend(org.saiku.service.olap.ai.AiDataKind.AGGREGATED_RESULT_VALUES);
        checkRawRows(body == null ? null : body.getQuery());
        long start = System.currentTimeMillis();
        try {
            if (body == null) return badRequest("body", "request body required", List.of());
            if (body.getQuery() == null) {
                return badRequest("query", "query (OssieAiQueryRequest) is required", List.of());
            }
            if (body.getTimeAxis() == null || body.getTimeAxis().isBlank()) {
                return badRequest("timeAxis", "timeAxis (dataset.field key) is required", List.of());
            }
            org.saiku.service.olap.ai.forecast.Forecaster forecaster;
            try {
                forecaster = org.saiku.service.olap.ai.forecast.Forecasters.forMethod(body.getMethod());
            } catch (org.saiku.service.olap.ai.AiValidationException e) {
                return badRequest(e.getField(), e.getMessage(), e.getAvailable());
            }
            int horizon = body.getHorizon() != null ? body.getHorizon() : 4;
            if (horizon <= 0 || horizon > 200) {
                return badRequest("horizon", "horizon must be 1..200", List.of());
            }
            double confidence = body.getInterval() != null ? body.getInterval() : 0.95;
            if (confidence <= 0 || confidence >= 1) {
                return badRequest("interval", "interval must be in (0,1)", List.of());
            }
            OssieAiQueryRequest fqreq = body.getQuery();
            // Validate timeAxis (#1399) before we execute.
            OssieModelDto fSemantic = visibleModel(fqreq.getConnection());
            if (fqreq.getModel() == null || fqreq.getModel().isBlank()) fqreq.setModel(fSemantic.getName());
            OssieAiSchema fSchema = projector.project(fqreq.getConnection(), fSemantic, null);
            validator.validateTimeAxis(body.getTimeAxis(), fqreq, fSchema);
            OssieAiQueryResponse resp = runInternalQuery(fqreq, start);
            org.saiku.service.ossie.ai.OssieAiForecastAugmenter.augment(
                    resp, forecaster, horizon, confidence, body.getTimeAxis());
            return Response.ok(resp).type(MediaType.APPLICATION_JSON).build();
        } catch (OssieAiValidationException e) {
            return badRequest(e.getField(), e.getMessage(), e.getAvailable());
        } catch (Exception e) {
            log.error("Ossie AI forecast failed", e);
            return serverError("forecast", e);
        }
    }

    /**
     * Row-detail (Ossie's answer to MDX drillthrough). Re-runs the shelf state with the values
     * shelf emptied so the executor emits a raw rowset instead of an aggregate. LIMIT is
     * capped at {@code maxrows} (default 100, max 10_000) to keep this endpoint bounded.
     */
    @POST
    @Path("/row-detail")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response rowDetail(OssieAiQueryRequest req, @jakarta.ws.rs.QueryParam("maxrows") Integer maxrows) {
        // saiku#2322: row-detail is Ossie's drillthrough — RAW_ROW_DATA needs the full tier,
        // exactly as MDX /ai/drillthrough does (AiQueryResource.java:2615).
        aiPolicyGuard.assertCanSend(org.saiku.service.olap.ai.AiDataKind.RAW_ROW_DATA);
        if (req != null) {
            // saiku#2540: the audit entry for this call carries the model.
            auditEnrichModel(req.getConnection(), req.getModel());
        }
        try {
            if (req == null) return badRequest("body", "request body required", List.of());
            if (req.getConnection() == null) {
                return badRequest("connection", "connection is required", List.of());
            }
            int cap = maxrows == null ? 100 : Math.max(1, Math.min(maxrows, MAX_RAW_ROWS));
            // Force the raw-rowset shape: keep the dim fields on rows/columns, strip metrics,
            // apply the row-detail cap.
            req.setValues(new ArrayList<>());
            req.setLimit(cap);
            OssieModelDto semantic = visibleModel(req.getConnection());
            if (req.getModel() == null || req.getModel().isBlank()) req.setModel(semantic.getName());
            OssieAiSchema schema = projector.project(req.getConnection(), semantic, null);
            validator.validate(req, schema);

            OssieQueryModel internal = toInternal(req, semantic);
            ThinQuery tq = new ThinQuery();
            tq.setName("ossie-ai-rowdetail-" + UUID.randomUUID().toString().substring(0, 8));
            tq.setQueryType("OSSIE");
            internal.setConnection(req.getConnection());
            internal.setModel(req.getModel());
            tq.setOssieQueryModel(internal);
            long t0 = System.currentTimeMillis();
            CellDataSet cds = ossieQueryService.execute(tq);
            long runtime = System.currentTimeMillis() - t0;
            OssieAiQueryResponse resp = toRecordsResponse(tq.getName(), runtime, cds, schema, req);
            resp.getMeta().setTruncated(resp.getRecords().size() >= cap);
            return Response.ok(resp).type(MediaType.APPLICATION_JSON).build();
        } catch (OssieAiValidationException e) {
            return badRequest(e.getField(), e.getMessage(), e.getAvailable());
        } catch (Exception e) {
            log.error("Ossie AI row-detail failed", e);
            return serverError("row-detail", e);
        }
    }

    /**
     * Shared internal-query runner used by /anomaly and /forecast — validates, executes, and
     * produces a records-format response ready for augmentation.
     */
    private OssieAiQueryResponse runInternalQuery(OssieAiQueryRequest req, long start) throws Exception {
        // saiku#2322: belt-and-braces gate for any future caller of this shared executor.
        aiPolicyGuard.assertCanSend(org.saiku.service.olap.ai.AiDataKind.AGGREGATED_RESULT_VALUES);
        if (req.getConnection() == null) {
            throw new OssieAiValidationException("query.connection", "connection is required", List.of());
        }
        OssieModelDto semantic = visibleModel(req.getConnection());
        if (req.getModel() == null || req.getModel().isBlank()) req.setModel(semantic.getName());
        OssieAiSchema schema = projector.project(req.getConnection(), semantic, null);
        validator.validate(req, schema);
        OssieQueryModel internal = toInternal(req, semantic);
        ThinQuery tq = new ThinQuery();
        tq.setName("ossie-ai-" + UUID.randomUUID().toString().substring(0, 8));
        tq.setQueryType("OSSIE");
        internal.setConnection(req.getConnection());
        internal.setModel(req.getModel());
        tq.setOssieQueryModel(internal);
        CellDataSet cds = ossieQueryService.execute(tq);
        long runtime = System.currentTimeMillis() - start;
        return toRecordsResponse(tq.getName(), runtime, cds, schema, req);
    }

    // -------------------------------------------------------------------
    // Async — /query/execute-async, /query/status/{id}, /query/result/{id}, DELETE /query/{id}
    // -------------------------------------------------------------------

    /**
     * Submit a shelf-state query for background execution. Validation runs synchronously so 400s
     * come back immediately; execution runs on the {@link OssieAsyncQueryService}'s pool.
     */
    @POST
    @Path("/query/execute-async")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response executeAsync(OssieAiQueryRequest req) {
        // saiku#2322: async submit is the same data-return surface as the sync /query — gate it
        // here so a policy that forbids aggregated values can't be walked around via execute-async.
        aiPolicyGuard.assertCanSend(org.saiku.service.olap.ai.AiDataKind.AGGREGATED_RESULT_VALUES);
        checkRawRows(req);
        if (asyncQueryService == null) {
            return error("async service not configured");
        }
        try {
            if (req == null || req.getConnection() == null) {
                return badRequest("connection", "connection is required", List.of());
            }
            OssieModelDto semantic = visibleModel(req.getConnection());
            if (req.getModel() == null || req.getModel().isBlank()) req.setModel(semantic.getName());
            // saiku#2323 (CWE-863) — validate against the role-filtered model, same as the AI
            // schema endpoint, so a field/metric the caller's roles deny is rejected with the
            // VALIDATION_ERROR envelope at submit time instead of failing (or, worse, succeeding
            // unscoped) on the worker.
            OssieAiSchema schema = projector.project(req.getConnection(), semantic, null);
            validator.validate(req, schema);
            OssieQueryModel internal = toInternal(req, semantic);
            ThinQuery tq = new ThinQuery();
            tq.setName("ossie-ai-" + UUID.randomUUID().toString().substring(0, 8));
            tq.setQueryType("OSSIE");
            internal.setConnection(req.getConnection());
            internal.setModel(req.getModel());
            tq.setOssieQueryModel(internal);
            OssieAsyncQueryService.Handle h = asyncQueryService.submit(tq, currentPrincipal());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("queryId", h.getId());
            body.put("status", h.getStatus().name());
            return Response.status(Response.Status.ACCEPTED)
                    .entity(body)
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        } catch (OssieAiValidationException e) {
            return badRequest(e.getField(), e.getMessage(), e.getAvailable());
        } catch (OssieAsyncQueryService.TooManyQueriesException e) {
            return Response.status(429)
                    .entity(Map.of("status", "RATE_LIMITED", "error", e.getMessage()))
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        } catch (Exception e) {
            log.error("Ossie AI async submit failed", e);
            return serverError("submit", e);
        }
    }

    @GET
    @Path("/query/status/{queryId}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response asyncStatus(@PathParam("queryId") String queryId) {
        if (asyncQueryService == null) return error("async service not configured");
        OssieAsyncQueryService.Handle h = asyncQueryService.getOwned(queryId, currentPrincipal(), currentUserIsAdmin());
        if (h == null) return Response.status(Response.Status.NOT_FOUND).build();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("queryId", queryId);
        body.put("status", h.getStatus().name());
        if (h.getErrorMessage() != null) body.put("error", h.getErrorMessage());
        return Response.ok(body).type(MediaType.APPLICATION_JSON).build();
    }

    @GET
    @Path("/query/result/{queryId}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response asyncResult(
            @PathParam("queryId") String queryId, @jakarta.ws.rs.QueryParam("format") String format) {
        // saiku#2322: the stored result is aggregated data like any other — and gating the fetch
        // too means a policy tightened between submit and fetch (restart with a new env) still
        // fails closed.
        aiPolicyGuard.assertCanSend(org.saiku.service.olap.ai.AiDataKind.AGGREGATED_RESULT_VALUES);
        if (asyncQueryService == null) return error("async service not configured");
        OssieAsyncQueryService.Handle h = asyncQueryService.getOwned(queryId, currentPrincipal(), currentUserIsAdmin());
        if (h == null) return Response.status(Response.Status.NOT_FOUND).build();
        if (h.getQuery() != null && h.getQuery().getOssieQueryModel() != null) {
            checkRawRows(translateBackToAiRequest(h.getQuery().getOssieQueryModel()));
        }
        switch (h.getStatus()) {
            case PENDING:
            case RUNNING:
                Map<String, Object> pending = new LinkedHashMap<>();
                pending.put("queryId", queryId);
                pending.put("status", h.getStatus().name());
                return Response.status(Response.Status.ACCEPTED)
                        .entity(pending)
                        .type(MediaType.APPLICATION_JSON)
                        .build();
            case FAILED:
            case CANCELLED:
                Map<String, Object> fail = new LinkedHashMap<>();
                fail.put("queryId", queryId);
                fail.put("status", h.getStatus().name());
                fail.put(
                        "error",
                        h.getErrorMessage() != null
                                ? h.getErrorMessage()
                                : h.getStatus().name());
                return Response.ok(fail).type(MediaType.APPLICATION_JSON).build();
            case DONE:
                try {
                    CellDataSet cds = h.getResult();
                    long runtime = h.getCompletedAt() != null && h.getSubmittedAt() != null
                            ? java.time.Duration.between(h.getSubmittedAt(), h.getCompletedAt())
                                    .toMillis()
                            : 0L;
                    OssieAiQueryRequest submitted =
                            translateBackToAiRequest(h.getQuery().getOssieQueryModel());
                    OssieModelDto semantic = visibleModel(submitted.getConnection());
                    OssieAiSchema schema = projector.project(submitted.getConnection(), semantic, null);
                    if ("matrix".equalsIgnoreCase(format)) {
                        Map<String, Object> matrix = toMatrixResponse(queryId, runtime, cds, schema, submitted);
                        return Response.ok(matrix)
                                .type(MediaType.APPLICATION_JSON)
                                .build();
                    }
                    OssieAiQueryResponse resp = toRecordsResponse(queryId, runtime, cds, schema, submitted);
                    return Response.ok(resp).type(MediaType.APPLICATION_JSON).build();
                } catch (Exception e) {
                    log.error("async result serialisation failed for {}", queryId, e);
                    return error("result serialisation failed");
                }
            default:
                return error("unexpected status: " + h.getStatus());
        }
    }

    @jakarta.ws.rs.DELETE
    @Path("/query/{queryId}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response asyncCancel(@PathParam("queryId") String queryId) {
        if (asyncQueryService == null) return error("async service not configured");
        boolean ok = asyncQueryService.cancel(queryId, currentPrincipal(), currentUserIsAdmin());
        if (!ok) return Response.status(Response.Status.NOT_FOUND).build();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("queryId", queryId);
        body.put("status", "CANCELLED");
        return Response.ok(body).type(MediaType.APPLICATION_JSON).build();
    }

    /**
     * Rehydrate the AI-facing request from the internal ThinQuery so async result serialisation
     * can label columns the same way sync serialisation does. Same-order fields; we don't lose
     * anything here because the AI → internal translation is 1:1.
     */
    private OssieAiQueryRequest translateBackToAiRequest(OssieQueryModel internal) {
        OssieAiQueryRequest req = new OssieAiQueryRequest();
        req.setConnection(internal.getConnection());
        req.setModel(internal.getModel());
        for (OssieQueryModel.FieldRef r : internal.getRows()) {
            OssieAiQueryRequest.FieldRef out = new OssieAiQueryRequest.FieldRef();
            out.setDataset(r.getDataset());
            out.setField(r.getField());
            req.getRows().add(out);
        }
        for (OssieQueryModel.FieldRef c : internal.getColumns()) {
            OssieAiQueryRequest.FieldRef out = new OssieAiQueryRequest.FieldRef();
            out.setDataset(c.getDataset());
            out.setField(c.getField());
            req.getColumns().add(out);
        }
        for (OssieQueryModel.MetricRef v : internal.getValues()) {
            OssieAiQueryRequest.MetricRef out = new OssieAiQueryRequest.MetricRef();
            out.setMetric(v.getMetric());
            out.setAggregation(v.getAggregation());
            req.getValues().add(out);
        }
        req.setLimit(internal.getLimit());
        return req;
    }

    /** Current Spring Security principal name, or null if unauthenticated. */
    private String currentPrincipal() {
        org.springframework.security.core.Authentication auth =
                org.springframework.security.core.context.SecurityContextHolder.getContext()
                        .getAuthentication();
        if (auth == null) return null;
        return auth.getName();
    }

    /** Whether the current caller has ROLE_ADMIN. Used by async ownership checks. */
    private boolean currentUserIsAdmin() {
        org.springframework.security.core.Authentication auth =
                org.springframework.security.core.context.SecurityContextHolder.getContext()
                        .getAuthentication();
        if (auth == null) return false;
        for (org.springframework.security.core.GrantedAuthority ga : auth.getAuthorities()) {
            if ("ROLE_ADMIN".equals(ga.getAuthority())) return true;
        }
        return false;
    }

    // -------------------------------------------------------------------
    // POST /query/preview  — compile to SQL without executing
    // -------------------------------------------------------------------

    /**
     * Validate + translate the request into SQL without executing it. Same self-correcting
     * VALIDATION_ERROR envelope as {@code POST /query} when a name is wrong. Response:
     *
     * <pre>{@code
     * { queryId: "ossie-ai-...", status: "PREVIEW", generatedSql: "SELECT ..." }
     * }</pre>
     *
     * <p>Uses {@link OssieQueryService#previewSql} which runs the same translator the executor
     * runs — so what you see here is 1:1 what {@code POST /query} would dispatch.
     */
    @POST
    @Path("/query/preview")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response previewAi(OssieAiQueryRequest req) {
        // saiku#2322: preview returns generated SQL, no data — schema-only tier, recorded for
        // symmetry with the MDX preview gate.
        aiPolicyGuard.assertCanSend(org.saiku.service.olap.ai.AiDataKind.SCHEMA_METADATA);
        if (req != null) {
            // saiku#2540: the audit entry for this call carries the model.
            auditEnrichModel(req.getConnection(), req.getModel());
        }
        try {
            if (req == null) {
                return badRequest("body", "request body required", List.of());
            }
            if (req.getConnection() == null || req.getConnection().isBlank()) {
                return badRequest("connection", "connection is required", List.of());
            }
            OssieModelDto semantic = visibleModel(req.getConnection());
            if (req.getModel() == null || req.getModel().isBlank()) req.setModel(semantic.getName());
            OssieAiSchema schema = projector.project(req.getConnection(), semantic, null);
            validator.validate(req, schema);

            OssieQueryModel internal = toInternal(req, semantic);
            String sql = ossieQueryService.previewSql(internal);

            String previewId =
                    "ossie-ai-preview-" + UUID.randomUUID().toString().substring(0, 8);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("queryId", previewId);
            body.put("status", "PREVIEW");
            body.put("generatedSql", sql);
            return Response.ok(body).type(MediaType.APPLICATION_JSON).build();
        } catch (OssieAiValidationException e) {
            return badRequest(e.getField(), e.getMessage(), e.getAvailable());
        } catch (IllegalArgumentException e) {
            return badRequest("body", e.getMessage(), List.of());
        } catch (Exception e) {
            log.error("Ossie AI query preview failed", e);
            return serverError("preview", e);
        }
    }

    // -------------------------------------------------------------------
    // GET /values/search — substring match over distinct field values
    // -------------------------------------------------------------------

    /**
     * Substring lookup of distinct values on a field. Ossie counterpart of MDX's
     * {@code /ai/members/search}. Runs a {@code SELECT DISTINCT <field> FROM <src>
     * WHERE <field> LIKE '%q%' LIMIT n} on the warehouse and returns whatever matches.
     *
     * <p>Query params:
     *
     * <ul>
     *   <li>{@code connection} (required) — Ossie connection name.
     *   <li>{@code model} (optional) — model name; defaults to the connection's model.
     *   <li>{@code dataset} (required) — dataset containing the field.
     *   <li>{@code field} (required) — field to search.
     *   <li>{@code q} (optional) — substring to filter by; omit for the first N values.
     *   <li>{@code limit} (optional, default 20, max 200) — cap on returned matches.
     * </ul>
     */
    @GET
    @Path("/values/search")
    @Produces(MediaType.APPLICATION_JSON)
    public Response searchValues(
            @jakarta.ws.rs.QueryParam("connection") String connectionName,
            @jakarta.ws.rs.QueryParam("model") String modelName,
            @jakarta.ws.rs.QueryParam("dataset") String datasetName,
            @jakarta.ws.rs.QueryParam("field") String fieldName,
            @jakarta.ws.rs.QueryParam("q") String q,
            @jakarta.ws.rs.QueryParam("limit") Integer limit) {
        // saiku#2322: distinct-value search is SAMPLE_MEMBERS (PII-filtered upstream by the
        // field skip below) — allowed under schema-only, asserted so the kind is enforced and
        // audited consistently with MDX /ai/members/search.
        aiPolicyGuard.assertCanSend(org.saiku.service.olap.ai.AiDataKind.SAMPLE_MEMBERS);
        try {
            if (connectionName == null || connectionName.isBlank()) {
                return badRequest("connection", "connection is required", List.of());
            }
            if (datasetName == null || datasetName.isBlank()) {
                return badRequest("dataset", "dataset is required", List.of());
            }
            if (fieldName == null || fieldName.isBlank()) {
                return badRequest("field", "field is required", List.of());
            }
            int cap = limit == null ? 20 : Math.max(1, Math.min(limit, 200));

            OssieModelDto semantic = visibleModel(connectionName);
            if (modelName != null && !modelName.isBlank() && !modelName.equalsIgnoreCase(semantic.getName())) {
                return badRequest("model", "unknown model '" + modelName + "'", List.of(semantic.getName()));
            }
            // saiku#2324 — resolve the field from the caller's role-filtered view (a denied field
            // is "unknown", same as in GET /schema) and scope the query to their row predicates.
            Set<String> callerRoles = Set.copyOf(SessionRoles.currentRoles());
            OssieRoleContext roleContext = OssieRoleContext.resolve(callerRoles, semantic);
            OssieModelDto.Dataset ds = null;
            for (OssieModelDto.Dataset d : semantic.getDatasets()) {
                if (d.getName().equalsIgnoreCase(datasetName)) {
                    ds = d;
                    break;
                }
            }
            if (ds == null) {
                List<String> avail = new ArrayList<>();
                for (OssieModelDto.Dataset d : semantic.getDatasets()) avail.add(d.getName());
                return badRequest("dataset", "unknown dataset '" + datasetName + "'", avail);
            }
            OssieModelDto.Field field = null;
            for (OssieModelDto.Field f : ds.getFields()) {
                if (f.isPii()) continue; // PII: same policy as schema view — cannot search across masked fields.
                if (f.getName().equalsIgnoreCase(fieldName)) {
                    field = f;
                    break;
                }
            }
            if (field == null) {
                List<String> avail = new ArrayList<>();
                for (OssieModelDto.Field f : ds.getFields()) if (!f.isPii()) avail.add(f.getName());
                return badRequest(
                        "field", "unknown field '" + fieldName + "' on dataset '" + ds.getName() + "'", avail);
            }

            Connection jdbc = openWarehouseConnection(connectionName);
            if (jdbc == null) {
                return error("could not open warehouse connection for '" + connectionName + "'");
            }
            List<String> matches =
                    runValuesSearch(jdbc, ds, field, q, cap, roleContext.combinedRowPredicateFor(ds.getName()));
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("connection", connectionName);
            body.put("model", semantic.getName());
            body.put("dataset", ds.getName());
            body.put("field", field.getName());
            body.put("q", q);
            body.put("limit", cap);
            body.put("matches", matches);
            return Response.ok(body).type(MediaType.APPLICATION_JSON).build();
        } catch (IllegalArgumentException e) {
            return badRequest("body", e.getMessage(), List.of());
        } catch (Exception e) {
            log.error("Ossie AI values-search failed", e);
            return serverError("values-search", e);
        }
    }

    static List<String> runValuesSearch(
            Connection jdbc,
            OssieModelDto.Dataset ds,
            OssieModelDto.Field field,
            String q,
            int cap,
            String rowPredicate)
            throws Exception {
        // Ossie's Calcite schema exposes tables under their DATASET name (e.g. "payer"), not
        // their raw source name (e.g. "DIM_PAYER"). Quote it so caseSensitive=false doesn't
        // matter; column stays unquoted so we get the same case-insensitive resolution the
        // projector's sample-value query relies on.
        String src = "\"" + ds.getName() + "\"";
        String col = field.getName();
        String sql = buildValuesSearchSql(col, src, q, cap, rowPredicate);
        List<String> out = new ArrayList<>();
        // saiku#2319 — the search term is a bind parameter, never part of the SQL text.
        try (java.sql.PreparedStatement ps = jdbc.prepareStatement(sql)) {
            if (q != null && !q.isBlank()) {
                ps.setString(1, likePattern(q));
            }
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Object v = rs.getObject(1);
                    out.add(v == null ? null : String.valueOf(v));
                }
            }
        }
        return out;
    }

    /**
     * Build the DISTINCT-value SELECT emitted by {@code /ai/ossie/values/search}. Package-private
     * so the SQL construction is testable in isolation from the JDBC path.
     *
     * <p>saiku#2319 — the search term is NOT part of the returned SQL: it is a {@code ?} bind
     * parameter (see {@link #likePattern}). It used to be hand-escaped by quote-doubling, which
     * is not enough on MySQL/MariaDB: Calcite pushes the filter down to the warehouse and
     * re-emits the literal through the warehouse dialect, which does not escape backslashes, so
     * {@code \'} broke out of the literal. {@code col} and {@code src} are validated against
     * the model before we get here.
     */
    static String buildValuesSearchSql(String col, String src, String q, int cap) {
        return buildValuesSearchSql(col, src, q, cap, null);
    }

    /**
     * As above, ANDed with the caller's combined {@code saiku.roles} row predicate (saiku#2324)
     * when one applies. The predicate is operator-authored model YAML, not caller input, and is
     * parenthesised so an OR inside it cannot widen the {@code LIKE} filter.
     */
    static String buildValuesSearchSql(String col, String src, String q, int cap, String rowPredicate) {
        String scope = rowPredicate == null ? null : "(" + rowPredicate + ")";
        if (q == null || q.isBlank()) {
            return "SELECT DISTINCT " + col + " FROM " + src + (scope == null ? "" : " WHERE " + scope) + " LIMIT "
                    + cap;
        }
        return "SELECT DISTINCT " + col + " FROM " + src + " WHERE " + (scope == null ? "" : scope + " AND ")
                + "UPPER(CAST(" + col + " AS VARCHAR)) LIKE ? ESCAPE '" + LIKE_ESCAPE + "' LIMIT " + cap;
    }

    /**
     * Escape character for the values-search {@code LIKE}. Ossie 0.2.0 pushes LIKE down without a
     * default escape character (a typed {@code \%} is no longer an escape), so the SQL names one
     * and {@link #likePattern} escapes the term with it.
     */
    private static final char LIKE_ESCAPE = '!';

    /**
     * The bound {@code LIKE} pattern for a search term: case-folded, substring match. The term's
     * own {@code %}, {@code _} and escape character are escaped, so they match literally.
     */
    static String likePattern(String q) {
        StringBuilder escaped = new StringBuilder(q.length() + 8);
        for (int i = 0; i < q.length(); i++) {
            char c = q.charAt(i);
            if (c == '%' || c == '_' || c == LIKE_ESCAPE) escaped.append(LIKE_ESCAPE);
            escaped.append(c);
        }
        return "%" + escaped.toString().toUpperCase(java.util.Locale.ROOT) + "%";
    }

    // -------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------

    /**
     * Translate the AI-shaped request into the internal {@link OssieQueryModel} the query
     * service and translator work with. One-to-one field mapping — no rewrites; the AI request
     * shape is a strict subset of the internal shape.
     */
    private OssieQueryModel toInternal(OssieAiQueryRequest req, OssieModelDto semantic) {
        OssieQueryModel m = new OssieQueryModel();
        m.setConnection(req.getConnection());
        m.setModel(req.getModel());
        // Fact dataset lookup — first fact_ dataset else first dataset.
        String fact = null;
        for (OssieModelDto.Dataset ds : semantic.getDatasets()) {
            if (ds.getName().toLowerCase().startsWith("fact")) {
                fact = ds.getName();
                break;
            }
        }
        if (fact == null && !semantic.getDatasets().isEmpty()) {
            fact = semantic.getDatasets().get(0).getName();
        }
        m.setFactDataset(fact);
        for (OssieAiQueryRequest.FieldRef r : req.getRows()) {
            m.getRows().add(field(r));
        }
        for (OssieAiQueryRequest.FieldRef c : req.getColumns()) {
            m.getColumns().add(field(c));
        }
        for (OssieAiQueryRequest.MetricRef v : req.getValues()) {
            OssieQueryModel.MetricRef mr = new OssieQueryModel.MetricRef();
            mr.setMetric(v.getMetric());
            mr.setAggregation(v.getAggregation());
            m.getValues().add(mr);
        }
        for (OssieAiQueryRequest.FilterExpr f : req.getFilters()) {
            OssieQueryModel.FilterExpr fe = new OssieQueryModel.FilterExpr();
            fe.setDataset(f.getDataset());
            fe.setField(f.getField());
            fe.setOp(f.getOp());
            fe.setValue(f.getValue());
            fe.setValues(f.getValues());
            m.getFilters().add(fe);
        }
        for (OssieAiQueryRequest.SortRef s : req.getSorts()) {
            OssieQueryModel.SortRef sr = new OssieQueryModel.SortRef();
            sr.setMetric(s.getMetric());
            sr.setDataset(s.getDataset());
            sr.setField(s.getField());
            sr.setDirection(s.getDirection());
            m.getSorts().add(sr);
        }
        m.setLimit(req.getLimit());
        return m;
    }

    private OssieQueryModel.FieldRef field(OssieAiQueryRequest.FieldRef ref) {
        OssieQueryModel.FieldRef f = new OssieQueryModel.FieldRef();
        f.setDataset(ref.getDataset());
        f.setField(ref.getField());
        return f;
    }

    /**
     * Project the executor's {@link CellDataSet} into records-format response. Column order:
     * row-shelf fields, then column-shelf fields, then metrics — matches the header order the
     * translator emits.
     */
    @SuppressWarnings("StringConcatenationInLoop")
    private OssieAiQueryResponse toRecordsResponse(
            String queryId, long runtime, CellDataSet cds, OssieAiSchema schema, OssieAiQueryRequest req) {
        OssieAiQueryResponse out = new OssieAiQueryResponse();
        out.setQueryId(queryId);
        out.setRuntime(runtime);

        if (cds == null || cds.getCellSetHeaders() == null || cds.getCellSetHeaders().length == 0) {
            out.getMeta().setRowCount(0);
            return out;
        }
        AbstractBaseCell[] header = cds.getCellSetHeaders()[0];
        int nRows = req.getRows().size();
        int nCols = req.getColumns().size();
        int nDims = nRows + nCols;
        // Build column descriptors from the request shape (not the header) so we get metric
        // metadata (aggregation kind, unit) alongside the dimension keys.
        int dimIdx = 0;
        for (OssieAiQueryRequest.FieldRef r : req.getRows()) {
            OssieAiQueryResponse.Column col = new OssieAiQueryResponse.Column(
                    r.getDataset() + "." + r.getField(), dimensionLabel(schema, r, header, dimIdx), "dimension");
            out.getColumns().add(col);
            dimIdx++;
        }
        for (OssieAiQueryRequest.FieldRef c : req.getColumns()) {
            OssieAiQueryResponse.Column col = new OssieAiQueryResponse.Column(
                    c.getDataset() + "." + c.getField(), dimensionLabel(schema, c, header, dimIdx), "dimension");
            out.getColumns().add(col);
            dimIdx++;
        }
        for (int i = 0; i < req.getValues().size(); i++) {
            OssieAiQueryRequest.MetricRef v = req.getValues().get(i);
            OssieAiSchema.Metric mSchema = schema.getMetrics().get(v.getMetric());
            OssieAiQueryResponse.Column col = new OssieAiQueryResponse.Column(
                    v.getMetric(),
                    mSchema != null && mSchema.getDisplayName() != null ? mSchema.getDisplayName() : v.getMetric(),
                    "metric");
            String appliedAgg = v.getAggregation() != null
                    ? v.getAggregation().toLowerCase()
                    : mSchema != null ? mSchema.getAggregationKind() : null;
            col.setAggregationKind(appliedAgg);
            if (mSchema != null) col.setUnit(mSchema.getUnit());
            out.getColumns().add(col);
        }

        // Build records.
        if (cds.getCellSetBody() != null) {
            for (AbstractBaseCell[] row : cds.getCellSetBody()) {
                Map<String, Object> rec = OssieAiQueryResponse.newRecord();
                for (int i = 0; i < row.length && i < out.getColumns().size(); i++) {
                    OssieAiQueryResponse.Column col = out.getColumns().get(i);
                    AbstractBaseCell cell = row[i];
                    if ("metric".equals(col.getType())) {
                        rec.put(col.getKey(), toCellValue(cell, col.getUnit()));
                    } else {
                        rec.put(col.getKey(), cell.getFormattedValue());
                    }
                }
                out.getRecords().add(rec);
            }
        }
        out.getMeta().setRowCount(out.getRecords().size());
        applyKAnonymity(out);
        return out;
    }

    /**
     * Suppress metric values on rows whose count-shaped metric falls below k. Uses the same
     * {@link KAnonymityFilter} the MDX AI path uses so the threshold + mask are configured in
     * one place (env {@code SAIKU_AI_KANONYMITY_K}, or property
     * {@code saiku.ai.kanonymity.k}).
     *
     * <p>Detection heuristic: a column is a "count-shaped metric" when its
     * {@code aggregationKind} is {@code count}. That covers both {@code COUNT(*)} metrics
     * declared in the YAML and metrics whose expression parses to a count. For non-count
     * shelves the filter is a no-op — semantically we can't decide what "backing count" means
     * for e.g. AVG(price), so we leave those responses unchanged rather than silently
     * suppress everything.
     *
     * <p>Package-visible (saiku#1482) so the call-site behaviour — masking + the
     * {@code meta.suppressed} block — is unit-testable without a live Ossie datasource.
     */
    void applyKAnonymity(OssieAiQueryResponse resp) {
        if (kAnonymityFilter == null || !kAnonymityFilter.enabled()) return;
        List<String> countKeys = new ArrayList<>();
        for (OssieAiQueryResponse.Column c : resp.getColumns()) {
            if ("count".equalsIgnoreCase(c.getAggregationKind())) countKeys.add(c.getKey());
        }
        if (countKeys.isEmpty()) return;
        int suppressed = 0;
        for (Map<String, Object> rec : resp.getRecords()) {
            int max = 0;
            for (String key : countKeys) {
                Object v = rec.get(key);
                if (v instanceof OssieAiQueryResponse.CellValue cv && cv.getValue() instanceof Number n) {
                    max = Math.max(max, n.intValue());
                }
            }
            if (kAnonymityFilter.shouldSuppress(max)) {
                for (OssieAiQueryResponse.Column c : resp.getColumns()) {
                    if (!"metric".equals(c.getType())) continue;
                    OssieAiQueryResponse.CellValue masked =
                            new OssieAiQueryResponse.CellValue(null, kAnonymityFilter.maskValue(), c.getUnit());
                    rec.put(c.getKey(), masked);
                }
                suppressed++;
            }
        }
        if (suppressed > 0) {
            OssieAiQueryResponse.Suppressed s = new OssieAiQueryResponse.Suppressed();
            s.setCount(suppressed);
            s.setReason("k-anonymity threshold k=" + kAnonymityFilter.threshold());
            resp.getMeta().setSuppressed(s);
        }
    }

    /**
     * Matrix-format response — 1:1 the CellDataSet envelope the MDX matrix path uses so
     * downstream consumers that already render OLAP results work unchanged on Ossie. Header
     * cells serialise as {@code {value, type}}; body cells add {@code raw} when a numeric parse
     * survives.
     */
    private Map<String, Object> toMatrixResponse(
            String queryId, long runtime, CellDataSet cds, OssieAiSchema schema, OssieAiQueryRequest req) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("queryId", queryId);
        body.put("runtime", runtime);
        body.put("format", "matrix");
        List<List<Map<String, Object>>> headers = new ArrayList<>();
        if (cds != null && cds.getCellSetHeaders() != null) {
            for (AbstractBaseCell[] row : cds.getCellSetHeaders()) {
                List<Map<String, Object>> outRow = new ArrayList<>();
                for (AbstractBaseCell c : row) {
                    Map<String, Object> cell = new LinkedHashMap<>();
                    cell.put("value", c.getFormattedValue());
                    cell.put("type", "COLUMN_HEADER");
                    outRow.add(cell);
                }
                headers.add(outRow);
            }
        }
        List<List<Map<String, Object>>> bodyRows = new ArrayList<>();
        if (cds != null && cds.getCellSetBody() != null) {
            for (AbstractBaseCell[] row : cds.getCellSetBody()) {
                List<Map<String, Object>> outRow = new ArrayList<>();
                for (AbstractBaseCell c : row) {
                    Map<String, Object> cell = new LinkedHashMap<>();
                    cell.put("value", c.getFormattedValue());
                    if (c instanceof DataCell dc) {
                        cell.put("type", "DATA_CELL");
                        Object raw = dc.getRawNumber();
                        if (raw != null) cell.put("raw", raw);
                    } else {
                        cell.put("type", "ROW_HEADER");
                    }
                    outRow.add(cell);
                }
                bodyRows.add(outRow);
            }
        }
        body.put("cellSetHeaders", headers);
        body.put("cellSetBody", bodyRows);
        applyKAnonymityMatrix(body, schema, req);
        return body;
    }

    /**
     * K-anonymity suppression for the matrix-format response (#1402). Same detection
     * heuristic as the records-format path: any column whose metric declares an aggregation
     * kind of {@code count} is treated as the row's backing count. When the count falls
     * below k, every DATA_CELL on that row is replaced with the mask, and a top-level
     * {@code suppressed} block records the count + reason.
     *
     * <p>Column index alignment: the header row emits row-shelf then column-shelf then
     * metrics — same order the records-format path uses to build column descriptors —
     * so we can identify metric column positions purely from the request shape.
     *
     * <p>Package-visible (saiku#1402) so the call-site behaviour — cell masking + the
     * top-level {@code suppressed} block — is unit-testable without a live Ossie
     * datasource, matching the records-path seam (saiku#1482).
     */
    @SuppressWarnings("unchecked")
    void applyKAnonymityMatrix(Map<String, Object> body, OssieAiSchema schema, OssieAiQueryRequest req) {
        if (kAnonymityFilter == null || !kAnonymityFilter.enabled()) return;
        if (schema == null || req == null) return;
        int nRows = req.getRows().size();
        int nCols = req.getColumns().size();
        int nDims = nRows + nCols;
        // Discover which metric columns are count-shaped so we know which cell indexes to
        // treat as backing counts.
        List<Integer> countCols = new ArrayList<>();
        List<Integer> metricCols = new ArrayList<>();
        for (int i = 0; i < req.getValues().size(); i++) {
            OssieAiSchema.Metric m =
                    schema.getMetrics().get(req.getValues().get(i).getMetric());
            int colIdx = nDims + i;
            metricCols.add(colIdx);
            String agg = req.getValues().get(i).getAggregation();
            String effectiveAgg = agg != null ? agg.toLowerCase() : (m != null ? m.getAggregationKind() : null);
            if ("count".equalsIgnoreCase(effectiveAgg)) countCols.add(colIdx);
        }
        if (countCols.isEmpty()) return;

        List<List<Map<String, Object>>> rows = (List<List<Map<String, Object>>>) body.get("cellSetBody");
        if (rows == null) return;
        int suppressed = 0;
        for (List<Map<String, Object>> row : rows) {
            int rowMax = 0;
            for (int ci : countCols) {
                if (ci >= row.size()) continue;
                Map<String, Object> cell = row.get(ci);
                Object raw = cell.get("raw");
                if (raw instanceof Number n) {
                    rowMax = Math.max(rowMax, n.intValue());
                }
            }
            if (kAnonymityFilter.shouldSuppress(rowMax)) {
                for (int mi : metricCols) {
                    if (mi >= row.size()) continue;
                    Map<String, Object> cell = row.get(mi);
                    cell.put("value", kAnonymityFilter.maskValue());
                    cell.remove("raw");
                }
                suppressed++;
            }
        }
        if (suppressed > 0) {
            Map<String, Object> sup = new LinkedHashMap<>();
            sup.put("count", suppressed);
            sup.put("reason", "k-anonymity threshold k=" + kAnonymityFilter.threshold());
            body.put("suppressed", sup);
        }
    }

    /**
     * Column label for a dimension: prefers the field's Ossie {@code label} (spec 0.2.0.dev0
     * — surfaces "Net Revenue" alongside {@code NETREVENUE}), else the CellDataSet header, else
     * the raw field name. Same fallback chain the MDX AI response uses.
     */
    private String dimensionLabel(
            OssieAiSchema schema, OssieAiQueryRequest.FieldRef ref, AbstractBaseCell[] header, int idx) {
        OssieAiSchema.Dataset ds = schema.getDatasets()
                .get(ref.getDataset() == null ? "" : ref.getDataset().toLowerCase(java.util.Locale.ROOT));
        if (ds != null) {
            OssieAiSchema.Field f = ds.getFields()
                    .get(ref.getField() == null ? "" : ref.getField().toLowerCase(java.util.Locale.ROOT));
            if (f != null && f.getLabel() != null && !f.getLabel().isBlank()) {
                return f.getLabel();
            }
        }
        return headerLabel(header, idx, ref.getField());
    }

    private String headerLabel(AbstractBaseCell[] header, int idx, String fallback) {
        if (idx < header.length && header[idx] != null) return header[idx].getFormattedValue();
        return fallback;
    }

    private OssieAiQueryResponse.CellValue toCellValue(AbstractBaseCell cell, String unit) {
        if (cell instanceof DataCell dc) {
            Object rawNum = dc.getRawNumber();
            return new OssieAiQueryResponse.CellValue(
                    rawNum != null ? rawNum : cell.getFormattedValue(), cell.getFormattedValue(), unit);
        }
        if (cell instanceof MemberCell mc) {
            return new OssieAiQueryResponse.CellValue(cell.getFormattedValue(), cell.getFormattedValue(), unit);
        }
        return new OssieAiQueryResponse.CellValue(
                cell != null ? cell.getFormattedValue() : null, cell != null ? cell.getFormattedValue() : null, unit);
    }

    /**
     * The connection whose sample values we need: the shared one of the connection manager, which checks
     * the caller's access. It stays open. Null if there is none; the projector then leaves samples out.
     */
    private Connection openWarehouseConnection(String connectionName) throws Exception {
        if (olapDiscoverService == null) return null;
        ISaikuConnection connection = olapDiscoverService.getConnectionManager().getConnection(connectionName);
        return connection != null && connection.getConnection() instanceof Connection jdbc ? jdbc : null;
    }

    /** The model as the caller's roles allow them to see it. */
    private OssieModelDto visibleModel(String connectionName) {
        return OssieRoleContext.filterHidden(
                ossieDiscoverService.getModel(connectionName), Set.copyOf(SessionRoles.currentRoles()));
    }

    /** 400 if the connection does not have this model. */
    private Response unknownModel(String connectionName, String modelName) {
        if (ossieDiscoverService == null) return error("Ossie discover not wired");
        String actual = ossieDiscoverService.getModel(connectionName).getName();
        if (modelName != null && modelName.equalsIgnoreCase(actual)) return null;
        return badRequest(
                "model", "model '" + modelName + "' not found on connection '" + connectionName + "'", List.of(actual));
    }

    /** The most rows of a query without values, which returns rows of the warehouse as they are. */
    private static final int MAX_RAW_ROWS = 10_000;

    /** A query without values is a row detail: it needs the same policy and gets the same limit. */
    private void checkRawRows(OssieAiQueryRequest req) {
        if (req == null || req.getValues() != null && !req.getValues().isEmpty()) return;
        // Without rows and columns either it is not a query at all, which the validation says.
        if (isEmpty(req.getRows()) && isEmpty(req.getColumns())) return;
        aiPolicyGuard.assertCanSend(org.saiku.service.olap.ai.AiDataKind.RAW_ROW_DATA);
        if (req.getLimit() == null || req.getLimit() <= 0 || req.getLimit() > MAX_RAW_ROWS) {
            req.setLimit(MAX_RAW_ROWS);
        }
    }

    private static boolean isEmpty(List<?> list) {
        return list == null || list.isEmpty();
    }

    // -------------------------------------------------------------------
    // Response builders
    // -------------------------------------------------------------------

    private Response badRequest(String field, String message, List<String> available) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", "VALIDATION_ERROR");
        body.put("field", field);
        body.put("message", message);
        body.put("available", available == null ? List.of() : available);
        return Response.status(Response.Status.BAD_REQUEST)
                .entity(body)
                .type(MediaType.APPLICATION_JSON)
                .build();
    }

    /**
     * 500 envelope for the catch-all branches (saiku#1920). The exception text can carry the full
     * SQL (including the caller's row-level-security predicate), JDBC URLs and vendor details, so
     * it goes to the server log only; the caller gets a stable code and a {@code ref} that appears
     * in the same log line.
     */
    private Response serverError(String op, Exception e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SaikuAccessDeniedException) {
                log.warn("Ossie AI {} refused: {}", op, t.getMessage());
                return Response.status(Response.Status.FORBIDDEN)
                        .entity(Map.of("error", "FORBIDDEN", "message", "Access denied"))
                        .type(MediaType.APPLICATION_JSON)
                        .build();
            }
        }
        String ref = UUID.randomUUID().toString().substring(0, 8);
        log.error("Ossie AI {} failed [ref={}]", op, ref, e);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", "SERVER_ERROR");
        body.put("op", op);
        body.put("ref", ref);
        body.put("message", op + " failed; see server log for ref " + ref);
        return Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                .entity(body)
                .type(MediaType.APPLICATION_JSON)
                .build();
    }

    private Response error(String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", "SERVER_ERROR");
        body.put("message", message);
        return Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                .entity(body)
                .type(MediaType.APPLICATION_JSON)
                .build();
    }

    /** ISaikuConnection needed by the SaikuOssieConnection cast path. Kept for javadoc reference. */
    @SuppressWarnings("unused")
    private void referenceConnectionType(ISaikuConnection unused) {}
}
