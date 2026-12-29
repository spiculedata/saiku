# Ossie semantic-model YAML — operator-authored extensions

This page documents the Saiku-specific conventions layered on top of the
Ossie/OSI `semantic_model` YAML via the generic `custom_extensions[]`
field. The base `datasets` / `fields` / `metrics` / `relationships`
shape comes from `bi.saiku.ossie:ossie-core` (see the [Ossie AI Query
API](AI-OSSIE-API.md) doc for the query-facing side); everything below
is Saiku's own vendor blob, parsed by `SaikuWellKnownExtensions`.

Every well-known lives under one reserved vendor entry per object:

```yaml
custom_extensions:
- vendor_name: SAIKU
  data: '{"display": {...}, "roles": {...}, "pii": {...}}'
```

`display` and `pii` are documented in the well-known-extensions work
(saiku#1409); this page covers `roles`.

## Two spellings of the extension list (saiku#2728)

Apache Ossie `0.3.0.dev0` renamed `custom_extensions` to
`nonportable_extensions` and made `data` a JSON object instead of a
string holding JSON. Saiku can parse the SAIKU blob in either form
(see the limitation below for which code paths apply it today):

```yaml
# Legacy documents (version 0.1.0, 0.1.1, 0.2.0.dev0): data is a string
custom_extensions:
- vendor_name: SAIKU
  data: '{"display": {"caption": "Net Revenue"}}'

# Ossie 0.3.0.dev0 documents: data is an object
nonportable_extensions:
- vendor_name: SAIKU
  data:
    display: {caption: Net Revenue}
```

`SaikuWellKnownExtensions.readFromNode(node)` reads a raw YAML/JSON node
(model, dataset, field, metric or relationship). It tries
`nonportable_extensions` first, then `custom_extensions`, and accepts
`data` as an object or as a string holding a JSON object. The first
SAIKU entry with a usable object wins, so a `nonportable_extensions`
entry beats a `custom_extensions` one, and an unusable entry (null,
malformed or non-object `data`) is skipped rather than being fatal.

> **Limitation until the ossie-core pin moves.** The discover service,
> the role/PII enforcement path and `SaikuWellKnownExtensions.read(...)`
> work on the ossie-core model. The ossie-core version Saiku pins today
> (0.1.0) does not know `nonportable_extensions`, and its reader ignores
> unknown keys. So a SAIKU blob authored only under
> `nonportable_extensions` is **not** applied there yet: its `roles` and
> `pii` are not enforced. Author SAIKU blobs under `custom_extensions`
> until Saiku moves to an ossie-core release with 0.3.0.dev0 support
> (spiculedata/ossie#7). From that release on, `read(...)` sees both
> keys, because ossie-core maps both onto the same list.

**What Saiku writes.** Saiku writes whatever ossie-core's writer
produces for the document's `version`. Documents Saiku builds itself
(for example `MondrianToOssieConverter` output) still declare
`0.2.0.dev0`, so Saiku writes `custom_extensions` with string `data`
there. That does not change. A document written as `0.3.0.dev0` comes
out as `nonportable_extensions` with object `data`; that needs an
ossie-core release with 0.3.0.dev0 support (spiculedata/ossie#7). The
examples below use the legacy form; the same `data` works unchanged as
an object under `nonportable_extensions`.

## Roles (saiku#1393 — Mondrian-role parity for Ossie)

`saiku.roles` is an allow/deny + row-predicate annotation, matched
against the caller's Spring Security `GrantedAuthority` set (the same
authorities that already drive Mondrian `<Role>` mapping — no separate
role system to administer). It can be authored on a **field**, a
**metric**, or (for `row_predicates` only) a **dataset**.

### Field / metric visibility — `allow` / `deny`

```yaml
fields:
- name: ssn
  expression: {dialects: [{dialect: ANSI_SQL, expression: SSN}]}
  custom_extensions:
  - vendor_name: SAIKU
    data: '{"roles": {"allow": ["ROLE_ADMIN"]}}'
```

- `allow` empty (or the whole `roles` block absent) = every caller
  sees the field/metric. This is the default, so existing models are
  unaffected until an operator opts in.
- A non-empty `allow` requires the caller to hold at least one of the
  listed roles.
- `deny` overrides `allow` — a role in both lists is still denied.
- A caller who is denied a field/metric:
  - never sees it in the workbench schema browser
    (`GET /discover/{connection}/ossie-model`) or the AI schema
    (`GET /ai/ossie/schema/{connection}/{model}`) — it's filtered out
    of the response entirely, not just marked hidden;
  - gets a `403`-mapped `SaikuAccessDeniedException` if a shelf state
    (`/query/execute`, `/query/preview-sql`, or the AI Query API)
    references it anyway;
  - gets a typed `400` if a shelf state names an identifier that resolves
    to **no** field or metric of the caller's model — including the hidden
    field's physical column name (saiku#2526: the translator used to emit
    any unresolvable name as a quoted column, which let a denied caller
    read `EMAIL_ADDRESS` instead of `email`; every row, filter — with or
    without `dataset` — sort and metric reference is resolved first).

Unqualified filters resolve to a single dataset's semantic field and use its declared
column expression. If more than one dataset declares the name, the request gets 400
and must specify the dataset. Sorts by field must also name a dataset. Unknown fact
datasets get 400. Because an unknown name gets 400 while a known but denied semantic
name gets 403, callers can distinguish hidden field names; neither response exposes
the hidden field's values or physical column name.

Role names are matched **case-sensitively**, exactly like a Spring
`GrantedAuthority` string (`ROLE_ADMIN` ≠ `role_admin`) — document this
for operators so they don't get bitten mapping LDAP/SAML groups.

### Row-level security — `row_predicates`

Authored on a **dataset's own** `custom_extensions` (not a top-level
named-role block — see *Scope* below):

