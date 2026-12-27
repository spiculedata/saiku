// The acceptance spec for spiculedata/saiku#2290, run by the shared
// acceptance-spec runner (`command` spec, exit non-zero with the reason on
// stderr).
//
// #2290 asks for focused unit tests over
// SaikuMondrianHelper.getMeasureGroupsForDimension — the measure-group
// applicability set the SPA uses to mute dimensions that cannot join the
// selected measures. The behaviour lives in saiku-core/saiku-olap-util, whose
// surefire run is already exercised by `ci / build`, so the contract THIS spec
// owns is that the test file exists and covers the four cases the issue
// checks: linked measure groups in order, NoLink groups omitted, a
// non-Mondrian dimension returning null, and introspection failure returning
// null. On the base branch the test file does not exist, so this spec is red
// there and green on the PR — the red-on-base proof the gate requires.
//
// Exit non-zero on the first broken clause, with the reason on stderr.

import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const testPath = join(
  here,
  '..',
  '..',
  'saiku-core',
  'saiku-olap-util',
  'src',
  'test',
  'java',
  'mondrian',
  'olap4j',
  'SaikuMondrianHelperTest.java',
);

let source;
try {
  source = readFileSync(testPath, 'utf8');
} catch (e) {
  process.stderr.write(
    `acceptance/2290: ${testPath} is missing — getMeasureGroupsForDimension has no focused tests\n`,
  );
  process.exit(1);
}

// A linked dimension yields the linked measure groups, in declaration order.
assert.match(
  source,
  /getMeasureGroupsForDimension/,
  'the test calls SaikuMondrianHelper.getMeasureGroupsForDimension',
);
assert.match(
  source,
  /(?:assertEquals|assertIterableEquals)\s*\(\s*Arrays\.asList\s*\(\s*"StoreMG"\s*,\s*"ShipMG"\s*\)/,
  'C1: the test asserts both linked measure groups are returned in declaration order',
);

// NoLink groups are omitted: a partially linked dim lists only its real links.
assert.match(
  source,
  /(?:assertEquals|assertIterableEquals)\s*\(\s*(?:Arrays\.asList\s*\(\s*"ShipMG"\s*\)|Collections\.singletonList\s*\(\s*"ShipMG"\s*\))/,
  'C2: the test asserts the NoLink group is omitted for the partially linked dimension',
);
// ...and a fully NoLinked dim is an empty set, not null.
assert.match(
  source,
  /assertTrue\s*\(\s*\w+\.isEmpty\s*\(\s*\)\s*\)/,
  'C2: the test asserts the fully NoLinked dimension yields an empty set',
);

// A non-Mondrian dimension returns null.
assert.match(
  source,
  /assertNull\s*\([^)]*(?:foreign|nonMondrian|proxy)/,
  'C3: the test asserts a non-Mondrian dimension yields null',
);

// Introspection failure returns null without breaking discovery.
assert.match(
  source,
  /assertNull\s*\([^)]*(?:throwing|failure|boom)/,
  'C4: the test asserts an introspection failure yields null',
);

process.stdout.write(
  'acceptance/2290: the focused SaikuMondrianHelperTest covers linked order, NoLink omission, foreign provider and defensive failure\n',
);
