const {after, before, test} = require("node:test");
const assert = require("node:assert/strict");
const {execFileSync} = require("node:child_process");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const {pathToFileURL} = require("node:url");
const {chromium} = require("playwright");
const {fixtureServer, seed} = require("../bench/startup.cjs");
const {catalogFixture, install} = require("../bench/memory-fixture.cjs");

const stage = fs.mkdtempSync(path.join(os.tmpdir(), "openiptv-nav-history-"));
let browser, account, catalog;
before(async () => {
  execFileSync("python3", [path.join(__dirname, "../prepare.py"), stage, "--fixture-services"]);
  account = await fixtureServer();
  catalog = await catalogFixture(false);
  browser = await chromium.launch();
});
after(async () => {
  await browser?.close();
  await catalog?.close();
  await account?.close();
  fs.rmSync(stage, {recursive: true, force: true});
});

const control = (page, key) => page.locator('[data-lib-key="' + key + '"]');
const route = (page, name) => page.locator('#navigation [data-route="' + name + '"]');
const focusedKey = page => page.evaluate(() => document.activeElement.dataset.libKey);
async function widget(t, signed = false) {
  const page = await browser.newPage({viewport: {width: 1920, height: 1080}});
  t.after(() => page.close());
  page.setDefaultTimeout(15000);
  await page.addInitScript(install, {origin: catalog.origin, account: account.origin});
  await seed(page, stage, signed);
  await page.goto(pathToFileURL(path.join(stage, "index.html")).href);
  if (signed) await page.locator(".account-viewers [aria-pressed=true]").click();
  await control(page, "home-live/live:1").waitFor();
  return page;
}

function back(page, repeat = false) {
  return page.evaluate(repeat => document.activeElement.dispatchEvent(new KeyboardEvent("keydown", {
    key: "Unidentified", keyCode: 10009, repeat, bubbles: true, cancelable: true
  })), repeat);
}

for (const [section, kpi] of [["settings", "J4/C1"], ["movie", "J5/C2"]]) {
  test(kpi + " keeps the live decoder while visiting " + section, async t => {
      const page = await widget(t);
      await control(page, "home-live/live:1").click();
      await page.waitForFunction(() => soak.plays === 1);
      await page.keyboard.press("ArrowRight"); // expose controls, verify Back hides them before leaving
      await back(page);
      await page.locator(".tvp-panel").waitFor({state: "hidden"});
      await back(page);
      await page.locator("#player-root[data-preview]").waitFor();
      await route(page, section).click();
      await page.locator(section === "settings" ? "#settings" : ".lib-type-movie").waitFor();
      assert.equal(await page.evaluate(() => soak.closed), 0);
    });
}

async function nativePicture(page) {
  const picture = await page.evaluate(() => {
    const style = key => getComputedStyle(document.querySelector(key));
    const object = document.querySelector("object.tvp-video");
    return {
      backgrounds: ["html", "body", "#player-root", ".tvp-surface", ".tvp-video"].map(key => style(key).backgroundColor),
      shell: style("#shell").visibility, video: style(".tvp-video").visibility,
      fallback: object.childElementCount, width: object.getBoundingClientRect().width
    };
  });
  assert.ok(picture.backgrounds.every(color => color === "rgba(0, 0, 0, 0)"), "an opaque layer covers the native video plane");
  assert.equal(picture.shell, "hidden");
  assert.equal(picture.video, "visible");
  assert.equal(picture.fallback, 0);
  assert.equal(picture.width, 1920);
}

test("AVPlay has a clear picture from first tune through minimizing and expanding", async t => {
  const page = await widget(t);
  await control(page, "home-live/live:1").click();
  await page.waitForFunction(() => soak.plays === 1);
  await nativePicture(page);
  await back(page);
  if (!await page.locator("#player-root[data-preview]").count()) await back(page);
  await page.locator(".tvp-expand").waitFor();
  assert.ok(await page.locator("#shell").isVisible());
  await page.locator(".tvp-expand").click();
  await nativePicture(page);
  assert.deepEqual(await page.evaluate(() => [soak.plays, soak.closed]), [1, 0]);
  await page.evaluate(() => document.dispatchEvent(new KeyboardEvent("keydown", {key: "MediaStop", keyCode: 413, bubbles: true})));
  await page.locator("#player-root").waitFor({state: "hidden"});
  assert.ok(await page.locator("#shell").isVisible());
});

