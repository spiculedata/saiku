// The acceptance spec for spiculedata/saiku#2702, run by
// `node .github/scripts/acceptance-runner.mjs run --dir acceptance/2702`.
//
// #2702: OssieShelfSqlTranslator only injected row predicates for datasets the shelf
// actually names, so a caller holding a restricting role could aggregate the unrestricted
// warehouse by simply leaving the restricted dataset off the shelf. The fix applies the
// restriction as a SEMI-JOIN along the model's relationship path (`<key> IN (SELECT ...)`),
// never as an extra FROM table: joining across a one-to-many hop multiplies the fact rows
// and inflates SUM/COUNT for the restricted caller (#2710 review). An unreachable restricted
// dataset fails closed (maintainer decision on #2702).
//
// This spec fails on the base commit (none of the structures or tests below exist there)
// and passes on the fix. Query behaviour itself is proven by the unit tests and the
// OssieFuzzIT cases it requires; each claim below pins the exact SQL shape or value those
// tests assert, so the tests cannot be emptied without the spec going red.
//
// Exit non-zero on the first broken clause, with the reason on stderr, so the runner's
// "exit code" detail says what broke.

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

const translator = read('saiku-core/saiku-service/src/main/java/org/saiku/service/ossie/OssieShelfSqlTranslator.java');
const translatorTest = read('saiku-core/saiku-service/src/test/java/org/saiku/service/ossie/OssieShelfSqlTranslatorTest.java');
const fuzzIT = read('saiku-core/saiku-sql/src/test/java/org/saiku/service/ossie/OssieFuzzIT.java');

const failures = [];
const claim = (criterion, what, holds) => {
  if (!holds) failures.push(`${criterion}: ${what}`);
};
const between = (src, from, to) => {
  const start = src.indexOf(from);
  if (start < 0) return '';
  const end = src.indexOf(to, start + from.length);
  return src.slice(start, end < 0 ? undefined : end);
};
// The body of one @Test method of the translator test, up to the next @Test.
const testBody = (name) => between(translatorTest, `public void ${name}(`, '@Test');
const hasTest = (name) => testBody(name).length > 0;

const translateBody = between(translator, 'collect referenced datasets', '/** Datasets match case-insensitively');
const semiJoinCode = between(translator, 'private List<String> restrictedSemiJoins(', 'The aggregation function names');

