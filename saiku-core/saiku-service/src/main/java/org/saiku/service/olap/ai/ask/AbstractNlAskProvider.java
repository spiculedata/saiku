/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.olap.ai.ask;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Iterator;
import java.util.Optional;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.saiku.service.util.LimitedBody;

/**
 * Shared machinery for the HTTP-backed {@link NlAskProvider} implementations (Anthropic, OpenAI and
 * any future OpenAI-compatible provider).
 *
 * <p>The {@link #ask(NlAskRequest)} orchestration — build body, POST, classify the response, and
 * convert every failure mode into a {@link NlAskResponse#degraded(String, String)} instead of
 * throwing — is identical across providers and lives here as a {@code final} method, as is its
 * streaming twin {@link #askStreaming(NlAskRequest, NlAskStreamListener)} (saiku#1484). Everything
 * that genuinely differs between providers (endpoint, auth headers, request-body JSON shape,
 * response parsing, and how a stream of events folds back into a response body) is delegated to
 * small abstract hooks the subclasses override.
 *
 * <p>Security: the only place the API key touches the outbound request is {@link
 * #applyAuthHeaders(HttpRequest.Builder)} (the {@code x-api-key} / {@code Authorization: Bearer}
 * header). The key is never logged, never placed in the request body, and never echoed into a
 * degraded reason string.
 *
 * <p>Package-private by design — it is an internal sharing point, not a public extension API.
 */
abstract class AbstractNlAskProvider implements NlAskProvider {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(AbstractNlAskProvider.class);

    /** Name of the query-building tool. Picks when the user wants new data / a new breakdown. */
    protected static final String TOOL_NAME = "emit_query";

    /** Name of the off-topic refusal tool/function — the scope guardrail (security control). */
    protected static final String REFUSAL_TOOL_NAME = "refuse_off_topic";

    /**
     * Name of the insight tool — picks when the user asks for analysis of the currently-rendered
     * cellset ("spot trends", "what's interesting", "summarise this"). No query is built; the model
     * just returns markdown commentary on the cellset digest it was given.
     */
    protected static final String INSIGHT_TOOL_NAME = "emit_insight";

    /**
     * Name of the view-change tool — picks when the user asks to change how the existing cellset is
     * displayed ("switch to chart", "show this as a bar chart", "back to grid"). No query is built;
     * the UI applies viewMode + chartType.
     */
    protected static final String VIEW_CHANGE_TOOL_NAME = "emit_view_change";

    /**
     * Name of the email-draft tool — picks when the user explicitly asks to email / send the
     * currently-rendered cellset. No query is built; the model returns a short prose summary the app
     * uses as the pre-filled email body. Draft-only — the AI never sends.
     */
    protected static final String EMAIL_DRAFT_TOOL_NAME = "emit_email_draft";

    /**
     * Name of the dashboard-builder tool — picks when the user wants a multi-tile dashboard built
     * from one request. The model emits a title plus N tiles, each carrying its own AiQueryRequest
     * (the SAME shape {@code emit_query} uses). No query is executed; {@link AiAskService#buildDashboard}
     * validates every tile query against the live cube before returning the spec.
     */
    protected static final String DASHBOARD_TOOL_NAME = "emit_dashboard";

    /**
     * Chart-subtype allowlist advertised for a dashboard tile's {@code chartType}. Issue #1481:
     * this used to be a five-type "MVP set" (bar/line/pie/area/scatter) while the tile renderer
     * has drawn every palette type since the shared #1076 option builder landed — so eleven
     * chart types were unreachable as an AI-built dashboard tile while being fully renderable by
     * hand. It is now the canonical catalog, taken straight from {@link AiViewChangeCatalog} so
     * the dashboard tool and the view-change tool cannot drift, and the UI palette remains the
     * single source of truth behind that catalog.
     */
    protected static final java.util.List<String> DASHBOARD_CHART_TYPES =
            AiViewChangeCatalog.CHART_TYPE_IDS.stream().sorted().toList();

    /** Prefix on the degraded reason when the model refuses an off-topic question. */
    protected static final String REFUSAL_REASON_PREFIX = "OFF_TOPIC: ";

    /** Shared, thread-safe JSON mapper. */
    protected static final ObjectMapper MAPPER = new ObjectMapper();

    private final HttpClient http;

    protected AbstractNlAskProvider(HttpClient http) {
        this.http = http;
    }

    /** Default {@link HttpClient} shared by both providers — 15s connect timeout. */
    protected static HttpClient defaultHttpClient() {
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
    }

