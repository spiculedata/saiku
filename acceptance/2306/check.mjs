// The acceptance spec for spiculedata/saiku#2306, run by
// `node .github/scripts/acceptance-runner.mjs run --dir acceptance/2306`.
//
// #2306 is weekly-report tooling, so there is no endpoint to call: the contract
// is that `.github/workflows/quality-report.yml`'s UI job runs the
// already-implemented `coverage:all` command with Playwright Chromium available,
// publishes both LCOV files plus their provenance and `comparison.json` as one
// artifact, and reports a failed or skipped measurement as unavailable — a
// report-only change, never a gate (saiku#2098: the dashboard is a report, not a
// gate; the gates live in ci.yml).
//
// Exit non-zero on the first broken clause, with the reasons on stderr, so the
// runner's "exit code" detail says what broke.

import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));

/** The text of quality-report.yml's `ui` job (between two top-level job keys). */
function uiJob() {
  const lines = readFileSync(join(here, '..', '..', '.github', 'workflows', 'quality-report.yml'), 'utf8').split('\n');
  const start = lines.findIndex((line) => line === '  ui:');
  assert.ok(start >= 0, 'quality-report.yml has a `ui` job');
  let end = lines.length;
  for (let i = start + 1; i < lines.length; i += 1) {
    if (/^ {2}[a-z][\w-]*:\s*$/.test(lines[i])) {
      end = i;
      break;
    }
  }
  return lines.slice(start, end).filter((line) => !line.trim().startsWith('#')).join('\n');
}

/** The block of one named step inside a job's YAML text. */
function stepBlock(job, name) {
  const lines = job.split('\n');
  const start = lines.findIndex((line) => line.trimEnd() === `      - name: ${name}`);
  assert.ok(start >= 0, `the ui job has a step "${name}"`);
  let end = lines.length;
  for (let i = start + 1; i < lines.length; i += 1) {
    if (/^      - \S/.test(lines[i])) {
      end = i;
      break;
    }
  }
  return lines.slice(start, end).join('\n');
}

const failures = [];
const claim = async (id, fn) => {
  try {
    await fn();
  } catch (err) {
    failures.push(`${id}: ${err.message}`);
  }
};

// C1 - the UI job installs Playwright Chromium, then runs npm run coverage:all
// only when that install succeeded; neither step can fail the report.
await claim('C1', () => {
  const job = uiJob();
  const chromium = stepBlock(job, 'Install Playwright Chromium for UI coverage');
  assert.match(chromium, /npx playwright install --with-deps chromium/, 'Chromium is installed with its system dependencies');
  assert.match(chromium, /continue-on-error: true/, 'a failed install is a row in the report, not an absent report');

  const coverage = stepBlock(job, 'Capture UI unit and mocked-browser line coverage');
  assert.match(coverage, /npm run coverage:all/, 'the already-implemented unit + browser + compare command is what runs');
  assert.match(coverage, /if: steps\.chromium\.outcome == 'success'/, 'coverage only runs when Chromium is available');
  assert.match(coverage, /continue-on-error: true/, 'coverage collection stays report-only, never a CI gate');
});

// C2 - a successful run publishes one artifact with both suites' LCOV and
// provenance plus the same-revision comparison.
await claim('C2', () => {
  const job = uiJob();
  const upload = stepBlock(job, 'Upload UI line coverage');
  assert.match(upload, /uses: actions\/upload-artifact@[0-9a-f]{40}/, 'the upload action is pinned to a full commit SHA');
  assert.match(upload, /name: quality-ui-line-coverage/, 'one artifact holds the whole measurement');
  assert.match(upload, /if-no-files-found: error/, 'a silent empty artifact is an error, not a clean-looking report');
  for (const path of [
    'saiku-ui/coverage/unit/lcov.info',
    'saiku-ui/coverage/unit/provenance.json',
    'saiku-ui/coverage/browser/lcov.info',
    'saiku-ui/coverage/browser/provenance.json',
    'saiku-ui/coverage/comparison.json'
  ]) {
    assert.match(upload, new RegExp(`${path}(?:\\s|$)`), `the artifact carries ${path}`);
  }
  assert.match(upload, /if: steps\.coverage\.outcome == 'success'/, 'nothing is uploaded when the run failed — the row says unavailable instead');
});

// C3 - a failed or skipped coverage run renders as unavailable, never as zero
// coverage, and a successful one reports the compared line count.
await claim('C3', () => {
  const job = uiJob();
  const render = stepBlock(job, 'Render UI quality report');
  assert.match(render, /COVERAGE_RESULT: \$\{\{ steps\.coverage\.outcome \}\}/, 'the render sees the coverage outcome');
  assert.match(render, /coverage\/comparison\.json/, 'the compared-line count comes from comparison.json');
  assert.doesNotMatch(render, /coverage .*0 %|coverage: 0/, 'unavailability is never conflated with measured zero coverage');
  assert.match(render, /unavailable — see coverage step log/, 'a failed or skipped run says so');
  assert.match(render, /quality-ui-line-coverage/, 'a successful run names the artifact to fetch');
});

if (failures.length > 0) {
  process.stderr.write(`${failures.join('\n')}\n`);
  process.exit(1);
}
process.stdout.write('acceptance/2306: the weekly UI job runs coverage:all, publishes the comparable unit+browser measurement, and reports a missing one as unavailable\n');
