import React, {useEffect, useMemo, useState} from 'react';
import {AppState, View} from 'react-native';
import {AccountCard, ListGroup, ListRow, space, type StatusTone} from '../../design-system';
import {useChatAppearance} from '../../chat/chatTheme';
import {saveChatAppearance} from '../../native/chatAppearance';
import {readCardImageFetch, saveCardImageFetch} from '../../native/cardImageFetch';
import {createNativeAppPermissionsRepository} from '../../model/appPermissionsRepository';
import {hasAnyGrant, rootExposure, type AppPermissionsSnapshot} from '../../model/appPermissions';
import {activeSources} from '../../model/proactiveEvents';
import {createNativeEventsRepository} from '../../model/proactiveEventsRepository';
import {permissionTextFor} from '../../i18n/permissions';
import {proactiveTextFor} from '../../i18n/proactive';
import type {SettingsText} from '../../i18n/settings';
import {failureText, Note, Page, SelectSheet, useOperation, useSettings} from '../kit';
import {useGatewayRead} from '../hooks';
import {callSections, initials, type RuntimeList, type TakuAccountSummary} from '../model';

type Receipt = {undo?: Record<string, unknown>};

/** The account card: the Taku account (Taku Credits and app connections) or how to sign in. */
export function accountSummary(account: TakuAccountSummary | undefined, enabled: boolean, t: SettingsText):
  {name: string; initial: string; status: {tone: StatusTone; label: string}} {
  const signedIn = account?.authState === 'signed_in' || account?.authState === 'refreshing';
  const email = account?.email || '';
  const name = signedIn && email ? email.replace(/@.*/, '') : t('accountName');
  const initial = signedIn && email ? initials(email) : 'T';
  if (!enabled) return {name, initial, status: {tone: 'idle', label: t('accountPaused')}};
  switch (account?.authState) {
    case 'signed_in':
    case 'refreshing':
      return {name, initial, status: typeof account.creditsBalance === 'number'
        ? {tone: account.transientOffline ? 'idle' : 'active', label: t('accountCredits', {balance: account.creditsBalance.toFixed(2)})}
        : {tone: 'active', label: email}};
    case 'oauth_pending': return {name, initial, status: {tone: 'idle', label: t('accountSigningIn')}};
    case 'expired': return {name, initial, status: {tone: 'error', label: t('accountExpired')}};
    case 'locked_boot': return {name, initial, status: {tone: 'idle', label: t('accountLocked')}};
    default: return {name, initial, status: {tone: 'idle', label: t('accountSignedOut')}};
  }
}

/**
 * Settings home: the account card, then Taku, Intelligence, Access, Activity and Appearance, with
 * Developer last. Turning Taku off greys the rows that depend on it; their values are kept.
 */
