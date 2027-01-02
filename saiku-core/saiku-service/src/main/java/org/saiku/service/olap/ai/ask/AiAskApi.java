/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.olap.ai.ask;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.ArrayList;
import java.util.List;
import org.saiku.olap.query2.ThinQueryModel;
import org.saiku.service.olap.ai.AiCubeRef;
import org.saiku.service.olap.ai.AiQueryRequest;
import org.saiku.service.olap.ai.AiQueryResponse;

/**
 * DTOs for the {@code POST /saiku/api/ai/ask} wire contract.
 *
 * <p>Held in saiku-service so both the resource and any future MCP/agent consumer can deserialise
 * against the same types. Names follow the existing AI Query convention.
 */
public final class AiAskApi {

    private AiAskApi() {}

    /** Wire shape for {@code POST /saiku/api/ai/ask} body. */
    public static class AskRequest {
        /** See {@link #isCubePinned()}. */
        private boolean cubePinned;

        /**
         * True if the answer may only come from {@link #getCube()}: an embed token is limited to one
         * cube, and its guest writes the whole prompt. Set by the server; never read from JSON.
         */
        @com.fasterxml.jackson.annotation.JsonIgnore
        public boolean isCubePinned() {
            return cubePinned;
        }

        @com.fasterxml.jackson.annotation.JsonIgnore
        public void setCubePinned(boolean cubePinned) {
            this.cubePinned = cubePinned;
        }

        private String question;
        private AiCubeRef cube;
        private List<NlAskMessageDto> history;
        /**
         * Optional markdown digest of the user's currently-rendered cellset (built client-side from
         * {@code query.result}). When present, the model can route to the {@code emit_insight} tool
         * ('spot trends') or pick a sensible chart for {@code emit_view_change}. When absent, only
         * {@code emit_query} is realistically reachable. Subject to {@code AiPolicyGuard} on the
         * server — schema-only mode strips the digest before it reaches the LLM.
         */
        private String cellsetDigest;
        /**
         * Optional override of the model's tool choice. When null/empty (default), the model picks
         * among all four tools (query / insight / view_change / refusal). When set to "query" /
         * "insight" / "view_change" the server narrows the tool list to that one + refusal, so the
         * model can't route to a different intent for this turn. UX: the drawer surfaces this as a
         * segmented "Auto / Query / Insight / View" picker above the input — Auto leaves this null.
         */
        private String forceTool;
        /**
         * Optional snapshot of the user's current AiQueryRequest (projected from the live
         * queryModel client-side). When present, the LLM sees the existing query as context and is
         * instructed to PRESERVE fields the user didn't ask to change — e.g. "add therapeutic
         * class to columns" extends the cube view rather than wiping rows / filters / measures
         * the user already chose. Type is the raw AiQueryRequest wire shape; we deserialize it
         * back into an AiQueryRequest below before handing to the service.
         */
        private AiQueryRequest currentQuery;

        public String getQuestion() {
            return question;
        }

        public void setQuestion(String v) {
            this.question = v;
        }

        public AiCubeRef getCube() {
            return cube;
        }

        public void setCube(AiCubeRef v) {
            this.cube = v;
        }

        public List<NlAskMessageDto> getHistory() {
            return history;
        }

        public void setHistory(List<NlAskMessageDto> v) {
            this.history = v;
        }

        public String getCellsetDigest() {
            return cellsetDigest;
        }

        public void setCellsetDigest(String v) {
            this.cellsetDigest = v;
        }

        public String getForceTool() {
            return forceTool;
        }

        public void setForceTool(String v) {
            this.forceTool = v;
        }

        public AiQueryRequest getCurrentQuery() {
            return currentQuery;
        }

        public void setCurrentQuery(AiQueryRequest v) {
            this.currentQuery = v;
        }

        /** Convert the wire-shape history into the service-layer record list. */
        public List<NlAskMessage> historyAsMessages() {
            if (history == null || history.isEmpty()) return List.of();
            List<NlAskMessage> out = new ArrayList<>(history.size());
            for (NlAskMessageDto dto : history) {
                if (dto == null || dto.getRole() == null || dto.getContent() == null) continue;
                if ("assistant".equalsIgnoreCase(dto.getRole())) {
                    out.add(NlAskMessage.assistant(dto.getContent()));
                } else {
                    // Default to user for any other / unknown role string — the UI shouldn't
                    // surface system messages.
                    out.add(NlAskMessage.user(dto.getContent()));
                }
            }
            return out;
        }
    }

