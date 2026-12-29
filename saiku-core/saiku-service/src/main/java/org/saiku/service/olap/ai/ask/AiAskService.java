/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.olap.ai.ask;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.saiku.olap.dto.resultset.CellDataSet;
import org.saiku.olap.query2.ThinQuery;
import org.saiku.service.mcp.outbound.McpOutboundClient;
import org.saiku.service.mcp.outbound.McpOutboundToolCatalog;
import org.saiku.service.mcp.outbound.McpOutboundToolDescriptor;
import org.saiku.service.olap.ThinQueryService;
import org.saiku.service.olap.ai.AiAxisSelection;
import org.saiku.service.olap.ai.AiCubeMetadataService;
import org.saiku.service.olap.ai.AiCubeRef;
import org.saiku.service.olap.ai.AiDataKind;
import org.saiku.service.olap.ai.AiFilterSelection;
import org.saiku.service.olap.ai.AiMeasureSelection;
import org.saiku.service.olap.ai.AiNamedSet;
import org.saiku.service.olap.ai.AiPolicyGuard;
import org.saiku.service.olap.ai.AiQueryRequest;
import org.saiku.service.olap.ai.AiRequestJsonSchema;
import org.saiku.service.olap.ai.AiSchema;
import org.saiku.service.olap.ai.AiSchemaConverter;
import org.saiku.service.olap.ai.KAnonymityFilter;
import org.saiku.service.olap.ai.audit.AiAuditEntry;
import org.saiku.service.olap.ai.audit.AiAuditLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Orchestrator for the natural-language ask layer.
 *
 * <p>Composes three pieces:
 *
 * <ol>
 *   <li>Loads the {@link AiSchema} for the requested cube via the existing
 *       {@link AiCubeMetadataService} (same path as {@code /ai/schema}). The schema is the only
 *       grounding the LLM gets — there's nothing else it can use to invent names.
 *   <li>Calls the configured {@link NlAskProvider} with the schema, the AiQueryRequest JSON Schema,
 *       and the user's question + history.
 *   <li>Deserialises the model's JSON output into an {@link AiQueryRequest} so the caller can route
 *       it through the existing {@code /ai/query} converter unchanged.
 * </ol>
 *
 * <p>Execution of the resulting {@link AiQueryRequest} is the resource's concern; this service
 * stops at producing a typed request the user could have authored by hand.
 */
public class AiAskService {

    private static final Logger log = LoggerFactory.getLogger(AiAskService.class);

    private final AiCubeMetadataService metadataService;
    private final NlAskProvider provider;
    private final ObjectMapper mapper;

    /**
     * Skill catalogue used by this service. Injected by Spring via {@link #setSkills} — kept as a
     * mutable field (not a ctor arg) so existing wiring (two-arg ctor) can stay unchanged, and so
     * tests can install a null registry to exercise the un-skilled code path.
     */
    private AgentSkillRegistry skills;

    /**
     * Agent-space catalogue (saiku#1440). Same wiring model as skills — optional, injected via
     * setter so the classic ask path stays working when spaces aren't configured.
     */
    private AgentSpaceRegistry spaces;

    /**
     * Certified-query catalogue (saiku#1430). Optional, injected via setter so the classic ask path
     * keeps working on instances with no certified directory. When wired, an ask whose intent
     * overlaps a certified {@code matchIntent} short-circuits to that query — executed verbatim,
     * never re-derived by the model. See {@link #certifiedMatch} for the exact routing conditions.
     */
    private CertifiedQueryRegistry certifiedQueries;

    /**
     * Dedicated LLM-egress guard (Option A). Answers "may cell data leave the box to a third-party
     * LLM vendor?" — resolved from {@code SAIKU_AI_LLM_EGRESS} / {@code ai.llm.egress}, SEPARATE
     * from the data-return {@link AiPolicyGuard} on {@code SAIKU_AI_POLICY}. Injected via setter so
     * existing two-arg construction stays unchanged. FAIL-CLOSED: a null (unwired) guard is treated
     * as "egress not permitted", so an unconfigured instance strips cell data from the prompt rather
     * than leaking it.
     */
    private AiPolicyGuard egressGuard;

    /** Pure schema→ThinQuery converter (stateless), same instance-per-service pattern as AiQueryResource. */
    private final AiSchemaConverter converter = new AiSchemaConverter();

    /**
     * Executes a converted {@link org.saiku.olap.query2.ThinQuery} to a {@code CellDataSet}.
     * Setter-injected (wired to {@code thinQueryBean} in saiku-beans.xml) so existing two-arg
     * construction and every unit test that builds this service without an executor stay
     * unchanged. Null when unwired — the chained-ask loop (a later task) treats a null executor
     * as "server-side execution unavailable".
     */
    private ThinQueryService thinQueryService;

    /**
     * K-anonymity small-cell suppression applied to the executed {@code CellDataSet} before it is
     * digested and fed back to the model — parity with the masking every other egress path (records
     * / matrix format via {@code AiQueryResource}) already applies. Setter-injected (wired to
     * {@code kAnonymityFilter} in saiku-beans.xml), same optional-field pattern as {@link
     * #egressGuard} / {@link #thinQueryService}. Null-tolerant: an unwired filter means no masking
     * is applied here, but that's safe rather than a leak — every OTHER egress path still applies
     * its own {@code kAnonymityFilter} bean, and the loop is fail-closed on egress itself (schema-only
     * stops before any cell data is even executed/digested).
     */
    private KAnonymityFilter kAnonymityFilter;

    /**
     * Outbound MCP tool catalogue (saiku#1425) — admin-registered external servers whose ENABLED
     * tools the {@link #askChained} loop offers to the LLM alongside the built-in emit_* tools, and
     * dispatches through when the model calls one. Optional, setter-injected like {@link #skills} /
     * {@link #spaces}; {@code null} means outbound MCP isn't configured on this instance, and the
     * chained loop simply never advertises any {@code mcp__*} tools. NOT wired into the classic
     * single-shot {@link #ask} path — that call has no execute-and-continue loop to dispatch a tool
     * call through, so advertising one there would let the model "call" a tool that's never invoked.
     */
    private McpOutboundToolCatalog mcpOutbound;

    /**
     * saiku#2585: audit log for model-chosen outbound MCP calls — approve, decline and pre-trusted
     * each write one entry carrying the tool, the server, the chain step and {@code modelChosen:
     * true}. Optional (setter-injected, mirrors {@code McpResource}'s posture): null/unenabled means
     * the calls still work, they just are not audited here (the /ai/ filter still audits the HTTP
     * ask itself).
     */
    private AiAuditLog auditLog;

    /**
     * saiku#2585: parked model-chosen outbound calls awaiting user confirmation. Bounded + TTL'd —
     * see {@link McpPendingCallStore}.
     */
    private final McpPendingCallStore<PendingMcpAsk> pendingMcpCalls = new McpPendingCallStore<>();

    public AiAskService(AiCubeMetadataService metadataService, NlAskProvider provider) {
        this(metadataService, provider, defaultMapper());
    }

    public AiAskService(AiCubeMetadataService metadataService, NlAskProvider provider, ObjectMapper mapper) {
        this.metadataService = Objects.requireNonNull(metadataService, "metadataService");
        this.provider = Objects.requireNonNull(provider, "provider");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
    }

    /** Spring setter — wired to {@code skillRegistryBean} in {@code saiku-beans.xml}. */
    public void setSkills(AgentSkillRegistry skills) {
        this.skills = skills;
    }

    /**
     * Skill catalogue used by this service, if wired. May be {@code null} on legacy setups without
     * skills configured — the REST resource guards on that before delegating.
     */
    public AgentSkillRegistry skills() {
        return skills;
    }

    /** Spring setter — wired to {@code agentSpaceRegistryBean} in {@code saiku-beans.xml}. */
    public void setSpaces(AgentSpaceRegistry spaces) {
        this.spaces = spaces;
    }

    /** Agent-space catalogue, or {@code null} if the operator hasn't configured one. */
    public AgentSpaceRegistry spaces() {
        return spaces;
    }

    /** Spring setter — wired to {@code certifiedQueryRegistryBean} in {@code saiku-beans.xml}. */
    public void setCertifiedQueries(CertifiedQueryRegistry certifiedQueries) {
        this.certifiedQueries = certifiedQueries;
    }

    /** Certified-query catalogue used by this service, if wired. */
    public CertifiedQueryRegistry certifiedQueries() {
        return certifiedQueries;
    }

    /** Spring setter — wired to {@code mcpOutboundToolCatalogBean} in {@code saiku-beans.xml}. */
    public void setMcpOutbound(McpOutboundToolCatalog mcpOutbound) {
        this.mcpOutbound = mcpOutbound;
    }

    /** Outbound MCP tool catalogue, or {@code null} if the operator hasn't configured any servers. */
    public McpOutboundToolCatalog mcpOutbound() {
        return mcpOutbound;
    }

    /** Spring setter — wired to {@code aiAuditLog} in {@code saiku-beans.xml} (saiku#2585). */
    public void setAuditLog(AiAuditLog auditLog) {
        this.auditLog = auditLog;
    }

    /** Spring setter — wired to {@code aiLlmEgressGuard} in {@code saiku-beans.xml}. */
    public void setEgressGuard(AiPolicyGuard egressGuard) {
        this.egressGuard = egressGuard;
    }

    /** The dedicated LLM-egress guard, or {@code null} if not wired (treated as egress-denied). */
    public AiPolicyGuard egressGuard() {
        return egressGuard;
    }

    /** Spring setter — wired to {@code thinQueryBean} in {@code saiku-beans.xml}. */
    public void setThinQueryService(ThinQueryService thinQueryService) {
        this.thinQueryService = thinQueryService;
    }

    /** The query executor, or {@code null} if not wired. */
    public ThinQueryService thinQueryService() {
        return thinQueryService;
    }

    /** Spring setter — wired to {@code kAnonymityFilter} in {@code saiku-beans.xml}. */
    public void setKAnonymityFilter(KAnonymityFilter kAnonymityFilter) {
        this.kAnonymityFilter = kAnonymityFilter;
    }

    /** The k-anonymity filter, or {@code null} if not wired (no grid masking applied). */
    public KAnonymityFilter kAnonymityFilter() {
        return kAnonymityFilter;
    }

    /** The stateless schema→ThinQuery converter. */
    public AiSchemaConverter converter() {
        return converter;
    }

    /**
     * Whether cell data (the cellset digest) may egress to the LLM vendor under the active egress
     * posture. FAIL-CLOSED: a null guard, or a guard that doesn't permit {@link
     * AiDataKind#AGGREGATED_RESULT_VALUES}, returns {@code false} — the digest is stripped and the
     * prompt is schema-only.
     */
    public boolean permitsCellDataEgress() {
        return egressGuard != null && egressGuard.canSend(AiDataKind.AGGREGATED_RESULT_VALUES);
    }

    /**
     * Send-time re-gate of the conversation {@code history} (saiku#1553). When the active egress
     * posture forbids aggregated cell data ({@code !permitsCellDataEgress()}), DROP every
     * assistant-role turn and keep only the user's own words. Assistant turns replay the model's
     * previously emitted figures ({@code emit_insight} / {@code emit_email_draft} markdown carrying
     * cell-derived values); replaying them back to the LLM would egress that data even at
     * schema-only — the killer case being a turn-1 {@code aggregated} insight the client re-sends at
     * a turn-2 {@code schema-only} posture. History is client-supplied and untrusted every turn, so
     * this send-time gate is the only enforceable control (mirrors the {@code cellsetDigest} strip).
     *
     * <p>Returns a NEW list — never mutates the caller-owned {@code history}. Fail-closed at the call
     * site: this runs whenever egress isn't permitted, including the null/unwired-guard case.
     */
    private static List<NlAskMessage> dropAssistantTurns(List<NlAskMessage> history) {
        if (history == null || history.isEmpty()) {
            return List.of();
        }
        List<NlAskMessage> kept = new ArrayList<>(history.size());
        for (NlAskMessage m : history) {
            if (m != null && m.role() == NlAskMessage.Role.USER) {
                kept.add(m);
            }
        }
        return kept;
    }

