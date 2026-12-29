/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.olap.ai.ask;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.saiku.olap.dto.resultset.AbstractBaseCell;
import org.saiku.olap.dto.resultset.CellDataSet;
import org.saiku.olap.dto.resultset.DataCell;
import org.saiku.olap.dto.resultset.MemberCell;
import org.saiku.olap.query2.ThinQuery;
import org.saiku.service.mcp.outbound.McpOutboundServer;
import org.saiku.service.mcp.outbound.McpOutboundServerRegistry;
import org.saiku.service.mcp.outbound.McpOutboundToolCatalog;
import org.saiku.service.mcp.outbound.ScriptedHttpClient;
import org.saiku.service.olap.ThinQueryService;
import org.saiku.service.olap.ai.AiAxisSelection;
import org.saiku.service.olap.ai.AiCubeMetadataService;
import org.saiku.service.olap.ai.AiCubeRef;
import org.saiku.service.olap.ai.AiFilterSelection;
import org.saiku.service.olap.ai.AiMeasureSelection;
import org.saiku.service.olap.ai.AiNamedSet;
import org.saiku.service.olap.ai.AiPolicy;
import org.saiku.service.olap.ai.AiPolicyGuard;
import org.saiku.service.olap.ai.AiQueryRequest;
import org.saiku.service.olap.ai.AiSchema;
import org.saiku.service.olap.ai.KAnonymityFilter;
import org.saiku.service.olap.ai.audit.AiAuditEntry;
import org.saiku.service.olap.ai.audit.AiAuditLog;
import org.saiku.service.schedule.alert.WebhookUrlValidator;

/** Unit tests for {@link AiAskService}. Provider + metadata service are stubbed. */
public class AiAskServiceTest {

    private static final AiCubeRef CUBE = new AiCubeRef("conn", "cat", "sch", "Sales");

    @Test
    public void degradesWhenCubeRefNull() {
        AiAskService svc = new AiAskService(fixedSchemaService(emptySchema()), stub(NlAskResponse.ok("{}", "m", 0, 0)));
        AiAskService.AskOutcome out = svc.ask(null, "q", List.of());
        assertTrue(out.degraded());
        assertEquals("cube ref required", out.reason());
    }

    @Test
    public void degradesWhenQuestionBlank() {
        AiAskService svc = new AiAskService(fixedSchemaService(emptySchema()), stub(NlAskResponse.ok("{}", "m", 0, 0)));
        AiAskService.AskOutcome out = svc.ask(CUBE, "   ", List.of());
        assertTrue(out.degraded());
        assertEquals("question must be non-blank", out.reason());
    }

    @Test
    public void degradesWhenSchemaLoadThrows() {
        AiAskService svc = new AiAskService(
                ref -> {
                    throw new RuntimeException("cube not found");
                },
                stub(NlAskResponse.ok("{}", "m", 0, 0)));
        AiAskService.AskOutcome out = svc.ask(CUBE, "show sales", List.of());
        assertTrue(out.degraded());
        // #1282-class hardening: the client-facing reason is generic; the raw exception detail
        // ("cube not found", which can carry datasource / JDBC text) is logged server-side only.
        assertTrue(out.reason().contains("failed to load cube schema"));
        assertFalse(out.reason().contains("cube not found"));
    }

    @Test
    public void degradesWhenProviderDegrades() {
        AiAskService svc =
                new AiAskService(fixedSchemaService(emptySchema()), stub(NlAskResponse.degraded("not configured")));
        AiAskService.AskOutcome out = svc.ask(CUBE, "show sales", List.of());
        assertTrue(out.degraded());
        assertEquals("not configured", out.reason());
        assertNull(out.request());
    }

    @Test
    public void degradesWhenProviderEmitsInvalidJson() {
        AiAskService svc = new AiAskService(
                fixedSchemaService(emptySchema()), stub(NlAskResponse.ok("not-valid-json", "claude-x", 1, 1)));
        AiAskService.AskOutcome out = svc.ask(CUBE, "show sales", List.of());
        assertTrue(out.degraded());
        assertTrue(out.reason().contains("provider emitted invalid JSON"));
        assertEquals("claude-x", out.model());
    }

    @Test
    public void returnsParsedAiQueryRequestOnSuccess() {
        String emittedJson = "{"
                + "\"cube\":{\"connectionName\":\"conn\",\"catalog\":\"cat\",\"schema\":\"sch\",\"cubeName\":\"Sales\"},"
                + "\"measures\":[{\"name\":\"Store Sales\"}],"
                + "\"rows\":[{\"dimension\":\"Customers\",\"level\":\"Country\"}]"
                + "}";
        AiAskService svc = new AiAskService(
                fixedSchemaService(emptySchema()), stub(NlAskResponse.ok(emittedJson, "claude-x", 100, 50)));

        AiAskService.AskOutcome out = svc.ask(CUBE, "show sales by country", List.of());

        assertFalse(out.degraded());
        assertNotNull(out.request());
        assertEquals("Sales", out.request().getCube().getCubeName());
        assertEquals(1, out.request().getMeasures().size());
        assertEquals("Store Sales", out.request().getMeasures().get(0).getName());
        assertEquals("claude-x", out.model());
    }

    @Test
    public void passesQuestionAndHistoryToProviderUnchanged() {
        AtomicReference<NlAskRequest> seen = new AtomicReference<>();
        NlAskProvider capturing = req -> {
            seen.set(req);
            return NlAskResponse.ok("{\"cube\":{\"cubeName\":\"Sales\"},\"measures\":[]}", "m", 0, 0);
        };
        AiAskService svc = new AiAskService(fixedSchemaService(emptySchema()), capturing);
        // #1553: unchanged full-history passthrough now requires a posture that permits aggregated
        // egress. Under the fail-closed default the assistant turn would be dropped (covered by the
        // dedicated #1553 tests); this test asserts the plumbing forwards the whole history intact.
        svc.setEgressGuard(new AiPolicyGuard(AiPolicy.AGGREGATED));

        svc.ask(CUBE, "show sales by country", List.of(NlAskMessage.user("earlier"), NlAskMessage.assistant("ack")));

        NlAskRequest captured = seen.get();
        assertNotNull(captured);
        assertEquals("show sales by country", captured.question());
        assertEquals(2, captured.history().size());
        assertEquals(CUBE, captured.cubeRef());
        // Schema + request schema should both be non-empty JSON.
        assertTrue(captured.cubeSchemaJson().startsWith("{"));
        assertTrue(captured.requestJsonSchema().contains("AiQueryRequest"));
    }

    /* ---- saiku#1365 view-change allowlist (the LLM can't inject an arbitrary view) ---- */

    @Test
    public void acceptsAViewChangeWithAnAllowlistedChartType() {
        // A view-change whose chartType is in AiViewChangeCatalog.CHART_TYPE_IDS is
        // accepted (not degraded) and surfaced for the UI to apply.
        String json = "{\"viewMode\":\"chart\",\"chartType\":\"bar\",\"reason\":\"trend over time\"}";
        AiAskService svc = new AiAskService(
                fixedSchemaService(emptySchema()), stub(NlAskResponse.okViewChange(json, "claude-x", 1, 1)));
        AiAskService.AskOutcome out = svc.ask(CUBE, "make it a bar chart", List.of());
        assertFalse(out.degraded());
        assertNotNull(out.viewChange());
        assertEquals("chart", out.viewChange().getViewMode());
        assertEquals("bar", out.viewChange().getChartType());
    }

    @Test
    public void rejectsAHallucinatedChartType() {
        // The guardrail: anything outside the chartType allowlist is rejected
        // (degraded), so a hallucinated id can never reach the UI render path.
        // RED if the !CHART_TYPE_IDS.contains() guard at AiAskService were dropped.
        String json = "{\"viewMode\":\"chart\",\"chartType\":\"totally-made-up-3d-globe\"}";
        AiAskService svc = new AiAskService(
                fixedSchemaService(emptySchema()), stub(NlAskResponse.okViewChange(json, "claude-x", 1, 1)));
        AiAskService.AskOutcome out = svc.ask(CUBE, "switch view", List.of());
        assertTrue(out.degraded());
        assertTrue(out.reason().contains("unknown chartType"));
        assertNull("a rejected view-change must not surface to the UI", out.viewChange());
    }

    @Test
    public void rejectsAnInvalidViewMode() {
        // viewMode is likewise allowlisted (grid | chart) — a bogus mode degrades.
        String json = "{\"viewMode\":\"hologram\",\"chartType\":\"bar\"}";
        AiAskService svc = new AiAskService(
                fixedSchemaService(emptySchema()), stub(NlAskResponse.okViewChange(json, "claude-x", 1, 1)));
        AiAskService.AskOutcome out = svc.ask(CUBE, "switch view", List.of());
        assertTrue(out.degraded());
        assertTrue(out.reason().contains("invalid viewMode"));
    }

    /* ---- NL email-draft intent (draft-only — the AI never sends) ---- */

    @Test
    public void returnsParsedEmailDraftOnSuccess() {
        AiAskService svc = new AiAskService(
                fixedSchemaService(emptySchema()),
                stub(NlAskResponse.okEmailDraft("{\"summary\":\"Large tier leads at 7,000.\"}", "m", 0, 0)));

        // No-data guard (design §5): EMAIL_DRAFT only succeeds when the client actually sent a
        // cellset digest (analysis on screen) — exercise the overload that carries one.
        AiAskService.AskOutcome out =
                svc.ask(CUBE, "draft an email summarising this", List.of(), "| Tier | Balance |\n| Large | 7,000 |");

        assertFalse(out.degraded());
        assertEquals(AiAskService.AskOutcome.Kind.EMAIL_DRAFT, out.kind());
        assertNotNull(out.emailDraft());
        assertEquals("Large tier leads at 7,000.", out.emailDraft().getSummary());
    }

    @Test
    public void degradesWhenEmailDraftSummaryBlank() {
        AiAskService svc = new AiAskService(
                fixedSchemaService(emptySchema()), stub(NlAskResponse.okEmailDraft("{\"summary\":\"\"}", "m", 0, 0)));

        // Non-blank digest so this exercises the empty-summary guard, not the no-data guard.
        AiAskService.AskOutcome out =
                svc.ask(CUBE, "draft an email summarising this", List.of(), "| Tier | Balance |\n| Large | 7,000 |");

        assertTrue(out.degraded());
        assertTrue(out.reason().contains("empty email draft"));
        assertNull(out.emailDraft());
    }

    @Test
    public void refusesEmailDraftWhenNoCellsetOnScreen() {
        // Design §5 belt-and-braces: the server refuses EMAIL_DRAFT when the client sent no
        // cellset digest at all (no analysis on screen), BEFORE the egress-strip could otherwise
        // conflate this with a digest withheld by policy. Checked here regardless of what the
        // provider stub would return.
        AiAskService svc = new AiAskService(
                fixedSchemaService(emptySchema()),
                stub(NlAskResponse.okEmailDraft("{\"summary\":\"Large tier leads at 7,000.\"}", "m", 0, 0)));

        AiAskService.AskOutcome out = svc.ask(CUBE, "draft an email summarising this", List.of(), null);

        assertTrue(out.degraded());
        assertTrue(out.reason().contains("run a query first"));
        assertNull(out.emailDraft());
    }

    @Test
    public void draftsEmailWhenDigestPresentButEgressStripped() {
        // Regression guard for the capture-before-strip invariant: the CLIENT sent a non-blank
        // digest (there WAS analysis on screen), but schema-only egress strips it before it reaches
        // the LLM. That must NOT be conflated with "client sent nothing" — hadCellsetOnScreen is
        // captured before the strip, so EMAIL_DRAFT still succeeds. If someone later moved that
        // capture to read the post-strip value, this test would fail.
        AiAskService svc = new AiAskService(
                fixedSchemaService(emptySchema()),
                stub(NlAskResponse.okEmailDraft("{\"summary\":\"Large tier leads at 7,000.\"}", "m", 0, 0)));
        svc.setEgressGuard(new AiPolicyGuard(AiPolicy.SCHEMA_ONLY));

        AiAskService.AskOutcome out =
                svc.ask(CUBE, "draft an email summarising this", List.of(), "| Tier | Balance |\n| Large | 7,000 |");

        assertFalse(out.degraded());
        assertEquals(AiAskService.AskOutcome.Kind.EMAIL_DRAFT, out.kind());
        assertNotNull(out.emailDraft());
        assertEquals("Large tier leads at 7,000.", out.emailDraft().getSummary());
    }

    /* ---- saiku#1426 skill catalogue + slash-command expansion ---- */

    @Test
    public void injectsSkillsFragmentIntoRequest() throws Exception {
        AtomicReference<NlAskRequest> seen = new AtomicReference<>();
        NlAskProvider capturing = req -> {
            seen.set(req);
            return NlAskResponse.ok("{\"cube\":{\"cubeName\":\"Sales\"},\"measures\":[]}", "m", 0, 0);
        };
        AiAskService svc = new AiAskService(fixedSchemaService(emptySchema()), capturing);
        svc.setSkills(new AgentSkillRegistry(java.nio.file.Path.of("/does/not/exist")));
        // Force a non-empty registry by pointing at a real tmp dir with one skill.
        java.nio.file.Path tmp = java.nio.file.Files.createTempDirectory("skills");
        java.nio.file.Files.writeString(
                tmp.resolve("weekly-rollup.md"), "---\nname: weekly-rollup\ndescription: Weekly rollup\n---\n\nbody\n");
        svc.setSkills(new AgentSkillRegistry(tmp));

        svc.ask(CUBE, "show sales", List.of());

        NlAskRequest captured = seen.get();
        assertNotNull(captured);
        assertNotNull(captured.skillsFragment());
        assertTrue(captured.skillsFragment().contains("/weekly-rollup"));
        assertTrue(captured.skillsFragment().contains("Weekly rollup"));
    }

    @Test
    public void expandsSlashCommandIntoQuestion() throws Exception {
        AtomicReference<NlAskRequest> seen = new AtomicReference<>();
        NlAskProvider capturing = req -> {
            seen.set(req);
            return NlAskResponse.ok("{\"cube\":{\"cubeName\":\"Sales\"},\"measures\":[]}", "m", 0, 0);
        };
        AiAskService svc = new AiAskService(fixedSchemaService(emptySchema()), capturing);
        java.nio.file.Path tmp = java.nio.file.Files.createTempDirectory("skills");
        java.nio.file.Files.writeString(
                tmp.resolve("weekly-rollup.md"),
                "---\nname: weekly-rollup\ndescription: Weekly rollup\n---\n\n1. Query totals.\n2. Compare.\n");
        svc.setSkills(new AgentSkillRegistry(tmp));

        svc.ask(CUBE, "/weekly-rollup for Q4 instead", List.of());

        NlAskRequest captured = seen.get();
        assertNotNull(captured);
        assertTrue(captured.question().contains("Skill: weekly-rollup"));
        assertTrue(captured.question().contains("Query totals"));
        assertTrue(captured.question().contains("User follow-up: for Q4 instead"));
    }

    @Test
    public void slashCommandFallsThroughWhenSkillMissing() throws Exception {
        AtomicReference<NlAskRequest> seen = new AtomicReference<>();
        NlAskProvider capturing = req -> {
            seen.set(req);
            return NlAskResponse.ok("{\"cube\":{\"cubeName\":\"Sales\"},\"measures\":[]}", "m", 0, 0);
        };
        AiAskService svc = new AiAskService(fixedSchemaService(emptySchema()), capturing);
        java.nio.file.Path tmp = java.nio.file.Files.createTempDirectory("skills");
        svc.setSkills(new AgentSkillRegistry(tmp));

        svc.ask(CUBE, "/nonexistent-skill for Q4", List.of());

        NlAskRequest captured = seen.get();
        assertNotNull(captured);
        // Unchanged — the slash prefix survives so the LLM can interpret it as a raw ask.
        assertEquals("/nonexistent-skill for Q4", captured.question());
    }

    @Test
    public void skillsFragmentNullWhenNoRegistry() throws Exception {
        AtomicReference<NlAskRequest> seen = new AtomicReference<>();
        NlAskProvider capturing = req -> {
            seen.set(req);
            return NlAskResponse.ok("{\"cube\":{\"cubeName\":\"Sales\"},\"measures\":[]}", "m", 0, 0);
        };
        AiAskService svc = new AiAskService(fixedSchemaService(emptySchema()), capturing);
        // No setSkills() call — legacy path.

        svc.ask(CUBE, "show sales", List.of());

        assertNull(seen.get().skillsFragment());
    }

