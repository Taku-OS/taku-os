import React, {useCallback, useEffect, useRef, useState} from 'react';
import {ActivityIndicator, Alert, AppState, TextInput, View} from 'react-native';
import {callAgent} from '../native/agent';
import {SecretField, type SecretFieldHandle} from '../native/SecretField';
import type {AccountText} from '../i18n/accounts';
import {colors} from '../theme';
import {Action, Copy, danger, Status, styles, useSecureScreen, useWork, type AccountPalette} from './AccountSettings';
import {codeStillFresh, emailCodeWorking, resendSeconds as secondsUntil, type TakuEmailCode} from './takuEmailCode';

/** `takuAccountRead`: the sanitized `taku_account_state` from TakuAuthManager. */
export type TakuAccountState = {
  authState: 'locked_boot' | 'signed_out' | 'oauth_pending' | 'signed_in' | 'refreshing' | 'expired' | string;
  email?: string | null;
  providerRegistered?: boolean;
  transientOffline?: boolean;
  creditsBalance?: number | null;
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
export function TakuCreditsAccount({palette, t, onChanged, onSignedIn, fromConnectors = false, heading = 'credits'}: {
  palette: AccountPalette; t: AccountText; onChanged?: () => void; onSignedIn?: () => void; fromConnectors?: boolean; heading?: 'account' | 'credits';
}) {
  const [account, setAccount] = useState<TakuAccountState | null>(null);
  const [unavailable, setUnavailable] = useState(false);
  const [notice, setNotice] = useState('');
  const [email, setEmail] = useState('');
  // Signed out: an emailed code by default (few remember the password they gave Taku), or a password.
  const [passwordForm, setPasswordForm] = useState(false);
  const [codeSentTo, setCodeSentTo] = useState('');
  const [code, setCode] = useState('');
  const [resendAt, setResendAt] = useState(0);
  const [now, setNow] = useState(Date.now);
  const password = useRef<SecretFieldHandle>(null);
  const codeField = useRef<React.ComponentRef<typeof TextInput>>(null);
  const {busy, error, setError, work, running, mounted, isMounted} = useWork(t);
  const reading = useRef(false);
  const state = useRef('');
  const lastRead = useRef(0);
  const changed = useRef(onChanged);
  useEffect(() => { changed.current = onChanged; }, [onChanged]);
  const signedInCallback = useRef(onSignedIn);
  useEffect(() => { signedInCallback.current = onSignedIn; }, [onSignedIn]);

  const codeWorking = useRef(false);
  const show = useCallback((next: TakuAccountState) => {
    if (!isMounted()) return;
    codeWorking.current = emailCodeWorking(next.emailCode);
    setAccount(next);
    setUnavailable(false);
    if (state.current && state.current !== next.authState) {
      changed.current?.();
    }
    // A cold return may see the completed exchange on its very first read.
    if (next.authState === 'signed_in' && state.current !== 'signed_in' && state.current !== 'refreshing') {
      signedInCallback.current?.();
    }
    state.current = next.authState;
  }, [isMounted]);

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
      void callAgent<TakuAccountState>('takuAccountRead')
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
  }, [mounted, running, show]);

  const signedOut = account?.authState === 'signed_out';
  // The password and the one-time code must not reach screenshots or the recents preview.
  useSecureScreen(signedOut && (passwordForm || !!codeSentTo));

  const command = (action: 'takuAccountGoogle' | 'takuAccountCancel' | 'takuAccountRefresh' | 'takuAccountClearExpired', done?: Parameters<AccountText>[0]) =>
    void work(async () => {
      setNotice('');
      show(await callAgent<TakuAccountState>(action, action === 'takuAccountGoogle' && fromConnectors ? {fromConnectors} : {}));
      if (done && mounted.current) setNotice(t(done));
    });
  const signIn = () => {
    const field = password.current;
    if (!field) return;
    void work(async () => {
      setNotice('');
      if (!email.trim()) throw new Error('TAKU_EMAIL_EMPTY');
      try {
        show(await field.submit<TakuAccountState>('takuAccountLogin', {email: email.trim()}));
      } catch (problem) {
        if (problem instanceof Error && problem.message === 'SECRET_EMPTY') throw new Error('TAKU_PASSWORD_EMPTY');
        throw problem;
      }
      if (mounted.current) setPasswordForm(false);
    });
  };
  // Sends and checks return at once; wait here for the account worker to finish one.
  const settle = async (first: TakuAccountState) => {
    let next = first;
    for (let i = 0; emailCodeWorking(next.emailCode) && i < codeWaitLimit && mounted.current; i++) {
      await new Promise(resolve => setTimeout(resolve, codeWaitMs));
      next = await callAgent<TakuAccountState>('takuAccountRead');
    }
    show(next);
    return next.emailCode ?? null;
  };
  // The Resend button and the email field's keyboard Send both come here.
  const sendCode = () => void work(async () => {
    setNotice('');
    const address = email.trim();
    if (!address) throw new Error('TAKU_EMAIL_EMPTY');
    if (!emailPattern.test(address)) throw new Error('TAKU_EMAIL_INVALID');
    if (codeStillFresh(address, codeSentTo, resendAt, Date.now())) {
      // The code just sent is still the one to type; sending again would only replace it.
      codeField.current?.focus();
      return;
    }
    const attempt = await settle(await callAgent<TakuAccountState>('takuAccountSendCode', {email: address}));
    if (!mounted.current || !attempt) return;
    if (attempt.error) throw new Error(attempt.error);
    if (attempt.email !== codeSentTo) setCode('');
    setCodeSentTo(attempt.email);
    setResendAt(attempt.resendAt);
    setNow(Date.now());
  });
  const codeSignIn = () => void work(async () => {
    setNotice('');
    const digits = code.replace(/\s+/g, '');
    if (!digits) throw new Error('TAKU_CODE_EMPTY');
    const attempt = await settle(await callAgent<TakuAccountState>('takuAccountCodeLogin', {email: codeSentTo, code: digits}));
    if (attempt?.error) throw new Error(attempt.error);
    if (mounted.current && !attempt) { setCodeSentTo(''); setCode(''); }
  });
  const otherEmail = () => { setCodeSentTo(''); setCode(''); setError(''); setNotice(''); };
  const resendSeconds = secondsUntil(resendAt, now);
  const signOut = () => Alert.alert(t('takuSignOutTitle'), t('takuSignOutBody'), [
    {text: t('cancel'), style: 'cancel'},
    {text: t('takuSignOut'), style: 'destructive', onPress: () => void work(async () => {
      setNotice('');
      show(await callAgent<TakuAccountState>('takuAccountLogout'));
      if (mounted.current) setNotice(t('takuSignedOutNotice'));
    })},
  ]);

  const signedIn = account?.authState === 'signed_in' || account?.authState === 'refreshing';
  const balance = typeof account?.creditsBalance === 'number'
    ? t('takuBalance', {balance: account.creditsBalance.toFixed(2)}) : t('takuBalanceUnknown');
  const availability = !account ? '' : account.transientOffline ? t('takuOffline')
    : account.providerRegistered ? t('takuAvailable') : t('takuConnecting');

  return <View style={styles.block}>
    <Copy color={palette.ink} size={16} medium>{t(heading === 'account' ? 'takuAccountTitle' : 'takuTitle')}</Copy>
    <Copy color={palette.sub} size={13}>{t(heading === 'account' ? 'takuAccountIntro' : 'takuIntro')}</Copy>
    {!account && !unavailable ? <ActivityIndicator color={colors.brand}/> : null}
    {unavailable ? <Copy color={danger}>{t('statusUnavailable')}</Copy> : null}
    {account?.authState === 'locked_boot' ? <Copy color={palette.sub}>{t('takuLocked')}</Copy> : null}
    {signedIn ? <>
      <Copy color={palette.ink} size={15} medium>{t('takuSignedInAs', {email: account?.email || ''})}</Copy>
      <Copy color={palette.ink} size={20} medium>{balance}</Copy>
      <Copy color={account?.transientOffline ? danger : palette.sub} size={13}>{availability}</Copy>
      <Action palette={palette} label={t('takuRefresh')} disabled={busy} onPress={() => command('takuAccountRefresh', 'takuRefreshed')}/>
      <Action palette={palette} destructive label={t('takuSignOut')} disabled={busy} onPress={signOut}/>
    </> : null}
    {account?.authState === 'oauth_pending' ? <>
      <Copy color={palette.sub}>{t('takuPending')}</Copy>
      <Action palette={palette} destructive label={t('cancelSignIn')} disabled={busy} onPress={() => command('takuAccountCancel')}/>
    </> : null}
    {account?.authState === 'expired' ? <>
      <Copy color={danger}>{t('takuExpired')}</Copy>
      <Action palette={palette} primary label={t('takuSignInAgain')} disabled={busy} onPress={() => command('takuAccountClearExpired')}/>
    </> : null}
    {signedOut ? <>
      <Action palette={palette} primary label={t('takuGoogle')} disabled={busy} onPress={() => command('takuAccountGoogle')}/>
      <Copy color={palette.sub} size={13}>{t('takuOr')}</Copy>
      <View style={[styles.field, {borderColor: palette.line}]}>
        <TextInput value={email} onChangeText={next => { setEmail(next); if (codeSentTo) otherEmail(); }}
          placeholder={t('takuEmailField')} placeholderTextColor={palette.sub} editable={!busy}
          autoCapitalize="none" autoComplete="email" autoCorrect={false} keyboardType="email-address" inputMode="email"
          textContentType="username" returnKeyType={passwordForm ? 'next' : 'send'}
          onSubmitEditing={passwordForm ? undefined : sendCode}
          style={[styles.input, {color: palette.ink, fontFamily: 'TakuChinese'}]}/>
      </View>
      {passwordForm ? <>
        <View style={[styles.field, {borderColor: palette.line}]}>
          <SecretField ref={password} placeholder={t('takuPasswordField')} textColor={palette.ink} placeholderColor={palette.sub}
            onSubmitEditing={signIn} style={styles.input}/>
        </View>
        <Action palette={palette} primary label={t('takuEmailCodeSignIn')} disabled={busy} onPress={signIn}/>
        <Action palette={palette} label={t('takuUseCode')} disabled={busy} onPress={() => { setPasswordForm(false); setError(''); }}/>
      </> : codeSentTo ? <>
        <Copy color={palette.sub} size={13}>{t('takuEmailCodeSent', {email: codeSentTo})}</Copy>
        <View style={[styles.field, {borderColor: palette.line}]}>
          <TextInput ref={codeField} value={code} onChangeText={setCode} placeholder={t('takuEmailCodeField')} placeholderTextColor={palette.sub}
            autoFocus editable={!busy} keyboardType="number-pad" inputMode="numeric" autoComplete="one-time-code"
            textContentType="oneTimeCode" maxLength={12} returnKeyType="done" onSubmitEditing={codeSignIn}
            style={[styles.input, {color: palette.ink, fontFamily: 'TakuChinese', letterSpacing: 2}]}/>
        </View>
        <Action palette={palette} primary label={t('takuEmailCodeSignIn')} disabled={busy} onPress={codeSignIn}/>
        <View style={styles.pair}>
          <View style={styles.half}><Action palette={palette} label={resendSeconds ? t('takuEmailCodeResendIn', {seconds: String(resendSeconds)}) : t('takuEmailCodeResend')}
            disabled={busy || resendSeconds > 0} onPress={sendCode}/></View>
          <View style={styles.half}><Action palette={palette} label={t('takuOtherEmail')} disabled={busy} onPress={otherEmail}/></View>
        </View>
      </> : <>
        <Action palette={palette} label={t('takuEmailCodeSend')} disabled={busy} onPress={sendCode}/>
        <Action palette={palette} label={t('takuUsePassword')} disabled={busy} onPress={() => { setNotice(''); setError(''); setPasswordForm(true); }}/>
      </>}
    </> : null}
    <Status busy={busy} error={error} notice={notice} palette={palette} t={t}/>
  </View>;
}
