// The acceptance spec for spiculedata/saiku#2397, run by
// `node .github/scripts/acceptance-runner.mjs run --dir acceptance/2397`.
//
// #2397 is CI tooling, so there is no endpoint to call. The contract is that
// scripts/check-licence-headers.sh finds the licence notice only in a file's
// LEADING comment block: a headerless file whose code merely contains
// licence-shaped words (license, licence, copyright, SPDX) must fail the gate,
// and every legitimate leading notice (Spicule, OSBI, Stoellberger, Pentaho
// EPL) must still pass. Each case builds a disposable Git repository, copies
// the script in unchanged and stages the probe files, exactly the reproduction
// the issue used. Exit non-zero on the first broken clause, with the reason on
// stderr, so the runner's "exit code" detail says what broke.

import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { cpSync, mkdtempSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'

// The runner executes command specs with the spec directory as cwd, and the
// code under test is the checkout that directory lives in (base or head).
const here = process.cwd();
const SCRIPT = join(here, '..', '..', 'scripts', 'check-licence-headers.sh')

const SPICULE = `/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package com.example;
`

const PENTAHO = `/*
// This software is subject to the terms of the Eclipse Public License v1.0
// Agreement, available at the following URL:
// http://www.eclipse.org/legal/epl-v10.html.
// You must accept the terms of that agreement to use this software.
//
// Copyright (C) 2007-2013 Pentaho and others
// All Rights Reserved.
*/
package mondrian.rolap;
`

/** A throwaway Git repo with the gate script and the given staged Java files. */
function repoWith(files) {
  const root = mkdtempSync(join(tmpdir(), 'acceptance-2397-'))
  cpSync(SCRIPT, join(root, 'check-licence-headers.sh'))
  mkdirSync(join(root, 'src'), { recursive: true })
  for (const [name, content] of Object.entries(files)) {
    writeFileSync(join(root, 'src', name), content)
  }
  spawnSync('git', ['init', '-q'], { cwd: root })
  spawnSync('git', ['add', '-A'], { cwd: root })
  return root
}

function verdict(root) {
  return spawnSync('bash', ['check-licence-headers.sh'], { cwd: root, encoding: 'utf8' })
}

const failures = [];
const claim = (id, fn) => {
  try {
    fn();
  } catch (err) {
    failures.push(`${id}: ${err.message}`);
  }
};

// C1 - licence-shaped words in code are not a licence notice.
claim('C1', () => {
  const probes = {
    'Field.java': 'package com.example;\n\nclass Probe {\n  String license = "missing header";\n}\n',
    'Licence.java': 'package com.example;\n\nclass Probe {\n  // see the licence file\n  void f() {}\n}\n',
    'Copyright.java': 'package com.example;\n\nclass Probe {\n  String copyright = "(c) nobody";\n}\n',
    'Spdx.java': 'package com.example;\n\nclass Probe {\n  String spdxId = "SPDX-License-Identifier: none";\n}\n',
  };
  for (const [name, body] of Object.entries(probes)) {
    const run = verdict(repoWith({ [name]: body }));
    assert.equal(run.status, 1, `${name} has no leading notice but the gate passed:\n${run.stdout}`);
    assert.match(run.stderr, /no licence header/, 'the verdict names the missing header');
  }
});

// C2 - the legitimate leading notices still pass; a plain headerless file fails.
claim('C2', () => {
  const run = verdict(repoWith({
    'Spicule.java': `${SPICULE}class A {}\n`,
    'Osbi.java': '/*\n *   Copyright 2026 OSBI Ltd\n *   Apache License, Version 2.0.\n */\npackage com.example;\n',
    'Stoellberger.java': '/*\n *   Copyright 2026 Paul Stoellberger / Spicule\n *   Apache License, Version 2.0.\n */\npackage com.example;\n',
    'Pentaho.java': `${PENTAHO}class A {}\n`,
    'LineComment.java': '// Copyright 2026 Spicule Ltd\npackage com.example;\n',
  }));
  assert.equal(run.status, 0, `a legitimate notice was rejected:\n${run.stderr}`);
  const plain = verdict(repoWith({ 'Plain.java': 'package com.example;\n\nclass Probe {}\n' }));
  assert.equal(plain.status, 1, 'a headerless file without the words must still fail');
});

// C3 - the contract test ships beside the gate and is picked up by the
// existing CI script-test suite (pr-metrics.yml runs `node --test
// 'scripts/*.test.mjs'`); the red-on-base proof is the spec-first job itself.
claim('C3', () => {
  const root = join(here, '..', '..');
  const test = readFileSync(join(root, 'scripts', 'check-licence-headers.test.mjs'), 'utf8');
  assert.match(test, /check-licence-headers\.sh/, 'the test exercises the gate script');
  assert.match(test, /git/, 'the test builds disposable Git repositories');
  const workflow = readFileSync(join(root, '.github', 'workflows', 'pr-metrics.yml'), 'utf8');
  assert.match(workflow, /node --test 'scripts\/\*\.test\.mjs'/, 'the existing CI suite globs scripts/*.test.mjs');
});

if (failures.length > 0) {
  process.stderr.write(`${failures.join('\n')}\n`);
  process.exit(1);
}
process.stdout.write('acceptance/2397: the licence gate reads only the leading comment block\n');