    /**
     * Send-time re-gate of the {@code currentQuery} snapshot (saiku#1553, saiku#2542). When the
     * active egress posture forbids aggregated cell data ({@code !permitsCellDataEgress()}),
     * redact a COPY of the query whose EVERY member-bearing list is cleared — {@code
     * filters[].members}, {@code rows[].members} and {@code columns[].members} all carry MDX
     * member unique names like {@code [Customers].[John Smith]} (a cell-derived selection), and
     * {@code namedSets[].expression} is raw MDX that can embed them too — while KEEPING the
     * query structure: measures / rows / columns / cube / the dimension+hierarchy+level refs
     * that shape them. The model still sees what the query is shaped like without seeing which
     * members were picked.
     *
     * <p>Copy-not-mutate (saiku#1553): the redaction is applied to a mapper round-trip copy so the
     * caller-owned {@code currentQuery} object is never touched. Fail-closed: if the copy can't be
     * made, returns {@code null} so the current-query context block is omitted entirely rather than
     * risk leaking members.
     */
    private AiQueryRequest redactFilterMembers(AiQueryRequest currentQuery) {
        if (currentQuery == null) {
            return null;
        }
        AiQueryRequest copy;
        try {
            copy = mapper.readValue(mapper.writeValueAsString(currentQuery), AiQueryRequest.class);
        } catch (JsonProcessingException e) {
            log.debug("currentQuery member redaction copy failed; omitting current-query context", e);
            return null;
        }
        if (copy.getFilters() != null) {
            for (AiFilterSelection f : copy.getFilters()) {
                f.setMembers(new ArrayList<>());
            }
        }
        // saiku#2542: rows/columns member lists carry the same kind of names and were previously
        // left intact; named sets carry raw MDX expressions that can embed member unique names.
        if (copy.getRows() != null) {
            for (AiAxisSelection a : copy.getRows()) {
                a.setMembers(new ArrayList<>());
            }
        }
        if (copy.getColumns() != null) {
            for (AiAxisSelection a : copy.getColumns()) {
                a.setMembers(new ArrayList<>());
            }
        }
        if (copy.getNamedSets() != null) {
            for (AiNamedSet ns : copy.getNamedSets()) {
                ns.setExpression("");
            }
        }
        return copy;
    }

    /**
     * Whether the underlying provider can answer a real request. Surfaced by the
     * {@code /ai/ask/health} endpoint so the UI can hide the "Ask the AI" button on instances that
     * haven't wired up an LLM key.
     */
    public boolean isConfigured() {
        return provider.isConfigured();
    }

    /**
     * Result of an {@link #ask(AiCubeRef, String, List)} call.
     *
     * <p>Exactly one of {@code request} / {@code insight} / {@code viewChange} / {@code
     * emailDraft} / {@code certifiedQuery} is non-null on success (matched to {@link #kind()});
     * all are null on degraded.
     *
     * <p>saiku#1918 (17d, CWE-770): {@code inputTokens} / {@code outputTokens} are the provider's
     * own reported usage for the turn ({@code -1} when it reported none). They exist so the web layer
     * can charge a real budget against what was actually spent — a per-minute CALL cap cannot tell
     * a 200-token question from a 90k-token schema dump, and only one of those is worth a dollar.
     */
    public record AskOutcome(
            Kind kind,
            boolean degraded,
            String reason,
            AiQueryRequest request,
            AiInsight insight,
            AiViewChange viewChange,
            AiEmailDraft emailDraft,
            String model,
            SpaceAccess denial,
            McpToolCallSummary mcpToolCall,
            CertifiedQuery certifiedQuery,
            McpPendingToolCall pendingMcpTool,
            int inputTokens,
            int outputTokens) {

        /** Back-compatible 12-component form (no reported token usage). */
        public AskOutcome(
                Kind kind,
                boolean degraded,
                String reason,
                AiQueryRequest request,
                AiInsight insight,
                AiViewChange viewChange,
                AiEmailDraft emailDraft,
                String model,
                SpaceAccess denial,
                McpToolCallSummary mcpToolCall,
                CertifiedQuery certifiedQuery) {
            this(
                    kind,
                    degraded,
                    reason,
                    request,
                    insight,
                    viewChange,
                    emailDraft,
                    model,
                    denial,
                    mcpToolCall,
                    certifiedQuery,
                    null,
                    -1,
                    -1);
        }

        /** Back-compatible 10-component form (no certified query, no reported token usage). */
        public AskOutcome(
                Kind kind,
                boolean degraded,
                String reason,
                AiQueryRequest request,
                AiInsight insight,
                AiViewChange viewChange,
                AiEmailDraft emailDraft,
                String model,
                SpaceAccess denial,
                McpToolCallSummary mcpToolCall) {
            this(kind, degraded, reason, request, insight, viewChange, emailDraft, model, denial, mcpToolCall, null);
        }

        /** Back-compatible form carrying provider-reported usage but no MCP call or certified query. */
        public AskOutcome(
                Kind kind,
                boolean degraded,
                String reason,
                AiQueryRequest request,
                AiInsight insight,
                AiViewChange viewChange,
                AiEmailDraft emailDraft,
                String model,
                SpaceAccess denial,
                int inputTokens,
                int outputTokens) {
            this(
                    kind,
                    degraded,
                    reason,
                    request,
                    insight,
                    viewChange,
                    emailDraft,
                    model,
                    denial,
                    null,
                    null,
                    null,
                    inputTokens,
                    outputTokens);
        }

        /** Back-compatible 9-component form (no MCP tool call, certified query or token usage). */
        public AskOutcome(
                Kind kind,
                boolean degraded,
                String reason,
                AiQueryRequest request,
                AiInsight insight,
                AiViewChange viewChange,
                AiEmailDraft emailDraft,
                String model,
                SpaceAccess denial) {
            this(
                    kind,
                    degraded,
                    reason,
                    request,
                    insight,
                    viewChange,
                    emailDraft,
                    model,
                    denial,
                    null,
                    null,
                    null,
                    -1,
                    -1);
        }

        /** Total provider-reported tokens for this turn; {@code 0} when nothing was reported. */
        public long totalTokens() {
            if (inputTokens < 0 && outputTokens < 0) return 0L;
            return Math.max(0, inputTokens) + Math.max(0, outputTokens);
        }

        public enum Kind {
            QUERY,
            INSIGHT,
            VIEW_CHANGE,
            EMAIL_DRAFT,
            /**
             * saiku#1430 — the ask matched a certified {@code matchIntent}, so the admin-approved
             * query is executed verbatim instead of being re-derived by the model. Carries no
             * {@code request}: there is no model-authored {@link AiQueryRequest} to convert, because
             * the model was never asked. {@link #certifiedQuery()} is the authority.
             */
            CERTIFIED,
            /**
             * saiku#1425: the model called an admin-enabled outbound MCP tool. Intermediate-only —
             * {@link #askChained} dispatches the call and loops again; this kind never terminates a
             * chain by itself (a step cap or a later terminal tool does). Carries no {@link #request}
             * / {@link #insight} / etc — see {@link #mcpToolCall} instead.
             */
            MCP_TOOL_CALL,
            /**
             * saiku#2585: the model chose an outbound MCP tool whose server is NOT pre-trusted, so
             * the call is parked pending user confirmation — {@link #pendingMcpTool()} names the
             * tool, server, arguments and chain step, and NOTHING has been sent yet. Terminal for
             * the HTTP turn that produced it; {@code POST /ai/ask/mcp/{pendingId}/approve} executes
             * the call and resumes the chain, {@code .../decline} stops it for good.
             */
            MCP_TOOL_PENDING
        }

        public static AskOutcome ok(AiQueryRequest request, String model) {
            return new AskOutcome(Kind.QUERY, false, null, request, null, null, null, model, SpaceAccess.OK, null);
        }

        public static AskOutcome ok(AiQueryRequest request, String model, int in, int out) {
            return new AskOutcome(Kind.QUERY, false, null, request, null, null, null, model, SpaceAccess.OK, in, out);
        }

        public static AskOutcome okInsight(AiInsight insight, String model) {
            return new AskOutcome(Kind.INSIGHT, false, null, null, insight, null, null, model, SpaceAccess.OK, null);
        }

        public static AskOutcome okInsight(AiInsight insight, String model, int in, int out) {
            return new AskOutcome(Kind.INSIGHT, false, null, null, insight, null, null, model, SpaceAccess.OK, in, out);
        }

        public static AskOutcome okViewChange(AiViewChange viewChange, String model) {
            return new AskOutcome(
                    Kind.VIEW_CHANGE, false, null, null, null, viewChange, null, model, SpaceAccess.OK, null);
        }

        public static AskOutcome okViewChange(AiViewChange viewChange, String model, int in, int out) {
            return new AskOutcome(
                    Kind.VIEW_CHANGE, false, null, null, null, viewChange, null, model, SpaceAccess.OK, in, out);
        }

        public static AskOutcome okEmailDraft(AiEmailDraft emailDraft, String model) {
            return new AskOutcome(
                    Kind.EMAIL_DRAFT, false, null, null, null, null, emailDraft, model, SpaceAccess.OK, null);
        }

        /** saiku#1425: the model called {@code mcpToolCall.qualifiedName()}; see {@link McpToolCallSummary}. */
        public static AskOutcome okMcpToolCall(McpToolCallSummary mcpToolCall, String model) {
            return new AskOutcome(
                    Kind.MCP_TOOL_CALL, false, null, null, null, null, null, model, SpaceAccess.OK, mcpToolCall);
        }

        /**
         * saiku#2585: the model chose an outbound call that needs user confirmation first. Terminal
         * for this HTTP turn; the pending record names everything the client (and the audit trail)
         * needs to decide it.
         */
        public static AskOutcome okMcpToolPending(McpPendingToolCall pending, String model) {
            return new AskOutcome(
                    Kind.MCP_TOOL_PENDING,
                    false,
                    null,
                    null,
                    null,
                    null,
                    null,
                    model,
                    SpaceAccess.OK,
                    null,
                    null,
                    pending,
                    -1,
                    -1);
        }

        /**
         * Certified-run outcome (saiku#1430). {@code model} is null: no LLM was consulted, which is
         * the whole point — a certified answer is a fixed artefact, not a generation.
         */
        public static AskOutcome okCertified(CertifiedQuery certified) {
            return new AskOutcome(
                    Kind.CERTIFIED, false, null, null, null, null, null, null, SpaceAccess.OK, null, certified);
        }

        public static AskOutcome okEmailDraft(AiEmailDraft emailDraft, String model, int in, int out) {
            return new AskOutcome(
                    Kind.EMAIL_DRAFT, false, null, null, null, null, emailDraft, model, SpaceAccess.OK, in, out);
        }

        /** Provider-side degrade (transport/parse/refusal) — carries no space-scope denial. */
        public static AskOutcome degraded(String reason, String model) {
            return new AskOutcome(null, true, reason, null, null, null, null, model, SpaceAccess.OK, null);
        }

        public static AskOutcome degraded(String reason, String model, int in, int out) {
            return new AskOutcome(null, true, reason, null, null, null, null, model, SpaceAccess.OK, in, out);
        }

        /**
         * Space-scope denial (saiku#1465). The {@code denial} code lets the web layer map to a real
         * HTTP status without prose-prefix matching on {@link #reason()}.
         */
        public static AskOutcome degraded(String reason, String model, SpaceAccess denial) {
            return new AskOutcome(null, true, reason, null, null, null, null, model, denial, null);
        }
    }

    /**
     * saiku#1425: one outbound MCP tool call the chained-ask loop made on the model's behalf, kept
     * for transparency in the step transcript the client renders (mirrors how a QUERY step shows the
     * request it built).
     *
     * @param qualifiedName the {@code mcp__<server>__<tool>} name the model called.
     * @param argumentsJson the raw arguments JSON the model emitted.
     * @param resultDigest the (possibly truncated) text result fed back to the model; {@code null}
     *     when the call failed — see {@code error}.
     * @param error true when the call failed (unreachable server, remote tool error, …); {@code
     *     resultDigest} then carries the failure reason instead of a result, matching what the model
     *     was actually told.
     */
    public record McpToolCallSummary(String qualifiedName, String argumentsJson, String resultDigest, boolean error) {}

    /**
     * saiku#2585: one model-chosen outbound MCP tool call parked awaiting user confirmation. The ask
     * response carries this verbatim — the client shows the user exactly WHAT will be called (tool +
     * arguments), WHERE it will go (server) and WHERE in the chain the model asked for it (step),
     * and sends {@code pendingId} back on the approve/decline endpoints. {@code serverId} /
     * {@code toolName} are the resolved server and tool behind {@code qualifiedName}; never null on
     * a pending state (an unresolvable name is refused locally without a confirmation round-trip).
     */
    public record McpPendingToolCall(
            String pendingId, String qualifiedName, String serverId, String toolName, String argumentsJson, int step) {}

