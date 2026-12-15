// The paused live card in the staged widget: real layout, remote keys through launch.js,
// a fake AVPlay and a fixture Xtream provider with one catch-up channel.
const {before, after, test} = require("node:test");
const assert = require("node:assert/strict");
const http = require("node:http");
const path = require("node:path");
const fs = require("node:fs");
const os = require("node:os");
const {execFileSync} = require("node:child_process");
const {pathToFileURL} = require("node:url");
const {chromium} = require("playwright");

const stage = fs.mkdtempSync(path.join(os.tmpdir(), "openiptv-live-pause-"));
const widget = pathToFileURL(path.join(stage, "index.html")).href;
const shots = process.env.LIVE_PAUSE_SHOTS; // optional directory for review screenshots
let browser;
before(async () => {
  execFileSync("python3", [path.join(__dirname, "../prepare.py"), stage, "--fixture-services"]);
  browser = await chromium.launch();
});
after(async () => {
  if (browser) await browser.close();
  fs.rmSync(stage, {recursive: true, force: true});
});

async function provider(t) {
  const at = Math.floor(Date.now() / 60000) * 60;
  const state = {channels: [
    {stream_id: 16293, name: "WORLD NEWS HD", num: 24, category_id: 1, tv_archive: 1, tv_archive_duration: 2},
    {stream_id: 16294, name: "SPORT 1", num: 25, category_id: 1}],
  guides: {16293: [{title: "Inside Story", start_timestamp: at - 1800, stop_timestamp: at + 1800},
    {title: "Newshour", start_timestamp: at + 1800, stop_timestamp: at + 5400}]}};
  const server = http.createServer((req, res) => {
    res.setHeader("access-control-allow-origin", "*");
    res.setHeader("access-control-allow-private-network", "true");
    if (req.method === "OPTIONS") { res.writeHead(204); res.end(); return; }
    const url = new URL(req.url, "http://fixture.local");
    if (url.pathname !== "/player_api.php") { res.writeHead(404); res.end(); return; }
    const action = url.searchParams.get("action") || "login";
    res.setHeader("content-type", "application/json");
    let payload = [];
    if (action === "login") payload = {user_info: {auth: 1, status: "Active"}, server_info: {timezone: "UTC"}};
    else if (action.endsWith("_categories")) payload = [{category_id: 1, category_name: "Featured"}];
    else if (action === "get_live_streams") payload = state.channels;
    else if (action === "get_short_epg" || action === "get_simple_data_table") {
      payload = {epg_listings: state.guides[url.searchParams.get("stream_id")] || []};
    }
    res.end(JSON.stringify(payload));
  });
  await new Promise(resolve => server.listen(0, "127.0.0.1", resolve));
  state.origin = "http://127.0.0.1:" + server.address().port;
  t.after(() => { server.closeAllConnections(); return new Promise(resolve => server.close(resolve)); });
  return state;
}

function fakeAVPlay() {
  window.tizen = {time: {getTimeFormat: () => "h:m:s ap"}};
  window.tunes = [];
  window.avcalls = [];
  window.webapis = {avplay: {
    open(url) {
      if (this.active) throw Error("Decoder already open");
      this.active = true;
      const parts = new URL(url).pathname.split("/");
      tunes.push({type: parts[1], stamp: parts[1] === "timeshift" ? parts.at(-2) : null, file: parts.at(-1)});
    },
    setListener(listener) { window.avListener = listener; },
    setDisplayRect() {}, setDisplayMethod() {}, setSilentSubtitle() {},
    prepareAsync(ok) { queueMicrotask(ok); },
    play() { avcalls.push("play"); }, pause() { avcalls.push("pause"); },
    getDuration() { return 3600000; }, getCurrentTime() { return 3000; },
    stop() { avcalls.push("stop"); }, close() { this.active = false; avcalls.push("close"); }
  }};
  // Advance the wall clock without waiting (the card refreshes once a second).
  const real = Date.now.bind(Date);
  window.skew = 0;
  Date.now = () => real() + window.skew;
}

const key = (page, keyCode) => page.evaluate(code => {
  (document.activeElement || document.body).dispatchEvent(new KeyboardEvent("keydown", {keyCode: code, which: code, bubbles: true, cancelable: true}));
}, keyCode);

