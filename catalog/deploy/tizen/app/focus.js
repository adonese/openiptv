/* Remote focus engine: container handlers first, geometric search as the fallback.
 *
 * Containers opt in by setting `node.tvNavigate = (direction, active) => target`.
 * A returned element receives focus; `true` means the container handled the key;
 * `null`/`undefined` lets the next ancestor or the geometric search decide.
 * `[data-nav-memory]` groups remember their last focused descendant, so moving
 * back into a rail or grid returns to the same title instead of the nearest one.
 * Scrollers marked `data-scroll="x"` or `"y"` keep the focused control in view
 * without native focus scrolling, which jumps and is slow on TV engines.
 */
(function () {
  "use strict";

  const selector = 'button:enabled,input:enabled:not([type="hidden"]),[tabindex="0"]';
  let fast = false, scopeOf = () => document;
  const dialogs = [];
  function ownDialog(panel, back) {
    const owner = {panel, back};
    dialogs.push(owner);
    return () => {
      const index = dialogs.indexOf(owner);
      if (index >= 0) dialogs.splice(index, 1);
    };
  }
  function dialog() {
    for (let i = dialogs.length - 1; i >= 0; i--) {
      const owner = dialogs[i];
      if (owner.panel.isConnected && !owner.panel.hidden && (!owner.panel.matches("dialog") || owner.panel.open)) return owner;
    }
    return undefined;
  }

  function visible(node) {
    return node.getClientRects().length > 0 && !node.closest("[hidden]");
  }

  function focusable(node) {
    return !!node && node.nodeType === 1 && node.matches(selector) && visible(node);
  }

  // One rect read per control: display:none (including [hidden] ancestors) has an empty box.
  // This is the slow path on a TV (about 25 ms for 380 controls), so containers resolve
  // the common moves before it runs.
  function nearest(active, direction, scope) {
    const controls = scope.querySelectorAll(selector);
    const inScope = active && active !== document.body && scope.contains(active);
    const origin = inScope ? active.getBoundingClientRect() : null;
    if (!origin || (!origin.width && !origin.height)) {
      for (const node of controls) {
        const box = node.getBoundingClientRect();
        if (box.width || box.height) return node;
      }
      return null;
    }
    const horizontal = direction[0] !== 0;
    const x = (origin.left + origin.right) / 2, y = (origin.top + origin.bottom) / 2;
    // Entry groups such as the menu rail are entered with Left only, never by Up/Down
    // from the page beside them.
    const fenced = !horizontal && !(active.closest && active.closest("[data-nav-entry]"));
    let best = null, score = Infinity;
    for (const node of controls) {
      if (node === active) continue;
      if (fenced && node.closest("[data-nav-entry]")) continue;
      const box = node.getBoundingClientRect();
      if (!box.width && !box.height) continue;
      const dx = (box.left + box.right) / 2 - x, dy = (box.top + box.bottom) / 2 - y;
      const forward = dx * direction[0] + dy * direction[1];
      if (forward <= 1) continue;
      const cross = horizontal ? Math.max(0, box.top - origin.bottom, origin.top - box.bottom) :
        Math.max(0, box.left - origin.right, origin.left - box.right);
      if (horizontal && cross) continue;
      const gap = horizontal ? Math.max(0, box.left - origin.right, origin.left - box.right) :
        Math.max(0, box.top - origin.bottom, origin.top - box.bottom);
      const value = gap + cross * 3 + forward * .01 + Math.abs(horizontal ? dy : dx) * .1;
      if (value < score) { best = node; score = value; }
    }
    return best;
  }

  function remembered(target, active) {
    // Entering a group like the navigation rail lands on its preferred control.
    const entry = target.closest("[data-nav-entry]");
    if (entry && !entry.contains(active)) {
      const preferred = entry.querySelector(entry.dataset.navEntry);
      if (focusable(preferred)) return preferred;
    }
    const group = target.closest("[data-nav-memory]");
    if (!group || group.contains(active)) return target;
    const last = group.tvLast;
    return last && last !== target && group.contains(last) && focusable(last) ? last : target;
  }

  // Distance from the start of `track` to `node`, from layout offsets (transforms ignored).
  function along(node, track, axis) {
    let pos = 0, n = node;
    while (n && n !== track) {
      // Windowed grids translate their first rendered row to its logical position.
      pos += axis === "x" ? n.offsetLeft : n.offsetTop + (n.tvVirtualTop || 0);
      n = n.offsetParent;
    }
    return n === track ? pos : null;
  }

  // Move a track inside its clipping parent with a compositor-only transform.
  function place(track, offset, instant) {
    const axis = track.dataset.scroll;
    track.tvOffset = offset;
    if (track.tvInstantFrame) { cancelAnimationFrame(track.tvInstantFrame); track.tvInstantFrame = 0; }
    if (instant) track.classList.add("tv-instant");
    track.style.transform = axis === "x" ? "translate3d(" + (-offset) + "px,0,0)" : "translate3d(0," + (-offset) + "px,0)";
    if (instant) {
      // Wait two frames so the snapped transform paints before transitions re-enable.
      track.tvInstantFrame = requestAnimationFrame(() => {
        track.tvInstantFrame = requestAnimationFrame(() => {
          track.tvInstantFrame = 0;
          track.classList.remove("tv-instant");
        });
      });
    }
    track.dispatchEvent(new Event("tvscroll"));
  }

  // overflow:hidden scrollers are not composited, so a smooth scroll repaints every
  // frame on the TV's main thread (50–150 ms tasks on the QN85D). Tracks marked
  // data-scroll-mode="transform" slide with a transform instead.
  function slide(track, node, axis) {
    const clip = track.parentElement;
    const view = axis === "x" ? clip.clientWidth : clip.clientHeight;
    const offset = track.tvOffset || 0;
    let next = offset;
    const anchor = track.dataset.scrollAnchor;
    if (anchor !== undefined) {
      const row = node.closest("[data-nav-row]") || node;
      const top = along(row, track, axis);
      if (top === null) return;
      next = top - view * Number(anchor);
    } else {
      const pos = along(node, track, axis);
      if (pos === null) return;
      const size = axis === "x" ? node.offsetWidth : node.offsetHeight;
      const room = axis === "x" ? Math.min(view * .12, 220) : Math.min(view * .18, 180);
      if (pos - room < offset) next = pos - room;
      else if (pos + size + room > offset + view) next = pos + size + room - view;
    }
    if (!offset && next < 1) return;
    const total = axis === "x" ? track.scrollWidth : track.scrollHeight;
    next = Math.max(0, Math.min(next, Math.max(0, total - view)));
    if (Math.abs(next - offset) >= 1) place(track, next);
  }

  // Keep the focused control inside each marked scroller with room to see what's next.
  function reveal(node) {
    for (let scroller = node.parentElement; scroller; scroller = scroller.parentElement) {
      const axis = scroller.dataset && scroller.dataset.scroll;
      if (!axis) continue;
      if (scroller.dataset.scrollMode === "transform") { slide(scroller, node, axis); continue; }
      const behavior = fast || scroller.dataset.scrollInstant !== undefined ? "auto" : "smooth";
      if (axis === "x") {
        const peek = Math.min(scroller.clientWidth * .12, 220);
        const view = scroller.scrollLeft;
        const box = node.getBoundingClientRect(), frame = scroller.getBoundingClientRect();
        const left = box.left - frame.left - scroller.clientLeft + view;
        const right = left + box.width;
        let next = view;
        if (left - peek < view) next = Math.max(0, left - peek);
        else if (right + peek > view + scroller.clientWidth) next = right + peek - scroller.clientWidth;
        if (Math.abs(next - view) > 1) scroller.scrollTo({left: next, behavior});
      } else {
        const box = node.getBoundingClientRect(), frame = scroller.getBoundingClientRect();
        const anchor = scroller.dataset.scrollAnchor;
        let delta = 0;
        if (anchor !== undefined) {
          // Pin the focused row at a fixed line (e.g. under a Home stage).
          const row = node.closest("[data-nav-row]") || node;
          const top = row.getBoundingClientRect().top;
          delta = top - (frame.top + frame.height * Number(anchor));
          if (scroller.scrollTop + delta < 0) delta = -scroller.scrollTop;
        } else {
          const margin = Math.min(frame.height * .18, 180);
          if (box.top - margin < frame.top) delta = box.top - margin - frame.top;
          else if (box.bottom + margin > frame.bottom) delta = box.bottom + margin - frame.bottom;
        }
        if (Math.abs(delta) > 1) scroller.scrollTo({top: scroller.scrollTop + delta, behavior});
      }
    }
  }

  function focus(node) {
    if (!node) return false;
    node.focus({preventScroll: true});
    reveal(node);
    return true;
  }

  function move(direction) {
    const active = document.activeElement;
    const scope = dialog()?.panel || scopeOf() || document;
    if (active && active !== document.body && scope.contains(active)) {
      for (let node = active; node && node !== document.body; node = node.parentElement) {
        if (typeof node.tvNavigate === "function") {
          const result = node.tvNavigate(direction, active);
          if (result === true) return true;
          if (result && result.nodeType === 1) return focus(result);
          if (result === false) break;
        }
        if (node === scope) break;
      }
    }
    const target = nearest(active, direction, scope);
    return target ? focus(remembered(target, active)) : false;
  }

  // Horizontal rails: move by sibling order without reading every card's geometry.
  function row(node, options) {
    const settings = options || {};
    node.tvNavigate = (direction, active) => {
      if (direction[1] !== 0) return settings.vertical ? settings.vertical(direction, active) : null;
      let item = active;
      while (item && item.parentElement !== node && item.parentElement !== settings.track) item = item.parentElement;
      if (!item) return null;
      for (let next = direction[0] > 0 ? item.nextElementSibling : item.previousElementSibling; next;
        next = direction[0] > 0 ? next.nextElementSibling : next.previousElementSibling) {
        if (focusable(next)) return next;
        const child = next.querySelector(selector);
        if (focusable(child)) return child;
      }
      return settings.edge ? settings.edge(direction, active) : null;
    };
    node.dataset.navMemory = "";
    return node;
  }

  // A clip around a transform track must never scroll natively. focus() without
  // preventScroll (a <dialog> restoring focus, the engine revealing a control) scrolls
  // the overflow:hidden clip under the track's own transform and misplaces every row.
  document.addEventListener("scroll", event => {
    const clip = event.target;
    if (!clip || clip.nodeType !== 1 || !(clip.scrollTop || clip.scrollLeft)) return;
    for (let child = clip.firstElementChild; child; child = child.nextElementSibling) {
      if (child.dataset && child.dataset.scrollMode === "transform") {
        clip.scrollTop = 0;
        clip.scrollLeft = 0;
        // The engine scrolled because focus landed out of view: bring it in with the transform.
        const active = document.activeElement;
        if (active && clip.contains(active)) reveal(active);
        return;
      }
    }
  }, true);

  let focusGeneration = 0;
  document.addEventListener("focusin", event => {
    focusGeneration++;
    const group = event.target.closest && event.target.closest("[data-nav-memory]");
    for (let g = group; g; g = g.parentElement && g.parentElement.closest("[data-nav-memory]")) g.tvLast = event.target;
  }, true);

  window.TVFocus = {
    selector, move, focus, reveal, row, focusable, visible, place, ownDialog, dialog,
    generation: () => focusGeneration,
    // The geometric search inside one container, for pages that keep moves local.
    nearest: (active, direction, scope) => nearest(active, direction, scope),
    offset: track => track.dataset.scrollMode === "transform" ? track.tvOffset || 0 :
      track.dataset.scroll === "x" ? track.scrollLeft : track.scrollTop,
    setFast(value) {
      if (fast === !!value) return;
      fast = !!value;
      document.documentElement.classList.toggle("tv-fast", fast);
    },
    setScope(fn) { scopeOf = fn; },
    // Where Left/Down go from the edges of a page; the shell wires the menu and Resume/corner window.
    exitLeft: () => null,
    exitDown: () => null
  };
}());
