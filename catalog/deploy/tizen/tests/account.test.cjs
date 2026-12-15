"use strict";
const assert = require("node:assert/strict");
const {createHash} = require("node:crypto");
const test = require("node:test");
require("./fixtures/services.js");
const TVAccount = require("../app/account.js");

const origin = "https://catalog.example.invalid";
const issuer = "https://identity.example.invalid/realms/openiptv";
const child = "p_00112233445566778899aabbccddeeff";
const grant = {user_code: "ABCD-EFGH", device_code: "fixture-device-private", interval: 2, expires_in: 120,
  verification_uri: issuer + "/device", verification_uri_complete: issuer + "/device?user_code=ABCD-EFGH"};
const firstToken = {access_token: "access-one", refresh_token: "refresh-one", expires_in: 300, refresh_expires_in: 3600, token_type: "Bearer"};
const nextToken = {access_token: "access-two", refresh_token: "refresh-two", expires_in: 300, refresh_expires_in: 3600, token_type: "Bearer"};
const bootstrap = {sync_version: 1, account: {subject: "test-account", name: "Household"},
  providers: [{id: "test-provider", display_name: "Subscription", revision: 3, kind: "xtream",
    configuration: {endpoint: "https://provider.example/panel", username: "fixture-user", password: "fixture-password"}}]};
const profiles = {profiles: [{id: "default", name: "Main", is_default: true, is_kids: false},
  {id: child, name: "Kids", is_default: false, is_kids: true}]};
const response = (body, status = 200) => new Response(body === null ? null : JSON.stringify(body), {status});
const nextTurn = () => new Promise(resolve => setImmediate(resolve));

function make(overrides) {
  const opts = overrides || {}, entries = opts.entries || new Map(), calls = [], waits = [], changes = [];
  let time = 1e12;
  const storage = {getItem: k => entries.get(k) || null, setItem: (k, v) => entries.set(k, v), removeItem: k => entries.delete(k)};
  const fake = async (url, init) => {
    const pathname = new URL(url).pathname;
    const form = init.body instanceof URLSearchParams ? Object.fromEntries(init.body) : null;
    const req = {url, pathname, init, form};
    calls.push(req);
    assert.equal(init.credentials, "omit");
    assert.equal(init.redirect, "error");
    if (opts.intercept) {
      const custom = await opts.intercept(req);
      if (custom !== undefined) return custom;
    }
    if (url === issuer + "/protocol/openid-connect/auth/device") return response(grant);
    if (url === issuer + "/protocol/openid-connect/token") return response(form.grant_type === "refresh_token" ? nextToken : firstToken);
    if (url === issuer + "/protocol/openid-connect/revoke") return response(null, 204);
    if (url === origin + "/account/v1/bootstrap") return response(bootstrap);
    if (url === origin + "/v1/me/profiles") return response(profiles);
    if (url.startsWith(origin + "/v1/")) return response({ok: true});
    throw new Error("Unexpected fixture route");
  };
  const session = TVAccount.create({storage, fetchImpl: fake, now: () => time,
    wait: async ms => { waits.push(ms); time += ms; }, onChange: state => changes.push(state)});
  return {session, calls, waits, entries, changes, advance: ms => { time += ms; }};
}
async function signIn(fixture) {
  await fixture.session.beginLogin();
  return fixture.session.waitForLogin();
}

test("phone sign-in honors pending and slow_down, validates bootstrap, and exposes Android viewer scopes", async () => {
  let polls = 0;
  const f = make({intercept({form}) {
    if (form && form.device_code && ++polls < 3) return response({error: polls === 1 ? "authorization_pending" : "slow_down"}, 400);
  }});
  const device = await f.session.beginLogin();
  assert.equal(device.userCode, grant.user_code);
  assert.equal(device.verificationUriComplete, grant.verification_uri_complete);
  assert.ok(!JSON.stringify(device).includes("fixture-device-private"));
  const [a, b] = await Promise.all([f.session.waitForLogin(), f.session.waitForLogin()]);
  assert.deepEqual(f.waits, [2000, 2000, 7000]);
  assert.equal(polls, 3);
  assert.equal(f.calls[0].form.client_id, "openiptv-tv");
  assert.equal(f.calls[0].form.scope, "openid profile email offline_access");
  assert.equal(f.calls[0].form.client_secret, undefined);
  assert.equal(a.profileId, "default");
  const input = [issuer, "test-account", "primary"].map(v => Buffer.byteLength(v) + ":" + v).join("\0");
  assert.equal(a.scope, "acct-" + createHash("sha256").update(input).digest("hex").slice(0, 48));
  assert.equal(b.scope, a.scope);
  assert.equal(a.providers[0].config.endpoint, bootstrap.providers[0].configuration.endpoint);
  assert.ok(!JSON.stringify(a).includes("access-one"));
  for (const req of f.calls.filter(r => r.url.startsWith(origin))) {
    assert.equal(req.init.headers.Authorization, "Bearer access-one");
    assert.equal(req.init.headers["X-OpenIPTV-Profile-ID"], undefined);
  }
});

