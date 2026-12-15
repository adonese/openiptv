const {test} = require("node:test");
require("./fixtures/services.js");
const assert = require("node:assert/strict");
const {bind} = require("../app/profile-feed.js");
const provider = require("../app/provider.js");

const providerId = "11111111-1111-4111-8111-111111111111";
const cfg = {type: "xtream", baseUrl: "https://fixture.example/television", username: "demo user", password: "local+only"};
const managed = {id: providerId, kind: "xtream", revision: 4, config: {
  endpoint: cfg.baseUrl + "/player_api.php", username: cfg.username, password: cfg.password
}};
const legacy = {id: providerId, kind: "catalog_server", revision: 1, config: {endpoint: "https://catalog.example.invalid/v1/"}};
const scope = "test-account/test-viewer";
const playedAt = "2025-01-03T10:20:30Z";
function fixture(data, owned = [managed]) {
  const calls = [], state = {scope, profileId: "test-viewer", signedIn: true, providers: owned};
  return {state, calls, status: () => state,
    async catalog(path, options) { calls.push({path, options}); return typeof data === "function" ? data(path, options) : data; }};
}
function media(kind, id) {
  return {provider_id: 1, remote_id: id, id: "1:" + kind + ":" + id, type: kind.toUpperCase(),
    active: true, name: "Provider " + id, logo_url: "https://art.example/" + id + ".jpg", plot: "A profile pick"};
}
function pick(kind, id) {
  const row = media(kind, id);
  return {id: "feed-" + id, provider_id: 1, kind: kind.toUpperCase(), media_id: row.id, media: row};
}
function episode(id, parentId = "53", number = 2) {
  const parent = media("series", parentId), catalogId = "1:episode:" + id;
  return {id: "feed-" + id, provider_id: 1, kind: "EPISODE", media_id: catalogId, parent_series: parent,
    episode: {provider_id: 1, id: catalogId, series_id: parent.id, series_remote_id: parentId, season_number: 1,
      episode_number: number, name: "The Crossing", container_extension: "mkv", duration_ms: 3600000}};
}
function home(items) {
  return {snapshot_id: "snapshot-7", algorithm_version: "v3", sections: [{id: "PERSONALIZED", title: "For you", items}]};
}

test("regular Xtream rows map to same backend ID namespace only for this owned provider and viewer", async () => {
  const session = fixture(home([])), binding = await bind(session, cfg);
  assert.equal(binding.providerId, providerId);
  assert.equal(binding.scope, scope);
  assert.equal(session.calls.length, 0);
  for (const kind of ["live", "movie", "series", "episode"]) {
    const raw = {kind, id: "42", title: "Shared name", ...(kind === "episode" && {seriesId: "71"})};
    const mapped = binding.identify(raw);
    assert.deepEqual(mapped, {...raw, accountProviderId: providerId, accountScope: scope, catalogId: "1:" + kind + ":42"});
    assert.equal(raw.catalogId, undefined);
    assert.equal(binding.identify({...raw, accountScope: "other-viewer"}), null);
    assert.equal(binding.identify({...raw, accountProviderId: "other-provider"}), null);
    assert.equal(binding.identify({...raw, catalogId: "99:" + kind + ":42"}), null);
    assert.equal(binding.identify({...raw, recommendation: {delivery_id: "copied"}}).recommendation, undefined);
  }
  assert.equal(binding.identify({kind: "live", id: "../bad"}), null);
  assert.equal(binding.identify({kind: "movie", id: " 42 "}), null);
  assert.equal(binding.identify({kind: "other", id: "42"}), null);
  for (const different of [{password: "different"}, {username: "same title"}, {baseUrl: cfg.baseUrl + "2"},
      {baseUrl: cfg.baseUrl.replace("https:", "http:")}, {type: "playlist"}, {type: "unknown"}]) {
    assert.equal(await bind(session, {...cfg, ...different}), null);
  }
  session.state.providers = [managed, {...managed, id: "second-owned"}];
  assert.equal(await bind(session, cfg), null);
  assert.ok(await bind(session, cfg, "second-owned"));
  assert.equal(await bind(session, cfg, "not-owned"), null);
  session.state.providers = [{...managed, revision: managed.revision + 1}];
  assert.equal(binding.identify({kind: "movie", id: "42"}), null);
  await assert.rejects(binding.home(), /profile changed/);
  session.state.signedIn = false;
  assert.equal(await bind(session, cfg), null);
  assert.equal(session.calls.length, 0);
});

