import React from 'react';
import { ph, t } from '@lingui/core/macro';
import { useQuery, useInfiniteQuery } from '@tanstack/react-query';
import {
  BiCheck,
  BiGridAlt,
  BiLayout,
  BiPlay,
  BiPlus,
  BiX,
} from 'react-icons/bi';
import {
  sportsLeagues,
  rankChannels,
  type Fixture,
  type League,
} from '@aiostreams/core/src/builtins/m3u/sports';
import type { BaseItemDto, BaseItemDtoQueryResult } from '@/lib/jellyfin/types';
import { useSession } from '@/lib/jellyfin/session';
import { useKey } from '@/lib/jellyfin/queries';
import { usePageShown } from '@/lib/page-shown';
import { useAction } from '@/lib/input';
import { closePlayback } from '@/lib/playback/session';
import { posterUrl } from '@/lib/artwork/urls';
import { clockTime } from '@/lib/format';
import { BarButton } from '@/components/filter-bar';
import {
  ALL,
  useChannelGroups,
  useChannelPages,
} from '@/features/live-tv/live-tv';
import {
  closeNativeMultiview,
  hasNativeIptv,
  hasNativeMultiview,
  nativeMatchChannels,
  nativeScores,
  profileKeyOf,
  useNativeMultiviewState,
  type MultiviewLayout,
} from '@/lib/iptv/native';
import { Multiview } from './multiview';
import { localDay } from './guide-time';
import { cn } from '@aiostreams/ui/core/styling';

