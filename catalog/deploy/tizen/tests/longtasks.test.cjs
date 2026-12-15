const {test} = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs"), os = require("node:os"), path = require("node:path");
const {execFileSync} = require("node:child_process");
const {pathToFileURL} = require("node:url");
const {chromium} = require("playwright");
const {summarize,marks} = require("../bench/longtask-summary.cjs");
const {widgetSocket} = require("../bench/widget-inspector.cjs");
const {capture,report} = require("../bench/tv-longtasks.cjs");

const mark = (name,ts) => ({name,ts,pid:1,tid:2,cat:"blink.user_timing",ph:"I"});
const span = (name,startMs,durationMs,tid=2) => ({name,ph:"X",ts:startMs*1000,dur:durationMs*1000,pid:1,tid});
test("holds isolate the widget main thread, count nested slices once, and match CPU samples and worker overlap", () => {
  const events = [mark(marks.start,10000),mark(marks.end,210000),
    span("RunTask",12,80),span("ThreadControllerImpl::RunTask",12,80),span("TimerFire",12,75),
    span("FunctionCall",13,66),span("UpdateLayoutTree",20,12),span("Layout",32,15),
    span("MinorGC",48,6),span("Paint",60,11),span("RasterTask",14,65,3),span("Decode Image",20,10,3),
    span("RasterTask",24,10,4),span("RunTask",92,51,3),span("RunTask",0,9),span("RunTask",212,70),
    {...span("RunTask",15,80),pid:4}, {...span("Paint",130,10),ph:"B"}, {...span("Paint",140,0),ph:"E"}];
  const recording={benchmark:{mode:"A",observerTasks:[{startMs:2,ms:80},{startMs:110,ms:50}],
    frameGaps:[{startMs:1,ms:95}]}};
  const profile={nodes:[{id:1,callFrame:{functionName:"measureWork",url:"file:///app/startup-bundle.js",lineNumber:42}}],
    startTime:10000,samples:[1,1,1],timeDeltas:[5000,10000,30000]};
  const r=summarize(events,recording,profile);
  assert.equal(r.coverage.traceLongTasks,1);
  assert.equal(r.coverage.observerMatched,1); assert.equal(r.coverage.observerFallback,1);
  assert.deepEqual(r.longTasks[0].exclusiveMs,{script:22,layout:15,style:12,paint:11,"callback dispatch":9,GC:6,other:5});
  assert.equal(r.longTasks[0].concurrentWorkerRasterDecodeThreadMs,75);
  assert.deepEqual(r.topScriptFunctionsBySampleCount,[{name:"measureWork @ startup-bundle.js:43",value:2}]);
  assert.deepEqual(r.longTasks[1].exclusiveMs,{other:40,paint:10});
  assert.deepEqual(r.worstFrameGaps[0].mainLongTaskIds,[1]);
  assert.throws(()=>summarize(events.filter(e=>e.name!==marks.end),recording,profile),/Incomplete/);
});

test("rendering counters include fast moves and distinguish slow commit wall and thread time", () => {
  const tile = {args:{tileData:{layerId:22}}};
  const events = [mark(marks.start,10000),mark(marks.end,210000),
    {...span("RasterTask",9,2,3),...tile}, {...span("RasterTask",11,4,3),...tile},
    {...span("RasterTask",90,4,3),...tile}, span("Decode Image",12,1,3), span("PaintImage",16,1),
    {...span("Commit",20,60),tdur:4000},span("Commit",180,10),span("Commit",199,60)];
  const result = summarize(events,{benchmark:{moves:4}});
  assert.deepEqual(result.rendering,{rasterJobs:2,rasterJobsPerMove:.5,rasterizedLayerIds:1,
    imagePaints:1,imagePaintsPerMove:.25,imageDecodes:1,slowCommits:1,slowCommitWallMs:60,slowCommitThreadMs:4});
  delete events.find(e => e.tdur).tdur;
  assert.equal(summarize(events,{benchmark:{moves:4}}).rendering.slowCommitThreadMs,null);
});

test("staged file widget records a marked task through an actual loopback Inspector and reopens the saved trace", async t => {
  const tmp=fs.mkdtempSync(path.join(os.tmpdir(),"openiptv-longtask-test-"));
  let ctx;
  t.after(async () => {
    try { await ctx?.close(); } finally { fs.rmSync(tmp,{force:true,recursive:true}); }
  });
  const stage=path.join(tmp,"widget"), user=path.join(tmp,"profile");
  execFileSync("python3",[path.join(__dirname,"../prepare.py"),stage, "--fixture-services"]);
  ctx=await chromium.launchPersistentContext(user,{args:["--remote-debugging-port=0"],viewport:{width:1920,height:1080}});
  await ctx.route(/^https?:/,r=>r.abort());
  const page=ctx.pages()[0];
  await page.goto(pathToFileURL(path.join(stage,"index.html")).href);
  await page.evaluate(({start})=>{
    localStorage.setItem("openiptv.artwork","C");
    const observer=new PerformanceObserver(list=>{
      if (!list.getEntriesByName(start).length) return;
      observer.disconnect();
      setTimeout(function traceFixtureBusyLoop() {
        const until=performance.now()+100;
        while (performance.now()<until) { /* deterministic validation task */ }
      },100);
    });
    observer.observe({entryTypes:["mark"]});
  },marks);
  const port=Number(fs.readFileSync(path.join(user,"DevToolsActivePort"),"utf8").split("\n")[0]);
  const client=await widgetSocket(port,30000);
  try {await capture(client,1,tmp);} finally {client.close();}
  const r=report(tmp);
  assert.equal(r.mode,"A"); assert.ok(r.heldMs>=950 && r.moves>2);
  assert.ok(r.coverage.schedulerRoots>0 && r.coverage.observerMatched>0 && r.coverage.sampledTicksInWindow>0);
  assert.ok(r.topScriptFunctionsBySampleCount.some(x=>x.name.includes("traceFixtureBusyLoop")));
  assert.ok(fs.statSync(path.join(tmp,"trace.json.gz")).size>0);
  assert.deepEqual(await page.evaluate(()=>[localStorage.getItem("openiptv.artwork"),!!document.querySelector("[data-artwork-bench]")]),["C",false]);
});
