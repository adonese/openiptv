// Run against the local -demo server described in deploy/web/README.md.
const {test, before, after} = require('node:test');
const assert = require('node:assert/strict');
const {readFileSync} = require('node:fs');
const {resolve} = require('node:path');
const {chromium} = require('playwright');
const {until} = require('./wait.cjs');
const baseURL = process.env.OPENIPTV_TEST_URL || 'http://127.0.0.1:8094';
const remote = readFileSync(resolve(__dirname, '../static/remote.js'), 'utf8');
const loginRemote = readFileSync(resolve(__dirname, '../../../deploy/identity/keycloak/themes/openiptv/login/resources/js/tv-remote-v2.js'), 'utf8');
const tvUA = 'Mozilla/5.0 (SMART-TV; LINUX; Tizen 9.0) AppleWebKit/537.36 Chrome/120.0.0.0 TV Safari/537.36';
let browser;
before(async () => { browser = await chromium.launch({headless: true}); });
after(async () => { await browser?.close(); });

async function pageFor(t, tv = true) {
  const context = await browser.newContext({viewport: {width: 1920, height: 1080}, ...(tv ? {userAgent: tvUA} : {})});
  t.after(() => context.close());
  const page = await context.newPage(), errors = [];
  page.setDefaultTimeout(5000);
  page.on('pageerror', error => errors.push(error.message));
  t.after(() => assert.deepEqual(errors, [], 'no browser JavaScript errors'));
  await page.route('**/*', route => {
    const url = new URL(route.request().url());
    if (url.origin !== new URL(baseURL).origin) return route.abort();
    // Read the working-tree script even when reusing a previously built demo binary.
    if (url.pathname === '/static/remote.js') return route.fulfill({contentType: 'text/javascript', body: remote});
    return route.continue();
  });
  return page;
}
async function focused(page, selector) {
  await until(page, selector => document.activeElement?.matches(selector), selector);
}
async function code(page, keyCode) {
  await page.evaluate(keyCode => document.activeElement.dispatchEvent(new KeyboardEvent('keydown', {key:'Unidentified', keyCode, bubbles: true, cancelable: true})), keyCode);
}
async function fixture(t, tv = true) {
  const page = await pageFor(t, tv);
  await page.route('**/remote-fixture', route => route.fulfill({contentType: 'text/html', body: `<!doctype html>
    <style>body{margin:0}header{height:80px}main{display:grid;grid-template-columns:180px 180px 180px;gap:30px;padding:30px}button,input,select,a,video{box-sizing:border-box;width:180px;height:60px} [hidden]{display:none} .far{grid-column:1;margin-top:1200px}</style>
    <header><a id="home" href="/">Home</a></header><main id="content" tabindex="-1">
    <button id="first">First</button><button disabled>Disabled</button><button id="right">Right</button>
    <input id="query" value="hello"><button id="submit">Apply</button><input id="check" type="checkbox">
    <select id="order"><option>First</option><option>Second</option></select><video id="video" controls></video>
    <button hidden>Hidden</button><div inert><button>Inert</button></div>
    <details><summary id="details">Details</summary><button id="closed">Closed</button></details>
    <button id="far" class="far">Below viewport</button></main><script src="/static/remote.js"></script>`}));
  await page.goto(`${baseURL}/remote-fixture`);
  return page;
}

test('TV starts focused, skips disabled controls, handles numeric arrows and scrolls', async t => {
  const page = await fixture(t);
  await focused(page, '#first');
  await code(page, 39); await focused(page, '#right');
  await page.keyboard.press('ArrowLeft'); await focused(page, '#first');
  await page.keyboard.press('ArrowDown'); await focused(page, '#query');
  await page.keyboard.press('ArrowRight'); await focused(page, '#submit');
  await page.locator('#details').focus();
  await page.keyboard.press('ArrowDown'); await focused(page, '#far');
  assert.ok(await page.evaluate(() => scrollY > 0));
  assert.equal(await page.locator('#far').evaluate(el => { const r = el.getBoundingClientRect(); return r.top >= 0 && r.bottom <= innerHeight; }), true);
});

