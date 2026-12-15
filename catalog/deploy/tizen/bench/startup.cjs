// Synthetic file-origin launch. STARTUP_ELECTRON can select Electron 28 (Chromium M120).
const http = require("node:http");
const {execFileSync} = require("node:child_process");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const {pathToFileURL} = require("node:url");
const {chromium, _electron} = require("playwright");
const {observeStartup, scriptTimes} = require("./startup-metrics.cjs");
const {libraryTitles, harborMovie} = require("../tests/fixtures/home.cjs");

const base = "https://provider.invalid";
const issuer = "https://identity.example.invalid/realms/openiptv";
const source = {type:"xtream", baseUrl:base, username:"synthetic", password:"fixture"};
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
const root = path.resolve(process.env.TIZEN_ROOT || path.join(__dirname, ".."));

async function launch(dir) {
  if (process.env.STARTUP_ELECTRON) {
    const main = path.join(dir, "electron.cjs");
    fs.writeFileSync(main, `const {app,BrowserWindow}=require("electron");
      app.whenReady().then(()=>{global.win=new BrowserWindow({show:false,width:1920,height:1080,
        webPreferences:{backgroundThrottling:false}});win.loadURL("about:blank")});`);
    const app = await _electron.launch({executablePath:process.env.STARTUP_ELECTRON,
      args:["--user-data-dir=" + path.join(dir, "profile"), main]});
    const page = await app.firstWindow();
    return {page, close: async () => {
      const child = app.process();
      const timer = setTimeout(() => child.kill("SIGKILL"), 10000);
      try { await app.close(); } finally { clearTimeout(timer); }
    }};
  }
  const context = await chromium.launchPersistentContext(path.join(dir, "profile"), {viewport:{width:1920,height:1080}});
  return {page:context.pages()[0], close:() => context.close()};
}

function bundle(stage) {
  const filename = path.join(stage, "index.html"), code = [];
  const html = fs.readFileSync(filename, "utf8").replace(/<script defer src="([\w.-]+\.js)"><\/script>/g, (tag, name) => {
    if (name === "config.js") return tag;
    code.push(fs.readFileSync(path.join(stage, name), "utf8"));
    return code.length === 1 ? '<script defer src="startup-bundle.js"></script>' : "";
  });
  fs.writeFileSync(path.join(stage, "startup-bundle.js"), code.join("\n;\n"));
  fs.writeFileSync(filename, html);
}

async function fixtureServer(richHome = false) {
  const fixture = {profileStore:{}};
  if (richHome) require("../tests/fixtures/home-rows.cjs")(fixture);
  const titles = libraryTitles();
  const movie = harborMovie();
  const lists = {};
  for (const [action, kind] of [["get_vod_streams","movie"], ["get_live_streams","live"], ["get_series","series"]]) {
    lists[action] = JSON.stringify(Array.from({length:4000}, (_, i) => ({
      [kind === "series" ? "series_id" : "stream_id"]: String(i + 1), category_id:"1",
      name: kind === "movie" ? titles.movies[i % titles.movies.length].title + " " + i :
        kind === "live" ? titles.live[4 + i % 2].title + " " + i : "Harbor " + i,
      plot:"Synthetic program description.", genre:"Drama", year:"2020"
    })));
  }
  // Keep Chromium's disk and code caches enabled. Intercepting via Playwright
  // route() disables its HTTP cache, including for the file-origin bundle test.
  const server = http.createServer(async (req, res) => {
    const url = new URL(req.url, "http://127.0.0.1");
    const action = url.searchParams.get("action");
    res.setHeader("access-control-allow-origin", "*");
    res.setHeader("access-control-allow-headers", req.headers["access-control-request-headers"] || "*");
    res.setHeader("access-control-allow-methods", "GET, POST, OPTIONS");
    res.setHeader("cache-control", "no-store");
    if (req.method === "OPTIONS") { res.writeHead(204); res.end(); return; }
    let body, delay = 0;
    if (richHome && url.pathname.startsWith("/v1/")) {
      body = fixture.directoryReply(url.pathname + url.search, {});
      if (url.pathname === "/v1/me/favorites") {
        body = {items:fixture.profileStore.favorites().map(item => {
          const id = "1:" + item.kind + ":" + item.id;
          return {media_id:id, media:{id, type:item.kind.toUpperCase(), remote_id:item.id, name:item.title, provider_id:1, active:true}};
        })};
      }
      if (body) delay = url.pathname === "/v1/me/home" ? 300 : 100;
    }
    if (url.pathname === "/player_api.php") {
      if (!action) body = {user_info:{auth:1,status:"Active"}};
      else if (action.endsWith("_categories")) { body = [{category_id:"1",category_name:"Featured"}]; delay = 120; }
      else if (lists[action]) { body = lists[action]; delay = 250; }
      else body = [];
    } else if (!body) {
      if (url.pathname === "/account/v1/bootstrap") {
        body = {sync_version:1, account:{subject:"fixture-viewer",name:"Household"},providers:[
          {id:"provider-1",kind:"xtream",display_name:"TV",revision:2,
            configuration:{endpoint:base,username:source.username,password:source.password}}]};
        delay = 120;
      } else if (url.pathname === "/v1/me/profiles") {
        body = {profiles:[{id:"default",name:"Main",is_default:true},{id:"second",name:"Alex"}]};
        delay = 120;
      } else if (url.pathname === "/v1/me/home") {
        body = {sections:[{id:"personalized",title:"Picked for Main",items:[
          {id:"delivered-40",media_id:"1:movie:40",provider_id:1,kind:"MOVIE",delivery_id:"delivery",media:{
            id:"1:movie:40",remote_id:"40",type:"MOVIE",provider_id:1,name:movie.name,active:true}}]}]};
        delay = 300;
      } else if (url.pathname === "/v1/me/favorites") body = {items:[]};
      else if (url.pathname === "/v1/me/sync") body = {results:[]};
    }
    if (!body) { res.writeHead(404); res.end(); return; }
    if (delay) await sleep(delay);
    res.setHeader("content-type", "application/json");
    res.end(typeof body === "string" ? body : JSON.stringify(body));
  });
  await new Promise(resolve => server.listen(0, "127.0.0.1", resolve));
  return {origin:"http://127.0.0.1:" + server.address().port, close:() => {
    server.closeAllConnections();
    return new Promise(resolve => server.close(resolve));
  }};
}

