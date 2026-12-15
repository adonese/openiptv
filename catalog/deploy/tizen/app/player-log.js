// A short, device-local record survives a widget restart. Never pass through
// arbitrary strings (including AVPlay errors, which can contain stream URLs).
(function (root) {
  "use strict";
  const key = "openiptv.tv.playerLog.v1", limit = 48;
  const labels = {
    launch:"App opened", hidden:"App hidden", visible:"App resumed", warning:"Low memory",
    script:"Script error", promise:"Unhandled error", open:"Opening player", ready:"Player ready",
    seek:"Seek requested", resume:"Resuming playback", sent:"Seek call returned",
    success:"Seek succeeded", rejected:"Seek rejected", timeout:"Seek timed out",
    late:"Late seek callback", waiting:"Waiting for previous seek", frame:"Picture advancing",
    error:"Player error", stall:"Playback stalled", stop:"Stopping player", closed:"Player closed"
  };
  const known = code => typeof code === "string" && Object.prototype.hasOwnProperty.call(labels, code);
  const elapsed = value => Number.isSafeInteger(value) && value >= 0 && value <= 86400000;
  function create(win) {
    let rows = [], enabled = true, saved = true;
    try {
      const raw = win.localStorage.getItem(key);
      if (raw === "off") enabled = false;
      else if (raw && raw.length <= 4096) {
        const parsed = JSON.parse(raw);
        if (Array.isArray(parsed)) {
          for (const row of parsed.slice(-limit)) {
            if (!Array.isArray(row)) continue;
            const [at, code, ms] = row;
            if (Number.isSafeInteger(at) && at > 0 && at < 8640000000000000 && known(code))
              rows.push(elapsed(ms) ? [at, code, ms] : [at, code]);
          }
        }
      }
    } catch (_) { /* Empty or unavailable storage must never block startup. */ }
    function persist() {
      try {
        win.localStorage.setItem(key, enabled ? JSON.stringify(rows) : "off");
        saved = true;
      } catch (_) { saved = false; }
    }
    function record(code, ms) {
      if (!enabled || !known(code)) return;
      const at = Date.now(), last = rows[rows.length - 1];
      if (last?.[1] === code && at - last[0] < 1000) return;
      if (rows.length >= limit) rows.shift();
      rows.push(elapsed(ms) ? [at, code, ms] : [at, code]);
      persist();
    }
    function entries() {
      const pad = n => String(n).padStart(2, "0");
      return rows.slice().reverse().map(([at, code, ms]) => {
        const d = new Date(at);
        const time = pad(d.getHours()) + ":" + pad(d.getMinutes()) + ":" + pad(d.getSeconds());
        return pad(d.getDate()) + "/" + pad(d.getMonth() + 1) + " " + time + " · " + labels[code] +
          (ms == null ? "" : " · " + ms + " ms");
      });
    }
    win.addEventListener("error", () => record("script"));
    win.addEventListener("unhandledrejection", () => record("promise"));
    win.document.addEventListener("visibilitychange", () => record(win.document.hidden ? "hidden" : "visible"));
    record("launch");
    return {record, entries, enabled:() => enabled, saved:() => saved,
      toggle() { enabled = !enabled; rows = []; persist(); }};
  }
  if (typeof module !== "undefined" && module.exports) module.exports = {create};
  if (root) root.TVPlayerLog = create(root);
})(typeof window === "undefined" ? null : window);
