/* Signed-in sports listings and match centre, using the selected catalog's channel links. */
(function () {
  "use strict";
  const list = value => Array.isArray(value) ? value : [];
  const label = value => typeof value === "string" ? value.trim() : "";
  const words = value => label(value).toLowerCase().replace(/_/g, " ").replace(/^./, c => c.toUpperCase());
  const dayFormat = new Intl.DateTimeFormat(undefined, {weekday:"short", day:"numeric", month:"short"});
  const clockFormat = new Intl.DateTimeFormat(undefined, {hour:"numeric", minute:"2-digit"});
  // "Today · 8:00 PM", "Tomorrow · …", "Yesterday · …", else "Tue 2 Dec · …", on the TV's clock (format.js).
  function dayOf(time) {
    const start = new Date(); start.setHours(0, 0, 0, 0);
    const days = Math.floor((time - start.getTime()) / 86400000);
    return days === 0 ? "Today" : days === 1 ? "Tomorrow" : days === -1 ? "Yesterday" : dayFormat.format(time);
  }
  const when = time => dayOf(time) + " · " + (window.TVFormat?.time ? window.TVFormat.time(time) : clockFormat.format(time));
  const initials = name => label(name).split(/\s+/).filter(Boolean).slice(0, 2).map(word => Array.from(word)[0]).join("").toUpperCase();
  const liveBadge = el => { const badge = el("span", "ui-badge is-live", "LIVE"); badge.setAttribute("aria-hidden", "true"); return badge; };
  // What a match row says about time: the clock while live, "Full time" after, else when it starts.
  const timing = item => item.status === "LIVE" ? item.clock : item.status === "FINISHED" ? "Full time · " + dayOf(item.time) :
    ["POSTPONED", "CANCELLED", "CANCELED", "ABANDONED"].includes(item.status) ? words(item.status) + " · " + dayOf(item.time) : when(item.time);
  const score = row => Number.isInteger(row.home_score) && Number.isInteger(row.away_score) ? row.home_score + " – " + row.away_score : "";

  const timedOut = err => err?.name === "TimeoutError" || err?.status === 504 || err?.status === 408;

  function eventsFrom(events, fixtures) {
    const rows = new Map();
    function add(row, fixture) {
      if (!row || !label(row.id)) return;
      const fixtureId = label(fixture ? row.id : row.fixture_id);
      const key = fixtureId ? "fixture/" + fixtureId : "event/" + row.id;
      const earlier = rows.get(key);
      const time = Date.parse(fixture ? row.kickoff_at : row.start_at);
      const title = fixture ? [label(row.home_team), label(row.away_team)].filter(Boolean).join(" v ") : label(row.title);
      if (!title || !Number.isFinite(time)) return;
      const channels = new Map();
      for (const link of [...list(row.channels), ...(earlier?.channels || [])]) {
        if (link && label(link.name) && label(link.channel_remote_id) &&
            link.channel_id === "1:live:" + link.channel_remote_id && !channels.has(link.channel_id)) channels.set(link.channel_id, link);
      }
      const state = label(row.status).toUpperCase();
      const terminal = ["FINISHED","CANCELLED","CANCELED","POSTPONED","ABANDONED"];
      const status = terminal.includes(earlier?.status) ? earlier.status :
        ["HALF_TIME","EXTRA_TIME","PENALTIES"].includes(state) ? "LIVE" : state;
      rows.set(key, {key, fixtureId, title, time, status,
        competition: label(row.competition || row.league || row.subtitle || row.sport) || earlier?.competition || "",
        homeTeam:label(row.home_team) || earlier?.homeTeam, awayTeam:label(row.away_team) || earlier?.awayTeam,
        homeScore:Number.isInteger(row.home_score) ? row.home_score : earlier?.homeScore,
        awayScore:Number.isInteger(row.away_score) ? row.away_score : earlier?.awayScore,
        score: score(row) || earlier?.score || "", clock: label(row.match_clock) || earlier?.clock || (state === "HALF_TIME" ? "Half time" : ""),
        importance: Number(row.importance) || 0, channels: Array.from(channels.values())});
    }
    fixtures.forEach(row => add(row, true));
    events.forEach(row => add(row, false));
    return Array.from(rows.values());
  }

  // The catalog's hourly sports-guide worker reads this same dated, public MENA
  // schedule. On a missing fixture link, the widget can check that day on demand.
  function beinListings(html) {
    const listings = [];
    for (const block of html.split(/id=['"]?channels_\d+['"]?>/i).slice(1)) {
      const header = block.split("<ul", 1)[0];
      const slug = /href=['"]https:\/\/beinconnect\.app\/beinsports(4k|[1-9](?:en|fr)?|(?:xtra|max)[1-9])['"]/i.exec(header)?.[1].toLowerCase();
      if (!slug) continue;
      const edition = slug.replace(/^(xtra|max)([1-9])$/, "$2$1");
      for (const [, programme] of block.matchAll(/<li\s+live=['"]1['"]([^]*?)<\/li>/gi)) {
        const title = /<p class=['"]?title['"]?>([^<]+)<\/p>/i.exec(programme)?.[1];
        const times = /class=['"]progress['"]\s+data-start=['"]([\d: -]+)['"]\s+data-end=['"]([\d: -]+)['"]/i.exec(programme);
        if (!title || !times) continue;
        const stamp = value => Date.parse(value.trim().replace(" ", "T") + "+03:00");
        listings.push({edition, title, start:stamp(times[1]), end:stamp(times[2])});
      }
    }
    return listings;
  }
  function fixtureEditions(listings, event, now) {
    const words = name => TVSearch.normalize(name).replace(/\b(fc|cf|de)\b/g, " ").split(/ +/).filter(Boolean).join(" ");
    const home = words(event.homeTeam), away = words(event.awayTeam);
    const editions = new Set();
    if (!home || !away || home === away) return editions;
    for (const row of listings) {
      if (!(row.start <= event.time + 15 * 60000 && event.time < row.end && row.end > now &&
          row.start >= event.time - 90 * 60000)) continue;
      const title = " " + words(row.title) + " ";
      if (title.includes(" " + home + " ") && title.includes(" " + away + " ")) editions.add(row.edition);
    }
    return editions;
  }
  function publicSchedule() {
    const days = new Map();
    return async function read(kickoff) {
      const date = new Date(kickoff + 3 * 3600000).toISOString().slice(0, 10); // Qatar time
      const cached = days.get(date);
      if (cached && cached.until > Date.now()) return cached.read;
      const controller = new AbortController(), timer = setTimeout(() => controller.abort(), 6000);
      const url = "https://www.bein.com/en/epg-ajax-template/?action=epg_fetch&category=sports&cdate=" + date +
        "&language=EN&loadindex=0&mins=00&offset=0&postid=25356&serviceidentity=bein.net";
      const read = fetch(url, {credentials:"omit", referrerPolicy:"no-referrer", signal:controller.signal}).then(async response => {
        if (!response.ok) throw Error("Schedule unavailable");
        const html = await response.text();
        if (html.length > 8 * 1024 * 1024) throw Error("Unexpected schedule");
        return beinListings(html);
      }).catch(error => { days.delete(date); throw error; }).finally(() => clearTimeout(timer));
      if (days.size >= 3) days.delete(days.keys().next().value);
      days.set(date, {read, until:Date.now() + 15 * 60000});
      return read;
    };
  }

  function station(link) {
    if (!link) return "";
    const raw = TVFormat.nameText(link.name.replace(/⚽/g, "O")).replace(/^[^:|]{1,10}:\s*/, "");
    return TVFormat.nameCase(TVFormat.technicalSuffix(raw.replace(/\s*\((?:live[- ]?)?event(?: only)?\)$/i, ""))) || link.name;
  }
  function create({root, feed, directoryIndex, el, button, heading, message, page, push, restore, chooseFrom, watch, bestChannels, bindMatchPlay, broadcasterChannels, channelDetails}) {
    const readSchedule = publicSchedule();
    let timer;
    function stop() { clearTimeout(timer); }
    function refreshLive(view, load) {
      stop();
      timer = setTimeout(() => {
        if (!view.current()) return;
        if (document.hidden || document.querySelector("#player-root:not([hidden])")) refreshLive(view, load);
        else load();
      }, 60000);
    }
    function keepFocus(host, key) {
      if (!key) return;
      const next = Array.from(host.querySelectorAll("[data-lib-key]")).find(node => node.dataset.libKey === key);
      if (next) next.focus({preventScroll:true});
    }
    // A match card (V67): LIVE badge, competition and time over the two teams, each with a crest
    // monogram and its score; an event without teams shows its title.
    function matchRow(item) {
      const live = item.status === "LIVE";
      const row = button("", "sports-" + item.key, () => push({type:"sportEvent", event:item}), "sports-row" + (live ? " is-live" : ""));
      const time = timing(item);
      const meta = el("span", "sports-meta");
      if (live) meta.appendChild(liveBadge(el));
      meta.appendChild(document.createTextNode([item.competition, time].filter(Boolean).join(" · ")));
      row.appendChild(meta);
      if (item.homeTeam && item.awayTeam) {
        const teams = el("span", "sports-teams");
        for (const [name, goals] of [[item.homeTeam, item.homeScore], [item.awayTeam, item.awayScore]]) {
          const line = el("span", "sports-team"), crest = el("span", "sports-crest", initials(name));
          crest.setAttribute("aria-hidden", "true");
          const team = el("strong", "sports-team-name", name);
          team.dir = "auto";
          line.append(crest, team);
          if (Number.isInteger(goals)) line.appendChild(el("span", "sports-goals", String(goals)));
          teams.appendChild(line);
        }
        row.appendChild(teams);
      } else {
        const title = el("strong", "sports-title", item.title);
        title.dir = "auto";
        row.appendChild(title);
        if (item.score) row.appendChild(el("span", "sports-score", item.score));
      }
      const name = station(item.channels[0]);
      if (name && (live || item.time >= Date.now())) {
        const line = el("span", "sports-station", name);
        if (live) {
          line.prepend(el("span", "sports-play", "▶ Play"));
          bindMatchPlay(row, item);
        }
        row.appendChild(line);
      }
      row.setAttribute("aria-label", [item.title, live && "Live", item.score, item.competition, time, live && name && "Play on " + name].filter(Boolean).join(", "));
      return row;
    }

    function schedule(view) {
      heading("Sports");
      const host = el("div"), notice = el("div");
      const retry = () => load(true);
      // The schedule refreshes itself every minute; a manual refresh waits at the end of the page.
      const refresh = button("Refresh schedule", "sports-refresh", retry, "lib-button sports-refresh");
      const filters = el("div", "lib-controls sports-shortcuts"), shortcuts = el("div", "lib-controls sports-shortcuts");
      root.append(filters, shortcuts, notice, host, refresh);
      function filterBar(events) {
        const selected = view.frame.competition || "", choices = TVLiveDirectory.competitions(events);
        const quick = choices.filter(c => c.live || c.linked).slice(0, 3);
        if (selected && !quick.some(c => c.id === selected)) quick.push({id:selected});
        const focus = filters.contains(document.activeElement) && document.activeElement.dataset.libKey;
        filters.replaceChildren();
        for (const {id} of [{id:""}, ...quick]) {
          const node = button(id || "All sports", "sports-filter-" + id, () => {
            view.frame.competition = id;
            draw();
            host.querySelector("button")?.focus();
          }, "lib-chip");
          node.setAttribute("aria-pressed", String(selected === id));
          filters.appendChild(node);
        }
        if (choices.length) {
          filters.appendChild(button("By competition", "sports-competitions", () => {
            chooseFrom("By competition", [{id:"", name:"All sports"}, ...choices], selected, id => {
              view.frame.competition = id;
              view.frame.focus = null;
              view.frame.scrolls = {};
            });
          }, "lib-chip"));
        }
        keepFocus(filters, focus);
      }
      if (feed.liveDirectory) directoryIndex().then(index => {
        if (!view.current()) return;
        for (const collection of index.collections || []) {
          const name = collection.id === "premier-league" ? "PL channels" : collection.id === "la-liga" ? "La Liga channels" : collection.name;
          shortcuts.appendChild(button(name, "sports-collection-" + collection.id,
            () => push({type:"live", category:TVLiveDirectory.collectionKey(collection.id), enterGrid:true}), "lib-chip"));
        }
      }).catch(() => {}); // The schedule can still open while the directory rebuilds.
      let generation = 0;
      const pages = feed.cachedSports?.() || [null, null];
      function draw() {
        const events = eventsFrom(pages[0]?.items || [], pages[1]?.items || []);
        filterBar(events);
        const now = Date.now(), live = [], scores = [], upcoming = [], recent = [];
        for (const event of events) {
          if (view.frame.competition && TVLiveDirectory.competitionName(event) !== view.frame.competition) continue;
          if (event.status === "LIVE") (event.channels.length ? live : scores).push(event);
          else if (event.time >= now && event.status !== "FINISHED") upcoming.push(event);
          else recent.push(event);
        }
        live.sort((a,b) => b.importance - a.importance || a.time - b.time);
        upcoming.sort((a,b) => a.time - b.time);
        recent.sort((a,b) => b.time - a.time);
        const prevCards = Array.from(host.querySelectorAll("[data-lib-key]"));
        const focusedIndex = host.contains(document.activeElement) ? prevCards.indexOf(document.activeElement) : -1;
        const focused = focusedIndex >= 0 && document.activeElement.dataset.libKey;
        host.replaceChildren();
        if (view.frame.competition && !live.length && !scores.length && !upcoming.length && !recent.length) {
          message(host, "No matches in this schedule for " + view.frame.competition + ".");
        }
        for (const [key, title, rows] of [["live","Live now",live], ["scores","Live scores",scores], ["upcoming","Coming up",upcoming], ["recent","Recent matches",recent]]) {
          if (!rows.length) continue;
          const section = el("section", "sports-section"), contents = el("div");
          section.append(el("h2", "", title), contents);
          host.append(section);
          page(contents, rows, view.frame, key, 16, "sports-list", matchRow);
        }
        keepFocus(host, focused);
        if (focused && !host.contains(document.activeElement)) {
          const nextCards = host.querySelectorAll("[data-lib-key]");
          const fallback = nextCards.length ? nextCards[Math.min(focusedIndex, nextCards.length - 1)] : refresh;
          if (window.TVFocus) window.TVFocus.focus(fallback); else fallback.focus({preventScroll: true});
        }
      }
      async function load(force = false) {
        stop();
        const version = ++generation;
        const errors = [];
        if (notice.contains(document.activeElement)) {
          const first = host.querySelector("[data-lib-key]") || refresh;
          if (window.TVFocus) window.TVFocus.focus(first); else first.focus({preventScroll: true});
        }
        message(notice, pages.some(Boolean) ? "Updating sports…" : "Loading sports…");
        async function read(index, request) {
          try {
            const result = await request({refresh:force});
            if (!view.current() || version !== generation) return;
            if (!Array.isArray(result?.items)) throw new Error("Invalid sports list");
            if (pages[index] !== result) {
              pages[index] = result;
              draw();
              restore(view, host.querySelector("button"), false);
            }
          } catch (err) { errors.push(err); }
        }
        await Promise.all([read(0, feed.sportsEvents), read(1, feed.fixtures)]);
        if (!view.current() || version !== generation) return;
        notice.replaceChildren();
        if (errors.length) {
          const text = errors.some(timedOut) ? "The sports schedule request timed out." :
            errors.length === 2 ? "Couldn’t update the sports schedule." : "Part of the sports schedule is unavailable.";
          message(notice, text, retry);
        } else if (!host.childElementCount) {
          message(notice, "There are no events in this schedule yet.");
        }
        restore(view, host.querySelector("button") || notice.querySelector("button") || refresh, true);
        refreshLive(view, load);
      }
      if (pages.some(Boolean)) {
        draw();
        restore(view, host.querySelector("button"), false);
      }
      load();
    }

    const emptyCopy = {
      Timeline: ["No match events yet", "Goals, cards and substitutions appear here as the match is played."],
      Statistics: ["No statistics yet", "Possession, shots and more appear here during the match."],
      Lineups: ["No lineups yet", "Teams usually name their lineups about an hour before kick-off."]
    };
    function details(host, match, selected) {
      const lines = [];
      if (selected === "Timeline") {
        for (const moment of list(match.events)) {
          const team = label(match[moment.team]?.name);
          lines.push([label(moment.time_label), words(moment.type), label(moment.player), label(moment.player_off), team].filter(Boolean).join(" · "));
        }
      } else if (selected === "Statistics") {
        for (const stat of list(match.stats)) {
          if (!Number.isFinite(stat.home) || !Number.isFinite(stat.away)) continue;
          const digits = Math.min(2, Math.max(0, Number(stat.decimals) || 0)), unit = label(stat.unit);
          lines.push(label(stat.label) + " · " + stat.home.toFixed(digits) + unit + " – " + stat.away.toFixed(digits) + unit);
        }
      } else {
        for (const team of [match.home, match.away].filter(Boolean)) {
          for (const [name, players] of [["Starting lineup",list(team.starters)], ["Substitutes",list(team.substitutes)]]) {
            if (!players.length) continue;
            lines.push([team.name, name, name === "Starting lineup" && team.formation].filter(Boolean).join(" · "));
            for (const player of players) lines.push([player.shirt_number, label(player.name), label(player.position)].filter(v => v || v === 0).join(" · "));
          }
        }
      }
      for (const line of lines.filter(Boolean)) {
        const row = el("p", "sports-line", line);
        row.dataset.libKey = "sport-" + selected + "-" + host.childElementCount;
        row.tabIndex = 0;
        host.appendChild(row);
      }
      // Nothing published yet: the shared empty state, not a stray sentence (V66).
      if (!lines.length) {
        const empty = emptyCopy[selected] || emptyCopy.Timeline;
        if (window.TVUI) host.appendChild(window.TVUI.state({icon: "clock", title: empty[0], text: empty[1]}));
        else message(host, empty[0]);
      }
    }

    function event(view) {
      const item = view.frame.event;
      heading(item.title);
      const meta = el("p", "sports-meta");
      const result = el("strong", "sports-result");
      // The score leads in large type; the state (LIVE, the clock, Full time) sits on the line above.
      function paint(scoreText, clock, status) {
        const live = String(status || "").toUpperCase() === "LIVE";
        meta.textContent = "";
        if (live) meta.appendChild(liveBadge(el));
        meta.appendChild(document.createTextNode([item.competition, live ? clock : timing({...item, status: String(status || "").toUpperCase()})]
          .filter(Boolean).join(" · ")));
        result.textContent = scoreText || "";
        result.hidden = !scoreText;
      }
      paint(item.score, item.clock, item.status);
      const channels = el("div", "lib-controls"), notice = el("div"), centre = el("section", "sports-section");
      root.append(meta, result, channels, notice, centre);
      let opening, channelsReady = false;
      function addChannel(name, id, resolve) {
        const prefix = item.status === "LIVE" ? "Watch on " : "Open channel ";
        const open = async detail => {
          if (opening?.node === node) return;
          const request = {node};
          opening = request;
          message(notice, "Opening channel…");
          try {
            const channel = await resolve();
            if (!view.current() || opening !== request) return;
            if (detail && channel) channelDetails(channel);
            else if (channel && watch(channel, item)) notice.replaceChildren();
            else message(notice, "This channel is unavailable for this viewer.");
          } catch (_) {
            if (view.current() && opening === request) message(notice, "Couldn’t open this channel. Select it to try again.");
          } finally { if (opening === request) opening = null; }
        };
        const primary = !channels.childElementCount && item.status === "LIVE";
        const node = button(prefix + name, "sports-channel-" + id, () => open(false), primary ? "lib-button lib-primary" : "lib-button");
        node.addEventListener("blur", () => {
          if (opening?.node !== node) return;
          opening = null;
          notice.replaceChildren();
        });
        node.tvHold = () => open(true);
        channels.appendChild(node);
      }
      const competition = TVSearch.normalize(item.competition);
      const topic = TVLiveDirectory.topics.find(topic => topic.competition?.test(competition));
      async function loadChannels() {
        if (item.channels.length) {
          let covered = new Set();
          try {
            const selected = await bestChannels(item.channels, view.current);
            if (!view.current()) return;
            covered = selected.covered;
            showCopies(selected.copies);
          } catch (_) { /* A directory outage still allows the original media link. */ }
          if (!view.current()) return;
          for (const link of item.channels) {
            if (!covered.has(link.channel_id)) addChannel(station(link), link.channel_id, () => feed.sportsChannel(link));
          }
          if (!channels.childElementCount) message(notice, "No available channel for this fixture.");
          return;
        }
        const now = Date.now();
        if (item.homeTeam && item.awayTeam && item.time > now - 3 * 3600000 && item.time < now + 3 * 86400000 &&
            !["FINISHED","POSTPONED","CANCELLED","CANCELED","ABANDONED"].includes(item.status)) {
          message(notice, "Checking the broadcaster’s schedule…");
          try {
            const listings = await readSchedule(item.time);
            if (!view.current()) return;
            const editions = fixtureEditions(listings, item, Date.now());
            if (editions.size) {
              const copies = await broadcasterChannels(editions, view.current);
              if (!view.current()) return;
              if (copies.length) {
                showCopies(copies);
                message(notice, "Listed by beIN SPORTS");
                return;
              }
            }
          } catch (_) { /* Offer league channels when the public schedule cannot confirm a feed. */ }
        }
        if (!view.current()) return;
        message(notice, "No channel has been linked to this event.");
        if (topic) channels.appendChild(button("Browse " + topic.name + " channels", "sports-broadcasters",
          () => push({type:"search", filter:"live", query:topic.name})));
      }
      function showCopies(copies) {
        for (const copy of copies) {
          const tier = TVLiveDirectory.searchPicture(copy);
          const name = station(copy.fixtureLink) || copy.displayTitle || copy.title;
          addChannel([name, TVLiveDirectory.regionLabel(copy.directoryRegion), tier && tier + (copy.resolution ? "" : " listed")].filter(Boolean).join(" · "),
            copy.fixtureLink?.channel_id || copy.catalogId, () => copy);
        }
      }
      loadChannels().then(() => {
        channelsReady = true;
        restore(view, channels.firstElementChild || contentsTab() || root.querySelector(".lib-back"), true);
      });
      function contentsTab() { return centre.querySelector(".lib-choice"); }
      // Back from the player lands on the channel action that started it, before the match loads.
      restore(view, null);
      const fallback = () => channels.firstElementChild || root.querySelector(".lib-back");
      if (!item.fixtureId) return;
      centre.appendChild(el("h2", "", "Match centre"));
      const contents = el("div");
      const failure = el("div");
      centre.append(contents, failure);
      let generation = 0;
      async function load() {
        stop();
        const generationAtStart = ++generation;
        if (!contents.childElementCount) message(contents, "Loading match details…");
        failure.replaceChildren();
        try {
          const match = await feed.match(item.fixtureId);
          if (!view.current() || generationAtStart !== generation) return;
          paint(score(match) || item.score, label(match.match_clock) || item.clock, match.status || item.status);
          const tabs = el("div", "lib-controls"), body = el("div");
          const select = name => {
            view.frame.tab = name;
            for (const tab of tabs.querySelectorAll(".lib-choice")) tab.setAttribute("aria-pressed", String(tab.textContent === name));
            body.replaceChildren();
            details(body, match, name);
          };
          // Tabs only (V66): a live match refreshes itself every minute.
          for (const name of ["Timeline", "Statistics", "Lineups"]) tabs.append(button(name, "sport-tab-" + name, () => select(name), "lib-choice"));
          const focused = contents.contains(document.activeElement) && document.activeElement.dataset.libKey;
          contents.replaceChildren(tabs, body);
          select(view.frame.tab || "Timeline");
          keepFocus(contents, focused);
          restore(view, channels.firstElementChild || (channelsReady && tabs.firstElementChild), channelsReady);
          if (String(match.status || item.status).toUpperCase() === "LIVE") refreshLive(view, load);
        } catch (err) {
          if (!view.current() || generationAtStart !== generation) return;
          if (err.status === 404) message(contents, "Match details are not available for this fixture.");
          else {
            if (!contents.querySelector("button")) contents.replaceChildren();
            message(failure, timedOut(err) ? "The match details request timed out." : "Couldn’t load match details.", load);
          }
          restore(view, channelsReady && fallback(), channelsReady);
        }
      }
      load();
    }
    return {schedule, event, stop};
  }
  window.TVSports = {create, eventsFrom, beinListings, fixtureEditions};
}());
