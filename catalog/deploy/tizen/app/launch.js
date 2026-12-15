/* The widget's local document owns navigation, settings and playback for its lifetime. */
(function () {
  "use strict";
  const $ = id => document.getElementById(id);
  const nav = $("navigation"), libraryRoot = $("library-root"), settings = $("settings");
  const form = $("connection"), sourceList = $("sources"), feedback = $("connection-status");
  // Settings: sections on the left, rows on the right (settings.js). Rows show label · value.
  const settingsUI = TVSettings.create({root: settings, onSection: id => {
    if (settings.hidden || !entry) return;
    if (id === "about") showAbout();
    if (id === "subtitles") showSubtitleRows();
    if (id === "providers" && !sourceList.hidden && !$("source-list").firstChild) showSources();
  }});
  const setRow = TVSettings.setRow;
  const routes = Array.from(nav.querySelectorAll("[data-route]"));
  let registry, provider, library, player, store, entry, candidate, editing, typing;
  let reminderWatcher, remoteControl, session, accountScreen, activity, ambient, ambientFeed = null;
  let preview;
  // The OpenIPTV mark covers the launch, a profile switch and a title opened from Smart Hub
  // (brand-loader.js). Focus normally ends a launch or switch. A settled
  // view can also take over when it has no control to focus.
  const brand = TVBrandLoader;
  function viewReady() { brand.hide("startup", "profile"); }
  let gatewayOnline = true;
  function connectivity(online) {
    gatewayOnline = online;
    if (!online && !libraryRoot.hidden) viewReady();
  }
  function opening(value) {
    if (value) brand.show("hub", "Opening title…"); else brand.hide("hub");
    $("shell").inert = value;
  }
  function hasTitleRequest() { return ["details","play"].includes(controls.command()?.type); }
  let route = "home", formType = "xtream", noticeTimer;
  // Where a live channel goes while the viewer browses another page or changes a setting.
  // "mini" keeps a small picture in a corner; "background" keeps the sound and a
  // "▶ Now playing" chip. Owner's choice; the Live directory and Guide always use their window.
  const EXCURSION_MODE = "mini";
  // A mini or background channel nobody returns to releases the provider connection after
  // this long, then offers Resume. Excursions in the journeys take well under a minute.
  const EXCURSION_RELEASE_MS = 5 * 60000;
  // The library page that Back from full-screen live returns to (library.returnPoint), and the
  // Guide the player's own Guide button opened (Back there goes back to full screen).
  let returnFrame = null, playerGuide = null;
  const resumeButton = $("resume-live");
  let checkpoints, coldStart = true, captured = false, refreshOnReturn = false, resumeOffer, stopNotice = "";

  function clearResume() {
    resumeOffer = null;
    // The "Stopped …" toast belongs to the offer: it would cover the player's controls.
    if (stopNotice && noticeText() === stopNotice) $("device-notice").hidden = true;
    stopNotice = "";
    if (document.activeElement === resumeButton) TVFocus.focus(TVFocus.focusable(lastContent) ? lastContent : TVFocus.exitLeft());
    resumeButton.hidden = true;
    resumeButton.onclick = null;
  }

  async function offerChannel(saved, feed, source) {
    const offer = resumeOffer = {};
    async function lookup(reader) {
      if (feed) return {item: await feed.liveChannel(saved.id)};
      const rows = await reader.list("live", saved.category);
      if (resumeOffer !== offer) return {};
      const channels = rows.filter(library.visibleToViewer);
      return {item: channels.find(item => item.id === saved.id), channels};
    }
    try {
      const {item: channel} = await lookup(provider);
      if (resumeOffer !== offer || !channel || !library.visibleToViewer(channel)) return;
      resumeButton.textContent = "Resume " + TVLibrary.presentation(channel).title;
      // Say how to reach it: the chip sits apart from the page, so Down from the
      // page's last row or the remote's Play key resumes.
      const hint = document.createElement("span");
      hint.className = "resume-hint";
      hint.setAttribute("aria-hidden", "true");
      hint.textContent = "▼ or Play";
      resumeButton.appendChild(hint);
      resumeButton.hidden = false;
      resumeButton.onclick = async () => {
        if (offer.attempt) return;
        const attempt = offer.attempt = {};
        try {
          // Resolve with the active account/playlist at Play time. A cached URL
          // or a previously available channel may no longer belong to this viewer.
          const {item, channels} = await lookup(source);
          if (resumeOffer !== offer || offer.attempt !== attempt || document.hidden) return;
          if (!item || !library.visibleToViewer(item)) { notice("This channel is no longer available."); clearResume(); return; }
          clearResume();
          markReturn();
          player.open(item, {channels});
        } catch (_) {
          if (resumeOffer === offer && offer.attempt === attempt) notice("Couldn’t resume this channel. Try again.");
        } finally { if (offer.attempt === attempt) offer.attempt = null; }
      };
    } catch (_) { /* The restored library remains usable without channel metadata. */ }
  }

  // One toast for the whole app (ui.js): the confirmation, an optional icon and muted hint line.
  function notice(message, options) {
    dropUndo();
    if (window.TVUI) { window.TVUI.toast(message, options); return; }
    const box = $("device-notice");
    box.textContent = options?.hint ? message + " · " + options.hint : message;
    box.hidden = false;
    clearTimeout(noticeTimer);
    noticeTimer = setTimeout(() => { box.hidden = true; }, 6000);
  }
  // The main line of the toast showing now, if any.
  function noticeText() {
    const box = $("device-notice");
    return box.hidden ? "" : (box.querySelector(".ui-toast-text") || box).textContent;
  }
  // A toast with one undo (Hide channel): OK takes the action back while it shows; any other
  // key dismisses the offer and does its usual job. The toast itself never takes focus.
  let undoRelease = null, undoTimer = 0;
  function dropUndo() {
    clearTimeout(undoTimer);
    if (undoRelease) { undoRelease(); undoRelease = null; }
  }
  function offerUndo(message, undo) {
    notice(message, {hint: "OK to undo"});
    // The press that did the action may still be repeating on an engine that doesn't flag it.
    const since = Date.now();
    undoTimer = setTimeout(dropUndo, 6000);
    undoRelease = TVNative.input.listen("reminder", (event, key) => {
      if (key !== "Enter" || noticeText() !== message) { dropUndo(); return; }
      event.preventDefault();
      event.stopImmediatePropagation();
      if (event.repeat || Date.now() - since < 700) return;
      dropUndo();
      $("device-notice").hidden = true;
      undo();
    });
  }

  function adapter(config) {
    return config.type === "playlist" ? window.TVPlaylist : window.TVProvider;
  }

  function normalize(config) {
    return Object.assign(adapter(config).normalizeConfig(config), {type: config.type === "playlist" ? "playlist" : "xtream"});
  }

  function selectRoute(name) {
    if (name !== "settings") settingsUI.close(false);
    cancelDigits();
    if (route !== name) clearResume();
    route = name;
    if (player && player.isPreview()) present(name);
    routes.forEach(button => {
      if (button.dataset.route === name) button.setAttribute("aria-current", "page");
      else button.removeAttribute("aria-current");
    });
  }

  // An open live window follows the viewer: the Live directory and Guide frame it, every other
  // page and Settings keep it as EXCURSION_MODE. Nothing reopens the decoder.
  function present(name) {
    const subpage = ["lib-type-detail", "lib-type-search", "lib-type-feed", "lib-type-sportEvent"].some(cls => libraryRoot.classList.contains(cls));
    const directory = (name === "live" || name === "guide") && !libraryRoot.hidden && !subpage;
    if (!player.present(directory ? "preview" : EXCURSION_MODE)) player.close();
  }
  const excursion = () => !!player?.isOpen() && ["mini", "background"].includes(player.mode?.());
  const nowPlaying = () => $("player-root").querySelector(".tvp-expand");

  // Return to playback: the corner window, its chip, CH± or Play brings the same decoder back
  // full screen. Settings closes under it; Back then shows the page the viewer was on.
  function returnToPlayback() {
    if (!player?.isOpen() || !player.isPreview() || !player.expand(true)) return false;
    returnedToPlayback();
    return true;
  }
  // Any launch from a visible page returns there (library.play, digits, Resume, reminders).
  function markReturn() {
    returnFrame = library && !libraryRoot.hidden ? library.returnPoint() : null;
  }
  function returnedToPlayback() {
    const fromSettings = !settings.hidden;
    if (fromSettings) {
      settingsUI.close(false);
      settings.hidden = true;
      libraryRoot.hidden = false;
    }
    markReturn();
    if (fromSettings && returnFrame) selectRoute(returnFrame.section);
  }

  // After an excursion timed out: the same channel again, with its lineup, on OK or Play.
  function offerAgain(item, channels) {
    if (!item || !library || !library.visibleToViewer(item)) return;
    const offer = resumeOffer = {};
    resumeButton.textContent = "Resume " + TVLibrary.presentation(item).title;
    const hint = document.createElement("span");
    hint.className = "resume-hint";
    hint.setAttribute("aria-hidden", "true");
    hint.textContent = "▼ or Play";
    resumeButton.appendChild(hint);
    resumeButton.hidden = false;
    resumeButton.onclick = () => {
      if (resumeOffer !== offer || !player) return;
      clearResume();
      markReturn();
      player.open(item, channels?.length ? {channels} : {});
    };
  }

  // A signed-in viewer's lineup for a bare launch: the channel's region and genre in the
  // directory, which already leaves out locked channels. Hidden channels stay out too.
  async function signedLineup(feed, item) {
    const linked = feed.identify(item);
    if (!linked) return [];
    const found = await feed.liveChannels({mediaIds:[linked.catalogId]});
    const channel = found.items.find(row => row.streams.some(copy => copy.id === item.id));
    if (!channel?.country) return [];
    const page = await feed.liveChannels({region:channel.country, genre:channel.genre || undefined, includeShopping:!!store.showShopping()});
    const visible = library.visibleToViewer;
    const list = page.items.map(row => row.id === channel.id ? item : row.streams.find(visible)).filter(Boolean);
    return list.some(row => row.id === item.id) ? list : [item, ...list];
  }

  function cancelCheck() {
    if (candidate) candidate.close();
    candidate = null;
    $("connect").disabled = false;
    $("connect").textContent = "Connect";
    if (form.classList.contains("is-testing")) $("cancel-form").hidden = false;
    form.classList.remove("is-testing");
    formStatus("");
  }
  // Leaving the form never drops what the viewer typed with the remote without asking
  // (critic C17): Back, or the form's Back/Cancel button, asks first when a field changed.
  function typedInForm() {
    if (form.hidden) return false;
    const saved = editing && editing.config || {};
    if ($("address").value.trim() !== (saved.url || saved.baseUrl || "")) return true;
    return formType !== "playlist" && ($("username").value.trim() !== (saved.username || "") || !!$("password").value);
  }
  function leaveForm() {
    const leave = () => { if (entry) showSettings("providers"); else showWelcome(); };
    if (!typedInForm()) { leave(); return; }
    cancelCheck();
    settingsUI.ask({title: "Discard what you typed?", opener: document.activeElement,
      body: formType === "playlist" ? "The playlist link you entered will be cleared." :
        "The address, username and password you entered will be cleared.",
      cancelLabel: "Keep editing", confirmLabel: "Discard", onConfirm: leave});
  }
  // While a connection test runs, Connect keeps focus and reads "Cancel"; it, or Back, stops
  // the test and says so instead of leaving the viewer guessing (ui-audit-flow F5).
  let testStarted = 0;
  function stopTest() {
    cancelCheck();
    formStatus("Stopped testing. Change the details, or select Connect to try again.");
    TVFocus.focus($("connect"));
  }
  // The line under the form's buttons: "Testing the connection…" breathes the mark.
  function formStatus(text, waiting) {
    feedback.classList.remove("bl-wait", "set-error");
    feedback.textContent = text || "";
    if (waiting) brand.wait(feedback);
  }
  // A field's problem in words, under the field, and focus on it to fix.
  function fieldError(id, message) {
    const input = $(id), holder = input && input.closest(".set-field");
    if (!holder || !TVFocus.focusable(input)) {
      formStatus(message);
      feedback.classList.add("set-error");
      TVFocus.focus($("connect"));
      return;
    }
    let note = holder.querySelector(".set-error");
    if (!note) {
      note = document.createElement("p");
      note.className = "set-error";
      note.id = id + "-error";
      note.setAttribute("role", "alert");
      holder.appendChild(note);
    }
    note.textContent = message;
    input.setAttribute("aria-invalid", "true");
    const described = (input.getAttribute("aria-describedby") || "").split(" ").filter(Boolean);
    if (!described.includes(note.id)) input.setAttribute("aria-describedby", described.concat(note.id).join(" "));
    TVFocus.focus(input);
  }
  function clearFieldErrors(only) {
    for (const note of Array.from(form.querySelectorAll(".set-error"))) {
      const id = note.id.replace(/-error$/, ""), input = $(id);
      if (only && input !== only) continue;
      note.remove();
      if (!input) continue;
      input.removeAttribute("aria-invalid");
      const described = (input.getAttribute("aria-describedby") || "").split(" ").filter(token => token && token !== note.id);
      if (described.length) input.setAttribute("aria-describedby", described.join(" "));
      else input.removeAttribute("aria-describedby");
    }
  }
  function revealPassword(on) {
    $("password").type = on ? "text" : "password";
    $("reveal-password").setAttribute("aria-pressed", String(on));
    $("reveal-password").textContent = on ? "Hide" : "Show";
  }

  function showLibrary(name, saved) {
    if (!library) return;
    settingsUI.close(false);
    cancelCheck();
    $("account").hidden = true;
    settings.hidden = true;
    libraryRoot.hidden = false;
    // Live TV and the Guide open on the channel playing in a window, as Back from it does.
    library.open(name, (name === "live" || name === "guide") && player?.isPreview() ? player.current() : null, saved);
    if (!gatewayOnline || navigator.onLine === false) viewReady();
  }

  function useEntry(next, validated, feed) {
    const directTitle = !!next && hasTitleRequest();
    voice?.invalidate();
    reminderWatcher?.close(); reminderWatcher = null;
    if (remoteControl) remoteControl.close();
    remoteControl = null;
    cancelDigits();
    clearResume();
    checkpoints = null;
    captured = refreshOnReturn = false;
    cancelCheck();
    if (player) player.close();
    if (activity) activity.close();
    activity = null;
    if (library) library.destroy();
    if (provider) provider.close();
    library = player = provider = store = null;
    entry = next;
    ambientFeed = feed || null;
    if (!directTitle) preview?.bind(feed);
    matchAlertsOn = true;
    if (feed) {
      try { matchAlertsOn = localStorage.getItem("openiptv.tv.matchAlerts/" + feed.scope) !== "off"; } catch (_) {}
    }
    updateMatchAlerts();
    nav.hidden = !entry;
    nav.querySelector('[data-route="sports"]').hidden = !feed;
    const signedIn = session && session.status().signedIn;
    const profile = signedIn && session.status().profiles.find(p => p.id === session.status().profileId);
    const accountButton = nav.querySelector('[data-route="account"]');
    accountButton.querySelector(".nav-label").textContent = profile ? profile.name : "Sign in";
    if (profile) accountButton.setAttribute("aria-label", profile.name + " · Switch profile");
    else accountButton.removeAttribute("aria-label");
    if (signedIn) setRow($("account-action"), "Who’s watching", profile ? profile.name : "", "Switch profile, or add one for someone else.");
    else setRow($("account-action"), "Sign in with your phone", "", "Bring your profiles, favorites and progress from your OpenIPTV account.");
    $("sign-out").hidden = !signedIn;
    setRow($("sign-out"), "Sign out");
    // Signed in with more than one subscription: which one plays here, and a way to change it.
    const providers = signedIn ? session.status().providers || [] : [];
    const linked = entry && providers.find(p => entry.id === session.status().scope + "/" + p.id);
    $("account-provider").hidden = providers.length < 2;
    if (providers.length > 1) setRow($("account-provider"), "Provider", linked ? linked.name : "");
    const household = signedIn && session.status().account?.name;
    $("account-intro").textContent = signedIn ? "Signed in" + (household ? " as " + household : "") + ". Choose who’s watching, or sign this TV out." :
      "An OpenIPTV account brings your profiles, favorites and progress to every screen.";
    $("account").hidden = true;
    if (!entry) { opening(false); showSettings(); return; }
    const source = validated || adapter(entry.config).create(entry.config);
    provider = TVCatalogCache.wrap(source, entry.revision ? entry.id + "/" + entry.revision : entry.id);
    store = TVState.library(localStorage, entry.id, () => notice("Device storage is full. Changes will last for this session."),
      !!feed, feed ? null : TVLibrary.deviceWorkKey);
    if (feed) {
      activity = TVProfileActivity.create({session, storage:localStorage, scope:feed.scope, providerId:feed.providerId,
        identify:feed.identify, providerRevision:feed.providerRevision, isCurrent:feed.isCurrent,
        fetchFavorites:feed.favorites, onSyncError:notice, onContextChange:updateViewingContext});
      if (activity.viewing) feed.onContextCapability?.(activity.viewing.capability);
      store = activity.wrapStore(store);
    }
    const providerForRecent = provider;
    const resolveRecent = feed ? item => feed.liveChannel(item.id) : async item =>
      (await providerForRecent.list("live", item.categoryId)).find(row => row.id === item.id && TVLibrary.watchable(row));
    const owner = store;
    async function reminderChanged() {
      if (reminderWatcher) { reminderWatcher.check(); return; }
      if (!owner.reminders().length) return;
      const api = await TVStartup.guideGrid().catch(() => null);
      if (!api || owner !== store || reminderWatcher) return;
      const allowed = () => store === owner && (!feed || feed.isCurrent()) && $("account").hidden && !exitOpen() && !ambient?.isOpen() &&
        !document.querySelector('dialog[open],[role=alertdialog],.lib-sheet,.gg-sheet,.tvp-menu:not([hidden]),.tvp-strip:not([hidden]),.tvp-sync:not([hidden]),.tvp-paused:not([hidden]),.tvp-up-next:not([hidden])');
      reminderWatcher = api.watchReminders({store:owner, allowed, async tune(ref) {
        const item = await resolveRecent({kind:"live", id:ref.id, categoryId:ref.categoryId}).catch(() => null);
        if (!allowed() || document.hidden || ref.end <= Date.now()) return;
        if (!item || !library.visibleToViewer(item)) { notice("Channel unavailable"); return; }
        if (ambient?.isOpen()) ambient.hide();
        if (player.isOpen()) player.close();
        if (libraryRoot.hidden) showLibrary("live");
        markReturn();
        player.open(item);
      }});
    }
    function background() {
      if (provider !== providerForRecent) return;
      feed?.refreshProgress?.(() => !player?.isOpen()).catch(() => {});
      if (directTitle) { preview?.bind(feed); preview?.refresh(session.status()); }
      if (!validated && next.config.type === "xtream") checkProvider(true);
      reminderChanged();
    }
    if (!directTitle) background();
    library = TVLibrary.create({root: libraryRoot, provider, store, profileFeed:feed, activity, resolveRecent, reminderChanged, notice, offerUndo, enterNumber: openNumberPad, onRoute: selectRoute, onReady: viewReady,
      exitDown: () => TVFocus.exitDown(),
      playerOpen: () => !!player && player.isOpen() && !player.isPreview(),
      isPreview: () => player.isPreview(), playing: () => player?.current(), play(item, options) {
        cancelDigits();
        clearResume();
        if (player.isPreview() && item.kind === "live") {
          const point = library.returnPoint();
          const chosen = player.selectChannel(item, options);
          if (!player.isPreview()) returnFrame = point;
          library.markPlaying();
          return chosen;
        }
        markReturn();
        const opened = player.open(item, options);
        if (options?.preview) player.preview();
        return opened;
      }});
    player = TVStartup.player({root: $("player-root"), provider, store, activity, viewerScope: feed && feed.scope, audioScope: entry.id,
      coldProgress: feed?.coldProgress,
      subtitleAccount: feed && {session, activity, scope:feed.scope, providerId:feed.providerId},
      catalogId: item => feed?.identify(item)?.catalogId,
      observedSubtitles: feed && (async item => {
        const id = feed.identify(item)?.catalogId;
        if (!id) return [];
        // Episodes: the series' episode list carries what Android read from each copy.
        if (item.kind === "episode") {
          if (!item.seriesId) return [];
          // The probe's track list comes per episode (lists leave it out); an older catalog has no route.
          const [rows, probed] = await Promise.all([feed.episodes({kind:"series", id:item.seriesId, title:item.seriesTitle}),
            session.catalog("/v1/media/" + encodeURIComponent(id) + "/tracks", {providerId:feed.providerId, scope:feed.scope}).catch(() => null)]);
          const row = rows.get(String(item.id));
          const measured = probed?.media_id === id ? probed.stream_tracks : null;
          return {observed:row?.subtitleTracks || [], streamTracks:measured?.tracks || row?.streamTracks || null,
            speechTiming:measured?.speech_timing};
        }
        const row = await session.catalog("/v1/media/" + encodeURIComponent(id), {providerId:feed.providerId, scope:feed.scope});
        return row?.id === id ? row.video_metadata?.subtitle_tracks || [] : [];
      }),
      channelCopies: feed && (async item => (await feed.copiesForMedia(item))
        .filter(library.visibleToViewer)),
      matchFeed:feed, matchAlerts:() => matchAlertsOn,
      diagnostics: () => diagnosticsOn,
      guide: library.guide, cachedChannel: library.cachedChannel, visibleChannel:library.visibleToViewer,
      // Channel details keeps the channel in a window; the Details page may already be on top.
      onDetails(item) {
        library.showDetails(item);
        if (player.isPreview()) present(route);
        library.markPlaying();
      },
      resolveRecent,
      nowNext: feed && (async items => {
        const rows = await feed.nowNext(items);
        return new Map(items.map(item => [item.id, rows.get(feed.identify(item)?.catalogId)]));
      }),
      segments: feed && (async item => {
        const id = feed.identify(item)?.catalogId;
        if (item.kind !== "episode" || !id) return [];
        const result = await session.catalog("/v1/media/" + encodeURIComponent(id) + "/segments", {providerId:feed.providerId, scope:feed.scope});
        return result.items || [];
      }),
      onGuide(item, grid, lineup) {
        if (!grid) { library.open("live", item); return; }
        library.openGuide(item, lineup);
        playerGuide = library.returnPoint();
      },
      // Back from full screen: the page that started this presentation, focus on its control.
      onReturn(item) {
        if (!returnFrame || libraryRoot.hidden || !library.reveal(returnFrame, item)) return false;
        if (player.isPreview()) present(route); // A page kept under the player did not re-route.
        library.markPlaying();
        return true;
      },
      onExpand: returnedToPlayback,
      resolveLineup: feed ? item => signedLineup(feed, item) : item => library.lineupFor(item),
      excursionMs: EXCURSION_RELEASE_MS,
      onClose(wasPreview, detail) {
        returnFrame = playerGuide = null;
        library?.markPlaying();
        if (detail?.reason === "timeout") offerAgain(detail.item, detail.channels);
        // The viewer stopped a live channel (Back on its window, Stop, More › Stop and browse):
        // say so, and keep it one press away.
        if (detail?.reason === "stop" && detail.item?.kind === "live") {
          offerAgain(detail.item, detail.channels);
          if (!resumeButton.hidden) notice(stopNotice = "Stopped " + TVLibrary.presentation(detail.item).title, {hint: "CH ▲ to resume"});
        }
        // A closed corner window leaves focus on the page under it (or the sidebar if stale).
        if (wasPreview && document.activeElement === document.body) {
          TVFocus.focus(TVFocus.focusable(lastContent) ? lastContent : TVFocus.exitLeft());
        }
        // Navigation to Details or another shelf already owns focus and rendering.
        if (wasPreview && (route !== "live" && route !== "guide" || !libraryRoot.classList.contains("lib-has-preview"))) return;
        if (library && !libraryRoot.hidden && !document.hidden) library.refresh(wasPreview);
      }}, notice);
    checkpoints = TVState.resume(localStorage, entry.id);
    const saved = coldStart && checkpoints.take();
    coldStart = false;
    const explicit = controls.pending();
    const frame = !explicit && saved && saved.frame;
    opening(directTitle);
    if (!directTitle) showLibrary(frame && (feed || frame.type !== "sports") ? frame.type : "home", frame);
    let deferred = directTitle;
    if (window.TVRemoteCommands) {
      remoteControl = TVRemoteCommands.create({session, feed, storage:localStorage, libraryRoot, library, player, store, notice,
        resolveTile:cmd => preview?.resolve(cmd, feed),
        hubSettled() {
          if (brand.active("hub")) { opening(false); showLibrary("home"); viewReady(); }
          if (deferred) { deferred = false; TVStartup.afterPaint().then(background); }
        },
        canRoute:() => $("account").hidden, search: () => showLibrary("search"),
        reveal() {
          opening(false);
          settingsUI.close(false);
          clearResume();
          if (exitOpen()) closeExit();
          if (ambient && ambient.isOpen()) ambient.hide();
          $("account").hidden = settings.hidden = true;
          libraryRoot.hidden = false;
          viewReady();
        }});
    }
    controls.flush();
    if (!explicit && saved && saved.playing && saved.playing.resumeLive) offerChannel(saved.playing, feed, source);
  }

  let matchAlertsOn = true;
  const matchToggle = $("match-alerts");
  function updateMatchAlerts() {
    matchToggle.hidden = !ambientFeed;
    matchToggle.setAttribute("aria-pressed", String(matchAlertsOn));
    setRow(matchToggle, "Match alerts", matchAlertsOn ? "On" : "Off");
  }
  matchToggle.onclick = () => {
    if (!ambientFeed) return;
    matchAlertsOn = !matchAlertsOn;
    try { localStorage.setItem("openiptv.tv.matchAlerts/" + ambientFeed.scope, matchAlertsOn ? "on" : "off"); } catch (_) {}
    updateMatchAlerts();
  };

  // Subtitles: the same per-viewer preferences the player reads (subtitles.js, loaded on demand).
  const subtitleRow = id => $("subtitle-" + id);
  const subtitleLanguages = ["off", "ar", "en", "fr", "es", "de", "it", "pt", "tr", "fa", "ru", "ur", "hi", "id"];
  async function subtitlePrefs() {
    const api = await TVStartup.subtitles();
    return {api, prefs: api.preferences(localStorage, ambientFeed ? ambientFeed.scope : "device")};
  }
  async function showSubtitleRows() {
    let found;
    try { found = await subtitlePrefs(); } catch (_) { return; }
    const {api, prefs} = found, p = prefs.get();
    setRow(subtitleRow("language"), "Subtitle language", !p.enabled ? "Off" : p.language ? api.trackLabel(0, p.language) : "As the TV");
    setRow(subtitleRow("size"), "Subtitle size", p.style.size.toUpperCase());
    setRow(subtitleRow("background"), "Subtitle background", {box: "Box", solid: "Solid", outline: "Outline"}[p.style.background]);
    for (const [id, label, on] of [["online", "Find subtitles online", p.online], ["prepare", "Prepare the next episode", p.prepare]]) {
      const row = subtitleRow(id);
      row.hidden = !ambientFeed;
      row.setAttribute("aria-pressed", String(on));
      setRow(row, label, on ? "On" : "Off");
    }
  }
  let subtitleRequest = 0;
  function chooseSubtitle(id, title, selected, choices, pick) {
    const request = ++subtitleRequest, generation = TVFocus.generation(), opener = subtitleRow(id);
    subtitlePrefs().then(({api, prefs}) => {
      if (request !== subtitleRequest || document.hidden || generation !== TVFocus.generation() || !TVFocus.focusable(opener)) return;
      settingsUI.choose({title, opener, selected: selected(prefs.get()), choices: choices(api),
        pick: value => { pick(prefs, value); showSubtitleRows(); }});
    }).catch(() => {});
  }
  subtitleRow("language").onclick = () => chooseSubtitle("language", "Subtitle language",
    p => p.enabled ? p.language : "off",
    api => subtitleLanguages.map(value => ({value, label: value === "off" ? "Off" : api.trackLabel(0, value)})),
    (prefs, value) => { if (value === "off") prefs.setEnabled(false); else { prefs.setLanguage(value); prefs.setEnabled(true); } });
  subtitleRow("size").onclick = () => chooseSubtitle("size", "Subtitle size", p => p.style.size,
    api => api.SIZES.map(value => ({value, label: value.toUpperCase()})), (prefs, value) => prefs.setStyle({size: value}));
  subtitleRow("background").onclick = () => chooseSubtitle("background", "Subtitle background", p => p.style.background,
    api => api.BACKGROUNDS.map(value => ({value, label: {box: "Box", solid: "Solid", outline: "Outline"}[value]})),
    (prefs, value) => prefs.setStyle({background: value}));
  for (const [id, set] of [["online", "setOnline"], ["prepare", "setPrepare"]]) {
    subtitleRow(id).onclick = () => subtitlePrefs().then(({prefs}) => {
      prefs[set](!prefs.get()[id]);
      showSubtitleRows();
    }).catch(() => {});
  }

  let diagnosticsOn = false;
  try { diagnosticsOn = localStorage.getItem("openiptv.tv.playerDiagnostics") === "on"; } catch (_) {}
  const diagnosticsToggle = $("player-diagnostics");
  diagnosticsToggle.setAttribute("aria-pressed", String(diagnosticsOn));
  setRow(diagnosticsToggle, "Playback diagnostics", diagnosticsOn ? "On" : "Off");
  diagnosticsToggle.onclick = () => {
    diagnosticsOn = !diagnosticsOn;
    diagnosticsToggle.setAttribute("aria-pressed", String(diagnosticsOn));
    setRow(diagnosticsToggle, "Playback diagnostics", diagnosticsOn ? "On" : "Off");
    try { localStorage.setItem("openiptv.tv.playerDiagnostics", diagnosticsOn ? "on" : "off"); } catch (_) {}
  };

  const logging = $("player-logging"), logButton = $("player-log");
  function showLogSettings() {
    const enabled = TVPlayerLog.enabled();
    logging.setAttribute("aria-pressed", String(enabled));
    setRow(logging, "Player logging", enabled ? "On" : "Off",
      TVPlayerLog.saved() ? null : "Storage unavailable. Changes only apply until the app closes.");
    logButton.hidden = !enabled;
    setRow(logButton, "View player log");
  }
  logging.onclick = () => { TVPlayerLog.toggle(); showLogSettings(); };
  logButton.onclick = () => {
    const entries = TVPlayerLog.entries();
    if (!entries.length) entries.push("No player events yet.");
    settingsUI.choose({title:"Player log", choices:entries.map(label => ({label})), opener:logButton});
  };
  showLogSettings();

  // Settings › Home: arrange Home by time of day (daypart.js). Kept per viewer by the store.
  const homeArrange = $("home-arrange");
  const contextToggle = $("viewing-context");
  function updateViewingContext() {
    if (!contextToggle) return;
    const state = activity?.viewing?.state();
    const wasHidden = contextToggle.hidden;
    contextToggle.hidden = !state?.available;
    if (state?.ready) contextToggle.removeAttribute("aria-disabled");
    else contextToggle.setAttribute("aria-disabled", "true");
    contextToggle.setAttribute("aria-pressed", String(!!state?.enabled));
    setRow(contextToggle, "Share viewing activity", state?.clearing ? "Off · clear pending" : state?.enabled ? "On · turn off and clear" : "Off");
    if (wasHidden !== contextToggle.hidden) settingsUI.refresh();
  }
  if (contextToggle) contextToggle.onclick = () => {
    const state = activity?.viewing?.state();
    if (!state?.ready) return;
    activity.viewing.preference(!state.enabled);
  };
  function updateHomeArrange() {
    updateViewingContext();
    const on = !!store && store.arrangeHome?.() !== false;
    homeArrange.hidden = !store?.setArrangeHome;
    homeArrange.setAttribute("aria-pressed", String(on));
    setRow(homeArrange, "Arrange Home by time of day", on ? "On" : "Off");
  }
  homeArrange.onclick = () => {
    if (!store?.setArrangeHome) return;
    store.setArrangeHome(store.arrangeHome() === false);
    updateHomeArrange();
  };

  function setType(type) {
    formType = type;
    const playlist = type === "playlist";
    $("xtream-type").setAttribute("aria-pressed", String(!playlist));
    $("playlist-type").setAttribute("aria-pressed", String(playlist));
    $("address-label").textContent = playlist ? "Playlist link" : "Server address";
    $("address").placeholder = playlist ? "provider.example/playlist.m3u" : "provider.example:8080";
    $("address-help").textContent = playlist ? "The M3U or M3U8 link from your provider. It can include your login." :
      "Usually a name and a port, like provider.example:8080. A full Xtream link works too.";
    $("login-fields").hidden = playlist;
    clearFieldErrors();
  }

  function showForm(source) {
    cancelCheck();
    editing = source || null;
    form.reset();
    clearFieldErrors();
    revealPassword(false);
    form.hidden = false;
    sourceList.hidden = true;
    $("hidden-channels").hidden = true;
    // First run: Back (or this button) returns to the two ways in.
    $("cancel-form").hidden = false;
    $("cancel-form").textContent = entry ? "Cancel" : "Back";
    $("settings-title").textContent = editing ? "Edit connection" : "Add a provider";
    $("connection-intro").textContent = editing ? "Change what your provider gave you. Leave the password empty to keep the saved one." :
      "Enter the details your IPTV provider sent you. Your favorites and history stay on this TV.";
    const config = editing && editing.config || {};
    setType(config.type || "xtream");
    $("address").value = config.url || config.baseUrl || "";
    $("username").value = config.username || "";
    $("password").placeholder = editing ? "Leave empty to keep the saved password" : "";
    settingsUI.setup(entry ? false : "form", "providers");
    // Start on the provider type, not in a text field: on the TV a focused field can raise
    // the keyboard before the viewer has read the page. Down reaches the address.
    TVFocus.focus($(formType === "playlist" ? "playlist-type" : "xtream-type"));
  }

  // An empty TV: the two ways in (phone sign-in, or a provider typed with the remote).
  function showWelcome() {
    cancelCheck();
    editing = null;
    form.reset();
    clearFieldErrors();
    form.hidden = sourceList.hidden = true;
    $("settings-title").textContent = "Welcome to OpenIPTV";
    settingsUI.setup("welcome");
  }

  // `section` reopens a section (after Cancel in the provider form, for instance).
  function showSettings(section) {
    settingsUI.close(false);
    $("account").hidden = true;
    cancelCheck();
    selectRoute("settings");
    library?.leaveSection();
    libraryRoot.hidden = true;
    settings.hidden = false;
    viewReady();
    if (!entry) { showWelcome(); return; }
    diagnosticsToggle.hidden = !entry;
    updateHomeArrange();
    editing = null;
    form.reset();
    clearFieldErrors();
    form.hidden = true;
    $("settings-title").textContent = "Settings";
    const first = typeof section === "string" ? section : TVAccount.enabled ? "account" : "providers";
    sourceList.hidden = !!entry.account;
    const list = $("source-list");
    list.textContent = "";
    sourceInUse = null;
    showHidden(0);
    // Open directly on the requested section. Visiting the previous tab on the way
    // in used to trigger storage scans, provider validation and extra layout.
    settingsUI.setup(false, first);
    if (section === "providers" && !entry.account) {
      TVFocus.focus(list.querySelector('[aria-pressed="true"]') || list.firstElementChild || $("add-source"));
    } else settingsUI.focusSection();
  }

  function showSources() {
    const list = $("source-list");
    registry.all().forEach(row => {
      const b = document.createElement("button");
      const host = TVSettings.hostOf(row.config), inUse = entry.id === row.id;
      b.type = "button";
      b.className = "set-row set-source";
      b.setAttribute("aria-pressed", String(inUse));
      if (inUse) sourceInUse = {button: b, row};
      sourceRow(b, row);
      b.onclick = () => {
        if (entry && entry.id === row.id) { notice(host + " is the provider in use."); return; }
        try { registry.select(row.id); }
        catch (_) { notice("Couldn’t switch providers. Check the TV’s storage and try again."); return; }
        useEntry(row);
        notice("Switched to " + host);
      };
      list.appendChild(b);
    });
    const host = TVSettings.hostOf(entry.config);
    setRow($("add-source"), "Add provider");
    setRow($("edit-source"), "Edit connection", host);
    setRow($("forget-source"), "Forget provider", host);
  }

  // A provider card: host, then "Xtream · viewer"; the one in use adds how it is doing and
  // when it ends ("Connected · Active until 14 Mar 2027") beside a status dot (ui-audit F21).
  let sourceInUse = null;
  function sourceRow(button, row) {
    const c = row.config, kind = c.type === "playlist" ? "M3U playlist" : "Xtream · " + c.username;
    // Two logins on one server would read the same: name the login too (ui-settings L8).
    const shared = c.type !== "playlist" && registry.all().some(other => other.id !== row.id && TVSettings.hostOf(other.config) === TVSettings.hostOf(c));
    const host = TVSettings.hostOf(c) + (shared ? " · " + c.username : "");
    if (!entry || entry.id !== row.id) {
      setRow(button, host, "", kind + " · Select to switch to it");
      delete button.dataset.tone;
      return;
    }
    if (!health || health.id !== entry.id || (health.state !== "checking" && Date.now() - health.at >= 60000)) checkProvider();
    const reach = providerReach(), info = health && health.id === entry.id && health.state === "ok" && health.info;
    setRow(button, host, "In use", [kind, reach[0], info && info.expires ? TVSettings.expiry(info.expires) : ""].filter(Boolean).join(" · "));
    button.dataset.tone = reach[1] || "wait";
  }
  // Is the provider in use answering? Words and a tone ("ok", "warn", or none while checking).
  function providerReach() {
    const check = health && entry && health.id === entry.id ? health : null;
    const login = check && check.state === "fail" && (check.status === 401 || check.status === 403 || /login|inactive/i.test(check.message));
    return navigator.onLine === false ? ["Offline", "warn"] : !check || check.state === "checking" ? ["Checking…"] :
      check.state === "ok" ? ["Connected", "ok"] : [login ? "Login not accepted" : "Not responding", "warn"];
  }

  // Is the provider answering, and until when does the subscription run? Kept for a
  // minute so About doesn't log in again on every visit.
  let health = null;
  function checkProvider(force) {
    if (!provider || !entry) return Promise.resolve();
    if (!force && health && health.id === entry.id && (health.state === "checking" || Date.now() - health.at < 60000)) return health.promise;
    const mine = health = {id: entry.id, state: "checking", at: Date.now()};
    mine.promise = provider.validate().then(info => {
      if (health === mine) Object.assign(mine, {state: "ok", info: info || {}, at: Date.now()});
    }, error => {
      if (health === mine) Object.assign(mine, {state: "fail", status: error && error.status, message: error && error.message || "", at: Date.now()});
    }).then(() => {
      if (health === mine && !settings.hidden && settingsUI.current() === "about") showAbout();
      if (health === mine && !settings.hidden && sourceInUse && sourceInUse.button.isConnected) sourceRow(sourceInUse.button, sourceInUse.row);
    });
    return mine.promise;
  }

  // About: plain facts, no tokens, passwords or account addresses.
  let aboutRequest = 0;
  function showAbout() {
    const request = ++aboutRequest;
    if (!entry) return;
    const status = session && session.status();
    const signedIn = !!(status && status.signedIn);
    const linked = signedIn && entry.account && status.providers.find(p => entry.id === status.scope + "/" + p.id);
    const name = linked && linked.name || TVSettings.hostOf(entry.config) || "Provider";
    if (!health || health.id !== entry.id || (health.state !== "checking" && Date.now() - health.at >= 60000)) checkProvider();
    const check = health && health.id === entry.id ? health : null;
    const reach = providerReach();
    const rows = [["App version", TVSettings.version(window) || "Development build"], ["Provider", name + " · " + reach[0], reach[1]]];
    const info = check && check.state === "ok" && check.info;
    if (info && (info.expires || info.maxConnections)) {
      const ends = TVSettings.expiry(info.expires);
      const streams = info.maxConnections ? (info.maxConnections === 1 ? "1 stream at a time" : "up to " + info.maxConnections + " streams") : "";
      const soon = info.expires && info.expires - Date.now() < 14 * 86400000;
      rows.push(["Subscription", [ends, streams].filter(Boolean).join(" · "), soon ? "warn" : ""]);
    }
    const profile = signedIn && status.profiles.find(p => p.id === status.profileId);
    rows.push(["Account", !signedIn ? "Not signed in" : [status.account && status.account.name || "Signed in", profile && "watching as " + profile.name].filter(Boolean).join(" · ")]);
    if (signedIn) {
      const pending = activity && activity.pending ? activity.pending() : 0;
      rows.push(["Sync", !ambientFeed ? "This provider isn’t linked to your account" :
        pending ? pending + (pending === 1 ? " change" : " changes") + " waiting to sync" : "Up to date"]);
    }
    const refreshed = provider && provider.refreshedAt ? provider.refreshedAt() : 0;
    rows.push(["Catalog refreshed", refreshed ? TVSettings.when(refreshed) : "Not yet"]);
    const saved = TVSettings.size(TVSettings.localBytes(localStorage));
    rows.push(["Stored on this TV", saved && saved + " of settings"]);
    settingsUI.about(rows);
    // The browser's own estimate adds cached catalog data, when it can say.
    if (navigator.storage && navigator.storage.estimate) {
      navigator.storage.estimate().then(estimate => {
        if (request !== aboutRequest || settings.hidden || settingsUI.current() !== "about" || !(estimate && estimate.usage >= 0)) return;
        rows[rows.length - 1] = ["Stored on this TV", [saved && saved + " of settings", TVSettings.size(estimate.usage) + " of catalog"].filter(Boolean).join(" · ")];
        settingsUI.about(rows);
      }).catch(() => {});
    }
  }

  function showHidden(page, restoreFocus) {
    const items = store.hidden(), list = $("restore-list");
    const size = 24;
    page = Math.min(page, Math.max(0, Math.ceil(items.length / size) - 1));
    $("hidden-channels").hidden = !items.length;
    list.textContent = "";
    function button(label, action, hint) {
      const node = document.createElement("button");
      node.type = "button";
      node.className = "set-row";
      setRow(node, label, "", hint || "");
      node.onclick = action;
      list.appendChild(node);
    }
    items.slice(page * size, (page + 1) * size).forEach((item, index) => {
      button("Restore " + item.title, () => {
        store.hideChannel(item, false);
        notice(item.title + " is back in Live TV");
        showHidden(page, index);
      });
    });
    if (page > 0) button("Previous", () => showHidden(page - 1, true), "Earlier hidden channels");
    if ((page + 1) * size < items.length) button("Next", () => showHidden(page + 1, true), "More hidden channels");
    if (restoreFocus === undefined || restoreFocus === false) return;
    const targetIndex = typeof restoreFocus === "number" ? Math.min(restoreFocus, list.children.length - 1) : 0;
    if (list.children[targetIndex]) TVFocus.focus(list.children[targetIndex]);
    else { settingsUI.refresh(); settingsUI.focusSection(); }
  }

  function formConfig() {
    const address = TVSettings.address($("address").value);
    if (formType === "playlist") return normalize({type: "playlist", url: address});
    const input = {baseUrl: address, username: $("username").value.trim(), password: $("password").value};
    // A blank replacement can reuse a saved password only for its original account.
    if (!input.password && editing && editing.config.type === "xtream") {
      try { return normalize(input); } catch (_) {}
      const saved = editing.config;
      const probe = normalize(Object.assign({}, input, {password: "placeholder"}));
      if (probe.baseUrl === saved.baseUrl && probe.username === saved.username) input.password = saved.password;
    }
    return normalize(input);
  }

  form.addEventListener("submit", async event => {
    event.preventDefault();
    if (candidate) {
      // A quick second press of OK is not a cancel.
      if (Date.now() - testStarted > 600) stopTest();
      return;
    }
    clearFieldErrors();
    const filled = {address: !!$("address").value.trim(), username: !!$("username").value.trim(), password: !!$("password").value};
    let checking, host = "";
    const wasEditing = !!editing;
    try {
      if (!filled.address) throw new Error(formType === "playlist" ? "Enter an HTTP or HTTPS playlist address." : "Enter a provider address starting with http:// or https://.");
      const config = formConfig();
      host = TVSettings.hostOf(config);
      checking = adapter(config).create(config);
      candidate = checking;
      testStarted = Date.now();
      $("connect").textContent = "Cancel";
      form.classList.add("is-testing");
      $("cancel-form").hidden = true;
      formStatus("Testing the connection to " + host + "…", true);
      const info = await checking.validate();
      if (candidate !== checking) return;
      const previous = registry.all();
      let saved;
      try { saved = registry.save(config); }
      catch (_) { throw new Error("The device could not save this provider. Check available storage."); }
      const prior = previous.find(row => row.id === saved.id);
      if (prior && prior.config.password !== config.password) TVCatalogCache.forget(saved.id);
      candidate = null;
      useEntry(saved, checking);
      health = {id: saved.id, state: "ok", info: info || {}, at: Date.now()};
      health.promise = Promise.resolve();
      form.reset();
      notice((wasEditing ? "Saved. Connected to " : "Connected to ") + host);
    } catch (error) {
      if (checking && checking !== candidate) return;
      if (checking) checking.close();
      candidate = null;
      cancelCheck();
      const problem = TVSettings.connectionError(error, formType, host, filled);
      fieldError(problem.field, problem.message);
    }
  });
  // A changed form cannot save the result of an earlier, in-flight login.
  form.addEventListener("input", event => { cancelCheck(); clearFieldErrors(event.target); });
  $("xtream-type").onclick = () => { cancelCheck(); setType("xtream"); };
  $("playlist-type").onclick = () => { cancelCheck(); setType("playlist"); };
  $("reveal-password").onclick = () => revealPassword($("password").type === "password");
  $("account-action").onclick = () => accountScreen.open();
  $("sign-out").onclick = () => accountScreen.signOut($("sign-out"));
  $("account-provider").onclick = () => accountScreen.chooseProvider();
  $("welcome-phone").onclick = () => accountScreen.open();
  $("welcome-provider").onclick = () => showForm(null);
  $("add-source").onclick = () => showForm(null);
  $("edit-source").onclick = () => showForm(entry);
  $("cancel-form").onclick = () => leaveForm();
  $("forget-source").onclick = () => {
    const target = entry, host = TVSettings.hostOf(target.config);
    settingsUI.ask({title: "Forget " + host + "?", opener: $("forget-source"),
      body: "This TV stops using " + host + " and deletes its favorites, hidden channels and watch history here. You can add it again later.",
      cancelLabel: "Keep provider", confirmLabel: "Forget provider",
      onConfirm() {
        if (entry !== target) return;
        try { registry.remove(target.id); }
        catch (_) { notice("Couldn’t remove the provider. Try again."); return; }
        TVCatalogCache.forget(target.id);
        const next = registry.active();
        useEntry(next);
        if (next) showSettings("providers");
        notice("Removed " + host + " from this TV");
      }});
  };
  routes.forEach(b => {
    b.onclick = () => {
      if (b.dataset.route === "account") { accountScreen.open(); return; }
      if (!$("account").hidden) {
        if (!entry && session.status().signedIn) { accountScreen.back(); return; }
        accountScreen.cancel();
        $("account").hidden = true;
      }
      if (b.dataset.route === "settings") {
        if (!settings.hidden) {
          const target = (lastContent && settings.contains(lastContent) && TVFocus.focusable(lastContent)) ? lastContent :
            Array.from(settings.querySelectorAll(TVFocus.selector)).find(TVFocus.visible);
          if (target) { TVFocus.focus(target); return; }
        }
        showSettings();
        return;
      }
      if (!libraryRoot.hidden && b.dataset.route === route && library && !library.returnPoint(1)) {
        const anchor = library.contentAnchor();
        const target = TVFocus.focusable(anchor) ? anchor :
          (lastContent && libraryRoot.contains(lastContent) && TVFocus.focusable(lastContent) ? lastContent : null);
        if (target) { TVFocus.focus(target); return; }
      }
      showLibrary(b.dataset.route);
    };
  });

  const directions = {ArrowLeft: [-1, 0], ArrowRight: [1, 0], ArrowUp: [0, -1], ArrowDown: [0, 1]};

  // The focus engine resolves rails and grids by index and falls back to the
  // hosted remote's directional geometry everywhere else.
  function currentMain() {
    return [libraryRoot, settings, $("account")].find(node => !node.hidden);
  }
  let lastContent = null;
  // The grid handles moves within a row. Its right edge enters the video window.
  libraryRoot.tvNavigate = (direction, active) => {
    if (direction[0] > 0 && (active.tvDetails || active.closest?.(".dir-row")) && player && player.isPreview() && !excursion()) {
      return $("player-root").querySelector(".tvp-expand");
    }
  };
  $("player-root").tvNavigate = direction => {
    // Any arrow leaves the Now playing window for the page, like the Resume chip.
    if (excursion()) return TVFocus.focusable(lastContent) ? lastContent : TVFocus.exitLeft() || true;
    if (direction[0] < 0 && player && player.isPreview()) {
      return TVFocus.focusable(lastContent) ? lastContent : libraryRoot.querySelector(".lib-card");
    }
  };
  // The corner window moves to the other side when the focused control lands under it.
  let dodging = 0;
  function dodge() {
    dodging = 0;
    const corner = nowPlaying(), target = document.activeElement;
    if (!excursion() || !corner || !target || corner.contains(target)) return;
    const sheet = target.closest?.(".lib-sheet");
    if (!sheet && !currentMain()?.contains(target)) return;
    const a = corner.getBoundingClientRect(), b = (sheet || target).getBoundingClientRect();
    if (b.right > a.left && b.left < a.right && b.bottom > a.top && b.top < a.bottom) player.dodge();
  }
  document.addEventListener("focusin", event => {
    const main = currentMain();
    if (main && main.contains(event.target)) lastContent = event.target;
    // After the focus engine has scrolled the control into view.
    if (!dodging && excursion()) dodging = requestAnimationFrame(dodge);
  });
  // The rail walks its own buttons; Right returns to where the viewer left the page.
  nav.tvNavigate = (direction, active) => {
    if (direction[0] < 0) return true;
    if (direction[0] > 0) {
      const main = currentMain();
      if (!main) return true;
      const anchor = main === libraryRoot && library?.contentAnchor();
      if (TVFocus.focusable(anchor)) return anchor;
      if (lastContent && main.contains(lastContent) && TVFocus.focusable(lastContent)) return lastContent;
      return Array.from(main.querySelectorAll(TVFocus.selector)).find(TVFocus.visible) || true;
    }
    const buttons = routes.filter(button => !button.hidden);
    const index = buttons.indexOf(active);
    if (!resumeButton.hidden && index === 0 && direction[1] < 0) return resumeButton;
    // Up from the first menu entry reaches the Now playing window.
    if (index === 0 && direction[1] < 0 && excursion()) return nowPlaying();
    return buttons[index + direction[1]] || true;
  };
  resumeButton.tvNavigate = () => TVFocus.focusable(lastContent) ? lastContent : TVFocus.exitLeft();

  TVFocus.setScope(() => {
    const active = document.activeElement;
    return active === resumeButton || $("player-root").contains(active) ? document : $("shell");
  });
  TVFocus.exitLeft = () => nav.hidden ? null :
    routes.find(button => button.getAttribute("aria-current") === "page" && !button.hidden) || routes[0];
  TVFocus.exitDown = () => {
    if (TVFocus.dialog()) return null;
    if (!resumeButton.hidden && !player?.isOpen()) return resumeButton;
    return excursion() ? nowPlaying() : null;
  };

  // Held keys repeat faster than a TV can lay out a new row. Apply at most one
  // move per frame and switch transitions off while a key is held.
  let queued = null, frame = 0;
  function move(direction, repeat) {
    TVFocus.setFast(repeat);
    // A distinct press always moves at once; only auto-repeats wait for the next frame.
    if (frame && repeat) { queued = direction; return; }
    queued = null;
    // Down past the page's last row reaches the Resume chip or the Now playing window.
    if (!TVFocus.move(direction) && !repeat && direction[1] > 0 && !TVFocus.dialog()) {
      const below = TVFocus.exitDown();
      if (below) TVFocus.focus(below);
    }
    if (frame) return;
    frame = requestAnimationFrame(() => {
      frame = 0;
      if (queued) { const next = queued; queued = null; move(next, true); }
    });
  }
  document.addEventListener("keyup", event => {
    const direction = directions[TVNative.keyName(event)];
    if (direction && queued === direction) queued = null;
    TVFocus.setFast(false);
  }, true);

  // Hold OK on a movie or series card to save it to My Shows / My Movies (library tvHold).
  // As on Android TV, such a card acts on release, so a held key never opens Details first;
  // tvPress starts the Details read meanwhile. TVNative.okPress decides press or hold.
  const okPress = TVNative.okPress({hold: node => node.tvHold(), press: node => node.click(), begin: node => node.tvPress?.()});
  document.addEventListener("keyup", event => {
    if (TVNative.keyName(event) === "Enter" && okPress.up()) event.preventDefault();
  }, true);
  document.addEventListener("visibilitychange", () => { if (document.hidden) okPress.cancel(); });

  // Exiting takes a confirmation: one stray Back used to close the app from any shelf.
  const exitSheet = $("exit-sheet");
  exitSheet.tvNavigate = (direction, active) => {
    if (direction[1] !== 0) return true;
    const choices = [$("exit-stay"), $("exit-leave")];
    return choices[choices.indexOf(active) + direction[0]] || true;
  };
  let releaseExit, exitOpener;
  function exitOpen() { return !exitSheet.hidden; }
  function askExit() {
    if (!(window.tizen && tizen.application)) return false;
    exitOpener = document.activeElement;
    exitSheet.hidden = false;
    releaseExit = TVFocus.ownDialog(exitSheet, closeExit);
    $("exit-stay").focus();
    return true;
  }
  function closeExit() {
    exitSheet.hidden = true;
    releaseExit?.();
    const home = routes.find(button => button.getAttribute("aria-current") === "page") || routes[0];
    const target = TVFocus.focusable(exitOpener) ? exitOpener : home;
    exitOpener = null;
    if (TVFocus.focusable(target)) target.focus();
  }
  $("exit-stay").onclick = closeExit;
  $("exit-leave").onclick = () => tizen.application.getCurrentApplication().exit();

  // The Back ladder: page → category → first card on Home → menu → exit sheet.
  function back() {
    if (exitOpen()) { closeExit(); return true; }
    if (!$("account").hidden) return accountScreen.back();
    if (!settings.hidden) {
      const formVisible = !form.closest("[hidden]");
      if (formVisible && candidate) { stopTest(); return true; }
      if (formVisible) { leaveForm(); return true; }
      if (settingsUI.back()) return true;                        // a choice sheet, or rows → section
      if (entry && !nav.contains(document.activeElement)) {      // the section list → the menu
        const here = TVFocus.exitLeft();
        if (here && TVFocus.focusable(here)) { TVFocus.focus(here); return true; }
      }
      if (entry) {
        settings.hidden = true;
        libraryRoot.hidden = false;
        library.resumeSection();
        return true;
      }
      cancelCheck();
    } else if (library && library.backStep()) return true;
    else if (library && route !== "home") { showLibrary("home"); return true; }
    else if (library && !nav.contains(document.activeElement)) {
      const home = routes.find(button => button.dataset.route === "home");
      if (home && TVFocus.focusable(home)) { home.focus(); return true; }
    }
    return askExit();
  }

  document.addEventListener("focusin", e => { if (e.target !== typing) typing = null; });
  document.addEventListener("focusout", e => { if (e.target === typing) typing = null; });
  // Capture before the lazy player's hide listeners release the decoder. Both
  // browser events may fire for the same exit, in either order.
  function capturePlace() {
    preview?.closePage();
    accessibility.suspend();
    voice?.invalidate();
    cancelDigits();
    if (resumeOffer) resumeOffer.attempt = null;
    if (captured || !checkpoints || !library || libraryRoot.hidden) return;
    captured = true;
    refreshOnReturn = player.isOpen();
    checkpoints.save(library.snapshot(), player.snapshot());
  }
  function returned() {
    captured = false;
    if (session?.status().signedIn) preview?.refresh(session.status());
    if (!player?.isOpen()) ambientFeed?.refreshProgress?.(() => !player?.isOpen()).catch(() => {});
    const twelveHour = TVFormat.hour12();
    TVFormat.reset();
    accessibility.resume();
    queueMicrotask(controls.flush);
    if ((refreshOnReturn || twelveHour !== TVFormat.hour12()) && library && !libraryRoot.hidden && !player.isOpen()) library.refresh();
    refreshOnReturn = false;
  }
  document.addEventListener("visibilitychange", () => { if (document.hidden) capturePlace(); else returned(); }, true);
  window.addEventListener("pagehide", capturePlace, true);
  window.addEventListener("pageshow", event => { if (event.persisted) returned(); });
  document.addEventListener("click", e => { if (e.target.matches("input")) typing = e.target; }, true);
  document.addEventListener("input", e => { if (e.target.matches('input:not([type="range"]), textarea')) typing = e.target; });
  let browseDigits = "", digitTimer, digitRevision = 0;
  const digitBox = $("browse-channel-entry");
  const browsePad = $("browse-number-pad");
  let padKey, releasePad;
  function openNumberPad() {
    cancelDigits();
    const opener = document.activeElement;
    browsePad.hidden = false;
    const title = document.createElement("h2");
    title.textContent = "Enter channel number";
    browsePad.appendChild(title);
    function dismiss() {
      cancelDigits();
      if (opener && opener.isConnected && TVFocus.focusable(opener)) TVFocus.focus(opener);
      else TVFocus.focus(TVFocus.exitLeft());
    }
    releasePad = TVFocus.ownDialog(browsePad, dismiss);
    padKey = TVNative.numberPad(browsePad, 12, "Tune", value => {
      dismiss();
      browseDigits = value;
      finishDigits(true);
    }, dismiss);
  }
  function cancelDigits() {
    if (padKey) {
      padKey = null;
      releasePad?.();
      releasePad = null;
      browsePad.textContent = "";
      browsePad.hidden = true;
    }
    clearTimeout(digitTimer);
    browseDigits = "";
    digitRevision++;
    digitBox.hidden = true;
  }
  function digitTarget() {
    const personal = store.numberedChannels().find(row => row.number === Number(browseDigits))?.item;
    for (const grid of libraryRoot.querySelectorAll(".lib-vgrid")) {
      const card = grid.tvFindChannel?.(browseDigits, personal);
      if (card) return {card, personal};
    }
    return {personal};
  }
  async function finishDigits(activate) {
    const revision = digitRevision, digits = browseDigits;
    clearTimeout(digitTimer);
    const {card, personal} = digitTarget();
    if (card) {
      cancelDigits();
      TVFocus.focus(card);
      if (activate) card.click();
      return;
    }
    const visible = Array.from(libraryRoot.querySelectorAll(".lib-card")).find(node => TVNative.matchesChannelNumber(node.tvItem, digits));
    if (!personal && visible?.tvPlay) { cancelDigits(); visible.tvPlay(); return; }
    const item = personal || await library.cachedChannel(digits);
    if (digitRevision !== revision) return;
    cancelDigits();
    if (item && library.visibleToViewer(item)) {
      clearResume();
      markReturn();
      if (player.isPreview()) player.selectChannel(item, {});
      else player.open(item);
    } else {
      digitBox.textContent = "No channel " + digits;
      digitBox.hidden = false;
      digitTimer = setTimeout(cancelDigits, 2000);
    }
  }
  function enterBrowseDigit(digit) {
    digitRevision++;
    clearTimeout(digitTimer);
    browseDigits = (browseDigits + digit).slice(-12);
    digitBox.textContent = browseDigits;
    digitBox.hidden = false;
    const {card} = digitTarget();
    if (card) TVFocus.focus(card);
    digitTimer = setTimeout(() => finishDigits(false), 1500);
  }
  function browsePlay(execute) {
    const primary = libraryRoot.querySelector(".lib-actions [data-lib-key=play]");
    const active = document.activeElement;
    if (primary || active?.tvPlay) {
      if (execute) { cancelDigits(); if (primary) primary.click(); else active.tvPlay(); }
      return true;
    }
    if (player?.isOpen() || resumeButton.hidden) return false;
    if (execute) resumeButton.click();
    return true;
  }

  TVNative.input.listen("dialog", (event, key) => {
    const active = document.activeElement;
    let owner = TVFocus.dialog();
    // A Settings or account question never outlives its page: if a full-screen player took
    // over without a page change (a Smart Hub tile, Play on TV), it is dropped, not answered.
    if (owner && owner.panel.matches(".set-confirm") && player && !$("player-root").hidden && !player.isPreview()) {
      settingsUI.close(false);
      owner = TVFocus.dialog();
    }
    if (owner) {
      okPress.cancel();
      event.preventDefault();
      event.stopImmediatePropagation();
      if (padKey && owner.panel === browsePad) { padKey(key, event); return; }
      if (owner.panel.tvKey?.(key, event)) return;
      if (key === "Back" || key === "Backspace") { if (!event.repeat) owner.back(); }
      else if (directions[key]) move(directions[key], event.repeat);
      else if (key === "Enter" && !event.repeat && owner.panel.contains(active) && active.matches("button:enabled")) active.click();
      else if (key === "Tab") {
        const nodes = Array.from(owner.panel.querySelectorAll(TVFocus.selector)).filter(TVFocus.visible);
        const next = (nodes.indexOf(active) + (event.shiftKey ? -1 : 1) + nodes.length) % nodes.length;
        TVFocus.focus(nodes[next]);
      }
      return;
    }
  });

  function dispatchKey(event, key) {
    if (event.isComposing || event.altKey || event.ctrlKey || event.metaKey) return;
    const active = document.activeElement;
    if (padKey) {
      event.preventDefault();
      padKey(key, event);
      return;
    }
    const editingText = active && (active.matches('textarea, input:not([type="range"])') || active.isContentEditable);
    const inPlayer = player && player.isOpen();
    const inGuide = inPlayer && player.isPreview();
    const browsing = (!inPlayer || inGuide) && library && !libraryRoot.hidden && !editingText && !exitOpen();
    if (browsing && library.guideKey(key,event)) { event.preventDefault(); return; }
    // Back on the window itself (directory or corner) or Stop ends the channel, with a toast.
    // Checked ahead of playerGuide so Back on the focused Guide preview window stops consistently.
    if (inGuide && (key === "MediaStop" || (key === "Back" || key === "Backspace") && active === nowPlaying())) {
      event.preventDefault();
      if (!event.repeat) player.close("stop");
      return;
    }
    if (inGuide && libraryRoot.classList.contains("lib-type-guideGrid") && key === "Back" && !nav.contains(active)) {
      event.preventDefault();
      if (event.repeat) return;
      // The player's own Guide goes back to full screen, then Back shows the page below it.
      // A Guide opened from a page goes back to that page with the window.
      // The menu's Guide is a page of its own: Back leaves it for Home, the channel in the corner.
      if (!playerGuide || library.returnPoint() !== playerGuide) { if (!library.back()) back(); return; }
      playerGuide = null;
      if (player.expand(true)) returnFrame = library.returnPoint(1) || returnFrame;
      return;
    }
    const corner = inGuide && excursion();
    // From any page or Settings, CH± and Play bring a corner channel back full screen. Play
    // still plays a focused title first, as on a page without a channel.
    if (corner && !exitOpen() && (key === "ChannelUp" || key === "ChannelDown" ||
        ["MediaPlay","MediaPlayPause"].includes(key) && !editingText && !(browsing && browsePlay(false)))) {
      event.preventDefault();
      if (!event.repeat) returnToPlayback();
      return;
    }
    if ((!inPlayer || inGuide) && !exitOpen() && (key === "ColorF2Yellow" || key === "Info") && active?.tvDetails) {
      event.preventDefault();
      if (!event.repeat) { cancelDigits(); active.tvDetails(); }
      return;
    }
    if (browsing && ["MediaPlay","MediaPlayPause"].includes(key) && browsePlay(!event.repeat)) {
      event.preventDefault();
      return;
    }
    const shortcut = Object.prototype.hasOwnProperty.call(TVNative.routes, key) && TVNative.routes[key];
    if (browsing && /^[0-9]$/.test(key)) {
      event.preventDefault();
      if (!event.repeat) enterBrowseDigit(key);
      return;
    }
    if (browsing && browseDigits && (key === "Enter" || key === "Back")) {
      event.preventDefault();
      if (!event.repeat) { if (key === "Enter") finishDigits(true); else cancelDigits(); }
      return;
    }
    if (browseDigits || !digitBox.hidden) cancelDigits();
    if (browsing && (key === "Guide" || key === "ChannelList")) {
      event.preventDefault();
      if (!event.repeat) { if (key === "Guide") library.openGuide(); else showLibrary("live"); }
      return;
    }
    // A stopped or timed-out channel waits on the Resume chip: CH▲▼ bring it back too.
    if (browsing && !inPlayer && !resumeButton.hidden && (key === "ChannelUp" || key === "ChannelDown")) {
      event.preventDefault();
      if (!event.repeat) resumeButton.click();
      return;
    }
    if (shortcut && library && !(editingText && (typing || active.isContentEditable)) &&
        (!inPlayer || inGuide || (shortcut === "live" && player.current()?.kind === "live"))) {
      event.preventDefault();
      if (!event.repeat) {
        // Full screen live TV or the directory window opens the Live directory without dropping VOD or paused live.
        if (inPlayer && !inGuide) { player.preview(); return; }
        if (inPlayer && shortcut === "live" && !corner && player.preview()) return;
        nav.querySelector('[data-route="' + shortcut + '"]').click();
      }
      return;
    }
    if (inPlayer && !inGuide) {
      if (player.handleKey(event, key)) event.preventDefault();
      return;
    }
    if (active && active.matches("input")) {
      if (key === "Done" || key === "Cancel" || (typing && key === "Back")) {
        typing = null;
        const generation = TVFocus.generation();
        active.blur();
        requestAnimationFrame(() => {
          if (TVFocus.generation() === generation && active.isConnected && !active.closest("[hidden]")) TVFocus.focus(active);
        });
        if (key === "Back") event.preventDefault();
        return;
      }
      if (typing) {
        // Desktop users can submit with Enter or leave a field with Tab.
        if (!window.tizen && (key === "ArrowDown" || key === "ArrowUp")) typing = null;
        else return;
      }
      if (key === "Enter" || (key && key.length === 1)) {
        if (window.tizen && key === "Enter") event.preventDefault();
        typing = active;
        return;
      }
    }
    if (directions[key]) { okPress.cancel(); event.preventDefault(); move(directions[key], event.repeat); }
    else if (key === "Back") { okPress.cancel(); if (back()) event.preventDefault(); }
    else if (key === "Enter" && (okPress.pending() || active && active.matches("button:enabled"))) {
      event.preventDefault();
      const holdable = browsing && active && typeof active.tvHold === "function" && active.matches("button:enabled");
      if (okPress.down(holdable ? active : null, event.repeat) || event.repeat) return;
      if (active && active.matches("button:enabled")) active.click();
    }
  }
  TVNative.input.listen("page", dispatchKey);

  function start() {
    TVNative.watchNetwork(window, notice, connectivity);
    if (!TVAccount.enabled) {
      $("welcome-phone").hidden = true;
      $("welcome").classList.add("provider-only");
      $("welcome").querySelector(".set-welcome-lede").textContent = "Add an IPTV service you have permission to use.";
      $("account-action").hidden = true;
      nav.querySelector('[data-route="account"]').hidden = true;
    }
    try {
      registry = TVState.sources(localStorage);
    } catch (_) {
      opening(false);
      brand.hide();
      settings.hidden = false;
      $("settings-title").textContent = "Device storage unavailable";
      form.hidden = true;
      notice("Allow local storage, then reopen OpenIPTV.");
      return;
    }
    const credentials = TVAccountStorage.create(localStorage);
    if (window.tizen?.application?.launchAppControl && window.tizen.ApplicationControl) {
      preview = TVSmartHub.create(localStorage, data => TVSmartHub.send(tizen, data));
    }
    session = TVAccount.create({storage:credentials, onChange(state) {
      preview?.viewer(state);
      if (!hasTitleRequest()) preview?.refresh(state);
      if (remoteControl && ambientFeed && (!state.signedIn || state.scope !== ambientFeed.scope)) {
        remoteControl.close();
        remoteControl = null;
      }
      if (!state.signedIn && accountScreen) accountScreen.signedOut();
    }});
    accountScreen = TVAccountScreen.create({
      root:$("account-screen"), session, sources:() => registry.all(),
      hasViewerTile:state => preview?.owns(controls.command(), state),
      show(openingTile) {
        opening(!!openingTile);
        voice?.invalidate();
        remoteControl?.cancelRequest();
        if (player) player.close();
        cancelCheck();
        settings.hidden = true;
        library?.leaveSection();
        libraryRoot.hidden = true;
        $("account").hidden = false;
        if (!openingTile) viewReady();
        selectRoute("account");
        reminderWatcher?.check();
      },
      use:(next, feed) => useEntry(next, null, feed),
      resume() {
        if (!entry || !library) return false;
        $("account").hidden = true;
        settings.hidden = true;
        libraryRoot.hidden = false;
        library.resumeSection();
        return true;
      },
      guest:() => useEntry(registry.active()),
      // Sign out asks through Settings' sheet slot, which every page change dismisses (review R2).
      notice, confirm: options => settingsUI.ask(options)
    });
    // After idle minutes on the menus, show the viewer's picks with a clock; OK opens one.
    ambient = window.TVAmbient && TVAmbient.create({root: document.body, storage: localStorage,
      busy: () => !!(player && player.isOpen()) || !$("account").hidden || exitOpen() || !!TVFocus.dialog() || !!padKey ||
        !!document.querySelector('dialog[open],[role=alertdialog],.lib-sheet,.gg-sheet,.gg-reminder') || (libraryRoot.hidden && settings.hidden),
      async items() {
        // A device library has no picks feed: it shows the backdrops Home already has (V78).
        if (!ambientFeed) return library?.ambientItems?.() || [];
        const sections = await ambientFeed.home();
        return sections.flatMap(section => section.items);
      },
      open(item) {
        if (!library) return;
        if (libraryRoot.hidden) { settings.hidden = true; libraryRoot.hidden = false; }
        library.showDetails(item);
      }});
    const ambientChoice = $("ambient-choice");
    if (ambient && ambientChoice) {
      setRow(ambientChoice, "Ambient screen", ambient.label());
      // ambient.js offers Off, 2, 5, 10 and 15 minutes; picking one cycles to it.
      ambientChoice.onclick = () => settingsUI.choose({title: "Ambient screen", opener: ambientChoice,
        selected: ambient.minutes(), choices: [0, 2, 5, 10, 15].map(value => ({value, label: TVAmbient.label(value)})),
        pick(value) {
          for (let i = 0; i < 5 && ambient.minutes() !== value; i++) ambient.cycle();
          setRow(ambientChoice, "Ambient screen", ambient.label());
        }});
    } else if (ambientChoice) ambientChoice.hidden = true;
    if (!TVAccount.enabled) { useEntry(registry.active()); return; }
    credentials.open().then(() => accountScreen.restore()).catch(() => {
      useEntry(registry.active());
      notice("Your saved sign-in couldn’t be opened. Sign in again to reconnect your profile.");
    });
  }
  if (window.tizen) {
    try { TVNative.registerKeys(tizen.tvinputdevice); } catch (_) {}
  }
  let voice;
  const controls = TVRemoteCommands.appControls(window, () => $("account").hidden && remoteControl,
    () => accountScreen?.openViewerTile());
  opening(hasTitleRequest());
  const accessibility = TVPlatform.accessibility(window, () => player?.settingsChanged());
  function voiceState() {
    if (document.hidden || !entry || !$("account").hidden || ambientFeed && !ambientFeed.isCurrent() ||
        ambient?.isOpen() || exitOpen() || padKey ||
        document.querySelector('dialog[open],[role=alertdialog],.lib-sheet,.tvp-menu:not([hidden]),.tvp-strip:not([hidden])')) return "None";
    if (player?.isOpen() && !player.isPreview()) return "Player";
    if (!settings.hidden) return "Setting";
    if (!library || libraryRoot.hidden) return "None";
    return libraryRoot.classList.contains("lib-type-home") ? "Home" : libraryRoot.classList.contains("lib-type-search") ? "Search" : "List";
  }
  function bindPlatform() {
    accessibility.suspend();
    if (!document.hidden) accessibility.resume();
    if (!voice && window.webapis?.voiceinteraction) voice = TVPlatform.voice(webapis.voiceinteraction, {
      state:voiceState, items:key => library?.visibleItems(key) || [],
      playback(command) {
        const state = voiceState();
        if (state === "Player") return player.mediaCommand(command);
        return command === "play" && ["Home","List","Search"].includes(state) && browsePlay(true);
      }
    });
  }
  const hadNetwork = !!window.webapis?.network;
  start();
  bindPlatform();
  if (window.tizen && (!window.webapis?.tvinfo || !window.webapis?.voiceinteraction || !window.webapis?.network)) {
    TVStartup.webapis().then(() => {
      bindPlatform();
      if (!hadNetwork) TVNative.watchNetwork(window, notice, connectivity);
    }).catch(() => {});
  }
}());
