const { test } = require("node:test");
const assert = require("node:assert/strict");
const format = require("../app/format.js");
const rules = require("../app/live-pause.js");
const { create } = require("../app/player.js");

const MIN = 60000;

class Element extends EventTarget {
  constructor(doc, tag) {
    super();
    this.ownerDocument = doc;
    this.tag = tag;
    this.children = [];
    this.attributes = {};
    this.value = "";
    this.style = {};
  }
  appendChild(node) { this.children.push(node); node.parent = this; }
  insertBefore(node, anchor) {
    if (node.parent) node.remove();
    this.children.splice(anchor ? this.children.indexOf(anchor) : this.children.length, 0, node);
    node.parent = this;
  }
  remove() { this.parent.children = this.parent.children.filter(node => node !== this); }
  setAttribute(name, value) { this.attributes[name] = value; }
  removeAttribute(name) { delete this.attributes[name]; delete this[name]; }
  getBoundingClientRect() { return {left: 630, top: 70, right: 950, bottom: 250}; }
  focus() { this.ownerDocument.activeElement = this; }
  click() { if (this.onclick) this.onclick(); }
  querySelectorAll(tag) { return this.children.flatMap(n => (n.tag === tag ? [n] : []).concat(n.querySelectorAll(tag))); }
  querySelector(tag) { return this.querySelectorAll(tag)[0]; }
  set textContent(value) { this.valueText = value; this.children = []; }
  get textContent() { return (this.valueText || "") + this.children.map(n => n.textContent).join(""); }
}

// A fake AVPlay with the pause, play and release calls the player makes.
function setup({ guide, extension = "ts" } = {}) {
  const win = new EventTarget();
  Object.assign(win, {innerWidth: 960, innerHeight: 540});
  const timers = new Map();
  let id = 0;
  win.setTimeout = (fn, ms) => { timers.set(++id, { fn, ms }); return id; };
  win.clearTimeout = key => timers.delete(key);
  const doc = new EventTarget();
  doc.defaultView = win;
  doc.createElement = tag => new Element(doc, tag);
  doc.head = doc.createElement("head");
  const root = doc.createElement("div");
  const origin = doc.createElement("button");
  origin.isConnected = true;
  origin.focus();
  const av = {
    requests: [], programs: [], calls: [], positionMs: 0,
    open(url) {
      assert.equal(this.active, undefined, "old stream must be closed before opening another");
      this.active = url;
      this.requests.push(url);
    },
    setListener(listener) { this.listener = listener; },
    setDisplayRect() {}, setDisplayMethod() {}, setSilentSubtitle() {},
    prepareAsync(ready, fail) { this.ready = ready; this.fail = fail; },
    getDuration() { return 3600000; }, getCurrentTime() { return this.positionMs; },
    play() { this.calls.push("play"); }, pause() { this.calls.push("pause"); },
    seekTo(target, success) { this.calls.push(["seek", target]); success(); },
    stop() { this.calls.push("stop"); }, close() { delete this.active; this.calls.push("close"); },
    getTotalTrackInfo() { return []; }, getCurrentStreamInfo() { return []; }, setSelectTrack() {}
  };
  win.webapis = { avplay: av };
  let hidden = false;
  const store = { progress: () => null, setProgress() {}, isHidden: () => hidden };
  const provider = {
    streamUrl(item, program) {
      av.programs.push(program ? {start: program.start, end: program.end, title: program.title} : null);
      return "http://fixture.invalid/" + (program ? "timeshift/" + program.start + "/" : "live/") + item.id + "." + extension;
    }
  };
  const player = create({ root, provider, store, guide, onClose() {} });
  const all = tag => root.querySelectorAll(tag);
  function button(label) { return all("button").find(b => b.textContent === label); }
  function card() { return all("section").find(n => n.className === "tvp-paused"); }
  function action(label) { return card().querySelectorAll("button").find(b => b.textContent === label); }
  function badge() { return all("span").find(n => n.className === "tvp-delay tvp-live-delay"); }
  function tick(seconds) { av.positionMs = seconds * 1000; av.listener.oncurrentplaytime(av.positionMs); }
  // Run the paused card's once-a-second refresh.
  function second() { [...timers.values()].filter(t => t.ms === 1000).forEach(t => t.fn()); }
  const key = (keyCode, repeat = false) => player.handleKey({ keyCode, repeat });
  const press = name => player.handleKey({ keyCode: 0, key: name });
  const time = () => all("span").find(n => n.className === "tvp-time").textContent;
  const menu = () => all("div").find(n => n.className === "tvp-menu");
  // Run the 700 ms scrub commit.
  const settle = () => [...timers.values()].filter(x => x.ms === 700).forEach(x => x.fn());
  // ◀▶ seek only on the focused timeline; from the bare picture the first press just shows it.
  const timeline = () => all("input")[0];
  const onTimeline = () => { if (doc.activeElement !== timeline()) key(39); assert.equal(doc.activeElement, timeline()); };
  return { player, av, doc, root, timers, button, action, card, badge, tick, second, key, press, time, menu, settle, onTimeline,
    hide: value => { hidden = value; }, text: () => card().textContent };
}

