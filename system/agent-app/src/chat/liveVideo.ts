import type {ChatTextKey} from './chatText';
import type {LiveRobotState, LiveTalkState, LiveVideoState} from './useLiveTalk';

export type LiveVideoSource = 'none' | 'screen' | 'camera';

export type LiveVideoSources = ('screen' | 'camera')[];
const ALL_SOURCES: LiveVideoSources = ['screen', 'camera'];

/**
 * The video sources this conversation's provider accepts, in the order they are offered: the
 * snapshot's `videoSources`, which is Taku Audio's capability table. A snapshot without the field
 * follows the rule from before the table existed (MOSS-Live has both, nobody else has video).
 */
export function liveVideoSources(state: Pick<LiveTalkState, 'provider' | 'videoSources'> | null | undefined): LiveVideoSources {
  if (!state) return [];
  if (Array.isArray(state.videoSources)) return ALL_SOURCES.filter(source => state.videoSources!.includes(source));
  return state.provider === 'moss-live' ? ALL_SOURCES : [];
}

/** The source the video button turns on: the screen, or the camera with a provider that only takes the camera. */
function buttonSource(sources: LiveVideoSources): 'screen' | 'camera' | null {
  return sources.includes('screen') ? 'screen' : sources[0] ?? null;
}

/** The video button toggles its source (screen sharing where supported) on, and whatever is being shared off. */
export function nextVideoSource(current: LiveVideoSource, sources: LiveVideoSources = ALL_SOURCES): LiveVideoSource {
  return current === 'none' ? buttonSource(sources) ?? 'none' : 'none';
}

/**
 * The source chips under the video status, among the [sources] the provider accepts. The video
 * button already turns its own source on (the screen), so a plain conversation only gains the other
 * one (Camera); robot mode, which opens with the camera, offers every source.
 */
export function liveVideoChips(robotMode: boolean | null | undefined, sources: LiveVideoSources = ALL_SOURCES): LiveVideoSources {
  return robotMode ? sources : sources.filter(source => source !== buttonSource(sources));
}

/** A source chip turns its own source on, or off again when it is the one running. */
export function toggleVideoSource(chip: 'screen' | 'camera', video: LiveVideoState | null | undefined): LiveVideoSource {
  return video?.source === chip && video.phase !== 'error' ? 'none' : chip;
}

/** Video is offered only by providers whose engine driver accepts a video source, on a live, unmuted connection. */
export function liveVideoSupported(state: Pick<LiveTalkState, 'provider' | 'videoSources' | 'lifecycle' | 'muted'> | null | undefined): boolean {
  return liveVideoSources(state).length > 0 && state?.lifecycle === 'active' && !state.muted;
}

/** Accessibility label key describing what the next press does. */
export function liveVideoLabel(current: LiveVideoSource, supported: boolean, sources: LiveVideoSources = ALL_SOURCES) {
  if (!supported) return 'liveVideoUnavailable' as const;
  if (current !== 'none') return 'liveVideoStop' as const;
  return buttonSource(sources) === 'camera' ? 'liveVideoShareCamera' as const : 'liveVideoShareScreen' as const;
}

/**
 * Human-visible status for the current Live video state, including switching, throttle, privacy mask and errors.
 * A failed request is reported with source `none`; [wanted] is the source that was asked for, so a camera
 * failure is not described as a screen sharing one.
 */
