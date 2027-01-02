/**
 * Carries out what the user does to a Task in the sidebar: the change shows at once (model/taskEdits),
 * goes to the broker, and stays or is taken back by its answer. An archive waits a moment before it
 * goes, since the broker starts cleaning up as soon as it has it: until then it can be undone, and
 * an app that dies has archived nothing. Free of React.
 */
import type {RemovalOutcome, RemovalTarget} from '../native/sessionRemovals.ts';
import type {ThreadSummary} from '../model/session.ts';
import type {TaskEdit, TaskEdits} from '../model/taskEdits.ts';
import type {TaskWork} from '../model/taskStatus.ts';

/** How long an archived Task can be taken back. */
export const UNDO_MS = 6000;
/** How long until a request the broker is not known to be done with is asked about again: each time twice as long, up to the broker's own retry. */
export const RECHECK_MS = 5000, RECHECK_MAX_MS = 30_000;
/** Why an archive that waited did not happen: its Task is at work again, nobody can say whether it is, or the broker did not take it. */
export type ArchiveRefusal = 'atWork' | 'unconfirmed' | 'failed';
/** The broker's own word on that, for a Task that started after it was asked about. */
const REFUSALS: Readonly<Record<string, ArchiveRefusal>> = {THREAD_BUSY: 'atWork', THREAD_QUEUED: 'atWork', SESSION_IDLE_UNCONFIRMED: 'unconfirmed'};
const refusalOf = (problem: unknown): ArchiveRefusal => REFUSALS[String((problem as {code?: unknown} | null)?.code)] ?? 'failed';

/** A request the broker durably took. Neither rejects. */
export interface Removal {
  /** What became of it, watched closely for a while: `pending` when that was not enough. */
  done: Promise<RemovalOutcome>;
  /** Asks once more. */
  check: () => Promise<RemovalOutcome>;
}

export interface TaskEditorHost {
  /** Resolves once the broker saved it. */
  pin: (id: string, pinned: boolean) => Promise<unknown>;
  /** Resolves once the broker durably took the request, which it then carries out. It takes an archive only while nothing runs or waits in the Task. */
  submit: (id: string, target: RemovalTarget) => Promise<Removal>;
  /** Whether Taku is working in the Task right now; rejects when it cannot be asked. */
  work: (id: string) => Promise<TaskWork>;
  /** Shows TAKU in place of the Task when that is the open conversation. */
  leave: (id: string) => void;
  /** The broker carried [edits] out: they belong to the lists themselves now, which are then read again. */
  confirm: (edits: TaskEdits) => void;
  /** The broker did something else than it was asked, or may have: both lists are read again. */
  reread: () => void;
  /** Called with every change of the edits still lying over the lists; [undoable] is the Task whose archive can be undone, '' for none. */
  publish: (edits: TaskEdits, undoable: string) => void;
  /** An archive that had waited did not happen: its Task is back in the list. */
  refused: (reason: ArchiveRefusal) => void;
  /** Timers, replaceable in tests. */
  schedule?: (run: () => void, ms: number) => unknown;
  cancel?: (handle: unknown) => void;
}

export interface TaskEditor {
  /** One after the other for the same Task. Rejects when the broker did not save it; the Task is then where the broker last had it. */
  pin(id: string, pinned: boolean): Promise<void>;
  /** Moves the Task to the archived ones and archives it after [UNDO_MS]; the archive before it, if still waiting, goes now. */
  archive(task: ThreadSummary): void;
  /** Takes back the archive still waiting: its Task is in the list again. The open conversation stays the one it is. */
  undoArchive(): void;
  /** Sends the archive still waiting, if any, now. */
  settleArchive(): Promise<void>;
  /** Moves an archived Task back to the others. Rejects when the broker did not take the request; it then stays archived. */
  restore(task: ThreadSummary): Promise<void>;
  /**
   * The restore of a Task that is not known to have ended, from the moment it was asked for: the Task is
   * among the others by then, but takes messages only once this says `reached`. Rejects like [restore].
   */
  restoring(id: string): Promise<RemovalOutcome> | undefined;
  /** Deletes the Task. Rejects when the broker did not take the request; the Task then stays. */
  remove(id: string): Promise<void>;
}

