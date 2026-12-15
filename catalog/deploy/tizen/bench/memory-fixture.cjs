// Additional synthetic endpoints for the staged widget. Generate strings once
// in Node so fixture arrays do not contribute to renderer heap measurements.
const http = require("node:http");
const {once} = require("node:events");
async function catalogFixture(large) {
  const groups = [{category_id:"1", category_name:"Featured"}, {category_id:"2",category_name:"Archive"},
    {category_id:"3",category_name:"Collection"}];
  const counts = {remote:0, local:0, sync:0, pages:0, nextPages:0, exposures:0};
  function media(kind, id) {
    return {id:"1:"+kind+":"+id, remote_id:String(id), provider_id:1, type:kind.toUpperCase(),
      name:"Catalog "+kind+" "+id, active:true, logo_url:origin+"/art/"+(id%128)+".svg", rating:8};
  }
  let pendingCommandPolls = 0;
  const lists = new Map();
  const svg = Buffer.from('<svg xmlns="http://www.w3.org/2000/svg" width="160" height="240"><rect width="160" height="240" fill="#245"/></svg>');
  const server = http.createServer(async (req, res) => {
    const url = new URL(req.url, "http://localhost"), action = url.searchParams.get("action");
    res.setHeader("access-control-allow-origin", "*");
    res.setHeader("access-control-allow-methods", "GET, PUT, POST, OPTIONS");
    res.setHeader("access-control-allow-headers", req.headers["access-control-request-headers"] || "*");
    if (req.method === "OPTIONS") { res.end(); return; }
    if (url.pathname.startsWith("/art/")) {
      res.writeHead(200, {"content-type":"image/svg+xml","cache-control":"public, max-age=86400"});
      res.end(svg); return;
    }
    let result;
    if (url.pathname === "/player_api.php") {
      if (!action) result = {user_info:{auth:1,status:"Active"}};
      else if (action.endsWith("_categories")) result = groups;
      else if (lists.has(action)) result = lists.get(action)[url.searchParams.get("category_id") || "all"];
      else if (action === "get_series_info") result = {info:{plot:"Synthetic series"}, episodes:{1:[{id:17,title:"Pilot",episode_num:1}]}};
      else if (action === "get_vod_info") result = {info:{plot:"Synthetic film",duration_secs:1800}};
      else result = {epg_listings:[]};
    } else if (url.pathname === "/v1/live/directory") {
      // The retention soak exercises repeated replacements of the provider category grid.
      res.writeHead(503); res.end(); return;
    } else if (url.pathname === "/v1/me/home") {
      result = {sections:["movie", "series"].map(kind => ({id:"picks-"+kind, title:"Recommended "+kind,
        items:Array.from({length:24}, (_,i) => {
          const row = media(kind, i+1);
          return {id:"pick-"+kind+"-"+i, kind:row.type, media_id:row.id, provider_id:1,
            delivery_id:"fixture-"+kind, media:row};
        })}))};
    } else if (url.pathname === "/v1/genres") {
      result = {items:["drama","comedy"].map(id => ({id, name:id, count:120}))};
    } else if (url.pathname === "/v1/media" && !url.searchParams.has("q")) {
      const kind = url.searchParams.get("type").toLowerCase();
      const offset = Number(url.searchParams.get("cursor")) || 0, limit = Number(url.searchParams.get("limit")) || 60;
      const length = Math.min(limit, 120-offset);
      result = {items:Array.from({length}, (_,i) => media(kind, offset+i+1)), next_cursor:offset+length<120 ? String(offset+length) : ""};
      counts.pages++;
      if (offset) counts.nextPages++;
    } else if (url.pathname === "/v1/media") {
      const kind = url.searchParams.get("type");
      if (url.searchParams.get("q") === "beacon") { counts.local++; res.writeHead(503); res.end(); return; }
      if (url.searchParams.has("q")) counts.remote++;
      result = {items:[{id:"1:"+kind.toLowerCase()+":1", remote_id:"1", provider_id:1, type:kind, name:"Catalog hit", active:true}]};
    } else if (url.pathname === "/v1/media/now-next") {
      const now = Date.now();
      result = {items:url.searchParams.get("ids").split(",").map(id => ({media_id:id,
        now:{title:"Fixture broadcast",start_at:new Date(now-30000),end_at:new Date(now+600000)}}))};
    } else if (/^\/v1\/me\/devices\/[^/]+\/commands$/.test(url.pathname) && url.searchParams.get("wait") === "15") {
      // An idle TV has one outstanding command poll. Immediate empty replies
      // continually allocate request/abort listeners during a heap sample.
      pendingCommandPolls++;
      server.emit("command-poll");
      const timer = setTimeout(() => { res.writeHead(204); res.end(); }, 15000);
      res.once("close", () => { clearTimeout(timer); pendingCommandPolls--; });
      return;
    } else if (url.pathname === "/v1/me/sync") {
      let text = ""; for await (const chunk of req) text += chunk;
      const body = JSON.parse(text);
      const kinds = {recommendation_events:"recommendation_event",progress:"progress",favorites:"favorite"};
      result = {results:Object.entries(kinds).flatMap(([key,kind]) => (body[key] || []).map(row => ({kind,event_id:row.event_id,accepted:true})))};
      counts.sync++;
      counts.exposures += (body.recommendation_events || []).filter(row => row.event_type === "recommendation_exposure").length;
      if (counts.exposures) server.emit("exposure");
    } else result = {items:[]};
    res.setHeader("content-type","application/json");
    res.end(typeof result === "string" ? result : JSON.stringify(result));
  });
  await new Promise(resolve => server.listen(0, "127.0.0.1", resolve));
  const origin = "http://127.0.0.1:" + server.address().port;
  for (const [action,kind,total] of [["get_live_streams","live",25000],["get_vod_streams","movie",150000],["get_series","series",30000]]) {
    const n = large ? total : 6208;
    const rows = Array.from({length:n}, (_, i) => ({
      [kind === "series" ? "series_id" : "stream_id"]: i+1, category_id:i<64 ? "1" : i<4160 ? "2" : "3",
      name:(i%199 === 0 ? "Beacon" : "Fixture") + " " + kind + " " + i, genre:"Drama", plot:"Synthetic catalog description.",
      [kind === "series" ? "cover" : "stream_icon"]:origin+"/art/"+(i%128)+".svg"
    }));
    lists.set(action,{all:JSON.stringify(rows),...Object.fromEntries(groups.map(({category_id:id}) =>
      [id,JSON.stringify(rows.filter(row => row.category_id === id))]))});
  }
  async function waitForExposure() {
    if (!counts.exposures) await once(server, "exposure", {signal:AbortSignal.timeout(20000)});
  }
  async function waitForCommandPoll() {
    if (!pendingCommandPolls) await once(server, "command-poll", {signal:AbortSignal.timeout(20000)});
  }
  return {origin, counts, waitForExposure, waitForCommandPoll, close:() => {server.closeAllConnections();return new Promise(resolve => server.close(resolve));}};
}

