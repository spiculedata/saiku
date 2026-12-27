import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { expect, test, type Page } from './fixtures/coverage';

/**
 * saiku#2665: a plugin tile mounted through the EMBEDDED app bundle
 * (<saiku-embed kind="app"> → EmbedApp → EmbedGrid → EmbedPluginTile) must obey
 * the same security contract as the in-app tile (saiku#2440, saiku#1441):
 *
 *  1. the tile config carries ONLY a plugin id — the plugin ID drives the
 *     token-scoped REGISTRY fetch (`/embed/app/{path}/plugin/{id}/html`,
 *     `X-Saiku-Embed-Token`), never author-supplied markup from tile options;
 *  2. only that registry HTML renders, inside a `sandbox="allow-scripts"`
 *     iframe (opaque origin), and the frame displays the rows returned by the
 *     token-scoped per-tile embed query;
 *  3. an unavailable plugin renders a placeholder with NO plugin iframe.
 *
 * A regression in registry-only HTML loading or in forwarding the token-scoped
 * rows must fail here, exactly as it already fails for the in-app tile in
 * e2e/plugin-tile-csp.spec.ts.
 *
 * The embed element is mounted on a MINIMAL host page (served by this spec's
 * route handler, carrying no CSP) because that is the documented deployment:
 * a third-party host page includes /saiku-embed.js. Inside the strict-CSP SPA
 * shell a srcdoc frame would inherit the shell's script-src, which is a shell
 * property, not an embed contract.
 */

const here = dirname(fileURLToPath(import.meta.url));
const RECORDS_BARS_HTML = readFileSync(
	join(here, '../../saiku-launcher/src/main/resources/seed/tile-plugins/records-bars/plugin.html'),
	'utf8'
);

const APP_PATH = 'homes/admin/embed-plugin.saikuapp';
const EMBED_TOKEN = 'e2e-embed-token-2665';

/** Marker markup an author could smuggle through tile options — it must never render. */
const AUTHOR_HTML = '<div id="author-injected">PWNED</div>';

const APP_DOC = JSON.stringify({
	id: '',
	name: 'Embed plugin contract',
	version: 1,
	logo: null,
	theme: { mode: 'light' },
	nav: { position: 'top' },
	pages: [
		{
			id: 'p1',
			title: 'Overview',
			grid: {
				cols: 12,
				tiles: [
					{
						id: 't-plugin',
						type: 'custom',
						title: 'Plugin tile',
						x: 0,
						y: 0,
						w: 6,
						h: 4,
						query: { kind: 'reference', path: 'homes/admin/sales.saiku' },
						custom: {
							renderer: 'plugin',
							options: { pluginId: 'records-bars', markup: AUTHOR_HTML }
						}
					}
				]
			}
		}
	]
});

const RECORDS = [
	{ Store: 'Alpha', Sales: { value: 30, formatted: '30' } },
	{ Store: 'Bravo', Sales: { value: 20, formatted: '20' } },
	{ Store: 'Charlie', Sales: { value: 10, formatted: '10' } }
];

interface CapturedRequest {
	url: string;
	method: string;
	token: string | null;
}

/** Mock the token-scoped embed app surface: app doc, plugin HTML registry, tile query. */
async function mockEmbedBackend(
	page: Page,
	opts: { pluginAvailable: boolean }
): Promise<{
	appDocRequests: CapturedRequest[];
	pluginHtmlRequests: CapturedRequest[];
	tileQueryRequests: CapturedRequest[];
}> {
	const appDocRequests: CapturedRequest[] = [];
	const pluginHtmlRequests: CapturedRequest[] = [];
	const tileQueryRequests: CapturedRequest[] = [];

	// Registered first so the specific embed-app handler below takes precedence.
	await page.route('**/rest/**', async (route) => {
		await route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
	});
	await page.route('**/rest/saiku/api/embed/app/**', async (route) => {
		const req = route.request();
		const pathname = new URL(req.url()).pathname;
		const captured: CapturedRequest = {
			url: pathname,
			method: req.method(),
			token: req.headers()['x-saiku-embed-token'] ?? null
		};
		if (/\/plugin\/records-bars\/html$/.test(pathname)) {
			pluginHtmlRequests.push(captured);
			if (!opts.pluginAvailable) {
				await route.fulfill({
					status: 404,
					contentType: 'application/json',
					body: JSON.stringify({ status: 'EMBED_INVALID', error: 'Plugin not installed.' })
				});
				return;
			}
			await route.fulfill({ status: 200, contentType: 'text/html', body: RECORDS_BARS_HTML });
			return;
		}
		if (/\/page\/[^/]+\/tile\/[^/]+\/query$/.test(pathname)) {
			tileQueryRequests.push(captured);
			await route.fulfill({
				status: 200,
				contentType: 'application/json',
				body: JSON.stringify({ format: 'records', data: RECORDS })
			});
			return;
		}
		if (pathname.endsWith(`/embed/app/${APP_PATH}`)) {
			appDocRequests.push(captured);
			await route.fulfill({ status: 200, contentType: 'application/json', body: APP_DOC });
			return;
		}
		await route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
	});
	return { appDocRequests, pluginHtmlRequests, tileQueryRequests };
}

