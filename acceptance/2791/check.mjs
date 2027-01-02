// The acceptance spec for spiculedata/saiku#2791. The tests named here prove the behaviour, and CI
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
  ['C1', 'saiku-core/saiku-web/src/test/java/org/saiku/web/email/UnsubscribeResourceTest.java', 'aFullLimiterNeverLosesARealUnsubscribe'],
  ['C1', 'saiku-core/saiku-web/src/main/java/org/saiku/web/email/UnsubscribeResource.java', 'if (!valid && !rateLimiter.tryAcquire(clientIp()))'],
  ['C2', 'saiku-core/saiku-web/src/main/java/org/saiku/web/email/UnsubscribeResource.java', 'ClientIpResolver.resolve(request)'],
  ['C2', 'saiku-core/saiku-web/src/main/java/org/saiku/web/email/ConsentConfirmResource.java', 'ClientIpResolver.resolve(request)'],
  ['C2', 'saiku-core/saiku-web/src/test/java/org/saiku/web/email/UnsubscribeResourceTest.java', 'clientsBehindATrustedProxyHaveTheirOwnBudget'],
  ['C3', 'saiku-core/saiku-web/src/test/java/org/saiku/web/email/ConsentConfirmResourceTest.java', 'junkForAnAddressDoesNotBlockItsRealLink'],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2791 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2791: all criteria hold');
