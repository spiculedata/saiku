import adapter from '@sveltejs/adapter-node';
import { sveltekit } from '@sveltejs/kit/vite';
import { vitePreprocess } from '@sveltejs/vite-plugin-svelte';
import { defineConfig } from 'vitest/config';

// SvelteKit 3 no longer reads svelte.config.js: its options go to the sveltekit() plugin.
export default defineConfig({
	plugins: [
		sveltekit({
			preprocess: vitePreprocess(),
			adapter: adapter(),
			paths: { base: '/enigma' },
			csp: {
				directives: {
					'default-src': ['self'],
					'script-src': ['self'],
					// Svelte and the chart libraries set style attributes.
					'style-src': ['self', 'unsafe-inline', 'https://fonts.googleapis.com'],
					'font-src': ['self', 'https://fonts.gstatic.com'],
					'img-src': ['self', 'data:', 'blob:'],
					'connect-src': ['self'],
					'object-src': ['none'],
					'base-uri': ['self'],
					'form-action': ['self'],
					'frame-ancestors': ['self']
				}
			},
			// SvelteKit 3 dropped the built-in `$lib`; keep the existing imports working
			// the same way saiku-ui does (kit.config.js).
			alias: { $lib: 'src/lib' }
		})
	],
	test: { include: ['tests/**/*.test.ts'], environment: 'node' }
});
