import React, {useCallback, useEffect, useRef, useState} from 'react';
import {Linking} from 'react-native';
import {ListGroup, ListRow} from '../design-system';
import {googleSignInPage} from '../model/agyGemini';
import {holdSecureScreen} from '../native/agent';
import {confirm, failureText, Note, SecretDialog, SelectSheet, useOperation, useOverlay, useSettings} from './kit';
import {AGY, agyModelParams, agyRuntimeView, runtimeStatus, type AgentRuntime, type RuntimeAccount} from './model';
import {SignInStep, StepButton, StepLink, StepLinks} from './signIn';
import {GoogleMark} from './SignInMarks';
import {useAgySwitch} from './useAgySwitch';

/** The standalone Google login belongs to this host only. It never configures Magpie. */
export function AgyRuntimeAccount({runtime, active, onChanged}: {
  runtime: AgentRuntime; active: boolean; onChanged: (account: RuntimeAccount) => void;
}) {
  const {call, t, accountText, back, toast, focused} = useSettings();
  const {busy, run, mounted} = useOperation();
  const overlay = useOverlay();
  const selectAgy = useAgySwitch(run, back);
  const [choose, setChoose] = useState(false);
  const awaitingPage = useRef(false);
  const sub = runtime.account?.subscription;
  const phase = sub?.phase;
  const {connected, models, selected} = agyRuntimeView(runtime);
  const status = runtimeStatus(runtime, t);
  const error = sub?.error || (phase === 'failed' ? 'AGY_LOGIN_FAILED' : phase === 'reauth_required' ? 'AGY_SIGN_IN_REQUIRED' : '');
  useEffect(() => status.signingIn ? holdSecureScreen() : undefined, [status.signingIn]);

  // The host may still be starting when the user taps Sign in. When a subsequent
  // status poll reports pending, ask for the URL once, only for that explicit tap.
  const login = useCallback((mode: 'start' | 'open' | 'refresh') => void run(async () => {
    const account = await call<RuntimeAccount>('runtime/account/login', mode === 'refresh' ? {id: AGY, methodId: 'refresh'} : {id: AGY});
    if (!mounted.current) return;
    const subscription = account.subscription;
    awaitingPage.current = mode === 'start' && subscription?.phase === 'starting';
    onChanged({...account, subscription: {...subscription, url: undefined, code: undefined}});
    if (mode === 'refresh' || subscription?.phase !== 'pending') return;
    const page = googleSignInPage(subscription.url ?? '');
    if (!page) { toast(accountText('pageUnavailable'), 'error'); return; }
    await Linking.openURL(page).catch(() => toast(accountText('browserRequired'), 'error'));
  }), [accountText, call, mounted, onChanged, run, toast]);
  useEffect(() => {
    if (!focused) awaitingPage.current = false;
    if (!awaitingPage.current || busy || phase === 'starting') return;
    awaitingPage.current = false;
    if (phase === 'pending') login('open');
  }, [busy, focused, login, phase]);
  const refresh = {label: t('refreshStatus'), disabled: busy, onPress: () => login('refresh')};
  const cancel = <StepLink label={t('cancel')} icon="chevronLeft" disabled={busy} onPress={() => void run(async () => {
    awaitingPage.current = false;
    onChanged(await call<RuntimeAccount>('runtime/account/cancel', {id: AGY}));
  })} />;
  const enterCode = () => overlay.present(<SecretDialog title={accountText('agyCodeField')} placeholder={accountText('agyCodeField')}
    confirmLabel={accountText('agySubmitCode')} onSubmit={async field => {
      // The code is submitted directly by the native secret field and never copied into JS.
      onChanged(await field.submit<RuntimeAccount>('runtime/account/auth', {id: AGY}));
    }} />);
  const signOut = () => confirm(overlay, t, {
    title: t('signOutRuntimeTitle', {name: AGY}), message: t('rtAgySignOutBody'),
    confirmLabel: t('signOut'), destructive: true, onConfirm: () => void run(async () => {
      onChanged(await call<RuntimeAccount>('runtime/account/clear', {id: AGY}));
    }),
  });

  if (phase === 'plan_required') {
    // Only the host knows which CLI options represent existing quota. Never
    // infer a default, echo CLI labels or select even a single option silently.
    const plans = sub?.operation === 'login' && !sub.error && Array.isArray(sub.plans)
      ? [...new Set(sub.plans.filter(n => Number.isInteger(n) && n >= 1 && n <= 99))] : [];
    return <SignInStep line={t(plans.length ? 'rtAgyPlanPrompt' : 'rtAgyPlanUnsupported')}
      tone={plans.length ? 'secondary' : 'destructive'}>
      {plans.map(n => <ListRow key={n} type="action" label={t('rtAgyPlanOption', {n})} disabled={busy}
        onPress={() => void run(async () => {
          onChanged(await call<RuntimeAccount>('runtime/account/login', {id: AGY, methodId: `plan:${n}`}));
        })} />)}
      <StepLinks left={cancel} />
    </SignInStep>;
  }
  if (status.signingIn && sub?.operation === 'logout') return <SignInStep line={status.label} />;
  if (status.signingIn && sub?.operation === 'status') return <SignInStep line={status.label}><StepLinks left={cancel} /></SignInStep>;
  if (status.signingIn) return phase === 'pending'
    ? <SignInStep line={accountText('agyPending')}>
      <StepButton label={accountText('agyEnterCode')} hierarchy="primary" disabled={busy} onPress={enterCode} />
      <StepLinks left={cancel} right={<StepLink label={accountText('agyOpenPage')} icon="arrowTopRight"
        iconPosition="right" disabled={busy} onPress={() => login('open')} />} />
    </SignInStep>
    : <SignInStep line={accountText(phase === 'verifying' ? 'agyVerifying' : 'agyStarting')}><StepLinks left={cancel} /></SignInStep>;
  if (!connected) return <SignInStep line={error ? failureText(error, t) : t('geminiSignInFirst')}
    tone={error ? 'destructive' : 'secondary'} refresh={refresh}>
    <StepButton label={accountText('agySignIn')} leading={<GoogleMark />} hierarchy="primary" disabled={busy} onPress={() => login('start')} />
  </SignInStep>;

  return <>
    {error ? <Note tone="destructive">{failureText(error, t)}</Note>
      : !selected ? <Note tone="destructive">{t(models.length ? 'rtAgyModelUnavailable' : 'rtAgyModelsFailed')}</Note> : null}
    <ListGroup>
      <ListRow type="info" label="Google" status={{tone: 'active', label: t('runtimeSignedIn')}} />
      <ListRow label={t('agentModel')} value={selected ?? t('notSet')} disabled={busy || !models.length} onPress={() => setChoose(true)} />
      <ListRow type="action" {...refresh} />
    </ListGroup>
    <SelectSheet visible={choose} title={t('agentModel')} onClose={() => setChoose(false)}
      options={models.map(id => ({key: id, label: id, selected: id === selected, onSelect: () => void run(async () => {
        onChanged(await call<RuntimeAccount>('runtime/account/save', agyModelParams(id)));
        toast(t('updated'));
      })}))} />
    {!active && status.connected && selected ? <ListGroup>
      <ListRow type="action" label={t('rtUse', {name: AGY})} disabled={busy} onPress={() => selectAgy(selected)} />
    </ListGroup> : null}
    <ListGroup><ListRow type="destructive" label={t('signOut')} disabled={busy} onPress={signOut} /></ListGroup>
  </>;
}
