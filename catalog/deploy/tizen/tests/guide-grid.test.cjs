const {test} = require("node:test");
const assert = require("node:assert/strict");
const {segments, lineup} = require("../app/guide-grid.js");
const {library} = require("../app/state.js");

function device() {
  const values = new Map();
  return {get length() { return values.size; }, key: n => [...values.keys()][n],
    setItem: (k,v) => values.set(k,v), getItem: k => values.get(k) ?? null, removeItem: k => values.delete(k)};
}
const station = id => ({kind:"live", id, title:"Station "+id});

test("My Channels swaps adjacent personal slots, persists numbers, and appends unique recents and visible category channels", () => {
  const disk = device(), store = library(disk, "one");
  const [a,b,c,d,e] = Array.from("abcde", station);
  store.setFavorite(a,true); store.setFavorite(b,true);
  store.setChannelNumber(a,7); store.setChannelNumber(b,12);
  store.rememberChannel(c); store.rememberChannel(a); store.hideChannel(e,true);
  const rows = () => lineup(store, [b,{...c,image:"icon.png"},d,e], x=>!store.isHidden(x));
  assert.deepEqual(rows().map(x=>[x.item.id,x.number]), [["a",7],["b",12],["c",""],["d",""]]);
  assert.equal(rows()[2].item.image,"icon.png");
  assert.equal(store.moveChannel(a,-1),false);
  assert.equal(store.moveChannel(b,-1),true);
  assert.deepEqual(library(disk,"one").numberedChannels().map(x=>[x.item.id,x.number]), [["b",7],["a",12]]);
  assert.equal(store.moveChannel(b,1),true);
  store.setFavorite(a,false);
  assert.deepEqual(rows().map(x=>x.item.id), ["b","a","c","d"]);
});

test("C23 a Guide number is unique and tunes its row: provider numbers step aside for personal ones", () => {
  const disk = device(), store = library(disk, "one");
  const [a,b] = Array.from("ab", station);
  store.setFavorite(a,true); store.setFavorite(b,true);
  store.setChannelNumber(a,1); store.setChannelNumber(b,2);
  const extra = [{...station("p2"),channelNumber:"2"}, {...station("p8"),channelNumber:"8"},
    {...station("q8"),channelNumber:8}, station("none")];
  const rows = lineup(store, extra, () => true).map(x=>[x.item.id,String(x.number)]);
  assert.deepEqual(rows, [["a","1"],["b","2"],["p2",""],["p8","8"],["q8",""],["none",""]]);
  const shown = rows.map(x=>x[1]).filter(Boolean);
  assert.equal(new Set(shown).size, shown.length, "no number appears twice");
});

test("reminders persist only programme and safe channel references, scoped to each viewer, with cancellation and expiry", t => {
  const now = 2000000;
  t.mock.method(Date,"now",()=>now);
  const disk=device(), own=library(disk,"A/source"), channel={...station("abc"), directUrl:"https://private.invalid",categoryId:"2"};
  const program={title:"Bulletin",start:now+500,end:now+1000,description:"private details"};
  assert.equal(own.setReminder(channel,program,true),true);
  assert.equal(own.setReminder(channel,program,true),true);
  assert.deepEqual(library(disk,"B/source").reminders(),[]);
  assert.deepEqual(library(disk,"A/source").reminders(),[{id:"abc",categoryId:"2",channel:"Station abc",title:"Bulletin",start:now+500,end:now+1000}]);
  assert.equal(own.setReminder({...channel,id:"https://private.invalid"},program,true),false);
  own.setReminder(channel,program,false); assert.deepEqual(own.reminders(),[]);
  own.setReminder(channel,program,true);
  Date.now.mock.mockImplementation(()=>now+1000);
  assert.deepEqual(library(disk,"A/source").reminders(),[]);
});

test("the timeline clips partial programmes and represents gaps and overlapping listings once", () => {
  const at = (start,end,title) => ({start,end,title});
  const rows=[at(-20,10,"First"),at(7,16,"Second"),at(7,10,"Duplicate"),at(22,60,"Last")];
  assert.deepEqual(segments(rows,0,30).map(c=>[c.start,c.end,c.program?.title]),
    [[0,7,"First"],[7,16,"Second"],[16,22,undefined],[22,30,"Last"]]);
  assert.deepEqual(segments([],0,30),[{start:0,end:30}]);
});

test("saved editions keep their personal numbers and hidden state after a directory split", () => {
  const disk = device(), old = library(disk, "source");
  const east = {...station("east"), directoryId:"old"}, west = {...station("west"), directoryId:"old"};
  old.setFavorite(east,true); old.setFavorite(west,true);
  old.setChannelNumber(east,8); old.setChannelNumber(west,21);
  old.hideChannel(west,true);
  const store = library(disk,"source");
  const fresh = [east,west].map(item => ({...item,directoryId:"new-" + item.id}));
  const rows = () => lineup(store,fresh,item => !store.isHidden(item)).map(row => [row.item.id,row.number]);
  assert.deepEqual(rows(),[["east",8]]);
  store.hideChannel(fresh[1],false);
  assert.deepEqual(rows(),[["east",8],["west",21]]);
});
