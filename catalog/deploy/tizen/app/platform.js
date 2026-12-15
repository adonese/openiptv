/* Optional TV APIs. A missing privilege, unsupported callback or desktop browser
 * leaves the ordinary widget controls available. */
(function (root) {
  "use strict";
  function menuValue(win, name) {
    try {
      const info = win.webapis?.tvinfo, key = info?.TvInfoMenuKey[name];
      return key == null ? null : info.getMenuValue(key);
    } catch (_) { return null; }
  }

  function accessibility(win, changed) {
    const doc = win.document, watches = [];
    const status = doc.createElement("div");
    status.className = "lib-visually-hidden";
    status.setAttribute("aria-live", "polite");
    status.setAttribute("aria-atomic", "true");
    doc.body.appendChild(status);
    let guide = false, observer, timer, previous = "", listening = false;
    function label(node) {
      const id = node.getAttribute("aria-activedescendant");
      if (id) {
        node = doc.getElementById(id) || node;
        if (node.querySelector("strong")) return node.querySelector("strong").textContent.trim();
      }
      return (node.querySelector(".lib-card-title")?.textContent || node.getAttribute("aria-label") || node.textContent || "")
        .trim().replace(/\s+/g, " ").slice(0, 180);
    }
    function focus() {
      observer?.disconnect();
      observer = null;
      win.clearTimeout(timer);
      const node = doc.activeElement;
      if (!guide || doc.hidden || !node?.matches(".lib-card,[aria-activedescendant],[role=listbox]")) return;
      // Ordinary focus is spoken by the TV. A virtual cursor or a rebound card
      // can change the selected title without generating another focus event.
      previous = label(node);
      observer = new win.MutationObserver(() => {
        win.clearTimeout(timer);
        timer = win.setTimeout(() => {
          if (!guide || doc.hidden || doc.activeElement !== node) return;
          const next = label(node);
          if (next && next !== previous) status.textContent = next;
          previous = next;
        }, 100);
      });
      observer.observe(node, {subtree:true, childList:true, characterData:true, attributes:true,
        attributeFilter:["aria-activedescendant","aria-label","data-lib-key"]});
    }
    function refresh() {
      if (!listening || doc.hidden) return;
      const on = key => [true, 1, "1", "ON"].includes(menuValue(win, key));
      doc.documentElement.classList.toggle("tv-high-contrast", on("ACCESSIBILITY_HIGH_CONTRAST"));
      guide = on("VOICE_GUIDE_KEY");
      if (!guide) status.textContent = "";
      focus();
      changed();
    }
    function watch(info, add, remove, key) {
      if (key == null) return;
      try {
        const id = info[add](key, refresh);
        watches.push(() => info[remove](id));
      } catch (_) {}
    }
    function resume() {
      if (!listening) {
        listening = true;
        const info = win.webapis?.tvinfo;
        for (const name of ["VOICE_GUIDE_KEY","ACCESSIBILITY_HIGH_CONTRAST","PRIMARY_AUDIO_LANGUAGE_KEY"]) {
          watch(info, "addCaptionChangeListener", "removeCaptionChangeListener", info?.TvInfoMenuKey?.[name]);
        }
        for (const name of ["ONOFF","FONT_SIZE","FONT_COLOR","FONT_OPACITY","BG_COLOR","BG_OPACITY","EDGE_TYPE","EDGE_COLOR"]) {
          watch(win.tizen?.tvinfo, "addCaptionValueChangeListener", "removeCaptionValueChangeListener", "CAPTION_" + name + "_KEY");
        }
      }
      refresh();
    }
    function suspend() {
      listening = false;
      for (const remove of watches.splice(0)) { try { remove(); } catch (_) {} }
      observer?.disconnect();
      observer = null;
      win.clearTimeout(timer);
      guide = false;
      status.textContent = "";
    }
    doc.addEventListener("focusin", focus);
    return {resume, suspend};
  }

  function visibleItems(root, view, key) {
    const doc = root.ownerDocument, win = doc.defaultView;
    const screen = {left:0, top:0, right:win.innerWidth, bottom:win.innerHeight};
    const clips = new Map([[doc.documentElement, screen]]);
    function clip(node) {
      if (clips.has(node)) return clips.get(node);
      const parent = clip(node.parentElement);
      const css = win.getComputedStyle(node);
      let bounds = parent;
      if (css.overflowX !== "visible" || css.overflowY !== "visible") {
        const r = node.getBoundingClientRect();
        bounds = {
          left:css.overflowX === "visible" ? parent.left : Math.max(parent.left,r.left),
          right:css.overflowX === "visible" ? parent.right : Math.min(parent.right,r.right),
          top:css.overflowY === "visible" ? parent.top : Math.max(parent.top,r.top),
          bottom:css.overflowY === "visible" ? parent.bottom : Math.min(parent.bottom,r.bottom)
        };
      }
      clips.set(node, bounds);
      return bounds;
    }
    const rows = [];
    const selector = key ? "button[data-lib-key=" + win.CSS.escape(key) + "]" :
      "button.lib-card,button.lib-episode-play,button.sports-row";
    for (const node of root.querySelectorAll(selector)) {
      if (node.disabled || node.closest("[hidden],[inert],[aria-hidden=true]")) continue;
      const r = node.getBoundingClientRect(), c = clip(node.parentElement);
      const left = Math.max(r.left,c.left), right = Math.min(r.right,c.right);
      const top = Math.max(r.top,c.top), bottom = Math.min(r.bottom,c.bottom);
      if (right-left < 1 || bottom-top < 1 || !node.contains(doc.elementFromPoint((left+right)/2,(top+bottom)/2))) continue;
      const title = (node.querySelector(".lib-card-title,.lib-genre-name,strong")?.textContent ||
        node.getAttribute("aria-label") || node.tvItem?.title || node.textContent).trim().slice(0,180);
      if (!title || !node.dataset.libKey) continue;
      const alias = node.tvItem?.title;
      rows.push({view, node, key:node.dataset.libKey, binding:[node.tvItem?.kind, node.tvItem?.id, title].join("/"),
        title, aliases:alias && alias !== title ? [alias.slice(0,180)] : [], focused:node === doc.activeElement,
        group:node.closest(".lib-track")?.dataset.scrollKey || "",
        left:r.left, top:(r.top + r.bottom - node.offsetHeight) / 2});
    }
    rows.sort((a,b) => a.top - b.top);
    let y = 0, lastTop = -Infinity;
    for (const row of rows) {
      if (row.top - lastTop > 4) { y++; lastTop = row.top; }
      row.y = y;
    }
    rows.sort((a,b) => a.y - b.y || a.left - b.left);
    for (let i = 0; i < rows.length; i++) rows[i].x = rows[i].y === rows[i-1]?.y ? rows[i-1].x + 1 : 1;
    return rows;
  }

  function voice(api, {state, items, playback}) {
    let offered = null;
    const normalize = s => s.trim().normalize("NFKC").toLocaleLowerCase();
    function visible(key) { return ["Home","List","Search"].includes(state()) ? items(key) : []; }
    function select(which) {
      const rows = offered ? null : visible();
      const choices = offered || rows;
      offered = null;
      let wanted;
      if (typeof which === "string" && which.trim()) {
        const found = choices.filter(row => [row.title, ...row.aliases].some(t => normalize(t) === normalize(which)));
        wanted = found.length === 1 ? found[0] : found.find(row => row.focused);
        if (!wanted && found.length > 1) {
          const shelf = choices.find(row => row.focused)?.group;
          const local = found.filter(row => shelf && row.group === shelf);
          if (local.length === 1) wanted = local[0];
        }
      } else if (Number.isInteger(which)) {
        wanted = which === 0 ? choices.find(row => row.focused) : which === -1 ? choices.at(-1) : which > 0 && choices[which-1];
      }
      const row = wanted && (rows || visible(wanted.key)).find(r => r.key === wanted.key && r.binding === wanted.binding && r.view === wanted.view);
      if (!row) return false;
      if (!row.focused) {
        row.node.focus({preventScroll:true});
        if (!visible(wanted.key).some(r => r.node === row.node && r.binding === wanted.binding && r.view === wanted.view)) return false;
      }
      row.node.click();
      return true;
    }
    const callbacks = {
      onupdatestate:state, onplay:() => playback("play"), onpause:() => playback("pause"),
      onchangenexttrack:() => playback("next"), onchangeprevioustrack:() => playback("previous"),
      onselection:select
    };
    if (typeof api?.buildVoiceInteractionContentContextItem === "function" && typeof api.buildVoiceInteractionContentContextResponse === "function") {
      callbacks.ontitleselection = select;
      callbacks.onrequestcontentcontext = () => {
        // Keep only bindings for the duration of the utterance, never detached DOM nodes.
        offered = visible().map(({node, ...row}) => row);
        try {
          return api.buildVoiceInteractionContentContextResponse(offered.map(row =>
            api.buildVoiceInteractionContentContextItem(row.x, row.y, row.title, row.aliases, row.focused)));
        } catch (_) { offered = []; return ""; }
      };
    }
    try {
      try { api.setCallback(callbacks); }
      catch (error) {
        if (!callbacks.ontitleselection || !["NotSupportedError","TypeMismatchError"].includes(error.name)) return null;
        delete callbacks.ontitleselection;
        delete callbacks.onrequestcontentcontext;
        api.setCallback(callbacks);
      }
      api.listen();
    } catch (_) { return null; }
    return {invalidate() { if (offered) offered = []; }};
  }

  const api = {menuValue, accessibility, visibleItems, voice};
  if (typeof module !== "undefined" && module.exports) module.exports = api;
  if (root) root.TVPlatform = api;
})(typeof window === "undefined" ? null : window);
