// The acceptance spec for spiculedata/saiku#2753. The tests named here prove the behaviour, and CI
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
  ['C1', 'saiku-core/saiku-service/src/main/java/org/saiku/service/olap/ThinQueryService.java', 'columns.getColumnLabel(i + 1)'],
  ['C1', 'saiku-core/saiku-service/src/test/java/org/saiku/service/olap/ThinQueryServiceDrillthroughCaptionsCloseTest.java', 'void headingsFollowTheColumnsOfTheResult('],
  ['C2', 'saiku-core/saiku-service/src/main/java/org/saiku/service/util/export/CsvExporter.java', 'getMetaData().getColumnLabel('],
  ['C2', 'saiku-launcher/src/test/java/org/saiku/launcher/it/SharedResultIT.java', 'void drillThroughHeadingsMatchTheCsvExport('],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2753 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2753: all criteria hold');
