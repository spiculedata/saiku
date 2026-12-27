# Corrections log

Conventions and facts that a maintainer has had to correct an AI agent on, and that `AGENTS.md` doesn't already cover. Every agent should read this before starting work (see *Agent resources* in `AGENTS.md`).

**Adding an entry:** when a maintainer corrects you on something not covered here or in `AGENTS.md`, append an entry in the same PR, newest first, in this shape:

```
## YYYY-MM-DD — <area>: <one-line rule>
<What the agent got wrong, and the correct behaviour.>
**Why:** <the mechanism or reason, so the rule can be applied to cases it doesn't name>
**Source:** <issue / PR / commit, if any>
```

A promoted entry has the same shape plus `**Status:** promoted`, `**Supersedes:** <original heading>` and `**Promoted to:** <file#section>`.

**Keep it short:** if an entry applies broadly, promote it into `AGENTS.md` (or the relevant skill) and append a superseding entry with `**Status:** promoted`; do not edit or delete the original. Delete only entries that stop being true.

---

## 2026-11-30 — Model diff: verify the JSON that Jackson actually emits
When UI code uses helper methods on Java records, annotate those methods for JSON output or derive their values from record components. Serialize a real response in a Java test and check every UI field.
**Why:** Jackson serializes record components, but ordinary helper methods such as `path()` and `describe()` are absent from the response even when UI mocks include them.
**Source:** PR #2630 review of #1428

## 2026-11-30 — Feature toggles: persist and load the same grant schema
When saving feature grants, round-trip the JSON through a new registry instance. Treat an existing unreadable or malformed config as denied for non-admins, and serialize each admin read-modify-write with its audit entry.
**Why:** A mismatched writer and loader silently reopened restricted features; a corrupt file did the same, and concurrent updates could overwrite each other or stall on an unreleased audit lock.
**Source:** PR #2619 review of #2618

## 2026-11-25 — CI credential gate: track non-redirect credential writes
When tracking credential files by path, include `tee`, in-place edits, and script writes that name `settings.xml` or `.npmrc`; keep explicit custom paths so later Maven `-s` and `rm` steps are modeled.
**Why:** redirect-only tracking let a later PR-controlled build read a token written by common commands while the gate reported no finding.
**Source:** PR #2494 review of #2459

## 2026-11-25 — SQL workbench: reconcile separately merged issue criteria
Before updating a PR that spans several acceptance criteria, check whether another PR has already landed one of them. For #2599, preserve #2610's C1 scroll implementation on `development` and keep #2609 focused on its remaining datasource work.
**Why:** carrying both scroll implementations through a base merge creates conflicting containers and duplicate browser coverage.
**Source:** PR #2609 maintainer feedback; merged PR #2610

## 2026-11-24 — AI named sets: validate names and reachable PII levels
Treat both `namedSets[].name` and `expression` as untrusted MDX inputs. Validate names as identifiers before writing `WITH SET`; reject references to a hierarchy containing a PII level, since navigation can reach that level without naming it literally. Reject string-to-MDX functions that hide references in quoted text.
**Why:** a name could inject a calculated `MEMBER` even after expression validation, while hierarchy navigation and `StrToSet` bypassed literal level matching.
**Source:** PR #2593 review of #2541

## 2026-11-24 — CI security gates: test ordinary workflow and credential spellings
When a gate parses GitHub Actions, cover scalar and mapping `on:` triggers, both `secrets.GITHUB_TOKEN` and `github.token`, `permissions: write-all`, and credential files supplied through tool flags or `.npmrc`.
**Why:** a gate that recognizes only one valid spelling can pass while an equivalent credential-bearing PR build runs.
**Source:** PR #2494 reviews of the #2459 credential-lifecycle gate

## 2026-11-24 — Mondrian errors: redact parsed password values through the next field
Mondrian's connection error writes parsed values without Saiku's connect-string quoting. Treat `JdbcPassword=` as a raw value ending at the next `; Key=` field boundary; spaces, `;` without a following key, `&`, and quotes can all be part of the password.
**Why:** stopping at the first whitespace or punctuation leaks the remainder of a supported password.
**Source:** PR #2594 review of #2547

## 2026-11-24 — Model IDE: exercise the page's buffer and completion paths
Use one buffer-key function at every page read and write site, and only offer live Ossie completions for the currently selected datasource. Test the actual editor-to-upload path and datasource switches, including late model responses.
**Why:** a self-contained key helper test can pass while the page uploads stale XML, and a shared completion catalogue can show another datasource's names.
**Source:** PR #2490 review of #1428

## 2026-11-24 — SCIM user PUT: validate group grants before any user write
Check every requested group's role before changing the username, profile, email, or enabled state in a full user replace.
**Why:** a stale reserved or off-list group otherwise returns 400 after part of the PUT has persisted, leaving the IdP retrying a failed sync against changed data.
**Source:** PR #2564 review of #2537

## 2026-11-24 — Result-cache identity: test the real datasource decision
A stubbed identity fragment and source-text assertions did not test whether pass-through
datasources resolve to distinct caller identities. Add a Java test of the real
`SecurityAwareConnectionManager.identityKey` path, including datasource classification,
principal resolution, and unresolved names, when changing cache isolation.
**Why:** a refactor could restore cross-user cellset sharing while stub-based tests stay green.
**Source:** PR #2575 review for #2538

