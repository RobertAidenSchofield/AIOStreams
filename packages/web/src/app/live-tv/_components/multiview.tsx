import React from 'react';
import { t } from '@lingui/core/macro';
import { BarButton } from '@/components/filter-bar';
import { useSession } from '@/lib/jellyfin/session';
import { requestPlaybackInfo } from '@/lib/jellyfin/playback-info';
import type { BaseItemDto } from '@/lib/jellyfin/types';
import { directUrl, needsAppPlayer } from '@/lib/playback/stream';
import { playableSources } from '@/lib/playback/sources';
import { usePageShown } from '@/lib/page-shown';
import { cn } from '@aiostreams/ui/core/styling';

function Tile({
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

export function Multiview({
  channels,
  remove,
  open,
}: {
  channels: BaseItemDto[];
  remove: (channel: BaseItemDto) => void;
  open: (channel: BaseItemDto) => void;
}) {
  const [sound, setSound] = React.useState<string | null>(null);
  const shown = usePageShown();
  if (!shown) return null;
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
        <Tile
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