    /**
     * saiku#2585: the parked continuation state behind a {@link McpPendingToolCall} — everything the
     * approve endpoint needs to execute the call and resume the chain exactly where it paused.
     * Mutable holder (not a record) because the loop parks the SAME {@link ChainRun} it is still
     * mutating: the pending step is appended and {@code nextStep} advanced after the park.
     */
    private static final class PendingMcpAsk {
        final String qualifiedName;
        final String serverId;
        final String toolName;
        final String argumentsJson;
        final int step;
        ChainConfig cfg;
        ChainRun run;
        boolean hitStepLimitAfterResume;
        String model;
        String callId;

        PendingMcpAsk(String qualifiedName, String serverId, String toolName, String argumentsJson, int step) {
            this.qualifiedName = qualifiedName;
            this.serverId = serverId;
            this.toolName = toolName;
            this.argumentsJson = argumentsJson;
            this.step = step;
        }
    }

    /**
     * saiku#2585: the immutable per-chain inputs {@code askChained} computes once in its preamble —
     * bundled so a chain paused for MCP confirmation can resume later (the approve endpoint) without
     * re-deriving any of it.
     */
    private record ChainConfig(
            AiCubeRef ref,
            String effectiveQuestion,
            String schemaJson,
            String requestSchemaJson,
            List<NlAskMessage> hist,
            String skillsFragment,
            String currentQueryJson,
            NlAskRequest.ForceTool ft,
            boolean forceReport,
            int cap,
            List<McpOutboundToolDescriptor> mcpToolsForChain,
            boolean hadCellsetOnScreen) {}

    /**
     * saiku#2585: the mutable per-chain state the loop advances — steps, transcript, digest and cost
     * counters. Extracted from {@code askChained}'s locals so a paused chain's state survives the
     * HTTP turn that created it and resumes on the approve turn.
     */
    private static final class ChainRun {
        final List<AskOutcome> steps = new ArrayList<>();
        final List<ToolTurn> transcript = new ArrayList<>();
        String turnDigest;
        int nextStep;
        int providerCalls;
        long inputTokens;
        long outputTokens;
        String lastModel;
        boolean hitStepLimit;
        long chainStartNanos;
    }

    /**
     * Ordered transcript of one chained ask: each step reuses the single-turn {@link AskOutcome}
     * (QUERY for a built+executed query, INSIGHT/VIEW_CHANGE/EMAIL_DRAFT for a terminal, or a
     * degraded step for an error / policy stop). {@code hitStepLimit} is true when the cap was
     * reached while the model was still emitting queries (no report produced).
     *
     * <p>saiku#1918 (17d): {@code providerCalls} and the token totals are the chain's real cost. A
     * chain is billed as ONE unit by the per-minute limiter, but it is up to {@code maxSteps}
     * provider round-trips, each re-sending the cube schema — so "one call" and "one call's worth
     * of money" diverge by an order of magnitude. Charging the chain's actual usage is the only way
     * a daily token budget means anything on this endpoint.
     */
    public record AskChain(
            List<AskOutcome> steps, boolean hitStepLimit, int providerCalls, long inputTokens, long outputTokens) {

        /** Legacy shape: a chain with no usage accounting. */
        public AskChain(List<AskOutcome> steps, boolean hitStepLimit) {
            this(steps, hitStepLimit, 0, 0L, 0L);
        }

        /** Total provider-reported tokens across every round-trip in the chain. */
        public long totalTokens() {
            return inputTokens + outputTokens;
        }
    }

    /**
     * Translate a natural-language question against the cube pointed to by {@code ref}.
     *
     * @param ref cube to target; must be non-null and have a non-null cubeName
     * @param question free-form English question; must be non-blank
     * @param history prior turns; may be null / empty for single-shot asks
     */
    public AskOutcome ask(AiCubeRef ref, String question, List<NlAskMessage> history) {
        return ask(ref, question, history, null, NlAskRequest.ForceTool.AUTO, null);
    }

    public AskOutcome ask(AiCubeRef ref, String question, List<NlAskMessage> history, String cellsetDigest) {
        return ask(ref, question, history, cellsetDigest, NlAskRequest.ForceTool.AUTO, null);
    }

    public AskOutcome ask(
            AiCubeRef ref,
            String question,
            List<NlAskMessage> history,
            String cellsetDigest,
            NlAskRequest.ForceTool forceTool) {
        return ask(ref, question, history, cellsetDigest, forceTool, null);
    }

    /**
     * Same as {@link #ask(AiCubeRef, String, List)} but accepts the user's currently-rendered
     * cellset as a markdown digest AND a tool-choice override. The digest lets the model pick
     * {@link AskOutcome.Kind#INSIGHT} (analyse the current data) or {@link
     * AskOutcome.Kind#VIEW_CHANGE} (pick the right chart) in addition to {@link
     * AskOutcome.Kind#QUERY}. When {@code cellsetDigest} is null/blank, the model has no data
     * context and can only build queries.
     *
     * <p>{@code forceTool} narrows the provider's tool list when the user explicitly picked an
     * intent in the drawer's mode picker. Default {@link NlAskRequest.ForceTool#AUTO} leaves all
     * four tools available so the LLM routes by question shape.
     */
    public AskOutcome ask(
            AiCubeRef ref,
            String question,
            List<NlAskMessage> history,
            String cellsetDigest,
            NlAskRequest.ForceTool forceTool,
            AiQueryRequest currentQuery) {
        return askInternal(ref, question, history, cellsetDigest, forceTool, currentQuery, null, null);
    }

    /**
     * True per-token streaming variant of {@link #ask(AiCubeRef, String, List, String,
     * NlAskRequest.ForceTool, AiQueryRequest)} (saiku#1484): the model's prose reaches
     * {@code listener} while it is being written, and the returned {@link AskOutcome} is the same
     * one the buffered call produces. Pass {@code null} for {@code listener} to get the buffered
     * behaviour.
     *
     * <p>Every guard the buffered path applies — schema load, egress strip of the digest /
     * currentQuery / history, slash-command expansion, space scoping — is applied identically here,
     * because it is the same method with a sink attached.
     */
    public AskOutcome askStreaming(
            AiCubeRef ref,
            String question,
            List<NlAskMessage> history,
            String cellsetDigest,
            NlAskRequest.ForceTool forceTool,
            AiQueryRequest currentQuery,
            NlAskStreamListener listener) {
        return askInternal(ref, question, history, cellsetDigest, forceTool, currentQuery, null, listener);
    }

    /**
     * Space-scoped ask (saiku#1440). The persona referenced by {@code spaceId} pins the cube
     * allowlist, filters the skill catalogue, and prepends its {@code systemPrompt} to the LLM
     * system message. Callers can't escape the persona by injecting a cube ref outside the
     * allowlist — the enforcement is server-side.
     *
     * <p>When {@code ref} is null, the space's {@link AgentSpace#defaultCube() default cube} is
     * used. When both are set, {@code ref} must be in the allowlist or the call returns
     * {@code degraded("FORBIDDEN: …")}. When the space doesn't exist, returns
     * {@code degraded("space not found: …")}.
     */
    public AskOutcome askInSpace(
            String spaceId,
            AiCubeRef ref,
            String question,
            List<NlAskMessage> history,
            String cellsetDigest,
            NlAskRequest.ForceTool forceTool,
            AiQueryRequest currentQuery) {
        return askInSpaceStreaming(spaceId, ref, question, history, cellsetDigest, forceTool, currentQuery, null);
    }

    /**
     * Space-scoped ask with the model's prose streamed to {@code listener} as it is written
     * (saiku#1484). Twin of {@link #askInSpace} — same allowlist enforcement, same pre-LLM scope
     * decision, same post-LLM re-check of the cube the model actually emitted; the only difference
     * is that the provider call streams.
     */
    public AskOutcome askInSpaceStreaming(
            String spaceId,
            AiCubeRef ref,
            String question,
            List<NlAskMessage> history,
            String cellsetDigest,
            NlAskRequest.ForceTool forceTool,
            AiQueryRequest currentQuery,
            NlAskStreamListener listener) {
        if (spaces == null) {
            return AskOutcome.degraded(
                    "agent spaces are not configured on this instance", null, SpaceAccess.SPACES_NOT_CONFIGURED);
        }
        if (spaceId == null || spaceId.isBlank()) {
            return AskOutcome.degraded("space id required", null, SpaceAccess.SPACE_NOT_FOUND);
        }
        java.util.Optional<AgentSpace> maybe = spaces.get(spaceId);
        if (maybe.isEmpty()) {
            return AskOutcome.degraded("space not found: " + spaceId, null, SpaceAccess.SPACE_NOT_FOUND);
        }
        AgentSpace space = maybe.get();
        AiCubeRef effectiveRef = ref != null ? ref : space.defaultCube();
        if (effectiveRef == null) {
            return AskOutcome.degraded("space has no cubes in its allowlist", null, SpaceAccess.FORBIDDEN);
        }
        if (!space.allowsCube(effectiveRef)) {
            // Persona guardrail — the caller tried to point the space at a cube outside its
            // allowlist. Deny loudly rather than silently rewrite to the default; a UI that hands
            // us a stale cube ref should get corrected, not silently reinterpreted.
            return AskOutcome.degraded(
                    "FORBIDDEN: cube " + effectiveRef.getCubeName() + " is not in space '" + spaceId + "' allowlist",
                    null,
                    SpaceAccess.FORBIDDEN);
        }
        return askInternal(effectiveRef, question, history, cellsetDigest, forceTool, currentQuery, space, listener);
    }

    /**
     * Result of a synchronous space-access pre-flight — the input-side scope decision, made
     * without calling the LLM. Lets a streaming endpoint map a scope denial to a real HTTP status
     * (403 / 404 / 503) <em>before</em> it commits to a 200 event-stream, instead of burying the
     * denial in an in-band SSE error event (saiku#1454). The post-LLM re-check of the model's
     * emitted cube (saiku#1453) still runs inside {@link #askInSpace}; this only covers the
     * caller-supplied ref.
     */
    public enum SpaceAccess {
        OK,
        SPACES_NOT_CONFIGURED,
        SPACE_NOT_FOUND,
        FORBIDDEN
    }

    /**
     * Pre-flight the caller-supplied cube ref against the space's allowlist without invoking the
     * provider. Mirrors the guard sequence at the top of {@link #askInSpace} so the two agree on
     * what a scope denial is. Cheap (registry lookup only) — safe to call before streaming starts.
     */
    public SpaceAccess checkSpaceAccess(String spaceId, AiCubeRef ref) {
        if (spaces == null) {
            return SpaceAccess.SPACES_NOT_CONFIGURED;
        }
        if (spaceId == null || spaceId.isBlank()) {
            return SpaceAccess.SPACE_NOT_FOUND;
        }
        java.util.Optional<AgentSpace> maybe = spaces.get(spaceId);
        if (maybe.isEmpty()) {
            return SpaceAccess.SPACE_NOT_FOUND;
        }
        AgentSpace space = maybe.get();
        AiCubeRef effectiveRef = ref != null ? ref : space.defaultCube();
        if (effectiveRef == null || !space.allowsCube(effectiveRef)) {
            return SpaceAccess.FORBIDDEN;
        }
        return SpaceAccess.OK;
    }

    /** Fed-back result rows are capped to match the client-side cellset digest's 50-row cap. */
    private static final int CHAIN_DIGEST_MAX_ROWS = 50;

    /**
     * Cap on the number of provider round-trips {@link #askChained} will make in one call. Read
     * from env {@code SAIKU_AI_MAX_STEPS} first (so ops can tune it without a {@code -D}), else
     * system property {@code saiku.ai.ask.max-steps}, else default 4; clamped to [1, 8].
     */
    private static int maxSteps() {
        String v = System.getenv("SAIKU_AI_MAX_STEPS");
        if (v == null || v.isBlank()) v = System.getProperty("saiku.ai.ask.max-steps");
        int n = 4;
        if (v != null && !v.isBlank()) {
            try {
                n = Integer.parseInt(v.trim());
            } catch (NumberFormatException ignore) {
                // fall through to the default
            }
        }
        return Math.max(1, Math.min(8, n));
    }

    /**
     * When true (default), a chained turn that FOLLOWS an executed query is forced to the report
     * (emit_insight) tool only — dropping the emit_query schema (~9k tokens) so the loop fits tight
     * LLM token-per-minute limits. Set false to keep full multi-turn agency (the model may issue
     * another query mid-chain), e.g. for the dashboard builder.
     */
    private static boolean forceReportAfterQuery() {
        String v = System.getenv("SAIKU_AI_CHAIN_FORCE_REPORT");
        if (v == null || v.isBlank()) v = System.getProperty("saiku.ai.ask.chain.forceReportAfterQuery");
        return v == null || v.isBlank() || Boolean.parseBoolean(v.trim()); // default TRUE
    }

