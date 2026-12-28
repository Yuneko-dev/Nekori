import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import vm from 'node:vm';

const kotlin = readFileSync(new URL('../../main/java/eu/kanade/presentation/webview/PopupBlockerScript.kt', import.meta.url), 'utf8');
const source = kotlin.match(/private const val SOURCE = """([\s\S]*?)"""/)[1];

function page({ frame = false, protocol = 'https:' } = {}) {
  const messages = [];
  const calls = [];
  const listeners = new Set();
  class Anchor {
    constructor(href, target = '_blank') { this.href = href; this.target = target; }
    getAttribute(name) { return name === 'target' ? this.target : null; }
    hasAttribute() { return false; }
  }
  const original = function (...args) { calls.push({ args, receiver: this }); return null; };
  const window = { open: original, __nekoriPopupSuggestion: { postMessage: value => messages.push(JSON.parse(value)) } };
  window.top = frame ? {} : window;
  const context = vm.createContext({
    window, URL, Date, Math, HTMLAnchorElement: Anchor, queueMicrotask,
    location: { protocol, href: `${protocol}//novels.test/chapter/1` },
    document: {
      baseURI: `${protocol}//novels.test/chapter/1`,
      addEventListener: (_, fn) => listeners.add(fn),
      removeEventListener: (_, fn) => listeners.delete(fn),
      querySelector: () => null,
    },
  });
  const install = (session = 'first') => vm.runInContext(source.replace('__SESSION__', JSON.stringify(session)), context);
  const click = (anchor, extras = {}) => {
    const event = { isTrusted: true, button: 0, defaultPrevented: false, composedPath: () => [anchor], ...extras };
    for (const listener of listeners) listener(event);
    return event;
  };
  install();
  return { window, calls, messages, original, listeners, Anchor, click, install };
}

test('window.open only suggests HTTP(S) new-window destinations and preserves native calls', () => {
  const p = page();
  assert.equal(p.window.open('../next'), null);
  assert.equal(p.messages[0].url, 'https://novels.test/next');
  assert.equal(p.messages[0].page, 'https://novels.test/chapter/1');
  assert.equal(p.messages[0].session, 'first');
  assert.ok(p.messages[0].documentId);
  for (const url of ['', 'about:blank', 'javascript:alert(1)', 'https://user:pass@ads.test', 'https://[broken']) p.window.open(url);
  for (const target of ['_self', '_top', '_parent', 'existing']) p.window.open('/same', target);
  assert.equal(p.messages.length, 1);
  assert.equal(p.calls.length, 10);
  assert.equal(p.calls[0].receiver, p.window);
});

test('blank links preserve click handlers and snapshot their proposed URL', async () => {
  const p = page();
  const anchor = new p.Anchor('https://other.test/original');
  p.click(anchor);
  anchor.href = 'https://other.test/replaced';
  await Promise.resolve();
  assert.equal(p.messages[0].url, 'https://other.test/original');
  assert.equal(p.calls.length, 0);
  const cancelled = p.click(anchor);
  cancelled.defaultPrevented = true;
  p.click(anchor, { isTrusted: false });
  p.click(new p.Anchor('https://other.test/', '_self'));
  await Promise.resolve();
  assert.equal(p.messages.length, 1);
});

test('disable restores the live document and discards queued link suggestions', async () => {
  const p = page();
  p.click(new p.Anchor('https://other.test/'));
  p.window.__nekoriPopupStrict.restore();
  assert.equal(p.window.open, p.original);
  assert.equal(p.listeners.size, 0);
  assert.equal(p.window.__nekoriPopupStrict, undefined);
  await Promise.resolve();
  p.window.open('/normal');
  assert.equal(p.messages.length, 0);
  assert.equal(p.calls.length, 1);
});

test('reinjection is idempotent, replaces old session and preserves later site changes', () => {
  const p = page();
  const first = p.window.open;
  p.install();
  assert.equal(p.window.open, first);
  assert.equal(p.listeners.size, 1);
  p.install('second');
  first('/stale');
  assert.equal(p.messages.length, 0);
  p.window.open('/fresh');
  assert.equal(p.messages[0].session, 'second');
  const siteOpen = () => 42;
  p.window.open = siteOpen;
  p.window.__nekoriPopupStrict.restore();
  assert.equal(p.window.open, siteOpen);
});

test('subframes and non-HTTP documents receive no hook', () => {
  for (const options of [{ frame: true }, { protocol: 'file:' }]) {
    const p = page(options);
    assert.equal(p.window.open, p.original);
    assert.equal(p.listeners.size, 0);
    assert.equal(p.window.__nekoriPopupStrict, undefined);
  }
});
