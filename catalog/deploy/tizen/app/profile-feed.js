/* The authenticated catalog supplies Home. Media and artwork open directly on the device. */
(function (root) {
  "use strict";

  const state = typeof module !== "undefined" && module.exports ? require("./state.js") : root.TVState;
  const kinds = ["live", "movie", "series", "episode"];
  // Xtream import uses Go's defaultProviderID inside each independently selected tenant.
  const catalogProvider = 1;

  function endpoint(value, xtream = true) {
    try {
      const url = new URL(value);
      if (!/^https?:$/.test(url.protocol) || url.username || url.password || url.search || url.hash) return "";
      const path = url.pathname.replace(/\/+$/, "");
      return url.origin + (xtream ? path.replace(/\/(?:get|player_api)\.php$/, "") : path);
    } catch (_) { return ""; }
  }

  function text(value) { return typeof value === "string" ? value.trim() : ""; }
  function identifier(value) {
    const id = Number.isSafeInteger(value) ? String(value) : value;
    return typeof id === "string" && id && id === id.trim() && id.length <= 500 && !/[\x00-\x1f\x7f/\\]/.test(id) ? id : "";
  }
  function stableId(kind, remote) {
    const id = identifier(remote);
    return kinds.includes(kind) && id ? catalogProvider + ":" + kind + ":" + id : "";
  }
  function webURL(value) {
    try {
      const url = new URL(value);
      return /^https?:$/.test(url.protocol) && !url.username && !url.password ? url.href : "";
    } catch (_) { return ""; }
  }

  function sameStream(row, config, kind) {
    if (!row || row.locked || row.hidden || row.active === false || Number(row.provider_id) !== catalogProvider || row.type !== kind.toUpperCase() ||
        row.id !== stableId(kind, row.remote_id) || !identifier(row.remote_id)) return false;
    try {
      const base = new URL(endpoint(config.baseUrl)), stream = new URL(row.stream_url);
      if (stream.origin !== base.origin || stream.username || stream.password || stream.search || stream.hash) return false;
      const prefix = base.pathname.replace(/\/+$/, "") + "/" + kind + "/";
      if (!stream.pathname.startsWith(prefix)) return false;
      const parts = stream.pathname.slice(prefix.length).split("/").map(decodeURIComponent);
      const filename = parts.length === 3 && /^(.+)\.[a-z0-9]{1,10}$/i.exec(parts[2]);
      return parts.length === 3 && parts[0] === config.username && parts[1] === config.password &&
        filename && filename[1] === String(row.remote_id);
    } catch (_) { return false; }
  }

  function finite(value) { return Number.isFinite(value) && value > 0 ? value : 0; }
  function sourceOrigin(row) {
    if (!row || Number(row.provider_id) !== catalogProvider) return null;
    const kind = text(row.media_type).toLowerCase(), prefix = catalogProvider + ":" + kind + ":";
    const id = text(row.media_id);
    if ((kind !== "episode" && kind !== "movie") || !id.startsWith(prefix) || id !== stableId(kind, id.slice(prefix.length))) return null;
    const parent = text(row.parent_series_id), series = catalogProvider + ":series:";
    if (kind === "episode" ? !parent.startsWith(series) || parent !== stableId("series", parent.slice(series.length)) : parent) return null;
    const playedAt = Date.parse(row.played_at), eventId = text(row.event_id);
    if (!(playedAt > 0) || !eventId || eventId.length > 128) return null;
    return {catalogId: id, seriesCatalogId: parent, eventId, playedAt, available: row.available !== false};
  }
  // The catalog's exact-work identity inputs for a movie or series row (content_versions.go
  // identityForMedia): the canonical title's key, the year and external IDs normalised as
  // the catalog does, and exact_work.root_ids when the catalog sent its own grouping.
  // editions.js collapses copies of one work with them. Kept small: favorites and
  // progress store items whole.
  function workIdentity(row) {
    const meta = row.presentation || {};
    const key = text(meta.canonical_title).normalize("NFKC").toLowerCase().split(/\s+/).filter(Boolean).join(" ").slice(0, 200);
    let year = Number.isSafeInteger(meta.year) && meta.year > 0 ? meta.year : Number.isSafeInteger(row.year) && row.year > 0 ? row.year : 0;
    if (!year && /^\d{4}/.test(text(row.release_date))) year = Number(text(row.release_date).slice(0, 4));
    const raw = row.external_ids && typeof row.external_ids === "object" ? row.external_ids : {};
    const value = ns => text(raw[ns]).toLowerCase().replace(ns + ":", "").trim();
    const ids = {}, imdb = value("imdb");
    if (/^tt[0-9]{7,12}$/.test(imdb) && /[1-9]/.test(imdb)) ids.imdb = imdb;
    for (const ns of ["tmdb", "tvdb"]) {
      const number = value(ns).replace(/^0+/, "");
      if (/^[1-9][0-9]{0,18}$/.test(number)) ids[ns] = number;
    }
    const prefix = catalogProvider + ":" + text(row.type).toLowerCase() + ":";
    const roots = Array.isArray(row.exact_work?.root_ids) ? row.exact_work.root_ids.filter(id =>
      typeof id === "string" && id.startsWith(prefix) && id.length <= 300).slice(0, 32) : [];
    if (!key && !Object.keys(ids).length && !roots.length) return null;
    const work = {key};
    if (year) work.year = year;
    if (Object.keys(ids).length) work.ids = ids;
    if (roots.length) work.roots = roots;
    return work;
  }
  function mediaItem(row, parent) {
    if (!row || row.hidden || row.locked || row.active === false || Number(row.provider_id) !== catalogProvider) return null;
    const kind = parent ? "episode" : text(row.type).toLowerCase();
    if (!kinds.includes(kind) || (!parent && kind === "episode")) return null;
    const id = parent && typeof row.id === "string" ? identifier(row.id.slice("1:episode:".length)) : identifier(row.remote_id);
    if (!id || row.id !== stableId(kind, id)) return null;
    if (parent && (row.series_id !== parent.catalogId || row.series_remote_id !== parent.id ||
        !Number.isSafeInteger(row.season_number) || row.season_number < 0 ||
        !Number.isSafeInteger(row.episode_number) || row.episode_number <= 0)) return null;
    const item = {
      kind, id, catalogId: row.id, title: text(row.name) || (parent ? "Episode " + row.episode_number : id),
      categoryId: text(row.category_remote_id), image: webURL(row.logo_url || row.image_url) || (parent && parent.image) || "",
      plot: text(row.plot), genre: text(row.genre) || (parent && parent.genre) || "", year: row.year || "",
      cast: text(row.cast), director: text(row.director), rating: finite(row.rating), duration: finite(row.duration_ms),
      extension: text(row.container_extension), directUrl: webURL(row.stream_url)
    };
    // The feed already carries the backdrop; reading it here saves a provider info() call
    // for every title that lights the Home stage.
    const backdrop = webURL(row.backdrop_url);
    if (backdrop) item.backdrop = backdrop;
    const meta = row.presentation || {};
    if (text(meta.display_title)) {
      item.providerTitle = item.title;
      item.displayTitle = text(meta.display_title);
    }
    if (Array.isArray(meta.tags)) item.tags = meta.tags.map(text).filter(Boolean);
    if (text(meta.country)) item.country = text(meta.country);
    if (Array.isArray(row.genres)) item.genres = row.genres.map(text).filter(Boolean);
    if (kind === "movie" || kind === "series") {
      Object.assign(item, copyFacts(row));
      const work = workIdentity(row);
      if (work) item.work = work;
    }
    if (Array.isArray(row.video_metadata?.subtitle_tracks)) item.subtitleTracks = row.video_metadata.subtitle_tracks;
    if (parent && Array.isArray(row.segments)) item.segments = segmentTimes(row.segments);
    if (kind === "live") {
      if (text(row.live_kind)) item.liveKind = row.live_kind;
      if (text(row.listed_picture_quality)) item.listedQuality = text(row.listed_picture_quality);
      item.catchupDays = finite(row.catchup_days);
      if (row.channel_number != null) item.channelNumber = String(row.channel_number);
      item.offAirAt = Date.parse(row.health?.off_air_at) || 0;
      if (row.health?.status === "error") item.failedCheck = true;
      const video = row.video_metadata;
      if (Array.isArray(video?.audio_tracks)) item.audioLanguages = trackLanguages(video.audio_tracks);
      const measured = picture(video);
      if (measured) item.resolution = measured.width + "×" + measured.height;
    }
    // The work's original language (TMDB), when the catalog sends it: the player starts in that audio.
    const original = trackLanguage(row.original_language || meta.original_language).split("-")[0];
    if (original) item.originalLanguage = original;
    else if (parent && parent.originalLanguage) item.originalLanguage = parent.originalLanguage;
    if (parent) Object.assign(item, {seriesId: parent.id, seriesTitle: parent.displayTitle || parent.title, season: row.season_number, number: row.episode_number});
    // My Shows finds the viewer's place in a show across its language copies (favorites.js).
    if (parent && parent.work) item.seriesWork = parent.work;
    if (parent?.displayTitle) item.seriesDisplayTitle = parent.displayTitle;
    return item;
  }

  function recommendationContext(entry, item) {
    if (Array.isArray(entry.allowed_actions)) item.allowedActions = entry.allowed_actions.filter(action =>
      ["MORE_LIKE_THIS", "NOT_INTERESTED"].includes(action));
    const code = text(entry.reason_code), params = entry.reason_parameters || {};
    const field = key => { const v = text(params[key]); return v && v.length <= 100 ? v : ""; };
    const genre = field("genre"), seed = field("seed_title"), person = field("person");
    if (code === "BECAUSE_GENRE" && genre) item.reason = "Because you watch " + genre;
    if (code === "TOP_IN_GENRE" && genre) item.reason = "Top pick in " + genre;
    if (code === "SHARED_CAST" && person) item.reason = "Featuring " + person;
    // The catalog can choose a seed from explicit feedback as well as watching.
    if (code === "BECAUSE_YOU_WATCHED" && seed) item.reason = "Similar to " + seed;
  }

  // A container language tag as Android's Media3 stores it ("eng" → "en", "per" → "fa");
  // "und" and anything that isn't a tag are unknown.
  function trackLanguage(value) {
    let tag = text(value).replace(/_/g, "-");
    if (!tag) return "";
    try { tag = Intl.getCanonicalLocales(tag)[0]; } catch (_) { return ""; }
    tag = tag.toLowerCase();
    return /^[a-z0-9-]{1,35}$/.test(tag) && !/^(?:und|mul|zxx|mis)(?:-|$)/.test(tag) ? tag : "";
  }
  function trackLanguages(list, keep = () => true) {
    return Array.from(new Set((Array.isArray(list) ? list : []).filter(track => track && keep(track))
      .map(track => trackLanguage(track.language)).filter(Boolean))).slice(0, 8);
  }
  function picture(value) {
    const width = Number(value && value.width), height = Number(value && value.height);
    return Number.isSafeInteger(width) && Number.isSafeInteger(height) && width > 0 && height > 0 &&
      width <= 16384 && height <= 16384 ? {width, height} : null;
  }
  // What is known about one copy of a movie or series, kept apart by evidence:
  // `measured` is the picture a playback client decoded (video_metadata); `claimed` is
  // the provider's own declaration (technical_info, never from titles); the languages
  // are tracks a player read from the container. Nothing here is inferred from a title.
  function copyFacts(row) {
    const facts = {};
    const video = row.video_metadata;
    const measured = picture(video);
    if (measured) facts.measured = measured;
    const technical = row.technical_info;
    const claimed = technical && !technical.stale && picture(technical);
    if (claimed) facts.claimed = claimed;
    if (video && Array.isArray(video.audio_tracks)) facts.audioLanguages = trackLanguages(video.audio_tracks);
    if (video && Array.isArray(video.subtitle_tracks)) facts.subtitleLanguages = trackLanguages(video.subtitle_tracks, track => !track.forced);
    const added = Date.parse(row.added_at);
    if (added > 0) facts.addedAt = added;
    return facts;
  }

  function segmentTimes(rows) {
    return (Array.isArray(rows) ? rows : []).filter(seg => text(seg?.type) && Number.isFinite(seg.start_ms) &&
      Number.isFinite(seg.end_ms) && seg.end_ms > seg.start_ms).map(seg =>
      ({type:text(seg.type).toLowerCase(), start:seg.start_ms / 1000, end:seg.end_ms / 1000}));
  }

  function programme(row) {
    const start = Date.parse(row && (row.start_at || row.start)), end = Date.parse(row && (row.end_at || row.end));
    return row && text(row.title) && start > 0 && end > start ? {title: text(row.title), start, end} : null;
  }

  function feedSections(data, identify) {
    if (!data || Object.prototype.hasOwnProperty.call(data, "profile_id") || !Array.isArray(data.sections)) {
      throw new Error("The account catalog returned an invalid Home feed.");
    }
    const sections = [];
    for (const section of data.sections) {
      if (!section || !text(section.id) || !Array.isArray(section.items)) continue;
      const items = [], seen = new Set();
      for (const entry of section.items) {
        if (!entry || Number(entry.provider_id) !== catalogProvider) continue;
        const parent = entry.parent_series && mediaItem(entry.parent_series);
        if (entry.episode && (!parent || parent.kind !== "series")) continue;
        const item = entry.episode ? mediaItem(entry.episode, parent) : mediaItem(entry.media);
        if (!item || entry.media_id !== item.catalogId || entry.kind !== item.kind.toUpperCase() || seen.has(item.catalogId)) continue;
        const targetRoot = parent || item;
        const proof = entry.exact_work || (entry.progress && entry.progress.exact_work);
        if (proof && (!proof.root || proof.root.id !== targetRoot.catalogId || Number(proof.root.provider_id) !== catalogProvider ||
            proof.root.remote_id !== targetRoot.id || proof.root.media_type !== targetRoot.kind.toUpperCase() || proof.root.locked)) continue;
        const attached = identify(item);
        if (!attached) continue;
        const progress = entry.progress;
        if (progress && progress.media_id === item.catalogId && (!progress.media_type || progress.media_type === entry.kind) &&
            (!progress.parent_series_id || parent && progress.parent_series_id === parent.catalogId) &&
            (progress.season_number == null || parent && progress.season_number === item.season) &&
            (progress.episode_number == null || parent && progress.episode_number === item.number) &&
            Date.parse(progress.played_at) > 0 && !progress.removed) {
          attached.accountProgress = {position: finite(progress.position_ms) / 1000, duration: finite(progress.duration_ms) / 1000,
            completed: progress.completed === true, playedAt: Date.parse(progress.played_at)};
          attached.accountProgress.completed = state.finished(attached.accountProgress, attached.segments);
        }
        const origin = sourceOrigin(entry.source_origin) || sourceOrigin(progress && progress.source_origin);
        if (origin) attached.accountSourceOrigin = origin;
        attached.continuationType = text(entry.continuation_type);
        if (["CONTINUE", "NEXT"].includes(attached.continuationType) || entry.source_section_id === "CONTINUATION") {
          attached.isContinuation = true;
          attached.continuationAt = Math.max(origin?.playedAt || 0, attached.accountProgress?.playedAt || 0,
            Date.parse(entry.last_engaged_at) || 0);
        }
        // The work's rating is TMDB's (vote-weighted) once TMDB enriched it, which its
        // attributions record; otherwise it is the provider copies' median and the
        // provider's own rating (item.rating) is the honest one to show.
        const discovery = entry.discovery;
        const original = discovery && trackLanguage(discovery.original_language).split("-")[0];
        if (original && !attached.originalLanguage) attached.originalLanguage = original;
        if (discovery && finite(discovery.rating) && discovery.rating <= 10 && Array.isArray(discovery.attributions) &&
            discovery.attributions.some(line => /\bTMDB\b/.test(text(line)))) attached.tmdbRating = discovery.rating;
        // Why the catalog chose it ("Because you watched Ozark"); shown on the Home stage.
        const reason = text(entry.reason);
        if (reason && reason.length <= 120) attached.reason = reason;
        recommendationContext(entry, attached);
        if (text(entry.delivery_id) && text(entry.id)) {
          const recommendation = {item_id: entry.id, media_id: item.catalogId, delivery_id: entry.delivery_id,
            section_id: text(entry.source_section_id) || section.id};
          const fields = {snapshot_id: entry.snapshot_id || data.snapshot_id, model_version: entry.algorithm_version ||
            entry.model_version || data.algorithm_version, offer_id: entry.offer_id, canonical_work_id: entry.canonical_work_id};
          for (const [key, value] of Object.entries(fields)) if (text(value)) recommendation[key] = value;
          for (const key of ["row_index", "rank"]) if (Number.isSafeInteger(entry[key]) && entry[key] >= 0) recommendation[key] = entry[key];
          attached.recommendation = recommendation;
        }
        seen.add(item.catalogId);
        items.push(attached);
      }
      if (items.length) sections.push({id: section.id, title: text(section.title) || "For you",
        continuation: /^(?:CONTINUATION|continue_watching)$/i.test(section.id), items});
    }
    return sections;
  }

  async function bind(session, config, selectedId) {
    if (!session || !config || config.type && config.type !== "xtream" || !endpoint(config.baseUrl) || !config.username || !config.password) return null;
    const status = session.status(), scope = status.scope;
    if (!status.signedIn || !scope || !Array.isArray(status.providers)) return null;
    const sources = status.providers.filter(row => row && row.id && row.config && (!selectedId || row.id === selectedId));
    let matches = sources.filter(row => row.kind === "xtream" && endpoint(row.config.endpoint) === endpoint(config.baseUrl) &&
      row.config.username === config.username && row.config.password === config.password);
    if (!matches.length) {
      // Only the catalog can authorize its migrated default owner. Require an
      // actual scoped Xtream stream matching this source, even when the host is shared.
      const legacy = sources.filter(row => row.kind === "catalog_server" &&
        endpoint(row.config.endpoint, false).replace(/\/(?:v1|openapi\.yaml)$/, "") === globalThis.TV_SERVICES?.catalogOrigin);
      if (legacy.length !== 1) return null;
      for (const kind of ["live", "movie"]) {
        const path = "/v1/media?include_locked=false&limit=8&type=" + kind.toUpperCase();
        const page = await session.catalog(path, {providerId: legacy[0].id, scope});
        if (session.status().scope !== scope) return null;
        if (page && Array.isArray(page.items) && page.items.some(item => sameStream(item, config, kind))) {
          matches = legacy;
          break;
        }
      }
    }
    if (matches.length !== 1) return null;
    const source = matches[0], revision = source.revision;
    function current() {
      const state = session.status();
      return state.signedIn && state.scope === scope && state.providers.some(row => row.id === source.id && row.revision === revision);
    }
    if (!current()) return null;

    const checkpoints = new Map(), nextBySeries = new Map();
    const disk = root?.TVCatalogCache?.progressSnapshot?.(JSON.stringify([scope, source.id, revision]));
    let snapshot = new Map(), snapshotRevision = "", progressUntil = 0, progressRead, progressGeneration = 0;
    let restoreSnapshot = true;
    function matchesEpisode(row, item) {
      return item.kind !== "episode" || ((!item.seriesId || row.parent === stableId("series", item.seriesId)) &&
        (item.season == null || row.season == null || Number(item.season) === row.season) &&
        (item.number == null || row.number == null || Number(item.number) === row.number));
    }
    function snapshotProgress(item, catalogId) {
      const row = snapshot.get(catalogId);
      return row && matchesEpisode(row, item) ? row.progress : null;
    }
    function identify(item, useCheckpoint = true) {
      if (!current() || !item) return null;
      const catalogId = stableId(item.kind, item.id);
      if (!catalogId || item.accountScope && item.accountScope !== scope || item.accountProviderId && item.accountProviderId !== source.id ||
          item.catalogId && item.catalogId !== catalogId) return null;
      const result = Object.assign({}, item, {catalogId, accountProviderId: source.id, accountScope: scope});
      if (item.accountScope !== scope || item.accountProviderId !== source.id || item.catalogId !== catalogId) {
        delete result.recommendation;
        delete result.allowedActions;
        delete result.reason;
        delete result.accountProgress;
        delete result.accountSourceOrigin;
      }
      if (useCheckpoint) {
        for (const checkpoint of [checkpoints.get(catalogId), snapshotProgress(item, catalogId)]) {
          if (checkpoint && (!result.accountProgress || checkpoint.playedAt >= result.accountProgress.playedAt)) result.accountProgress = checkpoint;
        }
      }
      return result;
    }

    let pending = null, cached = null, until = 0, generation = 0, loaded = -1, metadata = null;
    let capabilityListener, contextVersion, homeChanged, homeInvalidated;
    function invalidateHome() { generation++; homeInvalidated?.(); }
    async function home() {
      if (!current()) throw new Error("The current viewing profile changed.");
      if (cached && loaded === generation && Date.now() < until) return cached;
      if (!pending) {
        const version = generation;
        pending = session.catalog("/v1/me/home?include_locked=false&limit=30",
          {providerId: source.id, scope, conditionalHome: true, etag: metadata?.etag || ""}).then(reply => {
          if (!current()) throw new Error("The current viewing profile changed.");
          if (version !== generation) return;
          if (reply?.status === 304) {
            if (!cached) throw new Error("Home has no cached representation.");
            loaded = version;
            until = Date.now() + 30000;
            return;
          }
          const data = reply?.status === 200 ? reply.body : reply;
          cached = feedSections(data, item => identify(item, false));
          metadata = {etag: reply?.etag || "", snapshotId: data.snapshot_id, revision: data.feed_revision,
            generatedAt: data.generated_at, expiresAt: data.expires_at, stale: data.stale};
          contextVersion = data.viewing_context_version;
          capabilityListener?.(contextVersion);
          loaded = version;
          checkpoints.clear();
          nextBySeries.clear();
          for (const section of cached) for (const item of section.items) {
            if (item.accountProgress) checkpoints.set(item.catalogId, item.accountProgress);
            if (section.continuation && item.kind === "episode" && !nextBySeries.has(item.seriesId)) nextBySeries.set(item.seriesId, item);
          }
          until = Date.now() + 30000;
          homeChanged?.(cached);
          return cached;
        }).finally(() => { pending = null; });
      }
      await pending;
      if (!current()) throw new Error("The current viewing profile changed.");
      return loaded === generation ? cached : home();
    }
    function continueEpisode(series) {
      return series.kind === "series" && identify(series) ? nextBySeries.get(series.id) : null;
    }
    async function favorites() {
      if (!current()) throw new Error("The viewing profile changed.");
      // Pages of 500 while the catalog offers a cursor, at most four (2,000 saved works).
      const rows = [], ids = new Set(), cursors = new Set();
      let cursor = "";
      for (let pages = 0; pages < 4; pages++) {
        const params = new URLSearchParams({limit: "500"});
        if (cursor) params.set("cursor", cursor);
        const page = await session.catalog("/v1/me/favorites?" + params, {providerId:source.id, scope});
        if (!current() || !Array.isArray(page && page.items)) throw new Error("Couldn’t load account favorites.");
        for (const favorite of page.items) {
          const item = favorite && favorite.media && mediaItem(favorite.media);
          if (!item || favorite.media_id !== item.catalogId || ids.has(item.catalogId)) continue;
          ids.add(item.catalogId);
          // When it was saved (on any device) orders My Shows and dates a new episode.
          const savedAt = Date.parse(favorite.event_at);
          if (savedAt > 0) item.savedAt = savedAt;
          rows.push(identify(item));
        }
        cursor = text(page.next_cursor);
        if (!cursor || cursors.has(cursor)) break;
        cursors.add(cursor);
      }
      return rows;
    }
    // This viewer's progress on one episode or film from any device, or null if never played.
    async function progressOf(item) {
      const linked = item && identify(item, false);
      if (!linked) return null;
      let row;
      try { row = await readCatalog("/v1/me/progress/" + encodeURIComponent(linked.catalogId)); }
      catch (error) { if (error.status === 404) return null; throw error; }
      if (!row || row.media_id !== linked.catalogId || row.removed) return null;
      const playedAt = Date.parse(row.played_at);
      return {completed: row.completed === true, position: finite(row.position_ms) / 1000, playedAt: playedAt > 0 ? playedAt : 0};
    }
    // A cold direct play may beat the background import. Read just that playable
    // target; an older Home card or another episode's coordinates cannot authorize it.
    function coldProgress(item) {
      if (Date.now() < progressUntil) return null;
      const linked = identify(item, false);
      if (!linked || !["movie", "episode"].includes(linked.kind)) return null;
      return readCatalog("/v1/me/progress/" + encodeURIComponent(linked.catalogId)).then(row => {
        if (row?.media_id !== linked.catalogId) return null;
        const record = checkpointRow(row);
        if (!record || !matchesEpisode(record, linked)) return null;
        return {...linked, accountProgress:record.progress};
      });
    }
    // The catalog indexes this provider's whole library (BM25, typo-tolerant, accent
    // folded), so a signed-in TV can search without downloading every title list.
    async function search(kind, query, limit) {
      if (!current()) throw new Error("The viewing profile changed.");
      const params = new URLSearchParams({include_locked: "false", type: kind.toUpperCase(), q: query,
        limit: String(Math.max(1, Math.min(100, limit || 100)))});
      const page = await session.catalog("/v1/media?" + params, {providerId: source.id, scope});
      if (!current() || !page || !Array.isArray(page.items)) throw new Error("Couldn’t search this library.");
      const items = [];
      for (const row of page.items) {
        const item = mediaItem(row);
        if (item && item.kind === kind) items.push(identify(item));
      }
      return {items, more: !!page.next_cursor};
    }
    // Genres with title counts for Movies or Series (the catalog's 23-genre vocabulary).
    async function genres(kind) {
      if (!current()) throw new Error("The viewing profile changed.");
      const params = new URLSearchParams({type: kind.toUpperCase(), include_locked: "false"});
      const page = await session.catalog("/v1/genres?" + params, {providerId: source.id, scope});
      if (!current()) throw new Error("The viewing profile changed.");
      if (!page || !Array.isArray(page.items)) throw new Error("Couldn’t read genres.");
      return page.items.filter(row => row && /^[a-z0-9_]{1,40}$/.test(row.id) && text(row.name) && Number(row.count) > 0)
        .map(row => ({id: row.id, name: text(row.name), count: Number(row.count)}));
    }
    // One server-sorted page of Movies or Series, optionally within one genre; pass
    // the returned cursor back for the next page.
    async function mediaPage(kind, options) {
      if (!current()) throw new Error("The viewing profile changed.");
      const opt = options || {};
      const params = new URLSearchParams({include_locked: "false", type: kind.toUpperCase(),
        limit: String(Math.max(1, Math.min(100, opt.limit || 60)))});
      if (opt.genre) params.set("genre", opt.genre);
      if (opt.category) params.set("category_id", opt.category);
      if (opt.sort) params.set("sort", opt.sort);
      if (opt.cursor) params.set("cursor", opt.cursor);
      const page = await session.catalog("/v1/media?" + params, {providerId: source.id, scope});
      if (!current()) throw new Error("The viewing profile changed.");
      if (!page || !Array.isArray(page.items)) throw new Error("Couldn’t read this library.");
      const items = [];
      for (const row of page.items) {
        const item = mediaItem(row);
        const attached = item && item.kind === kind && identify(item);
        if (attached) items.push(attached);
      }
      return {items, next: typeof page.next_cursor === "string" ? page.next_cursor : ""};
    }
    // The catalog's episodes carry TMDB names, stills, air dates, anime filler flags and
    // intro/credit segments the provider lacks. Keyed by the provider episode id.
    async function episodes(series, playable = false) {
      if (!current()) throw new Error("The viewing profile changed.");
      const parent = series?.kind === "series" && identify(series);
      const seriesId = parent && parent.catalogId;
      if (!seriesId) return new Map();
      const page = await session.catalog("/v1/media/" + encodeURIComponent(seriesId) + "/episodes", {providerId: source.id, scope});
      if (!current() || !page || !Array.isArray(page.items)) throw new Error("Couldn’t read this series' episodes.");
      const prefix = catalogProvider + ":episode:", byId = new Map();
      for (const row of page.items) {
        if (!row || Number(row.provider_id) !== catalogProvider || row.series_id !== seriesId || typeof row.id !== "string" ||
            !row.id.startsWith(prefix)) continue;
        const id = identifier(row.id.slice(prefix.length));
        if (!id) continue;
        const segments = segmentTimes(row.segments);
        const metadata = {
          ...(Array.isArray(row.video_metadata?.subtitle_tracks) && {subtitleTracks:row.video_metadata.subtitle_tracks}),
          // What the catalog's stream probe read from this episode's file (names, forced, SDH).
          ...(Array.isArray(row.stream_tracks?.tracks) && {streamTracks:row.stream_tracks.tracks}),
          title: text(row.display_title) || text(row.external_title) || text(row.name), plot: text(row.plot), image: webURL(row.image_url),
          airDate: /^\d{4}-\d{2}-\d{2}/.test(text(row.air_date)) ? text(row.air_date).slice(0, 10) : "",
          filler: row.filler && text(row.filler.kind) ? {kind: text(row.filler.kind).toLowerCase(), skippable: row.filler.skippable === true} : null,
          segments
        };
        if (playable) {
          const item = mediaItem(row, parent);
          const linked = item && identify({...item, ...metadata, title:metadata.title || item.title, image:metadata.image || item.image});
          if (linked) byId.set(id, linked);
        } else byId.set(id, metadata);
      }
      return byId;
    }
    // Just the numbers and air dates of a show's episodes, for My Shows' new-episode check:
    // no playable items, so no URLs to parse for every episode of a long show.
    async function episodeNumbers(series) {
      const parent = series?.kind === "series" && identify(series, false);
      if (!parent) return [];
      const page = await readCatalog("/v1/media/" + encodeURIComponent(parent.catalogId) + "/episodes");
      if (!page || !Array.isArray(page.items)) throw new Error("Couldn’t read this series' episodes.");
      const prefix = catalogProvider + ":episode:", rows = [];
      for (const row of page.items) {
        if (!row || Number(row.provider_id) !== catalogProvider || row.series_id !== parent.catalogId || typeof row.id !== "string" ||
            !row.id.startsWith(prefix) || row.hidden || row.locked || row.active === false) continue;
        const id = identifier(row.id.slice(prefix.length)), air = text(row.air_date);
        if (!id || !Number.isSafeInteger(row.season_number) || !Number.isSafeInteger(row.episode_number) || row.episode_number <= 0) continue;
        rows.push({id, catalogId: row.id, season: row.season_number, number: row.episode_number,
          airDate: /^\d{4}-\d{2}-\d{2}/.test(air) ? air.slice(0, 10) : ""});
      }
      return rows;
    }
    // The other copies of this movie or series in the provider (content_versions.go): the
    // same work in another edition, quality or language. The title itself is not listed;
    // films come best first (no burned-in subtitles, then the larger picture).
    async function versions(item) {
      if (!current()) throw new Error("The viewing profile changed.");
      const linked = item && (item.kind === "movie" || item.kind === "series") ? identify(item, false) : null;
      if (!linked) return [];
      const page = await session.catalog("/v1/media/" + encodeURIComponent(linked.catalogId) + "/versions?include_locked=false",
        {providerId: source.id, scope});
      if (!current() || !page || !Array.isArray(page.items)) throw new Error("Couldn’t read this title's versions.");
      const rows = [], seen = new Set([linked.catalogId]);
      for (const row of page.items) {
        const version = mediaItem(row);
        const attached = version && version.kind === linked.kind && !seen.has(version.catalogId) && identify(version);
        if (!attached) continue;
        seen.add(attached.catalogId);
        rows.push(attached);
      }
      return rows;
    }
    // Recent searches are shared with the viewer's other devices.
    async function recentSearches() {
      if (!current()) throw new Error("The viewing profile changed.");
      const page = await session.catalog("/v1/me/search/suggestions?limit=8", {providerId: source.id, scope});
      if (!current() || !page || !Array.isArray(page.recent_searches)) throw new Error("Couldn’t read recent searches.");
      const seen = new Set(), queries = [];
      for (const row of page.recent_searches) {
        const query = text(row && row.query);
        if (!query || query.length > 180 || seen.has(query.toLowerCase())) continue;
        seen.add(query.toLowerCase());
        queries.push(query);
      }
      return queries.slice(0, 8);
    }
    // Title completions for what's typed so far. The catalog doesn't record these reads
    // (only rememberSearch does); artwork and IDs aren't kept, just the text and kind.
    async function searchSuggestions(query, kind, limit) {
      if (!current()) throw new Error("The viewing profile changed.");
      const max = Math.max(1, Math.min(20, limit || 5));
      const params = new URLSearchParams({q: query, limit: String(max)});
      if (kind) params.set("type", kind.toUpperCase());
      const page = await session.catalog("/v1/me/search/suggestions?" + params, {providerId: source.id, scope});
      if (!current() || !page || !Array.isArray(page.suggestions)) throw new Error("Couldn’t read suggestions.");
      const seen = new Set(), rows = [];
      for (const row of page.suggestions) {
        const title = text(row && (row.query || row.title));
        const type = text(row && row.type).toLowerCase();
        if (!title || title.length > 180 || !["live", "movie", "series"].includes(type) || seen.has(title.toLowerCase())) continue;
        seen.add(title.toLowerCase());
        rows.push({query: title, kind: type});
      }
      return rows.slice(0, max);
    }
    let historyWrite = Promise.resolve();
    function writeHistory(method, body) {
      const write = historyWrite.then(() => {
        if (!current()) throw new Error("The viewing profile changed.");
        return session.catalog("/v1/me/search/history", {method, body, providerId: source.id, scope});
      });
      historyWrite = write.catch(() => {});
      return write;
    }
    function clearSearchHistory() { return writeHistory("DELETE"); }
    function rememberSearch(query) {
      const value = text(query);
      if (!current() || !value || value.length > 180) return Promise.resolve();
      return writeHistory("POST", {query: value, type: ""}).then(() => true, () => false);
    }
    // What is on now and next for up to 200 channels in one request.
    async function nowNext(items, signal) {
      if (!current()) throw new Error("The viewing profile changed.");
      const ids = [];
      for (const item of items) {
        const linked = item && item.kind === "live" && identify(item);
        if (linked && !ids.includes(linked.catalogId)) ids.push(linked.catalogId);
        if (ids.length === 200) break;
      }
      const result = new Map();
      if (!ids.length) return result;
      const page = await session.catalog("/v1/media/now-next?ids=" + ids.map(encodeURIComponent).join(","), {providerId: source.id, scope, signal});
      if (!current() || !page || !Array.isArray(page.items)) throw new Error("Couldn’t read the guide.");
      for (const row of page.items) {
        if (!row || !ids.includes(row.media_id)) continue;
        result.set(row.media_id, {now: programme(row.now), next: programme(row.next)});
      }
      return result;
    }
    async function readCatalog(path) {
      if (!current()) throw new Error("The viewing profile changed.");
      const result = await session.catalog(path, {providerId: source.id, scope});
      if (!current()) throw new Error("The viewing profile changed.");
      return result;
    }
    async function programs(item, signal) {
      const channel = item?.kind === "live" && identify(item);
      if (!channel) return [];
      const result = await session.catalog("/v1/media/" + encodeURIComponent(channel.catalogId) + "/programs?source=simple&limit=500",
        {providerId:source.id, scope, signal});
      if (!current() || !Array.isArray(result?.items)) throw new Error("Couldn’t read the channel schedule.");
      return result.items.flatMap(row => {
        const p = programme(row);
        return p && row.media_id === channel.catalogId ? [{...p, id:String(row.id || p.start), channelId:item.id,
          description:text(row.description), catchup:row.has_archive === true}] : [];
      });
    }
    async function liveDirectory(includeShopping = true) {
      const data = await readCatalog("/v1/live/directory?include_locked=false" + (includeShopping ? "" : "&include_shopping=false"));
      if (!Array.isArray(data?.regions) || !Array.isArray(data.genres)) throw new Error("Couldn’t read the channel directory.");
      const regions = data.regions.filter(row => row && identifier(row.id) && text(row.name)).map(row => ({
        id: row.id, name: text(row.name), flag: text(row.flag), count: finite(row.channels), uhdCount: finite(row.uhd_channels), genres: row.genres || {}
      }));
      const genres = data.genres.filter(row => row && identifier(row.id) && text(row.name)).map(row => ({id: row.id, name: text(row.name)}));
      const collections = Array.isArray(data.sports_collections) ? data.sports_collections
        .filter(c => identifier(c?.id) && text(c.name)).map(c => ({id:c.id, name:text(c.name)})) : [];
      return {regions, genres, allRegions:data.all_regions === true, ...(collections.length && {collections})};
    }
    function pageItems(rows, kind) {
      const items = [];
      for (const row of rows) {
        const item = mediaItem(row);
        if (item?.kind !== kind) continue;
        if (item.displayTitle) item.title = item.displayTitle;
        const linked = identify(item);
        if (linked) items.push(linked);
      }
      return items;
    }
    function directoryChannel(row) {
      if (!identifier(row?.id) || !Array.isArray(row.streams)) return null;
      const streams = pageItems(row.streams, "live");
      if (!streams.length) return null;
      for (const stream of streams) {
        if (row.shopping === true) stream.shopping = true;
        stream.directoryId = row.id;
        stream.directoryRegion = text(row.region);
        if ((!stream.liveKind || stream.liveKind === "unknown") && text(row.kind)) stream.liveKind = text(row.kind);
        if (text(row.genre)) stream.liveGenre = text(row.genre);   // Home by time of day tells news from sport
        if (text(row.name)) stream.displayTitle = text(row.name);
      }
      const guideId = text(row.guide_media_id).slice((catalogProvider + ":live:").length);
      const guideItem = guideId && stableId("live",guideId) === row.guide_media_id ? identify({kind:"live", id:guideId}) : streams[0];
      return {id: row.id, guideItem, title: text(row.name) || streams[0].title, country: text(row.region), genre: text(row.genre), kind:text(row.kind),
        image: webURL(row.logo_url), streamCount: finite(row.stream_count) || streams.length, streams,
        ...(row.slot_start_at && {slotStart:Date.parse(row.slot_start_at)}),
        now: programme(row.now), next: programme(row.next), guide: guideCopy(row, streams)};
    }
    // The copy whose schedule gave the channel's now and next: its guide copy, or a copy
    // linked to a broadcaster's sports schedule (live_directory_api.go). A saved copy
    // without a guide of its own reads the channel's schedule from it.
    function guideCopy(row, streams) {
      const id = text(row.now?.media_id) || text(row.next?.media_id), prefix = catalogProvider + ":live:";
      if (!id.startsWith(prefix)) return null;
      return streams.find(stream => stream.catalogId === id) || identify({kind: "live", id: id.slice(prefix.length), title: ""});
    }
    async function liveChannels({region, genre, collection, quality, order, cursor, mediaIds, limit = 60, includeShopping = true}) {
      const params = new URLSearchParams({include_locked: "false", picture_preview: "true", limit: String(limit)});
      if (!includeShopping) params.set("include_shopping", "false");
      if (mediaIds?.length) params.set("media_ids", mediaIds.slice(0, 100).join(","));
      else if (region) params.set("region", region);
      if (quality) params.set("quality", quality);
      if (order) params.set("order", order);
      if (genre) params.set("genre", genre);
      if (collection) params.set("collection", collection);
      if (cursor) params.set("cursor", cursor);
      const page = await readCatalog("/v1/live/channels?" + params);
      if (!Array.isArray(page?.items)) throw new Error("Couldn’t load these channels.");
      return {items: page.items.map(directoryChannel).filter(Boolean), next: text(page.next_cursor), total: finite(page.total)};
    }
    // The catalog already projects a checkpoint onto each exact edition. Keep only
    // the fields needed to resume, including the timestamp of a removal.
    function checkpointRow(row) {
      const kind = text(row?.media_type).toLowerCase(), prefix = catalogProvider + ":" + kind + ":";
      const id = text(row?.media_id), parent = text(row?.parent_series_id), playedAt = Date.parse(row?.played_at);
      if (!["episode", "movie"].includes(kind) || !id.startsWith(prefix) || id !== stableId(kind, id.slice(prefix.length)) ||
          !(playedAt > 0) || (kind === "episode" ? !parent.startsWith("1:series:") : !!parent)) return null;
      const proof = row.exact_work?.root;
      if (proof && (proof.locked || Number(proof.provider_id) !== catalogProvider ||
          proof.id !== (kind === "episode" ? parent : id))) return null;
      const progress = {playedAt, completed:!row.removed && row.completed === true,
        position:row.removed ? 0 : finite(row.position_ms) / 1000, duration:finite(row.duration_ms) / 1000};
      if (row.removed) progress.removed = true;
      const origin = sourceOrigin(row.source_origin);
      if (origin) progress.sourceId = origin.catalogId;
      return {parent, season:row.season_number, number:row.episode_number, progress};
    }

    async function pullProgress(whileBrowsing) {
      const generation = progressGeneration, previous = snapshot;
      let prior = snapshot, known = snapshotRevision;
      if (restoreSnapshot) {
        restoreSnapshot = false;
        const saved = await disk?.read();
        if (saved?.rows instanceof Map && saved.rows.size === saved.count && typeof saved.revision === "string") {
          prior = saved.rows;
          known = saved.revision;
        }
      }
      const next = new Map(), cursors = new Set();
      let cursor = "", revision;
      for (;;) {
        if (!whileBrowsing()) return false;
        const params = new URLSearchParams({limit:"500", snapshot:"1"});
        if (cursor) params.set("cursor", cursor);
        else if (known) params.set("known_revision", known);
        const page = await readCatalog("/v1/me/progress?" + params);
        if (page?.unchanged === true) {
          if (cursor || !known || page.snapshot_revision !== known) throw new Error("Invalid progress revision.");
          snapshot = prior;
          snapshotRevision = known;
          break;
        }
        if (!Array.isArray(page?.items)) throw new Error("Couldn’t read playback progress.");
        const currentRevision = text(page.snapshot_revision);
        if (cursor && revision !== currentRevision) throw new Error("Playback progress changed during sync.");
        revision = currentRevision;
        for (const row of page.items) {
          const value = checkpointRow(row);
          if (!value) continue;
          if (next.has(row.media_id)) throw new Error("Repeated playback checkpoint.");
          next.set(row.media_id, value);
        }
        cursor = text(page.next_cursor);
        if (!cursor) {
          snapshot = next;
          snapshotRevision = revision;
          if (revision) disk?.write(revision, snapshot);
          break;
        }
        if (!page.items.length || cursors.has(cursor) || cursors.size >= 99) throw new Error("Invalid progress pagination.");
        cursors.add(cursor);
      }
      if (generation === progressGeneration) progressUntil = Date.now() + 30000;
      return previous !== snapshot;
    }

    function refreshProgress(whileBrowsing = () => true) {
      if (!current()) return Promise.reject(new Error("The viewing profile changed."));
      if (Date.now() < progressUntil) return Promise.resolve(false);
      if (!progressRead) progressRead = pullProgress(whileBrowsing).finally(() => { progressRead = null; });
      return progressRead;
    }
    function invalidateProgress() { progressGeneration++; progressUntil = 0; }

    async function episodeProgress(items, currentView) {
      const result = new Map();
      if (!currentView() || !items.length) return result;
      await refreshProgress(currentView);
      if (currentView()) for (const item of items) {
        const row = identify(item)?.accountProgress;
        if (row) result.set(item.catalogId, row);
      }
      return result;
    }

    async function channelCopies(id) {
      if (!identifier(id)) throw new Error("Unknown channel.");
      const row = await readCatalog("/v1/live/channels/" + encodeURIComponent(id) + "?include_locked=false");
      const channel = row?.id === id && directoryChannel(row);
      if (!channel) throw new Error("This channel is unavailable.");
      return channel.streams;
    }
    // A saved or playing copy may predate a directory split. Resolve its real
    // media ID before offering alternatives, even when it carries an old group ID.
    async function copiesForMedia(item) {
      const linked = item?.kind === "live" && identify(item);
      if (!linked) return [];
      const page = await liveChannels({mediaIds:[linked.catalogId]});
      const belongs = copy => copy.catalogId === linked.catalogId;
      const channel = page.items.find(row => row.streams.some(belongs));
      if (!channel) return [];
      if (channel.streamCount <= channel.streams.length) return channel.streams;
      const copies = await channelCopies(channel.id);
      return copies.some(belongs) ? copies : [];
    }
    // Each binding belongs to one account/viewer and provider revision. Home,
    // Each sports window shares its in-flight read and short-lived snapshot.
    const sportsFreshMs = 30000, sportsMaxAgeMs = 120000;
    function sportsList(path) {
      let page, savedAt, pending;
      function cached() {
        return current() && Date.now() - savedAt < sportsMaxAgeMs ? page : null;
      }
      async function read({refresh = false, allowStale = false} = {}) {
        if (!current()) throw new Error("The viewing profile changed.");
        const previous = cached();
        if (!refresh && previous && Date.now() - savedAt < sportsFreshMs) return previous;
        if (!pending) {
          pending = readCatalog(path()).then(value => {
            if (!Array.isArray(value?.items)) throw new Error("Couldn’t read the sports schedule.");
            page = value;
            savedAt = Date.now();
            return page;
          }).finally(() => { pending = null; });
        }
        if (allowStale && previous) {
          pending.catch(() => {}); // Home can use its last successful list during this refresh.
          return previous;
        }
        return pending;
      }
      return {read, cached};
    }
    const sportsEvents = sportsList(() => "/v1/sports/events");
    const discoveryEvents = sportsList(() => {
      // Use whole hours so different viewers share the catalog's event cache.
      const hour = 3600000, start = Math.floor(Date.now() / hour) * hour;
      const range = new URLSearchParams({from:new Date(start - 3 * hour).toISOString(), to:new Date(start + 72 * hour).toISOString()});
      return "/v1/sports/events?" + range;
    });
    const footballFixtures = sportsList(() => {
      const now = Date.now(), day = 86400000;
      const range = new URLSearchParams({from: new Date(now - 2 * day).toISOString(), to: new Date(now + 5 * day).toISOString()});
      return "/v1/football/fixtures?" + range;
    });
    async function match(id) {
      if (!identifier(id) || id.length > 256) throw new Error("Unknown fixture.");
      const result = await readCatalog("/v1/football/fixtures/" + encodeURIComponent(id) + "/match");
      if (!result || result.fixture_id !== id) throw new Error("Unknown fixture.");
      return result;
    }
    async function liveChannel(remoteId) {
      const id = identifier(remoteId);
      if (!id) return null;
      const row = await readCatalog("/v1/media/" + encodeURIComponent(stableId("live", id)));
      const item = mediaItem(row);
      return item && item.kind === "live" && item.id === id ? identify(item) : null;
    }
    async function sportsChannel(link) {
      if (!link || link.channel_id !== stableId("live", link.channel_remote_id)) return null;
      return liveChannel(link.channel_remote_id);
    }
    return {scope, providerId: source.id, providerRevision: revision, isCurrent: current, identify, home, invalidateHome, refreshProgress, invalidateProgress, coldProgress,
      onHomeChanged(fn, invalidated) {
        homeChanged = fn; homeInvalidated = invalidated;
        if (fn && cached && loaded === generation && current()) fn(cached);
      },
      onContextCapability(fn) { capabilityListener = fn; if (metadata) fn(contextVersion); },
      homeMetadata: () => current() && metadata,
      homeIsCurrent: sections => current() && sections === cached && loaded === generation,
      clearSearchHistory, continueEpisode, favorites, progressOf, liveDirectory, liveChannels, channelCopies, copiesForMedia, genres, mediaPage,
      search, searchSuggestions, programs, nowNext, recentSearches, rememberSearch, episodes, episodeNumbers, episodeProgress, versions,
      cachedSports: () => [sportsEvents.cached(), footballFixtures.cached()],
      sportsEvents: options => (options?.discovery ? discoveryEvents : sportsEvents).read(options), fixtures: footballFixtures.read, match, sportsChannel, liveChannel};
  }

  const api = {bind};
  if (typeof module !== "undefined" && module.exports) module.exports = api;
  if (root) root.TVProfileFeed = api;
})(typeof window === "undefined" ? null : window);
