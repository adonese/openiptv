// Ported from the Android app's QuickSubtitlesTest, AutomaticEpisodeSubtitlesTest,
// NextEpisodeSubtitlePreparationTest (gating and matching), SubtitlePreferencePolicyTest,
// SubtitleVersionFollowTest (choices and timing seeds), PlayerSubtitleSyncTest,
// SubtitleOnScreenLinesTest and LiveSubtitleTranslationTest.
const {test} = require("node:test");
const assert = require("node:assert/strict");
const P = require("../app/subtitle-policy.js");
const A = require("../app/subtitle-align.js");

const result = (over) => Object.assign({id: "r", subtitleId: "s", fileId: 1, fileName: "", language: "en", release: "",
  featureTitle: "", parentTitle: "", featureYear: null, season: null, episode: null, featureType: null, imdbId: "", tmdbId: null,
  downloads: 0, rating: null, hearingImpaired: false, trusted: false, machineTranslated: false, aiTranslated: false,
  hashMatch: false, fps: null}, over);

const ozark = {type: "episode", title: "Ozark", year: null, season: 1, episode: 1, imdbId: "tt5071412", tmdbId: null, runtimeMs: null};
const episodeResult = (fileId, language, over = {}) => result(Object.assign({id: String(fileId), fileId, fileName: fileId + ".srt",
  language, parentTitle: "Ozark", featureType: "episode", season: 1, episode: 1, downloads: 100}, over));

test("the catalog's search items parse into results and bad files are dropped", () => {
  const items = [{id: "9:12", subtitle_id: "9", file_id: 12, file_name: "a.srt", language: "AR", release: "Ozark.S01E01",
    feature_type: "episode", season: 1, episode: 1, parent_title: "Ozark", downloads: 1500, rating: 7.5, hearing_impaired: false,
    trusted: true, machine_translated: false, ai_translated: false, hash_match: false, fps: 23.976},
  {file_id: 0}, {file_id: "13"}, null];
  const parsed = P.parseResults(items);
  assert.equal(parsed.length, 1);
  assert.equal(parsed[0].language, "ar");
  assert.equal(parsed[0].fileId, 12);
  assert.equal(parsed[0].featureType, "episode");
  assert.deepEqual(P.parseIdentity({type: "episode", title: " Ozark ", season: 1, episode: 3, runtime_ms: 3562000}),
    {type: "episode", title: "Ozark", year: null, season: 1, episode: 3, imdbId: "", tmdbId: null, runtimeMs: 3562000});
  assert.equal(P.parseIdentity({type: "series", title: "Ozark"}), null);
});

test("ranking prefers the exact episode, the preferred language and trusted popular files", () => {
  const right = episodeResult(1, "ar", {downloads: 50});
  const wrongEpisode = episodeResult(2, "ar", {episode: 2, downloads: 90000, trusted: true});
  const english = episodeResult(3, "en", {downloads: 900});
  const machine = episodeResult(4, "ar", {machineTranslated: true, downloads: 50});
  const hash = episodeResult(5, "ar", {hashMatch: true});
  // Android's scores: a popular English file of the right episode edges the Arabic one in the
  // mixed list (the sheet groups by language and the quick pick filters by it).
  assert.deepEqual(P.rank([wrongEpisode, english, machine, right, hash], ozark, ["ar", "en"]).map(r => r.fileId), [5, 3, 1, 4, 2]);
  assert.deepEqual(P.rank([machine, right], ozark, ["ar"]).map(r => r.fileId), [1, 4]);
});

test("the one-press offer is that episode in that language", () => {
  const results = [episodeResult(1, "en", {downloads: 9000}), episodeResult(2, "ar", {episode: 2, downloads: 9000}),
    episodeResult(3, "ar", {downloads: 50})];
  assert.equal(P.quickCandidate(ozark, results, "ar").fileId, 3);
  assert.equal(P.quickCandidate(ozark, results, "en").fileId, 1);
  assert.equal(P.quickCandidate(ozark, results, "fr"), null);
  assert.equal(P.quickCandidate(ozark, [episodeResult(1, "en", {downloads: 1000, hearingImpaired: true}), episodeResult(2, "en", {downloads: 900})], "en").fileId,
    2, "plain dialogue beats SDH");
  assert.equal(P.quickCandidate({...ozark, season: null, episode: null}, [episodeResult(1, "en")], "en"), null, "never guessed");
});

