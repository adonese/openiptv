const {test} = require("node:test");
const assert = require("node:assert/strict");
const activityAPI = require("../app/profile-activity.js");

function storage() {
  const rows = new Map();
  return {get length() { return rows.size; }, key: i => [...rows.keys()][i], getItem: k => rows.get(k) || null,
    setItem: (k, v) => rows.set(k, v), removeItem: k => rows.delete(k), rows};
}
const groups = {subtitle_preferences:"subtitle_preference", favorites: "favorite", recommendation_events: "recommendation_event", progress: "progress"};
function accepted(body) {
  return {results: Object.entries(body).flatMap(([group, rows]) => rows.map(r =>
    ({event_id: r.event_id, kind: groups[group], accepted: true, already_accepted: true})))};
}
function env(t) {
  const mem = storage();
  const calls = [], notices = [];
  const viewer = {scope: "viewer-a", providerId: "source-opaque", custom: null};
  const session = {status: () => ({scope: viewer.scope}), async catalog(path, request) {
    assert.equal(path, "/v1/me/sync");
    assert.equal(request.method, "POST");
    calls.push(structuredClone(request));
    return viewer.custom ? viewer.custom(request) : accepted(request.body);
  }};
  function identify(item) {
    if (!item || item.id === "unbound" || !["live","movie","series","episode"].includes(item.kind)) return null;
    return {...item, accountScope: viewer.scope, accountProviderId: viewer.providerId, catalogId: "1:" + item.kind + ":" + item.id};
  }
  function start() {
    const app = activityAPI.create({session, storage: mem, scope: viewer.scope, providerId: viewer.providerId, identify,
      onSyncError: msg => notices.push(msg)});
    t.after(() => app.close());
    return app;
  }
  return {mem, calls, notices, viewer, session, start, identify};
}
const movie = {kind:"movie", id:"17", title:"Example", directUrl:"https://private-stream.invalid/secret"};
const episode = {kind:"episode", id:"23", seriesId:"4"};
const show = {kind:"series", id:"4", recommendation:{media_id:"1:series:4", item_id:"work7", delivery_id:"delivery-a",
  canonical_work_id:"series-work", offer_id:"of1", section_id:"because-you-watched", rank:0, row_index:1, snapshot_id:"s7"}};
const v = (position, duration = 200, completed = false) => ({position, duration, completed});

test("first sign-in is empty; only explicit verified profile actions become exact account sync mutations", async t => {
  const p = env(t);
  p.mem.setItem("openiptv.tv.library.v1/anonymous/movie", JSON.stringify({item: movie, progress:v(75)}));
  const app = p.start();
  assert.equal(await app.flush(), false);
  assert.equal(p.calls.length, 0);
  assert.equal(app.progress({...movie, accountScope:"viewer-b"}, v(25)), false);
  assert.equal(app.favorite({...movie, accountProviderId:"other"}, true), false);
  assert.equal(app.progress({kind:"movie", id:"unbound"}, v(30)), false);
  app.progress(movie, v(10)); app.progress(movie, v(20.5));
  app.progress(movie, v(20.5));
  app.favorite(show, true); app.favorite(show, false);
  app.progress(episode, v(0, 0, true));
  assert.equal(app.pending(), 3);
  await app.flush();
  const {scope, providerId, body} = p.calls[0];
  assert.equal(scope, "viewer-a"); assert.equal(providerId, "source-opaque");
  assert.deepEqual(body.progress.map(r => [r.media_id,r.operation,r.position_ms,r.duration_ms,r.completed]),
    [["1:movie:17","UPSERT",20500,200000,false],["1:episode:23","UPSERT",0,0,true]]);
  assert.equal(body.favorites[0].operation, "REMOVE");
  assert.equal(body.favorites[0].media_id, "1:series:4");
  assert.ok(body.favorites[0].installation_id && body.favorites[0].session_id);
  assert.doesNotMatch(JSON.stringify(body), /private-stream|profile_id|secret|viewer-a/);
  assert.equal(app.pending(), 0);
  app.progress(episode, v(0));
  await app.flush();
  assert.deepEqual(Object.keys(p.calls.at(-1).body.progress[0]).sort(), ["event_id","media_id","operation","played_at"]);
});

test("an acknowledgment lost after commit retries identical IDs, timestamps and payload for its original viewer only", async t => {
  const p = env(t);
  const a = p.start();
  a.favorite(movie, true);
  p.viewer.custom = () => { throw new Error("lost response"); };
  assert.equal(await a.flush(), false);
  const first = p.calls[0];
  assert.equal(await a.flush({respectBackoff:true}), false);
  assert.equal(p.calls.length,1, "rapid channel changes respect an unavailable service's retry window");
  a.close();
  p.viewer.scope = "viewer-b";
  const b = p.start();
  assert.equal(b.pending(), 0);
  b.close();
  p.viewer.scope = "viewer-a";
  const again = p.start();
  assert.equal(again.pending(), 1);
  p.viewer.custom = null;
  await again.flush();
  assert.deepEqual(p.calls[1], first);
  assert.equal(again.pending(), 0);
});

