// Rating a title from the player: Loved it · Liked it · Not for me, on the paused screen of
// a movie or an episode (an episode rates its series) and once when a title ends.
// When it shows, so it never nags:
// - only for a signed-in viewer and a title the account can rate (activity.titleRating);
// - never in the first seconds of a pause: a quick toggle never builds or sees it;
// - the question only after the title has had a real watch: ten minutes, or a quarter of a
//   shorter episode, counting where it resumed; an episode reached from the one before
//   (next episode or autoplay) counts as watched;
// - the full question once per title on this TV; after that, and for a rated title, one small
//   chip (the current rating, or "Rate") that opens the choices on OK.
(function () {
  "use strict";

  const CHOICES = [
    {value: "loved_it", label: "Loved it"},
    {value: "liked_it", label: "Liked it"},
    {value: "not_my_thing", label: "Not for me"}];
  const PAUSE_DELAY_MS = 3000;
  const WATCHED_MS = 10 * 60000;
  const WATCHED_SHARE = 0.25;
  const LIMIT = 200;

  function watched({watchedMs = 0, durationMs = 0, followed = false}) {
    if (followed) return true;
    const need = durationMs > 0 ? Math.min(WATCHED_MS, durationMs * WATCHED_SHARE) : WATCHED_MS;
    return watchedMs >= need;
  }

  // What a pause offers: "" nothing, "ask" the question, "rated" or "compact" one small chip.
  function pauseMode({current, asked, ...watch}) {
    if (current) return "rated";
    if (!watched(watch)) return "";
    return asked ? "compact" : "ask";
  }

  // Pressing the selected choice again clears it.
  function next(current, choice) { return current === choice ? "clear_rating" : choice; }

  function heading(kind, end) {
    if (end) return kind === "series" ? "How’s this show?" : "How was it?";
    return kind === "series" ? "Rate this show" : "Rate this movie";
  }

  // Titles this viewer was already asked about on this TV: catalog IDs only, newest last.
  function memory(storage, scope) {
    const key = "openiptv.tv.rating-prompt.v1/" + encodeURIComponent(scope || "device");
    let ids = null;
    function load() {
      if (ids) return ids;
      try {
        const saved = JSON.parse(storage.getItem(key));
        ids = Array.isArray(saved) ? saved.filter(id => typeof id === "string").slice(-LIMIT) : [];
      } catch (_) { ids = []; }
      return ids;
    }
    return {
      asked: id => load().includes(id),
      mark(id) {
        ids = load().filter(other => other !== id).concat(id).slice(-LIMIT);
        try { storage.setItem(key, JSON.stringify(ids)); } catch (_) {}
      }
    };
  }

  // The row: one line under the player's buttons, built once per player UI and reused.
  // choose(value) records a rating and returns whether it was saved.
  function row(parent, {choose}) {
    const doc = parent.ownerDocument;
    const make = (into, tag, className, text) => {
      const node = doc.createElement(tag);
      node.className = className;
      if (text) node.textContent = text;
      into.appendChild(node);
      return node;
    };
    const node = make(parent, "div", "tvp-rate");
    node.hidden = true;
    node.setAttribute("role", "group");
    const label = make(node, "span", "tvp-rate-label");
    const summary = make(node, "button", "tvp-button tvp-rate-summary");
    summary.type = "button";
    const choices = CHOICES.map(choice => {
      const b = make(node, "button", "tvp-button tvp-rate-choice", choice.label);
      b.type = "button";
      b.rating = choice.value;
      b.setAttribute("aria-pressed", "false");
      return b;
    });
    const status = make(node, "span", "tvp-rate-status");
    status.setAttribute("role", "status");
    let view = null;
    const set = (element, text) => { if (element.textContent !== text) element.textContent = text; };
    const buttons = () => (summary.hidden ? choices : [summary]);
    function draw() {
      const compact = view.mode === "rated" || view.mode === "compact";
      const chosen = CHOICES.find(choice => choice.value === view.current);
      summary.hidden = !compact;
      for (const b of choices) {
        b.hidden = compact;
        b.setAttribute("aria-pressed", String(b.rating === view.current));
      }
      label.hidden = compact && !chosen;
      set(label, compact ? "Your rating" : heading(view.kind, view.end));
      if (compact) set(summary, chosen ? chosen.label : heading(view.kind, false));
      summary.setAttribute("aria-pressed", String(!!chosen));
      node.setAttribute("aria-label", heading(view.kind, view.end));
    }
    function open(focus) {
      view.mode = "ask";
      draw();
      if (focus) (choices.find(b => b.rating === view.current) || choices[0]).focus({preventScroll: true});
    }
    summary.onclick = () => open(true);
    for (const b of choices) b.onclick = () => {
      const value = next(view.current, b.rating);
      if (!choose(value)) { set(status, "Couldn’t save your rating. Try again."); return; }
      view.current = value === "clear_rating" ? "" : value;
      draw();
      set(status, view.current ? "Thanks, your picks will follow this" : "Rating cleared");
    };
    return {
      node,
      visible: () => !node.hidden,
      contains: element => !node.hidden && !!element && buttons().includes(element),
      // view = {mode: "ask" | "rated" | "compact", kind: "movie" | "series", current, end}
      show(next) {
        view = {...next};
        set(status, "");
        draw();
        node.hidden = false;
      },
      hide() { node.hidden = true; view = null; },
      focus() {
        (summary.hidden ? choices.find(b => b.rating === view.current) || choices[0] : summary).focus({preventScroll: true});
      },
      // Remote keys while a choice has focus. "up" hands focus back to the player's buttons.
      key(key, event) {
        const list = buttons(), index = list.indexOf(doc.activeElement);
        if (index < 0) return false;
        if (key === "Enter") {
          if (!event.repeat) list[index].click();
          return true;
        }
        if (key === "ArrowLeft" || key === "ArrowRight") {
          list[Math.max(0, Math.min(list.length - 1, index + (key === "ArrowRight" ? 1 : -1)))].focus({preventScroll: true});
          return true;
        }
        if (key === "ArrowUp") return "up";
        return key === "ArrowDown";
      }
    };
  }

  const api = {CHOICES, PAUSE_DELAY_MS, WATCHED_MS, WATCHED_SHARE, watched, pauseMode, next, heading, memory, row};
  if (typeof module !== "undefined" && module.exports) module.exports = api;
  if (typeof window !== "undefined") window.TVRatingPrompt = api;
}());
