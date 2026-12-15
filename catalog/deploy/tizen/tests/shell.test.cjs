const {before, after, test} = require("node:test");
const assert = require("node:assert/strict");
const http = require("node:http");
const path = require("node:path");
const {settleFrames} = require("../bench/memory-counters.cjs");
const {harborMovie} = require("./fixtures/home.cjs");
const fs = require("node:fs");
const os = require("node:os");
const {execFileSync} = require("node:child_process");
const {pathToFileURL} = require("node:url");
const {chromium} = require("playwright");

const stage = fs.mkdtempSync(path.join(os.tmpdir(), "openiptv-widget-test-"));
const widget = pathToFileURL(path.join(stage, "index.html")).href;
let browser;
before(async () => {
  execFileSync("python3", [path.join(__dirname, "../prepare.py"), stage, "--fixture-services"]);
  assert.ok(fs.statSync(path.join(stage, "vendor/hls.js")).size > 0);
  browser = await chromium.launch();
});
after(async () => {
  if (browser) await browser.close();
  fs.rmSync(stage, {recursive: true, force: true});
});

test("the default widget opens on local provider entry without contacting an account service", async t => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "openiptv-local-widget-"));
  t.after(() => fs.rmSync(dir, {recursive: true, force: true}));
  execFileSync("python3", [path.join(__dirname, "../prepare.py"), dir]);
  const page = await browser.newPage();
  t.after(() => page.close());
  const requests = [];
  await page.route(/^https?:\/\//, route => {
    requests.push(new URL(route.request().url()).origin);
    return route.abort();
  });
  await page.goto(pathToFileURL(path.join(dir, "index.html")).href);
  await page.locator("#welcome-provider:focus").waitFor();
  assert.equal(await page.locator("#welcome-phone").isHidden(), true);
  assert.equal(await page.evaluate(() => TVAccount.enabled), false);
  await page.keyboard.press("Enter");
  await page.getByRole("heading", {name: "Add a provider"}).waitFor();
  assert.deepEqual(requests, []);
});

// A short uncompressed PCM track gives Chromium a real, seekable media clock.
function sample() {
  const rate = 8000, header = Buffer.alloc(44), data = Buffer.alloc(rate * 12, 128);
  header.write("RIFF"); header.writeUInt32LE(data.length + 36, 4); header.write("WAVEfmt ", 8);
  header.writeUInt32LE(16, 16); header.writeUInt16LE(1, 20); header.writeUInt16LE(1, 22);
  header.writeUInt32LE(rate, 24); header.writeUInt32LE(rate, 28);
  header.writeUInt16LE(1, 32); header.writeUInt16LE(8, 34);
  header.write("data", 36); header.writeUInt32LE(data.length, 40);
  return Buffer.concat([header, data]);
}

async function setup(t, initScript) {
  const media = sample();
  const state = {failMovies: false, offline: false, plays: 0, requests: []};
  const server = http.createServer((req, res) => {
    res.setHeader("access-control-allow-origin", "*");
    res.setHeader("access-control-allow-private-network", "true");
    const url = new URL(req.url, "http://fixture.local");
    if (req.method === "OPTIONS") { res.writeHead(204); res.end(); return; }
    if (url.pathname === "/logo.png") {
      res.writeHead(200, {"content-type": "image/png"});
      res.end(fs.readFileSync(path.join(stage, "icon.png")));
      return;
    }
    if (url.pathname.endsWith(".wav")) {
      state.plays++;
      const range = /^bytes=(\d+)-(\d*)$/.exec(req.headers.range || "");
      const start = range ? Number(range[1]) : 0;
      const end = range?.[2] ? Math.min(Number(range[2]), media.length - 1) : media.length - 1;
      if (start > end) { res.writeHead(416, {"content-range":"bytes */" + media.length}); res.end(); return; }
      const headers = {"content-type":"audio/wav", "accept-ranges":"bytes", "content-length":end + 1 - start};
      if (range) headers["content-range"] = "bytes " + start + "-" + end + "/" + media.length;
      res.writeHead(range ? 206 : 200, headers);
      res.end(media.subarray(start, end + 1));
      return;
    }
    if (url.pathname === "/list.m3u") {
      res.writeHead(200, {"content-type": "audio/x-mpegurl"});
      res.end('#EXTM3U\n#EXTINF:12 group-title="Movies",Playlist film\n' + state.origin + '/sample.wav\n');
      return;
    }
    if (url.pathname !== "/player_api.php") { res.writeHead(404); res.end(); return; }
    const action = url.searchParams.get("action") || "login";
    state.requests.push(action);
    if (action === "login" && state.holdLogin) return;   // a provider that never answers
    res.setHeader("content-type", "application/json");
    if (state.offline || (state.failMovies && action === "get_vod_streams")) {
      res.writeHead(503); res.end("{}"); return;
    }
    if (url.searchParams.get("username") !== "viewer" || url.searchParams.get("password") !== "fixture-pass") {
      res.end(JSON.stringify({user_info: {auth: 0}})); return;
    }
    const movie = harborMovie();
    let payload = [];
    if (action === "login") payload = {user_info: {auth: 1, status: "Active"}, server_info: {timezone: "UTC"}};
    else if (action === "get_live_categories" && state.liveCategories) payload = state.liveCategories;
    else if (action.endsWith("_categories")) payload = [{category_id: 1, category_name: "Featured"}];
    else if (action === "get_live_streams") payload = state.channels || [{stream_id: 30, name: "Local news", category_id: 1}];
    else if (["get_short_epg","get_simple_data_table"].includes(action) && state.guides) {
      const channel = url.searchParams.get("stream_id");
      (state.guideReads ||= []).push(channel);
      payload = {epg_listings: state.guides[channel] || []};
    }
    else if (action === "get_vod_streams") payload = [movie];
    else if (action === "get_vod_info") payload = {movie_data: movie, info: {plot: "From the fixture provider.", duration_secs: 12}};
    res.end(JSON.stringify(payload));
  });
  await new Promise((resolve, reject) => { server.once("error", reject); server.listen(0, "127.0.0.1", resolve); });
  state.origin = "http://127.0.0.1:" + server.address().port;
  t.after(() => { server.closeAllConnections(); return new Promise(resolve => server.close(resolve)); });

  const context = await browser.newContext({viewport: {width: 1280, height: 720}});
  t.after(() => context.close());
  const blocked = [], errors = [];
  await context.route(/^https?:\/\//, route => {
    const origin = new URL(route.request().url()).origin;
    if (origin === state.origin) return route.continue();
    blocked.push(origin);
    return route.abort();
  });
  const page = await context.newPage();
  if (initScript) await page.addInitScript(initScript);
  page.setDefaultTimeout(20000);
  page.on("pageerror", error => errors.push(error.message));
  t.after(() => { assert.deepEqual(errors, []); assert.deepEqual(blocked, []); });
  await page.goto(widget);
  // An empty TV opens on the two ways in, phone sign-in focused; Right and OK open the form.
  await page.getByRole("heading", {name: "Welcome to OpenIPTV"}).waitFor();
  assert.equal(page.url(), widget);
  assert.equal(await page.evaluate(() => document.activeElement.id), "welcome-phone");
  // The launch mark has handed over to the welcome page and finished fading out.
  await page.locator("#brand-loader").waitFor({state: "hidden"});
  await page.keyboard.press("ArrowRight");
  assert.equal(await page.evaluate(() => document.activeElement.id), "welcome-provider");
  await page.keyboard.press("Enter");
  await page.getByRole("heading", {name: "Add a provider"}).waitFor();
  // The form opens on the provider type, not in a text field (that would raise the TV's
  // keyboard); Down reaches the address and Up from it returns to the selected type.
  assert.equal(await page.evaluate(() => document.activeElement.id), "xtream-type");
  await page.keyboard.press("ArrowDown");
  assert.equal(await page.evaluate(() => document.activeElement.id), "address");
  await page.keyboard.press("ArrowUp");
  assert.equal(await page.evaluate(() => document.activeElement.id), "xtream-type");
  return {page, state};
}

async function connect(page, state, password = "fixture-pass") {
  await page.locator("#address").fill(state.origin);
  await page.locator("#username").fill("viewer");
  await page.locator("#password").fill(password);
  await page.locator("#connect").focus();
  await page.keyboard.press("Enter");
}

test("packaged widget registers supported keys, routes colors and digits, and reports connectivity", async t => {
  const {page, state} = await setup(t, () => {
    const keys = Array.from("0123456789", digit => ({name: digit, code: 1000 + Number(digit)}));
    ["ColorF0Red","ColorF1Green","ColorF2Yellow","ColorF3Blue","MediaPlay","MediaTrackNext","ChannelUp"].forEach(
      (name, i) => keys.push({name, code: 2000 + i}));
    window.tizen = {tvinputdevice: {getSupportedKeys: () => keys,
      registerKeyBatch(names) { window.registered = names; }}};
    window.webapis = {
      network: {
        NetworkState: {GATEWAY_DISCONNECTED: 5, GATEWAY_CONNECTED: 4, INTERNET_DISCONNECTED: 9, INTERNET_CONNECTED: 0},
        isConnectedToGateway: () => true,
        addNetworkStateChangeListener(fn) { window.networkChanged = fn; return 8; },
        removeNetworkStateChangeListener(id) { window.removedListener = id; }
      },
      avplay: {
        open(url) {
          if (this.active) throw new Error("Concurrent media connection");
          this.active = true;
          window.tunes = (window.tunes || []).concat(url);
        },
        setListener() {}, setDisplayRect(...rect) { window.videoRect = rect; }, setDisplayMethod() {}, setSilentSubtitle() {},
        prepareAsync(ok) { queueMicrotask(ok); }, play() {}, stop() {}, close() { this.active = false; }
      }
    };
  });
  state.liveCategories = [{category_id: 1, category_name: "Featured"}, {category_id: 2, category_name: "Local"}];
  state.channels = [{stream_id: 30, num: "7", name: "Local news", category_id: 2},
    {stream_id: 31, num: "12", name: "Harbor sports", category_id: 2}];
  const registered = await page.evaluate(() => window.registered);
  assert.equal(registered.length, 17);
  for (const name of ["0","9","ColorF0Red","ColorF1Green","ColorF2Yellow","ColorF3Blue","MediaTrackNext","ChannelUp"]) {
    assert.ok(registered.includes(name), name);
  }
  const notice = page.locator("#device-notice");
  assert.equal(await notice.isHidden(), true);
  await page.evaluate(() => networkChanged(5));
  assert.equal(await notice.innerText(), "Offline — showing saved titles");
  await page.evaluate(() => { networkChanged(9); networkChanged(0); });
  assert.equal(await notice.innerText(), "Back online");
  const remote = code => page.evaluate(keyCode => document.activeElement.dispatchEvent(
    new KeyboardEvent("keydown", {key: "Unidentified", keyCode, bubbles: true, cancelable: true})), code);
  const current = () => page.locator('#navigation [aria-current="page"]').getAttribute("data-route");
  await connect(page, state);
  await page.getByRole("heading", {name: "Home", exact: true}).waitFor();
  await remote(2000);
  await page.getByRole("button", {name: "Local", exact: true}).click();
  const channel = page.getByRole("button", {name: "Harbor sports", exact: true});
  await channel.waitFor();
  await remote(1001); await remote(1002);
  assert.equal(await channel.evaluate(node => node === document.activeElement), true);
  // OK on a channel tunes it.
  await page.keyboard.press("Enter");
  await page.locator("#player-root").waitFor();
  await remote(2002);
  assert.equal(await page.locator("#player-root").isVisible(), true);
  await remote(1007);
  assert.equal(await page.locator("#player-root .tvp-channel-entry").innerText(), "7");
  await page.keyboard.press("Enter");
  assert.equal(await page.evaluate(() => tunes.length), 2);
  const nativeScreen = await page.locator("#player-root object").elementHandle();
  await remote(2000);
  const guide = page.locator("#library-root.lib-has-preview");
  await guide.locator(".lib-card:focus").waitFor();
  assert.equal(await guide.locator(".lib-category[aria-pressed=true]").textContent(), "Local");
  assert.equal(await page.evaluate(() => document.activeElement.tvItem.id), "30");
  assert.equal(await current(), "live");
  assert.ok(await nativeScreen.evaluate(node => node.isConnected));
  assert.equal(await page.evaluate(() => tunes.length), 2);
  const windowLayout = await page.evaluate(() => {
    const surface = document.querySelector(".tvp-surface").getBoundingClientRect();
    const pane = document.querySelector(".lib-browse-main").getBoundingClientRect();
    const inHole = document.elementsFromPoint(surface.x + 10, surface.y + 10);
    return {rect: videoRect, beside: pane.right <= surface.left, hole: !inHole.some(n => n.closest("#shell")),
      backgrounds: [document.documentElement, document.body, document.querySelector("#player-root")].map(n => getComputedStyle(n).backgroundColor)};
  });
  assert.deepEqual(windowLayout, {rect: [1208, 130, 640, 360], beside: true, hole: true,
    backgrounds: Array(3).fill("rgba(0, 0, 0, 0)")});
  // Sample the compositor output inside the native plane's hole.
  const pixel = await page.screenshot({omitBackground: true, clip: {x: 1000, y: 180, width: 1, height: 1}});
  const alpha = await page.evaluate(async png => {
    const image = new Image();
    image.src = "data:image/png;base64," + png;
    await image.decode();
    const ctx = document.createElement("canvas").getContext("2d");
    ctx.drawImage(image, 0, 0);
    return ctx.getImageData(0, 0, 1, 1).data[3];
  }, pixel.toString("base64"));
  assert.equal(alpha, 0);
  await page.keyboard.press("ArrowRight");
  await page.keyboard.press("Enter"); // Tune the second card in place.
  assert.equal(await page.evaluate(() => tunes.length), 3);
  assert.equal(await guide.locator(".lib-card:focus").getAttribute("data-lib-key"), "browse/live:31");
  assert.ok(await page.locator("#player-root[data-preview]").isVisible());
  await page.keyboard.press("Enter"); // Already playing: expand.
  assert.deepEqual(await page.evaluate(() => videoRect), [0, 0, 1920, 1080]);
  await remote(10009);
  await guide.locator(".lib-card:focus").waitFor();
  await page.keyboard.press("ArrowRight");
  await page.locator(".tvp-expand:focus").waitFor();
  await page.keyboard.press("Enter");
  assert.deepEqual(await page.evaluate(() => videoRect), [0, 0, 1920, 1080]);
  const currentScreen = await page.locator("#player-root object").elementHandle();
  await page.keyboard.press("ArrowRight");
  await page.locator("#player-root").getByRole("button", {name: "Guide", exact: true}).focus();
  await page.keyboard.press("Enter");
  await guide.locator(".gg-grid:focus").waitFor();
  assert.ok(await currentScreen.evaluate(node => node.isConnected));
  await remote(2002);
  await page.getByRole("button", {name:"Channel details",exact:true}).click();
  const watchLive = page.getByRole("button", {name: "Back to full screen", exact: true});
  await watchLive.waitFor();
  // The channel plays on in the corner over its Details, and Back to full screen returns to it.
  assert.ok(await page.locator("#player-root[data-mini]").isVisible());
  assert.equal(await page.evaluate(() => tunes.length), 3);
  await watchLive.click();
  assert.equal(await page.locator("#player-root:not([data-preview])").isVisible(), true);
  assert.equal(await page.evaluate(() => tunes.length), 3);
  await remote(10009); // The Details page that offered Back to full screen,
  await page.locator('#library-root.lib-type-detail [data-lib-key="play"]:focus').waitFor();
  await remote(10009); // the player's Guide,
  await page.locator(".gg-grid").waitFor();
  await remote(10009); // full screen again,
  assert.equal(await page.locator("#player-root:not([data-preview])").isVisible(), true);
  await remote(10009); // the directory that started the channel,
  await guide.locator(".lib-card:focus").waitFor();
  assert.equal(await page.evaluate(() => tunes.length), 3);
  // Back leaves the directory like any page (its category, then Home); the channel plays on
  // in the corner, without a second tune.
  await remote(10009);
  await guide.locator(".lib-category[aria-pressed=true]:focus").waitFor();
  assert.ok(await page.locator("#player-root[data-preview]").isVisible());
  await remote(10009);
  await page.locator("#library-root.lib-type-home").waitFor();
  assert.ok(await page.locator("#player-root[data-mini]").isVisible());
  assert.equal(await page.evaluate(() => [tunes.length, webapis.avplay.active].join()), "3,true");
  // Only Back on the window itself stops it: a toast says so and CH▲ brings it back.
  await page.locator("#player-root .tvp-expand").focus();
  await remote(10009);
  assert.equal(await page.locator("#player-root").isHidden(), true);
  assert.equal(await page.evaluate(() => webapis.avplay.active), false);
  assert.deepEqual(await notice.evaluate(box => [box.querySelector(".ui-toast-text").textContent,
    box.querySelector(".ui-toast-hint").textContent]), ["Stopped Harbor sports", "CH ▲ to resume"]);
  assert.equal(await page.evaluate(() => document.activeElement.closest("#library-root") !== null), true);
  await remote(2006);
  await page.locator("#player-root:not([data-preview])").waitFor();
  assert.equal(await page.evaluate(() => [tunes.length, webapis.avplay.active].join()), "4,true");
  await page.keyboard.press("ArrowRight");
  await remote(10009);
  await page.locator(".tvp-panel").waitFor({state: "hidden"});
  await remote(10009);
  await page.locator("#library-root.lib-type-home").waitFor();
  await page.locator("#player-root .tvp-expand").focus();
  await remote(10009);
  assert.equal(await page.locator("#player-root").isHidden(), true);

  await remote(2001);
  const search = page.locator("input[type=search]");
  await search.waitFor();
  await remote(2002);
  assert.equal(await current(), "favorites");
  await remote(2003);
  assert.equal(await current(), "continue");
  await remote(2001);
  await search.click();
  await page.keyboard.type("123");
  await remote(2000);
  assert.equal(await search.inputValue(), "123");
  assert.equal(await current(), "search");
  await page.evaluate(() => window.dispatchEvent(new PageTransitionEvent("pagehide")));
  assert.equal(await page.evaluate(() => window.removedListener), 8);
});