test("partial or cross-kind receipts cannot clear rows, and in-flight progress cannot discard a newer checkpoint", async t => {
  const p = env(t), app = p.start();
  app.progress(movie, v(11));
  p.viewer.custom = () => ({results:[]});
  assert.equal(await app.flush(), false);
  p.viewer.custom = request => ({results: [{event_id:request.body.progress[0].event_id,kind:"favorite",accepted:true}]});
  assert.equal(await app.flush(), false);
  assert.equal(app.pending(), 1);
  let release;
  p.viewer.custom = req => new Promise(resolve => { release = () => resolve(accepted(req.body)); });
  const sending = app.flush();
  await Promise.resolve();
  app.progress(movie, v(55));
  release();
  await sending;
  assert.equal(app.pending(), 1);
  p.viewer.custom = null;
  await app.flush();
  assert.equal(p.calls.at(-1).body.progress[0].position_ms, 55000);
  assert.notEqual(p.calls.at(-1).body.progress[0].event_id, p.calls[0].body.progress[0].event_id);
});

test("a late request after an account switch cannot acknowledge the new viewer's queue", async t => {
  const p = env(t), a = p.start();
  a.progress(movie, v(12));
  let release;
  p.viewer.custom = req => new Promise(resolve => { release = () => resolve(accepted(req.body)); });
  const sending = a.flush(); await Promise.resolve();
  p.viewer.scope = "viewer-b"; a.close();
  const b = p.start();
  b.progress(movie, v(88));
  release(); await sending;
  assert.equal(b.pending(), 1);
  p.viewer.custom = null; await b.flush();
  assert.equal(p.calls.at(-1).scope, "viewer-b");
  assert.equal(p.calls.at(-1).body.progress[0].position_ms, 88000);
  b.close(); p.viewer.scope = "viewer-a";
  assert.equal(p.start().pending(), 1, "the original immutable row remains safe to retry");
});

test("one stale title does not poison adjacent writes; the queue stays bounded and favors explicit state over impressions", async t => {
  const p = env(t), app = p.start();
  app.progress(movie, v(30));
  app.favorite(show, true);
  p.viewer.custom = req => {
    if (req.body.favorites) throw Object.assign(new Error("removed"), {status:404});
    return accepted(req.body);
  };
  await app.flush(); assert.equal(app.pending(), 0); assert.equal(p.notices.length, 1);
  p.viewer.custom = null;
  app.favorite(movie, true);
  for (let i = 0; i < 300; i++) app.exposure({...show, recommendation:{...show.recommendation,item_id:"card" + i}});
  assert.equal(app.pending(), 256);
  await app.flush();
  assert.equal(p.calls.at(-1).body.favorites[0].media_id, "1:movie:17");
});

test("attribution uses the actual episode/channel; impressions deduplicate and 30 seconds of advancing frames qualify a play", async t => {
  const p = env(t), app = p.start();
  assert.equal(app.exposure(movie), false);
  assert.equal(app.exposure(show), true);
  assert.equal(app.exposure(show), false);
  app.details(episode, show);
  app.details(movie, null, true);
  const prebuffered = app.playback(movie); prebuffered.idle();
  const attempt = app.playback(episode, show);
  attempt.frame(0); attempt.frame(1000); attempt.idle();
  attempt.frame(70000);
  for (let now = 71000; now <= 99000; now += 1000) attempt.frame(now);
  attempt.frame(100000); attempt.frame(101000);
  const live = app.playback({kind:"live",id:"51"}, null);
  live.frame(200000);
  const other = app.playback({...episode, id:"next", seriesId:"different"}, show);
  other.frame(200000);
  await app.flush();
  const events = p.calls[0].body.recommendation_events;
  assert.equal(events.filter(e => e.event_type === "recommendation_exposure").length, 1);
  assert.equal(events.filter(e => e.event_type === "playback_start").length, 3);
  const detail = events.find(e => e.event_type === "details_open");
  assert.equal(events.find(e => e.event_type === "search_selection").media_id, "1:movie:17");
  assert.equal(detail.media_id, "1:episode:23"); assert.equal(detail.delivery_id, "delivery-a");
  const qualified = events.filter(e => e.event_type === "qualified_play");
  assert.equal(qualified.length, 1);
  assert.equal(qualified[0].engaged_ms, 30000); assert.equal(qualified[0].rank,0);
  assert.equal(qualified[0].session_id, events.find(e => e.media_id === "1:episode:23" && e.event_type === "playback_start").session_id);
  assert.equal(events.find(e => e.media_id === "1:live:51").delivery_id, undefined);
  assert.equal(events.find(e => e.media_id === "1:episode:next").delivery_id, undefined);
});

