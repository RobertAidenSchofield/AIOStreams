// Catalog and team aliases adapted from Onda Player's SportsCatalog and SportsTeamAliases.
import leagues from './sports-data/leagues.json' with { type: 'json' };
import aliases from './sports-data/aliases.json' with { type: 'json' };
export const sportsLeagues = leagues;
export type League = keyof typeof leagues;
export type Team = {
  color?: string;
  logo?: string;
  name: string;
  aliases: string[];
  score: string;
};
export type Fixture = {
  id: string;
  eventId?: string;
  league?: League;
  start: number;
  state: 'pre' | 'in' | 'post';
  status: string;
  home: Team;
  away: Team;
  broadcasters?: string[];
  competition?: string;
  venue?: string;
  session?: string;
  unavailable?: boolean;
};

type Side = {
  id?: string;
  homeAway?: string;
  team?: {
    displayName?: string;
    shortDisplayName?: string;
    name?: string;
    abbreviation?: string;
    color?: string;
    logo?: string;
    logos?: { href?: string }[];
  };
  athlete?: { displayName?: string; shortName?: string };
  score?: string | number | { displayValue?: string; value?: number };
  linescores?: { value: number }[];
};
type Competition = {
  id?: string;
  date?: string;
  status?: { type?: { name?: string; state?: string; shortDetail?: string } };
  competitors?: Side[];
  broadcasts?: { names?: string[] }[];
  type?: { abbreviation?: string };
  round?: { displayName?: string };
  venue?: { fullName?: string };
};
type EventData = Competition & {
  name?: string;
  competitions?: Competition[];
  groupings?: { grouping?: { slug?: string }; competitions?: Competition[] }[];
};

function team(side?: Side): Team | undefined {
  const info = side?.team;
  const name = info?.displayName ?? side?.athlete?.displayName;
  if (
    !side ||
    typeof name !== 'string' ||
    !name.trim() ||
    name === 'TBD' ||
    side.id?.startsWith('-')
  )
    return;
  const logo = [info?.logo, info?.logos?.[0]?.href].find(
    (url) => typeof url === 'string' && /^https:\/\//i.test(url)
  );
  const score =
    typeof side.score === 'object'
      ? (side.score?.displayValue ?? side.score?.value)
      : side.score;
  return {
    name,
    logo,
    color:
      info?.color && /^[0-9a-f]{6}$/i.test(info.color) ? info.color : undefined,
    aliases: [
      name,
      info?.shortDisplayName,
      info?.name,
      info?.abbreviation,
      side.athlete?.shortName,
    ].filter((s): s is string => typeof s === 'string' && !!s.trim()),
    score:
      typeof score === 'number' || typeof score === 'string'
        ? String(score)
        : (side.linescores?.map((s) => s.value).join(' ') ?? ''),
  };
}

// Tennis and racing return the entire tournament/weekend for a one-day query.
const feedDay = new Intl.DateTimeFormat('en-US', {
  timeZone: 'America/New_York',
  year: 'numeric',
  month: '2-digit',
  day: '2-digit',
});
function onFeedDay(start: number, date: string) {
  const parts = feedDay.formatToParts(start);
  return (
    ['year', 'month', 'day']
      .map((key) => parts.find((p) => p.type === key)?.value)
      .join('') === date
  );
}

export function parseScoreboard(
  input: unknown,
  league?: League,
  date?: string
): Fixture[] {
  const events = (input as { events?: EventData[] } | null)?.events;
  if (!Array.isArray(events)) throw new Error('Unavailable scoreboard');
  const result: Fixture[] = [];
  const path = league ? leagues[league] : '';
  const tennis = path.startsWith('tennis/');
  const racing = path.startsWith('racing/');
  const combat = path.startsWith('mma/');
  for (const event of events) {
    if (typeof event?.id !== 'string') continue;
    const draw = path === 'tennis/atp' ? 'mens-singles' : 'womens-singles';
    const competitions = tennis
      ? event.groupings?.find((g) => g.grouping?.slug === draw)?.competitions
      : event.competitions;
    if (!Array.isArray(competitions)) continue;
    for (const c of competitions) {
      if (!c) continue;
      const start = Date.parse(c.date ?? event.date ?? '');
      const id = tennis || racing || combat ? c.id : event.id;
      if (
        !id ||
        !Number.isFinite(start) ||
        ((tennis || racing) && date && !onFeedDay(start, date))
      )
        continue;
      if (tennis && /qualifying/i.test(c.round?.displayName ?? '')) continue;
      const sides = c.competitors ?? [];
      if (!Array.isArray(sides)) continue;
      const session = racing ? c.type?.abbreviation : undefined;
      if (racing && (!session || !event.name)) continue;
      const home = racing
        ? { name: event.name!, score: '', aliases: [league!] }
        : team(
            sides.find((s) => s?.homeAway === 'home') ??
              (combat ? sides[0] : undefined)
          );
      const away = racing
        ? { name: session!, score: '', aliases: [session!] }
        : team(
            sides.find((s) => s?.homeAway === 'away') ??
              (combat ? sides[1] : undefined)
          );
      if (!home || !away) continue;
      const type = c.status?.type ?? event.status?.type;
      result.push({
        id,
        eventId: event.id,
        league,
        start,
        home,
        away,
        session,
        competition: tennis || combat ? event.name : undefined,
        venue: c.venue?.fullName,
        broadcasters: [
          ...new Set(
            (c.broadcasts ?? [])
              .flatMap((b) => b.names ?? [])
              .filter((name) => typeof name === 'string')
          ),
        ],
        unavailable: /CANCEL|POSTPON|SUSPEND|ABANDON/.test(type?.name ?? ''),
        state:
          type?.state === 'in' || type?.state === 'post' ? type.state : 'pre',
        status: typeof type?.shortDetail === 'string' ? type.shortDetail : '',
      });
    }
  }
  const order = { in: 0, pre: 1, post: 2 };
  return result.sort(
    (a, b) => order[a.state] - order[b.state] || a.start - b.start
  );
}
export const canDiscover = (game: Fixture) =>
  game.state !== 'post' && !game.unavailable;
