import assert from 'node:assert/strict';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import { build } from 'esbuild';
import { browserTest, chromium, chromiumPath } from '../../../src/test/js/browser-test-setup.mjs';
import { compileProductionEntry, compileReaderCss, readerConfig, sendNativeCommand } from './feedback-layout.fixture.mjs';

const assets = Promise.all([
  compileProductionEntry(),
  compileReaderCss(),
  build({
    stdin: {
      contents: `
        import { measureChapterBoundaries } from './src/layout/boundary-measurement.ts';
        import { boundariesFromOffsets, computeVerticalProgress } from './src/layout/progress.ts';
        window.__boundaryProgress = { measureChapterBoundaries, boundariesFromOffsets, computeVerticalProgress };
      `,
      resolveDir: fileURLToPath(new URL('..', import.meta.url)),
    },
    bundle: true, format: 'iife', platform: 'browser', target: 'chrome138', write: false,
  }).then(result => result.outputFiles[0].text),
]);

const variables = `:root { --reader-margin-top:24px; --reader-margin-bottom:24px;
  --reader-margin-left:20px; --reader-margin-right:20px; --reader-font-size:16px;
  --reader-line-height:1.45; --reader-paragraph-spacing:8px; --reader-paragraph-indent:0;
  --reader-font-family:system-ui; --reader-text-color:#222; --reader-background-color:#fff; }
  html { scroll-behavior:auto; }`;
const image = 'data:image/svg+xml,' + encodeURIComponent(
  '<svg xmlns="http://www.w3.org/2000/svg" width="320" height="180"><rect width="320" height="180" fill="#6699aa"/></svg>',
);
const paragraphs = (prefix, count) => Array.from({ length: count }, (_, index) =>
  `<p>${prefix} ${index}. ${'Natural flowing reader prose leaves substantial unread text after the illustration. '.repeat(3)}</p>`).join('');
// Post-conversion shape of a sole-ID EPUB SVG. This browser fixture does not run Kotlin/Jsoup.
const illustration = (id, target) => `<img ${id ? `id="${id}"` : ''} data-plate="${target}" src="${image}" style="max-width:100%;height:auto;">`;
const lastContent = id => `${paragraphs('Prefix', 14)}${illustration(id, 'target')}${paragraphs('Unread tail', 36)}<p data-final-tail>End of actual chapter prose.</p>`;

async function settle(page) {
  await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
}

async function command(page, method, payload = {}) {
  const requestId = await page.evaluate(() => `boundary-${++window.__commandId}`);
  const result = await sendNativeCommand(page, requestId, method, payload);
  assert.equal(result.error, undefined, JSON.stringify(result));
  return result.payload;
}

async function append(page, id, html) {
  assert.equal(await command(page, 'chapter.append', {
    chapter: { id, name: `Chapter ${id}`, number: Number(id), path: `Series/Book.epub#${id}.xhtml`, absoluteUrl: `https://source.test/${id}` },
    content: { kind: 'html', html },
  }), true);
  await settle(page);
}