test("the migrated default verifies catalog stream credentials, provider, base path and remote ID", async () => {
  const sample = media("movie", "91"), goodUrl = cfg.baseUrl + "/movie/demo%20user/local%2Bonly/91.mp4";
  const session = fixture(path => ({items: path.endsWith("MOVIE") ? [{...sample, stream_url: goodUrl}] : []}), [legacy]);
  const binding = await bind(session, cfg);
  assert.ok(binding);
  assert.deepEqual(session.calls.map(row => row.path), ["/v1/media?include_locked=false&limit=8&type=LIVE", "/v1/media?include_locked=false&limit=8&type=MOVIE"]);
  assert.deepEqual(session.calls.map(row => row.options), [{scope, providerId}, {scope, providerId}]);
  for (const url of [goodUrl.replace("/television/", "/"), goodUrl.replace("fixture.example", "elsewhere.example"),
      goodUrl.replace("demo%20user", "other"), goodUrl.replace("local%2Bonly", "incorrect"),
      goodUrl.replace("91.mp4", "991.mp4"), goodUrl.replace("91.mp4", "91")]) {
    const wrong = fixture(() => ({items: [{...sample, stream_url: url}]}), [legacy]);
    assert.equal(await bind(wrong, cfg), null);
  }
  const mismatch = fixture({items: [{...sample, id: "1:movie:92", stream_url: goodUrl}]}, [legacy]);
  assert.equal(await bind(mismatch, cfg), null);
  const rogue = fixture({items: [sample]}, [{...legacy, config: {endpoint: "https://wrong.example/v1"}}]);
  assert.equal(await bind(rogue, cfg), null);
  rogue.state.providers = [{...legacy, config: {endpoint: "https://catalog.example.invalid/get.php"}}];
  assert.equal(await bind(rogue, cfg), null);
  assert.equal(rogue.calls.length, 0);
});

test("scoped Home normalizes exact targets, playback URLs, recency and actual recommendation identities", async () => {
  const movie = pick("movie", "18"), live = pick("live", "19"), series = pick("series", "53"), next = episode("29");
  Object.assign(movie, {delivery_id: "delivery-3", source_section_id: "new_for_you", canonical_work_id: "work-1",
    offer_id: "offer-2", row_index: 0, rank: 4, continuation_type: "CONTINUE",
    progress: {media_id: movie.media_id, media_type: "MOVIE", position_ms: 72000, duration_ms: 92000, played_at: playedAt}});
  movie.media.stream_url = "https://media.example/catalogue/18.mp4?signature=public-fixture";
  live.media.catchup_days = 7;
  next.continuation_type = "NEXT";
  next.source_origin = {media_id: "1:episode:28", parent_series_id: "1:series:53", provider_id: 1, media_type: "EPISODE",
    event_id: "completed-28", played_at: playedAt, available: true};
  next.progress = {media_id: "1:episode:28", media_type: "EPISODE", position_ms: 3000, played_at: playedAt};
  const data = home([movie, series, next, live, {...movie}]);
  data.sections.push({id: "CONTINUATION", title: "Continue Watching", items: [movie, next]});
  const session = fixture(data), binding = await bind(session, cfg);
  const [sections, same] = await Promise.all([binding.home(), binding.home()]);
  assert.deepEqual(sections, same);
  assert.equal((await binding.home()), sections);
  assert.deepEqual(session.calls, [{path: "/v1/me/home?include_locked=false&limit=30", options: {providerId, scope, conditionalHome: true, etag: ""}}]);
  assert.deepEqual(sections.map(s => [s.title, s.continuation]), [["For you", false], ["Continue Watching", true]]);
  const [film, show, episodeItem, channel] = sections[0].items;
  assert.equal(sections[0].items.length, 4);
  assert.deepEqual(film.accountProgress, {position: 72, duration: 92, completed: false, playedAt: Date.parse(playedAt)});
  assert.deepEqual(film.recommendation, {item_id: "feed-18", media_id: "1:movie:18", delivery_id: "delivery-3",
    snapshot_id: "snapshot-7", model_version: "v3", section_id: "new_for_you", canonical_work_id: "work-1", offer_id: "offer-2", row_index: 0, rank: 4});
  assert.equal(binding.identify(film).recommendation.delivery_id, "delivery-3");
  assert.deepEqual(binding.identify({kind: "movie", id: film.id}).accountProgress, film.accountProgress);
  assert.equal(binding.identify({kind: "movie", id: film.id}).recommendation, undefined);
  assert.equal(binding.continueEpisode({kind: "series", id: "53"}).id, "29");
  for (const item of sections[0].items) {
    assert.equal(item.accountScope, scope);
    assert.equal(item.accountProviderId, providerId);
  }
  assert.equal(show.catalogId, "1:series:53");
  assert.equal(episodeItem.accountProgress, undefined);
  assert.deepEqual(episodeItem.accountSourceOrigin, {catalogId: "1:episode:28", seriesCatalogId: "1:series:53",
    eventId: "completed-28", playedAt: Date.parse(playedAt), available: true});
  assert.equal(episodeItem.seriesId, "53");
  assert.equal(episodeItem.catalogId, "1:episode:29");
  assert.equal(episodeItem.number, 2);
  assert.equal(episodeItem.recommendation, undefined);
  assert.equal(channel.catchupDays, 7);
  const direct = provider.create(cfg, () => { throw new Error("Playback must not require catalog requests"); });
  assert.equal(direct.streamUrl(film), movie.media.stream_url);
  assert.equal(direct.streamUrl(episodeItem), cfg.baseUrl + "/series/demo%20user/local%2Bonly/29.mkv");
});

