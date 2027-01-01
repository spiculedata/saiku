// The acceptance spec for spiculedata/saiku#2762. The tests named here prove the behaviour, and CI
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
  ['C1', 'saiku-core/saiku-web/src/main/java/org/saiku/web/rest/resources/share/ShareTokenResource.java', 'Response ownerError = ownerError(username)'],
  ['C1', 'saiku-launcher/src/test/java/org/saiku/launcher/it/ShareAndEmbedLinksIT.java', 'void aUserWithoutAnAccountIsToldThatTheLinkWouldNotOpen('],
  ['C2', 'docs/operator-hardening.md', '### Share links and embeds need an account in the user list'],
  ['C3', 'saiku-core/saiku-web/src/main/java/org/saiku/web/security/share/ShareTokenAuthFilter.java', 'OwnerIdentity owner = resolveOwner(token.createdBy)'],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2762 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2762: all criteria hold');
