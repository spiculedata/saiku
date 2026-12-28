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
  return gateTreeRaw(JSON.stringify({ modules: floors }), csvs);
}

/**
 * A throwaway gate tree with the raw text of the thresholds file, for the
 * saiku#2460 error paths: an empty, unreadable or malformed file must fail the
 * gate, not check zero modules. `null` builds the tree without the file.
 */
function gateTreeRaw(thresholds, csvs) {
  const root = mkdtempSync(join(tmpdir(), 'check-coverage-test-'));
  mkdirSync(join(root, 'scripts'), { recursive: true });
  copyFileSync(gate, join(root, 'scripts', 'check-coverage.sh'));
  if (thresholds !== null) writeFileSync(join(root, '.coverage-thresholds.json'), thresholds);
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

// saiku#2460: an empty, missing, null or malformed threshold map used to leave
// the loop with nothing to check and exit 0 — silently disabling every Java
// line-coverage floor. The gate must fail instead of checking zero modules.

test('an empty modules map fails the gate', () => {
  const { status, output } = run(gateTreeRaw('{ "modules": {} }', {}));
  assert.notEqual(status, 0, `an empty map must fail the gate: ${output}`);
  assert.match(output, /nonempty/, `the failure names the empty map: ${output}`);
});

test('a null modules map fails the gate', () => {
  const { status, output } = run(gateTreeRaw('{ "modules": null }', {}));
  assert.notEqual(status, 0, `a null map must fail the gate: ${output}`);
  assert.match(output, /malformed|nonempty/, `the failure names the unreadable data: ${output}`);
});

test('a thresholds file without a modules key fails the gate', () => {
  const { status, output } = run(gateTreeRaw('{ "_": "comment only" }', {}));
  assert.notEqual(status, 0, `a missing modules key must fail the gate: ${output}`);
});

test('malformed JSON fails the gate', () => {
  const { status, output } = run(gateTreeRaw('{ not json', {}));
  assert.notEqual(status, 0, `malformed JSON must fail the gate: ${output}`);
  assert.match(output, /malformed/, `the failure names the malformed file: ${output}`);
});

test('a missing thresholds file fails the gate', () => {
  const { status, output } = run(gateTreeRaw(null, {}));
  assert.notEqual(status, 0, `a missing thresholds file must fail the gate: ${output}`);
  assert.match(output, /missing or unreadable/, `the failure names the missing file: ${output}`);
});

test('a floor that is not a number in (0, 100] fails the gate', () => {
  for (const floors of [{ 'saiku-core/saiku-service': '50' }, { 'saiku-core/saiku-service': 0 }, { 'saiku-core/saiku-service': 101 }]) {
    const { status, output } = run(gateTreeRaw(JSON.stringify({ modules: floors }), {}));
    assert.notEqual(status, 0, `a non-numeric or out-of-range floor must fail the gate: ${output}`);
  }
});
