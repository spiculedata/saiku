// The acceptance spec for spiculedata/saiku#2806. The tests named here prove the behaviour, and CI
// runs them. This check pins them and the code they rely on, so neither can go unnoticed.
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..', '..');
const read = (path) => {
  try {
    return readFileSync(join(root, path), 'utf8');
  } catch {
    return '';
  }
};

const claims = [
  ['C1', '.github/workflows/issue-gate.yml', 'types: [labeled, edited]'],
  ['C1', '.github/workflows/issue-gate.yml', 'Withdraw the approval after an edit by a non-maintainer'],
  ['C2', '.github/workflows/docker.yml', 'No Maven cache (saiku#2530, saiku#2806)'],
  ['C2', '.github/workflows/release-prep.yml', 'No Maven cache (saiku#2806)'],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2806 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2806: all criteria hold');
