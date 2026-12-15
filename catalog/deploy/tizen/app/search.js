// Worker and window use the same Unicode normalization and stable rank order.
(function (root) {
  "use strict";
  function normalize(text) {
    return String(text || "").normalize("NFKD").toLowerCase().replace(/[\p{M}\u0640]/gu, "")
      .replace(/['’]/g, "").replace(/[^\p{L}\p{N}]+/gu, " ").trim();
  }

  function scan(titles, needle, words, from, end, ranked) {
    for (let i = from; i < end; i++) {
      const title = titles[i];
      if (title === needle) ranked[0].push(i);
      else if (title.startsWith(needle)) ranked[1].push(i);
      else if (title.includes(needle)) ranked[2].push(i);
      else if (words.length > 1 && words.every(word => title.includes(word))) ranked[3].push(i);
    }
  }

  // Only try a spelling repair when the normal index found nothing. Reuse
  // this matcher for the small set of titles offered under the keypad.
  function completion(needle) {
    const words = needle.split(" "), compact = words.join("");
    const editable = w => w.length >= 4 && /^\p{L}+$/u.test(w);
    const longest = words.slice().sort((a,b) => b.length - a.length);
    function near(term, word) {
      if (word.length + 1 < term.length) return false;
      let i = 0;
      while (i < term.length && term[i] === word[i]) i++;
      return word.startsWith(term.slice(i + 1), i) || word.startsWith(term.slice(i), i + 1) ||
        word.startsWith(term.slice(i + 1), i + 1) ||
        (term[i] === word[i + 1] && term[i + 1] === word[i] && word.startsWith(term.slice(i + 2), i + 2));
    }
    function score(title) {
      if (!title || !needle) return 0;
      if (title === needle) return 6;
      if (title.startsWith(needle)) return 5;
      if (title.includes(" " + needle)) return 4;
      if (compact.length >= 3 && title.replace(/ /g, "").includes(compact)) return 3;
      const pieces = title.split(" ");
      let repaired = false;
      for (const word of words) {
        let i = pieces.findIndex(piece => piece.startsWith(word));
        if (i < 0 && !repaired && editable(word)) {
          i = pieces.findIndex(piece => near(word, piece));
          repaired = true;
        }
        if (i < 0) return 0;
        pieces[i] = "";
      }
      return repaired ? 1 : 2;
    }
    // One edit leaves at least one of two separated fragments intact.
    // Use the packed index to narrow the miss, without another title array.
    const anchors = [];
    if (compact.length >= 4 && compact.length <= 64 && words.length <= 6 && editable(longest[0])) {
      const word = longest[0], n = Math.min(6, Math.floor((word.length - 1) / 2));
      if (longest[1]?.length >= 2) anchors.push(word, longest[1]);
      else if (word.length === 4) {
        anchors.push(word.slice(0,2), word.slice(2), word[0] + word[2] + word[1] + word[3]);
      } else anchors.push(word.slice(0,n), word.slice(-n));
    }
    return {score, anchors};
  }

  function recover(index, needle, completion) {
    const {score, anchors} = completion(needle);
    if (!anchors.length) return [];
    const hits = [];
    if (Array.isArray(index)) {
      for (let i = 0; i < index.length && hits.length < 64; i++) {
        if (anchors.some(a => index[i].includes(a)) && score(index[i])) hits.push(i);
      }
    } else {
      const rows = new Set();
      for (const anchor of anchors) {
        const ids = index.find(anchor);
        for (let i = 0; i < ids.length && i < 4096; i++) rows.add(ids[i]);
      }
      for (const i of Array.from(rows).sort((a,b) => a-b)) {
        if (score(index.title(i))) hits.push(i);
        if (hits.length === 64) break;
      }
    }
    return hits;
  }

  function packed(module, count) {
    const {memory, append, search} = new WebAssembly.Instance(module).exports;
    const offsets = memory.buffer.byteLength;
    const masks = offsets + (count + 1) * 4;
    let tail = masks + count * 4, length = 0;
    const encoder = new TextEncoder(), decoder = new TextDecoder();
    function reserve(end) {
      const pages = Math.ceil((end - memory.buffer.byteLength) / 65536);
      if (pages > 0) memory.grow(pages);
    }
    return {
      add(titles) {
        const bytes = encoder.encode(titles.join("\0") + "\0");
        reserve(tail + bytes.length);
        new Uint8Array(memory.buffer, tail, bytes.length).set(bytes);
        append(tail, bytes.length, offsets + length * 4, masks + length * 4);
        length += titles.length;
        tail += bytes.length;
      },
      title(i) {
        const pair = new Uint32Array(memory.buffer, offsets + i*4, 2);
        return decoder.decode(new Uint8Array(memory.buffer, pair[0], pair[1] - pair[0] - 1));
      },
      find(needle) {
        const bytes = encoder.encode(needle);
        const ranks = tail + bytes.length;
        const hits = Math.ceil((ranks + count) / 4) * 4;
        reserve(hits + count * 4);
        new Uint8Array(memory.buffer, tail, bytes.length).set(bytes);
        const size = search(length, offsets, masks, tail, bytes.length, ranks, hits);
        return new Uint32Array(memory.buffer, hits, size).slice();
      }
    };
  }

  function workerMain(normalize, scan, packed, completion, recover) {
    const indexes = new Map();
    let compiling;
    self.onmessage = async ({data}) => {
      const {id, kind, op} = data;
      try {
        if (op === "open") {
          if (!compiling) compiling = (async () => {
            try {
              if (data.bytes) return await WebAssembly.compile(Uint8Array.from(atob(data.bytes), c => c.charCodeAt(0)));
            } catch (_) { /* CSP, unsupported instructions or no WebAssembly. */ }
          })();
          const module = await compiling;
          const index = module && packed(module, data.count);
          indexes.set(kind, index || []);
          self.postMessage({id, engine: index ? "wasm" : "js"});
        } else if (op === "add") {
          const index = indexes.get(kind), titles = data.titles.map(normalize);
          if (Array.isArray(index)) index.push(...titles);
          else index.add(titles);
          self.postMessage({id});
        } else {
          const index = indexes.get(kind);
          let hits;
          if (Array.isArray(index)) {
            const ranked = [[], [], [], []];
            scan(index, data.needle, data.needle.split(" "), 0, index.length, ranked);
            hits = Uint32Array.from(ranked.flat());
          } else hits = index.find(data.needle);
          if (!hits.length) hits = Uint32Array.from(recover(index, data.needle, completion));
          self.postMessage({id, hits}, [hits.buffer]);
        }
      } catch (_) { self.postMessage({id, failed: true}); }
    };
  }

  function connect() {
    const source = "(" + workerMain + ")(" + [normalize, scan, packed, completion, recover].join(",") + ")";
    const url = URL.createObjectURL(new Blob([source], {type: "text/javascript"}));
    let worker;
    try { worker = new Worker(url); }
    finally { URL.revokeObjectURL(url); }
    let next = 0, closed = false;
    const pending = new Map();
    function stop() {
      closed = true;
      worker.terminate();
      for (const job of pending.values()) job.reject(new Error("Search worker unavailable."));
      pending.clear();
    }
    worker.onerror = event => { event.preventDefault(); stop(); };
    worker.onmessageerror = stop;
    worker.onmessage = ({data}) => {
      const job = pending.get(data.id);
      if (!job) return;
      pending.delete(data.id);
      if (data.failed) job.reject(new Error("Search index unavailable."));
      else job.resolve(data);
    };
    return {stop, send(message) {
      return new Promise((resolve, reject) => {
        if (closed) throw new Error("Search worker closed.");
        const id = ++next;
        worker.postMessage({...message, id});
        pending.set(id, {resolve, reject});
      });
    }};
  }

  const batch = 2048;
  async function local(entry, needle, current) {
    const {items} = entry;
    const titles = entry.titles || (entry.titles = []);
    const ranked = [[], [], [], []], words = needle.split(" ");
    for (let i = 0; i < items.length; i += batch) {
      if (!current()) return [];
      const end = Math.min(items.length, i + batch);
      while (titles.length < end) titles.push(normalize(items[titles.length].title));
      scan(titles, needle, words, i, end, ranked);
      if (end < items.length) await new Promise(resolve => setTimeout(resolve, 0));
    }
    const ids = ranked.flat();
    if (!ids.length && completion(needle).anchors.length) {
      // Without a worker, yield between batches so Back and new keys win.
      for (let i = 0; i < items.length && ids.length < 64; i += batch) {
        if (!current()) return [];
        for (const j of recover(titles.slice(i, i + batch), needle, completion)) {
          ids.push(i + j);
          if (ids.length === 64) break;
        }
        if (i + batch < items.length) await new Promise(resolve => setTimeout(resolve, 0));
      }
    }
    return ids.map(i => items[i]);
  }

  function create() {
    const entries = new Map();
    let connection, disabled = false, closed = false;
    async function build(kind, entry) {
      const items = entry.items;
      if (root.TVStartup && root.TVSearchWasm === undefined) await root.TVStartup.wasm().catch(() => {});
      if (entries.get(kind) !== entry) return;
      await connection.send({op: "open", kind, count: items.length, bytes: root.TVSearchWasm});
      for (let i = 0; i < items.length; i += batch) {
        if (entries.get(kind) !== entry) return;
        const titles = items.slice(i, i + batch).map(item => item.title);
        await connection.send({op: "add", kind, titles});
      }
    }
    return {
      async matches(kind, items, query, current) {
        const needle = normalize(query);
        if (!needle || closed || !current()) return [];
        let entry = entries.get(kind);
        if (!entry || entry.items !== items) {
          entry = {items};
          entries.set(kind, entry);
        }
        if (items.length >= batch && !disabled) {
          try {
            if (!connection) connection = connect();
            if (!entry.ready) entry.ready = build(kind, entry);
            await entry.ready;
            if (entries.get(kind) !== entry || !current()) return [];
            const {hits} = await connection.send({op: "find", kind, needle});
            if (!current() || entries.get(kind) !== entry) return [];
            const result = new Array(hits.length);
            for (let i = 0; i < hits.length; i++) result[i] = items[hits[i]];
            return result;
          } catch (_) {
            if (connection) connection.stop();
            disabled = true;
          }
        }
        return local(entry, needle, () => !closed && entries.get(kind) === entry && current());
      },
      close() {
        closed = true;
        entries.clear();
        if (connection) connection.stop();
      }
    };
  }
  root.TVSearch = {normalize, create, completion};
})(globalThis);
