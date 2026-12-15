(function () {
  "use strict";

  const routes = {ColorF0Red: "live", ColorF1Green: "search", ColorF2Yellow: "favorites", ColorF3Blue: "continue"};
  const mediaKeys = ["MediaPlay", "MediaPause", "MediaPlayPause", "MediaStop", "MediaFastForward", "MediaRewind",
    "MediaTrackNext", "MediaTrackPrevious", "ChannelUp", "ChannelDown", "PreviousChannel", "Info", "Guide", "ChannelList"];
  const digits = Array.from("0123456789");
  const REPEAT_GAP_MS = 700; // Recover from a missing keyup after a quiet interval.
  const codes = new Map(digits.map((digit, i) => [48 + i, digit]));
  for (const [code, key] of [[415,"MediaPlay"], [19,"MediaPause"], [10252,"MediaPlayPause"], [413,"MediaStop"], [412,"MediaRewind"], [417,"MediaFastForward"], [10233,"MediaTrackNext"], [10232,"MediaTrackPrevious"], [427,"ChannelUp"], [428,"ChannelDown"], [10190,"PreviousChannel"], [457,"Info"], [458,"Guide"], [10073,"ChannelList"]]) codes.set(code, key);
  Object.keys(routes).forEach((key, i) => codes.set(403 + i, key));

  function registerKeys(input) {
    if (!input) return;
    let names = mediaKeys.concat(digits, Object.keys(routes));
    try {
      const supported = input.getSupportedKeys();
      const wanted = new Set(names);
      names = supported.filter(k => wanted.has(k.name)).map(k => {
        if (Number.isInteger(k.code)) codes.set(k.code, k.name);
        return k.name;
      });
    } catch (_) { /* Older device APIs can still register individual names. */ }
    if (!names.length) return;
    function individually() {
      for (const name of names) { try { input.registerKey(name); } catch (_) {} }
    }
    if (typeof input.registerKeyBatch !== "function") { individually(); return; }
    try { input.registerKeyBatch(names, function () {}, individually); }
    catch (_) { individually(); }
  }

  function watchNetwork(win, notice, onConnectivity) {
    try {
      const net = win.webapis && win.webapis.network;
      if (!net) return;
      const states = net.NetworkState || {INTERNET_CONNECTED: 0, GATEWAY_CONNECTED: 4, GATEWAY_DISCONNECTED: 5, INTERNET_DISCONNECTED: 9};
      let online;
      function update(value) {
        if (typeof value !== "boolean" || value === online) return;
        if (!value) notice("Offline — showing saved titles");
        else if (online === false) notice("Back online");
        online = value;
        onConnectivity?.(online);
      }
      function onChange(state) {
        if (state === undefined) return;
        if (state === states.INTERNET_DISCONNECTED || state === states.GATEWAY_DISCONNECTED) update(false);
        else if (state === states.INTERNET_CONNECTED || state === states.GATEWAY_CONNECTED) update(true);
      }
      try { if (net.isConnectedToGateway) update(net.isConnectedToGateway()); } catch (_) {}
      if (typeof net.addNetworkStateChangeListener !== "function") return;
      const id = net.addNetworkStateChangeListener(onChange);
      win.addEventListener("pagehide", event => {
        if (!event.persisted) { try { net.removeNetworkStateChangeListener(id); } catch (_) {} }
      });
    } catch (_) { /* The desktop and older TVs can browse without network events. */ }
  }

  function matchesChannelNumber(item, digits) {
    return !!item && item.kind === "live" && /^[0-9]+$/.test(item.channelNumber) &&
      String(item.channelNumber).replace(/^0+(?=\d)/, "") === digits.replace(/^0+(?=\d)/, "");
  }

  function numberPad(parent, limit, label, submit, cancel) {
    const doc = parent.ownerDocument;
    const readout = doc.createElement("output");
    readout.className = "tvp-number-readout";
    readout.textContent = "—";
    parent.appendChild(readout);
    const grid = doc.createElement("div");
    grid.className = "tvp-number-pad";
    parent.appendChild(grid);
    const buttons = [];
    let value = "", physical = false;
    function set(next) {
      value = next.slice(0, limit);
      readout.textContent = value || "—";
    }
    function add(text, click) {
      const b = doc.createElement("button");
      b.type = "button";
      b.className = "tvp-button";
      b.textContent = text;
      b.onclick = click;
      grid.appendChild(b);
      buttons.push(b);
    }
    for (const digit of "123456789") add(digit, () => set(value + digit));
    add("Clear", () => set(""));
    add("0", () => set(value + "0"));
    const done = () => { if (value) submit(value); };
    const submitButton = buttons.length;
    add(label, done);
    add("Cancel", cancel);
    buttons[0].focus();
    return (key, event) => {
      if (/^[0-9]$/.test(key)) {
        if (!event.repeat) {
          set(value + key);
          physical = true;
          buttons[submitButton].focus({preventScroll: true});
        }
      } else if (key === "Enter") {
        if (!event.repeat) {
          if (physical) done();
          else if (buttons.includes(doc.activeElement)) doc.activeElement.click();
        }
      } else if (key === "Backspace") {
        if (!event.repeat) { if (value) set(value.slice(0, -1)); else cancel(); }
      } else if (["Back", "Escape", "BrowserBack"].includes(key)) {
        if (!event.repeat) cancel();
      } else if (key === "Tab") {
        physical = false;
        const pos = buttons.indexOf(doc.activeElement);
        const next = pos < 0 ? 0 : (pos + (event.shiftKey ? -1 : 1) + buttons.length) % buttons.length;
        buttons[next].focus({preventScroll: true});
      } else if (["ArrowLeft", "ArrowRight", "ArrowUp", "ArrowDown"].includes(key)) {
        physical = false;
        const pos = Math.max(0, buttons.indexOf(doc.activeElement));
        const col = pos % 3;
        let next = pos;
        if (key === "ArrowLeft" && col > 0) next = pos - 1;
        else if (key === "ArrowRight" && col < 2 && pos + 1 < buttons.length) next = pos + 1;
        else if (key === "ArrowUp" && pos >= 3) next = pos - 3;
        else if (key === "ArrowDown" && pos + 3 < buttons.length) next = pos + 3;
        buttons[next].focus({preventScroll: true});
      } else {
        return false;
      }
      return true;
    };
  }

  // OK on a card with a hold action (My Shows: hold OK to save a title). A hold needs evidence
  // that the key is really held: auto-repeat keydowns for holdMs, or the keyup coming
  // releaseMs or more after the press. A shorter press opens the card the press began on, even
  // if a refresh moved focus meanwhile. A press whose keyup is lost, with no repeats, opens
  // after lostMs; it never toggles. While the key stays down (repeats, or keydowns closer than
  // repeatMs on an engine that doesn't flag them) nothing else starts, so a hold that removed
  // a card can't go on to remove its neighbour.
  function okPress({hold, press, begin, holdMs = 500, releaseMs = 550, lostMs = 1500, repeatMs = REPEAT_GAP_MS,
    now = () => Date.now(), later = setTimeout, cancel = clearTimeout}) {
    let current = null;
    function act(state, held) {
      state.done = true;
      cancel(state.timer);
      if (!state.node.isConnected) return;
      try { (held ? hold : press)(state.node); } catch (_) { /* The card's own action reports its errors. */ }
    }
    return {
      // A keydown of OK. `node` is the focused card when it has a hold action, else null.
      // True when this keydown belongs to a press here (the caller does nothing more).
      down(node, repeat) {
        const at = now(), state = current;
        if (state && (repeat || at - state.last < repeatMs)) {
          state.last = at;
          state.repeats = true;
          if (!state.done && at - state.start >= holdMs) act(state, true);
          return true;
        }
        if (state) { cancel(state.timer); current = null; }      // its keyup never came
        if (repeat || !node) return false;
        const next = current = {node, start: at, last: at, repeats: false, done: false};
        next.timer = later(() => {
          if (current !== next || next.repeats || next.done) return;
          current = null;
          act(next, false);
        }, lostMs);
        try { begin?.(node); } catch (_) { /* A prefetch never blocks the press. */ }
        return true;
      },
      // A keyup of OK. True when it ended a press here.
      up() {
        const state = current;
        if (!state) return false;
        current = null;
        cancel(state.timer);
        if (!state.done) act(state, now() - state.start >= releaseMs);
        return true;
      },
      cancel() { if (current) { cancel(current.timer); current = null; } },
      pending: () => !!current
    };
  }

  const navigationCodes = {13:"Enter", 27:"Back", 37:"ArrowLeft", 38:"ArrowUp", 39:"ArrowRight", 40:"ArrowDown",
    10009:"Back", 65376:"Done", 65385:"Cancel"};
  function keyName(event) {
    const name = navigationCodes[event.keyCode] || codes.get(event.keyCode) || event.key;
    return name === "Escape" || name === "BrowserBack" ? "Back" : name;
  }

  // Register the visible surfaces in input order. Swap the array on registration
  // so a sheet opened or closed by this key never receives the same press again.
  function input(doc) {
    const layers = ["prompt", "ambient", "reminder", "dialog", "text", "page"];
    let owners = [], lastToggle = -Infinity;
    function keyUp(event) {
      if (keyName(event) === "MediaPlayPause") lastToggle = -Infinity;
    }
    function dispatch(event) {
      const key = keyName(event);
      // A hold can begin on the corner window and repeat on the full-screen player.
      // As with OK, some remotes omit repeat. Keyup always permits an immediate second tap.
      let heldToggle = false;
      if (key === "MediaPlayPause") {
        heldToggle = event.repeat || event.timeStamp - lastToggle < REPEAT_GAP_MS;
        lastToggle = event.timeStamp;
      }
      if (heldToggle || key === "Back" && event.repeat) {
        event.preventDefault();
        event.stopImmediatePropagation();
        return;
      }
      for (const owner of owners) {
        if (event.defaultPrevented || event.cancelBubble) return;
        owner.handle(event, key);
      }
    }
    return {listen(layer, handle) {
      const owner = {order: layers.indexOf(layer), handle};
      if (!owners.length) {
        doc.addEventListener("keydown", dispatch, true);
        doc.addEventListener("keyup", keyUp, true);
      }
      owners = [...owners, owner].sort((a, b) => a.order - b.order);
      return () => {
        owners = owners.filter(entry => entry !== owner);
        if (!owners.length) {
          doc.removeEventListener("keydown", dispatch, true);
          doc.removeEventListener("keyup", keyUp, true);
          lastToggle = -Infinity;
        }
      };
    }};
  }

  const api = {registerKeys, watchNetwork, matchesChannelNumber, numberPad, okPress, routes, keyName};
  if (typeof module !== "undefined" && module.exports) module.exports = {...api, input};
  if (typeof window !== "undefined") window.TVNative = {...api, input: input(window.document)};
}());
