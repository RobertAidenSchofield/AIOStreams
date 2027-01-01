import type {
  BaseItemDto,
  BaseItemDtoQueryResult,
  PlaybackInfoResponse,
} from '../jellyfin/types';

/** Special Live TV group identifiers shared across the catalog and UI. */
export const CATALOG_FAVOURITES = 'favourites';
export const CATALOG_RECENT = 'recent';
export const CATALOG_ALL = 'all';

const LOCAL_ID_PREFIX = 'local-iptv:';
const LOCAL_GROUP_PREFIX = 'local-iptv:grp:';
const LOCAL_VIEW_SENTINEL = 'local-iptv-view';

export interface GuideInfoSnapshot {
  startMs: number;
  endMs: number;
  hasGuide: boolean;
  totalChannels: number;
  sourceCount: number;
}

export interface NativeGroupSummary {
  id: string;
  name: string;
  count: number;
}

export interface ServerLiveTvAdapter {
  getChannels(params: {
    includeCurrentProgram?: boolean;
    startIndex: number;
    limit: number;
    isFavorite?: boolean;
    genreId?: string;
    signal?: AbortSignal;
  }): Promise<BaseItemDtoQueryResult>;
  getItemsByIds(
    ids: string[],
    signal?: AbortSignal
  ): Promise<BaseItemDtoQueryResult>;
  findChannelByNumber(number: string): Promise<BaseItemDto | undefined>;
  getGuideInfo(): Promise<{ StartDate?: string; EndDate?: string } | null>;
  getPrograms(
    channelIds: string[],
    fromMs: number,
    toMs: number
  ): Promise<BaseItemDtoQueryResult>;
  getItem(itemId: string, signal?: AbortSignal): Promise<BaseItemDto>;
  setFavorite(itemId: string, favorite: boolean): Promise<unknown>;
}

export interface NativeLiveTvAdapter {
  guideInfo(): Promise<GuideInfoSnapshot>;
  groups(): Promise<NativeGroupSummary[]>;
  channels(params: {
    includeCurrentProgram?: boolean;
    group?: string;
    favorites?: boolean;
    query?: string;
    offset?: number;
    limit?: number;
    ids?: string[];
  }): Promise<BaseItemDtoQueryResult>;
  channelByNumber(number: string): Promise<BaseItemDto | undefined>;
  programs(
    channelIds: string[],
    fromMs: number,
    toMs: number
  ): Promise<BaseItemDtoQueryResult>;
  item(id: string): Promise<BaseItemDto>;
  playbackInfo(id: string): Promise<PlaybackInfoResponse>;
  toggleFavorite(id: string): Promise<{ favorite: boolean }>;
}

export interface ChannelPageRequest {
  includeCurrentProgram?: boolean;
  serverTotal?: number;
  group: string;
  offset: number;
  limit: number;
  query?: string;
  recentIds?: string[];
  hasServerChannels: boolean;
  signal?: AbortSignal;
}

/** True when an item id belongs to an on-device Native IPTV Source. */
export const isNativeItemId = (id: string | undefined | null): boolean =>
  typeof id === 'string' && id.startsWith(LOCAL_ID_PREFIX);

/** True when a channel group belongs to an on-device Native IPTV Source. */
export const isNativeGroupId = (id: string | undefined | null): boolean =>
  typeof id === 'string' && id.startsWith(LOCAL_GROUP_PREFIX);

/** True when a merged Live TV view includes a remote server Live TV library. */
export const hasRemoteLiveTvView = (
  view: BaseItemDto | null | undefined
): boolean => !!view && view.Id !== LOCAL_VIEW_SENTINEL;

/**
 * Resolves the source identity for a Playback Target so native channels and
 * catch-up programmes start immediately without an extra listing round-trip.
 */
export function resolvePlaybackSourceId(
  itemId: string | undefined | null,
  fallbackSourceId = ''
): string {
  if (isNativeItemId(itemId)) return `local-iptv-src-${itemId}`;
  return fallbackSourceId;
}

/**
 * Merges a remote server Live TV view with on-device native guide metadata so
 * callers never synthesize or inspect view sentinels directly.
 */
