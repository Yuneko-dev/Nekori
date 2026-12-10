import assert from 'node:assert/strict';
import test from 'node:test';
import { combineShortNumbers } from '../src/layout/vertical-text.ts';
import { browserTest, chromium, chromiumPath } from '../../../src/test/js/browser-test-setup.mjs';

browserTest(test, 'vertical text combines isolated digit pairs without rewriting authored markup', async () => {
  const browser = await chromium.launch({ executablePath: chromiumPath });
  try {
    const page = await browser.newPage();
    await page.setContent('<main><p>第12章 34、56 / 123 / A78 / 90z</p><code>12</code><ruby>字<rt>34</rt></ruby><i contenteditable>56</i><b style="text-combine-upright:all">78</b></main>');
    await page.addScriptTag({ content: 'window.combine = ' + combineShortNumbers.toString() });
    const result = await page.evaluate(() => {
      const root = document.querySelector('main');
      const original = root.textContent;
      window.combine(root);
      const once = root.innerHTML;
      window.combine(root);
      return {
        unchangedText: original === root.textContent,
        idempotent: once === root.innerHTML,
        digits: [...root.querySelectorAll('.tcy')].map(el => el.textContent),
      };
    });
    assert.deepEqual(result, { unchangedText: true, idempotent: true, digits: ['12', '34', '56'] });
  } finally {
    await browser.close();
  }
});
