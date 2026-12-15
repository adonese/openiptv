const { test } = require("node:test");
const assert = require("node:assert/strict");
const format = require("../app/format.js");
const { create } = require("../app/player.js");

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
  emit(type) { this.dispatchEvent(new Event(type)); }
  querySelectorAll(tag) { return this.children.flatMap(n => (n.tag === tag ? [n] : []).concat(n.querySelectorAll(tag))); }
  querySelector(tag) { return this.querySelectorAll(tag)[0]; }
  set textContent(value) { this.valueText = value; this.children = []; }
  get textContent() { return (this.valueText || "") + this.children.map(n => n.textContent).join(""); }
}

function setup({ native = true, saved, extension = "mp4", activity, tvinfo, localStorage, viewerScope, onGuide, ...options } = {}) {
  const win = new EventTarget();
  Object.assign(win, {innerWidth: 960, innerHeight: 540});
  if (tvinfo) win.tizen = {tvinfo};
  win.localStorage = localStorage;
  const timers = new Map();
  let id = 0;
  win.setTimeout = (fn, ms) => { timers.set(++id, { fn, ms }); return id; };
  win.clearTimeout = key => timers.delete(key);
  const doc = new EventTarget();
  doc.defaultView = win;
  const videos = [];
  doc.createElement = tag => {
    const node = new Element(doc, tag);
    if (tag === "video") {
      videos.push(node);
      Object.assign(node, { readyState: 0, duration: 90, currentTime: 0,
        play() { this.plays = (this.plays || 0) + 1; return Promise.resolve(); },
        pause() { this.pauses = (this.pauses || 0) + 1; }, load() { this.loads = (this.loads || 0) + 1; },
        canPlayType() { return ""; }
      });
    }
    return node;
  };
  doc.createTextNode = str => { const t = new Element(doc, "text"); t.textContent = str; return t; };
  doc.head = doc.createElement("head");
  const root = doc.createElement("div");
  const origin = doc.createElement("button");
  origin.isConnected = true;
  origin.focus();
  let closed = 0;
  const av = {
    requests: [], seeks: [], calls: [], rects: [], positionMs: 0,
    open(url) {
      assert.equal(this.active, undefined, "old stream must be closed before opening another");
      this.active = url;
      this.requests.push(url);
      this.positionMs = 0;
    },
    setListener(listener) { this.listener = listener; },
    setDisplayRect(...args) { this.rects.push(args); },
    setDisplayMethod(value) { assert.equal(value, "PLAYER_DISPLAY_MODE_LETTER_BOX"); },
    setSilentSubtitle(hide) { this.calls.push(["subtitlesHidden", hide]); },
    prepareAsync(ready, fail) { this.ready = ready; this.fail = fail; },
    getDuration() { return 90000; }, getCurrentTime() { return this.positionMs; },
    play() { this.calls.push("play"); }, pause() { this.calls.push("pause"); },
    disableAudioStream() { this.calls.push("mute"); }, enableAudioStream() { this.calls.push("unmute"); },
    seekTo(target, success, fail) { this.seeks.push({ target, fail, success: () => { this.positionMs = target; success(); } }); },
    stop() { this.calls.push("stop"); }, close() { delete this.active; this.calls.push("close"); },
    getTotalTrackInfo() { return [{ type: "TEXT", index: 6, extra_info: '{"track_lang":"eng"}' }]; },
    getCurrentStreamInfo() { return []; }, setSelectTrack(type, index) { this.calls.push([type, index]); }
  };
  if (native) win.webapis = { avplay: av };
  const writes = [], bookmarks = new Map();
  if (saved) bookmarks.set("film", saved);
  const store = {
    progress: item => bookmarks.get(item.id),
    setProgress(item, progress) { writes.push({ id: item.id, ...progress }); bookmarks.set(item.id, progress); }
  };
  const provider = { streamUrl: (item, program) => "http://fixture.invalid/" + (program ? "archive/" : "") + item.id + "." + extension };
  const player = create({ root, provider, store, activity, viewerScope, onGuide, ...options, onClose: () => { closed++; } });
  function button(label) { return root.querySelectorAll("button").find(b => b.textContent === label); }
  function tick(seconds) { av.positionMs = seconds * 1000; av.listener.oncurrentplaytime(av.positionMs); }
  return { player, av, doc, win, root, origin, store, provider, timers, videos, writes, button, tick,
    key: (keyCode, repeat = false) => player.handleKey({ keyCode, repeat }), closed: () => closed };
}
const movie = { kind: "movie", id: "film", title: "Film" };
const live = { kind: "live", id: "channel", title: "Channel" };
const episodes = [1, 2, 3].map(i => ({ kind: "episode", id: "e" + i, title: "Episode " + i, seriesId: "show", season: i }));
const flush = () => new Promise(resolve => setImmediate(resolve));

test("live controls show the channel and wall-clock programme, ignore a late zap and refresh across a boundary", async t => {
  let at = Date.UTC(2026, 10, 28, 12, 0);
  const start = at - 30000, end = at + 30000;
  t.mock.method(Date, "now", () => at);
  const p = setup(), calls = [];
  let stale;
  p.provider.guide = item => {
    calls.push(item.id);
    if (item.id === "channel") return new Promise(resolve => { stale = resolve; });
    return [{start, end, title: "Midday report"}, {start: end, end: end + 60000, title: "Weather"}];
  };
  const news = {...live, id: "second", channelNumber: "07", image: "https://fixture.invalid/logo.png"};
  const options = {channels: [live, news]};
  p.player.open(live, options);
  p.av.ready();
  await flush();
  p.key(427);
  assert.equal(p.av.requests.length, 2, "tuning starts before the guide resolves");
  p.av.ready();
  await flush();
  stale([{start, end, title: "Wrong channel"}]);
  await flush();
  assert.deepEqual(calls, ["channel", "second"]);
  assert.equal(p.root.querySelector("img").src, news.image);
  assert.match(p.root.textContent, /07ChannelLIVEMidday report/);
  assert.ok(p.root.textContent.includes(format.range(start, end)));
  assert.ok(p.root.textContent.includes("Next " + format.time(end) + " Weather"));
  assert.doesNotMatch(p.root.textContent, /Wrong channel/);
  assert.equal(p.root.querySelector("progress").value, .5);
  assert.deepEqual(p.player.snapshot(), {id: "second", kind: "live", category: undefined, resumeLive: true});
  p.key(427); p.av.ready();
  await flush();
  assert.match(p.root.textContent, /Wrong channel/);
  p.key(428); p.av.ready();
  await flush();
  assert.match(p.root.textContent, /Midday report/);
  assert.deepEqual(calls, ["channel", "second"], "zapping back reuses each channel's guide for a minute");
  at = end;
  p.key(37); // Open the full controls.
  await flush();
  assert.equal(p.root.querySelectorAll("strong").find(n => n.className === "tvp-programme").textContent, "Weather");
  assert.equal(calls.length, 2);
  at += 60000;
  p.provider.guide = () => { calls.push("expired"); throw new Error("offline"); };
  p.key(39);
  await flush();
  assert.equal(calls.at(-1), "expired");
  assert.equal(p.root.querySelectorAll("div").find(n => n.className === "tvp-live-current").hidden, true);
  assert.ok(p.av.active);
  p.player.open(news, {program: {title: "Archive show"}});
  p.av.ready();
  assert.match(p.root.textContent, /Archive show/);
  assert.equal(p.root.querySelector("progress"), undefined);
  assert.equal(p.player.snapshot().resumeLive, false);
  p.player.close();
  assert.equal(p.player.snapshot(), null);
});

test("the live guide resizes one decoder and preserves engagement, focus and the active tune", () => {
  const full = [0, 0, 1920, 1080], mini = [1260, 140, 640, 360];
  const guides = [], frames = [], flushes = [];
  const channels = [live, {...live, id: "sport"}];
  const p = setup({onGuide: item => guides.push(item.id), activity: {
    playback: item => ({frame: () => frames.push(item.id), idle() {}}),
    flush: () => flushes.push(true)
  }});
  const classes = new Set();
  p.doc.documentElement = {classList:{toggle(name, enabled) { if (enabled) classes.add(name); else classes.delete(name); }}};
  p.player.open(live, {channels});
  p.av.ready(); p.tick(1);
  const screen = p.root.querySelector("object");
  assert.equal(screen.children.length, 0, "native AVPlay object has no HTML fallback");
  assert.equal(classes.has("tv-full-video"), true);
  p.key(10009); // Dismiss the tune banner.
  p.key(10009);
  p.origin.focus(); // Guide now owns remote focus.
  p.tick(2);
  assert.equal(p.player.isPreview(), true);
  assert.equal(classes.has("tv-full-video"), false);
  assert.deepEqual(p.av.rects, [full, mini]);
  assert.deepEqual(frames, ["channel", "channel"]);
  assert.equal(flushes.length, 0);
  p.player.selectChannel(live, {channels});
  assert.equal(p.player.isPreview(), false);
  assert.equal(p.root.querySelector("object"), screen);
  assert.equal(classes.has("tv-full-video"), true);
  assert.deepEqual(p.av.rects, [full, mini, full]);
  assert.deepEqual(p.av.calls, ["play"]);
  assert.equal(p.av.requests.length, 1);

  p.button("Guide").click();
  p.origin.focus();
  p.player.selectChannel(channels[1], {channels});
  assert.equal(p.player.isPreview(), true);
  assert.deepEqual(p.av.rects.slice(-2), [mini, mini]);
  p.av.ready(); p.tick(3);
  assert.equal(p.doc.activeElement, p.origin);
  assert.deepEqual(frames, ["channel", "channel", "sport"]);
  assert.deepEqual(p.av.requests.map(url => new URL(url).pathname), ["/channel.mp4", "/sport.mp4"]);
  assert.equal(flushes.length, 1);
  p.key(10009);
  assert.equal(p.av.active, undefined);
  assert.equal(classes.has("tv-full-video"), false);
  assert.equal(p.closed(), 1);
  assert.equal(flushes.length, 2);
  assert.deepEqual(guides, ["channel", "channel"]);
});

test("a pending native prepare uses the latest window and VOD and archive Back still close", () => {
  const p = setup({onGuide() {}});
  p.player.open(live);
  p.key(10009);
  p.key(10009);
  assert.equal(p.av.rects.length, 1);
  p.av.ready();
  assert.deepEqual(p.av.rects.at(-1), [1260, 140, 640, 360]);
  p.win.innerWidth = 1200;
  p.win.dispatchEvent(new Event("resize"));
  assert.deepEqual(p.av.rects.at(-1), [1008, 140, 512, 360]);
  p.key(10009);
  for (const [item, options] of [[movie, {}], [live, {program: {title: "Earlier"}}]]) {
    p.player.open(item, options);
    assert.equal(p.player.preview(), false);
    p.key(10009);
    assert.equal(p.player.isOpen(), false);
  }
});

test("only decoder playback frames start profile engagement; next episodes have independent discovery credit and a zap starts its own channel", () => {
  const attempts = [], flushes = [];
  const activity = {flush(options) { flushes.push(options); }, playback(item, origin) {
    const state = {id: item.id, origin, frames:0};
    attempts.push(state);
    return {frame() { state.frames++; }, idle() {}};
  }};
  const p = setup({activity});
  const origin = {kind:"series",id:"show",recommendation:{delivery_id:"served"}};
  p.player.open(episodes[0], {episodes, origin});
  p.av.ready();
  p.key(417); p.av.seeks[0].success();
  assert.equal(attempts[0].frames,0, "preparing and a completed seek do not signal watched video");
  p.tick(11); p.tick(11);
  assert.equal(attempts[0].frames,1);
  p.key(19); p.tick(12);
  assert.equal(attempts[0].frames,1);
  assert.equal(flushes.length,1, "pause submits the final checkpoint immediately");
  p.key(415);
  p.av.listener.onstreamcompleted();
  p.av.ready(); p.tick(1);
  assert.equal(attempts[1].id,episodes[1].id);
  assert.equal(attempts[1].origin,null);
  assert.equal(attempts[1].frames,1);
  const second = {...live,id:"channel-two"};
  p.player.open(live,{channels:[live,second]});
  p.av.ready(); p.tick(2); p.key(427); p.av.ready(); p.tick(2);
  assert.equal(attempts[2].id,live.id); assert.equal(attempts[2].frames,1);
  assert.equal(attempts[3].id,second.id); assert.equal(attempts[3].origin,null);
  assert.equal(attempts[3].frames,1);
  const beforeBack = flushes.length;
  p.player.close();
  assert.equal(flushes.length,beforeBack+1);
  assert.ok(flushes.every(call => call.respectBackoff));
});

test("AVPlay resumes in milliseconds, serializes remote seeks, and checkpoints pauses and Back in seconds", () => {
  const p = setup({ saved: { position: 23, duration: 90, completed: false } });
  const screenStates = [];
  p.win.webapis.appcommon = {
    AppCommonScreenSaverState: { SCREEN_SAVER_OFF: 0, SCREEN_SAVER_ON: 1 },
    setScreenSaver: state => screenStates.push(state)
  };
  p.player.open(movie);
  assert.equal(p.videos.length, 0);
  p.av.ready();
  assert.equal(p.av.calls.includes("play"),false, "seek before presenting the opening");
  assert.equal(p.av.seeks[0].target, 23000);
  p.key(19); // Pause while the resume seek is still preparing.
  p.av.seeks[0].success();
  assert.equal(p.av.calls.includes("play"),false, "a queued pause keeps the decoder in READY");
  p.key(415);
  p.tick(25);
  p.key(417);
  p.key(417);
  assert.deepEqual(p.av.seeks.map(s => s.target), [23000, 35000]);
  p.av.seeks[1].success();
  assert.equal(p.av.seeks[2].target, 45000);
  p.av.seeks[2].success();
  p.key(19);
  assert.deepEqual(p.writes.at(-1), { id: "film", position: 45, duration: 90, completed: false });
  assert.equal(p.key(10009), true); // First Back hides the paused bar.
  assert.equal(p.player.isOpen(), true);
  assert.equal(p.key(10009), true); // Second Back closes and saves.
  assert.deepEqual(p.av.calls.slice(-2), ["stop", "close"]);
  assert.equal(p.player.isOpen(), false);
  assert.equal(p.doc.activeElement, p.origin);
  assert.equal(p.closed(), 1);
  assert.deepEqual(screenStates, [0, 1], "only active playback keeps the TV awake");
  assert.equal(p.timers.size, 0);
});

test("VOD clamps a near-end checkpoint and starts at zero if the stream is shorter or has no duration", async () => {
  for (const [checkpoint,duration,target] of [[89.98,90,89000],[90,90,null],[300,90,null],[23,0,null]]) {
    const p=setup({saved:{position:checkpoint,duration:300}});
    p.av.getDuration=()=>duration*1000;
    p.player.open(movie); p.av.ready(); p.tick(0);
    p.tick(duration ? .3 : 3.1);
    if (target) { assert.equal(p.av.seeks[0].target,target); p.av.seeks[0].success(); }
    else {
      assert.equal(p.av.seeks.length,0);
      assert.match(p.root.textContent,/Playing from the beginning/);
      await flush(); p.tick(4); assert.equal(p.av.requests.length,duration ? 1 : 2);
    }
    p.player.close();
  }
});

test("a rejected initial VOD seek reopens the same copy once at zero and clears the old checkpoint floor", async () => {
  for (const failure of ["callback","native error"]) {
    const p=setup({saved:{position:43,duration:90}});
    let reject;
    p.av.seekTo=(_,ok,fail)=>{reject=fail;};
    p.player.open(movie); p.av.ready(); reject(); p.tick(.25);
    if (failure==="native error") {
      p.av.listener.onerror("seek failed");
      assert.equal(p.av.requests.length, 1);
      assert.ok(!p.av.calls.includes("stop"), "an error event doesn't settle seekTo");
    }
    reject();
    await flush();
    assert.equal(p.av.requests.length,2); assert.equal(p.av.requests[0],p.av.requests[1]);
    p.av.ready(); p.tick(7); assert.match(p.root.textContent,/Playing from the beginning/);
    p.player.close(); assert.equal(p.writes.at(-1).position,7);
  }
});

test("READY refusal hides and mutes the opening until the PLAYING seek succeeds, including embedded cues", () => {
  const p=setup({saved:{position:43,duration:90},tvinfo:{getCaptionValue:()=>"CAPTION_ON"}});
  const cover=()=>p.root.querySelectorAll("div").some(n=>n.className==="tvp-resume-cover");
  p.player.open(movie); p.av.ready();
  assert.ok(cover()); assert.equal(p.av.seeks[0].target,43000);
  assert.doesNotMatch(p.root.textContent,/0:00 \/ 1:30/);
  assert.ok(!p.av.calls.includes("play"));
  p.av.seeks[0].fail();
  assert.deepEqual(p.av.calls.filter(s=>typeof s==="string"),["mute","play"]);
  p.av.listener.onsubtitlechange(2000,"opening cue");
  assert.doesNotMatch(p.root.textContent,/opening cue/);
  p.tick(.1);
  assert.ok(cover()); assert.equal(p.av.seeks[1].target,43000);
  p.av.seeks[1].success(); p.tick(43.1);
  assert.equal(cover(),false); assert.equal(p.av.calls.filter(s=>s==="unmute").length,1);
  assert.match(p.root.textContent,/Resumed at 0:43/);
  p.av.listener.onsubtitlechange(2000,"resumed cue");
  assert.match(p.root.textContent,/resumed cue/);
  p.player.close();
});

test("Back while waiting for the silent retry stops the decoder and restores audio", () => {
  const p=setup({saved:{position:43,duration:90}});
  p.player.open(movie); p.av.ready(); p.av.seeks[0].fail(); p.player.close();
  assert.deepEqual(p.av.calls.slice(-3),["stop","unmute","close"]);
  assert.equal(p.timers.size,0); p.tick(.5); assert.equal(p.av.seeks.length,1);
});

test("a replacement waits for AVPlay's pending seek and a stale listener cannot end or play another episode", async () => {
  const p = setup();
  p.player.open(episodes[0], { episodes });
  p.av.ready();
  const old = p.av.listener;
  p.tick(12);
  p.key(417);
  p.key(10233);
  assert.equal(p.av.requests.length, 1);
  old.onstreamcompleted();
  p.av.seeks[0].success();
  await flush();
  assert.equal(p.av.requests.length, 2);
  assert.match(p.av.active, /e2\.mp4$/);
  p.av.ready();
  old.onerror();
  p.tick(90);
  p.av.listener.onstreamcompleted();
  assert.match(p.av.active, /e3\.mp4$/);
  assert.equal(p.writes.filter(w => w.id === "e2").at(-1).completed, true);
  p.av.ready();
  p.tick(90);
  p.av.listener.onstreamcompleted();
  assert.equal(p.av.active, undefined);
  assert.equal(p.writes.at(-1).completed, true);
  p.button("Replay").click();
  p.av.ready();
  assert.equal(p.av.seeks.length, 1, "replay starts at the beginning");
  p.player.close();
});

test("Back while preparing releases native ownership; late prepare/error callbacks are harmless", () => {
  const p = setup({ saved: { position: 42, duration: 90 } });
  p.player.open(movie);
  const originalReady = p.av.ready, originalListener = p.av.listener;
  p.player.close();
  p.player.open(live);
  originalReady();
  originalListener.onerror();
  assert.equal(p.av.seeks.length, 0);
  assert.equal(p.writes.length, 0);
  assert.match(p.av.active, /channel\.mp4$/);
  assert.equal(p.av.calls.includes("play"), false);
  p.av.ready();
  p.doc.visibilityState = "hidden";
  p.doc.dispatchEvent(new Event("visibilitychange"));
  assert.equal(p.av.active, undefined);
});

test("channel rocker, D-pad, and last-channel recall use the active lineup and release each stream", () => {
  const p = setup();
  const channels = ["news", "sport", "music"].map(id => ({ kind: "live", id, title: id }));
  p.player.open(channels[0], { channels });
  p.av.ready();
  p.tick(1);
  p.key(427);
  assert.match(p.av.active, /sport\.mp4$/);
  p.av.ready();
  p.tick(1);
  p.key(38); p.key(40);
  assert.match(p.av.active, /sport\.mp4$/, "browsing the strip does not tune");
  p.key(13);
  assert.match(p.av.active, /music\.mp4$/);
  p.av.fail();
  p.key(10190);
  assert.match(p.av.active, /sport\.mp4$/, "a failed tune remembers the last channel that played");
  p.av.ready();
  p.tick(1);
  p.key(428);
  assert.match(p.av.active, /news\.mp4$/);
  assert.equal(p.writes.length, 0);
  p.player.close();
});

// Samsung allows no AVPlay calls between seekTo and its own callback. Model a
// decoder that stays busy past both a buffering notification and our deadline.
function pendingSeek(p) {
  const violations = [];
  let busy = false;
  for (const [key, method] of Object.entries(p.av)) {
    if (typeof method !== "function") continue;
    p.av[key] = function (...args) {
      if (busy) violations.push(key);
      if (key === "seekTo") {
        busy = true;
        const [ms, ok, fail] = args;
        return method.call(this, ms, () => { busy = false; ok(); }, () => { busy = false; fail(); });
      }
      return method.apply(this, args);
    };
  }
  return violations;
}

test("a near-credits seek timeout leaves Back responsive without re-entering a busy TV decoder", async () => {
  const p = setup({diagnostics:() => true});
  p.av.getDuration = () => 2904128;
  p.av.getStreamingProperty = () => "7500000";
  const violations = pendingSeek(p);
  p.player.open(episodes[0], {episodes}); p.av.ready(); p.tick(2785.855);
  p.key(39);
  for (let i = 0; i < 6; ++i) p.key(39);
  p.key(13);
  assert.equal(p.av.seeks.length, 1);
  p.av.listener.onbufferingstart();
  p.av.listener.onbufferingcomplete();
  for (const ms of [1000, 20000]) [...p.timers.values()].find(t => t.ms === ms).fn();
  await flush();
  assert.deepEqual(violations, []);
  assert.equal(p.writes.at(-1).position, 2785.855, "never save a seek that did not land");
  assert.match(p.root.textContent, /seeking/i);
  p.button("Try again").click();
  assert.match(p.root.textContent, /still busy/);
  assert.equal(p.av.requests.length, 1);
  assert.equal(p.key(10009), true);
  assert.equal(p.player.isOpen(), false);
  p.av.seeks[0].success();
  assert.deepEqual(p.av.calls.slice(-2), ["stop", "close"]);
  assert.deepEqual(violations, []);
  assert.equal(p.av.requests.length, 1);
});

test("a stalled resume offers an explicit app restart and a late failure cannot restart playback", () => {
  const p = setup({saved:{position:43, duration:90}});
  let restarts = 0;
  p.win.location = {reload:() => restarts++};
  const violations = pendingSeek(p);
  p.player.open(movie); p.av.ready();
  p.av.listener.onerror("PLAYER_ERROR_SEEK_FAILED");
  p.av.listener.onstreamcompleted();
  assert.equal(p.av.requests.length, 1);
  [...p.timers.values()].find(t => t.ms === 20000).fn();
  assert.equal(restarts, 0);
  assert.equal(p.writes.at(-1).position, 43);
  assert.ok(p.button("Restart OpenIPTV"));
  p.key(40);
  p.key(13);
  assert.equal(restarts, 1);
  p.av.seeks[0].fail();
  p.av.seeks[0].fail();
  assert.deepEqual(p.av.calls.filter(c => typeof c === "string"), ["stop", "close"]);
  assert.deepEqual(violations, []);
  p.player.close();
});

test("a held fast-forward at the end makes one final safe seek and defers picture settings", () => {
  const p = setup(), modes = [], budgets = [];
  p.av.setDisplayMethod = value => modes.push(value);
  p.av.setTimeoutForBuffering = seconds => budgets.push(seconds);
  const violations = pendingSeek(p);
  p.player.open(movie); p.av.ready(); p.tick(67);
  assert.deepEqual(budgets, [10]);
  p.key(417);
  for (let i = 0; i < 25; i++) p.key(417, true);
  p.av.seeks[0].success();
  assert.equal(p.av.seeks.length, 1, "repeats only move the cursor");
  p.key(13);
  assert.equal(p.av.seeks[1].target, 89000);
  p.av.listener.onstreamcompleted();
  p.button("More").click(); p.button("Picture mode").click(); p.button("Stretch").click();
  assert.equal(modes.length, 1);
  p.av.seeks[1].success();
  assert.equal(modes.at(-1), "PLAYER_DISPLAY_MODE_FULL_SCREEN");
  p.tick(89.2); p.key(417);
  assert.equal(p.av.seeks.length, 2, "don't rewind into the final second on another forward press");
  assert.deepEqual(violations, []);
  p.player.close();
});

test("a lost seek callback reports a bounded error to the next title and a late result frees AVPlay", async () => {
  const p = setup();
  const violations = pendingSeek(p);
  p.player.open(movie);
  p.av.ready();
  p.tick(5);
  p.key(417);
  p.player.close();
  p.player.open(live);
  const watchdog = [...p.timers.values()].find(t => t.ms === 20000);
  watchdog.fn();
  await flush();
  assert.deepEqual(violations, []);
  assert.equal(p.av.requests.length, 1);
  assert.match(p.root.textContent, /seeking/i);
  p.button("Try again").click();
  await flush();
  assert.equal(p.av.requests.length, 1);
  p.av.seeks[0].success();
  assert.deepEqual(p.av.calls.slice(-2), ["stop", "close"]);
  assert.equal(p.av.requests.length, 1, "late completion cannot start a replacement on its own");
  p.button("Try again").click();
  await flush();
  assert.match(p.av.active, /channel\.mp4$/);
  assert.deepEqual(violations, []);
  p.player.close();
});

test("the timeline previews one destination and Back restores the moving picture without seeking", () => {
  const p = setup();
  p.player.open(movie); p.av.ready(); p.tick(32.2);
  const timeline = p.root.querySelector("input");
  const part = (tag, name) => p.root.querySelectorAll(tag).find(n => n.className === name);
  p.key(37); p.key(37);
  assert.equal(timeline.value, 22);
  assert.equal(timeline.attributes["aria-valuetext"], "0:22 of 1:30");
  assert.equal(part("strong", "tvp-destination").textContent, "0:22");
  assert.equal(part("span", "tvp-delta").textContent, "−0:10");
  assert.equal(part("div", "tvp-ghost").hidden, false);
  p.tick(34.4);
  assert.equal(timeline.value, 22, "clock ticks cannot move a preview");
  p.key(10009);
  assert.equal(timeline.value, 34);
  assert.equal(part("div", "tvp-ghost").hidden, true);
  assert.equal(part("span", "tvp-time").textContent, "0:34 / 1:30");
  assert.equal(p.doc.activeElement, timeline);
  assert.equal(p.av.seeks.length, 0);
  p.player.close();
});

