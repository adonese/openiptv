// The group ID identifies a directory row. Only real media copies reach the player or viewer store.
(function () {
  "use strict";
  const nowKey = "directory/now", allKey = "directory/all", countryKey = "directory/country";
  const genreKey = id => "directory/genre/" + id;
  const tileCount = 16, uhdKey = "directory/uhd";
  const discoveryKey = genre => "directory/discover-" + genre;
  const liveSportKey = "directory/live-sport";
  const collectionKey = id => "directory/collection/" + id;
  const sportsGenre = {id:"sports", name:"Sports"};
  const acrossTitle = genre => genre.name + " across regions";
  function discoveryGenres(index) {
    if (!index) return [sportsGenre]; // Older feeds still support the Sports shortcut.
    return index.genres.filter(genre => index.regions.some(region => region.genres[genre.id] > 0));
  }
  const tiers = ["8K", "4K", "Full HD", "HD", "SD"];
  const tierNames = {UHD:"4K", FHD:"Full HD", "1080p":"Full HD", "720p":"HD", "2160p":"4K", "3840p":"4K"};

  // These directory buckets describe picture quality and have no country of their own.
  const regionLabel = region => ["4K","8K","UHD"].includes(region) ? "" : region || "";

  function measuredPicture(copy) {
    const dimensions = /^(\d+)×(\d+)$/.exec(copy.resolution || "");
    if (dimensions) {
      const name = TVFormat.pictureName(+dimensions[1], +dimensions[2]);
      return tierNames[name] || name;
    }
    return "";
  }
  function picture(copy) {
    const measured = measuredPicture(copy);
    if (measured) return measured;
    if (tiers.includes(copy.listedQuality)) return copy.listedQuality;
    // Older catalogs send presentation tags without an explicit directory tier.
    const tags = (copy.tags || []).map(tag => String(tag).replace(/^QUALITY:/i, "").toUpperCase());
    return tiers.find(tier => tags.some(tag => (tierNames[tag] || tierNames[tag.toLowerCase()] || tag) === tier)) || "";
  }

  function serviceLabel(copy) {
    if (copy.liveKind === "radio" || copy.liveGenre === "radio") return "Radio";
    if (copy.liveKind === "ambient") return "Ambient";
    if (copy.liveKind === "loop") return "24/7 loop";
    return copy.liveGenre === "loops" ? "24/7" : "";
  }

  function chooseSource(copies, preferred, saved, qualityOf = picture) {
    const healthy = copies.filter(copy => !copy.failedCheck);
    const candidates = healthy.length ? healthy : copies;
    const exact = candidates.find(copy => copy.id === saved);
    if (exact && (!preferred || !qualityOf(exact) || qualityOf(exact) === preferred)) return exact;
    if (!preferred) return candidates[0];
    const at = tiers.indexOf(preferred);
    for (const tier of tiers.slice(at).concat(tiers.slice(0, at).reverse())) {
      const matches = candidates.filter(copy => qualityOf(copy) === tier);
      if (matches.length) return matches.find(copy => copy.resolution) || matches[0];
    }
    return candidates[0];
  }

  // A viewer may have picked a seventh (or later) copy. Resolve missing IDs in
  // one batched lookup and require the catalog to put each in the same group.
  async function tuneChannels(feed, channels, store, visible, current, uhd = false, discovery = false) {
    const missing = channels.map(ch => store.liveSource?.(ch.id)).filter((id, i) =>
      id && !channels[i].streams.some(copy => copy.id === id));
    const extras = missing.length ? await channelsFor(feed, missing.map(id => ({kind:"live", id})), current)
      .catch(() => null) : null;
    if (!current()) return [];
    return channels.flatMap(ch => {
      const saved = store.liveSource?.(ch.id), extra = extras?.get(saved);
      const copy = extra?.id === ch.id && extra.streams.find(s => s.id === saved);
      const streams = copy ? ch.streams.concat(copy) : ch.streams;
      const available = streams.filter(visible);
      const best = chooseSource(available.filter(s => !s.failedCheck), "8K");
      if (!available.length || uhd && !["4K", "8K"].includes(best && picture(best))) return [];
      const preferred = store.liveQuality?.() || "";
      if (discovery) available.sort(byPicture);
      const tune = chooseSource(uhd ? available.filter(s => ["4K", "8K"].includes(picture(s)) && !s.failedCheck) : available,
        uhd ? "4K" : preferred, saved, discovery ? searchPicture : picture);
      return [{...ch, streams, tune, best}];
    });
  }

  // A league search can find the permanent league channels between matches. The
  // broadcaster's schedule supplies the separate, fixture-specific channel links.
  const topics = [
    {name:"Premier League", aliases:["pl","premier league","english premier league","epl","premiership","preimer league"],
      terms:["Sky Sports Premier League","Sky Sports Main Event","Premier League","TNT Sports"], competition:/^(?:(?:england |english )(?:english )?)?(?:premier league|epl)(?: 20[0-9 ]+)?$/,
      channel:/\b(?:sky sports? (?:premier league|main events?)|supersport premier league|dazn (?:epl|premier league)|epl \d+)\b/},
    {name:"La Liga", aliases:["la liga","laliga","la liga ea sports","laliga ea sports","spanish football","spanish league"],
      terms:["LaLiga","La Liga","Premier Sports"], competition:/^(?:(?:spain |spanish )(?:spanish )?)?(?:la ?liga(?: ea sports)?|league primera division|primera division)(?: 20[0-9 ]+)?$/,
      channel:/\bla ?liga(?:tv)?\b/},
    {name:"Champions League", aliases:["champions league","uefa champions league","ucl"],
      terms:["Champions League","TNT Sports"], competition:/^(?:europe )?(?:uefa )?champions league(?: 20[0-9 ]+)?(?: league (?:stage|phase)| group stage| knockout phase play offs| round of (?:16|32)| quarter finals?| semi finals?| final)?$/,
      channel:/\b(?:uefa )?champions league\b/},
    {name:"Spanish channels", aliases:["spanish channels","spanish","spain","espana","espanol"], region:"ES"}
  ];
  function searchTopic(query) {
    return topics.find(topic => topic.aliases.includes(TVSearch.normalize(query)));
  }
  // The schedule supplies the choices, including sports with no search alias
  // or dedicated channel. Keep country qualifiers on similarly named leagues.
  function competitionName(event) {
    const name = event.competition || "";
    const normalized = TVSearch.normalize(name);
    return topics.find(topic => topic.competition?.test(normalized))?.name || name;
  }
  function competitions(events) {
    const groups = new Map(), now = Date.now();
    for (const event of events) {
      const id = competitionName(event);
      if (!id) continue;
      if (!groups.has(id)) groups.set(id, {id, name:id, live:0, linked:0, importance:0, next:Infinity});
      const group = groups.get(id);
      if (!event.channels.length || event.status !== "LIVE" && event.time < now) continue;
      if (event.status === "LIVE") group.live++;
      group.linked++;
      group.importance = Math.max(group.importance, event.importance || 0);
      group.next = Math.min(group.next, event.time);
    }
    for (const group of groups.values()) {
      if (group.live) group.name += " · " + group.live + " live";
      else if (group.linked) group.name += " · " + group.linked + " upcoming";
    }
    return [...groups.values()].sort((a,b) => Number(!!b.live) - Number(!!a.live) ||
      Number(!!b.linked) - Number(!!a.linked) || b.importance - a.importance || b.live - a.live ||
      a.next - b.next || a.name.localeCompare(b.name));
  }
  function topicChannel(topic, item, category = "") {
    const title = TVSearch.normalize([item.title, item.providerTitle].filter(Boolean).join(" ").replace(/⚽/g, "o"));
    const region = TVSearch.normalize(item.country || "");
    const prefix = TVSearch.normalize(category || item.providerTitle || item.title);
    if (topic.region) return /^(es|esp|spain|espana|spanish)( |$)/.test(prefix) ||
      /^(es|esp|spain|espana|spanish)$/.test(region) || /\b(spanish|espanol)\b/.test(title);
    if (/\b(?:next|ppv|preview|team talks|vs?|replay|highlights)\b/.test(title) || ["placeholder","loop"].includes(item.liveKind)) return false;
    if (topic.name === "La Liga" && /\bpremier sports? [12]\b/.test(title)) {
      return /^(uk|gb|irl|ie)$/.test(region) || /^(uk|gb|irl|ie)( |$)/.test(prefix);
    }
    if (topic.name === "Champions League" && /\b(?:womens?|women s|youth|afc|caf|concacaf|ofc)\b/.test(title)) return false;
    if (topic.name !== "La Liga" && /\btnt sports? (?:1|ultimate)\b/.test(title) &&
      (/^(uk|gb|ie|irl)$/.test(region) || /^(uk|gb|ie|irl)\b/.test(prefix))) return true;
    if (topic.channel.test(title)) return true;
    // beIN holds both leagues in MENA. Only include the MENA sports feeds,
    // never another country's beIN edition or a news channel.
    return /\bbein sports? (?:[1-9]\b|4k\b|(?:en|english|xtra) [1-9]\b)/.test(title) &&
      (/^(ar|arabic|mena|ae|uae)$/.test(region) || /^(ar|arabic|mena|uae) /.test(prefix));
  }
  // Match a specific beIN MENA edition. On a numbered service, 4K describes
  // the copy. On the standalone beIN 4K service it identifies the channel.
  function beinEdition(name) {
    const words = TVSearch.normalize(String(name || "").replace(/⚽/g, "o")).split(" ");
    const start = words.indexOf("bein");
    if (start < 0) return "";
    const parts = words.slice(start + 1).filter(word => !["sport","sports","hd","fhd","sd","raw","hevc","h265","vip","event","only","live"].includes(word));
    const uhd = parts.some(word => ["4k","uhd","2160p"].includes(word));
    const tokens = parts.filter(word => !["4k","uhd","2160p"].includes(word));
    if (!tokens.length && uhd) return "4k";
    const number = tokens.find(word => /^[1-9]$/.test(word));
    if (!number) return "";
    const editions = {en:"en", eng:"en", english:"en", fr:"fr", french:"fr", xtra:"xtra", extra:"xtra", max:"max"};
    const other = tokens.filter(word => word !== number);
    if (other.length > 1 || other.length && !editions[other[0]]) return "";
    return number + (editions[other[0]] || "");
  }
  function searchPicture(item) {
    if (serviceLabel(item) === "Radio") return "";
    const tier = picture(item);
    if (tier) return tier;
    const tag = /(?:^| )(8k|4k|uhd|2160p|fhd|full hd|1080p|hd|720p|sd)(?: |$)/.exec(TVSearch.normalize(item.providerTitle || item.title));
    return tag ? ({"uhd":"4K","2160p":"4K","fhd":"Full HD","full hd":"Full HD","1080p":"Full HD","720p":"HD"}[tag[1]] || tag[1].toUpperCase()) : "";
  }
  function byPicture(a, b) {
    if (serviceLabel(a) === "Radio" && serviceLabel(b) === "Radio") return 0;
    const rank = item => { const index = tiers.indexOf(searchPicture(item)); return index < 0 ? tiers.length : index; };
    const confirmed = item => serviceLabel(item) !== "Radio" && ["8K","4K","Full HD"].includes(measuredPicture(item));
    return Number(confirmed(b)) - Number(confirmed(a)) || rank(a) - rank(b) || Number(!!b.resolution) - Number(!!a.resolution);
  }
  function available(item, visible) {
    const now = Date.now();
    return visible(item) && !item.failedCheck && !(item.offAirAt > now - 1800000 && item.offAirAt <= now + 300000);
  }
  async function discoveryCopies(feed, groups, store, visible, current) {
    const rows = await tuneChannels(feed, groups, store, item => available(item, visible), current, false, true);
    return rows.map(row => row.tune).sort(byPicture);
  }
  // Keep the strongest picture tier first and introduce different regions within it.
  function discoveryPreview(copies, limit) {
    const names = new Set(), picks = [];
    for (let first = 0; first < copies.length && picks.length < limit;) {
      let end = first + 1;
      while (end < copies.length && byPicture(copies[first], copies[end]) === 0) end++;
      const regions = new Map();
      for (const copy of copies.slice(first, end)) {
        const name = TVSearch.normalize(copy.displayTitle || copy.title);
        if (names.has(name)) continue;
        names.add(name);
        if (!regions.has(copy.directoryRegion)) regions.set(copy.directoryRegion, []);
        regions.get(copy.directoryRegion).push(copy);
      }
      for (let i = 0; picks.length < limit; i++) {
        const round = [...regions.values()].flatMap(group => group[i] ? [group[i]] : []);
        if (!round.length) break;
        picks.push(...round);
      }
      first = end;
    }
    return picks.slice(0, limit);
  }
  async function leagueChannels(topic, feed, store, visible, current, local, categories) {
    let hits;
    const scheduled = new Set();
    if (feed?.liveChannels) {
      if (topic.region) {
        try {
          const page = await feed.liveChannels({region:topic.region, order:"discovery", limit:60, includeShopping:!!store.showShopping?.()});
          return await discoveryCopies(feed, page.items, store, visible, current);
        } catch (_) { /* Use the provider's categories while the directory is unavailable. */ }
      } else {
        const terms = [...topic.terms, "beIN SPORTS"];
        const [events, ...pages] = await Promise.allSettled([
          feed.sportsEvents?.({discovery:true}), ...terms.map(term => feed.search("live", term, 60))
        ]);
        for (const event of events.value?.items || []) {
          if (!["LIVE","UPCOMING"].includes(event.status) || !topic.competition.test(TVSearch.normalize(event.competition || ""))) continue;
          for (const link of event.channels || []) {
            const item = link && feed.identify({kind:"live", id:link.channel_remote_id}, false);
            if (item && item.catalogId === link.channel_id) scheduled.add(item.catalogId);
          }
        }
        if (pages.some(page => page.status === "fulfilled")) {
          hits = pages.flatMap(page => page.value?.items || []).filter(item => topicChannel(topic, item));
        }
      }
    }
    if (!current()) return [];
    if (!hits && !scheduled.size) {
      const [items, groups] = await Promise.all([local(), categories().catch(() => [])]);
      const names = new Map(groups.map(group => [group.id, group.name]));
      hits = items.filter(item => topicChannel(topic, item, names.get(item.categoryId)));
    }
    const copies = [...new Map((hits || []).filter(item => available(item, visible)).map(item => [item.id, item])).values()];
    if (!feed?.liveChannels) return copies.sort(byPicture);
    const ids = [...new Set([...scheduled, ...copies.map(item => item.catalogId).filter(Boolean)])];
    const groups = new Map(), failedIds = new Set();
    for (let i = 0; i < ids.length && current(); i += 100) {
      try {
        const page = await feed.liveChannels({mediaIds:ids.slice(i, i + 100)});
        for (const group of page.items) {
          const prior = groups.get(group.id);
          if (prior) {
            const known = new Set(prior.streams.map(s => s.id));
            prior.streams.push(...group.streams.filter(s => !known.has(s.id)));
          } else groups.set(group.id, {...group, streams:group.streams.slice()});
        }
      } catch (_) {
        for (const id of ids.slice(i, i + 100)) failedIds.add(id);
      }
    }
    if (!current()) return [];
    const resolved = await discoveryCopies(feed, [...groups.values()], store, visible, current);
    return resolved.concat(copies.filter(item => (!item.catalogId || failedIds.has(item.catalogId)) && !groups.has(item.directoryId))).sort(byPicture);
  }

  // One batched directory lookup resolves every match. The catalog ranks the
  // broadcasters, then the viewer's preferences pick the copy within each one.
  async function matchChannels(feed, events, store, visible, current) {
    const ids = [...new Set(events.flatMap(event => event.channels.map(link => link.channel_id)))];
    const byMedia = new Map(), covered = new Set();
    for (let i = 0; current() && i < ids.length; i += 100) {
      const page = await feed.liveChannels({mediaIds:ids.slice(i, i + 100)});
      if (!current()) return [];
      const rows = await tuneChannels(feed, page.items, store, copy => available(copy, visible), current, false, true);
      for (const group of page.items) for (const copy of group.streams) covered.add(copy.catalogId);
      for (const row of rows) for (const copy of row.streams) byMedia.set(copy.catalogId, row);
    }
    return events.map(event => {
      const seen = new Set(), channels = [];
      for (const link of event.channels) {
        const group = byMedia.get(link.channel_id);
        if (!group || seen.has(group.id)) continue;
        seen.add(group.id);
        channels.push({...group, fixtureLink:link});
      }
      return {event, channels, covered};
    });
  }

  async function liveSport(feed, store, visible, current) {
    let result, fixtures;
    try { result = await feed.sportsEvents(); }
    catch (error) {
      if (!current() || !feed.fixtures) throw error;
      fixtures = await feed.fixtures();
    }
    if (!current()) return [];
    const events = (await TVStartup.sportRows(result?.items || [], fixtures?.items || [])).filter(row => row.status === "LIVE" && row.channels.length);
    const matches = await matchChannels(feed, events, store, visible, current);
    const seen = new Set();
    return matches.flatMap(({event,channels}) => {
      const choice = channels.find(ch => !seen.has(ch.id));
      if (!choice) return [];
      seen.add(choice.id);
      return [{...choice, event}];
    });
  }

  async function savedChannels(feed, items, visible, current, limit = Infinity) {
    const ids = new Set();
    for (const item of items) {
      const linked = item.kind === "live" && visible(item) && feed.identify(item);
      if (linked) ids.add(linked.catalogId);
      if (ids.size >= limit) break;
    }
    const keys = Array.from(ids), groups = new Map();
    for (let i = 0; i < keys.length && current(); i += 100) {
      const page = await feed.liveChannels({mediaIds:keys.slice(i, i + 100)});
      for (const channel of page.items) {
        if (!groups.has(channel.id) && visible(channel.streams[0])) groups.set(channel.id, channel);
      }
    }
    return Array.from(groups.values());
  }

  // The directory channel of each saved copy, by copy id, from the same lookup as
  // savedChannels: the catalog's channel name (what Home's On now shows) and its now, next
  // and guide copy. A lookup names each channel once, so a second copy of a channel already
  // answered for, and not among its listed streams, is asked for again on its own.
  async function channelsFor(feed, items, current) {
    const wanted = new Map(), found = new Map();
    for (const item of items) {
      const linked = item?.kind === "live" && feed.identify(item);
      if (linked && !wanted.has(linked.catalogId)) wanted.set(linked.catalogId, item.id);
    }
    let left = Array.from(wanted.keys());
    for (let round = 0; round < 2 && left.length; round++) {
      for (let i = 0; i < left.length; i += 100) {
        if (!current()) return null;
        const page = await feed.liveChannels({mediaIds:left.slice(i, i + 100)});
        for (const channel of page.items) for (const stream of channel.streams) {
          if (wanted.has(stream.catalogId) && !found.has(stream.catalogId)) found.set(stream.catalogId, channel);
        }
      }
      left = left.filter(id => !found.has(id));
    }
    if (!current()) return null;
    const result = new Map();
    for (const [catalogId, id] of wanted) result.set(id, found.get(catalogId) || null);
    return result;
  }

  async function open({feed, store, frame, visible, choose, current, index}) {
    const {regions, genres, allRegions, collections = []} = await index();
    if (!current()) return;
    const lastCountry = frame.country || store.lastCountry?.();
    const all = {id:"*", name:"All regions", count:0, uhdCount:0, genres:{}};
    for (const region of regions) {
      all.count += region.count;
      all.uhdCount += region.uhdCount || 0;
      for (const [id, count] of Object.entries(region.genres)) all.genres[id] = (all.genres[id] || 0) + count;
    }
    const choices = [all, ...regions];
    let country = choices.find(r => r.id === lastCountry) || regions[0];
    const includeShopping = !!store.showShopping?.();
    // Keep Sports in the column and add just the cross-region category opened
    // from Find channels. Returning from playback keeps its page and country.
    const across = new Map([[discoveryKey("sports"), sportsGenre]]);
    const opened = genres.find(g => discoveryKey(g.id) === frame.category);
    if (opened) across.set(frame.category, opened);
    let tuned;
    const curated = new Map(collections.map(c => [collectionKey(c.id), c]));
    const playing = !across.has(frame.category) && !curated.has(frame.category) && frame.category !== liveSportKey && frame.tunedId && feed.identify({kind:"live", id:frame.tunedId});
    if (playing) {
      const result = await feed.liveChannels({mediaIds:[playing.catalogId], includeShopping});
      if (!current()) return;
      tuned = result.items.find(ch => ch.streams.some(s => s.id === frame.tunedId) && visible(ch.streams[0]));
      if (tuned && country !== all) country = regions.find(r => r.id === tuned.country) || country;
    }
    // Older catalogs can browse all regions through their discovery order.
    const globalDiscovery = country === all && !allRegions;
    const region = globalDiscovery ? undefined : country?.id;
    // A plain row, not a dropdown: no caret, no emoji flag (the TV font may not draw it) (V16).
    const countryName = r => r.name || r.id;
    const availableGenres = r => genres.filter(g => r?.genres[g.id] > 0);
    const groups = [{id:nowKey, name:"On now"}];
    if (feed.sportsEvents) groups.push({id:liveSportKey, name:"Live sport now"});
    for (const [id, collection] of curated) groups.push({id, name:collection.name});
    groups.push(...Array.from(across, ([id, genre]) => ({id, name:acrossTitle(genre)})));
    if (country) {
      frame.country = country.id;
      groups.push({id:countryKey, name:countryName(country), kicker:"Region", action() {
        choose("Choose a region", choices.map(r => ({id:r.id, name:countryName(r) + " · " + r.count + (r.count === 1 ? " channel" : " channels")})), country.id, id => {
          const next = choices.find(r => r.id === id);
          store.setCountry?.(id);
          frame.country = id;
          frame.tunedId = null;
          const first = availableGenres(next)[0];
          frame.category = first ? genreKey(first.id) : nowKey;
          frame.focus = "category/" + frame.category;
          frame.cursors = [];
          frame.scrolls = {};
        });
      }});
      if (country.uhdCount) groups.push({id:uhdKey, name:"4K channels", count:country.uhdCount});
      groups.push(...availableGenres(country).map(g => ({id:genreKey(g.id), name:g.name, count:country.genres[g.id]})),
        {id:allKey, name:"All channels", count:country.count, explicit:true});
    }
    const qualityKey = "directory/quality";
    groups.push({id:qualityKey, name:"Preferred quality · " + (store.liveQuality?.() || "Auto"), action() {
      choose("Preferred live quality", [{id:"", name:"Auto · Catalog order"}, ...tiers.map(id => ({id, name:id}))],
        store.liveQuality?.() || "", id => { store.setLiveQuality(id); frame.focus = "category/" + qualityKey; });
    }});
    if (tuned && country !== all && frame.category !== uhdKey) frame.category = groups.some(g => g.id === genreKey(tuned.genre)) ? genreKey(tuned.genre) : nowKey;
    if (!groups.some(g => !g.action && g.id === frame.category)) { frame.category = nowKey; frame.cursors = []; }

    async function mosaic(selected) {
      let favorites = store.favorites();
      if (store.refreshFavorites) {
        try { favorites = await store.refreshFavorites(); } catch (_) { /* Local saves still work offline. */ }
      }
      if (!selected()) return [];
      const resolved = await savedChannels(feed, favorites, visible, selected, tileCount);
      if (!selected()) return [];
      // The lookup returns one group per channel in favourite order, including the chosen copy.
      const rows = new Map();
      function add(channel) {
        if (!visible(channel.streams[0]) || rows.has(channel.id) || rows.size >= tileCount) return;
        rows.set(channel.id, channel);
      }
      if (tuned && frame.tunedId) add(tuned);
      for (const channel of resolved) add(channel);
      if (country && rows.size < tileCount) {
        const popular = await feed.liveChannels({region, order:globalDiscovery ? "discovery" : undefined, limit:tileCount, includeShopping});
        for (const ch of popular.items) add(ch);
      }
      return Array.from(rows.values());
    }
    async function read(id, cursor, selected) {
      const genre = id.startsWith(genreKey("")) ? id.slice(genreKey("").length) : undefined;
      if (id === liveSportKey) {
        const rows = await liveSport(feed, store, visible, selected);
        const choices = competitions(rows.map(row => row.event));
        if (!choices.some(c => c.id === frame.competition)) frame.competition = "";
        const items = frame.competition ? rows.filter(row => competitionName(row.event) === frame.competition) : rows;
        return {items, total:items.length, discovery:true, acrossRegions:true, liveSport:true, choices};
      }
      const collection = curated.get(id);
      const globalGenre = across.get(id);
      const discovery = !!collection || !!globalGenre || globalDiscovery || (id === allKey && frame.discoveryOrder);
      const page = id === nowKey ? {items:await mosaic(selected), mosaic:true} :
        await feed.liveChannels({region:globalGenre || collection ? undefined : region, genre:globalGenre?.id || genre, collection:collection?.id,
          order:discovery ? "discovery" : undefined, quality:id === uhdKey ? "uhd" : undefined, cursor, includeShopping});
      page.discovery = discovery;
      page.acrossRegions = !!collection || !!globalGenre || country === all;
      if (tuned && frame.tunedId && !page.mosaic && !globalGenre && !collection) {
        if (id === uhdKey) page.items = page.items.map(ch => ch.id === tuned.id ? tuned : ch);
        else if (!cursor) page.items = [tuned, ...page.items.filter(ch => ch.id !== tuned.id)];
      }
      // Regional rows use the leading copy as their identity. Discovery can
      // still offer another visible, healthy copy when the first is hidden.
      const candidates = discovery ? page.items : page.items.filter(ch => visible(ch.streams[0]));
      page.items = await tuneChannels(feed, candidates, store, discovery ? item => available(item, visible) : visible, selected, id === uhdKey, discovery);
      return page;
    }
    return {groups, read};
  }

  function renderPage({view, page, channels, host, pane, grid, el, button, art, start, details, push, exitLeft, feed, favoriteMark, clean}) {
    const lineup = channels.map(ch => ch.tune);
    function programme(row, info) {
      if (info.event) {
        const e = info.event;
        row.now.textContent = [info.title, e.competition, e.clock].filter(Boolean).join(" · ");
        row.bar.hidden = true;
        row.main.classList.add("is-live-sport");
        return;
      }
      const at = Date.now(), next = info.next;
      if (info.slotStart) {
        row.now.textContent = (info.slotStart > at ? "Starts " : "Scheduled start ") + TVFormat.time(info.slotStart);
        row.bar.hidden = true;
        return;
      }
      const now = next && next.start <= at ? next : info.now;
      const playing = now && now.start <= at && at < now.end;
      // No listing: the row is just the channel, without a "No guide" line under every name.
      row.main.classList.toggle("is-empty", !playing);
      row.main.classList.toggle("no-meta", !playing);
      row.now.textContent = playing ? now.title : "";
      row.until.textContent = playing && page.mosaic ? "Until " + TVFormat.time(now.end) : "";
      row.next.textContent = next && next.start > at ? "Next " + TVFormat.time(next.start) + "  " + next.title : "";
      row.main.classList.toggle("has-next", !!row.next.textContent);
      row.bar.hidden = !playing;
      if (playing) row.bar.firstChild.style.transform = "scaleX(" + ((at-now.start)/(now.end-now.start)).toFixed(3) + ")";
    }
    const cols = page.mosaic ? (pane.closest(".lib-has-preview") ? 2 : 4) : 1;
    const result = grid(host, channels, {cols, scroller:pane, className:page.mosaic ? "lib-grid dir-mosaic" : "lib-grid lib-guide-list",
      empty:page.liveSport ? "No live broadcasts right now. Choose Sports across regions for all channels." : page.mosaic ? "No channels on now." : "No channels in this selection.", exitLeft,
      focusTarget:entry => entry.firstElementChild,
      focusKey:view.frame.focus?.replace(/^options\//, "browse/"), keyOf:ch => "browse/live:" + (page.discovery ? ch.tune : ch.streams[0]).id,
      make(ch, index) {
        const item = page.discovery ? ch.tune : ch.streams[0], wrap = el("div","dir-entry");
        const main = button("", "browse/live:" + item.id, () => start(lineup[index], {channels:lineup, preview:!!page.mosaic, matchEvent:ch.event}), "lib-card lib-card-wide dir-channel");
        main.tvItem = lineup[index];
        if (ch.event) main.tvPlay = () => main.click();
        main.tvGuideItem = ch.guideItem || item;
        main.tvDetails = () => details(lineup[index], null, lineup);
        const logo = art({...item, image:ch.image || item.image}, ch.title, 185);
        const mark = page.discovery && favoriteMark(item);
        if (mark) logo.appendChild(mark);
        const bar = el("span","lib-airing");
        bar.appendChild(el("span")); logo.appendChild(bar);
        const row = {main, now:el("span","lib-card-meta lib-card-now"), next:el("span","lib-card-meta lib-card-next"),
          until:el("span","dir-until"), bar};
        const title = el("strong","lib-card-title");
        if (ch.event) title.appendChild(el("small","ui-badge is-live","LIVE"));
        title.appendChild(el("span","dir-name",ch.event?.title || ch.title));
        if (!ch.event && ch.kind === "event") title.appendChild(el("small","dir-picture","Event only"));
        const facts = page.mosaic && el("span","dir-facts");
        const shown = page.discovery ? ch.tune : ch.best;
        if (page.acrossRegions && regionLabel(ch.country)) title.appendChild(el("small", "dir-picture", ch.country));
        const service = page.discovery && serviceLabel(item);
        if (service) title.appendChild(el("small", "dir-picture", service));
        const top = shown && (page.discovery ? searchPicture(shown) : picture(shown));
        if (top) {
          const prefix = page.discovery || top === picture(ch.tune) ? "" : "Up to ";
          const label = prefix + top + (measuredPicture(shown) ? "" : " listed");
          const badge = el("small", "dir-picture", label);
          badge.setAttribute("aria-label", (page.discovery ? "Picture quality: " : "Best available quality: ") + label);
          if (page.mosaic) facts.appendChild(badge);
          else title.appendChild(badge);
        }
        main.append(el("span","lib-card-number",item.channelNumber || ""), logo, title, row.now, row.until, row.next);
        if (page.mosaic) {
          if (ch.streamCount > 1) facts.appendChild(el("small","dir-source-count",ch.streamCount + " sources"));
          main.append(facts, bar);
        }
        programme(row, ch);
        main.tvRefreshProgramme = value => {
          if (value) { ch.now = value.now; ch.next = value.next; }
          programme(row, ch);
        };
        // Hold OK: a channel's options. One copy goes straight to its Details; several list
        // the copies too. No second button inside the card (V14, V15).
        const options = () => ch.streamCount > 1 ? push({type:"choices", title:ch.title, channel:ch, lineup, index, discovery:page.discovery}) : main.tvDetails();
        main.tvHold = options;
        main.addEventListener("contextmenu", e => { e.preventDefault(); options(); });
        main.addEventListener("keydown", e => {
          if (e.key === "ContextMenu" || e.key === "Options" || e.key === "Menu") { e.preventDefault(); if (!e.repeat) options(); }
        });
        wrap.append(main);
        if ((ch.event || ch.streamCount > 1) && !page.mosaic) {
          const action = ch.event ? () => push({type:"sportEvent", event:ch.event}) : options;
          const label = ch.event ? "Channels" : ch.streamCount + " sources";
          const sourceButton = button(label, "options/live:" + item.id, action, "lib-chip dir-sources");
          sourceButton.setAttribute("aria-label", (ch.event?.title || ch.title) + " · " + label);
          wrap.appendChild(sourceButton);
          wrap.tvNavigate = (dir, active) => {
            if (dir[0] > 0 && active === main) return sourceButton;
            if (dir[0] < 0 && active === sourceButton) return main;
            return null;
          };
        }
        return wrap;
      }});
    // The guide page already carries its initial schedule. Refresh just the rendered
    // window, and stop this page's timer when browse replaces it or the viewer leaves.
    if (channels.length && !page.liveSport) {
      let stopped = false, timer;
      async function refresh() {
        const player = document.getElementById("player-root");
        if (!document.hidden && (!player || player.hidden || player.hasAttribute("data-preview"))) {
          const nodes = Array.from(host.querySelectorAll(".dir-channel"));
          let found;
          try { found = await feed.nowNext(nodes.map(node => node.tvGuideItem)); } catch (_) { /* Use unexpired directory programmes. */ }
          if (stopped || !view.current()) return;
          for (const node of nodes) {
            if (node.isConnected) node.tvRefreshProgramme(found?.get(node.tvGuideItem.catalogId));
          }
        }
        if (!stopped && view.current()) timer = setTimeout(refresh, 60000);
      }
      clean(() => { stopped = true; clearTimeout(timer); });
      if (page.mosaic) refresh();
      else timer = setTimeout(refresh, 60000);
    }
    return result;
  }

  function copyLabel(copy, number, preferredId, discovery) {
    const quality = discovery ? searchPicture(copy) : picture(copy);
    return TVFormat.meta("Source " + number, quality && quality + (copy.resolution ? "" : " (listed)"),
      copy.failedCheck ? "Failed last check" : copy.id === preferredId ? "Default" : "");
  }

  function options({view, panel, el, button, message, restore, feed, store, visible, start, details, back, fallback}) {
    const {channel, lineup, index, discovery} = view.frame, item = discovery ? lineup[index] : channel.streams[0];
    if (!visible(item)) return back();
    const list = el("div","lib-choice-list");
    panel.appendChild(list);
    const detail = button("Channel details", "channel-details", () => details(lineup[index], null, lineup), "lib-choice");
    list.appendChild(detail);
    if (channel.streamCount <= 1) { restore(view, detail, true); return; }
    list.appendChild(el("h2","","Sources"));
    list.appendChild(el("p","dir-choice-help","Choosing a source also sets your preferred quality for other channels."));
    const host = el("div","lib-choice-list");
    list.appendChild(host);
    async function load() {
      message(host,"Loading sources…");
      try {
        const copies = channel.streamCount > channel.streams.length ? await feed.copiesForMedia(item) : channel.streams;
        if (!view.current()) return;
        host.textContent = "";
        for (const [position, copy] of copies.entries()) {
          if (!(discovery ? available(copy, visible) : visible(copy))) continue;
          const label = copyLabel(copy, position + 1, lineup[index].id, discovery);
          host.appendChild(button(label, "copy/" + copy.id, () => {
            store.rememberLiveSource(channel.id, copy.id, discovery ? searchPicture(copy) : picture(copy));
            const tuned = lineup.slice();
            tuned[index] = copy;
            start(copy, {channels:tuned, fromSource:true});
          }, "lib-choice"));
        }
        if (!host.children.length) message(host, "No sources available.");
        restore(view, Array.from(host.children).find(node => node.dataset.libKey === "copy/" + lineup[index].id) || host.querySelector("button") || detail, true);
      } catch (error) {
        if (!view.current()) return;
        if (error.status === 503) return fallback();
        message(host, "Couldn’t load this channel’s sources.", load);
        restore(view, detail, true);
      }
    }
    load();
  }
  window.TVLiveDirectory = {available, competitions, competitionName, liveSportKey, collectionKey, matchChannels, liveSport, open, renderPage, options, savedChannels, channelsFor, tuneChannels, topics, searchTopic, searchPicture, measuredPicture, serviceLabel, regionLabel, beinEdition, leagueChannels, discoveryCopies, discoveryPreview, discoveryGenres, discoveryKey, acrossTitle};
})();
