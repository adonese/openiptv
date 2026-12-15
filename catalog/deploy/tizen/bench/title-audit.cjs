// Run from any directory: node title-audit.cjs PRIVATE-REPORT.jsonl INPUT.jsonl [...]
// Pass --fixtures for the synthetic TV listings. Keep private reports outside this tree.
// Input: one {id, kind:"movie"|"series", name, category?, detailName?, workTitle?, expected?}
// per listing. workTitle is an accepted English catalog fact; expected is an independent
// oracle for both modes. englishEdition is an accepted visible edition of the same work;
// expectedCatalog checks only signed-in surfaces. All processing is local.
// Only aggregate counts go to stdout. Each flagged offering and its labels go in the report.
"use strict";
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const readline = require("node:readline");
const {execFileSync} = require("node:child_process");
const {once} = require("node:events");
const {finished} = require("node:stream/promises");
const root = path.resolve(__dirname, "../../..");
global.window = {};
require("../app/format.js");
require("../app/library.js");
const {presentation, withProviderDetails} = window.TVLibrary;
const {bind} = require("../app/profile-feed.js");
const provider = require("../app/provider.js");

const config = {baseUrl:"https://fixture.invalid", username:"audit", password:"fixture"};
const status = {signedIn:true, scope:"audit/viewer", providers:[{id:"fixture", revision:1, kind:"xtream",
  config:{endpoint:config.baseUrl, username:config.username, password:config.password}}]};
// Script is a review signal. Latin-script Turkish, Hindi transliterations and
// original titles require independent work evidence. Ignore shared punctuation.
const scripts = ["Latin","Arabic","Cyrillic","Greek","Hebrew","Devanagari","Bengali","Tamil","Telugu","Thai","Armenian",
  "Georgian","Gurmukhi","Gujarati","Malayalam","Kannada","Myanmar","Ethiopic","Khmer","Sinhala","Lao"]
  .map(script => new RegExp("\\p{Script=" + script + "}","u"));
scripts.push(/[\p{Script=Han}\p{Script=Hiragana}\p{Script=Katakana}\p{Script=Hangul}]/u);
const checks = {
  mixed: value => /[^\x00-\x7f]/.test(value) && scripts.filter(script => script.test(value)).length > 1,
  prefix: value => /^(?:\[[A-Z0-9+_-]{2,16}\]|[A-Z0-9+_-]{2,16})\s*(?:\||: | [-–—] )/.test(value),
  superscript: value => /[²³¹\u1d2c-\u1d6a\u2070-\u209f]/u.test(value),
  quality: value => /(?:^|[^\p{L}\p{N}])(?:[48]K|[UF]?HD|HDR10?|SD|HEVC|[HX][. ]?26[45]|(?:720|1080|2160|3840)P)(?![\p{L}\p{N}])/iu.test(value),
  year: value => /[[(](?:18|19|20|21)\d\d[)\]]/.test(value),
  dub: value => /(?:^|[^\p{L}])(?:dubbed|دوبله|مدبلج|डब)(?!\p{L})/iu.test(value)
};
const label = item => presentation(item, item.kind === "episode" ? item.seriesTitle : null).title;

