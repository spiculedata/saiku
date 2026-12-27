// Tests for the split-coverage comparison tool (saiku#2231). Run: `node --test scripts/`
//
// The fixtures are minimal but structurally exact JaCoCo XML reports, shaped
// like what `mvn -Pcoverage-dual -DskipITs=false verify` writes into
// saiku-launcher/target/site/jacoco-unit/ and .../jacoco-it/. They encode the
// issue's core claim end to end at the report level: a backend line exercised
// only through a launcher *IT shows covered counters in the integration report
// and missed counters in the unit report, and the comparison classifies it
// `integration-only`.

import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { mkdtempSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import test from 'node:test'

import { compare, main, parseReport } from './coverage-compare.mjs'

const SCRIPT = new URL('./coverage-compare.mjs', import.meta.url).pathname

/** A JaCoCo XML report fragment for one package with one sourcefile. */
function reportXml(lines) {
  const body = lines
    .map(({ nr, mi, ci }) => `        <line nr="${nr}" mi="${mi}" ci="${ci}" mb="0" cb="0"/>`)
    .join('\n')
  return `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<!DOCTYPE report PUBLIC "-//JACOCO//DTD Report 1.1//EN" "report.dtd">
<report name="saiku backend - unit (Surefire) line coverage">
  <package name="org/saiku/service/ossie">
    <class name="org/saiku/service/ossie/OssieExportWriter" sourcefilename="OssieExportWriter.java">
      <method name="&lt;init&gt;" desc="()V" line="38">
        <counter type="LINE" missed="0" covered="1"/>
      </method>
      <counter type="LINE" missed="${lines.filter((l) => l.ci === 0).length}" covered="${lines.filter((l) => l.ci > 0).length}"/>
    </class>
    <sourcefile name="OssieExportWriter.java">
${body}
      <counter type="LINE" missed="0" covered="${lines.length}"/>
    </sourcefile>
    <counter type="LINE" missed="0" covered="${lines.length}"/>
  </package>
  <counter type="LINE" missed="0" covered="${lines.length}"/>
</report>
`
}

// Fixture: three backend lines. Line 40 is exercised by both suites; line 41
// only by unit tests; line 42 only through a launcher *IT.
const UNIT_LINES = [
  { nr: 40, mi: 0, ci: 2 },
  { nr: 41, mi: 0, ci: 3 },
  { nr: 42, mi: 1, ci: 0 },
]
const IT_LINES = [
  { nr: 40, mi: 0, ci: 2 },
  { nr: 41, mi: 1, ci: 0 },
  { nr: 42, mi: 0, ci: 1 },
]

function writeReports() {
  const dir = mkdtempSync(join(tmpdir(), 'coverage-compare-'))
  const unit = join(dir, 'jacoco-unit.xml')
  const it = join(dir, 'jacoco-it.xml')
  writeFileSync(unit, reportXml(UNIT_LINES))
  writeFileSync(it, reportXml(IT_LINES))
  return { unit, it }
}

test('a line exercised only through a launcher *IT is covered in the integration report and missed in the unit report', () => {
  const unit = parseReport(reportXml(UNIT_LINES))
  const it = parseReport(reportXml(IT_LINES))
  assert.equal(unit.get('org/saiku/service/ossie/OssieExportWriter.java').get(42).covered, 0)
  assert.equal(it.get('org/saiku/service/ossie/OssieExportWriter.java').get(42).covered, 1)
})

test('comparison classifies the fixtures per line and totals them', () => {
  const { lines, totals } = compare(parseReport(reportXml(UNIT_LINES)), parseReport(reportXml(IT_LINES)))
  assert.deepEqual(
    lines.map((l) => [l.line, l.status]),
    [
      [40, 'both'],
      [41, 'unit-only'],
      [42, 'integration-only'],
    ],
  )
  assert.deepEqual(totals, { both: 1, 'unit-only': 1, 'integration-only': 1, uncovered: 0 })
})

test('CLI exit code is 0 and the integration-only line is named in the output', () => {
  const { unit, it } = writeReports()
  const out = execFileSync('node', [SCRIPT, '--unit', unit, '--it', it], { encoding: 'utf8' })
  assert.equal(out.includes('covered by launcher ITs only:  1'), true, out)
  assert.equal(out.includes('org.saiku.service.ossie.OssieExportWriter.java:42  unit=0 it=1'), true, out)
  assert.equal(out.includes('lines covered only by unit tests (no launcher *IT reaches them): 1'), true, out)
})

test('--both also lists lines both suites cover', () => {
  const { unit, it } = writeReports()
  const out = execFileSync('node', [SCRIPT, '--unit', unit, '--it', it, '--both'], { encoding: 'utf8' })
  assert.equal(out.includes('lines covered by both suites: 1'), true, out)
  assert.equal(out.includes('OssieExportWriter.java:40  unit=2 it=2'), true, out)
})

test('--class narrows the listed lines but not the totals', () => {
  const { unit, it } = writeReports()
  const out = execFileSync('node', [SCRIPT, '--unit', unit, '--it', it, '--class', 'does-not-match'], { encoding: 'utf8' })
  assert.equal(out.includes('covered by launcher ITs only:  1'), true, out)
  assert.equal(out.includes('OssieExportWriter.java:42'), false, out)
})

test('missing report file exits 2 with a message, never a silent pass', () => {
  const { unit } = writeReports()
  assert.throws(
    () => execFileSync('node', [SCRIPT, '--unit', unit, '--it', join(tmpdir(), 'no-such-jacoco.xml')], { encoding: 'utf8' }),
    (err) => err.status === 2 && /cannot read report/.test(err.stderr),
  )
})

test('main() rejects incomplete arguments', () => {
  assert.equal(main(['--unit', 'a.xml']), 2)
  assert.equal(main(['--bogus']), 2)
})
