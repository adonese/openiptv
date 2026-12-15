// Ambient screen: after a few idle minutes on the menus, the TV shows the viewer's
// own picks full-bleed with why they were chosen and a large clock. Any key wakes
// it without acting; OK opens the title on screen.
// Built for software raster: two image layers, one opacity crossfade per slide,
// no blur, no shadows, no continuous animation.
(function () {
  "use strict";

  const KEY = "openiptv.tv.ambient.v1";
  const CHOICES = [0, 2, 5, 10, 15];
  const SLIDE_MS = 40000;
  const OK = 13, BACK = 10009;

  function minutes(storage) {
    try {
      const raw = storage.getItem(KEY);
      const value = raw === null ? NaN : Number(raw);
      return CHOICES.includes(value) ? value : 5;
    } catch (_) { return 5; }
  }

  function setMinutes(storage, value) {
    if (!CHOICES.includes(value)) return;
    try { storage.setItem(KEY, String(value)); } catch (_) { /* The default stays. */ }
  }

  function label(value) {
    return value ? "After " + value + " minutes" : "Off";
  }

  // TMDB images are served by size; ask for a TV-sized backdrop instead of the original.
  function sized(url) {
    return /^https:\/\/image\.tmdb\.org\/t\/p\/(?:original|w\d+)\//.test(url) ? url.replace(/\/t\/p\/(?:original|w\d+)\//, "/t/p/w1280/") : url;
  }

  function shuffle(rows) {
    for (let i = rows.length - 1; i > 0; i--) {
      const j = Math.floor(Math.random() * (i + 1));
      [rows[i], rows[j]] = [rows[j], rows[i]];
    }
    return rows;
  }

  function create(options) {
    const doc = options.document || document, win = options.window || window, storage = options.storage || win.localStorage;
    const now = options.now || (() => new Date());
    const host = doc.createElement("section");
    host.id = "ambient";
    host.hidden = true;
    host.setAttribute("aria-label", "Ambient screen");
    const layers = [doc.createElement("img"), doc.createElement("img")];
    layers.forEach(img => { img.className = "ambient-art"; img.alt = ""; img.decoding = "async"; });
    const scrim = doc.createElement("div");
    scrim.className = "ambient-scrim";
    const clock = doc.createElement("div");
    clock.className = "ambient-clock";
    const time = doc.createElement("p"), date = doc.createElement("p");
    time.className = "ambient-time";
    date.className = "ambient-date";
    clock.append(time, date);
    const copy = doc.createElement("div");
    copy.className = "ambient-copy";
    const reason = doc.createElement("p"), title = doc.createElement("h2"), hint = doc.createElement("p");
    reason.className = "ambient-reason";
    title.className = "ambient-title";
    title.dir = "auto";
    hint.className = "ambient-hint";
    copy.append(reason, title, hint);
    host.append(layers[0], layers[1], scrim, clock, copy);
    (options.root || doc.body).appendChild(host);

    const timeFormat = new Intl.DateTimeFormat(undefined, {hour: "numeric", minute: "2-digit"});
    const dateFormat = new Intl.DateTimeFormat(undefined, {weekday: "long", day: "numeric", month: "long"});
    let idleTimer = 0, slideTimer = 0, clockTimer = 0, front = 0, slides = [], index = -1, current = null, token = 0, side = 0;

    function tick() {
      const at = now();
      // One clock rule across the app: the TV's 12/24-hour setting (format.js).
      time.textContent = win.TVFormat && win.TVFormat.time ? win.TVFormat.time(at) : timeFormat.format(at);
      date.textContent = dateFormat.format(at);
      clearTimeout(clockTimer);
      clockTimer = setTimeout(tick, 60000 - at.getSeconds() * 1000 - at.getMilliseconds() + 50);
    }

    function arm() {
      clearTimeout(idleTimer);
      const wait = minutes(storage);
      if (!wait || !host.hidden) return;
      idleTimer = setTimeout(() => {
        if (doc.hidden || (options.busy && options.busy())) { arm(); return; }
        show();
      }, wait * 60000);
    }

    async function show() {
      const mine = ++token;
      host.hidden = false;
      host.classList.remove("has-art");
      copy.hidden = true;
      tick();
      let rows = [];
      try { rows = (await (options.items ? options.items() : [])) || []; } catch (_) { rows = []; }
      if (mine !== token || host.hidden) return;
      const seen = new Set();
      slides = shuffle(rows.filter(item => {
        const art = item && (item.backdrop || "");
        if (!/^https?:\/\//i.test(art) || seen.has(art)) return false;
        seen.add(art);
        return true;
      })).slice(0, 24);
      index = -1;
      next();
    }

    function next() {
      clearTimeout(slideTimer);
      if (host.hidden || !slides.length) return;
      index = (index + 1) % slides.length;
      const item = slides[index], mine = token;
      const layer = layers[1 - front];
      layer.onload = () => {
        if (mine !== token || host.hidden) return;
        // Decode before the swap so the crossfade never waits on the raster.
        const ready = layer.decode ? layer.decode().catch(() => {}) : Promise.resolve();
        ready.then(() => {
          if (mine !== token || host.hidden) return;
          layers[front].classList.remove("is-front");
          layer.classList.add("is-front");
          front = 1 - front;
          current = item;
          reason.textContent = item.reason || "From your library";
          title.textContent = item.displayTitle || item.title || "";
          hint.textContent = "OK · Open";
          // Alternate corners so nothing sits in one place for hours.
          side = 1 - side;
          copy.classList.toggle("is-right", side === 1);
          copy.hidden = false;
          host.classList.add("has-art");
          slideTimer = setTimeout(next, SLIDE_MS);
        });
      };
      layer.onerror = () => {
        if (mine !== token || host.hidden) return;
        slides.splice(index, 1);
        index--;
        slideTimer = setTimeout(next, 0);
      };
      layer.src = sized(item.backdrop);
    }

    function hide() {
      token++;
      host.hidden = true;
      clearTimeout(slideTimer);
      clearTimeout(clockTimer);
      layers.forEach(img => { img.onload = img.onerror = null; img.classList.remove("is-front"); img.removeAttribute("src"); });
      current = null;
      slides = [];
      arm();
    }

    // Capture phase: a key that wakes the screen must not also move focus or play.
    function onKey(event, key) {
      if (host.hidden) { arm(); return; }
      event.preventDefault();
      event.stopImmediatePropagation();
      if (event.repeat) return;
      const item = current, code = event.keyCode;
      hide();
      if ((key === "Enter" || code === OK) && item && options.open) options.open(item);
      else if (key === "Back" || code === BACK) { /* Back only wakes. */ }
    }

    function onVisibility() {
      if (doc.hidden) { if (!host.hidden) hide(); clearTimeout(idleTimer); }
      else arm();
    }

    const release = win.TVNative?.input?.listen("ambient", onKey);
    if (!release) win.addEventListener("keydown", onKey, true);
    doc.addEventListener("pointerdown", arm, true);
    doc.addEventListener("visibilitychange", onVisibility);
    arm();

    return {
      minutes: () => minutes(storage),
      // Cycles Off → 2 → 5 → 10 → 15 minutes and returns the new label.
      cycle() {
        const at = CHOICES.indexOf(minutes(storage));
        setMinutes(storage, CHOICES[(at + 1) % CHOICES.length]);
        arm();
        return label(minutes(storage));
      },
      label: () => label(minutes(storage)),
      show, hide, isOpen: () => !host.hidden, poke: arm,
      destroy() {
        token++;
        clearTimeout(idleTimer); clearTimeout(slideTimer); clearTimeout(clockTimer);
        if (release) release(); else win.removeEventListener("keydown", onKey, true);
        doc.removeEventListener("pointerdown", arm, true);
        doc.removeEventListener("visibilitychange", onVisibility);
        host.remove();
      }
    };
  }

  const api = {create, minutes, label, KEY};
  if (typeof window !== "undefined") window.TVAmbient = api;
  if (typeof module !== "undefined") module.exports = api;
}());
