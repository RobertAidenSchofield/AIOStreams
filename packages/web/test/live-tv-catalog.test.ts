import assert from 'node:assert/strict';
import test from 'node:test';
import {
  CATALOG_ALL,
  CATALOG_FAVOURITES,
  CATALOG_RECENT,
  createLiveTvCatalog,
  hasRemoteLiveTvView,
  mergeLiveTvView,
  resolvePlaybackSourceId,
  type NativeLiveTvAdapter,
  type ServerLiveTvAdapter,
} from '../src/lib/live-tv/catalog';
import type { BaseItemDto } from '../src/lib/jellyfin/types';

const ch = (id: string, name: string, num = ''): BaseItemDto => ({
  Id: id,
  Type: 'TvChannel',
  Name: name,
  ChannelNumber: num,
});

function makeAdapters() {
  const nativeChannels: BaseItemDto[] = [
    ch('local-iptv:ch:1', 'ESPN', '101'),
    ch('local-iptv:ch:2', 'BBC One', '102'),
  ];
  const serverChannels: BaseItemDto[] = [
    ch('srv-1', 'CNN', '201'),
    ch('srv-2', 'HBO', '202'),
  ];
  const toggled: string[] = [];
  const serverFavs: [string, boolean][] = [];

  const native: NativeLiveTvAdapter = {
    async guideInfo() {
      return {
        startMs: 1_000,
        endMs: 9_000,
        hasGuide: true,
        totalChannels: nativeChannels.length,
        sourceCount: 1,
      };
    },
    async groups() {
      return [{ id: 'local-iptv:grp:Sports', name: 'Sports', count: 1 }];
    },
    async channels({ ids, group, offset = 0, limit = 100 }) {
      if (ids) {
        const items = nativeChannels.filter((c) => ids.includes(c.Id!));
        return { Items: items, TotalRecordCount: items.length };
      }
      const pool = group === 'local-iptv:grp:Sports'
        ? nativeChannels.slice(0, 1)
        : nativeChannels;
      return {
        Items: pool.slice(offset, offset + limit),
        TotalRecordCount: pool.length,
      };
    },
    async channelByNumber(number) {
      return nativeChannels.find((c) => c.ChannelNumber === number);
    },
    async programs(ids) {
      return {
        Items: ids.map((id) => ({
          Id: `local-iptv:prog:${id}`,
          Type: 'Program',
          ChannelId: id,
          Name: `Local show on ${id}`,
        })),
      };
    },
    async item(id) {
      return nativeChannels.find((c) => c.Id === id) ?? ch(id, 'Unknown');
    },
    async playbackInfo(id) {
      return {
        MediaSources: [{ Id: `local-iptv-src-${id}`, Path: `http://local/${id}` }],
      };
    },
    async toggleFavorite(id) {
      toggled.push(id);
      return { favorite: true };
    },
  };

  const server: ServerLiveTvAdapter = {
    async getChannels({ startIndex, limit }) {
      return {
        Items: serverChannels.slice(startIndex, startIndex + limit),
        TotalRecordCount: serverChannels.length,
      };
    },
    async getItemsByIds(ids) {
      const items = serverChannels.filter((c) => ids.includes(c.Id!));
      return { Items: items, TotalRecordCount: items.length };
    },
    async findChannelByNumber(number) {
      return serverChannels.find((c) => c.ChannelNumber === number);
    },
    async getGuideInfo() {
      return {
        StartDate: new Date(2_000).toISOString(),
        EndDate: new Date(12_000).toISOString(),
      };
    },
    async getPrograms(ids) {
      return {
        Items: ids.map((id) => ({
          Id: `srv-prog-${id}`,
          Type: 'Program',
          ChannelId: id,
          Name: `Server show on ${id}`,
        })),
      };
    },
    async getItem(id) {
      return serverChannels.find((c) => c.Id === id) ?? ch(id, 'Server');
    },
    async setFavorite(id, fav) {
      serverFavs.push([id, fav]);
      return { ok: true };
    },
  };

  return { native, server, toggled, serverFavs };
}

test('mergeLiveTvView synthesizes a view only when native channels exist and hides sentinels', () => {
  assert.equal(mergeLiveTvView(null, null), null);
  const localOnly = mergeLiveTvView(null, {
    startMs: 1,
    endMs: 2,
    hasGuide: true,
    totalChannels: 4,
    sourceCount: 1,
  });
  assert.ok(localOnly);
  assert.equal(hasRemoteLiveTvView(localOnly), false);

  const serverView: BaseItemDto = { Id: 'srv-view', CollectionType: 'livetv' };
  const merged = mergeLiveTvView(serverView, {
    startMs: 1,
    endMs: 2,
    hasGuide: true,
    totalChannels: 4,
    sourceCount: 1,
  });
  assert.equal(hasRemoteLiveTvView(merged), true);
  assert.equal((merged as { aiostreams?: { guide?: boolean } }).aiostreams?.guide, true);
});

