/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.web.rest.resources.mcp;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.net.URI;
import org.saiku.service.olap.ai.AiQueryRequest;
import org.saiku.service.olap.ai.AiSchemaConverter;
import org.saiku.service.olap.ai.OlapAiCubeMetadataService;
import org.saiku.service.olap.ai.audit.AiAuditEntry;
import org.saiku.service.olap.ai.audit.AiAuditLog;
import org.saiku.web.rest.resources.AiQueryResource;
import org.saiku.web.security.ratelimit.AiRateLimiter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Native streamable-http MCP endpoint. Replaces the standalone saiku-mcp
 * stdio binary by speaking JSON-RPC directly inside saiku-webapp, so every
 * call traverses the same Spring Security chain as the AI Query REST API —
 * one auth model, one role-propagation path, no separate process. Issue #878.
 *
 * <p>Six tools are exposed today, all delegating to {@link AiQueryResource}:
 * <ul>
 *   <li>{@code list_cubes}      → {@link AiQueryResource#listCubes()}</li>
 *   <li>{@code describe_cube}   → {@link AiQueryResource#getSchema(String)}</li>
 *   <li>{@code search_members}  → {@link AiQueryResource#searchMembers}</li>
 *   <li>{@code run_query}       → {@link AiQueryResource#executeAi}</li>
 *   <li>{@code preview_query}   → {@link AiQueryResource#previewAi}</li>
 *   <li>{@code drillthrough}    → {@link AiQueryResource#drillthrough}</li>
 * </ul>
 *
 * <p>JSON-RPC framing only — no SSE in the first cut. Server-initiated
 * notifications would need {@code text/event-stream}; everything here is
 * synchronous request/response. Sessions live in {@link McpSessionStore}.
 *
 * <p>The auth chain configured in {@code applicationContext-saiku.xml}
 * rejects unauthenticated requests with 401 before they reach this method,
 * so {@code initialize} requires credentials too — no anonymous handshake.
 *
 * <p>saiku#2542: sessions are bound to their creating principal. A session id
 * presented by a different user (or an unknown/expired one) answers HTTP 404
 * — the status the streamable-http spec names for an invalid session — rather
 * than a JSON-RPC error over 200, and a foreign {@code DELETE} cannot destroy
 * someone else's session.
 */
@Path("/saiku/api/mcp")
public class McpResource {

    private static final Logger log = LoggerFactory.getLogger(McpResource.class);
    private static final ObjectMapper MAPPER =
            new ObjectMapper().setSerializationInclusion(JsonInclude.Include.NON_NULL);
    private static final String SERVER_NAME = "saiku";
    private static final String MCP_PROTOCOL_VERSION = "2025-03-26";
    /**
     * Protocol versions this server is willing to negotiate (saiku#2542). Anything else —
     * including an oversized or hostile string — is clamped to {@link #MCP_PROTOCOL_VERSION} in
     * the response instead of being stored or echoed verbatim.
     */
    private static final java.util.Set<String> SUPPORTED_PROTOCOL_VERSIONS = java.util.Set.of(MCP_PROTOCOL_VERSION);

    private static final String SESSION_HEADER = "Mcp-Session-Id";
    /** JSON-RPC 2.0 error codes (spec §5.1). */
    private static final int RPC_INVALID_REQUEST = -32600;

    private static final int RPC_METHOD_NOT_FOUND = -32601;
    private static final int RPC_INVALID_PARAMS = -32602;
    private static final int RPC_INTERNAL_ERROR = -32603;

    private AiQueryResource aiQueryResource;
    private org.saiku.web.rest.resources.AiOssieResource aiOssieResource;
    private McpSessionStore sessionStore;
    /** saiku#2540 — MCP tools/calls call the AI resources in-process, so the
     *  /ai/ AiAuditFilter never sees them; the resource writes its own audit
     *  entries. Null-safe in tests (no entry is written when unwired). */
    private AiAuditLog auditLog;
    /** Supplies the active policy tier recorded on each MCP entry. */
    private org.saiku.service.olap.ai.AiPolicyGuard aiPolicyGuard;

    public void setAiQueryResource(AiQueryResource r) {
        this.aiQueryResource = r;
    }

    public void setAiOssieResource(org.saiku.web.rest.resources.AiOssieResource r) {
        this.aiOssieResource = r;
    }

    public void setSessionStore(McpSessionStore s) {
        this.sessionStore = s;
    }

    public void setAuditLog(AiAuditLog auditLog) {
        this.auditLog = auditLog;
    }

    public void setAiPolicyGuard(org.saiku.service.olap.ai.AiPolicyGuard g) {
        this.aiPolicyGuard = g;
    }

    /**
     * Streamable-http MCP entry point. Accepts a single JSON-RPC frame and
     * returns the matching response (or 202 for notification frames, per
     * the JSON-RPC 2.0 spec — notifications carry no {@code id} and must
     * not produce a response body).
     */
    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response handle(JsonNode request, @HeaderParam(SESSION_HEADER) String sessionId) {
        if (!isFromAllowedOrigin()) {
            return Response.status(Response.Status.FORBIDDEN)
                    .entity(java.util.Map.of("error", "this origin is not allowed"))
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        }
        if (request == null || !request.isObject()) {
            return rpcError(null, RPC_INVALID_REQUEST, "Request body must be a JSON-RPC object", null);
        }
        JsonNode idNode = request.get("id");
        String method = textOrNull(request.get("method"));
        if (method == null) {
            return rpcError(idNode, RPC_INVALID_REQUEST, "Missing required field: method", null);
        }
        JsonNode params = request.get("params");

        // Notifications (no id) carry side-effects only — accept and ack
        // with 202 per the streamable-http spec. We don't currently act on
        // any (initialized is the only one Claude Desktop sends), but
        // returning a JSON-RPC response for a notification is a protocol
        // violation that some hosts reject.
        boolean isNotification = idNode == null || idNode.isNull();
        if (isNotification) {
            return Response.status(Response.Status.ACCEPTED).build();
        }

        try {
            switch (method) {
                case "initialize":
                    return handleInitialize(idNode, params);
                case "ping":
                    return rpcResult(idNode, MAPPER.createObjectNode(), sessionId);
                case "tools/list":
                    return rpcResult(idNode, buildToolsList(), requireSession(sessionId));
                case "tools/call":
                    return handleToolsCall(idNode, params, requireSession(sessionId));
                default:
                    return rpcError(idNode, RPC_METHOD_NOT_FOUND, "Method not found: " + method, sessionId);
            }
        } catch (SessionRequiredException e) {
            // A MISSING session header keeps the structured JSON-RPC error (the client has no id
            // at all yet). A PRESENT but invalid id is a transport-level 404 — the status the
            // streamable-http spec names for an invalid Mcp-Session-Id.
            return rpcError(idNode, RPC_INVALID_REQUEST, e.getMessage(), null);
        } catch (InvalidSessionException e) {
            return Response.status(Response.Status.NOT_FOUND)
                    .entity(java.util.Map.of("error", "unknown, expired or foreign session id"))
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        } catch (RuntimeException e) {
            // saiku#1920: the message can carry SQL, JDBC URLs or RLS predicates and an MCP host
            // feeds it to the model. Log it with a ref; return only the ref.
            String ref = java.util.UUID.randomUUID().toString().substring(0, 8);
            log.error("MCP request handling failed for method={} [ref={}]", method, ref, e);
            return rpcError(idNode, RPC_INTERNAL_ERROR, "Internal error (ref=" + ref + ")", sessionId);
        }
    }

    /**
     * Optional explicit session teardown. Streamable-http hosts MAY send a
     * DELETE with the {@code Mcp-Session-Id} header to drop server state
     * when the client process exits cleanly. Only the session's owner can
     * drop it (saiku#2542); a foreign or unknown id is answered with the same
     * silent 204 so a caller learns nothing about which ids exist.
     */
    @DELETE
    public Response deleteSession(@HeaderParam(SESSION_HEADER) String sessionId) {
        if (sessionId != null && sessionStore != null) {
            sessionStore.drop(sessionId, currentPrincipal());
        }
        return Response.noContent().build();
    }

    /* --------------------------- method handlers --------------------------- */

    private Response handleInitialize(JsonNode idNode, JsonNode params) {
        // saiku#2542: negotiate only against the versions this server actually implements.
        // The client's string is never stored or echoed verbatim, so an arbitrary (or
        // 300,000-character) protocolVersion cannot be parked per session or bounced back.
        String clientProtocol = params != null ? textOrNull(params.get("protocolVersion")) : null;
        String negotiated = clientProtocol != null && SUPPORTED_PROTOCOL_VERSIONS.contains(clientProtocol)
                ? clientProtocol
                : MCP_PROTOCOL_VERSION;

        String newSessionId = sessionStore != null ? sessionStore.create(negotiated, currentPrincipal()) : "";
        ObjectNode result = MAPPER.createObjectNode();
        result.put("protocolVersion", negotiated);
        ObjectNode capabilities = result.putObject("capabilities");
        ObjectNode toolsCap = capabilities.putObject("tools");
        toolsCap.put("listChanged", false);
        ObjectNode serverInfo = result.putObject("serverInfo");
        serverInfo.put("name", SERVER_NAME);
        serverInfo.put("version", saikuVersion());
        return rpcResult(idNode, result, newSessionId);
    }

    private AiRateLimiter toolCallLimiter =
            AiRateLimiter.sharedFromProperty("mcp.tools.call", "saiku.mcp.ratelimit.maxPerMinute", 300);

    public void setToolCallLimiter(AiRateLimiter toolCallLimiter) {
        this.toolCallLimiter = toolCallLimiter;
    }

    /**
     * The transport asks for this check: a page on another site must not talk to the endpoint with a
     * visitor's login (saiku#2795). Clients other than browsers send no {@code Origin}. More origins can
     * be allowed with {@code saiku.mcp.allowedOrigins}, separated by commas.
     */
    static boolean isAllowedOrigin(String origin, String serverName) {
        if (origin == null || origin.isBlank()) {
            return true;
        }
        for (String allowed : System.getProperty("saiku.mcp.allowedOrigins", "").split(",")) {
            if (origin.equalsIgnoreCase(allowed.trim())) {
                return true;
            }
        }
        try {
            String host = URI.create(origin).getHost();
            return host != null && host.equalsIgnoreCase(serverName);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean isFromAllowedOrigin() {
        return !(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes)
                || isAllowedOrigin(
                        attributes.getRequest().getHeader("Origin"),
                        attributes.getRequest().getServerName());
    }

    private Response handleToolsCall(JsonNode idNode, JsonNode params, String sessionId) {
        if (params == null || !params.isObject()) {
            auditToolCall(
                    null,
                    null,
                    null,
                    null,
                    AiAuditEntry.OUTCOME_VALIDATION_ERROR,
                    AiAuditEntry.DECISION_ALLOW,
                    "invalid_params");
            return rpcError(
                    idNode, RPC_INVALID_PARAMS, "tools/call requires params.name + params.arguments", sessionId);
        }
        // saiku#2795. Not audited: a flood of refused calls must not fill the log either.
        String caller = auditUser();
        if (!toolCallLimiter.tryAcquire(caller == null ? "anonymous" : caller)) {
            return rpcError(idNode, RPC_INTERNAL_ERROR, "Too many tool calls. Please retry shortly.", sessionId);
        }
        String name = textOrNull(params.get("name"));
        if (name == null) {
            auditToolCall(
                    null,
                    null,
                    null,
                    null,
                    AiAuditEntry.OUTCOME_VALIDATION_ERROR,
                    AiAuditEntry.DECISION_ALLOW,
                    "missing_tool_name");
            return rpcError(idNode, RPC_INVALID_PARAMS, "tools/call requires params.name", sessionId);
        }
        JsonNode args = params.get("arguments");
        if (args == null) args = MAPPER.createObjectNode();
        // saiku#2540: resolve the audit target up front — the raw arguments
        // are what name the cube / model, and the audit entry must carry it
        // even when the call fails before dispatch resolves anything.
        String targetCube = targetCube(name, args);
        String targetModel = targetModel(name, args);
        long auditStart = System.nanoTime();
        try {
            JsonNode body = dispatchTool(name, args);
            auditToolCall(
                    name,
                    targetCube,
                    targetModel,
                    latencyMs(auditStart),
                    AiAuditEntry.OUTCOME_SUCCESS,
                    AiAuditEntry.DECISION_ALLOW,
                    null);
            return rpcResult(idNode, wrapToolResult(body), sessionId);
        } catch (ToolHttpError e) {
            // saiku#2540 (review): most in-process AI failures return a non-2xx
            // Response instead of throwing — without this branch every one of
            // them was audited as allow + success, which is exactly what an
            // audit trail must not do. Map the status to the outcome it really
            // is: 400/422 are the caller's fault, 403 is a denial, 404/5xx are
            // server-side errors. The error token is the bare status; the body
            // is not echoed into the log.
            String outcome;
            String decision = AiAuditEntry.DECISION_ALLOW;
            if (e.status == 400 || e.status == 422) {
                outcome = AiAuditEntry.OUTCOME_VALIDATION_ERROR;
            } else if (e.status == 403) {
                outcome = AiAuditEntry.OUTCOME_DENIED;
                decision = AiAuditEntry.DECISION_DENY;
            } else {
                outcome = AiAuditEntry.OUTCOME_ERROR;
            }
            auditToolCall(name, targetCube, targetModel, latencyMs(auditStart), outcome, decision, "http_" + e.status);
            // saiku#2540 (second review): the VALIDATION_ERROR body IS the agent
            // self-correction contract (field + available list) — the spec's
            // error-mapping table says a 400 and a 404 come back as TOOL
            // RESULTS (with isError:true), not MCP errors; only 401/403 and 5xx
            // surface as RPC errors. Dropping the body broke every client that
            // retries a misspelled measure from the 'available' list.
            boolean toolResult = (e.status == 400 || e.status == 422 || e.status == 404);
            if (toolResult && e.body != null) {
                ObjectNode result = wrapToolResult(e.body);
                result.put("isError", true);
                return rpcResult(idNode, result, sessionId);
            }
            // 401/403 and 5xx stay RPC errors (the spec's "infrastructure failures
            // are operator concerns" rule).
            return rpcError(idNode, RPC_INTERNAL_ERROR, "tool call failed with HTTP " + e.status, sessionId);
        } catch (UnknownToolException e) {
            auditToolCall(
                    name,
                    targetCube,
                    targetModel,
                    latencyMs(auditStart),
                    AiAuditEntry.OUTCOME_ERROR,
                    AiAuditEntry.DECISION_ALLOW,
                    "unknown_tool");
            return rpcError(idNode, RPC_METHOD_NOT_FOUND, e.getMessage(), sessionId);
        } catch (InvalidArgsException e) {
            auditToolCall(
                    name,
                    targetCube,
                    targetModel,
                    latencyMs(auditStart),
                    AiAuditEntry.OUTCOME_VALIDATION_ERROR,
                    AiAuditEntry.DECISION_ALLOW,
                    "invalid_arguments");
            return rpcError(idNode, RPC_INVALID_PARAMS, e.getMessage(), sessionId);
        } catch (org.saiku.service.olap.ai.AiPolicyViolation e) {
            // saiku#2322: an operator's SAIKU_AI_POLICY denial is not an internal error — it is a
            // tool-level failure the host agent must see as such. MCP models this as a tool
            // result with isError:true (not a -32603 RPC error), carrying the same
            // PERMISSION_DENIED envelope the REST endpoints return via AiPolicyViolationMapper.
            // saiku#2540: and the audit log must say DENY — the 200 tool-error envelope would
            // read as "allow + success" to any envelope-only auditor.
            auditToolCall(
                    name,
                    targetCube,
                    targetModel,
                    latencyMs(auditStart),
                    AiAuditEntry.OUTCOME_DENIED,
                    AiAuditEntry.DECISION_DENY,
                    "policy:" + e.getRequired().displayName());
            return rpcResult(idNode, wrapPolicyDeniedToolResult(e), sessionId);
        } catch (RuntimeException e) {
            auditToolCall(
                    name,
                    targetCube,
                    targetModel,
                    latencyMs(auditStart),
                    AiAuditEntry.OUTCOME_ERROR,
                    AiAuditEntry.DECISION_ALLOW,
                    "internal_error");
            // saiku#1920: the message can carry SQL, JDBC URLs or RLS predicates and an MCP host
            // feeds it to the model. Log it with a ref; return only the ref.
            String ref = java.util.UUID.randomUUID().toString().substring(0, 8);
            log.error("MCP request handling failed for method=tools/call tool={} [ref={}]", name, ref, e);
            return rpcError(idNode, RPC_INTERNAL_ERROR, "Internal error (ref=" + ref + ")", sessionId);
        }
    }

    /** saiku#2540 — write the one audit entry for a tools/call. MCP calls the
     *  AI resources in-process (direct Java method calls), so the /ai/
     *  AiAuditFilter never sees them, and a tools/call's tool name and target
     *  are JSON-RPC data the envelope cannot carry. Mirrors
     *  {@code EmbedViewResource.audit()}: a direct {@link AiAuditEntry} with
     *  the same shape a REST entry has — user, tool, target cube/model, policy
     *  tier, decision, outcome, latency — and never the arguments or result
     *  content. Exactly one entry per tools/call after session validation,
     *  written on every tool exit path (allowed, denied or failed). A missing
     *  or unknown session is rejected at the protocol layer before reaching
     *  this method. Never throws: an audit failure is logged, not propagated. */
    void auditToolCall(
            String tool,
            String targetCube,
            String targetModel,
            Long latencyMs,
            String outcome,
            String decision,
            String errorToken) {
        if (auditLog == null || !auditLog.isEnabled()) {
            return;
        }
        try {
            AiAuditEntry e = new AiAuditEntry();
            e.endpoint = "/saiku/api/mcp";
            e.tool = tool;
            e.cube = targetCube;
            e.model = targetModel;
            String u = auditUser();
            e.user = (u == null || u.isBlank()) ? "anonymous" : u;
            e.outcome = outcome;
            e.policyDecision = decision;
            if (aiPolicyGuard != null && aiPolicyGuard.current() != null) {
                e.policy = aiPolicyGuard.current().displayName();
            }
            e.latencyMs = latencyMs;
            if (!AiAuditEntry.OUTCOME_SUCCESS.equals(e.outcome)) {
                // Short, leak-safe error token — never the exception message,
                // which can carry SQL / JDBC URLs / RLS predicates (saiku#1920).
                e.error = errorToken != null ? errorToken : "error";
            }
            auditLog.record(e);
        } catch (RuntimeException ex) {
            log.warn("MCP audit entry write failed (tool call still served): {}", ex.toString());
        }
    }

    /** Wall-clock latency of the dispatched tool call, in milliseconds. */
    private static Long latencyMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }

    /** The authenticated caller for the audit entry. Reads the same single
     *  authoritative identity sources the other resources use — Spring
     *  Security's context first (the MCP endpoint sits behind its auth chain),
     *  then the servlet principal. {@code null} falls through to
     *  "anonymous" in the entry, matching the REST filter's behaviour. */
    private static String auditUser() {
        try {
            org.springframework.security.core.Authentication auth =
                    org.springframework.security.core.context.SecurityContextHolder.getContext()
                            .getAuthentication();
            if (auth != null && auth.getName() != null && !auth.getName().isBlank()) {
                return auth.getName();
            }
        } catch (RuntimeException ignore) {
            // No Spring context bound (unit tests) — fall through.
        }
        try {
            org.springframework.web.context.request.RequestAttributes attrs =
                    org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
            if (attrs instanceof org.springframework.web.context.request.ServletRequestAttributes sra) {
                jakarta.servlet.http.HttpServletRequest req = sra.getRequest();
                if (req.getUserPrincipal() != null) {
                    return req.getUserPrincipal().getName();
                }
            }
        } catch (RuntimeException ignore) {
            // No request bound — fall through.
        }
        return null;
    }

    /** The OLAP cube a tool call targets, for the audit entry — the raw args
     *  {@code cube} either as the canonical "connection/catalog/schema/cube"
     *  string or as the structured object joined the same way. Null when the
     *  tool has no cube target (list_cubes, drillthrough, the Ossie tools). */
    static String targetCube(String tool, JsonNode args) {
        if (tool == null || args == null) return null;
        return switch (tool) {
            case "describe_cube", "search_members" -> optionalString(args, "cube");
            case "run_query", "preview_query" -> cubeRefFromArgs(args.get("cube"));
            default -> null;
        };
    }

    /** The Ossie semantic model a tool call targets, for the audit entry —
     *  "connection/model" when both are named, else whichever is. Null for
     *  the OLAP tools. */
    static String targetModel(String tool, JsonNode args) {
        if (tool == null || args == null) return null;
        return switch (tool) {
            case "describe_ossie_model",
                    "describe_ossie_ontology",
                    "run_ossie_query",
                    "preview_ossie_query",
                    "search_field_values" -> {
                String connection = optionalString(args, "connection");
                String model = optionalString(args, "model");
                yield (connection != null && model != null)
                        ? connection + "/" + model
                        : (model != null ? model : connection);
            }
            default -> null;
        };
    }

    /** Read a tools/call {@code cube} argument as a canonical ref string:
     *  a textual cube id passes through, the structured
     *  {@code {connectionName, catalog, schema, cubeName}} object is joined
     *  with '/' (skipping absent parts), anything else yields null. */
    private static String cubeRefFromArgs(JsonNode cube) {
        if (cube == null || cube.isNull()) return null;
        if (cube.isTextual()) return cube.asText();
        if (cube.isObject()) {
            StringBuilder ref = new StringBuilder();
            for (String part : new String[] {"connectionName", "catalog", "schema", "cubeName"}) {
                JsonNode v = cube.get(part);
                if (v == null || v.isNull() || v.asText().isEmpty()) continue;
                if (ref.length() > 0) ref.append('/');
                ref.append(v.asText());
            }
            return ref.length() > 0 ? ref.toString() : null;
        }
        return null;
    }

    /** Build the isError CallToolResult for an {@link AiPolicyViolation}: structuredContent is
     *  the PERMISSION_DENIED envelope (status / field / available) agents already know from the
     *  REST 403, and the text block carries the same JSON for hosts that only read text. */
    ObjectNode wrapPolicyDeniedToolResult(org.saiku.service.olap.ai.AiPolicyViolation e) {
        org.saiku.service.olap.ai.AiQueryResponse denied = new org.saiku.service.olap.ai.AiQueryResponse();
        denied.setStatus(org.saiku.service.olap.ai.AiQueryResponse.Status.PERMISSION_DENIED);
        denied.setField("ai.policy");
        denied.setAvailable(java.util.List.of(e.getRequired().displayName()));
        denied.setError(e.getMessage()
                + " Set " + org.saiku.service.olap.ai.AiPolicy.PROP + "="
                + e.getRequired().displayName() + " (or higher) to permit it.");
        ObjectNode result = wrapToolResult(MAPPER.valueToTree(denied));
        result.put("isError", true);
        return result;
    }

    /* ----------------------------- tool dispatch ---------------------------- */

    /** Route a tool name to the appropriate AiQueryResource call and return
     *  the raw body as a JsonNode. Validation errors from the underlying
     *  resource come back as a normal tool result (the body carries the
     *  {@code VALIDATION_ERROR} envelope agents use to self-correct);
     *  argument-shape failures here raise {@link InvalidArgsException}
     *  which surfaces as JSON-RPC {@link #RPC_INVALID_PARAMS}. */
    private JsonNode dispatchTool(String name, JsonNode args) {
        if (aiQueryResource == null) {
            throw new IllegalStateException("AiQueryResource not wired");
        }
        switch (name) {
            case "list_cubes": {
                // saiku#878 follow-up: the MCP spec requires structuredContent
                // to be a JSON object, not an array. AiQueryResource returns
                // List<AiCubeSummary>; wrap under "cubes" so claude.ai's
                // ClaudeAiToolResultRequest validator stops rejecting the
                // result shape.
                return wrapList("cubes", unwrap(aiQueryResource.listCubes()));
            }
            case "describe_cube": {
                String cube = requiredString(args, "cube");
                return unwrap(aiQueryResource.getSchema(cube));
            }
            case "search_members": {
                String cube = requiredString(args, "cube");
                String dimension = requiredString(args, "dimension");
                String hierarchy = optionalString(args, "hierarchy");
                String level = requiredString(args, "level");
                String q = optionalString(args, "q");
                int limit = Math.min(optionalInt(args, "limit", 20), SEARCH_MEMBERS_MAX);
                // Same array-wrap as list_cubes — AiQueryResource returns a
                // List<SimpleCubeElement>; MCP structuredContent must be an
                // object so the host's validator accepts it.
                return wrapList(
                        "members", unwrap(aiQueryResource.searchMembers(cube, dimension, hierarchy, level, q, limit)));
            }
            case "run_query": {
                String format = optionalString(args, "format");
                AiQueryRequest req = toAiQueryRequest(args);
                return unwrap(aiQueryResource.executeAi(req, format != null ? format : "records"));
            }
            case "preview_query": {
                AiQueryRequest req = toAiQueryRequest(args);
                return unwrap(aiQueryResource.previewAi(req));
            }
            case "drillthrough": {
                String queryId = requiredString(args, "queryId");
                int maxrows = optionalInt(args, "maxrows", 100);
                Integer firstRowset = optionalIntOrNull(args, "firstRowset");
                String returns = optionalString(args, "returns");
                // position=null → whole-result drillthrough (MCP keeps the existing
                // behaviour; per-cell position is the dashboard UI path, saiku#930).
                return unwrap(aiQueryResource.drillthrough(queryId, maxrows, firstRowset, null, returns));
            }
            // -------- Ossie tools --------
            case "list_ossie_models": {
                requireOssie();
                // AiOssieResource.listModels returns a List<Map>; wrap for MCP structuredContent.
                return wrapList("models", unwrap(aiOssieResource.listModels()));
            }
            case "describe_ossie_model": {
                requireOssie();
                String connection = requiredString(args, "connection");
                String model = requiredString(args, "model");
                return unwrap(aiOssieResource.getSchema(connection, model, null));
            }
            case "describe_ossie_ontology": {
                requireOssie();
                String connection = requiredString(args, "connection");
                String model = requiredString(args, "model");
                return unwrap(aiOssieResource.getOntology(connection, model));
            }
            case "search_field_values": {
                requireOssie();
                String connection = requiredString(args, "connection");
                String model = optionalString(args, "model");
                String dataset = requiredString(args, "dataset");
                String field = requiredString(args, "field");
                String q = optionalString(args, "q");
                Integer limit = optionalIntOrNull(args, "limit");
                return unwrap(aiOssieResource.searchValues(connection, model, dataset, field, q, limit));
            }
            case "run_ossie_query": {
                requireOssie();
                String format = optionalString(args, "format");
                org.saiku.service.ossie.ai.OssieAiQueryRequest req = toOssieAiQueryRequest(args);
                return unwrap(aiOssieResource.executeAi(req, format != null ? format : "records"));
            }
            case "preview_ossie_query": {
                requireOssie();
                org.saiku.service.ossie.ai.OssieAiQueryRequest req = toOssieAiQueryRequest(args);
                return unwrap(aiOssieResource.previewAi(req));
            }
            default:
                throw new UnknownToolException("Unknown tool: " + name);
        }
    }

    /**
     * Fail loudly when a caller invokes an Ossie tool but the resource isn't wired. Should
     * never fire in production because {@link #buildToolsList} gates the tool advertisement
     * on the same field — but a malicious client could send a raw tools/call with a name it
     * knows exists; treat that as a NOT_FOUND-shaped error rather than an NPE.
     */
    private void requireOssie() {
        if (aiOssieResource == null) {
            throw new IllegalStateException("Ossie AI resource not wired");
        }
    }

    /** The place of the mistake; the message of the parser names our classes (saiku#2797). */
    private static String where(JsonProcessingException e) {
        StringBuilder path = new StringBuilder();
        if (e instanceof com.fasterxml.jackson.databind.JsonMappingException mapping) {
            for (com.fasterxml.jackson.databind.JsonMappingException.Reference step : mapping.getPath()) {
                if (step.getFieldName() == null) {
                    path.append('[').append(step.getIndex()).append(']');
                } else {
                    path.append(path.length() == 0 ? "" : ".").append(step.getFieldName());
                }
            }
        }
        return path.length() == 0 ? "" : ": '" + path + "' is unknown or has the wrong type";
    }

    /** Bind a JSON args object to {@link org.saiku.service.ossie.ai.OssieAiQueryRequest}. */
    private org.saiku.service.ossie.ai.OssieAiQueryRequest toOssieAiQueryRequest(JsonNode args) {
        ObjectNode copy = args.isObject() ? ((ObjectNode) args).deepCopy() : MAPPER.createObjectNode();
        copy.remove("format");
        try {
            return MAPPER.treeToValue(copy, org.saiku.service.ossie.ai.OssieAiQueryRequest.class);
        } catch (JsonProcessingException e) {
            throw new InvalidArgsException("invalid ossie query arguments" + where(e));
        }
    }

    /** Wrap a top-level array in a single-property object so the response
     *  satisfies MCP's structuredContent contract (must be a JSON object).
     *  No-op when the node is already an object — defensive in case the
     *  underlying resource ever changes shape. */
    private JsonNode wrapList(String key, JsonNode body) {
        if (body == null || body.isObject()) return body == null ? MAPPER.createObjectNode() : body;
        ObjectNode wrapped = MAPPER.createObjectNode();
        wrapped.set(key, body);
        return wrapped;
    }

    /** Read the JAX-RS Response entity as a JsonNode. AiQueryResource
     *  returns either POJOs ({@code AiQueryResponse}, {@code AiSchema}),
     *  collections (cube list), or {@code Map<String,Object>} bodies —
     *  Jackson handles all three.
     *
     *  <p>saiku#2540 (review): a non-2xx Response IS the tool-call failure —
     *  {@code badRequest} on a missing cube, a foreign drillthrough
     *  queryId's {@code NOT_FOUND}, any {@code error(...)} 500. It is
     *  surfaced as a {@link ToolHttpError} so {@code handleToolsCall} can
     *  audit the real outcome; it is not serialised as a success body.</p> */
    private JsonNode unwrap(Response r) {
        if (r.getStatus() >= 400) {
            throw new ToolHttpError(r.getStatus(), entityAsJson(r));
        }
        return entityAsJson(r);
    }

    private JsonNode entityAsJson(Response r) {
        Object entity = r.getEntity();
        if (entity == null) return MAPPER.createObjectNode();
        if (entity instanceof JsonNode jn) return jn;
        return MAPPER.valueToTree(entity);
    }

    /** saiku#2540 (review) — the failed in-process REST call, carried to
     *  {@code handleToolsCall} so the audit entry can name the real outcome
     *  and status. */
    private static final class ToolHttpError extends RuntimeException {
        final int status;
        final JsonNode body;

        ToolHttpError(int status, JsonNode body) {
            super("tool call returned HTTP " + status);
            this.status = status;
            this.body = body;
        }
    }

    private AiQueryRequest toAiQueryRequest(JsonNode args) {
        // Strip the MCP-specific 'format' key before binding; AiQueryRequest
        // doesn't know about it (it's a query-string param on the REST API).
        ObjectNode copy = args.isObject() ? ((ObjectNode) args).deepCopy() : MAPPER.createObjectNode();
        copy.remove("format");
        // saiku#2325: omitted -> default; huge -> clamped to the server maximum. "No cap" is never
        // reachable from an MCP caller (an agent can be steered into sending limit:0).
        // saiku#2425: an invalid limit no longer resolves to the MAXIMUM — that silently handed an
        // agent sending garbage a 10 000-row answer. Zero or negative falls back to the default;
        // a non-numeric limit is a malformed argument and is rejected, consistent with how this
        // resource parses every other integer argument (optionalInt).
        if (!copy.hasNonNull("limit")) {
            copy.put("limit", RUN_QUERY_DEFAULT_LIMIT);
        } else {
            copy.put("limit", resolveRunQueryLimit(copy.get("limit")));
        }
        try {
            return MAPPER.treeToValue(copy, AiQueryRequest.class);
        } catch (JsonProcessingException e) {
            throw new InvalidArgsException("invalid query arguments" + where(e));
        }
    }

    /**
     * saiku#2425: resolve a caller-supplied {@code limit} for run_query/preview_query. Zero or a
     * negative value falls back to {@link #RUN_QUERY_DEFAULT_LIMIT} (never to the maximum); a value
     * above {@link #RUN_QUERY_MAX_LIMIT} is clamped to it; a non-numeric value is rejected as a
     * malformed argument.
     */
    private static int resolveRunQueryLimit(JsonNode node) {
        int requested;
        if (node.isNumber()) {
            requested = node.intValue();
        } else {
            try {
                requested = Integer.parseInt(node.asText().trim());
            } catch (NumberFormatException e) {
                throw new InvalidArgsException("Argument 'limit' must be an integer");
            }
        }
        if (requested <= 0) return RUN_QUERY_DEFAULT_LIMIT;
        return Math.min(requested, RUN_QUERY_MAX_LIMIT);
    }

    /* ------------------------------ tools/list ----------------------------- */

    private static final String LIST_CUBES_SCHEMA =
            "{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}";

    private static final String DESCRIBE_CUBE_SCHEMA = "{\"type\":\"object\",\"required\":[\"cube\"],"
            + "\"properties\":{\"cube\":{\"type\":\"string\","
            + "\"description\":\"The cube id from list_cubes: connection/catalog/schema/cubeName.\"}},"
            + "\"additionalProperties\":false}";

    /** Server-enforced ceiling for {@code search_members}; the schema advertises the same value. */
    static final int SEARCH_MEMBERS_MAX = OlapAiCubeMetadataService.MAX_SEARCH_LIMIT;

    /** Row limit applied to {@code run_query} / {@code preview_query} when the caller omits one. */
    static final int RUN_QUERY_DEFAULT_LIMIT = 100;

    /** Maximum row limit for {@code run_query} / {@code preview_query}; 0 and larger values resolve to it. */
    static final int RUN_QUERY_MAX_LIMIT = AiSchemaConverter.AI_QUERY_LIMIT_MAX;

    private static final String SEARCH_MEMBERS_SCHEMA = "{\"type\":\"object\","
            + "\"required\":[\"cube\",\"dimension\",\"level\"],"
            + "\"properties\":{"
            + "\"cube\":{\"type\":\"string\"},"
            + "\"dimension\":{\"type\":\"string\"},"
            + "\"hierarchy\":{\"type\":\"string\","
            + "\"description\":\"Optional when the dimension has only one hierarchy.\"},"
            + "\"level\":{\"type\":\"string\"},"
            + "\"q\":{\"type\":\"string\","
            + "\"description\":\"Optional substring filter. Omit to list all members on the level up to limit.\"},"
            + "\"limit\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":" + SEARCH_MEMBERS_MAX + ",\"default\":20}"
            + "},\"additionalProperties\":false}";

    /** saiku#2541: namedSets is declared on run_query / preview_query so
     *  hosts advertise it instead of treating it as an untyped pass-through;
     *  the expression itself is validated by AiSchemaConverter (no MEMBER,
     *  no comments, balanced delimiters, known-dimension references, PII
     *  gate) and a bad one comes back as a typed VALIDATION_ERROR. */
    private static final String NAMED_SETS_SCHEMA =
            "\"namedSets\":{\"type\":\"array\",\"items\":{\"type\":\"object\",\"required\":[\"name\",\"expression\"],"
                    + "\"properties\":{"
                    + "\"name\":{\"type\":\"string\",\"description\":\"Set name, unique in the request.\"},"
                    + "\"expression\":{\"type\":\"string\",\"description\":\"MDX set expression "
                    + "(e.g. {[Product].[Products].Members}). Validated server-side: no MEMBER/SELECT/WITH "
                    + "keywords, no comments, balanced () and {}, references must resolve to known "
                    + "dimensions or an earlier named set; PII-annotated levels/measures are refused.\"}}}}";

    private static final String RUN_QUERY_SCHEMA = "{\"type\":\"object\",\"required\":[\"cube\",\"measures\"],"
            + "\"properties\":{"
            + "\"cube\":{\"description\":\"Cube id (string from list_cubes) or "
            + "{connectionName,catalog,schema,cubeName} object.\"},"
            + "\"measures\":{\"type\":\"array\",\"minItems\":1,\"items\":"
            + "{\"type\":\"object\",\"required\":[\"name\"],"
            + "\"properties\":{\"name\":{\"type\":\"string\"}}}},"
            + "\"rows\":{\"type\":\"array\"},"
            + "\"columns\":{\"type\":\"array\"},"
            + "\"filters\":{\"type\":\"array\"},"
            + "\"order\":{\"type\":\"array\"},"
            + "\"limit\":{\"type\":\"integer\",\"default\":" + RUN_QUERY_DEFAULT_LIMIT + ","
            + "\"description\":\"Max rows. Defaults to " + RUN_QUERY_DEFAULT_LIMIT
            + " when omitted; 0 or a negative value also becomes the default; values above "
            + RUN_QUERY_MAX_LIMIT + " are clamped to " + RUN_QUERY_MAX_LIMIT + ".\"},"
            + "\"visualTotals\":{\"type\":\"boolean\"},"
            + "\"nonEmpty\":{\"type\":\"boolean\"},"
            + NAMED_SETS_SCHEMA + ","
            + "\"format\":{\"type\":\"string\",\"enum\":[\"records\",\"matrix\"],"
            + "\"description\":\"Default records.\"}"
            + "},\"additionalProperties\":true}";

    private static final String PREVIEW_QUERY_SCHEMA = "{\"type\":\"object\",\"required\":[\"cube\",\"measures\"],"
            + "\"properties\":{"
            + "\"cube\":{},\"measures\":{\"type\":\"array\"},\"rows\":{\"type\":\"array\"},"
            + "\"columns\":{\"type\":\"array\"},\"filters\":{\"type\":\"array\"},"
            + "\"order\":{\"type\":\"array\"},\"limit\":{\"type\":\"integer\",\"default\":" + RUN_QUERY_DEFAULT_LIMIT
            + "},"
            + "\"visualTotals\":{\"type\":\"boolean\"},\"nonEmpty\":{\"type\":\"boolean\"},"
            + NAMED_SETS_SCHEMA
            + "},\"additionalProperties\":true}";

    // ---- Ossie tool schemas (parallel to the MDX ones above) ----

    private static final String LIST_OSSIE_MODELS_SCHEMA =
            "{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}";

    private static final String DESCRIBE_OSSIE_MODEL_SCHEMA = "{\"type\":\"object\","
            + "\"required\":[\"connection\",\"model\"],"
            + "\"properties\":{"
            + "\"connection\":{\"type\":\"string\","
            + "\"description\":\"Ossie connection name from list_ossie_models.\"},"
            + "\"model\":{\"type\":\"string\","
            + "\"description\":\"Semantic-model name from list_ossie_models.\"}"
            + "},\"additionalProperties\":false}";

    private static final String DESCRIBE_OSSIE_ONTOLOGY_SCHEMA = DESCRIBE_OSSIE_MODEL_SCHEMA;

    private static final String SEARCH_FIELD_VALUES_SCHEMA = "{\"type\":\"object\","
            + "\"required\":[\"connection\",\"dataset\",\"field\"],"
            + "\"properties\":{"
            + "\"connection\":{\"type\":\"string\"},"
            + "\"model\":{\"type\":\"string\","
            + "\"description\":\"Optional; defaults to the connection's model.\"},"
            + "\"dataset\":{\"type\":\"string\"},"
            + "\"field\":{\"type\":\"string\"},"
            + "\"q\":{\"type\":\"string\","
            + "\"description\":\"Optional substring filter (case-insensitive). Omit to list first N values.\"},"
            + "\"limit\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":200,\"default\":20}"
            + "},\"additionalProperties\":false}";

    private static final String RUN_OSSIE_QUERY_SCHEMA = "{\"type\":\"object\","
            + "\"required\":[\"connection\"],"
            + "\"properties\":{"
            + "\"connection\":{\"type\":\"string\"},"
            + "\"model\":{\"type\":\"string\"},"
            + "\"rows\":{\"type\":\"array\","
            + "\"items\":{\"type\":\"object\","
            + "\"required\":[\"dataset\",\"field\"],"
            + "\"properties\":{\"dataset\":{\"type\":\"string\"},\"field\":{\"type\":\"string\"}}}},"
            + "\"columns\":{\"type\":\"array\","
            + "\"items\":{\"type\":\"object\","
            + "\"required\":[\"dataset\",\"field\"],"
            + "\"properties\":{\"dataset\":{\"type\":\"string\"},\"field\":{\"type\":\"string\"}}}},"
            + "\"values\":{\"type\":\"array\","
            + "\"items\":{\"type\":\"object\","
            + "\"required\":[\"metric\"],"
            + "\"properties\":{\"metric\":{\"type\":\"string\"},\"aggregation\":{\"type\":\"string\"}}}},"
            + "\"filters\":{\"type\":\"array\"},"
            + "\"sorts\":{\"type\":\"array\"},"
            + "\"limit\":{\"type\":\"integer\"},"
            + "\"format\":{\"type\":\"string\",\"enum\":[\"records\",\"matrix\"],\"default\":\"records\"}"
            + "},\"additionalProperties\":false}";

    private static final String PREVIEW_OSSIE_QUERY_SCHEMA = "{\"type\":\"object\","
            + "\"required\":[\"connection\"],"
            + "\"properties\":{"
            + "\"connection\":{\"type\":\"string\"},"
            + "\"model\":{\"type\":\"string\"},"
            + "\"rows\":{\"type\":\"array\"},"
            + "\"columns\":{\"type\":\"array\"},"
            + "\"values\":{\"type\":\"array\"},"
            + "\"filters\":{\"type\":\"array\"},"
            + "\"sorts\":{\"type\":\"array\"},"
            + "\"limit\":{\"type\":\"integer\"}"
            + "},\"additionalProperties\":false}";

    private static final String DRILLTHROUGH_SCHEMA = "{\"type\":\"object\",\"required\":[\"queryId\"],"
            + "\"properties\":{"
            + "\"queryId\":{\"type\":\"string\","
            + "\"description\":\"queryId returned by a prior run_query call.\"},"
            + "\"maxrows\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":10000,\"default\":100,"
            + "\"description\":\"Mondrian-side row cap. Use this for the FoodMart sample cube.\"},"
            + "\"firstRowset\":{\"type\":\"integer\",\"minimum\":1,"
            + "\"description\":\"Warehouse-side rowset cap (Snowflake/BigQuery/XMLA). Safe to supply on Mondrian — "
            + "server falls back to MAXROWS automatically.\"},"
            + "\"returns\":{\"type\":\"string\","
            + "\"description\":\"Optional comma-separated column list to project a subset.\"}"
            + "},\"additionalProperties\":false}";

    private ObjectNode buildToolsList() {
        ArrayNode tools = MAPPER.createArrayNode();
        tools.add(tool(
                "list_cubes",
                "List every OLAP cube the current user can query. Use this first when you don't know "
                        + "what data is available — each entry has a one-line caption and the cube's default measure, "
                        + "which is usually enough to pick the right cube without describing each one. Returns at most "
                        + "a few dozen entries; not paginated.",
                LIST_CUBES_SCHEMA));
        tools.add(tool(
                "describe_cube",
                "Get the complete queryable structure of one cube: measures, dimensions, hierarchies, "
                        + "levels, and sample members with their MDX unique names. Always call this before run_query "
                        + "if you haven't seen the cube structure yet — it tells you exactly which names are valid "
                        + "and includes ready-made example query bodies.",
                DESCRIBE_CUBE_SCHEMA));
        tools.add(tool(
                "search_members",
                "Find the MDX unique names of members on a level by substring match. Use when the cube "
                        + "has more members at a level than describe_cube's sampleMembers covered (e.g. searching "
                        + "for a specific city, customer, or product brand), or when the user says \"filter by Italy\" "
                        + "and you need to confirm the spelling. Returns up to limit hits with caption + uniqueName.",
                SEARCH_MEMBERS_SCHEMA));
        tools.add(tool(
                "run_query",
                "Run an OLAP analytical query and get the results as records. This is the primary tool — "
                        + "most user questions land here. Build the request against the cube structure from "
                        + "describe_cube; the server validates every name and returns a 400 with a list of valid "
                        + "alternatives if any name is wrong, so don't pre-validate yourself. Default output is records "
                        + "(one object per row, keyed by column captions); pass format:\"matrix\" only if you need "
                        + "the position-indexed shape.",
                RUN_QUERY_SCHEMA));
        tools.add(tool(
                "preview_query",
                "Compile a query to MDX without executing it. Use when you want to show the user what "
                        + "the query will do, audit a generated query, or estimate cost before running an expensive "
                        + "aggregation. Validation runs the same as run_query — preview will return the same "
                        + "VALIDATION_ERROR shape if names don't resolve.",
                PREVIEW_QUERY_SCHEMA));
        tools.add(tool(
                "drillthrough",
                "Fetch the raw fact-table rows behind a specific query. Use when the user asks "
                        + "\"show me the underlying transactions\" or wants to inspect detail for a single cell. "
                        + "Pass the queryId returned by an earlier run_query call. Cells in the response are the "
                        + "same typed envelope as run_query — numeric warehouse columns get a parsed value.",
                DRILLTHROUGH_SCHEMA));
        // Ossie tools — only advertise when the resource is wired (deployments that
        // don't ship any Ossie datasources shouldn't see them in tools/list).
        if (aiOssieResource != null) {
            tools.add(tool(
                    "list_ossie_models",
                    "List every Ossie semantic model the current user can query. Use this first when the user "
                            + "asks about semantic-YAML models rather than OLAP cubes. Each entry has the connection "
                            + "name, model name, description, fact dataset, and dataset/metric counts.",
                    LIST_OSSIE_MODELS_SCHEMA));
            tools.add(tool(
                    "describe_ossie_model",
                    "Get the complete queryable structure of one Ossie model: datasets with fields (each carrying "
                            + "sample values, cardinality, and SQL type), metrics with their expressions + supported "
                            + "aggregation overrides, and relationships. Always call before run_ossie_query so you "
                            + "know which names resolve. Includes ready-made example bodies (simpleGroupBy, crosstab, "
                            + "topN) you can copy directly.",
                    DESCRIBE_OSSIE_MODEL_SCHEMA));
            tools.add(tool(
                    "describe_ossie_ontology",
                    "Get the OSI ontology block for an Ossie model — a knowledge-graph view of the entities "
                            + "(concepts) and the relationships between them (attributes, associations, derived). Use "
                            + "when the user asks about the model at the entity level (\"what concepts exist?\", "
                            + "\"what's connected to Airport?\") rather than the SQL-adjacent dataset level. Empty "
                            + "{ontology:[]} when the document doesn't declare one.",
                    DESCRIBE_OSSIE_ONTOLOGY_SCHEMA));
            tools.add(tool(
                    "search_field_values",
                    "Find distinct values of an Ossie field by substring match. Use when describe_ossie_model's "
                            + "sampleValues covered fewer than the user needs (searching for a specific state, brand, "
                            + "customer), or when the user says \"filter by Medicare\" and you want to confirm the "
                            + "exact spelling. Returns up to limit matches.",
                    SEARCH_FIELD_VALUES_SCHEMA));
            tools.add(tool(
                    "run_ossie_query",
                    "Run an Ossie shelf-state query. Primary tool for semantic-model queries. Build the request "
                            + "against describe_ossie_model's schema; the server validates every name and returns a "
                            + "VALIDATION_ERROR with an alternative list if any name is wrong. Records-format is "
                            + "default; pass format:\"matrix\" for the cellSetHeaders/cellSetBody envelope.",
                    RUN_OSSIE_QUERY_SCHEMA));
            tools.add(tool(
                    "preview_ossie_query",
                    "Compile a shelf-state query to SQL without executing. Use to show the user what the query "
                            + "will do, audit a generated query, or estimate cost. Validation runs the same as "
                            + "run_ossie_query — preview returns the same VALIDATION_ERROR shape if names don't "
                            + "resolve.",
                    PREVIEW_OSSIE_QUERY_SCHEMA));
        }
        ObjectNode result = MAPPER.createObjectNode();
        result.set("tools", tools);
        return result;
    }

    private ObjectNode tool(String name, String description, String schemaJson) {
        ObjectNode t = MAPPER.createObjectNode();
        t.put("name", name);
        t.put("description", description);
        try {
            t.set("inputSchema", MAPPER.readTree(schemaJson));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("inline tool schema unparseable: " + name, e);
        }
        return t;
    }

    /** Wrap a tool body in the MCP {@code CallToolResult} envelope:
     *  the body lands in {@code structuredContent} for agents that read
     *  structured JSON directly, and is also serialised into a single
     *  {@code text} content block for hosts that only support text content.
     *
     *  <p>saiku#878: MCP's {@code structuredContent} MUST be a JSON object, never a bare array
     *  (claude.ai's tool-result validator rejects arrays). Individual array-returning tools wrap
     *  under a meaningful key via {@link #wrapList} ("cubes", "members", "models"); this is the
     *  belt-and-suspenders guard so a future array-returning tool that forgets can't emit a
     *  spec-violating array — a bare array is wrapped under {@code items}, a null body becomes an
     *  empty object. Package-visible for unit testing. */
    ObjectNode wrapToolResult(JsonNode body) {
        JsonNode structured;
        if (body == null) {
            structured = MAPPER.createObjectNode();
        } else if (body.isArray()) {
            structured = MAPPER.createObjectNode().set("items", body);
        } else {
            structured = body;
        }
        ObjectNode result = MAPPER.createObjectNode();
        ArrayNode content = result.putArray("content");
        ObjectNode textBlock = content.addObject();
        textBlock.put("type", "text");
        try {
            textBlock.put("text", MAPPER.writeValueAsString(structured));
        } catch (JsonProcessingException e) {
            textBlock.put("text", String.valueOf(structured));
        }
        result.set("structuredContent", structured);
        result.put("isError", false);
        return result;
    }

    /* ------------------------------- helpers -------------------------------- */

    private String requireSession(String sessionId) {
        // initialize is allowed without a session id (it MINTS the id);
        // every other method MUST present one. The handshake order means
        // a client that skips initialize gets a structured 400 here rather
        // than a confusing tool-side error.
        if (sessionStore == null) return null;
        if (sessionId == null || sessionId.isBlank()) {
            throw new SessionRequiredException(
                    "Missing " + SESSION_HEADER + " header. Call initialize first to obtain a session id.");
        }
        McpSessionStore.McpSession s = sessionStore.touch(sessionId, currentPrincipal());
        if (s == null) {
            // Unknown, expired, or owned by a different principal (saiku#2542). The message is
            // deliberately uniform — a foreign principal must not be able to distinguish
            // "that id exists but is yours" from "no such session".
            throw new InvalidSessionException("Unknown or expired session id. Call initialize to start a new session.");
        }
        return sessionId;
    }

    /**
     * The authenticated caller's name, from the same Spring Security context every other
     * REST resource reads. Used to bind MCP sessions to their creating principal (saiku#2542).
     * Never throws — a broken context reads as an absent principal and denies session access.
     */
    private static String currentPrincipal() {
        try {
            org.springframework.security.core.Authentication auth =
                    org.springframework.security.core.context.SecurityContextHolder.getContext()
                            .getAuthentication();
            if (auth == null || auth.getName() == null) {
                return null;
            }
            return auth.getName();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String textOrNull(JsonNode n) {
        if (n == null || n.isNull()) return null;
        if (n.isTextual()) return n.asText();
        return n.asText();
    }

    private static String requiredString(JsonNode args, String key) {
        JsonNode v = args.get(key);
        if (v == null || v.isNull() || (v.isTextual() && v.asText().isEmpty())) {
            throw new InvalidArgsException("Missing required argument: " + key);
        }
        return v.asText();
    }

    private static String optionalString(JsonNode args, String key) {
        JsonNode v = args.get(key);
        if (v == null || v.isNull()) return null;
        String s = v.asText();
        return s.isEmpty() ? null : s;
    }

    private static int optionalInt(JsonNode args, String key, int defaultValue) {
        JsonNode v = args.get(key);
        if (v == null || v.isNull()) return defaultValue;
        if (v.isNumber()) return v.intValue();
        try {
            return Integer.parseInt(v.asText());
        } catch (NumberFormatException e) {
            throw new InvalidArgsException("Argument '" + key + "' must be an integer");
        }
    }

    private static Integer optionalIntOrNull(JsonNode args, String key) {
        JsonNode v = args.get(key);
        if (v == null || v.isNull()) return null;
        if (v.isNumber()) return v.intValue();
        try {
            return Integer.parseInt(v.asText());
        } catch (NumberFormatException e) {
            throw new InvalidArgsException("Argument '" + key + "' must be an integer");
        }
    }

    private static String saikuVersion() {
        String v = System.getProperty("saiku.version", "");
        return (v == null || v.isBlank()) ? "0.0.0" : v;
    }

    /* ----------------------------- JSON-RPC plumbing ------------------------ */

    private Response rpcResult(JsonNode idNode, JsonNode result, String sessionHeader) {
        ObjectNode envelope = MAPPER.createObjectNode();
        envelope.put("jsonrpc", "2.0");
        envelope.set("id", idNode == null ? MAPPER.nullNode() : idNode);
        envelope.set("result", result == null ? MAPPER.createObjectNode() : result);
        Response.ResponseBuilder rb = Response.ok(envelope);
        if (sessionHeader != null && !sessionHeader.isEmpty()) {
            rb.header(SESSION_HEADER, sessionHeader);
        }
        return rb.build();
    }

    private Response rpcError(JsonNode idNode, int code, String message, String sessionHeader) {
        ObjectNode envelope = MAPPER.createObjectNode();
        envelope.put("jsonrpc", "2.0");
        envelope.set("id", idNode == null ? MAPPER.nullNode() : idNode);
        ObjectNode err = envelope.putObject("error");
        err.put("code", code);
        err.put("message", message);
        Response.ResponseBuilder rb = Response.ok(envelope);
        if (sessionHeader != null && !sessionHeader.isEmpty()) {
            rb.header(SESSION_HEADER, sessionHeader);
        }
        return rb.build();
    }

    /* ---------------------------- typed exceptions -------------------------- */

    private static final class UnknownToolException extends RuntimeException {
        UnknownToolException(String message) {
            super(message);
        }
    }

    private static final class InvalidArgsException extends RuntimeException {
        InvalidArgsException(String message) {
            super(message);
        }
    }

    private static final class SessionRequiredException extends RuntimeException {
        SessionRequiredException(String message) {
            super(message);
        }
    }

    /** A session header was presented but the id is unknown, expired or foreign (saiku#2542) —
     * answered with a transport-level 404, per the streamable-http spec. */
    private static final class InvalidSessionException extends RuntimeException {
        InvalidSessionException(String message) {
            super(message);
        }
    }
}