    // ---------- provider-specific hooks ----------

    /** The HTTPS endpoint to POST to. */
    protected abstract String endpoint();

    /** The model id echoed into responses and the request body. */
    protected abstract String model();

    /** Per-request timeout. */
    protected abstract Duration requestTimeout();

    /**
     * Apply the provider's authentication headers to the outbound request. This is the single
     * chokepoint where the API key touches the request — keep it header-only.
     */
    protected abstract void applyAuthHeaders(HttpRequest.Builder builder);

    /**
     * Serialise the provider-specific request body JSON. Package-private (not {@code protected}) so
     * the subclass overrides can keep their package-visible access used by the unit tests.
     */
    abstract String buildRequestBody(NlAskRequest request) throws IOException;

    /**
     * Parse the provider-specific response body into an {@link NlAskResponse}. Named distinctly from
     * the subclasses' {@code static parseToolResponse(String, String)} test entry points so the
     * static and instance methods don't clash on erasure.
     */
    protected abstract NlAskResponse doParseToolResponse(String body, String model) throws IOException;

    /**
     * Build the per-request decoder that folds a provider's streaming event sequence back into a
     * single non-streaming response body, calling the {@link NlAskStreamListener} as prose arrives
     * (saiku#1484). The assembled body is fed through {@link #doParseToolResponse} so a streamed
     * turn and a buffered turn run the <em>same</em> deserialisation — routing, degradation and
     * token accounting can never drift between the two paths.
     */
    abstract StreamDecoder streamDecoder();

    /**
     * A tool whose input contains prose worth streaming to a client as it is written. The
     * structured tools ({@code emit_query}, {@code emit_dashboard}) are excluded on purpose: half a
     * JSON query is not something a user should see tokens of, and the SSE contract already
     * documents that the QUERY intent carries no {@code chunk} events.
     */
    protected static boolean isProseTool(String toolName) {
        return INSIGHT_TOOL_NAME.equals(toolName)
                || EMAIL_DRAFT_TOOL_NAME.equals(toolName)
                || VIEW_CHANGE_TOOL_NAME.equals(toolName);
    }

    // ---------- orchestration (identical across providers) ----------

    @Override
    public final NlAskResponse ask(NlAskRequest request) {
        try {
            String body = buildRequestBody(request);
            HttpResponse<String> response =
                    http.send(postRequest(body), LimitedBody.string(LimitedBody.LLM_MAX_BYTES, requestTimeout()));
            if (response.statusCode() / 100 != 2) {
                return classifyHttpFailure(response.statusCode(), response.body(), retryAfterOf(response), model());
            }
            return doParseToolResponse(response.body(), model());
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return NlAskResponse.degraded("Transport error: " + e.getClass().getSimpleName(), model());
        } catch (RuntimeException e) {
            return NlAskResponse.degraded("Unexpected error: " + e.getClass().getSimpleName(), model());
        }
    }

    /**
     * True per-token streaming (saiku#1484): same request, {@code stream:true} added, response read
     * as an event stream. Prose reaches {@code listener} as the model writes it, and the final
     * {@link NlAskResponse} is produced by assembling the events back into a body and running the
     * ordinary parser over it — so the caller sees exactly the response a buffered call would have
     * returned, just sooner.
     *
     * <p>Every failure mode degrades exactly as {@link #ask} does: transport errors, non-2xx
     * upstream (including the 429 and transient-tool-error classification), a mid-stream provider
     * {@code error} event, and a sink that fails because the client hung up. A {@code null}
     * listener short-circuits to the buffered path so callers that don't want tokens pay nothing.
     */
    @Override
    public final NlAskResponse askStreaming(NlAskRequest request, NlAskStreamListener listener) {
        if (listener == null) {
            return ask(request);
        }
        try {
            String body = withStreamingFlag(buildRequestBody(request));
            HttpResponse<Stream<String>> response = http.send(
                    postRequest(body),
                    LimitedBody.of(HttpResponse.BodyHandlers.ofLines(), LimitedBody.LLM_MAX_BYTES, requestTimeout()));
            if (response.statusCode() / 100 != 2) {
                // The body is a Stream here, so materialise it before classifying — the error
                // reason and the 429 wait hint both need the text.
                return classifyHttpFailure(
                        response.statusCode(), readAll(response.body()), retryAfterOf(response), model());
            }
            long deadlineNanos = requestTimeout().toNanos();
            String assembled = consumeStream(
                    response.body().iterator(), streamDecoder(), model(), listener, System::nanoTime, deadlineNanos);
            return doParseToolResponse(assembled, model());
        } catch (StreamAbort abort) {
            return abort.response();
        } catch (UncheckedIOException e) {
            // How the line stream reports a body over the limits of LimitedBody, or a lost connection.
            return NlAskResponse.degraded("Transport error: " + e.getCause().getMessage(), model());
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return NlAskResponse.degraded("Transport error: " + e.getClass().getSimpleName(), model());
        } catch (RuntimeException e) {
            return NlAskResponse.degraded("Unexpected error: " + e.getClass().getSimpleName(), model());
        }
    }