export function liveVideoStatus(video: LiveVideoState | null | undefined, wanted?: LiveVideoSource): {key: ChatTextKey; tone: 'normal' | 'warn' | 'error'} | null {
  if (!video) return null;
  const camera = video.source === 'camera' || (video.source === 'none' && wanted === 'camera');
  const phase = video.phase ?? (video.active ? 'active' : video.masked ? 'masked' : video.reason === 'NETWORK_THROTTLED' ? 'paused' : video.reason ? 'error' : 'off');
  if (phase === 'switching') {
    return {key: video.source === 'camera' ? 'liveVideoSwitchingCamera' : 'liveVideoSwitchingScreen', tone: 'normal'};
  }
  if (phase === 'paused' || video.reason === 'NETWORK_THROTTLED') {
    return {key: 'liveVideoThrottled', tone: 'warn'};
  }
  if (phase === 'masked' || video.masked) {
    if (video.reason === 'FLAG_SECURE') return {key: 'liveVideoMaskedSecure', tone: 'warn'};
    if (video.reason === 'STANDBY') return {key: 'liveVideoMaskedStandby', tone: 'normal'};
    return {key: 'liveVideoMasked', tone: 'normal'};
  }
  if (phase === 'error' || (video.source === 'none' && !!video.reason)) {
    if (video.reason === 'CAMERA_UNAVAILABLE') return {key: 'liveVideoCameraUnavailable', tone: 'error'};
    if (video.reason === 'PERMISSION_DENIED') return {key: camera ? 'liveVideoCameraPermission' : 'liveVideoPermissionDenied', tone: 'error'};
    return {key: 'liveVideoFailed', tone: 'error'};
  }
  if (phase === 'active' && video.source !== 'none') {
    return {key: video.source === 'camera' ? 'liveVideoSharingCamera' : 'liveVideoSharingScreen', tone: 'normal'};
  }
  return null;
}

export type LiveTone = 'normal' | 'warn' | 'error';

const ROBOT_STATES: Record<string, {key: ChatTextKey; tone: LiveTone}> = {
  connecting: {key: 'liveRobotConnecting', tone: 'normal'},
  ready: {key: 'liveRobotReady', tone: 'normal'},
  moving: {key: 'liveRobotMoving', tone: 'normal'},
  fallen: {key: 'liveRobotFallen', tone: 'error'},
  stopped: {key: 'liveRobotStopped', tone: 'warn'},
  unreachable: {key: 'liveRobotUnreachable', tone: 'error'},
  unauthorized: {key: 'liveRobotUnauthorized', tone: 'error'},
};
const ROBOT_REASONS: Record<string, {key: ChatTextKey; tone: LiveTone}> = {
  ROBOT_DISABLED: {key: 'liveRobotDisabled', tone: 'warn'},
  ROBOT_NOT_CONFIGURED: {key: 'liveRobotNotConfigured', tone: 'warn'},
  ROBOT_UNREACHABLE: {key: 'liveRobotUnreachable', tone: 'error'},
  ROBOT_UNAUTHORIZED: {key: 'liveRobotUnauthorized', tone: 'error'},
  ROBOT_STOPPED: {key: 'liveRobotStopped', tone: 'warn'},
  ROBOT_NOT_READY: {key: 'liveRobotNotReady', tone: 'warn'},
  ROBOT_REJECTED: {key: 'liveRobotRejected', tone: 'warn'},
  CAMERA_UNAVAILABLE: {key: 'liveRobotCamera', tone: 'error'},
};
/** States that are the whole story: no reason code describes the robot better. */
const ROBOT_FINAL = new Set(['fallen', 'unreachable', 'unauthorized']);

/**
 * The robot capsule: the link state the Audio Engine reported, as short copy with a tone. A reason
 * code the engine attached (a refused command) is shown in place of `connecting`, `ready`, `moving`
 * or `stopped`. An emergency stop that did not get through ([stopError], the snapshot's
 * `robotStopError`) comes before everything else, with or without a link report: the robot may
 * still be moving. Otherwise null without a report or for a state this app does not know: no state
 * is shown before the engine says so.
 */
export function liveRobotStatus(robot: LiveRobotState | null | undefined, stopError?: string | null): {key: ChatTextKey; tone: LiveTone} | null {
  if (stopError) return {key: 'liveRobotStopFailed', tone: 'error'};
  if (!robot) return null;
  const byState = ROBOT_STATES[robot.state];
  if (byState && ROBOT_FINAL.has(robot.state)) return byState;
  const byReason = robot.reason ? ROBOT_REASONS[robot.reason] : undefined;
  if (byReason) return byReason;
  if (robot.state === 'moving' && robot.motion === 'robot_recover') return {key: 'liveRobotRecovering', tone: 'normal'};
  return byState ?? null;
}

