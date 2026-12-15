const {before, after, test} = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs"), path = require("node:path"), os = require("node:os");
const http = require("node:http");
const {execFileSync} = require("node:child_process");
const {pathToFileURL} = require("node:url");
const {chromium} = require("playwright");
const {measure} = require("../bench/tv-artwork.cjs");

const stage = fs.mkdtempSync(path.join(os.tmpdir(), "openiptv-artwork-"));
let browser, server, origin, jpeg, reads = 0;
before(async () => {
  execFileSync("python3", [path.join(__dirname, "../prepare.py"), stage, "--fixture-services"]);
  browser = await chromium.launch({args:["--enable-unsafe-swiftshader"]});
  const page = await browser.newPage();
  const encoded = await page.evaluate(() => {
    const c = document.createElement("canvas");
    c.width = 120; c.height = 180;
    const ctx = c.getContext("2d");
    ctx.fillStyle = "red"; ctx.fillRect(0,0,120,90);
    ctx.fillStyle = "blue"; ctx.fillRect(0,90,120,90);
    return c.toDataURL("image/jpeg", .9).split(",")[1];
  });
  jpeg = Buffer.from(encoded,"base64");
  await page.close();
  server = http.createServer((req,res) => {
    reads++;
    if (req.url !== "/opaque") res.setHeader("access-control-allow-origin","*");
    if (req.url === "/large") { res.writeHead(200, {"content-type":"image/jpeg"}); res.end(Buffer.alloc(512*1024+1)); return; }
    res.writeHead(200, {"content-type":"image/jpeg", "cache-control":"no-store"});
    if (req.url === "/delayed") setTimeout(() => res.end(jpeg),250);
    else res.end(jpeg);
  });
  await new Promise(resolve => server.listen(0,"127.0.0.1",resolve));
  origin = "http://127.0.0.1:" + server.address().port;
});
after(async () => {
  if (server) { server.closeAllConnections(); await new Promise(resolve => server.close(resolve)); }
  await browser?.close();
  fs.rmSync(stage,{recursive:true,force:true});
});
async function setup(t) {
  const page = await browser.newPage({viewport:{width:1920,height:1080}});
  t.after(() => page.close());
  await page.context().route(/^https?:/, route => route.request().url().startsWith(origin + "/") ? route.continue() : route.abort());
  await page.goto(pathToFileURL(path.join(stage,"index.html")).href);
  await page.waitForFunction(() => !!window.TVArtwork);
  return page;
}
test("the packaged file-origin Home presents the same synthetic JPEG/WebP rail through A, B and C", async t => {
  const page = await setup(t);
  for (const mode of ["A","B","C"]) {
    const result = await page.evaluate(measure,{mode,seconds:.7});
    assert.equal(result.mode,mode);
    assert.ok(result.moves > 1 && result.frameMs.count > 0 && result.firstVisibleArtMs > 0);
    assert.deepEqual(result.afterDestroy, {bytes:0,resident:0,worker:false});
    if (mode === "A") assert.ok(result.nativeImages > 0);
    else {
      assert.equal(result.nativeImages,0);
      assert.equal(result.fallbacks,0);
      assert.ok(result.presented > 0 && result.decode.count > 0 && result.highWater <= result.limit);
      assert.equal(result.upload.count > 0, mode === "C");
    }
  }
  assert.equal(await page.evaluate(() => localStorage.getItem("openiptv.artwork")),null);
});

