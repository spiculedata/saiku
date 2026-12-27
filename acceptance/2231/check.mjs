// The acceptance spec for spiculedata/saiku#2231, run by
// `node .github/scripts/acceptance-runner.mjs run --dir acceptance/2231`.
//
// #2231 asks for separate backend unit and launcher-integration line coverage.
// Maven is not available inside the acceptance runner (and the full split
// reports are produced by the documented `mvn -Pcoverage-dual` command, which
// CI's spec jobs do not run), so this check proves the three contract points
// that live in this repository's own files:
//
//   C1 - the pom wires the split: a Failsafe-side JaCoCo agent plus two
//        report-aggregate executions reading **/jacoco.exec and
//        **/jacoco-it.exec into jacoco-unit/ and jacoco-it/;
//   C2 - run end to end on fixture reports shaped exactly like the JaCoCo
//        aggregate output: a line covered only in the integration XML reads as
//        covered there and missed in the unit XML, and the comparison tool
//        classifies it integration-only (unit-only symmetrically);
//   C3 - TESTING.md documents the reproduce/compare commands and the
//        limitations and exclusions.
//
// Exit non-zero on the first broken clause, with the reason on stderr, so the
// runner's "exit code" detail says what broke.

import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { mkdirSync, mkdtempSync, readFileSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'

const here = dirname(fileURLToPath(import.meta.url))
const root = join(here, '..', '..')
const read = (p) => readFileSync(join(root, p))

// --- C1: the launcher pom wires the coverage-dual split -----------------------

const launcherPom = read('saiku-launcher/pom.xml')
for (const needle of [
  '<id>coverage-dual</id>',
  '<goal>prepare-agent-integration</goal>',
  '<goal>report-aggregate</goal>',
  '<dataFileInclude>**/jacoco.exec</dataFileInclude>',
  '<dataFileInclude>**/jacoco-it.exec</dataFileInclude>',
  '${project.build.directory}/site/jacoco-unit',
  '${project.build.directory}/site/jacoco-it',
]) {
  assert.ok(launcherPom.includes(needle), `C1: saiku-launcher/pom.xml coverage-dual profile is missing ${needle}`)
}
// The split must not touch the per-module floor reports: the root pom's
// module-local report execution stays as the only writer of target/site/jacoco.
const rootPom = read('pom.xml')
assert.ok(
  rootPom.includes('<id>jacoco-report</id>') && rootPom.includes('target/site/jacoco'),
  'C1: the root pom must keep the per-module floor report that writes target/site/jacoco',
)
// saiku-web must be reportable: report-aggregate only collects classes from
// compile/runtime/provided dependencies and a war exposes none of its libs.
assert.ok(
  /<id>coverage-dual<\/id>[\s\S]*?org\.saikuanalytics[\s\S]*?saiku-web[\s\S]*?<scope>provided<\/scope>/.test(launcherPom),
  'C1: the coverage-dual profile must add saiku-web (provided) so its REST-layer classes are reportable',
)

// --- C2: fixture reports, compared end to end through the tool ----------------

function reportXml(lines) {
  const body = lines
    .map(({ nr, mi, ci }) => `        <line nr="${nr}" mi="${mi}" ci="${ci}" mb="0" cb="0"/>`)
    .join('\n')
  return `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<report name="saiku backend">
  <package name="org/saiku/service/ossie">
    <class name="org/saiku/service/ossie/OssieExportWriter" sourcefilename="OssieExportWriter.java">
      <counter type="LINE" missed="1" covered="${lines.length - 1}"/>
    </class>
    <sourcefile name="OssieExportWriter.java">
${body}
      <counter type="LINE" missed="1" covered="${lines.length - 1}"/>
    </sourcefile>
  </package>
  <counter type="LINE" missed="1" covered="${lines.length - 1}"/>
</report>
`
}

// Line 42: exercised only through a launcher *IT (covered in the integration
// report, missed in the unit report). Line 41: unit-only. Line 40: both.
const unitXml = reportXml([
  { nr: 40, mi: 0, ci: 2 },
  { nr: 41, mi: 0, ci: 3 },
  { nr: 42, mi: 1, ci: 0 },
])
const itXml = reportXml([
  { nr: 40, mi: 0, ci: 2 },
  { nr: 41, mi: 1, ci: 0 },
  { nr: 42, mi: 0, ci: 1 },
])

const dir = mkdtempSync(join(tmpdir(), 'acceptance-2231-'))
const unitPath = join(dir, 'jacoco-unit', 'jacoco.xml')
const itPath = join(dir, 'jacoco-it', 'jacoco.xml')
mkdirSync(join(dir, 'jacoco-unit'), { recursive: true })
mkdirSync(join(dir, 'jacoco-it'), { recursive: true })
writeFileSync(unitPath, unitXml)
writeFileSync(itPath, itXml)

let out
try {
  out = execFileSync('node', [join(root, 'scripts', 'coverage-compare.mjs'), '--unit', unitPath, '--it', itPath], {
    encoding: 'utf8',
  })
} catch (err) {
  throw new Error(`C2: scripts/coverage-compare.mjs failed on the fixture reports: ${err.message}\n${err.stdout ?? ''}${err.stderr ?? ''}`)
}

// The *IT-only line is covered in the integration report and missed in the
// unit report, and the comparison names it integration-only.
assert.ok(/covered by launcher ITs only:\s+1/.test(out), `C2: integration-only total wrong in:\n${out}`)
assert.ok(
  out.includes('org.saiku.service.ossie.OssieExportWriter.java:42  unit=0 it=1'),
  `C2: the *IT-only backend line is not reported as integration-only:\n${out}`,
)
assert.ok(/covered by unit tests only:\s+1/.test(out), `C2: unit-only total wrong in:\n${out}`)
assert.ok(
  out.includes('org.saiku.service.ossie.OssieExportWriter.java:41  unit=3 it=0'),
  `C2: the unit-only backend line is not reported as unit-only:\n${out}`,
)

// --- C3: TESTING.md explains how to reproduce, compare, and what is excluded --

const testing = read('TESTING.md')
for (const needle of [
  'coverage-dual',
  '-DskipITs=false clean verify',
  'site/jacoco-unit',
  'site/jacoco-it',
  'scripts/coverage-compare.mjs',
  '--unit',
  '--it',
]) {
  assert.ok(testing.includes(needle), `C3: TESTING.md does not mention ${needle}`)
}
for (const needle of ['Without `-DskipITs=false`', 'not a gate', 'not supported']) {
  assert.ok(testing.includes(needle), `C3: TESTING.md does not state the limitation ${JSON.stringify(needle)}`)
}

console.log('acceptance/2231: profile wiring, per-line unit/IT split, and TESTING.md docs all verified')