test("selects a verified household viewer, restores it on reload and scopes account catalog calls", async () => {
  const f = make(), initial = await signIn(f);
  const kids = f.session.selectProfile(child);
  assert.notEqual(kids.scope, initial.scope);
  assert.throws(() => f.session.selectProfile("someone-else"), /unavailable/);
  await assert.rejects(f.session.catalog("/v1/me/home", {scope: initial.scope}), /changed/);
  await assert.rejects(f.session.catalog("/v1/me/home", {providerId: "foreign", scope: kids.scope}), /unavailable/);
  await f.session.catalog("/v1/me/sync", {scope: kids.scope, providerId: "test-provider", method: "POST", body: {events: []}});
  let req = f.calls.at(-1);
  assert.equal(req.init.headers["X-OpenIPTV-Profile-ID"], child);
  assert.equal(req.init.headers["X-OpenIPTV-Provider-ID"], "test-provider");
  assert.deepEqual(JSON.parse(req.init.body), {events: []});
  await f.session.catalog("/v1/me/profiles", {scope: kids.scope, providerId: "test-provider"});
  req = f.calls.at(-1);
  assert.equal(req.init.headers["X-OpenIPTV-Profile-ID"], undefined);
  assert.equal(req.init.headers["X-OpenIPTV-Provider-ID"], undefined);
  const other = make({entries: f.entries});
  assert.deepEqual(await other.session.restore(), kids);
  assert.ok(![...f.entries.values()].join("").includes("fixture-password"));
  await other.session.logout();
  assert.equal(other.session.status().scope, null);
  assert.deepEqual(other.calls.at(-1).form, {client_id: "openiptv-tv", token: "refresh-one", token_type_hint: "refresh_token"});
  assert.equal(f.entries.size, 0);
});

test("refuses external, ambiguous or non-API bearer URLs before making a request", async () => {
  const f = make();
  await signIn(f);
  const count = f.calls.length;
  for (const path of ["https://other.example/v1/me/home", "//other.example/v1/me/home", "/v1/me/../secret",
    "/v1/me/%2e%2e/secret", "/v1/me/%2f..%2fsecret", "/account/v1/bootstrap", "/v1/me/home#hash", "/v1/me/home?profile_id=other", "/v1/admin"]) {
    await assert.rejects(f.session.catalog(path), /invalid/);
  }
  assert.equal(f.calls.length, count);
});

test("refreshes one rejected bearer for concurrent operations and persists rotation", async () => {
  let refreshes = 0, release;
  const f = make({async intercept({pathname, form, init}) {
    if (form && form.grant_type === "refresh_token") {
      refreshes++;
      await new Promise(resolve => { release = resolve; });
      return response(nextToken);
    }
    if (pathname === "/v1/me/home" && init.headers.Authorization === "Bearer access-one") return response({}, 401);
  }});
  await signIn(f);
  const both = Promise.all([f.session.catalog("/v1/me/home"), f.session.catalog("/v1/me/home")]);
  await nextTurn();
  assert.equal(refreshes, 1);
  release();
  assert.deepEqual(await both, [{ok: true}, {ok: true}]);
  assert.ok([...f.entries.values()][0].includes("refresh-two"));
});

