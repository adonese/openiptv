const {test} = require("node:test");
require("./fixtures/services.js");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const vm = require("node:vm");
const {shape, create} = require("../app/smart-hub.js");
const {parseControl, appControls} = require("../app/remote-commands.js");

const key = "openiptv.tv.preview.v1";
const movie = (id, title) => ({kind:"movie", id, catalogId:"1:movie:" + id, title,
  image:"https://image.tmdb.org/t/p/original/fixturePoster.jpg", directUrl:"https://private.invalid/pw/movie.m3u8",
  accountScope:"account-secret", accountProviderId:"provider-secret", recommendation:{delivery_id:"delivery-secret"}});
const sections = id => [{id:"for_you", items:[movie(id,"Pick " + id)]}];
const tick = () => new Promise(ok => setImmediate(ok));
const control = tile => ({operation:"http://samsung.com/appcontrol/operation/eden_resume",
  data:[{key:"PAYLOAD",value:[JSON.stringify({values:tile.action_data})]}]});
function feed(scope) {
  return {scope, providerId:"private-provider", providerRevision:1, isCurrent:()=>true,
    onHomeChanged(fn) { this.push = fn; }};
}
function memory() {
  const m = new Map();
  return {getItem:k=>m.get(k),setItem:(k,v)=>m.set(k,v)};
}

test("personal sections carry only safe artwork, labels and a local snapshot position", () => {
  const episode = {...movie("private-episode","Pilot"),kind:"episode",catalogId:"1:episode:private-episode",
    seriesId:"private-series",seriesTitle:"The Coast",season:1,number:2,image:"https://p.invalid/user/pw/a.jpg"};
  const bad = {...movie("private-movie","Harbor"),image:"https://image.tmdb.org/t/p/w500/hash.jpg?token=secret"};
  const result = shape([{id:"other",items:[movie("other","Lower rank")]}, {id:"for_you",items:[episode,bad,
    {...bad,id:"x",catalogId:"1:movie:x",title:"https://bad.invalid/private"},...Array.from({length:20},(_,i)=>movie(String(i),"Film"))]},
    {id:"CONTINUATION",continuation:true,items:[episode]}], 42);
  const json = JSON.stringify(result.data), [resume,picks] = result.data.sections;
  assert.deepEqual([resume.title,resume.tiles.length,picks.title,picks.tiles.length],["Continue watching",1,"For you",6]);
  assert.deepEqual(resume.tiles[0],{title:"The Coast",subtitle:"S1 · E2",image_url:"https://watch.example.invalid/static/og.png",
    image_ratio:"16by9",is_playable:true,action_data:'{"v":1,"action":"resume","edition":42,"slot":0}'});
  assert.equal(picks.tiles[0].title,"Harbor");
  assert.equal(picks.tiles[0].image_url,"https://watch.example.invalid/static/og.png");
  assert.equal(picks.tiles[1].image_url,"https://image.tmdb.org/t/p/w780/fixturePoster.jpg");
  assert.doesNotMatch(json,/1:(movie|episode|series):|private|token|secret|\.m3u8|accountScope|delivery_id/);
  assert.deepEqual(parseControl(control(resume.tiles[0])),{type:"play",edition:42,slot:0});
  assert.deepEqual(result.routes[0],{type:"play", media_id:"1:episode:private-episode",parent_series_id:"1:series:private-series"});
});

test("publish coalesces changes, flushes on close, revokes old slots and binds a cold link to its saved viewer", async () => {
  const storage = memory(), calls = [], a=feed("alpha"), b=feed("beta");
  const hub = create(storage, async data => calls.push(data), () => 10000000);
  hub.bind(a); a.push(sections("first")); await tick();
  const cmd = parseControl(control(calls.at(-1).sections[0].tiles[0]));
  const state = {signedIn:true,scope:a.scope,providers:[{id:a.providerId,revision:1}]};
  assert.ok(hub.owns(cmd,state)); assert.equal(hub.owns(cmd,{...state,scope:"beta"}),false);
  assert.equal(hub.resolve(cmd,a).media_id,"1:movie:first");
  assert.equal(hub.resolve({...cmd,type:"play"},a),null);
  const cold = create(storage, async () => {});
  assert.ok(cold.owns(cmd,state)); assert.equal(cold.resolve(cmd,b),null);
  a.push(sections("middle")); a.push(sections("latest")); await tick();
  assert.equal(calls.length,2); hub.closePage(); await tick();
  assert.equal(calls.at(-1).sections[0].tiles[0].title,"Pick latest");
  assert.equal(hub.resolve(cmd,a).media_id,"1:movie:first");
  hub.closePage(); a.push(sections("latest")); await tick(); assert.equal(calls.length,3);
  const stale = a.push;
  hub.viewer({...state,scope:b.scope}); hub.bind(b); stale(sections("from-old-viewer")); b.push(sections("new")); await tick();
  assert.deepEqual(calls.at(-2), {sections:[]}); assert.equal(calls.at(-1).sections[0].tiles[0].title,"Pick new");
  hub.viewer({signedIn:false,scope:null}); await tick();
  assert.deepEqual(calls.at(-1),{sections:[]}); assert.doesNotMatch(storage.getItem(key), /alpha|beta|Pick |1:movie/);
});