const flush = () => new Promise(resolve => setImmediate(resolve));
const PLAY_PAUSE = 10252, OK = 13, BACK = 10009, RIGHT = 39;
const plain = { kind: "live", id: "news", title: "News 24" };

test("Resume continues from the buffer, the archive or live, by how long the pause lasted", () => {
  const at = Date.UTC(2026, 10, 29, 12, 0, 40);
  const ts = {at, content: at, held: true}, hls = {...ts, hls: true};
  assert.deepEqual(rules.plan(ts, at + 20000, null), {kind: "buffer", behind: 20000});
  assert.deepEqual(rules.plan(ts, at + 21000, null), {kind: "live"}, "a provider TS skips ahead after ~20 s");
  assert.equal(rules.plan(hls, at + 60000, null).kind, "buffer", "HLS keeps a minute");
  assert.equal(rules.plan({...ts, held: false}, at + 5000, null).kind, "live", "a released decoder holds nothing");
  const program = {start: at - 30 * MIN, end: at + 30 * MIN, title: "Inside Story"};
  // Four minutes later the paused minute is recorded: the frozen frame lags ~5 s, so 12:00 (not 12:01).
  assert.deepEqual(rules.plan(ts, at + 4 * MIN, program), {kind: "archive", at: Date.UTC(2026, 10, 29, 12, 0), behind: 4 * MIN + 40000});
  // After 40 s it is not recorded yet: start where the archive already has a minute.
  assert.equal(rules.plan(ts, at + 40000, program).at, Date.UTC(2026, 10, 29, 11, 58));
  // A programme that began moments ago is not recorded yet: the archive starts in the one before.
  assert.equal(rules.plan(ts, at + 40000, {...program, start: at - 20000}).at, Date.UTC(2026, 10, 29, 11, 58));
  // Paused catch-up resumes from its buffer for a minute, then from the exact minute it showed.
  const shifted = {at, content: at - 10 * MIN + 30000, held: true, shifted: true};
  assert.equal(rules.plan(shifted, at + 60000, program).kind, "buffer");
  assert.equal(rules.plan(shifted, at + 61000, program).at, Date.UTC(2026, 10, 29, 11, 51));
});

test("offset text, archive rolls and the recorded window", () => {
  assert.equal(rules.behind(133000), "2:13 behind live");
  assert.equal(rules.behind(3723000), "1:02:03 behind live");
  assert.equal(rules.behind(-5), "0:00 behind live");
  const start = Date.UTC(2026, 10, 29, 12, 0), end = start + 3600000;
  assert.equal(rules.rollAt(start, end, start + 30 * MIN + 10000), start + 28 * MIN, "requested 12:30:10 → holds until ~12:28:40");
  assert.equal(rules.rollAt(start + 20 * MIN, end, start + 30 * MIN + 10000), start + 28 * MIN, "from a later archive start");
  assert.equal(rules.rollAt(start, end, start + 60000), null, "less than a minute recorded");
  assert.equal(rules.rollAt(start, end, start + 2 * 3600000), null, "a finished programme is whole");
  assert.equal(rules.recorded(start + 28 * MIN, start + 30 * MIN + 30000), true);
  assert.equal(rules.recorded(start + 28 * MIN, start + 30 * MIN + 29000), false);
});