async function seed(page, stage, signed, richHome = false) {
  // Seed in a separate document/process without warming the widget script URL.
  const storageScript = fs.readFileSync(path.join(root, "app", "account-storage.js"), "utf8");
  fs.writeFileSync(path.join(stage, "seed.html"), "<script>" + storageScript + "</script>");
  await page.goto(pathToFileURL(path.join(stage,"seed.html")).href);
  await page.evaluate(async ({signed,source,issuer,richHome}) => {
    if (signed) {
      const storage = TVAccountStorage.create(localStorage);
      const expires = Date.now() + 3600000;
      storage.setItem("", JSON.stringify({clientId:"openiptv-tv",issuer,subject:"fixture-viewer",profile:"default",
        bundle:{access:"synthetic",refresh:"fixture",expires,renew:expires-30000}}));
      await storage.flush();
      if (richHome) {
        // Use the same viewer namespace as account.js for one recorded synthetic live play.
        const enc = new TextEncoder(), key = [issuer,"fixture-viewer","primary"].map(v => enc.encode(v).length + ":" + v).join("\0");
        const digest = new Uint8Array(await crypto.subtle.digest("SHA-256", enc.encode(key)));
        const scope = "acct-" + Array.from(digest.slice(0,24), n => n.toString(16).padStart(2,"0")).join("");
        localStorage.setItem("openiptv.tv.library.v1/" + scope + "/provider-1/channel-controls",
          JSON.stringify({lastLiveAt:Date.now(), recent:[{kind:"live", id:"8", title:"Eight"}]}));
      }
    } else {
      localStorage.setItem("openiptv.tv.sources.v1", JSON.stringify({active:"device",entries:[{id:"device",config:source}]}));
    }
  }, {signed,source,issuer,richHome});
}

async function routeFixture(page, origin) {
  await page.addInitScript(({origin, base}) => {
    const fetch = window.fetch.bind(window);
    window.fetch = (address, options) => {
      const url = new URL(address, location.href);
      if (url.origin !== base && url.origin !== "https://catalog.example.invalid") return Promise.reject(Error("Unknown fixture"));
      return fetch(origin + url.pathname + url.search, options);
    };
  }, {origin, base});
}

