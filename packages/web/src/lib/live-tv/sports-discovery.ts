import {
  createChannelRanker,
  canDiscover,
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
  serverTotal?: number;
  next: number | undefined;
}

interface ScanOptions {
  serverTotal?: number;
  offset: number;
  limit?: number;
  hasServerChannels: boolean;
  signal?: AbortSignal;
}
export interface SportsDiscovery {
  loadScoreboard(
    league: League,
    date: string,
    signal?: AbortSignal
  ): Promise<Fixture[]>;
  scanBroadcastPage(
    params: ScanOptions & { game: Fixture }
  ): Promise<BroadcastScanPage>;
  scanGames(params: ScanOptions & { games: Fixture[] }): Promise<
    Omit<BroadcastScanPage, 'matches'> & {
      byGame: Record<string, BroadcastMatch[]>;
    }
  >;
}

export const fixtureKey = (game: Fixture) =>
  JSON.stringify([game.league, game.id]);

export function createSportsDiscovery(deps: {
  catalog: LiveTvCatalog;
  scoreboard: ScoreboardAdapter;
}): SportsDiscovery {
  const { catalog, scoreboard } = deps;
  // Share one catalog pass across all visible games, even when multiple leagues are followed.
  const scanGames: SportsDiscovery['scanGames'] = async ({
    games,
    serverTotal,
    offset,
    limit = 100,
    hasServerChannels,
    signal,
  }) => {
    const active = games.filter(canDiscover);
    const byGame: Record<string, BroadcastMatch[]> = {};
    if (!active.length)
      return { byGame, checked: 0, total: 0, next: undefined };
    const page = await catalog.loadChannelPage({
      group: CATALOG_ALL,
      includeCurrentProgram: false,
      serverTotal,
      offset,
      limit,
      hasServerChannels,
      signal,
    });
    const channels = (page.Items ?? []).filter((c) => !!c.Id);
    const byId = new Map(channels.map((c) => [c.Id!, c]));
    const ids = [...byId.keys()];
    // Limit each guide request to nearby kickoffs to avoid truncating a full day of listings.
    const sorted = active.sort((a, b) => a.start - b.start);
    while (sorted.length) {
      signal?.throwIfAborted();
      const from = sorted[0].start;
      const end = sorted.findIndex((g) => g.start > from + 4 * 3600000);
      const group = sorted.splice(0, end < 0 ? sorted.length : end);
      const to = group[group.length - 1].start + 90 * 60000;
      const schedules = ids.length
        ? await catalog.loadSchedules(ids, from, to)
        : { Items: [] };
      signal?.throwIfAborted();
      const rank = createChannelRanker(schedules.Items ?? [], channels);
      for (const game of group) {
        byGame[fixtureKey(game)] = rank(game).map((row) => ({
          ...row,
          channel: byId.get(row.id)!,
        }));
      }
    }
    const checked = offset + (page.Items?.length ?? 0);
    const total = page.TotalRecordCount ?? checked;
    return {
      byGame,
      checked,
      serverTotal: page.serverTotal,
      total,
      next: checked > offset && checked < total ? checked : undefined,
    };
  };
  return {
    scanGames,
    async scanBroadcastPage({ game, ...params }) {
      const { byGame, ...page } = await scanGames({ ...params, games: [game] });
      return { ...page, matches: byGame[fixtureKey(game)] ?? [] };
    },
    async loadScoreboard(league, date, signal) {
      try {
        return await scoreboard.fetchPrimary(league, date, signal);
      } catch (err) {
        if (!signal?.aborted && scoreboard.fetchFallback)
          return scoreboard.fetchFallback(league, date);
        throw err;
      }
    },
  };
}