test("Play/Pause on a channel without catch-up shows the paused card, resumes the buffer, then only offers live", async t => {
  let now = Date.UTC(2026, 10, 29, 12, 0, 30);
  t.mock.method(Date, "now", () => now);
  const p = setup();
  p.player.open(plain);
  p.av.ready(); p.tick(3);
  p.key(PLAY_PAUSE);
  assert.deepEqual(p.av.calls.filter(c => c === "pause"), ["pause"]);
  assert.equal(p.card().hidden, false);
  assert.equal(p.root.querySelectorAll("div").find(n => n.className === "tvp-panel").hidden, true, "the card replaces the panel");
  assert.equal(p.doc.activeElement, p.action("Resume"));
  assert.match(p.text(), /News 24Paused0:00 behind live/);
  now += 12000; p.second();
  assert.match(p.text(), /0:12 behind liveResume within 8 s to continue where you paused/);
  p.key(PLAY_PAUSE);
  assert.equal(p.card().hidden, true);
  assert.equal(p.av.calls.at(-1), "play");
  assert.equal(p.av.requests.length, 1, "a short pause continues the same stream");
  assert.equal(p.badge().textContent, "−0:12 behind live");
  assert.equal(p.button("Go live").hidden, false, "the controls offer the live edge");
  // A second pause counts from the delayed picture.
  p.key(PLAY_PAUSE);
  now += 25000; p.second();
  assert.match(p.text(), /0:37 behind liveThis channel can’t be paused for longer than 20 s/);
  assert.equal(p.action("Resume").hidden, true);
  assert.equal(p.doc.activeElement, p.action("Go live"));
  now += 40000; p.second();
  assert.deepEqual(p.av.calls.slice(-2), ["stop", "close"], "the idle provider connection is released after a minute");
  assert.equal(p.av.active, undefined);
  p.key(PLAY_PAUSE);
  assert.equal(p.av.requests.length, 2);
  assert.equal(p.av.programs.at(-1), null, "Resume returns to live");
  assert.equal(p.card().hidden, true);
  assert.equal(p.badge().textContent, "Back to live · this channel can’t be paused that long");
  p.player.close();
});

test("on a catch-up channel Resume time-shifts through the archive from the paused minute", async t => {
  let now = Date.UTC(2026, 10, 29, 12, 10, 40);
  t.mock.method(Date, "now", () => now);
  const row = {channelId: "cnn", title: "Inside Story", start: Date.UTC(2026, 10, 29, 12, 0), end: Date.UTC(2026, 10, 29, 12, 30), catchup: true};
  const p = setup({guide: async () => [row]});
  const channel = {kind: "live", id: "cnn", title: "World News", catchupDays: 3};
  p.player.open(channel);
  p.av.ready(); p.tick(3); await flush();
  p.key(PLAY_PAUSE); await flush();
  assert.match(p.text(), /World News · Inside StoryPaused/);
  now += 4 * MIN; p.second();
  const from = format.time(Date.UTC(2026, 10, 29, 12, 10));
  assert.equal(p.action("Resume from " + from).hidden, false);
  assert.match(p.text(), /4:00 behind liveResume plays this channel’s catch-up from /);
  p.key(OK);
  assert.deepEqual(p.av.programs.at(-1), {start: Date.UTC(2026, 10, 29, 12, 10), end: row.end, title: "Inside Story"});
  assert.equal(p.av.calls.filter(c => Array.isArray(c) && c[0] === "seek").length, 0, "whole minutes: no archive seek");
  p.av.ready(); now += 1000; p.tick(1);
  assert.match(p.root.textContent, /−4:40 behind live/);
  // Paused again inside the archive: a minute holds the decoder, then Resume reopens the exact minute.
  now += 60000; p.tick(61); p.key(PLAY_PAUSE);
  assert.match(p.text(), /Paused4:40 behind live/);
  now += 90000; p.second();
  p.key(PLAY_PAUSE);
  assert.deepEqual(p.av.programs.at(-1).start, Date.UTC(2026, 10, 29, 12, 11));
  p.av.ready();
  // Go live from a paused archive returns to the broadcast.
  p.tick(5); p.key(PLAY_PAUSE);
  p.key(RIGHT); assert.equal(p.doc.activeElement, p.action("Go live"));
  p.key(OK);
  assert.equal(p.av.programs.at(-1), null);
  p.player.close();
});

