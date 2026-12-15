const {test} = require("node:test");
const assert = require("node:assert/strict");

global.window = global.window || {};
require("../app/format.js");
require("../app/library.js");
const {presentation, episodeName} = window.TVLibrary;

test("episode names drop the provider tags, the series name and the SxxEyy code", () => {
  const cases = [
    [{title: "4K-AR-DO - حبتين - S01E02 - A New Life", number: 2}, "4K-AR - حبتين", "A New Life"],
    [{title: "4K-AR-DO - حبتين - S01E01 - Episode 1", number: 1}, "4K-AR - حبتين", "Episode 1"],
    [{title: "EN - Breaking Bad - S05E14 - Ozymandias", number: 14}, "EN - Breaking Bad (2008)", "Ozymandias"],
    [{title: "Harbor S02E05", number: 5}, "Harbor", "Episode 5"],
    [{title: "The Pier", number: 2}, "Harbor", "The Pier"]
  ];
  for (const [episode, series, expected] of cases) assert.equal(episodeName(episode, series), expected);
});

test("channel names keep the station and fold quality labels into one badge", () => {
  assert.deepEqual(presentation({kind: "live", title: "4K: V SPORT ᵁᴴᴰ ³⁸⁴⁰ᴾ"}), {title: "V Sport", year: "", edition: "4K"});
  assert.deepEqual(presentation({kind: "live", title: "UK: BBC FOUR FHD"}), {title: "BBC Four", year: "", edition: "UK FHD"});
  assert.equal(presentation({kind: "live", title: "Café News"}).title, "Café News");
});

test("only real language and region codes are shown; provider labels stay out but still inform quality", () => {
  const cases = [
    ["TOP - The Social Reckoning (2026)", "The Social Reckoning", "2026", "", ["TOP"]],
    ["4K-TOP - The Social Reckoning (2026)", "The Social Reckoning", "2026", "", ["4K", "TOP"]],
    ["VIP - Night Shift", "Night Shift", "", "", ["VIP"]],
    ["NF - Glass Onion (2022)", "Glass Onion", "2022", "", ["NF"]],
    ["SD - Old Film (1950)", "Old Film", "1950", "", ["SD"]],
    ["4K-EN - The Crossing (2025)", "The Crossing", "2025", "EN", ["4K", "EN"]],
    ["AR-SUBS - Theeb", "Theeb", "", "AR", ["AR", "SUBS"]],
    ["4K-AR-DO - حبتين", "حبتين", "", "AR", ["4K", "AR", "DO"]],
    ["IR - All Is Lost (2013) دورافتاده - دوبله", "All Is Lost", "2013", "IR", ["IR"]],
    ["Arrival (2016) (US)", "Arrival", "2016", "US", ["US"]],
    ["UK - Line of Duty", "Line of Duty", "", "UK", ["UK"]],
    ["Plain Title", "Plain Title", "", "", []]
  ];
  for (const [title, name, year, edition, labels] of cases) {
    assert.deepEqual(presentation({kind: "movie", title}), {title: name, year, edition, labels}, title);
  }
  // Channels keep their quality badge; marketing labels go there too.
  assert.deepEqual(presentation({kind: "live", title: "TOP: SPORT 1 HD"}), {title: "Sport 1", year: "", edition: "HD"});
  assert.deepEqual(presentation({kind: "live", title: "VIP: BEIN 2"}), {title: "beIN 2", year: "", edition: ""});
});

test("category names keep their market, station initials and standalone quality sections", () => {
  for (const [raw, name] of [
    ["UK| GENERAL ᴴᴰ/ᴿᴬᵂ", "UK · General"], ["FR| NEWS | INTERNATIONAL UHD", "FR · News · International"],
    ["EN - FAMILY MOVIES", "EN · Family Movies"], ["UK| 4K", "UK · 4K"], ["UK| HEVC","UK · HEVC"], ["4K| UHD 3840P", "4K"], ["4K| RELAX UHD 3840P ☼", "4K · Relax"], ["AR| أفلام", "AR · أفلام"],
    ["Family films", "Family films"]
  ]) assert.equal(window.TVFormat.categoryName(raw), name, raw);
});

