/* Device-local connections and playback state. Each provider account owns a library. */
(function () {
  "use strict";
  const registryKey = "openiptv.tv.sources.v1";
  const prefix = "openiptv.tv.library.v1/";
  const resumeKey = "openiptv.tv.resume.v2", legacyResumeKey = "openiptv.tv.resume.v1";

  // Checkpoints use seconds. The catalog applies the same rule in milliseconds.
  function finished(progress, segments) {
    if (progress.completed) return true;
    const {position, duration} = progress;
    if (!(duration > 0 && position > 0)) return false;
    if (position / duration >= 0.92) return true;
    // A short clip can start inside the two-minute tail.
    if (position > 120 && duration - position <= 120) return true;
    return Array.isArray(segments) && segments.some(part => (part?.type === "credits" || part?.type === "outro") &&
      part.start >= 0 && part.end > part.start && part.end <= duration && position >= part.start);
  }

  // sourceId is the opaque device source ID, or the account's viewer scope/provider ID.
  function resume(storage, sourceId) {
    function records(storageKey) {
      const raw = storage.getItem(storageKey);
      if (!raw || raw.length > 48000) return [];
      try {
        const rows = JSON.parse(raw);
        return Array.isArray(rows) ? rows.filter(row => row && typeof row.scope === "string").slice(-16) : [];
      } catch (_) { return []; }
    }
    function key(value, limit) {
      return typeof value === "string" && value.length <= limit && !/(?:\/\/|[?@=&%\\\x00-\x1f])/.test(value) ? value : undefined;
    }
    function category(value) {
      if (typeof value !== "string") return;
      if (["@saved", "@discover", "@all"].includes(value)) return {kind: value.slice(1)};
      if (value.startsWith("directory/") && key(value, 192)) return {kind:"directory", id:value.slice(10)};
      if (value.startsWith("@genre:")) {
        const id = key(value.slice(7), 185);
        if (id) return {kind: "genre", id};
      } else if (key(value, 192) !== undefined) return {kind: "provider", id: value};
    }
    function categoryKey(saved) {
      if (saved?.kind === "provider") return key(saved.id, 192);
      if (saved?.kind === "directory" && key(saved.id, 182)) return "directory/" + saved.id;
      if (saved?.kind === "genre" && key(saved.id, 185)) return "@genre:" + saved.id;
      if (["saved", "discover", "all"].includes(saved?.kind)) return "@" + saved.kind;
    }
    function anchor(value) {
      if (value === "category/@guide") return value;
      if (typeof value === "string" && value.startsWith("category/@")) {
        const id = categoryKey(category(value.slice(9)));
        return id && "category/" + id;
      }
      return key(value, 512);
    }
    function clean(frame, playing, legacy = false) {
      const types = ["home", "live", "movie", "series", "search", "sports", "continue", "favorites"];
      if (!frame || !types.includes(frame.type)) return null;
      const sorts = frame.type === "live" ? ["provider", "title"] : ["provider", "title", "year", "rating"];
      const sort = sorts.includes(frame.sort) ? frame.sort : undefined;
      const place = {type: frame.type, category: legacy ? key(frame.category, 192) : categoryKey(category(frame.category)),
        focus: frame.type === "search" ? undefined : legacy ? key(frame.focus, 512) : anchor(frame.focus), sort};
      if (!legacy && frame.type !== "search") {
        if (["newest", "rating", "name_asc"].includes(frame.serverSort)) place.serverSort = frame.serverSort;
        if (key(frame.country, 32)) place.country = frame.country;
        if (key(frame.workFocus, 512)) place.workFocus = frame.workFocus;
        for (const [field, max] of [["catalogPages", 128], ["focusIndex", 1000000], ["scrollTop", 10000000]]) {
          if (Number.isFinite(frame[field]) && frame[field] >= 0) place[field] = Math.min(max, Math.floor(frame[field]));
        }
        const offset = n => Number.isFinite(n) && n >= 0 && n <= 10000000;
        let kept = 0;
        for (const [name, pos] of Object.entries(frame.scrolls || {})) {
          if (kept >= 24) break;
          if (!/^(categories|browse-grid|home-rails|rail\/[a-zA-Z0-9_.:-]{1,160})$/.test(name)) continue;
          const saved = offset(pos?.offset) ? (pos.offset > 0 ? {offset: pos.offset} : null) :
            Array.isArray(pos) && pos.length === 2 && pos.every(offset) && (pos[0] > 0 || pos[1] > 0) ? pos : null;
          if (saved) { (place.scrolls ||= {})[name] = saved; kept++; }
        }
      }
      const id = playing && key(playing.id, 256);
      const media = id && !id.includes("/") && ["live", "movie", "episode"].includes(playing.kind) ?
        {id, kind: playing.kind, category: key(playing.category, 192), resumeLive: playing.kind === "live" && playing.resumeLive === true} : null;
      return {scope: sourceId, frame: place, playing: media};
    }
    function remove(storageKey, rows) {
      if (rows.some(row => row.scope === sourceId)) {
        storage.setItem(storageKey, JSON.stringify(rows.filter(row => row.scope !== sourceId)));
      }
    }
    return {
      save(frame, playing) {
        try {
          const record = clean(frame, playing);
          if (!record) return;
          record.frame.category = category(record.frame.category);
          const rows = records(resumeKey).filter(row => row.scope !== sourceId).slice(-15);
          rows.push(record);
          while (JSON.stringify(rows).length > 48000) rows.shift();
          storage.setItem(resumeKey, JSON.stringify(rows));
          remove(legacyResumeKey, records(legacyResumeKey));
        } catch (_) { /* Storage can be denied or full during suspend. */ }
      },
      take() {
        try {
          const rows = records(resumeKey), legacy = records(legacyResumeKey);
          const found = rows.find(r => r.scope === sourceId);
          const old = legacy.find(r => r.scope === sourceId);
          remove(legacyResumeKey, legacy);
          remove(resumeKey, rows);
          if (found?.frame) return clean({...found.frame, category: categoryKey(found.frame.category)}, found.playing);
          return old ? clean(old.frame, old.playing, true) : null;
        } catch (_) { return null; }
      }
    };
  }

  function read(storage, key) {
    try { return JSON.parse(storage.getItem(key)); }
    catch (_) { return null; }
  }

  function sameAccount(a, b) {
    if (a.type === "playlist" || b.type === "playlist") return a.type === b.type && a.url === b.url;
    return a.baseUrl === b.baseUrl && a.username === b.username;
  }

  function sources(storage) {
    let data = read(storage, registryKey);
    if (!data || !Array.isArray(data.entries)) {
      data = {active: null, entries: []};
    }
    function write(next) {
      storage.setItem(registryKey, JSON.stringify(next));
      data = next;
    }
    function select(id) {
      if (!data.entries.some(row => row.id === id)) return;
      write({active: id, entries: data.entries});
    }
    function save(config) {
      const existing = data.entries.find(row => sameAccount(row.config, config));
      const id = existing ? existing.id : Array.from(crypto.getRandomValues(new Uint32Array(3)), n => n.toString(36)).join("-");
      const entry = {id, config};
      const entries = existing ? data.entries.map(row => row.id === id ? entry : row) : data.entries.concat(entry);
      write({active: id, entries});
      return entry;
    }
    function remove(id) {
      const entries = data.entries.filter(row => row.id !== id);
      const active = id === data.active ? (entries[0] && entries[0].id) || null : data.active;
      write({active, entries});
      resume(storage, id).take();
      const head = prefix + id + "/";
      for (let i = storage.length - 1; i >= 0; i--) {
        const key = storage.key(i);
        if (key && key.startsWith(head)) storage.removeItem(key);
      }
    }
    return {all: () => data.entries.slice(), active: () => data.entries.find(row => row.id === data.active),
      select, save, remove};
  }

  function directoryPreferences(storage, head) {
    const key = head + "directory-country";
    let country = read(storage, key);
    const shoppingKey = head + "show-shopping";
    let showShopping = read(storage, shoppingKey) === true;
    const pictureKey = head + "live-picture";
    const saved = read(storage, pictureKey);
    const qualities = ["4K", "8K", "Full HD", "HD", "SD"];
    let quality = qualities.includes(saved?.quality) ? saved.quality : "";
    const sources = new Map((Array.isArray(saved?.sources) ? saved.sources.slice(-128) : [])
      .filter(row => Array.isArray(row) && row.length === 2 && row.every(id => typeof id === "string" && id.length <= 500)));
    function savePicture() {
      try { storage.setItem(pictureKey, JSON.stringify({quality, sources:Array.from(sources)})); }
      catch (_) { /* Keep this session's choices when storage is full. */ }
    }
    return {
      showShopping: () => showShopping,
      setShowShopping(value) {
        showShopping = value === true;
        try { storage.setItem(shoppingKey, JSON.stringify(showShopping)); } catch (_) { /* Session preference still applies. */ }
      },
      liveQuality: () => quality,
      liveSource: channel => sources.get(channel),
      setLiveQuality(value) {
        quality = qualities.includes(value) ? value : "";
        sources.clear();
        savePicture();
      },
      rememberLiveSource(channel, id, tier) {
        if (!channel || !id) return;
        if (qualities.includes(tier)) quality = tier;
        sources.delete(channel);
        sources.set(channel, id);
        if (sources.size > 128) sources.delete(sources.keys().next().value);
        savePicture();
      },
      lastCountry: () => typeof country === "string" ? country : "",
      setCountry(id) {
        if (typeof id === "string" && id.length <= 64) {
          country = id;
          try { storage.setItem(key, JSON.stringify(id)); } catch (_) { /* Use this session's selection. */ }
        }
      }
    };
  }

  function library(storage, sourceId, onWriteError, keepProgressRemovals = false, deviceWorkKey) {
    const head = prefix + sourceId + "/";
    const seriesKey = head + "series-names";
    const savedNames = read(storage, seriesKey);
    const names = new Map((Array.isArray(savedNames) ? savedNames : []).slice(-160)
      .filter(row => row && typeof row.id === "string" && typeof row.source === "string" && typeof row.title === "string")
      .map(row => [row.id, row]));
    function seriesName(id, source) {
      const row = names.get(id);
      return row?.source === source ? row.title : "";
    }
    // Whether this listing's episodes were already asked for a name, answered or not (R5):
    // "no agreed name" is remembered too, so a grid of Arabic series reads each one once.
    function seriesNameKnown(id, source) {
      return names.get(id)?.source === source;
    }
    function rememberSeriesName(id, source, title) {
      if (!id || !source || source.length > 512 || title.length > 256) return;
      const old = names.get(id);
      if (old?.source === source && old.title === title) return;
      names.delete(id);
      names.set(id, {id, source, title});
      if (names.size > 160) names.delete(names.keys().next().value);
      try { storage.setItem(seriesKey, JSON.stringify(Array.from(names.values()))); } catch (_) {}
    }
    const liveKey = head + "channel-controls";
    const saved = read(storage, liveKey) || {};
    let lastLiveAt = Number(saved.lastLiveAt) || 0;
    let recent = (Array.isArray(saved.recent) ? saved.recent : []).filter(i => i && i.kind === "live" && typeof i.id === "string").slice(0, 10);
    let numbers = (Array.isArray(saved.numbers) ? saved.numbers : []).filter(pair => Array.isArray(pair) &&
      typeof pair[0] === "string" && Number.isInteger(pair[1]) && pair[1] >= 1 && pair[1] <= 99).slice(0, 99);
    function saveChannels() {
      try { storage.setItem(liveKey, JSON.stringify({recent, numbers, lastLiveAt})); } catch (_) { onWriteError(); }
    }
    function rememberChannel(item) {
      if (item.kind !== "live") return;
      // Re-resolve a recent channel on selection. Never persist its playback URL.
      const safe = value => typeof value === "string" && !/[:][/][/]|[?@&=]/.test(value) ? value.slice(0, 256) : "";
      if (!safe(item.id) || item.id.length > 256) return;
      lastLiveAt = Date.now();
      const ref = {kind: "live", id: item.id, title: typeof item.title === "string" && !item.title.includes("://") ? item.title.slice(0, 256) : "Channel", categoryId: safe(item.categoryId),
        catchupDays: Number(item.catchupDays) || 0, channelNumber: String(item.channelNumber || "").replace(/\D/g, "").slice(0, 12)};
      if (item.shopping) ref.shopping = true;
      recent = [ref, ...recent.filter(i => i.id !== item.id)].slice(0, 10);
      saveChannels();
    }
    function numberedChannels() {
      // Use the signed-in store's merged favorites when this store is wrapped.
      const favorites = this.favorites().filter(i => i.kind === "live");
      const byId = new Map(favorites.map(item => [item.id, item]));
      const slots = new Map();
      for (const [id, number] of numbers) {
        if (byId.has(id)) { slots.set(number, byId.get(id)); byId.delete(id); }
      }
      let number = 1;
      for (const item of byId.values()) {
        while (slots.has(number)) number++;
        if (number > 99) break;
        slots.set(number++, item);
      }
      return Array.from(slots, ([number, item]) => ({number, item})).sort((a,b) => a.number - b.number);
    }
    function setChannelNumber(item, number) {
      if (!Number.isInteger(number) || number < 1 || number > 99 || !this.favorites().some(i => i.kind === "live" && i.id === item.id)) return false;
      numbers = numbers.filter(([id, slot]) => id !== item.id && slot !== number).slice(-98);
      numbers.push([item.id, number]);
      saveChannels();
      return true;
    }
    function moveChannel(item, step) {
      const slots = this.numberedChannels(), index = slots.findIndex(slot => slot.item.id === item.id);
      if (index < 0 || ![-1, 1].includes(step) || !slots[index + step]) return false;
      // Pin both sides of the swap, including numbers previously assigned implicitly.
      const a = slots[index], b = slots[index + step];
      numbers = numbers.filter(([id, n]) => id !== a.item.id && id !== b.item.id && n !== a.number && n !== b.number);
      numbers.push([a.item.id, b.number], [b.item.id, a.number]);
      saveChannels();
      return true;
    }

    const reminderKey = head + "guide-reminders";
    function reminder(item, program) {
      if (item?.kind !== "live" || typeof item.id !== "string" || !item.id || item.id.length > 256 ||
          /[?@&=]|:\/\//.test(item.id) || !Number.isFinite(program?.start) || !(program.end > program.start) ||
          !Number.isFinite(program.end)) return null;
      const safeText = value => typeof value === "string" && !value.includes("://") ? value.slice(0, 180) : "";
      return {id:item.id, categoryId:safeText(item.categoryId), channel:safeText(item.title), title:safeText(program.title),
        start:program.start, end:program.end};
    }
    const stored = read(storage, reminderKey);
    let reminders = (Array.isArray(stored) ? stored : []).slice(0, 100).map(row => row &&
      reminder({kind:"live", id:row.id, categoryId:row.categoryId, title:row.channel}, row)).filter(Boolean);
    function setReminder(item, program, enabled) {
      const row = reminder(item, program);
      if (!row) return false;
      const next = reminders.filter(r => r.end > Date.now() && !(r.id === row.id && r.start === row.start));
      if (enabled) {
        if (next.length >= 100 || row.start <= Date.now()) return false;
        next.push(row);
      }
      reminders = next.sort((a,b) => a.start - b.start);
      try { storage.setItem(reminderKey, JSON.stringify(reminders)); } catch (_) { onWriteError(); }
      return true;
    }
    const records = new Map();
    const keyOf = item => JSON.stringify([item.kind, item.id]);
    // Device-only accounts use the same explicit title and year as Search.
    // Index touched titles only. Playback keeps writing one source record,
    // including a clear so the previous copy cannot resurrect a checkpoint.
    const latest = new Map(), savedCopies = new Map();
    const workOf = item => deviceWorkKey && !keepProgressRemovals ? deviceWorkKey(item) : "";
    function indexRecord(key, row) {
      const work = workOf(row.item);
      if (!work) return;
      if (row.item.kind === "movie" && (row.progress || row.progressRemoved)) {
        const previous = latest.get(work);
        if (!previous || previous.playedAt <= row.playedAt) latest.set(work, row);
      }
      if (row.favoriteAt) {
        if (!savedCopies.has(work)) savedCopies.set(work, new Set());
        savedCopies.get(work).add(key);
      } else if (savedCopies.get(work)?.delete(key) && !savedCopies.get(work).size) savedCopies.delete(work);
    }
    for (let i = 0; i < storage.length; i++) {
      const key = storage.key(i);
      if (!key || !key.startsWith(head)) continue;
      const row = read(storage, key);
      if (row && row.item && key === head + keyOf(row.item)) {
        if (row.progress && typeof row.progress === "object") row.progress.completed = finished(row.progress, row.item.segments);
        else row.progress = null;
        records.set(keyOf(row.item), row);
        indexRecord(keyOf(row.item), row);
      }
    }
    function update(item, fields) {
      const key = keyOf(item);
      const previous = records.get(key);
      const oldWork = previous && workOf(previous.item);
      const replaced = oldWork && workOf(item) && workOf(item) !== oldWork;
      if (replaced) {
        if (latest.get(oldWork) === previous) latest.delete(oldWork);
        savedCopies.get(oldWork)?.delete(key);
      }
      const row = Object.assign({}, replaced ? null : previous, fields, {item});
      indexRecord(key, row);
      // Store only touched titles. A ten-second checkpoint rewrites one row.
      if (row.favoriteAt || row.progress || row.hiddenAt || row.progressRemoved) records.set(key, row);
      else records.delete(key);
      try {
        if (records.has(key)) storage.setItem(head + key, JSON.stringify(row));
        else storage.removeItem(head + key);
      } catch (_) { onWriteError(); }
    }
    function latestRow(item) {
      const own = records.get(keyOf(item));
      if (!latest.size || item.kind !== "movie") return own;
      const work = workOf(item);
      return work ? latest.get(work) : own;
    }
    function progress(item) {
      const row = latestRow(item);
      if (!row?.progress) return null;
      return deviceWorkKey && item.kind === "movie" ? {...row.progress,playedAt:row.playedAt,sourceId:row.item.id} : row.progress;
    }
    function checkpoint(item) {
      const row = latestRow(item);
      if (!row || (!row.progress && !row.progressRemoved)) return null;
      return Object.assign({playedAt: row.playedAt, removed: !!row.progressRemoved}, row.progress);
    }
    function setProgress(item, p, nextEpisode) {
      const duration = Number.isFinite(p.duration) ? Math.max(0, p.duration) : 0;
      const position = Number.isFinite(p.position) ? Math.min(duration || Infinity, Math.max(0, p.position)) : 0;
      const completed = finished({position, duration, completed:p.completed}, item.segments);
      // Retain the known provider successor for first paint and offline playback.
      const next = item.kind === "episode" && nextEpisode?.kind === "episode" && nextEpisode.seriesId === item.seriesId && nextEpisode.id !== item.id
        ? nextEpisode : records.get(keyOf(item))?.nextEpisode;
      if (item.localContinuationAt) {
        item = {...item};
        delete item.localContinuationAt;
        delete item.continuationType;
      }
      const work = item.kind === "movie" && workOf(item);
      const playedAt = Math.max(Date.now(), (latest.get(work)?.playedAt || 0) + 1);
      update(item, {progress: position || completed ? {position, duration, completed} : null, nextEpisode:next,
        progressRemoved: (keepProgressRemovals || !!work) && !position && !completed, playedAt});
    }
    function continuing() {
      const rows = Array.from(records.values()).filter(row => row.progress || row.progressRemoved)
        .sort((a, b) => b.playedAt - a.playedAt);
      const result = [], series = new Set();
      for (const row of rows) {
        const item = row.item;
        if (item.kind === "movie" && latest.size && latestRow(item) !== row) continue;
        if (item.kind === "episode" && item.seriesId) {
          if (series.has(item.seriesId)) continue;
          series.add(item.seriesId);
        }
        if (!row.progress || row.progressRemoved) continue;
        if (!row.progress.completed) {
          if (row.progress.position > 0) result.push(item);
          continue;
        }
        // Follow the actual queue across season boundaries, including already watched episodes.
        const visited = new Set([item.id]);
        let next = row.nextEpisode;
        while (next && !visited.has(next.id)) {
          visited.add(next.id);
          const saved = records.get(keyOf(next));
          if (saved?.progressRemoved) break;
          if (!saved?.progress?.completed) {
            result.push({...next, continuationType:saved?.progress?.position ? "CONTINUE" : "NEXT",
              localContinuationAt:row.playedAt});
            break;
          }
          next = saved.nextEpisode;
        }
      }
      return result;
    }

    // A card can stand for several copies of one work (signed-out Search groups them). It is
    // saved when any copy is, so the toggle removes every saved copy, else saves the shown one
    // (review R4). Without copies this is the plain per-title toggle.
    function savedCopy(item) {
      const key = savedCopies.size && savedCopies.get(workOf(item))?.values().next().value;
      return key ? records.get(key)?.item : null;
    }
    function toggleFavorite(item, copies) {
      const seen = new Set(), saved = [];
      const others = Array.from(savedCopies.get(workOf(item)) || [], key => records.get(key)?.item).filter(Boolean);
      for (const copy of [item].concat(Array.isArray(copies) ? copies : [], others)) {
        const key = keyOf(copy), row = records.get(key);
        if (seen.has(key)) continue;
        seen.add(key);
        if (row && row.favoriteAt) saved.push(copy);
      }
      if (!saved.length) update(item, {favoriteAt: Date.now()});
      else for (const copy of saved) update(copy, {favoriteAt: 0});
    }
    function savedAt(item) {
      const row = records.get(keyOf(item));
      return row && row.favoriteAt || 0;
    }
    // Every episode this TV played, finished ones too: where the viewer is in each show.
    function episodeHistory() {
      const rows = [];
      for (const row of records.values()) {
        const item = row.item, p = row.progress;
        if (item.kind !== "episode" || !item.seriesId || !p || !(p.position > 0 || p.completed)) continue;
        rows.push({seriesId: String(item.seriesId), season: item.season, number: item.number, playedAt: row.playedAt || 0});
      }
      return rows;
    }
    function ordered(predicate, time) {
      return Array.from(records.values()).filter(predicate).sort((a, b) => b[time] - a[time]).map(row => row.item);
    }
    // Home by time of day (daypart.js): what kind of thing this viewer starts, by daypart.
    // Counts only, never titles or channels; kept with this library and removed with it.
    // Turning the arrangement off stops counting and forgets the counts.
    const habitKey = head + "dayparts", arrangeKey = head + "arrange-home";
    let habits = read(storage, habitKey), tally = null;
    const arrangeHome = () => read(storage, arrangeKey) !== false;
    function countStart(item, at) {
      const daypart = typeof window !== "undefined" && window.TVDaypart;
      if (!daypart || !arrangeHome()) return;
      tally = tally || daypart.counter();
      const next = tally(habits, item, at || new Date());
      if (!next) return;
      habits = next;
      try { storage.setItem(habitKey, JSON.stringify(habits)); } catch (_) { /* Habits are optional. */ }
    }
    function setArrangeHome(on) {
      try {
        storage.setItem(arrangeKey, JSON.stringify(!!on));
        if (!on) { habits = null; storage.removeItem(habitKey); }
      } catch (_) { onWriteError(); }
    }
    function isHidden(item) {
      const row = item.kind === "live" && records.get(keyOf(item));
      return !!(row && row.hiddenAt);
    }
    function hideChannel(item, hidden) {
      if (item.kind === "live") update(item, {hiddenAt: hidden ? Date.now() : 0});
    }
    // Recent searches on this TV (signed-out viewers; an account keeps its own): the
    // text only, newest first, at most six. Forget provider removes them with the rest.
    const searchKey = head + "search-history";
    const searchText = value => typeof value === "string" ? value.trim().replace(/\s+/g, " ").slice(0, 180) : "";
    let searches = (Array.isArray(read(storage, searchKey)) ? read(storage, searchKey) : []).map(searchText).filter(Boolean).slice(0, 6);
    function rememberSearch(query) {
      const text = searchText(query);
      if (!text) return false;
      searches = [text, ...searches.filter(old => old.toLowerCase() !== text.toLowerCase())].slice(0, 6);
      try { storage.setItem(searchKey, JSON.stringify(searches)); return true; } catch (_) { onWriteError(); return false; }
    }
    function clearSearchHistory() {
      searches = [];
      try { storage.removeItem(searchKey); } catch (_) { /* Nothing kept to clear. */ }
    }
    return {...directoryPreferences(storage, head), seriesName, seriesNameKnown, rememberSeriesName,
      seriesAliases:() => Array.from(names.values()).filter(row => row.title), progress, checkpoint, setProgress, rememberChannel, numberedChannels, setChannelNumber, moveChannel, setReminder,
      recentSearches: () => searches.slice(), rememberSearch, clearSearchHistory,
      reminders: () => reminders.filter(r => r.end > Date.now()),
      lastLiveWatch: () => lastLiveAt,
      countStart, daypartHabits: () => habits, arrangeHome, setArrangeHome,
      recentChannels: () => recent.filter(i => !isHidden(i)).map(i => ({...i, recentRef:true})),
      setFavorite: (item, saved) => update(item, {favoriteAt: saved ? Date.now() : 0}), toggleFavorite, savedAt, savedCopy, episodeHistory, isHidden, hideChannel,
      hidden: () => ordered(row => row.hiddenAt, "hiddenAt"),
      favorites: () => ordered(row => row.favoriteAt && !row.hiddenAt, "favoriteAt"),
      continuing};
  }

  const api = {sources, library, resume, finished};
  if (typeof module !== "undefined" && module.exports) module.exports = api;
  if (typeof window !== "undefined") window.TVState = api;
}());
