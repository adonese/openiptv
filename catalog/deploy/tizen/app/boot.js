/* The splash paint gate has released. Mount the UI and preserve the original
 * stylesheet-before-config-before-bundle execution order, including split builds. */
(function () {
  "use strict";
  function start() {
    const ui = document.getElementById("widget-ui");
    ui.replaceWith(ui.content);
    const files = document.getElementById("boot-scripts");
    for (const file of files.content.children) {
      const script = document.createElement("script");
      script.async = false;
      script.src = file.getAttribute("src");
      document.head.appendChild(script);
    }
    files.remove();
  }
  const sheets = document.querySelectorAll('link[as="style"]');
  let remaining = sheets.length;
  if (!remaining) { start(); return; }
  for (const sheet of sheets) {
    sheet.onload = sheet.onerror = () => {
      sheet.onload = sheet.onerror = null;
      if (!--remaining) start();
    };
    sheet.rel = "stylesheet";
  }
})();
