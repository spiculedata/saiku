// The acceptance spec for spiculedata/saiku#2750. The tests named here prove the behaviour, and CI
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
  ['C1', 'saiku-core/saiku-web/src/main/java/org/saiku/web/rest/resources/UserPreferencesResource.java', 'synchronized (LOCKS.forKey('],
  ['C1', 'saiku-core/saiku-web/src/test/java/org/saiku/web/rest/resources/UserPreferencesResourceTest.java', 'void differentKeysSavedAtOnceAreAllKept('],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2750 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2750: all criteria hold');
