// Host-side Chrome DevTools Protocol measurements for the browser or a test TV.
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const {pathToFileURL} = require("node:url");
const {execFileSync} = require("node:child_process");
const {gzipSync} = require("node:zlib");
const {parseArgs} = require("node:util");
const {widgetSocket} = require("./widget-inspector.cjs");
const {observeStartup} = require("./startup-metrics.cjs");
const {blank, calibration, installObserver, visible, transition} = require("./loader-page.cjs");
const {prefix, round, percentile, cadence, summarize, cycleWindows, scriptOrder} = require("./loader-trace.cjs");

const tizen = path.join(__dirname, "..");
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
const quote = JSON.stringify;
const usage = 'node loader.cjs [--mode all|baseline|calibration|loader] [--tv PORT [--host HOST]] ' +
  '[--url URL] [--runs N] [--selector CSS --show JS --hide JS] [--ready JS] [--mark CSS] [--pixel x,y,#rrggbb,tolerance] ' +
  '[--index FILE --base-index FILE] [--hz HZ] [--cycles N]';

function options(argv) {
  const names = ["mode", "tv", "host", "url", "runs", "selector", "show", "hide", "ready", "mark", "pixel", "index", "base-index", "hz", "cycles"];
  const {values: v} = parseArgs({args: argv, options: Object.fromEntries(names.map(k => [k, {type: "string"}]))});
  v.mode ??= "all";
  v.runs = Number(v.runs ?? 3);
  v.cycles = Number(v.cycles ?? 0);
  v.hz = Number(v.hz ?? 60);
  if (!["all", "calibration", "baseline", "loader"].includes(v.mode) ||
      !Number.isInteger(v.cycles) || v.cycles < 0 || v.cycles > 10 || !Number.isInteger(v.runs) || v.runs < 1 || v.runs > 20 || !(v.hz >= 24 && v.hz <= 240) ||
      (v.tv && (!Number.isInteger(+v.tv) || +v.tv < 1 || +v.tv > 65535 || v.url)) ||
      (v.host && (!v.tv || !/^[\w.-]+$/.test(v.host))) ||
      (v.mode === "loader" && !(v.selector && v.show && v.hide))) throw Error(usage);
  if (v.pixel) {
    const m = /^(\d+),(\d+),#([\da-f]{6})(?:,(\d+))?$/i.exec(v.pixel);
    if (!m || +m[4] > 255) throw Error(usage);
    v.pixel = {x: +m[1], y: +m[2], rgb: m[3].match(/../g).map(hex => parseInt(hex, 16)), tolerance: +(m[4] || 0)};
  }
  return v;
}

async function evaluate(client, expression) {
  const r = await client.send("Runtime.evaluate", {expression, returnByValue: true, awaitPromise: true});
  if (r.exceptionDetails) throw Error("Page probe failed during evaluation.");
  return r.result.value;
}
async function until(check, timeout = 5000, delay = 60) {
  const end = Date.now() + timeout;
  do {
    const value = await check();
    if (value) return value;
    await sleep(delay);
  } while (Date.now() < end);
  return null;
}

async function desktop(v, use) {
  const {chromium} = require("playwright");
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "openiptv-loader-"));
  let browser, server;
  try {
    browser = await chromium.launch();
    const page = await browser.newPage({viewport: {width: 1920, height: 1080}, deviceScaleFactor: 1});
    let url = v.url;
    if (!url && v.mode !== "calibration") {
      const {seed, fixtureServer, routeFixture} = require("./startup.cjs");
      const stage = path.join(dir, "widget");
      execFileSync("python3", [path.join(tizen, "prepare.py"), stage, "--fixture-services"], {stdio: "ignore"});
      server = await fixtureServer();
      await routeFixture(page, server.origin);
      await seed(page, stage, true);
      url = pathToFileURL(path.join(stage, "index.html")).href;
    }
    const cdp = await page.context().newCDPSession(page);
    await cdp.send("Emulation.setCPUThrottlingRate", {rate: 6});
    const client = {send: (m, p) => cdp.send(m, p), on(m, fn) { cdp.on(m, fn); return () => cdp.off(m, fn); }};
    return await use(client, url);
  } finally {
    try { if (browser) await browser.close(); }
    finally { if (server) await server.close(); fs.rmSync(dir, {recursive: true, force: true}); }
  }
}

