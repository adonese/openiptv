"use strict";
const {test, before, after} = require("node:test");
const assert = require("node:assert/strict");
const path = require("node:path");
const S = require("../app/subtitles.js");

// A small DOM: enough for the renderer, and it refuses innerHTML outright.
function makeDocument() {
  const stats = {created: 0};
  class Node {
    constructor(doc, tag) {
      this.ownerDocument = doc;
      this.tagName = tag;
      this.children = [];
      this.attributes = {};
      this.className = "";
      this.parent = null;
    }
    appendChild(node) { node.parent = this; this.children.push(node); return node; }
    remove() { if (this.parent) this.parent.children = this.parent.children.filter(n => n !== this); this.parent = null; }
    setAttribute(name, value) { this.attributes[name] = String(value); }
    getAttribute(name) { return this.attributes[name] ?? null; }
    set textContent(value) { this.children = value ? [new Text(String(value))] : []; }
    get textContent() { return this.children.map(n => n.textContent).join(""); }
    set innerHTML(_) { throw new Error("innerHTML must never be used"); }
    get innerHTML() { throw new Error("innerHTML must never be used"); }
    find(test) { return this.children.flatMap(n => n instanceof Node ? (test(n) ? [n] : []).concat(n.find(test)) : []); }
  }
  class Text {
    constructor(data) { this.data = data; }
    get textContent() { return this.data; }
  }
  const doc = {
    createElement(tag) { stats.created++; return new Node(doc, tag); },
    createTextNode(data) { return new Text(data); },
    defaultView: null
  };
  return {doc, stats, host: new Node(doc, "div")};
}

// Deterministic clock and timers.
function makeClock() {
  let time = 0, next = 1;
  const timers = new Map();
  return {
    now: () => time,
    setTimeout(fn, ms) { const id = next++; timers.set(id, {at: time + ms, fn}); return id; },
    clearTimeout(id) { timers.delete(id); },
    pending: () => Array.from(timers.values()).map(t => t.at - time),
    advance(ms) {
      const end = time + ms;
      for (;;) {
        const due = Array.from(timers.entries()).filter(([, t]) => t.at <= end).sort((a, b) => a[1].at - b[1].at)[0];
        if (!due) break;
        timers.delete(due[0]);
        time = due[1].at;
        due[1].fn();
      }
      time = end;
    }
  };
}

function renderer(options) {
  const {doc, stats, host} = makeDocument();
  const clock = makeClock();
  const r = S.createRenderer(host, Object.assign({document: doc, now: clock.now, setTimeout: clock.setTimeout,
    clearTimeout: clock.clearTimeout}, options));
  const box = host.children[0];
  const lines = () => box.find(n => n.tagName === "p");
  return {r, doc, stats, host, box, clock, lines, text: () => lines().map(p => p.textContent)};
}

function stamp(t) {
  const h = Math.floor(t / 3600), m = Math.floor(t / 60) % 60, s = Math.floor(t % 60), ms = Math.round((t % 1) * 1000);
  return [h, m, s].map(v => String(v).padStart(2, "0")).join(":") + "," + String(ms).padStart(3, "0");
}
function bigSrt(n) {
  let out = "";
  for (let i = 0; i < n; i++) out += (i + 1) + "\n" + stamp(i * 2) + " --> " + stamp(i * 2 + 1.5) + "\nLine " + i + " <i>x</i>\nsecond\n\n";
  return out;
}

