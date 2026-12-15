/* Saved shows and films (opus-show-favorites): a favorite follows the work, not one copy.
 *
 * Providers file one work several times ("EN - Lost", "AR - Lost"); signed-in lists show
 * one card per work (editions.js). A favorite saved on any copy, on any device, marks
 * every card of that work, and removing it removes every saved copy (the catalog does the
 * same, account_favorites.go). Matching is stricter than editions.js on purpose: a wrong
 * "saved" mark misleads, a missed one only costs a mark. Two titles are one work when
 * they share the provider ID, the catalog ID, the catalog's own grouping (exact_work
 * roots), an IMDb/TMDB/TVDB ID, or the canonical title and a known year; a conflicting
 * year or external ID always keeps them apart.
 *
 * My Shows puts a show with a new episode first, then the most recently watched or saved.
 * A new episode is the newest aired one (specials aside) that the viewer hasn't reached and
 * that aired on or after the day they last watched the show, or saved it if they never
 * have. Without air dates, the provider's listing must have changed since then.
 */
(function (root) {
  "use strict";
  const namespaces = ["imdb", "tmdb", "tvdb"];

  function workOf(item) {
    const work = item && item.work;
    return work && typeof work === "object" ? work : null;
  }

  function keys(item) {
    if (!item || typeof item.id !== "string" && typeof item.id !== "number") return [];
    const out = [item.kind + ":" + item.id];
    if (item.catalogId) out.push("c:" + item.catalogId);
    const work = workOf(item);
    if (work && (item.kind === "movie" || item.kind === "series")) {
      for (const ns of namespaces) if (work.ids && work.ids[ns]) out.push("i:" + item.kind + ":" + ns + ":" + work.ids[ns]);
      if (work.key && work.year > 0) out.push("t:" + item.kind + ":" + work.key + ":" + work.year);
      if (Array.isArray(work.roots)) for (const id of work.roots) out.push("c:" + id);
    }
    return out;
  }

  function conflict(a, b) {
    if (a.kind !== b.kind) return true;
    if (a.kind + ":" + a.id === b.kind + ":" + b.id) return false;
    const x = workOf(a), y = workOf(b);
    // A catalog cohort includes evidence from titles outside the visible list.
    // Two same-year remakes can still be separate works.
    if ((x?.roots && b.catalogId) || (y?.roots && a.catalogId)) {
      return !(x?.roots?.includes(b.catalogId) || y?.roots?.includes(a.catalogId));
    }
    if (!x || !y) return false;
    if (x.year > 0 && y.year > 0 && x.year !== y.year) return true;
    return namespaces.some(ns => x.ids && y.ids && x.ids[ns] && y.ids[ns] && x.ids[ns] !== y.ids[ns]);
  }

  // A lookup over saved rows (most recent first). match(item, copies) is the saved row for
  // that card's work, checking the copies behind a collapsed card too; all() every one.
  function index(rows) {
    const map = new Map();
    function add(row) {
      for (const key of keys(row)) {
        const list = map.get(key);
        if (!list) map.set(key, [row]);
        else if (!list.includes(row)) list.push(row);
      }
    }
    for (const row of rows || []) add(row);
    function all(item, copies) {
      const found = [];
      for (const candidate of copies && copies.length ? [item].concat(copies) : [item]) {
        if (!candidate) continue;
        for (const key of keys(candidate)) for (const row of map.get(key) || []) {
          if (!found.includes(row) && !conflict(row, candidate)) found.push(row);
        }
      }
      return found;
    }
    return {all, add, match: (item, copies) => all(item, copies)[0] || null, get size() { return map.size; }};
  }

  // One row per work, the first (most recent) copy kept.
  function unique(rows) {
    const kept = [], seen = index([]);
    for (const row of rows) {
      if (seen.match(row)) continue;
      kept.push(row);
      seen.add(row);
    }
    return kept;
  }

  const episodeKey = (season, number) => (Number(season) || 0) * 10000 + (Number(number) || 0);

  function dateKey(time) {
    const date = new Date(time);
    return [date.getFullYear(), String(date.getMonth() + 1).padStart(2, "0"), String(date.getDate()).padStart(2, "0")].join("-");
  }

  // Where the viewer is in each show, from episode rows (Continue watching from any device
  // and this TV's own episode records): {seriesId, seriesWork?, season, number, playedAt,
  // next?}. A NEXT row (the catalog's "Up next") means the one before it was finished, so
  // it is still ahead of the viewer. Returns lookup(show) → {key, at, seriesId} or null,
  // the furthest episode reached and the latest watch, across copies of the work.
  function frontiers(rows) {
    const entries = [];
    for (const row of rows || []) {
      if (!row || row.seriesId === undefined || row.seriesId === null || row.seriesId === "") continue;
      const at = Number(row.playedAt) || 0;
      entries.push({kind: "series", id: String(row.seriesId), work: row.seriesWork,
        key: episodeKey(row.season, row.number) - (row.next ? .5 : 0), at});
    }
    const lookup = index(entries);
    return show => {
      let best = null;
      for (const entry of lookup.all(show)) {
        if (!best) best = {key: entry.key, at: entry.at, seriesId: entry.id};
        else {
          best.key = Math.max(best.key, entry.key);
          if (entry.at > best.at) { best.at = entry.at; best.seriesId = entry.id; }
        }
      }
      return best;
    };
  }

  // The newest aired episode in a show's list, specials aside: {id, catalogId, season,
  // number, airDate}. An episode dated after today isn't out yet.
  function latestAired(episodes, today) {
    let latest = null;
    for (const episode of episodes || []) {
      if (!episode || !(Number(episode.season) > 0) || (episode.airDate && episode.airDate > today)) continue;
      if (!latest || episodeKey(episode.season, episode.number) > episodeKey(latest.season, latest.number)) latest = episode;
    }
    return latest && {id: String(latest.id), catalogId: latest.catalogId || "", season: Number(latest.season),
      number: Number(latest.number), airDate: latest.airDate || ""};
  }

  // When the viewer last watched the show, or saved it.
  function reference(frontier, savedAt) {
    return Math.max(frontier && frontier.at || 0, Number(savedAt) || 0);
  }

  // A provider listing older than the reference can't hold anything new: no read needed.
  function worthChecking({frontier, savedAt, addedAt}) {
    const since = reference(frontier, savedAt);
    return since > 0 && !(Number(addedAt) > 0 && Number(addedAt) <= since);
  }

  function isNew({latest, frontier, savedAt, addedAt}) {
    const since = reference(frontier, savedAt);
    if (!latest || !(since > 0)) return false;
    if (frontier && episodeKey(latest.season, latest.number) <= frontier.key) return false;
    if (latest.airDate) return latest.airDate >= dateKey(since);
    return Number(addedAt) > since;
  }

  // My Shows / My Movies order: a new episode first, then the latest watch or save.
  // A film the viewer finished goes after the ones still to watch.
  function order(rows, {savedAt, lastAt, fresh, finished}) {
    return rows.map((row, i) => ({row, i, fresh: fresh && fresh(row) ? 1 : 0, done: finished && finished(row) ? 1 : 0,
      at: Math.max(Number(savedAt(row)) || 0, Number(lastAt && lastAt(row)) || 0)}))
      .sort((a, b) => b.fresh - a.fresh || a.done - b.done || b.at - a.at || a.i - b.i).map(entry => entry.row);
  }

  // Check saved shows for a new episode, at most `concurrency` at a time and only those
  // whose listing may have changed. summary(show) → latest aired (cached by the caller);
  // watched(episode) → whether the viewer already played it, asked before any episode is
  // called new: their place here can lag a device or copy this TV doesn't see.
  // report(show, latest|null) is called once per show.
  async function scan({shows, frontier, savedAt, summary, watched, report, current, concurrency = 2}) {
    const pending = shows[Symbol.iterator]();
    async function worker() {
      for (const show of pending) {
        if (!current()) return;
        const place = frontier(show), saved = savedAt(show), addedAt = show.addedAt;
        if (!worthChecking({frontier: place, savedAt: saved, addedAt})) { report(show, null); continue; }
        let latest = null;
        try { latest = await summary(show); } catch (_) { report(show, null); continue; }
        if (!current()) return;
        if (!isNew({latest, frontier: place, savedAt: saved, addedAt})) { report(show, null); continue; }
        if (watched) {
          let seen = false;
          try { seen = await watched(latest, show); } catch (_) { seen = false; }
          if (!current()) return;
          if (seen) { report(show, null); continue; }
        }
        report(show, latest);
      }
    }
    await Promise.all(Array.from({length: Math.max(1, concurrency)}, worker));
  }

  // Which saved shows one check covers: the first `head` (the ones on screen) and a window
  // that moves through the rest, so the tail of a long list, the likeliest to have
  // something new, is reached over successive checks. Returns the next window's start.
  function rotation(rows, offset, size = 24, head = 12) {
    const first = rows.slice(0, head), rest = rows.slice(head), room = Math.max(0, size - first.length);
    if (!room) return {shows: first, next: 0};
    if (rest.length <= room) return {shows: rows.slice(), next: 0};
    const start = (Number(offset) || 0) % rest.length, take = Math.min(room, rest.length);
    return {shows: first.concat(Array.from({length: take}, (_, i) => rest[(start + i) % rest.length])),
      next: (start + take) % rest.length};
  }

  // A small per-viewer memo of each show's newest aired episode, kept with the listing
  // revision it was read at (the catalog's added_at, the provider's last_modified for a
  // series). An unchanged listing reuses it for a day; IDs and numbers only, no URLs.
  function summaries(storage, key, limit = 60) {
    let rows = {};
    try {
      const saved = JSON.parse(storage.getItem(key) || "null");
      if (saved && typeof saved === "object" && !Array.isArray(saved)) rows = saved;
    } catch (_) { rows = {}; }
    function save() {
      const ids = Object.keys(rows).sort((a, b) => rows[b].at - rows[a].at).slice(0, limit);
      rows = Object.fromEntries(ids.map(id => [id, rows[id]]));
      try { storage.setItem(key, JSON.stringify(rows)); } catch (_) { /* This session keeps its memo. */ }
    }
    return {
      get(id, addedAt, now = Date.now()) {
        const row = rows[id];
        if (!row || !(now - row.at < (addedAt > 0 && row.addedAt === addedAt ? 86400000 : 4 * 3600000))) return undefined;
        return row.latest || null;
      },
      set(id, addedAt, latest, now = Date.now()) {
        const clean = latest && {id: String(latest.id).slice(0, 200), catalogId: String(latest.catalogId || "").slice(0, 260),
          season: latest.season, number: latest.number, airDate: /^\d{4}-\d{2}-\d{2}$/.test(latest.airDate) ? latest.airDate : ""};
        if (clean && /[:/]{2}|[?@&=]/.test(clean.id + clean.catalogId.replace(/^1:episode:/, ""))) return;
        rows[id] = {at: now, addedAt: Number(addedAt) || 0, latest: clean || null};
        save();
      }
    };
  }

  const api = {keys, index, unique, episodeKey, dateKey, frontiers, latestAired, worthChecking, isNew, order, scan, rotation, summaries};
  if (typeof module !== "undefined" && module.exports) module.exports = api;
  if (root) root.TVFavorites = api;
})(typeof window !== "undefined" ? window : null);
