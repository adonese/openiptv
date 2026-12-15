"use strict";
const {test} = require("node:test");
const assert = require("node:assert/strict");
const F = require("../app/subtitle-feed.js");

const scope = "acct-test-viewer";
const movie = "1:movie:42";
const translationId = "0123456789abcdef0123456789abcdef";

// session.catalog as account.js exposes it: (path, {scope, method, body, responseType}).
// Failures carry the HTTP status, as account.js's fault() does.
function fixture(routes) {
  const calls = [];
  return {calls, async catalog(path, options) {
    calls.push({path, options});
    const handler = routes(path, options || {});
    const value = typeof handler === "function" ? handler() : handler;
    if (value && value.fail !== undefined) {
      const error = new Error("The account request failed (HTTP " + value.fail + ").");
      error.status = value.fail;
      throw error;
    }
    return value;
  }};
}
function http(status) { return {fail: status}; }

// Rows as account_subtitle_preferences.go and subtitle_translation_api.go write them.
const embeddedRow = {media_id: movie, selection: {kind: "EMBEDDED", embedded: {track_id: "3", language: "ar", label: "Arabic"}},
  delay_ms: 400, removed: false, changed_at: "2026-11-28T10:00:00Z", event_id: "e1", updated_at: "2026-11-28T10:00:01Z", revision: 3};
function resource(status, done, total, extra) {
  return Object.assign({id: translationId, status, source_language: "en", target_language: "ar", cue_count: 850,
    translated_batches: done, total_batches: total, label: "Arabic · translated from English",
    created_at: "2026-11-28T10:00:00Z", source_file_id: 2703888}, extra);
}

test("bind needs a session with catalog() and a viewer scope", () => {
  assert.equal(F.bind(null, scope), null);
  assert.equal(F.bind({}, scope), null);
  assert.equal(F.bind(fixture(() => ({})), ""), null);
  assert.equal(F.bind(fixture(() => ({})), scope).scope, scope);
});

test("reads one title's saved choice: encoded path, viewer scope, 404 and tombstones are no choice", async () => {
  const session = fixture(path => path.endsWith(encodeURIComponent(movie)) ? embeddedRow :
    path.endsWith("gone") ? Object.assign({}, embeddedRow, {removed: true}) : http(404));
  const feed = F.bind(session, scope, {providerId: "test-provider"});
  const value = await feed.preference(movie);
  assert.deepEqual(value, {mediaId: movie, delayMs: 400, changedAt: "2026-11-28T10:00:00Z", revision: 3,
    selection: {kind: "EMBEDDED", embedded: {track_id: "3", language: "ar", label: "Arabic"}}});
  assert.equal(session.calls[0].path, "/v1/me/subtitle-preferences/1%3Amovie%3A42");
  assert.deepEqual(session.calls[0].options, {scope, providerId: "test-provider"});
  assert.equal(await feed.preference("1:movie:gone"), null);
  assert.equal(await feed.preference("1:movie:none"), null);
  await assert.rejects(feed.preference("../etc"), e => e.code === "invalid");
  await assert.rejects(feed.preference(""), e => e.code === "invalid");
});

test("lists saved choices with a bounded limit and drops rows the server wouldn't accept back", async () => {
  const session = fixture(() => ({items: [embeddedRow,
    {media_id: "1:episode:7", selection: {kind: "OFF"}, delay_ms: 0, revision: 1},
    {media_id: "1:movie:9", selection: {kind: "OPEN_SUBTITLES", open_subtitles: {subtitle_id: "translation:" + translationId,
      file_id: 2703888, language: "ar", label: "Arabic · translated", format: "srt"}}, delay_ms: -250, revision: 2},
    {media_id: "1:movie:bad", selection: {kind: "SIDECAR"}, delay_ms: 0},
    {media_id: "1:movie:url", selection: {kind: "EMBEDDED", embedded: {track_id: "https://x.example/a.srt"}}, delay_ms: 0}]}));
  const feed = F.bind(session, scope);
  const rows = await feed.preferences(9999);
  assert.equal(session.calls[0].path, "/v1/me/subtitle-preferences?limit=500");
  assert.deepEqual(rows.map(r => r.mediaId), [movie, "1:episode:7", "1:movie:9"]);
  assert.equal(F.translationIdOf(rows[2].selection), translationId);
  assert.equal(F.translationIdOf(rows[0].selection), "");
  await feed.preferences();
  assert.equal(session.calls[1].path, "/v1/me/subtitle-preferences?limit=100");
});