test("parses SubRip with BOM, CRLF, comma or period millis, missing indices and missing blank lines", () => {
  const srt = "﻿1\r\n00:00:01,000 --> 00:00:03.5\r\nHello\r\nthere\r\n\r\n" +
    "00:00:04,25 --> 00:00:05,000\r\nno index\r\n" +          // two-digit millis, no blank line after
    "3\r\n00:00:06,000 --> 00:00:07,000   X1:10 Y1:20\r\nwith positions\r\n\r\n" +
    "75:00,000 --> 75:02,000\r\nminutes without hours\r\n";
  assert.deepEqual(S.parseSrt(srt), [
    {start: 1, end: 3.5, text: "Hello\nthere"},
    {start: 4.25, end: 5, text: "no index"},
    {start: 6, end: 7, text: "with positions"},
    {start: 4500, end: 4502, text: "minutes without hours"}
  ]);
  assert.deepEqual(S.parseSrt("1\r00:00:01,000 --> 00:00:02,000\rold Mac line ends\r\r"), [{start: 1, end: 2, text: "old Mac line ends"}]);
});

test("keeps <i>/<b>, strips other tags, ASS overrides and control characters, decodes entities", () => {
  const cues = S.parseSrt("1\n00:00:01,000 --> 00:00:02,000\n<I>Hi</I> <font color=\"#ff0000\">red</font> <u>u</u>\n" +
    "{\\an8}{\\pos(10,20)}Tom &amp; Jerry &lt;3\u0000\n\n" +
    "2\n00:00:03,000 --> 00:00:04,000\n<b>bold</b><script>alert(1)</script>\n\n");
  assert.equal(cues[0].text, "<i>Hi</i> red u\nTom & Jerry <3");
  assert.equal(cues[0].top, true);
  assert.equal(cues[1].text, "<b>bold</b>alert(1)");
  assert.equal(cues[1].top, undefined);
});

test("skips broken cues, sorts overlaps by start and ignores junk around cues", () => {
  const cues = S.parseSrt("garbage header\n\n" +
    "1\n00:00:05,000 --> 00:00:09,000\nlong overlap\n\n" +
    "2\n00:00:03,000 --> 00:00:06,000\nearlier start\n\n" +
    "3\n00:00:07,000 --> 00:00:07,000\nzero length\n\n" +
    "4\n00:00:08,000 --> 00:00:07,000\nbackwards\n\n" +
    "5\n00:00:61,000 --> 00:01:02,000\nbad seconds\n\n" +
    "6\nnot a time --> either\nno\n\n" +
    "7\n00:00:10,000 --> 00:00:11,000\n\nblank right after timing\n\n" +
    "8\n00:00:12,000 --> 00:00:13,000\nlast line\n\n" +
    "trailing ad after the last cue\n");
  assert.deepEqual(cues.map(c => c.text), ["earlier start", "long overlap", "blank right after timing", "last line"]);
  assert.deepEqual(S.parseSrt(""), []);
  assert.deepEqual(S.parseSrt(null), []);
  assert.deepEqual(S.parseSrt(42), []);
});

test("parses 5,000 cues in under 30 ms and survives pathological input quickly", () => {
  const text = bigSrt(5000);
  S.parseSrt(text);                                   // warm the JIT, as a second open would
  // Keep the wall-clock budget. If the scheduler interrupted a sample that
  // used less CPU than the budget, replace it within a bounded sampling window.
  const cpuUsage = process.threadCpuUsage || process.cpuUsage;
  const deadline = performance.now() + 5000;
  let best = Infinity, cues;
  for (let samples = 0; samples < 3 && performance.now() < deadline;) {
    const cpu = cpuUsage(), t = performance.now();
    cues = S.parseSrt(text);
    const elapsed = performance.now() - t;
    const {user, system} = cpuUsage(cpu);
    best = Math.min(best, elapsed);
    if (elapsed < 30 || (user + system) / 1000 >= 30) samples++;
  }
  assert.equal(cues.length, 5000);
  assert.equal(cues[4999].text, "Line 4999 <i>x</i>\nsecond");
  assert.ok(best < 30, "5,000 cues took " + best.toFixed(1) + " ms");
  for (const nasty of ["\n".repeat(200000), "<".repeat(300000), "{\\".repeat(150000), "-->".repeat(100000),
    "1\n00:00:01,000 --> 00:00:02,000\n" + "<i>".repeat(100000) + "\n\n", "a".repeat(1 << 20)]) {
    const t = performance.now();
    S.parseSrt(nasty);
    assert.ok(performance.now() - t < 250, "pathological input took too long");
  }
  assert.deepEqual(S.parseSrt("x".repeat(5 * 1024 * 1024 + 1)), []);   // refused, not truncated
});