type Mode = 'scores' | 'choose' | 'watch';
type Picks = {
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

function Broadcasts({ game, ...picks }: Picks & { game: Fixture }) {
  const { client, user } = useSession();
  const profileKey = profileKeyOf(client.base, user.Id);
  const shown = usePageShown();
  const [scan, setScan] = React.useState(true);
  const nativeQuery = useQuery({
    queryKey: [
      'native-iptv',
      profileKey,
      'match-channels',
      game.id,
      game.start,
      game.home.name,
      game.away.name,
    ],
    enabled: shown && hasNativeIptv(),
    staleTime: 60_000,
    queryFn: () => {
      const home =
        (game.home as { aliases?: string[] }).aliases ?? [game.home.name];
      const away =
        (game.away as { aliases?: string[] }).aliases ?? [game.away.name];
      return nativeMatchChannels(profileKey, [home, away], game.start);
    },
  });
  const result = useInfiniteQuery({
    queryKey: [
      ...useKey(),
      'sports-epg',
      game.id,
      game.start,
      game.home.name,
      game.away.name,
    ],
    initialPageParam: 0,
    enabled: shown,
    staleTime: 60000,
    retry: 1,
    queryFn: async ({ pageParam, signal }) => {
      const page = await client.get<BaseItemDtoQueryResult>(
        '/LiveTv/Channels',
        {
          userId: user.Id,
          StartIndex: pageParam,
          Limit: 100,
          AddCurrentProgram: false,
          EnableTotalRecordCount: true,
        },
        signal
      );
      const channels = (page.Items ?? []).filter((c) => c.Id);
      const items: BaseItemDto[] = [];
      for (let offset = 0; channels.length; ) {
        if (signal.aborted) {
          // eslint-disable-next-line lingui/no-unlocalized-strings -- DOMException name
          throw new DOMException('Cancelled', 'AbortError');
        }
        const guide = await client.post<BaseItemDtoQueryResult>(
          '/LiveTv/Programs',
          {
            UserId: user.Id,
            ChannelIds: channels.map((c) => c.Id),
            MinEndDate: new Date(game.start).toISOString(),
            MaxStartDate: new Date(game.start + 90 * 60000).toISOString(),
            Fields: ['Overview'],
            StartIndex: offset,
            Limit: 2000,
          }
        );
        const entries = guide.Items ?? [];
        items.push(...entries);
        offset += entries.length;
        if (!entries.length || offset >= (guide.TotalRecordCount ?? 0)) break;
      }
      const matches = rankChannels(game, items, channels).map((row) => ({
        ...row,
        channel: channels.find((c) => c.Id === row.id)!,
      }));
      const checked = pageParam + (page.Items?.length ?? 0);
      return {
        matches,
        checked,
        total: page.TotalRecordCount ?? checked,
        next:
          channels.length && checked < (page.TotalRecordCount ?? 0)
            ? checked
            : undefined,
      };
    },
    getNextPageParam: (last) => last.next,
  });
  const { data, hasNextPage, isFetching, isError, fetchNextPage } = result;
  const last = data?.pages.at(-1);
  const combined = new Map<
    string,
    {
      id: string;
      rank: number;
      distance: number;
      channel: BaseItemDto;
      programme?: BaseItemDto;
    }
  >();
  for (const row of nativeQuery.data ?? []) combined.set(row.id, row);
  for (const row of data?.pages.flatMap((p) => p.matches) ?? []) {
    if (!combined.has(row.id)) combined.set(row.id, row);
  }
  const rows = [...combined.values()].sort(
    (a, b) => a.rank - b.rank || a.distance - b.distance
  );
  const searching = isFetching || nativeQuery.isFetching;
  const failed = isError && !rows.length && (!hasNativeIptv() || nativeQuery.isError);
  React.useEffect(() => {
    if (!shown || !scan || isFetching || isError || !hasNextPage) return;
    const timer = setTimeout(() => void fetchNextPage(), 250);
    return () => clearTimeout(timer);
  }, [
    shown,
    scan,
    isFetching,
    isError,
    hasNextPage,
    fetchNextPage,
    last?.checked,
  ]);
  return (
    <div className="space-y-3 rounded-b-xl bg-white/5 p-3">
      <div className="flex flex-wrap items-center gap-2 text-sm" role="status">
        {last && last.total > 0
          ? t`Checked ${ph({ checked: last.checked })} of ${ph({ total: last.total })} channels`
          : nativeQuery.isFetching
            ? t`Searching the local guide…`
            : t`Found ${ph({ count: rows.length })} matching channels`}
        {hasNextPage && !isError && (
          <BarButton onClick={() => setScan(!scan)}>
            {scan ? t`Pause search` : t`Continue search`}
          </BarButton>
        )}
        {!searching && !failed && !hasNextPage && (
          <BarButton
            onClick={() => {
              if (hasNativeIptv()) void nativeQuery.refetch();
              void result.refetch();
            }}
          >{t`Search again`}</BarButton>
        )}
        {failed && (
          <BarButton
            onClick={() => {
              if (hasNativeIptv()) void nativeQuery.refetch();
              void result.refetch();
            }}
          >{t`Guide unavailable. Retry`}</BarButton>
        )}
      </div>
      {!rows.length && !searching && !failed && !hasNextPage && (
        <p>{t`No listing names both teams near kickoff. Try the channel list.`}</p>
      )}
      {rows.map(({ channel, programme, rank, id }) => (
        <div
          key={id}
          className="flex flex-wrap items-center justify-between gap-2 border-t border-white/10 pt-3"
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
                  : t`Channel name only`}
              </p>
            )}
          </div>
          <Actions channel={channel} {...picks} />
        </div>
      ))}
    </div>
  );
}

