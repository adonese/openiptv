const {test} = require("node:test");
const assert = require("node:assert/strict");
const {create} = require("../app/player-log.js");

function widget(storage) {
  const win = new EventTarget();
  win.document = new EventTarget();
  win.localStorage = storage;
  return {win, log:create(win)};
}

test("the player log retains only recognized events, times and bounded durations", () => {
  const secret = "https://fixture.invalid/?secret=private";
  let raw = JSON.stringify([[2, "ready", secret], [3, "error", 12, secret], [4, secret], [5, "constructor"]]);
  const storage = {getItem:() => raw, setItem:(_, v) => { raw = v; }};
  const {win, log} = widget(storage);
  log.record(secret);
  log.record("seek", secret);
  log.record("success", 625);
  win.dispatchEvent(Object.assign(new Event("error"), {message:secret}));
  win.dispatchEvent(Object.assign(new Event("unhandledrejection"), {reason:new Error(secret)}));
  assert.doesNotMatch(raw, /private|constructor/);
  assert.deepEqual(JSON.parse(raw).map(row => row[1]), ["ready", "error", "launch", "seek", "success", "script", "promise"]);
  assert.match(log.entries()[2], /Seek succeeded · 625 ms$/);
  for (let i = 0; i < 100; ++i) {
    log.record("seek"); log.record("success", i);
  }
  assert.equal(log.entries().length, 48);
  assert.ok(raw.length < 4096);
  const reopened = widget(storage).log;
  assert.match(reopened.entries()[1], /Seek succeeded · 99 ms$/);
  reopened.toggle();
  reopened.record("error");
  assert.equal(raw, "off");
  assert.deepEqual(widget(storage).log.entries(), []);
  reopened.toggle();
  assert.deepEqual(reopened.entries(), []);
  assert.equal(widget(storage).log.enabled(), true);
});

test("blocked storage and repeated errors do not interrupt the widget or flood the log", () => {
  const fail = () => { throw new Error("Storage denied"); };
  const {win, log} = widget({getItem:fail, setItem:fail});
  assert.equal(log.saved(), false);
  for (let i = 0; i < 100; ++i) win.dispatchEvent(new Event("error"));
  assert.equal(log.entries().length, 2);
  assert.match(log.entries()[0], /Script error/);
  log.toggle();
  assert.equal(log.enabled(), false);
});
