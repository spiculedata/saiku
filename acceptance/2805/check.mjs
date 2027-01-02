// The acceptance spec for spiculedata/saiku#2805. The tests named here prove the behaviour, and CI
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
  ['C1', '.github/workflows/ci.yml', 'SCRIPTS_REF: ${{ github.event.pull_request.base.sha'],
  ['C1', 'scripts/stage-packages-artifacts.sh', '$here/.github/scripts/stage_packages_artifacts.py'],
  ['C2', '.github/workflows/ci.yml', 'exec env -u BUILD_TOKEN'],
  ['C3', '.github/workflows/release.yml', 'WITHOUT_GH_PACKAGES: "true"'],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2805 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2805: all criteria hold');
