import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..', '..');
const failures = [];
const files = ['labeler.yml', 'preview-env.yml', 'tier-classifier.yml'];

for (const file of files) {
	const path = join('.github/workflows', file);
	const source = readFileSync(join(root, path), 'utf8');
	// C1: the manual health-check trigger exists.
	if (!/^on:|\non:/.test(source) || !/^  workflow_dispatch:\s*$/m.test(source))
		failures.push(`C1: ${file} must declare a workflow_dispatch trigger`);
	// C2: the pull_request_target trigger is untouched.
	if (!/^  pull_request_target:\s*$/m.test(source))
		failures.push(`C2: ${file} must keep its pull_request_target trigger`);
	if (file === 'preview-env.yml' && !/branches:\s*\[development\]/.test(source))
		failures.push('C2: preview-env.yml must keep its branches: [development] filter');
}

if (failures.length) {
	failures.forEach((f) => process.stderr.write(f + '\n'));
	process.exit(1);
}
process.stdout.write('acceptance/2640: the three PR-target workflows are also manually dispatchable\n');
