// Data for signed-in Home. Loaded after the first card paints.
(function () {
  "use strict";
  const day = 86400000;
  function dateKey(date) {
    return [date.getFullYear(), String(date.getMonth() + 1).padStart(2, "0"), String(date.getDate()).padStart(2, "0")].join("-");
  }

  function viewerShows(feed, continuing, favorites) {
    const shows = new Map();
    for (const item of [...continuing, ...favorites]) {
      if (!feed.identify(item)) continue;
      const show = item.kind === "episode" && item.seriesId ?
        {kind:"series", id:item.seriesId, title:item.seriesTitle || "Series"} : item;
      if (show.kind === "series" && !shows.has(show.id)) shows.set(show.id, show);
      if (shows.size === 12) break;
    }
    return Array.from(shows.values());
  }

  async function newEpisodes({feed, shows, seriesEpisodes, current}) {
    const today = new Date(), oldest = new Date(today.getFullYear(), today.getMonth(), today.getDate() - 13);
    const first = dateKey(oldest), last = dateKey(today), rows = [];
    const pending = shows.values();
    // Bound simultaneous episode reads, including large shows with many seasons.
    async function readShows() {
      for (const show of pending) {
        if (!current()) return;
        let queue;
        try { queue = await seriesEpisodes(show); } catch (_) { continue; }
        for (const item of queue) {
          if (item.airDate >= first && item.airDate <= last) rows.push({item, queue});
        }
      }
    }
    await Promise.all([readShows(), readShows()]);
    if (!current() || !rows.length) return [];
    const progress = await feed.episodeProgress(rows.map(row => row.item), current);
    for (const row of rows) {
      const remote = progress.get(row.item.catalogId);
      if (remote) row.item = {...row.item, accountProgress:remote};
    }
    return rows.sort((a,b) => b.item.airDate.localeCompare(a.item.airDate) || a.item.seriesTitle.localeCompare(b.item.seriesTitle) ||
      b.item.season - a.item.season || b.item.number - a.item.number);
  }

  async function onNow({feed, store, favorites, visible, current}) {
    const at = Date.now(), lastWatch = store.lastLiveWatch?.();
    if (!(lastWatch >= at - 14 * day && lastWatch <= at)) return [];
    if (!current()) return [];
    const saved = await TVLiveDirectory.savedChannels(feed, favorites.concat(store.recentChannels()), visible, current);
    const channels = await TVLiveDirectory.tuneChannels(feed, saved, store, visible, current);
    const lineup = channels.map(ch => ch.tune), guide = new Map();
    const guideItems = channels.map(ch => ch.guideItem || ch.streams[0]);
    for (let i = 0; i < lineup.length && current(); i += 200) {
      try {
        for (const [id, entry] of await feed.nowNext(guideItems.slice(i, i + 200))) guide.set(id, entry);
      } catch (_) { /* The grouped directory also carries now and next. */ }
    }
    const now = Date.now();
    return channels.flatMap(ch => {
      const item = ch.tune, info = guide.get((ch.guideItem || ch.streams[0]).catalogId);
      const programme = [info?.next, info?.now, ch.next, ch.now].find(p => p && p.start <= now && now < p.end);
      const next = programme && [info?.next, ch.next].find(p => p && p.start >= programme.end);
      return programme ? [{item, programme, next, channel:ch.title, genre:ch.genre, lineup}] : [];
    });
  }

  async function sportToday({feed, visible, current}) {
    const parts = await Promise.allSettled([feed.sportsEvents({allowStale:true}), feed.fixtures({allowStale:true})]);
    const lists = parts.map(p => p.status === "fulfilled" && Array.isArray(p.value?.items) ? p.value.items : []);
    if (!current() || !lists.some(rows => rows.length)) return [];
    const events = await TVStartup.sportRows(...lists);
    const at = Date.now(), today = dateKey(new Date(at));
    const candidates = events.filter(event => event.channels.length && ((event.status === "LIVE" && event.time <= at) ||
      (event.time >= at && dateKey(new Date(event.time)) === today &&
      !["FINISHED","CANCELLED","CANCELED","POSTPONED","ABANDONED"].includes(event.status))))
      .sort((a,b) => Number(b.status === "LIVE") - Number(a.status === "LIVE") || (a.status === "LIVE" && b.importance - a.importance) || a.time - b.time);
    const checked = new Map(), rows = [];
    async function match(event) {
      for (const link of event.channels) {
        if (!current()) break;
        if (!checked.has(link.channel_id)) checked.set(link.channel_id, feed.sportsChannel(link).catch(() => null));
        const channel = await checked.get(link.channel_id);
        if (channel && !channel.failedCheck && visible(channel) && !(channel.offAirAt > at - 1800000 && channel.offAirAt <= at + 300000)) {
          return {event, channel};
        }
      }
    }
    // Verify links under the selected viewer before offering a match. Stop once the shelf is full.
    for (let i = 0; current() && i < candidates.length && rows.length < 20; i += 3) {
      rows.push(...(await Promise.all(candidates.slice(i, i + 3).map(match))).filter(Boolean));
    }
    return rows.slice(0, 20);
  }
  window.TVHomeRows = {viewerShows, newEpisodes, onNow, sportToday};
})();