test("an inferred completion reaches the account outbox with the observed position", async t => {
  const p = env(t), app = p.start();
  app.progress(episode, v(2820, 2880));
  await app.flush();
  const [row] = p.calls[0].body.progress;
  assert.equal(row.completed, true);
  assert.equal(row.position_ms, 2820000);
  assert.equal(row.duration_ms, 2880000);
});

test("a scoped store reads a feed resume and writes only subsequent local changes, including a clear", async t => {
  const p = env(t), app = p.start();
  let mark = null, saved = [];
  const local = {progress: () => mark, favorites: () => saved,
    setProgress: (_, value) => { mark = value.position || value.completed ? value : null; },
    toggleFavorite: item => { saved = saved.length ? [] : [item]; }};
  const store = app.wrapStore(local);
  const item = {...movie, accountProgress:{...v(55), playedAt:Date.now()-10000}};
  assert.equal(store.progress(item).position, 55);
  assert.equal(app.pending(), 0);
  store.setProgress(item, v(0));
  assert.equal(store.progress(item), null);
  store.toggleFavorite(item);
  await app.flush();
  assert.equal(p.calls[0].body.favorites[0].operation, "UPSERT");
  assert.equal(p.calls[0].body.progress[0].operation, "REMOVE");
  assert.equal(store.progress({...item, accountProgress:{...v(88),playedAt:Date.now()+5000}}).position, 88);
});

test("the decoded picture size is reported once per title, episodes on their series, and never for other viewers", async t => {
  const {session, start, viewer} = env(t);
  const puts = [];
  const sync = session.catalog;
  session.catalog = async (path, request) => {
    if (path.startsWith("/v1/me/video-observations/")) { puts.push([path, request.method, request.body, request.scope, request.providerId]); return {}; }
    return sync(path, request);
  };
  const app = start();
  await app.observeVideo(movie, 3840, 2160);
  await app.observeVideo(movie, 1920, 1080);
  await app.observeVideo(episode, 1920, 1080);
  await app.observeVideo({kind: "live", id: "9"}, 1920, 1080);
  assert.equal(app.observeVideo({kind: "live", id: "10"}, 0, 1080), null);
  assert.equal(app.observeVideo({kind: "live", id: "11"}, 1.5, 1080), null);
  assert.deepEqual(puts, [
    ["/v1/me/video-observations/1%3Amovie%3A17", "PUT", {width: 3840, height: 2160}, "viewer-a", "source-opaque"],
    ["/v1/me/video-observations/1%3Aseries%3A4", "PUT", {width: 1920, height: 1080}, "viewer-a", "source-opaque"],
    ["/v1/me/video-observations/1%3Alive%3A9", "PUT", {width: 1920, height: 1080}, "viewer-a", "source-opaque"]
  ]);
  viewer.scope = "viewer-b";
  assert.equal(app.observeVideo({kind: "movie", id: "18"}, 1920, 1080), null);
});

test("a long channel session bounds dimension history and an evicted request cannot undo a newer success", async t => {
  const {session, start} = env(t);
  let rejectFirst;
  session.catalog = () => Promise.resolve();
  const app = start();
  const visit = i => app.observeVideo({kind:"live", id:String(i)}, 1920, 1080);
  session.catalog = () => new Promise((_, reject) => { rejectFirst = reject; });
  const original = visit(0);
  session.catalog = () => Promise.resolve();
  for (let i = 1; i < 4096; i++) await visit(i);
  let remembered = 0;
  for (let i = 4095; i >= 0; i--) {
    const update = visit(i);
    if (update === null) remembered++;
    await update;
  }
  assert.equal(remembered, 256);
  rejectFirst(Error("late network failure"));
  await original;
  assert.equal(visit(0), null);
});

