import { spawnSync } from 'node:child_process';

/**
 * Worktree cleanliness for the coverage provenance gate (saiku#2631).
 *
 * `git rev-parse HEAD` alone cannot tell whether the source the coverage
 * reports describe is still the source on disk: a source edit leaves the SHA
 * unchanged. Every gate that records or compares coverage therefore also
 * requires a clean `saiku-ui` worktree, checked here.
 */

/**
 * `git status --porcelain` scoped to the given directory (the `saiku-ui` tree
 * in normal use). Untracked files are included — a new untracked source file
 * is exactly the case the revision string cannot see. Gitignored build output
 * (`coverage/`, `dist/`, `node_modules/`) never appears, so a normal coverage
 * run leaves this clean by construction.
 */
export function porcelainStatus(cwd = process.cwd()) {
	const result = spawnSync(
		'git',
		['status', '--porcelain', '--untracked-files=normal', '--', '.'],
		{
			cwd,
			encoding: 'utf8',
			shell: process.platform === 'win32'
		}
	);
	if (result.error) throw result.error;
	if (result.status !== 0) {
		// Outside a git worktree there is no worktree to go dirty, so there is
		// nothing for this gate to check — report clean. The acceptance specs
		// (acceptance/2196) run the comparison from a plain fixture directory,
		// which must keep working; inside the repository the gate applies as
		// before. Any other git failure is still an error.
		if (/not a git repository/i.test(result.stderr)) return '';
		throw new Error(`Cannot determine worktree status: ${(result.stderr || '').trim()}`);
	}
	return result.stdout;
}

/**
 * Parse porcelain v1 output into `{ code, path }` entries, in git's file order.
 * For a rename, the destination path is reported (that is the file now on
 * disk); quoted paths (special characters) are unquoted.
 */
export function parsePorcelain(text) {
	return text
		.split(/\r?\n/)
		.filter((line) => line.trim() !== '')
		.map((line) => {
			const code = line.slice(0, 2);
			let path = line.slice(3);
			const arrow = path.lastIndexOf(' -> ');
			if (arrow !== -1) path = path.slice(arrow + 4);
			if (path.startsWith('"') && path.endsWith('"')) path = path.slice(1, -1);
			return { code, path };
		});
}

/**
 * Throw unless the porcelain output reports no change. `when` names the gate
 * that refused ("before the unit coverage suite", "when comparing coverage
 * reports"), so the error says which step stopped and why.
 */
export function assertCleanWorktree(status, when) {
	const changes = parsePorcelain(status);
	if (changes.length === 0) return;
	const listed = changes.map((change) => `  ${change.code} ${change.path}`).join('\n');
	throw new Error(
		`saiku-ui worktree changed ${when} — refusing, so coverage reports never describe source text other than what is on disk (saiku#2631):\n${listed}`
	);
}
