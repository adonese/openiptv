const {test} = require("node:test");
const assert = require("node:assert/strict");
const {sources, library, resume, finished} = require("../app/state.js");

function memory() {
  const rows = new Map();
  return {get length() { return rows.size; }, key: i => Array.from(rows.keys())[i],
    getItem: key => rows.get(key) || null, setItem: (key, value) => rows.set(key, value),
    removeItem: key => rows.delete(key)};
}
const first = {type: "xtream", baseUrl: "https://source.example", username: "first", password: "test1"};
const second = {...first, username: "second", password: "test2"};
const item = {kind: "movie", id: "1", title: "Movie"};
const failWrite = () => assert.fail("unexpected storage error");

test("resume checkpoints are scoped, bounded, consumed once and contain only navigation keys and media identifiers", () => {
  const db = memory(), frame = {type: "live", category: "Sports", sort: "title", focus: "browse/live:7"};
  const playing = {kind: "live", id: "7", category: "Sports", resumeLive: true};
  for (let i = 0; i < 20; i++) {
    resume(db, "viewer" + i + "/provider").save({...frame, query: "secret"}, {...playing, directUrl: "https://example.test/secret"});
  }
  const raw = db.getItem("openiptv.tv.resume.v2");
  assert.equal(JSON.parse(raw).length, 16);
  assert.doesNotMatch(raw, /secret|example\.test/);
  assert.equal(resume(db, "viewer0/provider").take(), null);
  assert.equal(resume(db, "viewer19/other").take(), null);
  const mine = resume(db, "viewer19/provider");
  assert.deepEqual(mine.take(), {scope:"viewer19/provider", frame, playing});
  assert.equal(mine.take(), null);
  mine.save({...frame, category: "https://private", focus: "category/https://private"}, {...playing, id: "https://private"});
  assert.doesNotMatch(db.getItem("openiptv.tv.resume.v2"), /private/);
  assert.equal(mine.take().playing, null);
  db.setItem("openiptv.tv.resume.v2", "{");
  assert.equal(mine.take(), null);
  db.setItem = () => { throw new Error("QuotaExceeded"); };
  assert.doesNotThrow(() => mine.save(frame, playing));
});

test("v2 checkpoints restore v1 once and keep structured genre anchors without Search text", () => {
  const db = memory(), mine = resume(db, "device");
  const frame = {type: "movie", category: "12", focus: "browse/movie:42", sort: "title"};
  db.setItem("openiptv.tv.resume.v1", JSON.stringify([{scope:"device", frame, playing:null}]));
  assert.deepEqual(mine.take().frame, frame);
  assert.equal(mine.take(), null);
  const genre = {...frame, category: "@genre:drama", focus:"category/@genre:drama", serverSort:"rating",
    catalogPages:2, focusIndex:60, scrolls:{"browse-grid":{offset:600}}};
  mine.save(genre);
  assert.deepEqual(JSON.parse(db.getItem("openiptv.tv.resume.v2"))[0].frame.category, {kind:"genre", id:"drama"});
  assert.deepEqual(mine.take().frame, genre);
  mine.save({type:"search", query:"private words", focus:"private words"});
  assert.doesNotMatch(db.getItem("openiptv.tv.resume.v2"), /private words/);
});

test("updating a login preserves that account's titles and keeps identically numbered titles separate", () => {
  const db = memory();
  const connections = sources(db);
  connections.save(first);
  const a = connections.active().id;
  const saved = library(db, a, failWrite);
  saved.toggleFavorite(item);
  saved.setProgress(item, {position: 21, duration: 60, completed: false});
  const b = connections.save(second).id;
  assert.notEqual(b, a);
  assert.deepEqual(library(db, b, failWrite).favorites(), []);
  assert.equal(library(db, b, failWrite).progress(item), null);

  assert.equal(connections.save({...first, password: "rotated"}).id, a);
  const reread = library(db, sources(db).active().id, failWrite);
  assert.deepEqual(reread.continuing(), [item]);
  assert.deepEqual(reread.favorites(), [item]);
  reread.setProgress(item, {position: 60, duration: 60, completed: true});
  assert.equal(reread.progress(item).completed, true);
  assert.equal(reread.continuing().length, 0);
  reread.setProgress(item, {position: 0, duration: 0, completed: false});
  assert.equal(reread.progress(item), null);
  assert.deepEqual(reread.favorites(), [item]);
});