test("time-shifted playback rolls to the next archive minute instead of jumping to live", async t => {
  const start = Date.UTC(2026, 10, 29, 12, 0);
  let now = start + 10 * MIN + 30000;
  t.mock.method(Date, "now", () => now);
  const row = {channelId: "cnn", title: "Inside Story", start, end: start + 3600000, catchup: true};
  const p = setup({guide: async () => [row]});
  const channel = {kind: "live", id: "cnn", title: "World News", catchupDays: 3};
  p.player.open(channel, {program: row});
  p.av.ready(); p.tick(60);
  // Requested at 12:10:30, the response holds until ~12:09:15: roll at 12:09:00.
  now += 9 * MIN; p.tick(9 * 60 - 1);
  assert.equal(p.av.requests.length, 1);
  p.tick(9 * 60);
  assert.deepEqual(p.av.programs.at(-1), {start: start + 9 * MIN, end: row.end, title: "Inside Story"});
  p.av.ready(); p.tick(30);
  // A response that ends early continues from the minute it reached.
  now += 2 * MIN; p.tick(100); p.av.listener.onstreamcompleted(); await flush();
  assert.equal(p.av.programs.at(-1).start, start + 10 * MIN);
  // Within a couple of minutes of the broadcast there is nothing more recorded: go live and say so.
  p.av.ready(); now = start + 12 * MIN; p.tick(75); p.av.listener.onstreamcompleted(); await flush();
  assert.equal(p.av.programs.at(-1), null);
  assert.equal(p.badge().textContent, "Caught up · back to live");
  p.player.close();
});

test("Back from subtitles on paused live TV returns to Resume, then OK continues the held stream", () => {
  const p = setup();
  p.player.open(plain); p.av.ready(); p.tick(3);
  p.key(PLAY_PAUSE); p.key(RIGHT); p.key(RIGHT);
  assert.equal(p.doc.activeElement, p.action("Audio & subtitles"));
  p.key(OK);
  assert.equal(p.doc.activeElement.textContent, "Off");
  p.key(BACK);
  assert.equal(p.doc.activeElement, p.action("Resume"));
  assert.equal(p.card().hidden, false);
  p.key(OK);
  assert.equal(p.av.calls.at(-1), "play");
  assert.equal(p.av.requests.length, 1);
  p.player.close();
});

test("if the live decoder expires inside subtitles, focus returns to the available Go live action", t => {
  let now = Date.now();
  t.mock.method(Date, "now", () => now);
  const p = setup();
  p.player.open(plain); p.av.ready(); p.tick(3);
  p.key(PLAY_PAUSE); p.key(RIGHT); p.key(RIGHT); p.key(OK);
  now += rules.RELEASE_MS;
  p.second();
  assert.equal(p.card().hidden, false);
  assert.equal(p.doc.activeElement, p.action("Go live"));
  assert.equal(p.action("Audio & subtitles").hidden, true);
  p.key(OK);
  assert.equal(p.av.requests.length, 2);
  p.player.close();
});

test("OK offers Pause, Back leaves a Paused badge, an error while paused stays quiet and Back from time-shift asks", async t => {
  let now = Date.UTC(2026, 10, 29, 12, 0, 30);
  t.mock.method(Date, "now", () => now);
  const p = setup();
  p.player.open(plain);
  p.av.ready(); p.tick(3);
  [...p.timers.values()].filter(x => x.ms === 4000).forEach(x => x.fn()); // the tune banner expires
  p.key(OK);
  assert.equal(p.doc.activeElement, p.button("Pause"));
  p.key(OK);
  assert.equal(p.card().hidden, false);
  p.key(BACK);
  assert.equal(p.card().hidden, true);
  assert.equal(p.badge().hidden, false);
  assert.equal(p.badge().textContent, "Paused · 0:00 behind live");
  p.key(RIGHT);
  assert.equal(p.card().hidden, false, "any key brings the card back");
  p.av.listener.onerror("PLAYER_ERROR_CONNECTION_FAILED");
  assert.equal(p.root.textContent.includes("Couldn’t play this"), false);
  assert.equal(p.av.active, undefined, "the dropped stream is released");
  p.key(PLAY_PAUSE);
  assert.equal(p.av.requests.length, 2);
  // Back from a live time-shift (Start over) hides the open bar first, then asks before leaving it.
  const row = {channelId: "news", title: "Bulletin", start: now - 5 * MIN, end: now + 30 * MIN, catchup: true};
  p.provider = null;
  const shiftable = {...plain, catchupDays: 1};
  const q = setup({guide: async () => [row]});
  q.player.open(shiftable); q.av.ready(); q.tick(3); await flush();
  q.key(412); await flush(); q.av.ready(); q.tick(10);
  q.key(BACK); // Hides the bar.
  assert.equal(q.menu().hidden, true);
  q.key(BACK); // Asks before leaving time-shift.
  assert.match(q.menu().textContent, /Go back to live\?Go liveKeep watchingStop and browse/);
  assert.equal(q.doc.activeElement, q.menu().querySelectorAll("button")[0]);
  q.key(BACK); // Keep watching returns cleanly to the hidden-bar picture.
  assert.equal(q.player.isOpen(), true);
  assert.equal(q.doc.activeElement, q.root);
  // The same programme opened from the guide is a replay: Back hides the bar, then leaves without asking.
  q.player.open(shiftable, {program: row}); q.av.ready(); q.tick(10);
  q.key(BACK);
  assert.equal(q.player.isOpen(), true);
  q.key(BACK);
  assert.equal(q.player.isOpen(), false);
  p.player.close();
});

