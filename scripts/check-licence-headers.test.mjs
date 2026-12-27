// Contract tests for scripts/check-licence-headers.sh (saiku#2397). Run:
// `node --test scripts/` — pr-metrics.yml's script-test suite picks up scripts/*.test.mjs.
//
// Each case builds a disposable Git repository, copies the check script in
// unchanged, stages Java files, and asserts the gate's verdict: exit 1 =
// missing header, exit 0 = accepted. The check looks for the licence notice
// only in the file's LEADING comment block, so a headerless file whose code
// merely contains licence-shaped words must fail, while every legitimate
// Spicule, OSBI, Stoellberger and Pentaho leading notice must pass.

import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { copyFileSync, cpSync, mkdtempSync, mkdirSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import test from 'node:test'

const SCRIPT = new URL('./check-licence-headers.sh', import.meta.url).pathname

const SPICULE = `/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package com.example;
`

const OSBI = `/*
 *   Copyright 2026 OSBI Ltd
 *   Apache License, Version 2.0.
 */
package com.example;
`

const STOELLBERGER = `/*
 *   Copyright 2026 Paul Stoellberger / Spicule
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

const LINE_COMMENT = `// Copyright 2026 Spicule Ltd
package com.example;
`

/** A throwaway Git repo with the check script and the given staged Java files. */
function repoWith(files) {
  const root = mkdtempSync(join(tmpdir(), 'licence-gate-2397-'))
  cpSync(SCRIPT, join(root, 'check-licence-headers.sh'))
  mkdirSync(join(root, 'src'), { recursive: true })
  for (const [name, content] of Object.entries(files)) {
    writeFileSync(join(root, 'src', name), content)
  }
  spawnSync('git', ['init', '-q'], { cwd: root })
  spawnSync('git', ['add', '-A'], { cwd: root })
  return root
}

/** Run the gate inside the repo; returns its exit code. */
function verdict(root, args = []) {
  return spawnSync('bash', ['check-licence-headers.sh', ...args], { cwd: root, encoding: 'utf8' }).status
}

test('a headerless file with licence-shaped words in code fails (saiku#2397)', () => {
  for (const [name, body] of Object.entries({
    'Field.java': 'package com.example;\n\nclass Probe {\n  String license = "missing header";\n}\n',
    'Copyright.java': 'package com.example;\n\nclass Probe {\n  // see the copyright file\n  void f() {}\n}\n',
    'Spdx.java': 'package com.example;\n\nclass Probe {\n  String spdxId = "SPDX-License-Identifier: none";\n}\n',
  })) {
    const root = repoWith({ [name]: body })
    assert.equal(verdict(root), 1, `${name} contains the words but has no leading notice`)
  }
})

test('a headerless file without licence-shaped words still fails', () => {
  const root = repoWith({ 'Plain.java': 'package com.example;\n\nclass Probe {}\n' })
  assert.equal(verdict(root), 1)
})

test('a notice in a later comment does not stand in for the leading block', () => {
  const root = repoWith({
    'Late.java': 'package com.example;\n\nclass Probe {\n  /** licence is configured elsewhere. */\n  void f() {}\n}\n',
  })
  assert.equal(verdict(root), 1)
})

test('the legitimate leading notices all pass', () => {
  const root = repoWith({
    'Spicule.java': `${SPICULE}\nclass A {}\n`,
    'Osbi.java': `${OSBI}\nclass A {}\n`,
    'Stoellberger.java': `${STOELLBERGER}\nclass A {}\n`,
    'Pentaho.java': `${PENTAHO}\nclass A {}\n`,
    'LineComment.java': `${LINE_COMMENT}\nclass A {}\n`,
  })
  const run = spawnSync('bash', ['check-licence-headers.sh'], { cwd: root, encoding: 'utf8' })
  assert.equal(run.status, 0, run.stderr)
})

test('code below the leading notice does not disqualify a good header', () => {
  const root = repoWith({
    'Good.java': `${SPICULE}class A {\n  String license = "apache-2.0";\n}\n`,
  })
  assert.equal(verdict(root), 0)
})

test('a blank line before the leading notice is tolerated', () => {
  const root = repoWith({ 'Blank.java': `\n${SPICULE}class A {}\n` })
  assert.equal(verdict(root), 0)
})

test('--fix stamps only the files without a leading notice', () => {
  const root = repoWith({
    'Good.java': `${SPICULE}class A {}\n`,
    'Bad.java': 'package com.example;\n\nclass Probe { String license = "x"; }\n',
  })
  assert.equal(verdict(root, ['--fix']), 0)
  assert.equal(verdict(root), 0, 'after stamping, the gate is green')
  assert.match(
    spawnSync('cat', ['src/Bad.java'], { cwd: root, encoding: 'utf8' }).stdout,
    /^\/\*\n \*   Copyright 2026 Spicule Ltd/,
    'the stamp went above the original content'
  )
})