async function scenario(signed) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(),"tv-startup-")), stage = path.join(dir,"widget");
  let instance, server, phase = "setup";
  function mark(label) {
    phase = label;
    if (process.env.STARTUP_TRACE) console.error((signed ? "signed " : "device ") + phase);
  }
  try {
    execFileSync("python3", [path.join(root, "prepare.py"), stage, "--fixture-services"], {
      env: {...process.env, OPENIPTV_SPLIT_SCRIPTS: process.env.STARTUP_BUNDLE === "0" ? "1" : "0"}
    });
    // Compare archived commits that predate the staging option.
    if (process.env.STARTUP_BUNDLE === "1" && !fs.existsSync(path.join(stage, "startup-bundle.js"))) bundle(stage);
    const richHome = signed && process.env.STARTUP_HOME_ROWS === "1";
    server = await fixtureServer(richHome);
    let page, cdp;
    async function start() {
      instance = await launch(dir);
      page = instance.page;
      page.setDefaultTimeout(15000);
      // Only synthetic requests reach the loopback fixture. Widget configuration,
      // auth restoration, fetch streaming, CORS and rendering use their normal paths.
      await routeFixture(page, server.origin);
      cdp = await page.context().newCDPSession(page);
      await cdp.send("Performance.enable");
      await cdp.send("Emulation.setCPUThrottlingRate",{rate:6});
      await page.addInitScript(observeStartup);
    }
    await start();
    await seed(page, stage, signed, richHome);
    mark("seeded");
    // Remove throttling before Chromium collects and closes its renderer.
    await cdp.send("Emulation.setCPUThrottlingRate", {rate: 1});
    await instance.close();
    instance = null;
    await start();
    const runs = [];
    for (const pass of ["cold","reload","hot","restart"]) {
      if (pass === "restart") {
        mark("closing for restart");
        await cdp.send("Emulation.setCPUThrottlingRate", {rate: 1});
        await instance.close();
        instance = null;
        await start();
      }
      mark(pass + " navigation");
      const before = await cdp.send("Performance.getMetrics");
      if (pass === "cold" || pass === "restart") await page.goto(pathToFileURL(path.join(stage,"index.html")).href);
      else await page.reload();
      if (signed) {
        mark(pass + " picker");
        await page.waitForFunction(() => __tvStartupLab.pickerPaintMs !== null);
        await page.evaluate(() => document.querySelector(".account-viewers [aria-pressed=true]").click());
      }
      mark(pass + " Home");
      await page.waitForFunction(() => __tvStartupLab.cardPaintMs !== null && __tvStartupLab.cardFocusMs !== null);
      const after = await cdp.send("Performance.getMetrics");
      const sample = await page.evaluate(() => ({...__tvStartupLab,
        dclMs:Math.round(performance.getEntriesByType("navigation")[0].domContentLoadedEventEnd),
        scripts:Array.from(document.scripts,s => s.src.split("/").pop()).filter(Boolean)}));
      // Check real remote navigation independently, after collecting first-card metrics.
      mark(pass + " remote navigation");
      await page.keyboard.press("ArrowLeft");
      await page.waitForFunction(() => !!document.activeElement.closest("#navigation"));
      runs.push({pass,...sample,...scriptTimes(before,after)});
      mark(pass + " complete shelves");
      await page.waitForFunction(() => ["live","movie","series"].every(kind =>
        document.querySelector('[data-lib-key^="home-' + kind + '/' + kind + ':"]')));
      if (signed) await page.getByRole("heading",{name:richHome ? "For you" : "Picked for Main"}).waitFor();
      if (richHome && fs.existsSync(path.join(stage,"home-rows.js"))) {
        await page.waitForFunction(() => ["episodes","onnow","sport","genres"].every(kind =>
          document.querySelector('[data-scroll-key="rail/home-' + kind + '"] .lib-card')));
      }
      mark(pass + " committed category cache");
      // All async category writes are committed before measuring the next launch.
      await page.waitForFunction(() => new Promise(resolve => {
        const open = indexedDB.open("openiptv.tv.catalog");
        open.onsuccess = () => {
          const db = open.result;
          const keys = db.transaction("pages").objectStore("pages").getAllKeys();
          keys.onsuccess = () => { resolve(keys.result.filter(k => k.length === 3 && k[2] === "1").length === 3); db.close(); };
        };
      }));
    }
    mark("finished");
    await cdp.send("Emulation.setCPUThrottlingRate", {rate: 1});
    return {engine:await page.evaluate(() => navigator.userAgent.match(/Chrome\/[\d.]+/)[0]), runs};
  } catch (error) {
    throw Error((signed ? "Signed-in" : "Device") + " fixture failed during " + phase + " (" + error.name + ").");
  } finally {
    if (instance) await instance.close();
    if (server) await server.close();
    fs.rmSync(dir,{recursive:true,force:true});
  }
}

if (require.main === module) (async () => {
  console.log(JSON.stringify({device:await scenario(false), signed:await scenario(true)},null,2));
})().catch(e => {console.error(e.message.split("\n")[0]);process.exitCode=1;});
module.exports = {launch, seed, fixtureServer, routeFixture};
