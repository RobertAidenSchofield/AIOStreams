import React from 'react';
import { t } from '@lingui/core/macro';
import { useQuery, useInfiniteQuery } from '@tanstack/react-query';
import {
  sportsLeagues,
  rankChannels,
  type Fixture,
  type League,
} from '@aiostreams/core/dist/builtins/m3u/sports.js';
import type { BaseItemDto, BaseItemDtoQueryResult } from '@/lib/jellyfin/types';
import { useSession } from '@/lib/jellyfin/session';
import { useKey } from '@/lib/jellyfin/queries';
import { usePageShown } from '@/lib/page-shown';
import { useAction } from '@/lib/input';
import { closePlayback } from '@/lib/playback/session';
import { clockTime } from '@/lib/format';
import { BarButton } from '@/components/filter-bar';
import { ALL, useChannelPages } from '@/features/live-tv/live-tv';
import { Multiview } from './multiview';
import { localDay } from './guide-time';

type Mode = 'scores' | 'choose' | 'watch';
type Picks = {
  selected: BaseItemDto[];
  toggle: (channel: BaseItemDto) => void;
  play: (channel: BaseItemDto) => void;
};
function Actions({
  channel,
  selected,
  toggle,
  play,
}: Picks & { channel: BaseItemDto }) {
  const picked = selected.some((c) => c.Id === channel.Id);
  return (
    <div className="flex flex-wrap gap-2">
      <BarButton onClick={() => play(channel)}>{t`Watch live`}</BarButton>
      <BarButton
        aria-pressed={picked}
        disabled={!picked && selected.length >= 4}
        onClick={() => toggle(channel)}
      >
        {picked ? t`Remove` : t`+ Multiview`}
      </BarButton>
    </div>
  );
}

function Broadcasts({ game, ...picks }: Picks & { game: Fixture }) {
  const { client, user } = useSession();
  const shown = usePageShown();
  const [scan, setScan] = React.useState(true);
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
      for (let offset = 0; channels.length;) {
        if (signal.aborted) throw new DOMException('Cancelled', 'AbortError');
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
  const rows = (data?.pages.flatMap((p) => p.matches) ?? []).sort(
    (a, b) => a.rank - b.rank || a.distance - b.distance
  );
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
        {last
          ? t`Checked ${last.checked} of ${last.total} channels`
          : t`Searching the programme guide…`}
        {hasNextPage && !isError && (
          <BarButton onClick={() => setScan(!scan)}>
            {scan ? t`Pause search` : t`Continue search`}
          </BarButton>
        )}
        {last && !isError && !isFetching && !hasNextPage && (
          <BarButton
            onClick={() => void result.refetch()}
          >{t`Search again`}</BarButton>
        )}
        {isError && (
          <BarButton
            onClick={() => void result.refetch()}
          >{t`Guide unavailable. Retry`}</BarButton>
        )}
      </div>
      {!rows.length && !isFetching && !isError && !hasNextPage && (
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
    queryKey: [...useKey(), 'scores', league, date],
    queryFn: ({ signal }) =>
      client.get<Fixture[]>('/LiveTv/Scores', { league, date }, signal),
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

function Choose(picks: Picks) {
  const pages = useChannelPages(ALL);
  const [search, setSearch] = React.useState('');
  const rows = pages.data?.pages.flatMap((p) => p.Items ?? []) ?? [];
  const visible = rows.filter(
    (c) =>
      c.Id &&
      [c.Name, c.ChannelNumber, c.CurrentProgram?.Name].some((s) =>
        s?.toLowerCase().includes(search.trim().toLowerCase())
      )
  );
  return (
    <>
      <input
        type="search"
        className="w-full rounded-xl bg-white/10 p-3"
        value={search}
        onChange={(e) => setSearch(e.target.value)}
        placeholder={t`Search loaded channels or current programmes`}
      />
      {visible.map((channel) => (
        <div
          key={channel.Id}
          className="flex flex-wrap items-center justify-between gap-2 rounded-xl bg-white/5 p-3"
        >
          <div>
            <strong>
              {channel.ChannelNumber} {channel.Name}
            </strong>
            <p className="text-sm text-[--muted]">
              {channel.CurrentProgram?.Name}
            </p>
          </div>
          <Actions channel={channel} {...picks} />
        </div>
      ))}
      {!visible.length && !pages.isFetching && <p>{t`No channels found`}</p>}
      {pages.isFetching ? (
        <p>{t`Loading channels…`}</p>
      ) : pages.isError ? (
        <BarButton onClick={() => void pages.refetch()}>{t`Retry`}</BarButton>
      ) : (
        pages.hasNextPage && (
          <BarButton
            onClick={() => void pages.fetchNextPage()}
          >{t`Load more channels`}</BarButton>
        )
      )}
    </>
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
  const [mode, setMode] = React.useState<Mode>(initial);
  const [selected, setSelected] = React.useState<BaseItemDto[]>([]);
  const watching = mode === 'watch';
  const back = () => (watching ? setMode('choose') : exit());
  useAction('back', back);
  const toggle = (channel: BaseItemDto) => {
    if (watching && selected.length === 1) setMode('choose');
    setSelected((items) =>
      items.some((c) => c.Id === channel.Id)
        ? items.filter((c) => c.Id !== channel.Id)
        : items.length < 4
          ? [...items, channel]
          : items
    );
  };
  const picks = { selected, toggle, play };
  return (
    <>
      <div data-nav-top className="flex flex-wrap items-center gap-2">
        <BarButton onClick={back}>
          {watching ? t`Edit channels` : t`Live TV`}
        </BarButton>
        {!watching && (
          <>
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
            <BarButton
              disabled={selected.length < 2}
              className="bg-brand-600"
              onClick={() => {
                closePlayback();
                setMode('watch');
              }}
            >
              {t`Multiview`} ({selected.length}/4)
            </BarButton>
          </>
        )}
      </div>
      {watching ? (
        <Multiview
          channels={selected}
          remove={toggle}
          open={(channel) => {
            setMode('choose');
            play(channel);
          }}
        />
      ) : (
        <div
          data-nav-start
          className="min-h-0 flex-1 space-y-3 overflow-y-auto pb-6"
        >
          {selected.length > 0 && (
            <div className="flex flex-wrap gap-2">
              {selected.map((c) => (
                <BarButton key={c.Id} onClick={() => toggle(c)}>
                  {c.Name} ×
                </BarButton>
              ))}
            </div>
          )}
          {mode === 'scores' ? <Scores {...picks} /> : <Choose {...picks} />}
        </div>
      )}
    </>
  );
}
