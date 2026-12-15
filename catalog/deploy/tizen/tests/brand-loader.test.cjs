const {before, after, test} = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const {execFileSync} = require("node:child_process");
const {pathToFileURL} = require("node:url");
const {chromium} = require("playwright");
const {create, EXIT_MS, GUARD_MS} = require("../app/brand-loader.js");
const {seed} = require("../bench/startup.cjs");

// ---- Reason bookkeeping on a tiny DOM with manual timers -------------------------------------

class Node {
  constructor(doc, tag) {
    this.doc = doc; this.tag = tag; this.children = []; this.parent = null; this.attributes = {};
    this.hidden = false; this.text = ""; this.className = "";
    const node = this;
    this.classList = {
      add: (...names) => { node.className = [...new Set(node.className.split(" ").filter(Boolean).concat(names))].join(" "); },
      remove: (...names) => { node.className = node.className.split(" ").filter(n => n && !names.includes(n)).join(" "); },
      contains: name => node.className.split(" ").includes(name),
      toggle: (name, on) => on ? node.classList.add(name) : node.classList.remove(name)
    };
  }
  get parentNode() { return this.parent; }
  contains(node) { return node === this || this.children.some(child => child.contains(node)); }
  get isConnected() { let n = this; while (n.parent) n = n.parent; return n === this.doc.body; }
  get firstChild() { return this.children[0] || null; }
  get lastChild() { return this.children.at(-1) || null; }
  appendChild(child) { child.parent = this; this.children.push(child); return child; }
  insertBefore(child, anchor) {
    child.parent = this;
    const at = anchor ? this.children.indexOf(anchor) : this.children.length;
    this.children.splice(at, 0, child);
    return child;
  }
  remove() { if (this.parent) this.parent.children = this.parent.children.filter(n => n !== this); this.parent = null; }
  get previousElementSibling() { const at = this.parent ? this.parent.children.indexOf(this) : -1; return at > 0 ? this.parent.children[at - 1] : null; }
  addEventListener(type, fn) { ((this.listeners ||= {})[type] ||= new Set()).add(fn); }
  removeEventListener(type, fn) { this.listeners?.[type]?.delete(fn); }
  fire(type, event) {
    for (let n = this; n; n = n.parent) {
      for (const fn of [...n.listeners?.[type] || []]) fn.call(n, {...event, target: this});
    }
  }
  setAttribute(name, value) { this.attributes[name] = value; }
  get textContent() { return this.text + this.children.map(n => n.textContent).join(""); }
  set textContent(value) { this.text = value; this.children = []; }
  querySelector(selector) {
    const name = selector.slice(1);
    for (const child of this.children) {
      if (child.classList.contains(name)) return child;
      const found = child.querySelector(selector);
      if (found) return found;
    }
    return null;
  }
}

const off = node => !node.isConnected;

function fixture({splash = true} = {}) {
  const doc = {createElement: tag => new Node(doc, tag)};
  doc.body = new Node(doc, "body");
  doc.addEventListener = doc.body.addEventListener.bind(doc.body);
  doc.removeEventListener = doc.body.removeEventListener.bind(doc.body);
  let node = null;
  if (splash) {
    node = doc.body.appendChild(new Node(doc, "div"));
    node.className = "bl-host bl-first";
    node.id = "brand-loader";
  }
  doc.getElementById = id => doc.body.children.find(child => child.id === id) || null;
  let now = 0, seq = 0;
  const timers = new Map();
  const win = {
    setTimeout(fn, ms) { timers.set(++seq, {fn, at: now + ms}); return seq; },
    clearTimeout(id) { timers.delete(id); }
  };
  function advance(ms) {
    const end = now + ms;
    for (;;) {
      const due = [...timers].filter(([, t]) => t.at <= end).sort((a, b) => a[1].at - b[1].at)[0];
      if (!due) break;
      timers.delete(due[0]);
      now = due[1].at;
      due[1].fn();
    }
    now = end;
  }
  return {doc, win, node, timers, advance, loader: create(doc, win)};
}

test("the splash starts as the launch wait and leaves gracefully: it fades for the exit, then detaches", () => {
  const {node, loader, advance} = fixture();
  assert.equal(loader.active("startup"), true);
  loader.hide("startup");
  assert.equal(off(node), false, "no hard cut: the exit animation runs first");
  assert.ok(node.classList.contains("bl-out"));
  advance(EXIT_MS - 1);
  assert.equal(off(node), false);
  advance(1);
  assert.equal(off(node), true);
  assert.equal(node.parentNode, null);
  assert.equal(loader.active(), false);
});

