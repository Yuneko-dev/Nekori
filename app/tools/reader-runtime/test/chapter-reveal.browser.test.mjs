import assert from 'node:assert/strict';
import test from 'node:test';
import { browserTest, chromium, chromiumPath } from '../../../src/test/js/browser-test-setup.mjs';
import {
  compileProductionEntry,
  compileReaderCss,
  layoutCases,
  mountProductionReader,
  readerConfig,
  sendNativeCommand,
} from './feedback-layout.fixture.mjs';

const revealCases = [
  ...layoutCases,
  {
    name: 'scroll after paged bootstrap with retained vertical/RTL hints',
    enabled: false, direction: 'rtl', spread: 'double', vertical: true, infinite: true,
    bootstrap: { enabled: true, direction: 'ltr', spread: 'single', vertical: false, infinite: false },
  },
  {
    name: 'paged after scrolling bootstrap',
    enabled: true, direction: 'rtl', spread: 'double', vertical: false,
    bootstrap: { enabled: false, direction: 'ltr', spread: 'single', vertical: false },
  },
];

async function settle(page) {
  await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
}

async function command(page, requestId, method, payload) {
  const reply = await sendNativeCommand(page, requestId, method, payload);
  assert.equal(reply.kind, 'result');
  assert.equal(reply.error, undefined, JSON.stringify(reply));
  return reply.payload;
}

async function observeRevealCalls(page) {
  await page.evaluate(() => {
    const layout = window.nekori.layout;
    const reveal = layout.revealElement;
    const scrollIntoView = Element.prototype.scrollIntoView;
    window.__revealCalls = { layout: [], scroll: [] };
    // Observe only: both wrappers delegate to the actual layout and browser implementation.
    layout.revealElement = function (element) {
      window.__revealCalls.layout.push(element.getAttribute('data-nekori-chapter-id'));
      return reveal.call(this, element);
    };
    Element.prototype.scrollIntoView = function (options) {
      window.__revealCalls.scroll.push({ chapterId: this.getAttribute('data-nekori-chapter-id'), options });
      return scrollIntoView.call(this, options);
    };
  });
}

async function snapshot(page, chapterId) {
  return page.evaluate(id => {
    const root = document.querySelector('#reader');
    const layout = window.nekori.layout;
    const chapter = root.querySelector(`nekori-chapter[data-nekori-chapter-id="${id}"]`);
    const rect = value => ({ left: value.left, right: value.right, top: value.top, bottom: value.bottom });
    // A chapter spans many columns; its first glyph, not the union of all fragments, must be visible.
    const text = chapter.querySelector('p').firstChild;
    const range = document.createRange();
    range.setStart(text, 0);
    range.setEnd(text, 1);
    const target = rect(range.getBoundingClientRect());
    const bounds = layout.enabled ? rect(root.getBoundingClientRect())
      : { left: 0, right: innerWidth, top: 0, bottom: innerHeight };
    const physicalColumnStarts = Array.from(chapter.querySelectorAll('p')).flatMap(paragraph => {
      const fragments = document.createRange();
      fragments.selectNodeContents(paragraph);
      return Array.from(fragments.getClientRects())
        .filter(value => value.right > bounds.left && value.left < bounds.right &&
          value.bottom > bounds.top && value.top < bounds.bottom)
        .map(value => getComputedStyle(root).direction === 'rtl' ? value.right : value.left);
    });
    return {
      enabled: layout.enabled,
      position: layout.position,
      viewportHeight: innerHeight,
      document: { left: scrollX, top: scrollY },
      root: { left: root.scrollLeft, top: root.scrollTop, width: root.clientWidth, height: root.clientHeight },
      columnGap: parseFloat(getComputedStyle(root).columnGap),
      physicalColumnStarts,
      chapterTop: chapter.getBoundingClientRect().top,
      bounds, target,
      visible: target.right > bounds.left && target.left < bounds.right &&
        target.bottom > bounds.top && target.top < bounds.bottom,
    };
  }, chapterId);
}

function assertRevealed(state, chapterId, layoutCase) {
  assert.equal(state.visible, true, JSON.stringify(state));
  assert.ok(state.target.left >= state.bounds.left - 1 && state.target.right <= state.bounds.right + 1 &&
    state.target.top >= state.bounds.top - 1 && state.target.bottom <= state.bounds.bottom + 1, JSON.stringify(state));
  if (!state.enabled) {
    assert.ok(Math.abs(state.chapterTop) <= 1, 'scroll reveal aligns the requested chapter to the vertical viewport start');
    assert.equal(state.document.left, 0);
    return;
  }
  assert.deepEqual(state.document, { left: 0, top: 0 }, 'column reveal must not displace the document viewport');
  assert.equal(state.position.chapterId, chapterId);
  assert.equal(state.position.unitIndex, 0, 'reveal lands on the first visual unit of the requested chapter');
  const offset = layoutCase.vertical ? state.root.top : Math.abs(state.root.left);
  const pitch = layoutCase.vertical ? state.root.height : state.root.width;
  assert.ok(Math.abs(offset - Math.round(offset / pitch) * pitch) <= 1, 'controller reveal stays aligned to a complete visual unit');
  if (layoutCase.vertical) {
    assert.equal(state.root.left, 0);
    assert.ok(Math.abs(state.root.height - state.viewportHeight) <= 1,
      'vertical page pitch uses the browser viewport height');
    assert.ok(Math.abs(state.columnGap - 48) <= 1, 'vertical columns use the production top/bottom margin gap');
  } else {
    assert.equal(state.root.top, 0, 'horizontal columns remain vertically fixed');
  }
  if (layoutCase.spread === 'double') {
    const starts = state.physicalColumnStarts.map(Math.round);
    const midpoint = (state.bounds.left + state.bounds.right) / 2;
    assert.ok(starts.some(start => start < midpoint - 10), 'first physical text column occupies one side of the spread');
    assert.ok(starts.some(start => start > midpoint + 10), 'second physical text column occupies the other side of the spread');
    assert.ok(Math.abs(state.columnGap - 40) <= 1, 'double-spread columns use the production inline margin gap');
  }
  if (chapterId === '1') assert.equal(offset, 0);
  else {
    assert.ok(offset > pitch * 2, 'the second chapter is several visual units away');
    if (!layoutCase.vertical) assert.ok(layoutCase.direction === 'rtl' ? state.root.left < 0 : state.root.left > 0);
  }
}

