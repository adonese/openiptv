const {test} = require("node:test");
const assert = require("node:assert/strict");
const T = require("../app/media-tracks.js");
const {mkv, slowHorses} = require("./mkv-fixture.cjs");

const names = bytes => T.matroska(bytes).tracks.map(t => [t.index, t.type, T.trackName(t)]);

test("a Matroska header names every track the way a viewer reads it, flags included", () => {
  const parsed = T.matroska(mkv(slowHorses));
  assert.equal(parsed.format, "matroska");
  assert.deepEqual(names(mkv(slowHorses)), [
    [0, "video", "English"], [1, "audio", "English"], [2, "audio", "Spanish (Latin American)"],
    [3, "text", "English · Forced"], [4, "text", "English"], [5, "text", "English (SDH)"], [6, "text", "Arabic"],
    [7, "text", "Spanish (Latin American)"], [8, "text", "Chinese (Mandarin Simplified)"]]);
  const forced = parsed.tracks[3];
  assert.equal(forced.default, true);
  assert.equal(forced.forced, true);
  assert.equal(parsed.tracks[5].hearingImpaired, true);
  assert.equal(parsed.tracks[4].default, false);
  assert.equal(parsed.tracks[2].codec, "A_AC3");
});

test("Matroska defaults, BCP 47 tags, styled and picture tracks", () => {
  const parsed = T.matroska(mkv([
    {type: "video"}, {type: "text", language: null}, {type: "text", language: "und", bcp47: "pt-BR"},
    {type: "text", language: "ger", codec: "S_TEXT/ASS"}, {type: "text", language: "fre", codec: "S_HDMV/PGS"},
    {type: "text", language: "dut", codec: "S_VOBSUB"}, {type: "audio", language: "eng", name: "Director's commentary", commentary: true},
    {type: "text", language: "und", name: "Signs & Songs"}, {type: "text", language: "eng", name: "English [Forced]"}
  ])).tracks;
  // No Language element means English in Matroska (ffprobe agrees).
  assert.equal(T.trackName(parsed[1]), "English");
  assert.equal(T.trackName(parsed[2]), "Brazilian Portuguese");
  assert.equal(T.languageTag(parsed[3].language), "de");
  assert.deepEqual(parsed.slice(3, 6).map(t => T.unsupportedReason(t)), ["styled", "picture-based", "picture-based"]);
  assert.equal(T.unsupportedReason(parsed[1]), "");
  assert.equal(T.trackName(parsed[6]), "English (Director's commentary)");
  assert.equal(T.trackName(parsed[7]), "Signs & Songs", "a name only marks Forced with a clear marker");
  assert.equal(T.trackName(parsed[8]), "English · Forced");
  assert.equal(T.languageTag("chi"), "zh");
  assert.equal(T.languageTag("und"), "");
  assert.equal(T.languageTag("<script>"), "");
});

test("a header cut short asks for the bytes it needs; other files and unreachable tracks give nothing", () => {
  const whole = mkv(slowHorses);
  const partial = T.matroska(whole.subarray(0, 120));
  assert.ok(partial.need > 120 && partial.need <= whole.length, JSON.stringify(partial));
  assert.equal(T.matroska(whole.subarray(0, partial.need - 1)).need, partial.need);
  assert.ok(T.matroska(whole.subarray(0, partial.need)).tracks);
  assert.equal(T.matroska(Uint8Array.from([0, 0, 0, 24, 0x66, 0x74, 0x79, 0x70])), null);
  assert.equal(T.matroska(mkv(slowHorses, {clusterFirst: true})), null);
  assert.ok(T.matroska(mkv(slowHorses, {unknownSegment: false})).tracks);
});

test("AVPlay's list maps by its own index, then in order among the tracks it can list", () => {
  const file = T.matroska(mkv([{type: "video"}, {type: "audio", language: "eng"}, {type: "text", language: "eng", codec: "S_TEXT/ASS"},
    {type: "text", language: "eng", forced: true}, {type: "text", language: "ara"}])).tracks;
  // As on the QN85D: AVPlay keeps the file's numbering and leaves the ASS track out.
  const native = [{type: "AUDIO", index: 1}, {type: "TEXT", index: 3}, {type: "TEXT", index: 4}];
  const text = T.matchTracks(native, file, "TEXT");
  assert.deepEqual([...text].map(([i, t]) => [i, t.index]), [[3, 3], [4, 4]]);
  assert.deepEqual([...T.matchTracks(native, file, "AUDIO")].map(([i, t]) => [i, t.language]), [[1, "eng"]]);
  // A renumbered list of the same length falls back to order, skipping what AVPlay can't list.
  const renumbered = [{type: "TEXT", index: 0}, {type: "TEXT", index: 1}];
  assert.deepEqual([...T.matchTracks(renumbered, file.map(t => ({...t, index: t.index + 20})), "TEXT")].map(([i, t]) => [i, t.language]),
    [[0, "eng"], [1, "ara"]]);
  // Anything else is not guessed.
  assert.equal(T.matchTracks([{type: "TEXT", index: 0}], file.map(t => ({...t, index: t.index + 20})), "TEXT").size, 0);
  assert.equal(T.matchTracks([{type: "TEXT", index: 1}], file, "TEXT").size, 0);
  assert.equal(T.matchTracks([], file, "TEXT").size, 0);
});

