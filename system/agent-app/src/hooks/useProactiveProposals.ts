import {useEffect, useRef, useState} from 'react';
import AsyncStorage from '@react-native-async-storage/async-storage';
import {callAgent, gatewayLoad} from '../native/agent';
import {createEventsRepository} from '../native/proactive';
import {createProposalFollower, emptyProposalBoard, type ProposalBoard, type ProposalFollower, type TaskRead} from './proposalFollower';

/** "Later" folds, by proposal: when each one ends. This device's view only; the bus holds the proposals. */
const SNOOZES = 'taku.agent.proactiveSnoozes.v1';

async function loadSnoozes(): Promise<Record<string, number>> {
  const stored = await AsyncStorage.getItem(SNOOZES);
  const value: unknown = stored ? JSON.parse(stored) : {};
  if (!value || typeof value !== 'object' || Array.isArray(value)) return {};
  return Object.fromEntries(Object.entries(value).filter((entry): entry is [string, number] => /^\d{1,19}$/.test(entry[0]) && typeof entry[1] === 'number' && Number.isFinite(entry[1])));
}

/**
 * What the event bus holds for the user, for the chat's cards. While [working], the conversation may
 * make a schedule that asks for a grant, so the bus is read more closely; each time [ended] changes, a
 * call that may have made or changed one has ended, and the bus is read at once.
 *
 * They are read only while [following], which is while a conversation is on screen and has loaded.
 * Nobody waits on these reads, so each goes when the open conversation leaves the gateway room; a
 * Confirm or a Dismiss is the user's own action and goes at once.
 */
export function useProactiveProposals(following: boolean, working: boolean, ended: string): {board: ProposalBoard} & Pick<ProposalFollower, 'confirm' | 'decline' | 'snooze' | 'show' | 'dismiss'> {
  const [board, setBoard] = useState<ProposalBoard>(emptyProposalBoard);
  const [follower] = useState(() => {
    const repository = createEventsRepository();
    const quiet = async <T,>(read: () => Promise<T>): Promise<T> => { await gatewayLoad.quiet(); return read(); };
    return createProposalFollower({
      status: () => quiet(() => repository.status()),
      waiting: () => quiet(() => repository.waiting()),
      log: limit => quiet(() => repository.log(limit, true)),
      authorize: repository.authorize,
      confirm: repository.confirm,
      decline: repository.decline,
      acknowledge: repository.acknowledge,
      task: taskId => quiet(() => callAgent<TaskRead>('readTaskDetail', {taskId})),
      loadSnoozes,
      saveSnoozes: snoozes => AsyncStorage.setItem(SNOOZES, JSON.stringify(snoozes)),
      publish: setBoard,
    });
  });
  useEffect(() => {
    if (!following) return;
    follower.follow();
    return () => follower.stop();
  }, [follower, following]);
  useEffect(() => { follower.attend(working); }, [follower, working]);
  const seen = useRef(ended);
  useEffect(() => {
    if (seen.current === ended) return;
    seen.current = ended;
    follower.refresh();
  }, [follower, ended]);
  return {board, confirm: follower.confirm, decline: follower.decline, snooze: follower.snooze, show: follower.show, dismiss: follower.dismiss};
}
