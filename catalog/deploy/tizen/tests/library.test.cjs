const {before, after, test} = require("node:test");
const assert = require("node:assert/strict");
const path = require("node:path");
const {counters, settleFrames} = require("../bench/memory-counters.cjs");
const {libraryTitles} = require("./fixtures/home.cjs");
const {chromium} = require("playwright");

let browser;
before(async () => { browser = await chromium.launch(); });
after(async () => { if (browser) await browser.close(); });

// Exercise the same DOM, focus, async navigation and storage contract as the TV
// without a provider login, hosted site or media connection.
async function launch(t, options = {}) {
  const page = await browser.newPage({viewport: {width: 1280, height: 720}});
  // A fixed starting time (Home by time of day); the clock then runs on as usual.
  if (options.time !== undefined) await page.clock.install({time: options.time});
  t.after(() => page.close());
  const errors = [];
  page.on("pageerror", error => errors.push(error.message));
  t.after(() => assert.deepEqual(errors, []));
  page.setDefaultTimeout(20000);
  await page.setContent('<!doctype html><html><body><div id="shell"><aside><button id="nav">Menu</button></aside><main id="library"></main></div></body></html>');
  await page.addStyleTag({path: path.join(__dirname, "../app/launch.css")});
  await page.addStyleTag({path: path.join(__dirname, "../app/library.css")});
  await page.addScriptTag({path: path.join(__dirname, "../app/format.js")});
  await page.addScriptTag({path: path.join(__dirname, "../app/focus.js")});
  await page.addScriptTag({path: path.join(__dirname, "../app/ui.js")});
  await page.addScriptTag({path: path.join(__dirname, "../app/startup.js")});
  await page.addScriptTag({path: path.join(__dirname, "../app/sports.js")});
  await page.addScriptTag({path: path.join(__dirname, "../app/home-rows.js")});
  await page.addScriptTag({path: path.join(__dirname, "../app/daypart.js")});
  await page.addScriptTag({path: path.join(__dirname, "../app/search.js")});
  await page.addScriptTag({path: path.join(__dirname, "../app/memory.js")});
  await page.addScriptTag({path: path.join(__dirname, "../app/live-directory.js")});
  await page.addScriptTag({path: path.join(__dirname, "../app/editions.js")});
  await page.addScriptTag({path: path.join(__dirname, "../app/favorites.js")});
  await page.addScriptTag({path: path.join(__dirname, "../app/library.js")});
  await page.evaluate(titles => {
    const calls = [], plays = [], routes = [];
    const waits = new Map(), progress = new Map(), favorites = new Map(), hidden = new Set();
    const key = item => item.kind + ":" + item.id;
    const hold = name => {
      let release;
      const promise = new Promise(resolve => { release = resolve; });
      waits.set(name, {promise, release});
    };
    async function read(name) {
      calls.push(name);
      if (waits.has(name)) await waits.get(name).promise;
      if (fixture.fail === name) throw new Error("Fixture failure");
    }
    function release(name) {
      waits.get(name).release();
      waits.delete(name);
    }
    const series = {kind: "series", id: "s", title: "Harbor", categoryId: "1"};
    const {movies, live} = titles;
    const episode = (id, season, number) => ({
      kind: "episode", id: String(id), title: "Episode " + id, seriesId: "s", seriesTitle: "Harbor", season, number
    });
    const seasons = [{number: 1, episodes: [episode(20, 1, 1), episode(21, 1, 2)]}, {number: 2, episodes: [episode(22, 2, 1)]}];
    const provider = {
      async categories(kind) {
        await read("categories/" + kind);
        return [{id: "1", name: "First"}, {id: "2", name: "Second"}];
      },
      async list(kind, group, onProgress) {
        if (onProgress) onProgress(42);
        await read(kind + "/" + (group || "all"));
        const items = {movie: movies, series: [series], live}[kind];
        return group ? items.filter(item => item.categoryId === group) : items;
      },
      async movie(item) {
        await read("detail/" + item.id);
        return Object.assign({}, item, {plot: "Extended movie plot", director: "A director"});
      },
      async series(item) {
        await read("series-detail/" + item.id);
        return {item, seasons};
      },
      async guide(item) {
        await read("guide/" + item.id);
        const now = Date.now();
        return [
          {id: "a", title: "Earlier news", start: now - 7200000, end: now - 3600000, catchup: true},
          {id: "b", title: "The briefing", start: now - 3600000, end: now + 1800000, catchup: true},
          {id: "c", title: "Afternoon news", start: now + 1800000, end: now + 3600000, catchup: false}
        ];
      }
    };
    const savedTimes = new Map();
    const store = {
      favorites: () => Array.from(favorites.values()),
      toggleFavorite(item) {
        if (favorites.has(key(item))) favorites.delete(key(item));
        else { favorites.set(key(item), item); savedTimes.set(key(item), Date.now()); }
      },
      savedAt: item => favorites.has(key(item)) ? savedTimes.get(key(item)) : 0,
      hideChannel(item, hide) { if (hide) hidden.add(key(item)); else hidden.delete(key(item)); },
      isHidden: item => hidden.has(key(item)),
      continuing: () => Array.from(progress.values()).reverse().filter(row => row.position > 0 && !row.completed).map(row => row.item),
      progress: item => progress.get(key(item)),
      setProgress(item, value) { progress.set(key(item), Object.assign({item}, value)); }
    };
    const library = TVLibrary.create({root: document.getElementById("library"), provider, store,
      play: (item, options) => plays.push({item, options}), onRoute: section => routes.push(section)});
    window.fixture = {library, provider, store, calls, plays, routes, hold, release, live, movies, series, seasons};
  }, libraryTitles());
  return page;
}

// Exercise the actual account binding, library and activity outbox together.
// All responses and acknowledgments stay inside this synthetic browser session.
async function profilePage(t, defer = false, configure, options) {
  const page = await launch(t, options);
  for (const filename of ["state.js", "provider.js", "profile-feed.js", "viewing-context.js", "profile-activity.js"]) {
    await page.addScriptTag({path: path.join(__dirname, "../app/" + filename)});
  }
  await page.evaluate(async ({defer, checkpoint}) => {
    const f = fixture;
    f.library.destroy();
    const cfg = {type: "xtream", baseUrl: "https://source.example", username: "viewer", password: "fixture"};
    const managed = {id: "managed-1", kind: "xtream", revision: 3, config: {endpoint: cfg.baseUrl, username: cfg.username, password: cfg.password}};
    const status = {signedIn: true, scope: "household/viewer", providers: [managed]};
    const events = [], reads = [];
    function media(kind, id, title) {
      return {id: "1:" + kind + ":" + id, remote_id: id, provider_id: 1, type: kind.toUpperCase(), name: title, active: true};
    }
    function recommend(kind, id, title, rank) {
      const row = media(kind, id, title);
      return {id: "pick-" + rank, continuation_type:"START", allowed_actions:["NOT_INTERESTED","MORE_LIKE_THIS"], source_section_id: "new_for_you", delivery_id: "delivery-" + rank,
        media_id: row.id, provider_id: 1, media: row, kind: row.type, row_index: 0, rank};
    }
    const show = recommend("series", "s", "Harbor", 1), channel = recommend("live", "1", "Café News", 2);
    const movies = Array.from({length: 6}, (_, i) => recommend("movie", String(i), "Account movie " + i, i + 3));
    movies[0].media.stream_url = "https://content.example/cut-0.webm";
    const continued = {kind: "EPISODE", id: "continue-21", media_id: "1:episode:21", provider_id: 1,
      continuation_type: "CONTINUE", parent_series: show.media,
      episode: {id: "1:episode:21", series_id: show.media.id, series_remote_id: "s", provider_id: 1,
        name: "The Pier", season_number: 1, episode_number: 2, stream_url: "https://content.example/episode-21.mp4"},
      progress: {media_id: "1:episode:21", media_type: "EPISODE", parent_series_id: show.media.id, season_number: 1,
        episode_number: 2, position_ms: 600000, duration_ms: 1800000, played_at: "2025-07-02T10:00:00Z"}};
    const home = {snapshot_id: "snapshot-17", algorithm_version: "model-2", sections: [
      {id: "PERSONALIZED", title: "For you", items: [show, channel, ...movies]},
      {id: "CONTINUATION", title: "Continue watching", items: [continued]}
    ]};
    let finish;
    const waiting = defer && new Promise(resolve => { finish = resolve; });
    const session = {status: () => status, async catalog(path, opt) {
      if (f.directoryReply) {
        const reply = f.directoryReply(path, opt);
        if (reply !== undefined) return reply;
      }
      if (path.startsWith("/v1/me/home?")) {
        reads.push([path, opt.scope, opt.providerId]);
        if (waiting) await waiting;
        if (f.feedFailure) throw new Error("Offline");
        return home;
      }
      if (path.startsWith("/v1/me/search/suggestions")) {
        reads.push([path, opt.scope, opt.providerId]);
        const typed = new URL(path, "https://catalog.example").searchParams.get("q");
        // Typed queries get title completions; artwork URLs must never reach the page.
        if (typed) return {query: typed, recent_searches: [], suggestions: [
          {query: "Harbor Lights", media_id: "m-1", title: "Harbor Lights", type: "MOVIE", poster_url: "https://img.example/harbor.jpg"},
          {query: typed, media_id: "m-2", title: typed, type: "SERIES"},
          {query: "Harbor Watch", media_id: "m-3", title: "Harbor Watch", type: "LIVE"},
          {query: "harbor lights", media_id: "m-4", title: "harbor lights", type: "SERIES"}]};
        return {query: "", suggestions: [], recent_searches: [{query: "harbor", type: ""}, {query: "Harbor", type: "MOVIE"}, {query: "cafe", type: ""}]};
      }
      if (path === "/v1/me/search/history") {
        reads.push([path, opt.scope, opt.providerId, opt.method, JSON.stringify(opt.body)]);
        return {};
      }
      if (path.startsWith("/v1/genres?")) {
        if (f.genreDelay) await new Promise(resolve => setTimeout(resolve, f.genreDelay));
        return {items: [{id: "comedy", name: "Comedy", count: 130}, {id: "war", name: "War", count: 0}]};
      }
      if (path.startsWith("/v1/media?") && !new URL(path, "https://catalog.example").searchParams.has("q")) {
        // Discover and paged lists: 130 comedies in pages, newest first.
        const query = new URL(path, "https://catalog.example").searchParams;
        f.pages = (f.pages || []).concat([[query.get("type"), query.get("genre"), query.get("sort"), query.get("cursor"), query.get("limit")]]);
        const offset = Number(query.get("cursor") || 0), limit = Number(query.get("limit"));
        if (query.has("category_id") && query.get("type") === "MOVIE") {
          const movies = f.movies.filter(item => item.categoryId === query.get("category_id"));
          return {items:movies.slice(offset, offset + limit).map(item => media("movie", item.id, item.title)),
            next_cursor:offset + limit < movies.length ? String(offset + limit) : ""};
        }
        const total = query.get("type") === "MOVIE" ? 130 : 0;
        const items = [];
        for (let i = offset; i < Math.min(total, offset + limit); i++) items.push(media("movie", String(500 + i), "Comedy " + i));
        return {items, next_cursor: offset + limit < total ? String(offset + limit) : ""};
      }
      if (path.startsWith("/v1/media?")) {
        const query = new URL(path, "https://catalog.example").searchParams;
        reads.push([path, opt.scope, opt.providerId]);
        if (f.searchFailure) throw new Error("Offline");
        const kind = query.get("type").toLowerCase();
        if (query.get("q") === "empty") return {items:[]};
        if (kind === "live" && query.get("q") === "on air") return {items:[media("live","1","Live search result")]};
        return {items: kind === "movie" ? [media("movie", "1", "Indexed " + query.get("q")), media("movie", "2", "Second match")] : []};
      }
      if (path !== "/v1/me/sync") throw new Error("Unexpected request");
      const results = [];
      for (const [group, rows] of Object.entries(opt.body)) for (const row of rows) {
        events.push(row);
        results.push({accepted: true, event_id: row.event_id,
          kind: {recommendation_events: "recommendation_event", progress: "progress", favorites: "favorite"}[group]});
      }
      return {results};
    }};
    const data = new Map();
    const storage = {get length() {return data.size;}, key: index => Array.from(data.keys())[index],
      getItem: key => data.get(key) || null, setItem: (key, value) => data.set(key, value), removeItem: key => data.delete(key)};
    const binding = await TVProfileFeed.bind(session, cfg);
    const activity = TVProfileActivity.create({session, storage, scope: binding.scope, providerId: binding.providerId, identify: binding.identify});
    binding.onContextCapability(activity.viewing.capability);
    if (checkpoint) {
      const key = JSON.stringify([checkpoint.item.kind, checkpoint.item.id]);
      storage.setItem("openiptv.tv.library.v1/Main/" + key, JSON.stringify(checkpoint));
      f.store = TVState.library(storage, "Main", () => { throw new Error("storage write failed"); }, true);
    }
    const store = activity.wrapStore(f.store);
    const streaming = TVProvider.create(cfg, () => { throw new Error("Playback should go directly to the provider"); });
    const library = TVLibrary.create({root: document.querySelector("#library"), provider: f.provider, store, profileFeed: binding, activity,
      play: (item, options) => f.plays.push({item, options, url: streaming.streamUrl(item), progress: store.progress(item)})});
    Object.assign(f, {library, activity, reads, events, finish, status, home, binding, profileStore: store, session, storage});
  }, {defer, checkpoint: options?.checkpoint});
  if (configure) await page.evaluate(configure);
  await page.evaluate(() => fixture.library.open("home"));
  return page;
}

// A v2.7.2 storage row, alongside the catalog's NEXT response for the same series.
function slowHorsesFeed() {
  const entry = fixture.home.sections[1].items[0];
  entry.parent_series = {...entry.parent_series, id:"1:series:horses", remote_id:"horses", name:"Slow Horses"};
  Object.assign(entry, {id:"continuation:1:episode:1576572", media_id:"1:episode:1576572", continuation_type:"NEXT",
    reason:"Next episode", source_origin:{provider_id:1, media_type:"EPISODE", media_id:"1:episode:1576571",
      parent_series_id:"1:series:horses", event_id:"finished-e2", played_at:"2026-11-29T10:00:00Z", available:true}});
  Object.assign(entry.episode, {id:entry.media_id, series_id:entry.parent_series.id, series_remote_id:"horses",
    name:"Episode 3", season_number:5, episode_number:3, duration_ms:2880000});
  delete entry.progress;
}

const olderCheckpoint = "2026-11-29T09:00:00Z", newerCheckpoint = "2026-11-29T11:00:00Z";
for (const [scenario, localEpisode, position, playedAt, expectedEpisode, expectedStatus, queueKnown] of [
  ["47 of 48 minutes, local older", 2, 2820, olderCheckpoint, 3, "Up next"],
  ["47 of 48 minutes, local newer", 2, 2820, newerCheckpoint, 3, "Up next"],
  ["earlier episode replayed halfway, local newer", 2, 1440, newerCheckpoint, 3, "Up next"],
  ["stale resume of the NEXT target", 3, 1440, olderCheckpoint, 3, "Up next"],
  ["later episode, local older", 4, 1440, olderCheckpoint, 3, "Up next"],
  ["later episode, local newer", 4, 1440, newerCheckpoint, 4, "24 min left"],
  ["finished E2 with a saved queue", 2, 2820, newerCheckpoint, 3, "Up next", true],
  ["finished the server NEXT target on this TV", 3, 2820, newerCheckpoint, 4, "Up next", true]
]) test("Slow Horses continuation agrees across Home and Discover: " + scenario, async t => {
  const previous = {kind:"episode", id:String(1576569 + localEpisode), title:"Episode " + localEpisode,
    seriesId:"horses", seriesTitle:"Slow Horses", season:5, number:localEpisode, duration:2880000};
  const checkpoint = {item:previous, playedAt:Date.parse(playedAt), progress:{position, duration:2880, completed:false}};
  if (queueKnown) checkpoint.nextEpisode = {...previous, id:String(Number(previous.id) + 1),
    title:"Episode " + (localEpisode + 1), number:localEpisode + 1};
  const page = await profilePage(t, true, slowHorsesFeed, {checkpoint});
  const home = page.locator('[data-lib-key^="home-continue/episode:"]');
  const firstPaint = await home.allTextContents();
  await page.evaluate(() => fixture.finish());
  await page.locator('[data-lib-key="home-profile-PERSONALIZED/series:s"]').waitFor({state:"attached"});
  const afterFeed = await home.allTextContents();
  await home.focus();
  const stage = page.locator(".lib-stage-copy");
  await stage.getByText(expectedStatus, {exact:true}).waitFor();
  const stageText = await stage.textContent();
  await page.evaluate(() => fixture.library.open("series"));
  const discover = page.locator('.lib-discover [data-lib-key^="continue/episode:"]');
  await discover.first().waitFor();
  const afterNavigation = await discover.allTextContents();
  if (queueKnown) assert.match(firstPaint.join(""), new RegExp("S5 E" + expectedEpisode + " · Up next"));
  else if (position === 2820) assert.deepEqual(firstPaint, [], "finished E2 on first Home paint");
  for (const rail of [afterFeed, afterNavigation]) {
    assert.equal(rail.length, 1);
    assert.ok(rail[0].includes("S5 E" + expectedEpisode + " · " + expectedStatus), rail[0]);
  }
  assert.ok(stageText.includes("S5 E" + expectedEpisode), stageText);
  assert.ok(stageText.includes("Slow Horses"), stageText);
});

test("Discover refreshes a focused episode from local resume to Up next when the feed arrives", async t => {
  const item = {kind:"episode", id:"1576572", title:"Episode 3", seriesId:"horses", seriesTitle:"Slow Horses", season:5, number:3};
  const page = await profilePage(t, true, slowHorsesFeed, {checkpoint:{item, playedAt:Date.parse(olderCheckpoint),
    progress:{position:1440, duration:2880, completed:false}}});
  await page.evaluate(() => fixture.library.open("series"));
  const card = page.locator('[data-lib-key="continue/episode:1576572"]');
  await card.getByText(/24 min left/).waitFor();
  await card.focus();
  await page.evaluate(() => fixture.finish());
  await card.getByText(/Up next/).waitFor();
  assert.equal(await card.evaluate(node => document.activeElement === node), true);
});

test("signed-in Home: Back from the player returns focus to the card that started playback (C1)", async t => {
  const page = await profilePage(t);
  const card = page.locator('[data-lib-key="home-continue/episode:21"]');
  await card.waitFor();
  await card.focus();
  // The shell remembers the return point, the full-screen player takes focus and, on Back, closes
  // and asks Home to refresh. A signed-in Home patches in place, so nothing else refocuses.
  const back = () => page.evaluate(() => {
    fixture.library.returnPoint();
    const player = document.createElement("button");
    document.body.appendChild(player);
    player.focus();
    player.remove();
    fixture.library.refresh(false);
    return document.activeElement === document.body ? "body" : document.activeElement.dataset.libKey;
  });
  assert.equal(await back(), "home-continue/episode:21");
  // A card that left Home while it played hands focus to the first card on Home.
  const fallback = await page.evaluate(() => {
    fixture.library.returnPoint();
    const player = document.createElement("button");
    document.body.appendChild(player);
    player.focus();
    document.querySelector('[data-lib-key="home-continue/episode:21"]').dataset.libKey = "home-continue/finished";
    player.remove();
    fixture.library.refresh(false);
    return document.activeElement.matches(".lib-track .lib-card");
  });
  assert.equal(fallback, true);
});

test("real Home sections open direct streams and credit a recommended series to its actual episode", async t => {
  const page = await profilePage(t);
  const next = page.locator('[data-lib-key="home-continue/episode:21"]');
  await next.getByRole("progressbar").waitFor();
  assert.equal(await next.getByRole("progressbar").getAttribute("value"), "600");
  const shelf = page.locator("section.lib-shelf").filter({has: page.getByRole("heading", {name: "For you", exact: true})});
  assert.equal(await shelf.locator(".lib-card:not(.lib-card-more)").count(), 8);
  await shelf.getByRole("button", {name: "View all For you"}).waitFor();
  const movie = shelf.locator('[data-lib-key="home-profile-PERSONALIZED/movie:0"]');
  await movie.click();
  await page.getByText("Extended movie plot").waitFor();
  await page.getByRole("button", {name: "Play", exact: true}).click();
  let played = await page.evaluate(() => fixture.plays.at(-1));
  assert.equal(played.url, "https://content.example/cut-0.webm");
  assert.equal(played.item.catalogId, "1:movie:0");
  assert.equal(played.item.recommendation.delivery_id, "delivery-3");
  await page.evaluate(() => fixture.library.back());   // Details has no on-screen Back (V51)
  await page.waitForFunction(() => document.activeElement.dataset.libKey === "home-profile-PERSONALIZED/movie:0");
  await shelf.locator('[data-lib-key="home-profile-PERSONALIZED/series:s"]').click();
  await page.getByRole("button", {name: "Resume S1 E2"}).click();
  played = await page.evaluate(() => fixture.plays.at(-1));
  assert.equal(played.item.catalogId, "1:episode:21");
  assert.equal(played.item.recommendation, undefined);
  assert.equal(played.options.origin.recommendation.media_id, "1:series:s");
  assert.equal(played.options.origin.recommendation.delivery_id, "delivery-1");
  assert.equal(played.progress.position, 600);
  assert.equal(played.url, "https://source.example/series/viewer/fixture/21.mp4");
  await page.locator('[data-lib-key="episode/20"]').evaluate(node => node.tvHold());   // hold OK: episode details
  await page.getByRole("button", {name: "Play", exact: true}).click();
  played = await page.evaluate(() => fixture.plays.at(-1));
  assert.equal(played.item.catalogId, "1:episode:20");
  assert.equal(played.options.origin.catalogId, "1:series:s");
  assert.equal(played.options.nextItem.id, "21");
  assert.equal(played.progress, null);
  await page.evaluate(() => fixture.library.open("home"));
  // OK on Continue watching resumes without opening Details.
  await next.click();
  await page.waitForFunction(() => fixture.plays.at(-1).item.id === "21");
  played = await page.evaluate(() => fixture.plays.at(-1));
  assert.equal(played.item.id, "21");
  assert.equal(played.url, "https://content.example/episode-21.mp4");
  assert.equal(played.options.origin, undefined);
  // OK on a channel tunes it directly and still credits the recommendation.
  await shelf.locator('[data-lib-key="home-profile-PERSONALIZED/live:1"]').click();
  played = await page.evaluate(() => fixture.plays.at(-1));
  assert.equal(played.item.catalogId, "1:live:1");
  assert.equal(played.item.recommendation.rank, 2);
  await page.getByRole("button", {name: "View all For you"}).click();
  assert.equal(await page.locator(".lib-card").count(), 8);
  await page.locator('[data-lib-key="feed/movie:5"]').focus();
  await page.evaluate(() => fixture.library.open("movie"));
  await page.locator('[data-lib-key="category/1"]').click();
  await page.locator('[data-lib-key="browse/movie:0"]').click();
  await page.getByText("Extended movie plot").waitFor();
  await page.getByRole("button", {name: "Play", exact: true}).click();
  played = await page.evaluate(() => fixture.plays.at(-1));
  assert.equal(played.item.catalogId, "1:movie:0");
  assert.equal(played.url, "https://source.example/movie/viewer/fixture/0.mp4");
  assert.equal(played.item.recommendation, undefined);
  assert.equal(played.options.origin, undefined);
  const {events, reads} = await page.evaluate(async () => {
    await fixture.activity.flush(); return {events: fixture.events, reads: fixture.reads};
  });
  const details = events.filter(row => row.event_type === "details_open");
  // Continue watching and channels play directly, so only Details pages report details_open.
  assert.deepEqual(details.map(row => [row.media_id, row.delivery_id]), [
    ["1:movie:0", "delivery-3"], ["1:series:s", "delivery-1"], ["1:episode:20", "delivery-1"], ["1:movie:0", undefined]
  ]);
  assert.ok(events.some(row => row.event_type === "recommendation_exposure" && row.delivery_id === "delivery-8"));
  assert.equal(reads.length, 1);
  assert.deepEqual(reads[0].slice(1), ["household/viewer", "managed-1"]);
});

test("a slow or offline profile feed leaves provider browsing available and a stale response cannot redraw Home", async t => {
  const page = await profilePage(t, true);
  await page.locator('[data-lib-key="home-movie/movie:0"]').waitFor();
  await page.getByText("Loading your profile…", {exact: true}).waitFor();
  await page.evaluate(() => { fixture.library.open("favorites"); fixture.feedFailure = true; fixture.finish(); });
  await page.getByText("No favorites yet").waitFor();
  assert.equal(await page.getByRole("heading", {name: "For you"}).count(), 0);
  await page.evaluate(() => fixture.library.open("home"));
  await page.getByText("Couldn’t load your profile’s Home feed.").waitFor();
  await page.locator('[data-lib-key="home-live/live:1"]').waitFor();
  await page.evaluate(() => { fixture.feedFailure = false; });
  await page.getByRole("button", {name: "Try again", exact: true}).click();
  await page.getByRole("button", {name: "View all For you"}).waitFor();
  assert.equal(await page.getByText("Couldn’t load your profile’s Home feed.").count(), 0);
});

test("a newer local episode or completed checkpoint supersedes the account's older Continue card", async t => {
  const page = await profilePage(t);
  await page.locator('[data-lib-key="home-continue/episode:21"]').waitFor();
  await page.evaluate(() => {
    fixture.profileStore.setProgress(fixture.seasons[1].episodes[0], {position: 120, duration: 1800, playedAt: Date.now()});
    fixture.library.open("continue");
  });
  await page.locator('[data-lib-key="continue/episode:22"]').waitFor();
  assert.equal(await page.locator(".lib-card").count(), 1);
  await page.evaluate(() => {
    for (const episode of [fixture.seasons[0].episodes[1], fixture.seasons[1].episodes[0]]) {
      fixture.profileStore.setProgress(episode, {position: 1800, duration: 1800, completed: true, playedAt: Date.now()});
    }
    fixture.library.refresh();
  });
  await page.getByText("Nothing to continue yet").waitFor();
  assert.equal(await page.locator(".lib-card").count(), 0);
});

