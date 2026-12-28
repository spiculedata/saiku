import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { getCurrentSession, login, logout, type SaikuSession } from './session';

// saiku#2629: direct contract tests for the session API client. session.ts
// talks to /rest/saiku/session with cookie credentials; these tests stub
// globalThis.fetch so the HTTP request shape and the JSON parsing rules are
// asserted directly, with no network and no auth interceptor installed.

function session(overrides: Partial<SaikuSession> = {}): SaikuSession {
	return {
		username: 'admin',
		roles: ['ROLE_ADMIN'],
		sessionid: 'abc123',
		language: 'en',
		isadmin: true,
		...overrides
	};
}

function jsonResponse(body: string, status = 200): Response {
	return new Response(body, {
		status,
		headers: { 'Content-Type': 'application/json' }
	});
}

function stubFetch(...responses: Array<Response | Error>): ReturnType<typeof vi.fn> {
	const fn = vi.fn();
	for (const r of responses) {
		if (r instanceof Error) fn.mockRejectedValueOnce(r);
		else fn.mockResolvedValueOnce(r);
	}
	globalThis.fetch = fn as unknown as typeof fetch;
	return fn;
}

describe('session API client', () => {
	let originalFetch: typeof fetch;

	beforeEach(() => {
		originalFetch = globalThis.fetch;
	});

	afterEach(() => {
		globalThis.fetch = originalFetch;
		vi.unstubAllGlobals();
	});

	describe('login', () => {
		it('POSTs form-encoded credentials with credentials: include and returns the follow-up session', async () => {
			const s = session();
			const fn = stubFetch(jsonResponse(''), jsonResponse(JSON.stringify(s)));

			const result = await login('admin', 'secret');

			expect(result).toEqual(s);
			expect(fn).toHaveBeenCalledTimes(2);

			const [url, init] = fn.mock.calls[0] as [string, RequestInit];
			expect(url).toBe('/rest/saiku/session');
			expect(init.method).toBe('POST');
			expect(init.credentials).toBe('include');
			expect(init.headers).toEqual({ 'Content-Type': 'application/x-www-form-urlencoded' });
			expect(String(init.body)).toBe('username=admin&password=secret');

			const [getUrl, getInit] = fn.mock.calls[1] as [string, RequestInit];
			expect(getUrl).toBe('/rest/saiku/session');
			expect(getInit.method).toBeUndefined();
			expect(getInit.credentials).toBe('include');
		});

		it('encodes special characters in credentials as a URLSearchParams body', async () => {
			stubFetch(jsonResponse(''), jsonResponse(JSON.stringify(session())));
			await login('user@example.com', 'p&=+ w');

			const [, init] = (globalThis.fetch as ReturnType<typeof vi.fn>).mock.calls[0] as [
				string,
				RequestInit
			];
			expect(String(init.body)).toBe('username=user%40example.com&password=p%26%3D%2B+w');
		});

		it('rejects when the POST is not ok, without fetching the session', async () => {
			const fn = stubFetch(jsonResponse('nope', 401));

			await expect(login('admin', 'bad')).rejects.toThrow(/Login failed \(401\)/);
			expect(fn).toHaveBeenCalledTimes(1);
		});

		it('rejects when the follow-up session lookup returns nothing usable', async () => {
			stubFetch(jsonResponse(''), jsonResponse('null', 200));

			await expect(login('admin', 'secret')).rejects.toThrow(
				/Login succeeded but no session was returned/
			);
		});
	});

	describe('getCurrentSession', () => {
		it('GETs the session with credentials: include and Accept: application/json', async () => {
			const fn = stubFetch(jsonResponse(JSON.stringify(session())));

			const result = await getCurrentSession();

			expect(result).toEqual(session());
			const [url, init] = fn.mock.calls[0] as [string, RequestInit];
			expect(url).toBe('/rest/saiku/session');
			expect(init.credentials).toBe('include');
			expect(init.headers).toEqual({ Accept: 'application/json' });
		});

		it('returns null on 401 and 403', async () => {
			stubFetch(jsonResponse('unauthorized', 401));
			await expect(getCurrentSession()).resolves.toBeNull();

			stubFetch(jsonResponse('forbidden', 403));
			await expect(getCurrentSession()).resolves.toBeNull();
		});

		it('returns null on any other unsuccessful status', async () => {
			stubFetch(jsonResponse('boom', 500));
			await expect(getCurrentSession()).resolves.toBeNull();
		});

		it('returns null on empty body, malformed JSON, and null JSON', async () => {
			stubFetch(jsonResponse(''));
			await expect(getCurrentSession()).resolves.toBeNull();

			stubFetch(jsonResponse('not json {'));
			await expect(getCurrentSession()).resolves.toBeNull();

			stubFetch(jsonResponse('null'));
			await expect(getCurrentSession()).resolves.toBeNull();
		});

		it('returns null when username or roles are missing or malformed', async () => {
			stubFetch(jsonResponse(JSON.stringify({ roles: [], sessionid: 'x' })));
			await expect(getCurrentSession()).resolves.toBeNull();

			stubFetch(jsonResponse(JSON.stringify({ username: 'admin', roles: 'ROLE_ADMIN' })));
			await expect(getCurrentSession()).resolves.toBeNull();

			stubFetch(jsonResponse(JSON.stringify({ username: 'admin' })));
			await expect(getCurrentSession()).resolves.toBeNull();
		});
	});

	describe('logout', () => {
		it('DELETEs the session with credentials: include', async () => {
			const fn = stubFetch(jsonResponse('', 200));

			await logout();

			expect(fn).toHaveBeenCalledTimes(1);
			const [url, init] = fn.mock.calls[0] as [string, RequestInit];
			expect(url).toBe('/rest/saiku/session');
			expect(init.method).toBe('DELETE');
			expect(init.credentials).toBe('include');
		});

		it('resolves even when the DELETE fails', async () => {
			stubFetch(jsonResponse('gone', 500));
			await expect(logout()).resolves.toBeUndefined();
		});
	});
});
