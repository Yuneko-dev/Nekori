import assert from 'node:assert/strict';
import test from 'node:test';
import { registerHooks } from 'node:module';
import { readFileSync } from 'node:fs';

// Mirror the bundler's text import for the skin stylesheet.
const hook = registerHooks({ load(url, context, next) {
  if (!new URL(url).pathname.endsWith('/styles/player.css')) return next(url, context);
  const css = readFileSync(new URL(url), 'utf8');
  return { format: 'module', shortCircuit: true, source: 'export default ' + JSON.stringify(css) };
} });
const { createPlayer } = await import('../src/media/player-controller.ts');
hook.deregister();

function fixture(mode) {
  const events = [];
  const host = {
    root: { ownerDocument: { defaultView: {}, baseURI: 'https://reader.test/' } },
    emit: (name, payload) => events.push([name, payload]),
  };
  return { player: createPlayer(host, { mode, video: {} }), events };
}

test('download player reports unsupported formats and missing sinks through native download errors', async () => {
  const { player, events } = fixture('download');
  await player.playDash('/manifest.mpd');
  await player.playIframe('/embed');
  await player.playDirect('/video.mp4');
  await player.playHls('/manifest.m3u8');
  assert.deepEqual(events, [
    ['media.download.error', { code: 'plugin', message: 'DASH and DRM video downloads are not supported' }],
    ['media.download.error', { code: 'iframe', message: 'Iframe video downloads are not supported' }],
    ...Array.from({ length: 2 }, () => ['media.download.error', { code: 'plugin', message: 'Video download sink is unavailable' }]),
  ]);
});

test('playback rejects invalid iframe URLs before mounting and ignores requests after disposal', async () => {
  const { player, events } = fixture('playback');
  await player.playIframe('http://[');
  await player.playIframe('data:text/plain,hello');
  player.dispose();
  player.dispose();
  await Promise.all([player.playDirect('/v'), player.playHls('/h'), player.playDash('/d'), player.playIframe('/i')]);
  assert.deepEqual(events, [
    ['reader.error', { message: 'Invalid iframe URL: http://[' }],
    ['reader.error', { message: 'Unsupported iframe protocol: data:' }],
  ]);
});

test('iframe playback resolves relative sources, reports load failure and removes replaced frames', async () => {
  const frames = [];
  const removed = [];
  const events = [];
  const document = {
    baseURI: 'https://reader.test/book/chapter',
    defaultView: {},
    body: { append() {} },
    createElement(tag) {
      const element = {
        sandbox: new Set(),
        classList: { toggle() {} },
        append(child) { frames.push(child); },
        remove() { removed.push(this); },
      };
      if (tag === 'iframe') {
        element.sandbox = { add: (...tokens) => { element.tokens = tokens; } };
      }
      return element;
    },
  };
  const player = createPlayer({
    root: { ownerDocument: document, prepend() {} },
    emit: (name, payload) => events.push([name, payload]),
  }, { mode: 'playback', video: {} });
  await player.playIframe('embed');
  const [first] = frames;
  assert.equal(first.src, 'https://reader.test/book/embed');
  assert.equal(first.allowFullscreen, true);
  assert.deepEqual(first.tokens, ['allow-scripts', 'allow-same-origin', 'allow-presentation']);
  first.onerror();
  await player.playIframe('/second');
  assert.ok(removed.includes(first));
  assert.equal(frames[1].src, 'https://reader.test/second');
  player.dispose();
  assert.ok(removed.includes(frames[1]));
  frames[1].onerror();
  assert.deepEqual(events, [['reader.error', { message: 'Iframe failed to load' }]]);
});

function playback({ engine, grant = true, supported = true, nextChapter, brokenSkin = false } = {}) {
  const calls = [], media = [], elements = [], dismiss = new EventTarget();
  const document = {
    defaultView: { customElements: { get: () => true }, Hls: { isSupported: () => supported } },
    body: { append() {} },
    createElement(tag) {
      const element = Object.assign(new EventTarget(), {
        engine, duration: 100, play: async () => { calls.push('play'); },
        content: { firstElementChild: {} }, shadowRoot: { querySelector: () => null, querySelectorAll: () => [] },
        classList: { toggle() {} }, append() {}, prepend() {}, remove() {}, setAttribute() {},
      });
      elements.push(element);
      element.children = [];
      element.append = child => element.children.push(child);
      if (tag === "template") element.content.firstElementChild = {
        querySelector: selector => selector.includes("dismiss") ? dismiss : new EventTarget(),
      };
      if (tag === "video-skin" && brokenSkin) element.shadowRoot = null;
      else if (tag === "video-skin" && nextChapter) element.shadowRoot = {
        querySelector: selector => selector === "media-container" ? element : null,
        querySelectorAll: () => [], prepend() {},
      };
      element.getAttribute = () => null;
      if (['video', 'hlsjs-video', 'dash-video'].includes(tag)) media.push(element);
      return element;
    },
  };
  const player = createPlayer({
    root: { ownerDocument: document, prepend() {} },
    nextChapter, request: async name => { calls.push(name); return grant; },
    emit: (name, payload) => calls.push([name, payload]),
  }, { mode: 'playback', video: {} });
  return { calls, media, player, elements, dismiss };
}

