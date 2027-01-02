import type {TaskStatus} from '../model/taskStatus.ts';

/**
 * Taku Bot's state at the top of the sidebar (TakuBotAvatar): the main conversation (TAKU) working,
 * holding a reply the user has not read, or neither. Pure, for tests.
 *
 * - On TAKU's own page its open session is live: [running] is working; the list covers the rest.
 * - Until that session has loaded, and elsewhere (a Task's page), the list says what TAKU was doing
 *   when it was last read; while the sidebar is open TAKU's status is also followed ([live]), which is
 *   newer, so the badge leaves "working" as the turn ends instead of when the sidebar is next opened
 *   (R02), and stays while the open conversation changes to or from TAKU. The unread reply comes with
 *   the list read that ending triggers.
 */
export function takuBotState({isMainChat, running, listed, live}: {
  isMainChat: boolean;
  /** What TAKU's open session says; undefined while there is none, or its state has not arrived. */
  running?: boolean;
  listed?: {working?: boolean; unread?: boolean} | null;
  live?: TaskStatus;
}): 'idle' | 'working' | 'message' {
  const working = running === undefined && live ? live === 'inProgress' || live === 'needsYou' : running || !!listed?.working;
  if (working) return 'working';
  return !isMainChat && listed?.unread ? 'message' : 'idle';
}
