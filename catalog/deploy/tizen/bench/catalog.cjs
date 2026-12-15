// Run with the widget test suite's Playwright installation. All traffic stays on loopback.
const {chromium} = require("playwright");
const assert = require("node:assert/strict");
const {execFileSync} = require("node:child_process");
const fs = require("node:fs");
const http = require("node:http");
const os = require("node:os");
const path = require("node:path");
const {pathToFileURL} = require("node:url");

const tizen = path.resolve(process.env.TIZEN_ROOT || path.join(__dirname, ".."));
const sizes = {get_vod_streams: 150000, get_series: 30000, get_live_streams: 25000};
const titles = ["Café Soleil", "ليلة المدينة", "Harbor Lights", "銀河 Station", "La Forêt", "Morning News"];
function fixtures() {
  const bodies = {};
  for (const [action, count] of Object.entries(sizes)) {
    const id = action === "get_series" ? "series_id" : "stream_id";
    bodies[action] = Buffer.from(JSON.stringify(Array.from({length: count}, (_, i) => ({
      [id]: i + 1, category_id: String(i % 43), name: titles[i % titles.length] + " " + i.toString(36) + " Edition " + i,
      year: String(1990 + i % 36), rating: String(1 + i % 10), genre: "Drama", plot: "A synthetic catalog entry."
    }))));
  }
  bodies.playlist = Buffer.from("#EXTM3U\n" + Array.from({length: 25000}, (_, i) =>
    '#EXTINF:-1 tvg-id="ch' + i + '" group-title="Group ' + i % 43 + '",' + titles[i % 6] + " " + i + "\n/live/" + i + ".ts\n").join(""));
  return bodies;
}