test("one VOD attempt reports actual cumulative engagement, bounded offline progress and exactly one terminal event", async t => {
  const p = env(t), app = p.start(), a = app.playback(episode, show);
  for (let second = 0; second <= 35; second++) a.frame(second*1000, second, 300);
  a.idle(); // seek, pause and a long stall do not advance the accumulator
  for (let second = 0; second <= 120; second++) a.frame(100000+second*1000, 175+second, 300);
  assert.equal(a.finish("ended", 300, 300), true);
  a.finish("failure", 300, 300); a.finish("exit", 300, 300); a.frame(234000, 300, 300);
  app.progress(episode, v(300, 300, true));
  await app.flush();
  const {recommendation_events: events, progress} = p.calls[0].body;
  assert.deepEqual(events.map(e => e.event_type), ["playback_start","qualified_play","progress","completion"]);
  assert.deepEqual(events.slice(1).map(e => [e.engaged_ms,e.duration_ms]), [[30000,300000],[150000,300000],[155000,300000]]);
  assert.equal(events.at(-1).position_ms, 300000);
  assert.ok(events.every(e => e.session_id === events[0].session_id && !e.offer_id && e.delivery_id === "delivery-a"));
  assert.equal(progress[0].completed, true);
  const back = app.playback(movie), failed = app.playback(movie);
  back.frame(0, 1, 300); back.frame(1000, 2, 300); back.finish("exit", 2, 300);
  failed.finish("timeout", 0, 300); failed.finish("exit", 0, 300);
  const seek = app.playback(movie); seek.frame(0, 300, 300);
  assert.equal(seek.finish("ended", 300, 300), false);
  await app.flush();
  assert.deepEqual(p.calls[1].body.recommendation_events.map(e => e.event_type), ["playback_start","playback_failure","playback_start"]);
  const final = app.playback(movie);
  for (let s = 0; s <= 45; s++) final.frame(s*1000, s, 300);
  final.finish("exit", 45, 300);
  await app.flush();
  assert.equal(p.calls[2].body.recommendation_events.at(-1).engaged_ms, 45000);
});

test("feedback survives offline reload, keeps undo ordering and original subject, and rolls back only rejected choices", async t => {
  const p = env(t), original = {...show, allowedActions:["NOT_INTERESTED","MORE_LIKE_THIS"]};
  const copy = {...original,id:"99",recommendation:{...show.recommendation,media_id:"1:series:99"}};
  let app = p.start();
  assert.equal(app.feedback(show, "not_interested"), false);
  const hide = app.feedback(original, "not_interested");
  assert.ok(hide); assert.equal(app.suppressed(copy), true);
  p.viewer.custom = () => { throw Error("offline"); }; await app.flush(); app.close();
  p.viewer.scope = "viewer-b"; const other = p.start();
  assert.equal(other.lastHide(), null); assert.equal(other.suppressed(copy), false); other.close();
  p.viewer.scope = "viewer-a"; app = p.start();
  const changes = []; app.subscribe(change => changes.push(change));
  assert.equal(app.lastHide().id, hide);
  assert.ok(app.undoHide(hide)); assert.equal(app.undoHide(hide), false);
  assert.equal(app.suppressed(copy), false);
  app.close(); app = p.start(); app.subscribe(change => changes.push(change));
  p.viewer.custom = null; await app.flush();
  const events = p.calls.at(-1).body.recommendation_events;
  assert.deepEqual(events.map(e => e.event_type), ["not_interested","undo_feedback"]);
  assert.equal(events[1].undo_event_id, hide);
  assert.equal(events[0].canonical_work_id, events[1].canonical_work_id);
  assert.equal(changes.filter(c => c.status === "accepted").length, 2);
  app.rate(original, "not_my_thing"); await app.flush();
  assert.equal(app.lastRating(copy), "not_my_thing");
  app.rate(original, "liked_it"); assert.equal(app.rate(original, "liked_it"), false);
  assert.equal(app.suppressed(copy), false);
  p.viewer.custom = () => { throw Object.assign(Error("gone"), {status:404}); }; await app.flush();
  assert.equal(app.lastRating(original), "not_my_thing");
  assert.equal(changes.at(-1).status, "rejected");
  app.confirmHome([{items:[]}]); assert.equal(app.suppressed(copy), false);
  app.rate(original, "clear_rating"); p.viewer.custom = null; await app.flush();
  app.close(); app = p.start(); assert.equal(app.lastRating(original), "clear_rating");
  assert.ok(app.feedback(original,"more_like_this")); await app.flush();
  assert.equal(app.lastRating(original), "");
  p.viewer.custom = req => ({results:req.body.recommendation_events.map(row =>
    ({event_id:row.event_id,kind:"recommendation_event",accepted:true,already_accepted:true,state_applied:false}))});
  app.feedback(original,"not_interested"); await app.flush();
  assert.equal(app.suppressed(original), false, "a stale cross-device mutation was acknowledged without changing the projection");
  assert.doesNotMatch(JSON.stringify([...p.mem.rows]), /private-stream|directUrl/);
});

test("a full outbox evicts impressions and intermediate measurements before verdicts, undo and terminal watch", async t => {
  const p = env(t), app = p.start(), card = {...show,allowedActions:["NOT_INTERESTED"]};
  const hide = app.feedback(card,"not_interested"), undo = app.undoHide(hide);
  const attempt = app.playback(movie); for (let s=0;s<=98;s++) attempt.frame(s*1000,s,100);
  attempt.finish("ended",100,100); app.playback(episode,show).finish("failure",0,100);
  for (let i=0;i<310;i++) app.exposure({...show,recommendation:{...show.recommendation,item_id:"card"+i}});
  while(app.pending()) await app.flush();
  const events = p.calls.flatMap(c=>c.body.recommendation_events);
  assert.ok(events.find(e=>e.event_id===undo).undo_event_id===hide);
  assert.ok(events.some(e=>e.event_id===hide)); assert.ok(events.some(e=>e.event_type==="completion"));
  assert.ok(events.some(e=>e.event_type==="playback_failure"));
  assert.equal(events.length,256);
});