test("the last acknowledged route survives failed and pending replacements, cold launch and clock reuse", async t => {
  t.mock.timers.enable({apis:["setTimeout","Date"],now:10000000});
  t.mock.method(console,"warn",()=>{});
  const storage=memory(), a=feed("a"), calls=[];
  const state={scope:"a",signedIn:true,providers:[{id:a.providerId,revision:1}]};
  let pending=false, accept, reject;
  const hub=create(storage,data=>{
    calls.push(data);
    return pending && data.sections.length ? new Promise((ok,fail)=>{accept=ok;reject=fail;}) : Promise.resolve();
  });
  const latest=()=>parseControl(control(calls.at(-1).sections[0].tiles[0]));
  hub.bind(a); a.push(sections("one")); await tick(); const one=latest();
  pending=true; a.push(sections("two")); hub.closePage(); await tick(); const two=latest();
  const cold=()=>create(storage,async()=>{});
  assert.ok(cold().owns(one,state)); assert.equal(hub.resolve(two,a).media_id,"1:movie:two");
  reject(); await tick(); a.push(sections("three")); hub.closePage();
  t.mock.timers.tick(30000); await tick(); const three=latest();
  assert.equal(cold().resolve(one,a).media_id,"1:movie:one"); assert.ok(cold().owns(three,state));
  assert.equal(hub.resolve(two,a),null); accept(); await tick();
  a.push(sections("four")); hub.closePage(); await tick();
  assert.equal(hub.resolve(one,a),null); assert.ok(cold().owns(three,state));
  hub.viewer({...state,scope:"new"}); assert.equal(cold().owns(three,state),false);
  accept(); await tick(); assert.equal(cold().resolve(three,a),null);
});

test("a failed publisher backs off to one try per interval and logs once per outage", async t => {
  t.mock.timers.enable({apis:["setTimeout","Date"],now:10000000});
  const warning=t.mock.method(console,"warn",()=>{}), calls=[], a=feed("a");
  let fail=true;
  const hub=create(memory(),async data=>{calls.push(Date.now()); if (data.sections.length && fail) throw Error();});
  hub.bind(a); a.push(sections("one")); await tick();
  const state={scope:"a",signedIn:true,providers:[{id:a.providerId,revision:1}]};
  for (const delay of [30000,120000,600000,900000,900000]) {
    const n=calls.length;
    hub.refresh(state); hub.closePage(); t.mock.timers.tick(delay-1); await tick(); assert.equal(calls.length,n);
    t.mock.timers.tick(1); await tick(); assert.equal(calls.length,n+1);
  }
  assert.equal(warning.mock.callCount(),1);
  fail=false; t.mock.timers.tick(900000); await tick();
  fail=true; hub.refresh(state); await tick(); assert.equal(warning.mock.callCount(),2);
  const n=calls.length; t.mock.timers.tick(30000); await tick(); assert.equal(calls.length,n+1);
  hub.viewer({scope:null,signedIn:false}); await tick();
  assert.equal(calls.length,n+2,"privacy clearing bypasses backoff");
});

test("sign-out during an outstanding service write sends a clear and discards queued changes", async () => {
  const storage=memory(), a=feed("a"), calls=[];
  let finish;
  const hub=create(storage,data=>{
    calls.push(data);
    return data.sections.length ? new Promise(ok=>{finish=ok;}) : Promise.resolve();
  });
  hub.bind(a); a.push(sections("one")); await tick(); a.push(sections("two"));
  hub.viewer({signedIn:false,scope:null});
  assert.doesNotMatch(storage.getItem(key), /Pick |1:movie/);
  assert.deepEqual(calls.at(-1),{sections:[]});
  finish(); await tick();
  assert.deepEqual(calls.at(-1),{sections:[]}); assert.equal(calls.length,3);
});

test("reads Home off-route, publishes the latest change at 15 minutes and flushes an invalidation on close", async t => {
  t.mock.timers.enable({apis:["setTimeout","Date"],now:10000000});
  const calls=[], a=feed("a");
  let reads=0, title="first";
  a.onHomeChanged=function (fn,invalidated) { this.push=fn; this.invalidate=invalidated; };
  a.home=async () => { reads++; a.push(sections(title)); };
  const hub=create(memory(),async data=>calls.push(data));
  hub.bind(a); await tick();
  t.mock.timers.tick(100); await tick();
  assert.equal(reads,1);
  assert.equal(calls.at(-1).sections[0].tiles[0].title,"Pick first");
  a.push(sections("next")); a.push(sections("last"));
  t.mock.timers.tick(899999); await tick(); assert.equal(calls.length,2);
  t.mock.timers.tick(1); await tick();
  assert.equal(calls.at(-1).sections[0].tiles[0].title,"Pick last");
  title="on-close"; a.invalidate(); hub.closePage(); await tick();
  assert.equal(reads,2); assert.equal(calls.at(-1).sections[0].tiles[0].title,"Pick on-close");
});

