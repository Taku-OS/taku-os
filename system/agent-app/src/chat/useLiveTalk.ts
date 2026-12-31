import {useCallback, useEffect, useRef, useState} from 'react';
import {requireOptionalNativeModule} from 'expo';
import {NEW_TASK, threadOf, type SettleTaskThread} from '../model/singleChat';
import {liveFullscreen, liveHandoffStep, type LiveHandoff} from './liveVideo';

type Caption = {text: string; final: boolean};
export type LiveTranscriptEntry = {
  id: string;
  role: 'assistant' | 'user';
  text: string;
  final: boolean;
  at: number;
};
/** What the call can do right now: its model's abilities, less what the phone does not allow at the moment. */
export type LiveCapabilities = {
  screenShare: boolean;
  snapshot: boolean;
  observeNodes: boolean;
  act: boolean;
  annotate: boolean;
  delegate: boolean;
  interrupt: boolean;
  inputTranscript: boolean;
};
/** Where the user can fix a failure; [target] says which account, key, permission or setting. */
export type LiveRemediation = {
  kind: 'account' | 'voice-key' | 'local-endpoint' | 'provider' | 'permission' | 'screen-consent' | 'retry';
  target: string | null;
};
/** A task the model heard the user ask for, in its own words; it goes to the Agent once the user approves it. */
export type LiveConfirmation = {
  id: string;
  action: 'submit' | 'steer' | 'correct';
  text: string;
  /** The running task it changes. */
  taskId: string | null;
};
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
  lifecycle: 'connecting' | 'active' | 'closed';
  provider: string | null;
  /** Wall-clock epoch ms when this call first connected (0 while connecting); persists across reconnects. */
  connectedAt?: number;
  capabilities?: LiveCapabilities;
  /** Reason the call ended: user_hangup, model_stop, idle_timeout, call_interrupted, connect_failed. */
  endReason?: string | null;
  muted: boolean;
  capturing: boolean;
  speech: boolean;
  playback: {state: 'speaking' | 'stopped' | 'interrupted'; responseId: string | null};
  input: (Caption & {itemId: string}) | null;
  output: (Caption & {responseId: string; source: 'generated'}) | null;
  /** Ordered voice-call transcript (agent + user), used by the fullscreen Live UI (Spec B 2.2). */
  transcript?: LiveTranscriptEntry[];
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
  /** What fixes `error`, or a screen share that failed. */
  remediation?: LiveRemediation | null;
  /** The task waiting for the user's approval; it leaves when answered, replaced, locked or timed out. */
  pendingConfirmation?: LiveConfirmation | null;
  /** The setup page that fixes `error`: `fal` when Live Talk needs a fal key. */
  setup?: 'fal' | null;
  /** `turn-taking` when the device has no working echo cancellation: the mic listens only between replies. */
  duplex?: 'full-duplex' | 'turn-taking';
  degradedReason?: string | null;
};
type Snapshot = {liveTalk: LiveTalkState | null};
type Bridge = {
  livePresented?(sessionId: string): Promise<void>;
  pendingHandoff?(): string | null;
  liveState(): Promise<string>;
  liveAction(method: string, params: string): Promise<string>;
  addListener(event: 'onLiveTalk', listener: (event: {json: string}) => void): {remove(): void};
};
const native = requireOptionalNativeModule<Bridge>('TakuVoice');

export function livePresented(sessionId: string) {
  void native?.livePresented?.(sessionId).catch(() => {});
}

/**
 * The answers `assistant/live-start` gives only before it begins a call, so no thread comes of it.
 * Any other failure may hide a started call: TIMEOUT leaves the request queued, and INVALID_ARGUMENT
 * also reports whatever went wrong after the call began.
 */
const START_REFUSED = ['PERMISSION_DENIED', 'UNAVAILABLE', 'DEVICE_LOCKED', 'HOST_REQUIRED', 'VOICE_UNAVAILABLE', 'SESSION_CHANGED'];
const startRefused = (failure: unknown) => START_REFUSED.includes((failure as {code?: string} | null)?.code ?? '');

// The native call survives a palette change, which replaces the entire chat view.
type Origin = {conversation: string; key: string};
type Host = Origin & {sessionId: string};
let starting: (Origin & {previous?: string}) | null = null;
let unbound: Host | null = null;
let latestCall = '';

/**
 * [conversation] is the open selection: a thread, or a conversation that has none yet (TAKU's empty one, New task).
 * [beforeTaskCall] must succeed before a call starts on the New task page, whose thread the call creates;
 * what it resolves to is told how the start ended.
 * [followThread] opens the thread a call got on its own page, now or once an action there ends; by then
 * the call may have been replaced, which `isLatestCall` tells.
 */
