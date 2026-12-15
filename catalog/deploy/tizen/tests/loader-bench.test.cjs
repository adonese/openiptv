const test = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const {pathToFileURL} = require("node:url");
const {execFile} = require("node:child_process");
const {promisify} = require("node:util");
const {scriptOrder, cadence, frameWork, animationEvidence, summarize, prefix} = require("../bench/loader-trace.cjs");
const {firstWitness, inlineBytes, options, run} = require("../bench/loader.cjs");

test("frame work starts after the first draw and counts raster worker jobs in the correct interval", () => {
  const events = [[8, "Paint"], [11, "Layout"], [12, "RasterTask"], [28, "UpdateLayoutTree"],
    [30, "Layerize"], [31, "Paint"]].map(([ts, name]) => ({ts, name, ph: "X"}));
  const result = frameWork(events, [10, 20, 30], 0, 40);
  assert.deepEqual(result.counts, {paint: 0, raster: 1, layout: 1, layerTree: 1, style: 1});
  assert.deepEqual(result.workFrames.map(f => [f.draw, f.raster, f.style]), [[2, 1, 0], [3, 0, 1]]);
  assert.equal(result.perFrame.layout, 0.5);
  assert.equal(frameWork(events, [], 0, 40), null);
});

test("a blocked renderer that draws only once cannot pass cadence", () => {
  const c = cadence([0, 2500000], 100000, 2600000, 1e6 / 60);
  assert.equal(c.frames, 1);
  assert.equal(c.estimatedMissed, 149);
  assert.equal(c.worstGapMs, 2400);
  assert.equal(c.p95IntervalMs, null);
});

test("compositor evidence joins animation IDs and failure masks, including numeric zero", () => {
  const events = [{ph: "b", args: {data: {id: "2"}}, ts: 1}, {ph: "n", args: {data: {compositeFailed: 0}}, ts: 2},
    {ph: "n", args: {data: {compositeFailed: 32}}, ts: 3}].map(e => ({...e, name: "Animation", id: "abc"}));
  const active = [{id: "2", properties: ["offset", "width"]}, {id: "7", properties: ["transform"]}];
  const started = [{id: "2", type: "CSSAnimation", source: {backendNodeId: 12}}];
  assert.equal(animationEvidence(events.slice(0, 2), active, started)[0].compositor, true);
  const [bad, unknown] = animationEvidence(events, active, started);
  assert.deepEqual(bad.properties, ["width"]);
  assert.equal(bad.compositor, false);
  assert.equal(unknown.compositor, null);
});

test("paint order includes native DOM handlers and counts nested widget work once", () => {
  const data = (name, ts, dur, url) => ({name, ts, dur, pid:1, tid:2, args:{data:{url}}});
  const anchor = {name:"openiptv-loader-document", ts:1000, pid:1, tid:2, args:{data:{startTime:1}}};
  const events = [anchor, data("FunctionCall", 2000, 400, "file:///widget/index.html"),
    data("FunctionCall", 2050, 100, "file:///widget/index.html"),
    data("EvaluateScript", 2500, 50, "file:///widget/boot.js"),
    data("EvaluateScript", 4000, 100, "file:///widget/startup-bundle.js")];
  const result = scriptOrder(events, 2.45, 2.35);
  assert.equal(result.firstCodeMs, 2);
  assert.equal(result.firstWidgetScriptMs, 2.5);
  assert.equal(result.firstBundleMs, 4);
  assert.equal(result.codeBeforeMarkMs, .35);
  assert.equal(result.markBeforeBundle, true);
  assert.equal(result.markBeforeWidgetScript, true);
});

test("a matching old screen cannot establish a first mark on navigation", () => {
  const frames = [{t: 95, match: true}, {t: 105, match: true}];
  assert.equal(firstWitness(frames, 100), null);
  assert.deepEqual(firstWitness([...frames, {t: 110, match: false}, {t: 125, match: true}], 100), {ms: 25, capturedFrame: 3});
  assert.equal(inlineBytes("unchanged", "unchanged").gzipDelta, 0);
});

