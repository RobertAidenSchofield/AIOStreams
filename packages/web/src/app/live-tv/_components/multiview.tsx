import React from 'react';
import { ph, t } from '@lingui/core/macro';
import {
  BiExpand,
  BiGridAlt,
  BiLayout,
  BiPlus,
  BiRefresh,
  BiTransfer,
  BiUpArrowCircle,
  BiVolumeFull,
  BiVolumeMute,
  BiX,
} from 'react-icons/bi';
import { BarButton } from '@/components/filter-bar';
import { useSession } from '@/lib/jellyfin/session';
import { requestPlaybackInfo } from '@/lib/jellyfin/playback-info';
import type { BaseItemDto } from '@/lib/jellyfin/types';
import { directUrl, needsAppPlayer, requiredHeaders } from '@/lib/playback/stream';
import { playableSources } from '@/lib/playback/sources';
import { posterUrl } from '@/lib/artwork/urls';
import { usePageShown } from '@/lib/page-shown';
import { usePlayerPage } from '@/app/player/page';
import { settings } from '@/lib/settings';
import {
  ALL,
  FAVOURITES,
  useChannelGroups,
  useChannelPages,
} from '@/features/live-tv/live-tv';
import {
  closeNativeMultiview,
  hasNativeMultiview,
  openNativeMultiview,
  retryNativeMultiviewTile,
  setNativeMultiviewAudio,
  setNativeMultiviewLayout,
  useNativeMultiviewState,
  type MultiviewLayout,
  type NativeMultiviewTileSpec,
} from '@/lib/iptv/native';
import { isNativeItemId } from '@/lib/live-tv/catalog';
import {
  computeMultiviewRects,
  createInitialMultiviewState,
  effectiveMultiviewLayout,
  reduceMultiviewState,
  tileRectMap,
  type MultiviewStageAdapter,
} from '@/lib/live-tv/multiview-session';
import { useMediaQuery } from '@aiostreams/ui/hooks/media-query';
import { cn } from '@aiostreams/ui/core/styling';

const OSD_HIDE_MS = 3500;

function ChannelThumb({
  channel,
  className,
}: {
  channel: BaseItemDto;
  className?: string;
}) {
  const { client } = useSession();
  const logo = posterUrl(client, channel, { maxWidth: 120 });
  if (!logo) {
    return (
      <span
        className={cn(
          'flex flex-none items-center justify-center rounded-md bg-white/10 text-[10px] font-bold uppercase text-white/75',
          className ?? 'size-7'
        )}
      >
        {(channel.Name ?? '?').slice(0, 2)}
      </span>
    );
  }
  return (
    <img
      src={logo}
      alt=""
      className={cn(
        'flex-none rounded-md bg-black/40 object-contain p-0.5',
        className ?? 'size-7'
      )}
    />
  );
}

