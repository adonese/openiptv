const {after, before, test} = require("node:test");
const assert = require("node:assert/strict");
const {execFileSync} = require("node:child_process");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const {pathToFileURL} = require("node:url");
const {chromium} = require("playwright");

const stage = fs.mkdtempSync(path.join(os.tmpdir(), "tv-catalog-test-"));
let browser;
before(async () => {
  execFileSync("python3", [path.join(__dirname, "../prepare.py"), stage, "--fixture-services"],
    {env: {...process.env, OPENIPTV_SPLIT_SCRIPTS: "1"}});
  const scripts = ["state", "provider", "catalog-cache", "startup", "search-wasm", "search", "memory", "library"];
  fs.writeFileSync(path.join(stage, "test.html"), '<main id="library"></main>' +
    scripts.map(name => '<script src="' + name + '.js"></script>').join(""));
  browser = await chromium.launch();
});
after(async () => {
  if (browser) await browser.close();
  fs.rmSync(stage, {recursive: true, force: true});
});

async function open(t) {
  const page = await browser.newPage();
  t.after(() => page.close());
  await page.goto(pathToFileURL(path.join(stage, "test.html")).href);
  return page;
}

test("packaged WASM, JS worker and window return the same original rows and stable ranks", async t => {
  const page = await open(t);
  const runs = await page.evaluate(async () => {
    const names = ["Café", "Café Bleu", "Le Café", "Bleu du Café", "甲 Café", "CAFÉ!", "ليـلة القَمَر", "L’été",
      "𐐀 films", "abc xyz def", "xyz---abc", "", "Жизнь", "１２３", "Cafe\0Bleu"];
    // Span worker messages and memory growth, include repeated provider editions.
    const items = Array.from({length: 8411}, (_, i) => ({title: names[i % names.length], id: i}));
    const queries = ["cafe", "cafe bleu", "bleu cafe", "ليلة", "لَيلة القَمَر", "l'ete", "𐐨", "xyz abc",
      "xyz xyz", "жиз", "123", "甲", "missing", " ", "!!!", "a", "le c", "def a",
      "cfae", "cafee bl", "cafebl", "القمز", "1223"];
    const NativeWorker = Worker, bytes = TVSearchWasm;
    const runs = [];
    for (const mode of ["wasm", "js", "blocked", "crashed"]) {
      const engines = [];
      window.TVSearchWasm = mode === "js" ? "bad bytes" : bytes;
      window.Worker = class extends NativeWorker {
        constructor(...args) {
          if (mode === "blocked") throw Error("Workers unavailable");
          super(...args);
          this.addEventListener("message", e => { if (e.data.engine) engines.push(e.data.engine); });
        }
        postMessage(message) {
          if (mode === "crashed" && message.op === "add") {
            queueMicrotask(() => this.dispatchEvent(new ErrorEvent("error", {cancelable: true})));
          } else super.postMessage(message);
        }
      };
      const index = TVSearch.create();
      const hits = [];
      for (const q of queries) {
        const result = await index.matches("movie", items, q, () => true);
        if (!result.every(row => items[row.id] === row)) throw Error("Lost playback metadata");
        hits.push(result.map(r => r.id));
      }
      const obsolete = index.matches("movie", items.slice().reverse(), "cafe", () => true);
      const latest = await index.matches("movie", [{id: 42, title: "Changed"}], "changed", () => true);
      await obsolete;
      index.close();
      runs.push({hits, engines, latest});
    }
    return runs;
  });
  assert.deepEqual(runs.map(run => run.engines[0]), ["wasm", "js", undefined, "wasm"]);
  const exact = runs[0].hits[0];
  assert.deepEqual(exact.slice(0, 4), [0, 5, 15, 20]);
  assert.ok(exact.indexOf(1) < exact.indexOf(2), "prefixes precede substrings");
  assert.ok(runs[0].hits[1].indexOf(1) < runs[0].hits[1].indexOf(3), "phrase precedes reordered terms");
  assert.deepEqual(runs[0].hits[13], []);
  const [swapped, partial, joined, arabic, numbers] = runs[0].hits.slice(-5);
  assert.deepEqual(swapped.slice(0,3), [0,1,2], "recover a transposition across the fragment boundary");
  assert.deepEqual(partial.slice(0,2), [1,3], "repair one word with the next word incomplete");
  assert.deepEqual(joined.slice(0,2), [1,14], "missing space");
  assert.equal(arabic[0],6);
  assert.equal(swapped.length, 64, "repair is bounded");
  assert.deepEqual(numbers, [], "do not correct channel numbers");
  for (const run of runs) {
    assert.deepEqual(run.hits, runs[0].hits);
    assert.deepEqual(run.latest, [{id: 42, title: "Changed"}]);
  }
});

