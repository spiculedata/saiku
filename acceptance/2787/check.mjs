// The acceptance spec for spiculedata/saiku#2787. The tests named here prove the behaviour, and CI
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
  ['C1', 'saiku-ui/src/lib/dashboard/cssSanitiser.ts', 'return isLocalRef(u);'],
  ['C1', 'saiku-ui/src/lib/dashboard/custom/echartsOption.ts', 'return isLocalRef(s);'],
  ['C1', 'saiku-ui/src/embed/embedResource.ts', 'isLocalRef(s) ? s : null'],
  ['C2', 'saiku-ui/src/lib/dashboard/cssSanitiser.test.ts', 'which a browser reads as //host'],
  ['C2', 'saiku-ui/src/lib/dashboard/custom/echartsOption.test.ts', 'which a browser reads as //host'],
  ['C2', 'saiku-ui/src/embed/embedResource.test.ts', 'which a browser reads as //host'],
  ['C3', 'saiku-ui/src/lib/dashboard/cssSanitiser.test.ts', 'keeps relative and data: references'],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2787 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2787: all criteria hold');
