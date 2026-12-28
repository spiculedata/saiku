import { resolve } from '$app/paths';

// SvelteKit 3 removed `base` from $app/paths. The app is served under /enigma, so
// derive the same prefix (no trailing slash) from resolve('/').
export const base = resolve('/').replace(/\/$/, '');