test("tick shows the right cues, overlaps and long cues, and only touches the DOM on change", () => {
  const {r, stats, text} = renderer();
  r.load([
    {start: 0, end: 7200, text: "© whole film"},     // a long cue: checked separately
    {start: 10, end: 12, text: "first"},
    {start: 11, end: 14, text: "overlap"},
    {start: 20, end: 21, text: "<i>later</i>"}
  ]);
  r.setPlaying(false);                               // no interpolation in this test
  r.tick(5);
  assert.deepEqual(text(), ["© whole film"]);
  r.tick(10.5);
  assert.deepEqual(text(), ["first", "© whole film"]);
  r.tick(11.5);
  assert.deepEqual(text(), ["first", "overlap", "© whole film"]);
  const created = stats.created;
  assert.equal(r.tick(11.6), false);                 // same cues: no DOM work at all
  assert.equal(r.tick(11.9), false);
  assert.equal(stats.created, created);
  r.tick(13);
  assert.deepEqual(text(), ["overlap", "© whole film"]);
  r.tick(20.5);
  assert.deepEqual(text(), ["later", "© whole film"]);
  r.tick(10.5);                                      // seeking back: binary search, not the cursor
  assert.deepEqual(text(), ["first", "© whole film"]);
  r.tick(8000);
  assert.deepEqual(text(), []);
  assert.deepEqual(r.visible(), []);
});

test("tick stays fast on 20,000 cues with random seeks (binary search + cursor)", () => {
  const {r} = renderer();
  r.load(S.parseSrt(bigSrt(20000)).concat([{start: 0, end: 50000, text: "long"}]));
  r.setPlaying(false);
  const t = performance.now();
  let x = 1;
  for (let i = 0; i < 20000; i++) {
    x = (x * 1103515245 + 12345) % 2147483648;
    r.tick(i % 2 ? (x % 40000) : i * 0.5);          // alternate random seeks and steady playback
  }
  assert.ok(performance.now() - t < 400, "20,000 ticks took too long");
});

test("lines carry their direction, Arabic and Persian text survive, and markup becomes nodes, never innerHTML", () => {
  const {r, box, lines, text} = renderer();
  r.load(S.parseSrt("1\n00:00:01,000 --> 00:00:04,000\nلقد أخبرتك ألا تعود\n<b>پ چ ژ گ</b> and English\n\n" +
    "2\n00:00:05,000 --> 00:00:06,000\na < b <i>tilted</i></b> stray\n\n"));
  r.setPlaying(false);
  r.tick(2);
  assert.deepEqual(text(), ["لقد أخبرتك ألا تعود", "پ چ ژ گ and English"]);
  assert.deepEqual(lines().map(p => p.getAttribute("dir")), ["rtl", "ltr"], "a mixed line in a mostly Latin file reads left to right");
  const bold = box.find(n => n.tagName === "b");
  assert.equal(bold.length, 1);
  assert.equal(bold[0].textContent, "پ چ ژ گ");
  r.tick(5.5);
  assert.deepEqual(text(), ["a < b tilted stray"]);
  assert.equal(box.find(n => n.tagName === "i")[0].textContent, "tilted");
  assert.equal(box.getAttribute("aria-hidden"), "true");
});