## 2026-11-24 — Ossie filters: resolve semantic names through their dataset and expression
Checking that an unqualified filter name is visible somewhere in the model is insufficient. Resolve it to one declaring dataset, reject ambiguity, and emit that dataset's mapped column expression.
**Why:** a bare quoted name can bind to a different table's hidden physical column and disclose values through filter results.
**Source:** PR #2552 review of #2526

## 2026-10-11 — Async work: session-scoped beans must be settled on the request thread
**Status:** promoted
**Supersedes:** 2026-09-28 — Async work: session-scoped beans must be settled on the request thread
**Promoted to:** AGENTS.md#conventions-specific-to-this-repo
The timeless rule now lives in AGENTS.md; this entry only records the promotion.
**Why:** it changes how every future agent writes executor hand-offs, and the failure only shows in CI.
**Source:** #2015, #2016

## 2026-10-11 — CI logs: `[ERROR]` lines from the UI build are not the failure
**Status:** promoted
**Supersedes:** 2026-09-28 — CI logs: `[ERROR]` lines from the UI build are not the failure
**Promoted to:** AGENTS.md#build-test-run
The timeless rule now lives in AGENTS.md; this entry only records the promotion.
**Why:** every agent that reads a red build log meets this noise.
**Source:** #2012, #2014

## 2026-10-11 — Merging: `gh pr merge` can silently do nothing
**Status:** promoted
**Supersedes:** 2026-09-15 — Merging: `gh pr merge` can silently do nothing
**Promoted to:** AGENTS.md#build-test-run (and the `cut-release` skill)
The timeless rule now lives in AGENTS.md; this entry only records the promotion.
**Why:** later steps (tagging, back-merges, deploys) otherwise run against the wrong commit.
**Source:** v4.6.x release

## 2026-09-28 — CI logs: `[ERROR]` lines from the UI build are not the failure
Maven prints `vite-plugin-svelte` compiler warnings (`state_referenced_locally`, `a11y_*`) and `npm warn EBADENGINE` as `[ERROR]` because they go to stderr. Grepping a failed CI log for `ERROR` surfaces pages of these and hides the real failure. Read the end of the log for the `Failed to execute goal` line, then search for `<<< FAILURE!`.
**Why:** a red build was nearly misdiagnosed as a Svelte problem when the actual failure was a launcher integration test.
**Source:** #2012, #2014

## 2026-09-28 — Async work: session-scoped beans must be settled on the request thread
Code that hands work to an executor thread (e.g. `AsyncQueryService`) and touches a session-scoped bean proxy (`thinQueryBean`, `olapQueryBean`, …) must obtain the session on the request thread before handing off. Propagating `RequestAttributes` alone isn't enough.
**Why:** once the HTTP request completes, Spring's `ServletRequestAttributes` can only create a session-scoped bean through an `HttpSession` it already cached. The failure ("Scope 'session' is not active for the current thread") is timing-dependent, so it passes locally and fails in CI.
**Source:** #2015, #2016

## 2026-09-15 — Merging: `gh pr merge` can silently do nothing
With a required check still pending, `gh pr merge` prints a "requirements not met" notice and leaves the PR open. After any merge, confirm it: `gh pr view <n> --json state` should say `MERGED`, and the base branch should have advanced. This matters most before tagging a release, where it once led to tagging the old commit.
**Why:** later steps (tagging, back-merges, deploys) otherwise run against the wrong commit.
**Source:** v4.6.x release; see `.agents/skills/cut-release/SKILL.md`

## 2026-08-16 — App Builder: chart-tile Sort and Top N work; don't "fix" the docs
Chart-tile **Sort categories** and **Top N** are applied client-side (`ChartTile.svelte` → `projectForChart()` in `$lib/dashboard/chartOptions.ts` → `applySortLimit()` from `$lib/charts/sortLimit`). The App Builder docs saying they're client-side, don't re-query, and persist with the tile are accurate.
**Why:** an older note claimed they were inert, and an agent nearly rewrote correct docs from it. Check the code before "correcting" docs.
**Source:** saiku#1797

## 2026-08 — Cube Designer: prefer host glue over editing shared components
The Cube/Schema Designer (`saiku-ui/src/lib/cube-designer/**`) is vendored into saiku-cloud too. Put OSS-specific behaviour in host glue (`oss-backend.ts`, the `routes/admin/cube-designer/` route). When a shared component must change, keep it portable so saiku-cloud can copy it verbatim, and change the `CubeDesignerBackend` seam only additively (new optional members).
**Why:** a change to a shared component that only works in OSS forks the two copies.
**Source:** saiku#1634

## 2026-08 — Local App Builder: "broken" tiles are usually configuration
On a local launcher, app tiles that all show a red "AI policy does not permit sending AGGREGATED_RESULT_VALUES" box mean the AI policy is at its default. Set `SAIKU_AI_POLICY=aggregated` (tiles query through the AI Query path). An empty app list on an existing `saiku-home` means the seed app wasn't staged: seed assets only stage on a fresh home, so copy `saiku-launcher/src/main/resources/seed/apps/foodmart-ops.saikuapp` into `saiku-home/repository/data/unknown/homes/admin/`.
**Why:** both look like application bugs and have sent agents debugging code that was fine.