test("second Back on paused live TV stops cleanly instead of leaving a dead preview, and paused time-shift askLive restores the card", async t => {
  let now = Date.UTC(2026, 10, 29, 12, 0, 30);
  t.mock.method(Date, "now", () => now);
  const reasons = [], guides = [];
  const p = setup({onGuide: item => guides.push(item.id), onReturn: () => true, onClose: (_, d) => reasons.push(d?.reason)});
  p.player.open(plain); p.av.ready(); p.tick(3);
  p.key(PLAY_PAUSE);
  assert.equal(p.card().hidden, false);
  p.key(BACK); // Dismiss paused card to corner badge.
  assert.equal(p.card().hidden, true);
  p.key(BACK); // Stop paused channel cleanly (never shrink into preview).
  assert.equal(p.player.isOpen(), false);
  assert.equal(p.player.isPreview(), false);
  assert.deepEqual(guides, []);
  assert.equal(p.timers.size, 0, "pauseTimer is cleared on close");
  // Time-shifted live paused: hides duplicate delay pill, askLive Back restores paused card, Next track works after release.
  const row = {channelId: "news", title: "Bulletin", start: now - 5 * MIN, end: now + 30 * MIN, catchup: true};
  const q = setup({guide: async () => [row]});
  const shiftable = {...plain, catchupDays: 1};
  q.player.open(shiftable); q.av.ready(); q.tick(3); await flush();
  q.key(412); await flush(); q.av.ready(); q.tick(10);
  const delayPill = q.root.querySelectorAll("span").find(n => n.className === "tvp-delay");
  assert.equal(delayPill.hidden, false);
  q.key(PLAY_PAUSE);
  assert.equal(delayPill.hidden, true, "duplicate delay pill hides while paused card/badge owns it");
  q.key(BACK); // Dismiss paused card.
  assert.equal(q.card().hidden, true);
  q.key(BACK); // Go back to live?
  assert.match(q.menu().textContent, /Go back to live\?/);
  q.key(BACK); // Keep watching restores the paused card (no hidden-element focus!).
  assert.equal(q.card().hidden, false);
  assert.equal(q.doc.activeElement, q.action("Resume"));
  // Wait past decoder release (60 s): Next track still returns to live.
  now += rules.RELEASE_MS + 1000;
  q.second();
  assert.equal(q.av.active, undefined);
  q.key(10233);
  assert.match(q.av.active, /\/news\.ts$/);
  q.player.close();
});