test("a title-only movie offer skips namesakes and serves regional files", () => {
  const arrival = {type: "movie", title: "Arrival", year: 2016, season: null, episode: null, imdbId: "", tmdbId: null};
  const results = [result({fileId: 1, featureTitle: "The Arrival", featureYear: 1996, featureType: "movie", downloads: 9000}),
    result({fileId: 2, featureTitle: "Arrival", featureYear: 2016, featureType: "movie", downloads: 10}),
    result({fileId: 3, language: "pt-br", featureTitle: "Arrival", featureYear: 2016, featureType: "movie"})];
  assert.equal(P.quickCandidate(arrival, results, "en").fileId, 2);
  assert.equal(P.quickCandidate(arrival, results, "pt").fileId, 3);
});

test("the quick row leads with the preferred language and skips repeats", () => {
  assert.deepEqual(P.quickLanguages("ar", ["en", "ar", "all"]), ["ar", "en"]);
  assert.deepEqual(P.quickLanguages("", []), ["en"]);
  assert.deepEqual(P.quickLanguages("ara", ["eng", "fr", "de"]), ["ar", "en", "fr"]);
  assert.deepEqual(P.quickLanguages("und", ["mul", "en"]), ["en"]);
});

const detective = {type: "episode", title: "True Detective", year: null, season: 1, episode: 2, imdbId: "", tmdbId: null};
const series = {kind: "EMBEDDED", language: "en", changedAt: 10, eventId: "selected-english"};
const policy = {eventId: "selected-english", language: "en", hearingImpaired: false};
const english = result({id: "english-episode-2", fileId: 2, fileName: "True.Detective.S01E02.srt", parentTitle: "True Detective",
  season: 1, episode: 2, featureType: "episode"});

test("a series' online choice enables an episode; exact choices, Off and newer choices disable it", () => {
  const base = {mediaId: "episode:2", identity: detective, exact: null, series, policy};
  assert.equal(P.automaticEpisodeRequest(base).embeddedFallback, false);
  assert.equal(P.automaticEpisodeRequest({...base, policy: null}), null, "an ordinary embedded preference never downloads");
  const lazy = P.automaticEpisodeRequest({...base, policy: null, allowEmbeddedFallback: true});
  assert.equal(lazy.embeddedFallback, true);
  assert.equal(lazy.policy.language, "en");
  for (const exact of [{kind: "EMBEDDED"}, {kind: "OFF"}, {kind: "OPEN_SUBTITLES", fileId: 77}]) {
    assert.equal(P.automaticEpisodeRequest({...base, exact}), null);
  }
  for (const changed of [{...series, kind: "OFF"}, {...series, eventId: "new-manual-track"}, {...series, language: "fr"}]) {
    assert.equal(P.automaticEpisodeRequest({...base, series: changed}), null);
  }
  for (const identity of [null, {...detective, type: "movie"}, {...detective, season: null}, {...detective, episode: null}]) {
    assert.equal(P.automaticEpisodeRequest({...base, identity}), null);
  }
  assert.equal(P.automaticEpisodeRequest({...base, policy: {...policy, language: ""}}), null);
  assert.equal(P.automaticEpisodeRequest({...base, policy: {...policy, language: "English"}}), null);
});

test("the lazy fallback waits for tracks and never downloads a language the copy has", () => {
  const lazy = {policy: {language: "en"}, embeddedFallback: true};
  assert.equal(P.needsEmbeddedFallback(lazy, false, []), false);
  for (const track of [{language: "en"}, {language: "eng"}, {language: "en-US"}, {label: "English (SDH)"}]) {
    assert.equal(P.needsEmbeddedFallback(lazy, true, [track]), false);
  }
  assert.equal(P.needsEmbeddedFallback(lazy, true, []), true);
  assert.equal(P.needsEmbeddedFallback(lazy, true, [{language: "fr"}]), true);
  assert.equal(P.needsEmbeddedFallback(null, true, []), false);
});