function Scores(picks: Picks) {
  const { client } = useSession();
  const shown = usePageShown();
  const [league, setLeague] = React.useState<League>('NFL');
  const [offset, setOffset] = React.useState(0);
  const [selected, setSelected] = React.useState('');
  const day = new Date(localDay(Date.now(), offset));
  const date = [
    day.getFullYear(),
    String(day.getMonth() + 1).padStart(2, '0'),
    String(day.getDate()).padStart(2, '0'),
  ].join('');
  const query = useQuery({
    queryKey: [...useKey(), 'scores', league, date, hasNativeIptv()],
    queryFn: async ({ signal }) => {
      try {
        return await client.get<Fixture[]>(
          '/LiveTv/Scores',
          { league, date },
          signal
        );
      } catch (err) {
        if (hasNativeIptv()) return nativeScores(league, date);
        throw err;
      }
    },
    enabled: shown,
    refetchInterval: (current) =>
      shown &&
      (offset === 0 || current.state.data?.some((game) => game.state === 'in'))
        ? 30000
        : false,
    retry: 1,
    staleTime: 25000,
  });
  return (
    <>
      <div className="flex flex-wrap items-center gap-2">
        <select
          className="rounded-full bg-neutral-800 px-3 py-2"
          aria-label={t`League`}
          value={league}
          onChange={(e) => {
            setLeague(e.target.value as League);
            setSelected('');
          }}
        >
          {Object.keys(sportsLeagues).map((name) => (
            <option key={name}>{name}</option>
          ))}
        </select>
        {[-1, 0, 1].map((n, i) => (
          <BarButton
            className="aria-pressed:bg-white/25"
            key={n}
            aria-pressed={offset === n}
            onClick={() => {
              setOffset(n);
              setSelected('');
            }}
          >
            {[t`Yesterday`, t`Today`, t`Tomorrow`][i]}
          </BarButton>
        ))}
        <span className="text-xs text-[--muted]">
          ESPN {query.dataUpdatedAt > 0 && clockTime(query.dataUpdatedAt)}
        </span>
      </div>
      {query.isLoading && <p>{t`Loading scores…`}</p>}
      {query.isError && (
        <BarButton
          onClick={() => void query.refetch()}
        >{t`Scores unavailable. Retry`}</BarButton>
      )}
      {query.data?.length === 0 && (
        <p>{t`No games for this league on this date.`}</p>
      )}
      {query.data?.map((game) => (
        <section
          key={game.id}
          className="overflow-hidden rounded-xl border border-white/10"
        >
          <button
            type="button"
            aria-expanded={selected === game.id}
            onClick={() => setSelected(selected === game.id ? '' : game.id)}
            className="flex w-full flex-wrap items-center gap-3 bg-white/5 p-4 text-start hover:bg-white/10"
          >
            <span className="min-w-0 flex-1 space-y-1">
              {[game.away, game.home].map((team) => (
                <span
                  className="flex justify-between gap-2 font-semibold"
                  key={team.name}
                >
                  <span>{team.name}</span>
                  <span className="tabular-nums">
                    {game.state !== 'pre' && team.score}
                  </span>
                </span>
              ))}
            </span>
            <span className="flex flex-col items-end gap-1 text-sm">
              <span
                className={
                  game.state === 'in'
                    ? 'font-bold text-red-400'
                    : 'text-[--muted]'
                }
              >
                {game.state === 'pre' ? clockTime(game.start) : game.status}
              </span>
              <span>
                {selected === game.id ? t`Hide channels` : t`Find channels`}
              </span>
            </span>
          </button>
          {selected === game.id && <Broadcasts game={game} {...picks} />}
        </section>
      ))}
    </>
  );
}