```yaml
datasets:
- name: geography
  source: DIM_GEOGRAPHY
  fields: [...]
  custom_extensions:
  - vendor_name: SAIKU
    data: '{"roles": {"row_predicates": [
        {"role": "ROLE_APAC_ANALYST", "expression": "REGION IN (''APAC'', ''Japan'')"}
      ]}}'
```

- `expression` is raw ANSI SQL — it runs inside the same `SELECT` as
  the shelf-state translator's own `WHERE` clause, so it can reference
  any column on the dataset unqualified (the dataset is always present,
  unqualified, in the emitted `FROM`).
- **Opt-in per dataset.** A dataset with no `row_predicates` entries is
  unrestricted for everyone, unchanged from before saiku#1393. A
  caller who doesn't hold *any* of a dataset's listed roles also sees
  it unrestricted — a row predicate only ever narrows access for the
  role(s) it names, it never becomes a default-deny gate. (Contrast
  with the Mondrian fail-closed fix in saiku#1968: that closed a
  different hole — a caller resolving to *no Mondrian role at all* on
  a security-*enabled* datasource. Ossie row-level security has no
  per-datasource enable flag yet; it activates per dataset the moment
  an operator authors a `row_predicates` entry naming a role, and only
  restricts callers holding a named role.)
- **Union across roles.** A caller holding two roles that both name
  predicates on the same dataset sees the predicates OR-ed together
  (`(pred_a) OR (pred_b)`) — each role opens its own access window,
  matching Mondrian's union-of-roles semantics. Predicates on
  *different* datasets are ANDed together, alongside the shelf's own
  filters.
- A predicate on the **fact dataset** (the query's anchor, always
  present in `FROM`) always fires for a matching caller — including
  for role-restricted callers whose shelf state never explicitly
  references that dataset. Keep fact-table predicates selective but
  not overly narrow; a highly selective predicate on a large fact
  table can slow every join, same caveat as an equivalent Mondrian
  `<Role>` restriction.

### Enforcement surface