/** Slide-over channel picker for adding or swapping a tile without leaving Multiview. */
function InMultiviewDrawer({
  mode,
  selectedIds,
  onPick,
  onClose,
}: {
  mode: 'add' | 'swap';
  selectedIds: Set<string>;
  onPick: (channel: BaseItemDto) => void;
  onClose: () => void;
}) {
  const { groups } = useChannelGroups();
  const [group, setGroup] = React.useState<string>(ALL);
  const [search, setSearch] = React.useState('');
  const pages = useChannelPages(group, { query: search, pageSize: 60 });
  const rows = pages.data?.pages.flatMap((p) => p.Items ?? []) ?? [];
  const filtered = search.trim()
    ? rows.filter((c) =>
        [c.Name, c.ChannelNumber, c.CurrentProgram?.Name].some((s) =>
          s?.toLowerCase().includes(search.trim().toLowerCase())
        )
      )
    : rows;

  return (
    <div
      className="fixed inset-0 z-40 flex justify-end bg-black/50 backdrop-blur-sm"
      onClick={onClose}
    >
      <aside
        data-nav-start
        className="flex h-full w-full max-w-md flex-col gap-3 border-s border-white/15 bg-gray-950/95 p-4 shadow-2xl"
        onClick={(e) => e.stopPropagation()}
      >
        <div className="flex items-center justify-between gap-2">
          <h2 className="text-lg font-semibold">
            {mode === 'add' ? t`Add channel` : t`Swap channel`}
          </h2>
          <button
            type="button"
            className="rounded-full bg-white/10 p-2 hover:bg-white/20 focus-visible:ring-2 focus-visible:ring-white"
            aria-label={t`Close`}
            onClick={onClose}
          >
            <BiX className="size-5" />
          </button>
        </div>
        <input
          type="search"
          value={search}
          onChange={(e) => setSearch(e.target.value)}
          placeholder={t`Search channels…`}
          className="w-full rounded-xl border border-white/15 bg-white/10 px-3.5 py-2.5 text-sm outline-none focus:border-brand-400"
        />
        <div className="flex gap-1.5 overflow-x-auto pb-1">
          {groups.slice(0, 12).map((g) => (
            <button
              key={g.id}
              type="button"
              onClick={() => setGroup(g.id)}
              className={cn(
                'flex-none rounded-full px-3 py-1 text-xs font-medium transition-colors',
                group === g.id
                  ? 'bg-brand-500 text-white'
                  : 'bg-white/10 text-white/80 hover:bg-white/20'
              )}
            >
              {g.name}
            </button>
          ))}
        </div>
        <div className="min-h-0 flex-1 space-y-1.5 overflow-y-auto pe-1">
          {filtered.map((ch) => {
            const already = !!ch.Id && selectedIds.has(ch.Id);
            return (
              <button
                key={ch.Id}
                type="button"
                disabled={already}
                onClick={() => onPick(ch)}
                className={cn(
                  'flex w-full items-center gap-3 rounded-xl border p-2.5 text-start transition-colors focus-visible:ring-2 focus-visible:ring-white',
                  already
                    ? 'border-white/5 bg-white/[0.03] opacity-45'
                    : 'border-white/10 bg-white/[0.06] hover:border-white/25 hover:bg-white/10'
                )}
              >
                <ChannelThumb channel={ch} className="size-9" />
                <div className="min-w-0 flex-1">
                  <div className="flex items-center gap-2">
                    {ch.ChannelNumber && (
                      <span className="rounded bg-white/10 px-1.5 py-0.5 text-[10px] font-semibold tabular-nums text-white/75">
                        {ch.ChannelNumber}
                      </span>
                    )}
                    <span className="truncate text-sm font-semibold">
                      {ch.Name}
                    </span>
                  </div>
                  {ch.CurrentProgram?.Name && (
                    <p className="truncate text-xs text-[--muted]">
                      {ch.CurrentProgram.Name}
                    </p>
                  )}
                </div>
                {already && (
                  <span className="text-[11px] font-medium text-brand-300">
                    {t`Active`}
                  </span>
                )}
              </button>
            );
          })}
          {!filtered.length && !pages.isFetching && (
            <p className="py-8 text-center text-sm text-[--muted]">
              {group === FAVOURITES
                ? t`No favourite channels yet`
                : t`No matching channels`}
            </p>
          )}
          {pages.hasNextPage && (
            <div className="pt-2 text-center">
              <BarButton
                disabled={pages.isFetchingNextPage}
                onClick={() => void pages.fetchNextPage()}
              >
                {pages.isFetchingNextPage
                  ? t`Loading…`
                  : t`Load more channels`}
              </BarButton>
            </div>
          )}
        </div>
      </aside>
    </div>
  );
}