test("TV pipeline reports deduplicate frame sequences within the target renderer and layer tree", () => {
  const event = (name, ts, args, ph = "I") => ({name, ts, args, ph, pid: 7, tid: 1});
  const events = ["control-start", "control-end", "show", "visible", "block-start", "block-end", "idle-start", "idle-end"]
    .map((name, i) => ({...event(prefix + name, i * 100000, {}), cat: "blink.user_timing"}));
  events.push(event("SetLayerTreeId", 205000, {data: {frame: "widget", layerTreeId: 2}}));
  const report = (n, ts, state, tree = 2) => event("PipelineReporter", ts, {chrome_frame_reporter: {
    frame_sequence: n, frame_source: 1, layer_tree_host_id: tree, state, has_compositor_animation: true}}, "b");
  events.push(report(11, 402000, "STATE_PRESENTED_PARTIAL"), report(11, 402002, "STATE_PRESENTED_ALL"),
    report(12, 419000, "STATE_DROPPED"), report(13, 430000, "STATE_DROPPED", 3),
    {...report(14, 452000, "STATE_DROPPED"), pid: 8});
  const result = summarize(events, {active: [], started: [], tree: "widget", nominalHz: 60, dataLoss: false});
  assert.equal(result.frameSource, "PipelineReporter (begin vsync)");
  assert.equal(result.blocked.pipelineFrames, 2);
  assert.equal(result.blocked.pipelineDropped, 1);
  assert.equal(result.blocked.pipelinePartial, 0);
});

test("TV entry point returns to the installed document after calibration", {timeout: 60000}, async t => {
  const {chromium} = require("playwright");
  const {widgetSocket} = require("../bench/widget-inspector.cjs");
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "loader-inspector-"));
  const profile = path.join(dir, "profile"), file = path.join(dir, "index.html");
  t.after(() => fs.rmSync(dir, {recursive: true, force: true}));
  fs.writeFileSync(file, '<!doctype html><title>OpenIPTV</title><style>body{background:#111}</style>' +
    '<main id="library-root" class="lib-mode-home"><div class="lib-track"><button class="lib-card">Home</button></div></main>');
  const context = await chromium.launchPersistentContext(profile, {args: ["--remote-debugging-port=0"]});
  try {
    const page = context.pages()[0];
    const url = pathToFileURL(file).href;
    await page.goto(url);
    const port = fs.readFileSync(path.join(profile, "DevToolsActivePort"), "utf8").split("\n")[0];
    const client = await widgetSocket(port, 30000);
    try {
      const {calibration: c} = await run(client, null, options(["--tv", port, "--mode", "calibration"]));
      assert.deepEqual(new Set(c.animations[0].properties), new Set(["transform", "opacity"]));
      assert.equal(c.animations[0].compositor, true);
      assert.equal(c.layers.visible.ownedCount, 1);
      assert.equal(c.layers.after.ownedCount, 0);
      assert.ok(c.firstPaint.firstMarkMs > 0);
      assert.equal(page.url(), url);
      assert.equal(await page.evaluate(() => !window.__loaderLab && !!document.querySelector(".lib-card")), true);
    } finally { client.close(); }
  } finally { await context.close(); }
});

test("normal loader CLI detects a layout animation and a dormant hidden interval", {timeout: 60000}, async t => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "loader-negative-"));
  t.after(() => fs.rmSync(dir, {recursive: true, force: true}));
  const index = path.join(dir, "index.html"), base = path.join(dir, "base.html");
  fs.writeFileSync(base, '<!doctype html><title>Control</title>');
  fs.writeFileSync(index, fs.readFileSync(base, "utf8") + `
    <style>#target{animation:widen 1s linear infinite alternate;background:#fff;height:32px}
    @keyframes widen{from{width:32px}to{width:64px}}</style>
    <div id="target" elementtiming="target">Test</div>
    <script>setInterval(() => {}, 60000)</script>`);
  const args = [path.join(__dirname, "../bench/loader.cjs"), "--mode", "loader", "--url", pathToFileURL(index).href,
    "--selector", "#target", "--show", "target.hidden=false", "--hide", "target.hidden=true",
    "--index", index, "--base-index", base];
  const {stdout} = await promisify(execFile)(process.execPath, args);
  const {loader: r} = JSON.parse(stdout);
  assert.ok(r.afterFirstDraw.counts.layout > 0);
  assert.equal(r.budgets.afterFirstDrawZero, false);
  assert.deepEqual(r.animations[0].properties, ["width"]);
  assert.equal(r.budgets.allAnimationsComposited, false);
  assert.equal(r.handles.idleEnd.intervals, 1);
  assert.equal(r.idle.timerFires, 0);
  assert.equal(r.budgets.hiddenNoSchedules, false);
  assert.ok(r.inlineBytes.gzipDelta > 0);
  assert.ok(r.blocked.estimatedMissed > 0);
  assert.equal(r.budgets.blockedZeroMissed, false);
});