test("archive seeks learn AVPlay's undershoot: one correction, then later scrubs land on target", async t => {
  const start = Date.UTC(2026, 10, 29, 12, 0);
  t.mock.method(Date, "now", () => start + 20 * MIN);
  const row = {channelId: "cnn", title: "Inside Story", start, end: start + 3600000, catchup: true};
  const p = setup({guide: async () => [row]});
  // The household provider's timeshift TS: AVPlay reports success, then plays from ~34 s earlier.
  p.av.seekTo = function (target, success) { this.calls.push(["seek", target]); this.positionMs = target - 34000; success(); };
  p.player.open({kind: "live", id: "cnn", title: "World News", catchupDays: 3}, {program: row});
  p.av.ready(); p.tick(300);
  const seeks = () => p.av.calls.filter(c => Array.isArray(c)).map(c => c[1] / 1000);
  const scrub = () => { p.onTimeline(); p.key(RIGHT); [...p.timers.values()].filter(x => x.ms === 700).forEach(x => x.fn()); };
  scrub();
  assert.deepEqual(seeks(), [310]);
  p.tick(p.av.positionMs / 1000);                      // lands at 276 s
  assert.deepEqual(seeks(), [310, 344], "one corrective seek");
  p.tick(p.av.positionMs / 1000);
  assert.match(p.time(), /5:10/);
  scrub();
  assert.deepEqual(seeks(), [310, 344, 354], "later scrubs aim ahead");
  p.tick(p.av.positionMs / 1000);
  assert.equal(seeks().length, 3);
  // The next archive session on this channel (a roll, another programme) keeps what was learned…
  p.player.open({kind: "live", id: "cnn", title: "World News", catchupDays: 3}, {program: row});
  p.av.ready(); p.tick(100); scrub();
  assert.deepEqual(seeks().slice(3), [144]);
  p.tick(p.av.positionMs / 1000);
  // …another channel starts again, and a seek near the end of the response teaches nothing.
  p.player.open({kind: "live", id: "bbc", title: "BBC One", catchupDays: 3}, {program: {...row, channelId: "bbc"}});
  p.av.ready(); p.tick(100); scrub();
  assert.deepEqual(seeks().slice(4), [110]);
  p.tick(p.av.positionMs / 1000);                      // learns 34 s on this channel too
  // 20 minutes have aired: a seek aimed at the end is clamped and teaches nothing.
  p.av.seekTo = function (target, success) { this.calls.push(["seek", target]); this.positionMs = 1100000; success(); };
  p.tick(1180); p.onTimeline(); p.key(RIGHT); p.settle();
  const before = seeks().length;
  p.tick(1100);
  assert.equal(seeks().length, before, "a clamped seek near the end is not corrected");
  p.player.close();
});

test("a roll keeps the guide programme: timeline, Ends and Previous programme count from its real start", async t => {
  const start = Date.UTC(2026, 10, 29, 12, 0);
  let now = start + 10 * MIN + 30000;
  t.mock.method(Date, "now", () => now);
  const previous = {channelId: "cnn", title: "News", start: start - 30 * MIN, end: start, catchup: true};
  const row = {channelId: "cnn", title: "Inside Story", start, end: start + 3600000, catchup: true};
  const p = setup({guide: async () => [previous, row]});
  const channel = {kind: "live", id: "cnn", title: "World News", catchupDays: 3};
  p.player.open(channel); p.av.ready(); p.tick(3); await flush();
  p.key(412); await flush();                           // Start over: a live time-shift
  assert.equal(p.av.programs.at(-1).start, start);
  p.av.ready(); p.tick(60);
  now += 9 * MIN; p.tick(9 * 60);                      // roll at 12:09
  assert.equal(p.av.programs.at(-1).start, start + 9 * MIN);
  assert.match(p.root.textContent, /−10:30 behind live/, "the lag holds while the next response loads");
  p.av.ready(); p.tick(5);                             // the new response's own clock
  assert.equal(p.time(), "9:05 / 19:30", "position and length count from 12:00, not 12:09");
  // Back to the start: the archive reopens at the programme's minute and offers the real previous show.
  p.press("0"); p.settle();
  assert.equal(p.av.programs.at(-1).start, start);
  p.av.ready(); p.tick(1);
  p.onTimeline(); p.key(37); await flush();
  assert.match(p.menu().textContent, /Previous programmeWatch from .* · News/);
  p.menu().querySelectorAll("button")[0].click();
  assert.deepEqual(p.av.programs.at(-1), {start: previous.start, end: previous.end, title: "News"});
  p.player.close();
});

test("a programme from the guide keeps the plain pause: no card, no release, no behind-live", async t => {
  const yesterday = Date.UTC(2026, 10, 28, 20, 0);
  let now = yesterday + 26 * 3600000;
  t.mock.method(Date, "now", () => now);
  const row = {channelId: "cnn", title: "Late News", start: yesterday, end: yesterday + 30 * MIN, catchup: true};
  const p = setup({guide: async () => [row]});
  p.player.open({kind: "live", id: "cnn", title: "World News", catchupDays: 3}, {program: row});
  p.av.ready(); p.tick(300);
  assert.equal(p.root.querySelectorAll("span").find(n => n.className === "tvp-delay").hidden, true, "no “26:00:00 behind live”");
  p.key(PLAY_PAUSE);
  assert.equal(p.av.calls.at(-1), "pause");
  assert.equal(p.card(), undefined);
  assert.ok(p.button("Play") && !p.button("Play").hidden, "the player's own Play");
  now += 5 * MIN; [...p.timers.values()].forEach(x => x.ms === 1000 && x.fn());
  assert.equal(p.av.calls.includes("close"), false, "the decoder is held as before");
  p.key(PLAY_PAUSE);
  assert.equal(p.av.calls.at(-1), "play");
  assert.equal(p.av.requests.length, 1);
  p.player.close();
});

