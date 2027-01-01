import {
  canWatch,
  sportsLeagues,
  type Fixture,
  type League,
} from '@aiostreams/core/src/builtins/m3u/sports';
import { fixtureKey, type BroadcastMatch } from './sports-discovery';

export type Follow = { league: League; team?: string };
export type Game = Fixture & { league: League };

// Include every sport without requesting all 159 competitions on each visit.
export const starterLeagues: League[] = [
  'NBA',
  'NFL',
  'Premier League',
  'NHL',
  'MLB',
  'College Football',
  "Men's College Basketball",
  'WNBA',
  'MLS',
  'Champions League',
  'LaLiga',
  'Bundesliga',
  'Serie A',
  'Ligue 1',
  'Formula 1',
  'UFC',
  'ATP Tour',
  'WTA Tour',
  'Gallagher Premiership',
  'NRL',
  'AFL',
  'Indian Premier League',
  'National Lacrosse League',
];

export function boardLeagues(follows: Follow[], following: boolean) {
  return [
    ...new Set([
      ...follows.map((f) => f.league),
      ...(following ? [] : starterLeagues),
    ]),
  ];
}

// Leave room on the Android bridge for guide and playback requests.
export function scoreQueue(limit: number) {
  let running = 0;
  const waiting: (() => void)[] = [];
  return async function load<T>(
    signal: AbortSignal,
    request: () => Promise<T>
  ) {
    if (running >= limit)
      await new Promise<void>((resolve) => waiting.push(resolve));
    else running++;
    try {
      if (signal.aborted) throw signal.reason;
      return await request();
    } finally {
      const next = waiting.shift();
      if (next) next();
      else running--;
    }
  };
}

export function refreshDelay(games: Fixture[] | undefined, today: boolean) {
  if (games?.some(canWatch)) return 30_000;
  if (!today) return false;
  if (!games?.length) return 15 * 60_000;
  return games.some(
    (g) => g.state === 'pre' && !g.unavailable && g.start <= Date.now() + 60000
  )
    ? 30_000
    : 120_000;
}

const fold = (text: string) =>
  text.normalize('NFKD').replace(/\p{M}/gu, '').toLowerCase();

export function groupGames(
  games: Game[],
  follows: Follow[],
  matches: Map<string, Map<string, BroadcastMatch>>,
  search: string,
  liveOnly: boolean,
  channelsOnly: boolean
) {
  const term = fold(search.trim());
  const groups = new Map<'live' | 'teams' | League, Game[]>();
  const seen = new Set<string>();
  for (const game of games) {
    const id = fixtureKey(game);
    if (seen.has(id)) continue;
    const live = canWatch(game);
    const channels = matches.get(id);
    if ((liveOnly && !live) || (channelsOnly && !channels?.size)) continue;
    if (
      term &&
      ![
        game.league,
        sportsLeagues[game.league].split('/')[0],
        game.competition,
        game.venue,
        game.home.name,
        game.away.name,
        ...game.home.aliases,
        ...game.away.aliases,
        ...(game.broadcasters ?? []),
        ...Array.from(channels?.values() ?? [], (row) => row.channel.Name),
      ].some((label) => label && fold(label).includes(term))
    )
      continue;
    seen.add(id);
    const mine = follows.some(
      (f) =>
        f.league === game.league &&
        (f.team === game.home.name || f.team === game.away.name)
    );
    const key = live ? 'live' : mine ? 'teams' : game.league;
    const group = groups.get(key) ?? [];
    group.push(game);
    groups.set(key, group);
  }
  const priority = (key: string) =>
    key === 'live' ? 0 : key === 'teams' ? 1 : 2;
  return [...groups].sort(([a], [b]) => priority(a) - priority(b));
}
