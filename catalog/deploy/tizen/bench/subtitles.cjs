// Subtitle work on a TV-like CPU: desktop Chromium from file://, throttled 6× through CDP like
// the other benches. Measures the main-thread cost of each step a viewer triggers during
// playback, the long tasks they cause, and whether the aligner's Blob worker starts from file://.
//
//   NODE_PATH=/path/to/node_modules node deploy/tizen/bench/subtitles.cjs [--rate 6] [--json out.json]
const {chromium} = require("playwright");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const {pathToFileURL} = require("node:url");

const app = path.join(__dirname, "..", "app");
const args = process.argv.slice(2);
const rate = Number(args[args.indexOf("--rate") + 1]) || 6;
const jsonOut = args.includes("--json") ? args[args.indexOf("--json") + 1] : "";

// In the page: a one-hour episode (1,000 lines), an English file 3.4 s off, timed lines from
// the video as AVPlay would report them, and every step timed with long tasks observed.
async function run(header) {
  const longTasks = [];
  new PerformanceObserver(list => { for (const e of list.getEntries()) longTasks.push({name: e.name, ms: Math.round(e.duration)}); })
    .observe({type: "longtask", buffered: true});
  const out = {};
  const time = async (name, fn) => {
    await new Promise(r => setTimeout(r, 50));
    const before = longTasks.length, t = performance.now();
    const value = await fn();
    out[name] = {ms: Math.round((performance.now() - t) * 10) / 10, longTasks: longTasks.slice(before).map(l => l.ms)};
    return value;
  };
  const cues = [];
  for (let t = 15000, i = 0; cues.length < 1000; i++) {
    const d = 1200 + (i * 53) % 1900;
    cues.push({start: t, end: t + d, text: i % 7 ? "Line number " + i + ", said by someone" : "<i>Where were you, Marty?</i>\nAt the lake."});
    t += d + 300 + (i * 811) % 1100 + (i % 6 === 5 ? 6000 + (i * 97) % 9000 : 0);
  }
  const stamp = ms => new Date(ms).toISOString().slice(11, 23).replace(".", ",");
  const srt = cues.map((c, i) => `${i + 1}\n${stamp(c.start)} --> ${stamp(c.end)}\n${c.text}\n`).join("\n");
  out.fileKB = Math.round(srt.length / 1024);
  const parsed = await time("parseSrt", () => TVSubtitles.parseSrt(srt));
  const host = document.createElement("div");
  host.style.cssText = "position:fixed;inset:0";
  document.body.appendChild(host);
  const renderer = TVSubtitles.createRenderer(host);
  await time("renderer.load", () => renderer.load(parsed));
  await time("100 ticks", () => { for (let i = 0; i < 100; i++) renderer.tick(600 + i * 0.5); });
  const translated = parsed.map(c => Object.assign({}, c, {text: "سطر مترجم " + c.start}));
  await time("renderer.load (translated batch)", () => renderer.load(translated));
  const worker = TVSubtitleAlign.worker(window);
  out.workerFromFile = worker.threaded();
  const spans = TVSubtitleAlign.cueSpans(parsed);
  await time("worker.index", () => worker.index("file", spans));
  const reference = spans.filter(s => s.startMs > 20 * 60000 && s.startMs < 22 * 60000).map(s => ({startMs: s.startMs + 3400, endMs: s.endMs + 3400}));
  const aligned = await time("worker.align (main thread wait)", () => worker.align("file", reference, 21 * 60000));
  out.alignedDelayMs = aligned.alignment ? TVSubtitleAlign.effectiveDelayAt(aligned.alignment, 21 * 60000) : null;
  await time("worker.checkFile", () => worker.run("checkFile", parsed));
  const index = await time("main-thread buildIndex (fallback)", () => TVSubtitleAlign.buildIndex(spans));
  await time("main-thread align (fallback)", () => TVSubtitleAlign.align(reference, index, 21 * 60000));
  await time("main-thread checkFile (fallback)", () => TVSubtitleAlign.checkFile(parsed));
  const results = TVSubtitlePolicy.parseResults(Array.from({length: 120}, (_, i) => ({file_id: i + 1, language: i % 3 ? "ar" : "en",
    parent_title: "Ozark", feature_type: "episode", season: 1, episode: 1 + (i % 4), downloads: i * 37, release: "Ozark.S01E0" + (1 + i % 4)})));
  const identity = {type: "episode", title: "Ozark", season: 1, episode: 1, imdbId: "tt5071412", tmdbId: null, year: null};
  await time("rank + quick pick (120 results)", () => { TVSubtitlePolicy.rank(results, identity, ["ar"]); return TVSubtitlePolicy.quickCandidate(identity, results, "ar"); });
  const line = TVSubtitleAlign.timeline(parsed);
  await time("next-episode reference check", () => TVSubtitleAlign.matchesReference(line, line, 3600000));
  // The file's own track list (Slow Horses: 53 tracks in 4.2 KB), parsed, matched and named the
  // way the player does before AVPlay opens and whenever the sheet is drawn.
  const bytes = Uint8Array.from(header);
  // ICU's language names load once per page; the player already pays this naming audio tracks.
  await time("ICU language names (once per page)", () => new Intl.DisplayNames(["en"], {type: "language"}).of("en"));
  const fileTracks = await time("Matroska header (53 tracks): parse", () => TVMediaTracks.matroska(bytes).tracks);
  const listed = fileTracks.filter(t => t.type !== "video").map(t => ({type: t.type === "text" ? "TEXT" : "AUDIO", index: t.index}));
  await time("match + name 53 tracks (first sheet)", () => [...TVMediaTracks.matchTracks(listed, fileTracks, "TEXT").values()].map(t => TVMediaTracks.trackName(t)));
  await time("match + name 53 tracks (again)", () => [...TVMediaTracks.matchTracks(listed, fileTracks, "TEXT").values()].map(t => TVMediaTracks.trackName(t)));
  out.headerBytes = bytes.length;
  worker.close();
  out.longTasksTotal = longTasks.length;
  return out;
}