test("mismatched feed/target keys, locked sources and crossed episode parents cannot become recommendations", async () => {
  const good = episode("77"), parent = good.parent_series;
  good.exact_work = {root: {provider_id: 1, id: parent.id, remote_id: parent.remote_id, media_type: "SERIES", locked: false}};
  good.progress = {media_id: good.media_id, media_type: "EPISODE", parent_series_id: parent.id, season_number: 1,
    episode_number: 99, position_ms: 20000, played_at: playedAt};
  const wrongMedia = pick("live", "3");
  const rows = [{...good, media_id: "1:episode:99"}, {...good, provider_id: 10}, {...good, kind: "MOVIE"},
    {...good, parent_series: {...parent, locked: true}}, {...good, parent_series: null},
    {...good, episode: {...good.episode, series_remote_id: "77"}},
    {...good, exact_work: {root: {...good.exact_work.root, id: "1:series:other"}}},
    {...wrongMedia, media: {...wrongMedia.media, active: false}}, {...wrongMedia, media: {...wrongMedia.media, hidden: true}},
    {...wrongMedia, media: {...wrongMedia.media, id: "99:live:3"}}, good];
  const session = fixture(home(rows)), binding = await bind(session, cfg);
  const [section] = await binding.home();
  assert.equal(section.items.length, 1);
  assert.equal(section.items[0].id, "77");
  assert.equal(section.items[0].accountProgress, undefined);
});

test("late profile responses, legacy profile_id data, and failures cannot seed the next viewer's Home", async () => {
  let release, data = new Promise(resolve => { release = resolve; });
  const session = fixture(() => data);
  const first = await bind(session, cfg), pending = first.home();
  session.state.scope = "new-viewer";
  release(home([pick("movie", "old")]));
  await assert.rejects(pending, /profile changed/);
  const second = await bind(session, cfg);
  data = {profile_id: "default", ...home([pick("movie", "generic")])};
  await assert.rejects(second.home(), /invalid Home/);
  data = home([pick("movie", "new")]);
  const sections = await second.home();
  assert.deepEqual(sections[0].items.map(row => [row.id, row.accountScope]), [["new", "new-viewer"]]);
  assert.equal(first.identify(sections[0].items[0]), null);
});

test("catalog search returns this viewer's provider titles of one kind without other providers or locked rows", async () => {
  const session = fixture(path => {
    const query = new URL(path, "https://catalog.example").searchParams;
    assert.equal(query.get("q"), "harbor café");
    assert.equal(query.get("include_locked"), "false");
    assert.equal(query.get("limit"), "100");
    const kind = query.get("type").toLowerCase();
    return {items: [media(kind, "7"), {...media(kind, "8"), provider_id: 2}, {...media(kind, "9"), locked: true},
      media(kind === "movie" ? "series" : "movie", "10")], next_cursor: "more"};
  });
  const binding = await bind(session, cfg);
  const result = await binding.search("movie", "harbor café", 250);
  assert.deepEqual(result.items.map(item => [item.kind, item.id, item.catalogId, item.accountProviderId, item.accountScope]),
    [["movie", "7", "1:movie:7", providerId, scope]]);
  assert.equal(result.more, true);
  assert.equal(session.calls[0].options.providerId, providerId);
  assert.equal(session.calls[0].options.scope, scope);
  session.state.scope = "another-viewer";
  await assert.rejects(binding.search("live", "news"));
});

test("now and next for many channels come from one guide request, keyed by this provider's channel ids", async () => {
  const start = Date.parse("2026-11-28T10:00:00Z"), end = start + 3600000;
  const session = fixture(path => {
    const url = new URL(path, "https://catalog.example");
    assert.equal(url.pathname, "/v1/media/now-next");
    assert.deepEqual(url.searchParams.get("ids").split(","), ["1:live:7", "1:live:8"]);
    return {items: [
      {media_id: "1:live:7", now: {title: "Morning news", start_at: new Date(start).toISOString(), end_at: new Date(end).toISOString()},
        next: {title: "Weather", start_at: new Date(end).toISOString(), end_at: new Date(end + 900000).toISOString()}},
      {media_id: "1:live:8", now: {title: "", start_at: new Date(start).toISOString(), end_at: new Date(end).toISOString()}},
      {media_id: "2:live:9", now: {title: "Another provider", start_at: new Date(start).toISOString(), end_at: new Date(end).toISOString()}}
    ]};
  });
  const binding = await bind(session, cfg);
  const found = await binding.nowNext([{kind: "live", id: "7"}, {kind: "live", id: "8"}, {kind: "movie", id: "7"}, {kind: "live", id: "7"}]);
  assert.deepEqual(found.get("1:live:7"), {now: {title: "Morning news", start, end}, next: {title: "Weather", start: end, end: end + 900000}});
  assert.deepEqual(found.get("1:live:8"), {now: null, next: null});
  assert.equal(found.has("2:live:9"), false);
  assert.equal(session.calls.length, 1);
});

