import M3uStorage from './m3u-storage';
import React, { useMemo, useState } from 'react';
import {
  previewFiles,
  previewRows,
  updateRule,
  type Preview,
} from '@aiostreams/core/dist/builtins/m3u/preview.js';

async function* textChunks(file: File, limit: number) {
  if (file.size > limit) throw new Error();
  const magic = new Uint8Array(await file.slice(0, 2).arrayBuffer());
  const input = file.stream();
  const stream =
    magic[0] === 31 && magic[1] === 139
      ? input.pipeThrough(new DecompressionStream('gzip'))
      : input;
  const reader = stream.getReader();
  const decoder = new TextDecoder();
  let total = 0;
  try {
    while (true) {
      const { value, done } = await reader.read();
      if (done) break;
      total += value.byteLength;
      if (total > limit) throw new Error();
      yield decoder.decode(value, { stream: true });
    }
    yield decoder.decode();
  } finally {
    await reader.cancel();
  }
}

async function* playlistLines(file: File) {
  let pending = '';
  for await (const chunk of textChunks(file, 8 * 1024 * 1024)) {
    const lines = (pending + chunk).split(/\r?\n/);
    pending = lines.pop()!;
    if (pending.length > 65536) throw new Error();
    yield* lines;
  }
  if (pending) yield pending;
}

const field =
  'w-full rounded-md border border-white/15 bg-transparent p-2 text-sm';
const action =
  'rounded-md border border-white/20 px-3 py-1.5 text-sm hover:bg-white/10 disabled:opacity-50';