(async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "openiptv-subtitles-"));
  const page = path.join(dir, "index.html");
  const scripts = ["subtitles.js", "subtitle-policy.js", "subtitle-align.js", "subtitle-online.js", "media-tracks.js"];
  const {mkv, slowHorses} = require("../tests/mkv-fixture.cjs");
  const languages = ["ara", "bul", "cze", "dan", "ger", "gre", "spa", "est", "fin", "fre", "heb", "hin", "hun", "ind", "ita", "jpn", "kor",
    "lit", "lav", "may", "dut", "nor", "pol", "por", "rus", "slo", "slv", "swe", "tam", "tel", "tha", "tur", "ukr", "vie", "chi", "chi", "chi"];
  const header = Array.from(mkv(slowHorses.slice(0, 2).concat(Array.from({length: 8}, (_, i) => ({type: "audio", language: languages[i]})),
    slowHorses.slice(3, 6), languages.map((language, i) => ({type: "text", language, name: i > 33 ? "Traditional" : ""})))));
  for (const name of scripts) fs.copyFileSync(path.join(app, name), path.join(dir, name));
  fs.copyFileSync(path.join(app, "subtitles.css"), path.join(dir, "subtitles.css"));
  fs.writeFileSync(page, '<!doctype html><meta charset="utf-8"><link rel="stylesheet" href="subtitles.css">' +
    scripts.map(s => `<script src="${s}"></script>`).join("") + "<body style=\"width:1920px;height:1080px\"></body>");
  const browser = await chromium.launch({executablePath: process.env.CHROMIUM || undefined});
  try {
    const context = await browser.newContext({viewport: {width: 1920, height: 1080}});
    const tab = await context.newPage();
    await tab.goto(pathToFileURL(page).href);
    const cdp = await context.newCDPSession(tab);
    await cdp.send("Emulation.setCPUThrottlingRate", {rate});
    const result = await tab.evaluate(`(${run.toString()})(${JSON.stringify(header)})`);
    result.cpuThrottle = rate;
    console.log(JSON.stringify(result, null, 2));
    if (jsonOut) fs.writeFileSync(jsonOut, JSON.stringify(result, null, 2) + "\n");
  } finally {
    await browser.close();
    fs.rmSync(dir, {recursive: true, force: true});
  }
})().catch(error => { console.error(error); process.exit(1); });
