import assert from 'node:assert/strict';
import test from 'node:test';
import { registerHooks } from 'node:module';
import { readFileSync } from 'node:fs';

const hook = registerHooks({ load(url, context, next) {
  if (!new URL(url).pathname.endsWith('.css')) return next(url, context);
  return { format: 'module', shortCircuit: true, source: 'export default ' + JSON.stringify(readFileSync(new URL(url), 'utf8')) };
} });
const { createReader } = await import('../src/runtime/create-reader.ts');
hook.deregister();

function fixture(video, loading = false) {
  const document = Object.assign(new EventTarget(), {
    defaultView: {}, readyState: loading ? 'loading' : 'complete', querySelector: () => null,
  });
  const root = { ownerDocument: document };
  const config = { mode: 'download', player: { mode: 'download', video } };
  const events = [];
  let cleanup;
  let disposals = 0;
  const host = { config, root, emit: (...args) => events.push(args), start: ([init]) => init(),
    onDispose: (fn) => { cleanup = fn; return () => { cleanup = null; }; },
    dispose: () => { disposals++; cleanup?.(); },
  };
  const api = createReader({ config, root, host });
  return { api, events, document, disposals: () => disposals };
}

test('download startup routes direct iframe to the downloader-specific rejection', async () => {
  const { api, events, document } = fixture({ direct: true, type: 'iframe', url: '/embed' }, true);
  assert.equal(document.defaultView.nekori, api);
  assert.equal(api.player, null);
  document.dispatchEvent(new Event('DOMContentLoaded'));
  await api.ready;
  assert.ok(api.player);
  assert.equal(api.layout, null);
  assert.deepEqual(events, [['media.download.error', { code: 'iframe', message: 'Iframe video downloads are not supported' }]]);
  api.dispose();
  assert.equal(document.defaultView.nekori, undefined);
});

test('disposing while waiting for the reader root settles ready without starting playback', async () => {
  const { api, events, document, disposals } = fixture({ direct: true }, true);
  const replacement = document.defaultView.nekori = {};
  api.dispose();
  api.dispose();
  await api.ready;
  document.dispatchEvent(new Event('DOMContentLoaded'));
  assert.equal(disposals(), 1);
  assert.equal(api.player, null);
  assert.equal(document.defaultView.nekori, replacement);
  assert.deepEqual(events, []);
});
