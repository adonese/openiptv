/* Direct M3U catalogs and HLS manifest URLs, both loaded from the TV. */
(function (root) {
  "use strict";

  const defaultGroup = {live: "Live TV", movie: "Movies", series: "Series"};
  const hlsTag = /^#EXT-X-(?:STREAM-INF|I-FRAME-STREAM-INF|MEDIA|TARGETDURATION|MEDIA-SEQUENCE|PLAYLIST-TYPE|ENDLIST|PART|PART-INF)\b/im;
  const progressive = /\.(?:mp4|m4v|mkv|webm|mov|avi|wmv|flv)$/i;

  function webUrl(raw, base) {
    try {
      const url = new URL(raw, base);
      if (/^https?:$/.test(url.protocol) && !url.username && !url.password) return url.href;
    } catch (_) {}
    return "";
  }

  function normalizeConfig(input) {
    const url = webUrl(String(input && input.url || "").trim());
    if (!url) throw new Error("Enter an HTTP or HTTPS playlist address.");
    const path = new URL(url).pathname;
    if (progressive.test(path) || /\.(ts|m4s|mp3|mpd|xml)$/i.test(path)) {
      throw new Error("Enter an M3U channel list or an HLS manifest URL.");
    }
    return {url};
  }

  function clean(text) {
    return text.trim().replace(/&amp;|&#38;|\\u0026/gi, "&").replace(/&quot;/gi, '"').replace(/&apos;/gi, "'");
  }

  function labelFromUrl(link, fallback) {
    const name = new URL(link).pathname.split("/").pop().replace(/\.[a-z0-9]+$/i, "");
    if (!name || /^(?:master|index|playlist|manifest|stream)$/i.test(name)) return fallback;
    try { return decodeURIComponent(name); } catch (_) { return fallback; }
  }

  function extinf(line) {
    const text = line.slice(line.indexOf(":") + 1);
    let quote = "", comma = text.length;
    for (let i = 0; i < text.length; i++) {
      const c = text[i];
      if (quote) { if (c === quote) quote = ""; }
      else if (c === '"' || c === "'") quote = c;
      else if (c === ",") { comma = i; break; }
    }
    const left = text.slice(0, comma);
    const attrs = Object.create(null);
    const attr = /([\w-]+)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s]+))/g;
    let match;
    while ((match = attr.exec(left))) {
      attrs[match[1].toLowerCase()] = clean(match[2] || match[3] || match[4] || "");
    }
    return {
      attrs, seconds: parseFloat(left) || 0, group: attrs["group-title"] || "",
      title: attrs["tvg-name"] || clean(text.slice(comma + 1))
    };
  }

  function kindOf(meta, path) {
    const attrs = meta.attrs;
    const type = (attrs.type || attrs["tvg-type"] || attrs["stream-type"] || attrs["content-type"] || attrs["media-type"] || "").toLowerCase();
    if (/^(?:movie|vod|video)$/.test(type)) return "movie";
    if (/^(?:series|show|episode)$/.test(type)) return "series";
    if (/^(?:live|channel|tv)$/.test(type)) return "live";
    const series = /(?:^|[\s/_-])(?:series|shows?|episodes?)(?:$|[\s/_-])/i;
    const movie = /(?:^|[\s/_-])(?:vod|movies?|cinema|films?)(?:$|[\s/_-])/i;
    if (series.test(path)) return "series";
    if (movie.test(path)) return "movie";
    if (series.test(meta.group) && !movie.test(meta.group)) return "series";
    if (progressive.test(path) || movie.test(meta.group) || meta.seconds > 0) return "movie";
    return "live";
  }

  // Store an opaque identifier alongside the actual playback URL. Credentials
  // inside playlist URLs never become DOM IDs, labels or error messages.
  function hash(text) {
    let a = 2166136261, b = 5381;
    for (let i = 0; i < text.length; i++) {
      const code = text.charCodeAt(i);
      a = Math.imul(a ^ code, 16777619);
      b = Math.imul(b, 33) ^ code;
    }
    return (a >>> 0).toString(36) + "-" + (b >>> 0).toString(36);
  }

  function newCatalog() {
    return {
      items: {live: [], movie: [], series: []}, groups: {live: new Map(), movie: new Map(), series: new Map()},
      playable: new Map(), seasons: new Map()
    };
  }

  function add(catalog, kind, group, item) {
    catalog.items[kind].push(item);
    if (!catalog.groups[kind].has(group)) catalog.groups[kind].set(group, []);
    catalog.groups[kind].get(group).push(item);
  }

  function addEntry(catalog, meta, stream, base, knownKind) {
    const url = new URL(stream);
    const kind = knownKind || kindOf(meta, url.pathname);
    const group = meta.group || defaultGroup[kind];
    const attrs = meta.attrs;
    const title = meta.title || labelFromUrl(stream, kind === "live" ? "Live stream" : "Video");
    const logo = attrs["tvg-logo"] || attrs.logo || attrs["channel-logo"] || attrs.poster || attrs.cover || attrs.icon;
    const item = {
      id: hash([kind, group, attrs["tvg-id"] || "", title, url.origin + url.pathname].join("\n")),
      kind, title, categoryId: group, image: logo ? webUrl(logo, base) : "", genre: attrs["tvg-genre"] || "",
      duration: Math.max(0, meta.seconds) * 1000, directUrl: stream, catchupDays: 0,
      extension: meta.extension || ((/\.([a-z0-9]{1,8})$/i.exec(url.pathname) || [])[1] || "").toLowerCase()
    };
    if (kind === "live" && /^\d{1,12}$/.test(attrs["tvg-chno"])) item.channelNumber = attrs["tvg-chno"];
    // Some entries share a name and route but select the channel in the query.
    const current = catalog.playable.get(item.id);
    if (current && current.directUrl !== stream) item.id += "-" + hash(stream);
    if (catalog.playable.has(item.id)) return;
    catalog.playable.set(item.id, item);
    if (kind !== "series") { add(catalog, kind, group, item); return; }

    // A direct M3U series entry is playable on its own. Where the playlist
    // identifies episodes, collect them under their series and season.
    const episode = /^(.*?)\s*[-:|.]?\s*S(\d{1,3})[ ._-]*E(\d{1,4})\b/i.exec(title);
    const seriesTitle = attrs["series-name"] || attrs["tvg-series"] || (episode && episode[1].trim()) || title;
    const seriesId = "s-" + hash(group + "\n" + seriesTitle);
    let seasons = catalog.seasons.get(seriesId);
    if (!seasons) {
      seasons = new Map();
      catalog.seasons.set(seriesId, seasons);
      add(catalog, kind, group, {kind, id: seriesId, title: seriesTitle, image: item.image, categoryId: group, genre: item.genre});
    }
    const season = Number(attrs["season-number"] || (episode && episode[2]) || 1);
    const seasonNumber = Number.isSafeInteger(season) && season >= 0 ? season : 1;
    if (!seasons.has(seasonNumber)) seasons.set(seasonNumber, []);
    const episodes = seasons.get(seasonNumber);
    const number = Number(attrs["episode-number"] || (episode && episode[3]) || episodes.length + 1);
    Object.assign(item, {kind: "episode", seriesId, seriesTitle, season: seasonNumber,
      number: Number.isSafeInteger(number) && number > 0 ? number : episodes.length + 1});
    episodes.push(item);
  }

  const emptyMeta = () => ({attrs: {}, title: "", group: "", seconds: 0});
  const unreadable = () => new Error("The URL did not return an M3U channel list or HLS manifest.");

  async function parse(response, source, base, isClosed, report, received) {
    let catalog = newCatalog(), firstLine = "", prefix = "", pending = "";
    let meta = emptyMeta(), header = false, blocked = false, skipped = false;
    let manifest = false, vod = false, seconds = 0, lines = 0;

    function line(raw) {
      const text = raw.trim();
      if (!text) return;
      if (!firstLine) {
        firstLine = text;
        if (/^[<{\[]/.test(text)) throw unreadable();
        header = /^#EXT(?:M3U|INF)(?:\s|:|$)/i.test(text);
      }
      if (!manifest && hlsTag.test(text)) {
        if (!/^#EXTM3U(?:\s|$)/i.test(firstLine)) throw unreadable();
        manifest = true;
        catalog = newCatalog(); // Even a late ENDLIST makes the original URL a single item.
      }
      if (/^#EXTINF:/i.test(text)) {
        const duration = /^#EXTINF:([\d.]+)/i.exec(text);
        if (duration) seconds += Number(duration[1]) || 0;
        if (!manifest) { meta = extinf(text); blocked = false; }
        return;
      }
      if (manifest) {
        if (/^#EXT-X-(?:ENDLIST|PLAYLIST-TYPE:VOD)\b/i.test(text)) vod = true;
        return;
      }
      if (/^#EXTGRP:/i.test(text)) { meta.group = clean(text.slice(8)); return; }
      if (text.startsWith("#")) {
        if (/^#(?:EXTHTTP:|EXTVLCOPT:http-(?:user-agent|referrer|origin)=|KODIPROP:[^=]*(?:license|_headers))/i.test(text)) blocked = true;
        return;
      }
      if (!header && !/^(?:https?:\/\/|[./]|[\w/%.-]+\.(?:m3u8|ts|mp4|mkv|webm)(?:[?#]|$))/i.test(text)) throw unreadable();
      const stream = webUrl(clean(text), base);
      if (stream && !blocked && !text.includes("|")) addEntry(catalog, meta, stream, base);
      else skipped = true;
      meta = emptyMeta();
      blocked = false;
    }

    async function chunk(text, done) {
      if (isClosed()) throw new Error("The playlist was closed.");
      if (prefix.length < 512) {
        prefix += (prefix ? text : text.trimStart()).slice(0, 512 - prefix.length);
        if (/[\u0000-\u0008]/.test(prefix)) throw unreadable();
      }
      const parts = text.split(/\r\n?|\n/);
      parts[0] = pending + parts[0];
      pending = done ? "" : parts.pop();
      for (const part of parts) {
        line(part);
        if (++lines % 1600 === 0) {
          report(catalog.playable.size);
          if (root.scheduler && root.scheduler.postTask) await root.scheduler.postTask(() => {});
          else await new Promise(resolve => setTimeout(resolve, 0));
          if (isClosed()) throw new Error("The playlist was closed.");
        }
      }
    }

    if (response.body && response.body.getReader) {
      const reader = response.body.getReader(), decoder = new TextDecoder();
      let done = false;
      try {
        while (!done) {
          let part;
          try { part = await reader.read(); } catch (_) { throw new Error("Could not read the playlist."); }
          done = part.done;
          received();
          // Bound the transient line array even if fetch delivers the whole file at once.
          const bytes = part.value;
          if (bytes) for (let i = 0; i < bytes.length; i += 65536) {
            await chunk(decoder.decode(bytes.subarray(i, i + 65536), {stream: true}), false);
          }
        }
        await chunk(decoder.decode(), true);
      } finally {
        if (!done) reader.cancel().catch(() => {});
        reader.releaseLock();
      }
    } else {
      let text;
      try { text = await response.text(); } catch (_) { throw new Error("Could not read the playlist."); }
      for (let i = 0; i < text.length; i += 65536) await chunk(text.slice(i, i + 65536), false);
      await chunk("", true);
    }
    if (!firstLine) throw unreadable();
    if (manifest) {
      const info = emptyMeta();
      info.extension = "m3u8";
      info.seconds = vod ? seconds : 0;
      addEntry(catalog, info, source, base, vod ? "movie" : "live");
    }
    if (!catalog.playable.size) {
      if (skipped) throw new Error("This playlist needs unsupported stream protocols, custom headers or DRM.");
      throw new Error("The playlist has no playable entries.");
    }
    return catalog;
  }

  function create(input, fetchImpl) {
    const config = normalizeConfig(input);
    const fetcher = fetchImpl || root.fetch.bind(root);
    let catalog, pending, controller, updated = 0, closed = false;

    const listeners = new Set();
    function report(count) {
      for (const listener of listeners) listener(count);
    }

    async function load() {
      controller = new AbortController();
      let timer;
      function received() {
        clearTimeout(timer);
        timer = setTimeout(() => controller.abort(), 45000);
      }
      received();
      try {
        let response;
        try {
          response = await fetcher(config.url, {signal: controller.signal, credentials: "omit", cache: "no-store", referrerPolicy: "no-referrer"});
        } catch (_) { throw new Error("Could not reach the playlist. Check the address and network connection."); }
        if (!response.ok) throw new Error("The playlist request failed (HTTP " + Number(response.status) + ").");
        const type = (response.headers.get("Content-Type") || "").split(";")[0].trim().toLowerCase();
        // Some PHP providers label a genuine playlist text/html. Validate text
        // from its contents, and release an obvious media body before reading it.
        if ((/^(?:image|video|audio)\//.test(type) && !type.includes("mpegurl")) || /(?:xml|json)$/.test(type)) {
          if (response.body && response.body.cancel) response.body.cancel().catch(() => {});
          throw unreadable();
        }
        const parsed = await parse(response, config.url, response.url || config.url, () => closed, report, received);
        if (closed) throw new Error("The playlist was closed.");
        catalog = parsed;
        updated = Date.now();
        return catalog;
      } catch (error) {
        if (controller.signal.aborted) throw new Error(closed ? "The playlist was closed." : "The playlist request timed out.");
        throw error;
      } finally {
        clearTimeout(timer);
        controller = null;
      }
    }

    async function data() {
      if (closed) throw new Error("The playlist was closed.");
      if (catalog && Date.now() - updated < 15 * 60000) return catalog;
      if (!pending) pending = load().finally(() => { pending = null; });
      return pending;
    }

    async function validate() { await data(); return {timezone: "", maxConnections: 0}; }
    async function categories(kind) {
      const groups = (await data()).groups[kind];
      return groups ? Array.from(groups.keys(), name => ({id: name, name})) : [];
    }
    async function list(kind, group, onProgress) {
      if (typeof onProgress === "function") listeners.add(onProgress);
      try {
        const c = await data();
        if (!c.groups[kind]) return [];
        return group ? c.groups[kind].get(group) || [] : c.items[kind];
      } finally { listeners.delete(onProgress); }
    }
    async function series(item) {
      const seasons = (await data()).seasons.get(item.id);
      if (!seasons) throw new Error("This series is no longer in the playlist.");
      return {item, seasons: Array.from(seasons.keys()).sort((a, b) => a - b).map(number => ({
        number, episodes: seasons.get(number).slice().sort((a, b) => a.number - b.number)
      }))};
    }
    function streamUrl(item, program) {
      if (closed) throw new Error("The playlist was closed.");
      if (program) throw new Error("Programme replay is unavailable for this playlist.");
      const current = item && catalog && catalog.playable.get(item.id);
      const url = item && webUrl((current || item).directUrl);
      if (!url || item.kind === "series") throw new Error("Choose a channel, movie or episode to play.");
      return url;
    }
    function close() {
      closed = true;
      catalog = null;
      if (controller) controller.abort();
    }
    return {validate, categories, list, series, movie: async item => (await data()).playable.get(item.id) || item,
      guide: async () => [], streamUrl, close};
  }

  const api = {normalizeConfig, create};
  if (typeof module !== "undefined" && module.exports) module.exports = api;
  else root.TVPlaylist = api;
})(typeof window !== "undefined" ? window : globalThis);
