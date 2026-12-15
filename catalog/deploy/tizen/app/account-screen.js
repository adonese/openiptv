/* Phone approval, household selection and the owned provider for this TV.
 * `notice` is the shared toast; `confirm` asks before a one-way action (settings.js). */
(function () {
  "use strict";
  function create({root, session, sources, show, use, resume, guest, hasViewerTile, notice, confirm}) {
    let revision = 0, choosing = false, preferredSource = "";
    const current = id => revision === id;
    function node(tag, label) {
      const el = document.createElement(tag);
      el.textContent = label;
      return el;
    }
    function action(text, fn, primary) {
      const button = node("button", text);
      if (primary) button.className = "primary";
      button.type = "button";
      button.onclick = fn;
      return button;
    }
    function page(title, openingTile = false) {
      show(openingTile);
      root.classList.remove("account-picker");
      root.replaceChildren(node("h1", title));
      const body = node("div", "");
      root.appendChild(body);
      return body;
    }
    function cancel() {
      revision++;
      choosing = false;
      session.cancelLogin();
    }
    function back() {
      if (root.closest("[hidden]")) return false;
      cancel();
      if (session.status().signedIn) {
        if (!root.classList.contains("account-picker")) overview();
        else if (owned && owned.feed.scope === session.status().scope && resume?.()) return true;
        else if (!useCurrent()) guest();
      } else guest();
      return true;
    }
    let owned = null;
    function useCurrent() {
      if (!owned || owned.feed.scope !== session.status().scope) return false;
      use(owned.entry, owned.feed);
      return true;
    }
    function retry(title, detail, handler) {
      const body = page(title);
      body.append(node("p", detail), action("Try again", handler, true));
      const leave = action("Continue without an account", () => { cancel(); guest(); });
      body.append(leave);
      (body.querySelector("button.primary") || body.querySelector("button")).focus({preventScroll: true});
    }
    // The address as a viewer types it on a phone: no scheme, no trailing slash. It may
    // wrap after a slash but is never cut short: every character has to be typed.
    const typed = uri => String(uri || "").replace(/^https?:\/\//i, "").replace(/\/$/, "");
    function address(uri) {
      const strong = document.createElement("strong");
      strong.className = "account-address";
      typed(uri).split("/").forEach((part, index) => {
        if (index) strong.append("/", document.createElement("wbr"));
        strong.append(part);
      });
      return strong;
    }
    async function phone() {
      cancel();
      const id = revision, body = page("Sign in with your phone");
      const status = node("p", "Getting a sign-in code…");
      status.setAttribute("role", "status");
      status.className = "account-wait";
      window.TVBrandLoader?.wait(status);
      const stop = action("Cancel", () => { cancel(); guest(); });
      body.append(status, stop);
      stop.focus();
      try {
        const grant = await session.beginLogin();
        if (!current(id)) return;
        // Numbered steps (the scan step joins when the QR is drawn), the code, then a live
        // "waiting" line: the page moves on by itself.
        const steps = document.createElement("ol");
        steps.className = "account-steps";
        const open = document.createElement("li"), lead = document.createTextNode("On your phone, go to ");
        open.append(lead, address(grant.verificationUri), document.createTextNode(" and enter this code:"));
        steps.append(open);
        const code = node("strong", grant.userCode);
        code.className = "account-code";
        const note = node("p", "This screen continues by itself once you approve.");
        note.className = "account-note";
        status.textContent = "Waiting for you to approve on your phone…";
        window.TVBrandLoader?.wait(status);
        body.insertBefore(steps, status);
        body.insertBefore(code, status);
        body.insertBefore(note, stop);
        TVStartup.qr().then(() => {
          if (!current(id)) return;
          const qr = qrcode(0, "M");
          qr.addData(grant.verificationUriComplete);
          qr.make();
          const image = document.createElement("img");
          image.alt = "Scan to sign in on your phone";
          image.className = "account-qr";
          image.src = qr.createDataURL(5, 20);
          body.classList.add("account-has-qr");
          body.insertBefore(image, steps);
          steps.prepend(node("li", "Scan this code with your phone’s camera."));
          lead.textContent = "Or go to ";
        }).catch(() => {}); // The address and code are already usable.
        await session.waitForLogin();
        if (current(id)) await afterLogin(true);
      } catch (err) {
        if (!current(id)) return;
        retry("Sign in with your phone", err.message || "Sign-in is unavailable.", phone);
      }
    }
    async function signOut() {
      cancel();
      owned = null;
      preferredSource = "";
      await session.logout();
      notice?.("Signed out. Your profiles and favorites stay in your account.");
    }
    // Sign out asks first, with "Stay signed in" focused; Back keeps the viewer signed in.
    function askSignOut(opener) {
      if (!confirm) return signOut();
      const name = session.status().account?.name;
      confirm({title: "Sign out of OpenIPTV?", opener: opener || document.activeElement,
        body: "This TV forgets " + (name ? name + "’s" : "your") + " sign-in and goes back to the providers saved on it. " +
          "Your profiles, favorites and progress stay in your account.",
        cancelLabel: "Stay signed in", confirmLabel: "Sign out", onConfirm: () => { signOut(); }});
    }
    function profileButtons(body, state) {
      const group = node("div", "");
      group.className = "account-viewers";
      const colors = ["#62d8b0", "#66c9f2", "#e7c27c", "#f28dc0", "#b79cf7", "#f4a766", "#9eaaf6", "#7dd3b0"];
      state.profiles.forEach((profile, index) => {
        const button = action(profile.name + (profile.isKids ? " · Kids" : ""), () => {
          session.selectProfile(profile.id);
          chooseSource();
        });
        // The avatar is decoration; the button keeps the viewer's name as its label.
        const avatar = node("span", Array.from(profile.name.trim())[0] || "?");
        avatar.className = "account-avatar";
        avatar.setAttribute("aria-hidden", "true");
        avatar.style.setProperty("--avatar", colors[index % colors.length]);
        button.prepend(avatar);
        button.setAttribute("aria-pressed", String(profile.id === state.profileId));
        group.append(button);
      });
      body.append(group);
      return group.querySelector('[aria-pressed="true"]');
    }
    function addProfile() {
      cancel();
      const id = revision, body = page("Add profile"), form = node("form", "");
      form.noValidate = true;
      const name = document.createElement("input");
      name.id = "profile-name";
      name.maxLength = 40;
      name.autocomplete = "off";
      name.setAttribute("autocapitalize", "words");
      name.spellcheck = false;
      const label = node("label", "Profile name");
      label.append(name);
      const intro = node("p", "Each profile keeps its own favorites, progress and recommendations.");
      // A toggle that shows its state: "Kids profile · Off" / "· On".
      const kids = action("", () => setKids(kids.getAttribute("aria-pressed") !== "true"));
      kids.className = "account-toggle";
      function setKids(on) {
        kids.setAttribute("aria-pressed", String(on));
        kids.textContent = "Kids profile · " + (on ? "On" : "Off");
      }
      setKids(false);
      const save = node("button", "Create profile");
      save.className = "primary";
      const status = node("p", "");
      status.setAttribute("role", "status");
      const buttons = node("div", "");
      buttons.className = "account-form-actions";
      buttons.append(save, action("Cancel", overview));
      form.append(intro, label, kids, buttons, status);
      body.append(form);
      name.focus();
      let saving = false;
      form.onsubmit = async event => {
        event.preventDefault();
        if (saving) return;
        if (!name.value.trim()) { status.textContent = "Type a name for the profile first."; name.focus(); return; }
        saving = true;
        save.setAttribute("aria-disabled", "true");
        status.textContent = "Creating the profile…";
        try {
          const profile = await session.catalog("/v1/me/profiles", {method:"POST",body:{name:name.value.trim(),is_kids:kids.getAttribute("aria-pressed") === "true"}});
          if (!current(id)) return;
          await session.restore();
          if (!current(id)) return;
          session.selectProfile(profile.id);
          notice?.("Created " + (profile.name || name.value.trim()));
          await chooseSource();
        } catch (_) {
          if (current(id)) {
            saving = false;
            save.removeAttribute("aria-disabled");
            status.textContent = "Couldn’t create this profile. Check the name and try again.";
            save.focus({preventScroll: true});
          }
        }
      };
    }
    function overview() {
      cancel();
      const state = session.status();
      if (!state.signedIn) { phone(); return; }
      const body = page("Who’s watching?");
      root.classList.add("account-picker");
      const lede = node("p", "Choose a profile for your own favorites, progress and picks.");
      lede.className = "account-lede";
      body.append(lede);
      const focus = profileButtons(body, state);
      if (state.profiles.length < 8) {
        const add = action("Add profile", addProfile), plus = node("span", "+");
        plus.className = "account-avatar is-add";
        plus.setAttribute("aria-hidden", "true");
        add.prepend(plus);
        body.querySelector(".account-viewers").append(add);
      }
      if (state.providers.length > 1) body.append(action("Choose provider", () => chooseSource(true)));
      const out = action("Sign out", () => askSignOut(out));
      out.classList.add("set-danger");
      body.append(out);
      (focus || body.querySelector("button")).focus();
    }
    async function chooseSource(pick) {
      cancel();
      const id = revision, state = session.status();
      if (!state.signedIn) { guest(); return; }
      const compatible = state.providers.filter(p => p.kind === "xtream" || p.kind === "catalog_server");
      let selected = preferredSource;
      try { selected = localStorage.getItem("openiptv.tv.provider/" + state.scope) || selected; } catch (_) {}
      const automatic = !pick && (compatible.find(p => p.id === selected) || (compatible.length === 1 && compatible[0]));
      const openingTile = !!automatic && !!hasViewerTile?.(state);
      const body = page("Choose provider", openingTile);
      const status = node("p", "Opening your library…");
      status.setAttribute("role", "status");
      body.append(status);
      async function open(provider) {
        if (!current(id) || choosing) return;
        choosing = true;
        status.textContent = "Opening your library…";
        // The mark covers the switch until Home takes focus (launch.js).
        window.TVBrandLoader?.show("profile", "Opening your library…");
        try {
          const configs = provider.kind === "xtream" ? [{type:"xtream", baseUrl:provider.config.endpoint,
            username:provider.config.username, password:provider.config.password}] :
            sources().filter(row => row.config.type === "xtream").map(row => row.config);
          for (const config of configs) {
            const feed = await TVProfileFeed.bind(session, config, provider.id);
            if (!current(id)) return;
            if (!feed) continue;
            preferredSource = provider.id;
            try { localStorage.setItem("openiptv.tv.provider/" + state.scope, provider.id); } catch (_) {}
            owned = {entry:{id:state.scope + "/" + provider.id, config:TVProvider.normalizeConfig(config), account:true, revision:provider.revision}, feed};
            owned.entry.config.type = "xtream";
            useCurrent();
            return;
          }
          status.textContent = "This subscription could not be linked to the provider on this TV. Manage your providers at " + typed(window.TV_SERVICES.catalogOrigin) + "/account/portal.";
        } catch (_) {
          if (current(id)) status.textContent = "Couldn’t open this account provider. Select it to try again.";
        } finally {
          if (current(id)) {
            choosing = false;
            if (!root.closest("[hidden]")) window.TVBrandLoader?.hide("profile");
            if (openingTile && !root.closest("[hidden]")) {
              show(false);
              (body.querySelector("button.primary") || body.querySelector("button"))?.focus({preventScroll: true});
            }
          }
        }
      }
      for (const provider of compatible) body.append(action(provider.name, () => open(provider), provider.id === selected));
      const out = action("Sign out", () => askSignOut(out));
      out.classList.add("set-danger");
      body.append(action("Switch profile", overview), out);
      if (!compatible.length) {
        status.textContent = "Add an Xtream provider on your phone at " + typed(window.TV_SERVICES.catalogOrigin) + "/account/portal, then refresh.";
        const refresh = action("Refresh providers", () => afterLogin(false, true), true);
        body.prepend(refresh); refresh.focus(); return;
      }
      (body.querySelector("button.primary") || body.querySelector("button")).focus({preventScroll: true});
      if (automatic) await open(automatic);
      else status.textContent = "Choose the subscription to use with this profile.";
    }
    async function afterLogin(fresh, reload) {
      if (reload) {
        try { await session.restore(); }
        catch (_) { retry("OpenIPTV account", "Couldn’t reload your providers.", () => afterLogin(false, true)); return; }
      }
      const state = session.status();
      if (!state.signedIn) { guest(); return; }
      if (state.profiles.length > 1 && fresh && !hasViewerTile?.(state)) overview();
      else await chooseSource();
    }
    async function restore() {
      const id = ++revision;
      try {
        await session.restore();
        if (current(id)) await afterLogin(true);
      } catch (_) {
        if (current(id)) retry("OpenIPTV account", "Couldn’t restore your sign-in. Check the connection and try again.", restore);
      }
    }
    function openViewerTile() {
      if (!root.closest("[hidden]") && root.classList.contains("account-picker") && hasViewerTile?.(session.status())) chooseSource();
    }
    return {open:overview, openViewerTile, restore, cancel, back, signOut:askSignOut, chooseProvider:() => chooseSource(true),
      signedOut:() => {owned = null; guest();}};
  }
  window.TVAccountScreen = {create};
}());
