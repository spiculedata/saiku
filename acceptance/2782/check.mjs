// The acceptance spec for spiculedata/saiku#2782. The tests named here prove the behaviour, and CI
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
  ['C1', 'saiku-launcher/src/main/java/org/saiku/launcher/SaikuLauncher.java', 'SessionCredentials.removeStale('],
  ['C1', 'saiku-launcher/src/test/java/org/saiku/launcher/it/SessionsAfterUserChangeIT.java', 'aSessionSurvivesARestartButNotANewPassword'],
  ['C2', 'saiku-launcher/src/test/java/org/saiku/launcher/SessionCredentialsTest.java', 'demo mode off'],
  ['C3', 'saiku-core/saiku-web/src/main/java/org/saiku/web/security/account/AccountStatusFilter.java', 'saiku.session.maxLifetimeDays'],
  ['C3', 'saiku-core/saiku-web/src/test/java/org/saiku/web/security/account/AccountStatusFilterTest.java', 'aSessionEndsAtItsMaximumAge'],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2782 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2782: all criteria hold');
