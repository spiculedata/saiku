import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, mkdirSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..', '..');
const report = join(root, 'scripts', 'quality-report.sh');

// A minimal fixture repo: floor files declaring the module, Surefire XML present,
// JaCoCo CSV present or absent. Mirrors the reproduction in spiculedata/saiku#2203.
function buildFixture({ coverageFloor = 80, surefire = true, jacocoCsv = false }) {
	const dir = mkdtempSync(join(tmpdir(), 'acceptance-2203-'));
	spawnSync('git', ['init', '-q'], { cwd: dir });
	mkdirSync(join(dir, '.github'), { recursive: true });
	mkdirSync(join(dir, 'demo', 'target', 'surefire-reports'), { recursive: true });
	mkdirSync(join(dir, 'demo', 'target', 'site', 'jacoco'), { recursive: true });
	writeFileSync(
		join(dir, '.github', 'test-floors.json'),
		JSON.stringify({ modules: { demo: 1 } })
	);
	writeFileSync(
		join(dir, '.coverage-thresholds.json'),
		JSON.stringify({ modules: { demo: coverageFloor } })
	);
	if (surefire) {
		writeFileSync(
			join(dir, 'demo', 'target', 'surefire-reports', 'TEST-demo.xml'),
			'<testsuite tests="2" failures="0" errors="0" skipped="0"/>\n'
		);
	}
	if (jacocoCsv) {
		// 8 of 10 lines covered (80%).
		writeFileSync(
			join(dir, 'demo', 'target', 'site', 'jacoco', 'jacoco.csv'),
			'GROUP,PACKAGE,CLASS,INSTRUCTION_MISSED,INSTRUCTION_COVERED,BRANCH_MISSED,BRANCH_COVERED,LINE_MISSED,LINE_COVERED\n' +
				'demo,org/demo,Demo,2,1,0,0,2,8\n'
		);
	}
	return dir;
}

function runReport(dir, args = []) {
	const r = spawnSync('bash', [report, ...args], { cwd: dir, encoding: 'utf8' });
	return { status: r.status, out: `${r.stdout}${r.stderr}` };
}

// C1: a declared coverage floor with no JaCoCo CSV is reported as not measured.
const missing = buildFixture({ jacocoCsv: false });
try {
	const plain = runReport(missing);
	assert.match(plain.out, /jacoco\.csv is missing/, 'C1: a note names the missing jacoco.csv');
	assert.match(plain.out, /were not measured/, 'C1: the verdict discloses the incomplete signal');
	assert.doesNotMatch(plain.out, /every measured signal is at or above its floor/, 'C1: the report does not claim a clean bill');
} finally {
	rmSync(missing, { recursive: true, force: true });
}

// C2: --strict treats an unmeasured declared signal as a failure...
const strict = buildFixture({ jacocoCsv: false });
try {
	assert.notEqual(runReport(strict, ['--strict']).status, 0, 'C2: --strict fails while the declared coverage signal is unmeasured');
} finally {
	rmSync(strict, { recursive: true, force: true });
}

// ...but a measured signal above its floor still passes strict.
const measured = buildFixture({ jacocoCsv: true });
try {
	const ok = runReport(measured, ['--strict']);
	assert.equal(ok.status, 0, `C2: --strict passes with the CSV above its floor\n${ok.out}`);
	assert.match(ok.out, /every measured signal is at or above its floor/);
} finally {
	rmSync(measured, { recursive: true, force: true });
}

process.stdout.write('acceptance/2203: missing JaCoCo data is unmeasured, and --strict says so\n');
