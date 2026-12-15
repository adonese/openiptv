const { test } = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const vm = require("node:vm");
const path = require("node:path");
const script = fs.readFileSync(path.join(__dirname, "../app/catalog-cache.js"), "utf8");
const waitFor = async predicate => {
  for (let i = 0; i < 100 && !predicate(); i++) await new Promise(resolve => setTimeout(resolve, 2));
  assert.ok(predicate(), "background cache transaction finished");
};

function fixture({ blocked = false } = {}) {
  const pages = new Map(), calls = [], state = { items: [], groups: [], error: null };
  let resumeOpen;
  const store = {
    createIndex() {},
    put(page, key) { pages.set(JSON.stringify(key), page); },
    get(key) { return { result: pages.get(JSON.stringify(key)) }; },
    delete(key) {
      if (Array.isArray(key)) pages.delete(JSON.stringify(key));
      else for (const id of pages.keys()) if (JSON.parse(id)[0] === key.source) pages.delete(id);
    },
    index() {
      return { openKeyCursor() {
        const entries = [...pages].sort((a, b) => b[1].at - a[1].at);
        const request = {};
        let i = 0;
        function next() {
          const row = entries[i++];
          request.result = row && { key: [row[1].at, row[1].count, row[1].size],
            primaryKey: JSON.parse(row[0]), continue: next };
          request.onsuccess();
        }
        queueMicrotask(next);
        return request;
      } };
    }
  };
  const db = {
    createObjectStore: () => store,
    transaction() {
      const tx = { objectStore: () => store };
      setImmediate(() => tx.oncomplete());
      return tx;
    },
    close() {}
  };
  const win = { navigator: { onLine: true }, setTimeout, clearTimeout,
    IDBKeyRange: { bound: ([source]) => ({ source }) },
    indexedDB: { open() {
      const req = { result: db };
      resumeOpen = () => { req.onupgradeneeded(); req.onsuccess(); };
      if (blocked) setImmediate(() => req.onblocked());
      else setImmediate(resumeOpen);
      return req;
    } }
  };
  vm.runInNewContext(script, { window: win, Blob });
  const provider = {
    categories: async kind => { calls.push("categories/" + kind); return state.groups; },
    async list(kind, group, progress) {
      calls.push("list/" + kind + "/" + (group || ""));
      if (state.error) throw state.error;
      if (state.load) return state.load();
      if (progress) progress(state.items.length);
      return state.items;
    },
    streamUrl: () => { calls.push("stream"); return "http://fixture.invalid/live.m3u8"; },
    guide: async () => { calls.push("guide"); return []; },
    close() { calls.push("close"); }
  };
  const api = win.TVCatalogCache;
  return { pages, state, calls, win, provider, api, client: id => api.wrap(provider, id), resume: () => resumeOpen() };
}

test("a complete 6,968-title category and Home metadata survive reopening, while playback and guide stay direct", async () => {
  const p = fixture();
  p.state.groups = Array.from({ length: 897 }, (_, i) => ({ id: String(i), name: "Group " + i }));
  p.state.items = Array.from({ length: 6968 }, (_, i) => ({ kind: "movie", id: String(i), title: "Movie " + i, extension: "mp4" }));
  const first = p.client("source-a");
  let reported = 0;
  await first.categories("movie");
  const [home, browse] = await Promise.all([first.shelf("movie", "12"), first.list("movie", "12", n => { reported = n; })]);
  assert.equal(home.length, 6968);
  assert.equal(browse.length, reported);
  assert.equal((await first.list("movie", "12")).length, 6968, "a revisit during the queued cache write reuses the complete response");
  assert.equal(p.calls.filter(c => c.startsWith("list/")).length, 1);
  await waitFor(() => p.pages.size === 2);
  first.close();
  const warm = p.client("source-a");
  p.state.error = new Error("offline");
  assert.equal((await warm.categories("movie")).length, 897);
  assert.equal((await warm.list("movie", "12")).at(-1).title, "Movie 6967");
  assert.equal((await warm.shelf("movie", "12")).length, 6968);
  assert.equal(p.calls.filter(c => c.startsWith("list/")).length, 1);
  await warm.guide(); await warm.guide();
  assert.equal(warm.streamUrl(), "http://fixture.invalid/live.m3u8");
  assert.equal(p.calls.filter(c => c === "guide").length, 2);
  const other = p.client("source-b");
  await assert.rejects(other.list("movie", "12"), /offline/);
});

