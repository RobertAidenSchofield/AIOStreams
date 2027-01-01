import assert from 'node:assert/strict';
import test from 'node:test';
import type { Fixture } from '@aiostreams/core/src/builtins/m3u/sports';
import {
  CATALOG_ALL,
  createLiveTvCatalog,
  type NativeLiveTvAdapter,
  type ServerLiveTvAdapter,
} from '../src/lib/live-tv/catalog';
import { createSportsDiscovery } from '../src/lib/live-tv/sports-discovery';
import type { BaseItemDto } from '../src/lib/jellyfin/types';

const START = Date.UTC(2026, 11, 30, 20, 0, 0);

const sampleGame: Fixture = {
  id: 'g1',
  league: 'NBA',
  start: START,
  state: 'in',
  status: 'Q2 4:10',
  home: {
    name: 'Boston Celtics',
    score: '54',
    aliases: ['Boston Celtics', 'Celtics', 'BOS'],
  },
  away: {
    name: 'Miami Heat',
    score: '49',
    aliases: ['Miami Heat', 'Heat', 'MIA'],
  },
};

function makeCatalog(
  onServerPage?: (includeCurrentProgram?: boolean) => void,
  onNativePage?: (includeCurrentProgram?: boolean) => void
) {
  const nativeChannels: BaseItemDto[] = [
    { Id: 'local-iptv:ch:1', Type: 'TvChannel', Name: 'US | ESPN HD' },
    {
      Id: 'local-iptv:ch:2',
      Type: 'TvChannel',
      Name: 'NBA PPV: Celtics vs Heat 4K',
    },
  ];
  const serverChannels: BaseItemDto[] = [
    { Id: 'srv-1', Type: 'TvChannel', Name: 'TNT' },
  ];

  const native: NativeLiveTvAdapter = {
    async guideInfo() {
      return {
        startMs: 0,
        endMs: 0,
        hasGuide: true,
        totalChannels: 2,
        sourceCount: 1,
      };
    },
    async groups() {
      return [];
    },
    async channels({ offset = 0, limit = 100, includeCurrentProgram }) {
      onNativePage?.(includeCurrentProgram);
      return {
        Items: nativeChannels.slice(offset, offset + limit),
        TotalRecordCount: nativeChannels.length,
      };
    },
    async channelByNumber() {
      return undefined;
    },
    async programs(ids) {
      return {
        Items: ids.includes('local-iptv:ch:1')
          ? [
              {
                Id: 'local-iptv:prog:10',
                Type: 'Program',
                ChannelId: 'local-iptv:ch:1',
                Name: 'Miami Heat at Boston Celtics',
                StartDate: new Date(START).toISOString(),
                EndDate: new Date(START + 2 * 3_600_000).toISOString(),
              },
            ]
          : [],
      };
    },
    async item(id) {
      return nativeChannels.find((c) => c.Id === id)!;
    },
    async playbackInfo() {
      return { MediaSources: [] };
    },
    async toggleFavorite() {
      return { favorite: true };
    },
  };

  const server: ServerLiveTvAdapter = {
    async getChannels({ startIndex, limit, includeCurrentProgram }) {
      onServerPage?.(includeCurrentProgram);
      return {
        Items: serverChannels.slice(startIndex, startIndex + limit),
        TotalRecordCount: serverChannels.length,
      };
    },
    async getItemsByIds() {
      return { Items: [] };
    },
    async findChannelByNumber() {
      return undefined;
    },
    async getGuideInfo() {
      return null;
    },
    async getPrograms() {
      return { Items: [] };
    },
    async getItem(id) {
      return serverChannels.find((c) => c.Id === id)!;
    },
    async setFavorite() {
      return {};
    },
  };

  return createLiveTvCatalog({ native, server });
}

test('loadScoreboard falls back cleanly when server scoreboard fails', async () => {
  const discovery = createSportsDiscovery({
    catalog: makeCatalog(),
    scoreboard: {
      async fetchPrimary() {
        throw new Error('HTTP 404');
      },
      async fetchFallback() {
        return [sampleGame];
      },
    },
  });

  const games = await discovery.loadScoreboard('NBA', '20261230');
  assert.equal(games.length, 1);
  assert.equal(games[0].id, 'g1');
});