test("cold start restores sorted Live TV and focus, and waits for OK before resuming the channel that actually played", async t => {
  const {page, state} = await setup(t, () => {
    window.opens = [];
    window.webapis = {avplay: {
      open(url) { opens.push(url); }, setListener() {}, setDisplayRect() {}, setDisplayMethod() {}, setSilentSubtitle() {},
      prepareAsync(ok) { queueMicrotask(ok); }, play() {}, stop() {}, close() {}
    }};
  });
  state.liveCategories = [{category_id: 1, category_name: "Featured"}, {category_id: 2, category_name: "Local"}];
  state.channels = [{stream_id: 30, name: "Harbor news", num: 7, category_id: 2, stream_icon: state.origin + "/logo.png"},
    {stream_id: 31, name: "Sports desk", num: 9, category_id: 2}];
  const now = Math.floor(Date.now() / 1000);
  state.guides = {30: [{title:"City report", start_timestamp:now - 1800, stop_timestamp:now + 1800},
    {title:"The weather", start_timestamp:now + 1800, stop_timestamp:now + 3600}]};
  await connect(page, state);
  await page.getByRole("button", {name: "Live TV", exact: true}).click();
  await page.getByRole("button", {name: "Local", exact: true}).click();
  await page.getByRole("button", {name: "Sort · Default"}).click();
  await page.getByRole("button", {name: "A–Z"}).click();
  await page.getByRole("button", {name: "Sports desk", exact: true}).click();
  await page.locator(".tvp-live-number").waitFor();
  await page.evaluate(() => document.dispatchEvent(new KeyboardEvent("keydown", {keyCode: 427, bubbles:true})));
  await page.getByRole("heading", {name: "Harbor news", exact: true}).waitFor();
  await page.locator(".tvp-programme").filter({hasText: "City report"}).waitFor();
  assert.equal(await page.locator(".tvp-live-next").innerText(), "Next " +
    await page.evaluate(at => TVFormat.time(at), (now + 1800) * 1000) + " The weather");
  await page.waitForFunction(() => document.querySelector(".tvp-live-logo")?.naturalWidth > 0);
  assert.ok(await page.locator(".tvp-programme-progress").evaluate(n => n.value > .49 && n.value < .51));
  assert.equal(state.guideReads.filter(id => id === "31").length, 1, "Details and the live player share the provider read");
  assert.equal(await page.locator(".tvp-live-number").textContent(), "7");
  await page.evaluate(() => {
    Object.defineProperty(document, "hidden", {configurable: true, value: true});
    Object.defineProperty(document, "visibilityState", {configurable: true, value: "hidden"});
    document.dispatchEvent(new Event("visibilitychange"));
    window.dispatchEvent(new PageTransitionEvent("pagehide"));
  });
  const json = await page.evaluate(() => localStorage.getItem("openiptv.tv.resume.v2"));
  assert.doesNotMatch(json, /fixture-pass|https?:\/\/|viewer\/|directUrl/);
  assert.equal(JSON.parse(json)[0].playing.id, "30");
  assert.equal(await page.locator("#player-root").isHidden(), true);
  await page.reload();
  const offer = page.getByRole("button", {name: "Resume Harbor news"});
  await offer.waitFor();
  await page.locator('.lib-card[data-lib-key="browse/live:31"]:focus').waitFor();
  assert.equal(await page.getByRole("button", {name: "Local", exact: true}).getAttribute("aria-pressed"), "true");
  assert.ok(await page.getByRole("button", {name: "Sort · A–Z"}).isVisible());
  assert.equal(await page.evaluate(() => opens.length), 0);
  assert.equal(await page.locator('script[src="player.js"]').count(), 0);
  const news = page.getByRole("button", {name: "Harbor news", exact: true});
  await news.focus();
  await page.evaluate(() => {
    Object.defineProperty(document, "hidden", {configurable:true, value:true});
    document.dispatchEvent(new Event("visibilitychange"));
    delete document.hidden;
    document.dispatchEvent(new Event("visibilitychange"));
  });
  assert.equal(await news.evaluate(node => node === document.activeElement), true);
  await offer.focus();
  await page.keyboard.press("Enter");
  await page.locator("#player-root .tvp-live-number").waitFor();
  assert.equal(await page.evaluate(() => opens.length), 1);
  assert.match(await page.evaluate(() => new URL(opens[0]).pathname), /\/30\./);
  assert.equal(await offer.isHidden(), true);
});

test("the local widget connects, navigates with a remote and decodes a direct provider stream", async t => {
  const {page, state} = await setup(t);
  await connect(page, state, "wrong");
  await page.locator("#password-error").getByText("The provider didn’t accept this username and password. Check both and try again.").waitFor();
  state.failMovies = true;
  await connect(page, state);
  await page.getByRole("heading", {name: "Home", exact: true}).waitFor();
  await page.getByText("Couldn’t load Movies.").waitFor();
  state.failMovies = false;
  await page.getByRole("button", {name: "Try again", exact: true}).click();
  await page.getByRole("button", {name: "Harbor film", exact: true}).waitFor();
  assert.equal(state.plays, 0);
  assert.deepEqual(await page.locator("script[src]").evaluateAll(tags => tags.map(tag => tag.getAttribute("src"))),
    ["boot.js", "config.js", "startup-bundle.js"]);
  assert.deepEqual(await page.evaluate(() => [typeof TVPlayer, typeof TVSports, typeof qrcode, typeof TVSearchWasm]),
    ["undefined", "undefined", "undefined", "undefined"]);

  const nav = page.locator("#navigation");
  await nav.getByRole("button", {name: "Home"}).focus();
  for (const route of ["search", "live", "guide", "movie"]) {
    await page.keyboard.press("ArrowDown");
    assert.equal(await page.evaluate(() => document.activeElement.dataset.route), route);
  }
  await page.keyboard.press("Enter");
  const category = page.locator(".lib-categories").getByRole("button", {name: "Featured", exact: true});
  await page.locator('.lib-type-movie [data-lib-key="browse/movie:40"]').waitFor();
  assert.equal(await nav.getByRole("button", {name: "Movies"}).getAttribute("aria-current"), "page");
  await category.focus();
  await page.keyboard.press("ArrowLeft");
  assert.ok(await page.evaluate(() => !!document.activeElement.closest("#navigation")));
  await page.getByRole("button", {name: "Harbor film", exact: true}).click();
  await page.getByText("From the fixture provider.").waitFor();
  await page.getByRole("button", {name: "Add to Favorites"}).click();
  await page.getByRole("button", {name: "Play", exact: true}).click();
  await page.waitForFunction(() => {
    const video = document.querySelector("#player-root video");
    return video && !video.paused && video.readyState >= 2 && video.currentTime > .3;
  });
  assert.ok(state.plays > 0);
  assert.equal(await page.locator('script[src="player.js"]').count(), 1);
  assert.equal(await page.locator("video").evaluate(node => new URL(node.currentSrc).origin), state.origin);
  await page.keyboard.press("Escape");
  await page.locator(".tvp-panel").waitFor({state: "hidden"});
  await page.keyboard.press("Escape");
  await page.getByRole("button", {name: "Resume", exact: true}).waitFor();
  await page.evaluate(() => document.dispatchEvent(new KeyboardEvent("keydown", {keyCode: 10009, bubbles: true})));
  await category.waitFor();
  assert.equal(await page.evaluate(() => document.activeElement.dataset.libKey), "browse/movie:40");
  await nav.getByRole("button", {name: "Continue watching"}).click();
  await page.locator('.lib-card[data-lib-key="continue/movie:40"]').waitFor();
  assert.equal(page.url(), widget);
});

test("favorites and source selection survive a file reload and an unavailable provider", async t => {
  const {page, state} = await setup(t);
  await connect(page, state);
  await page.getByRole("button", {name: "Harbor film", exact: true}).click();
  await page.getByRole("button", {name: "Add to Favorites"}).click();
  const nav = page.locator("#navigation");
  await nav.getByRole("button", {name: "Live TV", exact: true}).click();
  await page.getByRole("button", {name: "Local news", exact: true}).evaluate(node => node.tvDetails());
  await page.getByRole("button", {name: "Hide channel", exact: true}).click();
  await page.getByText("No titles in this category.").waitFor();
  await nav.getByRole("button", {name: "Settings"}).click();
  await page.getByRole("tab", {name: "Channels"}).click();
  await page.getByRole("button", {name: "Restore Local news", exact: true}).click();
  await nav.getByRole("button", {name: "Live TV", exact: true}).click();
  await page.getByRole("button", {name: "Local news", exact: true}).waitFor();
  await nav.getByRole("button", {name: "Settings"}).click();
  await page.getByRole("tab", {name: "Providers"}).click();
  await page.getByRole("button", {name: "Add provider"}).click();
  await page.getByRole("button", {name: "M3U playlist"}).click();
  await page.locator("#address").fill(state.origin + "/list.m3u");
  await page.locator("#connect").click();
  await page.getByRole("button", {name: "Playlist film", exact: true}).waitFor();
  await nav.getByRole("button", {name: "Favorites"}).click();
  await page.getByText("No favorites yet").waitFor();
  await page.reload();
  await page.getByText("No favorites yet").waitFor();
  await nav.getByRole("button", {name: "Settings"}).click();
  state.offline = true;
  await page.getByRole("tab", {name: "Providers"}).click();
  // The playlist shares the Xtream login's server, so that card names its login too (L8).
  const sameHost = new URL(state.origin).host;
  assert.deepEqual(await page.locator("#source-list .set-label").allTextContents(), [sameHost + " · viewer", sameHost]);
  await page.locator("#source-list .set-row").filter({hasText: "Xtream · viewer"}).click();
  await page.locator('[data-lib-key="home-favorites/movie:40"]').waitFor();
  await page.reload();
  await nav.getByRole("button", {name: "Favorites"}).click();
  await page.locator('[data-lib-key="favorites/movie:40"]').waitFor();
  assert.equal(page.url(), widget);
});