    /** Build the POST for this provider: endpoint, timeout, JSON content type, auth headers. */
    private HttpRequest postRequest(String body) {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(endpoint()))
                .timeout(requestTimeout())
                .header("content-type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        applyAuthHeaders(builder);
        return builder.build();
    }

    /**
     * Add the {@code stream} flag to an already-built request body. Both supported providers take
     * the same boolean on the root object, so the default is shared; a provider that spells it
     * differently can override.
     */
    String withStreamingFlag(String body) throws IOException {
        com.fasterxml.jackson.databind.node.ObjectNode root =
                (com.fasterxml.jackson.databind.node.ObjectNode) MAPPER.readTree(body);
        root.put("stream", true);
        return MAPPER.writeValueAsString(root);
    }

    /** Map a non-2xx upstream response onto the right degradation (rate limit / retryable / plain). */
    private NlAskResponse classifyHttpFailure(int status, String body, Optional<String> retryAfter, String model) {
        // saiku#2797: the body can name the account, the deployment or a part of the key.
        String ref = UUID.randomUUID().toString().substring(0, 8);
        LOG.warn("AI provider answered HTTP {} [ref={}]: {}", status, ref, truncate(body, 500));
        String reason = "HTTP " + status + " from the AI provider; see the server log for ref " + ref;
        if (status == 429) {
            return NlAskResponse.rateLimited(reason, model, parseRetryAfterMs(retryAfter, body));
        }
        if (status == 400 && isTransientToolError(body)) {
            return NlAskResponse.retryableToolError(reason, model);
        }
        return NlAskResponse.degraded(reason, model);
    }

    private static Optional<String> retryAfterOf(HttpResponse<?> response) {
        return response.headers().firstValue("retry-after");
    }

    /** Materialise a streaming body — used only on the non-2xx branch, where we need the text. */
    private static String readAll(Stream<String> lines) {
        return lines.reduce(new StringBuilder(), (sb, line) -> sb.append(line).append('\n'), StringBuilder::append)
                .toString();
    }

    // ---------- streaming event pump ----------

    /**
     * Folds a provider's SSE lines into {@code decoder}, notifying {@code listener} as prose
     * arrives, and returns the assembled non-streaming response body.
     *
     * <p>Static and {@link Iterator}-based on purpose: the interesting behaviour (partial JSON,
     * interleaved block indices, mid-stream {@code error} events, the non-SSE fallback) is all in
     * here, and it is testable against a list of fixture lines with no HTTP involved.
     *
     * <p>Both vendors' streams end with a sentinel — {@code data: [DONE]} for OpenAI,
     * {@code message_stop} for Anthropic — and both ignore lines that aren't {@code data:}. If a
     * gateway answers a streaming request with a plain buffered JSON body instead (some
     * OpenAI-compatible servers do), no event is ever decoded and the raw text is returned
     * unchanged, so the call still succeeds with today's behaviour rather than degrading.
     *
     * @param clock monotonic nanosecond source; injectable so the deadline test is deterministic
     * @param budgetNanos total wall-clock budget for the stream; {@code 0} disables the check
     */
    static String consumeStream(
            Iterator<String> lines,
            StreamDecoder decoder,
            String model,
            NlAskStreamListener listener,
            LongSupplier clock,
            long budgetNanos)
            throws IOException {
        StringBuilder raw = new StringBuilder();
        int events = 0;
        long started = clock.getAsLong();
        while (lines.hasNext()) {
            String line = lines.next();
            // Before the line is looked at: keep-alive comments must not extend the time (saiku#2796).
            if (budgetNanos > 0 && clock.getAsLong() - started > budgetNanos) {
                throw new StreamAbort(NlAskResponse.degraded("provider stream timed out", model));
            }
            if (line == null || line.isEmpty()) {
                continue;
            }
            if (line.startsWith(":")) {
                continue; // SSE comment / keep-alive
            }
            raw.append(line).append('\n');
            if (!line.startsWith("data:")) {
                continue; // event:, id:, retry: — the data line carries everything we parse
            }
            // Each `data:` line is treated as one complete JSON payload, which is what both
            // vendors emit. The SSE grammar also allows a payload split across several `data:`
            // lines to be joined with newlines; neither Anthropic nor OpenAI does that, and a
            // joined buffer would have to be held until the blank separator line to be
            // parseable — a wait that would defeat the point of streaming.
            String data = line.length() > 5 && line.charAt(5) == ' ' ? line.substring(6) : line.substring(5);
            if (data.isEmpty() || "[DONE]".equals(data)) {
                continue;
            }
            try {
                decoder.accept(MAPPER.readTree(data), listener);
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                // JsonProcessingException is an IOException, so it has to be caught first —
                // otherwise a malformed event would be reported as a client disconnect.
                throw new StreamAbort(NlAskResponse.degraded("parse error: malformed stream event", model));
            } catch (java.io.IOException e) {
                // The sink is the client socket — a failure here is a disconnect, not a provider fault.
                throw new StreamAbort(NlAskResponse.degraded("stream consumer failed", model));
            }
            events++;
        }
        return events == 0 ? raw.toString() : decoder.assembledBody();
    }

