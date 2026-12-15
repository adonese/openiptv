// Optional short-lived viewing observations. The strong /sync outbox has its own lifecycle.
(function (root) {
  "use strict";
  const endpoint = "/v1/me/viewing-context", age = 14 * 86400000;
  const mediaId = /^[1-9][0-9]{0,9}:(movie|episode|series|live):[0-9]{1,20}$/;
  const randomId = /^[a-f0-9]{32}$/;
  const fields = {
    stage_dwell: ["dwell_bucket"], details_exit: ["dwell_bucket", "exit_kind"],
    attempt_end: ["end_kind", "start_kind", "engaged_ms", "duration_ms", "had_stall", "did_seek"],
    episode_transition: ["from_media_id", "previous_session_id", "transition_kind"],
    live_segment_end: ["engaged_bucket", "exit_kind", "segment_ordinal"],
    rail_pass: ["visible_count", "passed_count"], search_outcome: ["result_count_band", "outcome"]
  };
  function create({session, storage, scope, providerId, providerRevision, active, uuid, installation, browseSession, target, onChange}) {
    const prefix = "openiptv.tv.viewing-context.v1/" + encodeURIComponent(JSON.stringify([scope, providerId]));
    const key = prefix + "/queue", intentKey = "openiptv.tv.viewing-context.v1/disable/" + encodeURIComponent(scope);
    function read(k) { try { return JSON.parse(storage.getItem(k)); } catch (_) { return null; } }
    function save(k, value) { try { storage.setItem(k, JSON.stringify(value)); } catch (_) {} }
    const saved = read(key);
    let queue = saved && saved.revision === providerRevision && Array.isArray(saved.events) ? saved.events.slice(-64) : [];
    let generation = saved?.generation || 0, disable = read(intentKey) === true;
    let advertised = false, enabled = false, verified = false, closed = false, busy = null, timer, delay = 1000;
    let enableGeneration = 0, capabilityEpoch = 0;
    const current = () => !closed && active();
    const state = () => ({available: advertised, ready: verified && !disable, clearing:disable, enabled: advertised && verified && enabled && !disable});
    const persist = () => save(key, {revision:providerRevision, generation, events:queue});
    const notify = () => { if (current()) onChange?.(); };
    function later(ms) {
      root.clearTimeout(timer);
      if (current() && advertised) timer = root.setTimeout(flush, ms);
    }
    function capability(version) {
      if (!current()) return;
      const next = version === 1;
      if (!next) {
        capabilityEpoch++;
        verified = enabled = false;
        queue = []; persist(); root.clearTimeout(timer);
      }
      advertised = next;
      if (next && !verified) later(0);
      notify();
    }
    function preference(on) {
      if (!current() || !advertised || (!verified && !disable)) return;
      if (!on) {
        disable = true; enableGeneration = 0; enabled = false; queue = [];
        save(intentKey, true); persist();
      } else if (!disable && verified) enableGeneration = generation;
      notify(); later(0);
    }
    function record(type, surface, item, data, link = {}) {
      if (!current() || !state().enabled || !fields[type] || !randomId.test(installation) || link.generation !== generation) return false;
      const media = item && target(item);
      if (item && !mediaId.test(media?.catalogId || "")) return false;
      const event = {event_type:type, surface, event_id:uuid(), event_at:new Date().toISOString(),
        installation_id:installation, session_id:link.session || browseSession, journey_id:link.journey || uuid()};
      if (media) event.media_id = media.catalogId;
      const rec = media?.recommendation;
      if (rec && rec.media_id === media.catalogId && /^item_[a-f0-9]{32}$/.test(rec.item_id) && /^delivery_[a-f0-9]{32}$/.test(rec.delivery_id)) {
        event.item_id = rec.item_id; event.delivery_id = rec.delivery_id;
      }
      if (randomId.test(link.interaction || "")) event.interaction_event_id = link.interaction;
      const shelf = link.section || "";
      if (/^(?:home-(?:profile-)?|discover-)(?:semantic_[0-9a-f]{32}|personalized|continuation|your_genres|diverse_popular|explore|continue|favorites|recent|because_you_watched|new_for_you|hidden_gems|continue_watching|movie|series|live)$/i.test(shelf)) {
        event.display_section_id = shelf;
        if (Number.isInteger(link.rank) && link.rank >= 0 && link.rank <= 1000) event.display_rank = link.rank;
      } else if (type === "rail_pass") return false;
      for (const field of fields[type]) if (data[field] !== undefined) event[field] = data[field];
      queue.push(event);
      if (queue.length > 64) queue.shift();
      persist();
      if (queue.length === 1) later(2500);
      return true;
    }
    const call = (method, body) => session.catalog(endpoint, {providerId, scope, method, body});
    async function send(batch, valid) {
      if (!valid() || disable || !batch.length) return;
      try { await call("POST", {generation, schema_version:1, client_family:"tizen", events:batch}); }
      catch (error) {
        if (!valid() || disable) return;
        if (error?.status === 409) {
          const current = await call("GET");
          if (!current.enabled || current.generation !== generation) throw error;
        } else if (![400,413,422].includes(error?.status)) throw error;
        // Quarantine only the rejected event. Delivery is idempotent if the
        // network fails after the server accepts either half of the batch.
        if (batch.length > 1) {
          const mid = Math.ceil(batch.length / 2);
          await send(batch.slice(0,mid),valid);
          await send(batch.slice(mid),valid);
          return;
        }
      }
      if (!valid()) return;
      const sent = new Set(batch.map(e => e.event_id));
      queue = queue.filter(e => !sent.has(e.event_id)); persist();
    }
    async function run() {
      const epoch = capabilityEpoch;
      const valid = () => current() && advertised && epoch === capabilityEpoch;
      if (!valid()) return;
      let wait = 0;
      try {
        let pref = await call("GET");
        if (!valid()) return;
        if (!Number.isSafeInteger(pref?.generation) || pref.generation < 1 || typeof pref.enabled !== "boolean") throw new Error();
        if (disable && pref.enabled) pref = await call("PUT", {enabled:false, generation:pref.generation});
        else if (enableGeneration && enableGeneration === pref.generation && !pref.enabled) {
          pref = await call("PUT", {enabled:true, generation:pref.generation});
        }
        if (!valid()) return;
        if (disable && !pref.enabled) { disable = false; save(intentKey, false); }
        enableGeneration = 0;
        if (pref.generation !== generation || !pref.enabled || disable) queue = [];
        generation = pref.generation; enabled = pref.enabled; verified = true;
        queue = queue.filter(e => Date.now() - Date.parse(e.event_at) <= age);
        persist(); notify();
        if (state().enabled && queue.length) {
          await send(queue.slice(0,16),valid);
        }
        delay = 1000;
      } catch (error) {
        if (!valid()) return;
        if (error?.status === 404) { capability(0); return; }
        if ([403,409].includes(error?.status)) { verified = false; queue = []; persist(); notify(); }
        wait = error?.status === 429 ? 3600000 : delay;
        delay = Math.min(delay * 2,60000);
      } finally {
        // Idle with consent verified: stay quiet. record() wakes the sender and the
        // server fences stale consent (409), so polling would only add requests.
        if (valid() && (wait || queue.length || disable || enableGeneration)) later(wait || 250);
      }
    }
    function flush() {
      if (!busy) busy = run().finally(() => { busy = null; });
      return busy;
    }
    function close() { closed = true; root.clearTimeout(timer); }
    return {capability, state, preference, record, flush, close,
      visit: () => state().enabled && current() ? {journey:uuid(), generation} : null};
  }
  // Observe only the rail reached by a single deliberate D-pad move. Rebinding,
  // overlays, route changes and automatic focus restoration cancel the dwell.
  function watchRails(host, viewing, foreground, home) {
    if (!root.IntersectionObserver) return () => {};
    const doc = host.ownerDocument, dwelled = new Set(), seen = new Map(), passed = new Set(), settled = new Set();
    let track, section, stage, focused, link, item, since, focusSince, move, keyTimer, visit;
    const visible = new Map();
    const available = () => viewing.state().enabled && !doc.hidden && !host.hidden && foreground() &&
      !doc.querySelector("dialog[open],.lib-sheet");
    const keyOf = node => node?.tvItem?.recommendation?.item_id || node?.tvItem?.catalogId;
    function reportDwell() {
      if (home && since && focused?.tvItem === item && available() && Date.now()-since >= 3000 &&
          dwelled.size < 10 && item.catalogId && !dwelled.has(item.catalogId)) {
        if (viewing.record("stage_dwell","home_stage",item,{dwell_bucket:Date.now()-since >= 10000 ? "10s_plus" : "3_9s"},link))
          dwelled.add(item.catalogId);
      }
      since = 0;
    }
    function flush() {
      if (passed.size && available()) viewing.record("rail_pass","home_rail",null,
        {visible_count:seen.size, passed_count:passed.size},{...visit, section});
      seen.clear(); passed.clear(); settled.clear();
    }
    const observer = new root.IntersectionObserver(entries => {
      for (const entry of entries) {
        if (entry.target !== stage && !track?.contains(entry.target)) continue;
        if (entry.intersectionRatio >= .5) visible.set(entry.target,{at:Date.now(), key:keyOf(entry.target)});
        else visible.delete(entry.target);
      }
      if (!focused || !visible.has(focused) || !visible.has(stage) || !available()) since = 0;
      else if (!since) since = Date.now();
    },{threshold:[0,.5]});
    function cancel() {
      since = 0; focused = null; move = null; observer.disconnect(); visible.clear();
      seen.clear(); passed.clear(); settled.clear(); track = null;
    }
    const arrows = {37:"ArrowLeft",38:"ArrowUp",39:"ArrowRight",40:"ArrowDown"};
    function key(event) {
      const direction = arrows[event.keyCode] || event.key;
      if (!["ArrowUp","ArrowDown","ArrowLeft","ArrowRight"].includes(direction) || !available()) return;
      if (event.repeat) { since = 0; focused = null; move = null; return; }
      move = {event, direction};
      root.clearTimeout(keyTimer); keyTimer = root.setTimeout(() => {move = null;},0);
    }
    function focus(event) {
      const node = event.target, next = node.closest?.(".lib-track");
      if (!move || move.event.eventPhase === Event.NONE || !available() || !next || !node.tvContextSection || !node.tvItem?.catalogId) {
        cancel(); return;
      }
      const dir = move.direction; move = null;
      reportDwell();
      const children = Array.from(next.children);
      if (next !== track) {
        flush(); observer.disconnect(); visible.clear(); track = next; section = node.tvContextSection;
        visit = viewing.visit(); stage = home && host.querySelector(".lib-stage");
        if (stage) observer.observe(stage);
        for (const card of children) if (card.tvItem) observer.observe(card);
      } else if (dir === "ArrowLeft" || dir === "ArrowRight") {
        const previous = children.indexOf(focused), index = children.indexOf(node);
        if (focused?.tvItem === item && Date.now()-focusSince >= 1000) settled.add(keyOf(focused));
        for (const [card, sample] of visible) {
          if (!sample.key || sample.key !== keyOf(card) || Date.now()-sample.at < 1000 || !card.tvItem?.recommendation) continue;
          if (seen.size >= 1000 && !seen.has(sample.key)) continue;
          seen.set(sample.key,true);
          const rank = children.indexOf(card);
          if (rank >= 0 && rank !== index && previous >= 0 && (dir === "ArrowRight" ? rank < index : rank > index) &&
              !settled.has(sample.key)) passed.add(sample.key);
        }
      }
      focused = node; item = node.tvItem; focusSince = Date.now();
      link = {...viewing.visit(), section, rank:children.indexOf(node)};
      node.tvVisit = {...link, media:item.catalogId};
      since = visible.has(node) && visible.has(stage) ? focusSince : 0;
    }
    function blur(event) {
      if (track && !track.contains(event.relatedTarget)) { reportDwell(); flush(); const pending = move; cancel(); move = pending; }
    }
    // Window capture precedes the shell's document capture handler, which moves
    // focus synchronously. eventPhase returns to zero before later focus restores.
    root.addEventListener("keydown",key,true); host.addEventListener("focusin",focus);
    host.addEventListener("focusout",blur); doc.addEventListener("visibilitychange",cancel);
    return () => {
      flush(); cancel(); root.clearTimeout(keyTimer); root.removeEventListener("keydown",key,true);
      host.removeEventListener("focusin",focus); host.removeEventListener("focusout",blur);
      doc.removeEventListener("visibilitychange",cancel);
    };
  }
  root.TVViewingContext = {create, watchRails};
})(window);
