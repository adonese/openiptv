/* Home that fits the time of day (opus-living-home).
 *
 * The TV counts what kind of thing each viewer starts (news, sport, other live TV, a
 * film, a series episode) by daypart and by weekday or weekend. Counts only: no
 * titles, channels or times. They live in the viewer's own library on this TV
 * (state.js) and are never sent anywhere.
 *
 * When one kind clearly leads for the current daypart, Home lifts at most two rows that
 * serve it to the top. Every row stays; the rest keep their usual order. Too little
 * history, or no clear lead, keeps today's order. One quiet line on the stage says why.
 *
 *   morning 05–12 · afternoon 12–17 · evening 17–22 · night 22–05 (the small hours
 *   belong to the evening before: Saturday 1 am is still Friday night)
 */
(function (root) {
  "use strict";
  const KINDS = ["news", "sport", "live", "movie", "episode"];
  const PARTS = ["morning", "afternoon", "evening", "night"];
  const VERSION = 1;
  const CAP = 60;                       // a slot's total; past it every count halves (recent habits win)
  const OCCASION = 20 * 60000;          // zapping through channels is one start, not ten
  // Evidence before Home changes: this many starts in the slot (or in the daypart across
  // weekdays and weekends), a leading kind with this share, and a clear lead.
  const MIN_SLOT = 6, MIN_PART = 10, MIN_SHARE = .45, MIN_LEAD = 2, LIVE_SHARE = .6;

  // Rows that serve each kind, best first (library.js home() slot names). Home lifts the
  // first two that exist on this Home: a signed-in Home has On now, New episodes, For
  // you and Live sport; a device-only Home has Recent channels and the provider shelves.
  const LIFTS = {
    news: ["onnow", "recent", "live"],
    live: ["onnow", "recent", "live"],
    sport: ["sport", "onnow", "recent", "live"],
    movie: ["continue", "recommendations", "movie"],
    episode: ["continue", "episodes", "series"]
  };
  const REASONS = {
    news: "You usually put the news on around now",
    live: "You usually watch live TV around now",
    sport: "You usually watch sport around now",
    movie: "You usually start a film around now",
    episode: "You usually watch an episode around now"
  };
  const DAYS = ["Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday"];

  // The catalog's directory genre when the channel came from it, else plain words in the
  // channel's name. Unknown live channels are just "live".
  const sportWords = /\bsports?\b|\bbein\b|\bssc\b|\bespn\b|\bdazn\b|\bfootball\b|\bsoccer\b|رياض|كرة|ملاعب/i;
  const newsWords = /\bnews\b|\bnachrichten\b|\bnoticias\b|\bakhbar\b|أخبار|اخبار|إخبارية|اخبارية/i;
  function kindOf(item) {
    if (!item || typeof item !== "object") return "";
    if (item.kind === "movie") return "movie";
    if (item.kind === "episode" || item.kind === "series") return "episode";
    if (item.kind !== "live") return "";
    const genre = String(item.liveGenre || "").toLowerCase();
    if (genre.includes("sport")) return "sport";
    if (genre.includes("news")) return "news";
    const name = [item.displayTitle, item.title].filter(value => typeof value === "string").join(" ");
    if (sportWords.test(name)) return "sport";      // "Sky Sports News" is sport
    if (newsWords.test(name)) return "news";
    return "live";
  }

  // ISO weekdays (1 Monday … 7 Sunday) of the TV locale's weekend, else Saturday and Sunday.
  function weekendDays(locale) {
    try {
      const tag = locale || (root && root.navigator && root.navigator.language) || "en-US";
      const info = new Intl.Locale(tag);
      const week = typeof info.getWeekInfo === "function" ? info.getWeekInfo() : info.weekInfo;
      if (week && Array.isArray(week.weekend) && week.weekend.length) return week.weekend.slice();
    } catch (_) { /* Older engines: fall through. */ }
    return [6, 7];
  }

  function slotOf(date, weekend) {
    const hour = date.getHours();
    const part = hour >= 5 && hour < 12 ? "morning" : hour >= 12 && hour < 17 ? "afternoon" :
      hour >= 17 && hour < 22 ? "evening" : "night";
    const day = new Date(date.getFullYear(), date.getMonth(), date.getDate() - (hour < 5 ? 1 : 0));
    const isWeekend = (weekend || weekendDays()).includes(day.getDay() || 7);
    return {part, weekend: isWeekend, key: (isWeekend ? "weekend." : "weekday.") + part, day: day.getDay()};
  }

  // Always a full, bounded table, whatever storage held.
  function clean(raw) {
    const source = raw && raw.v === VERSION && raw.c && typeof raw.c === "object" ? raw.c : {};
    const counts = {};
    for (const type of ["weekday", "weekend"]) {
      for (const part of PARTS) {
        const key = type + "." + part, row = source[key];
        counts[key] = KINDS.map((_, i) => {
          const value = Array.isArray(row) ? Number(row[i]) : 0;
          return Number.isFinite(value) && value > 0 ? Math.min(CAP, Math.floor(value)) : 0;
        });
      }
    }
    return {v: VERSION, c: counts};
  }
  const sum = row => row.reduce((total, value) => total + value, 0);

  // One more start of this item's kind at `date`. Returns the table to store.
  function add(raw, item, date, weekend) {
    const data = clean(raw), kind = kindOf(item);
    if (!kind) return data;
    const key = slotOf(date, weekend).key, row = data.c[key];
    row[KINDS.indexOf(kind)]++;
    if (sum(row) > CAP) data.c[key] = row.map(value => Math.floor(value / 2));
    return data;
  }

  // A per-store counter: one start per kind per 20 minutes, so a run of channel changes
  // or an autoplayed episode queue counts once.
  function counter() {
    const last = new Map();
    return (raw, item, date, weekend) => {
      const kind = kindOf(item), at = date.getTime();
      if (!kind || at - (last.get(kind) ?? -Infinity) < OCCASION) return null;
      last.set(kind, at);
      return add(raw, item, date, weekend);
    };
  }

  function label(slot) {
    return DAYS[slot.day] + " " + slot.part;
  }

  // What Home does now: {label, lead, lift, reason, basis}. `lead` is null (and `lift`
  // empty) when Home keeps today's order.
  function plan(raw, now, weekend) {
    const data = clean(raw), slot = slotOf(now, weekend);
    const own = data.c[slot.key];
    const both = KINDS.map((_, i) => data.c["weekday." + slot.part][i] + data.c["weekend." + slot.part][i]);
    const basis = sum(own) >= MIN_SLOT ? own : sum(both) >= MIN_PART ? both : null;
    const result = {label: label(slot), lead: null, lift: [], reason: "", basis: basis === own ? "slot" : basis ? "daypart" : "cold"};
    if (!basis) return result;
    const total = sum(basis);
    const ranked = KINDS.map((kind, i) => ({kind, count: basis[i]})).sort((a, b) => b.count - a.count);
    let lead = null;
    if (ranked[0].count / total >= MIN_SHARE && ranked[0].count - ranked[1].count >= MIN_LEAD) lead = ranked[0].kind;
    else {
      // News, sport and other channels together can still say "live TV around now".
      const live = basis[0] + basis[1] + basis[2];
      if (live / total >= LIVE_SHARE) lead = "live";
    }
    if (!lead) return result;
    return Object.assign(result, {lead, lift: LIFTS[lead].slice(), reason: REASONS[lead]});
  }

  // The stage's line: the day and daypart, and the habit when Home was arranged for it.
  function line(result) {
    return result.lead ? result.label + " · " + result.reason : result.label;
  }

  const api = {kindOf, slotOf, weekendDays, clean, add, counter, plan, line, KINDS, PARTS};
  if (typeof module !== "undefined" && module.exports) module.exports = api;
  if (root) root.TVDaypart = api;
})(typeof window !== "undefined" ? window : null);
