import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..', '..');
const failures = [];
const must = (re, why) => {
	if (!re.test(source)) failures.push(why);
};

const path = 'saiku-ui/e2e/creator-mode.spec.ts';
let source;
try {
	source = readFileSync(join(root, path), 'utf8');
} catch {
	process.stderr.write(`C1: ${path} must exist\n`);
	process.exit(1);
}

// The widget is the real custom element, mounted from the built embed bundle.
must(/saiku-embed\.js/, 'the spec must load the built embed bundle (dist/saiku-embed.js)');
must(/saiku-embed\.js/, 'the spec must load the built embed bundle (dist/saiku-embed.js)');
must(/kind="creator"|kind:\s*['"]creator['"]/, 'the spec must mount <saiku-embed kind="creator">');
must(/authoring\/FoodMart\/foodmart\/Sales|cube=\\"?\$\{CUBE\}|CUBE/, 'the embed must pin a cube reference');
must(/token/i, 'the embed must carry an embed token');

// C1: context load chooses the first visible level and measure.
must(/toHaveValue\(\s*'\[Store\]\.\[Store Country\]'/, 'C1: the first visible level must be asserted pre-selected');
must(/toBeChecked\(\)/, 'C1: the first measure must be asserted checked');
must(/saiku:load/, 'C1: the host must receive the saiku:load announcement');

// C2: member + measure changes reach the preview request.
must(/selectOption\(/, 'C2: the spec must change the row member filter');
must(/\.check\(\)/, 'C2: the spec must add a measure via its checkbox');
must(/preview/, 'C2: the spec must capture the preview request');
must(/\bmembers\b/, 'C2: the preview body must be asserted to carry the member selection');
must(/details|measures/, 'C2: the preview body must be asserted to carry the measures');
must(/X-Saiku-Embed-Token|searchParams|never in the URL/, 'C2: the token must be asserted out of the URL');

// C3: dashboard save = query first, then the returned query path.
must(/Save dashboard/, 'C3: the spec must exercise the save-dashboard flow');
must(/queryIndex|indexOf\(/, 'C3: the spec must assert the query save happens first');
must(/kind:\s*['"]reference['"]/, 'C3: the dashboard tile must carry a reference query');
must(/\bpath\b/, 'C3: the dashboard tile must be asserted to carry the returned query path');

// C4: the saved list refreshes and deletion reaches the intended object.
must(/Saved|refresh/i, 'C4: the spec must assert the saved-object list refreshes after a save');
must(/Delete/, 'C4: the spec must exercise deletion through the list');
must(/DELETE|delete/, 'C4: the spec must capture the delete request');
must(/searchParams\.get\('name'\)/, 'C4: the deletion must be asserted to name the intended object');

// C5: a failed authoring request shows an error and emits saiku:error.
must(/failPreviewWith|401|status:/, 'C5: the spec must arm a failing authoring request');
must(/role=['"]alert['"]|getByRole\('alert'\)|role=\\"alert\\"/, 'C5: the error must be asserted visible');
must(/saiku:error/, 'C5: the spec must assert the saiku:error event reaches the host');
must(/analytics surface is unavailable|message/, 'C5: the user-visible message must be asserted');

if (failures.length) {
	failures.forEach((f) => process.stderr.write(f + '\n'));
	process.exit(1);
}
process.stdout.write(
	'acceptance/2663: the Creator Mode widget interaction contract is pinned by a mocked-backend e2e spec\n'
);
