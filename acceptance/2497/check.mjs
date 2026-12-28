import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..', '..');
const read = (p) => readFileSync(join(root, p), 'utf8');
const failures = [];
const must = (re, why, source) => {
	if (!re.test(source)) failures.push(why);
};
const mustNot = (re, why, source) => {
	if (re.test(source)) failures.push(why);
};

const readme = read('README.md');
const contributing = read('CONTRIBUTING.md');
const agents = read('AGENTS.md');

// C1: build JDK, with the release-21 artifact distinction kept.
mustNot(/JDK 21 \+ Maven/, 'README must not say the build needs "JDK 21 + Maven"', readme);
mustNot(/JDK 21 \+ Maven/, 'CONTRIBUTING must not say the build needs "JDK 21 + Maven"', contributing);
must(/JDK 22/, 'README must state the JDK 22 build requirement', readme);
must(/JDK 22/, 'CONTRIBUTING must state the JDK 22 build requirement', contributing);
must(/release 21/, 'README must keep the main-artifacts-compile-at-release-21 distinction', readme);
must(/release 21/, 'CONTRIBUTING must keep the main-artifacts-compile-at-release-21 distinction', contributing);

// C2: CI platform.
mustNot(/Ubuntu and macOS/, 'CONTRIBUTING must not promise an "Ubuntu and macOS" CI run', contributing);
must(/Ubuntu/, 'CONTRIBUTING must describe the Ubuntu CI', contributing);

// C3: UI stack from the manifest.
mustNot(/SvelteKit 5/, 'README must not describe the UI as SvelteKit 5', readme);
must(/SvelteKit 3 \+ Svelte 5/, 'README must describe the UI as SvelteKit 3 + Svelte 5', readme);
mustNot(/SvelteKit 2/, 'AGENTS must not describe the UI as SvelteKit 2', agents);
must(/SvelteKit 3 \+ Svelte 5/, 'AGENTS must describe the UI as SvelteKit 3 + Svelte 5', agents);

// C4: GitHub Packages auth before the first build command; cross-references kept.
const authIndex = contributing.search(/Set up GitHub Packages auth|GitHub \*\*classic\*\* PAT/);
const buildIndex = contributing.indexOf('mvn verify');
if (authIndex === -1) failures.push('CONTRIBUTING must state the GitHub Packages authentication prerequisite');
if (buildIndex === -1) failures.push('CONTRIBUTING must contain a `mvn verify` build instruction');
if (authIndex !== -1 && buildIndex !== -1 && authIndex > buildIndex)
	failures.push('CONTRIBUTING must put the GitHub Packages auth prerequisite before the first `mvn verify`');
must(/TESTING\.md/, 'CONTRIBUTING must cross-reference TESTING.md for the build environment', contributing);

if (failures.length) {
	failures.forEach((f) => process.stderr.write(f + '\n'));
	process.exit(1);
}
process.stdout.write('acceptance/2497: contributor setup docs agree with the manifests and CI\n');
