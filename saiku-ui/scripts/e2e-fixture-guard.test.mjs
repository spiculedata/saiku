import assert from 'node:assert/strict';
import { readdir, readFile } from 'node:fs/promises';
import { test } from 'node:test';
import { join } from 'node:path';

// saiku#2634: `coverage:browser` records raw V8 page coverage through the
// `page` fixture exported by `e2e/fixtures/coverage.ts`. A mocked spec that
// imports `test` from bare `@playwright/test` still runs, but its page
// execution never reaches the browser coverage report. This guard fails CI
// if a mocked spec regresses to the bare import. Live specs
// (`*.live.spec.ts`) intentionally use plain Playwright and are excluded.

const BARE = '@playwright/test';

/** True when the source imports the `test` binding from bare `@playwright/test`. */
export function importsBareTest(source) {
	// Named imports, renamed or not: `import { test } from ...`,
	// `import { expect, test as t } from ...`, spanning multiple lines.
	const named = /import\s*\{([^}]*)\}\s*from\s*['"]([^'"]+)['"]/g;
	for (const [, bindings, from] of source.matchAll(named)) {
		if (from !== BARE) continue;
		for (const binding of bindings.split(',')) {
			// What matters is the exported name being bound, so a local
			// rename (`test as t`) is flagged just like the plain form.
			const name = binding
				.trim()
				.split(/\s+as\s+/)[0]
				?.trim();
			if (name === 'test') return true;
		}
	}
	// Default or namespace import: `import test from ...`, `import * as pw from ...`.
	const defaults = /import\s+(?!type\s)([\w*]+(?:\s+as\s+\w+)?)\s+from\s*['"]([^'"]+)['"]/g;
	for (const [, clause, from] of source.matchAll(defaults)) {
		const [exported] = clause.trim().split(/\s+as\s+/);
		if (from === BARE && (exported === 'test' || exported === '*')) return true;
	}
	return false;
}

/** True for a mocked spec file the guard must check (live specs are exempt). */
export function isMockedSpec(name) {
	return name.endsWith('.spec.ts') && !name.endsWith('.live.spec.ts');
}

test('flags a spec importing test from bare @playwright/test', () => {
	assert.equal(importsBareTest("import { test } from '@playwright/test';"), true);
	assert.equal(
		importsBareTest("import { expect, test, type Page } from '@playwright/test';"),
		true
	);
	assert.equal(
		importsBareTest("import { expect, test as t, type Page } from '@playwright/test';"),
		true
	);
	assert.equal(
		importsBareTest("import {\n\texpect,\n\ttest,\n\ttype Route\n} from '@playwright/test';"),
		true
	);
	assert.equal(importsBareTest("import test from '@playwright/test';"), true);
	assert.equal(importsBareTest("import * as test from '@playwright/test';"), true);
	// A namespace import reaches `pw.test(...)` and bypasses the fixture too.
	assert.equal(importsBareTest("import * as playwright from '@playwright/test';"), true);
});

test('accepts the coverage fixture and type-only bare imports', () => {
	assert.equal(
		importsBareTest("import { expect, test, type Page, type Route } from './fixtures/coverage';"),
		false
	);
	assert.equal(importsBareTest("import type { Page } from '@playwright/test';"), false);
	assert.equal(importsBareTest("import { type Page } from '@playwright/test';"), false);
	assert.equal(importsBareTest("import { expect } from '@playwright/test';"), false);
});

test('classifies spec files', () => {
	assert.equal(isMockedSpec('sql-workbench.spec.ts'), true);
	assert.equal(isMockedSpec('ossie-workbench.live.spec.ts'), false);
	assert.equal(isMockedSpec('fixtures/coverage.ts'), false);
});

test('every mocked e2e spec takes test from the coverage fixture', async () => {
	const directory = join(process.cwd(), 'e2e');
	const specs = (await readdir(directory)).filter(isMockedSpec);
	assert.ok(specs.length > 0, 'no mocked specs found — has e2e/ moved?');
	const offenders = [];
	for (const name of specs) {
		const source = await readFile(join(directory, name), 'utf8');
		if (importsBareTest(source)) offenders.push(name);
	}
	assert.deepEqual(
		offenders,
		[],
		`mocked specs must import test from ./fixtures/coverage so SAIKU_COVERAGE=1 records their page coverage: ${offenders.join(', ')}`
	);
});
