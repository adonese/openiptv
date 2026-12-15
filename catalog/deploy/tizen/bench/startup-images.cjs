// Measure JPEG decode from a file-origin page with the real HTTP cache enabled.
const {launch} = require("./startup.cjs");
const {pathToFileURL} = require("node:url");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const http = require("node:http");

function createPosters() {
  const canvas = document.createElement("canvas");
  canvas.width = 240;
  canvas.height = 360;
  const ctx = canvas.getContext("2d"), pixels = ctx.createImageData(canvas.width, canvas.height);
  let seed = 37;
  for (let i = 0; i < pixels.data.length; i += 4) {
    seed = (Math.imul(seed, 1664525) + 1013904223) >>> 0;
    pixels.data.set([seed >>> 24, (seed >>> 16) & 255, (seed >>> 8) & 255, 255], i);
  }
  ctx.putImageData(pixels, 0, 0);
  return Array.from({length: 8}, (_, i) => {
    ctx.fillStyle = "rgb(" + i * 25 + " 0 0)";
    ctx.fillRect(0, 0, 40, 40);
    return canvas.toDataURL("image/jpeg", 0.8).split(",")[1];
  });
}

async function measureImages({mode, origin}) {
  const start = performance.now();
  let urls = Array.from({length: 8}, (_, i) => origin + "/" + i + ".jpg");
  function request(req) {
    return new Promise((resolve, reject) => {
      req.onsuccess = () => resolve(req.result);
      req.onerror = () => reject(req.error);
    });
  }
  if (mode === "store" || mode === "idb") {
    const open = indexedDB.open("lab-posters", 1);
    open.onupgradeneeded = () => open.result.createObjectStore("images");
    const db = await request(open);
    try {
      if (mode === "store") {
        const blobs = await Promise.all(urls.map(async url => (await fetch(url)).blob()));
        await new Promise((resolve, reject) => {
          const tx = db.transaction("images", "readwrite");
          tx.oncomplete = resolve;
          tx.onabort = () => reject(tx.error);
          blobs.forEach((blob, i) => tx.objectStore("images").put(blob, i));
        });
      } else {
        const blobs = await request(db.transaction("images").objectStore("images").getAll());
        if (blobs.length !== 8) throw Error("Incomplete fixture");
        urls = blobs.map(blob => URL.createObjectURL(blob));
      }
    } finally { db.close(); }
  }
  if (mode !== "store") {
    const rail = document.querySelector("#rail");
    await Promise.all(urls.map(url => {
      const img = new Image();
      rail.append(img);
      img.src = url;
      return img.decode();
    }));
    if (mode === "idb") urls.forEach(url => URL.revokeObjectURL(url));
  }
  return Math.round(performance.now() - start);
}

async function run() {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "tv-posters-"));
  const html = path.join(dir, "art.html");
  fs.writeFileSync(html, '<!doctype html><div id="rail"></div>');
  const doc = pathToFileURL(html).href;
  let browser, server, cdp;
  async function open() {
    browser = await launch(dir);
    await browser.page.goto(doc);
    cdp = await browser.page.context().newCDPSession(browser.page);
    await cdp.send("Emulation.setCPUThrottlingRate", {rate: 6});
  }
  async function close() {
    await cdp.send("Emulation.setCPUThrottlingRate", {rate: 1});
    await browser.close();
    browser = null;
  }
  try {
    await open();
    const generated = await browser.page.evaluate(createPosters);
    const posters = generated.map(bytes => Buffer.from(bytes, "base64"));
    let requests = 0;
    server = http.createServer((req, res) => {
      const match = /^\/(\d)\.jpg$/.exec(req.url);
      const poster = match && posters[Number(match[1])];
      if (!poster) { res.writeHead(404); res.end(); return; }
      requests++;
      res.writeHead(200, {"content-type": "image/jpeg", "access-control-allow-origin": "*",
        "cache-control": "public, max-age=86400", "content-length": poster.length});
      res.end(poster);
    });
    await new Promise(resolve => server.listen(0, "127.0.0.1", resolve));
    const origin = "http://127.0.0.1:" + server.address().port, samples = [];
    async function sample(pass, mode) {
      if (pass === "restart") { await close(); await open(); }
      else await browser.page.reload();
      const before = requests;
      const ms = await browser.page.evaluate(measureImages, {mode, origin});
      samples.push({pass, mode, ms, requests: requests - before});
    }
    await sample("cold", "http");
    await sample("populate", "store");
    for (const pass of ["reload", "restart"]) {
      for (let i = 0; i < 5; i++) {
        for (const mode of i % 2 ? ["idb", "http"] : ["http", "idb"]) await sample(pass, mode);
      }
    }
    console.log(JSON.stringify({bytes: posters.reduce((n, b) => n + b.length, 0), samples}, null, 2));
  } finally {
    if (browser) await close();
    if (server) { server.closeAllConnections(); await new Promise(resolve => server.close(resolve)); }
    fs.rmSync(dir, {recursive: true, force: true});
  }
}
run().catch(() => { console.error("The synthetic image benchmark failed."); process.exitCode = 1; });
