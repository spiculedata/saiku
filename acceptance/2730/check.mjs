// The acceptance spec for spiculedata/saiku#2730, run by
// `node .github/scripts/acceptance-runner.mjs run --dir acceptance/2730`.
//
// OssieShelfSqlTranslator.literal() emitted any number-like value unquoted, whatever the column's
// type, so `code EQ "007"` on a VARCHAR column became `"code" = 007`. Literal typing now follows
// the field's declared datatype. Behaviour is proven by the unit tests and the H2 IT named below;
// each claim pins a test or the code shape those tests rely on, so the tests cannot be emptied
// without this going red.
//
// Fails on the base commit (the shape-based literal and none of the tests below exist there).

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

const impl = read('saiku-core/saiku-service/src/main/java/org/saiku/service/ossie/OssieShelfSqlTranslator.java');
const dto = read('saiku-core/saiku-service/src/main/java/org/saiku/service/ossie/OssieModelDto.java');
const test = read('saiku-core/saiku-service/src/test/java/org/saiku/service/ossie/OssieShelfSqlTranslatorTest.java');
const it = read('saiku-core/saiku-sql/src/test/java/org/saiku/service/ossie/OssieShelfLiteralTypingIT.java');

const failures = [];
const claim = (criterion, what, holds) => {
  if (!holds) failures.push(`${criterion}: ${what}`);
};
const body = (src, name) => {
  const start = src.indexOf(`public void ${name}(`);
  if (start < 0) return '';
  const end = src.indexOf('@Test', start);
  return src.slice(start, end < 0 ? undefined : end);
};
// ---- C1 ----
claim('C1', 'OssieModelDto.Field carries a datatype', /public String getDatatype\(\)/.test(dto));
claim('C1', 'literal() no longer passes a number-shaped value through on its shape alone',
  !/if \(v\.matches\("-\?\\\\d\+\(\\\\\.\\\\d\+\)\?"\)\) return v;/.test(impl));
const c1 = body(test, 'numberLikeValuesOnATextFieldAreQuotedForEveryOperator');
for (const op of ['EQ', 'NEQ', 'LT', 'LTE', 'GT', 'GTE', 'IN', 'BETWEEN']) {
  claim('C1', `the unit test covers ${op} on a text field`, c1.includes(`"${op}"`));
}
claim('C1', 'the unit test runs for MySQL and Postgres warehouses', /jdbc:mysql:/.test(test) && /jdbc:postgresql:/.test(test) && /WAREHOUSES/.test(c1));
claim('C1', 'the unit test asserts a quoted 007', c1.includes(" = '007'"));
const c1it = body(it, 'textFieldEqualityMatchesOnlyTheExactString');
claim('C1', 'the H2 IT asserts 007 matches exactly one row', /assertEquals\(1, count\(filter\("code", "EQ", "007"\)\)\)/.test(c1it));
claim('C1', 'the H2 IT covers IN and BETWEEN on the text field', /"IN"/.test(body(it, 'textFieldInAndBetweenCompareAsStrings')) && /"BETWEEN"/.test(body(it, 'textFieldInAndBetweenCompareAsStrings')));

// ---- C2 ----
const colTypes = read('saiku-core/saiku-service/src/main/java/org/saiku/service/ossie/CalciteColumnTypes.java');
const service = read('saiku-core/saiku-service/src/main/java/org/saiku/service/ossie/OssieQueryService.java');
claim('C2', 'column types are read from the connection metadata', /getColumns\(/.test(colTypes) && /DATA_TYPE/.test(colTypes));
claim('C2', 'OssieQueryService passes the connection\'s column types to the translator', /CalciteColumnTypes\.of\(/.test(service));
claim('C2', 'the literal falls back to the column type only when no datatype is declared', /NUMERIC_SQL_TYPES\.contains\(columnSqlType\)/.test(impl));
const c2 = body(test, 'numberLikeValuesOnAFieldWithNoDeclaredDatatypeAreQuoted');
claim('C2', 'a unit test pins quoting when neither datatype nor column type is known', c2.includes("IN ('007', '7', '-1.50')"));
claim('C2', 'a unit test pins a bare fraction on an undeclared INTEGER column',
  body(test, 'undeclaredFieldOnANumericColumnEmitsABareNumberIncludingFractions').includes('> -0.50'));
claim('C2', 'a unit test pins quoting on an undeclared text column', body(test, 'undeclaredFieldOnATextColumnIsQuoted').includes("= '007'"));
claim('C2', 'a unit test pins the declared datatype winning over the column type', /declaredDatatypeWinsOverTheColumnType/.test(test));
claim('C2', 'the H2 IT pins qty > -0.50 on an undeclared INTEGER column',
  /count\(filter\("untyped_qty", "GT", "-0.50"\)\)/.test(body(it, 'undeclaredNumericColumnComparesNumericallyFromItsActualType')));
claim('C2', 'the H2 IT pins 007 on an undeclared VARCHAR column',
  /count\(filter\("untyped_code", "EQ", "007"\)\)/.test(body(it, 'undeclaredTextColumnMatchesOnlyTheExactString')));
claim('C2', 'the H2 IT runs a legacy model through OssieQueryService',
  /serviceCount\(filter\("qty", "GT", "-0.50"\)\)/.test(body(it, 'serviceTypesLiteralsFromTheColumnsOfALegacyModel')));

// ---- C3 ----
claim('C3', 'literal typing reads the field\'s declared datatype', /field\.getDatatype\(\)/.test(impl) && /NUMERIC_DATATYPES/.test(impl));
const c3 = body(test, 'numericFieldsStillCompareNumerically');
claim('C3', 'a unit test pins bare numbers for numeric fields', c3.includes('= 1997') && c3.includes('IN (2024, 2025)'));
const c3b = body(test, 'nonNumericValueOnANumericFieldIsRefused');
claim('C3', 'a unit test pins refusal of a non-number on a numeric field', /IllegalArgumentException/.test(c3b));
claim('C3', 'the H2 IT shows numeric fields compare numerically', /"qty", "GT", "-0.50"/.test(body(it, 'numericFieldStillComparesNumerically')));

// ---- C4 ----
claim('C4', 'the saiku#2319 guard message is unchanged',
  impl.includes('its SQL dialect treats backslash as an escape character; saiku#2319'));
const c4 = body(test, 'backslashGuardIsUnchangedForTextFields');
claim('C4', 'a unit test pins the guard on a text field', /saiku#2319/.test(c4) && /WAREHOUSES\.get\(0\)/.test(c4));

if (failures.length > 0) {
  console.error(failures.join('\n'));
  process.exit(1);
}
console.log('acceptance/2730: all criteria hold');