function DockButton({
  icon,
  label,
  active,
  danger,
  disabled,
  onClick,
}: {
  icon: React.ReactNode;
  label: string;
  active?: boolean;
  danger?: boolean;
  disabled?: boolean;
  onClick: () => void;
}) {
  return (
    <button
      type="button"
      disabled={disabled}
      onClick={onClick}
      className={cn(
        'flex items-center gap-1.5 rounded-full px-3.5 py-2 text-xs font-semibold transition-colors focus-visible:ring-2 focus-visible:ring-white disabled:opacity-40',
        active
          ? 'bg-brand-500 text-white'
          : danger
            ? 'bg-red-500/20 text-red-200 hover:bg-red-500/35'
            : 'bg-white/10 text-white/95 hover:bg-white/20'
      )}
    >
      <span className="text-base">{icon}</span>
      <span>{label}</span>
    </button>
  );
}

function BrowserTile({
  channel,
  audible,
  primary,
  osd,
  onFocusTile,
  onActivate,
  onExpand,
}: {
  channel: BaseItemDto;
  audible: boolean;
  primary?: boolean;
  osd: boolean;
  onFocusTile(): void;
  onActivate(): void;
  onExpand(): void;
}) {
  const { client, user } = useSession();
  const video = React.useRef<HTMLVideoElement>(null);
  const [attempt, retry] = React.useReducer((n: number) => n + 1, 0);
  const [failed, setFailed] = React.useState(false);
  const id = channel.Id!;

  React.useEffect(() => {
    const el = video.current!;
    let gone = false;
    let hls: { destroy(): void } | undefined;
    setFailed(false);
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
          maxBufferLength: 10,
          maxMaxBufferLength: 20,
          backBufferLength: 4,
        });
        hls = engine;
        engine.on(Hls.Events.ERROR, (_, data) => {
          if (data.fatal) fail();
        });
        engine.loadSource(url);
        engine.attachMedia(el);
      } else el.src = url;
      void el.play().catch(() => {});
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
      tabIndex={0}
      role="button"
      aria-label={channel.Name ?? t`Channel`}
      onFocus={onFocusTile}
      onClick={onActivate}
      onDoubleClick={onExpand}
      onKeyDown={(e) => {
        if (e.key === 'Enter' || e.key === ' ') {
          e.preventDefault();
          onActivate();
        }
      }}
      className={cn(
        'relative min-h-0 min-w-0 cursor-pointer overflow-hidden bg-black outline-none transition-all focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-white',
        audible
          ? 'ring-2 ring-inset ring-brand-400'
          : 'ring-1 ring-inset ring-white/10',
        primary && 'row-span-full'
      )}
    >
      <video
        className="h-full w-full object-contain"
        ref={video}
        muted={!audible}
        playsInline
        autoPlay
      />
      <div
        className={cn(
          'pointer-events-none absolute inset-x-0 top-0 flex items-center gap-2 bg-gradient-to-b from-black/85 via-black/40 to-transparent p-2.5 pb-6 transition-opacity duration-200',
          osd ? 'opacity-100' : 'opacity-0'
        )}
      >
        <ChannelThumb channel={channel} className="size-6" />
        <span className="min-w-0 flex-1 truncate text-sm font-semibold text-white drop-shadow">
          {channel.Name}
        </span>
        {audible && (
          <span className="flex items-center gap-1 rounded-full bg-brand-500/90 px-2 py-0.5 text-[11px] font-semibold text-white">
            <BiVolumeFull className="size-3.5" />
          </span>
        )}
      </div>
      {!osd && audible && (
        <div className="pointer-events-none absolute bottom-2.5 start-2.5 flex items-center gap-1.5 rounded-full bg-black/65 px-2.5 py-1 text-xs font-semibold text-white backdrop-blur-sm">
          <BiVolumeFull className="size-3.5 text-brand-300" />
          <span className="max-w-44 truncate">{channel.Name}</span>
        </div>
      )}
      {failed && (
        <div
          className="absolute inset-0 flex flex-col items-center justify-center gap-2 bg-black/80 p-3 text-center text-sm"
          onClick={(e) => e.stopPropagation()}
        >
          <span className="text-red-300">
            {t`Stream unavailable in Multiview`}
          </span>
          <div className="flex flex-wrap justify-center gap-2">
            <BarButton onClick={retry}>{t`Retry`}</BarButton>
            <BarButton onClick={onExpand}>{t`Open player`}</BarButton>
          </div>
        </div>
      )}
    </div>
  );
}

