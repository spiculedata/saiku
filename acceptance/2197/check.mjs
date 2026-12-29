// Acceptance spec for spiculedata/saiku#2197, run by the shared acceptance-spec
// runner (`command` spec, exit non-zero with the reason on stderr).
//
// #2197: saiku-core/saiku-sql carries six *IT integration classes (PostgreSQL
// wire protocol, SQL server, query pushdown, end-to-end, Ossie role security)
// that Maven never ran — Surefire's default includes select *Test.java only,
// and the module had no Failsafe execution, so CI's `mvn verify
// -DskipITs=false` silently skipped the whole SQL integration suite.
//
// This check pins the contract in source, text-based so it runs in the bare
// command-spec environment:
//   C1 — the saiku-sql pom binds maven-failsafe-plugin (integration-test +
//        verify) selecting **/*IT.java, with the skipITs property indirection
//        and the JaCoCo @{argLine} convention, matching saiku-launcher;
//   C2 — CI ratchets the IT total: .github/test-floors.json carries an
//        itModules floor for saiku-core/saiku-sql and the ci.yml step reads the
//        module's failsafe-reports and fails when the suite silently runs zero
//        tests or drops below the floor — the IT classes must still exist with
//        at least that many @Test methods.
//
// On the base branch the pom has no failsafe binding and test-floors.json has
// no itModules, so the spec is red there and green on the PR — the red-on-base
// proof the gate requires.

import assert from 'node:assert/strict';
import { readFileSync, readdirSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const root = join(here, '..', '..');
const read = (p) => {
  try {
    return readFileSync(join(root, p), 'utf8');
  } catch {
    return '';
  }
};

// --- C1: the Failsafe binding in saiku-core/saiku-sql/pom.xml -----------------
const pom = read('saiku-core/saiku-sql/pom.xml');
const fsIdx = pom.indexOf('<artifactId>maven-failsafe-plugin</artifactId>');
assert.ok(fsIdx >= 0, 'C1: saiku-core/saiku-sql/pom.xml binds maven-failsafe-plugin');
const pluginBlock = pom.slice(fsIdx, pom.indexOf('</plugin>', fsIdx));
assert.match(pluginBlock, /<goal>integration-test<\/goal>/, 'C1: the integration-test goal is bound');
assert.match(pluginBlock, /<goal>verify<\/goal>/, 'C1: the verify goal is bound');
assert.match(pluginBlock, /<include>\s*\*\*\/\*IT\.java\s*<\/include>/, 'C1: the includes select **/*IT.java');
assert.match(pluginBlock, /<skipITs>\$\{skipITs\}<\/skipITs>/, 'C1: skip is driven by the ${skipITs} property (CI passes -DskipITs=false)');
assert.match(pluginBlock, /<argLine>@\{argLine\}/, 'C1: the JaCoCo @{argLine} convention is kept');
assert.match(pom, /<skipITs>true<\/skipITs>/, 'C1: skipITs defaults to true locally (CI flips it)');

// --- C2: the IT-count ratchet in CI -------------------------------------------
const floors = JSON.parse(read('.github/test-floors.json'));
const floor = floors.itModules && floors.itModules['saiku-core/saiku-sql'];
assert.ok(Number.isInteger(floor) && floor >= 1, 'C2: test-floors.json carries an itModules floor for saiku-core/saiku-sql');

const ci = read('.github/workflows/ci.yml');
const stepAt = ci.indexOf('Verify integration test floors');
assert.ok(stepAt >= 0, 'C2: ci.yml has a "Verify integration test floors" step');
const stepBody = ci.slice(stepAt, ci.indexOf('\n      - name:', stepAt));
assert.match(stepBody, /itModules/, 'C2: the step reads the itModules floors');
assert.match(stepBody, /failsafe-reports/, 'C2: the step reads the Failsafe reports');
assert.match(stepBody, /below floor|did not run|skipped/, 'C2: the step fails when the IT suite silently did not run or dropped below its floor');

// The IT suite the floor protects must still exist, with at least the floored
// number of @Test methods across the saiku-sql *IT classes.
const itDir = join(root, 'saiku-core', 'saiku-sql', 'src', 'test', 'java');
const itFiles = [];
const walk = (dir) => {
  for (const entry of readdirSync(dir, { withFileTypes: true })) {
    const p = join(dir, entry.name);
    if (entry.isDirectory()) walk(p);
    else if (entry.name.endsWith('IT.java')) itFiles.push(p);
  }
};
walk(itDir);
assert.ok(itFiles.length >= 6, `C2: the six *IT classes still exist (found ${itFiles.length})`);
const tests = itFiles.reduce((n, f) => n + (readFileSync(f, 'utf8').match(/@Test\b/g) || []).length, 0);
assert.ok(
  tests >= floor,
  `C2: the IT suite carries ${tests} @Test methods, below its floor of ${floor}`,
);

process.stdout.write(
  `acceptance/2197: failsafe bound in saiku-sql (integration-test+verify, \${skipITs}, @{argLine}) and CI ratchets ${tests} ITs against floor ${floor}\n`,
);
