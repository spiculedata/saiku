# Mondrian (Spicule fork) + Calcite backend

Saiku runs on the Spicule fork of Mondrian, which ships a Calcite-based SQL
generation backend alongside the legacy code path. The Calcite backend is the
default in the fork and therefore the default in Saiku.

## Source + install

- Upstream: https://github.com/spiculedata/mondrian-saiku
- Published artifact: `pentaho:mondrian:4.8.1.34` on GitHub Packages
  (`https://maven.pkg.github.com/spiculedata/mondrian-saiku`). The Saiku root
  pom registers this repo; you need a `<server id="github-mondrian-saiku">`
  entry in `~/.m2/settings.xml` with a GitHub username + PAT
  (scope: `read:packages`) for Maven to authenticate the download.
- Local builds against an unreleased Mondrian change: clone the repo and
  `mvn -DskipTests clean install` to populate `~/.m2`; Maven prefers the
  local cache over remote resolution.

## Backend selection

- Default: `calcite` (set by the fork, no Saiku config required).
- Force legacy: `-Dmondrian.backend=legacy`.

The legacy backend is still useful for databases where the Calcite dialect
mapping is incomplete.

### Dialect coverage — read this before claiming a database "is supported"

Coverage is **tiered**, and the tiers are not equivalent. Earlier
revisions of this file listed one flat set of supported databases; that was
wrong, and it is what made saiku#1886 look like a Saiku bug when it is a
fork bug.

**Tier 1 — hand-curated in `CalciteDialectMap.forProductNameOrNull()`.**
These keep their product dialect and only have identifier quoting forced on:

H2, HSQLDB, PostgreSQL, DuckDB, Redshift, Hive, Trino, Exasol, Spark,
Phoenix, LucidDB, BigQuery.

**Tier 2 — Calcite auto-detect, wrapped in `forceQuoting()`.** Every other
product Calcite recognises (MySQL / MariaDB, Oracle, Microsoft SQL Server,
DB2, Vertica, ClickHouse, Snowflake, …) resolves to a Calcite
`MysqlSqlDialect` / `OracleSqlDialect` / … which `forceQuoting()` then
discards: it rebuilds a bare `org.apache.calcite.sql.SqlDialect` and copies
only product name, null collation and conformance, forcing `"` quoting. The
product dialect's own unparse is **not** inherited (the Calcite context
`getContext()` is not public in 1.41), so a Tier-2 database gets ANSI
double-quoted identifiers and the ANSI default for the rest of the emission
— on MySQL 8.3 that surfaces as a bare `SQLSyntaxErrorException` on
generated SQL (saiku#1886). It also means `dialect="mysql"`-specific
emission in the *legacy* `SqlQuery` builder is untouched; only the Calcite
planner's physical SQL is affected.

**Tier 3 — unknown to Calcite.** `forDataSource()` returns `null`, emits a
one-shot WARN on both the logger and `System.err`, and the datasource falls
back to the legacy Mondrian SQL builder. Calcite cross-DB features
(translator coverage, `LIMIT n` emission, MV rewrite) are inactive for that
datasource only; other datasources keep the Calcite backend.

Extending `mondrian.calcite.CalciteDialectMap` — adding a Tier-1 entry, not
Tier 2 — is the path for further dialect coverage.

### Known defect: MySQL / MariaDB on the Calcite path (saiku#1886)

Reported against `pentaho:mondrian:4.8.1.33`/`.34` on MySQL 8.3. Two
independent causes, **both of them in `spiculedata/mondrian-saiku`, not
here** — Saiku only consumes the published `pentaho:mondrian` artifact, so a
fix requires a new fork build and a `saiku-bom` version bump here.

1. A `<View>` whose SQL uses MySQL's JSON operators (`->>`, `->`) fails to
   parse on the Calcite path with `ParseException: Encountered "->"`, even
   when the view is declared `dialect="generic"` and the statement will be
   executed by MySQL, not by Calcite.
2. `forceQuoting()` strips the auto-detected product dialect, so generated
   SQL carries ANSI `"` quoting and `NULLS LAST` that MySQL rejects.

Workarounds until a fork build carries the fix:

- `-Dmondrian.calcite.strict=false` — lets the parse failure fall back to
  the legacy builder instead of propagating. It is global and blunt (it
  relaxes *every* Calcite failure, not just this statement), so prefer the
  fork fix over carrying it.
- `-Dmondrian.backend=legacy` — routes the whole datasource back to the
  legacy SQL builder. The user-side workaround of patching
  `CalciteDialectMap` to return `null` for `mysql` is equivalent to this for
  that datasource.

Tracking: saiku#1886 (Saiku side), reported to the fork maintainer.

## Classpath impact

Un-excluding Calcite from `saiku-webapp/pom.xml` means the runtime classpath
now carries:

- `org.apache.calcite:calcite-core:1.42.0` (saiku#1664: bumped from 1.41.0 for
  CVE-2026-46718 / GHSA-c2rv-hwqm-wjpg)
- `org.apache.calcite:calcite-linq4j:1.42.0` (force-aligned to core via the
  saiku-bom pin; the mondrian fork still declares 1.41.0 transitively)
- `org.apache.calcite.avatica:avatica-core:1.28.0`
- `org.apache.calcite.avatica:avatica-metrics:1.28.0`
- `com.google.guava:guava:33.4.8-jre` (pinned; Calcite requires a newer API
  than Mondrian's historical Guava 18.0).
- `eigenbase:eigenbase-{properties,xom,resgen}` pinned to the versions
  available in Maven Central (Calcite's declared 1.1.4 of eigenbase-properties
  is not published; mediation picks the older version but the descriptor POM
  still has to resolve).
- `com.google.protobuf:protobuf-java:3.25.8` pinned. Avatica 1.27 needs
  protobuf 3.x (for `GeneratedMessageV3`); a transitive chain via
  `saiku-olap-util -> serenity-bdd -> operadriver` drags in 2.4.1, which
  would otherwise win Maven's nearest-wins mediation.

## Tests

Saiku's test suite uses an H2-backed FoodMart fixture and now runs against
the Calcite backend (H2 is mapped in `CalciteDialectMap`). No backend opt-out
is required.

## Ops notes

- Fat-jar: `mvn -pl saiku-launcher -am clean package -DskipTests` (after the
  Mondrian fork is installed).
- Fat-jar verification:

  ```
  unzip -p saiku-launcher/target/saiku-*.jar webapp/saiku.war | \
    unzip -l /dev/stdin | grep -iE 'calcite|guava'
  ```

  Expect `calcite-core`, `calcite-linq4j`, `guava-33.4.8-jre`.

- JDBC `ServiceLoader`: Calcite ships `META-INF/services/java.sql.Driver`
  inside `calcite-core`. Nothing in Saiku autowires it; if you ever see a
  stray Calcite JDBC URL resolved in place of H2, prefer explicit
  `Class.forName(...)` registration.
