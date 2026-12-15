// Rating from the paused screen in Chromium: the staged widget's CSS and fonts, the real
// player and activity outbox, a fake AVPlay and remote keys. Measures the Pause and Resume
// keys at 6× CPU, as the live pause card does. PAUSE_RATING_SHOTS=dir saves screenshots.
const {before, after, test} = require("node:test");
const assert = require("node:assert/strict");
const path = require("node:path");
const fs = require("node:fs");
const os = require("node:os");
const {execFileSync} = require("node:child_process");
const {pathToFileURL} = require("node:url");
const {chromium} = require("playwright");

const stage = fs.mkdtempSync(path.join(os.tmpdir(), "openiptv-pause-rating-"));
const app = path.join(__dirname, "../app"); // some scripts are bundled in the stage; load the sources
const shots = process.env.PAUSE_RATING_SHOTS;
let browser;
before(async () => {
  execFileSync("python3", [path.join(__dirname, "../prepare.py"), stage, "--fixture-services"]);
  const scripts = ["format.js", "state.js", "platform.js", "native.js", "subtitles.js", "subtitle-policy.js", "live-pause.js", "rating-prompt.js",
    "profile-activity.js", "player.js"].map(file => `<script src="${pathToFileURL(path.join(app, file)).href}"></script>`).join("");
  fs.writeFileSync(path.join(stage, "rating.html"), `<!doctype html><html><head><meta charset="utf-8">
    <link rel="stylesheet" href="fonts.css"><link rel="stylesheet" href="launch.css"><link rel="stylesheet" href="player.css">
    <link rel="stylesheet" href="subtitles.css"></head><body><div id="player-root" hidden></div>${scripts}</body></html>`);
  browser = await chromium.launch();
});
after(async () => {
  if (browser) await browser.close();
  fs.rmSync(stage, {recursive: true, force: true});
});

// The page's own player: signed in (a real activity outbox on a fake catalog) or device-only.
function boot({signedIn}) {
  window.avTime = 0;
  window.webapis = {avplay: {
    open() { this.active = true; }, setListener(listener) { window.avListener = listener; },
    setDisplayRect() {}, setDisplayMethod() {}, setSilentSubtitle() {},
    prepareAsync(ok) { queueMicrotask(ok); }, play() {}, pause() {},
    getDuration() { return 100 * 60000; }, getCurrentTime() { return window.avTime; },
    getTotalTrackInfo() { return []; }, getCurrentStreamInfo() { return []; },
    stop() {}, close() { this.active = false; }
  }};
  const rows = new Map(), sent = [];
  const storage = {get length() { return rows.size; }, key: i => [...rows.keys()][i], getItem: k => rows.get(k) ?? null,
    setItem: (k, v) => rows.set(k, v), removeItem: k => rows.delete(k)};
  const session = {status: () => ({scope: "viewer"}), async catalog(path, {body}) {
    sent.push(...(body.recommendation_events || []));
    return {results: Object.entries(body).flatMap(([group, list]) => list.map(row => ({event_id: row.event_id,
      kind: {progress: "progress", recommendation_events: "recommendation_event"}[group], accepted: true, state_applied: true})))};
  }};
  const activity = signedIn ? TVProfileActivity.create({storage, session, scope: "viewer", providerId: "source",
    identify: item => ({...item, catalogId: "1:" + item.kind + ":" + item.id, accountScope: "viewer", accountProviderId: "source"})}) : null;
  const store = {progress: () => null, setProgress() {}, isHidden: () => false};
  const provider = {streamUrl: item => "http://fixture.invalid/" + item.kind + "/" + item.id + ".mkv"};
  const root = document.getElementById("player-root");
  const player = TVPlayer.create({root, provider, store, activity, viewerScope: signedIn ? "viewer" : undefined});
  document.addEventListener("keydown", event => { if (player.handleKey(event)) event.preventDefault(); });
  window.fixture = {player, activity, sent: () => sent.filter(e => /^(loved_it|liked_it|not_my_thing|clear_rating)$/.test(e.event_type)),
    // Fed seconds advance the clock the player measures engagement with (never during a key).
    watch(from, to) { for (let s = from; s <= to; s++) { offset += 1000; window.avTime = s * 1000; avListener.oncurrentplaytime(s * 1000); } }};
  let offset = 0;
  const now = performance.now.bind(performance);
  performance.now = () => now() + offset;
}

const key = (page, keyCode) => page.evaluate(code => {
  (document.activeElement || document.body).dispatchEvent(new KeyboardEvent("keydown", {keyCode: code, which: code, bubbles: true, cancelable: true}));
}, keyCode);

