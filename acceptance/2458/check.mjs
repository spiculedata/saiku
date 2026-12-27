import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..', '..');
const failures = [];
const workflow = readFileSync(join(root, '.github/workflows/pr-metrics.yml'), 'utf8');
const tests = readFileSync(join(root, 'scripts/pr-metrics.test.mjs'), 'utf8');

// C1 + C2: the group keys on the PR number with the ref as the fallback.
if (
	!/\bgroup:\s*pr-metrics-\$\{\{\s*github\.event\.pull_request\.number\s*\|\|\s*github\.ref\s*\}\}/.test(workflow)
)
	failures.push(
		'C1/C2: pr-metrics.yml concurrency group must be pr-metrics-${{ github.event.pull_request.number || github.ref }}'
	);
if (!/^\s*cancel-in-progress:\s*true/m.test(workflow))
	failures.push('C1: cancel-in-progress must stay true — separate groups, not unthrottled runs');

// C3: the regression test that fails on the old workflow shape exists.
if (!/closed PR metrics runs have separate concurrency groups/.test(tests))
	failures.push('C3: scripts/pr-metrics.test.mjs must assert the concurrency group');
if (!/github\\?.event\\?.pull_request\\?.number/.test(tests))
	failures.push('C3: the regression test must assert the pull_request.number group expression');

if (failures.length) {
	failures.forEach((f) => process.stderr.write(f + '\n'));
	process.exit(1);
}
process.stdout.write('acceptance/2458: closed-PR metric runs are keyed per PR and regression-tested\n');
