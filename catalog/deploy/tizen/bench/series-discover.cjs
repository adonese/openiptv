// Signed-in Series tab: first paint, long tasks and held navigation at 6× CPU throttle.
// node deploy/tizen/bench/series-discover.cjs [runs] [saved shows]
// TIZEN_ROOT=<another deploy/tizen> measures that tree with the same fixture, e.g. main's.
// A synthetic account session answers every catalog read inside the page; nothing leaves it.
const {chromium} = require("playwright");
const {execFileSync} = require("node:child_process");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const {pathToFileURL} = require("node:url");

const tizen = path.resolve(process.env.TIZEN_ROOT || path.join(__dirname, ".."));

// Evaluated in the page: build the account fixture, open Series, then hold Right and Down.
async function sample({saved, seconds}) {
  const day = 86400000, now = Date.now();
  const iso = offset => new Date(now + offset * day).toISOString();
  const date = offset => {
    const d = new Date(now + offset * day);
    return [d.getFullYear(), String(d.getMonth() + 1).padStart(2, "0"), String(d.getDate()).padStart(2, "0")].join("-");
  };
  const series = (id, extra = {}) => ({id: "1:series:" + id, remote_id: id, provider_id: 1, type: "SERIES", name: "Show " + id,
    active: true, plot: "A synthetic show.", rating: 7.5, year: 2020, genres: ["drama"],
    presentation: {canonical_title: "show " + id, year: 2020}, ...extra});
  const reads = {episodes: 0, progress: 0, favorites: 0, bytes: 0};
  // A third of the saved shows changed listing since their save; half of those have a new episode.
  const favorites = Array.from({length: saved}, (_, i) => ({media_id: "1:series:fav" + i, event_at: iso(-1 - i),
    media: series("fav" + i, {added_at: iso(i % 3 === 0 ? 0 : -60)})}));
  const continuing = Array.from({length: Math.min(8, saved)}, (_, i) => ({kind: "EPISODE", id: "c" + i,
    media_id: "1:episode:fav" + i + "e2", provider_id: 1, continuation_type: "CONTINUE", parent_series: series("fav" + i),
    episode: {id: "1:episode:fav" + i + "e2", series_id: "1:series:fav" + i, series_remote_id: "fav" + i, provider_id: 1,
      name: "Two", season_number: 1, episode_number: 2},
    progress: {media_id: "1:episode:fav" + i + "e2", media_type: "EPISODE", parent_series_id: "1:series:fav" + i,
      season_number: 1, episode_number: 2, position_ms: 60000, duration_ms: 1800000, played_at: iso(-3)}}));
  const picks = Array.from({length: 24}, (_, i) => ({id: "p" + i, provider_id: 1, kind: "SERIES", media_id: "1:series:pick" + i,
    media: series("pick" + i), delivery_id: "d" + i, source_section_id: "for_you"}));
  const home = {sections: [{id: "for_you", title: "For you", items: picks}, {id: "CONTINUATION", title: "Continue watching", items: continuing}]};
  function answer(path) {
    const url = new URL(path, "https://fixture.invalid"), route = decodeURIComponent(url.pathname), q = url.searchParams;
    if (route === "/v1/me/home") return home;
    if (route === "/v1/me/favorites") { reads.favorites++; return {items: favorites}; }
    if (route === "/v1/genres") return {items: Array.from({length: 23}, (_, i) => ({id: "g" + i, name: "Genre " + i, count: 400 + i}))};
    if (route === "/v1/media") {
      const limit = Number(q.get("limit") || 60), sort = q.get("sort") || "";
      return {items: Array.from({length: limit}, (_, i) => series(sort + i)), next_cursor: ""};
    }
    if (route.endsWith("/episodes")) {
      reads.episodes++;
      const id = route.split("/")[3].slice("1:series:".length), fresh = Number(id.slice(3)) % 6 === 0;
      return {items: Array.from({length: 40}, (_, i) => ({id: "1:episode:" + id + "e" + (i + 1), series_id: "1:series:" + id,
        series_remote_id: id, provider_id: 1, season_number: 1 + Math.floor(i / 10), episode_number: i % 10 + 1, name: "Episode " + i,
        air_date: date(fresh && i === 39 ? 0 : -400 + i), stream_url: "https://content.invalid/" + id + i + ".mp4"}))};
    }
    if (route.startsWith("/v1/me/progress/")) { reads.progress++; const e = new Error("Not found"); e.status = 404; throw e; }
    if (route === "/v1/me/sync") return {results: []};
    return {items: []};
  }
  const cfg = {type: "xtream", baseUrl: "https://source.invalid", username: "bench", password: "bench"};
  const status = {signedIn: true, scope: "bench/viewer", providers: [{id: "managed", kind: "xtream", revision: 1,
    config: {endpoint: cfg.baseUrl, username: cfg.username, password: cfg.password}}]};
  const session = {status: () => status, async catalog(path) {
    await new Promise(resolve => setTimeout(resolve, 30));
    const body = answer(path);
    reads.bytes += JSON.stringify(body).length;
    return body;
  }};
  const records = new Map();
  const storage = {get length() { return records.size; }, key: i => Array.from(records.keys())[i],
    getItem: key => records.get(key) ?? null, setItem: (key, value) => records.set(key, String(value)), removeItem: key => records.delete(key)};
  const feed = await TVProfileFeed.bind(session, cfg);
  const activity = TVProfileActivity.create({session, storage, scope: feed.scope, providerId: feed.providerId,
    identify: feed.identify, fetchFavorites: feed.favorites});
  const local = TVState.library(storage, "bench", () => {}, true);
  const store = activity.wrapStore(local);
  const provider = {categories: async () => [{id: "1", name: "Provider"}], list: async () => [],
    series: async item => ({item, seasons: []}), movie: async item => item};
  const root = document.querySelector("#library");
  const library = TVLibrary.create({root, provider, store, profileFeed: feed, activity, play() {}});
  // The viewer's account favorites are known from Home before Series opens, as on the TV.
  if (store.refreshFavorites) await store.refreshFavorites();
  const tasks = [];
  const observer = new PerformanceObserver(list => tasks.push(...list.getEntries()));
  observer.observe({entryTypes: ["longtask"]});
  const frame = () => new Promise(requestAnimationFrame);
  async function until(test, label) {
    const end = performance.now() + 20000;
    while (!test()) {
      if (performance.now() > end) throw Error("Timed out at " + label);
      await frame();
    }
  }
  const start = performance.now();
  library.open("series");
  await until(() => root.querySelector(".lib-discover .lib-card"), "first card");
  await frame(); await frame();
  const firstCardMs = performance.now() - start;
  await until(() => root.querySelector('[data-scroll-key="rail/discover-rated"] .lib-card'), "rated rail");
  await frame(); await frame();
  const railsMs = performance.now() - start;
  // Let the background new-episode check finish before holding keys.
  await new Promise(resolve => setTimeout(resolve, 2500));
  const openTasks = tasks.filter(t => t.startTime >= start).map(t => t.duration);
  const first = root.querySelector(".lib-discover .lib-card");
  first.focus();
  const frames = [], held = [];
  let last, raf, moves = 0;
  const tick = stamp => { if (last !== undefined) frames.push(stamp - last); last = stamp; raf = requestAnimationFrame(tick); };
  const holdStart = performance.now();
  raf = requestAnimationFrame(tick);
  TVFocus.setFast(true);
  // Along a rail and back, a rail down each time, then up to the top: the moves a held key makes.
  const R = [1, 0], L = [-1, 0], D = [0, 1], U = [0, -1];
  const pattern = [...Array(12).fill(R), D, ...Array(12).fill(L), D, ...Array(12).fill(R), D, ...Array(12).fill(L), U, U, U];
  while (performance.now() - holdStart < seconds * 1000) {
    TVFocus.move(pattern[moves % pattern.length]);
    moves++;
    await new Promise(resolve => setTimeout(resolve, 85));
  }
  TVFocus.setFast(false);
  cancelAnimationFrame(raf);
  held.push(...tasks.filter(t => t.startTime >= holdStart).map(t => t.duration));
  observer.disconnect();
  const summary = list => {
    const sorted = list.slice().sort((a, b) => a - b), p = n => sorted.length ? Math.round(sorted[Math.ceil(n * sorted.length) - 1] * 10) / 10 : 0;
    return {count: sorted.length, p50: p(.5), p95: p(.95), max: p(1)};
  };
  const result = {firstCardMs: Math.round(firstCardMs), railsMs: Math.round(railsMs), openLongTasks: summary(openTasks),
    moves, heldFrameMs: summary(frames), heldLongTasks: summary(held),
    myShowsCards: root.querySelectorAll('[data-scroll-key="rail/discover-saved"] .lib-card:not(.lib-card-more)').length,
    newEpisodeFlags: root.querySelectorAll(".lib-flags.is-episode").length, reads};
  library.destroy();
  activity.close();
  return result;
}

