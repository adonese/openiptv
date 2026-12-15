"use strict";

const assert = require("node:assert/strict");
const test = require("node:test");
const TVPlaylist = require("../app/playlist.js");

const url = "https://lists.example/library.php?key=fixture-only";
const base = "https://media.example/lists/main.m3u";

function fixture(body, type = "audio/x-mpegurl", finalUrl = base) {
  const calls = [];
  const client = TVPlaylist.create({url}, async (address, init) => {
    calls.push(address);
    assert.equal(address, url);
    assert.equal(init.credentials, "omit");
    const response = new Response(body, {headers: {"Content-Type": type}});
    Object.defineProperty(response, "url", {value: finalUrl});
    return response;
  });
  return {client, calls};
}

test("one catalog download backs categories, movies, channels and original direct URLs", async () => {
  const {client, calls} = fixture([
    "\uFEFF#EXTM3U",
    '#EXTINF:-1 tvg-name="Business, news" tvg-logo="../logos/news.png" group-title="News &amp; Talk",Fallback',
    "channels/news.m3u8?ticket=fixture",
    "#EXTINF:1800 type='movie' group-title=Kids,An episode, part 1",
    "https://cdn.example/play?id=150",
    "#EXTINF:-1,Example two",
    "#EXTGRP:Local",
    "/channel/2.ts",
    "#EXTINF:-1 group-title=Cinema,Movie at the cinema",
    "../vod/film.mkv"
  ].join("\r\n"));
  const [account, channels, categories] = await Promise.all([client.validate(), client.list("live"), client.categories("movie")]);
  assert.deepEqual(account, {timezone: "", maxConnections: 0});
  assert.deepEqual(calls, [url]);
  assert.deepEqual(categories, [{id: "Kids", name: "Kids"}, {id: "Cinema", name: "Cinema"}]);
  assert.deepEqual(await client.categories("live"), [{id: "News & Talk", name: "News & Talk"}, {id: "Local", name: "Local"}]);
  assert.equal(channels.length, 2);
  assert.equal(channels[0].title, "Business, news");
  assert.equal(channels[0].image, "https://media.example/logos/news.png");
  assert.equal(client.streamUrl(channels[0]), "https://media.example/lists/channels/news.m3u8?ticket=fixture");
  assert.equal(client.streamUrl(channels[1]), "https://media.example/channel/2.ts");
  const [movie] = await client.list("movie", "Kids");
  assert.equal(movie.title, "An episode, part 1");
  assert.equal(movie.duration, 1800000);
  assert.equal((await client.movie(movie)).id, movie.id);
  assert.equal(client.streamUrl(movie), "https://cdn.example/play?id=150");
  assert.deepEqual(await client.guide(channels[0]), []);
  assert.throws(() => client.streamUrl(channels[0], {start: 1}), /replay/);
  assert.deepEqual(calls, [url]);
});

test("a master, live media manifest or finished HLS VOD each becomes one item with the original manifest URL", async () => {
  for (const [kind, body, duration] of [
    ["live", '#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1600000\n720p.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=3000000\n1080p.m3u8', 0],
    ["live", "#EXTM3U\n#EXT-X-TARGETDURATION:7\n#EXT-X-MEDIA-SEQUENCE:12\n#EXTINF:6.5,\na.ts\n#EXTINF:6.5,\nb.ts", 0],
    ["movie", '#EXTM3U\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXT-X-TARGETDURATION:10\n#EXTINF:8.5,\na.ts\n#EXTINF:9.5,\nb.ts\n#EXT-X-ENDLIST', 18000]
  ]) {
    const {client, calls} = fixture(body, "application/vnd.apple.mpegurl");
    const entries = await client.list(kind);
    assert.equal(entries.length, 1);
    assert.equal(entries[0].extension, "m3u8");
    assert.equal(entries[0].duration, duration);
    assert.equal(client.streamUrl(entries[0]), url);
    assert.equal((await client.list(kind === "live" ? "movie" : "live")).length, 0);
    assert.deepEqual(calls, [url]);
  }
});

test("catalog playlists with an m3u8 extension stay catalogs, including plain lists and relative media URLs", async () => {
  const {client} = fixture("http://channel.example/stream.ts\n./film.mp4\n", "text/plain", "http://hub.example/catalog.m3u8");
  assert.equal((await client.list("live")).length, 1);
  const [film] = await client.list("movie");
  assert.equal(film.title, "film");
  assert.equal(client.streamUrl(film), "http://hub.example/film.mp4");
  const mislabeled = fixture("#EXTM3U\nhttps://cdn.example/a.ts", "text/html; charset=utf-8");
  assert.equal((await mislabeled.client.list("live")).length, 1);
});

