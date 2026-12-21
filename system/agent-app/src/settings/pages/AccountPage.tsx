import React from 'react';
import {ListGroup, ListRow, SkeletonRow} from '../../design-system';
import {agyView, type AgyStatus} from '../../model/agyGemini';
import {AudioKeys, OpenRouterKeys, ProfileName} from '../AccountSettings';
import {failureText, NotedGroup, Page, useOperation, useSettings} from '../kit';
import {useGatewayRead} from '../hooks';
import {TakuCreditsAccount} from '../TakuCreditsAccount';
import {runtimeStatus, type RuntimeList} from '../model';

/**
 * Account: the Taku account first, then how each agent runtime and model service signs in, then
 * saved API keys. Which runtime and model the assistant uses is chosen in Models.
 */
export function AccountPage({params}: {params: Record<string, string>}) {
  const {t, accountText, call, push, back, refreshSystem} = useSettings();
  const {run} = useOperation();
  const fromConnectors = params.from === 'connectors';
  const voiceFirst = params.from === 'translation';
  const runtimes = useGatewayRead<RuntimeList>('runtime/list', {}, {intervalMs: 2000,
    follow: list => list.runtimes.some(runtime => runtimeStatus(runtime, t).signingIn)});
  const agy = useGatewayRead<AgyStatus>('accounts/agyRead');
  const agySummary = agy.value ? agyView(agy.value) : null;

  return <Page title={t('accountName')}>
    {voiceFirst ? <AudioKeys /> : null}
    <TakuCreditsAccount fromConnectors={fromConnectors} onChanged={refreshSystem} onSignedIn={() => { if (fromConnectors) back(); }} />
    <ProfileName />
    <NotedGroup title={t('groupRuntimes')} note={t('runtimeChooseInModels')}>
      {runtimes.value ? runtimes.value.runtimes.filter(runtime => runtime.builtIn !== false || runtime.id === 'codex').map(runtime => {
        const status = runtimeStatus(runtime, t);
        return <ListRow key={runtime.id} label={runtime.name || runtime.id} status={{tone: status.tone, label: status.label}}
          onPress={() => push({name: 'runtime', params: {id: runtime.id}})} />;
      }) : runtimes.failed ? <ListRow type="info" label={t('unavailableTitle')} /> : <><SkeletonRow /><SkeletonRow /></>}
    </NotedGroup>
    <ListGroup title={t('groupModelServices')}>
      <ListRow label={t('gemini')} status={agySummary ? {tone: agySummary.active || agySummary.canUse ? 'active' : 'idle',
        label: accountText(agySummary.summary, {plan: agySummary.plan}).replace(/[.。].*$/, '')} : undefined}
        onPress={() => push({name: 'gemini'})} />
      <ListRow type="external" label={t('magpieProviders')} note={t('magpieProvidersNote')}
        onPress={() => void run(async () => { await call('openMagpieManagement'); }, problem => failureText(problem, t))} />
    </ListGroup>
    <OpenRouterKeys onChanged={refreshSystem} />
    {!voiceFirst ? <AudioKeys /> : null}
  </Page>;
}
