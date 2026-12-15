// Wire responses for the staged widget. No passthrough to the network.
const homeRows = require("../tests/fixtures/home-rows.cjs");
const {installDirectory} = require("../tests/fixtures/live-directory.cjs");

const epoch = Date.UTC(2026, 10, 30, 12, 15);
const provider = "https://provider.invalid";
const account = "https://catalog.example.invalid";
const names = ["Beacon News", "Music Box", "Eastern Music", "Later News"];
const heights = {1:1080, 2:720, 3:2160, 4:1080, 11:720, 12:2160};

function fixture(extendedLineup = false) {
  const home = {profileStore:{}}, directory = {profileStore:{}};
  homeRows(home, epoch);
  installDirectory(directory);
  const groups = [{category_id:"1", category_name:"Featured"}, {category_id:"2", category_name:"Archive"}];
  const list = (length, make) => Array.from({length}, (_, i) => make(i + 1));
  const lists = {
    get_live_streams:list(extendedLineup ? 28 : 16, id => ({stream_id:id, num:id, category_id:id <= (extendedLineup ? 24 : 9) ? "1" : "2",
      name:(names[id-1] || (id === 9 ? "Station Nine" : extendedLineup ? "Station " + id : "Beacon News copy " + id)) + (id === 3 ? " 4K" : " HD")})),
    get_vod_streams:list(72, id => ({stream_id:id, category_id:id <= 60 ? "1" : "2", name:"X Film " + String(id).padStart(2,"0"), rating:8})),
    get_series:list(12, id => ({series_id:id, category_id:"1", name:"Voyage " + id}))
  };
  const movie = id => ({id:"1:movie:" + id, remote_id:String(id), type:"MOVIE", provider_id:1,
    name:"X Film " + String(id).padStart(2,"0"), active:true, video_metadata:{width:1920,height:1080}});
  function reply(url) {
    const p = decodeURIComponent(url.pathname), q = url.searchParams;
    if (url.origin === provider && p === "/player_api.php") {
      const action = q.get("action");
      if (!action) return {user_info:{auth:1,status:"Active"},server_info:{timezone:"UTC"}};
      if (action.endsWith("_categories")) return groups;
      if (lists[action]) return lists[action].filter(row => !q.get("category_id") || row.category_id === q.get("category_id"));
      if (action === "get_vod_info") return {info:{plot:"Fixture feature", duration_secs:1800}};
      if (action === "get_series_info") return {info:{plot:"Fixture series"}, episodes:Object.fromEntries(list(3, season =>
        [season, list(6, n => ({id:season*100+n, episode_num:n, season, title:"Chapter " + n, container_extension:"mp4"}))]))};
      if (["get_short_epg","get_simple_data_table"].includes(action)) return {epg_listings:list(6, n => ({
        id:n, title:"Bulletin " + q.get("stream_id") + " at " + n, start_timestamp:epoch/1000+(n-2)*1800-900,
        stop_timestamp:epoch/1000+(n-1)*1800-900}))};
      throw Error("Unknown fixture action: " + action);
    }
    if (url.origin !== account) return null;
    if (p === "/account/v1/bootstrap") return {sync_version:1,account:{subject:"fixture-viewer",name:"Household"},providers:[
      {id:"provider-1",kind:"xtream",display_name:"TV",revision:2,configuration:{endpoint:provider,username:"synthetic",password:"fixture"}}]};
    if (p === "/v1/me/profiles") return {profiles:[{id:"default",name:"Main",is_default:true}]};
    if (p === "/v1/me/search/suggestions") return {recent_searches:[{query:"x"}],suggestions:[]};
    if (p === "/v1/me/sync") return {results:[]};
    if (p === "/v1/me/favorites") return {items:[]};
    if (p === "/v1/media") {
      if (q.get("type") !== "MOVIE") return {items:[]};
      const start = Number(q.get("cursor")) || 0;
      const count = q.has("q") ? 12 : 120;
      const end = Math.min(count,start+(Number(q.get("limit")) || 60));
      return {items:list(end-start,i => movie(start+i)), next_cursor:end < count ? String(end) : ""};
    }
    if (/^\/v1\/media\/1:movie:\d+\/versions$/.test(p)) {
      const id = Number(p.split(":").at(-1).split("/")[0]);
      return {items:[{...movie(id + 1000), name:"X Film " + id + " 4K", video_metadata:{width:3840,height:2160}}]};
    }
    if (p.startsWith("/v1/live/")) {
      const data = directory.directoryReply(url.pathname + url.search, {});
      // Preserve the shared grouped-directory responses and add fixture channel numbers.
      for (const group of data.items || [data]) for (const stream of group.streams || []) stream.channel_number = stream.remote_id;
      return data;
    }
    if (p === "/v1/me/home") {
      const data = home.directoryReply(p, {});
      data.sections.push({...data.sections[1], id:"watch_again", title:"Festival films",
        items:data.sections[1].items.map((row, i) => ({...row, id:"festival-" + i, media:movie(i+26), media_id:movie(i+26).id}))});
      return data;
    }
    if (p === "/v1/genres") return {items:[{id:"drama",name:"Drama",count:120}]};
    const data = home.directoryReply(url.pathname + url.search, {});
    if (data !== undefined) return data;
    if (p.endsWith("/match")) return {fixture_id:"match-1", timeline:[], statistics:[], lineups:[]};
    if (p.startsWith("/v1/")) return {items:[]};
    return null;
  }
  return async route => {
    const url = new URL(route.request().url());
    // One idle long poll. A 404 makes the widget back off instead of spinning.
    if (url.pathname.endsWith("/commands")) return route.fulfill({status:404});
    const body = reply(url);
    if (body === null) return route.abort("blockedbyclient");
    await route.fulfill({json:body});
  };
}

