import { expect, test, type Page } from './fixtures/coverage';

/**
 * Creator Mode widget interaction regression (saiku#2663).
 *
 * `creatorApi.test.ts` pins the request documents, but nothing exercises
 * `<saiku-embed kind="creator">` itself: a broken picker, a stale selection,
 * save ordering, or a swallowed error would ship green. This spec mounts the
 * real custom element from the built embed bundle on a synthetic host page and
 * drives it through the host-visible UI with a mocked authoring backend:
 *
 * 1. Context load chooses the first visible level and measure.
 * 2. Changing a row member and a measure reaches the preview request.
 * 3. Saving a dashboard saves the query FIRST, then sends the returned query
 *    path inside the dashboard tile (the server stores the pair, not a
 *    self-contained query blob — EmbedCreator.saveDashboard's contract).
 * 4. The saved-object list refreshes after a save, and deleting reaches the
 *    intended object (by name, the one thing the client is allowed to send).
 * 5. A failed authoring request displays an error and re-dispatches
 *    `saiku:error` to the host page.
 *
 * The embed bundle (dist/saiku-embed.js) is served by the same `vite preview`
 * server the other mocked specs use; `npm run build` produces it after the
 * SvelteKit app (vite.config.embed.ts writes dist/<tag>.js).
 */

/** Host-visible cube reference the spec's embed token pins. */
const CUBE = 'FoodMart/foodmart/Sales';
const TOKEN = 'tok_e2e-creator';
const AUTHORING = /\/rest\/saiku\/api\/embed\/authoring\/FoodMart\/foodmart\/Sales/;
const CONTEXT_ROUTE = new RegExp(`${AUTHORING.source}/context$`);
const OBJECTS_ROUTE = new RegExp(`${AUTHORING.source}/objects$`);
const PREVIEW_ROUTE = /\/preview\?format=/;
const SAVE_QUERY_ROUTE = new RegExp(`${AUTHORING.source}/query$`);
const SAVE_DASHBOARD_ROUTE = new RegExp(`${AUTHORING.source}/dashboard$`);
const DELETE_ROUTE = /\/object\?name=/;

/** The authoring context the mocked server returns for the pinned cube. */
const CONTEXT_BODY = {
	tenantId: 'tenant-e2e',
	scopePath: '/tenants/tenant-e2e',
	cube: CUBE,
	cubeCaption: 'Sales',
	dimensions: [
		{
			name: '[Store]',
			caption: 'Store',
			levels: [
				{
					name: '[Store].[Store Country]',
					caption: 'Store Country',
					truncated: false,
					members: ['USA', 'Canada']
				},
				{
					name: '[Store].[Store City]',
					caption: 'Store City',
					truncated: false,
					members: ['USA', 'Mexico', 'Canada']
				}
			]
		},
		{
			name: '[Gender]',
			caption: 'Gender',
			levels: [
				{ name: '[Gender].[Gender]', caption: 'Gender', truncated: false, members: ['F', 'M'] }
			]
		}
	],
	measures: [
		{ name: '[Measures].[Unit Sales]', caption: 'Unit Sales' },
		{ name: '[Measures].[Store Sales]', caption: 'Store Sales' }
	]
};

/** One captured authoring request: which endpoint, the URL and the JSON body. */
interface CapturedRequest {
	endpoint: 'context' | 'objects' | 'preview' | 'query' | 'dashboard' | 'delete';
	url: URL;
	body: unknown;
	headers: Record<string, string>;
}

interface CreatorBackend {
	requests: CapturedRequest[];
	savedObjects: Array<{ name: string; path: string; type: 'query' | 'dashboard' }>;
	/** When set, the preview endpoint answers with this status instead of 200. */
	failPreviewWith: number | null;
}

interface SavedObjectRequestBody {
	name?: string;
}

interface PreviewRequestBody {
	query: {
		queryModel: {
			axes: { ROWS: { hierarchies: Array<Record<string, unknown>> } };
			details: { measures: Array<{ name: string }> };
		};
	};
}