test("between 500 ms playhead reports the clock interpolates (≤ 600 ms) and stops when paused", () => {
  const {r, clock, text} = renderer();
  r.load([{start: 10.3, end: 11, text: "on time"}, {start: 10.9, end: 12, text: "next report"}]);
  r.tick(10);
  assert.deepEqual(text(), []);
  // The next change (10.3 s) is within the bound: a timer fires at about +300 ms.
  assert.equal(clock.pending().length, 1);
  assert.ok(Math.abs(clock.pending()[0] - 305) <= 5);
  clock.advance(310);
  assert.deepEqual(text(), ["on time"]);
  // 10.9 s is past 10 + 0.6: nothing is scheduled; the next report handles it.
  assert.deepEqual(clock.pending(), []);
  clock.advance(500);
  r.tick(10.5);                                      // AVPlay's next report
  assert.deepEqual(text(), ["on time"]);
  clock.advance(1000);
  assert.ok(r.position() <= 10.5 + 0.6 + 1e-9, "interpolation is bounded");
  r.tick(11);
  assert.deepEqual(text(), ["next report"]);
  r.setPlaying(false);
  const frozen = r.position();
  clock.advance(5000);
  assert.equal(r.position(), frozen);
  assert.deepEqual(clock.pending(), []);
  r.setPlaying(true);
  clock.advance(400);
  assert.ok(r.position() > frozen);
});

test("AVPlay onsubtitlechange lines are sanitised, hide after their duration and are replaced or cleared", () => {
  const {r, clock, text, lines} = renderer();
  r.tick(600);
  // Arguments as measured on the QN85D: duration in ms as a string, \r and \u0000 in the text.
  r.avplay("2501", "You just put in your destination.\r\u0000", "0", [{attr_type: "", start_pos: 98765, stop_pos: -3}]);
  assert.deepEqual(text(), ["You just put in your destination."]);
  r.tick(601.5);
  r.tick(602);
  assert.deepEqual(text(), ["You just put in your destination."]);
  r.tick(602.5);
  clock.advance(10);                                 // the scheduled hide at 600 + 2.501 s
  assert.deepEqual(text(), []);
  r.avplay("3000", "Yeah, you and me, we got in the game for\r<br>the last two minutes of print journalism.\r\u0000");
  assert.deepEqual(text(), ["Yeah, you and me, we got in the game for", "the last two minutes of print journalism."]);
  for (const p of lines()) assert.equal(p.getAttribute("dir"), "ltr");
  r.avplay("1000", "<i>replaced</i> <font size=3>now</font>");
  assert.deepEqual(text(), ["replaced now"]);
  r.avplay("1000", "\r\u0000");                      // an empty line clears
  assert.deepEqual(text(), []);
  r.avplay("9000", "kept until a seek");
  r.seek(30);
  assert.deepEqual(text(), []);
});

test("an embedded line before any playhead report hides on a wall-clock timer", () => {
  const {r, clock, text} = renderer();
  r.cue("early line", 1.5);
  assert.deepEqual(text(), ["early line"]);
  clock.advance(1499);
  assert.deepEqual(text(), ["early line"]);
  clock.advance(2);
  assert.deepEqual(text(), []);
});

test("offset delays or advances file cues; style, position and lift are classes; destroy cleans up", () => {
  const {r, box, host, clock, text} = renderer({style: {size: "xl", background: "outline", position: "raised"}});
  assert.equal(box.className, "tvs tvs-size-xl tvs-bg-outline tvs-pos-raised");
  r.load([{start: 10, end: 11, text: "line"}]);
  r.setPlaying(false);
  assert.equal(r.setOffset(2), 2);                  // two seconds later
  r.tick(10.5);
  assert.deepEqual(text(), []);
  r.tick(12.5);
  assert.deepEqual(text(), ["line"]);
  assert.equal(r.setOffset(-1), -1);
  r.tick(9.5);
  assert.deepEqual(text(), ["line"]);
  assert.equal(r.setOffset(99999), 600);
  assert.equal(r.setOffset("nonsense"), 0);
  assert.deepEqual(r.setStyle({size: "huge", background: "blur", position: "middle"}),
    {size: "xl", background: "outline", position: "raised"});
  assert.deepEqual(r.setStyle({size: "s", background: "box"}), {size: "s", background: "box", position: "raised"});
  r.lift(true);
  assert.equal(box.className, "tvs tvs-size-s tvs-bg-box tvs-pos-raised is-lifted");
  r.lift(false);
  assert.ok(!box.className.includes("is-lifted"));
  r.setPlaying(true);
  r.tick(9.6);
  r.destroy();
  assert.equal(host.children.length, 0);
  assert.deepEqual(clock.pending(), []);
  r.tick(10);                                        // harmless after destroy
});

