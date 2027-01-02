# Changelog

All notable changes to Saiku are documented here. This project follows
[Semantic Versioning](https://semver.org/).

## Unreleased

- **npm embed packages 3.21.1.** `@concepttocloud/saiku-embed` and `@concepttocloud/saiku-embed-react` were not
  published again with 4.14.0, because their version had not changed. 3.21.1 contains the fixes made since
  3.21.0, including the stricter check of image addresses (#2787). The embed files that the Saiku server
  delivers already contain them in 4.14.0.

## 4.14.0 — 2027-01-02

A security release. We recommend it to everyone. It includes Mondrian 4.8.1.37 and saiku-query 0.4.

### Upgrade notes (read before upgrading)

**Back up `saiku.home` first.** Share links, embed tokens, export credentials and datasource passwords are converted at the first start. An older version cannot read them afterwards.

**Logins and sessions**

- Everyone has to log in once after the upgrade, and again after a change to `users.properties`, the admin password or demo mode. Sessions end after 30 days.
- A login sent from another site is refused. A proxy should pass the `Host` header on.
- OAuth tokens for MCP need the scope `mcp:query`; change it with `saiku.oauth.requiredScope`.
- Enigma needs a login, or `ENIGMA_DEMO=true`.

**Schemas and datasources**

- Schema files must be in the schema folder or under a path in `saiku.schema.allowedRoots`.
- A schema that names classes or scripts, or has a DOCTYPE, is refused unless you allow it.
- Teradata, Ignite and Informix need an entry in `saiku.jdbc.allowedSchemes`.
- The SQL workbench is off for databases without an enforced read-only session, until an administrator turns it on.
- `ParamRef` returns an empty string for properties that are not listed in `mondrian.olap.readableParameters`.

**Share links, embedding and exports**

- Lists of links and tokens show an id instead of the token.
- Links from before 4.10 open only if the file has not been saved since.
- `ai` and `authoring` tokens with row filters are refused.
- Existing export jobs must be enabled once again, and after every change to their query.
- CSV exports write cells that look like formulas as text.

**Limits and errors**

- AI, MCP and Ossie calls have limits for each user.
- An outbound MCP tool whose description changes is off until you approve it again.
- Error answers give a reference to the server log. Mistakes in MDX are still named.

### Fixed

- **AI and Ossie:** roles, datasource access, PII rules and limits apply to every kind of query (saiku#2772 to saiku#2779).
- **Datasources and SQL:** stored passwords are encrypted, each set of roles has its own connection, and functions with side effects are refused (saiku#2780, saiku#2781, saiku#2799).
- **Sharing, repository and jobs:** a link or job runs only what was checked, and nothing is left behind for the next owner of a name (saiku#2783 to saiku#2786, saiku#2793).
- **Browser and exports:** unsafe addresses, styles, formulas and SVG content are refused or written as text (saiku#2787 to saiku#2789, saiku#2792).
- **Login, mail and sessions** (saiku#2782, saiku#2791, saiku#2794).
- **MCP, errors and caching** (saiku#2795 to saiku#2798).
- **Queries on busy servers:** the cell cache of Mondrian could be damaged when several queries wrote to it at the same moment. Queries then failed until a restart.
- **Schemas** (saiku#2800, saiku#2801), **ten smaller items** (saiku#2802) and **Enigma** (saiku#2790).
- **Build and release:** pinned tools, a signed demo image and no snapshot versions in a release (saiku#2803 to saiku#2807).

## 4.13.4 — 2027-01-01

This release makes Mondrian roles apply in the same way to every query. We recommend it to everyone who uses roles to limit what people see. It includes Mondrian 4.8.1.36.

### Upgrade notes (read before upgrading)

These apply only to users with a restricted Mondrian role. For everyone else, nothing changes.

- **Some numbers change.** Sets, distinct counts, `Filter` and `TopCount` now use only the members that the role shows.
- **Drill-through returns only the rows and columns that the role shows.** With the rollup policy `full`, which is the default, the rows can add up to less than the cell, because the cell still shows the full total.
- **Some queries can be slower.** With the rollup policies `partial` and `hidden`, Mondrian evaluates `Filter` and `TopCount` itself instead of in the database. Users with a `<PredicateGrant>` no longer use aggregate tables.

### Fixed

- **Names given as text**, in `StrToMember`, `StrToSet` and `StrToTuple`, follow the role as names in the query do.
- **Sets and distinct counts** are added up from the members that the role shows.
- **`Filter` and `TopCount`** compare the totals that the role shows.
- **Drill-through** follows the role, also for the columns in its `RETURN` clause.
- **Row security (`<PredicateGrant>`)** applies when aggregate tables are on.

## 4.13.3 — 2026-12-31

A bug-fix release for busy servers, where several people query, save or share at the same moment. We recommend it to everyone, and especially to servers where people share folders. It includes Mondrian 4.8.1.35.

### Upgrade notes (read before upgrading)

- **Some headings in the CSV export of a drill-through change.** They now match the headings in the drill-through window. Check anything that reads those files by column name (saiku#2753).
- **Making a share link, embed token or public embed needs an account in the admin user list.** Links made by someone who is only in `users.properties` or an external directory never opened. Saiku now refuses to make them and says why (saiku#2762).

### Fixed

**Queries**

- **Identical queries sent at the same moment** all succeed. Some failed when the query had a calculated measure (saiku#2745).
- **Queries no longer hang for up to 300 seconds** after a load was interrupted, for example by a short database outage (saiku#2747).
- **"Query required more than 12 iterations"** no longer appears when queries run beside a datasource reload (saiku#2755).
- **Drill-through headings** always name the column below them (saiku#2753).
- **MySQL:** Mondrian datasources get SQL with MySQL's own quoting, which MySQL accepts. Views that use MySQL's JSON operators still fail, and MariaDB isn't fixed yet (part of saiku#1886).
- **`TopCount` with a count of zero** returns nothing, where it could return every member.

**XMLA**

- **An XMLA query no longer closes the connection that other queries are using** (saiku#2746).
- **Requests in Tabular format work for users with a restricted role** (saiku#2754).

**Saving and sharing**

- **Files are replaced in one step.** Someone who reads a file during a save gets the old or the new version, never an empty or half-written one, and a failed save keeps the old version (saiku#2748).
- **Changes made at the same moment are all kept:** comments and dashboard versions (saiku#2749), preferences (saiku#2750), and folder permissions. A permission change that can't be stored now gives an error.
- **A datasource stays available while it's saved**, and two saves at once both succeed (saiku#2744, saiku#2756).

**Shared dashboards and embeds**

- **Shared dashboards** open for guests when a tile has auto-refresh, chart options or conditional formatting (saiku#2760).
- **Embed tokens** work with or without a leading slash in the path, and when they're made with a plain Basic login, so the quickstart's example works as written (saiku#2761).
- **Changes to share links and embed tokens** made at the same moment are all kept.

**Logins**

- **Logging out in one browser** leaves your other logins working (saiku#2751).

## 4.13.2 — 2026-12-31

A security release. We recommend it to everyone, and especially to servers where people share folders. There are no other changes and no upgrade steps.

### Security

- **The check that protects a folder's permissions now looks at the file a path leads to**, not only at how the path is written. It applies to reading, saving, deleting, moving and listing files, and to the permissions API. Affects 4.13.1 and earlier. Thanks to Ugur Celik ([@ucsurf](https://github.com/ucsurf)) for reporting it privately.

## 4.13.1 — 2026-12-30

Saiku now builds on Ossie 0.2.1, which fixes wrong or warehouse-dependent results in Ossie models. Only Ossie datasources are affected.

### Upgrade notes (read before upgrading)

- **Some last digits change.** Quotients of decimals are now computed exactly on every warehouse and rounded once, so a value that DuckDB cut to `1.555555` shows `1.555556`.
- **A cast to fewer decimal places now cuts instead of rounding, on every warehouse.** `CAST(276.1666 AS DECIMAL(10, 2))` in a model's SQL gives `276.16`, where 4.13.0 gave `276.17`. Use `ROUND(x, 2)` where you want rounding.
- **Some queries now fail with an error instead of returning a wrong value**: correlated sub-queries that can't be planned correctly, casts of text that isn't valid for the type, and values that don't fit their type. The message says what to change.
- **Times are read to the millisecond.** Grouping by a raw microsecond timestamp column is slower than before; grouping by day, month and so on isn't affected.
- **`(a, b) NOT IN (SELECT …)`** now gives the right answer when a column is empty (NULL). It compares every pair of rows, so it's slow between two large tables.

### Fixed

- **`ROUND(x, n)` of a floating-point column** works on Postgres, where it failed before, and rounds halves away from zero on every warehouse.
- **Correlated sub-queries** that could return wrong rows without an error now give the right answer or a clear error.
- **Fields named after a SQL keyword** work in `0.3.0.dev0` documents. A field on a column called `user` reads that column, not the database user.
- **H2 `UUID` columns** can be filtered.

## 4.13.0 — 2026-12-30

Saiku now builds on Ossie 0.2.0. It reads the new `0.3.0.dev0` Ossie documents, averages in Ossie models keep their decimals, and filters on text columns match exactly. We recommend this upgrade to everyone who uses Ossie models, because Ossie 0.2.0 also makes the handling of filter values safer on MySQL, MariaDB and other warehouses.

### Upgrade notes (read before upgrading)

- **Averages in Ossie models keep their decimals (saiku#2731).** With Ossie 0.2.0, `AVG` no longer cuts a result to the column's own scale, for models of every version. An average over whole numbers that showed `7` can now show `7.866667`, and one over a two-decimal column that showed `185.33` shows `185.333333`. The underlying data and sums don't change.
- **Postgres `NUMERIC` columns without a declared precision** give an error naming the column when an Ossie query reads them. Declare them `NUMERIC(p, s)`, or read them through a view that casts them.
- **Ossie filter values are checked against the column's type (saiku#2730).** A value that isn't a number is refused on a numeric field. On a text field, `007` now matches only `007`, not `7`.
- **Text filter values with a backslash** are refused with an error on warehouses Ossie has no dialect for, such as Snowflake, BigQuery and Redshift.

### Added

- **Ossie `0.3.0.dev0` documents** (saiku#2731). Saiku uses a field's portable `expression.sql` first and its declared `datatype` for filters and time fields. Existing documents keep working.
- **Saiku's display, role and PII settings work in both Ossie extension forms**, `custom_extensions` and `nonportable_extensions` (saiku#2728). Earlier versions ignore `nonportable_extensions`, so don't rely on roles written only there until every server runs 4.13.0.

### Fixed

- **Ossie filters on text columns** no longer treat number-shaped values as numbers (saiku#2730). That matched the wrong rows on MySQL and failed on Postgres, DuckDB and H2.
- **Ossie value search** treats `%`, `_` and `!` in a search term as ordinary characters (saiku#2731).

### Build and tests

- `saiku-bom` manages `commons-lang3` at 3.22.0, up from 3.20.0.

## 4.12.0 — 2026-12-29

A security release. Model-chosen outbound MCP tool calls now wait for the user to confirm them, Ossie row-level security holds across relationships, SCIM works over HTTP again, and several embed and MCP gaps from the November review are closed. Every fix ships with an acceptance spec.

### Upgrade notes (read before upgrading)

- **Model-chosen outbound MCP tool calls now wait for user confirmation (saiku#2585).** The 4.11.0 notes listed this change, but it didn't ship until this release. When the chained-ask loop's model picks an outbound tool, the ask response ends in a pending state naming the tool, server and arguments. The call is sent only after `POST /ai/ask/mcp/{pendingId}/approve`, and never after `/decline`.
  - Only the user who started the ask can approve or decline its pending call. Anyone else gets the same "unknown or expired" answer as for a missing id.
  - Pending calls expire after 15 minutes. Each user can have at most 10 waiting, and the whole server at most 100. A park over either limit is refused and the call is never sent.
  - To keep the old execute-immediately behaviour for a connector you trust, set `"preTrusted": true` on its server registration. It's off by default.
  - Every model-chosen call writes an `ai-audit.jsonl` entry with `modelChosen: true`, the server, the chain step and the approval outcome.
  - See `docs/MCP-OUTBOUND.md`.
- **Ossie row-level security now applies across relationships (saiku#2702).** A role window on a dataset now also filters queries that reach that dataset through a relationship. The filter is applied as a semi-join (`IN (SELECT …)`), so totals aren't inflated. If a restricted dataset can't be reached from the query's datasets, the query is refused with an access-denied error instead of running unfiltered. Restricted users may see fewer rows than before on shelves that cross a relationship. Unrestricted users' SQL is unchanged.

### Security

- **Ossie row-level security across relationships** (saiku#2702), described above.
- **Outbound MCP confirmation** (saiku#2585), described above.
- **Embed token checks no longer decode the path a second time** (saiku#2435), so `%2B` and similar sequences can't change which resource a token is checked against.
- **MCP `limit` handling** (saiku#2425): a `0` or negative `limit` on `run_query`/`preview_query` now uses the default of 100 rows instead of the 10,000 maximum, and a non-numeric `limit` is rejected as invalid. Sessions are capped per principal, so one caller can't evict everyone else's sessions.
- **Release builds stage GitHub Packages artifacts on trusted ground** (saiku#2492). PR content is now built without the packages credential.
- Documented why the `dompurify` override can't reach the copy vendored inside `monaco-editor` (saiku#2429).

### Fixed

- **SCIM 2.0 works over HTTP again** (saiku#2449). Every `/rest/scim/v2` call answered 401, even with a valid bearer token, because the SCIM filter ran before Spring Security's context filter, which then discarded the principal. SCIM responses accept both `application/scim+json` and `application/json`.
- **AI embeds work cross-origin** (saiku#2419). The `ai` embed ask endpoint now has an explicit guest rule and passes the CSRF check with its bearer token, so an operator following the cross-origin setup no longer gets a blank AI widget. The embed docs now say that `authoring` (creator) embeds are same-origin only, and the proxy recipe names exactly which paths to proxy.

### Build and tests

- The SQL integration tests (`*IT`) run in `mvn verify` through failsafe, with a floor on how many must run (saiku#2197).
- The packages staging script tries the snapshot-enabled registries first, so a cold Maven cache no longer fails with a 401 on `saiku-query` snapshots.
- The Chainguard coverage workflow signs in with GitHub OIDC instead of a 30-day pull token. A weekly workflow opens an issue before the release build's Java pull token expires.

## 4.11.1 — 2026-12-28

Re-ships 4.11.0. The 4.11.0 release published its npm embed packages and GitHub Packages jars, but its Docker image, GitHub release (JAR, dist zip, SBOMs, checksums) and docs changelog never published. The release job downloaded Chainguard's `chainctl` at "latest" while Chainguard's download servers were serving a binary that didn't match its checksum, and the job correctly refused it. **Use 4.11.1. Everything in the 4.11.0 notes below applies, including its upgrade notes.**

### Fixed

- **Release and Docker builds pin `chainctl` to 0.2.415** instead of downloading "latest", so a Chainguard mid-release can't break a release again.
- **Creator Mode's level, member-filter and add-level selects have explicit accessible names** (saiku#2663), so screen readers announce "Level 1" and not the selected value.

### Build and tests

- The Maven build installs Node 24.22.3, matching the UI CI lane, and CI fails if they drift apart (saiku#2652).
- New regression tests: Creator Mode widget interaction e2e (saiku#2663), guest tile queries omit session cookies (saiku#2653), and schema-canvas join auto-suggest (saiku#2666).
- `actions/setup-node` 7.2.0.

## 4.11.0 — 2026-12-28

A security and workbench release. It closes the remaining gaps from the November security review (SQL workbench datasource security, file-engine confinement, AI named-set injection, credential leaks in logs), makes the daily AI cost budget actually enforce, adds per-role feature toggles, and ships the Model IDE's branch preview. Every fix ships with an acceptance spec.

### Upgrade notes (read before upgrading)

- **The SQL workbench needs an explicit per-datasource grant for non-admins (saiku#2583).** Mondrian cube and member restrictions don't apply to raw SQL, so a `security.mapping` entry alone no longer admits a non-admin to the workbench on a `lookup` datasource. After upgrading, non-admin users lose workbench access to every existing `lookup` datasource. It drops out of their picker, and queries against it return `UNKNOWN_DATASOURCE`. To restore access, an administrator adds `security.sqlGrant=true` to the datasource's properties (Datasources admin view, advanced properties). Pair the grant with a read-only, restricted warehouse principal. Admins keep access to every datasource. See `docs/SQL-WORKBENCH-API.md`, "Lookup datasources and Mondrian role restrictions".
- **Correction (added after 4.12.0):** an earlier version of these notes listed confirmation for model-chosen outbound MCP tool calls (saiku#2585) here. It did not ship in 4.11.0 or 4.11.1. On 4.11.x, a tool the model chooses is still called without asking the user. It first ships in **4.12.0**; see the 4.12.0 upgrade notes.
- **The SQL workbench refuses `one2one`, `passthrough` and unrecognised `security.type` datasources (saiku#2532).** The workbench opens a raw JDBC connection, so it can't reproduce the role decision the OLAP path makes for these modes. They drop out of the workbench picker and return `UNKNOWN_DATASOURCE`. OLAP queries against them are unchanged.
- **DuckDB URLs can't override the confinement options (saiku#2320).** A datasource URL, property or `jdbc.`-forwarded key that sets `enable_external_access`, `allowed_directories`, `allowed_paths`, `allowed_configs` or `lock_configuration` to anything other than the confined default is refused when the datasource is validated. SQLite, Derby and HSQLDB file paths are confined the same way, and `http(s)` catalog URLs are refused. Check file-engine datasources after upgrading.
- **The daily AI cost budget now enforces (saiku#2529).** It used to be rebuilt on every request, so its per-user and per-instance ceilings never tripped. It is now one shared budget, and it also covers `/ai/explain`, `/ai/describe-query`, `/ai/ossie/ask` and `/ai/narrate-dashboard`. Heavy AI users may start hitting the configured daily limits, so review them.
- **The Admin › Schemas upload modal is gone (saiku#1428).** Edit schemas in the Model IDE instead. The Schemas list, Edit links and Delete stay.

### Security

- **SQL workbench datasource security matches the OLAP path (saiku#2532, saiku#2583).** The picker and the query path apply the same role decision, before a JDBC connection opens. Refusals look like an unknown datasource, never "exists but denied".
- **File-engine confinement gaps closed (saiku#2320).** `openConnection(String, Properties)`, used by the workbench, schema generator and M3→M4 converter, is now confined like the other overload. The DuckDB rewrite can no longer be skipped by URL text, Mondrian `Jdbc=` wrappers are rewritten with Mondrian's own parser, and H2 prefixes follow H2 2.x grammar.
- **AI query named sets are validated (saiku#2541 follow-up).** A `namedSets[].expression` can no longer close the set and inject its own calculated member. Comments, statement keywords and unbalanced delimiters are refused, every reference must resolve, and PII-annotated levels inside a named set are refused like the same level on rows.
- **Datasource credentials are redacted from connection-failure logs and admin API errors (saiku#2547).** On a pass-through datasource that was the signed-in user's plaintext password.
- **Supply chain:** CI fails any pull-request job that builds PR content while the package credential is readable (saiku#2459). The Chainguard base image is pulled with GitHub OIDC, with no stored token. The agent guard parses push refspecs and compound commands.
- **Dependency advisories:** es-toolkit 1.54.0 and postcss-selector-parser 7.2.1 in saiku-ui, and the MCP agent sample's Anthropic SDK 0.91.1.

### Added

- **Per-role feature toggles (saiku#2618).** A new Admin › Features tab can restrict Dashboards, Apps, Notebooks and the SQL workbench to chosen roles. Denials are enforced on the server (`403 FEATURE_DISABLED`), so a direct link doesn't get around them, and every change is audited. An untouched install behaves as before.
- **Model IDE branch preview and side-by-side diff (saiku#1428).** Before saving, the IDE shows new, removed and changed cubes and every saved query, dashboard and app the change would break. Compare shows the saved and edited copies side by side.
- **SQL workbench datasource info and table list (saiku#2599).** It shows the selected datasource's database, driver, catalog, schema and redacted JDBC URL, and lists its tables. Clicking a table inserts a `SELECT`.
- **Default measure in the Cube Designer (saiku#2302),** set on the `<Cube>` properties panel.

### Fixed

- **SQL syntax errors are reported as syntax errors (saiku#2598).** A typo like `select * from 'account'` now returns `SQL_SYNTAX_ERROR` with the line, column and a hint, not "Only read-only queries are allowed here". Real writes are still refused as before.
- **`<saiku-chart>`, `<saiku-embed>` and `<saiku-dashboard>` load again on Svelte 5.61 and later.**
- **Embedded plugin tiles no longer re-run their query in a loop (saiku#2665).**
- **Flaky Model IDE deep-link test fixed (saiku#2632).**

### Dependencies

Jetty 12.1.15, Jackson 2.23.0, Arrow 20.0.0, H2 2.5.252, Caffeine 3.3.1, Batik 1.20, xmlgraphics-commons 2.12, Rhino 1.9.2, Svelte 5.61, PostgreSQL JDBC 42.7.15 (tests), and a refreshed Wolfi base image.

## 4.10.0 — 2026-11-25

A security-hardening release with the fixes from the November security review, plus the Model IDE for Ossie YAML, a working upgrade banner, and the Cube Designer on OpenAI-compatible and Ollama providers. Every fix ships with an acceptance spec. The deployed demo was checked against the read-only ones before release.

### Upgrade notes (read before upgrading)

- **OAuth/MCP bearer tokens now require an audience (saiku#2543).** An issuer configured without `saiku.oauth.audience` is fail-closed: the resource server stays disabled and every bearer token gets `401`. Roles are granted only through explicit `saiku.oauth.roleMapping`.
- **`GET`/`POST /login` is gone (saiku#2523).** The only login is `POST /rest/saiku/session`, plus HTTP Basic. The login body is capped at 16 KiB by default, configurable up to 64 KiB (saiku#2535).
- **REST request bodies are size-capped (saiku#2535).** The default is 10 MiB per `/rest/*` body and 50 MiB on documented upload routes. A deployment that posts larger bodies must raise `saiku.http.maxBodyBytes` (see `docs/operator-hardening.md`).
- **SCIM groups grant roles only from an allow-list (saiku#2537).** A group whose name isn't a grantable role no longer grants it, including groups that existed before the upgrade.
- **Ossie datasources' `ossieYaml` must live in the model directories (saiku#2534).**
- **Outbound MCP servers must be `https` on public addresses (saiku#2542).** `http://` and private-network registrations are refused at save time and checked again before every send.
- **`/schema.graphql` and GraphQL introspection are admin-only (saiku#2550).**
- **Chart export rasters are bounded (saiku#2527).** Exports are capped at 2000×2000 px by default (`saiku.export.chart.*`). An unsized oversize export gets `400`, and a busy server answers `503`.

### Security

- **SQL workbench executes exactly what the read-only guard validated (saiku#2522).** Comment, JDBC-escape and `SHOW` shortcuts can no longer hide a second statement, and the workbench connection runs with escape processing off.
- **Ossie field-level `saiku.roles` can't be bypassed by naming the physical column (saiku#2526).** Every shelf identifier must resolve against the model. Unqualified filters use the declaring dataset's expression, and GraphQL `ossieModel`, export and ontology return the role-filtered model.
- **Result caches are keyed per caller on pass-through datasources (saiku#2538),** and fail closed when roles can't be resolved.
- **Share links, embed tokens and public grants are bound to the shared content (saiku#2536).** That includes saved queries referenced by tiles. A collaborator's edit, move or delete disables the link until the creator re-saves.
- **Share and embed token swaps no longer rewrite a session-backed security context (saiku#2520).**
- **Unauthenticated `401`s and failed logins create no session (saiku#2524),** and `GET /rest/saiku/session` no longer returns the servlet session id (saiku#2546).
- **The `acl.json` sidecar is reserved on every content door** and carries its entries across moves (saiku#2525).
- **`.sds` descriptor writes are gated on the resolved file name (saiku#2521).**
- **Deleting a datasource removes its descriptor, cache entry and live connection (saiku#2533).**
- **The AI schema cache key is normalised and bounded (saiku#2539),** and AI/MCP surface follow-ups landed (saiku#2542): MCP protocol-version clamping, outbound SSRF checks at send time, and catalogue gates.
- **CSV header cells get formula neutralisation (saiku#2544),** and the App Builder validates `app.id` before using it in a CSS selector (saiku#2545).
- **Twelve smaller review follow-ups (saiku#2550)** include the what-if level/member check, admin-only GraphQL introspection, per-dashboard sidecar keying, result-size caps in the workbench, and Sheets formula neutralisation.
- **CI and supply chain:** release publishing restores no Actions cache, and the docker push job restores none (saiku#2530). Auto-review applies only comments from real collaborators, with `.git` locked down (saiku#2531). Dependabot updates wait 7 days, and build-plugin and Actions bumps are never auto-merged (saiku#2548).

### Added

- **Model IDE edits Ossie semantic-model YAML (saiku#1428),** with completion scoped to the open datasource.
- **The upgrade banner works (saiku#2579).** The launcher's update check reaches the UI, the release-notes link points at this repo, and dismissal is per version.
- **The Cube Designer agent runs on `ai.provider=openai`/`ollama` (follow-up to saiku#904).**
- **A Sponsor link** in the top bar, the launcher banner and the README (saiku#2577). Turn it off with `SAIKU_SPONSOR_LINK=false`.

### Fixed

- **SQL workbench results scroll** instead of running off the page (saiku#2599, part).
- **TESTING.md** matches CI (saiku#2396), and test coverage for saiku-web and the launcher is above 70% (saiku#2496).

### Dependencies

avatica-server 1.29.0, fop 2.12, jacoco 0.8.16, spotless 3.11.0, setup-java 6.3.0, dependency-review-action 5.0.1.

### Details from the individual changes

#### Fixed

- **MCP tool calls are recorded in the AI audit log (saiku#2540).**
  Every `tools/call` now writes one `ai-audit.jsonl` entry carrying the user,
  tool name, target cube or Ossie model, policy decision and outcome —
  including `SAIKU_AI_POLICY` denials, which the MCP endpoint returns as 200
  tool errors the `/ai/` filter could never see. The three admin endpoints
  that invoke AI machinery in-process (`/saiku/admin/cube-designer/turn`,
  `/saiku/admin/ai-evals/run`, `/saiku/admin/ossie-generate`) are audited too,
  and REST AI entries now carry the cube (`/ai/query`, `/ai/schema/{cube}`,
  `/ai/members/search`, ...) or model (`/ai/ossie/query`,
  `/ai/ossie/schema/{connection}/{model}`, ...).

#### Security

- **Credentials redacted from connection error logs (saiku#2547, CWE-532).**
  When a Mondrian connection failed, the logged exception's message carried the
  full connect string — for a `security.type=passthrough` datasource that is
  the signed-in user's login name and **plaintext password**
  (`JdbcUser=`/`JdbcPassword=`), and for other datasources the stored warehouse
  password. Anyone who could read `saiku.log` (a log shipper,
  `GET /rest/saiku/admin/log/{logname}`) saw them. A new
  `ConnectStringRedactor` masks password-bearing connect-string fields and URL
  passwords with `***` — and is applied to the whole logged cause
  chain in the connection managers, to the admin datasource
  create/update/refresh error responses, and to the discover refresh logs.
  The log still names the datasource, the JDBC URL, the login name and the
  root cause; only the password values are masked.

- **REST request-body size caps and storage caps (saiku#2535).** A new servlet-level
  `RestBodySizeFilter` caps every `/rest/*` request body and answers `413` — a
  declared-oversized body is refused before a single byte is read, and chunked
  bodies are counted as they stream, so Jersey endpoints (including the
  pre-authentication login) no longer read and parse arbitrary bodies before
  answering. Defaults: 10 MiB for every REST body, 16 KiB for `/rest/saiku/session`,
  50 MiB for the documented upload routes (zip upload, image upload, Ossie import,
  quickstart upload, admin model diff, email self-send, SVG chart export) — all
  tunable via `saiku.http.*` / `SAIKU_HTTP_*` (see `docs/operator-hardening.md`).
  Stored objects are now capped too: repository objects (`saiku.repo.maxObjectBytes`,
  10 MiB), dashboard history entries (`saiku.history.maxEntryBytes`, 4 MiB — an
  oversized version is skipped, the save still succeeds), comment bodies
  (`saiku.comments.maxBodyBytes`, 8 KiB) and live comments per dashboard
  (`saiku.comments.maxCount`, 500) — oversized saves answer `413`, oversized or
  over-count comments are refused.
- **HTML export hardening (saiku#2528, follow-up to #2199/#2430).** The HTML
  export renderer escaped cell values but concatenated cell *properties* into
  attributes raw. Those properties are query-author-chosen (they come from
  `FORMAT_STRING`), and the export link (`GET
  /rest/saiku/{user}/export/saiku/html?file=`) renders on the Saiku origin for
  whoever opens it — so an injected property could add elements, event
  handlers, a credential form posting off-origin, or an image request leaking
  the victim's data. Every cell property is now HTML-escaped before
  concatenation, and the `link` and `image` properties are honoured only for
  absolute `http(s)` URLs (anything else is dropped). The default non-SPA CSP
  gains `default-src 'none'`, `img-src 'self' data:`, `style-src 'unsafe-inline'`
  and `form-action 'self'`, so an injected element cannot load from or post to
  an external host. Exported tables that relied on non-`http(s)` image/link
  properties, or on external image hosts, need the operator to allow those
  sources explicitly.

#### Fixed

- **The generated Spring `/login` endpoint is gone (saiku#2523).** The main
  security chain no longer declares `auto-config`, which silently registered
  Spring's form login: a `GET`/`POST /login` second login path outside the
  rate limiter, CSRF and the demo email gate (a locked-out account could still
  sign in there, and the `302` destination was an unlimited password oracle).
  The one login is `POST /rest/saiku/session`, plus HTTP Basic for stateless
  clients and XMLA; `GET`/`POST /login` is now answered by the terminal
  catch-all (`401`, fail-closed, no session).
- **Login failures count once (saiku#2523).** A wrong password at
  `POST /rest/saiku/session` was recorded twice — once by the resource and once
  by `SpringSecurityAuditListener` from the same authentication-failure event —
  so the lockout tripped after three wrong passwords instead of the documented
  five. `SessionResource` now marks its requests and is the single recorder for
  that path; the listener keeps recording the HTTP-Basic / filter-chain path.

## 4.9.1 — 2026-11-23

Re-cut of 4.9.0 with the same code, plus a release-pipeline fix. The v4.9.0
tag's release run published the Docker image (`ghcr.io/spiculedata/saiku:4.9.0`)
and the npm embed packages (3.21.0), but it failed before creating the GitHub
release and the GitHub Packages module jars. Use 4.9.1 for the JAR, the dist zip,
the SBOMs and provenance; the 4.9.0 notes below apply to it.

### Fixed

- **Release pipeline:** `deploy-packages` no longer builds `saiku-webapp`
  without the UI bundle, and `design-system.yml` passes its tarball to
  `npm publish` as a path rather than GitHub shorthand (#2515).

## 4.9.0 — 2026-11-23

Also published: `@concepttocloud/saiku-embed` and `@concepttocloud/saiku-embed-react`
3.21.0, and `@concepttocloud/saiku-design-system` 2.3.0.

### Changed

- **CSP follow-ups (saiku#2430, after #1917).** (1) The SPA shell's policy is
  baked into `index.html` as a `<meta>` at build time, so `saiku.security.csp`
  can tighten it but never relax it. Deployments that relied on `http:` image
  tiles (`img-src` allows only `'self' data: blob: https:`) or CDN fonts / remote
  stylesheets in `brand.css` (`font-src 'self' data:`, `style-src 'self'
  'unsafe-inline'`) will see them blocked: serve tiles over `https:` and
  self-host the fonts under `<saiku.home>/branding/`, or rebuild the UI with the
  extra sources added to `csp.directives` in `saiku-ui/kit.config.js`. There is
  no runtime switch. (2) `form-action 'self'` is added to that policy. (3) There
  is no longer a default `Content-Security-Policy-Report-Only` header: it
  reported the shell's inline bootstrap on every page load (it still honours
  `saiku.security.cspReportOnly` when set). (4) Responses outside `/ui/**` and
  the hash-pinned demo pages now carry an enforced
  `script-src 'self'; object-src 'none'; base-uri 'self'` header by default;
  `saiku.security.csp` overrides it. New live e2e `csp-launcher.live.spec.ts`
  covers the launcher-served `/ui/` and a deep link.
- **The Docker image is now built on a Chainguard JRE with no shell**
  (saiku#2462, `cgr.dev/concepttocloud.com/jre:openjdk-21`, digest-pinned;
  grype findings on the same jar: 311 before, 30 after). What changes for
  operators: `docker/saiku-entrypoint` is gone, so `JAVA_OPTS` only carries
  `-D` properties (JVM flags such as `-Xmx` are reported and ignored: use
  `JDK_JAVA_OPTIONS`, or `JAVA_TOOL_OPTIONS` to replace the image defaults);
  the OTel agent is attached by `JDK_JAVA_OPTIONS=-javaagent:/opt/saiku/otel/opentelemetry-javaagent.jar`
  rather than automatically from `OTEL_EXPORTER_OTLP_ENDPOINT`; the image has no
  shell or `chown`, so fix a root-owned volume with
  `docker run --rm -v <vol>:/h --user 0 cgr.dev/chainguard/wolfi-base chown -R 10001:10001 /h`;
  `docker run <image> <cmd>` passes `<cmd>` to the launcher (`--entrypoint` for
  anything else). The pre-boot saiku-home checks now live in the launcher's
  `serve` command (same `FATAL:` refusal) and `HEALTHCHECK` uses a new
  `healthcheck` subcommand. uid/gid 10001, `SAIKU_HOME` and the JVM defaults
  are unchanged. The `-XX:-UseBASE64Intrinsics` workaround for CVE-2026-114938
  is dropped from the image because the base JDK (21.0.13.1) includes the fix
  (the dist scripts keep it). Building the image needs a Chainguard pull token
  (`docs/docker-chainguard-evaluation.md`).

- **Upgrade note: an H2 user row now decides admin status** (saiku#2345,
  saiku#2432). For an account that exists in both `users.properties` and the
  admin console's H2 store, the H2 row wins: a row without `ROLE_ADMIN` means
  no admin, even if `users.properties` grants it, and a disabled row is refused.
  Before upgrading, check that your admins have `ROLE_ADMIN` in their H2 row;
  the audit query and recovery SQL are in the "Upgrading" section of
  `docs/operator-hardening.md`.

### Known issues

- **MySQL / MariaDB on the Calcite SQL path** (saiku#1886, reported against
  `pentaho:mondrian:4.8.1.33`/`.34` on MySQL 8.3). Two independent causes,
  **both in the `spiculedata/mondrian-saiku` fork** — Saiku only consumes the
  published `pentaho:mondrian` artifact, so a fix needs a new fork build and a
  `saiku-bom` version bump here:

  1. a `<View>` whose SQL uses MySQL's JSON operators (`->>`, `->`) fails to
     parse on the Calcite path with `ParseException: Encountered "->"`, even
     with `dialect="generic"` on a statement MySQL itself will execute;
  2. `CalciteDialectMap.forceQuoting()` rebuilds a bare ANSI `SqlDialect` and
     drops the auto-detected product dialect, so generated SQL carries `"`
     quoting (and ANSI `ORDER BY … NULLS LAST`) that MySQL rejects with a
     bare `SQLSyntaxErrorException`.

  Workarounds: `-Dmondrian.calcite.strict=false` (global and blunt) or
  `-Dmondrian.backend=legacy` (per-process).

  The documentation previously listed MySQL/MariaDB, Oracle and MSSQL as
  natively mapped dialects. They are not — only a Tier-1 subset in
  `CalciteDialectMap` is; the rest go through `forceQuoting()` and lose their
  product dialect. `docs/mondrian-fork.md` and `AGENTS.md` now document the
  tiers and the defect.

### Added

- **MDX workbench, phase 1+2 (saiku#1106).** A new `/ui/workbench` route
  promotes the toolbar's MDXModal to a full page: Monaco-backed MDX editor,
  a cube selector, and a read-only result grid, so raw MDX isn't trapped
  behind a modal anymore. `mdx-lang.ts` now also wires a
  cube-grounded completion provider — typing `[Measures].` or `[<Dimension>].`
  suggests that cube's live measures / dimensions / hierarchies / levels,
  sourced from the same schema cache the sidebar uses. The completion
  context is shared with the existing MDXModal, so autocomplete works there
  too. Query history (last 20 runs, per-user, local) and save-as-query
  (writing into the same repository canvas queries use) round out the page.
  Member-value completion and a Playwright e2e spec are tracked as
  follow-ups on the issue.

- **SCIM 2.0 provisioning endpoint for enterprise IdPs** (saiku#1438). Saiku now
  speaks the SCIM 2.0 core profile (RFC 7643 schema, RFC 7644 protocol) at
  `/rest/scim/v2`, so Okta, Microsoft Entra ID or OneLogin can own the user
  lifecycle end to end — create, update, deactivate, reactivate, delete (a soft
  `active=false`), and group membership — without anyone touching the admin
  console. `GET/POST/PUT/PATCH/DELETE` on `/Users` and `/Groups`, plus the
  `ServiceProviderConfig` / `ResourceTypes` / `Schemas` discovery pass both
  connectors validate before their first create.

  SCIM is kept **isolated** from the Saiku session/Basic surface: it runs on its
  own Spring Security chain, authenticates only `Authorization: Bearer <token>`,
  and the principal it establishes carries a single authority no other URL rule
  grants. Tokens are minted per connector at
  `POST /rest/saiku/admin/scim/tokens` (admin-only) and stored under
  `${saiku.home}/scim-tokens/` as a SHA-256 of the secret — the plaintext is
  shown once and is never persisted, so a leaked home directory yields no usable
  credential. Revocation takes effect on the connector's next request; SCIM calls
  are stateless and mint no HTTP session. Each token is rate limited to 100
  requests/minute (`saiku.scim.rate-limit.per-minute`) and every call is
  audit-logged with its token label, IdP and operation.

  Mapping: `userName` ⇄ `USERS.USERNAME` (canonicalised, so the IdP's casing
  can't split one person across two ACL identities), `emails[primary]` ⇄
  `USERS.EMAIL`, `active` ⇄ `USERS.ENABLED`, `name.*`/`displayName` ⇄ new
  nullable `GIVEN_NAME`/`FAMILY_NAME`/`DISPLAY_NAME` columns (added by an
  idempotent `ALTER` at boot), and a group's `displayName` is the role granted to
  its members. `externalId` and `enterprise:2.0:User` are accepted and dropped —
  Saiku has no column for them, and refusing a filter on one is more honest than
  a silent wrong answer. See
  [`docs/SCIM-PROVISIONING.md`](docs/SCIM-PROVISIONING.md) for the connector
  walkthrough, the mapping limits and troubleshooting.

- **`POST /ai/describe-query` — AI-suggested tile titles and descriptions**
  (Tier-1, schema-only; saiku#909). Given a query's structure — selected
  measures, row/column axes, slicer — but no data values, suggests a short
  title and one-line description for the dashboard tile it will render as.
  Gated at the `schema-only` policy tier (the least-trusted, default tier);
  respects saiku#902 PII annotations by redacting member captions on any
  PII-flagged level before they reach the prompt. 503s with a clear message
  when no LLM upstream is configured.

- **"Explain this number" — right-click any cell, get the story (saiku#1118).**
  New `POST /saiku/api/ai/explain` takes `{queryName, position:{row,column}}` and
  answers from the cellset already cached for that session query, so opening the
  panel never re-runs the user's query. It returns the cell's value and caption
  path, the parent MDX, a **cell MDX** (the single-cell query that actually
  computes this number) and, best-effort, the SQL the planner emitted for it,
  plus structured **drivers** (share of column total, share of row total, rank in
  column, change vs the previous sibling column, largest in row) and a
  **narrative**. The narrative is written by the configured LLM provider when one
  is configured — reached through the same ask service, egress policy and audit
  trail as `/ai/ask`, and grounded on the computed drivers rather than the raw
  cellset — and falls back to a deterministic summary built from those drivers
  when no provider is set or the provider degrades; `narrativeSource` always says
  which. Missing pieces (no SQL captured, no provider) are reported as absent
  fields with a `notes` line, never as plausible-looking placeholders. In the
  workspace, right-clicking a grid cell or a chart data point opens a docked side
  panel: the number, the story, the drivers, and the MDX/SQL one click away.
  Documented in [`docs/AI-QUERY-API.md`](./docs/AI-QUERY-API.md).

- **`ai.provider=ollama` — local/self-hosted model support for the AI ask layer
  and schema-generation enrichment.** Both now accept `ollama` as a first-class
  provider value alongside `anthropic`/`openai`: it talks to a local Ollama
  instance's OpenAI-compatible endpoint (`http://localhost:11434/v1/chat/completions`
  by default) and needs **no API key**, unlike `openai`/`azure-openai` — Ollama
  doesn't check one. For PII-strict deployments this means the model never
  leaves the operator's own trust boundary; the only operator-visible
  difference from a hosted provider is the URL. Schema-generation enrichment
  (`saiku.schemagen.llm.provider`) also gained plain `openai` support as part
  of this, previously Anthropic-only. New `GET /saiku/info/diagnostics`
  reports each stack's configured provider/model/endpoint plus a live
  reachability probe — never the API key — so an operator can confirm the
  wiring without running a query. (saiku#904)
- **Creator Mode: `<saiku-embed kind="creator">` — customer-authored
  dashboards in an OEM/ISV embed (saiku#1435).** The embed suite shipped
  read-only kinds: a token pins a saved query, dashboard, app or cube, and the
  visitor looks. There was no "let the visitor build their own against a pinned
  cube" mode — the objection that loses self-serve-analytics deals. A new
  `resourceKind: "authoring"` token pins **one cube and one `tenantId`**;
  `<saiku-embed kind="creator" cube="connection/catalog/schema/cube">` renders a
  stripped workbench (rows picker, measures picker, table/bar/line/pie, Save
  query, Save dashboard, "your saved items") inside the shadow DOM.
  - Writes are confined to `/rest/saiku/api/embed/authoring/**` and require a
    second role, `ROLE_EMBED_AUTHOR`, that a read token never carries. The target
    path is always re-derived from the token's tenant; no endpoint there accepts
    a caller-supplied path, and object names are reduced to a single safe
    segment. Public grants for authoring are refused — an anonymous write scope
    has no tenant to attribute it to.
  - Creator queries are `QUERYMODEL`-only. Raw MDX (on the query, an axis, a
    hierarchy or a level), filters, sort expressions, calculated members, named
    sets and query parameters are refused, and every hierarchy / level / member /
    measure is checked against a frozen catalogue of the pinned cube before the
    MDX is generated server-side. A member on a level the catalogue could not
    enumerate is refused rather than guessed.
  - Queries and saves run under the token owner's identity and roles (the same
    `sessionService.runAs` delegation the read surface uses), so the tenant's
    RLS still applies and the saved objects live in the owner's home, where they
    open in the full Saiku workbench.
  - Embed JWTs work too: `saiku.resourceKind: "authoring"` +
    `saiku.tenantId`, same `SAIKU_EMBED_JWT_SECRET`. A token with no usable
    tenant claim is refused with the same opaque 401 as a bad signature.
  - Docs: [`docs/embed/creator-mode.md`](docs/embed/creator-mode.md).
  - Known gap, called out in the docs: a saved dashboard is a single saved query
    plus a chart type — no drag-and-drop grid yet.
- **True per-token LLM streaming behind the existing SSE ask endpoints**
  (saiku#1484). `/ai/ask/stream` and `/ai/spaces/{id}/ask/stream` used to
  *replay* a finished response as word-sized deltas, so a client rendered
  progressively while the first token was still seconds away. The provider
  call is now a real stream: Anthropic's `input_json_delta` events and
  OpenAI's `tool_calls[].function.arguments` fragments are decoded on the fly,
  and each piece of the model's prose is forwarded as a `chunk` event as it is
  written. The wire shape is unchanged — `model`, then `intent` (as soon as
  the model commits to a tool), then `chunk`s, then `final` — so no client
  change is needed, and a provider with no streaming transport (or an
  OpenAI-compatible gateway that answers a streaming request with a buffered
  body) still produces exactly the old event sequence. A `QUERY` or dashboard
  payload streams no `chunk` events: half a JSON query is not something a user
  should watch being typed.

### Fixed

- **XMLA: Excel / MSOLAP could not connect at all after the #1905 auth gate.**
  `/xmla` was moved behind a dedicated stateless secured chain, which is the
  right call, but it inherited the SPA's `HttpStatusEntryPoint(401)` entry
  point — the one added in #878 so the browser would not pop a native auth
  dialog over the SPA's routine XHR 401s. That entry point emits **no**
  `WWW-Authenticate` header, and challenge-driven clients only ever send
  credentials *in response to* a challenge: Excel/MSOLAP over WinHTTP (the
  endpoint's `web.xml` mapping literally ships `Source=Excel`) sends an
  anonymous request, waits for `401 WWW-Authenticate: Basic`, then retries with
  credentials. With the header suppressed they never got past step one.
  Pre-emptive-Basic clients (olap4j with credentials in the connect string,
  `curl -u`, most Python/Java XMLA libraries) were unaffected, which is why the
  breakage was invisible to them. `/xmla/**` now uses its own
  `BasicAuthenticationEntryPoint` (`realm="Saiku XMLA"`) so challenge-driven
  clients can negotiate, while the SPA chain keeps its bare-401 entry point —
  the two chains pick per surface, because sharing one entry point would
  either resurrect the browser dialog or strip the challenge back off XMLA.
  Auth policy is unchanged: still `isFullyAuthenticated()`, still CSRF-off,
  still the shared per-IP login rate limiter, still stateless. Only the 401's
  headers differ. (saiku#1950)

### Security

- **Interim mitigation for CVE-2026-114938 (HotSpot x86-64 Base64 decode
  intrinsic).** The Docker image (its `JAVA_TOOL_OPTIONS` and the entrypoint's
  built-in JVM options) and the dist zip's `run.sh` / `run.bat` now pass
  `-XX:-UseBASE64Intrinsics`, which keeps the affected intrinsic out of the
  JVM. The bundled base image still ships Temurin 21.0.12.1; the flag can come
  out of the image once its base carries Temurin 21.0.13.1 or later.
  `dist/README.md` now states a security baseline alongside "Java 21 or
  newer": HotSpot 21.0.13.1+, 25.0.5.1+ or 27.0.1.1+, with end-of-life
  releases (22, 23, 24, 26) called out as unpatched.

- **A CycloneDX SBOM now covers the npm/UI half of what we ship (saiku#2000).**
  The release SBOM added for saiku#1990 is the `cyclonedx-maven-plugin`
  aggregate — **Java/Maven only**. The SvelteKit bundle that `saiku-webapp`
  overlays into the war (monaco, ECharts, apache-arrow, …) and the shared
  `@concepttocloud/saiku-design-system` workspace were in no SBOM at all, and
  neither Maven nor BuildKit's image SBOM can catalogue a minified JS bundle —
  so "does this release contain a vulnerable version of X?" was unanswerable
  for that entire tree. `@cyclonedx/cyclonedx-npm` now emits a CycloneDX 1.6
  JSON document as the last step of `saiku-ui`'s `npm run build`
  (`npm run sbom`), which the `saiku-webapp` frontend plugin already drives
  during `mvn verify`; `release.yml` stages it as a second asset,
  `saiku-ui-sbom-<version>.cdx.json`, alongside the Java one, and it is attested
  (SLSA/Sigstore) and listed in `SHA256SUMS` like every other asset. Dev-only
  deps are omitted, mirroring the Maven SBOM's test-scope exclusion. See
  [docs/releasing.md](docs/releasing.md#sbom-generation).

- **Per-endpoint rate limiters are no longer silently disabled by request-scoped
  instance state (CWE-837 / CWE-307, saiku#1913).** `AiRateLimiter` kept its
  fixed-window buckets in an *instance* field, but every consumer held one as
  `new AiRateLimiter(...)` inside a `scope="request"` resource — a fresh, EMPTY
  bucket map per HTTP request, so `tryAcquire` always saw count = 1 and returned
  true. The caps on the public one-click unsubscribe / consent-confirm
  endpoints, admin mail send / invite / test-send, self-send email, job run-now,
  and the two AI ask endpoints never tripped. `AiRateLimiter.shared(name)`
  (plus `sharedFromProperty(name, prop, default)`) now keys the bucket store by
  name, and `saiku-beans.xml` declares those as singleton beans
  (`mailUnsubscribeRateLimiter`, `mailConsentRateLimiter`,
  `mailConsentAddressRateLimiter`, `mailTestSendRateLimiter`,
  `mailInviteRateLimiter`, `mailSendRateLimiter`, `mailEmailRateLimiter`,
  `aiQueryAskRateLimiter`, `aiOssieAskRateLimiter`, `jobRunNowRateLimiter`)
  injected into the request-scoped resources, so one request's spend counts
  against the next. The bare constructors keep private per-instance storage
  (what unit tests want), and the shared store is bounded at 50,000 distinct
  keys per limiter so an attacker-shaped key space (client IP) can't grow it
  without limit. No configuration change is required; the existing
  `saiku.*.ratelimit.maxPerMinute` properties still tune each endpoint, and
  `AiRateLimiterWiringTest` fails if a limiter is ever left unwired.

- **`sql-serve` no longer exposes an unauthenticated SQL proxy on every interface**
  (CWE-306 / CWE-1327, saiku#1910). The Avatica and Postgres-wire endpoints now
  bind to `127.0.0.1` by default; a new `--bind` option moves them, and a
  non-loopback bind is refused unless `--auth-user` plus a password
  (`--auth-password-file` or `SAIKU_SQL_AUTH_PASSWORD`) is set. With it, Avatica
  requires HTTP basic auth and PG-wire requires SCRAM-SHA-256.
  `--allow-unauthenticated-remote` overrides the refusal for isolated networks
  and prints a warning banner. The warehouse password can now come from
  `--jdbc-password-file` or `SAIKU_SQL_JDBC_PASSWORD`; `--jdbc-password` still
  works but warns, because it is visible in the process list. Neither endpoint
  speaks TLS, so put a TLS-terminating proxy in front of a network-facing one.

  **Upgrade action:** clients that reached `sql-serve` from another host stop
  connecting. Add `--bind 0.0.0.0 --auth-user <name>` with a password file, and
  give clients those credentials (`authentication=BASIC;avatica_user=…;avatica_password=…`
  for Avatica, the normal user/password for Postgres clients).

- **The default-credential boot gate now checks the password, not the hash**
  (CWE-1392 / CWE-521, saiku#1915). `enforceDefaultCredentialPolicy` compared
  the stored bcrypt **string** against the two shipped defaults, so any
  password supplied through `SAIKU_ADMIN_PASSWORD` sailed past the gate: bcrypt
  salts are random, so `SAIKU_ADMIN_PASSWORD=admin` produced a new hash,
  `isDefaultAdminValue` returned false, the boot proceeded with `admin`/`admin`
  and the post-boot warning was silenced — defeating the control with the exact
  credential it claims to block. A re-encoded `admin` hash (in the WAR or in an
  external `users.properties`) is now recognised as the default, and a supplied
  password must additionally clear a strength policy: **≥ 12 characters**, not
  a well-known weak password (`admin`, `password`, `changeme`, `12345678`, …)
  and not equal to the username. The hash-side denylist is matched with bcrypt
  `matches` against an operators-supplied `users.properties`, where length
  cannot be asserted. New `SAIKU_ADMIN_PASSWORD_FILE` reads the password from a
  secret-manager mount (trailing newline stripped). Escape hatches, unchanged in
  spirit: `SAIKU_ALLOW_WEAK_ADMIN_PASSWORD=true`, plus the existing
  `SAIKU_ALLOW_DEFAULT_ADMIN=true` / `SAIKU_DEMO=true` (so the local IT harness
  and demo installs are unaffected). Refused boots print the same `FATAL:` fix-it
  block and exit non-zero.

- **Bare saved-query embeds scope guest slicer overrides to the saved
  query's own FILTER axis (CWE-863, presentation scope, saiku#1946).** A
  `kind=query` embed (`POST /saiku/api/embed/query/{path}`) has no filter
  panel and no filter tiles, so — unlike the dashboard / app tile paths fixed
  by saiku#1911 — nothing stopped a guest from re-pointing an arbitrary
  non-forced hierarchy at arbitrary members, or adding a deeper level beside an
  authored rows level, surfacing finer-grain rows than the author published
  (e.g. individual customer names under an authored country roll-up). Forced
  RLS filters were still enforced, so this was a presentation-scope
  over-exposure bounded by the owner's `runAs` scope, not an RLS bypass — but
  it bit hardest for public grants and pre-#1104 opaque tokens, which carry no
  forced filters at all. Guest overrides are now reduced by
  `SavedQueryFilterScope` to hierarchies the saved query already carries on its
  FILTER axis, at an authored level, with the client members intersected with
  the authored members. Anything else (unknown axis, different level, a
  non-`in` operator, an entirely out-of-scope selection) is dropped, so the
  query runs as authored rather than failing open; an MDX-mode, unreadable, or
  unparseable saved query authorises no overrides at all.
- **The SPA ships a default CSP and `frame-ancestors` (CWE-693 / CWE-1021,
  saiku#1917).** `SecurityHeadersFilter` emitted *no* framing headers unless
  `-Dsaiku.security.frameAncestors` was set, and a full CSP only under
  `-Dsaiku.security.csp` — so out of the box `/ui/**` (a `security="none"`
  Spring chain, which is why Spring's own `X-Frame-Options: DENY` never reached
  the SPA HTML) was frameable by any origin and script execution was
  unconstrained. Defaults are now:
  - `Content-Security-Policy: frame-ancestors 'self'` + `X-Frame-Options: SAMEORIGIN`
    on every response, closing the clickjacking path to delete / share-link
    creation / admin toggles.
  - `Content-Security-Policy-Report-Only` carrying the documented policy
    (`default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline';
    img-src 'self' data: blob: https:; font-src 'self' data:; worker-src 'self'
    blob:; connect-src 'self'; object-src 'none'; base-uri 'self'; frame-ancestors
    'self'`). Report-only, so nothing breaks while a deployment validates it in
    a browser; `script-src 'self'` is the directive that neutralises the
    inline-handler payloads from the XSS findings once enforced.
  - An operator-supplied `saiku.security.csp` that omits `frame-ancestors` now
    gets the directive appended, so a hand-written policy can't silently
    re-open the clickjacking hole.

  **Upgrade action — iframe embedders.** If you frame `/ui/?embed=1` from a
  foreign origin, widen the allow-list:
  `-Dsaiku.security.frameAncestors="'self' https://wiki.example.com"`.
  `X-Frame-Options` is then omitted (it cannot express a list) and the CSP
  `frame-ancestors` directive carries the list. `-Dsaiku.security.frameAncestors=off`
  restores the old, fully framable behaviour. The web-component embed
  (`docs/embed/quickstart.md`) is unaffected. To enforce the CSP instead of
  reporting it, set `-Dsaiku.security.csp` to the policy above; to silence the
  report-only header, set `-Dsaiku.security.cspReportOnly=off`.

- **Hive/Hadoop are no longer bundled; the Hive JDBC driver is an opt-in
  `plugins/` drop-in** (CWE-1104 / CWE-1395, saiku#1916). `hive-cli`,
  `hive-jdbc` and `hadoop-common` pulled ~150 Hadoop/Hive/YARN/ZooKeeper server
  jars into the WAR purely so `jdbc:hive2://` URLs would load — among them
  ZooKeeper 3.4.6, a full Jetty 9.4 stack, YARN ResourceManager and LLAP
  classes, a test jar, gson 2.2.4, avro 1.7.7, jackson-mapper-asl 1.9.13 and
  jsch 0.1.55. The WAR also carried `log4j-1.2.x` next to the `log4j-1.2-api`
  bridge (both define `org.apache.log4j`, so which class loaded depended on jar
  order) plus extra slf4j bindings; `log4j:log4j` is now excluded from
  `olap4j-xmlaserver` as well, which only needs `Logger` from the bridge. A
  `maven-enforcer` `bannedDependencies` rule in the root pom fails the build if
  any of it comes back.

  **Upgrade action — Hive / Spark Thrift users.** Copy the standalone Hive
  JDBC driver (`hive-jdbc-<version>-standalone.jar`) into
  `saiku-home/plugins/` and restart; see *Adding a Hive / Spark Thrift
  datasource* in `dist/README.md`. **SQL Server users**: the old
  `mssql-jdbc` 6.2.1 driver was only on the classpath as a side effect of the
  Hive tree, so drop a current `mssql-jdbc` jar into `plugins/` too.

- **Docker image now runs as a non-root user** (`saiku`, uid/gid `10001:10001`;
  CWE-250, saiku#1989). Previously the JVM ran as uid 0 with write access to the
  mounted `saiku-home` volume — which holds `conf/secret.key` (the AES key that
  decrypts every stored datasource password), `users.properties`, and the
  auto-loaded `plugins/` directory. This is the defense-in-depth layer under the
  authenticated-user RCE chain closed in 4.8.0. The base image is now
  digest-pinned, a `HEALTHCHECK` hits the anonymous `/rest/saiku/info` endpoint,
  and the JVM runs with `-XX:+ExitOnOutOfMemoryError -XX:MaxRAMPercentage=75`.

  **Upgrade action — any pre-existing `saiku-home` (named volume OR bind mount).**
  Docker only seeds image ownership into a *fresh, empty* volume. A `saiku-home`
  written by an older root container — whether a named/anonymous volume or a
  bind-mounted host directory — stays root-owned, and the non-root container can
  no longer read `conf/secret.key` or write the home. Re-own it to `10001:10001`
  **once** before starting the upgraded image:

  ```sh
  # Bind-mounted host directory:
  sudo chown -R 10001:10001 /path/to/your/saiku-home

  # Named Docker volume (run once, as root, using the image itself):
  docker run --rm -v saiku-home:/app/saiku-home --user 0 \
    --entrypoint chown ghcr.io/spiculedata/saiku:<version> \
    -R 10001:10001 /app/saiku-home
  ```

  For the demo box (`demo.saiku.bi`, bind mount `/opt/saiku/home`) this is
  `sudo chown -R 10001:10001 /opt/saiku/home`.

  Skipping this no longer fails silently: the entrypoint runs a pre-flight and
  **refuses to start with a `FATAL:` message** (naming the exact `chown`) if the
  home is unwritable or `secret.key` is unreadable — so you can't accidentally
  rotate the AES key and orphan stored datasource passwords. A genuinely fresh,
  empty home still boots normally.

  **Kubernetes:** PVCs don't inherit image ownership either — set
  `securityContext: { runAsUser: 10001, runAsGroup: 10001, fsGroup: 10001 }` on
  the pod so the mounted volume is group-owned by the runtime user.

- **AI dashboard narrative summary — `POST /ai/narrate-dashboard`** (Tier-2,
  aggregated; saiku#910). A 2-4 sentence plain-English summary of a
  dashboard's current state. Requires `ai.policy=aggregated` or `full`. The
  server re-executes each posted tile's query itself, applies k-anonymity
  small-cell suppression (saiku#905) and redacts PII-tagged member captions
  (saiku#902) before the digest reaches the LLM. An empty/all-zero-row
  dashboard returns a fixed "No data to summarise." message without calling
  the LLM. See [docs/AI-QUERY-API.md](docs/AI-QUERY-API.md#dashboard-narrative-summary--post-ainarrate-dashboard-saiku910).
- **Secret files under `saiku-home` are now created 0600 and written
  atomically** (CWE-732 / CWE-377, saiku#1919 item 18c). `conf/secret.key`
  (the per-install AES key), `mail-config.json` (encrypted SMTP password),
  `mail-consent.json` and the Jetty `sessions/` store (serialised
  `SecurityContext` — a session file is a bearer credential) were written with
  default permissions and, in the key's case, tightened *after* the write, so
  on a default-umask host they were world-readable for at least the duration of
  the write and forever where the umask was wide. A new `SecretFileStore`
  creates every one of them already owner-only (POSIX `0600`, or an owner-only
  ACL on Windows) and moves a restricted temp sibling into place, so a reader
  never sees a half-written file. The `sessions/` directory itself is now
  `0700`.

  **Behaviour change — a key that exists but cannot be used now stops startup
  instead of rotating silently.** Previously an unreadable or corrupt
  `conf/secret.key` (e.g. a `saiku-home` that changed owner) was quietly
  replaced with a fresh random key, which made every stored `v2:` datasource
  password permanently undecryptable with no log line. Startup now fails with an
  ERROR naming the file, and a key that cannot be *persisted* (read-only home)
  is fatal for the same reason. Fix the ownership/permissions of `saiku-home`,
  or restore `conf/secret.key` from backup. Set `-Dsaiku.home` (or
  `SAIKU_DS_ENCRYPTION_KEY`) in production: with `saiku.home` unset the key
  still falls back to `java.io.tmpdir` — now a WARN instead of silence.

### Added

- **Role-based security for Ossie models** (saiku#1393) — the first slice of
  Mondrian-`<Role>` parity for the semantic-YAML query path. A `saiku.roles`
  `custom_extensions` block on a field or metric (`allow`/`deny`, matched
  against the caller's existing Spring Security authorities) is now enforced,
  not just parsed: denied fields/metrics disappear from the workbench schema
  browser and the AI schema response, and a shelf state that references one
  anyway gets a `403`-mapped `SaikuAccessDeniedException` instead of a 500. The
  same block on a **dataset** (`row_predicates`) injects an extra role-scoped
  `WHERE` conjunction for `/query/execute` and `/query/preview-sql`, OR-ed
  across every role a multi-role caller holds. See
  [`docs/ossie-yaml.md`](docs/ossie-yaml.md) for the YAML shape and current
  scope — column masking, dataset-level HIDE, and a top-level named-role block
  are follow-up phases.

- **Role management for Mondrian role-based security** (saiku#779). A new
  **Roles** admin tab and `/rest/saiku/admin/roles` API show which Spring role
  grants which Mondrian role on which datasource, and who holds it. You can
  preview what a user, or an arbitrary set of roles, gets on every datasource
  ("test as"). The preview runs the same resolution code as enforcement,
  including the saiku#1968 fail-closed rule. Grants on `lookup`-mode
  datasources can be edited in place. See `docs/ROLE-SECURITY.md`.

- **SQL workbench (phase 1, saiku#1107).** A new `/ui/sql-workbench` route lets a
  user holding the new `ROLE_SQL_EXEC` role (admins get it too) run read-only SQL
  directly against a datasource's underlying JDBC connection — the row-level
  companion to the MDX/cube layer, useful for data-quality probes and ad-hoc
  rollups Mondrian can't express. Monaco-backed editor, paginated result grid,
  CSV export. Enforced `SELECT`/`WITH`/`SHOW`/`EXPLAIN`/`DESCRIBE`-only at the
  statement level (`ReadOnlySqlGuard`), with `Connection.setReadOnly(true)` and
  `executeQuery()` as further layers; every run is written to an append-only
  audit log at `${saiku.home}/logs/sql-workbench-audit.jsonl`, readable by an
  admin at `GET /rest/saiku/admin/sql-workbench-audit`. Cube-aware autocomplete
  (phase 2) and a per-datasource read/write toggle (phase 3) are tracked as
  follow-ups on the issue.

## 4.8.0 — 2026-09-15

Minor release, and a **security release** — nine hardening fixes close an
authenticated-user RCE chain, an XXE in the XMLA endpoint, a row-level-security
bypass on the embed surface, three stored-XSS vectors in custom dashboard tiles,
and a set of path/ACL isolation holes in user home folders. **Anyone running
4.7.x or either 4.8.0 release candidate should upgrade.**

Beyond that: the Cube Designer can now take a cube from creation to a working
query without leaving the UI; query failures report proper HTTP status codes; and
OSS connection names lose the meaningless `unknown_` prefix.

Supersedes the `4.8.0-RC1` and `4.8.0-RC2` pre-releases, which were never
promoted — everything in them is included here.

Two changes are visible behaviour changes for API clients — see **Breaking**.

### Security

- **Authenticated-user datasource RCE chain closed.** A user able to create or
  edit a datasource could reach code execution through the JDBC URL. The
  `JdbcUrlPolicy` property scan split the URL on `;&?#` and inspected only the
  *first* `=` per token, so a denied key that was not first in its token was
  never seen — reachable via Connector/J host-list and address-group forms and
  Teradata's comma-separated parameters. Property scanning is now exhaustive,
  and two write-guard holes found in the same review are closed.
  (saiku#1902, saiku#1903, saiku#1904)
- **XMLA endpoint: XXE fixed and authentication enforced.** The XMLA SOAP parser
  accepted external entities, and `/xmla` sat outside the secured chain. It now
  has its own authenticated chain, carrying the same per-IP login rate limiter
  the main chain uses — previously an attacker locked out on `/rest` could move
  to `/xmla` and keep guessing. (saiku#1905)
- **Embed surface: row-level security could be bypassed.** Forced RLS and
  declared filter targets are now enforced on the embed read path, including the
  saved-query execution route. (saiku#1911)
- **Stored XSS in custom dashboard tiles (three vectors).** The `echarts-option`
  tile's safe-subset validator blocked function formatters but let a *string*
  `tooltip.formatter` through; ECharts' default HTML render mode inserted that
  template straight into `innerHTML`, so an app author could store markup
  carrying an event handler. Neutralised, along with two scheme-detection
  bypasses where an embedded control character (or a CSS numeric escape
  decoding to one) split a `javascript:` scheme so the anchored scheme regex
  missed it while a real browser's URL parser stripped it and executed.
  (saiku#1909, saiku#1937, saiku#1940, saiku#1942)
- **User home folders are properly isolated.** A username-case desync, a
  `moveFile` ACL bypass, and an incomplete username guard are fixed. The guard
  rejected too little: a trailing-dot username normalises to another user's name
  on Win32, so `createUser` could rewrite that user's `acl.json` owner — a home
  takeover plus owner lockout. Colons, a `home:` prefix, and blank input also
  slipped through. (saiku#1906, saiku#1907, saiku#1934)
- **Datasource names can no longer traverse paths.** (saiku#1906)
- **The CSV-datasource Calcite model JSON is now escaped and
  path-contained.** (saiku#1932) `getCSVJson` interpolated the datasource name
  and a `location`-derived path into a hand-built model string with no
  escaping — a `'` closed the quoted operand and the remainder was read as
  further model keys — and the path was concatenated onto the datadir with no
  containment check, so a `..` segment pointed the CSV read outside the repo
  root. Both values are JSON-escaped now, and the path is resolved through the
  same `resolveWithinDatadir` containment rule the rest of the repository write
  layer uses (a path that normalises outside the datadir is rejected). The
  branch is dormant in the shipped build — `JdbcUrlPolicy` (saiku#1902) denies
  the `calcite` scheme — but it is now safe at the source rather than by
  reliance on an upstream validator.

### Breaking

- **`POST /rest/saiku/api/query/execute` now returns 4xx/5xx on failure.**
  Every query failure previously came back as `200 OK` with the message in the
  envelope's `error` field, which is invisible to proxies, retry middleware,
  monitoring, and any client that treats 2xx as success.

  Failures are now **400** when the request named something that could not be
  resolved (unknown connection, cube, or measure — the caller can fix it) and
  **500** otherwise.

  **The response body is unchanged** — still a `QueryResult` carrying `error` —
  so a client that only reads `error` needs no change. A client that checks the
  status *before* reading the body will start seeing failures it was previously
  ignoring. That is the point, but it is a change.

  The same applies to the drillthrough path. The legacy
  `/rest/saiku/{username}/query` surface is unchanged. (saiku#1854)

- **OSS connection names no longer carry the `unknown_` prefix.**
  `foodmart`, not `unknown_foodmart`. The prefix was a multi-tenant artefact:
  with workspaces off — the only mode OSS runs in — the workspace directory is
  always the default `unknown`, so it carried no information, yet appeared in the
  connection list, every URL, every MDX unique name
  (`[unknown_foodmart].[FoodMart].[FoodMart].[Sales]`) and everything an agent
  saw.

  **Existing saved content keeps working.** Saved queries, dashboards and apps
  bake the prefixed name into both their connection field and their cube unique
  names; connection lookup and AI cube-reference matching now accept either
  spelling, so no migration is needed and nothing has to be rewritten.

  What *will* see the new name is anything doing its own string comparison on
  discover output — an external script pinning `unknown_foodmart` in its own
  database, for example. Restore the old behaviour with
  `-Dsaiku.datasources.workspacePrefix=true`. (saiku#1858, saiku#1860)

### Added

- **Hierarchy-aware drill down / drill up on the pivot grid.** Clicking the caret
  on a row header now injects that member's children as nested rows directly
  beneath it — `GET /rest/saiku/api/query/{name}/drill/{rowIndex}` — instead of
  the old "zoom in" behaviour of replacing the whole level. Clicking again
  (`GET .../drillup/{rowIndex}`) collapses just that member's children, leaving
  any other independently drilled-down rows expanded. (saiku#776)
- **Cube Designer — query preview.** "Try a query" now runs against the schema
  you are editing, before it is saved. The proposed XML is held in memory and the
  connection reuses the datasource's own JDBC settings, so the preview hits the
  real warehouse; nothing is written to disk and the request cannot supply a JDBC
  URL. Admin-only. Previously this returned a 501 in OSS. (saiku#1861)
- **Per-user preferences.** `GET`/`PUT /rest/saiku/api/preferences` — a small
  account-level key/value store, keyed on the authenticated caller. The first
  consumer is the onboarding tour, which now stays dismissed per *person* rather
  than per browser. (saiku#1857)
- **Insight digests — the scheduled dashboard digest now says what *changed*.**
  An optional `insight` block on a `DASHBOARD_DIGEST` job adds a
  period-over-period comparison above the usual measure table: each measure may
  declare a `period` (time axis + level + current preset), the job reads it twice
  — current period and `previous_period`, both as ordinary typed-AI-Query
  relative slicers, so no MDX is hand-written — and emails up to three
  "what changed" bullets plus the delta table behind them. The bullets are
  narrated by the configured LLM from the *server-computed* deltas (the
  `emit_insight` tool is forced, so nothing is executed), and fall back to a
  deterministic template whenever narration is off, the provider is
  unconfigured, or the LLM-egress policy withholds aggregates — an unwired
  egress guard denies, so figures never leave the box unasked. A per-user
  opt-out (`{"dashboardDigestOptOut": true}` in the user's own preferences
  document) suppresses the run *before the first query*. A payload with no
  `insight` block produces exactly the email it did before. Docs:
  [`docs/INSIGHT-DIGESTS.md`](docs/INSIGHT-DIGESTS.md). (saiku#1119)

### Fixed

#### Cube Designer — creation to publish

- **Save now attaches the schema to the datasource** and refreshes the
  connection, so a designed cube is immediately queryable. Previously the XML was
  written to the repository and nothing pointed at it, and finishing the job
  meant knowing to paste `/datasources/<name>.xml` into the datasource by hand.
  (saiku#1853)
- **Editing a saved schema loads the real cube.** The workbench read its cube
  model once on mount while the schema loaded asynchronously, so opening a saved
  schema showed a blank "Cube 1". With save-and-attach wired, the next save would
  have published that blank over the real schema. (saiku#1853)
- **"Open in Saiku" works.** It was unreachable (the host never reported the
  schema as clean, so the control never enabled) and pointed at a Saiku Cloud
  route that does not exist in OSS. (saiku#1853)
- **Schemas are no longer called `Untitled`.** The schema name is now a visible,
  editable field, and it is what becomes the catalog name. (saiku#1853)
- **"Try a query" no longer demands a fact table you already picked.** Readiness
  only consulted the cube-level picker, not the per-measure-group binding the
  Mondrian 4 flow actually uses. (saiku#1853)
- **The cube designer is no longer offered for Ossie datasources**, which have
  nothing for it to edit. (saiku#1841)

#### Datasources

- **Editing a datasource no longer creates a duplicate.** Names were decorated
  with the workspace on load but stored verbatim on save, so a read-modify-write
  wrote a *second* datasource under a doubly-prefixed name — same id, two names,
  two schemas — while the original kept serving the old catalog. Affected the
  Admin › Datasources edit form and the Cube Designer's save. (saiku#1854)
- **Admin › Datasources "Refresh" now refreshes.** It sent `PUT` to a `GET`-only
  endpoint (405 every time) and addressed the datasource by id where the server
  expects the connection name. (saiku#1854)
- **Edit datasource opens again.** The modal threw `props_invalid_value` and died
  silently, leaving only a console error; "+ Add datasource" was unaffected, which
  is why it went unnoticed. (saiku#1852)
- **An unknown connection reports what is wrong.** It surfaced as
  `Cannot invoke "OlapConnection.setCatalog(String)" because "con" is null`;
  it now names the connection and lists the ones that exist. (saiku#1853)

#### Queries

- **Queries saved by Saiku 2.x load again.** Levels and members written by the
  2.x serialiser were not matched by the current deserialiser, so an imported
  query failed to open. (saiku#1885)
- **Null hierarchy slots no longer break query conversion or totals.**
  `QueryConverter` now resolves the hierarchy via metadata and skips
  filter-only/empty dimensions, and `AxisInfo` tolerates null hierarchy slots in
  axis metadata. Both surfaced as NPEs on otherwise valid queries.
  (saiku#1883, saiku#1884)

#### Correctness and security (pre-RC)

- **Drillthrough PII gate.** A column denied by `saiku.semantic.pii` could be
  retrieved by spelling it as a qualified MDX identifier. (saiku#1844)
- **Query cache keys no longer mutate the caller's query.** Computing a key
  reordered the user's member selection, changing the MDX that was emitted.
  (saiku#1844)
- **Schema file access is confined** to the Saiku data directories, so a
  datasource cannot be pointed at an arbitrary host file. Schemas kept outside
  saiku home need `-Dsaiku.schema.allowedRoots=<path>[,<path>]`. (saiku#1844)
- **`Catalog=mondrian://` resolves.** No admin-created cube could load, because
  that scheme had no handler in the OSS build. (saiku#1844)
- Three long-documented sorting/parsing hazards closed. (saiku#1844)

#### Other

- **Telemetry no longer counts local development builds.** The existing guard
  only skipped IDE runs; a launcher built with `mvn package` reported as a real
  install, under a stable id. (saiku#1855)
- **App Builder — subtotal rows are visible.** The marking was mixed from a
  surface token that equals the card colour on a light preset, so it rendered
  white-on-white while still passing its test. (saiku#1826)

### Changed

- **Mondrian fork → 4.8.1.34.** Calcite planner-cache key redaction (JDBC URL
  secrets are no longer printed), a cardinality-probe fallback to legacy SQL on a
  qualified schema, and the BigQuery / Simba JDBC unblock. (saiku#1856)
- **Property-based test coverage 40 → 235** across 27 classes, including the two
  modules that previously had none. Six of the bugs above were found this way.
- **Licensing and dead-code audit.** Removed 1,459 lines of third-party code
  carrying a proprietary "Unauthorized Duplication Prohibited" header from an
  Apache-2.0 tree, replacing the hand-rolled 3DES implementation with the JDK's
  own `javax.crypto` at an identical wire format, so stored datasource passwords
  still decrypt. Added a `NOTICE` file, stamped Apache headers on 226 source
  files with a CI gate to keep them, and removed ~1,500 lines of dead code and
  ~79MB of orphaned test fixtures. (saiku#1888, saiku#1889)
- **Dependency updates** across the Maven and npm trees — Jackson 2.22.2,
  Guava 33.6.0, commons-dbcp2 2.14.0, picocli 4.7.7, Spotless 3.9.0,
  OWASP dependency-check 13.0.0, plus the SvelteKit build and Storybook
  toolchains.

### Known issues

- **Every restart logs every user out.** Authenticated sessions are not persisted
  even though session persistence is configured and works for anonymous ones.
  Not a regression in this release, but a release is exactly when users meet it.
  Evidence and a concrete next step are in **saiku#1859**.

## 4.7.1 — 2026-08-02

Patch release — Cube Designer fixes, a UI theme refresh aligned with Saiku
Cloud, and a demo-mode lockdown.

### Fixed
- **Cube Designer — edit an existing cube.** Opening the designer on a datasource
  that already has a Mondrian schema now loads that schema onto the canvas
  instead of showing a blank one. A new `GET /rest/saiku/admin/cube-designer/
  schema/{dataSourceId}` endpoint resolves the attached catalog (external
  `file:`, classpath `res:`, or repository) to its XML. (saiku#1634)
- **Datasources admin — correct driver/schema/JDBC URL.** Mondrian datasources
  whose inner `Jdbc=` URL carries its own `;`-params (e.g. H2 `;MODE=MySQL`) were
  mis-parsed, showing the catalog file as the driver and a stray param as the
  schema. Parsing is now key-based and order/param tolerant. (saiku#1634)
- **Cube Designer — drag-to-canvas.** Dropping a table now lands it under the
  cursor after the canvas has been panned or zoomed (drop coordinates are mapped
  into flow space). (saiku#1634)
- **UI — flat buttons.** Raw `<button>`s no longer fall back to the browser
  default (a 2px outset border on a grey face); the base reset that Tailwind
  preflight would apply is now in place.

### Changed
- **UI theme aligned with Saiku Cloud.** Adopted the shared three-tier design
  tokens: Saiku-red brand, warm-neutral light / cool-neutral dark surfaces,
  subtle border ramp, and layered dark elevation — replacing the previous
  indigo-accented, harsh-bordered theme.
- **Cube Designer header.** Mode tabs restyled to a segmented group with a
  ringed active tab, matching the Cloud designer.

### Added
- **Demo-mode lockdown (`SAIKU_DEMO`).** On a public demo, visitors can no longer
  create/edit/delete datasources or save a schema from the Cube Designer, so a
  broken connection or schema can't take the shared instance down. Read-only
  actions (Refresh, opening the designer) still work.
- **Bombadil UI fuzz harness** (`saiku-ui/bombadil/`, dev-only, not shipped in
  the runtime) — property-based headless-browser fuzzing of the UI.

## 4.7.0 — 2026-08-01

Feature release.

### Added
- **Visual Cube Designer in the admin panel** — the interactive schema/cube
  designer is now open source and built into Saiku's admin UI
  (`Admin › Datasources › Design cube`). Profile a datasource, lay tables and
  joins out on a canvas, build dimensions/hierarchies/levels and facts/measures,
  and emit Mondrian 4 schemas directly — no hand-written XML. It replaces the
  old text-based schema generator. Backed by new REST endpoints under
  `/rest/saiku/admin/cube-designer/*` (introspect, sample, convert) and a
  faithful Mondrian 3→4 converter (`RolapSchemaUpgrader`).
- **AI-assisted schema authoring (optional)** — with an `ANTHROPIC_API_KEY`
  configured (`saiku.ai.ask.*`), the designer's DimSum assistant can propose
  dimensions, hierarchies and measures conversationally against the profiled
  warehouse. Fails closed (503) when no key is set.
- **App Builder graphical authoring** — theme-token foundation, brand & theme
  inspector, tile inspector with selection + field editing, and ECharts tile
  Trend/Breakdown toggles for building dashboard apps.

### Changed
- Chart & dashboard polish: readable value-axis tick density, legend placement
  below the title band, grid spacing for rotated category labels, and a
  decluttered toolbar with an overflow menu.

## 4.6.4 — 2026-07-30

Security patch release.

### Security
- **Inline-tile embed RLS bypass** — an embed iframe guest could read the row-level-security
  scope from their own token's `saiku.filters` claim and send a crafted client filter override
  that **widened** (added hidden members) or **stripped** the forced RLS filter on an inline
  dashboard tile. The inline path applied the forced filters first and then let client overrides
  remove/replace them. Forced filters are now applied **last and authoritatively**: on every
  forced axis the effective member set is always a subset of the forced set — a client can only
  narrow within the forced scope, never widen, strip, or change the operator. The saved/reference
  tile path was not affected (it uses the fail-closed `forcedFilters` channel).

## 4.6.3 — 2026-07-20

Patch release.

### Fixed
- **Admin datasource save returned 400** — adding or editing a datasource in the admin
  panel failed with `Save failed  /datasources -> 400`, and the datasource list showed
  blank Type/Schema columns. The SvelteKit admin UI posted camelCase field names
  (`name`, `location`, `schemaName`, `type`) that don't exist on the server's
  `DataSourceMapper`; Jackson rejected the first unknown field as a 400. The UI now
  translates to the server's field contract at the API boundary. Editing a datasource
  without retyping the password no longer wipes the stored credential. (saiku#1529)

## 4.6.2 — 2026-07-16

Patch release.

### Added
- **`SAIKU_ADMIN_PASSWORD`** — set the admin password without rebuilding the image.
  The launcher bcrypt-hashes it into a persisted external `<saiku-home>/users.properties`
  (or supply that file yourself), so a rotated password boots without
  `SAIKU_ALLOW_DEFAULT_ADMIN`. Fixes the self-host password-rotation gap — the
  previously-documented `saiku-rotate-admin` command never existed. See
  `dist/README.md` for details.

## 4.6.1 — 2026-07-13

Patch release fixing version reporting and install telemetry.

### Fixed
- **Version reporting** — deployed instances reported their version as `dev` because the
  fat-JAR manifest never stamped `Implementation-Version`, so `getImplementationVersion()`
  was always null. This broke the `/info` version, the update check, and install telemetry
  (every 4.6.0 instance pinged as "dev"). Releases now report their real version.
- **Install telemetry** — the heartbeat counts real releases only: dev/CI/IDE builds are
  skipped client-side and excluded server-side, so the active-install count is accurate.

## 4.6.0 — 2026-07-13

The headline release of the year: **Saiku becomes a semantic layer that AI agents can
query directly** — no MDX, no SQL. Alongside that, a full embedding SDK, a
privacy/governance layer, and a large batch of security hardening. 381 commits since 4.5.2.

### 🧠 The Ossie semantic layer (new)
One semantic model — datasets, fields, metrics, relationships — served to dashboards,
Excel, and AI agents at once.
- **Ossie model support** — describe your data once in a portable YAML/OSI document (or
  generate it from a Mondrian schema) and query it everywhere.
- **Calcite-based SQL adapter** — Saiku plans clean SQL for the model against almost any warehouse.
- **Ontology + AI-context surface** — the model carries synonyms, display names and context
  so agents understand it.
- **Graph traversal + signals endpoints** — walk relationships (e.g. ownership chains) and pull
  risk/screening summaries, not just aggregates.
- **DuckDB/Quack support** with a dialect fix so filtered queries work correctly.

### 🤖 AI & agents
- **Ask in plain English** — natural-language questions translate to a validated query and
  return typed results.
- **Agent Spaces** — named admin-authored personas that scope an ask (system prompt +
  cube/skill allowlists), enforced server-side.
- **Agent Skills** — reusable markdown workflows agents can invoke.
- **SSE streaming** for ask responses (classic + space-scoped).
- **Bring-your-own-LLM adapters** (Anthropic, OpenAI, Azure OpenAI).
- **Agent evaluation framework** — CLI, REST endpoints, a results store and a dashboard for
  scoring agent answers.
- **AI audit log** and safer policy defaults, plus MCP structured-content support.

### 🔌 Embedding SDK
- **React embed SDK**, **web-component embed**, and token-based embedding.
- **Row-level security** (including JWT-driven RLS) and a **PII gate** for embeds.
- **Chart theming**, embed options, and a force-on header for locked-down deployments.
- Embed package renamed to **`@concepttocloud/saiku-embed`** (now on npm).

### 🔒 Privacy & governance
- **PII annotation** on schema fields, with a per-column inspector.
- **k-anonymity** enforcement on results (matrix + query paths).
- AI audit logging and tightened AI data-policy defaults.

### 📊 Charts & UI
- **Combo charts** and **dual-Y-axis**, measure-group tree with dimension applicability,
  richer time filters, and numerous chart-affordance fixes.

### 📈 Install analytics (new)
- **Anonymous, opt-out install telemetry** — counts active installs (not downloads) via a
  daily heartbeat, backed by a zero-cost Cloudflare collector. Disable with
  `SAIKU_TELEMETRY=off` / `DO_NOT_TRACK=1`.

### 🔭 Observability
- Opt-in **OpenTelemetry** bundles (Jetty, Jersey, JDBC, JVM) via the OTel agent.

### 🧪 Demos & content
- New bundled demos: **TPC-DS**, **Flights**, **Pharma**, **Bank showcase**, and a
  **FoodMart embed** demo — Ossie datasources ready to poke on first boot.

### 🛡️ Security
- CVE/dependency fixes across **Jackson**, **Spring + Log4j**, **Vite/DOMPurify**, **Batik**,
  **OpenPDF** (swapped in for iText), and **jsPDF**.

### ⬆️ Dependencies
- **Jetty 12.1.10**, **Log4j 2.26.0**, **Caffeine 3.2.4**, Spotless 3.7.0, slf4j 2.0.18, and
  routine GitHub Actions bumps.

**Artifacts:** fat-jar + dist zip on the [GitHub release](https://github.com/spiculedata/saiku/releases/tag/v4.6.0),
Docker image at `ghcr.io/spiculedata/saiku:4.6.0`, module jars on GitHub Packages,
and `@concepttocloud/saiku-embed` on npm.