    /**
     * Max in-loop retries when the LLM returns a rate-limit (HTTP 429). Default 2; 0 disables paced
     * retry. Read from env {@code SAIKU_AI_CHAIN_RATELIMIT_RETRIES} first, else system property
     * {@code saiku.ai.ask.chain.rateLimitRetries}, clamped to [0, 5].
     */
    private static int rateLimitRetries() {
        String v = System.getenv("SAIKU_AI_CHAIN_RATELIMIT_RETRIES");
        if (v == null || v.isBlank()) v = System.getProperty("saiku.ai.ask.chain.rateLimitRetries");
        int n = 2;
        if (v != null && !v.isBlank()) {
            try {
                n = Integer.parseInt(v.trim());
            } catch (NumberFormatException ignore) {
                // fall through to the default
            }
        }
        return Math.max(0, Math.min(5, n));
    }

    /**
     * Hard cap on each rate-limit wait (ms). Default 20000; keeps a slow LLM from pinning the
     * request thread. Read from env {@code SAIKU_AI_CHAIN_RATELIMIT_MAX_WAIT_MS} first, else system
     * property {@code saiku.ai.ask.chain.rateLimitMaxWaitMs}, clamped to [0, 60000].
     */
    private static long rateLimitMaxWaitMs() {
        String v = System.getenv("SAIKU_AI_CHAIN_RATELIMIT_MAX_WAIT_MS");
        if (v == null || v.isBlank()) v = System.getProperty("saiku.ai.ask.chain.rateLimitMaxWaitMs");
        long n = 20_000L;
        if (v != null && !v.isBlank()) {
            try {
                n = Long.parseLong(v.trim());
            } catch (NumberFormatException ignore) {
                // fall through to the default
            }
        }
        return Math.max(0L, Math.min(60_000L, n));
    }

    /** Used when a 429 gave no usable hint ({@code retryAfterMs == 0}). */
    private static final long DEFAULT_RATE_LIMIT_WAIT_MS = 5_000L;

    /**
     * Total wall-clock budget (seconds) for ONE whole {@link #askChained} run (F3 hardening). This
     * is an OUTER bound across the entire loop — distinct from, and additive to, the per-turn
     * rate-limit waits ({@link #rateLimitMaxWaitMs()}) and the step cap ({@link #maxSteps()}). Read
     * from env {@code SAIKU_AI_CHAIN_DEADLINE_SECONDS} first (so ops can tune it without a
     * {@code -D}), else system property {@code saiku.ai.ask.chain.deadlineSeconds}, else default
     * 300; clamped to [30, 1800].
     *
     * <p>The default is deliberately generous. Real multi-step local-model chains have been observed
     * at ~110–160s, and the per-request provider timeout defaults to 60s and can be raised to 300s
     * in demos — so a legitimate slow chain stays comfortably under 300s and this NEVER fires in
     * normal operation. Its only job is to cap the pathological worst case (max steps × max retries ×
     * max wait × a long per-request timeout) so a single request can't pin a Jetty worker
     * indefinitely. The [30, 1800] clamp keeps an operator from tuning it below a plausible single
     * slow turn (30s floor) or above a half-hour hard ceiling.
     *
     * <p>Package-visible (not {@code private}) purely so the clamp is unit-testable directly, since
     * its effect is a wall-clock bound that can't be asserted behaviourally the way a step/tile cap
     * can.
     */
    static long chainDeadlineSeconds() {
        String v = System.getenv("SAIKU_AI_CHAIN_DEADLINE_SECONDS");
        if (v == null || v.isBlank()) v = System.getProperty("saiku.ai.ask.chain.deadlineSeconds");
        long n = 300L;
        if (v != null && !v.isBlank()) {
            try {
                n = Long.parseLong(v.trim());
            } catch (NumberFormatException ignore) {
                // fall through to the default
            }
        }
        return Math.max(30L, Math.min(1800L, n));
    }

    /**
     * Generic, client-facing degrade reason when a chain blows its wall-clock budget. No internals
     * (no elapsed time, no step index, no config value) — the detail is logged server-side only,
     * mirroring the {@code #1282}-class info-leak hardening on the other degrade paths.
     */
    private static final String CHAIN_DEADLINE_REASON = "the request took too long; please try a simpler ask";

    /** Sleep primitive, injectable so tests exercise the paced-retry loop without real waits. */
    @FunctionalInterface
    interface Sleeper {
        void sleep(long ms) throws InterruptedException;
    }

    private Sleeper sleeper = Thread::sleep;

    /** Package-visible for tests. */
    void setSleeper(Sleeper sleeper) {
        this.sleeper = sleeper;
    }

    /**
     * Monotonic nanosecond time source for the {@link #askChained} wall-clock deadline (F3).
     * Defaults to {@link System#nanoTime()} — fine in app code. Injectable so a test can drive the
     * deadline past its budget deterministically without real waits (mirrors the {@link Sleeper}
     * seam the paced-retry tests use).
     */
    private java.util.function.LongSupplier nanoClock = System::nanoTime;

    /** Package-visible for tests. */
    void setNanoClock(java.util.function.LongSupplier nanoClock) {
        this.nanoClock = nanoClock;
    }

    /**
     * Bounded server-side agentic loop: the model builds a query, the server executes it, the result
     * is fed back (egress-gated), and the model reports on it — all in one request. Terminal tool, a
     * degrade, or the step cap ends the loop. NO send/save/mutate capability; execution returns data
     * only to the authenticated caller under the same policy as a single-turn query.
     *
     * <p>v1 runs the classic (non-space-scoped) path only — {@code space} is always {@code null} for
     * the routed outcomes and no space system prompt / skill filtering applies.
     */
    public AskChain askChained(
            AiCubeRef ref,
            String question,
            List<NlAskMessage> history,
            String cellsetDigest,
            NlAskRequest.ForceTool forceTool,
            AiQueryRequest currentQuery) {
        return askChained(ref, question, history, cellsetDigest, forceTool, currentQuery, null);
    }

    /**
     * Streaming variant of {@link #askChained} (saiku#1484): each step's prose reaches
     * {@code listener} as the model writes it, tagged by {@link NlAskStreamListener#onStepStart(int)}
     * so a multi-step consumer can tell the steps apart. The returned {@link AskChain} is the chain
     * the buffered call would have produced.
     */
    public AskChain askChained(
            AiCubeRef ref,
            String question,
            List<NlAskMessage> history,
            String cellsetDigest,
            NlAskRequest.ForceTool forceTool,
            AiQueryRequest currentQuery,
            NlAskStreamListener listener) {

        if (ref == null) {
            return new AskChain(List.of(AskOutcome.degraded("cube ref required", null)), false);
        }
        if (question == null || question.isBlank()) {
            return new AskChain(List.of(AskOutcome.degraded("question must be non-blank", null)), false);
        }
        if (thinQueryService == null) { // chaining needs the executor
            return new AskChain(
                    List.of(AskOutcome.degraded("server-side query execution is not available on this instance", null)),
                    false);
        }

        // --- preamble (mirror askInternal) ---
        AiSchema schema;
        try {
            schema = metadataService.getSchema(ref);
        } catch (RuntimeException e) {
            log.warn("chained ask: failed to load schema for {}", ref, e);
            return new AskChain(List.of(AskOutcome.degraded("failed to load cube schema", null)), false);
        }
        String schemaJson;
        String requestSchemaJson;
        try {
            schemaJson = mapper.writeValueAsString(schema.toAgentView());
            requestSchemaJson = mapper.writeValueAsString(AiRequestJsonSchema.forRequest());
        } catch (JsonProcessingException e) {
            return new AskChain(List.of(AskOutcome.degraded("schema serialisation failed", null)), false);
        }
        final boolean hadCellsetOnScreen = cellsetDigest != null && !cellsetDigest.isBlank();
        String effectiveDigest = cellsetDigest;
        if (hadCellsetOnScreen && !permitsCellDataEgress()) effectiveDigest = null;

        // #1553: send-time re-gate of currentQuery — same as askInternal. Redact a COPY (members
        // cleared, structure kept) when egress forbids aggregated cell data; never mutate the
        // caller's object; fail-closed on an unwired/denying guard.
        AiQueryRequest effectiveQuery = currentQuery;
        if (currentQuery != null && !permitsCellDataEgress()) {
            effectiveQuery = redactFilterMembers(currentQuery);
        }
        String currentQueryJson = null;
        if (effectiveQuery != null) {
            try {
                currentQueryJson = mapper.writeValueAsString(effectiveQuery);
            } catch (JsonProcessingException e) {
                log.debug("chained ask: currentQuery serialise failed; omitting", e);
            }
        }
        String effectiveQuestion = maybeExpandSlashCommand(question, null);
        String skillsFragment = null;
        if (skills != null) {
            String f = AgentSkill.catalogPromptFragment(skills.list());
            if (f != null && !f.isBlank()) skillsFragment = f;
        }
        final NlAskRequest.ForceTool ft = forceTool == null ? NlAskRequest.ForceTool.AUTO : forceTool;
        // #1553: send-time re-gate of history — drop assistant turns (model-emitted, cell-derived)
        // when egress forbids aggregated cell data, keeping the user's turns. New list, computed
        // once here and reused on every loop turn; the caller's history is never mutated.
        List<NlAskMessage> histLocal = history == null ? List.of() : history;
        if (!permitsCellDataEgress()) {
            histLocal = dropAssistantTurns(histLocal);
        }
        final List<NlAskMessage> hist = histLocal;
        // saiku#1425: admin-enabled outbound MCP tools, offered alongside the built-in emit_* tools
        // on every AUTO/INSIGHT-forced turn (see the wantMcpTools gating in each provider) so the
        // model can pull external context before or after building/reporting on a cube query — the
        // "combined metrics + context in one turn" shape. Resolved ONCE per chain (not re-fetched
        // every turn) so a slow/unreachable server can't add latency to every step; the catalogue
        // itself is already refresh-cached — see McpOutboundToolCatalog.
        final List<McpOutboundToolDescriptor> mcpToolsForChain = mcpOutbound != null ? mcpOutbound.tools() : List.of();

        // --- the loop ---
        // saiku#2585: the loop's inputs and mutable state are bundled into ChainConfig / ChainRun so
        // a chain paused for outbound-MCP confirmation can resume later (approve endpoint) from the
        // SAME state — not a re-run, not a stale transcript.
        int cap = maxSteps();
        ChainConfig cfg = new ChainConfig(
                ref,
                effectiveQuestion,
                schemaJson,
                requestSchemaJson,
                hist,
                skillsFragment,
                currentQueryJson,
                ft,
                forceReportAfterQuery(),
                cap,
                mcpToolsForChain,
                hadCellsetOnScreen);
        ChainRun run = new ChainRun();
        run.turnDigest = effectiveDigest; // the cellset the model sees THIS turn; starts as on-screen (gated)
        // F3: total wall-clock budget for the WHOLE chain. Captured once here, checked at the top of
        // every iteration below — an OUTER bound over the loop (never inside askWithPacedRetry's
        // sleep, so paced-retry semantics stay intact). nanoClock is injectable for tests. A chain
        // resumed after MCP approval gets a FRESH budget from its approval time.
        run.chainStartNanos = nanoClock.getAsLong();
        return continueChain(cfg, run, listener);
    }