    /* ---- saiku#1440 agent-space scope enforcement ---- */

    @Test
    public void spaceScopedAskDegradesWithoutRegistry() throws Exception {
        AiAskService svc = new AiAskService(fixedSchemaService(emptySchema()), stub(NlAskResponse.ok("{}", "m", 0, 0)));
        AiAskService.AskOutcome out =
                svc.askInSpace("sales-analyst", CUBE, "show sales", List.of(), null, NlAskRequest.ForceTool.AUTO, null);
        assertTrue(out.degraded());
        assertTrue(out.reason().contains("agent spaces are not configured"));
    }

    @Test
    public void spaceScopedAskDegradesForMissingSpace() throws Exception {
        AiAskService svc = new AiAskService(fixedSchemaService(emptySchema()), stub(NlAskResponse.ok("{}", "m", 0, 0)));
        java.nio.file.Path tmp = java.nio.file.Files.createTempDirectory("spaces");
        svc.setSpaces(new AgentSpaceRegistry(tmp));

        AiAskService.AskOutcome out = svc.askInSpace(
                "does-not-exist", CUBE, "show sales", List.of(), null, NlAskRequest.ForceTool.AUTO, null);
        assertTrue(out.degraded());
        assertTrue(out.reason().contains("space not found"));
    }

    @Test
    public void spaceScopedAskEnforcesAllowlist() throws Exception {
        AtomicReference<NlAskRequest> seen = new AtomicReference<>();
        // Emit the full 4-coordinate cube the real model returns (AiRequestJsonSchema marks all
        // four required) so the post-LLM allowlist re-check (saiku#1453) sees an allowlisted cube.
        NlAskProvider capturing = req -> {
            seen.set(req);
            return NlAskResponse.ok(
                    "{\"cube\":{\"connectionName\":\"conn\",\"catalog\":\"cat\",\"schema\":\"sch\",\"cubeName\":\"Sales\"},"
                            + "\"measures\":[]}",
                    "m",
                    0,
                    0);
        };
        AiAskService svc = new AiAskService(fixedSchemaService(emptySchema()), capturing);
        java.nio.file.Path tmp = java.nio.file.Files.createTempDirectory("spaces");
        java.nio.file.Files.writeString(
                tmp.resolve("sales.json"),
                "{\"id\":\"sales-analyst\",\"name\":\"Sales Analyst\","
                        + "\"systemPrompt\":\"You are the Sales Analyst.\","
                        + "\"cubeAllowlist\":["
                        + "{\"connectionName\":\"conn\",\"catalog\":\"cat\",\"schema\":\"sch\",\"cubeName\":\"Sales\"}"
                        + "]}");
        svc.setSpaces(new AgentSpaceRegistry(tmp));

        // In-allowlist ref: allowed.
        AiAskService.AskOutcome allowed =
                svc.askInSpace("sales-analyst", CUBE, "show sales", List.of(), null, NlAskRequest.ForceTool.AUTO, null);
        assertFalse(allowed.degraded());
        assertNotNull(seen.get());
        assertEquals("You are the Sales Analyst.", seen.get().spaceSystemPrompt());

        // Ref outside the allowlist: FORBIDDEN.
        AiCubeRef other = new AiCubeRef("conn", "cat", "sch", "Different");
        AiAskService.AskOutcome forbidden = svc.askInSpace(
                "sales-analyst", other, "show sales", List.of(), null, NlAskRequest.ForceTool.AUTO, null);
        assertTrue(forbidden.degraded());
        assertTrue(forbidden.reason().startsWith("FORBIDDEN"));
    }

    @Test
    public void spaceScopedAskRejectsLlmQueryAgainstNonAllowlistedCube() throws Exception {
        // saiku#1453/#1463 — the input ref is allowlisted (passes the pre-LLM check), but the
        // provider's emitted QUERY names a DIFFERENT cube outside the allowlist (as a prompt
        // injection would coax it to). The executed cube must be re-validated: the outcome has to
        // degrade FORBIDDEN, not surface a query the streaming endpoint would then execute against
        // the foreign cube.
        String foreignCubeJson = "{"
                + "\"cube\":{\"connectionName\":\"conn\",\"catalog\":\"cat\",\"schema\":\"sch\",\"cubeName\":\"HR\"},"
                + "\"measures\":[{\"name\":\"Salary\"}]"
                + "}";
        AiAskService svc = new AiAskService(
                fixedSchemaService(emptySchema()), stub(NlAskResponse.ok(foreignCubeJson, "claude-x", 10, 5)));
        java.nio.file.Path tmp = java.nio.file.Files.createTempDirectory("spaces");
        java.nio.file.Files.writeString(
                tmp.resolve("sales.json"),
                "{\"id\":\"sales-analyst\",\"name\":\"Sales Analyst\","
                        + "\"cubeAllowlist\":["
                        + "{\"connectionName\":\"conn\",\"catalog\":\"cat\",\"schema\":\"sch\",\"cubeName\":\"Sales\"}"
                        + "]}");
        svc.setSpaces(new AgentSpaceRegistry(tmp));

        // CUBE (Sales) is allowlisted, so the pre-LLM check passes; the model then emits an HR query.
        AiAskService.AskOutcome out =
                svc.askInSpace("sales-analyst", CUBE, "show sales", List.of(), null, NlAskRequest.ForceTool.AUTO, null);

        assertTrue("LLM-chosen cube outside the allowlist must be refused", out.degraded());
        assertTrue(
                "denial must carry the FORBIDDEN prefix so the 403 mapping applies: " + out.reason(),
                out.reason().startsWith("FORBIDDEN"));
        assertNull("a forbidden cross-cube query must not surface an executable request", out.request());
    }

    @Test
    public void spaceScopedAskAllowsLlmQueryAgainstAllowlistedCube() throws Exception {
        // Companion to the bypass test: when the emitted QUERY names an allowlisted cube, the
        // re-check is transparent — the request surfaces normally.
        String allowedCubeJson = "{"
                + "\"cube\":{\"connectionName\":\"conn\",\"catalog\":\"cat\",\"schema\":\"sch\",\"cubeName\":\"Sales\"},"
                + "\"measures\":[{\"name\":\"Store Sales\"}]"
                + "}";
        AiAskService svc = new AiAskService(
                fixedSchemaService(emptySchema()), stub(NlAskResponse.ok(allowedCubeJson, "claude-x", 10, 5)));
        java.nio.file.Path tmp = java.nio.file.Files.createTempDirectory("spaces");
        java.nio.file.Files.writeString(
                tmp.resolve("sales.json"),
                "{\"id\":\"sales-analyst\",\"name\":\"Sales Analyst\","
                        + "\"cubeAllowlist\":["
                        + "{\"connectionName\":\"conn\",\"catalog\":\"cat\",\"schema\":\"sch\",\"cubeName\":\"Sales\"}"
                        + "]}");
        svc.setSpaces(new AgentSpaceRegistry(tmp));

        AiAskService.AskOutcome out =
                svc.askInSpace("sales-analyst", CUBE, "show sales", List.of(), null, NlAskRequest.ForceTool.AUTO, null);

        assertFalse(out.degraded());
        assertNotNull(out.request());
        assertEquals("Sales", out.request().getCube().getCubeName());
    }

    @Test
    public void spaceScopedAskUsesDefaultCubeWhenAbsent() throws Exception {
        AtomicReference<NlAskRequest> seen = new AtomicReference<>();
        NlAskProvider capturing = req -> {
            seen.set(req);
            return NlAskResponse.ok(
                    "{\"cube\":{\"connectionName\":\"conn\",\"catalog\":\"cat\",\"schema\":\"sch\",\"cubeName\":\"Sales\"},"
                            + "\"measures\":[]}",
                    "m",
                    0,
                    0);
        };
        AiAskService svc = new AiAskService(fixedSchemaService(emptySchema()), capturing);
        java.nio.file.Path tmp = java.nio.file.Files.createTempDirectory("spaces");
        java.nio.file.Files.writeString(
                tmp.resolve("sales.json"),
                "{\"id\":\"sales-analyst\",\"name\":\"Sales Analyst\","
                        + "\"cubeAllowlist\":["
                        + "{\"connectionName\":\"conn\",\"catalog\":\"cat\",\"schema\":\"sch\",\"cubeName\":\"Sales\"}"
                        + "]}");
        svc.setSpaces(new AgentSpaceRegistry(tmp));

        AiAskService.AskOutcome out =
                svc.askInSpace("sales-analyst", null, "show sales", List.of(), null, NlAskRequest.ForceTool.AUTO, null);
        assertFalse(out.degraded());
        assertEquals("Sales", seen.get().cubeRef().getCubeName());
    }

    @Test
    public void spaceFiltersSkillCatalogueToAllowlist() throws Exception {
        AtomicReference<NlAskRequest> seen = new AtomicReference<>();
        NlAskProvider capturing = req -> {
            seen.set(req);
            return NlAskResponse.ok("{\"cube\":{\"cubeName\":\"Sales\"},\"measures\":[]}", "m", 0, 0);
        };
        AiAskService svc = new AiAskService(fixedSchemaService(emptySchema()), capturing);
        java.nio.file.Path tmp = java.nio.file.Files.createTempDirectory("skills");
        java.nio.file.Files.writeString(
                tmp.resolve("allowed.md"),
                "---\nname: allowed-skill\ndescription: Allowed skill for this space\n---\n\nbody\n");
        java.nio.file.Files.writeString(
                tmp.resolve("blocked.md"),
                "---\nname: blocked-skill\ndescription: Blocked skill for this space\n---\n\nbody\n");
        svc.setSkills(new AgentSkillRegistry(tmp));

        java.nio.file.Path spacesTmp = java.nio.file.Files.createTempDirectory("spaces");
        java.nio.file.Files.writeString(
                spacesTmp.resolve("sales.json"),
                "{\"id\":\"sales\",\"name\":\"Sales\","
                        + "\"skillAllowlist\":[\"allowed-skill\"],"
                        + "\"cubeAllowlist\":["
                        + "{\"connectionName\":\"conn\",\"catalog\":\"cat\",\"schema\":\"sch\",\"cubeName\":\"Sales\"}"
                        + "]}");
        svc.setSpaces(new AgentSpaceRegistry(spacesTmp));

        svc.askInSpace("sales", CUBE, "show sales", List.of(), null, NlAskRequest.ForceTool.AUTO, null);

        String fragment = seen.get().skillsFragment();
        assertNotNull(fragment);
        assertTrue("allowed skill should surface: " + fragment, fragment.contains("/allowed-skill"));
        assertFalse("blocked skill must not surface: " + fragment, fragment.contains("/blocked-skill"));
    }

    /* ---- LLM-egress gate: cellset-digest strip (#2) + PII-filtered schema (#3) ---- */

    @Test
    public void egressSchemaOnlyStripsCellsetDigestButAskStillSucceeds() {
        // Egress posture is the fail-closed default (schema-only) → the supplied cellset digest must
        // be withheld from the provider request, but the ask still runs (degraded/ungrounded, NOT
        // refused).
        AtomicReference<NlAskRequest> seen = new AtomicReference<>();
        NlAskProvider capturing = req -> {
            seen.set(req);
            return NlAskResponse.ok("{\"cube\":{\"cubeName\":\"Sales\"},\"measures\":[]}", "m", 0, 0);
        };
        AiAskService svc = new AiAskService(fixedSchemaService(emptySchema()), capturing);
        svc.setEgressGuard(new AiPolicyGuard(AiPolicy.SCHEMA_ONLY));

        AiAskService.AskOutcome out = svc.ask(CUBE, "spot the trend", List.of(), "| Country | Sales |\n| CA | 42 |");

        assertFalse("schema-only egress must degrade to schema-only, not refuse the ask", out.degraded());
        assertNotNull(seen.get());
        assertNull(
                "cellset digest must be stripped under schema-only egress",
                seen.get().cellsetDigest());
    }

    @Test
    public void egressAggregatedPassesCellsetDigestThrough() {
        AtomicReference<NlAskRequest> seen = new AtomicReference<>();
        NlAskProvider capturing = req -> {
            seen.set(req);
            return NlAskResponse.ok("{\"cube\":{\"cubeName\":\"Sales\"},\"measures\":[]}", "m", 0, 0);
        };
        AiAskService svc = new AiAskService(fixedSchemaService(emptySchema()), capturing);
        svc.setEgressGuard(new AiPolicyGuard(AiPolicy.AGGREGATED));

        String digest = "| Country | Sales |\n| CA | 42 |";
        svc.ask(CUBE, "spot the trend", List.of(), digest);

        assertNotNull(seen.get());
        assertEquals(
                "aggregated egress must pass the digest through",
                digest,
                seen.get().cellsetDigest());
    }

    @Test
    public void egressGuardUnwiredFailsClosedAndStripsDigest() {
        // No setEgressGuard() call — the guard is null. Fail-closed: absence of a permit means the
        // digest is stripped, never leaked.
        AtomicReference<NlAskRequest> seen = new AtomicReference<>();
        NlAskProvider capturing = req -> {
            seen.set(req);
            return NlAskResponse.ok("{\"cube\":{\"cubeName\":\"Sales\"},\"measures\":[]}", "m", 0, 0);
        };
        AiAskService svc = new AiAskService(fixedSchemaService(emptySchema()), capturing);

        svc.ask(CUBE, "spot the trend", List.of(), "| Country | Sales |\n| CA | 42 |");

        assertNotNull(seen.get());
        assertNull(
                "an unwired egress guard must fail closed and strip the digest",
                seen.get().cellsetDigest());
    }

    @Test
    public void schemaHandedToProviderIsPiiFilteredAgentView() {
        // #3: the schema JSON in the provider request must be the agent view — a PII-tagged level's
        // sample members (and captions) must NOT appear; the [REDACTED] sentinel does.
        AtomicReference<NlAskRequest> seen = new AtomicReference<>();
        NlAskProvider capturing = req -> {
            seen.set(req);
            return NlAskResponse.ok("{\"cube\":{\"cubeName\":\"Sales\"},\"measures\":[]}", "m", 0, 0);
        };
        AiAskService svc = new AiAskService(fixedSchemaService(piiSchema()), capturing);

        svc.ask(CUBE, "show customers", List.of());

        String schemaJson = seen.get().cubeSchemaJson();
        assertNotNull(schemaJson);
        assertFalse("PII sample member caption must not egress: " + schemaJson, schemaJson.contains("John Smith"));
        assertFalse("PII display name must not egress: " + schemaJson, schemaJson.contains("Customer Name"));
        assertTrue("redaction sentinel must be present: " + schemaJson, schemaJson.contains("[REDACTED]"));
    }

    /* ---- saiku#1553: send-time re-gate of history + currentQuery egress ---- */

    /** History with a user turn, an assistant turn carrying a cell-derived figure, and a 2nd user turn. */
    private static List<NlAskMessage> historyWithAssistantFigure() {
        return List.of(
                NlAskMessage.user("show sales by tier"),
                NlAskMessage.assistant("Insight: the Large tier leads at 7,000."),
                NlAskMessage.user("now email it"));
    }

    /**
     * A currentQuery snapshot with a resolvable measure + a slicer filter whose member is a specific
     * customer's MDX unique name — the cell-derived selection #1553 must strip under schema-only.
     */
    private static AiQueryRequest currentQueryWithFilterMember() {
        AiQueryRequest cq = new AiQueryRequest();
        cq.setCube(CUBE);
        cq.setMeasures(new ArrayList<>(List.of(new AiMeasureSelection("Store Sales"))));
        AiFilterSelection filter = new AiFilterSelection(
                "Customers", "[Customers]", "[Customers].[Name]", new ArrayList<>(List.of("[Customers].[John Smith]")));
        cq.setFilters(new ArrayList<>(List.of(filter)));
        return cq;
    }

    /** saiku#2542: rows/columns member lists and named-set MDX carry the same member names. */
    private static AiQueryRequest currentQueryWithMembersEverywhere() {
        AiQueryRequest cq = currentQueryWithFilterMember();
        AiAxisSelection row = new AiAxisSelection();
        row.setDimension("Customers");
        row.setHierarchy("[Customers]");
        row.setLevel("[Customers].[Name]");
        row.setMembers(new ArrayList<>(List.of("[Customers].[John Smith]")));
        AiAxisSelection column = new AiAxisSelection();
        column.setDimension("Time");
        column.setLevel("[Time].[Month]");
        column.setMembers(new ArrayList<>(List.of("[Time].[1997].[Q1]")));
        cq.setRows(new ArrayList<>(List.of(row)));
        cq.setColumns(new ArrayList<>(List.of(column)));
        cq.setNamedSets(
                new ArrayList<>(List.of(new AiNamedSet("top-customers", "TOPCOUNT([Customers].[Name].MEMBERS, 5)"))));
        return cq;
    }

