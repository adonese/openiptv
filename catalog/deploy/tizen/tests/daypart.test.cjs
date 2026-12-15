"use strict";
// Home by time of day: the rules, with fixed clocks for each daypart and a cold start.
const test = require("node:test");
const assert = require("node:assert/strict");
const daypart = require("../app/daypart.js");

const at = text => new Date(text);                 // local time, like the TV
const weekend = [6, 7];                            // Saturday and Sunday
const table = rows => ({v: 1, c: rows});
const row = (news, sport, live, movie, episode) => [news, sport, live, movie, episode];

test("dayparts: morning, afternoon, evening and night, with the small hours in the night before", () => {
  const slot = text => { const s = daypart.slotOf(at(text), weekend); return s.key + " " + s.day; };
  assert.equal(slot("2026-11-24T05:00:00"), "weekday.morning 2");      // Tuesday
  assert.equal(slot("2026-11-24T11:59:00"), "weekday.morning 2");
  assert.equal(slot("2026-11-24T12:00:00"), "weekday.afternoon 2");
  assert.equal(slot("2026-11-24T17:00:00"), "weekday.evening 2");
  assert.equal(slot("2026-11-24T22:00:00"), "weekday.night 2");
  assert.equal(slot("2026-11-25T04:59:00"), "weekday.night 2");        // Wednesday 4:59 is Tuesday night
  assert.equal(slot("2026-11-28T15:00:00"), "weekend.afternoon 6");    // Saturday
  assert.equal(slot("2026-11-28T01:00:00"), "weekday.night 5");        // Saturday 1 am is Friday night…
  assert.equal(daypart.slotOf(at("2026-11-28T01:00:00"), [5, 6]).key, "weekend.night");   // …a weekend where Friday is one
  assert.ok(daypart.weekendDays("en-US").every(day => day >= 1 && day <= 7));
  assert.deepEqual(daypart.weekendDays("not a locale!"), [6, 7]);
});

test("what a start counts as: the catalog's channel genre first, then plain words in the name", () => {
  assert.equal(daypart.kindOf({kind: "movie"}), "movie");
  assert.equal(daypart.kindOf({kind: "episode"}), "episode");
  assert.equal(daypart.kindOf({kind: "live", title: "Channel 4", liveGenre: "news"}), "news");
  assert.equal(daypart.kindOf({kind: "live", title: "World News", liveGenre: "sports"}), "sport");
  assert.equal(daypart.kindOf({kind: "live", title: "Sky Sports News HD"}), "sport");
  assert.equal(daypart.kindOf({kind: "live", title: "BBC News"}), "news");
  assert.equal(daypart.kindOf({kind: "live", title: "السودان الأخبار"}), "news");
  assert.equal(daypart.kindOf({kind: "live", displayTitle: "قناة الرياضية"}), "sport");
  assert.equal(daypart.kindOf({kind: "live", title: "Newsy Cooking"}), "live");      // whole words only
  assert.equal(daypart.kindOf({kind: "live", title: "Local"}), "live");
  assert.equal(daypart.kindOf({kind: "series"}), "episode");
  assert.equal(daypart.kindOf({kind: "radio"}), "");
  assert.equal(daypart.kindOf(null), "");
});

test("cold start keeps today's order and only names the daypart", () => {
  for (const habits of [null, undefined, {}, {v: 9, c: {"weekday.morning": row(50, 0, 0, 0, 0)}}, table({"weekday.morning": row(3, 0, 1, 0, 0)})]) {
    const plan = daypart.plan(habits, at("2026-11-24T08:00:00"), weekend);
    assert.deepEqual([plan.lead, plan.lift, plan.basis], [null, [], "cold"]);
    assert.equal(daypart.line(plan), "Tuesday morning");
  }
});

test("each daypart lifts the rows of the viewer's own habit", () => {
  const cases = [
    ["2026-11-24T08:00:00", {"weekday.morning": row(6, 0, 1, 0, 1)}, "news", ["onnow", "recent", "live"],
      "Tuesday morning · You usually put the news on around now"],
    ["2026-11-24T20:00:00", {"weekday.evening": row(0, 0, 1, 7, 2)}, "movie", ["continue", "recommendations", "movie"],
      "Tuesday evening · You usually start a film around now"],
    ["2026-11-28T15:00:00", {"weekend.afternoon": row(0, 5, 1, 1, 0)}, "sport", ["sport", "onnow", "recent", "live"],
      "Saturday afternoon · You usually watch sport around now"],
    ["2026-11-25T00:30:00", {"weekday.night": row(0, 0, 0, 1, 8)}, "episode", ["continue", "episodes", "series"],
      "Tuesday night · You usually watch an episode around now"]
  ];
  for (const [when, rows, lead, lift, line] of cases) {
    const plan = daypart.plan(table(rows), at(when), weekend);
    assert.deepEqual([plan.lead, plan.lift, plan.basis], [lead, lift, "slot"], when);
    assert.equal(daypart.line(plan), line);
  }
});

test("a habit needs a clear lead; channels together can still lead; a thin slot borrows its daypart", () => {
  const plan = (rows, when = "2026-11-24T20:00:00") => daypart.plan(table(rows), at(when), weekend);
  assert.equal(plan({"weekday.evening": row(0, 0, 0, 4, 4)}).lead, null);              // a tie
  assert.equal(plan({"weekday.evening": row(0, 0, 1, 5, 4)}).lead, null);              // a lead of one
  assert.equal(plan({"weekday.evening": row(2, 2, 2, 1, 1)}).lead, "live");            // 6 of 8 are channels
  // Saturday morning has two starts; with weekday mornings the daypart has eleven.
  const borrowed = plan({"weekend.morning": row(2, 0, 0, 0, 0), "weekday.morning": row(8, 0, 0, 1, 0)}, "2026-11-28T09:00:00");
  assert.deepEqual([borrowed.lead, borrowed.basis], ["news", "daypart"]);
  // Another daypart's habit never leaks into this one.
  assert.equal(plan({"weekday.morning": row(30, 0, 0, 0, 0)}).lead, null);
});

test("counts are bounded, recent habits win, and a run of channel changes counts once", () => {
  const when = at("2026-11-24T20:00:00");
  let habits = null;
  for (let i = 0; i < 61; i++) habits = daypart.add(habits, {kind: "movie"}, when, weekend);
  assert.deepEqual(habits.c["weekday.evening"], row(0, 0, 0, 30, 0));                  // 61 > 60 halves
  assert.equal(JSON.stringify(daypart.clean(habits)).length < 600, true);
  assert.deepEqual(daypart.clean({v: 1, c: {"weekday.evening": [1e9, -4, "x", 2.7, null]}}).c["weekday.evening"], row(60, 0, 0, 2, 0));
  const count = daypart.counter();
  let tally = null;
  tally = count(tally, {kind: "live", title: "One"}, when, weekend);
  assert.equal(count(tally, {kind: "live", title: "Two"}, new Date(when.getTime() + 60000), weekend), null);
  tally = count(tally, {kind: "movie"}, new Date(when.getTime() + 120000), weekend) || tally;
  tally = count(tally, {kind: "live", title: "Three"}, new Date(when.getTime() + 21 * 60000), weekend) || tally;
  assert.deepEqual(tally.c["weekday.evening"], row(0, 0, 2, 1, 0));
  assert.equal(count(tally, {kind: "radio"}, when, weekend), null);
  assert.doesNotMatch(JSON.stringify(tally), /One|Two|Three|title/);                    // counts only
});