test("track names are kept per title, bounded and dated", () => {
  const db = new Map();
  const storage = {getItem: k => db.get(k) ?? null, setItem: (k, v) => db.set(k, v)};
  let now = Date.UTC(2026, 10, 29);
  const memory = T.memory(storage, () => now);
  const tracks = T.matroska(mkv(slowHorses)).tracks;
  memory.set("episode:7", tracks);
  const back = memory.get("episode:7");
  assert.deepEqual(back.map(t => [t.index, t.type, T.trackName(t)]), names(mkv(slowHorses)).filter(([, type]) => type !== "video"));
  assert.equal(back.find(t => t.index === 3).default, true);
  for (let i = 0; i < 70; i++) memory.set("movie:" + i, tracks.slice(0, 2));
  assert.equal(JSON.parse(db.get("openiptv.tv.media-tracks.v1")).length, 60);
  assert.equal(memory.get("episode:7"), null);
  assert.ok(memory.get("movie:69"));
  now += 61 * 864e5;
  assert.equal(memory.get("movie:69"), null);
  db.set("openiptv.tv.media-tracks.v1", "{broken");
  assert.equal(memory.get("movie:69"), null);
  memory.set("movie:1", tracks);
  assert.ok(memory.get("movie:1"));
});

function streamed(bytes, {chunk = 1000, status = 206} = {}) {
  const calls = [];
  const fetch = async (url, init) => {
    const request = {url, init, read: 0, cancelled: false};
    calls.push(request);
    let at = 0;
    return {status, body: {getReader: () => ({
      async read() {
        if (init.signal?.aborted) throw Object.assign(new Error("aborted"), {name: "AbortError"});
        if (at >= bytes.length) return {done: true};
        const value = bytes.subarray(at, at + chunk);
        at += value.length;
        request.read = at;
        return {done: false, value};
      },
      cancel() { request.cancelled = true; return Promise.resolve(); }
    })}};
  };
  return {fetch, calls};
}

test("the header read stops as soon as the tracks are complete and closes the request", async () => {
  const header = mkv(slowHorses);
  const file = new Uint8Array(header.length + 500000);
  file.set(header);
  const {fetch, calls} = streamed(file);
  const result = await T.read("http://fixture.invalid/e3.mkv", {fetch});
  assert.equal(result.tracks.length, slowHorses.length);
  assert.equal(calls.length, 1);
  assert.equal(calls[0].init.headers.Range, "bytes=0-1048575");
  assert.ok(calls[0].read < header.length + 1000, "read " + calls[0].read);
  assert.equal(calls[0].cancelled, true);
  assert.equal(calls[0].init.signal.aborted, true);
  assert.equal(calls[0].init.credentials, "omit");
});

test("the header read gives up quietly: not Matroska, refused, too far in, too slow or cancelled", async () => {
  assert.equal(await T.read("http://fixture.invalid/a.mp4", streamed(Uint8Array.from([0, 0, 0, 24, 0x66, 0x74, 0x79, 0x70, 1, 2, 3, 4]))), null);
  assert.equal(await T.read("http://fixture.invalid/a.mkv", streamed(mkv(slowHorses), {status: 403})), null);
  assert.equal(await T.read("file:///etc/passwd", streamed(mkv(slowHorses))), null);
  assert.equal(await T.read("http://fixture.invalid/a.mkv", {fetch: async () => { throw new Error("offline"); }}), null);
  // Tracks beyond the byte budget are not chased.
  const late = mkv(slowHorses, {pad: 70000});
  assert.equal(await T.read("http://fixture.invalid/a.mkv", {...streamed(late), maxBytes: 64 << 10}), null);
  // A stalled body is abandoned at the deadline.
  let timer;
  const stalled = {fetch: async (url, init) => ({status: 206, body: {getReader: () => ({
    read: () => new Promise((_, fail) => init.signal.addEventListener("abort", () => fail(new Error("aborted")))),
    cancel: () => Promise.resolve()})}}), setTimeout: fn => { timer = fn; return 1; }, clearTimeout() {}};
  const pending = T.read("http://fixture.invalid/a.mkv", stalled);
  await new Promise(r => setImmediate(r));
  timer();
  assert.equal(await pending, null);
  // The caller can stop it (playback was asked for something else).
  const outer = new AbortController();
  const cancelled = T.read("http://fixture.invalid/a.mkv", {fetch: stalled.fetch, signal: outer.signal});
  await new Promise(r => setImmediate(r));
  outer.abort();
  assert.equal(await cancelled, null);
});