test("stream sync maps media time through a frame-rate ratio, the offset fine-tunes on top", () => {
  const {r, text} = renderer();
  r.setPlaying(false);
  r.load([{start: 94, end: 96, text: "at 94 in the file"}, {start: 1000, end: 1002, text: "much later"}]);
  // The file reads 94 s at 100 s of video and runs 25/23.976 faster.
  assert.equal(r.setAlignment({anchorVideoMs: 100000, anchorOnlineMs: 94000, rate: 25 / (24000 / 1001)}), true);
  r.tick(99.5);
  assert.deepEqual(text(), []);
  r.tick(100.2);
  assert.deepEqual(text(), ["at 94 in the file"]);
  assert.ok(Math.abs(r.fileTime() - 94.2085) < 0.001);
  r.tick((100000 + (1000000 - 94000) / (25 / (24000 / 1001))) / 1000 + 0.05);
  assert.deepEqual(text(), ["much later"], "the ratio holds far from the anchor");
  r.setOffset(0.5);
  r.tick(100.2);
  assert.deepEqual(text(), [], "half a second later on top of the sync");
  r.tick(100.6);
  assert.deepEqual(text(), ["at 94 in the file"]);
  assert.equal(r.setAlignment({anchorVideoMs: 1, anchorOnlineMs: 1, rate: 2}), false, "only real frame-rate ratios");
  r.setOffset(0);
  r.tick(94.5);
  assert.deepEqual(text(), ["at 94 in the file"]);
});

test("the same words in the same place are drawn once", () => {
  const {r, text} = renderer();
  r.setPlaying(false);
  r.load([{start: 1, end: 4, text: "Hello, Pam."}, {start: 1.2, end: 4, text: "- HELLO PAM!"}, {start: 1.3, end: 4, text: "Where is Michael?"},
    {start: 1.4, end: 4, text: "Hello, Pam.", top: true}]);
  r.tick(2);
  assert.deepEqual(text(), ["Hello, Pam.", "Hello, Pam.", "Where is Michael?"], "one at the top, one copy at the bottom");
});

test("clear empties cues and the embedded line; load re-renders at the current clock", () => {
  const {r, text} = renderer();
  r.setPlaying(false);
  r.tick(5);
  r.load([{start: 4, end: 6, text: "from a file"}, {start: "x", end: 9, text: "bad"}, {start: 7, end: 6, text: "bad"}, null]);
  assert.deepEqual(text(), ["from a file"]);
  assert.equal(r.cues().length, 1);
  r.cue("embedded too");
  assert.deepEqual(text(), ["from a file", "embedded too"]);
  r.clear();
  assert.deepEqual(text(), []);
  assert.equal(r.cues().length, 0);
});

test("nearest finds the showing cue or the closest one for a scrub preview", () => {
  const cues = [{start: 10, end: 12, text: "a"}, {start: 20, end: 22, text: "b"}];
  assert.equal(S.nearest(cues, 11).text, "a");
  assert.equal(S.nearest(cues, 15).text, "a");
  assert.equal(S.nearest(cues, 18).text, "b");
  assert.equal(S.nearest(cues, 1).text, "a");
  assert.equal(S.nearest(cues, 99).text, "b");
  assert.equal(S.nearest([], 5), null);
  assert.equal(S.nearest(cues, NaN), null);
});

