import React from 'react';
import {EmptyState, ListGroup, ListRow, Meter, SkeletonRow} from '../../design-system';
import {NotedGroup, Page, useSettings} from '../kit';
import {useGatewayRead} from '../hooks';
import {limitWindows, chatGptAccountPage, planName, tokenRows, windowLabel, type Limits} from '../model';

const accountTypes: Record<string, string> = {chatgpt: 'ChatGPT', apiKey: 'API key', apikey: 'API key'};

type Account = {connected: boolean; type: string; planType: string; requiresOpenaiAuth: boolean};

/**
 * Usage: the plan, each rate-limit window as a meter with its reset time, token figures, and the
 * Taku Credits balance. Read when the page opens and when the app returns to the front.
 */
export function UsagePage() {
  const {t, system, push} = useSettings();
  const limits = useGatewayRead<Limits>('manageSystemAi', {operation: 'readLimits'});
  const account = useGatewayRead<Account>('manageSystemAi', {operation: 'readAccount'});
  const windows = limitWindows(limits.value?.limits);
  const tokens = tokenRows(limits.value?.usage);
  const taku = system?.takuAccount;
  const credits = typeof taku?.creditsBalance === 'number' ? t('accountCredits', {balance: taku.creditsBalance.toFixed(2)}) : undefined;
  // Without a ChatGPT sign-in there is nothing to read: say where to sign in. A service failure offers Retry.
  const signedOut = account.value?.connected === false;
  const unavailable = !!limits.value?.limitsError || !!limits.value?.usageError || limits.failed;
  const retry = () => { void limits.read(); void account.read(); };

  return <Page title={t('usage')}>
    <ListGroup title={t('plan')}>
      {account.value ? <>
        <ListRow type="info" label={t('plan')} value={planName(account.value.planType) || t('notSet')} />
        {account.value.type ? <ListRow type="info" label={t('accountType')} value={accountTypes[account.value.type] ?? planName(account.value.type)} /> : null}
      </> : account.failed ? <ListRow type="info" label={t('plan')} value={t('notSet')} /> : <SkeletonRow />}
      {credits ? <ListRow type="info" label={t('takuCredits')} value={credits} /> : null}
    </ListGroup>
    <NotedGroup title={t('groupLimits')} note={t('limitsOther')}>
      {!limits.value && !limits.failed ? <><SkeletonRow note /><SkeletonRow note /></>
        : signedOut ? <ListRow label={t('limitsSignIn')} note={t('limitsSignInNote')} onPress={() => push(chatGptAccountPage)} />
          : limits.value?.limitsError || limits.failed ? <ListRow type="info" label={t('noLimits')} note={t('limitsUnavailable')} noteTone="destructive" />
          : windows.length ? windows.map(window => <Meter key={window.id} label={windowLabel(window, t)}
            value={t('usedPercent', {n: Math.round(window.usedPercent ?? 0)})} fraction={(window.usedPercent ?? 0) / 100}
            note={window.resetsAt ? t('resets', {time: new Date(window.resetsAt * 1000).toLocaleString()}) : undefined} />)
            : <EmptyState message={t('noLimits')} />}
    </NotedGroup>
    <ListGroup title={t('groupTokens')}>
      {!limits.value && !limits.failed ? <SkeletonRow />
        : tokens.length ? tokens.map((row, index) => <ListRow key={`${row.label}-${index}`} type="info" label={row.label} value={row.value} />)
          : <EmptyState message={t('noTokens')} />}
    </ListGroup>
    {unavailable && !signedOut ? <ListGroup><ListRow type="action" label={t('retry')} onPress={retry} /></ListGroup> : null}
  </Page>;
}
