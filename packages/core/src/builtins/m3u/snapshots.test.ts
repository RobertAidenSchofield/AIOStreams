import test, { type TestContext } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, rm, readFile } from 'node:fs/promises';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { gzipSync } from 'node:zlib';
import { SnapshotStore, SnapshotFull } from './snapshots.js';

async function fixture(t: TestContext) {
  const path = await mkdtemp(join(tmpdir(), 'onda-test-'));
  t.after(() => rm(path, { recursive: true, force: true }));
  const store = new SnapshotStore(path, 'fixture-secret');
  const playlist = Buffer.from(
    '#EXTM3U\n#EXTINF:-1 tvg-id="news",News\nhttps://example.invalid/private-token\n'
  );
  const guide = Buffer.from(
    '<tv><programme channel="news" start="20261228120000 +0000" stop="20261228130000 +0000"><title>Noon</title></programme></tv>'
  );
  const pair = Buffer.concat([playlist, gzipSync(guide)]);
  const save = () => store.save('alice', pair, playlist.length, 8192, 8192);
  return { store, path, save, playlist, guide, pair };
}

test('encrypted pair survives restart and an uploaded gzip guide reads as XML', async (t) => {
  const { path, save, playlist, guide } = await fixture(t);
  const id = await save();
  const after = new SnapshotStore(path, 'fixture-secret');
  const ref = after.ref('alice', id);
  assert.deepEqual(
    (await after.list('alice')).map((i) => i.id),
    [id]
  );
  assert.deepEqual(await after.read(ref, 'playlist', 8192), playlist);
  assert.deepEqual(await after.read(ref, 'guide', 8192), guide);
  const raw = await readFile(
    join(path, ref.split(':')[1].split('/')[0], id[0], id, 'playlist')
  );
  assert(!raw.includes('private-token'));
});

test('another configuration cannot list, resolve or delete a copied ID', async (t) => {
  const { store, save } = await fixture(t);
  const id = await save();
  assert.deepEqual(await store.list('bob'), []);
  await assert.rejects(store.read(store.ref('bob', id), 'playlist', 8192));
  await assert.rejects(store.remove('bob', id));
  assert(await store.exists(store.ref('alice', id)));
  assert.throws(() => store.ref('alice', '../' + id));
});

test('concurrent writes enforce quota and stale deletes cannot remove replacements', async (t) => {
  const { store, save } = await fixture(t);
  const results = await Promise.allSettled(Array.from({ length: 5 }, save));
  assert.equal(results.filter((x) => x.status === 'fulfilled').length, 4);
  assert(
    results.some(
      (x) => x.status === 'rejected' && x.reason instanceof SnapshotFull
    )
  );
  const [{ id }] = await store.list('alice');
  await store.remove('alice', id);
  assert(!(await store.exists(store.ref('alice', id))));
  const next = await save();
  assert.notEqual(next, id);
  await assert.rejects(store.remove('alice', id));
  assert(await store.exists(store.ref('alice', next)));
});

test('reject missing programmes, invalid split and oversized expanded XML before persistence', async (t) => {
  const { store, playlist, pair } = await fixture(t);
  await assert.rejects(store.save('alice', pair, -1, 8192, 8192));
  await assert.rejects(
    store.save(
      'alice',
      Buffer.concat([playlist, Buffer.from('<tv/>')]),
      playlist.length,
      8192,
      8192
    )
  );
  await assert.rejects(
    store.save(
      'alice',
      Buffer.concat([playlist, gzipSync(Buffer.alloc(32768))]),
      playlist.length,
      8192,
      4096
    )
  );
  assert.deepEqual(await store.list('alice'), []);
});
