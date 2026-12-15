// What a video file says about its own tracks: language, name and flags, read from the start of
// the file. AVPlay on the QN85D lists embedded subtitle tracks with no language, name or flags
// (`track_lang` is "", `fourCC` "text/plain" even for bitmaps), so on its own the TV can only say
// "Subtitle 3" and cannot tell a forced-only track from the full one. The container can.
//
// A track's `index` is its position among the file's tracks, which is AVPlay's track index and
// ffprobe's stream index (checked on the QN85D: MKV video 0, audio 1-9, text 10-52).
(function (root) {
  "use strict";

  // ------------------------------------------------------------------ Matroska / WebM (EBML)

  const ID = {
    EBML: 0x1A45DFA3, SEGMENT: 0x18538067, TRACKS: 0x1654AE6B, CLUSTER: 0x1F43B675,
    TRACK_ENTRY: 0xAE, TRACK_TYPE: 0x83, CODEC_ID: 0x86, NAME: 0x536E, LANGUAGE: 0x22B59C, LANGUAGE_BCP47: 0x22B59D,
    FLAG_DEFAULT: 0x88, FLAG_FORCED: 0x55AA, FLAG_HEARING: 0x55AB, FLAG_VISUAL: 0x55AC, FLAG_DESCRIPTIONS: 0x55AD,
    FLAG_ORIGINAL: 0x55AE, FLAG_COMMENTARY: 0x55AF, FLAG_ENABLED: 0xB9
  };
  const MAX_TRACKS = 128;

  // An element ID keeps its length marker; a size drops it. Returns null when the bytes end first.
  function vint(bytes, at, keepMarker) {
    if (at >= bytes.length) return null;
    const first = bytes[at];
    let length = 1, mask = 0x80;
    while (length <= 8 && !(first & mask)) { length++; mask >>= 1; }
    if (length > 8 || at + length > bytes.length) return null;
    let value = keepMarker ? first : first & (mask - 1), unknown = (first & (mask - 1)) === mask - 1;
    for (let i = 1; i < length; i++) {
      value = value * 256 + bytes[at + i];
      if (bytes[at + i] !== 0xFF) unknown = false;
    }
    return {value, length, unknown: !keepMarker && unknown};
  }

  function header(bytes, at) {
    const id = vint(bytes, at, true);
    if (!id || id.length > 4) return null;
    const size = vint(bytes, at + id.length, false);
    if (!size) return null;
    return {id: id.value, start: at + id.length + size.length, size: size.unknown ? Infinity : size.value};
  }

  function uint(bytes, start, size) {
    let value = 0;
    for (let i = 0; i < size && i < 8; i++) value = value * 256 + bytes[start + i];
    return value;
  }

  function text(bytes, start, size) {
    let out = "";
    const end = Math.min(start + size, start + 512);
    // UTF-8 names ("Français", "العربية"); invalid bytes become U+FFFD and are dropped below.
    try { out = new TextDecoder("utf-8").decode(bytes.subarray(start, end)); }
    catch (_) { for (let i = start; i < end; i++) out += String.fromCharCode(bytes[i]); }
    return out.replace(/\u0000[\s\S]*$/, "").replace(/[�\u0000-\u001F\u007F]/g, "").trim();
  }

  const kinds = {1: "video", 2: "audio", 17: "text"};

  function trackEntry(bytes, start, end, index) {
    // Matroska defaults: language "eng", default flag on, the other flags off.
    const track = {index, type: "other", codec: "", language: "eng", name: "", default: true, forced: false,
      hearingImpaired: false, visualImpaired: false, descriptions: false, original: false, commentary: false, enabled: true};
    let bcp47 = "";
    for (let at = start; at < end;) {
      const e = header(bytes, at);
      if (!e || e.size === Infinity || e.start + e.size > end) break;
      const {id, start: s, size} = e;
      if (id === ID.TRACK_TYPE) track.type = kinds[uint(bytes, s, size)] || "other";
      else if (id === ID.CODEC_ID) track.codec = text(bytes, s, size).slice(0, 40);
      else if (id === ID.NAME) track.name = text(bytes, s, size).slice(0, 80);
      else if (id === ID.LANGUAGE) track.language = text(bytes, s, size).slice(0, 16);
      else if (id === ID.LANGUAGE_BCP47) bcp47 = text(bytes, s, size).slice(0, 35);
      else if (id === ID.FLAG_DEFAULT) track.default = uint(bytes, s, size) !== 0;
      else if (id === ID.FLAG_FORCED) track.forced = uint(bytes, s, size) !== 0;
      else if (id === ID.FLAG_HEARING) track.hearingImpaired = uint(bytes, s, size) !== 0;
      else if (id === ID.FLAG_VISUAL) track.visualImpaired = uint(bytes, s, size) !== 0;
      else if (id === ID.FLAG_DESCRIPTIONS) track.descriptions = uint(bytes, s, size) !== 0;
      else if (id === ID.FLAG_ORIGINAL) track.original = uint(bytes, s, size) !== 0;
      else if (id === ID.FLAG_COMMENTARY) track.commentary = uint(bytes, s, size) !== 0;
      else if (id === ID.FLAG_ENABLED) track.enabled = uint(bytes, s, size) !== 0;
      at = s + size;
    }
    if (bcp47) track.language = bcp47;
    track.image = track.type === "text" && /^S_(?:HDMV\/PGS|VOBSUB|DVBSUB|IMAGE)/i.test(track.codec);
    return track;
  }

  // {format, tracks} once the whole Tracks element is in `bytes`; {format, need} when more bytes
  // would reach it; null when this is not Matroska or the tracks are not where they can be read.
  function matroska(bytes) {
    const ebml = header(bytes, 0);
    if (!ebml || ebml.id !== ID.EBML || ebml.size === Infinity) return null;
    const segment = header(bytes, ebml.start + ebml.size);
    if (!segment) return {format: "matroska", need: ebml.start + ebml.size + 12};
    if (segment.id !== ID.SEGMENT) return null;
    const segmentEnd = segment.size === Infinity ? Infinity : segment.start + segment.size;
    for (let at = segment.start; at < segmentEnd;) {
      const e = header(bytes, at);
      if (!e) return {format: "matroska", need: at + 12};
      // Tracks come before the first cluster in every muxer we know; past it there is nothing to find.
      if (e.id === ID.CLUSTER || e.size === Infinity) return null;
      if (e.id === ID.TRACKS) {
        const end = e.start + e.size;
        if (end > bytes.length) return {format: "matroska", need: end};
        const tracks = [];
        for (let t = e.start; t < end && tracks.length < MAX_TRACKS;) {
          const entry = header(bytes, t);
          if (!entry || entry.size === Infinity || entry.start + entry.size > end) break;
          if (entry.id === ID.TRACK_ENTRY) tracks.push(trackEntry(bytes, entry.start, entry.start + entry.size, tracks.length));
          t = entry.start + entry.size;
        }
        return {format: "matroska", tracks};
      }
      at = e.start + e.size;
    }
    return null;
  }

  // ------------------------------------------------------------------ names

  // ISO 639-2 bibliographic codes Matroska files use, as the terminology code Intl knows.
  const BIBLIOGRAPHIC = {alb: "sqi", arm: "hye", baq: "eus", bur: "mya", chi: "zho", cze: "ces", dut: "nld", fre: "fra",
    geo: "kat", ger: "deu", gre: "ell", ice: "isl", mac: "mkd", mao: "mri", may: "msa", per: "fas", rum: "ron",
    slo: "slk", tib: "bod", wel: "cym", scc: "srp", scr: "hrv"};

  // A BCP 47 tag ("en", "pt-BR", "zh-Hant") for a container language, "" for none or unknown.
  function languageTag(value) {
    let tag = typeof value === "string" ? value.trim().replace(/_/g, "-") : "";
    if (!tag || tag.length > 35) return "";
    const [base, ...rest] = tag.split("-");
    const lower = base.toLowerCase();
    if (/^(?:und|mul|zxx|mis|qaa)$/.test(lower)) return "";
    tag = [BIBLIOGRAPHIC[lower] || lower, ...rest].join("-");
    try { tag = Intl.getCanonicalLocales(tag)[0]; } catch (_) { return ""; }
    return tag.toLowerCase();
  }

  const displayNames = new Map();
  function displayName(tag, uiLanguage) {
    if (!tag) return "";
    try {
      const ui = uiLanguage || "en";
      if (!displayNames.has(ui)) displayNames.set(ui, new Intl.DisplayNames([ui], {type: "language"}));
      const name = displayNames.get(ui).of(tag);
      if (name && name.toLowerCase() !== tag) return name;
    } catch (_) { /* An old engine: the code is still better than nothing. */ }
    return tag;
  }

  const SDH = /\b(?:sdh|cc|hoh|hearing[ -]impaired|closed[ -]captions?)\b/i;
  const SDH_ALL = new RegExp(SDH.source, "gi");
  // The flag decides; a name counts only with a clear marker. "Signs & Songs" or "Foreign" in a
  // full track's name says nothing about it being forced-only.
  const FORCED = /\bforced\b|\bforeign[ -]parts?[ -]only\b/i;
  const FORCED_ALL = new RegExp(FORCED.source, "gi");
  const NOISE = /\b(?:subtitles?|subs?|full|complete|dialogue|srt|subrip|ass|ssa|pgs|utf-?8|text|default)\b/gi;
  const PUNCTUATION = /[()[\]{}|_/\\,;:–—-]+/g;

  // The sheet and the automatic pick ask often (53 tracks on Slow Horses); a track's name never changes.
  const named = new WeakMap();
  function trackName(track, uiLanguage) {
    if (!track || typeof track !== "object") return "";
    const key = uiLanguage || "en", cached = named.get(track);
    if (cached && cached.key === key) return cached.name;
    const name = computeName(track, uiLanguage);
    named.set(track, {key, name});
    return name;
  }

  function computeName(track, uiLanguage) {
    const tag = languageTag(track.language);
    const language = displayName(tag, uiLanguage);
    const raw = String(track.name || "").replace(/\s+/g, " ").trim().slice(0, 80);
    const sdh = !!track.hearingImpaired || SDH.test(raw);
    const forced = !!track.forced || FORCED.test(raw);
    // What the muxer's name adds beyond the language and the flags ("Latin American", "Mandarin
    // Simplified", "Director's commentary"); plain word filtering, no per-track regular expressions.
    const known = new Set([tag, String(track.language || "").toLowerCase()].concat(language.toLowerCase().split(" ")));
    let extra = raw.replace(SDH_ALL, " ").replace(FORCED_ALL, " ").replace(NOISE, " ").replace(PUNCTUATION, " ")
      .split(" ").filter(word => word && !known.has(word.toLowerCase())).join(" ").slice(0, 32).trim();
    if (extra.length < 2) extra = "";
    const commentary = !!track.commentary || /commentary/i.test(extra);
    const details = [language ? extra : "", sdh && "SDH", commentary && !/commentary/i.test(extra) && "Commentary"].filter(Boolean);
    let label = language ? language + (details.length ? " (" + details.join(", ") + ")" : "") : [extra].concat(details).filter(Boolean).join(" · ");
    if (forced) label = (label || "Subtitles") + " · Forced";
    return label;
  }

  const AUDIO_CODECS = [[/^A_EAC3|x-eac3|ec-3|^eac3$/i, "Dolby Digital Plus"], [/^A_AC3|x-ac3|ac-3|^ac3$/i, "Dolby Digital"],
    [/^A_TRUEHD|truehd/i, "Dolby TrueHD"], [/^A_DTS|dts/i, "DTS"], [/^A_AAC|aac/i, "AAC"], [/^A_OPUS|opus/i, "Opus"],
    [/^A_FLAC|flac/i, "FLAC"], [/^A_MPEG\/L3|mp3/i, "MP3"]];
  // A codec name a viewer may recognise, or "" (AVPlay calls AAC and MP3 alike "audio/mpeg").
  function audioCodec(codec) {
    const value = String(codec || "");
    if (/^audio\/mpeg$/i.test(value)) return "";
    const found = AUDIO_CODECS.find(([pattern]) => pattern.test(value));
    return found ? found[1] : "";
  }

  // Why a subtitle track can't be shown here: AVPlay drops styled ASS/SSA tracks from its list
  // (checked on the QN85D) and draws no picture-based ones through its text callback.
  function unsupportedReason(track) {
    if (!track || track.type !== "text") return "";
    if (track.image || /^(?:hdmv_pgs_subtitle|dvd_subtitle|dvb_subtitle|xsub)$/i.test(track.codec)) return "picture-based";
    if (/^S_TEXT\/(?:ASS|SSA)|^(?:ass|ssa)$/i.test(track.codec)) return "styled";
    return "";
  }

  // The catalog's probe of an episode (`stream_tracks.tracks`, ffprobe names) as file tracks.
  function fromProbe(tracks) {
    if (!Array.isArray(tracks)) return null;
    const out = tracks.filter(t => t && Number.isInteger(t.index) && t.index >= 0 && (t.kind === "audio" || t.kind === "subtitle"))
      .slice(0, MAX_TRACKS).map(t => ({index: t.index, type: t.kind === "audio" ? "audio" : "text", codec: String(t.codec || "").slice(0, 32),
        language: String(t.language || "").slice(0, 35), name: String(t.title || "").slice(0, 64), default: !!t.default, forced: !!t.forced,
        hearingImpaired: !!t.hearing_impaired, visualImpaired: !!t.visual_impaired, commentary: !!t.commentary,
        // The catalog's name for the codec ("Dolby Digital Plus"), when it gives one.
        codecLabel: /^[\w .+()-]{2,40}$/.test(String(t.codec_label || "")) ? String(t.codec_label) : "",
        image: /^(?:hdmv_pgs_subtitle|dvd_subtitle|dvb_subtitle|xsub)$/i.test(String(t.codec || ""))}));
    return out.length ? out : null;
  }

  // ------------------------------------------------------------------ AVPlay's list ↔ the file's

  // A Map from AVPlay track index to the file's track. AVPlay keeps the file's own numbering
  // (Slow Horses: text 10-52 = Matroska tracks 10-52; Dune with 5 ASS tracks: audio stays 1),
  // so the index is tried first and accepted only if every track lands on one of its own kind.
  // Otherwise, the same count in order among the tracks AVPlay can list.
  function matchTracks(avTracks, fileTracks, type) {
    const kind = type === "AUDIO" ? "audio" : "text";
    const map = new Map();
    const listed = Array.isArray(avTracks) ? avTracks.filter(t => t && t.type === type) : [];
    const own = Array.isArray(fileTracks) ? fileTracks.filter(t => t && t.type === kind) : [];
    if (!listed.length || !own.length) return map;
    const byIndex = new Map(fileTracks.map(t => [t.index, t]));
    // The file's numbering, only if what AVPlay leaves out is what it can't play (styled or
    // picture subtitles): otherwise AVPlay numbers something else (an MP4's data streams).
    const listedIndexes = new Set(listed.map(t => Number(t.index)));
    const unlistedOk = own.every(t => listedIndexes.has(t.index) || unsupportedReason(t));
    if (unlistedOk && listed.every(t => byIndex.get(Number(t.index))?.type === kind)) {
      for (const t of listed) map.set(t.index, byIndex.get(Number(t.index)));
      return map;
    }
    for (const candidates of [own.filter(t => kind !== "text" || unsupportedReason(t) !== "styled"), own]) {
      if (candidates.length !== listed.length) continue;
      listed.forEach((t, i) => map.set(t.index, candidates[i]));
      return map;
    }
    return map;
  }

  // ------------------------------------------------------------------ remembered per title

  const MEMORY_KEY = "openiptv.tv.media-tracks.v1";
  const MEMORY_ROWS = 60;
  const MEMORY_DAYS = 60;
  const MEMORY_BYTES = 256 << 10;
  const FLAGS = ["default", "forced", "hearingImpaired", "commentary", "visualImpaired", "image", "original", "descriptions"];

  function pack(tracks) {
    return tracks.filter(t => t.type === "audio" || t.type === "text").slice(0, MAX_TRACKS).map(t => [t.index, t.type === "audio" ? "a" : "s",
      String(t.language || "").slice(0, 16), String(t.name || "").slice(0, 64), FLAGS.reduce((bits, flag, i) => bits | (t[flag] ? 1 << i : 0), 0),
      String(t.codec || "").slice(0, 24)]);
  }

  function unpack(rows) {
    if (!Array.isArray(rows)) return null;
    const tracks = [];
    for (const row of rows.slice(0, MAX_TRACKS)) {
      if (!Array.isArray(row) || !Number.isInteger(row[0]) || row[0] < 0 || (row[1] !== "a" && row[1] !== "s")) return null;
      const track = {index: row[0], type: row[1] === "a" ? "audio" : "text", language: String(row[2] || ""), name: String(row[3] || ""),
        codec: String(row[5] || "")};
      FLAGS.forEach((flag, i) => { track[flag] = !!(Number(row[4]) & 1 << i); });
      tracks.push(track);
    }
    return tracks;
  }

  function memory(storage, now = () => Date.now()) {
    function rows() {
      try {
        const data = storage && storage.getItem(MEMORY_KEY);
        const parsed = data && data.length <= 4 * MEMORY_BYTES ? JSON.parse(data) : null;
        const cutoff = now() - MEMORY_DAYS * 864e5;
        return Array.isArray(parsed) ? parsed.filter(r => r && typeof r.k === "string" && r.at > cutoff && Array.isArray(r.t)) : [];
      } catch (_) { return []; }
    }
    return {
      get(key) {
        if (!key) return null;
        const row = rows().find(r => r.k === key);
        return row ? unpack(row.t) : null;
      },
      set(key, tracks) {
        if (!key || typeof key !== "string" || key.length > 200 || !Array.isArray(tracks)) return;
        const next = [{k: key, at: now(), t: pack(tracks)}].concat(rows().filter(r => r.k !== key)).slice(0, MEMORY_ROWS);
        // Oldest titles go first when the list grows past its budget (a 128-track file is ~10 KB).
        let text = JSON.stringify(next);
        while (next.length > 1 && text.length > MEMORY_BYTES) { next.pop(); text = JSON.stringify(next); }
        try { storage && storage.setItem(MEMORY_KEY, text); } catch (_) { /* Full storage: names next time. */ }
      },
      forget(key) {
        const kept = rows().filter(r => r.k !== key);
        try { storage && storage.setItem(MEMORY_KEY, JSON.stringify(kept)); } catch (_) {}
      }
    };
  }

  // ------------------------------------------------------------------ audio: which track plays

  // The household's rule for a title whose audio nobody has picked yet:
  //   "original" — the title's original language when the file has it: an English film plays in
  //                English even when its copy marks a Persian or Arabic dub as the default;
  //   "dub"      — the household's languages first: Arabic, then Persian, then English.
  // The viewer's own pick for the film, series or channel wins either way. Flip this one line.
  const AUDIO_DEFAULT = "original";
  const HOUSEHOLD_AUDIO = ["ar", "fa", "en"];
  // What this provider's copies are dubbed into: with another language beside them and nothing
  // naming the original, a track in one of these is taken for the dub.
  const DUB_LANGUAGES = ["ar", "fa"];
  const primaryTag = tag => String(tag || "").toLowerCase().split("-")[0];

  // The title's original language: the catalog's when known, else the track the file flags as
  // original, else the one language a file carries beside household dubs (several: the file's
  // default among them, else the first, as muxers put the original first). "" when unknown.
  function originalAudioLanguage(tracks, known) {
    const main = (tracks || []).filter(t => t && t.language && !t.commentary && !t.description);
    if (known && main.some(t => primaryTag(t.language) === primaryTag(known))) return primaryTag(known);
    const flagged = main.find(t => t.original);
    if (flagged) return primaryTag(flagged.language);
    const languages = Array.from(new Set(main.map(t => primaryTag(t.language))));
    const others = languages.filter(l => !DUB_LANGUAGES.includes(l));
    if (!others.length || others.length === languages.length) return "";
    const candidates = main.filter(t => others.includes(primaryTag(t.language)));
    return primaryTag((candidates.find(t => t.fileDefault) || candidates[0]).language);
  }

  // The track to start in when the viewer hasn't picked one, or null to keep the file's default.
  // tracks: the player's audio rows {index, language, selected, fileDefault, original, commentary,
  // description}; options: {original (catalog), tvLanguage (the TV's audio menu), live, policy}.
  // A live channel has no "original": its own default, or the TV's language. Commentary and audio
  // description are never chosen for the viewer.
  function defaultAudio(tracks, options) {
    const o = options || {};
    const main = (tracks || []).filter(t => t && !t.commentary && !t.description);
    const inLanguage = lang => {
      const wanted = primaryTag(lang);
      const same = wanted ? main.filter(t => primaryTag(t.language) === wanted) : [];
      return same.find(t => t.selected) || same.find(t => t.fileDefault) || same[0] || null;
    };
    if (o.live) return inLanguage(o.tvLanguage);
    if ((o.policy || AUDIO_DEFAULT) === "dub") return inLanguage(o.tvLanguage) || HOUSEHOLD_AUDIO.map(inLanguage).find(Boolean) || null;
    return inLanguage(originalAudioLanguage(main, o.original)) || inLanguage(o.tvLanguage);
  }

  // The track for a pick remembered as {language, channels, index, commentary, description}:
  // the same language and kind (same layout when there are several), or null when this file has
  // none. A pick without a language only holds for the same track number.
  function chosenAudio(tracks, choice) {
    if (!choice) return null;
    const wanted = primaryTag(choice.language);
    const same = (tracks || []).filter(t => t && (wanted ? primaryTag(t.language) === wanted : !t.language));
    const kind = same.filter(t => !!t.commentary === !!choice.commentary && !!t.description === !!choice.description);
    return kind.find(t => t.index === choice.index) ||
      (wanted ? kind.find(t => choice.channels && t.channels === choice.channels) || kind.find(t => t.selected) || kind[0] || null : null);
  }

  // The audio the viewer picked, per film ("movie:<id>"), series ("series:<id>") or channel
  // ("live:<id>"), per viewer on this TV. Newest first, 200 per viewer, 16 viewers.
  const AUDIO_KEY = "openiptv.tv.audio-choices.v1";
  const AUDIO_ROWS = 200;
  function audioMemory(storage, viewer) {
    const scope = typeof viewer === "string" && viewer && viewer.length <= 512 ? viewer : "device";
    function all() {
      try {
        const data = storage && storage.getItem(AUDIO_KEY);
        const parsed = data && data.length <= 64 << 10 ? JSON.parse(data) : null;
        return parsed && typeof parsed === "object" && !Array.isArray(parsed) ? parsed : {};
      } catch (_) { return {}; }
    }
    // Search the bounded, newest-first history once. Only an explicit list of
    // matching movies or series may lend a choice. Never carry a track number
    // to a different file, even between two episodes in the same series.
    function lookup(key, aliases, episode) {
      const rows = key ? all()[scope] : null;
      if (!Array.isArray(rows)) return null;
      const prefix = /^(movie|series):/.exec(key)?.[0];
      const others = new Set(prefix && Array.isArray(aliases) ? aliases.filter(k => typeof k === "string" && k.startsWith(prefix)) : []);
      for (const r of rows) {
        if (!r || (r.k !== key && !others.has(r.k))) continue;
        const sameFile = r.k === key && (!episode || episode === r.e);
        const language = languageTag(r.l);
        if (!sameFile && !language) continue;
        return {changedAt: Number.isSafeInteger(r.t) ? r.t : 0,
          choice:{language, channels:Number.isInteger(r.c) ? r.c : 0, index:sameFile && Number.isInteger(r.i) ? r.i : -1,
            commentary:r.m === 1, description:r.d === 1}};
      }
      return null;
    }
    return {
      lookup,
      get(key) { return lookup(key)?.choice || null; },
      set(key, choice, episode) {
        if (!key || typeof key !== "string" || key.length > 200 || !choice) return;
        const data = all();
        const row = {k: key, l: String(choice.language || "").slice(0, 35), c: Number.isInteger(choice.channels) ? choice.channels : 0,
          i: Number.isInteger(choice.index) ? choice.index : -1};
        if (choice.commentary) row.m = 1;
        if (choice.description) row.d = 1;
        if (Number.isSafeInteger(choice.picked)) row.t = choice.picked;
        if (typeof episode === "string" && episode.length <= 200) row.e = episode;
        const kept = Array.isArray(data[scope]) ? data[scope].filter(r => r && r.k !== key) : [];
        delete data[scope];
        const others = Object.keys(data).slice(-15);
        const next = {};
        for (const name of others) next[name] = data[name];
        next[scope] = [row].concat(kept).slice(0, AUDIO_ROWS);
        // Keep the serialized value below the reader's limit on multi-viewer TVs.
        let json = JSON.stringify(next);
        while (json.length > 64 << 10 && others.length) { delete next[others.shift()]; json = JSON.stringify(next); }
        while (json.length > 64 << 10) { next[scope].splice(-20); json = JSON.stringify(next); }
        try { storage && storage.setItem(AUDIO_KEY, json); } catch (_) { /* Full storage: asked again next time. */ }
      }
    };
  }

  // ------------------------------------------------------------------ reading

  // Reads the start of `url` until the track list is complete, then cancels the request and waits
  // (briefly) for the cancel, so the provider's single connection is free before AVPlay opens.
  // Resolves null on anything unexpected, and never later than `timeoutMs` plus that wait.
  // `signal` (the player's session) stops it early. Without AbortController there is no read.
  async function read(url, options = {}) {
    const fetcher = options.fetch || (typeof fetch === "function" ? fetch : null);
    // The caller's window decides (an engine without AbortController gets no read).
    const AbortCtl = "AbortController" in options ? options.AbortController : (typeof AbortController === "function" ? AbortController : null);
    const maxBytes = Math.min(Math.max(options.maxBytes || 1 << 20, 64 << 10), 4 << 20);
    if (!fetcher || !AbortCtl || typeof url !== "string" || !/^https?:\/\//i.test(url)) return null;
    const setTimer = options.setTimeout || setTimeout, clearTimer = options.clearTimeout || clearTimeout;
    const controller = new AbortCtl(), outer = options.signal, STOP = {};
    if (outer && outer.aborted) return null;
    let stopNow, timer = 0, reader = null;
    const stopped = new Promise(resolve => { stopNow = () => resolve(STOP); });
    timer = setTimer(stopNow, options.timeoutMs || 2500);
    if (outer) outer.addEventListener("abort", stopNow, {once: true});
    // A reader that ignores the abort can't hold the player: every wait races the stop.
    const race = promise => Promise.race([promise, stopped]);
    try {
      const res = await race(fetcher(url, {headers: {Range: "bytes=0-" + (maxBytes - 1)}, cache: "no-store", credentials: "omit",
        referrerPolicy: "no-referrer", signal: controller.signal}));
      if (res === STOP || !res || (res.status !== 200 && res.status !== 206) || !res.body) return null;
      reader = res.body.getReader();
      let bytes = new Uint8Array(Math.min(256 << 10, maxBytes)), length = 0, need = 64;
      for (;;) {
        const chunk = await race(reader.read());
        if (chunk === STOP || chunk.done) return null;
        const value = chunk.value;
        if (length + value.length > bytes.length) {
          const grown = new Uint8Array(Math.min(maxBytes, Math.max(bytes.length * 2, length + value.length)));
          grown.set(bytes.subarray(0, length));
          bytes = grown;
        }
        const take = Math.min(value.length, bytes.length - length);
        bytes.set(value.subarray(0, take), length);
        length += take;
        if (length < need && length < maxBytes) continue;
        const parsed = matroska(bytes.subarray(0, length));
        if (!parsed) return null;
        if (parsed.tracks) return parsed;
        need = parsed.need;
        if (need > maxBytes || length >= maxBytes) return null;
      }
    } catch (_) {
      return null;
    } finally {
      clearTimer(timer);
      if (outer) outer.removeEventListener("abort", stopNow);
      let cancelling = null;
      try { cancelling = reader ? Promise.resolve(reader.cancel()).catch(() => {}) : null; } catch (_) {}
      controller.abort();
      if (cancelling) {
        let wait = 0;
        await Promise.race([cancelling, new Promise(resolve => { wait = setTimer(resolve, options.cancelWaitMs || 300); })]);
        clearTimer(wait);
      }
    }
  }

  const api = {matroska, languageTag, trackName, audioCodec, unsupportedReason, matchTracks, fromProbe, memory, read,
    AUDIO_DEFAULT, originalAudioLanguage, defaultAudio, chosenAudio, audioMemory};
  if (typeof module !== "undefined" && module.exports) module.exports = api;
  root.TVMediaTracks = api;
}(typeof window !== "undefined" ? window : globalThis));