test("groups M3U episode links by show and orders seasons and episodes", async () => {
  const {client} = fixture([
    "#EXTM3U",
    '#EXTINF:-1 type="series" group-title="Drama",Show S02E01',
    "../series/D.mp4",
    '#EXTINF:-1 type="series" group-title="Drama",Show S01E02 - Two',
    "../series/B.mp4",
    '#EXTINF:-1 type="series" group-title="Drama",Show S01E01 - One',
    "../series/A.mp4"
  ].join("\n"));
  const series = await client.list("series", "Drama");
  assert.equal(series.length, 1);
  assert.equal(series[0].title, "Show");
  const details = await client.series(series[0]);
  assert.deepEqual(details.seasons.map(s => s.number), [1, 2]);
  assert.deepEqual(details.seasons[0].episodes.map(e => e.number), [1, 2]);
  assert.equal(details.seasons[1].episodes[0].kind, "episode");
  assert.equal(details.seasons[1].episodes[0].seriesId, series[0].id);
  assert.equal(client.streamUrl(details.seasons[0].episodes[0]), "https://media.example/series/A.mp4");
  assert.throws(() => client.streamUrl(series[0]), /Choose/);
});

test("rejects non-playlist documents, unsupported transports and header-dependent entries", async () => {
  for (const [body, type, message] of [
    ["<html>Login first</html>", "text/html", /M3U/],
    ['{"error":"denied"}', "text/plain", /M3U/],
    ["provider error", "text/plain", /M3U/],
    ["#EXTM3U\n#empty", "audio/x-mpegurl", /no playable/],
    ["#EXTM3U\nudp://channel.example/stream", "audio/x-mpegurl", /unsupported/],
    ["#EXTM3U\n#EXTINF:-1,One\nhttps://channel.example/file|User-Agent=foo", "audio/x-mpegurl", /headers/],
    ["#EXTM3U\n#KODIPROP:inputstream.adaptive.license_key=fixture\nhttps://channel.example/drm", "audio/x-mpegurl", /DRM/]
  ]) {
    await assert.rejects(fixture(body, type).client.validate(), message);
  }
  for (const address of ["file:///var/foo", "https://tv.example/m.ts", "http://u:p@tv.example/list.m3u", "rtsp://tv.example/ch"]) {
    assert.throws(() => TVPlaylist.create({url: address}), /playlist|M3U/);
  }
});

test("discarding the provider aborts a pending playlist fetch without exposing its URL", async () => {
  let signal;
  const client = TVPlaylist.create({url}, (address, init) => new Promise((resolve, reject) => {
    signal = init.signal;
    signal.addEventListener("abort", () => reject(new Error(address)));
  }));
  const ready = client.validate();
  client.close();
  assert.equal(signal.aborted, true);
  await assert.rejects(ready, error => error.message.includes("closed") && !error.message.includes("fixture-only"));
  await assert.rejects(client.list("live"), /closed/);
});

test("streaming M3U matches the text reader across split Unicode, CRLF, metadata and a late HLS tag", async () => {
  for (const body of [
    '\uFEFF#EXTM3U\r\n#EXTINF:-1 tvg-name="Café 😀" group-title="أخبار",One\r\n../1.ts\r#EXTINF:-1,Film\n../film.mp4',
    "#EXTM3U\r\n#EXTINF:3.25,\r\n./a.ts\n#EXTINF:2,\n./b.ts\n#EXT-X-ENDLIST"
  ]) {
    const encoded = new TextEncoder().encode(body);
    const streamed = fixture(new ReadableStream({start(controller) {
      for (let i = 0; i < encoded.length; i += 2) controller.enqueue(encoded.subarray(i, i + 2));
      controller.close();
    }})).client;
    const text = TVPlaylist.create({url}, async () => ({ok: true, url: base, headers: new Headers(), text: async () => body}));
    for (const kind of ["live", "series", "movie"]) {
      assert.deepEqual(await streamed.list(kind), await text.list(kind));
      assert.deepEqual(await streamed.categories(kind), await text.categories(kind));
    }
  }
});

test("playlist parsing makes progress with the response still open", async () => {
  let finish, advanced;
  const progress = new Promise(resolve => { advanced = resolve; });
  const client = fixture(new ReadableStream({start(controller) {
    const prefix = "#EXTM3U\n" + Array.from({length: 1000}, (_, i) => "#EXTINF:-1,Channel " + i + "\n/" + i + ".ts\n").join("");
    controller.enqueue(new TextEncoder().encode(prefix));
    finish = () => controller.close();
  }})).client;
  const reading = client.list("live", null, n => advanced(n));
  assert.ok(await progress >= 799);
  finish();
  assert.equal((await reading).length, 1000);
});