// Observe the actual engine boundary. A new open of the same id is still a tune.
// Deliver the first video clock tick on the next real animation frame.
function installDecoder(heights) {
  let listener, frame, timer, position = 0, qualityFrame;
  const model = window.navDecoder = {events:[], id:null};
  const record = type => model.events.push({type, id:model.id, at:performance.now()});
  window.webapis = {network:{}, avplay:{
    open(url) {
      model.id = new URL(url).pathname.split("/").pop().split(".")[0];
      position = 0;
      record("open");
    },
    setListener(value) { listener = value; },
    setDisplayRect() {}, setDisplayMethod() {}, setSilentSubtitle() {},
    prepareAsync(ready) { queueMicrotask(ready); },
    play() {
      const start = performance.now()-position;
      frame = requestAnimationFrame(() => {
        record("frame");
        const first = model.events.at(-1);
        function tick() {
          position = Math.max(1,performance.now()-start);
          listener.oncurrentplaytime(position);
        }
        tick();
        timer = setInterval(tick,100);
        // Only observe rendering while this open is alive. This also observes
        // quality first exposed by a later preview → fullscreen key.
        function quality() {
          const node = document.querySelector(".tvp-source-quality") || document.querySelector(".tvp-quality");
          const box = node?.getBoundingClientRect();
          const onScreen = box?.width > 0 && box.height > 0 && node.contains(document.elementFromPoint(box.x+box.width/2,box.y+box.height/2));
          const label = node?.textContent || "";
          if (onScreen && /^(?:SD|HD|Full HD|4K)$|[1-9]\d*×[1-9]\d*/.test(label) && node.checkVisibility({visibilityProperty:true,opacityProperty:true})) {
            const id = model.id;
            const onTuneBanner = !!document.querySelector(".tvp-live-channel") &&
              !document.querySelector(".tvp-panel").hidden && document.querySelector(".tvp-buttons").hidden;
            setTimeout(() => {
              if (model.id === id) model.events.push({type:"quality",id,at:performance.now(),
                frameMs:Math.round((performance.now()-first.at)*10)/10, onTuneBanner, label});
            },0);
          } else qualityFrame = requestAnimationFrame(quality);
        }
        qualityFrame = requestAnimationFrame(quality);
      });
    },
    pause() { this.stop(); },
    stop() { cancelAnimationFrame(frame); cancelAnimationFrame(qualityFrame); clearInterval(timer); },
    close() { record("close"); model.id = null; },
    seekTo(ms, done) { position = ms; queueMicrotask(done); },
    getCurrentTime:() => position, getDuration:() => 1800000, getTotalTrackInfo:() => [],
    getCurrentStreamInfo() {
      const h = heights[model.id] || (Number(model.id) > 1000 ? 2160 : 1080);
      return [{type:"VIDEO",extra_info:JSON.stringify({Width:h*16/9, Height:h, fourCC:"H264"})}];
    }
  }};
}

module.exports = {fixture, installDecoder, epoch, names, heights};
