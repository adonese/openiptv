// Regenerate the lossless 1080p atlas from the widget's CSS, font and caption layout.
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const {execFileSync} = require("node:child_process");
const {pathToFileURL} = require("node:url");
const {chromium} = require("playwright");
const {PNG} = require("playwright-core/lib/utilsBundle");

async function render(page, caption, lit, background) {
  await page.evaluate(({caption, lit, background}) => {
    const host = document.querySelector("#brand-loader");
    host.querySelector(".bl-label").textContent = caption;
    host.style.backgroundColor = background;
    host.classList.toggle("matte", lit);
    for (const animation of host.getAnimations({subtree:true})) {
      animation.pause();
      animation.currentTime = lit ? 2000 : 0;
    }
  }, {caption, lit, background});
  await page.evaluate(() => document.fonts.ready);
  const clip = await page.locator(".bl-mark").boundingBox();
  return PNG.sync.read(await page.screenshot({clip, animations:"allow"}));
}

// Recover the static foreground from two backdrops, including the native
// antialiasing where the ink housing cuts through the mint border.
function foreground(dark, white) {
  const image = new PNG({width:dark.width, height:dark.height});
  const ink = dark.data.subarray(0, 3);
  for (let i = 0; i < dark.data.length; i += 4) {
    let sum = 0;
    for (let c = 0; c < 3; c++) sum += 1 - (white.data[i+c] - dark.data[i+c]) / (255 - ink[c]);
    const alpha = Math.max(0, Math.min(1, sum / 3));
    image.data[i+3] = Math.round(255 * alpha);
    for (let c = 0; c < 3; c++) {
      const value = alpha ? (dark.data[i+c] - ink[c] * (1-alpha)) / alpha : 0;
      image.data[i+c] = Math.max(0, Math.min(255, Math.round(value)));
    }
  }
  return image;
}

async function generate(output) {
  const stage = fs.mkdtempSync(path.join(os.tmpdir(), "openiptv-ring-"));
  let browser;
  try {
    execFileSync("python3", [path.resolve(__dirname, "../prepare.py"), stage, "--fixture-services"]);
    const html = fs.readFileSync(path.join(stage, "index.html"), "utf8");
    const style = html.match(/<style>[\s\S]*?<\/style>/)[0];
    fs.writeFileSync(path.join(stage, "render.html"), '<!doctype html><meta charset="utf-8">' + style +
      '<link rel="stylesheet" href="fonts.css"><link rel="stylesheet" href="launch.css">' +
      '<style>*,::before,::after{animation-play-state:paused!important}' +
      '.matte .bl-mark::before,.matte .bl-light::after{animation:none!important;opacity:0!important}</style>' +
      '<div id="brand-loader" class="bl-host bl-first"><i class="bl-mark"><i class="bl-light"></i></i><span class="bl-label"></span></div>');
    browser = await chromium.launch();
    const page = await browser.newPage({viewport:{width:1920, height:1080}, deviceScaleFactor:1});
    await page.goto(pathToFileURL(path.join(stage, "render.html")).href);
    const ink = await page.locator("#brand-loader").evaluate(el => getComputedStyle(el).backgroundColor);
    const atlas = new PNG({width:480, height:480});
    for (const [column, caption] of ["", "Opening title…"].entries()) {
      const ring = await render(page, caption, false, ink);
      const dark = await render(page, caption, true, ink);
      const white = await render(page, caption, true, "white");
      PNG.bitblt(ring, atlas, 0, 0, 240, 240, column * 240, 0);
      PNG.bitblt(foreground(dark, white), atlas, 0, 0, 240, 240, column * 240, 240);
    }
    const png = path.join(stage, "atlas.png");
    fs.writeFileSync(png, PNG.sync.write(atlas));
    execFileSync("cwebp", ["-quiet", "-lossless", "-exact", "-m", "6", "-q", "100", png, "-o", output]);
  } finally {
    if (browser) await browser.close();
    fs.rmSync(stage, {recursive:true, force:true});
  }
}

if (!process.argv[2]) throw Error("Pass the output .webp path.");
generate(path.resolve(process.argv[2])).catch(error => { console.error(error.message); process.exitCode = 1; });
