import {useCallback, useEffect, useRef, useState} from 'react';
import {AppState} from 'react-native';
import {requireOptionalNativeModule} from 'expo';
import {settleEntryWake} from './liveEntryWake.ts';

type Caption = {text: string; final: boolean};
export type LiveVideoState = {
  source: 'none' | 'screen' | 'camera';
  active: boolean;
  masked: boolean;
  reason: string | null;
  phase?: 'off' | 'switching' | 'active' | 'paused' | 'masked' | 'error';
};
/** The robot link as the Audio Engine reports it in robot mode; `reason` is an engine code or empty, `motion` the running robot tool or empty. */
export type LiveRobotState = {
  state: 'connecting' | 'ready' | 'moving' | 'fallen' | 'stopped' | 'unreachable' | 'unauthorized' | (string & {});
  reason: string;
  motion: string;
};
export type LiveConnectionState = {
  phase: 'idle' | 'connecting' | 'handshaking' | 'connected' | 'reconnecting' | 'disconnected' | 'failed';
  attempt: number;
  maxAttempts: number;
  rttMs: number | null;
  quality: 'good' | 'fair' | 'poor' | 'unknown';
  uploadQueueBytes: number;
};
export type LiveTalkState = {
  sessionId: string;
  sequence: number;
  generation: number;
  threadId: string | null;
  lifecycle: 'connecting' | 'active' | 'disconnected' | 'closed' | 'failed';
  provider: string | null;
  muted: boolean;
  capturing: boolean;
  speech: boolean;
  playback: {state: 'speaking' | 'stopped' | 'interrupted'; responseId: string | null};
  input: (Caption & {itemId: string}) | null;
  output: (Caption & {responseId: string; source: 'generated'}) | null;
  levels: number[];
  task: {requestId: string | null; taskId: string | null; turnId: string | null; state: string; version: number; error: string | null; progress?: string | null} | null;
  /** All tasks this session tracks (older ones keep running beside the newest, at most 8). */
  tasks?: {requestId: string | null; taskId: string | null; turnId: string | null; state: string; version: number; error: string | null; progress?: string | null}[];
  /** Shared screen or camera; `masked` means frames are withheld for privacy. */
  video?: LiveVideoState;
  /** The video sources the provider's engine driver accepts, from Taku Audio's capability table; empty without video. */
  videoSources?: ('screen' | 'camera')[];
  /** Robot mode: the robot link; null or absent outside robot mode, before the engine's first report and while not connected. */
  robot?: LiveRobotState | null;
  /** This conversation runs in robot mode (Taku Audio's setting read at entry, or a reported robot link); it holds while reconnecting or disconnected. */
  robotMode?: boolean;
  /** The code of the last emergency stop that did not get through; null once one does or the robot reports another state. */
  robotStopError?: string | null;
  /** Bumped whenever the engine reports the camera starting or running: the viewfinder lends its surface again. */
  cameraEpoch?: number;
  /** Connection phase, auto-reconnect attempts, RTT and signal quality. */
  connection?: LiveConnectionState;
  /** Two-level standby reported by the Audio Engine. */
  standbyState?: 'active' | 'hot_standby' | 'cold_standby';
  /** In cold standby: `keyword` reconnects on `wakeWord`, `speech` on any speech; null otherwise. */
  wakeMode?: 'keyword' | 'speech' | null;
  wakeWord?: string | null;
  /** The phone is locked: phone actions and private details wait until it is unlocked. */
  lockScreenMode?: boolean;
  error: string | null;
  /** Last failure code observed in this session; retained across close. */
  lastError?: string | null;
  /** The setup page that fixes `error`: `fal` when Live Talk needs a fal key. */
  setup?: 'fal' | null;
};
type Snapshot = {liveTalk: LiveTalkState | null};
type Bridge = {
  liveState(): Promise<string>;
  liveAction(method: string, params: string): Promise<string>;
  /** `assistant/live-robot-stop` on its own native queue, never behind another call. */
  liveRobotStop(params: string): Promise<string>;
  addListener(event: 'onLiveTalk', listener: (event: {json: string}) => void): {remove(): void};
};
const native = requireOptionalNativeModule<Bridge>('TakuVoice');