    /**
     * Run (or continue) the bounded agentic loop from {@code run.nextStep} to the step cap. The body
     * is unchanged from the pre-#2585 single-method loop apart from addressing state through
     * {@code cfg} / {@code run} and the saiku#2585 confirmation gate on model-chosen outbound MCP
     * calls; the extraction is what lets {@link #approveMcpToolCall} resume a paused chain.
     */
    private AskChain continueChain(ChainConfig cfg, ChainRun run, NlAskStreamListener listener) {
        final long chainDeadlineNanos = chainDeadlineSeconds() * 1_000_000_000L;
        for (int i = run.nextStep; i < cfg.cap(); i++) {
            // Streaming consumers (the chained SSE endpoint) need to know which step the following
            // events belong to before the first token of it lands. No-op for a null listener.
            if (listener != null) {
                listener.onStepStart(i);
            }
            // F3: stop the loop cleanly if the whole chain has blown its wall-clock budget. Checked
            // before each provider round-trip (and thus after the previous turn's paced-retry waits).
            // Mirrors the egress-denied early exit: append a degraded step and break — NEVER throw,
            // keep the AskChain(steps, ...) shape. hitStepLimit stays false (this is a time degrade,
            // not "cap reached still building queries"); the degraded step's reason is the terminal
            // signal, same as the egress-denied and execution-failure exits.
            if (nanoClock.getAsLong() - run.chainStartNanos >= chainDeadlineNanos) {
                log.info(
                        "chained ask: wall-clock deadline ({}s) exceeded after {} step(s); stopping cleanly",
                        chainDeadlineSeconds(),
                        run.steps.size());
                run.steps.add(AskOutcome.degraded(CHAIN_DEADLINE_REASON, run.lastModel));
                break;
            }
            // Continuation turns (a query already executed this chain) are forced to the report tool
            // when the trim toggle is on — drops the ~9k-token emit_query schema from the request the
            // provider never uses on that turn. Turn-1 (empty transcript) always uses the caller's ft
            // so it can still emit_query.
            NlAskRequest.ForceTool turnForceTool =
                    (cfg.forceReport() && !run.transcript.isEmpty()) ? NlAskRequest.ForceTool.INSIGHT : cfg.ft();
            NlAskRequest req = new NlAskRequest(
                    cfg.ref(),
                    cfg.effectiveQuestion(),
                    cfg.schemaJson(),
                    cfg.requestSchemaJson(),
                    cfg.hist(),
                    run.turnDigest,
                    turnForceTool,
                    cfg.currentQueryJson(),
                    cfg.skillsFragment(),
                    null,
                    List.copyOf(run.transcript),
                    cfg.mcpToolsForChain());
            // OPT-3: a rate-limited turn (HTTP 429) is paced + retried in place — the SAME request,
            // since a rate limit isn't the model's fault — up to a bounded retry count. A non-429
            // degrade never enters that loop. Shared with buildDashboard (see askWithPacedRetry).
            PaskedResponse asked = askWithPacedRetry(req, listener);
            NlAskResponse resp = asked.response();
            // saiku#1918 (17d): every round-trip here is a real, billed call — the counters are
            // bumped the moment a response comes back rather than only on the success path.
            run.providerCalls += asked.providerCalls();
            run.inputTokens += tokensOrZero(resp.inputTokens());
            run.outputTokens += tokensOrZero(resp.outputTokens());
            run.lastModel = resp.model(); // remember for a clean deadline degrade on a later iteration

            if (resp.degraded()) {
                run.steps.add(AskOutcome.degraded(resp.reason(), resp.model()));
                break;
            }

            if (resp.kind() == NlAskResponse.Kind.MCP_TOOL) {
                // saiku#1425: dispatch the outbound tool call server-side and feed the result back —
                // the same execute-and-continue shape as a QUERY step, except NOTHING here touches
                // turnDigest (that's reserved for cube cell data; an external tool's result is a
                // different kind of context and doesn't unlock emit_insight/emit_view_change on its
                // own). The step is recorded either way so the client can render "called X" in the
                // transcript, matching the transparency a QUERY step gets.
                //
                // saiku#2585: a MODEL-chosen call does not leave the building on the model's say-so.
                // Resolve the name first: an unknown/stale name is refused locally by the catalogue
                // (no outbound request) so it keeps the legacy dispatch-and-feed-error path; a call
                // to a PRE-TRUSTED server executes as before, audited `pre_trusted`; anything else is
                // PARKED as a pending state and this HTTP turn ends — POST /ai/ask/mcp/{id}/approve
                // executes the call and resumes the chain, /decline stops it for good.
                String qualifiedName = resp.mcpToolQualifiedName();
                McpOutboundToolDescriptor descriptor =
                        mcpOutbound != null ? mcpOutbound.resolve(qualifiedName).orElse(null) : null;
                if (descriptor == null) {
                    McpToolCallSummary summary = dispatchMcpTool(resp);
                    run.steps.add(AskOutcome.okMcpToolCall(summary, resp.model()));
                    if (i == cfg.cap() - 1) {
                        run.hitStepLimit = true; // cap reached still pulling external context
                        break;
                    }
                    String mcpCallId = toolCallId(resp, i);
                    String fedBack = summary.error() ? "ERROR: " + summary.resultDigest() : summary.resultDigest();
                    run.transcript.add(new ToolTurn(mcpCallId, summary.qualifiedName(), resp.payloadJson(), fedBack));
                    continue;
                }
                if (mcpOutbound.isPreTrustedServer(descriptor.serverId())) {
                    McpToolCallSummary summary = dispatchMcpTool(resp);
                    auditModelChosenCall(
                            summary.qualifiedName(),
                            descriptor.serverId(),
                            descriptor.toolName(),
                            i,
                            AiAuditEntry.APPROVAL_PRE_TRUSTED,
                            summary.error() ? AiAuditEntry.OUTCOME_ERROR : AiAuditEntry.OUTCOME_SUCCESS,
                            AiAuditEntry.DECISION_ALLOW,
                            summary.error() ? "tool_error" : null);
                    run.steps.add(AskOutcome.okMcpToolCall(summary, resp.model()));
                    if (i == cfg.cap() - 1) {
                        run.hitStepLimit = true; // cap reached still pulling external context
                        break;
                    }
                    String mcpCallId = toolCallId(resp, i);
                    String fedBack = summary.error() ? "ERROR: " + summary.resultDigest() : summary.resultDigest();
                    run.transcript.add(new ToolTurn(mcpCallId, summary.qualifiedName(), resp.payloadJson(), fedBack));
                    continue;
                }
                // Not pre-trusted → park. The parked PendingMcpAsk wraps the SAME ChainRun this loop
                // is using, so the approve endpoint resumes with everything (steps, transcript,
                // digest, budget) exactly as it stands at the pause.
                PendingMcpAsk parked = new PendingMcpAsk(
                        qualifiedName, descriptor.serverId(), descriptor.toolName(), resp.payloadJson(), i);
                String pendingId = pendingMcpCalls.put(currentPrincipal(), parked);
                if (pendingId == null) {
                    // Store full — fail CLOSED: the call is never sent, the chain stops honestly.
                    run.steps.add(AskOutcome.degraded(
                            "Too many outbound tool calls are awaiting confirmation — the model's tool "
                                    + "call was not sent. Approve or decline the pending ones and retry.",
                            resp.model()));
                    break;
                }
                parked.cfg = cfg;
                parked.run = run;
                parked.hitStepLimitAfterResume = i == cfg.cap() - 1;
                parked.model = resp.model();
                parked.callId = toolCallId(resp, i);
                run.steps.add(AskOutcome.okMcpToolPending(
                        new McpPendingToolCall(
                                pendingId,
                                qualifiedName,
                                descriptor.serverId(),
                                descriptor.toolName(),
                                resp.payloadJson(),
                                i),
                        resp.model()));
                run.nextStep = i + 1;
                break; // this HTTP turn ends here; approval resumes the chain
            }

            AskOutcome outcome = routeResponse(resp, null, cfg.hadCellsetOnScreen());
            run.steps.add(outcome);

            boolean isQuery = outcome.kind() == AskOutcome.Kind.QUERY && !outcome.degraded();
            if (!isQuery) break; // terminal report / degraded route → done

            if (i == cfg.cap() - 1) {
                run.hitStepLimit = true; // cap reached still building queries
                break;
            }

            // SEC: never execute or digest when egress is denied — schema-only stops honestly here
            // (also avoids a wasted Mondrian execution).
            if (!permitsCellDataEgress()) {
                run.steps.add(AskOutcome.degraded(
                        "Query built. Enable aggregated AI egress (SAIKU_AI_LLM_EGRESS=aggregated) for an "
                                + "AI report on the results.",
                        resp.model()));
                break;
            }
            AiQueryRequest parsed = outcome.request();
            CellDataSet cds;
            AiSchema qSchema;
            try {
                qSchema = metadataService.getSchema(parsed.getCube());
                ThinQuery tq = converter.convert(parsed, qSchema);
                cds = thinQueryService.execute(tq);
            } catch (RuntimeException e) {
                log.warn("chained ask: query execution failed", e);
                run.steps.add(AskOutcome.degraded("failed to execute the built query", resp.model()));
                break;
            }
            // SEC: k-anonymity small-cell suppression on the executed result before it crosses to
            // the LLM — parity with buildResponse's applyKAnonymity on every other egress path.
            if (kAnonymityFilter != null) {
                kAnonymityFilter.applyToCellDataSet(cds);
            }
            // saiku#1918 (17a): the digest is the last hop before the cellset text reaches the
            // provider, so it re-checks the PII posture of the query that produced it rather than
            // trusting the converter to have been the only thing that got there. The converter
            // already refuses a PII axis, so this is the second layer.
            String resultDigest =
                    CellsetDigestBuilder.digest(cds, CHAIN_DIGEST_MAX_ROWS, piiDigestPolicy(parsed, qSchema));
            String callId = toolCallId(resp, i);
            run.transcript.add(new ToolTurn(callId, "emit_query", resp.payloadJson(), resultDigest));
            run.turnDigest = resultDigest; // feed forward: unlocks emit_insight + supplies the data
            // else: loop again — the model now has the data and should emit_insight (the report).
        }
        return new AskChain(
                List.copyOf(run.steps), run.hitStepLimit, run.providerCalls, run.inputTokens, run.outputTokens);
    }

    /** The tool-call id the model supplied, or a stable per-step fallback. */
    private static String toolCallId(NlAskResponse resp, int stepIndex) {
        return (resp.toolCallId() != null && !resp.toolCallId().isBlank()) ? resp.toolCallId() : "call_" + stepIndex;
    }

    /**
     * saiku#2585: resume a parked model-chosen outbound call — approve executes it through the
     * catalogue, feeds the result back into the transcript and CONTINUES the chain from the step
     * after the pause (with a fresh wall-clock budget); decline stops the call for good and returns
     * the chain so far, honestly terminated. Exactly one of the two ever runs for a pendingId: the
     * store hands the parked state over once, so approve-after-decline (or a replay) answers
     * "unknown, expired or already-decided" and never sends anything.
     */
    public AskChain approveMcpToolCall(String pendingId) {
        return resumeMcpToolCall(pendingId, true, null);
    }

    /** As {@link #approveMcpToolCall(String)} with live token streaming (saiku#1484 contract). */
    public AskChain approveMcpToolCall(String pendingId, NlAskStreamListener listener) {
        return resumeMcpToolCall(pendingId, true, listener);
    }

    /** Refuse a parked model-chosen call: nothing is sent, the chain ends with the decline. */
    public AskChain declineMcpToolCall(String pendingId) {
        return resumeMcpToolCall(pendingId, false, null);
    }

    private AskChain resumeMcpToolCall(String pendingId, boolean approve, NlAskStreamListener listener) {
        // Bound to the principal that parked it: another user's id answers "unknown" and stays
        // parked, so a probe can neither approve nor decline someone else's call (saiku#2585).
        PendingMcpAsk p = pendingMcpCalls.take(pendingId, currentPrincipal());
        if (p == null) {
            return new AskChain(
                    List.of(AskOutcome.degraded(
                            "Unknown, expired or already-decided outbound tool call — nothing was executed.", null)),
                    false);
        }
        if (!approve) {
            auditModelChosenCall(
                    p.qualifiedName,
                    p.serverId,
                    p.toolName,
                    p.step,
                    AiAuditEntry.APPROVAL_DECLINED,
                    AiAuditEntry.OUTCOME_DENIED,
                    AiAuditEntry.DECISION_DENY,
                    null);
            p.run.steps.add(AskOutcome.degraded(
                    "Outbound tool call '" + p.qualifiedName + "' declined — not executed.", p.model));
            return new AskChain(
                    List.copyOf(p.run.steps),
                    p.hitStepLimitAfterResume,
                    p.run.providerCalls,
                    p.run.inputTokens,
                    p.run.outputTokens);
        }
        McpToolCallSummary summary = dispatchByQualifiedName(p.qualifiedName, p.argumentsJson);
        auditModelChosenCall(
                summary.qualifiedName(),
                p.serverId,
                p.toolName,
                p.step,
                AiAuditEntry.APPROVAL_APPROVED,
                summary.error() ? AiAuditEntry.OUTCOME_ERROR : AiAuditEntry.OUTCOME_SUCCESS,
                AiAuditEntry.DECISION_ALLOW,
                summary.error() ? "tool_error" : null);
        p.run.steps.add(AskOutcome.okMcpToolCall(summary, p.model));
        String fedBack = summary.error() ? "ERROR: " + summary.resultDigest() : summary.resultDigest();
        p.run.transcript.add(new ToolTurn(p.callId, summary.qualifiedName(), p.argumentsJson, fedBack));
        p.run.chainStartNanos = nanoClock.getAsLong(); // fresh wall-clock budget for the continuation
        return continueChain(p.cfg, p.run, listener);
    }

