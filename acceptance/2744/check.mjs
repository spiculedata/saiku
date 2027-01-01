// The acceptance spec for spiculedata/saiku#2744. The tests named here prove the behaviour, and CI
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
  ['C1', 'saiku-core/saiku-service/src/main/java/org/saiku/service/datasource/DatasourceService.java', 'datasources.replaceDatasource('],
  ['C1', 'saiku-core/saiku-service/src/main/java/org/saiku/service/datasource/RepositoryDatasourceManager.java', 'synchronized (datasourcesLock)'],
  ['C1', 'saiku-core/saiku-service/src/test/java/org/saiku/service/datasource/RepositoryDatasourceManagerDeleteTest.java', 'void a_save_beside_a_reload_or_another_save_never_fails_or_loses_the_datasource('],
  ['C2', 'saiku-core/saiku-service/src/test/java/org/saiku/service/datasource/RepositoryDatasourceManagerDeleteTest.java', 'void a_replacement_that_cannot_be_saved_keeps_the_old_datasource('],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2744 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2744: all criteria hold');
