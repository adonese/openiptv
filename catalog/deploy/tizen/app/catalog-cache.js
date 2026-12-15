// Durable snapshots of normalized catalog rows. All playback, detail and guide calls pass through.
(function (root) {
  "use strict";
  const STORE = "pages";
  const HOUR = 3600000, MAX_AGE = 7 * 24 * HOUR;
  const ENTRY_ROWS = 10000, ALL_ROWS = 250, SHELF_ROWS = 100;
  const ENTRY_CHARS = 4 * 1024 * 1024;
  const TOTAL_ROWS = 24000, TOTAL_CHARS = 12 * 1024 * 1024, TOTAL_ENTRIES = 24;
  const owners = new Map(), forgetting = new Map();
  let opening, blocked = false;

  function database() {
    if (!opening) {
      opening = new Promise(resolve => {
        let req;
        try { req = root.indexedDB.open("openiptv.tv.catalog", 1); }
        catch (_) { resolve(null); return; }
        req.onupgradeneeded = () => {
          const store = req.result.createObjectStore(STORE);
          store.createIndex("age", ["at", "count", "size"]);
        };
        req.onblocked = () => { blocked = true; };
        req.onerror = () => { blocked = false; opening = null; resolve(null); };
        req.onsuccess = () => {
          blocked = false;
          const db = req.result;
          db.onversionchange = () => { db.close(); opening = null; };
          db.onclose = () => { opening = null; };
          resolve(db);
        };
      });
    }
    return opening;
  }

  // A blocked database, full disk or a private-mode browser must not hold up the library.
  async function transaction(mode, run) {
    const db = await database();
    if (!db) return null;
    return new Promise(resolve => {
      try {
        const tx = db.transaction(STORE, mode);
        const req = run(tx.objectStore(STORE));
        tx.oncomplete = () => resolve(req ? req.result : true);
        tx.onabort = tx.onerror = () => resolve(null);
      } catch (_) { resolve(null); }
    });
  }

  function within(promise, ms, fallback) {
    let timer;
    const timeout = new Promise(resolve => { timer = root.setTimeout(() => resolve(fallback), ms); });
    return Promise.race([promise, timeout]).finally(() => root.clearTimeout(timer));
  }

  // Complete Xtream searches have their own budget across all sources. Keep
  // small Home pages usable even when the movie list fills the large budget.
  const FULL_ROWS = 300000, FULL_ENTRIES = 6;
  // The QN85D grants this widget about 84 MB in total. Complete lists may use at
  // most a third of the origin's quota so they never crowd out other storage.
  let FULL_BYTES = 64 * 1024 * 1024;
  try {
    if (root.navigator && root.navigator.storage && root.navigator.storage.estimate) {
      root.navigator.storage.estimate().then(estimate => {
        if (estimate && estimate.quota > 0) FULL_BYTES = Math.min(FULL_BYTES, Math.floor(estimate.quota / 3));
      }, () => {});
    }
  } catch (_) { /* Keep the fixed budget. */ }
  const PAGE_ROWS = 2048;

  function isFull(key, count) {
    return key.length === 3 && key[2] === "" && count > ALL_ROWS;
  }

  function encodePage(rows) {
    const keys = new Set();
    for (const row of rows) for (const key of Object.keys(row)) keys.add(key);
    // Xtream normalizes a single group into two fields on nearly every row.
    const single = rows.every(r => Array.isArray(r.categoryIds) &&
      (r.categoryId ? r.categoryIds.length === 1 && r.categoryIds[0] === r.categoryId : !r.categoryIds.length));
    if (single) keys.delete("categoryIds");
    const columns = [];
    for (const key of keys) {
      const first = rows[0][key];
      if (rows.every(r => r[key] === first)) columns.push([key, 0, first]);
      else columns.push([key, 1, rows.map(r => r[key])]);
    }
    // Optional fields in normalized Xtream rows are absent or populated, so
    // JSON null can represent a missing cell. No provider response is logged.
    return new Blob([JSON.stringify([rows.length, single, columns])]);
  }

  async function pack(rows, current) {
    if (rows.length > FULL_ROWS) return null;
    const pages = [];
    let size = 0;
    for (let i = 0; i < rows.length; i += PAGE_ROWS) {
      if (!current()) return null;
      const page = encodePage(rows.slice(i, i + PAGE_ROWS));
      size += page.size;
      if (size > FULL_BYTES) return null;
      pages.push(page);
      if (root.scheduler && root.scheduler.postTask) await root.scheduler.postTask(() => {});
      else await new Promise(resolve => root.setTimeout(resolve, 0));
    }
    return {at: Date.now(), count: rows.length, size, pages};
  }

  async function unpack(record, current) {
    const result = [];
    for (const page of record.pages) {
      if (!current()) throw Error("The provider connection was closed.");
      const [count, single, columns] = JSON.parse(await page.text());
      if (!Number.isInteger(count) || count <= 0 || count > PAGE_ROWS) throw Error("Invalid catalog page.");
      const rows = Array.from({length: count}, () => ({}));
      for (const [key, varies, values] of columns) {
        for (let i = 0; i < count; i++) {
          const value = varies ? values[i] : values;
          if (value != null) rows[i][key] = value;
        }
      }
      if (single) for (const row of rows) row.categoryIds = row.categoryId ? [row.categoryId] : [];
      result.push(...rows);
    }
    if (result.length !== record.count) throw Error("Incomplete catalog snapshot.");
    return result;
  }

  function prune(store) {
    // The index has all eviction metadata. Scanning its keys never reads another page body.
    let entries = 0, rows = 0, chars = 0;
    let fullEntries = 0, fullRows = 0, fullBytes = 0;
    const cutoff = Date.now() - MAX_AGE;
    const scan = store.index("age").openKeyCursor(null, "prev");
    scan.onsuccess = () => {
      const cursor = scan.result;
      if (!cursor) return;
      const [at, count, size] = cursor.key;
      if (isFull(cursor.primaryKey, count)) {
        if (at < cutoff || fullEntries >= FULL_ENTRIES || fullRows + count > FULL_ROWS || fullBytes + size > FULL_BYTES) {
          store.delete(cursor.primaryKey);
        } else {
          fullEntries++; fullRows += count; fullBytes += size;
        }
      } else if (at < cutoff || entries >= TOTAL_ENTRIES || rows + count > TOTAL_ROWS || chars + size > TOTAL_CHARS) {
        store.delete(cursor.primaryKey);
      } else {
        entries++; rows += count; chars += size;
      }
      cursor.continue();
    };
  }

  // Four atomic slots bound storage across viewers, even if two windows write
  // concurrently. A slot contains its owner alongside its rows.
  const HOME = "openiptv.tv.home.v1/", HOME_KINDS = ["live", "movie", "series"];
  const HEAD_CHARS = 8192, SLOT_CHARS = 3 * HEAD_CHARS + 1024;
  function homeSlot(sourceId) {
    let oldest;
    for (let i = 0; i < 4; i++) {
      const key = HOME + i, text = root.localStorage.getItem(key);
      let record;
      if (text && text.length <= SLOT_CHARS) {
        try { record = JSON.parse(text); } catch (_) {}
      }
      if (record && record.scope === sourceId) return {key, record};
      const at = record && Number.isFinite(record.at) ? record.at : 0;
      if (!oldest || oldest.at > at) oldest = {key, at};
    }
    return oldest;
  }

  function readHeads(slot) {
    const saved = slot && slot.heads, heads = {};
    for (const kind of HOME_KINDS) {
      const record = saved && saved[kind];
      if (!record || !Number.isFinite(record.at) || record.at > Date.now() || Date.now() - record.at >= HOUR) continue;
      const rows = record.rows;
      if (Array.isArray(rows) && rows.length && rows.length <= 8 &&
          rows.every(r => r && r.kind === kind && typeof r.title === "string" && typeof r.id === "string")) {
        heads[kind] = record;
      }
    }
    return heads;
  }

  function forget(sourceId) {
    owners.delete(sourceId);
    try {
      const slot = homeSlot(sourceId);
      if (slot.record) root.localStorage.removeItem(slot.key);
    } catch (_) {}
    const task = transaction("readwrite", store => {
      // Every page starts with the opaque source ID, followed by a string kind.
      store.delete(root.IDBKeyRange.bound([sourceId], [sourceId, []]));
    });
    forgetting.set(sourceId, task);
    task.then(ok => {
      if (ok && forgetting.get(sourceId) === task) forgetting.delete(sourceId);
    });
    return within(task, 250, false);
  }

  function wrap(provider, sourceId) {
    const owner = {}, reads = new Map(), flights = new Map();
    owners.set(sourceId, owner);
    // When the rows on screen were last fetched from the provider (Settings › About).
    let refreshed = 0;
    const fetchedAt = at => { if (Number.isFinite(at) && at > refreshed && at <= Date.now()) refreshed = at; };
    const current = () => owners.get(sourceId) === owner;
    const canStore = () => current() && !forgetting.has(sourceId);
    function check() {
      if (!current()) throw new Error("The provider connection was closed.");
    }

    function homeHeads() {
      const heads = {};
      if (!canStore()) return heads;
      try {
        const records = readHeads(homeSlot(sourceId).record);
        for (const kind of Object.keys(records)) heads[kind] = records[kind].rows;
      } catch (_) {} // Unavailable or corrupt storage falls through to the ordinary shelf.
      return heads;
    }

    function rememberHead(kind, rows) {
      if (!canStore() || !HOME_KINDS.includes(kind)) return;
      try {
        const head = rows.slice(0, 8);
        const slot = homeSlot(sourceId);
        if (!slot.record && !head.length) return;
        const heads = readHeads(slot.record);
        if (head.length && JSON.stringify(head).length <= HEAD_CHARS) heads[kind] = {at: Date.now(), rows: head};
        else delete heads[kind];
        if (!Object.keys(heads).length) {
          if (slot.record) root.localStorage.removeItem(slot.key);
          return;
        }
        const text = JSON.stringify({scope: sourceId, at: Date.now(), heads});
        if (text.length <= SLOT_CHARS) root.localStorage.setItem(slot.key, text);
      } catch (_) {}
    }

    async function save(key, rows, shelf) {
      if (blocked || !canStore() || !Array.isArray(rows)) return;
      const listing = key.length === 3;
      const cap = listing && !key[2] ? ALL_ROWS : ENTRY_ROWS;
      // An oversized group can still seed a Home shelf. A full browse or search
      // never consumes that sample as the complete category.
      const canSample = listing && (!!key[2] || shelf);
      // Panels answer [] for an existing category under load. Persisting that as a
      // complete snapshot hid the category's titles for an hour on the next visit.
      if (listing && !rows.length) return write(null);
      let partial = rows.length > cap;
      // If a previously small collection grew, its obsolete complete snapshot
      // must not reappear as a fallback on the next offline browse.
      function write(record) {
        return within(transaction("readwrite", store => {
          if (!canStore()) return;
          if (record) { store.put(record, key); prune(store); }
          else store.delete(key);
        }), 250, null);
      }
      if (provider.fullCatalogSnapshots && isFull(key, rows.length)) {
        let record;
        try { record = await pack(rows, canStore); } catch (_) { /* Allocation or Blob unavailable. */ }
        return write(record);
      }
      if (partial && !canSample) return write(null);
      let json;
      try {
        json = JSON.stringify(partial ? rows.slice(0, SHELF_ROWS) : rows);
        if (json.length > ENTRY_CHARS && !partial && canSample) {
          partial = true;
          json = JSON.stringify(rows.slice(0, SHELF_ROWS));
        }
      } catch (_) { return; }
      if (json.length > ENTRY_CHARS) return write(null);
      const record = {at: Date.now(), count: partial ? Math.min(rows.length, SHELF_ROWS) : rows.length,
        size: json.length, partial, json};
      return write(record);
    }

    function network(key, shelf, onProgress) {
      const id = JSON.stringify(key);
      let flight = flights.get(id);
      if (!flight) {
        flight = {listeners: new Set(), shelf: false, count: null};
        flights.set(id, flight);
        const notify = (count, preview) => {
          flight.count = count;
          if (!current()) return;
          let pause;
          for (const fn of flight.listeners) {
            const result = fn(count, preview);
            if (result && typeof result.then === "function") pause = result;
          }
          return pause;
        };
        flight.result = Promise.resolve().then(() => {
          check();
          return key.length === 2 ? provider.categories(key[1]) : provider.list(key[1], key[2] || undefined, notify);
        }).then(rows => {
          check();
          fetchedAt(Date.now());
          // Paint before serializing. Keep the complete response available to
          // another caller until the write commits or the storage deadline expires.
          flight.count = rows.length;
          root.setTimeout(() => {
            save(key, rows, flight.shelf)
              .finally(() => flights.delete(id));
          }, 0);
          return rows;
        }).catch(error => { flights.delete(id); throw error; });
      }
      if (shelf) flight.shelf = true;
      if (typeof onProgress === "function") {
        flight.listeners.add(onProgress);
        if (flight.count !== null) onProgress(flight.count);
      }
      return flight.result;
    }

    async function get(key, shelf, onProgress) {
      check();
      const id = JSON.stringify(key);
      let record = null;
      if (!blocked && canStore()) {
        if (!reads.has(id)) {
          const read = transaction("readonly", store => canStore() && store.get(key));
          reads.set(id, within(read, 200, null).finally(() => reads.delete(id)));
        }
        record = await reads.get(id);
      }
      check();
      let rows = null;
      const age = record && Date.now() - record.at;
      if (record && age >= 0 && age < MAX_AGE && (shelf || !record.partial)) {
        try { rows = record.pages ? await unpack(record, current) : JSON.parse(record.json); } catch (_) {}
        check();
        if (!Array.isArray(rows) || (key.length === 3 && !rows.length)) rows = null;
      }
      if (rows) fetchedAt(record.at);
      if (rows && (age < HOUR || root.navigator && root.navigator.onLine === false)) return rows;
      if (!rows) return network(key, shelf, onProgress);
      let waiting = true;
      const notify = typeof onProgress === "function" ? (...args) => { if (waiting) onProgress(...args); } : undefined;
      const request = network(key, shelf, notify);
      // A slow provider refreshes the saved snapshot in the background while the
      // viewer can use the previous one. Surface a known login/permission denial.
      try {
        const result = await within(request, 400, rows);
        check();
        return result;
      } catch (error) {
        check();
        if (error.status === 401 || error.status === 403) throw error;
        return rows;
      } finally { waiting = false; }
    }

    return Object.assign({}, provider, {
      homeHeads, rememberHead, refreshedAt: () => refreshed,
      categories: kind => get([sourceId, kind], false),
      list: (kind, category, onProgress) => get([sourceId, kind, category == null ? "" : String(category)], false, onProgress),
      shelf: (kind, category, onProgress) => get([sourceId, kind, category == null ? "" : String(category)], true, onProgress),
      close() {
        if (current()) owners.delete(sourceId);
        provider.close();
      }
    });
  }

  // Store only compact checkpoint rows with their revision, in one IndexedDB write.
  // An evicted or unfinished write makes the next viewer session request a full snapshot.
  function progressSnapshot(sourceId) {
    const key = [sourceId, "account-progress-v1"];
    return {
      read: () => within(transaction("readonly", store => store.get(key)), 250, null),
      write(revision, rows) {
        if (!revision || rows.size > ENTRY_ROWS) return;
        const record = {revision, rows, at:Date.now(), count:rows.size, size:rows.size * 256};
        return transaction("readwrite", store => { store.put(record, key); prune(store); });
      }
    };
  }

  const api = {wrap, forget, progressSnapshot};
  if (typeof module !== "undefined" && module.exports) module.exports = api;
  if (typeof window !== "undefined") window.TVCatalogCache = api;
}(typeof window !== "undefined" ? window : globalThis));
