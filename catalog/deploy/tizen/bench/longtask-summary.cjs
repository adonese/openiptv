// Chrome trace timestamps and V8 profiler deltas are monotonic microseconds.
const marks = {start:"openiptv.artwork.hold.start", end:"openiptv.artwork.hold.end"};
const ms = us => Math.round(us / 100) / 10;
const add = (map,key,value) => map.set(key,(map.get(key)||0) + value);
const ranked = (map, convert = x => x, limit = Infinity) => [...map].sort((a,b) => b[1]-a[1]).slice(0,limit)
  .map(([name,value]) => ({name,value:convert(value)}));

function category(name) {
  if (/^(?:MajorGC|MinorGC|GCEvent|V8\.GC|BlinkGC|CppGC|GCScavenger)|(?:^|::)CollectGarbage/.test(name)) return "GC";
  if (/Decode Image|ImageDecode|DecodeImage|ImageDecoder::Decode/i.test(name)) return "image decode";
  if (/RasterTask|RasterBuffer.*Playback|RasterizerTask.*RunOnWorker|::Rasterize/.test(name)) return "raster";
  if (/^(?:(?:Document|LocalFrameView)::UpdateStyleAndLayout|Blink\.ForcedStyleAndLayout\.UpdateTime)$/i.test(name)) return "style/layout lifecycle";
  if (/UpdateLayoutTree|RecalculateStyles|RecalcStyle|StyleResolver|StyleEngine::|UpdateComputedStyle/i.test(name)) return "style";
  if (/^(?:Layout|LocalFrameView::(?:layout|performLayout)|Blink\.Layout\.UpdateTime|LayoutView::layout)$/i.test(name)) return "layout";
  if (/Layerize|CompositeLayers|UpdateLayerTree|^Commit$|PaintArtifactCompositor|::Composite$/.test(name)) return "composite";
  if (/PrePaint|PaintTree|PaintImage|^Paint$|::Paint(?:Layer|Contents)?$|PaintArtifact|PaintController/.test(name)) return "paint";
  if (/^(TimerFire|FireIdleCallback|EventDispatch|FireAnimationFrame)$/.test(name)) return "callback dispatch";
  if (/^(FunctionCall|EvaluateScript|RunMicrotasks|V8\.Execute|v8\.(?:callFunction|run|evaluateModule))$/.test(name)) return "script";
  return null;
}
function scriptSite(name, url, line) {
  const fn = typeof name === "string" && /^[\w .:<>$()[\]#/~-]{1,110}$/.test(name) ? name : "(anonymous)";
  let file = url === "openiptv-trace-fixture.js" ? url : "";
  if (typeof url === "string" && url.startsWith("file:")) {
    const base = url.split(/[?#]/,1)[0].split("/").pop();
    if (/^[\w.-]+\.js$/.test(base)) file = base;
  }
  return fn + (file ? " @ " + file + (Number.isInteger(line) && line > 0 ? ":" + line : "") : "");
}
function timelineSite(e) {
  const d = e.args?.data;
  if (!d || e.name !== "FunctionCall") return null;
  return scriptSite(d.functionName, d.url || d.scriptName, d.lineNumber);
}
function spans(events) {
  const result = [], stack = [];
  const addSpan = (e,end) => {
    if (end > e.ts) result.push({start:e.ts,end,name:e.name,category:category(e.name),site:timelineSite(e)});
  };
  for (const e of events.sort((a,b) => a.ts-b.ts)) {
    if (e.ph === "X") addSpan(e,e.ts+e.dur);
    else if (e.ph === "B") stack.push(e);
    else if (e.ph === "E" && stack.length) addSpan(stack.pop(),e.ts);
  }
  return result.sort((a,b) => a.start-b.start || b.end-a.end);
}
function cpuSamples(profile, start, end) {
  if (!profile?.samples || !profile.timeDeltas) return [];
  const nodes = new Map(), parents = new Map(), labels = new Map();
  for (const n of profile.nodes) {
    nodes.set(n.id,n);
    for (const child of n.children || []) parents.set(child,n.id);
  }
  function label(id) {
    if (labels.has(id)) return labels.get(id);
    let target = nodes.get(id);
    // Attribute native/builtin leaf samples to the nearest executing JS caller.
    // Idle, GC and VM bookkeeping with no JS caller stay unattributed.
    while (target && !target.callFrame.url && !Number(target.callFrame.scriptId)) target = nodes.get(parents.get(target.id));
    const f = target?.callFrame, name = f ? scriptSite(f.functionName, f.url, f.lineNumber+1) : null;
    labels.set(id,name);
    return name;
  }
  const result = [];
  let ts = profile.startTime;
  for (let i=0; i<profile.samples.length && i<profile.timeDeltas.length; i++) {
    ts += profile.timeDeltas[i];
    if (ts >= start && ts < end) result.push({ts,name:label(profile.samples[i])});
  }
  return result.sort((a,b) => a.ts-b.ts);
}

const isRoot = name => /^(?:(?:ThreadControllerImpl|TaskQueueManager|MessageLoop)::(?:RunTask(?:Impl)?|ProcessTaskFromWorkQueue)|RunTask|Program)$/.test(name);
const isEntry = name => /^(FireAnimationFrame|TimerFire|FireIdleCallback|EventDispatch|RunMicrotasks|BeginMainThreadFrame|ProxyMain::BeginMainFrame|FunctionCall)$/.test(name);
const overlap = (a,b) => Math.max(0,Math.min(a.end,b.end)-Math.max(a.start,b.start));

// Partition wall time at interval boundaries. Only the deepest recognized span
// owns each slice, e.g. Layout nested in FunctionCall is charged once, to layout.
function partition(interval, events, visit) {
  const changes = [];
  for (const span of events) {
    if (span.end <= interval.start || span.start >= interval.end) continue;
    changes.push({at:Math.max(interval.start,span.start),span,open:true},
      {at:Math.min(interval.end,span.end),span,open:false});
  }
  changes.sort((a,b) => a.at-b.at || Number(a.open)-Number(b.open));
  const active = new Set();
  let last = interval.start;
  function emit(at) {
    if (at <= last) return;
    let leaf, caller, native;
    for (const s of active) {
      if (!native || s.start > native.start || (s.start === native.start && s.end <= native.end)) native=s;
      if (s.category && (!leaf || s.start > leaf.start || (s.start === leaf.start && s.end <= leaf.end))) leaf=s;
      if (s.site && (!caller || s.start >= caller.start)) caller=s;
    }
    visit(last,at,leaf || native,caller?.site);
    last = at;
  }
  for (const change of changes) {
    emit(change.at);
    if (change.open) active.add(change.span); else active.delete(change.span);
  }
  emit(interval.end);
}

function summarize(events, recording, profile) {
  const startMark = events.find(e => e.name === marks.start && e.cat?.includes("blink.user_timing"));
  const endMark = startMark && events.find(e => e.name === marks.end && e.cat?.includes("blink.user_timing") &&
    e.pid === startMark.pid && e.tid === startMark.tid && e.ts > startMark.ts);
  if (!endMark) throw Error("Incomplete held-navigation markers. Raw capture retained. Retry with a shorter duration (e.g. 20 seconds).");
  const {pid,tid} = startMark, start=startMark.ts, end=endMark.ts, names = new Map(), groups = new Map();
  for (const e of events) {
    if (e.pid !== pid) continue;
    if (e.ph === "M" && e.name === "thread_name") names.set(e.tid,e.args?.name);
    if (!["X","B","E"].includes(e.ph) || /blink\.user_timing|blink\.console/.test(e.cat || "")) continue;
    if (e.ph === "X" && (e.ts+e.dur <= start || e.ts >= end)) continue;
    if (!groups.has(e.tid)) groups.set(e.tid,[]);
    groups.get(e.tid).push(e);
  }
  const main = spans(groups.get(tid) || []), samples = cpuSamples(profile,start,end);
  // Collapse nested scheduler wrappers so the outer task appears only once.
  const roots = [];
  for (const s of main) {
    if (!isRoot(s.name) || s.start >= end || s.end <= start) continue;
    if (roots.length && s.end <= roots.at(-1).end) continue;
    roots.push(s);
  }
  const tasks = roots.filter(s => s.start >= start && s.end-s.start >= 50000)
    .map(s => ({start:s.start,end:Math.min(end,s.end),root:s.name,source:"trace",observer:null}));
  const benchmark = recording.benchmark, observers = benchmark.observerTasks;
  let matched = 0;
  for (const row of observers || []) {
    const s = {start:start+row.startMs*1000, end:Math.min(end,start+(row.startMs+row.ms)*1000)};
    const match = tasks.find(t => t.observer === null && overlap(s,t) >= .5*(s.end-s.start));
    if (match) { match.observer = row.ms; matched++; }
    else if (!tasks.some(t => overlap(s,t))) {
      tasks.push({...s,root:"PerformanceObserver",source:"observer",observer:row.ms});
    }
  }
  tasks.sort((a,b) => a.start-b.start);
  const workers = [];
  for (const [id, group] of groups) {
    if (id === tid) continue;
    const work = spans(group).filter(s => s.category === "raster" || s.category === "image decode");
    if (work.length) workers.push({work, name:names.get(id) || "unnamed",id});
  }
  function concurrentRaster(interval) {
    let sum=0;
    for (const {work} of workers) {
      let last = interval.start;
      for (const s of work) {
        if (s.start >= interval.end) break;
        if (s.end <= last) continue;
        const to = Math.min(s.end,interval.end);
        sum += to-Math.max(last,s.start); last=to;
      }
    }
    return sum;
  }
  const categories = new Map(), topEvents = new Map(), winners = new Map(), callers = new Map(), functions = new Map();
  const details = tasks.map((t,i) => {
    const inside = main.filter(s => overlap(t,s)), perType = new Map(), perEvent = new Map(), perFunction = new Map(), perCaller = new Map(), stacks = new Map();
    const localSamples = samples.filter(s => s.ts>=t.start && s.ts<t.end);
    let sampleIndex = 0;
    partition(t,inside,(a,b,leaf,caller) => {
      const type = leaf?.category || "other", cost=b-a;
      const name = /^[\w:. <>()[\]-]{1,140}$/.test(leaf?.name || "") ? leaf.name : "(unclassified)";
      add(perType,type,cost); add(categories,type,cost); add(perEvent,name,cost); add(topEvents,name,cost);
      if (caller && type === "script") { add(callers,caller,cost); add(perCaller,caller,cost); }
      while (sampleIndex < localSamples.length && localSamples[sampleIndex].ts < b) {
        const fn = localSamples[sampleIndex++].name;
        if (fn) add(stacks,fn,1);
        if (fn && type === "script") { add(perFunction,fn,1); add(functions,fn,1); }
      }
    });
    const types = ranked(perType,ms), winner=types[0]?.name || "other";
    add(winners,winner,1);
    const entry = inside.find(s => isEntry(s.name));
    return {id:i+1,atMs:ms(t.start-start),ms:ms(t.end-t.start),root:t.root,entry:entry?.name || null,
      observerMs:t.observer,dominant:winner,topJSStackInTaskBySamples:ranked(stacks,x=>x,1)[0] || null,exclusiveMs:Object.fromEntries(types.map(r=>[r.name,r.value])),
      topEvent:ranked(perEvent,ms,1)[0], topTimelineCallerByScriptMs:ranked(perCaller,ms,1)[0] || null, topScriptSamples:ranked(perFunction,x=>x,3),
      concurrentWorkerRasterDecodeThreadMs:ms(concurrentRaster(t))};
  });
  const worstGaps = [...(benchmark.frameGaps || [])].sort((a,b)=>b.ms-a.ms).slice(0,8).map(row => {
    const gap = {start:start+row.startMs*1000,end:start+(row.startMs+row.ms)*1000};
    return {atMs:ms(gap.start-start),ms:ms(gap.end-gap.start),mainLongTaskIds:tasks.flatMap((t,i)=>overlap(t,gap) ? [i+1] : []),
      concurrentWorkerRasterDecodeThreadMs:ms(concurrentRaster(gap))};
  });
  // Count jobs started during the hold, including fast moves with no long
  // task. Tile IDs are reused; a RasterTask is one job, not one unique tile.
  const layers = new Set();
  let rasterJobs = 0, imagePaints = 0, imageDecodes = 0, slowCommits = 0;
  let commitWall = 0, commitCPU = 0, timedCommits = 0;
  for (const [thread, group] of groups) for (const e of group) {
    if (e.ph !== "X" || e.ts < start || e.ts >= end) continue;
    if (e.name === "RasterTask") {
      rasterJobs++;
      const layer = e.args?.tileData?.layerId;
      if (layer != null) layers.add(layer);
    } else if (e.name === "Decode Image") imageDecodes++;
    else if (thread === tid && e.name === "PaintImage") imagePaints++;
    else if (thread === tid && e.name === "Commit" && e.dur >= 50000 && e.ts + e.dur <= end) {
      slowCommits++;
      commitWall += e.dur;
      if (Number.isFinite(e.tdur)) { timedCommits++; commitCPU += e.tdur; }
    }
  }
  const perMove = count => benchmark.moves ? Math.round(count / benchmark.moves * 100) / 100 : null;
  return {mode:benchmark.mode, moves:benchmark.moves, heldMs:ms(end-start), frameMs:benchmark.frameMs,
    keyToPaintOpportunityMs:benchmark.keyToPaintOpportunityMs,observerLongTaskMs:benchmark.longTaskMs,
    rendering:{rasterJobs,rasterJobsPerMove:perMove(rasterJobs),rasterizedLayerIds:layers.size,
      imagePaints,imagePaintsPerMove:perMove(imagePaints),imageDecodes,
      slowCommits,slowCommitWallMs:ms(commitWall),slowCommitThreadMs:timedCommits === slowCommits ? ms(commitCPU) : null},
    coverage:{rendererPid:pid,mainTid:tid,mainThread:names.get(tid) || null,schedulerRoots:roots.length,
      traceLongTasks:tasks.filter(t=>t.source === "trace").length,observerLongTasks:observers?.length ?? null,
      observerMatched:matched,observerFallback:tasks.filter(t=>t.source === "observer").length,
      sampledTicksInWindow:samples.length,dataLossOccurred:recording.dataLossOccurred,peakTraceBufferFraction:recording.maxBufferUsage},
    tasksByDominantCategory:ranked(winners),exclusiveMainMs:ranked(categories,ms),topEventsByExclusiveMs:ranked(topEvents,ms,12),
    topTimelineCallersByScriptMs:ranked(callers,ms,10),topScriptFunctionsBySampleCount:ranked(functions,x=>x,12),
    longTasks:details.sort((a,b)=>b.ms-a.ms),worstFrameGaps:worstGaps,
    otherRendererThreads:workers.map(w=>({tid:w.id,name:w.name})),
    units:"Main-thread categories are exclusive wall ms. JS samples count ticks in script slices. Concurrent worker raster/decode sums overlapping thread-ms; it is not main-thread blocking time."};
}
module.exports = {summarize, marks};
