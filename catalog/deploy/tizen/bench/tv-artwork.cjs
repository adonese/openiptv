// Node 22+: node deploy/tizen/bench/tv-artwork.cjs <forwarded-port> B [seconds] [route cycles]
// A synthetic 30-poster Home uses real card, focus, worker and renderer code.
// No server, provider, profile command, or player is needed. Each run is cold
// for the poster cache; navigation reverses direction to exercise warm reuse.
// For the normal widget: localStorage.setItem("openiptv.artwork","C"); location.reload()
// A = deferred images (default), B = worker + DOM canvas, C = B + one Home GL rail.
// Upload timing is CPU submission. The byte ledger covers the pilot's reservations.
// Browser image caches, JS heap and system-wide free memory have separate owners.
const {widgetSocket} = require("./widget-inspector.cjs");

async function measure({mode, seconds = 60, cycles = 0}, trace) {
  if (!Number.isInteger(cycles) || cycles < 0 || cycles > 20 || !["A","B","C"].includes(mode) || !Number.isFinite(seconds) || seconds <= 0 || seconds > 120) throw Error("Invalid sample");
  // A newly launched file widget paints the splash before it starts the app.
  const readyBy = performance.now() + 5000;
  while ((!window.TVArtwork || !window.TVLibrary) && !document.hidden && performance.now() < readyBy)
    await new Promise(resolve => setTimeout(resolve, 50));
  if (!window.TVArtwork || !window.TVLibrary || document.hidden || document.querySelector("#player-root:not([hidden]), [data-artwork-bench]"))
    throw Error("Use a foreground batch 8 widget with playback closed");
  const key = "openiptv.artwork", previous = document.activeElement, priorMode = localStorage.getItem(key);
  const fast = document.documentElement.classList.contains("tv-fast");
  const root = document.createElement("main"), urls = [], rows = [];
  root.dataset.artworkBench = mode;
  root.style.cssText = "position:fixed;inset:0;z-index:9999;background:#101820;overflow:hidden";
  const waitFrame = () => new Promise(requestAnimationFrame);
  const summary = series => {
    if (!series.length) return {count:0,p50:null,p95:null,max:null};
    const sorted = series.slice().sort((a,b) => a-b);
    const p = n => Math.round(sorted[Math.ceil(n * sorted.length)-1]*10)/10;
    return {count:sorted.length,p50:p(.5),p95:p(.95),max:p(1)};
  };
  let api, observer, raf, cancelled = false;
  const abort = () => { cancelled = true; };
  const until = async fn => {
    const end = performance.now() + 15000;
    while (!fn()) {
      if (cancelled || performance.now() > end) throw Error("Fixture did not reach visible artwork");
      await waitFrame();
    }
  };
  function availableBytes() {
    try { return window.tizen?.systeminfo?.getAvailableMemory() ?? null; } catch (_) { return null; }
  }
  try {
    // Deterministic JPEG/WebP pixels; fixture generation is outside the sample.
    const source = document.createElement("canvas");
    source.width = 342; source.height = 513;
    const ctx = source.getContext("2d"), pixels = ctx.createImageData(342,513);
    let seed = 37;
    for (let i=0; i<pixels.data.length; i+=4) {
      seed = (Math.imul(seed,1664525) + 1013904223) >>> 0;
      pixels.data[i]=seed>>>24; pixels.data[i+1]=(seed>>>16)&255; pixels.data[i+2]=(seed>>>8)&255; pixels.data[i+3]=255;
    }
    ctx.putImageData(pixels,0,0);
    for (let i=0; i<30; i++) {
      ctx.fillStyle = "hsl(" + i*12 + " 60% 45%)"; ctx.fillRect(0,0,342,100);
      const blob = await new Promise(resolve => source.toBlob(resolve, i%2 ? "image/webp" : "image/jpeg", .78));
      const image = URL.createObjectURL(blob);
      urls.push(image);
      rows.push({kind:"movie", id:String(i+1), title:"Poster " + (i+1), image, categoryId:"art"});
    }
    source.width = source.height = 0;
    const provider = {categories:async () => [{id:"art", name:"Fixture"}],
      list:async kind => kind === "movie" ? rows : [], movie:async item => item};
    const store = {continuing:() => [], favorites:() => [], progress:() => null, isHidden:() => false};
    document.body.appendChild(root);
    localStorage.setItem(key, mode);
    try { api = TVLibrary.create({root, provider, store, play:() => {}}); }
    finally { if (priorMode === null) localStorage.removeItem(key); else localStorage.setItem(key,priorMode); }
    const stats = root.tvArtwork?.stats;
    const tasks = [], frames = [], keyPaint = [], gaps = [];
    let start, holdStart, holdEnd, lastFrame;
    if (window.PerformanceObserver?.supportedEntryTypes?.includes("longtask")) {
      observer = new PerformanceObserver(list => tasks.push(...list.getEntries()));
      observer.observe({entryTypes:["longtask"]});
    }
    // A physical key, Back or backgrounding ends this isolated fixture.
    window.addEventListener("keydown", abort, true);
    window.addEventListener("pagehide", abort);
    document.addEventListener("visibilitychange", abort);
    const freeBefore = availableBytes();
    if (trace) await trace.beforeHome();
    start = performance.now();
    api.open("home");
    await until(() => root.contains(document.activeElement) && document.activeElement.matches(".lib-card-poster"));
    const firstFocus = performance.now() - start, track = document.activeElement.parentElement;
    // Read one known on-screen card, and allow the renderer a presentation opportunity.
    await until(() => track.querySelector(".lib-card-poster .lib-art.has-art"));
    await waitFrame(); await waitFrame();
    const firstVisibleArt = performance.now() - start;
    let dir = 1, moves = 0;
    const tick = stamp => {
      if (lastFrame !== undefined) {
        const ms = stamp - lastFrame;
        frames.push(ms);
        if (trace && ms >= 50) gaps.push({startMs:lastFrame-holdStart, ms});
      }
      lastFrame = stamp;
      raf = requestAnimationFrame(tick);
    };
    holdStart = trace ? performance.mark(trace.start).startTime : performance.now();
    raf = requestAnimationFrame(tick);
    TVFocus.setFast(true);
    while (performance.now()-holdStart < seconds*1000 && !cancelled) {
      const active = document.activeElement;
      if (!track.contains(active)) throw Error("Focus left the test rail");
      let next = track.tvNavigate([dir, 0], active);
      if (!next?.tvItem) { dir = -dir; next = track.tvNavigate([dir, 0], active); }
      if (!next?.tvItem) throw Error("Fixture rail too short");
      const pressed = performance.now();
      TVFocus.focus(next);
      requestAnimationFrame(() => requestAnimationFrame(() => {
        if (document.activeElement === next) keyPaint.push(performance.now()-pressed);
      }));
      moves++;
      await new Promise(resolve => setTimeout(resolve,85));
    }
    holdEnd = trace ? performance.mark(trace.end).startTime : performance.now();
    if (cancelled) throw Error("Sample interrupted");
    cancelAnimationFrame(raf);
    if (observer) tasks.push(...observer.takeRecords());
    const heldTasks = tasks.filter(t => t.startTime >= holdStart && t.startTime < holdEnd);
    const coldTasks = tasks.filter(t => t.startTime >= start && t.startTime < holdStart);
    const state = stats?.() || {mode:"A", resident:0, textures:0, bytes:0, highWater:0, decode:[],upload:[]};
    const result = {selectedMode:mode, moves, firstFocusMs:firstFocus, firstVisibleArtMs:firstVisibleArt,
      frameMs:summary(frames), keyToPaintOpportunityMs:summary(keyPaint),
      longTaskMs:observer ? summary(heldTasks.map(t => t.duration)) : null,
      startupLongTaskMs:observer ? summary(coldTasks.map(t => t.duration)) : null,
      nativeImages:track.querySelectorAll(".lib-art img.is-loaded").length,
      ...state, decode:summary(state.decode), upload:summary(state.upload)};
    if (trace) {
      result.observerTasks = observer ? heldTasks.map(t => ({startMs:t.startTime-holdStart, ms:t.duration})) : null;
      result.frameGaps = gaps;
    }
    TVFocus.setFast(false);
    result.routeCycles = [];
    for (let i=0; i<cycles; i++) {
      api.open("favorites");
      const released = stats?.();
      api.open("home");
      await until(() => root.querySelector(".lib-card-poster .lib-art.has-art"));
      await waitFrame();
      result.routeCycles.push({releasedBytes:released?.bytes || 0, workerAfterLeave:!!released?.worker,
        homeBytes:stats?.().bytes || 0});
    }
    api.destroy(); api = null;
    const after = stats?.();
    result.afterDestroy = {bytes:after?.bytes || 0,resident:after?.resident || 0,worker:!!after?.worker};
    result.systemAvailableBytes = {before:freeBefore, afterDestroy:availableBytes()};
    return result;
  } finally {
    if (trace) {
      performance.clearMarks(trace.start);
      performance.clearMarks(trace.end);
    }
    observer?.disconnect();
    window.removeEventListener("keydown", abort, true);
    window.removeEventListener("pagehide", abort);
    document.removeEventListener("visibilitychange", abort);
    cancelAnimationFrame(raf);
    api?.destroy();
    root.remove();
    urls.forEach(url => URL.revokeObjectURL(url));
    TVFocus.setFast(fast);
    if (previous?.isConnected) previous.focus({preventScroll:true});
  }
}