test("Up Next waits for a confirmed landing and a rejected seek restores the old frame", () => {
  const p = setup(), violations = pendingSeek(p);
  p.player.open(episodes[0], {episodes}); p.av.ready(); p.tick(58);
  const pending = p.root.querySelectorAll("span").find(n => n.className === "tvp-seeking");
  const card = p.button("Watch credits").parent;
  p.key(39); p.key(39); p.key(13);
  p.av.listener.onbufferingstart();
  p.av.listener.onbufferingcomplete();
  assert.equal(pending.hidden, false);
  assert.equal(card.hidden, true);
  p.av.seeks[0].fail();
  assert.equal(pending.hidden, true);
  assert.equal(p.root.querySelector("input").value, 58);
  assert.equal(card.hidden, true);
  p.key(39); p.key(13);
  assert.equal(p.av.seeks[1].target, 68000);
  assert.equal(card.hidden, true);
  p.av.seeks[1].success();
  assert.equal(pending.hidden, true);
  assert.equal(card.hidden, false);
  assert.ok(p.button("Play now (10)"));
  assert.deepEqual(violations, []);
  p.player.close();
});

test("a pending seek cannot steal focus back or start a second watchdog on a pause/play burst", () => {
  const p = setup(), violations = pendingSeek(p);
  p.player.open(movie); p.av.ready(); p.tick(28);
  const panel = p.root.querySelectorAll("div").find(n => n.className === "tvp-panel");
  p.key(39); p.key(39); p.key(13);
  p.key(19); p.key(415);
  assert.equal([...p.timers.values()].filter(t => t.ms === 20000).length, 1);
  p.key(10009);
  p.av.listener.onbufferingstart(); p.av.listener.onbufferingcomplete();
  p.av.seeks[0].success();
  assert.equal(panel.hidden, true);
  assert.equal(p.doc.activeElement, p.root);
  assert.deepEqual(violations, []);
  p.player.close();
  assert.equal(p.writes.at(-1).position, 38);
});

test("live and catch-up never write VOD progress, and only the archive is seekable", () => {
  const p = setup();
  p.player.open(live);
  p.av.ready();
  p.tick(20);
  p.key(417);
  assert.equal(p.av.seeks.length, 0);
  p.player.open(live, { program: { title: "Replay", start: 0, end: 90000 } });
  assert.match(p.av.active, /archive/);
  p.av.ready();
  p.tick(20);
  p.key(417);
  assert.equal(p.av.seeks[0].target, 30000);
  p.av.seeks[0].success();
  p.av.listener.onstreamcompleted();
  p.player.close();
  assert.equal(p.writes.length, 0);
});

test("track selection uses native track IDs and Back dismisses the tracks first", () => {
  const p = setup();
  p.player.open(movie);
  p.av.ready();
  p.button("Audio & subtitles").click();
  p.button("English").click();
  assert.ok(p.av.calls.some(c => c[0] === "TEXT" && c[1] === 6));
  assert.ok(p.av.calls.some(c => c[0] === "subtitlesHidden" && c[1] === false));
  p.button("Audio & subtitles").click();
  assert.equal(p.key(10009), true);
  assert.equal(p.player.isOpen(), true);
  assert.equal(p.doc.activeElement, p.button("Audio & subtitles"));
  p.player.close();
});

test("terminal and stalled playback expose retry and never put a stream address in the UI", () => {
  const p = setup();
  p.provider.streamUrl = () => "https://fixture.invalid/private/password/film.mkv";
  p.player.open(movie);
  [...p.timers.values()].find(t => t.ms === 20000).fn();
  assert.ok(!p.av.active);
  assert.equal(p.button("Try again"), undefined);
  [...p.timers.values()].find(t => t.ms === 350).fn();
  assert.equal(p.av.requests.length, 2);
  p.av.fail("NETWORK");
  assert.equal(p.doc.activeElement, p.button("Try again"));
  assert.doesNotMatch(p.root.textContent, /fixture\.invalid|password/);
  p.button("Try again").click();
  p.av.fail(new Error("https://fixture.invalid/private/password/film.mkv"));
  assert.doesNotMatch(p.root.textContent, /fixture\.invalid|password/);
  p.player.close();
});

test("HTML fallback resumes once, checkpoints and releases media on pagehide", async () => {
  let frames = 0;
  const activity = {playback: () => ({frame() { frames++; }, idle() {}})};
  const p = setup({ native: false, activity, saved: { position: 12, duration: 90 } });
  p.player.open(movie);
  const video = p.videos[0];
  assert.ok(video.src);
  video.readyState = 1;
  video.emit("loadedmetadata");
  assert.equal(video.currentTime, 12);
  video.currentTime = 22;
  video.emit("loadedmetadata");
  assert.equal(video.currentTime, 22);
  video.emit("playing");
  video.emit("timeupdate");
  assert.equal(frames, 0, "metadata alone does not count as a play");
  video.readyState = 3;
  video.seeking = true;
  video.emit("timeupdate");
  assert.equal(frames, 0);
  video.seeking = false;
  video.emit("timeupdate");
  video.emit("timeupdate");
  assert.equal(frames, 1);
  p.win.dispatchEvent(new Event("pagehide"));
  video.emit("error");
  await flush();
  assert.equal(video.src, undefined);
  assert.equal(video.loads, 1);
  assert.equal(p.writes.at(-1).position, 22);
  assert.equal(p.closed(), 1);
});

test("late buffering and playing after Skip keep the controls hidden when Back already dismissed them", () => {
  const p = setup({native:false});
  const item = {...episodes[0], segments:[{type:"intro", start:0, end:8}]};
  p.player.open(item);
  const video = p.videos[0];
  video.readyState = 3;
  video.duration = 12;
  video.currentTime = 1;
  video.emit("loadedmetadata"); video.emit("playing"); video.emit("timeupdate");
  p.button("Skip intro").click();
  assert.equal(video.currentTime, 8);
  p.key(10009);
  const panel = p.root.querySelectorAll("div").find(n => n.className === "tvp-panel");
  const chip = p.root.querySelectorAll("p").find(n => n.className === "tvp-stall");
  assert.equal(panel.hidden, true);
  video.emit("waiting");
  assert.equal(panel.hidden, true);
  assert.equal(chip.hidden, true);
  [...p.timers.values()].find(t => t.ms === 1600).fn();
  assert.equal(chip.hidden, false);
  video.emit("canplay"); video.emit("playing");
  assert.equal(chip.hidden, true);
  assert.equal(panel.hidden, true);
  p.key(10009);
  assert.equal(p.player.isOpen(), false);
});

test("browser HLS uses the packaged library, including extensionless playlists, and cancels pending starts", async () => {
  const p = setup({ native: false });
  const stream = { ...live, extension: "m3u8" };
  p.provider.streamUrl = () => "http://fixture.invalid/playlist.php?key=fixture";
  p.player.open(stream);
  const script = p.doc.head.querySelector("script");
  assert.equal(script.src, "vendor/hls.js");
  p.player.close();
  const calls = [];
  p.win.Hls = class {
    static Events = { ERROR: "error", MANIFEST_PARSED: "manifest" };
    static isSupported() { return true; }
    on(event, fn) { this[event] = fn; }
    attachMedia() { calls.push("attach"); }
    loadSource() { calls.push("load"); this.manifest(); }
    destroy() { calls.push("destroy"); }
  };
  script.onload();
  await flush();
  assert.deepEqual(calls, []);
  p.player.open(stream);
  await flush();
  assert.deepEqual(calls, ["attach", "load"]);
  p.player.close();
  assert.deepEqual(calls, ["attach", "load", "destroy"]);
});

test("a fatal HLS refusal stops on 403 and a server outage retries on the same channel", async () => {
  const p = setup({native: false, extension: "m3u8"});
  let fail;
  p.win.Hls = class {
    static Events = {ERROR: "error", MANIFEST_PARSED: "manifest"};
    static isSupported() { return true; }
    on(event, fn) { if (event === "error") fail = fn; }
    attachMedia() {}
    loadSource() {}
    destroy() {}
  };
  p.player.open(live);
  await flush();
  fail("error", {fatal: true, response: {code: 503}});
  const retry = [...p.timers.values()].find(t => t.ms === 350);
  assert.ok(retry);
  retry.fn(); await flush();
  fail("error", {fatal: false, response: {code: 403}});
  assert.equal(p.button("Try again"), undefined, "the HLS loader handles recoverable events itself");
  fail("error", {fatal: true, response: {code: 403, url: "https://fixture.invalid/private/token"}});
  assert.ok(p.button("Try again"), "a confirmed denial does not loop through all six reconnects");
  assert.doesNotMatch(p.root.textContent, /fixture.invalid|private|token/);
  p.player.close();
});

test("live channel digits commit on OK or timeout and survive misses without retuning", () => {
  const p = setup();
  const channels = [live, {...live, id: "news", channelNumber: "0012"}, {...live, id: "sports", channelNumber: 7}];
  const digit = (key, repeat = false) => p.player.handleKey({key, repeat});
  const entry = () => p.root.children.find(el => el.className === "tvp-channel-entry");
  const timeout = ms => [...p.timers.values()].find(t => t.ms === ms);
  p.player.open(live, {channels});
  p.av.ready(); p.tick(1);
  digit("1"); digit("1", true); digit("2");
  assert.equal(entry().textContent, "12");
  assert.equal(p.av.requests.length, 1);
  p.key(13);
  assert.match(p.av.active, /news\.mp4$/);
  assert.equal(entry().hidden, true);
  p.av.ready(); p.tick(1);
  digit("7"); timeout(1500).fn();
  assert.match(p.av.active, /sports\.mp4$/);
  p.av.ready(); p.tick(1);
  p.key(10190);
  assert.match(p.av.active, /news\.mp4$/, "last-channel recall follows a numeric tune");
  const count = p.av.requests.length;
  digit("1"); digit("2"); digit("3"); p.key(13);
  assert.equal(entry().textContent, "No channel 123");
  assert.equal(p.av.requests.length, count);
  timeout(2000).fn();
  assert.equal(entry().hidden, true);

  digit("7"); p.key(10009);
  assert.equal(entry().hidden, true);
  assert.equal(p.player.isOpen(), true);
  assert.equal(timeout(1500), undefined);
  digit("7");
  const stale = timeout(1500);
  p.player.open(live, {channels, program: {title: "Archive"}});
  stale.fn();
  assert.match(p.av.active, /archive/);
  assert.equal(digit("7"), false);
  p.player.open(movie);
  assert.equal(digit("7"), false);
  p.player.close();
});

test("caption defaults follow TV settings; explicit language and Off survive relaunch per viewer", () => {
  const db = new Map();
  const localStorage = {getItem: k => db.get(k), setItem: (k, v) => db.set(k, v)};
  const settings = {tv: "CAPTION_ON"};
  const tvinfo = {getCaptionValue(key) { assert.equal(key, "CAPTION_ONOFF_KEY"); return settings.tv; }};
  function viewer(viewerScope, tracks) {
    const p = setup({localStorage, tvinfo, viewerScope});
    p.av.getTotalTrackInfo = () => tracks.map(([index, language]) =>
      ({type: "TEXT", index, extra_info: JSON.stringify({track_lang: language})}));
    p.player.open(movie);
    p.av.ready();
    return p;
  }
  const first = viewer("alice", [[2, "eng"], [7, "fra"]]);
  assert.ok(first.av.calls.some(call => call[0] === "TEXT" && call[1] === 2));
  first.button("Audio & subtitles").click();
  first.button("French").click();
  first.player.close();

  settings.tv = "CAPTION_OFF";
  const again = viewer("alice", [[3, "en"], [12, "fr"]]);
  assert.ok(again.av.calls.some(call => call[0] === "TEXT" && call[1] === 12));
  again.button("Audio & subtitles").click();
  again.button("Off").click();
  again.player.close();

  settings.tv = "CAPTION_ON";
  const off = viewer("alice", [[4, "fr"]]);
  assert.ok(!off.av.calls.some(call => call[0] === "subtitlesHidden" && call[1] === false));
  off.player.close();
  const other = viewer("bob", [[11, "de"]]);
  assert.ok(other.av.calls.some(call => call[0] === "TEXT" && call[1] === 11));
  other.player.close();
  assert.equal(db.size, 1);
});

test("the HTML player restores caption language when the preferred text track arrives late", () => {
  const db = new Map(), localStorage = {getItem: k => db.get(k), setItem: (k, v) => db.set(k, v)};
  const native = setup({localStorage});
  native.player.open(movie); native.av.ready();
  native.button("Audio & subtitles").click(); native.button("English").click(); native.player.close();
  const p = setup({native: false, localStorage});
  const createElement = p.doc.createElement;
  p.doc.createElement = tag => {
    const el = createElement(tag);
    if (tag === "video") {
      el.textTracks = new EventTarget();
      el.textTracks.length = 0;
    }
    return el;
  };
  p.player.open(movie);
  const video = p.videos[0], tracks = video.textTracks;
  video.readyState = 3;
  video.emit("loadedmetadata"); video.emit("playing");
  function add(language) {
    tracks[tracks.length++] = {kind: "subtitles", language, mode: "disabled"};
    tracks.dispatchEvent(new Event("addtrack"));
  }
  add("de");
  assert.equal(tracks[0].mode, "showing");
  add("en");
  assert.equal(tracks[0].mode, "disabled");
  assert.equal(tracks[1].mode, "showing");
  p.player.close();
  add("fr");
  assert.equal(tracks[2].mode, "disabled");
});

test("late tracks and restricted TV or storage APIs leave playback usable", () => {
  const p = setup({tvinfo: {getCaptionValue: () => "CAPTION_ON"}});
  p.av.getTotalTrackInfo = () => [];
  const realNow = Date.now;
  const start = realNow();
  try {
    Date.now = () => start;
    p.player.open(live); p.av.ready();
    p.av.getTotalTrackInfo = () => [{type: "TEXT", index: 14, extra_info: '{"language":"ar"}'}];
    Date.now = () => start + 2000;
    p.tick(2);
    assert.ok(p.av.calls.some(call => call[0] === "TEXT" && call[1] === 14));
  } finally { Date.now = realNow; p.player.close(); }
  const blocked = () => { throw new Error("unavailable"); };
  const q = setup({tvinfo: {getCaptionValue: blocked}, localStorage: {getItem: blocked, setItem: blocked}});
  q.player.open(movie); q.av.ready();
  q.button("Audio & subtitles").click(); q.button("English").click();
  assert.ok(q.player.isOpen());
  q.player.close();
});

test("the player finalizes actual frame time before auto-next, failure and suspend; only meaningful ends offer rating", async t => {
  const api = require("../app/profile-activity.js");
  const data = new Map(), events = [];
  const storage = {get length() {return data.size;}, key:i=>[...data.keys()][i], getItem:k=>data.get(k),
    setItem:(k,v)=>data.set(k,v), removeItem:k=>data.delete(k)};
  const session = {status:()=>({scope:"viewer"}), async catalog(path,{body}) {
    const rows = body.recommendation_events || [];
    events.push(...rows);
    return {results:rows.map(row=>({event_id:row.event_id,kind:"recommendation_event",accepted:true,state_applied:true}))};
  }};
  const app = api.create({storage,session,scope:"viewer",providerId:"source",
    identify:item=>({...item,catalogId:"1:"+item.kind+":"+item.id,accountScope:"viewer",accountProviderId:"source"})});
  t.after(()=>app.close());
  const p = setup({activity:app}); let now = 0;
  p.win.performance = {now:()=>now};
  const watch = () => { p.av.ready(); for(let i=1;i<=34;i++) {now+=1000; p.tick(i);} };
  const flush = async () => { await new Promise(setImmediate); while(app.pending()) await app.flush(); };
  const origin = {kind:"series",id:"show",recommendation:{item_id:"card",media_id:"1:series:show",delivery_id:"served",offer_id:"series-offer"}};
  const items = episodes.slice(0,2).map(i=>({...i,seriesId:"show"}));
  p.player.open(items[0],{episodes:items,origin}); watch();
  const previous = p.av.listener; previous.onstreamcompleted(); previous.onstreamcompleted();
  assert.equal(p.button("Loved it"),undefined, "an episode with a next one in the season asks nothing");
  watch(); const last = p.av.listener; last.onstreamcompleted(); last.onstreamcompleted();
  // The end asks once, under Replay, which keeps focus; Down reaches the choices, Up returns.
  const loved = p.button("Loved it");
  assert.ok(loved); assert.equal(p.doc.activeElement,p.button("Replay"));
  assert.match(p.root.textContent, /How’s this show\?Loved itLiked itNot for me/);
  p.key(40); assert.equal(p.doc.activeElement,loved);
  p.key(13); assert.equal(loved.attributes["aria-pressed"],"true");
  assert.match(p.root.textContent, /Thanks, your picks will follow this/);
  p.key(38); assert.equal(p.doc.activeElement,p.button("Replay"));
  p.player.open(movie); p.av.fail(); p.av.listener.onerror();
  p.player.open(movie); watch(); p.doc.visibilityState="hidden"; p.doc.dispatchEvent(new Event("visibilitychange"));
  await flush();
  const completions = events.filter(e=>e.event_type==="completion");
  assert.equal(completions.length,2); assert.equal(completions[0].delivery_id,"served");
  assert.equal(completions[0].offer_id,undefined); assert.equal(completions[1].delivery_id,undefined);
  assert.equal(completions[0].engaged_ms,33000);
  assert.equal(events.filter(e=>e.event_type==="playback_failure").length,1);
  assert.equal(events.filter(e=>e.event_type==="loved_it")[0].media_id,"1:series:show");
  assert.equal(events.filter(e=>e.event_type==="loved_it")[0].surface,"player_end");
  assert.equal(events.filter(e=>e.media_id==="1:movie:film" && e.event_type==="progress").length,1);
  assert.ok(p.writes.some(w=>w.completed && w.id===items[0].id));

  // Both paths on the new credits card can finish before the decoder's natural-end callback.
  p.doc.visibilityState = "visible";
  for (const [mode, finalSecond] of [["countdown",70], ["play-now",61]]) {
    p.player.open(items[0], {episodes:items,origin,startOver:true}); p.av.ready();
    const listener = p.av.listener;
    for (let i=1;i<=finalSecond;i++) { now+=1000; p.tick(i); }
    if (mode === "play-now") p.button("Play now (9)").click();
    listener.onstreamcompleted();
    assert.match(p.av.active, /e2/);
    p.player.close();
    await flush();
    const terminal = events.filter(e=>e.event_type==="completion").at(-1);
    assert.equal(terminal.media_id,"1:episode:e1");
    assert.equal(terminal.position_ms,finalSecond*1000);
    assert.equal(terminal.engaged_ms,(finalSecond-1)*1000);
    assert.equal(terminal.delivery_id,"served");
  }
  assert.equal(events.filter(e=>e.event_type==="completion").length,4);
});

test("the passive banner survives zaps, expires during prepare and opens a text-only nine-channel strip", async () => {
  const list = Array.from({length: 15}, (_, i) => ({...live, id:String(i), title:"Station " + i, channelNumber:i + 1}));
  const batches = [], details = [];
  const p = setup({nowNext: async items => {
    batches.push(items.map(i => i.id));
    const now = Date.now();
    return new Map(items.map(i => [i.id, {now:{title:"Airing " + i.id, start:now - 1000, end:now + 60_000}}]));
  }, onDetails: item => details.push([item.id, p.av.active])});
  const el = name => p.root.querySelectorAll("div").find(n => n.className === name);
  const timer = ms => [...p.timers.values()].find(t => t.ms === ms).fn();
  p.player.open(list[4], {channels:list});
  const panel = el("tvp-panel");
  await flush();
  assert.deepEqual(batches, [["4", "2", "3", "5", "6"]]);
  timer(4000);
  assert.equal(panel.hidden, true, "startup latency cannot extend the banner");
  p.av.ready(); p.tick(1);
  assert.equal(panel.hidden, true);
  p.key(13);
  assert.equal(p.doc.activeElement.textContent, "Pause", "OK with nothing on screen offers Pause");
  p.key(40);
  const strip = p.root.querySelectorAll("section").find(n => n.className === "tvp-strip");
  assert.equal(strip.hidden, false);
  assert.equal(strip.querySelectorAll("button").filter(b => b.className.includes("tvp-strip-row")).length, 9);
  p.key(40); p.key(40); p.key(39);
  await flush();
  assert.match(strip.textContent, /Airing 6/);
  p.key(10009);
  assert.deepEqual(p.av.rects, [[0,0,1920,1080]]);
  assert.equal(p.av.requests.length, 1);
  p.key(13); await flush();
  assert.equal(el("tvp-panel"), panel);
  assert.equal(panel.hidden, false);
  assert.match(p.av.active, /\/6\.mp4$/);
  timer(3000);
  assert.equal(strip.hidden, true);
  p.key(37);
  assert.equal(p.doc.activeElement.textContent, "Channels");
  p.button("Channel details").click();
  assert.deepEqual(details, [["6", undefined]]);
  assert.equal(p.player.isOpen(), false);
});

test("personal numbers take precedence, cached full-list hits tune and stale number resolutions are ignored", async () => {
  const other = {...live, id:"cached", channelNumber:87}, favorite = {...live, id:"favorite"};
  let release;
  const calls = [];
  const p = setup({cachedChannel(n) {
    calls.push(n);
    return n === "87" ? Promise.resolve(other) : new Promise(r => { release = r; });
  }});
  p.store.numberedChannels = () => [{number:2, item:favorite}];
  const enter = n => { for (const key of n) p.player.handleKey({key}); p.key(13); };
  p.player.open(live, {channels:[live, {...other, id:"provider-two", channelNumber:2}]});
  enter("2");
  assert.match(p.av.active, /favorite/);
  enter("87"); await flush();
  assert.match(p.av.active, /cached/);
  enter("3"); enter("2"); release(other); await flush();
  assert.match(p.av.active, /favorite/);
  assert.deepEqual(calls, ["87","3"]);
  p.player.close();
});

test("episode segments follow the decoder clock, skip in milliseconds, and can be cancelled through Watch credits", async () => {
  const p = setup({segments: async () => [
    {type:"INTRO",start_ms:5000,end_ms:12000}, {type:"CREDITS",start_ms:50000,end_ms:89000},
    {type:"INTRO",start_ms:-1,end_ms:99000}
  ]});
  p.player.open(episodes[0], {episodes});
  p.av.ready(); await flush(); p.tick(5);
  const skip = p.button("Skip intro");
  assert.equal(skip.hidden, false);
  p.key(13); assert.equal(p.av.seeks.at(-1).target,12000);
  p.av.seeks.at(-1).success(); assert.equal(skip.hidden, true);
  p.tick(50);
  assert.equal(p.doc.activeElement.textContent, "Play now (10)");
  p.tick(52); assert.equal(p.button("Play now (8)"), p.doc.activeElement);
  p.key(19); p.tick(55); p.key(415); p.tick(56);
  assert.ok(p.button("Play now (8)"));
  p.key(40); p.key(13);
  assert.equal(p.button("Watch credits").parent.hidden, true);
  p.tick(73); p.av.listener.onstreamcompleted();
  assert.equal(p.av.requests.length, 1);
  assert.equal(p.doc.activeElement, p.button("Next episode"));
  p.key(13); assert.match(p.av.active, /e2\.mp4$/);
  p.player.close();
});

test("leaving in verified credits saves completion and the queued episode without advancing playback", async () => {
  const p = setup({segments: async () => [{type:"CREDITS", start_ms:1950000, end_ms:2390000}]});
  p.av.getDuration = () => 2400000;
  const saved = [];
  p.store.setProgress = (item, progress, next) => saved.push([item.id, progress, next?.id]);
  p.player.open(episodes[0], {episodes});
  p.av.ready();
  await flush();
  p.tick(1949);
  p.key(19);
  assert.equal(saved.at(-1)[1].completed, false);
  p.key(415);
  p.tick(1950);
  p.player.close();
  assert.deepEqual(saved.at(-1), ["e1", {position:1950, duration:2400, completed:true}, "e2"]);
  assert.equal(p.av.requests.length, 1);
});

test("Back hides the fallback next card while autoplay continues and an obsolete segment read cannot paint another episode", async () => {
  let resolve;
  const p = setup({segments: item => item.id === "e1" ? new Promise(r => { resolve = r; }) : []});
  p.player.open(episodes[0], {episodes}); p.av.ready(); await flush();
  p.tick(60); p.key(10009); p.tick(65); p.tick(70);
  assert.match(p.av.active, /e2\.mp4$/);
  assert.deepEqual(p.writes.at(-1), {id:"e1",position:90,duration:90,completed:true});
  resolve([{type:"INTRO",start_ms:1000,end_ms:12000}]); await flush();
  p.av.ready(); p.tick(5);
  assert.equal(p.button("Skip intro"), undefined);
  p.player.close();
});

test("sleep persists across a tune, can be cancelled in the last minute and closes an episode before autoplay", t => {
  let now = Date.UTC(2026, 9, 1);
  t.mock.method(Date, "now", () => now);
  const p = setup();
  const tickTimer = () => [...p.timers.values()].find(t => t.ms === 1000).fn();
  p.player.open(live, {channels:[live,{...live,id:"other"}]}); p.av.ready(); p.tick(1);
  p.key(37); p.button("More").click(); p.button("Sleep timer").click(); p.button("30 minutes").click();
  p.key(427); p.av.ready();
  now += 29 * 60000 + 45000; tickTimer();
  assert.ok(p.button("Sleeping in 15 s · OK to keep watching"));
  p.key(13); p.button("More").click(); assert.ok(p.button("Sleep timer"));
  p.player.open(episodes[0], {episodes}); p.av.ready();
  p.button("More").click(); p.button("Sleep timer").click(); p.button("End of episode").click();
  p.tick(70); tickTimer();
  assert.ok(p.button("Sleeping in 20 s · OK to keep watching"));
  assert.equal(p.button("Watch credits").parent.hidden, true);
  p.av.listener.onstreamcompleted();
  assert.equal(p.player.isOpen(), false); assert.equal(p.writes.at(-1).completed, true);
  p.player.open(movie); p.av.ready(); p.tick(18);
  p.button("More").click(); p.button("Sleep timer").click(); p.button("60 minutes").click();
  now += 3600000; tickTimer();
  assert.equal(p.av.active, undefined);
  assert.equal(p.writes.at(-1).position, 18);
  assert.equal(p.timers.size, 0);
});

