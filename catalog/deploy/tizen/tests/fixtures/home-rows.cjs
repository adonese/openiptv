// Installed in the signed-in browser fixture. Dates follow the viewer's local calendar.
module.exports = function homeRowsFixture(f = window.fixture, now = Date.now()) {
  const day = 86400000;
  const date = offset => {
    const d = new Date(now);
    d.setDate(d.getDate() + offset);
    return [d.getFullYear(), String(d.getMonth()+1).padStart(2,"0"), String(d.getDate()).padStart(2,"0")].join("-");
  };
  const live = (id, title) => ({id:"1:live:"+id, remote_id:id, type:"LIVE", provider_id:1, name:title, active:true});
  const links = id => ({channel_id:"1:live:"+id, channel_remote_id:id, name:"Sports "+id});
  const ep = (n, offset, series="s") => ({id:"1:episode:"+series+n, series_id:"1:series:"+series,
    series_remote_id:series, provider_id:1, season_number:3, episode_number:n, name:"Episode "+n,
    external_title:"The voyage "+n, air_date:date(offset), image_url:typeof document === "undefined" ? "" : "https://art.invalid/still-"+n+".jpg",
    stream_url:"https://synthetic.invalid/episode-"+series+n+".mp4", duration_ms:1200000,
    video_metadata:{subtitle_tracks:[{language:"ar"}]}, segments:[{type:"INTRO",start_ms:10000,end_ms:32000}]});
  f.homeReads = [];
  f.homeSeries = Array.from({length:14}, (_,i) => ({kind:"series", id:i ? "fav"+i : "s", title:i ? "Series "+i : "Harbor"}));
  const saved = f.homeSeries.concat([{kind:"live", id:"9", title:"Nine"}]);
  f.profileStore.refreshFavorites = async () => saved;
  f.profileStore.favorites = () => saved;
  f.profileStore.recentChannels = () => [{kind:"live", id:"9", title:"Nine"}, {kind:"live", id:"8", title:"Eight"}];
  f.profileStore.lastLiveWatch = () => now - (f.liveAge ?? 1) * day;
  f.directoryReply = (path,opt) => {
    const url = new URL(path,"https://fixture.invalid"), q=url.searchParams, route=decodeURIComponent(url.pathname);
    f.homeReads.push({route, query:Object.fromEntries(q), scope:opt.scope, providerId:opt.providerId,
      firstCard:typeof document !== "undefined" && !!document.querySelector(".lib-track .lib-card")});
    if (route === "/v1/me/home") {
      const m = i => ({id:"1:movie:"+i, remote_id:String(i), provider_id:1, type:"MOVIE", name:"Film "+i, active:true});
      const section = id => ({id, title:id === "for_you" ? "For you" : "Hidden gems", items:Array.from({length:25}, (_,i) =>
        ({id:id+i, provider_id:1, media_id:m(i).id, kind:"MOVIE", media:m(i), delivery_id:"delivery-"+id+i,
          allowed_actions:["NOT_INTERESTED","MORE_LIKE_THIS"]}))});
      return {sections:[section("for_you"),section("hidden_gems")]};
    }
    if (route === "/v1/genres") return {items:Array.from({length:23}, (_,i) => ({id:"genre"+i, name:"Genre "+i, count:400+i}))};
    if (route.endsWith("/episodes")) {
      const id = route.split("/")[3].slice("1:series:".length);
      if (id !== "s") return {items:[]};
      const items = Array.from({length:25},(_,i)=>ep(i+1, -Math.floor(i/3)));
      return {items:[...items, ep(30,1),ep(31,-14),ep(32,-13),{...ep(33,0),locked:true}]};
    }
    if (route === "/v1/me/progress" && q.get("known_revision") === "fixture-v1") return {snapshot_revision:"fixture-v1",unchanged:true};
    if (route === "/v1/me/progress" && !q.has("cursor")) return {snapshot_revision:"fixture-v1",next_cursor:"second",items:[{media_id:"1:movie:10",played_at:new Date(now-16*day).toISOString()}]};
    if (route === "/v1/me/progress") return {snapshot_revision:"fixture-v1",items:[{media_type:"EPISODE",media_id:"1:episode:s1",parent_series_id:"1:series:s",completed:true,played_at:new Date(now).toISOString()}]};
    if (route === "/v1/live/channels") return {items:["9","8"].map(id => ({id:"lc_"+id,name:"Channel "+id,region:"UK",genre:f.channelGenres?.[id] || "",streams:[live(id,"Station "+id)]}))};
    if (route === "/v1/media/now-next") return {items:["9","8"].map(id => ({media_id:"1:live:"+id,
      now:{title:(f.programTitle || "On air")+" "+id,start_at:new Date(now-day/24).toISOString(),end_at:new Date(now+day/24).toISOString()}}))};
    if (route === "/v1/sports/events") return {items:[{id:"event1", fixture_id:"match-1", title:"Lions v Tigers",start_at:new Date(now-10000).toISOString(),status:"LIVE",channels:[links("7"),links("9")]},
      {id:"blocked",title:"Locked match",start_at:new Date(now).toISOString(),status:"LIVE",channels:[links("7")]},
      {id:"late",title:"Tomorrow",start_at:new Date(now+day).toISOString(),status:"UPCOMING",channels:[links("9")]}]};
    if (route === "/v1/football/fixtures") return {items:[{id:"match-1",home_team:"Lions",away_team:"Tigers",kickoff_at:new Date(now-10000).toISOString(),status:"LIVE",channels:[links("9")]}]};
    if (route.startsWith("/v1/media/1:live:")) {
      const id = route.split(":").at(-1);
      return {...live(id,"Station "+id), locked:id === "7"};
    }
  };
};
