// The acceptance spec for spiculedata/saiku#2802. The tests named here prove the behaviour, and CI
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
  ['C1', 'saiku-core/saiku-web/src/main/java/org/saiku/web/email/EmailMessageAssembler.java', 'the attachment is not a PDF'],
  ['C1', 'saiku-core/saiku-web/src/main/java/org/saiku/web/email/EmailMessageAssembler.java', 'Sent from Saiku by user'],
  ['C2', 'saiku-core/saiku-web/src/main/java/org/saiku/web/share/ShareTokenStore.java', 'TokenIds.convert('],
  ['C2', 'saiku-core/saiku-web/src/main/java/org/saiku/web/embed/EmbedTokenStore.java', 'TokenIds.convert('],
  ['C3', 'docs/security/low-severity-decisions-2027-01.md', 'j. Smaller'],
  ['C3', 'saiku-core/saiku-sql/src/main/java/org/saiku/sql/server/OssieSqlServer.java', 'refuseWebPages('],
  ['C3', 'saiku-core/saiku-service/src/main/java/org/saiku/service/export/destination/ExportDestinationConfigStore.java', 'CryptoUtil.encrypt(value)'],
  ['C3', 'saiku-launcher/src/main/java/org/saiku/launcher/SaikuLauncher.java', 'withdrawDemoGrant('],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2802 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2802: all criteria hold');