test("channel cursor updates only the active option, reuses one edge slot and defers the entering channel's guide", async () => {
  const items = Array.from({length:30}, (_, i) => ({...live, id:String(16289+i), channelNumber:String(i+1),
    title:String(16289+i) + " Raw station", displayTitle:"Station " + (i+1)}));
  const reads = [];
  const p = setup({nowNext:async rows => { reads.push(...rows.map(row => row.id)); return new Map(); }});
  p.player.open(items[4], {channels:items});
  p.av.ready(); p.key(40);
  await flush();
  const list = p.doc.activeElement, rows = [...list.children];
  assert.equal(list.attributes.role, "listbox");
  const rowAt = index => list.children.find(row => row.index === index);
  assert.equal(rowAt(4).nameLine.textContent, "5  Station 5");
  const initial = reads.length;
  for (let i=0; i<40; i++) p.key(i%2 ? 38 : 40, i>0);
  assert.equal(list.attributes["aria-activedescendant"], rowAt(4).id);
  for (let i=0; i<4; i++) p.key(40, true);
  assert.deepEqual(list.children, rows);
  assert.equal(rowAt(8).attributes["aria-selected"], "true");
  assert.equal(rowAt(4).attributes["aria-current"], "true");
  p.key(40, true);
  assert.equal(list.children.at(-1), rows[0]);
  assert.deepEqual(list.children.slice(0,8), rows.slice(1));
  assert.equal(rowAt(9).nameLine.textContent, "10  Station 10");
  await flush();
  assert.equal(reads.length, initial);
  [...p.timers.values()].find(timer => timer.ms === 100).fn();
  await flush();
  assert.deepEqual(reads.slice(initial), [items[9].id]);
  assert.equal(p.doc.activeElement, list);
  assert.equal(p.av.requests.length, 1);
});

test("AVPlay renders the selected observed track and Off, seek and replacement drop stale cues", async () => {
  const p = setup();
  const lines = () => p.root.querySelectorAll("p").filter(n=>n.className === "tvs-line").map(n=>n.textContent);
  p.av.getTotalTrackInfo = () => [{type:"TEXT",index:7}, {type:"TEXT",index:12}];
  p.player.open({...movie,subtitleTracks:[{language:"ar"},{language:""}]});
  const old = p.av.listener;
  old.onsubtitlechange("2500","too early");
  p.av.ready(); p.tick(2);
  p.button("Audio & subtitles").click();
  assert.ok(p.button("Subtitle 2"));
  p.button("Arabic").click();
  old.onsubtitlechange("2500","مرحبا<br>ثانية\r\u0000");
  assert.deepEqual(lines(), ["مرحبا","ثانية"]);
  p.button("Off").click();
  old.onsubtitlechange("2500","muted");
  assert.deepEqual(lines(), []);
  assert.ok(!p.av.calls.some(c=> Array.isArray(c) && (c[0]==="TEXT" && c[1]===-1 || c[0]==="subtitlesHidden" && c[1])));
  p.button("Subtitle 2").click(); p.button("Done").click();
  old.onsubtitlechange("2500","active");
  p.key(417);
  old.onsubtitlechange("2500","while seeking");
  assert.deepEqual(lines(), []);
  p.av.seeks.at(-1).success();
  p.player.open(episodes[0]);
  old.onsubtitlechange("2500","old episode");
  assert.deepEqual(lines(), []);
});

test("saved translated SubRip restores its delay, syncs file-only timing, and respects a later manual Off", async () => {
  const subtitleAPI = require("../app/subtitle-feed.js");
  const file = {id:"a".repeat(32), status:"complete", targetLanguage:"ar", sourceFileId:19, label:"Arabic"};
  const selected = subtitleAPI.selectionForTranslation(file);
  const writes = [];
  let resolveFile;
  const feed = {preference:async (mediaId, follow) => follow && ({mediaId, inheritedFrom:"1:movie:other", selection:selected, delayMs:1000}),
    translations:async () => [file], content:() => new Promise(resolve => { resolveFile = resolve; }),
    savePreference:async (...args) => writes.push(args)};
  const p = setup({subtitleFeed:feed, catalogId:()=>"1:movie:film"});
  const srt = "1\n00:00:01,000 --> 00:00:03,000\nSaved cue";
  const lines = () => p.root.querySelectorAll("p").filter(n=>n.className === "tvs-line").map(n=>n.textContent);
  p.player.open(movie); await flush();
  resolveFile(srt); await flush(); p.av.ready(); p.tick(1.4);
  assert.deepEqual(lines(), []);
  p.tick(2.1); assert.deepEqual(lines(), ["Saved cue"]);
  assert.deepEqual(writes, [], "playing with another edition’s file does not save an explicit choice");
  p.button("Audio & subtitles").click(); await flush();
  p.button("Timing").click(); p.button("Later by 0.5 s").click(); await flush();
  assert.deepEqual(writes.at(-1), ["1:movie:film",selected,1500]);
  p.button("Subtitles").click(); p.button("Arabic · saved translation").click();
  p.button("Off").click(); resolveFile(srt); await flush(); p.tick(2.8);
  assert.deepEqual(lines(), []);
  assert.deepEqual(writes.at(-1), ["1:movie:film",{kind:"OFF"},0]);
  p.button("Timing").click();
  assert.equal(p.button("Later by 0.5 s"), undefined);
});

test("held VOD scrubbing never pauses, commits a single accelerated seek and cancels digit jumps on Back", () => {
  const p = setup();
  let now=0;
  p.win.performance = {now:()=>now};
  p.av.getDuration = () => 900000;
  p.player.open(episodes[0], {episodes}); p.av.ready(); p.tick(120);
  const pauses = () => p.av.calls.filter(c=>c==="pause").length, plays = () => p.av.calls.filter(c=>c==="play").length;
  p.key(39);
  assert.equal(p.doc.activeElement, p.root.querySelector("input"), "the first ▶ only shows the timeline");
  p.key(39); now=1100; p.key(39,true); now=2600; p.key(39,true); now=4100; p.key(39,true);
  assert.equal(p.av.seeks.length, 0);
  assert.equal(pauses(), 0, "the picture keeps playing under the cursor");
  p.tick(130); p.key(13);
  assert.deepEqual(p.av.seeks.map(v=>v.target), [520000]);
  p.av.seeks[0].success();
  assert.deepEqual([pauses(), plays()], [0, 1]);
  p.player.handleKey({key:"9"}); p.key(10009);
  assert.equal(p.av.seeks.length, 1);
  p.key(19);
  p.player.handleKey({key:"3"});
  [...p.timers.values()].find(timer=>timer.ms===700).fn();
  assert.equal(p.av.seeks[1].target, 270000);
  p.av.seeks[1].success();
  assert.deepEqual([pauses(), plays()], [1, 1], "a paused title stays paused through a jump");
});

// ---------------------------------------------------------------- film and episode controls (flow audit F2)

const hideControls = p => [...p.timers.values()].filter(t => t.ms === 5000).forEach(t => t.fn());
const nativePauses = p => p.av.calls.filter(c => c === "pause").length;
const pausedMark = p => p.root.querySelectorAll("div").find(n => n.className === "tvp-held");

test("arrows never pause a film: the first ◀▶ only shows the timeline, and ◀▶ there seek 10 s while it plays", () => {
  const p = setup();
  p.player.open(movie); p.av.ready(); p.tick(42);
  hideControls(p);
  const panel = p.root.querySelectorAll("div").find(n => n.className === "tvp-panel"), timeline = p.root.querySelector("input");
  assert.equal(panel.hidden, true);
  assert.equal(p.doc.activeElement, p.root);
  p.key(39);
  assert.deepEqual([panel.hidden, p.doc.activeElement, p.av.seeks.length, p.timers.size > 0], [false, timeline, 0, true]);
  p.key(39); [...p.timers.values()].filter(t => t.ms === 700).forEach(t => t.fn());
  assert.deepEqual(p.av.seeks.map(v => v.target), [52000]);
  p.av.seeks[0].success();
  p.key(37); p.key(37); [...p.timers.values()].filter(t => t.ms === 700).forEach(t => t.fn());
  assert.deepEqual(p.av.seeks.map(v => v.target), [52000, 32000]);
  p.av.seeks[1].success();
  assert.equal(nativePauses(p), 0);
  assert.equal(pausedMark(p).hidden, true);
  // Up and Down never scrub: they move between the timeline and the buttons.
  p.key(38); assert.equal(p.doc.activeElement, timeline, "nothing above the timeline");
  p.key(40); assert.equal(p.doc.activeElement, p.button("Pause"));
  p.key(40); assert.equal(p.doc.activeElement, p.button("Pause"), "Down on the buttons stays there");
  p.key(38); assert.equal(p.doc.activeElement, timeline);
  assert.deepEqual([p.av.seeks.length, nativePauses(p)], [2, 0]);
  p.player.close();
});

test("OK or ▲▼ on a bare picture only show the controls; OK on Pause pauses, says Paused and keeps Play focused", () => {
  const p = setup();
  p.player.open(movie); p.av.ready(); p.tick(10);
  hideControls(p);
  p.key(13);
  assert.equal(nativePauses(p), 0, "OK on the bare picture never pauses");
  assert.equal(p.doc.activeElement, p.button("Pause"));
  p.key(13);
  assert.equal(nativePauses(p), 1);
  assert.equal(p.doc.activeElement, p.button("Play"), "the same button, now Play");
  assert.equal(pausedMark(p).hidden, false);
  assert.equal(pausedMark(p).textContent, "Paused");
  assert.equal([...p.timers.values()].some(t => t.ms === 5000), false, "paused controls stay up");
  p.key(13);
  assert.equal(p.av.calls.at(-1), "play");
  assert.equal(pausedMark(p).hidden, true);
  hideControls(p);
  assert.equal(p.doc.activeElement, p.root, "focus leaves the hidden buttons");
  for (const key of [38, 40]) {
    p.key(key);
    assert.equal(p.doc.activeElement, p.button("Pause"));
    hideControls(p);
  }
  // The remote's Pause key from the bare picture pauses at once and focuses Play.
  p.key(19);
  assert.deepEqual([nativePauses(p), p.doc.activeElement, pausedMark(p).hidden], [1 + 1, p.button("Play"), false]);
  p.player.close();
});

test("Back or Done from paused subtitles focuses Play and one OK resumes", () => {
  for (const exit of ["Back", "Done"]) {
    const p = setup();
    p.player.open(movie); p.av.ready(); p.tick(10);
    p.key(19); p.key(39);
    assert.equal(p.doc.activeElement, p.button("Audio & subtitles"));
    p.key(13);
    if (exit === "Done") p.button("Done").focus();
    p.key(exit === "Back" ? 10009 : 13);
    assert.equal(p.doc.activeElement, p.button("Play"));
    assert.equal(pausedMark(p).hidden, false);
    assert.equal(p.player.isOpen(), true);
    p.key(13);
    assert.equal(p.av.calls.at(-1), "play");
    assert.equal(p.av.requests.length, 1);
    p.player.close();
  }
});

test("after a panel closes, focus and the hide timer stay on its button; Down never jumps to the timeline", async () => {
  const p = setup();
  p.player.open(episodes[0], {episodes}); p.av.ready(); p.tick(30);
  hideControls(p);
  p.key(40); p.key(39);
  assert.equal(p.doc.activeElement, p.button("Episodes"));
  p.key(13); await flush();
  assert.equal(p.doc.activeElement.textContent, "Episode 1Playing", "the playing episode is focused in the panel and says so");
  assert.equal(p.doc.activeElement.attributes["aria-current"], "true");
  assert.equal([...p.timers.values()].some(t => t.ms === 5000), false, "no hide while the panel is open");
  p.key(10009);
  assert.equal(p.doc.activeElement, p.button("Episodes"));
  assert.equal([...p.timers.values()].some(t => t.ms === 5000), true, "the hide timer restarts");
  p.key(40); assert.equal(p.doc.activeElement, p.button("Episodes"));
  p.key(39); assert.equal(p.doc.activeElement, p.button("Audio & subtitles"), "one ▶ from Episodes");
  p.key(13); p.key(10009);
  assert.equal(p.doc.activeElement, p.button("Audio & subtitles"));
  p.button("More").focus(); p.key(13); p.key(10009);
  assert.equal(p.doc.activeElement, p.button("More"));
  assert.deepEqual([p.av.seeks.length, nativePauses(p)], [0, 0], "panels and sheets never seek or pause");
  // Up to the timeline and back down returns to the button you left.
  p.key(38); assert.equal(p.doc.activeElement, p.root.querySelector("input"));
  p.key(40); assert.equal(p.doc.activeElement, p.button("More"));
  p.player.close();
});

test("OK straight after a seek lands is a confirm, not a pause; OK on the timeline later pauses", () => {
  const p = setup();
  let now = 0;
  p.win.performance = {now: () => now};
  p.player.open(movie); p.av.ready(); p.tick(20);
  p.key(39); p.key(39);
  now = 700; [...p.timers.values()].filter(t => t.ms === 700).forEach(t => t.fn());
  p.av.seeks[0].success();
  now = 1500; p.key(13);
  assert.equal(nativePauses(p), 0);
  now = 4000; p.key(13);
  assert.equal(nativePauses(p), 1);
  assert.equal(pausedMark(p).hidden, false);
  p.player.close();
});

test("a hiding panel moves focus to Skip, never leaving it on a hidden button", async () => {
  const p = setup({segments: async () => [{type: "INTRO", start_ms: 5000, end_ms: 12000}]});
  p.player.open(episodes[0], {episodes}); p.av.ready(); await flush(); p.tick(2);
  p.key(40); assert.equal(p.doc.activeElement, p.button("Pause"));
  p.tick(5);
  assert.equal(p.button("Skip intro").hidden, false);
  hideControls(p);
  assert.equal(p.doc.activeElement, p.button("Skip intro"));
  p.key(39);
  assert.equal(p.doc.activeElement, p.root.querySelector("input"), "◀▶ from Skip show the timeline");
  p.key(38); assert.equal(p.doc.activeElement, p.button("Skip intro"));
  assert.deepEqual([p.av.seeks.length, nativePauses(p)], [0, 0]);
  p.player.close();
});

test("a VOD reconnect resumes five seconds back, and a terminal live error offers only an eligible copy", async () => {
  const alt = {...live, id:"alt"}, p = setup({channelCopies:async()=>[live,alt]});
  p.player.open(movie); p.av.ready(); p.tick(42);
  const first = p.av.listener;
  first.onerror("PLAYER_ERROR_CONNECTION_FAILED");
  [...p.timers.values()].find(timer=>timer.ms===350).fn();
  p.av.ready(); p.tick(.2); assert.equal(p.av.seeks.at(-1).target, 37000);
  p.av.seeks.at(-1).success(); p.tick(38);
  first.onerror("401"); assert.equal(p.button("Try again"),undefined);
  p.av.listener.onerror("PLAYER_ERROR_CONNECTION_FAILED");
  assert.ok(p.button("Try again")); assert.equal(p.av.requests.length, 2);
  p.player.open(live); p.av.fail("HTTP 403"); await flush();
  assert.match(p.root.textContent, /provider refused this stream/);
  p.button("Try another copy").click();
  assert.match(p.av.active, /alt\.mp4$/);
  assert.equal(p.av.requests.length,4);
  p.player.close();
});

test("a pending or failed account progress sync leaves the same movie decoding", async t => {
  let now = Date.now(), rejectSync, sent;
  t.mock.method(Date, "now", () => now);
  const activity = require("../app/profile-activity.js").create({
    scope: "viewer", providerId: "source", storage: memoryStore(),
    identify: item => ({...item, catalogId: "1:movie:film", accountScope: "viewer", accountProviderId: "source"}),
    session: {status: () => ({scope: "viewer"}), catalog(path, {body}) {
      assert.equal(path, "/v1/me/sync");
      sent = body;
      return new Promise((_, reject) => { rejectSync = reject; });
    }}
  });
  t.after(() => activity.close());
  const saved = [];
  const store = activity.wrapStore({progress: () => null, setProgress: (_, row) => saved.push(row.position)});
  const p = setup({store, activity});
  p.player.open(movie); p.av.ready();
  now += 10000; p.tick(10);
  const sending = activity.flush();
  await flush();
  assert.equal(sent.progress[0].position_ms, 10000);
  now += 10000; p.tick(20);
  rejectSync(Error("offline"));
  assert.equal(await sending, false);
  now += 10000; p.tick(30);
  assert.deepEqual(saved, [10, 20, 30]);
  assert.deepEqual(p.av.calls.filter(call => typeof call === "string"), ["play"]);
  assert.equal(p.av.requests.length, 1);
  p.player.close();
});

test("a provider drop that resets the native clock keeps the last movie position for reconnect and Back", () => {
  const p = setup();
  p.player.open(movie); p.av.ready(); p.tick(42);
  p.av.positionMs = 0; // The decoder has lost the stream before delivering its error.
  p.av.listener.onerror("PLAYER_ERROR_CONNECTION_FAILED");
  assert.equal(p.writes.at(-1)?.position, 42);
  [...p.timers.values()].find(t => t.ms === 350).fn();
  p.av.ready();
  assert.equal(p.av.seeks.at(-1)?.target, 37000);
  p.av.seeks.at(-1).success(); p.tick(38);
  p.av.positionMs = 0;
  p.player.close();
  assert.equal(p.writes.at(-1).position, 38);
});

test("the live keys legend shows on the first three tunes on this TV, in SolarCell keys, and the quality badge is one word", () => {
  const storage = memoryStore(), legend = p => p.root.querySelectorAll("p").find(n => n.className === "tvp-hint");
  const channels = [1, 2, 3, 4].map(i => ({...live, id: "c" + i, title: "Channel " + i}));
  let p = setup({localStorage: storage});
  p.player.open(channels[0], {channels}); p.av.ready();
  assert.equal(legend(p).hidden, false);
  assert.equal(legend(p).textContent, "▲▼Channel listCH ▲▼Next channel◀▶Controls");
  p.key(427); p.av.ready(); assert.equal(legend(p).hidden, false);
  p.player.close();
  p = setup({localStorage: storage});
  p.player.open(channels[2], {channels}); p.av.ready();
  assert.equal(legend(p).hidden, false, "the third tune, after a relaunch");
  p.key(427); p.av.ready();
  assert.equal(legend(p).hidden, true, "never again");
  p.av.getCurrentStreamInfo = () => [{type: "VIDEO", extra_info: '{"Width":3840,"Height":2160,"fourCC":"video/x-h265"}'}];
  p.tick(.4);
  assert.equal(p.root.querySelectorAll("p").find(n => n.className === "tvp-quality").textContent, "4K");
  p.player.close();
});

test("the OSD names the episode playing, Up Next names the next one, and Next episode never leaves a row unfocused", () => {
  const show = [1, 2, 3].map(n => ({kind: "episode", id: "s" + n, title: n === 2 ? "Episode 2" : "Chapter " + n, seriesId: "show",
    seriesTitle: "Harbor", season: 3, number: n}));
  const p = setup();
  const title = () => p.root.querySelectorAll("h2").find(n => n.className === "tvp-title").textContent;
  const row = () => p.root.querySelectorAll("div").find(n => n.className === "tvp-buttons");
  p.player.open(show[0], {episodes: show}); p.av.ready(); p.tick(5);
  assert.equal(title(), "S3 E1 · Chapter 1");
  assert.equal(!!row().hidden, true, "a title opens with its name and timeline only");
  assert.match(p.root.querySelectorAll("section").find(n => n.className === "tvp-up-next").textContent, /^Up nextS3 E2Play now/);
  p.key(40); for (let i = 0; i < 4; i++) p.key(39); // Pause · Episodes · Audio & subtitles · More · Next episode
  assert.equal(p.doc.activeElement, p.button("Next episode"));
  p.key(13); p.av.ready(); p.tick(1);
  assert.equal(title(), "S3 E2", "\"Episode 2\" adds nothing to E2");
  assert.equal(!!row().hidden, true);
  assert.equal(p.doc.activeElement, p.root);
  p.key(13);
  assert.deepEqual([!!row().hidden, p.doc.activeElement, nativePauses(p)], [false, p.button("Pause"), 0]);
  p.player.close();
});

test("a live stall says Buffering… or Reconnecting… without raising the controls or moving focus; short rebuffers say nothing", () => {
  const p = setup();
  const chip = () => p.root.querySelectorAll("p").find(n => n.className === "tvp-stall");
  const panel = () => p.root.querySelectorAll("div").find(n => n.className === "tvp-panel");
  const chipTimer = () => [...p.timers.values()].find(t => t.ms === 1600);
  p.player.open(live, {channels: [live, {...live, id: "other"}]}); p.av.ready(); p.tick(5);
  [...p.timers.values()].filter(t => t.ms === 4000).forEach(t => t.fn()); // the tune banner expires
  assert.deepEqual([panel().hidden, p.doc.activeElement, chip().hidden], [true, p.root, true]);
  p.av.listener.onbufferingstart();
  assert.equal(chip().hidden, true, "nothing for a short rebuffer");
  p.av.listener.onbufferingcomplete();
  assert.equal(chipTimer(), undefined);
  p.av.listener.onbufferingstart();
  chipTimer().fn();
  assert.deepEqual([chip().hidden, chip().textContent, panel().hidden, p.doc.activeElement], [false, "Buffering…", true, p.root]);
  p.av.listener.onerror("PLAYER_ERROR_CONNECTION_FAILED");
  assert.deepEqual([chip().hidden, chip().textContent, nativePauses(p)], [false, "Reconnecting…", 0]);
  [...p.timers.values()].find(t => t.ms === 350).fn();
  p.av.ready(); p.tick(6); p.tick(7);
  assert.equal(chip().hidden, true, "gone once the picture moves again");
  // With the controls open, their own note says it and the chip stays away.
  p.key(37);
  p.av.listener.onbufferingstart(); chipTimer()?.fn();
  assert.deepEqual([panel().hidden, chip().hidden], [false, true]);
  p.player.close();
});

test("the Episodes panel names the season and marks the playing and watched episodes", async () => {
  const season = [1, 2, 3].map(n => ({kind: "episode", id: "w" + n, title: "Chapter " + n, seriesId: "show", season: 1, number: n}));
  const p = setup();
  p.store.progress = item => item.id === "w2" ? {position: 60, duration: 60, completed: true} : undefined;
  p.player.open(season[0], {episodes: season}); p.av.ready(); p.tick(3);
  p.button("Episodes").click(); await flush();
  const menu = p.root.querySelectorAll("div").find(n => n.className === "tvp-menu");
  assert.deepEqual(menu.querySelectorAll("p").map(n => n.textContent), ["Season 1"]);
  assert.deepEqual(menu.querySelectorAll("button").map(b => b.textContent), ["E1 · Chapter 1Playing", "E2 · Chapter 2Watched", "E3 · Chapter 3"]);
  assert.equal(p.doc.activeElement.textContent, "E1 · Chapter 1Playing");
  p.player.close();
});

test("after a resume, ▼ reaches the buttons on Pause, ▲ reaches the chip, and focus never falls to nothing when it goes (C19)", () => {
  const p = setup({saved: {position: 40}});
  p.player.open(movie); p.av.ready(); p.tick(.2); p.av.seeks[0].success();
  const chip = p.button("Resumed at 0:40 · Start over");
  assert.equal(chip.hidden, false);
  p.key(40);
  assert.equal(p.doc.activeElement, p.button("Pause"), "▼ is the usual show-controls move, not Start over");
  p.key(13); assert.equal(nativePauses(p), 1, "so ▼ OK pauses");
  p.key(13);
  p.key(38); assert.equal(p.doc.activeElement, chip);
  p.key(39); assert.equal(p.doc.activeElement, p.root.querySelector("input"), "◀▶ leave the chip for the timeline");
  p.key(40); assert.equal(p.doc.activeElement, chip);
  [...p.timers.values()].find(t => t.ms === 5000 && t.fn.toString().includes("hideResumed")).fn();
  assert.equal(chip.hidden, true);
  assert.equal(p.doc.activeElement, p.button("Pause"), "the chip's focus goes to the buttons");
  assert.equal(p.av.seeks.length, 1, "nothing started over");
  p.player.close();
});

// ---------------------------------------------------------------- stream errors (flow audit F6, V71)

const errorDialog = p => p.root.querySelectorAll("div").find(n => n.className === "tvp-menu tvp-error");
const reason = p => errorDialog(p)?.querySelectorAll("p").find(n => n.className === "tvp-error-reason")?.textContent;

test("a provider refusal says so in plain words; only a real format failure blames the TV", async () => {
  for (const code of ["HTTP 401", "PLAYER_ERROR 403", "429", "HTTP 458", "509", "511", "Forbidden"]) {
    const p = setup();
    p.player.open(movie); p.av.fail(code);
    assert.match(reason(p), /^Your provider refused this stream\. Another screen may be using your account/, code);
    assert.doesNotMatch(p.root.textContent, /cannot play|can’t play this stream’s format/, code);
    p.player.close();
  }
  const p = setup();
  p.player.open(movie); p.av.fail("PLAYER_ERROR_NOT_SUPPORTED_FORMAT");
  assert.equal(reason(p), "This TV can’t play this stream’s format.");
  p.player.close();
  // A port number or a year is not a status code.
  p.player.open(movie); p.av.fail("PLAYER_ERROR_NOT_SUPPORTED_FILE :4030");
  assert.equal(reason(p), "This TV can’t play this stream’s format.");
  p.player.close();
});