async function navigate(client, url, source) {
  const old = await evaluate(client, "performance.timeOrigin");
  const installed = await client.send("Page.addScriptToEvaluateOnNewDocument", {source});
  try {
    if (url) {
      const nav = await client.send("Page.navigate", {url});
      if (nav.errorText) throw Error("CDP navigation failed.");
    } else await client.send("Page.reload", {ignoreCache: false});
    const ready = await until(() => evaluate(client,
      'performance.timeOrigin !== ' + old + ' && !!window.__loaderLab && document.readyState !== "loading"'
    ).catch(() => false), 30000);
    if (!ready) throw Error("New document did not start the measurement probe.");
  } finally { await client.send("Page.removeScriptToEvaluateOnNewDocument", installed); }
}

const picker = '#account:not([hidden]) .account-viewers button[aria-pressed="true"]';
async function primeHome(client) {
  // pagehide checkpoints the current route. Establish Home once, outside
  // every measured navigation, if the previous TV session left another route.
  let picked = false, opened = false;
  return until(async () => {
    const state = await evaluate(client, `(() => {
      if (document.querySelector("#library-root.lib-mode-home:not([hidden]) .lib-track .lib-card")) return "home";
      if (document.querySelector(${quote(picker)})) return "picker";
      if (document.querySelector("#library-root:not([hidden])") && document.querySelector("#navigation:not([hidden])")) return "library";
      if (document.querySelector("#settings:not([hidden]) :is(#address, #welcome-phone)")) return "setup";
      return null;
    })()`);
    if (state === "home" || state === "setup") return state;
    if (state === "picker" && !picked) {
      picked = true;
      await evaluate(client, 'document.querySelector(' + quote(picker) + ')?.click()');
    }
    if (state === "library" && !opened) {
      opened = true;
      await evaluate(client, 'document.querySelector(\'#navigation [data-route="home"]\')?.click()');
    }
    return false;
  }, 15000, 120);
}
// Observe only the splash class and its mounting point. Polling rAF through
// Home would add work during the very fade and idle period being measured.
function watchSplash() {
  document.addEventListener("DOMContentLoaded", () => {
    const lab = window.__loaderLab;
    let host, visible = false;
    const observer = new MutationObserver(sample);
    function sample() {
      const next = document.getElementById("brand-loader");
      if (next && next !== host) observer.observe(next, {attributes: true, attributeFilter: ["class"]});
      host = next;
      const showing = !!host && !host.classList.contains("bl-off");
      if (showing) lab.splashSeen = true;
      if (visible && !showing) lab.splashGone = performance.now();
      visible = showing;
      lab.splashVisible = showing;
    }
    observer.observe(document.body, {childList: true});
    sample();
    lab.stopSplash = () => observer.disconnect();
  }, {once: true});
}

