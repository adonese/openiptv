// Run against the local -demo server, with IPTV_WEB_PUBLIC_URL matching its address.
const {test, before, after} = require('node:test');
const assert = require('node:assert/strict');
const {chromium} = require('playwright');
const {until} = require('./wait.cjs');

const baseURL = process.env.OPENIPTV_TEST_URL || 'http://127.0.0.1:8094';
const artwork = '<svg xmlns="http://www.w3.org/2000/svg" width="640" height="360"><rect width="640" height="360" fill="#315b70"/></svg>';
let browser;

before(async () => { browser = await chromium.launch({headless: true}); });
after(async () => { await browser?.close(); });

test('selection stays responsive and stable while artwork loads', async t => {
  const context = await browser.newContext({viewport: {width: 1440, height: 900}, hasTouch: true});
  t.after(() => context.close());
  const page = await context.newPage();
  await page.goto(`${baseURL}/movies`);
  const preview = page.locator('.browse-preview');
  const initialHeight = await preview.evaluate(element => element.getBoundingClientRect().height);

  let releaseSlow, finishSlow;
  const slow = new Promise(resolve => { releaseSlow = resolve; });
  const finished = new Promise(resolve => { finishSlow = resolve; });
  await page.route('**/preview-slow*', async route => {
    await slow;
    try { await route.fulfill({contentType: 'image/svg+xml', body: artwork}); }
    catch (_) { /* A superseded image request may already be cancelled. */ }
    finishSlow();
  });
  const second = page.locator('.card').nth(1);
  await second.evaluate(element => { element.dataset.previewImage = '/preview-slow'; });
  const requested = page.waitForRequest('**/preview-slow*');
  await second.locator('.card-preview').click();
  await requested;
  assert.equal(await preview.locator('[data-preview-title]').textContent(), 'City Stories');
  assert.match(await preview.locator('[data-preview-open]').getAttribute('href'), /city-stories/);
  assert.equal(await preview.locator('.preview-art img').count(), 0);
  assert.equal(await preview.evaluate(element => element.getBoundingClientRect().height), initialHeight);

  await page.locator('.card').nth(2).locator('.card-preview').click();
  releaseSlow();
  await finished;
  assert.equal(await preview.locator('[data-preview-title]').textContent(), 'After the Rain');
  assert.equal(await preview.locator('.preview-art img').count(), 0);

  await page.route('**/preview-ready*', route => route.fulfill({contentType: 'image/svg+xml', body: artwork}));
  const fourth = page.locator('.card').nth(3);
  await fourth.evaluate(element => { element.dataset.previewImage = '/preview-ready'; });
  await fourth.locator('.card-preview').click();
  await preview.locator('.preview-art img').waitFor();
  assert.equal(await preview.evaluate(element => element.getBoundingClientRect().height), initialHeight);

  await page.setViewportSize({width: 390, height: 844});
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth), 390);
  const positions = await page.evaluate(() => ({
    previewBottom: document.querySelector('.browse-preview').getBoundingClientRect().bottom,
    cardsTop: document.querySelector('.browse-items').getBoundingClientRect().top,
  }));
  assert.ok(positions.previewBottom < positions.cardsTop);
});

test('only visible recommendations and deliberate opens contribute to the viewer', async t => {
  const context = await browser.newContext({viewport: {width: 1000, height: 650}});
  t.after(() => context.close());
  const page = await context.newPage(), events = [];
  await page.route('**/actions/feed', async route => {
    assert.equal(route.request().headers()['x-csrf-token'], 'test-viewer');
    events.push(...route.request().postDataJSON());
    await route.fulfill({status: 204});
  });
  await page.route('**/activity-fixture', route => route.fulfill({contentType: 'text/html', body:
    '<main><article data-activity="visible" data-exposure data-csrf="test-viewer" data-preview-kind="MOVIE">' +
    '<a href="#film" class="card-link">Film</a></article><div style="height:2000px"></div>' +
    '<article data-activity="below" data-exposure data-csrf="test-viewer" data-preview-kind="SERIES">Next shelf</article></main>' +
    '<script src="/static/feed-activity.js"></script>'}));
  await page.goto(baseURL + '/activity-fixture');
  const waitFor = async count => {
    for (let n = 0; n < 60 && events.length < count; n++) await new Promise(resolve => setTimeout(resolve, 50));
    assert.equal(events.length, count);
  };
  await waitFor(1);
  await page.getByText('Film', {exact:true}).click();
  await waitFor(2);
  await page.getByText('Next shelf').scrollIntoViewIfNeeded();
  await waitFor(3);
  assert.deepEqual(events.map(({card,action}) => [card,action]),
    [['visible','exposure'],['visible','open'],['below','exposure']]);
});

test('a slow page or filter shows progress and clears it when the content arrives', async t => {
  const context = await browser.newContext({viewport: {width: 1440, height: 900}});
  t.after(() => context.close());
  const page = await context.newPage();
  await page.goto(`${baseURL}/`);
  const bar = page.locator('#loading-bar');
  assert.equal(await bar.evaluate(element => getComputedStyle(element).opacity), '0');

  let release;
  const held = new Promise(resolve => { release = resolve; });
  await page.route('**/movies*', async route => {
    if (route.request().headers()['hx-request'] !== 'true') return route.continue();
    await held;
    await route.continue();
  });
  await page.locator('nav a[href="/movies"]').click();
  await until(page, () => document.querySelector('#loading-bar').classList.contains('htmx-request'));
  assert.equal(await page.locator('#content').getAttribute('aria-busy'), 'true');
  release();
  await until(page, () => !document.querySelector('#loading-bar').classList.contains('htmx-request'));
  await page.locator('.browse-heading h1', {hasText: 'Movies'}).waitFor();
  assert.equal(await page.locator('#content').getAttribute('aria-busy'), null);
  // Under load the heading can paint before htmx binds the swapped form's triggers; a change
  // made in that gap is lost, so wait until htmx has initialised the form.
  await until(page, () => document.querySelector('.filters')?.['htmx-internal-data']?.initHash);

  let releaseFilter;
  const heldFilter = new Promise(resolve => { releaseFilter = resolve; });
  await page.unroute('**/movies*');
  await page.route(url => url.pathname === '/movies' && url.searchParams.get('sort') === 'rating', async route => { await heldFilter; await route.continue(); });
  await page.locator('.filters select[name="sort"]').selectOption('rating');
  await until(page, () => document.querySelector('#browse-results-shell')?.getAttribute('aria-busy') === 'true');
  assert.equal(await page.locator('#content').getAttribute('aria-busy'), null);
  releaseFilter();
  await until(page, () => !document.querySelector('[aria-busy]') && !document.querySelector('#loading-bar.htmx-request'));

  // Live filtering keeps working on a page that arrived through in-app navigation.
  await page.locator('.filters input[name="q"]').fill('horizon');
  await until(page, () => new URL(location.href).searchParams.get('q') === 'horizon');
  await page.locator('.card h3', {hasText: 'The Last Horizon'}).first().waitFor();
});