test("an oversized visited category supplies only a Home sample; full browse and unfiltered search are never truncated", async () => {
  const p = fixture(), client = p.client("owner");
  p.state.items = Array.from({ length: 10001 }, (_, i) => ({ id: String(i), title: "Film " + i }));
  assert.equal((await client.list("movie", "films")).length, 10001);
  await waitFor(() => p.pages.size === 1);
  assert.equal([...p.pages.values()][0].count, 100);
  assert.equal((await client.shelf("movie", "films")).length, 100);
  assert.equal((await client.list("movie", "films")).length, 10001);
  assert.equal((await client.list("movie")).length, 10001);
  assert.equal(p.calls.filter(c => c.startsWith("list/")).length, 3);
  assert.equal(p.pages.has('["owner","movie",""]'), false);
  client.close();
  const offline = p.client("owner");
  p.state.error = new Error("provider unavailable");
  await assert.rejects(offline.list("movie", "films"), /unavailable/);
  assert.equal((await offline.shelf("movie", "films")).length, 100);
});

test("stale metadata is available offline for a week and known authorization failures reach callers", async () => {
  const p = fixture(), original = p.client("a");
  p.state.items = [{ title: "Cached" }];
  await original.list("live", "news");
  await waitFor(() => p.pages.size);
  original.close();
  const client = p.client("a");
  const entry = [...p.pages.values()][0];
  entry.at -= 2 * 3600000;
  p.state.error = new Error("network offline");
  assert.equal((await client.list("live", "news"))[0].title, "Cached");
  const calls = p.calls.length;
  p.win.navigator.onLine = false;
  assert.equal((await client.list("live", "news")).length, 1);
  assert.equal(p.calls.length, calls);
  p.win.navigator.onLine = true;
  p.state.error.status = 403;
  await assert.rejects(client.list("live", "news"), /offline/);
  delete p.state.error.status;
  entry.at -= 7 * 24 * 3600000;
  await assert.rejects(client.list("live", "news"), /offline/);
});

test("forgetting and switching providers reject late responses without repopulating the previous cache", async () => {
  const p = fixture(), old = p.client("a");
  p.state.items = [{ id: "old" }];
  await old.list("live", "seed");
  await waitFor(() => p.pages.size);
  let deliver;
  p.state.load = () => new Promise(resolve => { deliver = resolve; });
  const loading = old.list("live", "pending");
  await waitFor(() => deliver);
  await p.api.forget("a");
  const replacement = p.client("a");
  deliver([{ id: "late" }]);
  await assert.rejects(loading, /closed/);
  assert.equal(p.pages.size, 0);
  deliver = null;
  const switched = replacement.list("live", "next");
  await waitFor(() => deliver);
  replacement.close();
  p.client("b");
  deliver([{ id: "stale" }]);
  await assert.rejects(switched, /closed/);
  assert.equal(p.pages.size, 0);
});

test("unavailable or blocked IndexedDB passes catalog reads through and permits a later source erasure", async () => {
  const p = fixture({ blocked: true });
  const client = p.client("a");
  p.state.items = [{ id: "still online" }];
  const result = await client.list("live", "a");
  assert.equal(result[0].id, "still online");
  const erasure = p.api.forget("a");
  p.resume();
  await erasure;
  await assert.rejects(client.list("live", "a"), /closed/);
  const other = fixture();
  delete other.win.indexedDB;
  assert.equal((await other.client("x").categories("live")).length, 0);
});

test("the cache bounds total entries, rows and serialized size across sources", async () => {
  const p = fixture(), client = p.client("owner");
  p.state.items = [{ id: "item" }];
  for (let i = 1; i <= 28; i++) {
    await client.list("live", String(i));
    await new Promise(resolve => setTimeout(resolve, 2));
  }
  assert.equal(p.pages.size, 24);
  p.state.items = Array.from({ length: 9200 }, (_, i) => ({ id: i, title: "X".repeat(250) }));
  for (const group of ["one", "two", "three"]) {
    await client.list("movie", group);
    await waitFor(() => p.pages.has(JSON.stringify(["owner", "movie", group])));
  }
  const entries = [...p.pages.values()];
  assert.ok(entries.reduce((n, e) => n + e.count, 0) <= 24000);
  assert.ok(entries.reduce((n, e) => n + e.size, 0) <= 12 * 1024 * 1024);
});

test("forgetting during a multi-page encode cannot save an old owner's full catalog", async () => {
  const p = fixture();
  p.provider.fullCatalogSnapshots = true;
  p.state.items = Array.from({length: 5000}, (_, i) => ({id: String(i), title: "Film " + i}));
  let resume;
  p.win.scheduler = {postTask: () => new Promise(resolve => { resume = resolve; })};
  const old = p.client("source");
  assert.equal((await old.list("movie")).length, 5000);
  await waitFor(() => resume);
  await p.api.forget("source");
  p.client("source");
  resume();
  await new Promise(resolve => setTimeout(resolve, 20));
  assert.equal(p.pages.size, 0);
});

