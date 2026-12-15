const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const script = fs.readFileSync(require('node:path').join(__dirname, '../static/player.js'), 'utf8');

class Element extends EventTarget {
  constructor() { super(); this.dataset = {}; this.hidden = true; this.textContent = ''; }
  emit(type, detail) { const event = new Event(type); event.detail = detail; this.dispatchEvent(event); }
  contains(element) { return element === this; }
  removeAttribute(name) { delete this[name]; }
  remove() {}
  focus() {}
}
function setup({ live = false, delivery = 'direct', playError, position = 0, nativeHLS = false, mediaSource = false, playActivity = '', endpoint = '', resolve } = {}) {
  const video = new Element(), root = new Element(), status = new Element(), retry = new Element(), button = new Element();
  Object.assign(video, { duration: 120, currentTime: 0, paused: false, load() {}, canPlayType() { return nativeHLS ? 'probably' : ''; }, play() { return playError ? Promise.reject({ name: playError }) : Promise.resolve(); } });
  Object.assign(root.dataset, { kind: live ? 'LIVE' : 'MOVIE', source: endpoint ? '' : '/stream/test', sourceEndpoint: endpoint, delivery, position: String(position), csrf: 'local-fixture', mediaId: 'fixture', hlsSource: '/static/hls.js', playActivity });
  const elements = { video, '.player-status': status, '[data-player-retry]': retry };
  root.querySelector = selector => elements[selector]; root.querySelectorAll = () => [];
  retry.querySelector = () => button;
  const doc = new Element(); doc.querySelector = () => root; doc.visibilityState = 'visible'; doc.hidden = false; doc.createElement = () => new Element(); doc.head = { appendChild() {} };
  const win = new Element(), saves = [], timers = new Map(), instances = [];
  let reloads = 0, nextTimer = 0, now = 0;
  class Hls {
    static Events = { ERROR: 'error', MANIFEST_PARSED: 'manifest' };
    static ErrorTypes = { NETWORK_ERROR: 'network', MEDIA_ERROR: 'media' };
    static isSupported() { return true; }
    constructor(config) { this.config = config; this.handlers = {}; this.starts = 0; this.recovers = 0; instances.push(this); }
    on(type, fn) { this.handlers[type] = fn; }
    emit(type, data) { this.handlers[type](null, data); }
    loadSource(url) { this.source = url; } attachMedia() {} startLoad() { this.starts++; } recoverMediaError() { this.recovers++; }
    stopLoad() { this.stopped = true; } destroy() { this.destroyed = true; }
  }
  const MediaSource = mediaSource ? {isTypeSupported: () => true} : undefined;
  vm.runInNewContext(script, { URL, AbortController, document: doc, window: { Hls, MediaSource }, Hls, performance: {now: () => now}, location: { reload() { reloads++; } },
    addEventListener: win.addEventListener.bind(win), removeEventListener: win.removeEventListener.bind(win),
    fetch: (url, options) => { if (url === endpoint) return resolve(options); saves.push(JSON.parse(options.body)); return Promise.resolve({ ok: true }); },
    setTimeout: callback => { timers.set(++nextTimer, callback); return nextTimer; }, clearTimeout: id => timers.delete(id),
  });
  return { tick: milliseconds => { now += milliseconds; }, video, root, status, retry, button, doc, win, saves, timers, instances, Hls, reloads: () => reloads };
}
const flush = () => new Promise(resolve => setImmediate(resolve));