export function createTaskEditor(host: TaskEditorHost): TaskEditor {
  const schedule = host.schedule ?? ((run: () => void, ms: number) => setTimeout(run, ms));
  const cancel = host.cancel ?? ((handle: unknown) => clearTimeout(handle as ReturnType<typeof setTimeout>));
  let edits: TaskEdits = {}, waiting: {id: string; edit: TaskEdit; timer: unknown} | null = null;
  /**
   * The last request for each Task, until the broker has answered whether it takes it and until it is
   * done with it. Archiving and restoring one wait for the second: they take effect in the order the user
   * did them, and the broker takes no restore while it archives. Deleting it, which the user watches in
   * its dialog, waits only for the first: a deletion takes the place of whatever the broker is still at.
   */
  const unanswered = new Map<string, Promise<void>>(), underway = new Map<string, Promise<void>>();
  /** The Tasks whose deletion the broker took: nothing asked for one before it matters any more. */
  const deleted = new Set<string>();
  const restores = new Map<string, Promise<RemovalOutcome>>();
  const pins = new Map<string, Promise<void>>();
  const publish = () => host.publish(edits, waiting?.id ?? '');
  const hold = (id: string, edit: TaskEdit): TaskEdit => {
    edits = {...edits, [id]: edit};
    return edit;
  };
  /** Lifts [edit] off, unless the user has done something else to that Task since. */
  const release = (id: string, edit: TaskEdit) => {
    if (edits[id] === edit) edits = Object.fromEntries(Object.entries(edits).filter(([other]) => other !== id));
    publish();
  };
  /** Keeps [end] as the last of its Task's [requests] until it is over. */
  const until = <T>(requests: Map<string, Promise<T>>, id: string, end: Promise<T>) => {
    requests.set(id, end);
    const over = () => { if (requests.get(id) === end) requests.delete(id); };
    end.then(over, over);
  };
  const settled = async ({done, check}: Removal): Promise<RemovalOutcome> => {
    let outcome = await done;
    for (let wait = RECHECK_MS; outcome === 'pending'; wait = Math.min(2 * wait, RECHECK_MAX_MS)) {
      await new Promise<void>(resolve => { schedule(resolve, wait); });
      outcome = await check();
    }
    return outcome;
  };
  /** Sends a request; [taken] gives its edit once the broker took it. The broker lists the Task nowhere until it is done: the edit stands in for it. */
  const send = (id: string, target: RemovalTarget, taken: () => TaskEdit) => {
    const sent = host.submit(id, target).then(removal => {
      const edit = taken();
      return {done: settled(removal).then(outcome => {
        // What was asked for before a deletion can be heard of after it.
        const carriedOut = outcome === 'reached' && (target === 'delete' || !deleted.has(id));
        if (carriedOut) host.confirm({[id]: edit});
        release(id, edit);
        if (!carriedOut) host.reread();
        return outcome;
      })};
    }, refused => {
      // The broker can fail to answer for a request it carries out nonetheless.
      host.reread();
      throw refused;
    });
    until(unanswered, id, sent.then(() => {}, () => {}));
    until(underway, id, sent.then(({done}) => done).then(() => {}, () => {}));
    return sent;
  };
  const stopWaiting = () => {
    const archive = waiting;
    if (archive) cancel(archive.timer);
    waiting = null;
    return archive;
  };
  const settleArchive = async () => {
    const archive = stopWaiting();
    if (!archive) return;
    const {id, edit} = archive;
    publish();
    const wanted = () => edits[id] === edit;
    const refuse = (reason: ArchiveRefusal) => {
      if (!wanted()) return;
      release(id, edit);
      host.refused(reason);
    };
    try {
      while (underway.has(id)) await underway.get(id);
      const work = await host.work(id).catch((): TaskWork => 'unknown');
      // Its deletion may have gone out while it was asked.
      while (unanswered.has(id)) await unanswered.get(id);
      if (!wanted()) return;
      // The menu offers Archive for a Task at rest; one that may have started again keeps running instead.
      if (work === 'idle') await send(id, 'archive', () => edit);
      else refuse(work === 'busy' ? 'atWork' : 'unconfirmed');
    } catch (problem) { refuse(refusalOf(problem)); }
  };
  const undoArchive = () => {
    const archive = stopWaiting();
    if (!archive) return;
    release(archive.id, archive.edit);
  };
  return {
    async pin(id, pinned) {
      const edit = hold(id, {kind: 'pin', pinned}), write = () => host.pin(id, pinned), before = pins.get(id);
      publish();
      const saved = before ? before.then(write) : write();
      until(pins, id, saved.then(() => {}, () => {}));
      try {
        await saved;
        host.confirm({[id]: edit});
        release(id, edit);
      } catch (refused) {
        release(id, edit);
        host.reread();
        throw refused;
      }
    },
    archive(task) {
      const {id} = task;
      void settleArchive();
      // Archiving ends the pin.
      const edit = hold(id, {kind: 'archive', thread: {...task, pinnedToTop: false}});
      waiting = {id, edit, timer: schedule(() => { void settleArchive(); }, UNDO_MS)};
      host.leave(id);
      publish();
    },
    undoArchive,
    settleArchive,
    async restore(task) {
      const {id} = task;
      if (waiting?.id === id) { undoArchive(); return; }
      const edit = hold(id, {kind: 'restore', thread: task});
      const sent = (async () => {
        while (underway.has(id)) await underway.get(id);
        return deleted.has(id) ? {done: Promise.resolve<RemovalOutcome>('superseded')} : send(id, 'restore', () => edit);
      })();
      // Known before the Task is seen among the others, where a message can be sent to it.
      until(restores, id, sent.then(({done}) => done));
      publish();
      try { await sent; }
      catch (refused) {
        release(id, edit);
        throw refused;
      }
    },
    restoring: id => restores.get(id),
    async remove(id) {
      while (unanswered.has(id)) await unanswered.get(id);
      await send(id, 'delete', () => {
        deleted.add(id);
        if (waiting?.id === id) stopWaiting();
        const edit = hold(id, {kind: 'delete'});
        publish();
        host.leave(id);
        return edit;
      });
    },
  };
}
