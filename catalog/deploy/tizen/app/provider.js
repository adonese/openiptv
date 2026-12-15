/* Xtream is contacted from the TV. Only opening the player requests a media stream. */
(function (root) {
  "use strict";

  const actions = {
    live: ["get_live_categories", "get_live_streams"],
    movie: ["get_vod_categories", "get_vod_streams"],
    series: ["get_series_categories", "get_series"]
  };
  const day = 86400000;
  const minute = 60000;

  function string(value) {
    if (Array.isArray(value)) return value.map(string).find(Boolean) || "";
    if (typeof value !== "string" && typeof value !== "number") return "";
    const text = String(value).trim();
    return text === "null" ? "" : text;
  }

  function first(row, ...keys) {
    for (const key of keys) {
      const text = string(row && row[key]);
      if (text) return text;
    }
    return "";
  }

  function identifier(row, ...keys) {
    for (const key of keys) {
      const value = row && row[key];
      if (typeof value === "string" && string(value)) return string(value);
      if (Number.isSafeInteger(value)) return String(value);
    }
    return "";
  }

  function enabled(value) {
    return value === true || value === 1 || value === "1" || value === "true";
  }

  function normalizeConfig(input) {
    let url;
    try { url = new URL(String(input.baseUrl || "").trim()); }
    catch (_) { throw new Error("Enter a provider address starting with http:// or https://."); }
    if (!/^https?:$/.test(url.protocol) || !url.hostname || url.username || url.password) {
      throw new Error("Use an HTTP or HTTPS provider address and enter the login separately.");
    }
    // Pasted Xtream playlist/API URLs use literal plus signs in many passwords.
    const query = new URLSearchParams(url.search.slice(1).replace(/\+/g, "%2B"));
    let prefix = url.pathname.replace(/\/+$/, "").replace(/\/(get|player_api|xmltv)\.php$/i, "");
    let username = input.username || query.get("username") || "";
    let password = input.password || query.get("password") || "";
    // A direct channel, movie, episode or timeshift link carries the same login.
    const stream = /^(.*?)\/(?:live|movie|series|timeshift)\/([^/]+)\/([^/]+)\/.+$/i.exec(prefix);
    if (stream) {
      prefix = stream[1];
      try {
        username = username || decodeURIComponent(stream[2]);
        password = password || decodeURIComponent(stream[3]);
      } catch (_) { throw new Error("The provider link contains an invalid login."); }
    }
    if (!username || !password) throw new Error("Enter the provider username and password.");
    return {baseUrl: url.origin + prefix, username, password};
  }

  function badResponse() {
    const error = new Error("The provider returned an unreadable response.");
    error.name = "ProviderResponseError";
    return error;
  }

  function checked(body) {
    if (body && body.user_info && body.user_info.auth != null && !enabled(body.user_info.auth)) {
      const error = new Error("The provider rejected this login.");
      error.status = 401;
      throw error;
    }
    return body;
  }

  function rows(payload, wrappers) {
    if (Array.isArray(payload)) return payload;
    if (payload == null || payload === false) return [];
    if (typeof payload !== "object") throw badResponse();
    for (const key of wrappers || []) {
      if (Object.prototype.hasOwnProperty.call(payload, key)) return rows(payload[key]);
    }
    // PHP emits an object when a filtered collection has gaps in its integer keys.
    const keys = Object.keys(payload);
    if (!keys.every(key => /^\d+$/.test(key))) throw badResponse();
    return keys.map(key => payload[key]);
  }

  function httpUrl(value, base) {
    if (!value) return "";
    try {
      const url = new URL(value, base + "/");
      return /^https?:$/.test(url.protocol) ? url.href : "";
    } catch (_) { return ""; }
  }

  function artwork(raw, base, kind) {
    let value = raw;
    if (value.startsWith("[")) {
      try { value = string(JSON.parse(value)); } catch (_) { return ""; }
    }
    if (kind !== "live" && /^\/[\w.-]+\.(jpg|png|webp)$/i.test(value)) {
      return "https://image.tmdb.org/t/p/w500" + value;
    }
    return httpUrl(value, base);
  }

  function durationMs(row) {
    const seconds = Number(first(row, "duration_secs"));
    if (seconds > 0 && Number.isFinite(seconds)) return seconds * 1000;
    const value = first(row, "duration");
    if (!/^\d+(?::\d{1,2}){0,2}$/.test(value)) return 0;
    return value.split(":").reduce((total, n) => total * 60 + Number(n), 0) * 1000;
  }

  function extensionOf(value, fallback) {
    const ext = string(value).replace(/^\./, "").toLowerCase();
    return /^[a-z0-9]{1,10}$/.test(ext) ? ext : fallback;
  }

  function metadata(raw, base, kind) {
    const year = first(raw, "year", "releaseDate", "release_date", "releasedate").slice(0, 4);
    const rating = Number(first(raw, "rating")) || Number(first(raw, "rating_5based")) * 2;
    return {
      image: artwork(first(raw, "movie_image", "cover_big", "cover", "stream_icon", "poster", "image", "logo", "thumbnail"), base, kind),
      plot: first(raw, "plot", "description"),
      genre: first(raw, "genre"),
      year: /^\d{4}$/.test(year) ? year : "",
      rating: rating > 0 && rating <= 10 ? rating : 0,
      duration: durationMs(raw)
    };
  }

  function playbackFields(raw, base, kind, fallback) {
    const result = {extension: extensionOf(raw.container_extension, fallback)};
    const direct = first(raw, "direct_source");
    if (direct && (/^https?:\/\//i.test(direct) || direct.startsWith("/"))) {
      result.directUrl = httpUrl(direct, base);
    }
    if (kind === "live") {
      const days = Number(raw.tv_archive_duration);
      result.catchupDays = Number.isSafeInteger(days) && days > 0 &&
        (raw.tv_archive == null || enabled(raw.tv_archive)) ? days : 0;
    }
    return result;
  }

  function catalogBuilder(kind, categoryId, base, onProgress) {
    const result = [];
    const seen = new Set();
    const filterId = categoryId == null ? "" : String(categoryId);
    function append(raw) {
      const id = identifier(raw, kind === "series" ? "series_id" : "stream_id", "id");
      if (!id || seen.has(id)) return;
      const categories = raw.category_ids || (raw.category_id == null ? filterId : raw.category_id);
      const categoryIds = (Array.isArray(categories) ? categories : [categories]).map(string).filter(Boolean);
      if (filterId && categoryIds.length && !categoryIds.includes(filterId)) return;
      const item = Object.assign({
        kind, id, title: first(raw, "name", "title") || (kind === "live" ? "Channel " : "Title ") + id,
        categoryId: categoryIds[0] || filterId, categoryIds
      }, metadata(raw, base, kind));
      if (kind !== "series") {
        Object.assign(item, playbackFields(raw, base, kind, kind === "live" ? "ts" : "mp4"));
      }
      if (kind === "live") {
        item.channelNumber = first(raw, "channel_number", "tvg_chno", "tvg-chno", "num");
        item.epgChannelId = first(raw, "epg_channel_id", "tvg_id");
      }
      seen.add(id);
      result.push(item);
      // Give a cold Home shelf a small provider-ordered preview while the
      // complete, validated response continues to serve browse and search.
      if (onProgress && filterId && (result.length === 8 || result.length === 32)) {
        const pause = onProgress(result.length, result.slice());
        if (pause && typeof pause.then === "function") return pause;
      }
    }
    function report() { if (onProgress) onProgress(result.length); }
    return {append, result, report};
  }

  // Xtream's unfiltered arrays can be hundreds of megabytes. Decode one row at
  // a time so its original metadata and the full JSON string don't occupy the
  // TV heap alongside the catalog. Older engines and object envelopes still
  // accept the same response shapes through the regular JSON reader.
  async function readCatalog(response, builder, progress, isClosed) {
    async function yieldToRemote() {
      builder.report();
      if (root.scheduler && root.scheduler.postTask) await root.scheduler.postTask(() => {});
      else await new Promise(resolve => setTimeout(resolve, 0));
      if (isClosed()) throw new Error("The provider connection was closed.");
    }
    async function objectRows(payload) {
      const list = rows(checked(payload), ["items", "data"]);
      for (let i = 0; i < list.length; i++) {
        if (i && i % 600 === 0) await yieldToRemote();
        const pause = builder.append(list[i]);
        if (pause) await pause;
      }
    }
    if (!response.body || !response.body.getReader) {
      let payload;
      try { payload = await response.json(); } catch (_) { throw badResponse(); }
      await objectRows(payload);
      builder.report();
      return builder.result;
    }
    const reader = response.body.getReader(), decoder = new TextDecoder();
    const envelope = [];
    let mode = "", row = "", depth = 0, quoted = false, escaped = false;
    let ended = false, received = false, count = 0;
    try {
      while (!received) {
        let chunk;
        try { chunk = await reader.read(); } catch (_) { throw new Error("The provider transfer was interrupted."); }
        received = chunk.done;
        if (isClosed()) throw new Error("The provider connection was closed.");
        progress();
        const text = decoder.decode(chunk.value, {stream: !received});
        let from = 0;
        if (!mode) {
          const first = text.search(/\S/);
          if (first < 0) continue;
          mode = text[first] === "[" ? "array" : "envelope";
          from = first + 1;
        }
        if (mode === "envelope") { envelope.push(text); continue; }
        if (ended) {
          if (text.trim()) throw badResponse();
          continue;
        }
        // Hand ordinary provider objects to the native JSON parser in batches.
        // A candidate delimiter inside a nested object or a string fails JSON
        // validation. The stateful reader below handles that portion unchanged.
        while (text.length - from >= 4096 && row.length < 65536) {
          const end = text.lastIndexOf("}", Math.min(from + 65536, text.length - 1));
          if (end < from) break;
          let separator = end + 1;
          while (separator < text.length && /[ \t\r\n]/.test(text[separator])) separator++;
          if (text[separator] !== "," && text[separator] !== "]") break;
          let batch;
          try { batch = JSON.parse("[" + row + text.slice(from, end + 1) + "]"); }
          catch (_) { break; }
          for (const raw of batch) {
            const pause = builder.append(raw);
            if (pause) await pause;
            if (++count % 600 === 0) await yieldToRemote();
          }
          row = ""; depth = 0; quoted = false; escaped = false;
          from = separator + 1;
          if (text[separator] === "]") {
            if (text.slice(from).trim()) throw badResponse();
            ended = true;
            from = text.length;
            break;
          }
        }
        for (let i = from; i < text.length; i++) {
          const ch = text[i];
          if (quoted) {
            if (escaped) escaped = false;
            else if (ch === "\\") escaped = true;
            else if (ch === '"') quoted = false;
          } else if (ch === '"') quoted = true;
          else if (ch === "{" || ch === "[") depth++;
          else if (!depth && (ch === "," || ch === "]")) {
            const entry = (row + text.slice(from, i)).trim();
            if (entry) {
              let raw;
              try { raw = JSON.parse(entry); } catch (_) { throw badResponse(); }
              const pause = builder.append(raw);
              if (pause) await pause;
              if (++count % 600 === 0) await yieldToRemote();
            } else if (ch === "," || count) throw badResponse();
            row = "";
            from = i + 1;
            if (ch === "]") {
              ended = true;
              if (text.slice(from).trim()) throw badResponse();
              break;
            }
          } else if (ch === "}" || ch === "]") depth--;
        }
        if (!ended) row += text.slice(from);
      }
      if (mode === "envelope") {
        let value;
        try { value = JSON.parse(envelope.join("")); } catch (_) { throw badResponse(); }
        await objectRows(value);
      } else if (!ended) throw badResponse();
      builder.report();
      return builder.result;
    } finally {
      if (!received) reader.cancel().catch(() => {});
      reader.releaseLock();
    }
  }

  function enriched(item, raw, base) {
    const result = Object.assign({}, item);
    const info = metadata(raw, base, item.kind);
    for (const key of Object.keys(info)) {
      if (info[key]) result[key] = info[key];
    }
    result.title = first(raw, "name", "title") || result.title;
    if (item.title && item.title !== result.title) result.providerTitle = item.providerTitle || item.title;
    result.cast = first(raw, "cast", "actors") || result.cast || "";
    result.director = first(raw, "director") || result.director || "";
    const backdrop = artwork(first(raw, "backdrop_path", "backdrop"), base, item.kind);
    if (backdrop) result.backdrop = backdrop;
    return result;
  }

  function seriesDetails(payload, entry, base) {
    const item = enriched(entry, payload.info || {}, base);
    let seasons = payload.episodes;
    if ((seasons == null || seasons === false || seasons === "") && payload.info) seasons = [];
    if (!seasons || typeof seasons !== "object") throw badResponse();
    const groups = new Map();
    const seen = new Set();
    function add(raw, seasonIndex, episodeIndex) {
      const id = identifier(raw, "id", "episode_id");
      if (!id || seen.has(id)) throw badResponse();
      seen.add(id);
      const season = Number(first(raw, "season", "season_number") || seasonIndex);
      const number = Number(first(raw, "episode_num", "episode", "episode_number")) || episodeIndex + 1;
      if (!Number.isSafeInteger(season) || season < 0 || !Number.isSafeInteger(number)) throw badResponse();
      const info = metadata(raw.info || raw, base, "episode");
      const episode = Object.assign({
        kind: "episode", id, title: first(raw, "title", "name") || "Episode " + number,
        seriesId: item.id, seriesTitle: item.displayTitle || entry.title || item.title, season, number
      }, info, playbackFields(raw, base, "episode", "mp4"));
      if (item.displayTitle) episode.seriesDisplayTitle = item.displayTitle;
      episode.image = episode.image || item.image;
      if (!groups.has(season)) groups.set(season, []);
      groups.get(season).push(episode);
    }
    for (const key of Object.keys(seasons)) {
      const group = seasons[key];
      if (!/^\d+$/.test(key) || !group || typeof group !== "object") throw badResponse();
      if (identifier(group, "id", "episode_id")) {
        add(group, 1, Number(key)); // Some panels return a flat episode list.
      } else {
        for (const index of Object.keys(group)) {
          if (!/^\d+$/.test(index)) throw badResponse();
          add(group[index], Number(key), Number(index));
        }
      }
    }
    return {item, seasons: Array.from(groups.keys()).sort((a, b) => a - b).map(number => ({
      number, episodes: groups.get(number).sort((a, b) => a.number - b.number)
    }))};
  }

  function guideText(text) {
    if (!text || !/^[A-Za-z0-9+/_-]+={0,2}$/.test(text)) return text;
    try {
      const binary = atob(text.replace(/-/g, "+").replace(/_/g, "/"));
      const bytes = Uint8Array.from(binary, char => char.charCodeAt(0));
      const decoded = new TextDecoder("utf-8", {fatal: true}).decode(bytes).trim();
      if (decoded && !/[\u0000-\u0008\u000b\u000c\u000e-\u001f\u007f-\u009f]/.test(decoded)) return decoded;
    } catch (_) { /* Providers also send plain text which looks like base64. */ }
    return text;
  }

  function providerClock(zone) {
    if (!zone) return null;
    try {
      return new Intl.DateTimeFormat("en-GB", {
        timeZone: zone, year: "numeric", month: "2-digit", day: "2-digit",
        hour: "2-digit", minute: "2-digit", second: "2-digit", hour12: false
      });
    } catch (_) { return null; }
  }

  function clockParts(clock, time) {
    const p = {};
    for (const part of clock.formatToParts(time)) p[part.type] = part.value;
    if (p.hour === "24") p.hour = "00";
    return p;
  }

  function asUTC(p) {
    return Date.UTC(+p.year, +p.month - 1, +p.day, +p.hour, +p.minute, +p.second);
  }

  function guideTime(timestamp, wall, clock) {
    const numeric = Number(timestamp);
    const epoch = numeric > 0 && numeric < 1e12 ? numeric * 1000 : numeric;
    const validEpoch = epoch > 0 && Number.isFinite(new Date(epoch).getTime()) ? epoch : 0;
    const local = /^(\d{4})-(\d\d)-(\d\d)[ T](\d\d):(\d\d)(?::(\d\d))?$/.exec(wall);
    if (clock && local) {
      // Some panels report provider wall time as a UTC epoch. Keep a matching epoch
      // (including ambiguous DST times), otherwise resolve the advertised wall clock.
      const wanted = Date.UTC(+local[1], +local[2] - 1, +local[3], +local[4], +local[5], +(local[6] || 0));
      let guess = validEpoch || wanted;
      for (let i = 0; i < 3; i++) {
        const delta = wanted - asUTC(clockParts(clock, guess));
        if (!delta) return guess;
        guess += delta;
      }
    }
    if (validEpoch) return validEpoch;
    return /(?:Z|[+-]\d{2}:?\d{2})$/i.test(wall) ? Date.parse(wall.replace(" ", "T")) || 0 : 0;
  }

  function inArchive(item, program, now) {
    return item.kind === "live" && item.catchupDays > 0 && program.end > program.start &&
      program.start <= now && program.start >= now - item.catchupDays * day;
  }

  function programs(payload, item, clock) {
    const entries = payload && (payload.start || payload.start_timestamp) ? [payload] :
      rows(payload, ["epg_listings", "programs", "programmes", "items", "data"]);
    const result = [];
    const seen = new Set();
    const now = Date.now();
    for (const row of entries) {
      const start = guideTime(first(row, "start_timestamp", "start_unix", "start_ts"), first(row, "start", "start_time", "start_date"), clock);
      const end = guideTime(first(row, "stop_timestamp", "end_timestamp", "stop_unix", "end_unix", "end_ts"), first(row, "end", "stop", "end_time", "stop_time"), clock);
      if (!start || !(end > start) || seen.has(start)) continue;
      seen.add(start);
      const program = {
        id: identifier(row, "id", "program_id", "epg_id") || String(start),
        channelId: item.id, title: guideText(first(row, "title", "name")) || "Programme",
        description: guideText(first(row, "description", "desc", "plot")), start, end
      };
      program.catchup = !!clock && inArchive(item, program, now);
      result.push(program);
    }
    return result.sort((a, b) => a.start - b.start);
  }

  function create(input, fetchImpl) {
    const config = normalizeConfig(input);
    const base = config.baseUrl;
    const fetcher = fetchImpl || root.fetch.bind(root);
    const controllers = new Set();
    let closed = false;
    let clock = null;
    let account = null;
    let accountRequest = null;
    let formats = [];

    async function request(action, extra, catalog) {
      if (closed) throw new Error("The provider connection was closed.");
      const url = new URL(base + "/player_api.php");
      url.searchParams.set("username", config.username);
      url.searchParams.set("password", config.password);
      if (action) url.searchParams.set("action", action);
      for (const key of Object.keys(extra || {})) url.searchParams.set(key, extra[key]);
      const controller = new AbortController();
      controllers.add(controller);
      let timer;
      function progress() {
        clearTimeout(timer);
        timer = setTimeout(() => controller.abort(), catalog ? 90000 : 45000);
      }
      progress();
      try {
        let response;
        try {
          response = await fetcher(url.href, {signal: controller.signal, credentials: "omit", cache: "no-store", referrerPolicy: "no-referrer"});
        } catch (_) {
          throw new Error("Could not reach the provider. Check the address and network connection.");
        }
        if (!response.ok) {
          const status = Number(response.status);
          const error = new Error(status === 401 || status === 403 ? "The provider rejected this login." :
            "The provider could not complete the request (HTTP " + status + ").");
          error.status = status;
          throw error;
        }
        if (catalog) return await readCatalog(response, catalog, progress, () => closed);
        let body;
        try { body = await response.json(); } catch (_) { throw badResponse(); }
        return checked(body);
      } catch (error) {
        if (controller.signal.aborted) throw new Error(closed ? "The provider connection was closed." : "The provider request timed out.");
        throw error;
      } finally {
        clearTimeout(timer);
        controllers.delete(controller);
      }
    }

    async function validate() {
      if (!accountRequest) {
        accountRequest = request().then(body => {
          const user = body && body.user_info;
          if (!user || !enabled(user.auth)) throw new Error("The provider did not confirm this login.");
          const expires = Number(first(user, "exp_date"));
          if (/^(expired|disabled|banned|inactive)$/i.test(first(user, "status")) || (expires > 0 && expires * 1000 <= Date.now())) {
            throw new Error("The provider reports that this subscription is inactive.");
          }
          const zone = first(body.server_info, "timezone");
          clock = providerClock(zone);
          formats = Array.isArray(user.allowed_output_formats) ? user.allowed_output_formats.map(f => string(f).toLowerCase()) : [];
          // Settings › About shows the end date and stream limit when the panel reports them.
          account = {timezone: clock ? zone : "", maxConnections: Number(user.max_connections) || 0, expires: expires > 0 ? expires * 1000 : 0};
          return account;
        }).finally(() => { accountRequest = null; });
      }
      return accountRequest;
    }

    async function categories(kind) {
      if (!Object.prototype.hasOwnProperty.call(actions, kind)) throw new Error("Unknown library.");
      const payload = await request(actions[kind][0]);
      const result = [];
      const seen = new Set();
      for (const row of rows(payload, ["items", "data"])) {
        const id = identifier(row, "category_id", "id");
        if (!id || seen.has(id)) continue;
        seen.add(id);
        result.push({id, name: first(row, "category_name", "name") || "Uncategorized"});
      }
      return result;
    }

    async function list(kind, categoryId, onProgress) {
      if (!Object.prototype.hasOwnProperty.call(actions, kind)) throw new Error("Unknown library.");
      const extra = categoryId != null && categoryId !== "" ? {category_id: categoryId} : {};
      return request(actions[kind][1], extra, catalogBuilder(kind, categoryId, base, onProgress));
    }

    async function movie(item) {
      const payload = await request("get_vod_info", {vod_id: item.id});
      if (!payload || typeof payload !== "object" || Array.isArray(payload)) throw badResponse();
      const raw = Object.assign({}, payload, payload.movie_data, payload.info);
      const result = enriched(item, raw, base);
      return Object.assign(result, playbackFields(raw, base, "movie", item.extension || "mp4"));
    }

    async function series(item) {
      const payload = await request("get_series_info", {series_id: item.id});
      if (!payload || typeof payload !== "object") throw badResponse();
      return seriesDetails(payload, item, base);
    }

    async function guide(item) {
      if (!item || item.kind !== "live") return [];
      if (!account) await validate();
      if (item.catchupDays > 0) {
        try {
          const past = programs(await request("get_simple_data_table", {stream_id: item.id}), item, clock);
          if (past.length) return past;
        } catch (error) {
          if (closed || (error.name !== "ProviderResponseError" && error.status !== 404 && error.status !== 405)) throw error;
        }
      }
      return programs(await request("get_short_epg", {stream_id: item.id, limit: 24}), item, clock);
    }

    function canArchive(item, program) {
      return !!clock && !!program && (!program.channelId || program.channelId === item.id) && inArchive(item, program, Date.now());
    }

    function streamUrl(item, program, format) {
      if (closed) throw new Error("The provider connection was closed.");
      if (!item || !identifier(item, "id") || !["episode", "movie", "live"].includes(item.kind)) {
        throw new Error("Choose a channel, movie or episode to play.");
      }
      const login = encodeURIComponent(config.username) + "/" + encodeURIComponent(config.password);
      const id = encodeURIComponent(item.id);
      if (program) {
        if (!canArchive(item, program)) {
          throw new Error("This programme is outside the available archive.");
        }
        const start = Math.floor(program.start / minute) * minute;
        const minutes = Math.min(720, Math.max(1, Math.ceil((program.end - start) / minute)));
        const p = clockParts(clock, start);
        const stamp = p.year + "-" + p.month + "-" + p.day + ":" + p.hour + "-" + p.minute;
        return base + "/timeshift/" + login + "/" + minutes + "/" + stamp + "/" + id + ".ts";
      }
      if (!format && item.directUrl) {
        const direct = httpUrl(item.directUrl, base);
        if (direct) return direct;
      }
      let ext = extensionOf(item.extension, item.kind === "live" ? "ts" : "mp4");
      if (item.kind === "live") {
        if (format && !["m3u8", "ts"].includes(format)) throw new Error("Unknown live stream format.");
        if (format) ext = format;
        else if (formats.includes("m3u8")) ext = "m3u8";
      }
      const folder = item.kind === "episode" ? "series" : item.kind;
      return base + "/" + folder + "/" + login + "/" + id + "." + ext;
    }

    function close() {
      closed = true;
      controllers.forEach(controller => controller.abort());
    }
    return {validate, categories, list, movie, series, guide, canArchive, streamUrl, close, fullCatalogSnapshots: true};
  }

  const api = {normalizeConfig, create};
  if (typeof module !== "undefined" && module.exports) module.exports = api;
  else root.TVProvider = api;
})(typeof window !== "undefined" ? window : globalThis);