/** Visual tile-grid Multiview channel picker with group filters, logos, and fast search. */
function Choose(picks: Picks) {
  const { client } = useSession();
  const { groups } = useChannelGroups();
  const [group, setGroup] = React.useState<string>(ALL);
  const [search, setSearch] = React.useState('');
  const pages = useChannelPages(group, { query: search, pageSize: 60 });
  const rows = pages.data?.pages.flatMap((p) => p.Items ?? []) ?? [];
  const visible = search.trim()
    ? rows.filter(
        (c) =>
          c.Id &&
          [c.Name, c.ChannelNumber, c.CurrentProgram?.Name].some((s) =>
            s?.toLowerCase().includes(search.trim().toLowerCase())
          )
      )
    : rows;

  return (
    <div className="space-y-4">
      <div className="flex flex-col gap-2.5 sm:flex-row sm:items-center">
        <input
          type="search"
          className="w-full flex-1 rounded-xl border border-white/10 bg-white/10 px-4 py-2.5 text-sm outline-none focus:border-brand-400"
          value={search}
          onChange={(e) => setSearch(e.target.value)}
          placeholder={t`Search channels, numbers, or current shows…`}
        />
      </div>
      {groups.length > 1 && (
        <div className="flex gap-2 overflow-x-auto pb-1">
          {groups.slice(0, 16).map((g) => (
            <button
              key={g.id}
              type="button"
              onClick={() => setGroup(g.id)}
              className={cn(
                'flex-none rounded-full px-3.5 py-1.5 text-xs font-semibold transition-colors focus-visible:ring-2 focus-visible:ring-white',
                group === g.id
                  ? 'bg-brand-500 text-white'
                  : 'bg-white/10 text-white/80 hover:bg-white/20'
              )}
            >
              {g.name}
            </button>
          ))}
        </div>
      )}
      <div className="grid gap-2.5 sm:grid-cols-2 lg:grid-cols-3">
        {visible.map((channel) => {
          const pickedIndex = picks.selected.findIndex(
            (c) => c.Id === channel.Id
          );
          const picked = pickedIndex >= 0;
          const logo = posterUrl(client, channel, { maxWidth: 120 });
          const full = !picked && picks.selected.length >= picks.maxTiles;
          return (
            <div
              key={channel.Id}
              className={cn(
                'flex items-center gap-3 rounded-2xl border p-3 transition-colors',
                picked
                  ? 'border-brand-400/70 bg-brand-500/15'
                  : 'border-white/10 bg-white/[0.04] hover:border-white/25 hover:bg-white/[0.08]'
              )}
            >
              <button
                type="button"
                disabled={full}
                onClick={() => picks.toggle(channel)}
                className="flex min-w-0 flex-1 items-center gap-3 text-start focus-visible:outline-none disabled:opacity-50"
              >
                {logo ? (
                  <img
                    src={logo}
                    alt=""
                    className="size-11 flex-none rounded-xl bg-black/40 object-contain p-1"
                  />
                ) : (
                  <span className="flex size-11 flex-none items-center justify-center rounded-xl bg-white/10 text-xs font-bold uppercase text-white/70">
                    {(channel.Name ?? '?').slice(0, 2)}
                  </span>
                )}
                <div className="min-w-0 flex-1">
                  <div className="flex items-center gap-1.5">
                    {channel.ChannelNumber && (
                      <span className="rounded bg-white/10 px-1.5 py-0.5 text-[10px] font-semibold tabular-nums text-white/75">
                        {channel.ChannelNumber}
                      </span>
                    )}
                    <strong className="truncate text-sm">{channel.Name}</strong>
                  </div>
                  <p className="truncate text-xs text-[--muted]">
                    {channel.CurrentProgram?.Name ?? t`Live stream`}
                  </p>
                </div>
                <span
                  className={cn(
                    'flex size-8 flex-none items-center justify-center rounded-full text-lg',
                    picked
                      ? 'bg-brand-500 text-white'
                      : 'bg-white/10 text-white/80'
                  )}
                >
                  {picked ? <BiCheck /> : <BiPlus />}
                </span>
              </button>
              <button
                type="button"
                aria-label={t`Watch live`}
                onClick={() => picks.play(channel)}
                className="flex size-8 flex-none items-center justify-center rounded-full bg-white/10 text-white/85 hover:bg-white/20 focus-visible:ring-2 focus-visible:ring-white"
              >
                <BiPlay className="size-5" />
              </button>
            </div>
          );
        })}
      </div>
      {!visible.length && !pages.isFetching && (
        <p className="py-8 text-center text-sm text-[--muted]">
          {t`No channels found`}
        </p>
      )}
      <div className="flex justify-center pt-1">
        {pages.isFetching ? (
          <p className="text-sm text-[--muted]">{t`Loading channels…`}</p>
        ) : pages.isError ? (
          <BarButton onClick={() => void pages.refetch()}>{t`Retry`}</BarButton>
        ) : (
          pages.hasNextPage && (
            <BarButton onClick={() => void pages.fetchNextPage()}>
              {t`Load more channels`}
            </BarButton>
          )
        )}
      </div>
    </div>
  );
}

