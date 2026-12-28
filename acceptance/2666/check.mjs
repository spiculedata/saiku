// Acceptance spec for spiculedata/saiku#2666: the schema-canvas join
// auto-suggest helper (suggestJoins) must have direct unit assertions pinning
// its matching heuristics, because state.svelte.ts consumes its output when a
// dropped table is automatically joined to peers.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..', '..');
const testPath = join(root, 'saiku-ui', 'src', 'lib', 'cube-designer', 'auto-suggest.test.ts');
try {
  const suite = readFileSync(testPath, 'utf8');
  assert.match(suite, /import \{ suggestJoins \} from '\.\/auto-suggest\.js'/, 'C1: the suite tests suggestJoins directly');
  assert.match(suite, /exact column-name match on both sides/, 'C1: pins the exact-match heuristic');
  assert.match(suite, /original column spelling for case-insensitive exact matches/, 'C1: pins original spelling under case-insensitive matching');
  assert.match(suite, /forward direction/, 'C1: pins forward foreign-key naming');
  assert.match(suite, /reverse direction/, 'C1: pins reverse foreign-key naming');
  assert.match(suite, /plural table name/, 'C1: pins plural/singular table-name handling');
  assert.match(suite, /exact matches before foreign-key matches/, 'C1: pins exact-before-FK ordering');
  assert.match(suite, /does not duplicate a suggestion/, 'C1: pins duplicate suppression');
  assert.match(suite, /no suggestions for tables sharing no relatable columns/, 'C1: pins the empty case');

  const consumer = readFileSync(join(root, 'saiku-ui', 'src', 'lib', 'cube-designer', 'state.svelte.ts'), 'utf8');
  assert.match(consumer, /import \{ suggestJoins \} from '\.\/auto-suggest\.js'/, 'C2: state.svelte.ts consumes suggestJoins');
} catch (err) {
  console.error(err.message);
  process.exit(1);
}
process.stdout.write('acceptance/2666: suggestJoins heuristics are pinned by direct unit tests and still consumed by state.svelte.ts\n');