test("the HTML player keeps hls.js's HTTP status and never blames the TV for a source that didn't open", async () => {
  const p = setup({native: false});
  p.player.open(movie);
  Object.assign(p.videos[0], {readyState: 0, error: {code: 4, message: "MEDIA_ELEMENT_ERROR: Format error"}});
  p.videos[0].emit("error");
  assert.equal(reason(p), "This stream didn’t open. Your provider may be busy, or this TV may not play its format.");
  p.player.close();
  p.player.open(movie);
  Object.assign(p.videos[1], {readyState: 4, error: {code: 4, message: ""}});
  p.videos[1].emit("error");
  assert.equal(reason(p), "This TV can’t play this stream’s format.", "a source that opened and then failed");
  p.player.close();
  let hls;
  p.win.Hls = class {
    static Events = {ERROR: "error", MANIFEST_PARSED: "manifest"};
    static isSupported() { return true; }
    constructor() { hls = this; }
    on(event, fn) { this[event] = fn; }
    attachMedia() {} loadSource() {} destroy() {}
  };
  p.player.open({...live, extension: "m3u8"}); await flush();
  hls.error(null, {fatal: true, type: "networkError", details: "manifestLoadError", response: {code: 403, text: "Forbidden"}});
  assert.match(reason(p), /^Your provider refused this stream/);
  p.player.close();
});

test("the error dialog is one centred panel: no Pause row or gold note, CH ▲▼ on live, Next episode on a series", async () => {
  const other = {...live, id: "other", title: "Other"};
  const p = setup();
  p.player.open(live, {channels: [live, other]}); p.av.ready(); p.tick(3);
  for (let i = 0; i < 7; i++) { p.av.listener.onerror("HTTP 403"); }
  assert.ok(errorDialog(p), "a refusal is not retried silently");
  const panel = p.root.querySelectorAll("div").find(n => n.className === "tvp-panel");
  assert.equal(panel.hidden, true, "the dialog replaces the panel, so nothing says Pause");
  assert.equal(p.root.querySelectorAll("div").find(n => n.className === "tvp-buttons").hidden, true);
  assert.deepEqual(errorDialog(p).querySelectorAll("p").map(n => n.textContent),
    ["Channel", reason(p), "CH ▲▼  Another channel"]);
  assert.equal(errorDialog(p).querySelector("h3").textContent, "Couldn’t play this");
  assert.equal(p.doc.activeElement, p.button("Try again"));
  p.key(39); assert.equal(p.doc.activeElement, p.button("Back"));
  assert.equal(panel.hidden, true, "moving in the dialog doesn't bring the panel back");
  p.key(427); p.av.ready();
  assert.match(p.av.active, /other\.mp4$/, "CH ▲ tunes the next channel from the dialog");
  assert.equal(errorDialog(p), undefined);
  p.player.close();
  p.player.open(episodes[0], {episodes}); p.av.ready(); p.tick(3);
  p.av.listener.onerror("HTTP 403");
  // Nothing on screen still claims to be resuming or names an end time (critic C8).
  assert.equal(p.root.querySelectorAll("span").find(n => n.className === "tvp-time").textContent, "");
  assert.doesNotMatch(p.root.querySelector("time").textContent, /Ends/);
  assert.deepEqual(errorDialog(p).querySelectorAll("button").map(b => b.textContent), ["Try again", "Next episode", "Back"]);
  assert.equal(errorDialog(p).querySelectorAll("p")[0].textContent, "S1 · Episode 1");
  p.button("Next episode").click(); p.av.ready();
  assert.match(p.av.active, /e2\.mp4$/);
  const row = p.root.querySelectorAll("div").find(n => n.className === "tvp-buttons");
  assert.equal(!!row.hidden, true, "the next episode opens on its title, without a row nobody focused");
  p.key(40);
  assert.deepEqual([!!row.hidden, p.doc.activeElement], [false, p.button("Pause")], "a key brings the row with Pause focused");
  p.player.close();
});

test("marker jumps, resume, a deferred episode list, picture settings and measured diagnostics use one decoder", async () => {
  const data = new Map(), modes = [];
  const storage = {getItem:k=>data.get(k), setItem:(k,v)=>data.set(k,v)};
  const p = setup({saved:{position:40}, diagnostics:()=>true, localStorage:storage});
  p.av.setDisplayMethod = mode => modes.push(mode);
  p.av.getStreamingProperty = () => "7500000";
  p.av.getCurrentStreamInfo = () => [{type:"VIDEO", extra_info:'{"Width":3840,"Height":2160,"Bit_rate":"6000000"}'}];
  p.player.open(movie); p.av.ready(); p.tick(.2); p.av.seeks[0].success();
  assert.equal(p.button("Resumed at 0:40 · Start over").hidden, false);
  // OK shows the buttons on Pause (never the chip); ▲ reaches the chip, OK there starts over and
  // focus returns to the buttons as the chip goes.
  p.key(13); assert.equal(p.doc.activeElement, p.button("Pause")); assert.equal(p.av.seeks.length, 1);
  p.key(38); assert.equal(p.doc.activeElement, p.button("Resumed at 0:40 · Start over"));
  p.key(13); assert.equal(p.av.seeks[1].target, 1); p.av.seeks[1].success();
  assert.equal(p.doc.activeElement, p.button("Pause"));
  p.tick(5); p.av.listener.onbufferingstart(); p.av.listener.onbufferingcomplete();
  [...p.timers.values()].find(t=>t.ms===1000).fn();
  assert.match(p.root.textContent, /Bandwidth 7.5 Mb\/s · Video 6.0 Mb\/s · Buffer events 1 · 4K UHD/);
  p.button("More").click(); p.button("Picture mode").click(); p.button("Auto aspect").click();
  const item = {...episodes[0], segments:[{type:"intro",start:6,end:11}]};
  p.player.open(item, {loadEpisodes:async()=>episodes}); p.av.ready();
  assert.equal(modes.at(-1), "PLAYER_DISPLAY_MODE_AUTO_ASPECT_RATIO");
  p.tick(5); p.key(427); p.key(13);
  assert.equal(p.av.seeks.at(-1).target, 6000); p.av.seeks.at(-1).success();
  assert.equal(p.root.querySelectorAll("span").filter(n=>n.className==="tvp-marker").length, 1);
  p.button("Episodes").click(); await flush(); p.button("Season 1").click(); p.button("Season 2").click();
  p.button("Episode 2").click(); assert.match(p.av.active, /e2\.mp4$/);
  p.player.close();
});

test("a source-less saved translation and its timing are remembered only for that viewer", async () => {
  const data = new Map(), storage = {getItem:k=>data.get(k), setItem:(k,v)=>data.set(k,v)};
  const file = {id:"c".repeat(32),status:"complete",sourceFileId:0,targetLanguage:"ar",label:"Custom"};
  const reads = [], feed = {preference:async()=>null, translations:async()=>[file], content:async id=>{
    reads.push(id); return "1\n00:00:01,000 --> 00:00:03,000\nLocal file";
  }};
  function open(scope) {
    const p = setup({viewerScope:scope,localStorage:storage,subtitleFeed:feed,catalogId:()=>"1:episode:e1"});
    p.player.open(episodes[0]); p.av.ready(); return p;
  }
  const p = open("first");
  p.button("Audio & subtitles").click(); await flush();
  p.button("Custom · saved translation").click(); await flush();
  p.button("Timing").click(); p.button("Earlier by 0.5 s").click(); p.player.close();
  const again = open("first"); await flush(); again.tick(0.7);
  assert.match(again.root.textContent, /Local file/); again.player.close();
  const other = open("second"); await flush(); other.tick(2);
  assert.doesNotMatch(other.root.textContent, /Local file/); other.player.close();
  assert.deepEqual(reads, [file.id,file.id]);
});

test("a finished archive with a stalled guide uses the missing-listings fallback once", async () => {
  let deliver, now = 0;
  const p = setup({guide: () => new Promise(resolve => { deliver = resolve; })});
  p.win.performance = {now: () => now};
  const start = Math.floor(Date.now() / 60000) * 60000 - 600000;
  const channel = {...live, catchupDays: 1};
  const row = {channelId: live.id, start, end: start + 90000, catchup: true};
  p.player.open(channel, {program: row}); p.av.ready(); p.tick(89);
  p.av.listener.onstreamcompleted(); await flush();
  p.av.listener.onerror("NETWORK");
  assert.equal(p.av.requests.length, 1);
  now = 20000;
  [...p.timers.values()].find(t => t.ms === 20000).fn();
  assert.equal(p.av.active, "http://fixture.invalid/channel.mp4", "a finished archive cannot recover by replaying its tail");
  deliver([{...row, title: "Next programme", start: row.end, end: row.end + 90000}]);
  await flush();
  assert.equal(p.av.requests.length, 2, "the late guide cannot replace the live broadcast");
  p.player.close();
});

test("rewinding catch-up to the start commits the seek while the previous programme lookup is pending", async () => {
  const start = Math.floor(Date.now() / 60000) * 60000 - 600000;
  let deliver;
  const p = setup({guide: () => new Promise(resolve => { deliver = resolve; })});
  const row = {channelId: live.id, start, end: start + 3600000, catchup: true};
  p.player.open({...live, catchupDays: 2}, {program: row});
  p.av.ready(); p.tick(4); await flush();
  p.root.querySelector("input").focus();
  p.key(37);
  const commit = [...p.timers.values()].find(t => t.ms === 700);
  assert.ok(commit, "the guide cannot hold the seek open");
  commit.fn();
  assert.equal(p.av.seeks.at(-1)?.target, 1);
  p.av.seeks.at(-1).success();
  assert.equal(p.av.calls.at(-1), "play");
  deliver([{...row, start: start - 3600000, end: start, title: "Earlier programme"}]);
  await flush();
  assert.doesNotMatch(p.root.textContent, /Watch from .*Earlier programme/);
  assert.equal(p.av.requests.length, 1);
  p.player.close();
});