async function auditBatch(batch, record) {
  const kind = batch[0].kind;
  const wire = batch.map(r => ({provider_id:1, id:"1:" + kind + ":" + r.id, remote_id:r.id, name:r.name,
    type:kind.toUpperCase(), active:true, presentation:r.presentation}));
  const entries = wire.map(media => ({provider_id:1, kind:media.type, media_id:media.id, media}));
  const feed = await bind({status:() => status, catalog:async url => url.startsWith("/v1/me/home?") ?
    {sections:[{id:"FOR_YOU",items:entries}, {id:"CONTINUATION",items:entries.map(e => ({...e,continuation_type:"CONTINUE"}))}]} : {items:wire}}, config);
  const [browse, home, search] = await Promise.all([feed.mediaPage(kind), feed.home(), feed.search(kind, "title")]);
  const byId = new Map(batch.map(r => [r.id,r]));
  const device = provider.create(config, async url => {
    const q = new URL(url).searchParams;
    switch (q.get("action")) {
    case "get_vod_streams": case "get_series":
      return Response.json(batch.map(r => ({name:r.name, stream_id:r.id, series_id:r.id})));
    case "get_vod_info": case "get_series_info": {
      const r = byId.get(q.get("vod_id") || q.get("series_id"));
      return Response.json({info:{name:r.detailName}, episodes:{}});
    }
    default: throw Error("Unexpected metadata request");
    }
  });
  try {
    const lists = [await device.list(kind), browse.items, home[0]?.items, home[1]?.items, search.items];
    if (lists.some(list => list?.length !== batch.length)) throw Error("A title was lost in the wire mapping");
    for (let i = 0; i < batch.length; i++) {
      const r = batch[i];
      const [local,card,stage,continuation,hit] = lists.map(list => list[i]);
      if ([local,card,stage,continuation,hit].some(item => item.id !== r.id)) throw Error("Title identity changed");
      const titles = {device:label(local), catalog:r.presentation.display_title, card:label(card), home:label(stage),
        continue:label(continuation), search:label(hit)};
      if (r.detailName) {
        const fetchDetail = async item => kind === "movie" ? device.movie(item) : (await device.series(item)).item;
        for (const [key,item] of [["details",card],["deviceDetails",local]]) {
          const extra = await fetchDetail(item);
          titles[key] = label(withProviderDetails(item, extra));
        }
      }
      const issues = [];
      const values = Array.from(new Set(Object.values(titles)));
      for (const [issue, test] of Object.entries(checks)) if (values.some(test)) issues.push(issue);
      if (r.workTitle && titles.card !== r.workTitle) issues.push("workTitle");
      if (r.expectedCatalog && titles.catalog !== r.expectedCatalog) issues.push("expectedCatalog");
      if (r.expected && values.some(v => v !== r.expected)) issues.push("expected");
      if ([titles.card,titles.home,titles.continue,titles.search,titles.details ?? titles.card].some(v => v !== titles.catalog) ||
          (titles.deviceDetails && titles.deviceDetails !== titles.device)) issues.push("surfaces");
      if (!r.workTitle && !r.englishEdition && titles.device !== titles.catalog) issues.push("deviceCatalog");
      await record(r, titles, issues);
    }
  } finally { device.close(); }
}

function fixtureListings() {
  const f = {profileStore:{}};
  require("../tests/fixtures/home-rows.cjs")(f);
  f.home = f.directoryReply("/v1/me/home",{});
  const rows = f.home.sections.flatMap(s => s.items.map(i => i.media));
  require("../tests/fixtures/saved-shows.cjs")(f,true);
  rows.push(...f.accountFavorites.map(v => v.media), ...f.home.sections.flatMap(s => s.items.map(i => i.parent_series).filter(Boolean)),
    ...f.directoryReply("/v1/media?type=SERIES&q=Beacon").items);
  const unique = new Map(rows.map(r => [r.id, {id:r.remote_id,kind:r.type.toLowerCase(),name:r.name}]));
  return [...unique.values()].map(r => JSON.stringify(r)).join("\n") + "\n" +
    fs.readFileSync(path.resolve(__dirname,"../tests/fixtures/title-audit.jsonl"),"utf8");
}

async function* jsonLines(file) {
  for await (const line of readline.createInterface({input:fs.createReadStream(file), crlfDelay:Infinity})) {
    yield JSON.parse(line);
  }
}

