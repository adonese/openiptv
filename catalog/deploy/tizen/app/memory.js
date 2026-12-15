// A library belongs to one viewer/source. Release its platform listener on teardown.
(function (win) {
  "use strict";
  function restored(event) {
    const img = event.currentTarget;
    img.classList.add("is-loaded");
    img.parentElement?.classList.add("has-art");
  }
  function watch(root, trim, releasePosters) {
    const api = win.tizen && win.tizen.systeminfo;
    let id, active = true, visibility, removals;
    const watching = new Set();
    function reset() {
      if (visibility) visibility.disconnect();
      if (removals) removals.disconnect();
      watching.clear();
      visibility = removals = null;
    }
    function forget(img) {
      watching.delete(img);
      visibility.unobserve(img);
    }
    function artwork() {
      if (!win.IntersectionObserver || !win.MutationObserver) return;
      if (!visibility) {
        visibility = new IntersectionObserver(entries => {
          for (const {target:img, isIntersecting} of entries) {
            if (!watching.has(img)) continue;
            if (!root.contains(img)) { forget(img); continue; }
            const focused = document.activeElement;
            if (isIntersecting || (focused !== document.body && focused?.contains(img))) {
              if (img.dataset.memorySrc) {
                img.addEventListener("load", restored, {once:true});
                img.src = img.dataset.memorySrc;
                delete img.dataset.memorySrc;
              }
              forget(img);
            } else if (img.hasAttribute("src")) {
              img.dataset.memorySrc = img.getAttribute("src");
              img.removeAttribute("src");
              img.classList.remove("is-loaded");
              img.parentElement.classList.remove("has-art");
            }
          }
          if (!watching.size) reset();
        });
        // A virtual grid can replace cards while staying on the same screen.
        removals = new MutationObserver(() => {
          for (const img of watching) if (!root.contains(img)) forget(img);
          if (!watching.size) reset();
        });
        removals.observe(root, {subtree:true, childList:true});
      }
      for (const img of root.querySelectorAll(".lib-art img[src], .lib-backdrop img[src]")) {
        if (!watching.has(img)) { watching.add(img); visibility.observe(img); }
      }
      if (!watching.size) reset();
    }
    try {
      if (typeof api?.addPropertyValueChangeListener === "function") {
        id = api.addPropertyValueChangeListener("MEMORY", value => {
          if (active && value?.status === "WARNING") {
            win.TVPlayerLog?.record("warning");
            releasePosters?.(); trim(); artwork();
          }
        });
      }
    } catch (_) { /* Some runtimes expose SystemInfo without this property. */ }
    return {reset, close() {
      active = false;
      reset();
      if (id != null) {
        try { api.removePropertyValueChangeListener(id); } catch (_) {}
        id = null;
      }
    }};
  }
  win.TVMemory = {watch};
})(window);