test("a changed provider revision cannot flush a previous edition's pending feedback or reuse its local verdict", async t => {
  const p=env(t), source = {...show,allowedActions:["NOT_INTERESTED"]};
  let revision=1;
  const setup=()=>{const bound=revision;return activityAPI.create({session:p.session,storage:p.mem,identify:p.identify,
    scope:p.viewer.scope,providerId:p.viewer.providerId,providerRevision:bound,isCurrent:()=>bound===revision});};
  const old=setup(); t.after(()=>old.close());
  old.rate(source,"liked_it"); await old.flush(); old.feedback(source,"not_interested");
  revision++;assert.equal(await old.flush(),false);
  const next=setup();t.after(()=>next.close());
  assert.equal(next.pending(),0);assert.equal(next.lastHide(),null);assert.equal(next.lastRating(source),"");
});

test("watching the short tail of a resume emits measured completion, while landing at the end on a seek does not", async t => {
  const p=env(t), app=p.start(), resumed=app.playback(movie);
  resumed.frame(0,296,300); resumed.frame(1000,297,300);
  assert.equal(resumed.finish("ended",300,300),false,"skip the prompt for a one-second tail");
  const scrubbed=app.playback(movie);
  for (let i=0;i<=32;i++) scrubbed.frame(i*1000,i,300);
  scrubbed.idle(true); scrubbed.frame(50000,299.9,300);
  assert.equal(scrubbed.finish("ended",300,300),false);
  await app.flush();
  const completed=p.calls[0].body.recommendation_events.filter(e=>e.event_type==="completion");
  assert.equal(completed.length,1); assert.equal(completed[0].engaged_ms,1000);
});

test("a later authoritative Home can show a title another device restored before the first suppression read", async t => {
  const p=env(t), card={...show,allowedActions:["NOT_INTERESTED"]};
  let app=p.start(); app.feedback(card,"not_interested"); await app.flush();
  const sections=[{items:[p.identify(card)]}];
  app.confirmHome(sections); assert.equal(app.suppressed(card),true,"guard the first stale read");
  app.close();
  const [key,raw]=Array.from(p.mem.rows).find(([k])=>k.includes("feedback.v1"));
  const entries=JSON.parse(raw); entries[0][1].acceptedAt-=31000; p.mem.setItem(key,JSON.stringify(entries));
  app=p.start();
  app.confirmHome(sections); assert.equal(app.suppressed(card),false);
  assert.equal(app.lastHide(),null);
});

// Some TVs return the language only for audio in getTotalTrackInfo() for an MKV.
// The corresponding TEXT tracks have no language field value.
const avplayTracks = [
  {type: "VIDEO", index: 0, extra_info: JSON.stringify({fourCC: "video/x-h264", Width: "1920", Height: "800"})},
  {type: "AUDIO", index: 1, extra_info: JSON.stringify({language: "eng", channels: "6", sample_rate: "48000", bit_rate: "0", fourCC: "audio/mpeg"})},
  {type: "AUDIO", index: 2, extra_info: JSON.stringify({language: "per", channels: "2", fourCC: "audio/mpeg"})},
  {type: "TEXT", index: 3, extra_info: JSON.stringify({track_num: "0", track_lang: "", subtitle_type: "-1", fourCC: "text/plain"})},
  {type: "TEXT", index: 4, extra_info: JSON.stringify({track_num: "1", track_lang: "", subtitle_type: "-1", fourCC: "text/plain"})}
];

test("observed tracks follow the catalog's schema: known languages only, no channel counts, never an empty list", () => {
  const {observedTracks} = activityAPI;
  assert.deepEqual(observedTracks(avplayTracks), {audio: [{language: "en", default: false}, {language: "fa", default: false}]});
  // Subtitle tracks go only when every one is named; one unnamed track leaves the list out.
  assert.deepEqual(observedTracks([{type: "TEXT", extra_info: '{"track_lang":"ara"}'}, {type: "TEXT", extra_info: '{"track_lang":"en_US"}'}]),
    {subtitles: [{language: "ar", default: false, forced: false}, {language: "en-us", default: false, forced: false}]});
  assert.deepEqual(observedTracks([{type: "TEXT", extra_info: '{"track_lang":"ara"}'}, {type: "TEXT", extra_info: '{"track_lang":""}'}]), {});
  assert.deepEqual(observedTracks([{type: "AUDIO", extra_info: '{"language":"und"}'}]), {});
  assert.deepEqual(observedTracks([{type: "AUDIO", extra_info: "not json"}]), {});
  // The player's own tracks() rows work too.
  assert.deepEqual(observedTracks([{type: "AUDIO", index: 1, language: "ar", label: "ara"}, {type: "TEXT", index: 2, language: "", label: "Track 3"}]),
    {audio: [{language: "ar", default: false}]});
  assert.deepEqual(observedTracks(Array.from({length: 65}, () => ({type: "AUDIO", language: "en"}))), {});
  assert.deepEqual(observedTracks(null), {});
  assert.deepEqual(observedTracks("AUDIO"), {});
});