test('player Back returns to the page the viewer came from', async t => {
  const context = await browser.newContext({viewport: {width: 1440, height: 900}});
  t.after(() => context.close());
  const page = await context.newPage();
  await page.goto(`${baseURL}/live`);
  await page.locator('.card-link').first().click();
  await page.waitForURL('**/watch/**');
  await page.locator('.player-back').click();
  await page.waitForURL(url => new URL(url).pathname === '/live');
  await page.locator('.browse-heading h1', {hasText: 'Live'}).waitFor();
});

test('browse preview toggles secondary Details link for live cards and touch phones keep uncluttered access', async t => {
  const context = await browser.newContext({viewport: {width: 1440, height: 900}});
  t.after(() => context.close());
  const page = await context.newPage();
  await page.goto(`${baseURL}/`);
  const detailsLink = page.locator('[data-preview-details-link]');
  assert.equal(await detailsLink.isHidden(), true);
  // Older headless Chromium can set activeElement in a background tab
  // without dispatching focusin, so activate it before direct focus calls.
  await page.bringToFront();
  const liveCard = page.locator('.card[data-preview-kind="LIVE"] .card-link').first();
  const liveHref = await page.locator('.card[data-preview-kind="LIVE"]').first().getAttribute('data-preview-details');
  await liveCard.focus();
  await until(page, () => !document.querySelector('[data-preview-details-link]')?.hidden);
  assert.equal(await detailsLink.getAttribute('href'), liveHref);

  const phone = await browser.newContext({viewport: {width: 390, height: 844}, isMobile: true, hasTouch: true});
  t.after(() => phone.close());
  const phonePage = await phone.newPage();
  await phonePage.goto(`${baseURL}/live`);
  assert.equal(await phonePage.locator('.browse-preview').isVisible(), false);
  const cardDetails = phonePage.locator('.card-details').first();
  assert.equal(await cardDetails.isVisible(), true);
  assert.equal(await cardDetails.getAttribute('href'), '/media/demo:live:world-news');
  assert.equal(await phonePage.evaluate(() => document.documentElement.scrollWidth), 390);
});

test('guide search keeps focus while updating the channel list and schedule', async t => {
  const context = await browser.newContext({viewport: {width: 1280, height: 800}});
  t.after(() => context.close());
  const page = await context.newPage();
  await page.goto(`${baseURL}/guide`);
  const search = page.locator('#guide-q');
  await search.focus();
  await search.fill('stadium');
  await until(page, () => document.querySelector('#guide-channel')?.value === 'demo:live:stadium-one');
  assert.equal(await page.evaluate(() => document.activeElement?.id), 'guide-q');
  assert.equal(await page.locator('.guide-actions a[href="/media/demo:live:stadium-one"]').count(), 1);
  await search.fill('');
  await until(page, () => (document.querySelector('#guide-channel')?.options.length || 0) >= 4);
  const picker = page.locator('#guide-channel');
  await picker.focus();
  await picker.selectOption('demo:live:cinema');
  await page.locator('.guide-actions a[href="/media/demo:live:cinema"]').waitFor();
  assert.equal(await page.evaluate(() => document.activeElement?.id), 'guide-channel');
  const guide = page.url();
  await page.locator('.guide-actions .primary').click();
  await page.waitForURL('**/watch/demo:live:cinema');
  await page.locator('.player-back').click();
  await page.waitForURL(guide);
  await page.locator('.guide-actions .primary:focus').waitFor();
  assert.equal(await picker.inputValue(), 'demo:live:cinema');
  assert.equal(await search.inputValue(), '');
});

async function journeyPage(t, options = {}) {
  const page = await browser.newPage({viewport: {width: 1280, height: 720}, ...options});
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  page.setDefaultTimeout(6000);
  t.after(async () => { await page.close(); assert.deepEqual(errors, []); });
  return page;
}

