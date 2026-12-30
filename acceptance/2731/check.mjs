// The acceptance spec for spiculedata/saiku#2731, run by
// `node .github/scripts/acceptance-runner.mjs run --dir acceptance/2731`.
//
// Saiku moves to Ossie 0.2.0. A 0.3.0.dev0 document needs the Ossie type system on the Calcite
// connect string (OssieSchemaFactory.connectionProperties), its portable `sql` expression wins
// over the ANSI_SQL dialect entry, and its declared datatype reaches the model DTO. Legacy
// documents behave as on 0.1.0. Behaviour is proven by the unit tests and the H2 IT named below;
// each claim pins a test or the code shape those tests rely on, so the tests cannot be emptied
// without this going red.
//
// Fails on the base commit (ossie.version is 0.1.0 and none of the structures or tests exist).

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

const svc = 'saiku-core/saiku-service/src/main/java/org/saiku/';
const svcTest = 'saiku-core/saiku-service/src/test/java/org/saiku/';
const sqlTest = 'saiku-core/saiku-sql/src/test/java/org/saiku/';
const pom = read('pom.xml');
const bom = read('saiku-bom/pom.xml');
const conn = read(svc + 'datasources/connection/SaikuOssieConnection.java');
const props = read(svc + 'datasources/connection/OssieConnectProperties.java');
const server = read('saiku-core/saiku-sql/src/main/java/org/saiku/sql/server/OssieSqlServer.java');
const connTest = read(sqlTest + 'datasources/connection/SaikuOssieConnectionTypeSystemTest.java');
const serverTest = read(sqlTest + 'sql/server/OssieSqlServerConnectStringTest.java');
const it = read(sqlTest + 'service/ossie/OssieDocumentVersionIT.java');
const exprs = read(svc + 'service/ossie/OssieExpressions.java');
const exprsTest = read(svcTest + 'service/ossie/OssieExpressionsTest.java');
const discover = read(svc + 'service/ossie/OssieDiscoverService.java');
const discoverTest = read(svcTest + 'service/ossie/OssieDiscoverServiceTest.java');
const yamlValidator = read(svc + 'service/ossie/converter/OssieYamlValidator.java');
const yamlValidatorTest = read(svcTest + 'service/ossie/converter/OssieYamlValidatorTest.java');
const modelValidator = read(svc + 'service/ossie/generate/OssieModelValidator.java');
const ai = read('saiku-core/saiku-web/src/main/java/org/saiku/web/rest/resources/AiOssieResource.java');
const aiFuzz = read('saiku-core/saiku-web/src/test/java/org/saiku/web/rest/resources/SearchValuesSqlFuzzTest.java');
const aiBind = read('saiku-core/saiku-web/src/test/java/org/saiku/web/rest/resources/SearchValuesBindTest.java');
const modelValidatorTest = read(svcTest + 'service/ossie/generate/OssieModelValidatorTest.java');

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
// A release at or above 0.2.1, whose floor 4.13.1 raised from 0.2.0 for its corrected query results.
// Later Ossie upgrades keep this contract; a downgrade or a snapshot breaks it.
const [, major, minor, patch] = (/<ossie\.version>(\d+)\.(\d+)\.(\d+)<\/ossie\.version>/.exec(pom) ?? []).map(Number);
claim('C1', 'ossie.version is 0.2.1 or newer', major > 0 || minor > 2 || (minor === 2 && patch >= 1));
claim('C1', 'saiku-bom manages commons-lang3 at 3.22.0', /<artifactId>commons-lang3<\/artifactId>[\s\S]{0,300}?<version>3\.22\.0<\/version>/.test(bom));

