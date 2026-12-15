(() => {
  "use strict";
  if (!/SMART-TV|SmartTV|Tizen/i.test(navigator.userAgent)) return;
  document.documentElement.classList.add("tv-navigation");
  const selector = 'a[href],button,input:not([type="hidden"]),select,textarea,[tabindex]';
  const keys = {13: "Enter", 27: "Back", 37: "ArrowLeft", 38: "ArrowUp", 39: "ArrowRight", 40: "ArrowDown", 10009: "Back", 65376: "Done", 65385: "Cancel"};
  const directions = {ArrowLeft: [-1, 0], ArrowRight: [1, 0], ArrowUp: [0, -1], ArrowDown: [0, 1]};
  let editing = null;

  function available(element) {
    if (!element?.matches(selector) || element.tabIndex < 0 || element.matches(':disabled') || element.closest('[hidden],[inert],[aria-hidden="true"]')) return false;
    const rect = element.getBoundingClientRect();
    return rect.width > 0 && rect.height > 0 && getComputedStyle(element).visibility === "visible";
  }
  const controls = () => [...document.querySelectorAll(selector)].filter(available);
  const editable = element => element?.matches('textarea,select,input:not([type="button"]):not([type="submit"]):not([type="reset"]):not([type="checkbox"]):not([type="radio"])');
  function focus(element) {
    if (!available(element)) return;
    element.focus({preventScroll: true});
    element.scrollIntoView({block: "nearest", inline: "nearest", behavior: "instant"});
  }
  function initialFocus() {
    // Preserve native/restored focus. If nothing has focus yet, follow the
    // form's autofocus declaration or its normal document order.
    if (available(document.activeElement)) return;
    const all = controls();
    focus(all.find(element => element.hasAttribute("autofocus")) || all[0]);
  }
  function move(direction) {
    const active = document.activeElement;
    if (!available(active)) { initialFocus(); return; }
    const origin = active.getBoundingClientRect(), horizontal = direction[0] !== 0;
    let next = null, best = Infinity;
    for (const element of controls()) {
      if (element === active) continue;
      const rect = element.getBoundingClientRect();
      const dx = rect.left + rect.width / 2 - origin.left - origin.width / 2;
      const dy = rect.top + rect.height / 2 - origin.top - origin.height / 2;
      const forward = dx * direction[0] + dy * direction[1];
      if (forward <= 1) continue;
      const cross = horizontal ? Math.max(0, rect.top - origin.bottom, origin.top - rect.bottom) :
        Math.max(0, rect.left - origin.right, origin.left - rect.right);
      if (horizontal && cross > 0) continue;
      const gap = horizontal ? Math.max(0, rect.left - origin.right, origin.left - rect.right) :
        Math.max(0, rect.top - origin.bottom, origin.top - rect.bottom);
      const score = gap + cross * 3 + forward * 0.01 + Math.abs(horizontal ? dy : dx) * 0.1;
      if (score < best) { best = score; next = element; }
    }
    focus(next);
  }

  document.addEventListener("focusin", event => { if (editing !== event.target) editing = null; });
  document.addEventListener("click", event => { if (editable(event.target)) editing = event.target; }, true);
  document.addEventListener("keydown", event => {
    if (event.defaultPrevented || event.altKey || event.ctrlKey || event.metaKey || event.shiftKey || event.isComposing) return;
    const key = keys[event.keyCode] || ({Escape: "Back", BrowserBack: "Back"}[event.key]) || event.key;
    const active = document.activeElement;
    if (editable(active) && (key === "Done" || key === "Cancel" || (key === "Back" && editing === active))) {
      active.blur(); editing = null;
      requestAnimationFrame(() => focus(active));
      if (key === "Back") event.preventDefault();
      event.stopImmediatePropagation();
      return;
    }
    if (editing === active) return; // Leave text and native input handling intact.
    if (directions[key]) {
      event.preventDefault(); event.stopImmediatePropagation(); move(directions[key]);
    } else if (key === "Enter") {
      if (!available(active)) { event.preventDefault(); initialFocus(); return; }
      if (editable(active)) { editing = active; return; }
      event.preventDefault(); event.stopImmediatePropagation(); active.click();
    } else if (key === "Back" && history.length > 1) {
      event.preventDefault(); event.stopImmediatePropagation(); history.back();
    }
  }, true);
  // Keycloak loads theme scripts in <head>, before the form exists.
  if (document.readyState === "loading") document.addEventListener("DOMContentLoaded", initialFocus, {once: true});
  else initialFocus();
  window.addEventListener("pageshow", initialFocus);
})();