test("saving sends exactly selection, delay_ms, changed_at and event_id; invalid choices never leave the TV", async () => {
  const session = fixture((path, options) => options.method === "PUT" ?
    {applied: true, preference: Object.assign({}, embeddedRow, {delay_ms: 600, revision: 4})} : {applied: true, preference: {}});
  const feed = F.bind(session, scope, {now: () => Date.parse("2026-11-28T12:00:00Z"), eventId: () => "event-7"});
  const saved = await feed.savePreference(movie, {kind: "embedded", embedded: {track_id: "3", language: "AR", label: " Arabic "}}, 600);
  assert.equal(saved.applied, true);
  assert.equal(saved.preference.delayMs, 600);
  const call = session.calls[0];
  assert.equal(call.options.method, "PUT");
  assert.deepEqual(Object.keys(call.options.body).sort(), ["changed_at", "delay_ms", "event_id", "selection"]);
  assert.deepEqual(call.options.body, {selection: {kind: "EMBEDDED", embedded: {track_id: "3", language: "ar", label: "Arabic"}},
    delay_ms: 600, changed_at: "2026-11-28T12:00:00.000Z", event_id: "event-7"});
  await feed.savePreference(movie, {kind: "OFF"});
  assert.deepEqual(session.calls[1].options.body.selection, {kind: "OFF"});
  for (const [selection, delay] of [
    [{kind: "OFF"}, 100],                                                  // OFF has no delay
    [{kind: "EMBEDDED", embedded: {}}, 0],                                 // needs a track id or language
    [{kind: "EMBEDDED", embedded: {track_id: "/sdcard/a.srt"}}, 0],        // no paths
    [{kind: "EMBEDDED", embedded: {track_id: "3"}, open_subtitles: {}}, 0],
    [{kind: "OPEN_SUBTITLES", open_subtitles: {subtitle_id: "1", file_id: 0, language: "ar", format: "srt"}}, 0],
    [{kind: "OPEN_SUBTITLES", open_subtitles: {subtitle_id: "1", file_id: 5, language: "ar", format: "srt"}}, 600001],
    [{kind: "OPEN_SUBTITLES", open_subtitles: {subtitle_id: "1", file_id: 5, language: "not a tag", format: "srt"}}, 0],
    [{kind: "EMBEDDED", embedded: {track_id: "3", mime_type: "text/vtt; charset=utf-8"}}, 0],
    [{kind: "SIDECAR"}, 0], [null, 0], [{kind: "OFF"}, 1.5]]) {
    await assert.rejects(feed.savePreference(movie, selection, delay), e => e.code === "invalid");
  }
  assert.equal(session.calls.length, 2);
  const removed = await feed.removePreference(movie);
  assert.equal(removed.applied, true);
  assert.equal(session.calls[2].options.method, "DELETE");
  assert.deepEqual(Object.keys(session.calls[2].options.body).sort(), ["changed_at", "event_id"]);
});

