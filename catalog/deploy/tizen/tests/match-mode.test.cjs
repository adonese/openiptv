const {test} = require("node:test");
const assert = require("node:assert/strict");
const {create} = require("../app/match-mode.js");

const flush = () => new Promise(resolve => setImmediate(resolve));
function fixture(id, channel, homeTeam, awayTeam) {
  return {key:"fixture/" + id, fixtureId:id, homeTeam, awayTeam, title:homeTeam + " v " + awayTeam,
    status:"LIVE", homeScore:0, awayScore:0,
    channels:[{channel_remote_id:channel, channel_id:"1:live:" + channel, name:"Arena " + channel}]};
}
const game = fixture("cup", "1", "Newcastle", "Arsenal");
const other = fixture("league", "2", "Rovers", "City");
function harness(t, explicit = game) {
  let now = 10000000, id = 0;
  t.mock.method(Date, "now", () => now);
  const timers = new Map(), calls = [];
  const win = {setTimeout(fn, ms) { timers.set(++id, {at:now + ms, fn}); return id; }, clearTimeout(id) { timers.delete(id); }};
  const data = {event:explicit, schedule:[game, other], programme:"News", alerts:true, interested:["2"], current:true,
    detail:{fixture_id:"cup", status:"LIVE", match_clock:"60′", home_score:0, away_score:0,
      home:{code:"NEW"}, away:{code:"ARS"}, events:[]}};
  const feed = {isCurrent:() => data.current, match:async id => {
    calls.push(["match", id, now]); if (data.error) throw Error("unavailable"); return data.read ? data.read() : data.detail;
  }, sportsChannel:async link => data.locked ? null : {kind:"live", id:link.channel_remote_id}};
  const limits = {lastOffer:-Infinity}, switches = [];
  const options = {win, feed, item:{kind:"live", id:"1"}, event:explicit, limits,
    schedule:async () => { calls.push(["schedule"]); return data.schedule; }, programme:async () => data.programme,
    allowed:() => !data.busy, switchChannel:(ch, row) => { switches.push([ch.id,row.key]); return true; },
    interests:() => new Set(data.interested), alerts:() => data.alerts, render:(...lines) => { data.lines = lines; }};
  const mode = create(options);
  async function advance(ms) {
    const end = now + ms;
    for (;;) {
      const next = [...timers.entries()].sort((a,b) => a[1].at-b[1].at)[0];
      if (!next || next[1].at > end) break;
      now = next[1].at; timers.delete(next[0]); next[1].fn(); await flush();
    }
    now = end;
  }
  return {data, mode, advance, calls, switches, timers, limits, options};
}

test("fixture scores poll every minute; goal and card notices expire, and full time stops both clocks", async t => {
  const {data, mode, advance, calls, timers} = harness(t);
  mode.setActive(true); await flush();
  assert.deepEqual(data.lines, ["NEW 0–0 ARS · 60′","","",""]);
  Object.assign(data.detail, {home_score:1, match_clock:"63′", events:[
    {type:"GOAL", player:"A. Striker", team:"home", minute:62}, {type:"RED_CARD", player:"B. Defender", minute:63}]});
  await advance(59999); assert.equal(calls.filter(c => c[0] === "match").length, 1);
  await advance(1);
  assert.deepEqual(data.lines, ["NEW 1–0 ARS · 63′","Goal · A. Striker · 62′","Red card · B. Defender · 63′",""]);
  await advance(5999); assert.ok(data.lines[1]); await advance(1); assert.equal(data.lines[2], "");
  data.detail.status = "FINISHED"; data.detail.match_clock = "FT";
  await advance(54000); assert.equal(data.lines[0], "NEW 1–0 ARS · FT"); assert.equal(data.lines[1], "");
  await advance(300000); assert.equal(calls.filter(c => c[0] === "match").length, 3);
  assert.equal(timers.size, 0);
});

test("auto selection requires the live fixture, its verified channel and a matching current EPG title", async t => {
  const {data, mode, advance, calls} = harness(t, null);
  data.schedule = [game, {...game, fixtureId:"wrong", channels:other.channels}];
  mode.setActive(true); await flush(); assert.equal(data.lines[0], "");
  data.programme = "Arsenal highlights"; await advance(60000); assert.equal(data.lines[0], "");
  data.programme = "Cup: Newcastle vs Arsenal"; await advance(60000);
  assert.equal(data.lines[0], "NEW 0–0 ARS · 60′"); assert.deepEqual(calls.filter(c => c[0] === "match").map(c => c[1]), ["cup"]);
  data.programme = "Late news"; await advance(60000); assert.equal(data.lines[0], "");
  mode.stop();
});

test("pause discards a late score; retry backs off and a resumed match starts with a fresh score baseline", async t => {
  const {data, mode, calls, advance, timers} = harness(t);
  let settle;
  data.alerts = false; data.read = () => new Promise(resolve => { settle = resolve; });
  mode.setActive(true); await flush(); mode.setActive(false);
  settle(data.detail); await flush(); await advance(600000);
  assert.deepEqual(data.lines, ["","","",""]); assert.equal(timers.size, 0); assert.equal(calls.length, 1);
  delete data.read; data.error = true; mode.setActive(true); await flush();
  await advance(119999); assert.equal(calls.length, 2);
  data.error = false; data.detail.home_score = 2; await advance(1);
  assert.equal(calls.length, 3); assert.equal(data.lines[1], ""); assert.match(data.lines[0], /2–0/);
  await advance(60000); assert.equal(calls.length, 4); mode.stop();
});

test("only watched or favourite linked matches offer OK for five seconds and enforce the across-tune limit", async t => {
  const {data, mode, advance, switches, limits} = harness(t);
  let score = 0;
  const goal = () => { data.schedule = [game, {...other, awayScore:++score}]; };
  mode.setActive(true); await flush();
  goal(); await advance(60000); assert.match(data.lines[3], /Goal on Arena 2: Rovers 0–1 City · OK to switch/);
  await advance(4999); assert.ok(data.lines[3]); await advance(1); assert.equal(mode.accept(), false);
  // A different tune can have a newer schedule before the previous alert's cooldown expires.
  limits.lastOffer = Date.now();
  goal(); await advance(55000); assert.equal(data.lines[3], "");
  goal(); await advance(60000); assert.ok(data.lines[3]); assert.equal(mode.accept(), true);
  assert.deepEqual(switches, [["2","fixture/league"]]); assert.equal(mode.accept(), false);
  data.locked = true; goal(); await advance(60000); assert.equal(data.lines[3], "");
  data.locked = false; data.interested = []; goal(); await advance(60000); assert.equal(data.lines[3], "");
  data.interested = ["2"]; goal(); await advance(60000); assert.equal(data.lines[3], "", "re-baseline after a new favourite");
  data.alerts = false; goal(); await advance(60000); assert.equal(data.lines[3], "");
  mode.stop();
});
