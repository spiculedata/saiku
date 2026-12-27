// Acceptance check for spiculedata/saiku#2460: the coverage floor gate must
// fail on empty, unreadable or malformed threshold data and still compare real
// JaCoCo reports against valid floors. Runs scripts/check-coverage.sh inside a
// temporary sandbox repo (fixture thresholds + fixture jacoco.csv files); no
// network, no Maven.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { cpSync, mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..', '..');
const checker = join(root, 'scripts', 'check-coverage.sh');
const header = 'GROUP,PACKAGE,CLASS,INSTRUCTION_MISSED,INSTRUCTION_COVERED,BRANCH_MISSED,BRANCH_COVERED,LINE_MISSED,LINE_COVERED';
const csv = (covered, missed) => `${header}\nm,p,C,0,${covered * 10},0,0,${missed},${covered}\n`;

function run(thresholds, reports) {
  const dir = mkdtempSync(join(tmpdir(), 'acceptance-2460-'));
  try {
    mkdirSync(join(dir, 'scripts'));
    cpSync(checker, join(dir, 'scripts', 'check-coverage.sh'));
    if (thresholds !== undefined) writeFileSync(join(dir, '.coverage-thresholds.json'), thresholds);
    for (const [module, content] of Object.entries(reports)) {
      mkdirSync(join(dir, module, 'target', 'site', 'jacoco'), { recursive: true });
      writeFileSync(join(dir, module, 'target', 'site', 'jacoco', 'jacoco.csv'), content);
    }
    try {
      const stdout = execFileSync('bash', [join(dir, 'scripts', 'check-coverage.sh')], {
        cwd: dir, encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'],
      });
      return { status: 0, output: stdout };
    } catch (err) {
      return { status: err.status ?? 1, output: `${err.stdout ?? ''}${err.stderr ?? ''}` };
    }
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

// C1: every unreadable or empty threshold configuration fails the gate.
for (const [label, thresholds] of [
  ['empty modules map', '{ "modules": {} }'],
  ['no modules key', '{}'],
  ['null modules map', '{ "modules": null }'],
  ['malformed JSON', '{ not json'],
  ['missing file', undefined],
  ['non-numeric floor', '{ "modules": { "m": "80" } }'],
]) {
  const { status } = run(thresholds, {});
  assert.notEqual(status, 0, `C1: ${label} must fail the coverage gate`);
}

// C2a: a valid floor passes only when the report meets it.
assert.equal(
  run('{ "modules": { "m": 80 } }', { m: csv(80, 20) }).status, 0,
  'C2: a report at the floor passes',
);

// C2b: lower coverage fails.
{
  const { status, output } = run('{ "modules": { "m": 80 } }', { m: csv(79, 21) });
  assert.equal(status, 1, 'C2: a report below the floor fails');
  assert.match(output, /below floor 80%/);
}

// C2c: a missing report fails.
{
  const { status, output } = run('{ "modules": { "m": 80 } }', {});
  assert.equal(status, 1, 'C2: a gated module without a JaCoCo report fails');
  assert.match(output, /No JaCoCo report for m/);
}

console.log('ok');
