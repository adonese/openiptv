// Navigation KPI harness. One press = one non-repeating SolarCell down/up pair
// after the stated start. A held Back includes a repeated keydown in that one
// press. Setup, passive viewing and OS lifecycle events cost 0.
// B1 = logical focus/cursor, view, category, sort, scroll and applicable query,
// results and playing id restored at a declared return. B2 = post-key focus is
// body, detached, invisible or outside the viewport/ancestor clips. B3 = Back,
// Left or OK with no observed change, or a held Back that advances twice.
// B2 also includes late Guide mount stealing the last intentional focus.
// C1/C2 = count AVPlay opens AND closes during the leg; reopening A counts,
// and the requested A→B in J6 is reported separately. Z1 = zap dispatch to a
// render opportunity with the new visible name AND number. Z2/Z3/Z5 = physical
// presses in J1-picked/J3-far/per J2 copy. Adjacent legs are controls.
// Z4 = labelled copy rows and first fake frame to visible measured dimensions.
// Dwell from the tune key is capped at 2 s. Passive banner visibility is
// recorded independently. R1 = independent J11 origin/destination costs.
// P1 = keydown dispatch to first focusin or virtual cursor change (moves only).
// P2 = dispatch to next rAF. P3 = dispatch to first painted destination content
// (rAF + posted task proxy). P4 = distinct >100 ms main-thread tasks overlapping
// the key-to-response windows. Timing percentiles pool raw keys, nearest rank. See
// navigation-journeys.cjs for the measured routes.
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const {execFileSync} = require("node:child_process");
const {parseArgs} = require("node:util");
const {chromium} = require("playwright");
const {session} = require("./navigation-session.cjs");
const {journeys, variants, signed} = require("./navigation-journeys.cjs");