// Use real CORS HTTP from a file-origin Blob worker, deterministic card bindings
// and the production lifecycle/scheduler. Nothing is read outside loopback.
async function controller(page, mode = "B") {
  await page.evaluate(({mode,origin}) => {
    localStorage.setItem("openiptv.artwork",mode);
    const root = document.createElement("main");
    root.style.cssText = "position:fixed;inset:0;z-index:9999;background:black";
    root.className = "lib-mode-home"; document.body.append(root);
    const clip = document.createElement("div"), track = document.createElement("div");
    clip.className = "lib-rail-body"; track.className = "lib-track";
    track.dataset.scroll = "x"; track.dataset.scrollMode = "transform"; clip.append(track); root.append(clip);
    let current = true, playing = false, platformWarning;
    window.tizen = {systeminfo:{addPropertyValueChangeListener(k,fn) { platformWarning=fn; return 1; },removePropertyValueChangeListener(){}}};
    const art = TVArtwork.create(root, () => playing, () => current, () => false);
    const pressure = TVMemory.watch(root, () => {}, art.sleep);
    function card(id, url) {
      const node = document.createElement("button"), cover = document.createElement("div"), img = new Image();
      node.className = "lib-card lib-card-poster";
      node.tvItem = {id,kind:"movie"}; node.dataset.libKey = id;
      node.style.cssText = "flex:none;width:120px";
      node.setAttribute("aria-label","Title " + id);
      cover.className = "lib-art lib-art-movie";
      img.dataset.poster = origin + url;
      img.alt = ""; img.onload = () => img.classList.add("is-loaded");
      node.tvPoster=img; cover.append(img); node.append(cover); return node;
    }
    function view(cards) { art.setWindow(track,cards,120,cards.length); }
    window.lab = {root, track, card, art, view, stats:art.stats, warning:() => platformWarning({status:"WARNING"}),
      viewer:v => {current=v;}, playing:v => {playing=v;}, close:() => {pressure.close(); art.close(); root.remove();}};
  },{mode,origin});
}
test("bounded reads share a decode, preserve a rebound card, cancel on pressure and reject a stale viewer", async t => {
  const page = await setup(t);
  await controller(page);
  const before = reads;
  await page.evaluate(() => {
    const a = lab.card("a","/art"), b = lab.card("b","/art");
    lab.track.append(a,b); lab.view([a,b]);
  });
  await page.waitForFunction(() => lab.stats().resident === 2);
  assert.equal(reads-before,1);
  assert.equal(await page.evaluate(() => lab.stats().decode.length),1);
  await page.evaluate(() => {
    const old = lab.track.firstChild, sink = old.querySelector("canvas");
    TVStartup.reconcileTrack(lab.track,[{id:"a",kind:"movie",year:2024},{id:"b",kind:"movie"}],
      row => lab.card(row.id,"/art"), () => {});
    if (lab.track.firstChild === old || lab.track.firstChild.querySelector("canvas") !== sink) throw Error("Lost a reusable bitmap");
    lab.view([...lab.track.children]);
    lab.warning();
  });
  assert.deepEqual(await page.evaluate(() => [lab.stats().bytes,lab.stats().worker,lab.root.querySelectorAll("canvas").length]),[0,false,0]);
  await page.evaluate(() => {
    lab.art.reset();
    const node = lab.card("late","/delayed"); lab.track.replaceChildren(node);
    lab.view([node]); node.focus();
  });
  await page.waitForFunction(() => lab.stats().reads === 1);
  await page.evaluate(() => lab.viewer(false));
  await page.waitForFunction(() => lab.stats().reads === 0);
  assert.equal(await page.evaluate(() => lab.stats().resident),0);
  await page.evaluate(() => { lab.viewer(true); lab.track.firstChild.dispatchEvent(new Event("keyup",{bubbles:true})); });
  await page.waitForFunction(() => lab.stats().resident === 1);
  await page.evaluate(() => { lab.root.hidden=true; });
  await page.waitForFunction(() => lab.stats().bytes === 0 && !lab.stats().worker);
  await page.evaluate(() => { lab.root.hidden=false; });
  await page.waitForFunction(() => lab.stats().resident === 1);
  await page.evaluate(() => { window.dispatchEvent(new Event("pagehide")); });
  assert.equal(await page.evaluate(() => lab.stats().bytes),0);
});
test("oversized encoded art stays a monogram and a CORS-only failure uses the native image", async t => {
  const page = await setup(t); await controller(page);
  await page.evaluate(() => {
    const large = lab.card("large","/large");
    lab.track.append(large); lab.view([large]);
  });
  await page.waitForFunction(() => lab.stats().worker && lab.stats().highWater > 0 && lab.stats().bytes === 0);
  assert.equal(await page.evaluate(() => lab.track.firstChild.tvPoster.hasAttribute("src")),false);
  await page.evaluate(() => {
    const opaque=lab.card("opaque","/opaque");
    lab.track.append(opaque); lab.view([opaque]);
  });
  await page.waitForFunction(() => lab.track.lastChild.tvPoster.naturalWidth === 120);
  assert.equal(await page.evaluate(() => lab.stats().fallbacks),1);
});
test("GL paints the poster under the DOM ring, and context loss restores decorative DOM art and focus", async t => {
  const page = await setup(t); await controller(page,"C");
  await page.evaluate(() => {
    const a = lab.card("a","/art"); lab.track.append(a); lab.view([a]); a.focus();
  });
  await page.waitForFunction(() => lab.stats().textures === 1);
  // Capture the composed frame. A black, inverted, or covered GL quad fails this check.
  const cover = page.locator("[aria-label='Title a'] .lib-art");
  const png = await cover.screenshot();
  const colours = await page.evaluate(async base64 => {
    const blob = await (await fetch("data:image/png;base64,"+base64)).blob(), bmp = await createImageBitmap(blob);
    const c = new OffscreenCanvas(bmp.width,bmp.height), ctx = c.getContext("2d"); ctx.drawImage(bmp,0,0); bmp.close();
    return [.25,.75].map(f => [...ctx.getImageData(c.width>>1,Math.floor(c.height*f),1,1).data]);
  },png.toString("base64"));
  assert.ok(colours[0][0]>200 && colours[1][2]>200,JSON.stringify(colours));
  await page.evaluate(() => lab.root.querySelector(".lib-gl-rail").getContext("webgl").getExtension("WEBGL_lose_context").loseContext());
  await page.waitForFunction(() => lab.stats().textures === 0 && !!lab.root.querySelector(".lib-poster-bitmap"));
  assert.equal(await page.evaluate(() => document.activeElement.getAttribute("aria-label")),"Title a");
  assert.equal(await cover.locator("canvas").getAttribute("aria-hidden"),"true");
});

