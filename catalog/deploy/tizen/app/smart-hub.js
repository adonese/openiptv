/* Samsung's launcher gets display data. Only the widget can resolve a tile's
 * position in a particular viewer's local snapshot into a catalog request. */
(function (root) {
  "use strict";
  const key = "openiptv.tv.preview.v1", interval = 15 * 60000, limit = 6;
  const fallback = globalThis.TV_SERVICES?.artworkURL || "";
  const idPattern = /^[a-zA-Z0-9._:~-]{1,256}$/;
  function poster(value) {
    const match = typeof value === "string" &&
      /^https?:\/\/image\.tmdb\.org\/t\/p\/(?:original|w[\w-]{1,32})\/([a-zA-Z0-9_-]{1,80}\.(?:jpg|png))$/.exec(value);
    return match ? "https://image.tmdb.org/t/p/w780/" + match[1] : "";
  }
  function shape(sections, edition) {
    const routes = [], seen = new Set();
    const resume = {title:"Continue watching", tiles:[]}, picks = {title:"For you", tiles:[]};
    function add(item, row) {
      if (row.tiles.length >= limit || !["movie","series","episode"].includes(item?.kind) ||
          typeof item.id !== "string" || !idPattern.test(item.id) || item.catalogId !== "1:" + item.kind + ":" + item.id || seen.has(item.catalogId)) return;
      const episode = item.kind === "episode";
      if (episode && (typeof item.seriesId !== "string" || !idPattern.test(item.seriesId))) return;
      const title = (episode && item.seriesTitle) || item.displayTitle || item.title;
      if (typeof title !== "string" || !title.trim() || /:\/\/|[\x00-\x1f]|\b(?:password|token|api_key)=/i.test(title)) return;
      const play = row === resume && item.kind !== "series";
      const route = {type:play ? "play" : "details", media_id:item.catalogId};
      if (episode) route.parent_series_id = "1:series:" + item.seriesId;
      const image = poster(item.backdrop) || poster(item.image) || fallback;
      const tile = {title:title.trim().slice(0,110), image_url:image,
        image_ratio:"16by9", is_playable:play,
        action_data:JSON.stringify({v:1, action:play ? "resume" : "details", edition, slot:routes.length})};
      if (episode && Number.isSafeInteger(item.season) && Number.isSafeInteger(item.number)) {
        tile.subtitle = "S" + item.season + " · E" + item.number;
      }
      seen.add(item.catalogId);
      row.tiles.push(tile);
      routes.push(route);
    }
    // Reserve duplicates for Continue watching. Preserve feed rank within each shelf.
    for (const section of sections) {
      for (const item of section.items) {
        if (section.continuation || item.isContinuation) add(item, resume);
        if (resume.tiles.length === limit) break;
      }
      if (resume.tiles.length === limit) break;
    }
    const top = sections.find(section => section.id.toLowerCase() === "for_you");
    for (const section of top ? [top, ...sections.filter(s => s !== top)] : sections) {
      if (section.continuation) continue;
      for (const item of section.items) {
        if (!item.isContinuation) add(item, picks);
        if (picks.tiles.length === limit) break;
      }
      if (picks.tiles.length === limit) break;
    }
    return {data:{sections:[resume,picks].filter(row => row.tiles.length)}, routes};
  }

  function send(tizen, data) {
    return new Promise((resolve,reject) => {
      const timeout = setTimeout(() => reject(new Error("Preview service timed out")), 10000);
      const finish = ok => { clearTimeout(timeout); if (ok) resolve(); else reject(new Error("Preview update failed")); };
      try {
        const field = new tizen.ApplicationControlData("preview", [JSON.stringify(data)]);
        const request = new tizen.ApplicationControl("http://tizen.org/appcontrol/operation/pick", null, "application/json", null, [field]);
        tizen.application.launchAppControl(request, "OpenTVDev1.service", null, () => finish(false), {
          onsuccess:rows => finish(rows.some(r => r.key === "preview" && r.value[0] === "applied")),
          onfailure:() => finish(false)
        });
      } catch (_) { finish(false); }
    });
  }

  function create(storage, publish, now = Date.now) {
    let saved, binding, queued, sending, timer, retryAt = 0, force = false, replay = false;
    const retryDelays = [30000, 120000, 600000, interval];
    let failures = 0;
    let readTimer, lastRead = 0, dirty = false;
    try { saved = JSON.parse(storage.getItem(key)); } catch (_) {}
    if (!Number.isSafeInteger(saved?.edition) || !Array.isArray(saved?.data?.sections) || !Array.isArray(saved?.routes)) saved = null;
    function persist() {
      try { storage.setItem(key, JSON.stringify(saved)); return true; } catch (_) { return false; }
    }
    function schedule(ms) { clearTimeout(timer); timer = setTimeout(flush, ms); }
    function flush() {
      clearTimeout(timer);
      if (sending) return;
      if (retryAt > now()) { schedule(retryAt - now()); return; }
      if (queued && !(saved && !saved.scope && !saved.applied)) {
        const wait = (saved?.applied || 0) + interval - now();
        if (!force && wait > 0) {
          if (!replay) { schedule(wait); return; }
          // Reapply the same snapshot after a wake. Keep the new feed rate-limited.
        } else {
          // The launcher may still display the acknowledged edition while it applies
          // this one. A replacement for a failed write keeps the same acknowledged map.
          if (matches(binding) && saved.scope === queued.scope) {
            queued.previous = saved.applied ? {edition:saved.edition, routes:saved.routes} : saved.previous;
          }
          saved = queued; queued = null;
        }
      }
      if (!queued) force = false;
      if (!saved || (saved.applied && !replay)) return;
      const update = saved;
      replay = false;
      // Make resolution durable before exposing titles. Always permit a privacy clear.
      if (!persist() && update.routes.length) { reset(); return; }
      sending = update;
      publish(update.data).then(() => {
        if (saved !== update) return;
        failures = retryAt = 0;
        if (!saved.applied) { saved.applied = now(); persist(); }
      }, () => {
        if (saved !== update) return;
        if (!failures) console.warn("Smart Hub Preview update failed. Retrying with backoff.");
        retryAt = now() + retryDelays[Math.min(failures, retryDelays.length - 1)];
        failures = Math.min(failures + 1, retryDelays.length);
        replay = true;
      })
        .finally(() => {
          if (sending === update) { sending = null; flush(); }
        });
    }
    function nextEdition() { return Math.max(now(), (saved?.edition || 0) + 1); }
    function reset() {
      queued = null; retryAt = 0; force = true; replay = false;
      // Hand the clear to the OS immediately, even if the widget is about to
      // suspend while an older service reply is on its way.
      sending = null;
      saved = {edition:nextEdition(), scope:null, routes:[], data:{sections:[]}, applied:0};
      persist(); flush();
    }
    function matches(feed) {
      return !!feed && saved?.scope === feed.scope && saved.provider === feed.providerId && saved.revision === feed.providerRevision;
    }
    function readHome(onClose = false) {
      clearTimeout(readTimer);
      if (!binding?.home || !binding.isCurrent()) return;
      lastRead = now(); dirty = false;
      // Home and Preview share the same conditional read and in-flight promise.
      const feed = binding;
      feed.home().then(() => {
        if (onClose && binding === feed && queued) { force = true; flush(); }
      }, () => {});
    }
    function bind(feed) {
      binding?.onHomeChanged(null);
      clearTimeout(readTimer);
      queued = null;
      binding = feed;
      lastRead = matches(feed) ? saved.applied : 0;
      dirty = false;
      if (!matches(feed) && (!saved || saved.scope)) reset();
      else flush();
      feed?.onHomeChanged(sections => {
        if (binding !== feed || !feed.isCurrent()) return;
        lastRead = now(); dirty = false; clearTimeout(readTimer);
        const sameOwner = matches(feed);
        const edition = sameOwner ? saved.edition : nextEdition();
        let snapshot = shape(sections, edition);
        if (sameOwner && JSON.stringify(snapshot.data) === JSON.stringify(saved.data) &&
            JSON.stringify(snapshot.routes) === JSON.stringify(saved.routes)) { queued = null; return; }
        const next = sameOwner ? nextEdition() : edition;
        if (sameOwner) snapshot = shape(sections, next);
        queued = {...snapshot, edition:next, scope:feed.scope,
          provider:feed.providerId, revision:feed.providerRevision, applied:0};
        if (!sameOwner) force = true;
        flush();
      }, () => {
        dirty = true;
        clearTimeout(readTimer);
        readTimer = setTimeout(readHome, Math.max(0, lastRead + interval - now()));
      });
      // The viewer can return directly to a movie or Search without visiting Home.
      if (feed?.home && now() - lastRead >= interval) readTimer = setTimeout(readHome, 100);
    }
    function routeFor(cmd) {
      const edition = cmd.edition === saved.edition ? saved : saved.previous;
      const route = edition && edition.edition === cmd.edition && edition.routes?.[cmd.slot];
      return route?.type === cmd.type ? route : null;
    }
    function resolve(cmd, feed) { return matches(feed) ? routeFor(cmd) : null; }
    function authorized(state) {
      return state?.signedIn && saved?.scope === state.scope &&
        state.providers.some(p => p.id === saved.provider && p.revision === saved.revision);
    }
    function refresh(state) {
      if (!saved || sending === saved) return;
      if (saved.scope && !authorized(state)) return;
      replay = true;
      // A wake may have dropped the launcher's copy. Reapply the last snapshot
      // while a changed feed keeps its normal rate limit.
      flush();
    }
    return {bind, resolve, refresh, closePage() {
      force = true; flush();
      if (dirty || now() - lastRead >= interval) readHome(true);
    },
      viewer(state) {
        if (saved?.scope && !authorized(state) || binding && binding.scope !== state.scope) bind(null);
      },
      owns(cmd, state) {
        return !!cmd && authorized(state) && !!routeFor(cmd);
      }};
  }
  const api = {shape, create, send};
  if (typeof module !== "undefined" && module.exports) module.exports = api;
  if (root) root.TVSmartHub = api;
})(typeof window === "undefined" ? null : window);