test("observeVideo adds AVPlay's named audio tracks to the size; live streams send only the size", async t => {
  const {session, start} = env(t);
  const puts = [];
  const sync = session.catalog;
  session.catalog = async (path, request) => {
    if (path.startsWith("/v1/me/video-observations/")) { puts.push([path, request.body]); return {}; }
    return sync(path, request);
  };
  const app = start();
  await app.observeVideo(movie, 1920, 800, avplayTracks);
  await app.observeVideo(episode, 1920, 1080, [{type: "TEXT", extra_info: '{"track_lang":"ara"}'}]);
  await app.observeVideo({kind: "live", id: "9"}, 1920, 1080, avplayTracks);
  await app.observeVideo({kind: "movie", id: "30"}, 1280, 720);
  assert.deepEqual(puts, [
    ["/v1/me/video-observations/1%3Amovie%3A17", {width: 1920, height: 800,
      audio: [{language: "en", default: false}, {language: "fa", default: false}]}],
    ["/v1/me/video-observations/1%3Aseries%3A4", {width: 1920, height: 1080,
      subtitles: [{language: "ar", default: false, forced: false}]}],
    ["/v1/me/video-observations/1%3Alive%3A9", {width: 1920, height: 1080}],
    ["/v1/me/video-observations/1%3Amovie%3A30", {width: 1280, height: 720}]
  ]);
  // Only fields video_track_observations.go decodes (strict JSON): no channels, fourCC or labels.
  for (const [, body] of puts) {
    assert.deepEqual(Object.keys(body).filter(key => !["width", "height", "audio", "subtitles"].includes(key)), []);
    for (const track of [...(body.audio || []), ...(body.subtitles || [])]) {
      assert.deepEqual(Object.keys(track).filter(key => !["language", "default", "forced"].includes(key)), []);
    }
  }
});

test("a favorite follows the work: toggling another copy removes every saved copy, here and in the account", async t => {
  globalThis.TVFavorites = require("../app/favorites.js");
  t.after(() => { delete globalThis.TVFavorites; });
  const p = env(t);
  const english = {kind:"series", id:"10", title:"EN - Lost", work:{key:"lost", year:2004}, savedAt:1000};
  const arabic = {kind:"series", id:"11", title:"AR - Lost", work:{key:"lost", year:2004}};
  const other = {kind:"series", id:"12", title:"Lost (2021)", work:{key:"lost", year:2021}};
  const app = activityAPI.create({session:p.session, storage:p.mem, scope:p.viewer.scope, providerId:p.viewer.providerId,
    identify:p.identify, fetchFavorites:async () => [p.identify(english)]});
  t.after(() => app.close());
  const local = require("../app/state.js").library(storage(), "viewer-a/source", () => {}, true);
  const store = app.wrapStore(local);
  // Saved on the Firestick; this TV only sees it after a read.
  await store.refreshFavorites();
  assert.deepEqual(store.favorites().map(row => row.id), ["10"]);
  assert.equal(store.toggleFavorite(arabic), false, "the Arabic copy of a saved work removes it");
  assert.deepEqual(store.favorites(), []);
  await app.flush();
  assert.deepEqual(p.calls.at(-1).body.favorites.map(r => [r.media_id, r.operation]), [["1:series:10", "REMOVE"]]);
  // Another work with the same title is its own favorite; saving the Arabic copy saves that copy.
  assert.equal(store.toggleFavorite(other), true);
  assert.equal(store.toggleFavorite(arabic), true);
  assert.deepEqual(store.favorites().map(row => row.id).sort(), ["11", "12"]);
  assert.ok(local.savedAt(arabic) > 0);
  await app.flush();
  assert.deepEqual(p.calls.at(-1).body.favorites.map(r => [r.media_id, r.operation]),
    [["1:series:12", "UPSERT"], ["1:series:11", "UPSERT"]]);
  // A collapsed card's copies count too.
  assert.equal(store.toggleFavorite({kind:"series", id:"14"}, [arabic]), false);
  assert.deepEqual(store.favorites().map(row => row.id), ["12"]);
});