test("J6/B1 returns to the Guide cursor after tuning from the guide", async t => {
    const page = await widget(t);
    await control(page, "home-live/live:1").click();
    await page.waitForFunction(() => soak.plays === 1);
    await page.keyboard.press("ArrowRight");
    await page.locator("#player-root").getByRole("button", {name: "Guide", exact: true}).click();
    await page.locator(".gg-grid:focus").waitFor();
    await page.keyboard.press("ArrowDown");
    const channel = await page.locator(".gg-row:has(.gg-selected) .gg-channel").first().textContent();
    await page.keyboard.press("Enter");
    await page.waitForFunction(() => soak.plays === 2);
    await nativePicture(page);
    await page.keyboard.press("ArrowRight");
    await back(page);
    // The first Back hides the controls. Confirm the second returns focus,
    // not just that the previously mounted grid is still in the DOM.
    await page.locator(".tvp-panel").waitFor({state:"hidden"});
    await back(page);
    await page.locator(".gg-grid:focus").waitFor();
    assert.ok(await page.locator("#player-root[data-preview]").isVisible());
    assert.equal(await page.locator(".gg-row:has(.gg-selected) .gg-channel").textContent(), channel);
  });

test("J8/B1 restores a movie selected on the second catalog page", async t => {
    const page = await widget(t, true);
    await route(page, "movie").click();
    await control(page, "category/@genre:drama").click();
    await control(page, "browse/movie:1").focus();
    // Reach the second page through the virtual grid's own directional handler.
    const firstPageHeight = await page.locator(".lib-vgrid").evaluate(grid => grid.offsetHeight);
    for (let row = 0; row < 9; row++) await page.keyboard.press("ArrowDown");
    await page.waitForFunction(height => document.querySelector(".lib-vgrid").offsetHeight > height, firstPageHeight);
    await page.keyboard.press("ArrowDown");
    assert.equal(await focusedKey(page), "browse/movie:61");
    await page.keyboard.press("Enter");
    await control(page, "play").waitFor();
    await back(page);
    await page.locator(".lib-type-movie .lib-card:focus").waitFor();
    assert.equal(await focusedKey(page), "browse/movie:61");
    assert.ok(await control(page, "browse/movie:61").evaluate(node => {
      const card = node.getBoundingClientRect(), pane = node.closest(".lib-browse-main").getBoundingClientRect();
      return card.top < pane.bottom && card.bottom > pane.top;
    }));
  });

test("J12/B1 restores a signed-in genre and its server sort on cold launch", async t => {
    const page = await widget(t, true);
    await route(page, "movie").click();
    await control(page, "category/@genre:drama").click();
    await control(page, "sort").click();
    await control(page, "choice/rating").click();
    await page.getByRole("button", {name: "Sort · Highest rated"}).waitFor();
    await control(page, "browse/movie:1").focus();
    const height = await page.locator(".lib-vgrid").evaluate(grid => grid.offsetHeight);
    for (let row = 0; row < 9; row++) await page.keyboard.press("ArrowDown");
    await page.waitForFunction(h => document.querySelector(".lib-vgrid").offsetHeight > h, height);
    await page.keyboard.press("ArrowDown");
    assert.equal(await focusedKey(page), "browse/movie:61");
    await page.reload();
    await page.locator(".account-viewers [aria-pressed=true]").click();
    await page.locator(".lib-type-movie .lib-card").first().waitFor();
    const category = page.locator(".lib-category[aria-pressed=true]");
    assert.deepEqual(await Promise.all([category.getAttribute("data-lib-key"), control(page, "sort").allTextContents()]),
      ["category/@genre:drama", ["Sort · Highest rated"]]);
    assert.equal(await focusedKey(page), "browse/movie:61");
  });

