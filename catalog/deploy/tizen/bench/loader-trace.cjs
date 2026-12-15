// Trace timestamps and thread ticks are microseconds. Scope samples to the renderer
// that emitted our marks. A TV session may also record the browser and other pages.
const prefix = "openiptv-loader-";
const round = n => Math.round(n * 100) / 100;
const ms = us => round(us / 1000);
function percentile(values, fraction) {
  if (!values.length) return null;
  const sorted = values.slice().sort((a, b) => a - b);
  return sorted[Math.max(0, Math.ceil(sorted.length * fraction) - 1)];
}

const workNames = {
  Paint: "paint", RasterTask: "raster", Layout: "layout",
  UpdateLayerTree: "layerTree", Layerize: "layerTree",
  RecalculateStyles: "style", RecalculateStyle: "style", UpdateLayoutTree: "style"
};
const emptyWork = () => ({paint: 0, raster: 0, layout: 0, layerTree: 0, style: 0});

function frameWork(events, draws, start, end) {
  const frames = draws.filter(t => t >= start && t < end);
  if (frames.length < 2) return null;
  // A frame's work precedes its draw. Skip only the first draw, and stop at
  // the last complete interval. Worker raster jobs use the same process clock.
  const bins = frames.slice(1).map(() => emptyWork());
  let index = 0;
  for (const e of events) {
    if (e.ts <= frames[0] || e.ts > frames.at(-1)) continue;
    const key = workNames[e.name];
    if (!key || !["X", "B", "I", "i"].includes(e.ph)) continue;
    while (e.ts > frames[index + 1]) index++;
    bins[index][key]++;
  }
  const counts = emptyWork(), perFrame = {}, peakPerFrame = {};
  for (const key of Object.keys(counts)) {
    counts[key] = bins.reduce((n, b) => n + b[key], 0);
    perFrame[key] = round(counts[key] / bins.length);
    peakPerFrame[key] = Math.max(...bins.map(b => b[key]));
  }
  const workFrames = bins.flatMap((b, i) => Object.values(b).some(Boolean) ? [{draw: i + 2, ...b}] : []);
  return {frames: bins.length, counts, perFrame, peakPerFrame, framesWithWork: workFrames.length, workFrames};
}

function cadence(timestamps, start, end, periodUs, slots) {
  const frames = timestamps.filter(t => t >= start && t < end);
  const edges = [start, ...frames, end];
  const gaps = edges.slice(1).map((t, i) => t - edges[i]);
  const intervals = gaps.slice(1, -1);
  const expected = slots ?? Math.round((end - start) / periodUs);
  // Include the two edges: a stalled animation can produce zero or one draw.
  return {durationMs: ms(end - start), frames: frames.length, expected,
    expectedSource: slots == null ? "duration / refresh interval" : "PipelineReporter sequence span",
    estimatedMissed: Math.max(0, expected - frames.length),
    medianIntervalMs: intervals.length ? ms(percentile(intervals, 0.5)) : null,
    p95IntervalMs: intervals.length ? ms(percentile(intervals, 0.95)) : null,
    worstGapMs: ms(Math.max(...gaps))};
}

function animationEvidence(events, active, started) {
  const metadata = new Set(["offset", "computedOffset", "easing", "composite"]);
  return active.map(a => {
    // Animation domain and the trace share Blink's animation ID. In M120
    // the async trace key may be 'id' instead of 'id2.local'.
    const live = started.find(s => s.id === a.id);
    const begin = live && events.find(e => e.name === "Animation" && e.args?.data?.id === live.id && e.ph === "b");
    const key = e => e.id2?.local ?? e.id2?.global ?? e.id;
    const status = begin && key(begin) != null ? events.filter(e => e.name === "Animation" &&
      key(e) === key(begin) && e.ts >= begin.ts && Number.isInteger(e.args?.data?.compositeFailed)).at(-1) : null;
    const properties = a.properties.filter(p => !metadata.has(p));
    return {properties, type: live?.type ?? null, backendNodeId: live?.source?.backendNodeId ?? null,
      compositeFailed: status?.args.data.compositeFailed ?? null,
      compositor: status ? status.args.data.compositeFailed === 0 : null};
  });
}

