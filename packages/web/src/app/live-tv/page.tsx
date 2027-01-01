import { t } from '@lingui/core/macro';
import { Trans } from '@lingui/react/macro';
import React from 'react';
import { useQueryClient } from '@tanstack/react-query';
import { cn } from '@aiostreams/ui/core/styling';
import { useMediaQuery } from '@aiostreams/ui/hooks/media-query';
import { Skeleton } from '@aiostreams/ui/skeleton';
import { LuffyError } from '@aiostreams/ui/shared/luffy-error';
import { tvLayout } from '@/lib/device';
import { useLiveTvView } from '@/lib/jellyfin/queries';
import {
  ALL,
  FAVOURITES,
  RECENT,
  airingAt,
  endOf,
  lastGroup,
  lastChannelId,
  lastView,
  rememberChannel,
  rememberGroup,
  rememberView,
  setLineup,
  startOf,
  caughtUp,
  useChannelByNumber,
  useChannelGroups,
  useGuideRange,
  useReminders,
  useChannelPages,
  useNow,
  type LiveView,
} from '@/features/live-tv/live-tv';
import { airTime, dayLabel } from '@/lib/format';
import { toast } from '@/lib/toast';
import { lastVersions } from '@/lib/playback/sources';
import {
  canPreview,
  expandPlayback,
  playDocked,
  titleOf,
  usePlayback,
} from '@/lib/playback/session';
import { configureUrl, navigate, to } from '@/lib/paths';
import { useSession } from '@/lib/jellyfin/session';
import { useServerInfo } from '@/lib/jellyfin/server-info';
import { openLink } from '@/lib/links';
import { focusOn, isTextField, move, useAction } from '@/lib/input';
import { NumberEntry, useNumberEntry } from '@/features/live-tv/channel-number';
import type { BaseItemDto } from '@/lib/jellyfin/types';
import {
  FIT_WINDOW,
  PAGE_TOP,
  PageHeader,
  PageMessage,
} from '@/components/shell/page';
import { localDay, dayOffsets } from './_components/guide-time';
import { BarButton, FilterChip } from '@/components/filter-bar';
import { PillTabs } from '@/components/pill-tabs';
import type { MenuSection } from '@/components/option-menu';
import { TitlePicker } from '@/components/shell/title-picker';
import { useVersionPicker } from '@/features/versions/version-picker';
import {
  BATCH,
  ChannelList,
  useRowSchedules,
} from '@/features/live-tv/channel-list';
import {
  ChannelDetails,
  Preview,
  ProgrammeDetails,
} from './_components/channel-details';
import { Guide, GuidePlaceholder, programmeAt } from './_components/guide';
import { NativeSourcesPanel } from './_components/native-sources';
import {
  hasNativeIptv,
  useNativeIptvUpdates,
  useNativeSources,
} from '@/lib/iptv/native';
import { resolvePlaybackSourceId } from '@/lib/live-tv/catalog';
import { useLiveTvCatalog } from '@/lib/live-tv/adapters';

const SportsHub = React.lazy(() => import('./_components/sports-hub'));
const WIDE = '(min-width: 1024px)';
const OWN_GROUPS = new Set([FAVOURITES, RECENT, ALL]);
/** How many more pages a typed number, or a return, loads to find its channel. */
const NUMBER_PAGES = 20;
/** Moving through the list waits this long before the details follow. */
const DETAILS_DELAY_MS = 150;

const PAGE = cn(
  'relative z-[1] flex min-w-0 flex-col gap-3 px-4 pb-4 lg:gap-5 lg:ps-2 lg:pe-8 lg:pb-6 [&_[data-ui=page-header]]:gap-2 [&_[data-ui=filter-bar]]:flex-nowrap [&_[data-ui=filter-bar]]:overflow-x-auto [&_[data-ui=filter-bar]]:px-1 [&_[data-ui=filter-bar]]:py-1.5',
  PAGE_TOP,
  FIT_WINDOW
);

function dayName(offset: number, dayStart: number): string {
  if (offset === 0) return t`Today`;
  if (offset === 1) return t`Tomorrow`;
  if (offset === -1) return t`Yesterday`;
  return dayLabel(new Date(dayStart).toISOString());
}

