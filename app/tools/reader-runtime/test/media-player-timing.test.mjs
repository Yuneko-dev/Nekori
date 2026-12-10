import assert from 'node:assert/strict';
import test from 'node:test';
import { updateNextUp } from '../src/media/player-timing.ts';

function nextUpPopup() {
  const count = { textContent: '' };
  return {
    count,
    hidden: true,
    querySelector: (selector) => selector === '.nekori-nextup__count' ? count : null,
  };
}

test('next-up countdown enters at two minutes, rounds up, and follows seeks and completion', () => {
  const popup = nextUpPopup();
  const update = (currentTime) => updateNextUp({ duration: 300, currentTime }, popup, false);
  update(180);
  assert.equal(popup.hidden, false);
  assert.equal(popup.count.textContent, '120s');
  update(179.9);
  assert.equal(popup.hidden, true);
  update(299.9);
  assert.equal(popup.hidden, false);
  assert.equal(popup.count.textContent, '1s');
  update(300);
  assert.equal(popup.hidden, true);
});

test('dismissed prompts, unknown durations and videos no longer than two minutes stay hidden', () => {
  for (const [duration, dismissed] of [[300, true], [NaN, false], [120, false], [90, false]]) {
    const popup = nextUpPopup();
    updateNextUp({ duration, currentTime: duration - 1 }, popup, dismissed);
    assert.equal(popup.hidden, true);
    assert.equal(popup.count.textContent, '');
  }
});

test('a missing popup or count label does not interrupt a playback update', () => {
  const video = { duration: 300, currentTime: 299 };
  updateNextUp(video, null, false);
  const popup = { hidden: true, querySelector: () => null };
  updateNextUp(video, popup, false);
  assert.equal(popup.hidden, false);
});
