import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..', '..');
const failures = [];

// C1: the SQL workbench spec imports the coverage fixture.
const spec = readFileSync(join(root, 'saiku-ui/e2e/sql-workbench.spec.ts'), 'utf8');
if (!/from\s+'\.\.?\/fixtures\/coverage'/.test(spec))
	failures.push("C1: sql-workbench.spec.ts must import test (and the other bindings) from './fixtures/coverage'");
if (/import\s*\{[^}]*\btest\b[^}]*\}\s*from\s*'@playwright\/test'/.test(spec))
	failures.push('C1: sql-workbench.spec.ts must not import test from bare @playwright/test');

// C2: the guard exists, targets bare @playwright/test, and CI runs it.
const guard = readFileSync(join(root, 'saiku-ui/scripts/e2e-fixture-guard.test.mjs'), 'utf8');
if (!/importsBareTest|@playwright\/test/.test(guard))
	failures.push('C2: the guard must detect a bare @playwright/test test import');
const ci = readFileSync(join(root, '.github/workflows/ci.yml'), 'utf8');
if (!/e2e-fixture-guard\.test\.mjs/.test(ci))
	failures.push('C2: the ui job in ci.yml must execute scripts/e2e-fixture-guard.test.mjs');

// C3: the live specs are exempt.
if (!/live\.spec/.test(guard))
	failures.push('C3: the guard must exempt the *.live.spec.ts files');

if (failures.length) {
	failures.forEach((f) => process.stderr.write(f + '\n'));
	process.exit(1);
}
process.stdout.write('acceptance/2634: mocked e2e specs are pinned to the coverage fixture by a CI guard\n');
