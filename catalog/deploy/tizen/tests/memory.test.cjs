const {test} = require("node:test");
const assert = require("node:assert/strict");
const {measureCategoryVisits} = require("../bench/memory.cjs");

test("signed-in Movies and Series release discarded category grids and Discover rails", async () => {
  const {before, after, categoryVisits, fixture, plays} = await measureCategoryVisits();
  assert.equal(categoryVisits, 18);
  assert.ok(fixture.nextPages >= 2, "both libraries grew a genre grid");
  assert.ok(fixture.exposures > 0, "signed-in recommendation cards reported exposures");
  assert.equal(plays, 0);

  assert.equal(after.nodes, before.nodes, "DOM nodes after returning to the same Movies genre");
  assert.equal(after.jsEventListeners, before.jsEventListeners, "JS listeners at the same checkpoint");
  assert.deepEqual(before.detached, {trees:0, elements:0, images:0});
  assert.deepEqual(after.detached, before.detached);
});
