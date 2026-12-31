// The acceptance spec for spiculedata/saiku#2751. The tests named here prove the behaviour, and CI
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
  ['C1', 'saiku-core/saiku-web/src/main/java/org/saiku/web/service/SessionService.java', 'private void endLogin('],
  ['C1', 'saiku-core/saiku-web/src/test/java/org/saiku/web/service/SessionServiceSessionPersistenceTest.java', 'void logging_out_in_one_browser_leaves_the_other_logged_in('],
  ['C1', 'saiku-core/saiku-web/src/test/java/org/saiku/web/service/SessionServiceSessionPersistenceTest.java', 'void a_timeout_of_the_latest_login_leaves_the_earlier_one_logged_in('],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2751 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2751: all criteria hold');