test("Home items keep the catalog's reason and backdrop so the stage needs no extra provider read", async () => {
  const row = media("movie", "17");
  row.backdrop_url = "https://art.example/17-backdrop.jpg";
  const entry = {...pick("movie", "17"), media: row, reason: "Because you watched Harbor", delivery_id: "d1", id: "feed-17"};
  const session = fixture({sections: [{id: "PERSONALIZED", title: "For you", items: [entry]}]});
  const binding = await bind(session, cfg);
  const [section] = await binding.home();
  assert.equal(section.items[0].reason, "Because you watched Harbor");
  assert.equal(section.items[0].backdrop, "https://art.example/17-backdrop.jpg");
});

test("catalog episodes map by provider episode id with TMDB names, stills, air dates, filler and skip segments", async () => {
  const session = fixture(path => {
    assert.equal(path, "/v1/media/" + encodeURIComponent("1:series:53") + "/episodes");
    return {items: [
      {provider_id: 1, id: "1:episode:901", series_id: "1:series:53", series_remote_id: "53", season_number: 1, episode_number: 1,
        name: "S01E01", external_title: "The Arrival", plot: "It begins.", image_url: "https://image.tmdb.org/t/p/w300/still.jpg",
        air_date: "2026-11-25", filler: {kind: "FILLER", skippable: true, number: 1},
        segments: [{type: "INTRO", start_ms: 1000, end_ms: 61000}, {type: "OUTRO", start_ms: 5, end_ms: 1}],
        stream_tracks: {source: "FFPROBE", observed_at: "2026-11-29T10:00:00Z", tracks: [{index: 10, kind: "subtitle", language: "eng", title: "Forced", forced: true}]}},
      {provider_id: 2, id: "1:episode:902", series_id: "1:series:53"},
      {provider_id: 1, id: "1:episode:903", series_id: "1:series:99"}
    ]};
  });
  const binding = await bind(session, cfg);
  const found = await binding.episodes({kind: "series", id: "53"});
  assert.deepEqual([...found.keys()], ["901"]);
  assert.deepEqual(found.get("901"), {title: "The Arrival", plot: "It begins.", image: "https://image.tmdb.org/t/p/w300/still.jpg",
    airDate: "2026-11-25", filler: {kind: "filler", skippable: true}, segments: [{type: "intro", start: 1, end: 61}],
    streamTracks: [{index: 10, kind: "subtitle", language: "eng", title: "Forced", forced: true}]});
});

test("a write during conditional Home discards both late bodies and late 304s, including same-snapshot changes", async () => {
  for (const staleCode of [200, 304]) {
    let answer, release;
    const session = fixture(() => typeof answer === "function" ? answer() : answer);
    const binding = await bind(session, cfg);
    const entry = {...pick("movie","1"), delivery_id:"d1", reason_code:"BECAUSE_GENRE", reason_parameters:{genre:"crime"},
      continuation_type:"START", allowed_actions:["PLAY","NOT_INTERESTED"]};
    answer = {status:200,etag:'"one"',body:home([entry])};
    const first = await binding.home();
    assert.equal(first[0].items[0].reason,"Because you watch crime");
    assert.deepEqual(first[0].items[0].allowedActions,["NOT_INTERESTED"]);
    assert.equal(first[0].items[0].isContinuation,undefined);
    binding.invalidateHome(); answer = () => new Promise(resolve => { release = resolve; });
    const pending = binding.home(); binding.invalidateHome();
    const joined = binding.home();
    answer = {status:200,etag:"",body:home([{...pick("series","1"),reason_code:"BECAUSE_YOU_WATCHED",
      reason_parameters:{seed_title:"Harbor"}}])};
    release({status:staleCode, etag:'"old"',body:home([entry])});
    const updated = await pending;
    assert.equal(await joined,updated); assert.equal(updated[0].items[0].kind,"series");
    assert.equal(updated[0].items[0].reason,"Similar to Harbor");
    assert.deepEqual(session.calls.map(x => x.options.etag),["",'"one"','"one"']);
    assert.equal(binding.homeIsCurrent(first), false);
    binding.invalidateHome(); answer = () => { throw Error("offline"); };
    await assert.rejects(binding.home(),/offline/);
    answer = {status:200,etag:'"two"',body:home([])}; const cleared = await binding.home();
    assert.equal(session.calls.at(-1).options.etag,""); assert.deepEqual(cleared,[]);
    binding.invalidateHome(); answer = {status:304};
    assert.equal(await binding.home(),cleared);
    session.state.providers = [{...managed,revision:100}];
    assert.equal(binding.homeIsCurrent(cleared),false); await assert.rejects(binding.home(), /profile changed/);
  }
});

test("history clear waits for an earlier write and stays scoped to its original binding", async () => {
  let release;
  const session = fixture((path, opt) => opt.method === "POST" ? new Promise(resolve => {release = resolve;}) : {});
  const binding = await bind(session, cfg);
  const save = binding.rememberSearch("harbor"), clear = binding.clearSearchHistory();
  await Promise.resolve();
  assert.equal(session.calls.length,1); release({}); await Promise.all([save,clear]);
  assert.deepEqual(session.calls.map(c => [c.path,c.options.method,c.options.scope]),[
    ["/v1/me/search/history","POST",scope],["/v1/me/search/history","DELETE",scope]]);
  session.state.scope = "another"; await assert.rejects(binding.clearSearchHistory(), /changed/);
});

