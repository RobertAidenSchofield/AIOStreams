import React, { useState } from 'react';
import { useUserData } from '@/context/userData';
import { m3uUploadRequest } from '@/lib/api';

type Item = { id: string; created: number };
const button =
  'rounded-md border border-white/20 px-3 py-1.5 text-sm hover:bg-white/10 disabled:opacity-50';

export default function M3uStorage({
  current,
  choose,
  files,
}: {
  current?: string;
  choose: (id?: string) => void;
  files?: { playlist: File; guide: File };
}) {
  const { uuid, password } = useUserData();
  const [items, setItems] = useState<Item[]>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  if (!uuid) return <p>Save and open a configuration to upload files.</p>;
  const tooBig =
    files && files.playlist.size + files.guide.size > 12 * 1024 * 1024;
  async function run(action: 'list' | 'save' | { remove: string }) {
    if (!uuid || busy) return;
    setBusy(true);
    setError('');
    try {
      if (action === 'save' && files) {
        const { id } = await m3uUploadRequest<{ id: string }>(
          uuid,
          password,
          files
        );
        choose(id);
      } else if (typeof action === 'object') {
        if (
          !window.confirm(
            'Permanently delete this pair? Any addon using it will lose access.'
          )
        )
          return;
        await m3uUploadRequest<void>(uuid, password, action);
      }
      setItems(await m3uUploadRequest<Item[]>(uuid, password, 'list'));
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Upload failed.');
    } finally {
      setBusy(false);
    }
  }
  return (
    <fieldset
      disabled={busy}
      className="space-y-2 rounded-md border border-white/15 p-3"
    >
      <legend>Saved files</legend>
      <p>
        Upload stores both files on this server immediately. Listings stay fixed
        until you upload a new pair. Save the addon to use your selection.
      </p>
      {current && (
        <p>
          Selected pair {String(current).slice(-8)}{' '}
          <button className={button} type="button" onClick={() => choose()}>
            Switch to URLs
          </button>
        </p>
      )}
      {files && (
        <button
          className={button}
          type="button"
          disabled={tooBig}
          onClick={() => run('save')}
        >
          Upload and select pair
        </button>
      )}{' '}
      <button className={button} type="button" onClick={() => run('list')}>
        Manage uploads
      </button>
      {tooBig && (
        <p>
          Both files together must fit in 12 MiB. Try a gzipped XMLTV guide.
        </p>
      )}
      {busy && <p role="status">Updating saved files…</p>}
      {error && <p role="alert">{error}</p>}
      {items?.length === 0 && <p>No saved pairs.</p>}
      {items?.map(({ id, created }) => (
        <div className="flex flex-wrap items-center gap-2" key={id}>
          <span>
            {new Date(created).toLocaleString()} · {id.slice(-8)}
          </span>
          {id === current ? (
            <strong>Selected</strong>
          ) : (
            <>
              <button
                className={button}
                type="button"
                onClick={() => choose(id)}
              >
                Select
              </button>
              <button
                className={button}
                type="button"
                onClick={() => run({ remove: id })}
              >
                Delete
              </button>
            </>
          )}
        </div>
      ))}
    </fieldset>
  );
}
