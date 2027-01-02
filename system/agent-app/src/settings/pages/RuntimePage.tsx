import React, {useEffect, useState} from 'react';
import {Linking} from 'react-native';
import {ListGroup, ListRow, SkeletonRow, TextField} from '../../design-system';
import {holdSecureScreen} from '../../native/agent';
import * as Clipboard from 'expo-clipboard';
import {AgyRuntimeAccount} from '../AgyRuntimeAccount';
import {ChatGptAccount} from '../AccountSettings';
import {CodeTile, SignInStep, StepButton, StepLink, StepLinks, useCopy} from '../signIn';
import {confirm, DialogField, failureText, HIDDEN_KEY, Note, NotedGroup, Page, SecretDialog, SelectSheet, useOperation, useOverlay, useSettings} from '../kit';
import {useGatewayRead} from '../hooks';
import {AGY, CODEX, acceptsRuntimeQuote, goAccountParams, magpieAccountParams, modelName, runtimeMagpieModels, planName, runtimeName, runtimeCost, runtimeDownload, runtimeStatus, runtimeTraffic, type AgentRuntime, type Connection, type RuntimeAccount, type RuntimeList} from '../model';

/** Sign-in pages a runtime may open; anything else is shown as unavailable. */
const signInHosts = ['claude.ai', 'console.anthropic.com', 'platform.claude.com', 'auth.openai.com', 'chatgpt.com',
  'platform.deepseek.com', 'accounts.google.com'];

/**
 * One agent runtime's sign-in: Codex signs in with ChatGPT; Claude Code, DSH and other runtimes
 * with their own subscription or an API key. Whether the runtime uses this or a Magpie model is
 * chosen in Agent › Model.
 */
export function RuntimePage({params}: {params: Record<string, string>}) {
  const id = params.id ?? CODEX;
  const {t, refreshSystem, focused} = useSettings();
  const list = useGatewayRead<RuntimeList>('runtime/list', focused ? {} : null, {intervalMs: 1500, idleIntervalMs: id === AGY ? 3000 : undefined,
    follow: value => value.runtimes.some(runtime => runtime.id === id &&
      (runtimeStatus(runtime, t).signingIn || runtimeDownload(runtime, value.active === id, t)?.poll === true))});
  const runtime = list.value?.runtimes.find(item => item.id === id);
  const name = runtimeName(runtime ?? {id});
  if (id === CODEX) {
    return <Page title={name}>
      <ChatGptAccount onChanged={() => { refreshSystem(); void list.read(); }} />
      <Note>{t('codexAccountNote')}</Note>
    </Page>;
  }
  if (!runtime) return <Page title={name}>
    <ListGroup>{list.failed || list.value
      ? <ListRow type="action" label={t('retry')} note={t('unavailableTitle')} onPress={() => void list.read()} />
      : <SkeletonRow note />}</ListGroup>
  </Page>;
  const active = list.value?.active === id;
  const onChanged = (account: RuntimeAccount) => {
    if (list.value) list.show({...list.value, runtimes: list.value.runtimes.map(item => item.id === id ? {...item, account} : item)});
    void list.read();
    refreshSystem();
  };
  const installedBytes = runtimeTraffic(runtime, t, 'install');
  const updateBytes = runtimeTraffic(runtime, t, 'update');
  return <Page title={name}>
    {id === AGY ? <>
      <Note>{t('rtAgyIntro')}</Note>
      {runtime.installed ? <ListGroup><ListRow type="info" label={t('rtVersion')}
        value={runtime.version || t('rtUpdateUnknown')} /></ListGroup> : null}
      {active && runtime.installed && runtime.download?.state === 'installed' ? <Note>{t('rtActive')}</Note> : null}
      {installedBytes ? <Note>{installedBytes}</Note> : null}
      {updateBytes ? <Note>{updateBytes}</Note> : null}
    </> : null}
    {!runtime.installed || runtime.download ? <RuntimeFiles runtime={runtime} active={active} refresh={list.read} /> : null}
    {runtime.installed && runtime.download?.state !== 'removing' ? id === AGY
      ? <AgyRuntimeAccount runtime={runtime} active={active} onChanged={onChanged} />
      : <RuntimeAccountGroups runtime={runtime} fromAgent={params.from === 'agent' && !active} onChanged={onChanged} /> : null}
  </Page>;
}

