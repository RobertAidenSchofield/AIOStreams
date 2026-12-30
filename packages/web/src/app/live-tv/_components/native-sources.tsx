import React from 'react';
import { ph, t } from '@lingui/core/macro';
import { useQueryClient } from '@tanstack/react-query';
import { Button } from '@aiostreams/ui/button';
import { TextInput } from '@aiostreams/ui/text-input';
import { Select } from '@aiostreams/ui/select';
import { Badge } from '@aiostreams/ui/badge';
import { BarButton } from '@/components/filter-bar';
import { toast } from '@/lib/toast';
import { useSession } from '@/lib/jellyfin/session';
import {
  hasOndaEngine,
  invalidateNativeIptv,
  nativeDeleteSource,
  nativePickLocalFile,
  nativeRefreshSource,
  nativeSaveSource,
  profileKeyOf,
  useNativeSources,
  type NativeIptvSource,
} from '@/lib/iptv/native';

type FormKind = 'm3u' | 'xtream';

interface Draft {
  id?: string;
  kind: FormKind;
  name: string;
  m3uUrl: string;
  epgUrl: string;
  hasSavedGuide?: boolean;
  clearEpg?: boolean;
  server: string;
  username: string;
  password: string;
  format: string;
  userAgent: string;
  maxStreams: number;
  refreshHours: number;
}

const EMPTY_DRAFT = (kind: FormKind = 'm3u'): Draft => ({
  kind,
  name: '',
  m3uUrl: '',
  epgUrl: '',
  server: '',
  username: '',
  password: '',
  format: 'ts',
  userAgent: '',
  maxStreams: 2,
  refreshHours: 6,
});

function formatSync(ms: number): string {
  if (!ms) return t`Never synced`;
  try {
    return new Date(ms).toLocaleString();
  } catch {
    return t`Synced`;
  }
}

