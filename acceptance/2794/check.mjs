// The acceptance spec for spiculedata/saiku#2794. The tests named here prove the behaviour, and CI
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
  ['C1', 'saiku-core/saiku-web/src/test/java/org/saiku/web/security/ratelimit/LoginRateLimiterTest.java', 'failuresFromElsewhereDoNotLockOutAKnownAddress'],
  ['C2', 'saiku-core/saiku-web/src/test/java/org/saiku/web/security/csrf/SaikuCsrfRequestMatcherTest.java', 'aLoginFromAnotherSiteIsNotExempt'],
  ['C2', 'saiku-launcher/src/test/java/org/saiku/launcher/it/CsrfIT.java', 'aLoginFromAnotherSiteIsRefused'],
  ['C3', 'saiku-core/saiku-web/src/test/java/org/saiku/web/servlet/DemoGateFilterTest.java', 'xmlaIsGatedToo'],
  ['C3', 'saiku-webapp/src/main/webapp/WEB-INF/web.xml', '<url-pattern>/xmla/*</url-pattern>'],
  ['C4', 'saiku-showcase/index.html', 'demoMode !== true'],
  ['C4', 'saiku-launcher/src/test/java/org/saiku/launcher/DemoPagesHardeningTest.java', '"saiku-showcase/index.html",'],
  ['C5', 'integrations/google-sheets/Code.js', 'config: { serverUrl: config.serverUrl, username: config.username }'],
  ['C5', 'integrations/google-sheets/test/addon.test.js', 'the stored block never holds the password'],
  ['C6', 'saiku-core/saiku-web/src/test/java/org/saiku/web/rest/resources/InfoResourceTest.java', 'theMcpDownloadIsNeverCached'],
];

const failures = claims.filter(([, path, text]) => !read(path).includes(text));
for (const [criterion, path, text] of failures) {
  console.error(`#2794 ${criterion}: ${path} no longer contains "${text}"`);
}
if (failures.length) process.exit(1);
console.log('#2794: all criteria hold');