function IptvSetup({ refresh, busy }: { refresh: () => void; busy: boolean }) {
  const { client } = useSession();
  const info = useServerInfo();
  const url = configureUrl(client.base, info);
  if (hasNativeIptv()) {
    return (
      <div className={PAGE} data-ui="live-sources">
        <NativeSourcesPanel onSynced={refresh} />
      </div>
    );
  }
  return (
    <PageMessage>
      <section
        data-nav-start
        className="mx-auto max-w-xl space-y-4 rounded-2xl border border-white/10 bg-white/5 p-6"
      >
        <h1 className="text-2xl font-bold">{t`Set up IPTV`}</h1>
        <p>{t`This server has no Live TV channels for the current profile.`}</p>
        <p>{t`Open your AIOStreams configuration and add the M3U addon. Enter your playlist and XMLTV guide URLs, or upload both files on a server with Onda upload support. Save the configuration and refresh here.`}</p>
        <div className="flex flex-wrap gap-3">
          {url && (
            <BarButton
              onClick={() => openLink(url)}
            >{t`Open configuration`}</BarButton>
          )}
          <BarButton disabled={busy} onClick={refresh}>
            {busy ? t`Checking…` : t`Refresh channels`}
          </BarButton>
        </div>
      </section>
    </PageMessage>
  );
}

