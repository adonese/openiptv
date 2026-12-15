/* Settings as a TV page: sections on the left, the chosen section's rows on the right.
 *
 * The controls themselves stay in index.html with their ids, wired by launch.js; this
 * module only arranges them. Each `.set-section[data-section]` in the pane becomes an
 * entry in the column while it has something to show. Moving onto a section shows it;
 * Right or OK enters its rows; Left (from the rows' left edge) and Back return to the
 * section; Back again leaves for the menu. The pane slides by transform like browse.
 * Rows read "label · value" with an optional hint line under the label; their
 * accessible name stays the full "label · value".
 *
 * An empty TV opens on a welcome page that explains the two ways in (phone sign-in or a
 * provider typed with the remote); "form" setup shows only the provider form.
 * Software raster: flat fills and borders only, one sliding layer.
 */
(function (root) {
  "use strict";
  const focusable = 'button:enabled:not([hidden]),input:enabled:not([type="hidden"]),[tabindex="0"]';

  function visible(node) {
    return !!node && node.getClientRects().length > 0 && !node.closest("[hidden]");
  }

  // "Match alerts" + "On" as two spans; the name a screen reader or test hears is
  // "Match alerts · On". A row without a value is just its label. The hint (a string,
  // else the row's data-hint) is a muted line under the label that says what OK does.
  function setRow(node, label, value, hint) {
    if (!node) return;
    const doc = node.ownerDocument;
    const help = hint == null ? node.dataset && node.dataset.hint : hint;
    node.textContent = "";
    const text = doc.createElement("span");
    text.className = "set-text";
    const name = doc.createElement("span");
    name.className = "set-label";
    name.textContent = label;
    text.appendChild(name);
    if (help) {
      const line = doc.createElement("span");
      line.className = "set-hint";
      line.textContent = help;
      text.appendChild(line);
    }
    node.appendChild(text);
    if (value) {
      const current = doc.createElement("span");
      current.className = "set-value";
      current.textContent = value;
      node.appendChild(current);
    }
    node.setAttribute("aria-label", value ? label + " · " + value : label);
    if (help) node.setAttribute("aria-description", help);
    else node.removeAttribute("aria-description");
  }

  // A right-hand sheet that asks before something can't be undone. Focus starts on the
  // safe choice; Back is the same as the safe choice. Works over any page (the focus
  // engine's dialog owner takes the keys), so the account screen uses it too.
  function confirm(doc, {title, body, confirmLabel, cancelLabel, opener, onConfirm, onCancel}) {
    const TVFocus = root.TVFocus;
    const panel = doc.createElement("div");
    panel.className = "lib-sheet set-sheet set-confirm";
    panel.setAttribute("role", "alertdialog");
    panel.setAttribute("aria-modal", "true");
    panel.setAttribute("aria-label", title);
    const heading = doc.createElement("h2");
    heading.textContent = title;
    panel.appendChild(heading);
    if (body) {
      const text = doc.createElement("p");
      text.className = "set-confirm-body";
      text.textContent = body;
      panel.appendChild(text);
    }
    const list = doc.createElement("div");
    list.className = "set-sheet-list";
    let done = false, release;
    function finish(confirmed) {
      if (done) return;
      done = true;
      panel.remove();
      release?.();
      if (opener && opener.isConnected && visible(opener)) {
        if (TVFocus) TVFocus.focus(opener); else opener.focus();
      }
      if (confirmed) onConfirm?.(); else onCancel?.();
    }
    function row(label, confirmed) {
      const button = doc.createElement("button");
      button.type = "button";
      button.className = "lib-sheet-row set-choice" + (confirmed ? " set-danger" : "");
      button.textContent = label;
      button.addEventListener("click", () => finish(confirmed));
      list.appendChild(button);
      return button;
    }
    const safe = row(cancelLabel || "Cancel", false);
    row(confirmLabel || "Continue", true);
    list.tvNavigate = (direction, active) => {
      if (direction[0] !== 0) return true;
      const rows = Array.from(list.children);
      return rows[rows.indexOf(active) + direction[1]] || true;
    };
    panel.appendChild(list);
    doc.body.appendChild(panel);
    release = TVFocus?.ownDialog(panel, () => finish(false));
    if (TVFocus) TVFocus.focus(safe); else safe.focus();
    // close() is the safe answer; dismiss() just takes the sheet away (the page is leaving).
    function dismiss() {
      if (done) return;
      done = true;
      panel.remove();
      release?.();
    }
    return {panel, close: () => finish(false), dismiss};
  }

  function create(options) {
    const host = options.root;
    const doc = host.ownerDocument;
    const column = host.querySelector(".set-sections");
    const pane = host.querySelector(".set-pane");
    const welcome = host.querySelector(".set-welcome");
    const sections = Array.from(host.querySelectorAll(".set-section[data-section]"));
    const TVFocus = () => root.TVFocus;
    let current = null, sheet = null, setupMode = false;
    const SETUP = ["providers"];

    function controls(scope) {
      return Array.from(scope.querySelectorAll(focusable)).filter(visible);
    }
    // About builds its info rows on selection. Other sections need a control to reach. The
    // section's own `hidden` (another section is showing) doesn't count.
    function available(section) {
      if (section.dataset.section === "about" && options.onSection) return true;
      return Array.from(section.querySelectorAll(focusable)).some(node => {
        const hidden = node.closest("[hidden]");
        return !hidden || hidden === section;
      });
    }
    function entry(id) {
      return column.querySelector('[data-section="' + id + '"]');
    }

    function show(id) {
      const next = sections.find(section => section.dataset.section === id && available(section)) ||
        sections.find(available) || null;
      current = next && next.dataset.section;
      for (const section of sections) {
        section.hidden = setupMode ? !SETUP.includes(section.dataset.section) : section !== next;
      }
      for (const button of column.children) button.setAttribute("aria-selected", String(button.dataset.section === current));
      if (TVFocus()) TVFocus().place(pane, 0, true);
      if (current) options.onSection?.(current);
      return current;
    }

    // Rebuild the column from what each section currently holds.
    function refresh(wanted = current) {
      const hadFocus = column.contains(doc.activeElement);
      const fragment = doc.createDocumentFragment();
      for (const section of sections) {
        if (!available(section)) continue;
        const button = doc.createElement("button");
        button.type = "button";
        button.className = "set-entry";
        button.setAttribute("role", "tab");
        button.dataset.section = section.dataset.section;
        button.textContent = section.dataset.title;
        button.addEventListener("focus", () => { if (current !== section.dataset.section) show(section.dataset.section); });
        button.addEventListener("click", () => enter());
        fragment.appendChild(button);
      }
      column.textContent = "";
      column.appendChild(fragment);
      show(wanted);
      if (hadFocus) focusSection();
    }

    // Into the rows: where the viewer last was in this section, else its first control.
    function enter() {
      const section = sections.find(s => s.dataset.section === current);
      if (!section) return false;
      const last = section.tvLast;
      const target = last && section.contains(last) && visible(last) && last.matches(focusable) ? last : controls(section)[0];
      if (!target) return false;
      focus(target);
      return true;
    }

    function focus(node) {
      if (!node) return;
      if (TVFocus()) TVFocus().focus(node);
      else node.focus();
    }

    function focusSection(id) {
      if (id) show(id);
      const button = entry(current);
      if (!visible(button)) return false;
      focus(button);
      return doc.activeElement === button;
    }

    // The nearest control in a direction inside one container (the pane has few controls).
    function nearest(scope, active, direction) {
      const origin = active.getBoundingClientRect();
      const x = (origin.left + origin.right) / 2, y = (origin.top + origin.bottom) / 2;
      const horizontal = direction[0] !== 0;
      let best = null, score = Infinity;
      for (const node of controls(scope)) {
        if (node === active) continue;
        const box = node.getBoundingClientRect();
        const dx = (box.left + box.right) / 2 - x, dy = (box.top + box.bottom) / 2 - y;
        const forward = dx * direction[0] + dy * direction[1];
        if (forward <= 1) continue;
        const overlap = horizontal ? Math.max(0, box.top - origin.bottom, origin.top - box.bottom) :
          Math.max(0, box.left - origin.right, origin.left - box.right);
        if (horizontal && overlap) continue;              // Left/Right stay on the same line
        const value = forward + overlap * 3 + Math.abs(horizontal ? dy : dx) * .3;
        if (value < score) { best = node; score = value; }
      }
      return best;
    }

    column.tvNavigate = (direction, active) => {
      const buttons = Array.from(column.children);
      if (direction[0] < 0) return (TVFocus() && TVFocus().exitLeft()) || true;
      if (direction[0] > 0) return enter() || true;
      const next = buttons[buttons.indexOf(active) + direction[1]];
      if (next) return next;
      return (direction[1] > 0 && TVFocus()?.exitDown?.()) || true; // the list doesn't wrap
    };
    column.dataset.navEntry = '[aria-selected="true"]';
    // Entering a choice group (the provider type) lands on its selected choice, not on
    // whichever chip happens to sit above the field; entering a row of actions lands on its
    // first, primary one (▼ from Password or Show is Connect, never Back: critic C17).
    function landing(next, active) {
      const group = next.closest('[role="group"]');
      if (group && !group.contains(active)) {
        const pressed = group.querySelector('[aria-pressed="true"]');
        return pressed && visible(pressed) ? pressed : next;
      }
      const row = next.closest(".actions");
      if (row && !row.contains(active)) return controls(row)[0] || next;
      return next;
    }
    pane.tvNavigate = (direction, active) => {
      const section = active.closest(".set-section");
      if (!section) return null;
      const next = nearest(setupMode ? pane : section, active, direction);
      if (next) return landing(next, active);
      if (direction[0] < 0 && !setupMode && !active.closest("#connection")) return entry(current) || true;
      return (direction[1] > 0 && TVFocus()?.exitDown?.()) || true; // nothing beyond the section's edge
    };
    if (welcome) {
      // Two side-by-side choices: Left/Right between them, nothing above or below.
      welcome.tvNavigate = (direction, active) => {
        const paths = controls(welcome);
        if (direction[1] !== 0) return true;
        return paths[paths.indexOf(active) + direction[0]] || true;
      };
    }
    for (const section of sections) section.dataset.navMemory = "";

    // A right-hand sheet. Omit pick for a read-only list navigated with Up/Down.
    function choose({title, choices, selected, pick, opener}) {
      close(false);
      const panel = doc.createElement("div");
      panel.className = "lib-sheet set-sheet";
      panel.setAttribute("role", "dialog");
      panel.setAttribute("aria-modal", "true");
      panel.setAttribute("aria-label", title);
      const heading = doc.createElement("h2");
      heading.textContent = title;
      panel.appendChild(heading);
      const clip = doc.createElement("div");
      clip.className = "lib-sheet-clip";
      const list = doc.createElement("div");
      list.className = "lib-sheet-list set-sheet-list";
      list.dataset.scroll = "y";
      list.dataset.scrollMode = "transform";
      for (const choice of choices) {
        const row = doc.createElement(pick ? "button" : "div");
        row.className = "lib-sheet-row set-choice";
        row.textContent = choice.label;
        if (pick) {
          row.type = "button";
          row.setAttribute("aria-pressed", String(choice.value === selected));
          row.addEventListener("click", () => { close(true); pick(choice.value); });
        } else row.tabIndex = 0;
        list.appendChild(row);
      }
      clip.appendChild(list);
      panel.appendChild(clip);
      list.tvNavigate = (direction, active) => {
        if (direction[0] !== 0) return true;
        const rows = Array.from(list.children);
        return rows[rows.indexOf(active) + direction[1]] || true;
      };
      doc.body.appendChild(panel);
      sheet = {panel, opener, release: TVFocus()?.ownDialog(panel, () => close(true))};
      focus(list.querySelector('[aria-pressed="true"]') || list.firstElementChild);
      return panel;
    }
    // The same sheet slot asks before Forget, Sign out and other one-way actions.
    function ask(settings) {
      close(false);
      let handle;
      const finish = fn => () => { if (sheet && sheet.panel === handle.panel) sheet = null; fn?.(); };
      handle = confirm(doc, Object.assign({}, settings, {onConfirm: finish(settings.onConfirm), onCancel: finish(settings.onCancel)}));
      sheet = {panel: handle.panel, close: handle.close, dismiss: handle.dismiss};
      return handle.panel;
    }
    function close(refocus) {
      if (!sheet) return false;
      const {panel, opener, release} = sheet;
      if (sheet.close) {
        const asked = sheet;
        if (refocus) asked.close();
        else { sheet = null; asked.dismiss(); }
        return true;
      }
      sheet = null;
      panel.remove();
      release?.();
      if (refocus) {
        if (opener && opener.isConnected && visible(opener)) focus(opener);
        else focusSection();
      }
      return true;
    }

    // Back inside Settings: close a sheet, else rows → their section. False means the
    // caller should leave Settings (to the menu).
    function back() {
      if (close(true)) return true;
      const active = doc.activeElement;
      if (active && pane.contains(active) && !setupMode) return focusSection();
      return false;
    }

    // About: plain facts, never a token, password or account address. A row is
    // [label, value] or [label, value, tone] where tone is "ok" or "warn".
    function about(rows) {
      const list = host.querySelector("#about-rows");
      if (!list) return;
      const old = new Map(Array.from(list.children, row => [row.dataset.fact, row]));
      let before = null;
      for (const [label, value, tone] of rows.slice().reverse()) {
        if (!value) continue;
        let row = old.get(label);
        if (!row) {
          row = doc.createElement("div");
          row.className = "set-row is-info";
          row.tabIndex = 0;
          row.dataset.fact = label;
        }
        if (tone) row.dataset.tone = tone; else delete row.dataset.tone;
        setRow(row, label, value, "");
        // Keep the given order whatever arrived first.
        if (row.nextSibling !== before || row.parentNode !== list) list.insertBefore(row, before);
        before = row;
        old.delete(label);
      }
      let lostFocus = false;
      for (const row of old.values()) {
        if (row === doc.activeElement || row.contains(doc.activeElement)) lostFocus = true;
        row.remove();
      }
      if (lostFocus) focus(list.firstElementChild || entry(current));
    }

    // First run: "welcome" (two ways in), "form" (just the provider form), or off.
    function setup(mode, preferred) {
      const next = mode === true ? "form" : mode || false;
      setupMode = next === "form";
      host.classList.toggle("is-setup", setupMode);
      host.classList.toggle("is-welcome", next === "welcome");
      if (welcome) welcome.hidden = next !== "welcome";
      if (next === "welcome" && welcome) focus(controls(welcome)[0]);
      else if (setupMode) show("providers");
      else refresh(preferred);
    }

    return {refresh, show, enter, focusSection, back, choose, ask, close, about, setup, setRow,
      current: () => current, isOpen: () => !!sheet};
  }

  // Bytes as "820 KB" / "1.4 MB".
  function size(bytes) {
    if (!(bytes >= 0)) return "";
    if (bytes < 1024 * 1024) return Math.max(1, Math.round(bytes / 1024)) + " KB";
    if (bytes < 1024 * 1024 * 1024) return (bytes / 1048576).toFixed(1) + " MB";
    return (bytes / 1073741824).toFixed(1) + " GB";
  }

  // What this widget keeps in localStorage (UTF-16, two bytes a character).
  function localBytes(storage) {
    let total = 0;
    try {
      for (let i = 0; i < storage.length; i++) {
        const key = storage.key(i);
        total += (key.length + (storage.getItem(key) || "").length) * 2;
      }
    } catch (_) { return -1; }
    return total;
  }

  // The installed widget's version (config.xml), from Tizen when it is there, else the
  // build's meta tag (prepare.py), else none.
  function version(win) {
    try {
      const app = win.tizen && win.tizen.application;
      const info = app && (app.getAppInfo ? app.getAppInfo() : app.getCurrentApplication().appInfo);
      if (info && info.version) return String(info.version);
    } catch (_) { /* Not on a TV. */ }
    const meta = win.document.querySelector('meta[name="openiptv-version"]');
    return meta && meta.content || "";
  }

  // What the remote typed into the address field, made into a web address. The on-screen
  // keyboard makes "http://" the slowest part, so a bare "provider.example:8080" gets it.
  function address(text) {
    const value = String(text == null ? "" : text).trim();
    // Spaces mean a typo, not an address: leave it for the address check to refuse.
    if (!value || /\s/.test(value)) return value;
    if (/^[a-z][a-z0-9+.-]*:\/\//i.test(value)) return value.replace(/^https?:\/\//i, m => m.toLowerCase());
    if (/^\/\//.test(value)) return "http:" + value;
    return "http://" + value;
  }

  // The host a viewer recognises: "provider.example:8080", never a path or login.
  function hostOf(config) {
    try { return new URL((config && (config.url || config.baseUrl)) || "").host; }
    catch (_) { return ""; }
  }

  // A provider check or form error, in words a viewer can act on, and the field to fix.
  // `filled` says which fields have text, so a missing login names the empty one.
  function connectionError(error, kind, host, filled) {
    const raw = String(error && error.message || error || "");
    const place = host || (kind === "playlist" ? "the playlist" : "the provider");
    const have = filled || {};
    if (/username and password/i.test(raw) && (have.username || have.password)) {
      return have.username ? {field: "password", message: "Enter the password from your provider."} :
        {field: "username", message: "Enter the username from your provider."};
    }
    const rules = [
      [/username and password/i, "username", "Enter the username and password from your provider."],
      [/address starting with|HTTP or HTTPS provider address|playlist address/i, "address",
        have.address ? (kind === "playlist" ? "That doesn’t look like a playlist link. Check for spaces or typos." :
          "That doesn’t look like a server address. Check for spaces or typos; it usually looks like provider.example:8080.") :
        kind === "playlist" ? "Enter the playlist link from your provider, for example provider.example/playlist.m3u." :
          "Enter the server address from your provider, for example provider.example:8080."],
      [/M3U channel list or an HLS manifest URL/i, "address", "That link is a single video. Enter the playlist link (it usually ends in .m3u or .m3u8)."],
      [/invalid login/i, "address", "The link’s login couldn’t be read. Enter the server address, username and password separately."],
      [/rejected this login|did not confirm this login/i, "password", "The provider didn’t accept this username and password. Check both and try again."],
      [/subscription is inactive/i, "username", "The provider says this subscription has expired or is switched off. Contact your provider to renew it."],
      [/timed out/i, "address", place + " didn’t answer in time. Check the address and try again."],
      [/Could not reach/i, "address", "Couldn’t reach " + place + ". Check the address and port, and that the TV is online."],
      [/HTTP (\d+)/i, "address", null],
      [/unreadable response/i, "address", place + " answered, but not like an Xtream server. Check the address, or choose M3U playlist."],
      [/did not return an M3U/i, "address", "That link didn’t return a channel list. Check that it’s the M3U link from your provider."],
      [/no playable entries/i, "address", "The playlist is empty, or none of its channels can play on this TV."],
      [/could not save this provider/i, "", "This TV couldn’t save the provider. Free up some space and try again."],
    ];
    for (const [pattern, field, message] of rules) {
      const match = pattern.exec(raw);
      if (!match) continue;
      if (message) return {field, message};
      if (/HTTP/.test(pattern.source)) return {field, message: place + " answered with an error (HTTP " + match[1] + "). " +
        (kind === "playlist" ? "Check the link." : "Check the address; it’s usually just the server and port.")};
      return {field, message: raw};
    }
    return {field: "address", message: raw || "Couldn’t connect to " + place + ". Check the details and try again."};
  }

  const MONTHS = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"];
  const two = n => (n < 10 ? "0" : "") + n;
  // "14 Mar 2027" in the TV's own time zone.
  function day(ms) {
    if (!(ms > 0)) return "";
    const d = new Date(ms);
    return d.getDate() + " " + MONTHS[d.getMonth()] + " " + d.getFullYear();
  }
  // "Today at 19:42", "Yesterday at 08:10", else "28 Nov at 08:10".
  function when(ms, now) {
    if (!(ms > 0)) return "";
    const d = new Date(ms), today = new Date(now == null ? Date.now() : now);
    const midnight = new Date(today.getFullYear(), today.getMonth(), today.getDate()).getTime();
    const time = two(d.getHours()) + ":" + two(d.getMinutes());
    if (ms >= midnight) return "Today at " + time;
    if (ms >= midnight - 86400000) return "Yesterday at " + time;
    return d.getDate() + " " + MONTHS[d.getMonth()] + (d.getFullYear() !== today.getFullYear() ? " " + d.getFullYear() : "") + " at " + time;
  }
  // A subscription end: "Active until 14 Mar 2027", "Ends in 5 days · 4 Dec 2026", "Expired".
  function expiry(ms, now) {
    if (!(ms > 0)) return "";
    const at = now == null ? Date.now() : now;
    if (ms <= at) return "Expired " + day(ms);
    const date = t => { const d = new Date(t); return new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime(); };
    const days = Math.round((date(ms) - date(at)) / 86400000);
    if (days <= 14) return (days <= 0 ? "Ends today" : days === 1 ? "Ends tomorrow" : "Ends in " + days + " days") + " · " + day(ms);
    return "Active until " + day(ms);
  }

  const api = {create, setRow, confirm, size, localBytes, version, address, hostOf, connectionError, day, when, expiry};
  if (typeof module !== "undefined" && module.exports) module.exports = api;
  if (root) root.TVSettings = api;
})(typeof window !== "undefined" ? window : globalThis);