test("the catalog's probe of an episode reads like the file's own header", () => {
  const tracks = T.fromProbe([
    {index: 1, kind: "audio", codec: "eac3", language: "eng", default: true},
    {index: 10, kind: "subtitle", codec: "subrip", language: "eng", title: "Forced", default: true, forced: true},
    {index: 12, kind: "subtitle", codec: "subrip", language: "eng", title: "SDH", hearing_impaired: true},
    {index: 13, kind: "subtitle", codec: "ass", language: "ger"},
    {index: 14, kind: "subtitle", codec: "hdmv_pgs_subtitle", language: "fre"},
    {index: -1, kind: "subtitle"}, {index: 2, kind: "data"}, null]);
  assert.deepEqual(tracks.map(t => [t.index, t.type, T.trackName(t), T.unsupportedReason(t)]), [
    [1, "audio", "English", ""], [10, "text", "English · Forced", ""], [12, "text", "English (SDH)", ""],
    [13, "text", "German", "styled"], [14, "text", "French", "picture-based"]]);
  assert.equal(T.audioCodec(tracks[0].codec), "Dolby Digital Plus");
  assert.equal(tracks[0].codecLabel, "");
  assert.equal(T.fromProbe([{index: 1, kind: "audio", codec: "dts", codec_label: "DTS-HD Master Audio"}])[0].codecLabel, "DTS-HD Master Audio");
  assert.equal(T.fromProbe([{index: 1, kind: "audio", codec: "dts", codec_label: "<b>x</b>"}])[0].codecLabel, "", "only plain words");
  assert.equal(T.fromProbe([]), null);
  assert.equal(T.fromProbe(undefined), null);
});

test("forced comes from the flag or a clear marker, never from words a full track may carry", () => {
  const name = (n, extra = {}) => T.trackName({type: "text", language: "eng", name: n, ...extra});
  assert.equal(name("English [Forced]"), "English · Forced");
  assert.equal(name("Foreign Parts Only"), "English · Forced");
  assert.equal(name("", {forced: true}), "English · Forced");
  assert.equal(name("Foreign dialogue translated"), "English (Foreign translated)");
  assert.equal(name("Signs"), "English (Signs)");
});

test("the file's numbering is trusted only if what AVPlay leaves out is styled or picture subtitles", () => {
  const file = T.matroska(mkv([{type: "video"}, {type: "audio", language: "eng"}, {type: "text", language: "eng", codec: "S_TEXT/ASS"},
    {type: "text", language: "eng"}, {type: "text", language: "ara"}, {type: "text", language: "fre", codec: "S_HDMV/PGS"}])).tracks;
  // ASS (2) and PGS (5) left out: the numbering holds.
  assert.deepEqual([...T.matchTracks([{type: "TEXT", index: 3}, {type: "TEXT", index: 4}], file, "TEXT").keys()], [3, 4]);
  // A plain text track (4) left out: AVPlay's numbering isn't the file's, so nothing is named.
  assert.equal(T.matchTracks([{type: "TEXT", index: 3}], file, "TEXT").size, 0);
  // An MP4 probe whose subtitle sits after data streams AVPlay doesn't count.
  const mp4 = T.fromProbe([{index: 1, kind: "audio", language: "eng"}, {index: 3, kind: "subtitle", codec: "mov_text", language: "eng"},
    {index: 4, kind: "subtitle", codec: "mov_text", language: "spa"}]);
  assert.equal(T.matchTracks([{type: "TEXT", index: 2}], mp4, "TEXT").size, 0);
});