/**
 * The emergency stop button is on screen for the whole robot-mode conversation: from the settings
 * read (`robotMode`), not from link reports, which are missing exactly while connecting, reconnecting
 * or disconnected. A link report alone also shows it.
 */
export function liveRobotStopShown(state: Pick<LiveTalkState, 'robotMode' | 'robot'> | null | undefined): boolean {
  return !!state && (state.robotMode === true || !!state.robot);
}

/** What the viewfinder's surface answered: `attached`, `idle`, or `error` with Taku Audio's code. */
export type LivePreview = {state: 'attached' | 'idle' | 'error'; code: string};

/** The viewfinder card is on screen while the camera is the Live video source (starting, running or masked). */
export function liveViewfinderShown(video: LiveVideoState | null | undefined): boolean {
  return video?.source === 'camera';
}

/** The engine draws the preview only while the camera is really running; the surface is lent for exactly that time. */
export function liveViewfinderActive(video: LiveVideoState | null | undefined): boolean {
  return video?.source === 'camera' && video.active && !video.masked;
}

/**
 * What the viewfinder card says over its dark background while there is no picture: the camera is
 * starting, paused, or the engine refused the preview (`retry` then offers another attempt). Null
 * once the engine draws onto the surface.
 */
export function liveViewfinderNote(video: LiveVideoState | null | undefined, preview: LivePreview | null | undefined):
  {key: ChatTextKey; tone: LiveTone; retry: boolean} | null {
  if (!liveViewfinderShown(video)) return null;
  if (!liveViewfinderActive(video)) {
    return video?.masked ? {key: 'liveViewfinderPaused', tone: 'normal', retry: false} : {key: 'liveVideoSwitchingCamera', tone: 'normal', retry: false};
  }
  if (preview?.state === 'error') {
    if (preview.code === 'PERMISSION_DENIED') return {key: 'liveVideoCameraPermission', tone: 'error', retry: true};
    if (preview.code === 'CAMERA_UNAVAILABLE') return {key: 'liveVideoCameraUnavailable', tone: 'error', retry: true};
    return {key: 'liveViewfinderFailed', tone: 'error', retry: true};
  }
  return preview?.state === 'attached' ? null : {key: 'liveVideoSwitchingCamera', tone: 'normal', retry: false};
}

/**
 * The viewfinder card's size in dp. The engine draws the upright frame it sends, which is 9:16 with
 * the phone upright and 16:9 on its side, so the card follows the window's orientation.
 */
export function liveViewfinderSize(window: {width: number; height: number}): {width: number; height: number} {
  if (window.width > window.height) {
    const height = Math.round(Math.min(Math.max(window.height * 0.42, 120), 220));
    return {width: Math.round(height * 16 / 9), height};
  }
  const height = Math.round(Math.min(Math.max(window.height * 0.34, 180), 340));
  return {width: Math.round(height * 9 / 16), height};
}

export type LiveConnectionBanner = {
  key: ChatTextKey;
  params?: Record<string, string | number>;
  tone: 'normal' | 'warn' | 'error';
  action: 'fal' | 'audioSettings' | 'reconnect' | null;
};

