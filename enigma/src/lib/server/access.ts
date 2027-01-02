import { createHash, timingSafeEqual } from 'node:crypto';

/** The settings that decide who may use the app. */
export type AccessEnv = Record<string, string | undefined>;

/** Everyone who can reach the app can use it, as the Saiku user it is set up with. Only for demos. */
export function isDemo(env: AccessEnv): boolean {
	return env.ENIGMA_DEMO === 'true';
}

/** Why the app must not start with these settings; null if it may. */
export function startProblem(env: AccessEnv): string | null {
	if (isDemo(env)) return null;
	if (!env.SAIKU_PASS || env.SAIKU_PASS === 'admin') {
		return 'SAIKU_PASS is missing or the default password. Set the password of a Saiku user, or ENIGMA_DEMO=true for a demo.';
	}
	if (!env.ENIGMA_PASSWORD) {
		return 'ENIGMA_PASSWORD is missing. Set the password that users of this app log in with, or ENIGMA_DEMO=true for a demo.';
	}
	return null;
}

const digest = (text: string) => createHash('sha256').update(text).digest();

/** Whether a request with this Authorization header may pass (HTTP basic). */
export function mayPass(authorization: string | null, env: AccessEnv): boolean {
	if (isDemo(env)) return true;
	if (!env.ENIGMA_PASSWORD || !authorization?.startsWith('Basic ')) return false;
	const given = Buffer.from(authorization.slice('Basic '.length), 'base64').toString('utf8');
	return timingSafeEqual(digest(given), digest(`${env.ENIGMA_USER ?? 'enigma'}:${env.ENIGMA_PASSWORD}`));
}
