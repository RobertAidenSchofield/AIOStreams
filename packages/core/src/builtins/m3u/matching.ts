/** A name as Kodi matches it: lowercase, with `_` as a space. */
export const nameKey = (name: string) =>
  name
    .toLowerCase()
    .replace(/[\s_]+/g, ' ')
    .trim();

/**
 * A `tvg-id` lowercased, then without a quality feed such as `@HD`; other
 * feeds may air another schedule.
 */
export const idKeys = (tvgId: string) => {
  const id = tvgId.toLowerCase();
  return [...new Set([id, id.replace(/@(sd|hd|fhd|uhd|4k)$/, '')])].filter(
    Boolean
  );
};

/** What a playlist wants from guides. */
export interface Wants {
  /** `i:` and a lowercase id, or `n:` and a {@link nameKey}. */
  keys: string[];
  /** A hash of the keys and days back, telling playlists' wants apart. */
  id: string;
  daysBack: number;
}

/**
 * The guide and its channel id for a playlist channel, if one has programmes.
 * As Kodi: the id in every guide, then each name in every guide, so a later
 * guide's id wins over an earlier one's name.
 */
export function channelIn<
  T extends {
    channels: ReadonlyMap<string, number>;
    names: ReadonlyMap<string, string>;
  },
>(
  reads: (T | undefined)[],
  tvgId: string,
  names: string[],
  overrides?: ReadonlyMap<string, string>
): [T, string] | undefined {
  const target = overrides?.get(tvgId.trim().toLowerCase());
  if (target) {
    for (const meta of reads)
      if (meta?.channels.has(target)) return [meta, target];
    // A stale correction must never silently show another feed's schedule.
    return undefined;
  }
  for (const id of idKeys(tvgId))
    for (const meta of reads) if (meta?.channels.has(id)) return [meta, id];
  for (const name of names) {
    const key = nameKey(name);
    for (const meta of reads) {
      const matched = meta?.names.get(key);
      if (meta && matched) return [meta, matched];
    }
  }
  return undefined;
}

export const MAX_OVERRIDE_LENGTH = 1024;

// The preset embeds this option in the manifest path. Keep it bounded.
export function parseGuideOverrides(raw = ''): ReadonlyMap<string, string> {
  const result = new Map<string, string>();
  if (raw.length > MAX_OVERRIDE_LENGTH)
    throw new Error('Guide ID overrides exceed 1024 characters.');
  if (!raw.trim()) return result;
  const pairs = raw.split(',');
  if (pairs.length > 32) throw new Error('Use at most 32 guide ID overrides.');
  for (const pair of pairs) {
    const ids = pair.split('=').map((id) => id.trim().toLowerCase());
    if (ids.length !== 2 || ids.some((id) => !id || /\p{Cc}/u.test(id)))
      throw new Error('Use comma-separated playlistID=guideID pairs.');
    const [source, target] = ids;
    if (result.has(source))
      throw new Error('Each playlist ID can have only one guide override.');
    result.set(source, target);
  }
  return result;
}

/** Large guides filter programmes during import. Include explicit targets
 * without mutating the lineup shared by other configurations. */
export function withGuideOverrides(
  wants: Wants,
  overrides: ReadonlyMap<string, string>,
  hash: (input: string) => string
): Wants {
  if (!overrides.size) return wants;
  const all = new Set(wants.keys);
  for (const target of overrides.values()) all.add('i:' + target);
  if (all.size === wants.keys.length) return wants;
  const keys = [...all];
  return { ...wants, keys, id: hash(`${wants.daysBack}\n${keys.join('\n')}`) };
}
