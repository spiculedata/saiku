# Saiku SQL Workbench — Usage Guide

`/rest/saiku/sql-workbench/*` (saiku#1107, phase 1) lets a user holding the
`ROLE_SQL_EXEC` role — admins get it too — run **read-only** SQL directly
against a datasource's underlying JDBC connection, bypassing Mondrian/MDX
entirely. It's the row-layer companion to the cube layer: data-quality
probes, ad-hoc rollups Mondrian can't express, and a "view raw" companion to
drillthrough.

All routes require an authenticated session carrying `ROLE_SQL_EXEC` or
`ROLE_ADMIN` (login at `POST /rest/saiku/session`, same auth as the
regular UI). The UI lives at `/ui/sql-workbench`.

## Endpoints

| Endpoint | What it does |
| --- | --- |
| `GET /rest/saiku/sql-workbench/datasources` | List datasources the current user's roles can see — `[{name, type}]`. Never includes credentials. |
| `GET /rest/saiku/sql-workbench/datasources/{name}/info` | What one datasource connects to, read live from `DatabaseMetaData` — `{name, databaseProductName, databaseProductVersion, driverName, driverVersion, catalog, schema, url}`. `url` is redacted: never a password or userinfo. |
| `GET /rest/saiku/sql-workbench/datasources/{name}/tables` | Table names in the datasource's default catalog and schema (base tables only), read live from `DatabaseMetaData.getTables` — `["NAME", ...]`, sorted case-insensitively and capped at 2000. |
| `POST /rest/saiku/sql-workbench/query` | Run one statement: `{datasource, sql, maxRows?}` → `{columns, rows, rowCount, truncated, durationMs}`. |
| `GET /rest/saiku/admin/sql-workbench-audit` | **Admin-only.** Paginated read of the audit log: `?limit=&offset=&user=` → `{entries, total, limit, offset}`. |

The `info` and `tables` routes take a datasource name or id and use the same gate as
`query`: `ROLE_SQL_EXEC` or `ROLE_ADMIN`, with the datasource re-checked against the
caller's roles. An unknown or not-entitled datasource returns `400` with
`UNKNOWN_DATASOURCE` (`No such datasource: <name>`), so a datasource the caller cannot
see is indistinguishable from one that does not exist. A connection or metadata
failure returns `400` with `QUERY_FAILED` and the driver's redacted message.

`maxRows` defaults to 500 and is clamped to 5000. Hitting the cap sets
`truncated: true` — a heuristic ("we got exactly `maxRows` rows back"), not a
guarantee there's more, but good enough for a "showing the first N rows"
banner without a second `COUNT(*)` round-trip.

## Read-only enforcement

Every submitted statement passes through `ReadOnlySqlGuard` before a
connection is even opened. The guard is **parse-enforced** (saiku#2318) and
**parses exactly the text that is executed** (saiku#2522): the statement is
parsed with Apache Calcite from the raw submitted string — never a
comment-stripped copy, which could silently disagree with the engine about
where a comment ends — so the leading keyword can no longer lie, and neither
can the text around it:

- only a top-level pure query is accepted — `SELECT`, set operations,
  `VALUES`, `TABLE`, `DESCRIBE`, optionally wrapped in `WITH` or `ORDER BY`;
- `EXPLAIN` is rejected outright (on PostgreSQL, H2, DuckDB and MySQL,
  `EXPLAIN ANALYZE <dml>` *executes* the statement it explains);
- every node in the tree is checked for DML/DDL, so a data-modifying CTE
  (`WITH d AS (DELETE FROM t RETURNING 1) SELECT * FROM d`) is rejected;
- known host-file / network built-ins are rejected wherever they appear:
  H2 `FILE_WRITE`/`FILE_READ`/`CSVREAD`/`CSVWRITE`/`LINK_SCHEMA`, DuckDB
  `read_csv`/`read_json`/`read_text`/`read_xlsx`/`read_blob`/`query()`,
  MySQL `LOAD_FILE`;
- **JDBC escapes are rejected outright** — any `{` outside a quote or
  comment (`{fn FILE_READ(…)}`, `{ts …}`, `{oj …}`). A parsed `{fn …}` is not
  the operator name the deny-list matches, and the driver rewrites the escape
  before executing, so the validated statement and the executed one would
  differ; the workbench statement is also opened with
  `Statement.setEscapeProcessing(false)` (fail closed) as an engine-side
  second layer;
- **executable conditional comments are rejected** — MySQL `/*!…*/` and
  `/*NNNNN…*/`, MariaDB `/*M!…*/`: Calcite skips them as comments, the engine
  runs them as code. Optimizer hints (`/*+ … */`) remain allowed;
- MySQL backtick identifiers are treated as quoted text by the lexical scan,
  so a backtick-quoted identifier cannot hide a block-comment opener;
- statements no available grammar can read at all are rejected (fail closed),
  including MySQL `SELECT … INTO OUTFILE` and bare network-scan targets
  (`SELECT * FROM 'http://…'`). The two mainstream introspection forms with
  no parser grammar — `SHOW …` and `DESC <table>` — keep a **strict**
  allowance (saiku#2522): a single, comment-free, `;`-free, quote-balanced
  statement starting with the keyword. A `SHOW`/`DESC` statement carrying a
  comment or a second statement is rejected, and so is one with a function call
  or a query in it (`DESC ANALYZE SELECT …`, `DESCRIBE TABLE url(…)`);
- statements may not be `;`-stacked — the parser demands EOF after the first
  statement (unchanged).

This is one layer of a few:

1. `ReadOnlySqlGuard` rejects the statement before any driver is touched.
2. The connection is opened with `Connection.setReadOnly(true)` (best-effort —
   not every JDBC driver honours it), and on backends that have a session
   read-only switch the guard applies it **fail-closed**: PostgreSQL
   (`SET SESSION CHARACTERISTICS AS TRANSACTION READ ONLY`) and MySQL/MariaDB
   (`SET SESSION TRANSACTION READ ONLY`). If the datasource refuses, the
   caller's statement is never executed and the request fails with
   `QUERY_FAILED`. The embedded engines without such a switch (H2, DuckDB) are
   covered by the parse guard above. On every other engine (SQL Server, Oracle,
   ClickHouse, Snowflake, …) the workbench is **off** (`READ_ONLY_VIOLATION`)
   until an administrator starts Saiku with
   `-Dsaiku.sqlworkbench.allowWithoutReadOnlySession=true`. Do that only if the
   datasource's account can only read (saiku#2780).
3. The statement runs via `Statement.executeQuery()`, which most JDBC
   drivers already refuse for anything that isn't a query.
4. The target datasource is re-checked against the caller's roles inside the
   service — the same filtered map the picker offers — so a datasource the
   caller is not entitled to is reported as unknown, not merely hidden from
   the list. `RepositoryDatasourceManager.getDatasources(roles)` honours
   `roles`: a configured admin sees everything; a non-admin loses only
   security-enabled datasources whose `lookup` mapping grants them no
   Mondrian role, or whose `security.type` is unrecognised (the same
   fail-closed rule connection creation applies).
5. A `lookup` datasource is additionally gated by the explicit raw-SQL grant
   `security.sqlGrant=true` (saiku#2583) — see
   [Lookup datasources and Mondrian role restrictions](#lookup-datasources-and-mondrian-role-restrictions)
   below.

A statement refused by read-only policy returns `400` with
`{code: "READ_ONLY_VIOLATION", message}`; a syntax error returns
`SQL_SYNTAX_ERROR`. Neither reaches a connection.

## Lookup datasources and Mondrian role restrictions

A datasource with `security.type=lookup` maps Spring roles to Mondrian roles via
`security.mapping` (`docs/ROLE-SECURITY.md`). Over MDX those Mondrian roles restrict
everything a caller sees: cubes, dimensions, members, measures. **None of that applies to
workbench SQL.** The workbench opens a raw JDBC connection with the datasource's *stored*
credentials and runs the caller's statement directly against the underlying tables — a
Mondrian role limited to two cubes and one region cannot express, and does not impose, any
restriction on `SELECT * FROM sales_fact`.

So a `security.mapping` entry is **not** a workbench grant. Since saiku#2583, a non-admin
caller can run workbench SQL against a `lookup` datasource only when an administrator has
set the explicit grant on that datasource:

```
security.sqlGrant = true
```

Even then the mapping still applies on top of the grant: the caller's own Spring authority
must resolve to at least one Mondrian role in `security.mapping`, and a caller with no
mapped authority is refused. The grant widens nothing else — `one2one`, `passthrough` and
unrecognised security types stay refused (saiku#2532).

**What setting the grant means.** Setting `security.sqlGrant=true` is an administrator's
attestation that the mapped Spring roles may read whatever the datasource's stored
credentials can read, unscoped by any Mondrian role. Pair it with the strongest layer this
page already recommends: a dedicated read-only, restricted warehouse principal for the
datasource's stored credentials, so the grant's reach is bounded by the warehouse itself —
the only restriction level that applies to raw SQL.

**Migrating existing deployments.** Before saiku#2583, every `ROLE_SQL_EXEC` holder whose
authority mapped to a Mondrian role could open a `lookup` datasource in the workbench.
After upgrading:

- datasources that **do** carry `security.sqlGrant=true` behave as before for mapped
  callers;
- datasources that **do not** carry the grant are no longer offered to non-admin callers —
  the picker omits them and `POST /sql-workbench/query` answers the same
  `UNKNOWN_DATASOURCE` as a datasource that does not exist. To restore workbench access for
  their mapped users, an administrator adds `security.sqlGrant=true` to the datasource's
  properties (Datasources admin view, advanced properties);
- admins keep workbench access to every datasource, as before.

**Dedicated read-only credentials — and the trust that remains in
`ROLE_SQL_EXEC`.** The strongest layer remains the warehouse's own, and it is
the one that makes the rest advisory: register the datasource's workbench
access through a principal that lacks write and `FILE` privileges, distinct
from the write principal used for ETL/Mondrian, and treat `ROLE_SQL_EXEC` as
a grant to run that principal's queries — **not** as a guarantee that every
statement a user submits is harmless. The guard refuses the known functions of
PostgreSQL, MySQL, SQL Server, Oracle, ClickHouse, DuckDB and others that reach
files, other servers or the session, and in `FROM` it accepts only functions
that make rows out of their arguments, such as `UNNEST` and `GENERATE_SERIES`
(saiku#2780). It cannot know what a function of your own database does, or one
that an engine adds later. A `ROLE_SQL_EXEC` holder can read
everything the workbench principal can read and, on a permissive warehouse
account, attempt to reach host files and network — the guard narrows that
surface, it does not close it. Use a read-only database account.

**Phase 3 of the issue** (an admin-configurable per-datasource read/write
toggle) is not implemented yet — every datasource is read-only today. DuckDB
connection-level confinement (`enable_external_access=false` etc.) is tracked
on saiku#2320.

## Error shape

A failed request returns `400` with `{code, message}`:

| `code` | Meaning |
| --- | --- |
| `INVALID_REQUEST` | Missing `sql` or `datasource` in the body. |
| `READ_ONLY_VIOLATION` | The statement failed `ReadOnlySqlGuard` — a refused write or a construct the guard rejects outright (JDBC escapes, executable comments, stacked statements, `EXPLAIN`, or a data-modifying CTE whose body Calcite cannot parse). This includes DDL and dialect writes that Calcite cannot parse, such as `CREATE TABLE`, `INSERT … ON CONFLICT`, and `SELECT … INTO`. |
| `SQL_SYNTAX_ERROR` | The statement could not be parsed as read-only SQL and is not a policy-rejected form (saiku#2598) — still a 400 refusal, but the message is a syntax error carrying the standard grammar's line/column and a short reason (e.g. `SQL syntax error at line 1, column 15 near "'account'": table names are identifiers — use account or "account", not 'account'. Only read-only statements can be run in the SQL workbench.`), so a typo does not read like a permission problem. An unterminated quote gets its own message. No stack trace or class name, bounded to 400 chars. |
| `UNKNOWN_DATASOURCE` | No datasource matches the given name/id. |
| `QUERY_FAILED` | The statement reached the driver and failed — `message` is the driver's own error text (bounded to 500 chars), which is deliberately **not** scrubbed the way other resources scrub SQL/exception detail from responses (see `add-rest-endpoint.prompt.md`): a query tool that hides why a query failed isn't usable, and the caller already holds an elevated grant equivalent to direct warehouse access. It never carries a Java stack trace or class name. The same code is used when a backend with a session read-only switch refuses that session: the caller's statement was **not** executed. |

## Audit trail

Every run — allowed, rejected, or errored — is appended to
`${saiku.home}/logs/sql-workbench-audit.jsonl` via `SqlWorkbenchAuditLog`,
including the SQL text itself (unlike the AI audit log, which deliberately
withholds prompt content — the whole point of this trail is "what SQL ran
against the warehouse"). Disable with `-Dsqlworkbench.audit.enabled=false`;
override the file with `-Dsqlworkbench.audit.file=...`.

## Not yet implemented (tracked on saiku#1107)

- **Phase 2 — cube-aware autocomplete**: suggest a cube's underlying fact /
  dimension table names in the Monaco editor when a known cube is in scope.
- **Phase 3 — per-datasource read/write toggle**: an admin-configurable
  escape hatch to allow writes on a specific datasource.