test("waits are counted: the splash stays while any reason remains, captioned by the first that has words", () => {
  const {node, loader, advance} = fixture();
  loader.show("hub", "Opening title…");
  assert.equal(node.querySelector(".bl-label").textContent, "Opening title…");
  loader.hide("startup");
  advance(EXIT_MS * 2);
  assert.equal(off(node), false);
  assert.equal(node.classList.contains("bl-out"), false);
  // A profile binding inside a Smart Hub launch does not relabel it.
  loader.show("profile", "Opening your library…");
  assert.equal(node.querySelector(".bl-label").textContent, "Opening title…");
  loader.hide("hub");
  assert.equal(node.querySelector(".bl-label").textContent, "Opening your library…");
  loader.hide();
  advance(EXIT_MS);
  assert.equal(off(node), true);
  assert.equal(node.parentNode, null);
});

test("a new wait during the exit keeps the splash, and showing it again fades it in", () => {
  const {doc, node, loader, advance} = fixture();
  loader.hide("startup");
  advance(EXIT_MS / 2);
  loader.show("profile");
  assert.equal(node.classList.contains("bl-out"), false);
  advance(EXIT_MS * 2);
  assert.equal(off(node), false, "the cancelled exit never hides it");
  loader.hide("profile");
  advance(EXIT_MS);
  assert.equal(off(node), true);
  loader.show("hub", "Opening title…");
  const next = doc.getElementById("brand-loader");
  assert.notEqual(next, node);
  assert.equal(off(next), false);
  assert.ok(next.classList.contains("bl-in"));
  assert.equal(next.classList.contains("bl-first"), false, "a later wait draws the ring in");
  // Ending a wait twice, or one that never began, schedules nothing new.
  loader.hide("hub");
  loader.hide("hub");
  loader.hide("never");
  advance(EXIT_MS);
  assert.equal(off(next), true);
});

test("a launch or profile wait gives up after the guard, but an opening title does not", () => {
  const {node, loader, advance} = fixture();
  loader.show("hub", "Opening title…");
  advance(GUARD_MS + EXIT_MS);
  assert.equal(loader.active("startup"), false);
  assert.equal(loader.active("hub"), true);
  assert.equal(off(node), false);
  loader.hide("hub");
  loader.show("profile");
  advance(GUARD_MS + EXIT_MS);
  assert.equal(off(node), true);
});

test("a late profile wait gets its own full deadline while startup expires", () => {
  const {doc, node, timers, loader, advance} = fixture();
  advance(GUARD_MS - 10);
  loader.show("profile");
  advance(10);
  assert.equal(loader.active("startup"), false);
  assert.equal(loader.active("profile"), true);
  assert.equal(doc.body.listeners.focusin.size, 1);
  loader.show("profile", "Opening your library…");
  advance(GUARD_MS - 11);
  assert.equal(loader.active("profile"), true);
  advance(1);
  assert.equal(loader.active(), false);
  assert.equal(doc.body.listeners.focusin.size, 0);
  advance(EXIT_MS);
  assert.equal(off(node), true);
  assert.equal(timers.size, 0);
});

test("focus releases guarded waits and the fade completion cancels all loader work", () => {
  const {doc, loader, node, timers} = fixture();
  assert.equal(doc.body.listeners.focusin.size, 1);
  const home = doc.body.appendChild(new Node(doc, "button"));
  home.fire("focusin", {});
  assert.equal(loader.active(), false);
  assert.equal(doc.body.listeners.focusin.size, 0);
  node.fire("animationend", {animationName: "bl-out"});
  assert.equal(doc.getElementById("brand-loader"), null);
  assert.equal(timers.size, 0);
  loader.show("profile");
  assert.equal(doc.body.listeners.focusin.size, 1);
  home.fire("focusin", {});
  const next = doc.getElementById("brand-loader");
  next.fire("animationend", {animationName: "bl-out"});
  assert.equal(timers.size, 0);
});

test("without a splash in the page the waits still count and nothing throws", () => {
  const {loader, timers} = fixture({splash: false});
  assert.equal(loader.active(), false);
  loader.show("profile");
  assert.equal(loader.active("profile"), true);
  loader.hide();
  assert.equal(timers.size, 0);
});

