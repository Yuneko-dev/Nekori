import assert from 'node:assert/strict';
import { test } from 'node:test';
import { normalizeChapterContent } from '../src/plugins/helpers/chapterContent.ts';

import { normalizePluginChapters, normalizePluginNovel } from '../src/plugins/helpers/chapterPage.ts';

test('LNReader is normalized upward; Nekori keeps an object', () => {
  const legacy = normalizeChapterContent('<p>Legacy</p>', false);
  assert.equal(legacy.state, 'ready'); assert.equal(legacy.type, 'novel'); assert.equal(legacy.html, '<p>Legacy</p>');
  const content = { state: 'ready', type: 'video', html: '<div>Player</div>', noCache: true };
  assert.deepEqual(normalizeChapterContent(content, true), content);
  assert.throws(() => normalizeChapterContent(content, false));
  assert.throws(() => normalizeChapterContent('string', true));
});
test('checkpoint flags are forced without injecting HTML markers', () => {
  const content = { state: 'checkpoint', type: 'mixed', html: '<div>Captcha</div>', checkpointMessage: 'Solve & retry' };
  assert.deepEqual(normalizeChapterContent(content, true), { ...content, noCache: true, noPrefetch: true });
});
test('legacy markers are read only in the legacy adapter', () => {
  const html = '<meta id="no-cache-marker"><meta id="no-prefetch-marker"><meta name="lnreader-chapter-type" content="video">';
  assert.deepEqual(normalizeChapterContent(html, false), { state: 'ready', type: 'video', noCache: true, noPrefetch: true, html });
  const native = normalizeChapterContent({ state: 'ready', type: 'novel', html }, true);
  assert.equal(native.type, 'novel'); assert.equal(native.noCache, undefined);
});
test('invalid fields fail at the boundary', () => {
  for (const extra of [{ state: 'bad' }, { type: 'audio' }, { noCache: 'false' }, { html: 1 }, { checkpointMessage: 3 }]) {
    assert.throws(() => normalizeChapterContent({ state: 'ready', type: 'novel', html: 'text', ...extra }, true));
  }
});

test('paged metadata defaults only missing pages and keeps chapter order and opaque paths', () => {
  const chapters = [
    { path: '//entry/#old', scanlator: [' A ', '', ' B'] },
    { path: '//entry/#new', page: '2' },
  ];
  const novel = normalizePluginNovel('fixture', { chapters, totalPages: 2 }, true);
  assert.deepEqual(novel.chapters.map(({ path, page, scanlator }) => [path, page, scanlator]), [
    ['//entry/#old', '1', 'A, B'], ['//entry/#new', '2', undefined],
  ]);
  assert.equal(chapters[0].page, undefined);
  for (const page of ['', '01', '0', ' 2', 2]) {
    assert.throws(() => normalizePluginNovel('fixture', {
      chapters: [{ path: '/bad', page }], totalPages: 2,
    }, true), /parseNovel returned invalid page .* for chapter "\/bad"/);
  }
});

test('parsePage binds chapters to the requested page and rejects invalid requests even for empty results', () => {
  const [chapter] = normalizePluginChapters('fixture', [{ page: 'Volume II' }], 'parsePage', { pageOverride: '12' });
  assert.equal(chapter.page, '12');
  assert.throws(() => normalizePluginChapters('fixture', [], 'parsePage', { pageOverride: '012' }),
    /parsePage was called with invalid page "012"/);
});

test('non-paged metadata retains volume labels but rejects legacy markers and paged totals', () => {
  const chapters = [{ page: ' Volume II ' }, { page: '  ' }];
  const novel = normalizePluginNovel('fixture', { totalPages: 1, chapters }, false);
  assert.equal(novel.totalPages, 0);
  assert.deepEqual(novel.chapters.map(c => c.page), [' Volume II ', 'Default']);
  assert.throws(() => normalizePluginNovel('fixture', { chapters: [{ page: 'Vol\u200b' }] }, false), /legacy volume marker/);
  assert.throws(() => normalizePluginNovel('fixture', { chapters, totalPages: 2 }, false), /non-paged plugin/);
  for (const totalPages of [undefined, 0, 1.5, '2']) {
    assert.throws(() => normalizePluginNovel('fixture', { chapters, totalPages }, true), /invalid totalPages/);
  }
});

test('parsePage rejects a plugin response object in place of a chapter array', () => {
  assert.throws(
    () => normalizePluginChapters('fixture', { chapters: [] }, 'parsePage', { pageOverride: '2' }),
    { message: '[fixture] parsePage returned an invalid chapter list' },
  );
});

test('structured noPrefetch accepts booleans and rejects string flags', () => {
  const chapter = { state: 'ready', type: 'image', html: '', noPrefetch: false };
  assert.deepEqual(normalizeChapterContent(chapter, true), chapter);
  assert.throws(() => normalizeChapterContent({ ...chapter, noPrefetch: 'false' }, true), /Invalid chapter response/);
});

test('chapter credits normalize strings and discard whitespace-only lists', () => {
  const chapters = [{ scanlator: ' Team ' }, { scanlator: ['  '] }];
  assert.deepEqual(normalizePluginChapters('fixture', chapters, 'parseNovel').map(c => c.scanlator), ['Team', undefined]);
});

test('invalid pages identify chapters by name or position when paths are missing', () => {
  for (const [chapter, identity] of [[{ name: 'Intro', page: 0 }, 'Intro'], [{ page: 0 }, '#1']]) {
    assert.throws(() => normalizePluginChapters('fixture', [chapter], 'parseNovel'), {
      message: `[fixture] parseNovel returned invalid page 0 for chapter "${identity}": page must be a string`,
    });
  }
});

test('a plugin getter throwing a string retains its reason in page diagnostics', () => {
  const item = { path: '/intro', page: '1', get name() { throw 'metadata unavailable'; } };
  assert.throws(() => normalizePluginChapters('fixture', [item], 'parseNovel'),
    /for chapter "\/intro": metadata unavailable/);
});
