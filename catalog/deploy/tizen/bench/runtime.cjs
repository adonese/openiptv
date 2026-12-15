// File-origin feature probes and search-only crossover measurements, independent of rendering.
const {chromium} = require("playwright");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const {pathToFileURL} = require("node:url");

async function run() {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "tizen-runtime-"));
  let browser;
  try {
    for (const script of ["search", "search-wasm"]) fs.copyFileSync(path.join(__dirname, "../app", script + ".js"), path.join(dir, script + ".js"));
    fs.writeFileSync(path.join(dir, "probe.html"), '<script src="search.js"></script><script src="search-wasm.js"></script>');
    fs.writeFileSync(path.join(dir, "worker.js"), "self.postMessage(true)");
    fs.writeFileSync(path.join(dir, "empty.wasm"), Buffer.from([0, 97, 115, 109, 1, 0, 0, 0]));
    browser = await chromium.launch({executablePath: process.env.CHROMIUM || undefined});
    const page = await browser.newPage();
    const cdp = await page.context().newCDPSession(page);
    await cdp.send("Emulation.setCPUThrottlingRate", {rate: 6});
    await page.goto(pathToFileURL(path.join(dir, "probe.html")).href);
    // CDP's slowdown can differ by execution thread. Time the same serial
    // integer loop in the page and a dedicated worker at both settings.
    const calibration = {};
    for (const rate of [1, 6]) {
      await cdp.send("Emulation.setCPUThrottlingRate", {rate});
      calibration[rate] = await page.evaluate(async () => {
        function cpu() {
          let x = 17;
          const start = performance.now();
          for (let i = 0; i < 12000000; i++) x = Math.imul(x, 1664525) + 1013904223 | 0;
          return {ms: performance.now() - start, x};
        }
        const url = URL.createObjectURL(new Blob(["onmessage=()=>postMessage((" + cpu + ")())"], {type: "text/javascript"}));
        const worker = new Worker(url);
        const pageTimes = [], workerTimes = [];
        for (let i = 0; i < 4; i++) {
          const main = cpu();
          const other = await new Promise(resolve => { worker.onmessage = e => resolve(e.data); worker.postMessage(0); });
          if (other.x !== main.x) throw Error("Calibration mismatch");
          if (i) { pageTimes.push(main.ms); workerTimes.push(other.ms); }
        }
        worker.terminate();
        URL.revokeObjectURL(url);
        return {pageMs: Math.round(pageTimes.sort((a,b) => a-b)[1]), workerMs: Math.round(workerTimes.sort((a,b) => a-b)[1])};
      });
    }
    const features = await page.evaluate(async () => {
      async function workerStarts(url) {
        let worker, timer;
        try {
          return await new Promise(resolve => {
            worker = new Worker(url);
            worker.onmessage = () => resolve(true);
            worker.onerror = e => { e.preventDefault(); resolve(false); };
            timer = setTimeout(() => resolve(false), 2000);
          });
        } catch (_) { return false; }
        finally { clearTimeout(timer); if (worker) worker.terminate(); }
      }
      // A module containing one no-argument function, a memory and a test instruction.
      function validate(ops) {
        const body = [0, ...ops, 11];
        return WebAssembly.validate(Uint8Array.from([0,97,115,109,1,0,0,0, 1,4,1,96,0,0,
          3,2,1,0, 5,3,1,0,1, 10,body.length+2,1,body.length,...body]));
      }
      const blob = URL.createObjectURL(new Blob(["self.postMessage(true)"], {type: "text/javascript"}));
      const blobWorker = await workerStarts(blob);
      URL.revokeObjectURL(blob);
      const fileWasm = await fetch("empty.wasm").then(r => r.arrayBuffer()).then(b => WebAssembly.validate(b)).catch(() => false);
      let sharedClone = false;
      const channel = new MessageChannel();
      try { channel.port1.postMessage(new WebAssembly.Memory({initial: 1, maximum: 1, shared: true})); sharedClone = true; }
      catch (_) {} finally { channel.port1.close(); channel.port2.close(); }
      return {mvp: validate([]), simd: validate([253,12,...Array(16).fill(0),26]),
        bulk: validate([65,0,65,0,65,0,252,10,0,0]), isolated: crossOriginIsolated,
        sharedArrayBuffer: typeof SharedArrayBuffer === "function", sharedClone, fileWasm,
        fileWorker: await workerStarts("./worker.js"), blobWorker, offscreen2d: !!new OffscreenCanvas(1,1).getContext("2d"),
        bitmap: typeof createImageBitmap === "function", visibility: CSS.supports("content-visibility", "auto"),
        backdrop: CSS.supports("backdrop-filter", "blur(2px)")};
    });
    const decode = await page.evaluate(async () => {
      const samples = [];
      for (const [w, h] of [[200, 300], [500, 750], [1920, 1080]]) {
        const canvas = new OffscreenCanvas(w, h), ctx = canvas.getContext("2d");
        const pixels = ctx.createImageData(w, h);
        let seed = 19;
        for (let i = 0; i < pixels.data.length; i += 4) {
          seed = (Math.imul(seed, 1664525) + 1013904223) >>> 0;
          pixels.data[i] = seed >>> 24;
          pixels.data[i + 1] = seed >>> 16 & 255;
          pixels.data[i + 2] = seed >>> 8 & 255;
          pixels.data[i + 3] = 255;
        }
        ctx.putImageData(pixels, 0, 0);
        const times = [];
        let compressedBytes;
        for (let i = 0; i < 7; i++) {
          ctx.fillStyle = "rgb(" + i * 30 + " 0 0)";
          ctx.fillRect(0, 0, 16, 16);
          const blob = await canvas.convertToBlob({type: "image/jpeg", quality: 0.8});
          compressedBytes = blob.size;
          const url = URL.createObjectURL(blob), img = new Image();
          const start = performance.now();
          img.src = url;
          await img.decode();
          times.push(performance.now() - start);
          URL.revokeObjectURL(url);
        }
        samples.push({w, h, compressedBytes, rgbaBytes: w * h * 4, medianMs: Math.round(times.sort((a,b) => a-b)[3])});
      }
      return samples;
    });
    const samples = await page.evaluate(async () => {
      const titles = ["Café Soleil", "ليلة المدينة", "Harbor Lights", "銀河 Station", "La Forêt", "Morning News"];
      const rows = Array.from({length: 150000}, (_, i) => ({id: i, title: titles[i % 6] + " " + i.toString(36) + " Edition " + i}));
      const queries = ["cafe", "cafe soleil", "missing", "harb", "harbor", "edition 11", "station 123", "مدينة", "soleil", "i"];
      const bytes = TVSearchWasm, NativeWorker = Worker;
      const samples = [];
      for (const mode of ["js", "wasm", "wasm", "js"]) {
        window.TVSearchWasm = mode === "wasm" ? bytes : "";
        let engine;
        window.Worker = class extends NativeWorker {
          constructor(...args) {
            super(...args);
            this.addEventListener("message", e => { if (e.data.engine) engine = e.data.engine; });
          }
        };
        const service = TVSearch.create();
        const start = performance.now();
        await service.matches("movie", rows, "missing", () => true);
        const buildAndMiss = Math.round(performance.now() - start);
        const times = [], counts = [];
        for (let pass = 0; pass < 3; pass++) for (const q of queries) {
          const t = performance.now();
          const hits = await service.matches("movie", rows, q, () => true);
          times.push(performance.now() - t);
          counts.push(hits.length);
        }
        service.close();
        times.sort((a, b) => a - b);
        samples.push({engine, buildAndMiss, median: Math.round(times[14]), p95: Math.round(times[28]), counts});
      }
      return samples;
    });
    assert.deepEqual(samples.map(s => s.engine), ["js", "wasm", "wasm", "js"]);
    for (const s of samples) assert.deepEqual(s.counts, samples[0].counts);
    console.log(JSON.stringify({chromium: browser.version(), calibration, features, decode, samples: samples.map(({counts, ...s}) => s)}, null, 2));
  } finally {
    if (browser) await browser.close();
    fs.rmSync(dir, {recursive: true, force: true});
  }
}
run().catch(error => { console.error(error.message); process.exitCode = 1; });