// ---- C1 ------------------------------------------------------------------
// The relationship extension exists, is wired into translate(), walks the model's
// relationships, emits IN (SELECT ...) semi-joins and ANDs them into WHERE.
claim('C1', 'the translator has a restrictedSemiJoins extension', semiJoinCode.length > 0);
claim(
  'C1',
  'translate() computes the semi-joins from the shelf datasets and ANDs them into WHERE',
  /restrictedSemiJoins\(datasets, semantic, roleContext\)/.test(translateBody) &&
    /whereClauses\.addAll\(semiJoins\)/.test(translateBody),
);
claim(
  'C1',
  'the extension walks the model relationships',
  /semantic\.getRelationships\(\)/.test(semiJoinCode),
);
claim(
  'C1',
  'only datasets carrying caller-matched predicates are constrained',
  /rowPredicatesFor\(ds\.getName\(\)\)\.isEmpty\(\)/.test(semiJoinCode),
);
claim(
  'C1',
  'the restriction is emitted as an IN (SELECT ...) semi-join',
  /" IN \("/.test(semiJoinCode) && /"SELECT "/.test(semiJoinCode),
);
claim(
  'C1',
  'dataset names match case-insensitively on the relationship path',
  /toLowerCase\(/.test(translator) && /norm\(r\.getFrom\(\)\)/.test(semiJoinCode),
);
claim(
  'C1',
  'a unit test pins the one-hop semi-join for an unnamed restricted dataset',
  /"\\"orders\\"\.\\"ORDERSKEY\\" IN \(SELECT \\"CUSTOMERSKEY\\" FROM \\"customers\\" WHERE \(REGION = 'APAC'\)\)"/.test(
    testBody('unnamedRestrictedDatasetReachableThroughRelationshipIsAppliedAsSemiJoin'),
  ),
);
claim(
  'C1',
  'a unit test pins the nested semi-join over a two-hop path',
  /IN \(SELECT \\"LINE_ITEMSKEY\\" FROM \\"line_items\\" WHERE \\"LINE_ITEMSKEY\\"/.test(
    testBody('twoHopPathIsAppliedAsNestedSemiJoinsWithoutJoiningThePath'),
  ),
);
claim(
  'C1',
  'a unit test pins that an intermediate dataset\'s own window is ANDed into the nested SELECT',
  /\(CHANNEL = 'WEB'\) AND \\"LINE_ITEMSKEY\\" IN \(SELECT/.test(
    testBody('intermediateDatasetRowPredicatesAreAndedIntoTheNestedSemiJoin'),
  ),
);
claim(
  'C1',
  'a unit test pins composite keys as a tuple IN over a plain select list',
  /IN \(SELECT \\"ID\\", \\"TENANT_ID\\"/.test(testBody('multiColumnKeyIsAppliedAsATupleInOverAPlainSelectList')),
);
claim(
  'C1',
  'a unit test pins a relationship declared from the restricted side',
  hasTest('relationshipDeclaredFromRestrictedSideIsStillFollowed'),
);
claim(
  'C1',
  'a unit test pins that a differently-cased shelf name is not added twice',
  /assertTrue\(sql, !sql\.contains\("\\"customers\\""\)\)/.test(
    testBody('caseInsensitiveShelfNameDoesNotDuplicateTheRestrictedTable'),
  ),
);

// ---- C2 ------------------------------------------------------------------
// Fail-closed: a caller-matched restriction the model cannot reach is a denial, not a
// silent drop. The prototype's `if (found == null) continue;` must not come back.
claim(
  'C2',
  'an unreachable restricted dataset is denied, not skipped: the prototype continue is gone',
  !/if \(found == null\) continue;/.test(translator),
);
claim(
  'C2',
  'the extension throws SaikuAccessDeniedException when no relationship path exists',
  /if \(found == null\) \{\s*throw new SaikuAccessDeniedException\(/.test(semiJoinCode),
);
for (const name of [
  'unreachableRestrictedDatasetIsDeniedNotSilentlyDropped',
  'restrictedDatasetWithNoRelationshipsAtAllIsDenied',
]) {
  const body = testBody(name);
  claim(
    'C2',
    `unit test ${name} expects SaikuAccessDeniedException and fails otherwise`,
    /catch \(SaikuAccessDeniedException/.test(body) && /fail\(/.test(body),
  );
}

// ---- C3 ------------------------------------------------------------------
// Unrestricted callers are provably untouched: byte-identical SQL.
claim(
  'C3',
  'a unit test pins the unrestricted caller SQL byte-identical despite restricted datasets and relationships',
  /assertEquals\(\s*"SELECT SUM\(\\"orders\\"\.\\"amount\\"\) AS \\"revenue\\" FROM \\"orders\\"",/.test(
    testBody('unrestrictedCallerSqlIsUnchangedByRestrictedJoinPaths'),
  ),
);

// ---- C4 ------------------------------------------------------------------
// The fuzz leak check pins the new contract.
claim(
  'C4',
  'the role-restricted fuzz no longer expects byte-identical results for shelves that never name the restricted dataset',
  !/unrelated dataset changed under a restricted caller/.test(fuzzIT),
);
claim('C4', 'the role-restricted fuzz documents the deliberate update (saiku#2702)', /#2702/.test(fuzzIT));
claim(
  'C4',
  'the strict-subset / leak contract is still pinned',
  /roleRestrictedFuzzIsAStrictSubsetAndNeverLeaks/.test(fuzzIT) && /forbiddenRegions|leaksRegion/.test(fuzzIT),
);

// ---- C5 ------------------------------------------------------------------
// No fan-out for a RESTRICTED caller: FROM stays the shelf's datasets.
claim(
  'C5',
  'the semi-join code never adds a dataset to the FROM set',
  !/datasets\.add\(/.test(semiJoinCode) && /for \(String ds : datasets\) fromRefs\.add\(/.test(translateBody),
);
{
  const body = testBody('oneToManySemiJoinFiltersTheFactsWithoutChangingTheirMultiplicity');
  claim(
    'C5',
    'a unit test pins a restricted caller over a one-to-many path gets no joined path datasets',
    /Set\.of\("ROLE_APAC"\)/.test(body) &&
      /!sql\.contains\("FROM \\"orders\\", \\"line_items\\""\)/.test(body) &&
      /!sql\.contains\(", \\"customers\\""\)/.test(body),
  );
}
claim(
  'C5',
  'OssieFuzzIT builds a one-to-many bridge (two rows per fact row) between the fact and a restricted dataset',
  /CREATE TABLE DISPENSE_BRIDGE/.test(fuzzIT) && /CREATE TABLE DIM_CHAIN_END/.test(fuzzIT),
);
claim(
  'C5',
  'OssieFuzzIT pins the restricted totals across the bridge chain at the un-inflated hand-computed values',
  /one-to-many bridge chain \(fan-out control\)"[\s\S]{0,600}"\[net_revenue, line_count\]\|\[1071\.50, 6\]"/.test(fuzzIT),
);

if (failures.length) {
  failures.forEach((failure) => process.stderr.write(`${failure}\n`));
  process.exit(1);
}
process.stdout.write(
  'Ossie row-level security reaches restricted datasets the shelf never names as semi-joins (no fan-out), denies when unenforceable, and leaves unrestricted callers untouched\n',
);