test("Play/Pause shows a paused card on live TV, and Resume time-shifts a catch-up channel from the paused minute", async t => {
  const state = await provider(t);
  const context = await browser.newContext({viewport: {width: 1280, height: 720}});
  t.after(() => context.close());
  const page = await context.newPage();
  const errors = [];
  page.on("pageerror", error => errors.push(error.message));
  await page.addInitScript(fakeAVPlay);
  page.setDefaultTimeout(20000);
  await page.goto(widget);
  await page.locator("#welcome-provider").click();
  await page.locator("#address").fill(state.origin);
  await page.locator("#username").fill("viewer");
  await page.locator("#password").fill("fixture-pass");
  await page.locator("#connect").focus();
  await page.keyboard.press("Enter");
  await page.getByRole("navigation").getByRole("button", {name: "Live TV", exact: true}).click();
  await page.locator('[data-lib-key="browse/live:16293"]').click();
  await page.getByRole("button", {name: "Start over · ◀◀"}).waitFor();
  await page.evaluate(() => avListener.oncurrentplaytime(3000));

  // One press of the remote's Play/Pause: a visible, focused paused state.
  const cdp = await context.newCDPSession(page);
  await cdp.send("Emulation.setCPUThrottlingRate", {rate: 6});
  const pressed = await page.evaluate(() => new Promise(resolve => {
    const tasks = [];
    new PerformanceObserver(list => tasks.push(...list.getEntries().map(e => e.duration))).observe({type: "longtask"});
    const start = performance.now();
    window.pausedWindow = [Date.now()];
    document.activeElement.dispatchEvent(new KeyboardEvent("keydown", {keyCode: 10252, which: 10252, bubbles: true, cancelable: true}));
    window.pausedWindow.push(Date.now());
    const script = performance.now() - start;
    requestAnimationFrame(() => requestAnimationFrame(() => {
      const frame = performance.now() - start;
      setTimeout(() => resolve({script, frame, tasks}), 100);
    }));
  }));
  await cdp.send("Emulation.setCPUThrottlingRate", {rate: 1});
  console.log("pause key at 6x CPU:", JSON.stringify(pressed));
  assert.deepEqual(pressed.tasks, [], "no long task on the Pause key at 6× CPU");
  const card = page.locator(".tvp-paused");
  await card.waitFor();
  assert.equal(await page.locator(".tvp-paused-title").textContent(), "Paused");
  assert.match(await page.locator(".tvp-paused-context").textContent(), /^24 · |WORLD NEWS|Inside Story/);
  assert.match(await page.locator(".tvp-paused-offset").textContent(), /^0:0\d behind live$/);
  assert.equal(await page.evaluate(() => document.activeElement.textContent), "Resume");
  assert.ok(await page.locator(".tvp-panel").isHidden(), "the card replaces the controls");
  assert.deepEqual(await page.evaluate(() => avcalls), ["play", "pause"]);
  const box = await card.boundingBox();
  assert.ok(box.y + box.height <= 720 && box.x >= 0, "the card stays on screen");
  if (shots) await page.screenshot({path: path.join(shots, "chromium-paused.png")});

  await key(page, 39); await key(page, 39); await key(page, 13);
  await page.getByRole("heading", {name:"Audio & subtitles"}).waitFor();
  await key(page, 10009);
  assert.equal(await page.evaluate(() => document.activeElement.textContent), "Resume");
  assert.deepEqual(await page.evaluate(() => avcalls), ["play", "pause"]);

  // Four minutes later the paused minute is in the archive: Resume says where it starts.
  // The app reads the clock during the key press: either end of that window decides the minute.
  const minutes = await page.evaluate(() => {
    window.skew += 240000;
    return [...new Set(pausedWindow.map(ms => Math.floor((ms - 5000) / 60000) * 60000))].map(ms => [ms, TVFormat.time(ms)]);
  });
  await page.locator(".tvp-paused-note").filter({hasText: "catch-up from"}).waitFor();
  const label = await page.locator(".tvp-paused button").first().textContent();
  const [minute, from] = minutes.find(([, time]) => label === "Resume from " + time) || [];
  assert.ok(minute, label + " names the paused minute");
  assert.match(await page.locator(".tvp-paused-offset").textContent(), /^4:0\d behind live$/);
  assert.equal(await page.locator(".tvp-paused-note").textContent(), "Resume plays this channel’s catch-up from " + from);
  assert.deepEqual((await page.evaluate(() => avcalls)).slice(-2), ["stop", "close"], "the paused connection was released");
  if (shots) await page.screenshot({path: path.join(shots, "chromium-paused-4min.png")});
  await key(page, 13);
  await page.locator(".tvp-delay").first().waitFor();
  const stamp = new Date(minute).toISOString().replace(/^(\d+-\d+-\d+)T(\d+):(\d+).*$/, "$1:$2-$3");
  assert.deepEqual(await page.evaluate(() => tunes.at(-1)), {type: "timeshift", stamp, file: "16293.ts"});
  assert.equal(await card.isHidden(), true);
  await page.evaluate(() => avListener.oncurrentplaytime(1000));
  // Four minutes plus however far into its minute the pause fell (5–65 s, the frame lags 5 s).
  assert.match(await page.locator(".tvp-delay").first().textContent(), /^−[45]:\d\d behind live$/);

  // Back from time-shifted live hides the open bar first, then asks; Go live returns to the broadcast.
  await key(page, 10009);
  await page.locator(".tvp-panel").waitFor({state: "hidden"});
  await key(page, 10009);
  await page.getByText("Go back to live?").waitFor();
  assert.equal(await page.evaluate(() => document.activeElement.textContent), "Go live");
  if (shots) await page.screenshot({path: path.join(shots, "chromium-go-live.png")});
  await key(page, 13);
  await page.waitForFunction(() => tunes.at(-1).type === "live");

  // A channel without catch-up holds its buffer for 20 s, then only offers live.
  await key(page, 427);
  await page.waitForFunction(() => tunes.at(-1).file === "16294.ts");
  await page.evaluate(() => avListener.oncurrentplaytime(2000));
  await key(page, 10252);
  await card.waitFor();
  await page.evaluate(() => { window.skew += 25000; });
  await page.getByText("This channel can’t be paused for longer than 20 s").waitFor();
  assert.equal(await page.getByRole("button", {name: "Resume", exact: true}).count(), 0);
  assert.equal(await page.evaluate(() => document.activeElement.textContent), "Go live");
  if (shots) await page.screenshot({path: path.join(shots, "chromium-no-catchup.png")});
  await key(page, 10252);
  await page.waitForFunction(() => tunes.filter(t => t.file === "16294.ts").length === 2);
  await page.getByText("Back to live · this channel can’t be paused that long").waitFor();
  assert.deepEqual(errors, []);
});
