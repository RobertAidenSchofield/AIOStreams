import assert from 'node:assert/strict';
import test from 'node:test';
import type { Fixture } from '@aiostreams/core/src/builtins/m3u/sports';
import {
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

function makeCatalog() {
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
    async channels({ offset = 0, limit = 100 }) {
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
    async getChannels({ startIndex, limit }) {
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
