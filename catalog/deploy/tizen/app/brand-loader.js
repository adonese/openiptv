/* The OpenIPTV mark while something loads: the launch splash, a profile switch, a title opened
 * from Smart Hub, Details and the player's resume cover. index.html carries the markup and the
 * CSS, so the splash is in the first paint. All motion is CSS transform/opacity on a few small
 * layers, which the compositor keeps running while this thread is busy. This file only adds and
 * removes reasons. The splash detaches after the fade and is rebuilt for the next wait. */
(function (root) {
  "use strict";
  const EXIT_MS = 340;     // .bl-out in launch.css, plus a frame
  const GUARD_MS = 30000;  // a launch or profile wait never strands the viewer behind the mark
  const GUARDED = ["startup", "profile"];
  const BREATH_MS = 2800;  // index.html bl-breathe

  // The mark without the splash: the ring, two sweeping covers and the light (index.html .bl-mark).
  function mark(doc, still) {
    const node = doc.createElement("i");
    node.className = still ? "bl-mark bl-still" : "bl-mark";
    node.setAttribute("aria-hidden", "true");
    for (const name of still ? ["bl-light"] : ["bl-half", "bl-half", "bl-light"]) {
      node.appendChild(doc.createElement("i")).className = name;
    }
    return node;
  }

  // When the second cover finishes its sweep the ring is whole: drop both covers (display:none),
  // so no cover layer, edge or texture outlives the draw-in.
  function drawn(event) {
    if (event.animationName === "bl-pop" && this.id === "brand-loader") this.classList.add("bl-lit");
    const half = event.target;
    if (event.animationName === "bl-sweep" && half.previousElementSibling && half.previousElementSibling.classList.contains("bl-half")) {
      this.classList.add("bl-drawn");
    }
  }

  function create(doc, win) {
    let splash = doc.getElementById("brand-loader");
    const slot = splash?.parentNode;
    const reasons = new Map();
    const guards = new Map();
    let caption = null, cancelExit = null;

    // Each exit removes only the splash it started for, once: a late or repeated
    // finish (a timer racing animationend under load) must not touch a newer one.
    function removeSplash(node) {
      node.remove();
      if (node !== splash) return;
      splash = caption = cancelExit = null;
    }
    // The compositor determines when the last transparent frame is ready. The
    // timeout also cleans up a cover if navigation suppresses animation events.
    function leave(host, done) {
      const timer = win.setTimeout(finish, EXIT_MS);
      function cancel() {
        win.clearTimeout(timer);
        host.removeEventListener("animationend", ended);
      }
      let finished = false;
      function finish() {
        if (finished) return;
        finished = true;
        cancel();
        done();
      }
      function ended(event) {
        if (event.target === host && event.animationName === "bl-out") finish();
      }
      host.addEventListener("animationend", ended);
      host.classList.add("bl-out");
      return cancel;
    }
    function focus(event) {
      if (event.target !== doc.body && !splash?.contains(event.target)) hide(...GUARDED);
    }
    function guardFocus() {
      const wasWaiting = guards.size > 0;
      for (const name of GUARDED) {
        const waiting = reasons.has(name);
        if (waiting === guards.has(name)) continue;
        if (waiting) guards.set(name, win.setTimeout(() => hide(name), GUARD_MS));
        else {
          win.clearTimeout(guards.get(name));
          guards.delete(name);
        }
      }
      if (!wasWaiting && guards.size) doc.addEventListener("focusin", focus);
      if (wasWaiting && !guards.size) doc.removeEventListener("focusin", focus);
    }
    if (splash) {
      reasons.set("startup", "");
      guardFocus();
      splash.addEventListener("animationend", drawn);
      if (win.matchMedia?.("(width:1920px) and (height:1080px) and (resolution:1dppx)").matches) {
        const ring = new win.Image();
        if (ring.decode) {
          ring.src = "brand-ring.webp";
          ring.decode().then(() => doc.documentElement.classList.add("bl-texture")).catch(() => {});
        }
      }
    }
    function render() {
      if (!slot) return;
      guardFocus();
      if (!reasons.size) {
        if (splash && !cancelExit) {
          const node = splash;
          cancelExit = leave(node, () => removeSplash(node));
        }
        return;
      }
      if (cancelExit) {
        cancelExit();
        cancelExit = null;
        splash.classList.remove("bl-out");
      }
      const mounting = !splash;
      if (mounting) {
        splash = doc.createElement("div");
        splash.id = "brand-loader";
        splash.className = "bl-host bl-in";
        splash.setAttribute("role", "status");
        splash.appendChild(mark(doc));
        splash.addEventListener("animationend", drawn);
      }
      // The first caption keeps precedence when a Smart Hub title also binds a profile.
      const text = Array.from(reasons.values()).find(Boolean) || "";
      if (text && !caption) {
        caption = splash.appendChild(doc.createElement("span"));
        caption.className = "bl-label";
      }
      if (caption && caption.textContent !== text) {
        caption.textContent = text;
        splash.classList.toggle("bl-caption", !!text);
      }
      if (mounting) slot.appendChild(splash);
    }
    function show(reason, text = "") {
      if (reasons.get(reason) === text) return;
      reasons.set(reason, text);
      render();
    }
    function hide(...names) {
      if (!reasons.size || (names.length && !names.some(name => reasons.has(name)))) return;
      if (!names.length) reasons.clear();
      for (const name of names) reasons.delete(name);
      render();
    }
    return {
      show, hide,
      active: reason => reason ? reasons.has(reason) : reasons.size > 0,
      // The player's black resume cover keeps its element and text; the mark goes above the text.
      adorn(host) {
        const text = host.textContent;
        host.textContent = "";
        host.classList.add("bl-host");
        host.addEventListener("animationend", drawn);
        host.appendChild(mark(doc));
        host.appendChild(doc.createElement("span")).className = "bl-label";
        host.lastChild.textContent = text;
        return host;
      },
      // Fade a cover out over the content that is now ready, then detach it.
      release(host) {
        if (!host.isConnected || host.classList.contains("bl-out")) return;
        leave(host, () => host.remove());
      },
      // A notice row (Details): invisible for 300 ms, so a quick load never flashes, then the
      // breathing mark and its text fade in. Replacing the row detaches it.
      wait(row) {
        row.classList.add("bl-wait");
        // Every still mark breathes in step with the others: phase-locked to the document timeline.
        if (row.style && win.performance) row.style.setProperty("--bl-phase", -Math.round(win.performance.now() % BREATH_MS) + "ms");
        if (!row.firstChild?.classList?.contains("bl-mark")) row.insertBefore(mark(doc, true), row.firstChild);
        return row;
      }
    };
  }

  const api = {create, mark, EXIT_MS, GUARD_MS};
  if (typeof module !== "undefined" && module.exports) module.exports = api;
  if (root && root.document) root.TVBrandLoader = Object.assign(create(root.document, root), api);
})(typeof window === "undefined" ? null : window);