test("embedded tracks without a language get numbered names; known languages get their names", () => {
  assert.equal(S.trackLabel(0, ""), "Subtitle 1");
  assert.equal(S.trackLabel(16, undefined), "Subtitle 17");
  assert.equal(S.trackLabel(2, "ar"), "Arabic");
  assert.equal(S.trackLabel(2, "FA"), "Persian");
  assert.equal(S.trackLabel(2, "not a tag!"), "Subtitle 3");
});

function memoryStorage() {
  const data = new Map();
  return {data, getItem: k => data.has(k) ? data.get(k) : null, setItem: (k, v) => data.set(k, String(v)), removeItem: k => data.delete(k)};
}

test("preferences persist style, language and series choices per viewer, bounded and without URLs", () => {
  const storage = memoryStorage();
  const a = S.preferences(storage, "acct-0123456789abcdef");
  assert.deepEqual(a.get(), {style: {size: "m", background: "box", position: "bottom"}, language: "", enabled: true, online: true, prepare: true});
  a.setStyle({size: "l", background: "solid", position: "nowhere"});
  a.setLanguage("AR_eg");
  a.setEnabled(false);
  a.rememberSeries("1:series:42", "fa");
  a.rememberSeries("https://provider.example/series/42", "en");   // not an id: ignored
  a.rememberSeries("1:series:43", "off");
  const again = S.preferences(storage, "acct-0123456789abcdef");
  assert.deepEqual(again.get(), {style: {size: "l", background: "solid", position: "bottom"}, language: "ar-eg", enabled: false, online: true, prepare: true});
  assert.equal(again.seriesLanguage("1:series:42"), "fa");
  assert.equal(again.seriesLanguage("1:series:43"), "off");
  assert.equal(again.seriesLanguage("https://provider.example/series/42"), "");
  const other = S.preferences(storage, "acct-ffffffffffffffff");
  assert.equal(other.get().language, "");                         // viewers don't share
  const raw = storage.data.get("openiptv.tv.subtitles.v1");
  assert.ok(!/https?:|provider\.example/.test(raw), "no URLs or provider data are stored");
  for (let i = 0; i < 80; i++) a.rememberSeries("1:series:" + i, "en");
  assert.ok(Object.keys(JSON.parse(storage.data.get("openiptv.tv.subtitles.v1"))[0].series).length <= 60);
  for (let i = 0; i < 30; i++) S.preferences(storage, "viewer-" + i).setLanguage("en");
  assert.ok(JSON.parse(storage.data.get("openiptv.tv.subtitles.v1")).length <= 16);
  assert.ok(storage.data.get("openiptv.tv.subtitles.v1").length < 16384);
});

test("preferences survive broken or full storage for the session", () => {
  const broken = {getItem: () => "{not json", setItem: () => { throw new Error("quota"); }};
  const p = S.preferences(broken, "device");
  assert.equal(p.get().style.size, "m");
  p.setStyle({size: "xl"});
  assert.equal(p.get().style.size, "xl");                         // kept in memory
  const none = S.preferences(null, "bad viewer key with spaces");
  assert.equal(none.setLanguage("fr").language, "fr");
  const tampered = memoryStorage();
  tampered.setItem("openiptv.tv.subtitles.v1", JSON.stringify([{viewer: "device", style: {size: "giant"}, language: "<script>",
    series: {"1:series:1": "javascript:alert(1)", "../x": "en"}}]));
  const t = S.preferences(tampered, "device");
  assert.deepEqual(t.get(), {style: {size: "m", background: "box", position: "bottom"}, language: "", enabled: true, online: true, prepare: true});
  assert.equal(t.seriesLanguage("1:series:1"), "");
});