test("two discrete ArrowRight presses on packaged Home report dwell on the intervening poster", async t => {
  const {page, state} = await setup(t);
  await require("../bench/startup.cjs").seed(page, stage, true);
  const generation = 7, batches = [];
  const items = [40,41,42].map((id, rank) => ({
    id:"item_" + String(id).padStart(32,"0"), delivery_id:"delivery_" + "1".repeat(32),
    provider_id:1, kind:"MOVIE", media_id:"1:movie:" + id, rank,
    media:{id:"1:movie:" + id, remote_id:String(id), type:"MOVIE", provider_id:1, name:"Poster " + id, active:true}
  }));
  await page.route("**/v1/**", async route => {
    const req = route.request(), path = new URL(req.url()).pathname;
    let body = {items:[]};
    if (path === "/account/v1/bootstrap") body = {sync_version:1, account:{subject:"fixture-viewer"}, providers:[
      {id:"provider-1",kind:"xtream",revision:2,display_name:"TV",configuration:{endpoint:state.origin,username:"viewer",password:"fixture-pass"}}]};
    if (path === "/v1/me/profiles") body = {profiles:[{id:"default", name:"Main", is_default:true}]};
    if (path === "/v1/me/home") body = {viewing_context_version:1, sections:[{id:"PERSONALIZED", title:"For you", items}]};
    if (path === "/v1/me/sync") body = {results:(req.postDataJSON().recommendation_events || []).map(e =>
      ({event_id:e.event_id, kind:"recommendation_event", accepted:true}))};
    if (path === "/v1/me/viewing-context") {
      if (req.method() === "POST") {
        batches.push(req.postDataJSON());
        return route.fulfill({status:204});
      }
      body = {generation,enabled:true};
    }
    return route.fulfill({json:body});
  });
  await page.goto(widget);
  await page.waitForFunction(() => document.querySelector("#viewing-context")?.getAttribute("aria-pressed") === "true");
  const card = id => page.locator('[data-lib-key="home-profile-PERSONALIZED/movie:' + id + '"]');
  const key = key => page.evaluate(key => document.activeElement.dispatchEvent(
    new KeyboardEvent("keydown",{key,bubbles:true,cancelable:true,repeat:false})),key);
  const time = Date.now();
  await page.clock.setFixedTime(time);
  await card(40).focus();
  await key("ArrowRight");
  await card(41).locator(":scope:focus").waitFor();
  // Use Chromium's real intersection delivery for the card and stage before
  // advancing the dwell clock. The shell owns focus for both arrow presses.
  const ratios = await card(41).evaluate(card => new Promise(resolve => {
    const ratios = new Map(), stage = document.querySelector(".lib-stage");
    const observer = new IntersectionObserver(entries => {
      for (const entry of entries) ratios.set(entry.target,entry.intersectionRatio);
      if (ratios.size === 2) {observer.disconnect(); resolve([ratios.get(card),ratios.get(stage)]);}
    },{threshold:[0,.5]});
    observer.observe(card); observer.observe(stage);
  }));
  assert.ok(ratios.every(r => r >= .5), "card/stage intersection ratios " + ratios);
  const journey = await card(41).evaluate(node => node.tvVisit?.journey);
  await page.clock.setFixedTime(time + 4500);
  await key("ArrowRight");
  await card(42).locator(":scope:focus").waitFor();
  await key("Enter");
  await page.locator(".lib-detail").waitFor();
  const reported = page.waitForResponse(res => res.url().endsWith("/v1/me/viewing-context") &&
    res.request().method() === "POST" && res.request().postDataJSON().events.some(e => e.event_type === "details_exit"));
  await key("Escape");
  assert.equal((await reported).status(),204);
  const dwells = batches.flatMap(b => b.events).filter(e => e.event_type === "stage_dwell");
  assert.deepEqual(dwells.map(e => [e.media_id,e.display_section_id,e.display_rank,e.dwell_bucket]), [
    ["1:movie:41","home-profile-PERSONALIZED",1,"3_9s"]
  ]);
  assert.equal(dwells[0].item_id,items[1].id);
  assert.equal(dwells[0].journey_id,journey);
  assert.ok(batches.every(b => b.generation === generation));
});