test("grouped channels preserve real ranked media IDs, presentation and dates under the selected account", async () => {
  const one = {...media("live","10"), channel_number:12, catchup_days:5, presentation:{display_title:"Beacon", tags:["HD"], country:"UK"},
    video_metadata:{height:1080,width:1920}};
  const group = {id:"lc_group",name:"Beacon",region:"UK",genre:"news", stream_count:7, guide_media_id:"1:live:14",
    now:{title:"Fixture programme",start_at:"2025-07-04T12:00:00Z",end_at:"2025-07-04T13:00:00Z"},
    streams:[{...one,locked:true},{...one,active:false},{...one,provider_id:9},one,media("live","11"),media("movie","12")]};
  const session = fixture(path => path.startsWith("/v1/live/directory") ? {regions:[{id:"UK",name:"United Kingdom",flag:"🇬🇧",channels:1,genres:{news:1}}],
    genres:[{id:"news",name:"News"}]} : path.startsWith("/v1/live/channels/") ? group : {items:[{...group,streams:[]},group],next_cursor:"next+page",total:1});
  const feed = await bind(session,cfg);
  assert.deepEqual(await feed.liveDirectory(), {allRegions:false, regions:[{id:"UK",name:"United Kingdom",flag:"🇬🇧",count:1,uhdCount:0,genres:{news:1}}],genres:[{id:"news",name:"News"}]});
  const page = await feed.liveChannels({region:"UK",genre:"news",cursor:"old+page"});
  assert.equal(page.next,"next+page");
  assert.equal(page.items.length,1);
  const channel = page.items[0];
  assert.deepEqual([channel.id,channel.title,channel.country,channel.genre,channel.streamCount],["lc_group","Beacon","UK","news",7]);
  assert.equal(channel.guideItem.catalogId,"1:live:14");
  assert.equal(channel.now.end,Date.parse(group.now.end_at));
  assert.equal(channel.next,null);
  const copy = channel.streams[0];
  assert.deepEqual([copy.catalogId,copy.providerTitle,copy.displayTitle,copy.tags,copy.country,copy.channelNumber,copy.catchupDays,copy.resolution],
    [one.id,one.name,"Beacon",["HD"],"UK","12",5,"1920×1080"]);
  assert.deepEqual((await feed.channelCopies(channel.id)).map(s => [s.catalogId,s.accountProviderId,s.accountScope]), [["1:live:10",providerId,scope],["1:live:11",providerId,scope]]);
  assert.ok(session.calls.every(c => c.options.providerId === providerId && c.options.scope === scope && c.path.includes("include_locked=false")));
  assert.equal(new URL(session.calls[1].path,"https://fixture.invalid").searchParams.get("cursor"),"old+page");
  await assert.rejects(feed.channelCopies("../elsewhere"));
});

test("a directory channel names the copy its now and next came from, listed or not, so the guide can read its schedule", async () => {
  const row = (now, next) => ({id:"lc_bein",name:"beIN",region:"QA",genre:"sport",stream_count:9,
    streams:[media("live","42"),media("live","77")],now,next});
  const slot = id => ({media_id:id,title:"Match",start_at:"2025-07-04T12:00:00Z",end_at:"2025-07-04T14:00:00Z"});
  const session = fixture({items:[row(slot("1:live:77"),null),row(null,slot("1:live:900")),row(slot("9:live:77"),null),
    row(slot("1:live:../x"),null),row(null,null)]});
  const feed = await bind(session,cfg);
  const [listed, unlisted, foreign, invalid, none] = (await feed.liveChannels({mediaIds:["1:live:42"]})).items;
  assert.equal(listed.guide, listed.streams[1]);
  assert.deepEqual([unlisted.guide.kind,unlisted.guide.id,unlisted.guide.catalogId,unlisted.guide.accountScope],["live","900","1:live:900",scope]);
  assert.deepEqual([foreign.guide,invalid.guide,none.guide],[null,null,null]);
  assert.equal(listed.now.title,"Match");
});

test("directory and All discard a response received after switching viewers", async () => {
  for (const request of [f => f.liveDirectory(), f => f.liveChannels({region:"UK"}), f => f.channelCopies("lc_group"), f => f.mediaPage("movie",{sort:"name_asc"}), f => f.genres("movie")]) {
    let finish;
    const session = fixture(() => new Promise(resolve => { finish = resolve; })), feed = await bind(session,cfg);
    const pending = request(feed);
    session.state.scope = "another/viewer";
    finish({items:[],regions:[],genres:[]});
    await assert.rejects(pending,/profile changed/);
  }
});

// A copy as /v1/media/{id}/versions lists it (content_versions.go: Media with
// video_metadata from players, technical_info from the provider, presentation tags).
function copy(id, extra) {
  return Object.assign(media("movie", id), {name: "4K-EN - The Crossing (2025)", category_remote_id: "8",
    presentation: {display_title: "The Crossing", tags: ["4K", "HEVC"]}}, extra);
}

