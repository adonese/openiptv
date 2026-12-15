/* Subtitle decisions, ported from the Android app so both clients choose the same file:
 * OpenSubtitles ranking and the strict one-press and automatic picks (SubtitleModels.kt,
 * QuickSubtitles.kt, AutomaticEpisodeSubtitles.kt), track matching and the exact-vs-series
 * policy (SubtitlePreferences.kt), next-episode gating (NextEpisodeSubtitlePreparation.kt),
 * following another version (SubtitleVersionFollow.kt), the sync strip (PlayerSubtitleSync.kt),
 * one copy of each line on screen (SubtitleOnScreenLines.kt), line direction
 * (SubtitleTextDirection.kt) and translation batching (LiveSubtitleTranslation.kt).
 *
 * Pure functions only: no DOM, storage or network. Times are milliseconds.
 */
(function (root) {
  "use strict";

  const MAX_SUBTITLE_DELAY_MS = 600000;

  // ------------------------------------------------------------ languages

  const ALIASES = {eng: "en", ara: "ar", spa: "es", fra: "fr", fre: "fr", deu: "de", ger: "de", ita: "it", por: "pt",
    tur: "tr", fas: "fa", per: "fa"};
  const LABELS = {english: "en", arabic: "ar", spanish: "es", french: "fr", german: "de", italian: "it", portuguese: "pt",
    turkish: "tr", persian: "fa", farsi: "fa"};
  const UNKNOWN = new Set(["und", "unk", "mis", "mul", "zxx", "qaa"]);
  const searchLanguage = /^[a-z]{2,3}(?:-[a-z]{2})?$/;

  function tag(raw) { return String(raw || "").trim().replace(/_/g, "-").toLowerCase(); }
  function primary(raw) {
    const head = tag(raw).split("-")[0];
    return ALIASES[head] || head;
  }
  // "pt_BR" → "pt-br", "eng" → "en": the primary language plus any region.
  function automaticLanguage(raw) {
    const value = tag(raw), dash = value.indexOf("-");
    return primary(value) + (dash >= 0 && value.slice(dash + 1) ? "-" + value.slice(dash + 1) : "");
  }
  function fromLabel(raw) {
    const label = String(raw || "").trim().toLowerCase();
    for (const [name, code] of Object.entries(LABELS)) {
      if (label === name || label.startsWith(name + " ") || label.startsWith(name + " (")) return code;
    }
    return "";
  }

  // Accent- and punctuation-free lowercase words, for comparing titles.
  function normalizedText(raw) {
    return String(raw || "").normalize("NFKD").replace(/\p{M}+/gu, "").toLowerCase()
      .replace(/[^\p{L}\p{N}]+/gu, " ").trim().replace(/\s+/g, " ");
  }

  // ------------------------------------------------------------ results from the catalog proxy

  const count = v => Number.isSafeInteger(v) && v >= 0 ? v : 0;
  const optionalInt = v => Number.isSafeInteger(v) && v >= 0 ? v : null;
  const str = (v, max) => typeof v === "string" ? v.slice(0, max || 256) : "";
  const kind = v => v === "movie" || v === "episode" ? v : null;

  // /v1/me/subtitle-search items → results; anything without a file is dropped.
  function parseResults(items) {
    const out = [];
    for (const item of Array.isArray(items) ? items : []) {
      if (!item || !Number.isSafeInteger(item.file_id) || item.file_id <= 0) continue;
      out.push({
        id: str(item.id, 160) || String(item.file_id), subtitleId: str(item.subtitle_id, 128), fileId: item.file_id,
        fileName: str(item.file_name), language: tag(item.language).slice(0, 16), release: str(item.release),
        featureTitle: str(item.feature_title), parentTitle: str(item.parent_title), featureYear: optionalInt(item.feature_year),
        season: optionalInt(item.season), episode: optionalInt(item.episode), featureType: kind(item.feature_type),
        imdbId: str(item.imdb_id, 32), tmdbId: optionalInt(item.tmdb_id), downloads: count(item.downloads),
        rating: Number.isFinite(item.rating) ? item.rating : null, hearingImpaired: item.hearing_impaired === true,
        trusted: item.trusted === true, machineTranslated: item.machine_translated === true, aiTranslated: item.ai_translated === true,
        hashMatch: item.hash_match === true, fps: Number.isFinite(item.fps) ? item.fps : null,
        // The provider marks files that only carry foreign-language parts (signs, a few lines).
        foreignPartsOnly: item.foreign_parts_only === true
      });
      if (out.length >= 120) break;
    }
    return out;
  }

  function parseIdentity(raw) {
    if (!raw || !kind(raw.type) || typeof raw.title !== "string" || !raw.title.trim()) return null;
    return {type: raw.type, title: raw.title.trim().slice(0, 200), year: optionalInt(raw.year), season: optionalInt(raw.season),
      episode: optionalInt(raw.episode), imdbId: str(raw.imdb_id, 32), tmdbId: optionalInt(raw.tmdb_id),
      runtimeMs: optionalInt(raw.runtime_ms)};
  }

  const scopedById = identity => /^(?:tt)?[0-9]+$/.test(identity.imdbId || "") || identity.tmdbId > 0;

  // ------------------------------------------------------------ ranking

  function score(result, identity, languages) {
    let total = 0;
    const wanted = normalizedText(identity.title);
    const titles = [result.featureTitle, result.parentTitle].map(normalizedText).filter(Boolean);
    if (titles.includes(wanted)) total += 60;
    else if (titles.some(t => t.includes(wanted) || wanted.includes(t))) total += 25;
    if (identity.type === result.featureType) total += 18;
    if (identity.year != null && identity.year === result.featureYear) total += 12;
    if (identity.type === "episode") {
      if (identity.season != null) total += identity.season === result.season ? 30 : -45;
      if (identity.episode != null) total += identity.episode === result.episode ? 40 : -65;
    }
    const index = (languages || []).map(tag).indexOf(tag(result.language));
    if (index >= 0) total += 20 - Math.min(index, 10) * 2;
    if (result.hashMatch) total += 80;
    if (result.trusted) total += 8;
    if (result.machineTranslated) total -= 8;
    if (result.aiTranslated) total -= 4;
    if (result.foreignPartsOnly) total -= 200;      // never above a file with the dialogue
    if (result.rating != null) total += Math.max(0, Math.min(10, result.rating)) * 0.8;
    total += Math.min(12, Math.log(Math.max(0, result.downloads) + 1));
    return total;
  }

  function rank(results, identity, languages) {
    return results.map(result => ({result, value: score(result, identity, languages)}))
      .sort((a, b) => b.value - a.value || b.result.downloads - a.result.downloads || a.result.fileId - b.result.fileId)
      .map(entry => entry.result);
  }

  // maxWith(compareBy(key).thenBy(downloads).thenByDescending(fileId)): more downloads, then the lower file id.
  function best(results, key) {
    let winner = null;
    for (const result of results) {
      if (!winner) { winner = result; continue; }
      const a = key(result), b = key(winner);
      if (a > b || a === b && (result.downloads > winner.downloads ||
          result.downloads === winner.downloads && result.fileId < winner.fileId)) winner = result;
    }
    return winner;
  }

  // The file offered for one language without searching: exactly this movie or episode, or none.
  function matchingFiles(identity, results, language) {
    const wanted = primary(language);
    if (!wanted || !identity) return [];
    const title = normalizedText(identity.title), scoped = scopedById(identity);
    const titleMatches = raw => {
      const t = normalizedText(raw);
      return !!t && (t === title || t.includes(title) || title.includes(t));
    };
    // A signs-only file is never picked (or translated) for the viewer: it shows almost nothing.
    return results.filter(r => r.fileId > 0 && !r.foreignPartsOnly && primary(r.language) === wanted && (identity.type === "episode" ?
      identity.season != null && identity.episode != null && r.featureType === "episode" &&
        r.season === identity.season && r.episode === identity.episode &&
        (r.parentTitle ? normalizedText(r.parentTitle) === title : r.featureTitle && titleMatches(r.featureTitle) ? true : scoped) :
      r.featureType !== "episode" && (scoped || titleMatches(r.featureTitle)) &&
        (identity.year == null || r.featureYear == null || Math.abs(identity.year - r.featureYear) <= 1)));
  }

  function quickCandidate(identity, results, language) {
    // Most viewers want plain dialogue; SDH stays one press away in the list.
    return best(matchingFiles(identity, results, language), r => score(r, identity, [language]) + (r.hearingImpaired ? 0 : 10));
  }

  function timingAlternatives(identity, results, file) {
    const selected = results.find(r => r.fileId === file.fileId) || file;
    const files = matchingFiles(identity, results, file.language).filter(r =>
      automaticLanguage(r.language) === automaticLanguage(file.language) && !!r.hearingImpaired === !!selected.hearingImpaired &&
      (!r.machineTranslated && !r.aiTranslated || selected.machineTranslated || selected.aiTranslated) &&
      (identity.type !== "episode" || !namesAnotherEpisode(r, identity.season, identity.episode)));
    const seen = new Set([file.fileId]);
    return rank(files, identity, [file.language]).filter(r => {
      if (seen.has(r.fileId)) return false;
      seen.add(r.fileId);
      return true;
    }).slice(0, 2);
  }

  function sameSeries(result, identity) {
    const parent = normalizedText(result.parentTitle), title = normalizedText(identity.title);
    if (parent) return parent === title;
    if (normalizedText(result.featureTitle) === title) return true;
    return scopedById(identity);   // a parent-id search is already scoped by the provider
  }

  // A series' automatic choice for one episode: never another episode, season or series.
  function bestAutomaticEpisode(identity, results, policy) {
    if (!identity || identity.type !== "episode") return null;
    const wanted = automaticLanguage(policy.language);
    const candidates = results.filter(r => r.fileId > 0 && !r.foreignPartsOnly && r.featureType === "episode" && r.season === identity.season &&
      r.episode === identity.episode && automaticLanguage(r.language) === wanted && sameSeries(r, identity));
    return best(candidates, r => score(r, identity, [policy.language]) + (r.hearingImpaired === !!policy.hearingImpaired ? 15 : 0));
  }

  const episodeTags = [/(?<![a-z0-9])s(\d{1,2})[ ._-]?e(\d{1,3})(?![0-9])/gi, /(?<![a-z0-9])(\d{1,2})x(\d{2,3})(?![0-9])/gi];
  // A release or file name tagged for an episode (S01E02, 1x02) that isn't this one.
  function namesAnotherEpisode(result, season, episode) {
    return [result.release, result.fileName].some(name => {
      const found = [];
      for (const pattern of episodeTags) for (const m of String(name || "").matchAll(pattern)) found.push([Number(m[1]), Number(m[2])]);
      return found.length > 0 && !found.some(([s, e]) => s === season && e === episode);
    });
  }

  // Files in `language` for exactly this series, season and episode, best first. No machine or AI
  // translations; plain dialogue before SDH; a regional language must match its region.
  function strictEpisodeCandidates(identity, results, language) {
    if (!identity || identity.type !== "episode" || identity.season == null || identity.episode == null) return [];
    const wanted = automaticLanguage(language);
    if (!primary(wanted)) return [];
    const matches = raw => wanted.includes("-") ? automaticLanguage(raw) === wanted : primary(raw) === primary(wanted);
    return results.filter(r => r.fileId > 0 && !r.foreignPartsOnly && r.featureType === "episode" && r.season === identity.season &&
      r.episode === identity.episode && matches(r.language) && sameSeries(r, identity) &&
      !r.machineTranslated && !r.aiTranslated && !namesAnotherEpisode(r, identity.season, identity.episode))
      .map(r => ({r, value: score(r, identity, [language]) + (r.hearingImpaired ? 0 : 15)}))
      .sort((a, b) => b.value - a.value || b.r.downloads - a.r.downloads || a.r.fileId - b.r.fileId).map(e => e.r);
  }

  // ------------------------------------------------------------ embedded tracks

  // Tracks are {trackId, language, label, mimeType, roleFlags, selectionFlags, accessibilityChannel}.
  function normalizedTrack(t) {
    return {trackId: String(t.trackId || "").trim(), language: String(t.language || "").trim().toLowerCase(),
      label: String(t.label || "").trim().toLowerCase(), mimeType: String(t.mimeType || "").trim().toLowerCase(),
      roleFlags: t.roleFlags | 0, selectionFlags: t.selectionFlags | 0,
      accessibilityChannel: Number.isInteger(t.accessibilityChannel) ? t.accessibilityChannel : -1};
  }

  function semanticScore(wanted, candidate) {
    let identity = 0;
    if (wanted.language && wanted.language === candidate.language) identity += 48;
    else if (primary(wanted.language) && primary(wanted.language) === primary(candidate.language)) identity += 40;
    if (wanted.label && wanted.label === candidate.label) identity += 28;
    if (wanted.roleFlags && wanted.roleFlags === candidate.roleFlags) identity += 16;
    if (!identity) return 0;
    let total = identity;
    if (wanted.mimeType && wanted.mimeType === candidate.mimeType) total += 12;
    if (wanted.selectionFlags && wanted.selectionFlags === candidate.selectionFlags) total += 4;
    if (wanted.accessibilityChannel >= 0 && wanted.accessibilityChannel === candidate.accessibilityChannel) total += 8;
    return total;
  }

  // A stable match for a saved track, or null when the best match is ambiguous.
  function bestTrackIndex(preference, candidates) {
    if (!candidates.length) return null;
    const wanted = normalizedTrack(preference), all = candidates.map(normalizedTrack);
    if (wanted.trackId) {
      const exact = all.map((c, i) => c.trackId === wanted.trackId ? i : -1).filter(i => i >= 0);
      if (exact.length === 1) return exact[0];
    }
    const scores = all.map(c => semanticScore(wanted, c)), top = Math.max(...scores);
    if (top <= 0) return null;
    const winners = scores.map((s, i) => s === top ? i : -1).filter(i => i >= 0);
    return winners.length === 1 ? winners[0] : null;
  }

  // One deterministic track for a language: exact tag, then the default flag, then the first.
  function preferredTrackIndex(language, candidates) {
    const wantedTag = tag(language), wanted = primary(wantedTag);
    if (!wanted) return null;
    let found = null;
    candidates.forEach((candidate, index) => {
      const candidateTag = tag(candidate.language);
      const candidatePrimary = primary(candidateTag) || fromLabel(candidate.label);
      if (candidatePrimary !== wanted) return;
      const entry = {index, exact: candidateTag === wantedTag ? 1 : 0, flagged: (candidate.selectionFlags & 1) ? 1 : 0};
      if (!found || entry.exact > found.exact || entry.exact === found.exact && entry.flagged > found.flagged) found = entry;
    });
    return found ? found.index : null;
  }

  // Track ids belong to one episode: another episode's id can't pick another language.
  function inheritedTrackIndex(wanted, candidates) {
    if (!String(wanted.language || "").trim()) return bestTrackIndex(Object.assign({}, wanted, {trackId: ""}), candidates);
    const matching = candidates.map((c, i) => preferredTrackIndex(wanted.language, [c]) !== null ? i : -1).filter(i => i >= 0);
    const tracks = matching.map(i => candidates[i]);
    let selected = bestTrackIndex(Object.assign({}, wanted, {trackId: ""}), tracks);
    if (selected === null) selected = preferredTrackIndex(wanted.language, tracks);
    return selected === null ? null : matching[selected];
  }

  // Preferences: {kind: "OFF"|"EMBEDDED"|"OPEN_SUBTITLES", changedAt, eventId, ...}. A downloaded
  // file is exact to one episode; a series can only hold OFF or an embedded language.
  function resolvedPreference(exact, series) {
    if (exact && exact.kind === "OPEN_SUBTITLES") return exact;
    const inheritable = series && series.kind !== "OPEN_SUBTITLES" ? series : null;
    const options = [exact, inheritable].filter(Boolean);
    if (!options.length) return null;
    return options.reduce((a, b) => b.changedAt > a.changedAt || b.changedAt === a.changedAt && b.eventId > a.eventId ? b : a);
  }

  // ------------------------------------------------------------ series policy and next episode

  // When an episode may fetch its series' online choice: no exact choice, a series embedded
  // language, and (unless lazily falling back) the online policy made with that same choice.
  function automaticEpisodeRequest({mediaId, identity, exact, series, policy, allowEmbeddedFallback}) {
    if (!identity || identity.type !== "episode" || identity.season == null || identity.episode == null || exact ||
        !series || series.kind !== "EMBEDDED") return null;
    const online = policy && policy.eventId === series.eventId ? policy : null;
    const effective = online || (allowEmbeddedFallback ? {eventId: series.eventId, language: series.language || "", hearingImpaired: false} : null);
    if (!effective || !searchLanguage.test(automaticLanguage(effective.language)) ||
        automaticLanguage(series.language) !== automaticLanguage(effective.language)) return null;
    return {mediaId, identity, series, policy: effective, embeddedFallback: !online};
  }

  // A loading or empty track list is not evidence the language is missing.
  function needsEmbeddedFallback(request, tracksReady, candidates) {
    return !!(request && request.embeddedFallback && tracksReady && preferredTrackIndex(request.policy.language, candidates) === null);
  }

  const PROVIDER_CODES = {GR: "el", IR: "fa", QC: "fr"};
  const head = /^(?:\[([A-Z0-9+/_|-]{1,14})\]|([A-Z0-9+/_|-]{1,14}))(?: - |:\s+)(.+)$/;
  // True when a provider copy is labelled for the language: burned-in subtitles ("AR-SUBS"), or a
  // market section ("4K-AR", "AR") whose copies show or speak it. A second track would double it.
  function copyCarriesLanguage(title, language) {
    const wanted = primary(language);
    const match = head.exec(String(title || "").normalize("NFKC").trim());
    if (!wanted || !match) return false;
    return (match[1] || match[2]).split(/[-_/|+]/).some(token => {
      const upper = token.toUpperCase();
      return (PROVIDER_CODES[upper] || primary(upper)) === wanted;
    });
  }

  const SOURCE_LANGUAGE = "en";
  // Whether to prepare the next episode's subtitle, and how: always from a verified English file.
  function nextEpisodeDecision(request, copyTitles, audioLanguage) {
    if (request.embeddedFallback) return {skip: "no_online_series_choice"};
    const target = automaticLanguage(request.policy.language), targetPrimary = primary(target);
    if (!searchLanguage.test(target) || targetPrimary === SOURCE_LANGUAGE) return {skip: "target_is_source_language"};
    const audio = audioLanguage ? primary(audioLanguage) : "";
    if (audio && !UNKNOWN.has(audio) && audio === targetPrimary) return {skip: "audio_in_target_language"};
    if ((copyTitles || []).some(t => copyCarriesLanguage(t, targetPrimary))) return {skip: "copy_carries_target_language"};
    const id = request.identity;
    if (!id || id.type !== "episode" || id.season == null || id.episode == null) return {skip: "no_episode_numbers"};
    return {plan: {sourceLanguage: SOURCE_LANGUAGE, targetLanguage: target, acceptProviderFile: !request.policy.translated}};
  }

  // Real watching, not a zap: 5 min played, or 90 s within the last 10 min.
  function demandReached(playedMs, positionMs, durationMs) {
    if (playedMs >= 5 * 60000) return true;
    return playedMs >= 90000 && durationMs > 0 && positionMs >= 0 && positionMs <= durationMs && durationMs - positionMs <= 10 * 60000;
  }

  // ------------------------------------------------------------ versions of one title

  const COPY_PREFIX = "version:";
  const isVersionCopy = p => !!p && String(p.eventId || "").startsWith(COPY_PREFIX);
  const newestFirst = (a, b) => b.changedAt - a.changedAt || (b.eventId > a.eventId ? 1 : b.eventId < a.eventId ? -1 : 0);

  // The choice on another version this one should follow, or null to keep its own.
  function choiceToFollow(own, others, accepts) {
    if (own && !isVersionCopy(own)) return null;
    return others.filter(p => !isVersionCopy(p) && accepts(p)).sort(newestFirst)[0] || null;
  }

  // FNV-1a over the fields; stable, so following the same choice twice writes nothing new.
  function digest(text) {
    let h1 = 0x811c9dc5, h2 = 0x01000193;
    for (let i = 0; i < text.length; i++) {
      const c = text.charCodeAt(i);
      h1 = Math.imul(h1 ^ c, 16777619) >>> 0;
      h2 = Math.imul(h2 ^ c, 2246822519) >>> 0;
    }
    return h1.toString(16).padStart(8, "0") + h2.toString(16).padStart(8, "0");
  }
  function versionCopy(source, mediaId) {
    const key = [source.eventId, mediaId, source.kind, source.resultId || "", String(source.fileId || 0),
      String(source.delayMs || 0), source.language || ""].join("\u0000");
    return Object.assign({}, source, {mediaId, eventId: COPY_PREFIX + digest(key)});
  }

  // Timing for a newly chosen file from what the viewer already timed: this version before others;
  // the same file as is, otherwise another file aligned by speech rhythm (`alignedDelay`). A zero
  // offset on another version is not evidence. files: {fileId, delayMs, origin, cues()}.
  function seedTiming(targetFileId, targetCues, own, others, anchorMs, alignedDelay) {
    let target = null;
    const targetList = () => target || (target = targetCues() || []);
    for (const group of [own ? [own] : [], others || []]) {
      const same = group.find(f => targetFileId > 0 && f.fileId === targetFileId && (f === own || f.delayMs !== 0));
      if (same) return {delayMs: same.delayMs, origin: same.origin};
      for (const candidate of group) {
        if (!candidate.delayMs) continue;
        const reference = candidate.cues();
        if (!reference) continue;
        if (!targetList().length) return {delayMs: 0, origin: "none"};
        const delay = alignedDelay(reference, candidate.delayMs, targetList(), anchorMs);
        if (delay !== null && delay !== undefined) return {delayMs: delay, origin: candidate.origin};
      }
    }
    return {delayMs: 0, origin: "none"};
  }

  // ------------------------------------------------------------ the sync strip

  const FINE_STEP = 100, FAST_STEP = 500, FAST_AFTER = 1500, HOLD_INTERVAL = 100;
  // Presses move 0.1 s; a hold repeats steadily and speeds up to 0.5 s. Crossing zero lands on
  // zero, and a hold stops there until released, so the original timing is easy to find.
  function nudger() {
    let heldDirection = 0, holdStartedAt = 0, lastStepAt = 0, stoppedAtZero = false;
    return function nudge(currentMs, direction, repeat, eventTimeMs) {
      const held = repeat > 0 && direction === heldDirection;
      if (!held) { heldDirection = direction; holdStartedAt = eventTimeMs; stoppedAtZero = false; }
      else if (stoppedAtZero || eventTimeMs - lastStepAt < HOLD_INTERVAL) return null;
      lastStepAt = eventTimeMs;
      const step = held && eventTimeMs - holdStartedAt >= FAST_AFTER ? FAST_STEP : FINE_STEP;
      const next = Math.max(-MAX_SUBTITLE_DELAY_MS, Math.min(MAX_SUBTITLE_DELAY_MS, currentMs + direction * step));
      if (currentMs !== 0 && (next === 0 || (currentMs > 0) !== (next > 0))) {
        if (held) stoppedAtZero = true;
        return 0;
      }
      return next;
    };
  }

  function formatOffset(ms) {
    const magnitude = Math.abs(ms), digits = magnitude % 100 === 0 ? 1 : 2;
    const number = (magnitude / 1000).toFixed(digits);
    return ms > 0 ? "+" + number + " s" : ms < 0 ? "−" + number + " s" : number + " s";
  }
  const syncCaption = ms => ms > 0 ? "Subtitles later" : ms < 0 ? "Subtitles earlier" : "Original timing";
  const timingSummary = ms => ms === 0 ? "Original timing" : formatOffset(ms) + " · " + (ms > 0 ? "later" : "earlier");

  // What a remote key does while the strip is open. Null leaves it to the player (volume etc.).
  function syncKeyAction(key) {
    return {ArrowLeft: "earlier", ArrowRight: "later", ArrowDown: "replay", ArrowUp: "reset", Enter: "mark",
      Back: "done", Escape: "done", Backspace: "done", BrowserBack: "done",
      MediaPlayPause: "toggle", " ": "toggle", MediaPlay: "play", MediaPause: "pause", MediaRewind: "seekBack",
      MediaFastForward: "seekForward", ChannelUp: "consume", ChannelDown: "consume", PreviousChannel: "consume",
      MediaTrackNext: "consume", MediaTrackPrevious: "consume"}[key] || null;
  }

  // ------------------------------------------------------------ lines on screen

  function wordKey(text) {
    return String(text || "").replace(/<[^>]+>/g, "").toLowerCase().replace(/[^\p{L}\p{N}]+/gu, "");
  }
  const lineKey = text => text == null ? null : wordKey(text) || String(text).trim();

  // Which of the lines on screen to draw, as blocks of indices. The same words in the same place
  // show once; different default-position lines in one place stack; positioned lines stand alone.
  // lines: [{key, placement, defaultLine}].
  function linesToDraw(lines) {
    if (lines.length < 2) return lines.map((_, i) => [i]);
    const blocks = [], stacks = new Map(), kept = new Set();
    lines.forEach((line, index) => {
      if (line.key && kept.has(line.placement + ":" + line.key)) return;
      if (line.key) kept.add(line.placement + ":" + line.key);
      if (line.key == null || !line.defaultLine) { blocks.push([index]); return; }
      if (!stacks.has(line.placement)) { stacks.set(line.placement, blocks.length); blocks.push([index]); }
      else blocks[stacks.get(line.placement)].push(index);
    });
    return blocks;
  }

  // The direction of one line from its first strong character, like Android's FIRSTSTRONG_LTR.
  const rtl = /[֐-׿؀-޿߀-ࣿיִ-﷿ﹰ-﻿]/;
  function lineDirection(text) {
    for (const ch of String(text || "").replace(/<[^>]+>/g, "")) {
      if (rtl.test(ch)) return "rtl";
      if (/\p{L}/u.test(ch)) return "ltr";
    }
    return "";
  }

  // ------------------------------------------------------------ translation batches

  // When to send lines still waiting for a translation: once 25 wait, a line is 15 s from showing,
  // or the oldest waited 4 s. Lines already gone are never sent. cues: {startMs, endMs, text}.
  function liveBatch(pending, positionMs, waitingSinceMs, nowMs, flushCount = 25, leadMs = 15000, maxWaitMs = 4000) {
    const useful = pending.filter(c => c.endMs >= positionMs).sort((a, b) => a.startMs - b.startMs || a.endMs - b.endMs);
    if (!useful.length) return [];
    const due = useful.length >= flushCount || useful[0].startMs - positionMs <= leadMs ||
      (waitingSinceMs != null && nowMs - waitingSinceMs >= maxWaitMs);
    return due ? useful.slice(0, 60) : [];
  }

  // "<trackId>|<language>|<label>": the catalog's name for one track of a copy.
  function trackKey(trackId, language, label) {
    const key = [trackId, language, label].map(p => String(p || "").trim().toLowerCase().replace(/[^a-z0-9._:|-]+/g, "-")
      .replace(/^-+|-+$/g, "")).join("|").slice(0, 200);
    return key || "track";
  }

  // Short words for a translation failure; transport details never reach the viewer. The daily
  // limit says when it resets, in the TV's own clock ("Try again after 3:30 PM" / "tomorrow after
  // 3:30 PM"); a translation that failed on the server keeps the server's own sentence.
  // options: {now, time: epoch ms → "3:30 PM"}.
  function translationError(error, options) {
    const code = error && error.code, o = options || {};
    const words = value => typeof value === "string" ? value.replace(/\s+/g, " ").trim().slice(0, 200) : "";
    if (code === "limit") {
      const at = Number(error.retryAt), now = o.now ? o.now() : Date.now();
      const clock = at > now && at - now < 3 * 864e5 && o.time ? o.time(at) : "";
      if (clock) {
        const day = date => new Date(date).toDateString();
        const when = day(at) === day(now) ? "after " + clock : day(at) === day(now + 864e5) ? "tomorrow after " + clock : "";
        if (when) return "Daily translation limit reached. Try again " + when + ".";
      }
      return "Daily translation limit reached. Try again later.";
    }
    if (code === "failed" && words(error.serverMessage)) {
      const said = words(error.serverMessage);
      return /[.!?]$/.test(said) ? said : said + ".";
    }
    return {too_large: "This subtitle is too long to translate.",
      unsupported: "This subtitle can't be translated.", invalid: "This subtitle can't be translated.",
      not_found: "Subtitle translation isn't available on this server yet.",
      unavailable: "Subtitle translation is unavailable right now. Try again later.",
      network: "Couldn't reach the server. Check the connection and try again.",
      timeout: "The translation is taking too long. Try again."}[code] || "Translation didn't work. Try again.";
  }

  // ------------------------------------------------------------ labels

  const MAX_QUICK = 3;
  // The quick row: the preferred language first, then extras, without repeats; English when empty.
  function quickLanguages(preferred, extras) {
    const out = [];
    for (const raw of [preferred].concat(extras || [])) {
      const code = automaticLanguage(raw);
      if (!searchLanguage.test(code) || code === "all" || UNKNOWN.has(code) || out.includes(code)) continue;
      out.push(code);
      if (out.length >= MAX_QUICK) break;
    }
    return out.length ? out : ["en"];
  }

  function compactCount(value) {
    if (value >= 1e6) return (value / 1e6).toFixed(1).replace(".0", "") + "M";
    if (value >= 10000) return Math.floor(value / 1000) + "K";
    if (value >= 1000) return (value / 1000).toFixed(1).replace(".0", "") + "K";
    return String(value);
  }

  // "Ozark.S01E03.WEBRip" — the release, else the file name without its extension.
  function resultTitle(result) {
    return result.release || String(result.fileName || "").replace(/\.[^.]+$/, "") || "Untitled subtitle";
  }
  function resultFacts(result) {
    const facts = [];
    if (result.foreignPartsOnly) facts.push("Signs and foreign parts only");
    if (result.machineTranslated || result.aiTranslated) facts.push("Machine translated");
    if (result.hashMatch) facts.push("Matches this file");
    if (result.downloads > 0) facts.push(compactCount(result.downloads) + " downloads");
    if (result.rating > 0) facts.push("★ " + result.rating.toFixed(1));
    if (result.trusted) facts.push("Trusted");
    if (result.hearingImpaired) facts.push("SDH");
    return facts;
  }

  const api = {MAX_SUBTITLE_DELAY_MS, tag, primary, automaticLanguage, fromLabel, normalizedText, parseResults, parseIdentity,
    score, rank, quickCandidate, timingAlternatives, bestAutomaticEpisode, namesAnotherEpisode, strictEpisodeCandidates, bestTrackIndex,
    preferredTrackIndex, inheritedTrackIndex, resolvedPreference, automaticEpisodeRequest, needsEmbeddedFallback,
    copyCarriesLanguage, nextEpisodeDecision, demandReached, isVersionCopy, choiceToFollow, versionCopy, seedTiming,
    nudger, formatOffset, syncCaption, timingSummary, syncKeyAction, wordKey, lineKey, linesToDraw, lineDirection,
    liveBatch, trackKey, translationError, quickLanguages, compactCount, resultTitle, resultFacts};
  if (typeof module !== "undefined" && module.exports) module.exports = api;
  if (root) root.TVSubtitlePolicy = api;
})(typeof window !== "undefined" ? window : globalThis);