function install({origin, account}) {
  const nativeFetch = window.fetch.bind(window);
  window.fetch = (address, init) => {
    const url = new URL(address, location.href);
    if (!["https://provider.invalid","https://catalog.example.invalid"].includes(url.origin)) throw Error("Unexpected synthetic origin");
    const household = ["/account/v1/bootstrap","/v1/me/profiles","/v1/me/favorites"].includes(url.pathname);
    return nativeFetch((household ? account : origin) + url.pathname + url.search, init);
  };
  const listeners = new Map();
  let nextId = 0;
  const stats = window.soak = {plays:0, closed:0, pressure(status) { for (const fn of listeners.values()) fn({status}); },
    listenerCount:() => listeners.size};
  window.tizen = {systeminfo:{
    addPropertyValueChangeListener(property, fn) { if (property !== "MEMORY") throw Error("Unknown property"); listeners.set(++nextId,fn); return nextId; },
    removePropertyValueChangeListener(id) {listeners.delete(id);}
  }};
  window.webapis = {network:{}, avplay:{
    open() {}, setListener() {}, setDisplayRect() {}, setDisplayMethod() {}, setSilentSubtitle() {},
    prepareAsync(ready) {queueMicrotask(ready);}, play() {stats.plays++;}, stop() {}, close() {stats.closed++;},
    getTotalTrackInfo:() => [], getCurrentStreamInfo:() => [], getCurrentTime:() => 0, getDuration:() => 1800000
  }};
}
module.exports = {catalogFixture, install};
