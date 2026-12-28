import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..', '..');
const failures = [];
const must = (re, why) => {
	if (!re.test(source)) failures.push(why);
};

const path = 'saiku-ui/src/lib/api/aiQuery.share.test.ts';
let source;
try {
	source = readFileSync(join(root, path), 'utf8');
} catch {
	process.stderr.write(`C1: ${path} must exist\n`);
	process.exit(1);
}

// C1: the mocked request contract.
must(/runSharedTileQuery/, 'C1: the test must exercise runSharedTileQuery');
must(/vi\.fn\(\)|mockResolvedValue|stubGlobal\(\s*'fetch'/, 'C1: fetch must be mocked, no network');
must(/'POST'|method[\s\S]{0,120}POST/, "C1: the test must assert the POST method");
must(/credentials/, 'C1: the test must assert the credentials option');
must(/'omit'/, "C1: the test must pin credentials: 'omit' so a session cookie is never attached");
must(/X-Saiku-Share-Token/, 'C1: the token must be asserted in the X-Saiku-Share-Token header');
must(
	/not\.toContain|toBeNull|not\.toMatch/,
	'C1: the test must assert the token never appears in the URL'
);
must(
	/encodeURI|a%20b%2Fc|%2F|encodeURIComponent/,
	'C1: the test must assert the tile ID is URL-encoded'
);

// C2: the response contract.
must(/toEqual\(|toMatchObject/, 'C2: the test must assert the parsed success envelope is returned');
must(
	/rejects\.toThrow|rejects\.toReject/,
	'C2: empty or malformed bodies must be asserted to reject with the error contract'
);
must(/empty body|malformed/, 'C2: the error-contract cases must be named (empty body, malformed)');

if (failures.length) {
	failures.forEach((f) => process.stderr.write(f + '\n'));
	process.exit(1);
}
process.stdout.write('acceptance/2653: the guest share-tile request contract is pinned by a unit test\n');