test("the player cover keeps its element and caption, gains the mark, and fades before it detaches", () => {
  const {doc, loader, advance} = fixture();
  const surface = doc.body.appendChild(new Node(doc, "div"));
  const cover = surface.appendChild(new Node(doc, "div"));
  cover.className = "tvp-resume-cover";
  cover.textContent = "Resuming…";
  loader.adorn(cover);
  assert.equal(cover.className, "tvp-resume-cover bl-host");
  assert.deepEqual(cover.children.map(n => n.className), ["bl-mark", "bl-label"]);
  assert.deepEqual(cover.children[0].children.map(n => n.className), ["bl-half", "bl-half", "bl-light"]);
  assert.equal(cover.textContent, "Resuming…");
  // The covers leave the layer tree once the second has swept.
  const [first, second] = cover.children[0].children;
  first.fire("animationend", {animationName: "bl-sweep"});
  assert.equal(cover.classList.contains("bl-drawn"), false);
  second.fire("animationend", {animationName: "bl-pop"});
  second.fire("animationend", {animationName: "bl-sweep"});
  assert.ok(cover.classList.contains("bl-drawn"));
  loader.release(cover);
  loader.release(cover);
  assert.ok(cover.isConnected && cover.classList.contains("bl-out"));
  advance(EXIT_MS);
  assert.equal(cover.isConnected, false);
  loader.release(cover);
});

test("a Details wait row gets the still mark first and the class that delays it", () => {
  const {doc, loader} = fixture();
  const row = new Node(doc, "div");
  row.className = "lib-notice";
  row.appendChild(new Node(doc, "p")).textContent = "Loading episodes…";
  assert.equal(loader.wait(row), row);
  assert.equal(row.className, "lib-notice bl-wait");
  assert.equal(row.children[0].className, "bl-mark bl-still");
  assert.deepEqual(row.children[0].children.map(n => n.className), ["bl-light"]);
  assert.equal(row.children[1].textContent, "Loading episodes…");
  // Calling wait again on the same row never stacks a second mark.
  assert.equal(loader.wait(row), row);
  assert.equal(row.children.filter(n => n.classList.contains("bl-mark")).length, 1);
});

// ---- The real stylesheet and markup in Chromium ----------------------------------------------

const stage = fs.mkdtempSync(path.join(os.tmpdir(), "openiptv-brand-test-"));
let browser;
before(async () => {
  execFileSync("python3", [path.join(__dirname, "../prepare.py"), stage, "--fixture-services"]);
  // The page as first painted: the staged HTML and its inline stylesheet, without any script.
  const html = fs.readFileSync(path.join(stage, "index.html"), "utf8");
  const inert = html.replace(/<script\b[^>]*>[\s\S]*?<\/script>/g, "").replace(/ on(?:load|animationend|click)="[^"]*"/g, "")
    .replace(/<template id="widget-ui">([\s\S]*?)<\/template>/, "$1");
  fs.writeFileSync(path.join(stage, "no-script.html"), inert.replace(/rel="preload" as="style"/g, 'rel="stylesheet"'));
  // Only the splash's own inline style, without the app stylesheets and font.
  fs.writeFileSync(path.join(stage, "inline-only.html"),
    inert.replace(/<link[^>]*>/g, ""));
  browser = await chromium.launch();
});
after(async () => {
  if (browser) await browser.close();
  fs.rmSync(stage, {recursive: true, force: true});
});

async function widgetPage(t, reducedMotion = "no-preference") {
  const context = await browser.newContext({viewport: {width: 1920, height: 1080}, reducedMotion});
  t.after(() => context.close());
  const page = await context.newPage();
  const errors = [];
  page.on("pageerror", error => errors.push(error.message));
  t.after(() => assert.deepEqual(errors, []));
  return page;
}

async function open(t, file, {reducedMotion, init, initArg} = {}) {
  const page = await widgetPage(t, reducedMotion);
  if (init) await page.addInitScript(init, initArg);
  await page.goto(pathToFileURL(path.join(stage, file)).href);
  return page;
}

