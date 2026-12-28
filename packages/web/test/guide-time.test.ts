import assert from 'node:assert/strict';
import test from 'node:test';
import {
  localDay,
  dayOffsets,
  guideScroll,
} from '../src/app/live-tv/_components/guide-time';

test('guide windows follow the two local clock changes', () => {
  const previous = process.env.TZ;
  try {
    process.env.TZ = 'America/New_York';
    for (const [month, date, hours] of [
      [2, 8, 23],
      [10, 1, 25],
    ]) {
      const today = localDay(new Date(2026, month, date, 12).getTime());
      const end = localDay(today, 1);
      assert.equal((end - today) / 3600000, hours);
      assert.equal(new Date(end).getHours(), 0);
      assert.equal(localDay(end, -1), today);
      assert.deepEqual(
        dayOffsets(today, { from: localDay(today, -1), to: end }),
        [-1, 0]
      );
      assert.deepEqual(
        dayOffsets(today, { from: today, to: end + 60000 }),
        [0, 1]
      );
    }
  } finally {
    if (previous === undefined) delete process.env.TZ;
    else process.env.TZ = previous;
  }
});

test('a partial last day and a partial first day both appear', () => {
  const today = localDay(Date.now());
  assert.deepEqual(
    dayOffsets(today, { from: today - 1, to: today + 1 }),
    [-1, 0]
  );
  assert.deepEqual(dayOffsets(today, undefined), [0, 1, 2, 3, 4, 5, 6]);
});

test('jump to now keeps the marker in the visible portion on narrow and wide screens', () => {
  for (const width of [160, 240, 760, 1600]) {
    assert.equal(guideScroll(0, width, 5), 0);
    const now = 900 * 5;
    const x = now - guideScroll(900, width, 5);
    assert(x > 0 && x < width);
    assert(x <= 150);
  }
});
