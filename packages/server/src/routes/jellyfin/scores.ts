import {
  sportsLeagues,
  parseScoreboard,
  type League,
} from '@aiostreams/core/dist/builtins/m3u/sports.js';
import {
  parseStandings,
  parseSummary,
} from '@aiostreams/core/dist/builtins/m3u/sports-details.js';

const site = 'https://site.api.espn.com/apis/site/v2/sports/';
const web = 'https://site.web.api.espn.com/apis/v2/sports/';
const cache = new Map<string, { expires: number; result: Promise<unknown> }>();
function cached<T>(url: string, parse: (data: unknown) => T, ttl = 30000) {
  const existing = cache.get(url);
  if (existing && existing.expires > Date.now())
    return existing.result as Promise<T>;
  for (const [id, value] of cache)
    if (value.expires <= Date.now()) cache.delete(id);
  if (cache.size >= 512) cache.delete(cache.keys().next().value!);
  const result = fetch(url, {
    signal: AbortSignal.timeout(8000),
    redirect: 'error',
  }).then(async (response) => {
    if (!response.ok) throw new Error('Sports feed unavailable');
    return parse(await response.json());
  });
  cache.set(url, { expires: Date.now() + ttl, result });
  // A temporary provider failure should not block an immediate retry.
  void result.catch(() => {
    if (cache.get(url)?.result === result) cache.delete(url);
  });
  return result;
}
export function scores(league: string, date: string) {
  if (!Object.hasOwn(sportsLeagues, league) || !/^\d{8}$/.test(date)) return;
  const day = Date.UTC(
    +date.slice(0, 4),
    +date.slice(4, 6) - 1,
    +date.slice(6)
  );
  const now = Date.now();
  if (day < now - 4 * 86400000 || day > now + 8 * 86400000) return;
  const path = sportsLeagues[league as League];
  return cached(site + path + '/scoreboard?dates=' + date, (data) =>
    parseScoreboard(data, league as League, date)
  );
}
export function sportsDetails(league: string, event?: string) {
  if (!Object.hasOwn(sportsLeagues, league)) return;
  const path = sportsLeagues[league as League];
  if (event !== undefined) {
    if (!/^\d{1,16}$/.test(event)) return;
    return cached(site + path + '/summary?event=' + event, parseSummary);
  }
  return cached(
    path.startsWith('tennis/')
      ? site + path + '/rankings'
      : web + path + '/standings',
    parseStandings,
    300000
  );
}
