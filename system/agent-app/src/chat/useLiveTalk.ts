import {useCallback, useEffect, useRef, useState} from 'react';
import {requireOptionalNativeModule} from 'expo';

type Caption = {text: string; final: boolean};
export type LiveVideoState = {
  source: 'none' | 'screen';
  active: boolean;
  masked: boolean;
  reason: string | null;
  phase?: 'off' | 'switching' | 'active' | 'paused' | 'masked' | 'error';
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
  /** Shared screen; `masked` means frames are withheld for privacy. */
  video?: LiveVideoState;
  /** Connection phase, auto-reconnect attempts, RTT and signal quality. */
  connection?: LiveConnectionState;
  /** The phone is locked: phone actions and private details wait until it is unlocked. */
  lockScreenMode?: boolean;
  error: string | null;
  /** Last failure code observed in this session; retained across close. */
  lastError?: string | null;
  /** The setup page that fixes `error`: `fal` when Live Talk needs a fal key. */
  setup?: 'fal' | null;
  /** `turn-taking` when the device has no working echo cancellation: the mic listens only between replies. */
  duplex?: 'full-duplex' | 'turn-taking';
  degradedReason?: string | null;
};
type Snapshot = {liveTalk: LiveTalkState | null};
type Bridge = {
  liveState(): Promise<string>;
  liveAction(method: string, params: string): Promise<string>;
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
    const response = JSON.parse(await native.liveAction(method, JSON.stringify(params)));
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
  // The session this empty chat hosts: seen here before it had a conversation. Only its lazily created
  // conversation is adopted; a detached session already running for another conversation never is.
  // Kept in state (adjusted during render) because `active` below reads it while rendering.
  const [hosted, setHosted] = useState<string | null>(null);
  const sessionId = state?.sessionId;
  const sessionThread = state?.threadId;
  // Leaving the empty chat ends its claim: a later empty chat never takes over the session.
  if (threadId) {
    if (hosted !== null) setHosted(null);
  } else if (open && sessionId && !sessionThread && hosted !== sessionId) {
    setHosted(sessionId);
  }
  useEffect(() => {
    if (!loading && !threadId && open && sessionThread && hosted === sessionId) selectThread(sessionThread);
  }, [loading, open, sessionId, sessionThread, threadId, hosted, selectThread]);
  // Switching conversations keeps Live Talk running for its own thread; only an explicit stop ends it.
  // An empty chat owns only a session that has no conversation yet or that it started itself, never a
  // detached session running for another conversation.
  const active = open && (threadId ? state?.threadId === threadId : !sessionThread || hosted === sessionId);
  return {
    state, active,
    start: () => action('assistant/live-start', {threadId}),
    stop: () => { if (active && state) stopSession(state.sessionId); },
    setVideo: (source: 'none' | 'screen') => state && active
      ? action('assistant/live-set-video', {sessionId: state.sessionId, source}) : Promise.resolve(),
    toggleMic: () => state && active
      ? action('assistant/live-set-mic', {sessionId: state.sessionId, muted: !state.muted}) : Promise.resolve(),
  };
}
