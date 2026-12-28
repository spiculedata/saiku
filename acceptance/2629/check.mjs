import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..', '..');
const failures = [];
const must = (re, why) => {
	if (!re.test(source)) failures.push(why);
};

const path = 'saiku-ui/src/lib/api/session.test.ts';
let source;
try {
	source = readFileSync(join(root, path), 'utf8');
} catch {
	process.stderr.write(`C1: ${path} must exist\n`);
	process.exit(1);
}

must(/vi\.fn\(\)|mockResolvedValue|stub\(|stubGlobal\(\s*'fetch'/, 'C1: fetch must be mocked, no network');

// C1: login contract.
must(/'include'|credentials[\s\S]{0,60}include/, "C1: login must be asserted with credentials 'include'");
must(/x-www-form-urlencoded|URLSearchParams/, 'C1: login must be asserted to send form-encoded credentials');
must(/Login failed|rejects\.toThrow|rejects\.toReject/, 'C1: a failed POST must be asserted to reject');

// C2: getCurrentSession contract.
must(/getCurrentSession/, 'C2: getCurrentSession must be tested directly');
must(/401/, 'C2: a 401 must be asserted to return null');
must(/403/, 'C2: a 403 must be asserted to return null');
must(/malformed|empty body|malformedJSON/i, 'C2: empty or malformed JSON must be asserted to return null');
must(/username or roles|missing.*username|username[\s\S]{0,80}roles/i, 'C2: missing username or roles must be asserted to return null');

// C3: logout contract.
must(/'DELETE'/, "C3: logout must be asserted to send DELETE");
must(/\/rest\/saiku\/session/, 'C3: logout must target /rest/saiku/session');
must(/'include'/, "C3: logout must be asserted with cookie credentials ('include')");

if (failures.length) {
	failures.forEach((f) => process.stderr.write(f + '\n'));
	process.exit(1);
}
process.stdout.write('acceptance/2629: the session API client contracts are pinned by direct unit tests\n');
