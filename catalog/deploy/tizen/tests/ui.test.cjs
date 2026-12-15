const {before, after, test} = require("node:test");
const assert = require("node:assert/strict");
const path = require("node:path");
const {chromium} = require("playwright");

let browser;
before(async () => { browser = await chromium.launch(); });
after(async () => { if (browser) await browser.close(); });

async function open(t) {
  const page = await browser.newPage({viewport: {width: 1920, height: 1080}});
  t.after(() => page.close());
  await page.setContent(`<!doctype html><html><body><button id="opener">Open</button><main id="host"></main></body></html>`);
  await page.addStyleTag({path: path.join(__dirname, "../app/launch.css")});
  await page.addScriptTag({path: path.join(__dirname, "../app/focus.js")});
  await page.addScriptTag({path: path.join(__dirname, "../app/ui.js")});
  return page;
}

test("a dialog is one panel over a .9 scrim: focus starts on the safe choice and returns to the opener", async t => {
  const page = await open(t);
  await page.evaluate(() => {
    window.log = [];
    const opener = document.getElementById("opener");
    opener.focus();
    TVUI.dialog({title: "Forget this provider?", body: "Its channels leave this TV.", opener,
      actions: [{label: "Cancel"}, {label: "Forget", kind: "danger", onSelect: () => log.push("forget")}],
      onClose: result => log.push("closed " + result)});
  });
  const scrim = page.locator(".ui-scrim");
  assert.equal(await scrim.evaluate(node => getComputedStyle(node).backgroundColor), "rgba(8, 12, 18, 0.9)");
  assert.equal(await page.getByRole("dialog", {name: "Forget this provider?"}).count(), 1);
  assert.equal(await page.evaluate(() => document.activeElement.textContent), "Cancel");
  await page.waitForFunction(() => getComputedStyle(document.activeElement).backgroundColor === "rgb(228, 233, 240)");
  await page.getByRole("button", {name: "Forget"}).click();
  assert.deepEqual(await page.evaluate(() => log), ["closed 1", "forget"]);
  assert.equal(await scrim.count(), 0);
  assert.equal(await page.evaluate(() => document.activeElement.id), "opener");
});

test("an empty state has an icon, a headline, one sentence and one focusable primary action", async t => {
  const page = await open(t);
  await page.evaluate(() => document.getElementById("host").appendChild(TVUI.state({icon: "star", title: "No favorites yet",
    text: "Hold OK on any title to add it.", action: {label: "Browse movies", key: "browse", onSelect: () => { window.went = true; }}})));
  await page.getByRole("heading", {name: "No favorites yet"}).waitFor();
  const action = page.getByRole("button", {name: "Browse movies"});
  assert.equal(await action.getAttribute("class"), "ui-button is-primary");
  assert.equal(await action.getAttribute("data-lib-key"), "browse");
  await action.click();
  assert.equal(await page.evaluate(() => window.went), true);
  assert.equal(await page.locator(".ui-state svg.ui-state-icon").count(), 1);
});

test("badges stop at two, and a quality badge shows only when siblings differ", async t => {
  const page = await open(t);
  const result = await page.evaluate(() => {
    const host = document.getElementById("host");
    host.appendChild(TVUI.badges([{label: "LIVE", kind: "live"}, "4K", "NEW"]));
    return {
      labels: Array.from(host.querySelectorAll(".ui-badge")).map(node => node.className + ":" + node.textContent),
      same: TVUI.varies([{q: "HD"}, {q: "HD"}], item => item.q),
      mixed: TVUI.varies([{q: "HD"}, {q: "4K"}], item => item.q)
    };
  });
  assert.deepEqual(result, {labels: ["ui-badge is-live:LIVE", "ui-badge:4K"], same: false, mixed: true});
});

test("a light logo on transparency reads as light, an opaque one brings its own plate; a dark one keeps ours", async t => {
  const page = await open(t);
  const tones = await page.evaluate(async () => {
    async function logo(colour, full) {
      const canvas = document.createElement("canvas");
      canvas.width = 120; canvas.height = 60;
      const g = canvas.getContext("2d");
      g.fillStyle = colour;
      if (full) g.fillRect(0, 0, 120, 60); else g.fillRect(20, 15, 80, 30);
      const img = new Image();
      img.src = canvas.toDataURL();
      await img.decode();
      return TVUI.logoTone(img);
    }
    return [await logo("#ffffff"), await logo("#101010"), await logo("#e8e8e8", true)];
  });
  assert.deepEqual(tones, ["light", "dark", "opaque"]);
});

test("icons carry intrinsic 24x24 dimensions so unstyled SVGs never expand across the screen", async t => {
  const page = await open(t);
  const box = await page.evaluate(() => {
    const svg = TVUI.icon("alert", "custom-unstyled-icon");
    document.getElementById("host").appendChild(svg);
    const rect = svg.getBoundingClientRect();
    return {
      attrW: svg.getAttribute("width"),
      attrH: svg.getAttribute("height"),
      w: Math.round(rect.width),
      h: Math.round(rect.height)
    };
  });
  assert.deepEqual(box, {attrW: "24", attrH: "24", w: 24, h: 24});
});
