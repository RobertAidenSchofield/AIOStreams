# Onda Live TV implementation

[RobertAidenSchofield/AIOStreams](https://github.com/RobertAidenSchofield/AIOStreams/tree/onda-android-tv) · Branch `onda-android-tv` · Baseline `c7c890b`

## What works in this revision

The fork already has a built-in M3U provider. It reads a channel playlist, discovers XMLTV guide URLs or accepts explicit ones, handles gzip, groups channels and caches schedules. The server exposes the results through its existing Live TV routes. A channel can still play without guide data.

This revision adds **Guide ID overrides** to the M3U preset. Use it when the channel plays but shows the wrong programme or has no schedule because the provider uses different identifiers. It changes schedule selection only. It leaves stream URLs, channel identifiers and the Android player unchanged. Deploy the updated server and configuration frontend together for the field and local file preview. No new APK is required for this setting.

## Find a match and its broadcast

Open **Live TV → Match scores**. **All Sports** starts with 23 competitions across every sport in the catalog and adds the leagues of teams and competitions you follow. Live games appear first, then **My Teams**, then the remaining games by league. Each game appears once. Choose **Following** to see only your teams and leagues. Use **Leagues** to browse all 159 competitions, follow one or open its standings.

Choose **Yesterday**, **Today** or **Upcoming**. Upcoming opens tomorrow and lets you select any of the next seven days. Use **Live** to narrow today's scores to games in progress. Search matches by team, abbreviation, competition, venue, broadcaster or channel. **On my channels** shows games with a match in the saved lineup. The results can grow as the guide scan progresses.

- The authenticated `GET /LiveTv/Scores` route requests one competition and calendar date from ESPN and shares results for 30 seconds. The active board refreshes live games every 30 seconds. Leagues with no games refresh less often. Coverage varies by competition.
- Only the league and date go to the score provider. The web app reads the signed-in viewer's channel list and associated guide from the fork, scanning 100 channels per page. Use **Pause search** to stop after the current request. **Search again** helps when a new XMLTV guide was still loading.
- Both teams must match whole words or aliases. Shared terms are removed. A listing must end after kickoff and start between three hours before and 90 minutes after kickoff. Title and subtitle matches rank above descriptions and channel names. The closest start wins ties. The XMLTV reader includes nonduplicate sub-titles in programme titles because providers often put team names there.
- **Watch live** on a card opens the top channel when the programme title or subtitle matches. Open the card to compare other channels, add a live broadcast to Multiview, follow teams or read game details. For a future game, use the guide to set a reminder. An EPG match is a suggestion. Regional feeds, postponed games, abbreviations and outdated guide files can produce incorrect or missing results. Check the displayed programme before tuning.

## Watch multiple channels

1. Select **+ Multiview** beside a broadcast result or open **Live TV → Multiview**. In the channel picker, search names, numbers and current programmes. **Load more channels** extends the search.
2. Select two to four distinct channels and press **Multiview**. The normal player closes. Streams start muted. Use **Listen** to move sound to one tile, **Mute** to silence it and the channel title to open the regular player.
3. Remove a tile with × or choose **Edit channels** to change the selection. Leaving the grid releases the tile players. A tile that fails offers **Retry** and **Open player**.

This is browser playback using HTML video and native HLS or hls.js. The grid does not run multiple native Onda Engine sessions. It skips sources that require custom request headers or an app-only engine. Playback depends on CORS, supported codecs, available decoders, bandwidth and the provider's concurrent stream allowance. Start with two feeds on low-memory hardware. No Android APK was rebuilt for this change.

## Guide changes

The existing guide, favourites, Now and Next listings and channel controls remain in place. Narrow screens now offer **Guide** beside **Channels**. Tap a programme to inspect it, then choose Watch, Remind me or Play when available. Tapping the channel label tunes live. **Now** returns to today's current time on the selected row. Guide queries and timeline widths now follow local midnight on 23-hour and 25-hour days.

## Upload a playlist and guide

Choose uploads when you have files on hand. For automatic guide updates, use the URL setup below. Both paths use the same M3U provider, channel corrections and playback routes.

1. Save and open a configuration. In its **M3U** addon, open **Upload, preview and match channels**. Choose an authorized M3U or M3U8 lineup and one XMLTV file, optionally gzipped.
2. Select **Check matches**. This step reads files locally. Review the channel count and use **Match** for incorrect listings.
3. Select **Upload and select pair**. This sends both files to the server immediately. Closing the editor does not cancel storage. The pair replaces source URLs in the editor. Save a copy of any previous URLs before switching.
4. Select **Install** or **Update**, save the configuration, then open Live TV. A pair contains one playlist and one fixed guide. The uploaded guide takes precedence over playlist header URLs.
5. When the guide expires, upload and select a fresh pair. Save the addon and configuration, verify the new lineup, then use **Manage uploads** to delete the old pair. Each upload receives a new channel namespace, so check any favourites or reminders. To switch back, select **Switch to URLs** and enter the source addresses.

### Storage and access

- Each saved configuration can keep four pairs. Both files together must fit in 12 MiB before expansion. Expanded limits are 8 MiB for the playlist and 64 MiB for XMLTV. Lower server limits still apply. The guide needs at least one dated programme.
- **Manage uploads** lists timestamps and shortened IDs. A configuration login or a valid configuration session is required. Only delete pairs no longer used by any addon. Deleting a pair removes both source files immediately. Previously delivered stream links and cached programme data may persist.
- Storage lives under `m3u-uploads` in the instance data folder. Mount persistent writable storage, share it between server replicas, and back up the instance secret separately. Changing the secret makes existing pairs inaccessible. The original files are encrypted at rest. Parsed channel lineups use memory, while the regular XMLTV schedule cache can still store programme data.
- The configuration stores an opaque pair ID. Copying settings to a different configuration does not copy the files. Protect all manifest links as credentials. Remove pairs before deleting their configuration. Automatic orphan cleanup is pending.
- On staging, verify the reverse proxy accepts 12 MiB requests on `/api/v1/m3u-uploads`. Exercise anonymous rejection, a second configuration, stale session cookies, restart recovery, quota handling and deletion. Monitor disk usage across configurations.

## Configure a URL source

1. Open the configuration for a test profile and add or edit the built-in **M3U** addon.
2. In **Playlist**, enter the HTTPS URL of an authorized extended M3U channel list. A single HLS media manifest is a playback URL, not a lineup.
3. Leave **Guides** empty to use the playlist header. To replace those guides, enter one or more XMLTV URLs, separated by commas. Both `.xml` and gzip-compressed `.xml.gz` feeds are supported. Start with one guide.
4. Save and open Live TV. If hidden, check **Settings → Browsing → Live TV** and enable the home and navigation option. Allow time for a large guide to load.
5. For an incorrect listing, compare the playlist's `tvg-id` with the XMLTV `channel id`. Enter the correction in **Guide ID overrides**, save and reload the guide. Remove the rule to restore automatic selection.

### Preview and correct channels before saving

Open **Upload, preview and match channels** in the M3U install or edit dialog. Choose one extended M3U or M3U8 playlist and one XMLTV or gzipped XMLTV file. Select **Check matches**. The preview processes local copies in the browser without requesting any URLs in either file. It does not upload files or replace the configured URLs.

1. Check the channel and group counts. Multiple stream addresses with the same playlist ID and name count as one channel.
2. Enable **Only show channels needing review** to find unmatched channels, ambiguous names and channels without IDs. A name shared by more than one guide channel can still produce a match. Review that match before saving.
3. Choose **Match**, search by XMLTV name or ID and select the correct entry. This changes the existing **Guide ID overrides** field for every channel sharing that playlist ID. Channels with no ID cannot be manually mapped. Use **Use automatic matching** to remove a correction.
4. Check the updated count and select **Install** or **Update** to keep your changes. Verify the result against the server after its guide has refreshed.

The local preview accepts up to 8 MiB of playlist data and 64 MiB of guide data, including after decompression. It looks for any dated programme in the selected file. The live service filters dates, can consult multiple guides and may be using a cached revision. A successful match confirms an identifier, not stream availability or a current schedule.

### Worked example

These sample addresses are placeholders. For a live smoke test, use a reachable source and programme times covering the current hour.

```m3u
#EXTM3U x-tvg-url="https://example.invalid/guide.xml.gz"
#EXTINF:-1 tvg-id="News-Old" group-title="News",Local News
https://example.invalid/live.m3u8
```

```xml
<tv>
  <channel id="news.us"><display-name>Regional News</display-name></channel>
  <programme channel="news.us" start="20261228120000 -0500" stop="20261228123000 -0500">
    <title>Noon &amp; Weather</title>
  </programme>
</tv>
```

Enter `News-Old=news.us`. The expected result is **Local News** in the News group with **Noon & Weather** at 17:00 UTC on December 28, 2026. Selecting it still opens the original HLS stream.

- Multiple corrections use `News-Old=news.us, kids-east=kids.xml`. Each source ID may occur once. The field accepts up to 32 pairs and 1,024 characters. Commas and equals signs are reserved.
- Matching ignores case. Use the full source ID including any suffix such as `@HD`. Channels without a source ID retain automatic name matching.
- Explicit rules choose the first available guide with programmes for the target ID. A missing target leaves the schedule blank to avoid showing the wrong regional feed.
- Without a rule, automatic matching checks the full ID across guides, then the ID without a recognized quality suffix, then normalized names.

## Implementation map

| Location | Responsibility |
| --- | --- |
| `packages/core/src/presets/m3u.ts` | Expose the optional field, validate pairs and omit empty overrides from the manifest. |
| `packages/core/src/builtins/m3u/addon.ts` | Validate incoming configuration, request corrected IDs and select schedules. |
| `packages/core/src/builtins/m3u/matching.ts` | Parse rules and resolve channels. Include extra IDs in the large-guide filter and cache key without modifying the shared playlist. |
| `packages/core/src/builtins/m3u/guide.ts` | Retain the existing guide reader, storage and exported matching functions. |
| `packages/core/src/builtins/m3u/matching.test.ts` | Exercise the playlist and XMLTV parsers, mapping precedence, validation and independent filters. |
| `packages/core/src/builtins/m3u/preview.ts` and `preview.test.ts` | Build a local channel index, flag ambiguous names and apply corrections with the shared matcher. |
| `packages/frontend/src/components/menu/addons/_components/m3u-preview.tsx` and `addon-modal.tsx` | Load the preview in the M3U dialog, read bounded files and write chosen IDs into the existing form. |
| `packages/core/src/builtins/m3u/snapshots.ts` and `uploads.ts` | Validate pairs, enforce limits, encrypt files and scope references to the saved configuration. |
| `packages/server/src/routes/api/m3u-uploads.ts` | Authenticate list, upload and delete requests. No raw download endpoint is exposed. |
| `packages/frontend/src/components/menu/addons/_components/m3u-storage.tsx` | Select a new or stored pair, manage slots and return to URL mode. |
| `packages/core/src/builtins/m3u/sports.ts` and `sports.test.ts` | Parse scoreboards and rank likely broadcasts by team text and kickoff. |
| `packages/server/src/routes/jellyfin/scores.ts` and `livetv.ts` | Restrict scoreboard requests and cache responses behind the signed-in Live TV API. |
| `packages/web/src/app/live-tv/_components/sports-hub.tsx` and `multiview.tsx` | Display fixtures, scan the guide, select feeds and control independent video tiles. |
| `packages/web/src/app/live-tv/_components/guide-time.ts` and `guide.tsx` | Keep the selected row and current time visible across different screen widths and local day lengths. |

The built-in manifest path contains URL-safe base64 JSON. Anyone with the path can recover its contents. Treat manifest links and provider URLs as credentials. Exclude them from logs, screenshots, support exports and Git. Use synthetic fixtures in CI.

## Verification and rollout

Twenty-one focused Node tests passed, including seven new sports and guide tests. A historical ESPN NBA response yielded five games. In an isolated browser simulation, a fixture resolved across two synthetic guide pages. Four simulated video elements started, switched audio without restarting and released resources on removal and exit. The compact guide test confirmed reminder selection, focus restoration and the Watch action. These simulations used substitute media and app services. They did not decode live streams.

 Strict TypeScript checks covered the parser, matcher, preview and storage tests. An isolated jsdom and Express check exercised local matching, upload, listing and deletion with simulated credentials. A separate addon check followed an encrypted pair through the manifest and catalog to a current programme and HLS URL, then verified that deletion blocked a cached lookup. These checks used substitutes for database caching and authentication. Full workspace compilation, production authentication, real playback, Oracle deployment and device testing remain outstanding.

From the repository root with the pinned pnpm version, run the following before deployment.

```sh
pnpm install --frozen-lockfile
pnpm --filter @aiostreams/core exec node --import tsx --test src/builtins/m3u/matching.test.ts src/builtins/m3u/preview.test.ts src/builtins/m3u/snapshots.test.ts src/builtins/m3u/sports.test.ts
pnpm --filter @aiostreams/core exec node --import tsx --test ../web/test/guide-time.test.ts
pnpm build
pnpm --filter @aiostreams/core test
```

1. Build a staging image from the fork. Record the current Oracle image digest and back up the configuration before rollout. No database migration is introduced here.
2. Use two test profiles with the same playlist. Apply a correction to only one. Check the correct programme in each profile after save, reload and cache refresh. Repeat with a guide above 3,000 channels and a gzip source.
3. Test an unavailable guide, malformed pairs and an unknown target. Confirm that channels remain playable when listings disappear. Check local display time across a daylight-saving transition.
4. Verify web HLS playback and Android TV playback on ARMv7 and ARM64. Change channels repeatedly, return to the guide and check that focus returns to the previous channel. Verify a movie still plays.
5. Promote the tested image only after these checks. To roll back one mapping, clear the field. For a server regression, restore the previous image and saved configuration.

Keep default refresh intervals initially. Inspect `BUILTIN_M3U_LINEUP_TTL` and `BUILTIN_M3U_GUIDE_TTL` before changing refresh frequency. A stale guide and a mismatched ID require different fixes.

## Next implementation milestones

1. **Validate production behaviour.** Exercise the install and edit dialogs in a staging build. Compare local preview results with the saved lineup across time zones, multiple guides and cached updates. Test on a low-memory browser before increasing file limits.
2. **Storage lifecycle.** Add cleanup after configuration deletion, recovery for interrupted writes, total instance quota monitoring and a migration path for source changes. Test under concurrent uploads on the deployment hardware.
3. **Sports and Multiview.** Verify the integrated score route on the deployed server and compare recommendations with a current authorized guide. Test two and four real streams, single-source audio, recovery and remote focus. Measure memory and dropped frames before deciding native Android tile limits. Keep the existing single-player route as a fallback.
4. **Release gate.** Test recovery from network loss and expired links, memory use on 32-bit devices and fast channel changes. Publish a new APK only when Android changes require it. Record the tested server revision, device models and playback results in the release notes.
