# Session summary

The handoff between one agent session and the next. `AGENTS.md` says *how* to
build, test and work in this repo; this file says *where the last session left
off* — what was in flight, what was learned that isn't in `AGENTS.md`, and what
to do first when you start.

Read it at the start of a session, and write to it at the end of one.

## When to write

- **End of any session that touched the repo** — especially one that was cut
  short: context ran out, a build went red, a wrong assumption was found, or
  you stopped mid-investigation. The interrupted sessions are the ones that
  cost the most when they are not written down.
- **Before handing work to a human or a different agent** — a CI failure you
  couldn't reproduce, a design question you couldn't answer alone, a branch
  that needs a decision.
- **After a correction** — if a human had to tell you how this repo works, the
  rule itself belongs in [`.claude/memory/corrections.md`](./memory/corrections.md)
  (in the same PR), and the *state you were in when it happened* belongs here.

Do **not** write an entry for a session that only read code and reported back.
If a session produced a diff, opened a PR, or left a question unanswered, it
gets an entry.

## How to write

Append one entry per session, **newest first**, under *Log* below, in this
shape:

```
## <YYYY-MM-DD> — <branch> — <one-line outcome>
**Was doing:** <what the session was working on, and its state at the end: shipped,
handed off, or abandoned mid-edit>
**Now:** <what the next session should do first — a command to run, a file to
read, a question to answer>
**Watch out:** <the trap, dead end, or wrong assumption that cost time, one or
two lines. Omit the line if there wasn't one.>
**Refs:** <issue / PR / branch / file, if any>
```

Rules that keep the file useful rather than a wall of text:

- **State, not narrative.** "Was doing" records where the work is, not a
  step-by-step account of how it got there — `git log` has that.
- **Uncommitted work is the headline.** If a session left a dirty tree, say so
  in the first line and name the files. A half-done edit picked up by a later
  `git checkout -b` has silently corrupted work before; don't be the one that
  causes it again.
- **Keep it short.** Four lines is a good entry. If an entry needs more, the
  detail belongs in a plan under `docs/plans/`, an issue, or a PR description —
  link it instead of inlining it.
- **Cap the log at the last ~10 entries** and delete the oldest. A session
  summary is a hand-off note, not a history; anything that still matters a
  month later belongs in `AGENTS.md` (durable conventions), in
  `.claude/memory/corrections.md` (things agents got wrong), or in `CHANGELOG.md`
  (user-visible changes).
- **Prune on read.** If an entry describes work that has since landed or been
  thrown away, delete it in the same PR that lands or discards that work. A log
  of finished work is noise.
- **Link, don't copy.** A path, an issue number, or a branch name is enough;
  pasted diffs and full error logs rot immediately.

## Checkpoint variant

If a session ends because work is genuinely mid-flight — uncommitted edits, a
red build, an unanswered design question — write the same entry as a
**checkpoint** instead: keep only the newest entry, replace it on the next
session rather than appending, and say plainly in `Now:` what the next session
picks up. That is the only case where an older entry is superseded instead of
pushed down; normal sessions append and the history stays useful.

---

## Log

