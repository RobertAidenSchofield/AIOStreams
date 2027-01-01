import React from 'react';
import { ph, t } from '@lingui/core/macro';
import { useQuery, useInfiniteQuery, useQueries } from '@tanstack/react-query';
import {
  sportsLeagues,
  canWatch,
  canDiscover,
  type Fixture,
  type League,
} from '@aiostreams/core/src/builtins/m3u/sports';
import type { BaseItemDto } from '@/lib/jellyfin/types';
import { useSession } from '@/lib/jellyfin/session';
import { useKey, useLiveTvView } from '@/lib/jellyfin/queries';
import { usePageShown } from '@/lib/page-shown';
import { clockTime } from '@/lib/format';
import { BarButton } from '@/components/filter-bar';
import { nativeScores, nativeSports } from '@/lib/iptv/native';
import { hasRemoteLiveTvView } from '@/lib/live-tv/catalog';
import { useLiveTvCatalog } from '@/lib/live-tv/adapters';
import {
  createSportsDiscovery,
  fixtureKey,
  type BroadcastMatch,
} from '@/lib/live-tv/sports-discovery';
import { localDay } from './guide-time';
import {
  parseStandings,
  parseSummary,
} from '@aiostreams/core/src/builtins/m3u/sports-details';

const groups = new Map<string, League[]>();
for (const name of Object.keys(sportsLeagues).sort() as League[]) {
  const sport = sportsLeagues[name].split('/')[0];
  groups.set(sport, [...(groups.get(sport) ?? []), name]);
}

export type Picks = {
  selected: BaseItemDto[];
  maxTiles: number;
  toggle: (channel: BaseItemDto) => void;
  play: (channel: BaseItemDto) => void;
};

function Actions({
  channel,
  selected,
  maxTiles,
  toggle,
  play,
}: Picks & { channel: BaseItemDto }) {
  const picked = selected.some((c) => c.Id === channel.Id);
  return (
    <div className="flex flex-wrap gap-2">
      <BarButton onClick={() => play(channel)}>{t`Watch live`}</BarButton>
      <BarButton
        aria-pressed={picked}
        disabled={!picked && selected.length >= maxTiles}
        onClick={() => toggle(channel)}
      >
        {picked ? t`Remove` : t`+ Multiview`}
      </BarButton>
    </div>
  );
}

function useSportsDiscovery() {
  const { client } = useSession();
  const { catalog, nativeEnabled } = useLiveTvCatalog();
  return React.useMemo(
    () =>
      createSportsDiscovery({
        catalog,
        scoreboard: {
          fetchPrimary: (league, date, signal) =>
            client.get<Fixture[]>('/LiveTv/Scores', { league, date }, signal),
          fetchFallback: nativeEnabled
            ? (league, date) => nativeScores(league, date)
            : undefined,
        },
      }),
    [catalog, client, nativeEnabled]
  );
}

function useSportsDetails<T>(
  league: League,
  event: string | undefined,
  parse: (input: unknown) => T
) {
  const { client } = useSession();
  const { nativeEnabled } = useLiveTvCatalog();
  const shown = usePageShown();
  return useQuery({
    queryKey: [...useKey(), 'sports-details', league, event],
    enabled: shown,
    queryFn: async ({ signal }) => {
      try {
        return await client.get<T>(
          '/LiveTv/SportsDetails',
          { league, event },
          signal
        );
      } catch (error) {
        if (!nativeEnabled || signal.aborted) throw error;
        return parse(
          await nativeSports(league, event ? 'summary' : 'standings', event)
        );
      }
    },
    refetchInterval: shown && event ? 60000 : false,
    retry: false,
    staleTime: event ? 30000 : 300000,
  });
}

function Summary({
  league,
  event,
  venue,
}: {
  league: League;
  event: string;
  venue?: string;
}) {
  const query = useSportsDetails(league, event, parseSummary);
  const info = query.data;
  if (!info)
    return (
      <p>
        {query.isLoading ? t`Loading details…` : t`No game details available`}
      </p>
    );
  if (!info.venue && !info.teams.length && !info.events.length)
    return <p>{t`No game details available`}</p>;
  return (
    <div className="space-y-2 text-sm">
      {info.venue && info.venue !== venue && <p>{info.venue}</p>}
      <div className="grid grid-cols-2 gap-4">
        {info.teams.map((team, i) => (
          <div key={i}>
            <strong>{team.name}</strong>
            {team.stats.map((stat, j) => (
              <div key={j} className="flex justify-between gap-2">
                <span>{stat.label}</span>
                <span>{stat.value}</span>
              </div>
            ))}
          </div>
        ))}
      </div>
      {info.events.map((text, i) => (
        <p key={i}>{text}</p>
      ))}
    </div>
  );
}