test("B3 one held Samsung Return only pops one history frame", async t => {
    const page = await widget(t);
    await route(page, "movie").click();
    await control(page, "browse/movie:1").click();
    await control(page, "play").waitFor();
    await back(page);
    await page.locator(".lib-type-movie .lib-card:focus").waitFor();
    const focus = await focusedKey(page);
    await back(page, true);
    assert.equal(await focusedKey(page), focus);
  });

test("J11/B2 a late Guide mount respects focus already moved into the sidebar", async t => {
    const page = await widget(t);
    await route(page, "live").click();
    await control(page, "browse/live:1").waitFor();
    // Gate only module readiness. Mount, the key dispatcher and focus all run normally.
    await page.evaluate(() => {
      const load = TVStartup.guideGrid;
      const gate = new Promise(resolve => { window.releaseGuide = resolve; });
      TVStartup.guideGrid = async () => { await gate; return load(); };
    });
    await control(page, "category/@guide").click();
    await page.keyboard.press("ArrowLeft");
    const menu = page.locator("#navigation button:focus");
    await menu.waitFor();
    const destination = await menu.getAttribute("data-route");
    await page.evaluate(() => releaseGuide());
    await page.locator(".gg-grid").waitFor();
    assert.equal(await page.evaluate(() => document.activeElement.dataset.route), destination);
    await page.keyboard.press("ArrowRight");
    await page.locator(".gg-grid:focus").waitFor();
    // The channel name is reachable through earlier programmes on the same row.
    const name = page.locator(".gg-channel.gg-selected");
    for (let i = 0; i < 10 && !await name.count(); i++) await page.keyboard.press("ArrowLeft");
    await name.waitFor();
    await page.keyboard.press("Enter");
    await page.locator(".gg-sheet button:focus").waitFor();
    await back(page);
    await back(page, true);
    await page.locator(".gg-grid:focus").waitFor();
    await page.keyboard.press("ArrowLeft");
    assert.equal(await page.evaluate(() => document.activeElement.dataset.route), destination);
  });

test("J11/B2 a section shortcut cannot leave the Settings choice over Search", async t => {
    const page = await widget(t);
    await route(page, "settings").click();
    await page.locator('.set-entry[data-section="screen"]').click();
    await page.locator("#ambient-choice").click();
    await page.locator(".set-sheet button:focus").waitFor();
    await page.evaluate(() => document.activeElement.dispatchEvent(new KeyboardEvent("keydown", {
      key: "ColorF1Green", keyCode: 404, bubbles: true, cancelable: true
    })));
    const sheet = await page.locator(".set-sheet").isVisible();
    const search = await page.locator(".lib-type-search").isVisible();
    // Consuming the shortcut inside the sheet or completing a clean switch are both valid.
    assert.ok(!(sheet && search), "Search and the old Settings modal are simultaneously visible");
  });

test("J8/B2 selecting a provider sort restores focus to the Sort button", async t => {
    const page = await widget(t);
    await route(page, "movie").click();
    await control(page, "browse/movie:1").waitFor();
    await control(page, "sort").click();
    await control(page, "choice/title").click();
    await page.getByRole("button", {name: "Sort · A–Z"}).waitFor();
    await page.locator(".lib-vgrid .lib-card").first().waitFor();
    assert.equal(await focusedKey(page), "sort");
  });

test("J9/B2 choosing a recent query enters the first playable result", async t => {
    const page = await widget(t, true);
    await page.route(catalog.origin + "/v1/me/search/suggestions?limit=8", route =>
      route.fulfill({json: {recent_searches: [{query: "catalog"}]}, headers: {"access-control-allow-origin": "*"}}));
    await route(page, "search").click();
    await control(page, "recent/0").focus();
    await page.keyboard.press("Enter");
    await page.locator(".lib-results .lib-card:focus").waitFor();
    assert.equal(await page.evaluate(() => TVFocus.focusable(document.activeElement)), true);
  });

