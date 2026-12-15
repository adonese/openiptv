/* Signed-in, full-screen live scores. The two clocks are independent: a slow
 * directory/EPG read must never hold up the score for a fixture the viewer chose. */
(function (root) {
  "use strict";
  const minute = 60000;
  const terminal = status => ["FINISHED", "CANCELLED", "ABANDONED", "POSTPONED"].includes(status);
  const text = value => typeof value === "string" ? value.trim() : "";
  const normalized = value => text(value).normalize("NFKD").replace(/\p{M}/gu, "")
    .toLowerCase().replace(/[^\p{L}\p{N}]+/gu, " ").trim();
  const linked = (event, id) => event?.channels?.some(link => link.channel_remote_id === id && link.channel_id === "1:live:" + id);
  const pair = (home, away) => [home, away].every(n => Number.isInteger(n) && n >= 0) ? [home, away] : null;
  const increased = (before, after) => before && after && after.every((n,i) => n >= before[i]) && after.some((n,i) => n > before[i]);
  const side = (team, fallback) => text(team?.code) || text(team?.short_name) || text(team?.name) || text(fallback);
  const scoreLine = (home, away, scores) => scores ? [home, scores.join("–"), away].filter(Boolean).join(" ") : "";
  function matchesProgramme(event, title) {
    const programme = " " + normalized(title) + " ";
    const contains = name => normalized(name).length >= 2 && programme.includes(" " + normalized(name) + " ");
    return event.fixtureId && (contains(event.homeTeam) && contains(event.awayTeam) || contains(event.title));
  }

  function create({win, feed, item, event, schedule, programme, interests, alerts, allowed, switchChannel, render, limits}) {
    let active = false, generation = 0, fixture, finished = false;
    let board = "", note = "", card = "", offer = "", pending;
    let scheduleTimer, matchTimer, noteTimer, cardTimer, offerTimer;
    let otherScores = new Map(), lastMatch;
    const paint = () => render(board, note, card, offer);
    const current = gen => active && gen === generation && feed.isCurrent();
    const moreTime = wait => Math.min(5 * minute, wait * 2);

    function clearOffer() {
      win.clearTimeout(offerTimer);
      pending = null;
      offer = "";
    }

    function dismissOffer() {
      if (!pending) return false;
      clearOffer();
      paint();
      return true;
    }

    function stop() {
      active = false;
      generation++;
      for (const timer of [scheduleTimer, matchTimer, noteTimer, cardTimer]) win.clearTimeout(timer);
      clearOffer();
      board = note = card = "";
      otherScores.clear();
      lastMatch = fixture = null;
      paint();
    }

    function momentLabel(moment) {
      if (!moment) return "";
      const time = text(moment.time_label) || (Number.isInteger(moment.minute) ?
        moment.minute + (moment.added_time ? "+" + moment.added_time : "") + "′" : "");
      return [text(moment.player), time].filter(Boolean).join(" · ");
    }

    function showMatch(data, selected) {
      const scores = pair(data.home_score, data.away_score);
      board = [scoreLine(side(data.home, selected.homeTeam), side(data.away, selected.awayTeam), scores) || selected.title,
        text(data.match_clock) || (data.status === "FINISHED" ? "FT" : text(data.status).toLowerCase() || "Live")].join(" · ");
      const events = Array.isArray(data.events) ? data.events : [];
      const key = e => [e.type, e.team, e.minute, e.added_time || 0, e.player].join("/");
      if (lastMatch && alerts()) {
        const fresh = events.filter(e => !lastMatch.seen.has(key(e)));
        if (increased(lastMatch.scores, scores)) {
          const goal = fresh.filter(e => ["GOAL", "PENALTY_GOAL", "OWN_GOAL"].includes(e.type) &&
            scores[e.team === "away" ? 1 : 0] > lastMatch.scores[e.team === "away" ? 1 : 0]).at(-1);
          note = ["Goal", momentLabel(goal)].filter(Boolean).join(" · ");
          win.clearTimeout(noteTimer);
          noteTimer = win.setTimeout(() => { note = ""; paint(); }, 6000);
        }
        const red = fresh.filter(e => e.type === "RED_CARD" || e.type === "SECOND_YELLOW").at(-1);
        if (red) {
          card = ["Red card", momentLabel(red)].filter(Boolean).join(" · ");
          win.clearTimeout(cardTimer);
          cardTimer = win.setTimeout(() => { card = ""; paint(); }, 6000);
        }
      }
      lastMatch = {scores, seen:new Set(events.map(key))};
      paint();
    }

    async function pollMatch(gen, selected, delay = minute) {
      if (!current(gen) || fixture !== selected) return;
      let next = minute;
      try {
        const data = await feed.match(selected.fixtureId);
        if (!current(gen) || fixture !== selected) return;
        showMatch(data, selected);
        if (terminal(data.status)) {
          finished = true;
          win.clearTimeout(scheduleTimer);
          clearOffer();
          paint();
          return;
        }
      } catch (_) { next = moreTime(delay); }
      if (current(gen) && fixture === selected) matchTimer = win.setTimeout(() => pollMatch(gen, selected, next), next);
    }

    function select(gen, selected) {
      if (selected?.key && fixture?.key === selected.key && selected.fixtureId) return;
      win.clearTimeout(matchTimer);
      if (fixture?.key !== selected?.key) {
        win.clearTimeout(noteTimer);
        win.clearTimeout(cardTimer);
        note = card = "";
      }
      fixture = selected;
      lastMatch = null;
      board = selected ? [scoreLine(selected.homeTeam, selected.awayTeam, pair(selected.homeScore, selected.awayScore)) ||
        selected.title, selected.clock || "Live"].join(" · ") : "";
      paint();
      if (selected?.fixtureId) pollMatch(gen, selected);
    }

    async function otherMatches(gen, rows) {
      const known = interests(), scores = new Map();
      let candidate;
      for (const row of rows) {
        if (row.status !== "LIVE" || linked(row, item.id) || !row.fixtureId) continue;
        const link = row.channels.find(l => known.has(l.channel_remote_id) && linked(row, l.channel_remote_id));
        const score = pair(row.homeScore, row.awayScore);
        if (!link || !score) continue;
        scores.set(row.key, score);
        if (increased(otherScores.get(row.key), score)) candidate ||= {row, link, score};
      }
      otherScores = scores;
      if (!candidate || Date.now() - limits.lastOffer < minute || !allowed()) return;
      const {row, link, score} = candidate;
      const channel = await feed.sportsChannel(link);
      if (!current(gen) || finished || !channel || !allowed(channel) || !alerts() || !interests().has(channel.id)) return;
      limits.lastOffer = Date.now();
      pending = {row, channel, until:Date.now() + 5000};
      offer = "Goal on " + link.name + ": " + scoreLine(row.homeTeam, row.awayTeam, score) + " · OK to switch";
      paint();
      offerTimer = win.setTimeout(() => { clearOffer(); paint(); }, 5000);
    }

    async function discover(gen, delay = minute) {
      if (!current(gen) || finished) return;
      let next = minute;
      try {
        const rows = await schedule();
        if (!current(gen) || finished) return;
        const chosen = linked(event, item.id) && rows.find(row => row.key === event.key && linked(row, item.id));
        if (chosen && terminal(chosen.status) && !fixture?.fixtureId) {
          finished = true;
          board = "";
          paint();
          return;
        }
        if (chosen?.status === "LIVE") select(gen, chosen);
        else if (!event || !linked(event, item.id) || event.status !== "LIVE") {
          const choices = rows.filter(row => row.status === "LIVE" && linked(row, item.id));
          const title = choices.length ? await programme() : "";
          if (!current(gen) || finished) return;
          select(gen, choices.find(row => matchesProgramme(row, title)));
        }
        if (alerts()) await otherMatches(gen, rows);
      } catch (_) { next = moreTime(delay); }
      if (current(gen) && !finished) scheduleTimer = win.setTimeout(() => discover(gen, next), next);
    }

    function setActive(value) {
      if (active === value) return;
      if (!value) { stop(); return; }
      active = true;
      if (finished || !feed.isCurrent()) return;
      const gen = ++generation;
      const selected = event?.status === "LIVE" && linked(event, item.id) && event;
      if (selected) select(gen, selected);
      if (!selected?.fixtureId || alerts()) discover(gen);
    }

    function accept() {
      if (!pending || !current(generation) || Date.now() >= pending.until || !alerts() ||
          !allowed(pending.channel) || !interests().has(pending.channel.id)) return false;
      const {channel, row} = pending;
      clearOffer();
      paint();
      return switchChannel(channel, row);
    }
    return {setActive, accept, dismissOffer, stop};
  }

  const api = {create};
  if (typeof module !== "undefined" && module.exports) module.exports = api;
  else root.TVMatchMode = api;
})(typeof window !== "undefined" ? window : globalThis);