export function LiveTvPage({
  group: requested,
  view: requestedView,
}: {
  group?: string;
  view?: string;
}) {
  const queryClient = useQueryClient();
  const { profileKey } = useLiveTvCatalog();
  useNativeIptvUpdates(queryClient);
  const nativeSources = useNativeSources(profileKey);
  const [hub, setHub] = React.useState<'scores' | 'choose' | null>(null);
  const [sourcesOpen, setSourcesOpen] = React.useState(false);
  const view = useLiveTvView();
  const { groups, isLoading: groupsLoading } = useChannelGroups();
  const wanted = requested ?? lastGroup();
  const group = groups.some((g) => g.id === wanted)
    ? wanted
    : groupsLoading
      ? wanted
      : ALL;
  const pages = useChannelPages(group, { enabled: !!view.data });
  const { hasNextPage, isFetchingNextPage, fetchNextPage } = pages;
  const channels = React.useMemo(
    () => pages.data?.pages.flatMap((p) => p.Items ?? []) ?? [],
    [pages.data]
  );
  const total = pages.data?.pages.at(-1)?.TotalRecordCount ?? channels.length;
  React.useEffect(() => setLineup(channels), [channels]);
  const now = useNow();
  const playback = titleOf(usePlayback());
  const docked = !!playback?.mini;
  const playingId = docked ? playback.itemId : undefined;
  const wide = useMediaQuery(WIDE);
  const picker = useVersionPicker();

  // Keep the compact channel list as the default on phones and TV remotes.
  const shownView: LiveView =
    requestedView === 'guide' || requestedView === 'list'
      ? requestedView
      : (lastView() ?? (!wide || tvLayout() ? 'list' : 'guide'));
  // Without a guide every row would be empty. A guide catalog marks the view, and
  // programmes from channels' own metas show on the lineup's first page.
  const viewHasGuide =
    (view.data as { aiostreams?: { guide?: boolean } } | null | undefined)
      ?.aiostreams?.guide === true;
  const lineupStart = useChannelPages(ALL, {
    enabled: !!view.data && !viewHasGuide && group !== ALL,
  });
  const hasGuide =
    viewHasGuide ||
    !!(group === ALL ? pages : lineupStart).data?.pages[0]?.Items?.some(
      (c) => c.CurrentProgram
    );
  const guide = shownView === 'guide' && hasGuide;
  const guideRange = useGuideRange().data;
  const reminders = useReminders();
  const reminded = React.useMemo(
    () => new Set(reminders.list.map((r) => r.id)),
    [reminders.list]
  );
  const [dayOffset, setDayOffset] = React.useState(0);
  const today = localDay(now);
  const dayStart = localDay(today, dayOffset);
  const [at, setAt] = React.useState(now);

  const [active, setActive] = React.useState(0);
  // The guide and the list move the keys themselves, and the page follows
  // once they rest, so a press redraws only them.
  const following = React.useRef<ReturnType<typeof setTimeout>>(undefined);
  React.useEffect(() => () => clearTimeout(following.current), []);
  // The page puts the keys somewhere on opening, on a typed number and on
  // another day; a view opens where the page last followed them to.
  const [jumps, setJumps] = React.useState(0);
  const place = (row: number, time = at) => {
    clearTimeout(following.current);
    setActive(row);
    setAt(time);
    setJumps((n) => n + 1);
  };
  // eslint-disable-next-line react-hooks/exhaustive-deps -- only a jump or another view moves the keys
  const focusFrom = React.useMemo(() => ({ row: active, at }), [jumps, guide]);
  const previousDay = React.useRef(today);
  React.useEffect(() => {
    if (previousDay.current === today) return;
    previousDay.current = today;
    // When the local date changes, keep the focus inside the new query window.
    place(active, new Date(now).setDate(new Date(now).getDate() + dayOffset));
  });
  const follow = (row: number, time = at) => {
    rememberChannel(channels[row]?.Id);
    clearTimeout(following.current);
    if (guide && !wide) {
      setActive(row);
      setAt(time);
      return;
    }
    following.current = setTimeout(() => {
      setActive(row);
      setAt(time);
    }, DETAILS_DELAY_MS);
  };

  /** The channel's index, loading on to it with `pages` left to read. */
  const indexOf = async (match: (c: BaseItemDto) => boolean, pages = 0) => {
    let list = channels;
    let more = hasNextPage;
    let index = list.findIndex(match);
    for (let page = 0; index < 0 && more && page < pages; page++) {
      const next = await fetchNextPage();
      list = next.data?.pages.flatMap((p) => p.Items ?? []) ?? list;
      more = next.hasNextPage;
      index = list.findIndex(match);
    }
    return index;
  };
  // A page kept for Back can be another Live TV.
  const root = React.useRef<HTMLDivElement>(null);
  const find = (selector: string) =>
    root.current?.querySelector<HTMLElement>(selector) ?? null;
  const channelsBox = () => find('[data-ui=guide], [data-ui=channel-list]');
  const focusChannels = () => {
    const grid = channelsBox();
    if (grid) focusOn(grid);
  };
  // Back from the player, the page opens on the channel it was left on, loading
  // on to it; another group looks among what it has, unless a number sent it there.
  const placed = React.useRef<string | null>(null);
  const seeking = React.useRef(false);
  React.useEffect(() => {
    if (!pages.data || placed.current === group) return;
    const far = placed.current === null || seeking.current;
    const typed = seeking.current;
    placed.current = group;
    seeking.current = false;
    const id = lastChannelId() ?? playingId;
    void indexOf((c) => c.Id === id, id && far ? NUMBER_PAGES : 0).then(
      (index) => {
        place(Math.max(0, index));
        if (typed) focusChannels();
      }
    );
    // eslint-disable-next-line react-hooks/exhaustive-deps -- once per group
  }, [pages.data, group]);

  const { schedules, onRange, range } = useRowSchedules(channels, {
    ...(guide && { from: dayStart, to: localDay(dayStart, 1) }),
    pinned: active,
  });
  React.useEffect(() => {
    if (
      hasNextPage &&
      !isFetchingNextPage &&
      Math.max(range.last, active) >= channels.length - BATCH
    )
      void fetchNextPage();
  }, [
    range.last,
    active,
    channels.length,
    hasNextPage,
    isFetchingNextPage,
    fetchNextPage,
  ]);

  const shown = channels[active] as BaseItemDto | undefined;
  const shownProgrammes = shown ? schedules.get(shown.Id!) : undefined;

  const play = (channel: BaseItemDto) => {
    const sourceId = resolvePlaybackSourceId(
      channel.Id,
      lastVersions.get(channel.Id!)?.id ?? ''
    );
    if (canPreview() && (!guide || wide))
      playDocked({
        itemId: channel.Id!,
        sourceId,
        startMs: 0,
      });
    else picker.play(channel);
  };
  const watch = (channel: BaseItemDto) => {
    if (docked && playingId === channel.Id) expandPlayback();
    else play(channel);
  };
  // The guide and the list keep their keys, so they hand Up on themselves.
  const leaveUp = () => {
    const target =
      find('[data-ui=programme-details] button') ??
      find('[data-ui=filter-bar] [aria-checked=true]') ??
      find('[data-ui=filter-bar] button') ??
      find('[data-ui=title-picker]');
    if (target) focusOn(target);
    else move('up');
  };
  // A remote's digits go to the channel with that number, loading on to it.
  // Numbers run through the whole lineup, so one outside the group opens All
  // channels on it.
  const byNumber = useChannelByNumber();
  const goToNumber = async (number: string) => {
    const index = await indexOf(
      (c) => c.ChannelNumber === number,
      NUMBER_PAGES
    );
    if (index >= 0) {
      rememberChannel(channels[index]?.Id);
      place(index);
      focusChannels();
      return true;
    }
    if (group === ALL) return false;
    const channel = await byNumber(number);
    if (!channel) return false;
    rememberChannel(channel.Id);
    seeking.current = true;
    chooseGroup(ALL);
    return true;
  };
  const numbers = useNumberEntry(goToNumber, (text) => toast(text));
  useAction('player.jump', (digit) => {
    if (hub || isTextField(document.activeElement)) return false;
    numbers.type(digit);
  });
  // The guide and the list keep their keys from the actions, digits with them.
  const onDigit = (e: React.KeyboardEvent) => {
    const keyed = (e.target as Element).closest('[role=grid], [role=listbox]');
    if (!keyed || !/^[0-9]$/.test(e.key)) return;
    e.preventDefault();
    numbers.type(e.key);
  };
  const fromStart = (programme: BaseItemDto) => {
    const sourceId = resolvePlaybackSourceId(programme.Id);
    if (canPreview() && (!guide || wide))
      playDocked({ itemId: programme.Id!, sourceId, startMs: 0 });
    else picker.play(programme);
  };
  const remind = (programme: BaseItemDto) => {
    const time = (programme.StartDate && airTime(programme.StartDate)) ?? '';
    if (reminders.toggle(programme))
      toast.success(t`You'll be reminded at ${time}`);
    else toast(t`Reminder removed`);
  };
  // One on now plays its channel, an earlier one from its start where the
  // channel keeps it, and a later one sets a reminder.
  const playFromGuide = (channel: BaseItemDto, programme?: BaseItemDto) => {
    if (!programme || (startOf(programme) <= now && now < endOf(programme)))
      watch(channel);
    else if (startOf(programme) > now) remind(programme);
    else if (caughtUp(programme)) fromStart(programme);
  };

  if (view.isError)
    return (
      <PageMessage>
        <LuffyError title={t`Could not load Live TV`} />
      </PageMessage>
    );
  if (!view.isLoading && !view.data)
    return (
      <IptvSetup busy={view.isFetching} refresh={() => void view.refetch()} />
    );

  if (sourcesOpen && hasNativeIptv())
    return (
      <div className={PAGE} data-ui="live-sources">
        <NativeSourcesPanel
          onBack={() => {
            setSourcesOpen(false);
            requestAnimationFrame(focusChannels);
          }}
          onSynced={() => void view.refetch()}
        />
      </div>
    );

  if (hub)
    return (
      <div className={PAGE} data-ui="live-sports">
        <React.Suspense
          fallback={
            <BarButton onClick={() => setHub(null)}>{t`Live TV`}</BarButton>
          }
        >
          <SportsHub
            initial={hub}
            exit={() => {
              setHub(null);
              place(active, at);
              requestAnimationFrame(focusChannels);
            }}
            play={(channel) => {
              rememberChannel(channel.Id);
              picker.play(channel);
            }}
          />
        </React.Suspense>
      </div>
    );

  const loading = pages.isLoading || view.isLoading;
  const days = dayOffsets(today, guideRange).map((offset) => ({
    value: offset,
    label: dayName(
      offset,
      new Date(today).setDate(new Date(today).getDate() + offset)
    ),
  }));
  const option = (g: { id: string; name: string }) => ({
    value: g.id,
    label: g.name,
  });
  const addonGroups = groups.filter((g) => !OWN_GROUPS.has(g.id));
  const groupSections: MenuSection<string>[] = [
    { options: groups.filter((g) => OWN_GROUPS.has(g.id)).map(option) },
    ...(addonGroups.length
      ? [{ title: t`Groups`, options: addonGroups.map(option) }]
      : []),
  ];
  const groupName = groups.find((g) => g.id === group)?.name;
  const chooseGroup = (next: string) => {
    rememberGroup(next);
    navigate(to.live({ group: next, view: requestedView }), {
      replace: true,
    });
  };
  const empty = !loading && !channels.length && (
    <p className="p-4 text-[--muted]">
      <Trans>No channels in this group.</Trans>
    </p>
  );
  const numberShown = numbers.typed && (
    <NumberEntry typed={numbers.typed} className="fixed z-50" />
  );
  // Another day opens at the same time of day.
  const nowOn = (offset: number) =>
    new Date(now).setDate(new Date(now).getDate() + offset);
  const viewSwitch = hasGuide && (
    <PillTabs
      pick="press"
      name="live-view"
      options={[
        { value: 'guide' as const, label: t`Guide` },
        { value: 'list' as const, label: t`Channels` },
      ]}
      value={shownView}
      onChange={(next) => {
        const playingRow = channels.findIndex((c) => c.Id === playingId);
        if (playingRow >= 0) place(playingRow, nowOn(dayOffset));
        rememberView(next);
        navigate(to.live({ group: requested, view: next }), {
          replace: true,
        });
      }}
    />
  );
  const header = (
    <PageHeader
      title={
        groups.length > 1 ? (
          <TitlePicker
            title={groupName ?? t`Live TV`}
            label={t`Group`}
            sections={groupSections}
            value={group}
            onChange={chooseGroup}
          />
        ) : (
          t`Live TV`
        )
      }
      beside={
        groupName && (
          <span className="text-[--muted]">
            <Trans>Live TV</Trans>
          </span>
        )
      }
      bar={
        <>
          {viewSwitch}
          {guide && (
            <BarButton
              aria-label={t`Jump to now`}
              onClick={() => {
                setDayOffset(0);
                place(active, now);
                focusChannels();
              }}
            >
              <span className="size-2 rounded-full bg-red-500" aria-hidden />
              <Trans>Now</Trans>
            </BarButton>
          )}
          {guide && (
            <FilterChip
              name="day"
              label={t`Day`}
              bare
              sections={[{ options: days }]}
              value={dayOffset}
              onChange={(offset) => {
                setDayOffset(offset);
                place(active, nowOn(offset));
              }}
            />
          )}
          <BarButton
            onClick={() => setHub('scores')}
          >{t`Match scores`}</BarButton>
          <BarButton onClick={() => setHub('choose')}>{t`Multiview`}</BarButton>
          {hasNativeIptv() && (
            <BarButton
              onClick={() => setSourcesOpen(true)}
            >{t`IPTV sources`}</BarButton>
          )}
        </>
      }
    />
  );

  if (guide) {
    const programme = programmeAt(shownProgrammes, at);
    return (
      <div
        ref={root}
        data-ui="live-tv"
        data-view="guide"
        className={cn(
          PAGE,
          !wide &&
            'gap-2 [&_[data-ui=page-header]]:gap-1 [&_[data-ui=page-title]]:text-xl [@media(max-height:30rem)]:pt-1'
        )}
        onKeyDown={onDigit}
      >
        {numberShown}
        {!wide ? (
          <>
            {header}
            {shown && (
              <div
                data-ui="programme-details"
                className="flex min-w-0 items-center gap-3 rounded-xl bg-white/5 px-3 py-2"
              >
                <div className="min-w-0 flex-1" aria-live="polite">
                  <p className="truncate text-xs text-[--muted]">
                    {shown.Name}{' '}
                    {programme?.StartDate && airTime(programme.StartDate)}
                  </p>
                  <p className="truncate font-semibold">
                    {programme?.Name ?? t`No programme information`}
                  </p>
                </div>
                {!programme ||
                (startOf(programme) <= now && now < endOf(programme)) ? (
                  <BarButton onClick={() => watch(shown)}>
                    {docked && playingId === shown.Id
                      ? t`Full screen`
                      : t`Watch`}
                  </BarButton>
                ) : startOf(programme) > now ? (
                  <BarButton
                    aria-pressed={reminders.has(programme.Id)}
                    onClick={() => remind(programme)}
                  >
                    {reminders.has(programme.Id)
                      ? t`Reminder set`
                      : t`Remind me`}
                  </BarButton>
                ) : caughtUp(programme) ? (
                  <BarButton
                    onClick={() => fromStart(programme)}
                  >{t`Play`}</BarButton>
                ) : null}
              </div>
            )}
          </>
        ) : (
          <div
            data-ui="live-top"
            // Never less than the header and a programme's details with their buttons take.
            className="flex h-[clamp(16rem,39%,22rem)] flex-none gap-5"
          >
            <div className="flex min-w-0 flex-1 flex-col gap-3">
              {header}
              {shown && (
                <ProgrammeDetails
                  className="min-h-0 flex-1"
                  channel={shown}
                  programme={programme}
                  now={now}
                  playing={docked && playingId === shown.Id}
                  onWatch={() => watch(shown)}
                  onFromStart={() => programme && fromStart(programme)}
                  reminded={reminders.has(programme?.Id)}
                  onRemind={() => programme && remind(programme)}
                />
              )}
            </div>
            <Preview
              channel={shown}
              programme={programme}
              playing={docked}
              onPress={() =>
                docked ? expandPlayback() : shown && watch(shown)
              }
              className="h-full w-auto max-w-[44%] flex-none self-center"
            />
          </div>
        )}
        {loading ? (
          <GuidePlaceholder className="min-h-0 flex-1" />
        ) : (
          empty || (
            <div data-nav-start className="flex min-h-0 flex-1 flex-col">
              <Guide
                compact={!wide}
                className="min-h-0 flex-1"
                channels={channels}
                total={Math.max(total, channels.length)}
                schedules={schedules}
                dayStart={dayStart}
                now={now}
                placed={focusFrom}
                playingId={playingId}
                onFocus={(next) => follow(next.row, next.at)}
                onPlay={playFromGuide}
                onRange={onRange}
                onLeaveUp={leaveUp}
                reminded={reminded}
              />
            </div>
          )
        )}
      </div>
    );
  }

  const list = loading ? (
    <div className="space-y-2 p-1">
      {Array.from({ length: 8 }, (_, i) => (
        <Skeleton key={i} className="h-[68px] w-full rounded-xl" />
      ))}
    </div>
  ) : (
    empty || (
      <ChannelList
        className="min-h-0 flex-1"
        channels={channels}
        total={Math.max(total, channels.length)}
        schedules={schedules}
        now={now}
        placed={focusFrom}
        playingId={playingId}
        onActive={follow}
        onLeaveUp={leaveUp}
        onPlay={watch}
        onRange={onRange}
      />
    )
  );

  const guideWarning =
    hasNativeIptv() && !hasGuide
      ? nativeSources.data?.find((s) => s.enabled && s.lastError)?.lastError
      : null;

  return (
    <div
      ref={root}
      data-ui="live-tv"
      data-view="list"
      className={PAGE}
      onKeyDown={onDigit}
    >
      {numberShown}
      {header}
      {guideWarning && (
        <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-amber-400/25 bg-amber-500/10 px-3.5 py-2 text-xs text-amber-200">
          <span className="min-w-0 flex-1">{guideWarning}</span>
          <BarButton onClick={() => setSourcesOpen(true)}>
            {t`IPTV sources`}
          </BarButton>
        </div>
      )}
      {!wide && docked && (
        <Preview playing onPress={expandPlayback} className="flex-none" />
      )}
      <div className="flex min-h-0 flex-1 gap-8">
        <div
          data-nav-start
          className="flex min-h-0 min-w-0 flex-1 flex-col lg:max-w-md xl:max-w-xl"
        >
          {list}
        </div>
        {wide && (
          <aside
            data-ui="live-side"
            className="flex min-h-0 min-w-0 flex-1 flex-col gap-5"
          >
            <Preview
              channel={shown}
              programme={
                shownProgrammes ? airingAt(shownProgrammes, now) : undefined
              }
              playing={docked}
              onPress={() =>
                docked ? expandPlayback() : shown && watch(shown)
              }
              // A short window keeps room for the programme under it.
              className="w-[min(100%,64dvh)] flex-none"
            />
            {shown && (
              <ChannelDetails
                channel={shown}
                programmes={shownProgrammes}
                now={now}
                playing={docked && playingId === shown.Id}
                onWatch={() => watch(shown)}
              />
            )}
          </aside>
        )}
      </div>
    </div>
  );
}