## 2026-12-28 — feature/2585-mcp-tool-confirmation — saiku#2585 implemented, PR opened
**Was doing:** implemented MCP tool confirmation for model-chosen outbound calls: MCP_TOOL_PENDING park + approve/decline endpoints, preTrusted escape hatch, modelChosen audit entries, ChainConfig/ChainRun extraction of the chained loop. Spec-first (acceptance/2585, red on development, green on head). PR opened against development.
**Now:** watch CI — this session had NO local JDK/Maven, so nothing Java was compiled or run locally; only `node check.mjs` and textual verification. Run `mvn -pl saiku-core/saiku-service,saiku-core/saiku-web -am test` on the branch if CI reds, and expect `mvn spotless:apply` may reformat the new files.
**Watch out:** the chained loop was refactored (AiAskService#continueChain) — the pre-existing `mcpToolCallIsDispatchedFedBackAndNeverTouchesCellsetDigest` test now registers its fixture server preTrusted, since the default posture parks model-chosen calls.
**Refs:** saiku#2585, acceptance/2585, docs/MCP-OUTBOUND.md.

## 2026-11-30 — feature/1428-model-ide-branch-preview — PR #2630 review rework
**Was doing:** exposed the model-diff record helpers in JSON with a response serialization test, kept Compare available on a saved file, and synced the saved pane after Save. UI check, 2,740 Vitest tests, lint, build and TypeScript compilation passed locally.
**Now:** check PR #2630 CI for the Java response test and the two Compare browser paths after the push.
**Watch out:** this host has no Java or Maven executable; Chromium cannot launch because `libglib-2.0.so.0` is missing, so those tests need CI verification.
**Refs:** #1428, PR #2630

## 2026-11-29 — feature/1428-model-ide-branch-preview — PR #2630 UI CI rework
**Was doing:** gave the Monaco diff host a definite height, fixed the Model IDE's startup URL/selection race, and strengthened the Playwright compare and Ossie completion checks. UI check, 2,740 Vitest tests, lint and build pass locally.
**Now:** check PR #2630's `ui` CI job after the rework push, especially the seven Model IDE browser tests.
**Watch out:** local Chromium cannot launch because `libglib-2.0.so.0` and other browser libraries are missing; the focused Playwright run stops before any test executes.
**Refs:** #1428, PR #2630

## 2026-11-26 — feature/1428-model-ide-branch-preview — Model IDE branch preview
**Was doing:** wired the Model IDE's remaining #1428 slice: "Preview changes" diffs the edited buffer against the saved copy via the existing `POST /rest/saiku/admin/model/diff` endpoint (no backend change — its `content` sides were built for this), rendered as new/removed/renamed cubes + broken references; "Compare" swaps in a side-by-side Monaco diff (`MonacoDiffEditor.svelte`); retired the old Admin › Schemas upload modal with a deprecation banner pointing at the IDE. New pure modules `branchPreview.ts` + `modelDiff.ts` with Vitest coverage; mocked-backend e2e added for preview/compare (NOT run locally — Chromium cannot launch here, no `libglib-2.0.so.0` and no root).
**Now:** open PR against development; watch the `ui` CI job for the new browser tests, and the `spec-first` detect (no spec shipped — issue 1428 predates the acceptance cutoff 2181, same as PRs #2061/#2490).
**Watch out:** a reviewer may want the issue's original overlay shape (`POST /admin/model-ide/preview` with a temporary saiku-home) instead of the diff-endpoint approach; the PR body explains why the diff service answers the same acceptance criterion without a second home or live-connection churn.
**Refs:** #1428, #1434

## 2026-11-30 — feature/e2e-ossie-refresh-flake-2632 — PR #2633 opened, flaky model-ide e2e root-caused and fixed
**Was doing:** shipped. Root cause of the #2632 flake was not the test's timing: `onMount` read the `?open` deep-link only after `loadAll()` resolved, so a selection made while the load was in flight (the e2e's click) was replayed after the load — a second `/discover/…/ossie-model` request, hence `modelRequests ['A','A','B','A']`. Fixed by capturing the param before the first await; spec-first in `acceptance/2632/` (red on base, green on head); e2e passes `--repeat-each=20`.
**Now:** nothing pending — wait for CI/review on PR #2633.
**Watch out:** the failing run's error (`toEqual` on `modelRequests`) pointed away from the issue's own hypothesis ("asserts before the catalogue refresh lands"); reproduce locally before trusting it. Also: `npm install-scripts approve esbuild core-js` is needed before any build on this host (npm 11 allowScripts blocks their postinstalls), and the Playwright browser needs `LD_LIBRARY_PATH` + `FONTCONFIG_FILE` pointing at user-extracted Debian libs (no sudo here).
**Refs:** saiku#2632, PR #2633, `saiku-ui/src/routes/admin/model-ide/+page.svelte`, `acceptance/2632/`.

## 2026-11-25 — feature/2459-ci-secret-lifecycle-gate — PR #2494 base conflict rework
**Was doing:** merged current development into the PR branch, retaining both sides of the corrections and session entries; the credential gate remains unchanged.
**Now:** check PR #2494 CI after the push, especially the Python scripts and acceptance gate.
**Watch out:** local Maven verify stops before compilation because GitHub Packages returns 401 for Mondrian and olap4j; the Python and acceptance suites pass.
**Refs:** #2459, PR #2494

## 2026-11-25 — feature/2459-ci-secret-lifecycle-gate — PR #2494 review rework
**Was doing:** merged development and restored detection of non-redirect credential writes, PR-tree switches, and npm config writes with regression fixtures.
**Now:** check PR #2494 CI on the pushed head; the Python suite and acceptance command pass locally.
**Refs:** #2459, PR #2494

## 2026-11-25 — feature/2547-redact-connection-error-logs — PR #2594 base merge
**Was doing:** merged current development into the existing PR branch and retained its earlier redaction fixes and tests.
**Now:** check PR #2594 CI after the push, especially the Maven suites and acceptance spec.
**Watch out:** local dependency resolution stops at GitHub Packages HTTP 401.
**Refs:** #2547, PR #2594

## 2026-11-25 — feature/2599-sql-workbench-scroll-ds-info — PR #2609 overlap rework
**Was doing:** merged current development, kept #2610's scroll implementation and test, removed this PR's duplicate scroll code and test, and retained datasource info, table-list, and topbar coverage.
**Now:** check PR #2609 CI after the push, especially Java compilation and the focused SQL workbench browser tests.
**Watch out:** local Maven stops before compilation on GitHub Packages 401; Chromium lacks `libglib-2.0.so.0` here. UI check, 2,732 Vitest tests, lint, build, and Java Spotless pass.
**Refs:** #2599, PR #2609, PR #2610

## 2026-11-25 — feature/share-bind-content-2536 — PR #2565 CI fixture rework
**Was doing:** wired valid share-token store records into the older dashboard and notebook resource tests after CI reported 409 instead of their expected 200/404 responses.
**Now:** check PR #2565 CI on the pushed head for the Java tests and Docker image job.
**Watch out:** local Maven stops before compilation on GitHub Packages 401; the previous Docker job hit Maven Central 429 while downloading the telemetry agent.
**Refs:** #2536, PR #2565

## 2026-11-24 — fix/2541-named-set-expression-validation — PR #2593 review rework
**Was doing:** closed the named-set name injection and hierarchy-navigation PII gaps, corrected acceptance C3 to use seeded FoodMart, and added regression tests.
**Now:** check PR #2593 CI after the rework push, especially acceptance C3 and `AiSchemaConverterTest`.
**Watch out:** local Maven tests stop before compilation: GitHub Packages returns 401 for Mondrian and olap4j; Spotless and static checks pass.
**Refs:** #2541, PR #2593

## 2026-11-24 — feature/2459-ci-secret-lifecycle-gate — trusted checkout rework
**Was doing:** tightened PR #2494's trusted-base detection to require the base SHA as the full checkout ref and added regression fixtures for comment, path-only, and checkout-action cases.
**Now:** check PR #2494 CI after the push; the Python script suite and acceptance check pass locally.
**Refs:** #2459, #2494
## 2026-11-24 — feature/2535-rest-body-size-limits — PR #2566 review rework
**Was doing:** formatted the REST body filter test and corrected the operator guide; local Spotless, licence, and static acceptance checks pass. Maven service/web tests stop at GitHub Packages 401 before compilation.
**Now:** check PR #2566 CI on the rework commit for the full build and Java tests.
**Watch out:** local JDK 22 and Maven are available under `/data/agents/quality/.tools/`, but private package dependencies do not resolve with this workspace's credentials.
**Refs:** #2535, PR #2566

## 2026-11-24 — feature/2540-mcp-ai-audit — PR #2563 review rework
**Was doing:** merged current development into the PR branch, retaining both session-summary entries, and added assertions for the MCP validation error's `status`, `field` and `available` fields.
**Now:** check PR #2563 CI after the push, especially the JDK 22 build and the focused MCP audit tests.
**Watch out:** the local Maven test run stops before Java compilation because GitHub Packages returns 401 for Mondrian and olap4j; the acceptance script and Spotless pass.
**Refs:** #2540, PR #2563

## 2026-11-24 — feature/scim-grantable-roles — PR #2564 review rework
**Was doing:** moved user PUT group-policy validation before every user write and fixed the SCIM test file's Spotless violations; added a regression test for unchanged username, email, and enabled state.
**Now:** check PR #2564 CI after the push for Java compilation and tests.
**Watch out:** local Spotless passes, but Maven tests stop before compilation because GitHub Packages returns 401 for private dependencies.
**Refs:** #2537, PR #2564

## 2026-11-24 — feature/passthrough-cache-identity — PR #2575 identity-key test rework
**Was doing:** added real `SecurityAwareConnectionManager.identityKey` and `ThinQueryService` call-chain tests for #2538; clarified unresolved-query cache reuse in the PR description.
**Now:** check PR #2575 CI for the new Java tests; local Maven stops before compilation because GitHub Packages returns 401 for Mondrian and olap4j artifacts.
**Refs:** #2538, PR #2575, `SecurityAwareConnectionManagerIdentityKeyTest`

## 2026-11-24 — feature/2524-unauth-401-no-session — PR #2560 formatting rework
**Was doing:** matched the two launcher test files to Spotless's CI diff; the prior CI run passed both affected test classes but failed at formatting.
**Now:** check PR #2560 CI for the rework commit; local Java and Maven are unavailable in this workspace.
**Refs:** #2524, PR #2560


## 2026-11-24 — feature/2526-ossie-role-bypass — PR #2552 review rework
**Was doing:** fixed the unqualified-filter physical-column collision, typed sort/fact validation, and consistent query-door error bodies on the existing PR branch.
**Now:** check PR #2552 CI after the push; its JDK 22 build must verify Java compilation and tests.
**Watch out:** local focused Maven tests stop before compilation because private GitHub Packages dependencies return 401; Spotless and acceptance checks pass.
**Refs:** #2526, PR #2552

## 2026-11-24 — fix/2544-csv-header-quote-escape — PR #2573 acceptance gate rework
**Was doing:** added the missing executable acceptance spec for the CSV header quote-escaping fix; the PR branch merges cleanly with development.
**Now:** check PR #2573 CI on the pushed commit, especially the acceptance convention and red-on-base proof.
**Watch out:** this workspace has Node but no Java or Maven, so the launcher build and Java tests require CI.
**Refs:** #2544, PR #2573, acceptance/2544/spec.json

## 2026-11-12 — fix/2322-ossie-ai-policy-gate — PR #2355 formatting rework
**Was doing:** fixed the async role test fixture's Spotless violation; local Spotless and licence checks pass, but focused Maven tests stop during dependency resolution with GitHub Packages 401.
**Now:** use the latest PR #2355 CI result to verify the full build and focused tests; no local edits remain after the rework push.
**Refs:** #2322, PR #2355

## 2026-11-10 — feature/1393-role-security-verification — fuzz + E2E coverage for #1393
**Was doing:** shipped the two remaining acceptance-criteria tests for the Ossie role security (row-predicate fuzz cases in OssieFuzzIT with a two-role restricted pass + hand-computed window totals, and a mocked-backend Playwright spec `ossie-role-visibility.spec.ts` with per-caller fixture overrides).
**Now:** watch PR CI — the Java side could not compile locally: the hive token has no `read:packages` scope (GitHub Packages returns bare 401 for `bi.saiku.ossie:ossie-sql:0.1.0` and `avatica-server:1.28.0.jar`), so CI is the first compile pass. Prettier + `tsc --strict` on the e2e files pass locally; Chromium cannot launch here (missing libglib-2.0.so.0).
**Watch out:** a local JDK 22 + Maven 3.9.12 were installed under `/home/dev/tools/` this session — they are NOT on the default PATH; export JAVA_HOME and PATH before any mvn run.
**Refs:** #1393, PR against development (prior enforcement: #2057)

## 2026-10-11 — UI coverage reports for #2196
**Was doing:** added opt-in Vitest LCOV, source-map-remapped mocked-browser LCOV, provenance, and a per-line comparison command.
**Now:** run the mocked Chromium coverage command in CI; local Chromium cannot launch because libglib-2.0.so.0 is missing.
**Refs:** #2196

## 2026-10-07 — feature/ai-surface-hardening-1918 — merged development for PR #2070
**Was doing:** merged development at 4fb7b66c1, preserving the earlier CI fix and the base's describe-query/member-property changes; then fixed two PII-test fixtures flagged by CI to use the three-argument SimpleCubeElement constructor.
**Now:** check PR #2070 CI after the test-fixture push; the local Maven reactor cannot resolve GitHub Packages artifacts (401), while the isolated SMTP and cost-budget tests passed.
**Refs:** #1918, #2070

## 2026-10-07 — feature/1987-export-destination-spi — merged development for PR #2080
**Was doing:** merged development, retaining both export delivery and webhook digest wiring, corrected the export test stub's `createQuery` return type, and fixed a null-data test helper exposed by CI.
**Now:** check PR #2080 CI; local focused Maven tests stop at GitHub Packages 401 before compilation, while Spotless and XML parsing pass.
**Refs:** #1987, #2080
## 2026-10-07 — fix/1949-terminal-catchall — merged latest development for PR #2078
**Was doing:** resolved the session-summary conflict, retaining both branches' entries; development's seeded IT harness and this PR's security XML and dispatcher guard are preserved.
**Now:** check PR #2078 CI, especially TerminalCatchAllIT and LoginJspIT, after the merge push.
**Watch out:** local JDK 22 and Maven are available, but the focused build stops before compilation because private GitHub Packages dependencies return 401.
**Refs:** #1949, #2078

## 2026-10-06 — fix/1949-terminal-catchall — merged development for PR #2078
**Was doing:** resolved the Spring Security XML conflict, keeping development's ant-matched public chains and XMLA changes alongside the PR's bare-path permits, dispatcher guard, and terminal catch-all.
**Now:** check PR #2078 CI after the push, especially TerminalCatchAllIT and RestNoneChainAuthIT.
**Watch out:** this environment has no Java or Maven, and the private olap4j artifact is absent from the local cache; only XML parsing and static security-chain checks ran locally.
**Refs:** #1949, #2078

## 2026-10-07 — feature/certified-query-catalog — merged development for PR #2064
**Was doing:** merged development, combined both increases to the Java test floors, and corrected the certified resource test's ask request and response type assumptions after CI feedback.
**Now:** check PR #2064 CI; this workspace has no Java or Maven installation, so the Java build must run in CI.
**Refs:** #1430, #2064
## 2026-10-07 — feature/910-dashboard-narrative-summary — merged latest development for PR #2049
**Was doing:** merged development into the existing PR branch, retaining both AI API documentation sections and all changelog entries; preserved the earlier Spotless and Prettier fixes.
**Now:** check PR #2049 CI after the push; local UI checks passed, but Java/Maven are absent from this workspace.
**Watch out:** preview lifecycle CI reported an unreachable preview host on port 22; that is an external host/ACL issue, not a source test failure.
**Refs:** #910, #2049
## 2026-10-07 — feature/mdx-workbench — merged development for PR #2054
**Was doing:** merged development at 4fb7b66c1, retaining every changelog entry; UI check, tests, lint, and build passed.
**Now:** monitor PR #2054 CI after the push.
**Refs:** #1106, #2054
## 2026-10-07 — feature/1427-semantic-layer-sync — merged development for PR #2062
**Was doing:** merged development at 4fb7b66c1, keeping the semantic export guidance and both newer AGENTS.md entries; the exporter tests and Spotless passed.
**Now:** check PR #2062 CI after the push; local Maven test could not resolve private GitHub Packages dependencies (HTTP 401).
**Refs:** #1427, #2062
## 2026-10-07 — feature/1393-ossie-role-security — merged development for PR #2057
**Was doing:** merged development at 4fb7b66c1, retained every changelog entry, applied Spotless formatting, and fixed the 403 response that leaked a datasource name in CI.
**Now:** check PR #2057 CI after the fix; local Maven verification cannot reach the authenticated GitHub Packages dependencies.
**Refs:** #1393, #2057
## 2026-10-07 — feature/measure-lineage-view — merged development for PR #2056
**Was doing:** merged development into the existing lineage branch, retaining both lineage and role-admin bean wiring.
**Now:** check PR #2056 CI after the push; local Java tests could not compile because GitHub Packages returned 401 for custom dependencies.
**Refs:** #1120, #2056
## 2026-10-07 — feature/1103-embed-chart-dashboard-split — merged latest development for PR #2051
**Was doing:** merged development at 4fb7b66c1, retaining every handoff entry; embed type check, lint, 71 focused tests, bundle builds, and package staging passed.
**Now:** check PR #2051 CI after the push.
**Refs:** #1103, #2051

## 2026-10-06 — feature/1103-embed-chart-dashboard-split — merged development for PR #2051
**Was doing:** merged development, preserving the PR's new embed tags and the base branch's updated iframe guidance in the quickstart; UI checks, lint, targeted tests, and embed bundle builds passed.
**Now:** check PR #2051 CI after the push.
**Refs:** #1103, #2051
## 2026-10-06 — feature/837-query2-returns-resolution — merged latest development for PR #2047
**Was doing:** merged development into the existing PR branch, preserving both session-summary entries and the earlier `firstRowset` CI fix.
**Now:** check PR #2047 CI after the push; this workspace has no JDK or Maven.
**Refs:** #837, #2047

## 2026-10-05 — feature/837-query2-returns-resolution — merged development for PR #2047
**Was doing:** merged development, retaining the base branch's uniform access-denied handling and the PR's Query2 `returns=` caption resolution; updated tests for the new `firstRowset` signature after CI found a compile error.
**Now:** check PR #2047 CI after the push; local Maven tests could not run because this environment has no JDK or Maven.
**Refs:** #837, #2047
## 2026-10-07 — feature/1107-sql-workbench — merged development for PR #2053
**Was doing:** merged development at 4fb7b66c1, retained all changelog entries, combined test floors, and corrected the SQL workbench JDBC `Long` assertion identified in PR comments.
**Now:** check PR #2053 CI after the push; local Java tests could not run because this environment has no JDK.
**Refs:** #1107, #2053
## 2026-10-07 — feature/scim-2-provisioning — merged development for PR #2065
**Was doing:** merged development at 4fb7b66c1, kept SCIM wiring alongside the base security chains and all changelog entries, and formatted the privileged-role guard and test.
**Now:** check PR #2065 CI after the push; local focused Maven tests stopped before compilation because GitHub Packages returned 401 for required artifacts.
**Refs:** #1438, #2065
## 2026-10-07 — feature/repository-hardening-followups — merged development for PR #2072
**Was doing:** merged development at 4fb7b66c1; the sole conflict was Java imports, resolved by retaining the base Path/Paths imports and this PR's Normalizer import.
**Now:** check PR #2072 CI after the push; local focused Maven tests stopped before compilation because GitHub Packages returned 401 for private Mondrian and olap4j dependencies. Spotless passed.
**Refs:** #1933, #2072
## 2026-10-07 — feature/1913-shared-ai-rate-limiter — merged development for PR #2083
**Was doing:** merged the latest development, retaining every changelog entry and both session summaries; fixed the test XML placeholder setup behind the CI wiring-test failure. The earlier limiter-budget and Spotless fixes remain.
**Now:** check PR #2083 CI after the push; direct limiter tests, Spring bean smoke test, and Spotless passed, but the Maven reactor stopped at a GitHub Packages 401 before compilation.
**Refs:** #1913, #2083
## 2026-10-07 — security/1914-query-timeout-result-limits — merged development for PR #2082
**Was doing:** merged development at 4fb7b66c1, retaining the cell-property columns and bounded Arrow allocator in the sole conflict.
**Now:** check PR #2082 CI; local focused Maven tests stop before compilation because GitHub Packages returns 401 for Mondrian and olap4j.
**Refs:** #1914, #2082

## 2026-10-06 — feature/823-drillthrough-firstrowset-toggle — merged latest development for PR #2042
**Was doing:** merged development at ccb56fa82, retaining both session-summary entries; UI check and build passed, but local Vitest stalled and Java/Maven are unavailable.
**Now:** check PR #2042 CI and review #822 backend overlap with merged PR #2043.
**Refs:** #822, #823, #2042, #2043

## 2026-10-06 — docs/mysql-calcite-dialect-1886 — merged development for PR #2067
**Was doing:** resolved the changelog conflict, retaining the PR's MySQL known issue and every development entry; the Mondrian docs and AGENTS.md guidance remain intact.
**Now:** check PR #2067 CI after the push; local Maven build was unavailable because Java and Maven are not installed.
**Refs:** #1886, #2067

## 2026-10-05 — feature/823-drillthrough-firstrowset-toggle — merged development for PR #2042
**Was doing:** merged development twice into PR #2042, retaining its drillthrough column discovery alongside the base branch's drillDown/drillUp API and safer Query2Resource error handling.
**Now:** check PR #2042 CI after the latest push; the first merge passed JDK, UI, and bundle CI, and local UI check, focused tests, build, and lint passed.
**Refs:** #822, #823, #2042

## 2026-10-05 — feature/arrow-cell-property-columns — merged development for PR #2046
**Was doing:** merged development, keeping both column-header member metadata and the PR's optional cell-property columns; Spotless passed.
**Now:** check PR #2046 CI after the push; local Maven tests stopped at a GitHub Packages 401 before compilation.
**Refs:** #828, #2046
## 2026-10-05 — feature/issue-776-hierarchy-drill — merged development for PR #2040
**Was doing:** merged development into PR #2040's branch, retaining the drill caret and the base branch's cell link action in CellsetTable.
**Now:** check PR #2040 CI, especially `Query2AdvancedIT`; the Java test could not run locally because GitHub Packages artifacts require credentials.
**Watch out:** preserve `seedQueryFromCellSet` and `setConsistent(false)` from the earlier CI fixes when editing the drill implementation.
**Refs:** #776, #2040

## 2026-09-28 — feature/2101-session-summary-artifact — added this file
**Was doing:** created the session-summary artifact for saiku#2101 (ACMM L3
`acmm:session-summary`) and referenced it from the *Agent resources* section of
`AGENTS.md`, alongside the corrections log and skills.
**Now:** nothing — the file ships empty of session history on purpose. Add the
first real entry at the end of your next session that touches the repo.
**Watch out:** a session summary that is written at the *start* of a session, or
written from the conversation rather than from `git status` / `git log`, records
what the agent remembers doing instead of what the tree actually contains. Check
the tree first.
**Refs:** #2101

## 2026-10-25 — info diagnostics access restriction — issue #2296
**Was doing:** restricted `/rest/saiku/info/diagnostics` to admins in the Spring URL chain and on the Jersey method, while retaining public `/info` and `/info/capabilities`. Added launcher integration coverage and updated the AI API documentation.
**Now:** review the security fix for #2296. XML parsing and security-rule ordering checks passed; the Java integration suite could not run locally because Java and Maven are absent.
**Refs:** #2296

## 2026-11-18 — fix/sql-capture-level-restore — SQL capture logger level lifecycle
**Was doing:** made `SqlCaptureProbe` share one raise/restore of the planner logger levels across overlapping probes (first open records and raises, last close restores), with a cleaner releasing a probe that is never closed. Added overlap tests for both close orders and for a logger that only an ancestor configures.
**Now:** opening fails closed on any `Throwable` (raise, attach, logger update, cleaner registration), and closing restores in a `finally`. Fault-injection tests cover each path, and reflection tests keep the appender and release action static with no path back to the probe, which the cleaner depends on. A logger whose restore fails is retried at the next cycle with its recorded level.
**Watch out:** an open PR also edits this class's event filter; this change only touches the level lifecycle and the appender's fields.

## 2026-11-24 — feature/2526-ossie-role-bypass — PR #2552 CI rework
**Was doing:** traced the failing acceptance job to spec #2442, which rejected the new `saiku-service` test floor of 595 solely because its regex accepted floors in the 580s. Updated the spec to parse the floor as a number and require at least 582.
**Now:** check PR #2552 CI after the push. Acceptance specs #2442 and #2526, all 53 acceptance runner tests, and a lower-floor rejection check passed locally.
**Watch out:** this workspace has no Java or Maven executable, so the Java build and tests need CI verification.
**Refs:** #2442, #2526, #2552

## 2026-11-24 — fix/2543-oauth-audience-role-mapping — acceptance proof for PR #2574
**Was doing:** added `acceptance/2543` to prove the OAuth audience, explicit role mapping, and session-context requirements that the existing PR implements. The command spec passes on the PR head and fails on the current development base; there is no merge conflict.
**Now:** check CI after the push. Local focused Maven tests stopped before compilation because GitHub Packages returned 401 for private Mondrian and olap4j artifacts.
**Refs:** #2543, #2574

## 2026-11-24 — feature/2459-ci-secret-lifecycle-gate — PR #2494 review rework
**Was doing:** covered scalar `on: pull_request`, `github.token`, `permissions: write-all`, explicit Maven settings paths, and `.npmrc` in the credential-lifecycle gate, with fixtures for each review case. The latest development tip merged cleanly in a dry run, so no base merge was needed.
**Now:** check PR #2494 CI after the push. The Python script suite and acceptance spec passed locally.
**Refs:** #2459, #2494
## 2026-11-24 — feature/2599-sql-workbench-scroll-ds-info — PR #2609 CI rework
**Was doing:** fixed the SQL result grid's flex shrink so the page reaches its pager, bounded the grid's own scrolling to keep headers sticky, and strengthened the Playwright scroll assertions.
**Now:** check PR #2609 CI after the push; local Chromium cannot launch because this host lacks `libglib-2.0.so.0`, and focused Maven tests stop at GitHub Packages 401 before compilation.
**Refs:** #2599, #2609
