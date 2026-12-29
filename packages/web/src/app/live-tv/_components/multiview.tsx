import React from 'react';
import { t } from '@lingui/core/macro';
import { BarButton } from '@/components/filter-bar';
import { useSession } from '@/lib/jellyfin/session';
import { requestPlaybackInfo } from '@/lib/jellyfin/playback-info';
import type { BaseItemDto } from '@/lib/jellyfin/types';
import { directUrl, needsAppPlayer, requiredHeaders } from '@/lib/playback/stream';
import { playableSources } from '@/lib/playback/sources';
import { usePageShown } from '@/lib/page-shown';
import { usePlayerPage } from '@/app/player/page';
import { settings } from '@/lib/settings';
import {
  closeNativeMultiview,
  hasNativeMultiview,
  isLocalIptvId,
  openNativeMultiview,
  retryNativeMultiviewTile,
  setNativeMultiviewAudio,
  useNativeMultiviewState,
  type NativeMultiviewTileSpec,
} from '@/lib/iptv/native';
import { cn } from '@aiostreams/ui/core/styling';

function BrowserTile({
  channel,
  audible,
  listen,
  open,
  remove,
}: {
  channel: BaseItemDto;
  audible: boolean;
  listen(): void;
  open(): void;
  remove(): void;
}) {
  const { client, user } = useSession();
  const video = React.useRef<HTMLVideoElement>(null);
  const [attempt, retry] = React.useReducer((n: number) => n + 1, 0);
  const [failed, setFailed] = React.useState(false);
  const [paused, setPaused] = React.useState(false);
  const id = channel.Id!;
  React.useEffect(() => {
    const el = video.current!;
    let gone = false;
    let hls: { destroy(): void } | undefined;
    setFailed(false);
    setPaused(false);
    const fail = () => {
      if (!gone) setFailed(true);
    };
    el.addEventListener('error', fail);
    async function start() {
      const info = await requestPlaybackInfo(client, user.Id!, id, {
        full: true,
        refresh: attempt > 0,
      });
      if (gone) return;
      const source = playableSources(info).find(
        (s) => !needsAppPlayer(s) && !s.aiostreams?.usenet
      );
      if (!source) throw new Error();
      const url = directUrl(client, id, source);
      if (
        (/\.m3u8?(?:[?#]|$)/i.test(url) ||
          /^(m3u8?|hls)$/i.test(source.Container ?? '')) &&
        !el.canPlayType('application/vnd.apple.mpegurl')
      ) {
        const { default: Hls } = await import('hls.js/light');
        if (gone) return;
        if (!Hls.isSupported()) throw new Error();
        const engine = new Hls({
          startPosition: -1,
          capLevelToPlayerSize: true,
          maxBufferLength: 12,
          maxMaxBufferLength: 24,
          backBufferLength: 5,
        });
        hls = engine;
        engine.on(Hls.Events.ERROR, (_, data) => {
          if (data.fatal) fail();
        });
        engine.loadSource(url);
        engine.attachMedia(el);
      } else el.src = url;
      void el.play().catch(() => {
        if (!gone) setPaused(true);
      });
    }
    void start().catch(fail);
    return () => {
      gone = true;
      el.removeEventListener('error', fail);
      hls?.destroy();
      el.pause();
      el.removeAttribute('src');
      el.load();
    };
  }, [client, user.Id, id, attempt]);
  return (
    <div
      className={cn(
        'relative min-h-0 min-w-0 overflow-hidden rounded-xl border-2 bg-black',
        audible ? 'border-brand-500' : 'border-white/10'
      )}
    >
      <video
        className="h-full w-full object-contain"
        aria-label={channel.Name ?? t`Channel`}
        ref={video}
        muted={!audible}
        playsInline
        autoPlay
        onPlaying={() => setPaused(false)}
        onPause={() => setPaused(true)}
      />
      <div className="absolute inset-x-0 top-0 flex items-center gap-2 bg-gradient-to-b from-black/90 p-2 pb-5">
        <button
          type="button"
          className="min-w-0 flex-1 truncate text-start text-sm font-semibold"
          onClick={open}
        >
          {channel.Name}
        </button>
        <button
          type="button"
          className="rounded-full bg-black/70 px-3 py-1 text-xs"
          aria-pressed={audible}
          onClick={listen}
        >
          {audible ? t`Mute` : t`Listen`}
        </button>
        <button
          type="button"
          aria-label={t`Remove channel`}
          className="rounded-full bg-black/70 px-2 py-1"
          onClick={remove}
        >
          ×
        </button>
      </div>
      {(failed || paused) && (
        <div className="absolute inset-x-0 bottom-1 flex flex-wrap items-center justify-center gap-2 bg-black/80 p-1 text-sm">
          {failed ? (
            <>
              <span>{t`Stream unavailable in Multiview`}</span>
              <BarButton onClick={retry}>{t`Retry`}</BarButton>
              <BarButton onClick={open}>{t`Open player`}</BarButton>
            </>
          ) : (
            <BarButton
              onClick={() =>
                void video.current?.play().catch(() => setFailed(true))
              }
            >{t`Play`}</BarButton>
          )}
        </div>
      )}
    </div>
  );
}

/**
 * Transparent overlay grid driving native Android Onda Engine (or ExoPlayer fallback)
 * multiview sessions directly beneath the WebView/Renderer surface.
 */
function NativeMultiviewGrid({
  channels,
  remove,
  open,
}: {
  channels: BaseItemDto[];
  remove: (channel: BaseItemDto) => void;
  open: (channel: BaseItemDto) => void;
}) {
  usePlayerPage(true);
  const { client, user } = useSession();
  const state = useNativeMultiviewState();
  const [sound, setSound] = React.useState<string | null>(
    () => channels[0]?.Id ?? null
  );
  const [controlsShown, setControlsShown] = React.useState(true);
  const channelKey = channels.map((c) => c.Id).join('|');

  React.useEffect(() => {
    if (sound && !channels.some((c) => c.Id === sound)) {
      const next = channels[0]?.Id ?? null;
      setSound(next);
      setNativeMultiviewAudio(next);
    }
  }, [channelKey, channels, sound]);

  React.useEffect(() => {
    let cancelled = false;
    async function launch() {
      const specs: NativeMultiviewTileSpec[] = await Promise.all(
        channels.map(async (c, i) => {
          const id = c.Id!;
          const audible = sound ? sound === id : i === 0;
          if (isLocalIptvId(id)) {
            return { id, itemId: id, audible };
          }
          try {
            const info = await requestPlaybackInfo(client, user.Id!, id, {
              full: true,
            });
            const source = playableSources(info).find(
              (s) => !s.aiostreams?.usenet && !s.aiostreams?.torrent
            );
            if (!source) return { id, audible };
            return {
              id,
              url: directUrl(client, id, source),
              headers: requiredHeaders(source),
              audible,
            };
          } catch {
            return { id, audible };
          }
        })
      );
      if (cancelled) return;
      const readAhead = Math.min(
        settings.player.ondaReadAheadSeconds.read(),
        channels.length > 1 ? 8 : 15
      );
      openNativeMultiview(specs, {
        readAheadSeconds: readAhead,
        standbyReconnect: false,
      });
    }
    void launch();
    return () => {
      cancelled = true;
      closeNativeMultiview();
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps -- reopen native grid only when tile membership changes
  }, [channelKey, client, user.Id]);

  const toggleSound = (id: string) => {
    const next = sound === id ? null : id;
    setSound(next);
    setNativeMultiviewAudio(next);
  };

  return (
    <div
      data-ui="multiview"
      data-native="true"
      data-nav-start
      className={cn(
        'fixed inset-0 z-20 grid bg-transparent',
        channels.length === 1
          ? 'grid-cols-1 grid-rows-1'
          : channels.length === 2
            ? 'grid-cols-1 grid-rows-2 landscape:grid-cols-2 landscape:grid-rows-1'
            : 'grid-cols-2 grid-rows-2'
      )}
    >
      {channels.map((c) => {
        const id = c.Id!;
        const audible = sound === id;
        const tile = state?.tiles.find((entry) => entry.id === id);
        const statusLabel = tile?.failure
          ? t`Unavailable`
          : tile?.reconnecting
            ? t`Reconnecting`
            : tile?.buffering
              ? t`Buffering…`
              : (tile?.engine ?? t`Onda Engine`);
        const res =
          tile?.width && tile?.height ? `${tile.height}p` : undefined;
        return (
          <div
            key={id}
            className={cn(
              'relative min-h-0 min-w-0 border-2 bg-transparent transition-colors',
              audible ? 'border-brand-400' : 'border-white/15'
            )}
            onClick={() => setControlsShown((v) => !v)}
          >
            {controlsShown && (
              <div
                className="absolute inset-x-0 top-0 flex flex-wrap items-center gap-2 bg-gradient-to-b from-black/85 via-black/45 to-transparent p-2.5 pb-6"
                onClick={(e) => e.stopPropagation()}
              >
                <button
                  type="button"
                  className="min-w-0 flex-1 truncate text-start text-sm font-semibold text-white drop-shadow"
                  onClick={() => {
                    closeNativeMultiview();
                    open(c);
                  }}
                >
                  {audible ? '♫ ' : ''}
                  {c.Name}
                </button>
                <span className="rounded-full bg-black/75 px-2.5 py-0.5 text-[11px] font-medium text-white/90">
                  {statusLabel}
                  {res ? ` · ${res}` : ''}
                  {tile && tile.reconnects > 0
                    ? ` · ${tile.reconnects}↻`
                    : ''}
                </span>
                <button
                  type="button"
                  className={cn(
                    'rounded-full px-3 py-1 text-xs font-medium',
                    audible
                      ? 'bg-brand-600 text-white'
                      : 'bg-black/75 text-white/90 hover:bg-black/90'
                  )}
                  aria-pressed={audible}
                  onClick={() => toggleSound(id)}
                >
                  {audible ? t`Mute` : t`Listen`}
                </button>
                <button
                  type="button"
                  aria-label={t`Full screen`}
                  className="rounded-full bg-black/75 px-2.5 py-1 text-xs text-white/90 hover:bg-black/90"
                  onClick={() => {
                    closeNativeMultiview();
                    open(c);
                  }}
                >
                  {t`Expand`}
                </button>
                <button
                  type="button"
                  aria-label={t`Remove channel`}
                  className="rounded-full bg-black/75 px-2 py-1 text-xs text-white/90 hover:bg-black/90"
                  onClick={() => remove(c)}
                >
                  ×
                </button>
              </div>
            )}
            {tile?.failure && (
              <div
                className="absolute inset-x-0 bottom-2 flex flex-wrap items-center justify-center gap-2 bg-black/85 p-2 text-sm"
                onClick={(e) => e.stopPropagation()}
              >
                <span className="text-red-300">{tile.failure}</span>
                <BarButton onClick={() => retryNativeMultiviewTile(id)}>
                  {t`Retry`}
                </BarButton>
                <BarButton
                  onClick={() => {
                    closeNativeMultiview();
                    open(c);
                  }}
                >
                  {t`Open player`}
                </BarButton>
              </div>
            )}
          </div>
        );
      })}
    </div>
  );
}

export function Multiview({
  channels,
  remove,
  open,
}: {
  channels: BaseItemDto[];
  remove: (channel: BaseItemDto) => void;
  open: (channel: BaseItemDto) => void;
}) {
  const [sound, setSound] = React.useState<string | null>(
    () => channels[0]?.Id ?? null
  );
  const shown = usePageShown();
  if (!shown) return null;
  if (hasNativeMultiview()) {
    return <NativeMultiviewGrid channels={channels} remove={remove} open={open} />;
  }
  return (
    <div
      data-ui="multiview"
      data-nav-start
      className={cn(
        'grid min-h-0 flex-1 gap-2 pb-3',
        channels.length === 1
          ? 'grid-cols-1 grid-rows-1'
          : channels.length === 2
            ? 'grid-cols-1 grid-rows-2 landscape:grid-cols-2 landscape:grid-rows-1'
            : 'grid-cols-2 grid-rows-2'
      )}
    >
      {channels.map((c) => (
        <BrowserTile
          key={c.Id}
          channel={c}
          audible={sound === c.Id}
          listen={() => setSound(sound === c.Id ? null : c.Id!)}
          remove={() => {
            if (sound === c.Id) setSound(null);
            remove(c);
          }}
          open={() => open(c)}
        />
      ))}
    </div>
  );
}
