// What a live channel kept in a corner window (or as a background chip) costs while the viewer
// browses. The staged widget runs over the synthetic catalog with the counted AVPlay double at
// 6× CPU. The same remote keys on the Movies grid and Home rails run with no session, with the
// mini window and with background mode, then the Back and return-to-playback transitions.
// Usage: NODE_PATH=<playwright> node deploy/tizen/bench/excursion.cjs [runs] [soak cycles]
const {chromium} = require("playwright");
const {execFileSync} = require("node:child_process");
const fs = require("node:fs"), os = require("node:os"), path = require("node:path");
const {pathToFileURL} = require("node:url");
const {fixtureServer, seed} = require("./startup.cjs");
const {catalogFixture, install} = require("./memory-fixture.cjs");
const {counters} = require("./memory-counters.cjs");

const tizen = path.resolve(process.env.TIZEN_ROOT || path.join(__dirname, ".."));
function stage(mode) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "openiptv-excursion-"));
  execFileSync("python3", [path.join(tizen, "prepare.py"), dir, "--fixture-services"]);
  if (mode === "background") {
    const bundle = path.join(dir, "startup-bundle.js");
    const code = fs.readFileSync(bundle, "utf8");
    if (!code.includes('const EXCURSION_MODE = "mini";')) throw Error("launch.js has no EXCURSION_MODE constant");
    fs.writeFileSync(bundle, code.replace('const EXCURSION_MODE = "mini";', 'const EXCURSION_MODE = "background";'));
  }
  return dir;
}

// Runs in the page. One keydown through the shell, timed to the handler's return (focus
// updated) and to the next animation frame; long tasks are counted over the whole run.
function driver() {
  const p95 = xs => xs.length ? Number(xs.slice().sort((a, b) => a - b)[Math.ceil(.95 * xs.length) - 1].toFixed(1)) : null;
  const codes = {ArrowLeft:37, ArrowUp:38, ArrowRight:39, ArrowDown:40, Back:10009, ChannelUp:427};
  window.benchKeys = async (keys, until) => {
    const focus = [], frame = [], tasks = [];
    const observer = new PerformanceObserver(list => tasks.push(...list.getEntries().map(e => e.duration)));
    observer.observe({type: "longtask"});
    for (const key of keys) {
      await new Promise(requestAnimationFrame);
      const event = new KeyboardEvent("keydown", {key: codes[key] >= 427 ? "Unidentified" : key, keyCode: codes[key], bubbles: true, cancelable: true});
      const start = performance.now();
      document.activeElement.dispatchEvent(event);
      if (until) {
        const deadline = start + 10000;
        while (!until() && performance.now() < deadline) await new Promise(resolve => setTimeout(resolve, 1));
        if (!until()) throw Error("No destination after " + key);
      }
      focus.push(performance.now() - start);
      await new Promise(requestAnimationFrame);
      frame.push(performance.now() - start);
    }
    await new Promise(resolve => setTimeout(resolve, 50));
    observer.disconnect();
    return {keys: keys.length, focusP95: p95(focus), frameP95: p95(frame), longTasks: tasks.length,
      maxTaskMs: Math.round(Math.max(0, ...tasks))};
  };
}

const gridKeys = [...Array(5).fill("ArrowRight"), ...Array(8).fill("ArrowDown"), ...Array(5).fill("ArrowLeft"), ...Array(8).fill("ArrowUp")];
const railKeys = [...Array(6).fill("ArrowRight"), "ArrowDown", ...Array(6).fill("ArrowLeft"), "ArrowUp", ...Array(6).fill("ArrowRight"), "ArrowDown"];

async function clearControls(page) {
  if (await page.locator(".tvp-panel").isVisible()) await page.keyboard.press("Escape");
  if (!await page.evaluate(() => document.querySelector("#player-root:not([hidden]):not([data-preview]) .tvp-panel[hidden]") &&
    soak.plays === 1 && soak.closed === 0)) throw Error("Expected uninterrupted fullscreen playback");
}