test("versions lists the other copies of a title with what players measured, kept apart from what the provider claims", async () => {
  const session = fixture(path => path === "/v1/media/1%3Amovie%3A42/versions?include_locked=false" ? {items: [
    copy("43", {video_metadata: {width: 3840, height: 1600, observed_at: "2026-11-01T00:00:00Z", source: "MEDIA3_SELECTED_TRACK",
      audio_tracks: [{language: "eng", default: true}, {language: "per", default: false}, {language: "und", default: false}],
      subtitle_tracks: [{language: "ara", default: false, forced: false}, {language: "en", default: false, forced: true}]},
      added_at: "2026-11-27T08:00:00Z"}),
    copy("44", {technical_info: {width: 1920, height: 1080, source: "XTREAM_VOD_INFO", scope: "MEDIA", stale: false}}),
    copy("45", {technical_info: {width: 3840, height: 2160, source: "XTREAM_VOD_INFO", scope: "MEDIA", stale: true}}),
    copy("42"),                                                    // the opened title itself: skipped
    copy("46", {locked: true}), copy("47", {provider_id: 9}), media("series", "48"), copy("43")
  ]} : {});
  const binding = await bind(session, cfg);
  const opened = {kind: "movie", id: "42", title: "The Crossing"};
  const rows = await binding.versions(opened);
  assert.equal(session.calls[0].path, "/v1/media/1%3Amovie%3A42/versions?include_locked=false");
  assert.equal(session.calls[0].options.providerId, providerId);
  assert.deepEqual(rows.map(row => row.id), ["43", "44", "45"]);
  assert.deepEqual(rows[0].measured, {width: 3840, height: 1600});
  assert.equal(rows[0].claimed, undefined);
  assert.deepEqual(rows[0].audioLanguages, ["en", "fa"]);           // "und" is unknown, codes as Media3 writes them
  assert.deepEqual(rows[0].subtitleLanguages, ["ar"]);              // forced tracks are not "subtitles"
  assert.equal(rows[0].addedAt, Date.parse("2026-11-27T08:00:00Z"));
  assert.deepEqual(rows[0].tags, ["4K", "HEVC"]);
  assert.deepEqual(rows[1].claimed, {width: 1920, height: 1080});
  assert.equal(rows[1].measured, undefined);
  assert.equal(rows[2].claimed, undefined);                         // a stale declaration is no claim
  for (const row of rows) {
    assert.equal(row.accountScope, scope);
    assert.equal(row.accountProviderId, providerId);
    assert.equal(row.catalogId, "1:movie:" + row.id);
  }
  assert.deepEqual(await binding.versions({kind: "live", id: "1"}), []);
  assert.deepEqual(await binding.versions({kind: "episode", id: "1", seriesId: "2"}), []);
  assert.equal(session.calls.length, 1);
});

test("a feed pick carries TMDB's rating only when TMDB enriched the work", async () => {
  const tmdb = "This product uses the TMDB API but is not endorsed or certified by TMDB.";
  const rated = Object.assign(pick("movie", "51"), {discovery: {media_type: "MOVIE", genres: ["drama"], rating: 7.84, attributions: [tmdb]}});
  rated.media.rating = 5.8;
  const unattributed = Object.assign(pick("movie", "52"), {discovery: {media_type: "MOVIE", genres: [], rating: 6.1, attributions: []}});
  const nonsense = Object.assign(pick("movie", "53"), {discovery: {rating: 42, attributions: [tmdb]}});
  const session = fixture(home([rated, unattributed, nonsense]));
  const binding = await bind(session, cfg);
  const [section] = await binding.home();
  const byId = new Map(section.items.map(item => [item.id, item]));
  assert.equal(byId.get("51").tmdbRating, 7.84);
  assert.equal(byId.get("51").rating, 5.8);                          // the provider's, kept apart
  assert.equal(byId.get("52").tmdbRating, undefined);
  assert.equal(byId.get("53").tmdbRating, undefined);
});

// ux-av: the player starts in the work's original-language audio when the catalog knows it.
test("a feed pick or catalog row carries the work's original language for the audio default", async () => {
  const english = Object.assign(pick("movie", "61"), {discovery: {media_type: "MOVIE", genres: [], original_language: "EN", attributions: []}});
  const tagged = pick("movie", "62");
  tagged.media.original_language = "per";
  const unknown = Object.assign(pick("movie", "63"), {discovery: {media_type: "MOVIE", genres: [], original_language: "xx-!!", attributions: []}});
  const session = fixture(home([english, tagged, unknown]));
  const binding = await bind(session, cfg);
  const [section] = await binding.home();
  const byId = new Map(section.items.map(item => [item.id, item]));
  assert.equal(byId.get("61").originalLanguage, "en");
  assert.equal(byId.get("62").originalLanguage, "fa", "ISO 639-2 codes as the TV names them");
  assert.equal(byId.get("63").originalLanguage, undefined);
});

