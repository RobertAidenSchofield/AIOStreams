import {
  rankChannels,
  type Fixture,
  type League,
} from '@aiostreams/core/src/builtins/m3u/sports';
import type { BaseItemDto } from '../jellyfin/types';
import { CATALOG_ALL, type LiveTvCatalog } from './catalog';

export interface ScoreboardAdapter {
  fetchPrimary(
    league: League,
    date: string,
    signal?: AbortSignal
  ): Promise<Fixture[]>;
  fetchFallback?(league: League, date: string): Promise<Fixture[]>;
}

export interface BroadcastMatch {
  id: string;
  rank: number;
  distance: number;
  channel: BaseItemDto;
  programme?: BaseItemDto;
}

export interface BroadcastScanPage {
  matches: BroadcastMatch[];
  checked: number;
  total: number;
  next: number | undefined;
}

export interface SportsDiscovery {
  loadScoreboard(
    league: League,
    date: string,
    signal?: AbortSignal
  ): Promise<Fixture[]>;
  scanBroadcastPage(params: {
    game: Fixture;
    offset: number;
    limit?: number;
    hasServerChannels: boolean;
    signal?: AbortSignal;
  }): Promise<BroadcastScanPage>;
}

const MATCH_WINDOW_MS = 90 * 60_000;

/**
 * Deep Sports Discovery module: fetches scoreboards with server-to-device fallback
 * and runs one unified `rankChannels` pass over the Live TV Catalog (covering both
 * server and Native IPTV channels, including EPG-less channels).
 */
export function createSportsDiscovery(deps: {
  catalog: LiveTvCatalog;
  scoreboard: ScoreboardAdapter;
}): SportsDiscovery {
  const { catalog, scoreboard } = deps;

  return {
    async loadScoreboard(league, date, signal) {
      try {
        return await scoreboard.fetchPrimary(league, date, signal);
      } catch (err) {
        if (scoreboard.fetchFallback) {
          return scoreboard.fetchFallback(league, date);
        }
        throw err;
      }
    },

    async scanBroadcastPage({
      game,
      offset,
      limit = 100,
      hasServerChannels,
      signal,
    }) {
      const page = await catalog.loadChannelPage({
        group: CATALOG_ALL,
        offset,
        limit,
        hasServerChannels,
        signal,
      });
      const channels = (page.Items ?? []).filter((c) => !!c.Id);
      const ids = channels.map((c) => c.Id!);
      const schedules = ids.length
        ? await catalog.loadSchedules(
            ids,
            game.start,
            game.start + MATCH_WINDOW_MS
          )
        : { Items: [] };
      const byId = new Map<string, BaseItemDto>();
      for (const ch of channels) byId.set(ch.Id!, ch);
      const matches: BroadcastMatch[] = rankChannels(
        game,
        schedules.Items ?? [],
        channels
      )
        .map((row) => ({
          ...row,
          channel: byId.get(row.id)!,
        }))
        .filter((row) => !!row.channel);

      const checked = offset + (page.Items?.length ?? 0);
      const total = page.TotalRecordCount ?? checked;
      return {
        matches,
        checked,
        total,
        next: channels.length && checked < total ? checked : undefined,
      };
    },
  };
}