browserTest(test, 'production chapter.reveal returns Boolean results and reveals the viewport using the effective layout', async t => {
  const [entry, css] = await Promise.all([compileProductionEntry(), compileReaderCss()]);
  const browser = await chromium.launch({ executablePath: chromiumPath });
  try {
    for (const layoutCase of revealCases) await t.test(layoutCase.name, async () => {
      const page = await browser.newPage({ viewport: { width: 390, height: 640 } });
      page.setDefaultTimeout(5000);
      const errors = [];
      page.on('pageerror', error => errors.push(error.stack));
      try {
        const config = readerConfig({ ...layoutCase, ...layoutCase.bootstrap });
        config.ui.bionicEnabled = false;
        config.ui.ttsEnabled = false;
        // Normalize fixture geometry before bootstrap measures the production page map.
        const entryWithLayoutStyles = `{
          const style = document.createElement('style');
          style.textContent = ${JSON.stringify(`html { scroll-behavior: auto; }
          #reader.is-paged { column-width: auto; column-gap: calc(var(--reader-margin-left) + var(--reader-margin-right)); }
          #reader.is-paged[data-reader-spread="double"] { column-width: auto; }
          #reader.is-paged[data-reader-writing-mode="vertical-rl"] {
            column-gap: calc(var(--reader-margin-top) + var(--reader-margin-bottom));
          }
          #reader:not(.is-paged) { column-width: auto; writing-mode: horizontal-tb; }`)};
          document.head.append(style);
        }
${entry}`;
        await mountProductionReader(page, entryWithLayoutStyles, css, config, '2');
        const enabled = layoutCase.enabled ?? true;
        if (layoutCase.bootstrap) {
          await command(page, 'configure-effective-layout', 'layout.configure', readerConfig(layoutCase).layout);
          assert.equal(await page.evaluate(() => window.nekori.config.layout.enabled), !enabled,
            'the bootstrap config deliberately differs from the effective controller state');
        }
        if (enabled) await page.waitForFunction(() => window.nekori.layout.position?.chapterId === '1');
        await settle(page);
        assert.equal(await page.locator('nekori-chapter').count(), 2);
        const before = await snapshot(page, '2');
        assert.equal(before.enabled, enabled);
        assert.equal(before.visible, false, 'the second chapter must start outside the viewport');
        const height = before.bounds.bottom - before.bounds.top;
        if (!enabled || layoutCase.vertical) assert.ok(before.target.top > before.bounds.bottom + height * 2);
        else {
          const width = before.bounds.right - before.bounds.left;
          assert.ok(layoutCase.direction === 'rtl'
            ? before.target.right < before.bounds.left - width * 2
            : before.target.left > before.bounds.right + width * 2);
        }
        await observeRevealCalls(page);

        assert.equal(await command(page, 'reveal-second', 'chapter.reveal', { chapterId: '2' }), true);
        if (enabled) await page.waitForFunction(() => window.nekori.layout.position?.chapterId === '2');
        await settle(page);
        const second = await snapshot(page, '2');
        assertRevealed(second, '2', layoutCase);
        if (!enabled) assert.ok(second.document.top > height * 2, 'success must move the vertical document viewport');

        assert.equal(await command(page, 'reveal-missing', 'chapter.reveal', { chapterId: '999' }), false);
        await settle(page);
        assert.deepEqual(await snapshot(page, '2'), second, 'a missing chapter must not move either viewport');

        assert.equal(await command(page, 'reveal-first', 'chapter.reveal', { chapterId: '1' }), true);
        if (enabled) await page.waitForFunction(() => window.nekori.layout.position?.chapterId === '1');
        await settle(page);
        assertRevealed(await snapshot(page, '1'), '1', layoutCase);
        const calls = await page.evaluate(() => window.__revealCalls);
        assert.deepEqual(calls.layout, enabled ? ['2', '1'] : [], 'only enabled layouts use the controller');
        assert.deepEqual(calls.scroll, enabled ? [] : ['2', '1'].map(chapterId => ({
          chapterId, options: { behavior: 'auto', block: 'start' },
        })), 'scrollIntoView is used only for ordinary scrolling, never inside columns');
        assert.deepEqual(errors, []);
      } finally {
        await page.close();
      }
    });
  } finally {
    await browser.close();
  }
});
