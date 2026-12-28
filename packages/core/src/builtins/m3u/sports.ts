// Shared by the score endpoint and the Live TV web app. Only these provider
// paths are allowed. No playlist data is sent to the scoreboard provider.
export const sportsLeagues = {
  NFL: 'football/nfl',
  NBA: 'basketball/nba',
  MLB: 'baseball/mlb',
  NHL: 'hockey/nhl',
  WNBA: 'basketball/wnba',
  MLS: 'soccer/usa.1',
  'Premier League': 'soccer/eng.1',
  LaLiga: 'soccer/esp.1',
  'Champions League': 'soccer/uefa.champions',
  'College Football': 'football/college-football',
} as const;
export type League = keyof typeof sportsLeagues;
export type Team = { name: string; aliases: string[]; score: string };
export type Fixture = {
  id: string;
  start: number;
  state: 'pre' | 'in' | 'post';
  status: string;
  home: Team;
  away: Team;
};
type Competitor = {
  homeAway?: string;
  team?: {
    displayName?: string;
    shortDisplayName?: string;
    name?: string;
    abbreviation?: string;
  };
  score?: string | number;
};
type EventData = {
  id?: string;
  date?: string;
  status?: { type?: { state?: string; shortDetail?: string } };
  competitions?: { competitors?: Competitor[] }[];
};

function team(entry: Competitor | undefined): Team | undefined {
  const info = entry?.team;
  if (typeof info?.displayName !== 'string' || !info.displayName.trim()) return;
  return {
    name: info.displayName,
    aliases: [
      info.displayName,
      info.shortDisplayName,
      info.name,
      info.abbreviation,
    ].filter((s): s is string => typeof s === 'string' && !!s.trim()),
    score:
      typeof entry?.score === 'number' || typeof entry?.score === 'string'
        ? String(entry.score)
        : '',
  };
}
export function parseScoreboard(input: unknown): Fixture[] {
  const events = (input as { events?: EventData[] } | null)?.events;
  if (!Array.isArray(events)) throw new Error('Unavailable scoreboard');
  const result: Fixture[] = [];
  for (const event of events) {
    const start = Date.parse(event?.date ?? '');
    const competitors = event?.competitions?.[0]?.competitors;
    if (
      !Array.isArray(competitors) ||
      !Number.isFinite(start) ||
      typeof event?.id !== 'string'
    )
      continue;
    const home = team(competitors.find((c) => c?.homeAway === 'home'));
    const away = team(competitors.find((c) => c?.homeAway === 'away'));
    if (!home || !away) continue;
    const type = event.status?.type;
    const state =
      type?.state === 'in' || type?.state === 'post' ? type.state : 'pre';
    result.push({
      start,
      home,
      away,
      id: event.id,
      state,
      status: typeof type?.shortDetail === 'string' ? type.shortDetail : '',
    });
  }
  const order = { in: 0, pre: 1, post: 2 };
  return result.sort(
    (a, b) => order[a.state] - order[b.state] || a.start - b.start
  );
}

const words = (s: string) =>
  s
    .normalize('NFKD')
    .replace(/\p{M}/gu, '')
    .toLowerCase()
    .replace(/[^\p{L}\p{N}]+/gu, ' ')
    .trim();
const generic = new Set([
  'the',
  'and',
  'united',
  'city',
  'real',
  'club',
  'sporting',
  'athletic',
  'football',
  'new',
  'york',
  'los',
  'san',
  'angeles',
  'state',
  'college',
  'team',
  'inter',
  'fc',
  'cf',
  'afc',
  'sc',
  'soccer',
]);
function terms(team: Team) {
  const out = new Set<string>();
  for (const alias of team.aliases) {
    const phrase = words(alias);
    if (phrase.length >= 3 && !generic.has(phrase)) out.add(phrase);
    for (const token of phrase.split(' '))
      if (token.length >= 4 && !generic.has(token)) out.add(token);
  }
  return out;
}
type Listing = {
  Name?: string | null;
  EpisodeTitle?: string | null;
  Overview?: string | null;
  StartDate?: string | null;
  EndDate?: string | null;
  ChannelId?: string | null;
};
export function rankChannels<T extends Listing>(
  game: Fixture,
  programmes: T[],
  channels: { Id?: string | null; Name?: string | null }[]
) {
  const h = terms(game.home),
    a = terms(game.away);
  const common = [...h].filter((word) => a.has(word));
  for (const word of common) {
    h.delete(word);
    a.delete(word);
  }
  const both = (text: string) => {
    const line = ' ' + words(text) + ' ';
    return (
      [...h].some((x) => line.includes(' ' + x + ' ')) &&
      [...a].some((x) => line.includes(' ' + x + ' '))
    );
  };
  const found = new Map<
    string,
    { id: string; rank: number; distance: number; programme?: T }
  >();
  const ids = new Set(channels.map((c) => c.Id));
  for (const p of programmes) {
    if (!p.ChannelId || !ids.has(p.ChannelId)) continue;
    const start = Date.parse(p.StartDate ?? ''),
      end = Date.parse(p.EndDate ?? '');
    const distance = Math.abs(start - game.start);
    if (
      !(start < end) ||
      end <= game.start ||
      start > game.start + 90 * 60000 ||
      start < game.start - 3 * 3600000
    )
      continue;
    const title = p.Name ?? '',
      subtitle = p.EpisodeTitle ?? '';
    const rank =
      both(title) || both(subtitle)
        ? 1
        : both(title + ' ' + subtitle)
          ? 2
          : both(p.Overview ?? '')
            ? 3
            : 0;
    const previous = found.get(p.ChannelId);
    if (
      rank &&
      (!previous ||
        rank < previous.rank ||
        (rank === previous.rank && distance < previous.distance))
    )
      found.set(p.ChannelId, { id: p.ChannelId, rank, distance, programme: p });
  }
  for (const c of channels)
    if (c.Id && !found.has(c.Id) && both(c.Name ?? ''))
      found.set(c.Id, { id: c.Id, rank: 4, distance: Infinity });
  return [...found.values()].sort(
    (x, y) => x.rank - y.rank || x.distance - y.distance
  );
}