for (const mode of ["silent", "throw in constructor", "throw in observe", "visibilitychange", "paint"]) {
  test(`the staged widget starts exactly once across the first-paint gate (${mode})`, async t => {
    const page = await open(t, "index.html", {initArg:mode, init: mode => {
      const probe = window.gateProbe = {fired:false, cleared:false};
      const getEntries = performance.getEntriesByName.bind(performance);
      performance.getEntriesByName = (name, ...args) => name === "first-paint" ? [] : getEntries(name, ...args);
      const schedule = window.setTimeout, cancel = window.clearTimeout;
      window.setTimeout = (fn, ms, ...args) => {
        if (!probe.timer && ms >= 800 && ms <= 1000 && !document.querySelector('script[src="boot.js"]')) {
          probe.delay = ms;
          probe.timer = schedule(() => { probe.fired = true; fn(...args); }, ms);
          return probe.timer;
        }
        return schedule(fn, ms, ...args);
      };
      window.clearTimeout = id => {
        if (probe.timer && id === probe.timer) probe.cleared = true;
        return cancel(id);
      };
      window.PerformanceObserver = class extends PerformanceObserver {
        constructor(callback) {
          if (mode === "throw in constructor" && !probe.threw) {
            probe.threw = true;
            throw Error("paint observer unavailable");
          }
          super(callback);
          this.callback = callback;
        }
        observe(options) {
          if (options.type !== "paint") return super.observe(options);
          probe.latePaint = this.callback;
          if (mode === "throw in observe") throw Error("paint entries unavailable");
          if (mode === "visibilitychange") queueMicrotask(() => document.dispatchEvent(new Event("visibilitychange")));
          if (mode === "paint") return super.observe(options);
        }
        disconnect() {
          if (mode === "throw in observe") throw Error("observer setup did not finish");
          super.disconnect();
        }
      };
    }});
    await page.locator("#settings:not([hidden]) #welcome-phone").waitFor({timeout:4000});
    const result = await page.evaluate(() => {
      const p = window.gateProbe;
      p.latePaint?.();
      document.dispatchEvent(new Event("visibilitychange"));
      return {delay:p.delay, fired:p.fired, cleared:p.cleared, threw:p.threw,
        boots:document.querySelectorAll('script[src="boot.js"]').length};
    });
    assert.equal(result.boots, 1);
    assert.equal(result.fired, mode === "silent");
    if (mode === "throw in constructor") assert.equal(result.threw, true);
    else {
      assert.ok(result.delay >= 800 && result.delay <= 1000);
      assert.equal(result.cleared, true);
    }
  });
}

for (const outcome of ["empty library", "provider link error", "offline", "signed out", "profile picker", "unavailable title"]) {
  test(`cold startup dismisses the splash without a focus event (${outcome})`, async t => {
    const provider = Promise.withResolvers(), title = Promise.withResolvers();
    t.after(() => { provider.resolve(); title.resolve(); });
    const page = await widgetPage(t);
    page.setDefaultTimeout(5000);
    const account = ["profile picker", "provider link error", "unavailable title"].includes(outcome);
    if (outcome !== "signed out") await seed(page, stage, account);
    await page.addInitScript(outcome => {
      HTMLElement.prototype.focus = () => {};
      if (outcome === "offline") window.webapis = {network:{isConnectedToGateway:() => false}};
      if (outcome === "unavailable title") {
        const tile = {v:1, action:"details", kind:"movie", id:"1:movie:404"};
        const request = {operation:"http://samsung.com/appcontrol/operation/eden_resume",
          data:[{key:"PAYLOAD", value:[JSON.stringify({values:JSON.stringify(tile)})]}]};
        window.tizen = {application:{getCurrentApplication:() => ({getRequestedAppControl:() => ({appControl:request})})}};
      }
    }, outcome);
    let providerReads = 0, titleReads = 0;
    await page.route(/^https?:/, async route => {
      const url = new URL(route.request().url()), pathname = decodeURIComponent(url.pathname);
      const headers = {"access-control-allow-origin":"*", "access-control-allow-headers":"*"};
      const reply = (json, status = 200) => route.fulfill({status, headers, json});
      if (route.request().method() === "OPTIONS") return reply({});
      if (url.hostname === "provider.invalid") {
        providerReads++;
        await provider.promise;
        return reply(url.searchParams.has("action") ? [] : {user_info:{auth:1, status:"Active"}});
      }
      if (pathname === "/account/v1/bootstrap") {
        const configuration = {endpoint:"https://provider.invalid", username:"synthetic", password:"fixture"};
        if (outcome === "provider link error") configuration.password = "";
        return reply({sync_version:1, account:{subject:"fixture-viewer"}, providers:[
          {id:"provider-1", kind:"xtream", display_name:"Test provider", revision:1, configuration}]});
      }
      if (pathname === "/v1/me/profiles") {
        const profiles = [{id:"default", name:"Main", is_default:true}];
        if (outcome === "profile picker") profiles.push({id:"second", name:"Alex"});
        return reply({profiles});
      }
      if (pathname === "/v1/media/1:movie:404") { titleReads++; await title.promise; }
      return reply({}, 404);
    });
    const lookup = outcome === "unavailable title" && page.waitForRequest(req =>
      decodeURIComponent(new URL(req.url()).pathname) === "/v1/media/1:movie:404");
    await page.goto(pathToFileURL(path.join(stage, "index.html")).href);
    const home = page.locator("#library-root.lib-mode-home");
    switch (outcome) {
      case "empty library":
        await home.waitFor();
        assert.equal(await page.evaluate(() => TVBrandLoader.active("startup")), true);
        provider.resolve();
        break;
      case "offline":
        await home.waitFor();
        await page.getByText("Offline — showing saved titles").waitFor();
        break;
      case "signed out":
        await page.locator("#settings:not([hidden]) #welcome-phone").waitFor();
        break;
      case "profile picker":
        await page.getByRole("heading", {name:"Who’s watching?"}).waitFor();
        await page.getByRole("button", {name:"Alex"}).waitFor();
        break;
      case "provider link error":
        await page.getByText(/This subscription could not be linked/).waitFor();
        assert.equal(await page.getByRole("button", {name:"Try again"}).count(), 0);
        break;
      case "unavailable title":
        await lookup;
        assert.equal(await page.evaluate(() => TVBrandLoader.active("hub") && document.querySelector("#shell").inert), true);
        title.resolve();
        await page.getByText("This title is unavailable.").waitFor();
        await home.waitFor();
        assert.equal(titleReads, 1);
        break;
    }
    await page.locator("#brand-loader").waitFor({state:"detached", timeout:2000});
    assert.deepEqual(await page.evaluate(() => [TVBrandLoader.active(), document.activeElement === document.body,
      document.querySelector("#shell").inert]), [false, true, false]);
    if (outcome === "empty library" || outcome === "offline") {
      assert.ok(providerReads > 0);
      assert.equal(await home.locator(".lib-card").count(), 0);
    }
    provider.resolve();
  });
}