interface DashboardRequestBody {
	name?: string;
	dashboard?: {
		layout: { tiles: Array<{ query: { kind: string; path: string } }> };
	};
}

/**
 * Mock every authoring endpoint the widget calls and load a host page that
 * mounts `<saiku-embed kind="creator">` from the built embed bundle. Returns
 * the shared backend state so tests can assert on what reached the server.
 */
async function mountCreator(page: Page): Promise<CreatorBackend> {
	const backend: CreatorBackend = {
		requests: [],
		savedObjects: [
			{
				name: 'Old query',
				path: '/tenants/tenant-e2e/Old query.saiku',
				type: 'query'
			}
		],
		failPreviewWith: null
	};

	const json = (status: number, body: unknown) => ({
		status,
		contentType: 'application/json',
		body: JSON.stringify(body)
	});

	const capture = (
		endpoint: CapturedRequest['endpoint'],
		route: {
			request: () => {
				url: string;
				headers: () => Record<string, string>;
				postData: () => string | null;
			};
		},
		body: unknown
	): void => {
		backend.requests.push({
			endpoint,
			url: new URL(route.request().url()),
			body,
			headers: route.request().headers()
		});
	};

	// The pinned cube's catalogue. `context` and `objects` are fetched in
	// parallel on mount; both are needed before the builder renders.
	await page.route(CONTEXT_ROUTE, async (route) => {
		capture('context', route, null);
		await route.fulfill(json(200, CONTEXT_BODY));
	});
	await page.route(OBJECTS_ROUTE, async (route) => {
		capture('objects', route, null);
		await route.fulfill(
			json(200, {
				tenantId: 'tenant-e2e',
				scopePath: '/tenants/tenant-e2e',
				objects: backend.savedObjects
			})
		);
	});

	// Preview — fails when the test arms `failPreviewWith`.
	await page.route(PREVIEW_ROUTE, async (route) => {
		capture('preview', route, JSON.parse(route.request().postData() ?? '{}'));
		if (backend.failPreviewWith !== null) {
			await route.fulfill(
				json(backend.failPreviewWith, { status: 'ERROR', error: 'authoring unavailable' })
			);
			return;
		}
		await route.fulfill(
			json(200, {
				format: 'records',
				data: [
					{
						'Store Country': { value: null, formatted: 'USA' },
						'Unit Sales': { value: 123, formatted: '123' },
						'Store Sales': { value: 456, formatted: '456.00' }
					}
				]
			})
		);
	});

	// Save query — the server sanitises the name and answers with the saved path.
	await page.route(SAVE_QUERY_ROUTE, async (route) => {
		const body = JSON.parse(route.request().postData() ?? '{}') as SavedObjectRequestBody;
		capture('query', route, body);
		const path = `/tenants/tenant-e2e/${body.name ?? 'query'}.saiku`;
		backend.savedObjects.push({ name: body.name ?? 'query', path, type: 'query' });
		await route.fulfill(json(200, { path }));
	});

	// Save dashboard.
	await page.route(SAVE_DASHBOARD_ROUTE, async (route) => {
		const body = JSON.parse(route.request().postData() ?? '{}') as SavedObjectRequestBody;
		capture('dashboard', route, body);
		const path = `/tenants/tenant-e2e/${body.name ?? 'dashboard'}.saikudash`;
		backend.savedObjects.push({ name: body.name ?? 'dashboard', path, type: 'dashboard' });
		await route.fulfill(json(200, { path }));
	});

	// Delete — regex, not glob: `?` is a wildcard in Playwright globs and the
	// query string carries the intended object's name.
	await page.route(DELETE_ROUTE, async (route) => {
		capture('delete', route, null);
		const name = new URL(route.request().url()).searchParams.get('name') ?? '';
		backend.savedObjects = backend.savedObjects.filter((o) => o.name !== name);
		await route.fulfill(json(200, { ok: true }));
	});

	// The host page: one script tag loads the embed bundle, one element mounts
	// the creator. The bundle is a self-contained IIFE at dist/saiku-embed.js.
	await page.route(/\/embed-host\.html$/, (route) =>
		route.fulfill({
			status: 200,
			contentType: 'text/html',
			body: `<!doctype html>
<html>
	<head><meta charset="utf-8" /></head>
	<body>
		<saiku-embed kind="creator" cube="${CUBE}" token="${TOKEN}"></saiku-embed>
		<script src="/saiku-embed.js"></script>
	</body>
</html>`
		})
	);

	// The element re-dispatches saiku:load / saiku:error as bubbling, composed
	// CustomEvents — record them the way a host page would.
	await page.addInitScript(() => {
		const events: Array<{ type: string; detail: unknown }> = [];
		(window as unknown as { saikuEvents: typeof events }).saikuEvents = events;
		for (const type of ['saiku:load', 'saiku:error']) {
			document.addEventListener(type, (e) => {
				events.push({ type, detail: (e as CustomEvent).detail });
			});
		}
	});

	await page.goto('/embed-host.html');
	// The builder renders only once the context has loaded.
	await expect(page.getByRole('heading', { name: 'Sales', exact: true })).toBeVisible();
	return backend;
}