test("J12/B3 Down from the final Home rail reaches the advertised Resume action", async t => {
    const page = await widget(t);
    await control(page, "home-live/live:1").click();
    await page.waitForFunction(() => soak.plays === 1);
    await page.reload();
    await page.locator("#resume-live").waitFor();
    await control(page, "home-series/series:1").waitFor();
    const lastRail = page.locator(".lib-rails-column [data-nav-row]:visible").last();
    await lastRail.locator(".lib-card").first().focus();
    await page.keyboard.press("ArrowDown");
    assert.equal(await page.evaluate(() => document.activeElement.id), "resume-live");
  });

test("J8/B1 Back from an alternate movie copy restores the Versions action on Details", async t => {
    const page = await widget(t, true);
    await page.route("**/v1/media/*/versions?*", route => route.fulfill({
      json: {items: [{id: "1:movie:800", remote_id: "800", provider_id: 1, type: "MOVIE",
        active: true, name: "Alternate copy", video_metadata: {width: 1920, height: 1080}}]},
      headers: {"access-control-allow-origin": "*"}
    }));
    await route(page, "movie").click();
    await control(page, "category/@genre:drama").click();
    await control(page, "browse/movie:1").click();
    await control(page, "versions").click();
    await page.evaluate(() => document.activeElement.dispatchEvent(new KeyboardEvent("keydown", {
      key: "MediaPlayPause", keyCode: 10252, bubbles: true, cancelable: true
    })));
    assert.equal(await page.evaluate(() => soak.plays), 0);
    assert.ok(await control(page, "version/movie:800").isVisible());
    await control(page, "version/movie:800").click();
    await page.waitForFunction(() => soak.plays === 1);
    await back(page);
    await page.locator(".tvp-panel").waitFor({state: "hidden"});
    await back(page);
    await control(page, "versions").waitFor();
    assert.equal(await focusedKey(page), "versions");
  });

test("J7/B1 leaving Continue cancels episode playback still waiting for its series queue", async t => {
    const page = await widget(t);
    // Isolate the library-to-player callback so the assertion observes a late play request
    // independently of player loading and decoder timing.
    const plays = await page.evaluate(async () => {
      const root = document.body.appendChild(document.createElement("main"));
      const store = TVState.library(localStorage, "episode-regression", () => {});
      const episode = {kind: "episode", id: "ep5", seriesId: "show", title: "Five", seriesTitle: "Fixture show"};
      store.setProgress(episode, {position: 100, duration: 3600});
      let finishRead;
      const pending = new Promise(resolve => { finishRead = resolve; });
      const requested = [];
      const library = TVLibrary.create({root, store, provider: {series: () => pending},
        play: item => requested.push(item.id)});
      try {
        library.open("continue");
        const card = root.querySelector(".lib-card");
        card.focus();
        card.click();
        library.open("search");
        finishRead({seasons: [{episodes: [episode]}]});
        await new Promise(resolve => setTimeout(resolve, 0)); // drain the resolved queue read
        return requested;
      } finally {
        library.destroy();
        root.remove();
      }
    });
    assert.deepEqual(plays, []);
  });

test("J13/B1 Back from a fixture's linked live channel returns to that fixture", async t => {
    const page = await widget(t, true);
    const fixture = {profileStore: {}};
    require("./fixtures/home-rows.cjs")(fixture);
    const endpoints = ["/v1/sports/events", "/v1/football/fixtures", "/v1/media/1:live:7", "/v1/media/1:live:9"];
    await page.route(url => url.origin === catalog.origin && endpoints.includes(decodeURIComponent(url.pathname)),
      route => route.fulfill({json: fixture.directoryReply(route.request().url(), {}),
        headers: {"access-control-allow-origin": "*"}}));
    await route(page, "sports").click();
    await control(page, "sports-refresh").click(); // Home may have warmed the empty schedule.
    await control(page, "sports-fixture/match-1").click();
    const watch = page.getByRole("button", {name: "Watch on Sports 9"});
    await watch.waitFor();
    assert.equal(await page.getByRole("button", {name: "Watch on Sports 7"}).count(), 0, "locked link");
    assert.equal(await watch.evaluate(button => button === document.activeElement), true);
    await page.keyboard.press("Enter");
    await page.waitForFunction(() => soak.plays === 1);
    await page.keyboard.press("ArrowRight");
    await back(page);
    await page.locator(".tvp-panel").waitFor({state: "hidden"});
    await back(page);
    assert.ok(await watch.isVisible(), "expected the fixture channel action after Back");
    assert.equal(await watch.evaluate(button => button === document.activeElement), true);
  });