test("translations for a title: optional target normalised like the server (ara→ar, zh→zh-cn)", async () => {
  const session = fixture(() => ({items: [resource("complete", 17, 17, {completed_at: "2026-11-28T10:02:00Z"}),
    resource("running", 9, 17, {id: "f".repeat(32)}), {id: "../bad", status: "complete"}, resource("weird", 1, 1)]}));
  const feed = F.bind(session, scope);
  const list = await feed.translations(movie, "ARA");
  assert.equal(session.calls[0].path, "/v1/me/subtitle-translations?media_id=1%3Amovie%3A42&target_language=ar");
  assert.equal(list.length, 2);
  assert.deepEqual(list[0], {id: translationId, status: "complete", sourceLanguage: "en", targetLanguage: "ar", cueCount: 850,
    translatedBatches: 17, totalBatches: 17, progressKnown: true, progress: 1, label: "Arabic · translated from English",
    createdAt: "2026-11-28T10:00:00Z", completedAt: "2026-11-28T10:02:00Z", error: "", sourceFileId: 2703888});
  assert.ok(Math.abs(list[1].progress - 9 / 17) < 1e-9);
  assert.equal(list[1].progressKnown, true);
  // The catalog can't count batches yet (queued): no "0 of 3" (ux-av A23).
  assert.equal(F.normalizeTranslation({id: translationId, status: "running", progress_known: false, translated_batches: 0, total_batches: 3}).progressKnown, false);
  assert.equal(F.normalizeTranslation({id: translationId, status: "running", progress_known: true, translated_batches: 0, total_batches: 3}).progressKnown, true);
  await feed.translations(movie);
  assert.equal(session.calls[1].path, "/v1/me/subtitle-translations?media_id=1%3Amovie%3A42");
  await assert.rejects(feed.translations(movie, "klingon"), e => e.code === "unsupported");
  assert.equal(F.normalizeTarget("zh-TW"), "zh-cn");
  assert.equal(F.normalizeTarget("fa_IR"), "fa");
  assert.equal(F.normalizeTarget("eng"), "en");
  assert.equal(F.normalizeTarget("xx"), "");
});

test("downloads a finished translation as text through session.catalog's text mode", async () => {
  const srt = "1\n00:00:01,000 --> 00:00:02,000\nمرحبا\n\n";
  const session = fixture((path, options) => path.endsWith("/content") ? (options.responseType === "text" ? srt : http(500)) : http(404));
  const feed = F.bind(session, scope);
  assert.equal(await feed.content(translationId), srt);
  assert.equal(session.calls[0].path, "/v1/me/subtitle-translations/" + translationId + "/content");
  assert.equal(session.calls[0].options.responseType, "text");
  await assert.rejects(feed.content("not-an-id"), e => e.code === "invalid");
  const running = F.bind(fixture(() => http(409)), scope);
  await assert.rejects(running.content(translationId), e => e.code === "conflict" && e.status === 409);
});

test("starting a translation sends the request shape the service decodes, and checks limits first", async () => {
  const session = fixture(() => ({translation: resource("running", 0, 17)}));
  const feed = F.bind(session, scope);
  const started = await feed.translate({mediaId: "1:episode:9", target: "ar",
    source: {language: "EN", content: "1\n00:00:01,000 --> 00:00:02,000\nHi\n\n", subtitleId: "2629503:2703888", fileId: 2703888,
      label: "en · Ozark.S01E03"},
    context: {title: "Ozark", season: 1, episode: 3}});
  assert.equal(started.status, "running");
  const call = session.calls[0];
  assert.equal(call.path, "/v1/me/subtitle-translations");
  assert.equal(call.options.method, "POST");
  assert.deepEqual(call.options.body, {media_id: "1:episode:9", target_language: "ar",
    source: {language: "en", format: "srt", content: "1\n00:00:01,000 --> 00:00:02,000\nHi\n\n", subtitle_id: "2629503:2703888",
      file_id: 2703888, label: "en · Ozark.S01E03"},
    context: {title: "Ozark", season: 1, episode: 3}});
  await assert.rejects(feed.translate({mediaId: movie, target: "ar", source: {language: "ar-EG", content: "x"}}),
    e => e.code === "unsupported");                                   // already Arabic
  await assert.rejects(feed.translate({mediaId: movie, target: "tlh", source: {language: "en", content: "x"}}),
    e => e.code === "unsupported");
  await assert.rejects(feed.translate({mediaId: movie, target: "ar", source: {language: "en", content: "é".repeat(310 * 1024)}}),
    e => e.code === "too_large");                                     // 620 KB of UTF-8
  await assert.rejects(feed.translate({mediaId: movie, target: "ar", source: {language: "", content: "x"}}), e => e.code === "invalid");
  assert.equal(session.calls.length, 1);
});

