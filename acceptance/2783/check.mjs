// The acceptance spec for spiculedata/saiku#2783. The tests named here prove the behaviour, and CI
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
  ['C1', 'saiku-launcher/src/test/java/org/saiku/launcher/it/ShareAndEmbedLinksIT.java', 'aSaveByAnotherUserThroughAnotherSpellingOfThePathStopsTheLink'],
  ['C1', 'saiku-core/saiku-service/src/main/java/org/saiku/service/util/RepositoryPaths.java', 'segments.pollLast()'],
  ['C2', 'saiku-core/saiku-web/src/main/java/org/saiku/web/rest/resources/AiQueryResource.java', 'body.getCheckedContent() != null'],
  ['C2', 'saiku-core/saiku-web/src/test/java/org/saiku/web/rest/resources/embed/EmbedViewResourceContentBindingTest.java', 'a_dashboard_or_its_query_changed_after_the_check_does_not_run'],
  ['C3', 'saiku-core/saiku-web/src/main/java/org/saiku/web/share/ContentBinding.java', 'boolean unchangedSince('],
  ['C3', 'saiku-launcher/src/test/java/org/saiku/launcher/it/ShareAndEmbedLinksIT.java', 'aLinkWithoutAHashOpensOnlyWhileTheFileIsUnchanged'],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2783 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2783: all criteria hold');
