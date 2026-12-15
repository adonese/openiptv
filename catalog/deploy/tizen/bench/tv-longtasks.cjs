// Node 22+. Run against an already-forwarded Web Inspector port with playback closed.
const fs = require("node:fs"), path = require("node:path"), os = require("node:os");
const {Readable} = require("node:stream");
const {pipeline} = require("node:stream/promises");
const zlib = require("node:zlib");
const {widgetSocket} = require("./widget-inspector.cjs");
const {measure} = require("./tv-artwork.cjs");
const {summarize, marks} = require("./longtask-summary.cjs");

// The timeline category includes RunTask, raster and decode. Enabling all cc or
// toplevel events would also log every tile scheduling operation twice.
const categories = ["devtools.timeline", "blink", "v8.execute",
  "blink.user_timing", "disabled-by-default-devtools.timeline", "disabled-by-default-devtools.timeline.frame"];
const binding = "__openiptvTraceReady", release = "__openiptvTraceRelease";

function writeJSON(dir, name, value) {
  fs.writeFileSync(path.join(dir,name), JSON.stringify(value,null,2) + "\n", {mode:0o600});
}

// This function is evaluated inside the widget. Open Home only once recording is armed.
async function fixture(run, seconds, marks, binding, release) {
  if (window[release]) throw Error("Another trace is running");
  return run({mode:"A", seconds}, {...marks, beforeHome:() => new Promise((resolve,reject) => {
    const timer = setTimeout(() => finish(false), 25000);
    function finish(go) {
      clearTimeout(timer);
      delete window[release];
      if (go) resolve(); else reject(Error("Trace did not start"));
    }
    window[release] = finish;
    window[binding]("ready");
  })});
}

function nextEvent(client, method, accept = () => true) {
  let resolve, reject, timer;
  const promise = new Promise((ok,fail) => {resolve=ok; reject=fail;});
  const off = client.on(method, data => { if (accept(data)) resolve(data); });
  return {promise, timeout(ms) {
    timer = setTimeout(() => reject(Error("Inspector timed out waiting for " + method)), ms);
    return promise;
  }, close() { clearTimeout(timer); off(); }};
}

async function saveTrace(client, handle, dir) {
  async function* chunks() {
    for (;;) {
      const {data,base64Encoded,eof} = await client.send("IO.read",{handle,size:256*1024});
      if (data) yield Buffer.from(data,base64Encoded ? "base64" : "utf8");
      if (eof) return;
    }
  }
  try {
    await pipeline(Readable.from(chunks()), zlib.createGzip({level:1}),
      fs.createWriteStream(path.join(dir,"trace.json.gz"),{mode:0o600}));
  } finally { await client.send("IO.close",{handle}).catch(() => {}); }
}