async function seekableMovie(page) {
  await page.evaluate(() => {
    const av = webapis.avplay;
    av.setListener = listener => { av.listener = listener; };
    av.getDuration = () => 7380128;
    av.pause = () => {};
    av.seeks = [];
    av.seekTo = (ms, ok) => { av.seeks.push({ms, ok}); };
  });
  await route(page, "movie").click();
  await control(page, "browse/movie:2").click();
  await control(page, "play").click();
  await page.waitForFunction(() => soak.plays === 1);
}

test("the TV seek preview stays on screen at both ends without moving the timeline or buttons", async t => {
  const page = await widget(t);
  await seekableMovie(page);
  const posters = page.locator("#shell .lib-related .lib-art img.is-loaded");
  await posters.first().waitFor({state:"attached"});
  assert.equal(await posters.evaluateAll(nodes => nodes.every(img => getComputedStyle(img).visibility === "hidden")), true,
    "loaded artwork cannot cover the native picture through a transparent player");
  await page.evaluate(() => webapis.avplay.listener.oncurrentplaytime(3665000));
  await page.keyboard.press("ArrowDown");
  const pause = page.getByRole("button", {name:"Pause", exact:true});
  assert.equal(await pause.locator("svg[aria-hidden=true]").count(), 1);
  for (const width of [1920, 1280]) {
    await page.setViewportSize({width, height:width * 9 / 16});
    const result = await page.evaluate(() => {
      const box = selector => {
        const {x, y, width, right, bottom} = document.querySelector(selector).getBoundingClientRect();
        return {x, y, width, right, bottom};
      };
      const layout = () => [box(".tvp-bar"), box(".tvp-buttons")]; // The rail thickens inside the same bar.
      const press = keyCode => document.activeElement.dispatchEvent(new KeyboardEvent("keydown", {keyCode, bubbles:true, cancelable:true}));
      const normal = layout();
      press(38);
      const focused = layout();
      press(48); // 0 on the remote
      const start = box(".tvp-scrub-text");
      press(10009);
      const av = webapis.avplay;
      av.listener.oncurrentplaytime(7376000);
      press(39);
      const end = box(".tvp-scrub-text"), preview = layout();
      const target = document.querySelector(".tvp-destination").textContent;
      press(10009);
      const restored = document.activeElement.getAttribute("aria-valuetext");
      press(40);
      return {normal, focused, preview, start, end, target, restored, seeks:av.seeks.length};
    });
    assert.deepEqual(result.focused, result.normal);
    assert.deepEqual(result.preview, result.normal);
    const [rail] = result.normal;
    assert.ok(result.start.width > 0 && Math.abs(result.start.x - rail.x) < 1);
    assert.ok(result.end.width > 0 && Math.abs(result.end.right - rail.right) < 1);
    assert.ok(result.start.bottom < rail.y && result.end.bottom < rail.y);
    assert.equal(result.target, "2:02:59");
    assert.equal(result.restored, "2:02:56 of 2:03:00");
    assert.equal(result.seeks, 0);
  }
  for (const key of ["ArrowUp", "ArrowLeft", "Enter"]) await page.keyboard.press(key);
  assert.equal(await page.locator(".tvp-seeking").isVisible(), true);
  assert.deepEqual(await page.evaluate(() => webapis.avplay.seeks.map(s => s.ms)), [7366000]);
  await page.evaluate(() => webapis.avplay.seeks[0].ok());
  assert.equal(await page.locator(".tvp-seeking").isVisible(), false);
  await page.keyboard.press("ArrowDown");
  await page.keyboard.press("Enter");
  assert.equal(await page.locator(".tvp-heading .tvp-held").isVisible(), true);
  assert.equal(await page.locator(".tvp-buttons button:focus").textContent(), "Play");
  await page.keyboard.press("ArrowRight");
  await page.keyboard.press("Enter");
  assert.equal(await page.locator("#player-root .tvp-menu").isVisible(), true);
  assert.equal(await page.locator(".tvp-panel").isVisible(), false);
  await back(page);
  assert.equal(await page.locator(".tvp-buttons button:focus").textContent(), "Play");
  await back(page);
  await back(page);
  await page.locator("#player-root").waitFor({state:"hidden"});
  await page.locator("#shell .lib-related .lib-art img.is-loaded:visible").first().waitFor();
});