export function useLiveTalk(threadId: string, loading: boolean, selectThread: (id: string) => void) {
  const [state, setState] = useState<LiveTalkState | null>(null);
  const latest = useRef<LiveTalkState | null>(null);
  const accept = useCallback((snapshot: Snapshot) => {
    const next = snapshot?.liveTalk;
    if (!next || (latest.current && next.sequence <= latest.current.sequence)) return;
    latest.current = next;
    setState(next);
  }, []);
  const action = useCallback(async (method: string, params: object) => {
    if (!native) throw new Error('Live Talk is not available');
    const body = JSON.stringify(params);
    const response = JSON.parse(await (method === 'assistant/live-robot-stop' ? native.liveRobotStop(body) : native.liveAction(method, body)));
    if (!response?.ok) throw Object.assign(new Error(response?.message || 'Live Talk did not respond'), {code: response?.code});
    accept(response.result);
  }, [accept]);
  const stopSession = useCallback((sessionId: string) => {
    void action('assistant/live-stop', {sessionId}).catch(() => {});
  }, [action]);
  useEffect(() => {
    if (!native) return;
    let mounted = true;
    const subscription = native.addListener('onLiveTalk', event => accept(JSON.parse(event.json)));
    void native.liveState().then(json => { if (mounted) accept(JSON.parse(json)); }).catch(() => {});
    return () => { mounted = false; subscription.remove(); };
  }, [accept]);
  const open = !!state && state.lifecycle !== 'closed';
  useEffect(() => {
    if (!loading && !threadId && open && state?.threadId) selectThread(state.threadId);
  }, [loading, open, state?.threadId, threadId, selectThread]);
  // Switching conversations keeps Live Talk running for its own thread; only an explicit stop ends it.
  const active = open && (!threadId || state?.threadId === threadId);
  const wake = useCallback((sessionId: string) => action('assistant/live-standby', {sessionId, mode: 'wake'}), [action]);
  // Entering the Live page (it becomes this chat's, or the app returns to the foreground on it) wakes a
  // cold standby once; see settleEntryWake. Leaving the page or the foreground ends a pending entry.
  const entryPending = useRef(false);
  const activeNow = useRef(false);
  const settleEntry = useCallback(() => {
    if (!entryPending.current) return;
    const current = latest.current;
    const verdict = settleEntryWake(current);
    if (verdict === 'wait') return;
    entryPending.current = false;
    if (verdict === 'wake' && current) void wake(current.sessionId).catch(() => {});
  }, [wake]);
  useEffect(() => {
    if (active && !activeNow.current) entryPending.current = AppState.currentState === 'active';
    if (!active) entryPending.current = false;
    activeNow.current = active;
    settleEntry();
  }, [active, state, settleEntry]);
  useEffect(() => {
    const subscription = AppState.addEventListener('change', next => {
      entryPending.current = next === 'active' && activeNow.current;
      settleEntry();
    });
    return () => subscription.remove();
  }, [settleEntry]);
  return {
    state, active,
    start: () => action('assistant/live-start', {threadId}),
    stop: () => { if (active && state) stopSession(state.sessionId); },
    setVideo: (source: 'none' | 'screen' | 'camera') => state && active
      ? action('assistant/live-set-video', {sessionId: state.sessionId, source}) : Promise.resolve(),
    toggleMic: () => state && active
      ? action('assistant/live-set-mic', {sessionId: state.sessionId, muted: !state.muted}) : Promise.resolve(),
    /**
     * Emergency stop for the robot. It names the session the snapshot shows when there is one, and is
     * sent without one too: native stops the robot through Taku Audio either way, so a press is never
     * dropped. It rejects with the real code (`ROBOT_UNREACHABLE`, ...) when the stop did not get through.
     */
    robotStop: () => action('assistant/live-robot-stop', state ? {sessionId: state.sessionId} : {}),
    /** Reconnects a cold standby now (the page's tap-to-reconnect). */
    wake: () => state && active && state.standbyState === 'cold_standby' ? wake(state.sessionId) : Promise.resolve(),
  };
}
