// One cropped Home art surface. The existing track still owns layout, hit testing,
// focus rings, labels, badges and the CSS transition between TVFocus offsets.
window.TVArtworkGL = (function () {
  "use strict";
  function size(track) {
    const cover = track.querySelector(".lib-card-poster .lib-art");
    if (!cover) return null;
    const width = track.parentElement.clientWidth;
    const height = Math.min(track.offsetHeight, Math.ceil(cover.parentElement.offsetTop + cover.offsetHeight * 1.10 + 4));
    if (!width || !height) return null;
    return {width, height, bytes:width * height * 8 + 8 * 1024 * 1024};
  }
  function create(track, extent, lost) {
    const body = track.parentElement, canvas = document.createElement("canvas");
    canvas.width = extent.width;
    canvas.height = extent.height;
    canvas.className = "lib-gl-rail";
    canvas.setAttribute("aria-hidden", "true");
    const gl = canvas.getContext("webgl", {alpha:true, depth:false, stencil:false, antialias:false, preserveDrawingBuffer:false});
    if (!gl) throw Error("WebGL unavailable");
    const textures = new Map(), shaders = [];
    let frame = 0, movingUntil = 0, dirty = true, closed = false, previousFocus;
    let program, buffer, resize, changes;
    function shader(type, source) {
      const result = gl.createShader(type);
      shaders.push(result);
      gl.shaderSource(result, source);
      gl.compileShader(result);
      if (!gl.getShaderParameter(result, gl.COMPILE_STATUS)) throw Error("Poster shader unavailable");
      gl.attachShader(program, result);
    }
    function schedule() { if (!closed && !frame) frame = requestAnimationFrame(draw); }
    function motion(e) {
      if (e.type === "focusout") previousFocus = e.target;
      movingUntil = performance.now() + 320;
      schedule();
    }
    function layout() { dirty = true; schedule(); }
    function onLoss(e) { e.preventDefault(); if (!closed) lost(); }
    function close() {
      if (closed) return;
      closed = true;
      cancelAnimationFrame(frame);
      resize?.disconnect();
      changes?.disconnect();
      for (const event of ["tvscroll","focusin","focusout"]) track.removeEventListener(event, motion);
      canvas.removeEventListener("webglcontextlost", onLoss);
      for (const record of textures.values()) gl.deleteTexture(record.texture);
      textures.clear();
      if (buffer) gl.deleteBuffer(buffer);
      if (program) gl.deleteProgram(program);
      for (const s of shaders) gl.deleteShader(s);
      gl.getExtension("WEBGL_lose_context")?.loseContext();
      canvas.width = canvas.height = 0;
      canvas.remove();
    }
    let rect, radius;
    try {
      program = gl.createProgram();
      shader(gl.VERTEX_SHADER, `
        attribute vec2 corner;
        uniform mediump vec4 rect;
        uniform vec2 surface;
        varying vec2 uv;
        void main() {
          uv = corner;
          vec2 p = (rect.xy + corner * rect.zw) / surface;
          gl_Position = vec4(2.0*p.x-1.0, 1.0-2.0*p.y, 0.0, 1.0);
        }`);
      shader(gl.FRAGMENT_SHADER, `
        precision mediump float;
        uniform sampler2D poster;
        uniform mediump vec4 rect;
        uniform float radius;
        varying vec2 uv;
        void main() {
          vec2 d = abs((uv-0.5)*rect.zw) - (rect.zw*0.5-radius);
          if (length(max(d, 0.0)) > radius) discard;
          gl_FragColor = texture2D(poster, uv);
        }`);
      gl.linkProgram(program);
      if (!gl.getProgramParameter(program, gl.LINK_STATUS)) throw Error("Poster programme unavailable");
      gl.useProgram(program);
      buffer = gl.createBuffer();
      gl.bindBuffer(gl.ARRAY_BUFFER, buffer);
      gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([0,0, 0,1, 1,0, 1,1]), gl.STATIC_DRAW);
      const corner = gl.getAttribLocation(program, "corner");
      gl.enableVertexAttribArray(corner);
      gl.vertexAttribPointer(corner, 2, gl.FLOAT, false, 0, 0);
      gl.uniform2f(gl.getUniformLocation(program, "surface"), extent.width, extent.height);
      rect = gl.getUniformLocation(program, "rect");
      radius = gl.getUniformLocation(program, "radius");
      gl.viewport(0, 0, extent.width, extent.height);
      body.insertBefore(canvas, track);
      canvas.addEventListener("webglcontextlost", onLoss);
      for (const name of ["tvscroll","focusin","focusout"]) track.addEventListener(name, motion);
      changes = new MutationObserver(layout);
      changes.observe(track, {childList:true});
      resize = new ResizeObserver(layout);
      resize.observe(body);
    } catch (error) { close(); throw error; }

    function measure(record) {
      const {cover, card} = record;
      record.x = card.offsetLeft + cover.offsetLeft;
      record.y = card.offsetTop + cover.offsetTop;
      record.w = cover.offsetWidth;
      record.h = cover.offsetHeight;
      record.radius = parseFloat(getComputedStyle(cover).borderTopLeftRadius) || 0;
    }
    function draw() {
      frame = 0;
      if (closed || gl.isContextLost()) return;
      const moving = performance.now() < movingUntil;
      let offset = window.TVFocus?.offset(track) || 0;
      if (moving) {
        const transform = getComputedStyle(track).transform;
        if (transform !== "none") offset = -new DOMMatrixReadOnly(transform).m41;
      }
      const active = document.activeElement;
      let bounds;
      gl.clear(gl.COLOR_BUFFER_BIT);
      for (const [img, r] of textures) {
        if (dirty && img.parentElement && r.cover !== img.parentElement) {
          r.cover = img.parentElement;
          r.card = r.cover.parentElement;
        }
        if (!track.contains(r.card)) continue;
        if (dirty || r.w === undefined) measure(r);
        let x = r.x - offset, y = r.y, w = r.w, h = r.h;
        // Two animated focus cards at most. All other quads use cached rail geometry.
        if (r.card === active || (moving && r.card === previousFocus)) {
          bounds ||= canvas.getBoundingClientRect();
          const box = r.cover.getBoundingClientRect();
          x = box.left - bounds.left; y = box.top - bounds.top; w = box.width; h = box.height;
        }
        if (x + w <= 0 || x >= extent.width) continue;
        gl.bindTexture(gl.TEXTURE_2D, r.texture);
        gl.uniform4f(rect, x, y, w, h);
        gl.uniform1f(radius, r.radius);
        gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);
      }
      dirty = false;
      if (moving) schedule();
    }
    function put(img, bitmap) {
      if (gl.isContextLost()) throw Error("Poster context lost");
      const texture = gl.createTexture();
      if (!texture) throw Error("Poster texture unavailable");
      try {
        gl.bindTexture(gl.TEXTURE_2D, texture);
        gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.LINEAR);
        gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.LINEAR);
        gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
        gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);
        gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, gl.RGBA, gl.UNSIGNED_BYTE, bitmap);
      } catch (error) { gl.deleteTexture(texture); throw error; }
      const cover = img.parentElement;
      textures.set(img, {cover, card:cover.parentElement, texture});
      schedule();
      return () => { textures.delete(img); gl.deleteTexture(texture); schedule(); };
    }
    return {bytes:extent.bytes, fits:() => body.clientWidth === extent.width && size(track)?.height === extent.height,
      put, count:() => textures.size, close};
  }
  return {size, create};
}());