test("category grids render a window, move by index, preserve focus and update local favorites", async t => {
  const page = await launch(t);
  await page.evaluate(() => fixture.library.open("movie"));
  await page.getByRole("button", {name: "Café Soleil"}).waitFor();
  const rendered = await page.locator(".lib-vgrid .lib-card").count();
  assert.ok(rendered >= 12 && rendered < 50, "a 50-title category renders only its visible rows, got " + rendered);
  assert.deepEqual(await page.evaluate(() => fixture.calls), ["categories/movie", "movie/1"]);
  // Remote moves resolve by index; rows beyond the window are created on the way.
  await page.locator('[data-lib-key="browse/movie:0"]').focus();
  await page.evaluate(() => {
    for (let i = 0; i < 7; i++) TVFocus.move([0, 1]);
    for (let i = 0; i < 3; i++) TVFocus.move([1, 0]);
  });
  assert.equal(await page.evaluate(() => document.activeElement.dataset.libKey), "browse/movie:45");
  await page.waitForFunction(() => document.querySelector(".lib-browse-scroll").tvOffset > 0);
  assert.ok(await page.locator(".lib-vgrid .lib-card").count() < 50);
  await page.locator('[data-lib-key="browse/movie:45"]').click();
  await page.getByText("Extended movie plot").waitFor();
  await page.getByRole("button", {name: "Add to Favorites"}).click();
  await page.getByRole("button", {name: "Mark watched"}).click();
  await page.evaluate(() => fixture.library.back());   // Details has no on-screen Back (V51)
  await page.getByRole("button", {name: "Movie 45 Watched"}).waitFor();
  assert.equal(await page.evaluate(() => document.activeElement.dataset.libKey), "browse/movie:45");
  assert.ok(await page.locator(".lib-browse-scroll").evaluate(node => node.tvOffset) > 0);
  await page.locator(".lib-categories").getByRole("button", {name: "Second", exact: true}).click();
  await page.getByRole("button", {name: "Movie 50", exact: true}).waitFor();
  assert.equal(await page.locator(".lib-card").count(), 11);
  await page.getByRole("button", {name: "Sort · Default"}).click();
  await page.getByRole("button", {name: "Highest rated"}).click();
  await page.getByRole("button", {name: "Movie 59", exact: true}).waitFor();
  assert.equal(await page.locator(".lib-card").first().getAttribute("data-lib-key"), "browse/movie:59");
  await page.evaluate(() => fixture.library.open("favorites"));
  await page.getByRole("button", {name: "Movie 45 Watched"}).click();
  await page.getByRole("button", {name: "Remove from Favorites"}).click();
  await page.evaluate(() => fixture.library.back());   // Details has no on-screen Back (V51)
  await page.getByText("No favorites yet").waitFor();
});

test("Favorites group channels, movies and series in their own shapes; empty pages offer one way forward", async t => {
  const page = await launch(t);
  await page.evaluate(() => {
    window.channelA = fixture.live.find(item => item.id === "1");
    window.channelB = fixture.live.find(item => item.id === "2");
    for (const item of [fixture.movies[0], channelA, fixture.series, fixture.movies[1], channelB]) fixture.store.toggleFavorite(item);
    fixture.library.open("favorites");
  });
  const groups = page.locator(".lib-collection-group");
  await groups.first().waitFor();
  assert.deepEqual(await groups.locator("h2").allTextContents(), ["Channels", "Movies", "Series"]);
  assert.equal(await groups.nth(0).locator(".lib-card-flat").count(), 2);
  assert.equal(await groups.nth(1).locator(".lib-card-tall").count(), 2);
  // Every card here is saved, so none carries the star; the page says how to remove one.
  assert.equal(await page.locator(".lib-type-favorites .lib-saved").count(), 0);
  assert.equal(await page.locator(".lib-page-hint").textContent(), "Hold OK on a movie or series to remove it");
  // Down and Up cross between kinds; focus starts on the first channel.
  const active = () => page.evaluate(() => document.activeElement.dataset.libKey);
  await page.waitForFunction(() => document.activeElement.dataset.libKey === "favorites/live:1");
  await page.evaluate(() => TVFocus.move([0, 1]));
  assert.match(await active(), /^favorites\/movie:/);
  await page.evaluate(() => TVFocus.move([0, 1]));
  assert.equal(await active(), "favorites/series:s");
  await page.evaluate(() => TVFocus.move([0, -1]));
  assert.match(await active(), /^favorites\/movie:/);
  // Removing the last series drops its heading; focus stays in the page.
  await page.evaluate(() => { fixture.store.toggleFavorite(fixture.series); fixture.store.toggleFavorite(fixture.movies[0]);
    fixture.store.toggleFavorite(fixture.movies[1]); fixture.store.toggleFavorite(channelA); fixture.store.toggleFavorite(channelB);
    fixture.library.open("favorites"); });
  // Empty: a headline, a sentence and a focused primary action that opens Movies.
  await page.getByText("No favorites yet").waitFor();
  assert.equal(await page.locator(".lib-collection-group").count(), 0);
  assert.equal(await page.locator(".lib-page-hint").isVisible(), false);
  await page.waitForFunction(() => document.activeElement.dataset.libKey === "empty-action");
  assert.equal(await page.evaluate(() => document.activeElement.textContent), "Browse movies");
  await page.keyboard.press("Enter");
  await page.locator(".lib-type-movie").waitFor();
  // Continue watching keeps its order in one landscape shape.
  await page.evaluate(() => {
    fixture.store.setProgress(fixture.movies[2], {position: 300, duration: 3600});
    fixture.store.setProgress(fixture.seasons[0].episodes[1], {position: 300, duration: 1800});
    fixture.library.open("continue");
  });
  await page.locator(".lib-type-continue .lib-card").first().waitFor();
  assert.equal(await page.locator(".lib-type-continue .lib-card").count(), await page.locator(".lib-type-continue .lib-card-flat").count());
  await page.evaluate(() => { fixture.store.setProgress(fixture.movies[2], {position: 3600, duration: 3600, completed: true});
    fixture.store.setProgress(fixture.seasons[0].episodes[1], {position: 1800, duration: 1800, completed: true}); fixture.library.open("continue"); });
  await page.getByText("Nothing to continue yet").waitFor();
  await page.waitForFunction(() => document.activeElement.dataset.libKey === "empty-action");
});

test("a device library's ambient screen shows backdrops from Continue, Favorites and titles Home's stage lingered on (V78)", async t => {
  const page = await launch(t);
  await page.evaluate(() => {
    fixture.store.toggleFavorite({...fixture.movies[3], backdrop: "https://image.example/saved.jpg"});
    fixture.store.toggleFavorite(fixture.movies[6]);
    fixture.store.setProgress({...fixture.movies[4], backdrop: "https://image.example/started.jpg"}, {position: 300, duration: 3600});
    fixture.library.open("home");
  });
  const card = page.locator('[data-lib-key="home-movie/movie:5"]');
  await card.waitFor();
  // Dwelling on a title paints its backdrop on the stage; the ambient screen may show it later.
  await card.evaluate(node => { node.tvItem = {...node.tvItem, plot: "A plot", backdrop: "https://image.example/seen.jpg"}; node.focus(); });
  await page.waitForFunction(() => fixture.library.ambientItems().some(item => item.id === "5"), null, {timeout: 3000});
  const items = await page.evaluate(() => fixture.library.ambientItems().map(item => [item.id, item.reason, item.backdrop]));
  assert.deepEqual(items, [
    ["4", "Continue watching", "https://image.example/started.jpg"],
    ["3", "In your favorites", "https://image.example/saved.jpg"],
    ["5", "From your library", "https://image.example/seen.jpg"]
  ]);
});

test("series resume selects the exact episode, crosses a season boundary and supports starting over", async t => {
  const page = await launch(t);
  await page.evaluate(() => {
    const episodes = fixture.seasons[0].episodes;
    fixture.store.setProgress(episodes[0], {position: 1800, duration: 1800, completed: true});
    fixture.store.setProgress(episodes[1], {position: 600, duration: 1800, completed: false});
    fixture.library.open("series");
  });
  await page.getByRole("button", {name: "Harbor", exact: true}).click();
  await page.getByRole("button", {name: "Resume S1 E2"}).click();
  const play = await page.evaluate(() => fixture.plays.at(-1));
  assert.equal(play.item.id, "21");
  assert.equal(play.options.nextItem.id, "22");
  assert.deepEqual(play.options.episodes.map(item => item.id), ["20", "21", "22"]);
  await page.getByRole("button", {name: "Start over"}).click();
  assert.equal(await page.evaluate(() => fixture.plays.at(-1).options.startOver), true);
  await page.getByRole("button", {name: "Season 1", exact: true}).click();
  await page.getByRole("button", {name: "Season 2", exact: true}).click();
  // Episode details are a hold of OK on the row: no per-row Details button (V53).
  const row = page.locator('[data-lib-key="episode/22"]');
  await row.focus();
  assert.equal(await page.locator('[data-lib-key^="episode-details/"]').count(), 0);
  await row.evaluate(node => node.tvHold());
  await page.getByRole("button", {name: "Mark watched", exact: true}).click();
  await page.evaluate(() => fixture.library.back());   // Details has no on-screen Back (V51)
  await page.getByRole("button", {name: "S2 E1 · Episode 22 Watched"}).waitFor();
  // A row without an air date says only its time: no stray "0" where the date would be.
  assert.doesNotMatch(await page.locator('[data-lib-key="episode/22"] .lib-card-meta').textContent(), /\b0\b/);
  assert.equal(await page.evaluate(() => document.activeElement.dataset.libKey), "episode/22");
});

test("Continue watching can resume a saved episode before a slow series read finishes", async t => {
  const page = await launch(t);
  await page.evaluate(() => {
    fixture.hold("series-detail/s");
    fixture.store.setProgress(fixture.seasons[0].episodes[0], {position: 1600, duration: 1800, completed: false});
    fixture.store.setProgress(fixture.seasons[0].episodes[1], {position: 500, duration: 1800, completed: false});
    fixture.library.open("continue");
  });
  assert.equal(await page.locator(".lib-card").count(), 1);
  // OK resumes without waiting long for a slow series read.
  await page.locator(".lib-card").click();
  await page.waitForFunction(() => fixture.plays.length && fixture.plays.at(-1).item.id === "21", null, {timeout: 3000});
  await page.evaluate(() => fixture.release("series-detail/s"));
  await page.locator(".lib-card").evaluate(node => node.tvDetails());
  await page.getByRole("button", {name: "Resume", exact: true}).click();
  assert.equal(await page.evaluate(() => fixture.plays.at(-1).options.nextItem.id), "22");
  await page.getByRole("button", {name: "All episodes"}).click();
  await page.getByRole("button", {name: "Resume S1 E2"}).waitFor();
});

test("search is on demand, normalizes accents, scopes kinds, and drops late results after Back", async t => {
  const page = await launch(t);
  await page.evaluate(() => { fixture.hold("movie/all"); fixture.library.open("search"); });
  assert.deepEqual(await page.evaluate(() => fixture.calls), []);
  const query = page.getByRole("searchbox");
  await query.fill("cafe");
  await page.getByRole("button", {name: "Café News"}).waitFor();
  await page.getByRole("button", {name: "Movies", exact: true}).click();
  await query.fill("Movie");
  await page.evaluate(() => fixture.release("movie/all"));
  await page.locator(".lib-card").first().waitFor();
  assert.equal(await page.locator(".lib-card:not(.lib-card-more)").count(), 30);
  await page.getByRole("button", {name: "View all Movies"}).waitFor();
  assert.equal(await page.getByRole("button", {name: "Café News"}).count(), 0);
  await query.fill("soleil cafe");
  await page.getByRole("button", {name: "Café Soleil"}).click();
  await page.evaluate(() => fixture.library.back());   // Details has no on-screen Back (V51)
  await page.getByRole("button", {name: "Café Soleil"}).waitFor();
  assert.equal(await page.evaluate(() => document.activeElement.dataset.libKey), "results-movie/movie:0");
  await query.fill("السودان");
  await page.getByRole("button", {name: "السُّودَان".normalize("NFKC")}).waitFor();
  await page.evaluate(() => {
    fixture.hold("movie/1");
    fixture.library.open("movie", null, {type: "movie", category: "1"});
  });
  await page.waitForFunction(() => fixture.calls.includes("movie/1"));
  await page.evaluate(() => {
    fixture.library.open("favorites");
    fixture.release("movie/1");
    return new Promise(resolve => requestAnimationFrame(resolve));
  });
  assert.deepEqual(await page.locator("h1").allTextContents(), ["Favorites"]);
  assert.equal(await page.locator(".lib-card").count(), 0);
});

test("device search shows one card per work; Versions lists each copy once and the card unsaves any saved copy (critic C9, review R3/R4)", async t => {
  const page = await launch(t);
  await page.addScriptTag({path: path.join(__dirname, "../app/state.js")});
  await page.evaluate(() => {
    // cx-names' key: kind + clean title + explicit year; a stub stands in for it here.
    TVLibrary.deviceWorkKey = item => item.kind === "movie" && /^Movie [4-6]$/.test(item.title) ? "movie|movie|2020" : "";
    // The device's own store, with Movie 5 saved earlier from another page.
    fixture.library.destroy();
    const rows = new Map(), memory = {get length() { return rows.size; }, key: i => Array.from(rows.keys())[i],
      getItem: key => rows.has(key) ? rows.get(key) : null, setItem: (key, value) => rows.set(key, String(value)), removeItem: key => rows.delete(key)};
    fixture.store = TVState.library(memory, "device-c9", () => {});
    fixture.store.toggleFavorite(fixture.movies.find(movie => movie.title === "Movie 5"));
    fixture.library = TVLibrary.create({root: document.querySelector("#library"), provider: fixture.provider, store: fixture.store});
    fixture.library.open("search");
  });
  await page.getByRole("button", {name: "Movies", exact: true}).click();
  await page.getByRole("searchbox").fill("Movie");
  const grouped = page.locator(".lib-results .lib-card").filter({hasText: "3 versions"});
  await grouped.waitFor();
  const keys = await page.locator('[data-lib-key^="results-movie/"]').evaluateAll(nodes => nodes.map(node => node.dataset.libKey));
  assert.equal(keys.filter(key => /^results-movie\/movie:[4-6]$/.test(key)).length, 1);
  assert.ok(keys.includes("results-movie/movie:7"));
  const shown = (await grouped.getAttribute("data-lib-key")).replace("results-movie/", "");
  const saved = () => page.evaluate(() => fixture.store.favorites().map(row => row.kind + ":" + row.id));
  // R4: a saved copy makes the card saved, so holding OK removes it rather than saving a second copy.
  await grouped.evaluate(node => node.tvHold());
  assert.deepEqual(await saved(), []);
  await grouped.evaluate(node => node.tvHold());
  assert.deepEqual(await saved(), [shown]);
  // R3: Versions lists every copy once, the card's own copy first.
  await grouped.click();
  await page.getByRole("button", {name: "Versions · 3", exact: true}).click();
  const sheet = page.getByRole("dialog", {name: "Versions"});
  await sheet.waitFor();
  const rows = await sheet.locator('[data-lib-key^="version/"]').evaluateAll(nodes => nodes.map(node => node.dataset.libKey.slice(8)));
  assert.equal(rows[0], shown);
  assert.deepEqual(rows.slice().sort(), ["movie:4", "movie:5", "movie:6"]);
});

test("held Home focus moves one rail ring onto the selected poster and restores the settled card on release", async t => {
  const page = await launch(t);
  await page.evaluate(() => fixture.library.open("home"));
  const rail = '[data-scroll-key="rail/home-movie"]';
  const posters = page.locator(rail + " > .lib-card-poster");
  await posters.first().waitFor();
  const client = await page.context().newCDPSession(page);
  const {root} = await client.send("DOM.getDocument");
  const {nodeId} = await client.send("DOM.querySelector",{nodeId:root.nodeId,selector:rail});
  await page.evaluate(() => TVFocus.setFast(true));
  // Compare the actual compositor geometry, including the track offset on
  // later cards and the padding around the rail, across a direction reversal.
  for (const index of [0,1,8,9,8,0]) {
    const card = posters.nth(index);
    await card.evaluate(async node => {
      TVFocus.focus(node);
      // Focusing a poster can also move the vertical Home column. Read
      // both boxes after ancestor transitions have reached the same frame.
      await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
      for (let el = node; el; el = el.parentElement) {
        const finite = el.getAnimations().filter(a => Number.isFinite(a.effect.getComputedTiming().endTime));
        await Promise.all(finite.map(a => a.finished.catch(() => {})));
      }
    });
    const art = await card.locator(".lib-art").boundingBox();
    const {node} = await client.send("DOM.describeNode",{nodeId,depth:1});
    const ring = node.pseudoElements.find(p => p.pseudoType === "after");
    const {model} = await client.send("DOM.getBoxModel",{backendNodeId:ring.backendNodeId});
    const [x,y,right,,,bottom] = model.border;
    assert.ok(Math.abs(x-art.x)<1 && Math.abs(y-art.y)<1 &&
      Math.abs(right-x-art.width)<1 && Math.abs(bottom-y-art.height)<1, "ring follows poster " + index);
    assert.equal(await card.evaluate(node => getComputedStyle(node).transform),"none");
    assert.equal(await page.locator(".has-poster-focus").count(),1);
  }
  await page.locator(rail + " > .lib-card-more").evaluate(node => TVFocus.focus(node));
  assert.equal(await page.locator(".has-poster-focus").count(),0);
  await posters.first().evaluate(node => { TVFocus.focus(node); TVFocus.setFast(false); });
  assert.equal(await posters.first().evaluate(node => getComputedStyle(node.parentElement,"::after").content),"none");
  // D1: the settled card lifts its art (on its own layer), not the whole card with its label.
  assert.equal(await posters.first().evaluate(node => getComputedStyle(node.querySelector(".lib-art")).willChange),"transform");
  await page.locator("#nav").focus();
  assert.equal(await page.locator(".has-poster-focus").count(),0);
});

test("Home loads small category samples, shares a focused channel guide and routes archive play", async t => {
  const page = await launch(t);
  await page.evaluate(() => {
    fixture.store.toggleFavorite(fixture.movies[0]);
    fixture.library.open("home");
  });
  await page.locator('[data-lib-key="home-movie/movie:4"]').waitFor();
  const calls = await page.evaluate(() => fixture.calls);
  assert.ok(!calls.some(name => name.endsWith("/all") || name.startsWith("guide/")));
  const live = page.locator('[data-lib-key="home-live/live:1"]');
  await live.focus();
  // On Home the stage carries the focused channel's programme; its card keeps the logo.
  await page.locator(".lib-stage-meta").getByText("The briefing", {exact: true}).waitFor();
  assert.match(await page.locator(".lib-stage-plot").textContent(), /^Next · .+ · Afternoon news$/);
  assert.equal(await live.locator(".lib-now-next").isVisible(), false);
  await live.click();
  assert.deepEqual(await page.evaluate(() => fixture.plays.at(-1).options.channels.map(item => item.id)), ["1", "2"]);
  await live.evaluate(node => node.tvDetails());
  await page.getByRole("button", {name: "Replay", exact: true}).click();
  assert.deepEqual(await page.evaluate(() => fixture.calls.filter(name => name.startsWith("guide/"))), ["guide/1"]);
  const play = await page.evaluate(() => fixture.plays.at(-1));
  assert.equal(play.item.id, "1");
  assert.equal(play.options.program.id, "a");
  assert.equal(play.options.channels, undefined);
  const upcoming = page.locator('[data-lib-key="program/c"]');
  await upcoming.focus();
  assert.equal(await page.evaluate(() => document.activeElement.dataset.libKey), "program/c");
  await page.evaluate(() => fixture.library.back());   // Details has no on-screen Back (V51)
  await live.waitFor();
  assert.equal(await page.evaluate(() => document.activeElement.dataset.libKey), "home-live/live:1");
});

test("a failed metadata read allows movie play and can be retried", async t => {
  const page = await launch(t);
  await page.evaluate(() => { fixture.fail = "detail/0"; fixture.library.open("movie"); });
  await page.getByRole("button", {name: "Café Soleil"}).click();
  await page.getByRole("button", {name: "Try again", exact: true}).waitFor();
  await page.getByRole("button", {name: "Play", exact: true}).click();
  assert.equal(await page.evaluate(() => fixture.plays.at(-1).item.id), "0");
  await page.evaluate(() => { fixture.fail = ""; });
  await page.getByRole("button", {name: "Try again", exact: true}).click();
  await page.getByText("Extended movie plot").waitFor();
});

test("provider editions stay searchable by raw title and cards show the film, year and edition", async t => {
  const page = await launch(t);
  await page.evaluate(() => fixture.library.open("movie"));
  const film = page.locator('[data-lib-key="browse/movie:1"]');
  await film.waitFor();
  assert.equal(await film.locator(".lib-card-title").textContent(), "All Is Lost");
  assert.equal(await film.locator(".lib-monogram").textContent(), "AI");
  // D3: the card says the year only; the language copy (IR) stays on Details and in Versions.
  assert.equal(await film.locator(".lib-card-meta").textContent(), "2013");
  assert.equal(await page.locator('[data-lib-key="browse/movie:2"] .lib-card-title').textContent(), "Festival Cut - Lost");
  await film.click();
  // Details name the film as its card does and the listing's language as a word; the raw
  // provider name is for the Versions sheet only (D5).
  await page.locator('[data-lib-key="play"]').waitFor();
  assert.equal(await page.locator(".lib-page-head h1").textContent(), "All Is Lost");
  assert.match(await page.locator(".lib-detail-line").textContent(), /2013 · .*Persian/);
  assert.equal(await page.getByText("IR - All Is Lost (2013) دورافتاده - دوبله", {exact: true}).count(), 0);
  await page.evaluate(() => fixture.library.open("search"));
  await page.getByRole("searchbox").fill("IR 2013 دوبله");
  await page.locator('[data-lib-key="results-movie/movie:1"]').waitFor();
});

test("dividers, empty slots and hidden channels stay out of shelves, search, favorites and channel changes", async t => {
  const page = await launch(t);
  await page.evaluate(() => {
    fixture.store.toggleFavorite(fixture.live[0]);
    fixture.store.toggleFavorite(fixture.live.find(item => item.id === "1"));
    fixture.library.open("home");
  });
  await page.locator('[data-lib-key="home-live/live:1"]').waitFor();
  assert.deepEqual(await page.locator('[data-lib-key^="home-live/"]').evaluateAll(rows =>
    rows.map(row => row.dataset.libKey)), ["home-live/live:1", "home-live/live:2"]);
  assert.equal(await page.locator('[data-lib-key^="home-favorites/"]').count(), 1);
  await page.evaluate(() => fixture.library.open("live"));
  await page.locator('[data-lib-key="browse/live:1"]').evaluate(node => node.tvDetails());
  await page.getByRole("button", {name: "Hide channel"}).click();
  await page.locator('[data-lib-key="browse/live:2"]').waitFor();
  assert.equal(await page.locator(".lib-card").count(), 1);
  await page.locator(".lib-card").click();
  assert.deepEqual(await page.evaluate(() => fixture.plays.at(-1).options.channels.map(item => item.id)), ["2"]);
  await page.evaluate(() => fixture.library.open("favorites"));
  assert.equal(await page.locator(".lib-card").count(), 0);
  await page.evaluate(() => fixture.library.open("search"));
  await page.getByRole("button", {name: "Live TV", exact: true}).click();
  // An empty search hides its shelf and says once what didn't match, with a way to widen it.
  for (const query of ["No event", "4K", "Café News"]) {
    await page.getByRole("searchbox").fill(query);
    await page.locator(".lib-search-none").getByText("No channels match “" + query + "”").waitFor();
  }
  assert.equal(await page.locator('.lib-results .lib-shelf[data-kind="live"]').isHidden(), true);
  await page.getByRole("button", {name: "Search everything", exact: true}).click();
  assert.equal(await page.getByRole("button", {name: "All", exact: true}).getAttribute("aria-pressed"), "true");
  await page.locator(".lib-search-none").getByText("Nothing matches “Café News”").waitFor();
  assert.equal(await page.locator(".lib-results .lib-shelf:not([hidden])").count(), 0);
  await page.evaluate(() => {
    fixture.store.hideChannel(fixture.live.find(item => item.id === "1"), false);
    fixture.library.open("live");
  });
  await page.locator('[data-lib-key="browse/live:1"]').waitFor();
  assert.equal(await page.evaluate(() => fixture.calls.filter(action => action === "live/1").length), 1);
});

test("full search reports read progress and drops queued catalog requests after leaving", async t => {
  const page = await launch(t);
  await page.evaluate(() => { fixture.hold("live/all"); fixture.library.open("search"); });
  await page.getByRole("searchbox").fill("cafe");
  await page.getByText("Reading your provider’s channel list…").waitFor();
  await page.getByRole("paragraph").filter({hasText: "Only the first search reads the whole list"}).waitFor();
  assert.deepEqual(await page.evaluate(() => fixture.calls), ["live/all"]);
  await page.evaluate(() => {
    fixture.library.open("favorites");
    fixture.release("live/all");
    return new Promise(resolve => requestAnimationFrame(resolve));
  });
  assert.deepEqual(await page.evaluate(() => fixture.calls), ["live/all"]);
});

test("signed-in search reads the catalog index instead of every title list, and falls back on the device when it is offline", async t => {
  const page = await profilePage(t);
  await page.evaluate(() => fixture.library.open("search"));
  const query = page.getByRole("searchbox");
  // An empty field offers the viewer's recent searches, once per query.
  await page.getByRole("heading", {name: "Recent searches"}).waitFor();
  assert.deepEqual(await page.locator('.lib-recent [data-lib-key^="recent/"]').allTextContents(), ["harbor", "cafe"]);
  await page.locator(".lib-recent").getByRole("button", {name: "harbor", exact: true}).click();
  assert.equal(await query.inputValue(), "harbor");
  await page.getByRole("button", {name: "Indexed harbor", exact: true}).waitFor();
  await page.getByRole("button", {name: "Indexed harbor", exact: true}).click();
  await page.waitForFunction(() => fixture.reads.some(([path]) => path === "/v1/me/search/history"));
  assert.deepEqual(await page.evaluate(() => fixture.reads.find(([path]) => path === "/v1/me/search/history").slice(1)),
    ["household/viewer", "managed-1", "POST", JSON.stringify({query: "harbor", type: ""})]);
  await page.evaluate(() => fixture.library.back());   // Details has no on-screen Back (V51)
  await query.fill("harbor");
  await page.getByRole("button", {name: "Indexed harbor", exact: true}).waitFor();
  await page.getByRole("button", {name: "Second match", exact: true}).waitFor();
  const searched = await page.evaluate(() => Array.from(new Set(fixture.reads.filter(([path]) => path.startsWith("/v1/media?")).map(([path, scope, id]) =>
    JSON.stringify([new URL(path, "https://x.example").searchParams.get("type"), scope, id])))).map(row => JSON.parse(row)));
  assert.deepEqual(searched.sort(), [["LIVE", "household/viewer", "managed-1"], ["MOVIE", "household/viewer", "managed-1"],
    ["SERIES", "household/viewer", "managed-1"]]);
  assert.deepEqual(await page.evaluate(() => fixture.calls.filter(call => call.endsWith("/all"))), []);
  await page.evaluate(() => { fixture.searchFailure = true; });
  await query.fill("cafe soleil");
  await page.getByRole("button", {name: "Café Soleil"}).waitFor();
  assert.ok(await page.evaluate(() => fixture.calls.includes("movie/all")));
});

