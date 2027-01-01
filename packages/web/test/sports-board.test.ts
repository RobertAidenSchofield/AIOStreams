import assert from 'node:assert/strict';
import test from 'node:test';
import { sportsLeagues } from '@aiostreams/core/src/builtins/m3u/sports';
import {
  boardLeagues,
  groupGames,
  refreshDelay,
  scoreQueue,
  type Game,
} from '../src/lib/live-tv/sports-board';
import { fixtureKey } from '../src/lib/live-tv/sports-discovery';

const game: Game = {
  id: '1',
  league: 'NBA',
  state: 'pre',
  start: 0,
  status: '',
  home: { name: 'Washington Wizards', aliases: ['WSH'], score: '0' },
  away: { name: 'San Antonio Spurs', aliases: ['SA'], score: '0' },
  broadcasters: ['NBA TV'],
};
const live: Game = { ...game, league: 'NHL', state: 'in' };
const follows = [
  { league: 'NBA', team: game.home.name },
  { league: 'NWSL' },
] as const;

test('All Sports covers every sport and prioritizes followed competitions once', () => {
  const leagues = boardLeagues([...follows], false);
  assert.deepEqual(leagues.slice(0, 2), ['NBA', 'NWSL']);
  assert.equal(leagues.length, new Set(leagues).size);
  assert.deepEqual(
    new Set(leagues.map((name) => sportsLeagues[name].split('/')[0])),
    new Set(Object.values(sportsLeagues).map((path) => path.split('/')[0]))
  );
  assert.deepEqual(boardLeagues([...follows], true), ['NBA', 'NWSL']);
  assert.deepEqual(boardLeagues([], true), []);
});

test('live games lead, then my teams and leagues without duplicate cards', () => {
  const games: Game[] = [{ ...game, league: 'NFL' }, game, live, game];
  const groups = groupGames(games, [...follows], new Map(), '', false, false);
  assert.deepEqual(
    groups.map(([name, games]) => [name, games.length]),
    [
      ['live', 1],
      ['teams', 1],
      ['NFL', 1],
    ]
  );
  assert.deepEqual(groupGames(games, [], new Map(), '', true, false), [
    ['live', [live]],
  ]);
});

test('search finds aliases, networks, and resolved channels independently', () => {
  const matches = new Map([
    [
      fixtureKey(game),
      new Map([
        [
          'ch',
          {
            id: 'ch',
            channel: { Name: 'Sports Montréal' },
            rank: 1,
            distance: 0,
          },
        ],
      ]),
    ],
  ]);
  for (const search of ['wsh', 'nba tv', ' montreal ', 'basketball', 'spurs']) {
    assert.deepEqual(groupGames([game], [], matches, search, false, false), [
      ['NBA', [game]],
    ]);
  }
  assert.deepEqual(groupGames([game, live], [], matches, '', false, true), [
    ['NBA', [game]],
  ]);
  assert.deepEqual(
    groupGames([game], [], matches, 'unrelated', false, false),
    []
  );
});

test('refresh live scores across midnight, slow idle leagues and skip inactive future days', () => {
  assert.equal(refreshDelay([live], false), 30000);
  assert.equal(refreshDelay([game], true), 30000);
  assert.equal(refreshDelay([game], false), false);
  assert.ok(Number(refreshDelay([], true)) > 30000);
});

test('queue limits outstanding feeds and skips cancelled days without blocking later work', async () => {
  const queue = scoreQueue(2);
  const controller = new AbortController();
  const stale = new AbortController();
  let running = 0,
    peak = 0;
  const load = async () => {
    peak = Math.max(peak, ++running);
    await new Promise((resolve) => setTimeout(resolve, 5));
    running--;
    return 1;
  };
  const requests = [
    queue(controller.signal, load),
    queue(controller.signal, load),
    queue(stale.signal, async () => assert.fail()),
    queue(controller.signal, load),
  ];
  stale.abort();
  const results = await Promise.allSettled(requests);
  assert.equal(peak, 2);
  assert.deepEqual(
    results.map((r) => r.status),
    ['fulfilled', 'fulfilled', 'rejected', 'fulfilled']
  );
});