test("the automatic episode file rejects wrong episodes, languages and series despite popularity", () => {
  const wrong = [{episode: 1}, {season: 2}, {language: "fr"}, {parentTitle: "Another Detective"}, {featureType: "movie"},
    {episode: null}, {fileId: 0}, {parentTitle: ""}].map(o => ({...english, ...o, id: "wrong", downloads: 1e6, trusted: true, rating: 10}));
  assert.equal(P.bestAutomaticEpisode(detective, wrong.concat([english]), policy), english);
  assert.equal(P.bestAutomaticEpisode(detective, wrong, policy), null);
  const aliased = {...english, language: "eng", parentTitle: ""};
  assert.equal(P.bestAutomaticEpisode({...detective, imdbId: "tt2356777"}, [aliased], policy), aliased);
  const sdh = {...english, id: "sdh", fileId: 10, hearingImpaired: true};
  assert.equal(P.bestAutomaticEpisode(detective, [english, sdh], {...policy, hearingImpaired: true}), sdh);
  const same = {...english, id: "other", fileId: 3};
  assert.equal(P.bestAutomaticEpisode(detective, [same, english], policy), english);
  const brazilian = {...english, language: "pt-br"}, portugal = {...english, language: "pt-pt", downloads: 1e6};
  assert.equal(P.bestAutomaticEpisode(detective, [portugal, brazilian], {...policy, language: "pt_BR"}), brazilian);
});

const ozark3 = {...ozark, episode: 3, runtimeMs: (59 * 60 + 22) * 1000};
const ozarkEnglish = result({id: "2640373:2714667", fileId: 2714667, fileName: "Ozark.S01E03.WEBRip.x264-RARBG.srt",
  release: "Ozark.S01E03.WEBRip.x264-RARBG", parentTitle: "Ozark", season: 1, episode: 3, featureType: "episode", downloads: 40000});

test("next-episode preparation: an Arabic choice on a clean English copy, nothing for a copy that already carries it", () => {
  const translated = {embeddedFallback: false, identity: ozark3, policy: {language: "ar", translated: true}};
  const native = {...translated, policy: {language: "ar", translated: false}};
  for (const copy of ["Ozark (2017) (US)", "EN - Ozark (US)", "NF - Ozark (2017) (US)", "4K-NF - Ozark (2017)", ""]) {
    assert.deepEqual(P.nextEpisodeDecision(translated, [copy], "eng"), {plan: {sourceLanguage: "en", targetLanguage: "ar", acceptProviderFile: false}});
    assert.equal(P.nextEpisodeDecision(native, [copy], "eng").plan.acceptProviderFile, true);
  }
  for (const audio of [null, "", "und"]) assert.ok(P.nextEpisodeDecision(translated, ["Ozark"], audio).plan);
  for (const audio of ["ar", "ara", "ar-EG"]) assert.deepEqual(P.nextEpisodeDecision(native, ["Ozark"], audio), {skip: "audio_in_target_language"});
  for (const copy of ["AR-SUBS - Ozark (2017) (US)", "4K-AR - Ozark (2017) (US)", "AR-DE - Ozark (2017) (US)", "AR - Ozark"]) {
    assert.deepEqual(P.nextEpisodeDecision(translated, [copy], "en"), {skip: "copy_carries_target_language"});
  }
  assert.deepEqual(P.nextEpisodeDecision(native, ["Ozark (2017)", "AR-SUBS - Ozark S01E03"], "en"), {skip: "copy_carries_target_language"});
  assert.deepEqual(P.nextEpisodeDecision({...native, policy: {language: "en"}}, ["Ozark"], null), {skip: "target_is_source_language"});
  assert.deepEqual(P.nextEpisodeDecision({...native, embeddedFallback: true}, ["Ozark"], "en"), {skip: "no_online_series_choice"});
  assert.deepEqual(P.nextEpisodeDecision({...native, identity: {...ozark3, episode: null}}, ["Ozark"], "en"), {skip: "no_episode_numbers"});
});

