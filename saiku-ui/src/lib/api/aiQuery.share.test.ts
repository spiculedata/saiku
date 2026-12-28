/*
 * Unit tests for runSharedTileQuery — the guest share-page tile query
 * (issue #2653, contract defence for saiku#2520).
 *
 * The share page calls this for every tile with a guest token carried in
 * `X-Saiku-Share-Token` and `credentials: 'omit'`, so a logged-in session
 * cookie is never attached to a guest request. These tests pin that
 * request contract: if a future edit sends cookie credentials or moves
 * the token into the URL, they must fail.
 *
 * No network — global fetch is stubbed per test.
 */
import { afterEach, beforeEach, describe, expect, test, vi } from 'vitest';

import { runSharedTileQuery, type AiQueryResponse } from './aiQuery';

const SAMPLE_ENVELOPE = {
	cells: [],
	axes: [],
	rows: 0,
	columns: 0
} as unknown as AiQueryResponse;

describe('runSharedTileQuery', () => {
	let originalFetch: typeof globalThis.fetch;
	let fetchMock: ReturnType<typeof vi.fn<typeof fetch>>;

	beforeEach(() => {
		originalFetch = globalThis.fetch;
		fetchMock = vi.fn<typeof fetch>().mockResolvedValue(
			new Response(JSON.stringify(SAMPLE_ENVELOPE), {
				status: 200,
				headers: { 'Content-Type': 'application/json' }
			})
		);
		globalThis.fetch = fetchMock;
	});
	afterEach(() => {
		globalThis.fetch = originalFetch;
		vi.restoreAllMocks();
	});

	describe('guest request contract', () => {
		test('POSTs to the share-view tile query URL with the format parameter', async () => {
			await runSharedTileQuery('tok-1', 'tile-42');

			expect(fetchMock).toHaveBeenCalledTimes(1);
			const [url, init] = fetchMock.mock.calls[0] as [string, RequestInit];
			expect(url).toBe('/rest/saiku/share/view/tile/tile-42/query?format=records');
			expect(init.method).toBe('POST');
		});

		test('URL-encodes the tile ID', async () => {
			await runSharedTileQuery('tok-1', 'a b/c');

			const [url] = fetchMock.mock.calls[0] as [string, RequestInit];
			expect(url).toBe('/rest/saiku/share/view/tile/a%20b%2Fc/query?format=records');
		});

		test("sends credentials: 'omit' — the guest call must never carry a session cookie", async () => {
			await runSharedTileQuery('tok-1', 'tile-42');

			const [, init] = fetchMock.mock.calls[0] as [string, RequestInit];
			// Pinned on the literal init value: a removed `credentials: 'omit'`
			// leaves the property undefined (browser default 'same-origin',
			// which attaches cookies for same-origin guest requests).
			expect(init).toHaveProperty('credentials', 'omit');
		});

		test('carries the guest token in X-Saiku-Share-Token — never in the URL', async () => {
			await runSharedTileQuery('sekrit-token', 'tile-42');

			const [url, init] = fetchMock.mock.calls[0] as [string, RequestInit];
			expect(url).not.toContain('sekrit-token');
			expect(new URLSearchParams(url.split('?')[1]).get('token')).toBeNull();
			const headers = new Headers(init.headers);
			expect(headers.get('X-Saiku-Share-Token')).toBe('sekrit-token');
			expect(headers.get('Accept')).toBe('application/json');
		});

		test("serialises the requested format ('matrix')", async () => {
			await runSharedTileQuery('tok-1', 'tile-42', 'matrix');

			const [url] = fetchMock.mock.calls[0] as [string, RequestInit];
			expect(url.endsWith('/query?format=matrix')).toBe(true);
		});
	});

	describe('response envelope', () => {
		test('returns the parsed success envelope', async () => {
			const out = await runSharedTileQuery('tok-1', 'tile-42');

			expect(out).toEqual(SAMPLE_ENVELOPE);
		});

		test("rejects an empty body with the 'empty body' error contract", async () => {
			fetchMock.mockResolvedValue(new Response('', { status: 200 }));

			await expect(runSharedTileQuery('tok-1', 'tile-42')).rejects.toThrow(
				/runSharedTileQuery -> 200: empty body/
			);
		});

		test("rejects a malformed body with the 'non-JSON response' error contract", async () => {
			fetchMock.mockResolvedValue(
				new Response('<html>gateway error</html>', {
					status: 502,
					headers: { 'Content-Type': 'text/html' }
				})
			);

			await expect(runSharedTileQuery('tok-1', 'tile-42')).rejects.toThrow(
				/runSharedTileQuery -> 502: non-JSON response/
			);
		});
	});
});