test("translation errors carry codes the UI can explain (daily limit, unavailable, network)", async () => {
  for (const [status, code] of [[429, "limit"], [503, "unavailable"], [504, "timeout"], [413, "too_large"], [422, "unsupported"],
      [0, "network"], [401, "signed_out"], [500, "unavailable"], [400, "failed"]]) {
    const feed = F.bind(fixture(() => http(status)), scope);
    await assert.rejects(feed.translate({mediaId: movie, target: "ar", source: {language: "en", content: "1"}}),
      e => e.code === code && e.status === status);
  }
});

test("waitFor polls with back-off, reports progress, returns when complete and fails clearly", async () => {
  const one = value => ({translation: value});     // subtitleTranslationResponse
  const replies = [one(resource("running", 3, 17)), http(503), one(resource("running", 9, 17)), one(resource("complete", 17, 17))];
  const session = fixture(() => replies.shift());
  const waits = [], seen = [];
  let time = 0;
  const feed = F.bind(session, scope, {now: () => time, wait: async ms => { waits.push(ms); time += ms; }});
  const done = await feed.waitFor(translationId, {onProgress: value => seen.push(value.translatedBatches)});
  assert.equal(done.status, "complete");
  assert.deepEqual(seen, [3, 9, 17]);
  assert.deepEqual(waits, [3000, 4500, 6750]);
  assert.equal(session.calls[0].path, "/v1/me/subtitle-translations/" + translationId);

  const failing = F.bind(fixture(() => one(resource("failed", 4, 17, {error: "the model returned a malformed batch"}))), scope,
    {wait: async () => {}});
  await assert.rejects(failing.waitFor(translationId), e => e.code === "failed" && /malformed/.test(e.message) && /malformed/.test(e.serverMessage));

  let slow = 0;
  const forever = F.bind(fixture(() => one(resource("running", 1, 17))), scope,
    {now: () => slow, wait: async ms => { slow += ms; }});
  await assert.rejects(forever.waitFor(translationId, {timeout: 20000}), e => e.code === "timeout");

  const controller = new AbortController();
  const aborted = F.bind(fixture(() => one(resource("running", 1, 17))), scope, {wait: async () => controller.abort()});
  await assert.rejects(aborted.waitFor(translationId, {signal: controller.signal}), e => e.code === "aborted");

  const gone = F.bind(fixture(() => http(404)), scope, {wait: async () => {}});
  await assert.rejects(gone.waitFor(translationId), e => e.code === "not_found");
});

test("saved translated lines for an embedded track come back in seconds, ready for the renderer", async () => {
  const session = fixture(() => ({label: "Arabic · translated from English", cues: [
    {start_ms: 61000, end_ms: 63500, source_text: "Hello", text: "مرحبا"},
    {start_ms: 64000, end_ms: 63000, source_text: "bad", text: "bad"},
    {start_ms: 70000, end_ms: 71000, source_text: "", text: "   "}]}));
  const feed = F.bind(session, scope);
  const saved = await feed.translatedCues(movie, "avplay:text:3", "ar");
  assert.equal(session.calls[0].path, "/v1/me/subtitle-translations/cues?media_id=1%3Amovie%3A42&track_key=avplay%3Atext%3A3&target_language=ar");
  assert.deepEqual(saved, {label: "Arabic · translated from English", cues: [{start: 61, end: 63.5, text: "مرحبا", sourceText: "Hello"}]});
  await assert.rejects(feed.translatedCues(movie, "bad key with spaces", "ar"), e => e.code === "invalid");
  await assert.rejects(feed.translatedCues(movie, "k", "xx"), e => e.code === "unsupported");
});

