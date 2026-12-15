// Pausing live TV: when Resume can continue from the decoder's buffer, when it
// time-shifts through the provider archive, and when it can only return to live.
// Measured on a QN65QN85D (AVPlay, provider TS and HLS, 29 Nov 2026):
// - a paused provider TS resumed cleanly from its buffer after 20 s, but after 60 s it
//   played ~15 s and then skipped ahead without an error;
// - a paused HLS channel resumed cleanly after 60 s;
// - an archive (timeshift) response holds only what the provider had recorded about
//   60–70 s before the request (once ~2 min), and archive seeks land ~34 s early, so
//   time-shifted playback opens the archive at whole minutes instead of seeking.
(function () {
  "use strict";

  const MINUTE = 60000;
  const BUFFER_HOLD_MS = 20000;   // provider TS
  const HLS_HOLD_MS = 60000;      // HLS keeps its playlist window
  const RELEASE_MS = 60000;       // then the idle provider connection is released
  const ARCHIVE_LAG_MS = 90000;   // a timeshift response ends about this far before its request
  const ARCHIVE_READY_MS = 180000; // a resume starts at least this far back, so the minute is recorded
  const FRAME_LAG_MS = 5000;      // a frozen live picture trails the wall clock (provider + decoder)

  function minute(ms) { return Math.floor(ms / MINUTE) * MINUTE; }

  function clock(seconds) {
    const whole = Math.max(0, Math.floor(seconds));
    const minutes = Math.floor(whole / 60), last = String(whole % 60).padStart(2, "0");
    return minutes < 60 ? minutes + ":" + last :
      Math.floor(minutes / 60) + ":" + String(minutes % 60).padStart(2, "0") + ":" + last;
  }

  function behind(ms) { return clock(ms / 1000) + " behind live"; }

  function hold(pause) {
    return pause.shifted ? RELEASE_MS : pause.hls ? HLS_HOLD_MS : BUFFER_HOLD_MS;
  }

  // The archive row that holds a wall-clock moment.
  function programmeAt(rows, at, archived) {
    return (rows || []).find(row => row && row.start <= at && row.end > at && archived(row)) || null;
  }

  // What Resume does now. pause = {at, content, held, hls, shifted}: when the viewer paused,
  // the wall-clock moment of the frozen picture, whether the paused decoder is still held,
  // its format, and whether it was already playing the archive. program is the archive row
  // holding that moment, if any.
  // grace keeps a press that lands just after the hold on what the card showed.
  function plan(pause, now, program, grace = 0) {
    const elapsed = now - pause.at;
    if (pause.held && elapsed <= hold(pause) + grace) return {kind: "buffer", behind: Math.max(0, now - pause.content)};
    if (program) {
      // The archive is continuous: a minute before this programme plays the end of the last one.
      const moment = pause.shifted ? pause.content : pause.content - FRAME_LAG_MS;
      const at = minute(Math.min(moment, now - ARCHIVE_READY_MS));
      if (at < program.end) return {kind: "archive", at, behind: now - at};
    }
    return {kind: "live"};
  }

  // Where an archive response that starts at a minute and was requested at requestedAt runs
  // out: open the next one at that minute, so nothing repeats. null when it covers the
  // programme to its end, or holds less than a minute.
  function rollAt(start, end, requestedAt) {
    const until = minute(requestedAt - ARCHIVE_LAG_MS);
    return until < end && until > minute(start) ? until : null;
  }

  // Whether the archive now holds at least a minute beyond a wall-clock position.
  function recorded(position, now) {
    return minute(now - ARCHIVE_LAG_MS) >= minute(position) + MINUTE;
  }

  function texts(pause, result, now, labels) {
    const offset = behind(now - pause.content);
    if (result.kind === "buffer") {
      const left = Math.ceil((hold(pause) - (now - pause.at)) / 1000);
      return {offset, resume: "Resume", live: true,
        note: pause.shifted || labels.catchup ? "" : left <= 15 ? "Resume within " + left + " s to continue where you paused" : ""};
    }
    if (result.kind === "archive") {
      // Until the archive records the paused minute, Resume starts minutes earlier: say so.
      const exact = minute(pause.shifted ? pause.content : pause.content - FRAME_LAG_MS);
      if (pause.content - result.at >= 90000) {
        const earlier = Math.round((pause.content - result.at) / MINUTE);
        return {offset, resume: "Resume from " + labels.time(result.at) + " (" + earlier + " min earlier)", live: true,
          note: "Catch-up hasn’t recorded your pause yet. In " + clock((exact + ARCHIVE_READY_MS - now) / 1000) +
            " Resume can start at " + labels.time(exact)};
      }
      return {offset, resume: "Resume from " + labels.time(result.at), live: true,
        note: pause.shifted ? "" : "Resume plays this channel’s catch-up from " + labels.time(result.at)};
    }
    return {offset, resume: "", live: true,
      note: pause.dropped ? "The provider closed the paused stream, so Go live reconnects" :
        labels.catchup ? "Catch-up doesn’t cover this moment, so Go live returns to the broadcast" :
        "This channel can’t be paused for longer than " + Math.round(hold(pause) / 1000) + " s"};
  }

  // The paused card: one static layer, built once per player UI and reused.
  function card(root, actions) {
    const doc = root.ownerDocument;
    const make = (parent, tag, className, text) => {
      const node = doc.createElement(tag);
      node.className = className;
      if (text) node.textContent = text;
      parent.appendChild(node);
      return node;
    };
    const node = make(root, "section", "tvp-paused");
    node.hidden = true;
    node.setAttribute("role", "group");
    node.setAttribute("aria-label", "Paused");
    const context = make(node, "p", "tvp-paused-context");
    const title = make(node, "h2", "tvp-paused-title", "Paused");
    const offset = make(node, "p", "tvp-paused-offset");
    offset.setAttribute("role", "status");
    const note = make(node, "p", "tvp-paused-note");
    const row = make(node, "div", "tvp-buttons");
    const resume = make(row, "button", "tvp-button", "Resume");
    const live = make(row, "button", "tvp-button", "Go live");
    const tracks = make(row, "button", "tvp-button", "Audio & subtitles");
    tracks.onclick = actions.tracks;
    for (const b of [resume, live, tracks]) b.type = "button";
    resume.onclick = actions.resume;
    live.onclick = actions.live;
    const badge = make(root, "span", "tvp-delay tvp-live-delay");
    badge.hidden = true;
    const win = doc.defaultView;
    let noticeTimer;
    function set(element, text) { if (element.textContent !== text) element.textContent = text; }
    function buttons() { return [resume, live, tracks].filter(b => !b.hidden); }
    return {
      node, badge, resume, live, title,
      visible: () => !node.hidden,
      show(focus) {
        win.clearTimeout(noticeTimer);
        node.hidden = false;
        badge.hidden = true;
        if (focus) (buttons()[0] || node).focus({preventScroll: true});
      },
      // Back leaves the picture with a small "Paused" badge; any key brings the card back.
      dismiss() { node.hidden = true; badge.hidden = false; },
      hide() { win.clearTimeout(noticeTimer); node.hidden = true; badge.hidden = true; },
      notice(text) {
        win.clearTimeout(noticeTimer);
        set(badge, text);
        badge.hidden = false;
        noticeTimer = win.setTimeout(() => { if (node.hidden && badge.textContent === text) badge.hidden = true; }, 5000);
      },
      render(view) {
        set(context, view.context || "");
        context.hidden = !view.context;
        set(offset, view.offset);
        set(note, view.note || "");
        note.hidden = !view.note;
        const focused = doc.activeElement;
        tracks.hidden = !view.tracksAvailable;
        resume.hidden = !view.resume;
        if (view.resume) set(resume, view.resume);
        live.hidden = !view.live;
        if (!node.hidden && (focused === resume || focused === tracks) && focused.hidden) buttons()[0]?.focus({preventScroll: true});
        if (node.hidden) set(badge, "Paused · " + view.offset);
      },
      lag(ms) {
        badge.hidden = !(ms > 0) || !node.hidden;
        if (ms > 0) set(badge, "−" + behind(ms));
      },
      // Remote keys while the card shows: OK, the D-pad between its actions.
      key(key, event) {
        const list = buttons(), index = list.indexOf(doc.activeElement);
        if (key === "Enter") {
          if (!event.repeat) (list[index] || list[0])?.click();
          return true;
        }
        if (["ArrowLeft", "ArrowRight", "ArrowUp", "ArrowDown", "Tab"].includes(key)) {
          const forward = key === "ArrowRight" || key === "ArrowDown" || key === "Tab" && !event.shiftKey;
          const next = list[Math.max(0, Math.min(list.length - 1, index + (forward ? 1 : -1)))] || list[0];
          next?.focus({preventScroll: true});
          return true;
        }
        return false;
      }
    };
  }

  const api = {MINUTE, BUFFER_HOLD_MS, HLS_HOLD_MS, RELEASE_MS, ARCHIVE_LAG_MS, ARCHIVE_READY_MS, FRAME_LAG_MS,
    minute, behind, hold, programmeAt, plan, rollAt, recorded, texts, card};
  if (typeof module !== "undefined" && module.exports) module.exports = api;
  if (typeof window !== "undefined") window.TVLivePause = api;
}());
