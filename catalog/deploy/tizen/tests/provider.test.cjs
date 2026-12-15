"use strict";

const assert = require("node:assert/strict");
const http = require("node:http");
const {once} = require("node:events");
const test = require("node:test");
const TVProvider = require("../app/provider.js");

const config = {baseUrl: "https://provider.example/panel", username: "TV viewer", password: "p/a+b&c"};
const active = {
  user_info: {auth: "1", status: "Active", max_connections: "1", allowed_output_formats: ["ts", "m3u8"]},
  server_info: {timezone: "Europe/Amsterdam"}
};

function fixture(responses, options = config) {
  const calls = [];
  const client = TVProvider.create(options, async (url, init) => {
    const request = new URL(url);
    const action = request.searchParams.get("action") || "account";
    calls.push({request, init, action});
    assert.equal(request.origin, new URL(options.baseUrl).origin);
    assert.equal(request.pathname, "/panel/player_api.php");
    assert.equal(request.searchParams.get("username"), options.username);
    assert.equal(request.searchParams.get("password"), options.password);
    const result = responses[action];
    if (result instanceof Error) throw result;
    if (result instanceof Response) return result;
    assert.ok(action in responses, "unexpected fixture request for " + action);
    return Response.json(result);
  });
  return {client, calls};
}

test("accepts an Xtream endpoint or playlist with escaped credentials and a panel prefix", () => {
  assert.deepEqual(TVProvider.normalizeConfig({baseUrl: "http://tv.lan:8080/service/get.php?username=tv&password=p+a%2Fb&type=m3u_plus"}), {
    baseUrl: "http://tv.lan:8080/service", username: "tv", password: "p+a/b"
  });
  assert.deepEqual(TVProvider.normalizeConfig({baseUrl: config.baseUrl + "/player_api.php/?username=x&password=y", username: config.username, password: config.password}), config);
  for (const path of ["live/TV%20viewer/p%2Fa+b%26c/4.m3u8", "movie/TV%20viewer/p%2Fa+b%26c/4.mkv", "series/TV%20viewer/p%2Fa+b%26c/4.mp4", "timeshift/TV%20viewer/p%2Fa+b%26c/60/2026-11-05:23-00/4.ts"]) {
    assert.deepEqual(TVProvider.normalizeConfig({baseUrl: config.baseUrl + "/" + path}), config);
  }
  for (const baseUrl of ["javascript:alert(1)", "file:///var/provider", "wrong", "http://user:secret@tv.lan"]) {
    assert.throws(() => TVProvider.create({...config, baseUrl}), /address/);
  }
  assert.throws(() => TVProvider.create({baseUrl: config.baseUrl}), /username and password/);
});

