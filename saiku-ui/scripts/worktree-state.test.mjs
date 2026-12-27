import assert from 'node:assert/strict';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { assertCleanWorktree, parsePorcelain, porcelainStatus } from './worktree-state.mjs';

test('parses no entries from a clean porcelain report', () => {
	assert.deepEqual(parsePorcelain(''), []);
	assert.deepEqual(parsePorcelain('\n'), []);
});

test('parses a tracked source edit', () => {
	assert.deepEqual(parsePorcelain(' M src/lib/example.ts\n'), [
		{ code: ' M', path: 'src/lib/example.ts' }
	]);
});

test('parses a staged edit, an untracked file and a rename destination', () => {
	assert.deepEqual(
		parsePorcelain('M  src/app.ts\n?? src/notes.md\nR  src/old.ts -> src/new.ts\n'),
		[
			{ code: 'M ', path: 'src/app.ts' },
			{ code: '??', path: 'src/notes.md' },
			{ code: 'R ', path: 'src/new.ts' }
		]
	);
});

test('unquotes paths git quotes for special characters', () => {
	assert.deepEqual(parsePorcelain('?? "src/lib/space name.ts"\n'), [
		{ code: '??', path: 'src/lib/space name.ts' }
	]);
});

test('a clean worktree passes the guard', () => {
	assert.doesNotThrow(() => assertCleanWorktree('', 'when comparing coverage reports'));
});

test('a dirty worktree is refused, naming the changed paths and the gate', () => {
	assert.throws(
		() =>
			assertCleanWorktree(' M src/module.ts\n?? src/extra.ts\n', 'after the unit coverage suite'),
		(error) => {
			assert.match(error.message, /after the unit coverage suite/);
			assert.match(error.message, /src\/module\.ts/);
			assert.match(error.message, /src\/extra\.ts/);
			return true;
		}
	);
});

test('a directory outside any git worktree reports clean — the gate has nothing to check', () => {
	const dir = mkdtempSync(join(tmpdir(), 'worktree-state-'));
	try {
		assert.equal(porcelainStatus(dir), '');
	} finally {
		rmSync(dir, { recursive: true, force: true });
	}
});
