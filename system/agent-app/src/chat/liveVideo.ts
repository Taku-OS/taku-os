import type {Language} from '../i18n';
import {hasSettingsText, settingsTextFor} from '../i18n/settings';
import {chatText, type ChatTextKey} from './chatText';
import type {LiveConfirmation, LiveRemediation, LiveTalkState, LiveTranscriptEntry} from './useLiveTalk';

export type LiveVideoSource = 'none' | 'screen';

/** The video button toggles screen sharing on and off. */
export function nextVideoSource(current: LiveVideoSource): LiveVideoSource {
  return current === 'none' ? 'screen' : 'none';
}

/** Whether the video button works: the call can share the screen now, and is connected or already sharing. */
export function liveVideoSupported({capabilities, lifecycle, video}: Pick<LiveTalkState, 'capabilities' | 'lifecycle' | 'video'>): boolean {
  return !!capabilities?.screenShare && (video?.source === 'screen' || lifecycle === 'active');
}

/** A Live model by the name Settings gives it; one this build does not know keeps its own id. */
export function liveProviderName(provider: string, language: Language): string {
  const key = `live.${provider}`;
  return hasSettingsText(key) ? settingsTextFor(language)(key) : provider;
}

/** Accessibility label describing what the next press does, and who would see the screen. */
export function liveVideoLabel(voice: LiveTalkState, language: Language): string {
  const t = chatText(language);
  if (!liveVideoSupported(voice)) return t('liveVideoUnavailable');
  return voice.video?.source === 'screen' ? t('liveVideoStop')
    : t('liveVideoShareScreen').replace('{provider}', liveProviderName(voice.provider ?? '', language));
}

/** Formats call duration in seconds: m:ss under 1 hour, h:mm:ss at or over 1 hour (Spec B 2.1/2.2/2.8). */
export function formatCallDuration(totalSeconds: number, padMinutes = false): string {
  const safe = Math.max(0, Math.floor(Number.isFinite(totalSeconds) ? totalSeconds : 0));
  const hours = Math.floor(safe / 3600);
  const minutes = Math.floor((safe % 3600) / 60);
  const seconds = safe % 60;
  const ss = String(seconds).padStart(2, '0');
  if (hours > 0) {
    return `${hours}:${String(minutes).padStart(2, '0')}:${ss}`;
  }
  const mm = padMinutes ? String(minutes).padStart(2, '0') : String(minutes);
  return `${mm}:${ss}`;
}

export type LiveToastInfo = {key: ChatTextKey; remediation: LiveRemediation | null};

/** What fixes a request the phone refused before there was a call to report it. */
const refusals: Record<string, LiveRemediation> = {
  PERMISSION_DENIED: {kind: 'permission', target: 'microphone'},
  SCREENSHOTS_OFF: {kind: 'screen-consent', target: 'assist-screenshot'},
};
const notConfigured: Partial<Record<LiveRemediation['kind'], ChatTextKey>> = {
  account: 'liveErrSignIn', 'local-endpoint': 'liveErrNoServer', provider: 'liveErrUnsupported',
};
const notAccepted: Partial<Record<LiveRemediation['kind'], ChatTextKey>> = {account: 'liveErrSignInAgain', 'local-endpoint': 'liveErrServerAuth'};

function liveErrorText(error: string, kind: LiveRemediation['kind'] | undefined): ChatTextKey {
  switch (error) {
    case 'PERMISSION_DENIED':
    case 'MIC_PERMISSION_DENIED': return 'liveErrPermission';
    // Neither is a missing permission (TAKU-587): sending the user to grant it led them astray.
    case 'FOREGROUND_REQUIRED': return 'liveErrForeground';
    case 'RESOURCE_BUSY': return 'liveErrBusy';
    case 'PROVIDER_QUOTA_EXHAUSTED': return 'liveErrQuota';
    case 'PROVIDER_BILLING': return 'liveErrBilling';
    case 'PROVIDER_AUTH_FAILED': return kind && notAccepted[kind] || 'liveErrAuth';
    case 'PROVIDER_NOT_CONFIGURED':
    case 'PROVIDER_REMOVED': return kind && notConfigured[kind] || 'liveErrNotConfigured';
    // Still set up, unlike PROVIDER_REMOVED: only the call that began before the change had to end.
    case 'PROVIDER_CHANGED': return 'liveErrChanged';
    case 'UNSUPPORTED_PROFILE': return 'liveErrUnsupported';
    case 'PROVIDER_REJECTED': return 'liveErrRejected';
    case 'PROVIDER_RATE_LIMITED': return 'liveErrRateLimited';
    case 'CONNECT_TIMEOUT': return 'liveErrTimeout';
    case 'NETWORK_FAILED':
    case 'PROVIDER_DISCONNECTED':
    case 'SESSION_EXPIRED': return 'liveErrNetwork';
    case 'DEVICE_LOCKED': return 'liveErrLocked';
    case 'SCREENSHOTS_OFF': return 'liveScreenShareDisabled';
    case 'VIDEO_UNSUPPORTED': return 'liveVideoUnavailable';
    default: return 'liveFailed';
  }
}

