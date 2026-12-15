/* In-app subtitles. AVPlay takes external subtitles only as SAMI/SMPTE-TT/DFXP from local
 * files, so SubRip from OpenSubtitles or the catalog's translations is parsed and drawn here.
 * Embedded tracks can be pushed in line by line from AVPlay's onsubtitlechange.
 *
 * Times are seconds. The renderer touches the DOM only when the visible cues change, and
 * draws text nodes only: nothing from a subtitle file ever reaches innerHTML.
 */
(function (root) {
  "use strict";

  const MAX_SOURCE = 5 * 1024 * 1024;   // characters; larger input is refused, not truncated
  const MAX_CUES = 20000;
  const MAX_CUE_TEXT = 1000;
  const MAX_VISIBLE = 4;
  const MAX_OFFSET = 600;                // seconds, the catalog's delay_ms bound
  const LONG_CUE = 30;                   // seconds; longer cues are checked on their own
  const MAX_LONG = 32;
  const MAX_WALK = 64;                   // overlap depth for ordinary cues

  // ---------------------------------------------------------------- parsing

  // "01:02:03,456", "1:02:03.4", "02:03,456" (no hours). Returns seconds or NaN.
  function stamp(text, from, to) {
    const parts = [0, 0, 0];
    let part = 0, digits = 0, value = 0, millis = 0, millisDigits = 0, inMillis = false;
    let i = from;
    while (i < to && (text.charCodeAt(i) === 32 || text.charCodeAt(i) === 9)) i++;
    for (; i < to; i++) {
      const c = text.charCodeAt(i);
      if (c >= 48 && c <= 57) {
        if (inMillis) {
          if (millisDigits < 3) { millis = millis * 10 + (c - 48); millisDigits++; }
        } else {
          if (++digits > 6) return NaN;
          value = value * 10 + (c - 48);
        }
      } else if (c === 58 && !inMillis) {           // ':'
        if (!digits || part >= 2) return NaN;
        parts[part++] = value; value = 0; digits = 0;
      } else if ((c === 44 || c === 46) && !inMillis) { // ',' or '.'
        if (!digits) return NaN;
        inMillis = true;
      } else if (c === 32 || c === 9) {
        break;
      } else {
        return NaN;
      }
    }
    if (!digits || part < 1) return NaN;
    parts[part] = value;
    while (millisDigits && millisDigits < 3) { millis *= 10; millisDigits++; }
    // Without hours, minutes may run past 59 ("75:00,000").
    const [a, b, c] = part === 1 ? [0, parts[0], parts[1]] : parts;
    if (c > 59 || (part === 2 && b > 59)) return NaN;
    return a * 3600 + b * 60 + c + millis / 1000;
  }

  // A timing line: "<start> --> <end>[ positioning]". Returns [start, end] or null.
  function timing(line) {
    const arrow = line.indexOf("-->");
    if (arrow < 0) return null;
    const start = stamp(line, 0, arrow);
    let end = arrow + 3;
    while (end < line.length && (line.charCodeAt(end) === 32 || line.charCodeAt(end) === 9)) end++;
    let stop = end;
    while (stop < line.length && line.charCodeAt(stop) !== 32 && line.charCodeAt(stop) !== 9) stop++;
    const finish = stamp(line, end, stop);
    return Number.isFinite(start) && Number.isFinite(finish) ? [start, finish] : null;
  }

  function digitsOnly(line) {
    if (!line) return false;
    for (let i = 0; i < line.length; i++) {
      const c = line.charCodeAt(i);
      if (c < 48 || c > 57) return false;
    }
    return true;
  }

  const entities = {"&amp;": "&", "&lt;": "<", "&gt;": ">", "&quot;": "\"", "&#39;": "'", "&apos;": "'", "&nbsp;": " "};

  // Keep <i>/<b> (normalised), drop every other tag and ASS override blocks such as {\an8}.
  // Linear: each '<' or '{' is resolved with one indexOf on the same line.
  function clean(line, flags) {
    let out = "";
    for (let i = 0; i < line.length;) {
      const c = line[i];
      if (c === "<") {
        // A tag starts with a letter, "/" or "!" and holds no other "<"; "a < b" stays text.
        const close = line.indexOf(">", i + 1);
        const first = line.charCodeAt(i + 1) | 32;
        const opener = (first >= 97 && first <= 122) || line[i + 1] === "/" || line[i + 1] === "!";
        const inner = close > i ? line.indexOf("<", i + 1) : -1;
        if (close < 0 || close - i > 200 || !opener || (inner > 0 && inner < close)) { out += c; i++; continue; }
        const name = line.slice(i + 1, close).trim().toLowerCase();
        if (name === "i" || name === "/i" || name === "b" || name === "/b") out += "<" + name + ">";
        else if (name === "br" || name === "br/" || name === "br /") out += "\n";
        i = close + 1;
      } else if (c === "{" && line[i + 1] === "\\") {
        const close = line.indexOf("}", i + 2);
        if (close < 0) { out += c; i++; continue; }
        const block = line.slice(i, close + 1);
        if (/\\an[789]/.test(block)) flags.top = true;
        i = close + 1;
      } else if (c === "&") {
        const semi = line.indexOf(";", i + 1);
        const entity = semi > 0 && semi - i <= 6 ? line.slice(i, semi + 1).toLowerCase() : "";
        if (entities[entity]) { out += entities[entity]; i = semi + 1; }
        else { out += c; i++; }
      } else {
        out += line.charCodeAt(i) < 32 || c === "\u007f" ? " " : c;   // no control characters
        i++;
      }
    }
    return out;
  }

  function cueText(lines) {
    const flags = {top: false};
    const kept = [];
    for (const raw of lines) {
      for (const part of clean(raw, flags).split("\n")) {
        const trimmed = part.trim();
        if (trimmed && trimmed !== "<i></i>" && trimmed !== "<b></b>") kept.push(trimmed);
      }
    }
    let text = kept.join("\n");
    if (text.length > MAX_CUE_TEXT) text = text.slice(0, MAX_CUE_TEXT);
    return {text, top: flags.top};
  }

  function parseSrt(input) {
    if (typeof input !== "string" || !input || input.length > MAX_SOURCE) return [];
    const source = input.charCodeAt(0) === 0xfeff ? input.slice(1) : input;
    const lines = source.split(/\r\n|\r|\n/);
    const cues = [];
    let current = null, body = [];
    function finish() {
      if (!current) return;
      while (body.length && !body[body.length - 1].trim()) body.pop();   // trailing blank lines
      const {text, top} = cueText(body);
      if (text && current[1] > current[0] && cues.length < MAX_CUES) {
        const cue = {start: current[0], end: current[1], text};
        if (top) cue.top = true;
        cues.push(cue);
      }
      current = null;
      body = [];
    }
    for (let i = 0; i < lines.length; i++) {
      const line = lines[i];
      const time = line.length < 120 && line.indexOf("-->") >= 0 ? timing(line) : null;
      if (time) {
        // No blank line before this cue: a bare number just above it is its index, not text.
        if (current && body.length && digitsOnly(body[body.length - 1].trim())) body.pop();
        finish();
        current = time;
        continue;
      }
      if (!current) continue;                    // indices, blank lines and junk between cues
      if (!line.trim()) {
        if (body.length) finish();               // a blank line ends the cue's text
        continue;                                // (a blank right after the timing line doesn't)
      }
      body.push(line);
    }
    finish();
    return sortCues(cues);
  }

  function sortCues(cues) {
    return cues
      .map((cue, index) => ({cue, index}))
      .sort((a, b) => a.cue.start - b.cue.start || a.cue.end - b.cue.end || a.index - b.index)
      .map(entry => entry.cue);
  }

  // Index of the last cue starting at or before t, or -1. O(log n).
  function lastStartingBefore(cues, t) {
    let low = 0, high = cues.length - 1, found = -1;
    while (low <= high) {
      const mid = (low + high) >> 1;
      if (cues[mid].start <= t) { found = mid; low = mid + 1; } else high = mid - 1;
    }
    return found;
  }

  // The cue showing at t, or else the nearest one by start time: for a scrub preview.
  function nearest(cues, t) {
    if (!cues || !cues.length || !Number.isFinite(t)) return null;
    const k = lastStartingBefore(cues, t);
    if (k >= 0 && cues[k].end > t) return cues[k];
    const before = k >= 0 ? cues[k] : null, after = cues[k + 1] || null;
    if (!before) return after;
    if (!after) return before;
    return t - before.end <= after.start - t ? before : after;
  }

  // ---------------------------------------------------------------- rendering

  const SIZES = ["s", "m", "l", "xl"];
  const BACKGROUNDS = ["box", "solid", "outline"];
  const POSITIONS = ["bottom", "raised"];
  const DEFAULT_STYLE = {size: "m", background: "box", position: "bottom"};

  function tvStyle(info) {
    function read(key, prefix) {
      try { return String(info?.getCaptionValue("CAPTION_" + key + "_KEY") || "").replace("CAPTION_" + prefix + "_", ""); }
      catch (_) { return ""; }
    }
    const colors = {WHITE:"255,255,255", BLACK:"0,0,0", RED:"255,0,0", GREEN:"0,255,0", BLUE:"0,0,255",
      YELLOW:"255,255,0", MAGENTA:"255,0,255", CYAN:"0,255,255"};
    function paint(key, fallback, alpha) {
      const rgb = colors[read(key + "_COLOR", "COLOR")];
      // A steady solid colour is the fallback for flashing captions.
      const opacity = {SOLID:1, FLASHING:1, TRANSLUCENT:.5, TRANSPARENT:0}[read(key + "_OPACITY", "OPACITY")];
      return rgb || opacity != null ? "rgba(" + (rgb || fallback) + "," + (opacity ?? alpha) + ")" : "";
    }
    const edgeColor = colors[read("EDGE_COLOR","COLOR")] || colors.BLACK;
    const edge = {RAISED:"-.04em -.04em", DEPRESSED:".04em .04em", DROP_SHADOWED:".07em .07em",
      UNIFORM:"-.04em 0|.04em 0|0 -.04em|0 .04em"}[read("EDGE_TYPE","EDGE")];
    return {size:{SMALL:"s", STANDARD:"m", LARGE:"l", EXTRA_LARGE:"xl"}[read("FONT_SIZE","SIZE")] || "m",
      foreground:paint("FONT", colors.WHITE, 1), fill:paint("BG", colors.BLACK, .66),
      edge:edge ? edge.split("|").map(offset => offset + " 0 rgb(" + edgeColor + ")").join(",") : ""};
  }

  function validStyle(style, base) {
    const next = Object.assign({}, base || DEFAULT_STYLE);
    if (style && SIZES.includes(style.size)) next.size = style.size;
    if (style && BACKGROUNDS.includes(style.background)) next.background = style.background;
    if (style && POSITIONS.includes(style.position)) next.position = style.position;
    return next;
  }

  function validCues(list) {
    if (!Array.isArray(list)) return [];
    const kept = [];
    for (const cue of list) {
      if (!cue || typeof cue.text !== "string" || !cue.text) continue;
      const start = Number(cue.start), end = Number(cue.end);
      if (!Number.isFinite(start) || !Number.isFinite(end) || end <= start || start < 0) continue;
      const copy = {start, end, text: cue.text.slice(0, MAX_CUE_TEXT)};
      if (cue.top) copy.top = true;
      kept.push(copy);
      if (kept.length >= MAX_CUES) break;
    }
    return sortCues(kept);
  }

  // Build one line's nodes: text, with <i>/<b> spans from the cleaned markup.
  function fill(doc, parent, line) {
    const stack = [parent];
    let i = 0;
    while (i < line.length) {
      const open = line.indexOf("<", i);
      const end = open < 0 ? line.length : open;
      if (end > i) stack[stack.length - 1].appendChild(doc.createTextNode(line.slice(i, end)));
      if (open < 0) break;
      const close = line.indexOf(">", open);
      const tag = close > open ? line.slice(open + 1, close) : "";
      if (tag === "i" || tag === "b") {
        const node = doc.createElement(tag);
        stack[stack.length - 1].appendChild(node);
        stack.push(node);
        i = close + 1;
      } else if ((tag === "/i" || tag === "/b") && stack.length > 1) {
        stack.pop();
        i = close + 1;
      } else if (close > open && (tag === "/i" || tag === "/b")) {
        i = close + 1;                           // a stray closing tag
      } else {
        stack[stack.length - 1].appendChild(doc.createTextNode("<"));
        i = open + 1;
      }
    }
  }

  // AVPlay reports the playhead twice a second (measured on the QN85D). Between reports the
  // renderer runs its own clock, at most this far past the last report, so cues land on time.
  const MAX_INTERPOLATION = 0.6;

  function createRenderer(host, options) {
    const opts = options || {};
    const doc = opts.document || host.ownerDocument;
    const win = doc.defaultView || root || {};
    const now = opts.now || (() => (win.performance && win.performance.now ? win.performance.now() : Date.now()));
    const later = opts.setTimeout || ((fn, ms) => win.setTimeout(fn, ms));
    const cancel = opts.clearTimeout || (id => win.clearTimeout(id));
    const box = doc.createElement("div");
    box.className = "tvs";
    box.setAttribute("aria-hidden", "true");
    const top = doc.createElement("div"), bottom = doc.createElement("div");
    top.className = "tvs-region tvs-top";
    bottom.className = "tvs-region tvs-bottom";
    box.appendChild(top);
    box.appendChild(bottom);
    host.appendChild(box);

    // `cues` holds ordinary lines; the few very long ones (a credit shown for the whole film)
    // live in `long`, so the backward overlap walk from the cursor stays short.
    let all = [], cues = [], long = [], reach = [], cursor = -1, shown = "", offset = 0, alignment = null;
    let base = null, at = 0, running = true, timer = 0, wallTimer = 0;
    let pushed = null, style = validStyle(opts.style), lifted = false, destroyed = false;
    // The direction a mixed line takes: the loaded file's (from its letters), else the track's language.
    // The file's is worked out only when a mixed line first needs it (null: not yet).
    let fileDirection = "", languageDirection = "";
    const baseDirection = () => {
      if (fileDirection === null) fileDirection = textDirection(all);
      return fileDirection || languageDirection;
    };

    function applyClass() {
      box.className = "tvs tvs-size-" + style.size + " tvs-bg-" + style.background + " tvs-pos-" + style.position +
        (lifted ? " is-lifted" : "");
    }
    applyClass();

    // reach[i] = the latest end among cues[0..i]; the walk back stops once nothing earlier can
    // still be showing. Ordinary cues last under LONG_CUE seconds, so it is a few steps.
    function index() {
      cues = [];
      long = [];
      for (const cue of all) {
        if (cue.end - cue.start > LONG_CUE && long.length < MAX_LONG) long.push(cue);
        else cues.push(cue);
      }
      reach = new Array(cues.length);
      let max = -Infinity;
      for (let i = 0; i < cues.length; i++) { max = Math.max(max, cues[i].end); reach[i] = max; }
      cursor = -1;
    }

    function locate(t) {
      // Playback mostly advances by small steps: try the cursor and its successor first.
      const n = cues.length;
      if (cursor >= 0 && cursor < n && cues[cursor].start <= t && (cursor + 1 >= n || cues[cursor + 1].start > t)) return cursor;
      if (cursor + 1 < n && cues[cursor + 1].start <= t && (cursor + 2 >= n || cues[cursor + 2].start > t)) return cursor + 1;
      return lastStartingBefore(cues, t);
    }

    // The media time now: the last report, plus elapsed time while playing (bounded).
    function position() {
      if (base === null) return null;
      if (!running) return base;
      return base + Math.min(MAX_INTERPOLATION, Math.max(0, (now() - at) / 1000));
    }

    // File time for a media time: the offset, and the stream sync's frame-rate map when it has one.
    function toFile(clock) {
      if (!alignment) return clock - offset;
      return (alignment.anchorOnlineMs + ((clock - offset) * 1000 - alignment.anchorVideoMs) * alignment.rate) / 1000;
    }
    function toMedia(t) {
      if (!alignment || !Number.isFinite(t)) return t + offset;
      return (alignment.anchorVideoMs + (t * 1000 - alignment.anchorOnlineMs) / alignment.rate) / 1000 + offset;
    }

    function render(active) {
      const key = active.map(cue => (cue.top ? "t" : "b") + cue.start + "|" + cue.text).join("\u0000");
      if (key === shown) return false;
      shown = key;
      top.textContent = "";
      bottom.textContent = "";
      // A line with the same words as one already drawn in the same place is drawn once (two
      // joined copies of a subtitle, or an embedded line repeated by a file line).
      const drawn = new Set();
      for (const cue of active) {
        const region = cue.top ? top : bottom;
        for (const line of cue.text.split("\n")) {
          const words = wordKey(line);
          if (words) {
            if (drawn.has((cue.top ? "t" : "b") + words)) continue;
            drawn.add((cue.top ? "t" : "b") + words);
          }
          const p = doc.createElement("p");
          p.className = "tvs-line";
          p.setAttribute("dir", lineDirection(line, baseDirection));
          const span = doc.createElement("span");
          fill(doc, span, line);
          p.appendChild(span);
          region.appendChild(p);
        }
      }
      return true;
    }

    // Show what belongs at media time `clock`. O(log n): cursor or binary search, then a
    // bounded walk back for overlaps, plus at most MAX_LONG long cues.
    function evaluate(clock) {
      const t = toFile(clock);
      const active = [];
      const k = locate(t);
      cursor = k;
      for (let j = k, steps = 0; j >= 0 && reach[j] > t && steps < MAX_WALK; j--, steps++) {
        if (cues[j].end > t) active.unshift(cues[j]);
      }
      for (const cue of long) if (cue.start <= t && cue.end > t) active.push(cue);
      if (active.length > MAX_VISIBLE) {
        active.sort((a, b) => a.start - b.start);
        active.splice(0, active.length - MAX_VISIBLE);   // keep the newest lines
      }
      if (pushed && pushed.until !== null && clock >= pushed.until) pushed = null;
      if (pushed && active.length < MAX_VISIBLE) active.push(pushed.cue);
      return render(active);
    }

    // The next media time at which the visible cues change, or Infinity.
    function nextChange(clock) {
      const t = toFile(clock);
      let next = Infinity;
      const following = cues[cursor + 1];
      if (following && following.start > t) next = following.start;
      for (let j = cursor, steps = 0; j >= 0 && reach[j] > t && steps < MAX_WALK; j--, steps++) {
        if (cues[j].end > t) next = Math.min(next, cues[j].end);
      }
      for (const cue of long) {
        if (cue.start > t) next = Math.min(next, cue.start);
        else if (cue.end > t) next = Math.min(next, cue.end);
      }
      next = toMedia(next);
      if (pushed && pushed.until !== null && pushed.until > clock) next = Math.min(next, pushed.until);
      return next;
    }

    // Wake for the next change if it falls before the playhead could run past our bound;
    // otherwise the next report from the player does the work.
    function schedule() {
      if (timer) { cancel(timer); timer = 0; }
      if (destroyed || !running || base === null) return;
      const clock = position();
      const next = nextChange(clock);
      if (!(next < base + MAX_INTERPOLATION)) return;
      const delay = Math.max(0, Math.ceil((next - clock) * 1000) + 5);
      timer = later(() => {
        timer = 0;
        if (destroyed) return;
        evaluate(position());
        schedule();
      }, delay);
    }

    function update() {
      const clock = position();
      const changed = clock === null ? render(pushed ? [pushed.cue] : []) : evaluate(clock);
      schedule();
      return changed;
    }

    function dropPushed() {
      pushed = null;
      if (wallTimer) { cancel(wallTimer); wallTimer = 0; }
    }

    const renderer = {
      load(list) {
        if (destroyed) return;
        all = validCues(list);
        fileDirection = null;
        index();
        shown = "\u0001";
        update();
      },
      clear() {
        if (destroyed) return;
        fileDirection = "";
        all = [];
        cues = [];
        long = [];
        reach = [];
        cursor = -1;
        dropPushed();
        update();
      },
      // A playhead report from the player (oncurrentplaytime), in seconds.
      tick(seconds) {
        if (destroyed || !Number.isFinite(seconds)) return false;
        base = seconds;
        at = now();
        return update();
      },
      // Playing vs paused/buffering: the clock only runs ahead of reports while playing.
      setPlaying(value) {
        if (destroyed) return;
        const playing = !!value;
        if (playing === running) return;
        if (!playing && base !== null) base = position();
        at = now();
        running = playing;
        update();
      },
      // A seek or tune: forget the embedded line and jump the clock.
      seek(seconds) {
        if (destroyed) return;
        dropPushed();
        cursor = -1;
        if (Number.isFinite(seconds)) { base = seconds; at = now(); }
        update();
      },
      // An embedded line from AVPlay's onsubtitlechange. AVPlay sends no "clear" event: a line
      // stays for its duration (seconds) unless the next one replaces it. Empty text clears.
      cue(text, duration) {
        if (destroyed) return;
        const value = typeof text === "string" ? cueText(text.split(/\r\n|\r|\n/)) : {text: ""};
        dropPushed();
        if (value.text) {
          const clock = position();
          const cue = {start: clock === null ? 0 : clock, end: Infinity, text: value.text};
          if (value.top) cue.top = true;
          const length = Number(duration);
          const timed = Number.isFinite(length) && length > 0;
          pushed = {cue, until: clock !== null && timed ? clock + length : null};
          if (clock === null && timed) {
            // No playhead yet: fall back to a wall-clock timer.
            wallTimer = later(() => { wallTimer = 0; if (!destroyed) { pushed = null; update(); } }, Math.ceil(length * 1000));
          }
        }
        update();
      },
      // The language of the lines to come (a built-in track's, a translation's): Arabic and Persian
      // lines that start with a Latin name still read right to left.
      setLanguage(tag) {
        const value = language(tag || "");
        const next = !value ? "" : RTL_LANGUAGES.test(value) ? "rtl" : "ltr";
        if (next === languageDirection || destroyed) return;
        languageDirection = next;
        shown = "\u0001";
        update();
      },
      // onsubtitlechange(duration, text, type, attributes): duration is a string of milliseconds;
      // type and attributes carry nothing usable on the QN85D.
      avplay(duration, text) {
        renderer.cue(text, Number(duration) / 1000);
      },
      setTVPaint(paint) {
        if (!box.style?.setProperty) return;
        for (const key of ["foreground","fill","edge"]) {
          const property = "--tvs-" + key;
          if (paint[key]) box.style.setProperty(property, paint[key]);
          else box.style.removeProperty(property);
        }
      },
      setStyle(next) {
        style = validStyle(next, style);
        if (!destroyed) applyClass();
        return Object.assign({}, style);
      },
      // Positive delays show subtitles later, as Samsung's setSubtitlePosition and Android do.
      setOffset(seconds) {
        const value = Number(seconds);
        offset = Number.isFinite(value) ? Math.max(-MAX_OFFSET, Math.min(MAX_OFFSET, value)) : 0;
        if (!destroyed) update();
        return offset;
      },
      // Stream sync: {anchorVideoMs, anchorOnlineMs, rate} maps media time to file time (the
      // offset still fine-tunes on top); null returns to the plain offset.
      setAlignment(value) {
        const valid = value && Number.isFinite(value.anchorVideoMs) && Number.isFinite(value.anchorOnlineMs) &&
          value.rate >= 0.9 && value.rate <= 1.1;
        alignment = valid ? {anchorVideoMs: value.anchorVideoMs, anchorOnlineMs: value.anchorOnlineMs, rate: value.rate} : null;
        if (!destroyed) update();
        return !!alignment;
      },
      // The file time shown now (null before the first playhead report).
      fileTime() {
        const clock = position();
        return clock === null ? null : toFile(clock);
      },
      // The file time for any media time (a scrub preview).
      fileTimeAt: clock => Number.isFinite(clock) ? toFile(clock) : null,
      lift(value) {
        lifted = !!value;
        if (!destroyed) applyClass();
      },
      visible() {
        return shown && shown !== "\u0001" ? shown.split("\u0000").map(key => key.slice(key.indexOf("|") + 1)) : [];
      },
      position,
      cues: () => all,
      destroy() {
        if (destroyed) return;
        destroyed = true;
        if (timer) cancel(timer);
        dropPushed();
        timer = 0;
        all = [];
        cues = [];
        long = [];
        reach = [];
        box.remove();
      }
    };
    return renderer;
  }

  // ---------------------------------------------------------------- direction

  // A line's direction. Lines in one script take it; a line mixing Latin and Arabic letters
  // ("FBI يراقبنا…", "Marty، أين كنت؟") takes the file's or the language's direction, and without
  // either the script with more letters (a tie: the first letter's, as dir=auto would).
  const RTL_LANGUAGES = /^(?:ar|fa|he|iw|ur|ps|ckb|sd|ug|yi|dv|ara|per|fas|heb|urd)(?:-|$)/;
  const RTL_LETTERS = /[\p{Script=Arabic}\p{Script=Hebrew}\p{Script=Syriac}\p{Script=Thaana}\p{Script=Nko}]/u;
  const LETTERS = /\p{L}/gu;
  function letterCounts(text) {
    let rtl = 0, ltr = 0, first = "";
    for (const letter of String(text).replace(/<[^>]+>/g, "").match(LETTERS) || []) {
      const right = RTL_LETTERS.test(letter);
      if (right) rtl++; else ltr++;
      if (!first) first = right ? "rtl" : "ltr";
    }
    return {rtl, ltr, first};
  }
  const RTL_ANY = new RegExp(RTL_LETTERS.source, "u"), LETTER_ANY = /\p{L}/u;
  // base: "rtl", "ltr", "" or a function giving one (asked only for a mixed line).
  function lineDirection(line, base) {
    // Most lines are in one Latin script: two tests, no per-letter walk.
    if (!RTL_ANY.test(line)) return LETTER_ANY.test(line) ? "ltr" : "auto";
    const {rtl, ltr, first} = letterCounts(line);
    if (!rtl && !ltr) return "auto";
    if (!rtl) return "ltr";
    if (!ltr) return "rtl";
    const given = typeof base === "function" ? base() : base;
    if (given) return given;
    return rtl > ltr ? "rtl" : ltr > rtl ? "ltr" : first;
  }
  // A file's direction from its first few hundred lines' letters, or "" when it has none.
  function textDirection(list) {
    let rtl = 0, ltr = 0;
    for (const cue of list.slice(0, 300)) {
      const counts = letterCounts(cue.text);
      rtl += counts.rtl;
      ltr += counts.ltr;
    }
    return !rtl && !ltr ? "" : rtl > ltr ? "rtl" : "ltr";
  }

  function wordKey(line) {
    return line.replace(/<[^>]+>/g, "").toLowerCase().replace(/[^\p{L}\p{N}]+/gu, "");
  }

  // A name for an AVPlay TEXT track. On the QN85D `track_lang` is empty for MKV tracks, so the
  // caller passes a language learned elsewhere (catalog observations) or gets "Subtitle N".
  function trackLabel(index, lang, uiLanguage) {
    const tag = language(lang);
    if (tag) {
      try {
        const names = new Intl.DisplayNames([uiLanguage || "en"], {type: "language"});
        const name = names.of(tag);
        if (name && name.toLowerCase() !== tag) return name;
      } catch (_) { /* Fall through to the code. */ }
      return tag;
    }
    return "Subtitle " + (Number(index) + 1);
  }

  // ---------------------------------------------------------------- preferences

  const PREFERENCE_KEY = "openiptv.tv.subtitles.v1";
  const MAX_VIEWERS = 16;
  const MAX_SERIES = 60;
  const languagePattern = /^[a-z0-9]{1,8}(?:-[a-z0-9]{1,8})*$/;
  const viewerPattern = /^[A-Za-z0-9._:/-]{1,128}$/;
  const seriesPattern = /^[A-Za-z0-9._:-]{1,128}$/;

  function language(value) {
    if (typeof value !== "string") return "";
    const tag = value.trim().replace(/_/g, "-").toLowerCase();
    return tag.length <= 35 && languagePattern.test(tag) ? tag : "";
  }

  function record(row) {
    if (!row || typeof row.viewer !== "string" || !viewerPattern.test(row.viewer)) return null;
    const series = {};
    if (row.series && typeof row.series === "object") {
      for (const [key, value] of Object.entries(row.series).slice(0, MAX_SERIES)) {
        const lang = value === "off" ? "off" : language(value);
        if (seriesPattern.test(key) && lang) series[key] = lang;
      }
    }
    const style = validStyle(row.style);
    // Older records always stored a full style, even if only a language was chosen.
    const overrides = Object.keys(DEFAULT_STYLE).filter(k => Array.isArray(row.overrides) ?
      row.overrides.includes(k) : style[k] !== DEFAULT_STYLE[k]);
    // Series whose viewer picked the hearing-impaired (SDH) version of their language.
    const sdh = Array.isArray(row.sdh) ? row.sdh.filter(key => typeof key === "string" && series[key] && series[key] !== "off").slice(0, MAX_SERIES) : [];
    return {viewer: row.viewer, style, overrides, language: language(row.language),
      enabled: row.enabled !== false, chosen: row.chosen === true || !!row.language || row.enabled === false, series, sdh,
      // Online help (signed in): find a file when the video lacks the language; prepare the next episode.
      online: row.online !== false, prepare: row.prepare !== false};
  }

  function preferences(storage, viewerKey) {
    const viewer = typeof viewerKey === "string" && viewerPattern.test(viewerKey) ? viewerKey : "device";
    let memory = null, lastRaw = null, lastRows = [];
    // Parsed again only when the stored text changed (Settings writes through its own instance).
    function readAll() {
      if (memory) return memory;
      try {
        const raw = storage && storage.getItem(PREFERENCE_KEY);
        if (raw === lastRaw) return lastRows.map(row => Object.assign({}, row, {style: Object.assign({}, row.style),
          series: Object.assign({}, row.series), overrides: row.overrides.slice(), sdh: row.sdh.slice()}));
        lastRaw = raw;
        lastRows = [];
        if (!raw || raw.length > 16384) return [];
        const rows = JSON.parse(raw);
        lastRows = Array.isArray(rows) ? rows.map(record).filter(Boolean).slice(0, MAX_VIEWERS) : [];
        return readAll();
      } catch (_) { lastRaw = null; lastRows = []; return []; }
    }
    function current() {
      return readAll().find(row => row.viewer === viewer) ||
        {viewer, style: Object.assign({}, DEFAULT_STYLE), overrides:[], language: "", enabled: true, series: {}, sdh: [], online: true, prepare: true};
    }
    function write(next) {
      const rows = [next].concat(readAll().filter(row => row.viewer !== viewer)).slice(0, MAX_VIEWERS);
      try { storage.setItem(PREFERENCE_KEY, JSON.stringify(rows)); memory = null; }
      catch (_) { memory = rows; }                 // keep working for this session
      return snapshot(next);
    }
    function snapshot(row) {
      return {style: Object.assign({}, row.style), language: row.language, enabled: row.enabled,
        online: row.online !== false, prepare: row.prepare !== false};
    }
    return {
      get: () => snapshot(current()),
      hasChoice: () => !!current().chosen,
      followTVStyle() { const row = current(); row.overrides = []; return write(row); },
      styleOverrides: () => [...current().overrides],
      setStyle(style) {
        const row = current();
        row.style = validStyle(style, row.style);
        row.overrides = [...new Set(row.overrides.concat(Object.keys(DEFAULT_STYLE).filter(k => row.style[k] === style[k])))];
        return write(row);
      },
      setLanguage(value) {
        const row = current();
        row.language = language(value);
        return write(row);
      },
      setEnabled(value) {
        const row = current();
        row.enabled = !!value;
        row.chosen = true;
        return write(row);
      },
      setOnline(value) { const row = current(); row.online = !!value; return write(row); },
      setPrepare(value) { const row = current(); row.prepare = !!value; return write(row); },
      // The language last chosen for a series ("off" when turned off), or "".
      seriesLanguage(seriesId) {
        return typeof seriesId === "string" && seriesPattern.test(seriesId) ? current().series[seriesId] || "" : "";
      },
      seriesSdh(seriesId) {
        return typeof seriesId === "string" && current().sdh.includes(seriesId);
      },
      rememberSeries(seriesId, value, sdh = false) {
        if (typeof seriesId !== "string" || !seriesPattern.test(seriesId)) return snapshot(current());
        const row = current();
        const lang = value === "off" ? "off" : language(value);
        const series = {};
        if (lang) series[seriesId] = lang;
        for (const [key, saved] of Object.entries(row.series)) {
          if (key !== seriesId && Object.keys(series).length < MAX_SERIES) series[key] = saved;
        }
        row.series = series;
        row.sdh = (sdh && lang && lang !== "off" ? [seriesId] : []).concat(row.sdh.filter(key => key !== seriesId && series[key]));
        return write(row);
      }
    };
  }

  const api = {parseSrt, tvStyle, createRenderer, preferences, nearest, lastStartingBefore, language, trackLabel, lineDirection,
    SIZES, BACKGROUNDS, POSITIONS, DEFAULT_STYLE};
  if (typeof module !== "undefined" && module.exports) module.exports = api;
  if (root) root.TVSubtitles = api;
})(typeof window !== "undefined" ? window : globalThis);
