import {useEffect, useState} from 'react';
import {callAgent, gatewayLoad} from '../native/agent';
import {retryWhileBusy} from '../native/gatewayLoad';
import type {Json, SessionView} from '../model/session';
import {emptyTaskBoard, sessionTaskState, type TaskBoard, type TaskState} from '../model/taskStatus';
import {createTaskFollower} from './taskFollower';

/**
 * The status board of the Tasks TAKU's main page shows.
 *
 * [ids] are the Tasks to follow, newest first; they are read only while [following], which is while
 * the main conversation is on screen and has finished loading. [session] is the open conversation:
 * when it is one of those Tasks, its live state goes onto the board directly, so returning to TAKU
 * never shows that Task as it was before the visit. A session whose state has not arrived says
 * nothing: what the board knows stays.
 */
export function useTaskStatuses(ids: readonly string[], following: boolean, session: SessionView | null): {
  board: TaskBoard;
  /** Sends a choice made in the main stream to that Task; resolves false when it was not accepted. */
  answer: (threadId: string, key: string, label: string, response: Json) => Promise<boolean>;
  /** What one Task is doing right now, on the board or not; null when the runtime cannot say. */
  check: (threadId: string) => Promise<TaskState | null>;
} {
  const [board, setBoard] = useState<TaskBoard>(emptyTaskBoard);
  const [follower] = useState(() => createTaskFollower({
    // Nobody waits on the board's reads: they go when the open conversation leaves the gateway room.
    read: async (threadId, awaited) => {
      if (!awaited) await gatewayLoad.quiet();
      return callAgent('readSession', {threadId, statusOnly: true});
    },
    // The user is waiting on this one. BUSY means the gateway refused it whole, so it is sent again.
    answer: (threadId, key, response) => retryWhileBusy(() => callAgent('answer', {threadId, key, response})),
    publish: setBoard,
  }));
  // The list is a new array on every thread refresh; only a change of its IDs restarts the round.
  const followed = ids.join('\n');
  useEffect(() => {
    if (!following) return;
    follower.follow(followed ? followed.split('\n') : []);
    return () => follower.stop();
  }, [follower, following, followed]);
  // Said again to a round that has just begun to follow it.
  useEffect(() => {
    const state = session && sessionTaskState(session);
    if (state) follower.observe(session.id, state);
  }, [follower, session, following, followed]);
  return {board, answer: follower.answer, check: follower.check};
}
