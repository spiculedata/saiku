import { expect, test, type Page } from './fixtures/coverage';

const ORIGINAL_XML = '<Schema name="Foodmart"><Cube name="Original"/></Schema>';
const EDITED_XML = '<Schema name="Foodmart"><Cube name="Edited"/></Schema>';
const YAML = 'semantic_model:\n- name: sample\n  relationships:\n  - from: ';

function model(name: string, dataset: string) {
	return {
		connection: name,
		name,
		datasets: [{ name: dataset, fields: [{ name: 'id' }], primaryKey: ['id'] }],
		metrics: [],
		relationships: []
	};
}

function cubeElement(name: string) {
	return {
		kind: 'CUBE',
		cube: name,
		container: null,
		name,
		signature: '',
		caption: null,
		displayPath: name
	};
}

async function registerBackend(
	page: Page,
	onModel?: (name: string) => Promise<void>,
	onDiff?: () => Record<string, unknown>,
	diffGate?: Promise<void>
): Promise<{ uploads: string[]; modelRequests: string[]; diffRequests: string[] }> {
	const uploads: string[] = [];
	const modelRequests: string[] = [];
	const diffRequests: string[] = [];
	// Register the fallback first; Playwright checks newer routes first.
	await page.route('**/rest/**', (route) =>
		route.fulfill({ status: 200, contentType: 'application/json', body: '{}' })
	);
	await page.route('**/rest/saiku/session', (route) =>
		route.fulfill({
			status: 200,
			contentType: 'application/json',
			body: JSON.stringify({
				username: 'admin',
				roles: ['ROLE_ADMIN'],
				sessionid: 'model-ide-test',
				language: 'en',
				isadmin: true
			})
		})
	);
	await page.route('**/rest/saiku/api/ai/cubes', (route) =>
		route.fulfill({ status: 200, contentType: 'application/json', body: '[]' })
	);
	await page.route('**/rest/saiku/admin/schema', (route) =>
		route.fulfill({
			status: 200,
			contentType: 'application/json',
			body: JSON.stringify([{ name: 'Foodmart', path: '/datasources/Foodmart.xml' }])
		})
	);
	await page.route('**/rest/saiku/admin/datasources', (route) =>
		route.fulfill({
			status: 200,
			contentType: 'application/json',
			body: JSON.stringify(
				['A', 'B'].map((name) => ({ id: name, connectionname: name, connectiontype: 'OSSIE' }))
			)
		})
	);
	await page.route('**/rest/saiku/admin/schema/Foodmart', async (route) => {
		if (route.request().method() === 'POST') {
			uploads.push(route.request().postData() ?? '');
			await route.fulfill({ status: 200, body: '' });
		} else {
			await route.fulfill({ status: 200, contentType: 'application/xml', body: ORIGINAL_XML });
		}
	});
	await page.route('**/rest/saiku/admin/ossie/schema/*', (route) =>
		route.fulfill({ status: 200, contentType: 'text/plain', body: YAML })
	);
	// Branch preview (saiku#1428): the Model IDE diffs the pending edit against the saved
	// copy via POST /rest/saiku/admin/model/diff.
	await page.route('**/rest/saiku/admin/model/diff', async (route) => {
		diffRequests.push(route.request().postData() ?? '');
		const report = onDiff?.() ?? {
			format: 'MONDRIAN_XML',
			beforeName: 'Foodmart',
			afterName: 'Foodmart',
			changes: [
				{
					type: 'ADDED',
					kind: 'CUBE',
					cube: 'Edited Cube',
					container: null,
					path: 'Edited Cube',
					fromName: null,
					toName: 'Edited Cube',
					from: null,
					to: cubeElement('Edited Cube'),
					breaking: false
				},
				{
					type: 'REMOVED',
					kind: 'CUBE',
					cube: 'Original Cube',
					container: null,
					path: 'Original Cube',
					fromName: 'Original Cube',
					toName: null,
					from: cubeElement('Original Cube'),
					to: null,
					breaking: true
				}
			],
			brokenReferences: [],
			filesScanned: 0,
			affectedFiles: 0,
			clean: true,
			breaking: true
		};
		// A test-controlled gate holds the response back so a later test can edit or switch
		// files while the preview request is in flight.
		await diffGate;
		await route.fulfill({
			status: 200,
			contentType: 'application/json',
			body: JSON.stringify(report)
		});
	});
	await page.route('**/rest/saiku/*/discover/*/ossie-model', async (route) => {
		const name = decodeURIComponent(
			new URL(route.request().url()).pathname.split('/').at(-2) ?? ''
		);
		modelRequests.push(name);
		await onModel?.(name);
		await route.fulfill({
			status: 200,
			contentType: 'application/json',
			body: JSON.stringify(model(name, name === 'A' ? 'live_alpha' : 'live_beta'))
		});
	});
	return { uploads, modelRequests, diffRequests };
}