// What the compositor needs: running animations on transform/opacity only, on the few mark boxes.
const markState = () => {
  const node = document.getElementById("brand-loader");
  const rect = node.getBoundingClientRect();
  const mark = node.querySelector(".bl-mark").getBoundingClientRect();
  const animations = document.getAnimations().map(a => ({
    name: a.animationName,
    properties: [...new Set(a.effect.getKeyframes().flatMap(k => Object.keys(k)))]
      .filter(p => !["offset", "computedOffset", "easing", "composite"].includes(p))
  }));
  return {display: getComputedStyle(node).display, rect: [rect.width, rect.height], mark: [mark.width, mark.height],
    ring: getComputedStyle(node.querySelector(".bl-mark")).borderTopColor, animations};
};

test("the first splash frame precedes the widget bundle and moves only transform and opacity", async t => {
  // A first animation frame runs before the first paint: record what that frame contains.
  const page = await open(t, "index.html", {init: () => {
    function sample() {
      const node = document.getElementById("brand-loader");
      if (!node) { requestAnimationFrame(sample); return; }
      window.firstFrame = {display:getComputedStyle(node).display, scripts:typeof window.TVBrandLoader,
        names:document.getAnimations().map(a => a.animationName).sort()};
    }
    requestAnimationFrame(sample);
  }});
  await page.waitForFunction(() => window.firstFrame);
  const first = await page.evaluate(() => window.firstFrame);
  assert.equal(first.display, "grid");
  assert.equal(first.scripts, "undefined");
  // Launch: the ring is whole at once and the light switches on; no sweep to cut short. A fast desktop
  // can reach the first view before this frame, so the exit fade may already have begun.
  assert.deepEqual(first.names.filter(name => name !== "bl-out"), ["bl-breathe", "bl-pop", "bl-wave"]);

  const bare = await open(t, "no-script.html");
  const state = await bare.evaluate(markState);
  assert.equal(state.display, "grid");
  assert.deepEqual(state.rect, [1920, 1080]);
  assert.deepEqual(state.mark, [240, 240]);
  assert.equal(state.ring, "rgb(98, 216, 176)");
  for (const {name, properties} of state.animations) {
    assert.ok(properties.every(p => p === "transform" || p === "opacity"), name + " animates " + properties);
  }
  // Nothing it draws depends on another file: no app stylesheet, no font.
  const alone = await open(t, "inline-only.html");
  assert.deepEqual(await alone.evaluate(markState), state);
});

test("a decoded texture uses the native canvas and both decode failure and high contrast keep the CSS ring", async t => {
  const page = await open(t, "index.html");
  await page.waitForFunction(() => document.documentElement.classList.contains("bl-texture"));
  const ring = await page.evaluate(() => {
    TVBrandLoader.show("quality");
    document.documentElement.classList.add("tv-high-contrast");
    return getComputedStyle(document.querySelector("#brand-loader .bl-mark")).borderTopColor;
  });
  assert.equal(ring, "rgb(255, 255, 0)");
  const rejectTexture = () => {
    const decode = HTMLImageElement.prototype.decode;
    HTMLImageElement.prototype.decode = function () {
      return this.src.endsWith("/brand-ring.webp") ? Promise.reject(new Error("fixture")) : decode.call(this);
    };
  };
  for (const init of [rejectTexture, () => { delete HTMLImageElement.prototype.decode; }]) {
    const fallback = await open(t, "index.html", {init});
    await fallback.waitForFunction(() => !!window.TVBrandLoader);
    assert.deepEqual(await fallback.evaluate(() => {
      TVBrandLoader.show("quality");
      return [document.documentElement.classList.contains("bl-texture"),
        getComputedStyle(document.querySelector("#brand-loader .bl-mark")).borderTopColor];
    }), [false, "rgb(98, 216, 176)"]);
  }
});