export default function SportsHub({
  initial,
  exit,
  play,
}: {
  initial: 'scores' | 'choose';
  exit: () => void;
  play: (channel: BaseItemDto) => void;
}) {
  const { client } = useSession();
  const [mode, setMode] = React.useState<Mode>(initial);
  const [selected, setSelected] = React.useState<BaseItemDto[]>([]);
  const [layout, setLayout] = React.useState<MultiviewLayout>('grid');
  const nativeState = useNativeMultiviewState();
  const maxTiles = nativeState?.maxTiles ?? 4;
  const watching = mode === 'watch';
  const back = () => {
    if (watching) {
      if (hasNativeMultiview()) closeNativeMultiview();
      setMode('choose');
    } else exit();
  };
  useAction('back', back);
  const toggle = (channel: BaseItemDto) => {
    setSelected((items) =>
      items.some((c) => c.Id === channel.Id)
        ? items.filter((c) => c.Id !== channel.Id)
        : items.length < maxTiles
          ? [...items, channel]
          : items
    );
  };
  const picks = { selected, maxTiles, toggle, play };

  if (watching) {
    return (
      <Multiview
        channels={selected}
        initialLayout={layout}
        maxTiles={maxTiles}
        onSetChannels={setSelected}
        open={(channel) => {
          setMode('choose');
          play(channel);
        }}
        onExit={back}
      />
    );
  }

  return (
    <>
      <div data-nav-top className="flex flex-wrap items-center gap-2">
        <BarButton onClick={back}>{t`Live TV`}</BarButton>
        <BarButton
          className="aria-pressed:bg-white/25"
          aria-pressed={mode === 'scores'}
          onClick={() => setMode('scores')}
        >{t`Match scores`}</BarButton>
        <BarButton
          className="aria-pressed:bg-white/25"
          aria-pressed={mode === 'choose'}
          onClick={() => setMode('choose')}
        >{t`Channels`}</BarButton>
        <div className="ms-auto flex flex-wrap items-center gap-2">
          <BarButton
            aria-pressed={layout === 'grid'}
            className="aria-pressed:bg-white/25"
            onClick={() => setLayout('grid')}
          >
            <BiGridAlt className="size-4" />
            {t`Grid`}
          </BarButton>
          <BarButton
            aria-pressed={layout === 'focus'}
            className="aria-pressed:bg-white/25"
            onClick={() => setLayout('focus')}
          >
            <BiLayout className="size-4" />
            {t`Focus`}
          </BarButton>
          <BarButton
            disabled={selected.length < 2}
            className="bg-brand-600 font-semibold text-white disabled:opacity-40"
            onClick={() => {
              closePlayback();
              setMode('watch');
            }}
          >
            {t`Launch Multiview`} ({selected.length}/{maxTiles})
          </BarButton>
        </div>
      </div>

      {/* Selected Multiview slots tray */}
      <div className="grid grid-cols-2 gap-2 sm:grid-cols-4">
        {Array.from({ length: maxTiles }, (_, idx) => {
          const ch = selected[idx];
          const logo = ch ? posterUrl(client, ch, { maxWidth: 96 }) : null;
          return ch ? (
            <button
              key={ch.Id}
              type="button"
              onClick={() => toggle(ch)}
              className="flex items-center gap-2 rounded-xl border border-brand-400/50 bg-brand-500/15 px-3 py-2 text-start transition-colors hover:bg-brand-500/25 focus-visible:ring-2 focus-visible:ring-white"
            >
              {logo && (
                <img
                  src={logo}
                  alt=""
                  className="size-6 flex-none rounded object-contain"
                />
              )}
              <span className="min-w-0 flex-1 truncate text-xs font-semibold">
                {idx === 0 && layout === 'focus' ? t`Main · ` : ''}
                {ch.Name}
              </span>
              <BiX className="size-4 flex-none text-white/70" />
            </button>
          ) : (
            <div
              key={idx}
              className="flex items-center justify-center rounded-xl border border-dashed border-white/15 bg-white/[0.02] px-3 py-2 text-xs text-[--muted]"
            >
              {idx === 0 && layout === 'focus'
                ? t`Main screen`
                : t`Slot ${ph({ slot: idx + 1 })}`}
            </div>
          );
        })}
      </div>

      <div
        data-nav-start
        className="min-h-0 flex-1 space-y-3 overflow-y-auto pb-6"
      >
        {mode === 'scores' ? <Scores {...picks} /> : <Choose {...picks} />}
      </div>
    </>
  );
}