async function selectOssie(page: Page, name: string): Promise<void> {
	const response = page.waitForResponse(
		(r) => r.url().endsWith(`/discover/${name}/ossie-model`) && r.status() === 200
	);
	await page.locator('.ide__file-list').getByRole('button', { name, exact: true }).click();
	await response;
	await expect(page.locator('.monaco-editor')).toBeVisible();
}

async function expectSuggestions(page: Page, present: string, absent: string): Promise<void> {
	const input = page.getByRole('textbox', { name: 'Editor content' });
	await input.focus();
	await input.press('Control+End');
	const suggestions = page.locator('.suggest-widget .monaco-list-row');
	// The response event can precede the page's catalogue update. Reopen completion
	// until the current datasource's names reach Monaco, then check the visible list.
	await expect
		.poll(async () => {
			await input.press('Escape');
			await input.press('Control+Space');
			return suggestions.filter({ hasText: present }).isVisible();
		})
		.toBe(true);
	await expect(suggestions.filter({ hasText: absent })).toHaveCount(0);
	await input.press('Escape');
}

test('opening a model from its URL selects it once after the list loads', async ({ page }) => {
	const backend = await registerBackend(page);
	await page.goto('/admin/model-ide?open=ossie%3AA');
	await expect(
		page.locator('.ide__file-list').getByRole('button', { name: 'A', exact: true })
	).toHaveClass(/ide__file--active/);
	await expectSuggestions(page, 'live_alpha', 'live_beta');
	expect(backend.modelRequests).toEqual(['A']);
});

test('Mondrian opens its saved XML and uploads the edited editor content', async ({ page }) => {
	const backend = await registerBackend(page);
	await page.goto('/admin/model-ide');
	await page.getByRole('button', { name: 'Foodmart' }).click();
	const editor = page.locator('.monaco-editor');
	await expect(editor).toContainText('Original');
	const input = editor.getByRole('textbox', { name: 'Editor content' });
	await input.focus();
	await input.press('Control+A');
	await page.keyboard.insertText(EDITED_XML);
	await expect(editor).toContainText('Edited');
	await page.getByRole('button', { name: 'Save', exact: true }).click();
	await expect(page.getByText(/Saved "Foodmart"/)).toBeVisible();
	expect(backend.uploads).toHaveLength(1);
	expect(backend.uploads[0]).toContain(EDITED_XML);
	expect(backend.uploads[0]).not.toContain(ORIGINAL_XML);
});

test('Preview changes reports the cubes the pending edit adds and removes', async ({ page }) => {
	const backend = await registerBackend(page);
	await page.goto('/admin/model-ide');
	await page.getByRole('button', { name: 'Foodmart' }).click();
	const editor = page.locator('.monaco-editor');
	await expect(editor).toContainText('Original');
	const input = editor.getByRole('textbox', { name: 'Editor content' });
	await input.focus();
	await input.press('Control+A');
	await page.keyboard.insertText(EDITED_XML);
	// Pending edit: the preview diffs against the saved copy.
	await expect(page.getByRole('button', { name: /Preview changes/ })).toBeEnabled();
	await page.getByRole('button', { name: /Preview changes/ }).click();
	await expect(page.getByText(/\+ Edited Cube/)).toBeVisible();
	await expect(page.getByText(/- Original Cube/)).toBeVisible();
	// The report names both sides after the open file.
	const body = JSON.parse(backend.diffRequests[0]) as {
		before: { content: string; name: string };
		after: { content: string; name: string };
	};
	expect(body.before.content).toContain('Original');
	expect(body.after.content).toContain('Edited');
	expect(body.before.name).toBe('Foodmart');
	expect(body.after.name).toBe('Foodmart');
	// Preview never writes: no upload until Save.
	expect(backend.uploads).toHaveLength(0);
});

test('editing after a preview drops the stale verdict', async ({ page }) => {
	await registerBackend(page);
	await page.goto('/admin/model-ide');
	await page.getByRole('button', { name: 'Foodmart' }).click();
	const editor = page.locator('.monaco-editor');
	await expect(editor).toContainText('Original');
	const input = editor.getByRole('textbox', { name: 'Editor content' });
	await input.focus();
	await input.press('Control+A');
	await page.keyboard.insertText(EDITED_XML);
	await page.getByRole('button', { name: /Preview changes/ }).click();
	await expect(page.getByText(/- Original Cube/)).toBeVisible();
	// One more keystroke: the verdict described the earlier buffer and must leave the screen.
	await input.press('Control+End');
	await page.keyboard.insertText(' ');
	await expect(page.getByText(/- Original Cube/)).toHaveCount(0);
	await expect(page.getByText(/\+ Edited Cube/)).toHaveCount(0);
	await expect(page.getByText(/safe to merge/i)).toHaveCount(0);
});