test("the app hands the splash to the first view: it fades out, then no animation or layer is left", async t => {
  const page = await open(t, "index.html", {init: () => {
    window.samples = [];
    const sample = () => {
      const node = document.getElementById("brand-loader");
      if (node) samples.push({t: performance.now(), display: getComputedStyle(node).display, opacity: +getComputedStyle(node).opacity});
      if (node || samples.length === 0) requestAnimationFrame(sample);
    };
    requestAnimationFrame(sample);
  }});
  // An empty device shows the welcome page, which takes focus.
  await page.getByRole("heading", {name: "Welcome to OpenIPTV"}).waitFor();
  await page.waitForFunction(() => !document.getElementById("brand-loader"));
  const samples = await page.evaluate(() => samples);
  const fading = samples.filter(s => s.display !== "none" && s.opacity < .99);
  // Only the overlay's own (already composited) opacity animates out; no box gets a new layer.
  assert.ok(fading.length >= 2, "the exit is a fade over several frames, not a cut");
  for (let i = 1; i < fading.length; i++) assert.ok(fading[i].opacity <= fading[i - 1].opacity + 1e-6);
  assert.deepEqual(await page.evaluate(() => document.getAnimations().map(a => a.animationName)), []);
  assert.equal(await page.evaluate(() => TVBrandLoader.active()), false);
});

test("a Details wait under 300 ms never shows, and a longer one fades in its breathing mark", async t => {
  const page = await open(t, "index.html");
  await page.getByRole("heading", {name: "Welcome to OpenIPTV"}).waitFor();
  await page.locator("#brand-loader").waitFor({state: "hidden"});
  const result = await page.evaluate(async () => {
    function row() {
      const node = document.createElement("div");
      node.className = "lib-notice";
      node.appendChild(document.createElement("p")).textContent = "Loading episodes…";
      document.querySelector("#settings .set-welcome").appendChild(node);
      return TVBrandLoader.wait(node);
    }
    const frames = () => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
    // A quick load: sample every frame until it is replaced at 150 ms.
    const quick = row(), seen = [];
    const start = performance.now();
    while (performance.now() - start < 150) { seen.push(+getComputedStyle(quick).opacity); await frames(); }
    quick.remove();
    // A slow one, read at fixed points of its own timeline.
    const slow = row();
    const fade = slow.getAnimations()[0];
    fade.pause();
    const at = ms => { fade.currentTime = ms; return +getComputedStyle(slow).opacity; };
    const points = [at(0), at(299), at(420), at(540)];
    fade.play();
    const breathing = slow.querySelector(".bl-light").getAnimations({subtree: true}).map(a => a.animationName);
    // A second row added later breathes in phase with the first.
    await new Promise(resolve => setTimeout(resolve, 700));
    const later = row();
    await frames();
    const phase = node => { const a = node.querySelector(".bl-light").getAnimations({subtree: true})[0]; return (a.currentTime - a.effect.getTiming().delay) % 2800; };
    const drift = Math.abs(phase(slow) - phase(later));
    later.remove();
    slow.remove();
    return {quickMax: Math.max(...seen), points, breathing, drift: Math.min(drift, 2800 - drift), left: document.getAnimations().length};
  });
  assert.equal(result.quickMax, 0);
  assert.deepEqual(result.points.map(v => Math.round(v * 100) / 100).slice(0, 2), [0, 0]);
  assert.ok(result.points[2] > 0 && result.points[2] < 1);
  assert.equal(result.points[3], 1);
  assert.deepEqual(result.breathing, ["bl-breathe"]);
  assert.ok(result.drift < 40, "rows breathe together (" + result.drift + " ms apart)");
  assert.equal(result.left, 0, "a detached row leaves nothing animating");
});