test("sports lists share reads, bound stale reuse and reject late results for another viewer", async t => {
  const requests = [];
  const session = fixture(path => new Promise((resolve, reject) => requests.push({path, resolve, reject})));
  const feed = await bind(session, cfg);
  let now = Date.now();
  t.mock.method(Date, "now", () => now);
  const old = {items:[{id:"old"}]}, fresh = {items:[{id:"fresh"}]};
  const sports = feed.sportsEvents(), home = feed.sportsEvents({allowStale:true}), fixtures = feed.fixtures();
  assert.equal(requests.length, 2);
  assert.match(requests[1].path, /^\/v1\/football\/fixtures\?from=/);
  requests[0].resolve(old);
  requests[1].resolve({items:[]});
  await Promise.all([sports, home, fixtures]);
  assert.equal(await feed.sportsEvents(), old);
  now += 31000;
  assert.equal(await feed.sportsEvents({allowStale:true}), old);
  const update = feed.sportsEvents({refresh:true});
  assert.equal(requests.length, 3);
  requests[2].reject(new Error("offline"));
  await assert.rejects(update, /offline/);
  assert.equal(feed.cachedSports()[0], old);
  now += 90000;
  assert.deepEqual(feed.cachedSports(), [null, null]);
  const retry = feed.sportsEvents({allowStale:true});
  requests[3].resolve(fresh);
  assert.equal(await retry, fresh);
  const late = feed.sportsEvents({refresh:true});
  session.state.scope = "different-viewer";
  requests[4].resolve(old);
  await assert.rejects(late, /profile changed/);
  assert.deepEqual(feed.cachedSports(), [null, null]);
  await assert.rejects(feed.sportsEvents(), /profile changed/);
});

test("movie and series rows keep the catalog's exact-work identity, normalised as the catalog does, and nothing more", async () => {
  const row = (id, extra) => ({...media("series", id), ...extra});
  const session = fixture(path => path.startsWith("/v1/media?") ? {items: [
    row("1", {name: "EN - Lost (US)", presentation: {canonical_title: "  Ｌｏｓｔ   (US) ", year: 2004},
      external_ids: {tmdb: "tmdb:004607", imdb: "TT0411008", tvdb: "not-a-number"},
      exact_work: {root_ids: ["1:series:1", "1:series:2", "1:movie:9", 42]}}),
    row("2", {name: "AR - Lost", presentation: {canonical_title: "Lost"}, release_date: "2004-09-22"}),
    row("3", {name: "Untitled", presentation: {}}),
    {...media("live", "4"), presentation: {canonical_title: "News"}}
  ], next_cursor: ""} : home([]));
  const binding = await bind(session, cfg);
  const page = await binding.mediaPage("series", {category: "77", sort: "provider_order", limit: 48});
  assert.deepEqual(page.items.map(item => item.work), [
    {key: "lost (us)", year: 2004, ids: {imdb: "tt0411008", tmdb: "4607"}, roots: ["1:series:1", "1:series:2"]},
    {key: "lost", year: 2004},
    undefined
  ]);
  const query = new URLSearchParams(session.calls.at(-1).path.split("?")[1]);
  assert.equal(query.get("category_id"), "77");
  assert.equal(query.get("sort"), "provider_order");
});

