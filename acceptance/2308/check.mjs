// Acceptance spec for spiculedata/saiku#2308, run by the shared
// acceptance-spec runner (`command` spec, exit non-zero with the reason on
// stderr).
//
// #2308 asks that the Maven CI job retain the JaCoCo evidence it already
// produces — per-module jacoco.exec plus the site XML/CSV reports — as a
// downloadable `java-coverage` artifact, so the coverage-gate percentages can
// be independently audited at statement/line granularity and the raw
// unit/integration execution data from a revision can be combined later.
//
// This check pins the exact step in .github/workflows/ci.yml: placed after the
// coverage-floor verification it audits, running `if: always()` (red builds
// are exactly when the evidence is needed), using the SHA-pinned
// actions/upload-artifact with the three path globs, a 30-day retention and a
// warn (not fail) when a run produced no files. On the base branch the step
// does not exist, so this spec is red there and green on the PR — the
// red-on-base proof the gate requires.

import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const root = join(here, '..', '..');
const text = readFileSync(join(root, '.github', 'workflows', 'ci.yml'), 'utf8');

// Locate named steps in the whole workflow (no YAML dependency in the bare
// runner): a step starts with `      - name: <title>` at the Maven job's step
// indent, and its body is the following more-indented lines.
const lines = text.split('\n').filter((l) => !/^\s*#/.test(l) && l.trim() !== '');
const stepIndex = (title, why) => {
  const i = lines.findIndex((l) => new RegExp(`^ {6}- name: ${title}\\s*$`).test(l));
  assert.ok(i >= 0, why);
  return i;
};
const stepBody = (start) => {
  const body = [];
  for (const line of lines.slice(start + 1)) {
    if (/^ {8,}/.test(line)) body.push(line);
    else break;
  }
  return body.join('\n');
};

// C1: the evidence upload step exists.
const up = stepIndex(
  'Upload Java coverage evidence',
  'C1: a "Upload Java coverage evidence" step exists in the Maven job',
);
const body = stepBody(up);

// C1: it runs even when the build red, and is SHA-pinned to upload-artifact.
assert.match(body, /if:\s*always\(\)/, 'C1: the upload runs with if: always()');
assert.match(
  body,
  /uses:\s*actions\/upload-artifact@cf430e030ddbb5b0abf93d22962f4752f3646cd9/,
  'C1: the upload is SHA-pinned to actions/upload-artifact',
);

// C1: the artifact carries the raw execution data and both site reports.
for (const path of ['**/target/jacoco.exec', '**/target/site/jacoco/jacoco.xml', '**/target/site/jacoco/jacoco.csv']) {
  assert.ok(body.includes(path), `C1: the artifact includes ${path}`);
}

// C1: 30-day retention; a run with no files warns instead of failing.
assert.match(body, /retention-days:\s*30/, 'C1: retention is 30 days');
assert.match(body, /if-no-files-found:\s*warn/, 'C1: no-files is a warning, not a failure');

// C1: the artifact is named java-coverage and is uploaded after the floors
// are verified — the evidence audits the gate in the same run.
assert.match(body, /name:\s*java-coverage/, 'C1: the artifact is named java-coverage');
const floors = stepIndex(
  'Verify coverage floors \\(saiku#2011\\)',
  'C1: a "Verify coverage floors" step exists to audit',
);
assert.ok(up > floors, 'C1: the evidence upload happens after the coverage floors are verified');
// ...in the same job: no job-level key (2-space indent) between the two steps.
const between = lines.slice(floors + 1, up);
assert.ok(
  !between.some((l) => /^ {0,4}\S/.test(l)),
  'C1: the upload step sits in the same job as the floors verification',
);

process.stdout.write(
  'acceptance/2308: java-coverage artifact (jacoco.exec + site XML/CSV) is uploaded after the floors verification, always, SHA-pinned, 30-day retention\n',
);
