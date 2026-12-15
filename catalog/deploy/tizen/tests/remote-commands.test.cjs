"use strict";
const assert = require("node:assert/strict");
const test = require("node:test");
const {create} = require("../app/remote-commands.js");

const waitFor = async predicate => {
  for (let i = 0; i < 100 && !predicate(); i++) await new Promise(resolve => setTimeout(resolve, 5));
  assert.ok(predicate());
};

test("hide, resume and sign-out fence late polls and keep a single request in flight", async t => {
  const win = new EventTarget(), doc = Object.assign(new EventTarget(), {defaultView:win, hidden:false});
  const storage = new Map([["openiptv.tv.installation.v1", JSON.stringify("tv-123")]]);
  const polls = [], registrations = [];
  let scope = "active", pending = 0, peak = 0, actions = 0;
  const session = {
    status: () => ({signedIn:!!scope, scope, profileId:"default"}),
    async catalog(path, options) {
      assert.equal(options.scope, "active");
      assert.equal(options.providerId, "source");
      peak = Math.max(peak, ++pending);
      try {
        if (options.method === "PUT") { registrations.push(options.body.session_id); return; }
        assert.equal(path, "/v1/me/devices/tv-123/commands?wait=15");
        // Model a transport that resolves late even after being cancelled.
        return await new Promise(resolve => polls.push({signal:options.signal, resolve}));
      } finally { pending--; }
    }
  };
  const remote = create({session, feed:{scope,providerId:"source"}, libraryRoot:{ownerDocument:doc},
    storage:{getItem:k=>storage.get(k), setItem:(k,v)=>storage.set(k,v)},
    reveal() { actions++; }, search() { actions++; }});
  t.after(() => remote.close());
  await waitFor(() => polls.length === 1);
  doc.hidden = true; doc.dispatchEvent(new Event("visibilitychange"));
  assert.ok(polls[0].signal.aborted);
  doc.hidden = false; doc.dispatchEvent(new Event("visibilitychange"));
  const late = {id:"0".repeat(32), viewer_profile_id:"default", expires_at:new Date(Date.now() + 60000).toISOString(),
    type:"search", query:"stale"};
  polls[0].resolve(late);
  await waitFor(() => polls.length === 2);
  assert.equal(actions, 0);
  assert.equal(peak, 1);
  assert.equal(registrations.length, 2);
  assert.equal(registrations[0], registrations[1]);
  scope = null; remote.close();
  assert.ok(polls[1].signal.aborted);
  polls[1].resolve(late);
  await new Promise(resolve => setTimeout(resolve, 15));
  assert.equal(actions, 0);
  assert.equal(polls.length, 2);
});

test("a signed-out or hidden widget does not register", async () => {
  const doc = Object.assign(new EventTarget(), {defaultView:new EventTarget(), hidden:true});
  let signedIn = true, requests = 0;
  const remote = create({session:{status:()=>({signedIn,scope:signedIn?"viewer":null,profileId:"default"}), catalog:()=>{requests++;}},
    libraryRoot:{ownerDocument:doc}, feed:{scope:"viewer",providerId:"source"}, storage:{getItem:()=>JSON.stringify("tv")}});
  signedIn = false; doc.hidden = false;
  doc.dispatchEvent(new Event("visibilitychange"));
  await new Promise(resolve => setTimeout(resolve, 15));
  remote.close();
  assert.equal(requests, 0);
});
