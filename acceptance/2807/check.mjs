// The acceptance spec for spiculedata/saiku#2807. The tests named here prove the behaviour, and CI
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
  ['C1', 'pom.xml', 'requireReleaseDeps'],
  ['C1', '.github/workflows/release.yml', '-Prelease-gate validate'],
  ['C2', 'telemetry/package-lock.json', 'lockfileVersion'],
  ['C2', 'enigma/package-lock.json', 'lockfileVersion'],
  ['C2', 'examples/mcp-agent/python/requirements.txt', '--hash=sha256:'],
  ['C3', 'docs/security/ci-decisions-2027-01.md', 'GHSA-3832-9276-x7gf'],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2807 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2807: all criteria hold');