/** Live Talk error codes as short iOS-style pill toast copy, with what fixes them (Spec B 2.1/2.2). */
export function liveToastForError(error: string | null | undefined,
  remediation: LiveRemediation | null = error ? refusals[error] ?? null : null): LiveToastInfo | null {
  return error ? {key: liveErrorText(error, remediation?.kind), remediation} : null;
}

/** Returns whether a LiveTalkState represents a screen-share error toast worth surfacing. */
export function liveVideoErrorToast(state: LiveTalkState | null | undefined): LiveToastInfo | null {
  const video = state?.video;
  if (!video?.reason || video.phase !== 'error' && video.source !== 'none') return null;
  const key = video.reason === 'PERMISSION_DENIED' ? 'liveVideoPermissionDenied'
    : video.reason === 'SCREENSHOTS_OFF' ? 'liveScreenShareDisabled' : 'liveVideoFailed';
  return {key, remediation: state?.remediation ?? null};
}

/** What an open call asks of the user on its own surfaces; a failed share that is fixed elsewhere stays a toast. */
export function liveCallPrompt(state: LiveTalkState):
  {kind: 'confirm'; confirmation: LiveConfirmation} | {kind: 'retry'; message: ChatTextKey} | null {
  if (state.lifecycle === 'closed') return null;
  if (state.pendingConfirmation) return {kind: 'confirm', confirmation: state.pendingConfirmation};
  const failed = state.remediation?.kind === 'retry' && state.remediation.target === 'screen' ? liveVideoErrorToast(state) : null;
  return failed && {kind: 'retry', message: failed.key};
}

/** The button of a Live toast: call again, the Settings page it opens, or Android's microphone prompt without one. */
export function liveFix({key, remediation}: LiveToastInfo): {label: ChatTextKey; page: string | null; retry?: 'call'} | null {
  switch (remediation?.kind) {
    case 'account': return {label: 'liveSignIn', page: `/system-ai?section=${remediation.target}`};
    case 'voice-key': return {label: key === 'liveErrNotConfigured' ? 'liveAddKey' : 'liveManageKey',
      page: `/system-ai?section=voice-keys&from=${remediation.target}`};
    case 'local-endpoint': return {label: 'liveSetServer', page: `/system-ai?section=voice-keys&from=${remediation.target}`};
    case 'provider': return {label: 'liveOpenAudioSettings', page: '/system-ai?section=live-provider'};
    case 'permission': return {label: 'allowMicrophone', page: null};
    case 'screen-consent': return {label: 'liveOpenScreenshotSettings', page: '/system-ai'};
    case 'retry': return remediation.target === 'call' ? {label: 'retry', page: null, retry: 'call'} : null;
    default: return null;
  }
}

/** The toast's text. A problem with the provider names it: the failed call's, not the one selected since. */
export function liveToastMessage({key, remediation}: LiveToastInfo, provider: string | null | undefined, language: Language): string {
  const named = provider && (key === 'liveErrChanged'
    || remediation && ['account', 'voice-key', 'local-endpoint', 'provider'].includes(remediation.kind));
  return (named ? `${liveProviderName(provider, language)} · ` : '') + chatText(language)(key);
}

/**
 * The native Keep Talking handoff seeds the first paint of the conversation the call opened in,
 * so its initial load shows the call instead of flashing the task page. It covers only that
 * load: it ends once that load settles, and as soon as navigation selects another conversation,
 * whose own load must not let the previous call take over the screen. The helpers take plain
 * values so the hook can call them during render.
 */
export type LiveHandoff = {sessionId: string; threadId: string | null; conversation: string; loaded: boolean};

/**
 * The handoff's next step for the current view: keep it, mark its first load as begun, or end
 * it. A handoff with a thread belongs to that thread, one without to the new chat it opened in.
 */
export function liveHandoffStep(bound: boolean, sameThread: boolean, sameConversation: boolean, loaded: boolean,
  loading: boolean): 'keep' | 'loaded' | 'end' {
  if (!(bound ? sameThread : sameConversation)) return 'end';
  if (loading) return loaded ? 'keep' : 'loaded';
  return loaded ? 'end' : 'keep';
}

/** Whether the call takes the whole screen: its own conversation, or the handoff's first load. */
export function liveFullscreen(active: boolean, entering: boolean, minimized: boolean) {
  return (active || entering) && !minimized;
}

/**
 * The fullscreen transcript: completed messages in the list and the in-progress caption under
 * it. [follow] changes whenever the rendered list does, including when a caption is finalized in
 * place with unchanged text (it moves from the caption into the list), so following the bottom
 * never depends on a later event.
 */
export function liveTranscriptView(transcript: LiveTranscriptEntry[]) {
  const last = transcript[transcript.length - 1];
  const partial = last && !last.final ? last : null;
  const history = partial ? transcript.slice(0, -1) : transcript;
  const shown = history[history.length - 1];
  return {partial, history, follow: `${history.length}:${shown?.role ?? ''}:${shown?.id ?? ''}:${shown?.text.length ?? 0}`};
}

/** Within this distance of the end the list follows new messages; further up, the reader keeps their place. */
export const LIVE_FOLLOW_THRESHOLD = 48;

export function followsBottom(contentHeight: number, offsetY: number, viewportHeight: number) {
  return contentHeight - (offsetY + viewportHeight) <= LIVE_FOLLOW_THRESHOLD;
}
