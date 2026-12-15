/* Signed-in subtitle data from the catalog: per-title subtitle choices synced across the
 * household's devices, and saved or new machine translations of SubRip files.
 *
 * Wire shapes follow the Go service exactly:
 *   account_subtitle_preferences.go  (AccountSubtitlePreference, SubtitleSelection, PUT/DELETE bodies)
 *   subtitle_translation_api.go      (SubtitleTranslationResource, subtitleTranslationRequest)
 *   subtitle_translation_cues.go     (subtitleCueTranslationRequest/Response)
 *   subtitle_search*.go              (OpenSubtitles search and files through the catalog)
 * Requests go through session.catalog (account.js), which adds the bearer token and viewer.
 */
(function (root) {
  "use strict";

  // subtitle_translation.go: subtitleTranslationLanguages
  const TARGETS = ["ar", "en", "fr", "es", "de", "it", "pt", "tr", "fa", "ru", "nl", "hi", "ur", "id", "zh-cn", "ja", "ko"];
  const KINDS = ["OFF", "EMBEDDED", "OPEN_SUBTITLES"];
  const MAX_DELAY_MS = 600000;                       // maximumSubtitleDelayMS
  const MAX_SOURCE_BYTES = 600 * 1024;               // maximumSubtitleTranslationSourceBytes
  const MAX_SELECTOR_JSON = 2048;                    // maximumSubtitleSelectorJSON
  const languagePattern = /^[a-z0-9]{1,8}(?:-[a-z0-9]{1,8})*$/;
  const providerIdPattern = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/;
  const formatPattern = /^[a-z0-9][a-z0-9.+_-]{0,15}$/;
  const translationPattern = /^[0-9a-f]{32}$/;
  const trackKeyPattern = /^[A-Za-z0-9._:|-]{1,200}$/;
  const TRANSLATION_PREFIX = "translation:";

  function fault(message, code, status) {
    const error = new Error(message);
    error.code = code;
    if (status !== undefined) error.status = status;
    return error;
  }

  // An HTTP failure from session.catalog, named for the UI.
  function classify(error) {
    if (!error || error.code) return error;
    const codes = {0: "network", 401: "signed_out", 404: "not_found", 409: "conflict", 413: "too_large",
      422: "unsupported", 429: "limit", 503: "unavailable", 504: "timeout"};
    error.code = codes[error.status] || (error.status >= 500 ? "unavailable" : "failed");
    return error;
  }

  function text(value, max) {
    return typeof value === "string" && value.length <= max && !/[\u0000-\u001f\u007f]/.test(value) ? value.trim() : "";
  }

  function utf8Length(value) {
    if (typeof TextEncoder === "function") return new TextEncoder().encode(value).length;
    let bytes = 0;
    for (const ch of value) { const c = ch.codePointAt(0); bytes += c < 0x80 ? 1 : c < 0x800 ? 2 : c < 0x10000 ? 3 : 4; }
    return bytes;
  }

  function language(value) {
    const tag = typeof value === "string" ? value.trim().replace(/_/g, "-").toLowerCase() : "";
    return tag.length <= 35 && languagePattern.test(tag) ? tag : "";
  }

  // normalizeSubtitleTranslationTarget: exact tag, then its primary subtag (ara→ar, eng→en, zh→zh-cn).
  function normalizeTarget(value) {
    const tag = language(value);
    if (!tag) return "";
    if (TARGETS.includes(tag)) return tag;
    let primary = tag.split("-")[0];
    if (primary === "ara") primary = "ar";
    if (primary === "eng") primary = "en";
    if (primary === "zh") return "zh-cn";
    return TARGETS.includes(primary) ? primary : "";
  }
  const primaryTag = tag => { const p = language(tag).split("-")[0]; return p === "ara" ? "ar" : p === "eng" ? "en" : p; };

  function mediaId(value) {
    const id = typeof value === "string" ? value.trim() : "";
    if (!id || id.length > 512 || id.includes("/") || /[\u0000-\u001f\u007f]/.test(id)) {
      throw fault("This title has no catalog identity.", "invalid");
    }
    return id;
  }

  // A selection in the server's wire form, or null when it would not validate there.
  function normalizeSelection(raw) {
    if (!raw || typeof raw !== "object") return null;
    const kind = typeof raw.kind === "string" ? raw.kind.trim().toUpperCase() : "";
    if (!KINDS.includes(kind)) return null;
    if (kind === "OFF") return raw.embedded || raw.open_subtitles ? null : {kind};
    if (kind === "EMBEDDED") {
      const e = raw.embedded;
      if (!e || raw.open_subtitles) return null;
      const embedded = {};
      const trackId = text(e.track_id || "", 256), lang = language(e.language || ""), label = text(e.label || "", 256);
      if (e.language && !lang) return null;
      // looksLikeAbsoluteSubtitleLocator: a URL, a file: locator or an absolute path.
      if (trackId && (trackId.includes("://") || /^(?:file:|[\\/]|[a-z]:[\\/])/i.test(trackId))) return null;
      if (!trackId && !lang) return null;
      if (trackId) embedded.track_id = trackId;
      if (lang) embedded.language = lang;
      if (label) embedded.label = label;
      const mime = typeof e.mime_type === "string" ? e.mime_type.trim().toLowerCase() : "";
      if (mime) {
        if (mime.length > 127 || !/^(?:text|application)\/[a-z0-9.+-]+$/.test(mime)) return null;
        embedded.mime_type = mime;
      }
      for (const key of ["role_flags", "selection_flags"]) {
        if (e[key] === undefined || e[key] === 0) continue;
        if (!Number.isInteger(e[key]) || e[key] < 0 || e[key] > 2147483647) return null;
        embedded[key] = e[key];
      }
      if (e.accessibility_channel != null) {
        if (!Number.isInteger(e.accessibility_channel) || e.accessibility_channel < 1 || e.accessibility_channel > 65535) return null;
        embedded.accessibility_channel = e.accessibility_channel;
      }
      return {kind, embedded};
    }
    const o = raw.open_subtitles;
    if (!o || raw.embedded) return null;
    const subtitleId = typeof o.subtitle_id === "string" ? o.subtitle_id.trim() : "";
    const lang = language(o.language || "");
    const format = typeof o.format === "string" ? o.format.trim().replace(/^\./, "").toLowerCase() : "";
    const label = text(o.label || "", 256);
    if (!providerIdPattern.test(subtitleId) || !Number.isSafeInteger(o.file_id) || o.file_id <= 0 || !lang ||
        !formatPattern.test(format)) return null;
    const open = {subtitle_id: subtitleId, file_id: o.file_id, language: lang, format};
    if (label) open.label = label;
    return {kind, open_subtitles: open};
  }

  // The catalog translation a selection names ("translation:<32 hex>"), or "".
  function translationIdOf(selection) {
    const id = selection && selection.kind === "OPEN_SUBTITLES" && selection.open_subtitles &&
      selection.open_subtitles.subtitle_id;
    if (typeof id !== "string" || !id.startsWith(TRANSLATION_PREFIX)) return "";
    const rest = id.slice(TRANSLATION_PREFIX.length);
    return translationPattern.test(rest) ? rest : "";
  }

  function normalizePreference(raw) {
    if (!raw || raw.removed === true || typeof raw.media_id !== "string") return null;
    const selection = normalizeSelection(raw.selection);
    if (!selection) return null;
    const delay = Number.isInteger(raw.delay_ms) && Math.abs(raw.delay_ms) <= MAX_DELAY_MS ? raw.delay_ms : 0;
    return {mediaId: raw.media_id, selection, ...(raw.inherited_from && {inheritedFrom:raw.inherited_from}), delayMs: selection.kind === "OFF" ? 0 : delay,
      changedAt: typeof raw.changed_at === "string" ? raw.changed_at : "",
      revision: Number.isSafeInteger(raw.revision) ? raw.revision : 0};
  }

  const STATUSES = ["running", "complete", "failed"];
  const count = value => Number.isSafeInteger(value) && value >= 0 ? value : 0;

  function normalizeTranslation(raw) {
    if (!raw || typeof raw.id !== "string" || !translationPattern.test(raw.id) || !STATUSES.includes(raw.status)) return null;
    const total = count(raw.total_batches), done = Math.min(count(raw.translated_batches), total);
    return {
      id: raw.id, status: raw.status,
      sourceLanguage: language(raw.source_language || ""), targetLanguage: language(raw.target_language || ""),
      cueCount: count(raw.cue_count), translatedBatches: done, totalBatches: total,
      // false while the worker can't count batches yet (queued, or an older worker): no "0 of 3".
      progressKnown: raw.status === "complete" || raw.progress_known !== false && total > 0,
      progress: raw.status === "complete" ? 1 : total ? done / total : 0,
      label: text(raw.label || "", 256), createdAt: typeof raw.created_at === "string" ? raw.created_at : "",
      completedAt: typeof raw.completed_at === "string" ? raw.completed_at : "",
      error: raw.status === "failed" ? text(raw.error || "", 512) : "",
      sourceFileId: count(raw.source_file_id)
    };
  }

  // A finished translation as an account selection, exactly as Android saves it:
  // OPEN_SUBTITLES with subtitle_id "translation:<id>" and the source file's id. A translation
  // made from a file without an OpenSubtitles id can't be saved (the server needs file_id > 0).
  function selectionForTranslation(translation) {
    if (!translation || translation.status !== "complete" || !(translation.sourceFileId > 0) ||
        !normalizeTarget(translation.targetLanguage)) return null;
    const open = {subtitle_id: TRANSLATION_PREFIX + translation.id, file_id: translation.sourceFileId,
      language: translation.targetLanguage, format: "srt"};
    if (translation.label) open.label = translation.label;
    return {kind: "OPEN_SUBTITLES", open_subtitles: open};
  }

  // The ranking module parses search results; it is loaded with the player.
  function policy() {
    const found = root && root.TVSubtitlePolicy || (typeof require === "function" && require("./subtitle-policy.js"));
    if (!found) throw fault("Subtitle search is unavailable.", "unavailable");
    return found;
  }

  function eventId() {
    const c = root && root.crypto;
    if (c && typeof c.randomUUID === "function") return c.randomUUID();
    if (c && typeof c.getRandomValues === "function") {
      return Array.from(c.getRandomValues(new Uint8Array(16)), b => b.toString(16).padStart(2, "0")).join("");
    }
    return Date.now().toString(36) + "-" + Math.random().toString(36).slice(2, 14);
  }

  function bind(session, scope, options) {
    if (!session || typeof session.catalog !== "function" || typeof scope !== "string" || !scope) return null;
    const opts = options || {};
    const now = opts.now || Date.now;
    const wait = opts.wait || (ms => new Promise(resolve => setTimeout(resolve, ms)));
    const newEventId = opts.eventId || eventId;

    async function call(path, extra) {
      const request = Object.assign({scope}, opts.providerId ? {providerId: opts.providerId} : {}, extra);
      try { return await session.catalog(path, request); }
      catch (error) { throw classify(error); }
    }

    const preferencePath = id => "/v1/me/subtitle-preferences/" + encodeURIComponent(mediaId(id));
    const vodPath = id => "/v1/me/vod-preferences/" + encodeURIComponent(mediaId(id));

    function mutation() {
      return {changed_at: new Date(now()).toISOString(), event_id: newEventId()};
    }

    async function preference(id, followVersions = false) {
      const path = preferencePath(id);
      const pending = opts.activity?.pendingSubtitle(id);
      if (pending) return normalizePreference(pending);
      try {
        const row = await call(path + (followVersions ? "?follow_versions=1" : ""));
        return row?.media_id === id ? normalizePreference(row) : null;
      } catch (error) { if (error.code === "not_found") return null; throw error; }
    }

    async function preferences(limit) {
      const size = Number.isInteger(limit) ? Math.max(1, Math.min(500, limit)) : 100;
      const body = await call("/v1/me/subtitle-preferences?limit=" + size);
      return (body && Array.isArray(body.items) ? body.items : []).map(normalizePreference).filter(Boolean);
    }

    // One snapshot for both episode and series. Overlay any explicit choice
    // still in the viewer's outbox, including one made during this request.
    async function vodPreferences(id, seriesId) {
      const row = await call(vodPath(id));
      if (row?.media_id !== id) throw fault("Unexpected playback preferences.", "invalid");
      const subtitle = (key, saved) => key ? normalizePreference(opts.activity?.pendingSubtitle?.(key) ||
        (saved?.media_id === key ? saved : null)) : null;
      const raw = row.audio, lang = language(raw?.language);
      const audio = lang && Number.isFinite(Date.parse(raw.changed_at)) ? {
        language:lang, channels:Number.isInteger(raw.channels) ? raw.channels : 0, commentary:!!raw.commentary,
        description:!!raw.description, changedAt:Date.parse(raw.changed_at)
      } : null;
      opts.activity?.rememberRating?.(seriesId || id, row);
      return {audio, subtitle:subtitle(id, row.subtitle), seriesSubtitle:subtitle(seriesId, row.series_subtitle)};
    }

    async function saveAudio(id, choice) {
      const lang = language(choice.language);
      if (!lang || /^(und|mul|zxx|mis|qaa)(-|$)/.test(lang)) return false;
      const body = {...mutation(), language:lang, channels:Number.isInteger(choice.channels) ? choice.channels : 0,
        commentary:!!choice.commentary, description:!!choice.description};
      if (Number.isSafeInteger(choice.picked)) body.changed_at = new Date(choice.picked).toISOString();
      const reply = await call(vodPath(id) + "/audio", {method:"PUT", body});
      return !!reply?.applied;
    }

    async function savePreference(id, selection, delayMs) {
      const path = preferencePath(id);
      const normalized = normalizeSelection(selection);
      if (!normalized) throw fault("This subtitle choice can't be saved.", "invalid");
      const delay = delayMs === undefined ? 0 : delayMs;
      if (!Number.isInteger(delay) || Math.abs(delay) > MAX_DELAY_MS || (normalized.kind === "OFF" && delay !== 0)) {
        throw fault("This subtitle timing can't be saved.", "invalid");
      }
      if (JSON.stringify(normalized).length > MAX_SELECTOR_JSON) throw fault("This subtitle choice can't be saved.", "invalid");
      if (opts.activity) {
        if (!opts.activity.queueSubtitle(id, normalized, delay)) throw fault("This subtitle choice could not sync.", "unavailable");
        return {queued:true};
      }
      const body = Object.assign({selection: normalized, delay_ms: delay}, mutation());
      const reply = await call(path, {method: "PUT", body});
      return {applied: !!(reply && reply.applied), preference: normalizePreference(reply && reply.preference)};
    }

    async function removePreference(id) {
      const reply = await call(preferencePath(id), {method: "DELETE", body: mutation()});
      return {applied: !!(reply && reply.applied)};
    }

    async function translations(id, target) {
      let path = "/v1/me/subtitle-translations?media_id=" + encodeURIComponent(mediaId(id));
      if (target !== undefined && target !== "") {
        const tag = normalizeTarget(target);
        if (!tag) throw fault("Subtitles can't be translated into that language.", "unsupported");
        path += "&target_language=" + encodeURIComponent(tag);
      }
      const body = await call(path);
      return (body && Array.isArray(body.items) ? body.items : []).map(normalizeTranslation).filter(Boolean);
    }

    function translationPath(id) {
      if (typeof id !== "string" || !translationPattern.test(id)) throw fault("Unknown translation.", "invalid");
      return "/v1/me/subtitle-translations/" + id;
    }

    async function translation(id) {
      const body = await call(translationPath(id));
      const value = normalizeTranslation(body && body.translation);
      if (!value) throw fault("The catalog returned an invalid translation.", "failed");
      return value;
    }

    // The finished SubRip text (application/x-subrip). 409 while it is still running.
    async function content(id) {
      const body = await call(translationPath(id) + "/content", {responseType: "text"});
      if (typeof body !== "string") throw fault("The catalog returned an invalid subtitle file.", "failed");
      return body;
    }

    // Start (or join, or reuse) a translation of a SubRip file. 200 = already complete, 202 = running.
    async function translate(request) {
      const r = request || {};
      const target = normalizeTarget(r.target);
      if (!target) throw fault("Subtitles can't be translated into that language.", "unsupported");
      const source = r.source || {};
      const sourceLanguage = language(source.language || "");
      if (!sourceLanguage) throw fault("The subtitle's language is unknown.", "invalid");
      if (primaryTag(sourceLanguage) === primaryTag(target)) throw fault("The subtitle is already in that language.", "unsupported");
      if (typeof source.content !== "string" || !source.content.trim()) throw fault("There is no subtitle to translate.", "invalid");
      if (utf8Length(source.content) > MAX_SOURCE_BYTES) throw fault("This subtitle file is too large to translate.", "too_large");
      const body = {media_id: mediaId(r.mediaId), target_language: target,
        source: {language: sourceLanguage, format: "srt", content: source.content}};
      const subtitleId = typeof source.subtitleId === "string" ? source.subtitleId.trim() : "";
      if (subtitleId && subtitleId.length <= 128) body.source.subtitle_id = subtitleId;
      if (Number.isSafeInteger(source.fileId) && source.fileId > 0) body.source.file_id = source.fileId;
      const label = text(source.label || "", 256);
      if (label) body.source.label = label;
      const context = r.context;
      if (context && typeof context.title === "string" && context.title.trim()) {
        body.context = {title: context.title.trim().slice(0, 200)};
        if (Number.isInteger(context.season) && context.season >= 0 && context.season <= 10000) body.context.season = context.season;
        if (Number.isInteger(context.episode) && context.episode >= 0 && context.episode <= 100000) body.context.episode = context.episode;
      }
      const reply = await call("/v1/me/subtitle-translations", {method: "POST", body});
      const value = normalizeTranslation(reply && reply.translation);
      if (!value) throw fault("The catalog returned an invalid translation.", "failed");
      return value;
    }

    // Poll a running translation until it completes or fails. About 17 batches (one episode)
    // take one to two minutes; polls start at 3 s and back off to 10 s.
    async function waitFor(id, waitOptions) {
      const w = waitOptions || {};
      const signal = w.signal;
      const deadline = now() + (w.timeout || 15 * 60000);
      let interval = w.interval || 3000, transient = 0;
      for (;;) {
        if (signal && signal.aborted) throw fault("Stopped waiting for the translation.", "aborted");
        let value;
        try {
          value = await translation(id);
          transient = 0;
        } catch (error) {
          if ((error.code === "network" || error.code === "unavailable") && ++transient <= 3) value = null;
          else throw error;
        }
        if (value) {
          if (w.onProgress) w.onProgress(value);
          if (value.status === "complete") return value;
          if (value.status === "failed") throw Object.assign(fault(value.error || "The translation failed.", "failed"), {serverMessage: value.error || ""});
        }
        if (now() + interval > deadline) throw fault("The translation is taking too long.", "timeout");
        await wait(interval);
        interval = Math.min(10000, Math.round(interval * 1.5));
      }
    }

    // Lines already translated for an embedded track (by any device): seconds, ready to load.
    async function translatedCues(id, trackKey, target) {
      const tag = normalizeTarget(target);
      if (!tag) throw fault("Subtitles can't be translated into that language.", "unsupported");
      if (typeof trackKey !== "string" || !trackKeyPattern.test(trackKey)) throw fault("Unknown subtitle track.", "invalid");
      const body = await call("/v1/me/subtitle-translations/cues?media_id=" + encodeURIComponent(mediaId(id)) +
        "&track_key=" + encodeURIComponent(trackKey) + "&target_language=" + encodeURIComponent(tag));
      const cues = [];
      for (const cue of body && Array.isArray(body.cues) ? body.cues : []) {
        if (!cue || !Number.isFinite(cue.start_ms) || !Number.isFinite(cue.end_ms) || cue.end_ms <= cue.start_ms ||
            cue.start_ms < 0 || typeof cue.text !== "string" || !cue.text.trim()) continue;
        const line = {start: cue.start_ms / 1000, end: cue.end_ms / 1000, text: cue.text};
        if (typeof cue.source_text === "string" && cue.source_text) line.sourceText = cue.source_text;
        cues.push(line);
      }
      return {label: text(body && body.label || "", 256), cues};
    }

    // OpenSubtitles through the catalog (subtitle_search.go): the catalog holds the key and
    // works out the title, year, ids and episode from the media id. Items come back unranked.
    // purpose "prepare" marks background work, which the catalog refuses when downloads run low.
    async function search(id, languages, searchOptions) {
      const tags = [];
      for (const raw of languages || []) {
        const tag = language(raw);
        if (/^[a-z]{2,3}(?:-[a-z]{2})?$/.test(tag) && !tags.includes(tag) && tags.length < 10) tags.push(tag);
      }
      let path = "/v1/me/subtitle-search?media_id=" + encodeURIComponent(mediaId(id));
      if (tags.length) path += "&languages=" + encodeURIComponent(tags.join(","));
      if (searchOptions && searchOptions.purpose === "prepare") path += "&purpose=prepare";
      const body = await call(path, searchOptions && searchOptions.signal ? {signal: searchOptions.signal} : {});
      const identity = policy().parseIdentity(body && body.identity);
      if (!identity) throw fault("The catalog returned no title to search for.", "failed");
      return {identity, results: policy().parseResults(body && body.items)};
    }

    // One OpenSubtitles file as SubRip text, cached by the catalog per file id.
    async function file(id, fileId, lang, fileOptions) {
      if (!Number.isSafeInteger(fileId) || fileId <= 0) throw fault("Unknown subtitle file.", "invalid");
      let path = "/v1/me/subtitle-files/" + fileId + "?media_id=" + encodeURIComponent(mediaId(id));
      const tag = language(lang || "");
      if (tag) path += "&language=" + encodeURIComponent(tag);
      if (fileOptions && fileOptions.purpose === "prepare") path += "&purpose=prepare";
      const options = {responseType:"text"};
      if (fileOptions?.signal) options.signal = fileOptions.signal;
      const body = await call(path, options);
      if (typeof body !== "string" || !body.trim()) throw fault("The catalog returned an empty subtitle file.", "failed");
      return body;
    }

    // Translate lines now (3–6 s for up to 60); the catalog saves each one per track and language.
    // cues: [{startMs, endMs, text}] → [{startMs, endMs, sourceText, text}].
    async function translateCues(request) {
      const r = request || {};
      const target = normalizeTarget(r.target);
      if (!target) throw fault("Subtitles can't be translated into that language.", "unsupported");
      if (typeof r.trackKey !== "string" || !trackKeyPattern.test(r.trackKey)) throw fault("Unknown subtitle track.", "invalid");
      const source = language(r.trackLanguage || "");
      if (!source) throw fault("The subtitle's language is unknown.", "invalid");
      const cues = [];
      for (const cue of (r.cues || []).slice(0, 60)) {
        const startMs = Math.round(cue.startMs), endMs = Math.round(cue.endMs);
        const value = String(cue.text || "").replace(/\r/g, "").split("\n").map(line => line.replace(/[ \t]+$/, ""))
          .filter(line => line.trim()).join("\n").trim().slice(0, 1000);
        if (startMs >= 0 && endMs > startMs && value) cues.push({start_ms: startMs, end_ms: endMs, text: value});
      }
      if (!cues.length) return {label: "", cues: []};
      const track = {key: r.trackKey, language: source};
      const label = text(r.trackLabel || "", 200);
      if (label) track.label = label;
      const body = {media_id: mediaId(r.mediaId), track, target_language: target, cues};
      const previous = (r.previous || []).filter(line => typeof line === "string" && line.trim()).slice(-5).map(line => line.slice(0, 1000));
      if (previous.length) body.previous = previous;
      const context = r.context;
      if (context && typeof context.title === "string" && context.title.trim()) {
        body.context = {title: context.title.trim().slice(0, 200)};
        if (Number.isInteger(context.season) && context.season >= 0) body.context.season = context.season;
        if (Number.isInteger(context.episode) && context.episode >= 0) body.context.episode = context.episode;
      }
      const reply = await call("/v1/me/subtitle-translations/cues", {method: "POST", body});
      const out = [];
      for (const cue of reply && Array.isArray(reply.cues) ? reply.cues.slice(0, 6000) : []) {
        if (!cue || !Number.isFinite(cue.start_ms) || !Number.isFinite(cue.end_ms) || cue.start_ms < 0 || cue.end_ms < cue.start_ms ||
            typeof cue.text !== "string" || !cue.text.trim()) continue;
        out.push({startMs: cue.start_ms, endMs: cue.end_ms, sourceText: typeof cue.source_text === "string" ? cue.source_text : "",
          text: cue.text.trim().slice(0, 4000)});
      }
      return {label: text(reply && reply.label || "", 256), cues: out};
    }

    return {scope, preference, preferences, savePreference, removePreference, vodPreferences, saveAudio,
      translations, translation, content, translate, waitFor, translatedCues, search, file, translateCues};
  }

  const api = {bind, normalizeTarget, normalizeSelection, normalizePreference, normalizeTranslation,
    selectionForTranslation, translationIdOf, classify, TARGETS};
  if (typeof module !== "undefined" && module.exports) module.exports = api;
  if (root) root.TVSubtitleFeed = api;
})(typeof window !== "undefined" ? window : globalThis);
