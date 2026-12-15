/* Keep the account grant in the TV's key manager, or encrypted with an installation-local key.
 *
 * On a Samsung TV the grant lives in Tizen KeyManager, which the platform encrypts
 * per application and keeps across updates. IndexedDB, which held the browser key,
 * was observed to be discarded on the QN85D after the widget was killed mid-write;
 * the sealed grant in localStorage then could not be opened and the viewer was
 * signed out. Browsers without KeyManager keep the sealed localStorage record and
 * its non-exportable WebCrypto key in IndexedDB.
 */
(function () {
  "use strict";
  const name = "openiptv.tv.account.v1";
  function request(req) {
    return new Promise((resolve, reject) => {
      req.onsuccess = () => resolve(req.result);
      req.onerror = () => reject(new Error("Couldn’t open sign-in storage on this TV."));
    });
  }
  function finish(tx) {
    return new Promise((resolve, reject) => {
      tx.oncomplete = resolve;
      tx.onabort = tx.onerror = () => reject(new Error("Couldn’t save the TV’s sign-in key."));
    });
  }
  async function keyForTV() {
    const open = indexedDB.open("openiptv.tv.account-keys", 1);
    open.onupgradeneeded = () => open.result.createObjectStore("keys");
    const db = await request(open);
    try {
      const saved = await request(db.transaction("keys").objectStore("keys").get("account"));
      if (saved) return saved;
      const candidate = await crypto.subtle.generateKey({name:"AES-GCM", length:256}, false, ["encrypt","decrypt"]);
      // Two tabs on first launch must agree on the persisted key.
      const tx = db.transaction("keys", "readwrite"), store = tx.objectStore("keys"), done = finish(tx);
      const existing = await request(store.get("account"));
      if (!existing) store.put(candidate, "account");
      await done;
      return existing || candidate;
    } finally { db.close(); }
  }
  const bytes = raw => Uint8Array.from(atob(raw), c => c.charCodeAt(0));
  function base64(data) {
    let raw = "";
    for (let i = 0; i < data.length; i += 4096) raw += String.fromCharCode(...data.subarray(i, i + 4096));
    return btoa(raw);
  }

  // Tizen KeyManager: synchronous reads, asynchronous writes, one value per alias.
  function keyManager(platform) {
    const km = platform && platform.keymanager;
    if (!km || typeof km.saveData !== "function" || typeof km.getData !== "function") return null;
    const alias = {name};
    return {
      read() {
        try { return km.getData(alias); }
        catch (err) {
          if (err && err.name === "NotFoundError") return null;
          throw err;
        }
      },
      remove() {
        try { km.removeData(alias); } catch (_) { /* Already absent. */ }
      },
      write(raw) {
        this.remove();
        return new Promise((resolve, reject) => km.saveData(name, raw, null, resolve,
          () => reject(new Error("Couldn’t save the sign-in on this TV."))));
      }
    };
  }

  function create(storage, platform) {
    const secure = keyManager(platform === undefined ? window.tizen : platform);
    let memory = null, key, generation = 0, pending = Promise.resolve();
    function getKey() {
      if (!key) key = keyForTV().catch(err => { key = null; throw err; });
      return key;
    }
    function seal(raw, id) {
      return (async () => {
        const secret = await getKey(), iv = crypto.getRandomValues(new Uint8Array(12));
        const cipher = await crypto.subtle.encrypt({name:"AES-GCM",iv}, secret, new TextEncoder().encode(raw));
        if (id === generation) storage.setItem(name, JSON.stringify({version:1, iv:base64(iv), sealed:base64(new Uint8Array(cipher))}));
      })();
    }
    function setItem(_, raw) {
      memory = raw;
      const id = ++generation;
      pending = secure ? secure.write(raw).then(() => { if (id === generation) storage.removeItem(name); }) : seal(raw, id);
      pending.catch(() => {}); // flush() reports writes at the authentication boundary.
    }
    async function open() {
      if (secure) {
        const saved = secure.read();
        if (saved) {
          memory = saved;
          storage.removeItem(name);
          return;
        }
      }
      const raw = storage.getItem(name);
      if (!raw) return;
      const record = JSON.parse(raw);
      if (record && record.sealed && record.version === 1) {
        const plain = await crypto.subtle.decrypt({name:"AES-GCM", iv:bytes(record.iv)}, await getKey(), bytes(record.sealed));
        memory = new TextDecoder().decode(plain);
        // Move an existing browser-sealed grant into the key manager.
        if (secure) { setItem(name, memory); await pending; }
      } else if (record && record.bundle) {
        setItem(name, raw);
        await pending;
      }
    }
    function removeItem() {
      generation++;
      memory = null;
      pending = Promise.resolve();
      if (secure) secure.remove();
      storage.removeItem(name);
      storage.removeItem(name + ".viewer");
    }
    function selectViewer(subject, profile) {
      storage.setItem(name + ".viewer", JSON.stringify({subject,profile}));
    }
    function getItem() {
      if (!memory) return null;
      const record = JSON.parse(memory);
      let selected;
      try { selected = JSON.parse(storage.getItem(name + ".viewer")); } catch (_) {}
      if (selected && record.subject === selected.subject) record.profile = selected.profile;
      return JSON.stringify(record);
    }
    return {open, getItem, setItem, selectViewer, removeItem, flush:() => pending};
  }
  window.TVAccountStorage = {create};
}());