test('loadChannelPage splices native and server pages cleanly across offsets', async () => {
  const { native, server } = makeAdapters();
  const catalog = createLiveTvCatalog({ native, server });

  const page1 = await catalog.loadChannelPage({
    group: CATALOG_ALL,
    offset: 0,
    limit: 3,
    hasServerChannels: true,
  });
  assert.deepEqual(
    page1.Items?.map((c) => c.Id),
    ['local-iptv:ch:1', 'local-iptv:ch:2', 'srv-1']
  );
  assert.equal(page1.TotalRecordCount, 4);

  const page2 = await catalog.loadChannelPage({
    group: CATALOG_ALL,
    offset: 3,
    limit: 3,
    hasServerChannels: true,
  });
  assert.deepEqual(
    page2.Items?.map((c) => c.Id),
    ['srv-2']
  );
  assert.equal(page2.TotalRecordCount, 4);

  const nativeGroup = await catalog.loadChannelPage({
    group: 'local-iptv:grp:Sports',
    offset: 0,
    limit: 10,
    hasServerChannels: true,
  });
  assert.deepEqual(
    nativeGroup.Items?.map((c) => c.Id),
    ['local-iptv:ch:1']
  );
});

test('loadChannelPage preserves mixed recency order across native and server channels', async () => {
  const { native, server } = makeAdapters();
  const catalog = createLiveTvCatalog({ native, server });

  const recent = await catalog.loadChannelPage({
    group: CATALOG_RECENT,
    offset: 0,
    limit: 10,
    recentIds: ['srv-2', 'local-iptv:ch:1', 'missing-id', 'srv-1'],
    hasServerChannels: true,
  });
  assert.deepEqual(
    recent.Items?.map((c) => c.Id),
    ['srv-2', 'local-iptv:ch:1', 'srv-1']
  );
});

test('loadSchedules partitions mixed channel ids and merges both responses', async () => {
  const { native, server } = makeAdapters();
  const catalog = createLiveTvCatalog({ native, server });

  const res = await catalog.loadSchedules(
    ['local-iptv:ch:1', 'srv-1'],
    1_000,
    5_000
  );
  assert.deepEqual(
    res.Items?.map((p) => p.Id),
    ['local-iptv:prog:local-iptv:ch:1', 'srv-prog-srv-1']
  );
});

test('loadGuideRange computes the union of native and server windows', async () => {
  const { native, server } = makeAdapters();
  const catalog = createLiveTvCatalog({ native, server });

  const range = await catalog.loadGuideRange(true);
  assert.deepEqual(range, { from: 1_000, to: 12_000 });
});

test('resolvePlaybackSourceId and playback/favorite routing hide native prefixes', async () => {
  const { native, server, toggled, serverFavs } = makeAdapters();
  const catalog = createLiveTvCatalog({ native, server });

  assert.equal(
    resolvePlaybackSourceId('local-iptv:ch:1', 'ignored'),
    'local-iptv-src-local-iptv:ch:1'
  );
  assert.equal(
    resolvePlaybackSourceId('local-iptv:prog:99'),
    'local-iptv-src-local-iptv:prog:99'
  );
  assert.equal(resolvePlaybackSourceId('srv-1', 'ver-7'), 'ver-7');

  const nativePlay = await catalog.loadPlaybackInfo('local-iptv:ch:1', async () => {
    throw new Error('server fetcher must not run for native item');
  });
  assert.equal(nativePlay.MediaSources?.[0]?.Path, 'http://local/local-iptv:ch:1');

  let serverCalled = false;
  await catalog.loadPlaybackInfo('srv-1', async () => {
    serverCalled = true;
    return { MediaSources: [] };
  });
  assert.equal(serverCalled, true);

  const favLocal = await catalog.setFavorite('local-iptv:ch:2', true);
  assert.equal(favLocal.native, true);
  assert.deepEqual(toggled, ['local-iptv:ch:2']);

  const favServer = await catalog.setFavorite('srv-2', false);
  assert.equal(favServer.native, false);
  assert.deepEqual(serverFavs, [['srv-2', false]]);
});

test('findChannelByNumber prefers native and falls back to server', async () => {
  const { native, server } = makeAdapters();
  const catalog = createLiveTvCatalog({ native, server });

  assert.equal((await catalog.findChannelByNumber('102'))?.Id, 'local-iptv:ch:2');
  assert.equal((await catalog.findChannelByNumber('201'))?.Id, 'srv-1');
  assert.equal(await catalog.findChannelByNumber('999'), undefined);

  const favPage = await catalog.loadChannelPage({
    group: CATALOG_FAVOURITES,
    offset: 0,
    limit: 10,
    hasServerChannels: false,
  });
  assert.equal(favPage.TotalRecordCount, 2);
});

test('a failed guide source does not discard listings from another source', async () => {
  const { native, server } = makeAdapters();
  server.getPrograms = async () => {
    throw new Error('guide unavailable');
  };
  const catalog = createLiveTvCatalog({ native, server });
  const result = await catalog.loadSchedules(
    ['local-iptv:ch:1', 'srv-1'],
    1000,
    5000
  );
  assert.equal(result.Items?.length, 1);
  await assert.rejects(
    catalog.loadSchedules(['srv-1'], 1000, 5000),
    /guide unavailable/
  );
});