test("WARNING retires cached lists and details while preserving focus and an in-flight search", async t => {
  const page = await launch(t);
  await page.evaluate(() => {
    fixture.library.destroy();
    window.tizen = {systeminfo:{
      addPropertyValueChangeListener(prop, callback) { if (prop === "MEMORY") fixture.signal = callback; return 0; },
      removePropertyValueChangeListener(id) { fixture.removed = id; }
    }};
    const create = TVSearch.create;
    let first = true;
    TVSearch.create = () => {
      const index = create();
      return {async matches(...args) {
        if (first) {
          first = false;
          fixture.signal({status:"WARNING"});
        }
        return index.matches(...args);
      }, close() { fixture.closes++; index.close(); }};
    };
    fixture.closes = 0;
    fixture.library = TVLibrary.create({root:document.querySelector("#library"), provider:fixture.provider, store:fixture.store});
    fixture.library.open("movie");
  });
  const first = page.locator(".lib-browse-grid .lib-card").first();
  await first.click();
  await page.getByText("Extended movie plot").waitFor();
  const play = page.locator('[data-lib-key="play"]');
  await play.focus();
  const retained = await page.evaluate(() => {
    const focus = document.activeElement;
    fixture.signal({status:"NORMAL"});
    const normal = fixture.closes;
    fixture.signal({status:"WARNING"});
    return {focus:focus === document.activeElement, normal, warnings:fixture.closes};
  });
  assert.deepEqual(retained,{focus:true,normal:0,warnings:1});
  await page.evaluate(() => fixture.library.back());
  await first.click();
  await page.getByText("Extended movie plot").waitFor();
  const reads = await page.evaluate(() => fixture.calls);
  assert.equal(reads.filter(s => s === "movie/1").length,2);
  assert.equal(reads.filter(s => s === "detail/0").length,2);
  await page.evaluate(() => fixture.library.open("search"));
  await page.locator(".lib-search input").fill("soleil");
  await page.locator(".lib-results .lib-card").first().waitFor();
  assert.deepEqual(await page.evaluate(() => {
    const prior = fixture.closes;
    fixture.library.destroy();
    fixture.signal({status:"WARNING"});
    return [prior, fixture.closes, fixture.removed];
  }),[2,3,0]);
});

test("trimmed artwork reloads when its clipped card returns and leaves visible artwork alone", async t => {
  const page = await launch(t);
  await page.evaluate(() => {
    const host = document.createElement("div");
    host.style.cssText = "position:fixed;left:0;top:0;width:100px;height:80px;overflow:hidden;background:white";
    document.body.append(host);
    window.tizen = {systeminfo:{addPropertyValueChangeListener(_, fn) { fixture.press = fn; return 1; },
      removePropertyValueChangeListener() {}}};
    fixture.images = TVMemory.watch(host, () => {});
    for (const id of ["front","offscreen"]) {
      const art = document.createElement("div");
      art.className = "lib-art";
      art.style.cssText = "display:block;position:relative;width:100px;height:100px";
      const img = document.createElement("img");
      img.id = id;
      img.style.cssText = "position:absolute;width:80px;height:80px";
      img.src = "data:image/svg+xml," + encodeURIComponent('<svg xmlns="http://www.w3.org/2000/svg" width="8" height="8"/>');
      art.append(img);
      host.append(art);
    }
  });
  await page.waitForFunction(() => document.querySelector("#offscreen").naturalWidth > 0);
  await page.evaluate(() => fixture.press({status:"WARNING"}));
  await page.waitForFunction(() => !!document.querySelector("#offscreen").dataset.memorySrc);
  assert.equal(await page.locator("#front").evaluate(img => img.naturalWidth > 0 && img.hasAttribute("src")),true);
  await page.locator("#offscreen").evaluate(img => { img.parentElement.parentElement.scrollTop = 100; });
  await page.waitForFunction(() => !document.querySelector("#offscreen").dataset.memorySrc &&
    document.querySelector("#offscreen").naturalWidth > 0);
  await page.evaluate(() => fixture.images.close());
});

test("refilling a category keeps one scroll listener and Back releases the previous grid", async t => {
  const page = await launch(t);
  await page.evaluate(() => fixture.library.open("movie"));
  const first = page.locator(".lib-browse-grid .lib-card").first();
  await first.waitFor();
  const cdp = await page.context().newCDPSession(page);
  const scroller = await cdp.send("Runtime.evaluate",{expression:'document.querySelector(".lib-browse-scroll")',objectGroup:"test-grid"});
  const listeners = async () => {
    const {listeners} = await cdp.send("DOMDebugger.getEventListeners",{objectId:scroller.result.objectId});
    return listeners.filter(entry => entry.type === "tvscroll").length;
  };
  await settleFrames(page);
  assert.equal(await listeners(),1);
  for (let i=0; i<10; i++) {
    const category = String(2-i%2);
    await page.locator('[data-lib-key="category/' + category + '"]').evaluate(el => { el.focus(); el.click(); });
    await page.waitForFunction(id => document.querySelector(".lib-browse-grid .lib-card")?.tvItem.categoryId === id, category);
  }
  await settleFrames(page);
  assert.equal(await listeners(),1);
  await cdp.send("Runtime.releaseObjectGroup",{objectGroup:"test-grid"});
  for (let i=0; i<10; i++) {
    await first.evaluate(el => { el.focus(); el.click(); });
    await page.waitForFunction(() => document.querySelector(".lib-plot")?.textContent === "Extended movie plot");
    await page.evaluate(() => fixture.library.back());
    await first.waitFor();
  }
  await settleFrames(page);
  const sample = await counters(cdp);
  assert.equal(sample.detached.elements, 0);
  await cdp.detach();
});

test("Back steps from a grid to its category and from deep in Home to the first card before leaving", async t => {
  const page = await launch(t);
  await page.evaluate(() => fixture.library.open("movie"));
  await page.locator('[data-lib-key="browse/movie:7"]').focus();
  assert.equal(await page.evaluate(() => fixture.library.backStep()), true);
  assert.equal(await page.evaluate(() => document.activeElement.dataset.libKey), "category/1");
  assert.equal(await page.evaluate(() => fixture.library.backStep()), false);
  await page.evaluate(() => fixture.library.open("home"));
  await page.locator('[data-lib-key="home-movie/movie:4"]').focus();
  assert.equal(await page.evaluate(() => fixture.library.backStep()), true);
  const first = await page.evaluate(() => document.querySelector(".lib-rails-column [data-nav-row] .lib-track .lib-card").dataset.libKey);
  assert.equal(await page.evaluate(() => document.activeElement.dataset.libKey), first);
  assert.equal(await page.evaluate(() => fixture.library.backStep()), false);
});

test("Home hides discovery copies in-place, preserves mixed continuation and rebinds fresh delivery on a focused card", async t => {
  const page = await profilePage(t, true);
  await page.evaluate(() => {
    const f = fixture, movie = f.home.sections[0].items[2];
    movie.canonical_work_id = "work-0";
    f.home.sections.push({id:"FOR_YOU",title:"More picks",items:[{...movie},
      {...movie,id:"resume-card",source_section_id:"CONTINUATION",continuation_type:"CONTINUE",media_id:"1:movie:8",
        media:{...movie.media,id:"1:movie:8",remote_id:"8",name:"Another edition to resume"}}]});
    f.finish();
  });
  const key = k => page.locator('[data-lib-key="'+k+'"]');
  const movie = key("home-profile-PERSONALIZED/movie:0"), neighbor = key("home-profile-PERSONALIZED/movie:1");
  await movie.focus();
  await movie.evaluate(n=>n.dispatchEvent(new MouseEvent("contextmenu",{bubbles:true,cancelable:true})));
  await page.getByRole("button",{name:"Hide this recommendation"}).click();
  await page.waitForFunction(()=>!document.querySelector('[data-lib-key="home-profile-PERSONALIZED/movie:0"]'));
  assert.equal(await key("home-profile-FOR_YOU/movie:0").count(),0);
  assert.equal(await key("home-profile-FOR_YOU/movie:8").count(),1);
  assert.equal(await key("home-movie/movie:0").count(),1);
  await key("undo-hide").click(); await movie.waitFor();
  await neighbor.focus();
  await page.evaluate(() => {
    const n = document.activeElement; window.retained = n;
    fixture.focusCount=0; n.addEventListener("focus",()=>fixture.focusCount++);
    const match = fixture.home.sections[0].items.find(i=>i.media_id==="1:movie:1");
    match.id="new-card"; match.delivery_id="fresh-delivery"; fixture.home.snapshot_id="fresh";
    fixture.home.sections[0].items.reverse();
    fixture.binding.invalidateHome(); fixture.library.refresh();
  });
  await page.waitForFunction(()=>document.activeElement.tvItem?.recommendation?.item_id==="new-card");
  assert.ok(await neighbor.evaluate(node => Number(getComputedStyle(node.parentElement).getPropertyValue("--poster-focus-index")) ===
    Array.from(node.parentElement.children).indexOf(node)));
  assert.deepEqual(await page.evaluate(()=>[document.activeElement===retained,fixture.focusCount,
    document.querySelectorAll('[data-scroll-key="rail/home-profile-PERSONALIZED"]').length]),[true,0,1]);
  await neighbor.click(); await page.getByRole("button",{name:"Recommendation options"}).click();
  await page.getByRole("button",{name:"More like this",exact:true}).click();
  await page.evaluate(()=>fixture.activity.flush());
  assert.ok(await page.evaluate(()=>fixture.events.some(e=>e.event_type==="more_like_this" && e.delivery_id==="fresh-delivery")));
});

test("device-only search completes a misspelled title, respects filters and keeps the original playable row", async t => {
  const page = await launch(t);
  await page.evaluate(() => fixture.library.open("search"));
  await control(page,"filter/movie").click();
  const query = page.getByRole("searchbox");
  await query.fill("cfae so");
  const hints = page.getByRole("listbox", {name: "Suggestions"}).getByRole("option");
  await hints.first().waitFor();
  assert.deepEqual(await hints.locator(".lib-hint-title").allTextContents(), ["Café Soleil"]);
  assert.equal(await query.inputValue(), "cfae so");
  await hints.first().focus();
  await page.keyboard.press("Enter");
  await page.locator('[data-lib-key="results-movie/movie:0"]:focus').waitFor();
  assert.equal(await query.inputValue(), "Café Soleil");
  assert.equal(await hints.count(), 0);
  await page.keyboard.press("Enter");
  await control(page,"play").click();
  assert.equal(await page.evaluate(() => fixture.plays.at(-1).item.id), "0");
});

test("signed-in search suggests catalog titles under the keypad, and picking one searches and remembers it", async t => {
  const page = await profilePage(t);
  await page.evaluate(() => fixture.library.open("search"));
  await page.getByRole("searchbox").fill("harb");
  const hints = page.getByRole("listbox", {name: "Suggestions"}).getByRole("option");
  await hints.first().waitFor();
  // The typed text itself and a case-only duplicate are left out; the kind is named.
  assert.deepEqual(await hints.evaluateAll(rows => rows.map(row =>
    [row.querySelector(".lib-hint-title").textContent, row.querySelector(".lib-hint-kind").textContent])),
    [["Harbor Lights", "Movie"], ["Harbor Watch", "Channel"]]);
  assert.doesNotMatch(await page.locator(".lib-search-pad").innerHTML(), /img\.example|<img/);
  const suggestionReads = () => page.evaluate(() => fixture.reads.filter(([path]) => path.startsWith("/v1/me/search/suggestions?q="))
    .map(([path]) => Object.fromEntries(new URL(path, "https://x.example").searchParams)));
  assert.deepEqual((await suggestionReads()).at(-1), {q: "harb", limit: "4"});
  // Typing alone never writes search history.
  assert.equal(await page.evaluate(() => fixture.reads.filter(([path]) => path === "/v1/me/search/history").length), 0);
  await hints.first().click();
  assert.equal(await page.getByRole("searchbox").inputValue(), "Harbor Lights");
  await page.waitForFunction(() => fixture.reads.some(([path]) => path === "/v1/me/search/history"));
  assert.deepEqual(await page.evaluate(() => fixture.reads.filter(([path]) => path === "/v1/me/search/history").map(row => JSON.parse(row[4]))),
    [{query: "Harbor Lights", type: ""}]);
  // A kind filter scopes the suggestions too.
  await page.getByRole("button", {name: "Movies", exact: true}).click();
  await page.waitForFunction(() => fixture.reads.some(([path]) => path.includes("type=MOVIE") && path.startsWith("/v1/me/search/suggestions")));
  assert.deepEqual((await suggestionReads()).at(-1), {q: "Harbor Lights", limit: "4", type: "MOVIE"});
});

test("Search reuses only the current query on Back, restores the selected result and remembers the keypad position", async t => {
  const page = await profilePage(t);
  const searches = () => page.evaluate(() => fixture.reads.filter(([path]) =>
    path.startsWith("/v1/media?") && new URL(path, "https://catalog.example").searchParams.has("q")).length);
  await page.evaluate(() => fixture.library.open("search"));
  await control(page, "key/g").click();
  await page.locator('#library[data-search-outcome="results"]').waitFor();
  assert.equal(await searches(), 3);
  const pick = control(page, "results-movie/movie:2");
  await pick.focus();
  await page.keyboard.press("Enter");
  await control(page, "play").waitFor();
  await page.evaluate(() => fixture.library.backStep());
  await page.locator('[data-lib-key="results-movie/movie:2"]:focus').waitFor();
  assert.equal(await page.getByRole("searchbox").inputValue(), "g");
  assert.equal(await searches(), 3);
  assert.equal(await page.evaluate(() => "searchReads" in fixture.library.snapshot()), false);
  await page.evaluate(() => fixture.library.backStep());
  assert.equal(await focusedKey(page), "key/g");
  await page.keyboard.press("Enter");
  await page.getByRole("button", {name:"Indexed gg"}).waitFor();
  assert.equal(await searches(), 6);
  await control(page, "filter/movie").click();
  await page.getByRole("button", {name:"Indexed gg"}).waitFor();
  assert.equal(await searches(), 6);
});

test("Right past the keypad during debounce waits on the filter and enters results once", async t => {
  const page = await profilePage(t);
  await page.evaluate(() => {
    fixture.library.open("search");
    const key = document.querySelector('[data-lib-key="key/g"]');
    key.focus();
    key.click();
    TVFocus.move([1,0]);
  });
  assert.equal(await focusedKey(page), "filter/");
  await page.locator('[data-lib-key="results-movie/movie:1"]:focus').waitFor();
  assert.equal(await page.locator(".lib-search-direction").innerText(), "Back to keys");
  await page.evaluate(() => fixture.library.backStep());
  assert.equal(await focusedKey(page), "key/g");
  assert.equal(await page.locator(".lib-search-direction").innerText(), "Results →");
});

test("delayed Search never steals focus after moving away and back to the same filter", async t => {
  const page = await profilePage(t);
  await page.evaluate(() => {
    const read = fixture.binding.search;
    const hold = new Promise(resolve => { fixture.releaseSearch = resolve; });
    fixture.binding.search = async (...args) => { await hold; return read(...args); };
    fixture.library.open("search");
  });
  const query = page.getByRole("searchbox");
  await query.fill("harbor");
  await query.press("Enter");
  assert.equal(await focusedKey(page), "filter/");
  await page.evaluate(() => { TVFocus.move([1,0]); TVFocus.move([-1,0]); fixture.releaseSearch(); });
  await page.locator('#library[data-search-outcome="results"]').waitFor();
  assert.equal(await focusedKey(page), "filter/");
  await page.evaluate(() => TVFocus.move([0,1]));
  assert.equal(await focusedKey(page), "results-movie/movie:1");
});

test("a submitted Search enters playable results while another list is still loading", async t => {
  const page = await profilePage(t);
  await page.evaluate(() => {
    const read = fixture.binding.search;
    const hold = new Promise(resolve => { fixture.releaseSearch = resolve; });
    fixture.binding.search = async (kind, ...args) => {
      if (kind === "series") await hold;
      return read(kind, ...args);
    };
    fixture.library.open("search");
  });
  const query = page.getByRole("searchbox");
  await query.fill("harbor");
  await query.press("Enter");
  await page.locator('[data-lib-key="results-movie/movie:1"]:focus').waitFor();
  await page.evaluate(() => { TVFocus.move([1,0]); fixture.releaseSearch(); });
  await page.locator('#library[data-search-outcome="results"]').waitFor();
  assert.equal(await focusedKey(page), "results-movie/movie:2");
});

test("deliberate submissions, empty queries, scoped clear, and direct live search activation have distinct outcomes", async t => {
  const page = await profilePage(t); await page.evaluate(()=>fixture.library.open("search"));
  await page.getByRole("button",{name:"Clear recent searches"}).click();
  const input = page.getByRole("searchbox");
  await input.fill("unsubmitted"); await page.getByRole("button",{name:"Indexed unsubmitted"}).waitFor();
  await input.fill("empty"); await page.locator('#library[data-search-outcome="empty"]').waitFor();
  // Enter (a keyboard, or the TV keyboard's Done) is the deliberate submission; there's no Search button.
  await input.press("Enter");
  await input.fill("on air"); await page.getByRole("button",{name:"Live search result"}).click();
  await page.evaluate(()=>fixture.activity.flush());
  assert.deepEqual(await page.evaluate(()=>fixture.reads.filter(([path])=>path==="/v1/me/search/history")
    .map(([,scope,,method,body])=>[scope,method,body && JSON.parse(body).query])),[
    ["household/viewer","DELETE",undefined],["household/viewer","POST","empty"],["household/viewer","POST","on air"]]);
  assert.deepEqual(await page.evaluate(()=>fixture.events.filter(e=>e.event_type==="search_selection").map(e=>[e.media_id,e.delivery_id])),
    [["1:live:1",undefined]]);
  assert.equal(await page.evaluate(()=>fixture.plays.at(-1).item.kind),"live");
  await page.evaluate(()=>{fixture.searchFailure=true;fixture.fail="movie/all";});
  await input.fill("bogus"); await page.locator('#library[data-search-outcome="error"]').waitFor();
});

test("a remote reaches stage Options, dismisses it with Back and hides without leaving Home", async t => {
  const page = await profilePage(t,true);
  await page.evaluate(()=>{fixture.home.sections.pop();fixture.finish();});
  const card = page.locator('[data-lib-key="home-profile-PERSONALIZED/series:s"]');
  await card.focus(); await page.evaluate(()=>TVFocus.move([0,-1]));
  assert.equal(await page.evaluate(()=>document.activeElement.dataset.libKey),"stage-options");
  await page.keyboard.press("Enter"); await page.getByRole("dialog").waitFor();
  await page.evaluate(()=>TVFocus.move([0,1]));
  assert.equal(await page.evaluate(()=>document.activeElement.textContent),"More like this");
  await page.evaluate(()=>fixture.library.backStep());
  await page.getByRole("dialog").waitFor({state:"hidden"});
  await page.keyboard.press("Enter"); await page.getByRole("dialog").waitFor();
  await page.keyboard.press("Enter");
  await card.waitFor({state:"detached"});
  assert.ok(await page.locator('[data-lib-key="undo-hide"]').isVisible());
  assert.equal(await page.evaluate(()=>fixture.library.snapshot().type),"home");
});

test("strong receipts trigger one bypass of the Home memo and keep the focused card on a same-snapshot update", async t => {
  const page=await profilePage(t);
  const key='[data-lib-key="home-profile-PERSONALIZED/movie:1"]';
  await page.locator(key).focus();
  await page.evaluate(async () => {
    const f=fixture, focused=document.activeElement; window.focusedBeforeReceipt=focused;
    await f.activity.flush(); // exposures alone are not a reason to revalidate
    const row=f.home.sections[0].items.find(i=>i.media_id==="1:movie:1");
    row.reason_code="BECAUSE_GENRE"; row.reason_parameters={genre:"mystery"};
    row.delivery_id="after-receipts";
    f.activity.rate(focused.tvItem,"liked_it");
    f.activity.feedback(focused.tvItem,"more_like_this");
    await f.activity.flush();
  });
  await page.waitForFunction(()=>document.activeElement.tvItem?.recommendation?.delivery_id==="after-receipts");
  assert.deepEqual(await page.evaluate(()=>[fixture.reads.filter(([p])=>p.startsWith("/v1/me/home?")).length,
    document.activeElement===focusedBeforeReceipt,document.activeElement.tvItem.reason]),
    [2,true,"Because you watch mystery"]);
});

test("signed-in Movies open on Discover, genre tiles open a server-paged grid and All never downloads the provider list", async t => {
  const page = await profilePage(t);
  await page.evaluate(() => fixture.library.open("movie"));
  const discover = page.locator('[data-lib-key="category/@discover"]');
  await discover.waitFor();
  assert.equal(await discover.getAttribute("aria-pressed"), "true");
  await page.getByRole("heading", {name: "Recently added"}).waitFor();
  await page.getByRole("heading", {name: "Browse by genre"}).waitFor();
  // Only genres with titles are listed, under their own label in the column.
  assert.deepEqual(await page.locator(".lib-category-label").allTextContents(), ["Genres", "From your provider"]);
  assert.equal(await page.locator('[data-lib-key="category/@genre:war"]').count(), 0);
  // Left from a Discover rail returns to the column, not the menu.
  await page.locator('[data-lib-key^="discover-new/"]').first().focus();
  await page.evaluate(() => TVFocus.move([-1, 0]));
  assert.equal(await page.evaluate(() => document.activeElement.dataset.libKey), "category/@discover");
  // A genre tile opens that genre's grid, first page newest first.
  await page.locator('[data-lib-key="genre/comedy"]').click();
  await page.locator('[data-lib-key="browse/movie:500"]').waitFor();
  assert.equal(await page.locator('[data-lib-key="category/@genre:comedy"]').getAttribute("aria-pressed"), "true");
  assert.equal(await page.locator(".lib-page-head h1").textContent(), "Comedy");
  assert.deepEqual(await page.evaluate(() => fixture.pages.at(-1)), ["MOVIE", "comedy", "newest", null, "60"]);
  // Walking down the grid asks for the next page before the end.
  await page.locator('[data-lib-key="browse/movie:500"]').focus();
  await page.evaluate(() => { for (let i = 0; i < 9; i++) TVFocus.move([0, 1]); });
  await page.waitForFunction(() => fixture.pages.some(row => row[1] === "comedy" && row[3] === "60"));
  // Down from the last row of the first page lands in the second page.
  await page.waitForFunction(() => document.querySelector(".lib-vgrid").style.height !== "" && fixture.pages.length >= 4);
  await page.evaluate(() => TVFocus.move([0, 1]));
  assert.equal(await page.evaluate(() => document.activeElement.dataset.libKey), "browse/movie:560");
  // All pages through the catalog too; the provider's full list is never read.
  await page.locator('[data-lib-key="category/@all"]').click();
  await page.waitForFunction(() => fixture.pages.at(-1)[1] === null && fixture.pages.at(-1)[2] === "newest");
  assert.ok(!(await page.evaluate(() => fixture.calls.includes("movie/all"))));
});

test("the series card play shortcut selects the resumable episode with its queue", async t => {
  const page = await launch(t);
  await page.evaluate(() => {
    fixture.store.setProgress(fixture.seasons[0].episodes[1], {position:240, duration:1800, completed:false});
    fixture.library.open("series");
  });
  await page.getByRole("button", {name:"Harbor", exact:true}).evaluate(card => card.tvPlay());
  await page.waitForFunction(() => fixture.plays.length === 1);
  const play = await page.evaluate(() => fixture.plays[0]);
  assert.equal(play.item.id, "21");
  assert.equal(play.options.nextItem.id, "22");
});

const {installDirectory, installDiscovery} = require("./fixtures/live-directory.cjs");
const control = (page, key) => page.locator('[data-lib-key="' + key + '"]');
async function signedDirectory(t, setup) {
  const page = await profilePage(t);
  await page.evaluate(installDirectory);
  await page.evaluate(() => {
    const preferences = TVState.library(fixture.storage, "household/viewer/managed-1");
    for (const name of ["liveQuality", "liveSource", "setLiveQuality", "rememberLiveSource", "showShopping", "setShowShopping"]) fixture.profileStore[name] = preferences[name];
  });
  if (setup) await page.evaluate(setup);
  await page.evaluate(() => {
    // Home can read its own guide during setup. Count directory reads from entry.
    fixture.dirReads.length = 0;
    fixture.library.open("live");
  });
  return page;
}
async function dwellAndRight(page, key) {
  await control(page,key).focus();
  await page.waitForTimeout(520);
  await page.evaluate(() => TVFocus.move([1,0]));
  assert.equal(await page.evaluate(() => document.activeElement.dataset.libKey), key);
}

const discoveryReads = page => page.evaluate(() => fixture.dirReads.filter(r => r.query.order === "discovery"));
const focusedKey = page => page.evaluate(() => document.activeElement.dataset.libKey);
async function selectDiscovery(page, genre) {
  await control(page, "discovery-genre").click();
  await control(page, "choice/" + genre).click();
}

function installSportsDirectory() {
  const f = window.fixture, reply = f.directoryReply;
  const collections = [{id:"premier-league", name:"Premier League"}, {id:"la-liga", name:"La Liga"}, {id:"sky-sports", name:"Sky Sports"},
    {id:"event-only", name:"Event-only channels"}];
  f.directoryIndex = {regions:[{id:"UK", name:"United Kingdom", channels:3, genres:{sports:3}}],
    genres:[{id:"sports", name:"Sports"}], sports_collections:collections};
  const group = (name, kind, ids) => ({id:"lc_" + ids[0], name, kind, region:"UK", genre:"sports", stream_count:ids.length,
    streams:ids.map(id => ({id:"1:live:" + id, remote_id:id, provider_id:1, type:"LIVE", name, active:true,
      health:id === "2" ? {status:"error"} : {}, video_metadata:{width:id === "3" ? 1280 : 1920, height:id === "3" ? 720 : 1080}}))});
  const sky = group("Sky Sports Premier League", "linear", ["1","2","3","4"]);
  const slot = group("EPL 01 · Fulham v Brentford", "event", ["5"]);
  const other = group("Sky Sports News", "linear", ["6"]);
  f.profileStore.hideChannel({kind:"live", id:"1", title:"Hidden copy"}, true);
  const links = [{channel_id:"1:live:1",channel_remote_id:"1",name:"UK: Sky Sports Premier League",match_source:"SPORTS_GUIDE"},
    {channel_id:"1:live:5",channel_remote_id:"5",name:"EPL 01",match_source:"EVENT"}];
  const time = new Date(Date.now() - 45*60000).toISOString();
  f.directoryReply = (path, options) => {
    const url = new URL(path, "https://catalog.example"), p = url.searchParams;
    if (url.pathname === "/v1/sports/events") return {items:[{id:"match", fixture_id:"match", title:"Fulham v Brentford",
      competition:"England - Premier League", status:"HALF_TIME", start_at:time, channels:links, importance:95}, ...(f.extraSports || [])]};
    if (url.pathname === "/v1/football/fixtures") return {items:[
      {id:"match", home_team:"Fulham", away_team:"Brentford", league:"England - Premier League", status:"HALF_TIME", kickoff_at:time, channels:[links[1]]},
      {id:"another", home_team:"United", away_team:"City", league:"Ukraine - Premier League", status:"LIVE", kickoff_at:time}]};
    if (url.pathname === "/v1/live/channels") {
      if (p.has("media_ids")) return {items:[slot, sky, group("DAZN LaLiga","linear",["7"]), group("Sports Plus","linear",["8"])]};
      if (p.get("collection") === "event-only") return {items:[slot]};
      if (p.get("collection") === "sky-sports") return {items:[sky,other]};
      return {items:[other]};
    }
    return reply(path, options);
  };
}