// ---- C2 ----
claim('C2', 'SaikuOssieConnection appends the document\'s connection properties',
  /caseSensitive=false"\s*\+\s*OssieConnectProperties\.suffixFor\(ossieYaml\)/.test(conn));
claim('C2', 'OssieConnectProperties asks OssieSchemaFactory.connectionProperties for the document version',
  /bi\.saiku\.ossie\.sql\.internal\.OssieSchemaFactory/.test(props) && /"connectionProperties"/.test(props) && /getVersion\(\)/.test(props));
claim('C2', 'OssieSqlServer appends OssieSchemaFactory.connectionProperties(version)',
  /OssieSchemaFactory\.connectionProperties\(version\)/.test(server) && /caseSensitive=false" \+ typeSystemSuffix\(ossieYaml\)/.test(server));
const typeSystem = 'typeSystem=bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE';
claim('C2', 'the SaikuOssieConnection test pins the type system for a current document',
  connTest.includes(typeSystem) && /currentDocumentGetsTheOssieTypeSystem/.test(connTest));
const legacy = body(connTest, 'legacyDocumentGetsExactlyWhatOssieAsksForIfAnything');
claim('C2', 'the SaikuOssieConnection test pins 0.1.0, 0.1.1 and 0.2.0.dev0 to exactly what connectionProperties(version) returns',
  legacy.includes('"0.1.0"') && legacy.includes('"0.1.1"') && legacy.includes('"0.2.0.dev0"') && /OssieSchemaFactory\.connectionProperties\(version\)/.test(connTest));
claim('C2', 'the OssieSqlServer test pins both document shapes',
  serverTest.includes(typeSystem) && /legacyDocumentGetsExactlyWhatOssieAsksForIfAnything/.test(serverTest));

// ---- C3 ----
claim('C3', 'the IT document is 0.3.0.dev0 with portable sql', /version: 0\.3\.0\.dev0/.test(it) && /sql: AVG\(m\.QTY\)/.test(it));
claim('C3', 'the IT asserts 2.666667 on the raw-SQL path',
  /assertEquals\(2\.666667, scalar\(AVG_GROUP_A\)/.test(body(it, 'currentDocumentAvgOverIntegersReturnsTheFraction')));
claim('C3', 'the IT asserts 2.666667 on the shelf path',
  /2\.666667/.test(body(it, 'currentDocumentShelfQueryUsesPortableSqlAndTheOssieTypeSystem')));

// ---- C4 ----
claim('C4', 'the IT pins the 0.1.0 AVG for a legacy document',
  /open\(LEGACY_DOC\)/.test(body(it, 'legacyDocumentAvgKeepsTheFraction')) && /2\.666667/.test(body(it, 'legacyDocumentAvgKeepsTheFraction')));

// ---- C5 ----
claim('C5', 'OssieExpressions.sqlOf prefers getSql() over the ANSI_SQL entry',
  /getSql\(\)/.test(exprs) && /findDialect\(DialectExpression\.ANSI_SQL\)/.test(exprs));
claim('C5', 'a unit test pins sql over ANSI_SQL and the fallback',
  /portableSqlWinsOverTheAnsiSqlDialectEntry/.test(exprsTest) && /fallsBackToTheAnsiSqlEntryWhenThereIsNoPortableSql/.test(exprsTest));
claim('C5', 'OssieDiscoverService reads expressions through OssieExpressions', /OssieExpressions\.sqlOf\(src\.getExpression\(\)\)/.test(discover) && !/pickAnsiExpression/.test(discover));
claim('C5', 'OssieYamlValidator reads expressions through OssieExpressions', /OssieExpressions\.sqlOf\(/.test(yamlValidator));
claim('C5', 'OssieModelValidator accepts a portable-only expression', /OssieExpressions\.hasAny\(/.test(modelValidator));
claim('C5', 'validator tests pin the portable form',
  /portableSqlCountsAsTheExpression/.test(yamlValidatorTest) && /acceptsFieldsAndMetricsWithOnlyAPortableSqlExpression/.test(modelValidatorTest));
const disc = body(discoverTest, 'currentDocumentPrefersPortableSqlAndProjectsDatatype');
claim('C5', 'the discover test pins sql over a stale ANSI_SQL entry', disc.includes('"code_col"') && disc.includes('legacy_code'));

// ---- C6 ----
claim('C6', 'OssieDiscoverService projects the declared datatype', /f\.setDatatype\(src\.getDatatype\(\)\)/.test(discover));
claim('C6', 'the discover test pins the datatype on the DTO', /assertEquals\("String", code\.getDatatype\(\)\)/.test(disc));
claim('C6', 'the IT runs a numeric filter on a field declared Integer',
  /"GT"/.test(body(it, 'currentDocumentNumericFilterUsesTheDeclaredDatatype')) && /datatype: Integer, expression: \{sql: QTY\}/.test(it));

// ---- C7 ----
claim('C7', 'the values-search SQL names the LIKE escape character', /LIKE \? ESCAPE '" \+ LIKE_ESCAPE \+ "'/.test(ai) && /LIKE_ESCAPE = '!'/.test(ai));
claim('C7', 'a unit test pins the escaped pattern', /"%50!% OFF%"/.test(body(aiFuzz, 'likeWildcardsInTheSearchTermAreEscaped')));
claim('C7', 'an H2 test pins literal % and _ matches', /search\("50%"\)/.test(body(aiBind, 'likeWildcardsInTheTermMatchLiterally')));

if (failures.length > 0) {
  console.error(failures.join('\n'));
  process.exit(1);
}
console.log('acceptance/2731: all criteria hold');