test("the draw-in leaves no seam: pure ink before, pure ring colour after, and the covers then leave", async t => {
  const context = await browser.newContext({viewport: {width: 1920, height: 1080}, deviceScaleFactor: 2});
  t.after(() => context.close());
  const page = await context.newPage();
  await page.goto(pathToFileURL(path.join(stage, "index.html")).href);
  await page.locator("#brand-loader").waitFor({state: "hidden"});
  await page.evaluate(() => TVBrandLoader.show("profile"));
  const seek = ms => page.evaluate(ms => {
    // The mark's own timeline; the overlay's fade-in is left finished.
    for (const a of document.getElementById("brand-loader").getAnimations({subtree: true})) { a.pause(); a.currentTime = a.animationName === "bl-in" ? 1000 : ms; }
  }, ms);
  // A 4-pixel-wide column through the centre, across the stroke at 12 and at 6 o'clock (the axis the
  // covers turn about), as raw device pixels.
  async function column() {
    const shot = await page.screenshot({clip: {x: 958, y: 418, width: 4, height: 244}, animations: "allow"});
    return shot;
  }
  async function pixels() {
    const buffer = await column();
    return page.evaluate(async data => {
      const img = new Image();
      img.src = "data:image/png;base64," + data;
      await img.decode();
      const canvas = Object.assign(document.createElement("canvas"), {width: img.width, height: img.height});
      const ctx = canvas.getContext("2d");
      ctx.drawImage(img, 0, 0);
      const d = ctx.getImageData(0, 0, img.width, img.height).data;
      // Rows inside the stroke at 12 (device rows 4..56) and at 6 o'clock (the last 56..4).
      const rows = [], h = img.height;
      for (const y of [...Array(48).keys()].map(i => i + 8).concat([...Array(48).keys()].map(i => h - 9 - i))) {
        for (let x = 0; x < img.width; x++) { const i = (y * img.width + x) * 4; rows.push([d[i], d[i + 1], d[i + 2]]); }
      }
      return rows;
    }, buffer.toString("base64"));
  }
  const near = (a, b) => a.every((v, i) => Math.abs(v - b[i]) <= 2);
  await seek(0);
  assert.ok((await pixels()).every(p => near(p, [8, 12, 18])), "no ring pixel shows before the draw");
  await seek(1300);
  await page.waitForFunction(() => document.getElementById("brand-loader").classList.contains("bl-drawn"));
  assert.ok((await pixels()).every(p => near(p, [98, 216, 176])), "the ring is unbroken where the covers met");
  assert.deepEqual(await page.evaluate(() => [...document.querySelectorAll("#brand-loader .bl-half")].map(n => getComputedStyle(n).display)), ["none", "none"]);
  await page.evaluate(() => TVBrandLoader.hide());
});

test("showing and leaving restyle only the splash's own boxes, not the page", async t => {
  const context = await browser.newContext({viewport: {width: 1920, height: 1080}});
  t.after(() => context.close());
  const page = await context.newPage();
  await page.goto(pathToFileURL(path.join(stage, "index.html")).href);
  await page.locator("#brand-loader").waitFor({state: "hidden"});
  const cdp = await context.newCDPSession(page);
  async function restyled(js) {
    const events = [];
    const collect = d => events.push(...d.value);
    cdp.on("Tracing.dataCollected", collect);
    const done = new Promise(resolve => cdp.once("Tracing.tracingComplete", resolve));
    await cdp.send("Tracing.start", {transferMode: "ReportEvents", traceConfig: {includedCategories: ["devtools.timeline"]}});
    await page.evaluate(js);
    await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
    await cdp.send("Tracing.end");
    await done;
    cdp.off("Tracing.dataCollected", collect);
    return Math.max(0, ...events.filter(e => e.name === "UpdateLayoutTree").map(e => e.args?.elementCount || 0));
  }
  // A [hidden] toggle anywhere restyles a large part of this page; the splash's class costs its own subtree.
  assert.ok(await restyled(() => TVBrandLoader.show("profile")) <= 10);
  await page.waitForTimeout(1500);
  assert.ok(await restyled(() => TVBrandLoader.hide()) <= 4);
  await page.locator("#brand-loader").waitFor({state: "hidden"});
});

test("a caption waits 700 ms, so quick waits stay wordless, then stays readable", async t => {
  const page = await open(t, "index.html");
  await page.locator("#brand-loader").waitFor({state: "detached"});
  const opacity = await page.evaluate(() => {
    TVBrandLoader.show("hub", "Opening title…");
    const label = document.querySelector("#brand-loader .bl-label");
    const fade = label.getAnimations()[0];
    fade.pause();
    return [0, 690, 900, 1100, 5000].map(ms => { fade.currentTime = ms; return +getComputedStyle(label).opacity; });
  });
  assert.equal(opacity[0], 0);
  assert.equal(opacity[1], 0);
  assert.ok(opacity[2] > 0 && opacity[2] < 1);
  assert.deepEqual(opacity.slice(3), [1, 1]);
});

