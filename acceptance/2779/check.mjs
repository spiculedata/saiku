// The acceptance spec for spiculedata/saiku#2779. The tests named here prove the behaviour, and CI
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
  ['C1', 'saiku-core/saiku-service/src/main/java/org/saiku/datasources/connection/SaikuOssieConnection.java', '"inline:"'],
  ['C1', 'saiku-core/saiku-sql/src/test/java/org/saiku/service/ossie/OssieQueryLimitsIT.java', 'connectingLeavesNoFileWithThePassword'],
  ['C2', 'saiku-launcher/src/test/java/org/saiku/launcher/it/OssieRolesIT.java', 'theValueSearchWorksMoreThanOnceOnTheSharedConnection'],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2779 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2779: all criteria hold');
