// The acceptance spec for spiculedata/saiku#2748. The tests named here prove the behaviour, and CI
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
  ['C1', 'saiku-core/saiku-service/src/main/java/org/saiku/repository/AtomicFiles.java', 'StandardCopyOption.ATOMIC_MOVE'],
  ['C1', 'saiku-core/saiku-service/src/main/java/org/saiku/repository/FilesystemRepositoryManager.java', 'AtomicFiles.write(resNode.toPath(), (String) file)'],
  ['C1', 'saiku-core/saiku-service/src/test/java/org/saiku/repository/AtomicFilesTest.java', 'void a_reader_only_ever_sees_a_complete_version('],
  ['C2', 'saiku-core/saiku-service/src/test/java/org/saiku/repository/AtomicFilesTest.java', 'void a_failed_write_keeps_the_old_content_and_leaves_nothing_behind('],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2748 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2748: all criteria hold');