    /** One conversation turn over the wire — role + content. */
    public static class NlAskMessageDto {
        private String role;
        private String content;

        public NlAskMessageDto() {}

        public NlAskMessageDto(String role, String content) {
            this.role = role;
            this.content = content;
        }

        public String getRole() {
            return role;
        }

        public void setRole(String v) {
            this.role = v;
        }

        public String getContent() {
            return content;
        }

        public void setContent(String v) {
            this.content = v;
        }
    }

    /**
     * Wire response for {@code POST /saiku/api/ai/ask}.
     *
     * <p>On success: {@code degraded=false}, {@code request} is the structured query the model
     * emitted (handy for the UI's "edit in canvas" flow), {@code response} is the full
     * {@link AiQueryResponse} from executing it, and {@code generatedMdx} mirrors
     * {@code response.metadata.generatedMdx} for callers that don't want to dig.
     *
     * <p>On degraded: {@code degraded=true}, {@code reason} carries the explanation, other fields
     * are null. HTTP status is 503 when the provider isn't configured, 200 when execution failed
     * after a successful translation (so the client can still display the model's MDX guess).
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class AskResponse {
        private boolean degraded;
        private String reason;
        private String model;
        private AiQueryRequest request;
        private AiQueryResponse response;
        private String generatedMdx;
        /**
         * The structured {@link ThinQueryModel} the converter produced for the AI's request — the
         * same shape the workbench's chip UI manipulates. When present, "edit in canvas" can hydrate
         * the workspace builder directly (interactive chips) instead of pasting the generated MDX
         * (which the user can't drag/drop). Absent on degraded paths and on paths where conversion
         * failed before producing a ThinQuery.
         */
        private ThinQueryModel queryModel;
        /**
         * Markdown analysis of the user's current cellset. Present when the model picked {@code
         * emit_insight}. Mutually exclusive with {@link #request} / {@link #queryModel} / {@link
         * #viewChange} — exactly one is non-null on success.
         */
        private AiInsight insight;
        /**
         * Target view mode + chart type. Present when the model picked {@code emit_view_change}.
         * Mutually exclusive with the other intents as above.
         */
        private AiViewChange viewChange;
        /**
         * Composed email body. Present when the model picked {@code emit_email_draft} AND mail
         * delivery is configured on this server. Mutually exclusive with the other intents as
         * above. Draft-only — the browser opens a composer; sending happens via the existing
         * {@code /email/self}, never here.
         */
        private AiEmailDraft emailDraft;
        /**
         * saiku#1425: the outbound MCP tool call the chained-ask loop made and fed back to the
         * model on this step. Present only on a {@code MCP_TOOL_CALL} step of a {@code
         * POST /saiku/api/ai/ask/chain} response — the classic single-shot ask never advertises
         * outbound tools, so this is always null there.
         */
        private McpToolCallDto mcpToolCall;

        /**
         * saiku#2585: the model-chosen outbound MCP tool call awaiting user confirmation. Present only
         * on a {@code MCP_TOOL_PENDING} step of a chain response — the tool, server and arguments are
         * named so the user can decide; the call has NOT been sent. {@code pendingId} rides back on
         * {@code POST /ai/ask/mcp/{pendingId}/approve} / {@code .../decline}.
         */
        private McpPendingToolCallDto pendingMcpToolCall;

        public boolean isDegraded() {
            return degraded;
        }

        public void setDegraded(boolean v) {
            this.degraded = v;
        }

        public String getReason() {
            return reason;
        }

        public void setReason(String v) {
            this.reason = v;
        }

        public String getModel() {
            return model;
        }

        public void setModel(String v) {
            this.model = v;
        }

        public AiQueryRequest getRequest() {
            return request;
        }

        public void setRequest(AiQueryRequest v) {
            this.request = v;
        }

        public AiQueryResponse getResponse() {
            return response;
        }

        public void setResponse(AiQueryResponse v) {
            this.response = v;
        }