async function capture(client, seconds, dir) {
  let tracing = false, profiling = false, profilerEnabled = false, bound = false, running;
  const ready = nextEvent(client,"Runtime.bindingCalled", e => e.name === binding);
  const done = nextEvent(client,"Tracing.tracingComplete");
  const evalPage = (expression, awaitPromise = false) => client.send("Runtime.evaluate",{expression,returnByValue:true,awaitPromise});
  let maxBufferUsage = null;
  const offBuffer = client.on("Tracing.bufferUsage", e => {
    const fraction = e.percentFull ?? e.value;
    if (Number.isFinite(fraction)) maxBufferUsage = Math.max(maxBufferUsage || 0,fraction);
  });
  try {
    await client.send("Runtime.enable");
    await client.send("Runtime.addBinding",{name:binding});
    bound = true;
    const expression = "(" + fixture + ")(" + measure + "," + seconds + "," + JSON.stringify(marks) + "," +
      JSON.stringify(binding) + "," + JSON.stringify(release) + ")\n//# sourceURL=openiptv-trace-fixture.js";
    running = evalPage(expression,true).then(reply => {
      if (reply.exceptionDetails || !reply.result?.value) throw Error("Artwork fixture failed or was interrupted. Use a foreground batch 8+ widget with playback closed.");
      return reply.result.value;
    });
    await Promise.race([ready.timeout(60000), running.then(() => { throw Error("Missing fixture handshake"); })]);
    await client.send("Tracing.start", {transferMode:"ReturnAsStream", bufferUsageReportingInterval:2000,
      traceConfig:{recordMode:"recordUntilFull", traceBufferSizeInKb:49152, includedCategories:categories}});
    tracing = true;
    try {
      await client.send("Profiler.enable");
      profilerEnabled = true;
      await client.send("Profiler.setSamplingInterval",{interval:2000}).catch(() => {});
      await client.send("Profiler.start");
      profiling = true;
    } catch (_) { console.error("V8 sampling is unavailable. Named timeline calls will still be reported."); }
    const go = await evalPage("Boolean(window." + release + " && (window." + release + "(true), true))");
    if (!go.result?.value) throw Error("Fixture handshake expired");
    const result = await running;
    await client.send("Tracing.end");
    tracing = false;
    let hasProfile = false;
    if (profiling) {
      const {profile} = await client.send("Profiler.stop").catch(() => ({}));
      profiling = false;
      if (profile) { writeJSON(dir,"cpu.cpuprofile",profile); hasProfile = true; }
      else console.error("CPU profile unavailable at stop. Saving the timeline.");
    }
    const complete = await done.timeout(60000);
    if (!complete.stream) throw Error("Inspector did not return a trace stream");
    const recording = {seconds, categories, requestedBufferKiB:49152, maxBufferUsage,
      dataLossOccurred:complete.dataLossOccurred ?? null, hasProfile, benchmark:result};
    writeJSON(dir,"recording.json",recording);
    await saveTrace(client,complete.stream,dir);
  } finally {
    if (bound) await evalPage("window." + release + "?.(false)").catch(() => {});
    if (tracing) await client.send("Tracing.end").catch(() => {});
    if (profiling) await client.send("Profiler.stop").catch(() => {});
    if (profilerEnabled) await client.send("Profiler.disable").catch(() => {});
    if (bound) {
      await client.send("Runtime.removeBinding",{name:binding}).catch(() => {});
      await evalPage("delete window." + binding).catch(() => {});
    }
    ready.close(); done.close(); offBuffer();
  }
}

function report(dir) {
  const read = name => JSON.parse(fs.readFileSync(path.join(dir,name),"utf8"));
  const recording = read("recording.json");
  const trace = JSON.parse(zlib.gunzipSync(fs.readFileSync(path.join(dir,"trace.json.gz"))));
  const profile = recording.hasProfile ? read("cpu.cpuprofile") : null;
  const result = summarize(trace.traceEvents || trace, recording, profile);
  writeJSON(dir,"summary.json",result);
  return result;
}
if (require.main === module) (async () => {
  const [portArg, duration="60", parent=os.tmpdir()] = process.argv.slice(2);
  if (portArg === "--summarize" && process.argv.length === 4) {
    console.log(JSON.stringify(report(duration),null,2)); return;
  }
  const port = Number(portArg), seconds = Number(duration);
  if (process.argv.length > 5 || !Number.isInteger(port) || port < 1 || port > 65535 ||
      !Number.isInteger(seconds) || seconds < 1 || seconds > 120)
    throw Error("Usage: node tv-longtasks.cjs <forwarded-port> [seconds 1–120] [existing output directory]");
  const dir = fs.mkdtempSync(path.join(path.resolve(parent),"openiptv-longtasks-"));
  console.error("Capture directory: " + dir);
  const client = await widgetSocket(port, (seconds+90)*1000);
  try { await capture(client,seconds,dir); } finally { client.close(); }
  console.log(JSON.stringify(report(dir),null,2));
})().catch(error => { console.error(error.message); process.exitCode=1; });
module.exports = {capture, report};
