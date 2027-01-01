// The acceptance spec for spiculedata/saiku#2755. The tests named here prove the behaviour, and CI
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
  ['C1', 'saiku-launcher/src/test/java/org/saiku/launcher/it/QueriesBesideReloadIT.java', 'void queriesBesideReloadsNeverFail('],
  ['C2', 'saiku-launcher/src/test/java/org/saiku/launcher/it/XmlaSharedConnectionIT.java', 'void xmlaBesideOrdinaryQueriesNeverFails('],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2755 ${criterion}: ${path} no longer contains "${text}"`);
}
// The fix is in Mondrian 4.8.1.35, so that version or a later one must be used.
const mondrian = read('saiku-bom/pom.xml').match(/<artifactId>mondrian<\/artifactId>\s*<version>([\d.]+)<\/version>/)?.[1] ?? '0';
const isOlder = mondrian.localeCompare('4.8.1.35', 'en', { numeric: true }) < 0;
if (isOlder) console.error(`#2755 C1: saiku-bom/pom.xml uses Mondrian ${mondrian}, older than 4.8.1.35`);

if (failures.length || isOlder) process.exit(1);
console.log('#2755: all criteria hold');