    @Test
    public void schemaOnlyStripsRowColumnMembersAndNamedSetExpressions() {
        AtomicReference<NlAskRequest> seen = new AtomicReference<>();
        NlAskProvider capturing = req -> {
            seen.set(req);
            return NlAskResponse.ok("{\"cube\":{\"cubeName\":\"Sales\"},\"measures\":[]}", "m", 0, 0);
        };
        AiAskService svc = new AiAskService(fixedSchemaService(emptySchema()), capturing);
        svc.setEgressGuard(new AiPolicyGuard(AiPolicy.SCHEMA_ONLY));

        svc.ask(
                CUBE,
                "spot the trend",
                List.of(),
                null,
                NlAskRequest.ForceTool.AUTO,
                currentQueryWithMembersEverywhere());

        String cqJson = seen.get().currentQueryJson();
        assertNotNull(cqJson);
        assertFalse("row member must be stripped: " + cqJson, cqJson.contains("[Customers].[John Smith]"));
        assertFalse("column member must be stripped: " + cqJson, cqJson.contains("[Time].[1997].[Q1]"));
        assertFalse("named-set MDX must be stripped: " + cqJson, cqJson.contains("TOPCOUNT"));
        // Structure kept: dimension/level refs survive so the model still sees the query's shape.
        assertTrue("row dimension ref retained: " + cqJson, cqJson.contains("\"dimension\":\"Customers\""));
        assertTrue("named-set name retained: " + cqJson, cqJson.contains("top-customers"));
    }

    @Test
    public void schemaOnlyDropsAssistantHistoryTurnsButKeepsUserTurns() {
        AtomicReference<NlAskRequest> seen = new AtomicReference<>();
        NlAskProvider capturing = req -> {
            seen.set(req);
            return NlAskResponse.ok("{\"cube\":{\"cubeName\":\"Sales\"},\"measures\":[]}", "m", 0, 0);
        };
        AiAskService svc = new AiAskService(fixedSchemaService(emptySchema()), capturing);
        svc.setEgressGuard(new AiPolicyGuard(AiPolicy.SCHEMA_ONLY));

        svc.ask(CUBE, "follow up", historyWithAssistantFigure(), null, NlAskRequest.ForceTool.AUTO, null);

        NlAskRequest captured = seen.get();
        assertNotNull(captured);
        assertEquals(
                "only the two user turns survive schema-only egress",
                2,
                captured.history().size());
        for (NlAskMessage m : captured.history()) {
            assertEquals(NlAskMessage.Role.USER, m.role());
        }
        // The assistant turn's cell-derived figure must never cross to the LLM.
        assertFalse(captured.history().stream().anyMatch(m -> m.content().contains("7,000")));
    }

    @Test
    public void schemaOnlyStripsCurrentQueryFilterMembersButKeepsStructure() {
        AtomicReference<NlAskRequest> seen = new AtomicReference<>();
        NlAskProvider capturing = req -> {
            seen.set(req);
            return NlAskResponse.ok("{\"cube\":{\"cubeName\":\"Sales\"},\"measures\":[]}", "m", 0, 0);
        };
        AiAskService svc = new AiAskService(fixedSchemaService(emptySchema()), capturing);
        svc.setEgressGuard(new AiPolicyGuard(AiPolicy.SCHEMA_ONLY));

        svc.ask(CUBE, "spot the trend", List.of(), null, NlAskRequest.ForceTool.AUTO, currentQueryWithFilterMember());

        String cqJson = seen.get().currentQueryJson();
        assertNotNull("current query still forwarded (structure, not data)", cqJson);
        assertFalse("filter member unique name must be stripped: " + cqJson, cqJson.contains("John Smith"));
        // Structure kept: measure, filter dimension + level refs all survive.
        assertTrue("measure structure retained: " + cqJson, cqJson.contains("Store Sales"));
        assertTrue("filter dimension retained: " + cqJson, cqJson.contains("Customers"));
        assertTrue("filter level retained: " + cqJson, cqJson.contains("[Customers].[Name]"));
    }

    @Test
    public void egressUnwiredFailsClosedAndDropsHistoryAndStripsMembers() {
        // No setEgressGuard() → null guard → fail-closed: assistant turns dropped, members stripped.
        AtomicReference<NlAskRequest> seen = new AtomicReference<>();
        NlAskProvider capturing = req -> {
            seen.set(req);
            return NlAskResponse.ok("{\"cube\":{\"cubeName\":\"Sales\"},\"measures\":[]}", "m", 0, 0);
        };
        AiAskService svc = new AiAskService(fixedSchemaService(emptySchema()), capturing);

        svc.ask(
                CUBE,
                "follow up",
                historyWithAssistantFigure(),
                null,
                NlAskRequest.ForceTool.AUTO,
                currentQueryWithFilterMember());

        NlAskRequest captured = seen.get();
        assertNotNull(captured);
        assertEquals(
                "unwired guard fails closed: only user turns survive",
                2,
                captured.history().size());
        assertFalse(captured.history().stream().anyMatch(m -> m.content().contains("7,000")));
        assertFalse(
                "unwired guard fails closed: members stripped",
                captured.currentQueryJson().contains("John Smith"));
    }

    @Test
    public void aggregatedPassesHistoryAndCurrentQueryThroughUntouched() {
        AtomicReference<NlAskRequest> seen = new AtomicReference<>();
        NlAskProvider capturing = req -> {
            seen.set(req);
            return NlAskResponse.ok("{\"cube\":{\"cubeName\":\"Sales\"},\"measures\":[]}", "m", 0, 0);
        };
        AiAskService svc = new AiAskService(fixedSchemaService(emptySchema()), capturing);
        svc.setEgressGuard(new AiPolicyGuard(AiPolicy.AGGREGATED));

        svc.ask(
                CUBE,
                "follow up",
                historyWithAssistantFigure(),
                null,
                NlAskRequest.ForceTool.AUTO,
                currentQueryWithFilterMember());

        NlAskRequest captured = seen.get();
        assertNotNull(captured);
        assertEquals(
                "aggregated egress keeps all turns including assistant",
                3,
                captured.history().size());
        assertTrue(
                "assistant figure passes through at aggregated",
                captured.history().stream().anyMatch(m -> m.content().contains("7,000")));
        assertTrue(
                "filter member passes through at aggregated",
                captured.currentQueryJson().contains("John Smith"));
    }

    @Test
    public void egressStripDoesNotMutateCallerHistoryOrCurrentQuery() {
        // Copy-not-mutate invariant (#1553): the send-time strip must operate on copies, leaving the
        // caller-owned history list + currentQuery object exactly as they were passed in.
        NlAskProvider capturing =
                req -> NlAskResponse.ok("{\"cube\":{\"cubeName\":\"Sales\"},\"measures\":[]}", "m", 0, 0);
        AiAskService svc = new AiAskService(fixedSchemaService(emptySchema()), capturing);
        svc.setEgressGuard(new AiPolicyGuard(AiPolicy.SCHEMA_ONLY));

        List<NlAskMessage> history = historyWithAssistantFigure();
        AiQueryRequest currentQuery = currentQueryWithFilterMember();

        svc.ask(CUBE, "follow up", history, null, NlAskRequest.ForceTool.AUTO, currentQuery);

        // Original history untouched — assistant turn still present.
        assertEquals("caller history must not be mutated", 3, history.size());
        assertEquals(NlAskMessage.Role.ASSISTANT, history.get(1).role());
        // Original currentQuery untouched — filter member still present.
        assertEquals(1, currentQuery.getFilters().size());
        assertEquals(
                "caller currentQuery members must not be mutated",
                List.of("[Customers].[John Smith]"),
                currentQuery.getFilters().get(0).getMembers());
    }