test("Live sport now opens the best healthy visible feed and Find channels leads with the match", async t => {
  const page = await signedDirectory(t, installSportsDirectory);
  await control(page, "category/directory/live-sport").click();
  const match = control(page, "browse/live:4");
  await match.waitFor();
  assert.match(await match.textContent(), /Fulham v Brentford/);
  assert.match(await match.locator(".lib-card-now").textContent(), /Sky Sports Premier League.*Half time/);
  await match.click();
  await page.waitForFunction(() => fixture.plays.length);
  assert.deepEqual(await page.evaluate(() => [fixture.plays[0].item.id,fixture.plays[0].options.matchEvent.title]),["4","Fulham v Brentford"]);
  await control(page, "options/live:4").click();
  await control(page, "sports-channel-1:live:5").waitFor();
  assert.match(await page.locator('[data-lib-key^="sports-channel-"]').first().textContent(), /Sky Sports Premier League/);
  await page.evaluate(() => fixture.library.open("live"));
  await control(page, "category/@search").click();
  await control(page, "discover-sports/live:4").waitFor();
  assert.match(await page.locator(".lib-results .lib-track .lib-card").first().textContent(), /Fulham v Brentford/);
});

test("a slow ungrouped sports link cannot hide or interrupt a working channel", async t => {
  const page = await signedDirectory(t, installSportsDirectory);
  await page.evaluate(() => {
    fixture.binding.liveChannels = async () => ({items:[]});
    fixture.binding.sportsChannel = async link => {
      const id = link.channel_remote_id;
      if (id === "1") await new Promise(resolve => { fixture.releaseChannel = resolve; });
      return {kind:"live", id, title:link.name};
    };
    fixture.library.open("sports");
  });
  await page.locator(".sports-row").filter({hasText:"Fulham"}).first().click();
  const slow = control(page, "sports-channel-1:live:1"), fast = control(page, "sports-channel-1:live:5");
  await slow.waitFor();
  assert.equal(await focusedKey(page), "sports-channel-1:live:5");
  await slow.click();
  await fast.click();
  await page.evaluate(() => fixture.releaseChannel());
  assert.deepEqual(await page.evaluate(() => fixture.plays.map(play => play.item.id)), ["5"]);
  assert.equal(await page.getByText("Opening channel…").count(), 0);
});

test("Sports filters Premier League matches, plays the recommended source and opens event-only TV", async t => {
  const page = await signedDirectory(t, installSportsDirectory);
  await control(page, "category/directory/collection/sky-sports").click();
  await control(page,"browse/live:6").waitFor();
  await page.evaluate(() => fixture.library.open("sports"));
  await page.waitForFunction(() => document.querySelectorAll(".sports-row").length === 2);
  await control(page,"sports-filter-Premier League").click();
  const match = page.locator(".sports-row");
  assert.equal(await match.count(), 1);
  assert.match(await match.locator(".sports-station").textContent(), /Sky Sports Premier League/);
  await match.evaluate(card => card.tvPlay());
  await page.waitForFunction(() => fixture.plays.length);
  assert.equal(await page.evaluate(() => fixture.plays[0].item.id), "4");
  await control(page,"sports-collection-event-only").click();
  const slot = control(page,"browse/live:5");
  await slot.waitFor();
  assert.match(await slot.textContent(), /Fulham v Brentford.*Event only/);
});

test("Live TV and Sports offer La Liga and competitions from the schedule without a fixed list", async t => {
  const page = await profilePage(t);
  await page.evaluate(installDirectory);
  // Home can warm the sports cache as soon as the fixture starts answering.
  // The first response must already include the whole test schedule.
  await page.evaluate(() => {
    const event = (id,title,competition) => ({id,title,competition,start_at:new Date(Date.now()-60000).toISOString(),
      status:"LIVE",channels:[{channel_id:"1:live:"+id,channel_remote_id:id,name:"Live "+id}]});
    fixture.extraSports = [event("7","Villarreal v Rayo Vallecano","Spain - Spanish La Liga"),event("8","Semi-final","Padel")];
  });
  await page.evaluate(installSportsDirectory);
  await page.evaluate(() => fixture.library.open("live"));
  await control(page,"category/directory/live-sport").click();
  await control(page,"live-competition").click();
  await control(page,"choice/La Liga").click();
  await control(page,"browse/live:7").waitFor();
  assert.equal(await page.locator(".dir-channel").count(),1);
  assert.match(await control(page,"browse/live:7").textContent(), /Villarreal v Rayo Vallecano.*DAZN LaLiga/);
  await page.evaluate(() => fixture.library.open("sports"));
  await control(page,"sports-competitions").click();
  assert.match(await control(page,"choice/Padel").textContent(), /1 live/);
  await control(page,"choice/Padel").click();
  await control(page,"sports-event/8").waitFor();
  assert.equal(await page.locator(".sports-row").count(),1);
});

test("Back from Find channels moves to its keypad before returning to the Live TV category", async t => {
  const page = await signedDirectory(t, installDiscovery);
  await control(page, "category/@search").click();
  await control(page, "discover-sports/live:41").waitFor();
  await page.evaluate(() => { TVFocus.move([0,1]); fixture.library.backStep(); });
  assert.equal(await focusedKey(page), "key/a");
  await page.evaluate(() => fixture.library.backStep());
  await page.locator('[data-lib-key="category/@search"]:focus').waitFor();
});

test("Find channels opens one cross-region shelf, saves its playable copy and pages the full genre by remote", async t => {
  const page = await signedDirectory(t, installDiscovery);
  await control(page, "category/@search").click();
  await control(page, "discover-sports/live:41").waitFor();
  assert.equal(await focusedKey(page), "discovery-genre");
  await page.keyboard.press("Enter");
  assert.equal(await focusedKey(page), "choice/sports");
  assert.deepEqual(await page.locator(".lib-choice").allTextContents(), ["Sports", "Documentaries", "Radio", "24/7"]);
  await page.evaluate(() => TVFocus.move([0,1]));
  assert.equal(await focusedKey(page), "choice/documentary");
  assert.deepEqual((await discoveryReads(page)).map(r => [r.query.genre,r.query.limit]), [["sports","32"]]);
  await page.keyboard.press("Enter");
  const pick = control(page, "discover-documentary/live:52");
  await pick.waitFor();
  assert.equal(await page.locator(".lib-results .lib-rail").count(), 1);
  assert.equal(await focusedKey(page), "discovery-genre");
  assert.equal(await pick.locator(".lib-card-meta").textContent(), "CA · 4K · English audio");
  await page.evaluate(() => TVFocus.move([0,1]));
  assert.equal(await focusedKey(page), "discover-documentary/live:52");
  await page.keyboard.press("Enter");
  assert.deepEqual(await page.evaluate(() => fixture.plays.at(-1).options.channels.map(ch => ch.id)), ["52"]);
  await pick.evaluate(node => node.tvHold());
  await page.getByRole("button", {name:"Add to Favorites"}).click();
  assert.ok(await page.evaluate(() => fixture.profileStore.favorites().some(s => s.catalogId === "1:live:52")));
  await page.evaluate(() => fixture.library.back());
  await pick.locator(".lib-saved").waitFor();
  assert.equal(await focusedKey(page), "discover-documentary/live:52");
  await page.evaluate(() => { TVFocus.move([0,-1]); TVFocus.move([1,0]); });
  assert.equal(await focusedKey(page), "all-discover-documentary");
  await page.keyboard.press("Enter");
  const first = control(page, "browse/live:52");
  await first.locator(".lib-saved").waitFor();
  assert.equal(await focusedKey(page), "browse/live:52");
  assert.match(await first.textContent(), /Field NotesCA4K/);
  assert.equal(await page.locator(".lib-page-head h1").textContent(), "Documentaries across regions");
  assert.equal(await control(page, "category/directory/genre/documentary").count(), 0);
  assert.equal(await control(page, "category/directory/discover-sports").count(), 1);
  await first.evaluate(node => node.tvHold());
  await control(page, "copy/52").waitFor();
  assert.deepEqual(await page.locator('[data-lib-key^="copy/"]').evaluateAll(nodes => nodes.map(n => n.dataset.libKey)), ["copy/51","copy/52"]);
  await page.evaluate(() => fixture.library.back());
  await first.waitFor();
  await page.evaluate(() => TVFocus.move([0,1]));
  assert.equal(await focusedKey(page), "page/next");
  await page.keyboard.press("Enter");
  await control(page, "browse/live:55").waitFor();
  await control(page, "page/previous").click();
  await first.waitFor();
  const reads = await discoveryReads(page);
  assert.deepEqual(reads.map(r => [r.query.genre,r.query.limit,r.query.cursor || ""]), [
    ["sports","32",""], ["documentary","32",""], ["documentary","32",""],
    ["documentary","60",""], ["documentary","60",""], ["documentary","60","docs-next"], ["documentary","60",""]
  ]);
  assert.ok(reads.every(r => !("region" in r.query) && r.query.include_locked === "false" &&
    r.scope === "household/viewer" && r.providerId === "managed-1"));
  await page.evaluate(() => fixture.library.back());
  await pick.waitFor();
  assert.equal(await focusedKey(page), "all-discover-documentary");
  await page.evaluate(() => fixture.library.back());
  await control(page, "category/directory/country").waitFor();
  assert.equal(await control(page, "category/directory/country").textContent(), "Region · United Kingdom");
});

test("switching discovery genres or typing retires the old read without moving focus", async t => {
  const page = await signedDirectory(t, installDiscovery);
  await page.evaluate(() => { fixture.delayGenre = "sports"; });
  await control(page, "category/@search").click();
  await page.waitForFunction(() => !!fixture.finishGenre);
  await selectDiscovery(page, "documentary");
  const pick = control(page, "discover-documentary/live:52");
  await pick.focus();
  await page.evaluate(() => { fixture.finishGenre(); fixture.finishGenre = null; fixture.delayGenre = "radio"; });
  assert.equal(await focusedKey(page), "discover-documentary/live:52");
  assert.equal(await control(page, "discover-sports/live:1").count(), 0);
  await selectDiscovery(page, "radio");
  await page.waitForFunction(() => !!fixture.finishGenre);
  await page.getByRole("searchbox").fill("on air");
  await page.evaluate(() => fixture.finishGenre());
  await control(page, "results-live/live:1").waitFor();
  assert.equal(await page.locator('[data-lib-key^="discover-"]').count(), 0);
  assert.equal(await focusedKey(page), "query");
});

test("a late directory index cannot start a stale preview, and an unavailable Sports genre gives way to News", async t => {
  const page = await signedDirectory(t, () => {
    const reply = fixture.directoryReply;
    fixture.directoryReply = (path, options) => {
      if (path.startsWith("/v1/live/directory")) return new Promise(resolve => {
        fixture.finishIndex = () => resolve(reply(path, options));
      });
      return reply(path, options);
    };
  });
  await page.waitForFunction(() => !!fixture.finishIndex);
  await control(page, "category/@search").click();
  await page.getByRole("searchbox").fill("on air");
  await page.evaluate(() => fixture.finishIndex());
  await control(page, "results-live/live:1").waitFor();
  assert.deepEqual(await discoveryReads(page), []);
  await page.evaluate(() => { fixture.groupsError = 500; });
  await page.getByRole("searchbox").fill("");
  await page.getByRole("heading", {name:"News across regions"}).waitFor();
  await page.getByRole("button", {name:"Try again"}).focus();
  await page.evaluate(() => { fixture.groupsError = 0; });
  await page.keyboard.press("Enter");
  await control(page, "discover-news/live:1").waitFor();
  assert.equal(await focusedKey(page), "discovery-genre");
  assert.deepEqual((await discoveryReads(page)).map(r => r.query.genre), ["news","news"]);
});

test("Radio and 24/7 carry catalog service labels and measured facts with no listings", async t => {
  const page = await signedDirectory(t, installDiscovery);
  await control(page, "category/@search").click();
  await selectDiscovery(page, "radio");
  const radio = control(page, "discover-radio/live:61");
  assert.equal(await radio.locator(".lib-card-meta").textContent(), "CA · Radio · French audio");
  await control(page, "all-discover-radio").click();
  const row = control(page, "browse/live:61");
  assert.deepEqual(await row.locator(".dir-picture").allTextContents(), ["CA", "Radio"]);
  await row.click();
  assert.equal(await page.evaluate(() => fixture.plays.at(-1).item.catalogId), "1:live:61");
  await page.evaluate(() => fixture.library.back());
  await selectDiscovery(page, "loops");
  assert.equal(await control(page, "discover-loops/live:71").locator(".lib-card-meta").textContent(), "CA · 24/7 loop · 8K listed");
  assert.equal(await control(page, "discover-loops/live:72").locator(".lib-card-meta").textContent(), "CA · Ambient · HD");
  await control(page, "all-discover-loops").click();
  await control(page, "browse/live:71").waitFor();
  assert.deepEqual(await control(page, "browse/live:71").locator(".dir-picture").allTextContents(), ["CA", "24/7 loop", "8K listed"]);
  assert.ok((await discoveryReads(page)).every(r => !r.query.region));
});

test("View all and Next stay reachable when viewer filters empty the discovery preview and first page", async t => {
  const page = await signedDirectory(t, installDiscovery);
  await page.evaluate(() => {
    for (const id of ["51","52"]) fixture.profileStore.hideChannel({kind:"live", id, title:"Hidden"}, true);
  });
  await control(page, "category/@search").click();
  await selectDiscovery(page, "documentary");
  await page.getByText("No channels in this selection.").waitFor();
  await control(page, "all-discover-documentary").click();
  await control(page, "page/next").waitFor();
  assert.equal(await focusedKey(page), "page/next");
  await page.keyboard.press("Enter");
  await control(page, "browse/live:55").waitFor();
  assert.equal(await focusedKey(page), "browse/live:55");
});

test("On now batches favourite and popular groups, and the guide tunes ranked and alternate media copies", async t => {
  const page = await signedDirectory(t, () => {
    fixture.store.toggleFavorite(fixture.live.find(s => s.id === "2"));
    fixture.store.toggleFavorite({kind:"live", id:"gone", title:"Removed channel"});
  });
  await page.getByText("Morning bulletin", {exact:true}).waitFor();
  // On now leads with the programme; the channel name is plain meta, without a copies count.
  assert.deepEqual(await page.locator(".dir-mosaic .dir-channel .lib-card-title").allTextContents(), ["Music Box","Beacon News"]);
  assert.match(await control(page,"browse/live:1").textContent(), /Until .+|Next .+The forecast/);
  // Options come from holding OK on the card, not from a second button inside it.
  assert.equal(await control(page,"options/live:1").count(), 0);
  assert.equal(await control(page,"browse/live:1").evaluate(node => typeof node.tvHold), "function");
  assert.equal(await control(page,"browse/live:2").evaluate(node => node.classList.contains("is-empty")), true);
  assert.equal(await control(page,"browse/live:2").locator(".lib-card-now").textContent(), "", "no listing, no filler line");
  // Home may still read its own On now while the fixture's favourites change; count from Live TV's open.
  const all = await page.evaluate(() => fixture.dirReads);
  const reads = all.slice(all.findIndex(r => r.route === "/v1/live/directory"));
  assert.equal(reads.filter(r => r.route === "/v1/media/now-next").length, 1);
  assert.equal(reads.at(-1).query.ids, "1:live:2,1:live:1");
  assert.ok(all.every(r => r.scope === "household/viewer" && r.providerId === "managed-1"));
  assert.equal(await page.evaluate(() => fixture.plays.length), 0);
  await control(page,"category/directory/genre/news").click();
  const best = page.locator(".lib-guide-list").locator('[data-lib-key="browse/live:1"]');
  await best.waitFor();
  // C15: the header counts the chosen genre (as its column entry does), not the region's total.
  assert.equal(await page.locator(".lib-browse-main .lib-page-head").getAttribute("data-count"), "61 channels");
  await best.click();
  assert.equal(await page.evaluate(() => fixture.plays.at(-1).item.catalogId), "1:live:1");
  assert.equal(await page.evaluate(() => fixture.dirReads.some(r => r.route.endsWith("/lc_news"))), false);
  await best.focus();
  await best.evaluate(node => node.tvHold());
  await control(page,"copy/16").waitFor();
  assert.equal(await page.locator('[data-lib-key^="copy/"]').count(), 7);
  assert.match(await control(page,"copy/16").textContent(), /^Source 7 · 4K$/);
  await control(page,"copy/16").click();
  const play = await page.evaluate(() => fixture.plays.at(-1));
  assert.equal(play.item.catalogId, "1:live:16");
  assert.equal(play.options.channels[0].id, "16");
  assert.match(play.url, /\/16\./);
  await control(page,"channel-details").click();
  await page.getByRole("button",{name:/add to favou?rites/i}).click();
  assert.ok(await page.evaluate(() => fixture.profileStore.favorites().some(s => s.catalogId === "1:live:1")));
  await page.getByRole("button",{name:/hide channel/i}).click();
  await page.waitForFunction(() => fixture.profileStore.isHidden({kind:"live", id:"1"}));
  assert.deepEqual(await page.evaluate(() => fixture.calls.filter(c => c.endsWith("/all"))), []);
});

test("4K channels tune in UHD and a source choice carries across channels, reentry, and a truncated preview", async t => {
  const page = await signedDirectory(t, () => {
    const original = fixture.directoryReply;
    fixture.directoryReply = (path, opt) => {
      const result = original(path, opt);
      // Another channel has a measured Full HD default and a listed-only 4K source.
      for (const channel of result?.items || []) if (channel.id === "lc_music" && channel.streams.length === 1) {
        channel.streams.push({...channel.streams[0], remote_id:"22", id:"1:live:22",
          presentation:{tags:["QUALITY:UHD"]}, video_metadata:null});
        channel.stream_count = 2;
      }
      return result;
    };
  });
  const news = control(page,"browse/live:1"), music = control(page,"browse/live:2");
  await music.waitFor();
  assert.equal(await music.locator(".dir-picture").textContent(), "Up to 4K listed");
  await control(page,"category/directory/uhd").click();
  await news.click();
  assert.equal(await page.evaluate(() => fixture.plays.at(-1).item.id), "16");
  await news.focus();
  await page.evaluate(() => TVFocus.move([1,0]));
  assert.equal(await page.evaluate(() => document.activeElement.dataset.libKey), "options/live:1");
  await page.keyboard.press("Enter");
  await control(page,"copy/16").click();
  assert.equal(await page.evaluate(() => fixture.profileStore.liveQuality()), "4K");
  await page.evaluate(() => fixture.library.open("live"));
  await news.click();
  assert.equal(await page.evaluate(() => fixture.plays.at(-1).item.id), "16");
  await music.click();
  const play = await page.evaluate(() => fixture.plays.at(-1));
  assert.equal(play.item.id, "22");
  assert.deepEqual(play.options.channels.map(c => c.id), ["16", "22"]);
  await page.evaluate(() => {
    fixture.profileStore.toggleFavorite(fixture.live.find(row => row.id === "1"));
    fixture.library.open("favorites");
  });
  await page.locator('.lib-card[data-lib-key$="/live:1"]').click();
  await page.waitForFunction(() => fixture.plays.at(-1).item.id === "16");
  await page.evaluate(() => {
    fixture.profileStore.hideChannel({kind:"live", id:"16", title:"Hidden"}, true);
    fixture.library.open("live");
  });
  await news.click();
  assert.equal(await page.evaluate(() => fixture.plays.at(-1).item.id), "1");
  assert.equal(await page.evaluate(() => fixture.profileStore.liveQuality()), "4K");
  await control(page,"category/directory/quality").click();
  await control(page,"choice/").click();
  await music.click();
  assert.equal(await page.evaluate(() => fixture.plays.at(-1).item.id), "2");
});

test("a failed saved copy keeps its identity and tunes the healthy visible alternative", async t => {
  const page = await signedDirectory(t, () => {
    const original = fixture.directoryReply;
    fixture.directoryReply = function(path, options) {
      const result = original(path, options);
      const channels = result?.items || (result?.streams ? [result] : []);
      for (const channel of channels) {
        if (channel.id !== "lc_news") continue;
        channel.streams[0].health = {status:"error"};
        channel.guide_media_id = "1:live:13";
      }
      return result;
    };
    fixture.profileStore.hideChannel({kind:"live",id:"11",title:"Hidden"},true);
  });
  const tile = control(page,"browse/live:1");
  await tile.click();
  assert.equal(await page.evaluate(() => fixture.plays.at(-1).item.id),"12");
  assert.ok(await page.evaluate(() => fixture.dirReads.some(r=>r.query.ids?.includes("1:live:13"))));
  await tile.evaluate(node => node.tvHold());
  await control(page,"copy/16").waitFor();
  assert.equal(await control(page,"copy/11").count(),0);
  assert.match(await control(page,"copy/1").textContent(),/Failed last check/);
  assert.match(await control(page,"copy/12").textContent(),/Default/);
});

test("directory All requires OK, pages and recovers an expired cursor; country selection survives reentry", async t => {
  const page = await signedDirectory(t);
  await page.locator(".dir-mosaic .lib-card").first().waitFor();
  await dwellAndRight(page, "category/directory/all");
  assert.equal(await page.evaluate(() => fixture.dirReads.filter(r => r.route === "/v1/live/channels" && r.query.limit === "60").length), 0);
  await page.keyboard.press("Enter");
  await control(page,"page/next").waitFor();
  await control(page,"page/next").click();
  await control(page,"browse/live:4").waitFor();
  await control(page,"page/previous").click();
  await control(page,"browse/live:1").waitFor();
  await page.evaluate(() => { fixture.conflict = true; });
  await control(page,"page/next").click();
  await control(page,"browse/live:1").waitFor();
  assert.equal(await control(page,"page/previous").count(), 0);
  await control(page,"category/directory/country").click();
  assert.equal(await control(page,"choice/ASIA").textContent(), "Asia · 1 channel");
  await control(page,"choice/ASIA").click();
  await control(page,"browse/live:3").waitFor();
  assert.equal(await page.evaluate(() => fixture.storedCountry), "ASIA");
  await page.evaluate(() => fixture.library.open("live"));
  await page.locator(".dir-mosaic").waitFor();
  assert.equal(await control(page,"category/directory/country").textContent(), "Region · Asia");
  assert.equal(await control(page,"category/directory/genre/news").count(), 0);
});

test("a device provider hides shopping categories and stations until the viewer enables them", async t => {
  const page = await launch(t);
  await page.evaluate(() => {
    const f = fixture;
    f.provider.categories = async () => [{id:"1",name:"UK | General"}, {id:"2",name:"UK | Shopping"}];
    f.live.splice(0, f.live.length, ...[["1","QVC HD","1"],["2","The Repair Shop","1"],["3","Gems Live","2"]]
      .map(([id,title,categoryId]) => ({id,title,categoryId,kind:"live"})));
    f.store.showShopping = () => !!f.shopping;
    f.store.setShowShopping = on => { f.shopping = on; };
    f.library.open("live");
  });
  await control(page,"category/1").click();
  await control(page,"browse/live:2").waitFor();
  assert.equal(await control(page,"browse/live:1").count(), 0);
  assert.equal(await control(page,"category/2").count(), 0);
  await control(page,"category/@shopping").click();
  await control(page,"choice/on").click();
  await control(page,"browse/live:1").waitFor();
  await control(page,"category/2").click();
  await control(page,"browse/live:3").waitFor();
});

test("Live TV switches between all regions and one country, and teleshopping is opt-in", async t => {
  const page = await signedDirectory(t, () => {
    const reply = fixture.directoryReply;
    fixture.directoryReply = (path, options) => {
      const url = new URL(path, "https://catalog.example");
      if (url.pathname !== "/v1/live/channels" || url.searchParams.get("region") !== "*") return reply(path, options);
      fixture.dirReads.push({route:url.pathname, query:Object.fromEntries(url.searchParams)});
      const groups = [["10","UK","QVC"], ["11","ASIA","Morning News"], ["12","UK","Garden TV"]];
      return {items:groups.map(([id,region,name]) => ({id:"group_" + id, region, name, genre:"news", streams:[
        {id:"1:live:" + id, remote_id:id, provider_id:1, type:"LIVE", active:true, name}]}))};
    };
  });
  await control(page,"category/directory/country").click();
  await control(page,"choice/*").click();
  await control(page,"browse/live:11").waitFor();
  assert.match(await control(page,"category/directory/country").textContent(), /All regions/);
  assert.match(await control(page,"browse/live:12").textContent(), /UK/);
  assert.equal(await control(page,"browse/live:10").count(), 0);
  assert.equal(await page.evaluate(() => fixture.dirReads.filter(r => r.query.region === "*").at(-1).query.include_shopping), "false");
  await control(page,"category/@shopping").click();
  await control(page,"choice/on").click();
  await control(page,"browse/live:10").waitFor();
  await page.evaluate(() => fixture.library.open("live"));
  await control(page,"browse/live:10").waitFor();
  assert.match(await control(page,"category/@shopping").textContent(), /On$/);
  await control(page,"category/@shopping").click();
  await control(page,"choice/off").click();
  await control(page,"browse/live:11").waitFor();
  assert.equal(await control(page,"browse/live:10").count(), 0);
  await control(page,"category/directory/country").click();
  await control(page,"choice/ASIA").click();
  await control(page,"browse/live:3").waitFor();
  assert.equal(await control(page,"browse/live:12").count(), 0);
});

test("old genre responses cannot replace a later selection and directory-build errors fall back to provider categories", async t => {
  const page = await signedDirectory(t);
  await page.locator(".dir-mosaic").waitFor();
  await page.evaluate(() => { fixture.delayGenre = "news"; });
  await control(page,"category/directory/genre/news").click();
  await page.waitForFunction(() => !!fixture.finishGenre);
  await control(page,"category/directory/genre/music").click();
  await control(page,"browse/live:2").waitFor();
  await page.evaluate(() => fixture.finishGenre());
  assert.deepEqual(await page.locator(".lib-guide-list .dir-name").allTextContents(), ["Music Box"]);
  await page.evaluate(() => { fixture.groupsError = 503; });
  await control(page,"category/directory/all").click();
  await control(page,"category/1").waitFor();
  await control(page,"browse/live:1").waitFor();
  await dwellAndRight(page, "category/");
  await page.keyboard.press("Enter");
  await control(page,"browse/live:400").waitFor();
  assert.deepEqual(await page.evaluate(() => fixture.calls.filter(c => c === "live/all")), []);
});

test("an index being built falls back; other directory errors keep a retry in the signed-in view", async t => {
  const page = await signedDirectory(t, () => { fixture.indexError = 401; });
  await page.getByRole("button",{name:"Try again"}).waitFor();
  assert.equal(await control(page,"category/1").count(), 0);
  await page.evaluate(() => { fixture.indexError = 503; });
  await page.getByRole("button",{name:"Try again"}).click();
  await control(page,"category/1").waitFor();
  await control(page,"browse/live:1").waitFor();
});