test("forgetting a source clears just its records and a forgotten login stays forgotten after restart", () => {
  const db = memory();
  const connections = sources(db);
  connections.save(first);
  const a = connections.active().id;
  const b = connections.save(second).id;
  for (const id of [a, b]) library(db, id, failWrite).toggleFavorite(item);
  connections.remove(a);
  assert.equal(connections.active().id, b);
  assert.deepEqual(library(db, a, failWrite).favorites(), []);
  assert.deepEqual(library(db, b, failWrite).favorites(), [item]);
  connections.remove(b);
  assert.equal(sources(db).all().length, 0);
});

test("runtime completion matches the catalog, including the exact ratio and tail boundaries", () => {
  for (const row of require("../../../testdata/playback_completion.json")) {
    assert.equal(finished({position:row.position_ms / 1000, duration:row.duration_ms / 1000}), row.finished, row.name);
  }
});

test("offline continuation follows the saved queue across seasons and ends at the finale", t => {
  const db = memory(), open = () => library(db, "Main", failWrite, true);
  const episode = (id, season, number) => ({id, kind:"episode", seriesId:"horses", season, number});
  const first = episode("a", 4, 5), second = episode("b", 4, 6), third = episode("c", 5, 1);
  let now = 1000;
  t.mock.method(Date, "now", () => ++now);
  const local = open();
  local.setProgress(first, {position:320, duration:2880}, second);
  local.setProgress(second, {position:2820, duration:2880}, third);
  assert.deepEqual(open().continuing().map(item => [item.id, item.continuationType]), [["c", "NEXT"]]);
  local.setProgress(third, {position:300, duration:2880});
  assert.deepEqual(open().continuing().map(item => item.id), ["c"]);
  local.setProgress(third, {position:2820, duration:2880});
  assert.deepEqual(open().continuing(), []);
  local.setProgress(first, {position:2820, duration:2880}, second);
  assert.deepEqual(open().continuing(), []);
});

test("a storage failure preserves the active source and playback can still checkpoint in memory", () => {
  const db = memory();
  const connections = sources(db);
  connections.save(first);
  const active = connections.active();
  db.setItem = () => { throw new Error("QuotaExceeded"); };
  assert.throws(() => connections.save(second));
  assert.equal(connections.active().id, active.id);
  let warned = false;
  const saved = library(db, active.id, () => { warned = true; });
  saved.setProgress(item, {position: 32, duration: 40, completed: false});
  assert.ok(warned);
  assert.equal(saved.progress(item).position, 32);
});

test("a hidden favorite stays hidden after reload and returns to Favorites when restored", () => {
  const db = memory();
  const channel = {kind: "live", id: "a", title: "Channel"};
  const first = library(db, "one", failWrite);
  first.toggleFavorite(channel);
  first.hideChannel(channel, true);
  const reopened = library(db, "one", failWrite);
  assert.deepEqual(reopened.favorites(), []);
  assert.deepEqual(reopened.hidden(), [channel]);
  assert.equal(library(db, "two", failWrite).isHidden(channel), false);
  reopened.hideChannel(channel, false);
  assert.deepEqual(reopened.favorites(), [channel]);
});

test("a signed-in progress removal survives a restart and a later play replaces it", () => {
  const db = memory();
  const signed = () => library(db, "account/selected-provider", failWrite, true);
  signed().setProgress(item, {position: 0, duration: 60, completed: false});
  const cleared = signed();
  assert.equal(cleared.progress(item), null);
  assert.equal(cleared.checkpoint(item).removed, true);
  assert.ok(cleared.checkpoint(item).playedAt > 0);
  assert.deepEqual(cleared.continuing(), []);
  cleared.setProgress(item, {position: 21, duration: 60, completed: false});
  assert.equal(signed().checkpoint(item).removed, false);
  assert.equal(signed().progress(item).position, 21);
  assert.equal(library(db, "another-viewer", failWrite, true).checkpoint(item), null);
});