export function useLiveTalk(conversation: string, loading: boolean, selectThread: (id: string, page?: string) => void,
  beforeTaskCall: () => Promise<SettleTaskThread>, pageKey: string | undefined, followThread: (id: string, isLatestCall: () => boolean) => void) {
  const key = conversation === NEW_TASK ? pageKey ?? conversation : conversation;
  const [hosted, setHosted] = useState<Host | null>(null);
  const origin = useRef({conversation, key});
  useEffect(() => { origin.current = {conversation, key}; }, [conversation, key]);
  const threadId = threadOf(conversation);
  // The async state subscription arrives after the first paint. Seed that paint
  // from the native handoff so loading the thread never flashes the task page.
  const [seed] = useState<LiveTalkState | null>(() => {
    const json = native?.pendingHandoff?.();
    return json ? JSON.parse(json) : null;
  });
  const [handoff, setHandoff] = useState<LiveHandoff | null>(() => seed
    ? {sessionId: seed.sessionId, threadId: seed.threadId ?? null, conversation, loaded: false} : null);
  const [state, setState] = useState<LiveTalkState | null>(seed);
  const [minimized, setMinimized] = useState(false);
  const latest = useRef<LiveTalkState | null>(null);
  const lastSessionId = useRef<string | null>(null);
  const accept = useCallback((snapshot: Snapshot) => {
    const next = snapshot?.liveTalk;
    if (!next || (latest.current && next.sequence <= latest.current.sequence)) return;
    latest.current = next;
    latestCall = next.sessionId;
    if (next.lifecycle === 'closed') {
      // An ended call claims no page. The view that already hosts it keeps `hosted`, for a thread bound
      // just after hangup; `starting` still waits for its own call, as this may be the one before it.
      unbound = null;
      setMinimized(false);
    } else {
      if (starting && starting.previous !== next.sessionId) {
        unbound = {...starting, sessionId: next.sessionId};
        starting = null;
      } else if (unbound?.sessionId !== next.sessionId) {
        unbound = !next.threadId && !threadOf(origin.current.conversation)
          ? {...origin.current, sessionId: next.sessionId} : null;
      }
      if (unbound) setHosted(unbound);
      if (next.threadId) unbound = null;
      // A brand new open session starts fullscreen.
      if (lastSessionId.current !== next.sessionId) {
        lastSessionId.current = next.sessionId;
        setMinimized(false);
      }
    }
    setState(next);
  }, []);
  const action = useCallback(async (method: string, params: object): Promise<Snapshot> => {
    if (!native) throw new Error('Live Talk is not available');
    const response = JSON.parse(await native.liveAction(method, JSON.stringify(params)));
    if (!response?.ok) throw Object.assign(new Error(response?.message || 'Live Talk did not respond'), {code: response?.code});
    accept(response.result);
    return response.result;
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
  const sessionThread = state?.threadId, sessionId = state?.sessionId;
  const hosting = hosted !== null && hosted.sessionId === sessionId && hosted.key === key;
  if (hosted && !hosting && (sessionThread || !open)) setHosted(null);
  useEffect(() => {
    if (!loading && !threadId && sessionThread && hosting)
      followThread(sessionThread, () => !starting && latestCall === sessionId);
  }, [loading, sessionThread, sessionId, threadId, hosting, followThread]);
  // Switching conversations keeps Live Talk running for its own thread; only an explicit stop ends it.
  // An empty chat owns only a session that has no conversation yet or that it started itself, never a
  // detached session running for another conversation. Elsewhere the call shows as the floating card.
  const active = open && (threadId ? state?.threadId === threadId : hosting);
  // Consumed once its first load settles, or as soon as another conversation is selected.
  const handoffStep = handoff ? liveHandoffStep(handoff.threadId !== null, handoff.threadId === threadId,
    handoff.conversation === conversation, handoff.loaded, loading) : 'end';
  if (handoff && handoffStep === 'end') setHandoff(null);
  if (handoff && handoffStep === 'loaded') setHandoff({...handoff, loaded: true});
  const entering = handoffStep !== 'end' && open && loading && handoff?.sessionId === sessionId;
  const fullscreen = liveFullscreen(active, entering, minimized);
  const floating = open && !fullscreen;
  const minimize = useCallback(() => { if (open) setMinimized(true); }, [open]);
  const expand = useCallback(() => {
    if (!open || !state) return;
    const host = state.threadId || (hosted?.sessionId === state.sessionId ? hosted.conversation : conversation);
    if (host === NEW_TASK && hosted && !hosting) selectThread(host, hosted.key);
    else if (host !== conversation) selectThread(host);
    setMinimized(false);
  }, [open, state, conversation, hosted, hosting, selectThread]);
  return {
    state, open, active, minimized, fullscreen, floating,
    minimize, expand,
    start: async () => {
      setMinimized(false);
      const attempt = threadId ? null : {conversation, key, previous: latest.current?.sessionId};
      starting = attempt;
      let settle: SettleTaskThread | undefined;
      try {
        // Without the native module no request leaves, so there is no thread to prepare for.
        if (conversation === NEW_TASK && native) settle = await beforeTaskCall();
        const reply = await action('assistant/live-start', {threadId});
        // The reply shows the call this start led to; if that has already ended, no later call is its own.
        if (reply?.liveTalk && starting === attempt) starting = null;
      } catch (failure) {
        if (starting === attempt) starting = null;
        await settle?.(startRefused(failure) ? 'refused' : 'unnamed');
        throw failure;
      }
      await settle?.('unnamed');
    },
    stop: () => { if (open && state) stopSession(state.sessionId); },
    setVideo: (source: 'none' | 'screen') => state && open
      ? action('assistant/live-set-video', {sessionId: state.sessionId, source}) : Promise.resolve(),
    confirm: (confirmationId: string, approved: boolean) => state && open
      ? action('assistant/live-confirm', {sessionId: state.sessionId, confirmationId, approved}) : Promise.resolve(),
    toggleMic: () => state && open
      ? action('assistant/live-set-mic', {sessionId: state.sessionId, muted: !state.muted}) : Promise.resolve(),
  };
}
