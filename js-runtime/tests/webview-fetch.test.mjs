import assert from 'node:assert/strict';
import { test } from 'node:test';
import {
  fetchPageForSite,
  originOf,
  validateSameOriginUrl,
  webviewModuleFor,
} from '../src/plugins/helpers/webviewFetch.ts';

const SITE = 'https://fenrirealm.com/';

function recordingNative(answer) {
  const calls = [];
  const native = async (...args) => {
    calls.push(args);
    return typeof answer === 'function' ? answer(...args) : answer;
  };
  return { calls, native };
}

test('originOf lower-cases and drops default ports', () => {
  assert.equal(originOf('HTTPS://Example.COM:443/a?b#c'), 'https://example.com');
  assert.equal(originOf('http://example.com:80'), 'http://example.com');
  assert.equal(originOf('http://example.com:8080/x'), 'http://example.com:8080');
  assert.equal(originOf('https://user:pw@example.com/x'), 'https://example.com');
  assert.equal(originOf('ftp://example.com/'), undefined);
  assert.equal(originOf('javascript:alert(1)'), undefined);
  assert.equal(originOf('/relative/path'), undefined);
});

test('validateSameOriginUrl accepts the plugin site only', () => {
  assert.equal(
    validateSameOriginUrl('https://fenrirealm.com/series/x/chapter-1', SITE),
    'https://fenrirealm.com/series/x/chapter-1',
  );
  assert.throws(
    () => validateSameOriginUrl('https://evil.example/', SITE),
    /cross-origin URL \(https:\/\/evil\.example\) is not allowed for https:\/\/fenrirealm\.com/,
  );
  // A look-alike host built on the site's name is another origin.
  assert.throws(
    () => validateSameOriginUrl('https://fenrirealm.com.evil.example/', SITE),
    /cross-origin/,
  );
  assert.throws(() => validateSameOriginUrl('http://fenrirealm.com/', SITE), /cross-origin/);
  assert.throws(() => validateSameOriginUrl('file:///etc/hosts', SITE), /unsupported protocol/);
  assert.throws(() => validateSameOriginUrl('not a url', SITE), /invalid URL/);
  assert.throws(() => validateSameOriginUrl('https://fenrirealm.com/', undefined), /site is not configured/);
});

test('passes options to the app and returns its answer', async () => {
  const { calls, native } = recordingNative(
    JSON.stringify({ ok: true, url: 'https://fenrirealm.com/r', title: 'T', html: '<p>x</p>' }),
  );
  const result = await fetchPageForSite(
    'https://fenrirealm.com/c',
    SITE,
    { waitForSelector: 'div.reader p', timeoutMs: 60000, settleMs: 0, userAgent: 'UA' },
    native,
  );
  assert.deepEqual(calls, [['https://fenrirealm.com/c', 'div.reader p', 60000, 0, 'UA']]);
  assert.deepEqual(result, { ok: true, url: 'https://fenrirealm.com/r', title: 'T', html: '<p>x</p>' });
});

test('missing options become "not given" values', async () => {
  const { calls, native } = recordingNative(JSON.stringify({ ok: false, html: '' }));
  const result = await fetchPageForSite('https://fenrirealm.com/c', SITE, undefined, native);
  assert.deepEqual(calls, [['https://fenrirealm.com/c', '', 0, -1, '']]);
  // No url in the answer: the requested one is reported.
  assert.deepEqual(result, { ok: false, url: 'https://fenrirealm.com/c', title: '', html: '' });
});

test('non-finite numbers are not passed through', async () => {
  const { calls, native } = recordingNative(JSON.stringify({ ok: true, html: '' }));
  await fetchPageForSite('https://fenrirealm.com/c', SITE, { timeoutMs: NaN, settleMs: Infinity }, native);
  assert.equal(calls[0][2], 0);
  assert.equal(calls[0][3], -1);
});

test('a cross-origin URL never reaches the app', async () => {
  const { calls, native } = recordingNative('{}');
  await assert.rejects(
    fetchPageForSite('https://other.example/', SITE, undefined, native),
    /cross-origin/,
  );
  assert.equal(calls.length, 0);
});

test('a malformed answer is an error, not an empty page', async () => {
  for (const answer of ['not json', 'null', JSON.stringify({ ok: 'yes', html: '' }), JSON.stringify({ ok: true })]) {
    const { native } = recordingNative(answer);
    await assert.rejects(
      fetchPageForSite('https://fenrirealm.com/c', SITE, undefined, native),
      /malformed answer/,
    );
  }
});

test('a failure in the app reaches the plugin', async () => {
  const native = async () => {
    throw new Error('fetchPage: unsupported URL');
  };
  await assert.rejects(
    fetchPageForSite('https://fenrirealm.com/c', SITE, undefined, native),
    /unsupported URL/,
  );
});

test('@nekori/webview keeps its other exports and binds fetchPage to the plugin site', async () => {
  const solveCloudflare = async () => false;
  let site;
  const { calls, native } = recordingNative(JSON.stringify({ ok: true, url: '', html: '<p>x</p>', title: '' }));
  const mod = webviewModuleFor({ solveCloudflare }, () => site, native);
  assert.equal(mod.solveCloudflare, solveCloudflare);
  // The plugin is still being loaded when it requires the module: the site is read per call.
  site = SITE;
  const result = await mod.fetchPage('https://fenrirealm.com/c', { waitForSelector: 'p' });
  assert.equal(result.html, '<p>x</p>');
  assert.equal(calls[0][0], 'https://fenrirealm.com/c');
  await assert.rejects(mod.fetchPage('https://other.example/'), /fetchPage: cross-origin/);
  assert.equal(calls.length, 1);
});