async function baseline(client, url, runs) {
  const samples = [];
  for (let i = 0; i < runs; i++) {
    const init = '(' + installObserver + ')(null,false);(' + observeStartup + ')();(' + watchSplash + ')()';
    try {
      await navigate(client, i === 0 ? url : null, init);
      const state = await until(async () => evaluate(client, `(() => {
        const s = window.__tvStartupLab;
        if (s.cardPaintMs !== null && s.homeActionFocusMs !== null) return "home";
        if (s.setupFocusMs !== null) return "setup";
        if (s.pickerPaintMs !== null && s.selectionMs === null) {
          const saved = document.querySelector(${quote(picker)});
          if (!saved) return "picker without saved selection";
          saved.click();
        }
        return false;
      })()`), 30000);
      if (state === "home") await until(() => evaluate(client, "!__loaderLab.splashVisible"), 1200);
      // Let the observer deliver the task containing the final focus/paint hook.
      await sleep(100);
      samples.push(await evaluate(client, `(() => {
        const s = window.__tvStartupLab, home = ${quote(state)} === "home" ? Math.max(s.homeActionFocusMs,s.cardPaintMs) : null;
        const cutoff = home ?? s.setupFocusMs ?? s.pickerPaintMs ?? performance.now();
        const tasks = window.__loaderLab.readLong()?.filter(e => e.start < cutoff);
        const paint = name => performance.getEntriesByName(name,"paint")[0]?.startTime ?? null;
        return {state:${quote(state || "timeout")}, firstPaintMs:paint("first-paint"), fcpMs:paint("first-contentful-paint"),
          splashSeen:!!__loaderLab.splashSeen, splashInDom:!!document.getElementById("brand-loader"),
          homeFocusToSplashGoneMs: home !== null && !__loaderLab.splashVisible && __loaderLab.splashGone != null ?
            Math.round(Math.max(0, __loaderLab.splashGone - s.homeActionFocusMs)) : null,
          pickerMs:s.pickerPaintMs, selectionMs:s.selectionMs, homeFocusMs:s.homeActionFocusMs,
          homeFocusKind:s.homeActionKind, homeTitleFocusMs:s.cardFocusMs,
          homePaintOpportunityMs:s.cardPaintMs, homeReadyMs:home,
          selectionToHomeMs:home !== null && s.selectionMs !== null ? home - s.selectionMs : null,
          longTasks:tasks ? {count:tasks.length, maxMs:Math.max(0,...tasks.map(e=>e.duration)),
            totalMs:tasks.reduce((sum,e)=>sum+e.duration,0)} : null};
      })()`));
    } finally {
      await evaluate(client, "window.__tvStartupStop?.(); window.__loaderLab?.stopSplash?.(); window.__loaderLab?.stop()").catch(() => {});
    }
    if (samples.at(-1).state !== "home") break;
  }
  return samples;
}

function inlineBytes(index, base) {
  if (base == null || index == null) return null;
  const size = html => ({raw: Buffer.byteLength(html), gzip: gzipSync(html, {level: 9}).length});
  const before = size(base), after = size(index);
  return {base: before, index: after, rawDelta: after.raw - before.raw, gzipDelta: after.gzip - before.gzip};
}

function pixelMatches(data, meta, witness) {
  const {PNG} = require("playwright-core/lib/utilsBundle");
  const img = PNG.sync.read(Buffer.from(data, "base64"));
  const x = Math.floor(witness.x * img.width / meta.deviceWidth), y = Math.floor(witness.y * img.height / meta.deviceHeight);
  if (x < 0 || y < 0 || x >= img.width || y >= img.height) return false;
  const i = 4 * (y * img.width + x);
  return witness.rgb.every((v, channel) => Math.abs(img.data[i + channel] - v) <= witness.tolerance);
}

async function screencast(client, inspect) {
  const frames = [];
  let invalid = false;
  const off = client.on("Page.screencastFrame", e => {
    client.send("Page.screencastFrameAck", {sessionId: e.sessionId}).catch(() => {});
    if (!Number.isFinite(e.metadata.timestamp)) return;
    try { frames.push({t: e.metadata.timestamp * 1000, match: inspect(e)}); } catch { invalid = true; }
  });
  try {
    await client.send("Page.startScreencast", {format: "png", maxWidth: 480, maxHeight: 270, everyNthFrame: 1});
  } catch { off(); return null; }
  return {frames, valid: () => !invalid, async close() {
    try { await client.send("Page.stopScreencast"); } finally { off(); }
  }};
}

function firstWitness(frames, origin) {
  const before = frames.filter(f => f.t < origin).at(-1);
  let clear = before?.match === false;
  const sample = frames.filter(f => f.t >= origin);
  for (const [i, f] of sample.entries()) {
    if (!f.match) clear = true;
    // Refuse to attribute a stale, same-colour image to this navigation.
    if (clear && f.match) return {ms: round(f.t - origin), capturedFrame: i + 1};
  }
  return null;
}

