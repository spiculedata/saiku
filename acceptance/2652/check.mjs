import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..', '..');
const failures = [];

// C1: the Maven build installs the Node 24 line the UI CI job uses.
const pom = readFileSync(join(root, 'saiku-webapp/pom.xml'), 'utf8');
const nodeVersion = pom.match(/<nodeVersion>v(\d+)\.\d+\.\d+<\/nodeVersion>/);
if (!nodeVersion) {
	failures.push('C1: saiku-webapp/pom.xml must declare a <nodeVersion>vMAJOR.MINOR.PATCH</nodeVersion>');
} else if (nodeVersion[1] !== '24') {
	failures.push(
		`C1: frontend-maven-plugin <nodeVersion> must be on the Node 24 line (found major ${nodeVersion[1]}); ` +
			'Node 22 resolved lockfiles npm ci under Maven could not satisfy (saiku#2652)',
	);
}

// C3: a CI-executed guard fails when the Maven Node major and ci.yml's drift.
const guard = readFileSync(join(root, 'scripts/node-drift.test.mjs'), 'utf8');
if (!/nodeVersion/.test(guard) || !/node-version/.test(guard)) {
	failures.push('C3: scripts/node-drift.test.mjs must compare the pom <nodeVersion> major against ci.yml node-version majors');
}
// The guard is picked up by the flake-policy job's `node --test "scripts/*.test.mjs"` glob;
// it is not named in ci.yml, so assert that glob still exists so the guard actually runs.
const ci = readFileSync(join(root, '.github/workflows/ci.yml'), 'utf8');
if (!/scripts\/\*\.test\.mjs/.test(ci)) {
	failures.push('C3: ci.yml must run the scripts/*.test.mjs glob (flake-policy job) so the drift guard executes');
}

if (failures.length) {
	failures.forEach((f) => process.stderr.write(f + '\n'));
	process.exit(1);
}
process.stdout.write('acceptance/2652: Maven Node toolchain is on the Node 24 CI line with a drift guard in the gate\n');