function RuntimeFiles({runtime, active, refresh}: {runtime: AgentRuntime; active: boolean; refresh: () => Promise<void>}) {
  const {call, refreshSystem, t} = useSettings();
  const {busy, run} = useOperation();
  const overlay = useOverlay();
  const view = runtimeDownload(runtime, active, t);
  const name = runtimeName(runtime);
  const error = runtime.download?.error;
  const change = (action: 'runtime/install' | 'runtime/install/cancel' | 'runtime/cancelDownload' | 'runtime/uninstall' | 'runtime/select') =>
    void run(async () => {
      try {
        if (action === 'runtime/install') {
          const current = await call<AgentRuntime>('runtime/read', {id: runtime.id});
          if (!acceptsRuntimeQuote(runtime, current, t)) {
            if (!current.installed) throw new Error('RUNTIME_COST_CHANGED');
            return;
          }
        }
        await call(action, {id: action === 'runtime/select' ? CODEX : runtime.id});
      } finally {
        await refresh();
        refreshSystem();
      }
    });
  if (!view || (runtime.download?.state === 'installed' && !runtime.installed)) {
    return <NotedGroup note={t('rtNeedsImage', {name})}>
      <ListRow type="info" label={name} value={t('rtUnavailableShort')} />
      {active && runtime.id !== AGY ? <ListRow type="action" label={t('rtCodex')} disabled={busy} onPress={() => change('runtime/select')} /> : null}
    </NotedGroup>;
  }
  const retryStatus = runtime.download?.state === 'unavailable' && error === 'RUNTIME_UNAVAILABLE';
  if (!view.summary && !view.remove && !view.install && !view.fallback && !error) return null;
  return <>
    {view.summary ? <Note>{view.summary}</Note> : null}
    {error && runtime.download?.state !== 'unavailable' ? <Note>{failureText(error, t)}</Note> : null}
    {view.fallback ? <Note>{t('rtFallback')}</Note> : null}
    {retryStatus || view.pause || view.cancel || view.install || view.remove || view.fallback ? <ListGroup>
      {retryStatus ? <ListRow type="action" label={t('retry')} onPress={() => void refresh()} /> : null}
      {view.pause ? <ListRow type="action" label={t('rtPause')} disabled={busy}
        onPress={() => change('runtime/install/cancel')} /> : null}
      {view.cancel ? <ListRow type="destructive" label={t('rtCancelDownload')} disabled={busy} onPress={() => confirm(overlay, t, {
        title: t('rtCancelDownload'), message: t('rtCancelBody'), confirmLabel: t('rtCancelDownload'), destructive: true,
        onConfirm: () => change('runtime/cancelDownload'),
      })} /> : null}
      {view.install ? <ListRow type="action" label={view.install} disabled={busy} onPress={() => confirm(overlay, t, {
        title: t('rtInstallTitle', {name}), message: runtimeCost(runtime, runtime.download!.remainingBytes, t), confirmLabel: view.install!,
        onConfirm: () => change('runtime/install'),
      })} /> : null}
      {view.fallback ? <ListRow type="action" label={t('rtCodex')} disabled={busy} onPress={() => change('runtime/select')} /> : null}
      {view.remove ? <ListRow type="destructive" label={t('rtRemove')} disabled={busy} onPress={() => confirm(overlay, t, {
        title: t('rtRemoveTitle', {name}), message: t('rtKeep'), confirmLabel: t('remove'), destructive: true,
        onConfirm: () => change('runtime/uninstall'),
      })} /> : null}
    </ListGroup> : null}
  </>;
}

