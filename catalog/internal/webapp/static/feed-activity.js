/* A visible recommendation and a deliberate selection are different taste signals. */
(() => {
  "use strict";
  const active = new Map(), sent = new WeakSet();
  let batch = [], timer;
  function flush() {
    clearTimeout(timer);
    const pending = batch;
    batch = [];
    const groups = new Map();
    for (const {csrf, card, action, at} of pending) {
      if (!groups.has(csrf)) groups.set(csrf, []);
      groups.get(csrf).push({card, action, at});
    }
    for (const [csrf, events] of groups) {
      for (let start = 0; start < events.length; start += 12) {
        fetch("/actions/feed", {method: "POST", credentials: "same-origin", keepalive: true,
          headers: {"Content-Type": "application/json", "X-CSRF-Token": csrf},
          body: JSON.stringify(events.slice(start, start + 12))}).catch(() => {});
      }
    }
  }
  function enqueue(card, action) {
    batch.push({csrf: card.dataset.csrf, card: card.dataset.activity, action, at: Date.now()});
    clearTimeout(timer);
    if (action === "open" || batch.length >= 12) flush();
    else timer = setTimeout(flush, 75);
  }
  function cancel(card) { clearTimeout(active.get(card)); active.delete(card); }
  const observer = typeof IntersectionObserver === "function" && new IntersectionObserver(entries => {
    for (const entry of entries) {
      const card = entry.target;
      cancel(card);
      if (document.hidden || !card.isConnected || sent.has(card) || entry.intersectionRatio < 0.5) continue;
      active.set(card, setTimeout(() => {
        active.delete(card);
        if (document.hidden || !card.isConnected || sent.has(card)) return;
        sent.add(card);
        observer.unobserve(card);
        enqueue(card, "exposure");
      }, 750));
    }
  }, {threshold: 0.5});
  function observe() {
    if (!observer) return;
    observer.disconnect();
    for (const card of active.keys()) cancel(card);
    if (!document.hidden) document.querySelectorAll("[data-activity][data-exposure]").forEach(card => {
      if (!sent.has(card)) observer.observe(card);
    });
  }
  document.addEventListener("click", event => {
    const link = event.target.closest(".card-link,[data-preview-open]");
    if (!link) return;
    let card = link.closest("[data-activity]");
    if (!card && link.hasAttribute("data-preview-open")) {
      const preview = link.closest(".browse-preview");
      card = Array.from(link.closest(".browse-layout").querySelectorAll("[data-activity]"))
        .find(node => node.dataset.activity === preview.dataset.previewActivity && node.querySelector(".card-link").href === link.href);
    }
    if (card && (!card.hasAttribute("data-exposure") || ["MOVIE","SERIES"].includes(card.dataset.previewKind))) enqueue(card, "open");
  }, true);
  document.addEventListener("htmx:afterSwap", observe);
  document.addEventListener("visibilitychange", () => { observe(); if (document.hidden) flush(); });
  window.addEventListener("pagehide", flush);
  observe();
})();