function idleWindow(renderer, first, last) {
  const thread = renderer.filter(e => e.tid === first.tid);
  const inside = thread.filter(e => e.ts > first.ts && e.ts + (e.dur || 0) < last.ts);
  const tasks = inside.filter(e => e.name === "RunTask" && e.ph === "X");
  const taskCoverage = thread.some(e => e.name === "RunTask" && e.ph === "X");
  const tickCoverage = thread.some(e => e.name === "RunTask" && Number.isFinite(e.tdur));
  const callbacks = name => inside.filter(e => e.name === name && ["I", "i", "B", "X"].includes(e.ph)).length;
  return {durationMs: ms(last.ts - first.ts),
    mainThreadCpuMs: first.tid === last.tid && Number.isFinite(first.tts) && Number.isFinite(last.tts) ?
      ms(last.tts - first.tts) : null,
    // Exclude the Inspector tasks containing either mark. Trace compression
    // omits zero thread duration on short tasks.
    dispatchedTaskCpuMs: taskCoverage && tickCoverage ? ms(tasks.reduce((n, e) => n + (e.tdur || 0), 0)) : null,
    mainTaskDispatches: taskCoverage ? tasks.length : null,
    timerInstalls: callbacks("TimerInstall"), timerFires: callbacks("TimerFire"),
    rafRequests: callbacks("RequestAnimationFrame"), rafFires: callbacks("FireAnimationFrame")};
}

