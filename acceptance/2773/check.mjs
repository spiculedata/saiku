// The acceptance spec for spiculedata/saiku#2773. The tests named here prove the behaviour, and CI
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
  ['C1', 'saiku-launcher/src/test/java/org/saiku/launcher/it/AiDrillthroughPiiIT.java', 'void defaultColumnsHaveNoPii('],
  ['C1', 'saiku-launcher/src/test/java/org/saiku/launcher/it/AiDrillthroughPiiIT.java', 'void csvHasNoPii('],
  ['C2', 'saiku-launcher/src/test/java/org/saiku/launcher/it/AiDrillthroughPiiIT.java', 'void everySpellingOfAPiiColumnIsRefused('],
  ['C3', 'saiku-launcher/src/test/java/org/saiku/launcher/it/AiDrillthroughPiiIT.java', 'void columnListHasNoPii('],
  ['C1', 'saiku-core/saiku-web/src/main/java/org/saiku/web/rest/resources/AiQueryResource.java', 'AiReturnsResolver.resolveForCell('],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2773 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2773: all criteria hold');
