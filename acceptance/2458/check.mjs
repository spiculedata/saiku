import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..', '..');
const failures = [];
const workflow = readFileSync(join(root, '.github/workflows/pr-metrics.yml'), 'utf8');
const tests = readFileSync(join(root, 'scripts/pr-metrics.test.mjs'), 'utf8');

// C1 + C2: the group keys on the PR number with the run ID as the fallback
// (saiku#2639: on a pull_request.closed event github.ref is the BASE branch, so a
// ref fallback would merge concurrent merged PRs into one group).
if (
	!/\bgroup:\s*pr-metrics-\$\{\{\s*github\.event\.pull_request\.number\s*\|\|\s*github\.run_id\s*\}\}/.test(workflow)
)
	failures.push(
		'C1/C2: pr-metrics.yml concurrency group must be pr-metrics-${{ github.event.pull_request.number || github.run_id }}'
	);
if (!/^\s*cancel-in-progress:\s*true/m.test(workflow))
	failures.push('C1: cancel-in-progress must stay true — separate groups, not unthrottled runs');

// C3: the regression test that fails on the old workflow shape exists.
if (!/workflow concurrency group is keyed per pull request/.test(tests))
	failures.push('C3: scripts/pr-metrics.test.mjs must assert the concurrency group');
if (!/github\\?.event\\?.pull_request\\?.number/.test(tests))
	failures.push('C3: the regression test must assert the pull_request.number group expression');

if (failures.length) {
	failures.forEach((f) => process.stderr.write(f + '\n'));
	process.exit(1);
}
process.stdout.write('acceptance/2458: closed-PR metric runs are keyed per PR and regression-tested\n');
