// Acceptance spec for spiculedata/saiku#2298, run by the shared
// acceptance-spec runner (`command` spec, exit non-zero with the reason on
// stderr).
//
// #2298 asks for hermetic fake-fetch tests over the CI feedback script's HTTP
// layer — createApi.json, send and paginate — which the existing suite never
// executed: pagination at 100 and 101 items (including a query string already
// present in the path), useful errors on non-2xx, null on 204, and the
// method / JSON body / Authorization header contract (and its omission when no
// token is set).
//
// Two proofs in one check:
//   1. The test file contains the required cases (red on the base branch,
//      where none of them exist — the red-on-base proof the gate requires).
//   2. The whole suite actually passes (`node --test`), so the new tests are
//      not just present but green, without any live GitHub request.

import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const root = join(here, '..', '..');
const testPath = join(root, '.github', 'scripts', 'ci-feedback.test.mjs');

let source;
try {
  source = readFileSync(testPath, 'utf8');
} catch (e) {
  process.stderr.write(`acceptance/2298: ${testPath} is unreadable: ${e.code} ${e.message}\n`);
  process.exit(1);
}

// Pagination: 100-item pages keep going, the first short batch stops the walk,
// and 101 total items arrive merged (per_page=100 added, page=n appended).
assert.match(source, /paginate.*100.*101|100 and 101/i, 'C1: a test covers pagination at 100 and 101 items');
assert.match(source, /per_page=100/, 'C1: the test pins the per_page=100 page size');
assert.match(source, /page=\d/, 'C1: the test pins the page parameter');
assert.match(source, /page=1\$|&page=3\$|\\?head_sha=/, 'C1: the test covers a path that already has a query string');

// Pagination: exactly 100 items with an empty next page stops at 100, not 101.
assert.match(source, /exactly 100|stops at exactly/i, 'C1: a test covers stopping at exactly 100 items');

// Failure handling: non-2xx surfaces a useful error; 204 returns null.
assert.match(source, /assert\.rejects/, 'C2: the tests assert rejections');
assert.match(source, /-> 404|status.*404|404/, 'C2: a non-2xx response surfaces its status in the error');
assert.match(source, /204/, 'C2: a 204 response returns null');

// Request contract: method, JSON body, Authorization header; and the header
// is omitted entirely when no token is set — all without a live request.
assert.match(source, /Authorization/, 'C3: the tests pin the authorization header');
assert.match(source, /Bearer |bearer /, 'C3: the authorization header is a Bearer token');
assert.match(source, /Content-Type/, 'C3: the tests pin the content type');
assert.match(source, /fetchImpl|fakeFetch|fake fetch/i, 'C3: the tests inject a fake fetch instead of a live GitHub request');
assert.match(source, /omit|Object\.hasOwn|undefined/, 'C3: the tests cover the no-token case');

// And the whole suite passes hermetically.
const run = spawnSync('node', ['--test', testPath], { cwd: root, encoding: 'utf8', timeout: 90_000 });
assert.equal(
  run.status,
  0,
  `C1/C2/C3: the ci-feedback suite passes under node --test\nstdout:\n${run.stdout?.slice(-2000)}\nstderr:\n${run.stderr?.slice(-2000)}`,
);

process.stdout.write(
  'acceptance/2298: ci-feedback.test.mjs covers paginate (100/101, short batch, empty next page), non-2xx/204 handling and the request contract, and the suite passes\n',
);
