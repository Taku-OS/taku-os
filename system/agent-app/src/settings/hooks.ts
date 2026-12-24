import {useCallback, useEffect, useMemo, useRef, useState} from 'react';
import {AppState} from 'react-native';
import type {AgentAction} from '../native/agent';
import {useSettings, type Gateway} from './kit';
import type {SystemAiState} from './model';
import {createReadQueue, type ReadQueue} from './readQueue';

/** How often the shared system state is read while Settings is in front. */
const systemPollMs = 3000;

/**
 * A gateway read for one page: read on open, again when the app returns to the front and every
 * [intervalMs] while [follow] says the value changes by the second (a sign-in, a refresh).
 */
export function useGatewayRead<T>(action: AgentAction, params: Record<string, unknown> | null = {},
  options: {intervalMs?: number; follow?: (value: T) => boolean} = {}) {
  const {call} = useSettings();
  const [value, setValue] = useState<T | null>(null);
  const [failure, setFailure] = useState<{error: unknown} | null>(null);
  const mounted = useRef(true);
  const key = JSON.stringify(params);
  const follow = useRef(options.follow);
  useEffect(() => { follow.current = options.follow; }, [options.follow]);
  const latest = useRef<T | null>(null);

  // One queue per request (action, bridge and params), and a new request is read at once: a refresh asked for mid-read runs after it, and stale
  // answers are dropped. A new request's queue drops whatever the previous one still has in flight.
  const request = useMemo(() => ({action, call, key}), [action, call, key]);
  const queue = useRef<ReadQueue | null>(null);
  useEffect(() => {
    const reads = createReadQueue<T>(() => request.call<T>(request.action, JSON.parse(request.key) as Record<string, unknown>), outcome => {
      if (!mounted.current) return;
      if ('value' in outcome) {
        latest.current = outcome.value;
        setValue(outcome.value);
        setFailure(null);
      } else setFailure(outcome);
    });
    queue.current = reads;
    return () => { reads.invalidate(); };
  }, [request]);
  /** A refresh after a change: never skipped, even while a read is in flight. */
  const read = useCallback(async () => {
    if (request.key !== 'null') await queue.current?.read();
  }, [request]);
  const poll = useCallback(() => {
    if (request.key !== 'null') void queue.current?.poll();
  }, [request]);

  useEffect(() => {
    mounted.current = true;
    // Reads the gateway (an external system) once the page opens; state is set when it answers.
    void read();
    let foreground = AppState.currentState === 'active';
    const interval = options.intervalMs ?? 0;
    const timer = setInterval(() => {
      if (!foreground) return;
      const value = latest.current;
      if (interval && (!follow.current || (value !== null && follow.current(value)))) poll();
    }, interval || 1000);
    const subscription = AppState.addEventListener('change', state => {
      foreground = state === 'active';
      if (foreground) poll();
    });
    return () => { mounted.current = false; clearInterval(timer); subscription.remove(); };
  }, [options.intervalMs, poll, read]);

  /** A value the caller already has (a write's reply), shown without another read. */
  const show = useCallback((next: T) => { queue.current?.invalidate(); latest.current = next; setValue(next); setFailure(null); }, []);
  /** [error] is why the last read failed, for `failureText`. */
  return {value, failed: failure !== null, error: failure?.error, read, show};
}

/** `readSystemAi`, which every Settings page shares: read on open, on return to the front and periodically in between. */
export function useSystemAi(call: Gateway) {
  const [system, setSystem] = useState<SystemAiState | null>(null);
  const [systemFailed, setSystemFailed] = useState(false);
  const foreground = useRef(AppState.currentState !== 'background' && AppState.currentState !== 'inactive');
  const queue = useRef<ReadQueue | null>(null);
  const refreshSystem = useCallback(() => { if (foreground.current) void queue.current?.poll(); }, []);
  /** [refreshSystem] after a failure the user saw, which goes away until this read has ended too. */
  const retrySystem = useCallback(() => { setSystemFailed(false); refreshSystem(); }, [refreshSystem]);
  const showSystem = useCallback((written: Partial<SystemAiState>) => {
    setSystem(current => current && {...current, ...written});
    void queue.current?.read();
  }, []);

  useEffect(() => {
    const reads = createReadQueue<SystemAiState>(() => call<SystemAiState>('readSystemAi'), outcome => {
      if ('value' in outcome) setSystem(outcome.value);
      setSystemFailed(!('value' in outcome));
    });
    queue.current = reads;
    // Polls the native system AI state (external system); state is set only once the read resolves.
    refreshSystem();
    const timer = setInterval(refreshSystem, systemPollMs);
    const subscription = AppState.addEventListener('change', state => {
      foreground.current = state === 'active';
      refreshSystem();
    });
    return () => { reads.invalidate(); clearInterval(timer); subscription.remove(); };
  }, [call, refreshSystem]);
  return {system, systemFailed, refreshSystem, retrySystem, showSystem, foreground};
}