test("market sections read as their language; words that merely start with a code don't", () => {
  assert.equal(P.copyCarriesLanguage("GR - Ozark (2017) (US)", "el"), true);
  assert.equal(P.copyCarriesLanguage("TR - Ozark", "tr"), true);
  assert.equal(P.copyCarriesLanguage("TR - Ozark", "ar"), false);
  assert.equal(P.copyCarriesLanguage("Arrested Development (2003)", "ar"), false);
  assert.equal(P.copyCarriesLanguage("ARROW (2012) (US)", "ar"), false);
  assert.equal(P.copyCarriesLanguage("[AR] Ozark", "ar"), false, "needs the provider's separator");
  assert.equal(P.copyCarriesLanguage("[AR]: Ozark", "ar"), true);
});

test("demand needs real watching, not a zap", () => {
  const hour = 3600000;
  assert.equal(P.demandReached(0, 0, hour), false);
  assert.equal(P.demandReached(4 * 60000, 20 * 60000, hour), false);
  assert.equal(P.demandReached(5 * 60000, 5 * 60000, hour), true);
  assert.equal(P.demandReached(90000, 52 * 60000, hour), true);
  assert.equal(P.demandReached(60000, 58 * 60000, hour), false);
  assert.equal(P.demandReached(90000, 30 * 60000, hour), false);
  assert.equal(P.demandReached(90000, 50 * 60000, 0), false);
});

test("only files for exactly this episode are next-episode candidates, best first", () => {
  const wrong = [{episode: 2}, {season: 2}, {language: "ar"}, {parentTitle: "Ozark Henry"}, {featureType: "movie"}, {fileId: 0},
    {machineTranslated: true}, {aiTranslated: true}, {release: "Ozark.S01E02.WEBRip.x264-RARBG", fileName: "Ozark.S01E02.srt"}]
    .map((o, i) => ({...ozarkEnglish, ...o, id: "wrong-" + i, downloads: 1e6, trusted: true}));
  assert.deepEqual(P.strictEpisodeCandidates(ozark3, wrong.concat([ozarkEnglish]), "en"), [ozarkEnglish]);
  assert.deepEqual(P.strictEpisodeCandidates(ozark3, wrong, "en"), []);
  assert.deepEqual(P.strictEpisodeCandidates({...ozark3, episode: null}, [ozarkEnglish], "en"), []);
  const sdh = {...ozarkEnglish, id: "sdh", fileId: 11, hearingImpaired: true, downloads: 900000};
  const popular = {...ozarkEnglish, id: "popular", fileId: 12, downloads: 90000};
  assert.deepEqual(P.strictEpisodeCandidates(ozark3, [sdh, ozarkEnglish, popular], "en"), [popular, ozarkEnglish, sdh]);
  const untitled = {...ozarkEnglish, parentTitle: "", featureTitle: "", language: "en-us"};
  assert.deepEqual(P.strictEpisodeCandidates(ozark3, [untitled], "eng"), [untitled]);
  const brazilian = {...ozarkEnglish, id: "br", language: "pt-br"}, portugal = {...ozarkEnglish, id: "pt", language: "pt-pt", downloads: 1e6};
  assert.deepEqual(P.strictEpisodeCandidates(ozark3, [portugal, brazilian], "pt_BR"), [brazilian]);
});

test("release names that name another episode are rejected", () => {
  const named = release => ({...ozarkEnglish, release, fileName: ""});
  assert.equal(P.namesAnotherEpisode(named("Ozark.S01E02.WEBRip.x264-RARBG"), 1, 3), true);
  assert.equal(P.namesAnotherEpisode(named("ozark_s02e03_720p"), 1, 3), true);
  assert.equal(P.namesAnotherEpisode(named("Lost.1x04.HDTV"), 1, 3), true);
  for (const name of ["Ozark.S01E03.WEBRip.x264-RARBG", "Ozark S01 E03 1080p", "Lost.1x03.HDTV", "Ozark.S01E03E04.Double",
    "Ozark Season 1 WEB 1920x1080 x264", ""]) assert.equal(P.namesAnotherEpisode(named(name), 1, 3), false, name);
});