test('Enter activates once; input editing and IME Cancel retain control without navigating', async t => {
  const page = await fixture(t);
  await page.evaluate(() => { window.clicks = 0; document.querySelector('#first').onclick = () => window.clicks++; });
  await page.keyboard.press('Enter');
  assert.equal(await page.evaluate(() => window.clicks), 1);
  await page.locator('#check').focus(); await page.keyboard.press('Enter');
  assert.equal(await page.locator('#check').isChecked(), true);
  await page.locator('#query').focus();
  await page.keyboard.press('Enter');
  await page.keyboard.press('ArrowLeft'); await focused(page, '#query');
  await code(page, 65385); await focused(page, '#query');
  await page.keyboard.press('ArrowRight'); await focused(page, '#submit');
  assert.equal(new URL(page.url()).pathname, '/remote-fixture');
  await page.locator('#query').focus(); await page.keyboard.press('Enter');
  await code(page, 65376); await focused(page, '#query');
  await page.keyboard.press('ArrowRight'); await focused(page, '#submit');
});

test('native video controls can be entered and left with Back', async t => {
  const page = await fixture(t);
  await page.locator('#video').focus(); await page.keyboard.press('Enter');
  await code(page, 10009); await focused(page, '#video');
  await page.keyboard.press('ArrowLeft'); await focused(page, '#order');
  assert.equal(new URL(page.url()).pathname, '/remote-fixture');
});

test('desktop behavior stays unchanged', async t => {
  const page = await fixture(t, false);
  assert.equal(await page.evaluate(() => document.documentElement.classList.contains('tv-navigation')), false);
  await focused(page, 'body');
  await page.locator('#first').focus(); await page.keyboard.press('ArrowRight'); await focused(page, '#first');
});

test('demo navigation crosses the header, follows HTMX links and restores Back focus', async t => {
  const page = await pageFor(t);
  await page.goto(baseURL);
  await focused(page, '.card-link');
  // Reach the top navigation from the initial card using only the remote.
  for (let i = 0; i < 12 && !await page.evaluate(() => !!document.activeElement.closest('.topbar')); i++) await page.keyboard.press('ArrowUp');
  assert.equal(await page.evaluate(() => !!document.activeElement.closest('.topbar')), true);
  await page.locator('nav a[href="/movies"]').focus();
  await page.keyboard.press('Enter');
  await page.waitForURL('**/movies'); await focused(page, '#content .card-link');
  const first = await page.locator(':focus').getAttribute('href');
  await page.keyboard.press('ArrowRight'); await focused(page, '.card-link');
  const second = await page.locator(':focus').getAttribute('href');
  assert.notEqual(first, second);
  await page.keyboard.press('Enter'); await page.waitForURL(`**${second}`);
  await until(page, () => document.activeElement.closest('#content') && document.activeElement.id !== 'content');
  await code(page, 10009); await page.waitForURL('**/movies');
  await until(page, href => document.activeElement.getAttribute('href') === href, second);
});

test('HTMX favorite replacement keeps focus on the replacement control', async t => {
  const page = await pageFor(t);
  await page.goto(`${baseURL}/movies`); await focused(page, '.card-link');
  const button = page.locator('.card-action button').first();
  await button.focus();
  const label = await button.getAttribute('aria-label');
  await page.keyboard.press('Enter');
  await until(page, label => document.activeElement.matches('.card-action button') && document.activeElement.getAttribute('aria-label') !== label, label);
  await page.keyboard.press('ArrowUp');
  assert.notEqual(await page.locator(':focus').getAttribute('aria-label'), label);
});

async function loginFixture(t, tv = true, google = true) {
  const page = await pageFor(t, tv);
  await page.route('**/login-remote.js', route => route.fulfill({contentType: 'text/javascript', body: loginRemote}));
  await page.route('**/login-fixture', route => route.fulfill({contentType: 'text/html', body: `<!doctype html><html><head>
    <style>body{margin:60px auto;width:440px}form{display:grid;grid-template-columns:350px 60px;gap:20px}input,button,a{box-sizing:border-box;height:50px;font-size:20px}#username,#options,#kc-login{grid-column:1/3}#options{display:flex;align-items:center;justify-content:space-between}#rememberMe{height:25px;width:25px}#social-google{display:block;margin-top:50px;width:410px;text-align:center}</style>
    <script src="/login-remote.js"></script></head><body><main><form id="kc-form-login">
    <input id="username" autocomplete="username" autofocus><input id="password" type="password" autocomplete="current-password">
    <button id="password-show-password" type="button">Show</button>
    <div id="options"><input id="rememberMe" type="checkbox"><a id="forgot" href="/recovery">Forgot password?</a></div>
    <button id="kc-login" type="submit">Sign in</button><input type="hidden" name="csrf" value="fixture-token"></form>
    ${google ? '<a id="social-google" href="/broker/google?state=fixture-only">Google</a>' : ''}</main></body></html>`}));
  await page.goto(`${baseURL}/login-fixture`);
  return page;
}

