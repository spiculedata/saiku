// Acceptance spec for spiculedata/saiku#2429, run by the shared acceptance-spec
// runner (`command` spec, exit non-zero with the reason on stderr).
//
// #2429: monaco-editor bundles its own inlined DOMPurify
// (esm/vs/base/browser/dompurify/dompurify.js, imported by domSanitize.js)
// which the saiku-ui `dompurify` npm override cannot reach and lockfile
// scanners cannot see — monaco's ESM code never imports the npm package.
// Dependabot's 0.57.0 -> 0.58.0 bump refreshed the vendored copy from the
// affected 3.4.15 to 3.4.17 (patched for GHSA-cg2g-xh64-v4q7,
// GHSA-mrv2-3pqr-j5jr and GHSA-c6gr-qvv4-5v3f, all fixed in 3.4.17), but
// nothing recorded that state or the revisit obligation. This PR adds a
// comment entry above the override in saiku-ui/package.json that records the
// vendored-copy situation and instructs a DOMPurify.version re-check on every
// monaco-editor bump.
//
// This check is text-based so it runs in the bare command-spec environment
// (no node_modules): it pins the comment entry, its vendored-version and
// revisit content, and the monaco-editor version in the lockfile. On the base
// branch the manifest carries no such entry, so the spec is red there and
// green on the PR — the red-on-base proof the gate requires.

import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const root = join(here, '..', '..');
const readJson = (p) => JSON.parse(readFileSync(join(root, p), 'utf8'));

// C1: a comment entry above the overrides block records the vendored copy.
const pkg = readJson('saiku-ui/package.json');
const noteKey = Object.keys(pkg).find((k) => k.startsWith('//') && k !== '//workspaces' && k !== '//sbom');
assert.ok(noteKey, `package.json carries a "//" comment entry for the dompurify override (found: ${Object.keys(pkg).filter((k) => k.startsWith('//')).join(', ')})`);
const note = String(pkg[noteKey]);
assert.ok(/dompurify/i.test(note), 'the comment entry names dompurify');
assert.ok(/monaco/i.test(note), 'the comment entry names monaco-editor');
assert.ok(/vendored|inlined|bundles/i.test(note), 'the comment entry says the DOMPurify copy is vendored/inlined into monaco');
assert.ok(/esm\/vs\/base\/browser\/dompurify\/dompurify\.js/.test(note), 'the comment entry names the vendored file path');
assert.ok(/override/i.test(note), 'the comment entry ties the note to the dompurify override');

// C2: the note records the vendored version and the revisit check.
assert.ok(/3\.4\.17/.test(note), 'the comment entry records the vendored DOMPurify version (3.4.17 in monaco-editor 0.58.0)');
assert.ok(/0\.58\.0/.test(note), 'the comment entry names the monaco-editor release the vendored version was verified against');
assert.ok(/revisit|re-?check|before merging/i.test(note), 'the comment entry carries the revisit instruction for the next monaco bump');
assert.ok(/DOMPurify\.version/i.test(note), 'the revisit instruction points at DOMPurify.version in the vendored file');

// C3: the lockfile pins a monaco-editor release whose vendored DOMPurify is patched.
const lock = readJson('saiku-ui/package-lock.json');
const monaco = lock.packages && lock.packages['node_modules/monaco-editor'];
assert.ok(monaco, 'lockfile resolves node_modules/monaco-editor');
const m = String(monaco.version).match(/^(\d+)\.(\d+)\.(\d+)/);
assert.ok(m, `monaco-editor version "${monaco.version}" is parseable`);
const [major, minor] = [Number(m[1]), Number(m[2])];
assert.ok(major > 0 || minor >= 58, `monaco-editor ${monaco.version} is >= 0.58.0 (first release vendoring DOMPurify 3.4.17, patched)`);

console.log('acceptance/2429: override-side note records the vendored DOMPurify and the revisit check; monaco-editor is at a patched vendored release');
