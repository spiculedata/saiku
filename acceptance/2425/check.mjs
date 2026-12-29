// Acceptance spec for spiculedata/saiku#2425, run by the shared acceptance-spec
// runner (`command` spec: `node check.mjs`, exit non-zero with the reason on
// stderr).
//
// #2425 is the follow-up to saiku#2325's MCP clamps: (1) a non-numeric
// run_query/preview_query limit used to resolve to RUN_QUERY_MAX_LIMIT (10 000)
// — an agent sending garbage silently got a 10 000-row answer — and 0/negative
// resolved to the maximum instead of the default; (2) the MCP session cap was
// global, so one principal's churn evicted other users' live sessions;
// (3) the sweep test raced a Thread.sleep(5) against a 20 ms wall-clock margin;
// (4) the searchMembers javadoc had drifted onto the MAX_SEARCH_LIMIT constant.
//
// The runtime behaviour is pinned by McpResourceTest
// (runQueryZeroLimitResolvesToDefault, runQueryNegativeLimitResolvesToDefault,
// runQueryNonNumericLimitIsRejectedAsInvalidParams) and McpSessionStoreTest
// (aCallerAtTheCapShedsTheirOwnSessionsFirst,
// globalCapStillBackstopsACallerWithNoOwnSessions, the injected-clock sweep
// test), executed by `mvn verify` in CI. This file is a source-level guard in
// the acceptance/2343 pattern: it proves the wiring exists and is red on the
// base branch (where the limit still resolved to the maximum, eviction was
// global-first, the sweep test slept, and the javadoc sat on the constant).

import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const root = join(here, '..', '..');
const read = (p) => readFileSync(join(root, p), 'utf8');

// C1: invalid limit rejected; 0/negative -> default; huge -> clamped.
const mcpResource = read('saiku-core/saiku-web/src/main/java/org/saiku/web/rest/resources/mcp/McpResource.java');
const resolveLimit = mcpResource.split('private static int resolveRunQueryLimit')[1] ?? '';
assert.ok(resolveLimit, 'McpResource resolves the caller limit through resolveRunQueryLimit (saiku#2425)');
assert.ok(/InvalidArgsException\("Argument 'limit' must be an integer"\)/.test(resolveLimit), 'a non-numeric limit is rejected as a malformed argument (InvalidArgsException), not silently resolved to the maximum');
assert.ok(/requested <= 0\) return RUN_QUERY_DEFAULT_LIMIT/.test(resolveLimit), '0 or a negative limit falls back to the DEFAULT (100), never to the maximum');
assert.ok(/Math\.min\(requested, RUN_QUERY_MAX_LIMIT\)/.test(resolveLimit), 'a limit above the maximum is still clamped to RUN_QUERY_MAX_LIMIT');
assert.ok(!/asInt\(0\)/.test(mcpResource.split('resolveRunQueryLimit')[0].split('copy.remove("format")')[1] ?? ''), 'the run_query/preview_query limit is no longer resolved with node.asInt(0)');
assert.ok(/runQueryNonNumericLimitIsRejectedAsInvalidParams/.test(read('saiku-core/saiku-web/src/test/java/org/saiku/web/rest/resources/mcp/McpResourceTest.java')), 'McpResourceTest pins the invalid-limit rejection (runQueryNonNumericLimitIsRejectedAsInvalidParams)');

// C2: per-principal eviction first, global backstop second.
const store = read('saiku-core/saiku-web/src/main/java/org/saiku/web/rest/resources/mcp/McpSessionStore.java');
const createBody = store.split('public synchronized String create(')[1] ?? '';
assert.ok(createBody, 'McpSessionStore.create exists');
const ownFirst = createBody.indexOf('evictLeastRecentlyActive(principal)');
const backstop = createBody.indexOf('evictLeastRecentlyActive(null)');
assert.ok(ownFirst >= 0 && backstop > ownFirst, 'create sheds the caller\'s OWN least-recently-active sessions first and keeps the global eviction only as the later backstop');
assert.ok(/LongSupplier clock/.test(store), 'McpSessionStore takes an injectable clock so tests can advance time deterministically');

// C3: the sweep test advances an injected clock instead of sleeping.
const storeTest = read('saiku-core/saiku-web/src/test/java/org/saiku/web/rest/resources/mcp/McpSessionStoreTest.java');
const sweepTest = (storeTest.split('untouchedIdleSessionsAreSweptOnTouchOfAnotherId')[1] ?? '').split(/\n    @Test|\n    \/\*/)[0] ?? '';
assert.ok(sweepTest, 'McpSessionStoreTest keeps the sweep test (untouchedIdleSessionsAreSweptOnTouchOfAnotherId)');
assert.ok(!/Thread\.sleep/.test(sweepTest.replace(/\/\/[^\n]*/g, '')), 'the sweep test advances the injected clock deterministically instead of sleeping around it (no wall-clock margin)');
assert.ok(/new McpSessionStore\([^)]*\) -> [^)]*\)/.test(storeTest) || /\(\) -> now\[0\]/.test(storeTest), 'McpSessionStoreTest constructs the store with an injected LongSupplier clock');
assert.ok(/aCallerAtTheCapShedsTheirOwnSessionsFirst/.test(storeTest), 'McpSessionStoreTest pins per-principal eviction (aCallerAtTheCapShedsTheirOwnSessionsFirst)');
assert.ok(/globalCapStillBackstopsACallerWithNoOwnSessions/.test(storeTest), 'McpSessionStoreTest pins the global backstop (globalCapStillBackstopsACallerWithNoOwnSessions)');

// C4: the searchMembers javadoc sits directly above the method again.
const olapAi = read('saiku-core/saiku-service/src/main/java/org/saiku/service/olap/ai/OlapAiCubeMetadataService.java');
const before = olapAi.split('public List<SimpleCubeElement> searchMembers(')[0] ?? '';
assert.ok(before, 'OlapAiCubeMetadataService.searchMembers exists');
const javadocStart = before.lastIndexOf('/**');
const javadoc = before.slice(javadocStart);
assert.ok(/Member search for a level/.test(javadoc), 'the searchMembers javadoc documents searchMembers again (not the MAX_SEARCH_LIMIT constant)');
assert.ok(!/\*/.test(before.slice(javadocStart + 3).split('*/')[1] ?? ''), 'no member declaration sits between the javadoc and searchMembers');

console.log('acceptance/2425: invalid MCP limit rejected, per-principal eviction first, injected-clock sweep test, searchMembers javadoc restored');