test("a launch or resume restores the saved viewer row without advancing the feed refresh window", async t => {
  t.mock.timers.enable({apis:["setTimeout","Date"],now:10000000});
  const storage=memory(), calls=[], a=feed("alpha");
  const state={signedIn:true,scope:a.scope,providers:[{id:a.providerId,revision:a.providerRevision}]};
  const make=()=>create(storage, async data=>calls.push(data));
  const first=make(); first.bind(a); a.push(sections("first")); await tick();
  const cold=make(); cold.refresh({...state,scope:"another"}); await tick();
  assert.equal(calls.length,2);
  cold.refresh(state); await tick(); cold.bind(a); a.push(sections("pending"));
  t.mock.timers.tick(60000); cold.refresh(state); await tick();
  assert.deepEqual(calls.slice(1).map(x=>x.sections[0].tiles[0].title),Array(3).fill("Pick first"));
  t.mock.timers.tick(840000); await tick();
  assert.equal(calls.at(-1).sections[0].tiles[0].title,"Pick pending");
  cold.viewer({...state,providers:[]}); await tick();
  assert.deepEqual(calls.at(-1),{sections:[]});
});

test("a fresh service process reapplies its private snapshot and sign-out removes it before the next wake", () => {
  const vault = new Map(), writes = [], empty = '{"sections":[]}', data = JSON.stringify(shape(sections("one"),1).data);
  let request, callback, exited=0, replied=0, failed=0, storageDown=false;
  const app={getRequestedAppControl:()=>request,exit:()=>exited++};
  const files={
    readFileSync:file=>vault.get(file) ?? missing(),
    unlinkSync(file) { if (!vault.delete(file)) missing(); },
    writeFileSync(file,value) { if (storageDown) throw Error("full"); vault.set(file,value); },
    renameSync(from,to) { vault.set(to,vault.get(from)); vault.delete(from); }
  };
  function missing() { throw Object.assign(Error("missing"),{code:"ENOENT"}); }
  function launch() {
    const env={module:{exports:{}},require:name=>{assert.equal(name,"fs"); return files;},
      tizen:{filesystem:{toURI:name=>{assert.equal(name,"wgt-private"); return "file:///package/data/";}},
        application:{getCurrentApplication:()=>app},ApplicationControlData:class {}},
      webapis:{preview:{setPreviewData:(data,ok)=>{writes.push(data); callback=ok;}}}};
    vm.runInNewContext(fs.readFileSync(require.resolve("../app/service/preview.js"),"utf8"),env);
    env.module.exports.onRequest();
  }
  const replace = (value,caller="OpenTVDev1.Web") => ({callerAppId:caller,
    appControl:{operation:"http://tizen.org/appcontrol/operation/pick",data:[{key:"preview",value:[value]}]},
    replyResult:()=>replied++,replyFailure:()=>failed++});
  request=replace(data,"elsewhere"); launch(); assert.deepEqual(writes,[]); assert.equal(exited,1);
  request=replace(data); launch(); assert.equal(exited,1); callback(); assert.equal(replied,1);
  request={appControl:{operation:"http://tizen.org/appcontrol/operation/default"}}; launch(); callback();
  assert.deepEqual(writes,[data,data]); assert.equal(vault.size,1);
  vault.set("/package/data/launcher-preview.json.tmp",data); // interrupted atomic replacement
  request=replace(empty); launch(); assert.equal(vault.size,0); callback();
  request=null; launch(); callback(); assert.deepEqual(writes.slice(-2),[empty,empty]);
  storageDown=true; request=replace(data); launch(); callback();
  assert.equal(writes.at(-1),empty); assert.equal(failed,1);
});

test("QN85D warm visibility delivery, an ordinary icon return and paired events", async () => {
  const win=new EventTarget(), doc=new EventTarget(), received=[];
  win.document=doc;
  let request={callerAppId:"launcher",appControl:{operation:"default"}};
  win.tizen={application:{getCurrentApplication:()=>({getRequestedAppControl:()=>request})}};
  const receiver={receive:c=>received.push(c)};
  appControls(win,()=>receiver);
  function visible(value) { doc.hidden=!value; doc.dispatchEvent(new Event("visibilitychange")); }
  async function settled() { await new Promise(ok=>setTimeout(ok,125)); }
  visible(false); request.appControl=control({action_data:'{"v":1,"action":"continue"}'}); visible(true); await settled();
  assert.equal(received.length,1);
  visible(false); win.dispatchEvent(new Event("appcontrol")); visible(true); await settled();
  assert.equal(received.length,2);
  visible(false); visible(true); win.dispatchEvent(new Event("appcontrol")); await settled();
  assert.equal(received.length,3);
  visible(false); request.appControl={operation:"default"}; visible(true); await settled();
  assert.deepEqual(received,[{type:"continue"},{type:"continue"},{type:"continue"}]);
});