test("a finished translation becomes the OPEN_SUBTITLES selection Android saves; others can't be saved", () => {
  const done = F.normalizeTranslation(resource("complete", 17, 17));
  assert.deepEqual(F.selectionForTranslation(done), {kind: "OPEN_SUBTITLES", open_subtitles: {
    subtitle_id: "translation:" + translationId, file_id: 2703888, language: "ar", format: "srt",
    label: "Arabic · translated from English"}});
  assert.ok(F.normalizeSelection(F.selectionForTranslation(done)), "the server's rules accept it");
  assert.equal(F.selectionForTranslation(F.normalizeTranslation(resource("running", 1, 17))), null);
  assert.equal(F.selectionForTranslation(F.normalizeTranslation(resource("complete", 17, 17, {source_file_id: 0}))), null);
});

test("online search goes through the catalog with the media id and cleaned languages", async () => {
  const session = fixture(path => path.startsWith("/v1/me/subtitle-search") ? {
    identity: {type: "episode", title: "Ozark", season: 1, episode: 3, imdb_id: "tt5071412", runtime_ms: 3562000},
    items: [{id: "9:12", subtitle_id: "9", file_id: 12, language: "ar", parent_title: "Ozark", feature_type: "episode",
      season: 1, episode: 3, downloads: 40, hearing_impaired: false, trusted: false, machine_translated: false, ai_translated: false,
      hash_match: false}, {file_id: -1}]} : http(404));
  const feed = F.bind(session, scope, {providerId: "p1"});
  const found = await feed.search("1:episode:3", ["AR", "eng", "ar", "not a tag", "pt_BR"]);
  assert.equal(session.calls[0].path, "/v1/me/subtitle-search?media_id=1%3Aepisode%3A3&languages=ar%2Ceng%2Cpt-br");
  assert.equal(session.calls[0].options.scope, scope);
  assert.equal(session.calls[0].options.providerId, "p1");
  assert.equal(found.identity.runtimeMs, 3562000);
  assert.deepEqual(found.results.map(r => r.fileId), [12]);
  await feed.search("1:episode:3", ["ar"], {purpose: "prepare"});
  assert.match(session.calls[1].path, /&purpose=prepare$/);
  await assert.rejects(feed.search("bad/id", ["ar"]), error => error.code === "invalid");
  const unavailable = F.bind(fixture(() => http(503)), scope);
  await assert.rejects(unavailable.search(movie, ["ar"]), error => error.code === "unavailable");
});

test("an online file downloads as SubRip text through the catalog", async () => {
  const session = fixture((path, options) => {
    assert.equal(options.responseType, "text");
    return path.startsWith("/v1/me/subtitle-files/12?") ? "1\n00:00:01,000 --> 00:00:02,000\nمرحبا\n" : http(404);
  });
  const feed = F.bind(session, scope);
  assert.match(await feed.file(movie, 12, "AR"), /مرحبا/);
  assert.equal(session.calls[0].path, "/v1/me/subtitle-files/12?media_id=1%3Amovie%3A42&language=ar");
  await feed.file(movie, 12, "ar", {purpose: "prepare"}).catch(() => {});
  assert.match(session.calls[1].path, /&purpose=prepare$/);
  await assert.rejects(feed.file(movie, 0, "ar"), error => error.code === "invalid");
  await assert.rejects(F.bind(fixture(() => http(429)), scope).file(movie, 5, "ar"), error => error.code === "limit");
  await assert.rejects(F.bind(fixture(() => "  "), scope).file(movie, 5, "ar"), error => error.code === "failed");
});

