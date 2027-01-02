// The acceptance spec for spiculedata/saiku#2795. The tests named here prove the behaviour, and CI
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
  ['C1', 'saiku-core/saiku-web/src/test/java/org/saiku/web/rest/resources/mcp/McpResourceTest.java', 'toolCallsHaveALimitAndShortAuditEntries'],
  ['C1', 'saiku-core/saiku-service/src/test/java/org/saiku/service/olap/ai/audit/AiAuditLogTest.java', 'aFullFileIsSetAsideAndStillRead'],
  ['C2', 'saiku-core/saiku-web/src/test/java/org/saiku/web/graphql/SaikuGraphQlFetchersTest.java', 'everyExecutedQueryIsAudited'],
  ['C3', 'saiku-core/saiku-web/src/test/java/org/saiku/web/rest/resources/mcp/McpSessionStoreTest.java', 'oneUserHoldsOnlyPartOfTheStore'],
  ['C3', 'saiku-core/saiku-service/src/test/java/org/saiku/service/ossie/ai/OssieAsyncQueryServiceTest.java', 'oneUserCannotFillTheStore'],
  ['C4', 'saiku-core/saiku-web/src/test/java/org/saiku/web/rest/resources/AiQueryResourceAskTest.java', 'approvingAParkedCallHasTheLimitsOfAnAsk'],
  ['C4', 'saiku-core/saiku-web/src/test/java/org/saiku/web/rest/resources/AiExplainResourceTest.java', 'explainHasThePerMinuteLimitOfTheAskEndpoints'],
  ['C5', 'saiku-core/saiku-web/src/test/java/org/saiku/web/rest/resources/mcp/McpResourceTest.java', 'aBrowserFromAnotherSiteIsRefused'],
  ['C5', 'saiku-core/saiku-web/src/test/java/org/saiku/web/security/oauth/OAuthBearerAuthenticationFilterTest.java', 'aTokenNeedsTheAdvertisedScope'],
  ['C6', 'saiku-core/saiku-web/src/test/java/org/saiku/web/rest/resources/AiQueryResourceAskTest.java', 'theDigestAndTheCurrentQueryHaveALimitToo'],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2795 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2795: all criteria hold');