test("device-only All still waits for OK", async t => {
  const device = await launch(t);
  await device.evaluate(() => fixture.library.open("live"));
  await dwellAndRight(device,"category/");
  assert.equal(await device.evaluate(() => fixture.calls.includes("live/all")), false);
  await device.keyboard.press("Enter");
  await device.waitForFunction(() => fixture.calls.includes("live/all"));
});

test("guide polling refreshes the displayed selection and releases its timer on exit", async t => {
  const page = await profilePage(t);
  await page.clock.install();
  await page.evaluate(installDirectory);
  await page.evaluate(() => fixture.library.open("live"));
  await page.getByText("Morning bulletin",{exact:true}).waitFor();
  const batches = () => page.evaluate(() => fixture.dirReads.filter(r => r.route === "/v1/media/now-next").map(r => r.query.ids));
  await page.clock.fastForward(60000);
  await page.waitForFunction(() => fixture.dirReads.filter(r => r.route === "/v1/media/now-next").length === 2);
  await control(page,"category/directory/genre/music").click();
  // The previous selection also contains Music Box. Wait until the old row
  // is detached and the filtered list is ready before advancing the timer.
  await control(page,"browse/live:1").waitFor({state:"detached"});
  await control(page,"browse/live:2").waitFor();
  await page.clock.fastForward(60000);
  await page.waitForFunction(() => fixture.dirReads.filter(r => r.route === "/v1/media/now-next").length >= 3);
  assert.deepEqual(await batches(), ["1:live:1,1:live:2", "1:live:1,1:live:2", "1:live:2"]);
  await page.evaluate(() => fixture.library.open("search"));
  await page.clock.fastForward(120000);
  assert.equal((await batches()).length,3);
});

test("a directory rebuild while opening additional copies returns to a usable provider guide", async t => {
  const page = await signedDirectory(t, () => { fixture.copiesError = 503; });
  await control(page,"browse/live:1").evaluate(node => node.tvHold());
  await control(page,"category/1").waitFor();
  await control(page,"browse/live:1").waitFor();
  assert.equal(await page.locator(".dir-entry").count(), 0);
  assert.equal(await page.evaluate(() => fixture.calls.includes("live/all")), false);
});

test("Back restores a channel's options deep in a virtual guide and Down reaches the next page by remote", async t => {
  const page = await signedDirectory(t, () => { fixture.fullPage = true; });
  await control(page,"category/directory/all").click();
  await control(page,"browse/live:100").focus();
  await page.evaluate(() => {
    for (let i = 0; i < 59; i++) TVFocus.move([0,1]);
  });
  await page.waitForFunction(() => document.activeElement.dataset.libKey === "browse/live:159");
  assert.ok(await page.locator(".dir-entry").count() < 60);
  // One copy: hold OK goes straight to the channel's Details.
  await page.evaluate(() => document.activeElement.tvHold());
  await page.locator(".lib-type-detail").waitFor();
  await page.evaluate(() => fixture.library.back());
  await page.waitForFunction(() => document.activeElement.dataset.libKey === "browse/live:159");
  await page.evaluate(() => TVFocus.move([0,1]));
  assert.equal(await page.evaluate(() => document.activeElement.dataset.libKey), "page/next");
  await page.keyboard.press("Enter");
  await page.waitForFunction(() => document.activeElement.dataset.libKey === "browse/live:4");
});

test("Discover rebinds feed cards across deliveries and preserves search, genre and catalog rail attribution", async t => {
  const page = await profilePage(t);
  const homeCard = control(page, "home-profile-PERSONALIZED/movie:0");
  await homeCard.focus();
  await page.evaluate(() => fixture.library.open("movie"));
  const key = "discover-PERSONALIZED/movie:0", pick = control(page, key);
  await control(page, "discover-new/movie:500").focus();
  await pick.focus();
  await page.evaluate(async () => {
    const f = fixture;
    window.originalPick = document.activeElement;
    await f.activity.flush();
    const items = f.home.sections[0].items;
    const index = items.findIndex(i => i.media_id === "1:movie:0");
    const [updated] = items.splice(index, 1);
    updated.delivery_id = "discover-second";
    updated.id = "new-pick";
    items.push(updated);
    // Let the strong receipt drive the conditional read on the existing Discover page.
    f.activity.feedback(originalPick.tvItem, "more_like_this");
    await f.activity.flush();
  });
  await page.waitForFunction(() => document.activeElement.tvItem?.recommendation?.delivery_id === "discover-second");
  assert.deepEqual(await page.evaluate(() => [document.activeElement === originalPick,
    originalPick === originalPick.parentElement.lastElementChild,
    document.querySelectorAll('[data-scroll-key="rail/discover-feed-PERSONALIZED"]').length]), [true, true, 1]);
  await pick.evaluate(node => node.tvPlay());
  await page.evaluate(() => fixture.activity.flush());
  const facts = await page.evaluate(() => ({
    exposures: fixture.events.filter(e => e.event_type === "recommendation_exposure" && e.media_id === "1:movie:0")
      .map(e => [e.delivery_id, e.item_id, e.section_id]),
    organic: fixture.events.some(e => e.event_type === "recommendation_exposure" && e.media_id === "1:movie:500"),
    origin: fixture.plays.at(-1).options.origin.recommendation.delivery_id
  }));
  assert.deepEqual(facts, {exposures: [["delivery-3", "pick-3", "new_for_you"], ["discover-second", "new-pick", "new_for_you"]],
    organic: false, origin: "discover-second"});
  await pick.evaluate(node => node.dispatchEvent(new MouseEvent("contextmenu", {bubbles: true, cancelable: true})));
  await page.getByRole("button", {name: "Hide this recommendation"}).click();
  await pick.waitFor({state: "detached"});
  await page.locator('[data-scroll-key="rail/discover-feed-PERSONALIZED"] .lib-card').last().focus();
  await page.evaluate(() => TVFocus.move([1, 0]));
  assert.equal(await page.evaluate(() => document.activeElement.dataset.libKey), "undo-hide");
  await page.keyboard.press("Enter");
  await pick.waitFor();
  await page.evaluate(async () => {
    await fixture.activity.flush();
    fixture.directoryReply = path => {
      if (path.startsWith("/v1/me/home?")) {
        return new Promise(resolve => { fixture.releaseDiscover = () => resolve(fixture.home); });
      }
    };
    fixture.binding.invalidateHome();
    fixture.library.refresh();
  });
  await page.waitForFunction(() => typeof fixture.releaseDiscover === "function");
  await control(page, "category/@all").click();
  const pageCard = control(page, "browse/movie:500");
  await pageCard.focus();
  await page.evaluate(async () => {
    fixture.releaseDiscover();
    await fixture.binding.home();
  });
  assert.equal(await page.locator(".lib-discover, [data-lib-key^='discover-PERSONALIZED']").count(), 0);
  assert.equal(await page.evaluate(() => document.activeElement.dataset.libKey), "browse/movie:500");
});

test("MediaPlay on organic search results records one selection per activation before movie or series playback", async t => {
  const page = await profilePage(t);
  await page.evaluate(() => {
    fixture.directoryReply = path => {
      if (!path.startsWith("/v1/media?")) return;
      const query = new URL(path, "https://catalog.example").searchParams;
      if (query.get("q") === "harbor" && query.get("type") === "SERIES") {
        return {items: [fixture.home.sections[0].items[0].media]};
      }
    };
    fixture.library.open("search");
  });
  await page.getByRole("searchbox").fill("harbor");
  await control(page, "results-movie/movie:1").evaluate(n => n.tvPlay());
  await control(page, "results-series/series:s").evaluate(n => n.tvPlay());
  await page.waitForFunction(() => fixture.plays.at(-1)?.item.kind === "episode");
  await page.evaluate(() => fixture.activity.flush());
  assert.deepEqual(await page.evaluate(() => fixture.events.filter(e => ["search_selection","details_open"].includes(e.event_type))
    .map(e => [e.event_type, e.media_id, !!e.delivery_id])), [
    ["search_selection","1:movie:1",false], ["search_selection","1:series:s",false]
  ]);
  assert.equal(await page.evaluate(() => fixture.reads.filter(([p]) => p === "/v1/me/search/history").length), 1);
});

test("returning to signed-in Home refreshes recent channels without duplicating their shelf or creating feed impressions", async t => {
  const page = await profilePage(t);
  await control(page, "home-profile-PERSONALIZED/movie:0").waitFor();
  await page.evaluate(() => {
    fixture.profileStore.recentChannels = () => [{kind:"live", id:"42", title:"Station", recentRef:true}];
    fixture.library.refresh();
    fixture.library.refresh();
  });
  await control(page, "home-recent/live:42").focus();
  await page.evaluate(() => fixture.activity.flush());
  assert.equal(await page.locator('[data-scroll-key="rail/home-recent"]').count(), 1);
  assert.equal(await page.evaluate(() => fixture.events.some(e => e.media_id === "1:live:42")), false);
});

test("Details shows one sourced rating, honest facts and genre chips, and a Versions sheet that picks and plays copies", async t => {
  const page = await profilePage(t);
  await page.locator('[data-lib-key$="/movie:0"]').first().waitFor();
  await page.evaluate(() => {
    const now = Date.now();
    const row = (id, extra) => Object.assign({id: "1:movie:" + id, remote_id: id, provider_id: 1, type: "MOVIE", active: true,
      name: "Account movie " + id, stream_url: "https://content.example/" + id + ".mkv", duration_ms: 7800000}, extra);
    fixture.directoryReply = path => {
      if (path === "/v1/media/1%3Amovie%3A0/versions?include_locked=false") return {items: [
        row("10", {presentation: {display_title: "Account movie 0", tags: ["4K", "HEVC"]}, video_metadata: {width: 3840, height: 1600,
          audio_tracks: [{language: "en"}, {language: "fa"}], subtitle_tracks: [{language: "ar", forced: false}]}}),
        row("11", {presentation: {display_title: "Account movie 0", tags: ["FHD"]},
          technical_info: {width: 1920, height: 1080, source: "XTREAM_VOD_INFO", scope: "MEDIA", stale: false}})]};
      if (path.startsWith("/v1/genres?")) return {items: [{id: "comedy", name: "Comedy", count: 130}, {id: "drama", name: "Drama", count: 3}]};
      if (path.startsWith("/v1/media?") && path.includes("genre=drama")) return {items: [
        row("70", {added_at: new Date(now - 86400000).toISOString(), video_metadata: {width: 3840, height: 2160}}),
        row("71", {technical_info: {width: 3840, height: 2160, stale: false}}),
        row("72", {presentation: {display_title: "Measured lower", tags: ["4K"]}, video_metadata: {width: 1920, height: 1080}})]};
    };
    const card = document.querySelector('[data-lib-key$="/movie:0"]');
    fixture.opened = Object.assign({}, card.tvItem, {genres: ["drama", "comedy", "not_a_genre"], tmdbRating: 7.84, rating: 5.8});
    fixture.library.showDetails(fixture.opened);
  });
  const versions = page.locator('[data-lib-key="versions"]');
  await versions.waitFor();
  assert.equal(await versions.textContent(), "Versions · 3");
  // One rating, with its source: TMDB's, not also the provider's 5.8.
  assert.deepEqual(await page.locator(".lib-detail-meta .lib-rating").allTextContents(), ["★ 7.8"]);
  // Play uses the best copy (measured 4K) and says so; its facts show what was measured or read.
  assert.equal(await page.locator('[data-lib-key="play"]').textContent(), "Play · 4K");
  assert.deepEqual(await page.locator(".lib-detail-facts .lib-fact").allTextContents(), ["4K", "HEVC", "Arabic subs", "Persian audio"]);
  assert.deepEqual(await page.locator(".lib-detail-facts .lib-fact.is-claimed").allTextContents(), ["HEVC"]);
  // Badges need no legend (V52): a claim is outlined, nothing explains it.
  assert.equal(await page.locator(".lib-facts-note").count(), 0);
  assert.deepEqual(await page.locator(".lib-genre-chips .lib-chip").allTextContents(), ["Drama", "Comedy"]);

  // The sheet opens on the copy Play uses; Up/Down stay inside; Back closes it onto its button.
  await versions.click();
  const rows = page.locator(".lib-sheet .lib-sheet-row");
  assert.equal(await rows.count(), 3);
  assert.equal(await page.evaluate(() => document.activeElement.dataset.libKey), "version/movie:10");
  // The copy Play uses carries the mint check (and says so to a screen reader); no legend (V56).
  assert.match(await rows.nth(1).textContent(), /Play uses this/);
  assert.deepEqual(await page.locator(".lib-sheet-row.is-chosen").evaluateAll(nodes => nodes.map(node => node.dataset.libKey)), ["version/movie:10"]);
  assert.equal(await page.locator(".lib-sheet-row.is-chosen .ui-icon").count(), 1);
  assert.equal(await page.locator(".lib-sheet-legend").count(), 0);
  await page.evaluate(() => { TVFocus.move([0, 1]); TVFocus.move([0, 1]); TVFocus.move([-1, 0]); TVFocus.move([1, 0]); });
  assert.equal(await page.evaluate(() => document.activeElement.dataset.libKey), "version/movie:11");
  assert.equal(await page.evaluate(() => fixture.library.back()), true);
  assert.equal(await page.locator(".lib-sheet").count(), 0);
  assert.equal(await page.evaluate(() => document.activeElement.dataset.libKey), "versions");
  assert.equal(await page.locator(".lib-page-head h1").textContent(), "Account movie 0");

  // OK on a copy plays that copy, and Play follows the choice.
  await versions.click();
  await page.locator('[data-lib-key="version/movie:11"]').click();
  assert.equal(await page.evaluate(() => fixture.plays.at(-1).item.id), "11");
  assert.deepEqual(await page.evaluate(() => fixture.plays.at(-1).options.copyKeys), ["movie:0","movie:10","movie:11"]);
  assert.equal(await page.locator('[data-lib-key="play"]').textContent(), "Play · 1080p");
  assert.deepEqual(await page.locator(".lib-detail-facts .lib-fact").allTextContents(), ["1080p"]);
  assert.deepEqual(await page.locator(".lib-detail-facts .lib-fact.is-claimed").allTextContents(), ["1080p"]);

  // Opened again, Play resumes the copy watched last.
  await page.evaluate(() => {
    fixture.store.setProgress({kind: "movie", id: "11"}, {position: 600, duration: 7800, playedAt: Date.now()});
    fixture.library.back();
    fixture.library.showDetails(fixture.opened);
  });
  await page.locator('[data-lib-key="versions"]').waitFor();
  await page.waitForFunction(() => document.querySelector('[data-lib-key="play"]').textContent === "Resume · 1080p");

  // A genre chip opens Movies on that genre with focus in its grid; flags are honest.
  await page.locator('[data-lib-key="genre-chip/drama"]').click();
  await page.locator('[data-lib-key="browse/movie:70"]').waitFor();
  assert.equal(await page.locator('[data-lib-key="category/@genre:drama"]').getAttribute("aria-pressed"), "true");
  await page.waitForFunction(() => (document.activeElement.dataset.libKey || "").startsWith("browse/"));
  const flags = id => page.locator('[data-lib-key="browse/movie:' + id + '"] .lib-flag');
  // One flag per card: a measured 4K first, else NEW; a provider's claim never (artwork prints its own).
  assert.deepEqual(await flags("70").allTextContents(), ["4K"]);  // measured 4K, also new: quality wins
  assert.deepEqual(await flags("71").allTextContents(), []);      // only claimed: shown on Details, not the card
  assert.deepEqual(await flags("72").allTextContents(), []);      // measured 1080p outranks the "4K" label
  // Back returns to the title, on the chip that left it.
  assert.equal(await page.evaluate(() => fixture.library.back()), true);
  await page.locator('[data-lib-key="versions"]').waitFor();
  assert.equal(await page.locator(".lib-page-head h1").textContent(), "Account movie 0");
});

test("device-only Details keeps the provider's rating and genre text, with no versions or genre chips", async t => {
  const page = await launch(t);
  await page.evaluate(() => {
    fixture.library.open("movie");
    fixture.library.showDetails(Object.assign({}, fixture.movies[0], {rating: 6.44, genre: "Drama, Crime"}));
  });
  await page.locator('[data-lib-key="play"]').waitFor();
  await page.waitForFunction(() => fixture.calls.includes("detail/" + fixture.movies[0].id));
  assert.deepEqual(await page.locator(".lib-detail-meta .lib-rating").allTextContents(), ["★ 6.4"]);
  assert.match(await page.locator(".lib-detail-meta").textContent(), /Drama, Crime/);
  assert.equal(await page.locator(".lib-genre-chips").count(), 0);
  assert.equal(await page.locator('[data-lib-key="versions"]').count(), 0);
  // A provider's flat 10 is a placeholder, not a rating.
  await page.evaluate(() => { fixture.library.back(); fixture.library.showDetails(Object.assign({}, fixture.movies[1], {rating: 10})); });
  await page.locator('[data-lib-key="play"]').waitFor();
  assert.equal(await page.locator(".lib-detail-meta .lib-rating").count(), 0);
});

test("Details agree with the card: its title, people as Director, credits without a provider-title row, a language word", async t => {
  const page = await launch(t);
  await page.evaluate(() => {
    // A device-only detail read renames the work to its original-language title.
    fixture.provider.movie = async item => Object.assign({}, item, {title: "Nameja gredzens", plot: "A king's ring",
      director: "6th & Idaho, Dylan Clark Productions, Aigars Grauba, DC Films", cast: "Edvin Endre, James Bloor"});
    fixture.library.open("movie");
    fixture.library.showDetails(Object.assign({}, fixture.movies[0], {title: "IR - The Pagan King (2018) شاه بت پرست - دوبله"}));
  });
  await page.getByText("A king's ring").waitFor();
  assert.equal(await page.locator(".lib-page-head h1").textContent(), "The Pagan King");
  assert.equal(await page.locator(".lib-page-head .lib-back").count(), 0);
  assert.deepEqual(await page.locator(".lib-credits dt").allTextContents(), ["Director", "Cast"]);
  assert.equal(await page.locator(".lib-credits dd").first().textContent(), "Aigars Grauba");
  const meta = await page.locator(".lib-detail-meta").textContent();
  assert.match(meta, /2018/);
  assert.match(meta, /Persian/);
  assert.doesNotMatch(meta, /\bIR\b|Movie/);
  assert.equal(await page.getByText("Provider title").count(), 0);
  // A director field of companies only shows no Director row at all.
  await page.evaluate(() => {
    fixture.provider.movie = async item => Object.assign({}, item, {plot: "Second plot", director: "Warner Bros. Pictures, 6th & Idaho"});
    fixture.library.back();
    fixture.library.showDetails(fixture.movies[1]);
  });
  await page.getByText("Second plot").waitFor();
  assert.equal(await page.locator(".lib-credits dt").count(), 0);
});

test("device Movies open on the category used last, else the first in the viewer's language, with the first title focused", async t => {
  const page = await launch(t);
  await page.evaluate(() => {
    const categories = fixture.provider.categories;
    fixture.provider.categories = async kind => [{id: "9", name: "IR - PERSIAN SUB/DUB"}, ...await categories(kind)];
    fixture.library.open("movie");
  });
  await page.waitForFunction(() => (document.activeElement.dataset.libKey || "").startsWith("browse/movie:"));
  assert.equal(await page.locator('[data-lib-key="category/1"]').getAttribute("aria-pressed"), "true");
  assert.equal(await page.evaluate(() => fixture.calls.includes("movie/9")), false);
  // The viewer moves into Second; Movies reopens there, on its first title.
  await page.locator('[data-lib-key="category/2"]').click();
  await page.waitForFunction(() => document.activeElement.dataset.libKey === "browse/movie:50");
  await page.evaluate(() => { fixture.library.open("home"); fixture.library.open("movie"); });
  await page.waitForFunction(() => document.querySelector('[data-lib-key="category/2"]')?.getAttribute("aria-pressed") === "true");
  await page.waitForFunction(() => document.activeElement.dataset.libKey === "browse/movie:50");
});

test("the Versions sheet is an overlay on <body>: fixed at the right, focus scoped, the page never scrolls, Back returns", async t => {
  const page = await profilePage(t);
  await page.locator('[data-lib-key$="/movie:0"]').first().waitFor();
  await page.evaluate(() => {
    const row = id => ({id: "1:movie:" + id, remote_id: id, provider_id: 1, type: "MOVIE", active: true,
      name: "Account movie " + id, stream_url: "https://content.example/" + id + ".mkv", duration_ms: 7800000,
      technical_info: {width: 1920, height: 1080, stale: false}});
    fixture.directoryReply = path => path === "/v1/media/1%3Amovie%3A0/versions?include_locked=false" ?
      {items: Array.from({length: 9}, (_, i) => row(String(30 + i)))} : undefined;
    const card = document.querySelector('[data-lib-key$="/movie:0"]');
    // A provider prefix of a quality and a marketing label: the claim still counts, the label never shows.
    fixture.library.showDetails(Object.assign({}, card.tvItem, {title: "4K-TOP - The Social Reckoning (2026)"}));
  });
  const versions = page.locator('[data-lib-key="versions"]');
  await versions.waitFor();
  assert.equal(await versions.textContent(), "Versions · 10");
  const meta = await page.locator(".lib-detail-meta").textContent();
  assert.equal(await page.locator(".lib-detail-line").textContent(), "2026");
  assert.doesNotMatch(meta, /TOP|4K-/);
  assert.equal(await page.locator(".lib-page-head h1").textContent(), "The Social Reckoning");
  assert.equal(await page.locator('[data-lib-key="play"]').textContent(), "Play · 4K");      // the claimed 4K copy
  assert.deepEqual(await page.locator(".lib-detail-facts .lib-fact.is-claimed").allTextContents(), ["4K"]);

  const before = await page.evaluate(() => document.querySelector("#library").scrollTop);
  await versions.click();
  const geometry = await page.evaluate(() => {
    const sheet = document.querySelector(".lib-sheet"), box = sheet.getBoundingClientRect();
    return {parent: sheet.parentElement === document.body, position: getComputedStyle(sheet).position,
      top: box.top, bottom: box.bottom, right: box.right, left: box.left, width: innerWidth, height: innerHeight,
      inLibrary: document.querySelector("#library").contains(sheet)};
  });
  assert.equal(geometry.parent, true);
  assert.equal(geometry.inLibrary, false);
  assert.equal(geometry.position, "fixed");
  assert.equal(geometry.top, 0);
  assert.equal(geometry.bottom, geometry.height);
  assert.equal(geometry.right, geometry.width);
  assert.ok(geometry.left > geometry.width / 2, "the sheet sits on the right");
  // Walk to the tenth copy: the list slides inside the sheet; Details stays where it was.
  assert.equal(await page.evaluate(() => document.activeElement.dataset.libKey), "version/movie:0");
  await page.evaluate(() => { for (let i = 0; i < 12; i++) TVFocus.move([0, 1]); TVFocus.move([-1, 0]); TVFocus.move([0, -1]); TVFocus.move([0, 1]); });
  assert.equal(await page.evaluate(() => document.activeElement.dataset.libKey), "version/movie:38");
  assert.ok(await page.evaluate(() => document.querySelector(".lib-sheet").contains(document.activeElement)));
  // The list slides by transform (0.26 s); once settled the tenth copy is inside the sheet's clip.
  await page.waitForFunction(() => {
    const box = document.activeElement.getBoundingClientRect(), clip = document.querySelector(".lib-sheet-clip").getBoundingClientRect();
    return box.top >= clip.top - 1 && box.bottom <= clip.bottom + 1;
  }, null, {timeout: 2000});
  assert.equal(await page.evaluate(() => document.querySelector("#library").scrollTop), before);
  // Back closes it onto the button, and the page's own focus moves work again.
  assert.equal(await page.evaluate(() => fixture.library.back()), true);
  assert.equal(await page.locator(".lib-sheet").count(), 0);
  assert.equal(await page.evaluate(() => document.activeElement.dataset.libKey), "versions");
  await page.evaluate(() => TVFocus.move([-1, 0]));
  assert.notEqual(await page.evaluate(() => document.activeElement.dataset.libKey), "versions");
  // Leaving the page with the sheet open removes it and its focus scope.
  await versions.click();
  await page.evaluate(() => fixture.library.open("home"));
  assert.equal(await page.locator(".lib-sheet").count(), 0);
  await page.locator('[data-lib-key$="/movie:0"]').first().waitFor();
  await page.evaluate(() => document.querySelector('[data-lib-key$="/movie:0"]').focus());
  await page.evaluate(() => TVFocus.move([1, 0]));
  assert.ok(await page.evaluate(() => document.querySelector("#library").contains(document.activeElement)));
});

test("cards show language and region codes only: TOP, VIP, NF and 4K-TOP never appear", async t => {
  const page = await launch(t);
  await page.evaluate(() => {
    for (const [id, title] of [["901", "TOP - The Social Reckoning (2026)"], ["902", "4K-TOP - Night Train (2025)"],
        ["903", "VIP - Desert Song (2024)"], ["904", "NF - Glass Onion (2022)"], ["905", "4K-EN - The Crossing (2025)"]]) {
      fixture.movies.unshift({kind: "movie", id, title, categoryId: "1"});   // first, inside the rendered window
    }
    fixture.library.open("movie");
  });
  const meta = id => page.locator('[data-lib-key="browse/movie:' + id + '"] .lib-card-meta').textContent();
  await page.locator('[data-lib-key="browse/movie:905"]').waitFor();
  assert.equal(await meta("901"), "2026");
  assert.equal(await meta("902"), "2025");
  assert.equal(await meta("903"), "2024");
  assert.equal(await meta("904"), "2022");
  assert.equal(await meta("905"), "2025");
  // A claimed 4K is not flagged on the card (the artwork carries its own); Details shows it as a claim.
  assert.equal(await page.locator('[data-lib-key="browse/movie:902"] .lib-flag').count(), 0);
});


test("polish: one-decimal ratings, 24-hour guide times from the TV, quiet secondary actions, readable 'More in'", async t => {
  const page = await launch(t);
  await page.evaluate(() => {
    window.tizen = {time: {getTimeFormat: () => "h:m:s"}};
    TVFormat.reset();
    const categories = fixture.provider.categories;
    fixture.provider.categories = async kind => (await categories(kind)).map(group =>
      group.id === "1" ? Object.assign({}, group, {name: "TOP MOVIES BLURAY ⁴ᴷ (MULTI-SUBS)"}) : group);
    fixture.library.open("movie");
    fixture.library.showDetails(Object.assign({}, fixture.movies[0], {rating: 7, categoryId: "1"}));
  });
  await page.locator('[data-lib-key="play"]').waitFor();
  assert.deepEqual(await page.locator(".lib-detail-meta .lib-rating").allTextContents(), ["★ 7.0"]);
  // One row of actions at one height (V50): Play, Favorite, Mark watched — no second row.
  await page.waitForFunction(() => document.querySelector('[data-lib-key="watched"]'));
  const row = await page.locator(".lib-actions > button").evaluateAll(nodes => nodes.map(node => {
    const box = node.getBoundingClientRect();
    return {key: node.dataset.libKey, top: Math.round(box.top), height: Math.round(box.height)};
  }));
  assert.deepEqual(row.map(button => button.key), ["play", "favorite", "watched"]);
  assert.equal(new Set(row.map(button => button.top)).size, 1);
  assert.equal(new Set(row.map(button => button.height)).size, 1);
  // A toggle keeps its width when it flips (V44).
  const width = () => page.locator('[data-lib-key="favorite"]').evaluate(node => node.getBoundingClientRect().width);
  const before = await width();
  await page.getByRole("button", {name: "Add to Favorites"}).click();
  await page.getByRole("button", {name: "Remove from Favorites"}).waitFor();
  assert.equal(await width(), before);
  assert.equal(await page.locator('[data-lib-key="favorite"]').getAttribute("aria-pressed"), "true");
  await page.getByRole("heading", {name: "More in Top Movies Bluray 4K (Multi-Subs)"}).waitFor();
  // A channel's guide uses the TV's 24-hour clock.
  await page.evaluate(() => { fixture.library.back(); fixture.library.open("live"); fixture.library.showDetails(fixture.live[0]); });
  await page.locator(".lib-guide-row").first().waitFor();
  assert.match(await page.locator(".lib-guide-row .lib-card-meta").first().textContent(), /· \d{2}:\d{2}–\d{2}:\d{2}$/);
});

