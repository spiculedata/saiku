// The acceptance spec for spiculedata/saiku#2631, run by
// `node .github/scripts/acceptance-runner.mjs run --dir acceptance/2631`.
//
// #2631 is a coverage-tooling gap: saiku-ui's comparison gate matched only the
// `git rev-parse HEAD` strings recorded in each suite's provenance.json, so a
// source edit made after both reports were written left the SHA unchanged and
// the comparison presented hits for different source text as if they described
// one revision. The decision taken on the issue: require a clean saiku-ui
// worktree before and after each coverage suite and again when comparing
// reports, on top of the existing revision equality check.
//
// There is no endpoint to call, so this check reproduces the issue's own
// reproducer against a throwaway git fixture: two suites' provenance.json with
// matching revision fields and LCOV for src/module.ts, then a source edit. The
// scripts under test are the PR's own saiku-ui/scripts, driven by their real
// CLI and module surfaces from the fixture directory, so what is proven is the
// behaviour a developer gets from `npm run coverage:compare` — not a mock.
//
// Exit non-zero on the first broken clause, with the reason on stderr, so the
// runner's "exit code" detail says what broke.

import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const repoRoot = resolve(here, '..', '..');
const saikuUi = join(repoRoot, 'saiku-ui');
const compareCli = join(saikuUi, 'scripts', 'compare-coverage.mjs');
const coverageRunModule = join(saikuUi, 'scripts', 'coverage-run.mjs');

const failures = [];
async function check(name, fn) {
	try {
		await fn();
	} catch (error) {
		failures.push(`${name}: ${error.message}`);
	}
}

/** A throwaway git repository holding one committed source file and both suites' reports. */
function fixture() {
	const root = mkdtempSync(join(tmpdir(), 'acceptance-2631-'));
	const git = (...args) => {
		const result = spawnSync(
			'git',
			['-c', 'user.name=spec', '-c', 'user.email=spec@example.com', ...args],
			{ cwd: root, encoding: 'utf8' }
		);
		assert.equal(result.status, 0, `git ${args.join(' ')} failed: ${result.stderr}`);
		return result.stdout;
	};
	git('init', '-q');
	writeFileSync(join(root, '.gitignore'), 'coverage/\n');
	mkdirSync(join(root, 'src'), { recursive: true });
	writeFileSync(join(root, 'src', 'module.ts'), 'export const one = 1;\n');
	git('add', '.');
	git('commit', '-q', '--no-gpg-sign', '-m', 'fixture');
	const revision = git('rev-parse', 'HEAD').trim();
	const lcov = 'SF:src/module.ts\nDA:1,1\nend_of_record\n';
	for (const suite of ['unit', 'browser']) {
		mkdirSync(join(root, 'coverage', suite), { recursive: true });
		writeFileSync(join(root, 'coverage', suite, 'lcov.info'), lcov);
		writeFileSync(
			join(root, 'coverage', suite, 'provenance.json'),
			JSON.stringify({ suite, revision, generatedAt: '2026-11-30T00:00:00Z' }, null, 2)
		);
	}
	return { root, git, revision };
}

/** The comparison CLI, run from the fixture the way `npm run coverage:compare` runs it. */
function runCompare(root) {
	return spawnSync(process.execPath, [compareCli], { cwd: root, encoding: 'utf8' });
}

const originalCwd = process.cwd();

await check('C3: a clean checkout at one revision still produces and compares both reports', async () => {
	const fx = fixture();
	const clean = runCompare(fx.root);
	assert.equal(
		clean.status,
		0,
		`compare on a clean worktree must exit 0\nstdout: ${clean.stdout}\nstderr: ${clean.stderr}`
	);
	const comparison = JSON.parse(readComparison(fx.root));
	assert.equal(comparison.revision, fx.revision, 'comparison.json records the shared revision');
	assert.ok(
		comparison.rows.some((row) => row.path === 'src/module.ts' && row.line === 1),
		'comparison.json covers the source line both reports describe'
	);

	const guard = await loadCoverageRun();
	process.chdir(fx.root);
	try {
		assert.doesNotThrow(
			() => guard.requireCleanWorktree('before the unit coverage suite'),
			'a clean worktree must pass the collection check'
		);
		assert.doesNotThrow(
			() => guard.requireCleanWorktree('after the unit coverage suite'),
			'a clean worktree must pass the collection check after the suite too'
		);
	} finally {
		process.chdir(originalCwd);
	}
	rmSync(fx.root, { recursive: true, force: true });
});

await check('C2: comparison refuses reports when a tracked source edit follows both runs', () => {
	const fx = fixture();
	rmSync(join(fx.root, 'coverage', 'comparison.json'), { force: true });
	writeFileSync(join(fx.root, 'src', 'module.ts'), 'export const one = 2;\n');
	const dirty = runCompare(fx.root);
	assert.notEqual(
		dirty.status,
		0,
		`compare must refuse a changed worktree even though both revisions read ${fx.revision}`
	);
	const said = `${dirty.stdout}${dirty.stderr}`;
	assert.match(said, /src\/module\.ts/, 'the refusal names the changed file');
	assert.equal(
		existsSync(join(fx.root, 'coverage', 'comparison.json')),
		false,
		'a refused comparison must not write comparison.json'
	);
	rmSync(fx.root, { recursive: true, force: true });
});

await check('C2: comparison refuses reports when a new untracked source file appears', () => {
	const fx = fixture();
	rmSync(join(fx.root, 'coverage', 'comparison.json'), { force: true });
	writeFileSync(join(fx.root, 'src', 'extra.ts'), 'export const two = 2;\n');
	const dirty = runCompare(fx.root);
	assert.notEqual(dirty.status, 0, 'an untracked source file is still a changed source tree');
	const said = `${dirty.stdout}${dirty.stderr}`;
	assert.match(said, /src\/extra\.ts/, 'the refusal names the untracked file');
	rmSync(fx.root, { recursive: true, force: true });
});

await check('C1: collection refuses provenance when the source changes during a run', async () => {
	const guard = await loadCoverageRun();
	const fx = fixture();
	process.chdir(fx.root);
	try {
		writeFileSync(join(fx.root, 'src', 'module.ts'), 'export const one = 3;\n');
		assert.throws(
			() => guard.requireCleanWorktree('during the unit coverage suite'),
			/src\/module\.ts/,
			'a tracked source edit during a run must stop provenance, naming the file'
		);
		rmSync(join(fx.root, 'src', 'module.ts'));
		writeFileSync(join(fx.root, 'src', 'late.ts'), 'export const late = 1;\n');
		assert.throws(
			() => guard.requireCleanWorktree('after the browser coverage suite'),
			/src\/late\.ts/,
			'a new untracked source file during a run must stop provenance, naming the file'
		);
	} finally {
		process.chdir(originalCwd);
	}
	rmSync(fx.root, { recursive: true, force: true });
});

function readComparison(root) {
	return readFileSync(join(root, 'coverage', 'comparison.json'), 'utf8');
}

/** Import the PR's coverage-run.mjs for its exported clean-worktree guard. */
function loadCoverageRun() {
	return import(coverageRunModule);
}

if (failures.length > 0) {
	console.error(failures.map((f) => `- ${f}`).join('\n'));
	process.exit(1);
}
console.log('acceptance/2631: all criteria hold');
