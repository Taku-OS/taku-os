import React, {useCallback, useEffect, useMemo, useRef, useState} from 'react';
import {AppState} from 'react-native';
import {EmptyState, ListGroup, ListRow, SkeletonRow} from '../../design-system';
import {workspaceText, type WorkspaceText} from '../../i18n/workspaces';
import {sameWorkspace, workspaceCanPreview, workspaceLease, type ManagedWorkspace, type WorkspaceApps, type WorkspaceCatalog} from '../../model/workspaces';
import type {AgentAction} from '../../native/agent';
import {confirm, Note, NotedGroup, Page, SelectSheet, useOverlay, useSettings} from '../kit';

const pollMs = 4000;

/** A workspace's state for people, most pressing first. */
export function workspaceStatus(screen: ManagedWorkspace, t: WorkspaceText): {label: string; tone: 'active' | 'idle' | 'error'} {
  if (screen.status === 'cleanup_failed') return {label: t('cleanup'), tone: 'error'};
  if (['stale', 'disconnected', 'unavailable', 'rebind_required'].includes(screen.status)) return {label: t('disconnected'), tone: 'error'};
  if (screen.stopping || screen.status === 'stopping' || screen.controlOwner === 'stopping') return {label: t('stopping'), tone: 'idle'};
  if (screen.controlOwner === 'user') return {label: t('userControl'), tone: 'idle'};
  if (screen.controlOwner === 'paused') return {label: t('agentPaused'), tone: 'idle'};
  if (screen.resumeRequired || screen.status === 'awaiting_resume') return {label: t('resume'), tone: 'idle'};
  if (screen.status === 'waiting_for_app') return {label: screen.waitReason?.text || t('waitingApp'), tone: 'idle'};
  if (screen.waitingForUser || ['waiting', 'waiting_for_user'].includes(screen.status)) return {label: t('waiting'), tone: 'idle'};
  if (screen.activeTurnId || ['running', 'working'].includes(screen.status)) return {label: t('working'), tone: 'active'};
  if (screen.controlOwner === 'agent' || ['idle', 'ready'].includes(screen.status)) return {label: t('ready'), tone: 'active'};
  return {label: t('unknown'), tone: 'idle'};
}

function workspaceError(code: string, t: WorkspaceText): string {
  if (code === 'USER_UNAVAILABLE' || code === 'USER_LOCKED') return t('userUnavailable');
  if (code === 'THREAD_UNAVAILABLE') return t('threadUnavailable');
  if (code === 'AGENT_FRONTEND_UNAVAILABLE') return t('frontendUnavailable');
  if (/GENERATION|OWNER_MISMATCH|NOT_BOUND|REBIND|CHANGED|INVALID_SCREEN/.test(code)) return t('changed');
  if (/BUSY|STOPPING|STOP_UNCONFIRMED/.test(code)) return t('busy');
  if (/DENIED|DISABLED|NOT_ALLOWED/.test(code)) return t('policy');
  return t('failed');
}

/** The background workspaces: read on open, every few seconds while in front; a change answers with an error toast when it fails. */
function useWorkspaces() {
  const {call, toast, language} = useSettings();
  const t = useMemo(() => workspaceText(language), [language]);
  const [data, setData] = useState<WorkspaceCatalog | null>(null);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const changing = useRef(false);
  const revision = useRef(0);
  const foreground = useRef(AppState.currentState === 'active');
  const refresh = useCallback(async () => {
    if (!foreground.current || changing.current) return;
    const version = ++revision.current;
    try {
      const next = await call<WorkspaceCatalog>('workspaces/list');
      if (version === revision.current) { setData(next); setError(''); }
    } catch (failure) {
      if (version === revision.current) setError((failure as {code?: string}).code || 'SOURCE_UNAVAILABLE');
    }
  }, [call]);
  useEffect(() => {
    // Reads the broker's workspaces (an external system) on open and while in front.
    // eslint-disable-next-line react-hooks/set-state-in-effect
    void refresh();
    const timer = setInterval(() => void refresh(), pollMs);
    const subscription = AppState.addEventListener('change', state => {
      foreground.current = state === 'active';
      if (foreground.current) void refresh();
      else ++revision.current;
    });
    const reads = revision;
    return () => { clearInterval(timer); subscription.remove(); ++reads.current; };
  }, [refresh]);
  const run = async <T,>(action: AgentAction, input: Record<string, unknown> = {}): Promise<T | undefined> => {
    if (changing.current) return undefined;
    changing.current = true;
    ++revision.current;
    setBusy(true);
    try {
      return await call<T>(action, input);
    } catch (failure) {
      toast(workspaceError((failure as {code?: string}).code || '', t), 'error');
      return undefined;
    } finally {
      changing.current = false;
      setBusy(false);
      void refresh();
    }
  };
  return {t, data, error, busy, run};
}