test("Go live is visible as soon as Start over opens the live programme archive", async () => {
  const now = Math.floor(Date.now() / 60000) * 60000;
  const channel = {...live, catchupDays: 1};
  const programme = {channelId: live.id, title: "Current", start: now - 600000, end: now + 600000, catchup: true};
  const p = setup({guide: async () => [programme]});
  p.player.open(channel);
  p.av.ready();
  await flush();
  p.key(37);
  await flush();
  assert.equal(p.doc.activeElement, p.button("Start over"));
  p.key(13);
  await flush();
  p.av.ready();
  assert.match(p.av.active, /\/archive\//);
  const goLive = p.button("Go live");
  assert.ok(goLive);
  for (let node = goLive; node; node = node.parent) {
    assert.ok(!node.hidden, "Go live and its control row must be visible before another keypress");
  }
  goLive.click();
  await flush();
  p.av.ready();
  assert.equal(p.player.snapshot().resumeLive, true);
  p.player.close();
});

test("device-only Start over offers the previous show, rolls at its boundary and returns to live on one decoder", async t => {
  const start = Date.UTC(2026,10,28,18,10), now = start + 754000;
  t.mock.method(Date, "now", () => now);
  const channel = {...live, catchupDays:2}, names = [], outcomes = [];
  const previous = {channelId:live.id, title:"News", start:start-600000, end:start-1000, catchup:true};
  const current = {channelId:live.id, title:"Evening sport", start, end:start+3600000, catchup:true};
  const p = setup({guide:async () => [previous, current],
    activity:{playback:() => ({idle() {}, frame() {}, finish:outcome => outcomes.push(outcome)})}});
  p.provider.streamUrl = (_, row) => {
    names.push(row?.title || "Live");
    return "https://fixture.invalid/" + (row ? "archive.ts" : "live.ts");
  };
  p.av.getDuration = () => 3600000;
  p.player.open(channel); p.av.ready(); await flush();
  assert.equal(p.button("Start over · ◀◀").hidden, false);
  p.key(37); await flush();
  assert.equal(p.doc.activeElement, p.button("Start over"));
  p.key(13); await flush(); p.av.ready();
  assert.equal(p.root.querySelector("input").max, 754, "scrub ends at the live edge");
  assert.match(p.root.textContent, /−12:34 behind live/);
  p.key(37); assert.equal(p.doc.activeElement, p.root.querySelector("input"), "the first ◀ shows the timeline");
  p.key(37); await flush();
  const offer = p.button("Watch from " + format.time(previous.start) + " · News");
  assert.equal(p.doc.activeElement, offer);
  offer.click();
  // An in-flight seek must settle before AVPlay can open another stream.
  if (p.av.seeks.length) p.av.seeks.at(-1).success();
  await flush(); p.av.ready();
  const old = p.av.listener;
  p.tick(599); old.onstreamcompleted(); await flush(); p.av.ready();
  assert.deepEqual(names, ["Live","Evening sport","News","Evening sport"]);
  p.key(39); p.key(39); p.key(13); assert.equal(p.av.seeks.at(-1).target, 10000);
  p.av.seeks.at(-1).success();
  p.key(10233); await flush(); p.av.ready();
  p.key(412); await flush(); p.av.ready();
  p.av.listener.onstreamcompleted(); await flush(); p.av.ready();
  assert.deepEqual(names.slice(-3), ["Live","Evening sport","Live"]);
  p.player.close();
  assert.deepEqual(p.writes, []);
  assert.ok(outcomes.length && outcomes.every(outcome => outcome === "exit"));
});

test("a late provider guide cannot start the old channel; unclocked or expired rows never offer replay", async () => {
  let resolve;
  const channel = {...live, catchupDays:1}, next = {...live, id:"next"};
  const p = setup({guide:item => item.id === live.id ? new Promise(r => { resolve = r; }) : []});
  const at = Date.now(), row = {channelId:live.id,title:"Current", start:at-5000,end:at+50000,catchup:true};
  p.player.open(channel, {channels:[channel,next]}); p.av.ready(); await flush();
  p.key(412); p.key(427); p.av.ready(); resolve([row]); await flush();
  assert.equal(p.av.requests.length, 2);
  assert.equal(p.button("Start over · ◀◀").hidden, true);
  p.provider.canArchive = () => false;
  p.key(428); p.av.ready(); await flush(); resolve([row]); await flush();
  assert.equal(p.button("Start over").hidden, true);
  p.key(412); await flush(); assert.equal(p.av.requests.length, 3);
  p.player.close();
});

test("archive timestamps align to the provider's minute and Go live releases a pending seek", async t => {
  const minute = Date.UTC(2026,10,28,20,0), start = minute + 25000;
  t.mock.method(Date, "now", () => start + 50000);
  const p = setup(), channel = {...live, catchupDays:1};
  p.player.open(channel, {program:{title:"Late start", start, end:start+3600000, catchup:true}});
  p.av.ready(); assert.equal(p.av.seeks.at(-1).target, 25000);
  p.av.seeks.at(-1).success(); p.tick(30);
  assert.match(p.root.textContent, /−0:45 behind live/);
  p.key(39); p.key(39); p.key(13); assert.equal(p.av.seeks.at(-1).target, 40000);
  p.button("Go live").click(); assert.equal(p.av.requests.length, 1);
  p.av.seeks.at(-1).success(); await flush();
  assert.equal(p.av.requests.length, 2);
  p.player.close();
});

test("signed-in OK accepts a linked goal through normal channel tune, then preview and suspend stop polling", async t => {
  let now = Date.UTC(2026,10,28,20,0), score = 0;
  t.mock.method(Date, "now", () => now);
  const station = {...live, id:"sport"}, link = {channel_remote_id:"sport", channel_id:"1:live:sport", name:"Arena 2"};
  const row = {key:"fixture/m1",fixtureId:"m1",homeTeam:"Athletic",awayTeam:"City",title:"Athletic v City",status:"LIVE",channels:[link]};
  const calls = [];
  const p = setup({onGuide() {}, matchFeed:{
    isCurrent:() => true, sportsEvents:async () => ({items:[]}),
    fixtures:async () => ({items:[{...row, homeScore:score, awayScore:0}]}),
    sportsChannel:async resolved => resolved === link && station,
    match:async id => { calls.push(id); return {fixture_id:id,status:"LIVE",home_score:score,away_score:0}; }
  }});
  p.win.TVStartup = {matchMode:async () => require("../app/match-mode.js"), sportRows:async (_, fixtures) => fixtures};
  p.store.recentChannels = () => [station];
  p.player.open(live, {channels:[live,station]}); p.av.ready(); await flush();
  const layer = p.root.querySelectorAll("div").find(n => n.className === "tvp-match");
  assert.equal(layer.hidden, true);
  now += 60000; score++;
  for (const [id, timer] of [...p.timers]) {
    if (timer.ms === 60000) { p.timers.delete(id); timer.fn(); }
  }
  await flush();
  assert.match(layer.textContent, /Goal on Arena 2: Athletic 1–0 City · OK to switch/);
  assert.equal(p.doc.activeElement, p.root);
  assert.equal(p.key(13), true); p.av.ready(); await flush();
  assert.equal(new URL(p.av.active).pathname, "/sport.mp4");
  assert.deepEqual(calls, ["m1"]); assert.match(layer.textContent, /Athletic 1–0 City/);
  p.player.preview();
  assert.equal(layer.hidden, true);
  p.player.expand(); await flush(); assert.deepEqual(calls, ["m1","m1"]);
  p.doc.visibilityState = "hidden"; p.doc.dispatchEvent(new Event("visibilitychange"));
  assert.equal(p.timers.size, 0); assert.equal(p.av.active, undefined);
});

test("TV audio language and caption style refresh while paused and preserve manual choices", () => {
  const settings = {CAPTION_ONOFF_KEY:"CAPTION_OFF",CAPTION_FONT_SIZE_KEY:"CAPTION_SIZE_LARGE"};
  const p = setup({tvinfo:{getCaptionValue:key=>settings[key]}});
  let language = "ENG";
  p.win.webapis.tvinfo = {TvInfoMenuKey:{PRIMARY_AUDIO_LANGUAGE_KEY:18}, getMenuValue:()=>language};
  p.av.getTotalTrackInfo = () => [["AUDIO",1,"und"],["AUDIO",3,"en-US"],["AUDIO",7,"fra"],["TEXT",11,"eng"]]
    .map(([type,index,lang])=>({type,index,extra_info:JSON.stringify({track_lang:lang})}));
  p.player.open(movie); p.av.ready();
  const audioCalls = () => p.av.calls.filter(c=>c[0] === "AUDIO");
  assert.deepEqual(audioCalls(),[["AUDIO",3]]);
  const subtitleBox = p.root.querySelectorAll("div").find(n=>n.className.split(" ").includes("tvs"));
  assert.match(subtitleBox.className,/tvs-size-l\b/);
  p.player.mediaCommand("pause");
  settings.CAPTION_ONOFF_KEY="CAPTION_ON"; language="und";
  p.player.settingsChanged();
  assert.ok(p.av.calls.some(c=>c[0]==="TEXT" && c[1]===11));
  assert.equal(audioCalls().length,1);
  language="FRE"; p.player.settingsChanged();
  assert.deepEqual(audioCalls().at(-1),["AUDIO",7]);
  p.button("Audio & subtitles").click(); p.button("Off").click(); p.button("Audio").click();
  p.root.querySelectorAll("button").find(b => /English/.test(b.textContent)).click();
  p.button("Style").click(); p.button("Medium").click();
  settings.CAPTION_FONT_SIZE_KEY="CAPTION_SIZE_EXTRA_LARGE"; language="eng";
  const before = p.av.calls.length; p.player.settingsChanged();
  assert.match(subtitleBox.className,/tvs-size-m\b/);
  assert.ok(!p.av.calls.slice(before).some(c=>["AUDIO","TEXT"].includes(c[0])));
  p.button("Use TV settings").click();
  assert.match(subtitleBox.className,/tvs-size-xl\b/);
  p.player.close();
});

test("voice and remote transport share explicit playback and one episode transition per prepared decoder", () => {
  const p = setup();
  assert.equal(p.player.mediaCommand("play"),false);
  p.player.open(episodes[0],{episodes}); p.av.ready();
  assert.equal(p.player.mediaCommand("previous"),false);
  assert.equal(p.player.mediaCommand("pause"),true); p.key(19);
  assert.equal(p.av.calls.filter(x=>x==="pause").length,1);
  p.key(415); assert.equal(p.player.mediaCommand("play"),true);
  assert.equal(p.av.calls.filter(x=>x==="play").length,2);
  assert.equal(p.player.mediaCommand("next"),true); assert.equal(p.player.mediaCommand("next"),false);
  p.av.ready(); p.key(10233); p.av.ready();
  assert.equal(p.player.mediaCommand("next"),false);
  assert.equal(p.player.mediaCommand("previous"),true); p.av.ready(); p.key(10232);
  assert.deepEqual(p.av.requests.map(u=>new URL(u).pathname),["/e1.mp4","/e2.mp4","/e3.mp4","/e2.mp4","/e1.mp4"]);
  p.player.close();
});

// ---------------------------------------------------------------- online subtitles, translation, sync

const subtitlePolicy = require("../app/subtitle-policy.js");
const subtitleFeedAPI = require("../app/subtitle-feed.js");
function memoryStore(seed = {}) {
  const data = new Map(Object.entries(seed));
  return {data, getItem: k => data.has(k) ? data.get(k) : null, setItem: (k, v) => data.set(k, String(v)), removeItem: k => data.delete(k)};
}
const arabicViewer = () => memoryStore({"openiptv.tv.subtitles.v1": JSON.stringify([{viewer: "device", language: "ar", enabled: true,
  chosen: true, style: {size: "m", background: "box", position: "bottom"}, series: {}}])});
const ids = item => item.kind === "series" ? "1:series:" + item.id : "1:" + item.kind + ":" + item.id;
const ozarkEpisode = {kind: "episode", id: "e1", title: "Ozark S01E01", seriesId: "show", seriesTitle: "Ozark", season: 1, number: 1};
const srtOf = lines => lines.map((l, i) => `${i + 1}\n00:00:0${l[0]},000 --> 00:00:0${l[1]},000\n${l[2]}\n`).join("\n");
function searchReply(items) {
  return {identity: subtitlePolicy.parseIdentity({type: "episode", title: "Ozark", season: 1, episode: 1, imdb_id: "tt5071412"}),
    results: subtitlePolicy.parseResults(items)};
}
const osItem = (fileId, language, over = {}) => Object.assign({id: "9:" + fileId, subtitle_id: "9" + fileId, file_id: fileId, language,
  parent_title: "Ozark", feature_type: "episode", season: 1, episode: 1, downloads: 500, release: "Ozark.S01E01.WEB",
  hearing_impaired: false, trusted: false, machine_translated: false, ai_translated: false, hash_match: false}, over);
const shownLines = p => p.root.querySelectorAll("p").filter(n => n.className === "tvs-line").map(n => n.textContent);
async function settle(rounds = 6) { for (let i = 0; i < rounds; i++) await flush(); }

test("Auto-sync selects a verified Arabic file, draws at the corrected time and respects Off during a download", async t => {
  const A = require("../app/subtitle-align.js");
  const realWorker = A.worker;
  t.mock.method(A, "worker", () => realWorker({setTimeout}));
  const speech = [[90000, 91800], [92900, 93900], [97300, 99600], [99900, 102800], [106600, 108100],
    [109900, 112000], [116900, 119300], [120100, 122000], [127100, 129400],
    [241000, 242600], [246100, 248900], [249300, 251500], [255500, 257000], [258600, 260100],
    [263300, 266600], [266950, 269300], [273900, 275400], [277900, 279400]];
  const stamp = ms => new Date(ms).toISOString().slice(11, 23).replace(".", ",");
  const ending = Array.from({length:30}, (_, i) => [300000 + i*9800, 302000 + i*9800]);
  const matching = speech.concat(ending).map(([a,b], i) => (i+1) + "\n" + stamp(a-3400) + " --> " + stamp(b-3400) + "\nLine " + i + "\n").join("\n");
  for (const cancel of [false, true]) {
    const downloads = [], saves = [];
    let finish;
    const feed = {preference:async () => null, translations:async () => [],
      search:async () => searchReply([osItem(12, "ar", {downloads:10000}), osItem(13, "ar", {release:"Ozark.S01E02", downloads:999}),
        osItem(14, "ar", {release:"Correct edition"}), osItem(16, "en")]),
      file:async (id, fileId, lang, options) => {
        downloads.push([fileId, options?.purpose]);
        if (fileId === 14) return new Promise(resolve => { finish = () => resolve(matching); });
        return srtOf([[1, 3, "First file"]]);
      },
      savePreference:async (...args) => { saves.push(args); return {}; }};
    const p = setup({subtitleFeed:feed, catalogId:ids, localStorage:arabicViewer(),
      observedSubtitles:async () => ({observed:[], speechTiming:{track_index:1, spans:speech}})});
    p.av.getTotalTrackInfo = p.av.getCurrentStreamInfo = () => [{type:"AUDIO", index:1, extra_info:'{"language":"eng"}'}];
    p.av.getDuration = () => 600000;
    p.player.open(ozarkEpisode);
    try {
      p.av.ready(); await settle();
      p.button("Audio & subtitles").click(); await settle();
      p.button("Auto-sync subtitles").click();
      for (let i = 0; !finish && i < 50; i++) await new Promise(r => setTimeout(r, 2));
      assert.ok(finish, p.root.textContent);
      assert.deepEqual(downloads, [[12, undefined], [14, "prepare"]]);
      if (cancel) p.button("Off").click();
      finish();
      for (let i = 0; p.button("Cancel auto-sync") && i < 50; i++) await new Promise(r => setTimeout(r, 2));
      p.tick(90.9); await settle();
      const saved = saves.filter(([id]) => id === ids(ozarkEpisode)).at(-1);
      if (cancel) {
        assert.deepEqual(shownLines(p), []);
        assert.equal(saved[1].kind, "OFF");
      } else {
        assert.match(p.root.textContent, /Synced to speech/);
        assert.match(p.root.textContent, /Timing matched/);
        assert.deepEqual(shownLines(p), ["Line 0"]);
        assert.equal(saved[1].open_subtitles.file_id, 14);
        assert.equal(saved[2], 0, "automatic correction is separate from saved manual delay");
      }
    } finally { p.player.close(); }
  }
});

test("a probed episode automatically checks its active file only for the measured audio track and runtime", async t => {
  const A = require("../app/subtitle-align.js"), realWorker = A.worker;
  t.mock.method(A, "worker", () => realWorker({setTimeout}));
  const fixture = require("./fixtures/tears-of-steel-timing.json");
  const stamp = ms => new Date(ms - 5000).toISOString().slice(11, 23).replace(".", ",");
  const file = fixture.subtitles.filter(([start]) => start >= 5000)
    .map(([a,b], i) => (i+1) + "\n" + stamp(a) + " --> " + stamp(b) + "\nLine " + i + "\n").join("\n");
  for (const [index, duration, matches] of [[1, 720000, true], [2, 720000, false], [1, 650000, false]]) {
    const downloads = [];
    const feed = {preference:async () => null, translations:async () => [], savePreference:async () => ({}),
      search:async () => searchReply([osItem(12, "ar"), osItem(14, "ar")]),
      file:async (_, fileId) => { downloads.push(fileId); return file; }};
    const p = setup({subtitleFeed:feed, catalogId:ids, localStorage:arabicViewer(),
      observedSubtitles:async () => ({observed:[], speechTiming:{track_index:1, duration_ms:720000, spans:fixture.dialogue}})});
    p.av.getTotalTrackInfo = p.av.getCurrentStreamInfo = () => [{type:"AUDIO", index, extra_info:'{"language":"eng"}'}];
    p.av.getDuration = () => duration;
    p.player.open(ozarkEpisode);
    try {
      p.av.ready(); await settle(); p.tick(3);
      p.button("Audio & subtitles").click(); await settle();
      for (let i = 0; p.button("Cancel auto-sync") && i < 50; i++) await new Promise(r => setTimeout(r, 2));
      assert.equal(p.root.textContent.includes("Synced to speech"), matches);
      assert.deepEqual(downloads, [12]);
    } finally { p.player.close(); }
  }
});

test("with no Arabic track in the video, the best Arabic file loads online by itself and the video's track only times it", async () => {
  const calls = [];
  const feed = {preference: async () => null, translations: async () => [],
    search: async (id, langs) => { calls.push(["search", id, langs]); return searchReply([osItem(12, "ar"), osItem(13, "ar", {episode: 2, downloads: 90000})]); },
    file: async (id, fileId, lang) => { calls.push(["file", fileId, lang]); return srtOf([[1, 3, "مرحبا يا مارتي"]]); },
    savePreference: async (...args) => { calls.push(["save", ...args]); return {applied: true}; }};
  const p = setup({subtitleFeed: feed, catalogId: ids, localStorage: arabicViewer()});
  p.av.getTotalTrackInfo = () => [{type: "TEXT", index: 3, extra_info: '{"track_lang":""}'}];
  p.player.open(ozarkEpisode);
  await settle();
  assert.ok(!calls.some(c => c[0] === "search"), "nothing is searched before the video says which tracks it has");
  p.av.ready();
  await settle();
  assert.deepEqual(calls.find(c => c[0] === "search"), ["search", "1:episode:e1", ["ar"]]);
  assert.deepEqual(calls.find(c => c[0] === "file"), ["file", 12, "ar"], "the exact episode, not the popular wrong one");
  p.tick(2);
  assert.deepEqual(shownLines(p), ["مرحبا يا مارتي"]);
  const save = calls.find(c => c[0] === "save" && c[1] === "1:episode:e1");
  assert.equal(save[2].kind, "OPEN_SUBTITLES");
  assert.equal(save[2].open_subtitles.file_id, 12);
  assert.equal(save[3], 0);
  assert.ok(!calls.some(c => c[0] === "save" && c[1] === "1:series:show"), "an automatic pick doesn't change the series choice");
  // Deselecting on AVPlay only stops listening; the reference is the last track selected.
  const selects = p.av.calls.filter(c => Array.isArray(c) && c[0] === "TEXT");
  assert.deepEqual(selects.at(-1), ["TEXT", 3], "the video's track stays selected as the sync reference");
  p.av.listener.onsubtitlechange("2500", "The video's own line");
  assert.deepEqual(shownLines(p), ["مرحبا يا مارتي"], "reference lines are never drawn");
  p.player.close();
});

test("a copy that already shows Arabic never gets a second Arabic file, and the quota message is plain", async () => {
  let searches = 0;
  const feed = {preference: async () => null, translations: async () => [], search: async () => { searches++; return searchReply([osItem(12, "ar")]); },
    file: async () => { const e = new Error("quota"); e.code = "limit"; throw e; }, savePreference: async () => ({})};
  const audioOnly = () => [{type: "AUDIO", index: 1, extra_info: '{"language":"eng"}'}];
  const burned = setup({subtitleFeed: feed, catalogId: ids, localStorage: arabicViewer()});
  burned.av.getTotalTrackInfo = audioOnly;
  burned.player.open({...ozarkEpisode, seriesTitle: "AR-SUBS - Ozark (2017)"});
  burned.av.ready();
  await settle();
  assert.equal(searches, 0);
  burned.player.close();
  const p = setup({subtitleFeed: feed, catalogId: ids, localStorage: arabicViewer()});
  p.av.getTotalTrackInfo = audioOnly;
  p.player.open(ozarkEpisode);
  p.av.ready();
  await settle();
  assert.equal(searches, 1);
  assert.match(p.root.textContent, /Today’s online subtitle downloads are used up\. Saved subtitles still work\./);
  p.player.close();
});

test("Arabic from an English file: progress, translated lines within the first batch, then the whole file", async () => {
  const calls = [], saves = [];
  let finish;
  const translationId = "b".repeat(32);
  const english = srtOf([[1, 3, "Where were you?"], [4, 6, "At the lake."]]);
  const feed = {preference: async () => null, translations: async () => [], translatedCues: async () => ({label: "", cues: []}),
    search: async (id, langs) => { calls.push(["search", langs[0]]); return searchReply(langs[0] === "en" ? [osItem(21, "en")] : []); },
    file: async (id, fileId) => { calls.push(["file", fileId]); return english; },
    translate: async request => { calls.push(["translate", request.target, request.source.fileId, request.source.language]);
      return {id: translationId, status: "running", translatedBatches: 0, totalBatches: 17, targetLanguage: "ar", sourceFileId: 21}; },
    waitFor: (id, o) => new Promise(resolve => { o.onProgress({id, status: "running", translatedBatches: 3, totalBatches: 17});
      finish = () => resolve({id, status: "complete", translatedBatches: 17, totalBatches: 17, targetLanguage: "ar", sourceFileId: 21,
        label: "Arabic · translated from English"}); }),
    translateCues: async request => { calls.push(["lines", request.cues.length, request.trackKey]);
      return {label: "", cues: request.cues.map(c => ({...c, sourceText: c.text, text: c.text === "Where were you?" ? "أين كنت؟" : "عند البحيرة."}))}; },
    content: async id => { calls.push(["content", id]); return srtOf([[1, 3, "أين كنت يا مارتي؟"], [4, 6, "عند البحيرة."]]); },
    savePreference: async (...args) => { saves.push(args); return {applied: true}; }};
  const p = setup({subtitleFeed: feed, catalogId: ids, localStorage: arabicViewer()});
  p.av.getTotalTrackInfo = () => [{type: "AUDIO", index: 1, extra_info: '{"language":"eng"}'}];
  p.player.open(ozarkEpisode);
  p.av.ready();
  await settle();
  p.tick(0.5);
  assert.deepEqual(calls, [["search", "ar"]], "no Arabic online and no series translation: nothing automatic");
  p.button("Audio & subtitles").click();
  await settle();
  assert.match(p.root.textContent, /No Arabic subtitles online for this title\./);
  p.button("Translate to Arabic").click();
  await settle();
  assert.deepEqual(calls.slice(1, 4), [["search", "en"], ["file", 21], ["translate", "ar", 21, "en"]]);
  assert.ok(p.root.querySelectorAll("button").some(b => /^Translating to Arabic · 3 of 17/.test(b.textContent)));
  [...p.timers.values()].filter(t => t.ms === 0).forEach(t => t.fn());
  await settle();
  assert.deepEqual(calls.find(c => c[0] === "lines"), ["lines", 2, "os:21|en|"]);
  p.tick(2);
  assert.deepEqual(shownLines(p), ["أين كنت؟"], "a translated line while the whole file is still running");
  finish();
  await settle();
  assert.deepEqual(calls.at(-1), ["content", translationId]);
  p.tick(2.2);
  assert.deepEqual(shownLines(p), ["أين كنت يا مارتي؟"]);
  const exact = saves.filter(s => s[0] === "1:episode:e1").at(-1);
  assert.equal(subtitleFeedAPI.translationIdOf(exact[1]), translationId);
  assert.deepEqual(saves.find(s => s[0] === "1:series:show")[1], {kind: "EMBEDDED", embedded: {language: "ar"}},
    "the series follows: Android and the next episode read Arabic");
  const remembered = JSON.parse(p.win.localStorage.getItem("openiptv.tv.subtitle-online.v1/device"));
  assert.equal(remembered.series["1:series:show"].translated, true);
  p.player.close();
});

test("an English request saves the English download or translates an available foreign file", async () => {
  for (const englishAvailable of [true, false]) {
    const translations = [], saves = [], downloads = [];
    const language = englishAvailable ? "en" : "fr";
    const file = osItem(21, language);
    const feed = {preference: async () => null, translations: async () => [],
      search: async (id, langs) => searchReply(!langs.length || langs.includes(language) ? [file] : []),
      file: async (id, fileId) => {
        downloads.push(fileId);
        return srtOf([[1, 3, englishAvailable ? "Hello" : "Bonjour"]]);
      },
      translate: async request => {
        translations.push([request.source.language, request.target]);
        return {id: "a".repeat(32), status: "complete", targetLanguage: "en", sourceFileId: 21};
      },
      content: async () => srtOf([[1, 3, "Hello"]]),
      savePreference: async (id, selection) => { saves.push([id, selection]); }};
    const storage = memoryStore({"openiptv.tv.subtitles.v1": JSON.stringify([{viewer:"device", language:"en", enabled:false}])});
    const p = setup({subtitleFeed:feed, catalogId:ids, localStorage:storage});
    p.av.getTotalTrackInfo = () => [{type:"AUDIO", index:1, extra_info:'{"language":"eng"}'}];
    p.player.open(ozarkEpisode);
    p.av.ready();
    await settle();
    p.button("Audio & subtitles").click();
    await settle();
    p.button("Translate to English").click();
    await settle();
    p.tick(2);
    assert.deepEqual(downloads, [21]);
    assert.deepEqual(translations, englishAvailable ? [] : [["fr", "en"]]);
    assert.deepEqual(shownLines(p), ["Hello"]);
    assert.equal(saves.find(([id]) => id === "1:episode:e1")[1].open_subtitles.language, "en");
    p.player.close();
  }
});

test("the timing strip nudges by 0.1 s, OK makes the next line start now, Back closes and saves once", async () => {
  const saves = [];
  const selection = {kind: "OPEN_SUBTITLES", open_subtitles: {subtitle_id: "912", file_id: 12, language: "en", format: "srt", label: "Ozark"}};
  const feed = {preference: async mediaId => ({mediaId, selection, delayMs: 0}), translations: async () => [],
    search: async () => searchReply([]), file: async () => srtOf([[1, 2, "First"], [5, 7, "Second line"]]),
    savePreference: async (...args) => { saves.push(args); return {applied: true}; }};
  const p = setup({subtitleFeed: feed, catalogId: ids, localStorage: memoryStore()});
  // A fixed clock: the renderer runs ahead of playhead reports by wall time, and a slow
  // machine must not move "now" between the report and the OK press.
  p.win.performance = {now: () => 1000};
  p.av.getTotalTrackInfo = () => [];
  p.player.open(movie);
  await settle();
  p.av.ready();
  await settle();
  p.tick(3);
  p.button("Audio & subtitles").click();
  await settle();
  p.button("Timing").click();
  p.button("Adjust timing with ◀ ▶").click();
  const strip = p.root.querySelectorAll("section").find(n => n.className === "tvp-sync");
  assert.equal(strip.hidden, false);
  assert.match(strip.textContent, /OK when you hear: “Second line”/);
  p.key(39); p.key(39); p.key(37);
  assert.match(strip.textContent, /\+0\.1 s/);
  assert.equal(saves.length, 0, "nothing is written while the remote moves");
  p.key(13);
  assert.match(strip.textContent, /−2\.0 s/, "the next line (0:05) now starts at the playhead (0:03)");
  p.tick(3.1);
  assert.deepEqual(shownLines(p), ["Second line"]);
  p.key(10009);
  assert.equal(strip.hidden, true);
  await settle();
  assert.deepEqual(saves.at(-1), ["1:movie:film", selection, -2000]);
  p.key(39);
  assert.equal(saves.length, 1, "arrows seek again once the strip is closed");
  p.player.close();
});

test("an episode prepared ahead opens with its subtitle, and preparation starts only after real watching", async () => {
  const preparedKey = "openiptv.tv.subtitle-online.v1/device";
  const storage = memoryStore({[preparedKey]: JSON.stringify({series: {"1:series:show": {language: "ar", translated: true, at: 1}},
    prepared: {"1:episode:e2": {kind: "file", fileId: 77, subtitleId: "977", language: "ar", label: "Ozark.S01E02", at: 1, policy: "ar|translated"}}})});
  const calls = [];
  const feed = {preference: async () => null, translations: async () => [],
    search: async (id, langs, o) => { calls.push(["search", id, langs[0], o?.purpose]); return searchReply([]); },
    file: async (id, fileId) => { calls.push(["file", id, fileId]); return srtOf([[1, 3, "الحلقة الثانية"]]); },
    savePreference: async (...args) => { calls.push(["save", args[0]]); return {}; }};
  const p = setup({subtitleFeed: feed, catalogId: ids, localStorage: storage});
  const queue = [ozarkEpisode, {...ozarkEpisode, id: "e2", number: 2}, {...ozarkEpisode, id: "e3", number: 3}];
  p.av.getTotalTrackInfo = () => [];
  p.av.getDuration = () => 3600000;
  p.player.open(queue[1], {episodes: queue});
  await settle();
  assert.deepEqual(calls.filter(c => c[0] === "file"), [["file", "1:episode:e2", 77]], "no search: the prepared file loads at once");
  p.av.ready();
  await settle();
  p.tick(2);
  assert.deepEqual(shownLines(p), ["الحلقة الثانية"]);
  assert.ok(calls.some(c => c[0] === "save" && c[1] === "1:episode:e2"));
  for (let t = 3; t < 200; t++) p.tick(t);
  await settle();
  assert.ok(!calls.some(c => c[0] === "search" && c[1] === "1:episode:e3"), "three minutes is a zap, not demand");
  for (let t = 200; t < 320; t++) p.tick(t);
  await settle();
  assert.deepEqual(calls.find(c => c[0] === "search" && c[1] === "1:episode:e3"), ["search", "1:episode:e3", "en", "prepare"]);
  p.player.close();
});

test("after picking English once, Translate still offers Arabic", async () => {
  const feed = {preference: async () => null, translations: async () => [], savePreference: async () => ({}),
    search: async (id, langs) => searchReply(langs[0] === "en" ? [osItem(21, "en")] : []),
    file: async () => srtOf([[1, 3, "Where were you?"]])};
  const p = setup({subtitleFeed: feed, catalogId: ids, localStorage: arabicViewer()});
  p.av.getTotalTrackInfo = () => [];
  p.player.open(ozarkEpisode);
  p.av.ready();
  await settle();
  p.button("Audio & subtitles").click();
  await settle();
  p.button("English").click();
  await settle();
  p.tick(2);
  assert.deepEqual(shownLines(p), ["Where were you?"]);
  p.button("Audio & subtitles").click();
  await settle();
  assert.ok(p.button("Translate to Arabic"), "English became the last choice, but Arabic is still the way forward");
  assert.equal(p.button("Translate to English"), undefined);
  p.player.close();
});

test("review fixes: a built-in pick during stream sync draws, the strip passes Stop on, Reset ends sync, a reconnect keeps the reference", async () => {
  const feed = {preference: async () => null, translations: async () => [], savePreference: async () => ({}),
    search: async () => searchReply([osItem(12, "ar")]), file: async () => srtOf([[1, 3, "مرحبا"], [5, 7, "ثانية"]])};
  const open = () => {
    const p = setup({subtitleFeed: feed, catalogId: ids, localStorage: arabicViewer()});
    p.av.getTotalTrackInfo = () => [{type: "TEXT", index: 3, extra_info: '{"track_lang":""}'}];
    p.player.open(ozarkEpisode);
    p.av.ready();
    return p;
  };
  const p = open();
  await settle();
  p.tick(2);
  assert.deepEqual(shownLines(p), ["مرحبا"], "the online file shows; track 3 is only the reference");
  p.button("Audio & subtitles").click();
  await settle();
  p.button("Subtitle 1").click();
  p.av.listener.onsubtitlechange("2500", "The built-in line");
  assert.deepEqual(shownLines(p), ["The built-in line"]);
  p.player.close();

  const strip = open();
  await settle();
  strip.tick(2);
  strip.button("Audio & subtitles").click();
  await settle();
  strip.button("Timing").click();
  assert.ok(strip.button("Stop syncing to the video"));
  strip.button("Adjust timing with ◀ ▶").click();
  const syncStrip = strip.root.querySelectorAll("section").find(n => n.className === "tvp-sync");
  strip.key(39); strip.key(39);
  strip.key(38);
  assert.match(syncStrip.textContent, /0\.0 s/, "▲ clears the viewer's nudges");
  assert.match(syncStrip.textContent, /▲ Stop syncing/, "and keeps stream sync");
  strip.key(38);
  assert.match(syncStrip.textContent, /▲ again: stop syncing to the video/, "one more press is asked for");
  strip.key(38);
  strip.key(10009);
  strip.button("Audio & subtitles").click();
  await settle();
  strip.button("Timing").click();
  assert.ok(strip.button("Sync to the video’s subtitles"), "the second ▲ turned stream sync off");
  strip.button("Adjust timing with ◀ ▶").click();
  strip.key(413);
  assert.equal(strip.player.isOpen(), false, "Stop still stops playback while the strip is open");

  const reconnect = open();
  await settle();
  reconnect.tick(20);
  const first = reconnect.av.listener;
  first.onerror("PLAYER_ERROR_CONNECTION_FAILED");
  [...reconnect.timers.values()].find(timer => timer.ms === 350).fn();
  const before = reconnect.av.calls.length;
  reconnect.av.ready();
  await settle();
  assert.deepEqual(reconnect.av.calls.slice(before).filter(c => Array.isArray(c) && c[0] === "TEXT").at(-1), ["TEXT", 3],
    "the new decoder listens to the reference track again");
  reconnect.player.close();
});

test("review fixes: picking another file ends a running translation, and its Arabic row isn't stuck", async () => {
  let wait;
  const feed = {preference: async () => null, translations: async () => [], savePreference: async () => ({}),
    translatedCues: async () => ({label: "", cues: []}), translateCues: async r => ({label: "", cues: []}),
    search: async (id, langs) => searchReply(langs[0] === "en" ? [osItem(21, "en"), osItem(22, "en", {release: "Ozark.S01E01.SDH", hearing_impaired: true})] : []),
    file: async (id, fileId) => srtOf([[1, 3, fileId === 22 ? "[door slams] Where were you?" : "Where were you?"]]),
    translate: async () => ({id: "d".repeat(32), status: "running", translatedBatches: 0, totalBatches: 17, targetLanguage: "ar", sourceFileId: 21}),
    waitFor: (id, o) => new Promise((resolve, reject) => { wait = {resolve, reject}; o.signal.addEventListener("abort", () => reject(new Error("aborted"))); })};
  const p = setup({subtitleFeed: feed, catalogId: ids, localStorage: arabicViewer()});
  p.av.getTotalTrackInfo = () => [];
  p.player.open(ozarkEpisode);
  p.av.ready();
  await settle();
  p.button("Audio & subtitles").click();
  await settle();
  p.button("Translate to Arabic").click();
  await settle();
  assert.ok(p.root.querySelectorAll("button").some(b => b.textContent.startsWith("Translating to Arabic")));
  const sdh = p.root.querySelectorAll("button").find(b => b.textContent.endsWith("Ozark S01E01 SDH"));
  assert.equal(sdh.textContent, "500 downloads · SDH" + "Ozark S01E01 SDH", "what helps the choice first, the release (spaced) second");
  sdh.click();
  await settle();
  p.tick(2);
  assert.deepEqual(shownLines(p), ["[door slams] Where were you?"]);
  assert.ok(!p.root.querySelectorAll("button").some(b => b.textContent.startsWith("Translating")), "the old job is gone");
  assert.equal(p.root.querySelectorAll("p").find(n => n.className.startsWith("tvp-sub-status")).hidden, true, "and so is its status line");
  assert.ok(p.button("Translate to Arabic"), "and can be started again");
  p.player.close();
});

test("on the TV: no tracks while AVPlay seeks is not 'no Arabic'; the pick and stream sync wait for the list", async () => {
  const calls = [];
  const feed = {preference: async () => null, translations: async () => [], savePreference: async () => ({}),
    search: async () => { calls.push("search"); return searchReply([osItem(12, "ar")]); }, file: async () => srtOf([[1, 3, "مرحبا"]])};
  const p = setup({subtitleFeed: feed, catalogId: ids, localStorage: arabicViewer()});
  let listed = false;
  p.av.getTotalTrackInfo = () => listed ? [{type: "TEXT", index: 5, extra_info: '{"track_lang":""}'}, {type: "AUDIO", index: 1, extra_info: '{"language":"eng"}'}] : [];
  p.player.open(ozarkEpisode);
  p.av.ready();
  await settle();
  p.tick(1);
  await settle();
  assert.deepEqual(calls, [], "nothing decided while the track list is empty");
  listed = true;
  p.tick(2);
  await settle();
  assert.deepEqual(calls, ["search"]);
  p.tick(5);
  await settle();
  assert.deepEqual(p.av.calls.filter(c => Array.isArray(c) && c[0] === "TEXT").at(-1), ["TEXT", 5], "stream sync starts once tracks are listed");
  p.player.close();
});

test("on the TV: AVPlay refusing the reference track while it settles is retried until it holds", async () => {
  const feed = {preference: async () => null, translations: async () => [], savePreference: async () => ({}),
    search: async () => searchReply([osItem(12, "ar")]), file: async () => srtOf([[1, 3, "مرحبا"]])};
  const p = setup({subtitleFeed: feed, catalogId: ids, localStorage: arabicViewer()});
  p.av.getTotalTrackInfo = () => [{type: "TEXT", index: 2, extra_info: '{"track_lang":""}'}, {type: "AUDIO", index: 1, extra_info: '{"language":"eng"}'}];
  const select = p.av.setSelectTrack.bind(p.av);
  let refuse = true;
  p.av.setSelectTrack = (type, index) => { if (refuse && type === "TEXT") throw new Error("InvalidStateError"); select(type, index); };
  const records = [];
  const onlineModule = require("../app/subtitle-online.js"), real = onlineModule.streamSync;
  onlineModule.streamSync = o => { const sync = real(o); return Object.assign({}, sync, {record: (...a) => { records.push(a); return sync.record(...a); }}); };
  try {
    p.player.open(ozarkEpisode);
    p.av.ready();
    await settle();
    p.tick(1);
    await settle();
    p.av.listener.onsubtitlechange("2000", "while refused");
    assert.deepEqual(records, [], "the gate stays shut while the selection didn't hold");
    refuse = false;
    p.tick(2); p.tick(3.5);
    p.av.listener.onsubtitlechange("2000", "now recorded");
    assert.equal(records.length, 1);
    assert.equal(records[0][2], "now recorded");
  } finally {
    onlineModule.streamSync = real;
    p.player.close();
  }
});

test("review: one title the catalog can't identify doesn't switch online help off for other titles", async () => {
  const searched = [];
  const failure = (json, code = "") => Object.assign(new Error("HTTP 404"), {status: 404, code: "not_found", serverJSON: json, serverCode: code});
  let next = failure(true);
  const feed = {preference: async () => null, translations: async () => [], savePreference: async () => ({}),
    search: async id => { searched.push(id); if (next) { const e = next; next = null; throw e; } return searchReply([osItem(12, "ar")]); },
    file: async () => srtOf([[1, 3, "مرحبا"]])};
  const p = setup({subtitleFeed: feed, catalogId: ids, localStorage: arabicViewer()});
  const audio = () => [{type: "AUDIO", index: 1, extra_info: '{"language":"eng"}'}];
  p.av.getTotalTrackInfo = audio;
  p.player.open(ozarkEpisode);
  p.av.ready();
  await settle();
  p.player.open({...ozarkEpisode, id: "e2", number: 2});
  p.av.ready();
  await settle();
  assert.deepEqual(searched, ["1:episode:e1", "1:episode:e2"], "a JSON 404 is about that title only");
  next = Object.assign(failure(false), {});
  p.player.open({...ozarkEpisode, id: "e3", number: 3});
  p.av.ready();
  await settle();
  p.player.open({...ozarkEpisode, id: "e4", number: 4});
  p.av.ready();
  await settle();
  assert.deepEqual(searched.slice(2), ["1:episode:e3"], "a catalog without the route pauses online help for every title");
  p.player.close();
});

test("review: next-episode preparation stops when the player closes, and the align worker goes with it", async () => {
  const signals = [], closed = [];
  const alignModule = require("../app/subtitle-align.js"), realWorker = alignModule.worker;
  const made = [];
  alignModule.worker = win => { const w = realWorker(win); made.push(true); return Object.assign({}, w, {close() { closed.push(true); w.close(); }}); };
  const storage = arabicViewer();
  storage.setItem("openiptv.tv.subtitle-online.v1/device", JSON.stringify({series: {"1:series:show": {language: "ar", translated: true, at: 1}}}));
  const english = srtOf([[1, 3, "Hello"]]);
  const feed = {preference: async () => null, translations: async () => [], savePreference: async () => ({}),
    search: async id => id.endsWith(":e2") ? {identity: subtitlePolicy.parseIdentity({type: "episode", title: "Ozark", season: 1, episode: 2}),
      results: subtitlePolicy.parseResults([osItem(13, "en", {episode: 2, release: "Ozark.S01E02"})])} : searchReply([osItem(12, "ar")]),
    file: async (id, fileId) => fileId === 13 ? Array.from({length: 60}, (_, i) => `${i + 1}\n00:${String(10 + i % 40).padStart(2, "0")}:00,000 --> 00:${String(10 + i % 40).padStart(2, "0")}:02,000\nLine ${i}\n`).join("\n") : english,
    translate: async () => ({id: "e".repeat(32), status: "running", translatedBatches: 0, totalBatches: 3, targetLanguage: "ar", sourceFileId: 13}),
    waitFor: (id, o) => new Promise((resolve, reject) => { signals.push(o.signal); o.signal.addEventListener("abort", () => reject(Object.assign(new Error("stopped"), {code: "aborted"}))); })};
  try {
    const p = setup({subtitleFeed: feed, catalogId: ids, localStorage: storage});
    const queue = [ozarkEpisode, {...ozarkEpisode, id: "e2", number: 2}];
    p.av.getTotalTrackInfo = () => [{type: "TEXT", index: 3, extra_info: '{"track_lang":""}'}, {type: "AUDIO", index: 1, extra_info: '{"language":"eng"}'}];
    p.av.getDuration = () => 3600000;
    p.player.open(queue[0], {episodes: queue});
    p.av.ready();
    await settle();
    for (let t = 1; t < 320; t++) p.tick(t);
    await settle(12);
    assert.equal(signals.length, 1, "the next episode's translation is being waited for");
    assert.equal(signals[0].aborted, false);
    p.player.close();
    assert.equal(signals[0].aborted, true, "closing the player stops the wait");
    assert.equal(made.length, 1, "one align worker served the file check");
    assert.ok(closed.length >= 1, "and terminates the align worker");
  } finally { alignModule.worker = realWorker; }
});

// Rating from the paused screen (rating-prompt.js) with the real activity outbox.
function rated(t, options = {}) {
  const api = require("../app/profile-activity.js");
  const data = new Map(), events = [];
  const storage = {get length() {return data.size;}, key:i=>[...data.keys()][i], getItem:k=>data.get(k) ?? null,
    setItem:(k,v)=>data.set(k,v), removeItem:k=>data.delete(k)};
  const session = {status:()=>({scope:"viewer"}), async catalog(path,{body}) {
    const rows = body.recommendation_events || [];
    events.push(...rows);
    return {results:rows.map(row=>({event_id:row.event_id,kind:"recommendation_event",accepted:true,state_applied:true}))};
  }};
  const app = api.create({storage,session,scope:"viewer",providerId:"source",
    identify:item=>({...item,catalogId:"1:"+item.kind+":"+item.id,accountScope:"viewer",accountProviderId:"source"})});
  t.after(()=>app.close());
  const p = setup({activity:app, localStorage:storage, viewerScope:"viewer", ...options});
  let now = 0;
  p.win.performance = {now:()=>now};
  p.watch = (from, to) => { for (let i = from; i <= to; i++) { now += 1000; p.tick(i); } };
  p.timer = ms => [...p.timers.values()].filter(t => t.ms === ms).at(-1);
  p.ratings = async () => { await new Promise(setImmediate); while (app.pending()) await app.flush();
    return events.filter(e => ["loved_it","liked_it","not_my_thing","clear_rating"].includes(e.event_type)); };
  p.row = () => p.root.querySelectorAll("div").find(n => n.className === "tvp-rate");
  p.shown = () => { const row = p.row(); return row && !row.hidden ? row.children.filter(n => n.tag === "button" && !n.hidden).map(n => n.textContent) : []; };
  p.storage = data;
  return p;
}

test("pausing a movie offers Loved it · Liked it · Not for me after a moment; OK rates, again clears; Resume is untouched", async t => {
  const p = rated(t);
  p.player.open(movie); p.av.ready(); p.watch(1, 30);
  // A quick toggle never builds anything.
  p.key(19);
  assert.ok(p.timer(3000), "the choices wait three seconds");
  p.key(415);
  assert.equal(p.timer(3000), undefined);
  assert.equal(p.row(), undefined, "nothing was built for a quick toggle");
  assert.equal(p.av.calls.at(-1), "play");
  // A real pause: Play is focused and the row appears under the buttons, without taking focus.
  p.key(19); p.timer(3000).fn();
  assert.deepEqual(p.shown(), ["Loved it", "Liked it", "Not for me"]);
  assert.match(p.row().textContent, /^Rate this movie/);
  assert.equal(p.doc.activeElement, p.button("Play"));
  // Down reaches the choices; OK rates, the selected one again clears, another choice rates.
  p.key(40); assert.equal(p.doc.activeElement, p.button("Loved it"));
  p.key(13); assert.equal(p.button("Loved it").attributes["aria-pressed"], "true");
  assert.match(p.row().textContent, /Thanks, your picks will follow this$/);
  p.key(13); assert.equal(p.button("Loved it").attributes["aria-pressed"], "false");
  assert.match(p.row().textContent, /Rating cleared$/);
  p.key(39); assert.equal(p.doc.activeElement, p.button("Liked it"));
  p.key(13);
  assert.equal(p.av.calls.at(-1), "pause", "rating never resumes");
  // Up returns to Play; OK there resumes at once. Play/Pause from a choice resumes too.
  p.key(38); assert.equal(p.doc.activeElement, p.button("Play"));
  p.key(13); assert.equal(p.av.calls.at(-1), "play");
  assert.deepEqual(p.shown(), ["Loved it", "Liked it", "Not for me"], "Resume leaves the row until the panel hides");
  p.timer(5000).fn();
  assert.equal(p.row().hidden, true, "it goes with the panel");
  // The next pause shows the rating compactly; OK opens the choices on it.
  p.watch(31, 32); p.key(10252); p.timer(3000).fn();
  assert.deepEqual(p.shown(), ["Liked it"]);
  assert.match(p.row().textContent, /^Your rating/);
  p.key(40); p.key(13);
  assert.deepEqual(p.shown(), ["Loved it", "Liked it", "Not for me"]);
  assert.deepEqual([p.doc.activeElement.textContent, !!p.doc.activeElement.hidden], ["Liked it", false]);
  p.key(10252); assert.equal(p.av.calls.at(-1), "play", "Play/Pause from a choice resumes");
  const events = await p.ratings();
  assert.deepEqual(events.map(e => e.event_type), ["loved_it", "clear_rating", "liked_it"]);
  assert.ok(events.every(e => e.media_id === "1:movie:film" && e.surface === "player_pause"));
  p.player.close();
});

test("the question waits for a real watch, asks a title once, and never appears for device-only viewing", async t => {
  const p = rated(t);
  p.player.open(movie); p.av.ready(); p.watch(1, 5);
  p.key(19); p.timer(3000).fn();
  assert.equal(p.row(), undefined, "five seconds of a 90-second title is too early");
  p.key(415); p.watch(6, 25);
  p.key(19); p.timer(3000).fn();
  assert.deepEqual(p.shown(), ["Loved it", "Liked it", "Not for me"], "a quarter of it has played");
  p.key(415); p.timer(5000).fn();
  p.key(19); p.timer(3000).fn();
  assert.deepEqual(p.shown(), ["Rate this movie"], "asked once: now one quiet chip");
  p.player.close();
  // Another day, the same title: still the chip, never the question again.
  const again = rated(t);
  for (const [k, v] of p.storage) again.storage.set(k, v);
  again.player.open(movie, {}); again.av.ready(); again.watch(1, 30);
  again.key(19); again.timer(3000).fn();
  assert.deepEqual(again.shown(), ["Rate this movie"]);
  again.player.close();
  // Device-only viewing: no timer, no row.
  const plain = setup();
  plain.player.open(movie); plain.av.ready(); plain.tick(30);
  plain.key(19);
  assert.equal([...plain.timers.values()].some(t => t.ms === 3000), false);
  plain.player.close();
});

test("an episode rates its series; an episode reached from the one before asks at once; a resume counts as watched", async t => {
  const p = rated(t);
  const show = [{...episodes[0], season: 1, number: 1}, {...episodes[1], season: 1, number: 2}];
  p.player.open(show[0], {episodes: show}); p.av.ready(); p.watch(1, 25);
  p.key(10233); p.av.ready(); p.watch(1, 2); // Next episode, two seconds in
  p.key(19); p.timer(3000).fn();
  assert.match(p.row().textContent, /^Rate this show/);
  p.key(40); p.key(39); p.key(39); p.key(13);
  const events = await p.ratings();
  assert.deepEqual(events.map(e => [e.event_type, e.media_id, e.surface]), [["not_my_thing", "1:series:show", "player_pause"]]);
  p.player.close();
  // A movie resumed at 80 s has been watched, even a second into this attempt.
  const resumed = rated(t, {saved: {position: 80, duration: 90, completed: false}});
  resumed.player.open(movie); resumed.av.ready();
  assert.equal(resumed.av.calls.includes("play"), false);
  assert.equal(resumed.av.seeks[0].target, 80000);
  resumed.av.seeks[0].success(); resumed.watch(81, 82);
  resumed.key(19); resumed.timer(3000).fn();
  assert.deepEqual(resumed.shown(), ["Loved it", "Liked it", "Not for me"]);
  resumed.player.close();
});

test("a rejected resume gives no watched-time credit to the pause rating", async t => {
  const p=rated(t,{saved:{position:80,duration:90}});
  p.player.open(movie); p.av.ready(); p.av.seeks[0].fail(); p.tick(.25); p.av.seeks[1].fail();
  await flush(); p.av.ready(); p.watch(1,2); p.key(19); p.timer(3000).fn();
  assert.deepEqual(p.shown(),[]); p.player.close();
});

test("a season finale asks in Up Next without stopping autoplay; a movie's end asks once and Back skips it", async t => {
  const p = rated(t);
  const show = [{...episodes[0], season: 1, number: 10}, {...episodes[1], season: 2, number: 1}];
  p.player.open(show[0], {episodes: show}); p.av.ready(); p.watch(1, 61);
  assert.equal(p.doc.activeElement, p.button("Play now (9)"));
  const finale = p.root.querySelectorAll("section").find(n => n.className === "tvp-up-next");
  assert.match(finale.textContent, /How’s this show\?Loved itLiked itNot for me/);
  p.key(40); p.key(40); assert.equal(p.doc.activeElement.textContent, "Loved it");
  const seeks = p.av.seeks.length;
  p.key(39); assert.equal(p.doc.activeElement.textContent, "Liked it");
  assert.equal(p.av.seeks.length, seeks, "Left/Right on a choice don't seek");
  p.key(13);
  p.key(38); assert.equal(p.doc.activeElement, p.button("Watch credits"));
  p.watch(62, 71);
  assert.match(p.av.active, /e2/, "the countdown kept running");
  assert.deepEqual((await p.ratings()).map(e => [e.event_type, e.media_id, e.surface]), [["liked_it", "1:series:show", "player_end"]]);
  // Within a season, Up Next asks nothing.
  const same = rated(t);
  const season = [{...episodes[0], season: 1}, {...episodes[1], season: 1}];
  same.player.open(season[0], {episodes: season}); same.av.ready(); same.watch(1, 61);
  assert.doesNotMatch(same.root.querySelectorAll("section").find(n => n.className === "tvp-up-next").textContent, /Loved it/);
  same.player.close();
  // A movie's end: "How was it?" under Replay; Back hides it with the panel, then leaves.
  const end = rated(t);
  end.player.open(movie); end.av.ready(); end.watch(1, 34); end.av.listener.onstreamcompleted();
  assert.match(end.row().textContent, /^How was it\?/);
  assert.equal(end.doc.activeElement, end.button("Replay"));
  end.key(40); assert.equal(end.doc.activeElement, end.button("Loved it"));
  end.key(10009);
  assert.equal(end.row().hidden, true);
  assert.equal(end.player.isOpen(), true);
  end.key(10009);
  assert.equal(end.player.isOpen(), false);
  // Once: watching it to the end again shows nothing new to answer.
  end.player.open(movie, {startOver: true}); end.av.ready(); end.watch(1, 34); end.av.listener.onstreamcompleted();
  assert.deepEqual(end.shown(), ["Rate this movie"]);
  end.player.close();
});

test("Back from a focused pause rating hides the bar first, then closes the player, and live pause never schedules a rating", async t => {
  const p = rated(t);
  p.player.open(movie); p.av.ready(); p.watch(1, 30);
  p.key(19); p.timer(3000).fn(); p.key(40);
  assert.equal(p.doc.activeElement.textContent, "Loved it");
  assert.equal(p.key(10009), true);
  assert.equal(p.player.isOpen(), true, "first Back hides the paused bar and rating choices");
  assert.equal(p.row().hidden, true);
  assert.equal(p.key(10009), true);
  assert.equal(p.player.isOpen(), false, "second Back closes the paused player");
  assert.deepEqual(await p.ratings(), [], "leaving rated nothing");
  // A live channel pauses with its own card; no rating timer, no row.
  p.player.open(live); p.av.ready(); p.tick(5);
  p.key(10252);
  assert.ok(p.root.querySelectorAll("section").some(n => n.className === "tvp-paused" && !n.hidden));
  for (const timer of [...p.timers.values()].filter(t => t.ms === 3000)) timer.fn();
  assert.equal(p.row(), undefined);
  p.player.close();
});

test("review: Watch credits on a mid-season episode asks nothing and keeps the finale's question; a closed Up Next drops the finale row", async t => {
  const p = rated(t);
  const season = [{...episodes[0], season: 1, number: 3}, {...episodes[1], season: 1, number: 4}];
  p.player.open(season[0], {episodes: season}); p.av.ready(); p.watch(1, 61);
  p.key(40); assert.equal(p.doc.activeElement, p.button("Watch credits"));
  p.key(13);
  p.watch(62, 90); p.av.listener.onstreamcompleted();
  assert.equal(p.player.isOpen(), true, "the credits ran to the end of the episode");
  assert.ok(!p.row() || p.row().hidden, "a mid-season episode's end is not the show's end");
  assert.equal([...p.storage.values()].some(v => String(v).includes("end:")), false, "the finale's question is still unasked");
  p.player.close();
  // The finale asks; seeking out of the credits closes Up Next and its question with it.
  const show = [{...episodes[0], season: 1, number: 10}, {...episodes[1], season: 2, number: 1}];
  p.player.open(show[0], {episodes: show}); p.av.ready(); p.watch(1, 61);
  const card = () => p.root.querySelectorAll("section").find(n => n.className === "tvp-up-next");
  const finaleRow = () => card().children.find(n => n.className === "tvp-rate");
  assert.equal(finaleRow().hidden, false);
  p.key(40); p.key(40); assert.equal(p.doc.activeElement.textContent, "Loved it");
  p.watch(40, 40); // a seek back: Up Next closes
  assert.equal(card().hidden, true);
  assert.equal(finaleRow().hidden, true);
  assert.equal(p.doc.activeElement, p.root, "focus leaves the hidden choices");
  p.watch(61, 62); // the credits again: the card reopens without a second question
  assert.equal(card().hidden, false);
  assert.equal(finaleRow().hidden, true);
  assert.deepEqual(await p.ratings(), []);
  p.player.close();
});

// ---------------------------------------------------------------- the file's own track names

const {mkv, slowHorses} = require("./mkv-fixture.cjs");
// A provider file served in chunks; `log` records reads, cancels and AVPlay's open in order.
function servedFile(bytes, log, {fail = false} = {}) {
  return async (url, init) => {
    log.push(["fetch", new URL(url).pathname, init.headers.Range]);
    if (fail) throw new Error("offline");
    let at = 0;
    return {status: 206, body: {getReader: () => ({
      async read() {
        if (init.signal.aborted) throw new Error("aborted");
        if (at >= bytes.length) return {done: true};
        const value = bytes.subarray(at, at + 512);
        at += value.length;
        return {done: false, value};
      },
      cancel() { log.push(["cancel"]); return Promise.resolve(); }
    })}};
  };
}
// AVPlay on the QN85D: audio languages, but blank subtitle tracks (Slow Horses S5E3).
const blankText = indexes => indexes.map(index => ({type: "TEXT", index, extra_info: '{"track_num":"0","track_lang":"","subtitle_type":"-1","fourCC":"text/plain"}'}));
const slowHorsesTracks = () => [{type: "AUDIO", index: 1, extra_info: '{"language":"eng","channels":"6","fourCC":"audio/x-eac3"}'},
  {type: "AUDIO", index: 2, extra_info: '{"language":"spa","channels":"6","fourCC":"audio/x-ac3"}'},
  {type: "VIDEO", index: 0, extra_info: '{"fourCC":"video/x-h265"}'}, ...blankText([3, 4, 5, 6, 7, 8])];
const subtitlesOn = {getCaptionValue: () => "CAPTION_ON"};
function headerPlayer(bytes, options = {}) {
  const log = [];
  const p = setup({extension: "mkv", tvinfo: subtitlesOn, localStorage: options.localStorage || memoryStore(), ...options});
  p.win.fetch = servedFile(bytes, log, options);
  p.win.AbortController = AbortController;
  const open = p.av.open;
  p.av.open = function (url) { log.push(["open"]); return open.call(this, url); };
  p.av.getTotalTrackInfo = options.tracks || slowHorsesTracks;
  return {p, log};
}
const sheetRows = p => p.root.querySelectorAll("button").map(b => b.textContent);

test("Slow Horses: the file's header names the tracks before AVPlay opens, and subtitles-on never lands on Forced", async () => {
  const localStorage = memoryStore();
  const {p, log} = headerPlayer(mkv(slowHorses), {localStorage});
  p.player.open({...movie, kind: "episode", id: "e3", seriesId: "slow"});
  assert.deepEqual(p.av.requests, [], "AVPlay waits for the header read");
  await settle();
  assert.deepEqual(log, [["fetch", "/e3.mkv", "bytes=0-262143"], ["cancel"], ["open"]], "one ranged read, closed before AVPlay connects");
  p.av.ready();
  p.tick(1);
  const selects = p.av.calls.filter(c => Array.isArray(c) && c[0] === "TEXT");
  assert.deepEqual(selects.at(-1), ["TEXT", 4], "English, not the default English Forced track 3");
  p.button("Audio & subtitles").click();
  const rows = sheetRows(p);
  for (const label of ["English · Forced", "English", "English (SDH)", "Arabic", "Spanish (Latin American)", "Chinese (Mandarin Simplified)"]) {
    assert.ok(rows.includes(label), label + " in " + JSON.stringify(rows));
  }
  assert.ok(!rows.some(r => /^Subtitle \d/.test(r)), "no bare Subtitle N");
  assert.equal(p.button("English").attributes["aria-pressed"], "true");
  p.button("English (SDH)").click();
  p.av.listener.onsubtitlechange("2500", "[DOOR CREAKS]\r\u0000");
  assert.deepEqual(shownLines(p), ["[DOOR CREAKS]"]);
  p.button("Audio").click();
  assert.ok(sheetRows(p).includes("English · 5.1 · Dolby Digital Plus"), JSON.stringify(sheetRows(p)));
  assert.ok(sheetRows(p).includes("Spanish (Latin American) · 5.1 · Dolby Digital"));
  p.player.close();

  // The same title again: names from this TV's memory, no second read.
  const again = headerPlayer(mkv(slowHorses), {localStorage});
  again.p.player.open({...movie, kind: "episode", id: "e3", seriesId: "slow"});
  assert.equal(again.p.av.requests.length, 1, "AVPlay opens at once");
  assert.deepEqual(again.log, [["open"]]);
  again.p.av.ready();
  again.p.button("Audio & subtitles").click();
  assert.ok(sheetRows(again.p).includes("English (SDH)"));
  again.p.player.close();
});

test("a header read that fails, an MP4 or a live channel never delays or blocks playback", async () => {
  const failing = headerPlayer(mkv(slowHorses), {fail: true});
  failing.p.player.open({...movie, id: "broken"});
  await settle();
  assert.deepEqual(failing.log.map(e => e[0]), ["fetch", "open"]);
  failing.p.av.ready();
  failing.p.button("Audio & subtitles").click();
  assert.ok(sheetRows(failing.p).includes("Subtitle 1"), "honest fallback when nothing is known");
  failing.p.player.close();

  const mp4 = headerPlayer(mkv(slowHorses), {extension: "mp4"});
  mp4.p.player.open(movie);
  assert.equal(mp4.p.av.requests.length, 1);
  assert.deepEqual(mp4.log, [["open"]]);
  mp4.p.player.close();

  const channel = headerPlayer(mkv(slowHorses));
  channel.p.player.open(live);
  assert.deepEqual(channel.log, [["open"]]);
  channel.p.player.close();

  // Closing during the read: AVPlay never opens for a title that was left.
  const left = headerPlayer(mkv(slowHorses));
  left.p.win.fetch = () => new Promise(() => {});
  left.p.player.open(movie);
  left.p.player.close();
  await settle();
  assert.deepEqual(left.p.av.requests, []);
});

test("styled (ASS) subtitles AVPlay leaves out are named and replaced by the same language online", async () => {
  const calls = [];
  const feed = {preference: async () => null, translations: async () => [],
    search: async (id, langs) => { calls.push(["search", langs[0]]); return searchReply([osItem(31, langs[0])]); },
    file: async (id, fileId, lang) => { calls.push(["file", fileId, lang]); return srtOf([[1, 3, "Long live the fighters."]]); },
    savePreference: async () => ({applied: true})};
  const dune = [{type: "video"}, {type: "audio", language: "eng", default: true},
    {type: "text", language: "eng", codec: "S_TEXT/ASS", default: true}, {type: "text", language: "dan", codec: "S_TEXT/ASS"}];
  // As on the QN85D with "Dune: Part Two" (4K -SC-): no TEXT track listed at all.
  const {p} = headerPlayer(mkv(dune), {subtitleFeed: feed, catalogId: ids,
    tracks: () => [{type: "AUDIO", index: 1, extra_info: '{"language":"eng","channels":"6","fourCC":"audio/x-eac3"}'}]});
  p.player.open(movie);
  await settle();
  p.av.ready();
  await settle();
  assert.deepEqual(calls.slice(0, 2), [["search", "en"], ["file", 31, "en"]], "English online, because the file's own English can't be drawn");
  p.tick(2);
  assert.deepEqual(shownLines(p), ["Long live the fighters."]);
  p.button("Audio & subtitles").click();
  const rows = sheetRows(p);
  assert.ok(rows.includes("Danish · styled subtitles this TV can’t show · find online"), JSON.stringify(rows));
  p.button("Danish · styled subtitles this TV can’t show · find online").click();
  await settle();
  // (The sheet also looks up its quick languages; the row asked for Danish.)
  assert.equal(calls.filter(c => c[0] === "search").at(-1)[1], "da");
  p.player.close();
});

test("a choice made blind as \"Subtitle 1\" that is really Forced gives way; a named choice of Forced is kept", async () => {
  const pick = async label => {
    const feed = {preference: async mediaId => ({mediaId, selection: {kind: "EMBEDDED", embedded: {track_id: "avplay:text:3", label}}, delayMs: 0}),
      translations: async () => [], savePreference: async () => ({applied: true})};
    const {p} = headerPlayer(mkv(slowHorses), {subtitleFeed: feed, catalogId: ids});
    p.player.open({...movie, kind: "episode", id: "e3", seriesId: "slow"});
    await settle();
    p.av.ready();
    await settle();
    p.tick(1);
    const selected = p.av.calls.filter(c => Array.isArray(c) && c[0] === "TEXT").at(-1);
    p.player.close();
    return selected;
  };
  assert.deepEqual(await pick("Subtitle 1"), ["TEXT", 4], "the owner's saved blind pick on Slow Horses S5E3");
  assert.deepEqual(await pick("English · Forced"), ["TEXT", 3]);
});

test("a slow header read doesn't eat into AVPlay's stall budget", async () => {
  const {p} = headerPlayer(mkv(slowHorses));
  let deliver;
  const served = p.win.fetch;
  p.win.fetch = (url, init) => new Promise(resolve => { deliver = () => resolve(served(url, init)); });
  p.player.open({...movie, id: "slow-start"});
  await settle();
  const stall = () => [...p.timers.values()].filter(t => t.ms === 20000);
  assert.equal(stall().length, 1, "the watchdog runs while the header is read");
  const before = stall()[0];
  deliver();
  await settle();
  assert.equal(p.av.requests.length, 1);
  assert.equal(stall().length, 1);
  assert.notEqual(stall()[0], before, "re-armed when AVPlay opens");
  p.player.close();
});

test("an episode the TV couldn't read is named from the catalog's probe of the same file", async () => {
  const probe = [{index: 1, kind: "audio", codec: "eac3", language: "eng"}, {index: 3, kind: "subtitle", codec: "subrip", language: "eng", title: "Forced", forced: true, default: true},
    {index: 4, kind: "subtitle", codec: "subrip", language: "eng"}, {index: 5, kind: "subtitle", codec: "subrip", language: "eng", title: "SDH", hearing_impaired: true},
    {index: 6, kind: "subtitle", codec: "subrip", language: "ara"}];
  const feed = {preference: async () => null, translations: async () => [], savePreference: async () => ({applied: true})};
  const {p, log} = headerPlayer(mkv(slowHorses), {fail: true, subtitleFeed: feed, catalogId: ids,
    observedSubtitles: async () => ({observed: [], streamTracks: probe}),
    tracks: () => slowHorsesTracks().filter(t => t.type !== "TEXT" || t.index <= 6)});
  p.player.open({...ozarkEpisode, id: "e3"});
  await settle();
  assert.deepEqual(log.map(e => e[0]), ["fetch", "open"], "the TV tried its own read first");
  p.av.ready();
  await settle();
  p.tick(1);
  assert.deepEqual(p.av.calls.filter(c => Array.isArray(c) && c[0] === "TEXT").at(-1), ["TEXT", 4]);
  p.button("Audio & subtitles").click();
  for (const label of ["English · Forced", "English", "English (SDH)", "Arabic"]) assert.ok(sheetRows(p).includes(label), label);
  p.player.close();
});

test("an episode that already carries the catalog's probe opens without a header read", () => {
  const {p, log} = headerPlayer(mkv(slowHorses));
  const sub = (index, language, extra) => ({index, kind: "subtitle", codec: "subrip", language, ...extra});
  p.player.open({...movie, kind: "episode", id: "e9", seriesId: "slow", streamTracks: [sub(3, "eng", {title: "Forced", forced: true}),
    sub(4, "eng"), sub(5, "eng", {title: "SDH", hearing_impaired: true}), sub(6, "ara"), sub(7, "spa"), sub(8, "chi")]});
  assert.deepEqual(log, [["open"]]);
  p.av.ready();
  p.tick(1);
  assert.deepEqual(p.av.calls.filter(c => Array.isArray(c) && c[0] === "TEXT").at(-1), ["TEXT", 4]);
  p.player.close();
});

// ---------------------------------------------------------------- review follow-up

// A provider read that only ends when aborted; its cancel takes a few real milliseconds.
function hangingFile(log) {
  return (url, init) => {
    const path = new URL(url).pathname;
    log.push(["fetch", path]);
    return Promise.resolve({status: 206, body: {getReader: () => ({
      read: () => new Promise((_, fail) => init.signal.addEventListener("abort", () => fail(new Error("aborted")))),
      cancel() { log.push(["cancel", path]); return new Promise(resolve => setTimeout(() => { log.push(["cancelled", path]); resolve(); }, 5)); }
    })}});
  };
}
const realWait = ms => new Promise(resolve => setTimeout(resolve, ms));

test("a header read is aborted when its title is left, and the next title's AVPlay waits until it has let go", async () => {
  const {p, log} = headerPlayer(mkv(slowHorses));
  p.win.fetch = hangingFile(log);
  p.player.open({...movie, id: "first"});
  await settle();
  assert.deepEqual(log, [["fetch", "/first.mkv"]]);
  // Another title (an MP4: no read of its own) while the first is still reading.
  p.provider.streamUrl = item => "http://fixture.invalid/" + item.id + (item.id === "second" ? ".mp4" : ".mkv");
  p.player.open({...movie, id: "second"});
  await settle();
  // Under load the first read may already have let go here, so check order, not timing:
  // AVPlay never opens while the first read still holds the connection.
  const step = name => log.findIndex(entry => entry[0] === name);
  assert.ok(!p.av.requests.length || (step("cancelled") >= 0 && step("cancelled") < step("open")),
    "AVPlay doesn't open while the first read still holds the connection");
  await realWait(20);
  await settle();
  assert.deepEqual(log, [["fetch", "/first.mkv"], ["cancel", "/first.mkv"], ["cancelled", "/first.mkv"], ["open"]]);
  assert.deepEqual(p.av.requests.map(u => new URL(u).pathname), ["/second.mp4"]);
  p.player.close();

  // Back during the read: the read stops and AVPlay never opens.
  const back = headerPlayer(mkv(slowHorses));
  back.p.win.fetch = hangingFile(back.log);
  back.p.player.open({...movie, id: "left"});
  await settle();
  back.p.player.close();
  await realWait(20);
  await settle();
  assert.deepEqual(back.log, [["fetch", "/left.mkv"], ["cancel", "/left.mkv"], ["cancelled", "/left.mkv"]]);
  assert.deepEqual(back.p.av.requests, []);
});

const fileOf = text => mkv([{type: "video"}, {type: "audio", language: "eng", default: true}, ...text]);
const avTracks = (audio, text) => () => [{type: "AUDIO", index: 1, extra_info: JSON.stringify({language: audio, channels: "6"})}, ...blankText(text)];
async function pickedTrack(file, tracks, options = {}) {
  const {p} = headerPlayer(file, {tracks, ...options});
  p.player.open({...movie, id: options.id || "pick"});
  await settle();
  p.av.ready();
  await settle();
  p.tick(1);
  return {p, selected: p.av.calls.filter(c => Array.isArray(c) && c[0] === "TEXT").at(-1)};
}

test("a file whose only subtitles are flagged Forced still shows them, and looks for full ones online", async () => {
  const searches = [];
  const feed = {preference: async () => null, translations: async () => [], savePreference: async () => ({applied: true}),
    search: async (id, langs) => { searches.push(langs[0]); return searchReply([]); }};
  const {p, selected} = await pickedTrack(fileOf([{type: "text", language: "eng", forced: true, default: true}]), avTracks("eng", [2]),
    {subtitleFeed: feed, catalogId: ids});
  assert.deepEqual(selected, ["TEXT", 2], "muxers mislabel: something beats nothing");
  await settle();
  assert.deepEqual(searches, ["en"], "a full English file is looked for");
  p.player.close();
});

test("with no language chosen, the file's own default full track wins over the heard language", async () => {
  // Korean audio; English subtitles marked default, Korean not.
  const korean = fileOf([{type: "text", language: "kor"}, {type: "text", language: "eng", default: true}]);
  const {p, selected} = await pickedTrack(korean, avTracks("kor", [2, 3]));
  assert.deepEqual(selected, ["TEXT", 3]);
  p.player.close();
  // A forced track marked default (Slow Horses) is never the default pick; nor is "every track default".
  const everyDefault = fileOf([{type: "text", language: "kor", default: true}, {type: "text", language: "eng", default: true}]);
  const heard = await pickedTrack(everyDefault, avTracks("kor", [2, 3]), {id: "every"});
  assert.deepEqual(heard.selected, ["TEXT", 2], "no real default: the language being heard");
  heard.p.player.close();
});

test("a chosen language with only a forced track shows that track, never another language, and goes online for it", async () => {
  const searches = [];
  const feed = {preference: async () => null, translations: async () => [], savePreference: async () => ({applied: true}),
    search: async (id, langs) => { searches.push(langs[0]); return searchReply([]); }};
  const french = memoryStore({"openiptv.tv.subtitles.v1": JSON.stringify([{viewer: "device", language: "fr", enabled: true,
    chosen: true, style: {size: "m", background: "box", position: "bottom"}, series: {}}])});
  const file = fileOf([{type: "text", language: "eng"}, {type: "text", language: "fre", forced: true}]);
  const {p, selected} = await pickedTrack(file, avTracks("fre", [2, 3]), {subtitleFeed: feed, catalogId: ids, localStorage: french});
  assert.deepEqual(selected, ["TEXT", 3], "French Forced, not English");
  await settle();
  assert.ok(searches.includes("fr"), JSON.stringify(searches));
  p.player.close();
});

test("names remembered from an older file are dropped when AVPlay's list no longer fits, and read again next time", async () => {
  const localStorage = memoryStore();
  const first = headerPlayer(mkv(slowHorses), {localStorage});
  first.p.player.open({...movie, id: "replaced"});
  await settle();
  first.p.player.close();
  assert.ok(localStorage.data.get("openiptv.tv.media-tracks.v1").includes("replaced"));
  // The provider swapped the file: German audio, two subtitle tracks.
  const again = headerPlayer(mkv(slowHorses), {localStorage, tracks: avTracks("ger", [2, 3])});
  again.p.player.open({...movie, id: "replaced"});
  assert.deepEqual(again.log, [["open"]], "remembered, so no read this time");
  again.p.av.ready();
  again.p.button("Audio & subtitles").click();
  assert.ok(sheetRows(again.p).includes("Subtitle 1"), "stale names are not shown: " + JSON.stringify(sheetRows(again.p)));
  assert.ok(!localStorage.data.get("openiptv.tv.media-tracks.v1").includes("replaced"), "and forgotten");
  again.p.player.close();
});

test("the catalog's probe of the episode replaces names remembered on this TV", async () => {
  const localStorage = memoryStore();
  const stale = headerPlayer(mkv(slowHorses), {localStorage});
  stale.p.player.open({...ozarkEpisode, id: "e5"});
  await settle();
  stale.p.player.close();
  const probe = [{index: 1, kind: "audio", language: "eng"}, {index: 2, kind: "audio", language: "spa"},
    ...[3, 4, 5, 6, 7, 8].map((index, i) => ({index, kind: "subtitle", codec: "subrip", language: ["eng", "eng", "eng", "ara", "spa", "jpn"][i],
      title: ["Forced", "", "", "", "", ""][i], forced: i === 0}))];
  const feed = {preference: async () => null, translations: async () => [], savePreference: async () => ({applied: true})};
  const {p} = headerPlayer(mkv(slowHorses), {localStorage, subtitleFeed: feed, catalogId: ids,
    observedSubtitles: async () => ({observed: [], streamTracks: probe})});
  p.player.open({...ozarkEpisode, id: "e5"});
  p.av.ready();
  await settle();
  p.button("Audio & subtitles").click();
  assert.ok(sheetRows(p).includes("Japanese"), JSON.stringify(sheetRows(p)));
  assert.ok(!sheetRows(p).includes("Chinese (Mandarin Simplified)"));
  p.player.close();
});

test("an unmoving decoder clock reconnects live TS, HLS and VOD even without a usable buffering signal", () => {
  for (const [title, extension] of [[live, "ts"], [live, "m3u8"], [movie, "mp4"]]) {
    for (const signal of ["none", "duplicate time", "buffer complete"]) {
      const p = setup({extension});
      let now = 0;
      p.win.performance = {now: () => now};
      p.player.open(title); p.av.ready(); p.tick(42);
      const deadline = [...p.timers.values()].find(t => t.ms === 20000);
      assert.ok(deadline, "playing keeps a deadline even without a buffering notification");
      now = 19000;
      if (signal !== "none") {
        p.av.listener.onbufferingstart();
        p.tick(42);
        if (signal === "buffer complete") p.av.listener.onbufferingcomplete();
        else p.av.listener.onbufferingstart();
      }
      assert.ok([...p.timers.values()].includes(deadline), "idle callbacks cannot postpone recovery");
      now = 20000;
      deadline.fn();
      assert.equal(p.av.active, undefined, "dropped connection is released");
      const retry = [...p.timers.values()].find(t => t.ms === 350);
      assert.ok(retry);
      retry.fn(); p.av.ready();
      assert.equal(p.av.requests.length, 2);
      if (title === movie) {
        assert.equal(p.av.seeks.at(-1).target, 37000);
        p.av.seeks.at(-1).success();
      }
      p.player.close();
    }
  }
});

test("the stall deadline follows actual playback with missing events and ignores a deliberate pause", () => {
  const p = setup();
  let now = 0;
  p.win.performance = {now: () => now};
  p.player.open(movie); p.av.ready(); p.tick(1);
  const timeout = ms => [...p.timers.values()].find(t => t.ms === ms);
  function fire(timer) {
    assert.ok(timer);
    p.timers.delete([...p.timers].find(([, value]) => value === timer)[0]);
    timer.fn();
  }
  const first = timeout(20000);
  now = 15000; p.tick(16);
  now = 20000; fire(first);
  assert.ok(p.av.active);
  const next = timeout(15000);
  assert.ok(next, "the last frame had fifteen seconds left");
  now = 35000;
  p.av.positionMs = 36000; // AVPlay is still decoding, but stopped notifying the widget.
  fire(next);
  assert.ok(p.av.active);
  p.key(19);
  const calls = p.av.calls.slice();
  now += 30000;
  p.av.listener.onbufferingstart(); p.av.listener.onbufferingcomplete();
  assert.equal(timeout(20000), undefined, "a real pause can last indefinitely");
  assert.deepEqual(p.av.calls, calls);
  p.key(415);
  assert.ok(timeout(20000), "Resume watches the decoder again");
  p.player.close();
  assert.equal(p.timers.size, 0);
});

test("pausing the browser player before its first frame waits for Play even if media events arrive late", () => {
  const p = setup({native: false});
  p.player.open(movie);
  const video = p.videos[0], deadline = () => [...p.timers.values()].find(t => t.ms === 20000);
  p.key(19);
  video.emit("playing"); video.emit("waiting"); video.emit("canplay");
  assert.equal(deadline(), undefined);
  assert.ok(p.button("Play"));
  p.key(415);
  assert.ok(deadline(), "Play can recover even when the browser never reports playing");
  deadline().fn();
  assert.ok([...p.timers.values()].some(t => t.ms === 350));
  p.player.close();
});

test("buffer complete during native prepare cannot leave a channel waiting forever", () => {
  const p = setup();
  p.player.open(live);
  p.av.listener.onbufferingcomplete();
  const timer = [...p.timers.values()].find(t => t.ms === 20000);
  assert.ok(timer, "the decoder still owes its prepare callback");
  timer.fn();
  assert.equal(p.av.active, undefined);
  assert.ok([...p.timers.values()].some(t => t.ms === 350));
  p.player.close();
});

test("live TV keeps reconnecting with backoff through repeated drops, and steady playback re-arms it", () => {
  const p = setup();
  const realNow = Date.now;
  let now = 1_000_000;
  Date.now = () => now;
  try {
    p.player.open(live);
    p.av.ready(); p.tick(1);
    const retryDelays = [];
    // Six drops in a row reconnect silently, each after a longer wait.
    for (let drop = 0; drop < 6; drop++) {
      const before = new Set(p.timers.keys());
      p.av.fail("NETWORK");
      assert.equal(p.button("Try again"), undefined, "drop " + (drop + 1) + " reconnects without stopping");
      const retry = [...p.timers].filter(([key]) => !before.has(key)).map(([, t]) => t)
        .find(t => [350, 700, 1400, 2800, 5600, 8000].includes(t.ms));
      retryDelays.push(retry.ms);
      retry.fn();
      p.av.ready();
    }
    assert.deepEqual(retryDelays, [350, 700, 1400, 2800, 5600, 8000]);
    // A seventh drop before playback has steadied gives the viewer the sheet.
    p.av.fail("NETWORK");
    assert.ok(p.button("Try again"), "the budget is spent: Try again");
    p.player.close();

    // After 30 s of steady playback a later drop reconnects silently again.
    const q = setup();
    q.player.open(live);
    q.av.ready(); q.tick(1);
    q.av.fail("NETWORK");
    [...q.timers.values()].find(t => t.ms === 350).fn();
    q.av.ready();
    q.tick(2);                    // steady from here
    now += 31_000;
    q.tick(33);                   // 30 s later: the budget re-arms
    const beforeLate = new Set(q.timers.keys());
    q.av.fail("NETWORK");
    assert.equal(q.button("Try again"), undefined, "a drop after a steady stretch reconnects silently");
    assert.ok([...q.timers].some(([key, t]) => !beforeLate.has(key) && t.ms === 350), "and starts again at the shortest wait");
    q.player.close();
  } finally {
    Date.now = realNow;
  }
});

test("a title still gets one silent reconnect, re-armed after steady playback", () => {
  const p = setup();
  const realNow = Date.now;
  let now = 2_000_000;
  Date.now = () => now;
  try {
    p.player.open(movie);
    p.av.ready(); p.tick(5);
    p.av.fail("NETWORK");
    assert.equal(p.button("Try again"), undefined);
    [...p.timers.values()].find(t => t.ms === 350).fn();
    p.av.ready(); p.tick(6);
    now += 31_000;
    p.tick(37);
    p.av.fail("NETWORK");
    assert.equal(p.button("Try again"), undefined, "re-armed after a steady stretch");
    [...p.timers.values()].find(t => t.ms === 350).fn();
    p.av.ready();
    p.av.fail("NETWORK");
    assert.ok(p.button("Try again"), "two drops in quick succession stop a title");
    p.player.close();
  } finally {
    Date.now = realNow;
  }
});

test("Back from full-screen live asks the shell for the page that started it before the Live directory", () => {
  const returns = [], guides = [];
  let answer = true;
  const p = setup({onGuide: item => guides.push(item.id), onReturn: item => { returns.push(item.id); return answer; }});
  p.player.open(live);
  p.av.ready(); p.tick(1);
  p.key(10009); // The tune banner.
  p.key(10009);
  assert.deepEqual([returns, guides, p.player.isPreview(), p.av.requests.length], [["channel"], [], true, 1]);
  p.player.expand();
  answer = false; // No page to return to: the Live directory, as before.
  p.key(39); p.key(10009); // Hide the opened controls bar.
  assert.equal(p.player.isPreview(), false);
  p.key(10009);
  assert.deepEqual([returns, guides, p.player.mode()], [["channel", "channel"], ["channel"], "preview"]);
  assert.equal(p.closed(), 0);
});

test("one decoder moves between preview, mini and background, and an unreturned corner lets go", () => {
  const p = setup({onGuide() {}, onReturn: () => true, excursionMs: 300000});
  p.player.open(live);
  p.av.ready(); p.tick(1);
  p.key(39); p.key(10009); p.key(10009);
  assert.equal(p.player.mode(), "preview");
  assert.equal(p.player.present("mini"), true);
  assert.equal(p.root.attributes["data-mini"], "");
  const rects = p.av.rects.length;
  assert.equal(p.player.present("background"), true);
  assert.equal(p.root.attributes["data-background"], "");
  assert.equal(p.root.attributes["data-mini"], undefined);
  assert.equal(p.av.rects.length, rects, "the hidden picture keeps its plane");
  assert.equal(p.player.dodge(), true);
  assert.equal(p.root.attributes["data-side"], "left");
  // Full screen and back again reuse the same decoder and restart the corner timer.
  assert.equal(p.player.present("fullscreen"), true);
  assert.equal(p.root.attributes["data-background"], undefined);
  assert.equal(p.root.attributes["data-side"], undefined);
  assert.deepEqual([p.av.requests.length, p.av.calls.filter(c => c === "close").length], [1, 0]);
  p.key(10009); // Expanding enters clean fullscreen, so one Back leaves.
  p.player.present("mini");
  const timers = [...p.timers.values()].filter(t => t.ms === 300000);
  assert.equal(timers.length, 1);
  timers[0].fn();
  assert.deepEqual([p.player.isOpen(), p.av.active, p.closed()], [false, undefined, 1]);
});

test("a bare launch resolves its lineup for CH±, and a Guide tune remembers the previous channel", async () => {
  const others = [{...live, id: "news"}, {...live, id: "sport"}];
  let resolve;
  const p = setup({onGuide() {}, resolveLineup: item => new Promise(done => { resolve = () => done([others[0], item, others[1]]); })});
  p.player.open(live);
  p.av.ready(); p.tick(1);
  await flush();
  p.key(427); // Before the lineup arrives: the press waits for it.
  assert.equal(p.av.requests.length, 1);
  resolve();
  await flush();
  assert.match(p.av.active, /sport\.mp4$/);
  p.av.ready(); p.tick(1);
  p.key(428); p.av.ready(); p.tick(1);
  assert.match(p.av.active, /channel\.mp4$/, "CH− walks the same resolved lineup");
  // A → Guide → B keeps A as the previous channel for PRE-CH / More › Last channel.
  p.button("Guide").click();
  p.player.selectChannel(others[0], {fromGuide: true, channels: others});
  assert.equal(p.player.isPreview(), false);
  p.av.ready(); p.tick(1);
  p.key(10190);
  assert.match(p.av.active, /channel\.mp4$/);
});

// ------------------------------------------------------------------ audio choice (ux-av A1, A2, A12, A15)

// AVPlay as the QN85D reports audio: a language, channels, "audio/mpeg"; the selection follows setSelectTrack.
function audioAV(p, tracks, selected) {
  p.av.selectedAudio = selected;
  p.av.getTotalTrackInfo = () => tracks.map(([index, language, channels]) => ({type: "AUDIO", index,
    extra_info: JSON.stringify({language, channels: String(channels), fourCC: "audio/mpeg"})}));
  p.av.getCurrentStreamInfo = () => [{type: "AUDIO", index: p.av.selectedAudio, extra_info: "{}"}];
  const select = p.av.setSelectTrack.bind(p.av);
  p.av.setSelectTrack = (type, index) => {
    if (p.av.refuse) throw new Error("PLAYER_ERROR_INVALID_STATE");
    select(type, index);
    if (type === "AUDIO") p.av.selectedAudio = index;
  };
}
const audioRows = p => p.root.querySelectorAll("button").filter(b => /Stereo|5\.1/.test(b.textContent))
  .map(b => b.textContent + (b.attributes["aria-pressed"] === "true" ? " ✓" : ""));
const memoryStorage = () => { const data = new Map(); return {getItem: k => data.has(k) ? data.get(k) : null, setItem: (k, v) => data.set(k, v)}; };

test("an English film on a copy whose default is a Persian dub starts in English; the viewer's pick sticks to the film, the series and the channel", () => {
  const storage = memoryStorage();
  const p = setup({localStorage: storage, viewerScope: "viewer-1"});
  const dubbed = [[1, "per", 2], [2, "eng", 6]];
  audioAV(p, dubbed, 1);
  p.player.open(movie); p.av.ready();
  assert.equal(p.av.selectedAudio, 2, "the original language over the file's dub default");
  p.button("Audio & subtitles").click(); p.button("Audio").click();
  assert.deepEqual(audioRows(p), ["Persian · Stereo", "English · 5.1 ✓"]);
  p.root.querySelectorAll("button").find(b => b.textContent === "Persian · Stereo").click();
  assert.equal(p.av.selectedAudio, 1, "the dub when the viewer chooses it");
  assert.deepEqual(audioRows(p), ["Persian · Stereo ✓", "English · 5.1"]);
  p.player.close();
  // The same film again: the pick, not the rule.
  audioAV(p, dubbed, 2);
  p.player.open(movie); p.av.ready();
  assert.equal(p.av.selectedAudio, 1);
  p.player.close();
  // A series: English picked on episode 1 carries to episode 2, whose tracks are numbered differently.
  audioAV(p, [[1, "per", 2], [2, "eng", 2], [3, "eng", 6]], 1);
  p.player.open(episodes[0], {episodes}); p.av.ready();
  p.button("Audio & subtitles").click(); p.button("Audio").click();
  p.root.querySelectorAll("button").find(b => b.textContent === "English · Stereo").click();
  p.player.close();
  audioAV(p, [[4, "per", 2], [5, "eng", 6], [6, "eng", 2]], 4);
  p.player.open(episodes[1], {episodes}); p.av.ready();
  assert.equal(p.av.selectedAudio, 6, "same language and layout on the next episode");
  p.player.close();
  // An episode without the picked language keeps the rule's choice silently.
  audioAV(p, [[1, "ara", 2], [2, "tur", 2]], 1);
  p.player.open(episodes[2], {episodes}); p.av.ready();
  assert.equal(p.av.selectedAudio, 2);
  assert.doesNotMatch(p.root.textContent, /didn’t switch/);
  p.player.close();
  // Live: the channel's own default until the viewer picks; then the pick on every return.
  audioAV(p, [[1, "ara", 2], [2, "eng", 2]], 1);
  p.player.open(live); p.av.ready();
  assert.equal(p.av.selectedAudio, 1, "no original-language rule on a channel");
  p.player.close();
  // Another viewer on the same TV has their own picks.
  const q = setup({localStorage: storage, viewerScope: "viewer-2"});
  audioAV(q, dubbed, 1);
  q.player.open(movie); q.av.ready();
  assert.equal(q.av.selectedAudio, 2);
  q.player.close();
});

test("an audio pick AVPlay refuses during a seek is kept, applied from the next playhead report, and a pick it never takes says so", t => {
  let now = Date.now();
  t.mock.method(Date, "now", () => now);
  const p = setup({localStorage: memoryStorage()});
  audioAV(p, [[1, "per", 2], [2, "eng", 6], [3, "spa", 2]], 1);
  p.player.open(movie); p.av.ready(); p.tick(1);
  assert.equal(p.av.selectedAudio, 2);
  p.button("Audio & subtitles").click(); p.button("Audio").click();
  p.av.refuse = true;
  p.root.querySelectorAll("button").find(b => b.textContent === "Persian · Stereo").click();
  assert.doesNotMatch(p.root.textContent, /unavailable/);
  assert.deepEqual(audioRows(p), ["Persian · Stereo ✓", "English · 5.1", "Spanish · Stereo"], "the row shows the pick while it waits");
  p.av.refuse = false;
  now += 2000;
  p.tick(3);
  assert.equal(p.av.selectedAudio, 1, "applied once AVPlay accepts");
  // A pick AVPlay accepts but never switches to.
  p.av.setSelectTrack = (type, index) => { p.av.calls.push([type, index]); };
  p.root.querySelectorAll("button").find(b => b.textContent === "Spanish · Stereo").click();
  for (let i = 0; i < 4; i++) for (const [key, timer] of Array.from(p.timers)) if (timer.ms === 2500) { p.timers.delete(key); timer.fn(); }
  assert.match(p.root.textContent, /This video didn’t switch to Spanish · Stereo\. Try again in a moment\./);
  assert.deepEqual(audioRows(p), ["Persian · Stereo ✓", "English · 5.1", "Spanish · Stereo"], "the row tells the truth again");
  p.player.close();
});

test("audio rows read as language · layout · codec, never Track N or und, and equal rows are numbered; the sheet says what is missing", () => {
  const p = setup({localStorage: memoryStorage()});
  p.av.getTotalTrackInfo = () => [[1, "eng", 6, "audio/mpeg"], [2, "eng", 2, "audio/mpeg"], [3, "eng", 2, "audio/mpeg"],
    [4, "und", 2, "audio/mpeg"], [5, "", 1, "audio/mpeg"], [6, "ara", 6, "audio/x-eac3"]].map(([index, language, channels, fourCC]) =>
    ({type: "AUDIO", index, extra_info: JSON.stringify({language, channels: String(channels), fourCC})}));
  p.av.getCurrentStreamInfo = () => [{type: "AUDIO", index: 1}];
  p.player.open(movie); p.av.ready();
  p.button("Audio & subtitles").click(); p.button("Audio").click();
  const rows = p.root.querySelectorAll("button").map(b => b.textContent).filter(t => /Stereo|Mono|5\.1/.test(t));
  assert.deepEqual(rows, ["English · 5.1", "English · Stereo (1)", "English · Stereo (2)", "Unknown language · Stereo",
    "Unknown language · Mono", "Arabic · 5.1 · Dolby Digital Plus"]);
  assert.ok(p.root.querySelectorAll("p").some(n => n.className === "tvp-hint tvp-tabs-hint" && n.textContent === "◀ ▶ switch tabs"), "the tab keys are named");
  p.key(39);
  assert.equal(p.button("Subtitles").attributes["aria-pressed"], "true", "▶ moves to the next tab");
  assert.match(p.root.textContent, /This video has no subtitles\. Sign in to find subtitles online\./);
  p.button("Timing").click();
  assert.match(p.root.textContent, /Turn on subtitles to change their timing\./);
  p.button("Style").click();
  for (const label of ["Small", "Medium", "Large", "Extra large", "See-through box", "Black box", "Outline only", "Bottom", "Higher"]) assert.ok(p.button(label), label);
  p.player.close();
});

// ux-av A5, A6, A23: a translation's progress and outcome stay visible after the sheet closes.
test("a translation reports progress, readiness and a daily limit with its reset time in a status line outside the sheet", async t => {
  const status = p => p.root.querySelectorAll("p").find(n => n.className.startsWith("tvp-sub-status"));
  let polls = 0, known = false;
  const translation = (state, done) => ({id: "a".repeat(32), status: state, sourceLanguage: "en", targetLanguage: "ar", translatedBatches: done,
    totalBatches: 3, progressKnown: known, sourceFileId: 21, label: "", error: ""});
  const feed = {preference: async () => null, translations: async () => [], savePreference: async () => ({}),
    search: async (id, langs) => searchReply(langs[0] === "en" ? [osItem(21, "en")] : []),
    file: async () => srtOf([[1, 3, "Where were you?"]]),
    translate: async () => translation("running", 0),
    waitFor: async (id, o) => {
      o.onProgress(translation("running", 0));
      known = true;
      o.onProgress(translation("running", 2));
      polls++;
      return translation("complete", 3);
    },
    content: async () => srtOf([[1, 3, "أين كنت؟"]])};
  feed.translation = async () => translation("complete", 3);
  const p = setup({subtitleFeed: feed, catalogId: ids, localStorage: memoryStore()});
  p.av.getTotalTrackInfo = () => [];
  p.player.open(ozarkEpisode);
  p.av.ready();
  await settle();
  assert.equal(status(p).hidden, true);
  p.button("Audio & subtitles").click();
  await settle();
  p.button("English").click();
  await settle();
  const seen = [];
  const watch = feed.waitFor;
  feed.waitFor = async (id, o) => watch(id, {...o, onProgress: v => { o.onProgress(v); seen.push(status(p).textContent + (status(p).hidden ? " (hidden)" : "")); }});
  p.button("Audio & subtitles").click();
  await settle();
  p.button("Translate to Arabic").click();
  await settle();
  assert.deepEqual(seen, ["Arabic subtitles · translating…", "Arabic subtitles · translating 2 of 3"], "no 0 of 3 while the catalog can't count");
  assert.equal(status(p).textContent, "Arabic subtitles are ready");
  assert.equal(status(p).hidden, false);
  assert.match(status(p).className, /is-ready/);
  for (const [key, timer] of Array.from(p.timers)) if (timer.ms === 5000) { p.timers.delete(key); timer.fn(); }
  assert.equal(status(p).hidden, true, "ready hides itself");
  p.player.close();

  // The daily limit: the reset in the TV's clock, in the status line and the sheet.
  const reset = Date.now() + 90 * 60000;
  const q = setup({subtitleFeed: {...feed, translate: async () => { throw Object.assign(new Error("HTTP 429"), {code: "limit", status: 429, retryAt: reset}); }},
    catalogId: ids, localStorage: memoryStore()});
  q.av.getTotalTrackInfo = () => [];
  q.player.open(ozarkEpisode);
  q.av.ready();
  await settle();
  q.button("Audio & subtitles").click(); await settle();
  q.button("English").click(); await settle();
  q.button("Audio & subtitles").click(); await settle();
  q.button("Translate to Arabic").click(); await settle();
  const words = "Daily translation limit reached. Try again " + (new Date(reset).toDateString() === new Date().toDateString() ? "" : "tomorrow ") +
    "after " + format.time(reset) + ".";
  assert.equal(status(q).textContent, words);
  assert.match(status(q).className, /is-error/);
  assert.ok(q.root.textContent.includes(words), "the sheet says it too");
  assert.ok(q.button("Translate to Arabic"), "and offers to try again");
  q.player.close();
});

// ux-av A7, A8, A10, A11: one row per choice, a long list folded, nothing that leads to an error.
test("the Subtitles tab lists the built-in English once, folds a long list, offers saved lines only when there are some", async () => {
  const languages = ["eng", "eng", "ara", "fre", "ger", "spa", "ita", "por", "rus", "jpn", "kor", "chi"];
  const probe = [{index: 1, kind: "audio", codec: "eac3", language: "eng", default: true},
    ...languages.map((language, i) => ({index: 3 + i, kind: "subtitle", codec: "subrip", language, hearing_impaired: i === 1}))];
  let savedLines = [];
  const feed = {preference: async () => null, translations: async () => [], savePreference: async () => ({}),
    translatedCues: async () => ({label: "", cues: savedLines}),
    search: async () => searchReply([]), file: async () => srtOf([[1, 3, "Where were you?"]])};
  const p = setup({subtitleFeed: feed, catalogId: ids, localStorage: memoryStore()});
  p.av.getTotalTrackInfo = () => [{type: "AUDIO", index: 1, extra_info: '{"language":"eng","channels":"6"}'}, ...blankText(languages.map((_, i) => 3 + i))];
  p.player.open({...ozarkEpisode, streamTracks: probe});
  p.av.ready(); p.tick(1);
  await settle();
  p.button("Audio & subtitles").click();
  await settle();
  const rows = sheetRows(p);
  assert.ok(rows.includes("English · in this video"), JSON.stringify(rows));
  assert.equal(rows.filter(r => r === "English").length, 0, "the built-in English is the quick row, not listed again");
  for (const label of ["Arabic · in this video", "English (SDH)", "More subtitles (9)"]) assert.ok(rows.includes(label), label + " in " + JSON.stringify(rows));
  assert.ok(!rows.includes("Arabic"), "Arabic is the quick row too");
  assert.ok(!rows.includes("Korean"), "folded");
  assert.ok(!rows.some(r => /saved for this track/.test(r)), "nothing saved yet");
  p.button("More subtitles (9)").click();
  assert.ok(sheetRows(p).includes("Korean"));
  assert.ok(!sheetRows(p).some(r => /^More subtitles/.test(r)));
  p.button("English · in this video").click();
  assert.equal(p.button("English · in this video").attributes["aria-pressed"], "true");
  assert.equal(p.button("English (SDH)").attributes["aria-pressed"], "false");
  p.player.close();

  // Lines another device translated for the showing track: offered once a look finds them.
  savedLines = [{start: 1, end: 3, text: "أين كنت؟"}];
  const q = setup({subtitleFeed: feed, catalogId: ids, localStorage: arabicViewer()});
  q.av.getTotalTrackInfo = p.av.getTotalTrackInfo;
  q.player.open({...ozarkEpisode, streamTracks: probe});
  q.av.ready(); q.tick(1);
  await settle();
  q.button("Audio & subtitles").click();
  await settle();
  q.button("English · in this video").click();
  await settle();
  assert.ok(q.button("Arabic lines saved for this track"), JSON.stringify(sheetRows(q)));
  q.player.close();
});

test("a file already showing can be translated while online search is paused", async () => {
  let failArabic;
  const feed = {preference: async () => null, translations: async () => [], savePreference: async () => ({}),
    search: async (id, langs) => langs[0] === "en" ? searchReply([osItem(21, "en")]) :
      new Promise((resolve, reject) => { failArabic = () => reject(Object.assign(new Error("busy"), {code: "unavailable"})); }),
    file: async () => srtOf([[1, 3, "Where were you?"]])};
  const p = setup({subtitleFeed: feed, catalogId: ids, localStorage: memoryStore()});
  p.av.getTotalTrackInfo = () => [];
  p.player.open(ozarkEpisode);
  p.av.ready();
  await settle();
  p.button("Audio & subtitles").click(); await settle();
  p.button("English").click(); await settle();
  p.tick(2);
  assert.deepEqual(shownLines(p), ["Where were you?"]);
  failArabic(); await settle();     // the catalog's search goes down for a minute
  p.button("Audio & subtitles").click(); await settle();
  assert.ok(!sheetRows(p).includes("English"), "online search paused: no quick rows");
  assert.ok(p.button("Translate to Arabic"), JSON.stringify(sheetRows(p)));
  p.player.close();
});

// ux-av A19: the SDH version of a language follows the series to the next episode.
test("picking English (SDH) on one episode starts the next episode in English (SDH), and plain English back again", () => {
  const probe = [{index: 1, kind: "audio", codec: "eac3", language: "eng"}, {index: 3, kind: "subtitle", codec: "subrip", language: "eng"},
    {index: 4, kind: "subtitle", codec: "subrip", language: "eng", hearing_impaired: true}, {index: 5, kind: "subtitle", codec: "subrip", language: "ara"}];
  const storage = memoryStore();
  const p = setup({localStorage: storage});
  p.av.getTotalTrackInfo = () => [{type: "AUDIO", index: 1, extra_info: '{"language":"eng","channels":"6"}'}, ...blankText([3, 4, 5])];
  const episode = n => ({...episodes[n], streamTracks: probe});
  const shownTrack = () => p.av.calls.filter(c => Array.isArray(c) && c[0] === "TEXT").at(-1);
  p.player.open(episode(0), {episodes}); p.av.ready(); p.tick(1);
  p.button("Audio & subtitles").click();
  p.button("English (SDH)").click();
  assert.deepEqual(shownTrack(), ["TEXT", 4]);
  p.player.close();
  p.player.open(episode(1), {episodes}); p.av.ready(); p.tick(1);
  assert.deepEqual(shownTrack(), ["TEXT", 4], "the next episode keeps SDH");
  p.button("Audio & subtitles").click();
  p.button("English").click();
  p.player.close();
  p.player.open(episode(2), {episodes}); p.av.ready(); p.tick(1);
  assert.deepEqual(shownTrack(), ["TEXT", 3], "and plain English once the viewer goes back to it");
  p.player.close();
});

// Live sports with Arabic and English commentary (two audio tracks): the pick holds per channel.
test("on a live channel with Arabic and English commentary, the viewer's pick holds for that channel across zaps and only that channel", () => {
  const p = setup({localStorage: memoryStore(), viewerScope: "viewer-1"});
  const sports = [{...live, id: "sport1", title: "Sport 1"}, {...live, id: "sport2", title: "Sport 2"}];
  audioAV(p, [[1, "ara", 2], [2, "eng", 2]], 1);
  const open = p.av.open.bind(p.av);
  p.av.open = url => { p.av.selectedAudio = 1; open(url); };          // every stream starts on its own default (Arabic)
  p.player.open(sports[0], {channels: sports}); p.av.ready(); p.tick(1);
  assert.equal(p.av.selectedAudio, 1, "the channel's own commentary until the viewer picks");
  p.key(37);                                                            // the live controls
  p.button("Audio & subtitles").click(); p.button("Audio").click();
  assert.deepEqual(audioRows(p), ["Arabic · Stereo ✓", "English · Stereo"]);
  p.root.querySelectorAll("button").find(b => b.textContent === "English · Stereo").click();
  assert.equal(p.av.selectedAudio, 2);
  assert.deepEqual(audioRows(p), ["Arabic · Stereo", "English · Stereo ✓"]);
  p.key(10009);                                                         // Back closes the sheet
  p.key(427); p.av.ready(); p.tick(1);                                  // CH▲ to Sport 2
  assert.equal(p.player.snapshot().id, "sport2");
  assert.equal(p.av.selectedAudio, 1, "another channel keeps its own default");
  p.key(428); p.av.ready(); p.tick(1);                                  // CH▼ back to Sport 1
  assert.equal(p.player.snapshot().id, "sport1");
  assert.equal(p.av.selectedAudio, 2, "English again on Sport 1");
  // Tuning Sport 1 again later (from the Guide or Live TV) starts in English too.
  p.player.close();
  p.player.open(sports[0], {channels: sports}); p.av.ready(); p.tick(1);
  assert.equal(p.av.selectedAudio, 2);
  p.player.close();
});

test("cold alternate-edition playback uses its account checkpoint while warm and explicit starts open immediately", async () => {
  const calls = [], p = setup({coldProgress:async item => {
    calls.push(item.id);
    return {...item, accountProgress:{position:23, duration:90}};
  }});
  p.store.progress = item => item.accountProgress;
  p.player.open(movie);
  await flush();
  p.av.ready(); p.tick(0); p.tick(.3);
  assert.equal(p.av.seeks[0].target, 23000);
  p.av.seeks[0].success(); p.player.close();
  p.player.open(movie, {startOver:true});
  assert.equal(p.av.requests.length, 2);
  p.player.close();
  p.player.open({...movie, accountProgress:{position:41}});
  assert.equal(p.av.requests.length, 3);
  assert.deepEqual(calls, [movie.id]);
  p.player.close();
});

test("a checkpoint arriving after the cold-start deadline cannot seek the playing edition", async () => {
  let finish;
  const p = setup({coldProgress:() => new Promise(resolve => { finish = resolve; })});
  p.store.progress = item => item.accountProgress;
  p.player.open(movie);
  [...p.timers.values()].find(timer => timer.ms === 500).fn();
  await flush(); p.av.ready(); p.tick(1);
  finish({...movie, accountProgress:{position:42}});
  await flush(); p.tick(2);
  assert.equal(p.av.requests.length, 1);
  assert.equal(p.av.seeks.length, 0);
  p.player.close();
});

test("Back hides the VOD controls and Paused label and reopening resets focus to Play/Pause", () => {
  const p = setup();
  p.player.open(movie); p.av.ready(); p.tick(15);
  const panel = p.root.querySelectorAll("div").find(n => n.className === "tvp-panel");
  const clockNode = p.root.querySelector("time");
  assert.equal(panel.hidden, false, "initial info bar shows when playback starts");
  p.key(10009);
  assert.deepEqual([panel.hidden, clockNode.hidden, p.player.isOpen(), p.doc.activeElement], [true, true, true, p.root]);
  // Reopen controls, move focus to More, hide with Back; reopening starts fresh on Pause.
  p.key(13); p.key(39); p.key(39);
  assert.equal(p.doc.activeElement, p.button("More"));
  p.key(10009);
  assert.equal(panel.hidden, true);
  p.key(13);
  assert.equal(p.doc.activeElement, p.button("Pause"));
  // Back from Audio & subtitles on the row hides the bar and Paused label.
  p.key(13); p.key(39);
  assert.equal(p.doc.activeElement, p.button("Audio & subtitles"));
  assert.equal(pausedMark(p).hidden, false);
  p.key(10009);
  assert.deepEqual([panel.hidden, pausedMark(p).hidden, p.player.isOpen(), p.doc.activeElement], [true, true, true, p.root]);
  // Pause key while paused with bar hidden brings the bar + Paused mark back on Play.
  p.key(19);
  assert.deepEqual([panel.hidden, pausedMark(p).hidden, p.doc.activeElement], [false, false, p.button("Play")]);
  // Hide from timeline while paused too; second Back exits and saves.
  p.key(38); assert.equal(p.doc.activeElement, p.root.querySelector("input"));
  p.key(10009);
  assert.deepEqual([panel.hidden, pausedMark(p).hidden, p.player.isOpen()], [true, true, true]);
  p.key(10009);
  assert.equal(p.player.isOpen(), false);
  assert.equal(p.writes.at(-1).position, 15);
});

test("Audio & subtitles tabs navigate cleanly with Up/Down and Left/Right", () => {
  const p = setup();
  p.player.open(movie); p.av.ready(); p.tick(5);
  p.key(13); p.key(39); p.key(13);
  assert.equal(p.doc.activeElement.textContent, "Off");
  // Up from the first body row lands on the active tab (Subtitles), never stepping backward through Timing/Style.
  p.key(38);
  assert.equal(p.doc.activeElement.textContent, "Subtitles");
  p.key(38);
  assert.equal(p.doc.activeElement.textContent, "Subtitles");
  // Left/Right on the tab bar keeps focus on the newly active tab button.
  p.key(39);
  assert.equal(p.doc.activeElement.textContent, "Style");
  p.key(37);
  assert.equal(p.doc.activeElement.textContent, "Subtitles");
  // Down from a tab jumps straight to the first body row.
  p.key(40);
  assert.equal(p.doc.activeElement.textContent, "Off");
  // Left/Right from inside the body switches tab and lands in the new tab's body.
  p.key(39);
  assert.equal(p.doc.activeElement.textContent, "Use TV settings");
  p.player.close();
});

test("vertical submenus step back one level on Back or Left and focus the active choice", async () => {
  const p = setup();
  p.av.setDisplayMethod = () => {};
  p.player.open(episodes[0], {episodes}); p.av.ready(); p.tick(45);
  p.button("More").click();
  p.button("Picture mode").click();
  assert.equal(p.doc.activeElement.textContent, "Fit");
  // Right inside a vertical menu does not walk down the list.
  p.key(39);
  assert.equal(p.doc.activeElement.textContent, "Fit");
  p.button("Stretch").click();
  p.button("More").click(); p.button("Picture mode").click();
  assert.equal(p.doc.activeElement.textContent, "Stretch", "reopening focuses active mode");
  p.key(10009);
  assert.equal(p.doc.activeElement.textContent, "Picture mode", "Back returns to More on Picture mode");
  p.button("Sleep timer").click(); p.button("End of episode").click();
  p.button("More").click(); p.button("Sleep at episode end").click();
  assert.equal(p.doc.activeElement.textContent, "End of episode");
  p.key(37);
  assert.equal(p.doc.activeElement.textContent, "Sleep at episode end", "Left steps back to parent submenu");
  p.button("Jump to position").click();
  assert.match(p.doc.activeElement.textContent, /^50%/, "Jump to position focuses nearest 10%");
  p.key(10009);
  assert.equal(p.doc.activeElement.textContent, "Jump to position");
  // Start over while paused focuses Play instead of More.
  p.key(10009); p.key(19);
  p.button("More").click(); p.button("Start over").click();
  assert.equal(p.doc.activeElement, p.button("Play"));
  // Episodes -> Choose season focuses active season, Back returns to Season button, picking a season focuses its first episode.
  p.button("Episodes").click(); await flush();
  p.button("Season 1").click();
  assert.equal(p.doc.activeElement.textContent, "Season 1");
  assert.equal(p.doc.activeElement.attributes["aria-pressed"], "true");
  p.key(10009);
  assert.equal(p.doc.activeElement.textContent, "Season 1");
  p.button("Season 1").click(); p.button("Season 2").click();
  assert.equal(p.doc.activeElement.textContent, "Episode 2");
  p.player.close();
});

test("Down from timeline does not skip Play to reach pause rating, and leaving timeline commits pending scrub", async t => {
  const p = rated(t);
  p.player.open(movie); p.av.ready(); p.watch(1, 30);
  p.key(19); p.timer(3000).fn();
  assert.equal(p.doc.activeElement, p.button("Play"));
  p.key(38);
  assert.equal(p.doc.activeElement, p.root.querySelector("input"));
  // Scrub +10s then immediately press Down: commits scrub and lands on Play (not Loved it).
  p.key(39);
  assert.equal(p.av.seeks.length, 0);
  p.key(40);
  assert.equal(p.av.seeks.length, 1, "leaving timeline commits pending scrub");
  assert.equal(p.av.seeks[0].target, 40000);
  p.av.seeks[0].success();
  assert.equal(p.doc.activeElement, p.button("Play"), "Down from timeline lands on Play before rating");
  // Right now moves along the button row instead of scrubbing.
  p.key(39);
  assert.equal(p.doc.activeElement, p.button("Audio & subtitles"));
  // Down from the button row enters the rating choices.
  p.key(40);
  assert.equal(p.doc.activeElement.textContent, "Loved it");
  p.key(38);
  assert.equal(p.doc.activeElement, p.button("Audio & subtitles"));
  p.player.close();
});

test("Down from Up Next reaches controls instead of trapping focus, and Up from timeline reaches finale rating", async t => {
  const p = rated(t);
  const show = [{...episodes[0], season: 1, number: 10}, {...episodes[1], season: 2, number: 1}];
  p.player.open(show[0], {episodes: show}); p.av.ready(); p.watch(1, 61);
  p.key(40); assert.equal(p.doc.activeElement, p.button("Watch credits"));
  p.key(40); assert.equal(p.doc.activeElement.textContent, "Loved it");
  p.key(40); assert.equal(p.doc.activeElement, p.root.querySelector("input"), "Down escapes finale rating to timeline");
  p.key(38); assert.equal(p.doc.activeElement.textContent, "Loved it", "Up from timeline returns to finale rating");
  p.player.close();
});

test("subtitle timing strip keeps the bottom bar hidden on Replay 5 s and Play/Pause", async () => {
  const feed = {
    preference: async () => null,
    translations: async () => [{id:"t1", status:"complete", targetLanguage:"ar", label:"Arabic"}],
    content: async () => "1\n00:00:01,000 --> 00:00:04,000\nمرحبا\n",
    savePreference: async () => {}
  };
  const p = setup({subtitleFeed: feed, catalogId: () => "1:movie:film"});
  p.player.open(movie); p.av.ready(); p.tick(10);
  await flush();
  p.button("Audio & subtitles").click();
  await flush();
  p.button("Arabic · saved translation").click();
  await flush();
  p.button("Timing").click();
  p.button("Adjust timing with ◀ ▶").click();
  const panel = p.root.querySelectorAll("div").find(n => n.className === "tvp-panel");
  assert.equal(panel.hidden, true);
  p.key(40); // Replay 5 s
  assert.equal(panel.hidden, true, "Replay 5 s keeps bottom controls hidden during timing sync");
  p.av.seeks[0].success();
  p.key(10252); // Pause while syncing
  assert.equal(panel.hidden, true);
  assert.equal(pausedMark(p).hidden, true);
  p.key(10009); // Done -> paused controls come back on Play
  assert.equal(panel.hidden, false);
  assert.equal(pausedMark(p).hidden, false);
  assert.equal(p.doc.activeElement, p.button("Play"));
  p.player.close();
});

test("channel strip closes immediately on OK for current channel and tracks CH+ zaps; Info toggles VOD controls", () => {
  const channels = ["1", "2", "3"].map(id => ({kind:"live", id, title:"Ch " + id, channelNumber:id}));
  const p = setup();
  p.player.open(channels[0], {channels}); p.av.ready(); p.tick(2);
  p.key(40); // Open strip on Ch 1.
  const strip = p.root.querySelectorAll("section").find(n => n.className === "tvp-strip");
  assert.equal(strip.hidden, false);
  p.key(427); // CH+ tunes Ch 2 while strip is open.
  assert.match(p.av.active, /\/2\.mp4$/);
  const selected = strip.querySelectorAll("button").find(b => b.attributes["aria-selected"] === "true");
  assert.match(selected.textContent, /Ch 2/);
  assert.equal(selected.attributes["aria-current"], "true");
  p.key(13); // OK on already-playing Ch 2 closes strip immediately.
  assert.equal(strip.hidden, true);
  // Digits behind an open menu on live TV do not start channel entry.
  p.key(39); p.button("More").click();
  p.player.handleKey({key:"3"});
  const entry = p.root.querySelectorAll("div").find(n => n.className === "tvp-channel-entry");
  assert.equal(entry.hidden, true);
  // Info toggles controls on VOD and ignores error dialogs.
  p.player.open(movie); p.av.ready(); p.tick(5);
  const panel = p.root.querySelectorAll("div").find(n => n.className === "tvp-panel");
  assert.equal(panel.hidden, false);
  p.player.handleKey({key:"Info"}, "Info");
  assert.equal(panel.hidden, true);
  p.player.handleKey({key:"Info"}, "Info");
  assert.equal(panel.hidden, false);
  p.av.listener.onerror("HTTP 403");
  p.player.handleKey({key:"Info"}, "Info");
  assert.ok(errorDialog(p), "Info never dismisses the error dialog");
  p.player.close();
});

test("Back dismisses a live goal offer without leaving fullscreen playback", async () => {
  let active = true;
  const dismissCalls = [];
  const p = setup({onGuide() {}, matchFeed: {isCurrent:() => true, sportsEvents: async () => ({items:[]}), fixtures: async () => ({items:[]})}});
  p.win.TVStartup = {
    sportRows: () => [],
    matchMode: async () => ({create: () => ({
      setActive() {}, stop() {}, accept: () => false,
      dismissOffer() { const had = active; active = false; dismissCalls.push(had); return had; }
    })})
  };
  p.player.open(live); p.av.ready(); p.tick(1);
  await flush();
  p.key(10009); // Dismiss goal offer first (not tune banner, not leaving!).
  assert.equal(p.player.isPreview(), false);
  assert.equal(dismissCalls[0], true);
  p.key(10009); // Dismiss tune banner.
  assert.equal(p.player.isPreview(), false);
  p.key(10009); // Now leave to preview.
  assert.equal(p.player.isPreview(), true);
  p.player.close();
});

test("one nonblocking VOD read selects the right language and layout on a second copy, without carrying track IDs", async () => {
  const reads = [], writes = [];
  const feed = {translations:async()=>[],async vodPreferences(id,series) {
    reads.push([id,series]);
    return {audio:{language:"ar",channels:6,changedAt:1000,index:1}};
  },async saveAudio(id,choice) { writes.push([id,choice.language]); }};
  const p = setup({subtitleFeed:feed,catalogId:item=>"1:"+item.kind+":"+item.id,localStorage:memoryStorage()});
  audioAV(p, [[1,"eng",2],[2,"ara",2],[4,"ara",6]],1);
  p.player.open(episodes[0]); p.av.ready();
  assert.ok(p.av.calls.includes("play"),"starts while preferences are in flight");
  await settle();
  assert.deepEqual(reads,[["1:episode:e1","1:series:show"]]);
  assert.equal(p.av.selectedAudio,4);
  assert.deepEqual(writes,[]);
  p.button("Audio & subtitles").click(); p.button("Audio").click();
  p.button("Arabic · Stereo").click();
  assert.deepEqual(writes,[["1:episode:e1","ar"]]);
  p.player.close();
  audioAV(p, [[1,"eng",2],[2,"ara",6],[5,"ara",2]],1);
  p.player.open({...episodes[1],seriesId:"other"},{copyKeys:["series:show","series:other"]}); p.av.ready();
  await settle();
  assert.equal(p.av.selectedAudio,5,"the newer local layout wins even when the old track index is present");
  p.player.close();
  p.player.open(live); p.av.ready(); await settle();
  assert.equal(reads.length,2);
  p.player.close();
});

test("late account audio cannot override a manual choice or touch a different player session", async () => {
  const pending = [];
  const feed = {translations:async()=>[],vodPreferences:() => new Promise(resolve => pending.push(resolve))};
  const p = setup({subtitleFeed:feed,catalogId:item=>"1:"+item.kind+":"+item.id,localStorage:memoryStorage()});
  audioAV(p, [[1,"eng",2],[4,"ara",2]],1);
  const old = {audio:{language:"en",channels:2,changedAt:Date.now()+100000}};
  p.player.open(movie); p.av.ready(); await settle();
  p.button("Audio & subtitles").click(); p.button("Audio").click();
  p.button("Arabic · Stereo").click();
  pending.shift()(old); await settle();
  assert.equal(p.av.selectedAudio,4);
  p.player.close();
  p.player.open(movie); p.av.ready(); await settle();
  p.player.close();
  p.player.open({...movie,id:"another"}); p.av.ready(); await settle();
  const selected = p.av.selectedAudio;
  pending.shift()({audio:{language:selected===1?"ar":"en",channels:2,changedAt:Date.now()}});
  await settle();
  assert.equal(p.av.selectedAudio,selected);
  pending.shift()({}); await settle();
  p.player.close();
});
