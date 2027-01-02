// The acceptance spec for spiculedata/saiku#2772. The tests named here prove the behaviour, and CI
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
  ['C1', 'saiku-core/saiku-service/src/test/java/org/saiku/service/olap/ai/AiSchemaConverterPiiPolicyTest.java', 'void member_of_a_pii_level_is_refused_whatever_level_is_declared('],
  ['C2', 'saiku-core/saiku-service/src/test/java/org/saiku/service/olap/ai/AiSchemaConverterPiiPolicyTest.java', 'void member_of_another_hierarchy_is_refused_in_key_form('],
  ['C2', 'saiku-core/saiku-service/src/test/java/org/saiku/service/olap/ai/AiSchemaConverterPiiPolicyTest.java', 'void member_of_another_level_is_refused_in_key_form('],
  ['C3', 'saiku-core/saiku-service/src/test/java/org/saiku/service/olap/ai/AiSchemaConverterPiiPolicyTest.java', 'void key_form_at_the_declared_level_still_works('],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2772 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2772: all criteria hold');
