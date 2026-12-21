import React, {useEffect, useState} from 'react';
import {Linking, View} from 'react-native';
import {ListGroup, ListRow, SkeletonRow, TextField} from '../../design-system';
import {holdSecureScreen} from '../../native/agent';
import {ChatGptAccount, SignInCode} from '../AccountSettings';
import {confirm, failureText, Note, NotedGroup, Page, SecretDialog, useOperation, useOverlay, useSettings} from '../kit';
import {useGatewayRead} from '../hooks';
import {CODEX, planName, runtimeDownload, runtimeStatus, type AgentRuntime, type RuntimeAccount, type RuntimeList} from '../model';

/** Sign-in pages a runtime may open; anything else is shown as unavailable. */
const signInHosts = ['claude.ai', 'console.anthropic.com', 'platform.claude.com', 'auth.openai.com', 'chatgpt.com',
  'platform.deepseek.com', 'accounts.google.com'];

/**
 * One agent runtime's sign-in: Codex signs in with ChatGPT; Claude Code, DSH and other runtimes
 * with their own subscription or an API key. Whether the runtime uses this or a Magpie model is
 * chosen in Models › Main assistant.
 */
export function RuntimePage({params}: {params: Record<string, string>}) {
  const id = params.id ?? CODEX;
  const {t, refreshSystem} = useSettings();
  const list = useGatewayRead<RuntimeList>('runtime/list', {}, {intervalMs: 1500,
    follow: value => value.runtimes.some(runtime => runtime.id === id &&
      (runtimeStatus(runtime, t).signingIn || runtimeDownload(runtime, value.active === id, t)?.poll === true))});
  const runtime = list.value?.runtimes.find(item => item.id === id);
  const name = runtime?.name || (id === CODEX ? 'Codex' : id);
  if (id === CODEX) {
    return <Page title={name}>
      <ChatGptAccount onChanged={() => { refreshSystem(); void list.read(); }} />
      <Note>{t('codexAccountNote')}</Note>
    </Page>;
  }
  return <Page title={name}>
    {runtime?.download ? <RuntimeFiles runtime={runtime} active={list.value?.active === id} refresh={list.read} /> : null}
    {runtime ? <RuntimeAccountGroups runtime={runtime} onChanged={account => {
      if (list.value) list.show({...list.value, runtimes: list.value.runtimes.map(item => item.id === id ? {...item, account} : item)});
      void list.read();
      refreshSystem();
    }} /> : <ListGroup>{list.failed ? <ListRow type="info" label={t('unavailableTitle')} /> : <SkeletonRow note />}</ListGroup>}
  </Page>;
}

function RuntimeFiles({runtime, active, refresh}: {runtime: AgentRuntime; active: boolean; refresh: () => Promise<void>}) {
  const {call, refreshSystem, t} = useSettings();
  const {busy, run} = useOperation();
  const overlay = useOverlay();
  const view = runtimeDownload(runtime, active, t);
  if (!view) return null;
  const name = runtime.name || runtime.id;
  const error = runtime.download?.error;
  const change = (action: 'runtime/install' | 'runtime/install/cancel' | 'runtime/uninstall' | 'runtime/select') =>
    void run(async () => {
      try {
        await call(action, {id: action === 'runtime/select' ? CODEX : runtime.id});
      } finally {
        await refresh();
        refreshSystem();
      }
    });
  if (!view.summary && !view.remove && !view.install && !view.fallback && !error) return null;
  return <>
    {view.summary ? <Note>{view.summary}</Note> : null}
    {error && runtime.download?.state !== 'unavailable' ? <Note>{failureText(error, t)}</Note> : null}
    {view.fallback ? <Note>{t('rtFallback')}</Note> : null}
    {view.pause || view.install || view.remove || view.fallback ? <ListGroup>
      {view.pause ? <ListRow type="action" label={t('rtPause')} disabled={busy}
        onPress={() => change('runtime/install/cancel')} /> : null}
      {view.install ? <ListRow type="action" label={view.install} disabled={busy} onPress={() => confirm(overlay, t, {
        title: t('rtInstallTitle', {name}), message: view.cost, confirmLabel: view.install!,
        onConfirm: () => change('runtime/install'),
      })} /> : null}
      {view.fallback ? <ListRow type="action" label={t('rtCodex')} disabled={busy} onPress={() => change('runtime/select')} /> : null}
      {view.remove ? <ListRow type="destructive" label={t('rtRemove')} disabled={busy} onPress={() => confirm(overlay, t, {
        title: t('rtRemoveTitle', {name}), message: t('rtKeep'), confirmLabel: t('rtRemove'), destructive: true,
        onConfirm: () => change('runtime/uninstall'),
      })} /> : null}
    </ListGroup> : null}
  </>;
}

