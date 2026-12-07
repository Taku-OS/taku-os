/**
 * The Taku account as My projects' computer screens see it: signed in or not, who (a masked email
 * from the system account), and the Relay machines with their quota. Read when a screen opens, when
 * the app returns to the front, when native pairings change, and every 15 s while shown.
 */
import {useCallback, useEffect, useRef, useState} from 'react';
import {AppState} from 'react-native';
import {callAgent} from '../native/agent';
import {BridgeError} from './client.ts';
import {relayErrorText} from './errors.ts';
import {relayPair, watchPairings} from './native.ts';
import {accountLabel, ACCOUNT_POLL_MS, type RelayMachine, type RelayQuota} from './relayFlow.ts';

export interface RelayAccount {
  signedIn: boolean | null;
  account: {initial: string; label: string} | null;
  machines: RelayMachine[] | null;
  quota: RelayQuota | null;
  error: string;
  /** Until when a rate-limited request should not be tried again (0: no wait). */
  retryUntil: number;
  /** Reads the account again and resolves with the machines (null when signed out or failed). */
  refresh: () => Promise<RelayMachine[] | null>;
  /** Shows why a Relay request failed; a lost sign-in or a rate limit changes the account state too. */
  fail: (failure: unknown) => string;
  clearError: () => void;
}

export const describeRelayError = (failure: unknown): string => failure instanceof BridgeError
  ? relayErrorText[failure.code] ?? 'Taku Relay couldn’t complete the request. Try again.'
  : 'Taku Relay didn’t answer. Try again.';

export function useRelayAccount(active: boolean): RelayAccount {
  const [signedIn, setSignedIn] = useState<boolean | null>(null);
  const [account, setAccount] = useState<{initial: string; label: string} | null>(null);
  const [machines, setMachines] = useState<RelayMachine[] | null>(null);
  const [quota, setQuota] = useState<RelayQuota | null>(null);
  const [error, setError] = useState('');
  const [retryUntil, setRetryUntil] = useState(0);
  const epoch = useRef(0);
  const mounted = useRef(true);
  useEffect(() => { mounted.current = true; return () => { mounted.current = false; }; }, []);

  const signedOut = useCallback(() => {
    setSignedIn(false); setAccount(null); setMachines(null); setQuota(null);
  }, []);

  const fail = useCallback((failure: unknown) => {
    const text = describeRelayError(failure);
    if (!mounted.current) return text;
    setError(text);
    if (failure instanceof BridgeError) {
      if (['ERR_NOT_SIGNED_IN', 'ERR_RELAY_SIGN_IN'].includes(failure.code)) signedOut();
      if (['SLOW_DOWN', 'RATE_LIMITED'].includes(failure.code)) {
        const retry = Number(failure.details?.retryAfter);
        setRetryUntil(Date.now() + Math.min(3600, retry > 0 ? retry : 60) * 1000);
      }
    }
    return text;
  }, [signedOut]);

  const refresh = useCallback(async (): Promise<RelayMachine[] | null> => {
    const revision = ++epoch.current;
    const current = () => mounted.current && revision === epoch.current;
    try {
      const status = await relayPair.status();
      if (!current()) return null;
      if (!status.signedIn) { signedOut(); return null; }
      setSignedIn(true);
      const [result, state] = await Promise.all([
        relayPair.machines(),
        callAgent<{email?: string | null}>('takuAccountRead').catch(() => null),
      ]);
      if (!current()) return null;
      setMachines(result.machines); setQuota(result.quota); setAccount(accountLabel(state?.email));
      setError('');
      return result.machines;
    } catch (failure) {
      if (current()) fail(failure);
      return null;
    }
  }, [fail, signedOut]);

  useEffect(() => {
    if (!active) return;
    queueMicrotask(() => { void refresh(); });
    const app = AppState.addEventListener('change', state => { if (state === 'active') void refresh(); });
    // A native account change replaces the machines (and any confirmation handles) of the old one.
    const changed = watchPairings(() => { void refresh(); });
    const poll = setInterval(() => { if (AppState.currentState === 'active') void refresh(); }, ACCOUNT_POLL_MS);
    return () => { app.remove(); changed?.remove(); clearInterval(poll); };
  }, [active, refresh]);

  useEffect(() => {
    if (!retryUntil) return;
    const timer = setTimeout(() => setRetryUntil(0), Math.max(0, retryUntil - Date.now()));
    return () => clearTimeout(timer);
  }, [retryUntil]);

  return {signedIn, account, machines, quota, error, retryUntil, refresh, fail, clearError: useCallback(() => setError(''), [])};
}