async function mount(browser, { id = '', beforeLast = false, single = false, infinite = true } = {}) {
  const [entry, css, measurement] = await assets;
  const page = await browser.newPage({ viewport: { width: 390, height: 640 } });
  page.setDefaultTimeout(5000);
  const errors = [];
  page.on('pageerror', error => errors.push(error.stack));
  const config = readerConfig({ name: 'boundary progress', enabled: false, infinite, direction: 'ltr', spread: 'single' });
  config.ui.bionicEnabled = false;
  config.ui.ttsEnabled = false;
  config.style = { css: variables, bodyClasses: '' };
  const firstContent = single ? lastContent(id)
    : `${paragraphs('Earlier', 6)}${illustration(beforeLast ? id : '', 'earlier')}${paragraphs('Earlier', 8)}`;
  // Native HTML goes in the chapter markup, never in the plainText-only config.initialContent.
  // The hidden initial marker is still measured; chapter.append supplies the second marker.
  await page.setContent(`<!doctype html><html lang="en"><head><style>${css}${variables}</style></head><body>
    <script>window.__nativeMessages=[];window.__commandId=0;window.__nekoriNativeTransport={onmessage:null,
      postMessage(raw){window.__nativeMessages.push(JSON.parse(raw));}};
      window.__deliverNative=message=>window.__nekoriNativeTransport.onmessage({data:JSON.stringify(message)});</script>
    <script id="nekori-reader-config" type="application/json">${JSON.stringify(config)}</script>
    <div id="nekori-reader" class="nekori-reader" data-nekori-reader-root>
      <div class="nekori-chapter-divider" data-nekori-chapter-id="1" style="visibility:hidden;height:0;margin:0;padding:0;border:none;"></div>
      <nekori-chapter class="nekori-chapter" data-nekori-chapter-id="1" dir="ltr">${firstContent}</nekori-chapter>
      <div id="reader-ui"></div>
    </div></body></html>`);
  await page.addScriptTag({ content: measurement });
  await page.addScriptTag({ content: entry });
  await page.waitForFunction(() => window.__nativeMessages.some(message => message.kind === 'ready'));
  if (!single) await append(page, '2', lastContent(beforeLast ? 'ordinary-plate' : id));
  await page.waitForFunction(() => [...document.querySelectorAll('nekori-chapter img[data-plate]')]
    .every(img => img.complete && img.naturalWidth > 0));
  await page.evaluate(async () => {
    const root = document.querySelector('[data-nekori-reader-root]');
    window.__authoredImages = [...root.querySelectorAll('nekori-chapter img')].map(node => ({
      node, parent: node.parentElement, id: node.id, src: node.getAttribute('src'),
    }));
    await Promise.all(window.__authoredImages.map(({ node }) => node.decode()));
  });
  await settle(page);
  return { page, errors, config };
}

async function sample(page, bottom = false) {
  await page.evaluate(bottom => {
    window.__nativeMessages.length = 0;
    const markerTop = document.querySelector('[data-plate="target"]').getBoundingClientRect().top + scrollY;
    // At the old ID-truncated end (within its existing 2px end tolerance), far below
    // both configured thresholds when the complete chapter tail is measured.
    window.scrollTo({ top: bottom ? document.scrollingElement.scrollHeight : markerTop - innerHeight + 2, behavior: 'instant' });
    window.dispatchEvent(new Event('scroll'));
  }, bottom);
  await settle(page);
  // Exercise the controller's scroll-end persistence after the sample frame. An immediate
  // completion emitted by publishProgress must not satisfy this settled-state gate.
  await page.evaluate(() => {
    window.__settleStart = window.__nativeMessages.length;
    window.dispatchEvent(new Event('scrollend'));
  });
  await page.waitForFunction(() => window.__nativeMessages.slice(window.__settleStart)
    .some(message => message.method === 'scroll.progressPersist'));
  return snapshot(page);
}

async function snapshot(page) {
  return page.evaluate(() => {
    const root = document.querySelector('[data-nekori-reader-root]');
    const prod = window.__boundaryProgress;
    const dividers = [...root.querySelectorAll('.nekori-chapter-divider')];
    const ids = dividers.map(node => node.dataset.nekoriChapterId);
    const offsets = dividers.map(node => node.getBoundingClientRect().top + scrollY);
    const bodyEnd = document.body.scrollHeight;
    const documentHeight = Math.max(document.scrollingElement.scrollHeight, bodyEnd);
    const boundaries = prod.measureChapterBoundaries(root);
    const bodyPath = prod.boundariesFromOffsets(ids, offsets, bodyEnd);
    const tracking = window.nekori.config.scrollTracking;
    const state = values => prod.computeVerticalProgress(scrollY, documentHeight, innerHeight, values, tracking.infiniteScrollEnabled, tracking.doneThreshold);
    const rect = node => {
      const value = node.getBoundingClientRect();
      return { top: value.top, bottom: value.bottom, absoluteTop: value.top + scrollY, absoluteBottom: value.bottom + scrollY, width: value.width, height: value.height };
    };
    const marker = root.querySelector('[data-plate="target"]');
    const feedback = root.querySelector('nekori-reader-feedback');
    const card = feedback?.shadowRoot.querySelector('.card');
    const events = window.__nativeMessages.filter(message => message.kind === 'event');
    return {
      boundaries, bodyPath, state: state(boundaries), bodyState: state(bodyPath),
      // A counterfactual using production progress math, not a reimplementation of it.
      truncatedState: state(prod.boundariesFromOffsets(ids, offsets, marker.getBoundingClientRect().top + scrollY)),
      bodyEnd, documentHeight, viewport: innerHeight, scrollY, marker: rect(marker), tail: rect(root.querySelector('[data-final-tail]')),
      infinite: tracking.infiniteScrollEnabled, paged: window.nekori.layout.enabled, thresholds: tracking,
      firstDivider: { height: dividers[0].getBoundingClientRect().height, visibility: getComputedStyle(dividers[0]).visibility },
      authored: window.__authoredImages.map(({ node, parent, id, src }) => ({
        id: node.id, originalId: id, connected: node.isConnected, sameParent: node.parentElement === parent,
        sameSrc: node.getAttribute('src') === src, decoded: node.complete && node.naturalWidth > 0,
      })),
      persist: events.filter(event => event.method === 'scroll.progressPersist').at(-1)?.payload,
      preview: events.filter(event => event.method === 'scroll.progressPreview').at(-1)?.payload,
      visible: events.filter(event => event.method === 'chapter.visible').at(-1)?.payload,
      loadNext: events.filter(event => event.method === 'navigation.loadNext').length,
      feedback: feedback ? {
        id: feedback.id, chapterId: feedback.parentElement.dataset.nekoriChapterId,
        lastChild: feedback === feedback.parentElement.lastElementChild, shadowMode: feedback.shadowRoot.mode,
        position: getComputedStyle(feedback).position, host: rect(feedback), card: rect(card), role: card.getAttribute('role'),
        text: card.textContent,
      } : null,
    };
  });
}