test('Keycloak preserves normal initial focus and every login control is reachable by arrows', async t => {
  const page = await loginFixture(t);
  await focused(page, '#username');
  const paths = new Map([['username', []]]);
  // Explore remote-only paths from the form's normal entry point. Reloading
  // resets the page without using element.focus() to bypass an unreachable control.
  for (const path of paths.values()) {
    for (const key of ['ArrowUp', 'ArrowDown', 'ArrowLeft', 'ArrowRight']) {
      await page.reload(); await focused(page, '#username');
      for (const step of [...path, key]) await page.keyboard.press(step);
      const target = await page.locator(':focus').getAttribute('id');
      if (!paths.has(target)) paths.set(target, [...path, key]);
      assert.ok(paths.size <= 7, 'navigation stays on the seven visible controls');
    }
  }
  assert.deepEqual([...paths.keys()].sort(), ['username', 'password', 'password-show-password', 'rememberMe', 'forgot', 'kc-login', 'social-google'].sort());
  await page.reload(); await focused(page, '#username');
  for (const key of paths.get('social-google')) await page.keyboard.press(key);
  await focused(page, '#social-google');
  let brokerRequests = 0;
  await page.route('**/broker/google?state=fixture-only', route => {
    brokerRequests++;
    return route.fulfill({contentType: 'text/html', body: '<p>Google broker handoff</p>'});
  });
  await page.keyboard.press('Enter'); await page.waitForURL('**/broker/google?state=fixture-only');
  assert.equal(brokerRequests, 1, 'Enter preserves and follows the existing broker link once');
});

test('Keycloak page restoration retains the selected control instead of moving to a provider', async t => {
  const page = await loginFixture(t);
  await focused(page, '#username');
  await page.keyboard.press('ArrowDown'); await focused(page, '#password');
  await page.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pageshow', {persisted: true})));
  await focused(page, '#password');
});

test('Keycloak text editing and IME Back do not trap the remote in the password field', async t => {
  const page = await loginFixture(t);
  await page.locator('#password').focus();
  await page.evaluate(() => document.querySelector('form').addEventListener('submit', event => event.preventDefault()));
  await page.keyboard.press('Enter');
  await page.keyboard.press('ArrowRight'); await focused(page, '#password');
  await code(page, 10009); await focused(page, '#password');
  await page.keyboard.press('ArrowRight'); await focused(page, '#password-show-password');
  await page.locator('#rememberMe').focus(); await page.keyboard.press('Enter');
  assert.equal(await page.locator('#rememberMe').isChecked(), true);
  assert.equal(new URL(page.url()).pathname, '/login-fixture');
});

test('Keycloak recovery forms work without Google and desktop autofocus is preserved', async t => {
  const page = await loginFixture(t, true, false);
  await focused(page, '#username');
  await page.keyboard.press('ArrowDown'); await focused(page, '#password');
  const desktop = await loginFixture(t, false);
  await focused(desktop, '#username');
  assert.equal(await desktop.evaluate(() => document.documentElement.classList.contains('tv-navigation')), false);
  await desktop.keyboard.press('ArrowDown'); await focused(desktop, '#username');
});

