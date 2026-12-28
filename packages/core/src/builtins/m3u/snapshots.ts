import {
  createHmac,
  randomBytes,
  createCipheriv,
  createDecipheriv,
} from 'node:crypto';
import {
  mkdir,
  writeFile,
  readFile,
  stat,
  readdir,
  rename,
  rm,
} from 'node:fs/promises';
import { join } from 'node:path';
import { gunzip } from 'node:zlib';
import { promisify } from 'node:util';
import { previewFiles } from './preview.js';

const unpack = promisify(gunzip);
const MiB = 1024 * 1024;
export const snapshotLimit = 12 * MiB;
const slots = ['0', '1', '2', '3'];
const idPattern = /^[0-3]-[a-f0-9]{48}$/;
const reference = /^onda-upload:([a-f0-9]{64})\/([0-3]-[a-f0-9]{48})$/;
type Kind = 'playlist' | 'guide';
export class SnapshotFull extends Error {}

async function expand(bytes: Buffer, limit: number) {
  if (!bytes.length || bytes.length > limit)
    throw new Error('Invalid source size');
  return bytes[0] === 31 && bytes[1] === 139
    ? unpack(bytes, { maxOutputLength: limit })
    : bytes;
}
async function* chunks(bytes: Buffer, lines = false) {
  const decoder = new TextDecoder();
  let pending = '';
  for (let at = 0; at < bytes.length; at += 16384) {
    const text = decoder.decode(bytes.subarray(at, at + 16384), {
      stream: true,
    });
    if (!lines) {
      yield text;
      continue;
    }
    const parts = (pending + text).split(/\r?\n/);
    pending = parts.pop()!;
    if (pending.length > 65536) throw new Error('Long line');
    yield* parts;
  }
  yield pending + decoder.decode();
}

// IDs in user settings have no filesystem authority. Resolve inside the
// authenticated configuration's namespace before creating an internal manifest.
export class SnapshotStore {
  constructor(
    private root: string,
    private secret: string
  ) {}
  private key(context: string) {
    return createHmac('sha256', this.secret)
      .update('onda/m3u/' + context)
      .digest();
  }
  private owner(uuid: string) {
    if (!uuid || !this.secret) throw new Error('Saved configuration required');
    return this.key('owner/' + uuid).toString('hex');
  }
  ref(uuid: string, id: string) {
    if (!idPattern.test(id)) throw new Error('Invalid upload ID');
    return 'onda-upload:' + this.owner(uuid) + '/' + id;
  }
  private path(ref: string) {
    const parts = reference.exec(ref);
    if (!parts) throw new Error('Invalid upload');
    return join(this.root, parts[1], parts[2][0], parts[2]);
  }
  async exists(ref: string) {
    try {
      return (await stat(this.path(ref))).isDirectory();
    } catch {
      return false;
    }
  }
  private seal(ref: string, kind: Kind, data: Buffer) {
    const iv = randomBytes(12);
    const cipher = createCipheriv(
      'aes-256-gcm',
      this.key(ref + '/' + kind),
      iv
    );
    const payload = Buffer.concat([cipher.update(data), cipher.final()]);
    return Buffer.concat([iv, cipher.getAuthTag(), payload]);
  }
  async read(ref: string, kind: Kind, max: number) {
    const data = await readFile(join(this.path(ref), kind));
    const decipher = createDecipheriv(
      'aes-256-gcm',
      this.key(ref + '/' + kind),
      data.subarray(0, 12)
    );
    decipher.setAuthTag(data.subarray(12, 28));
    const bytes = Buffer.concat([
      decipher.update(data.subarray(28)),
      decipher.final(),
    ]);
    return expand(bytes, Math.min(max, (kind === 'playlist' ? 8 : 64) * MiB));
  }
  async save(
    uuid: string,
    payload: Buffer,
    split: number,
    playlistLimit: number,
    guideLimit: number
  ) {
    if (
      !Number.isSafeInteger(split) ||
      split <= 0 ||
      split >= payload.length ||
      payload.length > snapshotLimit
    )
      throw new Error('Invalid upload');
    const playlist = payload.subarray(0, split);
    const guide = payload.subarray(split);
    const preview = await previewFiles(
      chunks(await expand(playlist, Math.min(playlistLimit, 8 * MiB)), true),
      chunks(await expand(guide, Math.min(guideLimit, 64 * MiB)))
    );
    if (!preview.guide.channels.size) throw new Error('Missing programmes');
    const home = join(this.root, this.owner(uuid));
    await mkdir(home, { recursive: true, mode: 0o700 });
    for (const slot of slots) {
      const dir = join(home, slot);
      try {
        await mkdir(dir, { mode: 0o700 });
      } catch (e) {
        if ((e as NodeJS.ErrnoException).code === 'EEXIST') continue;
        throw e;
      }
      const id = slot + '-' + randomBytes(24).toString('hex');
      const ref = this.ref(uuid, id);
      const temp = join(dir, 'pending');
      try {
        await mkdir(temp, { mode: 0o700 });
        for (const kind of ['playlist', 'guide'] as const)
          await writeFile(
            join(temp, kind),
            this.seal(ref, kind, kind === 'playlist' ? playlist : guide),
            { mode: 0o600 }
          );
        await rename(temp, this.path(ref));
        return id;
      } catch (e) {
        await rm(dir, { recursive: true, force: true });
        throw e;
      }
    }
    throw new SnapshotFull();
  }
  async list(uuid: string) {
    const home = join(this.root, this.owner(uuid));
    const result = [];
    for (const slot of slots) {
      try {
        const id = (await readdir(join(home, slot))).find((name) =>
          idPattern.test(name)
        );
        if (id)
          result.push({
            id,
            created: (await stat(this.path(this.ref(uuid, id)))).mtimeMs,
          });
      } catch (e) {
        if ((e as NodeJS.ErrnoException).code !== 'ENOENT') throw e;
      }
    }
    return result;
  }
  async remove(uuid: string, id: string) {
    const ref = this.ref(uuid, id);
    // Rename the exact generation first so a stale delete cannot remove a replacement.
    const dir = join(this.root, this.owner(uuid), id[0]);
    const trash = join(this.root, this.owner(uuid), 'deleted-' + id);
    await rename(this.path(ref), trash);
    await rm(trash, { recursive: true, force: true });
    await rm(dir, { recursive: true, force: true });
  }
}
