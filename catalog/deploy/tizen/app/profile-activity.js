// The account catalog accepts immutable mutation IDs at POST /v1/me/sync.
// Keep a separate durable queue for each authenticated viewer and managed provider.
(function (root) {
  "use strict";
  const state = typeof module !== "undefined" && module.exports ? require("./state.js") : root.TVState;
  const kinds = {progress: "progress", favorite: "favorites", subtitle_preference: "subtitle_preferences", recommendation_event: "recommendation_events"};
  const LIMIT = 256, BATCH = 32, MAX_AGE = 30 * 86400000;
  const permanent = [400, 404, 409, 410, 413, 422];
  const ratings = ["not_my_thing", "liked_it", "loved_it", "clear_rating"];
  // Where a rating was given (interactions.go contentRatingSurfaces), so the recommender
  // can weigh a mid-watch verdict apart from one given at the end or in Details.
  const surfaces = ["details", "player_pause", "player_end"];
  const explicit = new Set([...ratings, "more_like_this", "not_interested", "undo_feedback"]);
  const owners = new Map();
  function uuid() {
    return Array.from(root.crypto.getRandomValues(new Uint8Array(16)), n => n.toString(16).padStart(2, "0")).join("");
  }
  function validId(id, limit = 256) {
    return typeof id === "string" && id.length <= limit && /^[a-zA-Z0-9][a-zA-Z0-9._:~-]*$/.test(id);
  }
  function read(storage, key) {
    try { return JSON.parse(storage.getItem(key)); } catch (_) { return null; }
  }
  function installation(storage) {
    const key = "openiptv.tv.installation.v1";
    let id = read(storage, key);
    if (!validId(id, 128)) {
      id = uuid();
      try { storage.setItem(key, JSON.stringify(id)); } catch (_) {}
    }
    return id;
  }
  function remember(map, key, value) {
    map.delete(key);
    map.set(key, value);
    if (map.size > LIMIT) map.delete(map.keys().next().value);
  }

  function create({session, storage, scope, providerId, providerRevision, isCurrent, identify, onSyncError, fetchFavorites, onContextChange}) {
    if (!scope || !providerId || session.status().scope !== scope) throw new Error("Select a signed-in viewer.");
    const prefix = "openiptv.tv.outbox.v1/" + encodeURIComponent(JSON.stringify([scope, providerId])) + "/";
    const owner = {}, queue = new Map(), recent = new Map(), exposed = new Map();
    const listeners = new Set();
    const feedbackKey = prefix.replace("outbox.v1", "feedback.v1") + (providerRevision ?? "default") + "/choices";
    const saved = read(storage, feedbackKey);
    // Store only identifiers and verdicts. Never persist artwork, stream URLs or credentials here.
    const committed = new Map(Array.isArray(saved) ? saved.filter(pair => Array.isArray(pair) && pair[1]?.id).slice(-LIMIT) : []);
    const remoteRatings = new Map(), ratingReads = new Map();
    const verifiedCopies = new Map();
    let cachedVerdicts = null;
    function changed(row, status, ack) {
      const type = row.wire.event_type;
      if (explicit.has(type)) cachedVerdicts = null;
      const strong = explicit.has(type) || type === "completion" || row.refreshHome || row.kind === "favorite" ||
        row.kind === "progress" && (row.wire.completed || row.wire.operation === "REMOVE");
      for (const listener of listeners) {
        try { listener({type, kind: row.kind, eventId: row.wire.event_id, status, strong, ack}); }
        catch (_) { root.console?.warn("A profile activity view could not refresh."); }
      }
    }
    const installId = installation(storage), browseSession = uuid();
    let lastTime = 0, timer = null, due = 0, sending = null, retryDelay = 0, retryAt = 0;
    let storageNotice = false;
    owners.set(prefix, owner);
    const active = () => owners.get(prefix) === owner && session.status().scope === scope && (!isCurrent || isCurrent());
    const viewing = root.TVViewingContext?.create({session, storage, scope, providerId, providerRevision,
      active, uuid, installation:installId, browseSession, target, onChange:onContextChange});
    const notify = message => { if (onSyncError && active()) onSyncError(message); };
    const keyFor = slot => prefix + encodeURIComponent(slot);

    function discard(slot, row) {
      if (queue.get(slot) === row) queue.delete(slot);
      const stored = read(storage, keyFor(slot));
      if (stored && stored.wire && stored.wire.event_id === row.wire.event_id) {
        try { storage.removeItem(keyFor(slot)); } catch (_) {}
      }
    }
    function load() {
      try {
        for (let i = storage.length - 1; i >= 0; i--) {
          const key = storage.key(i);
          if (!key || !key.startsWith(prefix)) continue;
          const row = read(storage, key);
          if (!row || !Object.prototype.hasOwnProperty.call(kinds, row.kind) || !row.wire || !validId(row.wire.event_id, 128) ||
              !Number.isFinite(row.at) || Date.now() - row.at > MAX_AGE ||
              (row.providerRevision != null && providerRevision != null && row.providerRevision !== providerRevision)) {
            storage.removeItem(key);
            continue;
          }
          const slot = decodeURIComponent(key.slice(prefix.length));
          queue.set(slot, row);
          lastTime = Math.max(lastTime, row.at);
        }
      } catch (_) {}
    }
    function target(item) {
      if (!active() || !item || (item.accountScope && item.accountScope !== scope) ||
          (item.accountProviderId && item.accountProviderId !== providerId)) return null;
      const mapped = identify ? identify(item) : item;
      return mapped && mapped.accountScope === scope && mapped.accountProviderId === providerId && validId(mapped.catalogId) ? mapped : null;
    }
    function schedule(delay) {
      if (!active() || sending || !queue.size) return;
      const when = Math.max(Date.now() + delay, retryAt);
      if (timer !== null && due <= when) return;
      root.clearTimeout(timer);
      due = when;
      timer = root.setTimeout(() => { timer = null; flush(); }, Math.max(0, when - Date.now()));
    }
    function trim() {
      // A scroll through Home must not displace an explicit save or playback checkpoint.
      const rank = row => {
        const type = row.wire.event_type;
        if (explicit.has(type) || type === "completion" || type === "playback_failure" || row.kind === "favorite" || row.kind === "subtitle_preference") return 4;
        if (row.kind === "progress" || type === "qualified_play") return 3;
        return type === "recommendation_exposure" ? 0 : 1;
      };
      const rows = Array.from(queue).sort((a, b) => rank(a[1]) - rank(b[1]) || a[1].at - b[1].at);
      for (const [slot, row] of rows.slice(0, Math.max(0, rows.length - LIMIT))) {
        discard(slot, row);
        changed(row, "dropped");
      }
    }
    function enqueue(kind, fields, slot, delay) {
      if (!active()) return false;
      const at = lastTime = Math.max(Date.now(), lastTime + 1);
      const wire = Object.assign({event_id: uuid()}, fields);
      wire[kind === "progress" ? "played_at" : kind === "subtitle_preference" ? "changed_at" : "event_at"] = new Date(at).toISOString();
      const row = {kind, at, wire, providerRevision};
      if (kind === "progress" && (!recent.has(slot) || queue.get(slot)?.refreshHome)) row.refreshHome = true;
      slot = slot || wire.event_id;
      queue.set(slot, row);
      try { storage.setItem(keyFor(slot), JSON.stringify(row)); }
      catch (_) {
        if (!storageNotice) notify("Device storage is full. Profile updates will retry while the app is open.");
        storageNotice = true;
      }
      if (queue.size > LIMIT) trim();
      if (queue.get(slot) !== row) return false;
      changed(row, "queued");
      schedule(delay);
      return wire.event_id;
    }
    async function send(batch) {
      if (!active() || !batch.length) return;
      const body = {};
      for (const [, row] of batch) {
        const group = kinds[row.kind];
        if (!body[group]) body[group] = [];
        body[group].push(row.wire);
      }
      let response;
      try { response = await session.catalog("/v1/me/sync", {method: "POST", body, scope, providerId}); }
      catch (error) {
        if (!active()) return;
        if (!permanent.includes(error.status)) throw error;
        // One removed catalog item can reject a whole batch at preflight.
        if (batch.length > 1) {
          const mid = Math.ceil(batch.length / 2);
          await send(batch.slice(0, mid)); await send(batch.slice(mid));
        } else if (error.status === 400 && batch[0][1].wire.surface) {
          // A catalog from before rating surfaces rejects the field: keep the rating without it.
          delete batch[0][1].wire.surface;
          try { storage.setItem(keyFor(batch[0][0]), JSON.stringify(batch[0][1])); } catch (_) {}
          await send(batch);
        } else {
          discard(batch[0][0], batch[0][1]);
          changed(batch[0][1], "rejected");
          notify("The catalog could not apply an update for this title.");
        }
        return;
      }
      if (!active()) return;
      const expected = new Map(batch.map(([, row]) => [row.wire.event_id, row.kind]));
      if (!response || !Array.isArray(response.results)) throw new Error("Missing profile acknowledgment.");
      for (const ack of response.results) {
        if (!ack || ack.accepted !== true || expected.get(ack.event_id) !== ack.kind || !expected.delete(ack.event_id)) {
          throw new Error("Invalid profile acknowledgment.");
        }
      }
      if (expected.size) throw new Error("Incomplete profile acknowledgment.");
      const receipts = new Map(response.results.map(ack => [ack.event_id, ack]));
      for (const [slot, row] of batch) {
        const ack = receipts.get(row.wire.event_id);
        if (explicit.has(row.wire.event_type) && (ack.state_applied !== false || row.wire.event_type === "undo_feedback")) {
          applyVerdict(committed, row, Date.now());
          saveVerdicts();
        }
        discard(slot, row);
        changed(row, "accepted", ack);
      }
    }
    function flush({respectBackoff = false} = {}) {
      if (!active() || !queue.size || (respectBackoff && Date.now() < retryAt)) return Promise.resolve(false);
      if (sending) return sending;
      root.clearTimeout(timer);
      timer = null;
      const batch = Array.from(queue).sort((a, b) => a[1].at - b[1].at).slice(0, BATCH);
      sending = Promise.resolve().then(() => send(batch)).then(() => {
        retryAt = retryDelay = 0;
        return true;
      }).catch(() => {
        retryDelay = Math.min(retryDelay ? retryDelay * 2 : 5000, 300000);
        retryAt = Date.now() + retryDelay;
        return false;
      }).finally(() => { sending = null; schedule(0); });
      return sending;
    }

    function progress(item, p) {
      const media = target(item);
      if (!media || (media.kind !== "movie" && media.kind !== "episode") || !p) return false;
      const duration = Math.round((Number(p.duration) || 0) * 1000);
      const position = Math.round((Number(p.position) || 0) * 1000);
      if (!Number.isSafeInteger(duration) || !Number.isSafeInteger(position) || duration < 0 || position < 0) return false;
      const completed = state.finished(p, item.segments);
      const removed = !completed && !position;
      const slot = "progress/" + media.catalogId;
      const fields = {media_id: media.catalogId, operation: removed ? "REMOVE" : "UPSERT"};
      if (!removed) Object.assign(fields, {duration_ms: duration, position_ms: duration ? Math.min(position, duration) : position, completed});
      const signature = JSON.stringify(fields);
      const previous = recent.get(slot);
      if (previous && previous.value === signature) return false;
      const queued = enqueue("progress", fields, slot, removed || completed ? 250 : 15000);
      if (queued) remember(recent, slot, {value: signature, at: lastTime});
      return !!queued;
    }
    function favorite(item, enabled) {
      const media = target(item);
      if (!media || media.kind === "episode") return false;
      const slot = "favorite/" + media.catalogId;
      const previous = recent.get(slot);
      if (previous && previous.value === !!enabled) return false;
      const queued = enqueue("favorite", {media_id: media.catalogId, operation: enabled ? "UPSERT" : "REMOVE",
        installation_id: installId, session_id: browseSession}, slot, 250);
      if (queued) remember(recent, slot, {value: !!enabled, at: lastTime});
      return !!queued;
    }
    function queueSubtitle(id, selection, delayMs) {
      if (typeof id !== "string" || !id || id.length > 512 || /[\x00-\x1f\x7f/]/.test(id)) return false;
      return enqueue("subtitle_preference", {media_id:id, operation:"UPSERT", selection, delay_ms:delayMs},
        "subtitle/" + id, 250);
    }
    function pendingSubtitle(id) {
      return active() && queue.get("subtitle/" + id)?.wire;
    }
    function attribution(item, origin) {
      if (!origin || !origin.recommendation || (item.catalogId !== origin.catalogId &&
        !(origin.kind === "series" && item.kind === "episode" && String(item.seriesId) === String(origin.id)))) return {};
      const rec = origin.recommendation;
      if (rec.media_id !== origin.catalogId || !validId(rec.item_id, 128) || !validId(rec.delivery_id, 128)) return {};
      const fields = {};
      for (const name of ["item_id", "delivery_id", "snapshot_id", "model_version", "section_id", "canonical_work_id", "offer_id"]) {
        if (validId(rec[name], name === "offer_id" || name === "canonical_work_id" ? 256 : 128)) fields[name] = rec[name];
      }
      for (const name of ["row_index", "rank"]) if (Number.isInteger(rec[name]) && rec[name] >= 0 && rec[name] <= 1000) fields[name] = rec[name];
      return fields;
    }
    function interaction(type, media, fields, sessionId, extra, slot) {
      return enqueue("recommendation_event", Object.assign({}, fields, extra, {
        event_type: type, media_id: media.catalogId, installation_id: installId, session_id: sessionId
      }), slot, 500);
    }
    function exposure(item) {
      const media = target(item);
      if (!media) return false;
      const fields = attribution(media, media);
      if (!fields.delivery_id) return false;
      const key = JSON.stringify([fields.delivery_id, fields.item_id]);
      if (exposed.has(key)) return false;
      remember(exposed, key, true);
      return !!interaction("recommendation_exposure", media, fields, browseSession);
    }
    function details(item, origin, fromSearch) {
      const media = target(item);
      return media && interaction(fromSearch ? "search_selection" : "details_open", media, attribution(media, origin ? target(origin) : media), browseSession);
    }
    function rate(item, rating, origin, surface) {
      const media = target(item);
      if (!media || !["movie", "series"].includes(media.kind) || !ratings.includes(rating)) return false;
      const current = verdict(media);
      if (current?.type === rating && queue.has(current.id)) return false;
      return !!interaction(rating, media, attribution(media, origin ? target(origin) : media), browseSession,
        surfaces.includes(surface) ? {surface} : undefined);
    }
    function saveVerdicts() {
      try { storage.setItem(feedbackKey, JSON.stringify(Array.from(committed))); } catch (_) {}
    }
    function applyVerdict(map, row, acceptedAt) {
      const w = row.wire, hide = w.event_type === "not_interested" || w.event_type === "undo_feedback";
      const work = w.canonical_work_id || Array.from(map.values()).find(value => value.media === w.media_id && value.work)?.work;
      const key = (hide ? "hide/" : "taste/") + (work || w.media_id);
      const old = map.get(key);
      if (old && row.at < old.at) return;
      if (w.event_type === "undo_feedback") {
        if (old && old.id === w.undo_event_id) map.delete(key);
        return;
      }
      remember(map, key, {id: w.event_id, type: w.event_type, at: row.at, media: w.media_id,
        work, subjectWork: w.canonical_work_id, offer: w.offer_id, acceptedAt});
    }
    function verdicts() {
      if (cachedVerdicts) return cachedVerdicts;
      const state = new Map(committed);
      for (const row of Array.from(queue.values()).filter(r => explicit.has(r.wire.event_type)).sort((a,b) => a.at - b.at)) {
        applyVerdict(state, row);
      }
      cachedVerdicts = Array.from(state.values()).sort((a,b) => b.at - a.at);
      return cachedVerdicts;
    }
    function verdict(item) {
      const media = target(item);
      return media && verdicts().find(v => v.media === media.catalogId ||
        (v.work && v.work === media.recommendation?.canonical_work_id));
    }
    // Keep remote taste separate from the feedback outbox. Reading another
    // device's rating must never create an event or change attribution.
    function rememberRating(id, row) {
      if (!active() || !validId(id) || !row) return;
      const at = Date.parse(row.rated_at);
      if (ratings.includes(row.rating) && Number.isFinite(at) && !(remoteRatings.get(id)?.at > at)) {
        remember(remoteRatings, id, {at, type:row.rating});
      }
      remember(ratingReads, id, Date.now());
    }
    function lastRating(item) {
      const media = target(item);
      if (!media) return "";
      const ids = verifiedCopies.get(media.catalogId)?.ids || new Set([media.catalogId, ...(media.work?.roots || [])]);
      const local = verdicts().find(v => ratings.includes(v.type) &&
        (ids.has(v.media) || v.work && v.work === media.recommendation?.canonical_work_id));
      if (local && queue.has(local.id)) return local.type;
      let latest = local;
      for (const id of ids) {
        const saved = remoteRatings.get(id);
        if (saved && (!latest || saved.at > latest.at)) latest = saved;
      }
      return latest?.type || "";
    }
    async function refreshRating(item) {
      const media = target(item);
      if (!media || !["series", "movie"].includes(media.kind)) return false;
      const id = media.catalogId;
      if (Date.now() - (ratingReads.get(id) || 0) < 15000) return false;
      try {
        const row = await session.catalog("/v1/me/vod-preferences/" + encodeURIComponent(id) + "?fields=rating", {scope, providerId});
        if (!active() || row?.media_id !== id) return false;
        const old = lastRating(media);
        rememberRating(id, row);
        return lastRating(media) !== old;
      } catch (_) { return false; }
    }
    function suppressed(item) {
      const v = verdict(item);
      return !!v && !v.confirmed && (v.type === "not_interested" || v.type === "not_my_thing");
    }
    function confirmHome(sections) {
      // Once an authoritative read omits a suppressed work, later server snapshots own it.
      const ids = new Set();
      for (const row of sections) if (!row.continuation) for (const item of row.items) {
        if (!item.isContinuation) {
          ids.add(item.catalogId);
          if (item.recommendation?.canonical_work_id) ids.add(item.recommendation.canonical_work_id);
        }
      }
      let dirty = false;
      for (const [key, v] of committed) {
        if (v.type !== "not_my_thing" && v.type !== "not_interested") continue;
        const present = ids.has(v.media) || ids.has(v.work);
        // Another device may supersede a hide before this TV ever observes the omission.
        if (present && (v.confirmed || Date.now() - (v.acceptedAt || v.at) >= 30000)) {
          if (v.type === "not_interested") committed.delete(key);
          else if (v.confirmed) continue;
          v.confirmed = true;
          dirty = true;
        } else if (!present && !v.confirmed) {
          v.confirmed = true;
          dirty = true;
        }
      }
      if (dirty) { cachedVerdicts = null; saveVerdicts(); }
    }
    function feedback(item, action) {
      const media = target(item);
      if (!media || !["not_interested", "more_like_this"].includes(action) || !media.allowedActions?.includes(action.toUpperCase())) return false;
      const previous = verdict(media);
      if (previous?.type === action && (queue.has(previous.id) ||
          (action === "not_interested" && !previous.confirmed))) return false;
      return interaction(action, media, attribution(media, media), browseSession);
    }
    function lastHide() {
      if (!active()) return null;
      const states = verdicts();
      return states.find(v => v.type === "not_interested" && !states.some(other => other.at > v.at &&
        (other.media === v.media || (v.work && other.work === v.work)))) || null;
    }
    function undoHide(id) {
      const v = lastHide();
      if (!v || v.id !== id) return false;
      const fields = {undo_event_id: id};
      if (v.subjectWork) fields.canonical_work_id = v.subjectWork;
      if (v.offer) fields.offer_id = v.offer;
      return interaction("undo_feedback", {catalogId: v.media}, fields, browseSession);
    }
    // What the player rates for a playing title: a movie itself, an episode its series (the
    // recommender learns taste per title). null when the viewer can't rate it here.
    // The card that opened it, when it is the same title, also names its work (as in Details),
    // so a rating given on another language copy of the work reads as the current one. Without
    // it the playback snapshot still carries the viewer's rating across verified copies.
    function titleRating(item, origin) {
      if (!target(item)) return null;
      const subject = item.kind === "episode" && item.seriesId ? target({kind: "series", id: item.seriesId}) : target(item);
      if (!subject || !["series", "movie"].includes(subject.kind)) return null;
      const card = origin && target(origin), lookup = card?.catalogId === subject.catalogId ? card : subject;
      return {kind: subject.kind, id: subject.catalogId,
        current() { const value = lastRating(lookup); return value === "clear_rating" ? "" : value; },
        rate: (value, surface) => rate(subject, value, origin || subject, surface)};
    }
    function playback(item, origin, options = {}) {
      const media = target(item);
      if (!media) return null;
      const fields = attribution(media, target(origin === undefined ? item : origin));
      const attempt = uuid();
      const vod = media.kind === "movie" || media.kind === "episode";
      // A series card identifies the discovery, but its offer is not the episode's playable copy.
      if (origin?.kind === "series" && media.kind === "episode") delete fields.offer_id;
      let started = false, qualified = false, finished = false, elapsed = 0, lastFrame = null;
      let lastReport = 0, positionMs = 0, durationMs = 0, lastPosition = null, advancedSinceSeek = false;
      const link = {...(options.link || viewing?.visit()), session:attempt};
      let stalled = false, sought = false, ordinal = 0, segmentStart = 0, segmentFrames = false;
      let surface = options.surface || "live_full";
      function segment(exit, nextSurface) {
        if (segmentFrames && !vod && ordinal <= 1000) {
          const ms = elapsed - segmentStart;
          viewing?.record("live_segment_end", surface, media, {segment_ordinal:ordinal++,
            engaged_bucket:ms < 10000 ? "lt10s" : ms < 60000 ? "10_59s" : ms < 300000 ? "1_4m" : "5m_plus", exit_kind:exit}, link);
        }
        surface = nextSurface; segmentStart = elapsed; segmentFrames = false;
        lastFrame = lastPosition = null;
      }
      function sample(position, duration) {
        if (vod && duration > 0 && duration <= 30 * 86400 && Number.isFinite(position)) {
          durationMs = Math.round(duration * 1000);
          positionMs = Math.max(0, Math.min(durationMs, Math.round(position * 1000)));
        }
      }
      function measurements() {
        const values = {engaged_ms: Math.min(7 * 86400000, Math.round(elapsed))};
        if (durationMs) Object.assign(values, {duration_ms: durationMs, position_ms: positionMs});
        return values;
      }
      function checkpoint(final) {
        if (!durationMs || !qualified || elapsed <= lastReport || (!final && elapsed - lastReport < 60000)) return;
        interaction("progress", media, fields, attempt, measurements(), "attempt-progress/" + attempt);
        lastReport = elapsed;
      }
      return {
        link, mediaId:media.catalogId, segment,
        stall() { if (started) stalled = true; },
        frame(now, position, duration) {
          if (finished || !Number.isFinite(now) || !active()) return;
          sample(position, duration);
          segmentFrames = true;
          if (!started) {
            started = true;
            interaction("playback_start", media, fields, attempt);
          }
          // Measure actual advancing frames. A seek or a long decoder stall
          // cannot turn a change in media position into time spent watching.
          const interval = now - lastFrame;
          const step = lastPosition !== null && Number.isFinite(position) ? (position - lastPosition) * 1000 : null;
          if (lastFrame !== null && interval > 0 && interval <= 5000) {
            if (step === null || (step > 0 && step <= interval * 2 + 1000)) {
              elapsed += interval;
              advancedSinceSeek = true;
            } else if (step !== 0) advancedSinceSeek = false;
          }
          lastFrame = now;
          lastPosition = Number.isFinite(position) ? position : null;
          if (!qualified && elapsed >= 30000) {
            qualified = true;
            if (options.previous && media.kind === "episode") viewing?.record("episode_transition", "vod_player", media,
              {from_media_id:options.previous.mediaId, previous_session_id:options.previous.session,
                transition_kind:options.previous.kind}, link);
            interaction("qualified_play", media, fields, attempt, measurements());
            lastReport = elapsed;
          } else checkpoint(false);
        },
        finish(outcome, position, duration, category, contextEnd) {
          if (finished || !active()) return false;
          finished = true;
          sample(position, duration);
          const end = contextEnd || (["failure","timeout"].includes(outcome) ? "error" : outcome === "exit" ? "back" : outcome);
          if (vod) viewing?.record("attempt_end", "vod_player", media,
            {engaged_ms:measurements().engaged_ms, duration_ms:durationMs || undefined,
              had_stall:stalled, did_seek:sought, start_kind:options.startKind || "beginning", end_kind:end}, link);
          else segment(end === "next" ? "zap" : ["error","suspend","zap"].includes(end) ? end : "back", surface);
          if (outcome === "failure" || outcome === "timeout") {
            checkpoint(true);
            const failure = outcome === "timeout" ? "timeout" : ["network", "decoder"].includes(category) ? category : "player";
            interaction("playback_failure", media, fields, attempt, {failure_category: failure});
          } else if (outcome === "ended" && durationMs && advancedSinceSeek && Math.round(elapsed) > 0) {
            interaction("completion", media, fields, attempt, measurements());
            // A short resumed tail can finish a movie without earning an end-card prompt.
            return elapsed >= Math.min(30000, durationMs * 0.8);
          } else checkpoint(true);
          return false;
        },
        idle(seeking = false) {
          lastFrame = lastPosition = null;
          if (seeking) { advancedSinceSeek = false; sought = true; }
        }
      };
    }

    // Report the decoded picture size, as the Android client does, so the catalog can
    // tell a real 2160p stream from a provider label. Episodes report on their series.
    const observed = new Map();
    // `tracks` is optional: what AVPlay listed (getTotalTrackInfo() or the player's tracks()).
    // Each list goes only when every track's language is known; a missing list keeps the
    // catalog's stored one.
    function observeVideo(item, width, height, tracks) {
      const valid = n => Number.isSafeInteger(n) && n > 0 && n <= 16384;
      const media = target(item);
      if (!media || !valid(width) || !valid(height)) return null;
      const id = media.kind === "episode" ? (media.seriesId && "1:series:" + media.seriesId) : media.catalogId;
      if (!validId(id) || (media.kind !== "episode" && media.kind !== "movie" && media.kind !== "live") || observed.has(id)) return null;
      // Older titles can safely repeat their idempotent dimension update.
      const ticket = {};
      remember(observed, id, ticket);
      const body = Object.assign({width, height}, media.kind === "live" ? {} : observedTracks(tracks));
      return session.catalog("/v1/me/video-observations/" + encodeURIComponent(id),
        {method: "PUT", body, scope, providerId}).catch(() => {
          if (observed.get(id) === ticket) observed.delete(id);
        });
    }

    function wrapStore(store) {
      let remoteFavorites = null, refreshing, freshUntil = 0;
      // Only the catalog Versions response may establish these links. Remember
      // a single local checkpoint per group while the outbox is catching up.
      function captureProgress(group, media) {
        if (!group || media.kind !== "movie" || !store.checkpoint) return;
        const row = store.checkpoint(media);
        if (!row || group.latest?.playedAt > row.playedAt) return;
        group.latest = {...row, sourceId:media.catalogId};
      }
      function linkVersions(items) {
        const first = target(items[0]);
        if (!first || !["movie", "series"].includes(first.kind)) return;
        const group = {ids:new Set(), latest:null};
        for (const item of items.slice(0, LIMIT)) {
          const media = target(item);
          if (media?.kind !== first.kind) continue;
          group.ids.add(media.catalogId);
          captureProgress(group, media);
        }
        for (const id of group.ids) {
          const old = verifiedCopies.get(id);
          if (old) for (const peer of old.ids) if (verifiedCopies.get(peer) === old) verifiedCopies.delete(peer);
        }
        for (const id of group.ids) remember(verifiedCopies, id, group);
      }
      function favorites() {
        const local = store.favorites();
        if (!remoteFavorites) return local;
        const rows = new Map(remoteFavorites);
        // A late read cannot reverse a pending local removal or resurrect an older save.
        const localById = new Map(local.map(item => [target(item)?.catalogId, item]));
        for (const [slot, change] of new Map([...recent, ...queue])) {
          if (!slot.startsWith("favorite/")) continue;
          const id = slot.slice(9);
          const enabled = change.wire ? change.wire.operation === "UPSERT" : change.value;
          if (!enabled) rows.delete(id);
          else if (localById.has(id)) rows.set(id, localById.get(id));
        }
        return Array.from(rows.values()).filter(item => !store.isHidden(item));
      }
      async function refreshFavorites() {
        if (!fetchFavorites || Date.now() < freshUntil) return favorites();
        if (!refreshing) {
          const started = Date.now();
          refreshing = fetchFavorites().then(items => {
            if (!active()) return;
            remoteFavorites = new Map(items.map(item => [item.catalogId,item]));
            for (const [slot, change] of recent) {
              if (!slot.startsWith("favorite/") || queue.has(slot) || change.at >= started) continue;
              if (remoteFavorites.has(slot.slice(9)) === change.value || started - change.at > 30000) recent.delete(slot);
            }
            freshUntil = Date.now() + 15000;
          }).finally(() => { refreshing = null; });
        }
        await refreshing;
        return favorites();
      }
      return Object.assign({}, store, {
        favorites, refreshFavorites: fetchFavorites && refreshFavorites, linkVersions,
        progress(item) {
          const media = target(item), remote = media && media.accountProgress;
          const own = store.checkpoint ? store.checkpoint(item) : store.progress(item);
          const latest = media?.kind === "movie" && verifiedCopies.get(media.catalogId)?.latest;
          const checkpoint = latest && (!own || latest.playedAt >= own.playedAt) ? latest : own;
          const local = checkpoint && !checkpoint.removed ? checkpoint : null;
          if (!remote) {
            if (item.continuationType === "NEXT" && local && !(local.playedAt > (item.continuationAt || 0))) return null;
            return local;
          }
          const slot = "progress/" + media.catalogId, change = queue.get(slot) || recent.get(slot);
          const localAt = Math.max(checkpoint && checkpoint.playedAt || 0, change && change.at || 0);
          if (item.continuationType === "NEXT" && Math.max(localAt, remote.playedAt) <= (item.continuationAt || 0)) return null;
          if (localAt && localAt >= remote.playedAt) return local;
          return remote.removed ? null : remote;
        },
        setProgress(item, p, nextEpisode) {
          store.setProgress(item, p, nextEpisode);
          progress(item, p);
          const media = item.kind === "movie" && target(item);
          if (media) captureProgress(verifiedCopies.get(media.catalogId), media);
        },
        // A favorite follows the work (favorites.js): on a copy of a saved work, this removes
        // every saved copy (as the catalog does), on this TV and in the account. Saved or not
        // is decided on the list the viewer sees (favorites()), never on a local row the
        // account has since dropped; those stale rows are cleared with a removal.
        toggleFavorite(item, copies) {
          const same = (a, b) => a.kind === b.kind && a.id === b.id;
          const local = store.favorites(), shown = favorites(), Saved = root.TVFavorites;
          const matches = rows => Saved ? Saved.index(rows).all(item, copies) :
            rows.filter(row => [item].concat(copies || []).some(copy => same(copy, row)));
          const setLocal = (row, on) => {
            if (store.setFavorite) store.setFavorite(row, on);
            else if (store.favorites().some(f => same(f, row)) !== on) store.toggleFavorite(row);
          };
          const saved = matches(shown);
          if (!saved.length) {
            // A title the account can't name (another viewer's or provider's, or the profile
            // just changed) is left alone: null tells the caller nothing was saved anywhere.
            if (!target(item)) return null;
            setLocal(item, true);
            favorite(item, true);
            return true;
          }
          for (const row of saved.concat(matches(local).filter(row => !saved.some(other => same(other, row))))) {
            setLocal(row, false);
            favorite(row, false);
          }
          return false;
        }
      });
    }
    const online = () => { retryAt = 0; schedule(0); };
    const leaving = () => { flush({respectBackoff: true}); };
    if (root.addEventListener) {
      root.addEventListener("online", online);
      root.addEventListener("pagehide", leaving);
    }
    load();
    for (const v of committed.values()) lastTime = Math.max(lastTime, v.at || 0);
    if (queue.size > LIMIT) trim();
    schedule(250);
    return {viewing, wrapStore, progress, favorite, queueSubtitle, pendingSubtitle, details, exposure, rate, feedback, lastHide, undoHide, suppressed, confirmHome, titleRating,
      lastRating, rememberRating, refreshRating,
      subscribe(fn) { listeners.add(fn); return () => listeners.delete(fn); },
      playback, observeVideo, flush, pending: () => queue.size,
      close() {
        viewing?.close();
        listeners.clear();
        if (owners.get(prefix) === owner) owners.delete(prefix);
        root.clearTimeout(timer);
        if (root.removeEventListener) {
          root.removeEventListener("online", online);
          root.removeEventListener("pagehide", leaving);
        }
      }};
  }

  // A container language tag as Android's Media3 reports it ("eng" → "en"); "und" is unknown.
  function trackLanguage(value) {
    let tag = typeof value === "string" ? value.trim().replace(/_/g, "-") : "";
    if (!tag) return "";
    try { tag = Intl.getCanonicalLocales(tag)[0]; } catch (_) { return ""; }
    tag = tag.toLowerCase();
    return /^[a-z0-9-]{1,35}$/.test(tag) && !/^(?:und|mul|zxx|mis)(?:-|$)/.test(tag) ? tag : "";
  }

  // AVPlay's track list as the catalog's observed tracks (video_track_observations.go:
  // audio [{language, default}], subtitles [{language, default, forced}], at most 64 each).
  // Accepts getTotalTrackInfo() entries (extra_info JSON) or the player's tracks() rows.
  // The QN85D names audio tracks but not subtitle tracks, so a list with any unknown
  // language is left out: absent means unknown to the catalog, [] would mean "none".
  // AVPlay reports no default/forced flags, and the catalog accepts no channel count.
  function observedTracks(entries) {
    const lists = {AUDIO: [], TEXT: []}, unknown = {AUDIO: false, TEXT: false};
    for (const entry of Array.isArray(entries) ? entries.slice(0, 256) : []) {
      if (!entry || typeof entry !== "object") continue;
      const type = String(entry.type || "").toUpperCase();
      if (!lists[type]) continue;
      let info = entry.extra_info;
      if (typeof info === "string") { try { info = JSON.parse(info); } catch (_) { info = null; } }
      info = info && typeof info === "object" ? info : {};
      const language = trackLanguage(entry.language || info.language || info.track_lang);
      if (!language) unknown[type] = true;
      else lists[type].push(type === "AUDIO" ? {language, default: false} : {language, default: false, forced: false});
    }
    const result = {};
    if (lists.AUDIO.length && !unknown.AUDIO && lists.AUDIO.length <= 64) result.audio = lists.AUDIO;
    if (lists.TEXT.length && !unknown.TEXT && lists.TEXT.length <= 64) result.subtitles = lists.TEXT;
    return result;
  }

  const api = {create, observedTracks};
  if (typeof module !== "undefined" && module.exports) module.exports = api;
  if (typeof window !== "undefined") window.TVProfileActivity = api;
}(typeof window !== "undefined" ? window : globalThis));
