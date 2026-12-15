/* The packaged library never navigates away from the widget document. */
(function () {
  "use strict";

  const kinds = ["live", "movie", "series"];
  const names = {home: "Home", live: "Live TV", movie: "Movies", series: "Series", episode: "Episode",
    search: "Search", favorites: "Favorites", continue: "Continue watching", sports: "Sports"};
  const railSize = 36;
  const resultRailSize = 30;
  // Search's on-screen keypad (opus-search-2): seven keys a row. Arabic adds ة ى ء to
  // the 28 letters; hamza seats fold to their letter in search (TVSearch.normalize).
  const keypads = {
    latin: Array.from("abcdefghijklmnopqrstuvwxyz'-"),
    arabic: Array.from("ابتثجحخدذرزسشصضطظعغفقكلمنهويةىء"),
    digits: Array.from("1234567890&.:-")
  };
  const keypadModes = [["latin", "abc", "Letters"], ["digits", "123", "Numbers"], ["arabic", "عربي", "Arabic letters"]];
  // The first Arabic shaping pass can block a TV keypress for several frames,
  // even on the Latin keyboard. Resolve the mode label once, while Home is idle.
  let keypadReady = false;
  function prepareKeypad() {
    if (keypadReady || !window.requestIdleCallback) return;
    keypadReady = true;
    window.requestIdleCallback(() => {
      if (document.hidden) return;
      const canvas = document.createElement("canvas");
      canvas.width = canvas.height = 1;
      const ctx = canvas.getContext("2d");
      if (!ctx) return;
      ctx.font = '600 20px "Geeza Pro", "Noto Sans Arabic", "SamsungOne Arabic", Arial, sans-serif';
      ctx.measureText(keypadModes[2][1]);
    });
  }
  const hintKinds = {live: "Channel", movie: "Movie", series: "Series"};
  let lastKeypad = "latin";
  const gridBuffer = 2;

  // The Android LiveChannels rules cover divider rows and inactive event slots.
  function watchable(item) {
    return item.kind !== "live" || !/^\s*(?:#{2,}|[=*★~]{3,})|\bno\s+event\b|^\s*end(?:ed)?\s*\|/i.test(item.title);
  }

  // Raw provider lists and older catalogs do not carry the directory's shopping flag.
  const shoppingName = /\b(?:qvc[1-3]?|hsn2?|home[ -]shopping|shop[ -]?(?:hq|lc|channel)|tvsn|ideal world|gemporia|jewellery maker|jewelry television|jtv|hse[ -]?(?:24|extra|trend)|create and craft|t[ée]l[ée][ -]?(?:shopping|achat|tienda)|shopping (?:tv|channel))\b/i;

  // Display-only tags from Android's MediaPresentation. Keep the original label
  // and provider ID for search, storage and playback, including separate editions.
  const titleTags = new Set(("AR EN DE FR ES IT PT NL TR RU PL EL GR HE FA IR HI UR ZH JA KO QC BG RO HU CS SK SV DA NO FI ID TH VI MS " +
    "8K 4K UHD FHD HD SD 3840P 2160P 1080P 720P NETFLIX NF AMAZON AMZN PRIME D+ DISNEY+ DSNP HBO HMAX MAX APPLETV+ ATVP A+ OSN SHAHID VIP AMZ " +
    "SUBS SUB SUBBED HARDSUB HARDSUBS CC SDH S WEB WEBDL WEB-DL BLURAY BD REMUX TOP SC D DUB DUBBED DOC HEVC H265 H264 RAW " +
    "SOC KU 3D ANM HDR DV P+ PCOK SKY OSN+").split(" "));
  const countryCodes = new Set(("AD AE AF AG AI AL AM AO AQ AR AS AT AU AW AX AZ BA BB BD BE BF BG BH BI BJ BL BM BN BO BQ BR BS BT BV BW BY BZ " +
    "CA CC CD CF CG CH CI CK CL CM CN CO CR CU CV CW CX CY CZ DE DJ DK DM DO DZ EC EE EG EH ER ES ET FI FJ FK FM FO FR " +
    "GA GB GD GE GF GG GH GI GL GM GN GP GQ GR GS GT GU GW GY HK HM HN HR HT HU ID IE IL IM IN IO IQ IR IS IT JE JM JO JP " +
    "KE KG KH KI KM KN KP KR KW KY KZ LA LB LC LI LK LR LS LT LU LV LY MA MC MD ME MF MG MH MK ML MM MN MO MP MQ MR MS MT MU MV MW MX MY MZ " +
    "NA NC NE NF NG NI NL NO NP NR NU NZ OM PA PE PF PG PH PK PL PM PN PR PS PT PW PY QA RE RO RS RU RW " +
    "SA SB SC SD SE SG SH SI SJ SK SL SM SN SO SR SS ST SV SX SY SZ TC TD TF TG TH TJ TK TL TM TN TO TR TT TV TW TZ " +
    "UA UG UM US UY UZ VA VC VE VG VI VN VU WF WS YE YT ZA ZM ZW UK UAE QC").split(" "));

  // Codes worth showing to a viewer: real languages and regions. Provider prefixes also
  // carry service, marketing and quality labels ("TOP", "VIP", "NF", "4K-TOP"); those
  // stay in `labels` for quality detection but never reach a card or meta line. Two-letter
  // codes that providers use as labels are not treated as places: NF (Netflix, not Norfolk
  // Island), SD (quality, not Sudan), BD (Blu-ray), CC (captions), SC, TV, DO, HD.
  const languageCodes = new Set(("AR EN DE FR ES IT PT NL TR RU PL EL GR HE FA HI UR ZH JA KO BG RO HU CS SK SV DA NO FI " +
    "ID TH VI MS KU QC").split(" "));
  const labelLookalikes = new Set("NF SD BD CC SC TV DO HD".split(" "));
  function displayCode(tag) {
    return !labelLookalikes.has(tag) && (languageCodes.has(tag) || countryCodes.has(tag));
  }

  const providerHead = /^(?:\[([A-Z0-9+/_|-]{1,16})\]|([A-Z0-9+/_|-]{1,16}))\s+(?:[-–—]+\s*)(.+)$/;
  const splitTags = /[-_/|]/;
  // These delimiters belong to a provider edition, including release filenames.
  // Leave catalog work titles verbatim and preserve the original label for search.
  const editionTail = /(?:\s+[-–—|]\s*|\s*[[(]\s*|\s+)(?:(?:english|hindi|urdu|turkish|persian|arabic|tagalog)\s+)?(?:dubbed|دوبله(?: فارسی)?|مدبلج(?:ة)?|مترجم(?:ة)?|מדובב|डब|vostfr|ger sub)\s*[)\]]?$|\s*[[(](?:complete|cam|hq|[a-z]{2,3} (?:audio|dub|subs?|gesproken))[)\]]$/i;
  function vodLabel(raw, keepTranslation) {
    let title = String(raw || "").normalize("NFKC").replace(/[\u061c\u200e\u200f]/g, "").replace(/^[\s\p{Mn}\p{Cf}]+/u, "").trimEnd().replace(/\s+/g, " ");
    let year = "", country = "";
    const labels = [];
    // A missing space or an extra dash is common after a provider section.
    title = title.replace(/^([A-Z0-9+]+) +-([A-Z0-9+]+)- +/, "$1-$2 - ")
      .replace(/^([A-Z]{2})- ([A-Z]{2}) - /, "$1-$2 - ");
    title = title.replace(/^([48]K-[A-Z]{2}|[A-Z]{2}-[48]K)\s*[-.]\s+/, "$1 - ")
      .replace(/^([A-Z]{2})-\s+/, (all, code) => countryCodes.has(code) || languageCodes.has(code) ? code + " - " : all);
    let head = providerHead.exec(title);
    if (!head) {
      const marked = /^(?:\[([A-Z0-9+/_|-]{1,16})\]|([A-Z0-9+/_-]{1,16}))[:|]\s+(.+)$/.exec(title);
      if (marked && (marked[1] || marked[2]).split(splitTags).every(t => titleTags.has(t) || countryCodes.has(t))) head = marked;
    }
    if (head) {
      const prefix = head[1] || head[2], tokens = prefix.split(splitTags);
      if (tokens.length <= 4 && /[A-Z]/.test(prefix) && (tokens.some(t => titleTags.has(t) || countryCodes.has(t)) ||
          /^[A-Z0-9+]{2,}(?:-[A-Z0-9+]+){0,3}$/.test(prefix))) {
        labels.push(...tokens);
        title = head[3].replace(/^[\s\p{Mn}\p{Cf}]+/u, "");
        head = providerHead.exec(title);
        if (head) {
          const second = (head[1] || head[2]).split(splitTags);
          if (second.some(t => labels.includes(t)) && second.every(t => titleTags.has(t) || countryCodes.has(t))) {
            labels.push(...second);
            title = head[3];
          }
        }
        title = title.replace(/^\d{1,4}[.)]\s+(?=\S)/, "");
      }
    }
    if (!keepTranslation) {
      title = title.replace(/^(.+)\.((?:19|20)\d{2})\.(?:720|1080|2160)p\..+$/i,
        (_, name, release) => name.replace(/\./g, " ") + " (" + release + ")");
      const tag = editionTail.exec(title);
      if (tag && tag.index > 0) title = title.slice(0, tag.index).trimEnd();
      const split = /^([\p{Script=Latin}\p{M}\p{N}\p{P}\p{Zs}\p{S}]+?[[(](?:18|19|20|21)\d{2}[)\]])(.*)$/u.exec(title);
      if (split) {
        const tail = split[2].replace(/^\s*\(\s*[A-Z]{2}\s*\)|\(\s*[A-Z]{2}\s*\)\s*$/g,"");
        if (/\p{Script=Arabic}/u.test(tail) || /\p{L}/u.test(tail) && !/\p{Script=Latin}/u.test(tail)) title = split[1];
      }
    }
    // Undecorated films may legitimately end in an ordinary word like Raw.
    if (labels.length || /[\[(](?:[48]k|[uf]?hd|sd|hdr|dv|\d{3,4}p)[\])]$/i.test(title)) {
      title = window.TVFormat.technicalSuffix(title, labels, true);
    }
    const trimYearCountry = () => {
      for (let i = 0; i < 2; i++) {
        const tail = /^(.*\S)\s*[\[(](\d{4}|[A-Z]{2,3})[\])]$/.exec(title);
        if (!tail) break;
        if (!year && +tail[2] >= 1800 && +tail[2] <= 2200) year = tail[2];
        else if (!country && countryCodes.has(tail[2])) country = tail[2];
        else break;
        title = tail[1].trimEnd();
      }
    };
    trimYearCountry();
    if (!keepTranslation) {
      const tag = editionTail.exec(title);
      if (tag && tag.index > 0) {
        title = title.slice(0, tag.index).trimEnd();
        trimYearCountry();
      }
    }
    // A local-first title needs an explicit divider. A trailing Latin word
    // alone can be part of its name, and two Latin names are ambiguous.
    if (!keepTranslation && /[^\u0000-\u024f]/.test(title)) {
      const localFirst = /^([^\p{Script=Latin}]+?)(?:\s*[|–—-]\s*|\s*[[(]((?:19|20)\d{2})[)\]]\s+)([\p{Script=Latin}\p{M}\p{N}\p{P}\p{Zs}\p{S}]+)$/u.exec(title);
      if (localFirst && /\p{L}/u.test(localFirst[1]) && /\p{Script=Latin}/u.test(localFirst[3]) &&
          !/^(?:HD|FHD|UHD|4K|8K|SD|HDR|DUB(?:BED)?|SUB(?:S|BED)?|HARDSUBS?|HEVC|REMUX|S\d{1,3}\s*[-.]?\s*E\d{1,4}|\d{1,2}x\d{1,4})$/i.test(localFirst[3])) {
        title = localFirst[3].trim();
        year = year || localFirst[2] || "";
        trimYearCountry();
      }
      const translation = /^([\p{Script=Latin}\p{N}\p{P}\p{Zs}\p{S}]+)(?:\s*[|–—-]\s*|\s+)([^\p{Script=Latin}]+)$/u.exec(title);
      if (translation && /\p{Script=Latin}/u.test(translation[1]) && /\p{L}/u.test(translation[2])) {
        title = translation[1].replace(/[\s\-|–—:/·,]+$/, "");
        trimYearCountry();
      }
    }
    if (!keepTranslation && labels.length) {
      title = window.TVFormat.technicalSuffix(title, labels, true);
      title = title.replace(/^[|–—-]\s+|\s+[|–—-]$/g, "").trim();
    }
    if (country) labels.push(country);
    const unique = Array.from(new Set(labels));
    return {title: title || raw, year, edition: unique.filter(displayCode).join(" · "), labels: unique};
  }

  function liveLabel(raw) {
    let title = window.TVFormat.nameText(String(raw || "").replace(/(\p{L})⚽(?=\p{L})/gu, "$1O"));
    const head = /^([A-Z0-9][A-Z0-9+&._-]{0,15})\s*([:|])\s*(.+)$/.exec(title);
    const tokens = [];
    if (head && (head[2] === ":" || titleTags.has(head[1]) || countryCodes.has(head[1]))) {
      tokens.push(...head[1].split(splitTags));
      title = head[3];
    } else {
      const dash = providerHead.exec(title);
      if (dash && (dash[1] || dash[2]).split(splitTags).every(tag => titleTags.has(tag) || countryCodes.has(tag))) {
        tokens.push(...(dash[1] || dash[2]).split(splitTags));
        title = dash[3];
      }
    }
    let qualifier = "";
    const event = /\s+\((?:(live)[- ]+)?event( only)?\)$/i.exec(title);
    if (event && event.index) {
      qualifier = event[2] ? " (Event only)" : event[1] ? " (Live event)" : " (Event)";
      title = title.slice(0, event.index);
    }
    if (title.includes("@")) title = title.replace(/\s+\((fhd|hd|uhd|4k)@(\d{2,3}fps)\)/i, (pair, quality, fps, at) => {
      if (!at) return pair;
      tokens.push(quality.toUpperCase(), fps.toUpperCase());
      return "";
    });
    if (title.endsWith(" NM")) {
      const base = title.slice(0, -3);
      if (window.TVFormat.technicalSuffix(base) !== base) title = base;
    }
    title = window.TVFormat.technicalSuffix(title, tokens);
    const quality = tokens.includes("8K") ? "8K" : tokens.some(t => /^(4K|UHD|(?:2160|3840)P(?:50|60)?|3840X2160)$/.test(t)) ? "4K" :
      tokens.some(t => /^(FHD|1080[PI](?:50|60)?|1920X1080)$/.test(t)) ? "FHD" :
      tokens.some(t => /^(HD|720P(?:50|60)?|1280X720)$/.test(t)) ? "HD" : tokens.includes("SD") ? "SD" : "";
    const edition = Array.from(new Set(tokens.filter(displayCode).concat(quality || []).filter(Boolean))).join(" ");
    return {title: (window.TVFormat.nameCase(title) || raw) + qualifier, year: "", edition};
  }

  function episodeName(episode, seriesTitle) {
    const raw = String(episode.catalogTitle || episode.title || "");
    let title = raw.trim().replace(/\s+[-–—]\s+Last$/i, "");
    const code = /\b(?:S\s*\d{1,3}\s*[-.]?\s*E\s*\d{1,4}|\d{1,2}x\d{1,4})\b/i.exec(title);
    if (code) {
      const trim = s => s.replace(/^[\s\-–—:|·.]+|[\s\-–—:|·.]+$/g, "");
      const after = trim(title.slice(code.index + code[0].length));
      if (after) return after;
      title = trim(title.slice(0, code.index));
    }
    title = vodLabel(title).title;
    const series = vodLabel(seriesTitle || "").title;
    if (series && title.toLowerCase() === series.toLowerCase()) title = "";
    else if (!code && series && title.slice(0, series.length).toLowerCase() === series.toLowerCase() &&
        /^(?: [-–—|] |: )/.test(title.slice(series.length))) title = title.slice(series.length).replace(/^(?: [-–—|] |: )/, "");
    return title || (episode.number ? "Episode " + episode.number : raw);
  }

  // A focused Home card reuses its title for the stage and its metadata.
  // Keep a few visible rails of string parses, independent of item/viewer state.
  const cardLabels = new Map();
  function basePresentation(item, raw) {
    const name = raw || item.displayTitle || item.title || "";
    const source = (!raw && item.providerTitle) || name;
    if (item.kind === "live") {
      const value = liveLabel(source);
      if (!raw && item.displayTitle && item.displayTitle !== source) value.title = liveLabel(item.displayTitle).title;
      return value;
    }
    let value = cardLabels.get(source);
    if (!value) {
      value = vodLabel(source);
      if (cardLabels.size >= 256) cardLabels.clear();
      cardLabels.set(source, value);
    }
    let title = raw && item.kind === "episode" && raw === item.seriesTitle ? item.seriesDisplayTitle : !raw && item.displayTitle;
    if (!title) {
      title = value.title;
      // Some detail endpoints return the original-language name in another
      // script or in transliteration. Only an explicitly English edition can
      // improve a local-only listing without a catalog work title.
      if (source !== name && !/\p{Script=Latin}/u.test(title)) {
        const detail = vodLabel(name);
        if (detail.labels.includes("EN") && /\p{Script=Latin}/u.test(detail.title)) title = detail.title;
      }
    }
    return {title, year: item.year || value.year, edition: value.edition, labels: value.labels.slice()};
  }

  // Device-only search result identity. A missing year cannot distinguish remakes.
  function deviceWorkKey(item) {
    if (!item || (item.kind !== "movie" && item.kind !== "series")) return "";
    const display = basePresentation(item);
    const title = display.title.normalize("NFKC").trim().replace(/\s+/g," ").toLowerCase();
    if (!title || !/^(?:18|19|20|21)\d{2}$/.test(display.year)) return "";
    return JSON.stringify([item.kind, title, String(display.year)]);
  }

  function episodeSeriesName(listing, seasons) {
    // A repeated episode name alone (Pilot, Finale…) is not a series identity.
    // Require the same Latin name attached to at least two distinct, matching S/E codes.
    if (/\p{Script=Latin}/u.test(basePresentation(listing).title)) return "";
    let name = "";
    const numbers = new Set();
    for (const season of seasons) for (const ep of season.episodes) {
      const match = /^(.+?)\s*[-–—:|· ]\s*S(\d{1,3})\s*[-.]?\s*E(\d{1,4})(?:$|\s*[-–—:|·]\s*.+$)/i.exec(String(ep.title || "").trim());
      if (!match || +match[2] !== ep.season || +match[3] !== ep.number) return "";
      const title = vodLabel(match[1]).title;
      if (!/\p{Script=Latin}/u.test(title) || /[^\p{Script=Latin}\p{M}\p{N}\p{P}\p{Zs}\p{S}]/u.test(title) ||
          /^(?:(?:episode|season|chapter|part)(?:\s*\d+)?|pilot|finale|special|untitled|unknown)$/i.test(title) ||
          (name && title.toLowerCase() !== name.toLowerCase())) return "";
      name ||= title;
      numbers.add(ep.season + "/" + ep.number);
    }
    return numbers.size >= 2 ? name : "";
  }

  // Cached provider info can predate a newer catalog title on the selected
  // card. Apply the current work name and keep the listing for local fallback.
  function withProviderDetails(listing, details) {
    const item = {...listing, ...details};
    if (listing.displayTitle && !(details.episodeSeriesTitle && !/\p{Script=Latin}/u.test(listing.displayTitle))) item.displayTitle = listing.displayTitle;
    const raw = listing.providerTitle || listing.title;
    if (raw && raw !== item.title) item.providerTitle = raw;
    if (listing.directUrl) item.directUrl = listing.directUrl;
    return item;
  }

  function el(tag, className, text) {
    const node = document.createElement(tag);
    if (className) node.className = className;
    if (text !== undefined) node.textContent = text;
    return node;
  }

  function button(text, key, click, className) {
    const node = el("button", className || "lib-button", text);
    node.type = "button";
    node.dataset.libKey = key;
    node.addEventListener("click", click);
    return node;
  }

  // Details action icons: the shared set (TVUI.icon: star, check) plus a few Details needs,
  // drawn the same way (24-unit outline in currentColor, .ui-icon), so the white focus fill
  // turns them ink with the label. A filled icon marks an action that is on.
  const iconPaths = {
    star: "M12 3.5l2.6 5.4 5.9.8-4.3 4.1 1 5.8-5.2-2.8-5.2 2.8 1-5.8-4.3-4.1 5.9-.8z",
    check: "M5 12.5l4.5 4.5L19 7.5",
    restart: "M4.6 12a7.4 7.4 0 1 0 2.2-5.3M4.6 4.2v4.6h4.6",
    layers: "M12 4.2 3.5 8.6 12 13l8.5-4.4zM3.5 13 12 17.4l8.5-4.4",
    heart: "M12 19.5s-7-4.3-7-9.6A3.9 3.9 0 0 1 12 7.6a3.9 3.9 0 0 1 7 2.3c0 5.3-7 9.6-7 9.6z",
    more: "M6 12h.01M12 12h.01M18 12h.01",
    hide: "M3.5 3.5l17 17M10.3 6.2A9 9 0 0 1 12 6c5 0 8.5 6 8.5 6a14 14 0 0 1-2.4 3.1M6.7 7.7C4.6 9.2 3.5 12 3.5 12S7 18 12 18a8 8 0 0 0 3.6-.9"
  };
  function icon(name, filled) {
    const className = "ui-icon" + (filled ? " is-filled" : "");
    if (window.TVUI && (name === "star" || name === "check")) return window.TVUI.icon(name, className);
    const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
    svg.setAttribute("viewBox", "0 0 24 24");
    svg.setAttribute("width", "24");
    svg.setAttribute("height", "24");
    svg.setAttribute("class", className);
    svg.setAttribute("aria-hidden", "true");
    const path = document.createElementNS("http://www.w3.org/2000/svg", "path");
    path.setAttribute("d", iconPaths[name]);
    svg.appendChild(path);
    return svg;
  }
  // A Details action: icon + short visible label; `name` is what a screen reader (and a
  // test) hears when the short label alone would be ambiguous ("Favorite" → "Add to Favorites").
  function actionButton(label, key, click, iconName, {name, pressed, filled} = {}) {
    const node = button("", key, click, "lib-button lib-action");
    if (iconName) node.appendChild(icon(iconName, filled));
    node.appendChild(el("span", "lib-action-label", label));
    if (name) node.setAttribute("aria-label", name);
    if (pressed !== undefined) node.setAttribute("aria-pressed", String(!!pressed));
    return node;
  }

  // Credits name people. Providers sometimes put production companies in the director
  // field ("6th & Idaho, DC Films, Warner Bros. Pictures"): keep each name that format.js's
  // directorCredit accepts and that reads as a person (no "&" or digits).
  function people(text, max = 3) {
    return String(text || "").split(/\s*[,;/|]\s*/).map(name => name.trim())
      .filter(name => name && !/[&@\d]/.test(name) && window.TVFormat.directorCredit(name) && name.split(/\s+/).length <= 5)
      .slice(0, max).join(", ");
  }

  const dateLabel = new Intl.DateTimeFormat(undefined, {day: "numeric", month: "short", year: "numeric"});
  // Clock times share format.js (the TV's 12/24-hour setting, English digits) with the
  // player, guide, mosaic and ambient screen; this fallback only serves tests without it.
  const fallbackClock = new Intl.DateTimeFormat("en", {hour: "numeric", minute: "2-digit"});
  function clockText(value) {
    return window.TVFormat ? window.TVFormat.time(value) : fallbackClock.format(value);
  }
  const TVFocusSelector = 'button:enabled,input:enabled:not([type="hidden"]),[tabindex="0"]';

  function focusNode(node) {
    if (!node) return;
    if (window.TVFocus) window.TVFocus.focus(node);
    else node.focus();
  }

  // A clipping parent with a track that slides by transform (see focus.js `slide`).
  function slider(axis, clipClass, trackClass) {
    const clip = el("div", clipClass), track = el("div", trackClass);
    track.dataset.scroll = axis;
    track.dataset.scrollMode = "transform";
    clip.appendChild(track);
    return {clip, track};
  }

  function jump(track, offset) {
    if (window.TVFocus) window.TVFocus.place(track, offset, true);
  }

  // A renderer may receive several independent batches. Only its original claim (or
  // an explicit sidebar re-entry) can move focus when the saved control becomes ready.
  function frameFocus(root) {
    let moves = 0;
    const moved = () => { moves++; };
    const version = window.TVFocus?.generation || (() => moves);
    if (!window.TVFocus) document.addEventListener("focusin", moved, true);
    function begin(frame, current, pending = true) {
      const active = document.activeElement;
      return {frame, current, pending, focusGeneration: version(), origin: root.contains(active) ? null : active};
    }
    function capture(frame, node = document.activeElement) {
      if (!frame || !root.contains(node) || !node.dataset.libKey) return;
      frame.focus = node.dataset.libKey;
      frame.workFocus = node.dataset.workKey;
      const index = node.closest("[data-index]")?.dataset.index;
      frame.focusIndex = index === undefined ? undefined : Number(index);
      frame.scrollTop = root.scrollTop;
      frame.scrolls = {};
      for (const track of root.querySelectorAll("[data-scroll-key]")) {
        frame.scrolls[track.dataset.scrollKey] = track.dataset.scrollMode === "transform" ?
          {offset: track.tvOffset || 0} : [track.scrollLeft, track.scrollTop];
      }
    }
    function find(key, workKey) {
      if (!key) return null;
      const exact = root.querySelector('[data-lib-key="' + CSS.escape(key) + '"]');
      if (exact || !/\/(movie|series):/.test(key)) return exact;
      return root.querySelector('[data-work-key="' + CSS.escape(workKey || key) + '"]');
    }
    function owns(view) {
      return view.current() && view.pending && view.focusGeneration === version();
    }
    function waitAt(view, node) {
      if (!owns(view)) return;
      focusNode(node);
      if (document.activeElement === node) view.focusGeneration = version();
    }
    function restore(view, fallback, finished) {
      if (!owns(view)) return;
      const frame = view.frame;
      const exact = find(frame.focus, frame.workFocus);
      const target = exact || ((!frame.focus || finished) && fallback);
      if (!target) return;
      view.pending = false;
      if (exact) {
        if (frame.scrollTop) root.scrollTop = frame.scrollTop;
        if (frame.scrolls) for (const track of root.querySelectorAll("[data-scroll-key]")) {
          const saved = frame.scrolls[track.dataset.scrollKey];
          if (saved?.offset !== undefined) {
            if (saved.offset === (track.tvOffset || 0)) continue;
            const horizontal = track.dataset.scroll === "x";
            const max = horizontal ? track.scrollWidth - track.parentElement.clientWidth :
              track.scrollHeight - track.parentElement.clientHeight;
            jump(track, Math.max(0, Math.min(max, saved.offset)));
          } else if (saved) { track.scrollLeft = saved[0]; track.scrollTop = saved[1]; }
        }
      }
      if (exact && Number.isFinite(frame.scrollTop) && frame.type === "detail") {
        // Focusing materializes a content-visibility episode row. Restore its
        // native scroll after that layout, without adding a second reveal margin.
        target.focus({preventScroll: true});
        target.getBoundingClientRect();
        root.scrollTop = frame.scrollTop;
        const box = target.getBoundingClientRect(), pane = root.getBoundingClientRect();
        if (box.bottom <= pane.top || box.top >= pane.bottom) focusNode(target);
      } else if (window.TVFocus) focusNode(target);
      else {
        target.focus({preventScroll: !!exact});
        const bounds = target.getBoundingClientRect(), region = root.getBoundingClientRect();
        if (bounds.bottom > region.bottom || bounds.top < region.top) target.scrollIntoView({block: "nearest"});
      }
    }
    return {begin, capture, restore, waitAt, find, owns, version,
      close: () => document.removeEventListener("focusin", moved, true)};
  }

  function identity(item) {
    return item.kind + ":" + item.id;
  }

  function episodeLabel(item) {
    const codes = [];
    if (item.season !== undefined && item.season !== null) codes.push("S" + item.season);
    if (item.number !== undefined && item.number !== null) codes.push("E" + item.number);
    return codes.join(" ");
  }

  // Running times and metadata lines come from format.js, shared with the player.
  const minutes = seconds => window.TVFormat.duration(seconds);

  function progressLabel(progress, item) {
    if (progress?.completed) return "Watched";
    if (!(progress?.position > 0)) return item?.continuationType === "NEXT" ? "Up next" : "";
    if (progress.duration > progress.position) return minutes(progress.duration - progress.position) + " left";
    return "In progress";
  }

  // Decoding is the TV's most expensive image cost. Ask TMDB for the size each
  // surface shows instead of the provider's original or 600px artwork.
  function sized(url, width) {
    const match = /^(https?:\/\/image\.tmdb\.org\/t\/p\/)[^/]+(\/.+)$/i.exec(url || "");
    if (!match) return url;
    const size = width <= 200 ? "w185" : width <= 360 ? "w342" : width <= 800 ? "w780" : "w1280";
    return match[1] + size + match[2];
  }

  // The TV decodes and rasterizes artwork in software. Shelves load only the cards
  // near the view (`wake`), instead of native lazy loading, whose per-image
  // intersection checks ran every frame while shelves slid (~0.5 s per 6 s on the QN85D).
  function picture(url, width, className, deferred, managePoster) {
    const img = el("img", className);
    img.alt = "";
    img.decoding = "async";
    img.referrerPolicy = "no-referrer";
    img.addEventListener("load", () => {
      img.classList.add("is-loaded");
      // Transparent logos would otherwise show the monogram fallback through them.
      if (img.parentElement) img.parentElement.classList.add("has-art");
      window.TVUI?.markLogo(img);   // a light logo drops its plate (D7)
    }, {once: true});
    img.addEventListener("error", () => { if (img.hasAttribute("src")) img.remove(); });
    const src = sized(url, width);
    if (managePoster && /^(?:blob:|https?:\/\/image\.tmdb\.org\/t\/p\/w(?:185|342)\/)/i.test(src)) img.dataset.poster = src;
    else if (deferred) img.dataset.src = src;
    else img.src = src;
    return img;
  }

  function wake(images) {
    for (const img of images) {
      if (img.dataset.src) {
        img.src = img.dataset.src;
        delete img.dataset.src;
      }
    }
  }

  function art(item, title, width, deferred, managePoster) {
    const cover = el("div", "lib-art lib-art-" + item.kind);
    const words = title.trim().split(/\s+/).slice(0, 2);
    const monogram = el("span", "lib-monogram", words.map(word => Array.from(word)[0]).join(""));
    monogram.setAttribute("aria-hidden", "true");
    cover.appendChild(monogram);
    if (item.image && /^(?:https?:\/\/|blob:)/i.test(item.image)) {
      cover.appendChild(picture(item.image, width || 342, "", deferred, managePoster));
    }
    return cover;
  }

  // Each provider owns its cache. Share in-flight reads on Back and evict old
  // categories/details so an extended TV session has bounded retained lists.
  function cached(cache, key, load, limit, ttl) {
    const entry = cache.get(key);
    if (entry && Date.now() < entry.until) {
      cache.delete(key);
      cache.set(key, entry);
      return entry.value;
    }
    const next = {until: Infinity};
    next.value = Promise.resolve().then(load).then(value => {
      next.until = Date.now() + ttl;
      return value;
    }).catch(err => {
      if (cache.get(key) === next) cache.delete(key);
      throw err;
    });
    cache.set(key, next);
    if (cache.size > limit) cache.delete(cache.keys().next().value);
    return next.value;
  }

  // A shared catalog read can outlive its view. Settle the view's wait on
  // navigation and clear the deadline as soon as either side finishes.
  function readWithDeadline(read, ms, fallback) {
    let timer, finish;
    const timeout = new Promise(resolve => {
      finish = () => { clearTimeout(timer); resolve(fallback); };
      timer = setTimeout(resolve, ms, fallback);
    });
    return {promise: Promise.race([read, timeout]).finally(() => clearTimeout(timer)), finish};
  }

  function create(context) {
    const root = context.root;
    const provider = context.provider;
    const store = context.store;
    function presentation(item, raw) {
      const value = basePresentation(item, raw);
      if (item.kind !== "series" && !(item.kind === "episode" && raw === item.seriesTitle)) return value;
      const id = item.kind === "series" ? item.id : item.seriesId;
      const source = item.kind === "series" ? item.providerTitle || item.title : item.seriesTitle;
      const learned = store.seriesName?.(id, source);
      return learned && !/\p{Script=Latin}/u.test(value.title) ? {...value, title:learned} : value;
    }
    const profileFeed = context.profileFeed, activity = context.activity;
    async function bestChannels(links, current) {
      const [match] = await TVLiveDirectory.matchChannels(profileFeed, [{channels:links}], store, visibleToViewer, current)
        .catch(() => []);
      const copies = (match?.channels || []).map(ch => ({...ch.tune, fixtureLink:ch.fixtureLink}));
      const covered = match?.covered || new Set();
      // Some schedules link ungrouped feeds. Don't make the first one the
      // default just because it came first: it can be locked or offline.
      const direct = links.filter(link => !covered.has(link.channel_id));
      if (current() && !copies.length && direct.length > 1) {
        const checks = direct.slice(0, 3).map(link => {
          // A slow or failed lookup must not discard other confirmed choices.
          const read = profileFeed.sportsChannel(link).then(channel => ({link, channel}), () => null);
          return readWithDeadline(read, 900, null).promise;
        });
        const checked = await Promise.all(checks);
        if (!current()) return {copies:[], covered};
        for (const value of checked) {
          if (!value) continue; // Still allow retry after a failed lookup.
          const {link, channel} = value;
          covered.add(link.channel_id);
          if (channel && TVLiveDirectory.available(channel, visibleToViewer)) copies.push({...channel, fixtureLink:link});
        }
      }
      return {copies, covered};
    }
    function bindMatchPlay(card, event) {
      let opening;
      card.tvPlay = async () => {
        if (opening?.()) return;
        const selected = selectionCurrent();
        const current = () => selected() && card.isConnected && document.activeElement === card;
        opening = current;
        try {
          const {copies} = await bestChannels(event.channels, current);
          if (!current()) return;
          if (copies.length) return playSelection(copies[0], {matchEvent:event});
        } catch (_) { /* The match centre can still offer the direct links. */ }
        finally { if (opening === current) opening = null; }
        if (current()) card.click();
      };
    }
    const sports = profileFeed && profileFeed.sportsEvents && (window.TVSports || TVStartup.sports).create({
      root, feed: profileFeed, el, button, heading, message, page, push, restore, chooseFrom,
      channelDetails: item => { if (visibleToViewer(item)) details(item); },
      broadcasterChannels: async (editions, current) => {
        const reads = await Promise.allSettled(["AR", "4K"].map(async region => {
          const groups = [], found = new Set(), cursors = new Set();
          let cursor = "";
          do {
            cursors.add(cursor);
            const page = await cached(sportsRegionCache, region + "/" + cursor,
              () => profileFeed.liveChannels({region, genre:"sports", cursor, limit:100}), 10, 60000);
            if (!current()) return [];
            for (const channel of page.items) {
              if (channel.country !== region) continue;
              const edition = TVLiveDirectory.beinEdition(channel.title);
              if (editions.has(edition)) { groups.push(channel); found.add(edition); }
            }
            cursor = page.next;
          } while (cursor && !cursors.has(cursor) && found.size < editions.size);
          return groups;
        }));
        if (!current()) return [];
        const groups = reads.flatMap(read => read.value || []);
        return TVLiveDirectory.discoveryCopies(profileFeed, groups, store, visibleToViewer, current);
      },
      directoryIndex, bestChannels, bindMatchPlay,
      watch: (item, matchEvent) => {
        if (!TVLiveDirectory.available(item, visibleToViewer)) return false;
        if (item.directoryId) playSelection(item, {matchEvent});
        else start(item, {matchEvent});
        return true;
      }
    });
    const exposureItems = new WeakMap();
    const exposureObserver = activity && typeof IntersectionObserver === "function" ? new IntersectionObserver(entries => {
      for (const entry of entries) {
        if (entry.intersectionRatio >= .5 && !root.hidden && !document.hidden && root.contains(entry.target)) expose(entry.target);
      }
    }, {root, threshold: .5}) : null;
    const stack = [];
    const sportsRegionCache = new Map();
    const categoryCache = new Map(), listCache = new Map(), fullCache = new Map(), detailCache = new Map();
    const gridGuideCache = new Map();
    let guideController, guideCategory = [];
    const genreCache = new Map(), pageCache = new Map(), episodeShelfCache = new Map();
    let searchIndex = TVSearch.create();
    let generation = 0, searchTimer = 0, guideTimer = 0;
    let homePatch = null, homeRead = null, feedbackDialog = null, homeTimer = 0;
    function homeVisible() {
      return homeRead && !root.hidden && !document.hidden && !context.playerOpen?.();
    }
    function scheduleHome() {
      clearTimeout(homeTimer);
      if (homeVisible()) homeTimer = setTimeout(() => { if (homeVisible()) homeRead(); }, 1000);
    }
    const unsubscribe = activity?.subscribe?.(change => {
      if (change.kind === "favorite") forgetSaved();
      if (change.kind === "progress" && change.status === "accepted") profileFeed?.invalidateProgress?.();
      if (!change.strong) return;
      if (change.status === "accepted") {
        profileFeed?.invalidateHome?.();
        scheduleHome();
      }
      if (homeVisible()) homePatch();
    });
    let activeView = null, fullRead = null, showListProgress = null;
    let seriesFocusTimer = 0;
    let openSheet = null;               // the Versions sheet over Details, if open
    let cleanups = [];
    root.classList.add("tv-library");

    // Signed-in Live TV cards show what's on now, read in batches for the cards on
    // screen instead of one guide request per focused channel.
    const airing = new Map(), waiting = new Map();
    let airingTimer = 0, airingEpoch = 0;
    function trim(reopen = true) {
      // Visible rows stay usable. The next visit can reopen its durable snapshot.
      for (const cache of [categoryCache, listCache, fullCache, detailCache, airing, episodeShelfCache, gridGuideCache]) cache.clear();
      for (const frame of stack) {
        frame.sorted = null;
        frame.searchReads?.clear();
        frame.hintReads?.clear();
      }
      clearTimeout(airingTimer);
      airingTimer = 0;
      airingEpoch++;
      waiting.clear();
      searchIndex.close();
      if (reopen) searchIndex = TVSearch.create();
    }
    let indexing = 0;
    const artwork = window.TVArtwork?.create(root,
      () => !!(context.playerOpen?.() || context.isPreview?.()),
      () => !profileFeed?.isCurrent || profileFeed.isCurrent(), () => indexing > 0);
    const pressure = TVMemory.watch(root, trim, artwork?.sleep);
    function onAir(node, item) {
      if (!profileFeed || !profileFeed.nowNext || item.kind !== "live") return;
      const linked = profileFeed.identify(item);
      if (!linked) return;
      const known = airing.get(linked.catalogId);
      if (known && Date.now() - known.at < 120000) { paintAiring(node, known.value); return; }
      waiting.set(node, item);
      if (!airingTimer) airingTimer = setTimeout(readAiring, 150);
    }
    async function readAiring() {
      airingTimer = 0;
      const batch = Array.from(waiting.entries()).filter(([node]) => node.isConnected).slice(0, 200);
      waiting.clear();
      if (!batch.length) return;
      try {
        const epoch = airingEpoch;
        const found = await profileFeed.nowNext(batch.map(([, item]) => item));
        if (epoch !== airingEpoch) return;
        const at = Date.now();
        for (const [node, item] of batch) {
          const linked = profileFeed.identify(item), value = linked && found.get(linked.catalogId);
          if (!linked) continue;
          airing.set(linked.catalogId, {at, value: value || null});
          if (airing.size > 2000) airing.delete(airing.keys().next().value);
          if (value && node.isConnected) paintAiring(node, value);
        }
      } catch (_) { /* Cards keep their channel names; focus still reads the guide. */ }
    }
    // What a signed-in viewer's cards already know is on air, without a guide read.
    function knownAiring(item) {
      const linked = profileFeed?.identify && item.kind === "live" && profileFeed.identify(item);
      const value = linked && airing.get(linked.catalogId)?.value, now = Date.now();
      return value?.now && value.now.start <= now && value.now.end > now ? value : null;
    }
    function paintAiring(node, value) {
      const now = Date.now(), show = value && value.now && value.now.start <= now && value.now.end > now ? value.now : null;
      if (!show) return;
      let line = node.querySelector(".lib-card-now");
      if (!line) {
        line = el("span", "lib-card-meta lib-card-now");
        node.insertBefore(line, node.querySelector(".lib-card-title").nextSibling);
      }
      line.textContent = show.title;
      node.classList.add("is-on-air");
      node.classList.remove("no-meta");
      let bar = node.querySelector(".lib-airing");
      if (!bar) {
        bar = el("span", "lib-airing");
        bar.setAttribute("aria-hidden", "true");
        bar.appendChild(el("span"));
        node.querySelector(".lib-art").appendChild(bar);
      }
      bar.firstChild.style.transform = "scaleX(" + Math.min(1, Math.max(0, (now - show.start) / (show.end - show.start))).toFixed(3) + ")";
      if (value.next && node.closest(".lib-guide-list")) {
        let next = node.querySelector(".lib-card-next");
        if (!next) {
          next = el("span", "lib-card-meta lib-card-next");
          node.appendChild(next);
        }
        next.textContent = "Next " + clockText(value.next.start) + "  " + value.next.title;
        node.classList.add("has-next");
      }
    }

    function expose(node) {
      const item = exposureItems.get(node);
      if (!item || document.hidden || root.hidden || context.playerOpen?.()) return;
      exposureItems.delete(node);
      if (exposureObserver) exposureObserver.unobserve(node);
      activity.exposure(item);
    }

    function plain(item) {
      if (!item.accountScope && !item.recommendation && !item.accountProgress) return item;
      const copy = Object.assign({}, item);
      for (const field of ["accountScope", "accountProviderId", "catalogId", "recommendation", "accountProgress", "accountSourceOrigin", "continuationAt", "continuationType", "reason", "allowedActions", "isContinuation"]) {
        delete copy[field];
      }
      if (item.localContinuationAt) copy.continuationType = item.continuationType;
      return copy;
    }

    function linked(item) {
      return profileFeed ? profileFeed.identify(item) || (item.accountScope ? null : item) : plain(item);
    }

    function originFor(item, origin) {
      return origin && origin.recommendation && origin.accountScope === item.accountScope && origin.accountProviderId === item.accountProviderId &&
        (identity(origin) === identity(item) || (item.kind === "episode" && origin.kind === "series" && origin.id === item.seriesId)) ? origin : null;
    }

    const shoppingCategory = /(?:^|[|:])\s*(?:(?:home|tele)[ -]?)?shopping(?:\s+channels?)?\s*$/i;
    let shoppingCategories = new Set();
    function categories(kind) {
      return cached(categoryCache, kind, async () => {
        const rows = await provider.categories(kind);
        if (kind === "live") shoppingCategories = new Set(rows.filter(row => shoppingCategory.test(row.name)).map(row => row.id));
        return rows;
      }, 3, 15 * 60000);
    }

    // The provider category a device viewer last browsed, per kind (F9). Ids that the
    // provider no longer lists are ignored; All is never remembered, since opening it cold
    // downloads the provider's whole list.
    const browseKey = "openiptv.tv.browse.v1";
    let browsedIn = null;               // read once; grid focus moves compare in memory
    function rememberedCategory(kind) {
      if (!browsedIn) {
        try { browsedIn = JSON.parse(localStorage.getItem(browseKey) || "{}") || {}; } catch (_) { browsedIn = {}; }
      }
      return browsedIn[kind];
    }
    function rememberCategory(kind, id) {
      if ((kind !== "movie" && kind !== "series") || typeof id !== "string" || !id || id.charAt(0) === "@" ||
          rememberedCategory(kind) === id) return;
      browsedIn[kind] = id;
      try { localStorage.setItem(browseKey, JSON.stringify(browsedIn)); }
      catch (_) { /* A first visit's default still works. */ }
    }
    function defaultCategory(kind, groups) {
      const remembered = rememberedCategory(kind);
      if (remembered && groups.some(group => group.id === remembered)) return remembered;
      const full = fullCache.get(kind);
      if (full && full.until > Date.now() && full.until !== Infinity) return "";
      // The first category in the viewer's language: "EN - …"/"UK | …" (or one with no
      // language prefix at all) for an English TV; "AR - …" for an Arabic one.
      const viewer = viewerLanguage() || "en";
      let best = null, bestScore = 3;
      for (const group of groups) {
        const head = /^[\s|[(]*([A-Z]{2,3})\s*(?:[\])|]|[-–:])/.exec(String(group.name || "").normalize("NFKC").toUpperCase());
        const language = head ? prefixLanguage(head[1]) : "";
        const score = language ? (language === viewer ? 0 : 2) : viewer === "en" ? 0 : 1;
        if (score < bestScore) { best = group; bestScore = score; }
        if (!score) break;
      }
      return (best || groups[0])?.id;
    }

    // Genres change rarely; the last list is kept on the TV per viewer so the column
    // shows them at once, while a fresh read replaces it in the background.
    const genreStoreKey = kind => "openiptv.tv.genres.v1/" + profileFeed.scope + "/" + kind;
    function storedGenres(kind) {
      try {
        const saved = JSON.parse(localStorage.getItem(genreStoreKey(kind)) || "null");
        if (saved && Array.isArray(saved.rows) && Date.now() - saved.at < 7 * 86400000) return saved.rows;
      } catch (_) { /* A damaged entry is ignored. */ }
      return null;
    }
    function storeGenres(kind, rows) {
      try { localStorage.setItem(genreStoreKey(kind), JSON.stringify({at: Date.now(), rows: rows.slice(0, 40)})); }
      catch (_) { /* Storage full: the in-memory cache still serves this session. */ }
    }
    async function catalogGenres(kind, selected = "") {
      const key = kind + "/" + profileFeed.scope;
      const read = () => cached(genreCache, key, () => profileFeed.genres(kind).then(rows => {
        if (rows.length) storeGenres(kind, rows);
        return rows;
      }), 4, 30 * 60000);
      const previous = genreCache.get(key);
      let rows = await read();
      // A Details chip can name a genre added since the Home shelf was cached.
      if (previous && previous === genreCache.get(key) && selected && !rows.some(row => row.id === selected)) {
        genreCache.delete(key);
        rows = await read();
      }
      return rows;
    }

    function visibleToViewer(item) {
      if (item.kind !== "live") return true;
      if (!watchable(item) || store.isHidden(item)) return false;
      if (store.showShopping?.()) return true;
      return !item.shopping && !shoppingCategories.has(item.categoryId) && !shoppingCategory.test(item.genre || "") &&
        !shoppingCategory.test(item.categoryId || "") && !shoppingName.test([item.title, item.displayTitle, item.providerTitle].join(" "));
    }

    function directoryIndex() {
      const includeShopping = !!store.showShopping?.();
      return cached(categoryCache, "live-directory/" + includeShopping, () => profileFeed.liveDirectory(includeShopping), 4, 60000);
    }

    async function listing(kind, category, current, forSearch = false) {
      const visible = rows => kind === "live" ? rows.filter(watchable) : rows;
      const forViewer = rows => !forSearch && kind === "live" ? rows.filter(visibleToViewer) : rows;
      if (category) return forViewer(await cached(listCache, JSON.stringify([kind, category]), async () =>
        visible(await provider.list(kind, category)), 5, 10 * 60000));
      // An unfiltered Xtream response can be tens of MB. Across all callers allow
      // only one cold full-catalog read at a time; cached kinds are still immediate.
      const fresh = () => fullCache.has(kind) && fullCache.get(kind).until > Date.now();
      while (fullRead && !fresh()) {
        try { await fullRead; } catch (_) { /* Other libraries can still load. */ }
        if (!current()) return [];
      }
      const existing = fresh();
      const result = cached(fullCache, kind, async () => visible(await provider.list(kind, undefined, count => {
        if (showListProgress) showListProgress(kind, count);
      })), 3, 10 * 60000);
      if (existing) return forViewer(await result);
      fullRead = result;
      try { return forViewer(await result); }
      finally { if (fullRead === result) fullRead = null; }
    }

    function guide(item) {
      return cached(detailCache, identity(item), () => provider.guide(item), 5, 60000);
    }

    // A series whose card title has no Latin letters learns its English name from its
    // episodes once (R5): the answer, a name or none, is kept per listing (in the store, and
    // for this session here), so resting focus on its card or the Home stage never reads the
    // provider again. Details still reads the series when it opens.
    const askedNames = new Map();
    function nameAsked(item) {
      const source = item.providerTitle || item.title;
      return askedNames.get(item.id) === source || !!store.seriesNameKnown?.(item.id, source);
    }
    function info(item) {
      return cached(detailCache, identity(item), () => {
        const source = Object.assign({}, plain(item));
        delete source.directUrl;
        if (item.kind !== "series") return provider.movie(source);
        return provider.series(source).then(data => {
          const name = episodeSeriesName(source, data.seasons);
          const raw = source.providerTitle || source.title;
          askedNames.delete(source.id);
          askedNames.set(source.id, raw);
          if (askedNames.size > 1000) askedNames.delete(askedNames.keys().next().value);
          store.rememberSeriesName?.(source.id, raw, name || "");
          if (name) {
            data.item = {...data.item, displayTitle:name, episodeSeriesTitle:name, providerTitle:raw};
            for (const season of data.seasons) for (const ep of season.episodes) {
              ep.seriesTitle = ep.seriesDisplayTitle = name;
            }
            for (const node of root.querySelectorAll(".lib-card")) {
              if (node.tvItem?.kind !== "series" || node.tvItem.id !== source.id) continue;
              const caption = node.querySelector(".lib-card-title");
              if (caption) caption.textContent = presentation(node.tvItem).title;
            }
          }
          return data;
        });
      }, 5, 10 * 60000);
    }

    const focus = frameFocus(root);
    function rememberFocus() { focus.capture(stack.at(-1)); }
    function leaveContent(event) {
      if (event.relatedTarget && !root.contains(event.relatedTarget)) focus.capture(activeView?.frame, event.target);
    }
    root.addEventListener("focusout", leaveContent);
    function contentAnchor() {
      const bookmark = activeView?.frame.menuReturn;
      if (bookmark) {
        activeView.frame.menuReturn = null;
        const node = focus.find(bookmark.key, bookmark.workKey);
        if (node) {
          jump(node.parentElement, bookmark.offset);
          return node;
        }
      }
      return focus.find(activeView?.frame.focus, activeView?.frame.workFocus);
    }

    function savedScroll(frame, key) { return frame.scrolls?.[key]; }
    function restore(view, fallback, finished) {
      if (!view.current()) return;
      if (finished) context.onReady?.();
      focus.restore(view, fallback, finished);
    }

    const viewing = activity?.viewing;
    function leavingDetail(frame, why) {
      if (!frame?.detailVisit) return;
      const visit = frame.detailVisit;
      frame.detailVisit = null;
      viewing.record("details_exit","details",frame.item,{exit_kind:why,
        dwell_bucket:Date.now()-visit.at < 8000 ? "lt8s" : "8s_plus"},visit);
    }
    function finishSearch(frame, outcome, item, interaction) {
      if (!frame?.searchVisit) return;
      const visit = frame.searchVisit; frame.searchVisit = null;
      clearTimeout(frame.contextTimer);
      const band = frame.resultBand || "unknown";
      const exit = outcome || (frame.outcome === "error" ? "error" : band === "0" ? "zero" : "no_open");
      viewing.record("search_outcome","search",item,{result_count_band:exit === "error" ? "unknown" : band,
        outcome:exit},{...visit,interaction});
      return visit;
    }
    function commitSearch(frame) {
      if (!viewing || !frame.query || frame.searchVisit) return;
      frame.searchVisit = viewing.visit();
      if (frame.searchVisit) frame.contextTimer = setTimeout(() => finishSearch(frame),60000);
    }
    function suspendContext() {
      selectionRevision++;
      const frame = stack[stack.length-1];
      leavingDetail(frame,"suspend"); finishSearch(frame);
      if (frame) frame.selectedVisit = null;
    }
    const hiddenContext = () => { if (document.hidden) suspendContext(); };
    document.addEventListener("visibilitychange",hiddenContext);
    function leaveSection() {
      suspendContext();
      closeSheet(false);
      if (feedbackDialog?.open) feedbackDialog.close();
    }
    function push(frame) {
      rememberFocus();
      if (!frame.section) frame.section = stack[stack.length - 1].section;
      stack.push(frame);
      render();
    }

    function back() {
      if (feedbackDialog?.open) { feedbackDialog.close(); return true; }
      if (closeSheet()) return true;            // an open Versions sheet closes first
      if (stack.length < 2) return false;
      const frame = stack[stack.length-1]; leavingDetail(frame,"back"); finishSearch(frame);
      stack.pop();
      render();
      return true;
    }

    // One step of the Back ladder inside the library: pop a page, then return focus
    // from a grid to its category, then from deep in Home to its first card.
    function backStep() {
      // Find channels is nested under Live TV. It has the same keypad step as Search.
      if (activeView?.frame.type === "search" && root.querySelector(".lib-search-page")?.tvBack?.()) return true;
      if (back()) return true;
      const frame = stack[0], active = document.activeElement;
      if (!frame || !root.contains(active)) return false;
      if (kinds.includes(frame.type)) {
        const chosen = root.querySelector('.lib-categories-list [aria-pressed="true"]');
        if (chosen && active !== chosen && !active.classList.contains("lib-category")) { focusNode(chosen); return true; }
        return false;
      }
      if (frame.type === "home") {
        const column = root.querySelector(".lib-rails-column");
        const first = column && column.querySelector("[data-nav-row]:not([hidden]) .lib-track .lib-card");
        if (!first || active === first) return false;
        root.querySelectorAll(".lib-track").forEach(track => { track.tvLast = null; jump(track, 0); });
        jump(column, 0);
        first.focus({preventScroll: true});
        return true;
      }
      return false;
    }

    // Nested details and pickers are rebuilt from live data. Save their owning
    // library section and the control that opened them, never the backing items.
    function snapshot() {
      rememberFocus();
      const frame = stack.slice().reverse().find(f => f.type === f.section);
      if (!frame) return null;
      const {type, category, country, focus, workFocus, focusIndex, sort, serverSort, catalogPages, scrollTop, scrolls} = frame;
      const place = {type, category, country, focus, workFocus, focusIndex, sort, serverSort, catalogPages, scrollTop, scrolls};
      if (type === "home" && frame === activeView?.frame && document.activeElement.closest("#navigation")) {
        const bookmark = frame.menuReturn;
        if (bookmark) {
          place.focus = bookmark.key;
          place.workFocus = bookmark.workKey;
          place.scrolls = {...scrolls, [bookmark.track]: {offset: bookmark.offset}};
        } else if (focus === activeView.autoFocus) {
          // The viewer left the automatically focused first tile for the sidebar.
          // Reopen at Home's entry without waiting for last launch's network shelf.
          return {type};
        }
      }
      return place;
    }

    function open(section, channel, saved) {
      if (section === "guide") { guidePage(channel); return; }
      if (!Object.prototype.hasOwnProperty.call(names, section) || section === "episode") section = "home";
      const frame = {type: section, section};
      if (saved?.type === section) Object.assign(frame, saved);
      // A cold checkpoint may name an expensive All selection. Leave its button ready for OK.
      if (frame.category === "" || frame.category === "directory/all") {
        frame.focus = "category/" + frame.category;
        frame.category = undefined;
      }
      // The player can enter Live TV from any shelf, including a virtualized row.
      if (section === "live" && channel) {
        frame.category = channel.categoryId || undefined;
        frame.tunedId = channel.id;
        frame.focus = cardKey("browse")(channel);
      }
      const old = stack[stack.length-1]; leavingDetail(old,"suspend"); finishSearch(old);
      stack.length = 0;
      stack.push(frame);
      render();
    }

    // Playback's return point (launch.js): the page on top, or depth pages below it, with its
    // focused control saved. The frame object is the token; reveal shows it again.
    function returnPoint(depth = 0) {
      rememberFocus();
      return stack[stack.length - 1 - depth] || null;
    }

    // Back from full-screen live shows the page that started it, dropping pages opened above it.
    // A Live page or Guide moves to the channel now playing; any other page keeps its control.
    function reveal(frame, channel) {
      const at = stack.lastIndexOf(frame);
      if (at < 0) return false;
      const key = channel?.kind === "live" && cardKey("browse")(channel);
      if (at === stack.length - 1 && activeView?.frame === frame && activeView.current() &&
          key && activeView.revealLive?.(key)) return true;
      // A page still mounted under the player keeps its DOM and its control.
      if (at === stack.length - 1 && frame.type !== "live" && frame.type !== "guideGrid" &&
          activeView?.frame === frame && activeView.current()) {
        const node = focus.find(frame.focus, frame.workFocus);
        if (node && window.TVFocus?.focusable(node)) {
          window.TVFocus.focus(node);
          return true;
        }
      }
      for (const above of stack.splice(at + 1)) { leavingDetail(above, "suspend"); finishSearch(above); }
      if (key && frame.type === "live" && frame.focus !== key) {
        frame.tunedId = channel.id;
        frame.focus = key;
      } else if (key && frame.type === "guideGrid") {
        frame.guideId = channel.id;
        frame.guideTime = Date.now();
        delete frame.guideLeft;
        frame.guideColumn = false;
      }
      render();
      return true;
    }

    // The channels CH± walks after a launch that carried none: the channel's own category.
    async function lineupFor(item) {
      if (item?.kind !== "live" || !item.categoryId) return [];
      return (await listing("live", item.categoryId, () => true)).filter(visibleToViewer);
    }

    function refresh(capture = true) {
      if (!stack.length) return;
      if (homeVisible()) {
        homePatch();
        // A signed-in Home patches its shelves in place instead of rendering again, so Back
        // from the player (which drops focus to <body>) returns to the card that started it.
        if (!document.activeElement || document.activeElement === document.body) {
          const frame = stack[stack.length - 1], saved = focus.find(frame.focus, frame.workFocus);
          focusNode(saved && window.TVFocus?.focusable(saved) !== false ? saved :
            root.querySelector("[data-nav-row]:not([hidden]) .lib-track .lib-card"));
        }
        homeRead();
        return;
      }
      if (capture) rememberFocus();
      // A narrower preview grid and a full-width grid have different row offsets.
      const frame = stack[stack.length - 1];
      if (root.classList.contains("lib-has-preview") && !context.isPreview() && frame.scrolls) delete frame.scrolls["browse-grid"];
      render(!document.activeElement.closest("#navigation"));
    }

    let selectionRevision = 0;
    function selectionCurrent() {
      const view = activeView, request = ++selectionRevision, generation = focus.version();
      return () => view.current() && !document.hidden && request === selectionRevision && !context.playerOpen?.() &&
        focus.version() === generation;
    }
    async function resolveSelection(item, action) {
      const current = selectionCurrent();
      const channel = await context.resolveRecent(item).catch(() => null);
      if (!current()) return;
      if (channel && visibleToViewer(channel)) action(channel);
      else context.notice?.("Channel unavailable");
    }

    function start(item, options) {
      if (item.recentRef) return resolveSelection(item, channel => start(channel, options));
      if (item.kind === "live" && !options?.program && store.liveQuality?.() && profileFeed?.liveChannels) {
        return startPreferredLive(item, options);
      }
      playSelection(item, options);
    }

    // Search, favourites and My Channels can name a single copy. Resolve its group
    // on OK so the same preference applies without adding reads while browsing.
    async function startPreferredLive(item, options) {
      const current = selectionCurrent();
      const id = profileFeed.identify(item)?.catalogId;
      let selected = item;
      try {
        if (id) {
          const page = await profileFeed.liveChannels({mediaIds:[id]});
          if (!current()) return;
          const group = page.items.find(ch => ch.streams.some(s => s.catalogId === id));
          if (group) {
            const [channel] = await TVLiveDirectory.tuneChannels(profileFeed, [group], store, visibleToViewer, current);
            if (!channel) return;
            selected = channel.tune;
          }
        }
      } catch (_) { /* A failed directory lookup still allows the original tune. */ }
      if (!current() || !visibleToViewer(selected)) return;
      const channels = options?.channels || stack.at(-1).channels;
      const request = {...options};
      if (channels && selected.id !== item.id) request.channels = channels.map(s => s.id === item.id ? selected : s);
      playSelection(selected, request);
    }

    function copyKeys(items) {
      return items?.length > 1 ? items.map(copy => copy.kind + ":" + copy.id) : undefined;
    }
    function playSelection(item, options) {
      selectionRevision++;
      rememberFocus();
      const request = options || {};
      if (!request.copyKeys && editionsOf.has(item)) request.copyKeys = copyKeys(editionsOf.get(item));
      const frame = stack[stack.length - 1];
      item = linked(item);
      if (!item) return;
      if (item.kind === "episode" && !item.seriesDisplayTitle) {
        const known = store.seriesName?.(item.seriesId, item.seriesTitle);
        if (known) item = {...item, seriesTitle:known, seriesDisplayTitle:known};
      }
      const origin = originFor(item, frame.origin);
      if (origin) request.origin = origin;
      if (item.kind === "live" && !request.program && !request.channels && frame.channels) request.channels = frame.channels;
      const focusVisit = document.activeElement?.tvVisit;
      const playVisit = request.contextLink || frame.detailVisit || frame.selectedVisit ||
        (focusVisit?.media === item.catalogId ? focusVisit : null);
      if (playVisit) request.contextLink = playVisit;
      leavingDetail(frame,"play");
      context.play(item, request);
    }

    function heading(title, host) {
      const header = el("header", "lib-page-head");
      if (stack.length > 1) header.appendChild(button("Back", "back", back, "lib-back"));
      header.appendChild(el("h1", "", title));
      (host || root).appendChild(header);
      return header;
    }

    // A category or collection can refill a grid without leaving its view.
    function releaseGrid(host) {
      if (host.tvReleaseGrid) { host.tvReleaseGrid(); host.tvReleaseGrid = null; }
    }

    // page: a whole page failed — the shared error state (V65, D8): icon, headline, one sentence,
    // and a focusable Try again so focus lands in the page, not on the rail.
    function message(host, text, retry, page) {
      releaseGrid(host);
      host.textContent = "";
      if (page && window.TVUI) {
        const state = window.TVUI.state({kind: "error", icon: page.icon || "offline", title: text, text: page.text,
          action: retry && {label: "Try again", onSelect: retry, key: "retry"}});
        host.appendChild(state);
        return state.querySelector(".ui-state-title");
      }
      const line = el("div", "lib-notice");
      const status = el("p", "", text);
      status.setAttribute("role", "status");
      line.appendChild(status);
      if (retry) line.appendChild(button("Try again", "retry", retry));
      host.appendChild(line);
      return status;
    }
    // A wait: shown only past 300 ms, with the breathing mark (brand-loader.js), so quick loads never flash.
    function loading(host, text) {
      const status = message(host, text);
      window.TVBrandLoader?.wait(status.parentElement);
      return status;
    }

    // Short lists (episodes, guide rows, sports, choices) render whole; rows use
    // content-visibility so long seasons still lay out only what's on screen.
    function page(host, array, state, key, size, rowClass, makeRow, empty) {
      host.textContent = "";
      if (!array.length) {
        message(host, empty);
        return;
      }
      const rows = el("div", rowClass);
      const fragment = document.createDocumentFragment();
      array.forEach((item, index) => fragment.appendChild(makeRow(item, index)));
      rows.appendChild(fragment);
      host.appendChild(rows);
      byIndex(rows);
    }

    // Lists such as Sports (600+ events) moved focus with the geometric search, which
    // reads every control's rectangle on each press. Move by index and column instead;
    // the edges still fall back to geometry so focus can leave the list.
    function byIndex(list) {
      list.tvNavigate = (direction, active) => {
        let item = active;
        while (item && item.parentElement !== list) item = item.parentElement;
        if (!item) return null;
        const children = list.children, index = Array.prototype.indexOf.call(children, item);
        if (!list.tvCols) {
          const top = children[0].offsetTop;
          let cols = 0;
          while (cols < children.length && children[cols].offsetTop === top) cols++;
          list.tvCols = Math.max(1, cols);
        }
        const cols = list.tvCols;
        if (direction[0] !== 0) {
          const column = index % cols;
          if (cols === 1 || (direction[0] < 0 && column === 0) || (direction[0] > 0 && column === cols - 1)) return null;
        }
        let nextIndex = index + direction[0] + direction[1] * cols;
        if (direction[1] > 0 && nextIndex >= children.length && Math.floor(index / cols) < Math.ceil(children.length / cols) - 1) {
          nextIndex = children.length - 1;
        }
        const target = children[nextIndex];
        if (!target) return null;
        return target.matches(TVFocusSelector) ? target : target.querySelector(TVFocusSelector);
      };
    }

    function matchesCard(item, keyOf, key) {
      if (keyOf(item) === key) return true;
      const first = editionsOf.get(item)?.[0];
      return first && keyOf(first) === (activeView.frame.workFocus || key);
    }

    // Only the visible rows plus a small buffer exist in the DOM.
    function grid(host, items, options) {
      if (!("tvReleaseGrid" in host)) {
        host.tvReleaseGrid = null;
        // Binding only the host keeps the first grid's lexical environment out of the view cleanup.
        cleanups.push(releaseGrid.bind(null, host));
      }
      releaseGrid(host);
      host.textContent = "";
      if (!items.length) { message(host, options.empty); return null; }
      let cols = options.cols;
      const scroller = options.scroller || root;
      const box = el("div", "lib-vgrid " + (options.className || ""));
      box.style.setProperty("--cols", cols);
      box.dataset.navMemory = "";
      const inner = el("div", "lib-vgrid-inner");
      box.appendChild(inner);
      host.appendChild(box);
      let rows = Math.ceil(items.length / cols), growing = false;
      const nodes = new Map();
      let rowHeight = 0, gap = 0, first = 0, last = -1, frameRequest = 0, stale = false;

      function make(index) {
        let node = nodes.get(index);
        if (!node) {
          node = options.make(items[index], index);
          node.dataset.index = index;
          nodes.set(index, node);
        }
        return node;
      }
      function drop(index) {
        const node = nodes.get(index);
        if (exposureObserver) exposureObserver.unobserve(node);
        node.remove();
        nodes.delete(index);
      }
      function measure(probe = make(0)) {
        if (!probe.isConnected) inner.insertBefore(probe, inner.firstChild);
        gap = parseFloat(getComputedStyle(inner).rowGap) || 0;
        rowHeight = probe.getBoundingClientRect().height + gap;
        box.style.height = Math.max(0, rows * rowHeight - gap) + "px";
      }
      // The window is always one contiguous run of rows, so kept nodes stay in
      // order and new rows are only ever added before or after them.
      function paint(from, to) {
        from = Math.max(0, from);
        to = Math.min(rows - 1, to);
        const active = document.activeElement;
        const holder = active && inner.contains(active) ? active.closest("[data-index]") : null;
        if (holder) {
          // Never detach the focused card for a nearby window; TV focus would drop to <body>.
          const row = Math.floor(Number(holder.dataset.index) / cols);
          if (row < from && from - row <= 12) from = row;
          if (row > to && row - to <= 12) to = row;
        }
        if (from === first && to === last && !stale) return;
        stale = false;
        const start = from * cols, end = Math.min(items.length, (to + 1) * cols);
        for (const index of Array.from(nodes.keys())) if (index < start || index >= end) drop(index);
        const kept = Array.from(nodes.keys()).sort((a, b) => a - b);
        const low = kept.length ? kept[0] : end, high = kept.length ? kept[kept.length - 1] : start - 1;
        const before = document.createDocumentFragment(), after = document.createDocumentFragment();
        for (let i = start; i < Math.min(low, end); i++) before.appendChild(make(i));
        for (let i = Math.max(high + 1, start); i < end; i++) after.appendChild(make(i));
        inner.insertBefore(before, inner.firstChild);
        inner.appendChild(after);
        first = from;
        last = to;
        inner.tvVirtualTop = first * rowHeight;
        inner.style.transform = "translate3d(0," + inner.tvVirtualTop + "px,0)";
      }
      const sliding = scroller.dataset.scrollMode === "transform";
      function offset() {
        if (sliding) {
          let top = 0;
          for (let n = box; n && n !== scroller; n = n.offsetParent) top += n.offsetTop;
          return top;
        }
        return box.getBoundingClientRect().top - scroller.getBoundingClientRect().top + scroller.scrollTop;
      }
      const position = () => sliding ? scroller.tvOffset || 0 : scroller.scrollTop;
      const height = () => sliding ? scroller.parentElement.clientHeight : scroller.clientHeight;
      function update() {
        frameRequest = 0;
        if (!box.isConnected) return;
        if (rowHeight <= gap + 1) {
          measure();
          if (rowHeight <= gap + 1) return;
        }
        const top = position() - offset();
        const from = Math.floor(top / rowHeight) - gridBuffer;
        const to = Math.floor((top + height()) / rowHeight) + gridBuffer;
        paint(from, to);
        if (artwork) {
          const start = Math.max(0, Math.floor(top / rowHeight) * cols);
          const end = Math.min(items.length, Math.ceil((top + height()) / rowHeight) * cols);
          const cards = [];
          for (let i = start; i < Math.min(items.length, end + 1); i++) cards.push(nodes.get(i));
          artwork.setWindow(box, cards, cards.find(Boolean)?.offsetWidth || 185, end - start);
        }
        if (options.more && !growing && last >= rows - 1 - gridBuffer) grow();
      }
      // A server-paged list asks for its next page as the window nears the end.
      function grow() {
        growing = true;
        Promise.resolve().then(options.more).then(extra => {
          growing = false;
          if (!box.isConnected) return;
          if (!extra || !extra.length) { options.more = null; return; }
          // A page that isn't whole rows (works collapsed from copies) leaves the painted last
          // row part-filled; its new cards land in rows already in the window.
          stale = items.length % cols !== 0;
          for (const item of extra) items.push(item);
          rows = Math.ceil(items.length / cols);
          box.style.height = Math.max(0, rows * rowHeight - gap) + "px";
          schedule();
        }, () => { growing = false; options.more = null; });
      }
      function schedule() {
        if (!frameRequest) frameRequest = requestAnimationFrame(update);
      }
      function ensure(index) {
        const row = Math.floor(index / cols);
        if (row < first || row > last || !nodes.has(index)) {
          const span = Math.max(4, last - first);
          paint(row - Math.floor(span / 2), row + Math.ceil(span / 2));
        }
        const node = nodes.get(index);
        return node && options.focusTarget ? options.focusTarget(node) : node;
      }
      box.tvNavigate = (direction, active) => {
        let node = active;
        while (node && node.parentElement !== inner) node = node.parentElement;
        if (!node) return null;
        const index = Number(node.dataset.index);
        if (direction[0] !== 0) {
          const target = index + direction[0];
          if (direction[0] < 0 && index % cols === 0) {
            return (options.exitLeft ? options.exitLeft() : window.TVFocus && window.TVFocus.exitLeft()) || null;
          }
          if (target < 0 || target >= items.length || Math.floor(target / cols) !== Math.floor(index / cols)) return null;
          return ensure(target);
        }
        let target = index + direction[1] * cols;
        if (target < 0) return null;
        if (target >= items.length) {
          if (Math.floor(index / cols) >= rows - 1) return window.TVFocus?.exitDown?.() || true;
          target = items.length - 1;
        }
        return ensure(target);
      };
      const event = sliding ? "tvscroll" : "scroll";
      scroller.addEventListener(event, schedule, {passive: true});
      host.tvReleaseGrid = () => {
        artwork?.forget(box);
        scroller.removeEventListener(event, schedule);
        cancelAnimationFrame(frameRequest);
        for (const node of nodes.values()) {
          if (exposureObserver) exposureObserver.unobserve(node);
          waiting.delete(node);
        }
      };
      measure();
      const focusIndex = options.focusKey ? items.findIndex(item => matchesCard(item, options.keyOf, options.focusKey)) : -1;
      // Cover a full view on either side of a restored card; the scroll position that
      // reveals it is applied later. The first frame adds the offscreen key-repeat buffer.
      const span = Math.ceil(height() / Math.max(60, rowHeight));
      if (focusIndex >= 0) {
        const row = Math.floor(focusIndex / cols);
        paint(row - span, row + span);
      } else {
        paint(0, span);
      }
      schedule();
      box.tvFindChannel = (digits, personal) => {
        const i = items.findIndex(item => personal ? item.kind === "live" && item.id === personal.id : TVNative.matchesChannelNumber(item, digits));
        return i >= 0 ? ensure(i) : null;
      };
      function reflow(index, columns) {
        cols = columns;
        rows = Math.ceil(items.length / cols);
        box.style.setProperty("--cols", cols);
        measure(make(index));
        const row = Math.floor(index / cols);
        stale = true;
        paint(row - gridBuffer, row + Math.ceil(height() / Math.max(60, rowHeight)) + gridBuffer);
        schedule();
      }
      return {box, ensure, update, reflow};
    }

    // shape: "tall" draws any title as a poster, "flat" as a landscape card, so a
    // shelf mixing kinds keeps one shape and one caption baseline.
    // D4/V21: a channel's quality badge appears only where the channels around it differ (4K among
    // HD) and never carries a country code ("UK 4K" → "4K"). One answer per lineup array.
    const qualitySpread = new WeakMap();
    function liveQuality(edition) {
      const match = /(?:^|[\s·|/])(8K|4K|UHD|FHD|HD|SD)(?=$|[\s·|/])/i.exec(edition || "");
      return match ? (match[1].toUpperCase() === "UHD" ? "4K" : match[1].toUpperCase()) : "";
    }
    function liveQualityVaries(list) {
      if (!Array.isArray(list) || list.length < 2) return false;
      if (!qualitySpread.has(list)) {
        const seen = new Set();
        for (const other of list.slice(0, 240)) if (other.kind === "live") seen.add(liveQuality(presentation(other).edition) || "-");
        qualitySpread.set(list, seen.size > 1);
      }
      return qualitySpread.get(list);
    }
    function card(item, shelf, channels, deferred, shape, feedRail = false) {
      const wide = shape === "flat" ? true : shape === "tall" ? false : item.kind === "live" || item.kind === "episode";
      const lineup = () => typeof channels === "function" ? channels() : channels;
      const searchFrame = shelf.startsWith("results-") && stack.slice().reverse().find(frame => frame.type === "search");
      const acrossRegions = item.kind === "live" && shelf.startsWith("discover-");
      const discoveryCard = acrossRegions || item.kind === "live" && searchFrame && TVLiveDirectory.searchTopic(searchFrame.query);
      const selectResult = () => searchFrame && activateSearch(searchFrame, item);
      const showDetails = (playWhenReady = false) => {
        const selection = selectResult();
        details(item, null, lineup(), {playWhenReady, selectedSearch: !!searchFrame, selection});
      };
      // OK does the likely thing: a channel tunes and Continue watching resumes.
      // Details stay one press away through tvDetails (hold OK on a channel, the player's controls).
      const resumes = (shelf === "home-continue" || shelf === "continue") && (item.kind === "movie" || item.kind === "episode");
      const node = button("", shelf + "/" + identity(item), () => {
        if (item.kind === "live") {
          const selection = selectResult();
          const tune = discoveryCard && item.directoryId ? playSelection : start;
          tune(item, {channels: lineup(), origin: item.recommendation ? item : undefined, contextLink:selection});
        }
        else if (resumes) resume(item);
        else showDetails();
      }, "lib-card " + (wide ? "lib-card-wide" : "lib-card-poster") + (shape ? " lib-card-" + shape : ""));
      node.tvItem = item;
      const firstCopy = editionsOf.get(item)?.[0];
      if (firstCopy) node.dataset.workKey = shelf + "/" + identity(firstCopy);
      if (shelf.startsWith("home-") || shelf.startsWith("discover-")) node.tvContextSection = shelf;
      const progress = store.progress(item);
      if (shelf === "home-continue" || shelf === "continue" || shelf === "home-favorites" || shelf === "home-recent" || feedRail) {
        node.tvShape = shape;
        node.tvProgress = JSON.stringify(progress || null);
        node.tvRebind = next => {
          const before = item.recommendation, after = next.recommendation;
          item = node.tvItem = next;
          if (after?.item_id === before?.item_id && after?.delivery_id === before?.delivery_id) {
            if (exposureItems.has(node)) exposureItems.set(node, next);
            return;
          }
          exposureItems.delete(node);
          exposureObserver?.unobserve(node);
          if (activity && after) {
            exposureItems.set(node, next);
            exposureObserver?.observe(node);
            if (document.activeElement === node) expose(node);
          }
        };
      }
      if (item.allowedActions?.length || feedRail) node.addEventListener("contextmenu", event => {
        if (!item.allowedActions?.length) return;
        event.preventDefault(); recommendationOptions(item, node);
      });
      node.tvPlay = () => {
        if (item.kind === "live" || resumes) node.click();
        else if (item.kind === "series") showDetails(true);
        else resume(item, selectResult());
      };
      if (item.kind === "live" || resumes) node.tvDetails = showDetails;
      // Hold OK on a channel opens its options (Details); a press still tunes it.
      if (item.kind === "live") node.tvHold = () => showDetails();
      if (item.kind === "movie" || item.kind === "series") {
        // Hold OK saves it; a press starts the Details read before the key comes up.
        node.tvHold = () => toggleSaved(node);
        if (!resumes) node.tvPress = () => { info(item).catch(() => {}); };
        node.tvShelf = shelf;
      }
      if ((item.allowedActions?.length || feedRail) && activity && shelf.startsWith("home-")) {
        // On signed-in Home rows 2+, Up moves into the row above instead of the stage chip,
        // so Hold OK opens recommendation options directly (keeping Save/Details inside).
        const fallbackHold = node.tvHold;
        node.tvHold = () => {
          if (item.allowedActions?.length) recommendationOptions(item, node);
          else fallbackHold?.();
        };
      }
      if (activity && (item.recommendation || node.tvRebind)) node.addEventListener("focus", () => expose(node));
      if (activity && item.recommendation) {
        exposureItems.set(node, item);
        if (exposureObserver) exposureObserver.observe(node);
      }
      const display = presentation(item, item.kind === "episode" ? item.seriesTitle : null);
      if (item.kind === "series" && !/\p{Script=Latin}/u.test(display.title)) {
        node.addEventListener("focus", () => {
          clearTimeout(seriesFocusTimer);
          seriesFocusTimer = setTimeout(() => {
            if (document.activeElement === node && !nameAsked(item)) info(item).catch(() => {});
          }, 700);
        });
      }
      const cover = art(item, display.title, wide ? 420 : 342, deferred, artwork && !wide && item.kind !== "live");
      if (artwork) node.tvPoster = cover.querySelector("img[data-poster]");
      node.appendChild(cover);
      const code = item.kind === "episode" ? episodeLabel(item) : "";
      const caption = el("strong", "lib-card-title", display.title);
      caption.dir = "auto";
      node.appendChild(caption);
      if (shape === "tall" && item.kind === "episode" && code) {
        const chip = el("span", "lib-shape-code", code);
        chip.setAttribute("aria-hidden", "true");
        cover.appendChild(chip);
      }
      node.title = item.providerTitle || item.title;
      const status = progressLabel(progress, item);
      // D3: a card says at most the year or the time left (+ the episode code); copy labels and
      // language or country codes stay on Details and in Versions.
      const meta = discoveryCard ? [] : [code, status || display.year].filter(Boolean);
      if (item.kind === "live" && item.channelNumber) {
        const number = el("span", "lib-card-number", String(item.channelNumber));
        number.setAttribute("aria-hidden", "true");
        node.insertBefore(number, cover);
      }
      const quality = item.kind === "live" && !discoveryCard && liveQuality(display.edition);
      if (quality && liveQualityVaries(lineup())) {
        const badge = el("span", "lib-badge", quality);
        badge.setAttribute("aria-hidden", "true");
        cover.appendChild(badge);
      }
      if (discoveryCard) {
        const tier = TVLiveDirectory.searchPicture(item);
        const region = TVLiveDirectory.regionLabel(item.directoryRegion);
        if (acrossRegions && region) meta.push(region);
        const service = TVLiveDirectory.serviceLabel(item);
        if (service) meta.push(service);
        if (tier) meta.push(tier + (TVLiveDirectory.measuredPicture(item) ? "" : " listed"));
        const tracks = item.audioLanguages || [];
        const audio = tracks.find(tag => tag.split("-")[0] === "en") || tracks[0];
        if (audio) meta.push(languageName(audio) + " audio");
      }
      if (!meta.length && item.kind === "live" && !discoveryCard && item.catchupDays) meta.push(item.catchupDays + "-day replay");
      if (meta.length) node.appendChild(el("span", "lib-card-meta", window.TVFormat.meta(meta)));
      else node.classList.add("no-meta");
      if (editionsOf.has(item)) versionsNote(node, editionsOf.get(item).length);
      if (item.kind === "live") {
        const preview = el("span", "lib-now-next");
        cover.appendChild(preview);
        node.addEventListener("focus", () => {
          clearTimeout(guideTimer);
          guideTimer = setTimeout(async () => {
            if (document.activeElement !== node) return;
            try {
              const programs = await guide(item);
              if (document.activeElement !== node) return;
              const now = Date.now();
              const onAir = programs.find(p => p.start <= now && p.end > now);
              const next = programs.find(p => p.start > now);
              preview.textContent = [onAir && "Now · " + onAir.title, next && "Next · " + next.title].filter(Boolean).join("\n");
              node.classList.toggle("is-on-air", !!onAir);
            } catch (_) { /* The title and channel details stay available. */ }
          }, 400);
        });
        node.addEventListener("blur", () => { clearTimeout(guideTimer); preview.textContent = ""; });
      }
      if (progress && progress.position > 0 && progress.duration > 0 && !progress.completed) {
        const meter = el("progress", "lib-progress");
        meter.max = progress.duration;
        meter.value = progress.position;
        meter.setAttribute("aria-label", "Playback progress");
        cover.appendChild(meter);
      }
      const saved = (item.kind !== "live" || discoveryCard) && savedMatch(item);
      if (saved && shelf !== "favorites") cover.appendChild(savedMark());
      cardBadges(item, cover, shelf, saved && item.kind === "series" ? freshFor(item) : null);
        if (item.kind === "live") {
        onAir(node, item);
        if (playingNow() === item.id) node.classList.add("is-playing");
      }
      return node;
    }

    // Resume straight from Continue watching. An episode gets its Next-episode queue
    // when the series is cached or answers quickly; playback never waits long for it.
    async function resume(item, contextLink) {
      if (item.kind !== "episode" || !item.seriesId) { start(item, {contextLink, origin: item.recommendation ? item : undefined}); return; }
      const parent = {kind: "series", id: item.seriesId, title: item.seriesTitle || "Series", image: item.image};
      const loadEpisodes = async () => {
        const data = await info(parent);
        return data.seasons.flatMap(season => season.episodes);
      };
      const current = selectionCurrent();
      const read = readWithDeadline(loadEpisodes(), 1200, []);
      let ordered = [];
      try { ordered = await read.promise; } catch (_) { /* Play without the queue. */ }
      if (!current()) return;
      const index = ordered.findIndex(row => identity(row) === identity(item));
      start(item, {contextLink, episodes: ordered.length ? ordered : undefined, loadEpisodes, nextItem: index >= 0 ? ordered[index + 1] : undefined,
        origin: item.recommendation ? item : undefined});
    }

    // Add or drop a shelf's trailing "View all" as the row grows past or falls within its cap (C12).
    function syncMoreTile(track, wanted, make) {
      const last = track.lastElementChild, has = last?.classList.contains("lib-card-more") ? last : null;
      if (wanted && !has) track.appendChild(make());
      else if (!wanted && has) {
        if (document.activeElement === has) focusNode(has.previousElementSibling);
        has.remove();
      }
    }
    function viewAllTile(title, key, action, label = "View all") {
      const node = button("", key, action, "lib-card lib-card-more");
      node.setAttribute("aria-label", label + " " + title);
      node.append(el("span", "lib-more-label", label), el("span", "lib-more-title", title));
      return node;
    }
    // On now's last tile opens the Guide for those channels: say so rather than "View all".
    const homeMoreTile = (kind, action) => kind === "onnow" ? viewAllTile("Your channels, now and next", "all-onnow", action, "Guide") :
      viewAllTile(homeTitles[kind], "all-" + kind, action);

    // A horizontal shelf. Left/Right move between siblings; Up/Down are resolved
    // by the shelf column so the focused shelf can stay on a fixed line.
    function rail(parent, title, key, options) {
      const section = el("section", "lib-shelf lib-rail");
      section.dataset.navRow = "";
      const header = el("div", "lib-section-head");
      header.appendChild(el("h2", "", title));
      if (options && options.count) header.appendChild(el("span", "lib-rail-count", options.count));
      const body = el("div", "lib-rail-body");
      section.append(header, body);
      parent.appendChild(section);
      if (!options || !options.lazy) section.tvAwake = true;
      function fill(rows, make, more) {
        const focused = body.contains(document.activeElement) && document.activeElement.dataset.libKey;
        body.textContent = "";
        if (!rows.length) return message(body, (options && options.empty) || "No titles in this category.");
        const track = el("div", "lib-track");
        track.dataset.scroll = "x";
        track.dataset.scrollMode = "transform";
        track.dataset.scrollKey = "rail/" + key;
        const fragment = document.createDocumentFragment();
        rows.forEach((item, index) => fragment.appendChild(make(item, index)));
        if (more) fragment.appendChild(more);
        track.appendChild(fragment);
        body.appendChild(track);
        if (window.TVFocus) window.TVFocus.row(track, {edge: direction => direction[0] < 0 ?
          (options && options.exitLeft && options.exitLeft()) || window.TVFocus.exitLeft() : null});
        // Cards share one width per shelf, so the cards in view follow from the offset.
        let lastOffset = 0;
        const near = () => {
          if (!section.tvAwake) return;
          const first = track.firstElementChild, step = first ? first.offsetWidth + (parseFloat(getComputedStyle(track).columnGap) || 0) : 0;
          if (!step) { wake(track.querySelectorAll("img[data-src]")); return; }
          const offset = track.tvOffset || 0, view = body.clientWidth || window.innerWidth;
          if (artwork) {
            const start = Math.max(0, Math.floor((offset - first.offsetLeft) / step));
            const end = Math.min(track.children.length, Math.ceil((offset + view - first.offsetLeft) / step));
            const cards = Array.prototype.slice.call(track.children, start, end);
            cards.push(track.children[offset < lastOffset ? start - 1 : end]);
            lastOffset = offset;
            artwork.setWindow(track, cards, first.offsetWidth, end - start);
          }
          const from = Math.max(0, Math.floor(offset / step) - 2), to = Math.ceil((offset + view * 1.5) / step) + 2;
          wake(Array.from(track.children).slice(from, to).map(node => node.querySelector("img[data-src]")).filter(Boolean));
        };
        let artworkFrame = 0;
        track.addEventListener("tvscroll", () => {
          if (!artworkFrame) artworkFrame = requestAnimationFrame(() => {
            artworkFrame = 0;
            if (track.isConnected) near();
          });
        });
        section.tvWake = () => { section.tvAwake = true; near(); };
        if (section.tvAwake || !options || !options.lazy) section.tvWake();
        if (focused) {
          const target = Array.from(track.children).find(node => node.dataset.libKey === focused);
          focusNode(target || track.firstElementChild);
        }
        return track;
      }
      return {section, body, fill};
    }

    // Shelves stacked under a stage: Up/Down jump between shelves, landing on
    // the shelf's remembered card or the one under the current column.
    function railColumn(column, exitDown) {
      column.tvNavigate = (direction, active) => {
        if (direction[1] === 0) return null;
        const current = active.closest("[data-nav-row]");
        if (!current || current.parentElement !== column) return null;
        for (let next = direction[1] > 0 ? current.nextElementSibling : current.previousElementSibling; next;
          next = direction[1] > 0 ? next.nextElementSibling : next.previousElementSibling) {
          if (!next.matches("[data-nav-row]") || next.hidden) continue;
          const track = next.querySelector(".lib-track");
          const last = track && track.tvLast;
          if (last && track.contains(last) && last.isConnected) return last;
          const controls = Array.from(next.querySelectorAll('button:enabled,[tabindex="0"]'));
          if (!controls.length) continue;
          const origin = active.getBoundingClientRect();
          const x = origin.left + origin.width / 2;
          let best = controls[0], score = Infinity;
          for (const node of controls) {
            const box = node.getBoundingClientRect();
            if (box.right < 0 || box.left > window.innerWidth) continue;
            const value = Math.abs(box.left + box.width / 2 - x);
            if (value < score) { best = node; score = value; }
          }
          return best;
        }
        return direction[1] > 0 ? (exitDown?.() || window.TVFocus?.exitDown?.() || true) : null;
      };
      return column;
    }

    // The focused title lights the top of Home: its artwork crossfades in behind
    // the copy once focus settles, and dwelling fetches the plot and backdrop.
    // One eyebrow line (daypart · kind), one headline line, one metadata line; actions sit under
    // the metadata as on Details. `greeting()` is true while Home still holds its arrival focus.
    function stage(host, greeting = () => false) {
      const section = el("section", "lib-stage");
      section.setAttribute("aria-live", "polite");
      const layers = [el("div", "lib-stage-art"), el("div", "lib-stage-art")];
      const copy = el("div", "lib-stage-copy");
      const head = el("p", "lib-stage-head");
      const kind = el("span", "lib-stage-kind"), title = el("h2", "lib-stage-title");
      title.dir = "auto";
      const meta = el("p", "lib-stage-meta"), plot = el("p", "lib-stage-plot");
      plot.dir = "auto";
      // A channel's programme runs as a thin bar under its metadata line.
      const airBar = el("span", "lib-stage-airing");
      airBar.setAttribute("aria-hidden", "true");
      airBar.appendChild(el("span"));
      airBar.hidden = true;
      let stageDetails, stageReachable = true, daypart = null, dayLabel = null;
      const options = button("Options", "stage-options", () => stageDetails ? stageDetails() : recommendationOptions(current, options), "lib-chip lib-stage-options");
      options.hidden = true;
      options.tvNavigate = direction => direction[0] < 0 ? window.TVFocus?.exitLeft() : null;
      const actions = el("div", "lib-stage-actions");
      actions.appendChild(options);
      actions.hidden = true;
      head.appendChild(kind);
      copy.append(head, title, meta, airBar, actions, plot);
      section.append(layers[0], layers[1], el("div", "lib-stage-scrim"), copy);
      host.appendChild(section);
      let front = 0, current = null, textTimer = 0, artTimer = 0, infoTimer = 0, token = 0;

      // Home by time of day (daypart.js) leads the eyebrow. On arrival it also says why the
      // rows were arranged; once the viewer moves it is just the day and part of day.
      function setDaypart(plan) {
        daypart = plan;
        if (!dayLabel) {
          dayLabel = el("span", "lib-stage-daypart");
          head.insertBefore(dayLabel, kind);
        }
        eyebrow();
      }
      function eyebrow(text = kind.textContent) {
        const why = !!daypart?.lead && greeting();
        if (dayLabel) dayLabel.textContent = why ? window.TVDaypart.line(daypart) : daypart.label;
        kind.textContent = text;
        kind.hidden = !text || why;
      }

      function liveMeta(item, onAir) {
        const display = presentation(item);
        meta.textContent = "";
        if (onAir) {
          meta.appendChild(el("span", "ui-badge is-live lib-stage-live", "LIVE"));
          const name = el("span", "", onAir.title);
          name.dir = "auto";
          meta.appendChild(name);
          const left = minutes((onAir.end - Date.now()) / 1000);
          if (left) meta.appendChild(el("span", "", left + " left"));
          airBar.firstChild.style.transform = "scaleX(" + Math.min(1, Math.max(0, (Date.now() - onAir.start) / (onAir.end - onAir.start))).toFixed(3) + ")";
        }
        airBar.hidden = !onAir;
        if (display.edition) meta.appendChild(el("span", "", display.edition));
      }
      function livePlot(next) {
        plot.textContent = next ? window.TVFormat.meta("Next", clockText(next.start), next.title) : "";
        plot.hidden = !next;
      }

      function describe(item) {
        const display = presentation(item, item.kind === "episode" ? item.seriesTitle : null);
        // A recommendation says why it is here; otherwise name the kind.
        const reason = item.isContinuation && item.kind === "episode" ? "" : item.reason;
        eyebrow(reason || (item.kind === "episode" ? [names.series, episodeLabel(item)].filter(Boolean).join(" · ") :
          item.kind === "live" ? names.live : names[item.kind] || ""));
        kind.classList.toggle("is-reason", !!reason);
        title.textContent = display.title;
        // Display size holds one line; a longer title steps down a size instead of wrapping.
        title.classList.toggle("is-long", display.title.length > 18);
        if (item.kind === "live") {
          const known = item.programme ? {now: item.programme, next: item.nextProgramme} : knownAiring(item);
          liveMeta(item, known?.now);
          livePlot(known?.next);
          return;
        }
        airBar.hidden = true;
        const progress = store.progress(item);
        meta.textContent = "";
        // The one metadata line: year · running time · genres · copy; progress is its own state.
        const line = window.TVFormat.meta(display.year, item.duration > 0 && minutes(item.duration / 1000),
          window.TVFormat.genres(item.genre), display.edition);
        const status = progressLabel(progress, item);
        const star = ratingNode(item);       // one rating, with its source
        if (star) meta.appendChild(star);
        if (line) meta.appendChild(el("span", "", line));
        if (status) meta.appendChild(el("span", "", status));
        plot.textContent = item.plot || "";
        plot.hidden = !item.plot;
      }

      function paint(item) {
        rememberBackdrop(item);
        const url = item.backdrop || item.image;
        const live = item.kind === "live";
        const next = layers[1 - front], previous = layers[front];
        const mine = ++token;
        next.textContent = "";
        next.classList.toggle("is-logo", live && !item.backdrop);
        if (!url || !/^https?:\/\//i.test(url)) {
          previous.classList.remove("is-on");
          return;
        }
        const img = el("img");
        img.alt = "";
        img.decoding = "async";
        img.referrerPolicy = "no-referrer";
        img.onload = () => {
          if (mine !== token) return;
          next.classList.add("is-on");
          previous.classList.remove("is-on");
          front = 1 - front;
        };
        img.onerror = () => { if (mine === token) previous.classList.remove("is-on"); };
        img.src = sized(url, 780);
        next.appendChild(img);
      }

      function show(item, detailsAction, reachable = true) {
        const canFocusStage = reachable !== false;
        if (!item || item === current && detailsAction === stageDetails && canFocusStage === stageReachable) return;
        current = item;
        stageDetails = detailsAction;
        stageReachable = canFocusStage;
        const hasAction = !!stageDetails || (!!activity && !!item.allowedActions?.length);
        options.hidden = actions.hidden = !hasAction;
        options.tabIndex = canFocusStage ? 0 : -1;
        // On the first Home rail, Up reaches the stage button; lower rails use Hold OK.
        const label = stageDetails ? "More info" : "Options";
        options.textContent = canFocusStage ? label : label + " · Hold OK";
        clearTimeout(textTimer);
        clearTimeout(artTimer);
        clearTimeout(infoTimer);
        textTimer = setTimeout(() => describe(item), window.TVFocus && document.documentElement.classList.contains("tv-fast") ? 120 : 0);
        // Decoding and rasterizing a backdrop is the costliest thing a focus move can
        // trigger on the TV; skip titles the viewer is only passing over.
        artTimer = setTimeout(() => { if (current === item) paint(item); }, 420);
        if (item.kind === "live" && !item.programme) {
          infoTimer = setTimeout(async () => {
            try {
              const programs = await guide(item);
              if (current !== item) return;
              const now = Date.now();
              const onAir = programs.find(p => p.start <= now && p.end > now);
              const next = programs.find(p => p.start > now);
              liveMeta(item, onAir);
              livePlot(next);
            } catch (_) { /* The channel name stays on the stage. */ }
          }, 450);
        } else if ((item.kind === "movie" || item.kind === "series") && (!item.plot || !item.backdrop ||
            (item.kind === "series" && !/\p{Script=Latin}/u.test(presentation(item).title) && !nameAsked(item)))) {
          infoTimer = setTimeout(async () => {
            try {
              const data = await info(item);
              if (current !== item) return;
              const extra = item.kind === "series" ? data.item : data;
              const merged = withProviderDetails(item, extra);
              describe(merged);
              if (extra.backdrop && extra.backdrop !== item.backdrop) paint(merged);
            } catch (_) { /* The list artwork and title stay on the stage. */ }
          }, 700);
        }
      }
      cleanups.push(() => { clearTimeout(textTimer); clearTimeout(artTimer); clearTimeout(infoTimer); token++; });
      return {show, setDaypart};
    }

    // The device library's ambient screen (V78): titles with a backdrop from Continue watching,
    // Favorites and what the viewer lingered on in Home's stage. Nothing extra is read for it.
    const ambientSeen = [];
    function rememberBackdrop(item) {
      if ((item?.kind !== "movie" && item?.kind !== "series") || !/^https?:\/\//i.test(item.backdrop || "")) return;
      const at = ambientSeen.findIndex(seen => identity(seen) === identity(item));
      if (at >= 0) ambientSeen.splice(at, 1);
      ambientSeen.unshift({...plain(item), backdrop: item.backdrop, plot: item.plot, reason: "From your library"});
      if (ambientSeen.length > 24) ambientSeen.pop();
    }
    function ambientItems() {
      const art = item => /^https?:\/\//i.test(item.backdrop || "");
      const mark = (rows, reason) => rows.filter(art).map(item => ({...item, reason}));
      return [...mark(localItems("continue"), names.continue), ...mark(localItems("favorites"), "In your favorites"), ...ambientSeen];
    }

    function localItems(kind) {
      if (kind !== "continue") return store.favorites().filter(visibleToViewer).map(plain);
      const series = new Set();
      return store.continuing().filter(item => {
        const progress = store.progress(item);
        if (!visibleToViewer(item) || progress?.completed || (profileFeed && item.continuationType !== "NEXT" && !progress?.position)) return false;
        if (item.kind !== "episode" || !item.seriesId) return true;
        if (series.has(item.seriesId)) return false;
        series.add(item.seriesId);
        return true;
      }).map(plain);
    }

    // Only coarse outcomes survive for the life of this search frame. No query/keystroke telemetry.
    function searchOutcome(frame, outcome) {
      if (frame.outcome === outcome) return;
      frame.outcome = outcome;
      const history = frame.outcomes || (frame.outcomes = []);
      history.push(outcome);
      if (history.length > 12) history.shift();
      if (activeView?.frame === frame) root.dataset.searchOutcome = outcome;
    }
    // Recent searches: a signed-in viewer's account keeps them for every device; a device
    // viewer's stay on this TV (state.js), per provider.
    function searchHistory() {
      if (profileFeed) return profileFeed;
      if (!store?.recentSearches) return null;
      return {recentSearches: async () => store.recentSearches(), rememberSearch: async query => store.rememberSearch(query),
        clearSearchHistory: async () => store.clearSearchHistory()};
    }
    function rememberQuery(frame) {
      const query = (frame.query || "").trim(), history = searchHistory();
      if (!query || !history?.rememberSearch || frame.remembered === query) return;
      frame.remembered = query;
      const ticket = frame.historyTicket = {};
      Promise.resolve(history.rememberSearch(query)).then(saved => {
        if (saved === false && frame.historyTicket === ticket) frame.remembered = "";
      });
    }
    function activateSearch(frame, item) {
      searchOutcome(frame, "selected");
      rememberQuery(frame);
      const media = linked(item);
      const interaction = media?.catalogId && activity?.details(media, null, true);
      commitSearch(frame);
      frame.selectedVisit = finishSearch(frame,"selected",media,interaction);
      if (frame.selectedVisit) frame.selectedVisit = {...frame.selectedVisit, interaction};
      return frame.selectedVisit;
    }
    function details(item, episodes, channels, {playWhenReady = false, selectedSearch = false, selection} = {}) {
      if (item.recentRef) return resolveSelection(item, channel => details(channel, episodes, channels, {playWhenReady, selectedSearch, selection}));
      selectionRevision++;
      const previous = stack[stack.length - 1];
      item = linked(item);
      if (!item) return;
      if (previous?.type === "detail" && identity(previous.item) === identity(item)) return;
      const origin = item.recommendation ? item : originFor(item, previous && previous.origin);
      const link = selectedSearch ? selection : document.activeElement?.tvVisit;
      const interaction = selectedSearch ? selection?.interaction : activity && item.catalogId && activity.details(item, origin || item, false);
      const visit = link && (!link.media || link.media === item.catalogId) ? link : viewing?.visit();
      leavingDetail(previous,"related");
      push({type:"detail", item, episodes, channels, origin, playWhenReady,
        detailVisit:visit && interaction && {...visit, interaction, at:Date.now()}});
    }

    function continuingSections(sections, local) {
      const remote = sections.find(row => row.continuation);
      if (!remote) return local;
      const keyOf = item => item.kind === "episode" && item.seriesId ? "series:" + item.seriesId : identity(item);
      const localByKey = new Map(local.map(item => [keyOf(item), item]));
      const items = [], seen = new Set();
      for (const item of remote.items) {
        const key = keyOf(item);
        if (seen.has(key) || !visibleToViewer(item)) continue;
        seen.add(key);
        const onDevice = localByKey.get(key);
        localByKey.delete(key);
        if (onDevice && identity(item) !== identity(onDevice)) {
          const progress = store.progress(onDevice);
          const localAt = onDevice.localContinuationAt || progress?.playedAt || 0;
          const serverAt = item.continuationAt;
          // A newer checkpoint on an earlier episode may be a replay or a late sync.
          const later = Number.isInteger(onDevice.season) && Number.isInteger(onDevice.number) &&
            (onDevice.season > item.season || onDevice.season === item.season && onDevice.number > item.number);
          if (serverAt && localAt > serverAt && !progress?.completed && visibleToViewer(onDevice) &&
              (item.continuationType !== "NEXT" || later)) {
            items.push(onDevice);
            continue;
          }
        }
        const latest = store.progress(item);
        if (!latest?.completed && (!item.accountProgress || item.continuationType === "NEXT" || latest?.position > 0)) {
          items.push(item);
        }
      }
      return items.concat(Array.from(localByKey.values()).filter(visibleToViewer));
    }

    function loadHome(view, status, apply, quiet = false, onFailure) {
      if (!profileFeed) return;
      async function load() {
        if (!quiet) loading(status, "Loading your profile…");
        try {
          const sections = await profileFeed.home();
          if (!view.current()) return;
          status.textContent = "";
          apply(sections);
        } catch (error) {
          if (!view.current()) return;
          if (onFailure) onFailure(error);
          if (!quiet) message(status, "Couldn’t load your profile’s Home feed.", onFailure ? homeRead : load);
        }
      }
      return load();
    }

    function cardKey(shelf) {
      return item => shelf + "/" + identity(item);
    }

    function cardColumns(rows) {
      const wide = rows.length && rows.every(item => item.kind === "live" || item.kind === "episode");
      return {cols: wide ? 4 : 6, className: wide ? "lib-grid lib-grid-wide" : "lib-grid"};
    }

    // Favorites group by kind, each kind in its own card shape (channels landscape, films and
    // shows as posters); a single kind needs no group heading.
    const favoriteKinds = [["live", "Channels"], ["movie", "Movies"], ["series", "Series"]];
    const favoriteKind = item => item.kind === "live" || item.kind === "movie" ? item.kind : "series";
    function favoriteGroups(rows) {
      return favoriteKinds.map(([kind, title]) => ({kind, title, rows: rows.filter(item => favoriteKind(item) === kind)}))
        .filter(group => group.rows.length);
    }

    // An empty page says what belongs here and offers one way to fill it (the shared state, D8),
    // so focus lands in the page (and the menu closes) instead of staying on the menu (V11).
    function emptyState(host, {icon, title, text, action, open: go}) {
      releaseGrid(host);
      host.textContent = "";
      const box = el("div", "lib-notice lib-empty");
      if (window.TVUI) box.appendChild(window.TVUI.state({icon, title, text, action: {label: action, onSelect: go, key: "empty-action"}}));
      else {
        const status = el("p", "", title);
        status.setAttribute("role", "status");
        box.append(status, button(action, "empty-action", go));
      }
      host.appendChild(box);
    }
    const emptyCopy = {
      favorites: {icon: "star", title: "No favorites yet", text: "Hold OK on any movie or series to save it here.",
        action: "Browse movies", open: () => open("movie")},
      continue: {icon: "play", title: "Nothing to continue yet", text: "Movies and episodes you start wait here, right where you stopped.",
        action: "Browse movies", open: () => open("movie")}
    };

    function collection(view) {
      const frame = view.frame;
      const head = heading(frame.feed ? frame.feed.title : names[frame.type]);
      const host = el("div");
      root.appendChild(host);
      const empty = frame.type === "continue" ? "Titles you pause will appear here." : "Add a title to Favorites from its details.";
      const contents = () => frame.feed ? frame.feed.items.filter(item => visibleToViewer(item) &&
        (!frame.feed.discovery || discoveryVisible(item))) : localItems(frame.type);
      let items = contents();
      // Removing is one hold away; say so once, beside the page title.
      const hint = frame.type === "favorites" && !frame.feed ? el("p", "lib-page-hint", "Hold OK on a movie or series to remove it") : null;
      if (hint) head.appendChild(hint);
      let groupHosts = [];
      function fill(rows, finished) {
        const focused = host.contains(document.activeElement) && document.activeElement.dataset.libKey;
        const channels = rows.filter(item => item.kind === "live");
        const shelf = frame.feed && frame.feed.shelf || frame.type;
        const make = shape => item => card(item, shelf, channels, undefined, shape);
        for (const old of groupHosts) releaseGrid(old);
        groupHosts = [];
        const groups = frame.type === "favorites" && !frame.feed ? favoriteGroups(rows) : [];
        if (hint) hint.hidden = !rows.length;
        // A signed-in Continue watching waits for its feed before calling itself empty.
        const waiting = !finished && !!profileFeed && frame.type === "continue";
        if (!rows.length && waiting) { releaseGrid(host); host.textContent = ""; }
        else if (!rows.length && emptyCopy[frame.type] && !frame.feed) emptyState(host, emptyCopy[frame.type]);
        else if (groups.length > 1) collectionGroups(host, groups, {shelf, focusKey: focused || frame.focus, make});
        else {
          // Continue watching keeps its order in one landscape shape, so its rows line up.
          const flat = frame.type === "continue" && !frame.feed;
          const layout = flat ? {cols: 4, className: "lib-grid lib-grid-wide"} : cardColumns(rows);
          if (host.querySelector(".lib-collection-group")) host.textContent = "";
          grid(host, rows, {cols: layout.cols, className: layout.className, empty, keyOf: cardKey(shelf),
            focusKey: focused || frame.focus, make: make(flat ? "flat" : undefined)});
        }
        if (focused) {
          const target = Array.from(host.querySelectorAll("button")).find(button => button.dataset.libKey === focused);
          if (target) focusNode(target);
        }
        restore(view, host.querySelector("button") || root.querySelector(".lib-back"), finished);
      }
      // One windowed grid per kind under its heading; Up and Down cross between kinds by column.
      function collectionGroups(host, groups, {shelf, focusKey, make}) {
        releaseGrid(host);
        host.textContent = "";
        const parts = [];
        for (const group of groups) {
          const section = el("section", "lib-collection-group");
          const body = el("div");
          section.append(el("h2", "lib-collection-title", group.title), body);
          host.appendChild(section);
          groupHosts.push(body);
          const wide = group.kind === "live";
          const made = grid(body, group.rows, {cols: wide ? 4 : 6, className: wide ? "lib-grid lib-grid-wide" : "lib-grid",
            keyOf: cardKey(shelf), focusKey, make: make(wide ? "flat" : "tall")});
          const part = {made, count: group.rows.length, cols: wide ? 4 : 6};
          const within = made.box.tvNavigate;
          made.box.tvNavigate = (direction, active) => {
            const result = within(direction, active);
            if (direction[1] === 0 || (result !== true && result !== null)) return result;
            const next = parts[parts.indexOf(part) + direction[1]];
            if (!next) return result;
            const x = active.getBoundingClientRect(), center = x.left + x.width / 2;
            const rowStart = direction[1] > 0 ? 0 : Math.floor((next.count - 1) / next.cols) * next.cols;
            let best = null, score = Infinity;
            for (let i = rowStart; i < Math.min(next.count, rowStart + next.cols); i++) {
              const node = next.made.ensure(i), box = node?.getBoundingClientRect();
              const value = box ? Math.abs(box.left + box.width / 2 - center) : Infinity;
              if (value < score) { best = node; score = value; }
            }
            return best || result;
          };
          parts.push(part);
        }
      }
      fill(items, !profileFeed || frame.type !== "continue");
      if (frame.feed?.discovery && activity?.subscribe) cleanups.push(activity.subscribe(change => {
        if (!change.strong || !view.current()) return;
        const next = contents();
        if (items.length === next.length && items.every((item, i) => item === next[i])) return;
        const focused = document.activeElement, index = items.indexOf(focused.tvItem);
        items = next;
        fill(items, true);
        if (index >= 0 && !focused.isConnected) {
          const neighbor = items[Math.min(index, items.length - 1)];
          const key = neighbor && cardKey(frame.feed.shelf || frame.type)(neighbor);
          focusNode(Array.from(host.querySelectorAll("button")).find(node => node.dataset.libKey === key) || root.querySelector(".lib-back"));
        }
      }));
      // Holding OK on a card here removes it; focus moves to its neighbour of the same kind.
      if (frame.type === "favorites") onSavedChange = () => {
        if (!view.current()) return;
        const focused = document.activeElement, kind = focused.tvItem && favoriteKind(focused.tvItem);
        const index = items.filter(item => favoriteKind(item) === kind).indexOf(focused.tvItem);
        items = contents();
        fill(items, true);
        if (index >= 0 && !focused.isConnected) {
          const same = items.filter(item => favoriteKind(item) === kind);
          const neighbor = same[Math.min(index, same.length - 1)] || items[0];
          const key = neighbor && cardKey(frame.type)(neighbor);
          focusNode(Array.from(host.querySelectorAll("button")).find(node => node.dataset.libKey === key) ||
            host.querySelector("button") || root.querySelector(".lib-back") || window.TVFocus?.exitLeft());
        }
      };
      if (frame.type === "favorites" && store.refreshFavorites) {
        const load = () => refreshSaved().then(changed => {
          if (!view.current() || changed === false) return;
          fill(localItems("favorites"), true);
          if (!document.activeElement || document.activeElement === document.body) {
            focusNode(host.querySelector("button") || root.querySelector(".lib-back") || window.TVFocus?.exitLeft());
          }
        }).catch(() => {
          if (view.current() && !localItems("favorites").length) {
            message(host, "Couldn’t load your profile’s favorites.", load);
            if (!document.activeElement || document.activeElement === document.body) focusNode(host.querySelector("button") || window.TVFocus?.exitLeft());
          }
        });
        load();
      }
      if (profileFeed && frame.type === "continue") {
        const status = el("div");
        root.appendChild(status);
        loadHome(view, status, sections => fill(continuingSections(sections, items), true));
      }
    }

    function workCardKey(item) {
      // A discovery copy and a resumable edition of one work can share a rail.
      return (item.recommendation?.canonical_work_id || "") + "/" + identity(item);
    }

    function rebindCard(node, item, shape) {
      const old = node.tvItem;
      if (node.tvShape !== shape || identity(old) !== identity(item) ||
          node.tvProgress !== JSON.stringify(store.progress(item) || null)) return false;
      const displayFields = ["title", "displayTitle", "image", "year", "providerTitle", "seriesTitle", "season", "number",
        "channelNumber", "catchupDays", "continuationType"];
      if (displayFields.some(field => old[field] !== item[field])) return false;
      if ((editionsOf.get(old)?.length || 1) !== (editionsOf.get(item)?.length || 1)) return false;
      node.tvRebind(item);
      return true;
    }

    function orderRails(order, before, after) {
      // Moving the focused rail's ancestor blurs its card, even within the same column.
      const column = after.parentNode, pivot = order.findIndex(section => section.contains(document.activeElement));
      let next = after;
      for (let i = order.length - 1; i > pivot; i--) {
        if (order[i].nextElementSibling !== next) column.insertBefore(order[i], next);
        next = order[i];
      }
      for (let i = 0; i < pivot; i++) {
        const previous = i ? order[i - 1] : before;
        if (previous.nextElementSibling !== order[i]) column.insertBefore(order[i], previous.nextElementSibling);
      }
    }

    function hideReceipt(className, afterUndo) {
      const bar = el("div", className);
      const undo = button("Undo hide", "undo-hide", () => {
        const hide = activity.lastHide();
        if (hide && activity.undoHide(undo.dataset.eventId)) {
          context.notice?.("Recommendation hide undone.");
          afterUndo?.(hide);
        }
      }, "lib-chip");
      bar.append(el("span", "", "Recommendation hidden"), undo);
      function update() {
        const id = activity?.lastHide?.()?.id || "";
        undo.dataset.eventId = id;
        bar.hidden = !id;
      }
      update();
      return {bar, undo, update};
    }

    function discoveryVisible(item) {
      return item.isContinuation || !activity?.suppressed?.(item);
    }
    function recommendationOptions(item, anchor) {
      if (!item?.allowedActions?.length || !activity || feedbackDialog?.open) return;
      const dialog = document.createElement("dialog");
      dialog.className = "lib-feedback-options";
      dialog.setAttribute("aria-label", "Recommendation options");
      const heading = el("h2", "", presentation(item, item.kind === "episode" ? item.seriesTitle : null).title || item.title);
      heading.dir = "auto";
      dialog.appendChild(heading);
      const choices = [["NOT_INTERESTED", "Hide this recommendation"], ["MORE_LIKE_THIS", "More like this"]];
      for (const [id, label] of choices) if (item.allowedActions.includes(id)) {
        dialog.appendChild(button(label, "option/" + id, () => {
          const neighbor = anchor?.matches?.(".lib-card") ?
            (anchor.nextElementSibling?.matches?.(".lib-card") ? anchor.nextElementSibling :
              anchor.previousElementSibling?.matches?.(".lib-card") ? anchor.previousElementSibling : null) : null;
          dialog.close();
          if (!activity.feedback(item, id.toLowerCase())) return;
          if (id === "MORE_LIKE_THIS") context.notice?.("We'll use this title for future picks.");
          else if (homePatch && (anchor?.dataset.libKey === "stage-options" || (anchor?.matches?.(".lib-card") && !anchor.isConnected))) {
            const next = (neighbor?.isConnected && neighbor) || root.querySelector(".lib-rail:not([hidden]) .lib-card") ||
              root.querySelector(".lib-home-undo:not([hidden]) button");
            if (next) focusNode(next);
            else {
              if (anchor?.dataset.libKey === "stage-options") anchor.hidden = true;
              focusNode(window.TVFocus?.exitLeft());
            }
          }
        }));
      }
      if (anchor?.matches?.(".lib-card")) {
        if (item.kind === "live" && anchor.tvDetails) {
          dialog.appendChild(button("Channel details", "option/details", () => { dialog.close(); anchor.tvDetails(); }));
        } else if (item.kind === "movie" || item.kind === "series") {
          dialog.appendChild(button(savedMatch(item) ? "Remove from Favorites" : "Add to Favorites", "option/favorite", () => {
            dialog.close();
            toggleSaved(anchor);
          }));
        }
      }
      dialog.appendChild(button("Back", "option/back", () => dialog.close()));
      dialog.tvNavigate = (direction, active) => {
        const buttons = Array.from(dialog.querySelectorAll("button"));
        return buttons[buttons.indexOf(active) + direction[1]] || true;
      };
      feedbackDialog = dialog;
      const release = window.TVFocus?.ownDialog(dialog, () => dialog.close());
      dialog.addEventListener("close", () => {
        release?.();
        if (feedbackDialog === dialog) feedbackDialog = null;
        dialog.remove();
        if (document.activeElement === document.body && anchor?.isConnected && !anchor.hidden) focusNode(anchor);
      }, {once: true});
      root.appendChild(dialog);
      dialog.showModal();
    }

    function genreTile(genre, index, select) {
      const node = button("", "genre/" + genre.id, select, "lib-card lib-card-wide lib-genre-tile");
      node.dataset.tone = String(index % 6);
      node.append(el("span", "lib-genre-name", genre.name),
        el("span", "lib-genre-count", genre.count.toLocaleString() + (genre.count === 1 ? " title" : " titles")));
      return node;
    }

    const homeTitles = {episodes:"New episodes of your shows", onnow:"On now on your channels",
      sport:"Live sport today", genres:"Browse by genre"};
    function homeKey(kind, row) {
      if (kind === "genres") return "genre/" + row.id;
      return "home-" + kind + "/" + (row.event ? row.event.key : identity(row.item));
    }
    function homeTile(kind, row, index) {
      if (kind === "genres") {
        const tile = genreTile(row, index, () => openCategory("movie", "@genre:" + row.id));
        tile.tvStage = {title:row.name, reason:"Genre", plot:tile.lastElementChild.textContent};
        return tile;
      }
      const key = homeKey(kind, row);
      if (kind === "sport" || kind === "onnow") {
        const sport = kind === "sport";
        const play = () => sport ? push({type:"sportEvent", section:"sports", event:row.event}) : playSelection(row.item, {channels:row.lineup});
        const tile = button("", key, play, "lib-card lib-card-wide home-text-tile");
        const title = el("strong", "home-tile-title"), meta = el("span", "lib-card-meta");
        const fill = el("span");
        if (sport) tile.append(title, meta);
        else {
          const bar = el("span", "lib-airing");
          bar.appendChild(fill);
          tile.append(meta, title, bar);
          tile.tvPlay = play;
          tile.tvDetails = () => details(row.item, null, row.lineup);
          tile.tvHold = tile.tvDetails; // Hold OK: channel options, as on every channel card.
        }
        tile.tvRebind = next => {
          row = next;
          if (sport) {
            const {event, channel} = row;
            if (event.status === "LIVE") bindMatchPlay(tile, event);
            else tile.tvPlay = null;
            title.textContent = event.title;
            const time = new Date(event.time).toLocaleTimeString(undefined, {hour:"numeric", minute:"2-digit"});
            meta.textContent = [event.status === "LIVE" && "Live", time, channel.title].filter(Boolean).join(" · ");
            tile.tvItem = {id:event.key, title:event.title, reason:names.sports, plot:meta.textContent};
            tile.tvStage = tile.tvItem;
          } else {
            const {programme} = row;
            meta.textContent = row.channel;
            title.textContent = programme.title;
            const fraction = (Date.now() - programme.start) / (programme.end - programme.start);
            fill.style.transform = "scaleX(" + Math.min(1, Math.max(0, fraction)) + ")";
            tile.tvItem = row.item;
            // The stage shows the channel with its programme, progress and what follows.
            tile.tvStage = {...row.item, displayTitle:row.channel, programme, nextProgramme:row.next};
          }
          return true;
        };
        tile.tvRebind(row);
        return tile;
      }
      let {item, queue} = row;
      const count = row.count || 1;
      const play = () => {
        const at = queue.findIndex(episode => episode.id === item.id);
        start(item, {episodes:queue, nextItem:queue[at + 1]});
      };
      const tile = button("", key, play, "lib-card lib-card-wide lib-card-flat home-episode");
      tile.tvPlay = play;
      tile.tvItem = item;
      tile.tvDetails = () => details(item, queue);
      tile.tvHold = () => tile.tvDetails();
      tile.tvRebind = next => {
        const updated = next.item;
        if ((next.count || 1) !== count || ["image", "seriesTitle", "title", "season", "number"].some(field => updated[field] !== item[field])) return false;
        item = tile.tvItem = updated;
        queue = next.queue;
        return true;
      };
      tile.tvStageDetails = () => { focusNode(tile); tile.tvDetails(); };
      tile.addEventListener("contextmenu", e => { e.preventDefault(); tile.tvDetails(); });
      tile.addEventListener("keydown", e => {
        if (["Options", "Menu", "Tools", "ContextMenu"].includes(e.key)) { e.preventDefault(); if (!e.repeat) tile.tvDetails(); }
      });
      const show = presentation(item, item.seriesTitle).title;
      const cover = art(item, show, 420, true);
      cover.appendChild(el("span", "lib-shape-code", episodeLabel(item) + " · New"));
      // A show with several new episodes is one card that starts at the earliest unwatched one.
      tile.append(cover, el("strong", "lib-card-title", show),
        el("span", "lib-card-meta", count > 1 ? count + " new episodes" : episodeName(item, item.seriesTitle)));
      return tile;
    }

    // New episodes grouped by show: shows by their latest release, each show's episodes in order.
    function byShow(rows) {
      const groups = new Map();
      for (const row of rows) {
        const id = row.item.seriesId || row.item.seriesTitle;
        if (!groups.has(id)) groups.set(id, []);
        groups.get(id).push(row);
      }
      return Array.from(groups.values(), list => list.sort((a, b) => (a.item.season - b.item.season) || (a.item.number - b.item.number)));
    }
    function allHomeTiles(view) {
      const {kind, rows} = view.frame;
      heading(homeTitles[kind]);
      const host = el("div");
      root.appendChild(host);
      grid(host, rows, {cols:4, className:"lib-grid lib-grid-wide", empty:"No titles available.",
        focusKey:view.frame.focus, keyOf:row => homeKey(kind, row), make:(row, i) => {
          const tile = homeTile(kind, row, i);
          wake(tile.querySelectorAll("img[data-src]"));
          return tile;
        }});
      restore(view, host.querySelector("button"), true);
    }

    // ---- Home by time of day (opus-living-home, daypart.js). Home lifts at most two rows'
    // slots to the top for the viewer's habit at this daypart; nothing is hidden.

    // The plan for now, when this store counts habits and the viewer keeps it on.
    function homeDaypart() {
      if (!window.TVDaypart || typeof store.daypartHabits !== "function" || store.arrangeHome?.() === false) return null;
      return window.TVDaypart.plan(store.daypartHabits(), new Date());
    }
    // Slots are still empty markers here, so moving them costs no layout and every shelf
    // later lands before its own marker as usual.
    function liftSlots(column, slots, names) {
      const lifted = names.map(name => slots[name]).filter(Boolean).slice(0, 2);
      for (let i = lifted.length - 1; i >= 0; i--) column.insertBefore(lifted[i], column.firstChild);
      return lifted;
    }
    // The marker that opens a slot's group of shelves (they sit between it and the slot).
    function slotBefore(marker) {
      let node = marker.previousElementSibling;
      while (node && !node.classList.contains("lib-rail-slot")) node = node.previousElementSibling;
      return node;
    }
    // On now leads with the channels of the habit (news first on a news morning).
    function leadFirst(rows, plan) {
      if (!plan || !["news", "sport"].includes(plan.lead)) return rows;
      const fits = row => window.TVDaypart.kindOf({...row.item, kind: "live", liveGenre: row.genre || row.item.liveGenre,
        displayTitle: row.channel || row.item.displayTitle}) === plan.lead;
      return rows.filter(fits).concat(rows.filter(row => !fits(row)));
    }

    function observeRails(home) {
      if (viewing) cleanups.push(window.TVViewingContext.watchRails(root,viewing,() => !context.playerOpen?.(),home));
    }
    function home(view) {
      prepareKeypad();
      observeRails(true);
      root.classList.add("lib-mode-home");
      const title = el("h1", "lib-visually-hidden", names.home);
      root.appendChild(title);
      // The stage greets with why Home is arranged until the viewer moves off the first card.
      const spotlight = stage(root, () => !!view.autoFocus && document.activeElement?.dataset.libKey === view.autoFocus);
      const rails = slider("y", "lib-rails", "lib-rails-column");
      const column = railColumn(rails.track, context.exitDown);
      column.dataset.scrollAnchor = "0";
      column.dataset.scrollKey = "home-rails";
      const continueArea = el("div", "lib-rail-slot"), recommendations = el("div", "lib-rail-slot"), status = el("div", "lib-rail-status");
      const recentArea = el("div", "lib-rail-slot");
      column.append(continueArea, recentArea, recommendations, status);
      root.appendChild(rails.clip);
      function onFirstRail(node) {
        const row = node?.closest?.("[data-nav-row]");
        if (!row || row.parentElement !== column) return false;
        for (let prev = row.previousElementSibling; prev; prev = prev.previousElementSibling) {
          if (prev.matches("[data-nav-row]") && !prev.hidden && prev.querySelector(TVFocusSelector)) return false;
        }
        return true;
      }
      function syncStage(node = document.activeElement) {
        if (!column.contains(node)) return;
        const item = node.tvStage || node.tvItem;
        if (item) spotlight.show(item, node.tvStageDetails, onFirstRail(node));
      }
      const moveInRails = column.tvNavigate;
      column.tvNavigate = (direction, active) => {
        const next = moveInRails(direction, active);
        if (!next && direction[1] < 0) {
          syncStage(active);
          const options = root.querySelector(".lib-stage-options:not([hidden])");
          return options || root.querySelector(".lib-home-undo:not([hidden]) button");
        }
        return next;
      };
      let posterTrack = null, leftOrigin = null;
      column.addEventListener("focusin", event => {
        if (view.autoFocus !== event.target.dataset.libKey) view.autoFocus = null;
        const previous = event.relatedTarget;
        if (previous?.previousElementSibling === event.target && previous.parentElement.matches(".lib-track")) {
          if (!leftOrigin) {
            const track = previous.parentElement;
            leftOrigin = {key: previous.dataset.libKey, workKey: previous.dataset.workKey,
              track: track.dataset.scrollKey, offset: track.tvOffset || 0};
          }
        } else leftOrigin = null;
        syncStage(event.target);
        positionPosterRing(event.target);
      });
      column.addEventListener("focusout", event => {
        if (column.contains(event.relatedTarget)) return;
        positionPosterRing(null);
        // Walking left through a Home shelf to reach the menu is an excursion.
        // Right returns to the title (and track position) where the walk began.
        if (leftOrigin && event.relatedTarget?.closest("#navigation") && !event.target.previousElementSibling) {
          view.frame.menuReturn = leftOrigin;
        }
        leftOrigin = null;
      });
      // The ring travels with the track. Its index also follows a feed patch
      // that reorders siblings around a button which keeps DOM focus.
      function positionPosterRing(node) {
        const track = node?.matches(".lib-track > .lib-card-poster") ? node.parentElement : null;
        if (track !== posterTrack) {
          posterTrack?.classList.remove("has-poster-focus");
          track?.classList.add("has-poster-focus");
          posterTrack = track;
        }
        if (track) track.style.setProperty("--poster-focus-index", Array.prototype.indexOf.call(track.children, node));
      }
      // Wake shelves in and just below the visible part of the column.
      let wakeFrame = 0;
      function wakeRails() {
        wakeFrame = 0;
        // A shelf that arrived above the focused one pushed it down the screen: pin the focused
        // row back on its line so the viewer's place doesn't move under them (ui-audit-flow F23).
        const active = document.activeElement;
        if (repin && column.contains(active) && window.TVFocus) window.TVFocus.reveal(active);
        repin = false;
        const offset = column.tvOffset || 0, view = rails.clip.clientHeight || window.innerHeight * .5;
        const nearby = [];
        for (const section of column.querySelectorAll("[data-nav-row]")) {
          if (section.tvAwake || section.hidden || !section.tvWake) continue;
          const top = section.offsetTop;
          if (top < offset + view * 1.6 && top + section.offsetHeight > offset - view * .5) nearby.push(section);
        }
        for (const section of nearby) section.tvWake();
        syncStage();
      }
      // A feed can fill many shelves in one task. Measure their final positions
      // once, after all insertions, before waking any newly visible artwork.
      let repin = false;
      function scheduleWake(filled = false) {
        if (filled === true) repin = true;
        if (!wakeFrame) wakeFrame = requestAnimationFrame(wakeRails);
      }
      column.addEventListener("tvscroll", () => scheduleWake());
      cleanups.push(() => cancelAnimationFrame(wakeFrame));
      // Shelves arrive in any order. Until the viewer moves focus themselves, keep it on
      // the first card of the topmost shelf so it never rests on <body> or a hidden shelf.
      let settled = false, claimed = null;
      let navigationUntil = 0, reorderTimer = 0;
      const settle = () => { settled = true; navigationUntil = Date.now() + 250; };
      document.addEventListener("keydown", settle, true);
      cleanups.push(() => { clearTimeout(reorderTimer); document.removeEventListener("keydown", settle, true); });
      function claim() {
        if (settled || !view.current() || view.frame.focus) return;
        const active = document.activeElement;
        if (active && active !== document.body && !root.contains(active) && active !== view.origin) return;
        // Focus that claim() didn't place (a pointer, a restore) belongs to the viewer.
        if (claimed && root.contains(active) && active !== claimed) { settled = true; return; }
        const first = column.querySelector("[data-nav-row] .lib-track .lib-card");
        if (first && first !== active) {
          claimed = first;
          first.focus({preventScroll: true});
          jump(column, 0);
        } else if (first) claimed = first;
        if (claimed) view.autoFocus = claimed.dataset.libKey;
      }
      // Slots keep shelves in a stable order however the reads finish.
      const kindSlots = {}, extraSlots = {}, extraRails = new Map(), profileSlots = new Map();
      const discoveryArea = el("div", "lib-rail-slot");
      let firstCardReady;
      const firstCard = new Promise(resolve => { firstCardReady = resolve; });
      if (profileFeed) {
        for (const key of Object.keys(homeTitles)) extraSlots[key] = el("div", "lib-rail-slot");
        column.insertBefore(extraSlots.episodes, recommendations);
        column.insertBefore(extraSlots.onnow, recommendations);
        column.append(extraSlots.sport, discoveryArea);
      }
      function profileArea(row) {
        return /^(personalized|recommended_for_you|for_you|because_you_watched)(:|$)/i.test(row.id) ? recommendations : discoveryArea;
      }
      function shelf(kind, items, row) {
        const title = row ? row.title : profileFeed && kind === "favorites" ? "My list" : names[kind];
        const parent = kind === "recent" ? recentArea : row ? profileArea(row) : kind === "continue" ? continueArea : kind === "favorites" ? kindSlots.favorites : kindSlots[kind];
        const target = parent || column;
        const made = rail(target, title, "home-" + kind, {lazy: true});
        // Shelves inside slots are flattened so the column handler sees siblings.
        if (target !== column) {
          column.insertBefore(made.section, target);
        }
        let track, channels;
        const lineup = () => channels;
        const more = () => viewAllTile(title, "all-" + kind, () => row ? push({type: "feed", section: "home", feed: {...row, discovery: kind !== "recent"}}) :
          push({type: kind, section: kind}));
        // A provider row samples a whole section and a profile row has its own page, so both always
        // offer it; Continue, Favorites and Recent offer "View all" only when cut short (C12).
        const moreWanted = (rows, head) => rows.length > head.length || (!row && kinds.includes(kind)) || kind.startsWith("profile-");
        function fill(rows, latest) {
          if (latest) {
            row = latest;
            made.section.querySelector("h2").textContent = row.title;
          }
          channels = kind === "live" ? rows : (row || kind === "favorites") ? rows.filter(item => item.kind === "live") : null;
          const head = rows.slice(0, profileFeed ? 20 : railSize);
          const wideRows = head.filter(entry => entry.kind === "live" || entry.kind === "episode").length;
          const shape = profileFeed && (row || kind === "favorites" || kind === "continue") ? (kind === "continue" ? "flat" : "tall") : wideRows && wideRows < head.length ? (kind === "continue" ? "flat" : "tall") : undefined;
          const make = item => card(item, "home-" + kind, lineup, true, shape, !!row && kind !== "recent");
          const rebind = (node, item) => {
            if (!rebindCard(node, item, shape)) return false;
            if (node === document.activeElement) syncStage(node);
            return true;
          };
          const previous = exposureObserver && track ? Array.from(track.children) : [];
          const hadFocus = made.body.contains(document.activeElement);
          made.section.hidden = !head.length;
          if (!head.length) {
            made.body.textContent = "";
            track = null;
          } else if (track?.isConnected && track.classList.contains("lib-track")) {
            TVStartup.reconcileTrack(track, head, make, focusNode, workCardKey, row || !kinds.includes(kind) ? rebind : undefined);
            syncMoreTile(track, moreWanted(rows, head), more);
            if (track.contains(document.activeElement)) positionPosterRing(document.activeElement);
            if (made.section.tvWake && made.section.tvAwake) made.section.tvWake();
          } else {
            track = made.fill(head, make, moreWanted(rows, head) ? more() : null);
          }
          for (const node of previous) if (!node.isConnected) exposureObserver.unobserve(node);
          if (!head.length && hadFocus) focusNode(column.querySelector(".lib-track .lib-card") || window.TVFocus?.exitLeft());
          if (head.length) firstCardReady();
          claim();
          scheduleWake(true);
        }
        if (items) fill(items);
        return {body: made.body, section: made.section, fill};
      }
      for (const kind of ["favorites"].concat(kinds)) {
        kindSlots[kind] = el("div", "lib-rail-slot");
        column.appendChild(kindSlots[kind]);
      }
      if (profileFeed) {
        column.insertBefore(extraSlots.genres, kindSlots.live);
        column.insertBefore(recentArea, kindSlots.live);
      }
      // Status stays last so loading notes never sit between shelves.
      column.appendChild(status);
      // Home by time of day: lift slots before any shelf exists, then open the column with
      // a marker so every group has one before it (patch() orders groups between markers).
      const daypart = homeDaypart();
      if (daypart?.lift.length) {
        liftSlots(column, {continue: continueArea, recent: recentArea, favorites: kindSlots.favorites,
          live: kindSlots.live, movie: kindSlots.movie, series: kindSlots.series,
          ...(profileFeed ? {recommendations, discovery: discoveryArea, episodes: extraSlots.episodes,
            onnow: extraSlots.onnow, sport: extraSlots.sport, genres: extraSlots.genres} : {})}, daypart.lift);
      }
      column.prepend(el("div", "lib-rail-slot"));
      // The stage's eyebrow opens with the daypart, and the habit when Home was arranged for it.
      if (daypart) spotlight.setDaypart(daypart);

      const recentItems = store.recentChannels?.().filter(visibleToViewer) || [];
      let recentSlot = recentItems.length ? shelf("recent", recentItems, {title:"Recent channels", items:recentItems}) : null;
      const local = localItems("continue"), favorites = localItems("favorites");
      let continueSlot = local.length ? shelf("continue", local) : null;
      let favoriteSlot = favorites.length ? shelf("favorites", favorites) : null;
      function refillFavorites() {
        if (!view.current()) return;
        const rows = localItems("favorites");
        if (favoriteSlot) favoriteSlot.fill(rows);
        else if (rows.length) favoriteSlot = shelf("favorites", rows);
      }
      const favoritesReady = store.refreshFavorites && refreshSaved().then(refillFavorites).catch(() => {});
      // A signed-in Home refills from the activity receipt (patch); a device Home here.
      if (!activity) onSavedChange = refillFavorites;
      const receipt = hideReceipt("lib-home-undo", () => {
        if (receipt.bar.contains(document.activeElement) || document.activeElement === document.body) {
          focusNode(column.querySelector(".lib-rail:not([hidden]) .lib-card") || window.TVFocus?.exitLeft());
        }
      });
      receipt.bar.tvNavigate = direction => {
        if (direction[0] < 0) return window.TVFocus?.exitLeft();
        if (direction[1] > 0) return column.querySelector(".lib-rail:not([hidden]) .lib-card") || true;
        return true;
      };
      root.appendChild(receipt.bar);
      let lastSections = [], applied = false, updateExtras;
      function patch(freshFeed = false) {
        if (!view.current()) return;
        receipt.update();
        const recent = store.recentChannels?.().filter(visibleToViewer) || [];
        const recentRow = {title: "Recent channels", items: recent};
        if (recentSlot) recentSlot.fill(recent, recentRow);
        else if (recent.length) recentSlot = shelf("recent", recent, recentRow);
        const resumed = continuingSections(lastSections, localItems("continue"));
        if (continueSlot) continueSlot.fill(resumed);
        else if (resumed.length) continueSlot = shelf("continue", resumed);
        const savedRows = localItems("favorites");
        if (favoriteSlot) favoriteSlot.fill(savedRows);
        else if (savedRows.length) favoriteSlot = shelf("favorites", savedRows);
        const seen = new Set();
        for (const row of lastSections) {
          if (row.continuation) continue;
          const items = row.items.filter(item => visibleToViewer(item) && discoveryVisible(item));
          let slot = profileSlots.get(row.id);
          if (slot) slot.fill(items, row);
          else if (items.length) {
            slot = shelf("profile-" + row.id, items, row);
            profileSlots.set(row.id, slot);
          }
          seen.add(row.id);
        }
        for (const [id, slot] of profileSlots) if (!seen.has(id)) {
          const focused = slot.section.contains(document.activeElement);
          if (exposureObserver) for (const card of slot.section.querySelectorAll(".lib-card")) exposureObserver.unobserve(card);
          slot.section.remove();
          profileSlots.delete(id);
          if (focused) focusNode(column.querySelector(".lib-rail:not([hidden]) .lib-card") || receipt.undo);
        }
        for (const after of [recommendations, discoveryArea]) {
          const order = lastSections.filter(row => profileArea(row) === after).map(row => profileSlots.get(row.id)?.section).filter(Boolean);
          orderRails(order, slotBefore(after), after);
        }
        updateExtras?.(freshFeed);
        restore(view, root.querySelector(".lib-card"), false);
        syncStage();
      }
      let revisit = 0, retryAt = 0, backoff = 0;
      function revisitAfter(ms) {
        clearTimeout(revisit);
        revisit = setTimeout(() => { if (homeVisible()) homeRead(); }, Math.max(0, ms));
      }
      function readFailed(error) {
        backoff = Math.min(300000, backoff ? 2 * backoff : 2000);
        retryAt = Math.max(Date.now() + backoff, error.retryAt || 0);
        revisitAfter(retryAt - Date.now());
      }
      function applyHome(sections) {
        if (profileFeed.homeIsCurrent && !profileFeed.homeIsCurrent(sections)) return;
        if (applied && Date.now() < navigationUntil && sections !== lastSections) {
          clearTimeout(reorderTimer);
          reorderTimer = setTimeout(() => { if (view.current()) applyHome(sections); }, navigationUntil - Date.now());
          return;
        }
        backoff = retryAt = 0;
        const meta = profileFeed.homeMetadata?.();
        const expiry = Date.parse(meta?.expiresAt);
        const remaining = Number.isFinite(expiry) ? expiry - Date.now() : 30 * 60000;
        revisitAfter(meta?.stale ? 60000 : Math.max(60000, Math.min(30 * 60000, remaining)));
        activity?.confirmHome?.(sections);
        if (sections === lastSections && applied) return;
        lastSections = sections;
        applied = true;
        if (homeVisible()) patch(true);
      }
      if (profileFeed) {
        homePatch = patch;
        homeRead = () => Date.now() >= retryAt ? loadHome(view, status, applyHome, applied, readFailed) : undefined;
      }
      const personalized = homeRead?.();
      const returned = () => { if (homeVisible()) homeRead(); };
      document.addEventListener("visibilitychange", returned);
      cleanups.push(() => { clearTimeout(revisit); document.removeEventListener("visibilitychange", returned); });
      const sources = kinds.map(kind => {
        const slot = shelf(kind);
        let warning;
        async function load() {
          if (warning) { warning.remove(); warning = null; }
          if (!slot.body.querySelector(".lib-track")) loading(slot.body, "Loading " + names[kind] + "…");
          try {
            const groups = await categories(kind);
            if (!view.current()) return;
            const category = groups.length ? groups[0].id : null;
            // Oversized categories can reopen from a bounded on-device shelf.
            // Never cache that sample as a complete browse or search result.
            const preview = (_, sample) => {
              if (!sample || !view.current()) return;
              const visible = sample.filter(visibleToViewer);
              if (!visible.length) return;
              const first = !slot.body.querySelector(".lib-track");
              slot.fill(visible);
              if (first) return TVStartup.afterPaint();
            };
            const rows = category && provider.shelf ?
              (await provider.shelf(kind, category, preview)).filter(visibleToViewer) : await listing(kind, category, view.current);
            if (view.current()) {
              slot.fill(rows);
              if (provider.rememberHead) provider.rememberHead(kind, rows);
            }
          } catch (err) {
            if (!view.current()) return;
            const denied = err.status === 401 || err.status === 403;
            if (denied && provider.rememberHead) provider.rememberHead(kind, []);
            if (!denied && slot.body.querySelector(".lib-track")) {
              warning = el("div");
              slot.body.appendChild(warning);
            }
            const hadFocus = slot.body.contains(document.activeElement);
            message(warning || slot.body, "Couldn’t load " + names[kind] + ".", load);
            if (denied && hadFocus) focusNode(slot.body.querySelector("button"));
          }
          restore(view, null, false);
        }
        return {kind, slot, load};
      });
      restore(view, root.querySelector(".lib-card") || root.querySelector(".lib-text-button"), false);
      // Saved shelf heads paint first; the topmost shelf keeps focus until the viewer acts.
      const hydrated = TVStartup.loadShelves(sources, provider.homeHeads?.(), visibleToViewer, view.current, () => {
        restore(view, null, false);
      });
      const baseReady = Promise.allSettled([personalized, hydrated]);
      const restoreExtra = /^(?:home-(?:episodes|onnow|sport)\/|genre\/|all-(?:episodes|onnow|sport|genres)$)/.test(view.frame.focus || "");
      baseReady.then(() => restore(view, root.querySelector(".lib-card, .lib-notice button"), !restoreExtra));
      if (!profileFeed) return;

      function publish(kind, rows) {
        if (!view.current()) return;
        let slot = extraRails.get(kind);
        if (!rows.length && !slot) return;
        if (!slot) {
          slot = rail(column, homeTitles[kind], "home-" + kind, {lazy:true});
          column.insertBefore(slot.section, extraSlots[kind]);
          extraRails.set(kind, slot);
        }
        const focused = slot.section.contains(document.activeElement);
        slot.section.hidden = !rows.length;
        slot.rows = rows;
        if (!rows.length) {
          slot.body.replaceChildren();
          slot.section.tvWake = null;
          if (focused) focusNode(column.querySelector(".lib-rail:not([hidden]) .lib-card"));
          return;
        }
        // New episodes: one card per show on the row, every episode in order under View all (C13).
        const shows = kind === "episodes" ? byShow(rows) : null;
        const shown = shows ? shows.map(list => ({...list[0], count:list.length})) : rows;
        slot.allRows = shows ? shows.flat() : rows;
        // Sport and On now open fuller pages (Sports, the Guide); other rows only when cut short (C12).
        const head = shown.slice(0, 20), hasMore = kind === "sport" || kind === "onnow" || rows.length > head.length;
        const track = slot.body.querySelector(".lib-track");
        const more = () => kind === "onnow" ? openGuide(null, slot.rows.map(row => row.item)) :
          kind === "sport" ? push({type:"sports", section:"sports"}) : push({type:"homeMore", kind, rows:slot.allRows});
        if (track && kind !== "genres") {
          const previousMore = track.querySelector(".lib-card-more");
          if (hasMore && !previousMore) track.appendChild(homeMoreTile(kind, more));
          if (!hasMore && previousMore) {
            if (document.activeElement === previousMore) focusNode(previousMore.previousElementSibling);
            previousMore.remove();
          }
          const keyOf = entry => entry.item?.id ?? entry.event?.key ?? entry.id;
          TVStartup.reconcileTrack(track, head, row => homeTile(kind, row), focusNode, keyOf, (tile, row) => tile.tvRebind(row));
          const active = document.activeElement;
          if (focused && track.contains(active)) spotlight.show(active.tvStage || active.tvItem, active.tvStageDetails);
          if (slot.section.tvAwake) slot.section.tvWake?.();
        } else {
          slot.fill(head, (row, i) => homeTile(kind, row, i), hasMore ? homeMoreTile(kind, more) : null);
        }
        claim();
        scheduleWake(true);
        restore(view, null, false);
      }

      async function extras() {
        await TVStartup.afterPaint();
        if (!view.current()) return;
        const api = await TVStartup.homeRows();
        if (!view.current()) return;
        const data = {feed:profileFeed, store, visible:visibleToViewer, current:view.current, seriesEpisodes};
        let episodeKey, validUntil = 0, episodeRead, candidates = [];
        function refreshEpisodes(freshFeed = false) {
          const shows = api.viewerShows(profileFeed, continuingSections(lastSections, localItems("continue")), localItems("favorites"));
          const key = JSON.stringify([new Date().toDateString(), shows.map(show => show.id)]);
          if (freshFeed || key !== episodeKey || Date.now() >= validUntil) {
            if (key !== episodeKey && candidates.length) {
              const ids = new Set(shows.map(show => show.id));
              candidates = candidates.filter(row => ids.has(row.item.seriesId));
              showUnwatched();
            }
            episodeKey = key;
            validUntil = Date.now() + 4 * 3600000;
            const read = episodeRead = api.newEpisodes({...data, shows}).then(rows => {
              if (!view.current() || episodeRead !== read) return;
              candidates = rows;
              showUnwatched();
            }).catch(() => { if (episodeRead === read) validUntil = 0; });
          } else showUnwatched();
          return episodeRead;
        }
        function showUnwatched() {
          const rows = candidates.filter(row => !store.progress(row.item)?.completed);
          const previous = extraRails.get("episodes")?.rows;
          if (!previous || previous.length !== rows.length || previous.some((row, i) => row !== rows[i])) publish("episodes", rows);
        }
        let guideKey, guideRead;
        function refreshGuide(force) {
          const favorites = localItems("favorites");
          const keys = favorites.concat(store.recentChannels?.() || []).filter(item => item.kind === "live" && visibleToViewer(item)).map(item => item.id);
          const key = JSON.stringify([store.lastLiveWatch?.(), keys]);
          if (force || key !== guideKey) {
            guideKey = key;
            const read = guideRead = api.onNow({...data, favorites}).then(rows => {
              if (guideRead === read) publish("onnow", leadFirst(rows, daypart));
            }).catch(() => { if (guideRead === read) guideKey = null; });
          }
          return guideRead;
        }
        // Reread schedules while Home is visible. Stop the timer on navigation.
        let timer;
        cleanups.push(() => clearTimeout(timer));
        async function liveRows() {
          if (!view.current()) return;
          if (homeVisible()) {
            await Promise.allSettled([
              Promise.resolve(favoritesReady).then(() => view.current() && refreshGuide(true)),
              api.sportToday(data).then(rows => publish("sport", rows)),
              updateExtras && refreshEpisodes()
            ]);
          }
          if (view.current()) timer = setTimeout(liveRows, 60000);
        }
        await Promise.allSettled([
          catalogGenres("movie").then(rows => publish("genres", rows)),
          liveRows(),
          Promise.allSettled([personalized, favoritesReady]).then(() => {
            if (!view.current()) return;
            updateExtras = freshFeed => { refreshEpisodes(freshFeed); refreshGuide(false); };
            return refreshEpisodes();
          })
        ]);
      }
      Promise.race([firstCard, baseReady]).then(extras).catch(() => {}).finally(() => {
        if (restoreExtra) restore(view, root.querySelector(".lib-card, .lib-notice button"), true);
        // An earlier shelf may have arrived above the restored row.
        const active = document.activeElement;
        if (view.current() && column.contains(active) && active.dataset.libKey === view.frame.focus) window.TVFocus?.reveal(active);
      });
    }

    // A show's playable catalog episodes in order, shared by Home's New episodes and My Shows.
    function seriesEpisodes(show) {
      return cached(episodeShelfCache, show.id, async () =>
        Array.from((await profileFeed.episodes(show, true)).values()).sort((a,b) => a.season - b.season || a.number - b.number), 12, 4 * 3600000);
    }
    // My Shows' new-episode check (favorites.js scan): a remembered newest episode per show,
    // a catalog read only when the show's listing changed, and the viewer's progress on that
    // episode only when Continue watching doesn't say where they are in the show.
    let episodeMemo;
    function latestEpisode(show) {
      if (episodeMemo === undefined) {
        try { episodeMemo = Saved.summaries(localStorage, "openiptv.tv.saved-episodes.v1/" + profileFeed.scope); }
        catch (_) { episodeMemo = null; }
      }
      const id = identity(show), known = episodeMemo?.get(id, show.addedAt);
      if (known !== undefined) return Promise.resolve(known);
      // Home's New episodes may already hold the list; otherwise read numbers and dates only.
      const shelf = episodeShelfCache.get(show.id);
      const read = shelf && Date.now() < shelf.until ? shelf.value : profileFeed.episodeNumbers ? profileFeed.episodeNumbers(show) : seriesEpisodes(show);
      return read.then(list => {
        const latest = Saved.latestAired(list, Saved.dateKey(Date.now()));
        episodeMemo?.set(id, show.addedAt, latest);
        return latest;
      });
    }
    // One check a minute. A finished check keeps only its time: a view it served must not stay
    // reachable (with its rails) after the viewer leaves it.
    let savedScan = null;
    function scanSavedShows(current, continuing) {
      if (!Saved || !profileFeed?.episodes && !profileFeed?.episodeNumbers) return Promise.resolve(false);
      if (savedScan && Date.now() - savedScan.at < 60000) {
        if (!savedScan.current) return Promise.resolve(false);
        if (savedScan.current()) return savedScan.promise;
      }
      const {rows, place} = savedOf("series", continuing);
      const rotationKey = "openiptv.tv.saved-episodes.v1/" + profileFeed.scope + "#next";
      let offset = 0;
      try { offset = Number(localStorage.getItem(rotationKey)) || 0; } catch (_) { offset = 0; }
      const {shows, next} = Saved.rotation(rows, offset);
      let changed = false;
      const scan = {at: Date.now(), current};
      scan.promise = Saved.scan({shows, frontier: place, savedAt, summary: latestEpisode, current,
        watched: async episode => {
          const ref = {kind: "episode", id: episode.id};
          const local = store.progress(ref);
          if (local && (local.completed || local.position > 0)) return true;
          const remote = profileFeed.progressOf ? await profileFeed.progressOf(ref) : null;
          return !!remote && (remote.completed || remote.position > 0);
        },
        report: (show, latest) => {
          const key = identity(savedMatch(show) || show), before = freshShows.get(key);
          if (latest) freshShows.set(key, latest); else freshShows.delete(key);
          if (JSON.stringify(before || null) !== JSON.stringify(latest)) changed = true;
        }}).then(() => {
        try { localStorage.setItem(rotationKey, String(next)); } catch (_) { /* The next check starts over. */ }
        if (changed && current()) repaintSaved();
        return changed;
      }, () => changed).finally(() => { scan.current = null; });
      savedScan = scan;
      return scan.promise;
    }

    // Categories on the left, the selected category's titles on the right.
    // Dwelling on a category previews it; the grid keeps its own scroll.
    function browse(view) {
      observeRails(false);
      const frame = view.frame;
      root.classList.add("lib-mode-browse");
      let withPreview = frame.type === "live" && context.isPreview && context.isPreview();
      if (withPreview) root.classList.add("lib-has-preview");
      const layout = el("div", "lib-browse");
      const sideSlide = slider("y", "lib-categories", "lib-categories-list");
      const sideClip = sideSlide.clip, side = sideSlide.track;
      sideClip.setAttribute("role", "navigation");
      sideClip.setAttribute("aria-label", names[frame.type] + " categories");
      side.dataset.scrollKey = "categories";
      side.dataset.navMemory = "";
      const paneSlide = slider("y", "lib-browse-main", "lib-browse-scroll");
      const mainPane = paneSlide.track;
      mainPane.dataset.scrollKey = "browse-grid";
      layout.append(sideClip, paneSlide.clip);
      const header = heading(names[frame.type], mainPane);
      const controls = el("div", "lib-controls");
      header.appendChild(controls);
      const host = el("div", "lib-browse-grid");
      mainPane.appendChild(host);
      root.appendChild(layout);
      // V37: plain sort names; "Provider order" was jargon for the list as it comes.
      const sorts = [{id: "provider", name: "Default"}, {id: "title", name: "A–Z"}];
      if (frame.type !== "live") sorts.push({id: "year", name: "Newest"}, {id: "rating", name: "Highest rated"});
      frame.sort = frame.sort || "provider";
      // Signed-in Movies and Series open on Discover, with genres and a server-paged
      // All above the provider's own categories.
      const discovery = (frame.type === "movie" || frame.type === "series") && !!(profileFeed && profileFeed.mediaPage && profileFeed.genres);
      // A category the viewer moved into is the one Movies/Series reopen on (F9).
      if (!discovery) host.addEventListener("focusin", () => rememberCategory(frame.type, frame.category));
      const serverSorts = [{id: "newest", name: "Recently added"}, {id: "rating", name: "Highest rated"}, {id: "name_asc", name: "A–Z"}];
      const special = id => typeof id === "string" && id.charAt(0) === "@";
      let genreList = [], genreRead, leaveDiscover = null, currentGroups = [];
      const sameGenres = (a, b) => a.length === b.length && a.every((row, i) => row.id === b[i].id && row.count === b[i].count);
      function addGenreRail() {
        const column = host.querySelector(".lib-discover");
        if (!column || !genreList.length) return;
        rail(column, "Browse by genre", "discover-genres", {exitLeft: () => side.querySelector('[aria-pressed="true"]')})
          .fill(genreList, (genre, index) => genreTile(genre, index, () => select("@genre:" + genre.id, true)));
      }
      cleanups.push(() => { genreRead?.finish(); leaveDiscover?.(); });
      let previewTimer = 0, request = 0, pendingFocus = false;
      cleanups.push(() => clearTimeout(previewTimer));

      const pager = el("div", "lib-controls dir-page-controls");
      mainPane.appendChild(pager);
      let directory, stopGuide;
      function stopMosaic() { if (stopGuide) stopGuide(); stopGuide = null; }
      cleanups.push(stopMosaic);

      function categoryList(groups) {
        side.textContent = "";
        const fragment = document.createDocumentFragment();
        const entries = [];
        if (frame.type === "live") entries.push({id:"@guide", name:"Guide", action:() => openGuide()},
          {id:"@search", name:"Find channels", action:() => push({type:"search", filter:"live",
            focus:profileFeed?.liveChannels ? "discovery-genre" : "topic/Premier League"})});
        // My Shows / My Movies: every saved title of this kind (the Discover rail's View all).
        const mine = frame.type !== "live" && {id: "@saved", name: savedTitle(frame.type)};
        if (discovery && !directory) {
          entries.push({id: "@discover", name: "Discover"}, mine);
          if (genreList.length) entries.push({label: "Genres"});
          for (const genre of genreList) entries.push({id: "@genre:" + genre.id, name: genre.name});
          entries.push({label: "From your provider"});
        } else if (mine) entries.push(mine);
        if (frame.type === "live") groups = groups.concat({id:"@shopping", name:"Teleshopping channels · " + (store.showShopping?.() ? "On" : "Off"), action() {
          chooseFrom("Show teleshopping channels", [{id:"off", name:"Off"}, {id:"on", name:"On"}], store.showShopping?.() ? "on" : "off", id => {
            store.setShowShopping(id === "on");
            frame.cursors = [];
            frame.tunedId = null;
            frame.focus = "category/@shopping";
            frame.scrolls = {};
          });
        }});
        entries.concat(groups).forEach(group => {
          if (group.label) { fragment.appendChild(el("p", "lib-category-label", group.label)); return; }
          const choice = button(group.name, "category/" + group.id, () => {
            clearTimeout(previewTimer);
            if (group.action) return group.action();
            if (frame.category !== group.id) select(group.id, true);
            else {
              const first = host.querySelector(".lib-card");
              if (first) focusNode(first);
            }
          }, "lib-category");
          choice.setAttribute("aria-pressed", String(group.id === frame.category));
          // "Region · United Kingdom": the kicker steps aside beside the live window's narrow column.
          if (group.kicker) choice.prepend(el("span", "dir-kicker", group.kicker + " · "));
          choice.addEventListener("focus", () => {
            clearTimeout(previewTimer);
            if (!group.explicit && !group.action && group.id !== frame.category) previewTimer = setTimeout(() => select(group.id, false), 450);
          });
          choice.addEventListener("blur", () => clearTimeout(previewTimer));
          if (Number.isFinite(group.count)) choice.appendChild(el("span", "dir-count", group.count.toLocaleString()));
          choice.tvExplicit = !!(group.explicit || group.action);
          choice.tvCategory = group.id;
          fragment.appendChild(choice);
        });
        side.appendChild(fragment);
        // Up/Down walk the list by sibling order; Right enters the grid where it was left.
        side.tvNavigate = (direction, active) => {
          if (direction[0] < 0) return (window.TVFocus && window.TVFocus.exitLeft()) || null;
          if (direction[0] > 0) {
            // Right on an unopened category opens it and moves into its titles once they load.
            if (active.tvCategory !== undefined && active.tvCategory !== frame.category) {
              if (active.tvExplicit) return true;
              clearTimeout(previewTimer);
              select(active.tvCategory, true);
              return true;
            }
            if (pendingFocus) return true;
            const visibleIn = node => Array.from(node.querySelectorAll(".lib-card, button:enabled"))
              .find(el => !el.closest("[hidden]") && (!window.TVFocus || window.TVFocus.focusable(el)));
            const box = host.querySelector(".lib-vgrid");
            if (box) return box.tvLast && box.contains(box.tvLast) && !box.tvLast.closest("[hidden]") ? box.tvLast : visibleIn(box) || true;
            const discover = host.querySelector(".lib-rails-column");
            if (discover && discover.tvLast && discover.contains(discover.tvLast) && !discover.tvLast.closest("[hidden]")) return discover.tvLast;
            return visibleIn(host) || visibleIn(controls) || true;
          }
          let next = active;
          do next = direction[1] > 0 ? next.nextElementSibling : next.previousElementSibling;
          while (next && !next.classList.contains("lib-category"));
          return next || true;
        };
      }

      function select(id, focusGrid) {
        frame.category = id;
        frame.catalogPages = 0;
        frame.tunedId = null;
        frame.cursors = [];
        frame.focus = null;
        side.querySelectorAll(".lib-category").forEach(node =>
          node.setAttribute("aria-pressed", String(node.dataset.libKey === "category/" + id)));
        jump(mainPane, 0);
        // Chosen from a genre tile: bring the column's entry into view too.
        const chosen = side.querySelector('[aria-pressed="true"]');
        if (chosen && !side.contains(document.activeElement)) jump(side, Math.max(0, chosen.offsetTop - sideClip.clientHeight * .3));
        fill(focusGrid);
      }

      function sortControl() {
        controls.textContent = "";
        if (frame.category === "@discover" || frame.category === "@saved") return;
        if (special(frame.category)) {
          frame.serverSort = frame.serverSort || "newest";
          const chosen = serverSorts.find(option => option.id === frame.serverSort) || serverSorts[0];
          controls.appendChild(button("Sort · " + chosen.name, "sort", () => {
            chooseFrom("Sort " + names[frame.type], serverSorts, frame.serverSort, id => {
              frame.serverSort = id;
              frame.catalogPages = 0;
              frame.focus = "sort";
            });
          }, "lib-chip"));
          return;
        }
        if (frame.type === "live" && context.enterNumber) controls.appendChild(
          button("Enter number", "channel-number", context.enterNumber, "lib-chip"));
        const recentItems = frame.type === "live" && store.recentChannels?.().filter(visibleToViewer);
        if (recentItems?.length) controls.appendChild(button("Recent channels", "recent", () =>
          push({type:"feed", section:"live", feed:{title:"Recent channels", items:recentItems}}), "lib-chip"));
        const sort = sorts.find(option => option.id === frame.sort);
        controls.appendChild(button("Sort · " + sort.name, "sort", () => {
          chooseFrom("Sort " + names[frame.type], sorts, frame.sort, id => {
            frame.sort = id;
            frame.cursors = [];
            frame.focus = "sort";
          });
        }, "lib-chip"));
      }

      function pagination(page, made, count, cols) {
        const history = frame.cursors || (frame.cursors = []);
        const turn = forward => {
          if (forward) history.push(page.next); else history.pop();
          frame.focus = null;
          jump(mainPane, 0);
          focusNode(side.querySelector('[aria-pressed="true"]'));
          fill(true);
        };
        if (history.length) pager.appendChild(button("Previous page", "page/previous", () => turn(false), "lib-chip"));
        if (page.next) pager.appendChild(button("Next page", "page/next", () => turn(true), "lib-chip"));
        if (!pager.children.length) return;
        pager.tvNavigate = (dir, active) => {
          if (dir[1] < 0 && made) return made.ensure(count - 1);
          if (dir[0] < 0 && active === pager.firstElementChild) return side.querySelector('[aria-pressed="true"]') || true;
          return null;
        };
        if (made) {
          const move = made.box.tvNavigate;
          const totalRows = Math.ceil(count / Math.max(1, cols));
          made.box.tvNavigate = (dir, active) => {
            const at = Number(active.closest("[data-index]")?.dataset.index);
            if (dir[1] > 0 && Number.isFinite(at) && Math.floor(at / Math.max(1, cols)) >= totalRows - 1) return pager.lastElementChild;
            return move(dir, active);
          };
        }
      }

      async function fill(focusGrid, updatedPage) {
        view.revealLive = null;
        guideCategory = [];
        leaveDiscover?.();
        onSavedChange = null;
        const mine = ++request;
        pendingFocus = !!focusGrid;
        stopMosaic();
        pager.textContent = "";
        pager.tvNavigate = null;
        // Never strand remote focus inside a grid that is about to be replaced.
        if (host.contains(document.activeElement)) focusNode(side.querySelector('[aria-pressed="true"]'));
        loading(host, "Loading titles…");
        if (!directory) sortControl();
        if (frame.category === "@discover") return discover(mine, focusGrid);
        if (frame.category === "@saved") return savedGrid(mine, focusGrid);
        if (special(frame.category)) return paged(mine, focusGrid);
        // A signed-in market category needs the same work title as Search and Home.
        // Keep the device library available on a first-page transport failure.
        if (discovery && frame.category) {
          try { return await paged(mine, focusGrid, frame.category); }
          catch (error) {
            if (!view.current() || mine !== request) return;
            if (error.status === 401 || error.status === 403) return failed(mine, focusGrid);
          }
        }
        try {
          const cursor = frame.cursors?.at(-1);
          // Signed-in Live TV without the directory pages All from the catalog with Previous/Next.
          const order = {provider: "provider_order", title: "name_asc", year: "newest", rating: "rating"};
          const page = directory ? updatedPage || await directory.read(frame.category, cursor, () => view.current() && mine === request) :
            frame.category === "" && frame.type === "live" && profileFeed?.mediaPage ?
              await profileFeed.mediaPage(frame.type, {sort: order[frame.sort] || "provider_order", cursor, limit: 60}) : null;
          const source = page ? page.items : await listing(frame.type, frame.category, view.current);
          if (!view.current() || mine !== request) return;
          const items = directory ? source : page ? source.filter(visibleToViewer) : sorted(frame, source);
          const wide = frame.type === "live";
          if (wide) guideCategory = directory ? items.map(row => row.tune) : items;
          if (wide && !directory && frame.category && !special(frame.category)) lastLiveCategory = frame.category;
          // Signed-in Live TV reads now/next in batches, so it reads as a guide list.
          const guideList = wide && !!(profileFeed && profileFeed.nowNext);
          const count = items.length;
          if (directory) {
            controls.textContent = "";
            if (page.liveSport && page.choices.length > 1) {
              controls.appendChild(button(frame.competition || "By competition", "live-competition", () => {
                chooseFrom("Live sport by competition", [{id:"", name:"All sports"}, ...page.choices], frame.competition, id => {
                  frame.competition = id;
                  frame.focus = null;
                  frame.scrolls = {};
                  frame.enterGrid = true;
                });
              }, "lib-chip"));
            }
            if (page.mosaic && items.some(ch => ch.streamCount > 1)) controls.appendChild(el("span","dir-remote-hint","Hold OK for sources"));
          }
          const group = directory?.groups.find(g => g.id === frame.category);
          header.querySelector("h1").textContent = group?.name || names[frame.type];
          // V29: the noun names what the grid holds.
          const noun = frame.type === "live" ? [" channel", " channels"] : [" title", " titles"];
          header.dataset.count = count ? count.toLocaleString() + noun[count === 1 ? 0 : 1] : "";
          const exitLeft = () => side.querySelector('[aria-pressed="true"]');
          const cols = directory || guideList ? 1 : withPreview ? 2 : wide ? 4 : 6;
          const made = directory ? TVLiveDirectory.renderPage({view, page, channels:items, host, pane:mainPane, grid, el, button, art,
            start:playSelection, details, push, exitLeft, feed:profileFeed, favoriteMark:item => savedMatch(item) && savedMark(),
            clean:stop => { stopGuide = stop; }}) :
            grid(host, items, {cols,
            className: guideList ? "lib-grid lib-guide-list" : wide ? "lib-grid lib-grid-wide" : "lib-grid",
            scroller: mainPane, empty: "No titles in this category.", keyOf: cardKey("browse"), focusKey: frame.focus,
            exitLeft, make: item => card(item, "browse", wide ? items : null)});
          if (wide && made && !page && !profileFeed && frame.category) {
            const listKey = JSON.stringify(["live", frame.category]);
            const list = listCache.get(listKey), categories = categoryCache.get("live");
            // The provider grid is still mounted underneath fullscreen playback.
            // If both reads remain current, narrow its window around the playing
            // channel in place. An off-window tune follows the normal restore.
            view.revealLive = key => {
              const now = Date.now();
              if (!list || listCache.get(listKey) !== list || list.until <= now ||
                  !categories || categoryCache.get("live") !== categories || categories.until <= now) return false;
              const target = focus.find(key);
              if (!target || !made.box.contains(target)) return false;
              if (!withPreview) {
                root.classList.add("lib-has-preview");
                withPreview = true;
                sortControl(); // A first tune may have added Recent channels.
                made.reflow(Number(target.dataset.index), 2);
              }
              frame.focus = key;
              focusNode(target);
              return true;
            };
          }
          if (directory) {
            // The selected genre's own count (what its column entry says), not the region's total (C15).
            const total = Number.isFinite(group?.count) ? group.count : page.total;
            header.dataset.count = total ? total.toLocaleString() + (total === 1 ? " channel" : " channels") : "";
            if (page.liveSport) header.dataset.count = total ? total + (total === 1 ? " event" : " events") : "";
          }
          if (page && !page.mosaic) pagination(page, made, items.length, cols);
          if (page?.liveSport) {
            // Read in the background and keep the current match focused as
            // kickoffs and final whistles change the lineup.
            const current = () => view.current() && mine === request;
            const idle = () => {
              const player = document.getElementById("player-root");
              return !document.hidden && (!player || player.hidden || player.hasAttribute("data-preview"));
            };
            async function refreshSport() {
              if (!current()) return;
              if (idle()) {
                let next;
                try { next = await directory.read(frame.category, null, current); } catch (_) { /* Keep the last successful lineup. */ }
                if (next && current() && idle()) {
                  const focused = document.activeElement;
                  const key = (host.contains(focused) || controls.contains(focused)) && focused.dataset.libKey;
                  if (key) frame.focus = key;
                  await fill(false, next);
                  if (key && view.current() && frame.category === TVLiveDirectory.liveSportKey) {
                    focusNode(focus.find(key) || host.querySelector(".lib-card") || side.querySelector('[aria-pressed="true"]'));
                  }
                  return;
                }
              }
              if (current()) timer = setTimeout(refreshSport, 60000);
            }
            let timer = setTimeout(refreshSport, 60000);
            stopGuide = () => clearTimeout(timer);
          }
          pendingFocus = false;
          const chosen = side.querySelector('[aria-pressed="true"]');
          if (focusGrid && (!document.activeElement || document.activeElement === document.body ||
              document.activeElement === chosen)) focusNode(host.querySelector(".lib-card") || pager.querySelector("button") || chosen);
          restore(view, host.querySelector(".lib-card") || chosen, true);
        } catch (error) {
          if (!view.current() || mine !== request) return;
          pendingFocus = false;
          if (directory && error.status === 503) return load(true);
          if (error.status === 409 && frame.cursors?.length) { frame.cursors = []; return fill(focusGrid); }
          message(host, "Couldn’t load this library", () => fill(focusGrid), {text: "Check the TV’s internet connection, then try again."});
          restore(view, host.querySelector("button"), true);
        }
      }


      function settle(focusGrid) {
        pendingFocus = false;
        const chosen = side.querySelector('[aria-pressed="true"]');
        if (focusGrid && (!document.activeElement || document.activeElement === document.body ||
            document.activeElement === chosen)) focusNode(host.querySelector(".lib-card"));
        restore(view, host.querySelector(".lib-card") || chosen, true);
      }

      function failed(mine, focusGrid) {
        if (!view.current() || mine !== request) return;
        pendingFocus = false;
        message(host, "Couldn’t load this library", () => fill(focusGrid), {text: "Check the TV’s internet connection, then try again."});
        restore(view, host.querySelector("button"), true);
      }

      function catalogPage(options) {
        const key = JSON.stringify([profileFeed.scope, frame.type, options.category || "", options.genre || "", options.sort || "", options.limit || 60, options.cursor || ""]);
        return cached(pageCache, key, () => profileFeed.mediaPage(frame.type, options), 24, 5 * 60000);
      }

      // A genre, or all of Movies/Series, paged from the catalog in the server's order.
      async function paged(mine, focusGrid, category = "") {
        const id = frame.category, genre = id.indexOf("@genre:") === 0 ? id.slice(7) : "";
        const categoryOrder = {provider:"provider_order", title:"name_asc", year:"release_year", rating:"rating"};
        const sort = category ? categoryOrder[frame.sort] || "provider_order" : frame.serverSort || "newest";
        const known = category ? currentGroups.find(entry => entry.id === category) : genreList.find(entry => entry.id === genre);
        header.querySelector("h1").textContent = known ? known.name : "All " + names[frame.type].toLowerCase();
        header.dataset.count = known?.count ? known.count.toLocaleString() + (known.count === 1 ? " title" : " titles") : "";
        try {
          const current = () => view.current() && mine === request;
          const first = await catalogPage({category, genre, sort});
          if (!current()) return;
          let cursor = first.next, pages = 1;
          const collect = pagedWorks(host), keyOf = cardKey("browse");
          const items = collect(first.items);
          const seen = new Set();
          async function more() {
            while (cursor && current() && !seen.has(cursor)) {
              seen.add(cursor);
              const page = await catalogPage({category, genre, sort, cursor});
              if (!current()) return [];
              cursor = page.next;
              frame.catalogPages = ++pages;
              const extra = collect(page.items);
              if (extra.length) return extra;
            }
            return [];
          }
          // Replay only previously visited pages, stopping as soon as the saved
          // work turns up. Keep cursor tokens and provider rows out of checkpoints.
          const depth = frame.catalogPages || 1, wanted = frame.focus;
          if (wanted?.startsWith("browse/") && depth > 1 && !items.some(item => matchesCard(item, keyOf, wanted))) {
            while (cursor && pages < depth) {
              const extra = await more();
              if (!current()) return;
              items.push(...extra);
              if (!extra.length || extra.some(item => matchesCard(item, keyOf, wanted))) break;
            }
          }
          frame.catalogPages = pages;
          const made = grid(host, items, {cols: 6, className: "lib-grid", scroller: mainPane, keyOf, focusKey: wanted,
            empty: genre ? "No titles in this genre yet." : "No titles yet.",
            exitLeft: () => side.querySelector('[aria-pressed="true"]'),
            make: item => card(item, "browse", null), more: cursor ? more : null});
          if (made && wanted?.startsWith("browse/") && focus.owns(view) && !focus.find(wanted, frame.workFocus) &&
              Number.isInteger(frame.focusIndex)) {
            restore(view, made.ensure(Math.min(frame.focusIndex, items.length - 1)), true);
          }
          settle(focusGrid);
        } catch (error) {
          if (category) throw error;
          failed(mine, focusGrid);
        }
      }

      // Every saved title of this kind, in My Shows order. Holding OK on one removes it
      // here; focus stays at its place in the grid.
      async function savedGrid(mine, focusGrid) {
        const live = () => view.current() && mine === request;
        let sections = [];
        const continuing = () => continuingSections(sections, localItems("continue"));
        let shown = "";
        function paint(focusIndex) {
          const {rows} = savedOf(frame.type, continuing());
          shown = rows.map(identity).join("|");
          header.querySelector("h1").textContent = savedTitle(frame.type);
          header.dataset.count = rows.length ? rows.length.toLocaleString() + (frame.type === "series" ? rows.length === 1 ? " show" : " shows" :
            rows.length === 1 ? " film" : " films") : "";
          const made = grid(host, rows, {cols: 6, className: "lib-grid", scroller: mainPane, keyOf: cardKey("browse"),
            focusKey: focusIndex === undefined ? frame.focus : null, exitLeft: () => side.querySelector('[aria-pressed="true"]'),
            empty: "Hold OK on " + (frame.type === "series" ? "a show" : "a film") + " to add it to " + savedTitle(frame.type) + ".",
            make: item => card(item, "browse", null)});
          if (focusIndex !== undefined) focusNode((made && made.ensure(Math.min(focusIndex, rows.length - 1))) ||
            side.querySelector('[aria-pressed="true"]'));
        }
        // A later read reorders the grid only while the viewer isn't in it.
        const repaint = () => {
          if (!live() || host.contains(document.activeElement)) return;
          if (savedOf(frame.type, continuing()).rows.map(identity).join("|") !== shown) paint();
          else repaintSaved();
        };
        paint();
        onSavedChange = () => {
          if (!live()) return;
          const active = document.activeElement, at = host.contains(active) ? Number(active.closest("[data-index]")?.dataset.index) : NaN;
          paint(Number.isFinite(at) ? at : undefined);
        };
        settle(focusGrid);
        if (store.refreshFavorites) refreshSaved().then(changed => { if (changed) repaint(); }, () => {});
        if (!profileFeed?.home) return;
        await TVStartup.afterPaint();
        if (!live()) return;
        const read = readWithDeadline(profileFeed.home().catch(() => []), 4000, []);
        cleanups.push(read.finish);
        sections = await read.promise || [];
        if (!live()) return;
        repaint();
        if (frame.type === "series" && await scanSavedShows(live, continuing())) repaint();
      }

      // Discover: what's new, the viewer's own picks of this kind, the best rated and
      // every genre as a text tile, one rail each. Left from any rail returns to the column.
      async function discover(mine, focusGrid) {
        header.querySelector("h1").textContent = names[frame.type];
        header.dataset.count = "";
        releaseGrid(host);
        host.textContent = "";
        const column = railColumn(el("div", "lib-discover"));
        host.appendChild(column);
        const live = () => view.current() && mine === request;
        const toSide = () => side.querySelector('[aria-pressed="true"]');
        const make = shelf => item => card(item, shelf, null);
        const viewAll = (sort, title) => viewAllTile(title, "discover/all-" + sort, () => {
          frame.serverSort = sort;
          select("@all", true);
        });
        const added = rail(column, "Recently added", "discover-new", {exitLeft: toSide});
        const rated = rail(column, "Highest rated", "discover-rated", {exitLeft: toSide});
        if (genreList.length) {
          rail(column, "Browse by genre", "discover-genres", {exitLeft: toSide}).fill(genreList, (genre, index) => genreTile(genre, index, () => select("@genre:" + genre.id, true)));
        }
        const slots = new Map();
        const receipt = hideReceipt("lib-discover-undo", hide => {
          const card = Array.from(column.querySelectorAll(".lib-card")).find(node => node.tvItem?.catalogId === hide.media &&
            node.tvItem?.recommendation);
          focusNode(card || column.querySelector(".lib-rail:not([hidden]) .lib-card") || toSide());
        });
        layout.appendChild(receipt.bar);
        const vertical = column.tvNavigate;
        let undoReturn;
        column.tvNavigate = (direction, active) => {
          if (direction[0] > 0 && !receipt.bar.hidden) {
            // A horizontal rail handles its own siblings before reaching this right edge.
            undoReturn = active;
            return receipt.undo;
          }
          // Up from the first rail stays put; the category column is to the left.
          return vertical(direction, active) || (direction[1] < 0 ? true : null);
        };
        receipt.bar.tvNavigate = () => undoReturn?.isConnected ? undoReturn : toSide();
        let lastSections = [], feedRead, continueSlot = null;
        // My Shows / My Movies lead Discover: saved titles of this kind, a new episode first.
        // Empty, a quiet line under the heading says how to save one.
        let savedSlot = null, savedKeys = "";
        const hint = el("p", "lib-page-hint", "Hold OK on " + (frame.type === "series" ? "a show" : "a film") +
          " to add it to " + savedTitle(frame.type));
        hint.hidden = true;
        header.appendChild(hint);
        function patchSaved(fromScan = false) {
          if (!live()) return;
          const {rows} = savedOf(frame.type, continuingSections(lastSections, localItems("continue")));
          const head = rows.slice(0, 20), keys = head.map(identity).join("|") + (rows.length > head.length ? "+" : "");
          hint.hidden = rows.length > 0;
          if (!head.length) {
            if (savedSlot) {
              const focused = savedSlot.section.contains(document.activeElement);
              savedSlot.section.remove();
              savedSlot = null;
              if (focused) focusNode(column.querySelector(".lib-rail:not([hidden]) .lib-card") || toSide());
            }
            savedKeys = "";
            return;
          }
          // Never reorder the rail under the viewer for a background check; flags update in place.
          if (keys === savedKeys || fromScan && savedSlot?.section.contains(document.activeElement)) { repaintSaved(); return; }
          savedKeys = keys;
          const make = item => card(item, "discover-saved", null);
          const more = () => viewAllTile(savedTitle(frame.type), "discover/all-saved", () => select("@saved", true));
          if (!savedSlot) {
            savedSlot = rail(column, savedTitle(frame.type), "discover-saved", {exitLeft: toSide});
            column.insertBefore(savedSlot.section, column.firstElementChild);
            savedSlot.track = savedSlot.fill(head, make, rows.length > head.length ? more() : null);
            const active = document.activeElement;
            if (active && column.contains(active) && window.TVFocus) window.TVFocus.reveal(active);
            return;
          }
          const track = savedSlot.track, previous = track.querySelector(".lib-card-more");
          TVStartup.reconcileTrack(track, head, make, focusNode, identity);
          repaintSaved();                 // cards kept by the reconcile may have gained or lost a flag
          if (rows.length > head.length && !previous) track.appendChild(more());
          if (rows.length <= head.length && previous) {
            if (document.activeElement === previous) focusNode(previous.previousElementSibling);
            previous.remove();
          }
          savedSlot.section.tvWake?.();
        }
        function removeShelf(slot) {
          const focused = slot.section.contains(document.activeElement);
          if (exposureObserver) for (const node of slot.body.querySelectorAll(".lib-card")) exposureObserver.unobserve(node);
          slot.section.remove();
          if (focused) focusNode(column.querySelector(".lib-rail:not([hidden]) .lib-card") || toSide());
        }
        // What the viewer is part-way through, of this kind, from any of their devices
        // and this TV (the same merge as Home's row). OK resumes.
        function patchContinue() {
          const rows = continuingSections(lastSections, localItems("continue"))
            .filter(item => frame.type === "series" ? item.kind === "episode" || item.kind === "series" : item.kind === frame.type)
            .slice(0, 20);
          if (!rows.length) {
            if (continueSlot) { removeShelf(continueSlot); continueSlot = null; }
            return;
          }
          const makeCard = item => card(item, "continue", null, false, "tall");
          if (!continueSlot) {
            continueSlot = rail(column, "Continue watching", "discover-continue", {exitLeft: toSide});
            column.insertBefore(continueSlot.section, savedSlot ? savedSlot.section.nextElementSibling : column.firstElementChild);
            continueSlot.track = continueSlot.fill(rows, makeCard);
            if (column.contains(document.activeElement)) window.TVFocus?.reveal(document.activeElement);
          } else {
            TVStartup.reconcileTrack(continueSlot.track, rows, makeCard, focusNode, identity,
              (node, item) => rebindCard(node, item, "tall"));
            continueSlot.section.tvWake?.();
          }
        }
        function patchFeed() {
          if (!live()) return;
          receipt.update();
          patchSaved();
          patchContinue();
          const seen = new Set(), order = [];
          for (const section of lastSections) {
            if (section.continuation) continue;
            const candidates = section.items.filter(item => item.kind === frame.type && visibleToViewer(item));
            const rows = works(candidates.filter(discoveryVisible)).slice(0, 24);
            if (candidates.length < 4 || !rows.length) continue;
            seen.add(section.id);
            const makeCard = item => card(item, "discover-" + section.id, null, false, undefined, true);
            let slot = slots.get(section.id);
            if (!slot) {
              slot = rail(column, section.title, "discover-feed-" + section.id, {exitLeft: toSide});
              slots.set(section.id, slot);
              slot.track = slot.fill(rows, makeCard);
            } else {
              slot.section.querySelector("h2").textContent = section.title;
              const previous = exposureObserver && Array.from(slot.track.children);
              TVStartup.reconcileTrack(slot.track, rows, makeCard, focusNode, workCardKey, rebindCard);
              if (previous) for (const node of previous) if (!node.isConnected) exposureObserver.unobserve(node);
              slot.section.tvWake?.();
            }
            order.push(slot.section);
          }
          for (const [id, slot] of slots) if (!seen.has(id)) { removeShelf(slot); slots.delete(id); }
          orderRails(order, added.section, rated.section);
          if (column.contains(document.activeElement)) window.TVFocus?.reveal(document.activeElement);
        }
        async function readFeed() {
          try {
            const sections = await profileFeed.home();
            if (!live() || (profileFeed.homeIsCurrent && !profileFeed.homeIsCurrent(sections))) return;
            activity?.confirmHome?.(sections);
            lastSections = sections;
            if (homeVisible()) patchFeed();
          } catch (_) { /* The catalog and genre rails remain usable offline. */ }
        }
        const returned = () => { if (homeVisible()) { patchFeed(); readFeed(); } };
        if (profileFeed.home) {
          homeRead = readFeed;
          homePatch = patchFeed;
          document.addEventListener("visibilitychange", returned);
        }
        leaveDiscover = () => {
          feedRead?.finish();
          receipt.bar.remove();
          hint.remove();
          if (onSavedChange === patchSaved) onSavedChange = null;
          document.removeEventListener("visibilitychange", returned);
          if (homeRead === readFeed) { clearTimeout(homeTimer); homeRead = homePatch = null; }
          for (const slot of continueSlot ? [...slots.values(), continueSlot] : slots.values()) if (exposureObserver) {
            for (const node of slot.body.querySelectorAll(".lib-card")) exposureObserver.unobserve(node);
          }
          leaveDiscover = null;
        };
        loading(added.body, "Loading titles…");
        loading(rated.body, "Loading titles…");
        // Saved titles paint from this TV's merged list on the next frame, outside the task that
        // builds the page (its first layout made one 60 ms task at 6× throttle); other
        // devices' saves follow.
        requestAnimationFrame(() => patchSaved());
        onSavedChange = patchSaved;
        if (store.refreshFavorites) refreshSaved().then(changed => { if (changed) patchSaved(); }, () => {});
        const hide = shelf => () => { if (live()) shelf.section.hidden = true; };
        const sparse = [];
        patchContinue();
        if (profileFeed.home) feedRead = readWithDeadline(readFeed(), 4000);
        await Promise.all([
          catalogPage({sort: "newest", limit: 24}).then(result => {
            const rows = works(result.items);
            if (!live()) return;
            if (rows.length) added.fill(rows, make("discover-new"), viewAll("newest", "Recently added"));
            if (rows.length < 3) sparse.push(added.section);
          }, hide(added)),
          // Provider ratings include placeholder 10s; leave those out of the shelf.
          catalogPage({sort: "rating", limit: 48}).then(result => {
            const rows = works(result.items.filter(item => !(Number(item.rating) >= 9.9))).slice(0, 24);
            if (!live()) return;
            if (!rows.length) return hide(rated)();
            rated.fill(rows, make("discover-rated"), viewAll("rating", "Highest rated"));
            if (rows.length < 3) sparse.push(rated.section);
          }, hide(rated)),
          // The viewer's own Home rows, narrowed to this kind, sit between the two.
          feedRead?.promise
        ]);
        if (!live()) return;
        if (!host.querySelector(".lib-card")) return failed(mine, focusGrid);
        // A catalog row of one or two titles reads as broken next to full rows (V36): hide it
        // while anything else on Discover has titles; the viewer's own rows always stay.
        const visibleCards = () => Array.from(column.querySelectorAll(".lib-rail:not([hidden]) .lib-card"))
          .some(node => !sparse.some(section => section.contains(node)));
        if (visibleCards()) for (const section of sparse) if (!section.contains(document.activeElement)) section.hidden = true;
        settle(focusGrid);
        // New episodes of saved shows, checked after the page settles (favorites.js scan).
        if (frame.type !== "series") return;
        await TVStartup.afterPaint();
        if (live() && await scanSavedShows(live, continuingSections(lastSections, localItems("continue")))) patchSaved(true);
      }

      async function load(providerFallback = false) {
        if (providerFallback) {
          frame.providerFallback = true;
          ++request;
          clearTimeout(previewTimer);
          stopMosaic();
          side.textContent = "";
          pager.textContent = "";
        }
        loading(host, "Loading titles…");
        try {
          if (frame.type === "live") categoryList([]);
          if (frame.type === "live" && profileFeed?.liveDirectory && providerFallback !== true) {
            directory = await TVLiveDirectory.open({feed:profileFeed, store, frame, visible:visibleToViewer, choose:chooseFrom, current:view.current,
              index:directoryIndex});
            if (!view.current()) return;
          } else directory = null;
          let groups;
          if (directory) groups = directory.groups;
          else {
            let fullGenres = null;
            if (discovery) {
              const selected = frame.category?.startsWith("@genre:") ? frame.category.slice(7) : "";
              fullGenres = catalogGenres(frame.type, selected);
              const stored = storedGenres(frame.type);
              genreRead = readWithDeadline(fullGenres, stored ? 0 : 3000, stored || []);
            }
            const [providerCategories, found] = await Promise.all([categories(frame.type), genreRead?.promise.catch(() => []) || []]);
            if (!view.current()) return;
            const categoriesForKind = frame.type === "live" && !store.showShopping?.() ?
              providerCategories.filter(group => !shoppingCategories.has(group.id)) : providerCategories;
            genreList = found || [];
            // A slow genre read still lands: fill the column (and Discover's genre rail) when it arrives.
            if (fullGenres) fullGenres.then(rows => {
              if (!view.current() || !rows || !rows.length || sameGenres(rows, genreList)) return;
              genreList = rows;
              const focused = document.activeElement && side.contains(document.activeElement) ? document.activeElement.dataset.libKey : null;
              categoryList(currentGroups);
              const escaped = typeof CSS !== "undefined" && CSS.escape ? CSS.escape(focused) : focused.replace(/["\\]/g, "\\$&");
              if (focused) focusNode(side.querySelector('[data-lib-key="' + escaped + '"]') || side.querySelector('[aria-pressed="true"]'));
              if (frame.category === "@discover" && !host.querySelector('[data-scroll-key="rail/discover-genres"]')) addGenreRail();
            }, () => {});
            const known = id => categoriesForKind.some(g => g.id === id);
            if (discovery) {
              // Signed in: open on Discover; a genre that has gone falls back to it too.
              const genre = special(frame.category) && frame.category.indexOf("@genre:") === 0 && frame.category.slice(7);
              if (frame.category === undefined || frame.category === "" || genre && !genreList.some(entry => entry.id === genre) ||
                  !special(frame.category) && !known(frame.category)) frame.category = "@discover";
            } else if (frame.category === undefined || special(frame.category) && frame.category !== "@saved" ||
                frame.category && !special(frame.category) && !known(frame.category)) {
              // Not the provider's first category ("IR - Persian Sub/Dub"): the one this viewer
              // used last, else All when its download is already here, else the first in the
              // viewer's language. A fresh visit lands on its first title (F9).
              frame.category = defaultCategory(frame.type, categoriesForKind);
              frame.cursors = [];
              if (!frame.focus) frame.enterGrid = true;
            }
            // Signed in, All pages through the catalog as the grid scrolls, so dwelling on it is cheap.
            // On the device it is the provider's full download, opened only on OK.
            groups = [{id: discovery ? "@all" : "", name: "All", explicit: !discovery}, ...window.TVFormat.categoryNames(categoriesForKind)];
          }
          currentGroups = groups;
          const focusedCategory = side.contains(document.activeElement) && document.activeElement.dataset.libKey;
          categoryList(groups);
          if (focusedCategory) focusNode(focus.find(focusedCategory) || side.querySelector('[aria-pressed="true"]'));
          const saved = savedScroll(frame, "categories");
          const chosen = side.querySelector('[aria-pressed="true"]');
          if (saved) jump(side, saved.offset);
          else if (chosen) jump(side, Math.max(0, chosen.offsetTop - sideClip.clientHeight * .3));
          const savedGrid = savedScroll(frame, "browse-grid");
          if (savedGrid) jump(mainPane, savedGrid.offset);
          if (frame.category === undefined) {
            if (!directory) sortControl();
            message(host,"Select All to browse this library.");
            restore(view, side.querySelector("button"), true);
            return;
          }
          restore(view, chosen, false);
          if (providerFallback && document.activeElement === document.body) focusNode(chosen);
          const enterGrid = !!frame.enterGrid;
          frame.enterGrid = false;
          await fill(enterGrid);
        } catch (error) {
          if (!view.current()) return;
          if (!providerFallback && error.status === 503 && frame.type === "live" && profileFeed?.liveDirectory) return load(true);
          message(host, "Couldn’t load this library", () => load(providerFallback), {text: "Check the TV’s internet connection, then try again."});
          restore(view, host.querySelector("button"), true);
        }
      }
      load(frame.providerFallback);
    }

    function sorted(frame, source) {
      if (frame.sort === "provider") { frame.sorted = null; return source; }
      if (frame.sorted && frame.sorted.source === source && frame.sorted.order === frame.sort) return frame.sorted.rows;
      const collator = new Intl.Collator(undefined, {numeric: true, sensitivity: "base"});
      const entries = source.map(item => {
        const display = presentation(item);
        return {item, title: display.title, value: Number(frame.sort === "year" ? display.year : item.rating) || 0};
      });
      entries.sort((a, b) => {
        if (frame.sort !== "title") {
          const difference = b.value - a.value;
          if (difference) return difference;
        }
        return collator.compare(a.title, b.title);
      });
      const rows = entries.map(entry => entry.item);
      frame.sorted = {source, order: frame.sort, rows};
      return rows;
    }

    function chooseFrom(title, options, selected, select) {
      push({type: "choices", title, options, selected, select});
    }

    function choices(view) {
      const frame = view.frame;
      root.classList.add("lib-mode-choices");
      const panel = el("div", "lib-choice-panel");
      root.appendChild(panel);
      heading(frame.title, panel);
      if (frame.channel) {
        return TVLiveDirectory.options({view, panel, el, button, message, restore, feed:profileFeed, store, visible:visibleToViewer, start:playSelection, details, back,
          fallback() {
            stack[stack.length - 2].providerFallback = true;
            back();
          }});
      }
      const host = el("div");
      panel.appendChild(host);
      page(host, frame.options, frame, "page", 0, "lib-choice-list", option => {
        const choice = button(option.name, "choice/" + option.id, () => {
          frame.select(option.id);
          back();
        }, "lib-choice");
        choice.setAttribute("aria-pressed", String(option.id === frame.selected));
        return choice;
      }, "");
      restore(view, host.querySelector('[aria-pressed="true"]') || host.querySelector("button"), true);
    }

    // Search with a D-pad (opus-search-2). An on-screen keypad on the left types into the
    // query without Samsung's system keyboard; results fill rails on the right as the
    // query changes, so there is no Search button. The field stays a real input: OK on it,
    // a USB or phone keyboard and the phone's Search command (remote-commands.js fills it
    // and dispatches `input`) type into it as before. Right from the keypad enters the
    // results; Left from their first column and Back return to the keypad. The filter
    // chips stay put above the results, which slide under them with the focused shelf at
    // the top, never half cut.
    const searchOrder = ["movie", "series", "live"];   // equal matches: films and shows before channels
    const searchLists = {live: "channel list", movie: "movie list", series: "series list"};
    const searchPlural = {live: "channels", movie: "movies", series: "series"};
    // How well a list's best hits match: 0 the whole title, 1 its start, 2 the start of a
    // word, 3 inside a word, 4 its words somewhere. Shelves sort by it.
    function matchTier(items, needle) {
      let best = 4;
      for (let i = 0; i < items.length && i < 24 && best; i++) {
        const title = TVSearch.normalize(items[i].title);
        const tier = title === needle ? 0 : title.startsWith(needle) ? 1 : (" " + title).includes(" " + needle) ? 2 :
          title.includes(needle) ? 3 : 4;
        if (tier < best) best = tier;
      }
      return best;
    }
    function search(view) {
      keypadReady = true;
      const frame = view.frame;
      root.classList.add("lib-mode-search");
      const layout = el("div", "lib-search-page");
      const pad = el("div", "lib-search-pad");
      pad.dataset.navMemory = "";
      const main = el("div", "lib-search-main");
      main.dataset.navMemory = "";
      const {clip, track: pane} = slider("y", "lib-search-clip", "lib-search-scroll");
      pane.dataset.scrollKey = "search";
      pane.dataset.scrollAnchor = "0";
      layout.append(pad, main);
      root.appendChild(layout);
      const direction = el("span", "lib-search-direction");
      heading(names.search, pad).appendChild(direction);
      const form = el("form", "lib-search");
      const field = el("input");
      field.type = "search";
      field.placeholder = frame.filter === "live" ? "Channel, league or team" : "Titles or channels";
      field.setAttribute("aria-label", frame.filter === "live" ? "Search channels, leagues or teams" : "Search titles or channels");
      field.maxLength = 180;
      field.autocomplete = "off";
      field.dir = "auto";
      field.dataset.libKey = "query";
      field.value = frame.query || "";
      form.append(field);
      const keys = searchKeys(frame, {type, erase, clear: () => setQuery("")});
      const hints = el("div", "lib-hints");
      hints.setAttribute("role", "listbox");
      hints.setAttribute("aria-label", "Suggestions");
      pad.append(form, keys, hints);
      const filters = el("div", "lib-controls lib-filters");
      filters.setAttribute("role", "group");
      filters.setAttribute("aria-label", "Search in");
      const results = railColumn(el("div", "lib-results"));
      pane.append(results);
      main.append(filters, clip);
      let revision = 0, enterResults = null;
      // A search frame lives only until this section is left. Keep just its current
      // catalog query (at most 100 results per kind), never in the cold checkpoint.
      frame.searchReads ||= new Map();
      frame.hintReads ||= new Map();
      layout.addEventListener("focusin", event => {
        const text = main.contains(event.target) ? "Back to keys" : "Results →";
        if (direction.textContent !== text) direction.textContent = text;
      });
      if (frame.padKey) pad.tvLast = focus.find(frame.padKey);
      pad.addEventListener("focusin", event => {
        if (!hints.contains(event.target)) frame.padKey = event.target.dataset.libKey;
      });

      // Typing: keys, Delete and Clear edit the field and announce it like typing does.
      function setQuery(value) {
        const next = value.replace(/^\s+/, "").replace(/\s{2,}/g, " ").slice(0, field.maxLength);
        if (next === field.value) return;
        field.value = next;
        field.dispatchEvent(new Event("input", {bubbles: true}));
      }
      function type(text) { setQuery(field.value + text); }
      function erase() { setQuery(Array.from(field.value).slice(0, -1).join("")); }

      const usable = node => !!node && node.isConnected && (window.TVFocus ? window.TVFocus.focusable(node) : true);
      const toPad = () => usable(pad.tvLast) && pad.contains(pad.tvLast) ? pad.tvLast :
        focus.find(frame.padKey) || keys.tvFirst();
      const chip = () => filters.querySelector('[aria-pressed="true"]');
      const firstResult = () => {
        const picker = results.querySelector('[data-lib-key="discovery-genre"]');
        if (picker) return picker;
        const first = results.querySelector(".lib-shelf:not([hidden]) .lib-track .lib-card");
        const track = first?.closest(".lib-track"), last = track?.tvLast;
        if (usable(last) && track.contains(last)) return last;
        return first || Array.from(results.querySelectorAll("button:enabled")).find(usable);
      };
      function enterIfReady(finished) {
        if (enterResults === null) return;
        if (enterResults !== focus.version() || document.activeElement !== chip()) { enterResults = null; return; }
        const first = firstResult();
        if (!finished && !first?.matches(".lib-card")) return;
        enterResults = null;
        focusNode(first);
      }
      function toResults() {
        if (usable(main.tvLast) && main.contains(main.tvLast)) return main.tvLast;
        const first = firstResult();
        if (first || !frame.query) return first || chip();
        // Right at the edge means the same thing before and after the debounce.
        focusNode(chip());
        enterResults = focus.version();
        return true;
      }
      if (window.TVFocus) {
        // The keypad keeps moves inside itself; past its right edge lie the results, past
        // its left edge the menu.
        pad.tvNavigate = (direction, active) => {
          const next = window.TVFocus.nearest(active, direction, pad);
          if (next) return next;
          if (direction[0] > 0) return toResults() || true;
          if (direction[0] < 0) return window.TVFocus.exitLeft() || true;
          return (direction[1] > 0 && window.TVFocus.exitDown?.()) || true;
        };
        // Rails resolve Left/Right and Up/Down between themselves; above the first shelf are
        // the filter chips, left of the first column the keypad.
        pane.tvNavigate = (direction, active) => {
          const next = window.TVFocus.nearest(active, direction, pane);
          if (next) return next;
          if (direction[1] < 0) return chip() || true;
          if (direction[1] > 0) return window.TVFocus.exitDown?.() || true;
          return direction[0] < 0 ? toPad() || true : true;
        };
        filters.tvNavigate = (direction, active) => {
          if (direction[1] < 0) return true;
          if (direction[1] > 0) return firstResult() || true;
          const chips = Array.from(filters.children);
          return chips[chips.indexOf(active) + direction[0]] || (direction[0] < 0 ? toPad() || true : true);
        };
      }
      layout.tvBack = () => {
        if (!main.contains(document.activeElement)) return false;
        focusNode(toPad());
        return true;
      };
      // A remote's number keys or a USB keyboard type into the query from anywhere on the
      // page (the field itself types natively). Search claims text before the shell
      // can read the digits as a channel number.
      const typed = (event, remoteKey) => {
        if (!view.current() || event.defaultPrevented || event.isComposing || event.altKey || event.ctrlKey || event.metaKey) return;
        const active = document.activeElement;
        if (!active || !layout.contains(active) || active.matches("input, textarea")) return;
        const key = event.key && Array.from(event.key).length === 1 ? event.key : remoteKey || "";
        const printable = key !== "Backspace" && typeof key === "string" && Array.from(key).length === 1 && /[\p{L}\p{N}\p{P}\p{S} ]/u.test(key);
        if (key !== "Backspace" && !printable) return;
        event.preventDefault();
        if (main.contains(active)) focusNode(toPad());   // results are about to change under focus
        if (printable) type(key); else erase();
      };
      if (window.TVNative?.input) cleanups.push(TVNative.input.listen("text", typed));
      else {
        window.addEventListener("keydown", typed, true);
        cleanups.push(() => window.removeEventListener("keydown", typed, true));
      }

      // One centred message in the results (the shared state, D8): before typing, and when
      // nothing matches.
      function state(title, text, className, action) {
        const node = window.TVUI ? window.TVUI.state({kind: "empty", icon: "search", title, text, action}) : el("div");
        if (!window.TVUI) {
          node.append(el("h2", "", title), el("p", "", text));
          if (action) node.appendChild(button(action.label, action.key, action.onSelect));
        }
        node.classList.add("lib-search-state", className);
        return node;
      }
      // A shelf waiting for its list: where its cards will be (static, no shimmer, shown only
      // past 300 ms) and, when a first search has to read the provider's whole list, how far.
      function waiting(body, kind) {
        body.textContent = "";
        const line = el("div", "lib-notice lib-search-wait");
        const status = el("p", "", "Looking for “" + field.value.trim() + "”…");
        status.setAttribute("role", "status");
        const note = el("p", "lib-search-note", "Only the first search reads the whole list; after that, results come straight away.");
        note.hidden = true;
        line.append(status, note);
        const ghosts = el("div", "lib-search-ghosts");
        ghosts.setAttribute("aria-hidden", "true");
        for (let i = 0; i < 7; i++) ghosts.appendChild(el("span", "lib-ghost" + (kind === "live" ? " is-wide" : "")));
        body.append(line, ghosts);
        return {status, note};
      }

      function run(delay) {
        clearTimeout(searchTimer);
        localHints.clear();
        enterResults = null;
        showListProgress = null;
        const version = ++revision;
        const current = () => view.current() && version === revision;
        const query = field.value.trim();
        direction.hidden = !query;
        if (query !== frame.query) {
          main.tvLast = null;
          if (frame.query) finishSearch(frame, query ? "reformulated" : undefined);
          frame.resultBand = "unknown"; frame.selectedVisit = null;
          if (frame.query && query) searchOutcome(frame, "reformulated");
          frame.query = query;
          frame.searchReads.clear();
          frame.hintReads.clear();
          frame.shelfOrder = null;
          frame.pages = {};
          frame.remembered = "";
          searchOutcome(frame, query ? "searching" : "idle");
          if (pane.tvOffset) jump(pane, 0);
        }
        if (results.contains(document.activeElement)) focusNode(toPad());
        results.textContent = "";
        const needle = TVSearch.normalize(query);
        if (!needle) { idle(); return; }
        const selected = frame.filter ? [frame.filter] : searchOrder;
        const topic = TVLiveDirectory.searchTopic(query);
        // Coalesce rapid key bursts. Once all selected lists are in memory
        // the worker can answer without starting another provider download.
        if (delay && selected.every(kind => {
          const entry = fullCache.get(kind);
          return entry && Number.isFinite(entry.until) && entry.until > Date.now();
        })) delay = 60;
        const reading = new Map(), counts = new Map(), outcomes = new Map(), tiers = new Map(), shelves = new Map();
        const done = new Set(), failed = new Set();
        const matches = selected.includes("live") && sports && !topic?.region && (topic || needle.length >= 3)
          ? rail(results, "Matches", "matches", {exitLeft:toPad}) : null;
        if (matches) matches.section.hidden = true;
        async function readMatches() {
          if (!matches) return;
          try {
            const [events, fixtures] = await Promise.allSettled([profileFeed.sportsEvents({discovery:true}), profileFeed.fixtures()]);
            if (!current()) return;
            const schedule = await TVStartup.sportRows(events.value?.items || [], fixtures.value?.items || []);
            if (!current()) return;
            const words = needle.split(" ");
            const rows = schedule.filter(event => {
              if (["FINISHED","CANCELLED","CANCELED","POSTPONED","ABANDONED"].includes(event.status) ||
                  event.status !== "LIVE" && event.time < Date.now() - 2 * 3600000) return false;
              const text = TVSearch.normalize([event.title, event.competition].join(" "));
              return topic ? topic.competition.test(TVSearch.normalize(event.competition)) :
                words.every(word => text.includes(word));
            }).sort((a,b) => Number(b.status === "LIVE") - Number(a.status === "LIVE") || a.time - b.time);
            if (!rows.length) return;
            matches.fill(rows.slice(0, resultRailSize), event => {
              const tile = button("", "match/" + event.key, () => push({type:"sportEvent", event}), "lib-card lib-card-wide home-text-tile");
              const time = event.status === "LIVE" ? "Live now" : new Date(event.time).toLocaleDateString(undefined,
                {weekday:"short"}) + " · " + TVFormat.time(event.time);
              tile.append(el("strong","home-tile-title",event.title), el("span","lib-card-meta",time + " · " + event.competition));
              if (event.status === "LIVE" && event.channels.length) bindMatchPlay(tile, event);
              return tile;
            });
            matches.section.hidden = false;
            counts.set("matches", rows.length);
            outcomes.set("matches", "results");
            results.querySelector(".lib-search-none")?.remove();
            // A late schedule inserts a shelf *above* the card being browsed.
            if (pane.contains(document.activeElement)) window.TVFocus?.reveal(document.activeElement);
            restore(view, null, false);
            enterIfReady(false);
          } catch (_) { /* Channel search still works if the sports schedule is unavailable. */ }
        }
        showListProgress = (kind, count) => {
          const wait = reading.get(kind);
          if (!wait || !current() || !(count > 0)) return;
          // V63/F10: progress in words. The count is rounded so it doesn't churn like a meter.
          const step = count >= 10000 ? 1000 : 100, about = Math.floor(count / step) * step;
          wait.status.textContent = "Reading your provider’s " + searchLists[kind] + "…";
          if (about && wait.about !== about) {
            wait.about = about;
            wait.note.textContent = about.toLocaleString() + (kind === "live" ? " channels" : " titles") +
              " so far. Only the first search reads the whole list; after that, results come straight away.";
          }
          wait.note.hidden = false;
        };
        // Shelves sort by how well their best hits match, then films, shows, channels; the
        // ones still reading wait below. Never while the viewer is among them.
        function arrange() {
          if (selected.length < 2 || results.contains(document.activeElement)) return;
          const rank = kind => tiers.has(kind) ? tiers.get(kind) : 9;
          const order = selected.slice().sort((a, b) => rank(a) - rank(b) || searchOrder.indexOf(a) - searchOrder.indexOf(b));
          frame.shelfOrder = order;
          const wanted = order.map(kind => shelves.get(kind));
          if (wanted.every((node, index) => results.children[index + Number(!!matches)] === node)) return;
          results.append(...wanted);
        }
        // Empty kinds hide; when every kind is empty, one message says so and how to widen it.
        function settle() {
          if (matches && !done.has("matches") || selected.some(kind => !done.has(kind)) || counts.get("matches") || selected.some(kind => counts.get(kind) > 0 || failed.has(kind))) return;
          if (results.querySelector(".lib-search-state")) return;
          const scope = frame.filter;
          results.appendChild(state(scope ? "No " + searchPlural[scope] + " match “" + query + "”" : "Nothing matches “" + query + "”",
            scope ? "Check the spelling, or search everything." : "Check the spelling, or try fewer letters.", "lib-search-none",
            scope && {label: "Search everything", key: "search-all", onSelect: () => choose("")}));
        }
        const readers = new Map();
        // On return, mount the shelves in the order the viewer actually saw.
        const returning = frame.shelfOrder && frame.focus?.startsWith("results-");
        (returning ? frame.shelfOrder : selected).forEach(kind => {
          const made = rail(results, names[kind], "results-" + kind, {exitLeft: toPad});
          made.section.dataset.kind = kind;
          shelves.set(kind, made.section);
          reading.set(kind, waiting(made.body, kind));
          async function local() {
            const items = await listing(kind, null, current, true);
            // A warning can retire an index while this foreground query is running.
            while (current()) {
              const index = searchIndex;
              indexing++;
              try {
                const hits = await index.matches(kind, items, query, current);
                if (index === searchIndex) {
                  if (!hits || kind !== "series" || !store.seriesAliases) return hits;
                  const needle = TVSearch.normalize(query);
                  const names = store.seriesAliases().filter(row => TVSearch.normalize(row.title).includes(needle));
                  if (!names.length) return hits;
                  const aliases = new Map(names.map(row => [row.id, row.source]));
                  const seen = new Set(hits.map(row => row.id));
                  return hits.concat(items.filter(row => aliases.get(row.id) === row.title && !seen.has(row.id)));
                }
              } finally { indexing--; artwork?.schedule(); }
            }
            return null;
          }
          async function read() {
            const retry = failed.delete(kind);
            if (retry) {
              focusNode(chip());
              enterResults = focus.version();
              done.delete(kind);
              reading.set(kind, waiting(made.body, kind));
            }
            try {
              // Signed-in viewers search the catalog's index first: the provider's full
              // title lists are 20–80 MB each and take minutes to download on a TV.
              let hits = null;
              if (topic && kind === "live") {
                hits = await TVLiveDirectory.leagueChannels(topic, profileFeed, store, visibleToViewer, current,
                  () => listing("live", null, current, true), () => categories("live"));
              } else if (profileFeed && profileFeed.search) {
                try {
                  const page = await cached(frame.searchReads, kind,
                    () => profileFeed.search(kind, query, 100), 3, 60000);
                  hits = page.items;
                }
                catch (_) { hits = null; outcomes.set(kind, "error"); }
              }
              if (!current()) return;
              if (!hits) hits = await local();
              if (!hits || !current()) return;
              // Saved titles lead their kind, so a show in My Shows is never below the fold.
              const found = kind === "live" ? hits.filter(visibleToViewer) :
                savedFirst(profileFeed ? works(hits) : deviceWorks(hits));
              localHints.set(kind, found.slice(0, 20));
              if (useLocalHints) completeLocally();
              reading.delete(kind);
              done.add(kind); failed.delete(kind);
              counts.set(kind, found.length);
              if (outcomes.get(kind) !== "error") outcomes.set(kind, found.length ? "results" : "empty");
              made.section.hidden = !found.length;
              if (!found.length) made.body.textContent = "";
              else {
                tiers.set(kind, matchTier(found, needle));
                const title = names[kind] + " matching “" + query + "”";
                const more = topic?.region && kind === "live" && profileFeed?.liveDirectory ? viewAllTile("Channels from Spain", "all-results-live",
                  () => push({type:"live", country:topic.region, category:"directory/all", discoveryOrder:true, enterGrid:true})) :
                  found.length > resultRailSize ? viewAllTile(names[kind], "all-results-" + kind,
                  () => push({type: "feed", feed: {title, items: found, shelf: "results-" + kind}})) : null;
                const label = topic && kind === "live" ? (topic.region ? "Channels from Spain" : topic.name + " channels") : names[kind];
                made.section.querySelector("h2").textContent = label + " · " + found.length.toLocaleString();
                made.fill(found.slice(0, resultRailSize), item => card(item, "results-" + kind, kind === "live" ? found : null, true), more);
              }
              if (!returning || !focus.owns(view)) arrange();
            } catch (_) {
              if (current()) {
                reading.delete(kind);
                done.add(kind); failed.add(kind);
                outcomes.set(kind, "error");
                made.section.hidden = false;
                message(made.body, "Couldn’t search " + names[kind] + ".", read);
              }
            }
            if (current()) {
              const maxOffset = Math.max(0, pane.scrollHeight - clip.clientHeight);
              if ((pane.tvOffset || 0) > maxOffset) jump(pane, maxOffset);
              if (pane.contains(document.activeElement)) window.TVFocus?.reveal(document.activeElement);
              settle();
              restore(view, null, false);
              enterIfReady(retry);
            }
          }
          readers.set(kind, read);
        });
        // Lists download one at a time (listing()), so read the quick channel list first
        // whatever the shelves' order on screen.
        searchTimer = setTimeout(() => {
          if (current()) Promise.all([readMatches().then(() => {
            done.add("matches");
            if (current()) settle();
          }), ...kinds.filter(kind => readers.has(kind)).map(kind => readers.get(kind)())]).then(() => {
            if (current()) {
              const total = Array.from(counts.values()).reduce((a,b) => a+b,0);
              frame.resultBand = Array.from(outcomes.values()).includes("error") ? "unknown" : !total ? "0" : total <= 5 ? "1_5" : "6_plus";
              if (frame.outcome !== "selected") searchOutcome(frame, Array.from(outcomes.values()).includes("error") ? "error" :
                Array.from(outcomes.values()).includes("results") ? "results" : "empty");
              restore(view, firstResult() || toPad(), true);
              enterIfReady(true);
            }
          });
        }, delay);
      }

      async function discoveryShelf(shortcuts, current) {
        const index = profileFeed.liveDirectory ? await directoryIndex().catch(() => null) : null;
        if (!current()) return;
        const genres = TVLiveDirectory.discoveryGenres(index);
        if (!genres.length) { restore(view, shortcuts.querySelector("button"), true); return; }
        const genre = genres.find(g => g.id === frame.discoveryGenre) || genres.find(g => g.id === "sports") || genres[0];
        frame.discoveryGenre = genre.id;
        const title = TVLiveDirectory.acrossTitle(genre), key = "discover-" + genre.id;
        const shelf = rail(results, title, key, {exitLeft:toPad, empty:"No channels in this selection."});
        shortcuts.after(shelf.section);
        const header = shelf.section.querySelector(".lib-section-head");
        const picker = button("Choose genre", "discovery-genre", () => {
          chooseFrom("Choose a channel genre", genres, genre.id, id => { frame.discoveryGenre = id; });
        }, "lib-chip");
        const all = button("View all", "all-" + key,
          () => push({type:"live", category:TVLiveDirectory.discoveryKey(genre.id), enterGrid:true}), "lib-chip");
        all.setAttribute("aria-label", "View all " + title);
        header.append(picker, all);
        window.TVFocus?.row(header, {edge:dir => dir[0] < 0 ? toPad() : true});
        shelf.section.tvNavigate = (dir, active) => {
          if (dir[1] < 0 && shelf.body.contains(active)) return picker;
          if (dir[1] > 0 && header.contains(active)) return shelf.body.querySelector(".lib-track")?.tvLast || shelf.body.querySelector("button");
          return null;
        };
        restore(view, null, false);
        async function load() {
          if (shelf.body.contains(document.activeElement)) focusNode(picker);
          loading(shelf.body, "Loading channels…");
          try {
            const [page, live] = await Promise.all([
              profileFeed.liveChannels({genre:genre.id, order:"discovery", limit:32, includeShopping:!!store.showShopping?.()}),
              genre.id === "sports" && index?.collections && profileFeed.sportsEvents ?
                TVLiveDirectory.liveSport(profileFeed, store, visibleToViewer, current).catch(() => []) : []
            ]);
            if (!current()) return;
            const copies = await TVLiveDirectory.discoveryCopies(profileFeed, page.items, store, visibleToViewer, current);
            if (!current()) return;
            const matches = new Map(live.slice(0, 6).map(ch => [ch.id, ch]));
            const picks = [...matches.values()].map(ch => ch.tune).concat(TVLiveDirectory.discoveryPreview(
              copies.filter(item => !matches.has(item.directoryId)), resultRailSize - matches.size));
            shelf.fill(picks, item => {
              const match = matches.get(item.directoryId);
              if (!match) return card(item, key, picks, true);
              const tile = button("", key + "/live:" + item.id, () => playSelection(item, {channels:picks, matchEvent:match.event}),
                "lib-card lib-card-wide home-text-tile");
              tile.tvItem = item;
              tile.tvPlay = () => tile.click();
              tile.append(el("small","ui-badge is-live","LIVE"), el("strong","home-tile-title",match.event.title),
                el("span","lib-card-meta", match.title));
              return tile;
            });
          } catch (_) {
            if (!current()) return;
            message(shelf.body, "Couldn’t load these channels.", load);
          }
          restore(view, picker, true);
        }
        load();
      }

      // An empty field: what to do here, and recent searches to repeat with one press (from
      // any of the viewer's devices when signed in, else from this TV).
      function idle() {
        const version = revision;
        if (frame.filter === "live") {
          const section = el("section", "lib-shelf lib-recent"), row = el("div", "lib-controls");
          section.dataset.navRow = "";
          section.append(el("h2", "", "Browse channels"), row);
          for (const topic of TVLiveDirectory.topics) row.appendChild(button(topic.name, "topic/" + topic.name,
            () => submit(topic.name), "lib-chip"));
          byIndex(row);
          results.appendChild(section);
          if (profileFeed?.liveChannels) discoveryShelf(section, () => view.current() && version === revision);
          restore(view, null, false);
        } else results.appendChild(state("Find a film, show or channel", "Type with the keys on the left. Move right past the keys to browse results.", "lib-search-idle"));
        const history = searchHistory();
        if (!history || !history.recentSearches) return;
        Promise.resolve(history.recentSearches()).then(queries => {
          if (!view.current() || version !== revision || field.value.trim() || !queries.length) return;
          const section = el("section", "lib-shelf lib-recent");
          section.dataset.navRow = "";
          section.appendChild(el("h2", "", "Recent searches"));
          const row = el("div", "lib-controls");
          queries.forEach((text, index) => row.appendChild(button(text, "recent/" + index, () => submit(text), "lib-chip")));
          if (history.clearSearchHistory) row.appendChild(button("Clear recent searches", "clear-recents", async () => {
            const clear = row.querySelector('[data-lib-key="clear-recents"]');
            if (clear.hasAttribute("aria-disabled")) return;
            clear.setAttribute("aria-disabled", "true");
            try {
              await history.clearSearchHistory();
              if (view.current() && revision === version) {
                if (section.contains(document.activeElement)) focusNode(toPad());
                section.remove();
              }
            } catch (_) {
              if (view.current() && revision === version) {
                clear.removeAttribute("aria-disabled");
                context.notice?.("Couldn’t clear recent searches. Try again.");
              }
            }
          }, "lib-chip"));
          byIndex(row);
          section.appendChild(row);
          results.appendChild(section);
        }).catch(() => {});
      }

      // A device profile can complete from the short visible result lists.
      // Use the same fallback when a catalog read fails, without requesting
      // another provider list. Never move an option under a viewer's focus.
      const localHints = new Map();
      let hintTimer = 0, hintVersion = 0, useLocalHints = false;
      cleanups.push(() => clearTimeout(hintTimer));
      function completeLocally() {
        if (hints.contains(document.activeElement)) return;
        const needle = TVSearch.normalize(field.value), ranker = TVSearch.completion(needle);
        const rows = [], seen = new Set([needle.replace(/ /g,"")]);
        for (const kind of searchOrder) {
          for (const item of localHints.get(kind) || []) {
            if (item.locked || item.hidden) continue;
            const query = presentation(item).title, name = TVSearch.normalize(query), key = name.replace(/ /g,"");
            if (!key || query.length > field.maxLength || seen.has(key)) continue;
            const score = ranker.score(name);
            if (!score) continue;
            seen.add(key);
            rows.push({query, kind, score});
          }
        }
        rows.sort((a,b) => b.score - a.score || a.query.length - b.query.length);
        showHints(rows.slice(0,4));
      }
      function suggest() {
        clearTimeout(hintTimer);
        useLocalHints = false;
        const version = ++hintVersion;
        const query = field.value.trim();
        const needle = TVSearch.normalize(query);
        if (hints.childElementCount) showHints([]);
        if (needle.length < 2) return;
        if (!profileFeed?.searchSuggestions) {
          useLocalHints = true;
          completeLocally();
          return;
        }
        const kind = frame.filter || "";
        hintTimer = setTimeout(async () => {
          const rows = await cached(frame.hintReads, kind,
            () => profileFeed.searchSuggestions(query, kind, 4), 4, 60000).catch(() => []);
          if (!view.current() || version !== hintVersion) return;
          const seen = new Set([needle.replace(/ /g,"")]);
          const choices = rows.filter(row => {
            const key = TVSearch.normalize(row.query).replace(/ /g,"");
            if (!key || seen.has(key) || kind && kind !== row.kind) return false;
            seen.add(key);
            return true;
          });
          if (choices.length) showHints(choices);
          else { useLocalHints = true; completeLocally(); }
        }, 140);
      }
      function showHints(rows) {
        const had = Array.from(hints.children).indexOf(document.activeElement);
        hints.textContent = "";
        rows.forEach((row, index) => {
          const node = button("", "hint/" + index, () => submit(row.query), "lib-hint");
          node.setAttribute("role", "option");
          node.append(el("span", "lib-hint-title", row.query), el("span", "lib-hint-kind", hintKinds[row.kind] || ""));
          hints.appendChild(node);
        });
        if (had >= 0) focusNode(hints.children[Math.min(had, hints.children.length - 1)] || toPad());
      }

      function choose(kind) {
        frame.shelfOrder = null;
        frame.filter = kind;
        Array.from(filters.children).forEach(node => node.setAttribute("aria-pressed", String(node.dataset.libKey === "filter/" + kind)));
        run(0);
        suggest();
      }
      frame.pages = frame.pages || {};
      ["", ...kinds].forEach(kind => {
        const filter = button(names[kind] || "All", "filter/" + kind, () => choose(kind), "lib-chip");
        filter.setAttribute("aria-pressed", String((frame.filter || "") === kind));
        filters.appendChild(filter);
      });
      // A space or a repeated value doesn't restart the same search.
      field.addEventListener("input", () => {
        if (field.value.trim() !== frame.query || !results.firstChild) run(220);
        suggest();
      });
      // Enter on a keyboard (or the IME's Done) is a deliberate search for recent searches.
      function submit(text) {
        if (!TVSearch.normalize(text)) return;
        clearTimeout(hintTimer);
        useLocalHints = false;
        hintVersion++;
        focusNode(chip());
        showHints([]);
        field.value = text;
        if (text.trim() !== frame.query) run(0);
        commitSearch(frame); rememberQuery(frame);
        // A deliberate submission goes to the results, but typing never moves
        // focus and a slow response must respect a later move.
        const first = firstResult();
        if (first) focusNode(first);
        else enterResults = focus.version();
      }
      function submitQuery(event) { event.preventDefault(); submit(field.value); }
      form.addEventListener("submit", submitQuery);
      field.addEventListener("keydown", event => {
        if (!event.repeat && !event.isComposing && (event.key === "Done" || event.keyCode === 65376)) submitQuery(event);
      });
      restore(view, keys.tvFirst(), false);
      if (frame.query && focus.owns(view)) focus.waitAt(view, chip());
      run(0);
      suggest();
    }

    // The keypad: Space, Delete, Clear and the three layouts on top, the layout's keys in a
    // seven-column grid below. Keys are plain buttons; OK types and focus stays put.
    function searchKeys(frame, {type, erase, clear}) {
      const host = el("div", "lib-keys");
      host.setAttribute("role", "group");
      host.setAttribute("aria-label", "Keyboard");
      const top = el("div", "lib-keys-row"), grid = el("div", "lib-keys-row lib-keys-grid");
      const key = (label, id, click, name) => {
        const node = button(label, "key/" + id, click, "lib-key");
        if (name) node.setAttribute("aria-label", name);
        return node;
      };
      const space = key("Space", "space", () => type(" "));
      space.classList.add("is-wide");
      const erasing = key("", "delete", erase, "Delete");
      erasing.classList.add("lib-key-delete");
      const modes = keypadModes.map(([id, label, name]) => {
        const node = key(label, "mode/" + id, () => draw(id), name);
        node.dataset.mode = id;
        return node;
      });
      top.append(space, erasing, key("Clear", "clear", clear), ...modes);
      function draw(mode) {
        frame.keypad = lastKeypad = keypads[mode] ? mode : "latin";
        const focused = grid.contains(document.activeElement);
        grid.textContent = "";
        grid.dir = frame.keypad === "arabic" ? "rtl" : "ltr";
        for (const char of keypads[frame.keypad]) grid.appendChild(key(char, char, () => type(char)));
        modes.forEach(node => node.setAttribute("aria-pressed", String(node.dataset.mode === frame.keypad)));
        if (focused) focusNode(grid.firstElementChild);
      }
      draw(frame.keypad || lastKeypad);
      // A press inside the seven-column grid needs no geometry reads. At its
      // upper/lower edges the pad still resolves the nearest action or hint.
      grid.tvNavigate = ([dx, dy], active) => {
        const i = Array.prototype.indexOf.call(grid.children, active);
        const step = grid.dir === "rtl" ? -dx : dx;
        if (step && (i % 7 + step < 0 || i % 7 + step >= 7)) return null;
        return grid.children[i + step + dy * 7];
      };
      host.append(top, grid);
      host.tvFirst = () => grid.firstElementChild;
      return host;
    }

    // ---- Honest facts (opus-details-1): picture quality measured by a player vs claimed by
    // the provider, observed audio/subtitle languages, ratings with their source, genre
    // chips, card badges and the Versions sheet. Every fact comes from the catalog's
    // evidence (profile-feed.js copyFacts) or the provider's own label, never guessed.

    // The catalog's genre vocabulary (genres.go).
    const genreNames = {action: "Action", adventure: "Adventure", animation: "Animation", anime: "Anime", comedy: "Comedy",
      crime: "Crime", documentary: "Documentary", drama: "Drama", family: "Family", fantasy: "Fantasy", history: "History",
      horror: "Horror", kids: "Kids", music: "Music", mystery: "Mystery", reality: "Reality", romance: "Romance",
      science_fiction: "Sci-Fi", sport: "Sport", talk: "Talk", thriller: "Thriller", war: "War", western: "Western"};
    const languageNames = (() => {
      try { return new Intl.DisplayNames(["en"], {type: "language"}); } catch (_) { return null; }
    })();
    function languageName(tag) {
      try { return (languageNames && languageNames.of(tag)) || tag; } catch (_) { return tag; }
    }

    // The provider's own labels: presentation tags from the catalog, else the edition
    // read from the provider's title ("4K-EN", "HEVC").
    function providerTokens(item) {
      const raw = (item.tags || []).join(" ") + " " + (presentation(item).labels || []).join(" ");
      return new Set(raw.toUpperCase().split(/[\s·/_|,+-]+/).filter(Boolean));
    }
    // A measured picture always wins; a claim is shown only when nothing was measured.
    function quality(item) {
      const m = item.measured;
      if (m && m.width > 0 && m.height > 0) return {label: window.TVFormat.pictureName(m.width, m.height), measured: true};
      const c = item.claimed;
      if (c && c.width > 0 && c.height > 0) return {label: window.TVFormat.pictureName(c.width, c.height), measured: false};
      const tokens = providerTokens(item);
      const label = tokens.has("8K") ? "8K" : ["4K", "UHD", "2160P", "3840P"].some(t => tokens.has(t)) ? "4K" :
        ["FHD", "1080P"].some(t => tokens.has(t)) ? "1080p" : tokens.has("720P") ? "720p" : tokens.has("HD") ? "HD" : "";
      return label ? {label, measured: false} : null;
    }
    // Codec, HDR and Atmos only ever come from the provider's label: AVPlay exposes no
    // trustworthy HDR or Atmos signal, so these are always shown as claims.
    function claims(item) {
      const tokens = providerTokens(item), out = [];
      if (["HEVC", "H265", "X265"].some(t => tokens.has(t))) out.push("HEVC");
      if (tokens.has("DV") || tokens.has("DOVI")) out.push("Dolby Vision");
      else if (tokens.has("HDR") || tokens.has("HDR10")) out.push("HDR");
      if (tokens.has("ATMOS")) out.push("Atmos");
      return out;
    }
    const householdOrder = ["ar", "fa", "en"];
    function byHousehold(a, b) {
      const rank = tag => { const i = householdOrder.indexOf(tag.split("-")[0]); return i < 0 ? 9 : i; };
      return rank(a) - rank(b);
    }
    // [{label, claimed}] for one copy: quality, provider claims, then languages a player
    // actually read from the file ("Arabic subs", "Persian audio").
    function factList(item, version = false) {
      const facts = [];
      const q = quality(item);
      if (q) facts.push({label: q.label, claimed: !q.measured});
      for (const label of claims(item)) facts.push({label, claimed: true});
      const subs = (item.subtitleLanguages || []).slice().sort(byHousehold).slice(0, 3);
      for (const tag of subs) facts.push({label: languageName(tag) + " subs", claimed: false});
      const audio = (item.audioLanguages || []).filter(tag => version || tag.split("-")[0] !== "en").sort(byHousehold).slice(0, 2);
      for (const tag of audio) facts.push({label: languageName(tag) + " audio", claimed: false});
      if (version && !audio.length && !subs.length) {
        const raw = item.providerTitle || item.title || "";
        const tokens = presentation(item).labels || [];
        const lang = tokens.find(tag => languageCodes.has(tag));
        if (lang && tokens.some(t => ["SUB", "SUBS", "HARDSUB", "HARDSUBS"].includes(t))) {
          facts.push({label: languageName(lang.toLowerCase()) + " subs", claimed:true});
        } else if (tokens.includes("IR") && /دوبله(?: فارسی)?[)\]]?$/.test(raw)) {
          facts.push({label:"Persian dub", claimed:true});
        }
      }
      return facts;
    }
    function factChips(facts, className) {
      const row = el("span", className || "lib-facts");
      for (const fact of facts) row.appendChild(el("span", "lib-fact" + (fact.claimed ? " is-claimed" : ""), fact.label));
      return row;
    }
    // One rating, with where it comes from. A provider's flat 10 is a placeholder.
    function ratingOf(item) {
      if (Number(item.tmdbRating) > 0) return {value: Math.round(item.tmdbRating * 10) / 10, source: "TMDB"};
      const value = Number(item.rating);
      if (value > 0 && value < 9.95) return {value: Math.round(value * 10) / 10, source: "provider"};
      return null;
    }
    function ratingNode(item) {
      const rating = ratingOf(item);
      if (!rating) return null;
      // D3/V5: "★ 6.4" and nothing else; the source word read as part of the number.
      const node = el("span", "lib-rating", window.TVFormat.rating(rating.value));
      node.title = rating.source;
      return node;
    }
    // One flag at most. Artwork already carries the provider's own "4K ULTRA HD" banners, so a
    // card flags only what was measured (4K/8K decoded by a player), else NEW (added in the
    // last 7 days, except on a row that is already about what's new). Claims stay on Details.
    // A saved show's new episode outranks both ("New S2 E6").
    function cardBadges(item, cover, shelf, fresh) {
      if (item.kind !== "movie" && item.kind !== "series") return;
      const now = Date.now(), q = quality(item);
      let flag = null;
      if (fresh) flag = {label: freshLabel(fresh), fresh: true, episode: true};
      else if (q && q.measured && (q.label === "4K" || q.label === "8K")) flag = {label: q.label};
      else if (item.addedAt > 0 && item.addedAt <= now + 86400000 && now - item.addedAt < 7 * 86400000 &&
        !String(shelf || "").startsWith("discover-new")) flag = {label: "NEW", fresh: true};
      if (!flag) return;
      const row = el("span", "lib-flags" + (flag.episode ? " is-episode" : ""));
      row.setAttribute("aria-hidden", "true");
      row.appendChild(el("span", "lib-flag" + (flag.fresh ? " is-new" : ""), flag.label));
      cover.appendChild(row);
    }
    // Open Movies or Series on one of their categories, e.g. "@genre:comedy", over the
    // current page: Back returns here. The grid takes focus once it has loaded.
    function openCategory(kind, category) {
      if ((kind !== "movie" && kind !== "series") || typeof category !== "string" || !category) return;
      push({type: kind, section: kind, category, enterGrid: true});
    }
    // Focusable genre chips for a signed-in catalog title (genres.go ids).
    function genreChips(item) {
      if (!profileFeed || !profileFeed.genres || (item.kind !== "movie" && item.kind !== "series") || !Array.isArray(item.genres)) return null;
      const ids = item.genres.filter(id => Object.prototype.hasOwnProperty.call(genreNames, id)).slice(0, 3);
      if (!ids.length) return null;
      const row = el("div", "lib-controls lib-genre-chips");
      for (const id of ids) row.appendChild(button(genreNames[id], "genre-chip/" + id, () => openCategory(item.kind, "@genre:" + id), "lib-chip"));
      return row;
    }

    // Which copy Play uses: the one watched last, else the best picture (measured over
    // claimed); the opened copy wins ties, since the viewer chose it.
    function versionScore(copy) {
      const m = copy.measured, c = copy.claimed;
      if (m) return m.width * m.height;
      if (c) return c.width * c.height * .99;
      const q = quality(copy);
      return q ? ({"8K": 7680 * 4320, "4K": 3840 * 2160, "1080p": 1920 * 1080, "720p": 1280 * 720, "HD": 1280 * 720}[q.label] || 1) * .98 : 0;
    }
    // ---- One card per work (opus-editions, editions.js). Signed-in lists collapse copies
    // of one work into one card; the copies behind a shown card are kept here, never on
    // the item, which favorites and progress store whole.
    const editionsOf = new WeakMap();
    // The TV's primary audio language ("ar"), when the TV says (Settings › Sound).
    function viewerLanguage() {
      const value = window.TVPlatform?.menuValue(window, "PRIMARY_AUDIO_LANGUAGE_KEY");
      if (typeof value !== "string" || !value || value.length > 40) return "";
      try { return Intl.getCanonicalLocales(value.trim().replace(/_/g, "-"))[0].split("-")[0].toLowerCase(); }
      catch (_) { return ""; }
    }
    const prefixLanguages = {GR: "el", UK: "en", US: "en", GB: "en", IR: "fa", QC: "fr"};
    const prefixLanguage = code => prefixLanguages[code] || (languageCodes.has(code) ? code.toLowerCase() : "");
    // The language a title's provider prefix names, as a word ("IR - …" → "Persian"); English
    // and market codes without one language say nothing. Details and Versions show this word
    // instead of the code (D3: never ISO codes).
    function listedLanguage(labels) {
      for (const code of labels || []) {
        const tag = prefixLanguage(code);
        if (tag && tag !== "en") return languageName(tag);
      }
      return "";
    }
    // A copy is in a language only when a player measured that audio track. A provider or
    // section prefix ("IR - …", "AR - …") never says what is spoken, and a measured list that is
    // empty or unlabelled ("und") says nothing either (catalog handoff, ui-av-backend).
    function speaks(copy, language) {
      const tracks = copy.audioLanguages;
      return Array.isArray(tracks) && tracks.some(tag => tag.split("-")[0] === language);
    }
    // Watched last, else the best picture, else the viewer's language, else the list's order.
    function pickVersion(copies) {
      if (window.TVEditions) {
        return window.TVEditions.choose(copies, {progress: copy => store.progress(copy), score: versionScore,
          language: viewerLanguage(), speaks});
      }
      let last = null, lastAt = 0;
      for (const copy of copies) {
        const p = store.progress(copy);
        if (p && p.playedAt > lastAt && (p.position > 0 || p.completed)) { last = copy; lastAt = p.playedAt; }
      }
      if (last) return {copy: last, why: "last"};
      let best = copies[0], score = versionScore(copies[0]);
      for (const copy of copies.slice(1)) {
        const value = versionScore(copy);
        if (value > score) { best = copy; score = value; }
      }
      return {copy: best, why: best === copies[0] ? "" : "best"};
    }
    // One shown card per work for a list read in one go. A grouped card is a shallow copy
    // of its chosen copy, so a cached page's objects never carry another list's grouping.
    function works(items) {
      if (!profileFeed || !window.TVEditions) return items;
      return window.TVEditions.group(items).map(group => {
        if (group.copies.length === 1) return group.copies[0];
        const shown = {...pickVersion(group.copies).copy};
        editionsOf.set(shown, group.copies);
        return shown;
      });
    }
    // Device viewers have no catalog to say which copies are one work, so Search files copies
    // with the same clean title and explicit year (cx-names' TVLibrary.deviceWorkKey) under one
    // card, at its best-ranked copy's place; the others are in Details › Versions (critic C9).
    // Only the strongest hits are grouped: a one-letter query can match tens of thousands.
    function deviceWorks(items) {
      const keyOf = window.TVLibrary && window.TVLibrary.deviceWorkKey;
      if (typeof keyOf !== "function") return items;
      const groups = new Map(), out = [], limit = Math.min(items.length, 600);
      for (let i = 0; i < limit; i++) {
        const key = keyOf(items[i]);
        if (!key) { out.push(items[i]); continue; }
        const group = groups.get(key);
        if (group) group.push(items[i]);
        else { const fresh = [items[i]]; groups.set(key, fresh); out.push(fresh); }
      }
      const shown = out.map(entry => {
        if (!Array.isArray(entry)) return entry;
        if (entry.length === 1) return entry[0];
        const item = {...pickVersion(entry).copy};
        editionsOf.set(item, entry);
        return item;
      });
      return limit < items.length ? shown.concat(items.slice(limit)) : shown;
    }
    // A paged list's works: each page's copies join the cards already shown, whose count
    // updates in place; only new works become new cards. A card keeps the copy it showed.
    function pagedWorks(host) {
      if (!profileFeed || !window.TVEditions) return items => items;
      const collected = window.TVEditions.collector(), shown = new Map();
      return items => {
        const {started, grown} = collected.add(items);
        for (const group of grown) {
          const item = shown.get(group);
          if (!item) continue;
          for (const node of host.querySelectorAll(".lib-card")) if (node.tvItem === item) versionsNote(node, group.copies.length);
        }
        return started.map(group => {
          const item = {...pickVersion(group.copies).copy};
          shown.set(group, item);
          editionsOf.set(item, group.copies);
          return item;
        });
      };
    }
    // The small "4 versions" line under a card's title.
    function versionsNote(node, count) {
      let note = node.querySelector(".lib-card-versions");
      if (count < 2) { note?.remove(); return; }
      if (!note) {
        // A late edition on a subsequent page must not grow a virtual row.
        const cover = node.dataset.libKey?.startsWith("browse/") && node.querySelector(".lib-art");
        note = (cover || node).appendChild(el("span", "lib-card-versions"));
      }
      note.textContent = count + " versions";
    }

    // ---- Saved shows and films (opus-show-favorites, favorites.js). A favorite follows the
    // work: every copy's card carries the mark, and holding OK on a movie or series card
    // saves or removes it (launch.js calls tvHold) without opening Details.
    const Saved = window.TVFavorites;
    let savedLookup = null, onSavedChange = null;
    const freshShows = new Map();        // a saved show's identity → its new episode (this session)
    const savedTitle = kind => kind === "series" ? "My Shows" : "My Movies";
    function forgetSaved() { savedLookup = null; }
    function savedMatch(item, copies) {
      if (!item || !["movie", "series", "live"].includes(item.kind)) return null;
      if (!savedLookup) {
        const rows = store.favorites();
        savedLookup = Saved ? Saved.index(rows) :
          {match: (x, more) => rows.find(row => [x].concat(more || []).some(copy => identity(copy) === identity(row))) || null};
      }
      return savedLookup.match(item, copies || editionsOf.get(item)) || store.savedCopy?.(item);
    }
    // A saved show's new episode until this TV plays it; another device's play is the next
    // check's to see.
    function freshEpisode(row) {
      const key = identity(row), latest = freshShows.get(key);
      if (!latest) return null;
      const played = store.progress({kind: "episode", id: latest.id});
      if (played && (played.completed || played.position > 0)) { freshShows.delete(key); return null; }
      return latest;
    }
    function freshFor(item) {
      const row = freshShows.size ? savedMatch(item) : null;
      return row ? freshEpisode(row) : null;
    }
    // The saved mark and the new-episode flag on a card already on screen.
    function paintSaved(node) {
      const item = node.tvItem, cover = item && node.querySelector(".lib-art");
      if (!cover || (item.kind !== "movie" && item.kind !== "series")) return;
      const saved = !!savedMatch(item), mark = cover.querySelector(".lib-saved");
      // Everything on Favorites is saved, so its cards carry no star.
      if (saved && !mark && node.tvShelf !== "favorites") cover.insertBefore(savedMark(), cover.querySelector(".lib-flags"));
      else if (!saved && mark) mark.remove();
      const fresh = saved && item.kind === "series" ? freshFor(item) : null, flags = cover.querySelector(".lib-flags");
      if (!!fresh === !!flags?.classList.contains("is-episode") && (!fresh || flags.textContent === freshLabel(fresh))) return;
      flags?.remove();
      cardBadges(item, cover, node.tvShelf, fresh);
    }
    function savedMark() {
      const mark = el("span", "lib-saved", "★");
      mark.setAttribute("aria-hidden", "true");
      return mark;
    }
    const freshLabel = episode => "New " + episodeLabel(episode);
    function repaintSaved() {
      for (const node of root.querySelectorAll(".lib-card")) if (node.tvItem) paintSaved(node);
    }
    // Teach the gesture where it pays: in the toast after saving from Details, a few times,
    // until the viewer has used it once.
    const holdHintKey = "openiptv.tv.hint.hold-ok.v1";
    function holdHint(used) {
      let state = {};
      try { state = JSON.parse(localStorage.getItem(holdHintKey) || "{}") || {}; } catch (_) { state = {}; }
      const show = !used && !state.used && (state.shown || 0) < 3;
      if (used) state.used = true;
      else if (show) state.shown = (state.shown || 0) + 1;
      try { localStorage.setItem(holdHintKey, JSON.stringify(state)); } catch (_) { /* Hints are optional. */ }
      return show;
    }
    function savedNotice(item, saved, fromDetails) {
      const hint = saved && fromDetails && holdHint(false) ? "Next time, hold OK on its card" : undefined;
      // V75: one name for the feature everywhere: the rail, the Details button and this toast say Favorites.
      context.notice?.(saved ? "Added to Favorites" : "Removed from Favorites", {icon: saved ? "star" : "check", hint});
    }
    // Hold OK: save or remove the focused card's title. Every card of the work updates.
    function toggleSaved(node) {
      const item = node.tvItem;
      if (!item || (item.kind !== "movie" && item.kind !== "series") || !node.isConnected) return;
      const was = !!savedMatch(item), copies = editionsOf.get(item);
      // The copies behind a collapsed card count: a work saved on its Arabic copy is removed
      // from the English card, never saved a second time.
      if (store.toggleFavorite(item, copies) === null) {
        context.notice?.("Couldn’t reach your profile to save this title. Try again.");
        return;
      }
      forgetSaved();
      const now = !!savedMatch(item);
      if (now === was) return;
      holdHint(true);
      repaintSaved();
      savedNotice(item, now, false);
      onSavedChange?.();
    }
    // Account favorites from the viewer's other devices, read at most every 15 s.
    function refreshSaved() {
      if (!store.refreshFavorites) return Promise.resolve(false);
      const before = store.favorites();
      return store.refreshFavorites().then(() => {
        forgetSaved();
        const after = store.favorites();
        const changed = after.length !== before.length || after.some((row, i) => identity(row) !== identity(before[i]));
        if (changed) repaintSaved();
        return changed;
      });
    }
    // Saved titles of one kind for My Shows / My Movies: one per work, in the order that
    // helps (favorites.js order), showing the copy the viewer actually watches.
    function savedOf(kind, continuing) {
      const rows = localItems("favorites").filter(item => item.kind === kind);
      const unique = Saved ? Saved.unique(rows) : rows;
      const history = kind === "series" ? episodeHistory(continuing) : [];
      const place = Saved && kind === "series" ? Saved.frontiers(history) : () => null;
      const watchedAt = item => {
        if (kind === "series") return place(item)?.at || 0;
        const p = store.progress(item);
        return p && p.playedAt || 0;
      };
      const ordered = Saved ? Saved.order(unique, {savedAt, lastAt: watchedAt,
        fresh: item => kind === "series" && !!freshEpisode(item),
        finished: item => kind === "movie" && !!store.progress(item)?.completed}) : unique;
      return {rows: ordered.map(item => kind === "series" ? watchedCopy(item, place(item)) : item), place};
    }
    function savedFirst(rows) {
      // A broad query can match thousands of titles. Preserve index order directly
      // when the viewer has no favorites to promote.
      if (!rows.length || (savedLookup?.size ?? store.favorites().length) === 0) return rows;
      const saved = [], rest = [];
      for (const row of rows) (savedMatch(row) ? saved : rest).push(row);
      return saved.length ? saved.concat(rest) : rows;
    }
    function savedAt(item) {
      return item.savedAt || store.savedAt?.(item) || 0;
    }
    // Episode rows that say where the viewer is in each show: Continue watching (any device)
    // and every episode this TV played.
    // Episodes played here come from the provider, without their show's work identity; the
    // account's rows carry it. Remember it by series ID so a local play keeps the link.
    const seriesWorks = new Map();
    function episodeHistory(continuing) {
      for (const item of continuing) {
        if (item.kind !== "episode" || !item.seriesId || !item.seriesWork) continue;
        seriesWorks.delete(String(item.seriesId));
        seriesWorks.set(String(item.seriesId), item.seriesWork);
        if (seriesWorks.size > 500) seriesWorks.delete(seriesWorks.keys().next().value);
      }
      const work = row => row.seriesWork || seriesWorks.get(String(row.seriesId));
      const rows = [];
      for (const item of continuing) {
        if (item.kind !== "episode" || !item.seriesId) continue;
        const progress = store.progress(item);
        const at = Math.max(progress?.playedAt || 0, item.accountSourceOrigin?.playedAt || 0, item.accountProgress?.playedAt || 0);
        rows.push({seriesId: item.seriesId, seriesWork: work(item), season: item.season, number: item.number,
          playedAt: at, next: item.continuationType === "NEXT"});
      }
      return rows.concat((store.episodeHistory?.() || []).map(row => ({...row, seriesWork: work(row)})));
    }
    // A show saved on one copy and watched on another (an Arabic-subtitled edition, say)
    // opens the copy being watched, so Details resumes the right episode.
    function watchedCopy(item, place) {
      if (!place || !place.seriesId || String(place.seriesId) === String(item.id)) return item;
      const copy = {...item, id: String(place.seriesId), title: item.title};
      for (const field of ["catalogId", "accountScope", "accountProviderId", "addedAt", "providerTitle", "recommendation", "allowedActions", "reason"]) delete copy[field];
      return copy;
    }

    // Where the viewer left off in one copy: a movie's time left, or a series' episode.
    function leftOff(copy) {
      if (copy.kind === "series") {
        const row = store.continuing().find(entry => entry.kind === "episode" && entry.seriesId === copy.id);
        return row ? [episodeLabel(row), progressLabel(store.progress(row), row)].filter(Boolean).join(" · ") : "";
      }
      return progressLabel(store.progress(copy));
    }

    // The Versions sheet: a panel over Details, not a page, so the title stays in view.
    // It lives on <body>, outside the scrolling library root, so focusing a row never
    // scrolls Details and no page rule can turn it back into a block in the flow. Focus is
    // scoped to it; Back (library back()) closes it and focus returns to the button.
    function versionSheet(copies, chosen, choose, opener) {
      closeSheet();
      const panel = el("div", "lib-sheet");
      panel.setAttribute("role", "dialog");
      panel.setAttribute("aria-label", "Versions");
      const title = el("h2", "", "Versions");
      title.appendChild(el("span", "lib-sheet-count", " · " + copies.length));
      panel.appendChild(title);
      // Ten copies outgrow the panel: the list slides inside its own clip, by transform.
      const {clip, track: list} = slider("y", "lib-sheet-clip", "lib-sheet-list");
      copies.forEach(copy => {
        const row = button("", "version/" + identity(copy), () => { closeSheet(); choose(copy); }, "lib-sheet-row");
        // A row: what tells copies apart (picture, codec, languages, running time); the copy
        // Play uses carries the mint check. The provider's own name is shown here and only
        // here (D5), small, because it is what disambiguates two otherwise equal copies.
        const isChosen = identity(copy) === identity(chosen);
        row.classList.toggle("is-chosen", isChosen);
        if (isChosen) row.setAttribute("aria-current", "true");
        const head = el("span", "lib-sheet-head");
        // The version facts (upstream): quality, claims, measured or listed languages.
        const known = factList(copy, true);
        head.appendChild(factChips(known, "lib-facts"));
        const raw = copy.providerTitle || copy.title || "";
        const spoken = known.some(fact => / (?:subs|audio|dub)$/.test(fact.label));
        const words = window.TVFormat.meta(spoken ? "" : listedLanguage(vodLabel(raw).labels),
          copy.duration > 0 && minutes(copy.duration / 1000), leftOff(copy));
        if (words) head.appendChild(el("span", "lib-sheet-time", words));
        row.appendChild(head);
        const name = el("span", "lib-sheet-name", raw);
        name.dir = "auto";
        row.appendChild(name);
        if (isChosen) row.append(icon("check"), el("span", "lib-visually-hidden", "Play uses this"));
        list.appendChild(row);
      });
      panel.appendChild(clip);
      byIndex(list);
      panel.tvNavigate = () => true;          // edges stay put; nothing behind the sheet is reachable
      document.body.appendChild(panel);
      openSheet = {panel, opener, release: window.TVFocus?.ownDialog(panel, closeSheet)};
      focusNode(list.querySelector('[data-lib-key="version/' + identity(chosen) + '"]') || list.firstElementChild);
      return panel;
    }
    // `refocus` false when the page itself is being replaced (render, destroy).
    function closeSheet(refocus = true) {
      if (!openSheet) return false;
      const {panel, opener, release} = openSheet;
      openSheet = null;
      panel.remove();
      release?.();
      if (refocus && opener) {
        const target = opener.isConnected ? opener : focus.find(opener.dataset.libKey);
        focusNode(target || root.querySelector(".lib-actions button") || window.TVFocus?.exitLeft());
      }
      return true;
    }

    function detail(view) {
      const frame = view.frame;
      let item = frame.item;
      root.classList.add("lib-mode-detail");
      const backdrop = el("div", "lib-backdrop");
      backdrop.setAttribute("aria-hidden", "true");
      root.appendChild(backdrop);
      const header = heading(item.title);
      // The remote has Back; a "‹ Back" control only pushed the title down (V51).
      header.querySelector(".lib-back")?.remove();
      const hero = el("div", "lib-detail");
      const poster = el("div", "lib-detail-art");
      const copy = el("div", "lib-detail-copy");
      // A store page: one metadata line (with the copy's facts as badges), one row of
      // actions, the description, then credits (V50, V53). A series lists its episodes
      // right under the description and keeps its credits for after them.
      const sub = el("p", "lib-detail-meta");
      const plot = el("p", "lib-plot");
      plot.dir = "auto";
      const credits = el("dl", "lib-credits");
      const actions = el("div", "lib-controls lib-actions");
      const extra = el("section", "lib-detail-extra");
      const after = el("div", "lib-detail-after");
      // Facts about the copy Play uses ride at the end of the metadata line.
      const facts = el("span", "lib-detail-facts");
      copy.append(sub, actions, plot);
      if (item.kind === "series") after.appendChild(credits);
      else copy.appendChild(credits);
      if (item.reason) copy.insertBefore(el("p", "lib-stage-kind", item.reason), sub);
      hero.append(poster, copy);
      root.append(hero, extra, after);
      root.classList.toggle("lib-detail-series", item.kind === "series");
      let primary = item.kind === "series" ? null : item;
      let ordered = frame.episodes || [], seriesData;
      let shownBackdrop = "";
      // Every copy of this movie or series (this one first) once the catalog answers, and
      // the identity of the copy a movie's Play uses ("" = this one).
      // A signed-out Search card's copies (deviceWorks) list the shown copy first, as the
      // catalog's Versions do; each copy appears once (review R3).
      const grouped = !profileFeed && editionsOf.get(item);
      let copies = grouped && grouped.length > 1 ? [item].concat(grouped.filter(copy => identity(copy) !== identity(item))) : [],
        picked = frame.version || "";
      const pickedCopy = () => picked && copies.find(copy => identity(copy) === picked) || item;

      function paintBackdrop(url, isBackdrop) {
        if (!url || url === shownBackdrop || !/^https?:\/\//i.test(url)) return;
        shownBackdrop = url;
        backdrop.textContent = "";
        backdrop.classList.toggle("is-poster", !isBackdrop);
        backdrop.classList.toggle("is-logo", item.kind === "live");
        const img = picture(url, isBackdrop ? 1280 : 780);
        img.loading = "eager";
        backdrop.appendChild(img);
      }

      function describe(value) {
        const raw = frame.item.providerTitle || frame.item.title;
        item = withProviderDetails(frame.item, value);
        const display = presentation(item);
        // The headline is the card's title. A device-only detail read can rename the work to
        // its original-language title ("Nameja gredzens" behind a "The Pagan King" card);
        // only a catalog display title, or a listing without a real title, defers to it.
        const listed = frame.item.title && frame.item.title !== "Series" && !item.displayTitle ? presentation(frame.item).title : "";
        const title = listed || display.title;
        header.querySelector("h1").textContent = title;
        header.querySelector("h1").dir = "auto";
        header.classList.toggle("is-long", title.length > 30);
        poster.textContent = "";
        poster.appendChild(art(item, title, 342));
        backdrop.classList.toggle("is-empty", !item.backdrop && !item.image);
        if (item.backdrop) paintBackdrop(item.backdrop, true);
        else if (item.image) paintBackdrop(item.image, false);
        // One metadata line (D3): ★ rating · year · running time · genres · language, then the
        // facts of the copy Play uses as badges. An episode leads with its show and number;
        // a channel says what it is. Never ISO codes: a provider's "IR" reads "Persian".
        sub.textContent = "";
        const rating = ratingNode(item);
        if (rating) sub.appendChild(rating);
        const chips = genreChips(item);       // catalog genres are links in the credits instead
        const line = window.TVFormat.meta(item.kind === "live" ? names.live : item.seriesTitle, episodeLabel(item), display.year,
          item.duration > 0 && minutes(item.duration / 1000), !chips && window.TVFormat.genres(item.genre),
          item.kind === "live" ? "" : listedLanguage(display.labels));
        if (line) sub.appendChild(el("span", "lib-detail-line", line));
        sub.appendChild(facts);
        if (copies.length) {                               // keep this copy's entry current
          const at = copies.findIndex(copy => identity(copy) === identity(item));
          copies[at < 0 ? 0 : at] = item;
        }
        showFacts(item.kind === "movie" ? pickedCopy() : item);
        plot.textContent = item.plot || "";
        plot.hidden = !item.plot;
        // Credits name people and genres only; the provider's raw title lives in Versions (D5).
        const focusedCredit = credits.contains(document.activeElement) ? document.activeElement.dataset.libKey : null;
        credits.textContent = "";
        // The show's local name when the episodes taught it an English one (cx-names C2), as a
        // store-page credit; never the provider's raw title (D5: that lives in Versions).
        if (item.episodeSeriesTitle) {
          const local = vodLabel(raw).title;
          if (local && local !== title) credits.append(el("dt", "", "Also listed as"), el("dd", "", local));
        }
        const director = people(item.director);
        if (director) credits.append(el("dt", "", "Director"), el("dd", "", director));
        const cast = String(item.cast || "").trim();
        if (cast) {
          const castNode = el("dd", "lib-credits-cast", cast);
          castNode.dir = "auto";
          credits.append(el("dt", "", "Cast"), castNode);
        }
        if (chips) {
          const links = el("dd");
          links.appendChild(chips);
          credits.append(el("dt", "", "Genres"), links);
        }
        credits.hidden = !credits.children.length;
        after.hidden = credits.hidden || !after.contains(credits);
        if (focusedCredit) {
          const escaped = typeof CSS !== "undefined" && CSS.escape ? CSS.escape(focusedCredit) : focusedCredit.replace(/["\\]/g, "\\$&");
          focusNode(credits.querySelector('[data-lib-key="' + escaped + '"]') || root.querySelector(".lib-actions button"));
        }
      }

      function showFacts(copy) {
        facts.textContent = "";
        const list = factList(copy);
        if (!list.length) return;
        // A claim (provider's label) stays outlined and a measurement solid, but badges never
        // need a legend (V52); Versions says which copy is which.
        facts.appendChild(factChips(list));
      }

      // The other copies of a signed-in movie or series. A movie plays the copy watched
      // last, else the best; the sheet lists them all. A series version opens its own page.
      async function loadVersions() {
        const source = frame.item;
        if ((source.kind !== "movie" && source.kind !== "series") || !profileFeed || !profileFeed.versions || !linked(source)?.accountScope) return;
        try {
          const others = await cached(detailCache, "versions:" + identity(source), () => profileFeed.versions(source), 5, 5 * 60000);
          if (!view.current()) return;
          copies = [item].concat(others);
          store.linkVersions?.(copies);
          if (!others.length) return;
          if (item.kind === "movie") {
            if (!picked || !copies.some(copy => identity(copy) === picked)) picked = identity(pickVersion(copies).copy);
            primary = pickedCopy();
            showFacts(primary);
          }
          buttons();
        } catch (_) { /* The title plays as opened. */ }
      }
      function openVersions(opener) {
        const chosen = item.kind === "movie" && primary ? primary : item;
        versionSheet(copies, chosen, copy => {
          if (copy.kind === "series") {
            if (identity(copy) !== identity(item)) details(copy);
            return;
          }
          frame.version = picked = identity(copy);
          primary = pickedCopy();
          showFacts(primary);
          buttons();
          start(copy, {copyKeys:copyKeys(copies)});
        }, opener);
      }

      // Overlay the catalog's episode names, stills, air dates, filler flags and skip
      // segments on the provider's episodes; playback ids and URLs stay the provider's.
      async function enrichEpisodes(data) {
        if (data.enriched || !profileFeed || !profileFeed.episodes || !linked(item)) return;
        try {
          const read = readWithDeadline(profileFeed.episodes(item), 2500, null);
          cleanups.push(read.finish);
          const extra = await read.promise;
          if (!extra || !extra.size) return;
          for (const season of data.seasons) for (const episode of season.episodes) {
            const found = extra.get(String(episode.id));
            if (!found) continue;
            if (found.title) episode.catalogTitle = found.title;
            if (found.plot && !episode.plot) episode.plot = found.plot;
            if (found.image) episode.still = found.image;
            if (found.airDate) episode.airDate = found.airDate;
            if (found.filler) episode.filler = found.filler;
            if (found.segments.length) episode.segments = found.segments;
            if (found.subtitleTracks) episode.subtitleTracks = found.subtitleTracks;
          }
          data.enriched = true;
        } catch (_) { /* The provider's episodes stand on their own. */ }
      }

      function playEpisode(episode, restart) {
        const index = ordered.findIndex(row => identity(row) === identity(episode));
        start(episode, {startOver: !!restart, episodes: ordered, copyKeys:copyKeys(copies),
          nextItem: index >= 0 ? ordered[index + 1] : undefined});
      }

      function buttons() {
        const old = actions.contains(document.activeElement) && document.activeElement.dataset.libKey;
        // Detail metadata and versions arrive independently. Keep the primary
        // control mounted so those updates do not blur Play and force a refocus.
        const keepPlay = primary && actions.firstElementChild?.dataset.libKey === "play" && actions.firstElementChild;
        if (keepPlay) {
          while (keepPlay.nextSibling) keepPlay.nextSibling.remove();
        } else actions.textContent = "";
        if (primary) {
          const progress = store.progress(primary);
          const resume = progress && progress.position > 0 && !progress.completed;
          // The channel already plays in the corner: the button brings it back (F17).
          const tuned = primary.kind === "live" && context.isPreview?.() && context.playing?.()?.id === primary.id;
          const action = primary.kind === "live" ? tuned ? "Back to full screen" : "Watch live" : resume ? "Resume" : "Play";
          // With several copies, Play names the one it uses ("Resume · 1080p").
          const which = primary.kind === "movie" && copies.length > 1 && quality(primary);
          const suffix = primary.kind === "episode" && item.kind === "series" ? " " + episodeLabel(primary) :
            which ? " · " + which.label : "";
          const play = restart => primary.kind === "episode" ? playEpisode(primary, restart) :
            start(primary, {startOver: !!restart, copyKeys:copyKeys(copies)});
          if (!keepPlay) actions.appendChild(button(action + suffix, "play", () => play(false), "lib-button lib-primary"));
          else if (keepPlay.textContent !== action + suffix) keepPlay.textContent = action + suffix;
          // markPlaying relabels it when this channel starts or stops playing in a window.
          actions.firstElementChild.tvLiveId = primary.kind === "live" ? primary.id : undefined;
          if (resume) actions.appendChild(actionButton("Start over", "start-over", () => play(true), "restart"));
        }
        // One row, one height (V50): Play · Start over · Favorite · Mark watched · Versions,
        // then what only some titles have. Toggles keep their width when they flip (V44):
        // the short label changes, the screen-reader name says what OK will do.
        if (item.kind !== "episode") {
          // A movie or series is saved when any copy of its work is (favorites.js).
          const vod = item.kind === "movie" || item.kind === "series";
          const saved = vod ? !!savedMatch(item, copies) : store.favorites().some(row => identity(row) === identity(item));
          actions.appendChild(actionButton(saved ? "Favorited" : "Favorite", "favorite", () => {
            if (store.toggleFavorite(item, copies) === null) {
              context.notice?.("Couldn’t reach your profile to save this title. Try again.");
              return;
            }
            forgetSaved();
            if (vod) savedNotice(item, !!savedMatch(item, copies), true);
            buttons();
          }, "star", {name: saved ? "Remove from Favorites" : "Add to Favorites", pressed: saved, filled: saved}));
        }
        if (item.kind === "episode" || item.kind === "movie") {
          const progress = store.progress(item);
          const watched = progress && progress.completed;
          actions.appendChild(actionButton(watched ? "Watched" : "Mark watched", "watched", () => {
            const duration = (progress && progress.duration) || Math.round((item.duration || 0) / 1000);
            const index = ordered.findIndex(row => identity(row) === identity(item));
            store.setProgress(item, {completed: !watched, position: watched ? 0 : duration, duration},
              index >= 0 ? ordered[index + 1] : undefined);
            buttons();
          }, "check", {name: watched ? "Mark unwatched" : "Mark watched", pressed: !!watched}));
        }
        if (copies.length > 1) {
          const versions = actionButton("Versions · " + copies.length, "versions", () => openVersions(versions), "layers");
          actions.appendChild(versions);
        }
        if (activity && activity.rate && (item.kind === "movie" || item.kind === "series") && linked(item)?.accountScope) {
          const ratings = [{id: "not_my_thing", name: "Not for me"}, {id: "liked_it", name: "I like this"},
            {id: "loved_it", name: "Love this"}, {id: "clear_rating", name: "Clear rating"}];
          if (activity.lastRating) frame.rating = activity.lastRating(item);
          const current = ratings.find(row => row.id !== "clear_rating" && row.id === frame.rating);
          actions.appendChild(actionButton(current ? current.name : "Rate", "rate", () => {
            chooseFrom("Rate this title", ratings, frame.rating, value => {
              if (activity.rate(item, value, frame.origin, "details")) frame.rating = value === "clear_rating" ? "" : value;
              frame.focus = "rate";
            });
          }, "heart", {name: current ? "Your rating · " + current.name : "Rate this title",
            pressed: !!current, filled: current && current.id !== "not_my_thing"}));
        }
        if (item.allowedActions?.length && activity) {
          const hide = activity.lastHide?.();
          const hidden = hide && (hide.media === item.catalogId || (hide.work && hide.work === item.recommendation?.canonical_work_id));
          // "Options", as on the Home stage; screen readers still hear what they are for.
          const options = actionButton(hidden ? "Undo hide" : "Options", "rec-options", () => {
            if (hidden) activity.undoHide(hide.id);
            else recommendationOptions(item, options);
          }, hidden ? "restart" : "more", {name: hidden ? "Undo hide" : "Recommendation options"});
          actions.appendChild(options);
        }
        if (item.kind === "live") {
          actions.appendChild(actionButton("Hide channel", "hide", () => {
            store.hideChannel(item, true);
            back();
            // Say so, and let a mis-press be taken back at once (ui-audit-flow F4).
            const name = presentation(item).title;
            if (context.offerUndo) context.offerUndo(name + " hidden", () => {
              store.hideChannel(item, false);
              context.notice?.(name + " is back in Live TV");
              refresh();
            });
            else context.notice?.(name + " hidden · Settings › Channels brings it back");
          }, "hide"));
        }
        if (old) {
          const target = Array.from(actions.children).find(node => node.dataset.libKey === old) || actions.firstElementChild;
          if (target && target !== document.activeElement) target.focus();
        }
      }

      function seriesBody(data) {
        const seasons = data.seasons.filter(season => season.episodes.length);
        ordered = [].concat(...seasons.map(season => season.episodes));
        let history = store.continuing();
        const fromProfile = profileFeed && profileFeed.continueEpisode && profileFeed.continueEpisode(item);
        if (fromProfile) history = continuingSections([{continuation: true, items: [fromProfile]}], history);
        const resume = history.find(row => row.kind === "episode" && row.seriesId === item.id &&
          ordered.some(episode => episode.id === row.id));
        // Home can name a different edition whose episodes have different IDs.
        // Use this edition's projected checkpoints to resume or advance in its queue.
        primary = resume && ordered.find(row => row.id === resume.id);
        if (!primary) {
          let last = -1, lastAt = 0;
          for (let i = 0; i < ordered.length; i++) {
            const p = store.progress(ordered[i]);
            if ((p?.position > 0 || p?.completed) && p.playedAt > lastAt) { last = i; lastAt = p.playedAt; }
          }
          primary = ordered.slice(Math.max(0, last)).find(row => !store.progress(row)?.completed) ||
            ordered.find(row => !store.progress(row)?.completed) || ordered[0];
        }
        buttons();
        if (primary && frame.playWhenReady) {
          frame.playWhenReady = false;
          playEpisode(primary, false);
        }
        extra.textContent = "";
        if (!primary) return message(extra, "No episodes available.");
        frame.season = frame.season === undefined ? primary.season : frame.season;
        const group = seasons.find(season => season.number === frame.season) || seasons[0];
        const head = el("div", "lib-section-head");
        head.appendChild(el("h2", "", "Episodes"));
        // One season is a fact, not a choice: a label. Several open the season picker.
        if (seasons.length > 1) {
          const seasonControl = button("Season " + group.number, "seasons", () => {
            chooseFrom("Choose a season", seasons.map(s => ({id: s.number, name: "Season " + s.number})), group.number, number => {
              frame.season = number;
              frame.focus = "seasons";
            });
          }, "lib-chip");
          const count = el("span", "lib-chip-count", " of " + seasons.length);
          count.setAttribute("aria-hidden", "true");
          seasonControl.appendChild(count);
          head.appendChild(seasonControl);
        } else head.appendChild(el("span", "lib-season-label", "Season " + group.number));
        // Episode details are a long press away, like saving a title from its card.
        head.appendChild(el("span", "lib-section-hint", "Hold OK for episode details"));
        extra.appendChild(head);
        const rows = el("div");
        extra.appendChild(rows);
        const seriesName = frame.item.title && frame.item.title !== "Series" ? frame.item.title : item.title;
        page(rows, group.episodes, frame, "episodePage", 0, "lib-episode-list", episode => {
          const row = el("div", "lib-episode-row");
          const progress = store.progress(episode);
          const watch = button("", "episode/" + episode.id, () => playEpisode(episode, false), "lib-episode-play");
          // A row: number · still (when the provider has one) · name, time and two lines of
          // plot. No per-row Details button (V53): hold OK, Info or a right click opens them.
          const openDetails = () => details(episode, ordered);
          watch.tvHold = openDetails;
          watch.tvDetails = openDetails;
          watch.addEventListener("contextmenu", event => { event.preventDefault(); openDetails(); });
          const next = episode === primary || identity(episode) === identity(primary);
          // A placeholder name ("Episode 3") only repeats the number column (V9): no title then.
          const named = episodeName(episode, episode.seriesDisplayTitle || item.displayTitle || seriesName);
          const name = named === "Episode " + episode.number ? "" : named;
          const aired = episode.airDate ? Date.parse(episode.airDate + "T00:00:00") : 0;
          const fresh = aired && Date.now() - aired < 7 * 86400000 && Date.now() >= aired;
          const label = progressLabel(progress);
          const status = window.TVFormat.meta(label || minutes(episode.duration / 1000), aired ? dateLabel.format(aired) : "");
          const number = el("span", "lib-episode-number", episode.number ? String(episode.number) : "");
          number.setAttribute("aria-hidden", "true");
          const stillUrl = episode.still || (episode.image !== item.image && episode.image);
          let still = null;
          if (stillUrl && /^https?:\/\//i.test(stillUrl)) {
            still = el("span", "lib-episode-still");
            still.setAttribute("aria-hidden", "true");
            const img = picture(stillUrl, 342);
            img.loading = "lazy";
            still.appendChild(img);
          }
          if (progress && progress.position > 0 && progress.duration > 0 && !progress.completed) {
            const meter = el("progress", "lib-progress");
            meter.max = progress.duration;
            meter.value = progress.position;
            meter.setAttribute("aria-label", "Playback progress");
            (still || watch).appendChild(meter);
          }
          const text = el("span", "lib-episode-text");
          const title = el("strong", "", name);
          title.dir = "auto";
          const meta = el("span", "lib-card-meta");
          // The next episode says so in mint at rest (no ring competing with focus, V42).
          if (next && !progress?.completed && !label) meta.appendChild(el("span", "lib-episode-next", "Up next"));
          // New this week, and anime filler from MyAnimeList/AnimeFillerList, as tags.
          if (fresh) meta.appendChild(el("span", "lib-chip-tag is-new", "NEW"));
          if (episode.filler && episode.filler.kind && episode.filler.kind !== "canon") {
            meta.appendChild(el("span", "lib-chip-tag is-filler", episode.filler.kind === "mixed" ? "Mixed filler" : "Filler"));
          }
          if (status) meta.appendChild(el("span", "", status));
          if (name) text.appendChild(title);
          text.appendChild(meta);
          if (episode.plot) {
            const plotLine = el("span", "lib-episode-plot", episode.plot);
            plotLine.dir = "auto";
            text.appendChild(plotLine);
          }
          watch.append(number);
          if (still) watch.append(still);
          watch.append(text);
          watch.classList.toggle("is-next", next);
          watch.setAttribute("aria-label", [[episodeLabel(episode), name].filter(Boolean).join(" · "),
            next && !label ? "Up next" : "", status].filter(Boolean).join(" "));
          row.append(watch);
          return row;
        }, "No episodes in this season.");
      }

      function guideBody(programs) {
        const now = Date.now();
        extra.textContent = "";
        extra.appendChild(el("h2", "", "Channel guide"));
        const rows = el("div");
        extra.appendChild(rows);
        const date = new Intl.DateTimeFormat(undefined, {weekday: "short", month: "short", day: "numeric"});
        page(rows, programs, frame, "guidePage", 0, "lib-guide", program => {
          const row = el("article", "lib-guide-row");
          const onAir = program.start <= now && program.end > now;
          if (onAir) row.classList.add("is-on-air");
          const when = date.format(program.start) + " · " + clockText(program.start) + "–" + clockText(program.end);
          const copy = el("div");
          const name = el("strong", "", program.title);
          name.dir = "auto";
          copy.append(el("span", "lib-card-meta", onAir ? "On now · " + when : when), name);
          const description = window.TVFormat.programmeDescription(program);
          if (description) {
            const about = el("p", "", description);
            about.dir = "auto";
            copy.appendChild(about);
          }
          row.appendChild(copy);
          if (program.catchup && program.start <= now) {
            row.appendChild(button(onAir ? "Watch from start" : "Replay", "replay/" + program.id, () => start(item, {program})));
          } else if (onAir) {
            row.appendChild(button("Watch live", "on-air/" + program.id, () => start(item)));
          } else {
            row.tabIndex = 0;
            row.dataset.libKey = "program/" + program.id;
          }
          return row;
        }, "No guide listings available.");
      }

      async function load() {
        const kind = item.kind;
        if (kind === "episode") {
          if (!item.seriesId) return;
          const parent = {kind: "series", id: item.seriesId, title: item.seriesTitle || "Series", image: item.image};
          const previous = stack[stack.length - 2];
          const fromParent = previous && previous.item && previous.item.kind === "series" && previous.item.id === parent.id;
          extra.appendChild(button("All episodes", "all-episodes", fromParent ? back : () => details(parent)));
          // A saved episode is playable immediately. Recover the queue for Next episode
          // without making its direct playback depend on the series metadata response.
          if (!ordered.length) {
            try {
              const data = await info(parent);
              if (view.current()) ordered = [].concat(...data.seasons.map(season => season.episodes));
            } catch (_) { /* Opening All episodes offers the normal retry action. */ }
          }
          return;
        }
        const label = kind === "live" ? "the channel guide" : kind === "series" ? "episodes" : "movie details";
        loading(extra, "Loading " + label + "…");
        try {
          const data = await (kind === "live" ? guide(item) : info(item));
          if (!view.current()) return;
          if (kind === "series") {
            describe(data.item);
            await enrichEpisodes(data);
            if (!view.current()) return;
            seriesData = data;
            seriesBody(data);
          } else if (kind === "movie") {
            describe(data);
            primary = pickedCopy();
            buttons();
            extra.textContent = "";
          } else {
            guideBody(data);
          }
        } catch (_) {
          if (!view.current()) return;
          message(extra, "Couldn’t load " + label + ".", load);
        }
        restore(view, actions.querySelector("button") || extra.querySelector("button"), !waitingForAnchor);
      }
      // Other titles from the same provider category, after the episodes or credits.
      const relatedHost = el("div", "lib-related");
      root.appendChild(relatedHost);
      async function related() {
        const source = frame.item;
        if ((source.kind !== "movie" && source.kind !== "series") || !source.categoryId) return;
        try {
          // Signed in, the category comes from the catalog, whose rows say which are copies of
          // one work; the provider's own list stays the fallback.
          const catalogRows = () => profileFeed?.mediaPage ? profileFeed.mediaPage(source.kind,
            {category: source.categoryId, sort: "provider_order", limit: 48}).then(page => page.items.length >= 3 ? page.items : null, () => null) : null;
          const [groups, fromCatalog] = await Promise.all([categories(source.kind).catch(() => []), catalogRows()]);
          const rows = fromCatalog || await listing(source.kind, source.categoryId, view.current);
          if (!view.current()) return;
          // Copies of this very work (another language of it) aren't "more".
          const mine = fromCatalog && window.TVEditions ? window.TVEditions.workOf(rows.find(row => row.id === source.id) || source) : null;
          const universe = mine ? rows.map(window.TVEditions.workOf).filter(Boolean) : [];
          const others = works(rows.filter(row => row.id !== source.id && visibleToViewer(row) &&
            !(mine && window.TVEditions.sameWork(mine, window.TVEditions.workOf(row), universe)))).slice(0, 24);
          if (others.length < 3) return;
          const group = groups.find(entry => entry.id === source.categoryId);
          const made = rail(relatedHost, group ? "More in " + (group.display_name || window.TVFormat.categoryName(group.name)) : "More like this", "related");
          made.fill(others, row => card(row, "related", null, true));
          restore(view, null, false);
        } catch (_) { /* Details stand on their own. */ }
      }

      if (activity?.subscribe) cleanups.push(activity.subscribe(change => {
        if (change.strong && view.current() && change.kind === "recommendation_event") buttons();
      }));
      const versionsAnchor = frame.focus === "versions", relatedAnchor = frame.focus?.startsWith("related/");
      let waitingForAnchor = versionsAnchor || relatedAnchor;
      function anchorReady() {
        waitingForAnchor = false;
        restore(view, actions.querySelector("button") || extra.querySelector("button"), true);
      }
      describe(item);
      buttons();
      restore(view, primary && actions.firstElementChild, item.kind === "episode");
      load();
      // A returning related title owns focus as soon as it arrives. Otherwise
      // let the primary controls and episode list paint before building this shelf.
      (relatedAnchor ? related() : TVStartup.afterPaint().then(() => view.current() && related()))
        .then(() => { if (relatedAnchor) anchorReady(); });
      loadVersions().then(() => { if (versionsAnchor) anchorReady(); });
      if (item.kind === "movie" || item.kind === "series") activity?.refreshRating?.(item).then(changed => {
        if (changed && view.current() && !context.playerOpen?.()) buttons();
      });
      if (item.kind !== "live") profileFeed?.refreshProgress?.(() => view.current() && !context.playerOpen?.()).then(changed => {
        if (!changed || !view.current() || context.playerOpen?.()) return;
        if (seriesData) {
          const focused = extra.contains(document.activeElement) && document.activeElement.dataset.libKey;
          seriesBody(seriesData);
          if (focused) Array.from(extra.querySelectorAll("[data-lib-key]")).find(node => node.dataset.libKey === focused)?.focus();
        } else {
          if (item.kind === "movie" && copies.length && !frame.version) {
            picked = identity(pickVersion(copies).copy);
            primary = pickedCopy();
            showFacts(primary);
          }
          buttons();
        }
      }).catch(() => {});
      if (store.refreshFavorites) refreshSaved().then(() => { if (view.current() && !context.playerOpen?.()) buttons(); }, () => {});
    }

    function openGuide(channel, category = guideCategory) {
      const frame = stack.at(-1);
      if (frame?.type === "guideGrid") {
        if (channel) {
          frame.guideId = channel.id;
          frame.guideTime = Date.now();
          delete frame.guideLeft;
          frame.guideColumn = false;
          render();
        }
        return;
      }
      push({type:"guideGrid", section:"live", guideId:channel?.id, extra:channel ? [channel, ...category] : category});
    }

    // The menu's Guide (F8): a page of its own, so Back goes Home like any menu page. It opens
    // on the playing channel, and lists the last Live TV category after the viewer's own channels.
    let lastLiveCategory;
    function guidePage(channel) {
      const old = stack.at(-1); leavingDetail(old, "suspend"); finishSearch(old);
      stack.length = 0;
      stack.push({type:"guideGrid", section:"guide", guideId:channel?.id, extra:channel ? [channel] : [], categoryLineup:true});
      render();
    }
    async function categoryLineup(frame, current) {
      frame.categoryLineup = false;
      try {
        const id = lastLiveCategory || (await categories("live")).find(group => group.id)?.id;
        if (!id || !current()) return;
        const rows = (await listing("live", id, current)).filter(visibleToViewer);
        frame.extra = [...(frame.extra || []), ...rows];
      } catch (_) { /* The viewer's own channels still fill the guide. */ }
    }
    async function guideGrid(view) {
      const pending = message(root, "Loading guide…").parentElement;
      pending.tabIndex = 0;
      pending.tvNavigate = direction => direction[0] < 0 ? TVFocus.exitLeft() : true;
      focus.waitAt(view, pending);
      if (context.isPreview?.()) root.classList.add("gg-preview", "lib-has-preview");
      if (view.frame.categoryLineup) await categoryLineup(view.frame, view.current);
      if (!view.current()) return;
      try {
        const api = await TVStartup.guideGrid();
        if (!view.current()) return;
        pending.remove();
        guideController = api.mount({root, frame:view.frame, store, provider, feed:profileFeed, cache:gridGuideCache,
          visible:visibleToViewer, resolveRecent:context.resolveRecent, preview:context.isPreview?.(),
          focusGrid: grid => restore(view, grid, true),
          current:() => view.current() && !context.playerOpen?.(), reminderChanged:context.reminderChanged, notice:context.notice,
          details:item => details(profileFeed ? {...item, recentRef:true} : item),
          play:(item, program, channels) => start(profileFeed ? {...item, recentRef:true} : item, {program, channels, fromGuide:true})});
        cleanups.push(() => { guideController.close(); guideController = null; });
      } catch (_) {
        if (view.current()) { pending.remove(); message(root, "Couldn’t open the guide.", () => render()); restore(view, root.querySelector("button"), true); }
      }
    }

    function render(claimFocus = true) {
      guideCategory = [];
      onSavedChange = null;
      forgetSaved();
      if (feedbackDialog?.open) feedbackDialog.close();
      homeRead = homePatch = null;
      clearTimeout(homeTimer);
      delete root.dataset.searchOutcome;
      artwork?.reset();
      pressure.reset();
      clearTimeout(airingTimer);
      airingTimer = 0;
      waiting.clear();
      if (sports) sports.stop();
      if (exposureObserver) exposureObserver.disconnect();
      clearTimeout(searchTimer);
      clearTimeout(guideTimer);
      cleanups.forEach(stop => stop());
      cleanups = [];
      showListProgress = null;
      const id = ++generation;
      const frame = stack[stack.length - 1];
      // Only external focus can cancel a restore. A discarded card retains its old view.
      const view = focus.begin(frame, () => generation === id && !root.hidden, claimFocus);
      activeView = view;
      closeSheet(false);                  // the sheet is on <body>: a new page removes it
      if (root.dataset.scroll) root.scrollTop = 0;
      // Home, Search and the three browse pages reveal their own transform
      // tracks. Their fixed-height root has no native scroll range to reveal.
      if (frame.type === "home" || frame.type === "search" || kinds.includes(frame.type)) delete root.dataset.scroll;
      else root.dataset.scroll = "y";
      root.textContent = "";
      root.className = "tv-library lib-type-" + frame.type;
      root.toggleAttribute("data-scroll-instant", frame.type === "detail");
      if (context.onRoute) context.onRoute(frame.section);
      if (kinds.includes(frame.type)) return browse(view);
      switch (frame.type) {
        case "home": return home(view);
        case "homeMore": return allHomeTiles(view);
        case "guideGrid": return guideGrid(view);
        case "choices": return choices(view);
        case "search": return search(view);
        case "sports": if (sports) return sports.schedule(view); return home(view);
        case "sportEvent": return sports.event(view);
        case "favorites":
        case "feed":
        case "continue": return collection(view);
        case "detail": return detail(view);
      }
    }

    function destroy() {
      clearTimeout(seriesFocusTimer);
      document.removeEventListener("visibilitychange",hiddenContext);
      for (const frame of stack) { leavingDetail(frame,"suspend"); finishSearch(frame); }
      unsubscribe?.();
      if (feedbackDialog?.open) feedbackDialog.close();
      homeRead = homePatch = null;
      clearTimeout(homeTimer);
      artwork?.close();
      pressure.close();
      trim(false);
      if (sports) sports.stop();
      if (exposureObserver) exposureObserver.disconnect();
      generation++;
      clearTimeout(searchTimer);
      clearTimeout(guideTimer);
      cleanups.forEach(stop => stop());
      cleanups = [];
      showListProgress = null;
      activeView = null;
      closeSheet(false);
      stack.length = 0;
      root.removeEventListener("focusout", leaveContent);
      focus.close();
      root.textContent = "";
    }

    // Voice reads the mounted view on demand. Artwork and card recycling remain independent.
    function visibleItems(key) {
      return activeView?.current() ? window.TVPlatform.visibleItems(root, generation, key) : [];
    }

    // The channel playing in a window (directory, Guide or corner) carries a "Playing" mark on its
    // cards, so the viewer sees which tile is on (ui-audit-flow F14). launch.js calls markPlaying
    // when a window tunes, returns or closes.
    function playingNow() { return context.isPreview?.() ? context.playing?.()?.id ?? null : null; }
    function markPlaying() {
      const id = playingNow();
      // A channel's Details already open under the window: its primary action follows (F17).
      const primary = root.querySelector('.lib-actions > [data-lib-key="play"]');
      if (primary && primary.tvLiveId !== undefined) {
        const label = primary.tvLiveId === id ? "Back to full screen" : "Watch live";
        if (primary.textContent !== label) primary.textContent = label;
      }
      for (const node of root.querySelectorAll(".lib-card.is-playing")) if (node.tvItem?.id !== id) node.classList.remove("is-playing");
      if (id == null) return;
      for (const node of root.querySelectorAll(".lib-card")) if (node.tvItem?.kind === "live" && node.tvItem.id === id) node.classList.add("is-playing");
    }
    function cachedChannel(digits) {
      const entry = fullCache.get("live");
      if (!entry || !Number.isFinite(entry.until) || entry.until <= Date.now()) return null;
      return entry.value.then(items => items.find(item => TVNative.matchesChannelNumber(item, digits) && visibleToViewer(item)));
    }
    function showDetails(item, episodes, fromHub) {
      if (fromHub) {
        const old = stack.at(-1);
        leavingDetail(old, "suspend"); finishSearch(old);
        // Home is the Back destination. Build its shelves only if Back is pressed.
        stack.length = 0;
        stack.push({type:"home", section:"home"});
      }
      details(item, episodes);
    }
    return {open, back, backStep, refresh, destroy, suspendContext, leaveSection, resumeSection: () => stack.length ? render() : open("home"), snapshot, contentAnchor,
      guide, openGuide, guideKey:(key,e) => guideController?.key(key,e), cachedChannel, visibleToViewer, visibleItems, showDetails, returnPoint, reveal, lineupFor,
      ambientItems, markPlaying};
  }

  window.TVLibrary = {create, presentation:basePresentation, deviceWorkKey, withProviderDetails, episodeSeriesName, episodeName, watchable};
})();
