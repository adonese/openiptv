const {test} = require("node:test");
const assert = require("node:assert/strict");
const O = require("../app/subtitle-online.js");
const A = require("../app/subtitle-align.js");
const S = require("../app/subtitles.js");

const flush = () => new Promise(resolve => setImmediate(resolve));
function clock() {
  let now = 0, id = 0;
  const timers = new Map();
  return {
    now: () => now,
    setTimeout: (fn, ms) => { timers.set(++id, {fn, at: now + ms}); return id; },
    clearTimeout: key => timers.delete(key),
    async advance(ms) {
      const end = now + ms;
      for (;;) {
        const due = [...timers.entries()].filter(([, t]) => t.at <= end).sort((a, b) => a[1].at - b[1].at)[0];
        if (!due) break;
        timers.delete(due[0]);
        now = due[1].at;
        due[1].fn();
        await flush(); await flush();
      }
      now = end;
    }
  };
}

const lines = Array.from({length: 120}, (_, i) => ({start: 10 + i * 4, end: 12 + i * 4, text: "Line " + i}));

test("translated lines arrive in batches near the playhead and saved lines come first", async () => {
  const c = clock(), sent = [];
  let position = 9, playing = true, shown = [];
  const feed = {
    translatedCues: async () => ({label: "", cues: [{start: 10, end: 12, text: "سطر 0", sourceText: "Line 0"}]}),
    translateCues: async request => { sent.push(request); return {label: "", cues: request.cues.map(cue => ({...cue, sourceText: cue.text, text: "AR " + cue.text}))}; }
  };
  const bridge = O.bridge({feed, mediaId: "1:episode:3", trackKey: "os:12|en|", sourceLanguage: "en", target: "ar", label: "English",
    cues: lines, context: {title: "Ozark"}, position: () => position, playing: () => playing,
    onLines: display => { shown = display; }, setTimeout: c.setTimeout, clearTimeout: c.clearTimeout, now: c.now});
  await bridge.start();
  assert.equal(shown[0].text, "سطر 0", "a line saved by any device shows at once");
  assert.equal(shown[1].text, "Line 1");
  await c.advance(10);
  assert.equal(sent.length, 1);
  assert.equal(sent[0].cues.length, 22, "only the next 90 s of dialogue");
  assert.equal(sent[0].cues[0].startMs, 14000);
  assert.deepEqual(sent[0].previous, ["Line 0"]);
  assert.equal(shown[1].text, "AR Line 1");
  assert.equal(shown[23].text, "Line 23");
  await c.advance(5000);
  assert.equal(sent.length, 1, "nothing more until the next untranslated line is 30 s away");
  position = 70;
  await c.advance(1000);
  assert.equal(sent.length, 1, "the next untranslated line (1:42) is still 32 s away");
  position = 75;
  await c.advance(1000);
  assert.equal(sent.length, 2);
  assert.equal(sent[1].cues[0].startMs, 102000);
  playing = false;
  position = 300;
  await c.advance(5000);
  assert.equal(sent.length, 2, "a paused player spends nothing");
  bridge.stop();
  playing = true;
  await c.advance(5000);
  assert.equal(sent.length, 2);
});

test("a failing batch backs off, and the daily limit pauses and is reported once", async () => {
  const c = clock(), errors = [];
  let calls = 0;
  const feed = {translatedCues: async () => { throw new Error("none"); },
    translateCues: async () => { calls++; const e = new Error("x"); e.code = calls === 1 ? "unavailable" : "limit"; throw e; }};
  const bridge = O.bridge({feed, mediaId: "m", trackKey: "k", sourceLanguage: "en", target: "ar", cues: lines,
    position: () => 9, playing: () => true, onLines: () => {}, onError: m => errors.push(m),
    setTimeout: c.setTimeout, clearTimeout: c.clearTimeout, now: c.now});
  await bridge.start();
  await c.advance(10);
  assert.equal(calls, 1);
  assert.deepEqual(errors, []);
  await c.advance(3500);
  assert.equal(calls, 2);
  assert.deepEqual(errors, ["Daily translation limit reached. Try again later."]);
  await c.advance(9 * 60000);
  assert.equal(calls, 2, "ten minutes' pause after the limit");
  bridge.stop();
});