| Entry point | Role check (allow/deny) | Row predicates |
| --- | --- | --- |
| `GET /discover/{connection}/ossie-model` | ✅ filtered | — (discover doesn't run SQL) |
| `GET /ai/ossie/schema/{connection}/{model}` | ✅ filtered | ✅ `sampleValues` drawn from the caller's rows only (saiku#2324) |
| `POST /query/execute` (queryType `OSSIE`) | ✅ 403 on denied reference; 400 on an identifier that resolves to nothing (physical-column bypass, saiku#2526) | ✅ injected |
| `POST /query/preview-sql` (queryType `OSSIE`) | ✅ 403 on denied reference; 400 on an unresolvable identifier (saiku#2526) | ✅ injected |
| `POST /query/execute-async` (queryType `OSSIE`) | ✅ 403 on denied reference; 400 on an unresolvable identifier at submit (saiku#2526) | ✅ injected |
| `POST /ai/ossie/query` | ✅ 403 on denied reference | ✅ injected |
| `POST /ai/ossie/query/preview` | ✅ 403 on denied reference | ✅ injected |
| `POST /ai/ossie/query/execute-async` | ✅ 400 `VALIDATION_ERROR` on denied reference at submit; denied references that reach the worker anyway fail the handle with an access-denied error (saiku#2323) | ✅ injected — the caller's Spring `SecurityContext` is captured on the submitting request thread and re-established on the worker |
| `GET /ai/ossie/values/search` (and MCP `search_field_values`) | ✅ denied field is "unknown" | ✅ injected (saiku#2324) |
| `POST /ai/ossie/ask` | ✅ filtered, incl. sample values | ✅ sample values scoped (saiku#2324) |
| GraphQL `ossieModel` | ✅ filtered + schema-metadata policy gate (saiku#2526) | — (discover doesn't run SQL) |
| `GET /ai/ossie/export/{connection}/{tool}` | ✅ renders the role-filtered model (saiku#2526) | — |
| `GET /ai/ossie/ontology/{connection}/{model}` | ✅ resolves the role-filtered model (saiku#2526) | — |
| Other `/ai/ossie/*` endpoints (anomaly, forecast, …) | not yet wired | not yet wired |
| PG-wire (`saiku-sql serve`) | out of scope — admin surface, own auth story | out of scope |

### Scope and follow-ups

This first pass covers the load-bearing case: per-field/metric HIDE and
per-dataset row-level security, both keyed off the caller's existing
Spring authorities, using the `custom_extensions` escape hatch so no
change to the `ossie-core` YAML schema itself was needed. Deferred to
follow-up phases of saiku#1393:

- **Column `MASK`** (rewrite a field's SELECT expression instead of
  hiding it outright) and **metric-expression mask rewriting**.
- **Dataset-level `HIDE`** (removing a whole dataset from discover and
  refusing any shelf state that names it).
- A first-class, top-level `roles:` block naming reusable roles once
  (rather than repeating role names across every field/dataset) — this
  needs a schema addition in `ossie-core` itself.
- Wiring role enforcement through the remaining `/ai/ossie/*` endpoints
  (anomaly, forecast) and the
  PG-wire surface.
- An intersection-mode config switch (all-roles-must-agree, instead of
  today's union-of-roles).

### How it's verified

- `OssieRoleSecurityIT` (saiku-sql) runs the real `OssieQueryService.execute` path
  against a live H2 warehouse with the caller authenticated the way production does —
  Spring authorities on the `SecurityContextHolder`.
- `OssieRoleBypassIT` (saiku-sql, saiku#2526) proves the physical-column bypass closed
  end to end: a caller denied `email` is refused for `EMAIL_ADDRESS` in `rows`, in a
  filter with and without `dataset`, and in `sorts`, over the live warehouse path,
  while the `ROLE_ADMIN` window still reads the field.
- `OssieFuzzIT` carries the fuzz-side half of the acceptance criteria: the Pharma
  fixture's `geography` dataset names two predicate roles, and every fuzz case runs
  twice — unrestricted, then as a caller holding both roles (a window that excludes
  half the fixture). The restricted run must be a strict row subset, never show a
  region outside the window, and leave shelves that never touch the restricted
  dataset byte-identical; hand-computed window totals pin the injected clause to the
  declared predicates.
- `saiku-ui/e2e/ossie-role-visibility.spec.ts` covers the UI half of the invariant
  with a mocked enforcing server: a restricted session renders the filtered schema
  tree and a strict row subset in the result grid, while an unrestricted session sees
  the full model.