test("complete snapshots have a separate cross-source budget and corrupt pages refetch", async () => {
  const p = fixture();
  p.provider.fullCatalogSnapshots = true;
  p.state.items = Array.from({length: 300}, (_, i) => ({kind: "movie", id: String(i), title: "Film " + i}));
  await p.client("home").list("movie", "group");
  const keyFor = i => JSON.stringify(["src" + i, "movie", ""]);
  for (let i = 0; i < 7; i++) {
    await p.client("src" + i).list("movie");
    await waitFor(() => p.pages.has(keyFor(i)));
  }
  assert.equal(p.pages.size, 7);
  assert.ok(p.pages.has('["home","movie","group"]'));
  assert.equal(p.pages.has(keyFor(0)), false);
  const record = p.pages.get(keyFor(6));
  record.pages[0] = new Blob(["broken"]);
  const calls = p.calls.length;
  assert.equal((await p.client("src6").list("movie")).length, 300);
  assert.equal(p.calls.length, calls + 1);
});

function homeFixture() {
  const f = fixture(), slots = new Map();
  f.win.localStorage = {
    getItem: key => slots.get(key) || null,
    setItem: (key, value) => slots.set(key, value),
    removeItem: key => slots.delete(key)
  };
  return {...f, slots};
}

test("Home previews reopen only for the same viewer, provider and revision, and forget fences old handles", async () => {
  const f = homeFixture();
  const id = "viewer-a/provider-a/2";
  const rows = Array.from({length: 40}, (_, i) => ({kind: "movie", id: String(i), title: "Film " + i}));
  const original = f.client(id);
  original.rememberHead("movie", rows);
  original.close();
  const warm = f.client(id);
  assert.equal(JSON.stringify(warm.homeHeads().movie), JSON.stringify(rows.slice(0, 8)));
  for (const other of ["viewer-b/provider-a/2", "viewer-a/provider-b/2", "viewer-a/provider-a/3"]) {
    assert.equal(f.client(other).homeHeads().movie, undefined);
  }
  original.rememberHead("movie", []);
  assert.equal(warm.homeHeads().movie.length, 8);
  await f.api.forget(id);
  warm.rememberHead("movie", rows);
  assert.equal(f.slots.size, 0);
  assert.equal(f.client(id).homeHeads().movie, undefined);
});

test("Home's four slots reject expired, damaged, empty and oversized previews and tolerate storage failure", () => {
  const f = homeFixture();
  const row = {kind: "live", title: "News", id: "1"};
  for (let i = 0; i < 9; i++) f.client("scope-" + i).rememberHead("live", [row]);
  assert.equal(f.slots.size, 4);
  const current = f.client("scope-8");
  assert.equal(f.client("scope-0").homeHeads().live, undefined);
  assert.equal(current.homeHeads().live[0].title, "News");
  const key = [...f.slots].find(([, v]) => JSON.parse(v).scope === "scope-8")[0];
  const stale = JSON.parse(f.slots.get(key));
  stale.heads.live.at -= 3600001;
  f.slots.set(key, JSON.stringify(stale));
  assert.equal(current.homeHeads().live, undefined);
  f.slots.set(key, "{");
  assert.equal(current.homeHeads().live, undefined);
  current.rememberHead("live", [row]);
  current.rememberHead("live", [{...row, title: "x".repeat(9000)}]);
  assert.equal(current.homeHeads().live, undefined);
  current.rememberHead("live", [row]);
  current.rememberHead("live", []);
  assert.equal(current.homeHeads().live, undefined);
  f.win.localStorage = {getItem() { throw Error("disabled"); }};
  current.rememberHead("live", [row]);
  assert.equal(current.homeHeads().live, undefined);
});

test("an empty category answer is never saved as the complete list, so the next visit asks the provider again", async () => {
  const p = fixture();
  p.state.items = [];
  const first = p.client("source-a");
  assert.equal((await first.list("movie", "83")).length, 0);
  await new Promise(resolve => setTimeout(resolve, 30));
  assert.equal([...p.pages.keys()].some(key => key.includes('"83"')), false);
  first.close();
  p.state.items = Array.from({length: 12}, (_, i) => ({kind: "movie", id: String(i), title: "Movie " + i}));
  const second = p.client("source-a");
  assert.equal((await second.list("movie", "83")).length, 12);
  assert.equal(p.calls.filter(c => c.startsWith("list/")).length, 2);
});