test("the packaged TV retains a pending seek in the local player log, navigates it and clears it when disabled", async t => {
  const page = await widget(t);
  await seekableMovie(page);
  await page.evaluate(() => soak.pressure("WARNING"));
  await page.evaluate(() => webapis.avplay.listener.oncurrentplaytime(130000));
  for (const key of ["ArrowRight", "ArrowRight", "Enter"]) await page.keyboard.press(key);
  assert.match(await page.evaluate(() => TVPlayerLog.entries()[0]), /Seek call returned/);
  await page.reload();
  await route(page, "settings").click();
  await page.locator('.set-entry[data-section="playback"]').click();
  const focused = () => page.evaluate(() => document.activeElement.id);
  assert.equal(await focused(), "player-diagnostics");
  await page.keyboard.press("ArrowDown");
  assert.equal(await focused(), "player-logging");
  await page.keyboard.press("ArrowDown");
  await page.keyboard.press("Enter");
  const panel = page.getByRole("dialog", {name:"Player log"});
  await panel.waitFor();
  const lines = await panel.locator(".lib-sheet-row").allTextContents();
  assert.ok(lines.some(line => line.endsWith("Low memory")));
  assert.ok(lines.some(line => line.endsWith("Seek requested")));
  assert.ok(!lines.some(line => /Seek succeeded|fixture|https?:/i.test(line)));
  await page.keyboard.press("ArrowDown");
  assert.equal(await panel.locator(":focus").textContent(), lines[1]);
  await back(page);
  assert.equal(await focused(), "player-log");
  await page.keyboard.press("ArrowUp");
  await page.keyboard.press("Enter");
  assert.ok(await page.locator("#player-log").isHidden());
  await page.reload();
  await page.waitForFunction(() => window.TVPlayerLog);
  assert.deepEqual(await page.evaluate(() => [TVPlayerLog.enabled(), TVPlayerLog.entries()]), [false, []]);
});

test("Settings discards a late subtitle picker and retains focus when About storage arrives", async t => {
  const page = await widget(t);
  await page.evaluate(() => {
    navigator.storage.estimate = () => new Promise(resolve => { window.finishEstimate = resolve; });
  });
  await route(page, "settings").click();
  assert.equal(await page.evaluate(() => typeof window.finishEstimate), "undefined", "Account has no reason to scan storage");
  assert.equal(await page.locator("#source-list button, #about-rows .set-row").count(), 0);
  await page.locator('.set-entry[data-section="subtitles"]').click();
  await page.evaluate(() => {
    const load = TVStartup.subtitles;
    TVStartup.subtitles = () => new Promise(resolve => { window.finishPrefs = () => resolve(load()); });
  });
  await page.locator("#subtitle-size").click();
  await page.locator('.set-entry[data-section="about"]').click();
  const fact = page.locator("#about-rows .set-row").first();
  await fact.focus();
  await page.evaluate(() => { finishPrefs(); finishEstimate({usage: 2048}); });
  await page.locator("#about-rows").getByText(/2 KB of catalog/).waitFor();
  assert.equal(await page.locator(".set-sheet").count(), 0);
  assert.ok(await fact.evaluate(node => node === document.activeElement));
  await route(page, "home").click();
  await page.evaluate(() => { delete window.finishEstimate; });
  await route(page, "settings").click();
  await page.locator('.set-entry[data-section="account"]:focus').waitFor();
  assert.equal(await page.evaluate(() => typeof window.finishEstimate), "undefined", "reopening bypasses the previous tab");
});