async function measure(browser, dir, account, catalog, session) {
  const page = await browser.newPage({viewport: {width: 1920, height: 1080}});
  try {
    page.setDefaultTimeout(30000);
    await page.addInitScript(install, {origin: catalog.origin, account: account.origin});
    await page.addInitScript(driver);
    await seed(page, dir, false);
    const cdp = await page.context().newCDPSession(page);
    await page.goto(pathToFileURL(path.join(dir, "index.html")).href);
    const card = page.locator('[data-lib-key="home-live/live:1"]');
    await card.waitFor();
    await cdp.send("Emulation.setCPUThrottlingRate", {rate: 6});
    const result = {};
    if (session) {
      await card.click();
      await page.waitForFunction(() => soak.plays === 1);
      await page.keyboard.press("ArrowRight");
      await page.waitForTimeout(300);
      await clearControls(page);
      // Back from full screen to the Home card (a page still mounted under the player).
      result.backToOrigin = await page.evaluate(() => benchKeys(["Back"],
        () => document.activeElement?.dataset?.libKey === "home-live/live:1"));
      result.mode = await page.evaluate(() => document.querySelector("#player-root").getAttribute("aria-label"));
    }
    await page.locator('#navigation [data-route="home"]').waitFor();
    await card.focus();
    await page.waitForTimeout(500);
    result.homeRails = await page.evaluate(keys => benchKeys(keys), railKeys);
    await page.locator('#navigation [data-route="movie"]').click();
    await page.locator('[data-lib-key="browse/movie:1"]').focus();
    await page.waitForTimeout(500);
    result.moviesGrid = await page.evaluate(keys => benchKeys(keys), gridKeys);
    if (session) {
      result.returnToPlayback = await page.evaluate(() => benchKeys(["ChannelUp"],
        () => !document.querySelector("#player-root").hasAttribute("data-preview")));
      result.decoder = await page.evaluate(() => ({plays: soak.plays, closed: soak.closed}));
    }
    await cdp.send("Emulation.setCPUThrottlingRate", {rate: 1});
    return result;
  } finally { await page.close(); }
}

// Repeated excursions on one session: Back to the page under the player with the mini window,
// Movies, Settings, CH+ back to full screen. Heap, DOM and listener counts must level off and the decoder must open once.
async function soak(browser, dir, account, catalog, cycles) {
  const page = await browser.newPage({viewport: {width: 1920, height: 1080}});
  try {
    page.setDefaultTimeout(30000);
    await page.addInitScript(install, {origin: catalog.origin, account: account.origin});
    await seed(page, dir, false);
    const cdp = await page.context().newCDPSession(page);
    await page.goto(pathToFileURL(path.join(dir, "index.html")).href);
    await page.locator('[data-lib-key="home-live/live:1"]').click();
    await page.waitForFunction(() => soak.plays === 1);
    const key = code => page.evaluate(code => document.activeElement.dispatchEvent(new KeyboardEvent("keydown",
      {key: "Unidentified", keyCode: code, bubbles: true, cancelable: true})), code);
    const samples = [];
    for (let cycle = 1; cycle <= cycles; cycle++) {
      await page.keyboard.press("ArrowRight");
      await clearControls(page);
      await key(10009);
      await page.locator("#player-root[data-mini]").waitFor();
      await page.locator('#navigation [data-route="movie"]').click();
      await page.locator('[data-lib-key="browse/movie:1"]').waitFor();
      await page.locator('#navigation [data-route="settings"]').click();
      await page.locator("#settings:not([hidden])").waitFor();
      await key(427);
      await page.waitForFunction(() => !document.querySelector("#player-root").hasAttribute("data-preview"));
      if ([1, Math.ceil(cycles / 4), Math.ceil(cycles / 2), cycles].includes(cycle)) {
        const c = await counters(cdp);
        samples.push({cycle, heapMiB: Math.round(c.heapBytes / 10485.76) / 100, nodes: c.nodes, listeners: c.jsEventListeners,
          detachedTrees: c.detached?.trees ?? null, decoder: await page.evaluate(() => ({plays: soak.plays, closed: soak.closed}))});
      }
    }
    return samples;
  } finally { await page.close(); }
}

(async () => {
  const runs = Number(process.argv[2] || 3), cycles = Number(process.argv[3] || 0);
  const dirs = {mini: stage("mini"), background: stage("background")};
  const account = await fixtureServer(), catalog = await catalogFixture(false);
  const browser = await chromium.launch();
  try {
    const rows = [];
    for (let run = 1; run <= runs; run++) {
      for (const [label, dir, session] of [["none", dirs.mini, false], ["mini", dirs.mini, true], ["background", dirs.background, true]]) {
        rows.push({run, label, ...await measure(browser, dir, account, catalog, session)});
      }
    }
    console.log(JSON.stringify({cpuThrottle: 6, chromium: browser.version()}));
    for (const row of rows) console.log(JSON.stringify(row));
    if (cycles) for (const sample of await soak(browser, dirs.mini, account, catalog, cycles)) console.log(JSON.stringify({soak: sample}));
  } finally {
    await browser.close();
    await catalog.close();
    await account.close();
    for (const dir of Object.values(dirs)) fs.rmSync(dir, {recursive: true, force: true});
  }
})().catch(error => { console.error(error); process.exitCode = 1; });
