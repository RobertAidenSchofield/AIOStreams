# Onda Live TV implementation

[RobertAidenSchofield/AIOStreams](https://github.com/RobertAidenSchofield/AIOStreams/tree/onda-android-tv) · Branch `onda-android-tv` · Baseline `c7c890b`

## What works in this revision

The fork already has a built-in M3U provider. It reads a channel playlist, discovers XMLTV guide URLs or accepts explicit ones, handles gzip, groups channels and caches schedules. The server exposes the results through its existing Live TV routes. A channel can still play without guide data.

This revision adds **Guide ID overrides** to the M3U preset. Use it when the channel plays but shows the wrong programme or has no schedule because the provider uses different identifiers. It changes schedule selection only. It leaves stream URLs, channel identifiers and the Android player unchanged. Deploy the updated server to expose the new option. No new APK is required for this setting.

## Configure a source

1. Open the configuration for a test profile and add or edit the built-in **M3U** addon.
2. In **Playlist**, enter the HTTPS URL of an authorized extended M3U channel list. A single HLS media manifest is a playback URL, not a lineup.
3. Leave **Guides** empty to use the playlist header. To replace those guides, enter one or more XMLTV URLs, separated by commas. Both `.xml` and gzip-compressed `.xml.gz` feeds are supported. Start with one guide.
4. Save and open Live TV. If hidden, check **Settings → Browsing → Live TV** and enable the home and navigation option. Allow time for a large guide to load.
5. For an incorrect listing, compare the playlist's `tvg-id` with the XMLTV `channel id`. Enter the correction in **Guide ID overrides**, save and reload the guide. Remove the rule to restore automatic selection.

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

The built-in manifest path contains URL-safe base64 JSON. Anyone with the path can recover its contents. Treat manifest links and provider URLs as credentials. Exclude them from logs, screenshots, support exports and Git. Use synthetic fixtures in CI.

## Verification and rollout

Six focused Node tests passed with synthetic data. Strict TypeScript checking passed for the test and its imported parser and matching modules. Full workspace compilation, server integration, gzip over HTTP, real streams, Oracle deployment and device playback remain unverified.

From the repository root with the pinned pnpm version, run the following before deployment.

```sh
pnpm install --frozen-lockfile
pnpm --filter @aiostreams/core exec node --import tsx --test src/builtins/m3u/matching.test.ts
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

1. **Source preview and diagnostics.** Add a test action showing channel count, groups, matched channels, ambiguous names and missing IDs. Provide a searchable correction picker that writes the existing field. Never display provider tokens. Prove that preview and saved playback use the same matching code.
2. **Private source management.** Add authenticated M3U and XMLTV file uploads alongside URL input. Enforce ownership per account, bounded decompression, safe XML handling and destination checks on every redirect. Store provider credentials behind opaque source IDs. Verify that another account cannot read or refresh a source.
3. **Guide and playback.** Extend the existing Live TV view with a time grid, Now/Next, favourites and a return-to-live action. Keep focus stable during refresh. Use browser HLS support for compatible streams and the native Onda path on Android TV. Test codec, CORS and required-header failures separately. A browser port of the native engine is a separate project.
4. **Release gate.** Test recovery from network loss and expired links, memory use on 32-bit devices and fast channel changes. Publish a new APK only when Android changes require it. Record the tested server revision, device models and playback results in the release notes.
