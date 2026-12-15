// Run against a freshly staged widget and a disposable, signed-in synthetic household.
const {execFile, execFileSync} = require("node:child_process");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const {pathToFileURL} = require("node:url");
const {launch, seed, fixtureServer} = require("./startup.cjs");
const {catalogFixture, install} = require("./memory-fixture.cjs");
const {counters, settleFrames} = require("./memory-counters.cjs");
const {probe} = require("./tv-memory.cjs");

function installDriver() {
  const $ = selector => document.querySelector(selector);
  const kinds = ["movie", "series", "live"];
  async function until(test, label) {
    const end = performance.now() + 90000;
    while (!test()) {
      if (performance.now() > end) throw Error("Timed out at " + label);
      await new Promise(resolve => setTimeout(resolve, 8));
    }
  }
  function click(node) { node.focus({preventScroll:true}); node.click(); }
  function back() { document.dispatchEvent(new KeyboardEvent("keydown",{key:"Escape",keyCode:27,bubbles:true,cancelable:true})); }
  function route(name) { click($('#navigation [data-route="' + name + '"]')); }
  const card = () => $(".lib-browse-grid .lib-card");
  async function home() {
    route("home");
    await until(() => kinds.every(kind => $('[data-lib-key^="home-' + kind + '/' + kind + ':"]')), "home rails");
  }
  async function browse(kind) { route(kind); await until(() => $(".lib-type-" + kind) && card(), kind); }
  async function category(id) {
    const button = $('[data-lib-key="category/' + id + '"]');
    click(button);
    await until(() => button.getAttribute("aria-pressed") === "true" && card(), "category grid " + id);
  }
  async function details(player) {
    const first = card();
    if (first.tvItem.kind === "live") {
      first.focus({preventScroll:true});
      first.tvDetails();
    } else click(first);
    await until(() => $(".lib-type-detail [data-lib-key=play]"), "detail");
    if (player) {
      await until(() => $(".lib-plot").textContent === "Synthetic film", "movie metadata");
      const {plays, closed} = soak;
      click($("[data-lib-key=play]"));
      await until(() => soak.plays > plays, "fake playback");
      const panel = $(".tvp-panel");
      if (!panel.hidden) {
        back();
        if (!panel.hidden || $("#player-root").hidden || soak.closed !== closed) throw Error("Back did not dismiss playback controls");
      }
      back();
      await until(() => soak.closed > closed && $("#player-root").hidden, "player close");
    }
    back();
    await until(card, "back to grid");
  }
  async function query(value) {
    const field = $(".lib-search input");
    field.focus();
    field.value = value;
    $(".lib-search").requestSubmit();
    await until(() => document.querySelectorAll(".lib-results .lib-track .lib-card").length >= 3 &&
      document.querySelectorAll(".lib-results .lib-track").length === 3, "search " + value);
  }
  async function cycle() {
    for (const kind of kinds) {
      await browse(kind);
      for (const id of kind === "live" ? ["","1","2","3"] : ["@all","@genre:drama","1","2","3"]) await category(id);
      await details(kind === "movie");
    }
    route("search");
    await query("catalog");
    await query("beacon");
    await home();
  }
  // Exercise the signed-in path before measuring like-for-like checkpoints.
  // Waiting on the attributed card also checks that a Home row made it into Discover.
  async function discoverPages() {
    for (const kind of ["movie","series"]) {
      await browse(kind);
      const pick = () => $('[data-lib-key="discover-picks-' + kind + '/' + kind + ':1"]');
      await until(() => pick()?.tvItem?.recommendation, kind + " Discover picks");
      pick().focus({preventScroll:true});
      await category("@genre:drama");
      const pane = $(".lib-browse-scroll"), box = $(".lib-browse-grid .lib-vgrid");
      const initial = box.offsetHeight;
      TVFocus.place(pane, initial - pane.parentElement.clientHeight, true);
      await until(() => box.offsetHeight > initial, kind + " second genre page");
      await category("@all");
    }
    await home();
  }
  Object.assign(soak, {cycle, category, details, browse, home, query, route, discoverPages});
}
// Walk backwards to count the dedupe entries still present before older IDs
// are admitted again. This uses the actual signed-in activity implementation.
async function dimensionHistory() {
  const scope = "soak-dimensions", providerId = "fixture-probe";
  const session = {status:() => ({scope}), catalog:async () => ({})};
  const app = TVProfileActivity.create({session, storage:localStorage, scope, providerId,
    identify:item => ({...item, accountScope:scope, accountProviderId:providerId, catalogId:"1:live:" + item.id})});
  const size = 4096;
  let remembered = 0;
  const visit = id => app.observeVideo({kind:"live",id:String(id)},1920,1080);
  try {
    for (let id=0; id<size; id++) await visit(id);
    for (let id=size-1; id>=0; id--) {
      const result = visit(id);
      if (result === null) remembered++;
      await result;
    }
  } finally { app.close(); }
  return {unique:size, remembered};
}
async function main(categoriesOnly = false) {
  const cycles = Number(process.env.SOAK_CYCLES || 200);
  const swaps = Number(process.env.SOAK_SWAPS || 40);
  if (![cycles, swaps].every(n => Number.isInteger(n) && n >= 0)) throw Error("Invalid cycle count");
  const root = path.resolve(process.env.TIZEN_ROOT || path.join(__dirname, ".."));
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "openiptv-soak-"));
  const stage = path.join(dir, "widget");
  let browser, catalog, account;
  try {
    execFileSync("python3",[path.join(root,"prepare.py"),stage, "--fixture-services"]);
    account = await fixtureServer();
    catalog = await catalogFixture(process.env.SOAK_LARGE === "1");
    browser = await launch(dir);
    const {page} = browser;
    page.setDefaultTimeout(30000);
    await page.addInitScript(install, {origin:catalog.origin, account:account.origin});
    await seed(page, stage, true);
    await page.goto(pathToFileURL(path.join(stage,"index.html")).href);
    // Use remote OK on the focused profile. Playwright 1.54's locator actions
    // retain the last target and its detached picker through both heap samples.
    await page.locator(".account-viewers [aria-pressed=true]:focus").waitFor();
    await page.keyboard.press("Enter");
    await page.evaluate(installDriver);
    await page.evaluate(() => soak.home());
    const client = await page.context().newCDPSession(page);
    const ua = await page.evaluate(() => navigator.userAgent.match(/Chrome\/[\d.]+/)[0]);
    if (categoriesOnly) {
      await page.evaluate(() => soak.discoverPages());
      await catalog.waitForExposure();
      const result = await probe(client, 3, async () => {
        await catalog.waitForCommandPoll();
        await settleFrames(page);
        // A card exists before the virtual grid trims its window and images lose
        // their one-shot load listeners. Compare the same fully painted genre.
        await page.waitForFunction(() => {
          const root = document.querySelector("#library-root.lib-type-movie");
          if (!root?.querySelector('[data-lib-key="category/@genre:drama"][aria-pressed=true]')) return false;
          const cards = root.querySelectorAll(".lib-vgrid .lib-card");
          return cards.length > 0 && document.fonts.status === "loaded" &&
            !Object.keys(localStorage).some(key => key.startsWith("openiptv.tv.outbox.v1/")) &&
            Array.from(cards).every(card => card.querySelector("img.is-loaded")?.naturalWidth > 0) &&
            !root.getAnimations({subtree:true}).some(animation => animation.playState === "running" || animation.pending);
        });
        await settleFrames(page);
      });
      return {engine:ua, ...result, fixture: catalog.counts, plays:await page.evaluate(() => soak.plays)};
    }
    console.log(JSON.stringify({engine:ua, cycles, swaps, large:process.env.SOAK_LARGE === "1"}));
    async function sample(phase, cycle) {
      await new Promise(resolve => setTimeout(resolve, 600));
      console.log(JSON.stringify({phase,cycle,...await counters(client),workers:page.workers().length}));
    }
    await page.evaluate(() => soak.cycle());
    await sample("home",0);
    for (let i=1; i<=cycles; i++) {
      await page.evaluate(() => soak.cycle());
      if (i % Math.max(1, Math.ceil(cycles/5)) === 0 || i === cycles) await sample("home",i);
    }
    await page.evaluate(async () => { await soak.browse("movie"); await soak.category("3"); });
    await sample("category",0);
    for (let i=0; i<swaps; i++) await page.evaluate(id => soak.category(id), String(2+i%2));
    await sample("category",swaps);
    await page.evaluate(async () => { await soak.home(); await soak.browse("movie"); await soak.category("1"); });
    await sample("details",0);
    for (let i=0; i<swaps; i++) await page.evaluate(() => soak.details(false));
    await sample("details",swaps);
    await page.evaluate(async () => {
      await soak.home();
      // Visit each shelf end, then return it to its original horizontal position.
      for (const rail of document.querySelectorAll(".lib-rail")) {
        const track = rail.querySelector(".lib-track");
        if (!track) continue;
        rail.tvWake();
        TVFocus.place(track,track.scrollWidth,true);
        TVFocus.place(track,0,true);
      }
    });
    await sample("pressure-before",0);
    await page.evaluate(() => soak.pressure("WARNING"));
    await sample("pressure-after",0);
    await page.evaluate(async () => { soak.route("search"); await soak.query("beacon"); });
    await sample("search-rebuilt",0);
    console.log(JSON.stringify({dimensions:await page.evaluate(dimensionHistory)}));
    if (process.env.SOAK_INSPECTOR === "1") {
      await page.evaluate(() => soak.home());
      const plays = await page.evaluate(() => soak.plays);
      const port = fs.readFileSync(path.join(dir,"profile","DevToolsActivePort"),"utf8").split("\n")[0];
      const {stdout} = await require("node:util").promisify(execFile)(process.execPath,
        [path.join(__dirname,"tv-memory.cjs"),port]);
      if (await page.evaluate(() => soak.plays) !== plays) throw Error("Inspector probe started the fixture player");
      console.log(JSON.stringify({inspector:JSON.parse(stdout)}));
    }
    console.log(JSON.stringify({fixture:catalog.counts,...await page.evaluate(() => ({plays:soak.plays, closed:soak.closed,
      listeners:soak.listenerCount()}))}));
  } finally {
    if (browser) await browser.close();
    if (catalog) await catalog.close();
    if (account) await account.close();
    fs.rmSync(dir,{recursive:true,force:true});
  }
}
module.exports = {measureCategoryVisits: () => main(true)};
if (require.main === module) main(process.argv.includes("--categories")).then(result => {
  if (result) console.log(JSON.stringify(result));
}).catch(error => {
  // Browser and transport exceptions can include an address. Only print known fixture phases.
  const timeout = /Timed out at (home rails|movie metadata|movie|series|live|category grid [123]?|detail|fake playback|player close|back to grid|search catalog|search beacon)\b/.exec(error.message);
  console.error(timeout ? "Synthetic soak timed out at " + timeout[1] : "Could not complete the synthetic memory soak.");
  process.exitCode = 1;
});
