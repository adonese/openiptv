const {test} = require("node:test");
const assert = require("node:assert/strict");
const {registerKeys, keyName, watchNetwork, okPress} = require("../app/native.js");

test("remote registration falls back on a missing batch API, exceptions and error callbacks", () => {
  for (const registerKeyBatch of [undefined, () => { throw Error(); }, (_keys, _ok, fail) => fail()]) {
    const registered = [];
    registerKeys({
      getSupportedKeys: () => [{name: "7", code: 7007}, {name: "MediaPause", code: 19}, {name: "VolumeUp", code: 447}],
      registerKeyBatch, registerKey(name) { registered.push(name); }
    });
    assert.deepEqual(registered, ["7", "MediaPause"]);
    assert.equal(keyName({keyCode: 7007}), "7");
  }
  const legacy = [];
  registerKeys({registerKey(name) { legacy.push(name); if (name === "MediaPause") throw Error(); }});
  assert.ok(legacy.includes("MediaTrackPrevious") && legacy.includes("ColorF3Blue") && legacy.includes("9"));
  registerKeys(null);
});

test("network notices handle an offline start, duplicate events, and missing native APIs", () => {
  const win = new EventTarget(), notices = [], connectivity = [];
  const notify = text => notices.push(text);
  watchNetwork(win, notify);
  win.webapis = {network: {isConnectedToGateway: () => false,
    addNetworkStateChangeListener(fn) { this.changed = fn; return 42; }}};
  watchNetwork(win, notify, online => connectivity.push(online));
  const net = win.webapis.network;
  for (const state of [9, 6, 5, 4, 0, 9]) net.changed(state);
  assert.deepEqual(notices, ["Offline — showing saved titles", "Back online", "Offline — showing saved titles"]);
  assert.deepEqual(connectivity, [false, true, false]);
  win.dispatchEvent(new Event("pagehide"));
  Object.defineProperty(win.webapis, "network", {get() { throw Error("unavailable"); }});
  watchNetwork(win, notify);
});

test("OK on a card: a hold needs repeats or a late release, a short press opens where it began, a lost keyup never toggles", () => {
  let clock = 0;
  const timers = new Map(), log = [];
  let nextTimer = 0;
  const tracker = okPress({hold: node => log.push("hold " + node.id), press: node => log.push("open " + node.id),
    begin: node => log.push("begin " + node.id), now: () => clock,
    later: (fn, ms) => { timers.set(++nextTimer, {fn, at: clock + ms}); return nextTimer; }, cancel: id => timers.delete(id)});
  const advance = ms => {
    clock += ms;
    for (const [id, timer] of Array.from(timers)) if (timer.at <= clock) { timers.delete(id); timer.fn(); }
  };
  const card = id => ({id, isConnected: true});
  const a = card("a"), b = card("b");

  // A short press opens on release, the card it began on even if focus moved.
  assert.equal(tracker.down(a, false), true);
  advance(120);
  assert.equal(tracker.up(), true);
  assert.deepEqual(log.splice(0), ["begin a", "open a"]);

  // Auto-repeat for 500 ms is a hold; the release and later repeats on the neighbour do nothing.
  tracker.down(a, false);
  for (let t = 0; t < 4; t++) { advance(100); tracker.down(a, true); }
  assert.deepEqual(log.splice(0), ["begin a"]);
  advance(100); tracker.down(b, true);
  advance(100); tracker.down(b, true);
  tracker.up();
  assert.deepEqual(log.splice(0), ["hold a"], "the hold acts on the card the press began on, once");

  // An engine that doesn't flag repeats: keydowns closer than 700 ms are the same press.
  tracker.down(a, false);
  for (let t = 0; t < 6; t++) { advance(100); assert.equal(tracker.down(b, false), true); }
  tracker.up();
  assert.deepEqual(log.splice(0), ["begin a", "hold a"]);

  // No repeats at all: a release 550 ms or more after the press is a hold; sooner is a press.
  tracker.down(a, false); advance(600); tracker.up();
  tracker.down(b, false); advance(540); tracker.up();
  assert.deepEqual(log.splice(0), ["begin a", "hold a", "begin b", "open b"]);

  // A lone keydown whose keyup is lost: never a hold. It opens after 1.5 s.
  tracker.down(a, false);
  advance(1499);
  assert.deepEqual(log.splice(0), ["begin a"]);
  advance(1);
  assert.deepEqual(log.splice(0), ["open a"]);
  assert.equal(tracker.pending(), false);
  assert.equal(tracker.up(), false, "a late keyup after that does nothing");

  // A second press after a lost keyup starts over; a keydown on a plain button is left to the caller.
  tracker.down(a, false); advance(800);
  assert.equal(tracker.down(null, false), false);
  advance(2000);
  assert.deepEqual(log.splice(0), ["begin a"], "the abandoned press neither opened nor toggled");

  // A card removed before the release does nothing; a hidden page cancels the press.
  const gone = card("gone");
  tracker.down(gone, false); gone.isConnected = false; advance(100); tracker.up();
  tracker.down(a, false); tracker.cancel(); advance(2000);
  assert.deepEqual(log.splice(0), ["begin gone", "begin a"]);
});

test("a Play/Pause hold is one press across surfaces, including repeats sent without the repeat flag", () => {
  const doc = new EventTarget();
  const input = require("../app/native.js").input(doc);
  let actions = 0;
  const release = input.listen("page", (_, key) => { if (key === "MediaPlayPause") actions++; });
  function key(type, at, repeat = false) {
    const event = new Event(type, {cancelable: true});
    Object.defineProperties(event, {keyCode: {value: 10252}, timeStamp: {value: at}, repeat: {value: repeat}});
    doc.dispatchEvent(event);
  }
  key("keydown", 0); key("keydown", 450); key("keydown", 650, true); key("keydown", 800);
  assert.equal(actions, 1);
  key("keyup", 820); key("keydown", 850);
  assert.equal(actions, 2, "a second physical tap works immediately");
  key("keydown", 1850);
  assert.equal(actions, 3, "a lost release doesn't disable Play/Pause");
  release();
  input.listen("page", () => { actions++; });
  key("keydown", 1860);
  assert.equal(actions, 4, "reinstalling input starts with a released key");
});
