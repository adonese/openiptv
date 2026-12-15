// A single, unbranded calibration layer. Keep the blank document identical
// when calculating the incremental cost of the inline mark and animation.
const blank = '<!doctype html><meta charset="utf-8"><style>body{margin:0;background:#111}</style>';
const calibration = blank + '<style>#probe{position:absolute;left:32px;top:32px;width:64px;height:64px;' +
  'animation:probe-move 1s linear infinite alternate}@keyframes probe-move{from{transform:translateX(0);opacity:1}' +
  'to{transform:translateX(40px);opacity:.8}}</style>' +
  '<img id="probe" elementtiming="probe" alt="" src="data:image/svg+xml,%3Csvg xmlns=\'http://www.w3.org/2000/svg\' ' +
  'viewBox=\'0 0 1 1\'%3E%3Cpath fill=\'white\' d=\'M0 0h1v1H0z\'/%3E%3C/svg%3E">';

function installObserver(selector, countHandles, markSelector = selector) {
  performance.mark("openiptv-loader-document");
  const lab = window.__loaderLab = {long: [], markPaint: null};
  const observers = [];
  lab.stop = () => { observers.forEach(o => o.disconnect()); delete window.__loaderLab; };
  function observe(type, consume) {
    if (!PerformanceObserver.supportedEntryTypes.includes(type)) return null;
    const observer = new PerformanceObserver(list => consume(list.getEntries()));
    observer.observe({type, buffered: true});
    observers.push(observer);
    return observer;
  }
  lab.longObserver = observe("longtask", entries => {
    for (const e of entries) lab.long.push({start: e.startTime, duration: e.duration});
  });
  lab.readLong = () => {
    for (const e of lab.longObserver?.takeRecords() || []) lab.long.push({start: e.startTime, duration: e.duration});
    return lab.longObserver ? lab.long : null;
  };
  if (selector) observe("element", entries => {
    for (const e of entries) if (e.element?.closest(markSelector) && e.renderTime > 0 && lab.markPaint === null) {
      lab.markPaint = e.renderTime;
    }
  });
  if (!countHandles) return;
  // Trace fires alone miss a dormant interval or a one-minute timeout. Install
  // before widget code caches these functions. Preserve callback receiver/args
  // and Chromium's shared pool for clearTimeout and clearInterval.
  const timers = new Map(), frames = new Set();
  let opaqueTimers = 0;
  for (const [method, repeat] of [["setTimeout", false], ["setInterval", true]]) {
    const schedule = window[method];
    window[method] = function(callback, ...args) {
      if (typeof callback !== "function") {
        // Delegate string handlers unchanged (including CSP). Their lifetime
        // cannot be observed faithfully with a JS wrapper.
        const id = schedule.call(window, callback, ...args);
        opaqueTimers++;
        return id;
      }
      const id = schedule.call(window, function(...values) {
        if (!repeat) timers.delete(id);
        return callback.apply(this, values);
      }, ...args);
      timers.set(id, repeat);
      return id;
    };
  }
  for (const method of ["clearTimeout", "clearInterval"]) {
    const cancel = window[method];
    window[method] = function(id) { timers.delete(Number(id)); return cancel.call(window, id); };
  }
  const request = window.requestAnimationFrame, cancel = window.cancelAnimationFrame;
  window.requestAnimationFrame = function(callback) {
    if (typeof callback !== "function") return request.call(window, callback);
    const id = request.call(window, function(t) { frames.delete(id); return callback.call(this, t); });
    frames.add(id);
    return id;
  };
  window.cancelAnimationFrame = function(id) { frames.delete(Number(id)); return cancel.call(window, id); };
  lab.handles = () => {
    const active = a => a.pending || a.playState === "running";
    const target = document.querySelector(selector);
    return {timeouts: [...timers.values()].filter(repeat => !repeat).length,
      intervals: [...timers.values()].filter(Boolean).length, opaqueTimers, raf: frames.size,
      documentAnimations: document.getAnimations().filter(active).length,
      loaderAnimations: target ? target.getAnimations({subtree: true}).filter(active).length : 0};
  };
}

// These functions are serialized into the page. The rAF sampler is used only
// for transitions. Neither the compositor proof nor hidden idle uses a rAF loop.
function visible(selector) {
  function rendered(el) {
    if (!el) return false;
    if (!el.getClientRects().length) return getComputedStyle(el).display === "contents" && [...el.children].some(rendered);
    if (el.checkVisibility) return el.checkVisibility({checkOpacity: true, checkVisibilityCSS: true});
    for (let node = el; node?.nodeType === 1; node = node.parentElement) {
      const css = getComputedStyle(node);
      if (css.visibility === "hidden" || Number(css.opacity) === 0) return false;
    }
    return true;
  }
  return rendered(document.querySelector(selector));
}

function transition(act, isVisible, wanted, sampleMs) {
  return new Promise((resolve, reject) => requestAnimationFrame(first => {
    const begin = performance.now(), gaps = [];
    let previous = first, changed = null, firstFrame = null;
    let sync, finished = false;
    try {
      const returned = act();
      sync = performance.now() - begin;
      Promise.resolve(returned).then(() => { finished = true; }, reject);
    } catch (error) { reject(error); return; }
    function frame(t) {
      gaps.push(t - previous);
      previous = t;
      const elapsed = performance.now() - begin;
      if (firstFrame === null) firstFrame = elapsed;
      if (changed === null && isVisible() === wanted) changed = elapsed;
      if (elapsed < sampleMs || ((!finished || changed === null) && elapsed < 5000)) {
        requestAnimationFrame(frame);
        return;
      }
      const entries = window.__loaderLab.readLong();
      const tasks = entries?.filter(e => e.start < begin + elapsed && e.start + e.duration > begin);
      resolve({sync, firstFrame, changed, elapsed, gaps, tasks: tasks?.map(e => e.duration) ?? null, finished});
    }
    requestAnimationFrame(frame);
  }));
}

module.exports = {blank, calibration, installObserver, visible, transition};
