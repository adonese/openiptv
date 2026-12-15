/* Device authorization for an operator-configured identity and catalog service. */
(function (root) {
  "use strict";
  const {issuer, catalogOrigin} = root.TV_SERVICES || {};
  const oidc = issuer + "/protocol/openid-connect/";
  // Accept only canonical HTTPS URLs supplied by the widget author. Never accept
  // these settings from a provider response, URL parameter or saved login.
  function configured() {
    try {
      const api = new URL(catalogOrigin), identity = new URL(issuer);
      return api.protocol === "https:" && api.origin === catalogOrigin &&
        identity.protocol === "https:" && identity.origin + identity.pathname === issuer &&
        !issuer.endsWith("/");
    } catch (_) { return false; }
  }
  const enabled = configured();
  const clientId = "openiptv-tv";
  const storageKey = "openiptv.tv.account.v1";
  const scope = "openid profile email offline_access";
  const maxToken = 131072;
  // Saved subtitle files: the catalog accepts 600 KB sources; translations stay well under this.
  const maxText = 2 * 1024 * 1024;
  const validId = id => typeof id === "string" && /^[a-z0-9._-]{1,128}$/i.test(id) && /[a-z0-9]/i.test(id);
  const invalid = () => new Error("The account service returned an invalid response.");
  function fault(message, status) { const e = new Error(message); e.status = status; return e; }
  const changed = () => fault("The account or viewer changed.", 0);
  const signedOut = () => fault("Sign in to use your OpenIPTV account.", 401);
  function value(text, max) {
    if (typeof text !== "string" || !text.trim() || text.length > max || /[\u0000-\u001f\u007f]/.test(text)) throw invalid();
    return text;
  }
  function check(signal) { if (signal.aborted) throw changed(); }

  function urlFor(path) {
    if (typeof path !== "string" || path.length > 16384 || !path.startsWith("/v1/") || /[\s\\#]/.test(path)) throw invalid();
    const raw = path.split("?")[0];
    if (/\/\.{1,2}(?:\/|$)|%2e|%2f|%5c/i.test(raw)) throw invalid();
    if (!/^\/v1\/(?:me(?:\/|$)|media(?:\/|$)|genres$|status$|catalog$|categories$|sports\/events$|football\/fixtures(?:\/|$)|live\/(?:directory$|channels(?:\/|$)))/.test(raw)) throw invalid();
    if (raw.startsWith("/v1/me/devices") && !/^\/v1\/me\/devices(?:\/[a-zA-Z0-9][a-zA-Z0-9._:~-]{0,127}(?:\/commands(?:\/[a-f0-9]{32}\/ack)?)?)?$/.test(raw)) throw invalid();
    const url = new URL(path, catalogOrigin);
    if (url.origin !== catalogOrigin || url.searchParams.has("profile_id")) throw invalid();
    return url.href;
  }

  function verificationUri(raw) {
    let url;
    try { url = new URL(value(raw, 4096)); } catch (_) { throw invalid(); }
    if (url.origin + url.pathname !== issuer + "/device" || url.username || url.password || url.hash) throw invalid();
    return url.href;
  }

  function tokens(body, now, previous) {
    const lifetime = Number(body && body.expires_in) * 1000;
    if (!Number.isFinite(lifetime) || lifetime <= 0 || lifetime > 31 * 86400000 ||
        (body.token_type && String(body.token_type).toLowerCase() !== "bearer")) throw invalid();
    const refresh = body.refresh_token ? value(body.refresh_token, maxToken) : previous && previous.refresh || "";
    const refreshLife = Number(body.refresh_expires_in);
    return {access: value(body.access_token, maxToken), refresh, expires: now + lifetime,
      renew: now + lifetime - Math.min(30000, lifetime / 5),
      refreshExpires: refreshLife > 0 ? now + refreshLife * 1000 :
        body.refresh_expires_in == null && previous ? previous.refreshExpires : 0};
  }

  function parseBootstrap(body) {
    if (!body || body.sync_version !== 1 || !body.account || !Array.isArray(body.providers) || body.providers.length > 100) throw invalid();
    const account = {subject: value(body.account.subject, 1024), name: body.account.name || body.account.email || ""};
    const seen = new Set();
    const providers = body.providers.map(p => {
      if (!p || !validId(p.id) || seen.has(p.id) || !p.configuration) throw invalid();
      seen.add(p.id);
      const c = p.configuration;
      const endpoint = value(c.endpoint, 4096);
      return {id: p.id, name: value(p.display_name, 256), kind: value(p.kind, 64), revision: p.revision,
        config: {endpoint, username: typeof c.username === "string" ? c.username : "", password: typeof c.password === "string" ? c.password : ""}};
    });
    return {account, providers};
  }

  async function parseProfiles(data, subject) {
    if (!data || !Array.isArray(data.profiles) || !data.profiles.length) throw invalid();
    const ids = new Set(), encoder = new TextEncoder();
    const profiles = data.profiles.map(p => {
      if (!p || !validId(p.id) || ids.has(p.id) || (p.is_default != null && p.is_default !== (p.id === "default"))) throw invalid();
      ids.add(p.id);
      return {id: p.id, name: value(p.name, 128), isKids: p.is_kids === true};
    });
    if (!ids.has("default")) throw invalid();
    const scopes = new Map();
    await Promise.all(profiles.map(async p => {
      // Match Android's accountViewerNamespace, including the original primary partition.
      const key = [issuer, subject, p.id === "default" ? "primary" : "viewer:" + p.id]
        .map(v => encoder.encode(v).length + ":" + v).join("\0");
      const digest = await root.crypto.subtle.digest("SHA-256", encoder.encode(key));
      scopes.set(p.id, "acct-" + Array.from(new Uint8Array(digest).slice(0, 24), b => b.toString(16).padStart(2, "0")).join(""));
    }));
    return {profiles, scopes};
  }

  function delay(ms, signal) {
    return new Promise((resolve, reject) => {
      check(signal);
      function cancel() { clearTimeout(timer); reject(changed()); }
      const timer = setTimeout(() => { signal.removeEventListener("abort", cancel); resolve(); }, ms);
      signal.addEventListener("abort", cancel, {once: true});
    });
  }

  function create(options) {
    const storage = options.storage;
    const fetcher = options.fetchImpl || root.fetch.bind(root);
    const now = options.now || Date.now, wait = options.wait || delay;
    let account = null, restoring = null, login = null;

    function status() {
      if (!account || !account.context) return {signedIn: false, account: null, providers: [], profiles: [], profileId: null, scope: null};
      const c = account.context;
      return {signedIn: true, account: Object.assign({}, c.account), providers: c.providers.map(p =>
        Object.assign({}, p, {config: Object.assign({}, p.config)})), profiles: c.profiles.map(p => Object.assign({}, p)),
        profileId: account.profile, scope: c.scopes.get(account.profile)};
    }
    function notify() { if (options.onChange) options.onChange(status()); }
    function owner(bundle, profile, subject) {
      return {bundle, profile: profile || "default", subject: subject || "", life: new AbortController(), viewer: new AbortController()};
    }
    function closeOwner(o) {
      if (o) { o.life.abort(); o.viewer.abort(); }
    }
    function persist(o) {
      storage.setItem(storageKey, JSON.stringify({clientId, issuer, bundle: o.bundle, profile: o.profile, subject: o.subject}));
    }
    function forget() {
      try { storage.removeItem(storageKey); }
      catch (_) { storage.setItem(storageKey, "null"); }
    }
    function expired(o) {
      if (account === o || (restoring && restoring.owner === o)) {
        if (account === o) account = null;
        closeOwner(o);
        forget();
        notify();
      }
      return signedOut();
    }

    async function send(url, init, signal, asText) {
      check(signal);
      const controller = new AbortController();
      const stop = () => controller.abort();
      signal.addEventListener("abort", stop, {once: true});
      let timedOut = false;
      const timer = setTimeout(() => { timedOut = true; stop(); }, 20000);
      try {
        const response = await fetcher(url, Object.assign({credentials: "omit", cache: "no-store",
          referrerPolicy: "no-referrer", redirect: "error"}, init, {signal: controller.signal}));
        check(signal);
        let body = null;
        if (asText && response.ok) {
          // A subtitle file is plain text, not JSON. Bound it before and after reading.
          if (Number(response.headers.get("content-length")) > maxText) throw invalid();
          body = await response.text();
          if (body.length > maxText) throw invalid();
        } else if (response.status !== 204 && response.status !== 304) {
          try { body = await response.json(); }
          catch (_) { if (response.ok) throw invalid(); }
        }
        check(signal);
        return {status: response.status, body, etag: response.headers?.get?.("ETag") || "",
          retryAfter: response.headers?.get?.("Retry-After")};
      } catch (error) {
        check(signal);
        if (timedOut) {
          const timeout = fault("The account request timed out.", 0);
          timeout.name = "TimeoutError";
          throw timeout;
        }
        if (error.message === invalid().message) throw error;
        throw fault("The account service is unreachable. Check the network and try again.", 0);
      } finally {
        clearTimeout(timer);
        signal.removeEventListener("abort", stop);
      }
    }
    function form(route, parameters, signal) {
      return send(oidc + route, {method: "POST", body: new URLSearchParams(Object.assign({client_id: clientId}, parameters))}, signal);
    }

    async function access(o, rejected) {
      check(o.life.signal);
      const b = o.bundle;
      if (rejected && rejected !== b.access) return b.access;
      if (!rejected && now() < (b.refresh ? b.renew : b.expires)) return b.access;
      if (o.refreshing) return o.refreshing;
      if (!b.refresh || (b.refreshExpires && b.refreshExpires <= now())) throw expired(o);
      const task = (async () => {
        const r = await form("token", {grant_type: "refresh_token", refresh_token: b.refresh}, o.life.signal);
        check(o.life.signal);
        if (r.status === 400 && r.body && r.body.error === "invalid_grant") throw expired(o);
        if (r.status !== 200) throw fault("Could not refresh the account sign-in.", r.status);
        o.bundle = tokens(r.body, now(), b);
        if (o === account || (restoring && restoring.owner === o)) {
          persist(o);
          if (storage.flush) await storage.flush();
          check(o.life.signal);
        }
        return o.bundle.access;
      })();
      o.refreshing = task;
      try { return await task; } finally { if (o.refreshing === task) o.refreshing = null; }
    }

    async function authorized(o, url, method, data, selectors, signal, {asText, conditionalHome} = {}) {
      async function attempt(rejected) {
        const token = await access(o, rejected);
        check(signal);
        const headers = Object.assign({Authorization: "Bearer " + token}, selectors);
        const init = {method, headers};
        if (data !== undefined) { headers["Content-Type"] = "application/json"; init.body = JSON.stringify(data); }
        const reply = await send(url, init, signal, asText);
        check(signal);
        return {token, reply};
      }
      let call = await attempt();
      if (call.reply.status === 401) call = await attempt(call.token);
      const r = call.reply;
      if (conditionalHome && (r.status === 200 || r.status === 304)) return r;
      if (r.status < 200 || r.status >= 300) {
        const error = fault("The account request failed (HTTP " + r.status + ").", r.status);
        // The catalog answers JSON {error, code?}; a route an older catalog lacks answers plain text.
        error.serverJSON = !!(r.body && typeof r.body === "object");
        error.serverCode = error.serverJSON && typeof r.body.code === "string" ? r.body.code.slice(0, 64) : "";
        // The catalog's sentence for the viewer, and when a limit resets (retry_at, else Retry-After).
        if (error.serverJSON && typeof r.body.error === "string") error.serverMessage = r.body.error.slice(0, 300);
        const resets = error.serverJSON && typeof r.body.retry_at === "string" ? Date.parse(r.body.retry_at) : NaN;
        if (Number.isFinite(resets)) error.retryAt = resets;
        else if ((conditionalHome || r.status === 429) && r.retryAfter) error.retryAt = /^\d+$/.test(r.retryAfter) ?
          Date.now() + Number(r.retryAfter) * 1000 : Date.parse(r.retryAfter);
        throw error;
      }
      return r.body;
    }

    async function hydrate(o) {
      const sig = o.life.signal;
      const [context, profileList] = await Promise.all([
        authorized(o, catalogOrigin + "/account/v1/bootstrap", "GET", undefined, {}, sig).then(raw => {
          const result = parseBootstrap(raw);
          if (o.subject && o.subject !== result.account.subject) throw expired(o);
          return result;
        }),
        authorized(o, urlFor("/v1/me/profiles"), "GET", undefined, {}, sig)
      ]);
      Object.assign(context, await parseProfiles(profileList, context.account.subject));
      check(sig);
      const nextProfile = context.scopes.has(o.profile) ? o.profile : "default";
      if (nextProfile !== o.profile) { o.viewer.abort(); o.viewer = new AbortController(); }
      o.profile = nextProfile;
      o.subject = context.account.subject;
      o.context = context;
    }
    async function install(o) {
      check(o.life.signal);
      persist(o);
      if (storage.flush) await storage.flush();
      check(o.life.signal);
      if (account !== o) closeOwner(account);
      account = o;
      notify();
      return status();
    }

    async function restore() {
      if (!enabled) return status();
      if (restoring) return restoring.job;
      let o = account;
      if (!o) {
        let saved;
        try { saved = JSON.parse(storage.getItem(storageKey)); } catch (_) {}
        if (!saved) return status();
        const b = saved.bundle;
        if (saved.clientId !== clientId || saved.issuer !== issuer || !b || typeof b.access !== "string" || !b.access ||
            !Number.isFinite(b.expires) || !Number.isFinite(b.renew)) { forget(); return status(); }
        o = owner(b, saved.profile, saved.subject);
      }
      const op = {owner: o};
      restoring = op;
      op.job = (async () => {
        await hydrate(o);
        if (restoring !== op) throw changed();
        return install(o);
      })();
      try { return await op.job; }
      finally { if (restoring === op) restoring = null; }
    }

    function cancelLogin() {
      if (login) { login.life.abort(); if (login.owner !== account) closeOwner(login.owner); login = null; }
    }
    async function beginLogin() {
      if (!enabled) throw new Error("Account sign-in is not configured on this TV.");
      cancelLogin();
      const flow = {life: new AbortController()};
      login = flow;
      try {
        const r = await form("auth/device", {scope}, flow.life.signal);
        check(flow.life.signal);
        if (r.status !== 200) throw fault("Could not start phone sign-in.", r.status);
        const d = r.body;
        if (!d) throw invalid();
        const seconds = Number(d.expires_in), interval = Number(d.interval == null ? 5 : d.interval);
        if (!(seconds > 0 && seconds <= 86400 && interval >= 1 && interval <= 300)) throw invalid();
        flow.code = value(d.device_code, 8192);
        flow.interval = interval * 1000;
        flow.expires = now() + seconds * 1000;
        const verification = verificationUri(d.verification_uri), userCode = value(d.user_code, 128);
        if (new URL(verification).search) throw invalid();
        const complete = new URL(verification);
        complete.searchParams.set("user_code", userCode);
        if (d.verification_uri_complete) {
          const supplied = new URL(verificationUri(d.verification_uri_complete));
          if (Array.from(supplied.searchParams).length !== 1 || supplied.searchParams.get("user_code") !== userCode) throw invalid();
        }
        return {userCode, verificationUri: verification, verificationUriComplete: complete.href, expiresAt: flow.expires};
      } catch (error) {
        if (login === flow) cancelLogin();
        throw error;
      }
    }
    async function poll(flow) {
      const sig = flow.life.signal;
      while (now() < flow.expires) {
        await wait(Math.min(flow.interval, flow.expires - now()), sig);
        check(sig);
        if (now() >= flow.expires) break;
        let token;
        try { token = await form("token", {grant_type: "urn:ietf:params:oauth:grant-type:device_code", device_code: flow.code}, sig); }
        catch (error) {
          check(sig);
          if (error.status !== 0) throw error;
          flow.interval = Math.min(120000, flow.interval * 2);
          continue;
        }
        check(sig);
        const cause = token.body && token.body.error;
        if (token.status === 200) {
          const o = owner(tokens(token.body, now()));
          flow.owner = o;
          await hydrate(o);
          check(sig);
          if (restoring) {
            if (restoring.owner !== account) closeOwner(restoring.owner);
            restoring = null;
          }
          const result = await install(o);
          flow.owner = null;
          return result;
        }
        if (cause === "slow_down") { flow.interval += 5000; continue; }
        if (cause === "authorization_pending") continue;
        if (cause === "access_denied") throw fault("Phone sign-in was declined.", token.status);
        if (cause === "expired_token") break;
        if (token.status >= 500 || token.status === 429 || cause === "temporarily_unavailable" || cause === "server_error") {
          flow.interval = Math.min(120000, flow.interval + 5000);
          continue;
        }
        throw fault("Phone sign-in could not be completed.", token.status);
      }
      throw fault("The sign-in code expired. Request a new code.", 410);
    }
    async function waitForLogin() {
      const flow = login;
      if (!flow || !flow.code) throw new Error("Request a sign-in code first.");
      if (!flow.job) flow.job = poll(flow).finally(() => { if (login === flow) cancelLogin(); });
      return flow.job;
    }
    function selectProfile(id) {
      const o = account;
      if (!o || !o.context) throw signedOut();
      if (!o.context.scopes.has(id)) throw new Error("This viewer is unavailable.");
      if (o.profile !== id) {
        const old = o.profile;
        o.profile = id;
        try {
          if (storage.selectViewer) storage.selectViewer(o.subject, id); else persist(o);
        } catch (error) { o.profile = old; throw error; }
        o.viewer.abort();
        o.viewer = new AbortController();
        notify();
      }
      return status();
    }
    async function catalog(path, request) {
      const url = urlFor(path);
      const o = account, opt = request || {};
      if (!o || !o.context) throw signedOut();
      if (opt.scope != null && opt.scope !== o.context.scopes.get(o.profile)) throw changed();
      const selectors = {};
      if (!/^\/v1\/me\/profiles(?:[/?]|$)/.test(path)) {
        selectors["X-OpenIPTV-Profile-ID"] = o.profile;
        if (opt.providerId) {
          if (!o.context.providers.some(p => p.id === opt.providerId)) throw new Error("This provider is unavailable for this account.");
          selectors["X-OpenIPTV-Provider-ID"] = opt.providerId;
        }
      }
      const method = opt.method || "GET";
      if (!["GET", "PUT", "POST", "DELETE", "PATCH"].includes(method) || (method === "GET" && opt.body !== undefined)) throw invalid();
      const asText = opt.responseType === "text";
      if (opt.responseType !== undefined && (!asText || method !== "GET")) throw invalid();
      const conditionalHome = method === "GET" && !asText && opt.conditionalHome === true && path.split("?")[0] === "/v1/me/home";
      if (conditionalHome && opt.etag) selectors["If-None-Match"] = opt.etag;
      const viewer = o.viewer.signal;
      if (!opt.signal) return authorized(o, url, method, opt.body, selectors, viewer, {asText, conditionalHome});
      check(opt.signal);
      const combined = new AbortController(), stop = () => combined.abort();
      viewer.addEventListener("abort", stop, {once:true});
      opt.signal.addEventListener("abort", stop, {once:true});
      try { return await authorized(o, url, method, opt.body, selectors, combined.signal, {asText, conditionalHome}); }
      finally {
        viewer.removeEventListener("abort", stop);
        opt.signal.removeEventListener("abort", stop);
      }
    }
    async function logout() {
      cancelLogin();
      const old = account || (restoring && restoring.owner);
      if (restoring) { closeOwner(restoring.owner); restoring = null; }
      closeOwner(account);
      account = null;
      forget();
      notify();
      if (old) {
        const b = old.bundle;
        try { await form("revoke", {token: b.refresh || b.access, token_type_hint: b.refresh ? "refresh_token" : "access_token"},
          new AbortController().signal); } catch (_) { /* Sign-out already cleared the local account. */ }
      }
    }
    return {status, beginLogin, waitForLogin, cancelLogin, restore, selectProfile, catalog, logout};
  }
  const api = {create, enabled};
  if (typeof module !== "undefined" && module.exports) module.exports = api;
  if (root) root.TVAccount = api;
})(typeof window !== "undefined" ? window : globalThis);