type Follow = { league: League; team?: string };
function readFollows(key: string): Follow[] {
  try {
    const list = JSON.parse(localStorage.getItem(key) ?? '[]');
    return Array.isArray(list)
      ? list.filter(
          (f) =>
            f &&
            Object.hasOwn(sportsLeagues, f.league) &&
            (f.team === undefined || typeof f.team === 'string')
        )
      : [];
  } catch {
    return [];
  }
}
function Standings({
  league,
  follow,
}: {
  league: League;
  follow: (team: string) => React.ReactNode;
}) {
  const query = useSportsDetails(league, undefined, parseStandings);
  if (query.isLoading) return <p>{t`Loading standings…`}</p>;
  if (!query.data?.length)
    return <p>{t`Standings unavailable for this competition`}</p>;
  return (
    <div>
      {query.data.map(({ group, name, rank, record }, i) => (
        <React.Fragment key={i}>
          {group && query.data[i - 1]?.group !== group && (
            <h3 className="py-3 font-semibold">{group}</h3>
          )}
          <div className="flex flex-wrap items-center gap-3 border-b border-white/10 py-2">
            <span>{rank}</span>
            <strong>{name}</strong>
            <span className="ms-auto tabular-nums">{record}</span>
            {follow(name)}
          </div>
        </React.Fragment>
      ))}
    </div>
  );
}

function Broadcasts({
  game,
  rows,
  picks,
}: {
  game: Fixture;
  rows: BroadcastMatch[];
  picks: Picks;
}) {
  return (
    <div>
      {!canWatch(game) && <p>{t`Playback opens when the game goes live.`}</p>}
      {rows.map(({ channel, programme, rank, id }) => (
        <div
          key={id}
          className="flex flex-wrap items-center justify-between gap-2 border-t border-white/10 py-3"
        >
          <div>
            <strong>{channel.Name}</strong>
            <p className="text-sm text-[--muted]">
              {programme?.StartDate &&
                clockTime(Date.parse(programme.StartDate))}{' '}
              {programme?.Name}
            </p>
            {rank >= 3 && (
              <p className="text-xs">
                {rank === 3
                  ? t`Possible match from description`
                  : rank === 4
                    ? t`Channel name only`
                    : t`Tournament coverage only`}
              </p>
            )}
          </div>
          {canWatch(game) && <Actions channel={channel} {...picks} />}
        </div>
      ))}
    </div>
  );
}

export function Scores(picks: Picks) {
  const { profileKey } = useLiveTvCatalog();
  return (
    <Scoreboard
      key={profileKey}
      storageKey={'onda-sports:' + profileKey}
      picks={picks}
    />
  );
}

