import express, { Router } from 'express';
import {
  config,
  m3uUploads,
  snapshotLimit,
  SnapshotFull,
  UserRepository,
} from '@aiostreams/core';
import { userApiRateLimiter } from '../../middlewares/ratelimit.js';
import { resolveConfigCredentials } from '../../utils/basic-auth.js';

const router: Router = Router();
router.use(userApiRateLimiter);
router.use(async (req, res, next) => {
  res.set('Cache-Control', 'no-store');
  if (req.get('X-Onda-Upload') !== '1') {
    res.sendStatus(400);
    return;
  }
  try {
    const credentials = await resolveConfigCredentials(req, res, {
      allowEncrypted: false,
    });
    // A session cookie may have switched configurations in another tab.
    if (
      !credentials ||
      (!req.get('Authorization') &&
        req.get('X-Onda-Config') !== credentials.uuid)
    ) {
      res.sendStatus(401);
      return;
    }
    await UserRepository.verifyUser(credentials.uuid, credentials.password);
    res.locals.uploadOwner = credentials.uuid;
    next();
  } catch {
    res.sendStatus(401);
  }
});

router.get('/', async (_req, res) => {
  try {
    res.json(await m3uUploads().list(res.locals.uploadOwner));
  } catch {
    res.sendStatus(503);
  }
});

router.post(
  '/',
  express.raw({
    type: 'application/octet-stream',
    inflate: false,
    limit: snapshotLimit,
  }),
  async (req, res) => {
    if (!req.is('application/octet-stream') || !Buffer.isBuffer(req.body)) {
      res.sendStatus(415);
      return;
    }
    try {
      const settings = config.builtins.m3u;
      const id = await m3uUploads().save(
        res.locals.uploadOwner,
        req.body,
        Number(req.get('X-Playlist-Bytes')),
        settings.playlistMaxBytes,
        settings.guideMaxBytes
      );
      res.status(201).json({ id });
    } catch (error) {
      res.sendStatus(error instanceof SnapshotFull ? 409 : 422);
    }
  }
);

router.delete('/:id', async (req, res) => {
  try {
    await m3uUploads().remove(res.locals.uploadOwner, req.params.id);
    res.sendStatus(204);
  } catch {
    res.sendStatus(404);
  }
});

export default router;
