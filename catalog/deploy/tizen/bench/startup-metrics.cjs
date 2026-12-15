// Installed before the widget's first script by both desktop and Web Inspector.
function observeStartup() {
  const result = {cardPaintMs: null, cardFocusMs: null, pickerPaintMs: null, pickerFocusMs: null,
    selectionMs: null, setupFocusMs: null, homeActionFocusMs: null, homeActionKind: null};
  window.__tvStartupLab = result;
  const home = "#library-root.lib-mode-home:not([hidden]) .lib-track .lib-card:not(.lib-card-more)";
  const picker = "#account:not([hidden]) .account-viewers button";
  const pending = new Set();
  const now = () => Math.round(performance.now());
  function paint(key, selector) {
    if (result[key] !== null || pending.has(key) || !document.querySelector(selector)) return;
    pending.add(key);
    requestAnimationFrame(() => requestAnimationFrame(() => {
      pending.delete(key);
      if (document.querySelector(selector)) result[key] = now();
    }));
  }
  function sample() {
    paint("cardPaintMs", home);
    paint("pickerPaintMs", picker);
    const active = document.activeElement;
    if (!active) return;
    if (result.cardFocusMs === null && active.matches(home)) result.cardFocusMs = now();
    if (result.homeActionFocusMs === null && active.matches("#library-root.lib-mode-home:not([hidden]) button")) {
      result.homeActionFocusMs = now();
      result.homeActionKind = active.matches(".lib-card-more") ? "more" : active.matches(".lib-card") ? "title" : "action";
    }
    if (result.pickerFocusMs === null && active.matches(picker)) result.pickerFocusMs = now();
    if (result.setupFocusMs === null && active.matches("#settings:not([hidden]) :is(#address, #welcome-phone)")) result.setupFocusMs = now();
  }
  const observer = new MutationObserver(sample);
  observer.observe(document, {subtree: true, childList: true, attributes: true, attributeFilter: ["hidden"]});
  document.addEventListener("focusin", sample);
  function selected(e) {
    if (result.selectionMs === null && e.target.closest(picker)) result.selectionMs = now();
  }
  document.addEventListener("click", selected, true);
  window.__tvStartupStop = () => {
    observer.disconnect();
    document.removeEventListener("focusin", sample);
    document.removeEventListener("click", selected, true);
    delete window.__tvStartupStop;
    delete window.__tvStartupLab;
  };
}

function scriptTimes(before, after) {
  const values = Object.fromEntries(before.metrics.map(m => [m.name, m.value]));
  const end = Object.fromEntries(after.metrics.map(m => [m.name, m.value]));
  function milliseconds(name) {
    if (!(name in end) || !(name in values)) return null;
    // A renderer swap can reset its cumulative Performance counters.
    return Math.round((end[name] >= values[name] ? end[name] - values[name] : end[name]) * 1000);
  }
  return {parseCompileMs: milliseconds("V8CompileDuration"), scriptMs: milliseconds("ScriptDuration")};
}
module.exports = {observeStartup, scriptTimes};
