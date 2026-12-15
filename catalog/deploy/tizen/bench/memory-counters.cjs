// All Inspector evaluations return counts only. Release the diagnostic handles
// before the next sample so the measurement cannot retain a discarded screen.
async function counters(cdp) {
  await cdp.send("HeapProfiler.collectGarbage");
  const heap = await cdp.send("Runtime.getHeapUsage");
  const dom = await cdp.send("Memory.getDOMCounters");
  const group = "openiptv-memory-sample";
  let detached = null;
  try {
    const proto = await cdp.send("Runtime.evaluate", {expression:"Element.prototype", objectGroup:group});
    const objects = await cdp.send("Runtime.queryObjects", {prototypeObjectId:proto.result.objectId, objectGroup:group});
    const result = await cdp.send("Runtime.callFunctionOn", {objectId:objects.objects.objectId, returnByValue:true,
      functionDeclaration: `function() {
        const roots = new Set();
        for (const node of this) {
          // queryObjects also returns derived DOM interface prototype objects.
          try { if (!node.isConnected) roots.add(node.getRootNode()); } catch (_) {}
        }
        let elements = 0, images = 0;
        for (const root of roots) {
          elements += (root.nodeType === 1 ? 1 : 0) + root.querySelectorAll("*").length;
          images += (root.localName === "img" ? 1 : 0) + root.querySelectorAll("img").length;
        }
        return {trees:roots.size, elements, images};
      }`});
    detached = result.result.value ?? null;
  } catch (_) { /* Older Inspector builds may lack queryObjects. */ }
  finally { await cdp.send("Runtime.releaseObjectGroup", {objectGroup:group}); }
  const page = await cdp.send("Runtime.evaluate", {returnByValue:true, awaitPromise:true,
    expression:`(async () => {
      const images = Array.from(document.images);
      let storage;
      try { storage = await navigator.storage?.estimate?.(); } catch (_) {}
      return {images:images.length, loadedImages:images.filter(img => img.hasAttribute("src") && img.naturalWidth).length,
        indexedDBBytes:storage?.usageDetails?.indexedDB ?? null};
    })()`});
  return {heapBytes:heap.usedSize, ...dom, detached, ...page.result.value};
}
// Let queued grid updates and Chromium's focus fixup finish, then sample in a new task.
// Returning a primitive keeps the waiting machinery from holding a discarded element.
async function settleFrames(page) {
  const ready = await page.waitForFunction(() => new Promise(resolve => {
    requestAnimationFrame(() => requestAnimationFrame(() => setTimeout(() => resolve(true), 0)));
  }), null, {timeout:20000});
  await ready.dispose();
}

module.exports = {counters, settleFrames};
