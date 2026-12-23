import React, {useCallback, useEffect, useMemo, useRef, useState} from 'react';
import {AppState, View} from 'react-native';
import {Button, EmptyState, ListGroup, ListRow, SearchField, SkeletonRow, TakuText, space} from '../../design-system';
import {permissionTextFor, type PermissionText} from '../../i18n/permissions';
import {
  accessSummary, APP_FILTERS, eventActor, filterApps, filterCount, modeChange, PERMISSION_MODES, PERMISSION_SCOPES, recentRequests,
  relativeTime, scopeEditable, scopeNote, type AppFilter, type AppPermissionsSnapshot, type ManagedAppEntry, type PermissionMode,
  type PermissionResult, type PermissionScope,
} from '../../model/appPermissions';
import {confirm, Note, NotedGroup, Page, SelectSheet, useOverlay, useSettings} from '../kit';

const pollMs = 5000;

function summaryText(entry: ManagedAppEntry, t: PermissionText): string {
  const access = accessSummary(entry.effectiveScopes);
  const parts: string[] = [];
  if (entry.grantSource !== 'default') parts.push(t(`source.${entry.grantSource}`));
  if (access.memory !== 'none') parts.push(t(access.memory === 'readWrite' ? 'memoryReadWrite' : access.memory === 'read' ? 'memoryRead' : 'memoryWrite'));
  if (access.control) parts.push(t('takuModules'));
  if (access.agent) parts.push(t('aiActions'));
  if (access.memory === 'none' && !access.control && !access.agent && !access.root) parts.push(t('noAccess'));
  if (!entry.enabled) parts.push(t('disabledApp'));
  return parts.join(' · ');
}

/** The Permission Center snapshot for an App access page: read on open, every few seconds while in front, and replaced by each change's reply. */
function usePermissions() {
  const {permissions, language, toast} = useSettings();
  const t = useMemo(() => permissionTextFor(language), [language]);
  const [snapshot, setSnapshot] = useState<AppPermissionsSnapshot | null>(null);
  const [failed, setFailed] = useState(false);
  const [busy, setBusy] = useState(false);
  const mutating = useRef(false);
  const foreground = useRef(AppState.currentState !== 'background' && AppState.currentState !== 'inactive');
  const read = useCallback(async () => {
    // A change returns the authoritative snapshot itself; a read must not race it.
    if (mutating.current) return;
    const result = await permissions.read();
    if (mutating.current) return;
    if (result.ok) { setSnapshot(result.value); setFailed(false); } else setFailed(true);
  }, [permissions]);
  useEffect(() => {
    // Reads the native permission policy (an external system) on open and while visible.
    // eslint-disable-next-line react-hooks/set-state-in-effect
    void read();
    const timer = setInterval(() => { if (foreground.current) void read(); }, pollMs);
    const subscription = AppState.addEventListener('change', state => {
      foreground.current = state === 'active';
      if (foreground.current) void read();
    });
    return () => { clearInterval(timer); subscription.remove(); };
  }, [read]);
  const change = async (operation: () => Promise<PermissionResult<AppPermissionsSnapshot>>) => {
    if (mutating.current) return;
    mutating.current = true;
    setBusy(true);
    try {
      const result = await operation();
      if (result.ok) setSnapshot(result.value);
      else toast(t.error(result.code), 'error');
    } catch {
      toast(t('updateFailed'), 'error');
    } finally {
      mutating.current = false;
      setBusy(false);
    }
  };
  return {t, snapshot, failed, busy, change, permissions};
}

/**
 * Settings › App access: what third-party apps may use (the App Permission Center): the access mode,
 * recent requests and each app. Open access asks first; each app's access is on its own page.
 */
