const {test} = require("node:test");
const assert = require("node:assert/strict");
global.window = global;
require("../app/search.js");
require("../app/format.js");
require("../app/live-directory.js");
require("../app/sports.js");

test("English and Spanish top flights have distinct fixture and channel searches", async () => {
  const epl = TVLiveDirectory.searchTopic("EPL"), liga = TVLiveDirectory.searchTopic("Spanish football");
  assert.equal(epl.competition.test("england premier league"), true);
  assert.equal(epl.competition.test("ukraine premier league"), false);
  assert.equal(epl.competition.test("scottish premiership"), false);
  assert.equal(liga.competition.test("spain spanish la liga"), true);
  assert.equal(liga.competition.test("laliga hypermotion"), false);

  const rows = ["Sky Sports Premier League", "Next Premier League Preview · Viaplay PPV 8K", "FR: beIN SPORTS 1",
    "AR: beIN SPORTS 1 HD", "La 1", "UK: Sky Sports Main Events UHD", "UK: Premier Sports 1", "HK: Premier Sports 1"].map((title, i) => ({kind:"live", id:String(i), title, categoryId:i === 4 ? "sp" : "", liveKind:i === 5 ? "event" : "unknown"}));
  const lookup = topic => TVLiveDirectory.leagueChannels(topic, null, {}, () => true, () => true,
    async () => rows, async () => [{id:"sp",name:"ES | General"}]);
  assert.deepEqual((await lookup(epl)).map(item => item.id), ["5","3","0"]);
  assert.deepEqual((await lookup(liga)).map(item => item.id), ["3","6"]);
  assert.deepEqual((await lookup(TVLiveDirectory.searchTopic("España"))).map(item => item.id), ["4"]);
});

test("a fixture needs both teams and its kickoff inside a live broadcaster listing", () => {
  const match = {homeTeam:"Atlético de Madrid", awayTeam:"Real Betis", time:Date.parse("2026-12-06T20:00Z")};
  function programme(title, live, start, end) {
    return `<li live='${live}'><p class=title>${title}</p><div class='progress' data-start='2026-12-06 ${start}' data-end='2026-12-06 ${end}'></div></li>`;
  }
  const title = "Atletico Madrid vs Real Betis";
  const block = (channel, contents) => `<div id='channels_1'><a href='https://beinconnect.app/beINSPORTS${channel}'></a><ul>${contents}</ul></div>`;
  const schedule = block("4K", programme(title, 1, "22:30:00","23:59:00")) +
    block("1EN", programme(title, 1, "22:45:00","23:59:00")) + block("2", programme(title, 0, "22:45:00","23:59:00")) +
    block("3", programme("Real Madrid vs Real Betis", 1, "22:30:00","23:59:00")) + block("4",programme(title,1,"19:00:00","21:45:00"));
  const listings = TVSports.beinListings(schedule);
  assert.deepEqual([...TVSports.fixtureEditions(listings, match, match.time)], ["4k","1en"]);
  assert.deepEqual([...TVSports.fixtureEditions(listings, match, match.time + 3 * 3600000)], []);
  assert.equal(TVLiveDirectory.beinEdition("beIN SPORTS 1 EN 4K"), "1en");
  assert.equal(TVLiveDirectory.beinEdition("beIN SPORTS 4K"), "4k");
  assert.equal(TVLiveDirectory.beinEdition("beIN SPORTS News"), "");
});

test("a scheduled channel without EPG tunes the best available visible copy and respects a quality choice", async () => {
  const streams = [{id:"hd", resolution:"1280×720"}, {id:"uhd", resolution:"3840×2160"},
    {id:"listed", listedQuality:"8K"}, {id:"failed", resolution:"7680×4320", failedCheck:true}, {id:"hidden",resolution:"7680×4320"}];
  const read = store => TVLiveDirectory.discoveryCopies({}, [{id:"group", streams}], store, s => s.id !== "hidden", () => true);
  assert.equal((await read({}))[0].id, "uhd");
  assert.equal((await read({liveQuality:() => "HD"}))[0].id, "hd");
});

