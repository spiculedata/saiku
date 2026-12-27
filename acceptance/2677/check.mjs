// Acceptance spec for spiculedata/saiku#2677, run by the shared acceptance-spec
// runner (`command` spec, exit non-zero with the reason on stderr).
//
// #2677: svelte 5.61 broke the <saiku-chart> embed element — the custom
// element no longer fetched once `server` and `path` were set, and a lone
// design-system bump installed a second svelte copy that broke the shared
// Snippet type. This PR moves both manifests to svelte ≥ 5.61 with a single
// hoisted copy, and fixes the vitest resolution for svelte ≥ 5.60, which gates
// `svelte/internal/init-operations` behind the `browser` export condition: the
// custom-element suites now run in a dedicated vitest project with the
// `browser` condition, while every other suite keeps node-like conditions.
//
// This check is text-based so it runs in the bare command-spec environment
// (no node_modules): it pins the manifest versions, the single-hoisted-copy
// lockfile shape, and the vite projects split. On the base branch the
// manifests still say ^5.58.0, so the spec is red there and green on the PR —
// the red-on-base proof the gate requires. The behavioral proof (all 10
// saiku-chart embed tests fetch once server+path are set, in either
// attribute/property order) is `src/embed/saiku-chart.test.ts` itself, run by
// `ci / build` on every push of this branch.

import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const root = join(here, '..', '..');
const readJson = (p) => JSON.parse(readFileSync(join(root, p), 'utf8'));

const atLeast561 = (range) => {
  const m = String(range).match(/^[\^~]?(\d+)\.(\d+)\.(\d+)/);
  assert.ok(m, `svelte range "${range}" is parseable`);
  const [major, minor] = [Number(m[1]), Number(m[2])];
  assert.ok(major > 5 || (major === 5 && minor >= 61), `svelte range "${range}" is ≥ 5.61.0`);
};

// C1: both manifests run svelte ≥ 5.61 together.
const uiPkg = readJson('saiku-ui/package.json');
const dsPkg = readJson('saiku-ui/design-system/package.json');
atLeast561(uiPkg.devDependencies.svelte);
atLeast561(dsPkg.devDependencies.svelte);

// C1: the lockfile keeps a single hoisted svelte ≥ 5.61 — no second copy
// nested under design-system (that copy broke the shared Snippet type).
const lock = readJson('saiku-ui/package-lock.json');
const packages = lock.packages ?? {};
const sveltePaths = Object.keys(packages).filter(
  (p) => p === 'node_modules/svelte' || p.endsWith('/node_modules/svelte'),
);
assert.deepEqual(
  sveltePaths,
  ['node_modules/svelte'],
  'C1: the lockfile has exactly one (hoisted) svelte entry',
);
atLeast561(packages['node_modules/svelte'].version);
const nestedDsSvelte = Object.keys(packages).filter((p) =>
  p.includes('design-system/node_modules/svelte'),
);
assert.deepEqual(nestedDsSvelte, [], 'C1: no svelte copy nested under design-system');

// C2: the vitest config splits the embed (custom-element) suites into a
// project that resolves with the `browser` condition, so
// svelte/internal/init-operations runs and the element mounts, renders and
// fetches; the node project keeps the rest on node-like conditions.
const vite = readFileSync(join(root, 'saiku-ui', 'vite.config.ts'), 'utf8');
assert.match(vite, /projects\s*:\s*\[/, 'C2: vitest config uses projects');
const projectsBody = vite.slice(vite.indexOf('projects: ['));
const customNameAt = projectsBody.indexOf("name: 'custom-elements'");
assert.ok(customNameAt > 0, 'C2: a custom-elements project exists');
assert.match(projectsBody, /conditions\s*:\s*\[[^\]]*'browser'/, 'C2: the custom-elements project resolves with the browser condition');
assert.match(projectsBody, /environment\s*:\s*'happy-dom'/, 'C2: the custom-elements project runs in happy-dom');
assert.match(projectsBody, /include\s*:\s*\['src\/embed\/saiku-\*\.test\.ts'\]/, 'C2: the custom-elements project owns the embed suites');
assert.match(
  projectsBody.slice(0, customNameAt),
  /exclude\s*:\s*\['src\/embed\/saiku-\*\.test\.ts'\]/,
  'C2: the node project excludes the embed suites',
);

// C2: the embed suite still covers both orders in which server/path arrive.
const test = readFileSync(join(root, 'saiku-ui', 'src', 'embed', 'saiku-chart.test.ts'), 'utf8');
assert.match(test, /server/, 'C2: the embed suite exercises the server input');
assert.match(test, /path/, 'C2: the embed suite exercises the path input');
assert.match(test, /attribute/i, 'C2: the embed suite covers setting inputs as attributes');
assert.match(test, /propert/i, 'C2: the embed suite covers setting inputs as properties');
assert.match(test, /saiku:(load|error)/, 'C2: the embed suite asserts the saiku:load / saiku:error events');

process.stdout.write(
  'acceptance/2677: svelte ≥ 5.61 in both manifests with a single hoisted lockfile copy, and the embed suites resolve with the browser condition\n',
);
