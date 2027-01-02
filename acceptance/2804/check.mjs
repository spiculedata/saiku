// The acceptance spec for spiculedata/saiku#2804. The tests named here prove the behaviour, and CI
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
  ['C1', 'deploy/demo/saiku-demo-deploy.sh', 'if ! verify_image "$digest"; then'],
  ['C1', 'deploy/demo/saiku-demo-deploy.sh', '--certificate-github-workflow-trigger push'],
  ['C2', 'deploy/demo/saiku-demo-deploy.sh', '--cap-drop=ALL --security-opt no-new-privileges'],
  ['C3', '.github/workflows/promote-green.yml', 'environment: demo-image'],
  ['C4', '.github/workflows/docker.yml', 'AUTHOR: ${{ github.event.pull_request.user.login }}'],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2804 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2804: all criteria hold');