const track = (o = {}) => ({trackId: "", language: "", label: "", mimeType: "text/vtt", roleFlags: 0, selectionFlags: 0, ...o});

test("saved tracks restore by stable id, then by language, label and role; ambiguity stays automatic", () => {
  assert.equal(P.bestTrackIndex(track({trackId: "subtitle-en", language: "en", label: "English"}),
    [track({trackId: "subtitle-ar", language: "ar", label: "Arabic"}), track({trackId: "subtitle-en", language: "en", label: "English"})]), 1);
  assert.equal(P.bestTrackIndex(track({trackId: "old-id", language: "EN-us", label: "English SDH", roleFlags: 1088}),
    [track({trackId: "new-plain", language: "en-us", label: "English"}), track({trackId: "new-sdh", language: "en-US", label: "english sdh", roleFlags: 1088})]), 1);
  assert.equal(P.bestTrackIndex(track({language: "en"}), [track({trackId: "one", language: "en"}), track({trackId: "two", language: "en"})]), null);
  assert.equal(P.bestTrackIndex(track({language: "ja", label: "Japanese"}), [track({language: "en", label: "English"})]), null);
});

test("a preferred language matches regional and three-letter tags deterministically", () => {
  const candidates = [track({trackId: "arabic", language: "ar"}), track({trackId: "english", language: "en-US"}), track({trackId: "eng", language: "eng"})];
  assert.equal(P.preferredTrackIndex("en", candidates), 1);
  assert.equal(P.preferredTrackIndex("EN_us", candidates), 1);
  const several = [track({language: "en-US"}), track({language: "en-GB", selectionFlags: 1}), track({language: "en-AU"})];
  assert.equal(P.preferredTrackIndex("en", several), 1);
  assert.equal(P.preferredTrackIndex("en-US", several), 0);
  const wanted = track({trackId: "track-1", language: "en", label: "Subtitles"});
  assert.equal(P.inheritedTrackIndex(wanted, [{...wanted, language: "es"}, {...wanted, trackId: "track-2"}]), 1);
  assert.equal(P.inheritedTrackIndex(wanted, [{...wanted, language: "es"}]), null);
  assert.equal(P.inheritedTrackIndex(track({language: "eng"}), [track({label: "English"})]), 0);
});

test("the exact choice and the series policy resolve like Android", () => {
  const seriesPref = {kind: "EMBEDDED", language: "en", changedAt: 200, eventId: "s"};
  assert.equal(P.resolvedPreference(null, seriesPref), seriesPref);
  assert.equal(P.resolvedPreference({kind: "EMBEDDED", language: "ar", changedAt: 100, eventId: "e"}, seriesPref), seriesPref);
  const download = {kind: "OPEN_SUBTITLES", fileId: 42, changedAt: 100, eventId: "d"};
  assert.equal(P.resolvedPreference(download, {kind: "OFF", changedAt: 200, eventId: "o"}), download);
  assert.equal(P.resolvedPreference(null, download), null, "a file never leaks to other episodes");
});

test("versions: only the viewer's own choices are followed, the newest wins, and copies are stable", () => {
  const pref = (mediaId, fileId, changedAt, eventId) => ({mediaId, kind: "OPEN_SUBTITLES", fileId, changedAt, eventId, delayMs: 0, language: "en"});
  const older = pref("1:episode:185181", 1, 10, "a"), newer = pref("third", 2, 20, "b");
  const copy = P.versionCopy(pref("fourth", 3, 30, "c"), "fourth");
  const accept = p => p.kind === "OPEN_SUBTITLES";
  assert.equal(P.isVersionCopy(copy), true);
  assert.equal(P.choiceToFollow(null, [older, newer, copy], accept), newer);
  assert.equal(P.choiceToFollow(copy, [older, newer], accept), newer);
  assert.equal(P.choiceToFollow(older, [newer], accept), null);
  assert.deepEqual(P.versionCopy(newer, "1:episode:2174377"), P.versionCopy(newer, "1:episode:2174377"));
  assert.notEqual(P.versionCopy(newer, "x").eventId, P.versionCopy({...newer, delayMs: 5}, "x").eventId);
  assert.equal(P.versionCopy(newer, "x").changedAt, 20, "a later choice from any device still wins");
});

