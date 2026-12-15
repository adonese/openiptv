/* External playback requests resolve against the viewer and source bound to this widget. */
(function (root) {
  "use strict";
  const catalogID = /^1:(movie|episode|series|live):([a-zA-Z0-9._:~-]{1,256})$/;
  const commandID = /^[a-f0-9]{32}$/;

  function confirmSwitch(doc, title, action, signal, remaining, source) {
    return new Promise(resolve => {
      const win = doc.defaultView, previous = doc.activeElement;
      const box = doc.createElement("div"), text = doc.createElement("span");
      const yes = doc.createElement("button"), later = doc.createElement("button");
      box.className = "tv-remote-prompt";
      box.setAttribute("role", "alertdialog");
      box.setAttribute("aria-label", source === "hub" ? "Request from Smart Hub" : "Request from phone");
      text.textContent = action === "search" ? (source === "hub" ? "Open Search from Smart Hub?" : "Open Search from your phone?") : "Switch to " + title + "?";
      yes.textContent = action === "play" ? "Play now" : "Open now";
      later.textContent = "Later";
      let release;
      function finish(accepted) {
        clearTimeout(timer);
        signal.removeEventListener("abort", cancel);
        if (release) release(); else win.removeEventListener("keydown", key, true);
        box.remove();
        if (previous && previous.isConnected && (!win.TVFocus || win.TVFocus.focusable(previous))) {
          if (win.TVFocus) win.TVFocus.focus(previous); else previous.focus({preventScroll: true});
        } else {
          const fallback = win.TVFocus?.exitLeft?.();
          if (fallback) win.TVFocus.focus(fallback);
        }
        resolve(accepted);
      }
      function cancel() { finish(false); }
      function key(event, name) {
        event.preventDefault();
        event.stopImmediatePropagation();
        if (event.repeat) return;
        const resolved = name || event.key;
        if (resolved === "Enter" || event.keyCode === 13) finish(doc.activeElement === yes);
        else if (["Escape", "Back", "Backspace", "BrowserBack"].includes(resolved) || [8, 27, 10009].includes(event.keyCode)) cancel();
        else if (["ArrowLeft", "ArrowRight", "Tab", "Left", "Right"].includes(resolved) || [9, 37, 39].includes(event.keyCode)) (doc.activeElement === yes ? later : yes).focus({preventScroll: true});
      }
      const timer = setTimeout(cancel, remaining);
      yes.onclick = () => finish(true);
      later.onclick = cancel;
      box.append(text, yes, later);
      doc.body.appendChild(box);
      later.focus();
      signal.addEventListener("abort", cancel, {once:true});
      release = win.TVNative?.input?.listen("prompt", key);
      if (!release) win.addEventListener("keydown", key, true);
    });
  }

  // Resolve on the selected catalog, never using addresses from a command.
  async function resolveItem(command, read, feed) {
    const match = catalogID.exec(command.media_id);
    if (!match) return null;
    const [, kind, id] = match;
    let path = "/v1/media/" + encodeURIComponent(command.media_id);
    if (kind === "episode") {
      if (!catalogID.test(command.parent_series_id) || !command.parent_series_id.startsWith("1:series:")) return null;
      // The episode response identifies its parent but only the series row carries the lock.
      const parentPath = "/v1/media/" + encodeURIComponent(command.parent_series_id);
      const parent = await read(parentPath);
      if (parent?.id !== command.parent_series_id || parent.provider_id !== 1 || parent.type !== "SERIES" ||
          parent.locked || parent.hidden || parent.active === false) return null;
      path = parentPath + "/episodes/" + encodeURIComponent(command.media_id);
    }
    const row = await read(path);
    if (!row || row.id !== command.media_id || row.provider_id !== 1 || row.locked || row.hidden || row.active === false) return null;
    if (kind === "episode" ? row.series_id !== command.parent_series_id || row.series_id !== "1:series:" + row.series_remote_id :
      row.type !== kind.toUpperCase() || String(row.remote_id) !== id) return null;
    const item = feed.identify({kind, id, catalogId:row.id, title:row.name || id, categoryId:row.category_remote_id,
      extension:row.container_extension, image:row.logo_url || row.image_url, duration:row.duration_ms,
      seriesId:row.series_remote_id, seriesTitle:row.series_name, season:row.season_number, number:row.episode_number,
      directUrl:row.stream_url});
    if (item && command.position_ms != null) {
      // The ordinary Play action reads profile activity's checkpoint in seconds.
      item.accountProgress = {position:command.position_ms / 1000, duration:(row.duration_ms || 0) / 1000, playedAt:Date.now(), completed:false};
    }
    return item;
  }

  function parseControl(control) {
    const eden = "http://samsung.com/appcontrol/operation/eden_resume";
    const search = "http://tizen.org/appcontrol/operation/search";
    if (![eden, search].includes(control?.operation) || !Array.isArray(control.data)) return null;
    const key = control.operation === eden ? "PAYLOAD" : "http://tizen.org/appcontrol/data/text";
    const fields = control.data.filter(row => row?.key === key);
    const values = fields.length === 1 && fields[0].value;
    if (!Array.isArray(values) || values.length !== 1 || typeof values[0] !== "string" || values[0].length > 4096) return null;
    if (key !== "PAYLOAD") {
      const query = values[0].trim();
      return query && Array.from(query).length <= 160 ? {type:"search", query} : null;
    }
    try {
      const outer = JSON.parse(values[0]);
      if (typeof outer?.values !== "string") return null;
      const tile = JSON.parse(outer.values);
      if (tile?.v !== 1) return null;
      if (tile.action === "continue" || tile.action === "openContinue") return {type:"continue"};
      if (!["resume","details"].includes(tile.action)) return null;
      const type = tile.action === "details" ? "details" : "play";
      if ("slot" in tile || "edition" in tile) {
        if (!Number.isSafeInteger(tile.slot) || tile.slot < 0 || tile.slot >= 12 ||
            !Number.isSafeInteger(tile.edition) || tile.edition <= 0) return null;
        return {type, edition:tile.edition, slot:tile.slot};
      }
      const id = tile.id, match = typeof id === "string" && catalogID.exec(id);
      if (!match || tile.kind !== match[1]) return null;
      const cmd = {type, media_id:id};
      if (tile.kind === "episode") {
        if (typeof tile.parent_series_id !== "string" || catalogID.exec(tile.parent_series_id)?.[1] !== "series") return null;
        cmd.parent_series_id = tile.parent_series_id;
      }
      return cmd;
    } catch (_) { return null; }
  }

  // The QN85D delivers a warm request on visibilitychange without firing
  // appcontrol. Ordinary icon launches supply operation/default.
  function appControls(win, target, openViewer) {
    let pending, timer, hiddenDelivery = false, resumed, last;
    function flush() {
      const receiver = target();
      if (!pending || win.document.hidden) return;
      if (!receiver) { openViewer?.(); return; }
      const request = pending;
      pending = null;
      if (!request.receiver || request.receiver === receiver) receiver.receive(request.command);
    }
    function read(fromResume) {
      let request;
      try { request = win.tizen.application.getCurrentApplication().getRequestedAppControl(); }
      catch (_) { return; }
      const command = parseControl(request?.appControl), signature = JSON.stringify(command);
      if (fromResume && !request?.callerAppId && signature === last) return;
      last = signature;
      if (!fromResume && resumed?.signature === signature && Date.now() <= resumed.until) { resumed = null; return; }
      resumed = fromResume && command ? {signature, until:Date.now() + 200} : null;
      pending = command && {command, receiver:target()};
      flush();
    }
    win.addEventListener("appcontrol", () => {
      clearTimeout(timer);
      hiddenDelivery = win.document.hidden;
      read(false);
    });
    win.document.addEventListener?.("visibilitychange", () => {
      clearTimeout(timer); resumed = null;
      if (win.document.hidden) { hiddenDelivery = false; return; }
      if (!hiddenDelivery) timer = setTimeout(() => read(true), 100);
      hiddenDelivery = false;
      flush();
    });
    read(false);
    return {flush, pending:() => !!pending, command:() => pending?.command};
  }

  function create({session, feed, storage, libraryRoot, library, player, store, search, reveal, notice, resolveTile, hubSettled, canRoute = () => true}) {
    const doc = libraryRoot.ownerDocument, win = doc.defaultView;
    let installation;
    try { installation = JSON.parse(storage.getItem("openiptv.tv.installation.v1")); } catch (_) {}
    const poll = !!feed && typeof installation === "string" && /^[a-zA-Z0-9][a-zA-Z0-9._:~-]{0,127}$/.test(installation);
    const base = "/v1/me/devices/" + installation;
    const viewer = session.status().profileId;
    const activation = poll && Array.from(root.crypto.getRandomValues(new Uint8Array(16)), b => b.toString(16).padStart(2,"0")).join("");
    const key = "openiptv.tv.remote.handled.v1/" + feed?.scope + "/" + feed?.providerId;
    let hub, queue = Promise.resolve();
    let handled = [], closed = false, away = false, running = false, controller, timer, heartbeat = 0, backoff = 1000;
    try {
      const saved = poll && JSON.parse(storage.getItem(key));
      if (Array.isArray(saved)) handled = saved.filter(x => x && commandID.test(x.id) && x.until > Date.now()).slice(-64);
    } catch (_) {}
    function active() {
      if (closed || away || doc.hidden) return false;
      const state = session.status();
      return !feed || state.signedIn && state.scope === feed.scope && (!feed.isCurrent || feed.isCurrent());
    }
    function remember(id, until) {
      handled = handled.filter(x => x.until > Date.now()).slice(-63);
      handled.push({id, until});
      try { storage.setItem(key, JSON.stringify(handled)); } catch (_) {}
    }
    async function handle(cmd, read, signal, source) {
      const expires = Date.parse(cmd.expires_at);
      const current = () => active() && !signal.aborted && Date.now() < expires && (source !== "hub" || canRoute());
      if (!current() || cmd.viewer_profile_id !== viewer || !(["play","details","search"].includes(cmd.type) || source === "hub" && ["continue","home"].includes(cmd.type))) return;
      let item, episodes;
      function unavailable() {
        if (source === "hub" && !player.isOpen()) {
          reveal();
          library.open("home");
        }
        notice("This title is unavailable.");
      }
      if (cmd.type === "search") {
        if (typeof cmd.query !== "string" || Array.from(cmd.query).length > 160) return;
      } else if (source === "hub" && (!feed || cmd.type === "home")) {
        unavailable(); return;
      } else if (cmd.type !== "continue") {
        try { item = feed && await resolveItem(cmd, read, feed); }
        catch (error) { if (error.status !== 404) throw error; }
        if (!current()) return;
        if (!item || (item.kind === "live" && (!root.TVLibrary.watchable(item) || store.isHidden(item)))) {
          unavailable(); return;
        }
        if (source === "hub" && cmd.type === "play" && ["movie", "episode"].includes(item.kind)) {
          // Both reads are scoped to the active viewer. Local activity still wins if newer.
          const progress = read("/v1/me/progress/" + encodeURIComponent(item.catalogId));
          const series = item.kind === "episode" && {kind:"series", id:item.seriesId, title:item.seriesTitle};
          const [checkpoint, queue] = await Promise.allSettled([progress, series && feed.episodes(series, true)]);
          if (!current()) return;
          const row = checkpoint.value;
          if (row?.media_id === item.catalogId && row.media_type === item.kind.toUpperCase() &&
              (!series || row.parent_series_id === cmd.parent_series_id) && Date.parse(row.played_at) > 0) {
            item.accountProgress = {position:row.removed ? 0 : row.position_ms / 1000,
              duration:row.duration_ms / 1000, completed:!row.removed && row.completed, playedAt:Date.parse(row.played_at)};
          }
          if (queue.value?.size) episodes = Array.from(queue.value.values()).sort((a,b) => a.season - b.season || a.number - b.number);
        }
      }
      if (player.isOpen()) {
        const yes = await confirmSwitch(doc, item?.title || "Continue watching", cmd.type, signal, expires - Date.now(), source);
        if (!yes || !current()) return;
        player.close();
      }
      if (!current()) return;
      reveal();
      if (cmd.type === "continue") { library.open("continue"); return; }
      if (cmd.type === "search") {
        search();
        const field = libraryRoot.querySelector(".lib-search input");
        if (field) { field.value = cmd.query; field.dispatchEvent(new win.Event("input", {bubbles:true})); }
        return;
      }
      // Reopen an existing Details frame so its cached edition/position cannot
      // override the exact title and optional checkpoint selected on the phone.
      if (source !== "hub" && libraryRoot.classList.contains("lib-type-detail")) library.open("search");
      library.showDetails(item, episodes, source === "hub");
      if (cmd.type === "play" && item.kind !== "series") {
        const primary = libraryRoot.querySelector(".lib-actions [data-lib-key=play]");
        if (primary) {
          // Details can replace its Play button while the lazy player loads.
          // Back survives those updates and disappears if the viewer navigates away.
          (libraryRoot.querySelector(".lib-page-head [data-lib-key=back]") || primary).focus();
          primary.click();
        }
      }
    }
    function dispatch(...args) {
      const result = queue.then(() => handle(...args));
      queue = result.catch(() => {});
      return result;
    }
    function receive(command) {
      if (command.slot != null) command = resolveTile?.(command) || {type:"home"};
      hub?.abort();
      hub = new AbortController();
      const signal = hub.signal;
      const read = path => session.catalog(path, {scope:feed.scope, providerId:feed.providerId, signal});
      return dispatch({...command, viewer_profile_id:viewer, expires_at:new Date(Date.now()+60000).toISOString()}, read, signal, "hub")
        .catch(() => { if (active() && !signal.aborted) notice("Couldn’t open this Smart Hub request."); })
        .finally(() => { if (!closed && hub.signal === signal) hubSettled?.(); });
    }
    async function tick() {
      if (running || !active()) return;
      running = true;
      controller = new AbortController();
      const signal = controller.signal;
      const read = (path, options) => session.catalog(path, Object.assign({scope:feed.scope, providerId:feed.providerId, signal}, options));
      let delay = 0;
      try {
        if (Date.now() >= heartbeat) {
          await read(base, {method:"PUT", body:{name:"Samsung TV · " + installation.slice(-4), platform:"tizen", session_id:activation, capabilities:["play","details","search"]}});
          heartbeat = Date.now() + 30000;
        }
        if (!active() || signal.aborted) return;
        const cmd = await read(base + "/commands?wait=15");
        if (!active() || signal.aborted) return;
        if (cmd && commandID.test(cmd.id)) {
          if (!handled.some(x => x.id === cmd.id)) {
            await dispatch(cmd, read, signal, "phone");
            if (!active() || signal.aborted) return;
            remember(cmd.id, Date.parse(cmd.expires_at));
          }
          await read(base + "/commands/" + cmd.id + "/ack", {method:"POST"});
        }
        backoff = 1000;
      } catch (error) {
        if (!signal.aborted) {
          if (error.status === 404) heartbeat = 0;
          delay = backoff;
          backoff = Math.min(30000, 2 * backoff);
        }
      } finally {
        running = false;
        controller = null;
        if (active()) timer = setTimeout(tick, delay);
      }
    }
    function changed() {
      clearTimeout(timer);
      heartbeat = 0;
      if (!active()) { hub?.abort(); controller?.abort(); }
      else if (poll && !running) timer = setTimeout(tick, 0);
    }
    function leave() { away = true; changed(); }
    function enter() { away = false; changed(); }
    doc.addEventListener("visibilitychange", changed);
    win.addEventListener("pagehide", leave);
    win.addEventListener("pageshow", enter);
    changed();
    return {receive, cancelRequest:() => hub?.abort(), close() {
      closed = true; changed();
      doc.removeEventListener("visibilitychange", changed);
      win.removeEventListener("pagehide", leave);
      win.removeEventListener("pageshow", enter);
    }};
  }
  const api = {create, appControls, parseControl};
  if (typeof module !== "undefined" && module.exports) module.exports = api;
  root.TVRemoteCommands = api;
})(typeof window !== "undefined" ? window : globalThis);
