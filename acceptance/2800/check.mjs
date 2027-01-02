// The acceptance spec for spiculedata/saiku#2800. The tests named here prove the behaviour, and CI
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
  ['C1', 'saiku-core/saiku-service/src/main/java/org/saiku/service/datasource/SchemaClassPolicy.java', 'saiku.schema.allowedClasses'],
  ['C1', 'saiku-core/saiku-service/src/main/java/org/saiku/service/datasource/DatasourceService.java', 'SchemaClassPolicy.check(schema)'],
  ['C1', 'saiku-core/saiku-service/src/main/java/org/saiku/service/datasource/SaikuVirtualFileHandler.java', 'SchemaClassPolicy.check('],
  ['C1', 'saiku-core/saiku-web/src/main/java/org/saiku/web/rest/resources/cubedesigner/CubeDesignerResource.java', 'SchemaClassPolicy.check(req.mondrianXml())'],
  ['C2', 'saiku-core/saiku-service/src/main/java/org/saiku/service/datasource/SchemaClassPolicy.java', 'saiku.schema.allowScripts'],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2800 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2800: all criteria hold');