/** Maps authoritative LiveTalkState (connecting, reconnecting, signal quality, errors) to visible UI copy and action. */
export function liveConnectionBanner(state: LiveTalkState | null | undefined): LiveConnectionBanner | null {
  if (!state || state.lifecycle === 'closed') return null;
  if (state.setup === 'fal') {
    return {key: 'liveFalKeyMissing', tone: 'error', action: 'fal'};
  }
  if (state.lifecycle === 'connecting') {
    const conn = state.connection;
    if (conn?.phase === 'reconnecting' && conn.attempt > 0) {
      return {key: 'liveReconnecting', params: {attempt: conn.attempt, max: conn.maxAttempts || 3}, tone: 'warn', action: null};
    }
    if (conn?.phase === 'handshaking') {
      return {key: 'liveHandshaking', tone: 'normal', action: null};
    }
    return {key: 'liveConnecting', tone: 'normal', action: null};
  }
  if (state.lifecycle === 'disconnected' || state.lifecycle === 'failed') {
    switch (state.error) {
      case 'PROVIDER_BILLING': return {key: 'liveErrBilling', tone: 'error', action: 'audioSettings'};
      case 'PROVIDER_AUTH_FAILED': return {key: 'liveErrAuth', tone: 'error', action: 'audioSettings'};
      case 'PROVIDER_NOT_CONFIGURED':
      case 'PROVIDER_REMOVED': return {key: 'liveErrNotConfigured', tone: 'error', action: 'audioSettings'};
      case 'PROVIDER_RATE_LIMITED': return {key: 'liveErrRateLimited', tone: 'warn', action: 'reconnect'};
      case 'PROVIDER_PROTOCOL_ERROR': return {key: 'liveErrProtocol', tone: 'error', action: 'reconnect'};
      case 'PROVIDER_REJECTED': return {key: 'liveErrRejected', tone: 'error', action: 'audioSettings'};
      case 'CONNECT_TIMEOUT': return {key: 'liveErrTimeout', tone: 'error', action: 'reconnect'};
      case 'NETWORK_FAILED':
      case 'PROVIDER_DISCONNECTED':
      case 'SESSION_EXPIRED': return {key: 'liveErrNetwork', tone: 'error', action: 'reconnect'};
      case 'PERMISSION_DENIED': return {key: 'liveErrPermission', tone: 'error', action: 'audioSettings'};
      case 'AEC_UNAVAILABLE': return {key: 'liveErrAec', tone: 'error', action: null};
      case 'DEVICE_LOCKED': return {key: 'liveErrLocked', tone: 'warn', action: 'reconnect'};
      case 'BATTERY_LOW': return {key: 'liveErrBattery', tone: 'warn', action: 'reconnect'};
      case 'STANDBY_LIMIT': return {key: 'liveErrStandbyLimit', tone: 'warn', action: 'reconnect'};
      default: return {key: state.lifecycle === 'disconnected' ? 'liveDisconnected' : 'liveFailed', tone: 'error', action: 'reconnect'};
    }
  }
  // Cold standby has closed the connection; the standby hint says how to reconnect, never "Connected".
  if (state.lifecycle === 'active' && !state.muted && state.standbyState !== 'cold_standby') {
    const conn = state.connection;
    // MOSS-Live reconnects inside the Audio Engine; the session stays active meanwhile, through the
    // new connection's handshake, and the last RTT is stale until it is connected again.
    if (conn?.phase === 'reconnecting' || conn?.phase === 'connecting' || conn?.phase === 'handshaking') {
      return {key: 'liveReconnectingEngine', tone: 'warn', action: null};
    }
    if (conn?.quality === 'poor') {
      return conn.rttMs != null
        ? {key: 'liveSignalWeak', params: {rtt: conn.rttMs}, tone: 'warn', action: null}
        : {key: 'liveSignalPoor', tone: 'warn', action: null};
    }
    if (conn?.rttMs != null) {
      return {key: 'liveSignalGood', params: {rtt: conn.rttMs}, tone: 'normal', action: null};
    }
  }
  return null;
}

/**
 * The standby hint under the waveform. Cold standby follows the Audio Engine's wake mode: with
 * `keyword` (the default) only the wake word reconnects, so the hint names it.
 */
export function liveStandbyHint(state: LiveTalkState | null | undefined): {key: ChatTextKey; params?: Record<string, string>} | null {
  if (!state || state.lifecycle === 'closed' || !state.standbyState || state.standbyState === 'active') return null;
  if (state.standbyState === 'hot_standby') return {key: 'liveStandbyHot'};
  return state.wakeMode === 'speech'
    ? {key: 'liveStandbyColdSpeech'}
    : {key: 'liveStandbyColdKeyword', params: {word: state.wakeWord || 'Hey Taku'}};
}

export function formatLiveTemplate(template: string, params?: Record<string, string | number>): string {
  if (!params) return template;
  return Object.entries(params).reduce((acc, [k, v]) => acc.replaceAll(`{${k}}`, String(v)), template);
}