test("recents and personal numbers survive restart by viewer and provider and omit playback URLs", () => {
  const db = memory(), scope = "alex/provider-a", mine = library(db, scope, failWrite);
  const list = Array.from({length:12}, (_, i) => ({kind:"live", id:String(i), title:"News & Sport " + i, channelNumber:i+1, directUrl:"https://private.test/play"}));
  for (const item of list) mine.rememberChannel(item);
  mine.rememberChannel(list[5]); mine.rememberChannel(list[5]);
  assert.deepEqual(mine.recentChannels().map(i => i.id), ["5","11","10","9","8","7","6","4","3","2"]);
  const raw = db.getItem("openiptv.tv.library.v1/" + scope + "/channel-controls");
  assert.doesNotMatch(raw, /directUrl|private.test/);
  mine.toggleFavorite(list[1]); mine.toggleFavorite(list[2]);
  assert.deepEqual(mine.numberedChannels().map(r => r.number), [1,2]);
  assert.ok(mine.setChannelNumber(list[1], 7)); assert.ok(mine.setChannelNumber(list[2], 7));
  assert.equal(mine.setChannelNumber(list[5], 2), false);
  mine.hideChannel(list[5], true);
  const again = library(db, scope, failWrite);
  assert.equal(again.recentChannels()[0].id, "11");
  assert.deepEqual(again.numberedChannels().map(r => [r.number, r.item.id]), [[1,"1"],[7,"2"]]);
  for (const scope of ["alex/provider-b", "jo/provider-a"]) {
    const other = library(db, scope, failWrite);
    assert.deepEqual(other.recentChannels(), []); assert.deepEqual(other.numberedChannels(), []);
  }
});

test("the last directory country survives restart and is private to each viewer and provider", () => {
  const db = memory(), scope = "household/alex/provider-a";
  const store = library(db,scope,failWrite);
  assert.equal(store.lastCountry(),"");
  store.setCountry("UK");
  library(db,"household/alex/provider-b",failWrite).setCountry("US");
  assert.equal(library(db,scope,failWrite).lastCountry(),"UK");
  assert.equal(library(db,"household/sam/provider-a",failWrite).lastCountry(),"");
  db.setItem = () => { throw new Error("QuotaExceeded"); };
  assert.doesNotThrow(() => store.setCountry("FR"));
  assert.equal(store.lastCountry(),"FR");
  assert.equal(library(db,scope,failWrite).lastCountry(),"UK");
});

test("teleshopping is off for existing libraries and opt-in survives restart per viewer and source", () => {
  const db = memory(), mine = () => library(db, "alex/a", failWrite);
  mine().setCountry("UK");
  assert.equal(mine().showShopping(), false);
  mine().setShowShopping(true);
  assert.equal(mine().showShopping(), true);
  for (const scope of ["alex/b","sam/a"]) assert.equal(library(db, scope, failWrite).showShopping(), false);
  mine().setShowShopping(false);
  assert.equal(mine().showShopping(), false);
});

test("only a dated live play makes a viewer eligible for On now, including a retune", t => {
  const db = memory(), scope = "viewer/provider", item = {kind:"live", id:"9", title:"Nine"};
  db.setItem("openiptv.tv.library.v1/" + scope + "/channel-controls",JSON.stringify({recent:[item]}));
  const mine = library(db,scope,failWrite);
  assert.equal(mine.lastLiveWatch(),0);
  let time = 1800000000000;
  t.mock.method(Date,"now",() => time);
  mine.rememberChannel(item);
  assert.equal(mine.lastLiveWatch(),time);
  time += 15 * 86400000;
  mine.rememberChannel(item);
  assert.equal(library(db,scope,failWrite).lastLiveWatch(),time);
  assert.equal(library(db,"another/provider",failWrite).lastLiveWatch(),0);
  assert.equal(mine.recentChannels().length,1);
});

