// The acceptance spec for spiculedata/saiku#2449, run by
// `node .github/scripts/acceptance-runner.mjs run --dir acceptance/2449`
// (CI's shared runner executes the same argv with ACCEPTANCE_BASE_URL set).
//
// #2449: every /rest/scim/v2 bearer call answered 401 over HTTP — scimAuthFilter
// was registered before="FIRST", and on Spring Security 6 the
// SecurityContextHolderFilter's setDeferredContext(...) REPLACED the
// PreAuthenticatedAuthenticationToken the filter had just installed, so
// ScimResponses.requireScimPrincipal() saw nothing. The fix runs the filter
// after the holder (before="HEADER_WRITER_FILTER") on both SCIM chains.
//
// This is a live command spec, not an api spec, because the minted secret is
// returned exactly once in the mint response and the api spec runner cannot
// thread a response value into a later step's Authorization header. While
// saiku#2449 stood, every valid-bearer step here failed (401) — which is
// exactly the red-on-base, green-on-head proof the convention wants.
//
// The login-refusal half of the leaver workflow (basic login 401 after
// deactivation, 200 after re-activation) cannot run here: the acceptance
// launcher's credentials live in users.properties, and no user row created at
// runtime can be added to that file. That half is pinned by the saiku-launcher
// IT UserWorkflowIT.scimDeactivate_revokesLogin, which seeds both stores.
//
// Exit non-zero on the first broken clause, with the reason on stderr.

const base = (process.env.ACCEPTANCE_BASE_URL || process.env.SAIKU_BASE_URL || '').replace(/\/+$/, '');
if (!base) {
  console.error('acceptance/2449: no base URL configured (ACCEPTANCE_BASE_URL) — live steps skipped');
  process.exit(0);
}

const user = process.env.ACCEPTANCE_USER || 'admin';
const password = process.env.ACCEPTANCE_PASSWORD || 'admin';
const leaver = 'scimacceptance2449';

const failures = [];
function must(cond, why) {
  if (!cond) failures.push(why);
  return !!cond;
}

async function req(method, path, opts = {}) {
  const headers = { Accept: 'application/json' };
  if (opts.basic) headers.Authorization = 'Basic ' + Buffer.from(user + ':' + password).toString('base64');
  if (opts.bearer) headers.Authorization = 'Bearer ' + opts.bearer;
  if (opts.cookie) headers.Cookie = opts.cookie;
  let body;
  if (opts.json !== undefined) {
    headers['Content-Type'] = opts.scim ? 'application/scim+json' : 'application/json';
    body = JSON.stringify(opts.json);
  } else if (opts.form !== undefined) {
    headers['Content-Type'] = 'application/x-www-form-urlencoded';
    body = new URLSearchParams(opts.form).toString();
  }
  const res = await fetch(base + path, { method, headers, body, redirect: 'manual' });
  let json = null;
  try {
    json = await res.json();
  } catch {
    /* non-JSON body is fine */
  }
  return { status: res.status, json, text: json === null ? await res.text().catch(() => '') : '', headers: res.headers };
}