export default function M3uPreview({
  uploadId,
  choose,
  raw,
  onChange,
}: {
  uploadId?: string;
  choose: (id?: string) => void;
  raw: string;
  onChange: (v: string) => void;
}) {
  const [playlist, setPlaylist] = useState<File>();
  const [guide, setGuide] = useState<File>();
  const [data, setData] = useState<Preview>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [filter, setFilter] = useState('');
  const [issues, setIssues] = useState(false);
  const [selected, setSelected] = useState('');
  const [query, setQuery] = useState('');
  const [limit, setLimit] = useState(20);

  function reset() {
    setData(undefined);
    setError('');
    setSelected('');
    setFilter('');
    setIssues(false);
    setLimit(20);
  }
  async function inspect() {
    if (!playlist || !guide) return;
    reset();
    setBusy(true);
    try {
      setData(
        await previewFiles(
          playlistLines(playlist),
          textChunks(guide, 64 * 1024 * 1024)
        )
      );
    } catch {
      setError(
        'Could not read both files. Check the file formats, sizes and whether the guide contains channels or programmes.'
      );
    } finally {
      setBusy(false);
    }
  }
  const rows = useMemo(() => {
    if (!data) return [];
    try {
      return previewRows(data, raw);
    } catch {
      return null;
    }
  }, [data, raw]);
  const matches = rows?.filter((row) => row.id).length ?? 0;
  const ambiguous =
    rows?.filter((row) => row.status === 'Ambiguous name').length ?? 0;
  const visible =
    rows?.filter(
      (row) =>
        (!issues || !row.id || !row.tvgId || row.status === 'Ambiguous name') &&
        [row.name, row.tvgId, row.target, row.id].some((s) =>
          s?.toLowerCase().includes(filter.trim().toLowerCase())
        )
    ) ?? [];
  function apply(id: string) {
    try {
      onChange(updateRule(raw, selected, id));
      setSelected('');
      setError('');
    } catch (err) {
      setError(
        err instanceof Error ? err.message : 'Check the guide overrides.'
      );
    }
  }
  const targets = [];
  if (data && selected)
    for (const id of data.guide.channels.keys()) {
      const label = data.labels.get(id) ?? '';
      if ((label + ' ' + id).toLowerCase().includes(query.trim().toLowerCase()))
        targets.push({ id, label });
      if (targets.length === 20) break;
    }
  return (
    <details
      className="rounded-lg border border-white/15 p-3 text-sm"
      onKeyDown={(e) => {
        if (
          e.key === 'Enter' &&
          e.target instanceof HTMLInputElement &&
          e.target.type === 'search'
        )
          e.preventDefault();
      }}
    >
      <summary className="cursor-pointer font-medium">
        Upload, preview and match channels
      </summary>
      <div className="mt-3 space-y-3">
        <p>
          Check matches locally first. Files stay in your browser until you
          choose Upload and select pair.
        </p>
        <label className="block">
          M3U playlist · 8 MiB
          <input
            className={field}
            type="file"
            accept=".m3u,.m3u8"
            disabled={busy}
            onChange={(e) => {
              reset();
              setPlaylist(e.target.files?.[0]);
            }}
          />
        </label>
        <label className="block">
          XMLTV guide · 64 MiB after decompression
          <input
            className={field}
            type="file"
            accept=".xml,.xmltv,.gz"
            disabled={busy}
            onChange={(e) => {
              reset();
              setGuide(e.target.files?.[0]);
            }}
          />
        </label>
        <button
          className={action}
          type="button"
          disabled={busy || !playlist || !guide}
          onClick={inspect}
        >
          {busy ? 'Reading files…' : 'Check matches'}
        </button>
        <M3uStorage
          current={uploadId}
          choose={choose}
          files={data && playlist && guide ? { playlist, guide } : undefined}
        />
        {error && <p role="alert">{error}</p>}
        {rows === null && (
          <p role="alert">
            Fix the Guide ID overrides field before previewing matches.
          </p>
        )}
        {data && rows && (
          <>
            <div role="status">
              <strong>
                {matches} of {rows.length} matched
              </strong>{' '}
              · {data.groups} groups · {rows.length - matches} unmatched ·{' '}
              {ambiguous} ambiguous · {rows.filter((row) => !row.tvgId).length}{' '}
              without an ID
              <p className="text-xs">
                Counts use all dated programmes in this file. The live guide
                filters by date.
                {data.capped ? ' Playlist truncated at the entry limit.' : ''}
              </p>
            </div>
            <input
              className={field}
              type="search"
              aria-label="Find playlist channel"
              placeholder="Find channel or ID"
              value={filter}
              onChange={(e) => {
                setFilter(e.target.value);
                setLimit(20);
              }}
            />
            <label className="flex gap-2">
              <input
                type="checkbox"
                checked={issues}
                onChange={(e) => setIssues(e.target.checked)}
              />
              Only show channels needing review
            </label>
            {selected && (
              <section className="space-y-2 rounded-md bg-white/5 p-2">
                <strong className="break-all">
                  Match all channels with ID {selected}
                </strong>
                <input
                  autoFocus
                  className={field}
                  type="search"
                  aria-label="Find XMLTV channel"
                  placeholder="Search XMLTV name or ID"
                  value={query}
                  onChange={(e) => setQuery(e.target.value)}
                />
                <div className="max-h-40 overflow-auto">
                  {targets.map(({ id, label }) => (
                    <button
                      key={id}
                      type="button"
                      className="block w-full break-all p-2 text-left hover:bg-white/10"
                      onClick={() => apply(id)}
                    >
                      {label} · {id}
                    </button>
                  ))}
                  {!targets.length && (
                    <p>No guide channels with programmes found.</p>
                  )}
                </div>
                <button
                  className={action}
                  type="button"
                  onClick={() => apply('')}
                >
                  Use automatic matching
                </button>{' '}
                <button
                  className={action}
                  type="button"
                  onClick={() => setSelected('')}
                >
                  Cancel
                </button>
              </section>
            )}
            <div className="max-h-72 divide-y divide-white/10 overflow-auto">
              {visible.slice(0, limit).map((row) => (
                <div
                  key={row.index}
                  className="flex items-center justify-between gap-2 py-2"
                >
                  <div className="min-w-0 break-all">
                    <strong>{row.name}</strong> · {row.status}
                    <p className="text-xs">
                      {row.tvgId || 'No playlist ID'} →{' '}
                      {row.id || row.target || 'No match'}
                    </p>
                  </div>
                  {row.editable && (
                    <button
                      className={action}
                      type="button"
                      onClick={() => {
                        setSelected(row.tvgId);
                        setQuery('');
                        setError('');
                      }}
                    >
                      Match
                    </button>
                  )}
                </div>
              ))}
              {!visible.length && <p>No channels match the filter.</p>}
              {visible.length > limit && (
                <button
                  className={action}
                  type="button"
                  onClick={() => setLimit(limit + 20)}
                >
                  Show more
                </button>
              )}
            </div>
            <p className="text-xs">
              Corrections update Guide ID overrides. Save the addon to keep
              them.
            </p>
          </>
        )}
      </div>
    </details>
  );
}
