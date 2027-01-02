// Server-only: SvelteKit 3 removed $env/dynamic/private; adapter-node exposes the process env.
const env = process.env;

export const config = {
	benafideApi: env.BENAFIDE_API ?? 'http://lineage-prod:8000',
	saikuApi: env.SAIKU_API ?? 'http://localhost:8080',
	saikuUser: env.SAIKU_USER ?? 'admin',
	// The default is for demos; hooks.server.ts does not let the app start with it otherwise.
	saikuPass: env.SAIKU_PASS ?? 'admin'
};
