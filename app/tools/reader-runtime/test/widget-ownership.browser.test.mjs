import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { build } from 'esbuild';
import test from 'node:test';
import { browserTest, chromium, chromiumPath } from '../../../src/test/js/browser-test-setup.mjs';
import { compileReaderCss, readerConfig } from './feedback-layout.fixture.mjs';

const packageDir = fileURLToPath(new URL('..', import.meta.url));
const imageSrc = 'data:image/svg+xml,' + encodeURIComponent(
  '<svg xmlns="http://www.w3.org/2000/svg" width="320" height="180"><rect width="320" height="180" fill="#6699aa"/></svg>',
);
const firstLabels = { hasNext: true, finishedText: 'Finished chapter', nextText: 'Open next chapter', noNextText: 'No next chapter' };
const lastLabels = { hasNext: false, finishedText: 'Finished again', nextText: 'Unused next label', noNextText: 'Last chapter reached' };
let assets;

function compileWidgets() {
  assets ??= Promise.all([
    build({
      absWorkingDir: packageDir,
      stdin: {
        contents: `
          import { createWidgets } from './src/widgets/index.ts';
          import { createRuntimeHost } from './src/runtime/host.ts';
          import { parseReaderConfig } from './src/protocol/reader-config.ts';
          window.widgetProduction = { createWidgets, createRuntimeHost, parseReaderConfig };
        `,
        resolveDir: packageDir, sourcefile: 'widget-ownership-entry.ts', loader: 'ts',
      },
      bundle: true, format: 'iife', platform: 'browser', target: 'chrome138', write: false,
      plugins: [{
        name: 'widget-ownership-inline-css',
        setup(builder) {
          builder.onResolve({ filter: /\.css\?inline$/ }, (args) => ({
            path: path.resolve(args.resolveDir, args.path.replace(/\?inline$/, '')), namespace: 'inline-css',
          }));
          builder.onLoad({ filter: /.*/, namespace: 'inline-css' }, async (args) => ({
            contents: await readFile(args.path, 'utf8'), loader: 'text',
          }));
        },
      }],
    }).then((result) => result.outputFiles[0].text),
    compileReaderCss(),
  ]);
  return assets;
}

async function fixture(t, { id = '', embedding = false, errorDocument = false } = {}) {
  const browser = await chromium.launch({ executablePath: chromiumPath });
  t.diagnostic(`Chromium ${browser.version()}`);
  const pageErrors = [];
  t.after(async () => { await browser.close(); assert.deepEqual(pageErrors, []); });
  const page = await browser.newPage({ viewport: { width: 432, height: 900 } });
  page.on('pageerror', (error) => pageErrors.push(error.stack));
  const [entry, css] = await compileWidgets();
  const image = `<img ${id ? `id="${id}"` : ''} src="${imageSrc}" alt="Authored plate">`;
  const chapter = `<nekori-chapter class="nekori-chapter" data-nekori-chapter-id="1">
    <p>Before illustration. Ordinary chapter prose.</p>${embedding ? '' : image}
    <p>After illustration. Drag reading here.</p></nekori-chapter>`;
  const content = `${embedding ? image : ''}${errorDocument ? '' : chapter}${embedding ? '' : '<div id="reader-ui"></div>'}`;
  // Native order: chapter (including the converted image) precedes the owned UI DIV.
  // The embedding control deliberately has a direct-child IMG#reader-ui, but no UI slot.
  await page.setContent(`<!doctype html><html lang="en"><head>
    <meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1, user-scalable=no">
    <style>${css}
      :root { --reader-margin-top:24px; --reader-margin-bottom:24px; --reader-margin-left:20px; --reader-margin-right:20px;
        --reader-font-size:16px; --reader-font-family:system-ui; --reader-line-height:1.45; --reader-paragraph-spacing:8px;
        --reader-paragraph-indent:0; --reader-text-color:#222; --reader-background-color:#fff;
        --md-sys-color-surface:#fff; --md-sys-color-primary:#4050a0; --md-sys-color-on-primary:#fff; --reader-text-align:left; }
      html { scroll-behavior:auto; }
    </style></head><body ${errorDocument ? 'data-nekori-error-document' : ''}>
    ${embedding ? content : `<div id="nekori-reader" class="nekori-reader" data-nekori-reader-root>${content}</div>`}
    </body></html>`);
  await page.addScriptTag({ content: entry });
  const config = readerConfig({ name: 'widget-ownership', enabled: false, direction: 'ltr', spread: 'single' });
  config.ui.bionicEnabled = false;
  await page.evaluate(async ({ rawConfig, embedding }) => {
    const { createWidgets, createRuntimeHost, parseReaderConfig } = window.widgetProduction;
    const config = parseReaderConfig(rawConfig);
    const root = embedding ? document.body : document.querySelector('[data-nekori-reader-root]');
    const chapter = root.querySelector('nekori-chapter');
    const image = embedding ? root.querySelector(':scope > img') : chapter?.querySelector('img');
    const slot = root.querySelector(':scope > div[id="reader-ui"]');
    // Retain structural references before creating widgets or sending any commands.
    const original = image ? { id: image.id, src: image.getAttribute('src'), parent: image.parentElement } : null;
    const messages = [];
    const transport = { onmessage: null, postMessage: (raw) => messages.push(JSON.parse(raw)) };
    const host = createRuntimeHost({ root, config, transport });
    const h = { root, chapter, image, original, slot, mount: slot ?? document.body, host, config, transport, messages, footers: [] };
    window.widgetHarness = h;
    h.create = () => {
      const before = new Set(document.querySelectorAll('div'));
      h.widgets = createWidgets({ root, host, config, layout: null });
      const added = [...document.querySelectorAll('div')].filter((node) => !before.has(node));
      h.modal = added.find((node) => node.id === 'nekori-image-modal');
      h.tts = added.find((node) => node.id === 'nekori-tts-controller');
    };
    await host.start([h.create]);
    if (image) await image.decode();
  }, { rawConfig: config, embedding });
  assert.deepEqual(await page.evaluate(() => window.widgetHarness.messages.map((message) => message.kind)), ['boot', 'ready']);
  return page;
}