(async () => {
  // ---- C4: the untouched chains behave as before --------------------------
  const info = await req('GET', '/rest/saiku/info');
  must(info.status === 200, `C4: anonymous /rest/saiku/info must stay 200, got ${info.status}`);

  const session = await req('POST', '/rest/saiku/session', { form: { username: user, password } });
  must(session.status === 200, `C4: session login must answer 200, got ${session.status}`);
  const cookie = (session.headers.getSetCookie ? session.headers.getSetCookie() : [session.headers.get('set-cookie')])
    .filter(Boolean)
    .map((c) => c.split(';')[0])
    .join('; ');
  must(cookie.length > 0, 'C4: session login must set a cookie');
  const authed = await req('GET', '/rest/saiku/api/discover', { cookie });
  must(authed.status === 200, `C4: session-authenticated /api/discover must stay 200, got ${authed.status}`);

  // ---- C2: the boundary holds without a (valid) bearer --------------------
  const none = await req('GET', '/rest/scim/v2/Users');
  must(none.status === 401, `C2: SCIM call without a bearer must be 401, got ${none.status}`);
  const bogus = await req('GET', '/rest/scim/v2/Users', { bearer: 'not-a-real-secret' });
  must(bogus.status === 401, `C2: SCIM call with an unknown bearer must be 401, got ${bogus.status}`);

  // ---- C1: a valid bearer reaches the SCIM surface ------------------------
  const mint = await req('POST', '/rest/saiku/admin/scim/tokens', {
    basic: true,
    json: { label: 'acceptance-2449', idp: 'acceptance' }
  });
  must(mint.status === 201, `C1: token mint must answer 201, got ${mint.status}`);
  const bearer = mint.json && mint.json.token;
  must(typeof bearer === 'string' && bearer.length > 0, 'C1: mint response must carry the one-time secret');

  const list = await req('GET', '/rest/scim/v2/Users?startIndex=1&count=1000', { bearer });
  must(
    list.status === 200,
    `C1: SCIM directory listing with a valid bearer must answer 200 (saiku#2449: was 401), got ${list.status}`
  );
  if (list.status !== 200) {
    // Everything below needs the bearer to work; report the core failure only.
    return report();
  }

  // ---- C3/C1: provision a row, then deactivate and re-activate it ---------
  const create = await req('POST', '/rest/saiku/admin/users', {
    basic: true,
    json: {
      username: leaver,
      email: leaver + '@example.com',
      password: 'Acceptance-2449!',
      roles: ['ROLE_USER']
    }
  });
  const resources = (list.json && list.json.Resources) || [];
  const findLeaver = (rows) => rows.find((u) => u && u.userName === leaver);
  let row = findLeaver(resources);
  must(create.status === 200 || row, `C3: console-create of the leaver row must succeed, got ${create.status}`);
  const afterCreate = await req('GET', '/rest/scim/v2/Users?startIndex=1&count=1000', { bearer });
  row = findLeaver((afterCreate.json && afterCreate.json.Resources) || resources) || row;
  must(!!row, 'C3: the leaver row must be listed by the SCIM directory');
  if (!row) return report();
  const id = row.id;
  must(id !== undefined && String(id).length > 0, 'C3: the leaver row must carry a SCIM id');

  const deactivate = await req('PATCH', '/rest/scim/v2/Users/' + id, {
    bearer,
    scim: true,
    json: { Operations: [{ op: 'replace', path: 'active', value: false }] }
  });
  must(
    deactivate.status === 200,
    `C1/C3: PATCH active:false with a valid bearer must answer 200 (saiku#2449: was 401), got ${deactivate.status}`
  );
  const read1 = await req('GET', '/rest/scim/v2/Users/' + id, { bearer });
  must(
    read1.status === 200 && read1.json && read1.json.active === false,
    `C3: deactivated user must read back active=false, got ${read1.status} ${JSON.stringify(read1.json)}`
  );

  const reactivate = await req('PATCH', '/rest/scim/v2/Users/' + id, {
    bearer,
    scim: true,
    json: { Operations: [{ op: 'replace', path: 'active', value: true }] }
  });
  must(reactivate.status === 200, `C3: PATCH active:true must answer 200, got ${reactivate.status}`);
  const read2 = await req('GET', '/rest/scim/v2/Users/' + id, { bearer });
  must(
    read2.status === 200 && read2.json && read2.json.active === true,
    `C3: re-activated user must read back active=true, got ${read2.status} ${JSON.stringify(read2.json)}`
  );

  report();
})().catch((e) => {
  console.error('acceptance/2449: unexpected error: ' + (e && e.stack ? e.stack : e));
  process.exit(1);
});

function report() {
  if (failures.length > 0) {
    for (const f of failures) console.error('acceptance/2449: ' + f);
    process.exit(1);
  }
  console.log('acceptance/2449: SCIM bearer calls reach the resource; boundary and other chains intact');
}