    /**
     * saiku#2585: write the ONE audit entry a model-chosen outbound call produces, on every path it
     * can take (approved / declined / pre-trusted). Names the tool, the server and the ask-chain step
     * that triggered the call, and carries {@code modelChosen=true} so an auditor can tell a
     * model-chosen call from a direct user action (which audits through {@code McpResource} without
     * any of these fields). Never throws — an audit write failure must not break the call it
     * describes. The user is the authenticated principal of the DECIDING request (the original ask
     * for pre-trusted/parked, the approver for approve/decline).
     */
    private void auditModelChosenCall(
            String qualifiedName,
            String serverId,
            String toolName,
            int step,
            String approval,
            String outcome,
            String decision,
            String errorToken) {
        if (auditLog == null || !auditLog.isEnabled()) {
            return;
        }
        try {
            AiAuditEntry e = new AiAuditEntry();
            e.endpoint = "/saiku/api/ai/ask/chain";
            e.tool = qualifiedName;
            e.mcpServer = serverId;
            e.chainStep = step;
            e.modelChosen = true;
            e.approval = approval;
            e.user = currentPrincipal();
            e.outcome = outcome;
            e.policyDecision = decision;
            if (errorToken != null) {
                e.error = errorToken;
            }
            auditLog.record(e);
        } catch (RuntimeException ex) {
            log.warn("model-chosen MCP audit entry write failed (the tool call itself is unaffected): {}", ex);
        }
    }

    /**
     * Authenticated principal for audit entries and for binding parked MCP calls to their owner;
     * "anonymous" when no context is bound (tests).
     */
    private static String currentPrincipal() {
        try {
            org.springframework.security.core.Authentication a =
                    org.springframework.security.core.context.SecurityContextHolder.getContext()
                            .getAuthentication();
            return (a != null && a.getName() != null && !a.getName().isBlank()) ? a.getName() : "anonymous";
        } catch (RuntimeException e) {
            return "anonymous";
        }
    }

    /** Provider-reported token counts use {@code -1} for "not reported"; charge nothing for those. */
    private static long tokensOrZero(int reported) {
        return reported < 0 ? 0L : reported;
    }

    /**
     * saiku#1918 (17a) — derive the digest redaction policy for a query the chain is about to
     * hand to the LLM.
     *
     * <p>Two things get redacted. A PII level on the row axis means column 0 of every digest row
     * is a personal caption, so the whole row-header column is suppressed. A PII measure or
     * column-axis level means a whole column is personal data, so its header name is registered
     * and every cell under it is suppressed.
     *
     * <p>Name resolution goes through the same canonical-or-alias lookups the converter uses, so
     * an alias that resolves to a PII column is caught here too. A name that resolves to nothing
     * contributes nothing — an unresolvable axis is the converter's problem to report, not this
     * method's to guess at.
     *
     * <p>saiku#2541: named-set expressions need no policy here. The converter validates them
     * (no statement keywords or comments, references must resolve, PII levels/measures refused)
     * and throws before any query is executed, so a request with a PII named set never produces
     * a digest to redact.
     */
    private static CellsetDigestBuilder.DigestPolicy piiDigestPolicy(AiQueryRequest req, AiSchema schema) {
        if (req == null || schema == null) return CellsetDigestBuilder.DigestPolicy.NONE;
        // Only the ROWS axis puts a member caption in column 0; a PII level on the columns axis
        // lands in a header cell, which is handled by the named-column list below.
        boolean redactRowHeader = anyPiiLevel(req.getRows(), schema);
        java.util.Set<String> piiHeaders = new java.util.LinkedHashSet<>();
        if (req.getMeasures() != null) {
            for (AiMeasureSelection m : req.getMeasures()) {
                if (m == null) continue;
                AiSchema.Measure resolved = schema.measures.get(AiSchema.key(m.getName()));
                if (resolved == null) {
                    String alias = schema.measureAliases.get(AiSchema.key(m.getName()));
                    if (alias != null) resolved = schema.measures.get(alias);
                }
                if (resolved != null && resolved.pii) piiHeaders.add(resolved.name);
            }
        }
        collectPiiColumnHeaders(req.getColumns(), schema, piiHeaders);
        if (!redactRowHeader && piiHeaders.isEmpty()) return CellsetDigestBuilder.DigestPolicy.NONE;
        return new CellsetDigestBuilder.DigestPolicy(redactRowHeader, piiHeaders);
    }

    private static boolean anyPiiLevel(List<AiAxisSelection> axes, AiSchema schema) {
        if (axes == null) return false;
        for (AiAxisSelection a : axes) {
            if (a == null) continue;
            AiSchema.Level lvl = resolveLevelQuietly(a, schema);
            if (lvl != null && lvl.pii) return true;
        }
        return false;
    }

    private static void collectPiiColumnHeaders(
            List<AiAxisSelection> axes, AiSchema schema, java.util.Set<String> out) {
        if (axes == null) return;
        for (AiAxisSelection a : axes) {
            if (a == null) continue;
            AiSchema.Level lvl = resolveLevelQuietly(a, schema);
            if (lvl != null && lvl.pii) out.add(lvl.name);
        }
    }

    /** Canonical-or-alias level resolution that returns {@code null} rather than throwing — the
     *  digest policy is a defence-in-depth layer and must never turn a valid chain into a degrade
     *  with a worse message than the converter's own. */
    private static AiSchema.Level resolveLevelQuietly(AiAxisSelection a, AiSchema schema) {
        if (a.getDimension() == null || a.getLevel() == null) return null;
        AiSchema.Dimension d = schema.dimensions.get(AiSchema.key(a.getDimension()));
        if (d == null) {
            String alias = schema.dimensionAliases.get(AiSchema.key(a.getDimension()));
            if (alias != null) d = schema.dimensions.get(alias);
        }
        if (d == null) return null;
        AiSchema.Hierarchy h;
        if (a.getHierarchy() == null || a.getHierarchy().isEmpty()) {
            if (d.hierarchies.size() != 1) return null;
            h = d.hierarchies.values().iterator().next();
        } else {
            h = d.hierarchies.get(AiSchema.key(a.getHierarchy()));
            if (h == null) {
                String alias = d.hierarchyAliases.get(AiSchema.key(a.getHierarchy()));
                if (alias != null) h = d.hierarchies.get(alias);
            }
        }
        if (h == null) return null;
        AiSchema.Level lvl = h.levels.get(AiSchema.key(a.getLevel()));
        if (lvl == null) {
            String alias = h.levelAliases.get(AiSchema.key(a.getLevel()));
            if (alias != null) lvl = h.levels.get(alias);
        }
        return lvl;
    }

    /**
     * saiku#1425: dispatch a model-emitted outbound-MCP tool call through {@link #mcpOutbound}.
     * Never throws — {@link McpOutboundToolCatalog#callTool} already converts every transport /
     * validation failure into a typed {@code CallResult}, so an unreachable server or a stale tool
     * name becomes an honest failure summary fed back to the model, not an exception that would
     * abort the whole chain.
     */
    private McpToolCallSummary dispatchMcpTool(NlAskResponse resp) {
        return dispatchByQualifiedName(resp.mcpToolQualifiedName(), resp.payloadJson());
    }

    /**
     * saiku#2585: dispatch one outbound tool call by qualified name — shared by the chain's legacy
     * (unknown-name) path and the approve endpoint. Never throws — {@link
     * McpOutboundToolCatalog#callTool} already converts every transport / validation failure into a
     * typed {@code CallResult}, so an unreachable server or a stale tool name becomes an honest
     * failure summary fed back to the model, not an exception that would abort the whole chain.
     */
    private McpToolCallSummary dispatchByQualifiedName(String qualifiedName, String argumentsJson) {
        if (mcpOutbound == null || qualifiedName == null || qualifiedName.isBlank()) {
            // Defensive only — the provider can't have advertised an mcp__* tool without a non-empty
            // mcpToolsForChain, which requires mcpOutbound != null. Covers a hypothetical
            // hallucinated tool name reaching here regardless. Never a blank/null qualifiedName in
            // the summary — it feeds ToolTurn.toolName, which rejects blank.
            String label = (qualifiedName == null || qualifiedName.isBlank()) ? "mcp__unknown" : qualifiedName;
            return new McpToolCallSummary(label, argumentsJson, "outbound MCP is not available", true);
        }
        McpOutboundClient.CallResult result = mcpOutbound.callTool(qualifiedName, argumentsJson);
        if (!result.ok()) {
            log.info("chained ask: outbound MCP tool call failed: {} ({})", qualifiedName, result.error());
            return new McpToolCallSummary(qualifiedName, argumentsJson, result.error(), true);
        }
        return new McpToolCallSummary(qualifiedName, argumentsJson, result.resultText(), false);
    }

    /**
     * Send {@code req} to the provider and pace-retry it in place on a rate-limit (HTTP 429) or a
     * transient tool-call failure — the SAME request, since neither is the model's fault — up to a
     * bounded retry count. A non-429 degrade ({@code retryAfterMs == -1}) returns immediately.
     * Extracted so {@link #askChained} and {@link #buildDashboard} share identical paced-retry
     * behaviour rather than duplicating the loop.
     */
    private PaskedResponse askWithPacedRetry(NlAskRequest req) {
        return askWithPacedRetry(req, null);
    }

    /**
     * Provider call with the paced 429 / transient-tool-error retry loop, optionally streaming the
     * model's prose to {@code listener} (saiku#1484).
     *
     * <p>Retrying a stream is safe precisely because a rate limit is decided before any content
     * arrives: the HTTP status is known when the response headers do, so a re-ask starts from
     * zero deltas and the client never sees a token twice.
     */
    private PaskedResponse askWithPacedRetry(NlAskRequest req, NlAskStreamListener listener) {
        NlAskResponse resp = listener == null ? provider.ask(req) : provider.askStreaming(req, listener);
        int rlRetries = 0;
        int calls = 1;
        while (resp.degraded() && resp.retryAfterMs() >= 0 && rlRetries < rateLimitRetries()) {
            long wait = resp.retryAfterMs() > 0 ? resp.retryAfterMs() : DEFAULT_RATE_LIMIT_WAIT_MS;
            wait = Math.min(wait, rateLimitMaxWaitMs());
            try {
                sleeper.sleep(wait);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break; // stop retrying; caller handles the degraded response
            }
            rlRetries++;
            calls++;
            log.info("AI ask: LLM rate-limited, waited {}ms, retry {}/{}", wait, rlRetries, rateLimitRetries());
            resp = listener == null ? provider.ask(req) : provider.askStreaming(req, listener);
        }
        return new PaskedResponse(resp, calls);
    }

    /**
     * saiku#1918 (17d): a paced provider turn plus how many provider round-trips it actually took.
     * A rate-limit retry is a real, billed call, so "one ask" is not reliably "one call" — and the
     * daily budget has to be charged for what was sent, not for what the endpoint counted.
     */
    private record PaskedResponse(NlAskResponse response, int providerCalls) {}

    /**
     * Cap on the number of tiles {@link #buildDashboard} will keep. Read from env
     * {@code SAIKU_AI_DASHBOARD_MAX_TILES} first (so ops can tune it without a {@code -D}), else
     * system property {@code saiku.ai.dashboard.maxTiles}, else default 6; clamped to [1, 12].
     * Mirrors the {@link #maxSteps()} config-read style.
     */
    private static int maxTiles() {
        String v = System.getenv("SAIKU_AI_DASHBOARD_MAX_TILES");
        if (v == null || v.isBlank()) v = System.getProperty("saiku.ai.dashboard.maxTiles");
        int n = 6;
        if (v != null && !v.isBlank()) {
            try {
                n = Integer.parseInt(v.trim());
            } catch (NumberFormatException ignore) {
                // fall through to the default
            }
        }
        return Math.max(1, Math.min(12, n));
    }

    /** Allowlisted dashboard tile kinds (MVP). Unknown values coerce to {@code table}. */
    private static final java.util.Set<String> TILE_TYPES = java.util.Set.of("chart", "table", "kpi");

    /**
     * Allowlisted chart subtypes for chart tiles — the canonical catalog
     * ({@link AiViewChangeCatalog#CHART_TYPE_IDS}), i.e. every type the dashboard tile renderer can
     * draw. It was a five-id MVP set (bar/line/pie/area/scatter) until issue #1481, which silently
     * downgraded eleven renderable chart types to {@code bar} whenever a model picked one. Unknown
     * values still coerce to {@code bar}.
     */
    private static final java.util.Set<String> CHART_TYPES = AiViewChangeCatalog.CHART_TYPE_IDS;

    private static final int DASHBOARD_TITLE_MAX = 120;
    private static final int TILE_TITLE_MAX = 80;