const repo = path.resolve(__dirname,"../../..");
const fixtureVersion = 3;
const metrics = ["presses","opens","closes","passes","returns","focusLosses","deadEnds","focusP95","frameP95","paintP95","cachedPaintP95","longTasks","zapP95","labelled","copyRows","qualityP95"];
function p95(values) {
  const ns = values.filter(Number.isFinite).sort((a,b) => a-b);
  return ns.length ? ns[Math.ceil(ns.length*.95)-1] : null;
}
function scoredPresses(legs) {
  return legs.reduce((n,leg) => n + (leg.score?.endsWith("-adjacent") ? 0 : leg.metrics.presses),0);
}
function summary(legs) {
  const steps = legs.flatMap(l => l.steps), returns = legs.flatMap(l => l.returns), events = legs.flatMap(l => l.events);
  const lists = legs.flatMap(l => l.lists);
  return {presses:steps.length, opens:events.filter(e => e.type === "open").length, closes:events.filter(e => e.type === "close").length,
    passes:returns.filter(r => r.pass).length, returns:returns.length, focusLosses:steps.filter(s => s.focusLoss).length,
    deadEnds:steps.filter(s => s.deadEnd).length, focusP95:p95(steps.map(s => s.focusMs)), frameP95:p95(steps.map(s => s.frameMs)),
    paintP95:p95(steps.map(s => s.paintMs)), cachedPaintP95:p95(steps.filter(s => s.cached).map(s => s.paintMs)),
    longTasks:legs.reduce((n,l) => n+new Set(l.steps.flatMap(s => s.longTasks.map(t => t.at))).size,0),
    zapP95:p95(steps.map(s => s.zapMs)), labelled:lists.reduce((n,l) => n+l.labelled,0),
    copyRows:lists.reduce((n,l) => n+l.labels.length,0),
    qualityP95:p95(events.filter(e => e.type === "quality").map(e => e.frameMs))};
}
async function run({ids=Object.keys(journeys), rate=6, ref, trace=false, measureMenu=false} = {}) {
  const namedLegs = [...variants.J1,...variants.J3];
  if ((!ids.length && !measureMenu) || ids.some(id => !Object.hasOwn(journeys,id) && !namedLegs.includes(id)))
    throw Error("Choose J1–J13, J1-picked, J1-adjacent, J3-far or J3-adjacent");
  const temp = fs.mkdtempSync(path.join(os.tmpdir(),"tv-navigation-"));
  let browser;
  try {
    const git = args => execFileSync("git",args,{cwd:repo,encoding:"utf8",stdio:["ignore","pipe","pipe"]}).trim();
    let revision = "snapshot";
    try { revision = git(["rev-parse","--verify","--end-of-options",(ref || "HEAD")+"^{commit}"]); }
    catch (error) { if (ref) throw error; }
    let source = repo;
    if (ref) {
      source = path.join(temp,"source"); fs.mkdirSync(source);
      const archive = path.join(temp,"app.tar");
      git(["archive","--output",archive,revision,"deploy/tizen","internal/webapp/static"]);
      execFileSync("tar",["-xf",archive,"-C",source]);
    }
    const stage = path.join(temp,"widget");
    execFileSync("python3",[path.join(source,"deploy/tizen/prepare.py"),stage, "--fixture-services"]);
    browser = await chromium.launch({executablePath:process.env.CHROMIUM || undefined});
    const report = {schema:1,fixtureVersion,revision,source:ref ? "git archive" : "worktree",chromium:browser.version(),
      viewport:[1920,1080], cpu:rate, started:new Date().toISOString(), journeys:{}};
    const start = Date.now(), all = [];
    for (const id of Object.keys(journeys)) {
      const selected = (variants[id] || [id]).filter(variant => ids.includes(id) || ids.includes(variant));
      if (!selected.length) continue;
      const legs = [];
      for (const variant of selected) {
        if (trace) console.error(id,variant);
        const s = await session(browser, stage, rate, signed.has(id) && variant !== "provider sort + held Back",
          variant === "J1-picked" || variant === "J3-far");
        try {
          await journeys[id](s,variant);
          const lastSample = s.parts.samples?.at(-1);
          if (lastSample && !lastSample.visibleWithin2s) {
            // The viewer's dwell ended at 2 s. If that tune is still on its
            // original passive banner, finish observing it without charging keys or dwell.
            await s.page.waitForFunction(sample => {
              const opened = navDecoder.events.findIndex(e => e.type === "open" && e.at >= sample.selectAt && e.id === sample.id);
              const observed = opened >= 0 && navDecoder.events.slice(opened+1).some(e => e.type === "close" || e.type === "quality");
              return observed || !navProbe.visible(".tvp-panel") || navProbe.visible(".tvp-buttons");
            },lastSample,{timeout:7000});
          }
          await s.collect();
          if (s.errors.length) throw Error(s.errors.join("\n"));
          const {steps,returns,parts,events,notes,lists} = s;
          // Dwell is capped independently. A late label can still appear on
          // the original banner while the viewer is choosing the next channel.
          for (const sample of parts.samples || []) {
            const opened = events.findIndex(e => e.type === "open" && e.id === sample.id && e.at >= sample.selectAt);
            if (opened < 0) throw Error("Missing sampled decoder open");
            const end = events.findIndex((e,i) => i > opened && e.type === "close");
            const quality = events.slice(opened,end < 0 ? undefined : end).find(e => e.type === "quality");
            sample.visibleBeforeBannerHid = !!quality?.onTuneBanner;
            sample.firstFrameToQualityMs = quality?.frameMs ?? null;
          }
          const leg = {variant,parts,steps,events,returns,lists,notes};
          const score = {"J1-picked":"Z2","J1-adjacent":"Z2-adjacent","J3-far":"Z3","J3-adjacent":"Z3-adjacent"}[variant];
          if (score) leg.score = score;
          leg.metrics = summary([leg]);
          leg.alternatives = alternatives(id,leg);
          legs.push(leg);
        } catch (e) {
          throw Error(id + " (" + variant + "), final state " + JSON.stringify(await s.state()) + "\n" + e.message,{cause:e});
        } finally { await s.context.close(); }
      }
      all.push(...legs);
      report.journeys[id] = {metrics:summary(legs),scoredPresses:scoredPresses(legs),legs};
    }
    if (measureMenu) {
      const s = await session(browser,stage,rate,false,false);
      try {
        report.menu = await require("./navigation-menu.cjs").menu(s);
        if (s.errors.length) throw Error(s.errors.join("\n"));
      } finally { await s.context.close(); }
    }
    report.metrics = summary(all);
    report.scoredPresses = scoredPresses(all);
    report.elapsedSeconds = (Date.now()-start)/1000;
    return report;
  } finally { try { await browser?.close(); } finally { fs.rmSync(temp,{recursive:true,force:true}); } }
}

