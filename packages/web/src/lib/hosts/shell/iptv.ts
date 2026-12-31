import { appBridge, appPlayer, ask, type ShellAnswer } from './bridge';

let seq = 0;

export function shellHasNativeIptv(): boolean {
  return appPlayer().features.includes('nativeIptv');
}

export function shellHasNativeMultiview(): boolean {
  return appPlayer().features.includes('nativeMultiview');
}

export function shellHasOndaEngine(): boolean {
  return appPlayer().options.includes('onda-engine');
}

export async function shellIptvAsk<T>(
  type: string,
  payload: Record<string, unknown> = {},
  timeoutMs = 30_000
): Promise<T> {
  const requestId = `iptv-${++seq}-${Date.now()}`;
  const res = await ask({ type, requestId, ...payload }, 'iptv-response', {
    timeoutMs,
    matches: (m) => m.requestId === requestId,
  });
  if (!res.ok) throw new Error(res.error || 'Native IPTV request failed');
  return res.data as T;
}

export async function shellIptvPickFile(): Promise<string | null> {
  const requestId = `iptv-pick-${++seq}-${Date.now()}`;
  const res = await ask({ type: 'iptv-pick-file', requestId }, 'iptv-response', {
    timeoutMs: 120_000,
    matches: (m) => m.requestId === requestId,
  });
  return res.ok ? (res.uri ?? null) : null;
}

export type NativeMultiviewState = ShellAnswer<'multiview-state'>;

export function shellMultiviewSend(
  type:
    | 'multiview-open'
    | 'multiview-update'
    | 'multiview-layout'
    | 'multiview-audio'
    | 'multiview-retry'
    | 'multiview-close'
    | 'multiview-caps',
  payload: Record<string, unknown> = {}
): void {
  appBridge()?.send({ type, ...payload });
}

export function shellSubscribeIptvUpdated(onUpdated: () => void): () => void {
  const bridge = appBridge();
  if (!bridge || !shellHasNativeIptv()) return () => {};
  return bridge.subscribe((m) => {
    if (m.type === 'iptv-updated') onUpdated();
  });
}

export function shellSubscribeMultiview(
  onState: (state: NativeMultiviewState) => void
): () => void {
  const bridge = appBridge();
  if (!bridge || !shellHasNativeMultiview()) return () => {};
  const stop = bridge.subscribe((m) => {
    if (m.type === 'multiview-state') onState(m);
  });
  bridge.send({ type: 'multiview-caps' });
  return stop;
}
