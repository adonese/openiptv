// Node 22+. Use the already-forwarded Web Inspector port. Output contains only timings/counts.
const {observeStartup, scriptTimes} = require("./startup-metrics.cjs");
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));

const {widgetSocket} = require("./widget-inspector.cjs");

async function run(port) {
  const client = await widgetSocket(port);
  let installed;
  const evaluate = async expression => {
    const reply = await client.send("Runtime.evaluate",{expression,returnByValue:true});
    if (reply.exceptionDetails) throw Error("Startup probe could not inspect the widget document.");
    return reply.result.value;
  };
  try {
    await client.send("Page.enable");
    await client.send("Runtime.enable");
    if (!await evaluate('document.title === "OpenIPTV" && !!document.querySelector("#library-root")')) {
      throw Error("The selected page is not the OpenIPTV widget.");
    }
    await client.send("Performance.enable");
    installed = await client.send("Page.addScriptToEvaluateOnNewDocument",{source:"(" + observeStartup + ")()"});
    const before = await client.send("Performance.getMetrics");
    const old = await evaluate("performance.timeOrigin");
    await client.send("Page.reload",{ignoreCache:false});
    const deadline = Date.now() + 90000;
    let sample, stopAt = deadline, asked = false;
    while (Date.now() < stopAt) {
      // A context can disappear between Page.reload and the new document.
      try {
        sample = await evaluate('performance.timeOrigin !== ' + old + ' && window.__tvStartupLab && ({...__tvStartupLab,' +
          'dclMs:Math.round(performance.getEntriesByType("navigation")[0].domContentLoadedEventEnd),scriptCount:document.scripts.length})');
      } catch (_) { sample = null; }
      if (sample && ((sample.cardFocusMs !== null && sample.cardPaintMs !== null) || sample.setupFocusMs !== null)) break;
      if (sample && sample.pickerPaintMs !== null && !asked) {
        console.error("Viewer picker ready. Select a viewer within 30 seconds to include Home timings.");
        asked = true;
        stopAt = Date.now() + 30000;
      }
      if (asked && sample && sample.selectionMs !== null) stopAt = deadline;
      await sleep(80);
    }
    if (!sample) throw Error("No startup sample available after reload.");
    const after = await client.send("Performance.getMetrics");
    const state = sample.cardPaintMs !== null && sample.cardFocusMs !== null ? "home" :
      sample.setupFocusMs !== null ? "setup" : asked && sample.selectionMs === null ? "picker" : "timeout";
    console.log(JSON.stringify({state, ...sample, ...scriptTimes(before, after)}, null, 2));
    if (state === "timeout") process.exitCode = 1;
  } finally {
    if (installed) {
      await client.send("Page.removeScriptToEvaluateOnNewDocument",installed).catch(() => {});
      await evaluate("window.__tvStartupStop && window.__tvStartupStop()").catch(() => {});
    }
    client.close();
  }
}
const port = Number(process.argv[2]);
if (!Number.isInteger(port) || port < 1 || port > 65535 || process.argv.length !== 3) {
  console.error("Usage: node tv-startup.cjs <forwarded-inspector-port>");
  process.exitCode = 1;
} else run(port).catch(error => {
  // Network/parser errors can contain target URLs. Only surface known fixed diagnostics.
  console.error(/^(?:Could not |Expected one |The (?:selected page|Inspector)|Inspector |Startup probe |No startup sample)/.test(error.message)
    ? error.message : "Could not measure the widget through Web Inspector.");
  process.exitCode = 1;
});
