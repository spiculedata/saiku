// The acceptance spec for spiculedata/saiku#2728, run by
// `node .github/scripts/acceptance-runner.mjs run --dir acceptance/2728`.
//
// Apache Ossie 0.3.0.dev0 renamed custom_extensions to nonportable_extensions and made its
// data a JSON object (legacy documents carry a JSON string). SaikuWellKnownExtensions gains a
// node-level reader that accepts both keys and both payload forms, and readFromDtos accepts the
// legacy string payload. Behaviour is proven by the unit tests named below; each claim pins a
// test or a code shape those tests rely on, so the tests cannot be emptied without this going red.
//
// Fails on the base commit (none of the structures or tests below exist there).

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

const impl = read('saiku-core/saiku-service/src/main/java/org/saiku/service/ossie/SaikuWellKnownExtensions.java');
const test = read('saiku-core/saiku-service/src/test/java/org/saiku/service/ossie/SaikuWellKnownExtensionsTest.java');
const docs = read('docs/ossie-yaml.md');

const failures = [];
const claim = (criterion, what, holds) => {
  if (!holds) failures.push(`${criterion}: ${what}`);
};
const testBody = (name) => {
  const start = test.indexOf(`public void ${name}(`);
  if (start < 0) return '';
  const end = test.indexOf('@Test', start);
  return test.slice(start, end < 0 ? undefined : end);
};

// ---- C1 ----
claim('C1', 'SaikuWellKnownExtensions has a public readFromNode(JsonNode)', /public static Parsed readFromNode\(JsonNode /.test(impl));
claim('C1', 'readFromNode reads the custom_extensions key', /"custom_extensions"/.test(impl));
const c1 = testBody('readFromNodeReadsLegacyCustomExtensionsWithStringData');
claim('C1', 'a test reads custom_extensions string data through readFromNode', /readFromNode\(/.test(c1) && /custom_extensions/.test(c1));
claim('C1', 'that test compares against read(...) of the same string', /SaikuWellKnownExtensions\.read\(/.test(c1));

// ---- C2 ----
claim('C2', 'readFromNode reads the nonportable_extensions key', /"nonportable_extensions"/.test(impl));
const c2 = testBody('readFromNodeReadsNonportableExtensionsWithObjectData');
claim('C2', 'a test reads nonportable_extensions object data through readFromNode', /nonportable_extensions/.test(c2) && /readFromNode\(/.test(c2));
const c2b = testBody('readFromNodePrefersNonportableExtensionsWhenBothKeysCarrySaiku');
claim('C2', 'a test pins nonportable_extensions winning over custom_extensions', /custom_extensions/.test(c2b) && /nonportable_extensions/.test(c2b));
const c2c = testBody('readFromNodeReturnsEmptyForMalformedPayloads');
claim('C2', 'a test pins Parsed.EMPTY for malformed payloads', /isEmpty\(\)/.test(c2c) && /readFromNode\(/.test(c2c));

// ---- C3 ----
const c3 = testBody('readFromDtosAcceptsLegacyStringData');
claim('C3', 'a test feeds readFromDtos a DTO whose data is a JSON string', /readFromDtos\(/.test(c3) && /TextNode|textNode/.test(c3));
const dtoBody = impl.slice(impl.indexOf('public static Parsed readFromDtos('), impl.indexOf('private static Parsed parse('));
claim('C3', 'readFromDtos parses textual data', /isTextual\(\)/.test(dtoBody));

// ---- C4 ----
claim('C4', 'docs/ossie-yaml.md documents nonportable_extensions', /nonportable_extensions/.test(docs));
claim('C4', 'docs/ossie-yaml.md documents object data', /object `data`|`data` (is|as) (a JSON |an )?object/i.test(docs));
claim('C4', 'docs/ossie-yaml.md says which form Saiku writes', /Saiku writes/i.test(docs));

if (failures.length > 0) {
  console.error(failures.join('\n'));
  process.exit(1);
}
console.log('acceptance/2728: all criteria hold');