test("a hold decides on the list the viewer sees: a save removed on another device saves again, and an unnamed title changes nothing", async t => {
  globalThis.TVFavorites = require("../app/favorites.js");
  t.after(() => { delete globalThis.TVFavorites; });
  const p = env(t);
  let account = [];
  const app = activityAPI.create({session:p.session, storage:p.mem, scope:p.viewer.scope, providerId:p.viewer.providerId,
    identify:p.identify, fetchFavorites:async () => account.map(p.identify)});
  t.after(() => app.close());
  const local = require("../app/state.js").library(storage(), "viewer-a/source", () => {}, true);
  const store = app.wrapStore(local);
  const show = {kind:"series", id:"30", title:"Harbor"};
  // Saved on this TV earlier, then removed on the Fire TV: the TV's own row is stale.
  local.setFavorite(show, true);
  await store.refreshFavorites();
  assert.deepEqual(store.favorites(), []);
  assert.equal(store.toggleFavorite(show), true, "the card showed no star, so a hold saves it");
  assert.deepEqual(store.favorites().map(row => row.id), ["30"]);
  await app.flush();
  assert.deepEqual(p.calls.at(-1).body.favorites.map(r => [r.media_id, r.operation]), [["1:series:30", "UPSERT"]]);
  // A title the account can't name is not saved on this TV alone.
  const calls = p.calls.length;
  assert.equal(store.toggleFavorite({kind:"series", id:"unbound"}), null);
  assert.equal(local.savedAt({kind:"series", id:"unbound"}), 0);
  assert.equal(app.pending(), 0);
  await app.flush();
  assert.equal(p.calls.length, calls);
});

test("a player rating names its surface and its title (an episode's series); an older catalog keeps the rating without it", async t => {
  const p = env(t), app = p.start();
  const rating = app.titleRating(episode, show);
  assert.deepEqual([rating.kind, rating.id, rating.current()], ["series", "1:series:4", ""]);
  assert.equal(app.titleRating({kind:"episode", id:"unbound"}), null);
  assert.equal(app.titleRating({kind:"live", id:"9"}), null, "channels are not rated");
  assert.equal(app.titleRating(movie).id, "1:movie:17");
  assert.ok(rating.rate("loved_it", "player_pause"));
  assert.equal(rating.current(), "loved_it", "a queued rating is the current one");
  assert.equal(app.lastRating(show), "loved_it", "Details sees the same verdict");
  assert.ok(app.rate(movie, "liked_it", undefined, "details"));
  assert.ok(app.rate(movie, "not_my_thing", undefined, "invented"));
  await app.flush();
  const sent = p.calls[0].body.recommendation_events;
  assert.deepEqual(sent.map(e => [e.event_type, e.media_id, e.surface]),
    [["loved_it", "1:series:4", "player_pause"], ["liked_it", "1:movie:17", "details"], ["not_my_thing", "1:movie:17", undefined]]);
  assert.equal(sent[0].delivery_id, "delivery-a", "the series card that led here keeps its attribution");
  assert.ok(rating.rate("clear_rating", "player_pause"));
  assert.equal(rating.current(), "");
  // A catalog from before rating surfaces rejects the unknown field (strict decoding, HTTP 400).
  p.viewer.custom = request => {
    if (request.body.recommendation_events?.some(e => "surface" in e)) throw Object.assign(Error("unknown field"), {status: 400});
    return accepted(request.body);
  };
  app.progress(movie, v(30));
  await app.flush();
  const retried = p.calls.slice(1).map(c => JSON.stringify(c.body.recommendation_events?.map(e => [e.event_type, e.surface ?? null]) || []));
  // The batch splits until the rating is alone, which then goes again without its surface.
  assert.deepEqual(retried, ['[["clear_rating","player_pause"]]', '[["clear_rating","player_pause"]]', '[["clear_rating",null]]', "[]"]);
  assert.equal([...p.mem.rows.keys()].filter(k => k.includes("outbox.v1")).length, 0, "nothing left to retry");
  assert.equal(app.pending(), 0);
  assert.deepEqual(p.notices, [], "nothing to tell the viewer");
  assert.equal(rating.current(), "");
});

test("review: the card that opened a title names its work, so a rating on another copy of the work reads as current", async t => {
  const p = env(t), app = p.start();
  // Rated in Details on the English copy, from a card that named the work.
  const english = {kind:"series", id:"4", recommendation:{media_id:"1:series:4", item_id:"i1", delivery_id:"d1", canonical_work_id:"lost-work"}};
  assert.ok(app.rate(english, "loved_it", english, "details"));
  // The Arabic copy (another series ID) opened from its own card for the same work.
  const arabic = {kind:"series", id:"9", recommendation:{media_id:"1:series:9", item_id:"i2", delivery_id:"d2", canonical_work_id:"lost-work"}};
  const episodeOf9 = {kind:"episode", id:"91", seriesId:"9"};
  assert.equal(app.titleRating(episodeOf9, arabic).current(), "loved_it");
  // From Continue watching (an episode card, no work named) only this copy's own rating is known
  // here; the catalog resolves both copies to one work and keeps the latest verdict for it.
  assert.equal(app.titleRating(episodeOf9, {...episodeOf9}).current(), "");
  assert.equal(app.titleRating(episodeOf9).current(), "");
  // A card for a different title never lends its rating.
  assert.equal(app.titleRating(episodeOf9, {...english}).current(), "");
});