export const canWatch = (game: Fixture) =>
  canDiscover(game) && game.state === 'in';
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
const nicknames = new Map(
  Object.entries(aliases).map(([name, list]) => [words(name), list])
);
function terms(team: Team) {
  const out = new Set<string>();
  for (const alias of [
    ...team.aliases,
    ...(nicknames.get(words(team.name)) ?? []),
  ]) {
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
type Channel = { Id?: string | null; Name?: string | null };

export function rankChannels<T extends Listing>(
  game: Fixture,
  programmes: T[],
  channels: Channel[]
) {
  if (!canDiscover(game)) return [];
  return createChannelRanker(programmes, channels)(game);
}

/** Reuse parsed times and normalized guide text only within one channel page and kickoff group. */
export function createChannelRanker<T extends Listing>(
  programmes: T[],
  channels: Channel[]
) {
  const ids = new Set(channels.map((c) => c.Id));
  const listings = programmes.flatMap((p) => {
    if (!p.ChannelId || !ids.has(p.ChannelId)) return [];
    const start = Date.parse(p.StartDate ?? '');
    const end = Date.parse(p.EndDate ?? '');
    return start < end ? [{ p, id: p.ChannelId, start, end }] : [];
  });
  const lines = new Map<string, string>();
  const lineFor = (text: string) => {
    let line = lines.get(text);
    if (line === undefined) {
      line = ' ' + words(text) + ' ';
      lines.set(text, line);
    }
    return line;
  };
  return (game: Fixture) => rankListings(game, listings, channels, lineFor);
}

function rankListings<T extends Listing>(
  game: Fixture,
  listings: { p: T; id: string; start: number; end: number }[],
  channels: Channel[],
  lineFor: (text: string) => string
) {
  if (!canDiscover(game)) return [];
  const h = terms(game.home),
    a = terms(game.away);
  const common = [...h].filter((word) => a.has(word));
  for (const word of common) {
    h.delete(word);
    a.delete(word);
  }
  const tournament = game.competition && words(game.competition);
  const series = game.league && words(game.league);
  const both = (text: string) => {
    const line = lineFor(text);
    if (game.session && series) {
      const session = words(game.session);
      const seriesMatch =
        line.includes(' ' + series + ' ') ||
        (series === 'formula 1' && / (f1|formula one) /.test(line)) ||
        (series === 'indycar series' && line.includes(' indycar '));
      if (!seriesMatch) return false;
      if (session === 'race')
        return (
          !/ (practice|qualifying|qual|sprint|fp[123]|highlights|replay) /.test(
            line
          ) &&
          (/ (race|gp|grand prix) /.test(line) ||
            line.includes(' ' + words(game.home.name) + ' '))
        );
      if (session === 'qual')
        return / (qual|qualifying) /.test(line) && !line.includes(' sprint ');
      return (
        line.includes(' ' + session + ' ') ||
        (/^fp[123]$/.test(session) &&
          line.includes(' practice ' + session[2] + ' '))
      );
    }
    return (
      [...h].some((x) => line.includes(' ' + x + ' ')) &&
      [...a].some((x) => line.includes(' ' + x + ' '))
    );
  };
  const found = new Map<
    string,
    { id: string; rank: number; distance: number; programme?: T }
  >();
  for (const { p, id, start, end } of listings) {
    const distance = Math.abs(start - game.start);
    if (
      end <= game.start ||
      start > game.start + 90 * 60000 ||
      start < game.start - 3 * 3600000
    )
      continue;
    const title = p.Name ?? '',
      subtitle = p.EpisodeTitle ?? '';
    // A race title can say "Grand Prix" while its subtitle identifies practice.
    const rank = (
      game.session
        ? both(title + ' ' + subtitle)
        : both(title) || both(subtitle)
    )
      ? 1
      : both(title + ' ' + subtitle)
        ? 2
        : !game.session && both(p.Overview ?? '')
          ? 3
          : tournament &&
              game.league &&
              leagues[game.league].startsWith('tennis/') &&
              lineFor(title + ' ' + subtitle).includes(' ' + tournament + ' ')
            ? 5
            : 0;
    const previous = found.get(id);
    if (
      rank &&
      (!previous ||
        rank < previous.rank ||
        (rank === previous.rank && distance < previous.distance))
    )
      found.set(id, { id, rank, distance, programme: p });
  }
  for (const c of channels)
    if (c.Id && (found.get(c.Id)?.rank ?? 6) > 4 && both(c.Name ?? ''))
      found.set(c.Id, { id: c.Id, rank: 4, distance: Infinity });
  return [...found.values()].sort(
    (x, y) => x.rank - y.rank || x.distance - y.distance
  );
}
