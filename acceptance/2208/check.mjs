// Acceptance spec for spiculedata/saiku#2208: the required `ci / flake-policy tests`
// job must run the root report-tool tests (scripts/*.test.mjs) as well as
// .github/scripts/*.test.mjs, so a regression in auto-qa-tuner or pr-metrics
// fails the aggregate `ci` check. Text-based: reads ci.yml's flake-policy job.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..', '..');
const lines = readFileSync(join(root, '.github', 'workflows', 'ci.yml'), 'utf8').split('\n');
const start = lines.findIndex((l) => l === '  flake-policy:');
assert.ok(start >= 0, 'ci.yml has a flake-policy job');
let end = lines.length;
for (let i = start + 1; i < lines.length; i += 1) {
  if (/^ {2}[\w-]+:\s*$/.test(lines[i])) { end = i; break; }
}
const block = lines.slice(start, end).join('\n');
try {
  assert.match(block, /node --test [^\n]*"\.github\/scripts\/\*\.test\.mjs"/, 'C1: .github/scripts tests still run');
  assert.match(block, /node --test [^\n]*"scripts\/\*\.test\.mjs"/, 'C1: the root scripts/*.test.mjs report-tool tests run in the required job');
  assert.doesNotMatch(block, /\bif:/, 'C2: the step is never skipped by a condition');
} catch (err) {
  console.error(err.message);
  process.exit(1);
}
process.stdout.write('acceptance/2208: the required flake-policy job runs the root report-tool tests\n');