async function run() {
  const bodies = fixtures();
  const stage = fs.mkdtempSync(path.join(os.tmpdir(), "tv-perf-"));
  const server = http.createServer((req, res) => {
    const url = new URL(req.url, "http://localhost");
    const body = bodies[url.pathname === "/list.m3u" ? "playlist" : url.searchParams.get("action")];
    if (!body) { res.writeHead(404); res.end(); return; }
    res.writeHead(200, {"Access-Control-Allow-Origin": "*", "Cache-Control": "no-store", "Content-Length": body.length,
      "Content-Type": url.pathname === "/list.m3u" ? "audio/x-mpegurl" : "application/json"});
    res.end(body);
  });
  let browser;
  const backend = process.env.SEARCH_BACKEND || "wasm";
  assert.ok(["wasm", "js", "window"].includes(backend));
  try {
    execFileSync("python3", [path.join(tizen, "prepare.py"), stage, "--fixture-services"],
      {env: {...process.env, OPENIPTV_SPLIT_SCRIPTS: "1"}});
    const tags = fs.readFileSync(path.join(stage, "index.html"), "utf8").match(/<script\b[^>]*src="[^"]+"[^>]*><\/script>/g);
    // Load the packaged dependencies in order. Supply a library host and synthetic provider ourselves.
    fs.writeFileSync(path.join(stage, "bench.html"), '<!doctype html><meta charset="utf-8"><link rel="stylesheet" href="library.css">' +
      tags.filter(tag => !tag.includes('"launch.js"') && !tag.includes('"config.js"')).join("") + '<main id="library"></main>');
    await new Promise(resolve => server.listen(0, "127.0.0.1", resolve));
    const base = "http://127.0.0.1:" + server.address().port;
    browser = await chromium.launch({executablePath: process.env.CHROMIUM || undefined});
    const page = await browser.newPage({viewport: {width: 1920, height: 1080}});
    await page.addInitScript(backend => {
      window.engines = [];
      const NativeWorker = Worker;
      window.Worker = class extends NativeWorker {
        constructor(...args) {
          if (backend === "window") throw Error("Window fallback requested");
          super(...args);
          this.addEventListener("message", ({data}) => { if (data.engine) engines.push(data.engine); });
        }
      };
    }, backend);
    const cdp = await page.context().newCDPSession(page);
    await cdp.send("Emulation.setCPUThrottlingRate", {rate: 6});
    const url = pathToFileURL(path.join(stage, "bench.html")).href;
    const result = {chromium: browser.version(), cpuRate: 6, bytes: Object.fromEntries(Object.entries(bodies).map(([k, b]) => [k, b.length]))};
    await page.goto(url);
    result.transferMs = await page.evaluate(async base => {
      const t = performance.now();
      await (await fetch(base + "/player_api.php?action=get_vod_streams")).arrayBuffer();
      return Math.round(performance.now() - t);
    }, base);

    for (const pass of ["cold", "reopen"]) {
      if (pass === "reopen") await page.reload();
      result[pass] = await page.evaluate(async ({base, backend}) => {
        if (backend === "js") window.TVSearchWasm = "";
        const longTasks = [];
        const observer = new PerformanceObserver(list => longTasks.push(...list.getEntries().map(e => e.duration)));
        observer.observe({type: "longtask"});
        const elapsed = t => Math.round(performance.now() - t);
        const cfg = {baseUrl: base, username: "synthetic", password: "fixture"};
        const provider = TVProvider.create(cfg);
        const reads = {};
        const cached = TVCatalogCache.wrap({...provider, async list(kind, group, progress) {
          const t = performance.now();
          let firstMs;
          const rows = await provider.list(kind, group, count => {
            if (firstMs === undefined && count) firstMs = elapsed(t);
            progress(count);
          });
          reads[kind] = {ms: elapsed(t), firstProgressMs: firstMs, count: rows.length};
          return rows;
        }}, "synthetic");
        const host = document.getElementById("library");
        const store = TVState.library(localStorage, "synthetic", () => {});
        const lib = TVLibrary.create({root: host, store, provider: cached});
        lib.open("search");
        const input = host.querySelector("input");
        // Resolve on the rendering opportunity following all three populated result shelves (grids on older widget revisions).
        async function type(query) {
          const start = performance.now();
          input.value = query;
          input.dispatchEvent(new Event("input", {bubbles: true}));
          return new Promise((resolve, reject) => {
            const timeout = setTimeout(() => { observer.disconnect(); reject(Error("Search did not finish")); }, 180000);
            const observer = new MutationObserver(() => {
              if (host.querySelectorAll(".lib-results .lib-track, .lib-grid").length !== 3) return;
              observer.disconnect();
              requestAnimationFrame(() => requestAnimationFrame(() => {
                clearTimeout(timeout);
                resolve(elapsed(start));
              }));
            });
            observer.observe(host, {subtree: true, childList: true});
          });
        }
        const firstSearchMs = await type("cafe");
        const typingMs = [];
        for (const q of ["harb", "harbo", "harbor", "edition 11", "soleil"]) typingMs.push(await type(q));
        observer.disconnect();
        window.finishPhase = () => { lib.destroy(); cached.close(); };
        return {firstSearchMs, typingMs, reads, engines, longTaskCount: longTasks.length,
          maxTaskMs: Math.round(Math.max(0, ...longTasks))};
      }, {base, backend});
      await cdp.send("HeapProfiler.collectGarbage");
      result[pass].pageHeapMiB = Math.round((await cdp.send("Runtime.getHeapUsage")).usedSize / 1048576);
      await page.evaluate(() => { finishPhase(); delete window.finishPhase; });
      for (const [kind, read] of Object.entries(result[pass].reads)) {
        assert.equal(read.count, {live: 25000, movie: 150000, series: 30000}[kind]);
      }
    }

    result.other = await page.evaluate(async base => {
      const elapsed = t => Math.round(performance.now() - t);
      let t = performance.now(), firstM3uProgressMs;
      const playlist = TVPlaylist.create({url: base + "/list.m3u"});
      const channels = await playlist.list("live", undefined, count => {
        if (count && firstM3uProgressMs === undefined) firstM3uProgressMs = elapsed(t);
      });
      const m3uMs = elapsed(t);
      const rows = channels.slice(0, 6968);
      // Wait for the actual IndexedDB commit before creating the warm client.
      const fake = {list: async () => rows, close() {}};
      const cache = TVCatalogCache.wrap(fake, "bench-page");
      t = performance.now();
      await cache.list("live", "sample");
      const db = await new Promise(resolve => {
        const req = indexedDB.open("openiptv.tv.catalog");
        req.onsuccess = () => resolve(req.result);
      });
      const key = ["bench-page", "live", "sample"];
      let record;
      while (!record && elapsed(t) < 15000) {
        await new Promise(r => setTimeout(r, 5));
        record = await new Promise(resolve => {
          const read = db.transaction("pages").objectStore("pages").get(key);
          read.onsuccess = () => resolve(read.result);
        });
      }
      if (!record) throw Error("Missing sample cache page");
      const commitMs = elapsed(t);
      cache.close();
      const warm = TVCatalogCache.wrap({list() { throw Error("Expected warm hit"); }, close() {}}, "bench-page");
      t = performance.now();
      const count = (await warm.list("live", "sample")).length;
      const warmMs = elapsed(t);
      const all = await new Promise(resolve => {
        const read = db.transaction("pages").objectStore("pages").getAll();
        read.onsuccess = () => resolve(read.result);
      });
      const snapshots = all.filter(r => r.pages).map(r => ({rows: r.count, bytes: r.size}));
      warm.close(); db.close(); playlist.close();
      return {m3uMs, firstM3uProgressMs, snapshots, m3uCount: channels.length, cache: {count, commitMs, warmMs, chars: record.size}};
    }, base);
    result.shelf = await page.evaluate(async () => {
      const cfg = {baseUrl: "https://synthetic.invalid", username: "synthetic", password: "fixture"};
      const encoder = new TextEncoder();
      let started, finished, done;
      const drained = new Promise(resolve => { done = resolve; });
      const provider = TVProvider.create(cfg, async address => {
        const action = new URL(address).searchParams.get("action");
        if (action.endsWith("_categories")) return Response.json([{category_id: "1"}]);
        if (action !== "get_vod_streams") return Response.json([]);
        const prefix = Array.from({length: 48}, (_, i) => ({stream_id: i + 1, name: "Title " + i}));
        return new Response(new ReadableStream({start(c) {
          started = performance.now();
          c.enqueue(encoder.encode(JSON.stringify(prefix).slice(0, -1) + ","));
          setTimeout(() => {
            c.enqueue(encoder.encode('{"stream_id":49,"name":"Last"}]'));
            c.close();
            finished = performance.now();
            done();
          }, 500);
        }}));
      });
      const cached = TVCatalogCache.wrap(provider, "shelf");
      const host = document.getElementById("library");
      const lib = TVLibrary.create({root: host, provider: cached, store: TVState.library(localStorage, "shelf", () => {})});
      const painted = new Promise((resolve, reject) => {
        const deadline = setTimeout(() => reject(Error("Shelf did not render")), 10000);
        const observer = new MutationObserver(() => {
          if (!host.querySelector('[data-lib-key="home-movie/movie:1"]')) return;
          observer.disconnect();
          clearTimeout(deadline);
          requestAnimationFrame(() => requestAnimationFrame(() => resolve(performance.now())));
        });
        observer.observe(host, {subtree: true, childList: true});
      });
      lib.open("home");
      const time = await painted;
      await drained;
      lib.destroy(); cached.close();
      return {firstCardsMs: Math.round(time - started), streamClosedMs: Math.round(finished - started)};
    });
    assert.equal(result.other.m3uCount, 25000);
    assert.equal(result.other.cache.count, 6968);
    console.log(JSON.stringify(result, null, 2));
  } finally {
    if (browser) await browser.close();
    await new Promise(resolve => server.close(resolve));
    fs.rmSync(stage, {recursive: true, force: true});
  }
}
run().catch(error => { console.error(error.message); process.exitCode = 1; });
