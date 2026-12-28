import { join } from 'node:path';
import { config } from '../../config/index.js';
import { getDataFolder } from '../../utils/general.js';
import { SnapshotStore } from './snapshots.js';

export const m3uUploads = () =>
  new SnapshotStore(
    join(getDataFolder(), 'm3u-uploads'),
    config.bootstrap.secretKey
  );
