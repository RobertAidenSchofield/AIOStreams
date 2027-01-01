import React from 'react';
import { useQuery, type QueryClient } from '@tanstack/react-query';
import {
  parseScoreboard,
  type League,
} from '@aiostreams/core/src/builtins/m3u/sports';
import type {
  BaseItemDto,
  BaseItemDtoQueryResult,
  PlaybackInfoResponse,
} from '@/lib/jellyfin/types';
import {
  shellHasNativeIptv,
  shellHasNativeMultiview,
  shellHasOndaEngine,
  shellIptvAsk,
  shellIptvPickFile,
  shellMultiviewSend,
  shellSubscribeIptvUpdated,
  shellSubscribeMultiview,
  type NativeMultiviewState,
} from '@/lib/hosts/shell/iptv';

export type { NativeMultiviewState };

export const LOCAL_CHANNEL_PREFIX = 'local-iptv:ch:';
export const LOCAL_PROGRAM_PREFIX = 'local-iptv:prog:';
export const LOCAL_GROUP_PREFIX = 'local-iptv:grp:';

export const isLocalIptvId = (id: string | undefined | null): boolean =>
  typeof id === 'string' && id.startsWith('local-iptv:');

export const isLocalGroupId = (id: string | undefined | null): boolean =>
  typeof id === 'string' && id.startsWith(LOCAL_GROUP_PREFIX);

/** Deterministic source ID for local IPTV items so playback skips the listing roundtrip. */
export const localSourceId = (itemId: string): string =>
  `local-iptv-src-${itemId}`;

/** Scopes native on-device IPTV sources to a single signed-in AIOStreams profile. */
export const profileKeyOf = (
  base: string,
  userId: string | undefined
): string => `${base}|${userId ?? ''}`;

export function hasNativeIptv(): boolean {
  return shellHasNativeIptv();
}

export function hasNativeMultiview(): boolean {
  return shellHasNativeMultiview();
}

export function hasOndaEngine(): boolean {
  return shellHasOndaEngine();
}

export interface NativeIptvSource {
  id: string;
  kind: 'm3u' | 'xtream';
  name: string;
  hasUrl: boolean;
  server: string;
  username: string;
  hasPassword: boolean;
  hasEpgUrl: boolean;
  isLocalM3u: boolean;
  isLocalEpg: boolean;
  format: 'ts' | 'm3u8' | string;
  userAgent: string;
  maxStreams: number;
  refreshHours: number;
  enabled: boolean;
  lastSyncMs: number;
  channelCount: number;
  programCount: number;
  lastError?: string;
}

export interface NativeIptvSourceInput {
  id?: string;
  profileKey: string;
  kind: 'm3u' | 'xtream';
  name: string;
  m3uUrl?: string;
  epgUrl?: string;
  clearEpg?: boolean;
  server?: string;
  username?: string;
  password?: string;
  format?: string;
  userAgent?: string;
  headers?: Record<string, string>;
  maxStreams?: number;
  refreshHours?: number;
  enabled?: boolean;
  refresh?: boolean;
}

export interface NativeIptvGroup {
  id: string;
  name: string;
  count: number;
}

export interface NativeGuideInfo {
  startMs: number;
  endMs: number;
  hasGuide: boolean;
  totalChannels: number;
  sourceCount: number;
}

export const nativePickLocalFile = shellIptvPickFile;

export const nativeListSources = (profileKey: string) =>
  shellIptvAsk<NativeIptvSource[]>('iptv-sources', { profileKey });

export const nativeSaveSource = (input: NativeIptvSourceInput) =>
  shellIptvAsk<NativeIptvSource>(
    'iptv-source-save',
    input as unknown as Record<string, unknown>,
    240_000
  );

export const nativeDeleteSource = (id: string) =>
  shellIptvAsk<{ deleted: string }>('iptv-source-delete', { id });

export const nativeRefreshSource = (profileKey: string, id?: string) =>
  shellIptvAsk<NativeIptvSource | NativeIptvSource[]>(
    'iptv-source-refresh',
    id ? { profileKey, id } : { profileKey },
    240_000
  );

export const nativeGuideInfo = (profileKey: string) =>
  shellIptvAsk<NativeGuideInfo>('iptv-guide-info', { profileKey });

export const nativeGroups = (profileKey: string) =>
  shellIptvAsk<NativeIptvGroup[]>('iptv-groups', { profileKey });

export async function nativeChannels(params: {
  includeCurrentProgram?: boolean;
  profileKey: string;
  group?: string;
  favorites?: boolean;
  query?: string;
  offset?: number;
  limit?: number;
  ids?: string[];
}): Promise<BaseItemDtoQueryResult> {
  const res = await shellIptvAsk<{ total: number; items: BaseItemDto[] }>(
    'iptv-channels',
    params as unknown as Record<string, unknown>
  );
  return { Items: res.items, TotalRecordCount: res.total };
}

