const test = require("node:test");
const assert = require("node:assert/strict");
const {run, summary, table} = require("../bench/navigation.cjs");

test("navigation harness isolates setup and records physical keys, actual decodes, focus and return evidence", async () => {
  const report = await run({ids:["J1-picked","J3-adjacent","J8"],rate:1});
  const picks = report.journeys.J1.legs[0];
  assert.deepEqual(picks.parts.samples.map(s => s.id),["3","6","9"]);
  assert.deepEqual(picks.parts.samples.map(s => s.label),["4K","Full HD","Full HD"]);
  assert.equal(picks.parts.winner,"3");
  assert.equal(picks.metrics.presses,picks.parts.samples.reduce((n,s) => n+s.presses,picks.parts.settlePresses));
  for (const sample of picks.parts.samples) {
    assert.ok(sample.dwellMs > 0 && sample.dwellMs <= 2000);
    assert.equal(typeof sample.visibleBeforeBannerHid,"boolean");
    assert.equal(sample.visibleWithin2s,!!sample.label);
  }
  const zap = report.journeys.J3.legs[0];
  assert.equal(report.journeys.J3.scoredPresses,0);
  assert.equal(report.journeys.J1.scoredPresses,picks.metrics.presses);
  assert.equal(report.scoredPresses,report.metrics.presses-zap.metrics.presses);
  assert.deepEqual(zap.steps.map(s => s.key),["CH-"]);
  assert.deepEqual(zap.events.filter(e => ["open","close"].includes(e.type)).map(e => [e.type,e.id]),
    [["close","2"],["open","1"]]);
  assert.equal(zap.metrics.opens,1);
  assert.ok(zap.metrics.zapP95 > 0 && zap.metrics.frameP95 > 0);
  const movie = report.journeys.J8.legs[0];
  assert.ok(movie.steps.some(s => s.to !== s.from && Number.isFinite(s.focusMs)));
  assert.ok(movie.steps.some(s => s.paintMs > 0));
  assert.equal(movie.lists.length,1);
  assert.ok(movie.events.some(e => e.type === "open" && e.id === "1019"));
  assert.ok(movie.steps.some(s => s.key === "OK" && s.from === "version/movie:1019" && s.tune === "1019"));
  const versionBack = movie.returns.find(r => r.label === "alternate movie → Details");
  assert.equal(versionBack.before.focus,"versions");
  assert.equal(versionBack.after.focus,movie.steps.find(s => s.key === "Back" && s.view === "detail").to);
  const grid = movie.returns.find(r => r.label.includes("row 4"));
  assert.ok(grid.before.scroll["browse-grid"][2] > 0);
  assert.deepEqual(grid.after.scroll,grid.before.scroll);
  assert.ok(grid.before.category && grid.before.sort);
  for (const r of movie.returns) assert.equal(r.pass,r.differences.length === 0);
  const paged = report.journeys.J8.legs.find(l => l.variant === "second catalog page");
  assert.equal(paged.returns[0].before.focus,"browse/movie:61");
  const sort = report.journeys.J8.legs.find(l => l.variant === "provider sort + held Back");
  assert.ok(sort.steps.some(s => s.from === "choice/title" && s.key === "OK"));
  const held = sort.steps.filter(s => s.hold);
  assert.equal(held.length,1);
  assert.equal(typeof held[0].hold.advanced,"boolean");
  assert.deepEqual(report.metrics,summary([picks,zap,...report.journeys.J8.legs]));
  assert.match(table(report,report),/J3-adjacent \| 1 \(0\)/);
});

test("a known no-op, lost focus and blocking key handler reach the corresponding counters", async () => {
  const {chromium} = require("playwright");
  const {installProbe} = require("../bench/navigation-probe.cjs");
  const browser = await chromium.launch();
  try {
    const page = await browser.newPage();
    await page.setContent("<button>Origin</button>");
    await page.evaluate(() => {
      window.navDecoder = {id:null,events:[]};
      document.querySelector("button").focus();
      document.addEventListener("keydown", e => {
        if (e.key !== "Back") return;
        // Known main-thread stall, independent of the application's target budget.
        const end = performance.now()+125;
        while (performance.now() < end) {}
        document.activeElement.blur();
      });
    });
    await page.evaluate(installProbe);
    const noop = await page.evaluate(() => navProbe.press({key:"Left"}));
    const back = await page.evaluate(() => navProbe.press({key:"Back"}));
    assert.equal(noop.deadEnd,true);
    assert.equal(noop.focusLoss,null);
    assert.equal(back.deadEnd,false);
    assert.equal(back.focusLoss,"body");
    assert.ok(back.longTasks.some(t => t.ms > 100));
    await assert.rejects(page.evaluate(() => navProbe.press({key:"PreviousChannel"})),/Non-SolarCell/);
  } finally { await browser.close(); }
});

test("navigation ceilings catch per-KPI regressions and a single late held step", () => {
  const {checkBudget} = require("../bench/navigation.cjs");
  const {journeys} = require("../bench/navigation-journeys.cjs");
  const report = {cpu:6, journeys:Object.fromEntries(Object.keys(journeys).map(k => [k,{}])),
    metrics:{focusP95:20, frameP95:33, cachedPaintP95:100, longTasks:0},
    menu:{open:[16], step:[{ms:16}], entry:[{ms:60}],
      held:[{hz:15, frames:[15,22,16], missedFrames:0, afterRelease:0}]}};
  assert.doesNotThrow(() => checkBudget(report));
  for (const id of ["J8","J9"]) {
    const drift = {legs:[{returns:[{pass:false,label:"Back to poster",differences:["scroll"]}]}]};
    assert.throws(() => checkBudget({...report,journeys:{...report.journeys,[id]:drift}}), /Back to poster changed scroll/);
  }
  for (const [name,key,value] of [["P1","focusP95",33],["P2","frameP95",41],
    ["P3","cachedPaintP95",121],["P4","longTasks",1]]) {
    assert.throws(() => checkBudget({...report, metrics:{...report.metrics, [key]:value}}),new RegExp(name));
  }
  for (const [key,value] of [["open",[41]],["step",[{ms:41}]],["entry",[{ms:91}]]]) {
    assert.throws(() => checkBudget({...report,menu:{...report.menu,[key]:value}}),new RegExp("Rail "+key));
  }
  for (const change of [{frames:[17,80,16]}, {afterRelease:1}, {missedFrames:1}]) {
    assert.throws(() => checkBudget({...report,menu:{...report.menu,held:[{...report.menu.held[0],...change}]}}),/15 Hz/);
  }
});
