// The acceptance spec for spiculedata/saiku#2797. The tests named here prove the behaviour, and CI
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
  ['C1', 'saiku-core/saiku-web/src/test/java/org/saiku/web/rest/resources/Query2ResourceErrorStatusTest.java', 'aWarehouseFailureIsReportedByReferenceOnly'],
  ['C1', 'saiku-core/saiku-web/src/test/java/org/saiku/web/rest/resources/ExporterResourceTest.java', 'noExportReturnsTheTextOfAnException'],
  ['C1', 'saiku-core/saiku-service/src/test/java/org/saiku/service/olap/ai/ask/AnthropicNlAskProviderTest.java', 'theErrorBodyOfTheProviderStaysInTheLog'],
  ['C1', 'saiku-core/saiku-service/src/test/java/org/saiku/service/sqlworkbench/SqlWorkbenchServiceTest.java', 'aQueryErrorHasNoPasswordOfAUrl'],
  ['C2', 'saiku-core/saiku-service/src/test/java/org/saiku/log/LogPatternTest.java', 'anExceptionCannotForgeALogEntry'],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2797 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2797: all criteria hold');