async function command(page, requestId, method, payload = {}) {
  await page.evaluate(({ requestId, method, payload }) => {
    const h = window.widgetHarness;
    h.transport.onmessage({ data: JSON.stringify({ protocolVersion: 1, documentId: h.config.documentId,
      kind: 'command', requestId, method, payload }) });
  }, { requestId, method, payload });
  await page.waitForFunction((id) => window.widgetHarness.messages.some(
    (message) => message.kind === 'result' && message.requestId === id,
  ), requestId);
  return page.evaluate((id) => window.widgetHarness.messages.find(
    (message) => message.kind === 'result' && message.requestId === id,
  ), requestId);
}

async function assertImageSurvives(page) {
  const state = await page.evaluate(() => {
    const { image, original } = window.widgetHarness;
    return { connected: image.isConnected, sameParent: image.parentElement === original.parent,
      sameImage: [...original.parent.children].includes(image), id: image.id, src: image.getAttribute('src'),
      originalId: original.id, originalSrc: original.src, childCount: image.childElementCount };
  });
  assert.deepEqual(state, { connected: true, sameParent: true, sameImage: true, id: state.originalId,
    src: imageSrc, originalId: state.originalId, originalSrc: imageSrc, childCount: 0 });
}

async function modalAndTtsState(page) {
  return page.evaluate(() => {
    const h = window.widgetHarness;
    const visible = (node) => {
      const rect = node.getBoundingClientRect();
      return node.checkVisibility() && rect.width > 0 && rect.height > 0;
    };
    return { modalOwnedMount: h.modal.parentElement === h.mount, ttsOwnedMount: h.tts.parentElement === h.mount,
      modalVisible: visible(h.modal), ttsVisible: visible(h.tts.querySelector('button')),
      modalSource: h.modal.querySelector('img').getAttribute('src') };
  });
}

async function openAndCloseImage(page) {
  await page.getByRole('img', { name: 'Authored plate', exact: true }).click({ button: 'right' });
  await page.waitForFunction(() => {
    const modal = window.widgetHarness.modal;
    const image = modal.querySelector('img');
    return modal.classList.contains('show') && image.complete && image.naturalWidth > 0;
  });
  assert.deepEqual(await modalAndTtsState(page), {
    modalOwnedMount: true, ttsOwnedMount: true, modalVisible: true, ttsVisible: true, modalSource: imageSrc,
  });
  await page.keyboard.press('Escape');
  assert.equal(await page.evaluate(() => window.widgetHarness.modal.checkVisibility()), false);
  await assertImageSurvives(page);
}