// One remote key at 6× CPU: script time, time to the second frame, and long tasks.
async function measured(page, cdp, keyCode) {
  await cdp.send("Emulation.setCPUThrottlingRate", {rate: 6});
  const result = await page.evaluate(code => new Promise(resolve => {
    const tasks = [];
    const observer = new PerformanceObserver(list => tasks.push(...list.getEntries().map(e => Math.round(e.duration))));
    observer.observe({type: "longtask"});
    const start = performance.now();
    document.activeElement.dispatchEvent(new KeyboardEvent("keydown", {keyCode: code, which: code, bubbles: true, cancelable: true}));
    const script = performance.now() - start;
    requestAnimationFrame(() => requestAnimationFrame(() => {
      const frame = performance.now() - start;
      setTimeout(() => { observer.disconnect(); resolve({script: Math.round(script * 10) / 10, frame: Math.round(frame), tasks}); }, 150);
    }));
  }), keyCode);
  await cdp.send("Emulation.setCPUThrottlingRate", {rate: 1});
  return result;
}

async function page(t, signedIn, viewport = {width: 1920, height: 1080}) {
  const context = await browser.newContext({viewport});
  t.after(() => context.close());
  const tab = await context.newPage();
  const errors = [];
  tab.on("pageerror", error => errors.push(error.message));
  t.after(() => assert.deepEqual(errors, []));
  tab.setDefaultTimeout(15000);
  await tab.goto(pathToFileURL(path.join(stage, "rating.html")).href);
  await tab.evaluate(boot, {signedIn});
  return {tab, cdp: await context.newCDPSession(tab)};
}

test("Chromium: a paused movie offers the three choices under the buttons; Pause and Resume stay as fast as without them", async t => {
  const {tab, cdp} = await page(t, true);
  await tab.evaluate(() => { fixture.player.open({kind: "movie", id: "42", title: "The Long Walk"}); });
  await tab.evaluate(() => fixture.watch(1, 12 * 60));
  await tab.locator(".tvp-panel").waitFor({state: "hidden", timeout: 8000}); // the controls hide while playing
  const pause = await measured(tab, cdp, 10252);
  console.log("pause key at 6x CPU, signed in:", JSON.stringify(pause));
  assert.equal(await tab.locator(".tvp-rate").count(), 0, "the Pause key builds no rating row");
  assert.equal(await tab.locator(".tvp-panel").isVisible(), true);
  // The row arrives three seconds later, off the key path. Measure that task too.
  await cdp.send("Emulation.setCPUThrottlingRate", {rate: 6});
  const shown = await tab.evaluate(() => new Promise(resolve => {
    const tasks = [];
    const observer = new PerformanceObserver(list => tasks.push(...list.getEntries().map(e => Math.round(e.duration))));
    observer.observe({type: "longtask"});
    const check = () => {
      const row = document.querySelector(".tvp-rate");
      if (!row || row.hidden) { setTimeout(check, 50); return; }
      requestAnimationFrame(() => requestAnimationFrame(() => setTimeout(() => { observer.disconnect(); resolve(tasks); }, 150)));
    };
    check();
  }));
  await cdp.send("Emulation.setCPUThrottlingRate", {rate: 1});
  console.log("rating row shown 3 s into the pause, long tasks at 6x CPU:", JSON.stringify(shown));
  const row = tab.locator(".tvp-rate");
  assert.deepEqual(await row.locator("button:visible").allTextContents(), ["Loved it", "Liked it", "Not for me"]);
  assert.equal(await row.locator(".tvp-rate-label").textContent(), "Rate this movie");
  assert.equal(await tab.evaluate(() => document.activeElement.textContent), "Play", "showing it takes no focus: Play keeps it");
  // Layout: under the buttons, left-aligned with them, on screen, clear of Audio & subtitles.
  const buttons = await tab.locator(".tvp-panel .tvp-buttons").boundingBox();
  const box = await row.boundingBox();
  const tracks = await tab.getByRole("button", {name: "Audio & subtitles"}).boundingBox();
  assert.ok(box.y >= buttons.y + buttons.height, "below the buttons");
  assert.ok(Math.abs(box.x - buttons.x) < 2, "aligned with Play");
  assert.ok(box.y + box.height <= 1080 * 0.97 && box.x >= 0, "inside the TV's safe area");
  assert.ok(box.y >= tracks.y + tracks.height, "not in the way of Audio & subtitles");
  if (shots) await tab.screenshot({path: path.join(shots, "01-paused-movie.png")});
  // Down reaches the choices; OK rates with a quiet thanks.
  await key(tab, 40);
  assert.equal(await tab.evaluate(() => document.activeElement.textContent), "Loved it");
  if (shots) await tab.screenshot({path: path.join(shots, "02-focus-loved-it.png")});
  await key(tab, 13);
  await row.getByText("Thanks, your picks will follow this").waitFor();
  assert.equal(await tab.evaluate(() => document.activeElement.getAttribute("aria-pressed")), "true");
  if (shots) await tab.screenshot({path: path.join(shots, "03-rated.png")});
  // Up returns to Play; OK resumes; the row leaves with the panel.
  await key(tab, 38);
  assert.equal(await tab.evaluate(() => document.activeElement.textContent), "Play");
  const resume = await measured(tab, cdp, 13);
  console.log("resume (OK on Play) at 6x CPU, signed in:", JSON.stringify(resume));
  await tab.locator(".tvp-panel").waitFor({state: "hidden", timeout: 8000});
  assert.equal(await row.isHidden(), true);
  // The next pause shows the rating compactly.
  await tab.evaluate(() => fixture.watch(12 * 60 + 1, 12 * 60 + 3));
  const second = await measured(tab, cdp, 10252);
  await row.getByText("Your rating").waitFor();
  assert.deepEqual(await row.locator("button:visible").allTextContents(), ["Loved it"]);
  if (shots) await tab.screenshot({path: path.join(shots, "04-paused-rated-compact.png")});
  const resumeKey = await measured(tab, cdp, 10252);
  console.log("second pause / Play-Pause resume at 6x CPU:", JSON.stringify({pause: second, resume: resumeKey}));
  await tab.evaluate(() => fixture.activity.flush());
  const sent = await tab.evaluate(() => fixture.sent().map(e => [e.event_type, e.media_id, e.surface]));
  assert.deepEqual(sent, [["loved_it", "1:movie:42", "player_pause"]]);
  for (const sample of [pause, resume, second, resumeKey]) assert.deepEqual(sample.tasks, [], "no long task on Pause or Resume at 6× CPU");

  // The same keys for a device-only viewer (no rating at all), for comparison.
  const plain = await page(t, false);
  await plain.tab.evaluate(() => fixture.player.open({kind: "movie", id: "42", title: "The Long Walk"}));
  await plain.tab.evaluate(() => fixture.watch(1, 12 * 60));
  await plain.tab.locator(".tvp-panel").waitFor({state: "hidden", timeout: 8000});
  const basePause = await measured(plain.tab, plain.cdp, 10252);
  await plain.tab.waitForTimeout(3300);
  assert.equal(await plain.tab.locator(".tvp-rate").count(), 0);
  const baseResume = await measured(plain.tab, plain.cdp, 10252);
  console.log("device-only pause / resume at 6x CPU:", JSON.stringify({pause: basePause, resume: baseResume}));
});