test('Other sources loads on demand and a switch keeps a single Details step back to Search', async t => {
  const page = await journeyPage(t, {viewport:{width:390,height:844},isMobile:true,hasTouch:true});
  const seen = [];
  page.on('request', req => {
    if (new URL(req.url()).pathname.endsWith('/sources')) seen.push(req.resourceType());
  });
  await page.goto(baseURL + '/search?q=rain&type=MOVIE');
  const original = page.url();
  const card = page.locator('.card-link[href="/media/demo:movie:after-rain"]');
  await card.tap();
  await page.locator('.hero-actions .primary:focus').waitFor();
  const summary = page.locator('.source-picker summary');
  const title = await page.title();
  const details = page.url();
  const depth = await page.evaluate(() => history.length);
  assert.deepEqual(seen, []);
  await summary.tap();
  const option = page.getByRole('link',{name:/Source 1 · 1920×1080/});
  await option.waitFor();
  assert.equal(page.url(), details);
  assert.equal(await page.title(), title);
  await option.focus();
  await page.keyboard.press('Escape');
  await page.locator('.source-picker:not([open]) summary:focus').waitFor();
  await summary.tap();
  await option.tap();
  await page.waitForURL('**/media/demo:movie:after-rain-hd');
  await page.locator('.hero-actions .primary:focus').waitFor();
  assert.deepEqual(seen, ['xhr']);
  assert.equal(await page.evaluate(() => history.length), depth);
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
  await page.locator('.hero-actions .primary').tap();
  await page.waitForURL('**/watch/demo:movie:after-rain-hd');
  await page.locator('.player-back').tap();
  await page.waitForURL('**/media/demo:movie:after-rain-hd');
  await page.locator('.hero-actions .primary:focus').waitFor();
  await page.locator('.detail-back a').tap();
  await page.waitForURL(original);
  await page.locator('.card-link[href="/media/demo:movie:after-rain"]:focus').waitFor();
});

test('Other sources can retry in place and a late list cannot take over Play', async t => {
  const page = await journeyPage(t);
  const details = baseURL + '/media/demo:movie:after-rain';
  const endpoint = details + '/sources';
  await page.route(endpoint, async route => {
    const reply = await route.fetch();
    const markup = (await reply.text()).replace(/<nav aria-label="Other sources"[\s\S]*?<\/nav>/,
      '<p role="alert">Temporarily unavailable</p><a href="' + endpoint + '" hx-get="' + endpoint +
      '" hx-target="#source-list" hx-select="#source-list" hx-swap="outerHTML ignoreTitle:true" hx-push-url="false">Try again</a>');
    await route.fulfill({response:reply, status:503, body:markup});
  }, {times:1});
  await page.goto(details);
  const title = await page.title();
  await page.locator('.source-picker summary').click();
  await page.getByText('Temporarily unavailable').waitFor();
  await page.getByRole('link', {name:'Try again'}).click();
  await page.locator('[data-source-choice]').waitFor();
  assert.equal(page.url(), details);
  assert.equal(await page.title(), title);
  await page.reload();
  let release;
  const paused = new Promise(resolve => { release = resolve; });
  await page.route(endpoint, async route => {
    await paused;
    await route.continue().catch(() => {});
  }, {times:1});
  const asked = page.waitForRequest(endpoint);
  await page.locator('.source-picker summary').click();
  await asked;
  await page.locator('.hero-actions .primary').click();
  release();
  await page.waitForURL('**/watch/demo:movie:after-rain');
  await page.locator('.player-back').waitFor();
  assert.equal(await page.locator('#source-list').count(), 0);
});

test('header suggestions complete a misspelling, open one search and return to the same title', async t => {
  const page = await journeyPage(t);
  const hints = [], results = [];
  page.on('request', req => {
    const url = new URL(req.url());
    if (url.pathname === '/actions/search-suggestions') hints.push(url.searchParams.get('q'));
    if (url.pathname === '/search') results.push(url.searchParams.get('q'));
  });
  await page.goto(baseURL);
  await page.keyboard.press('/');
  const input = page.locator('#global-q:focus');
  await input.fill('ctiy');
  const option = page.getByRole('option', {name:'City Stories'});
  await option.waitFor();
  assert.equal(await input.getAttribute('aria-expanded'), 'true');
  await page.keyboard.press('ArrowDown');
  assert.equal(await input.getAttribute('aria-activedescendant'), await option.getAttribute('id'));
  assert.equal(await option.getAttribute('aria-selected'), 'true');
  assert.equal(await input.inputValue(), 'ctiy');
  await page.keyboard.press('Enter');
  const card = page.locator('a.card-link[href*="city-stories"]:focus');
  await card.waitFor();
  assert.equal(await page.locator('#filter-q').inputValue(), 'City Stories');
  assert.deepEqual(hints, ['ctiy']);
  assert.deepEqual(results, ['City Stories']);
  await page.keyboard.press('Enter');
  await page.locator('.hero-actions .primary:focus').press('Enter');
  await page.locator('.player-back').click();
  await page.locator('.hero-actions .primary:focus').waitFor();
  await page.locator('.detail-back a').click();
  await card.waitFor();
  assert.equal(await page.locator('#global-q').getAttribute('aria-expanded'), 'false');
  assert.deepEqual(hints, ['ctiy'], 'history never submits the query again for suggestions');
});

test('an edit cancels a submitted header search, and Down waits for the new suggestions', async t => {
  const page = await journeyPage(t);
  await page.goto(baseURL);
  const input = page.locator('#global-q');
  const slow = url => url.pathname === '/search' && url.searchParams.get('q') === 'city';
  let release;
  const gate = new Promise(resolve => { release = resolve; });
  await page.route(slow, async route => {
    await gate;
    try { await route.continue(); } catch (_) { /* Aborted on edit. */ }
  });
  const started = page.waitForRequest(req => slow(new URL(req.url())));
  await input.fill('city');
  await input.press('Enter');
  await started;
  try {
    await input.fill('rain');
    await input.press('ArrowDown');
    await until(page, () => !document.getElementById('content').hasAttribute('aria-busy'));
  } finally { release(); }
  await page.locator('#quick-options [aria-selected=true]').waitFor();
  assert.equal(new URL(page.url()).pathname, '/');
  assert.equal(await input.inputValue(), 'rain');
  assert.equal(await page.locator(':focus').getAttribute('id'), 'global-q');
  await page.keyboard.press('Enter');
  await page.locator('a.card-link[href*="after-rain"]:focus').waitFor();
  assert.equal(new URL(page.url()).searchParams.get('q'), 'After the Rain');
});