async function configureFooter(page, requestId, labels) {
  await page.evaluate(() => { window.widgetHarness.beforeFooter = new Set(document.querySelectorAll('div')); });
  assert.equal((await command(page, requestId, 'ui.configureNextChapter', labels)).error, undefined);
  await page.evaluate(() => {
    const h = window.widgetHarness;
    h.footer = [...document.querySelectorAll('div')].find(
      (node) => !h.beforeFooter.has(node) && node.id === 'nekori-next-chapter',
    );
    if (h.footer) h.footers.push(h.footer);
  });
}

async function footerState(page) {
  return page.evaluate(() => {
    const h = window.widgetHarness;
    // Count captured, created nodes, not global ID matches (the authored image may share the ID).
    return { connectedOwnedFooters: h.footers.filter((node) => node.isConnected).length,
      ownedMount: h.footer?.parentElement === h.mount, text: h.footer?.textContent,
      hasNext: Boolean(h.footer?.querySelector('button')), previousRemoved: h.footers.slice(0, -1).every((node) => !node.isConnected) };
  });
}

browserTest(test, 'authored IMG#reader-ui cannot capture modal, TTS, or footer in the actual widget composition', async (t) => {
  const page = await fixture(t, { id: 'reader-ui' });
  assert.equal((await command(page, 'configure', 'ui.configure', {
    bionicEnabled: false, ttsEnabled: true, labels: { tts: 'Read aloud', imageClose: 'Close image' },
  })).error, undefined);
  await openAndCloseImage(page);

  // A later chapter can follow the UI slot; refresh and footer configuration must retain the slot.
  await page.evaluate(() => {
    const h = window.widgetHarness;
    const next = document.createElement('nekori-chapter');
    next.setAttribute('data-nekori-chapter-id', '2');
    next.innerHTML = '<p>Appended chapter text.</p>';
    h.root.append(next);
  });
  assert.equal((await command(page, 'refresh', 'ui.refresh')).error, undefined);
  await configureFooter(page, 'footer', firstLabels);
  assert.deepEqual(await footerState(page), { connectedOwnedFooters: 1, ownedMount: true,
    text: firstLabels.finishedText + firstLabels.nextText, hasNext: true, previousRemoved: true });
  assert.equal((await command(page, 'extract', 'tts.extractText', { chapterId: '1' })).payload,
    'Before illustration. Ordinary chapter prose.\nAfter illustration. Drag reading here.');

  const action = page.getByRole('button', { name: 'Read aloud', exact: true });
  await action.click();
  const buttonBox = await action.boundingBox();
  const paragraphBox = await page.locator('nekori-chapter[data-nekori-chapter-id="1"] > p').nth(1).boundingBox();
  assert.ok(buttonBox && paragraphBox);
  const x = paragraphBox.x + paragraphBox.width / 2;
  const y = paragraphBox.y + paragraphBox.height / 2;
  await page.mouse.move(buttonBox.x + buttonBox.width / 2, buttonBox.y + buttonBox.height / 2);
  await page.mouse.down();
  await page.mouse.move(x, y, { steps: 8 });
  assert.equal(await page.locator('nekori-chapter[data-nekori-chapter-id="1"] > p').nth(1).evaluate(
    (paragraph) => paragraph.classList.contains('highlight'),
  ), true);
  await page.mouse.up();
  assert.deepEqual(await page.evaluate(() => {
    const h = window.widgetHarness;
    return { taggedProse: h.chapter.querySelectorAll('p')[1].getAttribute('data-nekori-tts-target'),
      taggedUi: h.mount.querySelector('[data-nekori-tts-target]') !== null,
      events: h.messages.filter((message) => message.kind === 'event').map((message) => message.method) };
  }), { taggedProse: '1', taggedUi: false, events: ['tts.toggle', 'tts.startAtTaggedParagraph'] });
  assert.equal((await command(page, 'tagged', 'tts.taggedParagraph', { chapterId: '1' })).payload, 1);
  await assertImageSurvives(page);
});