test("the read needs AbortController, stops at the deadline even if the body ignores the abort, and waits for the cancel", async () => {
  let fetched = 0;
  assert.equal(await T.read("http://fixture.invalid/a.mkv", {fetch: async () => { fetched++; }, AbortController: null}), null);
  assert.equal(fetched, 0);

  let fire, cancelled = 0, resolveCancel;
  const deaf = {status: 206, body: {getReader: () => ({read: () => new Promise(() => {}),
    cancel: () => { cancelled++; return new Promise(resolve => { resolveCancel = resolve; }); }})}};
  const timers = [];
  const options = {fetch: async () => deaf, setTimeout: (fn, ms) => { timers.push({fn, ms}); return timers.length; }, clearTimeout() {}};
  let settled = false;
  const pending = T.read("http://fixture.invalid/a.mkv", options).then(r => { settled = true; return r; });
  await new Promise(r => setImmediate(r));
  timers.find(t => t.ms === 2500).fn();
  await new Promise(r => setImmediate(r));
  assert.equal(cancelled, 1);
  assert.equal(settled, false, "resolves only once the cancel settles (or its short cap)");
  resolveCancel();
  assert.equal(await pending, null);

  // A cancel that never settles is waited for at most cancelWaitMs.
  const stuck = {status: 206, body: {getReader: () => ({read: () => new Promise(() => {}), cancel: () => new Promise(() => {})})}};
  const timers2 = [];
  const capped = T.read("http://fixture.invalid/a.mkv", {fetch: async () => stuck,
    setTimeout: (fn, ms) => { timers2.push({fn, ms}); return timers2.length; }, clearTimeout() {}});
  await new Promise(r => setImmediate(r));
  timers2.find(t => t.ms === 2500).fn();
  await new Promise(r => setImmediate(r));
  timers2.find(t => t.ms === 300).fn();
  assert.equal(await capped, null);

  // The session's signal stops it at once, before or during the read.
  const before = new AbortController();
  before.abort();
  assert.equal(await T.read("http://fixture.invalid/a.mkv", {fetch: async () => deaf, signal: before.signal}), null);
  const during = new AbortController();
  const reading = T.read("http://fixture.invalid/a.mkv", {fetch: async () => ({status: 206, body: {getReader: () => ({read: () => new Promise(() => {}),
    cancel: () => Promise.resolve()})}}), signal: during.signal});
  await new Promise(r => setImmediate(r));
  during.abort();
  assert.equal(await reading, null);
});

test("the title memory evicts the oldest past its size budget and forgets a title on request", () => {
  const db = new Map();
  const storage = {getItem: k => db.get(k) ?? null, setItem: (k, v) => db.set(k, v)};
  const memory = T.memory(storage, () => Date.UTC(2026, 10, 29));
  const big = Array.from({length: 128}, (_, i) => ({index: i, type: "text", language: "eng", name: "x".repeat(60), codec: "S_TEXT/UTF8"}));
  for (let i = 0; i < 60; i++) memory.set("movie:" + i, big);
  const stored = db.get("openiptv.tv.media-tracks.v1");
  assert.ok(stored.length <= 256 << 10, String(stored.length));
  assert.ok(memory.get("movie:59"), "the newest stays");
  assert.equal(memory.get("movie:0"), null, "the oldest went");
  memory.forget("movie:59");
  assert.equal(memory.get("movie:59"), null);
  assert.ok(memory.get("movie:58"));
});

// ------------------------------------------------------------------ audio defaults and memory

const row = (index, language, extra = {}) => ({index, language, selected: false, fileDefault: false, ...extra});

