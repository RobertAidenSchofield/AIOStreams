import type { InfiniteData, QueryClient } from '@tanstack/react-query';
import type { BaseItemDtoQueryResult, SourceInfo } from '../jellyfin/types';
import { isNativeItemId } from './catalog';

/** Android returns the same channel DTO for a guide row and a single item. */
export function recentNativeChannel(
  client: QueryClient,
  profile: readonly ['jf', string, string | null | undefined],
  id: string
) {
  if (!isNativeItemId(id) || !profile[2]) return;
  const queries = client
    .getQueryCache()
    .findAll({ queryKey: [...profile, 'live-channels'] });
  const cutoff = Date.now() - 30_000;
  for (const { state } of queries.sort(
    (a, b) => b.state.dataUpdatedAt - a.state.dataUpdatedAt
  )) {
    if (state.dataUpdatedAt < cutoff) break;
    if (state.isInvalidated) continue;
    const data = state.data as InfiniteData<BaseItemDtoQueryResult> | undefined;
    for (const page of data?.pages ?? []) {
      const channel = page.Items?.find(
        (c) => c.Id === id && c.Type === 'TvChannel'
      );
      if (channel) return { channel, updatedAt: state.dataUpdatedAt };
    }
  }
}

/** Compact listings and servers requiring negotiation still need the version request. */
export function readyLiveSource(source?: SourceInfo): boolean {
  return !!(
    source?.Id &&
    source.aiostreams?.id === source.Id &&
    source.Path &&
    source.IsInfiniteStream &&
    source.SupportsDirectPlay &&
    source.SupportsTranscoding === false &&
    !source.RequiresOpening &&
    Array.isArray(source.MediaStreams)
  );
}