export function NativeSourcesPanel({
  onBack,
  onSynced,
}: {
  onBack?: () => void;
  onSynced?: () => void;
}) {
  const queryClient = useQueryClient();
  const { client, user } = useSession();
  const profileKey = profileKeyOf(client.base, user.Id);
  const sources = useNativeSources(profileKey);
  const [draft, setDraft] = React.useState<Draft | null>(null);
  const [busyId, setBusyId] = React.useState<string | null>(null);
  const [saving, setSaving] = React.useState(false);

  const startNew = (kind: FormKind) => setDraft(EMPTY_DRAFT(kind));

  const startEdit = (s: NativeIptvSource) =>
    setDraft({
      id: s.id,
      kind: s.kind,
      name: s.name,
      m3uUrl: '',
      epgUrl: '',
      hasSavedGuide: s.hasEpgUrl,
      server: s.server,
      username: s.username,
      password: '',
      format: s.format || 'ts',
      userAgent: s.userAgent,
      maxStreams: s.maxStreams,
      refreshHours: s.refreshHours,
    });

  const pickFile = async (field: 'm3uUrl' | 'epgUrl') => {
    try {
      const uri = await nativePickLocalFile();
      if (uri) setDraft((d) => (d ? { ...d, [field]: uri } : d));
    } catch (err) {
      toast.error((err as Error).message || t`Could not open file picker`);
    }
  };

  const save = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!draft) return;
    setSaving(true);
    try {
      const saved = await nativeSaveSource({
        id: draft.id,
        profileKey,
        kind: draft.kind,
        name: draft.name.trim(),
        m3uUrl: draft.m3uUrl.trim(),
        epgUrl: draft.epgUrl.trim(),
        clearEpg: !!draft.clearEpg && !draft.epgUrl.trim(),
        server: draft.server.trim(),
        username: draft.username.trim(),
        password: draft.password,
        format: draft.format,
        userAgent: draft.userAgent.trim(),
        maxStreams: draft.maxStreams,
        refreshHours: draft.refreshHours,
        refresh: true,
      });
      await invalidateNativeIptv(queryClient);
      if (saved.lastError) toast.warning(saved.lastError);
      else
        toast.success(
          t`Imported ${ph({ channelCount: saved.channelCount })} channels (${ph({ programCount: saved.programCount })} programmes)`
        );
      setDraft(null);
      onSynced?.();
    } catch (err) {
      toast.error((err as Error).message || t`Could not import IPTV source`);
    } finally {
      setSaving(false);
    }
  };

  const refresh = async (id?: string) => {
    setBusyId(id ?? 'all');
    try {
      const result = await nativeRefreshSource(profileKey, id);
      await invalidateNativeIptv(queryClient);
      const warning = (Array.isArray(result) ? result : [result]).find(
        (source) => source.lastError
      );
      if (warning) toast.warning(warning.lastError);
      else toast.success(t`IPTV guide refreshed`);
      onSynced?.();
    } catch (err) {
      toast.error((err as Error).message || t`Refresh failed`);
    } finally {
      setBusyId(null);
    }
  };

  const remove = async (s: NativeIptvSource) => {
    setBusyId(s.id);
    try {
      await nativeDeleteSource(s.id);
      await invalidateNativeIptv(queryClient);
      toast(t`Removed ${ph({ name: s.name })}`);
    } catch (err) {
      toast.error((err as Error).message || t`Could not remove source`);
    } finally {
      setBusyId(null);
    }
  };

  const list = sources.data ?? [];

  return (
    <section
      data-nav-start
      className="mx-auto flex w-full max-w-3xl flex-col gap-5 overflow-y-auto pb-8"
    >
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div className="space-y-1">
          <div className="flex flex-wrap items-center gap-2">
            <h1 className="text-2xl font-bold">{t`Native IPTV Sources`}</h1>
            {hasOndaEngine() && (
              <Badge size="sm" intent="primary-solid">
                {t`Onda Engine`}
              </Badge>
            )}
          </div>
          <p className="text-sm text-[--muted]">
            {t`Stored encrypted on this device. Supports M3U playlists, Xtream Codes logins, XMLTV guides, catch-up and native Multiview.`}
          </p>
        </div>
        <div className="flex flex-wrap gap-2">
          {onBack && (
            <BarButton onClick={onBack}>{t`Back to Live TV`}</BarButton>
          )}
          {list.length > 0 && !draft && (
            <BarButton
              disabled={busyId !== null}
              onClick={() => void refresh()}
            >
              {busyId === 'all' ? t`Refreshing…` : t`Refresh all`}
            </BarButton>
          )}
        </div>
      </div>

      {!draft && (
        <div className="flex flex-wrap gap-2">
          <Button
            intent="white"
            className="rounded-full"
            onClick={() => startNew('m3u')}
          >
            {t`Add M3U playlist`}
          </Button>
          <Button
            intent="gray-outline"
            className="rounded-full"
            onClick={() => startNew('xtream')}
          >
            {t`Add Xtream Codes`}
          </Button>
        </div>
      )}

      {draft && (
        <form
          onSubmit={save}
          className="space-y-4 rounded-2xl border border-white/10 bg-white/5 p-5"
        >
          <div className="flex flex-wrap items-center justify-between gap-2">
            <h2 className="text-lg font-semibold">
              {draft.id
                ? t`Edit IPTV source`
                : draft.kind === 'xtream'
                  ? t`Add Xtream Codes account`
                  : t`Add M3U / M3U8 playlist`}
            </h2>
            {!draft.id && (
              <div className="flex gap-2">
                <BarButton
                  aria-pressed={draft.kind === 'm3u'}
                  className="aria-pressed:bg-white/25"
                  onClick={() => setDraft({ ...draft, kind: 'm3u' })}
                >
                  {t`M3U / File`}
                </BarButton>
                <BarButton
                  aria-pressed={draft.kind === 'xtream'}
                  className="aria-pressed:bg-white/25"
                  onClick={() => setDraft({ ...draft, kind: 'xtream' })}
                >
                  {t`Xtream Codes`}
                </BarButton>
              </div>
            )}
          </div>

          <TextInput
            label={t`Name`}
            placeholder={
              draft.kind === 'xtream' ? t`My IPTV` : t`Sports & News`
            }
            value={draft.name}
            onValueChange={(name) => setDraft({ ...draft, name })}
          />

          {draft.kind === 'm3u' ? (
            <>
              <div className="space-y-2">
                <TextInput
                  label={t`M3U / M3U8 URL or local file`}
                  placeholder={
                    draft.id
                      ? t`Leave blank to keep saved playlist`
                      : 'https://provider.example/playlist.m3u8'
                  }
                  value={draft.m3uUrl}
                  onValueChange={(m3uUrl) => setDraft({ ...draft, m3uUrl })}
                  required={!draft.id}
                />
                <BarButton onClick={() => void pickFile('m3uUrl')}>
                  {t`Choose local M3U file`}
                </BarButton>
              </div>
              <div className="space-y-2">
                <TextInput
                  label={t`XMLTV guide URL or file (optional)`}
                  placeholder={
                    draft.hasSavedGuide && !draft.clearEpg
                      ? t`Leave blank to keep saved guide`
                      : t`Auto-discovered from playlist url-tvg if blank`
                  }
                  value={draft.epgUrl}
                  onValueChange={(epgUrl) => setDraft({ ...draft, epgUrl })}
                />
                <BarButton onClick={() => void pickFile('epgUrl')}>
                  {t`Choose local XML / XML.GZ file`}
                </BarButton>
              </div>
            </>
          ) : (
            <>
              <TextInput
                label={t`Server URL`}
                placeholder="http://provider.example:8080"
                value={draft.server}
                onValueChange={(server) => setDraft({ ...draft, server })}
                required={!draft.id}
              />
              <div className="grid gap-3 sm:grid-cols-2">
                <TextInput
                  label={t`Username`}
                  value={draft.username}
                  onValueChange={(username) => setDraft({ ...draft, username })}
                  required={!draft.id}
                />
                <TextInput
                  label={t`Password`}
                  type="password"
                  placeholder={
                    draft.id ? t`Leave blank to keep saved password` : ''
                  }
                  value={draft.password}
                  onValueChange={(password) => setDraft({ ...draft, password })}
                  required={!draft.id}
                />
              </div>
              <Select
                label={t`Stream format`}
                value={draft.format}
                onValueChange={(format) => setDraft({ ...draft, format })}
                options={[
                  { value: 'ts', label: 'MPEG-TS (.ts)' },
                  { value: 'm3u8', label: 'HLS (.m3u8)' },
                ]}
              />
              <TextInput
                label={t`Custom XMLTV URL (optional)`}
                placeholder={
                  draft.hasSavedGuide && !draft.clearEpg
                    ? t`Leave blank to keep saved guide`
                    : t`Uses Xtream xmltv.php automatically if blank`
                }
                value={draft.epgUrl}
                onValueChange={(epgUrl) => setDraft({ ...draft, epgUrl })}
              />
            </>
          )}

          {draft.hasSavedGuide && !draft.epgUrl.trim() && (
            <BarButton
              aria-pressed={!!draft.clearEpg}
              onClick={() => setDraft({ ...draft, clearEpg: !draft.clearEpg })}
            >
              {draft.clearEpg
                ? t`Keep saved guide`
                : t`Use automatic guide instead`}
            </BarButton>
          )}

          <div className="grid gap-3 sm:grid-cols-3">
            <TextInput
              label={t`User-Agent (optional)`}
              placeholder={t`Default player agent`}
              value={draft.userAgent}
              onValueChange={(userAgent) => setDraft({ ...draft, userAgent })}
            />
            <Select
              label={t`Max Multiview streams`}
              value={String(draft.maxStreams)}
              onValueChange={(v) =>
                setDraft({ ...draft, maxStreams: Number(v) })
              }
              options={[1, 2, 3, 4].map((n) => ({
                value: String(n),
                label: String(n),
              }))}
            />
            <Select
              label={t`Auto-refresh`}
              value={String(draft.refreshHours)}
              onValueChange={(v) =>
                setDraft({ ...draft, refreshHours: Number(v) })
              }
              options={[
                { value: '1', label: t`Every hour` },
                { value: '6', label: t`Every 6 hours` },
                { value: '12', label: t`Every 12 hours` },
                { value: '24', label: t`Daily` },
              ]}
            />
          </div>

          <div className="flex flex-wrap gap-3 pt-1">
            <Button
              type="submit"
              intent="white"
              className="rounded-full"
              loading={saving}
            >
              {saving ? t`Importing…` : t`Save and import`}
            </Button>
            <Button
              type="button"
              intent="gray-outline"
              className="rounded-full"
              disabled={saving}
              onClick={() => setDraft(null)}
            >
              {t`Cancel`}
            </Button>
          </div>
        </form>
      )}

      <div className="space-y-3">
        {list.map((s) => (
          <div
            key={s.id}
            className="flex flex-wrap items-center justify-between gap-3 rounded-2xl border border-white/10 bg-white/5 p-4"
          >
            <div className="min-w-0 flex-1 space-y-1">
              <div className="flex flex-wrap items-center gap-2">
                <strong className="truncate text-base">{s.name}</strong>
                <Badge size="sm" intent="gray-solid">
                  {s.kind === 'xtream' ? t`Xtream` : t`M3U`}
                </Badge>
                {s.isLocalM3u && (
                  <Badge size="sm" intent="gray-solid">
                    {t`Local file`}
                  </Badge>
                )}
              </div>
              <p className="text-xs text-[--muted]">
                {t`${ph({ channelCount: s.channelCount })} channels · ${ph({ programCount: s.programCount })} guide entries · ${ph({ synced: formatSync(s.lastSyncMs) })}`}
              </p>
              {s.lastError && (
                <p className="text-xs text-amber-300">{s.lastError}</p>
              )}
            </div>
            <div className="flex flex-wrap gap-2">
              <BarButton
                disabled={busyId !== null}
                onClick={() => void refresh(s.id)}
              >
                {busyId === s.id ? t`Refreshing…` : t`Refresh`}
              </BarButton>
              <BarButton
                disabled={busyId !== null}
                onClick={() => startEdit(s)}
              >
                {t`Edit`}
              </BarButton>
              <BarButton
                disabled={busyId !== null}
                onClick={() => void remove(s)}
              >
                {t`Remove`}
              </BarButton>
            </div>
          </div>
        ))}
        {!sources.isLoading && list.length === 0 && !draft && (
          <p className="rounded-2xl border border-dashed border-white/15 p-6 text-center text-sm text-[--muted]">
            {t`No local IPTV sources configured yet. Add an M3U playlist or Xtream Codes login above to stream natively with Onda Engine.`}
          </p>
        )}
      </div>
    </section>
  );
}