export function AppAccessPage() {
  const {push, t: settingsText} = useSettings();
  const overlay = useOverlay();
  const {t, snapshot, failed, busy, change, permissions} = usePermissions();
  const [query, setQuery] = useState('');
  const [filter, setFilter] = useState<AppFilter>('all');
  const [filterSheet, setFilterSheet] = useState(false);
  const [now] = useState(Date.now);
  if (!snapshot) return <Page title={t('title')}><ListGroup>{failed ? <ListRow type="info" label={t('readFailed')} /> : <><SkeletonRow note /><SkeletonRow note /></>}</ListGroup></Page>;
  const apps = snapshot.apps;
  const visible = filterApps(apps, query, filter);
  const recent = recentRequests(snapshot.recentEvents, snapshot.apps);
  const chooseMode = (mode: PermissionMode) => {
    if (busy || snapshot.mode === mode) return;
    const apply = () => void change(() => permissions.setMode(modeChange(mode).mode, false));
    if (mode === 'yolo') confirm(overlay, settingsText, {title: t('confirmYoloTitle'), message: t('confirmYoloBody'), confirmLabel: t('confirmYoloAction'), destructive: true, onConfirm: apply});
    else apply();
  };
  const filters = APP_FILTERS.filter(value => value !== 'root' || filter === 'root' || filterCount(apps, 'root') > 0);
  return <Page title={t('title')}>
    <ListGroup title={t('modeSection')}>
      {PERMISSION_MODES.map(mode => <ListRow key={mode} type="select" label={t.mode(mode)}
        note={mode === 'deny' ? `${t('recommended')} · ${t.modeBody(mode)}` : t.modeBody(mode)} selected={snapshot.mode === mode} disabled={busy}
        onPress={() => chooseMode(mode)} />)}
    </ListGroup>
    {/* Open access only: Root for every app, off by default and confirmed before it turns on. */}
    {snapshot.mode === 'yolo' ? <ListGroup>
      <ListRow type="toggle" label={t('rootForAll')} note={snapshot.allowRootInYolo ? t('rootForAllOn') : t('rootForAllOff')}
        noteTone={snapshot.allowRootInYolo ? 'destructive' : 'secondary'} selected={snapshot.allowRootInYolo} disabled={busy}
        onValueChange={allow => {
          const apply = () => void change(() => permissions.setMode('yolo', allow));
          if (allow) confirm(overlay, settingsText, {title: t('confirmRootAllTitle'), message: t('confirmRootAllBody'),
            confirmLabel: t('confirmRootAllAction'), destructive: true, onConfirm: apply});
          else apply();
        }} />
    </ListGroup> : null}
    {recent.length ? <ListGroup title={t('recentSection')}>
      {recent.map(({event, app}) => {
        const actor = eventActor(event.by);
        const status = event.decision === 'denied' ? t(actor === 'agent' ? 'agentBlocked' : 'blocked') : t(actor === 'agent' ? 'agentAllowed' : 'allowed');
        const facts = [t.scope(event.scope), t.time(relativeTime(event.at, now))].join(' · ');
        return <ListRow key={`${event.packageName}-${event.scope}`} type={app ? 'nav' : 'info'} label={app?.label ?? event.label}
          note={app ? facts : `${facts} · ${t('notInstalled')}`} status={{tone: event.decision === 'denied' ? 'error' : 'active', label: status}}
          onPress={app ? () => push({name: 'appDetail', params: {package: app.packageName}}) : undefined} />;
      })}
    </ListGroup> : null}
    <NotedGroup title={t('appsSection')} note={apps.length ? t.appCount(visible.length) : undefined}>
      {apps.length ? <>
        <View style={{paddingVertical: space.regular}}>
          <SearchField value={query} onChangeText={setQuery} placeholder={t('search')} onClear={() => setQuery('')} autoCapitalize="none" autoCorrect={false} />
        </View>
        <ListRow label={settingsText('appFilter')} value={t(`filter.${filter}`)} onPress={() => setFilterSheet(true)} />
      </> : null}
      {!apps.length ? <EmptyState message={t('noApps')} />
        : !visible.length ? <EmptyState message={t('noMatches')} actionLabel={t('clearFilters')} onAction={() => { setQuery(''); setFilter('all'); }} />
          : visible.map(app => <ListRow key={app.packageName} label={app.label} note={summaryText(app, t)}
            status={app.effectiveScopes['taku.root'] ? {tone: 'error', label: t('root')} : undefined}
            onPress={() => push({name: 'appDetail', params: {package: app.packageName}})} />)}
    </NotedGroup>
    <SelectSheet visible={filterSheet} title={settingsText('appFilter')} onClose={() => setFilterSheet(false)}
      options={filters.map(value => ({key: value, label: t(`filter.${value}`), note: String(filterCount(apps, value)), selected: value === filter, onSelect: () => setFilter(value)}))} />
  </Page>;
}

