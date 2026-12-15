// The library supplies its existing rail/grid windows. Only their visible groups
// compete for work. A route or viewer owns its own worker, jobs and surfaces.
(function () {
  "use strict";
  const MiB = 1024 * 1024, target = 16 * MiB, limit = 24 * MiB;
  const readBytes = 1.5 * MiB, sourceScratch = 1.5 * MiB;
  function mode() {
    try {
      const choice = localStorage.getItem("openiptv.artwork");
      if (choice === "B" || choice === "C") return choice;
    } catch (_) {}
    return "A";
  }
  function create(root, busy, currentViewer, indexing) {
    const choice = mode();
    if (choice === "A" || !window.Worker || !window.createImageBitmap || !window.ImageBitmapRenderingContext || !window.IntersectionObserver) return null;
    const observed = new WeakMap(), groups = new Map(), resident = new Map(), jobs = new Map(), failed = new Map();
    let worker, booting = false, disabled = false, closed = false, paused = false;
    let frame = 0, epoch = 0, sequence = 0, rail, pilot, glFailed = false, nextUpload = 0;
    let queue = [], highWater = 0, stale = 0, fallbacks = 0, presented = 0, firstArt = null;
    const decode = [], upload = [];
    let unreadableUntil = 0;
    const sample = (series, ms) => { if (series.length >= 256) series.shift(); series.push(ms); };
    const available = () => !closed && !root.hidden && !document.hidden && !busy() && currentViewer();
    const observer = new IntersectionObserver(entries => {
      for (const e of entries) {
        const group = observed.get(e.target);
        if (group) group.visible = e.isIntersecting;
      }
      schedule();
    });

    function bytes() {
      let total = rail?.bytes || 0;
      for (const entry of resident.values()) total += entry.bytes;
      for (const job of jobs.values()) total += job.bytes;
      return total;
    }
    const peaks = {reads:0, decoding:0, ready:0, queued:0};
    function liveJobs() {
      const stages = {reading:0, decoding:0, ready:0, loaded:0};
      for (const job of jobs.values()) stages[job.stage]++;
      return {reads:stages.reading, decoding:stages.decoding, ready:stages.ready, queued:queue.length};
    }
    function record() {
      highWater = Math.max(highWater, bytes());
      const counts = liveJobs();
      for (const key of Object.keys(peaks)) peaks[key] = Math.max(peaks[key], counts[key]);
    }
    function remove(img) {
      const entry = resident.get(img);
      if (!entry) return;
      resident.delete(img);
      entry.dispose();
      img.parentElement?.classList.remove("has-art", "lib-gl-art");
    }
    function admit(extra, pinned) {
      if (bytes() + extra > target) {
        for (const img of resident.keys()) {
          if (!pinned.has(img) || pinned.get(img).ahead) remove(img);
          if (bytes() + extra <= target) break;
        }
      }
      return bytes() + extra <= limit;
    }
    function releaseRail() {
      if (!rail) return;
      for (const [img, entry] of resident) if (entry.gl) remove(img);
      rail.close();
      rail = null;
    }
    function clearJobs() {
      epoch++;
      cancelAnimationFrame(frame);
      frame = 0;
      worker?.terminate();
      worker = null;
      booting = false;
      for (const job of jobs.values()) { job.localRead?.abort(); job.bitmap?.close(); }
      jobs.clear();
      queue = [];
    }
    function purge() {
      clearJobs();
      releaseRail();
      for (const img of resident.keys()) remove(img);
    }
    function sleep() { paused = true; purge(); }
    function resume() { paused = false; schedule(); }
    function lifecycle() { if (document.hidden || root.hidden) sleep(); else resume(); }
    const visibility = new MutationObserver(lifecycle);
    visibility.observe(root, {attributes:true, attributeFilter:["hidden"]});
    const player = document.getElementById("player-root");
    const playback = new MutationObserver(() => { if (busy()) sleep(); else resume(); });
    if (player) playback.observe(player, {attributes:true, attributeFilter:["hidden"]});
    document.addEventListener("visibilitychange", lifecycle);
    window.addEventListener("pagehide", sleep);
    window.addEventListener("pageshow", lifecycle);
    root.addEventListener("focusin", resume);
    root.addEventListener("keydown", resume);
    root.addEventListener("keyup", resume);

    function fallback(img) {
      if (!img.dataset.poster) return;
      img.src = img.dataset.poster;
      delete img.dataset.poster;
      fallbacks++;
    }
    function failWorker() {
      disabled = true;
      purge();
      schedule();
    }
    function startWorker() {
      if (booting || worker) return;
      booting = true;
      const generation = epoch;
      // The first eligible window has been laid out. Let it paint and accept OK first.
      requestAnimationFrame(() => requestAnimationFrame(async () => {
        if (generation !== epoch) return;
        try {
          if (!paused && available()) {
            await TVStartup.artworkScripts(choice === "C");
            if (generation !== epoch) return;
            if (paused || !available()) { booting = false; return; }
            const source = "(" + window.TVArtworkWorker.toString() + ")()";
            const url = URL.createObjectURL(new Blob([source], {type:"text/javascript"}));
            try { worker = new Worker(url); } finally { URL.revokeObjectURL(url); }
            worker.onmessage = e => receive(generation, e.data);
            worker.onerror = () => { if (generation === epoch) failWorker(); };
          }
          booting = false;
          schedule();
        } catch (_) { if (generation === epoch) failWorker(); }
      }));
    }
    function receive(generation, data) {
      const job = jobs.get(data.id);
      if (generation !== epoch || !job) { data.bitmap?.close(); return; }
      if (job.cancelled || !available() || data.type === "cancelled") {
        data.bitmap?.close();
        if (data.type === "bitmap") stale++;
        // A read notification may already have been posted when cancel crossed it.
        if (data.type !== "read") jobs.delete(job.id);
        else cancel(job);
      } else if (data.type === "failed") {
        if (data.reason === "unsupported") { failWorker(); return; }
        if (data.reason === "unreadable" && !job.url.startsWith("blob:")) unreadableUntil = Date.now() + 60000;
        if (failed.size >= 128) failed.delete(failed.keys().next().value);
        failed.set(job.url, data.reason);
        jobs.delete(job.id);
      } else if (data.type === "read") {
        job.stage = "loaded";
      } else if (data.type === "bitmap") {
        job.stage = "ready";
        job.bytes = 2 * job.pixels;
        job.reservedSink = true;
        job.bitmap = data.bitmap;
        sample(decode, data.ms);
        record();
      }
      schedule();
    }
    function cancel(job) {
      if (job.stage === "ready") {
        job.bitmap.close();
        jobs.delete(job.id);
        stale++;
      } else if (!job.cancelled) {
        job.cancelled = true;
        if (job.localRead) job.localRead.abort();
        else worker.postMessage({type:"cancel", id:job.id});
      }
    }
    async function dispatchRead(job) {
      const {id, url, width, height} = job, generation = epoch;
      let localBlob;
      if (url.startsWith("blob:")) {
        // A blob minted by a file-origin page cannot be fetched by its opaque-origin
        // worker. Open it in its owning realm and clone the encoded Blob, as in the TV probe.
        job.localRead = new AbortController();
        try {
          const res = await fetch(url, {signal:job.localRead.signal});
          const size = Number(res.headers.get("content-length"));
          if (!res.ok || !size || size > 512 * 1024) throw Error("Invalid local thumbnail");
          localBlob = await res.blob();
        } catch (_) {
          receive(generation, {id, type:job.cancelled ? "cancelled" : "failed"});
          return;
        } finally { job.localRead = null; }
      }
      if (generation !== epoch || job.cancelled) { receive(generation, {id, type:"cancelled"}); return; }
      worker.postMessage({type:"read", id, url, width, height, localBlob});
    }
    function schedule() {
      if (!closed && !paused && !frame) frame = requestAnimationFrame(pump);
    }
    function setWindow(node, cards, width, visibleCount) {
      let group = groups.get(node);
      const slots = [];
      const w = Math.max(1, Math.min(342, Math.round(width)));
      for (let i = 0; i < cards.length; i++) {
        const img = cards[i]?.tvPoster;
        if (img?.dataset.poster) slots.push({img, ahead:i >= visibleCount, width:w, group:node});
      }
      if (!slots.length && !group) return;
      if (!group) {
        group = {visible:false, clip:node.classList.contains("lib-track") ? node.parentElement : node};
        groups.set(node, group);
        observed.set(group.clip, group);
        observer.observe(group.clip);
      }
      group.slots = slots;
      schedule();
    }
    function forget(node) {
      const group = groups.get(node);
      if (group && observed.get(group.clip) === group) { observer.unobserve(group.clip); observed.delete(group.clip); }
      groups.delete(node);
      schedule();
    }
    function wantedSlots() {
      const wanted = new Map(), active = document.activeElement;
      const settling = indexing() || document.documentElement.classList.contains("tv-fast");
      for (const [node, group] of groups) {
        if (!root.contains(node)) { forget(node); continue; }
        if (!group.visible) continue;
        const focused = node.contains(active);
        const focusIndex = focused ? group.slots.findIndex(s => active.contains(s.img)) : -1;
        group.slots.forEach((slot, i) => {
          if (!node.contains(slot.img) || !slot.img.dataset.poster || (slot.ahead && settling)) return;
          slot.rank = (slot.ahead ? 10000 : 0) + (focused ? 0 : 100) + Math.abs(i - Math.max(0, focusIndex));
          wanted.set(slot.img, slot);
        });
      }
      return wanted;
    }
    function selectRail(wanted) {
      if (choice !== "C" || glFailed || !window.TVArtworkGL) return;
      if (pilot && !root.contains(pilot)) { releaseRail(); pilot = null; }
      if (!pilot && root.classList.contains("lib-mode-home")) {
        pilot = Array.from(wanted.values()).find(s => s.group.classList.contains("lib-track"))?.group;
      }
      if (!pilot || !groups.get(pilot)?.visible) { releaseRail(); return; }
      if (rail && !rail.fits()) releaseRail();
      if (rail) return;
      const size = TVArtworkGL.size(pilot);
      if (!size || !admit(size.bytes, wanted)) return;
      try {
        rail = TVArtworkGL.create(pilot, size, () => {
          glFailed = true;
          releaseRail();
          schedule();
        });
        record();
      } catch (_) { glFailed = true; }
    }
    function show(slot, job, consume) {
      const img = slot.img, cover = img.parentElement;
      if (!cover || !root.contains(img) || img.dataset.poster !== job.url) return;
      const gl = !!rail && slot.group === pilot;
      let dispose;
      if (gl) {
        const t = performance.now();
        dispose = rail.put(img, job.bitmap);
        const ms = performance.now() - t;
        sample(upload, ms);
        nextUpload = performance.now() + (ms > 3 ? Math.min(ms, 50) : 0);
        cover.classList.add("lib-gl-art");
      } else {
        const canvas = document.createElement("canvas");
        canvas.className = "lib-poster-bitmap";
        canvas.setAttribute("aria-hidden", "true");
        canvas.width = job.width;
        canvas.height = job.height;
        // Only the final consumer may take ownership of a shared bitmap.
        const sink = consume && canvas.getContext("bitmaprenderer");
        if (sink) { sink.transferFromImageBitmap(job.bitmap); job.bitmap = null; }
        else {
          const ctx = canvas.getContext("2d");
          if (!ctx) throw Error("No canvas sink");
          ctx.drawImage(job.bitmap, 0, 0);
        }
        img.after(canvas);
        dispose = () => { canvas.width = canvas.height = 0; canvas.remove(); };
      }
      cover.classList.add("has-art");
      resident.set(img, {bytes:job.pixels, dispose, gl, width:job.width});
      presented++;
      if (firstArt === null) firstArt = performance.now();
      record();
    }
    function pump() {
      frame = 0;
      if (!available() || paused) return;
      const wanted = wantedSlots();
      admit(0, wanted);
      for (const img of resident.keys()) if (!root.contains(img)) remove(img);
      if (disabled) { for (const img of wanted.keys()) fallback(img); return; }
      if (worker) selectRail(wanted);
      const requests = new Map();
      for (const slot of Array.from(wanted.values()).sort((a,b) => a.rank - b.rank)) {
        const {img, width} = slot, url = img.dataset.poster, height = Math.round(width * 1.5);
        const old = resident.get(img);
        if (old && (old.width !== width || old.gl !== (!!rail && slot.group === pilot))) remove(img);
        if (resident.has(img)) {
          // Map order is the LRU order, including recently revisited cached cards.
          const entry = resident.get(img);
          resident.delete(img); resident.set(img, entry);
          continue;
        }
        if (failed.get(url) === "size") continue;
        if (failed.has(url) || (unreadableUntil > Date.now() && !url.startsWith("blob:"))) { fallback(img); continue; }
        const key = width + "/" + url;
        // Spend the soft budget on visible art before warming an approaching column.
        if (slot.ahead && bytes() + readBytes + sourceScratch + width * height * 8 > target) continue;
        if (!requests.has(key)) requests.set(key, {key, url, width, height, slots:[]});
        requests.get(key).slots.push(slot);
      }
      const ordered = Array.from(requests.values());
      if (ordered.length && !worker) { startWorker(); return; }
      const active = new Map();
      for (const job of jobs.values()) {
        if (!requests.has(job.key)) cancel(job);
        active.set(job.key, job);
      }
      queue = ordered.filter(task => !active.has(task.key)).slice(0, 8);
      record();
      const ready = ordered.map(task => active.get(task.key)).find(job => job?.stage === "ready" && !job.cancelled);
      if (ready) {
        const slots = requests.get(ready.key).slots, slot = slots[0];
        if (slot.group !== pilot || !rail || performance.now() >= nextUpload) {
          if (ready.reservedSink) {
            ready.bytes -= ready.pixels;
            ready.reservedSink = false;
          }
          if (admit(ready.pixels, wanted)) {
            try { show(slot, ready, slots.length === 1); }
            catch (_) {
              if (rail && slot.group === pilot) { releaseRail(); glFailed = true; }
              else fallback(slot.img);
            }
            if (slots.length === 1) { ready.bitmap?.close(); jobs.delete(ready.id); }
            schedule();  // Present at most one new surface per frame.
          } else {
            ready.bitmap.close();
            jobs.delete(ready.id);
            // Pinned visible art may fill the budget. Revisit after navigation/eviction.
            return;
          }
        } else schedule();
      }
      const count = stage => Array.from(jobs.values()).filter(job => job.stage === stage).length;
      if (!count("decoding") && count("ready") < 2) {
        const job = Array.from(jobs.values()).find(j => j.stage === "loaded" && !j.cancelled);
        if (job) {
          job.stage = "decoding";
          record();
          worker.postMessage({type:"decode", id:job.id});
        }
      }
      while (queue.length && count("reading") + count("loaded") < 2) {
        const {key, url, width, height} = queue.shift();
        const pixels = width * height * 4, bytes = readBytes + sourceScratch + 2 * pixels;
        // Reserve the complete read/decode/presentation overlap before starting I/O.
        if (!admit(bytes, wanted)) break;
        const job = {id:++sequence, key, url, width, height, stage:"reading", bytes, pixels};
        jobs.set(job.id, job);
        record();
        dispatchRead(job);
      }
    }
    function reset() {
      purge();
      observer.disconnect();
      groups.clear();
      pilot = null;
      glFailed = false;
      paused = document.hidden || root.hidden;
    }
    function close() {
      closed = true;
      reset();
      visibility.disconnect();
      playback.disconnect();
      document.removeEventListener("visibilitychange", lifecycle);
      window.removeEventListener("pagehide", sleep);
      window.removeEventListener("pageshow", lifecycle);
      root.removeEventListener("focusin", resume);
      root.removeEventListener("keydown", resume);
      root.removeEventListener("keyup", resume);
      delete root.tvArtwork;
    }
    function stats() {
      const textures = rail?.count() || 0;
      return {mode:choice, worker:!!worker, ...liveJobs(), peaks:{...peaks}, resident:resident.size,
        canvases:resident.size - textures + (rail ? 1 : 0), textures, bytes:bytes(), highWater, target, limit,
        stale, fallbacks, presented, firstArt, decode:decode.slice(), upload:upload.slice()};
    }
    root.tvArtwork = {stats};
    return {setWindow, forget, reset, close, sleep, schedule, stats};
  }
  window.TVArtwork = {create, mode};
}());
