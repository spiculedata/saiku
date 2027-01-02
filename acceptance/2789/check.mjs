// The acceptance spec for spiculedata/saiku#2789. The tests named here prove the behaviour, and CI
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
  ['C1', 'saiku-core/saiku-service/src/main/java/org/saiku/service/util/export/CsvExporter.java', 'boolean startsLikeFormula('],
  ['C1', 'saiku-core/saiku-service/src/main/java/org/saiku/service/schedule/delivery/CellSetCsvWriter.java', 'CsvExporter.startsLikeFormula(raw)'],
  ['C1', 'saiku-ui/src/lib/ossie/exportCsv.ts', 'neutralizeCsvFormula(String(v))'],
  ['C2', 'saiku-core/saiku-service/src/test/java/org/saiku/service/schedule/delivery/CellSetCsvWriterTest.java', 'defusesAFormulaBehindLeadingBlanks'],
  ['C2', 'saiku-core/saiku-service/src/test/java/org/saiku/service/util/export/CsvExporterTest.java', 'aFormulaBehindLeadingBlanksIsNeutralised'],
  ['C2', 'saiku-ui/src/lib/ossie/exportCsv.test.ts', '(#2789)'],
  ['C2', 'saiku-ui/src/lib/sqlworkbench/csv.test.ts', '(#2789)'],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2789 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2789: all criteria hold');
