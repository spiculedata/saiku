import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

// saiku#2632 — the model-ide e2e "Ossie completion refreshes when returning to an
// already-open datasource" failed intermittently with modelRequests ['A','A','B','A']:
// a second /discover/A/ossie-model request fired because the test (or a fast user)
// selects a datasource while onMount's mount-time load is still in flight; when that
// load settles, onMount re-reads the URL the click's goto() had already written
// (?open=ossie:A) and replays the auto-open — a duplicate fetch, goto and catalogue
// clear. The deep-link parameter must therefore be captured BEFORE onMount's first
// await, so only the URL at mount time can drive the auto-open. This check verifies
// the two determinism conditions of the issue:
//   C1 — the e2e asserts on the catalogue only after awaiting the mocked ossie-model
//        response, and never waits on a timeout;
//   C2 — the onMount deep-link read happens before the first await in the onMount body.

const root = join(dirname(fileURLToPath(import.meta.url)), '..', '..');

// --- C2: the deep-link capture precedes the async gap in onMount -------------
const page = readFileSync(
	join(root, 'saiku-ui/src/routes/admin/model-ide/+page.svelte'),
	'utf8'
);

const mountAt = page.indexOf('onMount(');
assert.notEqual(mountAt, -1, 'model-ide page still uses onMount for its initial load');

// Isolate the onMount callback body by brace matching from the first '{' after 'onMount('.
const bodyStart = page.indexOf('{', mountAt);
let depth = 0;
let bodyEnd = -1;
for (let i = bodyStart; i < page.length; i++) {
	const ch = page[i];
	if (ch === '{') depth++;
	else if (ch === '}') {
		depth--;
		if (depth === 0) {
			bodyEnd = i;
			break;
		}
	}
}
assert.notEqual(bodyEnd, -1, 'onMount callback body not found (unbalanced braces?)');
const onMountBody = page.slice(bodyStart, bodyEnd);

const readAt = onMountBody.indexOf("searchParams.get('open')");
assert.notEqual(
	readAt,
	-1,
	'onMount must still read the ?open deep-link parameter (it drives the auto-open at mount)'
);
const firstAwait = onMountBody.match(/\bawait\b/);
assert.notEqual(firstAwait, null, 'onMount callback is expected to await its initial load');
assert.ok(
	firstAwait !== null && readAt < onMountBody.indexOf(firstAwait[0]),
	`onMount reads the ?open deep-link AFTER its first await (offset ${readAt} vs ` +
		`${onMountBody.indexOf(firstAwait[0])}). A selection made while the mount load is in ` +
		'flight writes ?open= via goto(), and an onMount read that runs after the load replays ' +
		'that selection — the duplicate /discover request that makes the e2e flaky. Capture the ' +
		'parameter before the first await. (saiku#2632)'
);

const reads = page.split("searchParams.get('open')").length - 1;
assert.equal(
	reads,
	1,
	'the ?open deep-link must be read exactly once in the model-ide page — re-reading it ' +
		'after the async gap is the replay path this spec guards'
);

// --- C1: the e2e waits on the mocked response, never on a timeout ------------
const spec = readFileSync(join(root, 'saiku-ui/e2e/model-ide.spec.ts'), 'utf8');
assert.ok(
	spec.includes('/discover/${name}/ossie-model'),
	'the flaky e2e must await the mocked ossie-model response for the datasource it selects'
);
assert.ok(
	spec.includes('await response'),
	'the select helper must await the awaited response before asserting the editor/suggestions'
);
assert.doesNotMatch(
	spec,
	/waitForTimeout|page\.waitForTimeout/,
	'the e2e must wait on responses or UI state, never on a timeout (issue acceptance C1)'
);

process.stdout.write(
	'model-ide deep-link auto-open is captured before the mount load resolves, and the ' +
		'e2e asserts only after the mocked ossie-model response\n'
);
