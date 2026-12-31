// The acceptance spec for spiculedata/saiku#2756. The tests named here prove the behaviour, and CI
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
  ['C1', 'saiku-core/saiku-service/src/main/java/org/saiku/service/datasource/RepositoryDatasourceManager.java', 'public SaikuDatasource replaceDatasource('],
  ['C1', 'saiku-core/saiku-service/src/test/java/org/saiku/service/datasource/RepositoryDatasourceManagerDeleteTest.java', 'void replacing_a_descriptor_stored_under_another_file_name_leaves_one('],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2756 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2756: all criteria hold');
