import { expect, test, vi } from 'vitest';
import type { Request } from 'express';
import type { PlaybackMemo } from '@aiostreams/core';
import type { JellyfinRequestContext } from '../src/routes/jellyfin/context';
vi.hoisted(() => {
  vi.stubEnv('BASE_URL', 'http://localhost:3000');
  vi.stubEnv('SECRET_KEY', '0'.repeat(64));
});
// Load the workspace package through Node, as the production server does.
vi.mock('@aiostreams/core', async () => {
  const { createRequire } = await import('node:module');
  return createRequire(import.meta.url)('@aiostreams/core');
});
import { mediaSourcesFrom } from '../src/routes/jellyfin/items';

test('the first full live source matches named playback and keeps alternatives compact', () => {
  const req = {
    baseUrl: '/jellyfin',
    query: {},
    get: () => undefined,
  } as unknown as Request;
  const ctx = {
    baseUrl: 'http://localhost/jellyfin',
    client: { name: 'Test' },
    userData: {},
  } as JellyfinRequestContext;
  const memo = {
    itemId: 'channel',
    psid: 'session',
    sources: ['one', 'two'].map((msid) => ({
      msid,
      label: 'Channel',
      live: true,
      subtitles: [],
      extension: {},
      requestHeaders: { Referer: 'https://example.org/' },
      url: 'https://example.org/live.ts',
    })),
  } as unknown as PlaybackMemo;
  const options = {
    firstId: memo.itemId,
    offered: memo.sources,
    fields: new Set(['id', 'path', 'aiostreams']),
  };
  const compact = mediaSourcesFrom(req, ctx, memo, options);
  const full = mediaSourcesFrom(req, ctx, memo, {
    ...options,
    fullFirstSource: true,
  });
  const named = mediaSourcesFrom(req, ctx, memo, {
    firstId: 'one',
    offered: [memo.sources[0]],
  });
  expect({ ...full[0], Id: full[0].aiostreams?.id }).toEqual(named[0]);
  expect(full[0].IsInfiniteStream).toBe(true);
  expect(full[0].RequiredHttpHeaders).toEqual({
    Referer: 'https://example.org/',
  });
  expect(compact[0].MediaStreams).toBeUndefined();
  expect(full[1]).toEqual(compact[1]);
});