test("phone approval opens the selected viewer's local TV Home and syncs their choices", async t => {
  const {page, state} = await setup(t, () => {
    window.previewWrites = [];
    window.launchRequest = JSON.parse(sessionStorage.getItem("fixture-tile") || "null");
    window.tizen = {
      ApplicationControlData:class { constructor(key,value) { Object.assign(this,{key,value}); } },
      ApplicationControl:class { constructor(op,uri,mime,category,data) { this.data = data; } },
      application:{
        getCurrentApplication:() => ({getRequestedAppControl:() => ({appControl:window.launchRequest})}),
        launchAppControl(req, id, ok, fail, reply) {
          if (id !== "OpenTVDev1.service") throw Error("Unexpected service");
          previewWrites.push(JSON.parse(req.data[0].value[0]));
          reply.onsuccess([{key:"preview",value:["applied"]}]);
        }
      }
    };
  });
  const catalog = "https://catalog.example.invalid", issuer = "https://identity.example.invalid/realms/openiptv";
  const scopes = [], events = [], token = "fixture-tv-access", kid = "p_00112233445566778899aabbccddeeff";
  const sportsLink = {name:"Arena TV",channel_remote_id:"30",channel_id:"1:live:30"};
  let lockedSportsChannel = true, command, failAck = false, holdTitle;
  const registered = new Set(), acknowledgements = [], attempts = [];
  function sendCommand(id, payload) {
    command = {id:id.repeat(32), viewer_profile_id:"default", expires_at:new Date(Date.now() + 60000).toISOString(), ...payload};
  }
  const json = (route, data) => route.fulfill({contentType:"application/json", body:JSON.stringify(data),
    headers:{"access-control-allow-origin":"*", "access-control-allow-headers":"*"}});
  await page.route(issuer + "/**", async route => {
    const {pathname} = new URL(route.request().url());
    if (pathname.endsWith("/auth/device")) return json(route, {device_code:"private-device", user_code:"ABCD-EFGH",
      verification_uri:issuer + "/device",verification_uri_complete:issuer + "/device?user_code=ABCD-EFGH",expires_in:300,interval:1});
    if (pathname.endsWith("/token")) return json(route,{access_token:token,refresh_token:"fixture-refresh",expires_in:3600,token_type:"Bearer"});
    if (pathname.endsWith("/revoke")) return json(route,{});
    await route.abort();
  });
  await page.route(catalog + "/**", async route => {
    const req = route.request(), {pathname} = new URL(req.url());
    assert.equal(req.headers().authorization,"Bearer " + token);
    if (pathname === "/account/v1/bootstrap") return json(route,{sync_version:1,account:{subject:"fixture-viewer",name:"Household"},
      providers:[{id:"provider-1",kind:"xtream",display_name:"TV",revision:2,
        configuration:{endpoint:state.origin,username:"viewer",password:"fixture-pass"}}]});
    if (pathname === "/v1/me/profiles") return json(route,{profiles:[
      {id:"default",name:"Main",is_default:true}, {id:kid,name:"Alex",is_kids:true}]});
    const viewer = req.headers()["x-openiptv-profile-id"];
    assert.equal(req.headers()["x-openiptv-provider-id"],"provider-1");
    assert.ok(["default",kid].includes(viewer));
    if (/^\/v1\/me\/devices\/[a-f0-9]{32}$/.test(pathname) && req.method() === "PUT") {
      assert.deepEqual(req.postDataJSON().capabilities, ["play","details","search"]);
      registered.add(viewer);
      return route.fulfill({status:204});
    }
    if (/\/commands$/.test(pathname)) {
      assert.ok(registered.has(viewer));
      if (command && command.viewer_profile_id === viewer) return json(route,command);
      await new Promise(resolve => setTimeout(resolve, 100));
      return route.fulfill({status:204}).catch(() => {});
    }
    if (pathname.endsWith("/ack")) {
      assert.equal(pathname.split("/").at(-2), command.id);
      attempts.push(command.id);
      if (failAck) { failAck = false; return route.fulfill({status:503}); }
      acknowledgements.push(command.id);
      command = null;
      return route.fulfill({status:204});
    }
    if (decodeURIComponent(pathname) === "/v1/media/1:movie:40") {
      await holdTitle;
      return json(route,{
      id:"1:movie:40", remote_id:"40", provider_id:1, type:"MOVIE", name:"Harbor film", active:true,
      duration_ms:12000, stream_url:state.origin + "/sample.wav"});
    }
    if (pathname === "/v1/live/directory") return json(route, {regions:[{id:"UK",name:"United Kingdom",channels:1,
      genres:{sports:1}}],genres:[{id:"sports",name:"Sports"}]});
    if (pathname === "/v1/live/channels") return json(route, {total:1, items:[{id:"lc_arena",name:"Arena TV",
      region:"UK",genre:"sports",stream_count:1,streams:[{id:"1:live:30",provider_id:1,remote_id:"30",type:"LIVE",
        name:"Arena TV",active:true,locked:lockedSportsChannel,stream_url:state.origin + "/sample.wav"}]}]});
    if (pathname === "/v1/media/now-next") return json(route,{items:[]});
    if (pathname === "/v1/sports/events") return json(route,{items:[
      {id:"event-1",fixture_id:"match-1",title:"Harbor v City",start_at:new Date().toISOString(),status:"LIVE",
        match_clock:"52′",competition:"Cup",home_score:1,away_score:0,channels:[sportsLink]}]});
    if (pathname === "/v1/football/fixtures") return json(route,{items:[
      {id:"match-1",home_team:"Harbor",away_team:"City",kickoff_at:new Date().toISOString(),status:"LIVE",channels:[sportsLink]}]});
    if (pathname === "/v1/football/fixtures/match-1/match") return json(route,{fixture_id:"match-1",status:"LIVE",home_score:1,away_score:0,
      home:{name:"Harbor",starters:[{name:"A. Player",shirt_number:7}]},away:{name:"City",starters:[]},
      stats:[{label:"Possession",home:54,away:46,unit:"%"}],events:[{time_label:"30′",player:"A. Player",type:"GOAL",team:"home"}]});
    if (decodeURIComponent(pathname) === "/v1/media/1:live:30") return json(route,{id:"1:live:30",provider_id:1,remote_id:"30",type:"LIVE",
      name:"Arena TV",active:true,locked:lockedSportsChannel,stream_url:state.origin + "/sample.wav"});
    if (decodeURIComponent(pathname) === "/v1/media/1:episode:21/segments") {
      assert.equal(viewer, "default");
      return json(route, {items:[{type:"INTRO", source:"aniskip", start_ms:0, end_ms:8000}]});
    }
    if (pathname === "/v1/me/home") {
      scopes.push(viewer);
      const episode = {kind:"EPISODE", id:"continue-21", media_id:"1:episode:21", provider_id:1, continuation_type:"NEXT",
        parent_series:{id:"1:series:s", remote_id:"s", provider_id:1, type:"SERIES", name:"Harbor"},
        episode:{id:"1:episode:21", series_id:"1:series:s", series_remote_id:"s", provider_id:1, name:"The Pier",
          season_number:1, episode_number:2, stream_url:state.origin + "/sample.wav"}};
      return json(route,{sections:[{id:"personalized",title:"Picked for " + (viewer === kid ? "Alex" : "Main"),
        items:[{id:"delivered-40",media_id:"1:movie:40",provider_id:1,kind:"MOVIE",delivery_id:"delivery",
          media:{id:"1:movie:40",remote_id:"40",type:"MOVIE",provider_id:1,name:"Harbor film",active:true}}]},
        ...(viewer === "default" ? [{id:"CONTINUATION", title:"Continue watching", items:[episode]}] : [])]});
    }
    if (pathname === "/v1/me/sync") {
      const payload=req.postDataJSON(), results=[];
      for (const [key,kind] of [["recommendation_events","recommendation_event"],["favorites","favorite"],["progress","progress"]]) {
        for (const row of payload[key] || []) {events.push({viewer,...row});results.push({kind,event_id:row.event_id,accepted:true});}
      }
      return json(route,{results});
    }
    if (pathname === "/v1/me/favorites") return json(route,{items:viewer === kid ? [
      {media_id:"1:movie:41",media:{id:"1:movie:41",remote_id:"41",type:"MOVIE",provider_id:1,name:"Saved on Fire TV",active:true}}
    ] : []});
    await route.abort();
  });
  await page.locator("#cancel-form").click();
  await page.getByRole("button",{name:"Sign in with your phone"}).click();
  await page.getByText("ABCD-EFGH").waitFor();
  await page.getByRole("img",{name:"Scan to sign in on your phone"}).waitFor();
  await page.getByRole("button",{name:"Alex · Kids"}).click();
  await page.getByRole("heading",{name:"Picked for Alex"}).waitFor();
  await page.waitForFunction(() => previewWrites.at(-1)?.sections[0]?.tiles[0]?.title === "Harbor film");
  assert.deepEqual(await page.evaluate(() => previewWrites.at(-1).sections.map(row=>row.title)),["For you"]);
  assert.equal(page.url(),widget);
  await page.locator(".lib-shelf").filter({hasText:"Picked for Alex"}).getByRole("button",{name:"Harbor film",exact:true}).click();
  await page.getByRole("button",{name:"Rate this title"}).click();
  await page.getByRole("button",{name:"Love this",exact:true}).click();
  await page.getByRole("button",{name:"Add to Favorites"}).click();
  for (let n=0;n<60 && !events.some(e=>e.operation==="UPSERT");n++) await new Promise(resolve=>setTimeout(resolve,50));
  assert.ok(events.some(e=>e.viewer===kid && e.event_type==="loved_it" && e.media_id==="1:movie:40"));
  assert.ok(events.some(e=>e.viewer===kid && e.operation==="UPSERT" && e.media_id==="1:movie:40"));
  await page.getByRole("navigation").getByRole("button",{name:"Favorites",exact:true}).click();
  await page.getByRole("button",{name:"Saved on Fire TV",exact:true}).waitFor();
  await page.getByRole("button",{name:"Harbor film",exact:true}).waitFor();
  const settingsNav = page.getByRole("navigation").getByRole("button", {name:"Settings"});
  await settingsNav.click();
  await page.getByRole("tab", {name:"Channels"}).click();
  await page.getByRole("button", {name:"Match alerts · On"}).click();
  assert.equal(await page.locator("#match-alerts").getAttribute("aria-pressed"), "false");
  await page.getByRole("navigation").getByRole("button",{name:"Sports",exact:true}).click();
  const match = page.getByRole("button",{name:/Harbor v City/});
  await match.waitFor();
  assert.equal(await page.locator('script[src="sports.js"]').count(), 1);
  assert.equal(await page.locator('script[src="player.js"]').count(), 0);
  assert.equal(await match.count(),1);
  await match.focus();
  await page.keyboard.press("Enter");
  await page.getByText("30′ · Goal · A. Player · Harbor",{exact:true}).waitFor();
  // The match centre is tabs only; a live match refreshes itself (V66).
  assert.deepEqual(await page.locator(".sports-section .lib-controls button").allTextContents(), ["Timeline","Statistics","Lineups"]);
  await page.getByRole("button",{name:"Statistics"}).click();
  await page.getByText("Possession · 54% – 46%",{exact:true}).waitFor();
  await page.getByRole("button",{name:"Lineups"}).click();
  await page.getByText("7 · A. Player",{exact:true}).waitFor();
  await page.getByRole("button",{name:"Watch on Arena TV"}).click();
  await page.getByText("This channel is unavailable for this viewer.").waitFor();
  assert.equal(state.plays,0);
  lockedSportsChannel = false;
  await page.getByRole("button",{name:"Watch on Arena TV"}).click();
  await page.waitForFunction(() => !document.querySelector("#player-root").hidden && document.querySelector("#player-root video")?.currentTime > 0);
  await page.locator(".tvp-match strong").filter({hasText:"Harbor 1–0 City"}).waitFor();
  assert.equal(await page.locator('script[src="match-mode.js"]').count(), 1);
  const media = await page.locator("#player-root video").elementHandle();
  const plays = state.plays;
  if (await page.locator(".tvp-panel").isVisible()) await page.keyboard.press("Escape");
  await page.keyboard.press("Escape");
  // Back returns to the fixture's channel action; the channel plays on in the corner.
  await page.locator('[data-lib-key^="sports-channel-"]:focus').waitFor();
  assert.ok(await page.locator("#player-root[data-mini]").isVisible());
  assert.ok(await page.locator(".tvp-match").isHidden());
  assert.ok(await media.evaluate(node => node.isConnected && !node.paused));
  assert.equal(state.plays, plays);
  // Live TV frames the same decoder in its directory. Back on a row only leaves for the
  // category column; Back on the window itself stops the channel.
  await page.getByRole("navigation").getByRole("button",{name:"Live TV",exact:true}).click();
  await page.locator(".lib-has-preview .lib-guide-list .lib-card").first().waitFor();
  assert.ok(await media.evaluate(node => node.isConnected && !node.paused));
  await page.keyboard.press("Escape");
  await page.locator(".lib-has-preview .lib-category[aria-pressed=true]:focus").waitFor();
  assert.ok(await media.evaluate(node => node.isConnected && !node.paused));
  await page.locator("#player-root .tvp-expand").focus();
  await page.keyboard.press("Escape");
  await page.locator("#library-root.lib-type-live:not(.lib-has-preview) .lib-guide-list").waitFor();
  await page.locator("#device-notice .ui-toast-text").getByText(/^Stopped .+/).waitFor();
  assert.equal(await page.locator("#device-notice .ui-toast-hint").textContent(), "CH ▲ to resume");
  await page.locator('[data-lib-key="category/directory/now"]').click();
  const tile = page.locator('.dir-mosaic [data-lib-key="browse/live:30"]');
  await tile.focus();
  await page.keyboard.press("Enter");
  const previewRow = page.locator('.lib-has-preview .lib-guide-list [data-lib-key="browse/live:30"]:focus');
  await previewRow.waitFor();
  await page.waitForFunction(() => document.querySelector("#player-root[data-preview] video")?.currentTime > 0);
  const previewVideo = await page.locator("#player-root video").elementHandle();
  await page.keyboard.press("Enter");
  await page.locator("#player-root:not([data-preview]) video").waitFor();
  assert.ok(await previewVideo.evaluate(node => node.isConnected && !node.paused));
  await page.keyboard.press("Escape");
  await previewRow.waitFor();
  await page.locator("#player-root .tvp-expand").focus();
  await page.keyboard.press("Escape");
  await page.locator("#player-root").waitFor({state:"hidden"});
  await page.getByRole("navigation").getByRole("button",{name:"Sports", exact:true}).click();
  await match.waitFor();
  await page.getByRole("button",{name:"Alex · Switch profile"}).click();
  await page.getByRole("button",{name:"Main",exact:true}).click();
  await page.getByRole("heading",{name:"Picked for Main"}).waitFor();
  assert.deepEqual(scopes,[kid,"default"]);
  const episode = page.locator('[data-lib-key="home-continue/episode:21"]');
  await episode.focus();
  await page.evaluate(() => document.activeElement.dispatchEvent(new KeyboardEvent("keydown",
    {key:"MediaPlayPause", bubbles:true, cancelable:true})));
  const skip = page.getByRole("button",{name:"Skip intro",exact:true});
  await skip.click();
  await page.waitForFunction(() => document.querySelector("#player-root video")?.currentTime >= 8);
  await page.keyboard.press("Escape");
  await page.locator(".tvp-panel").waitFor({state: "hidden"});
  await page.keyboard.press("Escape");
  // Back from the player lands on the card that started it, never on <body> (C1).
  await page.waitForFunction(() => document.activeElement?.dataset.libKey === "home-continue/episode:21");
  await page.getByRole("navigation").getByRole("button",{name:"Favorites",exact:true}).click();
  await page.getByText("No favorites yet").waitFor();
  assert.equal(await page.getByRole("button",{name:"Saved on Fire TV",exact:true}).count(),0);
  // Drive the packaged account transport, Details play action, player and Search.
  assert.deepEqual(Array.from(registered).sort(), ["default",kid].sort());
  async function acked(id) {
    for (let n = 0; n < 120 && !acknowledgements.includes(id.repeat(32)); n++) await new Promise(resolve => setTimeout(resolve, 40));
    assert.ok(acknowledgements.includes(id.repeat(32)), "expected remote acknowledgement " + id);
  }
  sendCommand("1", {type:"details", media_id:"1:movie:40"});
  await page.locator("#library-root.lib-type-detail").waitFor();
  await acked("1");
  failAck = true;
  sendCommand("2", {type:"play", media_id:"1:movie:40", position_ms:3000});
  await page.waitForFunction(() => document.querySelector("#player-root video")?.currentTime >= 3);
  await acked("2");
  assert.equal(attempts.filter(id => id === "2".repeat(32)).length, 2);
  assert.equal(await page.getByRole("alertdialog").count(), 0);
  const originalVideo = await page.locator("#player-root video").elementHandle();
  // A tile from the launcher uses the same signed viewer and switch consent as the phone.
  await page.evaluate(() => {
    const req = {operation:"http://samsung.com/appcontrol/operation/eden_resume",
      data:[{key:"PAYLOAD",value:[JSON.stringify({values:JSON.stringify({v:1,action:"details",kind:"movie",id:"1:movie:40"})})]}]};
    window.launchRequest = req;
    dispatchEvent(new Event("appcontrol"));
  });
  const fromHub = page.getByRole("alertdialog",{name:"Request from Smart Hub"});
  await fromHub.getByText("Switch to Harbor film?").waitFor();
  await fromHub.getByRole("button",{name:"Later"}).click();
  assert.ok(await originalVideo.evaluate(el=>el.isConnected && !el.paused));
  sendCommand("3", {type:"play", media_id:"1:movie:40"});
  await page.getByRole("button",{name:"Play now",exact:true}).waitFor();
  await page.getByRole("button",{name:"Later",exact:true}).click();
  await acked("3");
  assert.ok(await originalVideo.evaluate(el => el.isConnected && !el.paused));
  sendCommand("4", {type:"search", query:"الميناء"});
  await page.getByRole("button",{name:"Open now",exact:true}).waitFor();
  await page.keyboard.press("ArrowLeft");
  await page.keyboard.press("Enter");
  await acked("4");
  assert.equal(await page.locator(".lib-search input").inputValue(), "الميناء");
  assert.ok(await page.locator("#player-root").isHidden());
  const vault = await page.evaluate(() => localStorage.getItem("openiptv.tv.account.v1"));
  assert.ok(JSON.parse(vault).sealed);
  assert.ok(!vault.includes(token) && !vault.includes("fixture-refresh"));
  await settingsNav.click();
  assert.equal(await page.locator("#match-alerts").getAttribute("aria-pressed"), "true");
  // The child viewer leaves during playback. Choosing Main on the next boot
  // must neither disclose that channel nor consume the child's resume offer.
  await page.getByRole("button",{name:"Main · Switch profile"}).click();
  await page.getByRole("button",{name:"Alex · Kids"}).click();
  await settingsNav.click();
  await page.getByRole("tab", {name:"Channels"}).click();
  await page.getByRole("button", {name:"Match alerts · Off"}).waitFor();
  await page.getByRole("navigation").getByRole("button",{name:"Sports",exact:true}).click();
  await match.click();
  await page.getByRole("button",{name:"Watch on Arena TV"}).click();
  await page.waitForFunction(() => document.querySelector("#player-root video")?.currentTime > 0);
  const beforeResume = state.plays;
  await page.reload();
  assert.ok(await page.locator("#resume-live").isHidden());
  await page.getByRole("button",{name:"Main",exact:true}).click();
  await page.getByRole("heading",{name:"Picked for Main"}).waitFor();
  assert.ok(await page.locator("#resume-live").isHidden());
  await page.reload();
  await page.getByRole("button",{name:"Alex · Kids"}).click();
  const resume = page.getByRole("button",{name:"Resume Arena TV"});
  await resume.waitFor();
  await match.waitFor();
  assert.match(await resume.textContent(), /▼ or Play/, "the chip says how to reach it");
  // Down past the page's last row reaches the chip.
  await page.evaluate(() => {
    const all = [...document.querySelectorAll("#library-root " + TVFocus.selector)].filter(TVFocus.visible);
    all.at(-1).focus();
  });
  for (let i = 0; i < 12 && !(await resume.evaluate(el => el === document.activeElement)); i++) await page.keyboard.press("ArrowDown");
  assert.ok(await resume.evaluate(el => el === document.activeElement), "Down from the bottom of the page reaches Resume");
  lockedSportsChannel = true;
  await resume.focus();
  await page.keyboard.press("Enter");
  await page.getByText("This channel is no longer available.",{exact:true}).waitFor();
  assert.ok(await resume.isHidden());
  assert.equal(state.plays,beforeResume);
  await page.reload();
  await page.getByRole("button",{name:"Main",exact:true}).click();
  await page.waitForFunction(() => previewWrites.at(-1)?.sections.length === 2);
  await page.locator('#navigation [data-route="account"]').click();
  await page.getByRole("button",{name:"Main",exact:true}).waitFor();
  // A personal tile belongs to the saved viewer even if the widget is at the picker.
  await page.evaluate(() => {
    const tile = previewWrites.at(-1).sections[1].tiles[0];
    window.launchRequest = {operation:"http://samsung.com/appcontrol/operation/eden_resume",
      data:[{key:"PAYLOAD",value:[JSON.stringify({values:tile.action_data})]}]};
    dispatchEvent(new Event("appcontrol"));
  });
  await page.locator(".lib-type-detail [data-lib-key=play]").waitFor();
  await page.evaluate(() => sessionStorage.setItem("fixture-tile",JSON.stringify(launchRequest)));
  let release;
  holdTitle = new Promise(resolve => { release = resolve; });
  await page.reload();
  // The launch mark stays up with its caption until the requested title's Details is ready.
  await page.locator("#brand-loader").getByText("Opening title…").waitFor();
  assert.equal(await page.locator(".lib-type-home").count(),0);
  release();
  await page.locator(".lib-type-detail [data-lib-key=play]").waitFor();
  await page.locator("#brand-loader").waitFor({state:"hidden"});
  assert.equal(await page.evaluate(() => TVBrandLoader.active()),false);
  await page.keyboard.press("Escape");
  await page.locator(".lib-type-home").waitFor();
  await page.evaluate(() => sessionStorage.removeItem("fixture-tile"));
  await page.locator('#navigation [data-route="account"]').click();
  // Sign out asks first; the sheet's safe answer has focus.
  await page.getByRole("button",{name:"Sign out",exact:true}).click();
  const ask = page.getByRole("alertdialog",{name:"Sign out of OpenIPTV?"});
  await ask.waitFor();
  assert.equal(await page.evaluate(() => document.activeElement.textContent), "Stay signed in");
  // Review R2: a Smart Hub tile that takes over closes the question; it is not left live
  // under the new page, so ▼ OK there can't sign the viewer out.
  await page.evaluate(() => {
    const tile = previewWrites.at(-1).sections[1].tiles[0];
    window.launchRequest = {operation:"http://samsung.com/appcontrol/operation/eden_resume",
      data:[{key:"PAYLOAD",value:[JSON.stringify({values:tile.action_data})]}]};
    dispatchEvent(new Event("appcontrol"));
  });
  await page.locator(".lib-type-detail [data-lib-key=play]").waitFor();
  await ask.waitFor({state:"detached"});
  assert.equal(await page.evaluate(() => !!TVFocus.dialog()), false);
  await page.keyboard.press("Escape");
  await page.locator(".lib-type-home").waitFor();
  await page.locator('#navigation [data-route="account"]').click();
  await page.getByRole("button",{name:"Sign out",exact:true}).click();
  await ask.waitFor();
  await ask.getByRole("button",{name:"Sign out",exact:true}).click();
  await page.getByRole("heading",{name:"Welcome to OpenIPTV"}).waitFor();
  await page.locator("#device-notice").getByText(/^Signed out\./).waitFor();
  await page.waitForFunction(() => previewWrites.at(-1)?.sections.length === 0);
  assert.doesNotMatch(await page.evaluate(()=>localStorage.getItem("openiptv.tv.preview.v1")), /1:movie|Harbor|fixture-viewer/);
  assert.equal(page.url(),widget);
});