test('scanBroadcastPage runs single rankChannels across native EPG and EPG-less channels', async () => {
  const discovery = createSportsDiscovery({
    catalog: makeCatalog(),
    scoreboard: {
      async fetchPrimary() {
        return [sampleGame];
      },
    },
  });

  const page = await discovery.scanBroadcastPage({
    game: sampleGame,
    offset: 0,
    limit: 10,
    hasServerChannels: true,
  });

  assert.equal(page.checked, 3);
  assert.equal(page.total, 3);
  assert.equal(page.next, undefined);
  assert.deepEqual(
    page.matches.map((m) => [m.id, m.rank]),
    [
      ['local-iptv:ch:1', 1],
      ['local-iptv:ch:2', 4],
    ]
  );
});

test('background discovery shares one page and guide across nearby games and skips finals', async () => {
  const catalog = makeCatalog();
  let calls = 0;
  const schedules = catalog.loadSchedules;
  catalog.loadSchedules = (...args) => {
    calls++;
    return schedules(...args);
  };
  const discovery = createSportsDiscovery({
    catalog,
    scoreboard: { fetchPrimary: async () => [] },
  });
  const page = await discovery.scanGames({
    games: [
      sampleGame,
      { ...sampleGame, id: 'g2', start: START + 60000 },
      { ...sampleGame, id: 'g3', state: 'post' },
    ],
    offset: 0,
    limit: 2,
    hasServerChannels: true,
  });
  assert.equal(calls, 1);
  assert.equal(page.next, 2);
  assert.equal(Object.keys(page.byGame).length, 2);
  assert.deepEqual(
    Object.values(page.byGame).map((matches) => matches.length),
    [2, 2]
  );
  const empty = await discovery.scanGames({
    games: [{ ...sampleGame, state: 'post' }],
    offset: 0,
    hasServerChannels: true,
  });
  assert.equal(empty.checked, 0);
  assert.equal(calls, 1);
});

test('cancelled score requests do not trigger Android fallback', async () => {
  const controller = new AbortController();
  controller.abort();
  let fallback = false;
  const discovery = createSportsDiscovery({
    catalog: makeCatalog(),
    scoreboard: {
      fetchPrimary: async () => {
        throw new Error('cancelled');
      },
      fetchFallback: async () => {
        fallback = true;
        return [];
      },
    },
  });
  await assert.rejects(
    discovery.loadScoreboard('NFL', '20261230', controller.signal)
  );
  assert.equal(fallback, false);
});

test('mixed scans probe once, include the server page and refresh on restart', async () => {
  let requests = 0;
  const discovery = createSportsDiscovery({
    catalog: makeCatalog(() => requests++),
    scoreboard: { fetchPrimary: async () => [] },
  });
  const scan = (offset: number, serverTotal?: number) =>
    discovery.scanGames({
      games: [sampleGame],
      offset,
      serverTotal,
      limit: 1,
      hasServerChannels: true,
    });
  const first = await scan(0);
  const second = await scan(first.next!, first.serverTotal);
  assert.equal(requests, 1);
  assert.equal(second.next, 2);
  const last = await scan(second.next!, second.serverTotal);
  assert.equal(last.checked, 3);
  assert.equal(last.next, undefined);
  assert.equal(requests, 2);
  await scan(0);
  assert.equal(requests, 3);
});

test('discovery skips current programmes on both sources while browsing keeps them', async () => {
  const requests: boolean[] = [];
  const observe = (include = true) => requests.push(include);
  const catalog = makeCatalog(observe, observe);
  const discovery = createSportsDiscovery({
    catalog,
    scoreboard: { fetchPrimary: async () => [] },
  });
  const options = { offset: 0, limit: 10, hasServerChannels: true };
  await discovery.scanGames({ games: [sampleGame], ...options });
  await catalog.loadChannelPage({ group: CATALOG_ALL, ...options });
  assert.deepEqual(requests, [false, false, true, true]);
});

test('a failed server count is retried on the next native page', async () => {
  let attempts = 0;
  const discovery = createSportsDiscovery({
    catalog: makeCatalog(() => {
      if (++attempts === 1) throw new Error('temporarily unavailable');
    }),
    scoreboard: { fetchPrimary: async () => [] },
  });
  const options = { games: [sampleGame], limit: 1, hasServerChannels: true };
  const first = await discovery.scanGames({ ...options, offset: 0 });
  assert.equal(first.total, 2);
  const second = await discovery.scanGames({
    ...options,
    offset: first.next!,
    serverTotal: first.serverTotal,
  });
  assert.equal(second.total, 3);
  assert.equal(second.next, 2);
});