// Availability refers to the stated shortcut/constraint. The physical route
// still has its measured finite cost and its full sequence in steps.
function alternatives(id, leg) {
  const {steps, metrics, returns} = leg;
  if (id === "J2" && steps.some(s => s.view !== "player"))
    return [{unreachable:"select alternates without leaving fullscreen", via:"directory Options → copy → expand"}];
  if (id === "J3") return [{unreachable:"physical PRE-CH key", via:leg.variant === "J3-far" ? "strip → Recent → A" : "CH− after the adjacent A→B zap"}];
  if (id === "J4" && metrics.opens) return [{unreachable:"preserve decoder through Settings", via:"Home → recent channel"}];
  if (id === "J5" && metrics.opens) return [{unreachable:"browse Movies with uninterrupted live playback", via:"Home → recent channel"}];
  if (id === "J6" && leg.variant === "tune another")
    return [{unreachable:"physical Guide key", via:"fullscreen controls → Guide"}];
  if (id === "J13" && !returns[0].pass)
    return [{unreachable:"direct Back to linked fixture", via:"Live → sidebar → Sports → fixture"}];
  return [];
}

function table(report, base) {
  if (base && (base.schema !== report.schema || base.fixtureVersion !== report.fixtureVersion ||
      base.cpu !== report.cpu || String(base.viewport) !== String(report.viewport))) throw Error("Incompatible baseline schema, fixture, throttle or viewport");
  const rows = [["Journey / leg",...metrics],["---",...metrics.map(() => "---:")]];
  function row(name, m, b) {
    rows.push([name,...metrics.map(k => {
      if (m[k] === null) return b && Number.isFinite(b[k]) ? "— (was " + b[k] + ")" : "—";
      if (!base) return m[k];
      if (!b || b[k] == null) return m[k] + " (new)";
      const d = Number((m[k]-b[k]).toFixed(1));
      return m[k] + " (" + (d>0?"+":"") + d + ")";
    })]);
  }
  for (const [id,j] of Object.entries(report.journeys)) {
    const b = base?.journeys[id];
    if (base && !b) throw Error("Baseline lacks " + id);
    for (const leg of j.legs) {
      const name = leg.variant === id || leg.variant.startsWith(id+"-") ? leg.variant : id+" "+leg.variant;
      row(name,leg.metrics,b?.legs.find(l => l.variant === leg.variant)?.metrics);
    }
  }
  const sameJourneys = !base || (Object.keys(base.journeys).length === Object.keys(report.journeys).length &&
    Object.entries(report.journeys).every(([id,j]) => base.journeys[id].legs.length === j.legs.length));
  if (sameJourneys) row("Suite",report.metrics,base?.metrics);
  const render = rows => rows.map(cells => "| " + cells.join(" | ") + " |").join("\n");
  const samples = [["Journey / leg","Channel or copy","Presses","Dwell (ms, cap 2000)","Frame to label (ms)","Visible in 2 s","On tune banner","Measured label"],
    ["---","---","---:","---:","---:","---","---","---"]];
  for (const [id,j] of Object.entries(report.journeys)) for (const leg of j.legs) {
    for (const sample of leg.parts.samples || []) {
      const prev = base?.journeys[id]?.legs.find(l => l.variant === leg.variant)?.parts.samples?.find(x => x.id === sample.id);
      const delta = k => {
        if (!prev || !Number.isFinite(sample[k]) || !Number.isFinite(prev[k])) return sample[k] ?? "—";
        const d = Number((sample[k]-prev[k]).toFixed(1));
        return sample[k] + " (" + (d>0?"+":"") + d + ")";
      };
      samples.push([leg.score || leg.variant,sample.id,delta("presses"),delta("dwellMs"),delta("firstFrameToQualityMs"),
        sample.visibleWithin2s ? "yes":"no",sample.visibleBeforeBannerHid ? "yes":"no",sample.label || "—"]);
    }
  }
  let scored = "Scored presses across the selected legs (adjacent controls excluded) — " + report.scoredPresses;
  if (base) {
    const matching = Object.entries(report.journeys).flatMap(([id,j]) =>
      j.legs.map(leg => base.journeys[id]?.legs.find(b => b.variant === leg.variant)));
    if (matching.every(Boolean)) {
      const delta = report.scoredPresses-scoredPresses(matching);
      scored += " (" + (delta>0?"+":"") + delta + ")";
    }
  }
  return render(rows) + "\n\n" + scored + (samples.length > 2 ? "\n\n" + render(samples) : "");
}
// Allow for frame alignment and host jitter in a standalone 6× run. These are
// failure ceilings; the tighter product targets and three-run ranges stay separate.
function checkBudget(report) {
  if (report.cpu !== 6) throw Error("Timing guard requires 6× CPU");
  const failures = [];
  function check(name, actual, limit) {
    if (!Number.isFinite(actual) || actual < 0 || actual > limit)
      failures.push(name + " = " + actual + " (limit " + limit + ")");
  }
  if (Object.keys(report.journeys).length) {
    if (Object.keys(report.journeys).length !== Object.keys(journeys).length)
      throw Error("Journey timing guard requires the full suite");
    const m = report.metrics;
    check("P1 key to focus p95 ms", m.focusP95, 32);
    check("P2 key to next frame p95 ms", m.frameP95, 40);
    check("P3 cached transition p95 ms", m.cachedPaintP95, 120);
    check("P4 tasks over 100 ms", m.longTasks, 0);
    for (const id of ["J8","J9"]) {
      for (const leg of report.journeys[id]?.legs || []) for (const result of leg.returns) {
        if (!result.pass) failures.push(id + " " + result.label + " changed " + result.differences.join(", "));
      }
    }
  }
  if (report.menu) {
    const m = report.menu;
    check("Rail open p95 ms", p95(m.open), 40);
    check("Rail step p95 ms", p95(m.step.map(s => s.ms)), 40);
    check("Rail entry p95 ms", p95(m.entry.map(s => s.ms)), 90);
    for (const h of m.held) {
      check(h.hz + " Hz slowest frame ms", Math.max(...h.frames), 1000 / h.hz);
      check(h.hz + " Hz overwritten focus moves", h.missedFrames, 0);
      check(h.hz + " Hz moves after release", h.afterRelease, 0);
    }
  }
  if (failures.length) throw Error("Navigation budget exceeded\n" + failures.join("\n"));
}

