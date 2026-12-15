(() => {
  "use strict";
  // Samsung delivers these mandatory remote keys without TVInputDevice registration.
  // Keep desktop/mobile keyboard handling (including browse.js) unchanged.
  if (!/SMART-TV|SmartTV|Tizen/i.test(navigator.userAgent)) return;
  document.documentElement.classList.add("tv-navigation");

  const selector = 'a[href],button,input:not([type="hidden"]),select,textarea,summary,video[controls],[tabindex]';
  const directions = {ArrowLeft: [-1, 0], ArrowRight: [1, 0], ArrowUp: [0, -1], ArrowDown: [0, 1]};
  const keyCodes = {13: "Enter", 27: "Back", 37: "ArrowLeft", 38: "ArrowUp", 39: "ArrowRight", 40: "ArrowDown", 10009: "Back", 65376: "Done", 65385: "Cancel"};
  let editing = null, previousFocus = null, swapFocus = null, renderedPath = location.pathname, renderedRoute = location.pathname + location.search;
  const storageKey = "openiptv.remote.focus";
  const routeMemory = new Map();
  let remembered = {};
  try {
    const saved = JSON.parse(sessionStorage.getItem(storageKey) || "{}");
    if (saved && typeof saved === "object" && !Array.isArray(saved)) remembered = saved;
  } catch (_) {}

  function available(element) {
    if (!element?.matches(selector) || element.tabIndex < 0 || element.matches(':disabled,.skip') || element.closest('[hidden],[inert],[aria-hidden="true"]')) return false;
    const closed = element.closest("details:not([open])");
    if (closed && !closed.querySelector(':scope > summary')?.contains(element)) return false;
    const box = element.getBoundingClientRect(), style = getComputedStyle(element);
    return box.width > 0 && box.height > 0 && style.visibility === "visible" && style.display !== "none";
  }

  function openOverlay() {
    return document.querySelector("dialog[open], .more-menu.is-open") ||
      ("popover" in HTMLElement.prototype && document.querySelector("[popover]:popover-open"));
  }

  function choices() {
    const scope = openOverlay() || document.fullscreenElement || document;
    return [...scope.querySelectorAll(selector)].filter(available);
  }

  function editable(element) {
    return element?.matches('textarea,select,input:not([type="button"]):not([type="submit"]):not([type="reset"]):not([type="checkbox"]):not([type="radio"])');
  }

  function focus(element) {
    if (!available(element)) return;
    element.focus({preventScroll: true});
    element.scrollIntoView({block: "nearest", inline: "nearest", behavior: "instant"});
  }

  // Store only structural selectors, never form values, query strings or playback URLs.
  function describe(element) {
    if (!available(element)) return null;
    const parts = [];
    while (element && element !== document.body) {
      if (element.id) { parts.unshift(`#${CSS.escape(element.id)}`); break; }
      const index = [...element.parentElement.children].indexOf(element) + 1;
      parts.unshift(`${element.localName}:nth-child(${index})`);
      element = element.parentElement;
    }
    return parts.join(" > ");
  }

  function remember(event) {
    const active = document.activeElement;
    // Do not overwrite a page's remembered content control with a cross-section header link or pagination jump.
    if (active?.closest?.(".topbar") && event?.type !== "pagehide") return;
    if (active?.closest?.(".browse-pagination, .fixture-pagination, [aria-label='Episode pages'], [aria-label='Hidden channel pages']")) return;
    const description = describe(active);
    if (!description) return;
    routeMemory.set(renderedRoute, description);
    if (routeMemory.size > 32) routeMemory.delete(routeMemory.keys().next().value);
    delete remembered[renderedPath];
    remembered[renderedPath] = description;
    const entries = Object.entries(remembered).slice(-24);
    remembered = Object.fromEntries(entries);
    try { sessionStorage.setItem(storageKey, JSON.stringify(remembered)); } catch (_) {}
  }

  function find(description) {
    try { const element = description && document.querySelector(description); return available(element) ? element : null; } catch (_) { return null; }
  }

  function restore(description) {
    const route = location.pathname + location.search;
    const saved = description !== undefined ? description : (routeMemory.has(route) ? routeMemory.get(route) : (!location.search ? remembered[location.pathname] : null));
    const known = find(saved);
    if (known) { focus(known); return; }
    const all = choices();
    const preferredSearch = location.pathname === "/search" ? all.find(element => element.matches('#content input[type="search"]:not([name="query"])')) : null;
    focus(preferredSearch || all.find(element => element.matches('.player-retry button')) ||
      all.find(element => element.matches('#content .card-link,.detail-page .hero-actions .primary,.player-shell video[controls]')) ||
      all.find(element => element.closest("#content")) || all.find(element => element.matches('[aria-current="page"]')) || all[0]);
  }

  function move(direction) {
    const active = document.activeElement;
    if (!available(active)) { restore(); return; }
    const origin = active.getBoundingClientRect(), horizontal = direction[0] !== 0;
    const x = origin.left + origin.width / 2, y = origin.top + origin.height / 2;
    let nearest = null, best = Infinity;
    for (const element of choices()) {
      if (element === active) continue;
      if (active.matches('.card-link') && element.closest('.card') === active.closest('.card') && !element.matches('.card-link')) continue;
      if (horizontal && active.matches('.card-link') && element.closest('.card') && !element.matches('.card-link')) continue;
      const box = element.getBoundingClientRect();
      const dx = box.left + box.width / 2 - x, dy = box.top + box.height / 2 - y;
      const forward = dx * direction[0] + dy * direction[1];
      if (forward <= 1) continue;
      // Stay in the same row when moving sideways. Up/down crosses page regions.
      const cross = horizontal ? Math.max(0, box.top - origin.bottom, origin.top - box.bottom) :
        Math.max(0, box.left - origin.right, origin.left - box.right);
      if (horizontal && cross > 0) continue;
      const gap = horizontal ? Math.max(0, box.left - origin.right, origin.left - box.right) :
        Math.max(0, box.top - origin.bottom, origin.top - box.bottom);
      const score = gap + cross * 3 + forward * 0.01 + Math.abs(horizontal ? dy : dx) * 0.1;
      if (score < best) { best = score; nearest = element; }
    }
    focus(nearest);
  }

  document.addEventListener("focusin", event => {
    previousFocus = event.target;
    if (editing !== event.target) editing = null;
  });
  document.addEventListener("click", event => {
    if (editable(event.target)) editing = event.target;
    if (event.target.closest?.("#quick-options")) editing = null;
    remember();
  }, true);
  document.addEventListener("submit", event => {
    // Some engines also issue an implicit form submit for the OK that opened
    // the keyboard. Let that OK reach the IME without refreshing the results.
    if (editing?.matches("#filter-q,#global-q") && editing.form === event.target && window.htmx) {
      event.preventDefault();
      event.stopImmediatePropagation();
      return;
    }
    remember(event);
  }, true);
  window.addEventListener("pagehide", remember);

  document.addEventListener("keydown", event => {
    if (event.defaultPrevented || event.altKey || event.ctrlKey || event.metaKey || event.shiftKey || event.isComposing) return;
    const key = keyCodes[event.keyCode] || ({Escape: "Back", BrowserBack: "Back"}[event.key]) || event.key;
    if (event.repeat && (key === "Back" || key === "Enter")) {
      event.preventDefault(); event.stopImmediatePropagation(); return;
    }
    const active = document.activeElement;
    if (key === "Back" && editing === active && active.matches("video")) {
      editing = null;
      if (document.fullscreenElement) document.exitFullscreen().catch(() => {});
      event.preventDefault(); event.stopImmediatePropagation();
      return;
    }
    if (key === "Done" || key === "Cancel" || (key === "Back" && editing === active)) {
      // Done/Cancel are IME events, not requests to leave the page. Blurring hides
      // the TV keyboard; restore its control after the native IME event completes.
      if (editable(active)) {
        active.blur(); editing = null;
        requestAnimationFrame(() => focus(active));
        if (key === "Back") event.preventDefault();
        event.stopImmediatePropagation();
        return;
      }
    }
    if (editing === active) {
      if (key === "Enter" && active.matches("input")) editing = null;
      // Leave direction keys to the native keyboard while it owns the field.
      else if (active.matches("#filter-q,#global-q") && directions[key]) event.stopPropagation();
      return;
    }
    // When the IME has released the field, let the header list own these
    // keys. The focused input exposes its highlighted option to the remote.
    if (active?.matches('#global-q[aria-expanded=true]') &&
        (key === "ArrowDown" || key === "ArrowUp" || key === "Back" ||
         (key === "Enter" && active.hasAttribute("aria-activedescendant")))) return;
    if (key === "Enter") {
      if (!available(active)) { event.preventDefault(); restore(); return; }
      if (editable(active) || active.matches("video")) {
        editing = active;
        // The first OK enters the IME. Only the next OK submits the search.
        if (active.matches("#filter-q,#global-q")) event.stopPropagation();
        return;
      }
      // Native Enter does not activate every control (e.g. checkbox). Consume it
      // and issue exactly one click, preserving forms, links and HTMX behavior.
      event.preventDefault(); event.stopImmediatePropagation(); active.click();
      return;
    }
    if (directions[key]) {
      // browse.js waits for the current query before entering the result grid.
      if (key === "ArrowDown" && active.id === "filter-q" && window.htmx) return;
      event.preventDefault(); event.stopImmediatePropagation(); move(directions[key]);
      return;
    }
    if (key === "Back") {
      const overlay = openOverlay();
      const sources = active?.closest?.(".source-picker[open]");
      const canGoBack = window.__openiptvCanGoBack ? window.__openiptvCanGoBack() : history.length > 1;
      if (overlay) {
        if (overlay.matches("dialog[open]")) overlay.close();
        else if (overlay.hidePopover) overlay.hidePopover();
        else overlay.classList.remove("is-open");
        restore();
      } else if (sources) {
        sources.open = false;
        focus(sources.querySelector("summary"));
      } else if (document.fullscreenElement) document.exitFullscreen().catch(() => {});
      else if (canGoBack) history.back();
      else if (document.querySelector(".player-back,.detail-back a")) document.querySelector(".player-back,.detail-back a").click();
      else if (location.pathname !== "/") location.replace("/");
      else return; // At the root, retain the TV's native exit behavior.
      event.preventDefault(); event.stopImmediatePropagation();
    }
  }, true);

  document.addEventListener("htmx:beforeRequest", remember);
  document.addEventListener("htmx:beforeSwap", () => { swapFocus = describe(document.activeElement); });
  document.addEventListener("htmx:afterSwap", event => {
    if (event.detail.target?.id === "content" || event.detail.target?.id === "browse-results-shell") {
      renderedPath = location.pathname;
      renderedRoute = location.pathname + location.search;
    }
  });
  document.addEventListener("htmx:afterSettle", event => {
    const headerResult = event.detail.requestConfig?.elt?.matches(".quick-search") && document.activeElement?.matches(".card-link");
    if (event.detail.target?.id === "content" && !headerResult) restore();
    else if (!available(document.activeElement)) restore(swapFocus);
    swapFocus = null;
  });
  // Also recover when a form/control is removed without a whole-page navigation.
  new MutationObserver(() => {
    if (previousFocus && !previousFocus.isConnected && !available(document.activeElement)) restore(swapFocus);
  }).observe(document.body, {childList: true, subtree: true});
  // app.js restores the precise history entry (including a filtered query)
  // at pageshow. A fresh page still gets its normal remote entry point.
  window.addEventListener("pageshow", () => {
    if (!available(document.activeElement)) restore();
  });
  if (!history.state?.place) {
    if (document.readyState === "loading") document.addEventListener("DOMContentLoaded", () => restore(), {once: true});
    else restore();
  }
})();
