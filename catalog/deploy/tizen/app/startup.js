// Packaged classic scripts work from file:// without fetch or module CORS.
(function (root) {
  "use strict";
  const pending = new Map();
  function load(file) {
    if (!pending.has(file)) {
      const script = document.createElement("script");
      const ready = new Promise((resolve, reject) => {
        script.onload = resolve;
        script.onerror = () => reject(new Error("Couldn’t load this widget feature."));
        script.src = file;
        document.head.appendChild(script);
      }).catch(error => {
        pending.delete(file);
        script.remove();
        throw error;
      });
      pending.set(file, ready);
    }
    return pending.get(file);
  }

  function player(options, onError) {
    let actual, opening;
    const screen = options.root;
    function cancel() {
      const ticket = opening;
      opening = null;
      document.removeEventListener("visibilitychange", visibility);
      root.removeEventListener("pagehide", cancel);
      if (ticket && screen) {
        screen.removeAttribute("aria-busy");
        if (!ticket.ready) {
          const restore = document.activeElement === screen;
          screen.hidden = true;
          screen.textContent = "";
          if (restore && ticket.control?.isConnected) ticket.control.focus({preventScroll:true});
        }
      }
    }
    function visibility() { if (document.hidden) cancel(); }
    function mediaCommand(command) {
      if (!opening) return !!actual?.mediaCommand(command);
      if (command !== "play" && command !== "pause") return false;
      opening.wanted = command === "play";
      return true;
    }
    return {
      isOpen: () => !!opening || !!(actual && actual.isOpen()),
      isPreview: () => !!actual && actual.isPreview(),
      snapshot: () => actual ? actual.snapshot() : null,
      preview() {
        if (actual) return actual.preview();
        if (!opening || !opening.live) return false;
        // Red can arrive between Watch live and the first load of player.js.
        opening.guide = true;
        return true;
      },
      expand(clean) {
        if (actual) return actual.expand(clean);
        if (!opening || !opening.guide) return false;
        opening.guide = false;
        return true;
      },
      settingsChanged: () => actual?.settingsChanged(),
      // Presentation of an open live session (fullscreen, preview, mini, background).
      present: mode => !!actual && actual.present(mode),
      dodge: () => !!actual && actual.dodge(),
      mode: () => opening ? "fullscreen" : actual ? actual.mode() : null,
      current: () => !opening && actual ? actual.current() : null,
      mediaCommand,
      selectChannel: (item, request) => !!actual && actual.selectChannel(item, request),
      close(reason) {
        const pending = !!opening;
        cancel();
        return actual ? actual.close(reason) : pending;
      },
      handleKey(event, ...rest) {
        if (!opening) return actual && actual.handleKey(event, ...rest);
        const key = rest[0] || event.key;
        if (event.repeat) return true;
        // The viewer can start changing channel as soon as the player appears.
        // Keep only the pending number, and drop it with a cancelled launch.
        if (opening.live && /^[0-9]$/.test(key)) {
          opening.digits = (opening.digits + key).slice(-12);
          opening.confirm = false;
        } else if (opening.digits && (key === "Enter" || event.keyCode === 13)) opening.confirm = true;
        if (key === "MediaPlay" || event.keyCode === 415) mediaCommand("play");
        else if (key === "MediaPause" || event.keyCode === 19) mediaCommand("pause");
        else if (key === "MediaPlayPause" || event.keyCode === 10252) mediaCommand(opening.wanted ? "pause" : "play");
        if (["Escape", "Back", "Backspace", "BrowserBack", "MediaStop"].includes(key) ||
            ["Escape", "Back", "Backspace", "BrowserBack", "MediaStop"].includes(event.key) ||
            [8, 27, 413, 10009].includes(event.keyCode)) cancel();
        return true;
      },
      async open(item, request) {
        if (actual) return actual.open(item, request);
        const control = opening?.control || document.activeElement;
        const ticket = opening = {control, wanted:true, live: item.kind === "live" && !(request && request.program), guide: false, digits:""};
        document.addEventListener("visibilitychange", visibility);
        root.addEventListener("pagehide", cancel);
        try {
          // The first Play owns the remote even while the packaged scripts
          // load. Show that transition and make Back return to its opener.
          if (screen) {
            screen.setAttribute("aria-busy", "true");
            const status = document.createElement("div");
            status.setAttribute("role", "status");
            status.textContent = "Opening player…";
            root.TVBrandLoader?.wait(status);
            screen.replaceChildren(status);
            screen.hidden = false;
            screen.focus({preventScroll:true});
          }
          // Online subtitle help is optional: the player opens without it.
          const optional = file => load(file).catch(() => {});
          await Promise.all([load("player.js"), load("live-pause.js"), load("subtitles.js"), optional("media-tracks.js"), optional("subtitle-policy.js"),
            options.subtitleAccount && optional("subtitle-feed.js"), options.subtitleAccount && optional("subtitle-align.js"),
            options.subtitleAccount && optional("subtitle-online.js"), options.activity && optional("rating-prompt.js"), root.tizen && !(root.webapis && root.webapis.avplay) &&
            load("$WEBAPIS/webapis/webapis.js").catch(() => {})]);
          if (opening !== ticket || document.hidden || (control && (!control.isConnected || control.closest("[hidden]")))) return;
          actual = root.TVPlayer.create({...options, firstControl:control});
          screen?.removeAttribute("aria-busy");
          actual.open(item, request);
          ticket.ready = true;
          if (!ticket.wanted) actual.mediaCommand("pause");
          for (const key of ticket.digits) actual.handleKey({key});
          if (ticket.confirm) actual.handleKey({key:"Enter"});
          if (ticket.guide) actual.preview();
        } catch (_) {
          if (opening === ticket) onError("Couldn’t open the player. Select Play to try again.");
        } finally {
          if (opening === ticket) cancel();
        }
      }
    };
  }

  function sports(options) {
    let actual;
    async function show(method, view) {
      try {
        if (!actual) {
          await load("sports.js");
          if (!view.current()) return;
          actual = root.TVSports.create(options);
        }
        actual[method](view);
      } catch (_) {
        if (!view.current()) return;
        const status = options.message(options.root, "Couldn’t open Sports.", () => {
          status.parentElement.remove();
          show(method, view);
        });
        options.restore(view, status.parentElement.querySelector("button"), true);
      }
    }
    return {schedule: view => show("schedule", view), event: view => show("event", view),
      stop() { if (actual) actual.stop(); }};
  }

  // Keep decoded card images and the active control when a Home preview
  // grows or the provider inserts/reorders titles before the focused card.
  function reconcileTrack(track, rows, make, focus, keyOf = item => item.id, rebind) {
    const active = document.activeElement, focusedKey = track.contains(active) && active.dataset.libKey;
    const last = track.lastElementChild, more = last && !last.tvItem ? last : null;
    const remaining = new Map();
    const focusIndex = Array.from(track.children).indexOf(active);
    for (const node of track.children) if (node.tvItem) remaining.set(keyOf(node.tvItem), node);
    const nodes = rows.map(item => {
      const key = keyOf(item), old = remaining.get(key);
      if (!old) return make(item);
      remaining.delete(key);
      if (rebind && rebind(old, item)) return old;
      if (!rebind && (old.tvItem === item || JSON.stringify(old.tvItem) === JSON.stringify(item))) return old;
      const node = make(item);
      // Shelves defer artwork in data-src until the card is near the view.
      const img = old.querySelector("img"), next = node.querySelector("img");
      // A metadata/progress update can replace the button while its poster read is
      // in flight. Carry the same binding and sink only for the same item/rendition.
      if (old.tvPoster && node.tvPoster?.dataset.poster &&
          old.tvItem.kind === item.kind && old.tvItem.id === item.id &&
          (old.tvPoster.dataset.poster || old.tvPoster.getAttribute("src")) === node.tvPoster.dataset.poster) {
        const previous = old.tvPoster.parentElement, cover = node.tvPoster.parentElement;
        const canvas = previous.querySelector(".lib-poster-bitmap");
        node.tvPoster.replaceWith(old.tvPoster);
        node.tvPoster = old.tvPoster;
        if (canvas) node.tvPoster.after(canvas);
        for (const state of ["has-art", "lib-gl-art"]) cover.classList.toggle(state, previous.classList.contains(state));
      } else {
        const wanted = next && (next.getAttribute("src") || next.dataset.src);
        if (img && next && wanted && (img.getAttribute("src") || img.dataset.src) === wanted) next.replaceWith(img);
      }
      old.replaceWith(node);
      return node;
    });
    for (const node of remaining.values()) node.remove();
    if (more) nodes.push(more);
    // Insert around the focused node. Moving that node with insertBefore
    // blurs it in Chromium 120, even when it stays in the same track.
    const pivot = nodes.includes(active) ? nodes.indexOf(active) : nodes.length;
    for (let i = pivot - 1; i >= 0; i--) {
      const next = nodes[i + 1] || null;
      if (nodes[i].parentNode !== track || nodes[i].nextElementSibling !== next) track.insertBefore(nodes[i], next);
    }
    for (let i = pivot + 1; i < nodes.length; i++) {
      if (nodes[i - 1].nextElementSibling !== nodes[i]) track.insertBefore(nodes[i], nodes[i - 1].nextElementSibling);
    }
    if (focusedKey && !active.isConnected) focus(nodes.find(node => node.dataset.libKey === focusedKey) || nodes[Math.max(0, Math.min(focusIndex, rows.length - 1))]);
  }

  // A hidden widget may suspend animation frames. Its provider transfer can
  // continue after the deadline, and a visible Home gets a frame to paint.
  function afterPaint() {
    return new Promise(resolve => {
      const timer = setTimeout(resolve, 100);
      requestAnimationFrame(() => requestAnimationFrame(() => { clearTimeout(timer); resolve(); }));
    });
  }

  async function loadShelves(sources, heads, visible, current, claim) {
    if (!current()) return;
    let painted = false;
    for (const {kind, slot} of sources) {
      const rows = heads && heads[kind] && heads[kind].filter(visible);
      if (!rows || !rows.length) continue;
      try { slot.fill(rows); } catch (_) { continue; } // Recover from damaged local metadata on the canonical read.
      if (!painted) {
        painted = true;
        claim();
        await afterPaint();
        if (!current()) return;
      }
    }
    if (current()) await Promise.all(sources.map(source => source.load()));
  }

  root.TVStartup = {afterPaint, loadShelves, reconcileTrack, player, sports: {create: sports},
    guideGrid: async () => { if (!root.TVGuideGrid) await load("guide-grid.js"); return root.TVGuideGrid; },
    subtitles: async () => { if (!root.TVSubtitles) await load("subtitles.js"); return root.TVSubtitles; },
    matchMode: async () => { if (!root.TVMatchMode) await load("match-mode.js"); return root.TVMatchMode; },
    homeRows: async () => { if (!root.TVHomeRows) await load("home-rows.js"); return root.TVHomeRows; },
    sportRows: async (events, fixtures) => {
      if (!root.TVSports) await load("sports.js");
      return root.TVSports.eventsFrom(events, fixtures);
    },
    artworkScripts: gl => Promise.all([load("artwork-worker.js"), gl && load("artwork-gl.js").catch(() => {})]),
    webapis: () => load("$WEBAPIS/webapis/webapis.js"),
    qr: () => load("qrcode-1.4.4.js"), wasm: () => load("search-wasm.js")};
})(window);