async function main() {
  const {values} = parseArgs({options:{journey:{type:"string",multiple:true},json:{type:"string"},
    markdown:{type:"string"},compare:{type:"string"},menu:{type:"boolean"},check:{type:"boolean"},"app-ref":{type:"string"},trace:{type:"boolean"}}});
  const base = values.compare && JSON.parse(fs.readFileSync(values.compare,"utf8"));
  const report = await run({ids:values.journey || (values.menu ? [] : undefined),measureMenu:values.menu || values.check,ref:values["app-ref"],trace:values.trace});
  const sections = Object.keys(report.journeys).length ? [table(report,base)] : [];
  if (report.menu) {
    const m = report.menu;
    const timings = [["Open",m.open], ["Step",m.step.map(s => s.ms)], ["Section entry",m.entry.map(s => s.ms)]];
    sections.push(["| Rail action | Keys | Paint p95 (ms) |", "| --- | ---: | ---: |",
      ...timings.map(([name,samples]) => "| " + [name,samples.length,p95(samples)].join(" | ") + " |")].join("\n"));
    sections.push(["| Hold (Hz) | Keys | Frame p95 (ms) | Missed frames | Moves after release |",
      "| ---: | ---: | ---: | ---: | ---: |",
      ...m.held.map(h => "| " + [h.hz,h.count,p95(h.frames),h.missedFrames,h.afterRelease].join(" | ") + " |")].join("\n"));
  }
  const markdown = sections.join("\n\n");
  if (values.json) fs.writeFileSync(values.json,JSON.stringify(report,null,2)+"\n");
  if (values.markdown) fs.writeFileSync(values.markdown,markdown+"\n");
  console.log(markdown);
  if (values.check) checkBudget(report);
}
if (require.main === module) main().catch(e => { console.error(e); process.exitCode=1; });
module.exports = {run,summary,table,alternatives,checkBudget};
