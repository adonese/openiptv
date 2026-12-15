// Measure the actual staged widget and remote key handler over synthetic Xtream data.
const {chromium} = require("playwright");
const {execFileSync} = require("node:child_process");
const fs = require("node:fs"), os = require("node:os"), path = require("node:path");
const {pathToFileURL} = require("node:url");
const assert = require("node:assert/strict");

async function run() {
  const stage = fs.mkdtempSync(path.join(os.tmpdir(),"openiptv-guide-"));
  let browser;
  try {
    execFileSync("python3",[path.join(__dirname,"../prepare.py"),stage, "--fixture-services"]);
    browser = await chromium.launch({args:["--disable-gpu"]});
    const page = await browser.newPage({viewport:{width:1920,height:1080}});
    const channels = Array.from({length:2500},(_,i)=>({stream_id:3001+i,name:"Station "+(i+1),num:i+1,category_id:1}));
    const reads = new Set(), at=Math.floor(Date.now()/1000)-1800;
    const slots = Array.from({length:28},(_,i)=>({title:"Programme "+(i+1),description:"Synthetic programme synopsis",
      start_timestamp:at+i*900,stop_timestamp:at+(i+1)*900}));
    await page.route(/^https?:/,route=>{
      const url=new URL(route.request().url());
      if (url.origin!=="https://guide.invalid") return route.abort();
      const action=url.searchParams.get("action");
      let data=[];
      if (!action) data={user_info:{auth:1,status:"Active"},server_info:{timezone:"UTC"}};
      if (action?.endsWith("_categories")) data=[{category_id:1,category_name:"Stations"}];
      if (action==="get_live_streams") data=channels;
      if (action==="get_short_epg") { reads.add(url.searchParams.get("stream_id")); data={epg_listings:slots}; }
      return route.fulfill({json:data,headers:{"access-control-allow-origin":"*"}});
    });
    await page.addInitScript(()=>{
      const entry={id:"guide-lab",config:{type:"xtream",baseUrl:"https://guide.invalid",username:"fixture",password:"fixture"}};
      localStorage.setItem("openiptv.tv.sources.v1",JSON.stringify({active:entry.id,entries:[entry]}));
    });
    const cdp=await page.context().newCDPSession(page);
    await cdp.send("Emulation.setCPUThrottlingRate",{rate:6});
    await page.goto(pathToFileURL(path.join(stage,"index.html")).href);
    await page.locator('#navigation [data-route="live"]').click();
    await page.locator('[data-lib-key="browse/live:3001"]').waitFor();
    await page.locator('[data-lib-key="category/@guide"]').click();
    await page.waitForFunction(()=>document.querySelectorAll(".gg-airing").length===6);
    if (process.argv[2]) await page.screenshot({path:process.argv[2]});
    const result = await page.evaluate(async ()=>{
      const grid=document.querySelector(".gg-grid"), times=[], frames=[], byKey={};
      let maxRows=0,maxCells=0;
      const record = async key=>{
        // One DOM keydown through the shell. The return boundary includes updating
        // the active descendant, selected cell, and synopsis in the real widget.
        const e=new KeyboardEvent("keydown",{key,bubbles:true,cancelable:true});
        const start=performance.now();
        grid.dispatchEvent(e);
        const elapsed=performance.now()-start;
        if (!e.defaultPrevented || document.activeElement!==grid || !document.getElementById(grid.getAttribute("aria-activedescendant")))
          throw new Error("Guide lost remote focus on "+key);
        times.push(elapsed); (byKey[key] ||= []).push(elapsed);
        await new Promise(resolve=>requestAnimationFrame(()=>{frames.push(performance.now()-start);resolve();}));
        maxRows=Math.max(maxRows,grid.querySelectorAll(".gg-row").length);
        maxCells=Math.max(maxCells,grid.querySelectorAll(".gg-cell").length);
      };
      const repeat=(key,n)=>Array(n).fill(key);
      for (let i=0;i<4;i++) {
        for (const key of [...repeat("ArrowDown",18),...repeat("ArrowUp",12),...repeat("ArrowRight",6),...repeat("ArrowLeft",6),
          "ChannelUp","ChannelDown"]) await record(key);
      }
      const p95=xs=>Number(xs.sort((a,b)=>a-b)[Math.ceil(.95*xs.length)-1].toFixed(1));
      return {channels:Number(grid.getAttribute("aria-rowcount")),keys:times.length,maxRows,maxCells,
        focusP95ms:p95(times),nextAnimationFrameP95ms:p95(frames),
        focusP95ByKey:Object.fromEntries(Object.entries(byKey).map(([key,xs])=>[key,p95(xs)]))};
    });
    console.log(JSON.stringify({cpuThrottle:6,chromium:browser.version(),...result,uniqueChannelReads:reads.size},null,2));
    assert.equal(result.channels,channels.length);
    assert.equal(result.maxRows,6);
    assert.ok(result.focusP95ms<30,"Guide exceeded the 30 ms p95 target");
  } finally { await browser?.close(); fs.rmSync(stage,{recursive:true,force:true}); }
}
run().catch(err=>{console.error(err);process.exitCode=1;});
