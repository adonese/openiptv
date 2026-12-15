const {before, after, test} = require("node:test");
const assert = require("node:assert/strict");
const path = require("node:path");
const {chromium} = require("playwright");

let browser;
before(async () => { browser = await chromium.launch(); });
after(async () => { if (browser) await browser.close(); });

test("a clip around a transform track snaps back when focus() scrolls it natively; ordinary scrollers keep scrolling", async t => {
  const page = await browser.newPage({viewport: {width: 1280, height: 720}});
  t.after(() => page.close());
  await page.setContent(`<!doctype html><html><body>
    <div id="clip" style="height:200px;overflow:hidden"><div data-scroll="y" data-scroll-mode="transform" style="position:relative;height:2000px">
      <button style="margin-top:1500px" id="deep">Deep</button></div></div>
    <div id="plain" style="height:200px;overflow:hidden"><div style="height:2000px">
      <button style="margin-top:1500px" id="far">Far</button></div></div></body></html>`);
  await page.addScriptTag({path: path.join(__dirname, "../app/focus.js")});
  // A dialog restoring focus calls focus() without preventScroll; the engine scrolls the clip.
  await page.evaluate(() => document.getElementById("deep").focus());
  await page.waitForFunction(() => document.getElementById("clip").scrollTop === 0);
  // …and the transform brings the focused control into view instead.
  await page.waitForFunction(() => {
    const clip = document.getElementById("clip").getBoundingClientRect(), deep = document.getElementById("deep").getBoundingClientRect();
    return deep.top >= clip.top && deep.bottom <= clip.bottom;
  });
  await page.evaluate(() => document.getElementById("far").focus());
  await page.waitForTimeout(100);
  assert.ok(await page.evaluate(() => document.getElementById("plain").scrollTop > 0));
});
