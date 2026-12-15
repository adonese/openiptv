const {test} = require("node:test");
const assert = require("node:assert/strict");
const {parseControl, appControls, create} = require("../app/remote-commands.js");
const {voice} = require("../app/platform.js");
const {tvStyle, preferences} = require("../app/subtitles.js");
const {readFileSync} = require("node:fs");
const {runInNewContext} = require("node:vm");
const path = require("node:path");

const eden = "http://samsung.com/appcontrol/operation/eden_resume";
const search = "http://tizen.org/appcontrol/operation/search";
const text = "http://tizen.org/appcontrol/data/text";
const request = (operation, key, val) => ({operation, data:[{key, value:[val]}]});
const tile = data => request(eden, "PAYLOAD", JSON.stringify({values:JSON.stringify(data)}));

test("app controls accept canonical IDs and forward only scoped fields", () => {
  const episode = {v:1, action:"resume", kind:"episode", id:"1:episode:22", parent_series_id:"1:series:s"};
  assert.deepEqual(parseControl(tile({...episode, position_ms:75000, viewer_profile_id:"other", url:"https://example.invalid"})),
    {type:"play", media_id:episode.id, parent_series_id:episode.parent_series_id});
  assert.deepEqual(parseControl(request(search,text,"  أخبار  ")), {type:"search", query:"أخبار"});
  assert.deepEqual(parseControl(tile({v:1, action:"continue"})), {type:"continue"});
  for (const control of [tile({...episode, v:2}), tile({...episode, kind:"movie"}), tile({...episode, id:"1:episode:re/dir"}),
    tile({...episode, parent_series_id:"1:movie:1"}), tile({...episode, action:"play"}), tile({...episode, action:"navigate"}), request(eden,"PAYLOAD","bad"),
    request(search,text,"A".repeat(161)), request(search,text," "), request("default",text,"abc"),
    {operation:search,data:[{key:text,value:["first","second"]}]},
    {operation:search,data:[{key:text,value:["one"]},{key:text,value:["two"]}]}]) assert.equal(parseControl(control), null);
});

test("fixture sender delivers the same public envelopes that the widget parses", () => {
  const buttons = Array.from({length:4}, () => ({focus(){}})), sent = [];
  const document = {querySelectorAll:() => buttons, getElementById:() => ({}), addEventListener(){}};
  class ApplicationControlData { constructor(key, value) { Object.assign(this,{key,value}); } }
  class ApplicationControl { constructor(operation, uri, mime, category, data) { Object.assign(this,{operation,data}); } }
  const tizen = {ApplicationControlData, ApplicationControl, application:{launchAppControl(control, app, ok) {
    assert.equal(app,"OpenTVDev1.Web"); sent.push(parseControl(control)); ok();
  }}};
  runInNewContext(readFileSync(path.join(__dirname,"fixtures/app-control-sender/sender.js"),"utf8"), {document,tizen});
  for (const button of buttons) button.onclick();
  assert.deepEqual(sent,[{type:"search",query:"fixture news"}, {type:"continue"}, {type:"details",media_id:"1:movie:batch8-missing-fixture"}, null]);
});

test("a cold app control waits for binding, accepts deliberate repeats and drops stale hidden deliveries", () => {
  const win = new EventTarget(), log = [];
  const source = name => ({receive:cmd => log.push([name,cmd.query])});
  let receiver, current = request(search,text,"first");
  win.document = {hidden:false};
  win.tizen = {application:{getCurrentApplication:() => ({getRequestedAppControl:() => ({appControl:current})})}};
  const controls = appControls(win, () => receiver);
  assert.equal(controls.pending(),true);
  receiver = source("main"); controls.flush(); controls.flush();
  win.dispatchEvent(new Event("appcontrol"));
  win.document.hidden = true;
  current = request(search,text,"stale");
  win.dispatchEvent(new Event("appcontrol"));
  receiver = source("next"); win.document.hidden = false; controls.flush();
  win.document.hidden = true;
  current = request(search,text,"superseded");
  win.dispatchEvent(new Event("appcontrol"));
  current = tile({v:1, action:"resume"});
  win.dispatchEvent(new Event("appcontrol"));
  win.document.hidden = false; controls.flush();
  assert.deepEqual(log,[["main","first"],["main","first"]]);
});