test("labels move complete technical claims out of live names and preserve station numbers", () => {
  for (const [raw, title, edition] of [
    ["UK| NEWS NETWORK +1 ᵁᴴᴰ 3840×2160 50 FPS H.265 ◉", "News Network +1", "UK 4K"],
    ["FR: CINEMA+ 60", "Cinema+ 60", "FR"], ["WWE RAW", "WWE Raw", ""],
    ["VIP: BBC FOUR ᴴᴰ/ᴿᴬᵂ", "BBC Four", "HD"], ["FR: THE CITY HD.", "The City", "FR HD"],
    ["4K: SPORT 2 UHD 3840P+ (LIVE-EVENT)", "Sport 2 (Live event)", "4K"],
    ["ARENA (FHD@50FPS) WEST", "Arena West", "FHD"], ["STATION HD NM", "Station", "HD"],
    ["CHANNEL 80S (WABC) HD", "Channel 80s (WABC)", "HD"]
  ]) assert.deepEqual(presentation({kind:"live", title:raw}), {title, year:"", edition}, raw);
});

test("catalog display titles, repeated labels, translated years and episode anchors", () => {
  for (const [raw,title,year] of [
    ["4K-EN - 3. The Crossing (2023) HEVC", "The Crossing", "2023"], ["AR - AR-SUBS - Harbor [2016]", "Harbor","2016"],
    ["SC -North Pier", "North Pier",""], ["EN - Signal (2021) إشارة", "Signal","2021"], ["EN - In the Raw", "In the Raw", ""], ["EN: Harbor (2021)", "Harbor", "2021"], ["SOS", "SOS", ""]
  ]) {
    const got = presentation({kind:"movie", title:raw});
    assert.deepEqual([got.title,got.year], [title,year],raw);
  }
  assert.equal(presentation({kind:"movie", title:"EN - The Pier", displayTitle:"The Quay", providerTitle:"EN - The Pier"}).title, "The Quay");
  for (const [title, want] of [["Harbor Lights","Harbor Lights"],["Harbor - S01E02 - Harbor","Harbor"],["Harbor 1x02","Episode 2"],["Harbor - S01E02 - Harbor Lights","Harbor Lights"],["SOS","SOS"],["S01E02 - 42","42"]])
    assert.equal(episodeName({title,number:2},"EN - Harbor (2019)"),want,title);
});

test("only colliding category names retain a readable quality qualifier", () => {
  const groups = ["UK| NEWS HD", "UK| NEWS SD", "FR| NEWS HD"].map((name, id) => ({id, name}));
  assert.deepEqual(window.TVFormat.categoryNames(groups).map(g => g.name), ["UK · News (HD)", "UK · News (SD)", "FR · News"]);
  assert.equal(groups[0].name, "UK| NEWS HD");
});

test("device-only movie and series tiles keep the known title from a bilingual listing", () => {
  for (const kind of ["movie", "series"]) {
    for (const [raw, expected] of [
      ["IR - چراغ بندر (2019)", "چراغ بندر"], ["IR - Harbor Light (2019) (IR) چراغ بندر", "Harbor Light"], ["EN - Harbor Light | چراغ بندر", "Harbor Light"],
      ["IR - چراغ بندر | Harbor Light (2019)", "Harbor Light"], ["IR - چراغ بندر|Harbor Light", "Harbor Light"],
      ["EN - Harbor Light|چراغ بندر", "Harbor Light"], ["IR - چراغ بندر – Harbor Light", "Harbor Light"],
      ["AR - باب الدار", "باب الدار"], ["AR - دبور H", "دبور H"], ["TR - Gece - Nuit", "Gece - Nuit"],
      ["AR - باب الدار | DUB", "باب الدار | DUB"]
    ]) assert.equal(presentation({kind, title: raw}).title, expected, raw);
  }
});

test("a detail refresh keeps an English listing title and a catalog title stays verbatim", () => {
  assert.equal(presentation({kind:"movie", providerTitle:"IR - چراغ بندر | Harbor Light (2019)", title:"چراغ بندر"}).title, "Harbor Light");
  assert.equal(presentation({kind:"movie", providerTitle:"IR - چراغ بندر", title:"EN - Harbor Light (2019)"}).title, "Harbor Light");
  assert.equal(presentation({kind:"movie", title:"IT - Chapter Two", displayTitle:"IT - Chapter Two"}).title, "IT - Chapter Two");
});

