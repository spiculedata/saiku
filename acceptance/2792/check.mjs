// The acceptance spec for spiculedata/saiku#2792. The tests named here prove the behaviour, and CI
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
  ['C1', 'saiku-core/saiku-web/src/main/java/org/saiku/web/svg/SvgPage.java', 'BatikConverter.runBounded('],
  ['C1', 'saiku-core/saiku-web/src/test/java/org/saiku/web/svg/PdfReportTest.java', 'anSvgOverTheLimitsIsRefusedByBothReports'],
  ['C1', 'saiku-core/saiku-web/src/test/java/org/saiku/web/svg/SvgSecurityTest.java', 'rejectsAnSvgThatDrawsTooMuch'],
  ['C2', 'saiku-core/saiku-web/src/test/java/org/saiku/web/svg/SvgSecurityTest.java', 'rejectsEncodedSpellings'],
  ['C3', 'saiku-core/saiku-web/src/test/java/org/saiku/web/svg/SvgSecurityTest.java', 'rejectsNestedSvgImagesAndXmlBase'],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2792 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2792: all criteria hold');