function RuntimeAccountGroups({runtime, onChanged}: {runtime: AgentRuntime; onChanged: (account: RuntimeAccount) => void}) {
  const {t, call, toast} = useSettings();
  const overlay = useOverlay();
  const {busy, run} = useOperation();
  const account = runtime.account ?? {};
  const subscription = account.subscription ?? {};
  const status = runtimeStatus(runtime, t);
  const name = runtime.name || runtime.id;
  const pending = subscription.phase === 'pending';
  const code = pending ? subscription.code ?? '' : '';
  const page = pending && subscription.url ? (() => {
    const match = /^https:\/\/([^/?#@]+)(?:[/?#]|$)/.exec(subscription.url);
    return match && signInHosts.includes(match[1].toLowerCase()) ? subscription.url : null;
  })() : null;
  useEffect(() => (status.signingIn ? holdSecureScreen() : undefined), [status.signingIn]);

  const act = (action: 'runtime/account/login' | 'runtime/account/cancel' | 'runtime/account/clear', done?: string) => void run(async () => {
    const next = await call<RuntimeAccount>(action, {id: runtime.id});
    onChanged(next);
    if (done) toast(done);
    if (action === 'runtime/account/login' && next.subscription?.url && !next.subscription.code) {
      const match = /^https:\/\/([^/?#@]+)(?:[/?#]|$)/.exec(next.subscription.url);
      if (match && signInHosts.includes(match[1].toLowerCase())) void Linking.openURL(next.subscription.url).catch(() => undefined);
    }
  });
  const enterCode = () => overlay.present(<SecretDialog title={t('enterCodeTitle', {name})} placeholder={t('codePlaceholder')} revealed
    confirmLabel={t('confirm')} onSubmit={async field => {
      // The code goes from the native field to the gateway as the credential of runtime/account/auth.
      onChanged(await field.submit<RuntimeAccount>('runtime/account/auth', {id: runtime.id}));
    }} />);
  const editKey = () => overlay.present(<ApiKeyDialog runtime={runtime} onSaved={onChanged} />);
  const signOut = () => confirm(overlay, t, {
    title: t('signOutRuntimeTitle', {name}), message: t('signOutRuntimeBody', {name}), confirmLabel: t('signOut'), destructive: true,
    onConfirm: () => act('runtime/account/clear', t('signedOut')),
  });

  if (!runtime.installed) {
    if (runtime.download) return null;
    return <ListGroup><ListRow type="info" label={name} status={{tone: 'idle', label: t('runtimeNotInstalled')}} /></ListGroup>;
  }
  return <>
    {subscription.phase === 'reauth_required' ? <Note>{t('rtReauth')}</Note> : null}
    {account.supportsSubscription || subscription.supported ? <NotedGroup title={account.subscriptionLabel || t('subscription')}
      note={status.signingIn && !code ? t('signInNote') : undefined}>
      <ListRow type="info" label={name} status={subscription.connected
        ? {tone: 'active', label: subscription.plan ? t('runtimeSignedInPlan', {plan: planName(subscription.plan)}) : t('runtimeSignedIn')}
        : {tone: 'idle', label: status.signingIn ? t('runtimeSigningIn') : t('accountSignedOut')}} />
      {code ? <View><SignInCode code={code} label={t('deviceCode')} /></View> : null}
      {pending && page ? <ListRow type="external" label={t('openPage')} disabled={busy} onPress={() => void Linking.openURL(page).catch(() => toast(t('openFailed'), 'error'))} /> : null}
      {pending && !code && page ? <ListRow type="action" label={t('enterCode')} disabled={busy} onPress={enterCode} /> : null}
      {status.signingIn ? <ListRow type="destructive" label={t('cancelSignIn')} disabled={busy} onPress={() => act('runtime/account/cancel')} /> : null}
      {!status.signingIn && !subscription.connected ? <ListRow type="action" label={t('signIn')} disabled={busy} onPress={() => act('runtime/account/login')} /> : null}
    </NotedGroup> : null}
    <ListGroup title={t('apiKey')}>
      <ListRow label={t('apiKey')} value={account.keyMasked || t('apiKeyNotSet')} disabled={busy} onPress={editKey} />
      {account.baseUrl ? <ListRow type="info" label={t('baseUrl').replace(/ \(.*\)|（.*）/, '')} value={account.baseUrl} /> : null}
    </ListGroup>
    {account.configured || subscription.connected || account.keyMasked ? <ListGroup>
      <ListRow type="destructive" label={t('signOut')} disabled={busy} onPress={signOut} />
    </ListGroup> : null}
    <Note>{t('runtimeChooseInModels')}</Note>
  </>;
}

/** The API key and its optional base URL; the key goes from the native field to the gateway. */
function ApiKeyDialog({runtime, onSaved}: {runtime: AgentRuntime; onSaved: (account: RuntimeAccount) => void}) {
  const {t, toast} = useSettings();
  const account = runtime.account ?? {};
  const name = runtime.name || runtime.id;
  const [baseUrl, setBaseUrl] = useState(account.baseUrl ?? '');
  return <SecretDialog title={t('apiKeyTitle', {name})} message={t('keySwitchesDirect', {name})}
    placeholder={account.keyMasked || t('keyFieldPlaceholder')} confirmLabel={t('save')}
    footer={<TextField value={baseUrl} onChangeText={setBaseUrl} label={t('baseUrl')} placeholder={t('baseUrlPlaceholder')}
      autoCapitalize="none" autoCorrect={false} keyboardType="url" />}
    onSubmit={async field => {
      const next = await field.submit<RuntimeAccount>('runtime/account/save',
        {id: runtime.id, connectionMode: 'direct', authKind: 'api_key', magpieModel: '', baseUrl: baseUrl.trim()});
      onSaved(next);
      toast(t('keySaved'));
    }} />;
}
