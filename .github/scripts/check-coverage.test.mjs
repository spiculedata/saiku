// Tests for the coverage gate (scripts/check-coverage.sh, saiku#2011), added
// by saiku#2201. The gate is shell, so these tests execute it: each one builds
// a throwaway tree holding a copy of the real script, a .coverage-thresholds.json
// and small fixture JaCoCo CSVs, then runs the copy. The script's own
// `cd "$(dirname "$0")/.."` makes the fixture tree the root it reads, so no
// checkout state is touched. Run: `node --test .github/scripts/` (the
// `ci / flake-policy tests` job globs this directory).

import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { copyFileSync, mkdirSync, mkdtempSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const gate = join(here, '..', '..', 'scripts', 'check-coverage.sh');

/**
 * A throwaway gate tree: the real script, a thresholds file and one fixture
 * JaCoCo CSV per module. A null CSV builds the module without a report.
 * `floors` maps module name to its floor percentage, `csvs` to its CSV (or null).
 */
function gateTree(floors, csvs) {
  const root = mkdtempSync(join(tmpdir(), 'check-coverage-test-'));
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

test('a raw ratio just below the floor fails even though its two-decimal display rounds to the floor', () => {
  // 49999 / 100000 is 49.999%, displayed as 50.00 — saiku#2201: must not pass.
  const { status, output } = run(
    gateTree({ 'saiku-core/saiku-service': 50 }, { 'saiku-core/saiku-service': csv(50001, 49999) }),
  );
  assert.notEqual(status, 0, `the gate must fail: ${output}`);
  assert.match(output, /below floor/, `the failure names the floor: ${output}`);
  assert.match(output, /50\.00%/, `the display still formats to two decimals: ${output}`);
});

test('a ratio exactly at the floor passes', () => {
  const { status, output } = run(
    gateTree({ 'saiku-core/saiku-service': 50 }, { 'saiku-core/saiku-service': csv(50000, 50000) }),
  );
  assert.equal(status, 0, `exact floor passes: ${output}`);
});

test('a ratio above the floor passes', () => {
  const { status, output } = run(
    gateTree({ 'saiku-core/saiku-service': 50 }, { 'saiku-core/saiku-service': csv(39999, 60001) }),
  );
  assert.equal(status, 0, `above-floor ratio passes: ${output}`);
});

test('a module whose JaCoCo report is missing fails', () => {
  const { status, output } = run(
    gateTree({ 'saiku-core/saiku-service': 50 }, { 'saiku-core/saiku-service': null }),
  );
  assert.notEqual(status, 0, `the gate must fail: ${output}`);
  assert.match(output, /No JaCoCo report/, `the failure names the missing report: ${output}`);
});
