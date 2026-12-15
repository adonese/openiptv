"use strict";
const {test, afterEach} = require("node:test");
const assert = require("node:assert/strict");
const TVFormat = require("../app/format.js");

const evening = new Date(2026, 10, 28, 19, 5), morning = new Date(2026, 10, 28, 7, 32);
afterEach(() => { delete globalThis.tizen; TVFormat.reset(); });

test("the TV's 24-hour setting gives zero-padded 24-hour times everywhere", () => {
  globalThis.tizen = {time: {getTimeFormat: () => "h:m:s"}};
  TVFormat.reset();
  assert.equal(TVFormat.hour12(), false);
  assert.equal(TVFormat.time(evening), "19:05");
  assert.equal(TVFormat.time(morning.getTime()), "07:32");
  assert.equal(TVFormat.range(morning, evening), "07:32–19:05");
});

test("the TV's 12-hour setting gives 7:05 PM, always with English digits", () => {
  globalThis.tizen = {time: {getTimeFormat: () => "h:m:s ap"}};
  TVFormat.reset();
  assert.equal(TVFormat.hour12(), true);
  assert.equal(TVFormat.time(evening), "7:05 PM");
  assert.equal(TVFormat.time(morning), "7:32 AM");
});

test("without Tizen it follows the locale's own cycle; a broken API or bad value never throws", () => {
  const expected = new Intl.DateTimeFormat(undefined, {hour: "numeric"}).resolvedOptions().hourCycle;
  assert.equal(TVFormat.hour12(), expected === "h12" || expected === "h11");
  globalThis.tizen = {time: {getTimeFormat() { throw new Error("not supported"); }}};
  TVFormat.reset();
  assert.equal(typeof TVFormat.hour12(), "boolean");
  assert.equal(TVFormat.time(NaN), "");
  assert.equal(TVFormat.time("not a date"), "");
  assert.equal(TVFormat.time(null), "");
  assert.equal(TVFormat.range(evening, NaN), TVFormat.time(evening));
  assert.match(TVFormat.time(evening), /^[0-9: APM]+$/);              // no Arabic-Indic digits
});

test("one metadata line: year · running time · genres, with empty parts dropped", () => {
  assert.equal(TVFormat.duration(4980), "1 h 23 min");
  assert.equal(TVFormat.duration(7200), "2 h");
  assert.equal(TVFormat.duration(30), "1 min");
  assert.equal(TVFormat.duration(0), "");
  assert.equal(TVFormat.duration(NaN), "");
  assert.equal(TVFormat.genres("Drama / Crime, drama | Action"), "Drama, Crime");
  assert.equal(TVFormat.genres("Comedy", 2), "Comedy");
  assert.equal(TVFormat.genres(""), "");
  assert.equal(TVFormat.meta("2023", TVFormat.duration(4980), TVFormat.genres("Comedy")), "2023 · 1 h 23 min · Comedy");
  assert.equal(TVFormat.meta("", null, false, " 2019 ", ["S1 E2", ""]), "2019 · S1 E2");
  assert.equal(TVFormat.meta(), "");
});

test("programme copy adds information and a company list does not become a director credit", () => {
  const format = require("../app/format.js");
  assert.equal(format.programmeDescription({title:"The Final · Live",description:"The final."}), "");
  assert.equal(format.programmeDescription({title:"Highlights",description:"High"}),"High");
  assert.equal(format.programmeDescription({title:"أخبار المساء",description:"أخبار المساء."}), "");
  assert.equal(format.directorCredit("North Pier, Ridge Productions, Open Water Pictures"),"");
  assert.equal(format.directorCredit("Ria Field, John Mills"),"Ria Field, John Mills");
});

test("one metadata line: rating, year, running time, genres; no source word", () => {
  assert.equal(TVFormat.rating(7.83), "★ 7.8");
  assert.equal(TVFormat.rating(0), "");
  assert.equal(TVFormat.line({rating: 7.83, year: 2022, seconds: 10560, genre: "Crime / Thriller, Crime"}),
    "★ 7.8 · 2022 · 2 h 56 min · Crime, Thriller");
  assert.equal(TVFormat.line({year: 2020}), "2020");
});

test("a display category reads its styled format once", () => {
  assert.equal(TVFormat.categoryName("KIDS ⁴ᴷ ³⁸⁴⁰ᴾ ᴰᵒˡᵇʸ ⱽᶦˢᶦᵒⁿ"),"Kids 4K Dolby Vision");
});
