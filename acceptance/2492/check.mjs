// Acceptance spec for spiculedata/saiku#2492, run by the shared
// acceptance-spec runner (`command` spec: `node check.mjs`, exit non-zero with
// the reason on stderr).
//
// #2492: four same-repo pull_request jobs (ci.yml build and dist, docker.yml
// build, release-prep.yml verify) handed GH_PACKAGES_TOKEN to Maven while
// building PR-controlled code, so a PR pom could exfiltrate the token through
// a build extension. Per the accepted design from saiku#2459 they now STAGE
// the GitHub Packages artifacts in a credentialed step that never runs Maven
// or npm lifecycle code over PR content, then build with no package
// credential.
//
// This file is a source-level guard in the acceptance/2343 pattern: it proves
// each workflow confines the credential to the staging step, that the staging
// script never runs a lifecycle goal over the checkout and removes the
// credentialed settings on exit, and that the secret-lifecycle gate's
// allow-list shrank by exactly the four repaired entries. On the base branch
// the staging script does not exist and the gate still lists the four jobs,
// so the spec is red there and green on the PR.

import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const root = join(here, '..', '..');
const read = (p) => readFileSync(join(root, p), 'utf8');

// Split a workflow file into step blocks (each "- name:" / "- uses:" starts a
// block; the env: lines that follow belong to it).
const steps = (yaml) => {
  const blocks = [];
  let current = null;
  for (const line of yaml.split('\n')) {
    if (/^\s+- (name|uses):/.test(line)) {
      current = line;
      blocks.push(current);
    } else if (current !== null) {
      current += '\n' + line;
      blocks[blocks.length - 1] = current;
    }
  }
  return blocks;
};

// C1: every GH_PACKAGES_TOKEN reference in each workflow is either the staging
// step's env, or one of the two accepted job-level BUILD_TOKEN handoffs to the
// external spiculedata/acceptance-spec run-specs/base-check callers (their
// gate entries stay until that repo grows a staging/build split).
const ciYml = read('.github/workflows/ci.yml');
const dockerYml = read('.github/workflows/docker.yml');
const releasePrep = read('.github/workflows/release-prep.yml');
for (const [name, yaml, expectedStaging] of [['ci.yml', ciYml, 2], ['docker.yml', dockerYml, 1], ['release-prep.yml', releasePrep, 1]]) {
  const stagingBlocks = steps(yaml).filter((b) => /GH_PACKAGES_TOKEN:/.test(b));
  for (const block of stagingBlocks) {
    assert.ok(/stage-packages-artifacts\.sh/.test(block), `${name}: GH_PACKAGES_TOKEN is confined to the 'Stage GitHub Packages artifacts' step (saiku#2492)`);
  }
  assert.ok(stagingBlocks.length === expectedStaging, `${name}: has ${expectedStaging} staging step(s) holding the credential (found ${stagingBlocks.length})`);
  const handoffs = (yaml.match(/BUILD_TOKEN:\s*\$\{\{\s*secrets\.GH_PACKAGES_TOKEN/g) ?? []).length;
  assert.ok(handoffs === (name === 'ci.yml' ? 2 : 0), `${name}: ${name === 'ci.yml' ? 'exactly the two external acceptance-spec BUILD_TOKEN handoffs may remain' : 'no BUILD_TOKEN handoff may remain'} (found ${handoffs})`);
  assert.ok((yaml.match(/- name: Stage GitHub Packages artifacts/g) ?? []).length >= 1, `${name}: carries a 'Stage GitHub Packages artifacts' step (saiku#2492)`);
  // saiku#2805: the script that sees the credential comes from the base commit, never from the pull request.
  for (const block of stagingBlocks) {
    assert.ok(/SCRIPTS_REF: \$\{\{ github\.event\.pull_request\.base\.sha \|\|/.test(block), `${name}: the staging script comes from the base commit`);
    assert.ok(/git archive "\$SCRIPTS_REF" scripts\/stage-packages-artifacts\.sh/.test(block) && /bash "\$RUNNER_TEMP\/staging\/scripts\/stage-packages-artifacts\.sh"/.test(block), `${name}: the staging step runs that copy of the script`);
    assert.ok(!/(?:run:|bash|sh)\s+\.?\/?scripts\/stage-packages-artifacts\.sh/.test(block), `${name}: the staging step never runs the script of the checkout`);
  }
}

// C2: the staging script never runs lifecycle goals over the checkout, and
// the credentialed settings live in a temp dir removed on exit.
const script = read('scripts/stage-packages-artifacts.sh');
assert.ok(script.length > 0, 'scripts/stage-packages-artifacts.sh exists');
assert.ok(/trap 'rm -rf "\$stage_dir"' EXIT/.test(script), 'the credentialed settings directory is removed on exit (trap), never persisted as ~/.m2/settings.xml');
assert.ok(!/settings\.xml\s*<<.*~\/\.m2|cat > ~\/\.m2\/settings\.xml/.test(script), 'no credentialed settings.xml is written to a persistent path');
assert.ok(/cd "\$stage_dir"/.test(script), 'mvn runs from the neutral temp directory, so no pom from the checkout is read while the credential is on disk');
assert.ok(/maven-dependency-plugin.*get/.test(script), 'the only Maven invocation is the resolution-only dependency:get goal');
const scriptCode = script.replace(/^\s*#.*$/gm, ''); // comments may name the design; only code counts
assert.ok(!/mvn [^\n]*(verify|package|install|clean|test|deploy|site)\b/.test(scriptCode), 'the staging script never runs a Maven lifecycle goal over the checkout');
assert.ok(!/\bnpm\b/.test(scriptCode), 'the staging script never runs npm lifecycle code');
const parser = read('.github/scripts/stage_packages_artifacts.py');
assert.ok(/import\s+xml\.etree\.ElementTree|from\s+xml\.etree\s+import/.test(parser), 'coordinates are parsed from the reactor poms as plain XML (no Maven, nothing from the tree executed)');

// C4: an unresolvable cross-org version is a hard error.
assert.ok(/sys\.exit\(1\)|SystemExit|raise\s+\w+Error/.test(parser), 'an unresolvable cross-org version hard-errors instead of staging an incomplete set');

// C3: the gate allow-list shrank by exactly the four repaired entries.
const gate = read('.github/scripts/test_ci_secret_lifecycle.py');
const allowed = gate.split('ALLOWED:')[1] ?? '';
assert.ok(allowed.length > 0, 'the secret lifecycle gate still declares ALLOWED');
for (const gone of ['"ci.yml:build"', '"ci.yml:dist"', '"docker.yml:build"', '"release-prep.yml:verify"']) {
  assert.ok(!allowed.includes(gone), `the gate allow-list no longer carries ${gone}`);
}
assert.ok(allowed.includes('"ci.yml:run-specs"') && allowed.includes('"ci.yml:spec-first"'), 'the two external-workflow entries remain until acceptance-spec grows a staging/build split');

console.log('acceptance/2492: PR builds stage the GitHub Packages artifacts in a credential-confined step and build PR content with no package credential; the gate allow-list shrank by the four repaired jobs');
