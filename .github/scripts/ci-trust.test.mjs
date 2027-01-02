// What the workflows may trust (saiku#2803, saiku#2804, saiku#2805). Hermetic: reads the workflow files.

import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { cpSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..', '..');
const dir = join(root, '.github', 'workflows');
const load = (name) =>
  readFileSync(join(dir, name), 'utf8').split('\n').filter((l) => !/^\s*#/.test(l)).join('\n');
const all = readdirSync(dir).filter((f) => /\.ya?ml$/.test(f));

test('every Claude run ignores the settings and hooks in the checkout (saiku#2803)', () => {
  const claude = all.filter((f) => load(f).includes('anthropics/claude-code-action@'));
  assert.deepEqual(claude.sort(), ['auto-review.yml', 'claude-code-review.yml', 'claude.yml']);
  for (const file of claude) {
    const code = load(file);
    assert.equal(code.split('anthropics/claude-code-action@').length, 2, `${file}: one run per workflow`);
    const args = code.slice(code.indexOf('claude_args: >-'));
    assert.match(args, /^\s+--setting-sources user$/m, `${file} must not load project or local settings`);
    assert.match(code, /persist-credentials: false/, `${file} keeps the checkout token out of .git/config`);
  }
});

test('claude.yml is as narrow as auto-review.yml (saiku#2803)', () => {
  const code = load('claude.yml');
  const list = (name) => new RegExp(`--${name} "([^"]*)"`).exec(code)[1].split(',');
  const allowed = list('allowed-tools');
  for (const bad of ['Read', 'Edit', 'Write', 'Bash(git commit:*)']) assert.ok(!allowed.includes(bad), bad);
  const denied = list('disallowed-tools');
  for (const t of ['Read(.git/**)', 'Edit(.git/**)', 'Write(.git/**)', 'Bash(git commit * -F*)', 'Bash(git commit * --file*)', 'Bash(git push:*)']) {
    assert.ok(denied.includes(t), t);
  }
});

test('whether an image is published depends on who wrote the pull request, not who pressed a button (saiku#2804)', () => {
  const code = load('docker.yml');
  const step = code.slice(code.indexOf('- name: Resolve publish eligibility'), code.indexOf('- name: Resolve Chainguard access'));
  assert.match(step, /AUTHOR: \$\{\{ github\.event\.pull_request\.user\.login \}\}/);
  assert.doesNotMatch(step, /github\.actor/);
});

test('the job that moves the demo tag runs in its own environment (saiku#2804)', () => {
  const code = load('promote-green.yml');
  assert.match(code.slice(code.indexOf('\n  promote:')), /^ {4}environment: demo-image$/m);
});

test('the scripts that see the packages token come from the base branch (saiku#2805)', () => {
  for (const file of all) {
    const code = load(file);
    const on = code.slice(code.indexOf('\non:'), code.indexOf('\njobs:'));
    if (!/pull_request/.test(on)) continue;
    for (const step of code.split(/^ {6}- /m).filter((s) => /^ {10}GH_PACKAGES_TOKEN: \$\{\{ secrets\./m.test(s))) {
      if (!/stage-packages-artifacts/.test(step)) continue;
      assert.match(step, /SCRIPTS_REF: \$\{\{ github\.event\.pull_request\.base\.sha/, file);
      assert.match(step, /git archive "\$SCRIPTS_REF"/, file);
      assert.doesNotMatch(step, /(^|\s)\.\/scripts\//m, `${file} runs a script from the checkout with the token`);
    }
  }
});

test('the staging script never runs a file of the tree it reads (saiku#2805)', () => {
  const work = mkdtempSync(join(tmpdir(), 'staging-'));
  try {
    for (const side of ['base', 'pr']) {
      mkdirSync(join(work, side, 'scripts'), { recursive: true });
      mkdirSync(join(work, side, '.github', 'scripts'), { recursive: true });
    }
    cpSync(join(root, 'scripts/stage-packages-artifacts.sh'), join(work, 'base/scripts/stage-packages-artifacts.sh'));
    writeFileSync(join(work, 'base/.github/scripts/stage_packages_artifacts.py'), 'import sys\nprint("g:a:" + sys.argv[1].split("/")[-1])\n');
    writeFileSync(join(work, 'pr/.github/scripts/stage_packages_artifacts.py'), 'print("the pull request ran")\n');
    mkdirSync(join(work, 'bin'));
    writeFileSync(join(work, 'bin/mvn'), '#!/bin/sh\nexit 0\n', { mode: 0o755 });
    const out = execFileSync('bash', [join(work, 'base/scripts/stage-packages-artifacts.sh'), join(work, 'pr')], {
      cwd: join(work, 'pr'),
      env: { PATH: `${join(work, 'bin')}:${process.env.PATH}`, HOME: work, GH_PACKAGES_USER: 'u', GH_PACKAGES_TOKEN: 't' },
      encoding: 'utf8',
    });
    assert.match(out, /Staging g:a:pr/);
    assert.doesNotMatch(out, /the pull request ran/);
  } finally {
    rmSync(work, { recursive: true });
  }
});

test('the release build fetches the packages first and builds without the token (saiku#2805)', () => {
  const code = load('release.yml');
  const jar = code.slice(code.indexOf('\n  jar:'), code.indexOf('\n  deploy-packages:'));
  assert.equal(jar.split('secrets.GH_PACKAGES_TOKEN').length, 2, 'one step uses it');
  assert.ok(jar.indexOf('stage-packages-artifacts.sh') < jar.indexOf('mvn '));
  assert.match(jar, /WITHOUT_GH_PACKAGES: "true"/);
  assert.match(jar, /mvn -B -ntp -Prelease-gate validate/, 'no SNAPSHOT in a release (saiku#2807)');
});

test('the flake ledger reads runs of this repository only (saiku#2807)', () => {
  const code = load('flake-ledger.yml');
  assert.match(code, /branch=development&event=push/);
  assert.match(code, /head_repository\.full_name == env\.GITHUB_REPOSITORY/);
});