test("a remote can find an unmounted channel, open its Details with Yellow or the OSD, and play the focused card", async t => {
  const {page, state} = await setup(t, () => {
    window.opens = [];
    window.webapis = {avplay:{
      open(url) { if (this.active) throw Error("second decoder"); this.active = true; opens.push(new URL(url).pathname.split("/").pop()); },
      setListener(fn) { this.listener = fn; }, setDisplayRect() {}, setDisplayMethod() {}, setSilentSubtitle() {},
      prepareAsync(ok) { queueMicrotask(ok); }, play() { queueMicrotask(() => this.listener.oncurrentplaytime(2000)); },
      getCurrentTime() { return 2000; }, stop() {}, close() { this.active = false; }
    }};
  });
  state.channels = Array.from({length:120}, (_, i) => ({stream_id:i+1, num:i+1, name:"Station " + (i+1), category_id:1}));
  await connect(page, state);
  await page.getByRole("navigation").getByRole("button",{name:"Live TV",exact:true}).click();
  const grid = page.locator(".lib-vgrid");
  await grid.locator(".lib-card").first().waitFor();
  const far = grid.locator('[data-lib-key="browse/live:96"]');
  assert.equal(await far.count(), 0);
  await page.keyboard.type("96");
  assert.equal(await page.locator("#browse-channel-entry").innerText(), "96");
  assert.equal(await far.evaluate(n => n === document.activeElement), true);
  const remote = keyCode => page.evaluate(keyCode => document.activeElement.dispatchEvent(
    new KeyboardEvent("keydown",{key:"Unidentified",keyCode,bubbles:true,cancelable:true})), keyCode);
  await remote(405); // Yellow before Favorites.
  const details = page.locator("#library-root.lib-type-detail");
  await details.getByRole("heading",{name:"Station 96",exact:true}).waitFor();
  await details.getByRole("button",{name:"Add to Favorites"}).focus();
  await remote(10252); // Play/Pause runs the Details primary action.
  await page.locator("#player-root .tvp-live-number").waitFor();
  assert.match(await page.evaluate(() => opens.at(-1)), /^96\./);
  await page.keyboard.press("ArrowRight");
  await page.getByRole("button",{name:"Channel details",exact:true}).click();
  await details.getByRole("button",{name:"Back to full screen",exact:true}).waitFor();
  // The channel stays in the corner over its Details. Back on that window stops it.
  assert.ok(await page.locator("#player-root[data-mini]").isVisible());
  assert.equal(await page.evaluate(() => webapis.avplay.active), true);
  await page.locator("#player-root .tvp-expand").focus();
  await remote(10009);
  assert.equal(await page.locator("#player-root").isHidden(), true);
  assert.equal(await page.evaluate(() => webapis.avplay.active), false);
  assert.equal(await page.evaluate(() => document.activeElement.closest("#library-root") !== null), true);
  await page.getByRole("navigation").getByRole("button",{name:"Live TV",exact:true}).click();
  await page.getByRole("button",{name:"Enter number",exact:true}).click();
  const pad = page.locator("#browse-number-pad");
  await pad.getByRole("button",{name:"1",exact:true}).click();
  await pad.getByRole("button",{name:"2",exact:true}).click();
  await pad.getByRole("button",{name:"Tune",exact:true}).click();
  await page.waitForFunction(() => opens.at(-1).startsWith("12."));
  await page.keyboard.press("ArrowDown");
  const strip = page.locator(".tvp-strip");
  assert.equal(await strip.locator(".tvp-strip-row").count(), 9);
  assert.ok(await strip.evaluate(n => n.getBoundingClientRect().bottom <= innerHeight), "the full strip fits on the TV canvas");
  // Time the actual keydown route and flush its style and layout once per frame.
  const timings = await strip.evaluate(async section => {
    const list = section.querySelector('[role=listbox]');
    const rows = Array.from(list.children);
    const move = async key => {
      await new Promise(requestAnimationFrame);
      const started = performance.now();
      list.dispatchEvent(new KeyboardEvent("keydown", {key, bubbles:true, cancelable:true}));
      list.querySelector('[aria-selected=true]').getBoundingClientRect();
      return performance.now() - started;
    };
    const interior = [], edge = [];
    for (let i = 0; i < 60; i++) interior.push(await move(i % 2 ? "ArrowUp" : "ArrowDown"));
    const sameOrder = rows.every((row, index) => row === list.children[index]);
    for (let i = 0; i < rows.length && list.lastElementChild.getAttribute("aria-selected") !== "true"; i++) {
      await move("ArrowDown");
    }
    const before = list.lastElementChild.textContent;
    for (let i = 0; i < 30; i++) edge.push(await move("ArrowDown"));
    const advanced = before !== list.lastElementChild.textContent;
    const reused = rows.every(row => row.parentElement === list);
    function summary(samples) {
      samples.sort((a,b) => a-b);
      return {p95:samples[Math.ceil(samples.length * .95) - 1], max:samples.at(-1)};
    }
    return {sameOrder, advanced, reused, focused:document.activeElement === list, interior:summary(interior), edge:summary(edge)};
  });
  assert.ok(timings.sameOrder && timings.advanced && timings.reused && timings.focused);
  t.diagnostic("Local Chromium channel cursor, milliseconds " + JSON.stringify({interior:timings.interior, edge:timings.edge}));
  await page.keyboard.press("ArrowDown"); await page.keyboard.press("ArrowRight");
  await strip.getByRole("button",{name:"Back to channels"}).waitFor();
  assert.match(await page.evaluate(() => opens.at(-1)), /^12\./);
  await remote(413);
  const first = page.locator(".lib-vgrid .lib-card").first();
  await first.focus();
  const selected = await first.evaluate(n => n.tvItem.id);
  await remote(415);
  await page.waitForFunction(id => opens.at(-1).split(".")[0] === id, selected);
  await remote(413);
  await page.getByRole("navigation").getByRole("button",{name:"Home",exact:true}).click();
  const recents = page.locator(".lib-shelf").filter({has:page.getByRole("heading",{name:"Recent channels",exact:true})});
  await recents.getByRole("button",{name:"Station 96",exact:true}).click();
  await page.waitForFunction(() => opens.at(-1).startsWith("96."));
});

test("staged device-only widget uses the archive URL and keeps channel labels and strip focus distinct", async t => {
  const {page, state} = await setup(t, () => {
    window.tizen = {time:{getTimeFormat:() => "h:m:s ap"}};
    window.tunes = [];
    window.webapis = {avplay:{
      open(url) {
        if (this.active) throw Error("Decoder already open");
        this.active = true;
        const parts = new URL(url).pathname.split("/");
        tunes.push({type:parts[1], file:parts.at(-1)});
      },
      setListener() {}, setDisplayRect() {}, setDisplayMethod() {}, setSilentSubtitle() {},
      prepareAsync(ok) { queueMicrotask(ok); }, play() {}, getDuration() { return 3600000; },
      getCurrentTime() { return 0; }, stop() {}, close() { this.active = false; }
    }};
  });
  const at = Math.floor(Date.now()/60000)*60;
  state.channels = [
    {stream_id:16293, name:"16293 BLUE SPORT 2 DE UHD", num:24, category_id:1, tv_archive:1, tv_archive_duration:2},
    {stream_id:16294, name:"AL JAZEERA EN", num:25, category_id:1}];
  state.guides = {16293:[{title:"Cup final",start_timestamp:at-1800,stop_timestamp:at+1800},
    {title:"After the match",start_timestamp:at+1800,stop_timestamp:at+3600}]};
  await connect(page, state);
  const nav = page.getByRole("navigation");
  await nav.getByRole("button", {name:"Settings"}).click();
  assert.ok(await page.locator("#match-alerts").isHidden());
  await nav.getByRole("button", {name:"Live TV", exact:true}).click();
  await page.locator('[data-lib-key="browse/live:16293"]').click();
  await page.getByRole("button", {name:"Start over · ◀◀"}).waitFor();
  assert.equal(await page.locator(".tvp-live-next").innerText(), "Next " +
    await page.evaluate(ms => TVFormat.time(ms), (at+1800)*1000) + " After the match");
  assert.equal(await page.locator(".tvp-time").textContent(), "");
  await page.keyboard.press("ArrowLeft");
  await page.keyboard.press("Enter");
  await page.getByRole("button", {name:"Go live"}).waitFor();
  assert.ok(await page.locator(".tvp-delay").isVisible());
  assert.deepEqual(await page.evaluate(() => tunes.at(-1)), {type:"timeshift",file:"16293.ts"});
  await page.getByRole("button", {name:"Go live"}).click();
  await page.keyboard.press("ArrowDown");
  await page.keyboard.press("ArrowDown");
  const rows = page.locator(".tvp-strip-row"), playing = rows.locator('strong').first();
  assert.equal(await playing.textContent(), "24  Blue Sport 2");
  assert.equal(await rows.nth(1).locator("strong").textContent(), "25  Al Jazeera");
  const style = r => r.evaluate(n => [getComputedStyle(n).borderInlineStartColor,getComputedStyle(n).backgroundColor]);
  assert.equal((await style(rows.first()))[0], "rgb(98, 216, 176)");
  // The focused row takes the shared focus fill (--focus, the UI's white), with no mint edge.
  assert.deepEqual(await style(rows.nth(1)), ["rgba(0, 0, 0, 0)","rgb(228, 233, 240)"]);
  await page.keyboard.press("Enter");
  await page.keyboard.press("Escape");
  await page.evaluate(() => document.dispatchEvent(new KeyboardEvent("keydown", {key:"Guide", keyCode:458, bubbles:true})));
  await page.locator("#player-root[data-preview] .tvp-preview-caption strong").waitFor();
  assert.equal(await page.locator(".tvp-preview-caption strong").textContent(), "25  Al Jazeera");
  assert.equal(await page.locator('script[src="match-mode.js"]').count(), 0);
});

