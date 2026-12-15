// Menu opens, steps and entries use the same rAF + posted-task paint proxy as J1–J13.
// Hold samples use CDP input on a host clock, so a slow renderer cannot slow the sender.
const assert = require("node:assert/strict");
const {performance} = require("node:perf_hooks");
const {setTimeout: delay} = require("node:timers/promises");

async function hold(page, routes, hz) {
  const cdp = await page.context().newCDPSession(page);
  const interval = 1000 / hz;
  const count = Math.min(6, routes.length - 1);
  // Collect every focus move and the first rendering opportunity that shows it.
  await page.evaluate(() => {
    window.menuHold = {moves:[], pressed:0, afterRelease:0};
    function pressed(e) {
      if (e.key !== "ArrowDown") return;
      if (e.type === "keyup") menuHold.released = true;
      else menuHold.pressed++;
    }
    function moved(e) {
      const sample = {route:e.target.dataset.route, index:menuHold.pressed};
      menuHold.moves.push(sample);
      if (menuHold.released) menuHold.afterRelease++;
      requestAnimationFrame(() => {
        sample.frame = performance.now();
        sample.visible = document.activeElement === e.target;
      });
    }
    window.addEventListener("keydown", pressed, true);
    window.addEventListener("keyup", pressed, true);
    window.addEventListener("focusin", moved, true);
    menuHold.stop = () => {
      window.removeEventListener("keydown", pressed, true);
      window.removeEventListener("keyup", pressed, true);
      window.removeEventListener("focusin", moved, true);
    };
  });
  try {
    // CDP timestamps are wall-clock seconds. Preserve each scheduled press time even
    // when the renderer has not returned from the preceding dispatch.
    const origin = await page.evaluate(() => performance.timeOrigin);
    const start = performance.now() + 30;
    const epoch = performance.timeOrigin + start;
    await Promise.all(Array.from({length:count + 1}, async (_, i) => {
      const due = start + i * interval;
      await delay(Math.max(0, due - performance.now()));
      return cdp.send("Input.dispatchKeyEvent", {type:i === count ? "keyUp" : "rawKeyDown",
        key:"ArrowDown", code:"ArrowDown", windowsVirtualKeyCode:40, autoRepeat:i > 0 && i < count,
        timestamp:(epoch + i * interval) / 1000});
    }));
    await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
    const result = await page.evaluate(() => {
      menuHold.stop();
      return {moves:menuHold.moves, pressed:menuHold.pressed, afterRelease:menuHold.afterRelease};
    });
    assert.equal(result.pressed,count);
    assert.deepEqual(result.moves.map(m => m.route),routes.slice(1,count+1));
    assert.deepEqual(result.moves.map(m => m.index),Array.from({length:count}, (_,i) => i+1));
    assert.ok(result.moves.every(m => Number.isFinite(m.frame)), "Every held move reached a frame");
    const frames = result.moves.map((m,i) => Math.round((origin + m.frame - epoch - i * interval)*10)/10);
    return {hz, count, frames, missedFrames:result.moves.filter(m => !m.visible).length, afterRelease:result.afterRelease};
  } finally { await cdp.detach(); }
}

async function menu(s) {
  const routes = await s.page.locator("#navigation button:not([hidden])").evaluateAll(ns => ns.map(n => n.dataset.route));
  const open = [], step = [], entry = [], held = [];
  for (const [route, ready] of [["search",".lib-key:focus"],["movie",".lib-type-movie .lib-card"],["settings",".set-entry:focus"]]) {
    await s.setupRoute("home");
    open.push((await s.key("Left",{ready:'[data-route="home"]:focus'})).responseMs);
    for (const target of routes.slice(1,routes.indexOf(route)+1)) {
      const v = await s.key("Down",{ready:'[data-route="' + target + '"]:focus'});
      step.push({route:target,ms:v.responseMs});
    }
    entry.push({route,ms:(await s.key("OK",{ready})).responseMs});
  }
  for (const hz of [10,15]) {
    await s.setupRoute("home");
    await s.key("Left",{ready:'[data-route="home"]:focus'});
    held.push(await hold(s.page,routes,hz));
  }
  return {open,step,entry,held};
}
module.exports = {menu};
