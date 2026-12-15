const {test, before, after} = require('node:test');
const assert = require('node:assert/strict');
const {chromium} = require('playwright');
const {PNG} = require('pngjs');
const jsQR = require('jsqr');
const base = process.env.OPENIPTV_DEVICE_TEST_URL;
const issuer = process.env.OPENIPTV_DEVICE_ISSUER;
const tvUA = 'Mozilla/5.0 (SMART-TV; LINUX; Tizen 9.0) AppleWebKit/537.36 Chrome/120.0.0.0 TV Safari/537.36';
let browser;
before(async () => { browser = await chromium.launch({headless: true}); });
after(async () => { await browser?.close(); });

async function client(t, tv = false) {
  const context = await browser.newContext({viewport: tv ? {width: 1920, height: 1080} : {width: 390, height: 844}, ...(tv ? {userAgent: tvUA} : {})});
  t.after(() => context.close());
  const page = await context.newPage();
  page.setDefaultTimeout(15000);
  const errors = [];
  page.on('pageerror', e => errors.push(e.message));
  t.after(() => assert.deepEqual(errors, []));
  await page.route('**/*', route => {
    const u = route.request().url();
    if (u.startsWith('https://catalog.example.invalid/account/portal/providers')) return route.fulfill({status: 302, headers: {location: issuer + '/setup'}});
    if (u.startsWith(base + '/') || u.startsWith(issuer + '/')) return route.continue();
    return route.abort();
  });
  return page;
}
async function scan(page) {
  const image = page.locator('[data-device-qr]');
  await image.waitFor({state: 'visible'});
  await image.evaluate(img => img.decode());
  const shot = await image.screenshot();
  const png = PNG.sync.read(shot);
  const qr = jsQR(new Uint8ClampedArray(png.data), png.width, png.height);
  assert.ok(qr, 'the rendered QR is decodable');
  assert.ok(qr.data.startsWith(issuer + '/realms/openiptv/device?user_code='));
  assert.ok(!qr.data.includes('private-'));
  return qr.data;
}

test('Samsung: scan, approve on phone, save provider, automatically open original screen', async t => {
  const tv = await client(t, true), phone = await client(t);
  await tv.goto(base + '/auth/login?return_to=%2Fsettings');
  await tv.waitForURL('**/auth/device?*');
  const qr = await scan(tv);
  const code = await tv.locator('[data-device-code]').textContent();
  await tv.reload();
  assert.equal(await scan(tv), qr, 'reload keeps the active code');
  const rect = await tv.locator('[data-device-qr]').boundingBox();
  assert.ok(rect.width >= 300 && rect.y + rect.height <= 1080, 'QR fits the TV screen');
  // Exercise the existing remote controller on the new screen.
  await tv.keyboard.press('ArrowDown');
  assert.ok(await tv.locator(':focus').count());
  await phone.goto(qr);
  assert.ok((await phone.locator('body').textContent()).includes(code));
  await phone.getByRole('button', {name: 'Approve', exact: true}).click();
  await phone.waitForURL(issuer + '/setup');
  await tv.getByRole('heading', {name: 'Finish setup on your phone'}).waitFor();
  assert.equal((await tv.context().cookies()).some(c => c.name === '__Host-openiptv_session'), false);
  await phone.getByRole('button', {name: 'Save provider'}).click();
  await tv.waitForURL(base + '/settings');
  assert.ok(await tv.getByRole('link', {name: 'Settings for QR Test Viewer'}).count());
  assert.equal((await phone.context().cookies(base)).some(c => c.name === '__Host-openiptv_session'), false, 'phone never receives the TV session');
});

test('web: interrupted request recovers; denial hides the QR and a new code replaces it', async t => {
  const web = await client(t), phone = await client(t);
  let first = true;
  await web.route('**/auth/device/poll', route => {
    if (first) { first = false; return route.abort(); }
    return route.fallback();
  });
  await web.goto(base + '/auth/device');
  await web.getByRole('status').filter({hasText: 'Connection interrupted'}).waitFor();
  const qr = await scan(web);
  assert.equal(await web.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true, 'fits a phone-sized web browser');
  await phone.goto(qr);
  await phone.getByRole('button', {name: 'Deny', exact: true}).click();
  await phone.waitForURL('**/device/status?error=access_denied');
  await web.getByRole('heading', {name: 'Sign-in was declined'}).waitFor();
  assert.equal(await web.locator('[data-device-qr]').isVisible(), false);
  await web.getByRole('button', {name: 'Get a new code'}).click();
  assert.notEqual(await scan(web), qr);
  await web.getByRole('button', {name: 'Cancel', exact: true}).click();
  await web.waitForURL(base + '/');
  assert.equal((await web.context().cookies()).some(c => c.name === '__Host-openiptv_device'), false);
});

test('a lost server attempt offers recovery without posting an expired capability', async t => {
  const page = await client(t);
  let missing = true;
  await page.route('**/auth/device/poll', route => missing ? route.fulfill({status: 410, body: 'Expired'}) : route.fallback());
  await page.goto(base + '/auth/device');
  await page.getByRole('heading', {name: 'This code has expired'}).waitFor();
  missing = false;
  await page.getByRole('link', {name: 'Get a new code', exact: true}).click();
  await scan(page);
});