test('OK opens the TV keyboard, arrows stay in the editor and a second OK enters matching results', async t => {
  const page = await pageFor(t);
  await page.goto(baseURL + '/search?q=e');
  await focused(page, '#filter-q');
  const reads = [];
  page.on('request', request => {
    if (request.resourceType() === 'xhr' && new URL(request.url()).pathname === '/search') reads.push(request.url());
  });
  await page.keyboard.press('Enter');
  await code(page, 40);
  await focused(page, '#filter-q');
  await page.locator('#filter-q').fill('rain');
  await code(page, 13);
  await focused(page, '.card-link');
  assert.equal(reads.length, 1, 'only the changed query needs a request');
  assert.match(await page.locator(':focus').getAttribute('href'), /after-rain/);
  await code(page, 38);
  await focused(page, '#filter-q');
  await code(page, 13);
  await code(page, 65385);
  await focused(page, '#filter-q');
  assert.equal(new URL(page.url()).pathname, '/search');
});

test('TV Back folds Other sources before leaving the selected title', async t => {
  const page = await pageFor(t);
  await page.goto(baseURL + '/media/demo:movie:after-rain');
  const summary = page.locator('.source-picker summary');
  await summary.focus();
  await code(page, 13);
  await page.locator('[data-source-choice]').waitFor();
  await code(page, 40);
  await focused(page, '[data-source-choice]');
  await code(page, 10009);
  await focused(page, '.source-picker:not([open]) summary');
  await code(page, 13);
  await code(page, 40);
  await code(page, 13);
  await page.waitForURL('**/media/demo:movie:after-rain-hd');
  await focused(page, '.hero-actions .primary');
});

test('the TV browser keeps global search with the IME and lets numeric keys choose a completion', async t => {
  const page = await pageFor(t);
  await page.goto(baseURL);
  const input = page.locator('#global-q');
  await input.focus();
  await page.keyboard.press('Enter');
  await input.fill('ctiy');
  await page.locator('#quick-options [role=option]').waitFor();
  await code(page, 40);
  await focused(page, '#global-q');
  assert.equal(await input.getAttribute('aria-activedescendant'), null, 'arrows still belong to the IME');
  await code(page, 10009);
  await focused(page, '#global-q');
  assert.equal(new URL(page.url()).pathname, '/');
  await input.fill('the');
  await page.locator('#quick-options [role=option]').first().waitFor();
  await code(page, 40);
  await focused(page, '#global-q[aria-activedescendant]');
  await code(page, 10009);
  await focused(page, '#global-q[aria-expanded=false]');
  await input.fill('aftr');
  await page.locator('#quick-options [role=option]').waitFor();
  await code(page, 40);
  await code(page, 13);
  await focused(page, '.card-link[href*="after-rain"]');
  assert.equal(new URL(page.url()).searchParams.get('q'), 'After the Rain');
});

test('TV numeric arrows and Back take a filtered search through playback and back to its card', async t => {
  const page = await pageFor(t);
  await page.goto(baseURL + '/search');
  await focused(page, '#filter-q');
  await page.locator('#filter-q').fill('e');
  await code(page, 40);
  await focused(page, '.card-link');
  await code(page, 39);
  await focused(page, '.card-link');
  await code(page, 38);
  await focused(page, '#filter-q');
  await page.locator('#filter-q').fill('rain');
  await code(page, 40);
  await focused(page, '.card-link');
  const results = page.url();
  const movie = await page.locator(':focus').getAttribute('href');
  assert.match(movie, /after-rain/);
  await code(page, 13);
  await focused(page, '.detail-page .hero-actions .primary');
  await code(page, 13);
  await page.waitForURL('**/watch/**');
  await code(page, 10009);
  await page.waitForURL(baseURL + movie);
  await focused(page, '.detail-page .hero-actions .primary');
  await code(page, 10009);
  await page.waitForURL(results);
  await focused(page, '.card-link');
  assert.equal(await page.locator(':focus').getAttribute('href'), movie);
  assert.equal(await page.locator('#filter-q').inputValue(), 'rain');
});

test('a repeated OK or Back does not activate or leave a second time', async t => {
  const page = await fixture(t);
  await page.evaluate(() => {
    window.clicks = 0;
    document.querySelector('#first').onclick = () => window.clicks++;
    for (const keyCode of [13,10009]) document.activeElement.dispatchEvent(new KeyboardEvent('keydown', {keyCode, repeat:true, bubbles:true, cancelable:true}));
  });
  assert.equal(await page.evaluate(() => window.clicks), 0);
  assert.equal(new URL(page.url()).pathname, '/remote-fixture');
});
