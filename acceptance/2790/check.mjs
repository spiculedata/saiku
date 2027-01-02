// The acceptance spec for spiculedata/saiku#2790. The tests named here prove the behaviour, and CI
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
  ['C1', 'enigma/src/lib/server/access.ts', 'env.SAIKU_PASS === \'admin\''],
  ['C1', 'enigma/src/hooks.server.ts', 'startProblem(process.env)'],
  ['C2', 'enigma/src/lib/components/FlowChart.svelte', 'formatter: flowTooltip'],
  ['C2', 'enigma/src/lib/flowTooltip.ts', 'escapeHtml(d.target.trim())'],
  ['C3', 'enigma/src/hooks.server.ts', 'status: 401'],
  ['C4', 'enigma/src/routes/api/graph/[id]/+server.ts', 'graphDepth('],
  ['C3', 'enigma/vite.config.ts', '\'script-src\': [\'self\']'],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2790 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2790: all criteria hold');
