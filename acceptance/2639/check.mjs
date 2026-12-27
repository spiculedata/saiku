// The acceptance spec for spiculedata/saiku#2639, run by
// `node .github/scripts/acceptance-runner.mjs run --dir acceptance/2639`.
//
// #2639 is CI tooling, so there is no endpoint to call: the contract is that
// .github/workflows/pr-metrics.yml's concurrency group is keyed by the closing
// pull request's number (with a run-ID fallback) instead of github.ref. On a
// pull_request.closed event GitHub sets github.ref to the BASE branch, so with
// the old group two merged PRs into development shared one group and a later
// close event cancelled the earlier run before it could post the acceptance
// comment. This check exits non-zero with the broken clause on stderr, so it is
// red on base (group: pr-metrics-${{ github.ref }}) and green on the fix.
//
// Ported in spirit from acceptance/2172.

import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const repoRoot = join(here, '..', '..');

const workflow = readFileSync(join(repoRoot, '.github', 'workflows', 'pr-metrics.yml'), 'utf8');

/** The text of the workflow's top-level concurrency block, comments stripped. */
function concurrencyBlock() {
  const lines = workflow.split('\n');
  const start = lines.findIndex((line) => line === 'concurrency:');
  assert.ok(start >= 0, 'pr-metrics.yml has a top-level concurrency block');
  let end = lines.length;
  for (let i = start + 1; i < lines.length; i += 1) {
    if (/^[^\s#]/.test(lines[i])) {
      end = i;
      break;
    }
  }
  return lines.slice(start, end).filter((line) => !line.trim().startsWith('#')).join('\n');
}

const failures = [];
const claim = (id, fn) => {
  try {
    fn();
  } catch (err) {
    failures.push(`${id}: ${err.message}`);
  }
};

// C1 — the group is keyed per pull request, with a run-ID fallback.
claim('C1', () => {
  const block = concurrencyBlock();
  assert.match(
    block,
    /group:\s*pr-metrics-\$\{\{ github\.event\.pull_request\.number \|\| github\.run_id \}\}/,
    'the concurrency group must be pr-metrics-${{ github.event.pull_request.number || github.run_id }} so two close events into the same base branch get separate groups (github.ref is the BASE branch on a closed event)',
  );
  assert.doesNotMatch(block, /group:[^\n]*github\.ref/, 'the group must not be keyed by github.ref');
});

// C2 — a newer event for the SAME pull request still supersedes the older run.
claim('C2', () => {
  const block = concurrencyBlock();
  assert.match(block, /cancel-in-progress:\s*true/, 'cancel-in-progress stays true for same-PR supersedes');
});

// C3 — scripts/pr-metrics.test.mjs fails if the group is reverted to github.ref.
claim('C3', () => {
  const test = readFileSync(join(repoRoot, 'scripts', 'pr-metrics.test.mjs'), 'utf8');
  assert.match(test, /pr-metrics\.yml/, 'the regression test reads the workflow file');
  assert.match(test, /concurrency/, 'the regression test asserts on the concurrency block');
  assert.match(test, /pull_request\.number \|\| github\.run_id|run_id/, 'the regression test pins the per-PR group key');
  assert.match(test, /github\.ref/, 'the regression test fails on a reverted github.ref group');
});

if (failures.length > 0) {
  process.stderr.write(`${failures.join('\n')}\n`);
  process.exit(1);
}
process.stdout.write('acceptance/2639: PR Metrics concurrency is keyed per pull request, so concurrent merged PRs cannot cancel each other\n');