    @Test
    public void chainedAskWithheldToolTranscriptNeverCarriesResultDigestUnderSchemaOnly() {
        // #1553 toolTranscript confirmation: the server-side loop is the only producer of ToolTurns.
        // Under schema-only egress it stops after building the query — before executing/digesting —
        // so NO ToolTurn carrying a real result digest is ever replayed to the LLM. The withheld
        // path (ToolTurn.resultDigest == null) is the only shape the transcript could take, and here
        // no populated transcript is ever sent at all. RED if the loop leaked a data-bearing turn.
        ScriptedProvider provider =
                new ScriptedProvider(List.of(NlAskResponse.okQuery(fullQueryJson(), "m", 10, 5, "t1")));
        AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), provider);
        svc.setThinQueryService(cannedExecutor(cannedCellDataSet()));
        svc.setEgressGuard(new AiPolicyGuard(AiPolicy.SCHEMA_ONLY));

        svc.askChained(CUBE, "build and report", List.of(), null, NlAskRequest.ForceTool.AUTO, null);

        for (NlAskRequest req : provider.seen()) {
            for (ToolTurn turn : req.toolTranscript()) {
                assertNull(
                        "no tool turn may carry a result digest under schema-only egress: " + turn.resultDigest(),
                        turn.resultDigest());
            }
        }
    }

    /* ---- Task 5: chained-ask wiring (converter + setter-injected ThinQueryService) ---- */

    @Test
    public void converterIsAlwaysNonNull() {
        // Stateless, instantiated directly — no wiring required, unlike thinQueryService().
        AiAskService svc = new AiAskService(fixedSchemaService(emptySchema()), stub(NlAskResponse.ok("{}", "m", 0, 0)));
        assertNotNull(svc.converter());
    }

    @Test
    public void thinQueryServiceIsNullUntilWiredThenReturnsTheSetInstance() {
        AiAskService svc = new AiAskService(fixedSchemaService(emptySchema()), stub(NlAskResponse.ok("{}", "m", 0, 0)));
        assertNull("unwired executor must be null, not silently defaulted", svc.thinQueryService());

        ThinQueryService executor = new ThinQueryService();
        svc.setThinQueryService(executor);

        assertEquals(executor, svc.thinQueryService());
    }

    /* ---- Task 6: askChained — the bounded server-side agentic loop ---- */

    @Test
    public void chainedAskHappyTwoStepFeedsResultForward() {
        ScriptedProvider provider = new ScriptedProvider(List.of(
                NlAskResponse.okQuery(fullQueryJson(), "m", 10, 5, "t1"),
                NlAskResponse.okInsight(insightJson(), "m", 10, 5)));
        AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), provider);
        svc.setThinQueryService(cannedExecutor(cannedCellDataSet()));
        svc.setEgressGuard(new AiPolicyGuard(AiPolicy.AGGREGATED));

        AiAskService.AskChain chain = svc.askChained(
                CUBE, "build the query and report on it", List.of(), null, NlAskRequest.ForceTool.AUTO, null);

        assertEquals(2, chain.steps().size());
        assertEquals(AiAskService.AskOutcome.Kind.QUERY, chain.steps().get(0).kind());
        assertFalse(chain.steps().get(0).degraded());
        assertEquals(AiAskService.AskOutcome.Kind.INSIGHT, chain.steps().get(1).kind());
        assertFalse(chain.steps().get(1).degraded());
        assertFalse(chain.hitStepLimit());
        assertEquals(2, provider.seen().size());

        NlAskRequest secondReq = provider.seen().get(1);
        assertEquals(1, secondReq.toolTranscript().size());
        ToolTurn turn = secondReq.toolTranscript().get(0);
        assertEquals("t1", turn.toolCallId());
        assertEquals("emit_query", turn.toolName());
        assertNotNull(turn.resultDigest());
        assertEquals(turn.resultDigest(), secondReq.cellsetDigest());
    }

    /* ---- saiku#1918 (17d): the chain reports what it actually cost ---- */

    @Test
    public void chainedAskReportsTheTokenUsageOfEveryProviderTurn() {
        // A chain is one HTTP request and N provider round-trips, each re-sending the cube schema.
        // If only the request were counted, the most expensive operation on the surface would look
        // like the cheapest — so the chain has to report the real total for a daily budget to mean
        // anything.
        ScriptedProvider provider = new ScriptedProvider(List.of(
                NlAskResponse.okQuery(fullQueryJson(), "m", 1000, 200, "t1"),
                NlAskResponse.okInsight(insightJson(), "m", 3000, 400)));
        AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), provider);
        svc.setThinQueryService(cannedExecutor(cannedCellDataSet()));
        svc.setEgressGuard(new AiPolicyGuard(AiPolicy.AGGREGATED));

        AiAskService.AskChain chain =
                svc.askChained(CUBE, "build and report", List.of(), null, NlAskRequest.ForceTool.AUTO, null);

        assertEquals(2, chain.providerCalls());
        assertEquals(4000L, chain.inputTokens());
        assertEquals(600L, chain.outputTokens());
        assertEquals(4600L, chain.totalTokens());
    }

    @Test
    public void aDegradedTurnStillReportsItsUsage() {
        // The provider was called and billed even though we could not use the answer. Reporting zero
        // here would make every failure free, which is exactly when an operator least expects it.
        NlAskResponse degraded = NlAskResponse.degraded("upstream exploded", "m");
        ScriptedProvider provider = new ScriptedProvider(List.of(degraded));
        AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), provider);
        svc.setThinQueryService(cannedExecutor(cannedCellDataSet()));
        svc.setEgressGuard(new AiPolicyGuard(AiPolicy.AGGREGATED));

        AiAskService.AskChain chain =
                svc.askChained(CUBE, "build and report", List.of(), null, NlAskRequest.ForceTool.AUTO, null);

        assertEquals(1, chain.providerCalls());
        assertTrue(chain.steps().get(0).degraded());
    }

    @Test
    public void singleTurnOutcomeCarriesTheProvidersTokenUsage() {
        // The sync /ask path charges the same budget, so AskOutcome has to carry usage too.
        ScriptedProvider provider = new ScriptedProvider(List.of(NlAskResponse.okInsight(insightJson(), "m", 120, 45)));
        AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), provider);
        svc.setEgressGuard(new AiPolicyGuard(AiPolicy.AGGREGATED));

        AiAskService.AskOutcome out = svc.ask(CUBE, "spot the trend", List.of());

        assertEquals(120, out.inputTokens());
        assertEquals(45, out.outputTokens());
        assertEquals(165L, out.totalTokens());
    }

    @Test
    public void anOutcomeWithNoReportedUsageReportsZeroRatherThanNegative() {
        // -1 is the "provider didn't report" sentinel. Summing it naively would make totalTokens()
        // negative and read as a credit against the budget.
        AiAskService.AskOutcome out = AiAskService.AskOutcome.degraded("no provider", "m");
        assertEquals(0L, out.totalTokens());
    }

    @Test
    public void chainedAskForcesInsightOnContinuationTurnByDefault() {
        // OPT-1: the continuation (report) turn is asked with forceTool=INSIGHT so the provider
        // drops the ~9k-token emit_query schema it never uses on that turn — the trim is on by
        // default. Turn-1 (empty transcript) must still be asked with the caller's forceTool (AUTO)
        // so it retains full agency to emit_query.
        ScriptedProvider provider = new ScriptedProvider(List.of(
                NlAskResponse.okQuery(fullQueryJson(), "m", 10, 5, "t1"),
                NlAskResponse.okInsight(insightJson(), "m", 10, 5)));
        AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), provider);
        svc.setThinQueryService(cannedExecutor(cannedCellDataSet()));
        svc.setEgressGuard(new AiPolicyGuard(AiPolicy.AGGREGATED));

        AiAskService.AskChain chain = svc.askChained(
                CUBE, "build the query and report on it", List.of(), null, NlAskRequest.ForceTool.AUTO, null);

        assertFalse(chain.hitStepLimit());
        assertEquals(2, provider.seen().size());
        assertEquals(NlAskRequest.ForceTool.AUTO, provider.seen().get(0).forceTool());
        assertEquals(NlAskRequest.ForceTool.INSIGHT, provider.seen().get(1).forceTool());
    }

    @Test
    public void chainedAskToggleOffKeepsFullAgencyOnContinuationTurn() {
        // Toggle off: the continuation turn keeps the caller's forceTool (AUTO here) instead of
        // being forced to INSIGHT — full multi-turn agency preserved (e.g. dashboard builder).
        String savedProp = System.getProperty("saiku.ai.ask.chain.forceReportAfterQuery");
        System.setProperty("saiku.ai.ask.chain.forceReportAfterQuery", "false");
        try {
            ScriptedProvider provider = new ScriptedProvider(List.of(
                    NlAskResponse.okQuery(fullQueryJson(), "m", 10, 5, "t1"),
                    NlAskResponse.okInsight(insightJson(), "m", 10, 5)));
            AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), provider);
            svc.setThinQueryService(cannedExecutor(cannedCellDataSet()));
            svc.setEgressGuard(new AiPolicyGuard(AiPolicy.AGGREGATED));

            AiAskService.AskChain chain = svc.askChained(
                    CUBE, "build the query and report on it", List.of(), null, NlAskRequest.ForceTool.AUTO, null);

            assertFalse(chain.hitStepLimit());
            assertEquals(2, provider.seen().size());
            assertEquals(NlAskRequest.ForceTool.AUTO, provider.seen().get(0).forceTool());
            assertEquals(
                    "toggle off must NOT force INSIGHT — caller's forceTool (AUTO) is preserved",
                    NlAskRequest.ForceTool.AUTO,
                    provider.seen().get(1).forceTool());
        } finally {
            if (savedProp == null) {
                System.clearProperty("saiku.ai.ask.chain.forceReportAfterQuery");
            } else {
                System.setProperty("saiku.ai.ask.chain.forceReportAfterQuery", savedProp);
            }
        }
    }

    @Test
    public void chainedAskAllowsBuildAndReportWithNoCellsetOnScreen() {
        // Empty-screen build+report is allowed for chaining — deliberate contrast with the
        // EMAIL_DRAFT no-data refusal (design §5).
        ScriptedProvider provider = new ScriptedProvider(List.of(
                NlAskResponse.okQuery(fullQueryJson(), "m", 10, 5, "t1"),
                NlAskResponse.okInsight(insightJson(), "m", 10, 5)));
        AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), provider);
        svc.setThinQueryService(cannedExecutor(cannedCellDataSet()));
        svc.setEgressGuard(new AiPolicyGuard(AiPolicy.AGGREGATED));

        AiAskService.AskChain chain = svc.askChained(
                CUBE, "build a query and report on it", List.of(), null, NlAskRequest.ForceTool.AUTO, null);

        assertEquals(2, chain.steps().size());
        assertEquals(AiAskService.AskOutcome.Kind.QUERY, chain.steps().get(0).kind());
        assertEquals(AiAskService.AskOutcome.Kind.INSIGHT, chain.steps().get(1).kind());
        assertFalse(chain.hitStepLimit());

        NlAskRequest secondReq = provider.seen().get(1);
        assertNotNull(
                "the executed result must be fed forward even though no digest was on screen",
                secondReq.cellsetDigest());
    }

    @Test
    public void chainedAskStopsHonestlyUnderSchemaOnlyEgress() {
        ScriptedProvider provider =
                new ScriptedProvider(List.of(NlAskResponse.okQuery(fullQueryJson(), "m", 10, 5, "t1")));
        AtomicInteger execCount = new AtomicInteger();
        AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), provider);
        svc.setThinQueryService(countingExecutor(cannedCellDataSet(), execCount));
        svc.setEgressGuard(new AiPolicyGuard(AiPolicy.SCHEMA_ONLY));

        AiAskService.AskChain chain =
                svc.askChained(CUBE, "show sales", List.of(), null, NlAskRequest.ForceTool.AUTO, null);

        assertEquals(2, chain.steps().size());
        assertEquals(AiAskService.AskOutcome.Kind.QUERY, chain.steps().get(0).kind());
        assertTrue(chain.steps().get(1).degraded());
        assertTrue(chain.steps().get(1).reason().contains("Enable aggregated AI egress"));
        assertFalse(chain.hitStepLimit());
        assertEquals(
                "loop must stop before a 2nd provider call", 1, provider.seen().size());
        // SEC fix: execution is gated on egress BEFORE it runs — schema-only must never execute
        // the Mondrian query at all (previously executed once and discarded the result).
        assertEquals("schema-only must never execute the query — gate before execute, not after", 0, execCount.get());
    }

    @Test
    public void chainedAskMasksSubKRowsBeforeFeedingResultBack() {
        // SEC — k-anonymity bypass regression guard: the executed CellDataSet carries a sub-k row
        // (count 3 < default k=5); the fix must mask it before CellsetDigestBuilder.digest turns it
        // into the prompt text the second provider turn receives.
        ScriptedProvider provider = new ScriptedProvider(List.of(
                NlAskResponse.okQuery(fullQueryJson(), "m", 10, 5, "t1"),
                NlAskResponse.okInsight(insightJson(), "m", 10, 5)));
        AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), provider);
        svc.setThinQueryService(cannedExecutor(subKCellDataSet()));
        svc.setEgressGuard(new AiPolicyGuard(AiPolicy.AGGREGATED));
        svc.setKAnonymityFilter(new KAnonymityFilter(5, null));

        AiAskService.AskChain chain = svc.askChained(
                CUBE, "build the query and report on it", List.of(), null, NlAskRequest.ForceTool.AUTO, null);

        assertEquals(2, chain.steps().size());
        assertFalse(chain.steps().get(0).degraded());
        assertFalse(chain.steps().get(1).degraded());

        NlAskRequest secondReq = provider.seen().get(1);
        ToolTurn turn = secondReq.toolTranscript().get(0);
        assertNotNull(turn.resultDigest());
        assertTrue(
                "masked digest must carry the mask token: " + turn.resultDigest(),
                turn.resultDigest().contains("—"));
        assertFalse(
                "the sub-k row's real measure value must never reach the digest: " + turn.resultDigest(),
                turn.resultDigest().contains("987654"));
        assertEquals(turn.resultDigest(), secondReq.cellsetDigest());
    }

    @Test
    public void chainedAskHitsStepCapWhenAlwaysBuildingQueries() {
        // OPT-1 interaction: with the default trim ON, continuation turns are asked with
        // forceTool=INSIGHT. This test's ScriptedProvider ignores the incoming request entirely and
        // always replies okQuery ("always building queries"), so the loop still sees QUERY every
        // turn and counts to the cap exactly as before — a real provider would honor forceTool and
        // return an insight instead. No toggle-off needed here: the test exercises the pure
        // step-cap mechanic, which this stub's behavior doesn't depend on forceTool for.
        String savedProp = System.getProperty("saiku.ai.ask.max-steps");
        System.setProperty("saiku.ai.ask.max-steps", "3");
        try {
            ScriptedProvider provider = new ScriptedProvider(NlAskResponse.okQuery(fullQueryJson(), "m", 1, 1, "t1"));
            AtomicInteger execCount = new AtomicInteger();
            AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), provider);
            svc.setThinQueryService(countingExecutor(cannedCellDataSet(), execCount));
            svc.setEgressGuard(new AiPolicyGuard(AiPolicy.AGGREGATED));

            AiAskService.AskChain chain =
                    svc.askChained(CUBE, "keep querying", List.of(), null, NlAskRequest.ForceTool.AUTO, null);

            assertTrue(chain.hitStepLimit());
            for (AiAskService.AskOutcome step : chain.steps()) {
                assertEquals(AiAskService.AskOutcome.Kind.QUERY, step.kind());
            }
            assertEquals(chain.steps().size() - 1, execCount.get());
        } finally {
            if (savedProp == null) {
                System.clearProperty("saiku.ai.ask.max-steps");
            } else {
                System.setProperty("saiku.ai.ask.max-steps", savedProp);
            }
        }
    }

    @Test
    public void chainedAskDegradesWhenQueryExecutionThrows() {
        ScriptedProvider provider = new ScriptedProvider(NlAskResponse.okQuery(fullQueryJson(), "m", 1, 1, "t1"));
        AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), provider);
        svc.setThinQueryService(throwingExecutor());
        svc.setEgressGuard(new AiPolicyGuard(AiPolicy.AGGREGATED));

        AiAskService.AskChain chain =
                svc.askChained(CUBE, "show sales", List.of(), null, NlAskRequest.ForceTool.AUTO, null);

        assertEquals(2, chain.steps().size());
        assertEquals(AiAskService.AskOutcome.Kind.QUERY, chain.steps().get(0).kind());
        assertTrue(chain.steps().get(1).degraded());
        assertTrue(chain.steps().get(1).reason().contains("failed to execute the built query"));
        assertFalse(chain.hitStepLimit());
    }

    @Test
    public void chainedAskDegradesWithoutExecutorAndNeverCallsProvider() {
        AtomicInteger callCount = new AtomicInteger();
        NlAskProvider provider = req -> {
            callCount.incrementAndGet();
            return NlAskResponse.okQuery(fullQueryJson(), "m", 1, 1, "t1");
        };
        AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), provider);
        // No setThinQueryService() call — chaining needs the executor.

        AiAskService.AskChain chain =
                svc.askChained(CUBE, "show sales", List.of(), null, NlAskRequest.ForceTool.AUTO, null);

        assertEquals(1, chain.steps().size());
        assertTrue(chain.steps().get(0).degraded());
        assertTrue(chain.steps().get(0).reason().contains("server-side query execution is not available"));
        assertFalse(chain.hitStepLimit());
        assertEquals(0, callCount.get());
    }

    @Test
    public void chainedAskDegradesWhenProviderDegradesFirstTurn() {
        ScriptedProvider provider = new ScriptedProvider(NlAskResponse.degraded("not configured"));
        AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), provider);
        svc.setThinQueryService(new ThinQueryService());

        AiAskService.AskChain chain =
                svc.askChained(CUBE, "show sales", List.of(), null, NlAskRequest.ForceTool.AUTO, null);

        assertEquals(1, chain.steps().size());
        assertTrue(chain.steps().get(0).degraded());
        assertEquals("not configured", chain.steps().get(0).reason());
        assertFalse(chain.hitStepLimit());
    }

    /* ---- saiku#1425: outbound MCP tool calls inside the chained-ask loop ---- */

    @Test
    public void mcpToolCallIsDispatchedFedBackAndNeverTouchesCellsetDigest() throws Exception {
        // saiku#2585: this test pins the DISPATCH mechanics (execute → feed back → continue), which
        // since #2585 are the PRE-TRUSTED path — a non-pre-trusted server's model-chosen call parks
        // for user confirmation instead (see the #2585 tests below).
        McpOutboundToolCatalog catalog = catalogWithOneServer(
                true,
                Set.of("lookup_ticket"),
                "{\"name\":\"lookup_ticket\",\"description\":\"Look up a support ticket\","
                        + "\"inputSchema\":{\"type\":\"object\"}}",
                "Ticket 123: open, priority high");
        {
            String qualifiedName = catalog.tools().get(0).qualifiedName();

            ScriptedProvider provider = new ScriptedProvider(List.of(
                    NlAskResponse.okMcpTool(qualifiedName, "{\"id\":\"123\"}", "m", 10, 5, "call1"),
                    NlAskResponse.okInsight(insightJson(), "m", 10, 5)));
            AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), provider);
            svc.setThinQueryService(cannedExecutor(cannedCellDataSet()));
            svc.setEgressGuard(new AiPolicyGuard(AiPolicy.AGGREGATED));
            svc.setMcpOutbound(catalog);

            AiAskService.AskChain chain = svc.askChained(
                    CUBE, "look up ticket 123 then summarise", List.of(), null, NlAskRequest.ForceTool.AUTO, null);

            assertEquals(2, chain.steps().size());
            assertFalse(chain.hitStepLimit());

            AiAskService.AskOutcome mcpStep = chain.steps().get(0);
            assertEquals(AiAskService.AskOutcome.Kind.MCP_TOOL_CALL, mcpStep.kind());
            assertFalse(mcpStep.degraded());
            assertNotNull(mcpStep.mcpToolCall());
            assertEquals(qualifiedName, mcpStep.mcpToolCall().qualifiedName());
            assertFalse(mcpStep.mcpToolCall().error());
            assertEquals(
                    "Ticket 123: open, priority high", mcpStep.mcpToolCall().resultDigest());

            assertEquals(
                    AiAskService.AskOutcome.Kind.INSIGHT, chain.steps().get(1).kind());

            // The tool result rode the transcript back to the model...
            assertEquals(2, provider.seen().size());
            NlAskRequest secondReq = provider.seen().get(1);
            assertEquals(1, secondReq.toolTranscript().size());
            ToolTurn turn = secondReq.toolTranscript().get(0);
            assertEquals("call1", turn.toolCallId());
            assertEquals(qualifiedName, turn.toolName());
            assertEquals("Ticket 123: open, priority high", turn.resultDigest());
            // ...but NEVER as the cellset digest — that channel is reserved for executed cube
            // queries (unlocks emit_insight over the GRID, which an external tool result is not).
            assertNull("an mcp tool result must not masquerade as a cellset digest", secondReq.cellsetDigest());
        }
    }

    @Test
    public void mcpToolCallForStaleOrUnknownNameFeedsErrorBackAndContinuesTheChain() throws Exception {
        // Bind then immediately stop a server to get a URL nothing is listening on.
        HttpServer deadServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int deadPort = deadServer.getAddress().getPort();
        deadServer.start();
        deadServer.stop(0);

        Path root = Files.createTempDirectory("mcp-servers-test");
        McpOutboundServerRegistry registry = new McpOutboundServerRegistry(root, HERMETIC_RESOLVER);
        registry.save(new McpOutboundServer(
                "dead",
                "Dead server",
                "http://127.0.0.1:" + deadPort + "/mcp",
                null,
                null,
                Set.of("lookup_ticket"),
                "dead.json"));
        McpOutboundToolCatalog catalog =
                new McpOutboundToolCatalog(registry, new org.saiku.service.mcp.outbound.McpOutboundClient());

        // Discovery itself fails (nothing listening) — the catalogue is empty, so in real use the
        // model would never even be offered an mcp__ tool this turn. Script the provider to call
        // one anyway (a stale/hallucinated tool name) to exercise AiAskService#dispatchMcpTool's
        // "unknown tool" path — McpOutboundToolCatalog#callTool re-validates against the live
        // (still-empty) catalogue and fails cleanly rather than attempting a network call.
        assertTrue(
                "dead server must contribute nothing to discovery",
                catalog.tools().isEmpty());

        ScriptedProvider provider = new ScriptedProvider(List.of(
                NlAskResponse.okMcpTool("mcp__dead__lookup_ticket", "{}", "m", 10, 5, "call1"),
                NlAskResponse.okInsight(insightJson(), "m", 10, 5)));
        AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), provider);
        svc.setThinQueryService(cannedExecutor(cannedCellDataSet()));
        svc.setEgressGuard(new AiPolicyGuard(AiPolicy.AGGREGATED));
        svc.setMcpOutbound(catalog);

        AiAskService.AskChain chain =
                svc.askChained(CUBE, "look up ticket 123", List.of(), null, NlAskRequest.ForceTool.AUTO, null);

        assertEquals(2, chain.steps().size());
        assertFalse("an unreachable tool must not abort the chain", chain.hitStepLimit());
        AiAskService.AskOutcome mcpStep = chain.steps().get(0);
        assertEquals(AiAskService.AskOutcome.Kind.MCP_TOOL_CALL, mcpStep.kind());
        assertTrue(mcpStep.mcpToolCall().error());
        assertNotNull(mcpStep.mcpToolCall().resultDigest());
        // The loop must still continue to the report turn with an honest error digest, not stall.
        assertEquals(AiAskService.AskOutcome.Kind.INSIGHT, chain.steps().get(1).kind());
    }

    /* ------------- saiku#2585: model-chosen calls wait for a human ------------- */

    @Test
    public void mcpChosenCallWaitsForApprovalAndApproveExecutesThenResumesTheChain() throws Exception {
        McpOutboundToolCatalog catalog = catalogWithOneServer(
                Set.of("lookup_ticket"),
                "{\"name\":\"lookup_ticket\",\"description\":\"Look up a support ticket\","
                        + "\"inputSchema\":{\"type\":\"object\"}}",
                "Ticket 123: open, priority high");
        AiAuditLog audit =
                new AiAuditLog(Files.createTempDirectory("ask-audit-").resolve("ai-audit.jsonl"), true);
        ScriptedProvider provider = new ScriptedProvider(List.of(
                NlAskResponse.okMcpTool("mcp__fake__lookup_ticket", "{\"id\":\"123\"}", "m", 10, 5, "call1"),
                NlAskResponse.okInsight(insightJson(), "m", 10, 5)));
        AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), provider);
        svc.setThinQueryService(cannedExecutor(cannedCellDataSet()));
        svc.setEgressGuard(new AiPolicyGuard(AiPolicy.AGGREGATED));
        svc.setMcpOutbound(catalog);
        svc.setAuditLog(audit);

        AiAskService.AskChain paused =
                svc.askChained(CUBE, "look up ticket 123", List.of(), null, NlAskRequest.ForceTool.AUTO, null);

        // The chain pauses: exactly one pending step, naming tool + server + arguments + step.
        assertEquals(1, paused.steps().size());
        AiAskService.AskOutcome pendingStep = paused.steps().get(0);
        assertEquals(AiAskService.AskOutcome.Kind.MCP_TOOL_PENDING, pendingStep.kind());
        assertFalse(pendingStep.degraded());
        assertNotNull(pendingStep.pendingMcpTool());
        assertEquals("mcp__fake__lookup_ticket", pendingStep.pendingMcpTool().qualifiedName());
        assertEquals("fake", pendingStep.pendingMcpTool().serverId());
        assertEquals("lookup_ticket", pendingStep.pendingMcpTool().toolName());
        assertEquals("{\"id\":\"123\"}", pendingStep.pendingMcpTool().argumentsJson());
        assertEquals(0, pendingStep.pendingMcpTool().step());
        // The model was consulted ONCE — the call did not fire, and the chain did not continue.
        assertEquals(1, provider.seen().size());

        AiAskService.AskChain resumed =
                svc.approveMcpToolCall(pendingStep.pendingMcpTool().pendingId());

        // Approve executes the call and resumes: pending → executed call → report. The scripted
        // tools/call response is consumed HERE — if the ask had dispatched early, this continuation
        // could not produce the expected result text.
        assertEquals(3, resumed.steps().size());
        assertEquals(
                AiAskService.AskOutcome.Kind.MCP_TOOL_PENDING,
                resumed.steps().get(0).kind());
        AiAskService.AskOutcome callStep = resumed.steps().get(1);
        assertEquals(AiAskService.AskOutcome.Kind.MCP_TOOL_CALL, callStep.kind());
        assertFalse(callStep.mcpToolCall().error());
        assertEquals("Ticket 123: open, priority high", callStep.mcpToolCall().resultDigest());
        assertEquals(
                AiAskService.AskOutcome.Kind.INSIGHT, resumed.steps().get(2).kind());
        // The continuation consulted the model again, with the tool result on the transcript.
        assertEquals(2, provider.seen().size());
        assertEquals(1, provider.seen().get(1).toolTranscript().size());
        assertEquals(
                "Ticket 123: open, priority high",
                provider.seen().get(1).toolTranscript().get(0).resultDigest());

        // One audit entry for the approved call: modelChosen, tool, server, chain step, outcome.
        List<AiAuditEntry> entries = audit.recent(10, 0, null, null);
        assertEquals(1, entries.size());
        AiAuditEntry e = entries.get(0);
        assertEquals(Boolean.TRUE, e.modelChosen);
        assertEquals(AiAuditEntry.APPROVAL_APPROVED, e.approval);
        assertEquals("mcp__fake__lookup_ticket", e.tool);
        assertEquals("fake", e.mcpServer);
        assertEquals(Integer.valueOf(0), e.chainStep);
        assertEquals(AiAuditEntry.OUTCOME_SUCCESS, e.outcome);
        assertEquals(AiAuditEntry.DECISION_ALLOW, e.policyDecision);
    }

    @Test
    public void mcpChosenCallDeclinedIsNeverExecutedAndCannotBeApprovedAfterwards() throws Exception {
        McpOutboundToolCatalog catalog = catalogWithOneServer(
                Set.of("lookup_ticket"),
                "{\"name\":\"lookup_ticket\",\"description\":\"Look up a support ticket\","
                        + "\"inputSchema\":{\"type\":\"object\"}}",
                "Ticket 123: open, priority high");
        AiAuditLog audit =
                new AiAuditLog(Files.createTempDirectory("ask-audit-").resolve("ai-audit.jsonl"), true);
        ScriptedProvider provider = new ScriptedProvider(List.of(
                NlAskResponse.okMcpTool("mcp__fake__lookup_ticket", "{\"id\":\"123\"}", "m", 10, 5, "call1"),
                NlAskResponse.okInsight(insightJson(), "m", 10, 5)));
        AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), provider);
        svc.setThinQueryService(cannedExecutor(cannedCellDataSet()));
        svc.setEgressGuard(new AiPolicyGuard(AiPolicy.AGGREGATED));
        svc.setMcpOutbound(catalog);
        svc.setAuditLog(audit);

        AiAskService.AskChain paused =
                svc.askChained(CUBE, "look up ticket 123", List.of(), null, NlAskRequest.ForceTool.AUTO, null);
        assertEquals(1, paused.steps().size());
        String pendingId = paused.steps().get(0).pendingMcpTool().pendingId();

        AiAskService.AskChain declined = svc.declineMcpToolCall(pendingId);

        // The call never left: the chain ends with an honest declined terminal step and the model
        // was never re-consulted.
        assertEquals(2, declined.steps().size());
        assertTrue(declined.steps().get(1).degraded());
        assertTrue(declined.steps().get(1).reason().contains("declined"));
        assertEquals(1, provider.seen().size());

        // Decline is final — approving the same id afterwards sends nothing.
        AiAskService.AskChain after = svc.approveMcpToolCall(pendingId);
        assertEquals(1, after.steps().size());
        assertTrue(after.steps().get(0).degraded());
        assertEquals(1, provider.seen().size());

        List<AiAuditEntry> entries = audit.recent(10, 0, null, null);
        assertEquals("one entry: the decline (never the non-existent execution)", 1, entries.size());
        AiAuditEntry e = entries.get(0);
        assertEquals(Boolean.TRUE, e.modelChosen);
        assertEquals(AiAuditEntry.APPROVAL_DECLINED, e.approval);
        assertEquals(AiAuditEntry.OUTCOME_DENIED, e.outcome);
        assertEquals(AiAuditEntry.DECISION_DENY, e.policyDecision);
        assertEquals("fake", e.mcpServer);
        assertEquals(Integer.valueOf(0), e.chainStep);
    }

    /** Runs {@code body} with {@code user} as the authenticated principal, then clears it. */
    private static <T> T asUser(String user, java.util.concurrent.Callable<T> body) throws Exception {
        org.springframework.security.core.context.SecurityContextHolder.getContext()
                .setAuthentication(new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                        user, "n/a", List.of()));
        try {
            return body.call();
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }

    /** A service whose chain parks one model-chosen call to {@code mcp__fake__lookup_ticket}. */
    private AiAskService serviceThatParksOneCall(ScriptedProvider provider) throws Exception {
        McpOutboundToolCatalog catalog = catalogWithOneServer(
                Set.of("lookup_ticket"),
                "{\"name\":\"lookup_ticket\",\"description\":\"Look up a support ticket\","
                        + "\"inputSchema\":{\"type\":\"object\"}}",
                "Ticket 123: open, priority high");
        AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), provider);
        svc.setThinQueryService(cannedExecutor(cannedCellDataSet()));
        svc.setEgressGuard(new AiPolicyGuard(AiPolicy.AGGREGATED));
        svc.setMcpOutbound(catalog);
        return svc;
    }

    private static ScriptedProvider parkThenReportProvider() {
        return new ScriptedProvider(List.of(
                NlAskResponse.okMcpTool("mcp__fake__lookup_ticket", "{\"id\":\"123\"}", "m", 10, 5, "call1"),
                NlAskResponse.okInsight(insightJson(), "m", 10, 5)));
    }

    @Test
    public void mcpPendingCallApprovedByAnotherUserAnswersUnknownAndSendsNothing() throws Exception {
        ScriptedProvider provider = parkThenReportProvider();
        AiAskService svc = serviceThatParksOneCall(provider);
        String pendingId = asUser(
                        "alice",
                        () -> svc.askChained(
                                CUBE, "look up ticket 123", List.of(), null, NlAskRequest.ForceTool.AUTO, null))
                .steps()
                .get(0)
                .pendingMcpTool()
                .pendingId();

        AiAskService.AskChain bobs = asUser("bob", () -> svc.approveMcpToolCall(pendingId));
        AiAskService.AskChain missing = asUser("bob", () -> svc.approveMcpToolCall("no-such-id"));

        assertEquals(1, bobs.steps().size());
        assertTrue(bobs.steps().get(0).degraded());
        assertEquals(
                "another user's id must answer exactly like a missing one",
                missing.steps().get(0).reason(),
                bobs.steps().get(0).reason());
        assertEquals(
                "nothing was sent and the chain did not resume",
                1,
                provider.seen().size());
    }

    @Test
    public void mcpPendingCallDeclinedByAnotherUserStaysParkedSoTheOwnerCanApprove() throws Exception {
        ScriptedProvider provider = parkThenReportProvider();
        AiAskService svc = serviceThatParksOneCall(provider);
        String pendingId = asUser(
                        "alice",
                        () -> svc.askChained(
                                CUBE, "look up ticket 123", List.of(), null, NlAskRequest.ForceTool.AUTO, null))
                .steps()
                .get(0)
                .pendingMcpTool()
                .pendingId();

        AiAskService.AskChain bobs = asUser("bob", () -> svc.declineMcpToolCall(pendingId));
        assertEquals(1, bobs.steps().size());
        assertTrue(bobs.steps().get(0).degraded());
        assertFalse(
                "bob's decline must not take effect",
                bobs.steps().get(0).reason().contains("declined"));

        AiAskService.AskChain alices = asUser("alice", () -> svc.approveMcpToolCall(pendingId));
        assertEquals(
                "the owner's approval still runs: pending, call, report",
                3,
                alices.steps().size());
        assertEquals(
                AiAskService.AskOutcome.Kind.MCP_TOOL_CALL,
                alices.steps().get(1).kind());
        assertEquals(AiAskService.AskOutcome.Kind.INSIGHT, alices.steps().get(2).kind());
    }

    @Test
    public void mcpChosenCallToPreTrustedServerExecutesImmediatelyWithoutConfirmation() throws Exception {
        McpOutboundToolCatalog catalog = catalogWithOneServer(
                true,
                Set.of("lookup_ticket"),
                "{\"name\":\"lookup_ticket\",\"description\":\"Look up a support ticket\","
                        + "\"inputSchema\":{\"type\":\"object\"}}",
                "Ticket 123: open, priority high");
        AiAuditLog audit =
                new AiAuditLog(Files.createTempDirectory("ask-audit-").resolve("ai-audit.jsonl"), true);
        ScriptedProvider provider = new ScriptedProvider(List.of(
                NlAskResponse.okMcpTool("mcp__fake__lookup_ticket", "{\"id\":\"123\"}", "m", 10, 5, "call1"),
                NlAskResponse.okInsight(insightJson(), "m", 10, 5)));
        AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), provider);
        svc.setThinQueryService(cannedExecutor(cannedCellDataSet()));
        svc.setEgressGuard(new AiPolicyGuard(AiPolicy.AGGREGATED));
        svc.setMcpOutbound(catalog);
        svc.setAuditLog(audit);

        AiAskService.AskChain chain =
                svc.askChained(CUBE, "look up ticket 123", List.of(), null, NlAskRequest.ForceTool.AUTO, null);

        // Pre-trusted escape hatch: the call executes inside the single ask, no pending state.
        assertEquals(2, chain.steps().size());
        assertEquals(
                AiAskService.AskOutcome.Kind.MCP_TOOL_CALL, chain.steps().get(0).kind());
        assertEquals(
                "Ticket 123: open, priority high",
                chain.steps().get(0).mcpToolCall().resultDigest());
        assertEquals(AiAskService.AskOutcome.Kind.INSIGHT, chain.steps().get(1).kind());
        assertEquals(2, provider.seen().size());

        List<AiAuditEntry> entries = audit.recent(10, 0, null, null);
        assertEquals(1, entries.size());
        AiAuditEntry e = entries.get(0);
        assertEquals(Boolean.TRUE, e.modelChosen);
        assertEquals(AiAuditEntry.APPROVAL_PRE_TRUSTED, e.approval);
        assertEquals(AiAuditEntry.OUTCOME_SUCCESS, e.outcome);
        assertEquals("fake", e.mcpServer);
        assertEquals(Integer.valueOf(0), e.chainStep);
    }

    @Test
    public void approveOrDeclineUnknownPendingIdSendsNothing() {
        ScriptedProvider provider = new ScriptedProvider(List.of());
        AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), provider);

        AiAskService.AskChain approved = svc.approveMcpToolCall("no-such-id");
        assertEquals(1, approved.steps().size());
        assertTrue(approved.steps().get(0).degraded());

        AiAskService.AskChain declined = svc.declineMcpToolCall("no-such-id");
        assertEquals(1, declined.steps().size());
        assertTrue(declined.steps().get(0).degraded());

        assertEquals(
                "no provider call was made for an unknown pending id",
                0,
                provider.seen().size());
    }

    /** Starts a minimal in-process fake MCP server implementing {@code initialize} / {@code
     *  tools/list} (advertising exactly one tool, {@code toolJson}) / {@code tools/call} (always
     *  returning {@code callResultText} as a single text content block). Caller stops it. */
    private static HttpServer startFakeMcpServer(String toolJson, String callResultText) throws IOException {
        ObjectMapper mapper = new ObjectMapper();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode req = mapper.readTree(body);
            String method = req.path("method").asText();
            String id = req.path("id").asText();
            String respBody;
            if ("initialize".equals(method)) {
                respBody = "{\"jsonrpc\":\"2.0\",\"id\":\"" + id + "\",\"result\":{"
                        + "\"protocolVersion\":\"2025-03-26\",\"capabilities\":{\"tools\":{}},"
                        + "\"serverInfo\":{\"name\":\"fake\",\"version\":\"1\"}}}";
            } else if ("tools/list".equals(method)) {
                respBody = "{\"jsonrpc\":\"2.0\",\"id\":\"" + id + "\",\"result\":{\"tools\":[" + toolJson + "]}}";
            } else if ("tools/call".equals(method)) {
                respBody = "{\"jsonrpc\":\"2.0\",\"id\":\"" + id + "\",\"result\":{\"content\":["
                        + "{\"type\":\"text\",\"text\":\"" + callResultText + "\"}]}}";
            } else {
                respBody = "{\"jsonrpc\":\"2.0\",\"id\":\"" + id
                        + "\",\"error\":{\"code\":-32601,\"message\":\"unknown\"}}";
            }
            byte[] out = respBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("content-type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        server.start();
        return server;
    }

    /** saiku#2542: registrations are now https/SSRF-gated, so the catalogue fixture registers a
     *  syntactically-valid https URL (resolved hermetically to a public address) and drives the
     *  discovery/call round-trips through a scripted {@code HttpClient} instead of a live socket. */
    private static McpOutboundToolCatalog catalogWithOneServer(
            Set<String> enabledTools, String toolJson, String callResultText) throws Exception {
        return catalogWithOneServer(false, enabledTools, toolJson, callResultText);
    }

    /** saiku#2585 variant: optionally registers the server {@code preTrusted}. */
    private static McpOutboundToolCatalog catalogWithOneServer(
            boolean preTrusted, Set<String> enabledTools, String toolJson, String callResultText) throws Exception {
        Path root = Files.createTempDirectory("mcp-servers-test");
        McpOutboundServerRegistry registry = new McpOutboundServerRegistry(root, HERMETIC_RESOLVER);
        registry.save(new McpOutboundServer(
                "fake",
                "Fake MCP server",
                "https://fake-mcp.test/mcp",
                null,
                null,
                enabledTools,
                preTrusted,
                "fake.json"));
        String init = "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{"
                + "\"protocolVersion\":\"2025-03-26\",\"capabilities\":{\"tools\":{}},"
                + "\"serverInfo\":{\"name\":\"fake\",\"version\":\"1\"}}}";
        ScriptedHttpClient http = ScriptedHttpClient.of(
                ScriptedHttpClient.Resp.ok(init).withHeader("Mcp-Session-Id", "sess-1"),
                ScriptedHttpClient.Resp.ok(
                        "{\"jsonrpc\":\"2.0\",\"id\":\"2\",\"result\":{\"tools\":[" + toolJson + "]}}"),
                ScriptedHttpClient.Resp.ok(init).withHeader("Mcp-Session-Id", "sess-1"),
                ScriptedHttpClient.Resp.ok("{\"jsonrpc\":\"2.0\",\"id\":\"3\",\"result\":{\"content\":["
                        + "{\"type\":\"text\",\"text\":\"" + callResultText + "\"}]}}"));
        return new McpOutboundToolCatalog(
                registry,
                new org.saiku.service.mcp.outbound.McpOutboundClient(
                        http, java.time.Duration.ofSeconds(5), HERMETIC_RESOLVER));
    }

    /** Hermetic resolver: every host resolves to a public address — no live DNS in tests. */
    private static final WebhookUrlValidator.HostResolver HERMETIC_RESOLVER = host -> {
        try {
            return new java.net.InetAddress[] {
                java.net.InetAddress.getByAddress(new byte[] {93, (byte) 184, (byte) 216, 34})
            };
        } catch (java.net.UnknownHostException e) {
            throw new IllegalStateException(e);
        }
    };

    /* ---- OPT-3: bounded rate-limit paced retry in askChained ---- */

    @Test
    public void chainedAskRecoversAfterOneRateLimit() {
        // turn-1 -> okQuery (executes) -> turn-2 first attempt -> rateLimited(8000) -> (wait, retry)
        // -> turn-2 second attempt -> okInsight. Recovered, not degraded.
        ScriptedProvider provider = new ScriptedProvider(List.of(
                NlAskResponse.okQuery(fullQueryJson(), "m", 10, 5, "t1"),
                NlAskResponse.rateLimited("HTTP 429: rate limited", "m", 8000),
                NlAskResponse.okInsight(insightJson(), "m", 10, 5)));
        AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), provider);
        svc.setThinQueryService(cannedExecutor(cannedCellDataSet()));
        svc.setEgressGuard(new AiPolicyGuard(AiPolicy.AGGREGATED));
        List<Long> recorded = new ArrayList<>();
        svc.setSleeper(recorded::add);

        AiAskService.AskChain chain = svc.askChained(
                CUBE, "build the query and report on it", List.of(), null, NlAskRequest.ForceTool.AUTO, null);

        assertEquals(List.of(8000L), recorded);
        assertEquals(2, chain.steps().size());
        assertEquals(AiAskService.AskOutcome.Kind.QUERY, chain.steps().get(0).kind());
        assertFalse(chain.steps().get(0).degraded());
        assertEquals(AiAskService.AskOutcome.Kind.INSIGHT, chain.steps().get(1).kind());
        assertFalse(chain.steps().get(1).degraded());
        assertEquals(3, provider.seen().size());
    }

    @Test
    public void chainedAskUnknownRateLimitHintUsesDefaultWait() {
        ScriptedProvider provider = new ScriptedProvider(List.of(
                NlAskResponse.okQuery(fullQueryJson(), "m", 10, 5, "t1"),
                NlAskResponse.rateLimited("HTTP 429: rate limited", "m", 0),
                NlAskResponse.okInsight(insightJson(), "m", 10, 5)));
        AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), provider);
        svc.setThinQueryService(cannedExecutor(cannedCellDataSet()));
        svc.setEgressGuard(new AiPolicyGuard(AiPolicy.AGGREGATED));
        List<Long> recorded = new ArrayList<>();
        svc.setSleeper(recorded::add);

        svc.askChained(CUBE, "build the query and report on it", List.of(), null, NlAskRequest.ForceTool.AUTO, null);

        assertEquals(List.of(5000L), recorded);
    }

    @Test
    public void chainedAskCapsExcessiveRateLimitWait() {
        ScriptedProvider provider = new ScriptedProvider(List.of(
                NlAskResponse.okQuery(fullQueryJson(), "m", 10, 5, "t1"),
                NlAskResponse.rateLimited("HTTP 429: rate limited", "m", 999999),
                NlAskResponse.okInsight(insightJson(), "m", 10, 5)));
        AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), provider);
        svc.setThinQueryService(cannedExecutor(cannedCellDataSet()));
        svc.setEgressGuard(new AiPolicyGuard(AiPolicy.AGGREGATED));
        List<Long> recorded = new ArrayList<>();
        svc.setSleeper(recorded::add);

        svc.askChained(CUBE, "build the query and report on it", List.of(), null, NlAskRequest.ForceTool.AUTO, null);

        assertEquals(List.of(20000L), recorded);
    }

    @Test
    public void chainedAskExhaustsRateLimitRetriesThenDegrades() {
        String savedProp = System.getProperty("saiku.ai.ask.chain.rateLimitRetries");
        System.setProperty("saiku.ai.ask.chain.rateLimitRetries", "1");
        try {
            ScriptedProvider provider = new ScriptedProvider(List.of(
                    NlAskResponse.okQuery(fullQueryJson(), "m", 10, 5, "t1"),
                    NlAskResponse.rateLimited("HTTP 429: rate limited", "m", 1000),
                    NlAskResponse.rateLimited("HTTP 429: rate limited", "m", 1000)));
            AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), provider);
            svc.setThinQueryService(cannedExecutor(cannedCellDataSet()));
            svc.setEgressGuard(new AiPolicyGuard(AiPolicy.AGGREGATED));
            List<Long> recorded = new ArrayList<>();
            svc.setSleeper(recorded::add);

            AiAskService.AskChain chain = svc.askChained(
                    CUBE, "build the query and report on it", List.of(), null, NlAskRequest.ForceTool.AUTO, null);

            assertEquals(1, recorded.size());
            assertEquals(2, chain.steps().size());
            assertEquals(
                    AiAskService.AskOutcome.Kind.QUERY, chain.steps().get(0).kind());
            assertTrue(chain.steps().get(1).degraded());
            assertTrue(chain.steps().get(1).reason().contains("429"));
            assertEquals(
                    "1 query + 1 first insight attempt + 1 retry = 3 provider calls",
                    3,
                    provider.seen().size());
        } finally {
            if (savedProp == null) {
                System.clearProperty("saiku.ai.ask.chain.rateLimitRetries");
            } else {
                System.setProperty("saiku.ai.ask.chain.rateLimitRetries", savedProp);
            }
        }
    }

    @Test
    public void chainedAskRateLimitRetriesZeroDisablesRetry() {
        String savedProp = System.getProperty("saiku.ai.ask.chain.rateLimitRetries");
        System.setProperty("saiku.ai.ask.chain.rateLimitRetries", "0");
        try {
            ScriptedProvider provider = new ScriptedProvider(List.of(
                    NlAskResponse.okQuery(fullQueryJson(), "m", 10, 5, "t1"),
                    NlAskResponse.rateLimited("HTTP 429: rate limited", "m", 1000)));
            AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), provider);
            svc.setThinQueryService(cannedExecutor(cannedCellDataSet()));
            svc.setEgressGuard(new AiPolicyGuard(AiPolicy.AGGREGATED));
            List<Long> recorded = new ArrayList<>();
            svc.setSleeper(recorded::add);

            AiAskService.AskChain chain = svc.askChained(
                    CUBE, "build the query and report on it", List.of(), null, NlAskRequest.ForceTool.AUTO, null);

            assertTrue("retries=0 must never sleep", recorded.isEmpty());
            assertEquals(2, chain.steps().size());
            assertTrue(chain.steps().get(1).degraded());
            assertEquals(2, provider.seen().size());
        } finally {
            if (savedProp == null) {
                System.clearProperty("saiku.ai.ask.chain.rateLimitRetries");
            } else {
                System.setProperty("saiku.ai.ask.chain.rateLimitRetries", savedProp);
            }
        }
    }

    @Test
    public void chainedAskNonRateLimitDegradeNeverSleepsOrRetries() {
        // retryAfterMs == -1 (a plain provider degrade, not a 429) must not enter the retry loop.
        ScriptedProvider provider = new ScriptedProvider(NlAskResponse.degraded("not configured"));
        AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), provider);
        svc.setThinQueryService(new ThinQueryService());
        List<Long> recorded = new ArrayList<>();
        svc.setSleeper(recorded::add);

        AiAskService.AskChain chain =
                svc.askChained(CUBE, "show sales", List.of(), null, NlAskRequest.ForceTool.AUTO, null);

        assertTrue("a non-429 degrade must never sleep", recorded.isEmpty());
        assertEquals(1, chain.steps().size());
        assertTrue(chain.steps().get(0).degraded());
        assertEquals("not configured", chain.steps().get(0).reason());
        assertEquals(
                "must not retry — exactly one provider call", 1, provider.seen().size());
    }

    /* ---- OPT-4: transient tool_use_failed 400 rides the OPT-3 paced-retry loop unchanged ---- */

    @Test
    public void chainedAskRecoversAfterOneTransientToolError() {
        // turn-1 -> okQuery (executes) -> turn-2 first attempt -> retryableToolError(500) -> (wait,
        // retry) -> turn-2 second attempt -> okInsight. Recovered, not degraded. Proves the EXISTING
        // OPT-3 loop (unchanged) retries a transient tool_use_failed exactly like a 429.
        ScriptedProvider provider = new ScriptedProvider(List.of(
                NlAskResponse.okQuery(fullQueryJson(), "m", 10, 5, "t1"),
                NlAskResponse.retryableToolError("HTTP 400: tool_use_failed", "m"),
                NlAskResponse.okInsight(insightJson(), "m", 10, 5)));
        AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), provider);
        svc.setThinQueryService(cannedExecutor(cannedCellDataSet()));
        svc.setEgressGuard(new AiPolicyGuard(AiPolicy.AGGREGATED));
        List<Long> recorded = new ArrayList<>();
        svc.setSleeper(recorded::add);

        AiAskService.AskChain chain = svc.askChained(
                CUBE, "build the query and report on it", List.of(), null, NlAskRequest.ForceTool.AUTO, null);

        assertEquals(List.of(NlAskResponse.TOOL_ERROR_BACKOFF_MS), recorded);
        assertEquals(2, chain.steps().size());
        assertEquals(AiAskService.AskOutcome.Kind.QUERY, chain.steps().get(0).kind());
        assertFalse(chain.steps().get(0).degraded());
        assertEquals(AiAskService.AskOutcome.Kind.INSIGHT, chain.steps().get(1).kind());
        assertFalse(chain.steps().get(1).degraded());
        assertEquals(
                "1 query + 1 failed insight attempt + 1 retried insight = 3 calls",
                3,
                provider.seen().size());
    }

    @Test
    public void chainedAskExhaustsRetriesOnRepeatedTransientToolErrorThenDegrades() {
        String savedProp = System.getProperty("saiku.ai.ask.chain.rateLimitRetries");
        System.setProperty("saiku.ai.ask.chain.rateLimitRetries", "2"); // default, explicit for clarity
        try {
            ScriptedProvider provider = new ScriptedProvider(List.of(
                    NlAskResponse.okQuery(fullQueryJson(), "m", 10, 5, "t1"),
                    NlAskResponse.retryableToolError("HTTP 400: tool_use_failed", "m"),
                    NlAskResponse.retryableToolError("HTTP 400: tool_use_failed", "m"),
                    NlAskResponse.retryableToolError("HTTP 400: tool_use_failed", "m")));
            AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), provider);
            svc.setThinQueryService(cannedExecutor(cannedCellDataSet()));
            svc.setEgressGuard(new AiPolicyGuard(AiPolicy.AGGREGATED));
            List<Long> recorded = new ArrayList<>();
            svc.setSleeper(recorded::add);

            AiAskService.AskChain chain = svc.askChained(
                    CUBE, "build the query and report on it", List.of(), null, NlAskRequest.ForceTool.AUTO, null);

            // rateLimitRetries()==2, so it never loops forever: 2 sleeps, then gives up degraded.
            assertEquals(List.of(NlAskResponse.TOOL_ERROR_BACKOFF_MS, NlAskResponse.TOOL_ERROR_BACKOFF_MS), recorded);
            assertEquals(2, chain.steps().size());
            assertEquals(
                    AiAskService.AskOutcome.Kind.QUERY, chain.steps().get(0).kind());
            assertTrue(chain.steps().get(1).degraded());
            assertTrue(chain.steps().get(1).reason().contains("tool_use_failed"));
            assertEquals(
                    "1 query + 1 first attempt + 2 retries = 4 provider calls",
                    4,
                    provider.seen().size());
        } finally {
            if (savedProp == null) {
                System.clearProperty("saiku.ai.ask.chain.rateLimitRetries");
            } else {
                System.setProperty("saiku.ai.ask.chain.rateLimitRetries", savedProp);
            }
        }
    }

    @Test
    public void chainedAskNonToolErrorPlainDegradeIsNotRetried() {
        // A plain 400 that is NOT a transient tool_use_failed (e.g. genuinely malformed request)
        // degrades via NlAskResponse.degraded(...) — retryAfterMs == -1 — and must never enter the
        // retry loop, exactly like any other non-429/non-tool-error degrade.
        ScriptedProvider provider = new ScriptedProvider(
                List.of(NlAskResponse.degraded("HTTP 400: {\"error\":{\"code\":\"invalid_request_error\"}}", "m")));
        AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), provider);
        svc.setThinQueryService(new ThinQueryService());
        List<Long> recorded = new ArrayList<>();
        svc.setSleeper(recorded::add);

        AiAskService.AskChain chain =
                svc.askChained(CUBE, "show sales", List.of(), null, NlAskRequest.ForceTool.AUTO, null);

        assertTrue("a non-tool-error 400 degrade must never sleep", recorded.isEmpty());
        assertEquals(1, chain.steps().size());
        assertTrue(chain.steps().get(0).degraded());
        assertTrue(chain.steps().get(0).reason().contains("invalid_request_error"));
        assertEquals(
                "must not retry — exactly one provider call", 1, provider.seen().size());
    }

    /* ---- F3: total wall-clock deadline across the whole chained-ask loop ---- */

    @Test
    public void chainedAskStopsCleanlyWhenWallClockDeadlineExceeded() {
        // The chain builds+executes a query on turn 1, then the injected clock reports the whole
        // chain has blown its wall-clock budget (default 300s) before turn 2's provider call. The
        // loop must stop with a clean degraded outcome, keep the AskChain shape (no throw), and make
        // NO further provider call after the deadline. The scripted insight for turn 2 is never
        // reached.
        ScriptedProvider provider = new ScriptedProvider(List.of(
                NlAskResponse.okQuery(fullQueryJson(), "m", 10, 5, "t1"),
                NlAskResponse.okInsight(insightJson(), "m", 10, 5)));
        AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), provider);
        svc.setThinQueryService(cannedExecutor(cannedCellDataSet()));
        svc.setEgressGuard(new AiPolicyGuard(AiPolicy.AGGREGATED));
        // start=0, turn-1 check=0 (under 300s), turn-2 check=400s (over 300s → deadline fires).
        svc.setNanoClock(steppedClock(0L, 0L, 400_000_000_000L));

        AiAskService.AskChain chain = svc.askChained(
                CUBE, "build the query and report on it", List.of(), null, NlAskRequest.ForceTool.AUTO, null);

        assertEquals(2, chain.steps().size());
        assertEquals(AiAskService.AskOutcome.Kind.QUERY, chain.steps().get(0).kind());
        assertFalse(chain.steps().get(0).degraded());
        assertTrue("deadline exit must be a degraded step", chain.steps().get(1).degraded());
        assertTrue(
                "degrade reason must be the generic time message: "
                        + chain.steps().get(1).reason(),
                chain.steps().get(1).reason().contains("took too long"));
        assertFalse(
                "no internals in the client-facing reason",
                chain.steps().get(1).reason().contains("300")
                        || chain.steps().get(1).reason().contains("nano"));
        // Model of the last successful turn is carried onto the degraded outcome.
        assertEquals("m", chain.steps().get(1).model());
        // A time degrade is not the step cap.
        assertFalse(chain.hitStepLimit());
        // The decisive assertion: the provider was NOT called again after the deadline fired.
        assertEquals(
                "loop must stop before any further provider call",
                1,
                provider.seen().size());
    }

    @Test
    public void chainedAskDeadlineDoesNotFireOnANormalChain() {
        // With the default deadline (300s) and a real monotonic clock, a normal 1-query→1-insight
        // chain completes in milliseconds and NEVER trips the wall-clock bound — no premature
        // degrade. Guards against a deadline default/clamp that could cut a legitimate chain short.
        ScriptedProvider provider = new ScriptedProvider(List.of(
                NlAskResponse.okQuery(fullQueryJson(), "m", 10, 5, "t1"),
                NlAskResponse.okInsight(insightJson(), "m", 10, 5)));
        AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), provider);
        svc.setThinQueryService(cannedExecutor(cannedCellDataSet()));
        svc.setEgressGuard(new AiPolicyGuard(AiPolicy.AGGREGATED));
        // No setNanoClock — real System.nanoTime, default 300s deadline.

        AiAskService.AskChain chain = svc.askChained(
                CUBE, "build the query and report on it", List.of(), null, NlAskRequest.ForceTool.AUTO, null);

        assertEquals(2, chain.steps().size());
        assertEquals(AiAskService.AskOutcome.Kind.QUERY, chain.steps().get(0).kind());
        assertFalse(chain.steps().get(0).degraded());
        assertEquals(AiAskService.AskOutcome.Kind.INSIGHT, chain.steps().get(1).kind());
        assertFalse(
                "a normal chain must never hit the deadline",
                chain.steps().get(1).degraded());
        assertFalse(chain.hitStepLimit());
        assertEquals(2, provider.seen().size());
    }

    @Test
    public void chainDeadlineSecondsClampsSyspropBounds() {
        String key = "saiku.ai.ask.chain.deadlineSeconds";
        String saved = System.getProperty(key);
        try {
            System.setProperty(key, "10");
            assertEquals("10 clamps to the floor of 30", 30L, AiAskService.chainDeadlineSeconds());

            System.setProperty(key, "99999");
            assertEquals("99999 clamps to the ceiling of 1800", 1800L, AiAskService.chainDeadlineSeconds());

            System.setProperty(key, "not-a-number");
            assertEquals("non-numeric falls back to the default of 300", 300L, AiAskService.chainDeadlineSeconds());
        } finally {
            if (saved == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, saved);
            }
        }
    }

    /**
     * A monotonic {@code nanoTime} stand-in that returns each supplied value in turn, then repeats
     * the last one once exhausted. Lets a test drive the {@link AiAskService#askChained} wall-clock
     * deadline deterministically: the values are consumed as start-capture, then one per loop
     * iteration's deadline check.
     */
    private static java.util.function.LongSupplier steppedClock(long... nanos) {
        AtomicInteger idx = new AtomicInteger();
        return () -> nanos[Math.min(idx.getAndIncrement(), nanos.length - 1)];
    }

    /* ---- D1: buildDashboard — multi-tile dashboard spec (validated + hardened) ---- */

    /** A valid tile query that resolves against {@link #salesSchemaWithMeasure()}. */
    private static final String VALID_TILE_QUERY = "{\"measures\":[{\"name\":\"Store Sales\"}]}";

    @Test
    public void buildDashboardHappyPathReturnsThreeHardenedTiles() {
        String payload = "{\"title\":\"Sales <b>Overview</b>\",\"tiles\":["
                + "{\"title\":\"Trend\",\"type\":\"chart\",\"chartType\":\"line\",\"query\":" + VALID_TILE_QUERY + "},"
                + "{\"title\":\"Grid\",\"type\":\"table\",\"query\":" + VALID_TILE_QUERY + "},"
                + "{\"title\":\"Total\",\"type\":\"kpi\",\"query\":" + VALID_TILE_QUERY + "}"
                + "]}";
        AiAskService svc = new AiAskService(
                fixedSchemaService(salesSchemaWithMeasure()),
                stub(NlAskResponse.okDashboard(payload, "claude-x", 10, 5)));

        DashboardSpec spec = svc.buildDashboard(CUBE, "build a sales dashboard", List.of(), null);

        assertFalse(spec.degraded());
        assertEquals(3, spec.tiles().size());
        assertEquals("Sales Overview", spec.title()); // HTML tags stripped, whitespace collapsed
        assertEquals("claude-x", spec.model());
        // Every tile's cube is pinned to the session ref.
        for (DashboardTileSpec t : spec.tiles()) {
            assertEquals("Sales", t.query().getCube().getCubeName());
            assertEquals("conn", t.query().getCube().getConnectionName());
        }
        assertEquals("chart", spec.tiles().get(0).type());
        assertEquals("line", spec.tiles().get(0).chartType());
        assertEquals("table", spec.tiles().get(1).type());
        assertNull(
                "non-chart tile must have null chartType", spec.tiles().get(1).chartType());
        assertEquals("kpi", spec.tiles().get(2).type());
        assertNull(spec.tiles().get(2).chartType());
    }

    /* ---- saiku#1553: the /ai/ask/dashboard seam re-gates client-supplied history too ---- */

    /**
     * Capturing provider that records the request and returns a minimal valid dashboard so the
     * build completes. Mirrors the report-path capturing lambdas but for the dashboard tool.
     */
    private static NlAskProvider capturingDashboard(AtomicReference<NlAskRequest> seen) {
        String payload = "{\"title\":\"D\",\"tiles\":[" + "{\"title\":\"Grid\",\"type\":\"table\",\"query\":"
                + VALID_TILE_QUERY + "}]}";
        return req -> {
            seen.set(req);
            return NlAskResponse.okDashboard(payload, "m", 0, 0);
        };
    }

    @Test
    public void buildDashboardSchemaOnlyDropsAssistantHistoryTurnsButKeepsUserTurns() {
        // #1553: the dashboard endpoint takes client-supplied history just like the report path. Under
        // schema-only egress the assistant turns (replaying cell-derived figures) must be dropped
        // before the request crosses to the LLM; only the user's own words survive.
        AtomicReference<NlAskRequest> seen = new AtomicReference<>();
        AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), capturingDashboard(seen));
        svc.setEgressGuard(new AiPolicyGuard(AiPolicy.SCHEMA_ONLY));

        svc.buildDashboard(CUBE, "build me a dashboard", historyWithAssistantFigure(), null);

        NlAskRequest captured = seen.get();
        assertNotNull(captured);
        assertEquals(
                "only the two user turns survive schema-only egress on the dashboard seam",
                2,
                captured.history().size());
        for (NlAskMessage m : captured.history()) {
            assertEquals(NlAskMessage.Role.USER, m.role());
        }
        assertFalse(captured.history().stream().anyMatch(m -> m.content().contains("7,000")));
    }

    @Test
    public void buildDashboardEgressUnwiredFailsClosedAndDropsAssistantHistory() {
        // No setEgressGuard() → null guard → fail-closed: assistant turns dropped on the dashboard seam.
        AtomicReference<NlAskRequest> seen = new AtomicReference<>();
        AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), capturingDashboard(seen));

        svc.buildDashboard(CUBE, "build me a dashboard", historyWithAssistantFigure(), null);

        NlAskRequest captured = seen.get();
        assertNotNull(captured);
        assertEquals(
                "unwired guard fails closed on the dashboard seam",
                2,
                captured.history().size());
        assertFalse(captured.history().stream().anyMatch(m -> m.content().contains("7,000")));
    }

    @Test
    public void buildDashboardAggregatedPassesHistoryThroughUntouched() {
        // At aggregated egress the assistant turn (and its figure) passes through intact.
        AtomicReference<NlAskRequest> seen = new AtomicReference<>();
        AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), capturingDashboard(seen));
        svc.setEgressGuard(new AiPolicyGuard(AiPolicy.AGGREGATED));

        svc.buildDashboard(CUBE, "build me a dashboard", historyWithAssistantFigure(), null);

        NlAskRequest captured = seen.get();
        assertNotNull(captured);
        assertEquals(
                "aggregated egress keeps all turns including assistant on the dashboard seam",
                3,
                captured.history().size());
        assertTrue(
                "assistant figure passes through at aggregated",
                captured.history().stream().anyMatch(m -> m.content().contains("7,000")));
    }

    @Test
    public void buildDashboardSchemaOnlyDoesNotMutateCallerHistory() {
        // Copy-not-mutate (#1553): the send-time strip operates on a copy; the caller's list is intact.
        AiAskService svc = new AiAskService(
                fixedSchemaService(salesSchemaWithMeasure()), capturingDashboard(new AtomicReference<>()));
        svc.setEgressGuard(new AiPolicyGuard(AiPolicy.SCHEMA_ONLY));

        List<NlAskMessage> history = historyWithAssistantFigure();
        svc.buildDashboard(CUBE, "build me a dashboard", history, null);

        assertEquals("caller history must not be mutated", 3, history.size());
        assertEquals(NlAskMessage.Role.ASSISTANT, history.get(1).role());
    }

    @Test
    public void buildDashboardTruncatesToTileCap() {
        // 20 tiles emitted — must truncate to the default cap (6), never error.
        StringBuilder tiles = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            if (i > 0) tiles.append(',');
            tiles.append("{\"title\":\"T")
                    .append(i)
                    .append("\",\"type\":\"table\",\"query\":")
                    .append(VALID_TILE_QUERY)
                    .append('}');
        }
        String payload = "{\"title\":\"Big\",\"tiles\":[" + tiles + "]}";
        AiAskService svc = new AiAskService(
                fixedSchemaService(salesSchemaWithMeasure()), stub(NlAskResponse.okDashboard(payload, "m", 0, 0)));

        DashboardSpec spec = svc.buildDashboard(CUBE, "everything", List.of(), null);

        assertFalse(spec.degraded());
        assertEquals(
                "model over-emission must truncate to the tile cap",
                6,
                spec.tiles().size());
    }

    @Test
    public void buildDashboardDropsHallucinatedTileButKeepsValidOnes() {
        // Tile 1's query references a level/dim that doesn't exist on the cube — converter.convert
        // throws, so that tile drops; the valid tile survives.
        String badQuery = "{\"measures\":[{\"name\":\"Store Sales\"}],"
                + "\"rows\":[{\"dimension\":\"Nope\",\"level\":\"Nada\"}]}";
        String payload = "{\"title\":\"Mixed\",\"tiles\":["
                + "{\"title\":\"Good\",\"type\":\"table\",\"query\":" + VALID_TILE_QUERY + "},"
                + "{\"title\":\"Bad\",\"type\":\"table\",\"query\":" + badQuery + "}"
                + "]}";
        AiAskService svc = new AiAskService(
                fixedSchemaService(salesSchemaWithMeasure()), stub(NlAskResponse.okDashboard(payload, "m", 0, 0)));

        DashboardSpec spec = svc.buildDashboard(CUBE, "mixed", List.of(), null);

        assertFalse(spec.degraded());
        assertEquals(1, spec.tiles().size());
        assertEquals("Good", spec.tiles().get(0).title());
    }

    @Test
    public void buildDashboardDegradesWhenAllTilesHallucinated() {
        String badQuery = "{\"measures\":[{\"name\":\"Store Sales\"}],"
                + "\"rows\":[{\"dimension\":\"Nope\",\"level\":\"Nada\"}]}";
        String payload = "{\"title\":\"All Bad\",\"tiles\":["
                + "{\"title\":\"Bad\",\"type\":\"table\",\"query\":" + badQuery + "}"
                + "]}";
        AiAskService svc = new AiAskService(
                fixedSchemaService(salesSchemaWithMeasure()), stub(NlAskResponse.okDashboard(payload, "m", 0, 0)));

        DashboardSpec spec = svc.buildDashboard(CUBE, "all bad", List.of(), null);

        assertTrue(spec.degraded());
        assertTrue(spec.reason().contains("couldn't build a dashboard"));
        assertTrue(spec.tiles().isEmpty());
    }

    @Test
    public void buildDashboardForcesTileCubeToSessionRef() {
        // The model authors a tile against a DIFFERENT cube — the server must override it to ref.
        String foreignQuery = "{\"cube\":{\"connectionName\":\"x\",\"catalog\":\"y\",\"schema\":\"z\","
                + "\"cubeName\":\"Other\"},\"measures\":[{\"name\":\"Store Sales\"}]}";
        String payload = "{\"title\":\"Locked\",\"tiles\":["
                + "{\"title\":\"Tile\",\"type\":\"table\",\"query\":" + foreignQuery + "}"
                + "]}";
        AiAskService svc = new AiAskService(
                fixedSchemaService(salesSchemaWithMeasure()), stub(NlAskResponse.okDashboard(payload, "m", 0, 0)));

        DashboardSpec spec = svc.buildDashboard(CUBE, "locked", List.of(), null);

        assertFalse(spec.degraded());
        assertEquals(1, spec.tiles().size());
        assertEquals("Sales", spec.tiles().get(0).query().getCube().getCubeName());
        assertEquals("cat", spec.tiles().get(0).query().getCube().getCatalog());
    }

    @Test
    public void buildDashboardSanitizesTitlesAndDefaultsBlank() {
        String payload = "{\"title\":\"<script>alert(1)</script>Report\\r\\nQ4\",\"tiles\":["
                + "{\"title\":\"  \",\"type\":\"table\",\"query\":" + VALID_TILE_QUERY + "}"
                + "]}";
        AiAskService svc = new AiAskService(
                fixedSchemaService(salesSchemaWithMeasure()), stub(NlAskResponse.okDashboard(payload, "m", 0, 0)));

        DashboardSpec spec = svc.buildDashboard(CUBE, "titles", List.of(), null);

        assertFalse(spec.degraded());
        assertFalse("script tag must be stripped", spec.title().contains("<script>"));
        assertFalse(
                "CR/LF must be stripped",
                spec.title().contains("\r") || spec.title().contains("\n"));
        assertTrue(spec.title().contains("Report"));
        assertTrue(spec.title().contains("Q4"));
        assertEquals(
                "blank tile title falls back to a default",
                "Tile 1",
                spec.tiles().get(0).title());
    }

    @Test
    public void buildDashboardStripsUnicodeFormatChars() {
        // Trojan-Source hardening: a bidi override (U+202E) + a zero-width char (U+200B) must be
        // stripped from titles, while the visible letters survive.
        String spoof = "Bal‮ance​";
        String payload = "{\"title\":\"" + spoof + "\",\"tiles\":["
                + "{\"title\":\"" + spoof + "\",\"type\":\"table\",\"query\":" + VALID_TILE_QUERY + "}"
                + "]}";
        AiAskService svc = new AiAskService(
                fixedSchemaService(salesSchemaWithMeasure()), stub(NlAskResponse.okDashboard(payload, "m", 0, 0)));

        DashboardSpec spec = svc.buildDashboard(CUBE, "spoof", List.of(), null);

        assertFalse(spec.degraded());
        assertFalse("bidi override U+202E must be stripped", spec.title().indexOf('‮') >= 0);
        assertFalse("zero-width U+200B must be stripped", spec.title().indexOf('​') >= 0);
        assertTrue(
                "visible letters must survive",
                spec.title().contains("Bal") && spec.title().contains("ance"));
        assertFalse(
                "tile title must also be cleaned",
                spec.tiles().get(0).title().indexOf('‮') >= 0
                        || spec.tiles().get(0).title().indexOf('​') >= 0);
    }

    @Test
    public void buildDashboardCapsOverlongTitle() {
        String longTitle = "x".repeat(200);
        String payload = "{\"title\":\"" + longTitle + "\",\"tiles\":["
                + "{\"title\":\"T\",\"type\":\"table\",\"query\":" + VALID_TILE_QUERY + "}"
                + "]}";
        AiAskService svc = new AiAskService(
                fixedSchemaService(salesSchemaWithMeasure()), stub(NlAskResponse.okDashboard(payload, "m", 0, 0)));

        DashboardSpec spec = svc.buildDashboard(CUBE, "long", List.of(), null);

        assertTrue("dashboard title must be capped at 120", spec.title().length() <= 120);
    }

    @Test
    public void buildDashboardCoercesTypeAndChartType() {
        String payload = "{\"title\":\"Coerce\",\"tiles\":["
                + "{\"title\":\"a\",\"type\":\"bogus\",\"query\":" + VALID_TILE_QUERY + "},"
                + "{\"title\":\"b\",\"type\":\"chart\",\"chartType\":\"hologram\",\"query\":" + VALID_TILE_QUERY + "},"
                + "{\"title\":\"c\",\"type\":\"chart\",\"query\":" + VALID_TILE_QUERY + "}"
                + "]}";
        AiAskService svc = new AiAskService(
                fixedSchemaService(salesSchemaWithMeasure()), stub(NlAskResponse.okDashboard(payload, "m", 0, 0)));

        DashboardSpec spec = svc.buildDashboard(CUBE, "coerce", List.of(), null);

        assertEquals(
                "unknown type coerces to table", "table", spec.tiles().get(0).type());
        assertNull(spec.tiles().get(0).chartType());
        assertEquals("chart", spec.tiles().get(1).type());
        assertEquals("bad chartType coerces to bar", "bar", spec.tiles().get(1).chartType());
        assertEquals(
                "missing chartType on a chart tile defaults to bar",
                "bar",
                spec.tiles().get(2).chartType());
    }

    /**
     * Issue #1481 — the tile chartType allowlist was a five-id MVP set, so every other palette type
     * (treemap, sunburst, waterfall, radar, heatmap, map, the stacked variants, bubble) was silently
     * downgraded to "bar" here even though the dashboard tile renderer draws all of them. Each id in
     * the canonical catalog must now survive assembly untouched.
     */
    @Test
    public void buildDashboardKeepsEveryCatalogChartType() {
        String template =
                "{\"title\":\"Catalog\",\"tiles\":[{\"title\":\"t\",\"type\":\"chart\",\"chartType\":\"%s\",\"query\":%s}]}";
        for (String id : AiViewChangeCatalog.CHART_TYPE_IDS) {
            String payload = String.format(template, id, VALID_TILE_QUERY);
            AiAskService svc = new AiAskService(
                    fixedSchemaService(salesSchemaWithMeasure()), stub(NlAskResponse.okDashboard(payload, "m", 0, 0)));

            DashboardSpec spec = svc.buildDashboard(CUBE, "catalog", List.of(), null);

            assertFalse("degraded for chartType " + id, spec.degraded());
            assertEquals(
                    "chartType " + id + " must not be coerced",
                    id,
                    spec.tiles().get(0).chartType());
        }
    }

    @Test
    public void buildDashboardDegradesWhenProviderDegrades() {
        AiAskService svc = new AiAskService(
                fixedSchemaService(salesSchemaWithMeasure()), stub(NlAskResponse.degraded("not configured")));

        DashboardSpec spec = svc.buildDashboard(CUBE, "anything", List.of(), null);

        assertTrue(spec.degraded());
        assertEquals("not configured", spec.reason());
        assertTrue(spec.tiles().isEmpty());
    }

    @Test
    public void buildDashboardDegradesWhenCubeRefNull() {
        AiAskService svc = new AiAskService(
                fixedSchemaService(salesSchemaWithMeasure()), stub(NlAskResponse.okDashboard("{}", "m", 0, 0)));
        DashboardSpec spec = svc.buildDashboard(null, "q", List.of(), null);
        assertTrue(spec.degraded());
        assertEquals("cube ref required", spec.reason());
    }

    @Test
    public void buildDashboardForcesDashboardToolOnProviderRequest() {
        AtomicReference<NlAskRequest> seen = new AtomicReference<>();
        NlAskProvider capturing = req -> {
            seen.set(req);
            String payload = "{\"title\":\"T\",\"tiles\":[{\"title\":\"a\",\"type\":\"table\",\"query\":"
                    + VALID_TILE_QUERY + "}]}";
            return NlAskResponse.okDashboard(payload, "m", 0, 0);
        };
        AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), capturing);

        svc.buildDashboard(CUBE, "dashboard please", List.of(), null);

        assertNotNull(seen.get());
        assertEquals(NlAskRequest.ForceTool.DASHBOARD, seen.get().forceTool());
        // No cell data is sent on the dashboard path — the digest is always null.
        assertNull(seen.get().cellsetDigest());
    }

    @Test
    public void buildDashboardRecoversAfterOneRateLimit() {
        // Proves the shared OPT-3 paced-retry helper covers buildDashboard too.
        String payload =
                "{\"title\":\"T\",\"tiles\":[{\"title\":\"a\",\"type\":\"table\",\"query\":" + VALID_TILE_QUERY + "}]}";
        ScriptedProvider provider = new ScriptedProvider(List.of(
                NlAskResponse.rateLimited("HTTP 429: rate limited", "m", 1000),
                NlAskResponse.okDashboard(payload, "m", 0, 0)));
        AiAskService svc = new AiAskService(fixedSchemaService(salesSchemaWithMeasure()), provider);
        List<Long> recorded = new ArrayList<>();
        svc.setSleeper(recorded::add);

        DashboardSpec spec = svc.buildDashboard(CUBE, "dashboard", List.of(), null);

        assertEquals(List.of(1000L), recorded);
        assertFalse(spec.degraded());
        assertEquals(1, spec.tiles().size());
        assertEquals(2, provider.seen().size());
    }

    @Test
    public void dashboardSpecSerializesToStableWireContract() throws Exception {
        // Pins the EXACT JSON wire shape D2 reads verbatim. The @JsonInclude(NON_NULL) on the record
        // types drives field omission regardless of mapper config, so a plain ObjectMapper reflects
        // the same shape the JAX-RS endpoint emits.
        ObjectMapper om = new ObjectMapper();
        AiQueryRequest q = new AiQueryRequest();
        q.setCube(CUBE);
        q.setMeasures(List.of(new AiMeasureSelection("Store Sales")));
        DashboardSpec success = DashboardSpec.ok(
                "Sales Overview",
                List.of(
                        new DashboardTileSpec("Trend", "chart", "line", q),
                        new DashboardTileSpec("Grid", "table", null, q),
                        new DashboardTileSpec("Total", "kpi", null, q)),
                "claude-x");

        JsonNode root = om.readTree(om.writeValueAsString(success));
        // degraded is always present + boolean.
        assertTrue("degraded key must always be present", root.has("degraded"));
        assertTrue(root.get("degraded").isBoolean());
        assertFalse(root.get("degraded").asBoolean());
        assertTrue("success spec carries title", root.has("title"));
        assertEquals("Sales Overview", root.get("title").asText());
        JsonNode tiles = root.get("tiles");
        assertEquals(3, tiles.size());
        // Every tile carries title / type / query; chartType ONLY on the chart tile.
        for (JsonNode t : tiles) {
            assertTrue(t.has("title"));
            assertTrue(t.has("type"));
            assertTrue(t.has("query"));
        }
        JsonNode chart = tiles.get(0);
        assertTrue("chart tile must carry chartType", chart.has("chartType"));
        assertEquals("line", chart.get("chartType").asText());
        assertFalse("table tile must omit chartType (NON_NULL)", tiles.get(1).has("chartType"));
        assertFalse("kpi tile must omit chartType (NON_NULL)", tiles.get(2).has("chartType"));
        // query serializes as a full AiQueryRequest with cube set.
        assertEquals("Sales", chart.get("query").get("cube").get("cubeName").asText());

        // Degrade counterpart.
        DashboardSpec degraded = DashboardSpec.degraded("couldn't build a dashboard for that request", "claude-x");
        JsonNode d = om.readTree(om.writeValueAsString(degraded));
        assertTrue(d.has("degraded"));
        assertTrue("degraded flag is true", d.get("degraded").asBoolean());
        assertTrue("degraded spec keeps an (empty) tiles array", d.has("tiles"));
        assertEquals(0, d.get("tiles").size());
        assertFalse("degraded spec omits title (null → NON_NULL)", d.has("title"));
        assertTrue("degraded spec carries reason", d.has("reason"));
        assertEquals(
                "couldn't build a dashboard for that request", d.get("reason").asText());
    }

    @Test
    public void buildDashboardDegradesOnMalformedProviderJson() {
        // A provider payload that isn't valid JSON must degrade cleanly — no exception escapes, and
        // the reason stays generic (no raw parser detail).
        AiAskService svc = new AiAskService(
                fixedSchemaService(salesSchemaWithMeasure()),
                stub(NlAskResponse.okDashboard("{this is not valid json", "m", 0, 0)));

        DashboardSpec spec = svc.buildDashboard(CUBE, "x", List.of(), null);

        assertTrue(spec.degraded());
        assertFalse("reason must not be blank", spec.reason().isBlank());
        assertTrue(spec.reason().contains("invalid dashboard JSON"));
        assertTrue(spec.tiles().isEmpty());
    }

    @Test
    public void buildDashboardDropsTileMissingQuery() {
        // A tile with title/type but no `query` drops (no NPE); siblings survive.
        String payload = "{\"title\":\"Mixed\",\"tiles\":["
                + "{\"title\":\"Good\",\"type\":\"table\",\"query\":" + VALID_TILE_QUERY + "},"
                + "{\"title\":\"NoQuery\",\"type\":\"table\"}"
                + "]}";
        AiAskService svc = new AiAskService(
                fixedSchemaService(salesSchemaWithMeasure()), stub(NlAskResponse.okDashboard(payload, "m", 0, 0)));

        DashboardSpec spec = svc.buildDashboard(CUBE, "mixed", List.of(), null);

        assertFalse(spec.degraded());
        assertEquals(1, spec.tiles().size());
        assertEquals("Good", spec.tiles().get(0).title());

        // A lone query-less tile → clean degrade (0 valid tiles).
        String onlyBad = "{\"title\":\"T\",\"tiles\":[{\"title\":\"NoQuery\",\"type\":\"table\"}]}";
        AiAskService svc2 = new AiAskService(
                fixedSchemaService(salesSchemaWithMeasure()), stub(NlAskResponse.okDashboard(onlyBad, "m", 0, 0)));
        DashboardSpec degraded = svc2.buildDashboard(CUBE, "only bad", List.of(), null);
        assertTrue(degraded.degraded());
        assertTrue(degraded.tiles().isEmpty());
    }

    @Test
    public void maxTilesClampsSyspropBounds() {
        String key = "saiku.ai.dashboard.maxTiles";
        String saved = System.getProperty(key);
        try {
            System.setProperty(key, "0");
            assertEquals("0 clamps to the floor of 1", 1, tileCountFor(3));

            System.setProperty(key, "99");
            assertEquals("99 clamps to the ceiling of 12", 12, tileCountFor(15));

            System.setProperty(key, "not-a-number");
            assertEquals("non-numeric falls back to the default of 6", 6, tileCountFor(8));
        } finally {
            if (saved == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, saved);
            }
        }
    }

    /** Build a dashboard from {@code emitted} valid tiles and return how many survive the cap. */
    private static int tileCountFor(int emitted) {
        AiAskService svc = new AiAskService(
                fixedSchemaService(salesSchemaWithMeasure()),
                stub(NlAskResponse.okDashboard(dashboardPayloadWithTiles(emitted), "m", 0, 0)));
        return svc.buildDashboard(CUBE, "cap", List.of(), null).tiles().size();
    }

    /** A dashboard payload carrying {@code n} valid table tiles. */
    private static String dashboardPayloadWithTiles(int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"title\":\"T")
                    .append(i)
                    .append("\",\"type\":\"table\",\"query\":")
                    .append(VALID_TILE_QUERY)
                    .append('}');
        }
        return "{\"title\":\"Big\",\"tiles\":[" + sb + "]}";
    }

    // ---------- helpers ----------

    private static AiCubeMetadataService fixedSchemaService(AiSchema schema) {
        return ref -> schema;
    }

    private static AiSchema emptySchema() {
        return new AiSchema("conn/cat/sch/Sales", "Sales", "[Sales]");
    }

    /** Schema carrying a PII-tagged level with sensitive sample members, to prove #3 filtering. */
    private static AiSchema piiSchema() {
        AiSchema schema = new AiSchema("conn/cat/sch/Sales", "Sales", "[Sales]");
        AiSchema.Level pii = new AiSchema.Level("CustomerName", "[Customers].[CustomerName]");
        pii.displayName = "Customer Name";
        pii.pii = true;
        pii.sampleMembers = List.of(
                new AiSchema.MemberSample("John Smith", "[Customers].[USA].[CA].[John Smith]"),
                new AiSchema.MemberSample("Jane Doe", "[Customers].[USA].[CA].[Jane Doe]"));
        AiSchema.Dimension d = new AiSchema.Dimension("Customers", "[Customers]");
        AiSchema.Hierarchy h = new AiSchema.Hierarchy("Customers", "[Customers]");
        h.levels.put(AiSchema.key("CustomerName"), pii);
        d.hierarchies.put(AiSchema.key("Customers"), h);
        schema.dimensions.put(AiSchema.key("Customers"), d);
        return schema;
    }

    private static NlAskProvider stub(NlAskResponse fixed) {
        return req -> fixed;
    }

    /** Schema carrying a resolvable "Store Sales" measure — needed so {@code askChained}'s
     *  in-service {@code AiSchemaConverter.convert} call succeeds against the emitted query. */
    private static AiSchema salesSchemaWithMeasure() {
        AiSchema schema = new AiSchema("conn/cat/sch/Sales", "Sales", "[Sales]");
        schema.measures.put(
                AiSchema.key("Store Sales"), new AiSchema.Measure("Store Sales", "[Measures].[Store Sales]"));
        return schema;
    }

    /** A valid, fully-qualified {@code AiQueryRequest} JSON emission — resolves against {@link
     *  #salesSchemaWithMeasure()}. */
    private static String fullQueryJson() {
        return "{"
                + "\"cube\":{\"connectionName\":\"conn\",\"catalog\":\"cat\",\"schema\":\"sch\",\"cubeName\":\"Sales\"},"
                + "\"measures\":[{\"name\":\"Store Sales\"}]"
                + "}";
    }

    private static String insightJson() {
        return "{\"markdown\":\"Sales are trending up.\"}";
    }

    private static MemberCell header(String value) {
        MemberCell cell = new MemberCell(false, false);
        cell.setFormattedValue(value);
        return cell;
    }

    private static DataCell data(String value) {
        DataCell cell = new DataCell(false, false, Collections.emptyList());
        cell.setFormattedValue(value);
        return cell;
    }

    private static CellDataSet cannedCellDataSet() {
        CellDataSet cds = new CellDataSet();
        cds.setCellSetHeaders(new AbstractBaseCell[][] {{header("Tier"), header("Balance")}});
        cds.setCellSetBody(new AbstractBaseCell[][] {{data("Large"), data("7,000")}});
        return cds;
    }

    /** A grid with a count column and one sub-k row (count 3 &lt; default k=5) — used to prove the
     *  chained-ask loop masks small cells before they reach the LLM. */
    private static CellDataSet subKCellDataSet() {
        MemberCell rowHeader = new MemberCell(false, false);
        rowHeader.setFormattedValue("Small Segment");
        DataCell count = new DataCell(false, false, Collections.emptyList());
        count.setFormattedValue("3");
        count.setRawNumber(3.0);
        DataCell balance = new DataCell(false, false, Collections.emptyList());
        balance.setFormattedValue("987654");
        balance.setRawNumber(987654.0);

        CellDataSet cds = new CellDataSet();
        cds.setCellSetHeaders(new AbstractBaseCell[][] {{header("Tier"), header("Count"), header("Balance")}});
        cds.setCellSetBody(new AbstractBaseCell[][] {{rowHeader, count, balance}});
        return cds;
    }

    private static ThinQueryService cannedExecutor(CellDataSet result) {
        return new ThinQueryService() {
            @Override
            public CellDataSet execute(ThinQuery tq) {
                return result;
            }
        };
    }

    private static ThinQueryService countingExecutor(CellDataSet result, AtomicInteger counter) {
        return new ThinQueryService() {
            @Override
            public CellDataSet execute(ThinQuery tq) {
                counter.incrementAndGet();
                return result;
            }
        };
    }

    private static ThinQueryService throwingExecutor() {
        return new ThinQueryService() {
            @Override
            public CellDataSet execute(ThinQuery tq) {
                throw new RuntimeException("execution boom");
            }
        };
    }

    /** Records every {@link NlAskRequest} it receives and returns responses from a queue in order,
     *  repeating the last one once the queue is drained (or a fixed single response forever). */
    private static final class ScriptedProvider implements NlAskProvider {
        private final Deque<NlAskResponse> queue;
        private final NlAskResponse repeat;
        private final List<NlAskRequest> seen = new ArrayList<>();

        ScriptedProvider(List<NlAskResponse> responses) {
            this.queue = new ArrayDeque<>(responses);
            this.repeat = null;
        }

        ScriptedProvider(NlAskResponse always) {
            this.queue = new ArrayDeque<>();
            this.repeat = always;
        }

        @Override
        public NlAskResponse ask(NlAskRequest request) {
            seen.add(request);
            if (!queue.isEmpty()) return queue.poll();
            if (repeat != null) return repeat;
            throw new IllegalStateException("ScriptedProvider queue exhausted with no repeat response set");
        }

        List<NlAskRequest> seen() {
            return seen;
        }
    }
}
