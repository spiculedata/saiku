/**
 * acceptance/2585 — MCP tool confirmation for model-chosen outbound tool calls.
 *
 * Static source checks that hold for every run (the CI command runner has no
 * guaranteed server). Each check is phrased so it FAILS on the base branch,
 * where none of these identifiers exist, and PASSES once the implementation
 * lands:
 *
 *   C1  the chained loop pauses on a model-chosen outbound call: a pending
 *       state carries pendingId/tool/server/arguments/step, dispatch happens
 *       only through the approve path, and a decline endpoint stops the call.
 *   C2  an admin-settable preTrusted flag on the outbound server record,
 *       default off, persisted + exposed through the admin DTO + documented.
 *   C3  every model-chosen call (approved / declined / pre-trusted) writes an
 *       audit entry carrying modelChosen, the server, and the chain step.
 *   C4  tests cover approve, decline and pre-trusted, plus the direct-call
 *       unchanged guarantee.
 *   C5  a parked call is bound to the principal that parked it: another user's
 *       approve/decline answers "unknown" and leaves the entry, and a
 *       per-principal cap stops one user filling the store.
 *
 * Exit 0 = all checks pass.
 */
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const specDir = dirname(fileURLToPath(import.meta.url));
const root = join(specDir, '..', '..');

const failures = [];
function fail(msg) {
  failures.push(msg);
}

function src(rel, optional = false) {
  try {
    return readFileSync(join(root, rel), 'utf8');
  } catch (e) {
    if (optional && e.code === 'ENOENT') return null;
    throw e;
  }
}

function askTests0() {
  return src('saiku-core/saiku-service/src/test/java/org/saiku/service/olap/ai/ask/AiAskServiceTest.java');
}

/* --------------------------------- C1 --------------------------------- */

const askService = src(
  'saiku-core/saiku-service/src/main/java/org/saiku/service/olap/ai/ask/AiAskService.java');