test("account favorites keep when they were saved and the work's identity, skip copies the catalog no longer has, and episodes name their show's work", async () => {
  const titled = (row, title, year) => ({...row, presentation: {canonical_title: title, year}});
  const arabic = titled(media("series", "14447"), "Black Bird", 2022), english = titled(media("series", "13368"), "Black Bird", 2022);
  const session = fixture(path => {
    if (path === "/v1/me/favorites?limit=500") return {items: [
      {media_id: "1:series:99", event_at: "2026-11-28T10:00:00Z"},
      {media_id: arabic.id, event_at: "2026-11-27T10:00:00Z", media: arabic},
      {media_id: "1:series:other", event_at: "2026-11-26T10:00:00Z", media: english}
    ]};
    if (path === "/v1/media/1%3Aseries%3A14447/episodes") return {items: [
      {id: "1:episode:61", provider_id: 1, series_id: arabic.id, season_number: 1, episode_number: 1, air_date: "2022-09-07T00:00:00Z",
        stream_url: "https://fixture.example/series/demo/secret/61.mp4"},
      {id: "1:episode:62", provider_id: 1, series_id: arabic.id, season_number: 1, episode_number: 2, locked: true},
      {id: "1:episode:63", provider_id: 1, series_id: "1:series:other", season_number: 1, episode_number: 3},
      {id: "1:episode:64", provider_id: 1, series_id: arabic.id, season_number: 0, episode_number: 1, air_date: "bad"}]};
    if (path === "/v1/me/progress/1%3Aepisode%3A7") { const e = new Error("Not found"); e.status = 404; throw e; }
    if (path === "/v1/me/progress/1%3Aepisode%3A8") return {media_id: "1:episode:8", completed: true, played_at: playedAt, position_ms: 0};
    if (path.startsWith("/v1/me/home")) return {sections: [{id: "CONTINUATION", title: "Continue watching",
      items: [{...episode("60", "14447"), parent_series: arabic, continuation_type: "CONTINUE"}]}]};
    throw new Error("Unexpected " + path);
  });
  const binding = await bind(session, cfg);
  const saved = await binding.favorites();
  assert.deepEqual(saved.map(row => [row.catalogId, row.savedAt, row.work]),
    [[arabic.id, Date.parse("2026-11-27T10:00:00Z"), {key: "black bird", year: 2022}]]);
  const [continued] = (await binding.home())[0].items;
  assert.deepEqual([continued.seriesId, continued.seriesWork], ["14447", {key: "black bird", year: 2022}]);
  // My Shows reads only numbers and dates: no stream URLs, nothing locked or from another show.
  assert.deepEqual(await binding.episodeNumbers({kind: "series", id: "14447"}), [
    {id: "61", catalogId: "1:episode:61", season: 1, number: 1, airDate: "2022-09-07"},
    {id: "64", catalogId: "1:episode:64", season: 0, number: 1, airDate: ""}]);
  assert.equal(await binding.progressOf({kind: "episode", id: "7"}), null);
  // A catalog that pages favorites is followed, a bounded number of pages, without repeats.
  const pages = [], paged = await bind(fixture(path => {
    if (!path.startsWith("/v1/me/favorites?")) return {sections: []};
    const cursor = new URLSearchParams(path.split("?")[1]).get("cursor") || "";
    pages.push(cursor);
    const n = Number(cursor || 0);
    return {items: [{media_id: "1:series:" + n, event_at: playedAt, media: media("series", String(n))},
      {media_id: arabic.id, event_at: playedAt, media: arabic}], next_cursor: String(n + 1)};
  }), cfg);
  assert.deepEqual((await paged.favorites()).map(row => row.id), ["0", "14447", "1", "2", "3"]);
  assert.deepEqual(pages, ["", "1", "2", "3"]);
  assert.deepEqual(await binding.progressOf({kind: "episode", id: "8"}), {completed: true, position: 0, playedAt: Date.parse(playedAt)});
});

test("player alternatives follow the saved media across a directory split", async () => {
  const group = {id:"lc_west", name:"Beacon (West)", streams:[media("live","12"),media("live","13")], stream_count:2};
  const session = fixture(path => {
    assert.match(path, /media_ids=1%3Alive%3A12/);
    return {items:[group]};
  });
  const feed = await bind(session,cfg);
  const copies = await feed.copiesForMedia({kind:"live",id:"12",directoryId:"lc_old"});
  assert.deepEqual(copies.map(s => s.id),["12","13"]);
});

test("Details and Home share one revision-checked, atomic import of every edition's progress", async () => {
  const item = {kind:"episode", id:"22", seriesId:"2", season:1, number:3}, id = "1:episode:22";
  const checkpoint = {media_type:"EPISODE", media_id:id, parent_series_id:"1:series:2", season_number:1, episode_number:3,
    position_ms:90000, duration_ms:600000, played_at:playedAt, event_id:"paused"};
  let finish, mode = "full";
  const session = fixture(path => {
    const params = new URLSearchParams(path.split("?")[1]);
    assert.equal(params.get("snapshot"), "1");
    if (mode === "same") {
      assert.equal(params.get("known_revision"), "r1");
      return {snapshot_revision:"r1", unchanged:true};
    }
    if (params.get("cursor")) return new Promise(resolve => { finish = resolve; });
    return {snapshot_revision:mode === "full" ? "r1" : "r2", items:[{...checkpoint, removed:mode === "changed"}], next_cursor:"opaque"};
  });
  const feed = await bind(session, cfg);
  const a = feed.refreshProgress(), b = feed.episodeProgress([{...item, catalogId:id}], () => true);
  await new Promise(setImmediate);
  assert.equal(session.calls.length, 2);
  assert.equal(feed.identify(item).accountProgress, undefined, "an incomplete import is invisible");
  finish({snapshot_revision:"r1", items:[]});
  await a;
  assert.equal((await b).get(id).position, 90);
  assert.equal(feed.identify({...item, number:4}).accountProgress, undefined);
  assert.equal(feed.identify({...item, seriesId:"3"}).accountProgress, undefined);
  assert.equal(feed.identify(item).accountProgress.duration, 600);
  mode = "same"; feed.invalidateProgress();
  assert.equal(await feed.refreshProgress(), false);
  assert.equal(session.calls.length, 3, "unchanged needs only the revision check");
  mode = "changed"; feed.invalidateProgress();
  const changed = feed.refreshProgress();
  await new Promise(setImmediate);
  finish({snapshot_revision:"r3", items:[]});
  await assert.rejects(changed, /changed during sync/);
  assert.equal(feed.identify(item).accountProgress.position, 90);
  const retry = feed.refreshProgress();
  await new Promise(setImmediate);
  finish({snapshot_revision:"r2", items:[]});
  await retry;
  assert.equal(feed.identify(item).accountProgress.removed, true);
  session.state.scope = "another-viewer";
  assert.equal(feed.identify(item), null);
  await assert.rejects(feed.refreshProgress(), /profile changed/);
});