test("Smart Hub resolves the episode and its viewer checkpoint and passes the ordered queue to Details playback", async () => {
  const doc = new EventTarget(), win = new EventTarget(), paths = [];
  doc.defaultView = win;
  const root = {ownerDocument:doc, classList:{contains:() => false}, querySelector:() => ({click:() => plays++,focus(){}})};
  let plays = 0, details, invalid = false, locked = false;
  const feed = {scope:"scope", providerId:"source", identify:i => i, episodes:async (series,playable) => {
    assert.equal(series.id,"series"); assert.equal(playable,true);
    return new Map([["second",{id:"second",season:2,number:1}],["first",{id:"first",season:1,number:2}]]);
  }};
  const session = {status:() => ({signedIn:true,scope:"scope",profileId:"main"}), async catalog(path, options) {
    assert.equal(options.scope,"scope"); assert.equal(options.providerId,"source"); paths.push(decodeURIComponent(path));
    if (decodeURIComponent(path) === "/v1/media/1:series:series") return {id:"1:series:series",provider_id:1,type:"SERIES",locked};
    if (path.startsWith("/v1/me/progress/")) return {media_id:"1:episode:first",media_type:"EPISODE",parent_series_id:"1:series:series",
      position_ms:41000, duration_ms:90000, played_at:"2026-11-26T00:00:00Z"};
    return {id:"1:episode:first", provider_id:1, series_id:invalid ? "1:series:other" : "1:series:series", series_remote_id:"series", name:"First"};
  }};
  const notices = [], routes = [];
  const receiver = create({session,feed,storage:{getItem:() => null},libraryRoot:root,library:{open:route=>routes.push(route),showDetails:(...args) => { details=args; }},
    player:{isOpen:() => false},reveal(){},notice:x=>notices.push(x)});
  const cmd = {type:"play",media_id:"1:episode:first",parent_series_id:"1:series:series"};
  await receiver.receive(cmd);
  assert.deepEqual(paths,["/v1/media/1:series:series","/v1/media/1:series:series/episodes/1:episode:first","/v1/me/progress/1:episode:first"]);
  assert.equal(details[0].accountProgress.position,41);
  assert.deepEqual(details[1].map(i=>i.id),["first","second"]); assert.equal(plays,1);
  invalid = true; await receiver.receive(cmd);
  assert.equal(plays,1); assert.deepEqual(notices,["This title is unavailable."]);
  locked = true; paths.length = 0; await receiver.receive(cmd);
  assert.deepEqual(paths,["/v1/media/1:series:series"]); assert.equal(plays,1);
  assert.deepEqual(routes, ["home","home"]);
  receiver.close();
});

test("signed-out Smart Hub tiles return to Home without reading the catalog", async () => {
  const doc = new EventTarget(), routes = [];
  doc.defaultView = new EventTarget();
  const receiver = create({session:{status:()=>({signedIn:false})},storage:{getItem:()=>null},
    libraryRoot:{ownerDocument:doc}, library:{open:route=>routes.push(route)}, player:{isOpen:()=>false}, reveal(){}, notice(){}});
  for (const command of [{type:"continue"}, {type:"details",media_id:"1:movie:40"}]) await receiver.receive(command);
  assert.deepEqual(routes, ["home","home"]);
  receiver.close();
});