function summarize(events, {active, started, tree, nominalHz, dataLoss}) {
  const marks = {};
  for (const e of events) if (e.name.startsWith(prefix) && e.cat?.includes("blink.user_timing")) {
    marks[e.name.slice(prefix.length)] = e;
  }
  const required = ["control-start", "control-end", "show", "visible", "block-start", "block-end", "idle-start", "idle-end"];
  if (!required.every(k => marks[k]) || required.some(k => marks[k].pid !== marks.show.pid)) {
    throw Error("Missing measurement marks in renderer trace.");
  }
  const renderer = events.filter(e => e.pid === marks.show.pid).sort((a, b) => a.ts - b.ts);
  const treeEvent = renderer.find(e => e.name === "SetLayerTreeId" && e.args?.data?.frame === tree);
  const drawEvents = renderer.filter(e => e.name === "DrawFrame" && ["I", "i", "X", "B"].includes(e.ph));
  const reporter = e => e.args?.frame_reporter ?? e.args?.chrome_frame_reporter;
  const ids = new Set(drawEvents.map(e => e.args?.layerTreeId).filter(x => x != null));
  for (const e of renderer) if (e.name === "PipelineReporter" && reporter(e)?.layer_tree_host_id != null) {
    ids.add(reporter(e).layer_tree_host_id);
  }
  const treeId = treeEvent?.args.data.layerTreeId ?? (ids.size === 1 ? [...ids][0] : null);
  const sameTree = id => treeId != null ? id === treeId : ids.size === 0;
  const uniqueDraws = new Map();
  for (const e of drawEvents.filter(e => sameTree(e.args?.layerTreeId))) {
    const id = e.args?.frameSeqId || e.ts;
    if (!uniqueDraws.has(id)) uniqueDraws.set(id, e.ts);
  }
  const drawTimes = [...uniqueDraws.values()];
  const reports = new Map();
  const rank = state => state === "STATE_PRESENTED_ALL" ? 3 : /^STATE_PRESENTED_PARTIAL/.test(state) ? 2 :
    state === "STATE_DROPPED" ? 1 : 0;
  for (const e of renderer) {
    const r = reporter(e);
    if (e.name !== "PipelineReporter" || !Number.isSafeInteger(r?.frame_sequence) || !sameTree(r.layer_tree_host_id)) continue;
    const key = r.frame_source + "/" + r.frame_sequence;
    // A partial and complete reporter can refer to the same vsync.
    if (!reports.has(key) || rank(r.state) > rank(reports.get(key).state)) reports.set(key, {...r, ts: e.ts});
  }
  const pipeline = [...reports.values()].sort((a, b) => a.ts - b.ts);
  const presented = pipeline.filter(r => /^STATE_PRESENTED/.test(r.state));
  const frames = drawTimes.length ? drawTimes : presented.map(r => r.ts);
  const source = drawTimes.length ? "DrawFrame" : presented.length ? "PipelineReporter (begin vsync)" : null;
  const start = marks["block-start"].ts, end = marks["block-end"].ts;
  const status = pipeline.filter(r => r.ts >= start && r.ts < end);
  const begins = renderer.filter(e => e.name === "BeginFrame" && sameTree(e.args?.layerTreeId) &&
    e.ts >= marks.visible.ts && e.ts < start);
  const periods = begins.slice(1).map((e, i) => e.ts - begins[i].ts).filter(n => n > 1000);
  const period = periods.length >= 10 ? percentile(periods, 0.5) : 1e6 / nominalHz;
  // A contiguous vsync source spanning both boundaries yields slot numbers
  // directly. Small timing jitter in a rounded 2.4 s estimate can invent a drop.
  const first = status[0], last = status.at(-1);
  const covered = status.length >= 2 && first.ts - start <= period * 1.25 && end - last.ts <= period * 1.25 &&
    status.every((r, i) => r.frame_source === first.frame_source && (!i || r.frame_sequence > status[i - 1].frame_sequence));
  const slots = covered ? last.frame_sequence - first.frame_sequence + 1 : null;
  return {
    dataLoss, frameSource: source, refreshIntervalMs: ms(period),
    refreshSource: periods.length >= 10 ? "visible BeginFrame median" : "configured Hz",
    afterFirstDraw: frameWork(renderer, frames, marks.visible.ts, start),
    // Also expose whether one-off promotion work gives way to a clean loop.
    after500ms: frameWork(renderer, frames, marks.visible.ts + 500000, start),
    animations: animationEvidence(renderer.filter(e => e.ts >= marks.show.ts && e.ts < end), active, started),
    blocked: {...(source ? cadence(frames, start, end, period, slots) : {durationMs: ms(end - start), frames: null}),
      pipelineFrames: status.length || null,
      pipelineDropped: status.length ? status.filter(r => r.state === "STATE_DROPPED").length : null,
      pipelinePartial: status.length ? status.filter(r => /^STATE_PRESENTED_PARTIAL/.test(r.state)).length : null,
      compositorAnimationFrames: status.some(r => typeof r.has_compositor_animation === "boolean") ?
        status.filter(r => r.has_compositor_animation).length : null},
    preShowIdle: idleWindow(renderer, marks["control-start"], marks["control-end"]),
    idle: idleWindow(renderer, marks["idle-start"], marks["idle-end"])
  };
}

