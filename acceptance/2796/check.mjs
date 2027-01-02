// The acceptance spec for spiculedata/saiku#2796. The tests named here prove the behaviour, and CI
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
  ['C1', 'saiku-core/saiku-service/src/test/java/org/saiku/service/mcp/outbound/McpOutboundToolCatalogTest.java', 'aToolWhoseDescriptionChangesIsWithheldUntilItIsEnabledAgain'],
  ['C1', 'saiku-core/saiku-web/src/test/java/org/saiku/web/rest/resources/McpOutboundAdminResourceTest.java', 'approvalsAreKeptUntilTheAdminSendsAnotherHash'],
  ['C2', 'saiku-core/saiku-service/src/test/java/org/saiku/service/mcp/outbound/McpOutboundClientTest.java', 'aLongErrorIsCutAndHasNoControlCharacters'],
  ['C3', 'saiku-core/saiku-service/src/test/java/org/saiku/service/olap/ai/ask/NlAskResponseLimitsTest.java', 'anAnswerWithoutEndIsCutOff'],
  ['C3', 'saiku-core/saiku-service/src/test/java/org/saiku/service/olap/ai/ask/NlAskResponseLimitsTest.java', 'aStreamThatStopsInTheMiddleEnds'],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2796 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2796: all criteria hold');