test("a fresh file page reopens complete column snapshots and forget removes them", async t => {
  const page = await open(t);
  async function setup() {
    await page.evaluate(() => {
      const cfg = {baseUrl: "https://synthetic.invalid", username: "fixture", password: "fixture"};
      window.reads = 0;
      const payload = Array.from({length: 4789}, (_, i) => ({stream_id: "0" + i, name: "Café " + i,
        category_ids: i === 3000 ? ["2", "7"] : [String(i % 5)], stream_icon: i % 2 ? "/poster.jpg" : "",
        direct_source: i % 3 ? undefined : "/movie/" + i, container_extension: i % 2 ? "mkv" : "mp4"}));
      const raw = TVProvider.create(cfg, async () => {
        window.reads++;
        return new Response(JSON.stringify(payload));
      });
      window.client = TVCatalogCache.wrap(raw, "source");
      window.record = () => new Promise(resolve => {
        const open = indexedDB.open("openiptv.tv.catalog");
        open.onsuccess = () => {
          const db = open.result;
          const get = db.transaction("pages").objectStore("pages").get(["source", "movie", ""]);
          get.onsuccess = () => { resolve(get.result); db.close(); };
        };
      });
    });
  }
  await setup();
  // Compare all fields, including mixed optional URLs, category arrays and leading-zero IDs.
  const cold = await page.evaluate(() => client.list("movie"));
  await page.waitForFunction(async () => (await record())?.pages?.length === 3);
  await page.reload();
  await setup();
  const warm = await page.evaluate(() => client.list("movie"));
  assert.deepEqual(warm, cold);
  assert.equal(await page.evaluate(() => reads), 0);
  assert.equal(await page.evaluate(async () => {
    await TVCatalogCache.forget("source");
    return !!(await record());
  }), false);
});

test("Home paints a filtered Xtream shelf while the provider is still sending the category", async t => {
  const page = await open(t);
  await page.evaluate(() => {
    const cfg = {baseUrl: "https://synthetic.invalid", username: "fixture", password: "fixture"};
    const encoder = new TextEncoder();
    const provider = TVProvider.create(cfg, async address => {
      const action = new URL(address).searchParams.get("action");
      if (action.endsWith("_categories")) return Response.json([{category_id: "1", category_name: "Group"}]);
      if (action !== "get_vod_streams") return Response.json([]);
      const rows = Array.from({length: 32}, (_, i) => ({stream_id: i + 1, name: "Title " + (i + 1)}));
      return new Response(new ReadableStream({start(controller) {
        controller.enqueue(encoder.encode(JSON.stringify(rows).slice(0, -1) + ","));
        window.finishList = () => {
          controller.enqueue(encoder.encode('{"stream_id":33,"name":"Last"}]'));
          controller.close();
        };
      }}));
    });
    const cached = TVCatalogCache.wrap(provider, "home");
    const store = TVState.library(localStorage, "home", () => {});
    TVLibrary.create({root: document.getElementById("library"), provider: cached, store}).open("home");
    window.cached = cached;
  });
  await page.locator('[data-lib-key="home-movie/movie:1"]').waitFor();
  // The second preview also paints while the same response is still open.
  await page.locator('[data-lib-key="home-movie/movie:32"]').waitFor();
  assert.equal(await page.locator('[data-lib-key^="home-movie/movie:"]').count(), 32);
  const count = await page.evaluate(async () => {
    const complete = cached.list("movie", "1");
    finishList();
    return (await complete).length;
  });
  assert.equal(count, 33);
});