async function firstPaint(client, url, cfg) {
  const cast = cfg.pixel ? await screencast(client, e => pixelMatches(e.data, e.metadata, cfg.pixel)) : null;
  try {
    if (cast) await until(() => cast.frames.length, 400, 20);
    await navigate(client, url, '(' + installObserver + ')(' + quote(cfg.selector) + ',true,' + quote(cfg.mark || cfg.selector) + ')');
    const origin = await evaluate(client, "performance.timeOrigin");
    // Element Timing and the optional PNG pixel are independent witnesses.
    await until(async () => (cast && firstWitness(cast.frames, origin)) ||
      await evaluate(client, "window.__loaderLab.markPaint !== null"), 1500, 40);
    const entry = await evaluate(client, `({elementRenderMs: window.__loaderLab.markPaint,
      firstPaintMs:performance.getEntriesByName("first-paint","paint")[0]?.startTime ?? null,
      fcpMs:performance.getEntriesByName("first-contentful-paint","paint")[0]?.startTime ?? null})`);
    const pixel = cast?.valid() ? firstWitness(cast.frames, origin) : null;
    return {...entry, pixel, firstMarkMs: entry.elementRenderMs ?? pixel?.ms ?? null,
      source: entry.elementRenderMs != null ? "Element Timing renderTime" : pixel ? "first matching screencast frame" : null};
  } finally { if (cast) await cast.close(); }
}

async function backendIds(client, selector) {
  const {root} = await client.send("DOM.getDocument");
  const {nodeId} = await client.send("DOM.querySelector", {nodeId: root.nodeId, selector});
  if (!nodeId) return new Set();
  const {node} = await client.send("DOM.describeNode", {nodeId, depth: -1, pierce: true});
  const ids = new Set();
  function collect(n) {
    ids.add(n.backendNodeId);
    for (const child of [...n.children || [], ...n.pseudoElements || [], ...n.shadowRoots || []]) collect(child);
  }
  collect(node);
  return ids;
}

async function layerSnapshot(client, layers, own) {
  if (!layers) return null;
  const rows = await Promise.all(layers.map(async l => {
    const owned = own.has(l.backendNodeId);
    const result = owned ? await client.send("LayerTree.compositingReasons", {layerId: l.layerId}).catch(() => null) : null;
    return {id: l.layerId, backendNodeId: l.backendNodeId ?? null, owned, draws: l.drawsContent,
      width: l.width, height: l.height, rgbaBytes: l.drawsContent ? Math.ceil(l.width) * Math.ceil(l.height) * 4 : 0,
      ...(owned ? {reasons: result?.compositingReasonIds ?? null} : {})};
  }));
  return {count: rows.length, ownedCount: rows.filter(l => l.owned).length,
    ownedDrawing: rows.filter(l => l.owned && l.draws).length,
    rgbaBytes: rows.reduce((n, l) => n + l.rgbaBytes, 0), ownedBytes: rows.reduce((n, l) => n + (l.owned ? l.rgbaBytes : 0), 0), rows};
}

async function runningAnimations(client, selector, started, nodes) {
  const list = await evaluate(client, `(document.querySelector(${quote(selector)})?.getAnimations({subtree:true}) || [])
    .filter(a => a.pending || a.playState === "running").map(a => ({
      name:a.animationName ?? a.transitionProperty ?? a.id,
      properties:[...new Set(a.effect.getKeyframes().flatMap(f=>Object.keys(f)))]
    }))`);
  // Resolve target-scoped animation objects to handle repeated names and WAAPI
  // animations with no CSS name. Only keyframe property names leave the page.
  for (const a of started.filter(a => nodes.has(a.source?.backendNodeId))) {
    const resolved = await client.send("Animation.resolveAnimation", {animationId: a.id}).catch(() => null);
    if (!resolved?.remoteObject.objectId) continue;
    const objectId = resolved.remoteObject.objectId;
    try {
      const r = await client.send("Runtime.callFunctionOn", {objectId, returnByValue: true,
        functionDeclaration: 'function(sel){return (document.querySelector(sel)?.getAnimations({subtree:true}) || [])' +
          '.filter(a=>a.pending || a.playState==="running").indexOf(this)}', arguments: [{value: selector}]});
      if (list[r.result.value]) list[r.result.value].id = a.id;
    } finally { await client.send("Runtime.releaseObject", {objectId}); }
  }
  return list;
}

