import {useCallback, useEffect, useRef, useState} from 'react';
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
 * [idleIntervalMs] optionally checks for external changes on a slower multiple of that interval.
 */
export function useGatewayRead<T>(action: AgentAction, params: Record<string, unknown> | null = {},
  options: {intervalMs?: number; idleIntervalMs?: number; follow?: (value: T) => boolean} = {}) {
  const {call} = useSettings();
  const [value, setValue] = useState<T | null>(null);
  const [failure, setFailure] = useState<{error: unknown} | null>(null);
  const key = JSON.stringify(params);
  const follow = useRef(options.follow);
  useEffect(() => { follow.current = options.follow; }, [options.follow]);
  const latest = useRef<T | null>(null);

  const queue = useRef<ReadQueue | null>(null);
  /** A refresh after a change: unlike a timer tick, this supersedes an in-flight read. */
  const read = useCallback(async () => { await queue.current?.read(); }, []);
  useEffect(() => {
    if (key === 'null') return;
    const reads = createReadQueue<T>(() => call<T>(action, JSON.parse(key) as Record<string, unknown>), outcome => {
      if ('value' in outcome) {
        latest.current = outcome.value;
        setValue(outcome.value);
        setFailure(null);
      } else setFailure(outcome);
    });
    const interval = options.intervalMs ?? 0;
    let timer: ReturnType<typeof setInterval> | undefined;
    const start = () => {
      if (queue.current) return;
      queue.current = reads;
      void reads.read();
      if (!interval) return;
      let elapsed = 0;
      timer = setInterval(() => {
        const value = latest.current;
        elapsed += interval;
        if (!follow.current || (value !== null && follow.current(value)) ||
            (options.idleIntervalMs && elapsed >= options.idleIntervalMs)) {
          elapsed = 0;
          void reads.poll();
        }
      }, interval);
    };
    const stop = () => {
      // A previous visit's reply must never overwrite a newer snapshot.
      clearInterval(timer);
      reads.invalidate();
      queue.current = null;
    };
    if (AppState.currentState !== 'background' && AppState.currentState !== 'inactive') start();
    const subscription = AppState.addEventListener('change', state => state === 'active' ? start() : stop());
    return () => { stop(); subscription.remove(); };
  }, [action, call, key, options.idleIntervalMs, options.intervalMs]);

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