test("Settings is a TV page: sections, rows with values, a choice sheet, and Back to the section, the menu, then Home", async t => {
  const {page, state} = await setup(t);
  // First run: the provider form alone, no section column.
  assert.ok(await page.locator(".set-sections").isHidden());
  // Validation in words before any request: an empty address names the field and takes focus.
  await page.locator("#connect").focus();
  await page.keyboard.press("Enter");
  await page.locator("#address-error").getByText(/^Enter the server address from your provider/).waitFor();
  assert.equal(await page.evaluate(() => document.activeElement.id), "address");
  assert.equal(await page.locator("#address").getAttribute("aria-invalid"), "true");
  // A provider that doesn't answer: Connect keeps focus and reads Cancel while the test runs;
  // Back stops the test and says so, and the form stays.
  state.holdLogin = true;
  await connect(page, state);
  await page.locator("#connection-status").getByText("Testing the connection to " + new URL(state.origin).host + "…").waitFor();
  assert.deepEqual(await page.evaluate(() => [document.activeElement.id, document.activeElement.textContent]), ["connect", "Cancel"]);
  assert.ok(await page.locator("#cancel-form").isHidden());
  await page.keyboard.press("Escape");
  await page.locator("#connection-status").getByText(/^Stopped testing\./).waitFor();
  assert.deepEqual(await page.evaluate(() => [document.activeElement.id, document.activeElement.textContent]), ["connect", "Connect"]);
  assert.ok(await page.locator("#cancel-form").isVisible());
  state.holdLogin = false;
  // ▼ from Password, and from Show, is Connect, never Back (critic C17).
  const focusedId = () => page.evaluate(() => document.activeElement.id);
  await page.locator("#password").focus();
  await page.keyboard.press("ArrowDown");
  assert.equal(await focusedId(), "connect");
  await page.locator("#reveal-password").focus();
  await page.keyboard.press("ArrowDown");
  assert.equal(await focusedId(), "connect");
  // Back, or the form's Back button, never drops typed fields without asking; the safe
  // answer is focused, and Back on the question keeps editing with every value intact.
  await page.keyboard.press("Escape");
  const discard = page.getByRole("alertdialog", {name: "Discard what you typed?"});
  await discard.waitFor();
  assert.equal(await page.evaluate(() => document.activeElement.textContent), "Keep editing");
  await page.keyboard.press("Escape");
  await discard.waitFor({state: "detached"});
  assert.equal(await focusedId(), "connect");
  await page.locator("#cancel-form").click();
  await discard.getByRole("button", {name: "Keep editing", exact: true}).click();
  await discard.waitFor({state: "detached"});
  assert.deepEqual(await page.evaluate(() => ["address", "username", "password"].map(id => document.getElementById(id).value)),
    [state.origin, "viewer", "fixture-pass"]);
  assert.ok(await page.getByRole("heading", {name: "Add a provider"}).isVisible());
  // A bare host:port works (typing http:// is the slowest part on the remote's keyboard).
  await connect(page, {origin: state.origin.replace(/^http:\/\//, "")});
  const host = new URL(state.origin).host;
  await page.locator("#device-notice").getByText("Connected to " + host, {exact: true}).waitFor();
  const nav = page.locator("#navigation");
  await nav.getByRole("button", {name: "Settings"}).waitFor();
  await nav.getByRole("button", {name: "Settings"}).click();
  const active = () => page.evaluate(() => document.activeElement.getAttribute("aria-label") || document.activeElement.textContent);
  // Device-only: no hidden channels and no match alerts, so no Channels section.
  assert.deepEqual(await page.getByRole("tab").allTextContents(), ["Account", "Home screen", "Playback", "Subtitles", "Screen", "Providers", "About"]);
  assert.equal(await active(), "Account");
  // Each section says what it is for; rows carry a hint under the label.
  assert.match(await page.locator('.set-section[data-section="account"] .set-intro').innerText(), /OpenIPTV account/);
  assert.equal(await page.locator("#account-action").getAttribute("aria-description"),
    "Bring your profiles, favorites and progress from your OpenIPTV account.");
  assert.ok(await page.getByRole("button", {name: "Sign in with your phone"}).isVisible());
  await page.keyboard.press("ArrowDown");
  await page.keyboard.press("ArrowDown");
  await page.keyboard.press("ArrowDown");
  assert.equal(await active(), "Subtitles");
  // Subtitles reads and writes the player's own per-viewer preferences, loaded on demand.
  await page.keyboard.press("ArrowRight");
  await page.waitForFunction(() => document.activeElement.getAttribute("aria-label") === "Subtitle language · As the TV");
  assert.ok(await page.locator("#subtitle-online").isHidden(), "online help needs a signed-in viewer");
  await page.keyboard.press("Enter");
  const languages = page.getByRole("dialog", {name: "Subtitle language"});
  await languages.waitFor();
  assert.equal(await active(), "Off");
  await page.keyboard.press("ArrowDown");
  await page.keyboard.press("Enter");
  await languages.waitFor({state: "detached"});
  await page.waitForFunction(() => document.activeElement.getAttribute("aria-label") === "Subtitle language · Arabic");
  assert.equal(JSON.parse(await page.evaluate(() => localStorage.getItem("openiptv.tv.subtitles.v1")))[0].language, "ar");
  await page.keyboard.press("ArrowLeft");
  await page.keyboard.press("ArrowDown");
  assert.equal(await active(), "Screen");
  assert.ok(await page.getByRole("button", {name: "Sign in with your phone"}).isHidden());
  await page.keyboard.press("ArrowRight");
  assert.equal(await active(), "Ambient screen · After 5 minutes");
  // OK opens a right-hand choice sheet on the current value; picking one updates the row.
  await page.keyboard.press("Enter");
  const sheet = page.getByRole("dialog", {name: "Ambient screen"});
  await sheet.waitFor();
  assert.equal(await active(), "After 5 minutes");
  await page.keyboard.press("ArrowDown");
  await page.keyboard.press("Enter");
  await sheet.waitFor({state: "detached"});
  assert.equal(await active(), "Ambient screen · After 10 minutes");
  assert.equal(await page.evaluate(() => localStorage.getItem("openiptv.tv.ambient.v1")), "10");
  // Back closes a sheet first, then rows → section → the menu → Home.
  await page.keyboard.press("Enter");
  await sheet.waitFor();
  await page.keyboard.press("Escape");
  await sheet.waitFor({state: "detached"});
  assert.equal(await active(), "Ambient screen · After 10 minutes");
  await page.keyboard.press("ArrowLeft");
  assert.equal(await active(), "Screen");
  await page.keyboard.press("ArrowRight");
  await page.keyboard.press("Escape");
  assert.equal(await active(), "Screen");
  await page.keyboard.press("Escape");
  assert.ok(await page.evaluate(() => document.querySelector("#navigation").contains(document.activeElement)));
  assert.ok(await page.locator("#settings").isVisible());
  await page.keyboard.press("Escape");
  assert.ok(await page.locator("#settings").isHidden());
  assert.ok(await page.locator("#library-root").isVisible());

  // About: version, provider status, account, catalog refresh and storage; no URLs or credentials.
  await nav.getByRole("button", {name: "Settings"}).click();
  await page.getByRole("tab", {name: "About"}).click();
  await page.locator("#about-rows").getByText(host + " · Connected", {exact: true}).waitFor();
  const about = await page.locator("#about-rows").innerText();
  const version = /<widget\b[^>]*\bversion="([^"]+)"/.exec(require("node:fs").readFileSync(path.join(__dirname, "../app/config.xml"), "utf8"))[1];
  assert.match(about, new RegExp("App version\\s+" + version.replace(/\./g, "\\.")));
  assert.match(about, /Account\s+Not signed in/);
  assert.match(about, /Catalog refreshed\s+Today at \d\d:\d\d/);
  assert.match(about, /Stored on this TV\s+\d/);
  assert.doesNotMatch(about, /https?:|viewer|fixture-pass|localhost/);
  // Providers: Add provider opens the form in place; Back returns to the provider list.
  await page.getByRole("tab", {name: "Providers"}).click();
  await page.getByRole("button", {name: "Add provider"}).click();
  assert.equal(await page.evaluate(() => document.activeElement.id), "xtream-type");
  // Typed, then Back: asked first; Discard leaves for the provider list with nothing kept.
  await page.locator("#address").fill("typed.example:8080");
  await page.locator("#cancel-form").focus();
  await page.keyboard.press("Escape");
  await page.getByRole("alertdialog", {name: "Discard what you typed?"}).getByRole("button", {name: "Discard", exact: true}).click();
  await page.locator("#source-list").waitFor();
  await page.getByRole("button", {name: "Add provider"}).click();
  assert.equal(await page.locator("#address").inputValue(), "");
  await page.locator("#cancel-form").focus();
  await page.keyboard.press("Escape");
  assert.ok(await page.locator("#connection").isHidden());
  assert.ok(await page.locator("#source-list").isVisible());
  assert.equal(await page.evaluate(() => document.activeElement.closest("#source-list") !== null), true);
  assert.equal(await active(), host + " · In use");
  // Forget asks in a sheet with the safe answer focused; Back keeps the provider.
  await page.locator("#forget-source").focus();
  await page.keyboard.press("Enter");
  const ask = page.getByRole("alertdialog", {name: "Forget " + host + "?"});
  await ask.waitFor();
  assert.equal(await active(), "Keep provider");
  await page.keyboard.press("Escape");
  await ask.waitFor({state: "detached"});
  assert.equal(await active(), "Forget provider · " + host);
  await page.keyboard.press("Enter");
  await ask.waitFor();
  await page.keyboard.press("ArrowDown");
  assert.equal(await active(), "Forget provider");
  await page.keyboard.press("Enter");
  // The last provider gone: the welcome page again, and a toast says what happened.
  await page.getByRole("heading", {name: "Welcome to OpenIPTV"}).waitFor();
  await page.locator("#device-notice").getByText("Removed " + host + " from this TV", {exact: true}).waitFor();
  assert.equal(await page.evaluate(() => document.activeElement.id), "welcome-phone");
  assert.equal(await page.evaluate(() => JSON.parse(localStorage.getItem("openiptv.tv.sources.v1") || "{}").entries?.length || 0), 0);
});

test("Search types with an on-screen keypad: OK types, Right enters results, Left and Back return; digits, a keyboard and Arabic type too", async t => {
  const {page, state} = await setup(t);
  await connect(page, state);
  const nav = page.locator("#navigation");
  await nav.locator('[data-route="search"]').waitFor();
  await nav.locator('[data-route="search"]').click();
  const field = page.getByRole("searchbox");
  const focused = () => page.evaluate(() => document.activeElement.dataset.libKey || document.activeElement.tagName);
  // The page opens on the keypad, not the field, so Samsung's keyboard stays closed.
  await page.waitForFunction(() => document.activeElement?.dataset.libKey === "key/a");
  const press = async (...keys) => { for (const key of keys) await page.keyboard.press(key); };
  // a b c d e f g / h i j k l m n / o p q r s t u / v w x y z ' -
  await press("ArrowDown", "Enter", "ArrowUp", "Enter", "ArrowDown", "ArrowDown", "ArrowRight", "ArrowRight", "ArrowRight", "Enter");
  assert.equal(await field.inputValue(), "har");
  assert.equal(await focused(), "key/r");
  await page.locator('[data-lib-key="results-movie/movie:40"]').waitFor();
  assert.equal(await focused(), "key/r");
  // Right past the keypad's edge enters the results; Left from their first column returns.
  await press("ArrowRight", "ArrowRight", "ArrowRight");
  assert.equal(await focused(), "key/u");
  await press("ArrowRight");
  assert.equal(await focused(), "results-movie/movie:40");
  await press("ArrowLeft");
  assert.equal(await focused(), "key/u");
  await press("ArrowRight");
  assert.equal(await focused(), "results-movie/movie:40");
  // Back steps from the results to the keypad, then leaves Search.
  await press("Escape");
  assert.equal(await focused(), "key/u");
  // Up from the top row reaches the field (OK there opens the system keyboard); Down returns.
  await page.locator('[data-lib-key="key/space"]').focus();
  await press("ArrowUp");
  assert.equal(await focused(), "query");
  await press("ArrowDown");
  assert.match(await focused(), /^key\//);
  // Number keys and a USB keyboard type into the query, never into channel-number entry.
  await page.locator('[data-lib-key="key/clear"]').focus();
  await press("Enter");
  assert.equal(await field.inputValue(), "");
  await press("4", "k");
  assert.equal(await field.inputValue(), "4k");
  assert.ok(await page.locator("#browse-channel-entry").isHidden());
  await press("Backspace");
  assert.equal(await field.inputValue(), "4");
  await page.locator('[data-lib-key="key/delete"]').focus();
  await press("Enter");
  assert.equal(await field.inputValue(), "");
  // Typing while a result has focus brings focus back to the keypad before results change.
  await press("H", "a", "r");
  await page.locator('[data-lib-key="results-movie/movie:40"]').waitFor();
  await page.locator('[data-lib-key="results-movie/movie:40"]').focus();
  await press("b");
  assert.equal(await field.inputValue(), "Harb");
  assert.match(await focused(), /^key\//);
  // Arabic layout: right-to-left keys that type Arabic letters.
  await page.locator('[data-lib-key="key/mode/arabic"]').focus();
  await press("Enter");
  assert.equal(await page.locator('[data-lib-key="key/mode/arabic"]').getAttribute("aria-pressed"), "true");
  assert.equal(await page.locator(".lib-keys-grid").getAttribute("dir"), "rtl");
  await page.locator('[data-lib-key="key/clear"]').focus();
  await press("Enter");
  await page.locator('[data-lib-key="key/ب"]').focus();
  await press("Enter", "ArrowLeft", "Enter");
  assert.equal(await field.inputValue(), "بت");
  // Back from the keypad leaves Search for Home.
  await press("Escape");
  await page.waitForFunction(() => document.querySelector("#library-root .lib-mode-search") === null &&
    !document.querySelector("#library-root").classList.contains("lib-mode-search"));
});

test("a signed-out Smart Hub title returns a browsing TV to Home", async t => {
  const {page,state} = await setup(t);
  const cdp = await page.context().newCDPSession(page);
  await cdp.send("Emulation.setCPUThrottlingRate", {rate:6});
  await connect(page,state);
  await page.locator('#navigation [data-route="search"]').click();
  await page.locator(".lib-search input").waitFor();
  await page.evaluate(() => {
    const action = {v:1, action:"details", kind:"movie", id:"1:movie:40"};
    const req = {operation:"http://samsung.com/appcontrol/operation/eden_resume",
      data:[{key:"PAYLOAD",value:[JSON.stringify({values:JSON.stringify(action)})]}]};
    window.tizen = {application:{getCurrentApplication:()=>({getRequestedAppControl:()=>({appControl:req})})}};
    dispatchEvent(new Event("appcontrol"));
  });
  await page.locator("#library-root.lib-type-home").waitFor();
  assert.equal(await page.locator("#device-notice").innerText(), "This title is unavailable.");
  assert.equal(state.plays,0);
});

test("packaged Smart Hub, Bixby and accessibility follow the current visible widget", async t => {
  const {page,state} = await setup(t, () => {
    window.deliver = query => {
      window.intent = {operation:"http://tizen.org/appcontrol/operation/search",
        data:[{key:"http://tizen.org/appcontrol/data/text",value:[query]}]};
      window.dispatchEvent(new Event("appcontrol"));
    };
    deliver("cold fixture");
    window.twelve = true; window.contrast = 1; window.listeners = new Map(); window.registrations = 0;
    window.tizen = {application:{getCurrentApplication:()=>({getRequestedAppControl:()=>({appControl:intent})})},
      time:{getTimeFormat:()=>twelve ? "h:m:s ap" : "h:m:s"}};
    window.webapis = {network:{}, tvinfo:{TvInfoMenuKey:{VOICE_GUIDE_KEY:15,ACCESSIBILITY_HIGH_CONTRAST:13,PRIMARY_AUDIO_LANGUAGE_KEY:18},
      getMenuValue:key=>key===13 ? contrast : key===15 ? 1 : "ENG",
      addCaptionChangeListener:(key,cb)=>{listeners.set(key,cb); return key;},removeCaptionChangeListener:key=>listeners.delete(key)},
      voiceinteraction:{listen:()=>registrations++, setCallback:fn=>window.speech=fn,
        buildVoiceInteractionContentContextItem:(x,y,title,aliases,focused)=>({x,y,title,aliases,focused}),
        buildVoiceInteractionContentContextResponse:rows=>JSON.stringify(rows)}};
  });
  state.channels = Array.from({length:120}, (_,i)=>({stream_id:i+1,num:i+1,name:"Station "+(i+1),category_id:1}));
  assert.equal(await page.evaluate(()=>speech.onupdatestate()),"None");
  await connect(page,state);
  const query = page.locator(".lib-search input");
  await page.waitForFunction(()=>document.querySelector(".lib-search input")?.value==="cold fixture");
  assert.equal(await page.evaluate(()=>speech.onupdatestate()),"Search");
  await page.evaluate(()=>deliver("warm fixture")); await page.waitForFunction(()=>document.querySelector(".lib-search input")?.value==="warm fixture");
  await query.fill("something else"); await page.evaluate(()=>deliver("warm fixture"));
  await page.waitForFunction(()=>document.querySelector(".lib-search input")?.value==="warm fixture");
  await page.getByRole("navigation").getByRole("button",{name:"Settings"}).click();
  assert.equal(await page.evaluate(()=>speech.onupdatestate()),"Setting");
  await page.getByRole("tab",{name:"Screen", exact:true}).focus();
  await page.locator("#ambient-choice").click();
  await page.getByRole("dialog",{name:"Ambient screen"}).waitFor();
  assert.equal(await page.evaluate(()=>speech.onupdatestate()),"None");
  await page.evaluate(()=>deliver("search from settings"));
  await page.waitForFunction(()=>document.querySelector(".lib-search input")?.value==="search from settings");
  assert.equal(await page.locator(".set-sheet").count(),0);
  await page.getByRole("navigation").getByRole("button",{name:"Live TV",exact:true}).click();
  const grid = page.locator(".lib-type-live .lib-vgrid"), cards = grid.locator(".lib-card");
  await cards.nth(1).focus();
  await settleFrames(page);
  await page.waitForFunction(() => {
    const grid = document.querySelector(".lib-type-live .lib-vgrid");
    return document.activeElement === grid?.querySelector('[data-lib-key="browse/live:2"]') &&
      !grid.closest(".lib-browse").getAnimations({subtree:true}).some(a => a.pending || a.playState === "running");
  });
  const offered = await page.evaluate(()=>JSON.parse(speech.onrequestcontentcontext()));
  assert.ok(offered.length>=2 && offered.length<120);
  assert.deepEqual(offered.slice(0,2).map(row=>row.title),["Station 1","Station 2"]);
  assert.equal(offered[1].focused,true);
  // The same physical button can acquire a new binding between Bixby's two callbacks.
  await cards.first().evaluate(el=>{el.dataset.libKey="other-binding";});
  assert.equal(await page.evaluate(()=>speech.onselection(1)),false);
  await cards.first().focus();
  await cards.nth(1).focus();
  await cards.nth(1).evaluate(el=>{el.querySelector(".lib-card-title").textContent="Rebound station";});
  await page.waitForFunction(()=>document.querySelector(".lib-visually-hidden[aria-live=polite]").textContent==="Rebound station");
  await page.evaluate(()=>{
    const list = document.createElement("div");
    list.tabIndex=0; list.setAttribute("role","listbox"); list.id="fixture-strip";
    list.innerHTML='<div id="fixture-slot" role="option"><strong>Fixture channel</strong><span>No guide</span></div>';
    document.body.append(list); list.setAttribute("aria-activedescendant","fixture-slot"); list.focus();
    list.querySelector("strong").textContent="Second fixture channel";
  });
  await page.waitForFunction(()=>document.querySelector(".lib-visually-hidden[aria-live=polite]").textContent==="Second fixture channel");
  await page.evaluate(()=>document.getElementById("fixture-strip").remove());
  assert.equal(await page.evaluate(()=>document.documentElement.classList.contains("tv-high-contrast") && TVFormat.hour12()),true);
  await page.evaluate(()=>{
    Object.defineProperty(document,"hidden",{configurable:true,value:true}); document.dispatchEvent(new Event("visibilitychange"));
  });
  assert.deepEqual(await page.evaluate(()=>[speech.onupdatestate(),listeners.size,speech.onplay()]),["None",0,false]);
  await page.evaluate(()=>{
    twelve=false; contrast=0;
    delete document.hidden; document.dispatchEvent(new Event("visibilitychange"));
  });
  assert.deepEqual(await page.evaluate(()=>[TVFormat.hour12(), document.documentElement.classList.contains("tv-high-contrast"),listeners.size,registrations]),
    [false,false,3,1]);
  await cards.first().waitFor();
  await page.evaluate(()=>{contrast=1; listeners.get(13)();});
  assert.equal(await page.evaluate(()=>document.documentElement.classList.contains("tv-high-contrast")),true);
  await page.getByRole("navigation").getByRole("button",{name:"Movies",exact:true}).click();
  await page.locator(".lib-type-movie .lib-vgrid .lib-card").first().waitFor();
  await settleFrames(page);
  const title = await page.evaluate(()=>JSON.parse(speech.onrequestcontentcontext())[0].title);
  assert.ok(await page.evaluate(name=>speech.ontitleselection(name),title));
  await page.locator(".lib-type-detail [data-lib-key=play]").waitFor();
  assert.deepEqual(await page.evaluate(()=>[speech.onplay(),speech.onpause()]),[true,true]);
  await page.waitForFunction(() => {
    const video = document.querySelector("#player-root:not([hidden]) video");
    return video?.readyState >= 1 && video.paused;
  });
  assert.ok(await page.locator("#player-root video").evaluate(video=>video.paused));
  assert.equal(await page.evaluate(()=>speech.onplay()),true);
  await page.waitForFunction(()=>document.querySelector("#player-root video")?.currentTime>0);
  assert.deepEqual(await page.evaluate(()=>[speech.onupdatestate(),speech.onpause(),speech.onpause(),document.querySelector("#player-root video").paused]),
    ["Player",true,true,true]);
  await page.getByRole("button",{name:"Audio & subtitles"}).click();
  assert.deepEqual(await page.evaluate(()=>[speech.onupdatestate(),speech.onplay(),speech.onselection(1)]),["None",false,false]);
  await page.keyboard.press("Escape");
  await page.evaluate(()=>deliver("switch request"));
  const consent = page.getByRole("alertdialog",{name:"Request from Smart Hub"});
  await consent.getByRole("button",{name:"Later"}).click();
  assert.equal(await page.locator("#player-root").isVisible(),true);
  await page.evaluate(()=>deliver("switch request"));
  await consent.getByRole("button",{name:"Open now"}).click();
  await page.waitForFunction(() => document.querySelector(".lib-type-search input")?.value === "switch request");
  assert.equal(await query.inputValue(),"switch request");
  assert.ok(await page.locator("#player-root").isHidden());
});

test("packaged My Channels guide windows device EPG, edits slots, plays archives, and tunes a persisted reminder on return", async t => {
  const {page,state} = await setup(t, () => {
    window.tunes = [];
    window.webapis = {avplay:{
      open(url) { const parts=new URL(url).pathname.split("/"); tunes.push([parts[1],parts.at(-1)]); },
      setListener() {}, setDisplayRect(...rect) {window.videoRect=rect;}, setDisplayMethod() {}, setSilentSubtitle() {},
      prepareAsync(ok) { queueMicrotask(ok); }, play() {}, stop() {}, close() {}, getDuration() {return 3600000;}, getCurrentTime() {return 0;}
    }};
  });
  const now=Math.floor(Date.now()/1000);
  state.channels = Array.from({length:32},(_,i)=>({stream_id:501+i,num:i+1,name:"Station "+(i+1)+" HD",category_id:1,tv_archive:1,tv_archive_duration:2}));
  state.guides = Object.fromEntries(state.channels.map((ch,i) => [ch.stream_id, Array.from({length:28},(_,n)=>{
    // Stagger station two's schedule by five minutes; an Up/Down move keeps the instant.
    const start=now-1200+n*900+(i===1?300:0);
    return {title:"Slot "+n+" on "+(i+1),description:"Summary "+n,start_timestamp:start,stop_timestamp:start+900};
  })]));
  const heading = page.locator(".gg-head h2"), guide = page.locator('[data-lib-key="category/@guide"]');
  const key = k=>page.evaluate(key=>document.activeElement.dispatchEvent(new KeyboardEvent("keydown",{key,bubbles:true,cancelable:true})),k);
  const selected = title => heading.filter({hasText:new RegExp("^"+title+"$")}).waitFor();
  await connect(page,state);
  async function open() {
    await page.locator('#navigation [data-route="live"]').click();
    await page.locator('[data-lib-key="browse/live:501"]').waitFor();
    assert.equal(await page.locator(".lib-category").first().textContent(),"Guide");
    await guide.click();
    await page.locator(".gg-grid:focus").waitFor();
  }
  await open();
  await selected("Slot 1 on 1");
  await page.waitForFunction(()=>document.querySelectorAll(".gg-airing").length===6);
  assert.equal(await page.locator(".gg-row").count(),6);
  assert.equal(await page.locator(".gg-grid").getAttribute("aria-rowcount"),"32");
  assert.ok(await page.locator(".gg-cell").count() < 65);
  assert.ok(state.guideReads.every(id=>Number(id)>=501 && Number(id)<=508));
  assert.equal(await page.locator(".gg-times span").count(),4);
  assert.equal(await page.locator(".gg-synopsis").textContent(),"Summary 1");
  await page.keyboard.press("ArrowRight"); await selected("Slot 2 on 1");
  await page.keyboard.press("ArrowDown"); await selected("Slot 1 on 2");
  await page.keyboard.press("ArrowUp"); await selected("Slot 2 on 1");
  const remote = keyCode => page.evaluate(code=>document.activeElement.dispatchEvent(new KeyboardEvent("keydown",
    {key:"Unidentified",keyCode:code,bubbles:true,cancelable:true})),keyCode);
  const geometry = () => page.locator(".gg-grid").evaluate(grid => {
    const label = grid.querySelector(".gg-channel").getBoundingClientRect();
    const ruler = grid.querySelector(".gg-axis").getBoundingClientRect();
    const cell = grid.querySelector(".gg-selected").getBoundingClientRect();
    const track = grid.querySelector(".gg-track").getBoundingClientRect();
    return {pinned:[label.left,label.right,ruler.top], cellFraction:cell.width/track.width,
      pan:grid.querySelector(".gg-lane").style.transform};
  });
  const initial=await geometry();
  assert.ok(Math.abs(initial.cellFraction - 15/120)<.001);
  await remote(427); await selected("Slot 10 on 1");
  const paged=await geometry();
  assert.deepEqual(paged.pinned,initial.pinned);
  assert.equal(paged.pan,"translateX(-100%)");
  await remote(428); await selected("Slot 2 on 1");
  assert.equal(await page.locator(".gg-head h1").textContent(), "Guide · My Channels");
  await page.keyboard.press("Enter");
  await page.getByRole("button",{name:"Remind me",exact:true}).click();
  // Remind me says so and leaves a bell on the programme (F4).
  await page.locator("#device-notice").getByText(/^Reminder set · .+ {2}Slot 2 on 1$/).waitFor();
  assert.equal(await page.locator(".gg-selected.gg-reminded").count(), 1);
  assert.equal(await page.locator(".gg-reminded").count(), 1);
  await page.keyboard.press("Enter");
  await page.getByRole("button",{name:"Cancel reminder",exact:true}).waitFor();
  await page.keyboard.press("Escape");
  await page.keyboard.press("1"); await page.keyboard.press("2"); await page.keyboard.press("Enter");
  await selected("Slot 2 on 12");
  await key("ColorF2Yellow"); await page.getByRole("button",{name:"Add to My Channels"}).click();
  await key("ColorF2Yellow"); await page.getByRole("button",{name:"Set number"}).click();
  await page.keyboard.press("4"); await page.keyboard.press("2"); await page.keyboard.press("Enter");
  assert.equal(await page.locator(".gg-channel").first().locator("small").textContent(),"42");
  await key("ColorF2Yellow"); await page.getByRole("button",{name:"Remove from My Channels"}).click();
  await page.keyboard.press("1"); await page.keyboard.press("Enter"); await selected("Slot 2 on 1");
  await page.keyboard.press("ArrowLeft"); await page.keyboard.press("ArrowLeft"); await selected("Slot 0 on 1");
  await page.keyboard.press("Enter");
  await page.waitForFunction(()=>window.tunes.some(t=>t[0]==="timeshift"));
  assert.deepEqual(await page.evaluate(()=>tunes.at(-1)),["timeshift","501.ts"]);
  await page.reload();
  await page.locator('#navigation [data-route="live"]').waitFor();
  await page.waitForFunction(()=>!!window.TVGuideGrid);
  await page.clock.setFixedTime((now+601)*1000);
  await page.evaluate(()=>document.dispatchEvent(new Event("visibilitychange")));
  await page.getByRole("status").filter({hasText:"Slot 2 on 1"}).waitFor();
  await page.keyboard.press("Enter");
  await page.waitForFunction(()=>window.tunes.length===1);
  assert.deepEqual(await page.evaluate(()=>tunes[0]),["live","501.ts"]);
  assert.equal(await page.locator(".gg-reminder").count(),0);
  await page.evaluate(()=>document.dispatchEvent(new Event("visibilitychange")));
  assert.equal(await page.locator(".gg-reminder").count(),0);
  // Enter from the directory while AVPlay is already in the larger mini-window.
  await remote(403);
  await page.locator(".lib-has-preview .lib-card:focus").waitFor();
  await remote(458);
  await page.locator(".gg-grid:focus").waitFor();
  await page.waitForFunction(()=>{
    const caption=document.querySelector(".tvp-preview-caption").getBoundingClientRect();
    return videoRect[2]===Math.round(.24*1920) && caption.bottom<=document.querySelector(".gg-axis").getBoundingClientRect().top;
  });
  assert.equal(await page.evaluate(()=>tunes.length),1);
  await page.keyboard.press("Enter"); // Airing cell expands the same live decoder.
  await page.locator("#player-root:not([data-preview])").waitFor();
  assert.equal(await page.evaluate(()=>tunes.length),1);
});

test("Home by time of day counts a title that really played, by kind only, and Settings › Home turns it off and forgets", async t => {
  const {page, state} = await setup(t);
  await connect(page, state);
  await page.getByRole("heading", {name: "Home", exact: true}).waitFor();
  const counts = () => page.evaluate(() => {
    const key = Object.keys(localStorage).find(name => name.endsWith("/dayparts"));
    return key ? localStorage.getItem(key) : null;
  });
  assert.equal(await counts(), null);
  // (The fixture server streams only its .wav film, so the film stands in for any kind.)
  await page.locator('[data-lib-key="home-movie/movie:40"]').click();
  await page.locator('.lib-type-detail [data-lib-key="play"]').click();
  await page.waitForFunction(() => !document.querySelector("#player-root").hidden && !document.querySelector("#player-root").hasAttribute("data-preview") &&
    document.querySelector("#player-root video")?.currentTime > 0);
  await page.waitForFunction(() => Object.keys(localStorage).some(name => name.endsWith("/dayparts")));
  const saved = await counts();
  assert.doesNotMatch(saved, /Harbor|film|"40"|http/);
  const rows = Object.values(JSON.parse(saved).c);
  assert.deepEqual(rows.reduce((sum, row) => sum.map((value, i) => value + row[i]), [0, 0, 0, 0, 0]), [0, 0, 0, 1, 0]);   // one film start
  await page.keyboard.press("Escape");
  await page.locator(".tvp-panel").waitFor({state: "hidden"});
  await page.keyboard.press("Escape");
  await page.locator("#player-root").waitFor({state: "hidden"});
  await page.locator("#navigation").getByRole("button", {name: "Settings"}).click();
  await page.getByRole("tab", {name: "Home screen"}).click();
  const row = page.getByRole("button", {name: "Arrange Home by time of day · On"});
  await row.waitFor();
  assert.match(await row.getAttribute("aria-description"), /Counts stay on this TV/);
  await row.press("Enter");
  await page.getByRole("button", {name: "Arrange Home by time of day · Off"}).waitFor();
  assert.equal(await counts(), null);
  await page.locator("#navigation").getByRole("button", {name: "Home"}).click();
  await page.locator(".lib-stage").waitFor();
  assert.equal(await page.locator(".lib-stage-daypart").count(), 0);
  await page.locator("#navigation").getByRole("button", {name: "Settings"}).click();
  await page.getByRole("tab", {name: "Home screen"}).click();
  await page.getByRole("button", {name: "Arrange Home by time of day · Off"}).press("Enter");
  await page.locator("#navigation").getByRole("button", {name: "Home"}).click();
  await page.locator(".lib-stage-daypart").waitFor();
});

test("F3 holding OK opens a channel's options on its card and in the Guide; a press still tunes; no hint names a colour key", async t => {
  const {page, state} = await setup(t, () => {
    window.opens = [];
    window.webapis = {avplay:{
      open(url) { this.active = true; opens.push(new URL(url).pathname.split("/").pop()); },
      setListener(fn) { this.listener = fn; }, setDisplayRect() {}, setDisplayMethod() {}, setSilentSubtitle() {},
      prepareAsync(ok) { queueMicrotask(ok); }, play() {}, getCurrentTime() { return 2000; }, stop() {}, close() { this.active = false; }
    }};
  });
  state.channels = [{stream_id:30, num:"7", name:"Local news", category_id:1}, {stream_id:31, num:"12", name:"Harbor sports", category_id:1}];
  const now = Math.floor(Date.now() / 1000);
  state.guides = {30: [{title:"City report", start_timestamp:now - 1800, stop_timestamp:now + 1800},
    {title:"The weather", start_timestamp:now + 1800, stop_timestamp:now + 3600}]};
  await connect(page, state);
  await page.getByRole("navigation").getByRole("button", {name:"Live TV", exact:true}).click();
  const card = page.locator('[data-lib-key="browse/live:30"]');
  await card.waitFor();
  await card.focus();
  // Hold: the channel's options (its Details page), and nothing tunes.
  await page.keyboard.down("Enter");
  await page.waitForTimeout(800);
  await page.keyboard.up("Enter");
  await page.locator("#library-root.lib-type-detail").getByRole("heading", {name:"Local news", exact:true}).waitFor();
  assert.equal(await page.evaluate(() => opens.length), 0);
  // Nothing plays yet, so its primary action is Watch live (F17 renames it only while it plays).
  await page.locator('#library-root [data-lib-key="play"]').filter({hasText:/^Watch live$/}).waitFor();
  await page.keyboard.press("Escape");
  await page.locator('[data-lib-key="browse/live:30"]:focus').waitFor();
  // A press tunes it; back in the directory the window's caption teaches the hold, not a Yellow key.
  await page.keyboard.press("Enter");
  await page.waitForFunction(() => opens.length === 1);
  await page.keyboard.press("ArrowRight");
  await page.keyboard.press("Escape");
  await page.locator(".tvp-panel").waitFor({state: "hidden"});
  await page.keyboard.press("Escape");
  await page.locator('#library-root.lib-has-preview [data-lib-key="browse/live:30"]:focus').waitFor();
  const caption = await page.locator("#player-root .tvp-preview-caption").innerText();
  assert.match(caption, /Hold OK · Channel options/);
  assert.doesNotMatch(caption, /Yellow/);
  // V18: under the picture, what's on now with its progress, then next.
  const onNow = page.locator("#player-root .tvp-window-now");
  await onNow.locator(".tvp-window-title").filter({hasText:/^City report$/}).waitFor();
  assert.match(await onNow.locator(".tvp-window-next").textContent(), /^Next .+ {2}The weather$/);
  assert.equal(await onNow.locator(".tvp-window-bar").isVisible(), true);
  // The Guide: its footer names the hold, and holding OK opens the channel options sheet.
  await page.locator('[data-lib-key="category/@guide"]').focus();
  await page.keyboard.press("Enter");
  await page.locator(".gg-grid:focus").waitFor();
  const footer = await page.locator(".gg-keys").textContent();
  assert.match(footer, /Hold OK\s+Channel options/);
  assert.doesNotMatch(footer, /Yellow/);
  await page.keyboard.down("Enter");
  await page.waitForTimeout(800);
  await page.keyboard.up("Enter");
  await page.locator(".gg-sheet").getByRole("button", {name:/My Channels/}).waitFor();
  assert.equal(await page.evaluate(() => opens.length), 1);
  await page.keyboard.press("Escape");
  await page.locator(".gg-grid:focus").waitFor();
  assert.equal(await page.locator(".gg-sheet").count(), 0);
  // A short press still acts on the programme at once: the channel on now, already in the
  // window, goes full screen without a second tune.
  await page.keyboard.press("Enter");
  await page.locator("#player-root:not([data-preview])").waitFor();
  assert.equal(await page.evaluate(() => opens.length), 1);
  assert.equal(await page.locator(".gg-sheet").count(), 0);
});

test("F8 the Guide is a menu page under Live TV, Back goes Home; F4 Hide channel says so and OK takes it back", async t => {
  const {page, state} = await setup(t);
  state.channels = [{stream_id:30, num:"7", name:"Local news", category_id:1}, {stream_id:31, num:"12", name:"Harbor sports", category_id:1}];
  await connect(page, state);
  await page.getByRole("heading", {name:"Home", exact:true}).waitFor();
  const current = () => page.locator('#navigation [aria-current="page"]').getAttribute("data-route");
  // Menu: Home, Search, Live TV, Guide.
  await page.locator('#navigation [data-route="home"]').focus();
  for (let i = 0; i < 3; i++) await page.keyboard.press("ArrowDown");
  assert.equal(await page.evaluate(() => document.activeElement.dataset.route), "guide");
  await page.keyboard.press("Enter");
  await page.locator(".gg-grid:focus").waitFor();
  assert.equal(await current(), "guide");
  assert.equal(await page.locator(".gg-head h1").textContent(), "Guide · My Channels");
  // With nobody's channels yet, the last (here the first) Live TV category fills it. No listings:
  // the channel is the headline, and the cells say so quietly.
  await page.locator(".gg-channel strong").filter({hasText:"Harbor sports"}).waitFor();
  await page.locator(".gg-head h2").filter({hasText:/^Local news$/}).waitFor();
  await page.locator(".gg-meta").first().filter({hasText:/^No programme information$/}).waitFor();
  assert.deepEqual(await page.locator(".gg-row").first().locator(".gg-cell strong").allTextContents(), ["No programme information"]);
  assert.equal(await page.locator(".gg-cell.gg-empty").count(), await page.locator(".gg-cell").count());
  // Back leaves it for Home, like any menu page.
  await page.keyboard.press("Escape");
  await page.locator("#library-root.lib-type-home").waitFor();
  assert.equal(await current(), "home");
  // Hide channel: a toast says so, and OK while it shows brings the channel back.
  await page.getByRole("navigation").getByRole("button", {name:"Live TV", exact:true}).click();
  const card = page.locator('[data-lib-key="browse/live:30"]');
  await card.waitFor();
  await card.focus();
  await page.keyboard.down("Enter");
  await page.waitForTimeout(800);
  await page.keyboard.up("Enter");
  await page.getByRole("button", {name:"Hide channel", exact:true}).click();
  const notice = page.locator("#device-notice");
  await notice.locator(".ui-toast-text").getByText("Local news hidden", {exact:true}).waitFor();
  assert.equal(await notice.locator(".ui-toast-hint").textContent(), "OK to undo");
  await page.locator(".lib-type-live").waitFor();
  await page.waitForFunction(() => !document.querySelector('[data-lib-key="browse/live:30"]'));
  await page.waitForTimeout(750);
  await page.keyboard.press("Enter");
  await notice.getByText("Local news is back in Live TV", {exact:true}).waitFor();
  await card.waitFor();
  // Any other key just dismisses the offer: a later OK acts on the page again.
  await card.focus();
  await page.keyboard.down("Enter");
  await page.waitForTimeout(800);
  await page.keyboard.up("Enter");
  await page.getByRole("button", {name:"Hide channel", exact:true}).click();
  await notice.locator(".ui-toast-text").getByText("Local news hidden", {exact:true}).waitFor();
  assert.equal(await notice.locator(".ui-toast-hint").textContent(), "OK to undo");
  await page.keyboard.press("ArrowDown");
  await page.waitForTimeout(750);
  await page.keyboard.press("Escape");
  assert.equal(await card.count(), 0, "the channel stays hidden");
});

test("holding OK on a film card saves it to My Movies without opening Details; a short press still opens it", async t => {
  const {page, state} = await setup(t);
  await connect(page, state);
  await page.locator("#navigation").getByRole("button", {name: "Movies"}).click();
  const card = page.locator('[data-lib-key="browse/movie:40"]');
  await card.waitFor();
  const notice = page.locator("#device-notice");
  // Saving from Details teaches the shortcut.
  await card.focus();
  await page.keyboard.press("Enter");
  await page.getByRole("button", {name: "Add to Favorites"}).click();
  await notice.getByText("Added to Favorites", {exact: true}).waitFor();
  await notice.getByText("Next time, hold OK on its card", {exact: true}).waitFor();
  await page.keyboard.press("Escape");
  await card.locator(".lib-saved").waitFor();
  // Hold: nothing opens, the mark goes, and the release does nothing more.
  await card.focus();
  await page.keyboard.down("Enter");
  await page.waitForTimeout(800);
  assert.equal(await page.locator(".lib-type-detail").count(), 0);
  await page.keyboard.up("Enter");
  await notice.getByText("Removed from Favorites", {exact: true}).waitFor();
  assert.equal(await card.locator(".lib-saved").count(), 0);
  assert.equal(await page.evaluate(() => document.activeElement.dataset.libKey), "browse/movie:40");
  await page.keyboard.down("Enter");
  await page.waitForTimeout(800);
  await page.keyboard.up("Enter");
  await notice.getByText("Added to Favorites", {exact: true}).waitFor();
  await card.locator(".lib-saved").waitFor();
  // A hold the remote reports with auto-repeat acts while the key is still down.
  await page.keyboard.down("Enter");
  for (let i = 0; i < 7; i++) { await page.waitForTimeout(90); await page.keyboard.down("Enter"); }
  await notice.getByText("Removed from Favorites", {exact: true}).waitFor();
  assert.equal(await card.locator(".lib-saved").count(), 0);
  await page.keyboard.up("Enter");
  assert.equal(await page.locator(".lib-type-detail").count(), 0);
  // A keydown whose keyup never arrives never toggles: it opens Details after 1.5 s.
  await card.dispatchEvent("keydown", {key: "Enter", keyCode: 13, bubbles: true, cancelable: true});
  await page.waitForTimeout(1000);
  assert.equal(await page.locator(".lib-type-detail").count(), 0);
  await page.getByRole("button", {name: "Add to Favorites"}).waitFor();
  assert.equal(await page.evaluate(() => document.querySelectorAll(".lib-saved").length), 0);
  await page.keyboard.press("Escape");
  await card.waitFor();
  // Focus moved by a refresh during the press: the release still opens the card it began on.
  await page.keyboard.down("Enter");
  await card.evaluate(node => node.blur());
  await page.keyboard.up("Enter");
  await page.getByRole("button", {name: "Add to Favorites"}).waitFor();
  await page.keyboard.press("Escape");
  await page.locator('[data-lib-key="category/@saved"]').click();
  await page.getByText("Hold OK on a film to add it to My Movies.").waitFor();
});
