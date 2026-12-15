/* A two-hour viewport into the viewer's guide. Only the mounted row window owns DOM. */
(function (root) {
  "use strict";
  const minute = 60000, half = 30 * minute, page = 4 * half, rowCount = 6, nameBlock = 24;
  // The two-hour track is about 55rem wide at any TV resolution (the root font is 1.25vw),
  // so ten minutes is about 4.5rem (110 px at 1080p): narrower cells cannot show a word.
  const sliver = 10 * minute;
  const clamp = (value, lo, hi) => Math.max(lo, Math.min(hi, value));

  function lineup(store, extra, visible) {
    const rows = new Map();
    function add(item, number) {
      if (item?.kind !== "live" || !visible(item)) return;
      const existing = rows.get(item.id);
      if (existing) {
        if (existing.item.recentRef && !item.recentRef) existing.item = item;
        return;
      }
      rows.set(item.id, {item, number:number || "", personal:!!number});
    }
    for (const slot of store.numberedChannels()) add(slot.item, slot.number);
    for (const item of store.favorites()) add(item);
    for (const item of store.recentChannels()) add(item);
    for (const item of extra) add(item);
    // A number on screen always tunes its row, as number entry does (launch.js): personal numbers
    // first, then a provider number only where no personal slot or earlier row already owns it (C23).
    const list = Array.from(rows.values()), taken = new Set();
    for (const row of list) if (row.personal) taken.add(String(row.number));
    for (const row of list) {
      if (row.personal) continue;
      const own = row.item.channelNumber == null ? "" : String(row.item.channelNumber);
      row.number = own && !taken.has(own) ? row.item.channelNumber : "";
      if (row.number !== "") taken.add(own);
    }
    for (const row of list) delete row.personal;
    return list;
  }

  function schedule(rows, now) {
    return rows.filter(p => p && typeof p.title === "string" && Number.isFinite(p.start) && Number.isFinite(p.end) &&
      p.end > p.start && p.end > now - 2 * half && p.start < now + 14 * half).sort((a,b) => a.start - b.start || b.end - a.end);
  }

  // Preserve gaps as navigable cells. For overlapping listings, the later start takes over.
  function segments(rows, min, max) {
    const cells = [];
    let cursor = min;
    for (let i = 0; i < rows.length; i++) {
      const p = rows[i];
      if (i && p.start === rows[i-1].start) continue;
      let next = i + 1;
      while (next < rows.length && rows[next].start === p.start) next++;
      const start = Math.max(min, p.start), end = Math.min(max, p.end, rows[next]?.start ?? max);
      if (end <= cursor || start >= max) continue;
      if (start > cursor) cells.push({start:cursor, end:start});
      cells.push({start, end, program:p});
      cursor = end;
    }
    if (cursor < max) cells.push({start:cursor, end:max});
    return cells;
  }

  // Signed in, each row's live directory channel (live-directory.js channelsFor): the
  // catalog's name for it, as Home's On now shows it, and the copy that carries its guide.
  // Kept per account binding, so reopening the guide names its rows at once.
  const directories = new WeakMap();
  function directory(feed) {
    let book = directories.get(feed);
    if (!book) directories.set(feed, book = {rows:new Map(), asked:new Map()});
    return book;
  }

  function reader({feed, provider, cache, resolveRecent, current, update}) {
    const controller = new AbortController(), inflight = new Set(), short = new Map();
    let wanted = [], around = [], batch, timer, stopped = false;
    function cached(id) {
      const entry = cache.get(id);
      return entry?.until > Date.now() ? entry : null;
    }
    const active = () => !stopped && current();
    const channelOf = id => feed ? directory(feed).rows.get(id)?.channel || null : null;
    function lookUp() {
      const book = directory(feed), t = Date.now();
      const missing = around.filter(item => !(book.rows.get(item.id)?.until > t) && !book.asked.has(item.id));
      if (!missing.length || !root.TVLiveDirectory?.channelsFor) return;
      const read = root.TVLiveDirectory.channelsFor(feed, missing, active).then(found => {
        if (!found) return;
        for (const item of missing) {
          const channel = found.get(item.id);
          book.rows.delete(item.id);
          book.rows.set(item.id, {until:Date.now() + 10 * minute, channel:channel &&
            {title:channel.title, now:channel.now, next:channel.next, guide:channel.guide}});
        }
        while (book.rows.size > 600) book.rows.delete(book.rows.keys().next().value);
        if (active()) for (const item of missing) update(item.id);
      }).catch(() => {}).finally(() => { for (const item of missing) book.asked.delete(item.id); });
      for (const item of missing) book.asked.set(item.id, read);
    }
    // A saved copy without a schedule of its own shows its channel's, read from the copy
    // the directory took the channel's now and next from (Home's On now shows the same).
    // Catch-up stays with each copy's own archive, never the source copy's flags.
    async function borrowed(item) {
      await directory(feed).asked.get(item.id);
      const source = channelOf(item.id)?.guide, own = feed.identify(item);
      if (!active() || !source || !own || source.catalogId === own.catalogId) return [];
      try {
        const rows = await feed.programs(source, controller.signal);
        return rows.map(p => ({...p, channelId:item.id, catchup:false}));
      } catch (_) { return []; }
    }
    async function full(item) {
      inflight.add(item.id);
      try {
        const channel = !feed && item.recentRef ? await resolveRecent(item) : item;
        if (!active() || !wanted.some(row => row.id === item.id)) return;
        let rows = channel ? await (feed ? feed.programs(channel, controller.signal) : provider.guide(channel)) : [];
        if (feed && active() && !schedule(rows, Date.now()).length) rows = await borrowed(item);
        if (active()) put(item, rows, 180000, false, channel);
      } catch (_) {
        if (active()) put(item, [], 30000, true);
      } finally {
        inflight.delete(item.id);
        if (active()) pump();
      }
    }
    function put(item, rows, ttl, failed = false, channel) {
      cache.delete(item.id);
      cache.set(item.id, {rows:schedule(rows, Date.now()), until:Date.now()+ttl, failed, catchupDays:channel?.catchupDays});
      if (cache.size > 80) cache.delete(cache.keys().next().value);
      update(item.id);
    }
    function pump() {
      if (!active()) return;
      for (const item of wanted) {
        if (inflight.size >= 3) break;
        if (!cached(item.id) && !inflight.has(item.id)) full(item);
      }
    }
    async function readWindow() {
      if (!active()) return;
      if (feed) lookUp();
      const missing = wanted.filter(item => !short.has(item.id) && !cached(item.id));
      if (!batch && feed?.nowNext && missing.length) {
        for (const item of missing) short.set(item.id, []);
        batch = feed.nowNext(missing, controller.signal).then(result => {
          if (!active()) return;
          for (const item of missing) {
            if (!wanted.some(row => row.id === item.id)) continue;
            const entry = result.get(feed.identify(item)?.catalogId);
            short.set(item.id, schedule([entry?.now, entry?.next], Date.now()));
            if (!cached(item.id)?.rows.length) update(item.id);
          }
        }).catch(() => {}).finally(() => { batch = null; if (active()) readWindow(); });
      }
      pump();
    }
    return {
      // `items` need schedules; `names` (a wider window) need their directory channel.
      window(items, names = items) {
        wanted = items; around = names;
        const ids = new Set(items.map(item => item.id));
        for (const id of short.keys()) if (!ids.has(id)) short.delete(id);
        if (!timer) timer = setTimeout(() => { timer = null; readWindow(); }, 20);
      },
      rows(id) {
        const entry = cached(id);
        if (entry?.rows.length) return entry.rows;
        if (short.get(id)?.length) return short.get(id);
        const channel = channelOf(id);
        return channel ? schedule([channel.now, channel.next], Date.now()) : [];
      },
      name(id) { return channelOf(id)?.title || ""; },
      catchupDays(id) { return cached(id)?.catchupDays; },
      status(id) { const entry = cached(id); return entry ? entry.failed ? "Guide unavailable" : "No programme information" : "Loading guide…"; },
      close() { stopped = true; clearTimeout(timer); controller.abort(); short.clear(); wanted = []; }
    };
  }

  function mount({root:host, frame, store, provider, feed, cache, current, visible, resolveRecent, play, details, reminderChanged, notice, preview, focusGrid}) {
    const doc = host.ownerDocument;
    function node(tag, cls, text) {
      const result = doc.createElement(tag);
      result.className = cls;
      if (text != null) result.textContent = text;
      return result;
    }
    // Signed in, the live directory's channel name (Home's On now); otherwise the label rule.
    const clean = item => data.name(item.id) || TVLibrary.presentation(item, item.displayTitle || item.title).title;
    const wrap = node("section", "gg"), header = node("header", "gg-head");
    const title = node("h1", "", "Guide · My Channels"), name = node("h2", ""), meta = node("p", "gg-meta");
    const synopsis = node("p", "gg-synopsis"), footer = node("p", "gg-keys");
    const grid = node("div", "gg-grid"), axis = node("div", "gg-axis"), ticks = node("div", "gg-times");
    const body = node("div", "gg-body"), marker = node("div", "gg-marker");
    const channelLabel = node("span", "gg-channel-label", "Channel");
    grid.setAttribute("role","grid"); grid.setAttribute("aria-label","My Channels programme guide");
    grid.tabIndex = 0; grid.dataset.libKey = "guide/cursor";
    marker.setAttribute("aria-hidden","true");
    axis.append(channelLabel,ticks); grid.append(axis,body,marker);
    header.append(title,meta,name,synopsis); wrap.append(header,grid,footer); host.append(wrap);
    if (preview) host.classList.add("gg-preview","lib-has-preview");
    const shown = new Map();
    let model = [], index = 0, first = 0, min, max, at, left, inColumn = false;
    const numbers = new Map();
    let selected, sheet, releaseSheet, padKey, digits = "", digitMissing = "", digitTimer, nextId = 0, disposed = false;
    const now = () => Date.now();
    const active = () => !disposed && current() && !doc.hidden;
    const data = reader({feed, provider, resolveRecent, cache, current:active, update(id) {
      const row = shown.get(id);
      if (row) { row.name.textContent = clean(row.item); paintCells(row); highlight(); }
    }});
    function limits() { const t = now(); min = t-half; max = t+12*half; }
    limits();
    const origin = min;
    at = clamp(frame.guideTime ?? now(), min, max-1);
    left = clamp(frame.guideLeft ?? min, min, max-page);
    inColumn = !!frame.guideColumn;

    function place(el, start, end) {
      const x = Math.max(start,left), width = Math.min(end,left+page)-x;
      el.style.left = (100*(x-origin)/page) + "%";
      el.style.width = (100*width/page) + "%";
    }
    function timeAxis() {
      ticks.replaceChildren();
      for (let t = Math.ceil(left/half)*half; t < left+page; t+=half) {
        const label = node("span","",TVFormat.time(t));
        label.style.left = 100*(t-left)/page + "%";
        ticks.append(label);
      }
      const fraction = (now()-left)/page;
      marker.hidden = fraction < 0 || fraction >= 1;
      marker.style.transform = "translateX(" + 100*fraction + "%)";
    }
    function paintCells(row) {
      row.cells = segments(data.rows(row.item.id), min, max);
      const fragment = doc.createDocumentFragment();
      // Programmes with a reminder carry a bell, so the viewer sees that Remind me took.
      const reminded = new Set((store.reminders?.() || []).filter(r => r.id === row.item.id).map(r => r.start));
      row.controls = new Map();
      for (const cell of row.cells) {
        if (cell.end <= left || cell.start >= left+page) continue;
        const p = cell.program, label = p?.title || data.status(row.item.id), range = p && TVFormat.range(p.start,p.end);
        const b = node("button","gg-cell");
        b.type = "button"; b.tabIndex = -1; b.id = "gg-cell-" + (++nextId);
        b.setAttribute("role","gridcell");
        // Too narrow to read: an empty cell, named for assistive tech; the header line
        // carries its title and times when it is selected.
        if (Math.min(cell.end,left+page) - Math.max(cell.start,left) < sliver) {
          b.classList.add("gg-sliver");
          b.setAttribute("aria-label", [label,range].filter(Boolean).join(", "));
        } else {
          b.append(node("strong","",label));
          if (range) b.append(node("small","",range));
        }
        if (!p) b.classList.add("gg-empty");
        if (p) {
          if (p.start <= now() && p.end > now()) b.classList.add("gg-airing");
          else if (p.end <= now()) b.classList.add("gg-past");
          if (reminded.has(p.start)) {
            b.classList.add("gg-reminded");
            b.setAttribute("aria-description", "Reminder set");
          }
        }
        place(b,cell.start,cell.end);
        b.onclick = () => { selectRow(row); at = Math.max(left,cell.start); inColumn = false; highlight(); grid.focus(); activate(); };
        row.controls.set(cell.start,b);
        fragment.append(b);
      }
      row.lane.style.transform = "translateX(" + (100*(origin-left)/page) + "%)";
      row.lane.replaceChildren(fragment);
    }
    function makeRow(slot) {
      const item = slot.item, row = {item, box:node("div","gg-row"), lane:node("div","gg-lane")};
      const track = node("div","gg-track");
      track.append(row.lane);
      row.box.setAttribute("role","row");
      row.label = node("button","gg-channel"); row.label.tabIndex = -1; row.label.id = "gg-channel-"+(++nextId);
      row.label.setAttribute("role","rowheader");
      row.number = node("small","",slot.number);
      row.label.append(row.number);
      if (/^https?:\/\//i.test(item.image || "")) {
        const img = node("img",""); img.alt = ""; img.decoding = "async"; img.src = item.image; row.label.append(img);
      }
      row.name = node("strong","",clean(item));
      row.label.append(row.name);
      row.label.onclick = () => { selectRow(row); inColumn = true; highlight(); options(); };
      row.box.append(row.label,track); body.append(row.box); paintCells(row);
      return row;
    }
    function selectRow(row) { index = row.index; }
    function windowRows(redraw = false) {
      first = clamp(first,0,Math.max(0,model.length-rowCount));
      if (index < first) first = index;
      if (index >= first+rowCount) first = index-rowCount+1;
      const keep = new Set();
      for (let i=first; i<Math.min(first+rowCount,model.length); i++) {
        const slot = model[i], id = slot.item.id;
        let row = shown.get(id);
        if (!row) { row = makeRow(slot); shown.set(id,row); }
        else if (redraw) paintCells(row);
        row.number.textContent = slot.number;
        row.index = i; row.box.style.transform = "translateY("+100*(i-first)+"%)";
        row.box.setAttribute("aria-rowindex", String(i+1)); keep.add(id);
      }
      for (const [id,row] of shown) if (!keep.has(id)) { row.box.remove(); shown.delete(id); }
      const visible = model.slice(first,first+rowCount);
      const near = [...visible,...model.slice(Math.max(0,first-2),first),...model.slice(first+rowCount,first+rowCount+2)];
      // Names come a block at a time, so holding a key down asks once per block, not per row.
      const block = Math.floor(first/nameBlock)*nameBlock;
      data.window(near.map(slot=>slot.item), model.slice(Math.max(0,block-nameBlock),block+2*nameBlock).map(slot=>slot.item));
      grid.setAttribute("aria-rowcount",String(model.length));
    }
    function cellAt(row) { return row.cells.find(c=>c.start<=at && at<c.end); }
    function highlight() {
      selected?.classList.remove("gg-selected"); selected?.removeAttribute("aria-selected");
      const slot = model[index], row = slot && shown.get(slot.item.id);
      if (!row) {
        grid.removeAttribute("aria-activedescendant"); selected = null;
        name.textContent = "No channels yet"; meta.textContent = "";
        synopsis.textContent = "Save a live channel to Favorites or open the guide from a channel category."; footer.textContent = "Back to browse"; return;
      }
      const cell = cellAt(row), p = cell?.program;
      selected = inColumn ? row.label : row.controls.get(cell?.start);
      if (selected) {
        selected.classList.add("gg-selected"); selected.setAttribute("aria-selected","true");
        grid.setAttribute("aria-activedescendant",selected.id);
      } else {
        grid.removeAttribute("aria-activedescendant");
      }
      frame.guideId = slot.item.id; frame.guideTime = at; frame.guideLeft = left; frame.guideColumn = inColumn;
      // Without a programme the headline is the channel, and the line under it says why, quietly.
      meta.textContent = p ? [clean(slot.item),TVFormat.range(p.start,p.end)].join("  ·  ") : inColumn ? "" : data.status(slot.item.id);
      name.textContent = inColumn || !p ? clean(slot.item) : p.title;
      synopsis.textContent = TVFormat.programmeDescription(p);
      footer.textContent = digitMissing ? "No channel " + digitMissing : digits ? "Channel " + digits : "◀ ▶ Programme   ·   ▲ ▼ Channel   ·   CH ± 2 hours   ·   Hold OK  Channel options";
    }
    function rebuild(id) {
      model = lineup(store,frame.extra || [],visible);
      numbers.clear();
      model.forEach((slot, i) => {
        const n = Number(slot.number);
        if (n > 0 && !numbers.has(n)) numbers.set(n, i);
      });
      index = Math.max(0,model.findIndex(s=>s.item.id === id));
      windowRows(true); timeAxis(); highlight();
    }
    function pan(direction) {
      const newLeft = clamp(left+direction*page,min,max-page);
      const newAt = clamp(at + direction*page,newLeft,newLeft+page-1);
      left = newLeft; at = newAt; inColumn = false;
      timeAxis(); windowRows(true); highlight();
    }
    function horizontal(direction) {
      const row = shown.get(model[index].item.id);
      if (inColumn) {
        if (direction < 0) { const menu = root.TVFocus?.exitLeft(); if (menu) menu.focus(); return; }
        inColumn=false; highlight(); return;
      }
      const cell = cellAt(row), i = row.cells.indexOf(cell), next = row.cells[i+direction];
      if (!next) { if (direction<0) inColumn=true; highlight(); return; }
      const pad = Math.min(15 * minute, Math.floor((next.end - next.start) / 2), Math.floor(page / 4));
      if (direction > 0) {
        at = next.start;
        if (at < left || Math.min(next.end, left + page) - at < pad) {
          left = clamp(at, min, max - page);
          timeAxis(); windowRows(true);
        }
      } else {
        const visibleEnd = Math.min(next.end, left + page);
        if (next.end <= left || visibleEnd - Math.max(next.start, left) < pad) {
          left = clamp(Math.max(next.start, next.end - page), min, max - page);
          timeAxis(); windowRows(true);
        }
        at = Math.max(next.start, Math.min(next.end - 1, left > next.start ? left : next.start));
      }
      highlight();
    }

    function closeSheet() {
      sheet?.remove(); sheet=null; padKey=null;
      releaseSheet?.(); releaseSheet=null;
      if (active()) grid.focus({preventScroll:true});
    }
    function dialog(label) {
      sheet?.remove();
      releaseSheet?.(); releaseSheet=null;
      padKey=null;
      sheet = node("section","lib-sheet gg-sheet"); sheet.setAttribute("role","dialog");
      sheet.setAttribute("aria-modal","true"); sheet.setAttribute("aria-label",label);
      sheet.tvNavigate = (direction, currentEl) => {
        if (direction[0] !== 0) return true;
        const list = Array.from(sheet.querySelectorAll("button:enabled"));
        const pos = list.indexOf(currentEl);
        return list[clamp(pos + direction[1], 0, list.length - 1)] || true;
      };
      sheet.append(node("h2","",label)); wrap.append(sheet);
      releaseSheet = root.TVFocus?.ownDialog?.(sheet, closeSheet) || null;
    }
    function action(label,fn) {
      const b=node("button","lib-sheet-row",label); b.type="button"; b.onclick=fn; sheet.append(b); return b;
    }
    function options() {
      const slot=model[index], item=slot.item;
      const mine=store.numberedChannels(), pos=mine.findIndex(s=>s.item.id===item.id);
      const favorite = store.favorites().some(i=>i.kind==="live" && i.id===item.id);
      dialog(clean(item));
      const change = fn => { fn?.(); closeSheet(); rebuild(item.id); };
      if (pos>0) action("Move up",()=>change(()=>store.moveChannel(item,-1)));
      if (pos>=0 && pos<mine.length-1) action("Move down",()=>change(()=>store.moveChannel(item,1)));
      if (favorite) action("Set number",()=>{
        dialog("Set channel number");
        let hint;
        padKey = TVNative.numberPad(sheet,2,"Save",n=>{
          if (store.setChannelNumber(item,Number(n))) { change(); return; }
          if (!hint) hint = sheet.appendChild(node("p","tvp-sheet-note"));
          hint.textContent = "Choose a number from 1 to 99.";
        },closeSheet);
        sheet.tvKey = (k, ev) => { padKey?.(k, ev); return true; };
      });
      action(favorite ? "Remove from My Channels" : "Add to My Channels",()=>change(()=>store.toggleFavorite(item)));
      action("Channel details",()=>{closeSheet();details(item);});
      action("Close",closeSheet); sheet.querySelector("button").focus();
    }
    function activate() {
      if (!model.length) return;
      if (inColumn) return options();
      const item = model[index].item, cell = cellAt(shown.get(item.id));
      const p = cell?.program, t = now();
      const airing = p ? p.start <= t && t < p.end : cell && cell.start <= t && t < cell.end && at <= t;
      if (airing) return play(item, undefined, model.map(slot=>slot.item));
      const archiveItem = item.recentRef ? {...item, catchupDays:data.catchupDays(item.id) ?? item.catchupDays} : item;
      if (p && p.end <= t && ((feed && p.catchup) || provider.canArchive?.(archiveItem,p))) {
        return play(item,p,model.map(slot=>slot.item));
      }
      dialog(p?.title || clean(item));
      if (!p) sheet.append(node("p","gg-meta","No programme information for this time."));
      if (p) {
        sheet.append(node("p","gg-meta",clean(item)+"  ·  "+TVFormat.range(p.start,p.end)));
        const summary = TVFormat.programmeDescription(p);
        if (summary) sheet.append(node("p","",summary));
        if (p.start>t) {
          const saved=store.reminders().some(r=>r.id===item.id && r.start===p.start);
          action(saved?"Cancel reminder":"Remind me",()=>{
            if (!store.setReminder({...item,title:clean(item)},p,!saved)) {
              sheet.querySelector(".gg-meta").textContent = "Couldn’t save this reminder.";
              return;
            }
            closeSheet(); reminderChanged?.();
            const row = shown.get(item.id);
            if (row) { paintCells(row); highlight(); }
            notice?.(saved ? "Reminder cancelled · " + p.title : "Reminder set · " + TVFormat.time(p.start) + "  " + p.title);
          });
        }
      }
      action("Close",closeSheet); sheet.querySelector("button").focus();
    }
    function key(key,event) {
      if (!wrap.contains(doc.activeElement)) return false;
      if (event.repeat && ["Back","Escape","BrowserBack","Backspace"].includes(key)) return true;
      if (sheet) {
        if (padKey) { padKey(key,event); return true; }
        if (["Back","Escape","BrowserBack","Backspace"].includes(key)) closeSheet();
        else if (key==="Enter" && !event.repeat) doc.activeElement.click();
        else if (key==="ArrowDown" || key==="ArrowUp") {
          const list=Array.from(sheet.querySelectorAll("button")), n=list.indexOf(doc.activeElement);
          list[clamp(n+(key==="ArrowDown"?1:-1),0,list.length-1)].focus();
        }
        return true;
      }
      if (!model.length) return false;
      if (/^[0-9]$/.test(key)) {
        if (event.repeat) return true;
        ok?.cancel();
        digitMissing = "";
        digits=(digits+key).slice(-12); clearTimeout(digitTimer);
        const target = numbers.get(Number(digits));
        if (target !== undefined) { index=target; windowRows(); }
        highlight();
        digitTimer=setTimeout(()=>{
          const missing = digits && !numbers.has(Number(digits)) ? digits : "";
          digits="";
          digitMissing = missing;
          highlight();
          if (missing) digitTimer = setTimeout(() => { digitMissing = ""; highlight(); }, 1800);
        },1400);
        return true;
      }
      if (digits && key==="Enter") {
        clearTimeout(digitTimer);
        const missing = !numbers.has(Number(digits)) ? digits : "";
        digits=""; digitMissing = missing; highlight();
        if (missing) digitTimer = setTimeout(() => { digitMissing = ""; highlight(); }, 1800);
        return true;
      }
      digits=""; digitMissing="";
      if (key==="ArrowDown" || key==="ArrowUp") {
        ok?.cancel();
        index=clamp(index+(key==="ArrowDown"?1:-1),0,model.length-1);
        if (index<first || index>=first+rowCount) windowRows();
        highlight();
      } else if (key==="ArrowRight" || key==="ArrowLeft") { ok?.cancel(); horizontal(key==="ArrowRight"?1:-1); }
      else if (key==="ChannelUp" || key==="ChannelDown") { ok?.cancel(); if (!event.repeat) pan(key==="ChannelUp"?1:-1); }
      else if (key==="Info" || key==="ColorF2Yellow" || key==="ContextMenu") { ok?.cancel(); if (!event.repeat) options(); }
      else if (key==="Enter") { if (!ok) { if (!event.repeat) activate(); } else ok.down(grid, event.repeat); }
      else return false;
      return true;
    }
    function tick() {
      if (!active()) return;
      // Keep a live cursor on air while a viewer looking ahead keeps their chosen time.
      const previousNow=min+half;
      limits();
      if (Math.abs(at-previousNow)<minute) at=now();
      at=clamp(at,min,max-1); left=clamp(left,min,max-page);
      if (at<left || at>=left+page) left=clamp(at-half,min,max-page);
      timeAxis(); windowRows(true); highlight();
    }
    // OK acts on release, so holding it opens the channel's options instead (the SolarCell
    // remote has no colour keys); a press watches, replays or opens the programme as before.
    const ok = root.TVNative?.okPress?.({hold:() => { if (active() && !sheet && wrap.contains(doc.activeElement)) options(); }, press:() => { if (active() && !sheet && wrap.contains(doc.activeElement)) activate(); }});
    function release(event) {
      if (ok && root.TVNative.keyName(event) === "Enter" && ok.up()) event.preventDefault();
    }
    doc.addEventListener("keyup", release, true);
    rebuild(frame.guideId);
    if (focusGrid) focusGrid(grid); else grid.focus({preventScroll:true});
    store.refreshFavorites?.().then(()=>{if (active()) rebuild(frame.guideId);}).catch(()=>{});
    const ticker=setInterval(tick,30000);
    doc.addEventListener("visibilitychange",tick);
    return {key, close() {
      disposed=true; data.close(); clearInterval(ticker); clearTimeout(digitTimer); ok?.cancel();
      doc.removeEventListener("visibilitychange",tick); doc.removeEventListener("keyup",release,true); sheet?.remove(); releaseSheet?.(); releaseSheet=null;
    }};
  }

  // One timer per active viewer. Consume only the displayed reminder, including when
  // several programmes start at once or the app returns from the TV Home screen.
  function watchReminders({store, allowed, tune}) {
    let timer, hideTimer, toast, stopped = false, pending, release;
    const doc=root.document;
    function dismiss() {
      clearTimeout(hideTimer);
      toast?.remove(); toast=null; pending=null;
      if (release) { release(); release = null; } else root.removeEventListener("keydown",key,true);
    }
    function accept() {
      const r=pending;
      dismiss();
      if (r && allowed() && !doc.hidden && r.end>Date.now()) tune(r);
      check();
    }
    function key(e) {
      if (!allowed() || doc.hidden) { dismiss(); return; }
      if (e.key==="Enter" || e.keyCode===13) {
        e.preventDefault(); e.stopImmediatePropagation();
        if (!e.repeat) accept();
      } else if (["Back","Escape","Backspace","BrowserBack"].includes(e.key) || e.keyCode===10009) {
        e.preventDefault(); e.stopImmediatePropagation(); dismiss(); check();
      } else { dismiss(); check(); }
    }
    function check() {
      clearTimeout(timer);
      if (stopped || doc.hidden) { dismiss(); return; }
      if (toast && allowed()) return;
      if (toast) dismiss();
      const rows=store.reminders(), t=Date.now(), next=rows[0];
      if (!next) return;
      if (next.start>t || !allowed()) {
        timer=setTimeout(check,next.start>t ? Math.min(60000,next.start-t) : 2000);
        return;
      }
      store.setReminder({kind:"live",id:next.id},next,false);
      if (store.isHidden({kind:"live",id:next.id})) { timer=setTimeout(check,0); return; }
      pending=next;
      toast=doc.createElement("div"); toast.className="tv-remote-prompt gg-reminder"; toast.setAttribute("role","status");
      const copy=doc.createElement("span"), button=doc.createElement("button");
      copy.textContent=[next.title,next.channel].filter(Boolean).join("  ·  ");
      button.textContent="OK to tune"; button.onclick=accept;
      toast.append(copy,button); doc.body.append(toast);
      release = root.TVNative?.input?.listen("reminder", key);
      if (!release) root.addEventListener("keydown",key,true);
      hideTimer=setTimeout(()=>{dismiss();check();},Math.min(15000,next.end-t));
    }
    function leave() { clearTimeout(timer); dismiss(); }
    doc.addEventListener("visibilitychange",check); root.addEventListener("pagehide",leave); root.addEventListener("pageshow",check);
    check();
    return {check,close() {
      stopped=true; leave(); doc.removeEventListener("visibilitychange",check);
      root.removeEventListener("pagehide",leave); root.removeEventListener("pageshow",check);
    }};
  }

  const api={mount,watchReminders,lineup,segments};
  if (typeof module!=="undefined" && module.exports) module.exports=api;
  if (root) root.TVGuideGrid=api;
})(typeof window==="undefined" ? null : window);
