/* One card per work, not one per language copy (opus-editions).
 *
 * Providers file one work several times ("GR - Lost", "EN - Lost (US)", "AR - Lost").
 * The catalog decides which copies are the same work (content_versions.go
 * sameExactWork); signed-in lists collapse them with the same rule, on what each row
 * carries (profile-feed.js `work`):
 *
 *   - exact_work.root_ids, sent on a page only when the title is ambiguous, is the
 *     catalog's own answer: two copies are one work when one lists the other;
 *   - otherwise the catalog's identity inputs: the canonical title's key, the year and
 *     IMDb/TMDB/TVDB IDs, under sameExactWork's rules (a shared ID or the same title, no
 *     conflicting year or ID, and a missing year or ID never bridges a conflict among
 *     the copies in view).
 *
 * A copy joins a group only if it is the same work as every copy already in it. Rows
 * without `work` (device-only lists, live channels, episodes) are never grouped.
 *
 * The card shows one copy: the one watched last, else the best picture, else one in
 * the viewer's language, else the first in the list's own order.
 */
(function (root) {
  "use strict";

  const namespaces = ["imdb", "tmdb", "tvdb"];

  function conflict(a, b) {
    return a.year > 0 && b.year > 0 && a.year !== b.year ||
      namespaces.some(ns => a.ids[ns] && b.ids[ns] && a.ids[ns] !== b.ids[ns]);
  }
  function sharedID(a, b) {
    return namespaces.some(ns => a.ids[ns] && a.ids[ns] === b.ids[ns]);
  }

  // sameExactWork for two identities among the identities in view (`universe`).
  function sameWork(a, b, universe) {
    if (!a || !b || a.kind !== b.kind) return false;
    if (a.roots || b.roots) {
      return !!(a.roots && a.roots.includes(b.catalogId) || b.roots && b.roots.includes(a.catalogId));
    }
    if (conflict(a, b)) return false;
    const strong = sharedID(a, b);
    if (!strong && (!a.key || a.key !== b.key)) return false;
    const years = new Set(), ids = {imdb: new Set(), tmdb: new Set(), tvdb: new Set()};
    for (const c of universe) {
      if (c.kind !== a.kind || c.roots) continue;
      if (strong ? !sharedID(a, c) && !sharedID(b, c) : c.key !== a.key) continue;
      if (c.year > 0) years.add(c.year);
      if (a.year > 0 && c.year > 0 && a.year !== c.year || b.year > 0 && c.year > 0 && b.year !== c.year) continue;
      for (const ns of namespaces) if (c.ids[ns]) ids[ns].add(c.ids[ns]);
    }
    if ((!(a.year > 0) || !(b.year > 0)) && years.size > 1) return false;
    return !namespaces.some(ns => ids[ns].size > 1 && (!a.ids[ns] || !b.ids[ns]));
  }

  function workOf(item) {
    const work = item && (item.kind === "movie" || item.kind === "series") && item.work;
    if (!work || typeof work !== "object") return null;
    return {kind: item.kind, catalogId: item.catalogId, key: work.key || "", year: Number(work.year) || 0,
      ids: work.ids || {}, roots: Array.isArray(work.roots) && work.roots.length ? work.roots : null};
  }

  // A collector for one list. add(items) files each copy into a work and returns the
  // works it started and the works it added copies to. Paged lists call add() per page,
  // so a copy on a later page joins the card already shown instead of a new one.
  function collector() {
    const groups = [], byItem = new Map(), index = new Map(), universe = [];
    const keysOf = work => work.roots ? work.roots.map(id => "r:" + id).concat("r:" + work.catalogId) :
      [work.key && "t:" + work.kind + ":" + work.key].concat(namespaces.map(ns => work.ids[ns] && "i:" + work.kind + ":" + ns + ":" + work.ids[ns])).filter(Boolean);
    function add(items) {
      const started = [], grown = new Set();
      const fresh = [];
      for (const item of items) {
        const work = workOf(item);
        if (work && !work.roots) universe.push(work);
        fresh.push([item, work]);
      }
      for (const [item, work] of fresh) {
        let home = null;
        if (work) {
          const candidates = new Set();
          for (const key of keysOf(work)) for (const group of index.get(key) || []) candidates.add(group);
          for (const group of candidates) {
            if (group.works.every(other => sameWork(work, other, universe))) { home = group; break; }
          }
        }
        if (home) {
          home.copies.push(item);
          home.works.push(work);
          if (!started.includes(home)) grown.add(home);
        } else {
          home = {copies: [item], works: work ? [work] : [], first: groups.length};
          groups.push(home);
          started.push(home);
        }
        byItem.set(item, home);
        if (work) for (const key of keysOf(work)) {
          if (!index.has(key)) index.set(key, []);
          if (!index.get(key).includes(home)) index.get(key).push(home);
        }
      }
      return {started, grown: Array.from(grown)};
    }
    return {add, groups: () => groups.slice(), groupOf: item => byItem.get(item) || null};
  }

  // Works in first-seen order for a list read in one go.
  function group(items) {
    const works = collector();
    works.add(items);
    return works.groups();
  }

  // Which copy the card shows. `progress(copy)` is the store's record; `score(copy)` the
  // picture (Details' versionScore); `language` the viewer's language ("ar") and
  // `speaks(copy, language)` whether a copy is in it. Returns {copy, why}.
  function choose(copies, {progress, score, language, speaks} = {}) {
    let last = null, lastAt = 0;
    for (const copy of copies) {
      const p = progress ? progress(copy) : null;
      if (p && (!p.sourceId || p.sourceId === (copy.catalogId || copy.id)) && p.playedAt > lastAt && (p.position > 0 || p.completed)) { last = copy; lastAt = p.playedAt; }
    }
    if (last) return {copy: last, why: "last"};
    const scores = copies.map(copy => score ? score(copy) || 0 : 0), best = Math.max(...scores);
    const top = copies.filter((_, i) => scores[i] === best);
    if (top.length === 1) return {copy: top[0], why: top[0] === copies[0] ? "" : "best"};
    const own = language && speaks ? top.find(copy => speaks(copy, language)) : null;
    if (own) return {copy: own, why: own === copies[0] ? "" : "language"};
    return {copy: top[0], why: top[0] === copies[0] ? "" : "best"};
  }

  const api = {sameWork, workOf, collector, group, choose};
  if (typeof module !== "undefined" && module.exports) module.exports = api;
  if (root) root.TVEditions = api;
})(typeof window !== "undefined" ? window : null);