test('direct playback starts immediately; HLS waits for metadata and disables fragment capture', async () => {
  const { calls, media, player } = playback();
  await player.playDirect('/clip');
  assert.equal(media[0].src, '/clip');
  await player.playHls('/stream', { tsundokuCaptureFragments: true });
  assert.equal(media[1].src, '/stream');
  assert.equal(media[1].source.engine.hlsJs.tsundokuCaptureFragments, false);
  assert.deepEqual(calls, ['play']);
  media[1].dispatchEvent(new Event('loadedmetadata'));
  assert.deepEqual(calls, ['play', 'play']);
  player.dispose();
});

test('protected DASH gates the source on permission and detaches it on disposal', async () => {
  for (const grant of [false, true]) {
    const applied = [];
    const engine = { setProtectionData: data => applied.push(data), attachSource: url => applied.push(url) };
    const { calls, media, player } = playback({ grant, engine });
    const config = { settings: { streaming: {} }, protectionData: { widevine: {} } };
    await player.playDash('/movie', config);
    assert.equal(calls[0], 'media.requestProtectedPlayback');
    assert.equal(media[0].src, grant ? '/movie' : undefined);
    if (grant) assert.deepEqual(media[0].source.engine.dashJs, config.settings);
    else assert.match(calls[1][1].message, /incognito/);
    player.dispose();
    assert.deepEqual(applied, grant ? [config.protectionData, null] : []);
  }
});

test('DASH engine errors reach the reader and a broken skin reports initialization failure', async () => {
  let report;
  const { player, calls } = playback({ engine: { on: (_, listener) => { report = listener; } } });
  await player.playDash('/manifest');
  report({ error: { message: 'manifest expired' } });
  assert.deepEqual(calls, [['reader.error', { message: 'DASH playback failed: manifest expired' }]]);
  player.dispose();

  const broken = playback({ brokenSkin: true });
  await broken.player.playDirect('/clip');
  assert.equal(broken.calls.length, 1);
  assert.equal(broken.calls[0][0], 'reader.error');
  assert.match(broken.calls[0][1].message, /initialization failed: .*shadow root/);
  broken.player.dispose();
});

test('dismiss hides next-up; subtitle diagnostics follow the debug toggle', async () => {
  const { player, elements, media, dismiss } = playback({ nextChapter: { name: 'Next' } });
  await player.playDirect('/clip');
  const popup = elements.find(e => e.innerHTML?.includes('nekori-nextup'))?.content.firstElementChild;
  assert.ok(popup);
  popup.hidden = false;
  dismiss.dispatchEvent(new Event('click'));
  assert.equal(popup.hidden, true);
  player.setDebug(true);
  await player.addSubtitles({ label: 'English', content: 'WEBVTT' });
  assert.equal(media[0].children.at(-1).label, 'English');
  const overlay = elements.find(e => e.id === 'nekori-debug-overlay');
  assert.match(overlay.children.at(-1).textContent, /Subtitle added: English/);
  player.toggleDebug();
  await player.addSubtitles({ label: 'Missing' });
  assert.equal(overlay.children.length, 1);
  player.dispose();
});

test('configured HLS download cleans up its sink when hls.js is unavailable', async () => {
  const calls = [];
  const player = createPlayer({
    root: { ownerDocument: { defaultView: {} } },
    emit: (...args) => calls.push(args),
    fetchNative: async (url, init) => { calls.push([init.method, url]); return new Response(); },
  }, { mode: 'download', video: {}, downloadEndpoint: 'https://sink.test' });
  await player.playHls('/stream');
  assert.deepEqual(calls, [
    ['media.download.error', { code: 'plugin', message: 'hls.js is unavailable' }],
    ['DELETE', 'https://sink.test/sink'],
  ]);
  player.dispose();
});
