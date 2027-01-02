// Tests the body-matching patterns used by .github/workflows/issue-gate.yml. The workflow runs the
// same two patterns through grep; this test reads them out of the workflow so they cannot drift,
// then applies them with grep. Hermetic: no network. Run by `ci / flake-policy tests`.

import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..', '..');
const workflow = readFileSync(join(root, '.github', 'workflows', 'issue-gate.yml'), 'utf8');
const pattern = (name) => new RegExp(`^\\s+${name}='(.+)'$`, 'm').exec(workflow)[1];
const heading = pattern('heading');
const checklist = pattern('checklist');

const grep = (flags, expression, body) =>
  spawnSync('grep', [flags, expression], { input: `${body}\n` }).status === 0;
const hasCriteria = (body) => grep('-Eiq', heading, body) || grep('-Eq', checklist, body);

test('accepts an Acceptance criteria heading at any level and case', () => {
  assert.equal(hasCriteria('### Acceptance criteria\nit works'), true);
  assert.equal(hasCriteria('## ACCEPTANCE CRITERIA'), true);
  assert.equal(hasCriteria('intro\r\n#Acceptance Criteria\r\n'), true);
});

test('accepts a markdown task-list item', () => {
  assert.equal(hasCriteria('Do the thing\n- [ ] returns 200'), true);
  assert.equal(hasCriteria('  - [x] done check'), true);
  assert.equal(hasCriteria('* [X] star bullet'), true);
});

test('rejects bodies with neither, including look-alikes', () => {
  assert.equal(hasCriteria(''), false);
  assert.equal(hasCriteria('Please fix the bug soon.'), false);
  assert.equal(hasCriteria('We should state acceptance criteria later'), false);
  assert.equal(hasCriteria('- [] not a task item\n-[ ] missing space'), false);
});

test('the workflow keeps its safety shape', () => {
  const code = workflow.replace(/^\s*#.*$/gm, '');
  assert.match(code, /^permissions: \{\}$/m);
  assert.match(code, /issues: write/);
  assert.match(code, /timeout-minutes: 5/);
  assert.match(code, /github\.event\.label\.name == 'issue-approved'/);
  assert.match(code, /ISSUE_BODY: \$\{\{ github\.event\.issue\.body \}\}/);
  assert.doesNotMatch(code, /actions\/checkout/);
  assert.doesNotMatch(code, /^\s+uses:/m);
  const scripts = [...code.matchAll(/^( +)run: \|\n((?:\1 .*\n|\n)*)/gm)].map((m) => m[2]);
  assert.equal(scripts.length, 2);
  for (const script of scripts) assert.doesNotMatch(script, /\$\{\{/, 'no expression interpolation inside a script');
});

// saiku#2806: the approval is for the text as the maintainer read it.
const editedJob = workflow.slice(workflow.indexOf('\n  edited:'));
const editedScript = editedJob
  .slice(editedJob.indexOf('run: |\n') + 'run: |\n'.length)
  .replace(/^ {10}/gm, '');

function runEdited(permission) {
  const dir = mkdtempSync(join(tmpdir(), 'issue-gate-'));
  const log = join(dir, 'calls');
  writeFileSync(log, '');
  const answer = permission === null ? 'exit 1' : `echo ${permission}`;
  writeFileSync(join(dir, 'gh'), `#!/bin/sh\necho "$*" >> "${log}"\n[ "$1" = api ] && { ${answer}; }\nexit 0\n`, { mode: 0o755 });
  const run = spawnSync('bash', ['-e', '-c', editedScript], {
    env: { PATH: `${dir}:${process.env.PATH}`, GH_REPO: 'o/r', ISSUE_NUMBER: '7', EDITOR: 'someone' },
    encoding: 'utf8',
  });
  const calls = readFileSync(log, 'utf8');
  rmSync(dir, { recursive: true });
  assert.equal(run.status, 0, run.stderr);
  return calls;
}

test('the gate also runs on edits, for approved issues only, when the title or the body changed', () => {
  assert.match(workflow, /types: \[labeled, edited\]/);
  assert.match(editedJob, /contains\(github\.event\.issue\.labels\.\*\.name, 'issue-approved'\)/);
  assert.match(editedJob, /github\.event\.changes\.body != null \|\| github\.event\.changes\.title != null/);
});

test('an edit by someone without write access removes the label; a maintainer edit does not', () => {
  for (const permission of ['read', 'triage', 'none', null]) {
    assert.match(runEdited(permission), /issue edit 7 --remove-label issue-approved/, String(permission));
  }
  for (const permission of ['admin', 'maintain', 'write']) {
    assert.doesNotMatch(runEdited(permission), /remove-label/, permission);
  }
});
