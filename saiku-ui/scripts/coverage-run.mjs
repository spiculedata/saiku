import { spawnSync } from 'node:child_process';
import { mkdir, rm, writeFile } from 'node:fs/promises';
import { join, resolve } from 'node:path';
import { assertCleanWorktree, porcelainStatus } from './worktree-state.mjs';

const invokedDirectly =
	process.argv[1] && resolve(process.argv[1]) === new URL(import.meta.url).pathname;
const mode = invokedDirectly ? process.argv[2] : undefined;

if (invokedDirectly && !['unit', 'browser', 'all'].includes(mode)) {
	throw new Error('Usage: node scripts/coverage-run.mjs unit|browser|all');
}

function run(command, args, env = {}) {
	const result = spawnSync(command, args, {
		stdio: 'inherit',
		env: { ...process.env, ...env },
		shell: process.platform === 'win32'
	});
	if (result.error) throw result.error;
	if (result.status !== 0) process.exit(result.status ?? 1);
}

/**
 * Provenance gate (saiku#2631): a suite is recorded only against a clean
 * saiku-ui worktree. The revision string alone cannot see a source edit —
 * `git rev-parse HEAD` is unchanged by one — so each suite is gated before it
 * runs and again after it completes, before any provenance.json is written.
 * The check covers tracked edits and new untracked source files alike.
 */
export function requireCleanWorktree(phase) {
	assertCleanWorktree(porcelainStatus(), phase);
}

async function provenance(suite, command) {
	const directory = join('coverage', suite);
	await mkdir(directory, { recursive: true });
	const sha = revision();
	await writeFile(
		join(directory, 'provenance.json'),
		JSON.stringify(
			{ suite, revision: sha, command, generatedAt: new Date().toISOString() },
			null,
			2
		) + '\n'
	);
}

function revision() {
	const result = spawnSync('git', ['rev-parse', 'HEAD'], { encoding: 'utf8' });
	if (result.status !== 0) throw new Error('Cannot determine source revision');
	return result.stdout.trim();
}

async function main() {
	if (mode === 'unit' || mode === 'all') {
		const command =
			'npx vitest run --coverage --coverage.provider=v8 --coverage.reporter=lcov --coverage.reportsDirectory=coverage/unit';
		requireCleanWorktree('before the unit coverage suite');
		run('npx', [
			'vitest',
			'run',
			'--coverage',
			'--coverage.provider=v8',
			'--coverage.reporter=lcov',
			'--coverage.reportsDirectory=coverage/unit'
		]);
		requireCleanWorktree('after the unit coverage suite');
		await provenance('unit', command);
	}
	if (mode === 'browser' || mode === 'all') {
		const command =
			'npm run build:app -- --sourcemap && npx playwright test && node scripts/browser-coverage.mjs';
		requireCleanWorktree('before the browser coverage suite');
		await rm(join('coverage', 'browser'), { recursive: true, force: true });
		run('npm', ['run', 'build:app', '--', '--sourcemap']);
		run('npx', ['playwright', 'test'], { SAIKU_COVERAGE: '1' });
		run('node', ['scripts/browser-coverage.mjs']);
		requireCleanWorktree('after the browser coverage suite');
		await provenance('browser', command);
	}
	if (mode === 'all') run('node', ['scripts/compare-coverage.mjs']);
}

if (invokedDirectly) await main();
