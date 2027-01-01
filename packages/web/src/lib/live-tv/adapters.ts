import React from 'react';
import type { JellyfinClient } from '@/lib/jellyfin/client';
import { useSession } from '@/lib/jellyfin/session';
import type { BaseItemDto, BaseItemDtoQueryResult } from '@/lib/jellyfin/types';
import {
  hasNativeIptv,
  nativeChannelByNumber,
  nativeChannels,
  nativeGroups,
  nativeGuideInfo,
  nativeItem,
  nativePlaybackInfo,
  nativePrograms,
  nativeToggleFavorite,
  profileKeyOf,
} from '@/lib/iptv/native';
import {
  createLiveTvCatalog,
  type LiveTvCatalog,
  type NativeLiveTvAdapter,
  type ServerLiveTvAdapter,
} from './catalog';

export function createServerLiveTvAdapter(
  client: JellyfinClient,
  userId: string
): ServerLiveTvAdapter {
  return {
    getChannels: ({
      includeCurrentProgram = true,
      startIndex,
      limit,
      isFavorite,
      genreId,
      signal,
    }) =>
      client.get<BaseItemDtoQueryResult>(
        '/LiveTv/Channels',
        {
          userId,
          StartIndex: startIndex,
          Limit: limit,
          IsFavorite: isFavorite || undefined,
          GenreIds: genreId,
          AddCurrentProgram: includeCurrentProgram,
          EnableTotalRecordCount: true,
        },
        signal
      ),
    getItemsByIds: (ids, signal) =>
      client.get<BaseItemDtoQueryResult>(
        '/Items',
        { userId, Ids: ids.join(',') },
        signal
      ),
    async findChannelByNumber(number) {
      const found = await client.get<BaseItemDtoQueryResult>('/Items', {
        userId,
        SearchTerm: number,
        Recursive: true,
        IncludeItemTypes: 'TvChannel',
        Limit: 1,
      });
      return found.Items?.find((c) => c.ChannelNumber === number);
    },
    getGuideInfo: () =>
      client.get<{ StartDate?: string; EndDate?: string }>('/LiveTv/GuideInfo'),
    getPrograms: (channelIds, fromMs, toMs) =>
      client.post<BaseItemDtoQueryResult>('/LiveTv/Programs', {
        UserId: userId,
        ChannelIds: channelIds,
        MinEndDate: new Date(fromMs).toISOString(),
        MaxStartDate: new Date(toMs).toISOString(),
        SortBy: ['StartDate'],
        Fields: ['Overview', 'Genres'],
      }),
    async getItem(itemId, signal) {
      const { Items } = await client.get<BaseItemDtoQueryResult>(
        '/Items',
        { userId, Ids: itemId },
        signal
      );
      const item = Items?.[0];
      if (!item) throw new Error('Item not found');
      return item;
    },
    setFavorite: (itemId, favorite) => {
      const path = `/UserFavoriteItems/${itemId}`;
      return favorite
        ? client.post(path, undefined, { userId })
        : client.delete(path, { userId });
    },
  };
}

export function createNativeLiveTvAdapter(
  profileKey: string
): NativeLiveTvAdapter | null {
  if (!hasNativeIptv()) return null;
  return {
    guideInfo: () => nativeGuideInfo(profileKey),
    groups: () => nativeGroups(profileKey),
    channels: (params) => nativeChannels({ profileKey, ...params }),
    channelByNumber: (number) => nativeChannelByNumber(profileKey, number),
    programs: (channelIds, fromMs, toMs) =>
      nativePrograms(channelIds, fromMs, toMs),
    item: (id) => nativeItem(id),
    playbackInfo: (id) => nativePlaybackInfo(id),
    toggleFavorite: (id) => nativeToggleFavorite(id),
  };
}

/** Creates a profile-scoped Live TV Catalog for the current signed-in session. */
export function useLiveTvCatalog(): {
  catalog: LiveTvCatalog;
  profileKey: string;
  nativeEnabled: boolean;
} {
  const { client, user } = useSession();
  const profileKey = profileKeyOf(client.base, user.Id);
  const nativeEnabled = hasNativeIptv();
  const catalog = React.useMemo(
    () =>
      createLiveTvCatalog({
        server: createServerLiveTvAdapter(client, user.Id!),
        native: createNativeLiveTvAdapter(profileKey),
      }),
    [client, user.Id, profileKey]
  );
  return { catalog, profileKey, nativeEnabled };
}

/** Standalone helper for non-hook Jellyfin fetchers (item details & playback info). */
export function buildLiveTvCatalog(
  client: JellyfinClient,
  userId: string
): LiveTvCatalog {
  return createLiveTvCatalog({
    server: createServerLiveTvAdapter(client, userId),
    native: createNativeLiveTvAdapter(profileKeyOf(client.base, userId)),
  });
}

export type { BaseItemDto };
