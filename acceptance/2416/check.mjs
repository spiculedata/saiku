// The acceptance spec for spiculedata/saiku#2416, run by
// `node .github/scripts/acceptance-runner.mjs run --dir acceptance/2416`.
//
// #2416 is the security-scan workflow going red on dependency advisories. The
// picomatch half (GHSA-fc5q-39xc-vjpf) was resolved outside the repository:
// GitHub withdrew the advisory on 2026-11-18 as "not a security issue", the
// npm registry dropped it, and the `npm audit (saiku-ui, production deps)` job
// is green again — no lockfile change is wanted (the maintainer-approved
// direction A keeps the audit strict; there is still no patched picomatch).
// What kept `osv-scanner (Java and npm lockfiles)` red is a Python finding the
// same job surfaces: examples/mcp-agent/python/requirements.txt declares only
// `mcp>=1.9.0`, whose dependency tree resolves python-multipart 0.0.9, which
// carries PYSEC-2026-1851/1852/3036-3041 (GHSA-59g5-xgcq-4qw3,
// GHSA-wp53-j4wj-2cfg, GHSA-5rvq-cxj2-64vf, GHSA-6jv3-5f52-599m,
// GHSA-mj87-hwqh-73pj, GHSA-pp6c-gr5w-3c5g, GHSA-v9pg-7xvm-68hf,
// GHSA-vffw-93wf-4j4q). The fix pins python-multipart>=0.0.31 directly, the
// highest fixed version across all eight advisories, so the resolver can no
// longer pick the vulnerable 0.0.9.
//
// This is CI tooling, so there is no endpoint to call: the contract is that
// the requirements file itself carries a direct python-multipart constraint
// that clears every known advisory, which is what turns the scan green and
// keeps it green even if `mcp` later relaxes its own lower bound.
// Exit non-zero on the first broken clause, with the reason on stderr, so the
// runner's "exit code" detail says what broke.

import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const requirementsPath = join(here, '..', '..', 'examples', 'mcp-agent', 'python', 'requirements.txt');

// 0.0.31 is the highest "fixed version" the eight advisories list; anything
// below it leaves at least PYSEC-2026-3040 (GHSA-v9pg-7xvm-68hf) open.
const MIN_SAFE = [0, 0, 31];

/** Compare dotted numeric versions: -1, 0 or 1. */
function compareVersion(a, b) {
  const pa = a.split('.').map((n) => Number.parseInt(n, 10));
  const pb = b.split('.').map((n) => Number.parseInt(n, 10));
  const len = Math.max(pa.length, pb.length);
  for (let i = 0; i < len; i++) {
    const x = pa[i] ?? 0;
    const y = pb[i] ?? 0;
    if (x !== y) return x < y ? -1 : 1;
  }
  return 0;
}

const lines = readFileSync(requirementsPath, 'utf8')
  .split('\n')
  .map((line) => line.trim())
  .filter((line) => line.length > 0 && !line.startsWith('#'));

// C1: the file pins python-multipart directly, so the resolved version cannot
// silently fall back to the vulnerable transitive 0.0.9.
const pins = lines.filter((line) => /^python-multipart\b/i.test(line));
if (pins.length === 0) {
  console.error(
    'C1 FAILED: examples/mcp-agent/python/requirements.txt does not pin python-multipart; ' +
      'the transitive tree resolves 0.0.9, which carries PYSEC-2026-1851/1852/3036-3041 ' +
      'and keeps the security-scan osv-scanner job red.'
  );
  process.exit(1);
}

// C2: the pin's minimum is at or above the highest fixed version of the eight
// advisories, so every finding is resolved.
const pin = pins[0];
const match = pin.match(/^python-multipart\s*(>=|==|~=|>)\s*([0-9]+(?:\.[0-9]+)*)/i);
if (!match) {
  console.error(
    `C2 FAILED: the python-multipart entry "${pin}" carries no lower-bound version ` +
      '(only >=, ==, ~= or > constraints clear the advisories).'
  );
  process.exit(1);
}
const [, comparator, version] = match;
// `>X` only clears every advisory once X itself is at least 0.0.30 (the next
// resolvable version, 0.0.31, is the highest fixed version listed); the other
// comparators need the bound itself at or above 0.0.31.
const minLowerBound = comparator === '>' ? '0.0.30' : MIN_SAFE.join('.');
if (compareVersion(version, minLowerBound) < 0) {
  console.error(
    `C2 FAILED: python-multipart lower bound ${comparator}${version} does not clear every advisory; ` +
      `the eight findings need >=${MIN_SAFE.join('.')} (0.0.31 is the highest fixed version listed).`
  );
  process.exit(1);
}
console.log(`OK: ${pin} clears PYSEC-2026-1851/1852/3036-3041 (all fixed by 0.0.31).`);