// The stylesheet and dir="auto" in a real Chromium: RTL lines resolve RTL, sizes match 3 m targets,
// and nothing uses a blurred shadow.
let browser;
before(async () => { browser = await require("playwright").chromium.launch(); });
after(async () => { if (browser) await browser.close(); });

test("in Chromium: Arabic lines are RTL, sizes follow the 1080p canvas, no blur anywhere", async t => {
  const context = await browser.newContext({viewport: {width: 1920, height: 1080}});
  t.after(() => context.close());
  const page = await context.newPage();
  await page.setContent("<!doctype html><html><body style='margin:0'><div id='player' style='position:fixed;inset:0'></div></body></html>");
  await page.addStyleTag({path: path.join(__dirname, "../app/subtitles.css")});
  await page.addScriptTag({path: path.join(__dirname, "../app/subtitles.js")});
  const result = await page.evaluate(() => {
    const r = TVSubtitles.createRenderer(document.getElementById("player"), {style: {size: "xl"}});
    // A Latin word first on an Arabic line lands on the right, the full stop on the left.
    const mixed = TVSubtitles.createRenderer(document.body);
    mixed.load(TVSubtitles.parseSrt("1\n00:00:01,000 --> 00:00:04,000\nFBI يراقبنا منذ 3 أيام.\n\n"));
    mixed.setPlaying(false);
    mixed.tick(2);
    const node = Array.from(document.body.querySelectorAll(".tvs-line"))[0].firstChild.firstChild;
    const place = (from, to) => { const range = document.createRange(); range.setStart(node, from); range.setEnd(node, to); return range.getBoundingClientRect(); };
    const order = {fbi: place(0, 3).left, arabic: place(4, 11).left, stop: place(node.length - 1, node.length).left};
    mixed.destroy();
    r.load(TVSubtitles.parseSrt("1\n00:00:01,000 --> 00:00:04,000\nلقد أخبرتك ألا تعود\nI told you\n\n"));
    r.setPlaying(false);
    r.tick(2);
    const lines = Array.from(document.querySelectorAll(".tvs-line"));
    const span = lines[0].firstChild;
    const read = () => ({
      dirs: lines.map(p => p.matches(":dir(rtl)") ? "rtl" : "ltr"),
      fontSize: getComputedStyle(lines[0]).fontSize,
      background: getComputedStyle(span).backgroundColor,
      shadow: getComputedStyle(span).textShadow
    });
    const box = read();
    r.setStyle({background: "outline", size: "m"});
    const outline = read();
    r.lift(true);
    const lifted = getComputedStyle(document.querySelector(".tvs-bottom")).transform;
    const filters = Array.from(document.querySelectorAll(".tvs, .tvs *")).map(n => getComputedStyle(n).backdropFilter + getComputedStyle(n).filter);
    return {box, outline, lifted, filters, order};
  });
  assert.ok(result.order.fbi > result.order.arabic, "FBI starts the line on the right");
  assert.ok(result.order.stop < result.order.arabic, "the full stop ends it on the left");
  assert.deepEqual(result.box.dirs, ["rtl", "ltr"]);
  assert.equal(result.box.fontSize, "70px");
  assert.equal(result.box.background, "rgba(0, 0, 0, 0.66)");
  assert.equal(result.box.shadow, "none");
  assert.equal(result.outline.fontSize, "48px");
  assert.equal(result.outline.background, "rgba(0, 0, 0, 0)");
  // Every outline shadow has a zero blur radius: "color x y 0px".
  for (const shadow of result.outline.shadow.split(/,(?![^(]*\))/)) assert.match(shadow.trim(), / 0px$/);
  assert.notEqual(result.lifted, "none");
  for (const value of result.filters) assert.equal(value, "nonenone");
});