function Scoreboard({
  storageKey,
  picks,
}: {
  storageKey: string;
  picks: Picks;
}) {
  const discovery = useSportsDiscovery();
  const { nativeEnabled } = useLiveTvCatalog();
  const shown = usePageShown();
  const key = useKey();
  const [follows, setFollows] = React.useState(() => readFollows(storageKey));
  const [league, setLeague] = React.useState<League>(
    () => follows[0]?.league ?? 'NFL'
  );
  const [offset, setOffset] = React.useState(0);
  const [selected, setSelected] = React.useState('');
  const [tab, setTab] = React.useState<'games' | 'following' | 'standings'>(
    'games'
  );
  const [scan, setScan] = React.useState(true);
  const day = new Date(localDay(Date.now(), offset));
  const date = [
    day.getFullYear(),
    String(day.getMonth() + 1).padStart(2, '0'),
    String(day.getDate()).padStart(2, '0'),
  ].join('');
  const following = tab === 'following';
  const leagues = following
    ? [...new Set(follows.map((f) => f.league))]
    : [league];
  const queries = useQueries({
    queries: leagues.map((name) => ({
      queryKey: [...key, 'scores', name, date, nativeEnabled],
      queryFn: async ({ signal }: { signal: AbortSignal }) =>
        (await discovery.loadScoreboard(name, date, signal)).map((g) => ({
          ...g,
          league: name,
        })),
      enabled: shown && tab !== 'standings',
      refetchInterval: (query: { state: { data?: Fixture[] } }) =>
        shown &&
        tab !== 'standings' &&
        (offset === 0 || query.state.data?.some((game) => game.state === 'in'))
          ? 30000
          : false,
      retry: 1,
      staleTime: 25000,
    })),
  });
  const games = queries
    .flatMap((q) => q.data ?? [])
    .filter(
      (g) =>
        !following ||
        follows.some(
          (f) =>
            f.league === g.league &&
            (!f.team || f.team === g.home.name || f.team === g.away.name)
        )
    );
  const order = { in: 0, pre: 1, post: 2 };
  games.sort((a, b) => order[a.state] - order[b.state] || a.start - b.start);
  const active = games.filter(canDiscover);
  const view = useLiveTvView();
  const hasServerChannels = hasRemoteLiveTvView(view.data);
  const results = useInfiniteQuery({
    queryKey: [
      ...key,
      'live-sports',
      hasServerChannels,
      nativeEnabled,
      active
        .map((g) => [fixtureKey(g), g.start, g.home.name, g.away.name])
        .sort(),
    ],
    initialPageParam: {
      offset: 0,
      serverTotal: undefined as number | undefined,
    },
    enabled:
      shown &&
      tab !== 'standings' &&
      active.length > 0 &&
      scan &&
      !queries.some((q) => q.isLoading),
    staleTime: 120000,
    retry: 1,
    queryFn: ({ pageParam, signal }) =>
      discovery.scanGames({
        games: active,
        ...pageParam,
        hasServerChannels,
        signal,
      }),
    getNextPageParam: (last) =>
      last.next === undefined
        ? undefined
        : { offset: last.next, serverTotal: last.serverTotal },
  });
  const { data, isFetching, hasNextPage, isError, fetchNextPage } = results;
  const last = data?.pages.at(-1);
  React.useEffect(() => {
    if (
      !shown ||
      !scan ||
      tab === 'standings' ||
      isFetching ||
      isError ||
      !hasNextPage
    )
      return;
    const timer = setTimeout(() => void fetchNextPage(), 25);
    return () => clearTimeout(timer);
  }, [
    shown,
    tab,
    scan,
    isFetching,
    isError,
    hasNextPage,
    fetchNextPage,
    last?.checked,
  ]);
  const matches = React.useMemo(() => {
    const grouped = new Map<string, Map<string, BroadcastMatch>>();
    for (const page of data?.pages ?? [])
      for (const [id, rows] of Object.entries(page.byGame)) {
        const channels = grouped.get(id) ?? new Map<string, BroadcastMatch>();
        for (const row of rows) channels.set(row.id, row);
        grouped.set(id, channels);
      }
    return grouped;
  }, [data]);
  const follow = (name: League, team?: string) => {
    const found = follows.find((f) => f.league === name && f.team === team);
    return (
      <BarButton
        aria-pressed={!!found}
        className="aria-pressed:bg-brand-600"
        onClick={() => {
          const next = found
            ? follows.filter((f) => f !== found)
            : [...follows, { league: name, team }];
          setFollows(next);
          try {
            localStorage.setItem(storageKey, JSON.stringify(next));
          } catch {
            /* Session only when browser storage is disabled. */
          }
        }}
      >
        {found ? t`Unfollow` : t`Follow`} {team ?? name}
      </BarButton>
    );
  };
  const loading = queries.some((q) => q.isLoading);
  const failed = queries.filter((q) => q.isError);
  return (
    <>
      <div className="flex flex-wrap items-center gap-2">
        <select
          className="max-w-full rounded-full bg-neutral-800 px-3 py-2"
          aria-label={t`League`}
          value={league}
          onChange={(e) => {
            setLeague(e.target.value as League);
            setSelected('');
            setTab('games');
          }}
        >
          {[...groups].sort().map(([sport, names]) => (
            <optgroup key={sport} label={sport.toUpperCase()}>
              {names.map((name) => (
                <option key={name}>{name}</option>
              ))}
            </optgroup>
          ))}
        </select>
        {(['games', 'following', 'standings'] as const).map((value, i) => (
          <BarButton
            key={value}
            className="aria-pressed:bg-white/25"
            aria-pressed={tab === value}
            onClick={() => {
              setTab(value);
              setSelected('');
            }}
          >
            {[t`Fixtures`, t`Following`, t`Standings`][i]}
          </BarButton>
        ))}
        {!following && follow(league)}
      </div>
      {tab === 'standings' ? (
        <Standings league={league} follow={(team) => follow(league, team)} />
      ) : (
        <>
          {following && (
            <div className="flex flex-wrap gap-2">
              {follows.length
                ? follows.map((f) => (
                    <React.Fragment key={JSON.stringify(f)}>
                      {follow(f.league, f.team)}
                    </React.Fragment>
                  ))
                : t`Follow a league or team to see its games here.`}
            </div>
          )}
          <div className="flex flex-wrap items-center gap-2">
            {[-1, 0, 1].map((n, i) => (
              <BarButton
                key={n}
                className="aria-pressed:bg-white/25"
                aria-pressed={offset === n}
                onClick={() => {
                  setOffset(n);
                  setSelected('');
                }}
              >
                {[t`Yesterday`, t`Today`, t`Tomorrow`][i]}
              </BarButton>
            ))}
            <span className="ms-auto text-xs text-[--muted]">ESPN</span>
          </div>
          {loading && <p>{t`Loading scores…`}</p>}
          {!!failed.length && (
            <BarButton
              onClick={() => failed.forEach((q) => void q.refetch())}
            >{t`Scores unavailable. Retry`}</BarButton>
          )}
          {!loading && !failed.length && !!leagues.length && !games.length && (
            <p>{t`No games on this date.`}</p>
          )}
          {!!active.length && (
            <div
              role="status"
              className="flex flex-wrap items-center gap-2 text-sm"
            >
              {last &&
                t`Checked ${ph({ checked: last.checked })} of ${ph({ total: last.total })} channels`}
              {isError ? (
                <BarButton
                  onClick={() => void results.refetch()}
                >{t`Guide unavailable. Retry`}</BarButton>
              ) : !last || hasNextPage ? (
                <BarButton onClick={() => setScan(!scan)}>
                  {scan ? t`Pause search` : t`Continue search`}
                </BarButton>
              ) : (
                <BarButton
                  onClick={() => void results.refetch()}
                >{t`Search again`}</BarButton>
              )}
            </div>
          )}
          {games.map((game) => {
            const id = fixtureKey(game);
            const open = selected === id;
            const rows = [...(matches.get(id)?.values() ?? [])].sort(
              (a, b) => a.rank - b.rank || a.distance - b.distance
            );
            const sport = sportsLeagues[game.league].split('/')[0];
            return (
              <section
                key={id}
                className="overflow-hidden rounded-xl bg-white/5"
              >
                <button
                  type="button"
                  aria-expanded={open}
                  onClick={() => setSelected(open ? '' : id)}
                  className="flex w-full flex-wrap items-center gap-4 p-4 text-start hover:bg-white/10"
                >
                  <span className="min-w-0 flex-1 space-y-1">
                    <span className="text-xs text-[--muted]">
                      {game.league} {game.competition}
                    </span>
                    {[game.away, game.home].map((team, i) => (
                      <span key={i} className="flex justify-between gap-2">
                        <strong>{team.name}</strong>
                        <span className="tabular-nums">
                          {game.state !== 'pre' && team.score}
                        </span>
                      </span>
                    ))}
                  </span>
                  <span className="flex flex-col items-end gap-1 text-sm">
                    <span
                      className={canWatch(game) ? 'font-bold text-red-400' : ''}
                    >
                      {game.state === 'pre' && !game.unavailable
                        ? clockTime(game.start)
                        : game.status || game.state}
                    </span>
                    <span>
                      {rows.length
                        ? t`${ph({ count: rows.length })} channels`
                        : t`Game details`}
                    </span>
                  </span>
                </button>
                {open && (
                  <div className="space-y-3 p-4 pt-0">
                    {game.venue && <p>{game.venue}</p>}
                    {!game.session && (
                      <div className="flex flex-wrap gap-2">
                        {follow(game.league, game.away.name)}
                        {follow(game.league, game.home.name)}
                      </div>
                    )}
                    {canDiscover(game) && (
                      <>
                        {!rows.length && !isError && scan && (
                          <p>
                            {hasNextPage || !last
                              ? t`Searching for channels…`
                              : t`No matching broadcasts found.`}
                          </p>
                        )}
                        <Broadcasts game={game} rows={rows} picks={picks} />
                      </>
                    )}
                    {!['tennis', 'racing', 'mma'].includes(sport) && (
                      <Summary
                        league={game.league}
                        event={game.eventId ?? game.id}
                        venue={game.venue}
                      />
                    )}
                  </div>
                )}
              </section>
            );
          })}
        </>
      )}
    </>
  );
}
