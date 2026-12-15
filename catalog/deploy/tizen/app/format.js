/* One way to show a clock time everywhere: guide, banner, mosaic, ambient, sports.
 * 12- or 24-hour follows the TV's own setting (Tizen's time format, e.g. "h:m:s ap"),
 * else the locale's default. Digits and AM/PM follow the UI's language (English), so a
 * TV set to Arabic doesn't mix Arabic-Indic digits into English sentences.
 *   12-hour: "7:32 PM"      24-hour: "07:32", "19:05"
 * And one metadata line for every title: year · running time · genres.
 *   meta("2023", duration(4980), genres("Comedy, Drama")) → "2023 · 1 h 23 min · Comedy, Drama"
 */
(function (root) {
  "use strict";
  const UI_LOCALE = "en";
  let twelve = null, clock = null;

  function wants12h() {
    try {
      const time = root && root.tizen && root.tizen.time;
      if (time && typeof time.getTimeFormat === "function") {
        const format = String(time.getTimeFormat() || "");
        if (format) return /a/i.test(format);            // "h:m:s ap" vs "h:m:s"
      }
    } catch (_) { /* Not a Tizen TV, or the API is unavailable: use the locale. */ }
    try {
      const cycle = new Intl.DateTimeFormat(undefined, {hour: "numeric"}).resolvedOptions().hourCycle;
      if (cycle) return cycle === "h12" || cycle === "h11";
    } catch (_) { /* Fall through. */ }
    return false;
  }

  function formatter() {
    if (twelve === null) twelve = wants12h();
    if (!clock) {
      clock = new Intl.DateTimeFormat(UI_LOCALE, twelve ? {hour: "numeric", minute: "2-digit", hourCycle: "h12"} :
        {hour: "2-digit", minute: "2-digit", hourCycle: "h23"});
    }
    return clock;
  }

  // A clock time from a Date or epoch milliseconds; "" for anything invalid.
  function time(value) {
    const date = value instanceof Date ? value : new Date(value);
    return value !== null && value !== "" && Number.isFinite(date.getTime()) ? formatter().format(date) : "";
  }

  // "19:00–20:00" / "7:00 PM–8:00 PM".
  function range(start, end) {
    const a = time(start), b = time(end);
    return a && b ? a + "–" + b : a || b;
  }

  const technicalTail = /(?:\s+|\s*[/&|·]\s*|\s*[\[(])(3840\s*[x×]\s*2160|1920\s*[x×]\s*1080|1280\s*[x×]\s*720|(?:3840|2160|1080|720|576|480)[pi](?:50|60)?\+?|[1-9]\d{1,2}\s*fps|[48]k|uhd|fhd|hd|sd|raw|hevc|h\.?26[45]|hdr10\+?|hdr|dv)[\])]?\.?$/i;
  const initials = new Set(("BBC ITV CNN TNT HBO ESPN AMC MTV NBC CBS ABC RTL ZDF ARD NHK MBC OSN SBS TRT NTV ATV DAZN UFC WWE NFL NBA NHL MLB TV TVE RTP RTS ORF SVT NRK CBC CTV TSN BT CBBC HGTV TLC QVC PBS CNBC MSNBC BET TCM TBS USA FX FXX AXN DMAX RAI TF1 EPL UEFA EN AR UK US HD TVP RTV NOS NPO VTM RTBF HRT SRF RSI ERT CT ZEE SET PTV ARY LBC LBCI OTV NBN HTV TVB ATN GMA ABS CBN EWTN KBS MBN JTV VH1 CMT IFC SYFY DW RT TV5 KTV SAT CNA ITN LFC MUTV MLS NRL AFL PGA ATP WTA GB IRIB SNRT TVN TVR RTSH OSN ART CN F1 EU UTV CITV RTE STV NECN TRT DMC").split(" "));
  const brands = {BEIN:"beIN", IPLAYER:"iPlayer", YOUTUBE:"YouTube", CBEEBIES:"CBeebies", DSTV:"DStv", ITVX:"ITVX", IHEART:"iHeart"};
  const smallWords = new Set("and of the de du la le el y e di da do et a an at in on to for".split(" "));
  const smallCaps = "ɪʟɴʀʏʜɢʙᴀᴄᴅᴇꜰᴊᴋᴍᴏᴘǫꜱᴛᴜᴠᴡᴢ";
  const caps =      "ILNRYHGBACDEFJKMOPQSTUVWZ";
  function nameText(raw) {
    return String(raw || "").replace(/\p{Lm}/gu, ch => ch.normalize("NFKC").replace(/ɪ/g, "I").toUpperCase()).normalize("NFKC")
      .replace(/[ɪʟɴʀʏʜɢʙᴀᴄᴅᴇꜰᴊᴋᴍᴏᴘǫꜱᴛᴜᴠᴡᴢ]/gu, ch => caps[smallCaps.indexOf(ch)]).trim().replace(/\s+/g, " ");
  }

  function technicalSuffix(title, tags, movie) {
    title = title.replace(/\s*[◉●☼️]+$/, "");
    let match;
    const end = [];
    while ((match = technicalTail.exec(title)) && match.index > 0) {
      const head = title.slice(0, match.index).replace(/[ /&|·]+$/, "");
      if (movie && /^raw$/i.test(match[1]) && match[1] !== "RAW" && !/[\])]$/.test(title)) break;
      if (!head || /^WWE$/i.test(head) && /^raw$/i.test(match[1])) break;
      if (tags) end.push(match[1].toUpperCase().replace(/[ .]/g, "").replace("×", "X").replace(/([PI])\+$/, "$1"));
      title = head;
    }
    if (tags) tags.push(...end.reverse());
    return title;
  }

  function nameCase(text) {
    // Match liveDirectoryCase, including station call signs and final region
    // codes. Most mixed-case words skip all of the transformation work.
    const shouting = !/\p{Ll}/u.test(text);
    const words = text.split(" ");
    for (let i = 0; i < words.length; i++) {
      const word = words[i];
      if (/\p{Ll}/u.test(word)) continue;
      const core = word.replace(/[^\p{L}\p{N}]/gu, "");
      if (!core) continue;
      if (brands[core]) { words[i] = word.replace(core, brands[core]); continue; }
      if (/^\d+S$/.test(word)) { words[i] = word.toLowerCase(); continue; }
      if (/^\([A-Z]{3,5}\)$/.test(word)) continue;
      if (!/^(DR|MR|MRS|MS|ST)\.$/.test(word)) {
        if (initials.has(core) || /\p{N}/u.test(core)) continue;
        if (!shouting && core.length < 4 || (!shouting || core.length <= 4) && !/[AEIOUY]/.test(core)) continue;
        if (i && i === words.length - 1 && core.length === 2) continue;
      }
      const lower = word.toLowerCase();
      words[i] = i && smallWords.has(lower) ? lower :
        lower.replace(/(^[^\p{L}\p{N}]*|[-/(])(\p{L})/gu, (_, start, ch) => start + ch.toUpperCase());
    }
    return words.join(" ");
  }

  function categoryName(raw) {
    const text = nameText(raw);
    const head = /^([^|]+?)\s*\|\s*(\S.*)$/.exec(text) || /^([A-Z0-9+_-]{1,16}) - (\S.*)$/.exec(text);
    const body = technicalSuffix((head ? head[2] : text).replace(/\b4k\s+(?:3840|2160)p\b/gi, "4K")).replace(/\s*\|\s*/g, " · ");
    // Preserve a technical section when that label is its entire identity.
    const name = technicalTail.test(" " + body) && !body.includes(" ") ? body.toUpperCase() : nameCase(body);
    if (!head) return name;
    const prefix = head[1].trim();
    if (prefix === "4K" && /^uhd$/i.test(name)) return prefix;
    return (prefix.length <= 2 ? prefix : nameCase(prefix)) + " · " + name;
  }

  function categoryNames(groups) {
    const counts = new Map();
    const named = groups.map(group => {
      const name = group.display_name || categoryName(group.name);
      counts.set(name, (counts.get(name) || 0) + 1);
      return {...group, name};
    });
    named.forEach((group, index) => {
      if (counts.get(group.name) < 2 || groups[index].display_name) return;
      const tags = [];
      const raw = nameText(groups[index].name);
      technicalSuffix(raw.slice(raw.indexOf("|") + 1).trim(), tags);
      if (tags.length) group.name += " (" + tags.join("/") + ")";
    });
    return named;
  }

  // A running time: "45 min", "1 h 23 min", "2 h"; "" for nothing. Under a minute reads "1 min".
  function duration(seconds) {
    if (!(seconds > 0)) return "";
    const total = Math.max(1, Math.round(seconds / 60));
    if (total < 60) return total + " min";
    return Math.floor(total / 60) + " h" + (total % 60 ? " " + (total % 60) + " min" : "");
  }

  // At most `max` genres from a provider's free text ("Drama / Crime, Drama") → "Drama, Crime".
  function genres(text, max = 2) {
    const seen = new Set(), out = [];
    for (const part of String(text || "").split(/\s*[,/|;]\s*/)) {
      const name = part.trim(), key = name.toLowerCase();
      if (name && !seen.has(key)) { seen.add(key); out.push(name); }
      if (out.length >= max) break;
    }
    return out.join(", ");
  }

  // The parts of a metadata line, in the order given, joined by " · "; empty parts drop out.
  function meta(...parts) {
    return parts.flat().map(part => part === 0 || part ? String(part).trim() : "").filter(Boolean).join(" · ");
  }

  function pictureName(width, height) {
    if (width >= 7000 || height >= 4000) return "8K";
    if (width >= 3200 || height >= 2000) return "4K";
    if (width >= 1800 || height >= 1000) return "1080p";
    if (width >= 1200 || height >= 700) return "720p";
    return "SD";
  }

  function programmeDescription(programme) {
    const description = (programme?.description || "").trim();
    if (!description) return "";
    const words = s => s.toLowerCase().match(/[\p{L}\p{N}]+/gu)?.join(" ") || "";
    const summary = words(description), name = words(programme.title || "");
    return !summary || name === summary || name.startsWith(summary + " ") ? "" : description;
  }

  // Some untyped provider director credits contain the production companies.
  // A partially classified company list cannot safely identify a director.
  function directorCredit(text) {
    return /\b(?:productions?|pictures|studios?|entertainment|films?|media group|film company)\b/i.test(text || "") ? "" : text || "";
  }

  // D3: a rating reads "★ 7.8" — one decimal, no source word.
  function rating(value) {
    const n = Number(value);
    return n > 0 ? "★ " + (Math.round(n * 10) / 10).toFixed(1) : "";
  }

  // D3: the one metadata line, in one order: ★ 7.8 · 2022 · 2 h 56 min · Crime, Thriller.
  // Pass what you have; empty parts drop out. Never pass language or country codes.
  function line({rating: score, year, seconds, genre, maxGenres = 2} = {}) {
    return meta(rating(score), year, duration(seconds), genres(genre, maxGenres));
  }

  const api = {
    categoryName, categoryNames, nameText, nameCase, technicalSuffix, pictureName, programmeDescription, directorCredit,
    time, range, duration, genres, meta, rating, line,
    hour12: () => { formatter(); return twelve; },
    // The TV's setting can change while the app runs (Settings → General → Time).
    reset() { twelve = null; clock = null; }
  };
  if (typeof module !== "undefined" && module.exports) module.exports = api;
  if (root) root.TVFormat = api;
})(typeof window !== "undefined" ? window : globalThis);
