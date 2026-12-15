"use strict";
// One card per work: the catalog's exact-work rule on list rows, paging and the choice.
const test = require("node:test");
const assert = require("node:assert/strict");
const editions = require("../app/editions.js");

let next = 0;
const copy = (title, work, extra = {}) => ({kind: "series", id: String(++next), catalogId: "1:series:" + next, title, work, ...extra});
const lost = (prefix, extra) => copy(prefix + " - Lost", {key: "lost", year: 2004, ids: {tmdb: "4607"}}, extra);

test("copies with one canonical title, year and ID are one work; a conflicting year or ID never is", () => {
  const universe = items => items.map(editions.workOf);
  const same = (a, b, all = [a, b]) => editions.sameWork(editions.workOf(a), editions.workOf(b), universe(all));
  assert.ok(same(lost("GR"), lost("EN")));
  assert.ok(same(copy("Lost", {key: "lost"}), copy("AR - Lost", {key: "lost", year: 2004})));        // a missing year is no conflict
  assert.ok(!same(copy("Lost", {key: "lost", year: 2004}), copy("Lost", {key: "lost", year: 2021})));
  assert.ok(!same(copy("Lost", {key: "lost", ids: {tmdb: "1"}}), copy("Lost", {key: "lost", ids: {tmdb: "2"}})));
  assert.ok(!same(copy("Lost", {key: "lost"}), copy("Lost Girl", {key: "lost girl"})));
  // A shared ID joins translated titles; a missing year cannot bridge two dated remakes in view.
  assert.ok(same(copy("Lost", {key: "lost", ids: {tmdb: "4607"}}), copy("لوست", {key: "لوست", ids: {tmdb: "4607"}})));
  const undated = copy("Lost", {key: "lost"}), dated = copy("Lost", {key: "lost", year: 2004}), remake = copy("Lost", {key: "lost", year: 2021});
  assert.ok(!same(undated, dated, [undated, dated, remake]));
  // Kinds never mix, and rows without the catalog's identity (device lists) never group.
  assert.ok(!editions.sameWork(editions.workOf(lost("GR")), editions.workOf({...lost("EN"), kind: "movie"}), []));
  assert.equal(editions.workOf({kind: "series", id: "9", title: "Lost"}), null);
  assert.equal(editions.workOf({kind: "live", id: "9", work: {key: "lost"}}), null);
});

test("the catalog's own exact_work answer wins when it sent one", () => {
  const a = copy("Lost", {key: "lost", roots: ["1:series:a", "1:series:b"]}, {catalogId: "1:series:a"});
  const b = copy("Lost (US)", {key: "lost", roots: ["1:series:a", "1:series:b"]}, {catalogId: "1:series:b"});
  const c = copy("Lost", {key: "lost", roots: ["1:series:c"]}, {catalogId: "1:series:c"});
  const d = copy("Lost", {key: "lost"});
  const groups = editions.group([a, c, b, d]);
  assert.deepEqual(groups.map(group => group.copies.map(item => item.title)), [["Lost", "Lost (US)"], ["Lost"], ["Lost"]]);
});

test("pages merge into the works already shown: nothing lost, nothing twice", () => {
  const collected = editions.collector();
  const gr = lost("GR"), en = lost("EN"), film = copy("Harbor", {key: "harbor"}), de = lost("DE"), ar = lost("AR"), plain = {kind: "series", id: "x", title: "Lost"};
  const first = collected.add([gr, film, en]);
  assert.deepEqual(first.started.map(group => group.copies.length), [2, 1]);
  assert.deepEqual(first.grown, []);
  const second = collected.add([de, plain, ar]);
  assert.deepEqual(second.started.map(group => group.copies[0]), [plain]);          // a row without identity stands alone
  assert.equal(second.grown.length, 1);
  assert.equal(second.grown[0], first.started[0]);
  assert.deepEqual(second.grown[0].copies, [gr, en, de, ar]);
  const all = collected.groups().flatMap(group => group.copies);
  assert.equal(all.length, 6);
  assert.equal(new Set(all).size, 6);
  assert.equal(collected.groupOf(ar), first.started[0]);
});

test("the shown copy: watched last, else the best picture, else the viewer's language, else the list's order", () => {
  const gr = lost("GR"), en = lost("EN", {measured: {width: 1920, height: 1080}}), ar = lost("AR"), de = lost("DE");
  const options = extra => ({score: item => item.measured ? item.measured.width * item.measured.height : 0,
    speaks: (item, language) => item.title.startsWith(language.toUpperCase() + " -"), ...extra});
  assert.deepEqual(editions.choose([gr, en, ar], options({progress: item => item === ar ? {playedAt: 5, position: 60} : null})),
    {copy: ar, why: "last"});
  assert.equal(editions.choose([gr, en, ar], options({progress: item => item === ar ? {playedAt: 5, position: 0} : null})).copy, en);
  assert.deepEqual(editions.choose([gr, en, ar], options({language: "ar"})), {copy: en, why: "best"});
  assert.deepEqual(editions.choose([gr, de, ar], options({language: "ar"})), {copy: ar, why: "language"});
  assert.deepEqual(editions.choose([gr, de, ar], options({language: "fi"})), {copy: gr, why: ""});
  assert.deepEqual(editions.choose([gr, de, ar], options({})), {copy: gr, why: ""});
});

test("a resumed Persian copy keeps its work title and playback identity", () => {
  global.window = global.window || {};
  require("../app/format.js");
  require("../app/library.js");
  const ir = {...lost("IR"), title: "IR - چراغ بندر", providerTitle: "IR - چراغ بندر", displayTitle: "Harbor Light"};
  const en = {...lost("EN"), title: "EN - Harbor Light", displayTitle: "Harbor Light"};
  const {copy} = editions.choose([en, ir], {progress: item => item === ir ? {playedAt: 10, position: 60} : null});
  assert.equal(copy, ir);
  assert.equal(window.TVLibrary.presentation(copy).title, "Harbor Light");
  assert.equal(copy.providerTitle, "IR - چراغ بندر");
});
