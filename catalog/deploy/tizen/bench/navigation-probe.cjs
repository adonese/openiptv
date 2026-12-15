// Injected before the staged shell registers its input/lifecycle handlers.
function installProbe() {
  const $ = selector => document.querySelector(selector);
  const active = () => document.activeElement;
  const text = node => node?.textContent.trim() || "";
  const shown = node => !!node?.checkVisibility({visibilityProperty:true, opacityProperty:true});
  const visible = selector => [...document.querySelectorAll(selector)].find(node => {
    const player = $("#player-root");
    return shown(node) && (!shown(player) || player.hasAttribute("data-preview") || player.contains(node));
  });
  let dataReads = 0;
  const fetch = window.fetch.bind(window);
  window.fetch = (address, init) => {
    const url = new URL(address.url || address, location.href);
    if ((init?.method || address.method || "GET").toUpperCase() === "GET" &&
        (url.pathname === "/player_api.php" || url.pathname.startsWith("/v1/")) &&
        !url.pathname.endsWith("/commands")) dataReads++;
    return fetch(address, init);
  };
  function identity(node) {
    if (!node) return null;
    return node.dataset.libKey || node.dataset.route || node.id || node.dataset.section ||
      node.getAttribute("aria-label") || (node.matches("button") && text(node)) || node.tagName;
  }
  function currentView() {
    const player = $("#player-root");
    if (shown(player) && !player.hasAttribute("data-preview")) return "player";
    if (shown($("#settings"))) return "settings";
    return [...($("#library-root")?.classList || [])].find(c => c.startsWith("lib-type-"))?.slice(9) || "shell";
  }
  function cursor() {
    const node = active();
    if (node?.matches(".gg-grid")) {
      const cell = node.querySelector(".gg-selected");
      return cell ? text(cell.closest(".gg-row")?.querySelector(".gg-channel")) + " / " + text(cell) : "";
    }
    const selected = document.getElementById(node?.getAttribute("aria-activedescendant"));
    return text(selected);
  }
  function focusLoss() {
    const n = active();
    if (!n || n === document.body) return "body";
    if (!n.isConnected) return "detached";
    if (!shown(n)) return "hidden";
    const rect = n.getBoundingClientRect();
    let l = Math.max(rect.left, 0), t = Math.max(rect.top, 0);
    let r = Math.min(rect.right, innerWidth), b = Math.min(rect.bottom, innerHeight);
    for (let p = n.parentElement; p && p !== document.body; p = p.parentElement) {
      const style = getComputedStyle(p);
      if (style.overflowX === "visible" && style.overflowY === "visible") continue;
      const clip = p.getBoundingClientRect();
      if (style.overflowX !== "visible") { l = Math.max(l, clip.left); r = Math.min(r, clip.right); }
      if (style.overflowY !== "visible") { t = Math.max(t, clip.top); b = Math.min(b, clip.bottom); }
    }
    return r <= l || b <= t ? "off-screen" : null;
  }
  function state() {
    const n = active();
    return {view:currentView(), focus:identity(n), cursor:cursor(), decoder:navDecoder.id,
      preview:!!visible("#player-root[data-preview]"), panel:!!visible(".tvp-panel"),
      selection:n?.getAttribute("aria-pressed"), label:n?.matches("button") ? text(n) : "",
      overlay:identity(visible("dialog[open],.lib-sheet,.tvp-strip,.tvp-menu,.set-sheet")),
      query:visible(".lib-search input")?.value ?? null};
  }
  function checkpoint() {
    const {view, focus, cursor, decoder, query} = state();
    const scroll = {};
    for (const n of document.querySelectorAll("#library-root,[data-scroll-key]")) {
      if (shown(n) && (n.contains(active()) || n.matches("#library-root")))
        scroll[n.dataset.scrollKey || "root"] = [Math.round(n.scrollLeft), Math.round(n.scrollTop), Math.round(n.tvOffset || 0)];
    }
    return {view, focus, cursor, decoder:view === "player" ? decoder : null, query, scroll,
      category:identity(visible(".lib-category[aria-pressed=true]")), sort:text(visible('[data-lib-key="sort"]')),
      results:query ? [...document.querySelectorAll(".lib-results .lib-track .lib-card")].map(identity) : null};
  }
  const longTasks = [];
  const collect = entries => longTasks.push(...entries.map(e => ({at:e.startTime, ms:e.duration})));
  const observer = new PerformanceObserver(list => collect(list.getEntries()));
  observer.observe({type:"longtask", buffered:true});

  const keys = {Left:["ArrowLeft",37], Right:["ArrowRight",39], Up:["ArrowUp",38], Down:["ArrowDown",40],
    OK:["Enter",13], "Hold OK":["Enter",13], Back:["Back",10009], "CH+":["ChannelUp",427], "CH-":["ChannelDown",428],
    PlayPause:["MediaPlayPause",10252]};
  const round = ms => Math.round(ms*10)/10;
  const raf = () => new Promise(requestAnimationFrame);
  // A queued message from rAF runs after that rendering opportunity.
  const channel = new MessageChannel();
  const afterPaint = () => new Promise(resolve => { channel.port1.onmessage = resolve; channel.port2.postMessage(0); });

  async function press({key, ready, tune, transition, holdBack, expectedTitle, timeout = 3500}) {
    if (!Object.hasOwn(keys,key)) throw Error("Non-SolarCell key: " + key);
    if (holdBack && key !== "Back") throw Error("Expected a held Back");
    const [name, code] = keys[key], before = state();
    const dispatch = (type, repeat = false) => active().dispatchEvent(new KeyboardEvent(type,
      {key:name,keyCode:code,which:code,repeat,cancelable:true,bubbles:true}));
    let hold = null, holdingOK = key === "Hold OK";
    const beforeCursor = before.cursor, beforeNode = active(), beforeTitle = text(visible(".tvp-title"));
    let focusMs = null, frameMs = null, paintMs = null, zapMs = null, responseMs = null, cached = false;
    const previousReads = dataReads;
    let started;
    const focus = e => { if (focusMs === null && e.target !== beforeNode) focusMs = round(performance.now()-started); };
    document.addEventListener("focusin", focus, true);
    const recordCursor = () => {
      if (focusMs === null && cursor() !== beforeCursor) focusMs = round(performance.now()-started);
    };
    // Guide and listbox cursors can move without changing activeElement.
    const changes = new MutationObserver(recordCursor);
    if (beforeCursor || beforeNode?.matches(".gg-grid,[role=listbox]"))
      changes.observe(beforeNode, {subtree:true,attributes:true,attributeFilter:["aria-activedescendant","aria-selected","class"]});
    const decoderStart = navDecoder.events.length;
    try {
      started = performance.now();
      dispatch("keydown");
      if (!holdBack && !holdingOK) dispatch("keyup");
      for (;;) {
        await raf();
        frameMs ??= round(performance.now()-started);
        // A remote can signal a long OK by releasing after the app's 550 ms threshold.
        if (holdingOK && performance.now()-started >= 600) {
          dispatch("keyup");
          holdingOK = false;
        }
        const dest = !ready || !!visible(ready);
        const events = tune ? navDecoder.events.slice(decoderStart) : [];
        const retained = before.decoder === tune && !events.some(e => e.type === "open" || e.type === "close");
        const tuned = !tune || (navDecoder.id === tune && (retained || events.some(e => e.type === "frame" && e.id === tune)));

        const banner = tune && text(visible(".tvp-live-number")) === tune && text(visible(".tvp-title")) &&
          (expectedTitle ? text(visible(".tvp-title")) === expectedTitle : text(visible(".tvp-title")) !== beforeTitle);
        await afterPaint();
        const elapsed = performance.now()-started;
        if (banner && zapMs === null) zapMs = round(elapsed);
        if (dest && tuned && responseMs === null) {
          responseMs = round(elapsed);
          if (transition) { paintMs = responseMs; cached = dataReads === previousReads; }
        }
        // Allow the app's CSS focus reveal to finish before the post-key B2/B3 sample.
        if (!holdingOK && dest && tuned && elapsed >= (holdBack ? 500 : 180) && (!expectedTitle || zapMs !== null || elapsed >= 1000)) {
          if (holdBack) {
            const first = state();
            dispatch("keydown",true);
            dispatch("keyup");
            await new Promise(resolve => setTimeout(resolve,180));
            const repeated = state();
            hold = {first:first.focus, afterRepeat:repeated.focus, firstView:first.view, afterView:repeated.view,
              advanced:first.focus !== repeated.focus || first.view !== repeated.view || first.cursor !== repeated.cursor};
          }
          break;
        }
        if (elapsed >= timeout) throw Error("No destination for " + key + " (" + (ready || tune) + "): " + JSON.stringify(state()));
      }
    } finally { document.removeEventListener("focusin", focus, true); changes.disconnect(); }
    const after = state();
    collect(observer.takeRecords());
    return {key, at:started, from:before.focus, to:after.focus, view:after.view, focusMs, frameMs, paintMs,
      zapMs:["CH+","CH-","Up","Down"].includes(key) && tune ? zapMs : null, cached, responseMs,
      tune:tune || null, focusLoss:focusLoss(), hold,
      deadEnd:!!hold?.advanced || (["OK","Hold OK","Back","Left"].includes(key) &&
        JSON.stringify(before) === JSON.stringify(after) && decoderStart === navDecoder.events.length),
      longTasks:longTasks.filter(e => e.at < started+responseMs && e.at+e.ms > started && e.ms > 100)};
  }
  window.navProbe = {state, checkpoint, visible:selector => !!visible(selector), press};
}
module.exports = {installProbe};
