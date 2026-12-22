import React, {useCallback, useEffect, useRef, useState} from 'react';
import {AppState, View, type TextInput} from 'react-native';
import {Button, ListGroup, ListRow, SkeletonRow, TakuText, TextField, buttonPaint, space, useTakuTheme} from '../design-system';
import {holdSecureScreen} from '../native/agent';
import type {SecretFieldHandle} from '../native/SecretField';
import {accountFailure} from './accountErrors';
import {latestCredits, type TakuAccountSummary} from './model';
import {confirm, FormCard, Note, SecretInput, useOverlay, useSettings} from './kit';
import {GoogleMark, MailMark} from './SignInMarks';
import {codeStillFresh, emailCodeWorking, resendSeconds as secondsUntil, type TakuEmailCode} from './takuEmailCode';

/** `takuAccountRead`: the sanitized `taku_account_state` from TakuAuthManager. */
export type TakuAccountState = TakuAccountSummary & {
  /** The emailed-code sign-in in progress, if any (not in the Settings projection). */
  emailCode?: TakuEmailCode | null;
};

const idlePollMs = 15_000;
/** States in which the account changes by the second: a browser sign-in or a token refresh. */
const busyStates = ['oauth_pending', 'refreshing'];

const emailPattern = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;
/** How often, and how long, an action waits for the account worker to send or check a code. */
const codeWaitMs = 500;
const codeWaitLimit = 120;

/**
 * The Taku account: Google, emailed-code or password sign-in to an existing taku.ai account, then
 * its Taku Credits balance, refresh and sign-out. TakuAuthManager owns the session; this view only
 * asks it to act and shows the state it reports. The password is typed into a native field and
 * goes straight to the system gateway. [onSignedIn] runs when this view sees a sign-in complete.
 */
/** Sign out of the Taku account, which the Account page shows in its own group at the bottom. */
export type TakuSignOutAction = {disabled: boolean; onPress: () => void};