function RuntimeAccountGroups({runtime, onChanged, fromAgent}: {
  runtime: AgentRuntime; onChanged: (account: RuntimeAccount) => void; fromAgent: boolean;
}) {
  const {t, call, toast, back, refreshSystem} = useSettings();
  const connection = useGatewayRead<Connection>('manageSystemAi', {operation: 'readConnection'});
  const [chooseModel, setChooseModel] = useState(false);
  const overlay = useOverlay();
  const {busy, run} = useOperation();
  const account = runtime.account ?? {};
  const subscription = account.subscription ?? {};
  const status = runtimeStatus(runtime, t);
  const name = runtimeName(runtime);
  const [chooseGo, setChooseGo] = useState(false);
  const hosts = account.openCode ? ['opencode.ai'] : signInHosts;
  const pending = subscription.phase === 'pending';
  const code = pending ? subscription.code ?? '' : '';
  const page = pending && subscription.url ? (() => {
    const match = /^https:\/\/([^/?#@]+)(?:[/?#]|$)/.exec(subscription.url);
    return match && hosts.includes(match[1].toLowerCase()) ? subscription.url : null;
  })() : null;
  useEffect(() => (status.signingIn ? holdSecureScreen() : undefined), [status.signingIn]);

  const act = (action: 'runtime/account/login' | 'runtime/account/cancel' | 'runtime/account/clear', done?: string) => void run(async () => {
    const next = await call<RuntimeAccount>(action, {id: runtime.id});
    onChanged(next);
    if (done) toast(done);
    if (action === 'runtime/account/login' && next.subscription?.url && !next.subscription.code) {
      const match = /^https:\/\/([^/?#@]+)(?:[/?#]|$)/.exec(next.subscription.url);
      if (match && hosts.includes(match[1].toLowerCase())) void Linking.openURL(next.subscription.url).catch(() => undefined);
    }
  });
  const openPage = () => {
    if (!page) return;
    // The code is on the clipboard when the page asks for it.
    if (code) void Clipboard.setStringAsync(code).catch(() => undefined);
    void Linking.openURL(page).catch(() => toast(t('openFailed'), 'error'));
  };
  const copy = useCopy();
  const enterCode = () => overlay.present(<SecretDialog title={t('enterCodeTitle', {name})} placeholder={t('codePlaceholder')} revealed
    confirmLabel={t('confirm')} onSubmit={async field => {
      // The code goes from the native field to the gateway as the credential of runtime/account/auth.
      onChanged(await field.submit<RuntimeAccount>('runtime/account/auth', {id: runtime.id}));
    }} />);
  const editKey = () => overlay.present(<ApiKeyDialog runtime={runtime} onSaved={onChanged} />);
  const reset = !!account.openCode;
  const resetLabel = t(reset ? 'rtMagpieReset' : 'signOut');
  const signOut = () => confirm(overlay, t, {
    title: reset ? resetLabel : t('signOutRuntimeTitle', {name}),
    message: t(reset ? 'rtOcReset' : 'signOutRuntimeBody', {name}), confirmLabel: resetLabel, destructive: true,
    onConfirm: () => act('runtime/account/clear', t(reset ? 'updated' : 'signedOut')),
  });

  const models = runtimeMagpieModels(account, connection.value?.models ?? [], t);
  const supportsLogin = !!(account.supportsSubscription || subscription.supported);
  const label = account.subscriptionLabel || t('subscription');
  const cancel = <StepLink label={t('cancel')} icon="chevronLeft" disabled={busy} onPress={() => act('runtime/account/cancel')} />;
  return <>
    {!supportsLogin && !status.connected ? <Note>{t(models.length ? 'rtKeyOrMagpie' : 'rtKeyOnly', {name})}</Note> : null}
    {fromAgent && status.connected ? <ListGroup>
      <ListRow type="action" label={t('rtUse', {name})} disabled={busy} onPress={() => void run(async () => {
        await call('runtime/select', {id: runtime.id});
        refreshSystem();
        toast(t('updated'));
        back();
      })} />
    </ListGroup> : null}
    {account.openCode && subscription.phase === 'failed' ? <Note>{t('rtGoFailed')}</Note> : null}
    {account.openCode && subscription.connected ? <>
      <ListGroup title="OpenCode Go">
        <ListRow label={account.goModel ?? 'OpenCode Go'} disabled={busy}
          note={account.authKind === 'subscription' ? t('rtGoActive') : t('rtGoChoose')} onPress={() => setChooseGo(true)} />
      </ListGroup>
      <SelectSheet visible={chooseGo} title="OpenCode Go" onClose={() => setChooseGo(false)}
        options={(account.goModels ?? []).map(id => ({key: id, label: id,
          selected: account.authKind === 'subscription' && id === account.goModel,
          onSelect: () => void run(async () => {
            onChanged(await call<RuntimeAccount>('runtime/account/save', goAccountParams(runtime.id, id)));
            toast(t('updated'));
          })}))} />
    </> : supportsLogin ? subscription.connected ? <ListGroup title={label}>
      <ListRow type="info" label={name} status={{tone: 'active',
        label: subscription.plan ? t('runtimeSignedInPlan', {plan: planName(subscription.plan)}) : t('runtimeSignedIn')}} />
    </ListGroup> : pending && code ? <SignInStep title={label} line={t('rtCodeLine')}>
      <CodeTile code={code} label={t('signInCode')} copyLabel={t('copyCode')} onCopy={() => copy(code, t('codeCopied'))} />
      <StepButton label={t('openPage')} icon="arrowTopRight" iconPosition="right" hierarchy="primary" disabled={busy || !page} onPress={openPage} />
      <StepLinks left={cancel} right={page ? <StepLink label={t('copyLink')} disabled={busy} onPress={() => copy(page, t('linkCopied'))} /> : null} />
    </SignInStep> : pending ? <SignInStep title={label} line={t('rtBrowserLine')}>
      <StepButton label={t('enterCode')} hierarchy="primary" disabled={busy} onPress={enterCode} />
      <StepLinks left={cancel} right={page ? <StepLink label={t('openPage')} icon="arrowTopRight" iconPosition="right" disabled={busy} onPress={openPage} /> : null} />
    </SignInStep> : status.signingIn ? <SignInStep title={label} line={t('runtimeSigningIn')}>
      <StepLinks left={cancel} />
    </SignInStep> : <SignInStep title={label}
      line={account.openCode ? t('rtGoConnect') : subscription.phase === 'reauth_required' ? t('rtReauth') : t('rtConnect', {name})}>
      <StepButton label={t('signIn')} icon="arrowTopRight" iconPosition="right" hierarchy="primary" disabled={busy}
        onPress={() => act('runtime/account/login')} />
    </SignInStep> : null}
    {!(account.openCode && status.signingIn) ? <ListGroup title={t('apiKey')}>
      <ListRow label={t('apiKey')} value={account.keyMasked ? HIDDEN_KEY : t('apiKeyNotSet')} disabled={busy} onPress={editKey} />
      {account.openCode && account.keyMasked && account.directModel ? <ListRow label={account.directModel}
        note={account.authKind === 'api_key' ? t('runtimeApiKey') : t('rtUse', {name: account.directModel})}
        disabled={busy || account.authKind === 'api_key'} onPress={() => void run(async () => {
          onChanged(await call<RuntimeAccount>('runtime/account/save', {id: runtime.id, connectionMode: 'direct',
            authKind: 'api_key', directModel: account.directModel, baseUrl: account.baseUrl ?? ''}));
          toast(t('updated'));
        })} /> : null}
      {account.baseUrl ? <ListRow type="info" label={t('baseUrl').replace(/ \(.*\)|（.*）/, '')} value={account.baseUrl} /> : null}
    </ListGroup> : null}
    {(account.openCode && !status.signingIn) || (!status.connected && !status.signingIn && models.length) ? <ListGroup>
      <ListRow label="Magpie" note={account.openCode && account.connectionMode === 'magpie' ? (status.connected
        ? modelName(account.magpieModel ?? '', models, t) : status.label) : t('magpieModelNote')} disabled={busy} onPress={() => setChooseModel(true)} />
    </ListGroup> : null}
    <SelectSheet visible={chooseModel} title="Magpie" onClose={() => setChooseModel(false)}
      options={models.map(model => ({key: model.id, label: modelName(model.id, models, t), selected: status.connected && account.connectionMode === 'magpie' && model.id === (account.magpieModel ?? ''),
        onSelect: () => void run(async () => {
          const next = await call<RuntimeAccount>('runtime/account/save', magpieAccountParams(account, runtime.id, model.id));
          onChanged(next);
          toast(t('updated'));
        }),
      }))} />
    {!status.signingIn && (account.configured || subscription.connected || account.keyMasked) ? <ListGroup>
      <ListRow type="destructive" label={resetLabel} disabled={busy} onPress={signOut} />
    </ListGroup> : null}
    {!fromAgent ? <Note>{t('runtimeChooseInAgent')}</Note> : null}
  </>;
}

/** The API key and its optional base URL; the key goes from the native field to the gateway. */
function ApiKeyDialog({runtime, onSaved}: {runtime: AgentRuntime; onSaved: (account: RuntimeAccount) => void}) {
  const {t, toast} = useSettings();
  const account = runtime.account ?? {};
  const name = runtimeName(runtime);
  const [directModel, setDirectModel] = useState(account.directModel || 'gpt-4.1-mini');
  const [baseUrl, setBaseUrl] = useState(account.baseUrl ?? '');
  return <SecretDialog title={t('apiKeyTitle', {name})} message={account.openCode ? t('rtOcKey') : t('keySwitchesDirect', {name})}
    placeholder={t('keyFieldPlaceholder')} confirmLabel={t('save')}
    footer={<>
      {account.openCode ? <DialogField><TextField label={t('rtDirectModel')} value={directModel}
        onChangeText={setDirectModel} autoCapitalize="none" autoCorrect={false} /></DialogField> : null}
      <DialogField>
      <TextField value={baseUrl} onChangeText={setBaseUrl} label={t('baseUrl')} placeholder={t('baseUrlPlaceholder')}
        autoCapitalize="none" autoCorrect={false} keyboardType="url" />
    </DialogField></>}
    onSubmit={async field => {
      const next = await field.submit<RuntimeAccount>('runtime/account/save',
        {id: runtime.id, connectionMode: 'direct', authKind: 'api_key', magpieModel: '', baseUrl: baseUrl.trim(),
          ...(account.openCode ? {directModel: directModel.trim()} : {})});
      onSaved(next);
      toast(t('keySaved'));
    }} />;
}