test("preferences parse stored JSON only when it changed, and copies stay independent", () => {
  const data = new Map();
  let reads = 0, parses = 0;
  const storage = {getItem: k => { reads++; return data.get(k) ?? null; }, setItem: (k, v) => data.set(k, v)};
  const prefs = S.preferences(storage, "viewer-a"), settings = S.preferences(storage, "viewer-a");
  settings.setLanguage("ar");
  const parse = JSON.parse;
  JSON.parse = text => { parses++; return parse(text); };
  try {
    for (let i = 0; i < 100; i++) assert.equal(prefs.get().language, "ar");
    assert.equal(parses, 1, "one parse for a hundred reads of the same text");
    const style = prefs.get().style;
    style.size = "xl";
    assert.equal(prefs.get().style.size, "m", "a caller can't change the cached record");
    settings.setLanguage("en");
    assert.equal(prefs.get().language, "en", "a write from another instance is seen at once");
    assert.ok(reads > 100);
  } finally { JSON.parse = parse; }
});

// Lines as machine translations and OpenSubtitles files deliver them (ux-av A3).
test("an Arabic or Persian line that starts with a Latin name still reads right to left", () => {
  const {r, lines, text} = renderer();
  const dirs = () => lines().map(p => p.getAttribute("dir"));
  r.load(S.parseSrt([
    "FBI يراقبنا منذ 3 أيام.", "Marty، أين كنت الليلة الماضية؟", "Netflix را خاموش کن، لطفاً!", "- هل أنت بخير؟\n- لا، لست بخير!",
    "می‌خواهم ساعت ۸:۳۰ برگردم.", "<i>بعد 20 دقيقة سنغادر.</i>", "OK", "...", "Doc Brown، تعال!"
  ].map((line, i) => (i + 1) + "\n00:00:" + String(i * 2 + 1).padStart(2, "0") + ",000 --> 00:00:" + String(i * 2 + 2).padStart(2, "0") + ",000\n" + line + "\n").join("\n")));
  r.setPlaying(false);
  const at = second => { r.tick(second); return {text: text(), dirs: dirs()}; };
  assert.deepEqual(at(1.5), {text: ["FBI يراقبنا منذ 3 أيام."], dirs: ["rtl"]});
  assert.deepEqual(at(3.5).dirs, ["rtl"]);
  assert.deepEqual(at(5.5).dirs, ["rtl"]);
  assert.deepEqual(at(7.5), {text: ["- هل أنت بخير؟", "- لا، لست بخير!"], dirs: ["rtl", "rtl"]});
  assert.deepEqual(at(9.5), {text: ["می‌خواهم ساعت ۸:۳۰ برگردم."], dirs: ["rtl"]}, "ZWNJ and Persian digits kept");
  assert.deepEqual(at(11.5).dirs, ["rtl"]);
  assert.deepEqual(at(13.5).dirs, ["ltr"], "a Latin-only line in an Arabic file is still left to right");
  assert.deepEqual(at(15.5).dirs, ["auto"], "no letters: the browser decides");
  assert.deepEqual(at(17.5).dirs, ["rtl"], "more Latin letters than Arabic, but an Arabic file");
  // Lines pushed by AVPlay have no file: the track's language decides mixed lines, else the majority.
  r.clear();
  r.tick(100);
  r.avplay("2000", "Doc Brown، تعال!");
  assert.deepEqual(dirs(), ["ltr"], "unknown language: more Latin letters");
  r.setLanguage("ar");
  assert.deepEqual(dirs(), ["rtl"], "an Arabic track: right to left, redrawn at once");
  r.avplay("2000", "I said مرحبا to him");
  assert.deepEqual(dirs(), ["rtl"]);
  r.setLanguage("en");
  assert.deepEqual(dirs(), ["ltr"]);
  r.setLanguage("");
  r.avplay("2000", "Marty، أين كنت؟");
  assert.deepEqual(dirs(), ["rtl"]);
  assert.equal(S.lineDirection("Hello مرحبا"), "ltr", "a tie takes the first letter");
  assert.equal(S.lineDirection("مرحبا Hello"), "rtl");
});