test("stream sync locks onto the video's own lines in the worker", async () => {
  const fileCues = [];
  for (let t = 15000, i = 0; t < 30 * 60000; i++) {
    const d = 1200 + (i * 53) % 1900;
    fileCues.push({start: t / 1000, end: (t + d) / 1000, text: "Line " + i});
    t += d + 300 + (i * 811) % 1100 + (i % 6 === 5 ? 6000 + (i * 97) % 9000 : 0);
  }
  const shift = 3400;   // the video shows each line 3.4 s after the file's timestamp
  const statuses = [], aligned = [];
  const sync = O.streamSync({worker: A.worker({setTimeout}), fileKey: "os:1", cues: fileCues,
    onAlign: a => aligned.push(a), onStatus: s => statuses.push(s)});
  const visible = fileCues.filter(c => c.start * 1000 + shift >= 120000 && c.start * 1000 + shift <= 165000);
  const settle = () => new Promise(resolve => setTimeout(resolve, 2));
  for (const cue of visible) {
    sync.record(Math.round(cue.start * 1000) + shift, Math.round((cue.end - cue.start) * 1000), "سطر");
    sync.tick(cue.start * 1000 + shift);
    await settle(); await settle();
  }
  for (let i = 0; i < 50 && !aligned.length; i++) await settle();
  assert.ok(aligned.length >= 1, JSON.stringify(statuses));
  assert.ok(Math.abs(A.effectiveDelayAt(aligned[0], 150000) - shift) <= 220);
  assert.equal(statuses.at(-1), "synced");
  sync.stop();
});

test("this TV remembers series policies and prepared subtitles, bounded and per viewer", () => {
  const data = new Map(), storage = {getItem: k => data.get(k) ?? null, setItem: (k, v) => data.set(k, v)};
  const a = O.memory(storage, "acct-a"), b = O.memory(storage, "acct-b");
  a.rememberSeries("series:ozark", {language: "ar", translated: true}, 10);
  a.rememberSeries("bad id/with slash", {language: "ar"});
  a.rememberSeries("series:x", {language: "Arabic"});
  assert.deepEqual(O.memory(storage, "acct-a").seriesPolicy("series:ozark"), {language: "ar", translated: true, hearingImpaired: false, at: 10});
  assert.equal(b.seriesPolicy("series:ozark"), null);
  assert.equal(a.seriesPolicy("series:x"), null);
  for (let i = 0; i < 20; i++) a.rememberPrepared("1:episode:" + i, {kind: "file", fileId: 100 + i, language: "ar", policy: "p"}, i + 1);
  const reread = O.memory(storage, "acct-a");
  assert.equal(reread.prepared("1:episode:0"), null, "only the newest twelve");
  assert.equal(reread.prepared("1:episode:19").fileId, 119);
  a.rememberPrepared("1:episode:t", {kind: "translation", id: "f".repeat(32), language: "ar", sourceFileId: 7}, 50);
  assert.equal(O.memory(storage, "acct-a").prepared("1:episode:t").sourceFileId, 7);
  a.rememberPrepared("1:episode:bad", {kind: "translation", id: "nope", language: "ar"});
  assert.equal(O.memory(storage, "acct-a").prepared("1:episode:bad"), null);
  a.pause(1000);
  assert.equal(O.memory(storage, "acct-a").paused(999), true);
  assert.equal(O.memory(storage, "acct-a").paused(1001), false);
  const broken = O.memory({getItem() { throw new Error("x"); }, setItem() { throw new Error("full"); }}, "v");
  broken.rememberSeries("series:y", {language: "en"});
  assert.equal(broken.seriesPolicy("series:y").language, "en", "works for the session without storage");
});

function srt(cues) {
  const t = ms => new Date(ms).toISOString().slice(11, 23).replace(".", ",");
  return cues.map((c, i) => `${i + 1}\n${t(c.startMs)} --> ${t(c.endMs)}\n${c.text}\n`).join("\n");
}
function dialogue(seed, count, lastEndMs, shiftMs = 0) {
  const out = [];
  const gap = Math.floor((lastEndMs - 60000) / count);
  for (let i = 0; i < count; i++) {
    const start = 60000 + i * gap + ((i * seed * 7919) % Math.max(1, gap - 2500));
    out.push({startMs: start + shiftMs, endMs: start + shiftMs + 1800, text: "Line " + i});
  }
  out[out.length - 1].endMs = lastEndMs + shiftMs;
  return out;
}