    /**
     * Build a multi-tile dashboard spec from one natural-language request. A separate, simpler entry
     * point than {@link #askChained}: a dashboard needs no execute→feedback grounding loop because
     * the model authors query SPECS from the schema alone — NO cell data is ever executed or fed
     * back to the LLM on this path (tiles run lazily client-side; here we only prove each tile query
     * CONVERTS against the live cube).
     *
     * <p>The model's output is untrusted: every tile is hardened server-side (§3 of the design) —
     * cube-pinned to {@code ref}, converter-validated (hallucinated dims/levels/members drop the
     * tile), title-sanitised, and type/chartType-coerced to their allowlists. The tile set is capped
     * at {@link #maxTiles()} (excess truncated, not errored). If nothing survives, a clean degrade.
     *
     * @param ref cube to target; must be non-null with a non-null cubeName
     * @param question free-form English request; must be non-blank
     * @param history prior turns; may be null / empty
     * @param space optional agent-space persona (system prompt + skill filter + cube allowlist); may
     *     be null for the classic, non-space-scoped path
     */
    public DashboardSpec buildDashboard(AiCubeRef ref, String question, List<NlAskMessage> history, AgentSpace space) {
        if (ref == null) {
            return DashboardSpec.degraded("cube ref required", null);
        }
        if (question == null || question.isBlank()) {
            return DashboardSpec.degraded("question must be non-blank", null);
        }
        // Persona guardrail: if a space is in effect, its allowlist pins the cube. The web layer
        // resolves ref within the allowlist before calling; re-check here so a stale ref can't slip
        // through (mirrors askInSpace's guard).
        if (space != null && !space.allowsCube(ref)) {
            return DashboardSpec.degraded(
                    "FORBIDDEN: cube " + ref.getCubeName() + " is not in space '" + space.id() + "' allowlist", null);
        }

        AiSchema schema;
        try {
            schema = metadataService.getSchema(ref);
        } catch (RuntimeException e) {
            log.warn("dashboard build: failed to load schema for {}", ref, e);
            // Generic client-facing reason — the exception detail is logged, never echoed
            // (#1282-class info-leak hardening), mirroring askInternal.
            return DashboardSpec.degraded("failed to load cube schema", null);
        }

        String schemaJson;
        String requestSchemaJson;
        try {
            // Always the PII-filtered agent view (#3) — schema egress is permitted, but must stay
            // filtered. The dashboard is authored from the schema alone (no cellset digest, no
            // currentQuery), but the client-supplied history CAN carry prior assistant turns whose
            // emit_insight / emit_email_draft markdown replays cell-derived figures — so that history
            // is send-time re-gated below (#1553), same as the report path.
            schemaJson = mapper.writeValueAsString(schema.toAgentView());
            requestSchemaJson = mapper.writeValueAsString(AiRequestJsonSchema.forRequest());
        } catch (JsonProcessingException e) {
            log.warn("dashboard build: schema serialisation failed", e);
            return DashboardSpec.degraded("schema serialisation failed", null);
        }

        String effectiveQuestion = maybeExpandSlashCommand(question, space);
        String skillsFragment = null;
        if (skills != null) {
            List<AgentSkill> catalog = skills.list();
            if (space != null) {
                catalog = catalog.stream()
                        .filter(s -> space.allowsSkill(s.name()))
                        .toList();
            }
            String f = AgentSkill.catalogPromptFragment(catalog);
            if (f != null && !f.isBlank()) skillsFragment = f;
        }
        String spaceSystemPrompt = space != null ? space.systemPrompt() : null;

        // #1553: send-time re-gate of history. When egress forbids aggregated cell data, drop
        // assistant-role turns (they replay model-emitted, cell-derived figures) and keep the user's
        // own words. New list — the caller's history is never mutated. Fail-closed via the same
        // guard the report path uses. The dashboard carries no cellset digest / currentQuery, so
        // history is the only cell-derived egress vector on this seam.
        List<NlAskMessage> effectiveHistory = history == null ? List.of() : history;
        if (!permitsCellDataEgress()) {
            effectiveHistory = dropAssistantTurns(effectiveHistory);
        }

        NlAskRequest req = new NlAskRequest(
                ref,
                effectiveQuestion,
                schemaJson,
                requestSchemaJson,
                effectiveHistory,
                null, // no cellset digest — the dashboard is authored from the schema alone
                NlAskRequest.ForceTool.DASHBOARD,
                null,
                skillsFragment,
                spaceSystemPrompt,
                List.of());

        NlAskResponse resp = askWithPacedRetry(req).response();
        if (resp.degraded()) {
            // Provider transport/parse/refusal degrade — surface the reason (already generic /
            // OFF_TOPIC-prefixed) so the resource can render it.
            return DashboardSpec.degraded(resp.reason(), resp.model());
        }
        if (resp.kind() != NlAskResponse.Kind.DASHBOARD || resp.payloadJson() == null) {
            return DashboardSpec.degraded("provider did not return a dashboard", resp.model());
        }
        return hardenDashboard(resp.payloadJson(), ref, schema, resp.model());
    }

    /**
     * Parse the raw {@code emit_dashboard} payload and apply ALL server-side hardening (§3). The
     * model's JSON is untrusted, so this drives the whole validation surface: tile cap + truncation,
     * per-tile converter validation, cube-pinning, title sanitisation, and type/chartType coercion.
     */
    private DashboardSpec hardenDashboard(String payloadJson, AiCubeRef ref, AiSchema schema, String model) {
        com.fasterxml.jackson.databind.JsonNode root;
        try {
            root = mapper.readTree(payloadJson);
        } catch (JsonProcessingException e) {
            log.warn("dashboard build: provider emitted invalid JSON: {}", e.getMessage());
            return DashboardSpec.degraded("provider emitted invalid dashboard JSON", model);
        }

        String title = sanitizeLabel(
                root.path("title").isTextual() ? root.path("title").asText() : null,
                DASHBOARD_TITLE_MAX,
                "AI dashboard");

        com.fasterxml.jackson.databind.JsonNode tilesNode = root.path("tiles");
        int cap = maxTiles();
        int total = tilesNode.isArray() ? tilesNode.size() : 0;
        if (total > cap) {
            // Truncate to the cap — never error on an over-eager model (§3).
            log.info("dashboard build: model returned {} tiles, capping to {} (dropped {})", total, cap, total - cap);
        }

        List<DashboardTileSpec> tiles = new ArrayList<>();
        int considered = Math.min(total, cap);
        for (int i = 0; i < considered; i++) {
            com.fasterxml.jackson.databind.JsonNode tileNode = tilesNode.get(i);
            if (tileNode == null || !tileNode.isObject()) {
                continue;
            }
            AiQueryRequest query;
            try {
                query = mapper.treeToValue(tileNode.path("query"), AiQueryRequest.class);
            } catch (JsonProcessingException e) {
                log.warn("dashboard build: tile {} query failed to parse — dropping tile", i);
                continue;
            }
            if (query == null) {
                log.warn("dashboard build: tile {} has no query — dropping tile", i);
                continue;
            }
            // Cube lock: force every tile to the session cube. The model must not author a tile
            // against a different cube; ignore/override whatever cube it put on the tile (§3).
            query.setCube(ref);
            // Per-tile validation: prove the query CONVERTS against the live cube. This rejects
            // hallucinated dimensions/levels/members. We do NOT execute (thinQueryService.execute) —
            // tiles run lazily client-side, so NO cell data crosses to the LLM on this path.
            try {
                converter.convert(query, schema);
            } catch (RuntimeException e) {
                // Generic warn — the converter's detail (which can echo member/level text) stays out
                // of the client-facing spec (#1282-class hardening). Drop the tile, keep the rest.
                log.warn("dashboard build: tile {} query did not validate against the cube — dropping tile", i);
                continue;
            }

            String tileTitle = sanitizeLabel(
                    tileNode.path("title").isTextual() ? tileNode.path("title").asText() : null,
                    TILE_TITLE_MAX,
                    "Tile " + (tiles.size() + 1));
            String type = coerceType(tileNode.path("type").asText(null));
            String chartType = coerceChartType(type, tileNode.path("chartType").asText(null));
            tiles.add(new DashboardTileSpec(tileTitle, type, chartType, query));
        }

        if (tiles.isEmpty()) {
            return DashboardSpec.degraded("couldn't build a dashboard for that request", model);
        }
        return DashboardSpec.ok(title, tiles, model);
    }

    /** Coerce a tile type to the {chart, table, kpi} allowlist; unknown/blank → {@code table}. */
    private static String coerceType(String raw) {
        if (raw != null && TILE_TYPES.contains(raw)) {
            return raw;
        }
        return "table";
    }

    /**
     * Coerce a chart subtype: {@code null} for non-chart tiles; for chart tiles, an allowlisted
     * value or {@code bar} when missing/unknown.
     */
    private static String coerceChartType(String type, String raw) {
        if (!"chart".equals(type)) {
            return null;
        }
        if (raw != null && CHART_TYPES.contains(raw)) {
            return raw;
        }
        return "bar";
    }

    /**
     * Sanitise a plain-text label from untrusted model output: strip HTML tags and control chars
     * (including CR/LF), collapse runs of whitespace, and cap the length. Blank input (or a value
     * that sanitises to empty) falls back to {@code fallback}. No new dependency — these are text
     * labels, not HTML, so the OWASP sanitizer would be overkill.
     */
    private static String sanitizeLabel(String raw, int maxLen, String fallback) {
        if (raw == null) {
            return fallback;
        }
        String s = raw.replaceAll("<[^>]*>", " "); // strip tag-like spans
        // Strip control chars (incl. CR/LF/tab, \p{Cntrl}) AND Unicode format chars (\p{Cf} —
        // bidi overrides like U+202E, zero-width joiners/non-joiners U+200B–U+200D, BOM U+FEFF,
        // LRM/RLM). The latter are invisible, so a Trojan-Source visual spoof can't survive in a
        // plain-text label. Normal letters/digits/punctuation/spaces and non-Latin scripts stay.
        s = s.replaceAll("[\\p{Cntrl}\\p{Cf}]", " ");
        s = s.trim().replaceAll("\\s+", " "); // collapse whitespace
        if (s.isEmpty()) {
            return fallback;
        }
        if (s.length() > maxLen) {
            s = s.substring(0, maxLen).trim();
        }
        return s;
    }

