// Loaded as a classic script, then instantiated as a Blob worker from file://.
window.TVArtworkWorker = function () {
  "use strict";
  const reads = new Map();
  const maxBytes = 512 * 1024;

  // Reject unknown, animated and oversized originals before invoking a codec.
  function dimensions(b) {
    const v = new DataView(b.buffer, b.byteOffset, b.byteLength);
    const tag = at => String.fromCharCode(...b.subarray(at, at + 4));
    if (v.getUint16(0) === 0xffd8) {
      let i = 2;
      while (i + 8 < b.length && b[i++] === 255) {
        while (b[i] === 255) i++;
        const marker = b[i++], length = v.getUint16(i);
        if (marker === 0xc0 || marker === 0xc1 || marker === 0xc2) {
          return [v.getUint16(i + 5), v.getUint16(i + 3)];
        }
        if (marker === 0xda || length < 2) break;
        i += length;
      }
    } else if (tag(0) === "RIFF" && tag(8) === "WEBP") {
      let canvas, frame;
      for (let i = 12; i + 8 <= b.length;) {
        const chunk = tag(i), length = v.getUint32(i + 4, true), data = i + 8;
        if (data + length > b.length || chunk === "ANIM" || chunk === "ANMF") break;
        if (chunk === "VP8X") {
          if (length !== 10 || b[data] & 2) throw Error("animation");
          const dimension = n => 1 + b[n] + (b[n+1] << 8) + (b[n+2] << 16);
          canvas = [dimension(data+4), dimension(data+7)];
        }
        if (chunk === "VP8 " || chunk === "VP8L") {
          if (frame) throw Error("multiple frames");
          if (chunk === "VP8 ") frame = [v.getUint16(data+6,true) & 16383, v.getUint16(data+8,true) & 16383];
          else {
            const bits = v.getUint32(data+1,true);
            frame = [(bits & 16383)+1, ((bits >>> 14) & 16383)+1];
          }
        }
        i = data + length + (length % 2);
        if (i === b.length && frame && (!canvas || (canvas[0] === frame[0] && canvas[1] === frame[1]))) return frame;
      }
    }
    throw Error("format");
  }

  async function read(job) {
    const res = job.localBlob ? new Response(job.localBlob) : await fetch(job.url, {credentials:"omit", referrerPolicy:"no-referrer",
      signal:job.controller.signal, mode:"cors"});
    if (!res.ok || !res.body) throw Error("read");
    if (Number(res.headers.get("Content-Length")) > maxBytes) throw Error("size");
    const reader = res.body.getReader(), bytes = new Uint8Array(maxBytes);
    let used = 0;
    while (true) {
      const {done, value} = await reader.read();
      if (done) break;
      if (used + value.length > maxBytes) throw Error("size");
      bytes.set(value, used);
      used += value.length;
    }
    const data = bytes.subarray(0, used);
    const [w, h] = dimensions(data);
    if (!w || !h || w > 512 || h > 768) throw Error("dimensions");
    job.blob = job.localBlob || new Blob([data]);
    delete job.localBlob;
    job.sourceWidth = w;
    job.sourceHeight = h;
  }

  self.onmessage = async ({data}) => {
    const {type, id} = data;
    let job = reads.get(id);
    if (type === "cancel") {
      if (job) { job.cancelled = true; job.controller.abort(); }
      // The pending read/decode acknowledges cancellation after releasing its storage.
      if (job?.working) return;
      reads.delete(id);
      self.postMessage({id, type:"cancelled"});
      return;
    }
    try {
      if (type === "read") {
        job = {...data, controller:new AbortController(), working:true};
        reads.set(id, job);
        const timeout = setTimeout(() => job.controller.abort(), 12000);
        try { await read(job); } finally { clearTimeout(timeout); }
        if (job.controller.signal.aborted) throw Error("cancelled");
        job.working = false;
        self.postMessage({id, type:"read"});
      } else if (type === "decode" && job) {
        job.working = true;
        const {width, height, sourceWidth:w, sourceHeight:h} = job;
        const cropW = Math.min(w, Math.max(1, Math.round(h * width / height)));
        const cropH = Math.min(h, Math.max(1, Math.round(w * height / width)));
        const start = performance.now();
        const bitmap = await createImageBitmap(job.blob, Math.floor((w-cropW)/2), Math.floor((h-cropH)/2),
          cropW, cropH, {resizeWidth:width, resizeHeight:height, resizeQuality:"medium"});
        if (job.controller.signal.aborted) { bitmap.close(); throw Error("cancelled"); }
        reads.delete(id);
        try { self.postMessage({id, type:"bitmap", ms:performance.now()-start, bitmap}, [bitmap]); }
        catch (error) { bitmap.close(); throw error; }
      }
    } catch (error) {
      const cancelled = job?.cancelled;
      job?.controller.abort();
      reads.delete(id);
      let reason = "format";
      if (typeof createImageBitmap !== "function" || error.name === "DataCloneError") reason = "unsupported";
      else if (error.message === "size" || error.message === "dimensions") reason = "size";
      else if (type === "read" && error.name === "TypeError") reason = "unreadable";
      self.postMessage({id, type:cancelled ? "cancelled" : "failed", reason});
    }
  };
};
