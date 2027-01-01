import assert from 'node:assert/strict';
import test from 'node:test';
import { QueryClient } from '@tanstack/react-query';
import {
  recentNativeChannel,
  readyLiveSource,
} from '../src/lib/live-tv/playback';
import type { SourceInfo } from '../src/lib/jellyfin/types';

test('only fresh native channels from the active server and user can replace an item lookup', () => {
  const client = new QueryClient();
  const key = ['jf', 'server', 'user'] as const;
  const channels = [...key, 'live-channels', 'all'];
  const id = 'local-iptv:ch:42';
  const channel = { Id: id, Type: 'TvChannel', Name: 'Sports' };
  client.setQueryData(channels, {
    pages: [{ Items: [channel, { Id: 'remote', Type: 'TvChannel' }] }],
  });
  const find = (itemId: string) => recentNativeChannel(client, key, itemId);
  assert.equal(find(id)?.channel.Name, 'Sports');
  assert.equal(
    find(id)?.updatedAt,
    client.getQueryState(channels)?.dataUpdatedAt
  );
  assert.equal(find('remote'), undefined);
  assert.equal(
    recentNativeChannel(client, ['jf', 'server', 'other'], id),
    undefined
  );
  assert.equal(
    recentNativeChannel(client, ['jf', 'other', 'user'], id),
    undefined
  );
  const query = client.getQueryCache().find({ queryKey: channels })!;
  query.invalidate();
  assert.equal(find(id), undefined);
  client.setQueryData(
    channels,
    { pages: [{ Items: [channel] }] },
    { updatedAt: Date.now() - 31000 }
  );
  assert.equal(find(id), undefined);
  client.clear();
});

test('only a complete direct live source can skip the named playback request', () => {
  const live = {
    Id: 'source',
    Path: 'https://example.org/live',
    IsInfiniteStream: true,
    SupportsDirectPlay: true,
    SupportsTranscoding: false,
    MediaStreams: [],
    RequiredHttpHeaders: { Referer: 'https://example.org' },
    aiostreams: { id: 'source' },
  } as unknown as SourceInfo;
  assert.equal(readyLiveSource(live), true);
  for (const change of [
    { IsInfiniteStream: false },
    { MediaStreams: undefined },
    { SupportsTranscoding: true },
    { SupportsDirectPlay: false },
    { RequiresOpening: true },
    { Path: '' },
    { aiostreams: undefined },
    { Id: 'other' },
  ]) {
    assert.equal(readyLiveSource({ ...live, ...change }), false);
  }
});
