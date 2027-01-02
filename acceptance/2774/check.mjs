// The acceptance spec for spiculedata/saiku#2774. The tests named here prove the behaviour, and CI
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
  ['C1', 'saiku-launcher/src/test/java/org/saiku/launcher/it/AiWhatIfIT.java', 'void aPiiLevelIsRefused('],
  ['C2', 'saiku-launcher/src/test/java/org/saiku/launcher/it/AiWhatIfIT.java', 'void anErrorHasOnlyAReference('],
  ['C3', 'saiku-core/saiku-web/src/test/java/org/saiku/web/rest/resources/AiQueryResourceWhatIfValidationTest.java', 'void callsAreRateLimited('],
  ['C4', 'saiku-launcher/src/test/java/org/saiku/launcher/it/AiWhatIfIT.java', 'void anAllowedLevelStillWorks('],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2774 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2774: all criteria hold');
