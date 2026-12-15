const assert = require("node:assert/strict");

const lib = key => '[data-lib-key="' + key + '"]';
const full = "#player-root:not([data-preview]):not([hidden])";
const preview = "#player-root[data-preview]:not([hidden])";
const movies = ".lib-type-movie .lib-card";
const live = ".lib-type-live .lib-card";
const details = ".lib-type-detail [data-lib-key=play]";
const targets = {home:".lib-type-home .lib-card", live, movie:movies, series:".lib-type-series .lib-card",
  search:".lib-search-page .lib-key", guide:".gg-grid", settings:".set-entry"};
const viewKey = (s, key, ready, options) => s.key(key, {ready, transition:true, ...options});
async function repeat(s, key, count) { for (let i=0; i<count; i++) await s.key(key); }
async function expectFocus(s, key) { assert.equal((await s.state()).focus, key); }
async function untilFocus(s, key, target, limit = 12) {
  for (let i=0; i<limit && (await s.state()).focus !== target; i++) await s.key(key);
  await expectFocus(s, target);
}
async function menu(s, route) {
  const distance = await s.page.evaluate(route => {
    const buttons = [...document.querySelectorAll("#navigation button:not([hidden])")];
    const start = buttons.indexOf(document.activeElement), end = buttons.findIndex(n => n.dataset.route === route);
    if (start < 0 || end < 0) throw Error("Expected focus in navigation");
    return end-start;
  },route);
  await repeat(s,distance < 0 ? "Up" : "Down",Math.abs(distance));
  await expectFocus(s, route);
  await viewKey(s,"OK", targets[route] || ".sports-row");
}
// The first Return dismisses visible playback controls. Count both physical
// presses and verify that dismissing the bar stays on the playing title.
async function leaveTitle(s, ready) {
  const before = await s.state();
  if (before.panel) {
    await s.key("Back");
    const cleared = await s.state();
    assert.equal(cleared.view, "player");
    assert.equal(cleared.decoder, before.decoder);
    assert.equal(cleared.panel, false);
  }
  await viewKey(s, "Back", ready);
}
async function liveStart(s) { await s.setupLive(); await s.begin(); }
async function guideFromPlayer(s) {
  await s.key("Right"); // reveal controls, focus Channels
  await untilFocus(s,"Right","Guide");
  await viewKey(s,"OK",".gg-airing");
}
async function previewMenu(s) {
  await viewKey(s,"Back",live);
  await untilFocus(s,"Left","live");
}
// A channel kept in a corner window or chip comes back full screen with one CH+ press and no
// re-tune. Builds without one return through Home's recent-channel card.
const corner = "#player-root[data-mini]:not([hidden]),#player-root[data-background]:not([hidden])";
async function returnToPlayback(s) {
  if (!await s.visible(corner)) return false;
  await viewKey(s,"CH+",full);
  return true;
}
// Builds whose live Back returns to the launching page (Home) instead of the Live directory
// style a corner window with the tv-mini class. Read once, without a key press.
const keepsOrigin = s => s.page.evaluate(() => {
  const html = document.documentElement, had = html.classList.contains("tv-mini");
  html.classList.add("tv-mini");
  const transparent = getComputedStyle(document.body).backgroundColor === "rgba(0, 0, 0, 0)";
  if (!had) html.classList.remove("tv-mini");
  return transparent;
});
async function recent(s) {
  await viewKey(s,"Back",'[data-lib-key="home-recent/live:1"]');
  await expectFocus(s,"home-recent/live:1");
  await viewKey(s,"OK",full,{tune:"1"});
}
async function listQuality(s, selector) {
  const labels = await s.page.locator(selector).allInnerTexts();
  assert.ok(labels.length > 1, "a real choice of copies");
  s.lists.push({labels, labelled:labels.filter(label => /(?:\b(?:SD|HD|FHD|UHD|4K|\d{3,4}p)\b|\d+×\d+)/i.test(label)).length});
}
// Dwell starts on the selecting key. The decoder's paint observer timestamps
// the on-screen quality badge independently, including while the strip is up.
async function sampleQuality(s, id, selecting, presses) {
  return s.page.evaluate(async ({id,at,presses}) => {
    const deadline = at+2000;
    for (;;) {
      if (navDecoder.id !== id) throw Error("Lost the sampled channel " + id);
      const event = navDecoder.events.find(e => e.type === "quality" && e.id === id && e.at >= at);
      const hit = event && event.at <= deadline;
      if (hit || performance.now() >= deadline) {
        const dims = hit && /(\d+)×(\d+)/.exec(event.label);
        return {id, selectAt:at, presses, dwellMs:hit ? Math.round((event.at-at)*10)/10 : 2000,
          visibleWithin2s:!!hit, visibleBeforeBannerHid:!!(event && event.onTuneBanner),
          firstFrameToQualityMs:hit ? event.frameMs : null, label:hit ? event.label : null,
          pixels:dims ? Number(dims[1])*Number(dims[2]) : null};
      }
      await new Promise(requestAnimationFrame);
    }
  },{id,at:selecting.at,presses});
}
// Older widgets showed exact dimensions. Rank only what the viewer can read,
// without inventing pixel counts for today's coarser quality badges.
function rankSamples(samples) {
  const tiers = ["SD","HD","Full HD","4K"];
  const value = sample => sample.pixels ?? tiers.indexOf(sample.label);
  return samples.filter(sample => sample.visibleWithin2s).sort((a,b) => value(b)-value(a));
}
async function strip(s) {
  if (!await s.visible(".tvp-strip")) await s.key("Down",{ready:".tvp-strip-list:focus"});
}
async function stripPick(s, id, direction) {
  await strip(s);
  // Verify identity against the visible channel number, including recycled rows.
  for (let moves=0; moves<24; moves++) {
    const label = await s.page.locator('.tvp-strip-row[aria-selected="true"] strong').innerText();
    if (label.trim().split(/\s+/)[0] === id) return s.key("OK",{tune:id});
    await s.key(direction);
  }
  throw Error("Strip did not reach channel " + id);
}
async function recentStrip(s) {
  await strip(s);
  for (let i=0; i<3; i++) {
    if (await s.visible('.tvp-strip-list[aria-label="Recent"]')) return;
    await s.key("Left");
  }
  throw Error("Recent channel list unavailable");
}
async function watchPastBanner(s) {
  // No press is needed to dismiss the four-second tune banner.
  await s.page.locator(".tvp-panel").waitFor({state:"hidden",timeout:7000});
}
const journeys = {
  async J1(s, variant) {
    await liveStart(s);
    const picked = variant === "J1-picked", samples = [];
    for (const id of picked ? ["3","6","9"] : ["2","3","4"]) {
      const start = s.steps.length;
      const selecting = picked ? await stripPick(s,id,"Down") : await s.key("CH+",{tune:id});
      samples.push(await sampleQuality(s,id,selecting,s.steps.length-start));
    }
    const ranked = rankSamples(samples);
    const winner = ranked[0]?.id || samples.at(-1).id;
    if (!ranked.length) s.notes.push("No measured label within the dwell cap; kept the last sampled channel.");
    const settle = s.steps.length;
    if ((await s.state()).decoder !== winner) {
      if (picked) { await recentStrip(s); await stripPick(s,winner,"Down"); }
      else {
        for (let n=Number(samples.at(-1).id)-1; n>=Number(winner); n--) await s.key("CH-",{tune:String(n)});
      }
    }
    if (await s.visible(".tvp-strip")) await s.page.locator(".tvp-strip").waitFor({state:"hidden"});
    s.parts.samples = samples;
    s.parts.winner = winner;
    s.parts.settlePresses = s.steps.length-settle;
    assert.equal((await s.state()).decoder,winner);
    assert.ok(s.steps.every(step => step.view === "player"));
  },
  async J2(s) {
    await liveStart(s);
    const samples = [];
    for (const id of ["11","12"]) {
      const start = s.steps.length;
      // Back returns to the copy list that started the previous copy when the app keeps that
      // origin; otherwise open the channel's options in the directory.
      await viewKey(s,"Back",live + ',[data-lib-key^="copy/"]');
      if ((await s.state()).view !== "choices") {
        if (await s.visible('[data-lib-key^="options/live:"]')) {
          await s.key("Right"); // Older builds have a separate options button.
          await viewKey(s,"OK",lib("copy/1"));
        } else {
          await viewKey(s,"Hold OK",lib("copy/1"));
        }
      }
      await listQuality(s,'[data-lib-key^="copy/"]');
      await untilFocus(s,"Down","copy/" + id);
      const selecting = await s.key("OK",{tune:id});
      if (await s.visible(preview)) await viewKey(s,"OK",full);
      samples.push(await sampleQuality(s,id,selecting,s.steps.length-start));
      s.parts["copy" + id] = s.steps.length-start;
    }
    const ranked = rankSamples(samples);
    if (ranked.length) assert.equal((await s.state()).decoder,ranked[0].id);
    s.parts.samples = samples;
    if (s.steps.some(step => step.view !== "player")) s.notes.push("Fullscreen copy selection unavailable; used directory options and expanded each preview.");
  },
  async J3(s, variant) {
    await s.setupLive();
    if (variant === "J3-far") {
      await stripPick(s,"14","Down"); // precondition: A → distant B, with no intervening tunes
      await s.page.locator(".tvp-strip").waitFor({state:"hidden"});
      await watchPastBanner(s);
      s.parts.entry = {a:"1",b:"14",lineupLength:24, via:"Current lineup strip"};
      await s.begin();
      await recentStrip(s);
      await stripPick(s,"1","Down");
      // Give the strip its ordinary dismissal so the return ends watching A.
      await s.page.locator(".tvp-strip").waitFor({state:"hidden"});
      s.notes.push("Recent returns directly to A. Traversing the shorter rocker direction would take 11 zaps.");
    } else {
      await s.key("CH+",{tune:"2"});
      await s.begin();
      await s.key("CH-",{tune:"1"});
      s.notes.push("PRE-CH is absent; CH− returns to A after the stipulated adjacent zap.");
    }
    assert.equal((await s.state()).decoder,"1");
  },
  async J4(s) {
    await liveStart(s);
    await previewMenu(s); await menu(s,"settings");
    await untilFocus(s,"Down","home"); await s.key("Right");
    await expectFocus(s,"home-arrange");
    s.parts.toSetting = s.steps.length;
    const previous = (await s.state()).selection;
    await s.key("OK");
    assert.notEqual((await s.state()).selection,previous);
    const start = s.steps.length;
    if (!await returnToPlayback(s)) {
      await s.key("Left"); await s.key("Back");
      await viewKey(s,"Back",lib("home-recent/live:1") + "," + live);
      if ((await s.state()).view === "live") {
        // Settings can now return to the directory that opened it.
        if ((await s.state()).focus.startsWith("category/")) await s.key("Right");
        await expectFocus(s,"browse/live:1");
      } else await expectFocus(s,"home-recent/live:1");
      await viewKey(s,"OK",full,{tune:"1"});
    }
    s.parts.backToStream = s.steps.length-start;
  },
  async J5(s) {
    await liveStart(s);
    await previewMenu(s); await menu(s,"movie");
    s.parts.toBrowse = s.steps.length;
    await untilFocus(s,"Right","browse/movie:1",1);
    await s.key("Right"); await expectFocus(s,"browse/movie:2");
    await s.key("Back");
    const browsing = s.steps.length;
    if (!await returnToPlayback(s)) await recent(s);
    s.parts.excludingBrowse = s.steps.length - (browsing-s.parts.toBrowse);
  },
  async J6(s, variant) {
    if (variant === "late Guide mount") {
      await s.setupRoute("live");
      // Gate module readiness only. The widget owns loading, focus and mount.
      await s.page.evaluate(() => {
        const load = TVStartup.guideGrid;
        const gate = new Promise(resolve => { window.releaseGuide = resolve; });
        TVStartup.guideGrid = async () => { await gate; return load(); };
      });
      await s.begin();
      await untilFocus(s,"Up","category/@guide");
      await s.key("OK",{ready:".lib-type-guideGrid"});
      const left = await s.key("Left",{ready:"#navigation button:focus"});
      await s.page.evaluate(() => releaseGuide());
      await s.page.locator(".gg-airing").first().waitFor();
      const after = await s.checkpoint();
      s.parts.lateGuide = {requested:left.to, afterMount:after.focus};
      if (after.focus !== left.to) left.focusLoss = "stolen after Guide mount";
      return;
    }
    await liveStart(s);
    const origin = await s.checkpoint();
    await guideFromPlayer(s);
    if (variant === "same channel") {
      await viewKey(s,"Back",full);
      assert.equal((await s.state()).decoder,origin.decoder);
      await s.checkReturn("Guide → original player",origin);
      return;
    }
    await s.key("Down");
    const selected = await s.checkpoint();
    await viewKey(s,"OK",full,{tune:"2"});
    await watchPastBanner(s);
    await viewKey(s,"Back",".gg-grid:focus,.lib-type-live .lib-card:focus");
    await s.checkReturn("tuned channel → Guide cell",selected);
    s.parts.firstBackLanding = (await s.state()).view;
    if ((await s.state()).view !== "guideGrid") {
      await viewKey(s,"OK",full); // expand the tuned row
      await untilFocus(s,"Right","Guide"); await viewKey(s,"OK",".gg-airing");
    }
    assert.match((await s.checkpoint()).cursor,/Bulletin 2/);
  },
  async J7(s) {
    await s.setupRoute("series"); await s.begin();
    if (!String((await s.state()).focus).startsWith("browse/")) await s.key("Right");   // F9 may already land on the first title
    await viewKey(s,"OK",lib("seasons"));
    await untilFocus(s,"Down","seasons"); await viewKey(s,"OK",lib("choice/1"));
    await untilFocus(s,"Down","choice/3"); await viewKey(s,"OK",lib("episode/305"));
    await untilFocus(s,"Down","episode/305");
    const origin = await s.checkpoint();
    await viewKey(s,"OK",full,{tune:"305"}); await leaveTitle(s,lib("episode/305"));
    await s.checkReturn("player → season 3 episode 5",origin);
    await untilFocus(s,"Down","episode/305");
    await viewKey(s,"OK",full,{tune:"305"}); await s.key("Down");
    if (await s.page.locator(".tvp-resumed:focus").count()) await s.key("Down");
    await untilFocus(s,"Right","Episodes");
    await viewKey(s,"OK",".tvp-menu button:focus"); await s.key("Down");
    await viewKey(s,"OK",full,{tune:"306"});
  },
  async J8(s, variant) {
    await s.setupRoute("movie");
    if (variant === "provider sort + held Back") {
      await s.page.locator(lib("browse/movie:1")).waitFor();
      await s.begin();
      await untilFocus(s,"Right","browse/movie:6"); await s.key("Up"); await expectFocus(s,"sort");
      await viewKey(s,"OK",lib("choice/provider")); await untilFocus(s,"Down","choice/title");
      await viewKey(s,"OK",movies);
      assert.match(await s.page.locator(lib("sort")).innerText(),/A–Z/);
      s.parts.afterSort = (await s.state()).focus;
      if (s.parts.afterSort === "BODY") {
        await s.key("Right"); await s.key("Right"); // sidebar → category column
        await untilFocus(s,"Down","category/1"); await viewKey(s,"OK",movies + ":focus");
      } else if (s.parts.afterSort === "sort") await s.key("Down");
      assert.match((await s.state()).focus,/^browse\/movie:/);
      await viewKey(s,"OK",details);
      const held = await viewKey(s,"Back",movies + ":focus",{holdBack:true});
      s.parts.heldBack = held.hold;
      return;
    }
    await s.page.locator(lib("category/@genre:drama")).waitFor();
    await s.begin();
    await untilFocus(s,"Down","category/@genre:drama"); await viewKey(s,"OK",movies + ":focus");
    if (variant === "second catalog page") {
      await untilFocus(s,"Down","browse/movie:61");
      const origin = await s.checkpoint();
      await viewKey(s,"OK",details); await viewKey(s,"Back",movies + ":focus");
      await s.checkReturn("Details → second page movie 61",origin);
      if (!(await s.state()).focus.startsWith("browse/movie:")) throw Error("Lost the movie grid");
      await untilFocus(s,"Down","browse/movie:61");
      return;
    }
    await repeat(s,"Down",3);
    const origin = await s.checkpoint();
    assert.equal(origin.focus,"browse/movie:19"); // six columns at 1920
    await viewKey(s,"OK",lib("versions")); await untilFocus(s,"Right","versions");
    const detail = await s.checkpoint();
    await viewKey(s,"OK",".lib-sheet-row:focus");
    await listQuality(s,".lib-sheet-row");
    await expectFocus(s,"version/movie:1019");
    await viewKey(s,"OK",full,{tune:"1019"}); await leaveTitle(s,lib("versions"));
    await s.checkReturn("alternate movie → Details",detail);
    await viewKey(s,"Back",movies + ":focus"); await s.checkReturn("Details → row 4",origin);
  },
  async J9(s, variant) {
    await s.setupRoute("search"); await s.begin();
    if (variant === "recent query") await untilFocus(s,"Right","recent/0");
    else { await repeat(s,"Down",3); await repeat(s,"Right",2); await expectFocus(s,"key/x"); }
    await s.key("OK",{ready:lib("results-movie/movie:1")});
    if ((await s.state()).focus?.startsWith("filter/")) await s.key("Down");
    await untilFocus(s,"Right","results-movie/movie:6");
    const origin = await s.checkpoint();
    assert.equal(origin.query,"x");
    await viewKey(s,"OK",details);
    const title = await s.checkpoint();
    await viewKey(s,"OK",full,{tune:"1006"});
    await leaveTitle(s,details);
    await s.checkReturn("player → searched movie",title);
    await viewKey(s,"Back",".lib-results .lib-card");
    s.parts.returnPresses = 1;
    await s.checkReturn("Details → query x, result 6",origin);
  },
  async J10(s) {
    await s.page.locator(lib("home-profile-watch_again/movie:32")).waitFor();
    await s.page.locator(".lib-type-home .lib-card:focus").waitFor();
    await s.begin(); await repeat(s,"Down",3); await repeat(s,"Right",6);
    const origin = await s.checkpoint();
    const target = await s.page.locator(".lib-shelf").nth(3).locator(".lib-track .lib-card").nth(6).getAttribute("data-lib-key");
    assert.equal(origin.focus,target);
    await viewKey(s,"OK",details); await viewKey(s,"Back",".lib-type-home .lib-card:focus");
    s.parts.returnPresses = 1;
    await s.checkReturn("Details → rail 4 card 7",origin);
    await untilFocus(s,"Left","home"); await s.key("Right");
    await s.checkReturn("sidebar → rail 4 card 7",origin);
    await untilFocus(s,"Right",target);
  },
  async J11(s, variant) {
    const [source,dest] = variant.split(" → ");
    if (source === "player") await s.setupLive();
    else if (source === "detail") {
      await s.setupRoute("movie"); await s.clickSetup(lib("browse/movie:1"));
      await s.page.locator(details + ":focus").waitFor();
    } else await s.setupRoute("settings");
    await s.begin();
    if (source === "player" && dest === "guide") await guideFromPlayer(s);
    else if (source === "player" && dest === "live") await viewKey(s,"Back",live);
    else if (source === "detail" && dest === "movie") await viewKey(s,"Back",movies);
    else if (source === "settings" && dest === "settings") { /* already at destination */ }
    else {
      if (source === "player") {
        await viewKey(s,"Back",live); await s.key("Left");
        if (dest === "home") await s.key("Back"); // close preview in the category column
        else await s.key("Left");
      } else await s.key("Left"); // active route in the sidebar
      if (dest === "home") {
        await viewKey(s,"Back",source === "detail" ? targets.home + "," + movies + ":focus" : targets.home);
        if ((await s.state()).view === "movie") {
          // Sidebar Back pops the nested Details frame before leaving Movies.
          await s.key("Back");
          await viewKey(s,"Back",targets.home);
        }
      }
      else {
        if (source === "settings" && dest === "live" && await keepsOrigin(s)) {
          // Playing Home's first channel no longer lands in Live TV on Back: use the menu.
          await viewKey(s,"Back",targets.home); await s.key("Left"); await menu(s,"live");
        } else if (source === "settings" && ["live","guide"].includes(dest)) {
          await viewKey(s,"Back",targets.home);
          await viewKey(s,"PlayPause",full,{tune:"1"}); // first Home rail is Live
          if (dest === "guide") await guideFromPlayer(s);
          else { await watchPastBanner(s); await viewKey(s,"Back",live); }
        } else {
          if (source === "settings" && dest === "search") { await viewKey(s,"Back",targets.home); await s.key("Left"); }
          await menu(s,dest === "guide" ? "live" : dest);
          if (dest === "guide") { await untilFocus(s,"Up","category/@guide"); await viewKey(s,"OK",".gg-airing"); }
        }
      }
    }
    assert.ok(await s.visible(targets[dest]),"destination " + dest);
    assert.equal((await s.state()).view,dest === "guide" ? "guideGrid" : dest);
  },
  async J12(s, variant) {
    const [mode, source] = variant.split(" ");
    if (source === "playback") await s.setupLive();
    else {
      await s.setupRoute("movie"); await untilFocus(s,"Right","browse/movie:1",1); await repeat(s,"Down",3);
      await expectFocus(s,"browse/movie:19");
    }
    const origin = await s.checkpoint();
    await s.begin();
    // Chromium headless has no Smart Hub. Send the widget's actual visibility
    // event, preserve browser storage, and optionally replace the document.
    await s.page.evaluate(() => {
      Object.defineProperty(document,"visibilityState",{configurable:true,value:"hidden"});
      Object.defineProperty(document,"hidden",{configurable:true,value:true});
      document.dispatchEvent(new Event("visibilitychange"));
    });
    if (mode === "relaunch") {
      await s.collect();
      await s.page.reload();
      await s.begin(true); // include automatic startup opens in the new document
    } else await s.page.evaluate(() => { delete document.visibilityState; delete document.hidden; document.dispatchEvent(new Event("visibilitychange")); });
    await s.page.locator("#library-root .lib-card:focus,#player-root:focus,[data-lib-key^='category/']:focus").first().waitFor();
    await s.checkReturn(variant,origin);
    const resume = s.steps.length;
    if (source === "playback" && (await s.state()).decoder !== origin.decoder) {
      // Cold restore can offer Resume. On warm return the tuned live row is selected.
      if (await s.visible("#resume-live")) await viewKey(s,"PlayPause",full,{tune:"1"});
      else {
        if ((await s.state()).focus !== "browse/live:1") await s.key("Right");
        await expectFocus(s,"browse/live:1"); await viewKey(s,"OK",full,{tune:"1"});
      }
    }
    if (source === "playback") {
      s.parts.resumePresses = s.steps.length - resume;
      assert.equal((await s.state()).decoder,origin.decoder);
    }
  },
  async J13(s) {
    await s.setupRoute("sports");
    await s.page.locator(lib("sports-fixture/match-1") + ":focus").waitFor();
    await s.begin();
    await viewKey(s,"OK",lib("sports-channel-1:live:9"));
    const origin = await s.checkpoint();
    await viewKey(s,"OK",full,{tune:"9"});
    const start = s.steps.length;
    await watchPastBanner(s);
    await viewKey(s,"Back",live + "," + lib("sports-channel-1:live:9") + ":focus");
    await s.checkReturn("player → linked sports fixture",origin);
    if ((await s.state()).view !== "sportEvent") {
      await untilFocus(s,"Left","live"); await menu(s,"sports"); await viewKey(s,"OK",lib("sports-channel-1:live:9"));
    }
    await expectFocus(s,"sports-channel-1:live:9");
    s.parts.returnPresses = s.steps.length-start;
  }
};
const variants = {J1:["J1-picked","J1-adjacent"], J3:["J3-far","J3-adjacent"], J6:["tune another","same channel","late Guide mount"],
  J8:["row four + Versions","second catalog page","provider sort + held Back"], J9:["keypad","recent query"],
  J11:["player","detail","settings"].flatMap(from => Object.keys(targets).map(to => from + " → " + to)),
  J12:["suspend browse","relaunch browse","suspend playback","relaunch playback"]};
const signed = new Set(["J2","J8","J9","J10","J13"]);
module.exports = {journeys, variants, signed};
