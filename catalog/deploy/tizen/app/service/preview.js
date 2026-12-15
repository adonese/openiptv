/* Only the foreground widget can replace the display snapshot. Samsung can wake
 * the service without the widget for a refresh; replay the last committed data. */
"use strict";
var fs = require("fs");
var empty = '{"sections":[]}';
var writing = false, pending;
function cacheFile() {
  // The service runs in Node. The widget-private root survives package updates.
  var uri = tizen.filesystem.toURI("wgt-private");
  if (!/^file:\/\/\//.test(uri)) throw new Error("Private storage unavailable");
  return decodeURIComponent(uri.slice(7)).replace(/\/$/, "") + "/launcher-preview.json";
}
function read(file) {
  try { return fs.readFileSync(file, "utf8"); }
  catch (err) { if (err.code === "ENOENT") return empty; throw err; }
}
function remove(file) {
  try { fs.unlinkSync(file); } catch (err) { if (err.code !== "ENOENT") throw err; }
}
function store(file, data) {
  if (data === empty) {
    remove(file);
    remove(file + ".tmp");
  } else if (read(file) !== data) {
    // A service restart during a write must never expose a partial snapshot.
    fs.writeFileSync(file + ".tmp", data, {mode:0o600});
    fs.renameSync(file + ".tmp", file);
  }
}
function apply(app) {
  if (writing || !pending) return;
  var next = pending;
  pending = null;
  writing = true;
  function finish(ok) {
    if (next.reply) {
      try {
        if (ok) next.reply.replyResult([new tizen.ApplicationControlData("preview", ["applied"])]);
        else next.reply.replyFailure();
      } catch (_) {}
    }
    writing = false;
    if (pending) apply(app);
    else app.exit();
  }
  function display(data, stored) {
    try { webapis.preview.setPreviewData(data, function () { finish(stored); }, function () { finish(false); }); }
    catch (_) { finish(false); }
  }
  try {
    var file = cacheFile();
    if (next.reply) store(file, next.data);
    display(next.reply ? next.data : read(file), true);
  } catch (_) { display(empty, false); }
}
module.exports.onStart = function () {};
module.exports.onExit = function () {};
module.exports.onRequest = function () {
  var app = tizen.application.getCurrentApplication(), request = app.getRequestedAppControl();
  var control = request && request.appControl;
  if (!control || control.operation === "http://tizen.org/appcontrol/operation/default") {
    if (!pending) pending = {};
  } else if (request.callerAppId === "OpenTVDev1.Web" && control.operation === "http://tizen.org/appcontrol/operation/pick") {
    var fields = control.data.filter(function (field) { return field.key === "preview"; });
    var data = fields.length === 1 && fields[0].value.length === 1 && fields[0].value[0];
    if (typeof data === "string" && data.length <= 16384) {
      if (pending && pending.reply) { try { pending.reply.replyFailure(); } catch (_) {} }
      pending = {reply:request, data:data};
    }
  }
  if (pending) apply(app);
  else if (!writing) app.exit();
};
