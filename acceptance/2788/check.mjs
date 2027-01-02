// The acceptance spec for spiculedata/saiku#2788. The tests named here prove the behaviour, and CI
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
  ['C1', 'saiku-ui/src/lib/dashboard/conditionalFormat.ts', 'ownColor(rule.colors?.[band])'],
  ['C2', 'saiku-ui/src/lib/dashboard/cssSanitiser.ts', 'ALLOWED_POSITION'],
  ['C3', 'saiku-ui/src/lib/dashboard/conditionalFormat.test.ts', 'the style string never holds anything but colours'],
  ['C3', 'saiku-ui/src/lib/dashboard/cssSanitiser.test.ts', 'position is one of the harmless values'],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2788 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2788: all criteria hold');