test("polish: Discover cards sit under their heading with room for the focus ring; options open as a right-hand sheet", async t => {
  const page = await profilePage(t, true);
  await page.evaluate(() => { fixture.home.sections.pop(); fixture.finish(); });
  // Stage Options sit under the metadata line, as actions do on Details, not in the eyebrow.
  const card = page.locator('[data-lib-key="home-profile-PERSONALIZED/series:s"]');
  await card.focus();
  await page.waitForFunction(() => !document.querySelector(".lib-stage-options").hidden);
  assert.equal(await page.evaluate(() => document.querySelector(".lib-stage-options").parentElement.className), "lib-stage-actions");
  assert.equal(await page.evaluate(() => document.querySelector(".lib-stage-actions").previousElementSibling.matches(".lib-stage-meta, .lib-stage-airing")), true);
  assert.equal(await page.locator(".lib-stage-head .lib-stage-options").count(), 0);
  await page.evaluate(() => TVFocus.move([0, -1]));
  assert.equal(await page.evaluate(() => document.activeElement.dataset.libKey), "stage-options");
  await page.keyboard.press("Enter");
  await page.getByRole("dialog").waitFor();
  const sheet = await page.evaluate(() => {
    const box = document.querySelector(".lib-feedback-options").getBoundingClientRect();
    return {top: box.top, right: box.right, bottom: box.bottom, left: box.left, width: innerWidth, height: innerHeight};
  });
  assert.equal(sheet.top, 0);
  assert.equal(Math.round(sheet.right), sheet.width);
  assert.equal(Math.round(sheet.bottom), sheet.height);
  assert.ok(sheet.left > sheet.width / 2);
  await page.evaluate(() => fixture.library.backStep());
  await page.getByRole("dialog").waitFor({state: "hidden"});

  await page.evaluate(() => fixture.library.open("movie"));
  const first = page.locator('[data-lib-key^="discover-new/"]').first();
  await first.waitFor();
  // At rest the first card lines up with its heading…
  const offset = await page.evaluate(() => {
    const card = document.querySelector('[data-lib-key^="discover-new/"]'), rail = card.closest(".lib-rail");
    return card.querySelector(".lib-art").getBoundingClientRect().left - rail.querySelector(".lib-section-head h2").getBoundingClientRect().left;
  });
  // …and focused, its 1.07 scale and ring stay inside the rail's clip.
  await first.focus();
  await page.waitForTimeout(350);                                    // the focus scale settles
  const ring = await page.evaluate(() => {
    const focused = document.activeElement;
    return focused.querySelector(".lib-art").getBoundingClientRect().left - focused.closest(".lib-rail-body").getBoundingClientRect().left;
  });
  const geometry = {ring, offset};
  assert.ok(geometry.ring >= 6, "the scaled card and its 0.4rem ring stay inside the rail: " + geometry.ring);
  assert.ok(Math.abs(geometry.offset) <= 2, "cards line up with the rail heading: " + geometry.offset);
});

const homeRowsFixture = require("./fixtures/home-rows.cjs");
const homeRail = (page, title) => page.locator(".lib-shelf").filter({has:page.getByRole("heading",{name:title,exact:true})});
test("signed-in Home orders lazy shelves, caps rows and shows current programmes and watchable sport", async t => {
  const page = await profilePage(t, false, homeRowsFixture);
  const episodes = homeRail(page,"New episodes of your shows");
  await episodes.locator(".lib-card-flat").first().waitFor();
  const now = homeRail(page,"On now on your channels");
  await now.getByText("On air 9").waitFor();
  const sport = homeRail(page,"Live sport today");
  await sport.getByText("Lions v Tigers").waitFor();
  assert.deepEqual((await page.locator(".lib-shelf:not([hidden]) h2").allTextContents()).slice(0,7),
    ["New episodes of your shows","On now on your channels","For you","Live sport today","Hidden gems","My list","Browse by genre"]);
  // One card per show (C13): Harbor's earliest unwatched new episode, with the rest under View all.
  assert.equal(await episodes.locator(".lib-card:not(.lib-card-more)").count(),1);
  assert.match(await episodes.locator(".lib-card").first().innerText(), /S3 E2 · New[\s\S]*Harbor[\s\S]*25 new episodes/);
  assert.equal(await episodes.locator(".lib-card-more").count(),1);
  assert.equal(await homeRail(page,"For you").locator(".lib-card:not(.lib-card-more)").count(),20);
  assert.equal(await sport.locator(".home-text-tile").count(),1);
  assert.match(await sport.textContent(), /Station 9/);
  assert.equal(await now.locator("img").count() + await sport.locator("img").count(),0);
  for (const tile of [episodes.locator(".lib-art"), now.locator(".home-text-tile"), sport.locator(".home-text-tile"), homeRail(page,"Browse by genre").locator(".lib-genre-tile")]) {
    const ratio = await tile.first().evaluate(el => el.offsetWidth / el.offsetHeight);
    assert.ok(Math.abs(ratio - 16 / 9) < .025, "expected landscape tile, got " + ratio);
  }
  const progress = await now.locator(".lib-airing > span").first().evaluate(el => Number(el.style.transform.slice(7,-1)));
  assert.ok(progress >= .5 && progress < .6);
  const reads = await page.evaluate(() => fixture.homeReads);
  const shows = reads.filter(r => r.route.endsWith("/episodes"));
  assert.equal(shows.length,12);
  assert.equal(new Set(shows.map(r => r.route)).size,12);
  const extras = reads.filter(r => r.route.endsWith("/episodes") || ["/v1/genres","/v1/sports/events","/v1/live/channels","/v1/media/now-next"].includes(r.route));
  assert.ok(extras.every(r => r.firstCard && r.scope === "household/viewer" && r.providerId === "managed-1"));
  assert.equal(reads.find(r => r.route === "/v1/live/channels").query.media_ids,"1:live:9,1:live:8");
  await now.getByText("On air 9").click();
  assert.deepEqual(await page.evaluate(() => fixture.plays.at(-1).options.channels.map(c => c.catalogId)),["1:live:9","1:live:8"]);
  await sport.getByText("Lions v Tigers").click();
  await page.getByRole("heading",{name:"Lions v Tigers",exact:true}).waitFor();
});

test("Home stage: one eyebrow, a one-line headline, live programme with progress, and right-to-left titles on the start edge", async t => {
  const page = await profilePage(t, false, homeRowsFixture);
  const now = homeRail(page,"On now on your channels");
  await now.getByText("On air 9").waitFor();
  await now.locator(".home-text-tile").first().focus();
  const stage = page.locator(".lib-stage-copy");
  // The channel heads the stage; its programme leads the metadata line with a LIVE badge and a progress bar.
  await stage.locator(".lib-stage-live").waitFor();
  assert.equal(await stage.locator(".lib-stage-head").count(), 1);
  assert.equal(await stage.locator(".lib-stage-kind").textContent(), "Live TV");
  assert.match(await stage.locator(".lib-stage-meta").textContent(), /^LIVEOn air 9.* left$/);
  assert.equal(await stage.locator(".lib-stage-airing").isVisible(), true);
  const progress = await stage.locator(".lib-stage-airing > span").evaluate(el => Number(el.style.transform.slice(7,-1)));
  assert.ok(progress >= .5 && progress < .6, "programme progress " + progress);
  // Display size is one line; long titles step down a size instead of wrapping at display size.
  const clamp = () => stage.locator(".lib-stage-title").evaluate(el => [el.classList.contains("is-long"), getComputedStyle(el).webkitLineClamp]);
  const card = homeRail(page,"For you").locator(".lib-card").first();
  const retitle = title => card.evaluate((node, title) => {
    node.tvItem = {...node.tvItem, title, displayTitle:title, plot:"قصة عائلة صغيرة تعيش في قرية على البحر.", backdrop:"x"};
    node.blur(); node.focus();
  }, title);
  await retitle("حبتين");
  await stage.locator(".lib-stage-title", {hasText:"حبتين"}).waitFor();
  assert.deepEqual(await clamp(), [false, "1"]);
  assert.equal(await stage.locator(".lib-stage-airing").isVisible(), false);
  // An Arabic title and plot start on the same left edge as the eyebrow and the metadata line.
  const edges = await page.evaluate(() => [".lib-stage-head", ".lib-stage-title", ".lib-stage-plot"]
    .map(selector => Math.round(document.querySelector(selector).getBoundingClientRect().left)));
  assert.ok(edges.every(left => Math.abs(left - edges[0]) <= 1), "stage edges " + edges);
  await retitle("Harry Potter and the Philosopher's Stone");
  await stage.locator(".lib-stage-title", {hasText:"Harry Potter"}).waitFor();
  assert.deepEqual(await clamp(), [true, "2"]);
});

test("Home offers View all only where a row is cut short; On now's last tile says it opens the Guide (C12)", async t => {
  const page = await profilePage(t, false, homeRowsFixture);
  const now = homeRail(page,"On now on your channels");
  await now.getByText("On air 9").waitFor();
  await homeRail(page,"Recent channels").locator(".lib-card").first().waitFor();
  // A short personal row ends on its last title.
  for (const title of ["Recent channels", "My list"]) {
    const rail = homeRail(page, title);
    assert.ok(await rail.locator(".lib-card:not(.lib-card-more)").count() < 20, title);
    assert.equal(await rail.locator(".lib-card-more").count(), 0, title);
  }
  assert.equal(await now.locator(".lib-card-more .lib-more-label").textContent(), "Guide");
  // A capped row still offers the rest.
  assert.equal(await homeRail(page,"New episodes of your shows").locator(".lib-card-more").count(), 1);
});

test("New episodes filters local and account completions, plays the ordered series queue and restores Details focus", async t => {
  const page = await profilePage(t, false, homeRowsFixture);
  await page.evaluate(() => fixture.profileStore.setProgress({kind:"episode",id:"s2",seriesId:"s",title:"Two",season:3,number:2},
    {completed:true,position:1200,duration:1200,playedAt:Date.now()}));
  await page.evaluate(() => fixture.library.open("home"));
  const key = id => page.locator('[data-lib-key="home-episodes/episode:s' + id + '"]');
  await key(3).waitFor();
  assert.equal(await key(1).count() + await key(2).count(),0);
  assert.match(await key(3).innerText(), /S3 E3 · New/);
  await key(3).click();
  const played = await page.evaluate(() => fixture.plays.at(-1));
  assert.equal(played.url,"https://synthetic.invalid/episode-s3.mp4");
  assert.equal(played.options.nextItem.id,"s4");
  assert.deepEqual(played.item.subtitleTracks,[{language:"ar"}]);
  assert.deepEqual(played.options.nextItem.segments,[{type:"intro",start:10,end:32}]);
  assert.equal(played.options.episodes[0].id,"s1");
  await key(3).focus();
  await key(3).dispatchEvent("keydown",{key:"ContextMenu"});
  await page.locator(".lib-type-detail").waitFor();
  await page.evaluate(() => fixture.library.back());   // Details has no on-screen Back (V51)
  await page.waitForFunction(() => document.activeElement.dataset.libKey === "home-episodes/episode:s3");
  await page.evaluate(() => TVFocus.move([0,-1]));
  assert.equal(await page.evaluate(() => document.activeElement.dataset.libKey),"stage-options");
  await page.keyboard.press("Enter");
  await page.locator(".lib-type-detail").waitFor();
  await page.evaluate(() => fixture.library.back());
  await page.waitForFunction(() => document.activeElement.dataset.libKey === "home-episodes/episode:s3");
  await page.getByRole("button",{name:"View all New episodes of your shows"}).click();
  // View all is windowed. Visit each row before checking which episodes it contains.
  const all = await page.locator(".lib-type-homeMore .lib-vgrid").evaluate(grid => {
    const keys = new Set();
    grid.querySelector(".lib-card").focus();
    let previous;
    do {
      previous = document.activeElement;
      for (const card of grid.querySelectorAll(".lib-card")) keys.add(card.dataset.libKey);
      TVFocus.move([0,1]);
    } while (grid.contains(document.activeElement) && document.activeElement !== previous);
    return [...keys].sort();
  });
  const expected = Array.from({length:23}, (_, i) => i+3).concat(32);
  assert.deepEqual(all, expected.map(id => "home-episodes/episode:s" + id).sort());
  assert.equal(await page.evaluate(() => fixture.homeReads.filter(r => r.route.endsWith("/episodes")).length),12);
});

test("Browse by genre opens the Movies genre grid and Back returns to the chosen tile", async t => {
  const page = await profilePage(t, false, homeRowsFixture);
  const genres = homeRail(page,"Browse by genre");
  await genres.getByText("Genre 0",{exact:true}).waitFor();
  assert.equal(await genres.locator(".lib-genre-tile").count(),20);
  assert.match(await genres.locator(".lib-genre-tile").first().textContent(),/400 titles/);
  await genres.getByRole("button",{name:"View all Browse by genre"}).click();
  await page.locator('[data-lib-key="genre/genre22"]').click();
  await page.waitForFunction(() => fixture.pages?.some(p => p[0] === "MOVIE" && p[1] === "genre22"));
  assert.equal(await page.locator(".lib-type-movie .lib-category[aria-pressed=true]").getAttribute("data-lib-key"),"category/@genre:genre22");
  await page.getByRole("button",{name:"Back",exact:true}).click();
  assert.equal(await page.evaluate(() => document.activeElement.dataset.libKey),"genre/genre22");
});

test("Sports shows match cards: LIVE, teams with crests, friendly times, and Refresh last (V67)", async t => {
  const page = await profilePage(t, false, homeRowsFixture);
  await page.evaluate(() => fixture.library.open("sports"));
  const match = page.locator(".sports-row", {has: page.locator(".sports-team")}).first();
  await match.waitFor();
  assert.deepEqual(await match.locator(".sports-team-name").allTextContents(), ["Lions", "Tigers"]);
  assert.deepEqual(await match.locator(".sports-crest").allTextContents(), ["L", "T"]);
  assert.equal(await match.locator(".ui-badge.is-live").textContent(), "LIVE");
  assert.match(await match.getAttribute("aria-label"), /^Lions v Tigers, Live/);
  assert.match(await page.locator(".sports-section").filter({hasText: "Coming up"}).locator(".sports-meta").first().textContent(), /^(Today|Tomorrow) · /);
  // The page opens on the first match; refreshing waits at the end of the page.
  await page.waitForFunction(() => document.activeElement.classList.contains("sports-row"));
  assert.equal(await page.evaluate(() => document.querySelector(".sports-refresh") === document.querySelector("#library-root > :last-child, .tv-library > :last-child")), true);
});

test("Home omits On now without a dated live play inside fourteen days", async t => {
  const page = await profilePage(t, false, homeRowsFixture);
  await page.evaluate(() => { fixture.liveAge=15; fixture.homeReads=[]; fixture.library.open("home"); });
  await homeRail(page,"Live sport today").getByText("Lions v Tigers").waitFor();
  assert.equal(await homeRail(page,"On now on your channels").count(),0);
  assert.equal(await page.evaluate(() => fixture.homeReads.some(r => r.route === "/v1/live/channels")),false);
});

test("Home updates a focused programme in place and expires its series cache after four hours", async t => {
  const page = await profilePage(t, false, homeRowsFixture);
  const now = homeRail(page,"On now on your channels");
  await homeRail(page,"New episodes of your shows").locator(".lib-card").first().waitFor();
  const tile = now.locator(".home-text-tile").first();
  // The first timer was installed before the fake clock. Reenter Home under the clock.
  await page.clock.install();
  await page.evaluate(() => fixture.library.open("home"));
  await now.getByText("On air 9").waitFor();
  await tile.focus();
  await page.evaluate(() => { fixture.focusedProgramme = document.activeElement; fixture.programTitle = "Evening news"; });
  await page.clock.fastForward(61000);
  await now.getByText("Evening news 9").waitFor();
  assert.equal(await page.evaluate(() => document.activeElement === fixture.focusedProgramme),true);
  await page.clock.fastForward(4 * 3600000);
  await page.evaluate(() => fixture.library.open("home"));
  await homeRail(page,"New episodes of your shows").locator(".lib-card").first().waitFor();
  assert.equal(await page.evaluate(() => fixture.homeReads.filter(r => r.route.endsWith("/episodes")).length),24);
});

test("a shelf arriving above the focused one leaves the viewer's row where it was (ui-audit-flow F23)", async t => {
  const page = await profilePage(t, false, homeRowsFixture);
  await homeRail(page,"Live sport today").getByText("Lions v Tigers").waitFor();
  const card = homeRail(page,"Hidden gems").locator(".lib-card").first();
  await card.evaluate(node => TVFocus.focus(node));
  await page.waitForTimeout(500);
  const top = () => card.evaluate(node => Math.round(node.closest("[data-nav-row]").getBoundingClientRect().top));
  const before = await top();
  await page.evaluate(() => {
    fixture.profileStore.setProgress({kind:"episode",seriesId:"continued",seriesTitle:"Voyage",id:"c1",title:"Pilot",number:1,season:1},
      {position:100,duration:1800});
    fixture.library.refresh();
  });
  await homeRail(page,"Continue watching").locator(".lib-card").first().waitFor();
  await page.waitForTimeout(600);
  assert.equal(await card.evaluate(node => node === document.activeElement), true);
  assert.equal(await top(), before);
});

test("feedback patches preserve the four Home shelves and prioritise a continued series outside My list", async t => {
  const page = await profilePage(t, false, homeRowsFixture);
  // One card per show (C13): Harbor's card starts at its earliest unwatched new episode.
  const episode = control(page,"home-episodes/episode:s2");
  await episode.waitFor();
  await page.evaluate(() => {
    fixture.profileStore.setProgress({kind:"episode",seriesId:"continued",seriesTitle:"Voyage",id:"c1",title:"Pilot",number:1,season:1},
      {position:100,duration:1800});
    fixture.library.refresh();
  });
  await page.waitForFunction(() => fixture.homeReads.some(r => r.route === "/v1/media/1:series:continued/episodes"));
  await homeRail(page,"Live sport today").getByText("Lions v Tigers").waitFor();
  assert.deepEqual((await page.locator(".lib-shelf:not([hidden]) h2").allTextContents()).slice(0,8),
    ["Continue watching","New episodes of your shows","On now on your channels","For you","Live sport today","Hidden gems","My list","Browse by genre"]);
  await episode.evaluate(el => { fixture.episodeButton = el; });
  const movie = control(page,"home-profile-for_you/movie:0");
  await movie.dispatchEvent("contextmenu");
  await control(page,"option/NOT_INTERESTED").click();
  await movie.waitFor({state:"detached"});
  assert.equal(await control(page,"home-profile-hidden_gems/movie:0").count(),0);
  await control(page,"undo-hide").click();
  await movie.waitFor();
  await episode.focus();
  const counts = await page.evaluate(() => {
    const progressReads = fixture.homeReads.filter(r => r.route === "/v1/me/progress");
    fixture.binding.invalidateProgress();
    fixture.binding.invalidateHome();
    fixture.library.refresh();
    return [progressReads.filter(r => r.query.known_revision).length, progressReads.filter(r => r.query.cursor).length];
  });
  await page.waitForFunction(before => fixture.homeReads.filter(r => r.route === "/v1/me/progress" && r.query.known_revision).length > before, counts[0]);
  assert.equal(await page.evaluate(() => fixture.homeReads.filter(r => r.route === "/v1/me/progress" && r.query.cursor).length), counts[1]);
  assert.equal(await episode.evaluate(el => el === fixture.episodeButton && document.activeElement === el),true);
});

// ---- Home by time of day (daypart.js). Fixed local clocks; habits are counts only.
const titlesOnHome = page => page.locator(".lib-shelf:not([hidden]) h2").evaluateAll(nodes => nodes.map(node => node.textContent.replace(/ · .*$/, "")));
async function daypartHome(t, time, rows, extra = "") {
  const configure = "(" + homeRowsFixture.toString() + ")();" + extra +
    "fixture.profileStore.daypartHabits = () => (" + JSON.stringify(rows && {v: 1, c: rows}) + ");" +
    "fixture.profileStore.arrangeHome = () => fixture.arrange !== false;";
  const page = await profilePage(t, false, configure, {time: new Date(time)});
  await homeRail(page, "New episodes of your shows").locator(".lib-card").first().waitFor();
  await homeRail(page, "On now on your channels").locator(".lib-card, .home-text-tile").first().waitFor();
  await homeRail(page, "Live sport today").getByText("Lions v Tigers").waitFor();
  await homeRail(page, "Recent channels").locator(".lib-card").first().waitFor();
  return page;
}
const stageLine = page => page.locator(".lib-stage-daypart").textContent();

test("Home by time of day: cold start and Off keep today's order; the stage names the daypart", async t => {
  const cold = await daypartHome(t, "2026-11-24T08:00:00", null);
  const today = await titlesOnHome(cold);
  assert.deepEqual(today.slice(0, 7), ["New episodes of your shows", "On now on your channels", "For you", "Live sport today",
    "Hidden gems", "My list", "Browse by genre"]);
  assert.equal(await stageLine(cold), "Tuesday morning");
  const off = await daypartHome(t, "2026-11-24T08:00:00", {"weekday.morning": [9, 0, 0, 0, 0]}, "fixture.arrange = false;");
  assert.deepEqual(await titlesOnHome(off), today);
  assert.equal(await off.locator(".lib-stage-daypart").count(), 0);
});

test("Home by time of day lifts the rows of the viewer's habit for each daypart, never hides one, and explains it", async t => {
  const today = await titlesOnHome(await daypartHome(t, "2026-11-24T08:00:00", null));
  const cases = [
    // A weekday-morning news habit: On now (news channels first) and Recent channels lead.
    ["2026-11-24T08:00:00", {"weekday.morning": [6, 0, 1, 0, 0]}, ["On now on your channels", "Recent channels"],
      "Tuesday morning · You usually put the news on around now"],
    // Weekend afternoon sport while a match is on.
    ["2026-11-28T15:00:00", {"weekend.afternoon": [0, 6, 1, 0, 0]}, ["Live sport today", "On now on your channels"],
      "Saturday afternoon · You usually watch sport around now"],
    // Weekday evenings with films: Continue watching (none here) and For you.
    ["2026-11-24T20:00:00", {"weekday.evening": [0, 0, 1, 7, 1]}, ["For you"],
      "Tuesday evening · You usually start a film around now"],
    // After midnight is still Tuesday night: episodes.
    ["2026-11-25T00:30:00", {"weekday.night": [0, 0, 0, 1, 8]}, ["New episodes of your shows"],
      "Tuesday night · You usually watch an episode around now"]
  ];
  for (const [time, rows, lifted, line] of cases) {
    const page = await daypartHome(t, time, rows, 'fixture.channelGenres = {"8": "news"};');
    const order = await titlesOnHome(page);
    assert.deepEqual(order, lifted.concat(today.filter(title => !lifted.includes(title))), time);
    assert.equal(await stageLine(page), line);
    // The stage's first title is the first card of the top row, until the viewer moves.
    await page.waitForFunction(title => document.activeElement.closest(".lib-shelf")?.querySelector("h2").textContent.startsWith(title), lifted[0]);
    if (lifted[0] === "On now on your channels") {
      assert.match(await homeRail(page, "On now on your channels").locator(".lib-card").first().textContent(), /Channel 8|Station 8/);
    }
  }
});

test("Home by time of day costs no extra reads before first paint and keeps its order through in-place patches", async t => {
  const plain = await daypartHome(t, "2026-11-24T20:00:00", null);
  const arranged = await daypartHome(t, "2026-11-24T20:00:00", {"weekday.evening": [0, 0, 1, 7, 1]});
  // Arranging happens before any shelf exists: nothing more is read before the first card than
  // on today's Home, and every row's data still loads after it. (Background sync and repeat
  // reads depend on timing, so this compares what each Home reads before its first card.)
  const early = page => page.evaluate(() => Array.from(new Set(fixture.homeReads.filter(read => !read.firstCard && read.route !== "/v1/me/home")
    .map(read => read.route))).sort());
  assert.deepEqual(await early(arranged), await early(plain));
  const routes = await arranged.evaluate(() => fixture.homeReads.map(read => read.route));
  for (const route of ["/v1/live/channels", "/v1/media/now-next", "/v1/sports/events", "/v1/genres", "/v1/media/1:series:s/episodes"]) {
    assert.ok(routes.includes(route), route);
  }
  assert.deepEqual(await arranged.evaluate(() => Array.from(new Set(fixture.calls)).sort()), await plain.evaluate(() => Array.from(new Set(fixture.calls)).sort()));
  // Lower shelves stay lazy: the bottom shelf hasn't been woken to request its artwork.
  assert.equal(await arranged.locator(".lib-rails .lib-shelf:not([hidden])").last().evaluate(section => !!section.tvAwake), false);
  const before = await titlesOnHome(arranged);
  assert.equal(before[0], "For you");
  // Patching in place (a refreshed feed, a rebind) keeps the arranged order and every shelf once.
  const homeReads = () => arranged.evaluate(() => fixture.homeReads.filter(read => read.route === "/v1/me/home").length);
  const count = await homeReads();
  await arranged.evaluate(() => { fixture.binding.invalidateHome?.(); fixture.library.refresh(); });
  await arranged.waitForFunction(n => fixture.homeReads.filter(read => read.route === "/v1/me/home").length > n, count);
  await arranged.waitForTimeout(300);
  assert.deepEqual(await titlesOnHome(arranged), before);
  assert.equal(await arranged.locator(".lib-shelf h2").filter({hasText: /^For you/}).count(), 1);
});