        public String getGeneratedMdx() {
            return generatedMdx;
        }

        public void setGeneratedMdx(String v) {
            this.generatedMdx = v;
        }

        public ThinQueryModel getQueryModel() {
            return queryModel;
        }

        public void setQueryModel(ThinQueryModel v) {
            this.queryModel = v;
        }

        public AiInsight getInsight() {
            return insight;
        }

        public void setInsight(AiInsight v) {
            this.insight = v;
        }

        public AiViewChange getViewChange() {
            return viewChange;
        }

        public void setViewChange(AiViewChange v) {
            this.viewChange = v;
        }

        public AiEmailDraft getEmailDraft() {
            return emailDraft;
        }

        public void setEmailDraft(AiEmailDraft v) {
            this.emailDraft = v;
        }

        public McpToolCallDto getMcpToolCall() {
            return mcpToolCall;
        }

        public void setMcpToolCall(McpToolCallDto v) {
            this.mcpToolCall = v;
        }

        public McpPendingToolCallDto getPendingMcpToolCall() {
            return pendingMcpToolCall;
        }

        public void setPendingMcpToolCall(McpPendingToolCallDto v) {
            this.pendingMcpToolCall = v;
        }
    }

    /**
     * Wire shape for {@link AiAskService.McpPendingToolCall} (saiku#2585) — the model-chosen
     * outbound tool call awaiting user confirmation on a {@code MCP_TOOL_PENDING} chain step.
     * {@code serverId} / {@code toolName} name where the call would go and what would run;
     * {@code argumentsJson} is the model's argument payload, shown to the user verbatim.
     */
    public static class McpPendingToolCallDto {
        private String pendingId;
        private String qualifiedName;
        private String serverId;
        private String toolName;
        private String argumentsJson;
        private int step;

        public String getPendingId() {
            return pendingId;
        }

        public void setPendingId(String v) {
            this.pendingId = v;
        }

        public String getQualifiedName() {
            return qualifiedName;
        }

        public void setQualifiedName(String v) {
            this.qualifiedName = v;
        }

        public String getServerId() {
            return serverId;
        }

        public void setServerId(String v) {
            this.serverId = v;
        }

        public String getToolName() {
            return toolName;
        }

        public void setToolName(String v) {
            this.toolName = v;
        }

        public String getArgumentsJson() {
            return argumentsJson;
        }

        public void setArgumentsJson(String v) {
            this.argumentsJson = v;
        }

        public int getStep() {
            return step;
        }

        public void setStep(int v) {
            this.step = v;
        }
    }

    /**
     * Wire response for {@code POST /ai/ask/mcp/{pendingId}/decline} (saiku#2585). {@code declined}
     * is true when the pending call was refused before anything was sent; {@code reason} carries the
     * human-readable stop. An unknown/expired/already-decided id is also a 200 with
     * {@code declined=false} and a reason — declining something that no longer exists must not look
     * like a failure, but must not claim the call was stopped either.
     */
    public static class McpDeclineResponse {
        private boolean declined;
        private String reason;

        public boolean isDeclined() {
            return declined;
        }

        public void setDeclined(boolean v) {
            this.declined = v;
        }

        public String getReason() {
            return reason;
        }

        public void setReason(String v) {
            this.reason = v;
        }
    }

    /**
     * Wire shape for {@link AiAskService.McpToolCallSummary} (saiku#1425) — the outbound tool call +
     * result a {@code MCP_TOOL_CALL} chain step carries.
     */
    public static class McpToolCallDto {
        private String qualifiedName;
        private String argumentsJson;
        private String resultDigest;
        private boolean error;

        public String getQualifiedName() {
            return qualifiedName;
        }

        public void setQualifiedName(String v) {
            this.qualifiedName = v;
        }

        public String getArgumentsJson() {
            return argumentsJson;
        }

        public void setArgumentsJson(String v) {
            this.argumentsJson = v;
        }

        public String getResultDigest() {
            return resultDigest;
        }

        public void setResultDigest(String v) {
            this.resultDigest = v;
        }

        public boolean isError() {
            return error;
        }

        public void setError(boolean v) {
            this.error = v;
        }
    }
}
