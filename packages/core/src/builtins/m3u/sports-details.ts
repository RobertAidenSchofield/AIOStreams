type Stat = {
  name?: string;
  label?: string;
  displayValue?: string;
  value?: number;
};
type Entry = { team?: { displayName?: string }; stats?: Stat[] };
type Group = {
  name?: string;
  standings?: { entries?: Entry[] };
  children?: Group[];
};
type Rank = {
  current: number;
  points: number;
  athlete?: { displayName?: string };
};
export type Standing = {
  group: string;
  name: string;
  rank: number;
  record: string;
};
export function parseStandings(input: unknown) {
  const root = input as Group & { rankings?: { ranks?: Rank[] }[] };
  const rows: Standing[] = [];
  function visit(group: Group) {
    const division: Standing[] = [];
    for (const [index, entry] of (group.standings?.entries ?? []).entries()) {
      const name = entry.team?.displayName;
      if (!name) continue;
      const stat = (key: string) =>
        entry.stats?.find((s) => s.name === key)?.displayValue;
      const record = [
        stat('wins'),
        stat('losses'),
        stat('ties') ?? stat('draws'),
      ]
        .filter(Boolean)
        .join('–');
      const seed = stat('playoffSeed');
      const points = seed ? undefined : stat('points');
      division.push({
        group: group.name ?? '',
        name,
        rank: Number(stat('rank') ?? seed) || index + 1,
        record: [record, points && points + ' pts'].filter(Boolean).join(' · '),
      });
    }
    rows.push(...division.sort((a, b) => a.rank - b.rank));
    group.children?.forEach(visit);
  }
  visit(root);
  for (const row of root.rankings?.[0]?.ranks ?? []) {
    const name = row.athlete?.displayName;
    if (name)
      rows.push({
        group: '',
        name,
        rank: row.current,
        record: row.points + ' pts',
      });
  }
  return rows;
}
export function parseSummary(input: unknown) {
  const data = input as {
    gameInfo?: { venue?: { fullName?: string } };
    boxscore?: {
      teams?: { team?: { displayName?: string }; statistics?: Stat[] }[];
    };
    keyEvents?: { text?: string }[];
    scoringPlays?: { text?: string }[];
  };
  return {
    venue: data.gameInfo?.venue?.fullName,
    teams: (data.boxscore?.teams ?? []).map((t) => ({
      name: t.team?.displayName,
      stats: (t.statistics ?? [])
        .filter((s) => s.displayValue)
        .slice(0, 10)
        .map((s) => ({ label: s.label ?? s.name, value: s.displayValue })),
    })),
    events: (data.keyEvents ?? data.scoringPlays ?? [])
      .map((e) => e.text)
      .filter(Boolean)
      .slice(-8),
  };
}