    private AskOutcome askInternal(
            AiCubeRef ref,
            String question,
            List<NlAskMessage> history,
            String cellsetDigest,
            NlAskRequest.ForceTool forceTool,
            AiQueryRequest currentQuery,
            AgentSpace space,
            NlAskStreamListener listener) {
        if (ref == null) {
            return AskOutcome.degraded("cube ref required", null);
        }
        if (question == null || question.isBlank()) {
            return AskOutcome.degraded("question must be non-blank", null);
        }

        // saiku#1430 — certified short-circuit, BEFORE the schema load and before the provider is
        // called. When the question is a data ask that overlaps a certified matchIntent, the
        // admin-approved query wins outright: the model is never asked, so there is nothing for it
        // to re-derive differently. See certifiedMatch() for the routing conditions.
        AskOutcome certified = certifiedMatch(ref, question, cellsetDigest, forceTool);
        if (certified != null) {
            return certified;
        }

        AiSchema schema;
        try {
            schema = metadataService.getSchema(ref);
        } catch (RuntimeException e) {
            log.warn("Failed to load schema for {} — cannot ask AI", ref, e);
            // Generic client-facing reason — the exception detail (datasource / JDBC error text)
            // is logged above, never echoed to the caller (#1282-class info-leak hardening).
            return AskOutcome.degraded("failed to load cube schema", null);
        }

        String schemaJson;
        String requestSchemaJson;
        try {
            // #3: serialise the PII-filtered agent view, never the raw schema. PII-tagged levels /
            // measures have their captions, sample members, descriptions and synonyms stripped before
            // the schema crosses the trust boundary to the vendor. Applies at every egress tier —
            // schema egress is permitted even at schema-only, but must still be PII-filtered.
            schemaJson = mapper.writeValueAsString(schema.toAgentView());
            requestSchemaJson = mapper.writeValueAsString(AiRequestJsonSchema.forRequest());
        } catch (JsonProcessingException e) {
            log.warn("Failed to serialise schema / request-schema for ask", e);
            return AskOutcome.degraded("schema serialisation failed", null);
        }

        // No-data guard (design §5): capture whether the CLIENT actually sent a digest BEFORE the
        // egress-policy strip below mutates it. This must not be conflated with the post-strip
        // value — under schema-only egress a digest that WAS on screen gets nulled for the LLM, but
        // that's "data present, withheld by policy", not "no analysis on screen". Only the latter
        // should refuse EMAIL_DRAFT (see the EMAIL_DRAFT routing branch further down).
        final boolean hadCellsetOnScreen = cellsetDigest != null && !cellsetDigest.isBlank();

        // #2: LLM-egress gate. When the dedicated egress guard does NOT permit aggregated cell
        // values to leave the box, STRIP the cellset digest so the prompt is schema-only. The ask
        // still runs — degraded (ungrounded), never refused. Fail-closed: an unwired guard denies
        // egress, so any doubt strips.
        String effectiveDigest = cellsetDigest;
        if (cellsetDigest != null && !cellsetDigest.isBlank() && !permitsCellDataEgress()) {
            effectiveDigest = null;
            // No data in the log — just the fact that the digest was withheld by policy.
            log.debug("Cellset digest withheld from LLM by egress policy; ask proceeds schema-only");
        }

        // #1553: send-time re-gate of currentQuery. When egress forbids aggregated cell data, redact
        // a COPY whose filter members are cleared (the picked MDX member unique names are
        // cell-derived) while keeping the query structure. Copy-not-mutate — the caller's object is
        // untouched. Fail-closed: an unwired/denying guard strips.
        AiQueryRequest effectiveQuery = currentQuery;
        if (currentQuery != null && !permitsCellDataEgress()) {
            effectiveQuery = redactFilterMembers(currentQuery);
        }
        // Serialise the current query into JSON for the provider to embed in the prompt.
        // Null/blank when absent — providers omit the "Current query" context block entirely
        // rather than say "Current query: null", which would just bloat the prompt.
        String currentQueryJson = null;
        if (effectiveQuery != null) {
            try {
                currentQueryJson = mapper.writeValueAsString(effectiveQuery);
            } catch (JsonProcessingException e) {
                log.debug("Failed to serialise currentQuery for ask context; omitting", e);
            }
        }
        // Slash-command routing: when the ask starts with `/<skill-name>` and that skill exists,
        // prefix the user's remaining ask with the skill body. The LLM then sees both the skill
        // steps and the user's follow-up (e.g. `/weekly-rollup last quarter instead of this week`)
        // and can adapt. Skills whose slug doesn't match fall through unchanged. When routing
        // through a space, the space's skillAllowlist gates which skills the slash-router (and the
        // catalogue below) can reach — a user asking `/weekly-rollup` in a space that doesn't
        // allowlist that skill falls through as a raw ask, same as if the skill didn't exist.
        String effectiveQuestion = maybeExpandSlashCommand(question, space);
        String skillsFragment = null;
        if (skills != null) {
            List<AgentSkill> catalog = skills.list();
            if (space != null) {
                catalog = catalog.stream()
                        .filter(s -> space.allowsSkill(s.name()))
                        .toList();
            }
            skillsFragment = AgentSkill.catalogPromptFragment(catalog);
            if (skillsFragment == null || skillsFragment.isBlank()) {
                skillsFragment = null;
            }
        }
        // Space system prompt is prepended by the provider to the built-in SYSTEM_PROMPT — the
        // persona voice ("You are the FoodMart Sales Analyst…") without giving up the tool-choice
        // rails that make the ask surface safe.
        String spaceSystemPrompt = space != null ? space.systemPrompt() : null;

        // #1553: send-time re-gate of history. When egress forbids aggregated cell data, drop
        // assistant-role turns (they replay model-emitted, cell-derived figures) and keep the user's
        // own words. New list — the caller's history is never mutated. Fail-closed via the same
        // guard as the digest / currentQuery strips.
        List<NlAskMessage> effectiveHistory = history == null ? List.of() : history;
        if (!permitsCellDataEgress()) {
            effectiveHistory = dropAssistantTurns(effectiveHistory);
        }

        NlAskRequest req = new NlAskRequest(
                ref,
                effectiveQuestion,
                schemaJson,
                requestSchemaJson,
                effectiveHistory,
                effectiveDigest,
                forceTool == null ? NlAskRequest.ForceTool.AUTO : forceTool,
                currentQueryJson,
                skillsFragment,
                spaceSystemPrompt,
                List.of());
        // A null listener is the buffered path, byte for byte the call this method made before
        // streaming existed (every provider's askStreaming short-circuits to ask in that case).
        NlAskResponse resp = provider.askStreaming(req, listener);

        if (resp.degraded()) {
            // saiku#1918 (17d): a degraded turn still cost money at the provider — the request was
            // sent and billed even though we couldn't use the answer. Report its usage so the
            // budget reflects the spend.
            return AskOutcome.degraded(resp.reason(), resp.model(), resp.inputTokens(), resp.outputTokens());
        }
        return routeResponse(resp, space, hadCellsetOnScreen);
    }

    /**
     * Map a NON-degraded provider response to an {@link AskOutcome} by which tool the provider's
     * model picked. Self-contained: handles its own JSON parse errors and space cube-scope
     * re-validation. {@code space} may be {@code null} (classic, non-space-scoped path).
     * {@code hadCellsetOnScreen} drives the {@link AskOutcome.Kind#EMAIL_DRAFT} no-data guard.
     */
    private AskOutcome routeResponse(NlAskResponse resp, AgentSpace space, boolean hadCellsetOnScreen) {
        try {
            NlAskResponse.Kind kind = resp.kind();
            if (kind == NlAskResponse.Kind.QUERY) {
                AiQueryRequest parsed = mapper.readValue(resp.payloadJson(), AiQueryRequest.class);
                // Persona guardrail (saiku#1453/#1463): the pre-LLM check at askInSpace validated
                // only the INPUT ref. The model's emitted query names its own cube, which a
                // prompt-injected question can push outside the allowlist. Re-validate the executed
                // cube here — this is the only place it can live, because AskOutcome carries no
                // space context, so a downstream resource (e.g. the streaming endpoint that
                // executes the query) cannot re-check it.
                if (space != null && !space.allowsCube(parsed.getCube())) {
                    String cubeName = parsed.getCube() == null
                            ? "(none)"
                            : parsed.getCube().getCubeName();
                    log.warn(
                            "Space '{}' scope violation: model emitted a query against non-allowlisted cube {}",
                            space.id(),
                            cubeName);
                    return AskOutcome.degraded(
                            "FORBIDDEN: cube " + cubeName + " is not in space '" + space.id() + "' allowlist",
                            resp.model(),
                            SpaceAccess.FORBIDDEN);
                }
                return AskOutcome.ok(parsed, resp.model(), resp.inputTokens(), resp.outputTokens());
            }
            if (kind == NlAskResponse.Kind.INSIGHT) {
                AiInsight insight = mapper.readValue(resp.payloadJson(), AiInsight.class);
                if (insight == null
                        || insight.getMarkdown() == null
                        || insight.getMarkdown().isBlank()) {
                    return AskOutcome.degraded("provider emitted empty insight", resp.model());
                }
                return AskOutcome.okInsight(insight, resp.model(), resp.inputTokens(), resp.outputTokens());
            }
            if (kind == NlAskResponse.Kind.EMAIL_DRAFT) {
                if (!hadCellsetOnScreen) {
                    return AskOutcome.degraded(
                            "No analysis is on screen to summarise — run a query first, then ask me to email it.",
                            resp.model());
                }
                AiEmailDraft draft = mapper.readValue(resp.payloadJson(), AiEmailDraft.class);
                if (draft == null
                        || draft.getSummary() == null
                        || draft.getSummary().isBlank()) {
                    return AskOutcome.degraded("provider emitted empty email draft", resp.model());
                }
                return AskOutcome.okEmailDraft(draft, resp.model(), resp.inputTokens(), resp.outputTokens());
            }
            if (kind == NlAskResponse.Kind.VIEW_CHANGE) {
                AiViewChange vc = mapper.readValue(resp.payloadJson(), AiViewChange.class);
                if (vc == null
                        || vc.getViewMode() == null
                        || !AiViewChangeCatalog.VIEW_MODES.contains(vc.getViewMode())) {
                    return AskOutcome.degraded("provider emitted invalid viewMode", resp.model());
                }
                if (vc.getChartType() != null
                        && !vc.getChartType().isBlank()
                        && !AiViewChangeCatalog.CHART_TYPE_IDS.contains(vc.getChartType())) {
                    return AskOutcome.degraded(
                            "provider emitted unknown chartType '" + vc.getChartType() + "'", resp.model());
                }
                return AskOutcome.okViewChange(vc, resp.model(), resp.inputTokens(), resp.outputTokens());
            }
            return AskOutcome.degraded("provider returned unexpected kind: " + kind, resp.model());
        } catch (JsonProcessingException e) {
            log.warn("Provider returned invalid JSON for kind={}: {}", resp.kind(), e.getMessage());
            // Generic client-facing reason — the parser detail is logged above, not echoed
            // to the caller (#1282-class info-leak hardening). Kind is a safe enum.
            return AskOutcome.degraded("provider emitted invalid JSON for " + resp.kind(), resp.model());
        }
    }

    /**
     * saiku#1430 — resolve the ask to a certified query, or return {@code null} to let the model
     * handle it.
     *
     * <p>Short-circuits BEFORE the provider round-trip, not by prompting harder. A prompt
     * instruction ("prefer the certified answer") is a request the model can weigh against its own
     * judgement; a pre-LLM routing decision is a guarantee. The CFO's certified revenue number is
     * either what comes back, or the ask wasn't a certified ask.
     *
     * <p>Deliberately narrow — certified routing fires only for a genuine data ask:
     *
     * <ul>
     *   <li>No cellset digest on screen. A digest means the user is asking a follow-up about data
     *       already rendered ("why did June drop?"); substituting a fresh certified query there
     *       would answer a question nobody asked. {@code INSIGHT} / {@code VIEW_CHANGE} follow-ups
     *       reach the model as usual.
     *   <li>No explicit intent override that isn't {@code QUERY} — an operator who picked a mode in
     *       the drawer has said what they want.
     *   <li>The ask is against the same cube the certified query was approved for.
     * </ul>
     *
     * <p>Returns {@code null} (rather than a degraded outcome) when nothing matches, so a
     * non-certified ask takes the ordinary path with no behavioural difference.
     */
    private AskOutcome certifiedMatch(
            AiCubeRef ref, String question, String cellsetDigest, NlAskRequest.ForceTool forceTool) {
        if (certifiedQueries == null) {
            return null;
        }
        if (cellsetDigest != null && !cellsetDigest.isBlank()) {
            return null; // follow-up about data already on screen, not a data request
        }
        if (question.startsWith("/")) {
            return null; // an explicit /skill invocation outranks a certified match
        }
        NlAskRequest.ForceTool ft = forceTool == null ? NlAskRequest.ForceTool.AUTO : forceTool;
        if (ft != NlAskRequest.ForceTool.AUTO && ft != NlAskRequest.ForceTool.QUERY) {
            return null; // the caller explicitly asked for insight / view change / dashboard
        }
        String cubeName = ref == null ? null : ref.getCubeName();
        return certifiedQueries
                .match(question, cubeName)
                .<AskOutcome>map(cq -> {
                    log.info("certified query '{}' matched the ask — executing verbatim (no model call)", cq.id());
                    return AskOutcome.okCertified(cq);
                })
                .orElse(null);
    }

    /**
     * If {@code question} starts with {@code /<skill-name>} (kebab-case, up to whitespace), and
     * the registry knows that skill, expand it to {@code <skill body> + <remainder of question>}.
     * When {@code space} is non-null the skill must also be in the space's allowlist — otherwise
     * the slash falls through unchanged so the LLM sees the raw ask.
     */
    private String maybeExpandSlashCommand(String question, AgentSpace space) {
        if (skills == null || question == null || !question.startsWith("/")) {
            return question;
        }
        int split = question.indexOf(' ');
        String slug = split < 0 ? question.substring(1) : question.substring(1, split);
        if (slug.isBlank()) {
            return question;
        }
        if (space != null && !space.allowsSkill(slug)) {
            return question;
        }
        return skills.get(slug)
                .map(skill -> {
                    String remainder =
                            split < 0 ? "" : question.substring(split).trim();
                    StringBuilder out = new StringBuilder();
                    out.append("Skill: ").append(skill.name()).append('\n');
                    out.append(skill.body().trim());
                    if (!remainder.isEmpty()) {
                        out.append("\n\nUser follow-up: ").append(remainder);
                    }
                    return out.toString();
                })
                .orElse(question);
    }

    private static ObjectMapper defaultMapper() {
        ObjectMapper m = new ObjectMapper();
        // Keep the schema-as-context terse — Saiku's AiSchema toggles already control includes.
        m.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        return m;
    }
}
