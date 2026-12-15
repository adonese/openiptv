(() => {
  "use strict";
  let stop = () => {};
  function connect() {
    stop();
    const root = document.querySelector('[data-device-signin]');
    if (!root) return;
    const form = root.querySelector('[data-device-poll]');
    let phase = root.dataset.phase, expires = Number(root.dataset.expires), timer, clock, request, stopped = false;
    const active = () => !stopped && root.isConnected && ['starting', 'pending', 'provider'].includes(phase);
    const message = root.querySelector('[data-device-message]');
    function render(state) {
      phase = state.phase;
      if (state.expiresAt) expires = state.expiresAt;
      root.dataset.phase = phase;
      root.dataset.expires = String(expires);
      root.querySelector('[data-device-title]').textContent = state.title;
      message.textContent = state.message;
      const code = root.querySelector('[data-device-code]');
      code.textContent = state.userCode || '';
      code.hidden = !state.userCode;
      const image = root.querySelector('[data-device-qr]');
      if (state.qr && image.getAttribute('src') !== state.qr) {
        image.hidden = false;
        image.src = state.qr;
      }
      root.querySelector('[data-device-visual]').hidden = !state.qr;
      const address = root.querySelector('[data-device-address]');
      address.textContent = state.verificationURI || '';
      if (state.verificationURI) address.href = state.verificationURI;
      form.hidden = !active();
    }
    function expired(missing = false) {
      const lostFocus = root.contains(document.activeElement);
      render({phase: 'expired', title: 'This code has expired', message: 'Get a new code to continue on your phone.'});
      if (missing) {
        const recover = root.querySelector('[data-device-recover]');
        recover.hidden = false;
        root.querySelectorAll('form').forEach(item => { item.hidden = true; });
        if (lostFocus) (recover.querySelector('a,button') || recover).focus({preventScroll: true});
      } else if (lostFocus && form.contains(document.activeElement)) {
        root.querySelector('a[href],button:not([hidden])')?.focus({preventScroll: true});
      }
    }
    async function poll() {
      if (!active() || request) return;
      clearTimeout(timer);
      if (Date.now() >= expires * 1000) { expired(); return; }
      request = new AbortController();
      const timeout = setTimeout(() => request?.abort(), 20000);
      let delay = 5;
      try {
        const response = await fetch(form.action, {method: 'POST', credentials: 'same-origin',
          headers: {'Accept': 'application/json', 'Content-Type': 'application/x-www-form-urlencoded'},
          body: new URLSearchParams(new FormData(form)), signal: request.signal});
        if (stopped || !root.isConnected) return;
        if (response.status === 410 || response.status === 403) { expired(true); return; }
        if (!response.ok) throw new Error('Sign-in unavailable');
        const state = await response.json();
        if (state.phase === 'ready') {
          stop();
          // The server preserves the original local destination.
          const destination = new URL(state.redirect, location.origin);
          location.replace(destination.origin === location.origin ? destination.href : '/');
          return;
        }
        render(state);
        delay = Math.max(1, Math.min(Number(state.retryAfter) || 5, 300));
      } catch (_) {
        if (!stopped) message.textContent = 'Connection interrupted. Keep this screen open; we’ll retry automatically.';
      } finally {
        clearTimeout(timeout);
        request = null;
        if (active()) timer = setTimeout(poll, delay * 1000);
      }
    }
    form.addEventListener('submit', event => { event.preventDefault(); poll(); });
    stop = () => { stopped = true; clearTimeout(timer); clearInterval(clock); request?.abort(); };
    root.querySelectorAll('form:not([data-device-poll])').forEach(form => form.addEventListener('submit', () => stop()));
    clock = setInterval(() => {
      if (!active()) { clearInterval(clock); return; }
      const seconds = Math.max(0, Math.ceil(expires - Date.now() / 1000));
      root.querySelector('[data-device-countdown]').textContent = `Expires in ${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, '0')}`;
      if (!seconds && !request) expired();
    }, 1000);
    poll();
  }
  window.addEventListener('pagehide', () => stop());
  window.addEventListener('pageshow', connect);
  document.addEventListener('htmx:afterSwap', event => { if (event.detail.target?.id === 'content') connect(); });
})();