test("timing seeds: this version's timing first, the same file as is, another file by rhythm", () => {
  const spans = [];
  for (let t = 15000, i = 0; t < 20 * 60000; i++) { spans.push({start: t / 1000, end: (t + 1500 + (i * 37) % 1800) / 1000, text: "Line " + i}); t += 2600 + (i * 911) % 9000; }
  const shifted = (cues, ms, text) => cues.map((c, i) => ({start: c.start + ms / 1000, end: c.end + ms / 1000, text: text + i}));
  const arabic = shifted(spans, -2000, "سطر"), englishHere = shifted(spans, -2000, "Line");
  const seed = P.seedTiming(3267379, () => arabic,
    {fileId: 3267425, delayMs: 29130, origin: "this_version", cues: () => englishHere},
    [{fileId: 3267379, delayMs: 2000, origin: "other_version", cues: () => arabic}], 600000, A.alignedDelayMs);
  assert.equal(seed.origin, "this_version");
  assert.ok(Math.abs(seed.delayMs - 29130) <= 100, String(seed.delayMs));
  const other = P.seedTiming(3267379, () => { throw new Error("the same file needs no alignment"); },
    {fileId: 9, delayMs: 0, origin: "this_version", cues: () => { throw new Error("zero is not timing"); }},
    [{fileId: 3267379, delayMs: 2000, origin: "other_version", cues: () => null}], null, A.alignedDelayMs);
  assert.deepEqual(other, {delayMs: 2000, origin: "other_version"});
  assert.deepEqual(P.seedTiming(9, () => null, {fileId: 9, delayMs: 1500, origin: "this_version", cues: () => null}, [], null, A.alignedDelayMs),
    {delayMs: 1500, origin: "this_version"});
});

test("the sync nudger: fine presses, a steady hold that speeds up and stops at zero", () => {
  let nudge = P.nudger();
  assert.equal(nudge(0, 1, 0, 1000), 100);
  assert.equal(nudge(400, -1, 0, 2000), 300);
  nudge = P.nudger();
  assert.equal(nudge(0, 1, 0, 0), 100);
  assert.equal(nudge(100, 1, 1, 500), 200);
  assert.equal(nudge(200, 1, 2, 540), null);
  assert.equal(nudge(200, 1, 3, 580), null);
  assert.equal(nudge(200, 1, 4, 620), 300);
  nudge = P.nudger();
  nudge(0, 1, 0, 0);
  assert.equal(nudge(1000, 1, 10, 1400), 1100);
  assert.equal(nudge(1100, 1, 11, 1500), 1600);
  assert.equal(nudge(1600, 1, 12, 1600), 2100);
  nudge = P.nudger();
  assert.equal(nudge(200, -1, 0, 0), 100);
  assert.equal(nudge(100, -1, 1, 500), 0);
  assert.equal(nudge(0, -1, 2, 600), null);
  assert.equal(nudge(0, -1, 3, 700), null);
  assert.equal(nudge(0, -1, 0, 900), -100, "a new press carries on past zero");
  nudge = P.nudger();
  assert.equal(nudge(50, -1, 0, 0), 0);
  assert.equal(nudge(-50, 1, 0, 100), 0);
  nudge(0, 1, 0, 0);
  assert.equal(nudge(-300, 1, 20, 2000), 0);
  nudge = P.nudger();
  nudge(0, 1, 0, 0);
  nudge(5000, 1, 30, 3000);
  assert.equal(nudge(5000, -1, 1, 3050), 4900, "turning around mid-hold starts a fresh fine step");
  assert.equal(P.nudger()(600000, 1, 0, 0), 600000);
  assert.equal(P.nudger()(-600000, -1, 0, 0), -600000);
});