test('a codec failure is not described as an autoplay permission prompt', async () => {
  const p = setup({ playError: 'NotSupportedError' }); await flush();
  assert.match(p.status.textContent, /could not be played/); assert.equal(p.retry.hidden, false);
  p.button.emit('click'); assert.equal(p.reloads(), 1);
});
test('blocked autoplay offers the native play control', async () => {
  const p = setup({ playError: 'NotAllowedError' }); await flush();
  assert.equal(p.status.textContent, 'Press play to start'); assert.equal(p.retry.hidden, true);
});
test('an unusable HLS manifest offers Retry without waiting on a paused video', () => {
  for (const [details, message] of [
    ['manifestIncompatibleCodecsError', /video format/], ['manifestParsingError', /playlist/],
    ['manifestLoadError', /playlist/], ['manifestLoadTimeOut', /playlist/],
  ]) {
    const p = setup({delivery:'hls'}), engine = p.instances[0];
    p.video.paused = true;
    const failure = {details, type:details.includes('Codecs') ? 'media' : 'network'};
    engine.emit('error', {...failure, fatal:false});
    assert.equal(p.retry.hidden, true);
    engine.emit('error', {...failure, fatal:true});
    assert.match(p.status.textContent, message);
    assert.equal(p.status.dataset.state, '');
    assert.equal(p.retry.hidden, false);
    assert.equal(engine.stopped, true);
    assert.equal(engine.recovers + engine.starts, 0);
  }
  const p = setup({delivery:'hls',nativeHLS:true,mediaSource:true});
  p.instances[0].emit('error', {type:'media',fatal:true,details:'manifestIncompatibleCodecsError'});
  assert.equal(p.instances[0].destroyed, true);
  assert.equal(p.video.src, '/stream/test');
  assert.equal(p.retry.hidden, true);
});
test('an autoplay rejection cannot conceal an earlier stream failure', async () => {
  const p = setup({ playError: 'NotAllowedError' }); p.video.emit('error'); await flush();
  assert.match(p.status.textContent, /Stream unavailable/); assert.equal(p.retry.hidden, false);
});
test('a stalled stream offers retry and resumed playback clears the error', () => {
  const p = setup(); p.video.emit('waiting');
  assert.equal(p.timers.size, 1);
  for (const timeout of [...p.timers.values()]) timeout();
  assert.match(p.status.textContent, /taking too long/); assert.equal(p.retry.hidden, false);
  p.video.emit('waiting');
  assert.match(p.status.textContent, /taking too long/);
  p.video.emit('playing');
  assert.equal(p.status.textContent, ''); assert.equal(p.retry.hidden, true); assert.equal(p.timers.size, 0);
});
test('a network stall cannot put Retry over advancing native video', () => {
  const p = setup({delivery:'hls', nativeHLS:true});
  p.video.emit('playing');
  p.video.readyState = 4;
  p.video.emit('stalled');
  assert.equal(p.timers.size, 0);
  assert.equal(p.status.textContent, '');

  p.video.readyState = 2;
  p.video.emit('stalled');
  assert.equal(p.status.textContent, 'Buffering…');
  p.video.emit('timeupdate');
  assert.equal(p.timers.size, 1, 'a stationary clock is still stalled');
  p.video.readyState = 3;
  p.video.currentTime += 0.5;
  p.video.emit('timeupdate');
  assert.equal(p.status.textContent, '');
  assert.equal(p.timers.size, 0);
  p.video.emit('waiting');
  p.video.currentTime += 4;
  for (const timeout of [...p.timers.values()]) timeout();
  assert.equal(p.retry.hidden, true, 'the timeout checks playback even when a timeupdate is delayed');
  assert.equal(p.status.textContent, '');
  assert.equal(p.timers.size, 0);
});
test('a late HLS reconnect cannot replace the error while Retry is visible', () => {
  const p = setup({ delivery: 'hls' });
  p.video.emit('error');
  p.instances[0].emit('error', { fatal: true, type: 'network' });
  assert.match(p.status.textContent, /Stream unavailable/);
  assert.equal(p.retry.hidden, false);
  p.video.emit('playing');
  assert.equal(p.status.textContent, '');
  assert.equal(p.retry.hidden, true);
});
test('VOD tries the track-capable player and can switch back to native exactly once before playback', () => {
  const options = {delivery:'hls', nativeHLS:true, mediaSource:true};
  for (const failure of ['engine', 'video']) {
    const p = setup(options), engine = p.instances[0];
    assert.equal(engine.source, '/stream/test');
    if (failure === 'engine') engine.emit('error', {fatal:true, type:'network'});
    else p.video.emit('error');
    assert.equal(engine.destroyed, true);
    assert.equal(p.video.src, '/stream/test');
    engine.emit('error', {fatal:true, type:'media'});
    assert.equal(p.retry.hidden, true);
    p.video.emit('error');
    assert.equal(p.retry.hidden, false);
    assert.equal(p.instances.length, 1);
  }
  const active = setup(options);
  active.video.emit('playing');
  active.instances[0].emit('error', {fatal:true, type:'network'});
  assert.equal(active.instances[0].starts, 1, 'recover within the current playing stream');
  assert.equal(setup({...options, live:true}).instances.length, 0);
  assert.equal(setup({...options, delivery:'direct'}).instances.length, 0);
});
test('live playlists with finite windows do not overwrite viewing progress', () => {
  const p = setup({ live: true }); p.video.emit('timeupdate'); p.video.emit('pause'); p.win.emit('pagehide');
  assert.equal(p.saves.length, 0);
});
test('one departure sends one progress update and a new position still saves immediately', () => {
  const p = setup();
  p.video.currentTime = 20;
  p.video.emit('pause');
  p.video.currentTime = 31;
  p.video.emit('pause');
  p.doc.visibilityState = 'hidden';
  p.doc.emit('visibilitychange');
  p.win.emit('pagehide');
  assert.deepEqual(p.saves.map(update => update.position_ms), [20000, 31000]);
});
test('replay after completion saves subsequent pauses', () => {
  const p = setup(); p.video.currentTime = 120; p.video.emit('ended');
  assert.equal(p.saves.at(-1).completed, true);
  p.video.currentTime = 12; p.video.emit('playing'); p.video.emit('pause');
  assert.equal(p.saves.at(-1).completed, false); assert.equal(p.saves.at(-1).position_ms, 12000);
});
test('decoder recovery does not seek back to the initial resume point', () => {
  const p = setup({ position: 30000 }); p.video.emit('loadedmetadata'); assert.equal(p.video.currentTime, 30);
  p.video.currentTime = 65; p.video.emit('loadedmetadata'); assert.equal(p.video.currentTime, 65);
});
test('backgrounding checkpoints playback and bfcache return restores a playable page', () => {
  const p = setup(); p.video.currentTime = 42; p.doc.visibilityState = 'hidden'; p.doc.emit('visibilitychange');
  assert.equal(p.saves.at(-1).position_ms, 42000);
  p.win.emit('pagehide'); const event = new Event('pageshow'); event.persisted = true; p.win.dispatchEvent(event);
  assert.equal(p.reloads(), 1);
});
test('HLS recovery is bounded and cleanup cancels playback resources', () => {
  const p = setup({ delivery: 'hls' }), hls = p.instances[0];
  assert.equal(hls.config.lowLatencyMode, false); assert.equal(hls.config.capLevelToPlayerSize, true);
  for (let i = 0; i < 3; i++) hls.emit('error', { fatal: true, type: 'network' });
  assert.equal(hls.starts, 2); assert.equal(hls.stopped, true); assert.equal(p.retry.hidden, false);
  p.doc.emit('htmx:beforeCleanupElement', { elt: p.root }); assert.equal(hls.destroyed, true); assert.equal(p.timers.size, 0);
});
test('an extensionless HLS response can recover from a native media rejection', async () => {
  const p = setup({ delivery: 'auto', playError: 'NotSupportedError' }); await flush();
  assert.equal(p.instances.length, 1);
  p.video.emit('error'); assert.equal(p.instances.length, 1);
});
test('advertised native HLS support can fall back after a decoder failure', () => {
  const p = setup({ delivery: 'hls', nativeHLS: true, position: 30000 });
  assert.equal(p.instances.length, 0);
  p.video.emit('loadedmetadata'); p.video.currentTime = 65; p.video.emit('error');
  assert.equal(p.instances.length, 1);
  p.video.currentTime = 0; p.video.emit('loadedmetadata');
  assert.equal(p.video.currentTime, 65);
  p.video.currentTime = 90; p.video.emit('loadedmetadata');
  assert.equal(p.video.currentTime, 90);
});