if (require.main === module) (async () => {
  const port = Number(process.argv[2]), mode = process.argv[3], seconds = Number(process.argv[4] || 60);
  const cycles = Number(process.argv[5] || 0);
  if (!Number.isInteger(cycles) || cycles < 0 || cycles > 20 || !Number.isInteger(port) || port < 1 || port > 65535 || !["A","B","C"].includes(mode) ||
      !Number.isFinite(seconds) || seconds < 1 || seconds > 120) throw Error("Usage: node tv-artwork.cjs <forwarded-port> A|B|C [1–120 seconds] [0–20 route cycles]");
  const client = await widgetSocket(port, (seconds + 60 + cycles*15)*1000);
  const counters = async () => ({
    dom:await client.send("Memory.getDOMCounters").catch(() => null),
    heapBytes:await client.send("Runtime.getHeapUsage").catch(() => null)
  });
  try {
    const before = await counters();
    const reply = await client.send("Runtime.evaluate", {expression:"(" + measure + ")(" + JSON.stringify({mode,seconds,cycles}) + ")",
      awaitPromise:true,returnByValue:true});
    if (reply.exceptionDetails) throw Error("Artwork fixture did not finish. Use a foreground batch 8 widget with playback closed.");
    console.log(JSON.stringify({...reply.result.value, inspector:{before, after:await counters()}},null,2));
  } finally { client.close(); }
})().catch(e => { console.error(e.message); process.exitCode = 1; });
module.exports = {measure};
