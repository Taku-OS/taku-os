/**
 * Follows the event bus's open proposals for the chat: reads them through the gateway, joins each
 * with the events that made it due, carries the user's Confirm or Dismiss to the bus, and after a
 * Confirm follows the queued job the task service runs until it ends. "Later" only folds a card on
 * this device: the proposal stays open on the bus, where an Agent sees and can answer it too. It
 * holds no state the bus or the task store does not already have, apart from that fold. Free of
 * React.
 */
import {
  PROPOSAL_TTL_MS, proposalEvents, snoozeUntil,
  type ConfirmReceipt, type DeclineReceipt, type EventProposal, type EventRecord, type EventResult, type EventStatus, type ProposalView,
} from '../model/proactiveEvents.ts';

export interface ProposalBoard {
  views: readonly ProposalView[];
  /** The bus answered the last read. False before the first answer and while it cannot be reached. */
  ready: boolean;
}
export const emptyProposalBoard: ProposalBoard = {views: [], ready: false};

/** A confirmed job is on its way; proposals are waiting; sources are on but quiet; nothing is subscribed. */
export const ACTIVE_POLL_MS = 3000;
export const OPEN_POLL_MS = 8000;
export const QUIET_POLL_MS = 20000;
export const IDLE_POLL_MS = 60000;
/** The log read that finds a proposal's events: the most the bus returns at once. */
export const LOG_LIMIT = 200;

export interface TaskRead {state: string; message: string}

export interface ProposalFollowerHost {
  status(): Promise<EventResult<EventStatus>>;
  proposals(): Promise<EventResult<EventProposal[]>>;
  /** The event log with payloads, newest first. */
  log(limit: number): Promise<EventResult<EventRecord[]>>;
  confirm(taskId: string): Promise<EventResult<ConfirmReceipt>>;
  decline(taskId: string): Promise<EventResult<DeclineReceipt>>;
  /** The task record of a confirmed proposal (the gateway's `readTaskDetail`); rejects when it cannot be read. */
  task(taskId: string): Promise<TaskRead>;
  /** The folds "Later" made on this device, by proposal: the time each one ends. */
  loadSnoozes(): Promise<Record<string, number>>;
  saveSnoozes(snoozes: Record<string, number>): Promise<void>;
  /** Called with every board that differs from the last one. */
  publish(board: ProposalBoard): void;
  /** Clock and timers, replaceable in tests. */
  now?: () => number;
  schedule?: (run: () => void, ms: number) => unknown;
  cancel?: (handle: unknown) => void;
}

export interface ProposalFollower {
  /** Starts reading. While already following it does nothing. */
  follow(): void;
  /** Stops reading. What is known is kept until the next [follow] reads it again. */
  stop(): void;
  /** Runs the proposal: resolves true once the bus queued its job. The bus is read again either way. */
  confirm(taskId: string): Promise<boolean>;
  /** Closes the proposal without running anything: resolves true once the bus declined it. */
  decline(taskId: string): Promise<boolean>;
  /** "Later": folds the card for an hour (less near its expiry). False when it closes too soon to come back to. */
  snooze(taskId: string): boolean;
  /** Unfolds a card "Later" folded. */
  show(taskId: string): void;
  /** Removes the card of a run that failed, once the user has seen it. */
  dismiss(taskId: string): void;
}

interface Job {proposal: EventProposal; phase: 'queued' | 'running' | 'failed'; message: string; misses: number}

