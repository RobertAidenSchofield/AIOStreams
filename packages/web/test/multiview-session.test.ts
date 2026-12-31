import assert from 'node:assert/strict';
import test from 'node:test';
import {
  computeMultiviewRects,
  createInitialMultiviewState,
  reduceMultiviewState,
  tileRectMap,
} from '../src/lib/live-tv/multiview-session';
import type { BaseItemDto } from '../src/lib/jellyfin/types';

const ch = (id: string): BaseItemDto => ({ Id: id, Type: 'TvChannel', Name: id });

test('computeMultiviewRects keeps all tiles within [0..1] without overlap', () => {
  for (const layout of ['grid', 'focus'] as const) {
    for (const landscape of [true, false]) {
      for (const count of [1, 2, 3, 4]) {
        const rects = computeMultiviewRects(count, layout, landscape);
        assert.equal(rects.length, count);
        for (const r of rects) {
          assert(r.x >= -1e-6 && r.y >= -1e-6);
          assert(r.w > 0 && r.h > 0);
          assert(r.x + r.w <= 1 + 1e-6);
          assert(r.y + r.h <= 1 + 1e-6);
        }
        // Pairwise non-overlap check
        for (let i = 0; i < rects.length; i++) {
          for (let j = i + 1; j < rects.length; j++) {
            const a = rects[i];
            const b = rects[j];
            const overlaps =
              a.x + a.w > b.x + 1e-6 &&
              b.x + b.w > a.x + 1e-6 &&
              a.y + a.h > b.y + 1e-6 &&
              b.y + b.h > a.y + 1e-6;
            assert.equal(overlaps, false);
          }
        }
      }
    }
  }
});

test('computeMultiviewRects preserves 2.4:1 landscape and 2.2:1 portrait focus proportions', () => {
  const land = computeMultiviewRects(3, 'focus', true);
  assert(Math.abs(land[0].w / land[1].w - 2.4) < 1e-6);
  assert.equal(land[1].h, 0.5);
  assert.equal(land[2].y, 0.5);

  const port = computeMultiviewRects(3, 'focus', false);
  assert(Math.abs(port[0].h / port[1].h - 2.2) < 1e-6);
  assert.equal(port[1].w, 0.5);
  assert.equal(port[2].x, 0.5);
});

test('reduceMultiviewState maintains audio/focus invariants across promote, swap, remove, mute', () => {
  let state = createInitialMultiviewState([ch('a'), ch('b'), ch('c')], 'focus', 4);
  assert.equal(state.audibleId, 'a');

  // Promote c -> index 0 and audible
  state = reduceMultiviewState(state, { type: 'promote-main', id: 'c' });
  assert.deepEqual(
    state.channels.map((c) => c.Id),
    ['c', 'a', 'b']
  );
  assert.equal(state.audibleId, 'c');

  // Swap audible slot c -> d transfers audio to d
  state = reduceMultiviewState(state, {
    type: 'swap',
    targetId: 'c',
    replacement: ch('d'),
  });
  assert.equal(state.audibleId, 'd');
  assert.equal(state.channels[0]?.Id, 'd');

  // Mute and unmute
  state = reduceMultiviewState(state, { type: 'toggle-mute' });
  assert.equal(state.audibleId, null);
  state = reduceMultiviewState(state, { type: 'toggle-mute' });
  assert.equal(state.audibleId, 'd');

  // Removing audible tile falls back to next slot 0
  state = reduceMultiviewState(state, { type: 'remove', id: 'd' });
  assert.equal(state.audibleId, 'a');
  assert.deepEqual(
    state.channels.map((c) => c.Id),
    ['a', 'b']
  );

  // tileRectMap keys every channel id
  const map = tileRectMap(state.channels, state.layout, true);
  assert.ok(map.a && map.b);
});
