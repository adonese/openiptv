// Shared components (ux-system, D8): one button family, one empty/loading/error state,
// one toast, one dialog/sheet panel over a .9 scrim, and the badge rule (D4). Markup only;
// the look is the "Components" block in launch.css. Flat fills, no blur, no shadows.
window.TVUI = (function () {
  "use strict";
  const NS = "http://www.w3.org/2000/svg";
  // 24×24 outline icons, stroked in currentColor so a focused control's ink colours them.
  const ICONS = {
    star: "M12 3.5l2.6 5.4 5.9.8-4.3 4.1 1 5.8-5.2-2.8-5.2 2.8 1-5.8-4.3-4.1 5.9-.8z",
    play: "M12 21a9 9 0 1 0 0-18 9 9 0 0 0 0 18zM10 8.5v7l5.5-3.5z",
    pause: "M12 21a9 9 0 1 0 0-18 9 9 0 0 0 0 18zM10 9v6M14 9v6",
    replay: "M4 10a8.3 8.3 0 1 1 1 7M4 4v6h6",
    next: "M5 5v14l11-7zM19 5v14",
    episodes: "M3 10h18v10H3zM5 6.5h14M8 3h8",
    captions: "M4 4.5h16a2 2 0 0 1 2 2v11a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2v-11a2 2 0 0 1 2-2ZM6 11h3m4 0h5M6 15h6m4 0h2",
    guide: "M3 5h18v14H3zM3 12h18M9 5v7m6 0v7",
    broadcast: "M12 12h.01M8.5 8.5a5 5 0 0 0 0 7M15.5 8.5a5 5 0 0 1 0 7M5 5a10 10 0 0 0 0 14M19 5a10 10 0 0 1 0 14",
    more: "M4 12a1 1 0 1 0 2 0 1 1 0 1 0-2 0M11 12a1 1 0 1 0 2 0 1 1 0 1 0-2 0M18 12a1 1 0 1 0 2 0 1 1 0 1 0-2 0",
    alert: "M12 3.5 2.5 20h19zM12 10v4.5M12 17.3v.2",
    offline: "M3 3l18 18M8.5 16.4a5 5 0 0 1 7 0M5 12.9a10 10 0 0 1 4-2.4M19 12.9a10 10 0 0 0-3.3-2.2M2 9.4a15 15 0 0 1 4.4-2.8M22 9.4A15 15 0 0 0 11 5.1M12 20h.01",
    search: "M10.5 17a6.5 6.5 0 1 0 0-13 6.5 6.5 0 0 0 0 13zM15.2 15.2 20.5 20.5",
    check: "M5 12.5l4.5 4.5L19 7.5",
    tv: "M3.5 7h17v11h-17zM8 3.5l4 3.5 4-3.5",
    info: "M12 21a9 9 0 1 0 0-18 9 9 0 0 0 0 18zM12 11v5.5M12 7.7v.2",
    clock: "M12 21a9 9 0 1 0 0-18 9 9 0 0 0 0 18zM12 7v5l3.5 2"
  };
  function el(tag, className, text) {
    const node = document.createElement(tag);
    if (className) node.className = className;
    if (text != null) node.textContent = text;
    return node;
  }
  function icon(name, className = "ui-icon") {
    const svg = document.createElementNS(NS, "svg"), path = document.createElementNS(NS, "path");
    svg.setAttribute("viewBox", "0 0 24 24");
    svg.setAttribute("width", "24");
    svg.setAttribute("height", "24");
    svg.setAttribute("aria-hidden", "true");
    svg.setAttribute("class", className);
    path.setAttribute("d", ICONS[name] || ICONS.info);
    svg.appendChild(path);
    return svg;
  }
  // kind: "primary" (mint at rest), "secondary" (default), "danger" (one-way actions), "quiet" (over art).
  function button(label, {kind = "secondary", icon: glyph, onSelect, key} = {}) {
    const node = el("button", "ui-button" + (kind === "secondary" ? "" : " is-" + kind));
    node.type = "button";
    if (glyph) node.appendChild(icon(glyph));
    node.appendChild(el("span", "", label));
    if (key) node.dataset.libKey = key;
    if (onSelect) node.addEventListener("click", onSelect);
    return node;
  }
  // Empty, loading and error states: icon, headline, one sentence, one focusable primary action
  // (+ an optional secondary), centred in the content area. Loading has no action and no motion.
  function state({kind = "empty", icon: glyph, title, text, action, secondary} = {}) {
    const box = el("div", "ui-state is-" + kind);
    box.setAttribute("role", kind === "error" ? "alert" : "status");
    box.appendChild(icon(glyph || (kind === "error" ? "alert" : kind === "loading" ? "clock" : "info"), "ui-state-icon"));
    if (title) box.appendChild(el("h2", "ui-state-title", title));
    if (text) box.appendChild(el("p", "ui-state-text", text));
    if (action || secondary) {
      const row = el("div", "ui-state-actions");
      if (action) row.appendChild(button(action.label, {kind: "primary", onSelect: action.onSelect, key: action.key}));
      if (secondary) row.appendChild(button(secondary.label, {onSelect: secondary.onSelect, key: secondary.key}));
      box.appendChild(row);
    }
    return box;
  }
  // One toast: bottom centre, an optional icon, the confirmation, an optional muted second line.
  let toastTimer = 0;
  function toast(text, {icon: glyph, hint, ms = 6000} = {}) {
    let box = document.getElementById("device-notice");
    if (!box) {
      box = el("div");
      box.id = "device-notice";
      box.setAttribute("role", "status");
      document.body.appendChild(box);
    }
    box.className = "ui-toast";
    box.textContent = "";
    if (glyph) box.appendChild(icon(glyph, "ui-toast-icon"));
    const copy = el("span", "ui-toast-copy");
    copy.appendChild(el("span", "ui-toast-text", text));
    if (hint) copy.appendChild(el("span", "ui-toast-hint", hint));
    box.appendChild(copy);
    box.hidden = false;
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => { box.hidden = true; }, ms);
    return box;
  }
  // One dialog: a panel (ink-2, 20 px radius) over a .9 scrim, title + one sentence (or a body
  // node) + actions. side:true is the right-hand sheet for lists (Versions, tracks, options).
  // Focus starts on actions[initial] (put the safe choice first); Back closes with null.
  let seq = 0;
  function dialog({title, body, actions = [], opener, onClose, side = false, initial = 0} = {}) {
    const TVFocus = window.TVFocus;
    const scrim = el("div", "ui-scrim" + (side ? " is-side" : ""));
    const panel = el("section", "ui-panel" + (side ? " is-side" : ""));
    panel.setAttribute("role", "dialog");
    panel.setAttribute("aria-modal", "true");
    if (title) {
      const heading = el("h2", "ui-panel-title", title);
      heading.id = "ui-panel-title-" + (++seq);
      panel.setAttribute("aria-labelledby", heading.id);
      panel.appendChild(heading);
    }
    if (body) panel.appendChild(typeof body === "string" ? el("p", "ui-panel-body", body) : body);
    const row = el("div", "ui-panel-actions");
    let done = false, release;
    function close(result = null) {
      if (done) return;
      done = true;
      scrim.remove();
      release?.();
      if (opener?.isConnected) { if (TVFocus) TVFocus.focus(opener); else opener.focus(); }
      onClose?.(result);
    }
    const buttons = actions.map((action, index) => {
      const node = button(action.label, {kind: action.kind, icon: action.icon, key: action.key, onSelect: () => {
        if (action.close !== false) close(action.value ?? index);
        action.onSelect?.();
      }});
      row.appendChild(node);
      return node;
    });
    if (buttons.length) panel.appendChild(row);
    scrim.appendChild(panel);
    document.body.appendChild(scrim);
    release = TVFocus?.ownDialog(scrim, () => close(null));
    const first = buttons[initial] || panel.querySelector("button");
    if (first) { if (TVFocus) TVFocus.focus(first); else first.focus(); }
    return {scrim, panel, actions: row, close};
  }
  // D4: at most two badges per card, and only ones that tell siblings apart (LIVE, NEW, 4K among HD).
  // Never a country, language, copy count or favourite mark. kind: "live" | "new" | undefined.
  function badges(list, max = 2) {
    const group = document.createDocumentFragment();
    for (const entry of (list || []).filter(Boolean).slice(0, max)) {
      const spec = typeof entry === "string" ? {label: entry} : entry;
      group.appendChild(el("span", "ui-badge" + (spec.kind ? " is-" + spec.kind : ""), spec.label));
    }
    return group;
  }
  // True when a value differs across a set of siblings: show a quality badge only then.
  function varies(items, valueOf) {
    return new Set((items || []).map(valueOf).filter(Boolean)).size > 1;
  }
  // D7: a channel logo that is light on a transparent ground, or that brings its own opaque background,
  // sits straight on the dark tile (.no-plate); a dark logo on transparency keeps the small light plate.
  // One 12×12 sample per logo URL, in idle time; a logo whose pixels can't be read (cross-origin) keeps the plate.
  const tones = new Map();
  function logoTone(img) {
    const src = img.currentSrc || img.src;
    if (tones.has(src)) return tones.get(src);
    let tone = null;
    try {
      const size = 12, canvas = document.createElement("canvas");
      canvas.width = canvas.height = size;
      const g = canvas.getContext("2d", {willReadFrequently: true});
      g.drawImage(img, 0, 0, size, size);
      const data = g.getImageData(0, 0, size, size).data;
      let clear = 0, solid = 0, light = 0;
      for (let i = 0; i < data.length; i += 4) {
        if (data[i + 3] < 40) { clear++; continue; }
        if (data[i + 3] < 200) continue;
        solid++;
        light += (.2126 * data[i] + .7152 * data[i + 1] + .0722 * data[i + 2]) / 255;
      }
      // "opaque": the logo brings its own background, which is its plate.
      tone = clear < size * size * .04 ? "opaque" : clear > size * size * .2 && solid && light / solid > .62 ? "light" : "dark";
    } catch (_) { tone = null; }
    if (tones.size > 500) tones.clear();
    tones.set(src, tone);
    return tone;
  }
  function markLogo(img) {
    const art = img.parentElement;
    if (!art || !art.classList.contains("lib-art-live")) return;
    const run = () => { if (img.isConnected && /^(light|opaque)$/.test(logoTone(img) || "")) art.classList.add("no-plate"); };
    if (window.requestIdleCallback) requestIdleCallback(run, {timeout: 1500}); else setTimeout(run, 200);
  }
  return {icon, button, state, toast, dialog, badges, varies, logoTone, markLogo};
}());