test("Bixby resolves ordinals and aliases, rejects ambiguity, changed bindings and stale views", () => {
  let cb, state = "List", rows, clicked = [];
  const make = (key,title,group,focused=false) => ({key,title,aliases:[key],group,focused,view:2,binding:key,
    x:1,y:1,node:{focus(){},click:() => clicked.push(key)}});
  const api = {setCallback:fn=>cb=fn,listen(){},buildVoiceInteractionContentContextItem:(...a)=>a,buildVoiceInteractionContentContextResponse:x=>x};
  const listener = voice(api,{state:()=>state, items:()=>rows, playback:command=>command==="play"});
  rows = [make("a","Duplicate","A"), make("b","Middle","B",true), make("c","Duplicate","B")];
  assert.equal(cb.onrequestcontentcontext().length,3);
  assert.equal(cb.ontitleselection("Duplicate"),true);
  assert.equal(cb.onselection(0),true); assert.equal(cb.onselection(1),true); assert.equal(cb.onselection(-1),true);
  assert.equal(cb.ontitleselection(" A "),true); assert.deepEqual(clicked,["c","b","a","c","a"]);
  rows[1].focused=false; assert.equal(cb.ontitleselection("Duplicate"),false);
  cb.onrequestcontentcontext(); rows[0].binding="other"; assert.equal(cb.onselection(1),false);
  cb.onrequestcontentcontext(); rows[0].view++; assert.equal(cb.onselection(1),false);
  cb.onrequestcontentcontext(); listener.invalidate(); assert.equal(cb.onselection(1),false);
  state="None"; assert.deepEqual(cb.onrequestcontentcontext(),[]); assert.equal(cb.onselection(1),false);
  assert.equal(cb.onupdatestate(),"None"); assert.equal(cb.onplay(),true); assert.equal(cb.onpause(),false);
  assert.equal(voice({setCallback(){throw new Error("Unsupported");}},{}),null);
  voice({setCallback:fn=>cb=fn,listen(){}},{state:()=>"Home",items:()=>rows});
  assert.equal(typeof cb.ontitleselection,"undefined"); assert.equal(cb.onselection(-1),true);
  const older = {...api,setCallback(fn) {
    if (fn.ontitleselection) throw new DOMException("Unsupported callback","NotSupportedError");
    cb = fn;
  }};
  assert.ok(voice(older,{state:()=>"List",items:()=>rows}));
  assert.equal(typeof cb.ontitleselection,"undefined"); assert.ok(cb.onselection(0)===false);
});

test("TV caption palette supports size, opacity and edges and viewer styles override per field", () => {
  const values = {FONT_SIZE:"CAPTION_SIZE_EXTRA_LARGE", FONT_COLOR:"CAPTION_COLOR_YELLOW", FONT_OPACITY:"CAPTION_OPACITY_TRANSLUCENT",
    BG_OPACITY:"CAPTION_OPACITY_TRANSPARENT", EDGE_TYPE:"CAPTION_EDGE_DROP_SHADOWED", EDGE_COLOR:"CAPTION_COLOR_BLUE"};
  const style = tvStyle({getCaptionValue:key=>values[key.slice(8,-4)]});
  assert.deepEqual(style,{size:"xl", foreground:"rgba(255,255,0,0.5)",fill:"rgba(0,0,0,0)",edge:".07em .07em 0 rgb(0,0,255)"});
  assert.deepEqual(tvStyle({getCaptionValue(){throw Error();}}),{size:"m",foreground:"",fill:"",edge:""});
  const rows = new Map();
  const storage = {getItem:k=>rows.get(k),setItem:(k,v)=>rows.set(k,v)};
  const prefs = preferences(storage,"main");
  prefs.setStyle({size:"m"}); prefs.setStyle({position:"raised"});
  assert.deepEqual(preferences(storage,"main").styleOverrides(),["size","position"]);
  assert.deepEqual(preferences(storage,"guest").styleOverrides(),[]);
  prefs.followTVStyle(); assert.deepEqual(preferences(storage,"main").styleOverrides(),[]);
});