/**
 * Settings › Workspaces: background work in progress (each workspace opens its own page) and the
 * preferences: background work, the maximum, the apps the agent may use and Jev closing screens.
 */
export function WorkspacesPage() {
  const {push, t: settingsText} = useSettings();
  const {t, data, error, busy, run} = useWorkspaces();
  const [sheet, setSheet] = useState<'limit' | null>(null);
  const [apps, setApps] = useState<WorkspaceApps | null>(null);
  if (!data) return <Page title={settingsText('workspaces')}>
    <ListGroup>{error ? <ListRow type="info" label={workspaceError(error, t)} /> : <><SkeletonRow note /><SkeletonRow /></>}</ListGroup>
  </Page>;
  const range = data.limits?.maxActiveScreens;
  const limits: number[] = [];
  if (range) for (let value = range.min; value <= range.max; value++) limits.push(value);
  const configure = (patch: Record<string, unknown>) => void run('workspaces/configure', {patch});
  const openApps = () => void run<WorkspaceApps>('workspaces/apps').then(result => { if (result) setApps(result); });
  const blocked = new Set(apps?.policy.blockedPackages ?? data.policy.blockedPackages);
  const setAllowed = (packageName: string, allowed: boolean) => {
    const next = allowed ? [...blocked].filter(item => item !== packageName) : [...blocked, packageName];
    void run<WorkspaceCatalog>('workspaces/configure', {patch: {blockedPackages: next}}).then(result => {
      if (result && apps) setApps({...apps, policy: result.policy});
    });
  };
  return <Page title={settingsText('workspaces')}>
    <NotedGroup title={t('active')} note={data.screens.length ? t('shared') : undefined}>
      {!data.screens.length ? <EmptyState message={t('empty')} /> : data.screens.map(screen => {
        const state = workspaceStatus(screen, t);
        return <ListRow key={`${screen.threadId}/${screen.screenKey}/${screen.generation}`} label={screen.appLabel || screen.packageName || t('appTask')}
          note={screen.taskTitle || screen.label || t('appTask')} status={state}
          onPress={() => push({name: 'workspace', params: {threadId: screen.threadId, screenKey: screen.screenKey, generation: screen.generation}})} />;
      })}
    </NotedGroup>
    {data.revocations?.length ? <ListGroup title={t('revocations')}>
      {data.revocations.map(item => <ListRow key={`${item.threadId}/${item.screenKey}/${item.generation}`} type="info" label={item.taskTitle || t('appTask')}
        note={[item.packageNames?.join(', '), item.error].filter(Boolean).join(' · ') || undefined}
        value={item.status === 'pending' ? t('pending') : item.status === 'released' ? t('released') : item.status === 'retained' ? t('retained')
          : item.status === 'superseded' ? t('superseded') : t('cleanup')} />)}
    </ListGroup> : null}
    <NotedGroup title={t('preferences')} note={data.policy.allowBackground ? undefined : t('disabled')}>
      <ListRow type="toggle" label={t('allow')} note={t('allowCopy')} selected={data.policy.allowBackground} disabled={busy}
        onValueChange={allowBackground => configure({allowBackground})} />
      <ListRow label={t('limit')} note={t('limitCopy')} value={String(data.policy.maxActiveScreens)} disabled={busy || !range || !data.policy.allowBackground}
        onPress={() => setSheet('limit')} />
      <ListRow label={t('apps')} note={t('appsCopy')} disabled={busy || !data.policy.allowBackground} onPress={openApps} />
      {typeof data.policy.jevCloseEnabled === 'boolean' ? <ListRow type="toggle" label={settingsText('jevClose')} note={settingsText('jevCloseNote')}
        selected={data.policy.jevCloseEnabled} disabled={busy} onValueChange={jevCloseEnabled => configure({jevCloseEnabled})} /> : null}
    </NotedGroup>
    {apps ? <NotedGroup title={t('apps')} note={t('appsNote')}>
      {!apps.apps.length ? <EmptyState message={t('appsEmpty')} /> : apps.apps.map(app => <ListRow key={app.packageName} type="toggle" label={app.label}
        note={app.installed ? app.packageName : `${app.packageName} · ${t('uninstalled')}`} selected={!blocked.has(app.packageName)} disabled={busy}
        onValueChange={allowed => setAllowed(app.packageName, allowed)} />)}
    </NotedGroup> : null}
    <SelectSheet visible={sheet === 'limit'} title={t('limit')} note={t('limitCopy')} onClose={() => setSheet(null)}
      options={limits.map(value => ({key: String(value), label: String(value), selected: value === data.policy.maxActiveScreens,
        onSelect: () => configure({maxActiveScreens: value})}))} />
  </Page>;
}

