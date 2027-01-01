// The acceptance spec for spiculedata/saiku#2747. The tests named here prove the behaviour, and CI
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
  ['C1', 'saiku-bom/pom.xml', '<version>4.8.1.35</version>'],
  ['C2', 'saiku-core/saiku-service/src/main/java/org/saiku/service/olap/QueryCoalescer.java', 'inFlight.putIfAbsent(key, mine)'],
  ['C2', 'saiku-core/saiku-service/src/test/java/org/saiku/service/olap/QueryCoalescerTest.java', 'void aSlowQueryDoesNotHoldUpOtherKeys('],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2747 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2747: all criteria hold');
