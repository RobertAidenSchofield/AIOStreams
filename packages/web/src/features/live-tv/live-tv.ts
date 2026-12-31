import { t } from '@lingui/core/macro';
import React from 'react';
import {
  keepPreviousData,
  useInfiniteQuery,
  useQueries,
  useQuery,
} from '@tanstack/react-query';
import { useSession } from '@/lib/jellyfin/session';
import { useGenres, useKey, useLiveTvView } from '@/lib/jellyfin/queries';
import { storage, storedMap } from '@/lib/storage';
import type { BaseItemDto, BaseItemDtoQueryResult } from '@/lib/jellyfin/types';
import { createLive, useLive } from '@/lib/live-value';
import { settings, useSetting } from '@/lib/settings';
import { nativeGroups } from '@/lib/iptv/native';
import {
  CATALOG_ALL,
  CATALOG_FAVOURITES,
  CATALOG_RECENT,
  hasRemoteLiveTvView,
} from '@/lib/live-tv/catalog';
import { useLiveTvCatalog } from '@/lib/live-tv/adapters';

/** Groups of the app's own, before the server's. */
export const FAVOURITES = CATALOG_FAVOURITES;
export const RECENT = CATALOG_RECENT;
export const ALL = CATALOG_ALL;

export interface ChannelGroup {
  id: string;
  name: string;
}

const CHANNEL_PAGE = 100;
const RECENT_MAX = 30;

/** The server has channels, and the user keeps them in the navigation or, with `home`, on home too. */
export function useLiveTvShown(home = false): boolean {
  const view = useLiveTvView();
  const [place] = useSetting(settings.interface.liveTv);
  return !!view.data && (place === 'home' || (!home && place === 'nav'));
}

/** Channels played on this device, newest first, by user. */
const recents = storedMap<string[]>('aiostreams-web-recent-channels', 20);

export function noteChannelPlayed(userId: string, channelId: string): void {
  const list = recents.get(userId) ?? [];
  recents.set(
    userId,
    [channelId, ...list.filter((id) => id !== channelId)].slice(0, RECENT_MAX)
  );
}

export const recentChannels = (userId: string): string[] =>
  recents.get(userId) ?? [];

/** The channels the live page lists, which the player steps through. */
const lineup = createLive<BaseItemDto[]>([]);

export const setLineup = lineup.set;

export const useLineup = () => useLive(lineup);

/** A later programme to be told about as it starts. */
export interface Reminder {
  id: string;
  title: string;
  start: number;
  channelId: string;
  channelName: string;
}

/** Reminders on this device, by user. */
const reminders = storedMap<Reminder[]>('aiostreams-web-live-reminders', 20);
const remindersVersion = createLive(0);

export const remindersOf = (userId: string): Reminder[] =>
  reminders.get(userId) ?? [];

export function setReminders(userId: string, list: Reminder[]): void {
  reminders.set(userId, list.length ? list : undefined);
  remindersVersion.set(remindersVersion.get() + 1);
}

export function useReminders() {
  const { user } = useSession();
  const userId = user.Id!;
  const version = useLive(remindersVersion);
  // eslint-disable-next-line react-hooks/exhaustive-deps -- read again on each change
  const list = React.useMemo(() => remindersOf(userId), [userId, version]);
  return {
    list,
    has: (programmeId: string | undefined) =>
      !!programmeId && list.some((r) => r.id === programmeId),
    /** True when it now has one. */
    toggle(programme: BaseItemDto): boolean {
      const current = remindersOf(userId);
      if (current.some((r) => r.id === programme.Id)) {
        setReminders(
          userId,
          current.filter((r) => r.id !== programme.Id)
        );
        return false;
      }
      setReminders(userId, [
        ...current,
        {
          id: programme.Id!,
          title: programme.Name ?? '',
          start: startOf(programme),
          channelId: programme.ChannelId!,
          channelName: programme.ChannelName ?? '',
        },
      ]);
      return true;
    },
  };
}

