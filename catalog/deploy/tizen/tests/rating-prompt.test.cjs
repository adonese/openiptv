const {test} = require("node:test");
const assert = require("node:assert/strict");
const rules = require("../app/rating-prompt.js");

const MIN = 60000;

test("the question waits for a real watch: ten minutes, a quarter of a short episode, or an episode that followed another", () => {
  const {watched} = rules;
  // A two-hour movie: ten minutes, counting where it resumed.
  assert.equal(watched({watchedMs: 9.9 * MIN, durationMs: 120 * MIN}), false);
  assert.equal(watched({watchedMs: 10 * MIN, durationMs: 120 * MIN}), true);
  // A 22-minute episode: a quarter of it (5.5 minutes).
  assert.equal(watched({watchedMs: 5 * MIN, durationMs: 22 * MIN}), false);
  assert.equal(watched({watchedMs: 5.5 * MIN, durationMs: 22 * MIN}), true);
  // No duration yet: the ten-minute rule.
  assert.equal(watched({watchedMs: 6 * MIN, durationMs: 0}), false);
  // Reached from the episode before (next episode or autoplay): the show has had its watch.
  assert.equal(watched({watchedMs: 0, durationMs: 45 * MIN, followed: true}), true);
});

test("a pause asks once, then shows one chip; a rated title always shows its rating compactly", () => {
  const {pauseMode} = rules;
  const enough = {watchedMs: 20 * MIN, durationMs: 100 * MIN};
  assert.equal(pauseMode({current: "", asked: false, watchedMs: MIN, durationMs: 100 * MIN}), "", "too early to ask");
  assert.equal(pauseMode({current: "", asked: false, ...enough}), "ask");
  assert.equal(pauseMode({current: "", asked: true, ...enough}), "compact", "asked before: no second question");
  assert.equal(pauseMode({current: "liked_it", asked: false, watchedMs: 0, durationMs: 100 * MIN}), "rated");
  assert.equal(pauseMode({current: "not_my_thing", asked: true, ...enough}), "rated");
});

test("pressing a choice rates; pressing the selected one again clears it", () => {
  assert.equal(rules.next("", "loved_it"), "loved_it");
  assert.equal(rules.next("liked_it", "loved_it"), "loved_it");
  assert.equal(rules.next("loved_it", "loved_it"), "clear_rating");
  assert.deepEqual(rules.CHOICES.map(c => c.label), ["Loved it", "Liked it", "Not for me"]);
  assert.equal(rules.heading("series", false), "Rate this show");
  assert.equal(rules.heading("movie", false), "Rate this movie");
  assert.equal(rules.heading("movie", true), "How was it?");
  assert.equal(rules.heading("series", true), "How’s this show?");
});

test("the asked memory keeps catalog IDs only, per viewer, bounded, and survives broken storage", () => {
  const data = new Map();
  const storage = {getItem: k => data.get(k) ?? null, setItem: (k, v) => data.set(k, v)};
  const a = rules.memory(storage, "viewer-a"), b = rules.memory(storage, "viewer-b");
  assert.equal(a.asked("1:series:7"), false);
  a.mark("1:series:7");
  assert.equal(a.asked("1:series:7"), true);
  assert.equal(b.asked("1:series:7"), false, "another viewer was never asked");
  assert.equal(rules.memory(storage, "viewer-a").asked("1:series:7"), true, "kept across player instances");
  for (let i = 0; i < 250; i++) a.mark("1:movie:" + i);
  const saved = JSON.parse(data.get("openiptv.tv.rating-prompt.v1/viewer-a"));
  assert.equal(saved.length, 200);
  assert.ok(saved.every(id => /^1:(movie|series):\d+$/.test(id)));
  assert.equal(a.asked("1:series:7"), false, "the oldest drops out");
  const broken = rules.memory({getItem() { throw Error("denied"); }, setItem() { throw Error("full"); }}, "viewer");
  assert.equal(broken.asked("x"), false);
  broken.mark("x");
  assert.equal(broken.asked("x"), true, "remembered for the session");
  const none = rules.memory(undefined, undefined);
  none.mark("y");
  assert.equal(none.asked("y"), true);
});

class Node {
  constructor(doc, tag) { this.ownerDocument = doc; this.tag = tag; this.children = []; this.attributes = {}; this.text = ""; }
  appendChild(node) { this.children.push(node); node.parent = this; return node; }
  setAttribute(name, value) { this.attributes[name] = String(value); }
  focus() { this.ownerDocument.activeElement = this; }
  click() { this.onclick?.(); }
  set textContent(value) { this.text = value; this.children = []; }
  get textContent() { return this.text + this.children.map(n => n.textContent).join(""); }
  shown() { return this.hidden ? [] : [this, ...this.children.flatMap(n => n.shown())]; }
}

