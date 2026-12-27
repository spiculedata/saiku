// The acceptance spec for spiculedata/saiku#2583, run by
// `node .github/scripts/acceptance-runner.mjs run --dir acceptance/2583`.
//
// #2583 is a service-internal security policy change: the breach (a caller whose authority maps to
// a Mondrian role through a lookup datasource's security.mapping could run raw SQL against the
// underlying tables, where that role's cube and member restrictions do not apply) has no
// observable REST difference on the FoodMart demo datasources, which carry no datasource security.
// The contract is therefore asserted in the source of SqlWorkbenchService, the operator
// documentation and SqlWorkbenchServiceTest (the same pattern acceptance/2394 and 2532
// established); the behavioural half is the JUnit suite, run by `mvn verify`, which this spec
// requires to ship. Exit non-zero on the first broken clause, with the reason on stderr.

import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const root = join(here, '..', '..');
const read = (...parts) => readFileSync(join(root, ...parts), 'utf8');

const service = read(
  'saiku-core',
  'saiku-service',
  'src',
  'main',
  'java',
  'org',
  'saiku',
  'service',
  'sqlworkbench',
  'SqlWorkbenchService.java',
);
const connection = read(
  'saiku-core',
  'saiku-service',
  'src',
  'main',
  'java',
  'org',
  'saiku',
  'datasources',
  'connection',
  'ISaikuConnection.java',
);
const roleSecurityDoc = read('docs', 'ROLE-SECURITY.md');
const workbenchDoc = read('docs', 'SQL-WORKBENCH-API.md');
const tests = read(
  'saiku-core',
  'saiku-service',
  'src',
  'test',
  'java',
  'org',
  'saiku',
  'service',
  'sqlworkbench',
  'SqlWorkbenchServiceTest.java',
);

const failures = [];
const claim = (id, fn) => {
  try {
    fn();
  } catch (err) {
    failures.push(`${id}: ${err.message}`);
  }
};

// C1 — the chosen policy (explicit raw-SQL grant, deny otherwise) is documented for operators and
// users, including how Mondrian restrictions relate to workbench SQL and how to migrate.
claim('C1', () => {
  assert.match(
    connection,
    /SECURITY_SQL_GRANT_KEY\s*=\s*"security\.sqlGrant"/,
    'the raw-SQL grant has a single named datasource property, security.sqlGrant',
  );
  assert.match(
    roleSecurityDoc,
    /security\.sqlGrant/,
    'docs/ROLE-SECURITY.md documents the security.sqlGrant datasource property',
  );
  assert.match(
    workbenchDoc,
    /security\.sqlGrant/,
    'docs/SQL-WORKBENCH-API.md documents the lookup workbench policy and the security.sqlGrant opt-in',
  );
  assert.match(
    workbenchDoc,
    /Mondrian[^.]*cube[^.]*member|cube and member restrictions/i,
    'the workbench documentation states that the mapped Mondrian role\u2019s cube and member restrictions do not apply to workbench SQL',
  );
  assert.match(
    workbenchDoc,
    /[Mm]igrat|existing deployments|upgrade/i,
    'the workbench documentation tells administrators of existing lookup datasources how to migrate',
  );
});

// C2 — without security.sqlGrant=true a lookup datasource is refused for every non-admin caller,
// including one the security.mapping admits, before any JDBC connection is opened.
claim('C2', () => {
  // The grant is read inside the workbench's own decision, after the mode dispatch, and a missing
  // grant refuses.
  assert.match(
    service,
    /isWorkbenchAccessible[\s\S]{0,1200}?SECURITY_SQL_GRANT_KEY/,
    'the workbench decision reads the explicit raw-SQL grant from the datasource properties',
  );
  assert.match(
    service,
    /isWorkbenchAccessible[\s\S]{0,1400}?SECURITY_SQL_GRANT_KEY[\s\S]{0,600}?return false/,
    'a lookup datasource without security.sqlGrant=true is refused — the grant is required, not implied by security.mapping',
  );
  // The refusal fires on BOTH surfaces and precedes the connection: the decision is consulted by
  // the picker and by the entitlement check that guards execute().
  assert.match(
    service,
    /listDatasources[\s\S]{0,800}?isWorkbenchAccessible\(/,
    'the picker applies the grant decision — a lookup datasource without the grant is not offered',
  );
  assert.match(
    service,
    /isEntitledTo[\s\S]{0,900}?isWorkbenchAccessible\(/,
    'the query path applies the grant decision — the refusal fires before a raw JDBC connection is opened',
  );
});

// C3 — with the grant, a mapped caller is served and the mapping check still applies on top of it.
claim('C3', () => {
  assert.match(
    service,
    /isWorkbenchAccessible[\s\S]{0,2000}?MondrianRolePolicy\.resolveMondrianRoles\(/,
    'the grant is not a bypass: the caller\u2019s authorities must still resolve to a Mondrian role through the shared policy',
  );
  assert.match(
    tests,
    /execute_servesLookupOnlyWithAnExplicitSqlGrantAndAMappedCallerRole/,
    'the allowed-user (grant + mapped caller) and still-denied (grant, unmapped caller) regressions exist',
  );
  const granted = tests.match(/execute_servesLookupOnlyWithAnExplicitSqlGrantAndAMappedCallerRole[\s\S]{0,6000}/);
  assert.ok(granted, 'the granted-lookup regression test body was found');
  assert.match(
    granted[0],
    /SECURITY_SQL_GRANT_KEY/,
    'the granted-lookup regression sets security.sqlGrant on the datasource',
  );
  assert.match(
    granted[0],
    /SECURITY_SQL_GRANT_KEY[\s\S]{0,2500}?UNKNOWN_DATASOURCE/,
    'the grant does not widen the mapping — a caller with no mapped authority is still refused',
  );
  assert.match(
    tests,
    /listDatasources_omitsSecurityEnabledDatasourcesTheWorkbenchCannotServe/,
    'the picker-filter regression covers a granted and an ungranted lookup datasource',
  );
});

// C4 — the admin exemption covers the new refusal and the behavioural regressions ship.
claim('C4', () => {
  assert.match(
    tests,
    /execute_adminKeepsLookupAccessWithoutTheExplicitSqlGrant/,
    'the admin-case regression exists: a configured admin keeps workbench access to a lookup datasource without security.sqlGrant',
  );
  const admin = tests.match(/execute_adminKeepsLookupAccessWithoutTheExplicitSqlGrant[\s\S]{0,3000}/);
  assert.ok(admin, 'the admin-case regression test body was found');
  assert.match(
    admin[0],
    /setUserService/,
    'the admin-case regression wires configured admin roles — not just an authority string',
  );
  assert.match(
    service,
    /isWorkbenchAccessible[\s\S]{0,600}?if \(admin\)\s*\{\s*return true/,
    'the admin exemption is checked before the grant requirement, mirroring the connection path\u2019s enforceRoleResolvedOrAdmin',
  );
});

if (failures.length > 0) {
  process.stderr.write(`${failures.join('\n')}\n`);
  process.exit(1);
}
process.stdout.write(
  'acceptance/2583: a lookup security.mapping no longer admits a non-admin caller to the SQL workbench without the explicit security.sqlGrant raw-SQL grant\n',
);