test("Home reconciles its preview without dropping focus, replacing artwork or showing a loading message", async t => {
  const page = await open(t);
  await page.evaluate(() => {
    const movies = Array.from({length: 24}, (_, i) => ({kind: "movie", title: "Film " + i, id: String(i)}));
    const hidden = {kind: "live", title: "Hidden", id: "hidden"};
    const store = TVState.library(localStorage, "viewer", () => {});
    store.hideChannel(hidden, true);
    const raw = {
      categories: async () => [{id: "1", name: "Featured"}],
      list: kind => kind === "movie" ? new Promise(resolve => { window.finish = () => resolve([movies[7], {...movies[0], title:"Updated"}, ...movies.slice(1, 7), ...movies.slice(8)]); }) : Promise.resolve([]),
      close() {}
    };
    const cached = TVCatalogCache.wrap(raw, "viewer");
    cached.rememberHead("movie", movies);
    cached.rememberHead("live", [hidden]);
    TVLibrary.create({root: document.getElementById("library"), provider: cached, store}).open("home");
  });
  const key = '[data-lib-key="home-movie/movie:3"]';
  await page.locator(key).focus();
  await page.waitForFunction(() => typeof finish === "function");
  const during = await page.evaluate(() => {
    const selected = document.activeElement;
    window.oldButton = selected;
    window.oldArt = selected.querySelector(".lib-art");
    const body = selected.closest(".lib-rail-body");
    window.flashes = [];
    oldButton.addEventListener("blur", () => flashes.push(1));
    new MutationObserver(() => {
      if (!oldButton.isConnected || !body.contains(oldArt) || body.querySelector(".lib-notice")) flashes.push(1);
    }).observe(body, {childList: true, subtree: true});
    return [body.querySelectorAll(".lib-card:not(.lib-card-more)").length, !!body.querySelector(".lib-notice"),
      !!document.querySelector('[data-lib-key="home-live/live:hidden"]')];
  });
  assert.deepEqual(during, [8, false, false]);
  await page.evaluate(() => finish());
  await page.locator('[data-lib-key="home-movie/movie:23"]').waitFor();
  assert.deepEqual(await page.evaluate(() => [oldButton === document.activeElement, oldArt.isConnected, flashes.length,
    oldButton.parentElement.firstElementChild.tvItem.id, oldButton.parentElement.children[1].title]), [true, true, 0, "7", "Updated"]);
});