test("Home by time of day keeps per-viewer start counts, no titles, stops and forgets when turned off, and leaves with the source", () => {
  globalThis.window = {TVDaypart: require("../app/daypart.js")};
  try {
    const db = memory(), registry = sources(db);
    const a = registry.save(first), b = registry.save(second);
    const mine = library(db, a.id, failWrite), theirs = library(db, b.id, failWrite);
    assert.equal(mine.arrangeHome(), true);
    const evening = new Date(2026, 10, 24, 20, 0);
    mine.countStart({kind: "movie", id: "9", title: "Secret Film"}, evening);
    mine.countStart({kind: "live", id: "4", title: "World News", liveGenre: "news"}, evening);
    assert.equal(theirs.daypartHabits(), null);
    const saved = db.getItem("openiptv.tv.library.v1/" + a.id + "/dayparts");
    assert.doesNotMatch(saved, /Secret|World|"9"|"4"/);
    const weekend = require("../app/daypart.js").slotOf(evening).weekend ? "weekend" : "weekday";
    assert.deepEqual(library(db, a.id, failWrite).daypartHabits().c[weekend + ".evening"], [1, 0, 0, 1, 0]);
    mine.setArrangeHome(false);
    assert.equal(mine.arrangeHome(), false);
    assert.equal(mine.daypartHabits(), null);
    assert.equal(db.getItem("openiptv.tv.library.v1/" + a.id + "/dayparts"), null);
    mine.countStart({kind: "movie", id: "10"}, new Date(2026, 10, 24, 21, 0));
    assert.equal(mine.daypartHabits(), null);
    mine.setArrangeHome(true);
    mine.countStart({kind: "movie", id: "10"}, new Date(2026, 10, 24, 21, 0));
    registry.remove(a.id);
    assert.equal(Array.from({length: db.length}, (_, i) => db.key(i)).filter(key => key.includes(a.id)).length, 0);
  } finally {
    delete globalThis.window;
  }
});

test("learned series names survive restart and stay tied to the source and raw listing", () => {
  const db = memory(), first = library(db,"one",failWrite);
  first.rememberSeriesName("s","AR - الباب","The Gate");
  assert.equal(library(db,"one",failWrite).seriesName("s","AR - الباب"),"The Gate");
  assert.equal(first.seriesName("s","new listing"),"");
  assert.equal(library(db,"two",failWrite).seriesName("s","AR - الباب"),"");
  first.rememberSeriesName("s","AR - الباب","");
  assert.deepEqual(first.seriesAliases(),[]);
  // "No agreed name" is an answer too (R5): known for this listing, across a restart, never an alias.
  assert.equal(first.seriesNameKnown("s","AR - الباب"),true);
  assert.equal(library(db,"one",failWrite).seriesNameKnown("s","AR - الباب"),true);
  assert.equal(first.seriesName("s","AR - الباب"),"");
  assert.equal(first.seriesNameKnown("s","new listing"),false);
  assert.equal(first.seriesNameKnown("other","AR - الباب"),false);
});

test("recent searches stay on this TV per provider: newest first, six at most, case-insensitive, cleared on request and with the source", () => {
  const db = memory(), registry = sources(db);
  const a = registry.save(first), b = registry.save(second);
  const mine = library(db, a.id, failWrite);
  assert.deepEqual(mine.recentSearches(), []);
  for (const query of ["harbor", "  cafe   soleil ", "Harbor", "", "one", "two", "three", "four"]) mine.rememberSearch(query);
  assert.deepEqual(mine.recentSearches(), ["four", "three", "two", "one", "Harbor", "cafe soleil"]);
  assert.deepEqual(library(db, a.id, failWrite).recentSearches(), ["four", "three", "two", "one", "Harbor", "cafe soleil"]);
  assert.deepEqual(library(db, b.id, failWrite).recentSearches(), []);
  mine.clearSearchHistory();
  assert.deepEqual(library(db, a.id, failWrite).recentSearches(), []);
  mine.rememberSearch("kept until forget");
  registry.remove(a.id);
  assert.deepEqual(library(db, a.id, failWrite).recentSearches(), []);
  db.setItem("openiptv.tv.library.v1/" + b.id + "/search-history", JSON.stringify(["ok", 4, {}, "x".repeat(400)]));
  assert.deepEqual(library(db, b.id, failWrite).recentSearches().map(q => q.length), [2, 180]);
});