test("Back in the sidebar pops Details and Settings returns to its browse frame", async t => {
  const page = await widget(t);
  await route(page, "movie").click();
  const card = control(page, "browse/movie:2");
  await card.click();
  await control(page, "play").waitFor();
  await route(page, "movie").focus();
  await back(page);
  await page.locator(".lib-type-movie .lib-card:focus").waitFor();
  assert.equal(await focusedKey(page), "browse/movie:2");
  await route(page, "settings").click();
  await route(page, "settings").focus();
  await back(page);
  await page.locator(".lib-type-movie .lib-card:focus").waitFor();
  assert.equal(await focusedKey(page), "browse/movie:2");
});

test("Account Back leaves an unbound viewer overview; setup Back returns to the welcome page, then reaches Exit", async t => {
  const page = await widget(t, true);
  await page.reload();
  await page.locator(".account-viewers [aria-pressed=true]").waitFor();
  await back(page);
  await page.locator(".account-viewers").waitFor({state: "hidden"});
  // Clear only the fixture device's providers and session, then enter first-run setup.
  await page.evaluate(() => { localStorage.clear(); });
  await page.reload();
  // An empty TV opens on the two ways in; the provider form's Back returns there.
  await page.locator("#welcome-phone:focus").waitFor();
  await page.locator("#welcome-provider").click();
  await page.locator("#xtream-type").waitFor();
  await page.locator("#xtream-type").focus();
  await back(page);
  await page.locator("#welcome-phone:focus").waitFor();
  await page.evaluate(() => { window.tizen = {...window.tizen, application: {}}; });
  await back(page);
  await page.locator("#exit-stay:focus").waitFor();
});

test("J10 Back and a sidebar round trip restore the Home title after crossing its shelf", async t => {
  const page = await widget(t);
  const card = control(page, "home-movie/movie:7");
  await card.click();
  await control(page, "play").waitFor();
  await back(page);
  await page.waitForFunction(() => document.activeElement.dataset.libKey === "home-movie/movie:7");
  for (let i = 0; i < 7; i++) await page.keyboard.press("ArrowLeft");
  assert.equal(await page.evaluate(() => document.activeElement.dataset.route), "home");
  await page.keyboard.press("ArrowRight");
  assert.equal(await focusedKey(page), "home-movie/movie:7");
  for (let i = 0; i < 7; i++) await page.keyboard.press("ArrowLeft");
  await page.reload();
  await page.locator('[data-lib-key="home-movie/movie:7"]:focus').waitFor();
});

test("J12 leaving Home's automatic first tile for the sidebar checkpoints the section entry", async t => {
  const page = await widget(t);
  await page.locator(".lib-rails-column .lib-card:focus").waitFor();
  await page.keyboard.press("ArrowLeft");
  await page.locator("#navigation button:focus").waitFor();
  await page.evaluate(() => window.dispatchEvent(new Event("pagehide")));
  const frame = await page.evaluate(() => JSON.parse(localStorage.getItem("openiptv.tv.resume.v2"))[0].frame);
  assert.deepEqual(frame, {type: "home"});
});

test("a rail hold coalesces a burst in one frame and drops a released repeat", async t => {
  const page = await widget(t);
  await route(page, "home").focus();
  const result = await page.evaluate(async () => {
    const key = (type, repeat = false) => document.activeElement.dispatchEvent(new KeyboardEvent(type, {
      key:"ArrowDown", keyCode:40, repeat, bubbles:true, cancelable:true
    }));
    const frame = () => new Promise(requestAnimationFrame);
    key("keydown");
    for (let i = 0; i < 8; i++) key("keydown",true);
    const immediate = document.activeElement.dataset.route;
    await frame();
    const next = document.activeElement.dataset.route;
    const fast = document.documentElement.classList.contains("tv-fast");
    key("keydown",true);
    key("keyup");
    await frame();
    return [immediate,next,fast,document.activeElement.dataset.route,document.documentElement.classList.contains("tv-fast")];
  });
  assert.deepEqual(result,["search","live",true,"live",false]);
});