/** One app's access: each scope on its own switch, Root only after a confirmation, and back to the mode default. */
export function AppDetailPage({params}: {params: Record<string, string>}) {
  const {t: settingsText} = useSettings();
  const overlay = useOverlay();
  const {t, snapshot, failed, busy, change, permissions} = usePermissions();
  const entry = snapshot?.apps.find(app => app.packageName === params.package);
  if (!snapshot || !entry) return <Page title={t('title')}><ListGroup>
    {failed || snapshot ? <ListRow type="info" label={snapshot ? t('errorNotFound') : t('readFailed')} /> : <SkeletonRow note />}
  </ListGroup></Page>;
  const toggle = (scope: PermissionScope) => {
    if (busy || !scopeEditable(snapshot, scope, entry)) return;
    const allowed = !entry.effectiveScopes[scope];
    const apply = () => void change(() => permissions.setScope(entry.packageName, scope, allowed));
    if (scope === 'taku.root' && allowed) confirm(overlay, settingsText, {title: t('confirmRootTitle', {app: entry.label}),
      message: t('confirmRootBody', {app: entry.label}), confirmLabel: t('confirmRootAction'), destructive: true, onConfirm: apply});
    else apply();
  };
  const facts = [entry.versionName ? `${t('version')} ${entry.versionName}` : null, entry.grantSource !== 'default' ? t(`source.${entry.grantSource}`) : null,
    entry.enabled ? null : t('disabledApp')].filter(Boolean).join(' · ');
  return <Page title={entry.label}>
    <ListGroup>
      <ListRow type="info" label={entry.packageName} note={facts || undefined} />
    </ListGroup>
    {entry.grantSource === 'auto' && entry.autoReason ? <View style={{gap: space.small}}>
      <TakuText variant="label/16">{t('agentAssessment')}</TakuText>
      <Note>{t.autoReason(entry.autoReason)}</Note>
    </View> : null}
    {snapshot.mode === 'deny' ? <View style={{gap: space.regular}}>
      <Note>{t('denyBanner')}</Note>
      <Button label={t('switchToManual')} hierarchy="secondary" disabled={busy} onPress={() => void change(() => permissions.setMode('manual', false))} />
    </View> : null}
    <ListGroup title={settingsText('accessScopes')}>
      {PERMISSION_SCOPES.map(scope => {
        const note = scopeNote(snapshot, entry, scope);
        return <ListRow key={scope} type="toggle" label={t.scope(scope)} note={[t.scopeHint(scope), note ? t(`note.${note}`) : null].filter(Boolean).join(' ')}
          noteTone={scope === 'taku.root' && entry.effectiveScopes[scope] ? 'destructive' : 'secondary'}
          selected={entry.effectiveScopes[scope]} disabled={busy || !scopeEditable(snapshot, scope, entry)} onValueChange={() => toggle(scope)} />;
      })}
    </ListGroup>
    {entry.grantSource !== 'default' ? <ListGroup>
      <ListRow type="action" label={t('resetToMode')} disabled={busy} onPress={() => void change(() => permissions.reset(entry.packageName))} />
    </ListGroup> : null}
  </Page>;
}