function assertFullTail(actual, ids) {
  assert.deepEqual(actual.boundaries.map(boundary => boundary.chapterId), ids);
  assert.deepEqual(actual.boundaries, actual.bodyPath, 'measurement must use the complete body end, regardless of authored IDs');
  const last = actual.boundaries.at(-1);
  assert.equal(last.startOffset + last.height, actual.bodyEnd);
  assert.ok(last.startOffset + last.height >= actual.tail.absoluteBottom, 'final prose is included in the measured tail');
  assert.deepEqual(actual.state, actual.bodyState);
  assert.equal(actual.paged, false);
  for (const image of actual.authored) {
    assert.equal(image.id, image.originalId);
    assert.equal(image.connected && image.sameParent && image.sameSrc && image.decoded, true);
  }
}

function assertUnread(actual) {
  assert.ok(actual.bodyState.chapterProgress > 0 && actual.bodyState.chapterProgress < actual.thresholds.loadThreshold);
  assert.ok(actual.bodyState.chapterProgress < actual.thresholds.doneThreshold);
  assert.equal(actual.bodyState.atEnd, false);
  assert.ok(actual.tail.top > actual.viewport * 3, 'the fixture leaves substantial unread prose below the viewport');
  assert.ok(actual.documentHeight - actual.viewport - actual.scrollY > actual.viewport, 'sample is not at document end tolerance');
  assert.deepEqual(actual.persist, { progress: actual.bodyState.chapterProgress, atEnd: false });
  assert.equal(actual.preview.progress, actual.bodyState.chapterProgress);
  assert.equal(actual.loadNext, 0, 'the actual scroll controller must not request the next chapter prematurely');
}

browserTest(test, 'authored inline status IDs preserve the complete last chapter and settled controller state', async t => {
  const browser = await chromium.launch({ executablePath: chromiumPath });
  try {
    for (const id of ['inline-error', 'inline-loading']) await t.test(id, async t => {
      const { page, errors } = await mount(browser, { id });
      try {
        const actual = await sample(page);
        t.diagnostic(JSON.stringify({ id, boundaries: actual.boundaries, bodyPath: actual.bodyPath,
          state: actual.state, persist: actual.persist, loadNext: actual.loadNext }));
        assert.deepEqual(errors, []);
        assert.equal(actual.infinite, true);
        assert.equal(actual.state.chapterId, '2');
        assert.equal(actual.state.isLast, true);
        assert.equal(actual.visible.chapterId, '2');
        assert.deepEqual(actual.firstDivider, { height: 0, visibility: 'hidden' });
        assert.equal(actual.truncatedState.chapterProgress, 1, 'sample reproduces completion against the former truncated end');
        assert.equal(actual.truncatedState.atEnd, true);
        assertFullTail(actual, ['1', '2']);
        assertUnread(actual);
      } finally { await page.close(); }
    });
  } finally { await browser.close(); }
});

