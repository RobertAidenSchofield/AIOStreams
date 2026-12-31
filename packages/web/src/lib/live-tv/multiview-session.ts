import type { BaseItemDto } from '../jellyfin/types';

export type MultiviewLayout = 'grid' | 'focus';

/** Normalized tile rectangle in [0..1] stage coordinates shared by WebView HUD and Android stage. */
export interface TileRect {
  x: number;
  y: number;
  w: number;
  h: number;
}

export interface MultiviewTileSpec {
  id: string;
  itemId?: string;
  url?: string;
  headers?: Record<string, string>;
  audible: boolean;
  rect: TileRect;
}

export interface MultiviewState {
  channels: BaseItemDto[];
  layout: MultiviewLayout;
  audibleId: string | null;
  focusedId: string | null;
  maxTiles: number;
}

export interface MultiviewStageAdapter {
  sync(
    tiles: MultiviewTileSpec[],
    opts: {
      layout: MultiviewLayout;
      readAheadSeconds: number;
      standbyReconnect: boolean;
    }
  ): void;
  setAudio(id: string | null): void;
  setLayout(layout: MultiviewLayout, rects: Record<string, TileRect>): void;
  retry(id: string): void;
  close(): void;
}

const LANDSCAPE_FOCUS_PRIMARY = 2.4 / 3.4;
const PORTRAIT_FOCUS_PRIMARY = 2.2 / 3.2;

/**
 * Single source of truth for Multiview tile geometry.
 * Both WebView tile overlays and Android NativeMultiview position tiles from these exact rects.
 */
export function computeMultiviewRects(
  count: number,
  layout: MultiviewLayout,
  landscape: boolean
): TileRect[] {
  if (count <= 0) return [];
  if (count === 1) return [{ x: 0, y: 0, w: 1, h: 1 }];

  if (layout === 'focus') {
    const sideCount = count - 1;
    if (landscape) {
      const mainW = LANDSCAPE_FOCUS_PRIMARY;
      const railW = 1 - mainW;
      const slotH = 1 / sideCount;
      return [
        { x: 0, y: 0, w: mainW, h: 1 },
        ...Array.from({ length: sideCount }, (_, i) => ({
          x: mainW,
          y: i * slotH,
          w: railW,
          h: slotH,
        })),
      ];
    }
    const mainH = PORTRAIT_FOCUS_PRIMARY;
    const railH = 1 - mainH;
    const slotW = 1 / sideCount;
    return [
      { x: 0, y: 0, w: 1, h: mainH },
      ...Array.from({ length: sideCount }, (_, i) => ({
        x: i * slotW,
        y: mainH,
        w: slotW,
        h: railH,
      })),
    ];
  }

  if (count === 2) {
    return landscape
      ? [
          { x: 0, y: 0, w: 0.5, h: 1 },
          { x: 0.5, y: 0, w: 0.5, h: 1 },
        ]
      : [
          { x: 0, y: 0, w: 1, h: 0.5 },
          { x: 0, y: 0.5, w: 1, h: 0.5 },
        ];
  }

  // 3 or 4 tiles in a 2x2 grid
  return Array.from({ length: Math.min(count, 4) }, (_, i) => ({
    x: (i % 2) * 0.5,
    y: Math.floor(i / 2) * 0.5,
    w: 0.5,
    h: 0.5,
  }));
}

export function effectiveMultiviewLayout(
  channels: readonly BaseItemDto[],
  layout: MultiviewLayout
): MultiviewLayout {
  return channels.length >= 2 ? layout : 'grid';
}

export function tileRectMap(
  channels: readonly BaseItemDto[],
  layout: MultiviewLayout,
  landscape: boolean
): Record<string, TileRect> {
  const rects = computeMultiviewRects(
    channels.length,
    effectiveMultiviewLayout(channels, layout),
    landscape
  );
  const out: Record<string, TileRect> = {};
  channels.forEach((ch, i) => {
    if (ch.Id && rects[i]) out[ch.Id] = rects[i];
  });
  return out;
}

export function createInitialMultiviewState(
  channels: BaseItemDto[],
  layout: MultiviewLayout,
  maxTiles: number
): MultiviewState {
  const capped = channels.slice(0, maxTiles);
  const firstId = capped[0]?.Id ?? null;
  return {
    channels: capped,
    layout,
    audibleId: firstId,
    focusedId: firstId,
    maxTiles,
  };
}

export type MultiviewAction =
  | { type: 'reconcile'; channels: BaseItemDto[] }
  | { type: 'focus'; id: string }
  | { type: 'select-audio'; id: string }
  | { type: 'toggle-mute' }
  | { type: 'toggle-layout' }
  | { type: 'promote-main'; id: string }
  | { type: 'add'; channel: BaseItemDto }
  | { type: 'swap'; targetId: string; replacement: BaseItemDto }
  | { type: 'remove'; id: string };

/** Pure state transition function for a Multiview Session. */
export function reduceMultiviewState(
  state: MultiviewState,
  action: MultiviewAction
): MultiviewState {
  switch (action.type) {
    case 'reconcile': {
      const channels = action.channels.slice(0, state.maxTiles);
      const hasAudible =
        !!state.audibleId && channels.some((c) => c.Id === state.audibleId);
      const hasFocused =
        !!state.focusedId && channels.some((c) => c.Id === state.focusedId);
      const firstId = channels[0]?.Id ?? null;
      return {
        ...state,
        channels,
        audibleId: state.audibleId === null ? null : hasAudible ? state.audibleId : firstId,
        focusedId: hasFocused ? state.focusedId : firstId,
      };
    }
    case 'focus':
      return { ...state, focusedId: action.id };
    case 'select-audio':
      return { ...state, audibleId: action.id, focusedId: action.id };
    case 'toggle-mute': {
      const fallback = state.focusedId ?? state.channels[0]?.Id ?? null;
      return { ...state, audibleId: state.audibleId ? null : fallback };
    }
    case 'toggle-layout': {
      const current = effectiveMultiviewLayout(state.channels, state.layout);
      return { ...state, layout: current === 'grid' ? 'focus' : 'grid' };
    }
    case 'promote-main': {
      const target = state.channels.find((c) => c.Id === action.id);
      if (!target || state.channels[0]?.Id === action.id) return state;
      const next = [target, ...state.channels.filter((c) => c.Id !== action.id)];
      return {
        ...state,
        channels: next,
        audibleId: action.id,
        focusedId: action.id,
      };
    }
    case 'add': {
      if (state.channels.length >= state.maxTiles) return state;
      if (state.channels.some((c) => c.Id === action.channel.Id)) return state;
      return {
        ...state,
        channels: [...state.channels, action.channel],
        focusedId: action.channel.Id ?? state.focusedId,
      };
    }
    case 'swap': {
      const next = state.channels.map((c) =>
        c.Id === action.targetId ? action.replacement : c
      );
      const nextId = action.replacement.Id ?? null;
      return {
        ...state,
        channels: next,
        audibleId: state.audibleId === action.targetId ? nextId : state.audibleId,
        focusedId: nextId,
      };
    }
    case 'remove': {
      const next = state.channels.filter((c) => c.Id !== action.id);
      const firstId = next[0]?.Id ?? null;
      return {
        ...state,
        channels: next,
        audibleId: state.audibleId === action.id ? firstId : state.audibleId,
        focusedId: state.focusedId === action.id ? firstId : state.focusedId,
      };
    }
  }
}