// A panel's numeric TMDB label is not a vetted work assignment. Surface
// differing English-edition names for review only; never inject them as facts.
function siblingKey(row) {
  const year = /[[(]((?:18|19|20)\d{2})[)\]]/.exec(row.name)?.[1];
  return year && /^[1-9]\d*$/.test(row.tmdb) && [row.kind,row.tmdb,year].join("/");
}
function collectReference(map,row) {
  if (!/^(?:EN|ENGLISH)\b/i.test(row.category || "")) return;
  const match = /^EN - (.+?)\s*[[(](?:18|19|20)\d{2}[)\]](?:\s*\([A-Z]{2}\))?$/.exec(row.name);
  const key = siblingKey(row);
  if (!key || !match || !/\p{Script=Latin}/u.test(match[1]) || checks.mixed(match[1])) return;
  const name = match[1].normalize("NFKC").trim().replace(/\s+/g," ").replace(/\s+[-–—|]$/,"");
  if (!map.has(key)) map.set(key,name);
  else if (map.get(key)?.toLowerCase() !== name.toLowerCase()) map.set(key,null);
}

async function main([output,...inputs]) {
  if (!output || !inputs.length) throw Error("Usage: title-audit.cjs NEW-REPORT.jsonl INPUT.jsonl [...]");
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "openiptv-title-audit-"));
  const dest = fs.createWriteStream(output, {flags:"wx",mode:0o600});
  const totals = {items:0, flagged:0, detailResponses:0, workFacts:0, acceptedEditions:0, byKind:{}, issues:{}, englishSiblingCompared:0, englishSiblingDiffers:0};
  try {
    await once(dest, "open");
    const references = new Map();
    const record = async (row,titles,issues) => {
      const alternative = references.get(siblingKey(row));
      const differs = alternative && titles.device.toLowerCase() !== alternative.toLowerCase();
      if (alternative) totals.englishSiblingCompared++;
      if (differs) totals.englishSiblingDiffers++;
      totals.items++;
      if (row.detailName) totals.detailResponses++;
      if (row.workTitle) totals.workFacts++;
      if (row.englishEdition) totals.acceptedEditions++;
      totals.byKind[row.kind] = (totals.byKind[row.kind] || 0) + 1;
      if (!issues.length && !differs) return;
      if (issues.length) totals.flagged++;
      for (const issue of issues) totals.issues[issue] = (totals.issues[issue] || 0) + 1;
      const finding = {kind:row.kind,id:row.id,category:row.category,raw:row.name,detail:row.detailName,expected:row.expected || row.expectedCatalog || row.workTitle,englishSibling:differs ? alternative : undefined,titles,issues};
      if (!dest.write(JSON.stringify(finding) + "\n")) await once(dest,"drain");
    };
    const projections = [];
    for (let [index,input] of inputs.entries()) {
      if (input === "--fixtures") {
        input = path.join(tmp,"signed-in-" + index + ".jsonl");
        fs.writeFileSync(input, fixtureListings(), {mode:0o600});
      }
      const projection = path.join(tmp,String(index));
      execFileSync("go", ["test","-count=1","-run","^TestOfflineTitleAuditProjection$","."], {cwd:root,
        env:{...process.env,OPENIPTV_TITLE_AUDIT_INPUT:path.resolve(input),OPENIPTV_TITLE_AUDIT_OUTPUT:projection}, stdio:["ignore","ignore","inherit"]});
      projections.push(projection);
      for await (const r of jsonLines(projection)) collectReference(references,r);
    }
    for (const projection of projections) {
      let batch = [];
      for await (const r of jsonLines(projection)) {
        if (batch.length && (r.kind !== batch[0].kind || batch.length === 100)) { await auditBatch(batch,record); batch = []; }
        batch.push(r);
      }
      if (batch.length) await auditBatch(batch,record);
    }
    dest.end();
    await finished(dest);
    console.log(JSON.stringify(totals,null,2));
  } finally {
    dest.destroy();
    fs.rmSync(tmp,{recursive:true,force:true});
  }
}
main(process.argv.slice(2)).catch(e => { console.error(e.message); process.exitCode = 1; });