test('a delayed preview response that lands after an edit is not shown', async ({ page }) => {
	let releaseDiff!: () => void;
	const diffGate = new Promise<void>((resolve) => (releaseDiff = resolve));
	const backend = await registerBackend(page, undefined, undefined, diffGate);
	await page.goto('/admin/model-ide');
	await page.getByRole('button', { name: 'Foodmart' }).click();
	const editor = page.locator('.monaco-editor');
	await expect(editor).toContainText('Original');
	const input = editor.getByRole('textbox', { name: 'Editor content' });
	await input.focus();
	await input.press('Control+A');
	await page.keyboard.insertText(EDITED_XML);
	await page.getByRole('button', { name: /Preview changes/ }).click();
	await expect(page.getByText('Previewing…')).toBeVisible();
	// Edit while the request is in flight: its response describes the earlier buffer.
	await input.press('Control+End');
	await page.keyboard.insertText(' ');
	const lateResponse = page.waitForResponse((r) => r.url().endsWith('/admin/model/diff'));
	releaseDiff();
	await lateResponse;
	expect(backend.diffRequests).toHaveLength(1);
	await expect(page.getByText(/\+ Edited Cube/)).toHaveCount(0);
	await expect(page.getByText(/safe to merge/i)).toHaveCount(0);
	// The editor is usable again and a fresh preview for the current buffer still reports.
	await expect(page.getByRole('button', { name: /Preview changes/ })).toBeEnabled();
	await page.getByRole('button', { name: /Preview changes/ }).click();
	await expect(page.getByText(/\+ Edited Cube/)).toBeVisible();
	expect(backend.diffRequests).toHaveLength(2);
});

test('creating a new schema after a preview carries no stale verdict or diff view', async ({
	page
}) => {
	await registerBackend(page);
	await page.goto('/admin/model-ide');
	await page.getByRole('button', { name: 'Foodmart' }).click();
	const editor = page.locator('.monaco-editor');
	await expect(editor).toContainText('Original');
	const input = editor.getByRole('textbox', { name: 'Editor content' });
	await input.focus();
	await input.press('Control+A');
	await page.keyboard.insertText(EDITED_XML);
	await page.getByRole('button', { name: /Preview changes/ }).click();
	await expect(page.getByText(/- Original Cube/)).toBeVisible();
	await page.getByRole('button', { name: 'New schema' }).click();
	await page.getByRole('textbox', { name: 'New schema name' }).fill('Fresh');
	await page.getByRole('button', { name: 'Create', exact: true }).click();
	// The brand-new file opens clean: no verdict from the previous file's preview.
	await expect(editor).toContainText('NewSchema');
	await expect(page.getByText(/- Original Cube/)).toHaveCount(0);
	await expect(page.getByText(/\+ Edited Cube/)).toHaveCount(0);
	await expect(page.getByText(/safe to merge/i)).toHaveCount(0);
	await expect(page.getByRole('button', { name: 'Compare' })).toBeDisabled();
});

test('Preview reports a rename as breaking and lists broken references', async ({ page }) => {
	await registerBackend(page, undefined, () => ({
		format: 'MONDRIAN_XML',
		beforeName: 'Foodmart',
		afterName: 'Foodmart',
		changes: [
			{
				type: 'RENAMED',
				kind: 'CUBE',
				cube: 'Store Sales 2',
				container: null,
				path: 'Store Sales 2',
				fromName: 'Store Sales',
				toName: 'Store Sales 2',
				from: cubeElement('Store Sales'),
				to: cubeElement('Store Sales 2'),
				breaking: true
			}
		],
		brokenReferences: [
			{
				file: 'homes/admin/kpi.saikudash',
				location: 'tile-kpi',
				kind: 'CUBE',
				cube: null,
				dimension: null,
				name: 'Store Sales',
				reason: 'cube no longer exists in the model',
				describe:
					'homes/admin/kpi.saikudash — tile-kpi — [Store Sales] (cube no longer exists in the model)'
			}
		],
		filesScanned: 3,
		affectedFiles: 1,
		clean: false,
		breaking: true
	}));
	await page.goto('/admin/model-ide');
	await page.getByRole('button', { name: 'Foodmart' }).click();
	const editor = page.locator('.monaco-editor');
	await expect(editor).toContainText('Original');
	const input = editor.getByRole('textbox', { name: 'Editor content' });
	await input.focus();
	await input.press('Control+A');
	await page.keyboard.insertText(EDITED_XML);
	await page.getByRole('button', { name: /Preview changes/ }).click();
	await expect(page.getByText(/~ Store Sales → Store Sales 2/)).toBeVisible();
	await expect(page.getByText(/NOT safe to merge/)).toBeVisible();
	await expect(page.getByText(/kpi\.saikudash/)).toBeVisible();
});

