// The acceptance spec for spiculedata/saiku#2775. The tests named here prove the behaviour, and CI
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
  ['C1', 'saiku-core/saiku-web/src/main/java/org/saiku/web/rest/resources/AiOssieResource.java', 'private void checkRawRows('],
  ['C1', 'saiku-core/saiku-web/src/test/java/org/saiku/web/rest/resources/AiOssieResourcePolicyTest.java', 'query_without_values_is_raw_rows'],
  ['C2', 'saiku-core/saiku-web/src/main/java/org/saiku/web/rest/resources/AiOssieResource.java', 'req.getLimit() > MAX_RAW_ROWS'],
  ['C3', 'saiku-core/saiku-service/src/main/java/org/saiku/service/ossie/OssieQueryService.java', 'QueryGuardrails.applyQueryTimeout(stmt)'],
  ['C3', 'saiku-core/saiku-sql/src/test/java/org/saiku/service/ossie/OssieQueryLimitsIT.java', 'theServerRowLimitHoldsForEveryRequestedLimit'],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2775 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2775: all criteria hold');