test("a reopen that can't happen keeps the picture, the card and the clock moving", async t => {
  const start = Date.UTC(2026, 10, 29, 12, 0);
  let now = start + 10 * MIN + 30000;
  t.mock.method(Date, "now", () => now);
  const row = {channelId: "cnn", title: "Inside Story", start, end: start + 3600000, catchup: true};
  const p = setup({guide: async () => [row]});
  // Go live on a channel hidden meanwhile: the card stays and says why.
  p.player.open(plain); p.av.ready(); p.tick(3);
  p.key(PLAY_PAUSE); p.hide(true);
  p.key(RIGHT); p.key(OK);
  assert.equal(p.card().hidden, false);
  assert.match(p.root.textContent, /Channel unavailable/);
  assert.equal(p.av.requests.length, 1);
  // A time-shift whose roll is refused keeps playing and updating instead of freezing.
  p.hide(false);
  p.player.open({kind: "live", id: "cnn", title: "World News", catchupDays: 3}, {program: row, timeshift: true});
  p.av.ready(); p.tick(60);
  p.hide(true);
  now += 9 * MIN; p.tick(9 * 60);
  assert.equal(p.av.requests.length, 2, "no reopen");
  p.tick(9 * 60 + 20);
  assert.match(p.time(), /^9:20 \//, "time updates continue");
  p.av.listener.onstreamcompleted(); await flush();
  assert.match(p.root.textContent, /Channel unavailable/);
  p.tick(9 * 60 + 21);
  assert.match(p.time(), /^9:21 \//);
  p.player.close();
});

test("Resume says when catch-up starts earlier, keys can't seek under the card, and late presses keep the buffer", async t => {
  let now = Date.UTC(2026, 10, 29, 12, 0, 40);
  t.mock.method(Date, "now", () => now);
  const row = {channelId: "cnn", title: "Inside Story", start: Date.UTC(2026, 10, 29, 11, 30), end: Date.UTC(2026, 10, 29, 12, 30), catchup: true};
  const p = setup({guide: async () => [row]});
  const channel = {kind: "live", id: "cnn", title: "World News", catchupDays: 3};
  p.player.open(channel); p.av.ready(); p.tick(3); await flush();
  p.key(PLAY_PAUSE); await flush();
  now += 40000; p.second();
  // 40 s after the pause the archive holds 11:58 but not 12:00.
  const early = format.time(Date.UTC(2026, 10, 29, 11, 58)), exact = format.time(Date.UTC(2026, 10, 29, 12, 0));
  assert.equal(p.action("Resume from " + early + " (3 min earlier)").hidden, false);
  assert.match(p.text(), new RegExp("Catch-up hasn’t recorded your pause yet. In 1:40 Resume can start at " + exact));
  now += 100000; p.second();
  assert.equal(p.action("Resume from " + exact).hidden, false);
  // Rewind and Fast-forward don't move the picture under the card.
  const requests = p.av.requests.length;
  p.key(412); p.key(417);
  assert.equal(p.av.requests.length, requests);
  assert.equal(p.card().hidden, false);
  p.player.close();
  // A press just after the 20 s hold still resumes what the card offered.
  const q = setup();
  q.player.open(plain); q.av.ready(); q.tick(3);
  q.key(PLAY_PAUSE);
  now += 19000; q.second();
  assert.match(q.text(), /Resume within 1 s/);
  now += 1800; q.key(PLAY_PAUSE);
  assert.equal(q.av.calls.at(-1), "play");
  assert.equal(q.av.requests.length, 1);
  // An error while paused releases the stream and says so.
  q.key(PLAY_PAUSE); now += 5000;
  q.av.listener.onerror("PLAYER_ERROR_CONNECTION_FAILED"); q.second();
  assert.match(q.text(), /The provider closed the paused stream, so Go live reconnects/);
  q.player.close();
});