test('the header waits for committed Arabic input, shows safe text and submits once by touch', async t => {
  const page = await journeyPage(t, {viewport:{width:1024,height:720}, hasTouch:true});
  await page.goto(baseURL);
  const queries = [];
  await page.route('**/actions/search-suggestions?**', route => {
    queries.push(new URL(route.request().url()).searchParams.get('q'));
    return route.fulfill({json:['مدينة الأحلام','<img src=x>','City Stories']});
  });
  const field = page.locator('#global-q');
  await field.tap();
  await field.evaluate(el => {
    el.dispatchEvent(new CompositionEvent('compositionstart', {bubbles:true}));
    el.value = 'مد';
    el.dispatchEvent(new InputEvent('input', {bubbles:true,isComposing:true}));
  });
  await page.waitForTimeout(260);
  assert.deepEqual(queries, []);
  await field.evaluate(el => {
    el.value = 'مدين';
    el.dispatchEvent(new CompositionEvent('compositionend', {bubbles:true}));
    el.dispatchEvent(new InputEvent('input', {bubbles:true}));
  });
  const arabic = page.getByRole('option', {name:'مدينة الأحلام'});
  await arabic.waitFor();
  assert.equal(await field.evaluate(el => getComputedStyle(el).direction), 'rtl');
  assert.equal(await arabic.evaluate(el => getComputedStyle(el).direction), 'rtl');
  assert.equal(await page.locator('#quick-options img').count(), 0);
  await page.getByRole('option', {name:'City Stories'}).tap();
  await page.locator('a.card-link[href*="city-stories"]:focus').waitFor();
  assert.deepEqual(queries, ['مدين']);
});

test('header drops stale suggestions, Escape dismisses them and a click respects the completed query', async t => {
  const page = await journeyPage(t);
  await page.goto(baseURL);
  const input = page.locator('#global-q');
  const options = page.locator('#quick-options');
  const slow = url => url.pathname === '/actions/search-suggestions' && url.searchParams.get('q') === 'city';
  let release;
  const gate = new Promise(resolve => { release = resolve; });
  await page.route(slow, async route => {
    await gate;
    try { await route.fulfill({json:['Stale result']}); } catch (_) { /* Aborted on edit. */ }
  });
  const first = page.waitForRequest(req => slow(new URL(req.url())));
  await input.fill('city');
  await first;
  await input.fill('the');
  await options.getByRole('option', {name:'The Last Horizon'}).waitFor();
  release();
  await input.press('ArrowUp');
  assert.equal(await options.locator('[aria-selected=true]').innerText(), 'After the Rain');
  await input.press('Escape');
  assert.equal(await input.inputValue(), 'the');
  assert.equal(await options.isHidden(), true);
  assert.equal(await input.getAttribute('aria-activedescendant'), null);
  await input.fill('aftr');
  await options.getByRole('option', {name:'After the Rain'}).click();
  await page.locator('a.card-link[href*="after-rain"]:focus').waitFor();
  assert.equal(new URL(page.url()).searchParams.get('q'), 'After the Rain');
  assert.equal(await options.isHidden(), true);
});

for (const phone of [false, true]) {
  test((phone ? 'phone' : 'desktop') + ' search → movie → player → same result and scroll position', async t => {
    const page = await journeyPage(t, phone ? {viewport:{width:390,height:844},isMobile:true,hasTouch:true} : {});
    const playback = [];
    page.on('request', req => {
      if (new URL(req.url()).pathname.startsWith('/watch/')) playback.push(req.resourceType());
    });
    await page.goto(baseURL);
    if (phone) {
      await page.locator('.compact-search').tap();
      await page.locator('#filter-q').fill('e');
    } else {
      await page.keyboard.press('/');
      await page.locator('#global-q:focus').fill('e');
      await page.keyboard.press('Enter');
    }
    await page.waitForURL(url => url.pathname === '/search' && url.searchParams.get('q') === 'e');
    const results = page.url();
    const movie = page.locator('.card[data-preview-kind="MOVIE"] .card-link').last();
    const target = await movie.getAttribute('href');
    await movie.evaluate(el => el.scrollIntoView({block:'center',behavior:'instant'}));
    const y = await page.evaluate(() => scrollY);
    assert.ok(y > 0);
    if (phone) await movie.tap(); else await movie.click();
    await page.waitForURL(baseURL + target);
    assert.equal((await page.locator('.detail-back a').innerText()).trim(), 'Search results');
    await page.locator('.hero-actions .primary:focus').press('Enter');
    await page.waitForURL('**/watch/**');
    assert.deepEqual(playback, ['document'], 'one request loads the player and its media policy');
    if (phone) await page.locator('.player-back').tap();
    else await page.getByText('Details', {exact:true}).click();
    await page.waitForURL(baseURL + target);
    await page.locator('.hero-actions .primary:focus').waitFor();
    if (phone) await page.locator('.detail-back a').tap(); else await page.keyboard.press('Escape');
    await page.waitForURL(results);
    await until(page, ({target,y}) => document.activeElement?.getAttribute('href') === target &&
      Math.abs(scrollY-y) <= 1, {target,y});
    assert.equal(await page.locator('#filter-q').inputValue(), 'e');
    assert.equal(await page.locator('#filter-category').inputValue(), '');
    assert.equal(await page.locator('.card[data-selected] .card-link').getAttribute('href'), target);
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
    await page.goBack();
    await page.waitForURL(baseURL + '/');
    await page.locator('.home-page .rail').first().waitFor();
    await page.goForward();
    await page.waitForURL(results);
    await page.locator('.card-link:focus').waitFor();
    assert.equal(await page.locator(':focus').getAttribute('href'), target);
  });
}