test("the original language plays over a household dub the file marks as default; dubs only when chosen", () => {
  assert.equal(T.AUDIO_DEFAULT, "original");
  // An English film on an IR copy: Persian dub first and default.
  const ir = [row(1, "fa", {selected: true, fileDefault: true}), row(2, "en", {channels: 6})];
  assert.equal(T.defaultAudio(ir, {tvLanguage: "fa"}).index, 2, "the original beats the TV's own audio language");
  assert.equal(T.originalAudioLanguage(ir), "en");
  // A Turkish series dubbed into Arabic: Turkish. Korean with Persian and English dubs: the file's first non-household track.
  assert.equal(T.defaultAudio([row(1, "ar", {selected: true}), row(2, "tr")]).index, 2);
  assert.equal(T.defaultAudio([row(1, "fa", {selected: true}), row(2, "ko"), row(3, "en")]).index, 2);
  // The catalog's original language decides when the file has it.
  assert.equal(T.defaultAudio([row(1, "fa", {selected: true}), row(2, "ko"), row(3, "en")], {original: "en"}).index, 3);
  // The file's own "original" flag decides next.
  assert.equal(T.defaultAudio([row(1, "en", {selected: true}), row(2, "es", {original: true})]).index, 2);
  // No dub beside it: nothing to infer; the TV's language, else the file's default (null keeps it).
  const slow = [row(1, "en", {selected: true}), row(2, "es")];
  assert.equal(T.defaultAudio(slow), null);
  assert.equal(T.defaultAudio(slow, {tvLanguage: "es"}).index, 2);
  assert.equal(T.defaultAudio([row(1, "ar", {selected: true}), row(2, "fa")]), null, "only dub languages: keep the file's");
  // Commentary and audio description are never chosen; an unlabelled track proves nothing.
  assert.equal(T.defaultAudio([row(1, "fa", {selected: true}), row(2, "en", {commentary: true}), row(3, "")]), null);
  assert.equal(T.defaultAudio([row(1, "fa", {selected: true}), row(2, "en", {description: true}), row(3, "en")]).index, 3);
  // Several tracks in the original language: the one playing, else the file's default.
  assert.equal(T.defaultAudio([row(1, "fa"), row(2, "en"), row(3, "en", {selected: true})]).index, 3);
  // Live: no "original"; the TV's language or nothing.
  assert.equal(T.defaultAudio(ir, {live: true}), null);
  assert.equal(T.defaultAudio(ir, {live: true, tvLanguage: "en"}).index, 2);
  // The one-line flip: household order Arabic → Persian → English (the TV's language first).
  assert.equal(T.defaultAudio(ir, {policy: "dub"}).index, 1);
  assert.equal(T.defaultAudio([row(1, "en", {selected: true}), row(2, "ar")], {policy: "dub"}).index, 2);
  assert.equal(T.defaultAudio([row(1, "en", {selected: true}), row(2, "ar")], {policy: "dub", tvLanguage: "en"}).index, 1);
});

test("a remembered audio pick follows its language and kind to another file, and a nameless pick only its track number", () => {
  const next = [row(1, "fa", {selected: true}), row(2, "en", {channels: 2}), row(3, "en", {channels: 6}), row(4, "en", {commentary: true})];
  assert.equal(T.chosenAudio(next, {language: "en", channels: 6, index: 9}).index, 3, "same language, same layout");
  assert.equal(T.chosenAudio(next, {language: "en", channels: 8, index: 9}).index, 2, "same language when the layout differs");
  assert.equal(T.chosenAudio(next, {language: "en-US", index: 4, commentary: true}).index, 4);
  assert.equal(T.chosenAudio(next, {language: "ar", index: 1}), null, "a language this file lacks falls back to the default");
  assert.equal(T.chosenAudio([row(1, "fa"), row(2, "")], {language: "", index: 2}).index, 2);
  assert.equal(T.chosenAudio([row(1, "fa"), row(3, "")], {language: "", index: 2}), null);
  assert.equal(T.chosenAudio(next, null), null);
});

test("audio picks are remembered per viewer and title, newest first, within budget, and survive bad storage", () => {
  const data = new Map();
  const storage = {getItem: k => data.has(k) ? data.get(k) : null, setItem: (k, v) => data.set(k, v)};
  const viewer = T.audioMemory(storage, "viewer-a"), other = T.audioMemory(storage, "viewer-b");
  viewer.set("series:s1", {language: "en", channels: 6, index: 2, picked: 1});
  viewer.set("live:c1", {language: "ar", index: 1, commentary: true});
  assert.deepEqual(viewer.get("series:s1"), {language: "en", channels: 6, index: 2, commentary: false, description: false});
  assert.equal(viewer.get("live:c1").commentary, true);
  assert.equal(other.get("series:s1"), null, "another viewer has their own");
  viewer.set("series:s1", {language: "fa", index: 1});
  assert.equal(viewer.get("series:s1").language, "fa");
  for (let i = 0; i < 230; i++) viewer.set("movie:" + i, {language: "en", index: 1});
  assert.equal(JSON.parse(data.get("openiptv.tv.audio-choices.v1"))["viewer-a"].length, 200);
  assert.equal(viewer.get("movie:0"), null, "the oldest go first");
  assert.equal(viewer.get("movie:229").language, "en");
  for (let i = 0; i < 20; i++) T.audioMemory(storage, "v" + i).set("movie:1", {language: "en"});
  assert.ok(Object.keys(JSON.parse(data.get("openiptv.tv.audio-choices.v1"))).length <= 16);
  data.set("openiptv.tv.audio-choices.v1", "{not json");
  assert.equal(viewer.get("series:s1"), null);
  const broken = T.audioMemory({getItem() { throw new Error("blocked"); }, setItem() { throw new Error("blocked"); }});
  broken.set("movie:1", {language: "en"});
  assert.equal(broken.get("movie:1"), null);
  assert.equal(T.audioMemory(undefined).get("movie:1"), null);
});