export function createProposalFollower(host: ProposalFollowerHost): ProposalFollower {
  const now = host.now ?? (() => Date.now());
  const schedule = host.schedule ?? ((run: () => void, ms: number) => setTimeout(run, ms));
  const cancel = host.cancel ?? ((handle: unknown) => clearTimeout(handle as ReturnType<typeof setTimeout>));
  const open = new Map<string, EventProposal>(), jobs = new Map<string, Job>();
  const sending = new Map<string, 'confirming' | 'declining'>(), refused = new Map<string, 'confirm' | 'decline'>();
  const known = new Map<string, EventRecord>(), lookedUp = new Set<string>();
  let snoozes: Record<string, number> = {}, snoozesLoaded = false;
  let ttl = PROPOSAL_TTL_MS, subscribed = false, unsupported = false, ready = false, misses = 0;
  // What the chat starts from (emptyProposalBoard): a bus with nothing to show publishes nothing.
  let following = false, generation = 0, timer: unknown, published = JSON.stringify([false, []]);

  const view = (proposal: EventProposal, phase: ProposalView['phase'], message = ''): ProposalView => {
    const until = snoozes[proposal.taskId] ?? 0;
    return {taskId: proposal.taskId, threadId: proposal.threadId, binding: proposal.binding, createdAt: proposal.createdAt, expiresAt: proposal.createdAt + ttl,
      ...proposalEvents(proposal, known), phase, snoozedUntil: phase === 'open' && until > now() ? until : 0, refused: refused.get(proposal.taskId) ?? '', message};
  };

  const emit = () => {
    const views = [...[...open.values()].map(proposal => view(proposal, sending.get(proposal.taskId) ?? 'open')),
      ...[...jobs.values()].map(job => view(job.proposal, job.phase, job.message))];
    const signature = JSON.stringify([ready, views.map(item => [item.taskId, item.phase, item.snoozedUntil, item.refused, item.message, item.events.map(event => event.id), item.missing, item.binding.revision])]);
    if (signature === published) return;
    published = signature;
    host.publish({views, ready});
  };

  const saveSnoozes = () => { void host.saveSnoozes({...snoozes}).catch(() => {}); };
  /** Folds of proposals that closed, and folds whose hour is over, are forgotten. */
  const pruneSnoozes = () => {
    const kept = Object.fromEntries(Object.entries(snoozes).filter(([taskId, until]) => open.has(taskId) && until > now()));
    if (Object.keys(kept).length === Object.keys(snoozes).length) return;
    snoozes = kept;
    saveSnoozes();
  };

  /** One log read for the events no earlier read returned. Events that already left the log are not asked for twice. */
  const readEvents = async (run: number): Promise<void> => {
    const wanted = [...open.values()].flatMap(proposal => proposal.eventIds).filter(id => !known.has(id) && !lookedUp.has(id));
    if (!wanted.length) return;
    const log = await host.log(LOG_LIMIT);
    if (run !== generation || !log.ok) return;
    for (const event of log.value) known.set(event.id, event);
    for (const id of wanted) lookedUp.add(id);
    // Only the events of proposals still open are kept: the log holds other apps' content.
    const needed = new Set([...open.values(), ...[...jobs.values()].map(job => job.proposal)].flatMap(proposal => proposal.eventIds));
    for (const id of [...known.keys()]) if (!needed.has(id)) known.delete(id);
    for (const id of [...lookedUp]) if (!needed.has(id)) lookedUp.delete(id);
  };

  const readProposals = async (run: number): Promise<void> => {
    const result = await host.proposals();
    if (run !== generation) return;
    if (!result.ok) {
      if (result.code === 'UNSUPPORTED') unsupported = true;
      // One missed read keeps what was known; a second in a row means it no longer is.
      if (unsupported || ++misses >= 2) { open.clear(); ready = false; }
      return;
    }
    misses = 0;
    ready = true;
    const listed = new Set(result.value.map(proposal => proposal.taskId));
    for (const taskId of [...open.keys()]) if (!listed.has(taskId)) { open.delete(taskId); sending.delete(taskId); refused.delete(taskId); }
    // A proposal this device just confirmed can still be listed by a read that started before it.
    for (const proposal of result.value) if (!jobs.has(proposal.taskId)) open.set(proposal.taskId, proposal);
    pruneSnoozes();
    await readEvents(run);
  };

  /** With nothing open, one cheap status read says whether there is anything to list at all. */
  const readStatus = async (run: number): Promise<boolean> => {
    const status = await host.status();
    if (run !== generation) return false;
    if (!status.ok) {
      if (status.code === 'UNSUPPORTED') unsupported = true;
      subscribed = false;
      ready = false;
      return false;
    }
    ttl = status.value.limits.proposalTtlMs;
    subscribed = status.value.bindings > 0 || status.value.openProposals > 0;
    ready = true;
    return status.value.openProposals > 0;
  };

  const readJobs = async (run: number): Promise<void> => {
    for (const [taskId, job] of [...jobs]) {
      if (job.phase === 'failed') continue;
      let read: TaskRead;
      try {
        read = await host.task(taskId);
      } catch {
        if (run !== generation) return;
        // The record of a job the bus queued is not readable: after a second miss nothing is claimed about it.
        if (++job.misses >= 2) jobs.delete(taskId);
        continue;
      }
      if (run !== generation) return;
      job.misses = 0;
      if (read.state === 'failed') { job.phase = 'failed'; job.message = read.message; }
      else if (read.state === 'running') job.phase = 'running';
      // Its reply, its question or its cancellation is in the conversation now.
      else if (read.state !== 'queued') jobs.delete(taskId);
    }
  };

  const delay = (): number => {
    const base = jobs.size && [...jobs.values()].some(job => job.phase !== 'failed') ? ACTIVE_POLL_MS : open.size ? OPEN_POLL_MS : subscribed ? QUIET_POLL_MS : IDLE_POLL_MS;
    // A fold that ends before the next read unfolds on time.
    const unfold = Math.min(...Object.values(snoozes).filter(until => until > now()).map(until => until - now() + 50), Infinity);
    return Math.max(50, Math.min(base, unfold));
  };

  const cycle = async (run: number): Promise<void> => {
    if (!snoozesLoaded) {
      snoozesLoaded = true;
      try { snoozes = {...snoozes, ...await host.loadSnoozes()}; } catch { /* Folds are a convenience: without them every card shows. */ }
      if (run !== generation) return;
    }
    try {
      // An Assistant without the `events` action is not asked again until the chat comes back.
      if (!unsupported) {
        if (open.size > 0 || await readStatus(run)) await readProposals(run);
        else if (run === generation && ready) { open.clear(); pruneSnoozes(); }
      }
      if (run !== generation) return;
      await readJobs(run);
    } catch {
      // A host that throws instead of answering is one missed read: the next round asks again.
    }
    if (run !== generation) return;
    emit();
    timer = schedule(() => { void cycle(run); }, delay());
  };

  const halt = () => {
    generation++;
    if (timer !== undefined) cancel(timer);
    timer = undefined;
  };
  /** Reads again now, so the board shows what is actually true after an action. */
  const kick = () => {
    if (!following) return;
    halt();
    void cycle(generation);
  };

  const answer = async (taskId: string, kind: 'confirm' | 'decline'): Promise<boolean> => {
    const proposal = open.get(taskId);
    if (!proposal || sending.has(taskId)) return false;
    sending.set(taskId, kind === 'confirm' ? 'confirming' : 'declining');
    refused.delete(taskId);
    emit();
    let result: EventResult<ConfirmReceipt | DeclineReceipt>;
    try { result = kind === 'confirm' ? await host.confirm(taskId) : await host.decline(taskId); }
    catch { result = {ok: false, code: 'OPERATION_FAILED', message: 'OPERATION_FAILED'}; }
    sending.delete(taskId);
    if (result.ok) {
      open.delete(taskId);
      if (kind === 'confirm') jobs.set(taskId, {proposal, phase: 'queued', message: '', misses: 0});
    } else if (result.code === 'CLOSED' || result.code === 'NOT_FOUND') {
      // Answered somewhere else, or expired: it is no longer this card's to answer.
      open.delete(taskId);
    } else refused.set(taskId, kind);
    pruneSnoozes();
    emit();
    kick();
    return result.ok;
  };

  return {
    follow() {
      if (following) return;
      following = true;
      unsupported = false;
      halt();
      void cycle(generation);
    },
    stop() {
      following = false;
      halt();
    },
    confirm: taskId => answer(taskId, 'confirm'),
    decline: taskId => answer(taskId, 'decline'),
    snooze(taskId) {
      const proposal = open.get(taskId);
      if (!proposal || sending.has(taskId)) return false;
      const until = snoozeUntil(now(), proposal.createdAt + ttl);
      if (!until) return false;
      snoozes = {...snoozes, [taskId]: until};
      saveSnoozes();
      emit();
      kick();
      return true;
    },
    show(taskId) {
      if (!(taskId in snoozes)) return;
      snoozes = Object.fromEntries(Object.entries(snoozes).filter(([id]) => id !== taskId));
      saveSnoozes();
      emit();
    },
    dismiss(taskId) {
      if (jobs.get(taskId)?.phase !== 'failed') return;
      jobs.delete(taskId);
      emit();
    },
  };
}