/**
 * Full-bleed Multiview controller supporting both native Android Onda Engine
 * multi-stream playback and browser HTML/hls.js fallback, with auto-hiding HUD,
 * 1-click audio focus, Grid / Focus layouts, Make Main, and live channel swapping.
 */
export function Multiview({
  channels,
  initialLayout = 'grid',
  maxTiles = 4,
  onSetChannels,
  open,
  onExit,
}: {
  channels: BaseItemDto[];
  initialLayout?: MultiviewLayout;
  maxTiles?: number;
  onSetChannels: (next: BaseItemDto[]) => void;
  open: (channel: BaseItemDto) => void;
  onExit: () => void;
}) {
  const native = hasNativeMultiview();
  usePlayerPage(native);
  const { client, user } = useSession();
  const shown = usePageShown();
  const nativeState = useNativeMultiviewState();
  const landscape = useMediaQuery('(orientation: landscape)');

  const stageAdapter = React.useMemo<MultiviewStageAdapter | null>(
    () =>
      native
        ? {
            sync: (tiles, opts) => openNativeMultiview(tiles, opts),
            setAudio: (id) => setNativeMultiviewAudio(id),
            setLayout: (next, rects) => setNativeMultiviewLayout(next, rects),
            retry: (id) => retryNativeMultiviewTile(id),
            close: () => closeNativeMultiview(),
          }
        : null,
    [native]
  );

  const [session, dispatch] = React.useReducer(
    reduceMultiviewState,
    undefined,
    () => createInitialMultiviewState(channels, initialLayout, maxTiles)
  );
  const [drawer, setDrawer] = React.useState<'add' | 'swap' | null>(null);
  const [osd, setOsd] = React.useState(true);
  const hideTimer = React.useRef<ReturnType<typeof setTimeout>>(undefined);

  const wakeOsd = React.useCallback(() => {
    setOsd(true);
    clearTimeout(hideTimer.current);
    if (!drawer) {
      hideTimer.current = setTimeout(() => setOsd(false), OSD_HIDE_MS);
    }
  }, [drawer]);

  React.useEffect(() => {
    wakeOsd();
    const onKey = () => wakeOsd();
    window.addEventListener('keydown', onKey);
    return () => {
      clearTimeout(hideTimer.current);
      window.removeEventListener('keydown', onKey);
    };
  }, [wakeOsd]);

  const channelKey = channels.map((c) => c.Id).join('|');
  const prevAudio = React.useRef<string | null | undefined>(undefined);

  React.useEffect(() => {
    dispatch({ type: 'reconcile', channels });
  }, [channelKey, channels]);

  const layout = session.layout;
  const sound = session.audibleId;
  const focusedId = session.focusedId;
  const effectiveLayout = effectiveMultiviewLayout(channels, layout);
  const rects = React.useMemo(
    () => computeMultiviewRects(channels.length, effectiveLayout, landscape),
    [channels.length, effectiveLayout, landscape]
  );

  // Sync audio changes to the stage adapter.
  React.useEffect(() => {
    if (!stageAdapter) return;
    if (prevAudio.current !== undefined && prevAudio.current !== sound) {
      stageAdapter.setAudio(sound);
    }
    prevAudio.current = sound;
  }, [stageAdapter, sound]);

  // Sync layout or orientation geometry changes to the stage adapter.
  React.useEffect(() => {
    if (!stageAdapter || !shown || channels.length === 0) return;
    stageAdapter.setLayout(
      effectiveLayout,
      tileRectMap(channels, effectiveLayout, landscape)
    );
  }, [stageAdapter, shown, effectiveLayout, landscape, channelKey, channels]);

  // Open / update native Onda multiview sessions (NativeMultiview reuses existing sessions by ID).
  React.useEffect(() => {
    if (!stageAdapter || !shown) return;
    let cancelled = false;
    async function syncNative() {
      const currentRects = computeMultiviewRects(
        channels.length,
        effectiveLayout,
        landscape
      );
      const specs: NativeMultiviewTileSpec[] = await Promise.all(
        channels.map(async (c, i) => {
          const id = c.Id!;
          const audible = sound ? sound === id : i === 0;
          const rect = currentRects[i];
          if (isNativeItemId(id)) return { id, itemId: id, audible, rect };
          try {
            const info = await requestPlaybackInfo(client, user.Id!, id, {
              full: true,
            });
            const source = playableSources(info).find(
              (s) => !s.aiostreams?.usenet && !s.aiostreams?.torrent
            );
            if (!source) return { id, audible, rect };
            return {
              id,
              url: directUrl(client, id, source),
              headers: requiredHeaders(source),
              audible,
              rect,
            };
          } catch {
            return { id, audible, rect };
          }
        })
      );
      if (cancelled) return;
      const readAhead = Math.min(
        settings.player.ondaReadAheadSeconds.read(),
        channels.length > 1 ? 6 : 12
      );
      stageAdapter!.sync(
        specs.map((s, idx) => ({
          ...s,
          audible: !!s.audible,
          rect: s.rect ?? currentRects[idx] ?? { x: 0, y: 0, w: 1, h: 1 },
        })),
        {
          layout: effectiveLayout,
          readAheadSeconds: readAhead,
          standbyReconnect: false,
        }
      );
    }
    void syncNative();
    // eslint-disable-next-line react-hooks/exhaustive-deps -- NativeMultiview reuses live sessions when channelKey changes
  }, [stageAdapter, shown, channelKey, client, user.Id]);

  // Cleanly release native sessions only when leaving Multiview.
  React.useEffect(() => {
    if (!stageAdapter) return;
    return () => stageAdapter.close();
  }, [stageAdapter]);

  if (!shown) return null;

  const activeChannel =
    channels.find((c) => c.Id === (focusedId ?? sound)) ?? channels[0];
  const activeId = activeChannel?.Id ?? null;

  const selectAudio = (id: string) => {
    dispatch({ type: 'select-audio', id });
    wakeOsd();
  };

  const toggleMute = () => {
    dispatch({ type: 'toggle-mute' });
    wakeOsd();
  };

  const toggleLayout = () => {
    dispatch({ type: 'toggle-layout' });
    wakeOsd();
  };

  const promoteToMain = (id: string) => {
    const next = reduceMultiviewState(session, { type: 'promote-main', id });
    if (next === session) return;
    dispatch({ type: 'promote-main', id });
    onSetChannels(next.channels);
    wakeOsd();
  };

  const removeChannel = (id: string) => {
    const next = reduceMultiviewState(session, { type: 'remove', id });
    if (next.channels.length === 0) {
      stageAdapter?.close();
      onExit();
      return;
    }
    dispatch({ type: 'remove', id });
    onSetChannels(next.channels);
    wakeOsd();
  };

  const expandChannel = (ch: BaseItemDto) => {
    stageAdapter?.close();
    open(ch);
  };

  const handleDrawerPick = (picked: BaseItemDto) => {
    if (drawer === 'add') {
      const next = reduceMultiviewState(session, { type: 'add', channel: picked });
      dispatch({ type: 'add', channel: picked });
      onSetChannels(next.channels);
    } else if (drawer === 'swap' && activeId) {
      const next = reduceMultiviewState(session, {
        type: 'swap',
        targetId: activeId,
        replacement: picked,
      });
      dispatch({ type: 'swap', targetId: activeId, replacement: picked });
      onSetChannels(next.channels);
    }
    setDrawer(null);
    wakeOsd();
  };

  const renderTile = (c: BaseItemDto, index: number) => {
    const id = c.Id!;
    const audible = sound === id;
    if (!native) {
      return (
        <BrowserTile
          key={id}
          channel={c}
          audible={audible}
          primary={effectiveLayout === 'focus' && index === 0}
          osd={osd}
          onFocusTile={() => {
            dispatch({ type: 'focus', id });
            wakeOsd();
          }}
          onActivate={() => selectAudio(id)}
          onExpand={() => expandChannel(c)}
        />
      );
    }

    const tile = nativeState?.tiles.find((entry) => entry.id === id);
    const statusLabel = tile?.failure
      ? t`Unavailable`
      : tile?.reconnecting
        ? t`Reconnecting`
        : tile?.buffering
          ? t`Buffering…`
          : (tile?.engine ?? t`Onda Engine`);
    const res = tile?.width && tile?.height ? `${tile.height}p` : undefined;

    return (
      <div
        key={id}
        tabIndex={0}
        role="button"
        aria-label={c.Name ?? t`Channel`}
        aria-pressed={audible}
        onFocus={() => {
          dispatch({ type: 'focus', id });
          wakeOsd();
        }}
        onClick={() => selectAudio(id)}
        onDoubleClick={() => expandChannel(c)}
        onKeyDown={(e) => {
          if (e.key === 'Enter' || e.key === ' ') {
            e.preventDefault();
            selectAudio(id);
          }
        }}
        className={cn(
          'relative min-h-0 min-w-0 cursor-pointer bg-transparent outline-none transition-all focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-white',
          audible
            ? 'ring-2 ring-inset ring-brand-400'
            : 'ring-1 ring-inset ring-white/10'
        )}
      >
        <div
          className={cn(
            'pointer-events-none absolute inset-x-0 top-0 flex items-center gap-2 bg-gradient-to-b from-black/85 via-black/40 to-transparent p-2.5 pb-6 transition-opacity duration-200',
            osd || !!tile?.failure ? 'opacity-100' : 'opacity-0'
          )}
        >
          <ChannelThumb channel={c} className="size-6" />
          <div className="min-w-0 flex-1">
            <p className="truncate text-sm font-semibold text-white drop-shadow">
              {c.Name}
            </p>
            {c.CurrentProgram?.Name && (
              <p className="truncate text-[11px] text-white/75 drop-shadow">
                {c.CurrentProgram.Name}
              </p>
            )}
          </div>
          <span className="flex-none rounded-full bg-black/75 px-2.5 py-0.5 text-[11px] font-medium text-white/90">
            {statusLabel}
            {res ? ` · ${res}` : ''}
            {tile && tile.reconnects > 0 ? ` · ${tile.reconnects}↻` : ''}
          </span>
          {audible && (
            <span className="flex flex-none items-center rounded-full bg-brand-500 px-2 py-0.5 text-xs text-white">
              <BiVolumeFull className="size-3.5" />
            </span>
          )}
        </div>

        {!osd && audible && !tile?.failure && (
          <div className="pointer-events-none absolute bottom-2.5 start-2.5 flex items-center gap-1.5 rounded-full bg-black/65 px-2.5 py-1 text-xs font-semibold text-white backdrop-blur-sm">
            <BiVolumeFull className="size-3.5 text-brand-300" />
            <span className="max-w-44 truncate">{c.Name}</span>
          </div>
        )}

        {tile?.failure && (
          <div
            className="absolute inset-x-3 bottom-3 flex flex-wrap items-center justify-center gap-2 rounded-xl bg-black/85 p-2.5 text-sm backdrop-blur"
            onClick={(e) => e.stopPropagation()}
          >
            <span className="text-red-300">{tile.failure}</span>
            <DockButton
              icon={<BiRefresh />}
              label={t`Retry`}
              onClick={() => stageAdapter?.retry(id)}
            />
            <DockButton
              icon={<BiExpand />}
              label={t`Open player`}
              onClick={() => expandChannel(c)}
            />
          </div>
        )}
      </div>
    );
  };

  const selectedIds = new Set(
    channels.map((c) => c.Id).filter((id): id is string => !!id)
  );
  const canMakeMain =
    effectiveLayout === 'focus' &&
    !!activeId &&
    channels[0]?.Id !== activeId;

  return (
    <div
      data-ui="multiview"
      data-native={native ? 'true' : undefined}
      onMouseMove={wakeOsd}
      onTouchStart={wakeOsd}
      className={cn(
        native ? 'fixed inset-0 z-20 bg-transparent' : 'relative min-h-0 flex-1 overflow-hidden rounded-2xl bg-black'
      )}
    >
      <div data-nav-start className="relative h-full w-full">
        {channels.map((c, idx) => {
          const rect = rects[idx];
          if (!rect) return null;
          return (
            <div
              key={c.Id ?? idx}
              className="absolute flex"
              style={{
                left: `${rect.x * 100}%`,
                top: `${rect.y * 100}%`,
                width: `${rect.w * 100}%`,
                height: `${rect.h * 100}%`,
              }}
            >
              <div className="flex h-full w-full min-h-0 min-w-0 *:h-full *:w-full">
                {renderTile(c, idx)}
              </div>
            </div>
          );
        })}
      </div>

      {/* Auto-hiding glass bottom dock */}
      <div
        inert={!osd || !!drawer}
        className={cn(
          'pointer-events-none fixed inset-x-4 bottom-4 z-30 flex justify-center transition-all duration-300',
          osd && !drawer
            ? 'translate-y-0 opacity-100'
            : 'translate-y-4 opacity-0'
        )}
      >
        <div
          className="pointer-events-auto flex max-w-full flex-wrap items-center justify-center gap-1.5 rounded-full border border-white/15 bg-gray-950/85 px-3 py-2 shadow-2xl backdrop-blur-xl"
          onClick={(e) => e.stopPropagation()}
        >
          {activeChannel && (
            <span className="hidden max-w-40 items-center gap-1.5 truncate px-2 text-xs font-semibold text-white/90 sm:flex">
              <ChannelThumb channel={activeChannel} className="size-5" />
              <span className="truncate">{activeChannel.Name}</span>
            </span>
          )}
          <DockButton
            icon={sound ? <BiVolumeFull /> : <BiVolumeMute />}
            label={sound ? t`Mute` : t`Unmute`}
            active={!!sound}
            onClick={toggleMute}
          />
          {channels.length >= 2 && (
            <DockButton
              icon={effectiveLayout === 'grid' ? <BiLayout /> : <BiGridAlt />}
              label={effectiveLayout === 'grid' ? t`Focus view` : t`Grid view`}
              onClick={toggleLayout}
            />
          )}
          {canMakeMain && activeId && (
            <DockButton
              icon={<BiUpArrowCircle />}
              label={t`Make main`}
              onClick={() => promoteToMain(activeId)}
            />
          )}
          {activeChannel && (
            <DockButton
              icon={<BiExpand />}
              label={t`Full screen`}
              onClick={() => expandChannel(activeChannel)}
            />
          )}
          {activeId && (
            <DockButton
              icon={<BiTransfer />}
              label={t`Swap`}
              onClick={() => setDrawer('swap')}
            />
          )}
          {channels.length < maxTiles && (
            <DockButton
              icon={<BiPlus />}
              label={t`Add (${ph({ count: channels.length })}/${ph({ max: maxTiles })})`}
              onClick={() => setDrawer('add')}
            />
          )}
          {activeId && (
            <DockButton
              icon={<BiX />}
              label={t`Remove`}
              danger
              onClick={() => removeChannel(activeId)}
            />
          )}
          <DockButton
            icon={<BiX />}
            label={t`Exit`}
            onClick={() => {
              stageAdapter?.close();
              onExit();
            }}
          />
        </div>
      </div>

      {drawer && (
        <InMultiviewDrawer
          mode={drawer}
          selectedIds={selectedIds}
          onPick={handleDrawerPick}
          onClose={() => {
            setDrawer(null);
            wakeOsd();
          }}
        />
      )}
    </div>
  );
}
