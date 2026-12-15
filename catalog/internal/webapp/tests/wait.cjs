const assert = require('node:assert/strict');

// Playwright 1.54 implements waitForFunction with page-side eval. Keep the
// real content policy in force and poll predicates through the browser API.
async function until(page, predicate, arg) {
  const deadline = Date.now() + 6000;
  while (true) {
    try {
      if (await page.evaluate(predicate, arg)) return;
    } catch (error) {
      if (!error.message.includes('Execution context was destroyed')) throw error;
    }
    if (Date.now() > deadline) {
      const focus = await page.evaluate(() => {
        const el = document.activeElement;
        return el && [el.tagName, el.id, el.className].filter(Boolean).join(' ');
      });
      assert.fail(`Browser condition timed out with focus on ${focus}`);
    }
    await new Promise(resolve => setTimeout(resolve, 30));
  }
}

module.exports = {until};
