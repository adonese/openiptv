// Node 22+. Only Movies/Series navigation and category buttons can be activated.
const {widgetSocket} = require("./widget-inspector.cjs");
const {counters} = require("./memory-counters.cjs");
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));

async function probe(client, passes = 3, settleCheckpoint = () => sleep(700)) {
  async function evaluate(fn, arg) {
    const answer = await client.send("Runtime.evaluate", {
      expression:"(" + fn + ")(" + JSON.stringify(arg) + ")", returnByValue:true
    });
    if (answer.exceptionDetails) throw Error("Could not inspect the active widget.");
    return answer.result.value;
  }
  async function wait(fn, arg) {
    const end = Date.now() + 60000;
    while (!await evaluate(fn, arg)) {
      if (Date.now() > end) throw Error("Timed out waiting for browse content.");
      await sleep(100);
    }
  }
  // These guards run inside every action in case a viewer takes over mid-probe.
  function navigate(kind) {
    const library = document.querySelector("#library-root");
    if (document.title !== "OpenIPTV" || !library || library.hidden ||
        !document.querySelector("#player-root")?.hidden ||
        !["home","movie","series"].some(k => library.classList.contains("lib-type-" + k))) return false;
    const nav = document.querySelector('#navigation button[data-route="' + kind + '"]');
    if (!nav || nav.closest("[hidden]")) return false;
    nav.focus(); nav.click();
    return true;
  }
  async function section(kind) {
    if (!await evaluate(navigate, kind)) throw Error("Open Home with the player closed before sampling.");
    await wait(k => !!document.querySelector(".lib-type-" + k + " .lib-category"), kind);
    return evaluate(k => document.querySelectorAll(".lib-type-" + k + " .lib-category").length, kind);
  }
  async function category(kind, index) {
    if (!await evaluate(([kind, index]) => {
      const root = document.querySelector("#library-root.lib-type-" + kind);
      const choice = root?.querySelectorAll(".lib-category")[index];
      if (!root || root.hidden || !document.querySelector("#player-root")?.hidden || !choice) return false;
      if (choice.getAttribute("aria-pressed") !== "true") { choice.focus(); choice.click(); }
      return true;
    }, [kind, index])) throw Error("The active screen changed during the sample.");
    await wait(([kind, index]) => {
      const root = document.querySelector("#library-root.lib-type-" + kind);
      if (!root || root.hidden || !document.querySelector("#player-root")?.hidden ||
          root.querySelectorAll(".lib-category")[index]?.getAttribute("aria-pressed") !== "true") return false;
      const host = root.querySelector(".lib-browse-grid"), status = host?.querySelector('[role="status"]')?.textContent || "";
      // An empty My Shows / My Movies says how to save a title instead.
      return !!host?.querySelector(".lib-card") || status === "No titles in this category." || status.startsWith("Hold OK on ");
    }, [kind, index]);
  }
  async function checkpoint() {
    const n = await section("movie");
    // The first catalog genre when the column has one (My Movies sits above the genres).
    const genre = await evaluate(() => Array.from(document.querySelectorAll("#library-root.lib-type-movie .lib-category"))
      .findIndex(node => node.dataset.libKey.startsWith("category/@genre:")));
    await category("movie", genre > 0 ? genre : Math.min(1, n-1));
    await settleCheckpoint();
    return counters(client);
  }
  const before = await checkpoint();
  let visits = 0;
  for (let pass=0; pass<passes; pass++) {
    for (const kind of ["movie","series"]) {
      const count = await section(kind);
      for (let i=count > 1 ? 1 : 0; i<Math.min(count,4); i++) {
        await category(kind,i);
        visits++;
      }
    }
  }
  return {passes, categoryVisits:visits, before, after:await checkpoint()};
}
if (require.main === module) {
  const port = Number(process.argv[2]);
  if (process.argv.length !== 3 || !Number.isInteger(port) || port < 1 || port > 65535) {
    console.error("Usage: node tv-memory.cjs <forwarded-inspector-port>");
    process.exitCode = 1;
  } else (async () => {
    const client = await widgetSocket(port, 45000);
    try { console.log(JSON.stringify(await probe(client), null, 2)); }
    finally { client.close(); }
  })().catch(error => {
    const safe = ["Open Home with the player closed before sampling.", "The active screen changed during the sample.",
      "Timed out waiting for browse content."];
    console.error(safe.includes(error.message) ? error.message : "Could not measure the widget through the local Inspector.");
    process.exitCode = 1;
  });
}
module.exports = {probe};