export function mergeLiveTvView(
  serverView: BaseItemDto | null | undefined,
  nativeGuide: GuideInfoSnapshot | null | undefined
): BaseItemDto | null {
  const srv = serverView ?? null;
  if (!nativeGuide || nativeGuide.totalChannels <= 0) return srv;
  if (!srv) {
    return {
      Id: LOCAL_VIEW_SENTINEL,
      Name: 'Live TV',
      CollectionType: 'livetv',
      aiostreams: {
        guide: nativeGuide.hasGuide,
        groups: true,
        localIptv: true,
      },
    } as BaseItemDto;
  }
  const srvExt = (srv as { aiostreams?: { guide?: boolean; groups?: boolean } })
    .aiostreams;
  return {
    ...srv,
    aiostreams: {
      ...srvExt,
      guide: srvExt?.guide === true || nativeGuide.hasGuide,
      groups: true,
      localIptv: true,
    },
  } as BaseItemDto;
}

function isUsableChannel(item: BaseItemDto | undefined): item is BaseItemDto {
  if (!item?.Id || item.Type !== 'TvChannel') return false;
  const ext = item as { aiostreams?: { unavailable?: boolean } };
  return !ext.aiostreams?.unavailable;
}

export interface LiveTvCatalog {
  loadChannelPage(
    req: ChannelPageRequest
  ): Promise<BaseItemDtoQueryResult & { serverTotal?: number }>;
  findChannelByNumber(number: string): Promise<BaseItemDto | undefined>;
  loadGuideRange(
    hasServerChannels: boolean
  ): Promise<{ from: number; to: number }>;
  loadSchedules(
    channelIds: string[],
    fromMs: number,
    toMs: number
  ): Promise<BaseItemDtoQueryResult>;
  loadItem(itemId: string, signal?: AbortSignal): Promise<BaseItemDto>;
  loadPlaybackInfo(
    itemId: string,
    serverFetcher: () => Promise<PlaybackInfoResponse>
  ): Promise<PlaybackInfoResponse>;
  setFavorite(
    itemId: string,
    favorite: boolean
  ): Promise<{ native: boolean; result: unknown }>;
}

/**
 * Deep Live TV Catalog module hiding native-vs-server partitioning, pagination
 * splicing, guide window merging, and playback-target resolution behind one seam.
 */
