# Enigma

An example app on top of a Saiku semantic model: ownership graphs, cases and questions. It talks to Saiku as
one user, so everyone who can use it sees what that user sees and can spend that user's AI budget.

## Settings

| Variable | Meaning |
|---|---|
| `SAIKU_API`, `SAIKU_USER`, `SAIKU_PASS` | The Saiku server and the user to query it as. The default password `admin` is refused. |
| `ENIGMA_USER`, `ENIGMA_PASSWORD` | What users of this app log in with (HTTP basic; the user is `enigma` by default). Put TLS in front. |
| `ENIGMA_DEMO` | `true` starts without any of these passwords and lets **everyone** in. Only for a demo that nobody else can reach. |
| `DATABASE_URL` | Postgres for the cases. |

It does not start until `SAIKU_PASS` and `ENIGMA_PASSWORD` are set, or `ENIGMA_DEMO=true`.

## Develop

```sh
npm install
ENIGMA_DEMO=true npm run dev
npm test
npm run check
npm run build
```
