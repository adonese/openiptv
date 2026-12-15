(() => {
  "use strict";
  const root = document.querySelector("[data-player]:not([data-ready])");
  if (!root) return;
  root.dataset.ready = "1";
  const video = root.querySelector("video");
  const status = root.querySelector(".player-status");
  const retry = root.querySelector("[data-player-retry]");
  const skipControl = root.querySelector("[data-segment-control]");
  const skipButton = root.querySelector("[data-segment-skip]");
  let source = root.dataset.source, delivery = root.dataset.delivery;
  const endpoint = root.dataset.sourceEndpoint;
  const resolution = endpoint ? new AbortController() : null;
  const isLive = root.dataset.kind === "LIVE";
  const canFallbackToHLS = () => ["auto", "hls"].includes(delivery);
  let hls, hlsScript, stallTimer, stallPosition, lastSent = 0, destroyed = false, ended = false;
  let activeSegment = null, hlsAttempted = false, mediaRecoveries = 0, networkRecoveries = 0;
  let resumeApplied = false, failed = false, recoveryPosition = 0;
  let nativeFallback = false;
  let lastProgress;
  const trackMenu = !isLive && connectTracks();
  const stopScreen = connectScreen();

  const say = (text, loading = false) => {
    if (destroyed || (failed && loading)) return;
    status.textContent = text;
    if (status.dataset) status.dataset.state = loading && text ? "loading" : "";
  };
  const clearStall = () => { clearTimeout(stallTimer); stallTimer = undefined; };
  const fail = text => {
    if (destroyed) return;
    failed = true;
    clearStall();
    say(text);
    if (retry) {
      retry.hidden = false;
      if (document.activeElement === video) retry.querySelector("button")?.focus({preventScroll:true});
    }
  };
  const watchStall = (message = "Buffering…") => {
    if (destroyed || failed || video.paused || stallTimer) return;
    stallPosition = video.currentTime;
    say(message, true);
    stallTimer = setTimeout(() => {
      if (!progressSinceStall()) fail("The stream is taking too long. Try again.");
    }, 15000);
  };
  function progressSinceStall() {
    if (!stallTimer || video.seeking || video.paused || video.readyState < 3 || !(video.currentTime > stallPosition)) return false;
    clearStall();
    if (status.dataset?.state === "loading") say("");
    return true;
  }
  const play = () => {
    const engine = hls;
    video.play().catch(error => {
      if (destroyed || engine !== hls || error.name === "AbortError") return;
      // A decode/network failure is not an autoplay permission prompt.
      if (error.name === "NotAllowedError") { if (!failed) say("Press play to start"); }
      else if (!hlsAttempted && canFallbackToHLS()) loadHLS();
      else if (!tryNative()) fail("This stream could not be played. Try again or choose another title.");
    });
  };
  retry?.querySelector("button")?.addEventListener("click", () => {
    save(false, true);
    // Resolve again against the current session and provider.
    location.reload();
  });

  const segments = !isLive && skipButton ? Array.from(root.querySelectorAll("[data-segment-marker]")).slice(0, 6)
    .map(node => ({ start: Number(node.dataset.startMs), end: Number(node.dataset.endMs), label: node.dataset.label }))
    .filter(marker => Number.isSafeInteger(marker.start) && Number.isSafeInteger(marker.end) && marker.start >= 0 && marker.end > marker.start && marker.end <= 86400000 && ["Skip intro", "Skip recap", "Skip outro", "Skip credits", "Skip preview", "Skip ad"].includes(marker.label))
    .map(marker => ({ ...marker, start: marker.start / 1000, end: marker.end / 1000 })) : [];
  const updateSegment = () => {
    const time = video.currentTime, duration = video.duration;
    const next = !destroyed && Number.isFinite(time) && Number.isFinite(duration) && duration > 0
      ? segments.find(marker => time >= marker.start && time < Math.min(marker.end, duration)) : null;
    if (next === activeSegment) return;
    activeSegment = next;
    if (skipControl) {
      if (!next && skipControl.contains(document.activeElement)) video.focus();
      skipControl.hidden = !next;
      if (next) skipButton.textContent = next.label;
    }
  };
  skipButton?.addEventListener("click", () => {
    updateSegment();
    if (activeSegment) {
      video.currentTime = Math.min(activeSegment.end, video.duration);
      updateSegment();
    }
  });
  // Some Chromium builds advertise native HLS but provide no AudioTrackList.
  // Let the VOD controller expose the tracks, keeping the native path for
  // streams that won't load through MediaSource (for example a CORS failure).
  const tryNative = () => {
    if (!nativeFallback || destroyed) return false;
    nativeFallback = false;
    if (Number.isFinite(video.currentTime) && video.currentTime > 0) recoveryPosition = video.currentTime;
    const previous = hls;
    hls = undefined;
    previous?.destroy();
    clearStall();
    video.src = source;
    trackMenu?.reset?.();
    play();
    return true;
  };
  const loadHLS = () => {
    if (hlsAttempted || destroyed) return;
    hlsAttempted = true;
    const attach = () => {
      if (destroyed) return;
      if (!window.Hls?.isSupported()) { if (!tryNative()) fail("This browser cannot play this stream."); return; }
      if (!isLive && Number.isFinite(video.currentTime)) recoveryPosition = video.currentTime;
      video.removeAttribute("src");
      video.load();
      hls = new Hls({ enableWorker: true, lowLatencyMode: isLive, capLevelToPlayerSize: true, backBufferLength: 30, maxBufferLength: 30 });
      const engine = hls;
      hls.on(Hls.Events.MANIFEST_PARSED, () => { if (!destroyed && hls === engine) play(); });
      hls.on(Hls.Events.ERROR, (_, data) => {
        if (!data.fatal || destroyed || hls !== engine || tryNative()) return;
        // Before a usable manifest exists there is no stream to reconnect
        // or decode again. HLS recovery can otherwise wait forever, paused.
        const failedManifest = data.details === "manifestLoadError" || data.details === "manifestLoadTimeOut";
        if (data.details === "manifestIncompatibleCodecsError") {
          hls.stopLoad(); fail("This browser can’t play this video format. Try another source or browser.");
        } else if (endpoint && data.type === Hls.ErrorTypes.NETWORK_ERROR && (failedManifest || data.response?.code >= 400)) {
          hls.stopLoad(); fail("The provider stream could not load. It must allow HTTPS playback from this site.");
        } else if (failedManifest || data.details === "manifestParsingError") {
          hls.stopLoad(); fail("The stream playlist could not load. Try again or choose another source.");
        } else if (data.type === Hls.ErrorTypes.NETWORK_ERROR && networkRecoveries++ < 2) {
          say("Reconnecting…", true); hls.startLoad(); watchStall("Reconnecting…");
        } else if (data.type === Hls.ErrorTypes.MEDIA_ERROR && mediaRecoveries++ < 1) {
          say("Recovering playback…", true); hls.recoverMediaError();
        } else {
          hls.stopLoad(); fail("Playback interrupted. Try again or choose another title.");
        }
      });
      trackMenu?.attach?.(hls);
      hls.attachMedia(video);
      hls.loadSource(source);
    };
    if (window.Hls) { attach(); return; }
    hlsScript = document.createElement("script");
    hlsScript.src = root.dataset.hlsSource;
    hlsScript.onload = attach;
    hlsScript.onerror = () => { if (!tryNative()) fail("The player could not load. Check your connection and try again."); };
    document.head.appendChild(hlsScript);
  };
  video.addEventListener("playing", () => {
    nativeFallback = false;
    ended = false; failed = false; clearStall(); say("");
    if (retry) {
      if (retry.contains(document.activeElement)) video.focus({preventScroll:true});
      retry.hidden = true;
    }
  });
  video.addEventListener("waiting", () => watchStall());
  // WebKit can stop fetching even though it has plenty of video buffered.
  // In that case playback continues without a second "playing" event.
  video.addEventListener("stalled", () => { if (video.readyState < 3) watchStall(); });
  video.addEventListener("error", () => {
    if (destroyed || tryNative()) return;
    if (canFallbackToHLS() && !hlsAttempted) { say("Recovering playback…", true); loadHLS(); }
    else fail("Stream unavailable or unsupported by this browser. Try again or choose another title.");
  });
  video.addEventListener("loadedmetadata", () => {
    if (destroyed) return;
    const position = recoveryPosition || (!resumeApplied ? Number(root.dataset.position || 0) / 1000 : 0);
    if (!isLive && position > 0 && Number.isFinite(video.duration) && position < video.duration - 10) video.currentTime = position;
    recoveryPosition = 0;
    resumeApplied = true;
    updateSegment();
  });
  const save = (completed = false, force = false) => {
    if (destroyed || isLive || !root.dataset.csrf || !Number.isFinite(video.currentTime) || !Number.isFinite(video.duration) || video.duration <= 0 || (!force && Date.now() - lastSent < 30000)) return;
    const body = JSON.stringify({ position_ms: Math.round(video.currentTime * 1000), duration_ms: Math.round(video.duration * 1000), completed });
    // A single Back can emit pause, visibilitychange and pagehide in a burst.
    if (body === lastProgress && Date.now() - lastSent < 1000) return;
    lastSent = Date.now();
    lastProgress = body;
    fetch(`/actions/progress/${encodeURIComponent(root.dataset.mediaId)}`, {
      method: "POST", credentials: "same-origin", keepalive: true,
      headers: { "Content-Type": "application/json", "X-CSRF-Token": root.dataset.csrf },
      body
    }).catch(() => { if (lastProgress === body) lastProgress = null; });
  };
  video.addEventListener("timeupdate", () => { if (stallTimer) progressSinceStall(); updateSegment(); if (!ended) save(); });
  let stopTrackingVisibility;
  if (root.dataset.playActivity) {
    let previous = null, engaged = 0, started = false, qualified = false;
    const reset = () => { previous = null; };
    function signal(action) {
      fetch("/actions/feed", {method: "POST", credentials: "same-origin", keepalive: true,
        headers: {"Content-Type": "application/json", "X-CSRF-Token": root.dataset.csrf},
        body: JSON.stringify([{card: root.dataset.playActivity, action, at: Date.now()}])}).catch(() => {});
    }
    video.addEventListener("timeupdate", () => {
      if (destroyed || document.hidden || video.seeking || video.paused || video.readyState < 2) { reset(); return; }
      const position = video.currentTime;
      const now = performance.now();
      if (previous && position > previous.position && now - previous.now <= 5000) {
        if (!started) { signal("playing"); started = true; }
        engaged += now - previous.now;
        if (!qualified && engaged >= 30000) { signal("qualified"); qualified = true; }
      }
      previous = {position, now};
    });
    for (const event of ["pause", "seeking", "waiting", "stalled", "ended"]) video.addEventListener(event, reset);
    document.addEventListener("visibilitychange", reset);
    stopTrackingVisibility = () => document.removeEventListener("visibilitychange", reset);
  }
  video.addEventListener("durationchange", updateSegment);
  video.addEventListener("pause", () => {
    clearStall();
    if (!failed && status.dataset?.state === "loading") say("");
    if (!ended) save(false, true);
  });
  video.addEventListener("seeked", () => { updateSegment(); if (!ended) save(false, true); });
  video.addEventListener("ended", () => { ended = true; clearStall(); updateSegment(); save(true, true); });
  const onVisibility = () => { if (document.visibilityState === "hidden" && !ended) save(false, true); };
  const onPageShow = event => { if (event.persisted && destroyed) location.reload(); };
  const cleanup = () => {
    if (destroyed) return;
    if (!ended) save(false, true);
    destroyed = true; clearStall(); updateSegment();
    resolution?.abort();
    trackMenu?.close?.();
    stopScreen?.();
    stopTrackingVisibility?.();
    document.removeEventListener("htmx:beforeCleanupElement", onCleanup);
    document.removeEventListener("visibilitychange", onVisibility);
    removeEventListener("pagehide", cleanup);
    if (hlsScript) { hlsScript.onload = null; hlsScript.onerror = null; hlsScript.remove(); }
    hls?.destroy();
    video.removeAttribute("src"); video.load();
  };
  const onCleanup = event => {
    if (event.detail.elt === root || event.detail.elt?.contains(root)) {
      cleanup(); removeEventListener("pageshow", onPageShow);
    }
  };
  document.addEventListener("htmx:beforeCleanupElement", onCleanup);
  document.addEventListener("visibilitychange", onVisibility);
  addEventListener("pagehide", cleanup, { once: true });
  addEventListener("pageshow", onPageShow);
  const start = () => {
    if (!source) say(root.dataset.preview === "true" ? "Demo preview — choose a provider for playback." : "No stream is available for this title.");
    else if (delivery === "hls" && !video.canPlayType("application/vnd.apple.mpegurl")) loadHLS();
    else if (!isLive && delivery === "hls" && !video.audioTracks && window.MediaSource?.isTypeSupported?.('video/mp4; codecs="avc1.42E01E"')) {
      nativeFallback = true;
      loadHLS();
    }
    else { video.src = source; play(); }
  };
  if (!endpoint) { start(); return; }
  async function resolveSource() {
    try {
      const response = await fetch(endpoint, {
        method: "POST", mode: "same-origin", credentials: "same-origin", cache: "no-store", redirect: "error",
        headers: { "X-CSRF-Token": root.dataset.csrf }, signal: resolution.signal
      });
      if (!response.ok) {
        const message = response.status === 422 ? (await response.text()).trim() : "The stream could not be opened. Reload and try again.";
        fail(message);
        return;
      }
      const stream = await response.json();
      if (destroyed) return;
      const url = new URL(stream.url);
      if (url.protocol !== "https:" || url.username || url.password) throw new Error();
      source = url.href; delivery = stream.delivery;
      start();
    } catch (_) {
      if (!destroyed) fail("The stream could not be opened. Reload and try again.");
    }
  }
  resolveSource();

  // Fullscreen the player around the existing video. This keeps captions,
  // feedback and track controls on the same surface during transitions.
  function connectScreen() {
    const page = root.closest?.(".player-page");
    const button = page?.querySelector("[data-screen]");
    if (!button || !page.requestFullscreen || !document.fullscreenEnabled) return;
    const controller = new AbortController(), signal = controller.signal;
    const active = () => document.fullscreenElement === page;
    let pending = false, timer, opener, entered = false;
    function reveal() {
      if (!active()) return;
      page.classList.remove("controls-idle");
      clearTimeout(timer);
      if (!video.paused) timer = setTimeout(() => {
        if (!active() || video.paused || page.querySelector("dialog[open]")) return;
        // Done returns to Tracks for the next press. Once the viewer stops
        // interacting, move focus off the bar before hiding it.
        if (document.activeElement?.closest(".player-bar")) video.focus({preventScroll:true});
        clearTimeout(timer);
        page.classList.add("controls-idle");
      }, 3000);
    }
    function changed() {
      if (active() === entered) return;
      entered = active();
      button.setAttribute("aria-pressed", String(entered));
      button.title = entered ? "Exit full screen (F)" : "Full screen (F)";
      if (entered) {
        video.focus({preventScroll:true});
        reveal();
      } else {
        clearTimeout(timer);
        page.classList.remove("controls-idle");
        // Some browsers own Escape in fullscreen and exit before delivering
        // a keydown. A still-open dialog keeps focus until its own dismissal.
        if (!page.querySelector("dialog[open]")) (opener?.isConnected ? opener : button).focus({preventScroll:true});
      }
    }
    async function toggle() {
      if (pending || destroyed || button.hidden || (document.fullscreenElement && !active())) return;
      pending = true;
      try {
        if (active()) await document.exitFullscreen();
        else {
          opener = page.contains(document.activeElement) ? document.activeElement : button;
          await page.requestFullscreen();
        }
        if (!destroyed) changed();
      } catch (_) {
        // An embedding page or browser can disallow the Fullscreen API.
        // The built-in player controls remain available.
        if (!destroyed && !active()) {
          if (document.activeElement === button) video.focus({preventScroll:true});
          button.hidden = true;
        }
      } finally { pending = false; }
    }
    button.addEventListener("click", toggle, {signal});
    video.addEventListener("loadedmetadata", () => { button.hidden = false; }, {signal, once:true});
    document.addEventListener("fullscreenchange", changed, {signal});
    for (const event of ["pointermove","pointerdown","focusin"]) page.addEventListener(event, reveal, {signal, passive:true});
    for (const event of ["playing","pause","ended"]) video.addEventListener(event, reveal, {signal});
    page.querySelector(".player-back")?.addEventListener("click", event => {
      if (active() && !event.defaultPrevented) { event.preventDefault(); toggle(); }
    }, {signal});
    document.addEventListener("keydown", event => {
      if (active()) reveal();
      if (event.defaultPrevented || event.isComposing || event.ctrlKey || event.metaKey || event.altKey || button.hidden ||
          event.target.isContentEditable || event.target.matches?.("input,select,textarea") || page.querySelector("dialog[open]")) return;
      if (event.key?.toLowerCase() === "f" || (event.key === "Escape" && active())) {
        event.preventDefault();
        if (!event.repeat) toggle();
      }
    }, {capture:true,signal});
    return () => {
      clearTimeout(timer);
      controller.abort();
      if (active()) document.exitFullscreen().catch(() => {});
    };
  }

  // An alternate track must be selected against the current file's own list.
  // HLS rendition indices, native AudioTrack IDs and Samsung AVPlay track
  // numbers have no relationship to one another.
  function connectTracks() {
    const page = root.closest?.(".player-page");
    const opener = page?.querySelector("[data-tracks-open]");
    const dialog = page?.querySelector("[data-tracks]");
    if (!opener || !dialog?.showModal) return;
    const message = dialog.querySelector('[role="status"]');
    const groups = ["audio", "subtitle"];
    const endpoint = root.dataset.preferences;
    const selected = new Set(), applied = new Set();
    const native = {audio: video.audioTracks, subtitle: video.textTracks};
    const lists = {};
    let requested = false, pending = false, snapshot, saving = 0;
    const read = new AbortController();
    let names;
    try { names = new Intl.DisplayNames([document.documentElement.lang || "en"], { type:"language" }); } catch (_) {}
    const language = raw => {
      const tag = String(raw || "").trim().replaceAll("_","-").toLowerCase();
      if (!/^[a-z]{2,3}(-[a-z0-9]{1,8})*$/.test(tag) || /^(und|mul|mis|qaa|zxx|off)(-|$)/.test(tag) || tag.length > 35) return "";
      try { return Intl.getCanonicalLocales(tag)[0].toLowerCase(); } catch (_) { return ""; }
    };
    const base = tag => tag.split("-")[0];
    function tracks(kind) {
      const audio = kind === "audio";
      const variants = audio ? hls?.audioTracks : hls?.subtitleTracks;
      const managed = !!variants?.length;
      const rows = managed ? variants : Array.from(native[kind] || []).filter(t => audio || t.kind === "subtitles" || t.kind === "captions");
      return rows.map((track, index) => {
        const lang = language(track.lang || track.language);
        const name = String(track.name || track.label || "").trim().slice(0,90);
        const type = [track.kind,track.characteristics,track.attrs?.CHARACTERISTICS,name].join(" ");
        const commentary = /commentary|commentaire/i.test(type);
        const description = /describes-video|audio description|main-desc|descriptions/i.test(type);
        const count = Number.parseInt(track.channels || track.attrs?.CHANNELS, 10);
        const channels = count > 0 && count <= 32 ? count : 0;
        let label;
        try { if (lang) label = names?.of(lang); } catch (_) {}
        label ||= lang || name || "Track " + (index + 1);
        if (name && !name.toLowerCase().includes("://") && ![lang,label.toLowerCase()].includes(name.toLowerCase())) label += " · " + name;
        if (audio && channels) label += " · " + ({2:"Stereo",6:"5.1",8:"7.1"}[channels] || channels + " ch");
        if (audio && commentary && !/commentary/i.test(label)) label += " · Commentary";
        if (audio && description && !/description/i.test(label)) label += " · Audio description";
        const on = managed ? (audio ? hls.audioTrack === index : hls.subtitleDisplay && hls.subtitleTrack === index)
          : (audio ? track.enabled : track.mode === "showing");
        return {language:lang, label, channels, commentary, description, index, track, managed, on};
      });
    }
    function preferred(kind, rows) {
      const choice = snapshot?.[kind];
      if (!choice || applied.has(kind) || selected.has(kind)) return;
      if (kind === "subtitle" && choice === "off") return {index:-1};
      const tag = language(kind === "audio" ? choice.language : choice);
      if (!tag) return;
      const matches = rows.filter(row => row.language && base(row.language) === base(tag) &&
        (kind !== "audio" || (row.commentary === !!choice.commentary && row.description === !!choice.description)));
      const exact = matches.filter(row => row.language === tag);
      const allowed = exact.length ? exact : matches;
      return allowed.find(row => choice.channels && row.channels === choice.channels) || allowed.find(row => row.on) || allowed[0];
    }
    function apply(kind, row, rows) {
      const audio = kind === "audio";
      if (rows[0]?.managed) {
        if (audio) hls.audioTrack = row.index;
        else { hls.subtitleDisplay = row.index >= 0; hls.subtitleTrack = row.index; }
      } else if (audio) {
        row.track.enabled = true;
        for (const other of rows) if (other !== row && other.track.enabled) other.track.enabled = false;
      } else {
        for (const other of rows) other.track.mode = other === row ? "showing" : "disabled";
      }
    }
    function save(kind, row) {
      const lang = row.index === -1 ? "off" : row.language;
      if (!endpoint || !lang) {
        message.textContent = lang ? "" : "This track has no language label. It applies to this video only.";
        return;
      }
      const body = {kind, language:lang, changed_at:new Date().toISOString()};
      if (kind === "audio") Object.assign(body,{commentary:row.commentary, description:row.description, channels:row.channels});
      const write = ++saving;
      message.textContent = "Saving…";
      fetch(endpoint, {method:"POST", credentials:"same-origin", keepalive:true, redirect:"error",
        headers:{"Content-Type":"application/json","X-CSRF-Token":root.dataset.csrf}, body:JSON.stringify(body)})
        .then(response => { if (!response.ok) throw new Error(); if (!destroyed && write === saving) message.textContent = "Saved for this title."; })
        .catch(() => { if (!destroyed && write === saving) message.textContent = "Playing this choice here. Couldn’t sync it to your profile."; });
    }
    function draw(kind, rows) {
      const section = dialog.querySelector('[data-tracks-group="'+kind+'"]');
      section.hidden = rows.length <= (kind === "audio" ? 1 : 0);
      if (section.hidden) return false;
      const target = section.querySelector(".track-options");
      const all = kind === "audio" ? rows : [{index:-1,label:"Off",on:!rows.some(row => row.on)}, ...rows];
      lists[kind] = {rows, all};
      // Changes to the selected track should leave the focused button mounted.
      const labels = all.map(row => row.label);
      for (let i = 0; i < all.length; i++) {
        const row = all[i], button = target.children[i] || document.createElement("button");
        if (!button.parentNode) {
          button.type = "button";
          button.addEventListener("click", () => {
            const list = lists[kind], choice = list.all[i];
            if (!choice || destroyed) return;
            selected.add(kind);
            try {
              apply(kind, choice, list.rows);
              save(kind, choice);
              refresh();
            } catch (_) { message.textContent = "Couldn’t switch tracks. Try another."; }
          });
          target.appendChild(button);
        }
        const label = labels.indexOf(row.label) !== labels.lastIndexOf(row.label) ? row.label + " · Track " + (row.index+1) : row.label;
        if (button.textContent !== label) button.textContent = label;
        button.setAttribute("aria-pressed", String(!!row.on));
      }
      while (target.children.length > all.length) target.lastElementChild.remove();
      return true;
    }
    function refresh() {
      if (pending || destroyed) return;
      pending = true;
      queueMicrotask(() => {
        pending = false;
        if (destroyed) return;
        let available = false;
        for (const kind of groups) {
          let rows = tracks(kind);
          if (rows.length) {
            const match = preferred(kind, rows);
            if (match) {
              applied.add(kind);
              try {
                apply(kind, match, rows);
                rows = tracks(kind);
              } catch (_) { applied.delete(kind); }
            }
          }
          if (draw(kind, rows)) available = true;
        }
        if (!available && dialog.open) dialog.close();
        opener.hidden = !available;
        if (available && endpoint && !requested) {
          requested = true;
          fetch(endpoint, {credentials:"same-origin",cache:"no-store",redirect:"error",signal:read.signal})
            .then(response => response.ok ? response.json() : null)
            .then(prefs => { if (prefs && !destroyed) { snapshot = prefs; refresh(); } })
            .catch(() => {}); // Keep the stream's defaults when offline.
        }
      });
    }
    opener.addEventListener("click", () => {
      dialog.showModal();
      const first = dialog.querySelector('[data-tracks-group]:not([hidden]) button[aria-pressed=true]') ||
        dialog.querySelector('[data-tracks-group]:not([hidden]) button');
      first?.focus();
    });
    dialog.querySelector("[data-tracks-close]").addEventListener("click", () => dialog.close());
    dialog.addEventListener("click", event => {
      if (event.target !== dialog) return;
      const rect = dialog.getBoundingClientRect();
      if (event.clientX < rect.left || event.clientX > rect.right || event.clientY < rect.top || event.clientY > rect.bottom) dialog.close();
    });
    dialog.addEventListener("close", () => { if (!destroyed && !opener.hidden) opener.focus({preventScroll:true}); });
    video.addEventListener("loadedmetadata", refresh);
    const events = ["addtrack","removetrack","change"];
    for (const list of Object.values(native)) for (const type of events) list?.addEventListener?.(type, refresh);
    return {
      reset() {
        applied.clear();
        refresh();
      },
      attach(engine) {
        for (const name of ["AUDIO_TRACKS_UPDATED","SUBTITLE_TRACKS_UPDATED","AUDIO_TRACK_SWITCHED","SUBTITLE_TRACK_SWITCH","MANIFEST_PARSED"]) {
          if (Hls.Events[name]) engine.on(Hls.Events[name], refresh);
        }
      },
      close() {
        read.abort();
        if (dialog.open) dialog.close();
        video.removeEventListener("loadedmetadata", refresh);
        for (const list of Object.values(native)) for (const type of events) list?.removeEventListener?.(type, refresh);
      }
    };
  }
})();
