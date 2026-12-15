(function () {
  "use strict";

  const SEEK_SECONDS = 10;
  const CHECKPOINT_MS = 10000;
  const HIDE_CONTROLS_MS = 5000;
  const STALL_MS = 20000;
  const SEEK_TIMEOUT = "SEEK_TIMEOUT";
  const LIVE_RECONNECTS = 6;       // 0.35 → 8 s backoff, about 19 s of retrying before the sheet
  const STEADY_MS = 30000;         // steady playback that re-arms the reconnect budget
  const CHANNEL_ENTRY_MS = 1500;
  const STALL_CHIP_MS = 1600;      // a live rebuffer shorter than this shows nothing
  const CAPTION_KEY = "openiptv.tv.captions.v1";

  const {matchesChannelNumber, numberPad} = typeof module !== "undefined" && module.exports ? require("./native.js") : window.TVNative;

  function captionLanguage(value) {
    if (typeof value !== "string" || !value || value.length > 40) return "";
    const tag = value.trim().replace(/_/g, "-").toLowerCase();
    if (/^(?:und|mul|mis|zxx)(?:-|$)/.test(tag)) return "";
    try { return Intl.getCanonicalLocales(tag)[0].toLowerCase(); }
    catch (_) { return ""; }
  }

  function captionSettings(win, scope) {
    function records() {
      try {
        const data = win.localStorage.getItem(CAPTION_KEY);
        if (!data || data.length > 8192) return [];
        const rows = JSON.parse(data);
        return Array.isArray(rows) ? rows.filter(r => r && typeof r.scope === "string" && r.scope.length <= 128 &&
          typeof r.enabled === "boolean" && typeof r.language === "string" && r.language.length <= 40).slice(0, 16) : [];
      } catch (_) { return []; }
    }
    const chosen = records().find(row => row.scope === scope);
    return {
      current() {
        if (chosen) return chosen;
        try {
          const info = win.tizen && win.tizen.tvinfo;
          if (!info || typeof info.getCaptionValue !== "function") return null;
          const value = info.getCaptionValue("CAPTION_ONOFF_KEY");
          if (value === "CAPTION_ON" || value === "CAPTION_OFF") return {enabled: value === "CAPTION_ON", language: ""};
        } catch (_) {}
        return null;
      }
    };
  }

  function positive(value) {
    return Number.isFinite(value) && value > 0 ? value : 0;
  }

  function clock(seconds) {
    const whole = Math.floor(positive(seconds));
    const minutes = Math.floor(whole / 60);
    const last = String(whole % 60).padStart(2, "0");
    return minutes < 60 ? minutes + ":" + last :
      Math.floor(minutes / 60) + ":" + String(minutes % 60).padStart(2, "0") + ":" + last;
  }

  function element(parent, tag, className, text) {
    const node = parent.ownerDocument.createElement(tag);
    node.className = className;
    if (text) node.textContent = text;
    parent.appendChild(node);
    return node;
  }

  // AVPlay is a singleton. An outstanding seek forbids other native calls until
  // its callback. A replacement waits for the departing decoder to close.
  const nativeReleases = new WeakMap();
  const pictureModes = {Fit:"PLAYER_DISPLAY_MODE_LETTER_BOX", "Auto aspect":"PLAYER_DISPLAY_MODE_AUTO_ASPECT_RATIO", Stretch:"PLAYER_DISPLAY_MODE_FULL_SCREEN"};

  // "refused": the provider said no (login, expiry, or its connection limit: Xtream panels answer
  // 401/403, 429, 458, 509 or 511). "unopened": an HTML video that never read a byte reports a
  // refusal and a format it can't play the same way, so neither is blamed.
  function failureKind(error, offline) {
    const code = [error?.name, error?.message, typeof error === "string" && error].filter(Boolean).join(" ").toUpperCase();
    if (/\b(401|403|429|458|509|511)\b|FORBIDDEN|UNAUTHORI[SZ]ED|AUTHENTICATION|INVALID_ACCESS|TOO_?MANY/.test(code)) return "refused";
    if (/SRC_NOT_SUPPORTED/.test(code)) return "unopened";
    if (/NOT_SUPPORTED|UNSUPPORTED|FORMAT|CODEC|DECODE|NOTSUPPORTED/.test(code)) return "unsupported";
    if (offline || /NETWORK|CONNECTION|TIMED?_?OUT|TIMEOUT|SERVER|IO_ERROR|HTTP_ERROR|STREAM_ENDED/.test(code)) return "network";
    return "unknown";
  }

  const fullRect = [0, 0, 1920, 1080];

  const resumeNotice = "Resume unavailable. Playing from the beginning.";

  function samsungEngine(surface, av, events, live, method, vod) {
    const win = surface.ownerDocument.defaultView;
    const log = win.TVPlayerLog;
    const screen = surface.ownerDocument.createElement("object");
    screen.type = "application/avplayer";
    screen.className = "tvp-video";
    // The Tizen AVPlay object must stay empty. Fallback children can hide the
    // native picture even while the decoder continues playing behind the page.
    surface.appendChild(screen);
    let opened = false, ready = false, released = false, seeking = false;
    let rect = fullRect, appliedRect, pendingPicture;
    let playing = false, wanted = true, subtitles = false;
    let target = null, duration = 0, durationReadAt = 0, finishRelease;
    let initialPosition = 0, resumeSeek = false, seekExpired = false, confirmed = 0;
    let cover, muted = false, clockTimeout, awaitingClock;

    // `fade`: the resumed picture is ready, so the cover fades out over it (brand-loader.js).
    function uncover(fade) {
      win.clearTimeout(clockTimeout);
      if (cover && fade && win.TVBrandLoader) win.TVBrandLoader.release(cover);
      else cover?.remove();
      cover = null;
      initialPosition = 0;
    }
    function restoreAudio() {
      if (muted) { av.enableAudioStream(); muted = false; }
    }
    function waitForClock() {
      // A decoder that cannot seek in READY gets one silent attempt in PLAYING.
      try { av.disableAudioStream(); muted = true; }
      catch (_) { events.restartFromStart(); return; }
      sync();
    }

    function finish() {
      if (opened) {
        opened = false;
        log?.record("stop");
        try { av.stop(); } catch (_) {}
        try { restoreAudio(); } catch (_) {}
        try { av.close(); } catch (_) {}
        log?.record("closed");
      }
      if (finishRelease) {
        nativeReleases.delete(av);
        finishRelease(true);
        finishRelease = null;
      }
    }

    function position() {
      if (!ready || released || initialPosition) return null;
      // The timeline displays the requested destination optimistically. Only a
      // confirmed position belongs in a checkpoint if Back or a timeout wins.
      if (seeking) return confirmed;
      // A disconnected decoder can return zero. Keep the last reported or sought position.
      try { return positive(av.getCurrentTime() / 1000) || null; } catch (_) { return null; }
    }

    function readDuration() {
      if (!duration && !live && Date.now() - durationReadAt >= 3000) {
        durationReadAt = Date.now();
        try { duration = positive(av.getDuration() / 1000); } catch (_) {}
      }
      return duration;
    }

    function sync() {
      if (released || !ready || seeking) return;
      if (target !== null) {
        const to = target;
        const initial = resumeSeek;
        target = null;
        seeking = true;
        awaitingClock = null;
        events.seeking(initial); // The native seek owns its timeout until it settles.
        const started = Date.now();
        let done = false;
        const timeout = win.setTimeout(() => {
          if (done) return;
          // The deadline belongs to the UI. Only seekTo's own callback can
          // return the decoder, even after Back, an error, or a title change.
          seekExpired = true;
          log?.record("timeout", Date.now() - started);
          if (released) finishRelease(false);
          else events.error(SEEK_TIMEOUT);
        }, STALL_MS);
        const settled = success => {
          if (done) return;
          done = true;
          win.clearTimeout(timeout);
          seeking = false;
          resumeSeek = false;
          log?.record(seekExpired ? "late" : success ? "success" : "rejected", Date.now() - started);
          if (released) { finish(); return; }
          if (success) {
            confirmed = to;
            awaitingClock = started;
            if (target === to) target = null;
          }
          if (initial && !success) {
            if (muted) events.restartFromStart();
            else waitForClock();
            return;
          }
          if (initial) {
            try { restoreAudio(); } catch (_) { events.restartFromStart(); return; }
            events.resumed(to);
            uncover(true);
          }
          if (target === null && (success || vod)) events.time(confirmed, duration);
          sync();
          if (!success && !released && !seeking) events.notice("This stream could not seek to that position.");
        };
        log?.record(initial ? "resume" : "seek");
        try {
          av.seekTo(Math.max(1, Math.round(to * 1000)), () => settled(true), () => settled(false));
          if (!done) log?.record("sent", Date.now() - started);
        } catch (_) { settled(false); }
        return;
      }
      try {
        if (rect !== appliedRect) { av.setDisplayRect(...rect); appliedRect = rect; }
        if (pendingPicture) {
          try { av.setDisplayMethod(pendingPicture); } catch (_) { events.notice("This picture mode is unavailable."); }
          pendingPicture = null;
        }
        if (wanted && !playing) av.play();
        if (!wanted && playing) av.pause();
        if (released) return;
        playing = wanted;
        if (initialPosition && muted) {
          win.clearTimeout(clockTimeout);
          if (playing) clockTimeout = win.setTimeout(() => events.restartFromStart(), STALL_MS);
        }
        events.state(playing);
      } catch (error) { events.error(error); }
    }

    function prepare(url, resumeAt) {
      if (released) return;
      try {
        log?.record("open");
        av.open(url);
        opened = true;
        av.setListener({
          onbufferingstart() { if (!released) events.buffer(true); },
          onbufferingcomplete() { if (!released) events.buffer(false); },
          oncurrentplaytime(ms) {
            if (!released && !seeking && ready) {
              if (initialPosition) {
                if (!muted || !playing || ms <= 0) return;
                const length = readDuration();
                if (!length && ms < 3000) return;
                win.clearTimeout(clockTimeout);
                if (length > 1 && initialPosition < length) {
                  target = Math.min(initialPosition, length - 1);
                  resumeSeek = true;
                  sync();
                } else events.restartFromStart();
                return;
              }
              if (ms > 0) confirmed = ms / 1000;
              if (awaitingClock != null && playing && ms > 0) {
                log?.record("frame", Date.now() - awaitingClock);
                awaitingClock = null;
              }
              events.time(ms / 1000, readDuration());
              if (!released && playing && ms > 0) events.frame(ms / 1000);
            }
          },
          onstreamcompleted() { if (!released && !seeking) events.end(); },
          onsubtitlechange(duration, text) {
            if (!released && ready && !seeking && !initialPosition && subtitles) events.subtitle(duration, text);
          },
          onerror(error) {
            if (released) return;
            log?.record("error");
            if (!seeking) events.error(error);
          }
        });
        av.setDisplayRect(...rect);
        appliedRect = rect;
        try { av.setDisplayMethod(method); } catch (_) { av.setDisplayMethod("PLAYER_DISPLAY_MODE_LETTER_BOX"); }
        av.prepareAsync(() => {
          if (released) return;
          // Guide/Back can arrive while prepareAsync owns the decoder.
          if (rect !== appliedRect) {
            try { av.setDisplayRect(...rect); appliedRect = rect; } catch (_) { events.error(); return; }
          }
          ready = true;
          log?.record("ready");
          // Allow AVPlay's rebuffer to finish before the widget's 20 s
          // watchdog. Leave initial loading and live buffering unchanged.
          if (vod) { try { av.setTimeoutForBuffering?.(10); } catch (_) {} }
          readDuration();
          events.ready(duration);
          if (initialPosition) {
            if (!duration) { waitForClock(); return; }
            if (duration > 1 && initialPosition < duration) {
              target = Math.min(initialPosition, duration - 1);
              resumeSeek = true;
            } else {
              uncover(true);
              events.resumeUnavailable();
            }
          } else if (resumeAt > 0 && (!duration || resumeAt < duration)) target = resumeAt;
          sync();
        }, error => { if (!released) events.error(error); });
      } catch (error) { events.error(error); }
    }

    return {
      picture(value) {
        if (released) return;
        if (seeking || !ready) pendingPicture = value;
        else av.setDisplayMethod(value);
      },
      bitrate() {
        if (!ready || seeking || released) return 0;
        try { return Number(av.getStreamingProperty("CURRENT_BANDWIDTH")) || 0; } catch (_) { return 0; }
      },
      setRect(value) {
        rect = value;
        if (ready && !released && !seeking) { av.setDisplayRect(...rect); appliedRect = rect; }
      },
      start(url, resumeAt, before) {
        if (vod && resumeAt > 0) {
          initialPosition = resumeAt;
          cover = element(surface, "div", "tvp-resume-cover", "Resuming…");
          cover.setAttribute("role", "status");
          win.TVBrandLoader?.adorn(cover);
        }
        // `before` (optional) runs once the previous decoder has let go and before AVPlay opens:
        // the provider allows one connection, so nothing else may read the stream meanwhile.
        const go = () => {
          if (!before || released) { prepare(url, resumeAt); return; }
          Promise.resolve().then(before).catch(() => {}).then(() => prepare(url, resumeAt));
        };
        const release = nativeReleases.get(av);
        if (!release) { go(); return; }
        log?.record("waiting");
        release.then(free => {
          if (released) return;
          if (free) go(); else events.error(SEEK_TIMEOUT);
        });
      },
      setPlaying(value) { wanted = value; sync(); },
      seek(seconds) { if (!initialPosition) { target = seconds; sync(); } },
      position,
      video() {
        if (!ready || seeking || released) return null;
        try {
          for (const stream of av.getCurrentStreamInfo()) {
            if (stream.type !== "VIDEO") continue;
            const info = JSON.parse(stream.extra_info || "{}");
            const width = Number(info.Width), height = Number(info.Height);
            if (width > 0 && height > 0) return {width, height, bitrate:positive(Number(info.Bit_rate)), codec: String(info.fourCC || "").replace(/^video\/(x-)?/, "")};
          }
        } catch (_) { /* Stream details arrive after the first frames on some streams. */ }
        return null;
      },
      tracks() {
        if (!ready || seeking || released) return [];
        // The index is AVPlay's track identifier, independent of list order.
        let selected = [];
        try { selected = av.getCurrentStreamInfo() || []; } catch (_) {}
        return av.getTotalTrackInfo().filter(t => t.type === "AUDIO" || t.type === "TEXT").map(t => {
          let info = {};
          try { info = JSON.parse(t.extra_info) || {}; } catch (_) {}
          const lang = info.language || info.track_lang || "";
          return {
            type: t.type, index: t.index, language: captionLanguage(lang), channels:Number(info.channels), codec:info.fourCC,
            label: /^[\w -]{1,40}$/.test(lang) ? lang : "Track " + (t.index + 1),
            selected: (t.type !== "TEXT" || subtitles) && selected.some(c => c.type === t.type && c.index === t.index)
          };
        });
      },
      select(type, index) {
        if (seeking || !ready || released) throw new Error();
        if (type === "TEXT") {
          subtitles = false;
          if (index === -1) return;
          av.setSilentSubtitle(false);
        }
        av.setSelectTrack(type, index);
        if (type === "TEXT") subtitles = true;
      },
      release() {
        if (released) return;
        released = true;
        uncover();
        screen.remove();
        if (!seeking) { finish(); return; }
        const pending = new Promise(resolve => { finishRelease = resolve; });
        nativeReleases.set(av, pending);
        // A timed-out decoder remains unavailable until a late callback
        // closes it. New attempts get a prompt answer instead of hanging.
        if (seekExpired) finishRelease(false);
      }
    };
  }

  const hlsScripts = new WeakMap();

  function loadHls(doc) {
    if (doc.defaultView.Hls) return Promise.resolve(doc.defaultView.Hls);
    if (hlsScripts.has(doc)) return hlsScripts.get(doc);
    const script = doc.createElement("script");
    const pending = new Promise((resolve, reject) => {
      script.onload = () => resolve(doc.defaultView.Hls);
      script.onerror = () => { hlsScripts.delete(doc); script.remove(); reject(new Error()); };
      script.src = "vendor/hls.js";
      doc.head.appendChild(script);
    });
    hlsScripts.set(doc, pending);
    return pending;
  }

  function browserEngine(surface, events, extension) {
    const video = element(surface, "video", "tvp-video");
    video.playsInline = true;
    let released = false, wanted = true, attached = false, hls = null, resume = 0, pendingResume = 0;
    function play() {
      if (released || !wanted || !attached) return;
      const attempt = video.play();
      if (attempt) attempt.catch(error => {
        if (released || !wanted || error.name === "AbortError") return;
        if (error.name === "NotAllowedError") {
          wanted = false;
          events.state(false);
          events.notice("Press Play to start.");
        } else events.error();
      });
    }
    function listen(type, fn) {
      video.addEventListener(type, () => { if (!released) fn(); });
    }
    listen("loadedmetadata", () => {
      const duration = positive(video.duration);
      events.ready(duration);
      if (resume > 0) {
        if (!duration || resume < duration) {
          pendingResume = resume;
          try { video.currentTime = resume; }
          catch (_) { pendingResume = 0; events.resumeUnavailable(); }
        } else events.resumeUnavailable();
        resume = 0;
      }
    });
    listen("seeked", () => {
      if (pendingResume && Math.abs(video.currentTime - pendingResume) < 1) events.resumed(video.currentTime);
      pendingResume = 0;
    });
    listen("timeupdate", () => {
      events.time(video.currentTime, video.duration);
      if (!video.paused && !video.seeking && video.readyState >= 2 && video.currentTime > 0) events.frame(video.currentTime);
    });
    listen("playing", () => { if (wanted) events.state(true); });
    for (const tracks of [video.audioTracks, video.textTracks]) if (tracks?.addEventListener) {
      tracks.addEventListener("addtrack", () => { if (!released) events.tracksChanged(); });
    }
    listen("pause", () => { if (!video.ended && !wanted) events.state(false); });
    listen("waiting", () => events.buffer(true));
    listen("canplay", () => events.buffer(false));
    listen("ended", events.end);
    listen("error", () => events.error([({2:"NETWORK", 3:"DECODE", 4:video.readyState ? "NOT_SUPPORTED" : "SRC_NOT_SUPPORTED"})[video.error?.code],
      video.error?.message].filter(Boolean).join(" ")));
    return {
      start(url, resumeAt) {
        resume = resumeAt;
        const hlsSource = /\.m3u8(?:[?#]|$)/i.test(url) || String(extension).toLowerCase() === "m3u8";
        if (hlsSource && !video.canPlayType("application/vnd.apple.mpegurl")) {
          loadHls(surface.ownerDocument).then(Hls => {
            if (released) return;
            if (!Hls || !Hls.isSupported()) { events.error(); return; }
            hls = new Hls({ enableWorker: false, capLevelToPlayerSize: true, backBufferLength: 30 });
            hls.on(Hls.Events.ERROR, (_, data) => {
              if (released || !data.fatal) return;
              const status = data.response?.code || data.networkDetails?.status;
              events.error(Number.isInteger(status) && status >= 400 && status < 600 ? "HTTP_ERROR " + status : undefined);
            });
            hls.on(Hls.Events.MANIFEST_PARSED, () => { attached = true; play(); });
            hls.attachMedia(video);
            hls.loadSource(url);
          }).catch(() => { if (!released) events.error(); });
        } else {
          video.src = url;
          attached = true;
          play();
        }
      },
      setPlaying(value) {
        wanted = value;
        if (wanted) play();
        else video.pause();
      },
      picture(method) { video.style.objectFit = method === "PLAYER_DISPLAY_MODE_FULL_SCREEN" ? "fill" : "contain"; },
      seek(seconds) { pendingResume = 0; video.currentTime = seconds; },
      position() { return video.readyState > 0 ? positive(video.currentTime) : null; },
      video() { return video.videoWidth > 0 ? {width: video.videoWidth, height: video.videoHeight, codec: ""} : null; },
      tracks() {
        const audio = Array.from(video.audioTracks || []).map((track, index) =>
          ({ type: "AUDIO", index, language:captionLanguage(track.language), label: track.label || track.language || "Track " + (index + 1), selected: track.enabled }));
        const text = Array.from(video.textTracks || []).map((track, index) => ({ track, index }))
          .filter(({ track }) => track.kind === "captions" || track.kind === "subtitles")
          .map(({ track, index }) => ({ type: "TEXT", index, language: captionLanguage(track.language),
            label: track.label || track.language || "Track " + (index + 1), selected: track.mode === "showing" }));
        return audio.concat(text);
      },
      select(type, index) {
        if (type === "AUDIO") Array.from(video.audioTracks || []).forEach((t, i) => { t.enabled = i === index; });
        else Array.from(video.textTracks || []).forEach((t, i) => {
          if (t.kind === "subtitles" || t.kind === "captions") t.mode = i === index ? "showing" : "disabled";
        });
      },
      release() {
        released = true;
        if (hls) hls.destroy();
        video.pause();
        video.removeAttribute("src");
        video.load();
        video.remove();
      }
    };
  }

  function following(item, options) {
    if (item.kind !== "episode") return null;
    const episodes = options.episodes || [];
    const i = episodes.findIndex(e => e.id === item.id && e.seriesId === item.seriesId);
    const candidate = options.nextItem || (i >= 0 && episodes[i + 1]);
    return candidate && candidate.kind === "episode" && candidate.id !== item.id ? candidate : null;
  }

  const keyCodes = {
    8: "Back", 13: "Enter", 19: "MediaPause", 27: "Back", 32: "MediaPlayPause",
    37: "ArrowLeft", 38: "ArrowUp", 39: "ArrowRight", 40: "ArrowDown",
    412: "MediaRewind", 413: "MediaStop", 415: "MediaPlay", 417: "MediaFastForward",
    427: "ChannelUp", 428: "ChannelDown", 457: "Info", 458: "Guide", 10009: "Back",
    10073: "ChannelList", 10190: "PreviousChannel",
    10232: "MediaTrackPrevious", 10233: "MediaTrackNext", 10252: "MediaPlayPause"
  };

  const state = typeof module !== "undefined" && module.exports ? require("./state.js") : window.TVState;
  const format = typeof module !== "undefined" && module.exports ? require("./format.js") : window.TVFormat;

  function button(parent, label, click) {
    const node = element(parent, "button", "tvp-button", label);
    node.type = "button";
    node.onclick = click;
    return node;
  }

  function controlLabel(node, label, glyph) {
    if (node.textContent === label) return;
    node.textContent = label;
    const icon = node.ownerDocument.defaultView.TVUI?.icon?.(glyph);
    if (icon) node.prepend(icon);
  }

  function liveBanner(panel) {
    const channel = element(panel, "div", "tvp-live-channel");
    const logo = element(channel, "img", "tvp-live-logo");
    logo.alt = "";
    logo.decoding = "async";
    logo.onerror = () => { logo.hidden = true; };
    const number = element(channel, "strong", "tvp-live-number");
    const name = element(channel, "h2", "tvp-title");
    const pill = element(channel, "span", "tvp-live-pill", "LIVE");
    const current = element(panel, "div", "tvp-live-current");
    const title = element(current, "strong", "tvp-programme");
    const times = element(current, "span", "tvp-programme-time");
    const progress = element(current, "progress", "tvp-programme-progress");
    progress.max = 1;
    progress.setAttribute("aria-label", "Programme elapsed");
    const next = element(panel, "p", "tvp-live-next");
    const empty = element(panel, "p", "tvp-live-empty", "No guide for this channel");
    // The keys a first-time viewer needs, as small key caps: SolarCell keys only.
    const hint = element(panel, "p", "tvp-hint");
    for (const [keys, what] of [["▲▼", "Channel list"], ["CH ▲▼", "Next channel"], ["◀▶", "Controls"]]) {
      const item = element(hint, "span", "tvp-hint-item");
      element(item, "kbd", "tvp-key", keys);
      element(item, "span", "", what);
    }
    return {channel, logo, number, name, pill, current, title, times, progress, next, empty, hint};
  }

  // onReturn(item): Back from full-screen live shows the page that started it (launch.js); false
  // falls back to the Live directory. onExpand(): the viewer chose full screen from a window.
  // resolveLineup(item): the channels CH± walks when a launch carried none (Sports, reminders,
  // Resume, Channel details). excursionMs: how long a mini or background session waits for a return.
  function create({ root, firstControl, provider, store, guide, nowNext, segments, cachedChannel, resolveRecent,
    onGuide, onDetails, onClose, onReturn, onExpand, resolveLineup, excursionMs = 0, activity, viewerScope, audioScope, subtitleAccount, subtitleFeed, catalogId, coldProgress, observedSubtitles,
    channelCopies, diagnostics, matchFeed, visibleChannel = item => !store.isHidden?.(item), matchAlerts = () => true }) {
    const doc = root.ownerDocument, win = doc.defaultView;
    const platform = win.TVPlatform || (typeof require === "function" && require("./platform.js"));
    const captions = captionSettings(win, viewerScope || "device");
    const subs = win.TVSubtitles || (typeof require === "function" && require("./subtitles.js"));
    const feedAPI = win.TVSubtitleFeed || (typeof require === "function" && require("./subtitle-feed.js"));
    const pauseAPI = win.TVLivePause || (typeof require === "function" && require("./live-pause.js"));
    const subFeed = subtitleFeed || (subtitleAccount && feedAPI?.bind(subtitleAccount.session, subtitleAccount.scope, subtitleAccount)) || null;
    let storage;
    try { storage = win.localStorage; } catch (_) {}
    const prefs = subs.preferences(storage, viewerScope || "device");
    // Online subtitles, translation, sync and next-episode work (loaded with the player when
    // signed in; the player works without them).
    const need = (name, file) => win[name] || (typeof require === "function" && require(file));
    const policy = need("TVSubtitlePolicy", "./subtitle-policy.js");
    const online = subFeed && need("TVSubtitleOnline", "./subtitle-online.js");
    const aligner = subFeed && need("TVSubtitleAlign", "./subtitle-align.js");
    const memory = online && online.memory(storage, viewerScope || "device");
    // The file's own track list (names, forced, SDH): AVPlay reports none for subtitle tracks.
    const trackAPI = need("TVMediaTracks", "./media-tracks.js");
    const trackMemory = trackAPI && trackAPI.memory(storage);
    const audioMemory = trackAPI?.audioMemory && trackAPI.audioMemory(storage, audioScope || viewerScope || "device");
    // Rating from the paused screen and the end of a title (rating-prompt.js), signed in only.
    const ratingAPI = activity?.titleRating && need("TVRatingPrompt", "./rating-prompt.js");
    const ratingMemory = ratingAPI && ratingAPI.memory(storage, viewerScope);
    let alignWorker = null, workerIdle = 0, onlineDownUntil = 0;
    const worker = () => {
      win.clearTimeout(workerIdle);
      return alignWorker || (alignWorker = aligner.worker(win));
    };
    // The align worker holds a file's timeline; it goes after a minute without stream sync.
    function retireWorker(now) {
      win.clearTimeout(workerIdle);
      const retire = () => { if (alignWorker && !session?.stream) { alignWorker.close(); alignWorker = null; } };
      if (now) retire(); else if (alignWorker) workerIdle = win.setTimeout(retire, 60000);
    }
    // Next-episode preparations in flight, by media id; cancelled when the player closes.
    const preparing = new Map();
    let session = null, previousFocus = null, ui = null, screenAwake = false;
    let previewing = false, tuneCount = 0, strip = null, sleep = null;
    // How a live session is shown: "fullscreen", "preview" (the Live directory or Guide window),
    // "mini" (a corner picture over any page) or "background" (sound and a chip). Only full
    // screen owns the remote. Moving between them never reopens the decoder.
    let mode = "fullscreen", excursionTimer = 0, leftSide = false;
    let subWrites = Promise.resolve();
    const guides = new Map();
    const personal = () => store.numberedChannels?.().filter(row => visibleChannel(row.item)) || [];
    const recent = () => store.recentChannels?.().filter(visibleChannel) || [];
    const lineup = s => s.options.channels?.length ? s.options.channels : [s.item];

    const matchLimits = {lastOffer:-Infinity};
    let scheduleCache;
    function matchSchedule() {
      if (!(scheduleCache?.until > Date.now())) {
        const entry = scheduleCache = {until:Infinity};
        entry.rows = Promise.allSettled([matchFeed.sportsEvents(), matchFeed.fixtures()]).then(parts => {
          const pages = parts.map(p => p.status === "fulfilled" && Array.isArray(p.value?.items) ? p.value.items : null);
          if (!pages.some(Boolean)) throw new Error("Sports schedule unavailable");
          return win.TVStartup.sportRows(pages[0] || [], pages[1] || []);
        }).finally(() => { entry.until = Date.now() + 55000; });
      }
      return scheduleCache.rows;
    }

    function matchActive(s) {
      return s === session && !previewing && !doc.hidden && doc.visibilityState !== "hidden" && s.state === "playing" && matchFeed.isCurrent();
    }

    function syncMatch(s) {
      if (!matchFeed || !s.live) return;
      if (s.match) { s.match.setActive(matchActive(s)); return; }
      if (s.loadingMatch || !matchActive(s)) return;
      s.loadingMatch = true;
      win.TVStartup.matchMode().then(api => {
        if (!matchActive(s)) return;
        const allowed = channel => !strip && ui.menu.hidden && !s.controls && !s.channelDigits && ui.sleepWarning.hidden &&
          (!channel || visibleChannel(channel) && (!win.TVLibrary || win.TVLibrary.watchable(channel)));
        s.match = api.create({win, feed:matchFeed, item:s.item, event:s.options.matchEvent, limits:matchLimits,
          alerts:matchAlerts, allowed, schedule:matchSchedule,
          interests:() => new Set([...(store.favorites?.() || []), ...recent()].filter(item =>
            item.kind === "live" && visibleChannel(item)).map(item => item.id)),
          async programme() {
            primeGuide([s.item]);
            const airing = rows => rows.find(row => row.start <= Date.now() && row.end > Date.now())?.title;
            const title = airing(await guides.get(s.item.id).rows);
            if (title || !nowNext || !matchActive(s)) return title;
            return airing(upcoming(await providerGuide(s.item)));
          },
          switchChannel:(channel, event) => tuneTo(s, channel, event),
          render(...lines) {
            const layer = ui?.matchLayer;
            if (!layer || session !== s) return;
            for (let i = 0; i < lines.length; i++) {
              const line = layer.children[i];
              if (line.textContent !== lines[i]) line.textContent = lines[i];
            }
            const hidden = !lines.some(Boolean);
            if (layer.hidden !== hidden) layer.hidden = hidden;
          }
        });
        s.match.setActive(true);
      }).catch(() => {}).finally(() => { s.loadingMatch = false; });
    }

    function displayTitle(item) {
      if (item.kind === "episode" && win.TVLibrary?.episodeName) return win.TVLibrary.episodeName(item, item.seriesTitle);
      const title = item.displayTitle || item.title;
      // Some raw names start with the provider stream ID. It is never a channel number.
      if (item.kind !== "live") return win.TVLibrary?.presentation(item, title).title || title;
      const raw = (title || "").normalize("NFKC").trim();
      const clean = raw.split(/\s+/, 1)[0] === String(item.id) ? raw.slice(String(item.id).length).trim() : raw;
      const name = win.TVLibrary?.presentation(item, clean).title || clean;
      // Live presentation peels quality tags. Country/language suffixes can precede them.
      return name.replace(/\s+(DE|EN|FR|ES|AR|IT|PT|NL|TR)$/, "") || name;
    }

    // "S1 E2 · The Long Walk": the code, then the episode's name unless it only says "Episode 2".
    function episodeLine(item) {
      const code = [item.season != null && "S" + item.season, item.number != null && "E" + item.number].filter(Boolean).join(" ");
      const name = displayTitle(item);
      return [code, item.number != null && /^episode\s*\d+$/i.test(name || "") ? "" : name].filter(Boolean).join(" · ");
    }

    function offAir(item) {
      const at = item.offAirAt, now = Date.now();
      return at > 0 && at <= now + 300000 && now - at < 1800000;
    }

    function upcoming(rows) {
      const now = Date.now();
      return (Array.isArray(rows) ? rows : []).filter(row => typeof row?.title === "string" && row.title.trim() &&
        Number.isFinite(row.start) && Number.isFinite(row.end) && row.start > 0 &&
        row.end > Math.max(row.start, now) && row.end <= 8.64e15).sort((a, b) => a.start - b.start).slice(0, 8);
    }

    function providerGuide(item) {
      return guide ? guide(item) : provider.guide?.(item);
    }

    // The catalog now/next feed need not carry the provider archive clock or history.
    function archiveRows(s) {
      if (!(s.item.catchupDays > 0)) return Promise.resolve([]);
      if (!(s.archiveEntry?.until > Date.now())) {
        const entry = s.archiveEntry = {until:Infinity};
        entry.rows = Promise.resolve().then(() => providerGuide(s.item)).then(rows => Array.isArray(rows) ? rows : [])
          .catch(() => []).finally(() => { entry.until = Date.now() + 60000; });
      }
      return s.archiveEntry.rows;
    }

    function archived(s, row) {
      if (!row || !(s.item.catchupDays > 0)) return false;
      if (provider.canArchive) return provider.canArchive(s.item, row);
      const now = Date.now();
      return row.catchup && (!row.channelId || row.channelId === s.item.id) && row.end > row.start &&
        row.start <= now && row.start >= now - s.item.catchupDays * 86400000;
    }

    async function currentArchive(s) {
      const rows = await archiveRows(s), now = Date.now();
      return rows.find(row => row.start <= now && row.end > now && archived(s, row));
    }

    // Returns whether it opened. extra carries the time-shift flag and an archive start minute.
    function reopenChannel(s, program, extra) {
      if (session !== s || store.isHidden?.(s.item) || program && !archived(s, program)) return false;
      open(s.item, {...s.options, program, archiveFrom:undefined, origin:null, ...extra});
      return true;
    }

    async function startOver(s) {
      const program = await currentArchive(s);
      if (s !== session || !s.live || previewing) return;
      if (program) reopenChannel(s, program, {timeshift:true});
      else message(s, "Start over unavailable");
    }

    async function refreshStartOver(s) {
      const program = await currentArchive(s);
      if (session !== s || !s.live || s.state === "error") return;
      ui.restart.hidden = !program;
      ui.bannerRestart.hidden = !program || !s.banner;
    }

    async function previousProgramme(s) {
      const cursor = s.scrub;
      if (cursor.readingPrevious) return;
      cursor.readingPrevious = true;
      const rows = await archiveRows(s);
      cursor.readingPrevious = false;
      if (session !== s || s.scrub !== cursor || cursor.target > 0 || !ui.menu.hidden) return;
      let previous = null;
      for (let i = rows.length - 1; i >= 0; i--) {
        if (rows[i].start < s.options.program.start && archived(s, rows[i])) { previous = rows[i]; break; }
      }
      if (!previous) { finishScrub(s, true); return; }
      finishScrub(s, false);
      const menu = showMenu("Previous programme", ui.timeline);
      button(menu, "Watch from " + format.time(previous.start) + " · " + previous.title,
        () => reopenChannel(session, previous)).focus();
      button(menu, "Back", dismissTracks);
    }

    function finishArchive(s, next) {
      if (session !== s || !s.rolling) return;
      if (!reopenChannel(s, next)) { s.rolling = false; message(s, "Channel unavailable"); }
    }

    async function archiveBoundary(s) {
      if (s.rolling) return;
      s.rolling = true;
      if (continueArchive(s)) return;
      const end = s.options.program.end;
      const rows = end <= Date.now() ? await archiveRows(s) : [];
      // Providers sometimes leave a gap or overlap between consecutive EPG slots.
      const next = rows.find(row => row.start > s.options.program.start && row.end > end && archived(s, row));
      finishArchive(s, next);
    }

    function archiveTime(s) {
      const program = s.options.program;
      const elapsed = (Math.min(Date.now(), program.end) - program.start) / 1000;
      s.duration = Math.max(0, Math.min(elapsed, s.mediaDuration || Infinity));
      const lag = Math.max(0, (Date.now() - program.start) / 1000 - s.position);
      const text = "−" + clock(lag) + " behind live";
      if (ui.delay.textContent !== text) ui.delay.textContent = text;
      // "Behind live" means something while the programme airs or after a live time-shift.
      const shown = !s.pause && (!!s.options.timeshift || program.end > Date.now());
      if (ui.delay.hidden !== !shown) ui.delay.hidden = !shown;
    }

    function primeGuide(items) {
      const missing = [...new Map(items.map(i => [i.id, i])).values()].filter(i => !(guides.get(i.id)?.until > Date.now()));
      if (!missing.length) return;
      const batch = nowNext && Promise.resolve().then(() => nowNext(missing)).catch(() => null);
      for (const item of missing) {
        const entry = {until: Infinity};
        entry.rows = Promise.resolve(batch).then(map => {
          const pair = map?.get(item.id);
          if (pair?.now || pair?.next) return [pair.now, pair.next];
          if (session?.item.id === item.id && item.catchupDays > 0) return archiveRows(session);
          return map ? [] : providerGuide(item);
        }).then(upcoming).catch(() => []).finally(() => { entry.until = Date.now() + 60000; });
        guides.delete(item.id);
        guides.set(item.id, entry);
        if (guides.size > 32) guides.delete(guides.keys().next().value);
      }
    }

    async function updateGuide(s) {
      if (!s.live || s.readingGuide || s.state === "error") return;
      win.clearTimeout(s.guideTimer);
      s.readingGuide = true;
      if (s.item.catchupDays > 0) refreshStartOver(s);
      primeGuide([s.item]);
      const entry = guides.get(s.item.id), rows = await entry.rows;
      s.readingGuide = false;
      if (session !== s || previewing || ui.panel.hidden || s.state === "error") return;
      const now = Date.now(), info = ui.liveInfo;
      const offline = offAir(s.item);
      const current = !offline && rows.find(p => p.start <= now && now < p.end);
      const next = !offline && rows.find(p => current ? p.start >= current.end : p.start > now);
      info.pill.hidden = offline;
      info.current.hidden = !current;
      info.empty.textContent = offline ? "Off air" : "No guide for this channel";
      info.empty.hidden = !!current;
      s.programmeEnd = current?.end;
      info.next.hidden = !next;
      if (current) {
        // "1 h 5 min left", the library's running-time format; rounded up so it never reads 0.
        const left = format.duration(Math.max(1, Math.ceil((current.end - now) / 60000)) * 60);
        info.title.textContent = current.title;
        info.times.textContent = format.range(current.start, current.end) + " · " + left + " left";
        info.progress.value = (now - current.start) / (current.end - current.start);
      }
      if (next) info.next.textContent = "Next " + format.time(next.start) + " " + next.title;
      const boundary = Math.min(entry.until, current?.end || Infinity, next?.start || Infinity);
      s.guideTimer = win.setTimeout(() => updateGuide(s), Math.max(1, Math.min(15000, boundary - now)));
    }

    let previewResize;
    function stopPreviewResize() {
      previewResize?.disconnect();
      previewResize = null;
      win.removeEventListener("resize", positionVideo);
    }
    function positionVideo() {
      const engine = session && session.engine;
      // In the background the opaque page covers the picture; the rectangle stays as it was.
      if (!engine || !engine.setRect || mode === "background") return;
      let rect = fullRect;
      if (previewing) {
        const box = ui.surface.getBoundingClientRect();
        const x = 1920 / win.innerWidth, y = 1080 / win.innerHeight;
        const left = Math.round(box.left * x), top = Math.round(box.top * y);
        rect = [left, top, Math.round(box.right * x) - left, Math.round(box.bottom * y) - top];
      }
      try { engine.setRect(rect); }
      catch (_) { failed(session, "The video window could not be resized. Retry to reconnect."); }
    }

    function attribute(name, on, value = "") {
      if (on) root.setAttribute(name, value); else root.removeAttribute(name);
    }

    // The shared part of every window: the remote goes back to the page, the panel hides.
    function leaveFullscreen() {
      const s = session;
      closeStrip();
      s.banner = false;
      s.tracker?.segment?.("preview","guide_preview");
      previewing = true;
      syncMatch(s);
      s.renderer?.lift(false);
      ui.osdClock.hidden = true;
      clearChannelEntry(s);
      root.setAttribute("data-preview", "");
      root.setAttribute("role", "region");
      root.removeAttribute("aria-modal");
      ui.padKey = null;
      ui.sleepWarning.hidden = ui.menu.hidden = ui.panel.hidden = true;
      ui.expandButton.hidden = false;
      win.clearTimeout(s.chrome);
      win.clearTimeout(s.guideTimer);
      // Switching between the live directory, the guide and the corner also changes the native plane.
      if (win.ResizeObserver && !previewResize) {
        previewResize = new win.ResizeObserver(() => { if (previewing) positionVideo(); });
        previewResize.observe(ui.surface);
      }
      win.addEventListener("resize", positionVideo);
      setMode("preview");
    }

    function windowCaption() {
      if (!ui?.previewStatus) return;
      const corner = mode === "mini" || mode === "background";
      ui.previewStatus.textContent = mode === "mini" ? "Now playing · CH or Play: full screen" :
        mode === "background" ? "Now playing ·" : "OK · Full screen";
      ui.detailsHint.hidden = corner;
      ui.expandButton.setAttribute("aria-label", (corner ? "Now playing: " : "") + ui.previewTitle.textContent + ". Full screen");
      if (mode === "preview" && session) windowGuide(session);
    }

    // The directory window says what's on under the picture (V18): now with its times and a
    // progress line, then next. It reads the same cached guide as the full-screen banner.
    async function windowGuide(s) {
      win.clearTimeout(s.windowGuideTimer);
      const box = ui?.windowNow;
      if (!box || !s.live) return;
      primeGuide([s.item]);
      const entry = guides.get(s.item.id), rows = await entry.rows;
      if (session !== s || mode !== "preview" || ui?.windowNow !== box) return;
      const now = Date.now(), offline = offAir(s.item);
      const current = !offline && rows.find(p => p.start <= now && now < p.end);
      const next = !offline && rows.find(p => current ? p.start >= current.end : p.start > now);
      box.heading.textContent = current ? current.title : "";
      box.times.textContent = current ? format.range(current.start, current.end) : "";
      box.bar.hidden = !current;
      if (current) box.bar.firstChild.style.transform = "scaleX(" + ((now - current.start) / (current.end - current.start)).toFixed(3) + ")";
      box.after.textContent = next ? "Next " + format.time(next.start) + "  " + next.title : "";
      box.hidden = !current && !next;
      const boundary = Math.min(current?.end || Infinity, next?.start || Infinity, now + 60000);
      s.windowGuideTimer = win.setTimeout(() => windowGuide(s), Math.max(1000, boundary - now));
    }

    // Classes on <html> cut the window into the page; data-side moves the corner window clear
    // of the focused control without restyling the page under it.
    function showFullVideo(full) {
      doc.documentElement?.classList.toggle("tv-full-video", full && typeof win.webapis?.avplay?.open === "function");
    }
    function setMode(next, closing = false) {
      mode = next;
      showFullVideo(!closing && next === "fullscreen");
      const html = doc.documentElement;
      html?.classList.toggle("tv-preview", next === "preview");
      html?.classList.toggle("tv-mini", next === "mini");
      if (next !== "mini" && next !== "background") leftSide = false;
      html?.classList.toggle("tv-mini-left", next === "mini" && leftSide);
      attribute("data-side", leftSide, "left");
      attribute("data-mini", next === "mini");
      attribute("data-background", next === "background");
      root.setAttribute("aria-label", next === "fullscreen" ? "Player" : next === "preview" ? "Live preview" : "Now playing");
      windowCaption();
      win.clearTimeout(excursionTimer);
      const s = session;
      // A corner session nobody returns to lets go of the provider's connection.
      if (s && excursionMs > 0 && (next === "mini" || next === "background")) excursionTimer = win.setTimeout(() => {
        if (session === s && (mode === "mini" || mode === "background")) close("timeout");
      }, excursionMs);
    }

    function preview(grid = false) {
      if (!session || !session.live || !onGuide) return false;
      if (previewing) return true;
      if (session.pause) {
        const {item, options} = session;
        close("stop");
        onGuide(item, grid === true, options.channels);
        return true;
      }
      leaveFullscreen();
      onGuide(session.item, grid === true, session.options.channels);
      positionVideo();
      return true;
    }

    // Back from full-screen live: the shell shows the page that started it (onReturn) and picks
    // the window that page uses. Without one, the Live directory as before.
    function leave() {
      if (!session || !session.live || !onGuide || session.pause) return false;
      if (previewing) return true;
      leaveFullscreen();
      const s = session;
      if (!onReturn?.(s.item)) onGuide(s.item, false, s.options.channels);
      if (session === s) positionVideo();
      return true;
    }

    // The shell moves an open window between preview, mini and background as routes change.
    function present(next) {
      if (!session || !session.live || !previewing) return false;
      if (next === "fullscreen") return expand();
      if (!["preview", "mini", "background"].includes(next)) return false;
      if (mode !== next) {
        setMode(next);
        positionVideo();
      }
      return true;
    }

    // The corner window steps to the other side when the focused control sits under it.
    function dodge() {
      if (mode !== "mini" && mode !== "background") return false;
      leftSide = !leftSide;
      attribute("data-side", leftSide, "left");
      if (mode === "mini") doc.documentElement?.classList.toggle("tv-mini-left", leftSide);
      positionVideo();
      return true;
    }

    // clean: back to the picture without opening the button bar.
    function expand(clean = true) {
      if (!previewing) return false;
      session.tracker?.segment?.("expand","live_full");
      previewing = false;
      stopPreviewResize();
      root.removeAttribute("data-preview");
      setMode("fullscreen");
      root.setAttribute("role", "dialog");
      root.setAttribute("aria-modal", "true");
      ui.expandButton.hidden = true;
      syncMatch(session);
      positionVideo();
      if (session.state === "error") errorSheet(session);
      else if (clean) { chrome(false); root.focus(); }
      else controls();
      return true;
    }

    function keepScreenAwake(playing) {
      const common = win.webapis && win.webapis.appcommon;
      if (!common || screenAwake === playing) return;
      try {
        const states = common.AppCommonScreenSaverState;
        common.setScreenSaver(playing ? states.SCREEN_SAVER_OFF : states.SCREEN_SAVER_ON);
        screenAwake = playing;
      } catch (_) {}
    }

    function progress(s, force, completed) {
      if (!s.durable || !s.ready || s.completed || !s.duration) return;
      if (!force && Date.now() - s.lastWrite < CHECKPOINT_MS) return;
      // Regular checkpoints already have the decoder timestamp. Avoid a
      // synchronous AVPlay round trip from inside its time/seek callbacks.
      const observed = force && !completed && s.engine ? s.engine.position() : null;
      const position = completed ? s.duration : Math.min(s.duration, Math.max(s.resumeFloor, observed == null ? s.position : observed));
      if (position <= 0) return;
      const checkpoint = {position, duration:s.duration, completed:!!completed};
      checkpoint.completed = state.finished(checkpoint, s.segments);
      try { store.setProgress(s.item, checkpoint, s.next); }
      catch (_) {
        ui.note.textContent = "The TV could not save your playback position.";
        return;
      }
      s.lastWrite = Date.now();
      s.completed = !!completed;
    }

    function flushActivity() {
      if (activity && activity.flush) activity.flush({respectBackoff: true});
    }

    function release(s, reason = "exit") {
      cancelAutoSync(s);
      s.headerAbort?.abort();
      s.match?.stop();
      // The account's end-of-attempt position must match the local checkpoint,
      // including when a title change interrupts an unconfirmed jump.
      if (s.seeking && s.durable) s.position = s.engine?.position() ?? s.resumeFloor;
      if (s.failure) s.tracker?.finish?.(s.failure.outcome, s.position, s.duration, s.failure.category);
      else s.tracker?.finish?.("exit", s.position, s.duration, undefined, reason === "exit" ? "back" : reason);
      win.clearTimeout(s.clearPausedCue);
      closeSyncStrip(s);
      stopStream(s, true);
      stopTranslation(s);
      s.renderer?.destroy();
      s.renderer = null;
      s.ready = false;
      s.tab = null;
      s.scrub = null;
      if (ui) ui.ghost.hidden = ui.scrubText.hidden = true;
      win.clearTimeout(s.scrubTimer);
      win.clearTimeout(s.resumeTimer);
      win.clearTimeout(s.retryTimer);
      win.clearTimeout(s.clockTimer);
      win.clearTimeout(s.windowGuideTimer);
      win.clearTimeout(s.bannerTimer);
      clearSourceBadge(s);
      win.clearTimeout(s.channelTimer);
      win.clearTimeout(s.pauseTimer);
      win.clearTimeout(s.ratingTimer);
      s.channelDigits = "";
      if (ui) ui.channelEntry.hidden = ui.stall.hidden = true;
      stopStallWatch(s);
      win.clearTimeout(s.chrome);
      win.clearTimeout(s.stallChip);
      win.clearTimeout(s.guideTimer);
      keepScreenAwake(false);
      if (s.engine) {
        const engine = s.engine;
        s.engine = null;
        engine.release();
      }
      flushActivity();
    }

    function close(reason) {
      if (!session) return false;
      const s = session;
      const wasPreview = previewing, wasMode = mode;
      for (const entry of preparing.values()) entry.abort.abort();
      preparing.clear();
      closeStrip();
      sleep = null;
      previewing = false;
      stopPreviewResize();
      root.removeAttribute("data-preview");
      setMode("fullscreen", true);
      session = null;
      try { progress(s, true, false); } finally { release(s, reason === "suspend" || reason?.type === "pagehide" ? "suspend" : "exit"); }
      doc.removeEventListener("visibilitychange", visibility);
      win.removeEventListener("pagehide", close);
      root.hidden = true;
      root.textContent = "";
      if (!wasPreview && previousFocus && previousFocus.isConnected) previousFocus.focus();
      ui = previousFocus = null;
      retireWorker(true);
      if (onClose) onClose(wasPreview, {mode:wasMode, reason:typeof reason === "string" ? reason : "", item:s.item, channels:s.options.channels});
      return true;
    }

    function visibility() {
      if (doc.visibilityState === "hidden") close("suspend");
    }

    // Focus never stays on a control that just hid: it rests on Skip, Up Next or the picture.
    function restFocus() {
      const active = doc.activeElement;
      if (!ui.skip.hidden && active === ui.skip || !ui.sleepWarning.hidden && active === ui.sleepWarning ||
          !ui.upNext.hidden && ([ui.playNow, ui.credits].includes(active) || ui.finale?.contains(active))) return;
      (!ui.skip.hidden ? ui.skip : !ui.upNext.hidden ? ui.playNow : root).focus();
    }

    function syncHeld(s) {
      if (!ui?.held) return;
      const held = !previewing && s.state === "paused" && !s.buffering && !s.seeking && !ui.panel.hidden;
      if (ui.held.hidden === held) ui.held.hidden = !held;
    }

    function chrome(visible) {
      const s = session;
      if (visible) clearSourceBadge(s);
      win.clearTimeout(s.chrome);
      if (visible && (s.pause && !previewing || s.syncStrip)) return; // The paused card or timing strip replaces the panel.
      if (visible && s.state === "error") return; // So does the error dialog.
      if (previewing || s.live && visible && !s.banner && (!s.controls || strip)) return;
      s.renderer?.lift(visible);
      ui.osdClock.hidden = !visible;
      ui.panel.hidden = !visible;
      syncHeld(s);
      if (!visible) {
        s.banner = s.controls = false;
        ui.lastRow = null;
        win.clearTimeout(s.guideTimer);
        hideRating();
        if (s.durable) ui.row.hidden = true; // an info-only panel next time it shows by itself
        if (!strip) restFocus();
        stallNotice(s);
        return;
      }
      if (ui.stall) ui.stall.hidden = true; // the open panel's note says it
      updateGuide(s);
      if (!s.banner && s.state === "playing" && !s.buffering && !s.seeking && ui.menu.hidden) s.chrome = win.setTimeout(() => {
        if (s === session) chrome(false);
      }, HIDE_CONTROLS_MS);
    }

    // Keep the range, the played portion and the spoken value on the same
    // clock. Moving the cursor previews a destination without touching AVPlay.
    function drawPosition(s) {
      const at = s.scrub ? s.scrub.target : s.position;
      const value = Math.floor(at), duration = s.duration || 1;
      if (Number(ui.timeline.max) !== duration) ui.timeline.max = duration;
      if (ui.timeline.hidden || ui.lastSecond === value && ui.lastDuration === duration) return;
      ui.lastSecond = value;
      if (ui.lastDuration !== duration) ui.time.setAttribute("data-hours", String(duration >= 3600));
      ui.lastDuration = duration;
      ui.timeline.value = value;
      ui.timeline.setAttribute("aria-valuetext", clock(at) + " of " + clock(duration));
      ui.played.style.transform = "scaleX(" + Math.min(1, value / duration) + ")";
    }

    const awaitingResume = s => s.durable && s.resumeFloor > 0 && !s.hasPlayed && !s.resumedFrom;

    function refresh() {
      const s = session;
      if (s.shifted) archiveTime(s);
      const resuming = awaitingResume(s);
      const seekable = !s.live && s.ready && s.duration > 0 && !resuming;
      if (ui.toggle) {
        const label = s.state === "ended" ? "Replay" : s.wanted ? "Pause" : "Play";
        controlLabel(ui.toggle, label, label.toLowerCase());
      }

      ui.tracks.disabled = !s.ready || !s.engine;
      ui.timeline.hidden = !seekable;
      if (!s.live) {
        drawPosition(s);
        const time = s.state === "error" ? "" : resuming ? "Resuming…" :
          s.scrub ? clock(s.duration - s.scrub.target) + " left" : clock(s.position) + " / " + clock(s.duration);
        if (ui.time.textContent !== time) ui.time.textContent = time;
      }
      syncHeld(s);
    }

    function clearSourceBadge(s) {
      if (!s.sourceBadge) return;
      win.clearTimeout(s.sourceTimer);
      s.sourceBadge.remove();
      s.sourceBadge = null;
    }

    // Show what is actually decoding (provider "4K" labels are sometimes 1080p) and
    // tell the catalog, like the Android client, for signed-in viewers.
    function measure(s) {
      // Give late stream metadata one more chance during the tune banner.
      // After that, keep the slower cadence for audio-only channels.
      s.measureAt = Date.now() + (s.live && !s.measureAt ? 450 : 3000);
      const video = s.engine && s.engine.video && s.engine.video();
      if (!video || session !== s) return;
      s.measured = true;
      s.bitrate = video.bitrate;
      const label = video.height >= 2000 || video.width >= 3800 ? "4K" : video.height >= 1000 || video.width >= 1900 ? "Full HD" :
        video.height >= 700 ? "HD" : "SD";
      // The panel shows a plain badge; the size and codec belong to the diagnostics line.
      ui.quality.textContent = label;
      s.videoDetail = (label === "4K" ? "4K UHD" : label) + " · " + video.width + "×" + video.height + (video.codec ? " · " + video.codec.toUpperCase() : "");
      ui.quality.hidden = s.live && offAir(s.item);
      // Expanding a preview intentionally leaves the panel closed. When
      // comparing sources, confirm the decoded quality without taking focus
      // or adding a Back press just to dismiss the controls.
      if (s.previewSource && !ui.quality.hidden && ui.panel.hidden) {
        clearSourceBadge(s);
        s.sourceBadge = element(root, "span", "tvp-source-quality", label);
        s.sourceTimer = win.setTimeout(() => clearSourceBadge(s), 2300);
      }
      if (activity && activity.observeVideo) activity.observeVideo(s.item, video.width, video.height);
    }

    const failureMessages = {
      seek:"The TV didn’t finish seeking. Try again in a moment or restart OpenIPTV.",
      refused:"Your provider refused this stream. Another screen may be using your account, or the subscription may have ended. Try again in a minute.",
      unopened:"This stream didn’t open. Your provider may be busy, or this TV may not play its format.",
      network:"The stream lost its connection.", unsupported:"This TV can’t play this stream’s format.",
      unknown:"Something went wrong with this stream."};

    function errorSheet(s) {
      const keepBack = ui.errorBack && doc.activeElement === ui.errorBack;
      const menu = showMenu(s.seekExpired ? "Seeking timed out" : "Couldn’t play this", ui.more);
      menu.className = "tvp-menu tvp-error";
      const alert = win.TVUI?.icon?.("alert", "ui-icon tvp-error-icon");
      if (alert) menu.querySelector("h3")?.prepend(alert);
      ui.panel.hidden = ui.osdClock.hidden = true;
      element(menu, "p", "tvp-error-title", s.live ? [s.item.channelNumber, displayTitle(s.item)].filter(Boolean).join("  ") :
        s.item.kind === "episode" ? [s.item.seriesTitle, episodeLine(s.item)].filter(Boolean).join(" · ") : displayTitle(s.item));
      const reason = element(menu, "p", "tvp-error-reason", s.failureText || failureMessages.unknown);
      reason.setAttribute("role", "alert");
      if (s.live && lineup(s).length > 1) element(menu, "p", "tvp-error-hint", "CH ▲▼  Another channel");
      const retry = button(menu, "Try again", () => {
        if (s.seekExpired && nativeReleases.has(win.webapis?.avplay)) {
          reason.textContent = "The TV is still busy. Restart OpenIPTV or press Back to leave the player.";
          return;
        }
        open(s.item, s.options, s.retryAt);
      });
      if (s.seekExpired && win.location?.reload) button(menu, "Restart OpenIPTV", () => win.location.reload());
      if (s.copy) button(menu, "Try another copy", () => {
        const channels = lineup(s).map(row => row.id === s.item.id ? s.copy : row);
        open(s.copy, {...s.options, channels});
      });
      if (s.next && !s.seekExpired) button(menu, "Next episode", () => next());
      ui.errorBack = button(menu, "Back", close);
      (keepBack ? ui.errorBack : retry).focus();
    }

    function failed(s, error) {
      if (s !== session || ["ended", "error", "reconnecting"].includes(s.state)) return;
      if (s.pause) { releasePaused(s, true); return; } // Resume reconnects; a paused stream may be dropped.
      if (s.lagMs) { s.lagMs = 0; showLag(s); } // A live reconnect returns to the broadcast.
      // The previous programme already ended. Give its guide lookup time to choose the next
      // one. At the stall deadline use the ordinary no-listings fallback, which returns live.
      if (s.rolling) {
        if (error === "TIMEOUT") finishArchive(s);
        return;
      }
      if (s.shifted && error === "TIMEOUT" && continueArchive(s)) return;
      s.seekExpired = error === SEEK_TIMEOUT;
      const kind = s.seekExpired ? "seek" : failureKind(error, win.navigator?.onLine === false);
      // A silent reconnect is part of the same viewer attempt. Report failure if
      // it ends before another advancing frame, preserving engagement if it recovers.
      s.failure = {outcome:error === "TIMEOUT" || s.seekExpired ? "timeout" : "failure",
        category:s.seekExpired || kind === "unsupported" || kind === "unopened" ? "decoder" : kind === "network" ? "network" : "player"};
      const at = Math.max(s.resumeFloor, (s.engine?.position() ?? (s.position + s.archiveOffset)) - s.archiveOffset);
      if (s.seekExpired) s.position = at;
      s.retryAt = s.live ? 0 : Math.max(0, at - 5);
      progress(s, true, false);
      // Silent reconnects: live TV keeps rejoining the broadcast with backoff (a live
      // event's stream drops now and then); a title gets one. The budget re-arms once
      // playback has run steadily again (frame()), so a later drop reconnects too.
      const budget = s.live ? LIVE_RECONNECTS : 1;
      if ((s.reconnects || 0) < budget && (kind === "network" || kind === "unknown")) {
        s.retried = true;
        s.reconnects = (s.reconnects || 0) + 1;
        s.steadySince = null;
        s.state = "reconnecting";
        syncMatch(s);
        s.tracker?.idle?.(true);
        s.lastFrame = null;
        s.measured = s.decoderBuffering = false;
        s.measureAt = 0;
        s.ready = false;
        s.scrub = null;
        ui.ghost.hidden = ui.scrubText.hidden = true;
        win.clearTimeout(s.scrubTimer);
        stopStallWatch(s);
        if (s.engine) { s.engine.release(); s.engine = null; }
        s.renderer.setPlaying(false);
        s.renderer.seek(s.retryAt);
        s.appliedCaptionIndex = undefined;
        s.embedded = false;
        s.checkCaptionsAt = 0;
        keepScreenAwake(false);
        ui.note.textContent = "Reconnecting…";
        s.rejoining = true;
        stallNotice(s);
        const hadMenu = !ui.menu.hidden || !!ui.padKey || !!s.tab;
        s.tab = null;
        ui.sheetTabs = ui.sheetBody = null;
        ui.menuBack = null;
        ui.padKey = null;
        ui.menuOpener = null;
        ui.menu.hidden = true;
        if (hadMenu && !previewing) root.focus({preventScroll: true});
        hideNext();
        s.lastBingeFrame = null;
        s.retryTimer = win.setTimeout(() => {
          if (s === session) { s.state = "loading"; showBuffer(s, true); s.connect(s.retryAt); }
        }, s.live ? Math.min(350 * 2 ** (s.reconnects - 1), 8000) : 350);
        return;
      }
      release(s);
      closeStrip();
      s.controls = true;
      s.banner = false;
      ui.row.hidden = ui.line.hidden = true; // nothing plays: no Pause, no timeline; the dialog has the actions
      hideNext();
      ui.skip.hidden = true;
      s.state = "error";
      s.wanted = false;
      tickClock(s);
      if (session !== s) return;
      s.failureText = win.navigator?.onLine === false ? "The TV is offline. Check its internet connection, then try again." : failureMessages[kind];
      ui.note.textContent = "";
      ui.previewStatus.textContent = "Couldn’t play this · OK for options";
      refresh();
      if (!previewing) errorSheet(s);
      if (s.live && channelCopies) Promise.resolve().then(() => channelCopies(s.item)).then(copies => {
        if (s !== session || s.state !== "error") return;
        s.copy = copies?.find(item => item?.kind === "live" && item.id !== s.item.id && !store.isHidden?.(item));
        if (s.copy && !previewing) errorSheet(s);
      }).catch(() => {});
    }

    function stopStallWatch(s) {
      win.clearTimeout(s.stall);
      s.stall = null;
    }

    function watchForStall(s) {
      stopStallWatch(s);
      s.frameAt = null;
      // Buffer notifications can be absent, duplicated or complete before a single frame.
      // Keep one deadline. Moving frames update a timestamp without scheduling work per frame.
      function check() {
        if (s !== session) return;
        if (s.state === "playing") {
          const now = win.performance?.now() ?? Date.now();
          const remaining = s.frameAt === null ? 0 : STALL_MS - (now - s.frameAt);
          if (remaining > 0) {
            s.stall = win.setTimeout(check, remaining);
            return;
          }
          // A busy widget can miss clock events while the hardware keeps showing video.
          const position = s.engine?.position();
          if (position > (s.lastFrame ?? 0)) {
            s.lastFrame = position;
            s.frameAt = now;
            s.stall = win.setTimeout(check, STALL_MS);
            return;
          }
        }
        win.TVPlayerLog?.record("stall");
        failed(s, "TIMEOUT");
      }
      s.stall = win.setTimeout(check, STALL_MS);
    }

    function showBuffer(s, busy) {
      s.buffering = busy;
      if (busy) s.steadySince = null;   // a stall restarts the steady-playback clock
      s.renderer?.setPlaying(s.state === "playing" && !busy && !s.scrub && !s.seeking);
      if (busy) s.lastBingeFrame = null;
      if (busy && s.tracker) { s.tracker.idle(); s.tracker.stall?.(); }
      ui.note.textContent = busy && !s.seeking ? "Buffering…" : Date.now() < s.resumeNoteUntil ? resumeNotice : "";
      if (!ui.panel.hidden) chrome(true);
      win.clearTimeout(s.stallChip);
      if (!busy) stallNotice(s);
      else if (ui.panel.hidden) s.stallChip = win.setTimeout(() => {
        if (session === s && s.buffering) stallNotice(s);
      }, STALL_CHIP_MS);
    }

    // A rebuffer after a jump can arrive after Back. Keep the controls
    // dismissed and show just a status chip for waits longer than 1.6 s.
    function stallNotice(s) {
      if (!ui?.stall || session !== s) return;
      const stalled = !previewing && !s.pause && !s.syncStrip && !s.seeking && ui.panel.hidden &&
        (s.buffering || s.state === "reconnecting");
      if (stalled) ui.stall.textContent = s.rejoining ? "Reconnecting…" : "Buffering…";
      if (ui.stall.hidden === stalled) ui.stall.hidden = !stalled;
    }

    function next(automatic = false) {
      const s = session;
      if (!s?.next) return;
      const previous = s.item.seriesId && s.item.seriesId === s.next.seriesId && s.item.id !== s.next.id && s.tracker?.link ?
        {session:s.tracker.link.session, mediaId:s.tracker.mediaId, kind:automatic === true ? "auto_next" : "manual_next"} : undefined;
      open(s.next, {episodes:s.options.episodes, copyKeys:s.options.copyKeys, origin:null, previous, contextLink:s.tracker?.link});
    }

    function mediaCommand(command) {
      const s = session;
      if (!s || previewing) return false;
      if (command === "play" || command === "pause") {
        if (s.scrub) finishScrub(s, false);
        if (command === "play" && s.pause) {
          if (!ui.menu.hidden && s.tab) dismissTracks();
          resumeLive(s);
          return true;
        }
        if (command === "pause" && (s.pause || pauseLive(s) || (s.live && pauseAPI && (!s.ready || s.state !== "playing")))) return true;
        const wanted = command === "play";
        if (s.wanted !== wanted || wanted && !s.engine && s.state !== "reconnecting") setPlaying(wanted);
        else if (!wanted && !s.live && s.state === "paused" && ui.panel.hidden && !s.syncStrip && ui.toggle) showControls(s, ui.toggle);
        return true;
      }
      if (command === "next" && s.shifted) return goLive(s);
      if (!s.ready) return false;
      if (command === "next") {
        if (s.next) next();
        else return false;
        return true;
      }
      if (command === "previous") {
        if (s.live) return tune(0);
        const queue = s.options.episodes || [], index = queue.findIndex(e => e.id === s.item.id && e.seriesId === s.item.seriesId);
        if (s.item.kind !== "episode" || index <= 0) return false;
        open(queue[index-1], {episodes:queue, copyKeys:s.options.copyKeys, origin:null});
        return true;
      }
      return false;
    }

    function controls() {
      closeStrip();
      ui.menu.hidden = true;
      ui.padKey = null;
      const s = session;
      if (s.pause && !previewing) { showPause(s); return; }
      s.banner = false;
      s.controls = true;
      ui.row.hidden = false;
      ui.line.hidden = s.live;
      if (ui.liveInfo) ui.liveInfo.hint.hidden = ui.bannerRestart.hidden = true;
      chrome(true);
      (ui.channels || ui.toggle).focus();
    }

    // The live keys legend shows on the first three full-screen tunes on this TV, then never again.
    const legendKey = "openiptv.tv.liveLegend.v1";
    function legendDue() {
      let shown = tuneCount;
      try { if (storage) shown = Math.max(shown, Number(storage.getItem(legendKey)) || 0); } catch (_) {}
      if (shown >= 3) return false;
      tuneCount = shown + 1;
      try { storage?.setItem(legendKey, String(tuneCount)); } catch (_) {}
      return true;
    }

    function resetOSD(s) {
      s.previewSource = previewing && s.options.fromSource;
      ui.menu.hidden = true;
      ui.menu.className = "tvp-menu";
      ui.padKey = null;
      ui.pause?.hide();
      if (ui.liveNow) ui.liveNow.hidden = true;
      ui.quality.hidden = true;
      ui.quality.textContent = ui.note.textContent = "";
      ui.panel.hidden = previewing;
      ui.osdClock.hidden = ui.panel.hidden;
      if (s.live) {
        const info = ui.liveInfo, item = s.item, list = lineup(s);
        const index = s.channelIndex;
        primeGuide(index === -1 ? [item] : [item, ...list.slice(Math.max(0, index - 2), index + 3)]);
        ui.restart.hidden = ui.bannerRestart.hidden = true;
        if (ui.matchLayer) ui.matchLayer.hidden = true;
        info.name.textContent = displayTitle(item);
        ui.previewTitle.textContent = [item.channelNumber, info.name.textContent].filter(Boolean).join("  ");
        windowCaption();
        info.number.textContent = String(item.channelNumber ?? "");
        info.number.hidden = !info.number.textContent;
        info.logo.hidden = !/^https?:\/\//i.test(item.image || "");
        if (!info.logo.hidden) info.logo.src = item.image;
        else info.logo.removeAttribute("src");
        info.title.textContent = info.next.textContent = info.times.textContent = "";
        info.current.hidden = info.next.hidden = true;
        info.pill.hidden = offAir(item);
        info.empty.textContent = info.pill.hidden ? "Off air" : "No guide for this channel";
        info.empty.hidden = false;

        s.banner = !previewing;
        info.hint.hidden = !s.banner || !legendDue();
        ui.row.hidden = ui.line.hidden = true;
        if (s.banner) s.bannerTimer = win.setTimeout(() => {
          if (s === session && s.banner) chrome(false);
        }, 4000);
        if (strip) {
          for (const row of strip.rows) row.setAttribute("aria-current", String(strip.items[row.index]?.id === item.id));
          const at = strip.items.findIndex(i => i.id === item.id);
          if (at >= 0 && at !== strip.index) {
            strip.index = at;
            if (at < strip.first || at >= strip.first + strip.rows.length) {
              strip.first = Math.max(0, Math.min(at - 4, strip.items.length - strip.rows.length));
              strip.rows.forEach((row, i) => bindStripRow(strip, row, strip.first + i));
              loadStripGuides(strip);
            }
            focusStrip();
          }
        }
      } else if (s.item.kind === "episode") {
        const apply = rows => {
          if (session !== s || !s.renderer || !Array.isArray(rows)) return;
          s.segments = rows.filter(r => ["intro", "credits", "outro", "recap", "preview", "commercial"].includes(r?.type) &&
            Number.isFinite(r.start) && Number.isFinite(r.end) && r.start >= 0 && r.end > r.start && r.end <= 86400);
          drawMarkers(s);
          binge(s, s.position, false);
        };
        if (s.item.segments?.length) apply(s.item.segments);
        else if (segments) Promise.resolve().then(() => segments(s.item)).then(rows => apply(rows.map(r =>
          ({type:String(r?.type).toLowerCase(), start:r?.start_ms / 1000, end:r?.end_ms / 1000})))).catch(() => {});
      }
      // A film or episode opens with its title and timeline only; the buttons come with a key.
      if (s.durable) ui.row.hidden = true;
      tickClock(s);
    }

    function tune(direction) {
      const s = session;
      if (!s.live) return false;
      if (!direction) {
        if (s.options.previousChannel) return tuneTo(s, s.options.previousChannel);
        const ref = recent().find(i => i.id !== s.item.id);
        if (ref) recall(s, ref);
        return !!ref;
      }
      const list = lineup(s);
      if (list.length < 2) {
        // A bare launch's channel list may still be on its way (resolveLineup).
        if (!s.lineup) return false;
        s.lineup.then(() => { if (session === s && !s.lineup) tune(direction); });
        return true;
      }
      const index = s.channelIndex < 0 && direction < 0 ? 0 : s.channelIndex;
      return tuneTo(s, list[(index + direction + list.length) % list.length]);
    }

    function tuneTo(s, item, matchEvent) {
      if (session !== s || !item || item.kind !== "live" || item.id === s.item.id || !visibleChannel(item)) return false;
      if (item.recentRef) { recall(s, item); return true; }
      open(item, { matchEvent, channels: s.options.channels, previousChannel: s.remembered ? s.item : s.options.previousChannel, origin: null });
      return true;
    }

    async function recall(s, ref, current = () => true) {
      const request = s.recallRequest = (s.recallRequest || 0) + 1;
      const item = lineup(s).find(i => i.id === ref.id && !i.recentRef) || personal().find(n => n.item.id === ref.id && !n.item.recentRef)?.item ||
        await Promise.resolve().then(() => resolveRecent?.(ref)).catch(() => null);
      if (session !== s || s.recallRequest !== request || !current()) return;
      if (item) tuneTo(s, item);
      else message(s, "Channel unavailable");
    }

    const groups = ["Current lineup", "Your numbers", "Recent"];
    function closeStrip() {
      if (!strip) return;
      win.clearTimeout(strip.timer);
      win.clearTimeout(strip.guideWork);
      strip = null;
      ui.stripBox.hidden = true;
      ui.panel.removeAttribute("data-with-strip");
      ui.stripBox.textContent = "";
    }

    function openStrip(group = 0) {
      closeStrip();
      const s = session;
      if (!ui.menu.hidden || ui.padKey || s.tab) {
        s.tab = null;
        ui.sheetTabs = ui.sheetBody = null;
        ui.menuBack = null;
        ui.padKey = null;
        ui.menuOpener = null;
        ui.menu.hidden = true;
      }
      if (s.pause && ui.pause?.visible()) { ui.pause.dismiss(); renderPause(s); }
      s.banner = s.controls = false;
      chrome(false);
      const box = ui.stripBox;
      box.textContent = "";
      box.hidden = false;
      ui.panel.setAttribute("data-with-strip", "");
      const slots = group === 1 ? personal() : [];
      const items = group === 1 ? slots.map(n => n.item) : group === 2 ? recent() : lineup(s);
      const view = strip = {group, items, slots, index:Math.max(0, items.findIndex(i => i.id === s.item.id)), revision:0};
      element(box, "h2", "tvp-track-title", groups[group]);
      if (!items.length) element(box, "p", "", group === 1 ? "Add a channel to My list to give it a number." : "No recent channels.");
      view.list = element(box, "div", "tvp-strip-list");
      view.list.setAttribute("role", "listbox");
      view.list.setAttribute("aria-label", groups[group]);
      view.list.tabIndex = 0;
      view.rows = Array.from({length:Math.min(9, items.length)}, (_, slot) => {
        const row = button(view.list, "", () => { view.index = row.index; selectStrip(); });
        row.className += " tvp-strip-row";
        row.id = "tvp-channel-slot-" + slot;
        row.tabIndex = -1;
        row.setAttribute("role", "option");
        row.nameLine = element(row, "strong");
        row.programme = element(row, "span");
        return row;
      });
      view.groupButton = button(box, "Switch list", () => openStrip((group + 1) % groups.length));
      view.guideButton = button(box, "Channel guide", stripGuide);
      view.guideButton.hidden = !items.length;
      view.controls = button(box, "Player controls", controls);
      view.guide = element(box, "div", "tvp-strip-guide");
      view.guide.hidden = true;
      view.first = Math.max(0, Math.min(view.index - 4, items.length - view.rows.length));
      view.rows.forEach((row, i) => bindStripRow(view, row, view.first + i));
      loadStripGuides(view);
      focusStrip();
    }

    function bindStripRow(view, row, index) {
      const item = view.items[index];
      const number = view.slots[index]?.number ?? item.channelNumber;
      row.index = index;
      row.needsGuide = true;
      row.nameLine.textContent = [number, displayTitle(item)].filter(Boolean).join("  ");
      row.programme.textContent = "";
      row.setAttribute("aria-current", String(item.id === session.item.id));
    }

    function loadStripGuides(view) {
      if (strip !== view) return;
      const pending = view.rows.filter(row => row.needsGuide);
      primeGuide(pending.map(row => view.items[row.index]));
      for (const row of pending) {
        row.needsGuide = false;
        const index = row.index;
        guides.get(view.items[index].id).rows.then(rows => {
          if (strip !== view || row.index !== index) return;
          const now = Date.now();
          row.programme.textContent = rows.find(p => p.start <= now && p.end > now)?.title || "No guide";
        });
      }
    }

    function focusStrip() {
      if (!strip.guide.hidden) strip.guide.hidden = true;
      const row = strip.rows[strip.index - strip.first];
      if (strip.cursor !== row) {
        strip.cursor?.setAttribute("aria-selected", "false");
        if (row) {
          row.setAttribute("aria-selected", "true");
          strip.list.setAttribute("aria-activedescendant", row.id);
        }
        strip.cursor = row;
      }
      // Keep DOM focus on the list. Crossing rows must not run shell focus/scroll handlers.
      const target = row ? strip.list : strip.groupButton;
      if (doc.activeElement !== target) target.focus({preventScroll:true});
    }

    function moveStrip(delta) {
      const v = strip, index = v.index + delta;
      if (index < 0 || index >= v.items.length) return;
      v.index = index;
      v.revision++;
      if (index < v.first || index >= v.first + v.rows.length) {
        const forward = delta > 0;
        const row = forward ? v.rows.shift() : v.rows.pop();
        v.list.insertBefore(row, forward ? null : v.rows[0]);
        if (forward) v.rows.push(row); else v.rows.unshift(row);
        v.first += delta;
        bindStripRow(v, row, index);
        // During a held key, fetch only rows still visible once the cursor settles.
        win.clearTimeout(v.guideWork);
        v.guideWork = win.setTimeout(() => loadStripGuides(v), 100);
      }
      focusStrip();
    }

    function stripGuide() {
      const v = strip, item = v?.items[v.index];
      if (!item) return;
      win.clearTimeout(v.timer);
      const revision = ++v.revision;
      v.guide.hidden = false;
      v.guide.textContent = "";
      element(v.guide, "h3", "", displayTitle(item));
      const body = element(v.guide, "div", "", "Loading guide…");
      button(v.guide, "Back to channels", focusStrip).focus();
      primeGuide([item]);
      const cached = guides.get(item.id).rows;
      const rows = nowNext && guide ? Promise.resolve().then(() => guide(item)).then(upcoming)
        .then(list => list.length ? list : cached).catch(() => cached) : cached;
      rows.then(list => {
        if (strip !== v || revision !== v.revision) return;
        body.textContent = list.length ? "" : "No guide for this channel";
        for (const p of list) element(body, "p", "", format.time(p.start) + "  " + p.title);
      });
    }

    async function selectStrip() {
      const v = strip, item = v.items[v.index];
      if (!item) return;
      if (item.id === session.item.id) {
        closeStrip();
        if (session.pause) showPause(session);
        else chrome(false);
        return;
      }
      const revision = ++v.revision;
      if (v.group === 2 || item.recentRef) await recall(session, item, () => strip === v && revision === v.revision);
      else tuneTo(session, item);
      if (strip !== v || revision !== v.revision) return;
      for (const row of v.rows) row.setAttribute("aria-current", String(v.items[row.index].id === session.item.id));
      focusStrip();
      v.timer = win.setTimeout(() => { if (strip === v) { closeStrip(); root.focus(); } }, 3000);
    }

    function stripKey(key, event) {
      const v = strip;
      win.clearTimeout(v.timer);
      if (!v.guide.hidden) {
        if (key === "ArrowLeft" || key === "Enter" && !event.repeat) focusStrip();
        return true;
      }
      const actions = [v.groupButton, ...(!v.guideButton.hidden ? [v.guideButton] : []), v.controls];
      const actionIndex = actions.indexOf(doc.activeElement);
      if (key === "Tab") {
        const buttons = [...(v.rows.length ? [v.list] : []), ...actions];
        const i = buttons.indexOf(doc.activeElement);
        buttons[(i + (event.shiftKey ? -1 : 1) + buttons.length) % buttons.length].focus();
      } else if (key === "ArrowLeft") openStrip((v.group + 1) % groups.length);
      else if (key === "ArrowRight") { if (v.items.length) stripGuide(); else controls(); }
      else if (key === "ArrowDown") {
        if (actionIndex >= 0) { if (actionIndex + 1 < actions.length) actions[actionIndex + 1].focus(); }
        else if (!v.items.length || v.index >= v.items.length - 1) actions[0]?.focus();
        else moveStrip(1);
      } else if (key === "ArrowUp") {
        if (actionIndex > 0) actions[actionIndex - 1].focus();
        else if (actionIndex === 0) { if (v.rows.length) focusStrip(); }
        else moveStrip(-1);
      } else if (key === "Enter" && !event.repeat) {
        if (doc.activeElement === v.list) selectStrip();
        else if (actionIndex >= 0) doc.activeElement.click();
      }
      return true;
    }

    function message(s, text) {
      ui.channelEntry.textContent = text;
      ui.channelEntry.hidden = false;
      s.channelTimer = win.setTimeout(() => { if (s === session) clearChannelEntry(s); }, 2000);
    }

    function clearChannelEntry(s) {
      win.clearTimeout(s.channelTimer);
      s.channelDigits = "";
      ui.channelEntry.hidden = true;
    }

    function commitChannel(s) {
      if (s !== session || !s.channelDigits) return;
      const digits = s.channelDigits;
      clearChannelEntry(s);
      const item = personal().find(n => n.number === Number(digits))?.item ||
        lineup(s).find(row => matchesChannelNumber(row, digits));
      if (item) { tuneTo(s, item); return; }
      const revision = s.digitRevision;
      const resolved = cachedChannel?.(digits);
      if (!resolved) { message(s, "No channel " + digits); return; }
      Promise.resolve(resolved).then(item => {
        if (session !== s || revision !== s.digitRevision) return;
        if (item) tuneTo(s, item);
        else message(s, "No channel " + digits);
      }).catch(() => { if (session === s && revision === s.digitRevision) message(s, "No channel " + digits); });
    }

    function enterDigit(s, digit) {
      win.clearTimeout(s.channelTimer);
      s.digitRevision = (s.digitRevision || 0) + 1;
      s.channelDigits = (s.channelDigits + digit).slice(-12);
      ui.channelEntry.textContent = s.channelDigits;
      ui.channelEntry.hidden = false;
      s.channelTimer = win.setTimeout(() => commitChannel(s), CHANNEL_ENTRY_MS);
    }

    function captionStyle(s) {
      const tv = subs.tvStyle(win.tizen?.tvinfo), saved = prefs.get().style, overrides = prefs.styleOverrides();
      const style = {...subs.DEFAULT_STYLE, size:tv.size};
      for (const key of overrides) style[key] = saved[key];
      if (overrides.includes("background")) tv.fill = tv.edge = "";
      s.renderer.setTVPaint(tv);
      return s.renderer.setStyle(style);
    }

    // Audio: the viewer's pick for this film, series or channel (this session's, else remembered
    // on this TV), else the household rule in media-tracks.js (the original language), else the
    // TV's audio language, else the file's own default.
    const audioKeyOf = item => item.kind === "episode" && item.seriesId ? "series:" + item.seriesId :
      item.id && ["movie", "episode", "live"].includes(item.kind) ? item.kind + ":" + item.id : "";
    function localAudio(s) {
      if (!audioMemory) return null;
      const roots = (s.item.kind === "episode" ? s.item.seriesWork : s.item.work)?.roots;
      const aliases = (s.options.copyKeys || []).slice();
      if (Array.isArray(roots)) {
        for (const id of roots) if (/^1:(movie|series):/.test(id)) aliases.push(id.slice(2));
      }
      const saved = audioMemory.lookup(s.audioKey, aliases, s.audioEpisode);
      s.audioSavedAt = saved?.changedAt || 0;
      return saved?.choice || null;
    }
    function restoreAudio(s, choice) {
      if (!choice || session !== s || s.audioChoice?.picked || choice.changedAt <= s.audioSavedAt) return;
      const language = trackAPI?.languageTag?.(choice.language) || "";
      if (!language) return;
      s.audioChoice = {language, channels:choice.channels, commentary:choice.commentary, description:choice.description};
      s.audioChecks = s.checkAudioAt = 0;
      applyAudio(s);
      if (s.tab) refreshSheet(s);
    }
    function applyAudio(s) {
      if (!s.ready || !s.engine || Date.now() < s.checkAudioAt) return;
      s.checkAudioAt = Date.now() + (++s.audioChecks < 5 ? 1500 : 30000);
      const tracks = tracksOf(s, "AUDIO");
      const pick = trackAPI?.chosenAudio ? trackAPI.chosenAudio(tracks, s.audioChoice) :
        s.audioChoice && tracks.find(t => t.index === s.audioChoice.index);
      const wanted = pick || (s.audioChoice?.picked ? null : trackAPI?.defaultAudio ?
        trackAPI.defaultAudio(tracks, {original:s.item.originalLanguage, tvLanguage:s.audioLanguage, live:s.live}) :
        s.audioLanguage && tracks.find(t => t.language.split("-")[0] === s.audioLanguage.split("-")[0]));
      if (!wanted) return;
      try {
        if (!wanted.selected) s.engine.select("AUDIO", wanted.index);
        s.checkAudioAt = Infinity;
      } catch (_) { /* Some TVs enumerate tracks before the decoder can select one; seeks refuse too. */ }
    }

    // A pick from the sheet: remembered for the title (the next episode, the channel next time),
    // applied now or, while AVPlay refuses (a seek), from the next playhead report. The row shows
    // the pick until AVPlay confirms; a pick it doesn't take says so.
    function chooseAudio(s, t) {
      cancelAutoSync(s);
      if (s.timingSource === "audio") stopStream(s);
      s.audioChoice = {language:t.language, channels:Number.isInteger(t.channels) ? t.channels : 0, index:t.index,
        commentary:!!t.commentary, description:!!t.description, picked:Date.now()};
      audioMemory?.set(s.audioKey, s.audioChoice, s.audioEpisode);
      if (s.durable && s.mediaId && subFeed?.saveAudio && s.audioChoice.language) {
        subFeed.saveAudio(s.mediaId, s.audioChoice).catch(() => { /* The viewer's local choice still applies. */ });
      }
      s.audioPending = t.index;
      s.audioChecks = 0;
      s.checkAudioAt = 0;
      applyAudio(s);
      refreshSheet(s);
      win.setTimeout(() => verifyAudio(s, t, 0), 2500);
    }
    function verifyAudio(s, t, tries) {
      if (session !== s || s.audioPending !== t.index) return;
      const playing = tracksOf(s, "AUDIO").find(x => x.selected);
      const taken = playing ? playing.index === t.index : s.checkAudioAt === Infinity;
      if (!taken && tries < 3) { win.setTimeout(() => verifyAudio(s, t, tries + 1), 2500); return; }
      s.audioPending = null;
      if (!taken) note(s, "This video didn’t switch to " + t.label + ". Try again in a moment.");
      refreshSheet(s);
    }

    function settingsChanged() {
      const s = session;
      if (!s?.renderer) return;
      captionStyle(s);
      const language = captionLanguage(platform?.menuValue(win, "PRIMARY_AUDIO_LANGUAGE_KEY"));
      if (language !== s.audioLanguage) {
        s.audioLanguage = language;
        if (!s.audioChoice) { s.checkAudioAt = 0; applyAudio(s); }
      }
      if (!s.selection && !s.fileId && !s.subRevision && !prefs.hasChoice() && !prefs.seriesLanguage(s.seriesKey)) {
        s.caption = captions.current();
        s.checkCaptionsAt = 0;
        applyCaptions(s);
      }
      if (s.tab) refreshSheet(s);
    }

    // ---------------------------------------------------------------- subtitles
    // Order on open: this title's own choice (account, or this TV for files the account can't
    // hold), a subtitle prepared while the previous episode played, then the language the viewer
    // reads this series (or anything) in: the video's own track when it has that language,
    // otherwise the best online file for exactly this title, found and loaded automatically.

    const seriesCatalogId = s => s.item.kind === "episode" && s.item.seriesId &&
      catalogId?.({kind:"series", id:s.item.seriesId, title:s.item.seriesTitle}) || "";
    const languageName = tag => subs.trackLabel(0, tag);
    const searchable = s => !!(subFeed?.search && policy && s.mediaId && s.durable && Date.now() >= onlineDownUntil);
    function note(s, text) {
      if (session !== s || !ui) return;
      ui.note.textContent = text;
      chrome(true);
    }
    // One quiet line at the top left that outlives the controls: "Arabic subtitles · translating
    // 6 of 17", then "ready" for a few seconds, or the failure in words a little longer.
    function subStatus(s, text, kind = "", ms = 0) {
      if (session !== s || !ui?.subStatus) return;
      win.clearTimeout(ui.subStatusTimer);
      if (ui.subStatus.textContent !== text) ui.subStatus.textContent = text;
      ui.subStatus.className = "tvp-sub-status" + (kind ? " is-" + kind : "");
      ui.subStatus.hidden = !text;
      if (text && ms) ui.subStatusTimer = win.setTimeout(() => { if (session === s) ui.subStatus.hidden = true; }, ms);
    }
    const translationProgress = job => job.known && job.total ? " " + Math.min(job.done, job.total) + " of " + job.total : "…";
    const translationError = error => policy.translationError(error, {time:format.time});

    function prepareSubtitles(s) {
      subStatus(s, "");
      const local = prefs.get();
      const series = s.item.seriesId && ("series:" + s.item.seriesId);
      s.seriesKey = series;
      const language = series && prefs.seriesLanguage(series);
      s.caption = language ? {enabled:language !== "off", language} : prefs.hasChoice() ? local : captions.current();
      s.offset = 0;
      s.subRevision = 0;
      s.seenCues = [];
      s.observed = s.item.subtitleTracks || [];
      s.preferredTarget = s.caption?.language || local.language;
      s.mediaId = catalogId ? catalogId(s.item) : s.item.catalogId;
      s.online = new Map();
      s.playedMs = 0;
      if (!subFeed || !s.mediaId || !s.durable) return;
      s.seriesId = seriesCatalogId(s);
      const active = () => session === s && !!s.renderer;
      observeSubtitleTracks(s);
      // Start playback independently. A single read covers the movie or both
      // the episode and its series. Older catalogs only know subtitle choices.
      const snapshot = subWrites.then(async () => {
        if (!active()) return {};
        if (subFeed.vodPreferences) {
          try { return await subFeed.vodPreferences(s.mediaId, s.seriesId); }
          catch (error) { if (error.status !== 404 || !subFeed.preference) return {}; }
        }
        const [subtitle, seriesSubtitle] = await Promise.all([subFeed.preference(s.mediaId, true).catch(() => null),
          s.seriesId ? subFeed.preference(s.seriesId, true).catch(() => null) : null]);
        return {subtitle, seriesSubtitle};
      }).catch(() => ({}));
      snapshot.then(async ({audio, subtitle:saved, seriesSubtitle:seriesChoice}) => {
        if (active()) restoreAudio(s, audio);
        if (!active() || s.subRevision) return;
        const file = localFiles().find(row => row.mediaId === s.mediaId);
        if (file && (saved?.inheritedFrom || !(Date.parse(saved?.changedAt) > file.changedAt))) {
          return loadFile(s, file.id, null, file.offset, false, file.language, file.cueTrack);
        }
        if (saved && saved.mediaId === s.mediaId) {
          const selection = saved.selection, id = feedAPI.translationIdOf(selection);
          if (id) return loadFile(s, id, selection, saved.delayMs / 1000, false);
          if (selection.kind === "OPEN_SUBTITLES") {
            const o = selection.open_subtitles;
            return loadOnline(s, {fileId:o.file_id, subtitleId:o.subtitle_id, language:o.language, release:o.label || ""},
              saved.delayMs / 1000, false);
          }
          if (selection.kind === "OFF" || selection.kind === "EMBEDDED") {
            s.selection = selection;
            s.caption = {enabled:selection.kind !== "OFF", language:captionLanguage(selection.embedded?.language)};
            s.checkCaptionsAt = 0;
            applyCaptions(s);
            refreshSheet(s);
            return;
          }
        }
        if (seriesChoice?.selection.kind === "OFF") s.caption = {enabled:false, language:""};
        else if (seriesChoice?.selection.kind === "EMBEDDED" && seriesChoice.selection.embedded.language) {
          s.caption = {enabled:true, language:captionLanguage(seriesChoice.selection.embedded.language)};
        }
        if (seriesChoice) { s.checkCaptionsAt = 0; applyCaptions(s); }
        s.seriesPolicyId = seriesChoice?.inheritedFrom || s.seriesId;
        const inFlight = preparing.get(s.mediaId);
        if (inFlight) {
          await Promise.race([inFlight.promise, new Promise(resolve => win.setTimeout(resolve, 120000))]);
          if (!active() || s.subRevision) return;
        }
        const prepared = memory?.prepared(s.mediaId);
        if (prepared && (!seriesChoice || s.caption.enabled && policy.primary(prepared.language) === policy.primary(s.caption.language))) return usePrepared(s, prepared);
        if (s.caption?.enabled && s.caption.language && feedAPI.normalizeTarget(s.caption.language)) {
          const files = await savedFiles(s).catch(() => []);
          if (!active() || s.subRevision) return;
          s.suggestedFile = files.find(f => f.targetLanguage === feedAPI.normalizeTarget(s.caption.language));
          restoreLanguageFile(s);
        }
        s.autoArmed = true;
        autoOnline(s);
      }).catch(() => {});
    }

    function observeSubtitleTracks(s) {
      if (!s.mediaId || !observedSubtitles || s.requestedTracks || (s.item.subtitleTracks && s.item.kind !== "episode")) return;
      s.requestedTracks = s.observing = true;
      Promise.resolve().then(() => observedSubtitles(s.item)).then(found => {
        // Episodes also bring the catalog's probe of the file, used when this TV couldn't read it.
        const probed = trackAPI?.fromProbe(found?.streamTracks);
        if (session === s && probed && (!s.fileTracks || s.fileTracksFrom === "memory")) {
          s.fileTracks = probed;
          s.fileTracksFrom = "catalog";
          s.fileTracksChecked = false;
        }
        const rows = Array.isArray(found) ? found : found?.observed;
        if (session !== s || !s.renderer || !Array.isArray(rows)) return;
        if (rows.length || !s.observed?.length) s.observed = rows;
        s.speechTiming = found?.speechTiming;
        s.probedAudio = probed?.find(t => t.type === "audio" && t.index === s.speechTiming?.track_index);
        s.checkCaptionsAt = 0;
        applyCaptions(s);
        refreshSheet(s);
      }).catch(() => {}).finally(() => {
        s.observing = false;
        if (session === s && s.renderer) { restoreLanguageFile(s); autoOnline(s); }
      });
    }

    function restoreLanguageFile(s) {
      if (!s.ready || !s.suggestedFile || s.subRevision || s.observing) return;
      const file = s.suggestedFile;
      s.suggestedFile = null;
      if (!fullTracks(s).some(track => track.language === s.caption.language)) {
        loadFile(s, file.id, feedAPI.selectionForTranslation(file), 0, false);
      }
    }

    // No track of the video carries the wanted language: find it online, once, unless the copy
    // already shows or speaks it (an "AR-SUBS" or "4K-AR" copy, Arabic audio).
    function autoOnline(s) {
      if (!s.autoArmed || s.autoTried || !s.ready || s.observing || s.subRevision || s.fileId || !searchable(s) ||
          prefs.get().online === false || !tracksKnown(s)) return;
      // The file's subtitles this TV can't draw (styled ASS, pictures), or only forced-only ones:
      // the same language online, so the viewer gets full subtitles rather than nothing.
      const unshown = unshownTracks(s).filter(t => !t.forced && t.language);
      const forcedOnly = tracksOf(s, "TEXT").filter(t => t.forced && !t.unsupported && t.language);
      const heard = audioLanguage(s);
      const noFull = !fullTracks(s).length;
      const guess = noFull && ((unshown.find(t => policy.primary(t.language) === heard) || unshown[0])?.language ||
        (forcedOnly.length ? heard || forcedOnly[0].language : ""));
      const lang = s.caption?.enabled && policy.automaticLanguage(s.caption.language || guess || "");
      if (!lang || !/^[a-z]{2,3}(?:-[a-z]{2})?$/.test(lang)) return;
      if (policy.preferredTrackIndex(lang, fullTracks(s)) !== null) return;
      s.autoTried = true;
      // A copy that speaks (or burns in) the language needs nothing, unless its own subtitles in
      // that language are the ones this TV can't show.
      const fileHasIt = unshown.concat(forcedOnly).some(t => policy.primary(t.language) === policy.primary(lang));
      if (!fileHasIt && (carriesLanguage(s, lang) || heard === policy.primary(lang))) return;
      quick(s, lang, true);
    }

    // AVPlay lists no tracks while it seeks (a resume) or before it plays: an empty list then is
    // not evidence the video lacks a language. Every playable video has an audio track; a video
    // that lists nothing after 20 s of play is taken at its word.
    function tracksKnown(s) {
      let tracks = [];
      try { tracks = s.engine?.tracks() || []; } catch (_) {}
      return tracks.length > 0 || s.position >= 20;
    }

    function carriesLanguage(s, lang) {
      return [s.item.title, s.item.providerTitle, s.item.seriesTitle, s.options.seriesTitle]
        .some(title => policy.copyCarriesLanguage(title, lang));
    }
    function audioLanguage(s) {
      const playing = tracksOf(s, "AUDIO").find(t => t.selected);
      return playing?.language ? policy.primary(playing.language) : "";
    }

    // AVPlay's tracks with what is known about each: the file's own header (names, forced, SDH,
    // codec), else the catalog's observation from Android (language, forced, in order).
    function tracksOf(s, type) {
      let all = [];
      try { all = s.engine?.tracks() || []; } catch (_) {}
      if (s.fileTracksFrom === "memory" && !s.fileTracksChecked && trackAPI) checkRemembered(s, all);
      const tracks = all.filter(t => t.type === type);
      const files = trackAPI && s.fileTracks ? trackAPI.matchTracks(tracks, s.fileTracks, type) : new Map();
      const rows = tracks.map((t, i) => {
        const file = files.get(t.index);
        const observed = !file && type === "TEXT" && tracks.length === s.observed.length && s.observed[i];
        const lang = t.language || (file ? captionLanguage(trackAPI.languageTag(file.language)) : captionLanguage(observed?.language));
        const named = file ? trackAPI.trackName(file) : "";
        const forced = file ? !!file.forced || / · Forced$/.test(named) : !!observed?.forced;
        if (type === "TEXT") {
          const unsupported = file ? trackAPI.unsupportedReason(file) : "";
          const name = named || (lang ? subs.trackLabel(i, lang) + (forced ? " · Forced" : "") : "Subtitle " + (i + 1));
          return {...t, forced, sdh:!!file && (!!file.hearingImpaired || /\(.*SDH.*\)/.test(named)), unsupported, named:!!(file || lang),
            fileDefault:!!file?.default, language:lang, label:unsupported ? name + " · can’t be shown on this TV" : name};
        }
        // "English · 5.1 · Dolby Digital Plus": language, layout, codec when known; never "Track 2" or "und".
        const name = named || (lang ? subs.trackLabel(i, lang) : "Unknown language");
        const codec = file?.codecLabel || (trackAPI ? trackAPI.audioCodec(file?.codec || t.codec) : "");
        const layout = {1:"Mono", 2:"Stereo", 6:"5.1", 8:"7.1"}[t.channels] || (t.channels > 2 ? t.channels + " channels" : "");
        const commentary = !!file?.commentary || /commentary/i.test(named);
        const description = !!(file?.visualImpaired || file?.descriptions) || /\baudio description\b|\bdescribed\b/i.test(named);
        const kind = description && !/description|described/i.test(name) ? "Audio description" : file?.original && !commentary ? "Original" : "";
        return {...t, forced:false, language:lang, label:[name, kind, layout, codec].filter(Boolean).join(" · "),
          fileDefault:!!file?.default, original:!!file?.original, commentary, description};
      });
      // Two audio tracks that would read the same are numbered: "English · Stereo (2)".
      return type !== "AUDIO" ? rows : rows.map(t => {
        const same = rows.filter(other => other.label === t.label);
        return same.length > 1 ? {...t, label:t.label + " (" + (same.indexOf(t) + 1) + ")"} : t;
      });
    }

    // Names remembered from an earlier play describe the file as it was then. Once AVPlay lists the
    // tracks, they must still fit (audio languages by index, every subtitle track mapped); a
    // replaced file loses them here and is read again next time.
    function checkRemembered(s, all) {
      const audio = all.filter(t => t.type === "AUDIO"), text = all.filter(t => t.type === "TEXT");
      if (!audio.length && !text.length) return;
      s.fileTracksChecked = true;
      const file = s.fileTracks || [];
      const audioMap = trackAPI.matchTracks(audio, file, "AUDIO");
      const audioFits = !file.some(t => t.type === "audio") || audioMap.size === audio.length && audio.every(t => {
        const known = captionLanguage(trackAPI.languageTag(audioMap.get(t.index)?.language));
        return !t.language || !known || t.language.split("-")[0] === known.split("-")[0];
      });
      const textFits = text.length ? trackAPI.matchTracks(text, file, "TEXT").size === text.length :
        file.every(t => t.type !== "text" || trackAPI.unsupportedReason(t));
      if (audioFits && textFits) return;
      s.fileTracks = null;
      s.fileTracksFrom = "";
      trackMemory?.forget(trackKey(s.item));
    }

    // Subtitle tracks the file has but AVPlay leaves out of its list (styled ASS/SSA on the QN85D).
    function unlistedTracks(s) {
      if (!trackAPI || !s.fileTracks) return [];
      let listed = [];
      try { listed = (s.engine?.tracks() || []).filter(t => t.type === "TEXT"); } catch (_) {}
      const mapped = new Set(trackAPI.matchTracks(listed, s.fileTracks, "TEXT").values());
      return s.fileTracks.filter(t => t.type === "text" && !mapped.has(t)).map(t => ({
        language:captionLanguage(trackAPI.languageTag(t.language)), forced:!!t.forced, reason:trackAPI.unsupportedReason(t) || "unlisted",
        label:trackAPI.trackName(t) || "Subtitles"}));
    }

    // The file's subtitle tracks this TV can't draw: left out of AVPlay's list, or picture-based.
    function unshownTracks(s) {
      return unlistedTracks(s).concat(tracksOf(s, "TEXT").filter(t => t.unsupported)
        .map(t => ({language:t.language, forced:t.forced, reason:t.unsupported, label:t.label})));
    }

    // Tracks a viewer can read in full: not forced-only, and drawable here.
    const fullTracks = s => tracksOf(s, "TEXT").filter(t => !t.forced && !t.unsupported);

    // One track for a language: the plain one before SDH, unless the viewer chose SDH (here, or
    // for this series on an earlier episode).
    function languageTrack(s, tracks, lang) {
      const wantsSdh = /\bSDH\b/.test(s.selection?.embedded?.label || "") || !s.selection && !!s.seriesKey && !!prefs.seriesSdh?.(s.seriesKey);
      const same = tracks.filter(t => t.language === lang);
      const matching = same.length ? same : tracks.filter(t => t.language && t.language.split("-")[0] === lang.split("-")[0]);
      return matching.find(t => !!t.sdh === wantsSdh) || matching[0];
    }

    // No language chosen, with names: the file's own default when it marks some full tracks and
    // not others (Korean audio with English subtitles by default shows English), else the full
    // track in the language being heard. A forced-only track (Slow Horses' default, which shows
    // nothing during English dialogue) only when the file has nothing else: muxers mislabel, and
    // online help looks for a full file meanwhile.
    function defaultTrack(s, tracks) {
      if (!tracks.some(t => t.named)) return tracks.find(t => t.selected) || tracks[0];
      const full = tracks.filter(t => !t.forced && !t.unsupported);
      const heard = audioLanguage(s);
      if (full.length) {
        const marked = full.filter(t => t.fileDefault);
        if (marked.length && marked.length < full.length) return (heard && languageTrack(s, marked, heard)) || marked.find(t => !t.sdh) || marked[0];
        return (heard && languageTrack(s, full, heard)) || full.find(t => t.selected && !t.sdh) || full.find(t => !t.sdh) || full[0];
      }
      const forced = tracks.filter(t => t.forced && !t.unsupported);
      return (heard && languageTrack(s, forced, heard)) || forced[0] || null;
    }

    const trackKey = item => (item.kind === "movie" || item.kind === "episode") && item.id ?
      item.kind + ":" + item.id + (item.extension ? "." + String(item.extension).toLowerCase().slice(0, 8) : "") : "";
    // The catalog's probe of the current stream when the item carries it, else this TV's memory.
    function knownFileTracks(s) {
      if (!trackAPI || !s.durable) return null;
      const probed = trackAPI.fromProbe(s.item.streamTracks);
      if (probed) return {tracks:probed, from:"catalog"};
      const remembered = trackMemory?.get(trackKey(s.item));
      return remembered ? {tracks:remembered, from:"memory"} : null;
    }
    // Matroska only: its track list sits in the first few KB (Slow Horses: 4.2 KB of 8.4 GB).
    function headerReadable(s, url) {
      if (!trackAPI || s.fileTracks || s.headerTried || !s.durable || s.options.program || typeof win.fetch !== "function" ||
          typeof win.AbortController !== "function") return false;
      let path = "";
      try { path = new URL(url).pathname; } catch (_) { return false; }
      return /\.(?:mkv|webm)$/i.test(path) || /^(?:mkv|webm)$/i.test(String(s.item.extension || ""));
    }
    // The session's read, aborted when the session is released (Back, or another title); the next
    // AVPlay open waits for it to let go, as the provider allows one connection.
    let headerSettling = null;
    function readHeader(s, url) {
      s.headerTried = true;
      s.headerAbort = new win.AbortController();
      const started = Date.now();
      const reading = trackAPI.read(url, {fetch:win.fetch.bind(win), AbortController:win.AbortController, timeoutMs:2500,
        maxBytes:256 << 10, signal:s.headerAbort.signal, setTimeout:win.setTimeout.bind(win), clearTimeout:win.clearTimeout.bind(win)}).then(result => {
        s.headerMs = Date.now() - started;
        if (!result?.tracks || session !== s) return;
        s.fileTracks = result.tracks;
        s.fileTracksFrom = "read";
        trackMemory?.set(trackKey(s.item), result.tracks);
      });
      const settled = reading.catch(() => {});
      headerSettling = settled;
      settled.then(() => { if (headerSettling === settled) headerSettling = null; });
      return reading.finally(() => {
        // The stall watchdog started at open; AVPlay still gets its whole budget (a 4K file can
        // take 17 s to prepare on the QN85D).
        if (session === s && s.state === "loading" && s.wanted) watchForStall(s);
      });
    }

    function applyCaptions(s) {
      if (s !== session || !s.caption || s.fileId || !s.engine || !s.ready || Date.now() < s.checkCaptionsAt) return;
      s.checkCaptionsAt = Date.now() + (++s.captionChecks < 5 ? 1500 : 30000);
      try {
        if (!s.caption.enabled) {
          s.engine.select("TEXT", -1);
          s.embedded = false;
          s.renderer.cue("");
        } else {
          const tracks = tracksOf(s, "TEXT"), lang = s.caption.language;
          const exact = s.selection?.embedded?.track_id;
          const full = tracks.filter(t => !t.forced && !t.unsupported);
          // A choice made blind ("Subtitle 1", no language) that turns out forced-only was never meant:
          // on Slow Horses it is the track that shows nothing during English dialogue.
          const saved = s.selection?.embedded;
          const blind = !!saved && !saved.language && /^(?:Subtitle|Track) \d+$/.test(saved.label || "");
          const forcedOnes = tracks.filter(t => t.forced && !t.unsupported);
          const preferred = tracks.find(t => exact === "avplay:text:" + t.index && !t.unsupported && !(blind && t.forced)) ||
            (lang && (languageTrack(s, full, lang) || languageTrack(s, forcedOnes, lang)));
          const track = preferred || defaultTrack(s, tracks);
          if (!track) return;
          if (!s.embedded || track.index !== s.appliedCaptionIndex) {
            s.engine.select("TEXT", track.index);
            s.renderer.cue("");
            s.renderer.setLanguage?.(track.language);
          }
          s.embedded = true;
          s.appliedCaptionIndex = track.index;
          if (lang && !preferred) return;
        }
        s.checkCaptionsAt = Infinity;
      } catch (_) { /* Late tracks and seeks can temporarily prevent selection. */ }
    }

    function rememberSub(s, enabled, language, sdh = false) {
      prefs.setEnabled(enabled);
      if (language) prefs.setLanguage(language);
      if (s.seriesKey) prefs.rememberSeries(s.seriesKey, enabled ? language : "off", sdh);
    }

    // The series follows the viewer's latest pick: the account holds the language (or Off), which
    // Android inherits too; this TV also remembers whether it came from online or a translation,
    // so the next episode fetches the same kind of file.
    function rememberSeriesChoice(s, language, online) {
      if (!s.seriesId) return;
      s.seriesPolicyId = s.seriesId;
      memory?.rememberSeries(s.seriesId, online && language ? {language:policy.automaticLanguage(language), ...online} : null);
      const tag = language && feedAPI.normalizeSelection({kind:"EMBEDDED", embedded:{language}});
      const selection = language === null ? {kind:"OFF"} : tag;
      if (!selection) return;
      const id = s.seriesId;
      subWrites = subWrites.then(() => subFeed.savePreference(id, selection, 0)).catch(() => {});
    }

    // The catalog cannot represent a translated file without a source file ID,
    // or a saved set of translated embedded lines. Remember those on this TV.
    const localFileKey = "openiptv.tv.subtitle-files.v1/" + (viewerScope || "device");
    function localFiles() {
      try {
        const rows = JSON.parse(storage.getItem(localFileKey));
        return Array.isArray(rows) ? rows.filter(row => row?.id && row.mediaId).slice(0, 60) : [];
      } catch (_) { return []; }
    }

    function saveSub(s) {
      if (!subFeed || !s.mediaId || !s.durable) return;
      const rows = localFiles().filter(row => row.mediaId !== s.mediaId);
      if (s.fileId && !s.selection) rows.unshift({mediaId:s.mediaId, id:s.fileId, language:s.fileLanguage,
        cueTrack:s.cueTrack, offset:s.offset, changedAt:Date.now()});
      try { storage?.setItem(localFileKey, JSON.stringify(rows.slice(0, 60))); } catch (_) {}
      if (!s.selection) return;
      const selection = s.selection, delay = Math.round(s.offset * 1000);
      // Keep successive timing and track changes in the order the viewer made them.
      subWrites = subWrites.then(() => subFeed.savePreference(s.mediaId, selection, delay)).catch(() => {
        if (session === s) ui.note.textContent = "Subtitle choice could not sync.";
      });
    }

    function selectEmbedded(s, track) {
      cancelAutoSync(s);
      // Stop the sync reference first: deselecting it after would silence the chosen track.
      stopStream(s);
      stopTranslation(s);
      try { s.engine.select("TEXT", track ? track.index : -1); }
      catch (_) { ui.note.textContent = "This track is unavailable during a seek."; return; }
      s.subRevision++;
      s.fileId = null;
      s.fileMeta = null;
      s.embedded = !!track;
      s.appliedCaptionIndex = track?.index;
      s.renderer.setLanguage?.(track?.language);
      s.caption = {enabled:!!track, language:track?.language || ""};
      s.selection = track ? {kind:"EMBEDDED", embedded:{track_id:"avplay:text:" + track.index, language:track.language, label:track.label}} : {kind:"OFF"};
      s.offset = s.renderer.setOffset(0);
      s.renderer.clear();
      s.seenCues = [];
      s.checkCaptionsAt = Infinity;
      rememberSub(s, !!track, track?.language || "", !!track?.sdh);
      if (subFeed && s.mediaId && s.durable && (!track || track.language)) rememberSeriesChoice(s, track ? track.language : null, null);
      saveSub(s);
      refreshSheet(s);
    }

    function savedFiles(s) {
      if (!s.filesRequest) s.filesRequest = subFeed.translations(s.mediaId).then(files =>
        s.files = files.filter(f => f.status === "complete")).catch(error => { s.filesRequest = null; throw error; });
      return s.filesRequest;
    }

    // Shows a parsed file. keepTiming carries the sync over (a translation keeps its source's times).
    function applyFile(s, cues, meta, offset, remember, save, keepTiming) {
      if (s.ready && !(keepTiming && s.stream)) { try { s.engine.select("TEXT", -1); } catch (_) {} }
      if (!keepTiming) stopStream(s);
      else if (s.stream) s.stream.meta = meta;
      s.embedded = false;
      s.fileId = meta.id;
      s.fileLanguage = meta.language;
      s.cueTrack = !!meta.cueTrack;
      s.selection = meta.selection;
      s.fileMeta = meta;
      s.renderer.clear();
      s.renderer.load(cues);
      s.offset = s.renderer.setOffset(offset || 0);
      if (remember) rememberSub(s, true, meta.language || s.caption?.language || "", !!meta.hearingImpaired);
      if (remember || save) saveSub(s);
      checkFile(s, meta, cues);
      startStream(s);
    }

    async function loadFile(s, id, selection, offset, remember, language = selection?.open_subtitles?.language, cueTrack = false, keepTiming = false) {
      cancelAutoSync(s);
      const revision = ++s.subRevision;
      try {
        const cues = cueTrack ? (await subFeed.translatedCues(s.mediaId, id, language)).cues : subs.parseSrt(await subFeed.content(id));
        if (session !== s || revision !== s.subRevision || !s.renderer) return;
        if (!cues.length) throw new Error("empty");
        applyFile(s, cues, {id, kind:cueTrack ? "lines" : "translation", language, selection, cueTrack, cues,
          sourceLanguage:s.fileMeta?.language}, offset, remember, false, keepTiming);
      } catch (_) {
        if (session === s && revision === s.subRevision) ui.note.textContent = "Couldn’t load these subtitles.";
      }
      refreshSheet(s);
    }

    // An OpenSubtitles file through the catalog (cached there by file id).
    async function loadOnline(s, pick, offset, remember, automatic = false) {
      cancelAutoSync(s);
      const revision = ++s.subRevision;
      s.loadingFile = pick.fileId;
      refreshSheet(s);
      try {
        const text = await subFeed.file(s.mediaId, pick.fileId, pick.language);
        if (session !== s || revision !== s.subRevision || !s.renderer) return;
        const cues = subs.parseSrt(text);
        if (!cues.length) throw new Error("empty");
        applyOnlineFile(s, pick, text, cues, offset, remember, automatic);
      } catch (error) {
        if (session === s && revision === s.subRevision) {
          ui.note.textContent = error?.code === "limit" ? "Today’s online subtitle downloads are used up. Saved subtitles still work." :
            "Couldn’t load these subtitles.";
        }
      } finally {
        if (s.loadingFile === pick.fileId) s.loadingFile = null;
      }
      refreshSheet(s);
    }

    function applyOnlineFile(s, pick, text, cues, offset, remember, automatic) {
      const label = policy.resultTitle(pick).slice(0, 200);
      const language = policy.tag(pick.language);
      const selection = feedAPI.normalizeSelection({kind:"OPEN_SUBTITLES", open_subtitles:{
        subtitle_id:/^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/.test(pick.subtitleId || "") ? pick.subtitleId : "opensubtitles:" + pick.fileId,
        file_id:pick.fileId, language:language || "und", format:"srt", label}});
      applyFile(s, cues, {id:"os:" + pick.fileId, kind:"online", fileId:pick.fileId, subtitleId:selection?.open_subtitles.subtitle_id,
        language, label, text, cues, hearingImpaired:!!pick.hearingImpaired, selection}, offset, remember, automatic);
      if (remember) rememberSeriesChoice(s, language, {translated:false, hearingImpaired:!!pick.hearingImpaired});
    }

    function usePrepared(s, entry) {
      if (entry.kind === "translation") {
        return loadFile(s, entry.id, feedAPI.selectionForTranslation({id:entry.id, status:"complete", targetLanguage:entry.language,
          sourceFileId:entry.sourceFileId, label:entry.label}), 0, true, entry.language);
      }
      return loadOnline(s, {fileId:entry.fileId, subtitleId:entry.subtitleId, language:entry.language, release:entry.label}, 0, true);
    }

    // Repeated lines, two languages in one file, a line stuck on screen: said once in the sheet.
    function checkFile(s, meta, cues) {
      if (!aligner || meta.kind === "lines") return;
      worker().run("checkFile", cues.map(c => ({start:c.start, end:c.end, text:c.text, top:c.top}))).then(check => {
        if (session === s && s.fileMeta === meta) { meta.issue = check.issue; refreshSheet(s); }
      }).catch(() => {});
    }
    const fileIssues = {repeated_lines:"This file repeats each line. Another file may read better.",
      two_languages:"This file shows two languages at once.", overlapping_lines:"Lines in this file overlap.",
      stuck_line:"A line in this file stays on screen too long."};

    // One search per language and playback, shared by the sheet, the quick picks and automation.
    function search(s, lang) {
      const known = s.online.get(lang);
      if (known && known.status !== "failed") return known.promise;
      const entry = {status:"searching"};
      entry.promise = subFeed.search(s.mediaId, lang ? [lang] : []).then(found => {
        entry.status = "done";
        entry.found = found;
        s.identity = found.identity;
        return found;
      }, error => {
        entry.status = "failed";
        entry.error = error;
        const pause = onlinePause(error);
        if (pause) onlineDownUntil = Date.now() + pause;
        throw error;
      }).finally(() => refreshSheet(s));
      s.online.set(lang, entry);
      refreshSheet(s);
      return entry.promise;
    }

    // How long a failed search switches online help off for every title: only when the catalog
    // lacks the route (an older binary answers plain text) or has search turned off. A JSON 404 is
    // this title the catalog can't identify, and never affects other titles.
    function onlinePause(error) {
      if (error?.code === "not_found") return error.serverJSON ? 0 : 10 * 60000;
      if (error?.code === "unavailable") return error.serverCode === "subtitle_search_not_configured" ? 10 * 60000 : 60000;
      return 0;
    }

    function pickFor(s, found, lang) {
      const series = s.seriesId && memory?.seriesPolicy(s.seriesPolicyId || s.seriesId);
      const episodic = found.identity.type === "episode" && series && policy.primary(series.language) === policy.primary(lang);
      return (episodic && policy.bestAutomaticEpisode(found.identity, found.results, {language:lang, hearingImpaired:series.hearingImpaired})) ||
        policy.quickCandidate(found.identity, found.results, lang);
    }

    // One press for a language: the video's own track, a saved translation, the best online file,
    // or a translation of the English one — whichever exists first.
    async function quick(s, raw, automatic = false) {
      cancelAutoSync(s);
      const lang = policy.automaticLanguage(raw);
      const tracks = fullTracks(s);
      const index = policy.preferredTrackIndex(lang, tracks);
      if (index !== null) { selectEmbedded(s, languageTrack(s, tracks, lang) || tracks[index]); return; }
      const job = s.translation;
      if (job && job.status !== "failed" && job.target === feedAPI.normalizeTarget(lang)) return;
      stopTranslation(s);
      s.quickLoading = lang;
      try { await quickOnline(s, lang, automatic); }
      finally { if (s.quickLoading === lang) { s.quickLoading = null; refreshSheet(s); } }
    }
    async function quickOnline(s, lang, automatic) {
      const revision = s.subRevision;
      const saved = (s.files || await savedFiles(s).catch(() => [])).find(f => policy.primary(f.targetLanguage) === policy.primary(lang));
      if (session !== s || revision !== s.subRevision) return;
      if (saved) { loadFile(s, saved.id, feedAPI.selectionForTranslation(saved), 0, !automatic, saved.targetLanguage); return; }
      if (!searchable(s)) return;
      let found = null;
      try { found = await search(s, lang); } catch (_) { /* Reported in the sheet. */ }
      if (session !== s || revision !== s.subRevision) return;
      const pick = found && pickFor(s, found, lang);
      if (pick) { loadOnline(s, pick, 0, !automatic, automatic); return; }
      const series = s.seriesId && memory?.seriesPolicy(s.seriesPolicyId || s.seriesId);
      if (feedAPI.normalizeTarget(lang) && (!automatic || series?.translated && policy.primary(series.language) === policy.primary(lang))) {
        translateInto(s, lang);
      } else if (!automatic) note(s, "No " + languageName(lang) + " subtitles found for this title.");
    }

    // The quick languages: the viewer's language first, then Arabic and English (this household's
    // pair), and the language translations go into.
    function languagesFor(s) {
      return policy.quickLanguages(prefs.get().language || s.caption?.language || "", ["ar", "en"]);
    }
    // The viewer's language, unless that is what's showing (an English pick made English the last
    // choice): then the next quick language a file can be translated into, so Arabic stays one press.
    function translationTarget(s, languages, showing) {
      const shown = showing ? policy.primary(showing) : "";
      const options = [prefs.get().language, s.preferredTarget].concat(languages || languagesFor(s))
        .map(l => feedAPI.normalizeTarget(l || "")).filter(Boolean);
      return options.find(l => policy.primary(l) !== shown) || "";
    }

    // ---------------------------------------------------------------- translation
    // The catalog translates the whole file (one to two minutes, saved for every device) while the
    // lines just ahead of the playhead come back translated within seconds.

    const contextOf = s => ({title:s.identity?.title || s.item.seriesTitle || s.item.title,
      season:s.item.kind === "episode" ? s.item.season : undefined, episode:s.item.kind === "episode" ? s.item.number : undefined});

    async function translateInto(s, raw) {
      cancelAutoSync(s);
      const target = feedAPI.normalizeTarget(raw);
      if (!target || s.translation && s.translation.status === "running" && s.translation.target === target) return;
      stopTranslation(s);
      const job = s.translation = {target, status:"starting", done:0, total:0, lines:0, abort:new AbortController()};
      refreshSheet(s);
      let source = s.fileMeta?.kind === "online" && s.fileMeta.text ? s.fileMeta : null;
      try {
        if (!source) {
          // Use an English file directly when English was requested. If it is missing,
          // another language can supply the dialogue for translation.
          const found = await search(s, "en");
          if (s.translation !== job) return;
          let pick = pickFor(s, found, "en");
          if (!pick) {
            const other = await search(s, "");
            if (s.translation !== job) return;
            const ranked = policy.rank(other.results, other.identity, [target]);
            for (const language of new Set(ranked.map(r => r.language))) {
              if (!language || language === "und") continue;
              pick = pickFor(s, other, language);
              if (pick) break;
            }
          }
          if (!pick) throw Object.assign(new Error("no source"), {code:"no_source"});
          await loadOnline(s, pick, 0, policy.primary(pick.language) === policy.primary(target));
          if (s.translation !== job) return;
          if (s.fileMeta?.fileId !== pick.fileId) throw new Error("source failed");
          source = s.fileMeta;
        }
        if (policy.primary(source.language) === policy.primary(target)) {
          stopTranslation(s);
          subStatus(s, languageName(target) + " subtitles are ready", "ready", 5000);
          refreshSheet(s);
          return;
        }
        job.status = "running";
        subStatus(s, languageName(target) + " subtitles · translating…");
        startBridge(s, job, source);
        const progress = t => {
          if (s.translation !== job) return;
          job.id = t.id; job.done = t.translatedBatches; job.total = t.totalBatches; job.known = t.progressKnown !== false;
          subStatus(s, languageName(target) + " subtitles · translating" + translationProgress(job));
          refreshSheet(s);
        };
        let result = await subFeed.translate({mediaId:s.mediaId, target, context:contextOf(s),
          source:{language:source.language, content:source.text, subtitleId:source.subtitleId, fileId:source.fileId, label:source.label}});
        if (s.translation !== job) return;
        progress(result);
        if (result.status !== "complete") result = await subFeed.waitFor(result.id, {onProgress:progress, signal:job.abort.signal});
        if (s.translation !== job) return;
        if (s.fileMeta !== source) { stopTranslation(s); refreshSheet(s); return; }
        stopTranslation(s);
        s.filesRequest = null;
        await loadFile(s, result.id, feedAPI.selectionForTranslation(result), s.offset, true, result.targetLanguage || target, false, true);
        if (session === s && s.fileId === result.id) {
          rememberSeriesChoice(s, target, {translated:true, hearingImpaired:!!source.hearingImpaired});
          subStatus(s, languageName(target) + " subtitles are ready", "ready", 5000);
        } else subStatus(s, "");
      } catch (error) {
        if (s.translation !== job) return;
        job.bridge?.stop();
        job.status = "failed";
        job.error = error?.code === "no_source" ? "There is no subtitle file to translate for this title." : translationError(error);
        subStatus(s, job.error, "error", 12000);
        refreshSheet(s);
      }
    }

    function startBridge(s, job, source) {
      if (!online || !subFeed.translateCues) return;
      job.bridge = online.bridge({feed:subFeed, mediaId:s.mediaId, trackKey:policy.trackKey("os:" + source.fileId, source.language, ""),
        sourceLanguage:source.language, target:job.target, label:source.label, cues:source.cues, context:contextOf(s),
        position:() => session === s && s.renderer ? s.renderer.fileTime() : null,
        playing:() => session === s && s.state === "playing",
        onLines(display, count) {
          if (s.translation !== job || s.fileMeta !== source || !s.renderer) return;
          s.renderer.load(display);
          job.lines = count;
          refreshSheet(s);
        },
        onError(message) { if (s.translation === job) { job.lineError = message; refreshSheet(s); } },
        setTimeout:(fn, ms) => win.setTimeout(fn, ms), clearTimeout:id => win.clearTimeout(id), now:() => Date.now()});
      job.bridge.start();
    }

    function stopTranslation(s) {
      const job = s.translation;
      if (!job) return;
      s.translation = null;
      subStatus(s, "");
      job.bridge?.stop();
      job.abort.abort();
    }

    // ---------------------------------------------------------------- stream sync
    // While an online file shows, one of the video's own text tracks stays selected but is not
    // drawn: AVPlay reports each of its lines as it appears, and the file is aligned to them.

    function startStream(s, rankedTracks, index = 0) {
      if (s.stream || s.syncOff || !online || !aligner || !policy || !s.ready || !s.fileMeta?.cues || s.fileMeta.kind === "lines" ||
          !(win.webapis?.avplay)) return;
      if (!tracksKnown(s)) return;   // retried from the playhead reports
      const tracks = fullTracks(s);
      if (!tracks.length) return;
      const wanted = policy.primary(s.fileMeta.sourceLanguage || s.fileMeta.language);
      const rank = t => !t.language ? 2 : policy.primary(t.language) === wanted ? 0 : policy.primary(t.language) === "en" ? 1 : 3;
      const stream = s.stream = {tracks:rankedTracks || tracks.slice().sort((a, b) => rank(a) - rank(b)), index, meta:s.fileMeta, status:"waiting"};
      stream.sync = online.streamSync({worker:worker(), fileKey:s.fileMeta.id, cues:s.fileMeta.cues,
        onAlign(alignment) {
          if (s.stream !== stream || !s.renderer) return;
          s.timingSource = "embedded";
          s.alignment = alignment;
          s.renderer.setAlignment(alignment);
          refreshSheet(s);
        },
        onStatus(status) { if (s.stream === stream) { stream.status = status; refreshSheet(s); } }});
      useReference(s);
      // A viewer may have been reading this embedded track before switching files.
      // Reuse the timestamps already seen on this copy while AVPlay supplies the next lines.
      for (const cue of s.seenCues) {
        if (cue.trackIndex === stream.tracks[index].index && Math.abs(cue.start - s.position) <= 90) {
          stream.sync.record(Math.round(cue.start * 1000), Math.round((cue.end - cue.start) * 1000), cue.text);
        }
      }
    }

    // AVPlay refuses a track change while it settles after a seek (a resume): then the selection
    // is tried again from the playhead reports until it holds.
    function useReference(s) {
      const stream = s.stream, track = stream.tracks[stream.index];
      stream.since = stream.triedAt = s.position;
      try { s.engine.select("TEXT", track.index); stream.track = track; } catch (_) { stream.track = null; }
    }

    // A track that shows nothing for 90 s of play (forced only, or empty) gives way to the next.
    function watchStream(s) {
      const stream = s.stream;
      if (!stream) return;
      if (!stream.track) {
        if (!(Math.abs(s.position - stream.triedAt) < 2)) useReference(s);
        return;
      }
      stream.sync.tick(s.position * 1000);
      if (stream.sync.lines() >= aligner.MIN_ALIGNMENT_CUES || s.state !== "playing" || s.position - stream.since < 90) return;
      if (stream.index + 1 < Math.min(3, stream.tracks.length)) {
        stream.sync.stop();
        s.stream = null;
        startStream(s, stream.tracks, stream.index + 1);
        return;
      }
      stopStream(s, true);
      s.streamFailed = true;
      refreshSheet(s);
    }

    function stopStream(s, keepAlignment) {
      if (!keepAlignment) { s.alignment = null; s.timingSource = ""; s.renderer?.setAlignment(null); }
      const stream = s.stream;
      if (!stream) return;
      s.stream = null;
      stream.sync.stop();
      retireWorker(false);
      if (s.ready && !s.embedded && s.engine) { try { s.engine.select("TEXT", -1); } catch (_) {} }
    }

    function cancelAutoSync(s) {
      s.autoSyncJob?.abort.abort();
      s.autoSyncJob = null;
      s.autoSyncMessage = "";
    }

    function audioReference(s) {
      const timing = s.speechTiming;
      if (!win.webapis?.avplay || !Array.isArray(timing?.spans) || timing.spans.length > 256) return null;
      if (s.mediaDuration > 0 && timing.duration_ms > 0 &&
          Math.abs(timing.duration_ms - s.mediaDuration * 1000) > Math.max(2000, timing.duration_ms * 0.0025)) return null;
      const track = tracksOf(s, "AUDIO").find(t => t.selected);
      if (!track || track.index !== timing.track_index || track.commentary || track.description) return null;
      const language = s.probedAudio?.language;
      if (language && track.language && policy.primary(language) !== policy.primary(track.language)) return null;
      return {source:"audio", track:track.index, spans:timing.spans.map(([startMs, endMs]) => ({startMs, endMs}))};
    }

    function beginAutoSync(s, audio) {
      if (s.autoSyncJob || !s.fileMeta?.cues || s.translation && s.translation.status !== "failed") return;
      if (!audio) {
        s.syncOff = s.streamFailed = false;
        startStream(s);
        s.autoSyncMessage = "Play a little more dialogue to check timing…";
      }
      s.autoSyncJob = {abort:new AbortController(), file:s.fileMeta, revision:s.subRevision, played:s.playedMs, audio};
      checkAutoSync(s);
      refreshSheet(s);
    }

    async function checkAutoSync(s) {
      const job = s.autoSyncJob;
      if (!job || job.checking) return;
      const current = () => session === s && s.autoSyncJob === job && s.fileMeta === job.file && s.subRevision === job.revision;
      try {
        let reference = job.audio || s.stream?.sync.reference(s.position * 1000);
        if (!reference && (!s.stream || s.playedMs - job.played >= 20000)) reference = audioReference(s);
        if (!reference) {
          if ((s.stream || s.observing || !tracksKnown(s)) && s.playedMs - job.played < 90000) return;
          s.autoSyncMessage = "No usable timing reference for this video yet.";
        } else {
          job.checking = true;
          s.autoSyncMessage = "Checking the selected subtitle…";
          refreshSheet(s);
          const match = await online.matchVariants({file:job.file, reference, current, worker:worker(), runtimeMs:s.mediaDuration * 1000,
            alternatives:async () => {
              if (job.audio || !searchable(s)) return [];
              const found = await search(s, job.file.language);
              return policy.timingAlternatives(found.identity, found.results, job.file);
            },
            fetchFile:async pick => {
              const text = await subFeed.file(s.mediaId, pick.fileId, pick.language, {purpose:"prepare", signal:job.abort.signal});
              return {text, cues:subs.parseSrt(text)};
            },
            onCheck() { s.autoSyncMessage = "Checking another " + languageName(job.file.language) + " subtitle…"; refreshSheet(s); }});
          if (!current()) return;
          if (reference.source === "audio" && audioReference(s)?.track !== reference.track) {
            s.autoSyncMessage = "Audio track changed. Try Auto-sync again.";
          } else if (match) {
            if (match.candidate) {
              s.subRevision++;
              applyOnlineFile(s, match.candidate, match.text, match.cues, 0, true, false);
            } else if (s.offset) {
              s.offset = s.renderer.setOffset(0);
              saveSub(s);
            }
            s.alignment = match.alignment;
            s.timingSource = reference.source;
            s.renderer.setAlignment(match.alignment);
            s.stream?.sync.adopt(match.alignment);
            s.autoSyncMessage = match.candidate ? "Switched to " + policy.resultTitle(match.candidate) + "." : "";
          } else s.autoSyncMessage = job.audio ? "" : "No confident timing match for this subtitle.";
        }
      } catch (error) {
        if (!current()) return;
        s.autoSyncMessage = error?.code === "limit" ? "No matching file available within the subtitle download allowance." :
          "Couldn’t finish checking subtitle timing.";
      }
      s.autoSyncJob = null;
      refreshSheet(s);
    }

    function autoSyncControl(s, body) {
      if (!aligner || !online || !s.fileMeta?.cues || s.fileMeta.kind === "lines" || s.loadingFile || s.translation && s.translation.status !== "failed") return;
      const job = s.autoSyncJob;
      button(body, job ? "Cancel auto-sync" : "Auto-sync subtitles", () => {
        if (s.autoSyncJob) { cancelAutoSync(s); refreshSheet(s); }
        else beginAutoSync(s);
      }).sheetKey = "auto-sync";
      if (s.autoSyncMessage) element(body, "p", "tvp-sync-status", s.autoSyncMessage);
    }

    function streamSummary(s) {
      if (s.alignment) {
        const at = s.position * 1000, delay = aligner.effectiveDelayAt(s.alignment, at) + Math.round(s.offset * 1000);
        const source = s.timingSource === "audio" ? "Synced to speech" : "Synced to the video’s subtitles";
        return source + " · " + (s.alignment.rateLabel ? s.alignment.rateLabel + " · " : "") + policy.formatOffset(delay);
      }
      if (s.stream) {
        const lines = s.stream.sync.lines();
        return s.stream.status === "failed" ? "Couldn’t match the video’s subtitles yet" :
          lines ? "Syncing to the video’s subtitles · " + lines + " lines heard" : "Waiting for the video’s subtitles…";
      }
      return s.streamFailed ? "The video’s own subtitles haven’t appeared." : "";
    }

    // ---------------------------------------------------------------- next episode
    // After real watching (5 min, or 90 s near the end), the next episode's subtitle in the
    // series' language is found, checked against an English reference and translated if needed,
    // so it shows the moment that episode opens.

    function prepareNext(s) {
      if (s.prepStarted || !online || !policy || !s.next || s.item.kind !== "episode" || !s.seriesId || !subFeed?.search) return;
      // Cheap checks first: this runs on every playhead report.
      if (!policy.demandReached(s.playedMs, s.position * 1000, s.duration * 1000) || prefs.get().prepare === false) return;
      s.prepStarted = true;
      if (memory.paused()) return;
      const series = memory.seriesPolicy(s.seriesPolicyId || s.seriesId) ||
        (s.fileMeta && s.fileMeta.kind !== "lines" && s.fileMeta.language ? {language:s.fileMeta.language, translated:s.fileMeta.kind === "translation"} : null);
      const mediaId = catalogId?.(s.next);
      if (!series || !mediaId) return;
      const request = {embeddedFallback:false, policy:series,
        identity:{type:"episode", title:s.item.seriesTitle || "", season:s.next.season ?? null, episode:s.next.number ?? null}};
      const decision = policy.nextEpisodeDecision(request, [s.next.title, s.next.providerTitle, s.item.seriesTitle], audioLanguage(s));
      if (!decision.plan) return;
      if (preparing.has(mediaId)) return;
      const key = policy.automaticLanguage(series.language) + (series.translated ? "|translated" : "|online");
      const abort = new AbortController();
      const entry = {abort};
      entry.promise = online.prepareEpisode({feed:subFeed, subs, mediaId, plan:decision.plan, policyKey:key, store:memory,
        signal:abort.signal, current:() => !abort.signal.aborted}).then(result => {
        if (result.ready && session === s && s.next && catalogId?.(s.next) === mediaId) { s.nextReady = result.ready; showNextSubs(s); }
        return result;
      }).catch(error => {
        if (error?.code === "limit") memory.pause(Date.now() + 6 * 3600000);
        return null;
      }).finally(() => { if (preparing.get(mediaId) === entry) preparing.delete(mediaId); });
      preparing.set(mediaId, entry);
    }

    function showNextSubs(s) {
      if (!ui?.nextSubs) return;
      const ready = s.nextReady;
      ui.nextSubs.hidden = !ready;
      ui.nextSubs.textContent = ready ? languageName(ready.language) + " subtitles ready" : "";
    }

    // ---------------------------------------------------------------- the timing strip
    // Over the playing video, holding no focus: ◀▶ move the subtitles (0.1 s, faster when held),
    // ▼ replays 5 s, ▲ resets, OK makes the next line start now, Back closes.

    function openSyncStrip(s) {
      if (!s.fileId) return;
      dismissTracks();
      chrome(false);
      s.syncStrip = {nudge:policy.nudger(), pulse:0};
      ui.syncStrip.hidden = false;
      drawSyncStrip(s);
      idleSyncStrip(s);
    }
    function closeSyncStrip(s) {
      if (!s.syncStrip) return;
      win.clearTimeout(s.syncStrip.idle);
      win.clearTimeout(s.syncStrip.save);
      if (s.syncStrip.dirty) saveSub(s);
      s.syncStrip = null;
      if (ui) ui.syncStrip.hidden = true;
    }
    function idleSyncStrip(s) {
      const strip = s.syncStrip;
      win.clearTimeout(strip.idle);
      ui.syncStrip.classList?.remove("is-resting");
      strip.idle = win.setTimeout(() => {
        if (s.syncStrip !== strip) return;
        ui.syncStrip.classList?.add("is-resting");
        strip.idle = win.setTimeout(() => { if (s.syncStrip === strip) closeSyncStrip(s); }, 20000);
      }, 4000);
    }
    // The next line of the file, which OK would start now.
    function nextLine(s) {
      const t = s.renderer.fileTime(), cues = s.renderer.cues();
      if (t === null || !cues.length) return null;
      const k = subs.lastStartingBefore(cues, t - 0.3);
      return cues[k + 1] || null;
    }
    function drawSyncStrip(s) {
      const ms = Math.round(s.offset * 1000), strip = ui.syncStrip, line = nextLine(s);
      strip.value.textContent = policy.formatOffset(ms);
      strip.caption.textContent = s.alignment ? streamSummary(s) : policy.syncCaption(ms);
      strip.next.textContent = line ? "OK when you hear: “" + line.text.replace(/<[^>]+>/g, "").replace(/\s+/g, " ").slice(0, 70) + "”" : "";
      const confirming = s.syncStrip?.confirmOff && (win.performance?.now() ?? Date.now()) - s.syncStrip.confirmOff <= 3000;
      const reset = ms ? "▲ Reset" : confirming ? "▲ again: stop syncing to the video" : s.alignment || s.stream ? "▲ Stop syncing" : "";
      strip.hint.textContent = ["Hold to move faster", "▼ Replay 5 s", reset, "Back Done"].filter(Boolean).join("   ·   ");
    }
    function setSyncOffset(s, ms) {
      cancelAutoSync(s);
      s.offset = s.renderer.setOffset(Math.max(-600, Math.min(600, ms / 1000)));
      s.syncStrip.dirty = true;
      win.clearTimeout(s.syncStrip.save);
      const strip = s.syncStrip;
      strip.save = win.setTimeout(() => { if (s.syncStrip === strip) { strip.dirty = false; saveSub(s); } }, 700);
      drawSyncStrip(s);
    }
    function syncKey(s, key, event) {
      const action = policy.syncKeyAction(key);
      if (!action) return false;
      idleSyncStrip(s);
      const now = win.performance?.now() ?? Date.now();
      if (action === "earlier" || action === "later") {
        const direction = action === "later" ? 1 : -1;
        const next = s.syncStrip.nudge(Math.round(s.offset * 1000), direction, event.repeat ? 1 : 0, now);
        if (next !== null) {
          ui.syncStrip.dataset && (ui.syncStrip.dataset.pulse = action);
          setSyncOffset(s, next);
        }
      } else if (action === "replay") { if (!event.repeat) seek(s.position - 5); drawSyncStrip(s); }
      else if (action === "reset") {
        // ▲ clears the viewer's own nudges and keeps a good stream sync; with nothing left to
        // clear, a second ▲ within 3 s turns stream sync off.
        if (!event.repeat) {
          const strip = s.syncStrip, synced = !!(s.alignment || s.stream);
          if (Math.round(s.offset * 1000) !== 0 || !synced) { strip.confirmOff = 0; setSyncOffset(s, 0); }
          else if (strip.confirmOff && now - strip.confirmOff <= 3000) {
            strip.confirmOff = 0;
            cancelAutoSync(s);
            stopStream(s);
            s.syncOff = true;
            drawSyncStrip(s);
          } else { strip.confirmOff = now; drawSyncStrip(s); }
        }
      } else if (action === "mark") {
        const line = !event.repeat && nextLine(s), t = s.renderer.fileTime();
        // To the nearest 0.1 s: a press is never more precise than that.
        if (line && t !== null) setSyncOffset(s, Math.round((s.offset + (t - line.start) / (s.alignment?.rate || 1)) * 10) * 100);
      } else if (action === "done") {
        if (!event.repeat) {
          closeSyncStrip(s);
          if (s.pause) showPause(s);
          else if (!s.wanted && ui.toggle) showControls(s, ui.toggle);
          else root.focus();
        }
      } else if (action === "toggle" || action === "play" || action === "pause") {
        if (!event.repeat) mediaCommand(action === "toggle" ? (s.wanted ? "pause" : "play") : action);
      } else if (action === "seekBack" || action === "seekForward") seek(s.position + (action === "seekBack" ? -SEEK_SECONDS : SEEK_SECONDS));
      return true;
    }

    // ---------------------------------------------------------------- the sheet

    let buildingSheet = false;
    function refreshSheet(s) {
      if (!buildingSheet && session === s && s.tab && !ui.menu.hidden) subtitleSheet(s.tab, true);
    }

    const sheetTabs = ["Audio", "Subtitles", "Style", "Timing"];
    const styleNames = {s:"Small", m:"Medium", l:"Large", xl:"Extra large", box:"See-through box", solid:"Black box", outline:"Outline only",
      bottom:"Bottom", raised:"Higher"};
    function subtitleSheet(tab = "Subtitles", keepFocus = false, focusActiveTab = false) {
      const s = session, focused = keepFocus && doc.activeElement;
      const focusKey = focused && (focused.sheetKey || focused.textContent);
      const prevScroll = keepFocus && ui.sheetBody ? ui.sheetBody.scrollTop : 0;
      const prevBodyButtons = keepFocus && ui.sheetBody ? Array.from(ui.sheetBody.querySelectorAll("button")) : [];
      const prevBodyIndex = focused ? prevBodyButtons.indexOf(focused) : -1;
      buildingSheet = true;
      let menu, tabButtons, body;
      try {
      menu = showMenu("Audio & subtitles", ui.tracks);
      s.tab = tab;
      if (!s.durable && tab === "Subtitles") observeSubtitleTracks(s);
      const tabs = element(menu, "div", "tvp-tabs");
      tabButtons = [];
      for (const name of sheetTabs) {
        const t = button(tabs, name, () => subtitleSheet(name));
        t.setAttribute("aria-pressed", String(name === tab));
        tabButtons.push(t);
      }
      // ◀ ▶ moves between the tabs from any row (handleKey); say so once, quietly.
      element(menu, "p", "tvp-hint tvp-tabs-hint", "◀ ▶ switch tabs");
      body = element(menu, "div", "tvp-sheet-content");
      ui.sheetTabs = tabButtons;
      ui.sheetBody = body;
      function choice(label, selected, run, key) {
        const b = button(body, label, run);
        b.setAttribute("aria-pressed", String(!!selected));
        if (key) b.sheetKey = key;
        return b;
      }
      const heading = text => element(body, "h4", "tvp-track-heading", text);
      if (tab === "Audio") {
        const tracks = tracksOf(s, "AUDIO");
        for (const t of tracks) choice(t.label, s.audioPending != null ? s.audioPending === t.index : t.selected,
          () => chooseAudio(s, t), "audio:" + t.index);
        if (!tracks.length) element(body, "p", "tvp-sheet-note", "No other audio languages in this video.");
      } else if (tab === "Subtitles") {
        choice("Off", !s.embedded && !s.fileId, () => selectEmbedded(s, null), "off");
        autoSyncControl(s, body);
        if (s.alignment) element(body, "p", "tvp-sync-status", streamSummary(s));
        const canSearch = searchable(s), signedIn = !!(subFeed && s.durable && s.mediaId);
        const showing = s.embedded ? tracksOf(s, "TEXT").find(t => t.index === s.appliedCaptionIndex)?.language : s.fileLanguage;
        const quickLanguages = canSearch ? languagesFor(s) : [];
        const target = signedIn ? translationTarget(s, quickLanguages.length ? quickLanguages : languagesFor(s), showing) : "";
        // A quick language the video carries in full *is* that built-in track (what quick() plays):
        // "English · in this video", and the track isn't listed again below.
        const full = fullTracks(s), builtIn = new Map();
        for (const lang of quickLanguages) {
          const index = policy.preferredTrackIndex(lang, full);
          if (index !== null) builtIn.set(lang, languageTrack(s, full, lang) || full[index]);
        }
        for (const lang of quickLanguages) {
          const search = s.online.get(lang), job = s.translation?.target === feedAPI.normalizeTarget(lang) && s.translation;
          const state = job && job.status !== "failed" ? "translating" : builtIn.has(lang) ? "in this video" :
            search?.status === "searching" || s.quickLoading === lang ? "finding…" : "";
          const track = builtIn.get(lang);
          choice([languageName(lang), state].filter(Boolean).join(" · "), !!showing && policy.primary(showing) === policy.primary(lang) &&
            (!s.embedded || !track || s.appliedCaptionIndex === track.index), () => quick(s, lang), "quick:" + lang);
        }
        const quickTracks = new Set(Array.from(builtIn.values(), t => t.index));
        const embedded = tracksOf(s, "TEXT").filter(t => !t.unsupported && !quickTracks.has(t.index)), unshown = unshownTracks(s);
        if (!embedded.length && !unshown.length && !builtIn.size && !quickLanguages.length && !s.fileId) {
          element(body, "p", "tvp-sheet-note", "This video has no subtitles." + (!subFeed ? " Sign in to find subtitles online." :
            signedIn && !canSearch ? " Online subtitles are unavailable right now. Try again in a few minutes." : ""));
        }
        // A long list (43 tracks on Slow Horses) keeps the household's languages, the one being heard
        // and the one showing; the rest wait behind one row so online files and Translate stay near.
        const heard = audioLanguage(s), keep = ["ar", "fa", "en", heard && policy.primary(heard)];
        const near = t => keep.includes(policy.primary(t.language || "")) || s.embedded && s.appliedCaptionIndex === t.index || !t.language && embedded.length <= 8;
        const folded = s.allTracks ? [] : embedded.filter(t => !near(t));
        const listed = folded.length > 2 ? embedded.filter(near) : embedded;
        if ((listed.length || unshown.length || folded.length > 2) && quickLanguages.length) heading("In this video");
        for (const t of listed) choice(t.label, s.embedded && s.appliedCaptionIndex === t.index, () => selectEmbedded(s, t), "track:" + t.index);
        if (folded.length > 2) button(body, "More subtitles (" + folded.length + ")", () => { s.allTracks = true; refreshSheet(s); }).sheetKey = "more-tracks";
        // Styled (ASS) and picture subtitles: named honestly; choosing one finds that language online.
        unshown.forEach((t, i) => {
          const kind = t.reason === "picture-based" ? "picture subtitles" : t.reason === "styled" ? "styled subtitles" : "subtitles";
          const replace = canSearch && t.language && !t.forced;
          choice(t.label.replace(/ · can’t be shown on this TV$/, "") + " · " + kind + " this TV can’t show" + (replace ? " · find online" : ""),
            false, () => { if (replace) quick(s, t.language); else note(s, "This TV can’t draw these subtitles."); }, "unshown:" + i);
        });
        if (subFeed && s.durable && s.mediaId) {
          if (!s.files && !s.sheetLoading && !s.filesFailed) {
            s.sheetLoading = true;
            savedFiles(s).catch(() => { s.filesFailed = true; }).finally(() => { s.sheetLoading = false; refreshSheet(s); });
          }
          for (const file of s.files || []) choice((file.label || subs.trackLabel(0, file.targetLanguage)) + " · saved translation",
            file.id === s.fileId, () => { stopTranslation(s); loadFile(s, file.id, feedAPI.selectionForTranslation(file), 0, true, file.targetLanguage); },
            "saved:" + file.id);
          if (s.filesFailed) button(body, "Retry saved translations", () => { s.filesFailed = false; refreshSheet(s); });
          if (canSearch) onlineSection(s, body, choice, heading, quickLanguages, target, showing);
          translateSection(s, body, choice, target, showing, canSearch);
          const source = s.selection?.embedded;
          if (source && target && source.language !== target && source.track_id && subFeed.translatedCues) {
            const key = [source.track_id, source.language, source.label].map(part => (part || "").trim().toLowerCase()
              .replace(/[^a-z0-9._:|-]+/g, "-").replace(/^-+|-+$/g, "")).join("|").slice(0, 200);
            // Offered only once a look finds lines another device translated for this track.
            if (s.savedLines?.key !== key + "/" + target) {
              const look = s.savedLines = {key:key + "/" + target, count:0};
              subFeed.translatedCues(s.mediaId, key, target).then(found => {
                look.count = found.cues.length;
                if (look.count && s.savedLines === look) refreshSheet(s);
              }).catch(() => {});
            }
            if (s.savedLines.count > 0) button(body, languageName(target) + " lines saved for this track", () => {
              stopTranslation(s); loadFile(s, key, null, 0, true, target, true);
            }).sheetKey = "saved-lines";
          }
        }
      } else if (tab === "Style") {
        const style = captionStyle(s);
        choice("Use TV settings", !prefs.styleOverrides().length, () => {
          prefs.followTVStyle(); captionStyle(s); refreshSheet(s);
        });
        for (const [field, values] of [["size", subs.SIZES], ["background", subs.BACKGROUNDS], ["position", subs.POSITIONS]]) {
          heading(field[0].toUpperCase() + field.slice(1));
          for (const value of values) choice(styleNames[value] || value, style[field] === value, () => {
            prefs.setStyle({[field]:value}); captionStyle(s);
            refreshSheet(s);
          });
        }
      } else if (s.fileId) {
        autoSyncControl(s, body);
        element(body, "p", "", "Delay " + s.offset.toFixed(1) + " s");
        if (policy) button(body, "Adjust timing with ◀ ▶", () => openSyncStrip(session)).sheetKey = "strip";
        for (const delta of [-0.5, 0.5]) button(body, delta < 0 ? "Earlier by 0.5 s" : "Later by 0.5 s", () => {
          cancelAutoSync(s);
          s.offset = s.renderer.setOffset(s.offset + delta);
          saveSub(s);
          refreshSheet(s);
        });
        const summary = policy && aligner && streamSummary(s);
        if (summary) element(body, "p", "tvp-sync-status", summary);
        if (s.stream || s.alignment) button(body, "Stop syncing to the video", () => {
          cancelAutoSync(s); stopStream(s); s.syncOff = true; refreshSheet(s);
        }).sheetKey = "stream";
        else if (searchable(s) && online && aligner && s.fileMeta?.cues && s.fileMeta.kind !== "lines" && fullTracks(s).length) {
          button(body, "Sync to the video’s subtitles", () => { s.syncOff = false; s.streamFailed = false; startStream(s); refreshSheet(s); })
            .sheetKey = "stream";
        }
        button(body, "Replay last 5 s", () => seek(s.position - 5));
      } else element(body, "p", "tvp-sheet-note", s.embedded ? "Subtitles built into the video stay in step with it. Timing can be changed for downloaded and translated subtitles." :
        "Turn on subtitles to change their timing.");
      button(body, "Done", dismissTracks);
      } finally {
        buildingSheet = false;
      }
      if (prevScroll > 0) body.scrollTop = prevScroll;
      const buttons = Array.from(menu.querySelectorAll("button"));
      const bodyButtons = Array.from(body.querySelectorAll("button"));
      const activeTab = tabButtons[sheetTabs.indexOf(tab)];
      const fallbackRow = prevBodyIndex >= 0 && bodyButtons.length ? bodyButtons[Math.min(prevBodyIndex, bodyButtons.length - 1)] : bodyButtons[0];
      (focusActiveTab && activeTab || buttons.find(b => focusKey && (b.sheetKey || b.textContent) === focusKey) || fallbackRow || activeTab).focus({preventScroll: true});
    }

    // Online files in the viewer's language (best match first), what a translation is doing,
    // and what's wrong with the showing file, if anything.
    function onlineSection(s, body, choice, heading, quickLanguages, target, showing) {
      const preferred = quickLanguages[0];
      if (preferred && !s.online.has(preferred) && Date.now() >= onlineDownUntil) search(s, preferred).catch(() => {});
      for (const lang of quickLanguages) {
        const entry = s.online.get(lang);
        if (!entry) continue;
        heading("Online · " + languageName(lang));
        if (entry.status === "searching") { element(body, "p", "", "Finding " + languageName(lang) + " subtitles…"); continue; }
        if (entry.status === "failed") {
          element(body, "p", "", entry.error?.code === "unavailable" ? "Online subtitles are unavailable right now." : "Couldn’t search online subtitles.");
          button(body, "Try again", () => { onlineDownUntil = 0; s.online.delete(lang); search(s, lang).catch(() => {}); }).sheetKey = "retry:" + lang;
          continue;
        }
        const ranked = policy.rank(entry.found.results.filter(r => policy.primary(r.language) === policy.primary(lang)),
          entry.found.identity, [lang]).slice(0, 6);
        if (!ranked.length) element(body, "p", "", "No " + languageName(lang) + " subtitles online for this title.");
        const best = policy.quickCandidate(entry.found.identity, entry.found.results, lang);
        // What helps the choice first ("Best match · 12K downloads · ★ 8.1"), the release on a quieter line.
        for (const r of ranked) {
          const verified = s.alignment && s.fileMeta?.fileId === r.fileId;
          const facts = [verified ? "Timing matched" : r === best ? "Best match" : "", ...policy.resultFacts(r)].filter(Boolean).slice(0, 3);
          const release = releaseName(policy.resultTitle(r));
          const row = choice(facts.length ? facts.join(" · ") : release, s.fileMeta?.fileId === r.fileId,
            () => { stopTranslation(s); loadOnline(s, r, 0, true); }, "file:" + r.fileId);
          if (facts.length) element(row, "span", "tvp-row-sub", release);
        }
      }
      for (const lang of quickLanguages.slice(1)) {
        if (!s.online.has(lang)) button(body, "Search " + languageName(lang) + " online", () => search(s, lang).catch(() => {})).sheetKey = "search:" + lang;
      }
    }

    // What a translation is doing, or the row that starts one. While online search pauses (or a
    // catalog has none), a file already showing can still be translated.
    function translateSection(s, body, choice, target, showing, canSearch) {
      const job = s.translation;
      if (job && job.status !== "failed") {
        const progress = job.known && job.total ? " · " + Math.min(job.done, job.total) + " of " + job.total : "…";
        const lines = job.lines ? " · " + job.lines + " lines ready" : "";
        choice("Translating to " + languageName(job.target) + progress + lines, true, () => {}, "translate");
        if (job.lineError) element(body, "p", "tvp-sheet-note", job.lineError);
      } else if (target && (!showing || policy.primary(showing) !== policy.primary(target)) &&
          (canSearch ? !s.fileMeta || s.fileMeta.kind === "online" : s.fileMeta?.kind === "online" && !!s.fileMeta.text)) {
        if (job?.error) element(body, "p", "tvp-sheet-note", job.error);
        button(body, "Translate to " + languageName(target), () => translateInto(s, target)).sheetKey = "translate";
      }
      if (s.fileMeta?.issue) element(body, "p", "tvp-sheet-note", fileIssues[s.fileMeta.issue]);
    }
    // "The.Long.Night.2024.1080p.WEB-DL" → "The Long Night 2024 1080p WEB-DL", cut at a word.
    function releaseName(text) {
      const plain = String(text || "").replace(/\.(?=\S)|_/g, " ").replace(/\s+/g, " ").trim();
      return plain.length <= 56 ? plain : plain.slice(0, 56).replace(/\s+\S*$/, "") + "…";
    }

    function showMenu(title, opener, onBack) {
      session.tab = null;
      ui.sheetTabs = ui.sheetBody = null;
      ui.menuBack = onBack || null;
      ui.padKey = null;
      ui.menu.className = "tvp-menu";
      ui.menu.textContent = "";
      ui.menu.hidden = false;
      ui.menuOpener = opener;
      chrome(true);
      element(ui.menu, "h3", "tvp-track-title", title);
      return ui.menu;
    }

    function numberMenu(assign, onBack) {
      const s = session;
      const cancel = onBack || dismissTracks;
      const menu = showMenu(assign ? "Set personal number (1–99)" : "Enter channel number", ui.more, onBack);
      let hint;
      ui.padKey = numberPad(menu, assign ? 2 : 12, assign ? "Save" : "Tune", value => {
        if (assign && !store.setChannelNumber(s.item, Number(value))) {
          if (!hint) hint = element(menu, "p", "tvp-sheet-note");
          hint.textContent = "Choose a number from 1 to 99.";
          return;
        }
        dismissTracks();
        if (!assign) { s.channelDigits = value; commitChannel(s); }
      }, cancel);
    }

    function moreMenu(focusLabel) {
      const s = session, menu = showMenu("More", ui.more);
      if (s.live) {
        button(menu, "Enter number", () => numberMenu(false, () => moreMenu("Enter number")));
        if (store.favorites?.().some(i => i.kind === "live" && i.id === s.item.id)) {
          button(menu, "Set number", () => numberMenu(true, () => moreMenu("Set number")));
        }
        button(menu, s.wanted ? "Pause" : "Play", () => { dismissTracks(); mediaCommand(s.wanted ? "pause" : "play"); });
        if (s.options.previousChannel || recent().some(i => i.id !== s.item.id)) button(menu, "Last channel", () => { dismissTracks(); tune(0); });
      } else if (s.ready && s.duration > 0) {
        button(menu, "Start over", () => {
          dismissTracks();
          seek(0);
          if (!s.wanted && ui.toggle) showControls(s, ui.toggle);
        });
        button(menu, "Jump to position", () => {
          const list = showMenu("Jump to position", ui.more, () => moreMenu("Jump to position"));
          const choices = [];
          for (let n = 0; n <= 9; n++) choices.push(button(list, (n * 10) + "% · " + clock(s.duration * n / 10), () => {
            dismissTracks(); scrub(s, String(n), false);
          }));
          const nearest = s.duration > 0 ? Math.max(0, Math.min(9, Math.round(10 * s.position / s.duration))) : 0;
          choices[nearest].focus();
        });
      }
      if (s.engine) button(menu, "Picture mode", () => pictureMenu(() => moreMenu("Picture mode")));
      const sleepLabel = s.sleepLabel || "Sleep timer";
      button(menu, sleepLabel, () => sleepMenu(() => moreMenu(session?.sleepLabel || "Sleep timer")));
      button(menu, "Stop and browse", () => close("stop")); // launch.js: a stopped channel says so
      const buttons = Array.from(menu.querySelectorAll("button"));
      (typeof focusLabel === "string" && buttons.find(b => b.textContent === focusLabel) || buttons[0]).focus();
    }

    function pictureMenu(onBack) {
      const s = session, menu = showMenu("Picture mode", ui.more, onBack);
      let current;
      for (const [name, method] of Object.entries(pictureModes)) {
        const choice = button(menu, name, () => {
          try {
            s.engine.picture(method);
            s.picture = method;
            const rows = pictureSettings().filter(r => r?.key !== s.pictureKey);
            try { storage?.setItem(pictureKey, JSON.stringify([{key:s.pictureKey, method}, ...rows.slice(0, 63)])); } catch (_) {}
          } catch (_) { ui.note.textContent = "This picture mode is unavailable."; }
          dismissTracks();
        });
        const selected = method === s.picture;
        choice.setAttribute("aria-pressed", String(selected));
        if (selected) current = choice;
      }
      (current || menu.querySelector("button")).focus();
    }

    async function episodesMenu() {
      const s = session, menu = showMenu("Episodes", ui.episodes);
      let list = s.options.episodes || s.episodeList;
      if (!list?.length && s.options.loadEpisodes) {
        const loading = element(menu, "p", "", "Loading episodes…");
        button(menu, "Back", dismissTracks).focus();
        try { list = await s.options.loadEpisodes(); } catch (_) {}
        if (session !== s || menu.hidden || menu.querySelector("p") !== loading) return;
        if (list?.length) s.episodeList = list;
        else {
          loading.textContent = "Couldn’t load the episode list.";
          button(menu, "Try again", episodesMenu).focus();
          return;
        }
      }
      if (!list?.length) list = [s.item];
      const seasons = [...new Set(list.map(e => e.season))];
      let season = s.item.season;
      function chooseSeason() {
        ui.menuBack = () => fill(true);
        menu.textContent = "";
        element(menu, "h3", "tvp-track-title", "Choose season");
        let active;
        for (const value of seasons) {
          const b = button(menu, "Season " + (value ?? "—"), () => { season = value; fill(false); });
          const selected = value === season;
          b.setAttribute("aria-pressed", String(selected));
          if (selected) active = b;
        }
        (active || menu.querySelector("button")).focus();
      }
      // The season is named, the playing episode says Playing and watched ones say Watched (flow F19).
      function fill(focusSeason = false) {
        ui.menuBack = null;
        menu.textContent = "";
        element(menu, "h3", "tvp-track-title", "Episodes");
        const seasonButton = seasons.length > 1 ? button(menu, "Season " + (season ?? "—"), chooseSeason) : null;
        if (!seasonButton && season != null) element(menu, "p", "tvp-track-heading", "Season " + season);
        let current, firstEpisode;
        for (const e of list.filter(e => e.season === season)) {
          const node = button(menu, [e.number != null ? "E" + e.number : "", displayTitle(e)].filter(Boolean).join(" · "), () => {
            if (e.id === s.item.id) dismissTracks();
            else open(e, {episodes:list, copyKeys:s.options.copyKeys, origin:null});
          });
          firstEpisode ||= node;
          let watched = false;
          try { watched = e.id !== s.item.id && !!store.progress?.(e)?.completed; } catch (_) {}
          if (e.id === s.item.id) {
            current = node;
            node.setAttribute("aria-current", "true");
            element(node, "span", "tvp-episode-tag is-now", "Playing");
          } else if (watched) element(node, "span", "tvp-episode-tag", "Watched");
        }
        (focusSeason && seasonButton || current || firstEpisode || menu.querySelector("button")).focus();
      }
      fill();
    }

    function sleepMenu(onBack) {
      const s = session, menu = showMenu("Sleep timer", ui.more, onBack);
      let current;
      function choice(label, value, selected) {
        const option = button(menu, label, () => {
          s.sleepMinutes = typeof value === "number" ? value : null;
          sleep = typeof value === "number" ? Date.now() + value * 60000 : value;
          dismissTracks();
          tickClock(s);
          if (s.item.kind === "episode") binge(s, s.position, false);
        });
        option.setAttribute("aria-pressed", String(!!selected));
        if (selected) current = option;
      }
      if (!sleep) s.sleepMinutes = null;
      choice("Off", null, !sleep);
      for (const n of [15, 30, 60, 90]) choice(n + " minutes", n, typeof sleep === "number" && s.sleepMinutes === n && sleep > Date.now());
      if (s.live && s.programmeEnd > Date.now()) {
        const selected = sleep === s.programmeEnd;
        const option = button(menu, "End of programme", () => { s.sleepMinutes = null; sleep = s.programmeEnd; dismissTracks(); tickClock(s); });
        option.setAttribute("aria-pressed", String(selected));
        if (selected) current = option;
      }
      if (s.item.kind === "episode") choice("End of episode", "episode", sleep === "episode");
      (current || menu.querySelector("button")).focus();
    }

    // A cursor move updates the finish time without polling diagnostics,
    // rescheduling timers or reading from the native player.
    function drawClock(s, now = Date.now()) {
      const time = format.time(now);
      const at = s.scrub?.target ?? (awaitingResume(s) ? s.resumeFloor : s.position);
      const clockText = !s.live && !s.shifted && s.duration && s.state !== "error" && s.state !== "ended" ?
        time + " · Ends " + format.time(now + Math.max(0, s.duration - at) * 1000) : time;
      if (ui.osdClock.textContent !== clockText) ui.osdClock.textContent = clockText;
    }

    function tickClock(s) {
      win.clearTimeout(s.clockTimer);
      const now = Date.now();
      if (s.shifted && s.state === "paused") archiveTime(s);
      drawClock(s, now);
      ui.debug.hidden = !diagnostics?.();
      if (!ui.debug.hidden) {
        const bandwidth = s.engine?.bitrate?.();
        ui.debug.textContent = [bandwidth > 0 ? "Bandwidth " + (bandwidth / 1e6).toFixed(1) + " Mb/s" : "Bandwidth unavailable",
          s.bitrate ? "Video " + (s.bitrate / 1e6).toFixed(1) + " Mb/s" : "Bitrate unavailable", "Buffer events " + s.bufferEvents, s.videoDetail || "Resolution unavailable"].join(" · ");
      }
      const remaining = sleep === "episode" && s.duration ? Math.ceil(s.duration - s.position) :
        typeof sleep === "number" ? Math.ceil((sleep - now) / 1000) : Infinity;
      if (typeof sleep === "number" && remaining <= 0) { close(); return; }
      ui.sleepWarning.hidden = remaining > 60 || previewing;
      if (!ui.sleepWarning.hidden) ui.sleepWarning.textContent = "Sleeping in " + Math.max(0, remaining) + " s · OK to keep watching";
      s.sleepLabel = sleep === "episode" ? "Sleep at episode end" :
        typeof sleep === "number" ? "Sleep in " + Math.ceil((sleep - now) / 60000) + " min" : "Sleep timer";
      s.clockTimer = win.setTimeout(() => { if (s === session) tickClock(s); }, sleep || diagnostics?.() || s.shifted && s.state === "paused" ? 1000 : 60000 - now % 60000);
    }

    function hideNext() {
      ui.upNext.hidden = true;
      const finaleFocused = ui.finale?.contains(doc.activeElement);
      if (ui.finale?.visible()) ui.finale.hide(); // asked once: a reopened card doesn't show it again
      if ([ui.playNow, ui.credits].includes(doc.activeElement) || finaleFocused) root.focus();
    }

    function advance(automatic = false) {
      if (!session?.next) return;
      if (typeof sleep === "number" && sleep <= Date.now()) { close(); return; }
      session.tracker?.finish?.("ended", session.position, session.duration, undefined, "next");
      progress(session, true, true);
      next(automatic === true);
    }

    function binge(s, position, frame = true) {
      if (s.item.kind !== "episode" || !s.ready || s.scrub || s.seeking || s.state === "error" || s.state === "ended") return;
      const parts = s.segments || [];
      s.segment = parts.find(p => p.start <= position && position < p.end && (!s.duration || p.end <= s.duration));
      const skipWasHidden = ui.skip.hidden;
      ui.skip.hidden = !s.segment;
      if (s.segment) {
        const label = "Skip " + s.segment.type;
        if (ui.skip.textContent !== label) ui.skip.textContent = label;
      } else if (doc.activeElement === ui.skip) root.focus();
      const ending = type => parts.find(p => p.type === type && (!s.duration || p.end <= s.duration));
      const credits = ending("credits") || ending("outro");
      const inWindow = s.next && (credits ? position >= credits.start : s.duration && position >= Math.max(0, s.duration - 30));
      if (!inWindow || s.cancelNext || sleep === "episode") {
        hideNext();
        s.remaining = null;
        s.lastBingeFrame = null;
        if (!inWindow) s.hiddenNext = false;
        if (skipWasHidden && s.segment && doc.activeElement === root && ui.menu.hidden) ui.skip.focus();
        return;
      }
      if (s.remaining == null) s.remaining = 10;
      if (frame && s.wanted && s.state === "playing" && !s.buffering && ui.menu.hidden && !s.syncStrip) {
        if (s.lastBingeFrame != null) s.remaining -= Math.max(0, position - s.lastBingeFrame);
        s.lastBingeFrame = position;
      } else if (!ui.menu.hidden || s.syncStrip) {
        s.lastBingeFrame = position;
      }
      if (s.remaining <= 0) { advance(true); return; }
      if (s.hiddenNext) return;
      const opening = ui.upNext.hidden;
      ui.upNext.hidden = false;
      if (opening) { showNextSubs(s); hideRating(); offerFinaleRating(s); }
      const label = "Play now (" + Math.ceil(s.remaining) + ")";
      if (ui.playNow.textContent !== label) ui.playNow.textContent = label;
      if (opening && ui.menu.hidden && ui.sleepWarning.hidden && !s.scrub && (doc.activeElement === root || doc.activeElement === ui.toggle)) ui.playNow.focus();
    }

    function buildUI(s) {
      const {item, options} = s;
      root.textContent = "";
      root.tabIndex = -1;
      if (!previewing) {
        root.setAttribute("role", "dialog");
        root.setAttribute("aria-modal", "true");
        root.setAttribute("aria-label", "Player");
      }
      const surface = element(root, "div", "tvp-surface");
      surface.onclick = () => {
        const s = session;
        if (!s || previewing) return;
        if (s.pause) { if (ui.pause?.visible()) { ui.pause.dismiss(); renderPause(s); root.focus(); } else showPause(s); return; }
        if (!ui.menu.hidden) { if (s.state !== "error") dismissTracks(); return; }
        if (strip) { closeStrip(); chrome(false); return; }
        if (!ui.panel.hidden) { chrome(false); return; }
        if (s.live) controls(); else showControls(s);
      };
      const subtitleHost = element(root, "div", "tvp-captions");
      // What a translation is doing, outside the sheet and the controls (they hide; this stays).
      const subStatus = element(root, "p", "tvp-sub-status");
      subStatus.setAttribute("role", "status");
      subStatus.hidden = true;
      const stall = element(root, "p", "tvp-stall");
      stall.setAttribute("role", "status");
      stall.hidden = true;
      let matchLayer;
      if (s.live && matchFeed) {
        matchLayer = element(root, "div", "tvp-match");
        matchLayer.hidden = true;
        for (const tag of ["strong", "span", "small", "span"]) element(matchLayer, tag);
      }
      const channelEntry = element(root, "div", "tvp-channel-entry");
      channelEntry.setAttribute("role", "status");
      channelEntry.hidden = true;
      const panel = element(root, "div", "tvp-panel");
      const heading = !s.live && element(panel, "div", "tvp-heading");
      const meta = heading && element(heading, "div", "tvp-meta");
      if (options.program || item.kind === "episode" && item.seriesTitle) {
        // The series line uses the cleaned name ("Slow Horses", not "4K-A+ - Slow Horses (2022) (GB)").
        const seriesName = win.TVLibrary?.presentation ? win.TVLibrary.presentation({kind: "series", title: item.seriesTitle}).title : item.seriesTitle;
        element(meta, "p", "tvp-series", options.program ? item.title : seriesName || item.seriesTitle).dir = "auto";
      }
      const display = displayTitle(item);
      const liveInfo = s.live ? liveBanner(panel) : null;
      const quality = element(meta || liveInfo.channel, "p", "tvp-quality");
      quality.hidden = true;
      const held = meta && element(meta, "div", "tvp-held", "Paused");
      const seeking = meta && element(meta, "span", "tvp-seeking", "Seeking…");
      if (meta) {
        held.setAttribute("role", "status");
        seeking.setAttribute("role", "status");
        held.hidden = seeking.hidden = true;
        element(heading, "h2", "tvp-title", options.program ? options.program.title :
          item.kind === "episode" ? episodeLine(item) : display || item.title).dir = "auto";
      }
      const bannerRestart = s.live && button(panel, "Start over · ◀◀", () => startOver(session));
      const delay = s.shifted && element(root, "span", "tvp-delay");
      const note = element(panel, "p", "tvp-note");
      note.setAttribute("role", "status");
      const line = element(panel, "div", "tvp-line");
      const bar = element(line, "div", "tvp-bar");
      const timeline = element(bar, "input", "tvp-timeline");
      const rail = element(bar, "div", "tvp-rail");
      const played = element(rail, "div", "tvp-played");
      const markers = element(rail, "div", "tvp-markers");
      const ghost = element(bar, "div", "tvp-ghost");
      ghost.hidden = true;
      const scrubText = element(bar, "div", "tvp-scrub-text");
      scrubText.hidden = true;
      const destination = element(scrubText, "strong", "tvp-destination");
      const delta = element(scrubText, "span", "tvp-delta");
      const excerpt = element(scrubText, "span", "tvp-excerpt");
      excerpt.dir = "auto";
      const resumed = button(panel, "", () => { hideResumed(); seek(0); });
      resumed.className += " tvp-resumed";
      resumed.hidden = true;
      const debug = element(panel, "p", "tvp-debug");
      debug.hidden = true;
      timeline.type = "range";
      timeline.step = "1";
      timeline.setAttribute("aria-label", "Playback position");
      timeline.oninput = () => scrub(session, "pointer", false, Number(timeline.value));
      timeline.onchange = () => { if (!finishScrub(session, true)) seek(Number(timeline.value)); };
      const time = element(line, "span", "tvp-time");
      const row = element(panel, "div", "tvp-buttons");
      function control(label, glyph, click) {
        const node = button(row, "", click);
        controlLabel(node, label, glyph);
        return node;
      }
      const livePause = s.live && control("Pause", "pause", () => pauseLive(session));
      const liveNow = s.live && control("Go live", "broadcast", () => goLive(session));
      if (liveNow) liveNow.hidden = true;
      const channels = s.live && control("Channels", "tv", () => openStrip());
      const restart = s.live && control("Start over", "replay", () => startOver(session));
      if (s.shifted) control("Go live", "broadcast", () => reopenChannel(session)).title = "Go live · Next track";
      if (s.live && onGuide) control("Guide", "guide", () => preview(true));
      const toggle = !s.live && control("Pause", "pause", () => session.shifted && session.wanted && pauseLive(session) || setPlaying(!session.wanted));
      const episodes = item.kind === "episode" && control("Episodes", "episodes", episodesMenu);
      const tracks = control("Audio & subtitles", "captions", () => subtitleSheet());
      if (s.live && onDetails) control("Channel details", "info", () => {
        const tuned = session.item;
        if (!onReturn || !onGuide) { close(); onDetails(tuned); return; }
        // The channel keeps playing in a window while its Details page is open.
        leaveFullscreen();
        onDetails(tuned);
        if (session) positionVideo();
      });
      const more = control("More", "more", moreMenu);
      const nextButton = s.next && control("Next episode", "next", next);
      if (!s.live) {
        const hints = element(row, "div", "tvp-seek-hint");
        hints.setAttribute("aria-hidden", "true");
        for (const [keys, label] of [["◀ ▶", "10 s · Hold to go faster"], ["OK", "Jump now"], ["Back", "Cancel"]]) {
          const hint = element(hints, "span", "tvp-hint-item");
          element(hint, "kbd", "tvp-key", keys);
          element(hint, "span", "", label);
        }
      }
      const expandButton = button(root, "", () => { if (expand(true)) onExpand?.(); });
      expandButton.className = "tvp-expand";
      expandButton.hidden = !previewing;
      const caption = element(expandButton, "span", "tvp-preview-caption");
      const previewTitle = element(caption, "strong", "", display || item.title);
      const previewStatus = element(caption, "span", "tvp-preview-status", "OK · Full screen");
      const detailsHint = element(caption, "span", "tvp-details-hint", "Hold OK · Channel options");
      const windowNow = element(caption, "span", "tvp-window-now");
      windowNow.hidden = true;
      windowNow.heading = element(windowNow, "span", "tvp-window-title");
      windowNow.times = element(windowNow, "span", "tvp-window-times");
      windowNow.bar = element(windowNow, "span", "tvp-window-bar");
      element(windowNow.bar, "span");
      windowNow.after = element(windowNow, "span", "tvp-window-next");
      element(caption, "span", "tvp-focus-hint", "OK full screen · Back stops");
      const menu = element(root, "div", "tvp-menu");
      menu.hidden = true;
      const osdClock = element(root, "time", "tvp-clock");
      const stripBox = element(root, "section", "tvp-strip");
      stripBox.hidden = true;
      // The timing strip sits at the top, so the subtitles it moves stay in view at the bottom.
      const syncStrip = element(root, "section", "tvp-sync");
      syncStrip.hidden = true;
      syncStrip.setAttribute("role", "status");
      element(syncStrip, "p", "tvp-sync-title", "Subtitle timing");
      const syncRow = element(syncStrip, "div", "tvp-sync-row");
      element(syncRow, "span", "tvp-sync-side", "◀ Earlier");
      const syncValue = element(syncRow, "strong", "tvp-sync-value");
      element(syncRow, "span", "tvp-sync-side", "Later ▶");
      syncStrip.value = syncValue;
      syncStrip.caption = element(syncStrip, "p", "tvp-sync-caption");
      syncStrip.next = element(syncStrip, "p", "tvp-sync-next");
      syncStrip.hint = element(syncStrip, "p", "tvp-sync-hint");
      const sleepWarning = button(root, "", () => {
        const active = doc.activeElement;
        sleep = null;
        if (session) session.sleepMinutes = null;
        tickClock(session);
        if (!active || active === sleepWarning || !active.isConnected || active.closest("[hidden]")) root.focus({preventScroll: true});
      });
      sleepWarning.className += " tvp-sleep";
      sleepWarning.hidden = true;
      const skip = button(root, "", () => { if (session.segment) seek(session.segment.end); });
      skip.className += " tvp-skip";
      skip.hidden = true;
      const upNext = element(root, "section", "tvp-up-next");
      upNext.hidden = true;
      element(upNext, "small", "tvp-up-next-kicker", "Up next");
      element(upNext, "strong", "", s.next ? episodeLine(s.next) : "");
      const nextSubs = element(upNext, "small", "tvp-next-subs");
      nextSubs.hidden = true;
      const playNow = button(upNext, "Play now", advance);
      const credits = button(upNext, "Watch credits", () => { session.cancelNext = true; hideNext(); });
      ui = {stall, held, seeking, subStatus, livePause, liveNow, matchLayer, delay, restart, bannerRestart, markers, ghost, played,
        scrubText, destination, delta, excerpt, resumed, debug, subtitleHost, line, channels, more, episodes, nextButton, previewTitle, osdClock, stripBox,
        syncStrip, nextSubs,
        sleepWarning, skip, upNext, playNow, credits, surface, panel, row, menu, note, time, toggle, timeline, tracks, quality, channelEntry,
        expandButton, previewStatus, detailsHint, windowNow, liveInfo };
    }

    const pictureKey = "openiptv.tv.picture.v1/" + (viewerScope || "device");
    function pictureSettings() {
      try { const rows = JSON.parse(storage.getItem(pictureKey)); return Array.isArray(rows) ? rows : []; } catch (_) { return []; }
    }

    function open(item, options = {}, retryAt) {
      if (previewing && (item.kind !== "live" || options.program)) close();
      if (session) {
        const old = session;
        session = null;
        try { progress(old, true, false); } finally { release(old, options.previous ? "next" : old.live && item.kind === "live" ? "zap" : "handoff"); }
      } else {
        previousFocus = firstControl || doc.activeElement;
        firstControl = null;
        doc.addEventListener("visibilitychange", visibility);
        win.addEventListener("pagehide", close);
      }
      if (item.kind !== "episode" && sleep === "episode") sleep = null;
      const durable = item.kind === "movie" || item.kind === "episode";
      const saved = durable && !options.startOver && store.progress(item);
      const resumeAt = retryAt ?? (saved && !saved.completed ? positive(saved.position) : 0);
      const program = options.program;
      const shifted = item.kind === "live" && item.catchupDays > 0 && program?.start > 0 && program.end > program.start;
      // A time-shift can open the archive later than the programme start; the guide row stays intact.
      const archiveFrom = shifted && options.archiveFrom > program.start ? pauseAPI.minute(options.archiveFrom) : null;
      const archiveOffset = shifted ? (archiveFrom ? (program.start - archiveFrom) / 1000 : program.start % 60000 / 1000) : 0; // Xtream archive URLs start on a whole minute.
      const s = {
        shifted, archiveOffset, item, options, next: following(item, options), durable, live: item.kind === "live" && !options.program,
        state: "loading", ready: false, wanted: true, completed: false, position: 0, resumeFloor: resumeAt, resumedFrom: 0,
        duration: positive(item.duration / 1000), lastWrite: Date.now(), engine: null, chrome: null, stall: null,
        hasPlayed: false, channelIndex: -1, lastFrame: null, channelDigits: "",
        checkCaptionsAt: 0, captionChecks: 0, checkAudioAt:0, audioChecks:0,
        audioLanguage:captionLanguage(platform?.menuValue(win, "PRIMARY_AUDIO_LANGUAGE_KEY"))
      };
      s.audioKey = audioKeyOf(item);
      s.audioEpisode = item.kind === "episode" ? String(item.id) : "";
      s.audioChoice = localAudio(s);
      const known = knownFileTracks(s);
      s.fileTracks = known?.tracks || null;
      s.fileTracksFrom = known?.from || "";
      if (s.shifted) archiveRows(s);
      if (s.shifted) {
        if (archiveFrom) s.position = (archiveFrom - program.start) / 1000; // until the decoder reports
        s.archiveStart = archiveFrom || pauseAPI.minute(program.start);
        s.rollAt = pauseAPI.rollAt(s.archiveStart, program.end, Date.now());
      }
      if (s.live && options.channels?.length) s.channelIndex = options.channels.findIndex(c => c.id === item.id);
      // Sports, reminders, Resume and Channel details start one channel: find the list CH± walks.
      else if (s.live && resolveLineup) s.lineup = Promise.resolve().then(() => resolveLineup(item)).then(list => {
        const index = Array.isArray(list) ? list.findIndex(c => c.id === item.id) : -1;
        if (session !== s || s.options.channels?.length || index < 0 || list.length < 2) return;
        s.options = {...s.options, channels:list};
        s.channelIndex = index;
      }).catch(() => {}).finally(() => { if (session === s) s.lineup = null; });
      s.pictureKey = item.kind === "live" ? "live:" + item.id : "vod";
      const storedMode = pictureSettings().find(row => row?.key === s.pictureKey)?.method;
      s.picture = Object.values(pictureModes).includes(storedMode) ? storedMode : pictureModes.Fit;
      s.bufferEvents = 0;
      session = s;
      root.hidden = false;
      showFullVideo(!previewing);
      if (!s.live || !ui?.liveInfo) {
        closeStrip();
        buildUI(s);
      }
      s.renderer = subs.createRenderer(ui.subtitleHost);
      captionStyle(s);
      s.renderer.setPlaying(false);
      prepareSubtitles(s);
      resetOSD(s);
      if (session !== s) return;
      if (!previewing && !strip) root.focus();
      refresh();
      showBuffer(s, true);
      function end() {
        if (s !== session || s.state === "ended" || s.state === "error") return;
        if (s.live) { failed(s, "STREAM_ENDED"); return; }
        if (s.shifted) { archiveBoundary(s); return; }
        const meaningful = s.tracker?.finish?.("ended", s.duration, s.duration);
        progress(s, true, true);
        if (sleep === "episode" || typeof sleep === "number" && sleep <= Date.now()) { close(); return; }
        if (s.next && !s.cancelNext) { next(true); return; }
        hideNext();
        ui.skip.hidden = true;
        release(s);
        s.wanted = false;
        s.state = "ended";
        tickClock(s);
        if (session !== s) return;
        ui.menu.hidden = true;
        ui.note.textContent = "Playback finished.";
        // A movie, the last episode here or a season finale ends its title; a mid-season episode
        // whose credits ran (Watch credits) asks nothing and keeps the finale's one question.
        if (meaningful && (item.kind !== "episode" || !s.next || finale(s))) offerEndRating(s); else hideRating();
        refresh();
        chrome(true);
        ui.row.hidden = false;
        (s.next ? ui.nextButton : ui.toggle).focus();
      }
      const events = {
        ready(duration) {
          s.ready = true;
          s.checkAudioAt = 0;
          applyAudio(s);
          restoreLanguageFile(s);
          if (s.fileId) { try { s.engine.select("TEXT", -1); } catch (_) {} }
          if (s.stream) useReference(s); else startStream(s);
          autoOnline(s);
          s.mediaDuration = Math.max(0, positive(duration) - archiveOffset);
          s.duration = s.mediaDuration || s.duration;
          if (s.duration && s.resumeFloor >= s.duration) s.resumeFloor = 0;
          drawMarkers(s);
          drawClock(s);
          refresh();
        },
        resumed(at) {
          s.resumeFloor = at;
          if (!s.retried) s.resumedFrom = at;
          if (s.retried || ui.resumedShown) return;
          ui.resumedShown = true;
          ui.resumed.hidden = false;
          ui.resumed.textContent = "Resumed at " + clock(at) + " · Start over";
          s.resumeTimer = win.setTimeout(() => { if (session === s) hideResumed(); }, 5000);
        },
        resumeUnavailable() {
          s.resumedFrom = s.resumeFloor = 0;
          hideResumed();
          s.resumeNoteUntil = Date.now() + 5000;
          events.notice(resumeNotice);
        },
        restartFromStart() {
          if (s !== session) return;
          s.engine.release();
          s.engine = null;
          s.seeking = false;
          s.ready = false;
          s.state = "loading";
          s.lastFrame = null;
          s.position = 0;
          events.resumeUnavailable();
          queueMicrotask(() => { if (s === session && !s.engine) s.connect(0); });
        },
        seeking(initial) {
          stopStallWatch(s);
          s.seeking = true;
          s.renderer?.setPlaying(false);
          if (initial || !ui.seeking) return;
          ui.seeking.hidden = false;
          ui.note.textContent = "";
          win.clearTimeout(s.chrome);
          syncHeld(s);
        },
        state(playing) {
          const landed = s.seeking;
          const keepHidden = ui.panel.hidden && s.state === (playing ? "playing" : "paused");
          s.seeking = false;
          if (landed) s.decoderBuffering = false;
          if (ui.seeking) ui.seeking.hidden = true;
          if (!playing) {
            stopStallWatch(s);
            s.steadySince = null;
          } else if (s.state !== "playing" || s.stall === null) watchForStall(s);
          if (playing && s.pause) clearPause(s);
          s.wanted = playing;
          win.clearTimeout(s.clearPausedCue);
          if (!playing && s.embedded) s.clearPausedCue = win.setTimeout(() => {
            if (s === session && !s.wanted && s.embedded) s.renderer?.cue("");
          }, 4000);
          if (!playing) s.lastBingeFrame = null;
          s.state = playing ? "playing" : "paused";
          syncMatch(s);
          if (s.shifted) tickClock(s);
          else if (landed) drawClock(s);
          if (playing) { applyAudio(s); applyCaptions(s); }
          if (!playing && s.tracker) s.tracker.idle();
          if (!playing) schedulePauseRating(s); else win.clearTimeout(s.ratingTimer);
          keepScreenAwake(playing);
          showBuffer(s, false);
          if (!playing) {
            progress(s, true, false);
            flushActivity();
          }
          refresh();
          if (landed) binge(s, s.position, false);
          if (!keepHidden) chrome(true);
          // Paused with nothing focused: Play is focused, so OK resumes and the state is plain.
          if (!playing && !s.live && !previewing && !ui.panel.hidden && ui.menu.hidden) {
            ui.row.hidden = false;
            if (doc.activeElement === root) ui.toggle?.focus();
          }
        },
        subtitle(duration, text) {
          if (session !== s || s.scrub) return;
          if (s.stream && !s.embedded) {
            // A reference line for stream sync: recorded on the media clock, never drawn.
            const at = s.renderer.position();
            if (at !== null) s.stream.sync.record(Math.round(at * 1000), Number(duration), text);
            return;
          }
          if (!s.embedded) return;
          s.renderer.avplay(duration, text);
          const line = s.renderer.visible().join(" ");
          if (line) {
            const start = s.renderer.position() ?? s.position;
            while (s.seenCues.length && s.seenCues[s.seenCues.length - 1].start >= start) s.seenCues.pop();
            s.seenCues.push({start, end:start + Number(duration) / 1000, text:line, trackIndex:s.appliedCaptionIndex});
            if (s.seenCues.length > 200) s.seenCues.shift();
          }
        },
        time(position, duration) {
          if (s !== session || s.rolling) return;
          if (s.scrub) {
            // The picture keeps moving while the finger is down. Back should
            // show the latest frame, even if an earlier seek just settled.
            s.scrub.observed = Math.max(0, positive(position) - archiveOffset);
            return;
          }
          const previous = s.position;
          s.position = Math.max(0, positive(position) - archiveOffset);
          s.renderer?.tick(s.position);
          if (s.shifted) {
            s.mediaDuration = Math.max(0, positive(duration) - archiveOffset);
            if (s.seekProbe && checkArchiveSeek(s)) return;
            if (program.start + s.position * 1000 >= program.end) { archiveBoundary(s); return; }
            if (s.rollAt && program.start + s.position * 1000 >= s.rollAt && rollArchive(s)) return;
          }
          if (!s.shifted && positive(duration) && s.duration !== duration) { s.duration = duration; drawMarkers(s); drawClock(s); }
          else if (!s.live && Math.abs(previous - s.position) > 2) drawClock(s);
          if (s.position > 0) s.hasPlayed = true;
          // Time actually played this attempt, for next-episode preparation; seeks don't count.
          const step = s.position - (s.lastPlayed ?? s.position);
          if (s.state === "playing" && step > 0 && step < 2) s.playedMs += step * 1000;
          s.lastPlayed = s.position;
          if (s.stream) watchStream(s);
          // Steps that waited for AVPlay to list its tracks (it lists none while seeking).
          // Throttled by playback time, so nothing retries while paused or seeking.
          else if (s.fileMeta && !s.syncOff && !s.streamFailed && !(Math.abs(s.position - s.streamCheckedAt) < 2)) {
            s.streamCheckedAt = s.position;
            startStream(s);
            if (!s.stream && s.speechTiming && !s.offset && !s.alignment && !s.autoSyncJob && !s.translation &&
                s.fileMeta.kind !== "lines" && s.fileMeta.audioAttempt !== s.speechTiming.track_index) {
              const reference = audioReference(s);
              if (reference) { s.fileMeta.audioAttempt = reference.track; beginAutoSync(s, reference); }
            }
          }
          if (s.autoSyncJob && !s.autoSyncJob.checking) checkAutoSync(s);
          if (s.autoArmed && !s.autoTried && !(Math.abs(s.position - s.autoCheckedAt) < 1)) { s.autoCheckedAt = s.position; autoOnline(s); }
          if (s.next) prepareNext(s);
          if (s.position >= s.resumeFloor) s.resumeFloor = 0;
          refresh();
          progress(s, false, false);
        },
        frame(position) {
          if (session !== s || s.scrub || s.state !== "playing" || s.lastFrame === position) return;
          s.lastFrame = position;
          s.rejoining = false;
          s.frameAt = win.performance?.now() ?? Date.now();
          if (s.buffering) showBuffer(s, false);
          s.failure = null;
          if (s.live && !s.remembered) {
            s.remembered = true;
            store.rememberChannel?.(s.item);
          }
          // Home by time of day counts a start once a title really plays full screen (state.js).
          if (!s.counted && !previewing) {
            s.counted = true;
            store.countStart?.(s.item);
          }
          // After a reconnect, steady playback re-arms the reconnect budget.
          if (s.reconnects) {
            const now = Date.now();
            s.steadySince ??= now;
            if (now - s.steadySince >= STEADY_MS) { s.reconnects = 0; s.steadySince = null; }
          }
          s.tracker?.frame(s.frameAt, position, s.duration);
          if (!s.live) binge(s, position);
          if (session !== s) return;
          applyAudio(s);
          applyCaptions(s);
          if (!s.measured && !(s.measureAt > Date.now()) && s.state === "playing" && position >= (s.live ? .3 : 1.5)) measure(s);
        },
        tracksChanged() {
          s.checkAudioAt = 0;
          applyAudio(s);
          s.checkCaptionsAt = 0;
          s.captionChecks = 0;
          s.appliedCaptionIndex = undefined;
          applyCaptions(s);
          startStream(s);
          autoOnline(s);
        },
        buffer(busy) {
          if (busy && !s.decoderBuffering) s.bufferEvents++;
          s.decoderBuffering = busy;
          if (s.seeking) return;
          if (s.buffering !== (busy && s.wanted)) showBuffer(s, busy && s.wanted);
        },
        notice(message) { ui.note.textContent = message; chrome(true); },
        error(reason) { failed(s, reason); }, end
      };
      s.connect = position => {
        if (s.wanted) watchForStall(s);
        try {
          const url = provider.streamUrl(item, archiveFrom ? {...program, start:archiveFrom} : options.program);
          if (!/^https?:\/\//i.test(url)) { failed(s, "FORMAT"); return; }
          const av = win.webapis && win.webapis.avplay;
          s.engine = av && typeof av.open === "function" ?
            samsungEngine(ui.surface, av, events, s.live, s.picture, s.durable) : browserEngine(ui.surface, events, program ? "ts" : item.extension);
          if (!av && s.picture !== pictureModes.Fit) s.engine.picture(s.picture);
          if (previewing) positionVideo();
          if (!s.wanted) s.engine.setPlaying(false);
          // A read left by the previous title finishes letting go first, then this title's own.
          const settling = av && headerSettling, read = av && headerReadable(s, url);
          s.engine.start(url, position + archiveOffset, read ? () => Promise.resolve(settling).then(() => readHeader(s, url)) :
            settling ? () => settling : null);
        } catch (error) { failed(s, error); }
      };
      function startAt(position) {
        if (session !== s) return;
        s.resumeFloor = position;
        s.tracker = activity && activity.playback(item, options.origin, {link:options.contextLink, previous:options.previous,
          startKind:options.previous ? "next" : options.startOver ? "replay" : position > 0 ? "resume" : "beginning",
          surface:shifted ? "catchup" : previewing ? "guide_preview" : "live_full"});
        s.connect(position);
      }
      const lookup = durable && !saved && !options.startOver && retryAt == null && coldProgress?.(item);
      if (!lookup) startAt(resumeAt);
      else {
        // A known local checkpoint starts immediately. On a cold miss give this one
        // read a short head start, and never seek a viewer after playback has begun.
        let timer;
        const deadline = new Promise(resolve => { timer = win.setTimeout(() => resolve(null), 500); });
        Promise.race([lookup.catch(() => null), deadline]).then(found => {
          win.clearTimeout(timer);
          if (session !== s) return;
          const checkpoint = store.progress(found || item);
          startAt(checkpoint && !checkpoint.completed ? positive(checkpoint.position) : 0);
        });
      }
    }

    function setPlaying(wanted) {
      const s = session;
      if (!s.engine) {
        if (s.state === "loading" || s.state === "reconnecting") { s.wanted = wanted; return; }
        if (wanted) open(s.item, Object.assign({}, s.options, {
          startOver: s.state === "ended" || s.options.startOver && !s.hasPlayed
        }), s.state === "error" ? s.retryAt : undefined);
        return;
      }
      s.wanted = wanted;
      if (!wanted) {
        stopStallWatch(s);
        showBuffer(s, false);
      } else if (s.stall === null && !s.seeking) watchForStall(s);
      try { s.engine.setPlaying(wanted); } catch (_) { failed(s); return; }
      refresh();
      chrome(true);
    }

    // Rating the title from the player. rating-prompt.js holds when it shows; these connect it
    // to the session. The Pause key itself builds and decides nothing: the choices follow a few
    // seconds later, stay through Resume and leave with the panel, so Resume repaints nothing.
    function ratingHandle(s) {
      if (!ratingAPI || s.live || s.shifted || !s.durable || previewing) return null;
      if (s.rating === undefined) s.rating = activity.titleRating(s.item, s.options.origin) || null;
      return s.rating;
    }

    function ratingRow(name, into) {
      if (!ui[name]) {
        const row = ui[name] = ratingAPI.row(into, {choose: value => !!session?.rating?.rate(value, row.surface)});
      }
      return ui[name];
    }

    const watchedMs = s => s.resumedFrom * 1000 + (s.playedMs || 0);
    const finale = s => Number(s.next?.season) > Number(s.item.season);

    function schedulePauseRating(s) {
      win.clearTimeout(s.ratingTimer);
      if (ratingAPI && s.durable && !ui?.rate?.visible()) s.ratingTimer = win.setTimeout(() => offerPauseRating(s), ratingAPI.PAUSE_DELAY_MS);
    }

    function offerPauseRating(s) {
      if (session !== s || s.wanted || s.state !== "paused" || s.scrub || s.syncStrip || ui.panel.hidden ||
          !ui.menu.hidden || !ui.upNext.hidden || ui.rate?.visible()) return;
      const handle = ratingHandle(s);
      if (!handle) return;
      const current = handle.current();
      const mode = ratingAPI.pauseMode({current, asked:ratingMemory.asked(handle.id), followed:!!s.options.previous,
        watchedMs:watchedMs(s), durationMs:(s.duration || 0) * 1000});
      if (!mode) return;
      if (mode === "ask") ratingMemory.mark(handle.id);
      const row = ratingRow("rate", ui.panel);
      row.surface = "player_pause";
      row.show({mode, kind:handle.kind, current});
    }

    // A meaningful end asks once per title ("How was it?"); a rated title shows its rating.
    function offerEndRating(s) {
      const handle = ratingHandle(s);
      if (!handle) return;
      const current = handle.current(), key = "end:" + handle.id, ask = !current && !ratingMemory.asked(key);
      if (ask) ratingMemory.mark(key);
      const row = ratingRow("rate", ui.panel);
      row.surface = "player_end";
      row.show({mode:ask ? "ask" : current ? "rated" : "compact", kind:handle.kind, current, end:true});
    }

    // A season finale asks in the Up Next card, once, while the countdown keeps running.
    function offerFinaleRating(s) {
      if (!finale(s)) return;
      const handle = ratingHandle(s), key = handle && "end:" + handle.id;
      if (!handle || handle.current() || ratingMemory.asked(key) ||
          !ratingAPI.watched({followed:!!s.options.previous, watchedMs:watchedMs(s), durationMs:(s.duration || 0) * 1000})) return;
      ratingMemory.mark(key);
      const row = ratingRow("finale", ui.upNext);
      row.surface = "player_end";
      row.show({mode:"ask", kind:handle.kind, current:"", end:true});
    }

    function hideRating() {
      if (session) win.clearTimeout(session.ratingTimer);
      if (!ui?.rate?.visible()) return;
      const focused = ui.rate.contains(doc.activeElement);
      ui.rate.hide();
      if (focused) root.focus();
    }

    // Down reaches the choices from the buttons (or with nothing focused), Left/Right move
    // between them, Up returns to the button you came from. In Up Next they sit under
    // Watch credits. Play/Pause, Back and every other key keep their usual meaning.
    function ratingKey(s, key, event) {
      if (!ui.menu.hidden || s.scrub || strip) return false;
      const upNext = !ui.upNext.hidden, row = upNext ? ui.finale : ui.rate, from = doc.activeElement;
      if (!row?.visible()) return false;
      if (row.contains(from)) {
        const handled = row.key(key, event);
        const back = ui.rateFrom && !ui.rateFrom.hidden && !ui.rateFrom.disabled ? ui.rateFrom : ui.toggle;
        if (handled === "up") (upNext ? ui.credits : back).focus();
        else if (upNext && key === "ArrowDown") {
          if (!ui.skip.hidden) ui.skip.focus();
          else if (!s.live) showControls(s, s.ready && !ui.timeline.hidden ? ui.timeline : null);
        }
        if (handled && !upNext) chrome(true);
        return !!handled;
      }
      if (upNext) {
        if (!(key === "ArrowDown" && from === ui.credits || key === "ArrowUp" && from === ui.skip)) return false;
      } else {
        const buttons = Array.from(ui.row.querySelectorAll("button"));
        if (key !== "ArrowDown" || !(buttons.includes(from) || ui.row.hidden && from === root)) return false;
        ui.rateFrom = buttons.includes(from) ? from : null;
        chrome(true);
      }
      row.focus();
      return true;
    }

    // Live pause and time-shift. live-pause.js holds the measured rules; these functions
    // connect them to the session, the decoder and the paused card.
    function pauseCard() {
      if (!ui.pause) ui.pause = pauseAPI.card(root, {resume:() => resumeLive(session), live:() => goLive(session),
        tracks:() => { ui.pause.hide(); subtitleSheet(); }});
      return ui.pause;
    }

    // Live channels and live time-shift (Start over, Resume from and their rolls) pause with
    // the card. A programme opened from the guide keeps the player's plain pause and hold.
    function pauseLive(s) {
      if (s !== session || s.pause || previewing || !(s.live || s.shifted && s.options.timeshift) ||
          !s.engine || !s.ready || s.state !== "playing") return false;
      if (s.scrub) finishScrub(s, false);
      let hls = false;
      try { hls = s.live && /\.m3u8(?:[?#]|$)/i.test(provider.streamUrl(s.item)); } catch (_) {}
      const program = s.shifted ? s.options.program : null;
      const p = s.pause = {at:Date.now(), held:true, shifted:!!s.shifted, hls, program, rows:[],
        content:program ? program.start + s.position * 1000 : Date.now() - (s.lagMs || 0)};
      if (s.item.catchupDays > 0) archiveRows(s).then(rows => {
        if (s.pause !== p) return;
        p.rows = rows;
        if (!p.shifted) p.program = archiveRowAt(s, p.content - pauseAPI.FRAME_LAG_MS, rows);
        renderPause(s);
      });
      closeStrip();
      clearChannelEntry(s);
      ui.menu.hidden = true;
      ui.padKey = null;
      setPlaying(false);
      if (session !== s || s.pause !== p) return true;
      s.banner = s.controls = false;
      chrome(false);
      if (s.shifted) archiveTime(s);
      showPause(s);
      return true;
    }

    // The guide row holding a moment. A catch-up channel without one still has its archive.
    function archiveRowAt(s, at, rows) {
      const row = pauseAPI.programmeAt(rows, at, r => archived(s, r));
      if (row) return row;
      const unlisted = {title:displayTitle(s.item), unlisted:true, channelId:s.item.id, catchup:true,
        start:pauseAPI.minute(at) - 3600000, end:Date.now() + 3600000};
      return archived(s, unlisted) ? unlisted : null;
    }

    function showPause(s) {
      const card = pauseCard();
      renderPause(s);
      card.show(true);
      tickPause(s);
    }

    function renderPause(s) {
      const p = s.pause, card = ui?.pause;
      if (!p || !card || session !== s) return;
      const now = Date.now(), plan = pauseAPI.plan(p, now, p.program);
      p.shown = plan.kind;
      const view = pauseAPI.texts(p, plan, now, {catchup:s.item.catchupDays > 0, time:format.time});
      const airing = s.live && ui.liveInfo && !ui.liveInfo.current.hidden && ui.liveInfo.title.textContent;
      view.context = [displayTitle(s.item), p.program ? !p.program.unlisted && p.program.title : airing].filter(Boolean).join(" · ");
      view.tracksAvailable = s.ready && !!s.engine;
      card.render(view);
    }

    // Ticks on whole seconds of the pause, so the card changes as the 20 s hold ends.
    function tickPause(s) {
      win.clearTimeout(s.pauseTimer);
      const p = s.pause;
      if (session !== s || !p) return;
      if (p.held && Date.now() - p.at >= pauseAPI.RELEASE_MS) releasePaused(s);
      renderPause(s);
      s.pauseTimer = win.setTimeout(() => tickPause(s), 1000 - (Date.now() - p.at) % 1000);
    }

    // Free the provider connection (often the account's only one); Resume reconnects.
    function releasePaused(s, dropped) {
      const p = s.pause;
      if (!p) return;
      p.held = false;
      if (dropped) p.dropped = true;
      if (s.engine) {
        const engine = s.engine;
        s.engine = null;
        s.ready = false;
        engine.release();
      }
      if (s.tab && !ui.menu.hidden) dismissTracks();
      else renderPause(s);
    }

    function clearPause(s) {
      win.clearTimeout(s.pauseTimer);
      s.pause = null;
      if (session === s) {
        ui?.pause?.hide();
        if (s.shifted) archiveTime(s);
      }
    }

    function resumeLive(s) {
      const p = s?.pause;
      if (!p || session !== s) return;
      // A press just after the hold ends still gets what the card showed.
      const plan = pauseAPI.plan(p, Date.now(), p.program, p.shown === "buffer" ? 1500 : 0);
      if (plan.kind === "buffer") {
        clearChannelEntry(s);
        clearPause(s);
        if (s.live) s.lagMs = plan.behind;
        setPlaying(true);
        showLag(s);
        return;
      }
      if (plan.kind === "archive") {
        const own = p.program && p.program.start <= plan.at && plan.at < p.program.end;
        const row = own ? p.program : archiveRowAt(s, plan.at, p.rows);
        if (row && reopenChannel(s, row, {timeshift:true, archiveFrom:plan.at})) return;
      }
      goLive(s, s.item.catchupDays > 0 ? "Back to live" : "Back to live · this channel can’t be paused that long");
    }

    function showLag(s) {
      if (session !== s || !s.live) return;
      pauseCard().lag(s.lagMs);
      if (ui.liveNow) ui.liveNow.hidden = !(s.lagMs > 0);
    }

    // Returns whether the broadcast reopened. A hidden channel can't: keep the screen and say so.
    function goLive(s, notice) {
      if (!s || session !== s) return false;
      if (!reopenChannel(s, undefined, {timeshift:undefined})) {
        if (s.pause) showPause(s);
        message(s, "Channel unavailable");
        return false;
      }
      clearPause(s);
      if (notice) pauseCard().notice(notice);
      return true;
    }

    // An archive response holds what was recorded when it was requested. Open the next one
    // where it runs out (a whole minute, so nothing repeats) instead of jumping to live.
    function rollArchive(s) {
      const at = s.rollAt, position = s.options.program.start + s.position * 1000;
      s.rollAt = null;
      if (position - at > 5000 || !pauseAPI.recorded(at, Date.now())) return false;
      return reopenChannel(s, s.options.program, {archiveFrom:at});
    }

    // The response ended or stalled before the programme did. Returns whether it reopened.
    function continueArchive(s) {
      const program = s.options.program, now = Date.now(), position = program.start + s.position * 1000;
      if (session !== s || !s.shifted || position >= program.end - (program.end <= now ? 60000 : 1000) ||
          pauseAPI.minute(position) <= s.archiveStart) return false;
      if (pauseAPI.recorded(position, now)) return reopenChannel(s, program, {archiveFrom:pauseAPI.minute(position)});
      return goLive(s, "Caught up · back to live");
    }

    // A time-shift's response starts at a minute; a scrub before it opens the archive there.
    function archiveBefore(s, to) {
      if (!s.shifted) return false;
      const at = s.options.program.start + to * 1000;
      return at < s.archiveStart && reopenChannel(s, s.options.program, {archiveFrom:pauseAPI.minute(at)});
    }

    // AVPlay lands archive seeks short of the target (~34 s on the household provider's
    // timeshift TS), and each seek blocks the TV for 1–3 s. Learn the error from the first
    // seek on a channel, correct it once, then aim ahead on that channel.
    let archiveSeek = {bias:0};
    function archiveBias(s, to) {
      if (!s.shifted) return 0;
      if (archiveSeek.provider !== provider || archiveSeek.id !== s.item.id) archiveSeek = {provider, id:s.item.id, bias:0};
      s.seekProbe = {target:to, bias:archiveSeek.bias, synthetic:true};
      return archiveSeek.bias;
    }

    function checkArchiveSeek(s) {
      const probe = s.seekProbe;
      // The engine first reports the requested position, then what the decoder shows.
      if (probe.synthetic) { probe.synthetic = false; s.position = probe.target; return false; }
      const error = probe.target - s.position;
      s.seekProbe = null;
      // A seek aimed at the end of what has aired is clamped, which says nothing about the error.
      if (Math.abs(error) < 4 || probe.corrected || probe.target + Math.max(0, probe.bias) >= (s.duration || Infinity) - 10) return false;
      archiveSeek.bias = Math.max(-60, Math.min(60, probe.bias + error));
      s.seekProbe = {target:probe.target, bias:archiveSeek.bias, synthetic:true, corrected:true};
      try { s.engine.seek(probe.target + archiveSeek.bias + s.archiveOffset); } catch (_) { s.seekProbe = null; return false; }
      s.position = probe.target;
      return true;
    }

    function askLive(s) {
      if (!s.shifted || !s.options.timeshift || previewing) return false;
      const hadControls = !ui.panel.hidden && !ui.row.hidden;
      const keep = () => {
        dismissTracks();
        if (!s.pause && !hadControls) chrome(false);
      };
      const menu = showMenu("Go back to live?", hadControls ? ui.more : root, keep);
      button(menu, "Go live", () => goLive(s)).focus();
      button(menu, "Keep watching", keep);
      button(menu, "Stop and browse", () => close("stop")); // launch.js: a stopped channel says so
      return true;
    }

    function pauseKey(s, key, event) {
      const card = ui.pause;
      if (previewing || !card || !ui.menu.hidden || strip) return false;
      if (key === "MediaPlay" || key === "MediaPlayPause" || key === " ") {
        if (!event.repeat) resumeLive(s);
        return true;
      }
      // Pause, and seeking keys that would move the picture under the card, show the card.
      if (key === "MediaPause" || key === "MediaFastForward" || key === "MediaRewind") {
        if (!card.visible()) showPause(s);
        return true;
      }
      if (["Back", "Escape", "Backspace", "BrowserBack"].includes(key)) {
        if (!card.visible()) return false;
        if (!event.repeat) { card.dismiss(); renderPause(s); root.focus(); }
        return true;
      }
      if (card.visible()) return card.key(key, event);
      if (["Enter", "ArrowLeft", "ArrowRight", "ArrowUp", "ArrowDown"].includes(key)) {
        if (!event.repeat) showPause(s);
        return true;
      }
      return false;
    }

    function drawMarkers(s) {
      ui.markers.textContent = "";
      if (!s.duration) return;
      for (const part of s.segments || []) {
        if (part.start >= s.duration || part.end > s.duration) continue;
        const mark = element(ui.markers, "span", "tvp-marker");
        mark.style.left = (100 * part.start / s.duration) + "%";
        mark.title = part.type + " " + clock(part.start);
      }
    }

    function seekTarget(s, value) {
      // AVPlay cannot seek to the end. Give the last frame the same margin
      // as a resumed title, including on a stream that rounds to seconds.
      const tail = s.durable && s.duration > 1 ? 1 : 0.1;
      return Math.max(0, Math.min(value, s.duration - tail));
    }

    // The picture keeps playing while the cursor moves (a scrub never pauses); one seek lands
    // 700 ms after the last press, because each AVPlay seek blocks the TV for 1–3 s.
    function scrub(s, key, repeat, value) {
      if (!s.engine || s.live || !s.ready || !s.duration || awaitingResume(s)) return false;
      const now = win.performance?.now() ?? Date.now();
      if (!s.scrub) {
        s.scrub = {original:s.position, target:s.position};
        s.lastBingeFrame = null;
        showControls(s, ui.timeline);
        ui.ghost.style.left = Math.min(100, 100 * s.position / s.duration) + "%";
        ui.ghost.hidden = ui.scrubText.hidden = false;
      }
      const cursor = s.scrub;
      if (!repeat || cursor.key !== key) cursor.heldAt = now;
      cursor.key = key;
      const held = now - cursor.heldAt;
      const step = held >= 4000 ? 300 : held >= 2500 ? 60 : held >= 1000 ? 30 : 10;
      if (value != null) cursor.target = value;
      else if (/^\d$/.test(key)) cursor.target = Number(key) * s.duration / 10;
      else if (key === "ChannelUp" || key === "ChannelDown") {
        const forward = key === "ChannelUp";
        const stops = (s.segments || []).flatMap(p => [p.start, p.end]).filter(t => t <= s.duration).sort((a,b) => a-b);
        const mark = forward ? stops.find(t => t > cursor.target + 0.1) : stops.reverse().find(t => t < cursor.target - 0.1);
        cursor.target = mark ?? cursor.target + (forward ? 1 : -1) * s.duration * 0.1;
      } else cursor.target += key === "ArrowLeft" ? -step : step;
      cursor.target = seekTarget(s, cursor.target);
      const offerPrevious = s.shifted && key === "ArrowLeft" && cursor.target === 0;
      const shift = cursor.target - cursor.original;
      const cue = s.fileId ? subs.nearest(s.renderer.cues(), s.renderer.fileTimeAt(cursor.target)) : subs.nearest(s.seenCues, cursor.target);
      ui.scrubText.style.setProperty?.("--at", (100 * cursor.target / s.duration) + "%");
      ui.destination.textContent = clock(cursor.target);
      ui.delta.textContent = (shift < 0 ? "−" : "+") + clock(Math.abs(shift));
      ui.excerpt.textContent = cue?.text?.replace(/<[^>]+>/g, "").replace(/\s+/g, " ").slice(0, 150) || "";
      ui.time.textContent = clock(s.duration - cursor.target) + " left";
      drawPosition(s);
      drawClock(s);
      chrome(true);
      win.clearTimeout(s.scrubTimer);
      s.scrubTimer = win.setTimeout(() => { if (s === session) finishScrub(s, true); }, 700);
      if (offerPrevious) previousProgramme(s);
      return true;
    }

    function finishScrub(s, commit) {
      const cursor = s.scrub;
      if (!cursor) return false;
      win.clearTimeout(s.scrubTimer);
      s.scrub = null;
      ui.ghost.hidden = ui.scrubText.hidden = true;
      if (commit) {
        seek(cursor.target);
        if (s !== session) return true;
        s.scrubbedAt = win.performance?.now() ?? Date.now();
      } else if (cursor.observed != null) {
        s.position = s.lastPlayed = cursor.observed;
        s.renderer?.tick(s.position);
        binge(s, s.position, false);
      }
      s.renderer?.setPlaying(s.state === "playing" && !s.buffering && !s.seeking);
      drawClock(s);
      refresh();
      return true;
    }

    function seek(target) {
      const s = session;
      if (!s.engine || !s.ready || s.live || !s.duration || awaitingResume(s)) return;
      const to = seekTarget(s, target);
      if (s.durable && to === seekTarget(s, s.position)) return;
      if (archiveBefore(s, to)) return;
      cancelAutoSync(s);
      s.resumeFloor = 0;
      hideResumed();
      s.lastBingeFrame = null;
      if (s.tracker) s.tracker.idle(true);
      try {
        s.renderer?.seek(to);
        s.position = s.lastPlayed = to;
        s.engine.seek(to + s.archiveOffset + archiveBias(s, to));
        if (session !== s) return;
        binge(s, s.position, false);
        if (s.stream) { s.stream.sync.seeked(); s.stream.since = to; }
        if (s.syncStrip) drawSyncStrip(s);
      }
      catch (_) { ui.note.textContent = "This stream does not support seeking."; }
      refresh();
      chrome(true);
    }

    function dismissTracks() {
      const pausedTracks = session.tab && !session.wanted;
      session.tab = null;
      ui.sheetTabs = ui.sheetBody = null;
      ui.menuBack = null;
      ui.menu.hidden = true;
      ui.padKey = null;
      const target = pausedTracks && ui.toggle || ui.menuOpener || ui.tracks;
      ui.menuOpener = null;
      if (session.pause) {
        renderPause(session);
        ui.pause.show(true);
      } else {
        const inRow = Array.from(ui.row.querySelectorAll("button")).includes(target);
        if (inRow && session.live) { session.controls = true; session.banner = false; }
        chrome(true);
        if (inRow && !ui.panel.hidden) ui.row.hidden = false;
        if (target && !target.hidden && !target.disabled) target.focus();
        else restFocus();
      }
    }

    function back() {
      if (session?.state === "error") return close();
      if (!session) return false;
      if (finishScrub(session, false)) return true;
      if (session.channelDigits) { clearChannelEntry(session); return true; }
      if (!ui.menu.hidden) {
        if (ui.menuBack) { const step = ui.menuBack; ui.menuBack = null; step(); }
        else dismissTracks();
        return true;
      }
      if (strip) {
        if (!strip.guide.hidden) focusStrip();
        else {
          closeStrip();
          if (session.pause) showPause(session);
          else chrome(false);
        }
        return true;
      }
      if (!ui.upNext.hidden) { session.hiddenNext = true; hideNext(); return true; }
      if (!ui.panel.hidden && (session.banner || session.controls ||
          session.state === "playing" || session.state === "paused" || session.state === "ended")) {
        chrome(false);
        return true;
      }
      if (askLive(session)) return true;
      if (session.pause && !previewing) return close("stop");
      return (!previewing && leave()) || close();
    }

    // Films, episodes and catch-up. A key acts only on what the viewer can see focused. With
    // nothing focused (the picture alone, or the panel shown by itself) the first key only shows
    // the controls and where focus is: ◀▶ the timeline, ▲▼ and OK the buttons. ◀▶ seek only on
    // the focused timeline and never pause. Up and Down follow the screen: Up Next, Skip, the
    // timeline, the resume chip, the buttons, then the rating choices (ratingKey); Down on the
    // buttons never jumps back up.
    const rowButtons = () => Array.from(ui.row.querySelectorAll("button")).filter(b => !b.disabled && !b.hidden);
    function rowHome(row = rowButtons()) {
      return row.includes(ui.lastRow) ? ui.lastRow : row.includes(ui.toggle) ? ui.toggle : row[0] || root;
    }
    function showControls(s, target) {
      s.controls = true;
      chrome(true);
      if (ui.panel.hidden) return;
      ui.row.hidden = false;
      (target || (s.state !== "paused" && !ui.skip.hidden ? ui.skip : rowHome())).focus();
    }
    // The "Resumed at … · Start over" chip: reached with ▲ from the buttons, never by the first key.
    // When it goes (5 s, or Start over), focus it held moves to the buttons, never to nothing (C19).
    function hideResumed() {
      if (!ui?.resumed || ui.resumed.hidden) return;
      const focused = doc.activeElement === ui.resumed;
      ui.resumed.hidden = true;
      if (!focused) return;
      if (ui.panel.hidden) restFocus();
      else { ui.row.hidden = false; rowHome().focus(); }
    }

    // An OK straight after a seek lands reads as "confirm", not as Pause.
    const justScrubbed = s => (win.performance?.now() ?? Date.now()) - (s.scrubbedAt ?? -Infinity) < 1500;
    function vodKey(s, key, event) {
      const active = doc.activeElement, row = rowButtons(), panel = !ui.panel.hidden;
      const seekable = s.ready && !ui.timeline.hidden;
      const onTimeline = panel && seekable && active === ui.timeline;
      const onResumed = panel && !ui.resumed.hidden && active === ui.resumed;
      const onRow = panel && !ui.row.hidden && row.includes(active);
      const onSkip = !ui.skip.hidden && active === ui.skip;
      const nextCard = !ui.upNext.hidden;
      if (nextCard && [ui.playNow, ui.credits].includes(active) && key !== "ArrowLeft" && key !== "ArrowRight") return false;
      if (onRow) ui.lastRow = active;
      if (key === "Enter") {
        if (event.repeat) return true;
        if (onTimeline) {
          if (!justScrubbed(s) && !(s.shifted && s.wanted && pauseLive(s))) setPlaying(!s.wanted);
          chrome(true);
        } else if (onRow || onResumed || onSkip) active.click();
        else if (s.state === "ended" && s.next) next();
        else if (nextCard) ui.playNow.focus();
        else showControls(s);
        return true;
      }
      if (key === "ArrowLeft" || key === "ArrowRight") {
        if (onTimeline || s.scrub) return scrub(s, key, event.repeat) || true;
        if (onRow) {
          const index = Math.max(0, Math.min(row.length - 1, row.indexOf(active) + (key === "ArrowRight" ? 1 : -1)));
          chrome(true);
          row[index].focus();
        } else showControls(s, seekable ? ui.timeline : null);
        return true;
      }
      const up = key === "ArrowUp";
      if (onTimeline && s.scrub) finishScrub(s, true);
      const aboveTimeline = () => !ui.skip.hidden ? ui.skip : nextCard ? (ui.finale?.visible() ? "finale" : ui.credits) : null;
      let target;
      if (onTimeline) target = up ? (aboveTimeline() || ui.timeline) : !ui.resumed.hidden ? ui.resumed : rowHome(row);
      else if (onResumed) target = up ? (seekable ? ui.timeline : aboveTimeline() || ui.resumed) : rowHome(row);
      else if (onRow) target = up ? (!ui.resumed.hidden ? ui.resumed : seekable ? ui.timeline : aboveTimeline() || active) : active;
      else if (onSkip && up) target = nextCard ? (ui.finale?.visible() ? "finale" : ui.credits) : ui.skip;
      else if (onSkip) { showControls(s, seekable ? ui.timeline : null); return true; }
      else if (nextCard) target = ui.playNow;
      else { showControls(s); return true; }
      if (target === "finale" || target === ui.credits || target === ui.playNow || target === ui.skip) {
        if (panel) chrome(true);
        if (target === "finale") ui.finale.focus(); else target.focus();
        return true;
      }
      chrome(true);
      ui.row.hidden = false;
      target.focus();
      return true;
    }

    function handleKey(event, remoteKey) {
      if (!session) return false;
      const s = session;
      const key = keyCodes[event.keyCode] || remoteKey || event.key;
      const isBack = key === "Back" || key === "Escape" || key === "Backspace" || key === "BrowserBack";
      if (s.syncStrip && syncKey(s, key, event)) return true;
      if (key !== "Enter" && s.match?.dismissOffer() && isBack) return true;
      if (s.live && s.channelDigits && (key === "Enter" || isBack)) {
        if (!event.repeat) { if (key === "Enter") commitChannel(s); else clearChannelEntry(s); }
        return true;
      }
      if (s.pause && pauseKey(s, key, event)) return true;
      if (s.scrub && key === "Enter") { if (!event.repeat) finishScrub(s, true); return true; }
      if (ratingKey(s, key, event)) return true;
      if (!s.live && ui.menu.hidden && (s.scrub || s.ready)) {
        // Explicit jumps, drawn on the timeline: digits (the 123 pad) and CH ± (marks or a tenth).
        if (/^[0-9]$/.test(key) || key === "ChannelUp" || key === "ChannelDown") return scrub(s, key, event.repeat);
        if (s.scrub && ["MediaPlayPause","MediaPause","MediaPlay","MediaStop"].includes(key)) finishScrub(s, false);
      }
      if (!ui.menu.hidden && s.tab && (key === "ArrowLeft" || key === "ArrowRight")) {
        if (!event.repeat) {
          const onTab = !!ui.sheetTabs?.includes(doc.activeElement);
          subtitleSheet(sheetTabs[(sheetTabs.indexOf(s.tab) + (key === "ArrowLeft" ? 3 : 1)) % 4], false, onTab);
        }
        return true;
      }
      if (ui.padKey?.(key, event)) return true;
      if (s.live && ui.menu.hidden && /^[0-9]$/.test(key)) {
        if (!event.repeat) enterDigit(s, key);
        return true;
      }
      if (s.channelDigits && key === "Enter") {
        if (!event.repeat) commitChannel(s);
        return true;
      }
      if (isBack) return event.repeat || back();
      if (key === "MediaStop") return close(s.live ? "stop" : undefined);
      const allowZap = ui.menu.hidden || s.state === "error";
      if (key === "MediaTrackNext") {
        if (!event.repeat && allowZap) mediaCommand("next");
        return true;
      }
      if (key === "ChannelUp" || key === "ChannelDown" || key === "PreviousChannel" || key === "MediaTrackPrevious") {
        if (!event.repeat && allowZap) {
          if (key === "MediaTrackPrevious") mediaCommand("previous");
          else tune(key === "ChannelUp" ? 1 : key === "ChannelDown" ? -1 : 0);
        }
        return true;
      }
      if (key === "MediaPlay" || key === "MediaPause" || key === "MediaPlayPause" || key === " ") {
        if (!event.repeat) mediaCommand(key === "MediaPlay" || (key !== "MediaPause" && !s.wanted) ? "play" : "pause");
        return true;
      }
      if (key === "MediaFastForward" || key === "MediaRewind") {
        if (!ui.menu.hidden || strip) return true;
        if (s.live && s.item.catchupDays > 0 && key === "MediaRewind") {
          if (!event.repeat) startOver(s);
          return true;
        }
        // A held transport key can generate many more repeats while the
        // decoder is flushing. Move the same cursor as a held D-pad key.
        if (!s.live && (event.repeat || s.scrub)) {
          scrub(s, key === "MediaRewind" ? "ArrowLeft" : "ArrowRight", event.repeat);
          return true;
        }
        seek(s.position + (key === "MediaRewind" ? -SEEK_SECONDS : SEEK_SECONDS));
        return true;
      }
      if (!ui.sleepWarning.hidden && ui.menu.hidden && !strip && s.state !== "error" && ui.upNext.hidden && key === "Enter") {
        if (!event.repeat) ui.sleepWarning.click();
        return true;
      }
      if (key === "Info") {
        if (!event.repeat && s.state !== "error") {
          if (!ui.menu.hidden) dismissTracks();
          else if (s.pause) { if (ui.pause?.visible()) { ui.pause.dismiss(); renderPause(s); root.focus(); } else showPause(s); }
          else if (!ui.panel.hidden && (s.controls || !s.live)) chrome(false);
          else if (s.live) controls();
          else showControls(s);
        }
        return true;
      }
      if (s.live && s.state !== "error" && (key === "ChannelList" || key === "Guide")) {
        if (!event.repeat) { if (key === "ChannelList") openStrip(); else preview(true); }
        return true;
      }
      const arrows = ["ArrowLeft", "ArrowRight", "ArrowUp", "ArrowDown"];
      if (key !== "Enter" && key !== "Tab" && !arrows.includes(key)) return false;
      if (strip) return stripKey(key, event);
      if (key === "Enter" && !event.repeat && s.match?.accept()) return true;
      const menuOpen = !ui.menu.hidden;
      if (menuOpen && s.tab && ui.sheetBody && (key === "ArrowUp" || key === "ArrowDown")) {
        const bodyButtons = Array.from(ui.sheetBody.querySelectorAll("button")).filter(b => !b.disabled && !b.hidden);
        const activeTab = ui.sheetTabs?.[sheetTabs.indexOf(s.tab)];
        const onTab = !!ui.sheetTabs?.includes(doc.activeElement);
        const index = bodyButtons.indexOf(doc.activeElement);
        chrome(true);
        if (key === "ArrowDown") (onTab || index < 0 ? bodyButtons[0] : bodyButtons[Math.min(bodyButtons.length - 1, index + 1)])?.focus();
        else if (index > 0) bodyButtons[index - 1].focus();
        else (activeTab || bodyButtons[0])?.focus();
        return true;
      }
      if (menuOpen && !s.tab && ui.menu.className === "tvp-menu" && (key === "ArrowLeft" || key === "ArrowRight")) {
        if (key === "ArrowLeft" && ui.menuBack && !event.repeat) {
          const step = ui.menuBack;
          ui.menuBack = null;
          step();
        }
        return true;
      }
      if (!menuOpen && !s.live && key !== "Tab" && vodKey(s, key, event)) return true;
      // With nothing on screen, OK shows the controls on Pause (the tune banner's OK still lists channels).
      if (!menuOpen && s.live && key === "Enter" && !s.banner && ui.panel.hidden && ui.livePause) {
        if (!event.repeat) { controls(); ui.livePause.focus({preventScroll:true}); }
        return true;
      }
      if (!menuOpen && !ui.upNext.hidden) {
        if (key === "ArrowDown") {
          if (doc.activeElement === ui.credits) {
            if (!ui.skip.hidden) ui.skip.focus();
            else showControls(s, s.ready && !ui.timeline.hidden ? ui.timeline : null);
          } else ui.credits.focus();
        }
        else if (key === "ArrowUp") (doc.activeElement === ui.skip ? ui.credits : ui.playNow).focus();
        else if (key === "Enter" && !event.repeat) {
          const action = [ui.skip, ui.credits].includes(doc.activeElement) ? doc.activeElement : ui.playNow;
          action.click();
        }
        else if (key === "ArrowLeft" || key === "ArrowRight") seek(s.position + (key === "ArrowLeft" ? -SEEK_SECONDS : SEEK_SECONDS));
        return true;
      }
      if (!menuOpen && s.live && (["ArrowUp", "ArrowDown"].includes(key) ||
          key === "Enter" && (s.banner || ui.panel.hidden || doc.activeElement === root))) {
        if (!event.repeat) openStrip();
        return true;
      }
      if (!menuOpen && s.live && (ui.panel.hidden || ui.row.hidden)) {
        controls();
        if (key === "ArrowLeft" && !ui.restart.hidden) ui.restart.focus();
        return true;
      }
      const buttons = Array.from((menuOpen ? ui.menu : ui.row).querySelectorAll("button")).filter(b => !b.disabled && !b.hidden);
      if (!menuOpen && !ui.skip.hidden) buttons.unshift(ui.skip);
      const focused = buttons.indexOf(doc.activeElement);
      if (key === "Enter") {
        if (!event.repeat) {
          if (focused >= 0) buttons[focused].click();
          else if (s.state === "ended" && s.next) next();
          else if (!ui.skip.hidden) ui.skip.click();
          else if (s.live) controls();
          else if (!(s.shifted && s.wanted && pauseLive(s))) setPlaying(!s.wanted);
        }
      } else if (key === "Tab" || menuOpen || (focused >= 0 && (key === "ArrowLeft" || key === "ArrowRight"))) {
        const forward = key === "Tab" ? !event.shiftKey : (key === "ArrowRight" || key === "ArrowDown");
        const index = Math.max(0, Math.min(buttons.length - 1, focused + (forward ? 1 : -1)));
        chrome(true);
        buttons[index]?.focus();
      } else if (key === "ArrowLeft" || key === "ArrowRight") {
        if (s.live) controls();
        else seek(s.position + (key === "ArrowLeft" ? -SEEK_SECONDS : SEEK_SECONDS));
      } else {
        chrome(true);
        if (focused >= 0 && !ui.timeline.hidden) ui.timeline.focus();
        else (ui.skip.hidden ? ui.toggle : ui.skip).focus();
      }
      return true;
    }

    function selectChannel(item, options) {
      if (!previewing || item.kind !== "live") return false;
      const previousChannel = session.remembered ? session.item : session.options.previousChannel;
      // The Guide and any page outside the Live directory start their choice full screen.
      if ((options?.fromGuide || mode !== "preview") && (item.id !== session.item.id || options?.program)) {
        expand(); open(item, Object.assign({}, options, {previousChannel})); return true;
      }
      if (item.id === session.item.id) {
        if (options?.matchEvent) {
          session.match?.stop();
          session.match = null;
          session.options.matchEvent = options.matchEvent;
        }
        return expand();
      }
      options = Object.assign({}, options, {previousChannel});
      open(item, options);
      if (options.matchEvent) expand();
      return true;
    }

    function snapshot() {
      if (!session || !session.ready || ["ended", "error"].includes(session.state)) return null;
      const {item, live, state} = session;
      return {id: item.id, kind: item.kind, category: item.categoryId, resumeLive: live && state === "playing"};
    }

    return { open, close, back, preview, expand, present, dodge, selectChannel, handleKey, mediaCommand, settingsChanged, snapshot,
      isOpen: () => !!session, isPreview: () => previewing, mode: () => session ? mode : null,
      current: () => session?.live ? session.item : null };
  }

  const api = { create, matchesChannelNumber };
  if (typeof module !== "undefined" && module.exports) module.exports = api;
  if (typeof window !== "undefined") window.TVPlayer = api;
}());