function transitionReport(r) {
  return {apiSyncMs: round(r.sync), nextFrameMs: round(r.firstFrame), stateChangeMs: r.changed == null ? null : round(r.changed),
    completed: r.finished && r.changed != null, sampleMs: round(r.elapsed), frames: r.gaps.length,
    p95FrameMs: round(percentile(r.gaps, 0.95)), maxFrameMs: round(Math.max(...r.gaps)),
    longTasks: r.tasks && {count: r.tasks.length, maxMs: Math.max(0, ...r.tasks)}};
}

const traceEvents = new Set(["SetLayerTreeId", "DrawFrame", "BeginFrame", "PipelineReporter", "Animation",
  "Paint", "RasterTask", "Layout", "Layerize", "UpdateLayerTree", "RecalculateStyles", "RecalculateStyle",
  "UpdateLayoutTree", "EvaluateScript", "FunctionCall", "Commit", "BeginMainThreadFrame", "RunTask", "TimerInstall", "TimerFire", "RequestAnimationFrame", "FireAnimationFrame"]);
async function trace(client, action) {
  const events = [];
  let complete, dataLoss, recording = false;
  const off = client.on("Tracing.dataCollected", e => {
    for (const v of e.value) if (traceEvents.has(v.name) || v.name.startsWith(prefix)) events.push(v);
  });
  const stopped = client.on("Tracing.tracingComplete", e => { complete = true; dataLoss = e.dataLossOccurred ?? null; });
  try {
    await client.send("Tracing.start", {transferMode: "ReportEvents", traceConfig: {recordMode: "recordUntilFull",
      traceBufferSizeInKb: 32768, includedCategories: ["devtools.timeline", "blink.user_timing", "benchmark",
        "disabled-by-default-devtools.timeline", "disabled-by-default-devtools.timeline.frame"]}});
    recording = true;
    const value = await action();
    await client.send("Tracing.end");
    recording = false;
    if (!await until(() => complete, 30000)) throw Error("Renderer trace did not finish.");
    return {events, dataLoss, value};
  } finally {
    if (recording) await client.send("Tracing.end").catch(() => {});
    off(); stopped();
  }
}

// No rAF sampler, forced style read or wire round-trip inside the action.
async function measureCycles(client, cfg, tree) {
  const samples = [];
  const mark = name => 'performance.mark(' + quote(prefix + name) + ')';
  for (let i = 0; i < cfg.cycles; i++) {
    const capture = await trace(client, async () => {
      await evaluate(client, mark("enter") + "; " + cfg.show);
      await sleep(1800);
      await evaluate(client, mark("loop"));
      await sleep(800);
      await evaluate(client, mark("exit") + "; " + cfg.hide);
      await sleep(650);
      await evaluate(client, mark("end"));
    });
    samples.push({...cycleWindows(capture.events, tree), dataLoss: capture.dataLoss});
  }
  return samples;
}

const block = `performance.mark("${prefix}block-start");
  const t = performance.now(); while (performance.now()-t < 2400) {}
  performance.mark("${prefix}block-end");`;
function call(source) { return '() => (' + source + ')'; }
function shown(cfg) { return '(' + visible + ')(' + quote(cfg.selector) + ')'; }

async function cadenceFallback(client, cfg) {
  await evaluate(client, cfg.show);
  await sleep(600);
  const cast = await screencast(client, e => require("node:crypto").createHash("sha256").update(e.data).digest("hex"));
  try {
    if (!cast) return null;
    const bounds = await evaluate(client, `(() => { ${block}
      return ["block-start","block-end"].map(k => performance.timeOrigin +
        performance.getEntriesByName("${prefix}"+k).at(-1).startTime) })()`);
    await sleep(150);
    if (!cast.valid()) return null;
    const sample = cast.frames.filter(f => f.t >= bounds[0] && f.t < bounds[1]);
    return {...cadence(cast.frames.map(f => f.t * 1000), bounds[0] * 1000, bounds[1] * 1000, 1e6 / cfg.hz),
      distinctImages: new Set(sample.map(f => f.match)).size};
  } finally {
    try { if (cast) await cast.close(); } finally { await evaluate(client, cfg.hide); }
  }
}