test("validates the account, loads a category through HTTP and builds playback without probing a stream", async t => {
  const urls = [];
  const server = http.createServer((req, res) => {
    const url = new URL(req.url, "http://127.0.0.1");
    urls.push(url);
    if (url.pathname !== "/panel/player_api.php") {
      res.writeHead(404).end();
      return;
    }
    const body = {
      account: active,
      get_live_categories: [{category_id: 17, category_name: "News"}],
      get_live_streams: [{stream_id: 45, name: "News 24", category_id: ["2", "17"], stream_icon: "logos/news.png", tv_archive: 1, tv_archive_duration: "7"}]
    }[url.searchParams.get("action") || "account"];
    res.writeHead(200, {"Content-Type": "application/json"});
    res.end(JSON.stringify(body));
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  t.after(() => server.close());
  const baseUrl = "http://127.0.0.1:" + server.address().port + "/panel";
  const client = TVProvider.create({...config, baseUrl});
  assert.deepEqual(await client.validate(), {timezone: "Europe/Amsterdam", maxConnections: 1, expires: 0});
  assert.deepEqual(await client.categories("live"), [{id: "17", name: "News"}]);
  const [channel] = await client.list("live", "17");
  assert.deepEqual(channel.categoryIds, ["2", "17"]);
  assert.equal(channel.image, baseUrl + "/logos/news.png");
  assert.equal(channel.catchupDays, 7);
  assert.equal(client.streamUrl(channel), baseUrl + "/live/TV%20viewer/p%2Fa%2Bb%26c/45.m3u8");
  assert.equal(client.streamUrl(channel, null, "ts"), baseUrl + "/live/TV%20viewer/p%2Fa%2Bb%26c/45.ts");
  assert.equal(urls.length, 3);
  assert.equal(urls[2].searchParams.get("category_id"), "17");
  for (const url of urls) {
    assert.equal(url.searchParams.get("username"), config.username);
    assert.equal(url.searchParams.get("password"), config.password);
  }
});

test("accepts category wrappers, PHP collections, and panels that return all categories", async () => {
  const {client, calls} = fixture({
    get_vod_categories: {data: {2: {category_id: "6", category_name: "Drama"}}},
    get_vod_streams: {items: [
      {stream_id: 1, category_id: "wrong"},
      {stream_id: "001", category_id: 6, name: "Film", rating_5based: "4.5", duration: "1:02:03", stream_icon: "/poster.jpg", container_extension: "mkv"},
      {stream_id: "local", name: "A panel movie", direct_source: "https://cdn.example/video.mp4"},
      {id: {}, name: "No playable identity"}
    ]},
    get_vod_info: {movie_data: {container_extension: "mp4"}, info: {plot: "A story", director: "A Director", duration_secs: "7000", releasedate: "2024-09-25"}}
  });
  assert.deepEqual(await client.categories("movie"), [{id: "6", name: "Drama"}]);
  const [film, direct, ...other] = await client.list("movie", 6);
  assert.deepEqual(other, []);
  assert.equal(film.id, "001");
  assert.equal(film.duration, 3723000);
  assert.equal(film.rating, 9);
  assert.equal(film.image, "https://image.tmdb.org/t/p/w500/poster.jpg");
  assert.equal(direct.categoryId, "6");
  assert.equal(client.streamUrl(direct), "https://cdn.example/video.mp4");
  const details = await client.movie(film);
  assert.equal(details.title, "Film");
  assert.equal(details.plot, "A story");
  assert.equal(details.year, "2024");
  assert.equal(details.duration, 7000000);
  assert.equal(details.director, "A Director");
  assert.equal(details.image, film.image);
  assert.equal(client.streamUrl(details), config.baseUrl + "/movie/TV%20viewer/p%2Fa%2Bb%26c/001.mp4");
  assert.equal(calls[2].request.searchParams.get("vod_id"), "001");
  await client.list("movie");
  assert.ok(!calls[3].request.searchParams.has("category_id"));
});

test("hydrates specials, sparse seasons and individual episodes with independent media IDs", async () => {
  const series = {kind: "series", id: "show-1", title: "Show", image: ""};
  const {client} = fixture({
    get_series_info: {info: {name: "The show", genre: "Comedy", cover: "/show.jpg"}, episodes: {
      3: {4: {episode_id: "e/5", container_extension: "mkv", info: {duration_secs: "1200", plot: "Episode plot"}}},
      0: [{id: 99, season: "0", episode_num: "1", title: "Pilot"}],
      1: [{id: 11, season: 1, episode_num: 2, title: "Two"}, {id: 10, season: 1, episode_num: 1, title: "One"}]
    }}
  });
  assert.throws(() => client.streamUrl(series), /Choose/);
  const details = await client.series(series);
  assert.equal(details.item.genre, "Comedy");
  assert.deepEqual(details.seasons.map(s => s.number), [0, 1, 3]);
  assert.deepEqual(details.seasons[1].episodes.map(e => e.title), ["One", "Two"]);
  const ep = details.seasons[2].episodes[0];
  assert.equal(ep.seriesId, "show-1");
  assert.equal(details.item.title, "The show");
  assert.equal(ep.seriesTitle, series.title); // The continuation card keeps the listing it was opened from.
  assert.equal(ep.number, 5);
  assert.equal(ep.plot, "Episode plot");
  assert.equal(ep.duration, 1200000);
  assert.equal(ep.image, details.item.image);
  assert.equal(client.streamUrl(ep), config.baseUrl + "/series/TV%20viewer/p%2Fa%2Bb%26c/e%2F5.mkv");
  const flat = fixture({get_series_info: {episodes: [{id: 118, season: 2, episode: 3}]}});
  assert.equal((await flat.client.series(series)).seasons[0].number, 2);
  for (const episodes of [false, null, ""]) {
    const soon = fixture({get_series_info: {info: {name: "Soon"}, episodes}});
    assert.deepEqual((await soon.client.series(series)).seasons, []);
  }
  for (const payload of [{episodes: [null]}, {episodes: {1: [{id: {}}, {id: 1}]}}, {episodes: {1: [{id: 1}, {id: 1}]}}]) {
    await assert.rejects(fixture({get_series_info: payload}).client.series(series), /unreadable/);
  }
});

test("decodes the guide, corrects panel wall-clock epochs and validates archive playback per channel and time", async t => {
  t.mock.method(Date, "now", () => Date.parse("2026-11-05T22:35:00Z"));
  const channel = {id: "7", kind: "live", catchupDays: 2};
  const noon = Date.parse("2026-11-05T12:00:00Z") / 1000;
  const utf8 = s => Buffer.from(s).toString("base64");
  const {client, calls} = fixture({account: active, get_simple_data_table: {epg_listings: [
    {id: 3, title: "Tomorrow", start: "2026-11-06 00:00:00", end: "2026-11-06 01:00:00"},
    {id: 2, title: utf8("مساء الخير"), description: utf8("A programme"), start_timestamp: noon + 11 * 3600,
      stop_timestamp: noon + 12 * 3600, start: "2026-11-05 23:00:00", end: "2026-11-06 00:00:00"},
    {id: 1, title: "Live", start_timestamp: noon, stop_timestamp: noon + 3600},
    {id: 4, start_timestamp: noon, stop_timestamp: noon}
  ]}});
  const [past, current, future] = await client.guide(channel);
  assert.deepEqual(calls.map(c => c.action), ["account", "get_simple_data_table"]);
  assert.equal(past.title, "Live");
  assert.equal(current.title, "مساء الخير");
  assert.equal(current.description, "A programme");
  assert.equal(current.start, Date.parse("2026-11-05T22:00:00Z"));
  assert.equal(current.catchup, true);
  assert.equal(future.start, Date.parse("2026-11-05T23:00:00Z"));
  assert.equal(future.catchup, false);
  assert.equal(client.streamUrl(channel, current), config.baseUrl + "/timeshift/TV%20viewer/p%2Fa%2Bb%26c/60/2026-11-05:23-00/7.ts");
  assert.throws(() => client.streamUrl(channel, future), /archive/);
  assert.throws(() => client.streamUrl({...channel, id: "8"}, current), /archive/);
  assert.throws(() => client.streamUrl(channel, {...current, start: Date.now() - 3 * 86400000}), /archive/);
});

test("falls back to the short guide when history is unavailable and avoids guessing the archive timezone", async () => {
  const {client, calls} = fixture({
    account: {...active, server_info: {timezone: "No/Timezone"}},
    get_simple_data_table: new Response("", {status: 404}),
    get_short_epg: {epg_listings: [{title: "News", start_timestamp: Date.now() / 1000 - 100, stop_timestamp: Date.now() / 1000 + 100}]}
  });
  const channel = {kind: "live", id: "1", catchupDays: 1};
  const [programme] = await client.guide(channel);
  assert.equal(programme.catchup, false);
  assert.throws(() => client.streamUrl(channel, programme), /archive/);
  await client.guide({...channel, catchupDays: 0});
  assert.deepEqual(calls.map(c => c.action), ["account", "get_simple_data_table", "get_short_epg", "get_short_epg"]);
});

test("credentials and upstream text stay out of validation and network errors", async () => {
  for (const upstream of [
    {user_info: {auth: "0", message: "p/a+b&c in upstream diagnostic"}},
    {user_info: {auth: "1", status: "Expired", message: "p/a+b&c"}},
    {user_info: {auth: "1", status: "Active", exp_date: "1"}},
    new Response("p/a+b&c", {status: 403}),
    new Error("GET https://provider.example/?p/a+b&c"),
    new Response("not JSON p/a+b&c", {status: 200})
  ]) {
    const {client} = fixture({account: upstream});
    await assert.rejects(client.validate(), error => {
      assert.doesNotMatch(error.message, /TV viewer|p\/a|provider\.example|upstream diagnostic/);
      return true;
    });
  }
});

test("switching providers cancels outstanding metadata calls and prevents future playback", async () => {
  let pending;
  const client = TVProvider.create(config, (url, init) => new Promise((resolve, reject) => {
    pending = init.signal;
    pending.addEventListener("abort", () => reject(new Error(url)));
  }));
  const waiting = client.list("movie");
  client.close();
  assert.equal(pending.aborted, true);
  await assert.rejects(waiting, /closed/);
  await assert.rejects(client.categories("series"), /closed/);
  assert.throws(() => client.streamUrl({id: "1", kind: "movie"}), /closed/);
});

test("incrementally reads nested UTF-8 rows across chunk boundaries and rejects incomplete catalogs", async () => {
  function chunked(source) {
    const bytes = new TextEncoder().encode(source);
    return new Response(new ReadableStream({start(controller) {
      for (let i = 0; i < bytes.length; i += 3) controller.enqueue(bytes.slice(i, i + 3));
      controller.close();
    }}));
  }
  const name = 'مسلسل 😀 "quoted" ],[ \\';
  const output = "  \n" + JSON.stringify([{series_id: "a", name, category_id: [1, 2], metadata: {versions: [{v: "x,column"}]}}]);
  const counts = [];
  const client = TVProvider.create(config, async () => chunked(output));
  const [item] = await client.list("series", null, n => counts.push(n));
  assert.equal(item.title, name);
  assert.deepEqual(item.categoryIds, ["1", "2"]);
  assert.deepEqual(counts, [1]);
  for (const malformed of [output.slice(0, -1), output + "null", '[{"id":1},]', '[,{"id":1}]', '[{}{}]']) {
    await assert.rejects(TVProvider.create(config, async () => chunked(malformed)).list("series"), /unreadable/);
  }
  const rejected = TVProvider.create(config, async () => chunked('{"user_info":{"auth":0,"message":"do not show"}}'));
  await assert.rejects(rejected.list("series"), /rejected this login/);
});

test("continually arriving catalog chunks can outlive the initial network timeout", async t => {
  const realSet = globalThis.setTimeout, realClear = globalThis.clearTimeout;
  const pending = new Map();
  let clock = 0;
  t.mock.method(globalThis, "setTimeout", (fn, delay, ...args) => {
    if (delay < 10000) return realSet(fn, delay, ...args);
    const handle = {};
    pending.set(handle, {at: clock + delay, fire: fn});
    return handle;
  });
  t.mock.method(globalThis, "clearTimeout", handle => {
    if (!pending.delete(handle)) realClear(handle);
  });
  const chunks = ['[', '{"stream_id":1}', ',', '{"stream_id":2}', ']'];
  const client = TVProvider.create(config, async (url, init) => ({
    ok: true, body: {getReader: () => ({
      async read() {
        clock += 30000;
        for (const timer of pending.values()) if (timer.at <= clock) timer.fire();
        if (init.signal.aborted) throw new Error("aborted");
        return chunks.length ? {done: false, value: new TextEncoder().encode(chunks.shift())} : {done: true};
      },
      releaseLock() {}, cancel: async () => {}
    })}
  }));
  assert.deepEqual((await client.list("movie")).map(item => item.id), ["1", "2"]);
  assert.equal(clock, 180000);
  assert.equal(pending.size, 0);
});

test("batched Xtream arrays preserve nested rows and edition order at large cut points", async () => {
  const list = Array.from({length: 1800}, (_, i) => ({stream_id: "00" + i, category_ids: ["1", "2"],
    name: i + ' 中文 😀 } , { " ', extra: {nested: [{text: "},"}, {z: [1, 2]}]}}));
  const bytes = new TextEncoder().encode(JSON.stringify(list));
  for (const size of [8003, 65537, bytes.length]) {
    const client = TVProvider.create(config, async () => new Response(new ReadableStream({start(controller) {
      for (let i = 0; i < bytes.length; i += size) controller.enqueue(bytes.subarray(i, i + size));
      controller.close();
    }})));
    const rows = await client.list("movie", "2");
    assert.deepEqual(rows.map(row => [row.id, row.title]), list.map(row => [row.stream_id, row.name.trim()]));
  }
  const invalid = JSON.stringify(list).slice(0, -1) + ",]";
  await assert.rejects(TVProvider.create(config, async () => new Response(invalid)).list("movie"), /unreadable/);
});