browserTest(test, 'footer rerender, dispose, and recreate remove only owned nodes, never IMG#nekori-next-chapter', async (t) => {
  const page = await fixture(t, { id: 'nekori-next-chapter' });
  await configureFooter(page, 'first', firstLabels);
  await assertImageSurvives(page);
  assert.deepEqual(await footerState(page), { connectedOwnedFooters: 1, ownedMount: true,
    text: firstLabels.finishedText + firstLabels.nextText, hasNext: true, previousRemoved: true });
  await page.getByRole('button', { name: firstLabels.nextText, exact: true }).click();
  assert.equal(await page.evaluate(() => window.widgetHarness.messages.filter(
    (message) => message.kind === 'event' && message.method === 'navigation.openNext',
  ).length), 1);
  await configureFooter(page, 'second', lastLabels);
  await assertImageSurvives(page);
  assert.deepEqual(await footerState(page), { connectedOwnedFooters: 1, ownedMount: true,
    text: lastLabels.finishedText + lastLabels.noNextText, hasNext: false, previousRemoved: true });

  await page.evaluate(() => window.widgetHarness.widgets.dispose());
  await assertImageSurvives(page);
  assert.deepEqual(await page.evaluate(() => {
    const h = window.widgetHarness;
    return { footers: h.footers.filter((node) => node.isConnected).length, modal: h.modal.isConnected, tts: h.tts.isConnected,
      slot: h.slot.isConnected, body: document.body.isConnected };
  }), { footers: 0, modal: false, tts: false, slot: true, body: true });
  assert.equal((await command(page, 'disposed', 'ui.configureNextChapter', firstLabels)).error?.code, 'unsupported_command');
  assert.equal((await footerState(page)).connectedOwnedFooters, 0);

  // Recreate against the same real host/session; duplicate command registrations throw rather than silently replacing owners.
  await page.evaluate(() => {
    const h = window.widgetHarness;
    h.root.append(document.createElement('nekori-chapter'));
    h.create();
  });
  await configureFooter(page, 'recreated', firstLabels);
  await assertImageSurvives(page);
  assert.equal((await footerState(page)).connectedOwnedFooters, 1);
  assert.equal((await footerState(page)).previousRemoved, true);
  assert.equal((await footerState(page)).ownedMount, true);
  await page.evaluate(() => { const h = window.widgetHarness; h.widgets.dispose(); h.host.dispose(); });
  assert.equal((await footerState(page)).connectedOwnedFooters, 0);
  assert.equal(await page.evaluate(() => window.widgetHarness.transport.onmessage), null);
  await assertImageSurvives(page);
});

for (const control of [
  { name: 'no authored ID', id: '' },
  { name: 'ordinary authored ID', id: 'ordinary-plate' },
  { name: 'missing-slot body embedding with direct IMG#reader-ui', id: 'reader-ui', embedding: true },
  { name: 'native error document owned UI slot', errorDocument: true },
]) {
  browserTest(test, `widget ownership control: ${control.name}`, async (t) => {
    const page = await fixture(t, control);
    if (!control.errorDocument) await openAndCloseImage(page);
    else {
      assert.deepEqual(await page.evaluate(() => {
        const h = window.widgetHarness;
        return { nativeErrorShape: document.body.hasAttribute('data-nekori-error-document') && h.chapter === null,
          slot: h.slot.parentElement === h.root, modal: h.modal.parentElement === h.slot, tts: h.tts.parentElement === h.slot };
      }), { nativeErrorShape: true, slot: true, modal: true, tts: true });
    }
    const action = page.getByRole('button', { name: 'Read aloud', exact: true });
    assert.equal(await action.isVisible(), true);
    await action.click();
    await configureFooter(page, 'control-footer', firstLabels);
    assert.equal((await footerState(page)).connectedOwnedFooters, 1);
    assert.equal((await footerState(page)).ownedMount, true);
    await page.getByRole('button', { name: firstLabels.nextText, exact: true }).click();
    assert.deepEqual(await page.evaluate(() => window.widgetHarness.messages.filter(
      (message) => message.kind === 'event',
    ).map((message) => message.method)), ['tts.toggle', 'navigation.openNext']);
    await page.evaluate(() => { const h = window.widgetHarness; h.widgets.dispose(); h.host.dispose(); });
    if (!control.errorDocument) await assertImageSurvives(page);
    assert.equal(await page.evaluate(() => window.widgetHarness.mount.isConnected && document.body.isConnected), true);
  });
}