browserTest(test, 'ordinary IDs, earlier IDs and masking controls use the normal body-end path', async t => {
  const browser = await chromium.launch({ executablePath: chromiumPath });
  try {
    for (const options of [
      { name: 'no authored ID' },
      { name: 'ordinary ID', id: 'ordinary-plate' },
      { name: 'reserved ID before last divider', id: 'inline-error', beforeLast: true },
      { name: 'single boundary masks chapter-local progress', id: 'inline-loading', single: true },
      { name: 'disabled infinite tracking masks chapter-local progress', id: 'inline-error', infinite: false },
    ]) await t.test(options.name, async () => {
      const { page, errors } = await mount(browser, options);
      try {
        const actual = await sample(page);
        assert.deepEqual(errors, []);
        assertFullTail(actual, options.single ? ['1'] : ['1', '2']);
        assertUnread(actual);
        if (options.single || options.infinite === false) {
          assert.equal(actual.state.chapterId, null, 'masking controls do not exercise multi-chapter attribution');
          assert.equal(actual.state.chapterProgress, actual.state.progress);
        } else {
          assert.equal(actual.state.chapterId, '2');
          assert.equal(actual.state.isLast, true);
        }
      } finally { await page.close(); }
    });
  } finally { await browser.close(); }
});

browserTest(test, 'current in-flow feedback extends the measured tail, stays reachable and preserves authored images through lifecycle', async t => {
  const browser = await chromium.launch({ executablePath: chromiumPath });
  try {
    for (const [id, severity] of [['inline-error', 'error'], ['inline-loading', 'info']]) await t.test(severity, async () => {
      const { page, errors } = await mount(browser, { id });
      try {
        const before = await sample(page);
        await command(page, 'feedback.show', {
          severity, presentation: 'boundary', chapterId: '2', category: 'Chapter boundary',
          summary: 'Current owned in-flow feedback after the chapter prose.', dismissLabel: 'Close',
        });
        const during = await sample(page);
        assertFullTail(during, ['1', '2']);
        assertUnread(during);
        assert.equal(during.feedback.id, '');
        assert.equal(during.feedback.chapterId, '2');
        assert.equal(during.feedback.lastChild, true);
        assert.equal(during.feedback.shadowMode, 'open');
        assert.equal(during.feedback.position, 'static');
        assert.equal(during.feedback.role, severity === 'error' ? 'alert' : 'status');
        assert.ok(during.bodyEnd > before.bodyEnd);
        assert.ok(during.feedback.host.height > 0 && during.feedback.card.height > 0);
        assert.ok(during.bodyEnd >= during.feedback.host.absoluteBottom);
        assert.equal(during.boundaries.at(-1).height - before.boundaries.at(-1).height, during.bodyEnd - before.bodyEnd);
        const bottom = await sample(page, true);
        assertFullTail(bottom, ['1', '2']);
        assert.equal(bottom.state.chapterId, '2');
        assert.equal(bottom.state.atEnd, true);
        assert.equal(bottom.persist.progress, 1);
        assert.ok(bottom.feedback.card.top >= 0 && bottom.feedback.card.bottom <= bottom.viewport);
        assert.match(bottom.feedback.text, /Current owned in-flow feedback after the chapter prose/);
        await command(page, 'feedback.clear');
        const cleared = await sample(page);
        assertFullTail(cleared, ['1', '2']);
        assert.equal(cleared.feedback, null);
        assert.equal(cleared.bodyEnd, before.bodyEnd);
        assert.deepEqual(cleared.boundaries, before.boundaries);
        await append(page, '3', paragraphs('New last', 8));
        const appended = await sample(page);
        assertFullTail(appended, ['1', '2', '3']);
        assert.equal(await command(page, 'chapter.remove', { chapterId: '3' }), true);
        await settle(page);
        const restored = await sample(page);
        assertFullTail(restored, ['1', '2']);
        assert.equal(restored.bodyEnd, before.bodyEnd);
        assert.deepEqual(restored.boundaries, before.boundaries);
        assert.equal(await command(page, 'chapter.remove', { chapterId: '2' }), true);
        await settle(page);
        const removed = await page.evaluate(id => ({
          ids: window.__boundaryProgress.measureChapterBoundaries(document.querySelector('[data-nekori-reader-root]')).map(value => value.chapterId),
          authoredImageConnected: window.__authoredImages.find(image => image.id === id).node.isConnected,
        }), id);
        assert.deepEqual(removed, { ids: ['1'], authoredImageConnected: false });
        assert.deepEqual(errors, []);
      } finally { await page.close(); }
    });
  } finally { await browser.close(); }
});