test("league discovery includes schedule-only broadcasters, groups copies and reads every batch", async () => {
  const copies = Array.from({length:107}, (_, i) => ({kind:"live", id:String(i), catalogId:"1:live:"+i, title:"Sky Sports Premier League"}));
  const gem = {id:"777", catalogId:"1:live:777", title:"Arena", resolution:"3840×2160"};
  const batches = [];
  const feed = {
    identify:item => ({...item,catalogId:"1:live:"+item.id}),
    sportsEvents:async () => ({items:[
      {status:"UPCOMING", competition:"England Premier League", channels:[{channel_id:gem.catalogId,channel_remote_id:gem.id}]},
      {status:"UPCOMING", competition:"Ukraine Premier League", channels:[{channel_id:"1:live:888",channel_remote_id:"888"}]}
    ]}),
    search:async () => ({items:copies}),
    liveChannels:async ({mediaIds}) => {
      batches.push(mediaIds);
      const last = copies.at(-1);
      return {items:[...(mediaIds.includes(gem.catalogId) ? [{id:"arena",streams:[gem]}] : []),
        ...(mediaIds.includes(last.catalogId) ? [{id:"last", streams:[last]}] : []),
        {id:"sky", streams:copies.slice(0,6)}]};
    }
  };
  const result = await TVLiveDirectory.leagueChannels(TVLiveDirectory.searchTopic("EPL"), feed, {}, () => true, () => true);
  assert.deepEqual(batches.map(b => b.length), [100,8]);
  assert.ok(!batches.flat().includes("1:live:888"));
  assert.deepEqual(result.map(x => x.id), ["777","0","106"]);
});

test("discovery mixes regions at equal measured quality and keeps lower tiers behind them", () => {
  assert.equal(TVLiveDirectory.regionLabel("4K"), "");
  assert.equal(TVLiveDirectory.regionLabel("UK"), "UK");
  const copy = (title, directoryRegion, resolution) => ({title,directoryRegion,resolution});
  const rows = [copy("Sky A","UK","3840×2160"),copy("Sky B","UK","3840×2160"),
    copy("Sky A","4K","3840×2160"),copy("V Sport","SE","3840×2160"),copy("Liga","ES","1920×1080")];
  assert.deepEqual(TVLiveDirectory.discoveryPreview(rows,4).map(row => row.title), ["Sky A","V Sport","Sky B","Liga"]);
  assert.equal(TVLiveDirectory.searchTopic("UCL").competition.test("uefa champions league"), true);
  assert.equal(TVLiveDirectory.searchTopic("UCL").competition.test(TVSearch.normalize("Europe - UEFA Champions League - League Stage")), true);
  assert.equal(TVLiveDirectory.searchTopic("UCL").competition.test("uefa womens champions league"), false);
});

test("All regions reopens on an older directory using its global discovery pages", async () => {
  const frame = {country:"*", category:"directory/genre/music"}, reads = [];
  const directory = await TVLiveDirectory.open({frame, store:{}, current:() => true, visible:() => true,
    index:async () => ({genres:[{id:"music", name:"Music"}], regions:[{id:"DE", count:2, genres:{music:2}}]}),
    feed:{liveChannels:async params => { reads.push(params); return {items:[]}; }}});
  await directory.read(frame.category, "page2", () => true);
  assert.deepEqual(reads.map(p => [p.region, p.order, p.genre, p.cursor]), [[undefined,"discovery","music","page2"]]);
});

test("each populated server genre opens its own paged discovery without changing the selected country", async () => {
  const ids = ["sports","news","entertainment","movies","kids","documentary","music","lifestyle","religion","loops","radio","local-arts"];
  const genres = ids.concat("empty").map(id => ({id, name:"Catalog " + id}));
  const index = {genres, regions:[{id:"UK", genres:{news:3}}, {id:"CA", genres:Object.fromEntries(ids.map(id => [id, 2]))}]};
  assert.deepEqual(TVLiveDirectory.discoveryGenres(index).map(g => g.id), ids);
  assert.deepEqual(TVLiveDirectory.discoveryGenres({...index, regions:[]}), []);
  assert.deepEqual(TVLiveDirectory.discoveryGenres(null).map(g => g.id), ["sports"]);
  for (const genre of TVLiveDirectory.discoveryGenres(index)) {
    const key = TVLiveDirectory.discoveryKey(genre.id);
    const frame = {category:key, country:"UK", tunedId:"previous-channel"}, reads = [];
    const directory = await TVLiveDirectory.open({index:async () => index, frame, store:{}, visible:() => true, current:() => true,
      feed:{liveChannels:async query => { reads.push(query); return {items:[]}; }}});
    assert.equal(frame.country, "UK");
    assert.equal(directory.groups.find(g => g.id === key).name, genre.name + " across regions");
    assert.ok(directory.groups.filter(g => g.id.startsWith("directory/discover-")).length <= 2);
    assert.equal(reads.length, 0);
    const page = await directory.read(key, "next", () => true);
    assert.equal(page.acrossRegions, true);
    assert.deepEqual(reads.map(q => [q.genre,q.region,q.order,q.cursor]), [[genre.id,undefined,"discovery","next"]]);
  }
});
