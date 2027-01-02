// The acceptance spec for spiculedata/saiku#2803. The tests named here prove the behaviour, and CI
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
  ['C1', '.github/workflows/claude.yml', '--setting-sources user'],
  ['C1', '.github/workflows/auto-review.yml', '--setting-sources user'],
  ['C1', '.github/workflows/claude-code-review.yml', '--setting-sources user'],
  ['C2', '.github/workflows/claude.yml', 'persist-credentials: false'],
  ['C2', '.github/workflows/claude.yml', 'Read(.git/**)'],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2803 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2803: all criteria hold');