async function run() {
  const runs = Number(process.argv[2] || 5), saved = Number(process.argv[3] ?? 30);
  if (!Number.isInteger(runs) || runs < 1 || runs > 40 || !Number.isInteger(saved) || saved < 0 || saved > 500) {
    throw Error("Usage: node series-discover.cjs [1–40 runs] [0–500 saved shows]");
  }
  const stage = fs.mkdtempSync(path.join(os.tmpdir(), "tv-series-bench-"));
  let browser;
  try {
    execFileSync("python3", [path.join(tizen, "prepare.py"), stage, "--fixture-services"], {env: {...process.env, OPENIPTV_SPLIT_SCRIPTS: "1"}});
    const tags = fs.readFileSync(path.join(stage, "index.html"), "utf8").match(/<script\b[^>]*src="[^"]+"[^>]*><\/script>/g);
    fs.writeFileSync(path.join(stage, "bench.html"), '<!doctype html><meta charset="utf-8"><link rel="stylesheet" href="launch.css">' +
      '<link rel="stylesheet" href="library.css">' + tags.filter(tag => !tag.includes('"launch.js"') && !tag.includes('"config.js"')).join("") +
      '<div id="shell"><main id="library" class="tv-library"></main></div>');
    browser = await chromium.launch({executablePath: process.env.CHROMIUM || undefined});
    const results = [];
    // The first page in a browser also pays for compiling the app; it is not counted.
    for (let i = -1; i < runs; i++) {
      const page = await browser.newPage({viewport: {width: 1920, height: 1080}});
      await page.route(/^https?:/, route => route.abort());
      const cdp = await page.context().newCDPSession(page);
      await page.goto(pathToFileURL(path.join(stage, "bench.html")).href);
      await cdp.send("Emulation.setCPUThrottlingRate", {rate: 6});
      const result = await page.evaluate(sample, {saved, seconds: 8});
      if (i >= 0) results.push(result);
      await page.close();
    }
    const median = pick => {
      const values = results.map(pick).sort((a, b) => a - b);
      return values[Math.floor(values.length / 2)];
    };
    console.log(JSON.stringify({tree: tizen, chromium: browser.version(), runs, saved,
      median: {firstCardMs: median(r => r.firstCardMs), railsMs: median(r => r.railsMs),
        openLongTaskCount: median(r => r.openLongTasks.count), openLongTaskMaxMs: median(r => r.openLongTasks.max),
        heldFrameP95Ms: median(r => r.heldFrameMs.p95), heldLongTaskCount: median(r => r.heldLongTasks.count),
        heldLongTaskMaxMs: median(r => r.heldLongTasks.max)},
      last: results.at(-1)}, null, 2));
  } finally {
    if (browser) await browser.close();
    fs.rmSync(stage, {recursive: true, force: true});
  }
}
if (require.main === module) run().catch(error => { console.error(error.message); process.exitCode = 1; });
module.exports = {sample};