test("the next episode gets a verified English file translated, or a matching Arabic file kept", async () => {
  const runtime = (59 * 60 + 22) * 1000;
  const identity = {type: "episode", title: "Ozark", season: 1, episode: 3, imdb_id: "tt5071412", runtime_ms: runtime};
  const item = (fileId, language, over = {}) => Object.assign({id: fileId + "", subtitle_id: "s" + fileId, file_id: fileId, language,
    parent_title: "Ozark", feature_type: "episode", season: 1, episode: 3, downloads: 100, release: "Ozark.S01E03.WEB",
    hearing_impaired: false, trusted: false, machine_translated: false, ai_translated: false, hash_match: false}, over);
  const english = srt(dialogue(3, 844, (58 * 60 + 8) * 1000));
  const wrongArabic = srt(dialogue(2, 790, (53 * 60 + 37) * 1000));
  const matchingArabic = srt(dialogue(3, 844, (58 * 60 + 8) * 1000, 800));
  const files = {1: srt(dialogue(5, 30, 20 * 60000)), 2: english, 3: wrongArabic, 4: matchingArabic};
  function feed(arabicFile) {
    const calls = [];
    return {calls,
      search: async (id, langs, o) => { calls.push(["search", langs[0], o.purpose]);
        const P = require("../app/subtitle-policy.js");
        const items = langs[0] === "en" ? [item(1, "en", {downloads: 9000}), item(2, "en")] : [item(arabicFile, "ar")];
        return {identity: P.parseIdentity(identity), results: P.parseResults(items)}; },
      file: async (id, fileId, lang, o) => { calls.push(["file", fileId, o.purpose]); return files[fileId]; },
      translate: async request => { calls.push(["translate", request.source.fileId, request.target]);
        return {id: "a".repeat(32), status: "running", targetLanguage: "ar", label: "Arabic · translated from English"}; },
      waitFor: async (id, o) => { o.onProgress({translatedBatches: 17, totalBatches: 17}); calls.push(["wait", id]);
        return {id, status: "complete", targetLanguage: "ar", label: "Arabic · translated from English"}; }};
  }
  const data = new Map(), storage = {getItem: k => data.get(k) ?? null, setItem: (k, v) => data.set(k, v)};
  const store = O.memory(storage, "acct");
  const translatedFeed = feed(3), progress = [];
  const translated = await O.prepareEpisode({feed: translatedFeed, subs: S, mediaId: "1:episode:3",
    plan: {sourceLanguage: "en", targetLanguage: "ar", acceptProviderFile: true}, policyKey: "ar|online", store,
    current: () => true, onProgress: p => progress.push(p.translatedBatches)});
  assert.equal(translated.ready.kind, "translation", "the only Arabic file is another episode's, so English is translated");
  assert.deepEqual(translatedFeed.calls.filter(c => c[0] === "file").map(c => c[1]), [1, 2, 3],
    "a forced-only English file is skipped for the full one");
  assert.ok(translatedFeed.calls.every(c => c[0] !== "search" && c[0] !== "file" || c[2] === "prepare"));
  assert.deepEqual(translatedFeed.calls.find(c => c[0] === "translate"), ["translate", 2, "ar"]);
  assert.deepEqual(progress, [17]);
  assert.equal(store.prepared("1:episode:3").id, "a".repeat(32));
  const again = await O.prepareEpisode({feed: feed(3), subs: S, mediaId: "1:episode:3", plan: {}, policyKey: "ar|online", store, current: () => true});
  assert.equal(again.reused, true);
  const nativeFeed = feed(4);
  const native = await O.prepareEpisode({feed: nativeFeed, subs: S, mediaId: "1:episode:4",
    plan: {sourceLanguage: "en", targetLanguage: "ar", acceptProviderFile: true}, policyKey: "ar|online", store, current: () => true});
  assert.equal(native.ready.kind, "file");
  assert.equal(native.ready.fileId, 4);
  assert.ok(!nativeFeed.calls.some(c => c[0] === "translate"));
  let live = true;
  const staleFeed = feed(4);
  const origin = staleFeed.search;
  staleFeed.search = async (...args) => { live = false; return origin(...args); };
  assert.deepEqual(await O.prepareEpisode({feed: staleFeed, subs: S, mediaId: "1:episode:5",
    plan: {sourceLanguage: "en", targetLanguage: "ar", acceptProviderFile: true}, policyKey: "k", store, current: () => live}), {skip: "stale"});
});
