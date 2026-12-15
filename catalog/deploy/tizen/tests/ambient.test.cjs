const {before, after, test} = require("node:test");
const assert = require("node:assert/strict");
const path = require("node:path");
const {chromium} = require("playwright");

let browser;
before(async () => { browser = await chromium.launch(); });
after(async () => { if (browser) await browser.close(); });

// A 2×1 PNG stands in for every backdrop.
const PNG = Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAIAAAABCAYAAAD0In+KAAAAEUlEQVR42mNk+M9QzwAEjDAGACCDAv8cI7IoAAAAAElFTkSuQmCC", "base64");

async function page(t) {
  const context = await browser.newContext({viewport: {width: 1280, height: 720}});
  t.after(() => context.close());
  const requested = [];
  await context.route(/^https:\/\//, route => {
    requested.push(route.request().url());
    return route.fulfill({status: 200, contentType: "image/png", body: PNG});
  });
  const tab = await context.newPage();
  const errors = [];
  tab.on("pageerror", error => errors.push(error.message));
  t.after(() => assert.deepEqual(errors, []));
  tab.setDefaultTimeout(5000);
  await tab.setContent('<!doctype html><html><body><button id="first">First</button></body></html>');
  await tab.addStyleTag({path: path.join(__dirname, "../app/launch.css")});
  await tab.addScriptTag({path: path.join(__dirname, "../app/ambient.js")});
  await tab.evaluate(() => {
    window.opened = [];
    window.keys = [];
    const data = new Map();
    window.memory = {getItem: key => data.has(key) ? data.get(key) : null, setItem: (key, value) => data.set(key, String(value))};
    document.addEventListener("keydown", event => window.keys.push(event.keyCode));
    window.ambient = TVAmbient.create({storage: memory,
      items: async () => [
        {kind: "movie", id: "1", title: "Harbor", reason: "Because you watched Ozark", backdrop: "https://image.tmdb.org/t/p/original/harbor.jpg"},
        {kind: "movie", id: "2", title: "No art"},
        {kind: "series", id: "3", title: "Coast", backdrop: "https://art.example/coast.jpg"}
      ],
      open: item => window.opened.push(item.id)});
  });
  return {tab, requested};
}

const press = (tab, keyCode) => tab.evaluate(code =>
  document.activeElement.dispatchEvent(new KeyboardEvent("keydown", {keyCode: code, which: code, bubbles: true, cancelable: true})), keyCode);

test("ambient shows a titled backdrop with the reason, asks TMDB for a TV-sized image, and OK opens it without the key acting", async t => {
  const {tab, requested} = await page(t);
  await tab.evaluate(() => ambient.show());
  await tab.locator("#ambient.has-art").waitFor();
  const shown = await tab.locator(".ambient-title").textContent();
  assert.ok(["Harbor", "Coast"].includes(shown));
  if (shown === "Harbor") {
    assert.equal(await tab.locator(".ambient-reason").textContent(), "Because you watched Ozark");
    assert.ok(requested.includes("https://image.tmdb.org/t/p/w1280/harbor.jpg"));
  } else assert.equal(await tab.locator(".ambient-reason").textContent(), "From your library");
  assert.match(await tab.locator(".ambient-time").textContent(), /\d/);
  await press(tab, 13);
  assert.equal(await tab.locator("#ambient").isHidden(), true);
  assert.deepEqual(await tab.evaluate(() => window.opened), [shown === "Harbor" ? "1" : "3"]);
  // The waking key never reaches the page; the next one does.
  assert.deepEqual(await tab.evaluate(() => window.keys), []);
  await press(tab, 39);
  assert.deepEqual(await tab.evaluate(() => window.keys), [39]);
});

test("any other key only wakes the screen, and the delay cycles Off and 2–15 minutes", async t => {
  const {tab} = await page(t);
  await tab.evaluate(() => ambient.show());
  await tab.locator("#ambient.has-art").waitFor();
  await press(tab, 40);
  assert.equal(await tab.locator("#ambient").isHidden(), true);
  assert.deepEqual(await tab.evaluate(() => [window.opened, window.keys]), [[], []]);
  assert.equal(await tab.evaluate(() => ambient.label()), "After 5 minutes");
  assert.deepEqual(await tab.evaluate(() => [ambient.cycle(), ambient.cycle(), ambient.cycle(), ambient.cycle()]),
    ["After 10 minutes", "After 15 minutes", "Off", "After 2 minutes"]);
  assert.equal(await tab.evaluate(() => memory.getItem(TVAmbient.KEY)), "2");
});

test("without artwork the clock stands alone in the middle", async t => {
  const {tab} = await page(t);
  await tab.evaluate(() => {
    ambient.destroy();
    window.ambient = TVAmbient.create({storage: memory, items: async () => []});
    return ambient.show();
  });
  await tab.locator("#ambient").waitFor();
  assert.equal(await tab.locator("#ambient.has-art").count(), 0);
  assert.equal(await tab.locator(".ambient-copy").isHidden(), true);
  assert.match(await tab.locator(".ambient-time").textContent(), /\d/);
});
