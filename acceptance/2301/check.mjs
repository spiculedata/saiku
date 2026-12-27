// The acceptance spec for spiculedata/saiku#2301, run by
// `node .github/scripts/acceptance-runner.mjs run --dir acceptance/2301`.
//
// #2301 is CI tooling, so there is no endpoint to call: the contract is that the CLI
// entry point of .github/scripts/dependabot-automerge.mjs — the code that reads
// PR_TITLE, PR_LABELS and PR_FILES_FILE and writes eligible=true|false to
// GITHUB_OUTPUT — is verified at the workflow boundary, as a subprocess with real
// temporary input and output files.
//
// C1–C3 run the script itself, exactly the way the workflow runs it; they pass on
// base too, because the CLI already works. C4 is what makes this spec red on base:
// before #2301 the unit suite imported only the pure classifiers and never executed
// the CLI, so it carried no subprocess tests of the GITHUB_OUTPUT wiring.
//
// Exit non-zero on the first broken clause, with the reason on stderr, so the
// runner's "exit code" detail says what broke.

import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, readFileSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const root = join(here, '..', '..');
const script = join(root, '.github', 'scripts', 'dependabot-automerge.mjs');
const testFile = join(root, '.github', 'scripts', 'dependabot-automerge.test.mjs');

const pom = [{ filename: 'saiku-core/pom.xml', patch: '-<version>1.0.0</version>\n+<version>1.0.1</version>' }];

/** Run the CLI exactly as dependabot-automerge.yml does: env in, eligible= out. */
function runCli({ title, labels, files, filesContent }) {
  const dir = mkdtempSync(join(tmpdir(), 'acceptance-2301-'));
  const filesFile = join(dir, 'files.json');
  writeFileSync(filesFile, filesContent ?? JSON.stringify(files));
  const outputFile = join(dir, 'output.txt');
  writeFileSync(outputFile, '');
  const result = spawnSync(process.execPath, [script], {
    encoding: 'utf8',
    env: { ...process.env, PR_TITLE: title, PR_LABELS: labels, PR_FILES_FILE: filesFile, GITHUB_OUTPUT: outputFile },
  });
  return { status: result.status, stdout: result.stdout ?? '', output: readFileSync(outputFile, 'utf8') };
}

// C1 — an eligible single-package patch bump: exit 0, eligible=true on both surfaces.
{
  const run = runCli({ title: 'Bump foo from 1.0.0 to 1.0.1', labels: 'dependencies,maven', files: pom });
  assert.equal(run.status, 0, `C1: the CLI exited ${run.status} on an eligible bump\n${run.stdout}`);
  assert.match(run.stdout, /eligible=true/, 'C1: stdout must report eligible=true');
  assert.equal(run.output, 'eligible=true\n', 'C1: GITHUB_OUTPUT must carry exactly eligible=true');
}

// C2 — an ineligible bump (a major): exit 0, eligible=false on both surfaces.
{
  const run = runCli({ title: 'Bump foo from 1.0.0 to 2.0.0', labels: 'dependencies,maven', files: pom });
  assert.equal(run.status, 0, `C2: the CLI exited ${run.status} on an ineligible bump\n${run.stdout}`);
  assert.match(run.stdout, /eligible=false/, 'C2: stdout must report eligible=false');
  assert.equal(run.output, 'eligible=false\n', 'C2: GITHUB_OUTPUT must carry exactly eligible=false');
}

// C3 — malformed input: non-zero exit, no eligible result written.
{
  const run = runCli({ title: 'Bump foo from 1.0.0 to 1.0.1', labels: 'dependencies,maven', filesContent: '{not json' });
  assert.notEqual(run.status, 0, 'C3: malformed input must fail');
  assert.doesNotMatch(run.output, /eligible=/, 'C3: a failed run must not write an eligible result');
}

// C4 — the unit suite passes and carries CLI subprocess tests of the GITHUB_OUTPUT wiring.
{
  const text = readFileSync(testFile, 'utf8');
  assert.match(text, /GITHUB_OUTPUT/, 'C4: the test suite must exercise the GITHUB_OUTPUT wiring');
  assert.match(text, /spawnSync|execFileSync|spawn\(/, 'C4: the test suite must run the CLI as a subprocess');
  const run = spawnSync(process.execPath, ['--test', testFile], { encoding: 'utf8', cwd: root, env: process.env });
  assert.equal(
    run.status,
    0,
    `C4: node --test .github/scripts/dependabot-automerge.test.mjs exited ${run.status}:\n${run.stdout}${run.stderr}`
  );
}