test("old viewer responses and requests waiting on a rotated token cannot apply to the new viewer", async () => {
  let resume, finish;
  const f = make({async intercept({form, pathname}) {
    if (form && form.grant_type === "refresh_token") {
      await new Promise(resolve => { resume = resolve; });
      return response(nextToken);
    }
    if (pathname === "/v1/me/home") {
      await new Promise(resolve => { finish = resolve; });
      return response({privateRows: ["old profile"]});
    }
  }});
  const s = await signIn(f);
  const inFlight = f.session.catalog("/v1/me/home", {scope: s.scope});
  await nextTurn();
  f.advance(290000);
  const duringRefresh = f.session.catalog("/v1/me/favorites", {scope: s.scope});
  await nextTurn();
  f.session.selectProfile(child);
  resume(); finish();
  await Promise.all([assert.rejects(inFlight, /changed/), assert.rejects(duringRefresh, /changed/)]);
  assert.ok(!f.calls.some(r => r.pathname === "/v1/me/favorites"));
  assert.ok([...f.entries.values()][0].includes("refresh-two"));
});

test("a cancelled authorization and a late bootstrap after sign-out cannot reinstall tokens", async () => {
  let release;
  const f = make({async intercept({pathname}) {
    if (pathname === "/account/v1/bootstrap") {
      await new Promise(resolve => { release = resolve; });
      return response(bootstrap);
    }
  }});
  const pending = signIn(f);
  await nextTurn();
  f.session.cancelLogin(); release();
  await assert.rejects(pending, /changed/);
  assert.equal(f.entries.size, 0);
  const real = make(); await signIn(real);
  const fromDisk = make({entries: real.entries, async intercept({pathname}) {
    if (pathname === "/account/v1/bootstrap") {
      await new Promise(resolve => { release = resolve; });
      return response(bootstrap);
    }
  }});
  const restore = fromDisk.session.restore();
  await nextTurn(); await fromDisk.session.logout(); release();
  await assert.rejects(restore, /changed/);
  assert.equal(fromDisk.entries.size, 0);
  assert.equal(fromDisk.session.status().signedIn, false);
});

test("refresh invalid_grant clears cached authorization while transient service failures retain it", async () => {
  let fail = false;
  const f = make({intercept({form}) {
    if (form && form.grant_type === "refresh_token") return fail ? response({error: "invalid_grant"}, 400) : response({}, 503);
  }});
  await signIn(f); f.advance(290000);
  await assert.rejects(f.session.catalog("/v1/me/home"), e => e.status === 503);
  assert.equal(f.session.status().signedIn, true);
  fail = true;
  await assert.rejects(f.session.catalog("/v1/me/home"), e => e.status === 401);
  assert.equal(f.session.status().signedIn, false);
  assert.equal(f.entries.size, 0);
});

test("denial and expiration stop polling, and device links must belong to the configured issuer", async () => {
  for (const [error, expected] of [["access_denied", /declined/], ["expired_token", /expired/]]) {
    const f = make({intercept({form}) { if (form && form.device_code) return response({error, error_description: "private details"}, 400); }});
    await assert.rejects(signIn(f), expected);
    assert.equal(f.waits.length, 1);
    assert.equal(f.entries.size, 0);
  }
  const unsafe = make({intercept({pathname}) {
    if (pathname.endsWith("/auth/device")) return response({...grant, verification_uri_complete: "https://other.example/"});
  }});
  await assert.rejects(unsafe.session.beginLogin(), /invalid/);
});

test("restore overlaps bootstrap and profiles but publishes a viewer only after checking the account subject", async () => {
  const saved = make();
  await signIn(saved);
  let finishBootstrap;
  const restored = make({entries:saved.entries, intercept({pathname}) {
    if (pathname === "/account/v1/bootstrap") return new Promise(resolve => { finishBootstrap = resolve; });
  }});
  const job = restored.session.restore();
  await nextTurn();
  assert.ok(restored.calls.some(req => req.pathname === "/v1/me/profiles"));
  assert.equal(restored.session.status().signedIn, false);
  assert.equal(restored.session.status().scope, null);
  finishBootstrap(response({...bootstrap, account:{...bootstrap.account, subject:"different-account"}}));
  await assert.rejects(job);
  assert.equal(restored.session.status().signedIn, false);
  assert.equal(restored.entries.size, 0);
});