test('signed-in playback counts time on advancing video, including live TV', () => {
  const p = setup({live: true, playActivity: 'signed-fixture'});
  p.video.readyState = 3;
  const advance = seconds => {
    for (let n = 0; n < seconds; n++) {
      p.tick(1000); p.video.currentTime++; p.video.emit('timeupdate');
    }
  };
  advance(4);
  p.video.emit('seeking'); p.video.currentTime += 400; p.tick(60000);
  p.video.emit('timeupdate'); advance(3);
  assert.deepEqual(p.saves.flat().map(s => s.action), ['playing']);
  advance(30);
  assert.deepEqual(p.saves.flat().map(s => s.action), ['playing', 'qualified']);
  p.win.emit('pagehide'); advance(5);
  assert.equal(p.saves.length, 2);
});

test('buffering and recovery mark loading state while playing, pausing, and errors clear it', async () => {
  const p = setup({ delivery: 'hls' });
  p.video.emit('waiting');
  assert.equal(p.status.textContent, 'Buffering…');
  assert.equal(p.status.dataset.state, 'loading');
  p.video.emit('pause');
  assert.equal(p.status.textContent, '');
  assert.equal(p.status.dataset.state, '');
  p.video.emit('waiting');
  assert.equal(p.status.dataset.state, 'loading');
  p.video.emit('playing');
  assert.equal(p.status.textContent, '');
  assert.equal(p.status.dataset.state, '');
  const hls = p.instances[0];
  hls.emit('error', { fatal: true, type: 'network' });
  assert.equal(p.status.textContent, 'Reconnecting…');
  assert.equal(p.status.dataset.state, 'loading');
  hls.emit('error', { fatal: true, type: 'network' });
  hls.emit('error', { fatal: true, type: 'network' });
  assert.equal(p.status.dataset.state, '');
  assert.equal(p.retry.hidden, false);
});


