#!/usr/bin/env node
// Per-source-line comparison of two JaCoCo aggregate reports (saiku#2231).
//
// `mvn -Pcoverage-dual -DskipITs=false clean verify` writes two reports in
// saiku-launcher/target/site: jacoco-unit/ (Surefire execution data only) and
// jacoco-it/ (saiku-launcher Failsafe *IT execution data only). Both cover the
// same backend classes from the same revision, so diffing them line by line
// shows whether a backend line was hit by unit tests, only by a launcher IT,
// by both, or by neither — which the per-module floor reports cannot say.
//
// Usage:
//   node scripts/coverage-compare.mjs --unit <jacoco.xml> --it <jacoco.xml>
//       [--both]                 also list lines both suites cover
//       [--class <substring>]    only source files whose path contains it
//
// JaCoCo's XML is machine-generated and structurally fixed (package >
// sourcefile > line nr/mi/ci/mb/cb), so it is read with small regexes rather
// than pulling in an XML dependency; the fixtures in
// scripts/coverage-compare.test.mjs pin the exact shapes we rely on.
// Exit code is 0 whenever both reports were read — the comparison is
// informational and is not a coverage gate.

'use strict'

import { readFileSync } from 'node:fs'
import process from 'node:process'

function usage() {
  return 'usage: coverage-compare.mjs --unit <jacoco.xml> --it <jacoco.xml> [--both] [--class <substring>]'
}

function parseArgs(argv) {
  const args = { both: false }
  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i]
    if (arg === '--unit' || arg === '--it' || arg === '--class') {
      const value = argv[i + 1]
      if (value === undefined) throw new Error(`${arg} needs a value; ${usage()}`)
      args[arg.slice(2)] = value
      i += 1
    } else if (arg === '--both') {
      args.both = true
    } else {
      throw new Error(`unknown argument ${arg}; ${usage()}`)
    }
  }
  if (!args.unit || !args.it) throw new Error(`both --unit and --it are required; ${usage()}`)
  return args
}

/** All <line> elements of one <sourcefile>, as Map<lineNr, {missed, covered}>. */
function parseLines(sourcefileBody) {
  const lines = new Map()
  const re = /<line\s+nr="(\d+)"\s+mi="(\d+)"\s+ci="(\d+)"\s+mb="(\d+)"\s+cb="(\d+)"\s*\/>/g
  let m
  while ((m = re.exec(sourcefileBody)) !== null) {
    lines.set(Number(m[1]), { missed: Number(m[2]), covered: Number(m[3]) })
  }
  return lines
}

/**
 * Parse a JaCoCo XML report into
 *   Map<sourcefilePath, Map<lineNr, {missed, covered}>>
 * where sourcefilePath is `package/name/Source.java` (JaCoCo's own key shape).
 */
export function parseReport(xml) {
  const report = new Map()
  const packageRe = /<package\s+name="([^"]+)">([\s\S]*?)<\/package>/g
  let pkg
  while ((pkg = packageRe.exec(xml)) !== null) {
    const [, name, body] = pkg
    const sourcefileRe = /<sourcefile\s+name="([^"]+)"([\s\S]*?)<\/sourcefile>/g
    let sf
    while ((sf = sourcefileRe.exec(body)) !== null) {
      const path = `${name}/${sf[1]}`
    const lines = parseLines(sf[2])
    if (lines.size > 0) report.set(path, lines)
    }
  }
  return report
}

/**
 * Compare two parsed reports. Returns per-line classification
 * ('both' | 'unit-only' | 'integration-only' | 'uncovered') plus totals.
 */
export function compare(unitReport, itReport) {
  const files = [...new Set([...unitReport.keys(), ...itReport.keys()])].sort()
  const lines = []
  const totals = { both: 0, 'unit-only': 0, 'integration-only': 0, uncovered: 0 }
  for (const file of files) {
    const unitLines = unitReport.get(file) ?? new Map()
    const itLines = itReport.get(file) ?? new Map()
    for (const nr of [...new Set([...unitLines.keys(), ...itLines.keys()])]
      .sort((a, b) => a - b)) {
      const unit = unitLines.get(nr)?.covered ?? 0
      const integration = itLines.get(nr)?.covered ?? 0
      const status =
        unit > 0 && integration > 0 ? 'both' :
        unit > 0 ? 'unit-only' :
        integration > 0 ? 'integration-only' : 'uncovered'
      totals[status] += 1
      lines.push({ file, line: nr, unit, integration, status })
    }
  }
  return { files, lines, totals }
}

function fmtPath(file) {
  // org/saiku/service/Foo.java -> org.saiku.service.Foo.java
  return file.replace(/\//g, '.')
}

export function main(argv) {
  let args
  try {
    args = parseArgs(argv)
  } catch (err) {
    console.error(String(err.message))
    return 2
  }

  let unitReport
  let itReport
  try {
    unitReport = parseReport(readFileSync(args.unit, 'utf8'))
    itReport = parseReport(readFileSync(args.it, 'utf8'))
  } catch (err) {
    console.error(`cannot read report: ${err.message}`)
    return 2
  }

  const { files, lines, totals } = compare(unitReport, itReport)
  const shown = lines.filter((l) => {
    if (args['class'] && !l.file.includes(args['class'])) return false
    return args.both ? l.status !== 'uncovered' : l.status === 'unit-only' || l.status === 'integration-only'
  })

  console.log(`unit report:         ${args.unit} (${unitReport.size} source files)`)
  console.log(`integration report:  ${args.it} (${itReport.size} source files)`)
  console.log(`backend source files compared: ${files.length}`)
  console.log('')
  console.log(`covered by both suites:        ${totals.both}`)
  console.log(`covered by unit tests only:    ${totals['unit-only']}`)
  console.log(`covered by launcher ITs only:  ${totals['integration-only']}`)
  console.log(`uncovered by both suites:      ${totals.uncovered}`)

  for (const [label, status] of [
    ['lines covered only by launcher integration tests (no unit test reaches them)', 'integration-only'],
    ['lines covered only by unit tests (no launcher *IT reaches them)', 'unit-only'],
    ...(args.both ? [['lines covered by both suites', 'both']] : []),
  ]) {
    const group = shown.filter((l) => l.status === status)
    console.log('')
    console.log(`${label}: ${group.length}`)
    for (const l of group) {
      console.log(`  ${fmtPath(l.file)}:${l.line}  unit=${l.unit} it=${l.integration}`)
    }
  }
  return 0
}

if (process.argv[1] && (process.argv[1].endsWith('coverage-compare.mjs') || process.argv[1].endsWith('coverage-compare'))) {
  process.exit(main(process.argv.slice(2)))
}