test('Home restores the original shelf and horizontal position on a phone', async t => {
  const page = await journeyPage(t, {viewport:{width:390,height:640},isMobile:true,hasTouch:true});
  await page.goto(baseURL);
  const rail = page.locator('.rail-track').nth(1);
  const target = rail.locator('.card-link').last();
  const href = await target.getAttribute('href');
  await page.evaluate(() => document.fonts.ready);
  await target.evaluate(link => link.scrollIntoView({block:'center',inline:'end',behavior:'instant'}));
  const before = await rail.evaluate(track => [track.scrollLeft, scrollY]);
  assert.ok(before.every(offset => offset > 0));
  await target.tap();
  await page.waitForURL(baseURL + href);
  await page.locator('.detail-back a').tap();
  await page.waitForURL(baseURL + '/');
  await rail.locator('.card-link:focus').waitFor();
  assert.equal(await page.locator(':focus').getAttribute('href'), href);
  // Lazy shelf layout can anchor the document after the first scroll.
  // Do not accept a fleeting match on the first frame.
  await page.evaluate(async () => {
    await document.fonts.ready;
    for (let i = 0; i < 3; i++) await new Promise(requestAnimationFrame);
  });
  await until(page, ([left,y]) => Math.abs(scrollY-y) <= 1 &&
    Math.abs(document.activeElement.closest('.rail-track').scrollLeft-left) <= 1, before);
});

test('phone Sport returns to its match, then to More without retracing league changes', async t => {
  const page = await journeyPage(t, {viewport:{width:390,height:844},isMobile:true,hasTouch:true});
  await page.goto(baseURL);
  await page.locator('.nav-more').tap();
  await page.locator('#more-menu a[href="/sports"]').tap();
  await page.waitForURL(baseURL + '/sports');
  const league = page.locator('#sports-league');
  for (const name of ['champions league','premier league']) {
    await league.selectOption('name:' + name);
    await page.waitForURL(url => url.searchParams.get('league') === 'name:' + name);
  }
  const matches = page.url();
  const action = page.locator('.fixture a');
  const id = await action.getAttribute('data-play-id');
  assert.ok(id);
  await action.tap();
  await page.waitForURL('**/watch/**');
  await page.locator('.player-back').tap();
  await page.waitForURL(matches);
  assert.equal(await page.locator('.fixture a:focus').getAttribute('data-play-id'), id);
  assert.equal(await league.inputValue(), 'name:premier league');
  await page.goBack();
  await page.waitForURL(baseURL + '/');
  await page.locator('.nav-more:focus').waitFor();
  assert.ok(await page.locator('#more-menu').isHidden());
});

// Give the demo a native track list and an authenticated preferences endpoint.
// The real menu, templates, focus handlers and requests run in the browser.
async function episodeWithTracks(t, prefs, options = {viewport:{width:320,height:568},isMobile:true,hasTouch:true}) {
  const page = await journeyPage(t, options);
  const requests = [];
  await page.addInitScript(() => {
    const audioTracks = [
      {language:'en', enabled:true, kind:'main'},
      {language:'ar', enabled:false, kind:'commentary'},
      {language:'ara', enabled:false, kind:'main'},
      {language:'und', enabled:false, label:'Alternate'},
    ];
    const textTracks = [
      {language:'en', kind:'metadata', mode:'hidden'},
      {language:'fr', kind:'captions', mode:'showing'},
      {language:'en-GB', kind:'subtitles', mode:'disabled'},
    ];
    Object.defineProperties(HTMLVideoElement.prototype, {
      audioTracks:{get:() => audioTracks}, textTracks:{get:() => textTracks},
    });
  });
  await page.route('**/watch/**', async route => {
    const response = await route.fetch();
    const body = (await response.text()).replace('data-source=""', 'data-source="" data-preferences="/actions/preferences/fixture"')
      .replace(/data-csrf="[^"]*"/g,'data-csrf="test-token"');
    await route.fulfill({response, body});
  });
  await page.route('**/actions/preferences/fixture', async route => {
    const request = route.request();
    requests.push(request);
    if (request.method() === 'GET') await route.fulfill({json:await prefs});
    else await route.fulfill({status:204});
  });
  await page.goto(baseURL + '/watch/demo:series:northern-lights:e2?series=demo%3Aseries%3Anorthern-lights&season=1');
  assert.equal(requests.length, 0, 'no extra catalog request before alternate tracks are known');
  await page.locator('video').evaluate(video => video.dispatchEvent(new Event('loadedmetadata')));
  await page.locator('[data-tracks-open]').waitFor();
  return {page, requests};
}