test("conditional Home exposes its ETag and accepts an empty 304 without changing other catalog reads", async () => {
  const f = make({intercept({pathname, init}) {
    if (pathname === "/v1/me/home") return init.headers["If-None-Match"] === '"home-1"' ?
      new Response(null,{status:304}) : new Response('{"sections":[]}',{headers:{ETag:'"home-1"'}});
  }});
  const state = await signIn(f), opts = {scope:state.scope,providerId:"test-provider",conditionalHome:true};
  const page = await f.session.catalog("/v1/me/home?limit=30",opts);
  assert.equal(page.etag,'"home-1"'); assert.deepEqual(page.body,{sections:[]});
  assert.equal((await f.session.catalog("/v1/me/home?limit=30",{...opts,etag:page.etag})).status,304);
  assert.deepEqual(await f.session.catalog("/v1/me/progress",{...opts,etag:page.etag}),{ok:true});
  assert.equal(f.calls.at(-1).init.headers["If-None-Match"],undefined);
});

test("catalog can read a subtitle file as bounded text for GET only; JSON calls are unchanged", async () => {
  const srt = "1\n00:00:01,000 --> 00:00:02,000\nمرحبا\n\n";
  const id = "0123456789abcdef0123456789abcdef";
  const f = make({intercept({pathname}) {
    if (pathname === "/v1/me/subtitle-translations/" + id + "/content") {
      return new Response(srt, {status: 200, headers: {"content-type": "application/x-subrip; charset=utf-8"}});
    }
    if (pathname === "/v1/me/subtitle-translations/" + "f".repeat(32) + "/content") return response({error: "the translation is not complete"}, 409);
    if (pathname === "/v1/me/subtitle-translations/" + "e".repeat(32) + "/content") {
      return new Response("x", {status: 200, headers: {"content-length": String(3 * 1024 * 1024)}});
    }
  }});
  const s = await signIn(f);
  assert.equal(await f.session.catalog("/v1/me/subtitle-translations/" + id + "/content", {scope: s.scope, responseType: "text"}), srt);
  await assert.rejects(f.session.catalog("/v1/me/subtitle-translations/" + "f".repeat(32) + "/content", {responseType: "text"}),
    e => e.status === 409);
  await assert.rejects(f.session.catalog("/v1/me/subtitle-translations/" + "e".repeat(32) + "/content", {responseType: "text"}), /invalid/);
  await assert.rejects(f.session.catalog("/v1/me/subtitle-translations", {method: "POST", body: {}, responseType: "text"}), /invalid/);
  await assert.rejects(f.session.catalog("/v1/me/home", {responseType: "blob"}), /invalid/);
  // Without the option a non-JSON success is still refused, as before.
  await assert.rejects(f.session.catalog("/v1/me/subtitle-translations/" + id + "/content"), /invalid/);
  assert.deepEqual(await f.session.catalog("/v1/me/home"), {ok: true});
});

test("a stalled sports fetch reports the transport timeout", async t => {
  const f = make({intercept({pathname, init}) {
    if (pathname === "/v1/sports/events") {
      return new Promise((resolve, reject) => init.signal.addEventListener("abort", () => reject(init.signal.reason)));
    }
  }});
  await signIn(f);
  t.mock.timers.enable({apis:["setTimeout"]});
  const result = assert.rejects(f.session.catalog("/v1/sports/events"), {name:"TimeoutError", status:0});
  await nextTurn();
  t.mock.timers.tick(20000);
  await result;
});

test("a catalog failure keeps the server's JSON error code, and a route an older catalog lacks shows as plain text", async () => {
  const f = make({intercept({pathname}) {
    if (pathname === "/v1/me/subtitle-search") return response({error: "subtitle search is not configured", code: "subtitle_search_not_configured"}, 503);
    if (pathname === "/v1/me/subtitle-files/1") return new Response("404 page not found\n", {status: 404});
    if (pathname === "/v1/me/subtitle-files/2") return response({error: "media not found"}, 404);
  }});
  await signIn(f);
  await assert.rejects(f.session.catalog("/v1/me/subtitle-search?media_id=x"), e => e.status === 503 && e.serverJSON && e.serverCode === "subtitle_search_not_configured");
  await assert.rejects(f.session.catalog("/v1/me/subtitle-files/1?media_id=x", {responseType: "text"}), e => e.status === 404 && e.serverJSON === false && e.serverCode === "");
  await assert.rejects(f.session.catalog("/v1/me/subtitle-files/2?media_id=x", {responseType: "text"}), e => e.status === 404 && e.serverJSON === true);
});
