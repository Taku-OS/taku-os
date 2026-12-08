import type {LiveTalkState} from './useLiveTalk';

/**
 * Entering the Live Talk page (opening it, returning to the foreground, switching to its chat) wakes
 * a cold standby once, so the user who comes back can just talk. An entry stays pending until a
 * snapshot decides it: `wake` for a cold, unmuted, unlocked session; `wait` while there is no
 * snapshot yet or the phone is still locked; `skip` for anything else. `wake` and `skip` end the
 * entry, so a session that falls back into cold standby while the page stays open is not woken again.
 */
export function settleEntryWake(state: LiveTalkState | null | undefined): 'wait' | 'wake' | 'skip' {
  if (!state) return 'wait';
  if (state.lifecycle === 'closed' || state.standbyState !== 'cold_standby' || state.muted) return 'skip';
  return state.lockScreenMode ? 'wait' : 'wake';
}