test('a phone can pick alternate tracks, keep playback controls visible, and return focus without leaving the episode', async t => {
  const {page,requests} = await episodeWithTracks(t, {audio:{language:'ar'}, subtitle:'en'});
  const opener = page.locator('[data-tracks-open]');
  const dialog = page.locator('[data-tracks]');
  await until(page, () => {
    const v = document.querySelector('video');
    return v.audioTracks[2].enabled && v.textTracks[2].mode === 'showing';
  });
  await opener.tap();
  const audio = dialog.locator('[data-tracks-group=audio] button');
  const captions = dialog.locator('[data-tracks-group=subtitle] button');
  assert.equal(await audio.nth(2).getAttribute('aria-pressed'), 'true', 'avoid the commentary track');
  assert.equal(await captions.count(), 3, 'Off and two subtitle tracks, no metadata');
  assert.equal(await audio.nth(2).evaluate(el => document.activeElement === el), true);
  for (const viewport of [{width:320,height:568},{width:390,height:844},{width:320,height:280},{width:400,height:320},{width:480,height:320},{width:568,height:320}]) {
    await page.setViewportSize(viewport);
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
    assert.ok(await dialog.evaluate(el => el.scrollWidth <= el.clientWidth && el.getBoundingClientRect().bottom <= innerHeight));
    const actions = page.locator('.player-actions .button');
    assert.equal(await actions.count(), 4);
    assert.ok((await page.locator('.player-title').boundingBox()).width >= 48, 'keep title at ' + viewport.width);
    assert.ok((await page.locator('.player-back').boundingBox()).width >= 44);
    assert.ok(await actions.evaluateAll(nodes => nodes.every(el => el.scrollWidth <= el.clientWidth + 1 &&
      el.getBoundingClientRect().right <= innerWidth)), 'all header actions fit at ' + viewport.width);
  }
  await audio.first().tap();
  await captions.first().tap();
  await dialog.getByText('Saved for this title.').waitFor();
  assert.deepEqual(requests.map(r => r.method()), ['GET','POST','POST']);
  const saved = requests.slice(1).map(r => r.postDataJSON());
  assert.ok(requests.slice(1).every(r => r.headers()['x-csrf-token'] === 'test-token'));
  assert.deepEqual(saved.map(({changed_at,...body}) => body), [
    {kind:'audio',language:'en',commentary:false,description:false,channels:0}, {kind:'subtitle',language:'off'}
  ]);
  assert.equal(await page.locator('video').evaluate(v => v.textTracks[0].mode), 'hidden');
  await audio.last().tap();
  await dialog.getByText(/applies to this video only/).waitFor();
  await page.keyboard.press('Escape');
  await page.locator('[data-tracks-open]:focus').waitFor();
  assert.equal(requests.length, 3, 'a file-specific unlabeled track stays on this video');
  await opener.tap();
  await dialog.getByRole('button', {name:'Done'}).tap();
  await page.locator('[data-tracks-open]:focus').waitFor();
  assert.match(page.url(), /\/watch\//);
});

test('full screen keeps the same player and Back exits it before leaving playback', async t => {
  const {page} = await episodeWithTracks(t, {}, {});
  const screen = page.locator('[data-screen]');
  const video = page.locator('video');
  const url = page.url();
  await video.evaluate(v => { window.startedVideo = v; });
  await screen.focus();
  await screen.click();
  await page.locator('.player-page:fullscreen video:focus').waitFor();
  assert.equal(await screen.getAttribute('aria-pressed'), 'true');
  assert.equal(await video.evaluate(v => v.getBoundingClientRect().height === innerHeight), true);
  await page.locator('[data-tracks-open]').click();
  await page.locator('[data-tracks-close]').click();
  await page.locator('[data-tracks-open]:focus').waitFor();
  await page.locator('.player-back').click();
  await until(page, () => !document.fullscreenElement);
  assert.equal(page.url(), url);
  await page.keyboard.press('f');
  await page.locator('.player-page:fullscreen').waitFor();
  await page.keyboard.press('Escape');
  await until(page, () => !document.fullscreenElement);
  assert.equal(await video.evaluate(v => v === window.startedVideo), true);
  assert.equal(page.url(), url);
  await page.locator('.player-back').click();
  await page.waitForURL('**/media/**');
});

test('TV Back closes Tracks, then fullscreen, without losing focus or leaving playback', async t => {
  const {page} = await episodeWithTracks(t, {}, {userAgent:'Mozilla/5.0 (SMART-TV; Tizen 9.0)'});
  const back = () => page.evaluate(() => document.activeElement.dispatchEvent(new KeyboardEvent('keydown', {
    key:'Unidentified',keyCode:10009,bubbles:true,cancelable:true
  })));
  await page.locator('[data-screen]').focus();
  await page.keyboard.press('Enter');
  await page.locator('.player-page:fullscreen video:focus').waitFor();
  await page.locator('[data-tracks-open]').focus();
  await page.keyboard.press('Enter');
  await page.locator('dialog[open]').waitFor();
  await back();
  await page.locator('.player-page:fullscreen [data-tracks-open]:focus').waitFor();
  await back();
  await page.locator('[data-screen][aria-pressed=false]:focus').waitFor();
  assert.match(page.url(), /\/watch\//);
});

test('a late cross-source preference never overwrites the viewer’s new choice', async t => {
  let resolve;
  const pending = new Promise(done => { resolve = done; });
  const {page,requests} = await episodeWithTracks(t, pending);
  await page.locator('[data-tracks-open]').tap();
  await page.locator('[data-tracks-group=audio] button').nth(1).tap();
  await page.getByText('Saved for this title.').waitFor();
  resolve({audio:{language:'ar',commentary:false}, subtitle:'off'});
  await until(page, () => document.querySelector('video').textTracks[1].mode === 'disabled');
  assert.deepEqual(await page.locator('video').evaluate(v => v.audioTracks.map(t => t.enabled)), [false,true,false,false]);
  assert.equal(requests.length, 2);
  assert.equal(requests[1].postDataJSON().commentary, true);
});

test('Details restores a shared rating in place and pressing it again clears it', async t => {
  const page = await journeyPage(t);
  let reads = 0;
  await page.route('**/actions/preferences/fixture?fields=rating', route => {
    reads++;
    return route.fulfill({json:{rating:'loved_it'}});
  });
  await page.route('**/media/demo:movie:city-stories', async route => {
    const response = await route.fetch();
    const form = '<form data-rating-id="fixture"><button data-rating="loved_it" value="loved_it">Loved it</button>' +
      '<button data-rating="liked_it" aria-pressed="true" value="clear_rating">Liked it</button></form>';
    await route.fulfill({response,body:(await response.text()).replace('</main>', form + '</main>')});
  });
  await page.goto(baseURL + '/media/demo:movie:city-stories');
  const chosen = page.locator('[data-rating=loved_it][aria-pressed=true]');
  await chosen.waitFor();
  assert.equal(await chosen.getAttribute('value'), 'clear_rating');
  assert.equal(await page.locator('[data-rating=liked_it]').getAttribute('value'), 'liked_it');
  assert.equal(reads, 1);
});

test('a playback failure on a small phone leaves Retry, the message and Back accessible', async t => {
  const page = await journeyPage(t, {viewport:{width:320,height:568},isMobile:true,hasTouch:true});
  const series = 'demo%3Aseries%3Anorthern-lights';
  await page.goto(baseURL + '/watch/demo:series:northern-lights:e2?series=' + series + '&season=1');
  await page.bringToFront();
  const video = page.locator('video');
  await video.focus();
  // The first failure can switch from native playback to HLS.
  await video.evaluate(el => { el.dispatchEvent(new Event('error')); el.dispatchEvent(new Event('error')); });
  await page.locator('.player-retry button:focus').waitFor();
  for (const viewport of [{width:320,height:568},{width:568,height:320}]) {
    await page.setViewportSize(viewport);
    const frame = await video.boundingBox();
    const status = await page.locator('.player-status').boundingBox();
    const retry = await page.locator('.player-retry button').boundingBox();
    assert.ok(frame.y + frame.height <= viewport.height);
    assert.ok(frame.y <= status.y && status.y + status.height <= retry.y);
    assert.ok(retry.y + retry.height <= frame.y + frame.height);
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
  }
  const back = page.locator('.player-back');
  const details = await back.getAttribute('href');
  await back.tap();
  await page.waitForURL(baseURL + details);
});

test('Enter waits for the right result, query edits retain the type, and Up returns to search', async t => {
  const page = await journeyPage(t);
  const requests = [];
  page.on('request', req => {
    if (req.resourceType() === 'xhr' && new URL(req.url()).pathname === '/search')
      requests.push([new URL(req.url()).searchParams, req.headers()['x-openiptv-results-only']]);
  });
  await page.goto(baseURL + '/search');
  const category = page.locator('#filter-category');
  await category.selectOption('featured');
  await page.waitForURL(url => url.searchParams.get('category_id') === 'featured');
  await page.locator('#filter-type').selectOption('MOVIE');
  await page.waitForURL(url => url.searchParams.get('type') === 'MOVIE');
  assert.equal(await category.inputValue(), '');
  assert.equal(requests.at(-1)[0].get('category_id'), '');
  assert.equal(requests.at(-1)[1], undefined);
  assert.match(await page.locator('#filter-q').getAttribute('placeholder'), /movie/i);
  await page.locator('#filter-q').fill('rain');
  await page.keyboard.press('Enter');
  await page.locator('.card-link:focus', {hasText:'After the Rain'}).waitFor();
  assert.equal(requests.at(-1)[1], 'true');
  assert.equal(await page.locator('#global-q').inputValue(), 'rain');
  await page.keyboard.press('ArrowUp');
  await page.locator('#filter-q:focus').waitFor();
  await page.keyboard.press('ArrowDown');
  await page.keyboard.press('Enter');
  await page.locator('.detail-page h1', {hasText:'After the Rain'}).waitFor();
  await page.keyboard.press('Escape');
  await page.locator('.card-link:focus').waitFor();
  assert.equal(await page.locator('#filter-type').inputValue(), 'MOVIE');
  assert.equal(await page.locator('#filter-q').inputValue(), 'rain');
});

test('a favorite updates the confirmed copies in place and preserves each card’s title and focus', async t => {
  const page = await journeyPage(t);
  await page.goto(baseURL + '/movies');
  const cards = page.locator('.card');
  const ids = await cards.evaluateAll(rows => rows.map(row => row.dataset.cardId));
  const linked = cards.nth(1), sibling = linked.locator('.card-action button');
  const title = await linked.locator('h3').textContent();
  const unrelated = cards.nth(2).locator('.card-action button');
  const original = await unrelated.textContent();
  await page.route('**/actions/favorite/**', async route => {
    const response = await route.fetch();
    const membership = JSON.stringify(ids.slice(0,2)).replaceAll('"','&quot;');
    await route.fulfill({response,body:(await response.text()).replace('class="card-action"', 'class="card-action" data-favorite-copies="'+membership+'"')});
  });
  const button = cards.first().locator('.card-action button');
  await button.focus();
  await page.keyboard.press('Enter');
  await page.locator('.card-action button:focus', {hasText:'★'}).waitFor();
  assert.equal(await sibling.textContent(),'★');
  assert.equal(await sibling.getAttribute('aria-label'),'Remove '+title+' from favorites');
  assert.equal(await linked.locator('input[name="action"]').inputValue(),'remove');
  assert.equal(await unrelated.textContent(), original);
  await page.keyboard.press('Enter');
  await page.locator('.card-action button:focus', {hasText:'☆'}).waitFor();
  assert.equal(await sibling.textContent(),'☆');
  assert.equal(await sibling.getAttribute('aria-label'),'Add '+title+' to favorites');
});

test('a misspelled prefix offers a completion, keeps filters and opens the matching result once', async t => {
  const page = await journeyPage(t);
  await page.goto(baseURL + '/search?type=MOVIE&sort=rating');
  const input = page.locator('#filter-q');
  await input.fill('ctiy sto');
  const hint = page.getByRole('navigation', {name:'Search suggestions'}).getByRole('link', {name:'City Stories'});
  await hint.waitFor();
  assert.equal(await page.locator('[data-suggestion]').count(), 1);
  const requests = [];
  page.on('request', req => {
    if (req.resourceType() === 'xhr' && new URL(req.url()).pathname === '/search') requests.push(req.url());
  });
  await hint.click();
  await page.locator('.card-link:focus', {hasText:'City Stories'}).waitFor();
  assert.equal(await input.inputValue(), 'City Stories');
  assert.equal(await page.locator('[data-suggestion]').count(), 0);
  assert.equal(await page.locator('#filter-type').inputValue(), 'MOVIE');
  assert.equal(await page.locator('#filter-sort').inputValue(), 'rating');
  await page.keyboard.press('Enter');
  await page.locator('.detail-page h1', {hasText:'City Stories'}).waitFor();
  assert.equal(requests.length, 1);
  await page.keyboard.press('Escape');
  await page.locator('.card-link:focus', {hasText:'City Stories'}).waitFor();
  assert.equal(await input.inputValue(), 'City Stories');
});

test('editing cancels stale results immediately and Enter sends the new query exactly once', async t => {
  const page = await journeyPage(t);
  await page.goto(baseURL + '/search');
  const input = page.locator('#filter-q');
  let release;
  const held = new Promise(resolve => { release = resolve; });
  const stale = url => url.pathname === '/search' && url.searchParams.get('q') === 'city';
  await page.route(stale, async route => { await held; await route.continue(); });
  const cancelled = page.waitForEvent('requestfailed', r => stale(new URL(r.url())));
  await input.fill('city');
  await page.locator('#browse-results-shell[aria-busy]').waitFor();
  try {
    const flushed = await input.evaluate(el => {
      window.searchReads = [];
      el.form.addEventListener('htmx:beforeRequest', () => window.searchReads.push(el.value));
      el.value = 'rain';
      el.dispatchEvent(new InputEvent('input', {bubbles:true}));
      const cancelled = !document.querySelector('#browse-results-shell[aria-busy]');
      // Check synchronous dispatch without tying the test to network speed.
      for (const key of ['Enter','ArrowDown']) {
        el.dispatchEvent(new KeyboardEvent('keydown', {key,bubbles:true,cancelable:true}));
      }
      return {cancelled, reads:window.searchReads};
    });
    assert.deepEqual(flushed, {cancelled:true, reads:['rain']});
  } finally { release(); }
  await cancelled;
  await page.locator('.card-link:focus', {hasText:'After the Rain'}).waitFor();
  await page.waitForTimeout(260);
  assert.deepEqual(await page.evaluate(() => window.searchReads), ['rain']);
  assert.equal(new URL(page.url()).searchParams.get('q'), 'rain');
});

test('composition waits for committed text and a suggested title can be edited back to the prefix', async t => {
  const page = await journeyPage(t);
  await page.goto(baseURL + '/search?type=MOVIE');
  const input = page.locator('#filter-q');
  const reads = [];
  page.on('request', req => {
    const url = new URL(req.url());
    if (req.resourceType() === 'xhr' && url.pathname === '/search') reads.push(url.searchParams.get('q'));
  });
  await input.evaluate(el => {
    el.dispatchEvent(new CompositionEvent('compositionstart',{bubbles:true}));
    el.value = 'cit';
    el.dispatchEvent(new InputEvent('input',{bubbles:true,isComposing:true}));
  });
  await page.waitForTimeout(260);
  assert.deepEqual(reads, []);
  await input.evaluate(el => {
    el.value = 'city';
    el.dispatchEvent(new CompositionEvent('compositionend',{bubbles:true,data:'city'}));
    el.dispatchEvent(new InputEvent('input',{bubbles:true}));
  });
  const choice = page.getByRole('link', {name:'City Stories',exact:true}).and(page.locator('[data-suggestion]'));
  await choice.click();
  await page.locator('.card-link:focus', {hasText:'City Stories'}).waitFor();
  await input.fill('city');
  await choice.waitFor();
  assert.deepEqual(reads, ['city','City Stories','city']);
});

test('an unfinished filter cannot navigate away from a newer section', async t => {
  const page = await journeyPage(t);
  await page.goto(baseURL + '/search');
  let release;
  const gate = new Promise(resolve => { release = resolve; });
  const delayed = url => url.pathname === '/search' && url.searchParams.get('q') === 'rain';
  await page.route(delayed, async route => { await gate; await route.continue(); });
  const started = page.waitForRequest(r => delayed(new URL(r.url())));
  const cancelled = page.waitForEvent('requestfailed', r => delayed(new URL(r.url())));
  await page.locator('#filter-q').fill('rain');
  await started;
  await page.locator('nav a[href="/movies"]').click();
  release();
  await cancelled;
  await page.waitForURL('**/movies');
  await page.locator('.browse-heading h1', {hasText:'Movies'}).waitFor();
  await until(page, () => !document.querySelector('[aria-busy],#loading-bar.htmx-request'));
  assert.equal(await page.locator('#filter-q').inputValue(), '');
});

test('the Home preview follows the selected channel for Details and for Watch', async t => {
  const page = await journeyPage(t);
  await page.goto(baseURL);
  await page.bringToFront();
  const selected = page.locator('.card[data-preview-kind="LIVE"]').last();
  const watch = await selected.locator('.card-link').getAttribute('href');
  const details = await selected.getAttribute('data-preview-details');
  await selected.locator('.card-link').focus();
  await until(page, url => document.querySelector('[data-preview-open]').pathname === url, watch);
  await page.locator('[data-preview-details-link]').click();
  await page.waitForURL(baseURL + details);
  assert.equal((await page.locator('.detail-back a').innerText()).trim(), 'Home');
  await page.locator('.detail-back a').click();
  await page.waitForURL(baseURL + '/');
  await page.locator('[data-preview-details-link]:focus').waitFor();
  await page.locator('[data-preview-open]').click();
  await page.waitForURL(baseURL + watch);
  await page.keyboard.press('Escape');
  await page.waitForURL(baseURL + '/');
  await page.locator('[data-preview-open]:focus').waitFor();
  assert.equal(await page.locator('[data-preview-open]').evaluate(a => a.pathname), watch);
});

test('Browse episodes and Next do not add extra steps on the way back to the series', async t => {
  const page = await journeyPage(t);
  await page.goto(baseURL + '/series');
  await page.locator('.card-link').first().click();
  await page.locator('.hero-actions a[href="#episodes"]').click();
  const series = page.url();
  const episode = page.locator('#episodes-shell article a').first();
  const first = await episode.getAttribute('href');
  assert.equal(await page.locator(':focus').getAttribute('href'), first);
  assert.equal(new URL(series).hash, '');
  await page.keyboard.press('Enter');
  await page.waitForURL(baseURL + first);
  const next = page.locator('.player-ep-nav', {hasText:'Next'});
  const second = await next.getAttribute('href');
  await next.click();
  await page.waitForURL(baseURL + second);
  await page.locator('.player-back').click();
  await page.waitForURL(series);
  await page.locator('#episodes-shell a:focus').waitFor();
  assert.equal(await page.locator(':focus').getAttribute('href'), first);
  await page.goBack();
  await page.waitForURL(baseURL + '/series');
});
