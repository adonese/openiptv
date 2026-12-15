const {pathToFileURL} = require("node:url");
const path = require("node:path");
const {seed} = require("./startup.cjs");
const {epoch, names, heights, fixture, installDecoder} = require("./navigation-fixture.cjs");
const {installProbe} = require("./navigation-probe.cjs");

async function session(browser, stage, rate, signed, extendedLineup) {
  const context = await browser.newContext({viewport:{width:1920,height:1080}, timezoneId:"UTC", locale:"en-US", serviceWorkers:"block"});
  const page = await context.newPage();
  page.setDefaultTimeout(5000);
  const errors = [];
  page.on("pageerror", e => errors.push(e.message));
  const answer = fixture(extendedLineup);
  await context.route(/^https?:/, async route => {
    try { await answer(route); } catch (e) { if (!page.isClosed()) { errors.push(e.message); await route.abort().catch(() => {}); } }
  });
  const cdp = await context.newCDPSession(page);
  await cdp.send("Emulation.setCPUThrottlingRate",{rate});
  // Pin civil time only. Keep native performance.now, timers, rAF and observers.
  await page.addInitScript(epoch => {
    const NativeDate = Date, origin = performance.now();
    const now = () => Math.floor(epoch + performance.now()-origin);
    window.Date = new Proxy(NativeDate, {
      get(target, key) { return key === "now" ? now : Reflect.get(target,key); },
      construct(target,args) { return Reflect.construct(target,args.length ? args : [now()]); },
      apply() { return new NativeDate(now()).toString(); }
    });
  },epoch);
  await seed(page, stage, signed);
  await page.addInitScript(installDecoder, heights);
  await page.addInitScript(installProbe);
  const app = pathToFileURL(path.join(stage,"index.html")).href;
  await page.goto(app);
  await page.locator('[data-lib-key^="home-movie/movie:"]').first().waitFor();
  const steps = [], returns = [], notes = [], lists = [], parts = {}, events = [];
  let recording = false, decoderStart = 0;
  const state = () => page.evaluate(() => navProbe.state());
  const checkpoint = () => page.evaluate(async () => {
    let last = "", since = performance.now();
    const end = since + 1800;
    for (;;) {
      await new Promise(requestAnimationFrame);
      const snapshot = navProbe.checkpoint(), key = JSON.stringify(snapshot);
      if (key !== last) { last = key; since = performance.now(); }
      if (performance.now()-since >= 120 || performance.now() >= end) return snapshot;
    }
  });
  const visible = selector => page.evaluate(sel => navProbe.visible(sel), selector);
  async function key(key, options = {}) {
    const expectedTitle = ["CH+","CH-"].includes(key) ? names[Number(options.tune)-1] : null;
    const step = await page.evaluate(args => navProbe.press(args), {key, expectedTitle, ...options});
    if (process.env.NAV_TRACE) console.error(key, step.from, "→", step.to, step.view, step.hold?.advanced ? "(extra Back step)" : step.deadEnd ? "(no change)" : "");
    if (recording) steps.push(step);
    return step;
  }
  async function begin(fromNewDocument = false) {
    recording = true;
    decoderStart = fromNewDocument ? 0 : await page.evaluate(() => navDecoder.events.length);
  }
  async function collect() {
    if (recording) events.push(...await page.evaluate(n => navDecoder.events.slice(n),decoderStart));
    recording = false;
  }
  async function checkReturn(label, before) {
    const after = await checkpoint();
    const differences = Object.keys(before).filter(k => JSON.stringify(before[k]) !== JSON.stringify(after[k]));
    returns.push({label, before, after, differences, pass:!differences.length});
  }
  async function clickSetup(selector) {
    if (recording) throw Error("Setup shortcut inside a measured leg");
    const el = page.locator(selector).first();
    await el.waitFor(); await el.evaluate(n => { n.focus(); n.click(); });
  }
  async function setupRoute(route) {
    await clickSetup('#navigation [data-route="' + route + '"]');
    if (["live","movie","series"].includes(route)) {
      const view = page.locator(".lib-type-" + route);
      // Device Movies/Series land on their first title (F9); Live and Discover on the column.
      await view.locator(".lib-category:focus, .lib-card:focus").first().waitFor();
      await view.locator(".lib-card").first().waitFor();
    } else {
      const firstControl = {settings:".set-entry:focus",search:".lib-key:focus",sports:".sports-row:focus",home:".lib-type-home .lib-card:focus"};
      await page.locator(firstControl[route]).first().waitFor();
    }
  }
  async function setupLive() {
    await setupRoute("live");
    const first = '[data-lib-key="browse/live:1"]';
    if (signed) await clickSetup('[data-lib-key="category/directory/genre/news"]');
    await clickSetup(first);
    if (await visible("#player-root[data-preview]")) await clickSetup(".tvp-expand");
    await page.waitForFunction(() => navDecoder.events.some(e => e.type === "frame") && navProbe.state().view === "player");
    if (await visible(".tvp-panel")) await key("Back");
    const start = await state();
    if (start.view !== "player" || start.decoder !== "1") throw Error("Start requires channel A fullscreen");
  }
  return {context,page,errors,steps,returns,notes,lists,parts,events,state,visible,checkpoint,key,begin,collect,
    checkReturn,clickSetup,setupRoute,setupLive};
}
module.exports = {session};