function scriptOrder(events, paintMs, markMs) {
  const anchor = events.find(e => e.name === prefix + "document" && e.args?.data?.startTime != null);
  if (!anchor) return {firstWidgetScriptMs: null, paintBeforeWidgetScript: null, firstCodeMs: null};
  const code = events.filter(e => e.pid === anchor.pid && e.tid === anchor.tid && e.ts >= anchor.ts &&
    ["EvaluateScript", "FunctionCall"].includes(e.name) && /\/(?:index\.html|[\w.-]+\.js)(?:[?#].*)?$/.test(e.args?.data?.url || ""))
    .sort((a, b) => a.ts - b.ts);
  const origin = anchor.ts - anchor.args.data.startTime * 1000;
  const at = e => e ? ms(e.ts - origin) : null;
  const first = at(code.find(e => e.name === "EvaluateScript"));
  const file = at(code.find(e => e.name === "EvaluateScript" && /\.js(?:[?#].*)?$/.test(e.args.data.url)));
  const bundle = at(code.find(e => e.name === "EvaluateScript" && /\/startup-bundle\.js$/.test(e.args.data.url)));
  // Include native event attributes and avoid double counting nested JS spans.
  let covered = origin, work = 0;
  const mark = origin + markMs * 1000;
  for (const e of code) {
    if (markMs == null || e.ts >= mark) break;
    const end = Math.min(mark, e.ts + (e.dur || 0));
    work += Math.max(0, end - Math.max(covered, e.ts));
    covered = Math.max(covered, end);
  }
  return {firstWidgetScriptMs:first, firstPackageFileMs:file, firstBundleMs:bundle, firstCodeMs:at(code[0]),
    markBeforePackageFiles:markMs != null && file != null ? markMs < file : null,
    codeBeforeMarkMs:markMs == null ? null : ms(work),
    markBeforeWidgetScript:markMs != null && first != null ? markMs < first : null,
    markBeforeBundle:markMs != null && bundle != null ? markMs < bundle : null,
    paintBeforeWidgetScript:paintMs != null && first != null ? paintMs < first : null};
}

function cycleWindows(events, tree) {
  const marks = Object.fromEntries(events.filter(e => e.name.startsWith(prefix) && e.cat?.includes("blink.user_timing"))
    .map(e => [e.name.slice(prefix.length), e]));
  if (!["enter", "loop", "exit", "end"].every(k => marks[k])) throw Error("Missing measurement cycle marks.");
  const renderer = events.filter(e => e.pid === marks.enter.pid).sort((a, b) => a.ts - b.ts);
  const layerTree = renderer.find(e => e.name === "SetLayerTreeId" && e.args?.data?.frame === tree)?.args.data.layerTreeId;
  function window(from, to) {
    const start = marks[from].ts, end = marks[to].ts;
    const spans = renderer.filter(e => e.ts >= start && e.ts < end);
    const draws = spans.filter(e => e.name === "DrawFrame" && (layerTree == null || e.args?.layerTreeId === layerTree));
    const firstCommit = spans.find(e => e.name === "Commit" && e.ph === "X" && e.tid === marks.enter.tid);
    const committed = firstCommit && draws.find(e => e.ts >= firstCommit.ts + firstCommit.dur);
    const gaps = draws.slice(1).map((d, i) => ({fromMs: ms(draws[i].ts - start), ms: ms(d.ts - draws[i].ts)}));
    const longestGap = gaps.reduce((best, gap) => !best || gap.ms > best.ms ? gap : best, null);
    const stats = period => {
      const style = period.filter(e => e.name === "UpdateLayoutTree" && e.ph === "X");
      const raster = period.filter(e => e.name === "RasterTask" && e.ph === "X");
      const total = array => ms(array.reduce((n, e) => n + (e.dur || 0), 0));
      return {firstStyleElements: style[0]?.args?.elementCount ?? 0, firstStyleMs: ms(style[0]?.dur || 0),
        maxStyleElements: Math.max(0, ...style.map(e => e.args?.elementCount || 0)), styleElements: style.reduce((n, e) => n + (e.args?.elementCount || 0), 0), styleMs: total(style),
        paints: period.filter(e => e.name === "Paint" && e.ph === "X").length,
        rasterTasks: raster.length, rasterThreadMs: total(raster),
        layouts: period.filter(e => e.name === "Layout" && e.ph === "X").length,
        mainFrames: period.filter(e => e.name === "BeginMainThreadFrame").length};
    };
    return {firstDrawMs: draws.length ? ms(draws[0].ts - start) : null,
      firstCommittedDrawMs: committed ? ms(committed.ts - start) : null, draws: draws.length, longestGap,
      first120ms: stats(spans.filter(e => e.ts < start + 120000)), ...stats(spans)};
  }
  return {enter: window("enter", "loop"), loop: window("loop", "exit"), exit: window("exit", "end")};
}

module.exports = {prefix, round, percentile, cadence, frameWork, animationEvidence, summarize, scriptOrder, cycleWindows};
