// The acceptance spec for spiculedata/saiku#2760. The tests named here prove the behaviour, and CI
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
  ['C1', 'saiku-core/saiku-web/src/main/java/org/saiku/web/rest/resources/share/ShareViewResource.java', 'DISPLAY_SETTINGS'],
  ['C1', 'saiku-launcher/src/test/java/org/saiku/launcher/it/ShareAndEmbedLinksIT.java', 'void aSharedDashboardWithTileSettingsOpensForAGuest('],
  ['C2', 'saiku-core/saiku-web/src/main/java/org/saiku/web/rest/resources/share/ShareViewResource.java', 'FAIL_ON_UNKNOWN_PROPERTIES, false'],
  ['C2', 'saiku-core/saiku-web/src/test/java/org/saiku/web/rest/resources/share/ShareViewResourceTest.java', 'void settings_the_back_end_does_not_know_never_hide_the_dashboard('],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2760 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2760: all criteria hold');