/** The channel last moved to, played or zapped to, which the live page opens on again. */
let lastChannel: string | null = null;

export const lastChannelId = () => lastChannel;

export function rememberChannel(id: string | null | undefined): void {
  if (id) lastChannel = id;
}

const GROUP_KEY = 'aiostreams-web-live-group';

export const lastGroup = (): string => storage.get<string>(GROUP_KEY) ?? ALL;

export function rememberGroup(id: string): void {
  storage.set(GROUP_KEY, id);
}

export type LiveView = 'list' | 'guide';
const VIEW_KEY = 'aiostreams-web-live-view';

export const lastView = (): LiveView | null => storage.get<LiveView>(VIEW_KEY);

export function rememberView(view: LiveView): void {
  storage.set(VIEW_KEY, view);
}

export function useChannelGroups(): {
  groups: ChannelGroup[];
  isLoading: boolean;
} {
  const { profileKey, nativeEnabled } = useLiveTvCatalog();
  const view = useLiveTvView();
  const serverHasView = hasRemoteLiveTvView(view.data);
  // Elsewhere the view's genres are its programmes', which channels aren't listed by.
  const grouped =
    serverHasView &&
    (view.data as { aiostreams?: { groups?: boolean } } | null | undefined)
      ?.aiostreams?.groups === true;
  const genres = useGenres(grouped ? (view.data?.Id ?? '') : '');
  const localGroups = useQuery({
    queryKey: ['native-iptv', profileKey, 'groups'],
    queryFn: () => nativeGroups(profileKey),
    enabled: nativeEnabled,
    staleTime: 2 * 60_000,
  });
  const favourites = useChannelPages(FAVOURITES, { pageSize: 1 });
  const hasFavourites = !!favourites.data?.pages[0]?.TotalRecordCount;
  const recent = useChannelPages(RECENT);
  const hasRecents = !!recent.data?.pages[0]?.Items?.length;
  const groups = React.useMemo(
    () => [
      ...(hasFavourites ? [{ id: FAVOURITES, name: t`Favourites` }] : []),
      ...(hasRecents ? [{ id: RECENT, name: t`Recent` }] : []),
      { id: ALL, name: t`All channels` },
      ...(localGroups.data ?? []).map((g) => ({
        id: g.id,
        name: g.name,
      })),
      ...((grouped && genres.data?.Items) || []).map((g) => ({
        id: g.Id!,
        name: g.Name ?? '',
      })),
    ],
    [hasFavourites, hasRecents, localGroups.data, grouped, genres.data]
  );
  return {
    groups,
    isLoading:
      view.isLoading ||
      genres.isLoading ||
      (nativeEnabled && localGroups.isLoading) ||
      recent.isLoading,
  };
}

export function useChannelPages(
  group: string,
  opts: { pageSize?: number; enabled?: boolean; query?: string } = {}
) {
  const { user } = useSession();
  const { catalog, nativeEnabled } = useLiveTvCatalog();
  const view = useLiveTvView();
  const hasServerChannels = hasRemoteLiveTvView(view.data);
  const pageSize = opts.pageSize ?? CHANNEL_PAGE;
  const recent = group === RECENT ? recentChannels(user.Id!) : null;
  const search = opts.query?.trim() || undefined;
  return useInfiniteQuery({
    queryKey: [
      ...useKey(),
      'live-channels',
      group,
      pageSize,
      search,
      recent?.join(),
      nativeEnabled ? 'native' : 'srv',
      hasServerChannels ? 'with-srv' : 'no-srv',
    ],
    initialPageParam: 0,
    queryFn: ({ pageParam, signal }) =>
      catalog.loadChannelPage({
        group,
        offset: pageParam,
        limit: pageSize,
        query: search,
        recentIds: recent ?? undefined,
        hasServerChannels,
        signal,
      }),
    getNextPageParam: (last, pages) => {
      const loaded = pages.reduce((n, p) => n + (p.Items?.length ?? 0), 0);
      return last.Items?.length && loaded < (last.TotalRecordCount ?? 0)
        ? loaded
        : undefined;
    },
    enabled: opts.enabled ?? true,
    staleTime: 5 * 60_000,
  });
}