export function TakuCreditsAccount({onChanged, onSignedIn, onSignOut, fromConnectors = false}: {
  onChanged?: () => void; onSignedIn?: () => void; fromConnectors?: boolean;
  /** Receives Sign out while signed in (null otherwise); the card then leaves the row to the page. */
  onSignOut?: (action: TakuSignOutAction | null) => void;
}) {
  const {accountText: t, t: settingsText, call, toast, system, loadingCredits} = useSettings();
  const overlay = useOverlay();
  const [account, setAccount] = useState<TakuAccountState | null>(null);
  const [unavailable, setUnavailable] = useState(false);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [email, setEmail] = useState('');
  // Signed out, one step at a time: Google or email first; email sends a code by default (few
  // remember the password they gave Taku), with a password as the alternative.
  const [method, setMethod] = useState<'choose' | 'email' | 'password'>('choose');
  const passwordForm = method === 'password';
  const {colors} = useTakuTheme();
  const [codeSentTo, setCodeSentTo] = useState('');
  const [code, setCode] = useState('');
  const [resendAt, setResendAt] = useState(0);
  const [now, setNow] = useState(Date.now);
  const password = useRef<SecretFieldHandle>(null);
  const codeField = useRef<React.ComponentRef<typeof TextInput>>(null);
  const running = useRef(false);
  const mounted = useRef(true);
  const reading = useRef(false);
  const state = useRef('');
  const lastRead = useRef(0);
  const changed = useRef(onChanged);
  useEffect(() => { changed.current = onChanged; }, [onChanged]);
  const signedInCallback = useRef(onSignedIn);
  useEffect(() => { signedInCallback.current = onSignedIn; }, [onSignedIn]);
  useEffect(() => {
    mounted.current = true;
    return () => { mounted.current = false; };
  }, []);

  const codeWorking = useRef(false);
  const show = useCallback((next: TakuAccountState) => {
    if (!mounted.current) return;
    codeWorking.current = emailCodeWorking(next.emailCode);
    setAccount(next);
    setUnavailable(false);
    if (state.current && state.current !== next.authState) changed.current?.();
    // A cold return may see the completed exchange on its very first read.
    if (next.authState === 'signed_in' && state.current !== 'signed_in' && state.current !== 'refreshing') signedInCallback.current?.();
    state.current = next.authState;
  }, []);

  /** One operation at a time; a failure is shown with the form or under the group. */
  const work = useCallback(async (operation: () => Promise<void>) => {
    if (running.current) return;
    running.current = true;
    setBusy(true);
    setError('');
    try {
      await operation();
    } catch (problem) {
      if (mounted.current) setError(accountFailure(problem, t));
    } finally {
      running.current = false;
      if (mounted.current) setBusy(false);
    }
  }, [t]);

  useEffect(() => {
    if (!codeSentTo || now >= resendAt) return;
    const timer = setTimeout(() => setNow(Date.now()), 1000);
    return () => clearTimeout(timer);
  }, [codeSentTo, now, resendAt]);

  useEffect(() => {
    let foreground = AppState.currentState === 'active';
    const read = (now = false) => {
      if (!foreground || reading.current || running.current) return;
      if (!now && !busyStates.includes(state.current) && !codeWorking.current && Date.now() - lastRead.current < idlePollMs) return;
      lastRead.current = Date.now();
      reading.current = true;
      void call<TakuAccountState>('takuAccountRead')
        .then(show, () => { if (mounted.current) setUnavailable(true); })
        .finally(() => { reading.current = false; });
    };
    read(true);
    // A Google sign-in finishes in the browser and comes back through the callback activity.
    const timer = setInterval(() => read(), 1000);
    const subscription = AppState.addEventListener('change', next => {
      foreground = next === 'active';
      if (foreground) read(true);
    });
    return () => { clearInterval(timer); subscription.remove(); };
  }, [call, show]);

  const signedOut = account?.authState === 'signed_out';
  // The password and the one-time code must not reach screenshots or the recents preview.
  const secure = signedOut && (passwordForm || !!codeSentTo);
  useEffect(() => (secure ? holdSecureScreen() : undefined), [secure]);

  const command = (action: 'takuAccountGoogle' | 'takuAccountCancel' | 'takuAccountClearExpired') =>
    void work(async () => {
      show(await call<TakuAccountState>(action, action === 'takuAccountGoogle' && fromConnectors ? {fromConnectors} : {}));
    });
  const signIn = () => {
    const field = password.current;
    if (!field) return;
    void work(async () => {
      if (!email.trim()) throw new Error('TAKU_EMAIL_EMPTY');
      try {
        show(await field.submit<TakuAccountState>('takuAccountLogin', {email: email.trim()}));
      } catch (problem) {
        if (problem instanceof Error && problem.message === 'SECRET_EMPTY') throw new Error('TAKU_PASSWORD_EMPTY');
        throw problem;
      }
      if (mounted.current) setMethod('choose');
    });
  };
  // Sends and checks return at once; wait here for the account worker to finish one.
  const settle = async (first: TakuAccountState) => {
    let next = first;
    for (let i = 0; emailCodeWorking(next.emailCode) && i < codeWaitLimit && mounted.current; i++) {
      await new Promise(resolve => setTimeout(resolve, codeWaitMs));
      next = await call<TakuAccountState>('takuAccountRead');
    }
    show(next);
    return next.emailCode ?? null;
  };
  // The Resend button and the email field's keyboard Send both come here.
  const sendCode = () => void work(async () => {
    const address = email.trim();
    if (!address) throw new Error('TAKU_EMAIL_EMPTY');
    if (!emailPattern.test(address)) throw new Error('TAKU_EMAIL_INVALID');
    if (codeStillFresh(address, codeSentTo, resendAt, Date.now())) {
      // The code just sent is still the one to type; sending again would only replace it.
      codeField.current?.focus();
      return;
    }
    const attempt = await settle(await call<TakuAccountState>('takuAccountSendCode', {email: address}));
    if (!mounted.current || !attempt) return;
    if (attempt.error) throw new Error(attempt.error);
    if (attempt.email !== codeSentTo) setCode('');
    setCodeSentTo(attempt.email);
    setResendAt(attempt.resendAt);
    setNow(Date.now());
  });
  const codeSignIn = () => void work(async () => {
    const digits = code.replace(/\s+/g, '');
    if (!digits) throw new Error('TAKU_CODE_EMPTY');
    const attempt = await settle(await call<TakuAccountState>('takuAccountCodeLogin', {email: codeSentTo, code: digits}));
    if (attempt?.error) throw new Error(attempt.error);
    if (mounted.current && !attempt) { setCodeSentTo(''); setCode(''); }
  });
  const otherEmail = () => { setCodeSentTo(''); setCode(''); setError(''); };
  const choose = (next: typeof method) => { otherEmail(); setMethod(next); };
  const resendSeconds = secondsUntil(resendAt, now);
  const signOut = () => confirm(overlay, settingsText, {
    title: t('takuSignOutTitle'), message: t('takuSignOutBody'), confirmLabel: t('takuSignOut'), destructive: true,
    onConfirm: () => void work(async () => {
      show(await call<TakuAccountState>('takuAccountLogout'));
      if (mounted.current) toast(t('takuSignedOutNotice'));
    }),
  });

  const signedIn = account?.authState === 'signed_in' || account?.authState === 'refreshing';
  const signOutNow = useRef(signOut);
  useEffect(() => { signOutNow.current = signOut; });
  const reportSignOut = useRef(onSignOut);
  useEffect(() => { reportSignOut.current = onSignOut; }, [onSignOut]);
  const signOutDisabled = busy || loadingCredits;
  useEffect(() => {
    reportSignOut.current?.(signedIn ? {disabled: signOutDisabled, onPress: () => signOutNow.current()} : null);
  }, [signedIn, signOutDisabled]);
  useEffect(() => () => reportSignOut.current?.(null), []);
  const credits = account && latestCredits(account, system?.takuAccount);
  const balance = typeof credits?.creditsBalance === 'number'
    ? t('takuBalance', {balance: credits.creditsBalance.toFixed(2)}) : t(loadingCredits ? 'takuBalanceLoading' : 'takuBalanceUnknown');
  const availability = !credits ? undefined : credits.transientOffline ? t('takuOffline')
    : credits.providerRegistered ? undefined : t('takuConnecting');
  const errorLine = error ? <TakuText variant="caption/12-compact" color="destructive" accessibilityLiveRegion="polite">{error}</TakuText> : null;
  const groupNote = error ? <Note tone="destructive">{error}</Note> : null;

  if (!account) {
    return <ListGroup title={t('takuAccountTitle')}>
      {unavailable ? <ListRow type="info" label={t('statusUnavailable')} /> : <SkeletonRow note />}
    </ListGroup>;
  }
  if (signedIn) {
    return <View style={{gap: space.small}}>
      <ListGroup title={t('takuAccountTitle')}>
        <ListRow type="info" label={account.email || t('takuAccountTitle')} />
        <ListRow type="info" label={t('takuTitle')} value={balance} note={availability}
          noteTone={credits?.transientOffline ? 'destructive' : 'secondary'} />
        {onSignOut ? null : <ListRow type="destructive" label={t('takuSignOut')} disabled={signOutDisabled} onPress={signOut} />}
      </ListGroup>
      {groupNote}
    </View>;
  }
  if (account.authState === 'oauth_pending') {
    return <View style={{gap: space.small}}>
      <ListGroup title={t('takuAccountTitle')}>
        <ListRow type="info" label={t('takuGoogle')} note={t('takuPending')} />
        <ListRow type="destructive" label={t('cancelSignIn')} disabled={busy} onPress={() => command('takuAccountCancel')} />
      </ListGroup>
      {groupNote}
    </View>;
  }
  if (account.authState === 'expired') {
    return <View style={{gap: space.small}}>
      <ListGroup title={t('takuAccountTitle')}>
        <ListRow type="info" label={account.email || t('takuAccountTitle')} note={t('takuExpired')} noteTone="destructive" />
        <ListRow type="action" label={t('takuSignInAgain')} disabled={busy} onPress={() => command('takuAccountClearExpired')} />
      </ListGroup>
      {groupNote}
    </View>;
  }
  if (account.authState === 'locked_boot') {
    return <ListGroup title={t('takuAccountTitle')}><ListRow type="info" label={t('takuLocked')} /></ListGroup>;
  }
  const wide = {flexBasis: 'auto'} as const;
  // Small text actions under a step's main button: going back on the left, the alternative on the right.
  const links = (left: React.ReactNode, right: React.ReactNode) =>
    <View style={{flexDirection: 'row', justifyContent: 'space-between'}}>{left}{right}</View>;
  const back = <Button label={settingsText('back')} icon="chevronLeft" hierarchy="tertiary" size="compact" disabled={busy}
    onPress={() => choose('choose')} />;
  const emailField = <TextField value={email} onChangeText={next => { setEmail(next); if (codeSentTo) otherEmail(); }}
    placeholder={t('takuEmailField')} disabled={busy} autoFocus={method === 'email'} autoCapitalize="none" autoComplete="email" autoCorrect={false}
    keyboardType="email-address" inputMode="email" textContentType="username" returnKeyType={passwordForm ? 'next' : 'send'}
    onSubmitEditing={passwordForm ? undefined : sendCode} />;

  if (method === 'choose') {
    return <FormCard title={t('takuAccountTitle')}>
      <TakuText variant="body/16-24" color="secondary">{t('takuAccountIntro')}</TakuText>
      <Button label={t('takuGoogleContinue')} leading={<GoogleMark />} hierarchy="primary" fill disabled={busy}
        onPress={() => command('takuAccountGoogle')} style={wide} />
      <Button label={t('takuEmailContinue')} leading={<MailMark color={buttonPaint(colors, 'secondary', busy).icon} />}
        hierarchy="secondary" fill disabled={busy} onPress={() => choose('email')} style={wide} />
      {errorLine}
    </FormCard>;
  }
  if (passwordForm) {
    return <FormCard title={t('takuAccountTitle')}>
      {emailField}
      <SecretInput fieldRef={password} placeholder={t('takuPasswordField')} onSubmitEditing={signIn} />
      {errorLine}
      <Button label={t('takuEmailCodeSignIn')} hierarchy="primary" fill disabled={busy} onPress={signIn} style={wide} />
      {links(back, <Button label={t('takuUseCode')} hierarchy="tertiary" size="compact" disabled={busy} onPress={() => choose('email')} />)}
    </FormCard>;
  }
  if (codeSentTo) {
    return <FormCard title={t('takuAccountTitle')}>
      <TakuText variant="body/16-24" color="secondary">{t('takuEmailCodeSent', {email: codeSentTo})}</TakuText>
      <TextField ref={codeField} value={code} onChangeText={setCode} placeholder={t('takuEmailCodeField')} autoFocus disabled={busy}
        keyboardType="number-pad" inputMode="numeric" autoComplete="one-time-code" textContentType="oneTimeCode" maxLength={12}
        returnKeyType="done" onSubmitEditing={codeSignIn} />
      {errorLine}
      <Button label={t('takuEmailCodeSignIn')} hierarchy="primary" fill disabled={busy} onPress={codeSignIn} style={wide} />
      {links(<Button label={t('takuOtherEmail')} icon="chevronLeft" hierarchy="tertiary" size="compact" disabled={busy} onPress={otherEmail} />,
        <Button label={resendSeconds ? t('takuEmailCodeResendIn', {seconds: String(resendSeconds)}) : t('takuEmailCodeResend')}
          hierarchy="tertiary" size="compact" disabled={busy || resendSeconds > 0} onPress={sendCode} />)}
    </FormCard>;
  }
  return <FormCard title={t('takuAccountTitle')}>
    {emailField}
    {errorLine}
    <Button label={t('takuEmailCodeSend')} hierarchy="primary" fill disabled={busy} onPress={sendCode} style={wide} />
    {links(back, <Button label={t('takuUsePassword')} hierarchy="tertiary" size="compact" disabled={busy} onPress={() => choose('password')} />)}
  </FormCard>;
}