function harness(results = []) {
  const doc = {createElement: tag => new Node(doc, tag)};
  const parent = new Node(doc, "div");
  const chosen = [];
  const row = rules.row(parent, {choose: value => { chosen.push(value); return results.length ? results.shift() : true; }});
  const visible = () => row.node.shown().filter(n => n.tag === "button").map(n => n.textContent);
  const status = () => row.node.children.at(-1).text;
  const label = () => row.node.children[0];
  const key = (name, repeat = false) => row.key(name, {repeat});
  return {doc, row, chosen, visible, status, label, key};
}

test("the row: three choices, Left/Right between them, OK rates and toggles, Up hands back, quiet thanks", () => {
  const h = harness();
  assert.equal(h.row.visible(), false);
  h.row.show({mode: "ask", kind: "series", current: ""});
  assert.equal(h.label().text, "Rate this show");
  assert.deepEqual(h.visible(), ["Loved it", "Liked it", "Not for me"]);
  assert.equal(h.row.contains(h.doc.activeElement), false, "showing it takes no focus");
  h.row.focus();
  assert.equal(h.doc.activeElement.textContent, "Loved it", "no rating yet: the first choice");
  assert.equal(h.key("ArrowLeft"), true);
  assert.equal(h.doc.activeElement.textContent, "Loved it", "the row ends at its first choice");
  h.key("ArrowRight"); h.key("ArrowRight"); h.key("ArrowRight");
  assert.equal(h.doc.activeElement.textContent, "Not for me");
  h.key("ArrowLeft");
  assert.equal(h.key("Enter"), true);
  assert.deepEqual(h.chosen, ["liked_it"]);
  assert.equal(h.doc.activeElement.attributes["aria-pressed"], "true");
  assert.equal(h.status(), "Thanks, your picks will follow this");
  assert.equal(h.key("Enter", true), true, "a held OK does not repeat");
  assert.deepEqual(h.chosen, ["liked_it"]);
  h.key("Enter");
  assert.deepEqual(h.chosen, ["liked_it", "clear_rating"], "the selected choice again clears it");
  assert.equal(h.doc.activeElement.attributes["aria-pressed"], "false");
  assert.equal(h.status(), "Rating cleared");
  assert.equal(h.key("ArrowUp"), "up");
  assert.equal(h.key("ArrowDown"), true, "Down stays in the row");
  assert.equal(h.key("MediaPlayPause"), false, "Play/Pause is the player's");
  assert.equal(h.key("Back"), false, "Back is the player's");
});

test("the compact chip shows the rating; OK opens the choices on it; a failed save says so", () => {
  const h = harness([false]);
  h.row.show({mode: "rated", kind: "movie", current: "not_my_thing"});
  assert.equal(h.label().text, "Your rating");
  assert.deepEqual(h.visible(), ["Not for me"]);
  h.row.focus();
  assert.equal(h.doc.activeElement.attributes["aria-pressed"], "true");
  h.key("Enter");
  assert.deepEqual(h.visible(), ["Loved it", "Liked it", "Not for me"]);
  assert.equal(h.doc.activeElement.textContent, "Not for me", "focus lands on the current rating");
  assert.equal(h.label().text, "Rate this movie");
  h.key("ArrowLeft"); h.key("ArrowLeft"); h.key("Enter");
  assert.deepEqual(h.chosen, ["loved_it"]);
  assert.equal(h.status(), "Couldn’t save your rating. Try again.");
  assert.equal(h.doc.activeElement.attributes["aria-pressed"], "false", "nothing changed");
  // Unrated but asked before: one "Rate" chip, no label.
  h.row.show({mode: "compact", kind: "series", current: ""});
  assert.equal(h.label().hidden, true);
  assert.deepEqual(h.visible(), ["Rate this show"]);
  assert.equal(h.status(), "", "a new view starts without the last message");
  h.row.focus(); h.key("Enter");
  assert.equal(h.doc.activeElement.textContent, "Loved it");
  // The end of a title asks in its own words.
  h.row.show({mode: "ask", kind: "movie", current: "", end: true});
  assert.equal(h.label().text, "How was it?");
  h.row.hide();
  assert.equal(h.row.visible(), false);
  assert.equal(h.row.contains(h.doc.activeElement), false);
});