export async function nativeChannelByNumber(
  profileKey: string,
  number: string
): Promise<BaseItemDto | undefined> {
  const res = await shellIptvAsk<{ item?: BaseItemDto }>(
    'iptv-channel-number',
    { profileKey, number }
  );
  return res.item;
}

export async function nativePrograms(
  channelIds: string[],
  fromMs: number,
  toMs: number
): Promise<BaseItemDtoQueryResult> {
  if (!channelIds.length) return { Items: [], TotalRecordCount: 0 };
  const res = await shellIptvAsk<{ total: number; items: BaseItemDto[] }>(
    'iptv-programs',
    { channelIds, fromMs, toMs }
  );
  return { Items: res.items, TotalRecordCount: res.total };
}

export const nativeItem = (id: string) =>
  shellIptvAsk<BaseItemDto>('iptv-item', { id });

export const nativePlaybackInfo = (id: string) =>
  shellIptvAsk<PlaybackInfoResponse>('iptv-playback-info', { id });

export const nativeToggleFavorite = (id: string) =>
  shellIptvAsk<{ favorite: boolean }>('iptv-favorite', { id });

export const nativeSetEpgOverride = (id: string, epgId: string) =>
  shellIptvAsk<{ updated: boolean }>('iptv-epg-override', { id, epgId });

export async function nativeSports(
  league: League,
  feed: 'scoreboard' | 'summary' | 'standings',
  value = ''
): Promise<unknown> {
  const raw = await shellIptvAsk<string>(
    'iptv-sports',
    { league, feed, value },
    25000
  );
  return JSON.parse(raw);
}
export async function nativeScores(league: League, date: string) {
  return parseScoreboard(
    await nativeSports(league, 'scoreboard', date),
    league,
    date
  );
}

export function useNativeGuideInfo(profileKey: string, enabled = true) {
  return useQuery({
    queryKey: ['native-iptv', profileKey, 'guide-info'],
    queryFn: () => nativeGuideInfo(profileKey),
    enabled: enabled && hasNativeIptv() && !!profileKey,
    staleTime: 60_000,
  });
}

export function useNativeSources(profileKey: string, enabled = true) {
  return useQuery({
    queryKey: ['native-iptv', profileKey, 'sources'],
    queryFn: () => nativeListSources(profileKey),
    enabled: enabled && hasNativeIptv() && !!profileKey,
    staleTime: 30_000,
  });
}

export function invalidateNativeIptv(queryClient: QueryClient): Promise<void> {
  return Promise.all([
    queryClient.invalidateQueries({ queryKey: ['native-iptv'] }),
    queryClient.invalidateQueries({
      predicate: (q) =>
        q.queryKey[0] === 'jf' &&
        typeof q.queryKey[3] === 'string' &&
        (q.queryKey[3].startsWith('live-') || q.queryKey[3] === 'views'),
    }),
  ]).then(() => undefined);
}

/** Keeps Live TV channels and EPG in sync whenever Android finishes a background or manual sync. */
export function useNativeIptvUpdates(queryClient: QueryClient): void {
  React.useEffect(
    () =>
      shellSubscribeIptvUpdated(() => {
        void invalidateNativeIptv(queryClient);
      }),
    [queryClient]
  );
}

// ---------------------------------------------------------------------------
// Native Onda Multiview bridge controls
// ---------------------------------------------------------------------------

export type MultiviewLayout = 'grid' | 'focus';

export interface MultiviewTileRect {
  x: number;
  y: number;
  w: number;
  h: number;
}

export interface NativeMultiviewTileSpec {
  id: string;
  itemId?: string;
  url?: string;
  headers?: Record<string, string>;
  audible?: boolean;
  rect?: MultiviewTileRect;
}

export function openNativeMultiview(
  tiles: NativeMultiviewTileSpec[],
  opts: {
    layout?: MultiviewLayout;
    readAheadSeconds?: number;
    standbyReconnect?: boolean;
  } = {}
): void {
  shellMultiviewSend('multiview-open', { tiles, ...opts });
}

export function setNativeMultiviewLayout(
  layout: MultiviewLayout,
  rects?: Record<string, MultiviewTileRect>
): void {
  shellMultiviewSend(
    'multiview-layout',
    rects ? { layout, rects } : { layout }
  );
}

export function setNativeMultiviewAudio(id: string | null): void {
  shellMultiviewSend('multiview-audio', { id });
}

export function retryNativeMultiviewTile(id: string): void {
  shellMultiviewSend('multiview-retry', { id });
}

export function closeNativeMultiview(): void {
  shellMultiviewSend('multiview-close');
}

export function useNativeMultiviewState(): NativeMultiviewState | null {
  const [state, setState] = React.useState<NativeMultiviewState | null>(null);
  React.useEffect(() => shellSubscribeMultiview(setState), []);
  return state;
}