/** The widget's host-visible surface, addressed through the custom element
 *  (Playwright pierces the open shadow root). */
function creator(page: Page) {
	return page.locator('saiku-embed');
}

function recordedEvents(page: Page): Promise<Array<{ type: string; detail: unknown }>> {
	return page.evaluate(
		() =>
			(window as unknown as { saikuEvents: Array<{ type: string; detail: unknown }> }).saikuEvents
	);
}

test.describe('Creator Mode widget (mocked authoring backend)', () => {
	test('context load chooses the first visible level and measure', async ({ page }) => {
		const backend = await mountCreator(page);

		// First level of the first dimension is pre-selected with "all members".
		await expect(creator(page).getByLabel('Level 1', { exact: true })).toHaveValue(
			'[Store].[Store Country]'
		);
		await expect(creator(page).getByLabel('Member filter for level 1')).toHaveValue('');

		// First measure is checked, the second is not.
		await expect(
			creator(page).getByRole('checkbox', { name: 'Unit Sales', exact: true })
		).toBeChecked();
		await expect(
			creator(page).getByRole('checkbox', { name: 'Store Sales', exact: true })
		).not.toBeChecked();

		// The host saw the creator announce itself, and the object list loaded.
		expect(await recordedEvents(page)).toContainEqual({
			type: 'saiku:load',
			detail: { kind: 'creator', cube: CUBE, tenant: 'tenant-e2e' }
		});
		await expect(creator(page).getByText('Old query')).toBeVisible();
		expect(backend.requests.map((r) => r.endpoint).sort()).toEqual(['context', 'objects']);
	});

	test('changing a row member and a measure reaches the preview request', async ({ page }) => {
		const backend = await mountCreator(page);

		await creator(page).getByLabel('Member filter for level 1').selectOption('USA');
		await creator(page).getByRole('checkbox', { name: 'Store Sales', exact: true }).check();
		await creator(page).getByRole('button', { name: 'Run' }).click();

		await expect(creator(page).getByRole('table')).toBeVisible();
		await expect(creator(page).getByRole('cell', { name: '123' })).toBeVisible();

		const preview = backend.requests.find((r) => r.endpoint === 'preview');
		expect(preview).toBeDefined();
		// The embed token rides the header, never the URL.
		expect(preview?.headers['x-saiku-embed-token']).toBe(TOKEN);
		expect(preview?.url.searchParams.get('format')).toBe('records');
		const body = (preview?.body ?? {}) as PreviewRequestBody;
		const rows = body.query?.queryModel?.axes?.ROWS?.hierarchies ?? [];
		expect(rows).toHaveLength(1);
		expect(rows[0].name).toBe('[Store].[Store Country]');
		expect(
			(rows[0].levels as Record<string, { selection: { members: Array<{ name: string }> } }>)[
				'[Store].[Store Country]'
			].selection.members
		).toEqual([{ name: 'USA', uniqueName: 'USA', caption: 'USA' }]);
		expect(body.query.queryModel.details.measures.map((m) => m.name)).toEqual([
			'[Measures].[Unit Sales]',
			'[Measures].[Store Sales]'
		]);
	});

	test('saving a dashboard saves its query first, then sends the returned query path', async ({
		page
	}) => {
		const backend = await mountCreator(page);

		await creator(page).getByLabel('Name').fill('E2E dashboard');
		await creator(page).getByRole('button', { name: 'Save dashboard' }).click();

		// The notice names the dashboard path the server returned.
		await expect(
			creator(page).getByText('Saved /tenants/tenant-e2e/E2E dashboard.saikudash')
		).toBeVisible();

		const saveQuery = backend.requests.find((r) => r.endpoint === 'query');
		const saveDashboard = backend.requests.find((r) => r.endpoint === 'dashboard');
		expect(saveQuery).toBeDefined();
		expect(saveDashboard).toBeDefined();

		// Order is load-bearing: the dashboard tile references a saved query, so
		// the query must reach the server first.
		const queryIndex = backend.requests.indexOf(saveQuery!);
		const dashboardIndex = backend.requests.indexOf(saveDashboard!);
		expect(queryIndex).toBeLessThan(dashboardIndex);

		// The dashboard POST carries the path the query save returned, not a
		// re-derived one.
		const queryBody = (saveQuery?.body ?? {}) as SavedObjectRequestBody;
		expect(queryBody.name).toBe('E2E dashboard (query)');
		const dashboardBody = (saveDashboard?.body ?? {}) as DashboardRequestBody;
		expect(dashboardBody.name).toBe('E2E dashboard');
		expect(dashboardBody.dashboard?.layout.tiles).toHaveLength(1);
		expect(dashboardBody.dashboard?.layout.tiles[0].query).toEqual({
			kind: 'reference',
			path: '/tenants/tenant-e2e/E2E dashboard (query).saiku'
		});
	});

	test('the saved-object list refreshes after a save and deletion reaches the intended object', async ({
		page
	}) => {
		const backend = await mountCreator(page);

		// Saving refreshes the list: both new objects appear without a reload.
		await creator(page).getByLabel('Name').fill('E2E dashboard');
		await creator(page).getByRole('button', { name: 'Save dashboard' }).click();
		await expect(creator(page).getByText('E2E dashboard', { exact: true })).toBeVisible();
		await expect(creator(page).getByText('E2E dashboard (query)', { exact: true })).toBeVisible();

		// Deleting "Old query" must reach the server addressed to THAT object.
		await creator(page)
			.locator('li')
			.filter({ hasText: 'Old query' })
			.getByRole('button', { name: 'Delete' })
			.click();
		await expect(creator(page).getByText('Deleted Old query')).toBeVisible();
		await expect(creator(page).locator('li').filter({ hasText: 'Old query' })).toHaveCount(0);

		const deletion = backend.requests.find((r) => r.endpoint === 'delete');
		expect(deletion).toBeDefined();
		expect(deletion?.url.searchParams.get('name')).toBe('Old query');
		// The list re-fetched after the save and again after the delete.
		const objectFetches = backend.requests.filter((r) => r.endpoint === 'objects');
		expect(objectFetches.length).toBeGreaterThanOrEqual(2);
	});

	test('a failed authoring request displays an error and emits saiku:error', async ({ page }) => {
		const backend = await mountCreator(page);

		backend.failPreviewWith = 401;
		await creator(page).getByRole('button', { name: 'Run' }).click();

		// The user-visible message, not a stack trace or a status code.
		const alert = creator(page).getByRole('alert');
		await expect(alert).toBeVisible();
		await expect(alert).toHaveText('This analytics surface is unavailable.');

		// And the host page saw the re-dispatched event.
		expect(await recordedEvents(page)).toContainEqual({
			type: 'saiku:error',
			detail: { message: 'This analytics surface is unavailable.' }
		});
	});
});
