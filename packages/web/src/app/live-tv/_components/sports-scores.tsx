import React from 'react';
import { ph, t } from '@lingui/core/macro';
import { useQuery, useInfiniteQuery, useQueries } from '@tanstack/react-query';
import {
  sportsLeagues,
  canWatch,
  canDiscover,
  type Fixture,
  type Team,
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
import {
  boardLeagues,
  groupGames,
  refreshDelay,
  scoreQueue,
  type Follow,
  type Game,
} from '@/lib/live-tv/sports-board';
import { localDay } from './guide-time';
import {
  parseStandings,
  parseSummary,
} from '@aiostreams/core/src/builtins/m3u/sports-details';

const loadScores = scoreQueue(4);
const loadNativeScores = scoreQueue(2);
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

function TeamBadge({ team }: { team: Team }) {
  const [failed, setFailed] = React.useState<string>();
  const initials = team.name
    .trim()
    .split(/\s+/)
    .slice(0, 2)
    .map((word) => word[0])
    .join('');
  return (
    <span className="grid size-12 flex-none place-items-center rounded-full bg-white/90 text-xs font-bold uppercase text-gray-900">
      {team.logo && team.logo !== failed ? (
        <img
          src={team.logo}
          alt=""
          loading="lazy"
          referrerPolicy="no-referrer"
          className="size-10 object-contain"
          onError={() => setFailed(team.logo)}
        />
      ) : (
        initials
      )}
    </span>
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
  const [league, setLeague] = React.useState<League | ''>('');
  const [search, setSearch] = React.useState('');
  const [liveOnly, setLiveOnly] = React.useState(false);
  const [channelsOnly, setChannelsOnly] = React.useState(false);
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
  const leagues =
    !following && league ? [league] : boardLeagues(follows, following);
  const queue = nativeEnabled ? loadNativeScores : loadScores;
  const queries = useQueries({
    queries: leagues.map((name) => ({
      queryKey: [...key, 'scores', name, date, nativeEnabled],
      queryFn: ({ signal }: { signal: AbortSignal }) =>
        queue(signal, async () =>
          (await discovery.loadScoreboard(name, date, signal)).map((g) => ({
            ...g,
            league: name,
          }))
        ),
      enabled: shown && tab !== 'standings',
      refetchInterval: (query: { state: { data?: Fixture[] } }) =>
        shown && tab !== 'standings'
          ? refreshDelay(query.state.data, offset === 0)
          : false,
      retry: 1,
      staleTime: (query: { state: { data?: Fixture[] } }) =>
        refreshDelay(query.state.data, offset === 0) || 300000,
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
  const liveCount = games.filter(canWatch).length;
  const sections = groupGames(
    games,
    follows,
    matches,
    search,
    liveOnly,
    channelsOnly
  );
  const changeDay = (next: number) => {
    setOffset(next);
    setSelected('');
    setLiveOnly(false);
    setScan(true);
  };
  const chooseLeague = (name: League | '') => {
    setLeague(name);
    setSelected('');
    setTab('games');
    setSearch('');
    setLiveOnly(false);
    setChannelsOnly(false);
    setScan(true);
  };
  const searching =
    scan && !isError && active.length > 0 && (!last || hasNextPage);
  const chip = 'aria-pressed:bg-brand-600 aria-pressed:text-white';
  return (
    <>
      <div className="flex flex-wrap items-center gap-2">
        <BarButton
          className={chip}
          aria-pressed={!league && !following}
          onClick={() => chooseLeague('')}
        >{t`All Sports`}</BarButton>
        <BarButton
          className={chip}
          aria-pressed={following}
          onClick={() => {
            chooseLeague('');
            setTab('following');
          }}
        >{t`Following`}</BarButton>
        <select
          className="h-10 min-w-0 flex-1 rounded-xl bg-neutral-800 px-3 text-sm font-semibold sm:max-w-64"
          aria-label={t`League`}
          value={league}
          onChange={(e) => chooseLeague(e.target.value as League | '')}
        >
          <option value="">{t`Leagues`}</option>
          {[...groups].sort().map(([sport, names]) => (
            <optgroup key={sport} label={sport.toUpperCase()}>
              {names.map((name) => (
                <option key={name}>{name}</option>
              ))}
            </optgroup>
          ))}
        </select>
        {league && (
          <>
            <BarButton
              className={chip}
              aria-pressed={tab === 'games'}
              onClick={() => setTab('games')}
            >{t`Fixtures`}</BarButton>
            <BarButton
              className={chip}
              aria-pressed={tab === 'standings'}
              onClick={() => setTab('standings')}
            >{t`Standings`}</BarButton>
            {follow(league)}
          </>
        )}
        {tab !== 'standings' && (
          <input
            type="search"
            value={search}
            onChange={(event) => setSearch(event.target.value)}
            aria-label={t`Search matches`}
            placeholder={t`Teams, leagues or channels`}
            className="h-10 w-full min-w-0 rounded-xl border border-white/10 bg-white/5 px-3 text-sm sm:ms-auto sm:w-64"
          />
        )}
      </div>
      {tab === 'standings' && league ? (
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
                className={chip}
                aria-pressed={n === 1 ? offset > 0 : offset === n}
                onClick={() => changeDay(n)}
              >
                {[t`Yesterday`, t`Today`, t`Upcoming`][i]}
              </BarButton>
            ))}
            {offset === 0 && (
              <BarButton
                className="text-red-300 aria-pressed:bg-red-500/25"
                aria-pressed={liveOnly}
                onClick={() => setLiveOnly(!liveOnly)}
              >
                <span className="size-2 rounded-full bg-red-400" />
                {t`Live`} {liveCount}
              </BarButton>
            )}
            <BarButton
              className={chip}
              aria-pressed={channelsOnly}
              onClick={() => setChannelsOnly(!channelsOnly)}
            >{t`On my channels`}</BarButton>
            <span className="ms-auto text-xs text-[--muted]">ESPN</span>
          </div>
          {offset > 0 && (
            <div className="flex gap-2 overflow-x-auto p-1">
              {Array.from({ length: 7 }, (_, i) => (
                <BarButton
                  key={i}
                  className={chip}
                  aria-pressed={offset === i + 1}
                  onClick={() => changeDay(i + 1)}
                >
                  {i === 0
                    ? t`Tomorrow`
                    : new Date(localDay(Date.now(), i + 1)).toLocaleDateString(
                        undefined,
                        { weekday: 'short', day: 'numeric', month: 'short' }
                      )}
                </BarButton>
              ))}
            </div>
          )}
          {loading && (
            <p
              role="status"
              className="text-sm text-[--muted]"
            >{t`Loading scores…`}</p>
          )}
          {!!failed.length && (
            <BarButton onClick={() => failed.forEach((q) => void q.refetch())}>
              {failed.length === queries.length
                ? t`Scores unavailable. Retry`
                : t`Some leagues unavailable. Retry`}
            </BarButton>
          )}
          {!!active.length && (
            <div
              role="status"
              className="flex flex-wrap items-center gap-2 text-xs text-[--muted]"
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
          {!loading &&
            !!leagues.length &&
            !sections.length &&
            failed.length < queries.length && (
              <p className="rounded-xl bg-white/5 p-5 text-center text-sm">
                {!games.length
                  ? t`No games on this date.`
                  : searching && (channelsOnly || search.trim())
                    ? t`Searching for channels…`
                    : t`No games match these filters.`}
              </p>
            )}
          {sections.map(([section, fixtures]) => (
            <div key={section} className="space-y-2 pt-1">
              <div className="flex items-center gap-2">
                <h3 className="text-base font-bold">
                  {section === 'live'
                    ? t`Live now`
                    : section === 'teams'
                      ? t`★ My Teams`
                      : section}
                </h3>
                <span className="rounded-full bg-white/10 px-2 text-xs tabular-nums">
                  {fixtures.length}
                </span>
                {!league && section !== 'live' && section !== 'teams' && (
                  <button
                    type="button"
                    className="ms-auto rounded-lg px-3 py-1 text-sm text-[--muted] hover:bg-white/10"
                    onClick={() => chooseLeague(section)}
                  >{t`View league`}</button>
                )}
              </div>
              <div className="grid grid-cols-1 items-start gap-3 lg:grid-cols-2 2xl:grid-cols-3">
                {fixtures.map((game) => {
                  const id = fixtureKey(game);

                  const rows = [...(matches.get(id)?.values() ?? [])].sort(
                    (a, b) => a.rank - b.rank || a.distance - b.distance
                  );
                  return (
                    <MatchCard
                      key={id}
                      game={game}
                      open={selected === id}
                      onToggle={() => setSelected(selected === id ? '' : id)}
                      rows={rows}
                      picks={picks}
                      spotlight={section === 'live' && fixtures.length === 1}
                      showLeague={!league}
                      follow={follow}
                      searching={!!searching}
                      showResults={scan && !isError}
                    />
                  );
                })}
              </div>
            </div>
          ))}
        </>
      )}
    </>
  );
}

function MatchCard({
  game,
  open,
  onToggle,
  rows,
  picks,
  spotlight,
  showLeague,
  follow,
  searching,
  showResults,
}: {
  game: Game;
  open: boolean;
  onToggle: () => void;
  rows: BroadcastMatch[];
  picks: Picks;
  spotlight: boolean;
  showLeague: boolean;
  follow: (league: League, team?: string) => React.ReactNode;
  searching: boolean;
  showResults: boolean;
}) {
  const sport = sportsLeagues[game.league].split('/')[0];
  return (
    <section
      className={
        open
          ? 'col-span-full min-w-0 rounded-2xl border border-brand-400/60 bg-white/5'
          : spotlight
            ? 'col-span-full min-w-0 rounded-2xl border border-white/15 bg-white/5'
            : 'min-w-0 rounded-2xl border border-white/10 bg-white/5'
      }
      style={{
        backgroundImage: `linear-gradient(105deg, #${game.away.color ?? '64748b'}33, transparent 45%, transparent 55%, #${game.home.color ?? '64748b'}33)`,
      }}
    >
      <button
        type="button"
        aria-expanded={open}
        onClick={onToggle}
        className="flex w-full flex-col gap-3 rounded-2xl p-4 hover:bg-white/5"
      >
        <span className="flex w-full items-center justify-between gap-2 text-xs font-semibold">
          <span className="truncate text-[--muted]">
            {game.league} {game.competition}
          </span>
          <span
            className={canWatch(game) ? 'flex-none text-red-300' : 'flex-none'}
          >
            {game.state === 'pre' && !game.unavailable
              ? clockTime(game.start)
              : game.status || game.state}
          </span>
        </span>
        <span className="grid w-full max-w-2xl self-center grid-cols-[1fr_auto_1fr] items-center gap-3">
          {[game.away, game.home].map((team, i) => (
            <React.Fragment key={i}>
              {i === 1 && (
                <span
                  className={
                    spotlight
                      ? 'text-2xl font-bold tabular-nums sm:text-4xl'
                      : 'text-lg font-bold tabular-nums sm:text-xl'
                  }
                >
                  {game.state === 'pre' || game.session ? (
                    t`vs`
                  ) : (
                    <>
                      {game.away.score} – {game.home.score}
                    </>
                  )}
                </span>
              )}
              <span className="flex min-w-0 flex-col items-center gap-2">
                {!game.session && <TeamBadge team={team} />}
                <strong className="line-clamp-2 text-center text-sm leading-tight">
                  {team.name}
                </strong>
              </span>
            </React.Fragment>
          ))}
        </span>
        <span className="flex w-full items-center justify-center gap-2 text-xs text-[--muted]">
          {!!game.broadcasters?.length && (
            <span className="truncate border-e border-white/20 pe-2">
              {game.broadcasters.join(' · ')}
            </span>
          )}
          <span className="flex-none">
            {rows.length === 1
              ? t`1 channel`
              : rows.length
                ? t`${ph({ count: rows.length })} channels`
                : t`Game details`}
          </span>
        </span>
      </button>
      {!open && canWatch(game) && rows[0]?.rank <= 2 && (
        <button
          type="button"
          className="mx-auto mb-3 block w-[calc(100%-1.5rem)] max-w-md truncate rounded-xl bg-brand-600 px-4 py-2 text-sm font-bold"
          onClick={() => picks.play(rows[0].channel)}
        >
          {t`Watch live`} · {rows[0].channel.Name}
        </button>
      )}
      {open && (
        <div className="space-y-3 break-words border-t border-white/10 p-3 sm:p-4">
          {game.venue && <p>{game.venue}</p>}
          {!game.session && (
            <div className="flex flex-wrap gap-2">
              {showLeague && follow(game.league)}
              {follow(game.league, game.away.name)}
              {follow(game.league, game.home.name)}
            </div>
          )}
          {canDiscover(game) && (
            <>
              {!rows.length && showResults && (
                <p>
                  {searching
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
}