/** Serve a minimal, CSP-free host page (the documented embed deployment) and mount
 *  <saiku-embed kind="app"> with the built bundle at /saiku-embed.js. */
async function mountEmbedApp(page: Page): Promise<void> {
	await page.route('**/e2e-embed-host.html', async (route) => {
		await route.fulfill({
			status: 200,
			contentType: 'text/html',
			body: '<!DOCTYPE html><html><head><title>Embed host</title></head><body></body></html>'
		});
	});
	await page.goto('/e2e-embed-host.html');
	await page.evaluate(() => {
		return new Promise<void>((resolve, reject) => {
			const script = document.createElement('script');
			script.src = '/saiku-embed.js';
			script.onload = () => resolve();
			script.onerror = () => reject(new Error('failed to load /saiku-embed.js from the bundle'));
			document.head.appendChild(script);
		});
	});
	await page.evaluate((token) => {
		const el = document.createElement('saiku-embed');
		el.setAttribute('kind', 'app');
		el.setAttribute('server', ''); // empty = same-origin: the fetchers build relative URLs
		el.setAttribute('token', token);
		el.setAttribute('path', 'homes/admin/embed-plugin.saikuapp');
		el.setAttribute('height', '600px');
		document.body.appendChild(el);
	}, EMBED_TOKEN);
}

test.describe('plugin tile through the embedded app bundle (mocked backend)', () => {
	test('the plugin id drives the token-scoped registry fetch and only registry HTML renders sandboxed', async ({
		page
	}) => {
		const { appDocRequests, pluginHtmlRequests, tileQueryRequests } = await mockEmbedBackend(page, {
			pluginAvailable: true
		});
		const pageErrors: string[] = [];
		page.on('pageerror', (err) => pageErrors.push(err.message));

		await mountEmbedApp(page);

		// The token pins the app: the app document fetch itself is token-scoped.
		await expect(page.locator('saiku-embed')).toBeVisible({ timeout: 20_000 });
		await expect.poll(() => appDocRequests.length, { timeout: 20_000 }).toBeGreaterThanOrEqual(1);
		expect(appDocRequests[0].token, 'the app doc fetch carries the embed token').toBe(EMBED_TOKEN);

		// C1: the plugin ID (and only it) drives the registry fetch, with the token.
		await expect
			.poll(() => pluginHtmlRequests.length, { timeout: 20_000 })
			.toBeGreaterThanOrEqual(1);
		expect(pluginHtmlRequests[0].url).toBe(
			`/rest/saiku/api/embed/app/${APP_PATH}/plugin/records-bars/html`
		);
		expect(pluginHtmlRequests[0].method).toBe('GET');
		expect(pluginHtmlRequests[0].token, 'the registry HTML fetch carries the embed token').toBe(
			EMBED_TOKEN
		);

		// C2 (data side): the rows the frame displays come from the token-scoped
		// per-tile embed query — and no second, unfiltered fetch exists.
		await expect
			.poll(() => tileQueryRequests.length, { timeout: 20_000 })
			.toBeGreaterThanOrEqual(1);
		expect(tileQueryRequests[0].method).toBe('POST');
		expect(tileQueryRequests[0].token, 'the tile query carries the embed token').toBe(EMBED_TOKEN);

		// Only the registry HTML is rendered, inside an allow-scripts sandboxed iframe.
		const frameEl = page.locator('iframe[title="Plugin tile"]');
		await expect(frameEl).toHaveCount(1, { timeout: 20_000 });
		await expect(frameEl).toHaveAttribute('sandbox', 'allow-scripts');
		const srcdoc = await frameEl.getAttribute('srcdoc');
		expect(srcdoc, 'the frame document is the fetched registry HTML').toContain(
			'Records Bar Chart'
		);
		expect(
			srcdoc,
			'author-supplied markup from tile options never reaches the frame document'
		).not.toContain('author-injected');

		// The frame displays the rows returned by the token-scoped tile query.
		const frame = page.frameLocator('iframe[title="Plugin tile"]');
		await expect(frame.locator('.row')).toHaveCount(RECORDS.length, { timeout: 20_000 });
		await expect(frame.locator('.row .label')).toHaveText(['Alpha', 'Bravo', 'Charlie']);
		await expect(frame.getByText('Waiting for data…')).toHaveCount(0);

		// C2 (host side): the author markup was forwarded only as opaque plugin
		// options data — it never renders in the host page or any frame.
		await expect(page.locator('#author-injected')).toHaveCount(0);
		for (const f of page.frames()) {
			expect(
				await f.locator('#author-injected').count(),
				'no frame renders the author-supplied markup'
			).toBe(0);
		}
		expect(pageErrors, 'no page errors on the embed surface').toEqual([]);
	});

	test('an unavailable plugin renders the placeholder with no plugin iframe', async ({ page }) => {
		await mockEmbedBackend(page, { pluginAvailable: false });
		await mountEmbedApp(page);

		const frameEl = page.locator('iframe[title="Plugin tile"]');
		await expect(frameEl).toHaveCount(0, { timeout: 20_000 });
		await expect(page.locator('.state.muted')).toHaveText(/Plugin not installed: records-bars/, {
			timeout: 20_000
		});
		// The failure degrades to a placeholder — the author option markup still never renders.
		await expect(page.locator('#author-injected')).toHaveCount(0);
	});
});