    /** Unchecked carrier for a degrade decided while streaming, so the pump can bail out early. */
    static final class StreamAbort extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final transient NlAskResponse response;

        StreamAbort(NlAskResponse response) {
            super(null, null, false, false);
            this.response = response;
        }

        /** A stream-level failure the decoder decided on (e.g. a provider {@code error} event). */
        static StreamAbort of(String reason, String model) {
            return new StreamAbort(NlAskResponse.degraded(reason, model));
        }

        NlAskResponse response() {
            return response;
        }
    }

    /**
     * Folds one provider's streaming events into a non-streaming response body. Implementations are
     * per-provider and stateful (a decoder instance is used for exactly one request).
     */
    abstract static class StreamDecoder {

        /** Handle one decoded {@code data:} payload; call {@code listener} for any prose it carries. */
        abstract void accept(com.fasterxml.jackson.databind.JsonNode event, NlAskStreamListener listener)
                throws java.io.IOException;

        /**
         * The assembled response body, shaped exactly like the provider's non-streaming response so
         * the ordinary parser can consume it.
         */
        abstract String assembledBody() throws IOException;
    }

    // ---------- shared helpers ----------

    /** Matches vendor 429-body wait phrasing, e.g. "try again in 9.512s" / "try again in 2m1.2s". */
    private static final Pattern TRY_AGAIN_IN =
            Pattern.compile("try again in (?:([0-9]+)m)?([0-9]+(?:\\.[0-9]+)?)s", Pattern.CASE_INSENSITIVE);

    /**
     * Best-effort wait hint from a 429: prefer the standard {@code Retry-After} header (seconds,
     * possibly fractional), else parse the vendor body's "try again in Xs" phrasing, else 0
     * (unknown).
     */
    static long parseRetryAfterMs(HttpResponse<String> response) {
        return parseRetryAfterMs(response.headers().firstValue("retry-after"), response.body());
    }

    /**
     * Parse core for {@link #parseRetryAfterMs(HttpResponse)}, split out so it can be unit-tested
     * without needing a real {@code HttpResponse<String>}.
     */
    static long parseRetryAfterMs(Optional<String> retryAfterHeader, String body) {
        // 1) Retry-After header — seconds (integer or fractional). (HTTP-date form not expected
        // from LLM vendors.)
        if (retryAfterHeader.isPresent()) {
            try {
                double secs = Double.parseDouble(retryAfterHeader.get().trim());
                if (secs >= 0) {
                    return (long) Math.ceil(secs * 1000);
                }
            } catch (NumberFormatException ignore) {
                // fall through to body parse
            }
        }
        // 2) Body phrasing: "Please try again in 9.512s" / "try again in 2m1.2s" (Groq).
        if (body != null) {
            Matcher m = TRY_AGAIN_IN.matcher(body);
            if (m.find()) {
                long ms = 0;
                if (m.group(1) != null) {
                    ms += Long.parseLong(m.group(1)) * 60_000; // minutes
                }
                if (m.group(2) != null) {
                    ms += (long) Math.ceil(Double.parseDouble(m.group(2)) * 1000); // seconds
                }
                return ms;
            }
        }
        return 0L; // rate-limited, no parseable hint → caller uses its default
    }

    /**
     * A Groq/LLM "the model fumbled the tool-call format" 400 — transient, worth a re-ask. Detected by
     * the vendor error code {@code tool_use_failed} in the body. Other 400s (genuinely malformed
     * requests) are NOT transient and must NOT be retried, so they fall through to a plain degrade.
     */
    static boolean isTransientToolError(String body) {
        return body != null && body.contains("tool_use_failed");
    }

    /** Serialise the cube ref the model must echo back verbatim. */
    protected static String cubeRefJson(NlAskRequest request) {
        ObjectNode r = MAPPER.createObjectNode();
        r.put("connectionName", request.cubeRef().getConnectionName());
        r.put("catalog", request.cubeRef().getCatalog());
        r.put("schema", request.cubeRef().getSchema());
        r.put("cubeName", request.cubeRef().getCubeName());
        return r.toString();
    }

    /** Cap a string at {@code max} chars, appending {@code "..."} when truncated. */
    protected static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    /**
     * Builds the JSON Schema for the {@code emit_insight} tool's input. Provider-agnostic — both
     * Anthropic and OpenAI consume the same {@code {"type":"object", "properties":...}} shape under
     * their respective tool/function definitions.
     *
     * <p>Two fields: {@code markdown} (required, the analysis body) and {@code headline} (optional
     * 1-line summary the drawer can render above the body).
     */
    protected static ObjectNode insightInputSchema() {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("type", "object");
        ObjectNode props = root.putObject("properties");
        ObjectNode markdown = props.putObject("markdown");
        markdown.put("type", "string");
        markdown.put(
                "description",
                "The analysis itself as markdown — paragraphs, bullets, optional small tables. "
                        + "Keep it tight: 3-8 sentences for trend questions, 1-2 paragraphs for deeper "
                        + "asks. Reference specific row/column captions and figures from the cellset "
                        + "digest provided as context. Do NOT include the user's question back to them, "
                        + "do NOT prefix with 'Here is an analysis'.");
        ObjectNode headline = props.putObject("headline");
        headline.put("type", "string");
        headline.put(
                "description",
                "Optional 1-line headline (<=80 chars) shown above the markdown body in the drawer. "
                        + "Example: 'Revenue concentrated in Q4; CA leads by 38%.'");
        root.putArray("required").add("markdown");
        return root;
    }

    /**
     * Builds the JSON Schema for the {@code emit_email_draft} tool's input. Provider-agnostic — both
     * Anthropic and OpenAI consume the same {@code {"type":"object", "properties":...}} shape under
     * their respective tool/function definitions.
     *
     * <p>One field: {@code summary} (required, the email body).
     */
    protected static ObjectNode emailDraftInputSchema() {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("type", "object");
        ObjectNode props = root.putObject("properties");
        ObjectNode summary = props.putObject("summary");
        summary.put("type", "string");
        summary.put(
                "description",
                "The email body: a short plain-prose summary of the CURRENT cellset (2-3 sentences, "
                        + "reference specific figures from the digest). No greeting, no subject line.");
        root.putArray("required").add("summary");
        return root;
    }

    /**
     * Builds the JSON Schema for the {@code emit_dashboard} tool's input: a dashboard {@code title}
     * plus a non-empty {@code tiles} array. Each tile carries a plain-text {@code title}, a {@code
     * type} (chart | table | kpi), an optional {@code chartType} (only meaningful for chart tiles),
     * and a {@code query} whose schema is the CANONICAL AiQueryRequest schema — the exact same
     * document {@code emit_query} advertises, passed in as {@code aiQueryRequestSchema} so the two
     * never fork. Server-side validation ({@link AiAskService#buildDashboard}) is the real
     * guardrail; this schema just shapes the model's output.
     */
    protected static ObjectNode dashboardInputSchema(JsonNode aiQueryRequestSchema) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("type", "object");
        ObjectNode props = root.putObject("properties");

        ObjectNode title = props.putObject("title");
        title.put("type", "string");
        title.put("description", "Dashboard name — short plain text (no markup).");

        ObjectNode tiles = props.putObject("tiles");
        tiles.put("type", "array");
        tiles.put(
                "description",
                "The dashboard's tiles. Author a small, coherent set that together answers the "
                        + "request — one tile per distinct view of the cube.");
        ObjectNode tile = tiles.putObject("items");
        tile.put("type", "object");
        ObjectNode tileProps = tile.putObject("properties");

        ObjectNode tileTitle = tileProps.putObject("title");
        tileTitle.put("type", "string");
        tileTitle.put("description", "Tile heading — short plain text (no markup).");

        ObjectNode type = tileProps.putObject("type");
        type.put("type", "string");
        ArrayNode typeEnum = type.putArray("enum");
        typeEnum.add("chart");
        typeEnum.add("table");
        typeEnum.add("kpi");
        type.put(
                "description", "Tile kind: 'chart' for a chart render, 'table' for a grid, 'kpi' for a single figure.");

        ObjectNode chartType = tileProps.putObject("chartType");
        chartType.put("type", "string");
        ArrayNode chartEnum = chartType.putArray("enum");
        for (String id : DASHBOARD_CHART_TYPES) {
            chartEnum.add(id);
        }
        // The per-id hints are appended here (not just to the view-change tool description): without
        // them the model sees sixteen ids with no guidance and defaults to the first one. This is the
        // same catalog text the view-change tool gets, so both tools reason identically (#1481).
        chartType.put(
                "description",
                "Chart subtype. Only meaningful when type='chart'; omit otherwise. Pick the one that fits "
                        + "the query's shape — e.g. line/area for a time dimension, bar/stackedBar for categorical "
                        + "comparison, pie/donut/treemap for part-to-whole over few categories, heatmap for two "
                        + "categorical dims, scatter/bubble for two or three measures, waterfall for sequential "
                        + "+/- contributions, map for a geographic dimension. Full catalog:\n"
                        + chartTypeCatalogText());

        // The tile query IS an AiQueryRequest — reference the same schema emit_query advertises so
        // the tile-query contract and the single-query contract can never drift.
        tileProps.set("query", aiQueryRequestSchema);

        tile.putArray("required").add("title").add("type").add("query");
        root.putArray("required").add("title").add("tiles");
        return root;
    }

    /**
     * Builds the JSON Schema for the {@code emit_view_change} tool's input. {@code viewMode} +
     * {@code chartType} are constrained to the canonical catalog in {@link AiViewChangeCatalog}; the
     * routing layer rejects any value outside the enum lists.
     *
     * <p>The tool description (per-provider, not here) enumerates the chart-type catalog with hints
     * so the model has enough context to pick well.
     */
    protected static ObjectNode viewChangeInputSchema() {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("type", "object");
        ObjectNode props = root.putObject("properties");

        ObjectNode viewMode = props.putObject("viewMode");
        viewMode.put("type", "string");
        ArrayNode viewEnum = viewMode.putArray("enum");
        for (String v : AiViewChangeCatalog.VIEW_MODES) {
            viewEnum.add(v);
        }
        viewMode.put("description", "Target view mode: 'grid' for tabular cellset, 'chart' for a chart render.");

        ObjectNode chartType = props.putObject("chartType");
        chartType.put("type", "string");
        ArrayNode chartEnum = chartType.putArray("enum");
        for (String id : AiViewChangeCatalog.CHART_TYPE_IDS) {
            chartEnum.add(id);
        }
        chartType.put(
                "description",
                "Chart-type id. Only meaningful when viewMode='chart'. Pick the one that fits the "
                        + "cellset shape: line/area for time series, bar/stackedBar for categorical "
                        + "comparisons, pie/donut/treemap for part-to-whole with few categories, "
                        + "heatmap for matrix views, map for geo dims. See the per-id hints above.");

        ObjectNode reason = props.putObject("reason");
        reason.put("type", "string");
        reason.put(
                "description",
                "Optional 1-sentence rationale shown in the drawer "
                        + "('Time-series → line chart fits best.', 'Few categories → pie.').");

        root.putArray("required").add("viewMode");
        return root;
    }

    /**
     * Build a human-readable enumeration of the chart-type catalog suitable for inclusion in the
     * tool description. Each line: {@code "- <id> (<label>, <group>): <hint>"}. The LLM reads this
     * once to learn what each id maps to so it picks sensibly.
     */
    protected static String chartTypeCatalogText() {
        StringBuilder sb = new StringBuilder();
        for (java.util.Map<String, String> entry : AiViewChangeCatalog.CHART_TYPES) {
            sb.append("- ")
                    .append(entry.get("id"))
                    .append(" (")
                    .append(entry.get("label"))
                    .append(", ")
                    .append(entry.get("group"))
                    .append("): ")
                    .append(entry.get("hint"))
                    .append('\n');
        }
        return sb.toString();
    }
}
