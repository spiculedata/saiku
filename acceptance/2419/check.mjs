import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..', '..');
const read = (p) => readFileSync(join(root, p), 'utf8');
const flat = (s) => s.replace(/\s+/g, ' ');

const quick = read('docs/embed/quickstart.md');
const quickFlat = flat(quick);
const xml = read('saiku-webapp/src/main/webapp/WEB-INF/applicationContext-saiku.xml');
const xmlFlat = flat(xml);
const urlTest = read('saiku-core/saiku-web/src/test/java/org/saiku/web/security/SpringUrlRulesGuestExclusionTest.java');
const readme = read('saiku-ui/src/embed/README.md');

const failures = [];
const check = (id, haystack, re, msg) => { if (!re.test(haystack)) failures.push(`${id}: ${msg}`); };
const forbid = (id, haystack, re, msg) => { if (re.test(haystack)) failures.push(`${id}: ${msg}`); };

// C1 — Option A is scoped: exact paths, and what NOT to expose.
check('C1', quickFlat, /exactly\*? these paths/i, 'Option A must say to proxy exactly named paths');
check('C1', quickFlat, /\/rest\/saiku\/api\/embed\/ai\//, 'Option A must name the ai prefix among the proxied paths');
check('C1', quickFlat, /\/ui\/saiku-embed\.js/, 'Option A must name the embed bundle script path');
check('C1', quickFlat, /Do not map a path to the whole Saiku server/i, 'Option A must warn against proxying the whole server');
check('C1', quickFlat, /proxy_set_header Cookie/, 'Option A must say to drop the Cookie header on the proxied path');
check('C1', quickFlat, /proxy_hide_header Set-Cookie/, 'Option A must say to drop Set-Cookie on the proxied path');
check('C1', quickFlat, /any other `?\/rest\/\*\*`?/, 'Option A must forbid proxying other /rest/** paths');

// C2 — per-kind cross-origin statement, and the URL rules match the docs.
check('C2', quickFlat, /creator[^|]*\|\s*\*\*no\*\*/, 'the kind table must mark creator as not cross-origin');
check('C2', quickFlat, /\/rest\/saiku\/api\/embed\/ai\/`?\s*(\(drop|and never)/, 'Option B path list must include the ai prefix');
check('C2', quickFlat, /\(query\|dashboard\|app\|ai\)\//, 'the nginx regex must include ai');
check('C2', quickFlat, /never the `authoring\/` prefix/, 'the docs must keep authoring off the CORS recipe');
check('C2', xmlFlat, /intercept-url pattern="\/rest\/saiku\/api\/embed\/ai\/\*\*" access="hasRole\('EMBED_GUEST'\)/, 'an explicit guest rule for /embed/ai/** must exist');
check('C2', readme, /cross-origin-setup-cors/, 'the embed README must point to the quickstart CORS section');

// C3 — the XML comment and the URL-rule test describe the mounted ai resource.
forbid('C3', xmlFlat, /no rule of its own|add an explicit rule if a resource is ever mounted/, 'the XML comment still claims no ai resource is mounted');
check('C3', xmlFlat, /EmbedViewResource\.aiAsk IS mounted/, 'the XML comment must describe the mounted ai resource');
forbid('C3', urlTest, /"\/rest\/saiku\/api\/embed\/ai\/x"/, 'the URL-rule test still lists /embed/ai as a denied fallback');
check('C3', urlTest, /assertTrue\(granted\(mainChain, embedGuest\(\), "\/rest\/saiku\/api\/embed\/ai\//, 'the URL-rule test must admit an embed guest on /embed/ai/**');

// C4 — nginx add_header inheritance note.
check('C4', quickFlat, /stops?\s*(>\s*)?inheriting\s+`?add_header/i, 'the nginx add_header inheritance gotcha must be noted near the sketch');

if (failures.length) { failures.forEach((f) => process.stderr.write(f + '\n')); process.exit(1); }
process.stdout.write('embed docs and guest rules agree on ai/creator cross-origin and a scoped same-origin proxy\n');
