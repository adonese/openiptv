/* Online subtitle work during playback: translated lines arriving in batches, stream sync
 * against the video's own subtitle track, and the next episode's subtitle prepared ahead.
 * The player owns the UI; this module owns timers, catalog calls and their bounds.
 *
 * Times are milliseconds except where a cue list from subtitles.js (seconds) is passed in.
 */
(function (root) {
  "use strict";

  const need = (name, file) => root && root[name] || (typeof require === "function" && require(file));
  const P = () => need("TVSubtitlePolicy", "./subtitle-policy.js");
  const A = () => need("TVSubtitleAlign", "./subtitle-align.js");

  const lineKey = (startMs, endMs, text) => startMs + "|" + endMs + "|" + String(text || "").replace(/\s+/g, " ").trim();

  // ------------------------------------------------------------ translated lines, a batch at a time

  // While the catalog translates the whole file (one to two minutes), the lines just ahead of
  // the playhead go through the line endpoint, about 60 in 3–6 s, so translated lines appear
  // within seconds. Lines without a translation yet keep their source text.
  // options: {feed, mediaId, trackKey, sourceLanguage, target, label, cues (seconds), context,
  //   position() seconds|null, playing() bool, onLines(display cues, translated count), onError(message),
  //   setTimeout, clearTimeout, now, interval}
  function bridge(options) {
    const o = options, policy = P();
    const later = o.setTimeout || setTimeout, cancel = o.clearTimeout || clearTimeout, now = o.now || Date.now;
    const source = o.cues.map(cue => ({startMs: Math.round(cue.start * 1000), endMs: Math.round(cue.end * 1000), text: cue.text, cue}));
    const done = new Map();
    let timer = 0, stopped = false, busy = false, waitingSince = null, failures = 0, pausedUntil = 0;

    function display() {
      return source.map(line => {
        const text = done.get(lineKey(line.startMs, line.endMs, line.text));
        return text ? Object.assign({}, line.cue, {text}) : line.cue;
      });
    }
    function publish() { if (!stopped) o.onLines(display(), done.size); }

    function schedule(ms) {
      if (stopped) return;
      cancel(timer);
      timer = later(step, ms);
    }

    async function step() {
      timer = 0;
      if (stopped || busy) return;
      const position = o.position();
      if (position === null || !o.playing() || now() < pausedUntil) { schedule(o.interval || 1000); return; }
      const at = position * 1000;
      // Only the next 90 s of dialogue: a seek moves the window, and nothing far ahead is spent.
      const pending = source.filter(line => line.endMs >= at && line.startMs <= at + 90000 &&
        !done.has(lineKey(line.startMs, line.endMs, line.text)));
      waitingSince = pending.length ? waitingSince ?? now() : null;
      const batch = policy.liveBatch(pending, at, waitingSince, now(), 25, 30000);
      if (!batch.length) { schedule(o.interval || 1000); return; }
      busy = true;
      const previous = source.filter(line => line.endMs <= batch[0].startMs).slice(-3).map(line => line.text);
      try {
        const reply = await o.feed.translateCues({mediaId: o.mediaId, trackKey: o.trackKey, trackLanguage: o.sourceLanguage,
          trackLabel: o.label, target: o.target, cues: batch, previous, context: o.context});
        if (stopped) return;
        // The catalog answers each line in order; when it can't, match by time and source text.
        if (reply.cues.length === batch.length) batch.forEach((line, i) => done.set(lineKey(line.startMs, line.endMs, line.text), reply.cues[i].text));
        else for (const cue of reply.cues) done.set(lineKey(cue.startMs, cue.endMs, cue.sourceText), cue.text);
        failures = 0;
        waitingSince = null;
        publish();
      } catch (error) {
        if (stopped) return;
        failures++;
        pausedUntil = now() + (error.code === "limit" ? 10 * 60000 : failures === 1 ? 3000 : 30000);
        if ((failures >= 2 || error.code === "limit") && o.onError) o.onError(policy.translationError(error), error);
      } finally {
        busy = false;
      }
      schedule(o.interval || 1000);
    }

    return {
      async start() {
        try {
          const saved = await o.feed.translatedCues(o.mediaId, o.trackKey, o.target);
          for (const cue of saved.cues) {
            done.set(lineKey(Math.round(cue.start * 1000), Math.round(cue.end * 1000), cue.sourceText || ""), cue.text);
          }
        } catch (_) { /* Nothing saved yet: translate from the playhead. */ }
        if (stopped) return;
        if (done.size) publish();
        schedule(0);
      },
      stop() { stopped = true; cancel(timer); timer = 0; },
      translated: () => done.size,
      display
    };
  }

  // ------------------------------------------------------------ stream sync

  // Lines the video's own subtitle track shows (AVPlay sends each as it appears, with its
  // duration) are the reference: the online file is aligned to them by speech rhythm in the
  // worker. Kept tracking after a lock, so a seek or a commercial cut follows.
  // options: {worker, fileKey, cues (seconds), onAlign(alignment), onStatus(status, detail)}
  function streamSync(options) {
    const o = options, align = A();
    const spans = [];
    let indexed = null, alignment = null, busy = false, stopped = false, sinceRun = 0, afterSeek = false, attempts = 0;
    let generation = 0;
    function status(value, detail) { if (!stopped && o.onStatus) o.onStatus(value, detail); }
    function index() {
      if (!indexed) indexed = o.worker.index(o.fileKey, align.cueSpans(o.cues)).catch(error => { indexed = null; throw error; });
      return indexed;
    }
    async function run(positionMs) {
      busy = true;
      sinceRun = 0;
      const seek = afterSeek;
      const started = generation;
      afterSeek = false;
      try {
        await index();
        if (stopped) return;
        const reference = align.capturedSpans(spans);
        if (!alignment) {
          attempts++;
          const result = await o.worker.align(o.fileKey, reference, positionMs);
          if (stopped || generation !== started) return;
          if (result.alignment) {
            alignment = result.alignment;
            o.onAlign(alignment);
            status("synced");
          } else status(result.insufficient !== undefined ? "waiting" : attempts >= 6 ? "failed" : "syncing");
        } else {
          const next = await o.worker.reconcile(o.fileKey, alignment, reference, positionMs, seek);
          if (stopped || generation !== started) return;
          if (next && (next.anchorOnlineMs !== alignment.anchorOnlineMs || next.anchorVideoMs !== alignment.anchorVideoMs || next.rate !== alignment.rate)) {
            alignment = next;
            o.onAlign(alignment);
          }
        }
      } catch (_) {
        status("failed");
      } finally {
        busy = false;
      }
    }
    return {
      // One line shown by the video, on the media clock.
      record(startMs, durationMs, text) {
        if (stopped || !(startMs >= 0) || !(durationMs > 0)) return;
        const last = spans[spans.length - 1];
        if (last && Math.abs(last.startMs - startMs) < 50) return;
        while (spans.length && spans[spans.length - 1].startMs > startMs) spans.pop();   // a seek back
        spans.push({startMs, endMs: startMs + Math.min(durationMs, 20000), text: String(text || "")});
        if (spans.length > 2000) spans.shift();
        sinceRun++;
        if (!alignment && spans.length === 1) status("waiting");
      },
      seeked() { generation++; afterSeek = true; sinceRun = 0; },
      // Called with the playhead; runs the aligner when enough new lines arrived.
      tick(positionMs) {
        if (stopped || busy || spans.length < align.MIN_ALIGNMENT_CUES) return false;
        const due = alignment ? sinceRun >= (afterSeek ? 4 : 12) : sinceRun >= 3 && attempts < 40;
        if (!due) return false;
        if (!alignment) status("syncing");
        run(positionMs);
        return true;
      },
      alignment: () => alignment,
      adopt(value) { generation++; alignment = value; },
      reference(positionMs) {
        const local = spans.filter(c => c.startMs <= positionMs + 1000 && c.endMs >= positionMs - 90000);
        const speech = align.capturedSpans(local);
        return speech.length >= 8 && speech[speech.length - 1].endMs - speech[0].startMs >= 20000
          ? {source:"embedded", spans:speech, at:positionMs} : null;
      },
      lines: () => spans.length,
      stop() { stopped = true; o.worker.drop(o.fileKey).catch(() => {}); }
    };
  }

  // Verify the viewer's file first. An alternative is only downloaded once the selected file
  // misses, and only materializes in the player after its timing matches the same reference.
  async function matchVariants({file, reference, runtimeMs, worker, alternatives, fetchFile, current, onCheck}) {
    const alignment = await worker.run("matchTiming", reference, A().cueSpans(file.cues));
    if (!current()) return null;
    if (alignment) return {alignment};
    if (file.kind !== "online") return null;
    const candidates = await alternatives();
    let limit;
    for (const candidate of candidates) {
      if (!current()) return null;
      onCheck(candidate);
      let loaded;
      try { loaded = await fetchFile(candidate); }
      catch (error) {
        // A later file may already be cached even if this download would exceed the quota.
        if (error?.code === "limit") { limit = error; continue; }
        if (["unsupported", "too_large", "not_found"].includes(error?.code)) continue;
        throw error;
      }
      if (!current()) return null;
      if (!loaded.cues.length) continue;
      const alignment = await worker.run("matchAlternative", reference, loaded.cues, runtimeMs);
      if (alignment && current()) return {alignment, candidate, ...loaded};
    }
    if (limit) throw limit;
    return null;
  }

  // ------------------------------------------------------------ this TV's memory

  const KEY = "openiptv.tv.subtitle-online.v1/";
  const MAX_SERIES = 60, MAX_PREPARED = 12;
  const idPattern = /^[A-Za-z0-9._:-]{1,160}$/;
  const langPattern = /^[a-z]{2,3}(?:-[a-z0-9]{2,8})?$/;

  // Series policies ({language, translated, hearingImpaired}: what automatic episode subtitles
  // fetch), subtitles prepared for an episode, and a pause after the catalog's limits.
  function memory(storage, viewer) {
    const key = KEY + (typeof viewer === "string" && /^[A-Za-z0-9._:/-]{1,128}$/.test(viewer) ? viewer : "device");
    let cache = null;
    function read() {
      if (cache) return cache;
      let data = null;
      try { const raw = storage && storage.getItem(key); data = raw && raw.length < 32768 ? JSON.parse(raw) : null; } catch (_) {}
      const clean = {series: {}, prepared: {}, pausedUntil: 0};
      if (data && typeof data === "object") {
        for (const [id, p] of Object.entries(data.series || {}).slice(0, MAX_SERIES)) {
          if (idPattern.test(id) && p && langPattern.test(p.language)) {
            clean.series[id] = {language: p.language, translated: p.translated === true, hearingImpaired: p.hearingImpaired === true,
              at: Number(p.at) || 0};
          }
        }
        for (const [id, p] of Object.entries(data.prepared || {}).slice(0, MAX_PREPARED)) {
          if (!idPattern.test(id) || !p || !langPattern.test(p.language)) continue;
          if (p.kind === "translation" && /^[0-9a-f]{32}$/.test(p.id)) {
            clean.prepared[id] = {kind: p.kind, id: p.id, language: p.language, sourceFileId: Number(p.sourceFileId) || 0,
              label: String(p.label || "").slice(0, 120), at: Number(p.at) || 0, policy: String(p.policy || "")};
          } else if (p.kind === "file" && Number.isSafeInteger(p.fileId) && p.fileId > 0) {
            clean.prepared[id] = {kind: p.kind, fileId: p.fileId, subtitleId: String(p.subtitleId || "").slice(0, 128),
              language: p.language, label: String(p.label || "").slice(0, 120), at: Number(p.at) || 0, policy: String(p.policy || "")};
          }
        }
        clean.pausedUntil = Number(data.pausedUntil) || 0;
      }
      return cache = clean;
    }
    function write(next) {
      cache = next;
      try { storage && storage.setItem(key, JSON.stringify(next)); } catch (_) { /* Keep it for this session. */ }
    }
    function newest(map, limit) {
      return Object.fromEntries(Object.entries(map).sort((a, b) => b[1].at - a[1].at).slice(0, limit));
    }
    return {
      seriesPolicy: id => read().series[id] || null,
      rememberSeries(id, policy, at) {
        if (!idPattern.test(id || "")) return;
        const data = read(), series = Object.assign({}, data.series);
        if (!policy) delete series[id];
        else if (langPattern.test(policy.language)) {
          series[id] = {language: policy.language, translated: !!policy.translated, hearingImpaired: !!policy.hearingImpaired, at: at || Date.now()};
        }
        write(Object.assign({}, data, {series: newest(series, MAX_SERIES)}));
      },
      prepared: id => read().prepared[id] || null,
      rememberPrepared(id, entry, at) {
        if (!idPattern.test(id || "")) return;
        const data = read(), prepared = Object.assign({}, data.prepared);
        if (entry) prepared[id] = Object.assign({}, entry, {at: at || Date.now()}); else delete prepared[id];
        write(Object.assign({}, data, {prepared: newest(prepared, MAX_PREPARED)}));
      },
      paused: now => (now || Date.now()) < read().pausedUntil,
      pause(until) { write(Object.assign({}, read(), {pausedUntil: until})); }
    };
  }

  // ------------------------------------------------------------ the next episode, ready before it plays

  // Following the plan from nextEpisodeDecision: a verified English file for exactly that episode
  // is the reference; a provider file in the viewer's language is kept only when its lines start
  // where the reference's do, otherwise the reference is translated. Nothing is saved without a
  // confident reference. All calls are marked "prepare", so the catalog keeps the last downloads
  // for the viewer's own picks.
  // options: {feed, subs (TVSubtitles), mediaId, plan, policyKey, store, current() bool, onProgress(t), signal}
  async function prepareEpisode(options) {
    const o = options, policy = P(), align = A();
    const stale = {skip: "stale"};
    if (!o.current()) return stale;
    const known = o.store.prepared(o.mediaId);
    if (known && known.policy === o.policyKey) return {ready: known, reused: true};
    const english = await o.feed.search(o.mediaId, [o.plan.sourceLanguage], {purpose: "prepare"});
    if (!o.current()) return stale;
    const identity = english.identity;
    const sources = policy.strictEpisodeCandidates(identity, english.results, o.plan.sourceLanguage);
    if (!sources.length) return {skip: "no_matching_source"};
    let reference = null;
    for (const candidate of sources.slice(0, 2)) {
      const text = await o.feed.file(o.mediaId, candidate.fileId, candidate.language, {purpose: "prepare"});
      if (!o.current()) return stale;
      const line = align.timeline(o.subs.parseSrt(text));
      if (align.fitsRuntime(line, identity.runtimeMs)) { reference = {candidate, text, line}; break; }
    }
    if (!reference) return {skip: "runtime_mismatch"};
    if (o.plan.acceptProviderFile) {
      const target = await o.feed.search(o.mediaId, [o.plan.targetLanguage], {purpose: "prepare"});
      if (!o.current()) return stale;
      const native = policy.strictEpisodeCandidates(target.identity, target.results, o.plan.targetLanguage)[0];
      if (native) {
        const text = await o.feed.file(o.mediaId, native.fileId, native.language, {purpose: "prepare"});
        if (!o.current()) return stale;
        if (align.matchesReference(align.timeline(o.subs.parseSrt(text)), reference.line, identity.runtimeMs)) {
          const entry = {kind: "file", fileId: native.fileId, subtitleId: native.subtitleId, language: o.plan.targetLanguage,
            label: policy.resultTitle(native), policy: o.policyKey};
          o.store.rememberPrepared(o.mediaId, entry);
          return {ready: entry, reused: false, text};
        }
      }
    }
    const source = reference.candidate;
    let translation = await o.feed.translate({mediaId: o.mediaId, target: o.plan.targetLanguage,
      source: {language: o.plan.sourceLanguage, content: reference.text, subtitleId: source.subtitleId, fileId: source.fileId,
        label: policy.resultTitle(source)},
      context: {title: identity.title, season: identity.season, episode: identity.episode}});
    if (translation.status !== "complete") {
      translation = await o.feed.waitFor(translation.id, {onProgress: o.onProgress, timeout: 20 * 60000, signal: o.signal});
    }
    if (!o.current()) return stale;
    const entry = {kind: "translation", id: translation.id, language: translation.targetLanguage || o.plan.targetLanguage,
      sourceFileId: source.fileId, label: translation.label, policy: o.policyKey};
    o.store.rememberPrepared(o.mediaId, entry);
    return {ready: entry, reused: false};
  }

  const api = {bridge, streamSync, matchVariants, memory, prepareEpisode, lineKey};
  if (typeof module !== "undefined" && module.exports) module.exports = api;
  if (root) root.TVSubtitleOnline = api;
})(typeof window !== "undefined" ? window : globalThis);
