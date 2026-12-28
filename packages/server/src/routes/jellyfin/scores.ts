import {
  sportsLeagues,
  parseScoreboard,
  type League,
  type Fixture,
} from '@aiostreams/core/dist/builtins/m3u/sports.js';

const cache = new Map<
  string,
  { expires: number; result: Promise<Fixture[]> }
>();
export function scores(league: string, date: string) {
  if (!Object.hasOwn(sportsLeagues, league) || !/^\d{8}$/.test(date)) return;
  const day = Date.UTC(
    +date.slice(0, 4),
    +date.slice(4, 6) - 1,
    +date.slice(6)
  );
  if (Math.abs(day - Date.now()) > 4 * 86400000) return;
  const key = league + date;
  const existing = cache.get(key);
  if (existing && existing.expires > Date.now()) return existing.result;
  for (const [id, value] of cache)
    if (value.expires <= Date.now()) cache.delete(id);
  const path = sportsLeagues[league as League];
  const result = fetch(
    'https://site.api.espn.com/apis/site/v2/sports/' +
      path +
      '/scoreboard?dates=' +
      date,
    { signal: AbortSignal.timeout(8000), redirect: 'error' }
  ).then(async (response) => {
    if (!response.ok) throw new Error('Scoreboard unavailable');
    return parseScoreboard(await response.json());
  });
  cache.set(key, { expires: Date.now() + 30000, result });
  return result;
}
