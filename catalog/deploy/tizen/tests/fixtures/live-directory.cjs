// Installed inside profilePage's browser. Responses use the catalog wire shapes.
function installDirectory(f = window.fixture) {
  const regions = [{id:"UK", name:"United Kingdom", flag:"🇬🇧", channels:62, uhd_channels:1, genres:{news:61, music:1}},
    {id:"ASIA", name:"Asia", channels:1, genres:{music:1}}];
  const genres = [{id:"news", name:"News"}, {id:"music", name:"Music"}];
  const media = (kind, id, name) => ({id:"1:" + kind + ":" + id, remote_id:id, provider_id:1, type:kind.toUpperCase(), name, active:true});
  function group(id, name, region, genre, ids) {
    return {id, name, region, genre, stream_count:ids.length, streams:ids.map((id, i) => ({
      ...media("live", id, name + " feed " + (i + 1)), catchup_days:3,
      presentation:{display_title:name, country:region, tags:[i ? "HD" : "FHD"]}, video_metadata:{width:i ? 1280 : 1920, height:i ? 720 : 1080}
    }))};
  }
  const news = group("lc_news","Beacon News","UK","news",["1","11","12","13","14","15","16"]);
  const music = group("lc_music","Music Box","UK","music",["2"]);
  const asia = group("lc_asia","Eastern Music","ASIA","music",["3"]);
  const last = group("lc_last","Later News","UK","news",["4"]);
  // Keep the seventh source outside ordinary preview pages to exercise exact-copy lookup.
  news.streams[6].video_metadata = {width:3840, height:2160};
  const trim = channel => ({...channel,streams:channel.streams.slice(0,6)});
  f.dirReads = [];
  f.profileStore.lastCountry = () => f.storedCountry;
  f.profileStore.setCountry = id => { f.storedCountry = id; };
  f.directoryReply = function(path, options) {
    const url = new URL(path, "https://catalog.example"), p = url.searchParams;
    if (!(url.pathname.startsWith("/v1/live/") || url.pathname === "/v1/media/now-next" || (url.pathname === "/v1/media" && !p.has("q")))) return;
    f.dirReads.push({route:url.pathname, query:Object.fromEntries(p), scope:options.scope, providerId:options.providerId});
    function fail(status) { throw Object.assign(new Error("Synthetic response " + status), {status}); }
    if (url.pathname === "/v1/live/directory") return f.indexError ? fail(f.indexError) : f.directoryIndex || {all_regions:true, regions, genres};
    if (url.pathname === "/v1/live/channels/lc_news") return f.copiesError ? fail(f.copiesError) : news;
    if (url.pathname === "/v1/media/now-next") {
      const at = Date.now(), stamp = n => new Date(at + n * 60000).toISOString();
      return {items:[{media_id:"1:live:1", now:{title:"Morning bulletin",start_at:stamp(-20),end_at:stamp(10)},
        next:{title:"The forecast",start_at:stamp(10),end_at:stamp(30)}}]};
    }
    if (p.has("cursor") && f.conflict) { f.conflict = false; return fail(409); }
    if (url.pathname === "/v1/media") {
      const kind = p.get("type").toLowerCase();
      return {items:[media(kind, p.has("cursor") ? "401" : "400", "Paged " + kind)], next_cursor:p.has("cursor") ? "" : "media-next"};
    }
    if (url.pathname !== "/v1/live/channels") throw new Error("Unexpected directory request");
    if (f.groupsError) return fail(f.groupsError);
    if (p.has("media_ids")) {
      const ids = p.get("media_ids").split(",");
      return {items:[music, news, asia].filter(ch => ch.streams.some(s => ids.includes(s.id))).map(ch => {
        const matched = ch.streams.find(s => ids.includes(s.id));
        return trim({...ch, streams:[matched, ...ch.streams.filter(s => s !== matched)]});
      })};
    }
    if (p.get("quality") === "uhd") return {items:[{...news, streams:[...news.streams.slice(0,5), news.streams[6]]}], total:1};
    if (p.get("genre") === f.delayGenre) return new Promise(resolve => {
      f.finishGenre = () => resolve({items:[trim(news)]});
    });
    if (p.get("order") === "discovery" && !p.has("region") && f.discoveryPage) return f.discoveryPage(p);
    if (p.get("region") === "ASIA") return {items:[asia], total:1};
    if (p.has("cursor")) return {items:[last], total:62};
    if (f.fullPage && p.get("limit") === "60") return {items:Array.from({length:60}, (_, i) =>
      group("lc_fixture_" + i, "News " + i, "UK", "news", [String(100+i)])), next_cursor:"group-next", total:62};
    if (p.get("genre") === "music") return {items:[music], total:1};
    return {items:(p.get("genre") ? [news] : [news,music]).map(trim), next_cursor:p.get("limit") === "16" ? "" : "group-next", total:62};
  };
}

function installDiscovery() {
  const f = window.fixture;
  f.directoryIndex = {
    regions:[{id:"UK", name:"United Kingdom", channels:1, genres:{sports:1}},
      {id:"CA", name:"Canada", channels:5, genres:{documentary:2, radio:1, loops:2}}],
    genres:[{id:"sports", name:"Sports"}, {id:"documentary", name:"Documentaries"}, {id:"arts", name:"Arts"},
      {id:"radio", name:"Radio"}, {id:"loops", name:"24/7"}]
  };
  const copy = (id, video, extra) => ({id:"1:live:" + id, remote_id:String(id), provider_id:1, type:"LIVE", name:"Provider feed UHD",
    video_metadata:video, listed_picture_quality:"8K", ...extra});
  const group = (id, name, genre, kind, streams) => ({id, name, genre, kind, region:genre === "sports" ? "UK" : "CA",
    stream_count:streams.length, streams});
  const hd = {width:1280, height:720}, uhd = {width:3840, height:2160, audio_tracks:[{language:"fra"}, {language:"eng"}]};
  const docs = group("lc_docs", "Field Notes", "documentary", "linear", [copy(50, uhd), copy(51, hd), copy(52, uhd),
    copy(53, uhd, {health:{status:"error"}}), copy(54, uhd, {health:{off_air_at:new Date().toISOString()}})]);
  f.profileStore.hideChannel({kind:"live", id:"50", title:"Hidden copy"}, true);
  f.discoveryPage = p => {
    switch (p.get("genre")) {
      case "sports": return {items:[group("lc_sport", "Arena", "sports", "linear", [copy(41, hd)])]};
      case "documentary": return p.has("cursor") ?
        {items:[group("lc_science", "Science Lab", "documentary", "linear", [copy(55, hd)])], total:2} :
        {items:[docs], next_cursor:"docs-next", total:2};
      case "radio": return {items:[group("lc_fm", "Harbor FM", "radio", "radio", [copy(61, {audio_tracks:[{language:"fra"}]})])]};
      case "loops": return {items:[group("lc_loop", "Late Night Cinema", "loops", "loop", [copy(71)]),
        group("lc_scenery", "Mountain Views", "loops", "ambient", [copy(72, hd)])]};
      default: throw new Error("Unexpected discovery genre");
    }
  };
}
module.exports = {installDirectory, installDiscovery};
