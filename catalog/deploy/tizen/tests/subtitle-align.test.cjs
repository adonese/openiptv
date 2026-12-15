// Ported from the Android app's SubtitleCueAlignmentTest, SubtitleVersionFollowTest (timing),
// NextEpisodeSubtitlePreparationTest (timeline checks) and SubtitleFileCheckTest.
const {test} = require("node:test");
const assert = require("node:assert/strict");
const A = require("../app/subtitle-align.js");

// mulberry32: a small seeded generator so the synthetic episodes are the same on every run.
function random(seed) {
  let a = seed >>> 0;
  const next = () => {
    a = (a + 0x6d2b79f5) >>> 0;
    let t = a;
    t = Math.imul(t ^ (t >>> 15), t | 1);
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
  return {next, int: (a0, b0) => a0 + Math.floor(next() * (b0 - a0))};
}

// Bursts of talk and silent pauses, like a TV episode.
function episode(seed, durationMs) {
  const r = random(seed), spans = [];
  let t = 15000;
  while (t < durationMs - 10000) {
    const lines = r.int(2, 8);
    for (let i = 0; i < lines; i++) {
      const duration = r.int(1100, 3600);
      if (t + duration < durationMs) spans.push({startMs: t, endMs: t + duration});
      t += duration + r.int(150, 1400);
    }
    t += r.int(3000, 18000);
  }
  return spans;
}

test("recorded speech needs two scenes supporting the same offset, including its sign", () => {
  const dialogue = episode(73, 600000);
  const sample = dialogue.filter(c => (c.startMs >= 90000 && c.endMs <= 130000) ||
    (c.startMs >= 240000 && c.endMs <= 280000));
  const match = (spans, file) => A.matchTiming({source:"audio", spans}, file);
  for (const shift of [-3250, 4800]) {
    const file = online(dialogue, 1, shift, 30, false);
    const result = match(sample, file);
    assert.ok(result);
    assert.ok(Math.abs(A.effectiveDelayAt(result, 360000) - shift) < 250);
    assert.equal(match(sample.filter(c => c.startMs < 240000), file), null);
    const cut = file.map(c => c.startMs < 180000 ? c : {startMs:c.startMs + 9000, endMs:c.endMs + 9000});
    assert.equal(match(sample, cut), null);
  }
  assert.equal(match(sample, episode(338, 600000)), null);
  assert.equal(match([], dialogue), null);
});

// Timestamps only, from Blender Foundation's Tears of Steel (CC BY 3.0):
// https://download.blender.org/demo/movies/ToS/ (TOS-en.srt and the Dolby 5.1 mix).
// WebRTC VAD on the 8 kHz centre channel, 20 ms frames, 240 ms gap between speech bursts.
test("Tears of Steel speech recovers a shifted SRT and abstains on two sparse scenes", () => {
  const fixture = require("./fixtures/tears-of-steel-timing.json");
  const spans = pairs => pairs.map(([startMs, endMs]) => ({startMs, endMs}));
  for (const delay of [-3000, 0, 5000]) {
    const file = spans(fixture.subtitles).map(c => ({startMs:c.startMs - delay, endMs:c.endMs - delay}));
    const found = A.matchTiming({source:"audio", spans:spans(fixture.dialogue)}, file);
    assert.ok(found);
    assert.ok(Math.abs(A.effectiveDelayAt(found, 350000) - delay) < 250);
    if (!delay) assert.equal(A.effectiveDelayAt(found, 350000), 0);
    assert.equal(A.matchTiming({source:"audio", spans:spans(fixture.sparse)}, file), null);
  }
});

// Another-language release of `base`: frame rate, delay, boundary jitter, merged and split
// lines, and optionally unrelated SDH-like noise.
function online(base, rate, videoDelayMs, seed, noise) {
  const r = random(seed), out = [];
  const map = ms => Math.round((ms - videoDelayMs) * rate);
  for (let i = 0; i < base.length;) {
    const cue = base[i], roll = r.next();
    if (roll < 0.10 && i + 1 < base.length && base[i + 1].startMs - cue.endMs < 1000) {
      const s = map(cue.startMs) + r.int(-180, 181), e = map(base[i + 1].endMs) + r.int(-180, 181);
      if (s >= 0 && e > s + 200) out.push({startMs: s, endMs: e});
      i += 2;
      continue;
    }
    if (roll >= 0.10 && roll <= 0.20 && cue.endMs - cue.startMs >= 2400) {
      const mid = Math.trunc((cue.startMs + cue.endMs) / 2);
      const s1 = map(cue.startMs) + r.int(-150, 151), e1 = map(mid - 80), s2 = map(mid + 80), e2 = map(cue.endMs) + r.int(-150, 151);
      if (s1 >= 0 && e1 > s1 + 200) out.push({startMs: s1, endMs: e1});
      if (s2 >= 0 && e2 > s2 + 200) out.push({startMs: s2, endMs: e2});
      i++;
      continue;
    }
    const s = map(cue.startMs) + r.int(-200, 201), e = map(cue.endMs) + r.int(-200, 201);
    if (s >= 0 && e > s + 200) out.push({startMs: s, endMs: e});
    i++;
  }
  if (noise && out.length > 10) {
    for (let t = 20000; t < out[out.length - 1].endMs - 20000; t += 45000) if (r.next() < 0.25) out.push({startMs: t, endMs: t + 1400});
  }
  return out.sort((a, b) => a.startMs - b.startMs);
}

test("packed bit sets count ranges and shifted overlaps like a brute force", () => {
  const r = random(2026), aBool = Array.from({length: 195}, () => r.next() < 0.35), bBool = Array.from({length: 410}, () => r.next() < 0.30);
  const a = A.bitSet(195, set => aBool.forEach((on, i) => on && set(i, i + 1)));
  const b = A.bitSet(410, set => bBool.forEach((on, i) => on && set(i, i + 1)));
  for (const start of [-10, 0, 1, 31, 32, 33, 63, 64, 65, 127, 128, 190, 200]) {
    for (const end of [-5, 0, 1, 31, 32, 33, 63, 64, 65, 128, 195, 220]) {
      let expected = 0;
      for (let i = Math.max(0, start); i < Math.min(195, end); i++) if (aBool[i]) expected++;
      assert.equal(a.countRange(start, end), expected, `range [${start}, ${end})`);
    }
  }
  for (let offset = -220; offset <= 430; offset++) {
    let expected = 0;
    for (let k = 0; k < 195; k++) { const j = offset + k; if (j >= 0 && j < 410 && aBool[k] && bBool[j]) expected++; }
    assert.equal(a.andCount(b, offset), expected, `offset ${offset}`);
  }
  const ranged = A.bitSet(100, set => { set(3, 70); set(-4, 2); set(95, 140); });
  assert.equal(ranged.total, 67 + 2 + 5);
});

test("the SDH filter drops sound and music lines and keeps dialogue", () => {
  for (const line of ["[door slams]", "<i>[ominous music playing]</i>\n(sighs)", "♪ Somewhere over the rainbow ♪",
    "Support us and become VIP member\nwww.OpenSubtitles.org"]) assert.equal(A.isNonSpeech(line), true, line);
  for (const line of ["[MAN]: Where were you last night?", "(whispering) Get down!", "-Hello.\n-Hi there.", "{\\an8}THREE YEARS LATER",
    "أين كنت الليلة الماضية؟"]) assert.equal(A.isNonSpeech(line), false, line);
});

test("an alignment maps playback time with a frame-rate ratio and a fine tune", () => {
  const alignment = {anchorVideoMs: 100000, anchorOnlineMs: 94000, rate: A.RATES[1].rate};
  assert.equal(A.effectiveDelayAt(alignment, 100000), 6000);
  assert.equal(A.onlinePosition(alignment, 100000, 0), 94000);
  assert.equal(A.onlinePosition(alignment, 100500, 500), 94000, "a later fine tune reads the file earlier");
});

test("a constant offset aligns across languages with merges, splits and SDH noise", () => {
  const base = episode(101, 35 * 60000), index = A.buildIndex(online(base, 1, 11400, 202, true));
  const at = 90000, buffered = base.filter(s => s.startMs >= 45000 && s.startMs <= 140000);
  const result = A.align(buffered, index, at);
  assert.ok(result.alignment, JSON.stringify(result));
  assert.equal(result.alignment.rate, 1);
  assert.ok(Math.abs(A.effectiveDelayAt(result.alignment, at) - 11400) <= 220, String(A.effectiveDelayAt(result.alignment, at)));
});

test("a large negative offset (an extra recap in the file) needs no manual search", () => {
  const base = episode(303, 45 * 60000), index = A.buildIndex(online(base, 1, -47600, 404, false));
  const result = A.align(base.filter(s => s.startMs >= 60000 && s.startMs <= 180000), index, 120000);
  assert.ok(result.alignment);
  assert.ok(Math.abs(A.effectiveDelayAt(result.alignment, 120000) + 47600) <= 220);
});

test("PAL 25 vs film 23.976 drift is found when resuming mid-episode and holds ten minutes on", () => {
  const base = episode(505, 45 * 60000), rate = A.RATES[1].rate;
  const index = A.buildIndex(online(base, rate, 6400, 606, true));
  const resume = 25 * 60000;
  const result = A.align(base.filter(s => s.startMs >= resume - 30000 && s.startMs <= resume + 55000), index, resume);
  assert.ok(result.alignment, JSON.stringify(result));
  assert.ok(Math.abs(result.alignment.rate - rate) <= 0.002);
  for (const check of [resume, 35 * 60000]) {
    const expected = Math.round((check - 6400) * rate);
    assert.ok(Math.abs(A.onlinePosition(result.alignment, check, 0) - expected) <= 450, `at ${check}`);
  }
});

test("the reverse 23.976 vs 25 drift is found from the first five minutes", () => {
  const base = episode(707, 40 * 60000), rate = A.RATES[2].rate;
  const index = A.buildIndex(online(base, rate, -3200, 808, false));
  const result = A.align(base.filter(s => s.startMs <= 5 * 60000 + 40000), index, 5 * 60000);
  assert.ok(result.alignment);
  assert.ok(Math.abs(result.alignment.rate - rate) <= 0.002);
});

test("reconcile stays put, follows a commercial cut and snaps back after a seek", () => {
  const base = episode(909, 30 * 60000), cut = 15 * 60000;
  const index = A.buildIndex(base.map(s => {
    const delay = s.startMs < cut ? 4000 : 10500;
    return {startMs: s.startMs - delay, endMs: s.endMs - delay};
  }).filter(s => s.startMs >= 0));
  const upTo = at => base.filter(s => s.startMs <= at + 45000);
  const initial = A.align(upTo(4 * 60000), index, 4 * 60000).alignment;
  assert.ok(Math.abs(A.effectiveDelayAt(initial, 4 * 60000) - 4000) <= 200);
  const stable = A.reconcile(initial, upTo(8 * 60000), index, 8 * 60000);
  assert.ok(Math.abs(A.effectiveDelayAt(stable, 8 * 60000) - 4000) <= 250);
  const afterCut = A.reconcile(stable, upTo(17 * 60000), index, 17 * 60000);
  assert.ok(Math.abs(A.effectiveDelayAt(afterCut, 17 * 60000) - 10500) <= 250, String(A.effectiveDelayAt(afterCut, 17 * 60000)));
  const back = A.reconcile(afterCut, upTo(17 * 60000), index, 5 * 60000, true);
  assert.ok(Math.abs(A.effectiveDelayAt(back, 5 * 60000) - 4000) <= 250);
});

test("an unrelated episode is rejected instead of applying a bogus shift", () => {
  const index = A.buildIndex(episode(2222, 35 * 60000));
  const result = A.align(episode(1111, 35 * 60000).filter(s => s.startMs >= 60000 && s.startMs <= 180000), index, 120000);
  assert.deepEqual(result, {noMatch: true});
});

test("too little captured dialogue reports insufficient lines", () => {
  const spans = episode(1212, 20 * 60000);
  assert.deepEqual(A.align(spans.slice(0, 2), A.buildIndex(spans), 10000), {insufficient: 2, required: 4});
});

test("a full dialogue track ranks above forced and empty tracks", () => {
  const forced = {id: "1", label: "Danish (Forced)", cues: [{startMs: 10000, endMs: 12000, text: "CHAPTER ONE"}]};
  const empty = {id: "2", label: "Danish", cues: []};
  const full = {id: "3", label: "Danish", cues: Array.from({length: 12}, (_, i) => ({startMs: 10000 + i * 4000, endMs: 12500 + i * 4000, text: "Hej " + i}))};
  assert.deepEqual(A.rankReferenceTracks([forced, empty, full], 30000).map(t => t.id), ["3", "1"]);
});

test("a file timed on one copy gives the plain shift for another file of the same title", () => {
  const base = episode(4242, 30 * 60000);
  const cues = spans => spans.map((s, i) => ({start: s.startMs / 1000, end: s.endMs / 1000, text: "line " + i}));
  const reference = cues(base), target = cues(online(base, 1, 2500, 77, false));
  const delay = A.alignedDelayMs(reference, 1200, target);
  assert.ok(delay !== null && Math.abs(delay - 3700) <= 220, String(delay));
  assert.equal(A.alignedDelayMs(reference, 0, cues(online(base, A.RATES[1].rate, 0, 78, false))), null,
    "another frame rate is left to stream sync");
  assert.equal(A.alignedDelayMs(cues(base.slice(0, 3)), 0, target), null);
});

test("next-episode checks: runtime fit, start agreement and the reference match", () => {
  const minutes = 44, base = episode(31, minutes * 60000);
  const cues = (spans, prefix = "") => spans.map((s, i) => ({start: s.startMs / 1000, end: s.endMs / 1000, text: prefix + i}));
  const line = A.timeline(cues(base).concat([{start: 2700, end: 2703, text: "Support us at www.OpenSubtitles.org"}]));
  assert.equal(line.starts.length, base.length, "the advert never counts");
  const runtime = base[base.length - 1].endMs + 60000;
  assert.equal(A.fitsRuntime(line, runtime), true);
  assert.equal(A.fitsRuntime(line, runtime + 20 * 60000), false, "ends far before this episode does");
  assert.equal(A.fitsRuntime({starts: line.starts.slice(0, 30), lastCueEndMs: line.lastCueEndMs}, null), false, "a forced-only file");
  const same = A.timeline(cues(online(base, 1, 1800, 5, false)));
  assert.ok(A.cueStartAgreement(same.starts, line.starts) >= 0.5);
  assert.equal(A.matchesReference(same, line, runtime), true);
  const other = A.timeline(cues(episode(32, minutes * 60000)));
  assert.ok(A.cueStartAgreement(other.starts, line.starts) < 0.5);
  assert.equal(A.matchesReference(other, line, runtime), false);
});

test("the file check names repeated lines, two languages and a stuck line", () => {
  const lines = [];
  for (let i = 0; i < 40; i++) {
    lines.push({start: i * 4, end: i * 4 + 2.5, text: "Line number " + i});
    lines.push({start: i * 4 + 0.2, end: i * 4 + 2.6, text: "<i>Line, number " + i + "!</i>"});
  }
  const repeated = A.checkFile(lines);
  assert.equal(repeated.issue, "repeated_lines");
  assert.equal(repeated.overlappingLines, 80);
  const dual = [];
  for (let i = 0; i < 40; i++) {
    dual.push({start: i * 4, end: i * 4 + 2.5, text: "Where were you " + i});
    dual.push({start: i * 4, end: i * 4 + 2.5, text: "أين كنت " + i});
  }
  assert.equal(A.checkFile(dual).issue, "two_languages");
  const clean = Array.from({length: 200}, (_, i) => ({start: i * 3, end: i * 3 + 2.2, text: "ok " + i}));
  assert.equal(A.checkFile(clean).issue, null);
  const signs = clean.concat(Array.from({length: 30}, (_, i) => ({start: i * 3 + 1, end: i * 3 + 2, text: "SIGN", top: true})));
  assert.equal(A.checkFile(signs).issue, null, "a sign at the top never overlaps dialogue at the bottom");
  const stuck = A.checkFile(clean.concat([{start: 10, end: 95, text: "Forever"}]));
  assert.equal(stuck.issue, "stuck_line");
  assert.deepEqual(stuck.stuckLine, {startMs: 10000, durationMs: 85000, coveredLines: 29}, "28 later lines and the one on screen when it starts");
  assert.equal(A.dominantScript("Hello مرحبا بكم جميعا"), 5);
  assert.equal(A.wordKey("<i>- Hello, there!</i>"), "hellothere");
});

test("alignment of a whole episode stays within a TV frame budget on a laptop", () => {
  const base = episode(55, 50 * 60000), index = A.buildIndex(online(base, 1, 3000, 56, true));
  const window = base.filter(s => s.startMs >= 20 * 60000 && s.startMs <= 22 * 60000);
  const started = performance.now();
  const result = A.align(window, index, 21 * 60000);
  const elapsed = performance.now() - started;
  assert.ok(result.alignment);
  // 5–10× slower on the QN85D, which is why the TV runs this in a worker.
  assert.ok(elapsed < 150, elapsed + " ms");
});

test("the worker wrapper falls back to the main thread and keeps indexes by key", async () => {
  const base = episode(808, 20 * 60000);
  const worker = A.worker({setTimeout});
  assert.equal(worker.threaded(), false);
  await worker.index("file", online(base, 1, 2000, 9, false));
  const result = await worker.align("file", base.filter(s => s.startMs <= 5 * 60000), 4 * 60000);
  assert.ok(Math.abs(A.effectiveDelayAt(result.alignment, 4 * 60000) - 2000) <= 220);
  const same = await worker.reconcile("file", result.alignment, base.filter(s => s.startMs <= 6 * 60000), 6 * 60000, false);
  assert.ok(Math.abs(A.effectiveDelayAt(same, 6 * 60000) - 2000) <= 250);
  await worker.drop("file");
  await assert.rejects(worker.align("file", base, 1000), /no index/);
  assert.equal((await worker.run("checkFile", [{start: 1, end: 2, text: "a"}])).issue, null);
});

test("after the worker crashes, the main-thread fallback rebuilds the file's index", async () => {
  const base = episode(4321, 20 * 60000), file = online(base, 1, 2500, 12, false);
  let crashed = false, instance;
  class FakeWorker {
    constructor() { instance = this; }
    postMessage(message) {
      if (crashed) return;
      // The worker answers index calls, then dies before the first alignment.
      if (message.op === "index") setTimeout(() => this.onmessage({data: {id: message.id, result: true}}), 0);
      else { crashed = true; setTimeout(() => this.onerror(new Event("error")), 0); }
    }
    terminate() {}
  }
  const win = {URL: {createObjectURL: () => "blob:fake", revokeObjectURL() {}}, Blob: class {}, Worker: FakeWorker, setTimeout};
  const worker = A.worker(win);
  assert.equal(worker.threaded(), true);
  assert.equal(await worker.index("os:1", A.cleanSpans(file)), true);
  await assert.rejects(worker.align("os:1", base.slice(0, 40), 4 * 60000), /worker failed/);
  assert.equal(worker.threaded(), false);
  const result = await worker.align("os:1", base.filter(s => s.startMs <= 5 * 60000), 4 * 60000);
  assert.ok(result.alignment, "the index came back from the spans kept on the main thread");
  assert.ok(Math.abs(A.effectiveDelayAt(result.alignment, 4 * 60000) - 2500) <= 220);
  assert.ok(instance);
});
