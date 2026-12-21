import {useCallback, useEffect, useRef, useState} from 'react';
import {AppState} from 'react-native';
import type {AgentAction} from '../native/agent';
import {useSettings} from './kit';

/**
 * A gateway read for one page: read on open, again when the app returns to the front and every
 * [intervalMs] while [follow] says the value changes by the second (a sign-in, a refresh).
 */
export function useGatewayRead<T>(action: AgentAction, params: Record<string, unknown> | null = {},
  options: {intervalMs?: number; follow?: (value: T) => boolean} = {}) {
  const {call} = useSettings();
  const [value, setValue] = useState<T | null>(null);
  const [failed, setFailed] = useState(false);
  const reading = useRef(false);
  const mounted = useRef(true);
  const key = JSON.stringify(params);
  const follow = useRef(options.follow);
  useEffect(() => { follow.current = options.follow; }, [options.follow]);
  const latest = useRef<T | null>(null);

  const read = useCallback(async () => {
    if (reading.current || key === 'null') return;
    reading.current = true;
    try {
      const next = await call<T>(action, JSON.parse(key) as Record<string, unknown>);
      if (!mounted.current) return;
      latest.current = next;
      setValue(next);
      setFailed(false);
    } catch {
      if (mounted.current) setFailed(true);
    } finally {
      reading.current = false;
    }
  }, [action, call, key]);

  useEffect(() => {
    mounted.current = true;
    // Reads the gateway (an external system) once the page opens; state is set when it answers.
    // eslint-disable-next-line react-hooks/set-state-in-effect
    void read();
    let foreground = AppState.currentState === 'active';
    const interval = options.intervalMs ?? 0;
    const timer = setInterval(() => {
      if (!foreground) return;
      const value = latest.current;
      if (interval && (!follow.current || (value !== null && follow.current(value)))) void read();
    }, interval || 1000);
    const subscription = AppState.addEventListener('change', state => {
      foreground = state === 'active';
      if (foreground) void read();
    });
    return () => { mounted.current = false; clearInterval(timer); subscription.remove(); };
  }, [options.intervalMs, read]);

  /** A value the caller already has (a write's reply), shown without another read. */
  const show = useCallback((next: T) => { latest.current = next; setValue(next); setFailed(false); }, []);
  return {value, failed, read, show};
}
