// Existing callers use a forwarded loopback port. A lab can also select the
// Web Inspector host explicitly when the shared TV exposes its port directly.
async function widgetSocket(port, commandTimeout = 5000, host = "127.0.0.1") {
  const address = "http://" + host + ":" + port;
  let targets;
  for (const endpoint of ["/json/list", "/json"]) {
    try {
      const res = await fetch(address + endpoint, {signal:AbortSignal.timeout(3000),redirect:"error"});
      if (res.ok) { targets = await res.json(); break; }
    } catch (_) {}
  }
  if (!Array.isArray(targets)) throw Error("Could not read the local Web Inspector target list.");
  const widgets = targets.filter(t => (!t.type || t.type === "page") && typeof t.url === "string" &&
    t.url.startsWith("file:") && /\/index\.html(?:[?#]|$)/.test(t.url) && t.webSocketDebuggerUrl);
  const named = widgets.filter(t => t.title === "OpenIPTV");
  const matches = named.length ? named : widgets;
  if (matches.length !== 1) throw Error("Expected one local OpenIPTV widget on this Inspector port.");
  const url = new URL(matches[0].webSocketDebuggerUrl);
  const ws = new WebSocket("ws://" + host + ":" + port + url.pathname + url.search);
  const calls = new Map(), listeners = new Map();
  let sequence = 0;
  await new Promise((resolve, reject) => {
    const timer = setTimeout(() => { ws.close(); reject(Error("Inspector connection timed out.")); }, 5000);
    ws.onopen = () => { clearTimeout(timer); resolve(); };
    ws.onerror = () => { clearTimeout(timer); reject(Error("Could not open the Inspector socket.")); };
  });
  ws.onmessage = ({data}) => {
    const msg = JSON.parse(data), call = calls.get(msg.id);
    if (!call) {
      for (const fn of listeners.get(msg.method) || []) fn(msg.params);
      return;
    }
    calls.delete(msg.id);
    if (msg.error) call.reject(Error("The Inspector rejected " + call.method + "."));
    else call.resolve(msg.result);
  };
  ws.onclose = () => { for (const call of calls.values()) call.reject(Error("Inspector disconnected.")); calls.clear(); };
  return {close:() => ws.close(), on(method, fn) {
    if (!listeners.has(method)) listeners.set(method, new Set());
    listeners.get(method).add(fn);
    return () => listeners.get(method).delete(fn);
  }, send(method, params = {}) {
    return new Promise((resolve,reject) => {
      const id = ++sequence;
      const timer = setTimeout(() => { calls.delete(id); reject(Error("Inspector timed out during " + method + ".")); }, commandTimeout);
      calls.set(id,{method,resolve:r => { clearTimeout(timer); resolve(r); },reject:e => { clearTimeout(timer); reject(e); }});
      ws.send(JSON.stringify({id,method,params}));
    });
  }};
}

module.exports = {widgetSocket};