test("reduced motion keeps a still mark whose light only breathes", async t => {
  const names = page => page.evaluate(() => {
    const node = document.getElementById("brand-loader");
    return {names: node.getAnimations({subtree: true}).map(a => a.animationName).sort(),
      halves: [...node.querySelectorAll(".bl-half")].map(n => getComputedStyle(n).display),
      wave: getComputedStyle(node.querySelector(".bl-mark"), "::before").display};
  });
  const page = await open(t, "no-script.html", {reducedMotion: "reduce"});
  assert.deepEqual(await names(page), {names: ["bl-soft"], halves: [], wave: "none"});
  // The exit is the same fade of the overlay alone; the nav mark stays still.
  await page.evaluate(() => document.getElementById("brand-loader").classList.add("bl-out"));
  assert.deepEqual((await names(page)).names, ["bl-out", "bl-soft"]);
  assert.equal(await page.evaluate(() => document.querySelector(".brand .bl-mark").getAnimations({subtree: true}).length), 0);
});

test("the nav mark is the same ring and light, painted once and never animated", async t => {
  const page = await open(t, "no-script.html");
  const nav = await page.evaluate(() => {
    const mark = document.querySelector(".brand .bl-mark");
    const light = mark.querySelector(".bl-light");
    return {animations: mark.getAnimations({subtree: true}).length, ring: getComputedStyle(mark).borderTopColor,
      light: getComputedStyle(light, "::after").backgroundColor, size: Math.round(mark.getBoundingClientRect().width * 10) / 10,
      willChange: getComputedStyle(light).willChange};
  });
  assert.deepEqual(nav, {animations: 0, ring: "rgb(98, 216, 176)", light: "rgb(217, 58, 58)", size: 81.6, willChange: "auto"});
});

test("in-player resume and buffering overlays stay compact and behind controls and menus", async t => {
  const page = await open(t, "index.html");
  await page.locator("#brand-loader").waitFor({state: "detached"});
  const metrics = await page.evaluate(() => {
    const root = document.getElementById("player-root");
    root.hidden = false;
    root.textContent = "";
    const surface = document.createElement("div");
    surface.className = "tvp-surface";
    root.appendChild(surface);
    const cover = document.createElement("div");
    cover.className = "tvp-resume-cover";
    cover.textContent = "Resuming…";
    surface.appendChild(cover);
    TVBrandLoader.adorn(cover);
    const panel = document.createElement("div");
    panel.className = "tvp-panel";
    panel.textContent = "Controls";
    root.appendChild(panel);
    const menu = document.createElement("div");
    menu.className = "tvp-menu";
    menu.textContent = "Menu";
    root.appendChild(menu);
    const stall = document.createElement("p");
    stall.className = "tvp-stall";
    stall.textContent = "Buffering…";
    root.appendChild(stall);
    const markRect = cover.querySelector(".bl-mark").getBoundingClientRect();
    const stallRect = stall.getBoundingClientRect();
    const result = {
      markW: Math.round(markRect.width),
      markH: Math.round(markRect.height),
      surfaceZ: Number(getComputedStyle(surface).zIndex),
      panelZ: Number(getComputedStyle(panel).zIndex),
      menuZ: Number(getComputedStyle(menu).zIndex),
      stallW: Math.round(stallRect.width),
      stallH: Math.round(stallRect.height),
      stallRingW: Math.round(parseFloat(getComputedStyle(stall, "::before").width))
    };
    root.setAttribute("data-mini", "");
    result.hiddenInMini = [
      getComputedStyle(cover).display,
      getComputedStyle(stall).display
    ];
    root.removeAttribute("data-mini");
    root.hidden = true;
    root.textContent = "";
    return result;
  });
  assert.equal(metrics.markW, 72);
  assert.equal(metrics.markH, 72);
  assert.ok(metrics.surfaceZ < metrics.panelZ && metrics.panelZ < metrics.menuZ,
    `expected surface (${metrics.surfaceZ}) < panel (${metrics.panelZ}) < menu (${metrics.menuZ})`);
  assert.ok(metrics.stallW < 400 && metrics.stallH < 80, `unexpected stall size ${metrics.stallW}x${metrics.stallH}`);
  assert.ok(metrics.stallRingW >= 16 && metrics.stallRingW <= 32, `unexpected stall ring width ${metrics.stallRingW}`);
  assert.deepEqual(metrics.hiddenInMini, ["none", "none"]);
});