test("a device-only Home lifts its own shelves: Continue watching and Movies on film evenings", async t => {
  const page = await launch(t, {time: new Date("2026-11-24T20:00:00")});
  await page.evaluate(() => {
    fixture.store.setProgress(fixture.movies[1], {position: 300, duration: 3600});
    fixture.store.daypartHabits = () => ({v: 1, c: {"weekday.evening": [0, 0, 1, 7, 1]}});
    fixture.library.open("home");
  });
  await page.locator('[data-lib-key^="home-series/"]').first().waitFor();
  assert.deepEqual(await titlesOnHome(page), ["Continue watching", "Movies", "Live TV", "Series"]);
  assert.equal(await stageLine(page), "Tuesday evening · You usually start a film around now");
  // One eyebrow line: the reason greets the first card; once the viewer moves, the line is day · kind.
  assert.equal(await page.locator(".lib-stage-head .lib-stage-kind").isVisible(), false);
  await page.evaluate(() => TVFocus.move([0, 1]));
  await page.waitForFunction(() => document.activeElement.dataset.libKey?.startsWith("home-movie/"));
  await page.waitForFunction(() => document.querySelector(".lib-stage-daypart").textContent === "Tuesday evening");
  assert.equal(await page.locator(".lib-stage-head").textContent(), "Tuesday eveningMovies");
  assert.equal(await page.locator(".lib-stage-head .lib-stage-kind").isVisible(), true);
  await page.evaluate(() => { delete fixture.store.daypartHabits; fixture.library.open("home"); });
  await page.locator('[data-lib-key^="home-series/"]').first().waitFor();
  assert.deepEqual(await titlesOnHome(page), ["Continue watching", "Live TV", "Movies", "Series"]);
  assert.equal(await page.locator(".lib-stage-daypart").count(), 0);
});

test("Sports shows each list as it arrives, paints cached rows on return and offers a timeout retry", async t => {
  const page = await profilePage(t, true);
  await page.evaluate(() => {
    const pending = fixture.sportReads = [];
    fixture.directoryReply = path => {
      if (path === "/v1/sports/events" || path.startsWith("/v1/football/fixtures?")) {
        return new Promise((resolve, reject) => pending.push({path, resolve, reject}));
      }
    };
    fixture.library.open("sports");
  });
  const row = page.getByRole("button", {name:/Cup final/});
  await page.getByText("Loading sports…").waitFor();
  assert.equal(await page.evaluate(() => fixture.sportReads.length), 2);
  await page.evaluate(() => fixture.sportReads[0].resolve({items:[
    {id:"cup", title:"Cup final", start_at:new Date().toISOString(), status:"LIVE"}
  ]}));
  await row.waitFor();
  await page.evaluate(() => fixture.sportReads[1].reject(Object.assign(new Error(), {status:504})));
  await page.getByText("The sports schedule request timed out.").waitFor();
  await page.getByRole("button", {name:"Try again"}).click();
  await page.evaluate(() => {
    fixture.sportReads[2].resolve({items:[{id:"cup", title:"Cup final", start_at:new Date().toISOString(), status:"LIVE"}]});
    fixture.sportReads[3].resolve({items:[]});
  });
  await page.getByText("Updating sports…").waitFor({state:"hidden"});
  // Re-enter after the freshness interval and hold both responses.
  await page.clock.install();
  await page.clock.fastForward(31000);
  await page.evaluate(() => {
    fixture.library.open("search");
    fixture.library.open("sports");
  });
  await row.waitFor();
  await page.getByText("Updating sports…").waitFor();
  assert.equal(await page.evaluate(() => fixture.sportReads.length), 6);
  assert.equal(await page.evaluate(() => fixture.plays.length), 0);
  await page.evaluate(() => {
    fixture.library.open("search");
    fixture.sportReads.slice(-2).forEach(request => request.resolve({items:[]}));
  });
  await page.getByRole("heading", {name:"Search", exact:true}).waitFor();
  assert.equal(await row.count(), 0);
});

// ---- One card per work (editions.js). Catalog rows carry presentation.canonical_title,
// the year and external IDs; copies of one work collapse into one card on signed-in lists.
async function editionsPage(t, defer = false) {
  const page = await profilePage(t, defer);
  await page.evaluate(() => {
    window.catalogRow = (kind, id, name, extra = {}) => ({id: "1:" + kind + ":" + id, remote_id: id, provider_id: 1,
      type: kind.toUpperCase(), name, active: true, ...extra});
    window.copyOf = (kind, id, name, title, year, extra = {}) => catalogRow(kind, id, name,
      {presentation: {canonical_title: title, year}, external_ids: {tmdb: "4607"}, ...extra});
    window.speakArabic = () => { window.TVPlatform = {menuValue: (_, name) => name === "PRIMARY_AUDIO_LANGUAGE_KEY" ? "ar_SA" : null}; };
  });
  return page;
}
const shelfNamed = (page, name) => page.locator(".lib-shelf").filter({has: page.getByRole("heading", {name})});
const cardsOf = locator => locator.locator(".lib-card").evaluateAll(nodes => nodes.map(node =>
  [node.dataset.libKey, node.querySelector(".lib-card-versions")?.textContent || ""]));

// ux-av A24 (catalog handoff): a measured audio list that is empty or unlabelled is no evidence;
// only a copy nobody measured falls back to its provider prefix.
test("an AR- copy counts as Arabic only when a player measured Arabic audio, never from its prefix", async t => {
  const page = await editionsPage(t);
  await page.evaluate(() => {
    speakArabic();
    const lost = (id, prefix, extra) => copyOf("series", id, prefix + " - Lost", "Lost", 2004, extra);
    const und = {video_metadata: {audio_tracks: [{language: "und", default: true}], observed_at: "2026-11-01T10:00:00Z", source: "client"}};
    fixture.directoryReply = path => {
      const q = new URL(path, "https://catalog.example").searchParams;
      if (!path.startsWith("/v1/media?") || !q.has("q")) return undefined;
      if (q.get("q") === "lost" && q.get("type") === "SERIES") return {items: [lost("l-gr", "GR"), lost("l-ar", "AR", und)]};
      if (q.get("q") === "lost two" && q.get("type") === "SERIES") return {items: [lost("m-gr", "GR"), lost("m-ar", "AR")]};
      if (q.get("q") === "lost three" && q.get("type") === "SERIES") return {items: [lost("n-gr", "GR"),
        lost("n-ar", "AR", {video_metadata: {audio_tracks: [{language: "ara"}], observed_at: "2026-11-01T10:00:00Z", source: "client"}})]};
      return {items: []};
    };
    fixture.library.open("search");
  });
  const query = page.getByRole("searchbox");
  const series = shelfNamed(page, /^Series/);
  await query.fill("lost");
  await series.locator(".lib-card").first().waitFor();
  assert.deepEqual(await cardsOf(series), [["results-series/series:l-gr", "2 versions"]], "measured und: no Arabic evidence, the list's order");
  await query.fill("lost two");
  await series.locator('[data-lib-key="results-series/series:m-gr"]').waitFor();
  assert.deepEqual(await cardsOf(series), [["results-series/series:m-gr", "2 versions"]], "unmeasured: a prefix claims nothing");
  await query.fill("lost three");
  await series.locator('[data-lib-key="results-series/series:n-ar"]').waitFor();
  assert.deepEqual(await cardsOf(series), [["results-series/series:n-ar", "2 versions"]], "measured Arabic audio leads for an Arabic TV");
});

test("signed-in search shows one card per work with its count, counts works, and plays and attributes the copy it shows", async t => {
  const page = await editionsPage(t);
  await page.evaluate(() => {
    speakArabic();
    const arabicAudio = {video_metadata: {audio_tracks: [{language: "ara"}], observed_at: "2026-11-01T10:00:00Z", source: "client"}};
    const lost = (id, prefix) => copyOf("series", id, prefix + " - Lost" + (prefix === "EN" || prefix === "DE" ? " (US)" : ""), "Lost", 2004,
      prefix === "AR" ? arabicAudio : {});
    const harbor = (id, prefix, extra) => copyOf("movie", id, prefix + " - Harbor", "Harbor", 2019, {category_remote_id: "77", ...extra});
    fixture.directoryReply = path => {
      const q = new URL(path, "https://catalog.example").searchParams;
      if (!path.startsWith("/v1/media?") || !q.has("q")) return undefined;
      if (q.get("q") === "lost" && q.get("type") === "SERIES") return {items: [lost("l-gr", "GR"), lost("l-en", "EN"), lost("l-de", "DE"), lost("l-ar", "AR"),
        copyOf("series", "girl", "EN - Lost Girl", "Lost Girl", 2010, {external_ids: {}})]};
      if (q.get("q") === "harbor film" && q.get("type") === "MOVIE") return {items: [harbor("h-ar", "AR"),
        harbor("h-en", "EN", {video_metadata: {width: 1920, height: 1080, observed_at: "2026-11-01T10:00:00Z", source: "client"}}), harbor("h-de", "DE")]};
      return {items: []};
    };
    fixture.library.open("search");
  });
  const query = page.getByRole("searchbox");
  await query.fill("lost");
  const series = shelfNamed(page, /^Series/);
  await series.locator(".lib-card").first().waitFor();
  // Four language copies of Lost are one work; the one measured in Arabic leads for an Arabic TV.
  assert.equal(await series.locator("h2").textContent(), "Series · 2");
  assert.deepEqual(await cardsOf(series), [["results-series/series:l-ar", "4 versions"], ["results-series/series:girl", ""]]);
  // A measured 1080p copy beats the viewer's language; Play plays it and search credits it.
  await query.fill("harbor film");
  const movies = shelfNamed(page, /^Movies/);
  await movies.locator('[data-lib-key^="results-movie/"]').first().waitFor();
  assert.equal(await movies.locator("h2").textContent(), "Movies · 1");
  assert.deepEqual(await cardsOf(movies), [["results-movie/movie:h-en", "3 versions"]]);
  await control(page, "results-movie/movie:h-en").evaluate(node => node.tvPlay());
  assert.equal(await page.evaluate(() => fixture.plays.at(-1).item.id), "h-en");
  await page.evaluate(() => fixture.activity.flush());
  assert.deepEqual(await page.evaluate(() => fixture.events.filter(e => e.event_type === "search_selection").map(e => e.media_id)), ["1:movie:h-en"]);
  // The copy watched last leads over a better picture.
  await page.evaluate(() => fixture.profileStore.setProgress({kind: "movie", id: "h-de", catalogId: "1:movie:h-de"}, {position: 300, duration: 3600, playedAt: Date.now()}));
  await query.fill("");
  await query.fill("harbor film");
  await control(page, "results-movie/movie:h-de").waitFor();
  assert.deepEqual(await cardsOf(movies), [["results-movie/movie:h-de", "3 versions"]]);
  // OK opens Details for the shown copy.
  await control(page, "results-movie/movie:h-de").click();
  await page.locator('.lib-type-detail [data-lib-key="play"]').click();
  await page.waitForFunction(() => fixture.plays.at(-1).item.id === "h-de");
});

test("a paged All grid merges copies on later pages into the card already shown, losing and repeating nothing", async t => {
  const page = await editionsPage(t);
  await page.evaluate(() => {
    fixture.secondPage = new Promise(resolve => { fixture.releaseSecond = resolve; });
    const lost = (id, prefix) => copyOf("series", id, prefix + " - Lost", "Lost", 2004);
    fixture.directoryReply = path => {
      const q = new URL(path, "https://catalog.example").searchParams;
      if (!path.startsWith("/v1/media?") || q.has("q") || q.get("type") !== "SERIES") return undefined;
      if (!q.get("cursor")) return {items: [lost("l-en", "EN"), catalogRow("series", "harbor", "EN - Harbor", {presentation: {canonical_title: "Harbor"}}),
        lost("l-gr", "GR")], next_cursor: "p2"};
      return fixture.secondPage.then(() => ({items: [lost("l-de", "DE"), catalogRow("series", "other", "Other", {presentation: {canonical_title: "Other"}}),
        lost("l-ar", "AR")], next_cursor: ""}));
    };
    fixture.library.open("series");
  });
  await control(page, "category/@all").click();
  const shown = control(page, "browse/series:l-en");
  await shown.waitFor();
  assert.equal(await shown.locator(".lib-card-versions").textContent(), "2 versions");
  const node = await shown.elementHandle();
  await page.evaluate(() => fixture.releaseSecond());
  await control(page, "browse/series:other").waitFor();
  assert.equal(await node.evaluate(card => card.isConnected && card.querySelector(".lib-card-versions").textContent), "4 versions");
  assert.deepEqual(await page.locator(".lib-vgrid .lib-card").evaluateAll(nodes => nodes.map(card => card.dataset.libKey)),
    ["browse/series:l-en", "browse/series:harbor", "browse/series:other"]);
});

test("Discover's own rows show one card per work and expose only the copy they show", async t => {
  const page = await editionsPage(t, true);
  await page.evaluate(() => {
    speakArabic();
    const [first, second] = fixture.home.sections[0].items.filter(entry => entry.kind === "MOVIE");
    first.media.name = "EN - Account movie 0";
    second.media.name = "AR - Account movie 0";
    second.media.video_metadata = {audio_tracks: [{language: "ara"}], observed_at: "2026-11-01T10:00:00Z", source: "client"};
    first.media.presentation = second.media.presentation = {canonical_title: "Account movie 0", year: 2020};
    fixture.finish();
  });
  await control(page, "home-profile-PERSONALIZED/series:s").waitFor();
  await page.evaluate(async () => { await fixture.activity.flush(); fixture.events.length = 0; });
  await page.evaluate(() => fixture.library.open("movie"));
  const shown = control(page, "discover-PERSONALIZED/movie:1");
  await shown.waitFor();
  const rail = page.locator('[data-scroll-key="rail/discover-feed-PERSONALIZED"]');
  assert.deepEqual((await rail.locator(".lib-card").evaluateAll(nodes => nodes.map(card => card.dataset.libKey))).slice(0, 2),
    ["discover-PERSONALIZED/movie:1", "discover-PERSONALIZED/movie:2"]);
  assert.equal(await rail.locator('[data-lib-key="discover-PERSONALIZED/movie:0"]').count(), 0);
  assert.equal(await shown.locator(".lib-card-versions").textContent(), "2 versions");
  await shown.focus();
  await page.evaluate(() => fixture.activity.flush());
  const exposed = await page.evaluate(() => fixture.events.filter(e => e.event_type === "recommendation_exposure").map(e => e.media_id));
  assert.ok(exposed.includes("1:movie:1"));
  assert.ok(!exposed.includes("1:movie:0"));
});

test("More in reads the category from the catalog, groups its copies and leaves out this work's other copies", async t => {
  const page = await editionsPage(t);
  await page.evaluate(() => {
    const harbor = (id, prefix) => copyOf("movie", id, prefix + " - Harbor", "Harbor", 2019, {category_remote_id: "77"});
    const twin = (id, prefix) => copyOf("movie", id, prefix + " - Twin", "Twin", 2001, {category_remote_id: "77", external_ids: {tmdb: "77"}});
    const other = id => catalogRow("movie", id, "Other " + id, {category_remote_id: "77", presentation: {canonical_title: "Other " + id}});
    fixture.directoryReply = path => {
      const q = new URL(path, "https://catalog.example").searchParams;
      if (!path.startsWith("/v1/media?")) return undefined;
      if (q.get("q") === "harbor") return {items: q.get("type") === "MOVIE" ? [harbor("h-en", "EN")] : []};
      if (q.get("category_id") === "77") {
        fixture.categoryRead = Object.fromEntries(q);
        return {items: [harbor("h-en", "EN"), twin("t-en", "EN"), harbor("h-ar", "AR"), other("o1"), twin("t-ar", "AR"), other("o2")], next_cursor: ""};
      }
      return undefined;
    };
    fixture.library.open("search");
  });
  await page.getByRole("searchbox").fill("harbor");
  await control(page, "results-movie/movie:h-en").click();
  const related = page.locator(".lib-related .lib-card");
  await related.first().waitFor();
  assert.deepEqual(await page.locator(".lib-related").locator(".lib-card").evaluateAll(nodes => nodes.map(card =>
    [card.dataset.libKey, card.querySelector(".lib-card-versions")?.textContent || ""])),
    [["related/movie:t-en", "2 versions"], ["related/movie:o1", ""], ["related/movie:o2", ""]]);
  assert.deepEqual(await page.evaluate(() => [fixture.categoryRead.sort, fixture.categoryRead.limit]), ["provider_order", "48"]);
});

test("device-only lists stay one card per provider title", async t => {
  const page = await launch(t);
  await page.evaluate(() => {
    fixture.movies.push({kind: "movie", id: "twin-en", title: "EN - Twin Film", categoryId: "1", work: {key: "twin film"}},
      {kind: "movie", id: "twin-ar", title: "AR - Twin Film", categoryId: "1", work: {key: "twin film"}});
    fixture.library.open("search");
  });
  await page.getByRole("searchbox").fill("twin film");
  await control(page, "results-movie/movie:twin-ar").waitFor();
  assert.deepEqual(await page.locator('[data-lib-key^="results-movie/"]').evaluateAll(nodes => nodes.map(card => card.dataset.libKey)).then(keys => keys.sort()),
    ["results-movie/movie:twin-ar", "results-movie/movie:twin-en"]);
  assert.equal(await page.locator(".lib-card-versions").count(), 0);
});

test("Home View all opens the signed-in guide and batches only visible neighbours, with scoped full schedules and cached return", async t => {
  const page = await profilePage(t,false,homeRowsFixture);
  await page.addScriptTag({path:path.join(__dirname,"../app/guide-grid.js")});
  await page.addStyleTag({path:path.join(__dirname,"../app/guide-grid.css")});
  const more=page.getByRole("button",{name:"Guide Your channels, now and next"});
  await more.waitFor();
  await page.evaluate(()=>{
    const f=fixture, original=f.directoryReply, now=Date.now(), watch=[];
    const fav=Array.from({length:24},(_,i)=>({kind:"live",id:String(31+i),title:"Saved station "+(31+i)}));
    f.profileStore.numberedChannels=()=>fav.map((item,i)=>({item,number:i+1}));
    f.profileStore.favorites=()=>fav;
    f.directoryReply=(path,opt)=>{
      const url=new URL(path,"https://fixture.invalid"), route=decodeURIComponent(url.pathname);
      if (route.endsWith("/now-next") && opt.signal) f.guideBatches.push(url.searchParams.get("ids"));
      if (route.endsWith("/programs")) {
        const id=route.split("/")[3];
        watch.push({id,scope:opt.scope,provider:opt.providerId,limit:url.searchParams.get("limit"),signal:!!opt.signal});
        const p={media_id:id,title:"Schedule "+id,start_at:new Date(now-60000).toISOString(),end_at:new Date(now+3600000).toISOString(),description:"Scoped synopsis"};
        return {items:[{...p,media_id:"1:live:wrong",title:"Wrong channel"},p]};
      }
      return original(path,opt);
    };
    f.guideQueries=watch; f.guideBatches=[];
  });
  await more.click();
  await page.getByRole("heading",{name:"Schedule 1:live:31",exact:true}).waitFor();
  await page.waitForFunction(()=>fixture.guideQueries.length===8);
  const queries=await page.evaluate(()=>fixture.guideQueries);
  assert.deepEqual(queries.map(q=>q.id),Array.from({length:8},(_,i)=>"1:live:"+(31+i)));
  assert.ok(queries.every(q=>q.scope==="household/viewer" && q.provider==="managed-1" && q.limit==="500" && q.signal));
  assert.equal(await page.locator(".gg-synopsis").textContent(),"Scoped synopsis");
  assert.deepEqual(await page.evaluate(()=>fixture.guideBatches),
    [queries.map(q=>q.id).join(",")]);
  for (let n=0;n<7;n++) await page.evaluate(()=>fixture.library.guideKey("ArrowDown",{}));
  await page.getByRole("heading",{name:"Schedule 1:live:38",exact:true}).waitFor();
  await page.waitForFunction(()=>fixture.guideQueries.length===10);
  await page.evaluate(()=>fixture.library.back());
  await more.click();
  await page.getByRole("heading",{name:"Schedule 1:live:31",exact:true}).waitFor();
  assert.equal(await page.evaluate(()=>fixture.guideQueries.length),10);
  assert.equal(await page.evaluate(()=>fixture.calls.some(call=>call.startsWith("guide/"))),false);
});

// Guide polish (2.7.2 on the TV): raw provider names, sliver cells, and "No guide" on
// sports channels whose Home On now shelf had programmes.
async function polishedGuide(t) {
  const page = await profilePage(t);
  await page.addScriptTag({path:path.join(__dirname,"../app/guide-grid.js")});
  await page.addStyleTag({path:path.join(__dirname,"../app/guide-grid.css")});
  await page.evaluate(()=>{
    const f=fixture, now=Date.now(), min=60000, reads=[];
    const at=offset=>new Date(now+offset*min).toISOString();
    const live=(id,name)=>({id:"1:live:"+id, remote_id:id, type:"LIVE", provider_id:1, name, active:true});
    const fav=[["41","UK:: NATIONAL GEOGRAPHIC"],["42","F: BEIN SPORT TOD"],["43","NOW: QUIET SPORT"],["44","UK:: NATIONAL GEOGRAPHIC HD"]]
      .map(([id,title])=>({kind:"live",id,title}));
    f.profileStore.numberedChannels=()=>fav.map((item,i)=>({item,number:i+1}));
    f.profileStore.favorites=()=>fav;
    f.profileStore.refreshFavorites=async()=>fav;
    f.profileStore.recentChannels=()=>[];
    const reminders=[];
    f.profileStore.reminders=()=>reminders;
    f.profileStore.setReminder=(item,p,on)=>{ reminders.push({id:item.id,channel:item.title,title:p.title,on}); return true; };
    // The catalog's directory: one channel per group, its listed streams led by the copy a
    // lookup named (six at most), and its now/next from the copy that carries its guide.
    const groups=[
      {id:"lc_natgeo",name:"National Geographic",members:["41","45","46","47","48","49","44"]},
      {id:"lc_bein",name:"beIN",members:["42","77"],
        now:{media_id:"1:live:77",title:"Manchester City v Fulham",start_at:at(-20),end_at:at(70)}},
      {id:"lc_quiet",name:"Quiet Sport",members:["43"]}];
    const schedules={
      "1:live:41":[["Earlier show",-90,-27],["Air Crash Investigation",-27,33],["Air Crash Investigation",33,93]],
      "1:live:44":[["Wild Hawaii",-27,33]],
      "1:live:77":[["Pre-match",-60,-20],["Manchester City v Fulham",-20,70],["Match of the Day",70,170]]};
    f.directoryReply=(p,opt)=>{
      const url=new URL(p,"https://fixture.invalid"), route=decodeURIComponent(url.pathname);
      if (route==="/v1/live/channels") {
        reads.push({route,ids:url.searchParams.get("media_ids")});
        const seen=new Set(), items=[];
        for (const id of url.searchParams.get("media_ids").split(",")) {
          const group=groups.find(g=>g.members.includes(id.split(":")[2]));
          if (!group || seen.has(group.id)) continue;
          seen.add(group.id);
          const ids=[id.split(":")[2],...group.members.filter(m=>"1:live:"+m!==id)].slice(0,6);
          items.push({id:group.id,name:group.name,region:"UK",genre:"sport",stream_count:group.members.length,
            streams:ids.map(m=>live(m,"Copy "+m)),now:group.now||null,next:null});
        }
        return {items};
      }
      if (route==="/v1/media/now-next") { reads.push({route,ids:url.searchParams.get("ids")}); return {items:[]}; }
      if (route.endsWith("/programs")) {
        const id=route.split("/")[3];
        reads.push({route:"programs",id});
        return {items:(schedules[id]||[]).map(([title,start,end])=>({id:id+start,media_id:id,title,start_at:at(start),end_at:at(end),
          description:title+" synopsis",has_archive:true}))};
      }
    };
    f.guideReads=reads;
    f.library.openGuide();
  });
  await page.locator(".gg-grid:focus").waitFor();
  return page;
}

test("the signed-in guide names channels as Home's On now does, from the live directory", async t => {
  const page = await polishedGuide(t);
  const names = page.locator(".gg-channel strong");
  await page.waitForFunction(() => Array.from(document.querySelectorAll(".gg-channel strong"), n => n.textContent).join("|") ===
    "National Geographic|beIN|Quiet Sport|National Geographic");
  assert.equal(await names.count(), 4);
  await page.waitForFunction(() => document.querySelector(".gg-meta").textContent.startsWith("National Geographic  ·  "));
  assert.equal(await page.locator(".gg-head h2").textContent(), "Air Crash Investigation");
  // A second copy of a channel the first lookup already answered (and did not list) is
  // asked for on its own; nothing else is asked twice.
  const lookups = await page.evaluate(() => fixture.guideReads.filter(r => r.route === "/v1/live/channels").map(r => r.ids));
  assert.deepEqual(lookups, ["1:live:41,1:live:42,1:live:43,1:live:44", "1:live:44"]);
  // Channel options and the programme sheet use the same name.
  await page.evaluate(() => fixture.library.guideKey("ColorF2Yellow", {}));
  assert.equal(await page.locator(".gg-sheet h2").textContent(), "National Geographic");
  await page.evaluate(() => fixture.library.guideKey("Escape", {}));
  // A reminder set here carries the same name to its toast.
  await page.evaluate(() => {
    fixture.library.guideKey("ArrowRight", {});
    fixture.library.guideKey("Enter", {});
    document.dispatchEvent(new KeyboardEvent("keyup", {key: "Enter"})); // OK acts on release
  });
  await page.getByRole("button", {name: "Remind me", exact: true}).click();
  assert.deepEqual(await page.evaluate(() => fixture.profileStore.reminders().map(r => [r.id, r.channel, r.title, r.on])),
    [["41", "National Geographic", "Air Crash Investigation", true]]);
  // Reopening the guide names rows at once, without asking again.
  await page.evaluate(() => fixture.library.back());
  await page.evaluate(() => fixture.library.openGuide());
  await page.locator(".gg-grid:focus").waitFor();
  assert.equal(await names.first().textContent(), "National Geographic");
  assert.equal(await page.evaluate(() => fixture.guideReads.filter(r => r.route === "/v1/live/channels").length), 2);
});

test("a saved copy without a guide shows its channel's schedule; a channel without one says so quietly", async t => {
  const page = await polishedGuide(t);
  const row = n => page.locator(".gg-row").filter({has: page.locator(".gg-channel small", {hasText: new RegExp("^" + n + "$")})});
  await row(2).getByText("Match of the Day").waitFor();
  assert.equal(await row(2).locator(".gg-airing strong").textContent(), "Manchester City v Fulham");
  const programmes = await page.evaluate(() => fixture.guideReads.filter(r => r.route === "programs").map(r => r.id));
  assert.ok(programmes.includes("1:live:42") && programmes.includes("1:live:77"), programmes.join());
  assert.ok(!programmes.includes("1:live:45"), "only the copy that carries the channel's guide is read");
  // The channel with no data anywhere still says so, once its reads have answered.
  await page.waitForFunction(() => document.querySelectorAll(".gg-row")[2]?.textContent.includes("No programme information"));
  assert.deepEqual(await row(3).locator(".gg-cell strong").allTextContents(), ["No programme information"]);
  assert.equal(await row(3).locator(".gg-cell.gg-empty").count(), 1);
  await page.evaluate(() => fixture.library.guideKey("ArrowDown", {}));
  assert.equal(await page.locator(".gg-head h2").textContent(), "Manchester City v Fulham");
  assert.equal(await page.locator(".gg-synopsis").textContent(), "Manchester City v Fulham synopsis");
  // The source copy's archive is not this copy's: a past programme opens its sheet.
  await page.evaluate(() => fixture.library.guideKey("ArrowLeft", {}));
  assert.equal(await page.locator(".gg-head h2").textContent(), "Pre-match");
  await page.evaluate(() => {
    fixture.library.guideKey("Enter", {});
    document.dispatchEvent(new KeyboardEvent("keyup", {key: "Enter"}));
  });
  assert.equal(await page.locator(".gg-sheet h2").textContent(), "Pre-match");
  assert.equal(await page.evaluate(() => fixture.plays.length), 0);
});

