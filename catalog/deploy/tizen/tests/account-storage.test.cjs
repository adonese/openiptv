const {before, after, test} = require("node:test");
const assert = require("node:assert/strict");
const path = require("node:path");
const {chromium} = require("playwright");

let browser;
before(async () => { browser = await chromium.launch(); });
after(async () => { if (browser) await browser.close(); });

async function page(t) {
  const context = await browser.newContext();
  t.after(() => context.close());
  const tab = await context.newPage();
  // IndexedDB and WebCrypto need a real origin; the widget's file:// page behaves the same.
  await tab.route("https://widget.test/", route => route.fulfill({contentType: "text/html", body: "<!doctype html><title>t</title>"}));
  await tab.goto("https://widget.test/");
  await tab.addScriptTag({path: path.join(__dirname, "../app/account-storage.js")});
  await tab.evaluate(() => {
    // A stand-in for Tizen KeyManager with the TV's observed error for a missing alias.
    window.fakeKeyManager = () => {
      const data = new Map();
      return {data, keymanager: {
        getData({name}) { if (!data.has(name)) { const e = new Error("missing"); e.name = "NotFoundError"; throw e; } return data.get(name); },
        saveData(name, raw, password, ok, fail) { if (data.has(name)) { fail(new Error("exists")); return; } data.set(name, raw); setTimeout(ok, 0); },
        removeData({name}) { if (!data.delete(name)) { const e = new Error("missing"); e.name = "NotFoundError"; throw e; } }
      }};
    };
  });
  return tab;
}

const grant = JSON.stringify({clientId: "tv", issuer: "https://id.example", bundle: {access: "a", refresh: "r", expires: 1, renew: 1}, profile: "default", subject: "s"});

test("the TV keeps the grant in its key manager, not in page storage, and a new launch reopens it", async t => {
  const tab = await page(t);
  const result = await tab.evaluate(async grant => {
    const tizen = fakeKeyManager();
    const first = TVAccountStorage.create(localStorage, tizen);
    first.setItem("ignored", grant);
    await first.flush();
    const stored = localStorage.getItem("openiptv.tv.account.v1");
    const second = TVAccountStorage.create(localStorage, tizen);
    await second.open();
    const reopened = second.getItem(), kept = tizen.data.get("openiptv.tv.account.v1") === grant;
    second.removeItem();
    return {stored, kept, reopened, afterRemove: tizen.data.size};
  }, grant);
  assert.equal(result.stored, null);
  assert.equal(result.kept, true);
  assert.equal(JSON.parse(result.reopened).subject, "s");
  assert.equal(result.afterRemove, 0);
});

test("a grant sealed by an earlier version moves into the key manager and survives losing the browser key", async t => {
  const tab = await page(t);
  const result = await tab.evaluate(async grant => {
    const legacy = TVAccountStorage.create(localStorage, null);
    legacy.setItem("ignored", grant);
    await legacy.flush();
    const sealed = JSON.parse(localStorage.getItem("openiptv.tv.account.v1"));
    const tizen = fakeKeyManager();
    const upgraded = TVAccountStorage.create(localStorage, tizen);
    await upgraded.open();
    // The engine discarding IndexedDB must no longer sign the viewer out.
    await new Promise(resolve => { const r = indexedDB.deleteDatabase("openiptv.tv.account-keys"); r.onsuccess = r.onerror = resolve; });
    const relaunched = TVAccountStorage.create(localStorage, tizen);
    await relaunched.open();
    return {sealed: !!sealed.sealed, migrated: upgraded.getItem() !== null, cleared: localStorage.getItem("openiptv.tv.account.v1"),
      relaunched: relaunched.getItem()};
  }, grant);
  assert.equal(result.sealed, true);
  assert.equal(result.migrated, true);
  assert.equal(result.cleared, null);
  assert.equal(JSON.parse(result.relaunched).bundle.refresh, "r");
});

test("browsers without a key manager keep the sealed record and the viewer choice", async t => {
  const tab = await page(t);
  const result = await tab.evaluate(async grant => {
    const first = TVAccountStorage.create(localStorage, null);
    first.setItem("ignored", grant);
    await first.flush();
    first.selectViewer("s", "kids");
    const raw = localStorage.getItem("openiptv.tv.account.v1");
    const second = TVAccountStorage.create(localStorage, null);
    await second.open();
    return {plaintext: raw.includes("\"refresh\""), profile: JSON.parse(second.getItem()).profile};
  }, grant);
  assert.equal(result.plaintext, false);
  assert.equal(result.profile, "kids");
});
