"use strict";
const {test, before, after} = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const {chromium} = require("playwright");

const appDir = path.join(__dirname, "..", "app");
const read = name => fs.readFileSync(path.join(appDir, name), "utf8");
let browser;

before(async () => { browser = await chromium.launch({headless: true}); });
after(async () => { await browser?.close(); });

test("TVFocus.dialog avoids Array.prototype.findLast and invokes scope-root tvNavigate", async () => {
  const page = await browser.newPage();
  try {
    await page.setContent(`<div id="dlg"><button id="a">A</button><button id="b">B</button></div>`);
    const result = await page.evaluate(src => {
      const orig = Array.prototype.findLast;
      delete Array.prototype.findLast;
      try {
        eval(src);
        const dlg = document.getElementById("dlg");
        const b = document.getElementById("b");
        let calledOnRoot = false;
        dlg.tvNavigate = dir => { calledOnRoot = true; return dir[1] > 0 ? b : true; };
        const release = window.TVFocus.ownDialog(dlg, () => {});
        const activeDlg = window.TVFocus.dialog()?.panel?.id;
        document.getElementById("a").focus();
        window.TVFocus.move([0, 1]);
        const focused = document.activeElement.id;
        release();
        return {activeDlg, calledOnRoot, focused};
      } finally {
        Array.prototype.findLast = orig;
      }
    }, read("focus.js"));
    assert.deepEqual(result, {activeDlg: "dlg", calledOnRoot: true, focused: "b"});
  } finally {
    await page.close();
  }
});

test("TVNative.numberPad clamps 3-column edges, syncs focus on digit entry, erases on Backspace, and maps fallback keyCodes", async () => {
  const page = await browser.newPage();
  try {
    await page.setContent(`<button id="outside">Outside</button><div id="host"></div>`);
    const result = await page.evaluate(src => {
      eval(src);
      const host = document.getElementById("host");
      let submitted = null, canceled = 0, outsideClicked = 0;
      document.getElementById("outside").onclick = () => outsideClicked++;
      const handle = window.TVNative.numberPad(host, 4, "Tune", v => { submitted = v; }, () => { canceled++; });
      const ev = {repeat: false, shiftKey: false};
      handle("ArrowRight", ev);
      handle("ArrowRight", ev);
      handle("ArrowRight", ev); // must clamp at "3", not wrap to "4"
      const clampedRight = document.activeElement.textContent;
      handle("ArrowLeft", ev);
      handle("ArrowLeft", ev);
      handle("ArrowLeft", ev); // clamp at "1"
      const clampedLeft = document.activeElement.textContent;
      handle("4", ev);
      handle("2", ev);
      const focusedAfterDigit = document.activeElement.textContent;
      handle("Backspace", ev); // erases "2" instead of cancelling
      const readoutAfterBackspace = host.querySelector("output").textContent;
      document.getElementById("outside").focus();
      handle("Enter", ev); // submits "4" (physical=true) without clicking #outside
      return {
        clampedRight,
        clampedLeft,
        focusedAfterDigit,
        readoutAfterBackspace,
        submitted,
        canceled,
        outsideClicked,
        infoKey: window.TVNative.keyName({key: "Unidentified", keyCode: 457}),
        listKey: window.TVNative.keyName({key: "Unidentified", keyCode: 10073}),
        stopKey: window.TVNative.keyName({key: "Unidentified", keyCode: 413}),
      };
    }, read("native.js"));
    assert.deepEqual(result, {
      clampedRight: "3",
      clampedLeft: "1",
      focusedAfterDigit: "Tune",
      readoutAfterBackspace: "4",
      submitted: "4",
      canceled: 0,
      outsideClicked: 0,
      infoKey: "Info",
      listKey: "ChannelList",
      stopKey: "MediaStop",
    });
  } finally {
    await page.close();
  }
});

test("TVSettings.choose wraps options in a transform scroll clip with aria-modal and keeps 14th option scrollable", async () => {
  const page = await browser.newPage({viewport: {width: 1920, height: 1080}});
  try {
    await page.setContent(`
      <style>${read("launch.css")}\n${read("library.css")}\n${read("settings.css")}</style>
      <main id="settings"><div class="set-layout"><div class="set-sections"></div><div class="set-pane">
        <section class="set-section" data-section="subtitles" data-title="Subtitles"><button id="opener">Subtitle language</button></section>
      </div></div></main>
    `);
    const result = await page.evaluate(({focusSrc, settingsSrc}) => {
      eval(focusSrc);
      eval(settingsSrc);
      const ui = window.TVSettings.create({root: document.getElementById("settings")});
      ui.refresh();
      const choices = Array.from({length: 14}, (_, i) => ({value: "l" + i, label: "Language " + i}));
      const panel = ui.choose({title: "Subtitle language", opener: document.getElementById("opener"), selected: "l13", choices, pick() {}});
      const list = panel.querySelector(".set-sheet-list");
      const clip = panel.querySelector(".lib-sheet-clip");
      return {
        modal: panel.getAttribute("aria-modal"),
        hasClip: !!clip && clip.contains(list),
        scrollAxis: list.dataset.scroll,
        scrollMode: list.dataset.scrollMode,
        offset: list.tvOffset || 0,
        focused: document.activeElement.textContent,
      };
    }, {focusSrc: read("focus.js"), settingsSrc: read("settings.js")});
    assert.equal(result.modal, "true");
    assert.equal(result.hasClip, true);
    assert.equal(result.scrollAxis, "y");
    assert.equal(result.scrollMode, "transform");
    assert.equal(result.focused, "Language 13");
    assert.ok(result.offset > 0, `expected scrolled offset > 0, got ${result.offset}`);
  } finally {
    await page.close();
  }
});