/** One workspace: its state, who has control, and View live screen, Pause, Open conversation and Close (asked first). */
export function WorkspacePage({params}: {params: Record<string, string>}) {
  const {back, t: settingsText, toast} = useSettings();
  const overlay = useOverlay();
  const {t, data, error, busy, run} = useWorkspaces();
  const lease = workspaceLease(params);
  const screen = lease ? data?.screens.find(value => sameWorkspace(value, lease)) : undefined;
  if (!screen) return <Page title={t('details')}>
    <ListGroup>{!data && !error ? <SkeletonRow note /> : <ListRow type="info" label={lease ? t('changed') : workspaceError('INVALID_SCREEN_LEASE', t)} />}</ListGroup>
  </Page>;
  const current = workspaceLease(screen)!;
  const state = workspaceStatus(screen, t);
  const control = screen.status === 'cleanup_failed' || screen.controlOwner === 'paused' ? t('paused') : screen.controlOwner === 'user' ? t('you') : t('agent');
  const close = () => confirm(overlay, settingsText, {title: t('closeTitle'), message: t('closeCopy'), confirmLabel: t('close'), destructive: true,
    onConfirm: () => {
      const allocation = screen.allocationId ? {allocationId: screen.allocationId} : {};
      void run<{opened?: boolean; returnError?: string}>('workspaces/release', {...current, ...allocation, returnToThread: true}).then(result => {
        if (!result) return;
        toast(result.returnError ? t('returnFailed') : t('closed'), result.returnError ? 'error' : 'success');
        back();
      });
    }});
  return <Page title={screen.appLabel || screen.packageName || t('appTask')}>
    <NotedGroup title={t('status')} note={[screen.status === 'cleanup_failed' ? t('cleanupCopy') : null, screen.agentAllowed === false ? t('blocked') : null,
      screen.lastError ?? null].filter(Boolean).join(' ') || undefined}>
      <ListRow type="info" label={screen.taskTitle || screen.label || t('appTask')} status={state} />
      <ListRow type="info" label={t('input')} value={control} />
    </NotedGroup>
    <NotedGroup title={settingsText('workspaceActions')} note={t('controlsCopy')}>
      <ListRow type="action" label={t('preview')} disabled={busy || !workspaceCanPreview(screen)} onPress={() => void run('workspaces/preview', {...current})} />
      <ListRow type="action" label={t('pause')} disabled={busy || !workspaceCanPreview(screen) || screen.controlOwner === 'paused'}
        onPress={() => void run('workspaces/pause', {...current})} />
      <ListRow type="action" label={t('open')} disabled={busy} onPress={() => void run('workspaces/open', {...current})} />
      <ListRow type="destructive" label={t('close')} disabled={busy || screen.status === 'cleanup_failed'} onPress={close} />
    </NotedGroup>
    <Note>{t('shared')}</Note>
  </Page>;
}