/** Finds a channel by its number in the whole lineup, which a group shows only part of. */
export function useChannelByNumber() {
  const { catalog } = useLiveTvCatalog();
  return React.useCallback(
    (number: string) => catalog.findChannelByNumber(number),
    [catalog]
  );
}

/** Plays from its start, as its channel keeps it. */
export const caughtUp = (p: BaseItemDto | undefined) =>
  !!(p as { aiostreams?: { catchup?: boolean } } | undefined)?.aiostreams
    ?.catchup;

/** The days the guide covers (merging native device EPG and server guide). */
export function useGuideRange() {
  const { catalog, nativeEnabled } = useLiveTvCatalog();
  const view = useLiveTvView();
  const hasServer = hasRemoteLiveTvView(view.data);
  return useQuery({
    queryKey: [...useKey(), 'live-guide-range', nativeEnabled, hasServer],
    queryFn: () => catalog.loadGuideRange(hasServer),
    staleTime: 60 * 60_000,
  });
}

export const startOf = (p: BaseItemDto) => Date.parse(p.StartDate ?? '');
export const endOf = (p: BaseItemDto) => Date.parse(p.EndDate ?? '');

export function airedShare(p: BaseItemDto, now: number): number {
  const start = startOf(p);
  const length = endOf(p) - start;
  return length > 0 ? Math.min(1, Math.max(0, (now - start) / length)) : 0;
}

export const airingAt = (programmes: BaseItemDto[], at: number) =>
  programmes.find((p) => startOf(p) <= at && at < endOf(p));

const SCHEDULE_AHEAD_MS = 6 * 3_600_000;
/** Windows start on the half hour, so one asked for a little later is the same. */
const WINDOW_STEP_MS = 30 * 60_000;

/**
 * Programmes by channel, from now unless a window is given; a batch two lists
 * share is asked for once.
 */
export function useSchedules(
  batches: string[][],
  opts: { from?: number; to?: number; enabled?: boolean } = {}
): Map<string, BaseItemDto[]> {
  const { catalog } = useLiveTvCatalog();
  const key = useKey();
  const from =
    opts.from ?? Math.floor(Date.now() / WINDOW_STEP_MS) * WINDOW_STEP_MS;
  const to = opts.to ?? from + SCHEDULE_AHEAD_MS;
  return useQueries({
    queries: batches.map((ids) => ({
      queryKey: [...key, 'live-schedules', ids.join(), from, to],
      queryFn: () => catalog.loadSchedules(ids, from, to),
      enabled: (opts.enabled ?? true) && ids.length > 0,
      placeholderData: keepPreviousData,
      staleTime: 10 * 60_000,
    })),
    combine: mergeSchedules,
  });
}

function mergeSchedules(
  results: { data?: BaseItemDtoQueryResult }[]
): Map<string, BaseItemDto[]> {
  const byChannel = new Map<string, BaseItemDto[]>();
  for (const { data } of results)
    for (const p of data?.Items ?? []) {
      if (!p.ChannelId) continue;
      const list = byChannel.get(p.ChannelId) ?? [];
      list.push(p);
      byChannel.set(p.ChannelId, list);
    }
  return byChannel;
}

export function useNow(stepMs = 30_000, enabled = true): number {
  const [now, setNow] = React.useState(Date.now);
  React.useEffect(() => {
    if (!enabled) return;
    setNow(Date.now());
    let timer = 0;
    const tick = () => {
      setNow(Date.now());
      timer = window.setTimeout(tick, stepMs - (Date.now() % stepMs));
    };
    timer = window.setTimeout(tick, stepMs - (Date.now() % stepMs));
    return () => window.clearTimeout(timer);
  }, [stepMs, enabled]);
  return now;
}
