/**
 * The Taku account as My projects' computer screens see it: signed in or not, who (a masked email
 * from the system account), and the Relay machines with their quota. Read when a screen opens, when
 * the app returns to the front, when native pairings change, and every 15 s while shown.
 */
import {useEffect, useLayoutEffect, useState, useSyncExternalStore} from 'react';
import {AppState} from 'react-native';
import {callAgent} from '../native/agent';
import {relayPair, watchPairings} from './native.ts';
import {RelayAccountState} from './relayAccountState.ts';
import {ACCOUNT_POLL_MS, pollSerially} from './relayFlow.ts';

/** Retire even a slow request when the page closes or the app briefly leaves the foreground. */
export function useForegroundSignal(visit?: string): AbortSignal | null {
  const [signal, setSignal] = useState<AbortSignal | null>(null);
  useLayoutEffect(() => {
    let run: AbortController | null = null;
    const change = (state: typeof AppState.currentState) => {
      if (state === 'active') {
        if (!run) { run = new AbortController(); setSignal(run.signal); }
      } else {
        run?.abort(); run = null; setSignal(null);
      }
    };
    const sub = AppState.addEventListener('change', change);
    change(AppState.currentState);
    return () => { sub.remove(); run?.abort(); };
  }, [visit]);
  return signal;
}

export type RelayAccount = ReturnType<typeof useRelayAccount>;

export function useRelayAccount(active: boolean) {
  const [state] = useState(() => new RelayAccountState({
    status: relayPair.status, machines: relayPair.machines,
    email: async () => (await callAgent<{email?: string | null}>('takuAccountRead'))?.email,
  }));
  const snapshot = useSyncExternalStore(state.subscribe, state.get);
  const foreground = useForegroundSignal();
  useLayoutEffect(() => {
    const sub = watchPairings(({accountChanged}) => {
      if (accountChanged) state.reset();
      if (active && AppState.currentState === 'active') void state.refresh();
    });
    return () => sub?.remove();
  }, [active, state]);
  useEffect(() => {
    if (!active || !foreground) return;
    return pollSerially(foreground, ACCOUNT_POLL_MS, async () => { await state.refresh(); });
  }, [active, foreground, state]);
  useEffect(() => {
    if (!snapshot.retryUntil) return;
    const timer = setTimeout(state.clearRetry, Math.max(0, snapshot.retryUntil - Date.now()));
    return () => clearTimeout(timer);
  }, [snapshot.retryUntil, state]);
  return {...snapshot, refresh: state.refresh, fail: state.fail};
}
