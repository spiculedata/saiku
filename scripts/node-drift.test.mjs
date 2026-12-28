// saiku#2652 — Maven/UI Node drift guard.
//
// saiku-webapp builds saiku-ui through frontend-maven-plugin, which installs its
// own Node (`<nodeVersion>` in saiku-webapp/pom.xml). The UI CI job
// (`.github/workflows/ci.yml`) installs the distro Node via actions/setup-node.
// When those majors drift, a saiku-ui lockfile update can pass the UI job and
// still break `npm ci` under Maven (EUSAGE: missing packages in the lock file),
// which is exactly how the required `ci` check went red on PRs #2644, #2645 and
// #2650 while their UI jobs stayed green.
//
// This test fails the `ci / flake-policy` job (it runs `node --test
// "scripts/*.test.mjs"`) whenever the Maven Node major and any `node-version:`
// major declared in ci.yml drift apart.
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { test } from 'node:test';
import assert from 'node:assert/strict';

const root = join(dirname(fileURLToPath(import.meta.url)), '..');

function mavenNodeMajor() {
	const pom = readFileSync(join(root, 'saiku-webapp/pom.xml'), 'utf8');
	const match = pom.match(/<nodeVersion>v(\d+)\.\d+\.\d+<\/nodeVersion>/);
	assert.ok(match, 'saiku-webapp/pom.xml must declare a <nodeVersion>vMAJOR.MINOR.PATCH</nodeVersion>');
	return Number(match[1]);
}

function ciNodeMajors() {
	const ci = readFileSync(join(root, '.github/workflows/ci.yml'), 'utf8');
	const majors = [...ci.matchAll(/^\s*node-version:\s*["']?(\d+)(?:\.\d+)?(?:\.\d+)?["']?\s*$/gm)].map((m) => Number(m[1]));
	assert.ok(majors.length > 0, '.github/workflows/ci.yml must declare at least one node-version');
	return majors;
}

test('frontend-maven-plugin Node major matches the Node major every ci.yml job uses', () => {
	const maven = mavenNodeMajor();
	const ci = ciNodeMajors();
	const drifted = ci.filter((major) => major !== maven);
	assert.deepEqual(
		drifted,
		[],
		`Node drift detected: saiku-webapp/pom.xml <nodeVersion> uses major ${maven} but ci.yml declares ` +
			`majors ${[...new Set(ci)].join(', ')}. Align them (see saiku#2652): a saiku-ui lockfile that ` +
			`satisfies the UI job's Node can fail npm ci under the Maven build otherwise.`,
	);
});
