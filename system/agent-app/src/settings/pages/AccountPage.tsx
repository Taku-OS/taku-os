import React, {useState} from 'react';
import {ListGroup, ListRow, SkeletonRow} from '../../design-system';
import {agyView, type AgyStatus} from '../../model/agyGemini';
import {AudioKeys, OpenRouterKeys, ProfileName} from '../AccountSettings';
import {failureText, NotedGroup, Page, useOperation, useSettings} from '../kit';
import {useGatewayRead} from '../hooks';
import {TakuCreditsAccount, type TakuSignOutAction} from '../TakuCreditsAccount';
import {AGY, runtimeEntry, runtimeName, type RuntimeList} from '../model';

/**
 * Account: the Taku account first, then how each agent runtime and model service signs in, then
 * saved API keys. Which runtime and model the assistant uses is chosen in Agent.
 */
export function AccountPage({params}: {params: Record<string, string>}) {
  const {t, accountText, call, push, back, refreshSystem, focused} = useSettings();
  const {run} = useOperation();
  const fromConnectors = params.from === 'connectors';
  const voiceFirst = params.from === 'translation' || params.from === 'voice';
  const runtimes = useGatewayRead<RuntimeList>('runtime/list', focused ? {} : null, {intervalMs: 1500, idleIntervalMs: 3000,
    follow: list => list.runtimes.some(runtime => runtimeEntry(runtime, runtime.id === list.active, t).poll)});
  const showLegacyStatus = focused && runtimes.value && runtimes.value.active !== AGY;
  const agy = useGatewayRead<AgyStatus>('accounts/agyRead', showLegacyStatus ? {} : null);
  const agySummary = showLegacyStatus && agy.value ? agyView(agy.value) : null;
  const [signOut, setSignOut] = useState<TakuSignOutAction | null>(null);

  // Sign out sits alone at the bottom of the page, away from the account's other rows.
  const footer = signOut ? <ListGroup>
    <ListRow type="destructive" label={accountText('takuSignOut')} disabled={signOut.disabled} onPress={signOut.onPress} />
  </ListGroup> : null;
  return <Page title={t('accountName')} footer={footer}>
    {voiceFirst ? <AudioKeys preferred={params.key} /> : null}
    <TakuCreditsAccount fromConnectors={fromConnectors} onChanged={refreshSystem} onSignedIn={() => { if (fromConnectors) back(); }}
      onSignOut={setSignOut} />
    <ProfileName />
    <NotedGroup title={t('groupRuntimes')} note={t('runtimeChooseInAgent')}>
      {runtimes.value ? runtimes.value.runtimes.filter(runtime => runtime.builtIn !== false || runtime.account?.openCode || runtime.id === 'codex').map(runtime => {
        const entry = runtimeEntry(runtime, runtime.id === runtimes.value?.active, t);
        return <ListRow key={runtime.id} label={runtimeName(runtime)} note={runtime.id === AGY && runtime.installed ? runtime.version : undefined}
          status={entry.status} download={entry.download}
          onPress={() => push({name: 'runtime', params: {id: runtime.id}})} />;
      }) : runtimes.failed ? <ListRow type="action" label={t('retry')} note={t('unavailableTitle')} onPress={() => void runtimes.read()} /> : <><SkeletonRow /><SkeletonRow /></>}
    </NotedGroup>
    <ListGroup title={t('groupModelServices')}>
      <ListRow label={t('rtAgyLegacy')} status={agySummary ? {tone: agySummary.active || agySummary.canUse ? 'active' : 'idle',
        label: agySummary.summary === 'agyMissing' ? t('runtimeNotInstalled')
          : accountText(agySummary.summary, {plan: agySummary.plan}).replace(/[.。].*$/, '')} : undefined}
        onPress={() => push({name: 'gemini'})} />
      <ListRow type="external" label={t('magpieProviders')} note={t('magpieProvidersNote')}
        onPress={() => void run(async () => { await call('openMagpieManagement'); }, problem => failureText(problem, t))} />
    </ListGroup>
    <OpenRouterKeys onChanged={refreshSystem} />
    {!voiceFirst ? <AudioKeys /> : null}
  </Page>;
}
