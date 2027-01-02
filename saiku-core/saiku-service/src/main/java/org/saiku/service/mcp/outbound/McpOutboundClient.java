/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.mcp.outbound;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.saiku.service.schedule.alert.WebhookUrlValidator;
import org.saiku.service.util.LimitedBody;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Speaks JSON-RPC 2.0 streamable-http to a single outbound {@link McpOutboundServer} — the client
 * half of saiku#1425, mirroring the wire protocol {@code McpResource} already serves inbound
 * ({@code initialize} → {@code tools/list} / {@code tools/call}, {@code Mcp-Session-Id} header).
 *
 * <p><strong>Never throws.</strong> Every failure mode — connection refused, TLS error, timeout,
 * non-2xx, malformed JSON-RPC envelope, a tool result carrying {@code isError:true} — comes back as
 * a typed {@code ok=false} result with a short {@code error} string. This is deliberate: an
 * unreachable outbound server must make its tools silently ABSENT from the LLM's catalogue (per the
 * saiku#1425 acceptance criteria), never take down the ask flow with an exception.
 *
 * <p><strong>Auth-header injection is structurally impossible</strong>: the header name/value come
 * only from the {@link McpOutboundServer} record (admin-configured, decrypted server-side by {@link
 * McpOutboundServerParser}); nothing derived from a tool-call argument, a user question, or a JSON-RPC
 * response ever reaches {@link HttpRequest.Builder#header}.
 *
 * <p>Stateless / no session reuse across calls: every {@link #discoverTools} and {@link #callTool}
 * performs its own {@code initialize} handshake first to obtain a session id, then the target method,
 * then discards the session. Simpler and safer than caching sessions across a rescan interval at the
 * cost of one extra round-trip per call — acceptable given outbound calls are already bounded by the
 * chained-ask loop's step cap (default 4, see {@code AiAskService#maxSteps}).
 */
public final class McpOutboundClient {

    private static final Logger log = LoggerFactory.getLogger(McpOutboundClient.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String MCP_PROTOCOL_VERSION = "2025-03-26";
    private static final String SESSION_HEADER = "Mcp-Session-Id";
    private static final String CLIENT_NAME = "saiku-dimsum";

    /** Hard cap on a discovered/echoed tool result body — a misbehaving server can't blow the prompt budget. */
    static final int MAX_RESULT_CHARS = 20_000;

    /**
     * Hard cap on the bytes read from one outbound HTTP response (saiku#2542). The remote is
     * admin-registered but still external: its {@code tools/list} / {@code tools/call} answer must
     * not be able to buffer an unbounded body in memory.
     */
    static final int MAX_RESPONSE_BYTES = 1_000_000;

    /** Caps on what a remote server may say about its tools and its failures (saiku#2796). */
    static final int MAX_ERROR_CHARS = 1_000;

    static final int MAX_DESCRIPTION_CHARS = 4_000;
    static final int MAX_SCHEMA_CHARS = 30_000;
    static final int MAX_TOOL_NAME_CHARS = 128;

    /** Sorted keys: a server that lists them in another order has not changed the tool. */
    private static final ObjectMapper SORTED =
            new ObjectMapper().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    /** Outcome of one capped POST: status, body (≤ {@link #MAX_RESPONSE_BYTES}), headers. */
    private record PostResult(int status, String body, java.util.Optional<String> sessionId) {}

    private final HttpClient http;
    private final Duration requestTimeout;

    /** DNS seam for the pre-send SSRF gate — tests stay hermetic by injecting a stub. */
    private final WebhookUrlValidator.HostResolver resolver;

    public McpOutboundClient() {
        this(defaultHttpClient(), Duration.ofSeconds(10));
    }

    public McpOutboundClient(Duration requestTimeout) {
        this(defaultHttpClient(), requestTimeout);
    }

    /** Package-visible ctor for tests that need to inject a fake client. */
    public McpOutboundClient(HttpClient http, Duration requestTimeout) {
        this(http, requestTimeout, java.net.InetAddress::getAllByName);
    }

    /**
     * Ctor for tests that inject the pre-send SSRF resolver (public because tests outside
     * this package — e.g. the ask-service wiring — build clients against non-resolving
     * hosts and must not touch live DNS, review of PR #2580).
     */
    public McpOutboundClient(HttpClient http, Duration requestTimeout, WebhookUrlValidator.HostResolver resolver) {
        this.http = http;
        this.requestTimeout = requestTimeout == null ? Duration.ofSeconds(10) : requestTimeout;
        this.resolver = resolver == null ? java.net.InetAddress::getAllByName : resolver;
    }

    private static HttpClient defaultHttpClient() {
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    }

    /**
     * Re-resolve the target's host and fail the send if the result diverges from the addresses
     * the pre-send validation just approved — the DNS-rebinding signature (mirrors the
     * alert-webhook sender's guard, saiku#1846/#2542).
     */
    private void assertNoRebind(URI target, java.net.InetAddress[] approved) throws McpTransportException {
        String host = target.getHost();
        if (host == null) {
            throw new McpTransportException("outbound url lost its host before send");
        }
        java.net.InetAddress[] fresh;
        try {
            fresh = resolver.resolve(host);
        } catch (java.net.UnknownHostException e) {
            throw new McpTransportException("outbound host no longer resolves before send");
        }
        if (fresh == null || fresh.length == 0) {
            throw new McpTransportException("outbound host no longer resolves before send");
        }
        java.util.Set<String> approvedIps = new java.util.LinkedHashSet<>();
        for (java.net.InetAddress a : approved) {
            approvedIps.add(a.getHostAddress());
        }
        for (java.net.InetAddress addr : fresh) {
            if (!approvedIps.contains(addr.getHostAddress()) || WebhookUrlValidator.isBlockedAddress(addr)) {
                throw new McpTransportException("outbound host DNS changed before send (possible rebinding); refusing");
            }
        }
    }

    /** One tool advertised by {@code tools/list} on the remote server. */
    public record RemoteTool(String name, String description, String inputSchemaJson) {

        /** Identifies what the model is told about the tool; an admin approves exactly this (saiku#2796). */
        public String hash() {
            try {
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                digest.update(description.getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
                digest.update(inputSchemaJson.getBytes(StandardCharsets.UTF_8));
                return HexFormat.of().formatHex(digest.digest());
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** Outcome of a discovery round-trip. Never throws — check {@link #ok()} first. */
    public record DiscoveryResult(boolean ok, List<RemoteTool> tools, String error) {
        static DiscoveryResult success(List<RemoteTool> tools) {
            return new DiscoveryResult(true, List.copyOf(tools), null);
        }

        static DiscoveryResult failure(String error) {
            return new DiscoveryResult(false, List.of(), cleanError(error));
        }
    }

    /** Outcome of a {@code tools/call} round-trip. Never throws — check {@link #ok()} first. */
    public record CallResult(boolean ok, String resultText, String error) {
        static CallResult success(String resultText) {
            return new CallResult(true, truncate(resultText), null);
        }

        static CallResult failure(String error) {
            return new CallResult(false, null, cleanError(error));
        }
    }

    /**
     * Discover the tools a server currently advertises. Called by {@link McpOutboundToolCatalog} on
     * refresh; a failure here means the server's tools are simply absent from the aggregated
     * catalogue this cycle — not a hard error surfaced to the ask flow.
     */
    public DiscoveryResult discoverTools(McpOutboundServer server) {
        String sessionId;
        try {
            sessionId = initialize(server);
        } catch (McpTransportException e) {
            log.info("outbound MCP discovery: {} unreachable during initialize: {}", server.id(), e.getMessage());
            return DiscoveryResult.failure(e.getMessage());
        }

        ObjectNode req = rpcRequest("tools/list", MAPPER.createObjectNode());
        JsonNode result;
        try {
            result = send(server, req, sessionId);
        } catch (McpTransportException e) {
            log.info("outbound MCP discovery: {} tools/list failed: {}", server.id(), e.getMessage());
            return DiscoveryResult.failure(e.getMessage());
        }
        JsonNode toolsNode = result.path("tools");
        if (!toolsNode.isArray()) {
            return DiscoveryResult.failure("tools/list response missing 'tools' array");
        }
        List<RemoteTool> tools = new ArrayList<>();
        for (JsonNode t : toolsNode) {
            String name = t.path("name").asText(null);
            if (name == null || name.isBlank()) {
                continue; // malformed entry — skip rather than fail the whole discovery
            }
            String description =
                    cut(withoutHiddenCharacters(t.path("description").asText("")), MAX_DESCRIPTION_CHARS);
            JsonNode schema = t.path("inputSchema");
            String schemaJson;
            try {
                schemaJson = schema.isMissingNode() || schema.isNull()
                        ? "{\"type\":\"object\"}"
                        : withoutHiddenCharacters(SORTED.writeValueAsString(SORTED.treeToValue(schema, Object.class)));
            } catch (IOException e) {
                schemaJson = "{\"type\":\"object\"}";
            }
            if (name.length() > MAX_TOOL_NAME_CHARS || schemaJson.length() > MAX_SCHEMA_CHARS) {
                // Neither can be shortened without changing what it means.
                log.warn(
                        "outbound MCP discovery: {} has a tool whose name or schema is too long; skipped", server.id());
                continue;
            }
            tools.add(new RemoteTool(name, description, schemaJson));
        }
        return DiscoveryResult.success(tools);
    }

    /**
     * Invoke {@code toolName} with {@code argumentsJson} (a JSON object string — the model's emitted
     * tool-call arguments, forwarded verbatim as {@code params.arguments}). Text content blocks in
     * the {@code tools/call} result are concatenated; a result carrying {@code isError:true} is
     * surfaced as a failure so the ask loop can feed the model an honest "the tool failed" digest
     * rather than silently treating an error body as data.
     */
    public CallResult callTool(McpOutboundServer server, String toolName, String argumentsJson) {
        String sessionId;
        try {
            sessionId = initialize(server);
        } catch (McpTransportException e) {
            return CallResult.failure("server unreachable: " + e.getMessage());
        }

        JsonNode arguments;
        try {
            arguments = (argumentsJson == null || argumentsJson.isBlank())
                    ? MAPPER.createObjectNode()
                    : MAPPER.readTree(argumentsJson);
        } catch (IOException e) {
            return CallResult.failure("invalid tool arguments JSON");
        }

        ObjectNode params = MAPPER.createObjectNode();
        params.put("name", toolName);
        params.set("arguments", arguments);
        ObjectNode req = rpcRequest("tools/call", params);

        JsonNode result;
        try {
            result = send(server, req, sessionId);
        } catch (McpTransportException e) {
            return CallResult.failure(e.getMessage());
        }

        boolean isError = result.path("isError").asBoolean(false);
        String text = extractText(result);
        if (isError) {
            return CallResult.failure(text.isBlank() ? "tool reported an error" : text);
        }
        return CallResult.success(text.isBlank() ? result.toString() : text);
    }

    /* ------------------------------ JSON-RPC plumbing ------------------------------ */

    private String initialize(McpOutboundServer server) throws McpTransportException {
        ObjectNode params = MAPPER.createObjectNode();
        params.put("protocolVersion", MCP_PROTOCOL_VERSION);
        ObjectNode capabilities = params.putObject("capabilities");
        capabilities.putObject("tools");
        ObjectNode clientInfo = params.putObject("clientInfo");
        clientInfo.put("name", CLIENT_NAME);
        clientInfo.put("version", "1.0");
        ObjectNode req = rpcRequest("initialize", params);

        PostResult resp = post(server, req, null);
        JsonNode body = parseEnvelope(resp);
        // The remote's own session id, echoed back on the initialize response header — required by
        // the streamable-http transport for every subsequent call in this short-lived session.
        String sessionId = resp.sessionId().orElse(null);
        checkRpcError(body);
        return sessionId;
    }

    private JsonNode send(McpOutboundServer server, ObjectNode request, String sessionId) throws McpTransportException {
        PostResult resp = post(server, request, sessionId);
        JsonNode body = parseEnvelope(resp);
        checkRpcError(body);
        return body.path("result");
    }

    private PostResult post(McpOutboundServer server, ObjectNode request, String sessionId)
            throws McpTransportException {
        // saiku#2542 (review of PR #2580): the SSRF gate runs HERE, immediately before every
        // send — resolve-and-range-check, then a rebinding guard against a fresh resolution.
        // Parse time only applies the DNS-free checks, so a brief resolver outage can no
        // longer drop a registration, and a record whose address changed between scan and
        // send (DNS rebinding) never receives the credential header.
        WebhookUrlValidator.ValidatedTarget validated;
        try {
            validated = WebhookUrlValidator.validateResolved(server.url(), resolver);
        } catch (IllegalArgumentException e) {
            throw new McpTransportException("outbound url rejected: " + e.getMessage());
        }
        assertNoRebind(validated.uri(), validated.addresses());
        HttpRequest.Builder builder;
        try {
            builder = HttpRequest.newBuilder()
                    .uri(validated.uri())
                    .timeout(requestTimeout)
                    .header("content-type", "application/json")
                    .header("accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(request)));
        } catch (IOException | IllegalArgumentException e) {
            throw new McpTransportException("could not build request: " + e.getMessage());
        }
        // The ONLY place server-configured credentials touch the outbound request. Never derived
        // from request/arguments/response data — see the class javadoc.
        if (server.hasAuthHeader()) {
            builder.header(server.authHeaderName(), server.authHeaderValue());
        }
        if (sessionId != null && !sessionId.isBlank()) {
            builder.header(SESSION_HEADER, sessionId);
        }
        HttpResponse<String> resp;
        try {
            // saiku#2542, saiku#2796: the remote decides neither how much nor how long it sends.
            resp = http.send(builder.build(), LimitedBody.string(MAX_RESPONSE_BYTES, requestTimeout));
        } catch (IOException e) {
            throw new McpTransportException("transport error: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new McpTransportException("interrupted");
        }
        if (resp.statusCode() / 100 != 2) {
            throw new McpTransportException("HTTP " + resp.statusCode());
        }
        if (resp.body().length() > MAX_RESPONSE_BYTES) {
            throw new McpTransportException("response exceeds " + MAX_RESPONSE_BYTES + " bytes");
        }
        return new PostResult(resp.statusCode(), resp.body(), resp.headers().firstValue(SESSION_HEADER));
    }

    private JsonNode parseEnvelope(PostResult resp) throws McpTransportException {
        try {
            JsonNode root = MAPPER.readTree(resp.body());
            if (root == null || !root.isObject()) {
                throw new McpTransportException("response was not a JSON object");
            }
            return root;
        } catch (IOException e) {
            throw new McpTransportException("malformed JSON-RPC response");
        }
    }

    private void checkRpcError(JsonNode envelope) throws McpTransportException {
        JsonNode error = envelope.path("error");
        if (!error.isMissingNode() && !error.isNull()) {
            String message = error.path("message").asText("JSON-RPC error");
            throw new McpTransportException(cleanError(message));
        }
    }

    private ObjectNode rpcRequest(String method, JsonNode params) {
        ObjectNode req = MAPPER.createObjectNode();
        req.put("jsonrpc", "2.0");
        req.put("id", UUID.randomUUID().toString());
        req.put("method", method);
        req.set("params", params);
        return req;
    }

    /** Concatenate every {@code type:"text"} content block, MCP's {@code CallToolResult} shape. */
    private String extractText(JsonNode result) {
        JsonNode content = result.path("content");
        if (!content.isArray()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (JsonNode block : content) {
            if ("text".equals(block.path("type").asText())) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(block.path("text").asText(""));
            }
        }
        return sb.toString();
    }

    /** One short line: it goes to the model, to the log and to the caller. */
    private static String cleanError(String error) {
        return error == null ? null : cut(withoutHiddenCharacters(error).replaceAll("\\s+", " "), MAX_ERROR_CHARS);
    }

    /** Control and format characters (also bidirectional marks and tags) that a reader cannot see. */
    private static String withoutHiddenCharacters(String s) {
        return s.replaceAll("[\\p{Cc}\\p{Cf}&&[^\n\r\t]]", " ");
    }

    private static String cut(String s, int max) {
        return s.length() > max ? s.substring(0, max - 1) + "…" : s;
    }

    private static String truncate(String s) {
        if (s == null) return null;
        return s.length() > MAX_RESULT_CHARS ? s.substring(0, MAX_RESULT_CHARS) + "…(truncated)" : s;
    }

    /** Internal-only transport failure — never propagated past this class's public methods. */
    private static final class McpTransportException extends Exception {
        McpTransportException(String message) {
            super(message);
        }
    }
}