test('the viewer resolves a private source on Play and HLS loads the HTTPS origin directly', async () => {
  const url = 'https://provider.example/live/fixture.m3u8';
  const p = setup({ live: true, endpoint: '/watch/movie/source', resolve: async options => {
    assert.equal(options.method, 'POST'); assert.equal(options.mode, 'same-origin');
    assert.equal(options.credentials, 'same-origin'); assert.equal(options.cache, 'no-store');
    assert.equal(options.headers['X-CSRF-Token'], 'local-fixture');
    return {ok: true, json: async () => ({url, delivery:'hls'})};
  }});
  await flush();
  assert.equal(p.instances.length, 1); assert.equal(p.instances[0].source, url);
  p.instances[0].emit('error', {fatal:true, type:'network', details:'manifestLoadError'});
  assert.match(p.status.textContent, /HTTPS playback/); assert.equal(p.instances[0].starts, 0);
  assert.equal(p.retry.hidden, false);
});

test('a source resolution that finishes after leaving the player never starts a stream', async () => {
  let release, signal;
  const p = setup({endpoint:'/watch/episode/source', resolve: options => {
    signal = options.signal; return new Promise(done => { release = done; });
  }});
  p.win.emit('pagehide');
  assert.equal(signal.aborted, true);
  release({ok:true, json:async () => ({url:'https://provider.example/movie.mp4',delivery:'direct'})});
  await flush(); assert.equal(p.video.src, undefined); assert.equal(p.instances.length, 0);
});

test('a cleartext resolver response never reaches the media element', async () => {
  const p = setup({endpoint:'/watch/movie/source', resolve:async () => ({
    ok:true, json:async () => ({url:'http://provider.example/play.mp4',delivery:'direct'})
  })});
  await flush(); assert.equal(p.video.src, undefined); assert.match(p.status.textContent, /could not be opened/);
});