test('Compare swaps the editor for a side-by-side diff against the saved copy', async ({
	page
}) => {
	await registerBackend(page);
	await page.goto('/admin/model-ide');
	await page.getByRole('button', { name: 'Foodmart' }).click();
	const editor = page.locator('.monaco-editor');
	await expect(editor).toContainText('Original');
	const input = editor.getByRole('textbox', { name: 'Editor content' });
	await input.focus();
	await input.press('Control+A');
	await page.keyboard.insertText(EDITED_XML);
	await page.getByRole('button', { name: 'Compare' }).click();
	const diffEditor = page.locator('.monaco-diff-editor');
	await expect(diffEditor).toBeVisible();
	// Both panes must have a visible layout. The left holds the saved copy and the right
	// holds the pending edit; text on a zero-height editor would not be usable.
	const originalPane = diffEditor.locator('.original .monaco-editor');
	const modifiedPane = diffEditor.locator('.modified .monaco-editor');
	await expect(originalPane).toBeVisible();
	await expect(modifiedPane).toBeVisible();
	await expect(originalPane).toContainText('Original');
	await expect(modifiedPane).toContainText('Edited');
	// Saving in Compare updates the saved copy on the left without leaving the view.
	await page.getByRole('button', { name: 'Save', exact: true }).click();
	await expect(page.getByText(/Saved "Foodmart"/)).toBeVisible();
	await expect(originalPane).toContainText('Edited');
	await expect(modifiedPane).toContainText('Edited');
	// The toggle stays available once the edit becomes the saved baseline.
	await expect(page.getByRole('button', { name: 'Editing' })).toBeEnabled();
	await page.getByRole('button', { name: 'Editing' }).click();
	await expect(page.locator('.monaco-diff-editor')).toHaveCount(0);
	await expect(editor).toContainText('Edited');
});

test('Compare on an unchanged file can return to editing', async ({ page }) => {
	await registerBackend(page);
	await page.goto('/admin/model-ide');
	await page.getByRole('button', { name: 'Foodmart' }).click();
	await page.getByRole('button', { name: 'Compare' }).click();
	const diffEditor = page.locator('.monaco-diff-editor');
	await expect(diffEditor.locator('.original .monaco-editor')).toContainText('Original');
	await expect(diffEditor.locator('.modified .monaco-editor')).toContainText('Original');
	await expect(page.getByRole('button', { name: 'Editing' })).toBeEnabled();
	await page.getByRole('button', { name: 'Editing' }).click();
	await expect(diffEditor).toHaveCount(0);
	await expect(page.locator('.monaco-editor')).toContainText('Original');
});

test('Ossie completion refreshes when returning to an already-open datasource', async ({
	page
}) => {
	const backend = await registerBackend(page);
	await page.goto('/admin/model-ide');
	await selectOssie(page, 'A');
	await expectSuggestions(page, 'live_alpha', 'live_beta');
	await selectOssie(page, 'B');
	await expectSuggestions(page, 'live_beta', 'live_alpha');
	await selectOssie(page, 'A');
	await expectSuggestions(page, 'live_alpha', 'live_beta');
	expect(backend.modelRequests).toEqual(['A', 'B', 'A']);
});

test('a late response from the prior datasource cannot replace current completion', async ({
	page
}) => {
	let releaseA!: () => void;
	const heldA = new Promise<void>((resolve) => (releaseA = resolve));
	const backend = await registerBackend(page, (name) => (name === 'A' ? heldA : Promise.resolve()));
	await page.goto('/admin/model-ide');
	await page.locator('.ide__file-list').getByRole('button', { name: 'A', exact: true }).click();
	await expect.poll(() => backend.modelRequests).toContain('A');
	await selectOssie(page, 'B');
	await expectSuggestions(page, 'live_beta', 'live_alpha');
	const lateResponse = page.waitForResponse((r) => r.url().endsWith('/discover/A/ossie-model'));
	releaseA();
	await lateResponse;
	await expectSuggestions(page, 'live_beta', 'live_alpha');
});
