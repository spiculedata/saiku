/*
 * Wire-contract tests for the model-diff client — the backend the Model IDE's branch
 * preview (#1428) calls. Locks the details the IDE depends on:
 *  - POSTs both sides as inline `content` (the IDE never names a server path);
 *  - the request carries credentials and asks for JSON;
 *  - a typed rejection (400, body `REASON: message`) surfaces the server's message, not
 *    a bare status — the preview panel prints it next to the linter's findings.
 */
import { afterEach, beforeEach, describe, expect, test, vi } from 'vitest';
import { diffModelContents } from './modelDiff';

const REPORT = {
	format: 'MONDRIAN_XML',
	beforeName: 'Foodmart',
	afterName: 'Foodmart',
	changes: [],
	brokenReferences: [],
	filesScanned: 0,
	affectedFiles: 0,
	clean: true,
	breaking: false
};

describe('diffModelContents', () => {
	let originalFetch: typeof globalThis.fetch;

	beforeEach(() => {
		originalFetch = globalThis.fetch;
	});
	afterEach(() => {
		globalThis.fetch = originalFetch;
	});

	test('POSTs both models as inline content to the admin model-diff path', async () => {
		const fetchMock = vi
			.fn()
			.mockResolvedValue(new Response(JSON.stringify(REPORT), { status: 200 }));
		globalThis.fetch = fetchMock;

		const out = await diffModelContents('<Schema name="A"/>', '<Schema name="B"/>', 'Foodmart');

		expect(out).toEqual(REPORT);
		const [url, init] = fetchMock.mock.calls[0] as [string, RequestInit];
		expect(url).toBe('/rest/saiku/admin/model/diff');
		expect(init.method).toBe('POST');
		expect(init.credentials).toBe('include');
		const headers = init.headers as Record<string, string>;
		expect(headers['Content-Type']).toBe('application/json');
		expect(JSON.parse(init.body as string)).toEqual({
			before: { content: '<Schema name="A"/>', name: 'Foodmart' },
			after: { content: '<Schema name="B"/>', name: 'Foodmart' }
		});
	});

	test('surfaces the server rejection message on a 400 (typed model-diff failure)', async () => {
		globalThis.fetch = vi
			.fn()
			.mockResolvedValue(new Response('MALFORMED: unexpected token', { status: 400 }));

		await expect(diffModelContents('broken', 'broken', 'x')).rejects.toThrow(
			'MALFORMED: unexpected token'
		);
	});

	test('falls back to the bare status when the error body is unreadable', async () => {
		globalThis.fetch = vi.fn().mockResolvedValue(new Response('', { status: 500 }));

		await expect(diffModelContents('a', 'b', 'x')).rejects.toThrow('model diff -> 500');
	});
});