export function HomePage() {
  const {t, call, push, route, toast, system, refreshSystem, language, preview} = useSettings();
  const {busy, run} = useOperation();
  const appearance = useChatAppearance();
  const [cardPhotos, setCardPhotos] = useState(() => preview || readCardImageFetch());
  const [themeSheet, setThemeSheet] = useState(false);
  const [now] = useState(Date.now);
  const runtimes = useGatewayRead<RuntimeList>('runtime/list');
  const permissionText = permissionTextFor(language);
  const proactiveText = proactiveTextFor(language);
  const [permissions, setPermissions] = useState<AppPermissionsSnapshot | null>(null);
  const [proactivity, setProactivity] = useState<{sources: number; waiting: number} | null>(null);
  const permissionRepository = useMemo(() => createNativeAppPermissionsRepository((action, params) => call(action, params)), [call]);
  const eventsRepository = useMemo(() => createNativeEventsRepository((operation, args) => call('events', {operation, args})), [call]);

  useEffect(() => {
    let active = true;
    // Summaries for the App access and Proactivity rows; without an answer the rows show no value.
    const read = () => {
      void permissionRepository.read().then(result => { if (active && result.ok) setPermissions(result.value); });
      void (async () => {
        const bindings = await eventsRepository.bindings();
        if (!bindings.ok) return;
        const proposals = await eventsRepository.proposals();
        if (active) setProactivity({sources: activeSources(bindings.value), waiting: proposals.ok ? proposals.value.length : 0});
      })();
    };
    read();
    const subscription = AppState.addEventListener('change', state => { if (state === 'active') read(); });
    return () => { active = false; subscription.remove(); };
  }, [eventsRepository, permissionRepository]);

  if (!system) return null;
  const enabled = system.enabled;
  const account = accountSummary(system.takuAccount, enabled, t);
  const activeRuntime = runtimes.value?.runtimes.find(runtime => runtime.id === runtimes.value?.active);
  const memoryApp = system.apps.find(app => app.id === 'memory');
  const today = callSections(system.usage, now).today.length;

  const mutate = (action: 'setSystemAi' | 'manageSystemAi', params: Record<string, unknown>) => void run(async () => {
    const result = await call<Receipt>(action, params);
    refreshSystem();
    const receipt = result.undo;
    if (receipt) toast(t('updated'), 'success', {label: t('undo'), onPress: () => void run(async () => {
      await call('restoreSystemAi', {undo: receipt});
      refreshSystem();
      toast(t('undone'));
    })});
  });
  const openFeature = (feature: 'audio' | 'ime' | 'memory') => void run(async () => {
    await call('manageSystemAi', {operation: 'openFeature', feature});
  }, problem => failureText(problem, t));

  const permissionSummary = permissions ? [permissionText.mode(permissions.mode),
    permissions.apps.some(app => hasAnyGrant(app.effectiveScopes))
      ? permissionText('entryAllowed', {n: permissions.apps.filter(app => hasAnyGrant(app.effectiveScopes)).length}) : null,
  ].filter(Boolean).join(' · ') : undefined;
  const rootForAll = permissions ? rootExposure(permissions) === 'all' : false;
  const proactivitySummary = proactivity ? [
    proactivity.sources ? proactiveText.plural('entrySourceOne', 'entrySources', proactivity.sources) : proactiveText('entryOff'),
    proactivity.waiting ? proactiveText.plural('entryWaitingOne', 'entryWaiting', proactivity.waiting) : null,
  ].filter(Boolean).join(' · ') : undefined;

  return <Page title={t('title')}>
    <AccountCard initial={account.initial} name={account.name} status={account.status} onPress={() => push({name: 'account'})} />
    <ListGroup title={t('groupTaku')}>
      <ListRow type="toggle" label={t('enableTaku')} note={enabled ? t('enableTakuNote') : t('enableTakuOffNote')} selected={enabled}
        disabled={busy} onValueChange={value => mutate('setSystemAi', {enabled: value})} />
    </ListGroup>
    <ListGroup title={t('groupIntelligence')}>
      <ListRow label={t('models')} value={activeRuntime?.name} disabled={!enabled} onPress={() => push({name: 'models'})} />
      <ListRow type="external" label={t('memory')} value={memoryApp ? (memoryApp.enabled ? t('on') : t('off')) : undefined}
        disabled={!enabled} onPress={() => openFeature('memory')} />
      <ListRow type="external" label={t('voice')} disabled={!enabled || !system.audioAvailable} onPress={() => openFeature('audio')} />
      <ListRow type="external" label={t('keyboard')} disabled={!enabled} onPress={() => openFeature('ime')} />
    </ListGroup>
    <ListGroup title={t('groupAccess')}>
      <ListRow label={t('appAccess')} value={rootForAll ? undefined : permissionSummary}
        status={rootForAll ? {tone: 'error', label: permissionText('entryRootForAll')} : undefined} onPress={() => route('/app-permissions')} />
      <ListRow type="toggle" label={t('screenshots')} note={t('screenshotsNote')} selected={system.assistScreenshotsEnabled}
        disabled={busy || !enabled} onValueChange={value => mutate('manageSystemAi', {operation: 'setAssistScreenshots', enabled: value})} />
      <ListRow label={t('connectors')} disabled={!enabled} onPress={() => route('/connectors')} />
      <ListRow label={t('plugins')} disabled={!enabled} onPress={() => route('/plugin-market')} />
      <ListRow label={t('proactivity')} value={proactivitySummary} disabled={!enabled} onPress={() => route('/proactive-events')} />
    </ListGroup>
    <ListGroup title={t('groupActivity')}>
      <ListRow label={t('usage')} onPress={() => push({name: 'usage'})} />
      <ListRow label={t('workspaces')} onPress={() => route('/workspaces')} />
      <ListRow label={t('recentCalls')} value={today ? String(today) : undefined} onPress={() => push({name: 'calls'})} />
    </ListGroup>
    <ListGroup title={t('groupAppearance')}>
      <ListRow label={t('theme')} value={appearance === 'dark' ? t('themeDark') : t('themeLight')} onPress={() => setThemeSheet(true)} />
      <ListRow type="toggle" label={t('cardPhotos')} note={t('cardPhotosNote')} selected={cardPhotos}
        onValueChange={value => {
          const saved = saveCardImageFetch(value);
          if (saved === null) toast(t('cardPhotosFailed'), 'error'); else setCardPhotos(saved);
        }} />
    </ListGroup>
    <View style={{gap: space.small}}>
      <ListGroup><ListRow label={t('developer')} onPress={() => push({name: 'developer'})} /></ListGroup>
      {!enabled ? <Note>{t('enableTakuOffNote')}</Note> : null}
    </View>
    <SelectSheet visible={themeSheet} title={t('theme')} onClose={() => setThemeSheet(false)} options={(['dark', 'light'] as const).map(option => ({
      key: option, label: option === 'dark' ? t('themeDark') : t('themeLight'), note: option === 'dark' ? t('themeDarkNote') : t('themeLightNote'),
      selected: appearance === option,
      onSelect: () => { if (!saveChatAppearance(option)) toast(t('themeFailed'), 'error'); },
    }))} />
  </Page>;
}
