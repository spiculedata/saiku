// Acceptance spec for spiculedata/saiku#2201, run as a command spec (kind "ui")
// in this directory: `node check.mjs`.
//
// #2201 is the coverage gate's arithmetic, so there is no endpoint to call: the
// contract is that scripts/check-coverage.sh compares the unrounded JaCoCo line
// ratio against the module floor in .coverage-thresholds.json, keeping the
// two-decimal formatting for display only. 49.999% coverage displays as 50.00
// and must not pass a 50% floor.
//
// The gate is exercised against fixture trees built in a temp dir: the real
// scripts/check-coverage.sh is copied in, so the copy's `cd "$(dirname "$0")/.."`
// makes the fixtures the tree under test, without touching the checkout.
// Exit non-zero on the first broken clause, with the reason on stderr, so the
// runner's "exit code" detail says what broke.

import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { copyFileSync, mkdirSync, mkdtempSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const gate = join(here, '..', '..', 'scripts', 'check-coverage.sh');

/**
 * A throwaway gate tree: the real script, a thresholds file and one fixture
 * JaCoCo CSV per module. A null CSV builds the module without a report.
 * `floors` maps module name to its floor percentage, `csvs` to its CSV (or null).
 */
function gateTree(floors, csvs) {
  const root = mkdtempSync(join(tmpdir(), 'acceptance-2201-'));
  mkdirSync(join(root, 'scripts'), { recursive: true });
  copyFileSync(gate, join(root, 'scripts', 'check-coverage.sh'));
  writeFileSync(join(root, '.coverage-thresholds.json'), JSON.stringify({ modules: floors }));
  for (const [module, csv] of Object.entries(csvs)) {
    if (csv === null) continue; // missing-report fixture: no report on purpose
    const dir = join(root, module, 'target', 'site', 'jacoco');
    mkdirSync(dir, { recursive: true });
    writeFileSync(join(dir, 'jacoco.csv'), csv);
  }
  return root;
}

/** A minimal JaCoCo CSV; columns 8 and 9 are LINE_MISSED and LINE_COVERED. */
function csv(missed, covered) {
  const header =
    'GROUP,PACKAGE,CLASS,INSTRUCTION_MISSED,INSTRUCTION_COVERED,' +
    'BRANCH_MISSED,BRANCH_COVERED,LINE_MISSED,LINE_COVERED,' +
    'COMPLEXITY_MISSED,COMPLEXITY_COVERED,METHOD_MISSED,METHOD_COVERED\n';
  return `${header}m,p,C,0,0,0,0,${missed},${covered},0,0,0,0\n`;
}

/** Run the gate in a fixture tree; a non-zero exit is a result, not a throw. */
function run(root) {
  try {
    return {
      status: 0,
      output: execFileSync('bash', ['scripts/check-coverage.sh'], {
        cwd: root,
        encoding: 'utf8',
        stdio: ['ignore', 'pipe', 'pipe'],
      }),
    };
  } catch (err) {
    return { status: err.status, output: `${err.stdout ?? ''}${err.stderr ?? ''}` };
  }
}

const failures = [];
const claim = async (id, fn) => {
  try {
    await fn();
  } catch (err) {
    failures.push(`${id}: ${err.message}`);
  }
};

// C1 — 49.999% raw displays as 50.00 but is below a 50% floor: the gate must
// compare the unrounded ratio, so this fails, while the display keeps two decimals.
await claim('C1', () => {
  const { status, output } = run(gateTree({ 'saiku-core/saiku-service': 50 }, { 'saiku-core/saiku-service': csv(50001, 49999) }));
  assert.notEqual(status, 0, `the gate must fail: ${output}`);
  assert.match(output, /below floor/, `the failure names the floor: ${output}`);
  assert.match(output, /50\.00%/, `the display still formats to two decimals: ${output}`);
});

// C2 — ratios at and above the floor pass.
await claim('C2', () => {
  let run_ = run(gateTree({ 'saiku-core/saiku-service': 50 }, { 'saiku-core/saiku-service': csv(50000, 50000) }));
  assert.equal(run_.status, 0, `exact floor passes: ${run_.output}`);
  run_ = run(gateTree({ 'saiku-core/saiku-service': 50 }, { 'saiku-core/saiku-service': csv(39999, 60001) }));
  assert.equal(run_.status, 0, `above-floor ratio passes: ${run_.output}`);
});

// C3 — a module with no JaCoCo report fails with the missing-report error.
await claim('C3', () => {
  const { status, output } = run(gateTree({ 'saiku-core/saiku-service': 50 }, { 'saiku-core/saiku-service': null }));
  assert.notEqual(status, 0, `the gate must fail: ${output}`);
  assert.match(output, /No JaCoCo report/, `the failure names the missing report: ${output}`);
});

if (failures.length > 0) {
  console.error(failures.join('\n'));
  process.exit(1);
}
console.log('acceptance/2201: the coverage gate compares the unrounded ratio against the floor');