test("TVState.resume preserves colon-containing recommendation rail scroll offsets and skips zero entries", () => {
  const state = require(path.join(appDir, "state.js"));
  const bag = new Map();
  const storage = {getItem: k => bag.get(k) ?? null, setItem: (k, v) => bag.set(k, String(v))};
  const resume = state.resume(storage, "src-1");
  const scrolls = {};
  for (let i = 0; i < 18; i++) scrolls["rail/untouched_" + i] = {offset: 0};
  scrolls["rail/because_you_watched:1:movie:42"] = {offset: 640};
  resume.save({type: "home", focus: "home/1", scrolls}, null);
  const loaded = resume.take();
  assert.deepEqual(loaded.frame.scrolls, {"rail/because_you_watched:1:movie:42": {offset: 640}});
});

test("signed-in 11-item sidebar clears 1080p bottom overscan, scrolls on shorter viewports, and keeps clean profile labels", async () => {
  const html = read("index.html");
  const match = html.match(/<aside>[\s\S]*?<\/aside>/);
  assert.ok(match, "missing <aside> markup in index.html");
  const page = await browser.newPage({viewport: {width: 1920, height: 1080}});
  try {
    await page.setContent(`<style>${read("launch.css")}</style><div id="shell">${match[0]}<div id="nav-scrim"></div><main></main></div>`);
    const result1080 = await page.evaluate(focusSrc => {
      eval(focusSrc);
      const nav = document.getElementById("navigation");
      nav.hidden = false;
      nav.querySelectorAll("button").forEach(btn => { btn.hidden = false; });
      const account = nav.querySelector('[data-route="account"]');
      account.focus();
      const buttons = Array.from(nav.querySelectorAll("button"));
      const last = buttons[buttons.length - 1];
      const asideBox = nav.closest("aside").getBoundingClientRect();
      const lastBox = last.getBoundingClientRect();
      const accountBox = account.getBoundingClientRect();
      return {
        count: buttons.length,
        scrollAttr: nav.dataset.scroll,
        bottomClearance: window.innerHeight - lastBox.bottom,
        asideBottomPadding: parseFloat(getComputedStyle(nav.closest("aside")).paddingBottom),
        unclippedWidth: accountBox.right <= asideBox.right + 1 && accountBox.width >= 360,
        scrollsAt1080: nav.scrollHeight > nav.clientHeight,
      };
    }, read("focus.js"));
    assert.equal(result1080.count, 11);
    assert.equal(result1080.scrollAttr, "y");
    assert.ok(result1080.bottomClearance >= 54, `expected >= 54px bottom clearance at 1080p, got ${result1080.bottomClearance}`);
    assert.ok(result1080.asideBottomPadding >= 50, `expected >= 50px bottom safe padding, got ${result1080.asideBottomPadding}`);
    assert.equal(result1080.unclippedWidth, true);
    assert.equal(result1080.scrollsAt1080, false);

    await page.setViewportSize({width: 1920, height: 640});
    const shortResult = await page.evaluate(() => {
      const nav = document.getElementById("navigation");
      nav.dataset.scrollInstant = "";
      const last = nav.querySelector('[data-route="settings"]');
      window.TVFocus.focus(last);
      const navBox = nav.getBoundingClientRect();
      const lastBox = last.getBoundingClientRect();
      return {
        scrollTop: nav.scrollTop,
        visibleInNav: lastBox.bottom <= navBox.bottom + 1,
      };
    });
    assert.ok(shortResult.scrollTop > 0, `expected sidebar to scroll on short viewport, got scrollTop=${shortResult.scrollTop}`);
    assert.equal(shortResult.visibleInNav, true);

    const launchSrc = read("launch.js");
    assert.match(launchSrc, /accountButton\.querySelector\("\.nav-label"\)\.textContent\s*=\s*profile\s*\?\s*profile\.name\s*:\s*"Sign in"/);
    assert.match(launchSrc, /accountButton\.setAttribute\("aria-label",\s*profile\.name\s*\+\s*" · Switch profile"\)/);
  } finally {
    await page.close();
  }
});
