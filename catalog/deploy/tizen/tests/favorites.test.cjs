const {test} = require("node:test");
const assert = require("node:assert/strict");
const Saved = require("../app/favorites.js");

const lostEN = {kind: "series", id: "10", catalogId: "1:series:10", title: "EN - Lost", work: {key: "lost", year: 2004, ids: {tmdb: "4607"}}};
const lostAR = {kind: "series", id: "11", title: "AR - Lost", work: {key: "lost", year: 2004}};
const lostNoYear = {kind: "series", id: "12", title: "GR - Lost", work: {key: "lost"}};
const otherLost = {kind: "series", id: "13", title: "Lost (2021)", work: {key: "lost", year: 2021, ids: {tmdb: "999"}}};
const film = {kind: "movie", id: "10", title: "Lost", work: {key: "lost", year: 2004}};

test("a favorite marks every copy of its work and no other work", () => {
  const saved = Saved.index([lostEN]);
  assert.equal(saved.match(lostEN), lostEN);
  assert.equal(saved.match(lostAR), lostEN, "same canonical title and year");
  assert.equal(saved.match({...lostAR, work: {key: "lost", year: 2004, ids: {tmdb: "4607"}}}), lostEN, "shared TMDB id");
  assert.equal(saved.match(lostNoYear), null, "a missing year never joins two same-titled shows");
  assert.equal(saved.match(otherLost), null, "a conflicting year and id keep them apart");
  assert.equal(saved.match(film), null, "a film never matches a series");
  assert.equal(saved.match({...otherLost, work: {key: "x", year: 2004, ids: {tmdb: "4607"}}}), lostEN);
  // The catalog's own grouping, either way round.
  assert.equal(Saved.index([{kind: "series", id: "20", catalogId: "1:series:20"}]).match({kind: "series", id: "21",
    work: {key: "", roots: ["1:series:20"]}})?.id, "20");
  const proven = Saved.index([{...lostEN, work:{...lostEN.work, roots:[lostEN.catalogId, "1:series:11"]}}]);
  assert.equal(proven.match({...lostAR, catalogId:"1:series:11", work:{key:""}}).id, lostEN.id);
  assert.equal(proven.match({...lostEN, id:"14", catalogId:"1:series:14"}), null, "the catalog separated this same-year title");
  // A collapsed card matches through the copies behind it.
  assert.equal(Saved.index([lostNoYear]).match(lostEN, [lostAR, lostNoYear]), lostNoYear);
  assert.deepEqual(Saved.index([lostEN, lostAR, otherLost]).all(lostAR).map(row => row.id), ["11", "10"]);
  assert.deepEqual(Saved.unique([lostAR, lostEN, otherLost, lostNoYear]).map(row => row.id), ["11", "13", "12"]);
});

test("the viewer's place in a show follows its copies and treats Up next as still ahead", () => {
  const place = Saved.frontiers([
    {seriesId: "11", seriesWork: {key: "lost", year: 2004}, season: 2, number: 5, playedAt: 500},
    {seriesId: "10", season: 1, number: 9, playedAt: 900},
    {seriesId: "30", season: 3, number: 1, playedAt: 50, next: true}
  ]);
  assert.deepEqual(place(lostEN), {key: 20005, at: 900, seriesId: "10"});
  assert.equal(place({kind: "series", id: "30"}).key, 30000.5);
  assert.equal(place(otherLost), null);
});

test("a new episode is one the viewer hasn't reached that aired since they watched or saved", () => {
  const day = 86400000, watched = new Date(2026, 10, 20, 21).getTime();
  const latest = Saved.latestAired([
    {id: "a", season: 2, number: 5, airDate: "2026-11-13"}, {id: "b", season: 2, number: 6, airDate: "2026-11-27"},
    {id: "c", season: 2, number: 7, airDate: "2026-12-04"}, {id: "s", season: 0, number: 9, airDate: "2026-11-28"}
  ], "2026-11-29");
  assert.deepEqual(latest, {id: "b", catalogId: "", season: 2, number: 6, airDate: "2026-11-27"});
  const frontier = {key: Saved.episodeKey(2, 5), at: watched};
  assert.equal(Saved.isNew({latest, frontier, savedAt: 0}), true);
  assert.equal(Saved.isNew({latest, frontier: {key: Saved.episodeKey(2, 6), at: watched}}), false, "already reached");
  assert.equal(Saved.isNew({latest, frontier: {key: Saved.episodeKey(2, 6) - .5, at: watched}}), true, "Up next is still ahead");
  assert.equal(Saved.isNew({latest, frontier: {key: Saved.episodeKey(1, 2), at: watched + 10 * day}}), false,
    "behind on an old show: nothing aired since they last watched");
  assert.equal(Saved.isNew({latest, frontier: null, savedAt: watched}), true, "aired after it was saved");
  assert.equal(Saved.isNew({latest, frontier: null, savedAt: watched + 9 * day}), false);
  assert.equal(Saved.isNew({latest, frontier: null, savedAt: 0}), false, "no reference time, no claim");
  // Without air dates only a changed provider listing counts.
  const undated = {...latest, airDate: ""};
  assert.equal(Saved.isNew({latest: undated, frontier, addedAt: watched + day}), true);
  assert.equal(Saved.isNew({latest: undated, frontier, addedAt: watched - day}), false);
  assert.equal(Saved.worthChecking({frontier, addedAt: watched - day}), false, "an unchanged listing needs no read");
  assert.equal(Saved.worthChecking({frontier, addedAt: watched + day}), true);
  assert.equal(Saved.worthChecking({frontier: null, savedAt: watched}), true, "unknown listing revision");
});

