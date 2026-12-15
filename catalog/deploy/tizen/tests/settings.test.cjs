"use strict";
// Settings helpers that don't need a page: sizes, storage use and the widget version.
const test = require("node:test");
const assert = require("node:assert/strict");
const settings = require("../app/settings.js");

test("sizes read as KB, MB and GB", () => {
  assert.equal(settings.size(0), "1 KB");
  assert.equal(settings.size(2048), "2 KB");
  assert.equal(settings.size(1.5 * 1048576), "1.5 MB");
  assert.equal(settings.size(3 * 1073741824), "3.0 GB");
  assert.equal(settings.size(-1), "");
  assert.equal(settings.size(undefined), "");
});

test("local storage use counts keys and values as UTF-16, and a failing store reads as unknown", () => {
  const values = {a: "12", bb: ""};
  const storage = {get length() { return Object.keys(values).length; }, key: i => Object.keys(values)[i], getItem: key => values[key]};
  assert.equal(settings.localBytes(storage), (1 + 2 + 2 + 0) * 2);
  assert.equal(settings.localBytes({get length() { throw new Error("blocked"); }}), -1);
});

test("the version comes from Tizen's app info, else the build's meta tag, else nothing", () => {
  const doc = content => ({querySelector: () => content == null ? null : {content}});
  assert.equal(settings.version({tizen: {application: {getAppInfo: () => ({version: "2.5.1"})}}, document: doc("0.0.0")}), "2.5.1");
  assert.equal(settings.version({tizen: {application: {getCurrentApplication: () => ({appInfo: {version: "2.6.0"}})}}, document: doc(null)}), "2.6.0");
  assert.equal(settings.version({tizen: {application: {getAppInfo() { throw new Error("denied"); }}}, document: doc("2.5.1")}), "2.5.1");
  assert.equal(settings.version({document: doc(null)}), "");
});

test("a typed address gets http:// when the remote's keyboard left it out, and nothing else changes", () => {
  assert.equal(settings.address("provider.example:8080"), "http://provider.example:8080");
  assert.equal(settings.address("  localhost:25461 "), "http://localhost:25461");
  assert.equal(settings.address("HTTPS://Provider.example/get.php?username=a&password=b"), "https://Provider.example/get.php?username=a&password=b");
  assert.equal(settings.address("//provider.example"), "http://provider.example");
  assert.equal(settings.address("ftp://provider.example"), "ftp://provider.example");
  // Spaces mean a typo: left alone so the address check refuses it.
  assert.equal(settings.address("not a url"), "not a url");
  assert.equal(settings.address(""), "");
  assert.equal(settings.hostOf({baseUrl: "http://provider.example:8080/panel"}), "provider.example:8080");
  assert.equal(settings.hostOf({url: "https://lists.example/a.m3u"}), "lists.example");
  assert.equal(settings.hostOf({}), "");
});

test("connection errors read as words a viewer can act on and name the field to fix", () => {
  const err = (message, kind = "xtream", filled) => settings.connectionError(new Error(message), kind, "p.example:8080", filled);
  assert.deepEqual(err("The provider rejected this login."),
    {field: "password", message: "The provider didn’t accept this username and password. Check both and try again."});
  assert.equal(err("Could not reach the provider. Check the address and network connection.").field, "address");
  assert.match(err("Could not reach the provider. Check the address and network connection.").message, /^Couldn’t reach p\.example:8080\./);
  assert.match(err("The provider request timed out.").message, /^p\.example:8080 didn’t answer in time/);
  assert.match(err("The provider could not complete the request (HTTP 404).").message, /\(HTTP 404\)\. Check the address; it’s usually just the server and port\.$/);
  assert.match(err("The playlist request failed (HTTP 403).", "playlist").message, /\(HTTP 403\)\. Check the link\.$/);
  assert.match(err("The provider returned an unreadable response.").message, /not like an Xtream server/);
  assert.match(err("The provider reports that this subscription is inactive.").message, /expired or is switched off/);
  // Empty and mistyped addresses differ; a missing login names the empty field.
  assert.match(err("Enter a provider address starting with http:// or https://.", "xtream", {}).message, /^Enter the server address/);
  assert.match(err("Enter a provider address starting with http:// or https://.", "xtream", {address: true}).message, /^That doesn’t look like a server address/);
  assert.deepEqual(err("Enter the provider username and password.", "xtream", {address: true, username: true}),
    {field: "password", message: "Enter the password from your provider."});
  assert.deepEqual(err("Enter the provider username and password.", "xtream", {address: true, password: true}),
    {field: "username", message: "Enter the username from your provider."});
  assert.equal(err("Enter the provider username and password.", "xtream", {address: true}).field, "username");
  assert.equal(err("The device could not save this provider. Check available storage.").field, "");
  assert.deepEqual(err("Something new"), {field: "address", message: "Something new"});
});

test("dates read as Today/Yesterday/day month, and a subscription end warns in its last two weeks", () => {
  const now = new Date(2026, 10, 30, 20, 15).getTime();
  assert.equal(settings.when(new Date(2026, 10, 30, 8, 5).getTime(), now), "Today at 08:05");
  assert.equal(settings.when(new Date(2026, 10, 29, 23, 59).getTime(), now), "Yesterday at 23:59");
  assert.equal(settings.when(new Date(2026, 10, 2, 9, 0).getTime(), now), "2 Nov at 09:00");
  assert.equal(settings.when(new Date(2025, 0, 2, 9, 0).getTime(), now), "2 Jan 2025 at 09:00");
  assert.equal(settings.when(0, now), "");
  assert.equal(settings.day(new Date(2027, 2, 14).getTime()), "14 Mar 2027");
  assert.equal(settings.expiry(new Date(2027, 2, 14).getTime(), now), "Active until 14 Mar 2027");
  assert.equal(settings.expiry(now + 5 * 86400000, now), "Ends in 5 days · 5 Dec 2026");
  assert.equal(settings.expiry(now + 3600000, now), "Ends today · 30 Nov 2026");
  assert.equal(settings.expiry(now + 6 * 3600000, now), "Ends tomorrow · 1 Dec 2026");
  assert.equal(settings.expiry(now - 1000, now), "Expired 30 Nov 2026");
  assert.equal(settings.expiry(0, now), "");
});
