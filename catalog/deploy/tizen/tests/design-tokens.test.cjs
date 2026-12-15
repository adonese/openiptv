// The design system's type and shape rules (D2, D6), checked by reading the app's CSS:
// several lanes edit these files at once, and literal values drift back in silently.
const {test} = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");

const files = ["launch.css", "library.css", "player.css", "settings.css", "guide-grid.css"];
// Known, deliberate exceptions: the wordmark is the one wide face; the diagnostics line is developer-only.
const allowed = [/^\.brand-word\b/, /^\.tvp-debug\b/];

function rules(file) {
  const css = fs.readFileSync(path.join(__dirname, "../app", file), "utf8").replace(/\/\*[\s\S]*?\*\//g, "");
  const out = [];
  const re = /([^{}]+)\{([^{}]*)\}/g;
  let m;
  while ((m = re.exec(css))) out.push({selector: m[1].trim().replace(/\s+/g, " "), body: m[2]});
  return out;
}

test("type uses the role tokens: one width, no literal weights, nothing under 24 px but badges", () => {
  const problems = [];
  for (const file of files) {
    for (const {selector, body} of rules(file)) {
      if (allowed.some(re => re.test(selector))) continue;
      if (/font-stretch\s*:/.test(body)) problems.push(file + " " + selector + ": font-stretch");
      if (/font-weight\s*:\s*\d/.test(body)) problems.push(file + " " + selector + ": literal font-weight");
      const size = /font-size\s*:\s*(0?\.\d+)(rem|em)\b/.exec(body);
      if (size) problems.push(file + " " + selector + ": font-size " + size[1] + size[2] + " (use --fs-meta or --fs-badge)");
    }
  }
  assert.deepEqual(problems, []);
});

test("shapes come from the radius scale: cards and rows, pills, panels, badges", () => {
  const problems = [];
  for (const file of files) {
    for (const {selector, body} of rules(file)) {
      if (allowed.some(re => re.test(selector))) continue;
      const radius = /border-radius\s*:\s*([^;]+)/.exec(body);
      if (radius && !/var\(--r-|^\s*(0|50%|inherit)\s*$/.test(radius[1])) problems.push(file + " " + selector + ": border-radius " + radius[1].trim());
    }
  }
  assert.deepEqual(problems, []);
});