test("a card standing for several copies is saved when any copy is: the toggle unsaves every saved copy, else saves the shown one (review R4)", () => {
  const db = memory(), mine = library(db, "device", failWrite);
  const copy = id => ({kind: "movie", id, title: "Coco"});
  const [a, b, c] = [copy("10"), copy("11"), copy("12")];
  mine.toggleFavorite(a);
  assert.deepEqual(mine.favorites().map(row => row.id), ["10"]);
  mine.toggleFavorite(b, [b, a, c]);                       // the card shows 11; 10 is saved
  assert.deepEqual(mine.favorites(), []);
  mine.toggleFavorite(b, [b, a, c]);
  assert.deepEqual(mine.favorites().map(row => row.id), ["11"]);
  mine.toggleFavorite(a);
  mine.toggleFavorite(c, [c, a, b]);
  assert.deepEqual(mine.favorites(), []);
  mine.toggleFavorite(c);
  mine.toggleFavorite(c);
  assert.deepEqual(mine.favorites(), []);
});

test("live picture choices persist for this viewer and provider and Auto clears explicit sources", () => {
  const db = memory(), scope = "household/sam/provider-a";
  library(db, scope).rememberLiveSource("lc_news", "17", "4K");
  const reopened = library(db, scope);
  assert.equal(reopened.liveQuality(), "4K");
  assert.equal(reopened.liveSource("lc_news"), "17");
  for (const other of ["household/alex/provider-a", "household/sam/provider-b"]) {
    assert.equal(library(db, other).liveQuality(), "");
    assert.equal(library(db, other).liveSource("lc_news"), undefined);
  }
  reopened.setLiveQuality("");
  assert.equal(library(db, scope).liveSource("lc_news"), undefined);
  assert.equal(library(db, scope).liveQuality(), "");
});

test("device-only movie copies share a single newest checkpoint, clears and favorite across restarts", () => {
  const db = memory(), set = db.setItem;
  let writes = 0;
  db.setItem = (key, value) => { writes++; set(key, value); };
  const key = row => row.kind === "movie" && row.year ? row.kind + "/" + row.title + "/" + row.year : "";
  const open = () => library(db, "device", failWrite, false, key);
  const first = {...item, year:2019}, copy = {...first,id:"2"}, remake = {...first,id:"3",year:2024};
  const editions = require("../app/editions.js");
  let store = open();
  store.setProgress(first, {position:50,duration:600});
  assert.equal(writes,1);
  assert.equal(store.progress(copy).position,50);
  assert.equal(store.progress(remake),null);
  assert.equal(store.progress({...copy,year:0}),null);
  assert.equal(store.progress({...copy,kind:"live"}),null);
  store.setProgress(copy,{position:120,duration:600});
  assert.equal(writes,2);
  store = open();
  assert.equal(store.progress(first).position,120);
  assert.deepEqual(store.continuing(),[copy]);
  assert.equal(editions.choose([first,copy],{progress:store.progress}).copy,copy);
  store.toggleFavorite(first);
  assert.deepEqual(store.savedCopy(copy),first);
  store.setProgress(first,{completed:true,duration:600});
  assert.equal(store.progress(copy).completed,true);
  assert.deepEqual(store.continuing(),[]);
  store.toggleFavorite(copy);
  assert.deepEqual(store.favorites(),[]);
  store.setProgress(copy,{position:0,duration:600});
  store = open();
  assert.equal(store.progress(first),null);
  assert.equal(store.progress(copy),null);
  assert.deepEqual(store.continuing(),[]);
  store.setProgress(copy,{position:60,duration:600});
  assert.equal(store.progress(first).position,60);
  assert.equal(library(db, "device",failWrite,true,key).progress(first).position,0,"signed-in storage uses catalog matching");
  assert.equal(library(db, "second",failWrite,false,key).progress(copy),null);
});
