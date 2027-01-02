import { json, error } from '@sveltejs/kit';
import type { RequestHandler } from './$types';
import { ossieGraph } from '$lib/server/saiku';
import { graphDepth } from '$lib/depth';

// Ownership graph traversal — proxies the Ossie model's recursive relationship
// walk so the client never talks to Saiku directly.
export const GET: RequestHandler = async ({ params, url }) => {
	const g = await ossieGraph(params.id, graphDepth(url.searchParams.get('depth')));
	if (!g) throw error(502, 'graph unavailable');
	return json(g);
};