test("My Shows puts a new episode first, then the latest watch or save; finished films go last", () => {
  const rows = ["a", "b", "c", "d"].map(id => ({kind: "series", id}));
  const saved = {a: 40, b: 10, c: 30, d: 20}, watched = {b: 50};
  const ordered = Saved.order(rows, {savedAt: r => saved[r.id], lastAt: r => watched[r.id] || 0, fresh: r => r.id === "d"});
  assert.deepEqual(ordered.map(r => r.id), ["d", "b", "a", "c"]);
  const films = Saved.order(rows, {savedAt: r => saved[r.id], finished: r => r.id === "a"});
  assert.deepEqual(films.map(r => r.id), ["c", "d", "b", "a"]);
});

test("the scan reads only shows whose listing changed, two at a time, and asks progress before calling anything new", async () => {
  const shows = Array.from({length: 6}, (_, i) => ({kind: "series", id: String(i), addedAt: i === 0 ? 100 : 5000}));
  let running = 0, peak = 0;
  const reads = [], asked = [], reported = new Map();
  await Saved.scan({shows, current: () => true,
    frontier: show => show.id === "2" ? null : {key: Saved.episodeKey(1, 1), at: 1000},
    savedAt: () => 1000,
    summary: async show => {
      reads.push(show.id);
      running++; peak = Math.max(peak, running);
      await new Promise(resolve => setTimeout(resolve, 5));
      running--;
      if (show.id === "5") throw new Error("offline");
      return {id: "e" + show.id, season: 1, number: show.id === "4" ? 1 : 2, airDate: ""};
    },
    // Show 3's place here is S1 E1, but the viewer finished its newest episode on another device.
    watched: async episode => { asked.push(episode.id); return episode.id === "e3"; },
    report: (show, latest) => reported.set(show.id, latest && latest.id)});
  assert.deepEqual(reads.sort(), ["1", "2", "3", "4", "5"], "show 0's listing is older than the last watch");
  assert.equal(peak, 2);
  assert.deepEqual(asked.sort(), ["e1", "e2", "e3"], "every candidate, with or without a place here");
  assert.deepEqual(Object.fromEntries(reported), {0: null, 1: "e1", 2: "e2", 3: null, 4: null, 5: null});
});

test("each check covers the shows on screen and a window that moves through the rest of a long list", () => {
  const rows = Array.from({length: 40}, (_, i) => i);
  let offset = 0;
  const seen = new Set();
  for (let check = 0; check < 3; check++) {
    const {shows, next} = Saved.rotation(rows, offset, 24, 12);
    assert.equal(shows.length, 24);
    assert.deepEqual(shows.slice(0, 12), rows.slice(0, 12));
    shows.forEach(row => seen.add(row));
    offset = next;
  }
  assert.equal(seen.size, 40, "the whole tail is reached in three checks");
  assert.deepEqual(Saved.rotation(rows.slice(0, 20), 7), {shows: rows.slice(0, 20), next: 0}, "a short list is checked whole");
  assert.deepEqual(Saved.rotation(rows.slice(0, 10), 5).shows, rows.slice(0, 10));
});

test("the newest-episode memo keeps numbers only, reuses an unchanged listing for a day and drops URLs", () => {
  const data = new Map();
  const storage = {getItem: key => data.get(key) ?? null, setItem: (key, value) => data.set(key, value)};
  const memo = Saved.summaries(storage, "memo", 2);
  const latest = {id: "77", catalogId: "1:episode:77", season: 3, number: 4, airDate: "2026-11-20", directUrl: "https://x/y"};
  assert.equal(memo.get("series:1", 500, 0), undefined);
  memo.set("series:1", 500, latest, 0);
  assert.deepEqual(memo.get("series:1", 500, 20 * 3600000), {id: "77", catalogId: "1:episode:77", season: 3, number: 4, airDate: "2026-11-20"});
  assert.equal(memo.get("series:1", 600, 5 * 3600000), undefined, "a changed listing reads again after four hours");
  assert.equal(memo.get("series:1", 500, 25 * 3600000), undefined);
  memo.set("series:2", 0, null, 1);
  memo.set("series:3", 0, {id: "a?token=1", season: 1, number: 1}, 2);
  assert.equal(memo.get("series:2", 0, 2), null, "no episodes is remembered too");
  assert.equal(memo.get("series:3", 0, 2), undefined, "an ID that looks like a URL is never stored");
  assert.doesNotMatch(data.get("memo"), /https?:|token/);
  memo.set("series:4", 0, null, 3);
  assert.deepEqual(Object.keys(JSON.parse(data.get("memo"))).sort(), ["series:2", "series:4"]);
  assert.deepEqual(Saved.summaries({getItem: () => "{bad", setItem() { throw new Error("full"); }}, "x").get("a", 0), undefined);
});
