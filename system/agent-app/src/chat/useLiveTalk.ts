import {useCallback, useEffect, useRef, useState} from 'react';
import {requireOptionalNativeModule} from 'expo';
import {NEW_TASK, threadOf} from '../model/singleChat';

type Caption = {text: string; final: boolean};
export type LiveTranscriptEntry = {
  id: string;
  role: 'assistant' | 'user';
  text: string;
  final: boolean;
  at: number;
};
export type LiveCapabilities = {
  screenShare: boolean;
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
  /** Single provider capability declaration (Spec B 2.1). */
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

/**
 * [conversation] is the open selection: a thread, or a conversation that has none yet (TAKU's empty one, New task).
 * [beforeTaskCall] must succeed before a call starts on the New task page, whose thread the call creates.
 */
export function useLiveTalk(conversation: string, loading: boolean, selectThread: (id: string) => void, beforeTaskCall: () => Promise<void>) {
  const threadId = threadOf(conversation);
  const [state, setState] = useState<LiveTalkState | null>(null);
  const [minimized, setMinimized] = useState(false);
  const latest = useRef<LiveTalkState | null>(null);
  const lastSessionId = useRef<string | null>(null);
  const accept = useCallback((snapshot: Snapshot) => {
    const next = snapshot?.liveTalk;
    if (!next || (latest.current && next.sequence <= latest.current.sequence)) return;
    latest.current = next;
    // A brand new open session starts fullscreen; closing resets minimized state.
    if (next.lifecycle === 'closed') {
      setMinimized(false);
    } else if (lastSessionId.current !== next.sessionId) {
      lastSessionId.current = next.sessionId;
      setMinimized(false);
    }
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
  // The session without a conversation yet, and the empty chat it belongs to: the one that started it, or
  // was open as it was first seen. That chat keeps it until it ends or gets its conversation, also while
  // another one is open, so no other empty chat takes it over. Only the lazily created conversation is
  // adopted, by its own chat on screen; a detached session already running for another conversation never is.
  // Kept in state (adjusted during render) because `active` below reads it while rendering.
  const [hosted, setHosted] = useState<{sessionId: string; conversation: string} | null>(null);
  /** The empty chat a call was just started from, until its session, another than [previous], is seen. */
  const [starting, setStarting] = useState<{conversation: string; previous: string | undefined} | null>(null);
  const sessionId = state?.sessionId;
  const sessionThread = state?.threadId;
  if (starting && sessionId && sessionId !== starting.previous) {
    setHosted({sessionId, conversation: starting.conversation});
    setStarting(null);
  } else if (!threadId && open && sessionId && !sessionThread && hosted?.sessionId !== sessionId) {
    setHosted({sessionId, conversation});
  } else if (hosted !== null && hosted.conversation !== conversation && (!open || sessionThread)) setHosted(null);
  // TAKU's empty conversation and New task are different chats: a call started in one is not the other's.
  const hosting = hosted !== null && hosted.sessionId === sessionId && hosted.conversation === conversation;
  useEffect(() => {
    if (!loading && !threadId && sessionThread && hosting) selectThread(sessionThread);
  }, [loading, sessionThread, threadId, hosting, selectThread]);
  // Switching conversations keeps Live Talk running for its own thread; only an explicit stop ends it.
  // An empty chat owns only a session that has no conversation yet or that it started itself, never a
  // detached session running for another conversation. Elsewhere the call shows as the floating card.
  const active = open && (threadId ? state?.threadId === threadId : hosting);
  const fullscreen = active && !minimized;
  const floating = open && (!active || minimized);
  const minimize = useCallback(() => { if (open) setMinimized(true); }, [open]);
  const expand = useCallback(() => {
    if (!open || !state) return;
    const host = state.threadId || (hosted?.sessionId === state.sessionId ? hosted.conversation : conversation);
    if (host !== conversation) selectThread(host);
    setMinimized(false);
  }, [open, state, conversation, hosted, selectThread]);
  return {
    state, open, active, minimized, fullscreen, floating,
    minimize, expand,
    start: async () => {
      setMinimized(false);
      setStarting(threadId ? null : {conversation, previous: latest.current?.sessionId});
      try {
        if (conversation === NEW_TASK) await beforeTaskCall();
        await action('assistant/live-start', {threadId});
      } catch (failure) { setStarting(null); throw failure; }
    },
    stop: () => { if (open && state) stopSession(state.sessionId); },
    setVideo: (source: 'none' | 'screen') => state && open
      ? action('assistant/live-set-video', {sessionId: state.sessionId, source}) : Promise.resolve(),
    toggleMic: () => state && open
      ? action('assistant/live-set-mic', {sessionId: state.sessionId, muted: !state.muted}) : Promise.resolve(),
  };
}
