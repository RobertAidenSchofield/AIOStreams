import { channelIn, nameKey, parseGuideOverrides, idKeys } from './matching.js';
import { parsePlaylist, MAX_NAME } from './playlist.js';
import { readXmltv } from './xmltv.js';

type Station = { name: string; tvgName: string; tvgId: string };
export type Preview = {
  stations: Station[];
  groups: number;
  capped: boolean;
  guide: { channels: Map<string, number>; names: Map<string, string> };
  ambiguous: Set<string>;
  labels: Map<string, string>;
};

const containsUrl = (s: string) => /:\/\//.test(s);
const usable = (s: string) => !!s && !containsUrl(s) && !/[,=\p{Cc}]/u.test(s);

// Keep only channel metadata. Playlist entries may carry private stream URLs
// even in the title when the provider omits a display name.
export async function previewFiles(
  lines: AsyncIterable<string>,
  xml: AsyncIterable<string>
): Promise<Preview> {
  const { entries, capped } = await parsePlaylist(lines);
  if (!entries.length) throw new Error('No playlist channels');
  const stations = new Map<string, Station>();
  const groups = new Set<string>();
  for (const { name, tvgId, tvgName, groups: membership } of entries) {
    for (const group of membership) if (groups.size < 500) groups.add(group);
    const key = JSON.stringify([tvgId, name]);
    if (!stations.has(key))
      stations.set(key, {
        name: containsUrl(name) ? 'Unnamed channel' : name,
        tvgName: containsUrl(tvgName) ? '' : tvgName,
        tvgId: containsUrl(tvgId) ? '' : tvgId,
      });
  }
  const labels = new Map<string, string>();
  const channels = new Map<string, number>();
  const names = new Map<string, string>();
  const ambiguous = new Set<string>();
  await readXmltv(xml, {
    channel({ id, names: aliases }) {
      const lower = id.toLowerCase();
      if (!lower || containsUrl(lower)) return;
      if (labels.size >= 30000 || names.size >= 60000)
        throw new Error('Guide too large');
      const label = aliases.find((a) => !containsUrl(a));
      if (label) labels.set(lower, label);
      for (const alias of aliases) {
        const k = nameKey(alias);
        if (k.length > MAX_NAME || containsUrl(k)) continue;
        const previous = names.get(k);
        if (previous && previous !== lower) ambiguous.add(k);
        else names.set(k, lower);
      }
    },
    wants: (id) => !containsUrl(id),
    programme({ channel, start }) {
      if (start > 0 && channel) channels.set(channel.toLowerCase(), 0);
      if (channels.size > 30000) throw new Error('Guide too large');
    },
  });
  if (!channels.size && !labels.size) throw new Error('No XMLTV data');
  for (const [key, id] of names) if (!channels.has(id)) names.delete(key);
  return {
    stations: [...stations.values()],
    groups: groups.size,
    capped,
    guide: { channels, names },
    labels,
    ambiguous,
  };
}

export function previewRows(data: Preview, raw: string) {
  const overrides = parseGuideOverrides(raw);
  return data.stations.map(({ name, tvgName, tvgId }, index) => {
    const aliases = [tvgName, name].filter(Boolean);
    const id = channelIn([data.guide], tvgId, aliases, overrides)?.[1];
    const target = overrides.get(tvgId.trim().toLowerCase());
    const byName = id && !target && !idKeys(tvgId).includes(id);
    const key =
      byName &&
      aliases.map(nameKey).find((k) => data.guide.names.get(k) === id);
    const status = !id
      ? target
        ? 'Missing target'
        : 'Unmatched'
      : target
        ? 'Corrected'
        : key && data.ambiguous.has(key)
          ? 'Ambiguous name'
          : byName
            ? 'Name match'
            : 'ID match';
    return {
      index,
      name,
      tvgId,
      id,
      target,
      status,
      editable: usable(tvgId.trim()),
    };
  });
}

export function updateRule(raw: string, source: string, target: string) {
  const key = source.trim().toLowerCase();
  if (!usable(key) || (target && !usable(target)))
    throw new Error('This ID cannot be represented in a rule.');
  const rules = new Map(parseGuideOverrides(raw));
  if (target) rules.set(key, target);
  else rules.delete(key);
  const next = Array.from(rules, ([from, to]) => from + '=' + to).join(',');
  parseGuideOverrides(next);
  return next;
}