test("player preparation defers worker startup, admission stays bounded and a late transferable is closed", async t => {
  const page = await setup(t); await controller(page);
  await page.evaluate(() => {
    lab.playing(true);
    const cards = Array.from({length:30}, (_,i) => lab.card(String(i),"/delayed?i="+i));
    lab.track.append(...cards);
    // Hold encoded reads and decode replies at their actual protocol boundaries.
    window.Worker = class {
      constructor() { window.fixtureWorker = this; this.ids = []; }
      postMessage(msg) {
        if (msg.type === "read") this.ids.push(msg.id);
        if (msg.type === "decode") this.decodeId = msg.id;
      }
      terminate() { this.terminated = true; }
    };
    lab.view(cards);
  });
  await page.waitForTimeout(140);
  assert.equal(await page.evaluate(() => !!window.fixtureWorker), false);
  await page.evaluate(() => { lab.playing(false); lab.art.schedule(); });
  await page.waitForFunction(() => window.fixtureWorker?.ids.length === 2);
  await page.evaluate(() => {
    for (const id of fixtureWorker.ids.slice()) fixtureWorker.onmessage({data:{type:"read",id}});
  });
  await page.waitForFunction(() => !!fixtureWorker.decodeId);
  const counts = await page.evaluate(() => {
    const stats=lab.stats(); window.closedLate=0;
    lab.close();
    fixtureWorker.onmessage({data:{id:fixtureWorker.decodeId,type:"bitmap",bitmap:{close(){ window.closedLate++; }}}});
    return {stats, closed:window.closedLate, terminated:fixtureWorker.terminated, after:lab.stats().bytes};
  });
  assert.equal(counts.closed,1); assert.ok(counts.terminated); assert.equal(counts.after,0);
  assert.equal(counts.stats.peaks.queued,8); assert.equal(counts.stats.peaks.reads,2);
  assert.equal(counts.stats.peaks.decoding,1); assert.ok(counts.stats.peaks.ready <= 2);
  assert.ok(counts.stats.highWater <= 24*1024*1024);
});