if (!askService.includes('MCP_TOOL_PENDING')) {
  fail('C1: AiAskService has no MCP_TOOL_PENDING outcome kind (no awaiting-approval state)');
}
if (!/record\s+McpPendingToolCall\s*\(/.test(askService)) {
  fail('C1: AiAskService has no McpPendingToolCall record naming pendingId/tool/server/arguments');
}
if (!/approveMcpToolCall\s*\(/.test(askService)) {
  fail('C1: AiAskService has no approveMcpToolCall entry point — approval would have no effect');
}
if (!/declineMcpToolCall\s*\(/.test(askService)) {
  fail('C1: AiAskService has no declineMcpToolCall entry point — declining cannot stop the call');
}
// Dispatch to the remote server must go through the catalog inside the resume
// path (the only place a non-pre-trusted call may leave the building).
const resumeBody = askService.slice(askService.indexOf('private AskChain resumeMcpToolCall'));
if (!/resumeMcpToolCall[\s\S]{0,2500}?dispatchByQualifiedName\s*\(/.test(askService) ||
    !/private McpToolCallSummary dispatchByQualifiedName[\s\S]{0,1200}?callTool\s*\(/.test(askService)) {
  fail('C1: approving a pending call must execute it through the outbound catalog');
}

const webResource = src('saiku-core/saiku-web/src/main/java/org/saiku/web/rest/resources/AiQueryResource.java');
if (!/ask\/mcp\/\{pendingId\}\/approve/.test(webResource)) {
  fail('C1: no REST endpoint to approve a pending model-chosen tool call');
}
if (!/ask\/mcp\/\{pendingId\}\/decline/.test(webResource)) {
  fail('C1: no REST endpoint to decline a pending model-chosen tool call');
}
if (!/pendingMcpToolCall/i.test(webResource) || !webResource.includes('McpPendingToolCallDto')) {
  fail('C1: the chain SSE envelope does not carry the pending call (tool, server, arguments) to the client');
}

/* --------------------------------- C5 --------------------------------- */

// C5 (owner binding): a parked call is bound to the principal whose ask parked it. Approve and
// decline resolve it only for that principal, a wrong-user attempt neither reveals nor removes the
// entry, and one principal cannot fill the store for everyone else.
const pendingStore = src(
  'saiku-core/saiku-service/src/main/java/org/saiku/service/olap/ai/ask/McpPendingCallStore.java',
  true) ?? '';
if (!/String\s+put\s*\(\s*String\s+owner\s*,/.test(pendingStore) ||
    !/T\s+take\s*\(\s*String\s+id\s*,\s*String\s+owner\s*\)/.test(pendingStore)) {
  fail('C5: parked calls are not bound to an owner — any user with the pendingId could approve or decline it');
}
if (!/!\s*e\.owner\(\)\.equals\(owner\)/.test(pendingStore)) {
  fail('C5: take() does not refuse a pending call parked by a different principal');
}
if (!/perPrincipalCapacity/.test(pendingStore)) {
  fail('C5: no per-principal cap — one user can fill the pending store and block everyone else');
}
if (!/pendingMcpCalls\.take\(\s*pendingId\s*,\s*currentPrincipal\(\)\s*\)/.test(askService) ||
    !/pendingMcpCalls\.put\(\s*currentPrincipal\(\)\s*,/.test(askService)) {
  fail('C5: AiAskService does not park and resolve pending calls under the current principal');
}
const storeTests = src(
  'saiku-core/saiku-service/src/test/java/org/saiku/service/olap/ai/ask/McpPendingCallStoreTest.java',
  true);
if (storeTests === null ||
    !/public void anotherPrincipalGetsUnknownAndTheEntryStaysForTheOwner/.test(storeTests) ||
    !/public void perPrincipalCapRefusesTheEleventhPark/.test(storeTests)) {
  fail('C5: no test pins owner binding and the per-principal cap on the pending store');
}
if (!/public void mcpPendingCallApprovedByAnotherUser/.test(askTests0()) ||
    !/public void mcpPendingCallDeclinedByAnotherUserStaysParked/.test(askTests0())) {
  fail('C5: no test shows a second user can neither approve nor decline another user\'s pending call');
}

/* --------------------------------- C2 --------------------------------- */

const serverRecord =
  src('saiku-core/saiku-service/src/main/java/org/saiku/service/mcp/outbound/McpOutboundServer.java');
if (!/boolean\s+preTrusted/.test(serverRecord)) {
  fail('C2: McpOutboundServer has no preTrusted flag');
}
const parser =
  src('saiku-core/saiku-service/src/main/java/org/saiku/service/mcp/outbound/McpOutboundServerParser.java');
if (!/case\s+"preTrusted"/.test(parser) || !/"preTrusted"/.test(parser)) {
  fail('C2: the on-disk parser does not accept (and allowlist) preTrusted');
}
const registry =
  src('saiku-core/saiku-service/src/main/java/org/saiku/service/mcp/outbound/McpOutboundServerRegistry.java');
if (!/preTrusted/.test(registry)) {
  fail('C2: the registry does not persist preTrusted to disk');
}
const adminResource =
  src('saiku-core/saiku-web/src/main/java/org/saiku/web/rest/resources/McpOutboundAdminResource.java');
if (!/preTrusted/.test(adminResource)) {
  fail('C2: the admin DTO does not expose the preTrusted flag');
}
const docs = src('docs/MCP-OUTBOUND.md');
if (!/preTrusted/.test(docs)) {
  fail('C2: docs/MCP-OUTBOUND.md does not document the preTrusted escape hatch');
}

/* --------------------------------- C3 --------------------------------- */

const auditEntry =
  src('saiku-core/saiku-service/src/main/java/org/saiku/service/olap/ai/audit/AiAuditEntry.java');
if (!/modelChosen/.test(auditEntry)) {
  fail('C3: AiAuditEntry has no modelChosen marker');
}
if (!/mcpServer/.test(auditEntry) || !/chainStep/.test(auditEntry)) {
  fail('C3: AiAuditEntry does not name the server and the ask chain step');
}
const auditWriter = askService;
for (const approval of ['APPROVAL_APPROVED', 'APPROVAL_DECLINED', 'APPROVAL_PRE_TRUSTED']) {
  if (!auditWriter.includes(approval)) {
    fail(`C3: AiAskService never writes the ${approval} audit outcome`);
  }
}
if (!/modelChosen\s*=\s*true|setModelChosen\s*\(\s*true\s*\)/.test(auditWriter)) {
  fail('C3: the model-chosen audit entry does not set modelChosen=true');
}

/* --------------------------------- C4 --------------------------------- */

const askTests =
  src('saiku-core/saiku-service/src/test/java/org/saiku/service/olap/ai/ask/AiAskServiceTest.java');
if (!/mcpChosenCallStaysPendingUntilApproved|approveMcpToolCall[\s\S]{0,2000}/.test(askTests) ||
    !/public void mcp.*[Aa]pprove/.test(askTests)) {
  fail('C4: no test covers the approve path for a model-chosen call');
}
if (!/public void mcp.*[Dd]ecline/.test(askTests)) {
  fail('C4: no test covers the decline path for a model-chosen call');
}
if (!/public void mcp.*[Pp]re[Tt]rusted/.test(askTests)) {
  fail('C4: no test covers the pre-trusted escape hatch');
}
const mcpResourceTests = src(
  'saiku-core/saiku-web/src/test/java/org/saiku/web/rest/resources/mcp/McpResourceTest.java');
if (!/modelChosen/.test(mcpResourceTests)) {
  fail('C4: no test shows a direct user tool call audit carries no modelChosen marker');
}

/* -------------------------------- report ------------------------------- */

if (failures.length > 0) {
  console.error('acceptance/2585 FAILED:');
  for (const f of failures) console.error('  - ' + f);
  process.exit(1);
}
console.log('acceptance/2585: all checks passed');
