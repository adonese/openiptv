const {test} = require("node:test");
const assert = require("node:assert/strict");
const vm = require("node:vm");
const fs = require("node:fs");
const path = require("node:path");
const crypto = require("node:crypto").webcrypto;

function fixture() {
  const local = new Map(), calls = [], prefs = new Map();
  const storage = {get length() {return local.size;}, key:i => [...local.keys()][i],
    getItem:key => local.get(key), setItem:(key,value) => local.set(key,value), removeItem:key => local.delete(key)};
  // Drive each queue explicitly, independently of wall time or request ordering.
  const win = {crypto, setTimeout:() => 1, clearTimeout() {}, addEventListener() {}, removeEventListener() {}};
  win.window = win; win.globalThis = win;
  for (const file of ["viewing-context.js","profile-activity.js"])
    vm.runInNewContext(fs.readFileSync(path.join(__dirname,"../app",file),"utf8"),win);
  let scope = "one", offline = false;
  const session = {status:() => ({scope}), async catalog(url, req) {
    calls.push({url, ...JSON.parse(JSON.stringify(req))});
    if (offline === true || offline === req.method) throw new Error("offline");
    if (url.endsWith("/sync")) return {results:(req.body.recommendation_events || []).map(e => ({event_id:e.event_id, kind:"recommendation_event", accepted:true}))};
    assert.equal(url,"/v1/me/viewing-context");
    const pref = prefs.get(scope) || {enabled:true,generation:1};
    if (req.method === "GET") return pref;
    if (req.method === "PUT") {
      assert.equal(req.body.generation,pref.generation);
      const updated = {enabled:req.body.enabled, generation:pref.generation+1};
      prefs.set(scope,updated); return updated;
    }
    assert.equal(req.method,"POST"); assert.equal(req.body.generation,pref.generation);
    assert.equal(req.body.schema_version,1); assert.equal(req.body.client_family,"tizen");
    assert.ok(pref.enabled);
  }};
  const start = () => win.TVProfileActivity.create({session,storage,scope,providerId:"p",providerRevision:1,
    identify:item => ({...item,accountScope:scope,accountProviderId:"p",catalogId:"1:"+item.kind+":"+item.id})});
  return {start,calls,local,prefs, offline:set => {offline=set;}, select:set => {scope=set;}};
}

test("context waits for Home capability and current consent; strong sync remains independent in either offline order",async () => {
  const f=fixture(), movie={kind:"movie",id:"17"}, app=f.start(), v=app.viewing;
  await v.flush(); assert.equal(f.calls.length,0);
  assert.equal(v.visit(),null);
  v.capability(1);await v.flush();
  const link=v.visit(), open=app.details(movie,movie,false);
  v.record("details_exit","details",movie,{exit_kind:"back",dwell_bucket:"8s_plus",query:"never persist"}, {...link,interaction:open});
  f.offline("POST"); await v.flush(); f.offline(false);
  const failed=f.calls.at(-1).body.events[0];
  assert.equal(failed.interaction_event_id,open);
  assert.ok(!JSON.stringify([...f.local]).includes("never persist"));
  await app.flush();assert.equal(f.calls.at(-1).url,"/v1/me/sync");
  app.close();
  const restored=f.start();restored.viewing.capability(1);await restored.viewing.flush();
  assert.deepEqual(f.calls.at(-1).body.events,[failed]);
  const link2=restored.viewing.visit(), open2=restored.details(movie,movie,false);
  restored.viewing.record("details_exit","details",movie,{exit_kind:"play",dwell_bucket:"lt8s"},{...link2,interaction:open2});
  await restored.viewing.flush();assert.equal(f.calls.at(-1).body.events[0].interaction_event_id,open2);
  await restored.flush();assert.equal(f.calls.at(-1).body.recommendation_events[0].event_id,open2);
  restored.close();
});

test("bounded context outbox, offline opt-out, remote clear and profile switches fence delayed writes",async () => {
  const f=fixture(), app=f.start(), v=app.viewing;
  v.capability(1); await v.flush();
  const old = v.visit();
  for(let i=0;i<90;i++) v.record("search_outcome","search",null,{outcome:"zero",result_count_band:"0"},old);
  const queueKey=[...f.local.keys()].find(k=>k.endsWith("/queue"));
  assert.equal(JSON.parse(f.local.get(queueKey)).events.length,64);
  f.offline(true); v.preference(false);await v.flush();assert.equal(JSON.parse(f.local.get(queueKey)).events.length,0);
  app.close();f.offline(false);
  let other=f.start();other.viewing.capability(1);await other.viewing.flush();
  assert.deepEqual(f.prefs.get("one"),{enabled:false,generation:2});
  other.viewing.preference(true);await other.viewing.flush();
  assert.equal(other.viewing.record("search_outcome","search",null,{outcome:"zero",result_count_band:"0"},old),false);
  const fresh=other.viewing.visit();other.viewing.record("search_outcome","search",null,{outcome:"zero",result_count_band:"0"},fresh);
  f.prefs.set("one",{enabled:true,generation:4});await other.viewing.flush();
  assert.equal(JSON.parse(f.local.get(queueKey)).events.length,0);
  f.select("two");await other.viewing.flush();assert.equal(other.viewing.visit(),null);
  assert.equal(f.calls.filter(c=>c.method==="POST").length,0);other.close();
});

test("watch attempts use advancing frames, preserve strong IDs, and separate live preview from full screen",async () => {
  const f=fixture(), app=f.start(), v=app.viewing;
  v.capability(1);await v.flush();const link=v.visit();
  const ep={kind:"episode",id:"20",seriesId:"3"};
  const first=app.playback(ep,null,{link,startKind:"resume"});first.frame(0,0,1800);first.frame(1000,1,1800);first.stall();first.idle(true);first.finish("exit",50,1800);
  const second=app.playback({...ep,id:"21"},null,{link,previous:{kind:"manual_next",session:first.link.session,mediaId:first.mediaId},startKind:"next"});
  for (let n=0;n<=30;n++) second.frame(n*1000,n,1800);
  second.finish("ended",1800,1800);second.finish("exit",1800,1800);
  const live=app.playback({kind:"live",id:"50"},null,{surface:"guide_preview"});
  live.frame(0,0);live.frame(1000,1);live.segment("expand","live_full");live.frame(2000,2);live.frame(3000,3);live.finish("exit",3,0,undefined,"zap");
  await v.flush();const events=f.calls.at(-1).body.events;
  assert.deepEqual(events.map(e=>e.event_type),["attempt_end","episode_transition","attempt_end","live_segment_end","live_segment_end"]);
  assert.equal(events[0].engaged_ms,1000);assert.equal(events[0].did_seek,true);assert.equal(events[0].had_stall,true);
  assert.equal(events[0].session_id,events[1].previous_session_id);assert.equal(events[1].session_id,events[2].session_id);
  assert.equal(events[1].journey_id,link.journey);
  assert.deepEqual(events.slice(-2).map(e=>[e.surface,e.exit_kind,e.segment_ordinal]),[["guide_preview","expand",0],["live_full","zap",1]]);
  app.close();
});
