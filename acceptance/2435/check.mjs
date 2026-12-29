// Acceptance spec for spiculedata/saiku#2435, run by the shared acceptance-spec
// runner (`command` spec: `node check.mjs`, exit non-zero with the reason on
// stderr).
//
// #2435: RequestPaths.pathWithinApplication percent-decodes the request path
// exactly once, so the tail handed to EmbedAuthFilter.parseTarget /
// parseAuthoringTarget is already the literal resource name. Both still ran
// URLDecoder.decode on it — a second decode, which also turns '+' into a
// space. A file or cube named "Sales + Margin" (sent by the embed client as
// "Sales%20%2B%20Margin" via encodeURIComponent) was compared against
// "Sales   Margin" and false-denied with EMBED_INVALID. No authz bypass — the
// resource is read from the pinned token — only false denials.
//
// The runtime behaviour is pinned by the named regression tests in
// EmbedAuthFilterTest (executed by `mvn verify` in CI, alongside every other
// unit test). This file is a source-level guard in the acceptance/2343
// pattern: it proves the second decode is gone, the single decode is still
// where it belongs, and the %2B-matches-plus regression tests ship and pin
// the 200 (not merely exist). On the base branch the filter still calls
// URLDecoder.decode and the tests are absent, so the spec is red there and
// green on the PR — the red-on-base proof the gate requires.

import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const root = join(here, '..', '..');
const read = (p) => readFileSync(join(root, p), 'utf8');

// C1: the embed filters must not decode the (already decoded) request path.
const filterSrc = read('saiku-core/saiku-web/src/main/java/org/saiku/web/security/embed/EmbedAuthFilter.java');
assert.ok(!/URLDecoder|percentDecode|urldecode/i.test(filterSrc), 'EmbedAuthFilter no longer percent-decodes the request path (RequestPaths already decoded it once — saiku#2435)');
assert.ok(/RequestPaths/.test(filterSrc), 'EmbedAuthFilter documents that RequestPaths decoded the path once');

// C2: the single decode stays in RequestPaths.
const requestPaths = read('saiku-core/saiku-web/src/main/java/org/saiku/web/security/RequestPaths.java');
assert.ok(/pathWithinApplication/.test(requestPaths), 'RequestPaths.pathWithinApplication still exists');
assert.ok(/decoded, normalised path within the application/.test(requestPaths), 'RequestPaths.pathWithinApplication still returns the once-decoded path (removing the decode instead of the duplicate would reintroduce the false denial)');

// C3: the query-path regression test pins a %2B path against a token pinned
// to a name containing a literal +, and asserts the request is admitted.
const filterTest = read('saiku-core/saiku-web/src/test/java/org/saiku/web/security/embed/EmbedAuthFilterTest.java');
const queryTest = filterTest.split('public void plus_in_name_survives_single_decode')[1] ?? '';
assert.ok(queryTest, 'EmbedAuthFilterTest ships plus_in_name_survives_single_decode (saiku#2435)');
assert.ok(/Sales \+ Margin\.saiku/.test(queryTest), 'the test pins the token to /homes/admin/Sales + Margin.saiku (a name containing a literal +)');
assert.ok(/Sales%20%2B%20Margin\.saiku/.test(queryTest), 'the test requests the path with %2B escaping (Sales%20%2B%20Margin.saiku)');
assert.ok(/assertEquals\(200, resp\.getStatus\(\)\)/.test(queryTest), 'the test asserts the %2B path is admitted (200), not false-denied with EMBED_INVALID');

// C4: the authoring cube ref regression test pins the same fix.
const authoringTest = filterTest.split('public void plus_in_authoring_cube_ref_survives_single_decode')[1] ?? '';
assert.ok(authoringTest, 'EmbedAuthFilterTest ships plus_in_authoring_cube_ref_survives_single_decode (saiku#2435)');
assert.ok(/Sales \+ Margin/.test(authoringTest), 'the authoring test pins the token to a cube ref containing a literal +');
assert.ok(/Sales%20%2B%20Margin/.test(authoringTest), 'the authoring test requests the cube ref with %2B escaping');
assert.ok(/assertEquals\(200, resp\.getStatus\(\)\)/.test(authoringTest), 'the authoring test asserts the %2B cube ref is admitted (200)');

console.log('acceptance/2435: the embed filters compare the once-decoded path byte-for-byte and the %2B-matches-plus regression tests pin the 200');
