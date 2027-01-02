// The acceptance spec for spiculedata/saiku#2749. The tests named here prove the behaviour, and CI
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
  ['C1', 'saiku-core/saiku-service/src/main/java/org/saiku/service/comments/CommentService.java', 'synchronized (locks.forKey(RepositoryPaths.normalize(dashboardPath)))'],
  ['C1', 'saiku-core/saiku-service/src/test/java/org/saiku/service/comments/CommentServiceTest.java', 'void comments_added_and_deleted_at_once_are_all_kept('],
  ['C2', 'saiku-core/saiku-service/src/main/java/org/saiku/service/history/DashboardHistoryService.java', 'synchronized (locks.forKey(RepositoryPaths.normalize(dashboardPath)))'],
  ['C2', 'saiku-core/saiku-service/src/test/java/org/saiku/service/history/DashboardHistoryServiceTest.java', 'void versions_archived_at_once_are_all_kept('],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2749 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2749: all criteria hold');