test("Chromium: an episode asks about its show; a season finale asks in Up Next; a movie's end asks how it was", async t => {
  const {tab} = await page(t, true);
  await tab.evaluate(() => {
    const episode = (id, season, number) => ({kind: "episode", id, title: "Episode " + number, seriesId: "77", seriesTitle: "Harbor Lights", season, number});
    const queue = [episode("e10", 1, 10), episode("e11", 2, 1)];
    fixture.player.open(queue[0], {episodes: queue});
  });
  await tab.evaluate(() => fixture.watch(1, 20 * 60));
  await key(tab, 10252);
  await tab.locator(".tvp-rate").waitFor();
  assert.equal(await tab.locator(".tvp-rate-label").textContent(), "Rate this show");
  if (shots) await tab.screenshot({path: path.join(shots, "05-paused-episode.png")});
  await key(tab, 10252);
  // The credits of a season finale: Up Next counts down with the question under it.
  await tab.evaluate(() => fixture.watch(20 * 60 + 1, 100 * 60 - 29));
  const card = tab.locator(".tvp-up-next");
  await card.getByText("How’s this show?").waitFor();
  assert.equal(await tab.locator(".tvp-panel .tvp-rate").isHidden(), true, "one question at a time");
  assert.match(await tab.evaluate(() => document.activeElement.textContent), /^Play now \(\d+\)$/, "Play now keeps focus");
  await key(tab, 40); await key(tab, 40);
  assert.equal(await tab.evaluate(() => document.activeElement.textContent), "Loved it");
  const cardBox = await card.boundingBox();
  assert.ok(cardBox.y + cardBox.height <= 1080 && cardBox.x + cardBox.width <= 1920, "the card stays on screen");
  if (shots) await tab.screenshot({path: path.join(shots, "06-finale-up-next.png")});
  await key(tab, 13);
  await tab.evaluate(() => fixture.watch(100 * 60 - 28, 100 * 60 - 17));
  await tab.waitForFunction(() => document.querySelector(".tvp-title")?.textContent === "S2 E1");
  // A movie that ends: "How was it?" under Replay.
  await tab.evaluate(() => fixture.player.open({kind: "movie", id: "43", title: "Night Train"}));
  await tab.evaluate(() => { fixture.watch(1, 40 * 60); avListener.onstreamcompleted(); });
  await tab.locator(".tvp-rate-label").getByText("How was it?").waitFor();
  assert.equal(await tab.evaluate(() => document.activeElement.textContent), "Replay");
  if (shots) await tab.screenshot({path: path.join(shots, "07-movie-end.png")});
  await tab.evaluate(() => fixture.activity.flush());
  assert.deepEqual(await tab.evaluate(() => fixture.sent().map(e => [e.event_type, e.media_id, e.surface])),
    [["loved_it", "1:series:77", "player_end"]]);
});