async function profile(client, cfg, paint) {
  let layers = null;
  const started = [], offLayers = client.on("LayerTree.layerTreeDidChange", e => { layers = e.layers ?? null; });
  const offAnimations = client.on("Animation.animationStarted", e => started.push(e.animation));
  const mark = name => 'performance.mark(' + quote(prefix + name) + ')';
  const action = (api, wanted) => evaluate(client, '(' + transition + ')(' + call(api) + ',() => ' + shown(cfg) + ',' + wanted + ',650)');
  const settled = wanted => until(() => evaluate(client, shown(cfg) + ' === ' + wanted), 5000);
  let threadMetrics = false;
  async function taskTicks() {
    if (!threadMetrics) return null;
    const {metrics} = await client.send("Performance.getMetrics");
    return metrics.find(m => m.name === "TaskDuration")?.value ?? null;
  }
  async function idleSample(label) {
    const before = await taskTicks();
    const first = await evaluate(client, `(() => {const h = __loaderLab.handles(); ${mark(label + "-start")}; return h})()`);
    await sleep(1500);
    const last = await evaluate(client, `(() => {${mark(label + "-end")}; return __loaderLab.handles()})()`);
    const after = await taskTicks();
    return {first, last, taskCpuMs: before != null && after != null && after >= before ? round((after - before) * 1000) : null};
  }
  try {
    await client.send("DOM.enable");
    await client.send("LayerTree.enable");
    await client.send("Animation.enable");
    threadMetrics = await client.send("Performance.enable", {timeDomain: "threadTicks"}).then(() => true, () => false);
    const {frameTree} = await client.send("Page.getFrameTree");
    const own = await backendIds(client, cfg.selector);
    await evaluate(client, cfg.hide);
    if (!await settled(false)) throw Error("Target stayed visible after hide().");
    await sleep(500);
    const before = await layerSnapshot(client, layers, own);
    const beforeHandles = await evaluate(client, "window.__loaderLab.handles()");
    started.length = 0;
    const capture = await trace(client, async () => {
      const control = await idleSample("control");
      // Mark the first opportunity to draw the visible target. A delayed show()
      // only polls until the target is visible, then stops scheduling JS.
      const ok = await evaluate(client, `(async () => {
        ${mark("show")}; const activated = (${call(cfg.show)})(); const begin = performance.now();
        while (!${shown(cfg)} && performance.now()-begin < 5000) await new Promise(requestAnimationFrame);
        if (!${shown(cfg)}) return false;
        ${mark("visible")}; await activated; return true;
      })()`);
      if (!ok) throw Error("Target did not appear after show().");
      await sleep(1800);
      await evaluate(client, `(() => {${block}})()`);
      for (const id of await backendIds(client, cfg.selector)) own.add(id);
      const visibleHandles = await evaluate(client, "window.__loaderLab.handles()");
      const active = await runningAnimations(client, cfg.selector, started, own);
      const visibleLayers = await layerSnapshot(client, layers, own);
      await evaluate(client, cfg.hide);
      if (!await settled(false)) throw Error("Target stayed visible after hide().");
      await sleep(650);
      const after = await layerSnapshot(client, layers, own);
      const idle = await idleSample("idle");
      return {active, visibleLayers, visibleHandles, after, control, idle};
    });
    const {active, visibleLayers: during, visibleHandles, after, control, idle} = capture.value;
    const {first: idleStart, last: idleEnd} = idle;
    const metrics = summarize(capture.events, {active, started, tree: frameTree.frame.id, nominalHz: cfg.hz, dataLoss: capture.dataLoss});
    metrics.preShowIdle.taskCpuIncludingProbesMs = control.taskCpuMs;
    metrics.idle.taskCpuIncludingProbesMs = idle.taskCpuMs;
    // The trace success flag covers the entire animation. Per-property layer
    // reasons provide an independent positive signal on older inspectors.
    for (const animation of metrics.animations) {
      animation.layerProperties = animation.properties.filter(p => during?.rows.some(l => l.backendNodeId === animation.backendNodeId &&
        l.reasons?.includes("Active" + p[0].toUpperCase() + p.slice(1) + "Animation")));
    }
    if (!metrics.frameSource) metrics.blocked.screencast = await cadenceFallback(client, cfg);
    const show = transitionReport(await action(cfg.show, true));
    const hide = transitionReport(await action(cfg.hide, false));
    const cycles = cfg.cycles ? await measureCycles(client, cfg, frameTree.frame.id) : undefined;
    const bytes = cfg.bytes;
    const budgets = {
      afterFirstDrawZero: metrics.afterFirstDraw ? metrics.afterFirstDraw.framesWithWork === 0 : null,
      allAnimationsComposited: !metrics.animations.length ? null : metrics.animations.some(a => a.compositor === false) ? false :
        metrics.animations.every(a => a.compositor === true ||
          (a.properties.length > 0 && a.layerProperties.length === a.properties.length)) ? true : null,
      blockedZeroMissed: metrics.frameSource ? metrics.blocked.estimatedMissed === 0 &&
        !metrics.blocked.pipelineDropped && !metrics.blocked.pipelinePartial : null,
      visibleLayerBudget: before && during ? during.ownedCount <= 3 && during.count - before.count <= 3 : null,
      hiddenLayerBudget: before && after ? after.ownedCount === 0 && after.count === before.count && after.rgbaBytes === before.rgbaBytes : null,
      hiddenNoSchedules: [idleStart, idleEnd].every(s => !s.timeouts && !s.intervals && !s.raf && !s.documentAnimations) &&
        !metrics.idle.timerInstalls && !metrics.idle.timerFires && !metrics.idle.rafRequests && !metrics.idle.rafFires ?
        (idleEnd.opaqueTimers ? null : true) : false,
      transitionsNoLongTasks: show.longTasks && hide.longTasks ? show.longTasks.count === 0 && hide.longTasks.count === 0 : null,
      transitionsWithinFrame: [show, hide].every(r => r.completed && r.p95FrameMs <= 1.25 * metrics.refreshIntervalMs),
      inlineGzipAtMost3KiB: bytes ? bytes.gzipDelta <= 3072 : null,
      markInFirstPaint: paint.elementRenderMs != null && paint.firstPaintMs != null ?
        Math.abs(paint.elementRenderMs - paint.firstPaintMs) <= 4 : null,
      markInFirstCapturedFrame: paint.pixel ? paint.pixel.capturedFrame === 1 : null
    };
    if (metrics.dataLoss === true) {
      // An incomplete trace cannot establish the absence of work or drops.
      for (const key of ["afterFirstDrawZero", "allAnimationsComposited", "blockedZeroMissed", "hiddenNoSchedules"]) budgets[key] = null;
    }
    return {firstPaint: paint, inlineBytes: bytes, cycles, ...metrics, layers: {before, visible: during, after},
      handles: {before: beforeHandles, visible: visibleHandles, idleStart, idleEnd}, transitions: {show, hide}, budgets};
  } finally {
    offLayers(); offAnimations();
    if (threadMetrics) await client.send("Performance.disable").catch(() => {});
    await client.send("Animation.disable").catch(() => {});
    await client.send("LayerTree.disable").catch(() => {});
    await client.send("DOM.disable").catch(() => {});
  }
}