test("offsets read as signed seconds and the remote's keys map to sync actions", () => {
  assert.equal(P.formatOffset(0), "0.0 s");
  assert.equal(P.formatOffset(400), "+0.4 s");
  assert.equal(P.formatOffset(-1250), "−1.25 s");
  assert.equal(P.formatOffset(12000), "+12.0 s");
  assert.equal(P.syncCaption(1), "Subtitles later");
  assert.equal(P.syncCaption(-1), "Subtitles earlier");
  assert.equal(P.syncCaption(0), "Original timing");
  assert.equal(P.timingSummary(0), "Original timing");
  assert.equal(P.timingSummary(400), "+0.4 s · later");
  assert.equal(P.timingSummary(-2000), "−2.0 s · earlier");
  assert.equal(P.syncKeyAction("ArrowLeft"), "earlier");
  assert.equal(P.syncKeyAction("ArrowRight"), "later");
  assert.equal(P.syncKeyAction("ArrowDown"), "replay");
  assert.equal(P.syncKeyAction("ArrowUp"), "reset");
  assert.equal(P.syncKeyAction("Enter"), "mark");
  assert.equal(P.syncKeyAction("Back"), "done");
  assert.equal(P.syncKeyAction("MediaPlayPause"), "toggle");
  assert.equal(P.syncKeyAction("ChannelUp"), "consume");
  assert.equal(P.syncKeyAction("VolumeUp"), null);
});

test("each line shows once; different bottom lines stack; positioned lines stand alone", () => {
  const line = (text, placement = 7, defaultLine = true) => ({key: P.lineKey(text), placement, defaultLine});
  const draw = (...lines) => P.linesToDraw(lines);
  assert.deepEqual(draw(line("Hello")), [[0]]);
  assert.deepEqual(draw(), []);
  assert.deepEqual(draw(line("Hello, Pam."), line("- HELLO PAM!")), [[0]]);
  assert.deepEqual(draw(line("‎‫مرحبا يا بام‬‎"), line("مرحبا يا بام!")), [[0]]);
  assert.deepEqual(draw(line("Where is Michael?"), line("أين مايكل؟")), [[0, 1]]);
  assert.deepEqual(draw(line("Where is Michael?"), line("Where is Michael?"), line("He's in his office.")), [[0, 2]]);
  assert.deepEqual(draw(line("DUNDER MIFFLIN", 1), line("Hello")), [[0], [1]]);
  assert.deepEqual(draw(line("Hello", 1), line("Hello")), [[0], [1]]);
  assert.deepEqual(draw(line("Jim", 7, false), line("Dwight", 7, false)), [[0], [1]]);
  assert.deepEqual(draw(line("Jim"), line("Jim", 7, false)), [[0]]);
  assert.deepEqual(draw(line(null), line(null), line("Hello")), [[0], [1], [2]]);
  assert.deepEqual(draw(line("♪ ♪"), line(" ♪ ♪ ")), [[0]]);
  assert.deepEqual(draw(line("♪"), line("♪ ♪")), [[0, 1]]);
});

test("a line's direction comes from its first strong character", () => {
  assert.equal(P.lineDirection("- مرحبا. How?"), "rtl");
  assert.equal(P.lineDirection("<i>Hello</i> مرحبا"), "ltr");
  assert.equal(P.lineDirection("123 ... !"), "");
  assert.equal(P.lineDirection("שלום"), "rtl");
  assert.equal(P.lineDirection("«پ چ ژ گ»"), "rtl");
});