test("deferred feature scripts deduplicate, retry failed loads and honor Back during player startup", async t => {
  const page = await open(t);
  const result = await page.evaluate(async () => {
    const queued = [], played = [], errors = [];
    const append = document.head.appendChild;
    document.head.appendChild = function (script) { queued.push(script); return script; };
    try {
      const qr = TVStartup.qr(), same = qr === TVStartup.qr();
      queued[0].onerror();
      await qr.catch(() => {});
      const retry = TVStartup.qr();
      queued[1].onload();
      await retry;
      window.tizen = {};
      let inGuide = false;
      window.TVPlayer = {create: () => ({
        open: item => played.push(item.id), close: () => true, isOpen: () => true, handleKey: event => played.push(event.key),
        isPreview: () => inGuide, preview() { inGuide = true; played.push("guide"); return true; },
        expand() { inGuide = false; return true; }, selectChannel: item => { played.push(item.id); return true; }
      })};
      const opener = document.createElement("button"), screen = document.createElement("div");
      screen.hidden = true;
      screen.tabIndex = -1;
      document.body.append(opener, screen);
      opener.focus();
      const player = TVStartup.player({root:screen}, e => errors.push(e));
      const cold = [player.isPreview(), player.preview(), player.expand(), player.selectChannel({}), queued.length];
      const first = player.open({id: "abandoned", kind: "live"});
      const pending = player.isOpen() && document.activeElement === screen && screen.getAttribute("aria-busy") === "true";
      const loading = [player.preview(), player.isPreview(), player.expand(), player.preview()];
      player.handleKey({key:"9"});
      const back = player.handleKey({keyCode: 10009}) && document.activeElement === opener &&
        screen.hidden && !screen.hasAttribute("aria-busy");
      queued.slice(2).forEach(s => s.onload());
      await first;
      const second = player.open({id: "replaced", kind: "live"}, {program: {}});
      const archive = player.preview();
      const last = player.open({id: "selected", kind: "live"});
      player.handleKey({key:"Unidentified"}, "1");
      player.handleKey({key:"1", repeat:true});
      player.handleKey({key:"2"});
      player.handleKey({key:"Enter"});
      player.preview();
      await Promise.all([second, last]);
      const loaded = [player.isPreview() && !screen.hasAttribute("aria-busy"), player.selectChannel({id:"tuned"}), player.expand(), player.isPreview(), player.preview()];
      return {same, pending, back, cold, loading, archive, loaded, errors, played, files: queued.map(s => s.getAttribute("src"))};
    } finally { document.head.appendChild = append; }
  });
  assert.deepEqual(result, {same:true, pending:true, back:true, cold:[false,false,false,false,2],
    loading:[true,false,true,true], archive:false, loaded:[true,true,true,false,true], errors:[], played:["selected","1","2","Enter","guide","tuned","guide"],
    files:["qrcode-1.4.4.js","qrcode-1.4.4.js","player.js","live-pause.js","subtitles.js","media-tracks.js","subtitle-policy.js","$WEBAPIS/webapis/webapis.js"]});
});

test("an optional subtitle script that fails to load never stops the player opening", async t => {
  const page = await open(t);
  const result = await page.evaluate(async () => {
    const queued = [], played = [], errors = [];
    const append = document.head.appendChild;
    document.head.appendChild = function (script) { queued.push(script); return script; };
    try {
      window.TVPlayer = {create: () => ({open: item => played.push(item.id), close: () => true, isOpen: () => true, isPreview: () => false})};
      const player = TVStartup.player({subtitleAccount: {}}, e => errors.push(e));
      const opening = player.open({id: "film", kind: "movie"});
      for (const script of queued) {
        if (/subtitle-(policy|feed|align|online)|media-tracks/.test(script.getAttribute("src"))) script.onerror(); else script.onload();
      }
      await opening;
      return {played, errors, files: queued.map(s => s.getAttribute("src"))};
    } finally { document.head.appendChild = append; }
  });
  assert.deepEqual(result.errors, []);
  assert.deepEqual(result.played, ["film"]);
  assert.deepEqual(result.files, ["player.js", "live-pause.js", "subtitles.js", "media-tracks.js", "subtitle-policy.js", "subtitle-feed.js", "subtitle-align.js", "subtitle-online.js"]);
});

test("the file widget loads WASM only for its first worker-sized search", async t => {
  const page = await open(t);
  const result = await page.evaluate(async () => {
    // The shared worker parity fixture preloads the bytes. Exercise a fresh
    // search here with the same initially undefined global as the widget.
    window.TVSearchWasm = undefined;
    const index = TVSearch.create(), row = {id: "1", title: "Café"};
    const small = await index.matches("movie", [row], "cafe", () => true);
    const before = window.TVSearchWasm;
    const many = Array.from({length: 2100}, (_, i) => i ? {id:String(i+1),title:"Other"} : row);
    const large = await index.matches("movie", many, "cafe", () => true);
    index.close();
    return [small[0] === row, before === undefined, large[0] === row, typeof TVSearchWasm === "string"];
  });
  assert.deepEqual(result, [true, true, true, true]);
});
