# saiku-showcase

Single-page playground that proves Saiku's three developer surfaces work end-to-end:

1. `<saiku-embed>` web component — table / matrix / chart renders against a live cube.
2. AI Query API — interactive form → `POST /rest/saiku/api/ai/query` → typed response.
3. GraphQL API — mini editor + result panel → `POST /rest/saiku/api/graphql` + SDL fetch.

All widgets hit [`demo.saiku.bi`](https://demo.saiku.bi) — the public FoodMart demo. Nothing is stubbed.

## Deploy

Pure static HTML + one inline script. No build step. Drop `index.html` anywhere that can serve static files:

- Behind Cloudflare Pages / Netlify / any static host.
- Alongside the Saiku launcher — the launcher's Jetty EE10 serves anything under `/saiku-home/plugins/showcase/` at `/plugins/showcase/`.
- In its own container: `docker run -v $(pwd):/usr/share/nginx/html:ro -p 8000:80 nginx`.

## Session

The page is the same file as `saiku-ui/static/showcase/index.html`; change both together. It talks to the server that it is served from. If that server says that it runs in demo mode (`GET /rest/saiku/info/capabilities`), the page logs in with the demo credentials; otherwise it uses the visitor's own session.

## Files

- `index.html` — the whole thing.
- `README.md` — this file.