export function createLiveTvCatalog(deps: {
  server: ServerLiveTvAdapter;
  native: NativeLiveTvAdapter | null;
}): LiveTvCatalog {
  const { server, native } = deps;

  return {
    async loadChannelPage(req) {
      const {
        group,
        offset,
        limit,
        query,
        recentIds,
        hasServerChannels,
        signal,
      } = req;

      if (group === CATALOG_RECENT) {
        const wanted = recentIds ?? [];
        if (!wanted.length) return { Items: [], TotalRecordCount: 0 };
        const localIds = wanted.filter(isNativeItemId);
        const serverIds = wanted.filter((id) => !isNativeItemId(id));
        const [localFound, serverFound] = await Promise.all([
          localIds.length && native
            ? native.channels({ ids: localIds })
            : Promise.resolve<BaseItemDtoQueryResult>({ Items: [] }),
          serverIds.length && hasServerChannels
            ? server.getItemsByIds(serverIds, signal)
            : Promise.resolve<BaseItemDtoQueryResult>({ Items: [] }),
        ]);
        const byId = new Map<string, BaseItemDto>();
        for (const item of [
          ...(localFound.Items ?? []),
          ...(serverFound.Items ?? []),
        ]) {
          if (isUsableChannel(item)) byId.set(item.Id!, item);
        }
        const items = wanted
          .map((id) => byId.get(id))
          .filter((c): c is BaseItemDto => !!c);
        return { Items: items, TotalRecordCount: items.length };
      }

      if (isNativeGroupId(group)) {
        if (!native) return { Items: [], TotalRecordCount: 0 };
        return native.channels({
          group,
          query,
          offset,
          limit,
          includeCurrentProgram: req.includeCurrentProgram,
        });
      }

      const fetchServer = (startIndex: number, take: number) =>
        server.getChannels({
          includeCurrentProgram: req.includeCurrentProgram,
          startIndex,
          limit: take,
          isFavorite: group === CATALOG_FAVOURITES || undefined,
          genreId:
            group === CATALOG_FAVOURITES || group === CATALOG_ALL
              ? undefined
              : group,
          signal,
        });

      if (native && (group === CATALOG_ALL || group === CATALOG_FAVOURITES)) {
        const local = await native.channels({
          includeCurrentProgram: req.includeCurrentProgram,
          favorites: group === CATALOG_FAVOURITES,
          query,
          offset,
          limit,
        });
        const localItems = local.Items ?? [];
        const localTotal = local.TotalRecordCount ?? localItems.length;
        if (!hasServerChannels) {
          return { Items: localItems, TotalRecordCount: localTotal };
        }
        if (localItems.length >= limit) {
          // Carry only successful counts within this scan. Retry failed probes on the next page.
          const serverTotal =
            (offset > 0 ? req.serverTotal : undefined) ??
            (await fetchServer(0, 1).catch(() => undefined))
              ?.TotalRecordCount ??
            undefined;
          return {
            Items: localItems,
            TotalRecordCount: localTotal + (serverTotal ?? 0),
            serverTotal,
          };
        }
        const serverStart = Math.max(0, offset - localTotal);
        const serverNeed = limit - localItems.length;
        const srv = await fetchServer(serverStart, serverNeed).catch(() => ({
          Items: [],
          TotalRecordCount: 0,
        }));
        return {
          Items: [...localItems, ...(srv.Items ?? [])],
          TotalRecordCount: localTotal + (srv.TotalRecordCount ?? 0),
        };
      }

      if (!hasServerChannels) return { Items: [], TotalRecordCount: 0 };
      return fetchServer(offset, limit);
    },

    async findChannelByNumber(number) {
      if (native) {
        const local = await native
          .channelByNumber(number)
          .catch(() => undefined);
        if (local) return local;
      }
      return server.findChannelByNumber(number);
    },

    async loadGuideRange(hasServerChannels) {
      const [local, srv] = await Promise.all([
        native ? native.guideInfo().catch(() => null) : Promise.resolve(null),
        hasServerChannels
          ? server.getGuideInfo().catch(() => null)
          : Promise.resolve(null),
      ]);
      const starts = [
        local?.hasGuide ? local.startMs : NaN,
        srv?.StartDate ? Date.parse(srv.StartDate) : NaN,
      ].filter((n) => Number.isFinite(n));
      const ends = [
        local?.hasGuide ? local.endMs : NaN,
        srv?.EndDate ? Date.parse(srv.EndDate) : NaN,
      ].filter((n) => Number.isFinite(n));
      return {
        from: starts.length ? Math.min(...starts) : NaN,
        to: ends.length ? Math.max(...ends) : NaN,
      };
    },

    async loadSchedules(channelIds, fromMs, toMs) {
      if (!channelIds.length) return { Items: [], TotalRecordCount: 0 };
      const localIds = channelIds.filter(isNativeItemId);
      const serverIds = channelIds.filter((id) => !isNativeItemId(id));
      const requests: Promise<BaseItemDtoQueryResult>[] = [];
      if (localIds.length && native)
        requests.push(native.programs(localIds, fromMs, toMs));
      if (serverIds.length)
        requests.push(server.getPrograms(serverIds, fromMs, toMs));
      const results = await Promise.allSettled(requests);
      const items = results.flatMap((result) =>
        result.status === 'fulfilled' ? (result.value.Items ?? []) : []
      );
      // Keep usable listings in mixed batches. Let callers retry a failed empty window.
      const failure = results.find((result) => result.status === 'rejected');
      if (!items.length && failure) throw failure.reason;
      return { Items: items, TotalRecordCount: items.length };
    },

    async loadItem(itemId, signal) {
      if (isNativeItemId(itemId) && native) return native.item(itemId);
      return server.getItem(itemId, signal);
    },

    async loadPlaybackInfo(itemId, serverFetcher) {
      if (isNativeItemId(itemId) && native) return native.playbackInfo(itemId);
      return serverFetcher();
    },

    async setFavorite(itemId, favorite) {
      if (isNativeItemId(itemId) && native) {
        return { native: true, result: await native.toggleFavorite(itemId) };
      }
      return {
        native: false,
        result: await server.setFavorite(itemId, favorite),
      };
    },
  };
}