async function restoreWidget(client, original, home) {
  const old = await evaluate(client, "performance.timeOrigin");
  if (await evaluate(client, "location.href") === original) await client.send("Page.reload", {ignoreCache: false});
  else if ((await client.send("Page.navigate", {url: original})).errorText) throw Error("Could not verify the restored widget screen.");
  const result = await until(() => evaluate(client, `(() => {
    if (performance.timeOrigin === ${old} || window.__loaderLab || !document.querySelector("#library-root")) return false;
    if (!${home}) return document.readyState === "complete";
    if (document.querySelector("#library-root.lib-mode-home:not([hidden]) .lib-track .lib-card")) return true;
    document.querySelector(${quote(picker)})?.click();
    return false;
  })()`).catch(() => false), 30000, 150);
  if (!result) throw Error("Could not verify the restored widget screen.");
}

async function run(client, url, v) {
  await client.send("Page.enable");
  const original = v.tv ? await evaluate(client, "location.href") : null;
  const version = await client.send("Browser.getVersion").catch(() => null);
  const report = {target: v.tv ? "TV" : "desktop", mode: v.mode, cpuThrottle: v.tv ? 1 : 6,
    engine: version?.product?.match(/(?:Headless)?(?:Chrome|Chromium)\/[\d.]+/)?.[0] ?? await evaluate(client, 'navigator.userAgent.match(/(?:Headless)?Chrome\\/[\\d.]+/)?.[0] ?? null'),
    widgetVersion: v.tv ? await evaluate(client, 'document.querySelector(\'meta[name="openiptv-version"]\')?.content ?? null') : null};
  let home = v.tv && await evaluate(client, '!!document.querySelector("#library-root.lib-mode-home:not([hidden]) .lib-card")');
  let restore = false;
  try {
    if (v.mode === "all" || v.mode === "baseline") {
      if (v.tv) report.precondition = await primeHome(client);
      report.baseline = await baseline(client, url, v.runs);
      home ||= report.baseline.at(-1)?.state === "home";
    }
    if (v.mode !== "baseline") {
      const control = v.mode !== "loader";
      const index = v.index || (!v.url && path.join(tizen, "app", "index.html"));
      const bytes = control ? inlineBytes(calibration, blank) : v["base-index"] && index ?
        inlineBytes(fs.readFileSync(index), fs.readFileSync(v["base-index"])) : null;
      const cfg = control ? {...v, selector: "#probe", show: 'document.querySelector("#probe").hidden=false',
        hide: 'document.querySelector("#probe").hidden=true', pixel: {x: 84, y: 64, rgb: [255, 255, 255], tolerance: 53}, bytes} : {...v, bytes};
      const measure = async target => {
        if (control) return profile(client, cfg, await firstPaint(client, target, cfg));
        const paints = [];
        const ready = v.ready || 'performance.getEntriesByType("navigation")[0]?.domContentLoadedEventEnd > 0';
        for (let i = 0; i < v.runs; i++) {
          // A previously visible copy of the same mark is not a navigation witness.
          if (!v.url && !v.ready && (i || v.tv)) {
            await primeHome(client);
            if (!await until(() => evaluate(client, "!" + shown(cfg)), 6000))
              throw Error("The previous mark stayed visible before the timed navigation.");
          }
          const capture = await trace(client, async () => {
            const paint = await firstPaint(client, target, cfg);
            if (!await until(() => evaluate(client, "Boolean(" + ready + ")"), 30000)) throw Error("Loader readiness timed out.");
            if (!v.url && !v.ready) await until(() => evaluate(client, "!!window.TVBrandLoader"), 5000);
            return paint;
          });
          const paint = capture.value;
          paints.push({...paint, ...scriptOrder(capture.events, paint.firstPaintMs, paint.firstMarkMs), traceDataLoss:capture.dataLoss});
        }
        if (!v.url && !v.ready) report.profileBackground = await primeHome(client);
        const result = await profile(client, cfg, paints.at(-1));
        return {...result, firstPaintSamples:paints};
      };
      restore = !!v.tv;
      report[control ? "calibration" : "loader"] = control ?
        await measure("data:text/html;charset=utf-8," + encodeURIComponent(calibration)) : await measure(url);
    }
    return report;
  } finally {
    if (restore) await restoreWidget(client, original, !!home);
  }
}

if (require.main === module) (async () => {
  if (process.argv.includes("--help")) { console.log(usage); return; }
  const v = options(process.argv.slice(2));
  let report;
  if (v.tv) {
    const client = await widgetSocket(+v.tv, 30000, v.host);
    try { report = await run(client, null, v); } finally { client.close(); }
  } else report = await desktop(v, (client, url) => run(client, url, v));
  console.log(JSON.stringify(report, null, 2));
  if (report.baseline?.some(s => s.state !== "home")) process.exitCode = 2;
})().catch(error => {
  // Never echo arbitrary page errors, private URLs, HTML, titles or screenshots.
  const message = String(error.message).split("\n")[0];
  console.error(message === usage || /^(Missing measurement|Loader API readiness|New document|CDP navigation|Target (?:stayed|did)|Renderer trace|Page probe|Could not (?:verify|read the local|open the Inspector)|Expected one local|The Inspector rejected|Inspector (?:timed out|disconnected))/.test(message) ?
    message : "Loader benchmark failed (" + (error.code || error.name) + ").");
  process.exitCode = 1;
});
module.exports = {options, inlineBytes, firstWitness, pixelMatches, run};
