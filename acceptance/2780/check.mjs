// The acceptance spec for spiculedata/saiku#2780. The tests named here prove the behaviour, and CI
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
  ['C1', 'saiku-core/saiku-service/src/main/java/org/saiku/service/sqlworkbench/ReadOnlySqlGuard.java', 'FORBIDDEN_PREFIXES'],
  ['C1', 'saiku-core/saiku-service/src/main/java/org/saiku/service/sqlworkbench/ReadOnlySqlGuard.java', 'checkTableFunction(call.operand(0))'],
  ['C2', 'saiku-core/saiku-service/src/main/java/org/saiku/service/sqlworkbench/SqlWorkbenchService.java', 'saiku.sqlworkbench.allowWithoutReadOnlySession'],
  ['C2', 'saiku-core/saiku-service/src/test/java/org/saiku/service/sqlworkbench/SqlWorkbenchServiceTest.java', 'anEngineWithoutAReadOnlySessionNeedsAnAdminSetting'],
  ['C3', 'saiku-core/saiku-service/src/test/java/org/saiku/service/sqlworkbench/ReadOnlySqlGuardTest.java', 'functionsWithSideEffectsAreRefusedOnEveryEngine'],
  ['C3', 'saiku-core/saiku-service/src/test/java/org/saiku/service/sqlworkbench/ReadOnlySqlGuardTest.java', 'ordinaryFunctionsStayAllowed'],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2780 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2780: all criteria hold');