test("lines translate now through the cue endpoint and malformed replies are skipped", async () => {
  let sent;
  const session = fixture((path, options) => {
    sent = options.body;
    return {label: "Arabic · translated from English", cues: [
      {start_ms: 47000, end_ms: 47900, source_text: "Here's what I don't get.", text: "هذا ما لا أفهمه."},
      {start_ms: 5, end_ms: 1, text: "bad"}, {start_ms: 9, end_ms: 10, text: "  "}]};
  });
  const feed = F.bind(session, scope);
  const reply = await feed.translateCues({mediaId: "1:episode:89846", trackKey: "file|en|2714667", trackLanguage: "en",
    trackLabel: "English", target: "ara", previous: ["one", "", "earlier"], context: {title: "Ozark", season: 1, episode: 3},
    cues: [{startMs: 47000, endMs: 47900, text: " Here's what I don't get.  \r\n"}, {startMs: 5, endMs: 5, text: "empty"}]});
  assert.equal(session.calls[0].path, "/v1/me/subtitle-translations/cues");
  assert.equal(session.calls[0].options.method, "POST");
  assert.deepEqual(sent, {media_id: "1:episode:89846", track: {key: "file|en|2714667", language: "en", label: "English"},
    target_language: "ar", cues: [{start_ms: 47000, end_ms: 47900, text: "Here's what I don't get."}],
    previous: ["one", "earlier"], context: {title: "Ozark", season: 1, episode: 3}});
  assert.deepEqual(reply.cues, [{startMs: 47000, endMs: 47900, sourceText: "Here's what I don't get.", text: "هذا ما لا أفهمه."}]);
  assert.equal(reply.label, "Arabic · translated from English");
  assert.deepEqual(await feed.translateCues({mediaId: movie, trackKey: "k", trackLanguage: "en", target: "ar", cues: []}), {label: "", cues: []});
  await assert.rejects(feed.translateCues({mediaId: movie, trackKey: "k", trackLanguage: "en", target: "xx", cues: []}),
    error => error.code === "unsupported");
});

test("one scoped playback read covers episode, series, audio and rating while local captions are pending", async () => {
  const episode = "1:episode:e1", series = "1:series:7", stamp = "2026-04-03T04:05:06.000Z";
  const activity = {
    pendingSubtitle: id => id === episode && {media_id:episode, selection:{kind:"OFF"}},
    rememberRating: (id, row) => { assert.equal(id, series); assert.equal(row.rating, "liked_it"); }
  };
  const session = fixture((path, options) => {
    if (options.method === "PUT") return {applied:true};
    return {media_id:episode, audio:{language:"AR_EG", channels:6, changed_at:stamp, index:99}, rating:"liked_it",
      subtitle:{media_id:episode,selection:{kind:"EMBEDDED",embedded:{language:"es"}}},
      series_subtitle:{media_id:series,selection:{kind:"EMBEDDED",embedded:{language:"en"}}}};
  });
  const feed = F.bind(session, scope, {activity, providerId:"provider", eventId:()=>"explicit"});
  const out = await feed.vodPreferences(episode, series);
  assert.equal(session.calls.length, 1);
  assert.equal(session.calls[0].path, "/v1/me/vod-preferences/1%3Aepisode%3Ae1");
  assert.equal(out.subtitle.selection.kind, "OFF");
  assert.equal(out.seriesSubtitle.selection.embedded.language, "en");
  assert.deepEqual(out.audio, {language:"ar-eg",channels:6,changedAt:Date.parse(stamp),commentary:false,description:false});
  assert.equal(await feed.saveAudio(episode,{language:"und",index:3}), false);
  assert.equal(await feed.saveAudio(episode,{language:"es",description:true,index:7,channels:2,picked:Date.parse(stamp)}), true);
  assert.equal(session.calls.length,2);
  const {path,options} = session.calls[1];
  assert.equal(path,"/v1/me/vod-preferences/1%3Aepisode%3Ae1/audio");
  assert.deepEqual(options,{scope,providerId:"provider",method:"PUT",
    body:{event_id:"explicit",changed_at:stamp,language:"es",channels:2,commentary:false,description:true}});
});