test("subtitle edits survive restart, coalesce by title, and retry the original event for its viewer", async t => {
  const p = env(t), first = p.start(), api = require("../app/subtitle-feed.js");
  const id = "1:movie:17", selection = {kind:"EMBEDDED", embedded:{language:"ar"}};
  const feed = api.bind(p.session, p.viewer.scope, {activity:first});
  await feed.savePreference(id, selection, 0);
  await feed.savePreference(id, selection, 600);
  p.viewer.custom = () => { throw new Error("disconnected"); };
  assert.equal(await first.flush(), false);
  const mutation = p.calls[0].body.subtitle_preferences[0];
  assert.equal(mutation.delay_ms, 600);
  assert.equal(mutation.operation, "UPSERT");
  assert.ok(mutation.event_id && mutation.changed_at);
  first.close();
  p.viewer.scope = "viewer-b";
  const other = p.start();
  assert.equal(other.pendingSubtitle(id), undefined);
  other.close();
  p.viewer.scope = "viewer-a";
  const again = p.start(), restored = api.bind(p.session, p.viewer.scope, {activity:again});
  assert.deepEqual((await restored.preference(id, true)).selection, selection);
  assert.equal(p.calls.length, 1);
  p.viewer.custom = null;
  await again.flush();
  assert.deepEqual(p.calls[1].body.subtitle_preferences, [mutation]);
  assert.equal(again.pending(), 0);
});

test("a rating made on another copy reaches Details and the player without enqueuing an event", async t => {
  const env1 = env(t), app = env1.start(), reads = [];
  const sync = env1.session.catalog;
  env1.session.catalog = async (path, opts) => {
    if (opts.method) return sync(path,opts);
    reads.push([path,opts]);
    return {media_id:"1:movie:17",rating:"loved_it",rated_at:"2025-01-01T00:00:00Z"};
  };
  assert.equal(await app.refreshRating(movie),true);
  assert.equal(await app.refreshRating(movie),false);
  assert.deepEqual(reads,[["/v1/me/vod-preferences/1%3Amovie%3A17?fields=rating",{scope:"viewer-a",providerId:"source-opaque"}]]);
  assert.equal(app.lastRating(movie),"loved_it");
  const other = {...movie,id:"18",work:{roots:["1:movie:17","1:movie:18"]}};
  assert.equal(app.titleRating(other).current(),"loved_it");
  await app.flush();
  assert.equal(env1.calls.length,0);
  app.rememberRating("1:movie:17",{rating:"clear_rating",rated_at:"2025-02-01T00:00:00Z"});
  assert.equal(app.titleRating(movie).current(),"");
  assert.ok(app.rate(movie,"liked_it"));
  app.rememberRating("1:movie:17",{rating:"loved_it",rated_at:"2025-03-01T00:00:00Z"});
  assert.equal(app.lastRating(movie),"liked_it");
  env1.viewer.scope="viewer-b";
  assert.equal(app.lastRating(movie),"");
});

test("switching verified movie copies before sync sees the newest progress and rating, without new writes", async t => {
  const p = env(t), app = p.start(), state = require("../app/state.js");
  const store = app.wrapStore(state.library(p.mem,"source",assert.fail,true));
  const a = {...movie, id:"1"}, b = {...movie, id:"2"}, c = {...movie,id:"3"};
  store.setProgress(a,v(35));
  assert.equal(store.progress(b),null);
  store.linkVersions([a,b,{...c,accountScope:"someone-else"}]);
  assert.equal(store.progress(b).position,35);
  assert.equal(store.progress(b).sourceId,"1:movie:1");
  assert.equal(store.progress(c),null);
  assert.equal(app.pending(),1);
  store.setProgress(b,v(78));
  assert.equal(store.progress(a).position,78);
  assert.equal(store.progress(a).sourceId,"1:movie:2");
  assert.equal(store.progress({...a,accountProgress:{...v(99),playedAt:Date.now()+5000}}).position,99);
  store.setProgress(b,v(0));
  assert.equal(store.progress(a),null);
  assert.equal(app.pending(),2);
  app.rate(b,"liked_it");
  assert.equal(app.lastRating(a),"liked_it");
  store.linkVersions([a]);
  assert.equal(store.progress(a).position,35);
  assert.equal(app.lastRating(a),"");
  assert.equal(app.lastRating(b),"liked_it");
});
