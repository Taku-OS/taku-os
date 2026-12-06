/** The one sentence a failed bridge call shows, shared by the Panel, the session page and its sheets. */
import {BridgeError} from './client.ts';

export const relayErrorText: Record<string, string> = {
  ERR_NOT_SIGNED_IN: 'Sign in to Taku Credits to continue.',
  ERR_RELAY_SIGN_IN: 'Your Taku session needs a new sign-in.',
  ERR_SESSION_REPLACED: 'The Taku account changed. Review the pairing code again.',
  ERR_INVALID_REQUEST: 'Check the pairing code or the details you entered.',
  PAIRING_NOT_FOUND: 'That pairing code expired or was already used. Get a new code on the desktop.',
  MACHINE_LIMIT_REACHED: 'You’ve reached the desktop limit. Unlink an environment or upgrade your plan.',
  MACHINE_OFFLINE: 'This environment is offline. Start Taku Relay on the desktop and try again.',
  MACHINE_REVOKED: 'This environment has been unlinked.',
  MACHINE_SUSPENDED: 'Taku Relay has suspended this environment.',
  MACHINE_SIGNATURE_MISSING: 'Taku couldn’t verify the desktop. Refresh the list before trying again.',
  MACHINE_SIGNATURE_INVALID: 'Taku couldn’t verify the desktop. Refresh the list before trying again.',
  TARGET_NOT_FOUND: 'This environment hasn’t shared this service through Taku Relay.',
  CLIENT_KEY_NOT_FOUND: 'This phone’s Relay key was removed. Sign out and back in to register a new key.',
  ERR_CLOCK_SKEW: 'Turn on automatic date and time, then try again.',
  ERR_REPLAY_DETECTED: 'Taku rejected a repeated request. Check the current state before trying again.',
  ERR_UNAUTHORIZED: 'The Relay session ended. Reopen the desktop and try again.',
  ERR_FORBIDDEN_TARGET: 'This Relay session can’t access that service.',
  RATE_LIMITED: 'Too many attempts. Wait before trying another code.',
  SLOW_DOWN: 'Too many attempts. Wait before trying another code.',
  PREVIEW_POLICY_REQUIRED: 'Enable the preview security policy on the desktop.',
};

export function actionError(error: unknown): string {
  const code = error instanceof BridgeError ? error.code : '';
  if (relayErrorText[code]) return relayErrorText[code];
  if (code === 'UNREACHABLE' || code === 'TIMEOUT') return 'Your environment didn’t answer';
  if (code === 'UNAUTHORIZED') return 'No longer paired with this environment';
  if (code === 'NO_PENDING_APPROVAL' || code === 'NO_PENDING_QUESTION') return 'Already handled';
  return error instanceof Error && error.message ? error.message : 'That didn’t go through';
}
