import type {ChatTextKey} from './chatText';
import type {LiveCapabilities, LiveTalkState} from './useLiveTalk';

export type LiveVideoSource = 'none' | 'screen';

/** The video button toggles screen sharing on and off. */
export function nextVideoSource(current: LiveVideoSource): LiveVideoSource {
  return current === 'none' ? 'screen' : 'none';
}

/** Single capability declaration: screen sharing is supported when the provider declares it (MOSS-Live). */
export function liveVideoSupported(
  provider: string | null | undefined,
  lifecycle: string | undefined,
  _muted: boolean | undefined = false,
  source: LiveVideoSource = 'none',
  capabilities?: LiveCapabilities | null,
): boolean {
  const capable = capabilities ? capabilities.screenShare : provider === 'moss-live';
  return capable && (source === 'screen' || lifecycle === 'active');
}

/** Accessibility label key describing what the next press does. */
export function liveVideoLabel(current: LiveVideoSource, supported: boolean) {
  if (!supported) return 'liveVideoUnavailable' as const;
  return current === 'none' ? 'liveVideoShareScreen' as const : 'liveVideoStop' as const;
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

export type LiveToastInfo = {
  key: ChatTextKey;
  /** Tap to fix: the fal key card, Taku Audio, or the Taku AI page holding "Allow assistant screenshots". */
  action: 'fal' | 'audioSettings' | 'screenshotSettings' | null;
};

/** Maps Live Talk error codes to short iOS-style pill toast copy + optional tap-to-fix target (Spec B 2.1/2.2). */
export function liveToastForError(
  error: string | null | undefined,
  setup?: 'fal' | null,
): LiveToastInfo | null {
  if (setup === 'fal') return {key: 'liveFalKeyMissing', action: 'fal'};
  if (!error) return null;
  switch (error) {
    case 'PERMISSION_DENIED':
    case 'MIC_PERMISSION_DENIED':
      return {key: 'liveErrPermission', action: 'audioSettings'};
    // Neither is a missing permission (TAKU-587): sending the user to grant it led them astray.
    case 'FOREGROUND_REQUIRED':
      return {key: 'liveErrForeground', action: null};
    case 'RESOURCE_BUSY':
      return {key: 'liveErrBusy', action: null};
    case 'PROVIDER_BILLING':
      return {key: 'liveErrBilling', action: 'audioSettings'};
    case 'PROVIDER_AUTH_FAILED':
      return {key: 'liveErrAuth', action: 'audioSettings'};
    case 'PROVIDER_NOT_CONFIGURED':
    case 'PROVIDER_REMOVED':
      return {key: 'liveErrNotConfigured', action: 'audioSettings'};
    case 'PROVIDER_REJECTED':
      return {key: 'liveErrRejected', action: 'audioSettings'};
    case 'PROVIDER_RATE_LIMITED':
      return {key: 'liveErrRateLimited', action: null};
    case 'CONNECT_TIMEOUT':
      return {key: 'liveErrTimeout', action: null};
    case 'NETWORK_FAILED':
    case 'PROVIDER_DISCONNECTED':
    case 'SESSION_EXPIRED':
      return {key: 'liveErrNetwork', action: null};
    case 'DEVICE_LOCKED':
      return {key: 'liveErrLocked', action: null};
    case 'SCREEN_SHARE_DISABLED':
    case 'SCREENSHOTS_OFF':
      return {key: 'liveScreenShareDisabled', action: 'screenshotSettings'};
    case 'VIDEO_UNSUPPORTED':
      return {key: 'liveVideoUnavailable', action: null};
    default:
      return {key: 'liveFailed', action: null};
  }
}

/** Returns whether a LiveTalkState represents a screen-share error toast worth surfacing. */
export function liveVideoErrorToast(state: LiveTalkState | null | undefined): LiveToastInfo | null {
  const video = state?.video;
  if (!video) return null;
  const isError = video.phase === 'error' || (video.source === 'none' && !!video.reason);
  if (!isError || !video.reason) return null;
  if (video.reason === 'PERMISSION_DENIED') return {key: 'liveVideoPermissionDenied', action: null};
  if (video.reason === 'SCREEN_SHARE_DISABLED' || video.reason === 'SCREENSHOTS_OFF') {
    return {key: 'liveScreenShareDisabled', action: 'screenshotSettings'};
  }
  return {key: 'liveVideoFailed', action: null};
}
