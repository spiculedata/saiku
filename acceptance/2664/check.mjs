// Acceptance spec for spiculedata/saiku#2664: the required `ci / flake-policy tests`
// job must run scripts/agent-guard.test.sh, and ci-wiring.test.mjs must assert it,
// so a change to the agent guard's branch/DCO/file-write policy is checked by required CI.
import assert from 'node:assert/strict';
import { existsSync, readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..', '..');
const lines = readFileSync(join(root, '.github', 'workflows', 'ci.yml'), 'utf8').split('\n');
const start = lines.findIndex((l) => l === '  flake-policy:');
let end = lines.length;
for (let i = start + 1; i < lines.length; i += 1) {
  if (/^ {2}[\w-]+:\s*$/.test(lines[i])) { end = i; break; }
}
const block = start >= 0 ? lines.slice(start, end).join('\n') : '';
const wiring = readFileSync(join(root, '.github', 'scripts', 'ci-wiring.test.mjs'), 'utf8');
try {
  assert.ok(start >= 0, 'ci.yml has a flake-policy job');
  assert.ok(existsSync(join(root, 'scripts', 'agent-guard.test.sh')), 'scripts/agent-guard.test.sh exists');
  assert.match(block, /run: bash scripts\/agent-guard\.test\.sh/, 'C1: the flake-policy job runs the agent guard suite');
  assert.match(wiring, /bash scripts\\\/agent-guard\\\.test\\\.sh/, 'C2: ci-wiring.test.mjs asserts the guard suite stays wired');
} catch (err) {
  console.error(err.message);
  process.exit(1);
}
process.stdout.write('acceptance/2664: the agent guard suite runs in required CI and its wiring is asserted\n');
