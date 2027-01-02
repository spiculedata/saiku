import type { Handle, ServerInit } from '@sveltejs/kit/hooks';
import { mayPass, startProblem } from '$lib/server/access';

/** Runs once, before the first request. */
export const init: ServerInit = () => {
	const problem = startProblem(process.env);
	if (problem) throw new Error(problem);
};

export const handle: Handle = async ({ event, resolve }) => {
	if (!mayPass(event.request.headers.get('authorization'), process.env)) {
		return new Response('Log in to use this app.', {
			status: 401,
			headers: { 'www-authenticate': 'Basic realm="Enigma", charset="UTF-8"' }
		});
	}
	return resolve(event);
};
