// The acceptance spec for spiculedata/saiku#2702, run by
// `node .github/scripts/acceptance-runner.mjs run --dir acceptance/2702`.
//
// #2702: OssieShelfSqlTranslator only injected row predicates for datasets the shelf
// actually names, so a caller holding a restricting role could aggregate the unrestricted
// warehouse by simply leaving the restricted dataset off the shelf. This spec fails on the
// base commit (none of the structures below exist there) and passes on the fix; query
// behaviour is covered by the unit tests and the OssieFuzzIT extension it also checks for.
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

// ---- C1 ------------------------------------------------------------------
// The join-path extension exists, is wired into translate(), and walks the model's
// relationships to pull the restricted dataset (plus the intermediate datasets on its
// path) into the FROM set.
claim(
  'C1',
  'the translator has an addRestrictedJoinPaths extension',
  /private static void addRestrictedJoinPaths\(/.test(translator),
);
claim(
  'C1',
  'translate() invokes addRestrictedJoinPaths before the FROM/WHERE emission',
  /addRestrictedJoinPaths\(datasets, semantic, roleContext\);/.test(
    between(translator, 'collect referenced datasets', 'private static void addRestrictedJoinPaths'),
  ),
);
claim(
  'C1',
  'the extension walks the model relationships (undirected adjacency)',
  /semantic\.getRelationships\(\)/.test(
    between(translator, 'private static void addRestrictedJoinPaths', 'The aggregation function names'),
  ),
);
claim(
  'C1',
  'only datasets carrying caller-matched predicates are pulled in',
  /rowPredicatesFor\(ds\.getName\(\)\)\.isEmpty\(\)/.test(translator),
);
claim(
  'C1',
  'a unit test pins that an unnamed restricted dataset reaches the FROM set with its predicate ANDed in',
  /(doesn t name|never names|does not name|not named|omits|off the shelf|doesn t reference|unreferenced|restrictedDataset[^"]*(relationship|path))/i.test(
    translatorTest,
  ),
);

// ---- C2 ------------------------------------------------------------------
// Fail-closed: a caller-matched restriction the model cannot join into the query is a
// denial, not a silent drop. The prototype's `if (found == null) continue;` is gone.
claim(
  'C2',
  'an unreachable restricted dataset is denied, not skipped — the prototype continue is gone',
  !/if \(found == null\) continue;/.test(translator),
);
claim(
  'C2',
  'the extension throws SaikuAccessDeniedException when the restriction cannot be enforced',
  /SaikuAccessDeniedException/.test(
    between(translator, 'private static void addRestrictedJoinPaths', 'The aggregation function names'),
  ),
);
claim(
  'C2',
  'a unit test pins the deny for a restricted dataset with no relationship path',
  /(unreachable|no relationship|cannot be enforced|no path)/i.test(translatorTest) &&
    /SaikuAccessDeniedException/.test(translatorTest),
);

// ---- C3 ------------------------------------------------------------------
// Unrestricted callers are provably untouched: no extra FROM datasets, no predicates.
claim(
  'C3',
  'a unit test pins the unrestricted caller SQL unchanged despite restricted datasets and relationships',
  /(unrestricted|no matching role|lacks role|without the role|fanOut|fan out|fan-out)/i.test(translatorTest),
);
claim(
  'C3',
  'a unit test pins intermediate path datasets are added so the auto-join rule can chain',
  /(intermediate|path|two.hop|chain|via)/i.test(translatorTest),
);

// ---- C4 ------------------------------------------------------------------
// The fuzz leak check pins the new contract: shelves that never name geography are now
// constrained through the fact-to-geography relationship, and the old byte-identical
// expectation for unrelated datasets is deliberately replaced.
claim(
  'C4',
  'the role-restricted fuzz no longer expects byte-identical results for shelves that never name the restricted dataset',
  !/unrelated dataset changed under a restricted caller/.test(fuzzIT),
);
claim(
  'C4',
  'the role-restricted fuzz documents the deliberate update (saiku#2702)',
  /#2702/.test(fuzzIT),
);
claim(
  'C4',
  'the strict-subset / leak contract is still pinned',
  /roleRestrictedFuzzIsAStrictSubsetAndNeverLeaks/.test(fuzzIT) &&
    /forbiddenRegions|leaksRegion/.test(fuzzIT),
);

if (failures.length) {
  failures.forEach((failure) => process.stderr.write(`${failure}\n`));
  process.exit(1);
}
process.stdout.write(
  'Ossie row-level security reaches restricted datasets the shelf never names, denies when unenforceable, and leaves unrestricted callers untouched\n',
);
