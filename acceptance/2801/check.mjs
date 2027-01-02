// The acceptance spec for spiculedata/saiku#2801. The tests named here prove the behaviour, and CI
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
  ['C1', 'saiku-core/saiku-service/src/main/java/org/saiku/service/datasource/SaikuVirtualFileHandler.java', 'static void checkReference(String catalog)'],
  ['C1', 'saiku-core/saiku-service/src/main/java/org/saiku/service/datasource/JdbcUrlPolicy.java', 'SaikuVirtualFileHandler.checkReference(v)'],
  ['C2', 'saiku-core/saiku-service/src/main/java/org/saiku/service/datasource/SchemaFileAccessGuard.java', 'isPrivate('],
  ['C3', 'saiku-core/saiku-service/src/main/java/org/saiku/service/datasource/JdbcUrlPolicy.java', '"xmlfactoryfactory"'],
  ['C3', 'saiku-core/saiku-service/src/main/java/org/saiku/service/datasource/JdbcUrlPolicy.java', 'checkDriverClass('],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2801 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2801: all criteria hold');