test("reused labels keep independent years, catalog titles and mutable tag arrays", () => {
  const item = {kind:"movie", title:"4K-EN - Harbor (2019)"};
  presentation(item).labels.push("SD");
  assert.deepEqual(presentation({...item, year:2020, displayTitle:"The Quay", providerTitle:item.title}),
    {title:"The Quay", year:2020, edition:"EN", labels:["4K","EN"]});
  assert.equal(presentation(item).year,"2019");
});

test("provider details keep a selected listing and the current catalog title after a cached refresh", () => {
  const listing = {kind:"movie", title:"IR - The Winter Bridge (2019) پل زمستانی"};
  const details = window.TVLibrary.withProviderDetails(listing, {title:"Vinterbron"});
  assert.equal(presentation(details).title, "The Winter Bridge");
  assert.equal(details.providerTitle, listing.title);
  const cached = {...details, displayTitle:"Earlier name"};
  assert.equal(presentation(window.TVLibrary.withProviderDetails({...listing,displayTitle:"New name"}, cached)).title,"New name");
  assert.equal(presentation({kind:"episode",seriesTitle:"IT - Chapter Two",seriesDisplayTitle:"IT - Chapter Two"}, "IT - Chapter Two").title, "IT - Chapter Two");
});

test("display-only dates, translated numerals and track markers keep a single work name", () => {
  for (const [raw,title,year] of [
    ["IR - Bridge 2 (2019) ۲ پل - دوبله","Bridge 2","2019"],
    ["IR - 2049 (2019) ۲۰۴۹: راه","2049","2019"],
    ["FR - Winter Lodge (2012) VOSTFR","Winter Lodge","2012"],
    ["AR - باب الضوء مدبلج","باب الضوء",""],
    ["EN - Paper.Bridge.2004.1080p.WEB-DL","Paper Bridge","2004"],
    ["TR - The Dubbed Generation","The Dubbed Generation",""],
    ["IR- Northern City\u200e (2019) شهر شمالی Z - دوبله","Northern City","2019"],
    ["IR - 1986 (2019) ۱۹۸۶","1986","2019"],
    ["IR - Lamp (2020) چراغ ( دوبله )","Lamp","2020"],
    ["EN - North Gate - (2019)","North Gate","2019"],
    ["ES-4K- Lago (2020) (Cam)","Lago","2020"],
    ["4K-FR . Le Lac (2020)","Le Lac","2020"]
  ]) {
    const result = presentation({kind:"movie",title:raw});
    assert.deepEqual([result.title,result.year],[title,year]);
  }
  assert.equal(episodeName({title:"Arc - S1E3 - The Crossing - Last",number:3},"Arc"),"The Crossing");
});

test("a localized series title can be learned from independently numbered episodes", () => {
  const series = {kind:"series", title:"4K-AR - باب الدار"};
  const episodes = [1,2].map(number => ({number,season:1,title:"The Gate - S01E0" + number}));
  const name = (rows, item = series) => window.TVLibrary.episodeSeriesName(item,[{number:1,episodes:rows}]);
  assert.equal(name(episodes),"The Gate");
  assert.equal(name(episodes,{...series,displayTitle:"The Garden"}),"");
  assert.equal(name([episodes[0]]),"");
  assert.equal(name([episodes[0],episodes[0]]),"");
  assert.equal(name([episodes[0],{...episodes[1],title:"Another Work - S01E02"}]),"");
  assert.equal(name([episodes[0],{...episodes[1],number:3}]),"");
  assert.equal(name(episodes.map(e => ({...e,title:e.title.replace("The Gate","Pilot")}))),"");
});

test("device search grouping needs matching kind, cleaned name and an explicit year", () => {
  const key = (title,kind="movie") => window.TVLibrary.deviceWorkKey({kind,title});
  assert.equal(key("IR - North Gate (2019) دروازه"),key("EN - North Gate (2019)"));
  assert.notEqual(key("EN - North Gate (1986)"),key("EN - North Gate (2019)"));
  assert.notEqual(key("EN - North Gate (2019)","series"),key("EN - North Gate (2019)"));
  assert.equal(key("EN - North Gate"),"");
  assert.equal(key("EN - North Gate (2019)","live"),"");
});
