/** The next local midnight may be 23 or 25 hours away. */
export function localDay(at: number, offset = 0) {
  const date = new Date(at);
  return new Date(
    date.getFullYear(),
    date.getMonth(),
    date.getDate() + offset
  ).getTime();
}

export function dayOffsets(
  today: number,
  range: { from: number; to: number } | undefined
) {
  // Compare calendar dates, not elapsed hours. The guide's end is exclusive.
  function ordinal(at: number) {
    const date = new Date(at);
    return (
      Date.UTC(date.getFullYear(), date.getMonth(), date.getDate()) / 86_400_000
    );
  }
  const start = ordinal(today);
  const back =
    range && Number.isFinite(range.from) && range.from < today
      ? start - ordinal(range.from)
      : 0;
  const ahead =
    range && Number.isFinite(range.to) && range.to > today
      ? ordinal(range.to - 1) - start + 1
      : 7;
  return Array.from({ length: back + ahead }, (_, i) => i - back);
}

export function guideScroll(
  minutes: number,
  available: number,
  pixelsPerMinute: number
) {
  const lead = Math.min(30 * pixelsPerMinute, Math.max(0, available) / 3);
  return Math.max(0, minutes * pixelsPerMinute - lead);
}
