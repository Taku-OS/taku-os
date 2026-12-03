/** The one sentence a failed bridge call shows, shared by the Panel, the session page and its sheets. */
import {BridgeError} from './client.ts';

export function actionError(error: unknown): string {
  const code = error instanceof BridgeError ? error.code : '';
  if (code === 'UNREACHABLE' || code === 'TIMEOUT') return 'Your environment didn’t answer';
  if (code === 'UNAUTHORIZED') return 'No longer paired with this environment';
  if (code === 'NO_PENDING_APPROVAL' || code === 'NO_PENDING_QUESTION') return 'Already handled';
  return error instanceof Error && error.message ? error.message : 'That didn’t go through';
}