test("translation batches go when full, due or stale, and skip lines already gone", () => {
  const cue = s => ({startMs: s * 1000, endMs: s * 1000 + 900, text: "line " + s});
  const far = Array.from({length: 10}, (_, i) => cue(100 + i));
  assert.deepEqual(P.liveBatch(far, 0, 0, 1000), []);
  assert.equal(P.liveBatch(far, 90000, 0, 1000).length, 10);
  assert.equal(P.liveBatch(far, 0, 0, 4000).length, 10);
  assert.equal(P.liveBatch(Array.from({length: 100}, (_, i) => cue(100 + i)), 0, 0, 0).length, 60);
  assert.equal(P.liveBatch(Array.from({length: 10}, (_, i) => cue(10 + i)), 15000, 0, 0)[0].startMs, 15000);
  assert.deepEqual(P.liveBatch([cue(1)], 60000, 0, 9000), []);
  assert.equal(P.trackKey("3", "EN", "English (SDH)"), "3|en|english-sdh");
  assert.equal(P.trackKey("0:3", "ar", ""), "0:3|ar|");
  assert.ok(P.trackKey("x".repeat(300), "en", "y").length <= 200);
  assert.equal(P.translationError({code: "limit"}), "Daily translation limit reached. Try again later.");
  assert.equal(P.translationError(new Error("x")), "Translation didn't work. Try again.");
  // The limit's reset in the TV's clock (ux-av A6): today, tomorrow, or "later" when unknown or far.
  const noon = new Date(2026, 11, 1, 12, 0).getTime(), time = at => new Date(at).getHours() + ":" + String(new Date(at).getMinutes()).padStart(2, "0");
  const limit = retryAt => P.translationError({code: "limit", retryAt}, {now: () => noon, time});
  assert.equal(limit(noon + 150 * 60000), "Daily translation limit reached. Try again after 14:30.");
  assert.equal(limit(new Date(2026, 11, 2, 9, 5).getTime()), "Daily translation limit reached. Try again tomorrow after 9:05.");
  assert.equal(limit(noon - 1000), "Daily translation limit reached. Try again later.");
  assert.equal(limit(noon + 5 * 864e5), "Daily translation limit reached. Try again later.");
  assert.equal(P.translationError({code: "limit", retryAt: noon + 60000}), "Daily translation limit reached. Try again later.", "no clock given");
  // A run that failed on the server keeps the server's own sentence.
  assert.equal(P.translationError({code: "failed", serverMessage: "The translator stopped responding. Try again."}), "The translator stopped responding. Try again.");
  assert.equal(P.translationError({code: "failed", serverMessage: "  Source has no dialogue  "}), "Source has no dialogue.");
  assert.equal(P.translationError({code: "failed", serverMessage: ""}), "Translation didn't work. Try again.");
  assert.equal(P.translationError({code: "network", serverMessage: "dial tcp 10.0.0.1: refused"}), "Couldn't reach the server. Check the connection and try again.");
});

test("result facts and titles read like the Android list", () => {
  const r = result({release: "", fileName: "Ozark.S01E03.WEB.srt", downloads: 12345, rating: 7.25, trusted: true, hearingImpaired: true, hashMatch: true});
  assert.equal(P.resultTitle(r), "Ozark.S01E03.WEB");
  assert.deepEqual(P.resultFacts(r), ["Matches this file", "12K downloads", "★ 7.3", "Trusted", "SDH"]);
  assert.equal(P.compactCount(1500), "1.5K");
  assert.equal(P.compactCount(2000000), "2M");
});

// Search items the provider marks foreign_parts_only carry signs and a few lines (ux-av, catalog B7).
test("a signs-only file is labelled, ranked last and never picked or translated for the viewer", () => {
  const [partial] = P.parseResults([{file_id: 31, language: "en", feature_type: "episode", season: 1, episode: 1, parent_title: "Ozark",
    downloads: 90000, trusted: true, hash_match: true, foreign_parts_only: true}]);
  assert.equal(partial.foreignPartsOnly, true);
  assert.equal(P.parseResults([{file_id: 32, language: "en"}])[0].foreignPartsOnly, false);
  const full = episodeResult(33, "en", {downloads: 40});
  assert.deepEqual(P.rank([partial, full], ozark, ["en"]).map(r => r.fileId), [33, 31]);
  assert.equal(P.quickCandidate(ozark, [partial, full], "en").fileId, 33);
  assert.equal(P.quickCandidate(ozark, [partial], "en"), null, "a partial file alone is no candidate: translate or search instead");
  assert.equal(P.bestAutomaticEpisode(ozark, [partial], {language: "en"}), null);
  assert.deepEqual(P.strictEpisodeCandidates(ozark, [partial, full], "en").map(r => r.fileId), [33]);
  assert.equal(P.resultFacts(partial)[0], "Signs and foreign parts only");
});
