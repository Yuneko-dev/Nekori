import assert from 'node:assert/strict';
import test from 'node:test';
import { computeVerticalProgress, shouldLoadNextChapter, boundariesFromOffsets } from '../src/layout/progress.ts';

test('snapped completion keeps geometric end separate from the reading threshold', () => {
  const near = computeVerticalProgress(9990, 10100, 100, [], false, 0.95);
  assert.equal(near.chapterProgress, 1);
  assert.equal(near.atEnd, false);
  assert.equal(computeVerticalProgress(10000, 10100, 100, [], false, 0.95).atEnd, true);
  assert.equal(computeVerticalProgress(0, 80, 100, [], false, 0.95).atEnd, false);
});

test('vertical progress attributes a short trailing chapter at the reachable document bottom', () => {
  const boundaries = [
    { chapterId: 'first', startOffset: 0, height: 500 },
    { chapterId: 'short-last', startOffset: 500, height: 80 },
  ];
  const progress = computeVerticalProgress(480, 580, 100, boundaries, true, 0.95);
  assert.equal(progress.progress, 1);
  assert.equal(progress.chapterId, 'short-last');
  assert.equal(progress.chapterProgress, 1);
  assert.equal(progress.isLast, true);
  assert.equal(shouldLoadNextChapter(progress, boundaries, 0.8), true);
});

test('middle chapter progress ends at its next divider without subtracting viewport', () => {
  const boundaries = [
    { chapterId: 'one', startOffset: 0, height: 500 },
    { chapterId: 'two', startOffset: 500, height: 300 },
    { chapterId: 'three', startOffset: 800, height: 400 },
  ];
  const progress = computeVerticalProgress(650, 1200, 100, boundaries, true, 0.99);
  assert.equal(progress.chapterId, 'two');
  assert.equal(progress.chapterProgress, 0.5);
  assert.equal(progress.isLast, false);
});

test('boundary construction uses next chapter offsets and the actual document end', () => {
  assert.deepEqual(boundariesFromOffsets(['a', 'b'], [10, 90], 230), [
    { chapterId: 'a', startOffset: 10, height: 80 },
    { chapterId: 'b', startOffset: 90, height: 140 },
  ]);
});

test('single known chapter uses whole-document load threshold', () => {
  const boundaries = [{ chapterId: 'only', startOffset: 0, height: 1000 }];
  const state = computeVerticalProgress(850, 1000, 100, boundaries, true, 0.95);
  assert.equal(shouldLoadNextChapter(state, boundaries, 0.8), true);
  assert.equal(shouldLoadNextChapter(state, boundaries, 0), true);
});

test('zero load threshold keeps one chapter ahead without fetching past an existing buffer', () => {
  const boundaries = boundariesFromOffsets(['visible', 'buffered'], [0, 500], 1000);
  const sample = (top) => computeVerticalProgress(top, 1000, 100, boundaries, true, 0.95);

  // The visible chapter is marked complete, but its successor is already in the document.
  const beforeDivider = sample(499);
  assert.equal(beforeDivider.chapterProgress, 1);
  assert.equal(shouldLoadNextChapter(beforeDivider, boundaries, 0), false);

  const atDivider = sample(500);
  assert.equal(atDivider.chapterId, 'buffered');
  assert.equal(atDivider.chapterProgress, 0);
  assert.equal(shouldLoadNextChapter(atDivider, boundaries, 0), true);
});

test('a tall last chapter loads its successor at its own viewport-adjusted threshold', () => {
  const boundaries = boundariesFromOffsets(['long-prefix', 'tail'], [0, 2000], 2500);
  const sample = (top) => computeVerticalProgress(top, 2500, 100, boundaries, true, 0.95);

  const before = sample(2199);
  assert.ok(before.progress > 0.5);
  assert.equal(shouldLoadNextChapter(before, boundaries, 0.5), false);
  const halfway = sample(2200);
  assert.equal(halfway.chapterProgress, 0.5);
  assert.equal(shouldLoadNextChapter(halfway, boundaries, 0.5), true);
});
