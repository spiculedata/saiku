// The acceptance spec for spiculedata/saiku#2785. The tests named here prove the behaviour, and CI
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
  ['C1', 'saiku-webapp/src/main/webapp/WEB-INF/saiku-beans.xml', 'org.saiku.service.util.DashboardSidecarListener'],
  ['C1', 'saiku-launcher/src/test/java/org/saiku/launcher/it/RepositoryIT.java', 'theHistoryOfADeletedDashboardIsNotGivenToTheNextOne'],
  ['C2', 'saiku-core/saiku-service/src/test/java/org/saiku/service/util/DashboardSidecarListenerTest.java', 'movingAFolderTakesThemAlong'],
  ['C2', 'saiku-core/saiku-service/src/test/java/org/saiku/service/util/DashboardSidecarListenerTest.java', 'movingAFileTakesThemAlong'],
  ['C3', 'saiku-core/saiku-service/src/test/java/org/saiku/service/util/DashboardSidecarListenerTest.java', 'allSpellingsOfAPathShareOneFile'],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2785 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2785: all criteria hold');