test("guide cells too narrow to read show no text, and the header names them when selected", async t => {
  const page = await polishedGuide(t);
  const first = page.locator(".gg-row").first();
  await first.getByText("Air Crash Investigation").first().waitFor();
  const sliver = first.locator(".gg-cell").first();
  assert.match(await sliver.getAttribute("class"), /\bgg-sliver\b/);
  assert.equal(await sliver.textContent(), "");
  assert.match(await sliver.getAttribute("aria-label"), /^Earlier show, /);
  // Wider cells keep their text, and the header reads the sliver on focus.
  assert.equal(await first.locator(".gg-cell:not(.gg-sliver)").first().locator("strong").textContent(), "Air Crash Investigation");
  await page.evaluate(() => fixture.library.guideKey("ArrowLeft", {}));
  assert.equal(await page.locator(".gg-head h2").textContent(), "Earlier show");
  assert.match(await page.locator(".gg-meta").textContent(), /^National Geographic {2}· {2}\S/);
  assert.equal(await page.locator(".gg-grid").getAttribute("aria-activedescendant"), await sliver.getAttribute("id"));
});

test("a slow genre read still fills the column, and Series Discover leads with Continue watching from any device", async t => {
  const page = await profilePage(t, false, () => { fixture.genreDelay = 3600; });
  // Production /v1/genres has taken 3–13 s; the column must not settle for provider categories only.
  await page.evaluate(() => { fixture.library.open("movie"); });
  await page.locator('[data-lib-key="category/@discover"]').waitFor();
  assert.equal(await page.locator('[data-lib-key="category/@genre:comedy"]').count(), 0);
  await page.locator('[data-lib-key="category/@genre:comedy"]').waitFor({timeout: 8000});
  await page.locator('[data-lib-key="genre/comedy"]').waitFor({timeout: 8000});
  assert.deepEqual(await page.locator(".lib-category-label").allTextContents(), ["Genres", "From your provider"]);
  // The account's continuation (an episode watched elsewhere) opens Series Discover.
  await page.evaluate(() => { fixture.genreDelay = 0; fixture.library.open("series"); });
  await page.getByRole("heading", {name: "Continue watching"}).waitFor();
  const first = page.locator('.lib-discover .lib-shelf').first();
  assert.equal(await first.locator("h2").textContent(), "Continue watching");
  assert.ok(await first.locator('[data-lib-key^="continue/"]').count() >= 1);
});

test("advertised context links a real Details exit and reports a committed search without its text", async t => {
  const page = await profilePage(t,false,() => {
    fixture.home.viewing_context_version = 1;
    fixture.observations = [];
    fixture.directoryReply = (path, opt) => {
      if (path !== "/v1/me/viewing-context") return;
      if (opt.method === "GET") return {enabled:true,generation:1};
      fixture.observations.push(...opt.body.events); return {};
    };
  });
  await page.waitForFunction(() => fixture.activity.viewing.state().enabled);
  const film = page.getByRole("button",{name:/Account movie 0/}).first();
  await film.click();
  await page.locator(".lib-detail").waitFor();
  await page.evaluate(() => fixture.library.back());
  await page.evaluate(() => fixture.activity.viewing.flush());
  const details = await page.evaluate(() => fixture.observations.filter(e => e.event_type === "details_exit"));
  assert.equal(details.length,1); assert.equal(details[0].exit_kind,"back"); assert.equal(details[0].media_id,"1:movie:0");
  assert.match(details[0].interaction_event_id,/^[0-9a-f]{32}$/);
  await page.evaluate(() => fixture.library.open("search"));
  const query = page.locator('input[type="search"]');
  await query.fill("private fixture phrase");
  await query.press("Enter");
  await page.waitForFunction(() => ["empty","results","error"].includes(document.querySelector("#library").dataset.searchOutcome));
  await page.evaluate(() => fixture.library.open("home"));
  await page.evaluate(() => fixture.activity.viewing.flush());
  const searches = await page.evaluate(() => fixture.observations.filter(e => e.event_type === "search_outcome"));
  assert.equal(searches.length,1);
  assert.ok(["zero","no_open","error"].includes(searches[0].outcome));
  assert.ok(!JSON.stringify(searches[0]).includes("private fixture phrase"));
});

test("D-pad context ignores held and restored focus, times visible stage dwell and summarizes a skipped recommendation", async t => {
  const page = await browser.newPage();
  t.after(() => page.close());
  await page.clock.install({time:new Date("2026-01-01T00:00:00Z")});
  await page.setContent('<main><div class="lib-stage">Stage</div><div class="lib-track"><button>A</button><button>B</button><button>C</button></div></main>');
  await page.addScriptTag({path:path.join(__dirname,"../app/focus.js")});
  await page.addScriptTag({path:path.join(__dirname,"../app/viewing-context.js")});
  await page.evaluate(() => {
    const host = document.querySelector("main"), track = document.querySelector(".lib-track"), buttons = [...track.children];
    buttons.forEach((node,i) => {
      node.tvItem = {catalogId:"1:movie:"+i,recommendation:{item_id:"item_"+String(i).padStart(32,"0")}};
      node.tvContextSection = "home-profile-new_for_you";
    });
    window.captured = [];
    const viewing = {state:()=>({enabled:true}),visit:()=>({journey:"synthetic"}),
      record(type,surface,item,data,link) {captured.push({type,surface,id:item?.catalogId,data,rank:link.rank});return true;}};
    // Control the compositor's visibility callbacks and the clock independently.
    window.IntersectionObserver = class {
      constructor(fn) {
        const stage = document.querySelector(".lib-stage");
        window.renderObservation = (stageRatio = 1) => fn([stage,...buttons].map(target =>
          ({target,intersectionRatio:target === stage ? stageRatio : 1})));
      }
      observe(){} disconnect(){}
    };
    // Register navigation before the watcher, as the packaged shell does.
    TVFocus.row(track);
    document.addEventListener("keydown", e => {
      if (e.key === "ArrowRight") TVFocus.move([1,0]);
      if (e.key === "ArrowLeft") TVFocus.move([-1,0]);
    }, true);
    window.press = (key, repeat = false) => document.activeElement.dispatchEvent(
      new KeyboardEvent("keydown",{key,bubbles:true,repeat}));
    window.stopWatching = TVViewingContext.watchRails(host,viewing,()=>true,true);
    // A restore immediately after an unhandled arrow is still automatic focus.
    press("ArrowUp");
    buttons[0].focus();
    renderObservation();
  });
  await page.clock.fastForward(11000);
  await page.evaluate(() => {
    document.activeElement.blur();
    document.querySelector(".lib-track button").focus();
    press("ArrowRight",true);
    renderObservation();
  });
  await page.clock.fastForward(11000);
  await page.evaluate(() => { press("ArrowRight"); renderObservation(.49); });
  await page.clock.fastForward(11000);
  await page.evaluate(() => { press("ArrowLeft"); renderObservation(); });
  assert.deepEqual(await page.evaluate(() => captured), []);
  await page.clock.fastForward(3500);
  await page.evaluate(() => { press("ArrowRight"); document.activeElement.blur(); stopWatching(); });
  const events=await page.evaluate(()=>captured);
  assert.deepEqual(events.map(e=>e.type),["stage_dwell","rail_pass"]);
  assert.deepEqual(events[0],{type:"stage_dwell",surface:"home_stage",id:"1:movie:1",data:{dwell_bucket:"3_9s"},rank:1});
  assert.deepEqual(events[1].data,{visible_count:3,passed_count:1});
});

const savedShowsFixture = require("./fixtures/saved-shows.cjs");
test("Series opens on My Shows: a new episode first, the watched copy, one hold to save or remove, synced with the account", async t => {
  const page = await profilePage(t, false, savedShowsFixture);
  await page.evaluate(() => fixture.library.open("series"));
  const mine = page.locator(".lib-discover .lib-shelf").first();
  await mine.locator("h2", {hasText: "My Shows"}).waitFor();
  const order = () => mine.locator(".lib-card:not(.lib-card-more)").evaluateAll(nodes => nodes.map(node => node.tvItem.id));
  // Beacon (saved on its Arabic copy, watched on the English one) and Fresh have new episodes.
  await page.waitForFunction(() => document.querySelectorAll('.lib-discover .lib-shelf:first-child .lib-flags.is-episode').length === 2);
  assert.deepEqual(await order(), ["b-en", "f", "q", "s", "old"]);
  assert.equal(await mine.locator('[data-lib-key="discover-saved/series:b-en"] .lib-flag').textContent(), "New S1 E4");
  assert.equal(await mine.locator('[data-lib-key="discover-saved/series:f"] .lib-flag').textContent(), "New S1 E1");
  assert.equal(await mine.locator(".lib-saved").count(), 5);
  assert.equal(await page.locator(".lib-discover .lib-shelf").nth(1).locator("h2").textContent(), "Continue watching");
  // Bounded reads: none for Quiet or Old Show, whose listings predate their saves, and
  // progress only for the two episodes about to be called new.
  const reads = await page.evaluate(() => fixture.savedReads);
  assert.deepEqual(reads.filter(r => r.startsWith("episodes/")).sort(), ["episodes/b-en", "episodes/f", "episodes/s"]);
  assert.deepEqual(reads.filter(r => r.startsWith("progress/")).sort(), ["progress/1:episode:b-en4", "progress/1:episode:f1"]);
  // Playing Beacon's new episode here drops its flag as soon as the page is back, not at the next check.
  await page.evaluate(() => {
    fixture.profileStore.setProgress({kind: "episode", id: "b-en4", seriesId: "b-en", seriesTitle: "EN - Beacon", season: 1, number: 4},
      {position: 300, duration: 1800, playedAt: Date.now()});
    fixture.library.refresh();
  });
  await page.waitForFunction(() => !document.querySelector('[data-lib-key="discover-saved/series:b-en"] .lib-flags.is-episode'));
  assert.deepEqual(await order(), ["f", "b-en", "q", "s", "old"]);
  // Hold OK on Quiet removes it in place; focus stays in the rail.
  await mine.locator('[data-lib-key="discover-saved/series:q"]').focus();
  await page.evaluate(() => document.activeElement.tvHold());
  await page.waitForFunction(() => !document.querySelector('[data-lib-key="discover-saved/series:q"]'));
  assert.deepEqual(await order(), ["f", "b-en", "s", "old"]);
  assert.equal(await page.evaluate(() => document.activeElement.dataset.libKey), "discover-saved/series:s");
  assert.deepEqual(await page.evaluate(() => fixture.notices), ["Removed from Favorites"]);
  // Search ranks a copy of a saved work first, marked; hold OK saves another show.
  await page.evaluate(() => fixture.library.open("search"));
  await page.locator('input[type="search"]').fill("beacon");
  const results = page.locator('[data-scroll-key="rail/results-series"]');
  await results.locator(".lib-card").first().waitFor();
  assert.deepEqual(await results.locator(".lib-card").evaluateAll(nodes => nodes.map(n => [n.tvItem.id, !!n.querySelector(".lib-saved")])),
    [["b-gr", true], ["other", false]]);
  await results.locator('[data-lib-key="results-series/series:other"]').focus();
  await page.evaluate(() => document.activeElement.tvHold());
  await results.locator('[data-lib-key="results-series/series:other"] .lib-saved').waitFor();
  await page.evaluate(() => fixture.library.open("series"));
  await mine.locator('[data-lib-key="discover-saved/series:other"]').waitFor();
  assert.deepEqual((await order()).slice(0, 3), ["f", "other", "b-en"], "a new save follows the shows with new episodes");
  // The column lists every saved show; Discover's rail is its preview.
  await page.locator('[data-lib-key="category/@saved"]').click();
  await page.locator('.lib-browse-grid [data-lib-key="browse/series:other"]').waitFor();
  assert.equal(await page.locator(".lib-page-head").getAttribute("data-count"), "5 shows");
  const sync = await page.evaluate(async () => { await fixture.activity.flush(); return fixture.events.filter(e => e.installation_id && e.operation && !e.event_type); });
  assert.deepEqual(sync.map(e => [e.media_id, e.operation]), [["1:series:q", "REMOVE"], ["1:series:other", "UPSERT"]]);
});

test("a device-only Series tab lists My Shows in its column, and holding OK on a card saves or removes it", async t => {
  const page = await launch(t);
  await page.evaluate(() => fixture.library.open("series"));
  const mine = page.locator('[data-lib-key="category/@saved"]');
  assert.equal(await mine.textContent(), "My Shows");
  const card = page.locator('[data-lib-key="browse/series:s"]');
  await card.waitFor();
  assert.equal(await card.locator(".lib-saved").count(), 0);
  await card.evaluate(node => node.tvHold());
  await card.locator(".lib-saved").waitFor();
  assert.deepEqual(await page.evaluate(() => fixture.store.favorites().map(item => item.id)), ["s"]);
  await mine.click();
  const saved = page.locator('.lib-browse-grid [data-lib-key="browse/series:s"]');
  await saved.waitFor();
  assert.equal(await page.locator(".lib-page-head").getAttribute("data-count"), "1 show");
  await saved.focus();
  await saved.evaluate(node => node.tvHold());
  await page.getByText("Hold OK on a show to add it to My Shows.").waitFor();
  assert.deepEqual(await page.evaluate(() => fixture.store.favorites()), []);
  assert.equal(await page.evaluate(() => document.activeElement.dataset.libKey), "category/@saved");
  // Movies have the same column entry.
  await page.evaluate(() => fixture.library.open("movie"));
  assert.equal(await page.locator('[data-lib-key="category/@saved"]').textContent(), "My Movies");
  // On the Favorites page a hold removes the card and focus moves to its neighbour.
  await page.evaluate(() => {
    fixture.store.toggleFavorite(fixture.series);
    fixture.store.toggleFavorite(fixture.movies[0]);
    fixture.library.open("favorites");
  });
  const show = page.locator('[data-lib-key="favorites/series:s"]');
  await show.waitFor();
  await show.focus();
  await show.evaluate(node => node.tvHold());
  await page.waitForFunction(() => !document.querySelector('[data-lib-key="favorites/series:s"]'));
  assert.equal(await page.evaluate(() => document.activeElement.dataset.libKey), "favorites/movie:" + await page.evaluate(() => fixture.movies[0].id));
});

test("holding OK on a collapsed card removes the work saved on another copy instead of saving a second copy", async t => {
  // Two copies with no year: one card per work joins them, the strict favorite match alone can't.
  const copies = function () {
    const f = window.fixture, now = Date.now();
    const copy = (id, name) => ({id: "1:series:" + id, remote_id: id, provider_id: 1, type: "SERIES", name, active: true,
      presentation: {canonical_title: "Harbor Lights"}});
    f.accountFavorites = [{media_id: "1:series:hl-ar", event_at: new Date(now - 86400000).toISOString(), media: copy("hl-ar", "AR - Harbor Lights")}];
    const reply = f.directoryReply;
    f.directoryReply = path => {
      const url = new URL(path, "https://fixture.invalid");
      if (url.pathname === "/v1/media" && url.searchParams.get("type") === "SERIES" && !url.searchParams.get("q")) {
        // Two more works keep Recently added a full row (Discover hides one- and two-title rows, V36).
        const other = (id, name) => ({...copy(id, name), presentation: {canonical_title: name}});
        return {items: [copy("hl-en", "EN - Harbor Lights"), copy("hl-ar", "AR - Harbor Lights"),
          other("dw", "Deep Water"), other("ns", "North Star")], next_cursor: ""};
      }
      return reply(path);
    };
  };
  const page = await profilePage(t, false, "(" + savedShowsFixture + ")(); (" + copies + ")();");
  await page.evaluate(() => fixture.library.open("series"));
  const card = page.locator('[data-lib-key="discover-new/series:hl-en"]');
  await card.locator(".lib-saved").waitFor();
  assert.equal(await card.evaluate(node => node.querySelector(".lib-card-versions")?.textContent), "2 versions");
  await page.locator('[data-lib-key="discover-saved/series:hl-ar"]').waitFor();
  await card.focus();
  await card.evaluate(node => node.tvHold());
  await page.waitForFunction(() => !document.querySelector('[data-lib-key="discover-new/series:hl-en"] .lib-saved'));
  assert.deepEqual(await page.evaluate(() => fixture.notices), ["Removed from Favorites"]);
  assert.equal(await page.locator('[data-lib-key="discover-saved/series:hl-ar"]').count(), 0);
  const sync = await page.evaluate(async () => { await fixture.activity.flush(); return fixture.events.filter(e => e.installation_id && e.operation && !e.event_type); });
  assert.deepEqual(sync.map(e => [e.media_id, e.operation]), [["1:series:hl-ar", "REMOVE"]]);
  // And the next hold saves the card's own copy, once.
  await card.evaluate(node => node.tvHold());
  await card.locator(".lib-saved").waitFor();
  const again = await page.evaluate(async () => { await fixture.activity.flush(); return fixture.events.filter(e => e.installation_id && e.operation && !e.event_type); });
  assert.deepEqual(again.map(e => [e.media_id, e.operation]), [["1:series:hl-ar", "REMOVE"], ["1:series:hl-en", "UPSERT"]]);
});

test("a regional copy keeps its catalog work title from Home to Details, Continue, Search and its provider category", async t => {
  const page = await profilePage(t, false, () => {
    const f = fixture, entry = f.home.sections[0].items.find(e => e.kind === "MOVIE");
    const row = entry.media;
    Object.assign(row, {name:"IR - پل زمستانی", category_remote_id:"1", presentation:{display_title:"The Winter Bridge"}});
    f.home.sections[1].items = [{...entry, source_section_id:"CONTINUATION", continuation_type:"CONTINUE",
      progress:{media_id:row.id, media_type:row.type, position_ms:300000, duration_ms:1800000, played_at:new Date().toISOString()}}];
    f.provider.movie = async item => ({...item, title:"Vinterbron", plot:"Details arrived"});
    f.directoryReply = route => {
      const url = new URL(route,"https://catalog.example");
      if (url.pathname !== "/v1/media" || url.searchParams.get("type") !== "MOVIE") return;
      if (url.searchParams.has("q") || url.searchParams.get("category_id") === "1") return {items:[row]};
      if (url.searchParams.get("category_id") === "2") return {items:[]};
    };
  });
  const expected = "The Winter Bridge";
  const titleOf = (key) => control(page,key).locator(".lib-card-title");
  const home = page.locator('[data-lib-key^="home-profile-"][data-lib-key$="/movie:0"]').first();
  await home.focus();
  assert.equal(await home.locator(".lib-card-title").textContent(), expected);
  await page.waitForFunction(want => document.querySelector(".lib-stage-title")?.textContent === want, expected);
  await home.click();
  await page.getByText("Details arrived", {exact:true}).waitFor();
  assert.equal(await page.locator(".lib-page-head h1").textContent(), expected);
  await page.evaluate(() => fixture.library.open("continue"));
  assert.equal(await titleOf("continue/movie:0").textContent(), expected);
  await page.evaluate(() => fixture.library.open("search"));
  await page.getByRole("searchbox").fill(expected);
  assert.equal(await titleOf("results-movie/movie:0").textContent(), expected);
  await page.evaluate(() => fixture.library.open("movie"));
  await control(page,"category/1").click();
  assert.equal(await titleOf("browse/movie:0").textContent(), expected);
  // Successful empty catalog pages must not borrow named rows from another category.
  await control(page,"category/2").click();
  await page.getByText("No titles yet.", {exact:true}).waitFor();
  assert.equal(await page.locator(".lib-grid .lib-card").count(),0);
});

test("an Arabic series card asks the provider for its name once, also when its episodes agree on none (R5)", async t => {
  const page = await launch(t);
  await page.addScriptTag({path:path.join(__dirname,"../app/state.js")});
  await page.evaluate(() => {
    const f = fixture, rows = new Map();
    const storage = {get length(){return rows.size;},key:i => Array.from(rows.keys())[i],
      getItem:k => rows.get(k) || null,setItem:(k,v) => rows.set(k,v)};
    const names = TVState.library(storage,"source",() => {});
    Object.assign(f.store,{seriesName:names.seriesName, seriesNameKnown:names.seriesNameKnown,
      rememberSeriesName:names.rememberSeriesName, seriesAliases:names.seriesAliases});
    f.series.title = "AR - باب الدار";      // its episodes stay "Episode N": no English name to agree on
    f.library.open("series");
  });
  const card = page.locator('[data-lib-key="browse/series:s"]');
  const reads = () => page.evaluate(() => fixture.calls.filter(call => call === "series-detail/s").length);
  await card.focus();
  await page.waitForFunction(() => fixture.calls.includes("series-detail/s"));
  assert.equal(await page.evaluate(() => fixture.store.seriesNameKnown("s", "AR - باب الدار")), true);
  // Five films' details push the series out of the detail cache; resting on its card again reads nothing.
  for (let i = 1; i <= 5; i++) {
    await page.evaluate(i => fixture.library.showDetails(fixture.movies[i]), i);
    await page.waitForFunction(i => fixture.calls.includes("detail/" + i), i);
    await page.evaluate(() => fixture.library.back());
  }
  await card.waitFor();
  await page.locator('[data-lib-key="category/2"]').focus();
  await card.focus();
  await page.waitForTimeout(900);
  assert.equal(await reads(), 1);
  // Opening the series still reads it: Details needs its seasons.
  await card.click();
  await control(page,"play").waitFor();
  assert.equal(await reads(), 2);
});

test("a device series learns one name across its Home tile, stage, Details, queue, Continue and Search", async t => {
  const page = await launch(t);
  await page.addScriptTag({path:path.join(__dirname,"../app/state.js")});
  await page.evaluate(() => {
    const f = fixture, rows = new Map();
    const storage = {get length(){return rows.size;},key:i => Array.from(rows.keys())[i],
      getItem:k => rows.get(k) || null,setItem:(k,v) => rows.set(k,v)};
    const names = TVState.library(storage,"source",() => {});
    Object.assign(f.store,{seriesName:names.seriesName, rememberSeriesName:names.rememberSeriesName, seriesAliases:names.seriesAliases});
    f.series.title = "AR - باب الدار";
    for (const season of f.seasons) for (const ep of season.episodes) {
      ep.title = "The Gate - S0" + ep.season + "E0" + ep.number;
      ep.seriesTitle = f.series.title;
    }
    f.library.open("home");
  });
  const card = control(page,"home-series/series:s");
  await card.focus();
  await page.waitForFunction(() => document.querySelector(".lib-stage-title")?.textContent === "The Gate");
  assert.equal(await card.locator(".lib-card-title").textContent(),"The Gate");
  await card.click();
  await control(page,"play").waitFor();
  await page.waitForFunction(() => document.querySelector(".lib-page-head h1")?.textContent === "The Gate");
  assert.equal(await page.locator("dd").filter({hasText:/^باب الدار$/}).count(),1);
  assert.doesNotMatch(await control(page,"episode/20").textContent(),/The Gate|Episode 1/);
  await control(page,"play").click();
  const play = await page.evaluate(() => fixture.plays.at(-1));
  assert.equal(play.item.seriesTitle,"The Gate");
  assert.equal(play.options.nextItem.seriesTitle,"The Gate");
  assert.equal(await page.evaluate(() => TVLibrary.episodeName(fixture.plays[0].item, "The Gate")),"Episode 1");
  await page.evaluate(() => {
    fixture.store.setProgress(fixture.plays[0].item,{position:12,duration:100,completed:false});
    fixture.library.open("continue");
  });
  assert.equal(await control(page,"continue/episode:20").locator(".lib-card-title").textContent(),"The Gate");
  await page.evaluate(() => fixture.library.open("search"));
  for (const query of ["The Gate","باب الدار"]) {
    await page.getByRole("searchbox").fill(query);
    assert.equal(await control(page,"results-series/series:s").locator(".lib-card-title").textContent(),"The Gate");
  }
});

test("signed-in Home rows 2+ expose Options and New episodes More info via Hold OK, label hints honestly, and exit left from undo toast", async t => {
  const page = await profilePage(t, true);
  await page.evaluate(() => { fixture.finish(); });
  // CONTINUATION is row 1 so PERSONALIZED sits on row 2.
  const recCard = page.locator('[data-lib-key="home-profile-PERSONALIZED/series:s"]');
  await recCard.waitFor();
  await recCard.focus();
  await page.waitForFunction(() => document.querySelector(".lib-stage-options")?.textContent === "Options · Hold OK");
  assert.equal(await page.locator(".lib-stage-options").evaluate(node => node.tabIndex), -1);
  await recCard.evaluate(node => node.tvHold());
  const dialog = page.getByRole("dialog", {name: "Recommendation options"});
  await dialog.waitFor();
  assert.equal(await dialog.getByRole("button", {name: "Add to Favorites"}).count(), 1);
  await dialog.getByRole("button", {name: "Hide this recommendation"}).click();
  await recCard.waitFor({state: "detached"});
  assert.notEqual(await page.evaluate(() => document.activeElement.tagName), "BODY");
  const undo = page.locator(".lib-home-undo button");
  await undo.waitFor();
  const exited = await page.evaluate(() => {
    const sentinel = document.createElement("button");
    sentinel.id = "nav-sentinel";
    document.body.appendChild(sentinel);
    const prev = TVFocus.exitLeft;
    TVFocus.exitLeft = () => sentinel;
    try {
      document.querySelector(".lib-home-undo button").focus();
      TVFocus.move([-1, 0]);
      return document.activeElement === sentinel;
    } finally {
      TVFocus.exitLeft = prev;
      sentinel.remove();
    }
  });
  assert.equal(exited, true);

  const epPage = await profilePage(t, false, homeRowsFixture);
  await epPage.evaluate(() => {
    fixture.profileStore.setProgress(fixture.movies[0], {position: 120, duration: 1200, playedAt: Date.now()});
    fixture.library.open("home");
  });
  const epTile = epPage.locator('[data-lib-key="home-episodes/episode:s2"]');
  await epTile.waitFor();
  const headings = await epPage.locator(".lib-shelf:not([hidden]) h2").allTextContents();
  assert.ok(headings.indexOf("New episodes of your shows") >= 1, `expected New episodes on row 2+, got ${headings}`);
  await epTile.focus();
  await epPage.waitForFunction(() => document.querySelector(".lib-stage-options")?.textContent === "More info · Hold OK");
  assert.equal(await epTile.evaluate(node => typeof node.tvHold), "function");
  await epTile.evaluate(node => node.tvHold());
  await epPage.locator(".lib-type-detail").waitFor();
});
