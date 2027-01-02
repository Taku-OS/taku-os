/**
 * Follows what the event bus holds for the user, for the chat: proposals that are due, schedules that
 * ask for a grant, and runs that stopped because they need the user. It reads them through the
 * gateway, joins each with the events that made it due, carries the user's answer to the bus, and
 * after a Confirm follows the queued job the task service runs until it ends. "Later" only folds a card on
 * this device: the proposal stays open on the bus, where an Agent sees and can answer it too. It
 * holds no state the bus or the task store does not already have, apart from that fold. Free of
 * React.
 */
import {
  grantId, PROPOSAL_TTL_MS, proposalEvents, snoozeUntil,
  type BlockedReason, type BlockedRun, type EventBinding, type EventProposal, type EventRecord, type EventResult, type EventStatus, type EventWaiting,
  type GrantReach, type ProactiveEventsRepository, type ProposalView,
} from '../model/proactiveEvents.ts';

export interface ProposalBoard {
  views: readonly ProposalView[];
  /** The bus answered the last read. False before the first answer and while it cannot be reached. */
  ready: boolean;
}
export const emptyProposalBoard: ProposalBoard = {views: [], ready: false};

/** A confirmed job is on its way; the user is asked something, or a conversation that may ask is at work; sources are on but quiet; nothing is subscribed. */
export const ACTIVE_POLL_MS = 3000;
export const OPEN_POLL_MS = 8000;
export const QUIET_POLL_MS = 20000;
export const IDLE_POLL_MS = 60000;
/** The log read that finds a proposal's events: the most the bus returns at once. */
export const LOG_LIMIT = 200;

export interface TaskRead {state: string; message: string; messageCode?: string; messageDetail?: string}

export interface ProposalFollowerHost extends Pick<ProactiveEventsRepository, 'authorize' | 'confirm' | 'decline' | 'acknowledge'> {
  status(): Promise<EventResult<EventStatus>>;
  waiting(): Promise<EventResult<EventWaiting>>;
  /** The event log with payloads, newest first. */
  log(limit: number): Promise<EventResult<EventRecord[]>>;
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
  /** Whether a conversation that can make schedules is at work: its question is then looked for closely, and once more when it ends. */
  attend(active: boolean): void;
  /** Something that may have left the user a question just ended: reads now, whatever the pace. */
  refresh(): void;
  /**
   * The user's yes to the card as it was drawn: runs a proposal, `once` or with its schedule from now on
   * (`always`); allows the schedule of a card that has no run to start. Resolves true once the bus took
   * it, and the bus is read again either way. A card whose question no longer stands sends nothing.
   */
  confirm(shown: ProposalView, reach: GrantReach): Promise<boolean>;
  /** Closes the card without running anything: resolves true once the bus took the no. */
  decline(shown: ProposalView): Promise<boolean>;
  /** "Later": folds the card for an hour (less near its expiry). False when it closes too soon to come back to. */
  snooze(taskId: string): boolean;
  /** Unfolds a card "Later" folded. */
  show(taskId: string): void;
  /** Removes the card of a run that failed or was blocked, once the user has seen it. */
  dismiss(taskId: string): void;
}

interface Job {proposal: EventProposal; phase: 'queued' | 'running' | 'failed' | 'blocked'; reason: BlockedReason | null; misses: number}
const ended = (job: Job) => job.phase === 'failed' || job.phase === 'blocked';

export function createProposalFollower(host: ProposalFollowerHost): ProposalFollower {
  const now = host.now ?? (() => Date.now());
  const schedule = host.schedule ?? ((run: () => void, ms: number) => setTimeout(run, ms));
  const cancel = host.cancel ?? ((handle: unknown) => clearTimeout(handle as ReturnType<typeof setTimeout>));
  const open = new Map<string, EventProposal>(), jobs = new Map<string, Job>();
  const grants = new Map<string, EventBinding>(), blocked = new Map<string, BlockedRun>();
  /** Runs put off on the bus. They show no card, and still are what their bindings ask next. */
  const held = new Map<string, EventProposal>();
  // By binding: whichever card of it is on screen, it has one question and takes one answer at a time.
  const sending = new Map<string, 'confirming' | 'declining'>(), refused = new Map<string, 'confirm' | 'decline'>();
  const known = new Map<string, EventRecord>(), lookedUp = new Set<string>();
  let snoozes: Record<string, number> = {}, snoozesLoaded = false;
  let ttl = PROPOSAL_TTL_MS, subscribed = false, unsupported = false, ready = false, misses = 0;
  // What the chat starts from (emptyProposalBoard): a bus with nothing to show publishes nothing.
  let following = false, attending = false, generation = 0, timer: unknown, published = JSON.stringify([false, []]);

  const expiresAt = (proposal: EventProposal): number => proposal.proposedAt + ttl;
  const view = (proposal: EventProposal, phase: ProposalView['phase'], reason: BlockedReason | null = null): ProposalView => {
    const until = snoozes[proposal.taskId] ?? 0;
    return {id: proposal.taskId, kind: 'wake', threadId: proposal.threadId, binding: proposal.binding, createdAt: proposal.createdAt, expiresAt: expiresAt(proposal),
      ...proposalEvents(proposal, known), phase, snoozedUntil: phase === 'open' && until > now() ? until : 0, refused: refused.get(proposal.bindingId) ?? '', reason};
  };
  /** A schedule's question has no wake, no events and no expiry: it stands until it is answered or the schedule changes. */
  const grantView = (id: string, binding: EventBinding): ProposalView => ({id, kind: 'grant', threadId: binding.threadId, binding, createdAt: binding.updatedAt,
    expiresAt: Infinity, events: [], missing: 0, phase: sending.get(binding.id) ?? 'open', snoozedUntil: 0, refused: refused.get(binding.id) ?? '', reason: null});

  /** Whether the bus holds something newer of this job's binding for the user, or a later run of it was started from here. */
  const superseded = ({proposal: {taskId, bindingId}}: Job, orHeld: boolean): boolean => {
    const other = (item: EventProposal) => item.bindingId === bindingId && item.taskId !== taskId;
    const started = [...jobs.values()].filter(job => job.proposal.bindingId === bindingId);
    return [...open.values(), ...blocked.values(), ...(orHeld ? held.values() : [])].some(other)
      || [...grants.values()].some(binding => binding.id === bindingId) || started[started.length - 1].proposal.taskId !== taskId;
  };
  /**
   * A run that ended has nothing more to say once its schedule moved on. It is forgotten, not just
   * hidden: otherwise it would be back as soon as the newer question is answered or put off.
   */
  const retire = () => { for (const [taskId, job] of [...jobs]) if (ended(job) && superseded(job, true)) jobs.delete(taskId); };

  const emit = () => {
    const views = [...[...open.values()].map(proposal => view(proposal, sending.get(proposal.bindingId) ?? 'open')),
      ...[...grants].map(([id, binding]) => grantView(id, binding)),
      ...[...blocked.values()].map(run => view(run, sending.get(run.bindingId) ?? 'blocked', run.reason)),
      ...[...jobs.values()].filter(job => !superseded(job, false)).map(job => view(job.proposal, job.phase, job.reason))];
    const signature = JSON.stringify([ready, views.map(item => [item.id, item.phase, item.expiresAt, item.snoozedUntil, item.refused, item.reason, item.events.map(event => event.id), item.missing, item.binding.revision, item.binding.decision])]);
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
    const wanted = [...open.values(), ...blocked.values()].flatMap(proposal => proposal.eventIds).filter(id => !known.has(id) && !lookedUp.has(id));
    if (!wanted.length) return;
    const log = await host.log(LOG_LIMIT);
    if (run !== generation || !log.ok) return;
    for (const event of log.value) known.set(event.id, event);
    for (const id of wanted) lookedUp.add(id);
    // Only the events of proposals still open are kept: the log holds other apps' content.
    const needed = new Set([...open.values(), ...blocked.values(), ...[...jobs.values()].map(job => job.proposal)].flatMap(proposal => proposal.eventIds));
    for (const id of [...known.keys()]) if (!needed.has(id)) known.delete(id);
    for (const id of [...lookedUp]) if (!needed.has(id)) lookedUp.delete(id);
  };

  const forget = () => { open.clear(); held.clear(); grants.clear(); blocked.clear(); };
  const waits = () => open.size > 0 || grants.size > 0 || blocked.size > 0;

  const readWaiting = async (run: number): Promise<void> => {
    const result = await host.waiting();
    if (run !== generation) return;
    if (!result.ok) {
      if (result.code === 'UNSUPPORTED') unsupported = true;
      // One missed read keeps what was known; a second in a row means it no longer is.
      if (unsupported || ++misses >= 2) { forget(); ready = false; }
      return;
    }
    misses = 0;
    ready = true;
    forget();
    // A proposal this device just confirmed can still be listed by a read that started before it.
    for (const proposal of result.value.proposals) if (!jobs.has(proposal.taskId)) open.set(proposal.taskId, proposal);
    for (const proposal of result.value.held) held.set(proposal.taskId, proposal);
    for (const binding of result.value.grants) grants.set(grantId(binding), binding);
    // The bus now holds why this run stopped, and until when that still matters.
    for (const run of result.value.blocked) { jobs.delete(run.taskId); blocked.set(run.taskId, run); }
    retire();
    const asking = new Set([...[...open.values(), ...blocked.values()].map(proposal => proposal.bindingId), ...[...grants.values()].map(binding => binding.id)]);
    for (const id of refused.keys()) if (!asking.has(id)) refused.delete(id);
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
    const waiting = status.value.openProposals + status.value.pendingGrants + status.value.blockedRuns;
    subscribed = status.value.bindings > 0 || waiting > 0;
    ready = true;
    return waiting > 0;
  };

  const readJobs = async (run: number): Promise<void> => {
    for (const [taskId, job] of [...jobs]) {
      if (ended(job)) continue;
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
      if (read.state === 'failed' || read.state === 'needs_user') {
        job.phase = read.state === 'failed' ? 'failed' : 'blocked';
        job.reason = {code: read.messageCode ?? '', detail: read.messageDetail ?? '', message: read.message};
      }
      else if (read.state === 'running') job.phase = 'running';
      // Its reply or its cancellation is in the conversation now.
      else if (read.state !== 'queued') jobs.delete(taskId);
    }
    retire();
  };

  const delay = (): number => {
    const base = jobs.size && [...jobs.values()].some(job => !ended(job)) ? ACTIVE_POLL_MS : waits() || attending ? OPEN_POLL_MS : subscribed ? QUIET_POLL_MS : IDLE_POLL_MS;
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
        if (waits() || await readStatus(run)) await readWaiting(run);
        else if (run === generation && ready) { forget(); pruneSnoozes(); }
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

  /**
   * Sends one answer to the card the user saw. What is known can be ahead of the screen while a read is
   * under way, and the same run may by then ask something else, so the card itself says which question is
   * answered: its own kind, revision and decision, or nothing is sent. They go with the answer too, so the
   * bus refuses one to a schedule that has changed or was answered since.
   */
  const answer = async ({id, kind: asks, reason, binding}: ProposalView, kind: 'confirm' | 'decline', reach: GrantReach): Promise<boolean> => {
    const proposal = asks === 'wake' && !reason ? open.get(id) : undefined;
    const current = asks === 'grant' ? grants.get(id) : (reason ? blocked.get(id) : proposal)?.binding;
    if (!current || current.id !== binding.id || current.revision !== binding.revision || current.decision !== binding.decision || sending.has(binding.id)) return false;
    sending.set(binding.id, kind === 'confirm' ? 'confirming' : 'declining');
    refused.delete(binding.id);
    emit();
    let result: EventResult<unknown>;
    try {
      result = proposal ? kind === 'confirm' ? await host.confirm(id, binding.revision, reach === 'always') : await host.decline(id)
        : await host.authorize(binding, kind === 'confirm' ? 'preauthorized' : 'proposal');
    } catch { result = {ok: false, code: 'OPERATION_FAILED', message: 'OPERATION_FAILED'}; }
    sending.delete(binding.id);
    // Answered somewhere else, expired or changed since: it is no longer this card's to answer.
    if (result.ok || result.code === 'CLOSED' || result.code === 'NOT_FOUND' || result.code === 'STALE') {
      open.delete(id);
      grants.delete(id);
      blocked.delete(id);
      if (result.ok && proposal && kind === 'confirm') jobs.set(id, {proposal, phase: 'queued', reason: null, misses: 0});
    } else refused.set(binding.id, kind);
    retire();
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
    attend(active) {
      if (attending === active) return;
      attending = active;
      kick();
    },
    refresh: kick,
    confirm: (shown, reach) => answer(shown, 'confirm', reach),
    decline: shown => answer(shown, 'decline', 'once'),
    snooze(taskId) {
      const proposal = open.get(taskId);
      if (!proposal || sending.has(proposal.bindingId)) return false;
      const until = snoozeUntil(now(), expiresAt(proposal));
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
      const job = jobs.get(taskId);
      if (blocked.has(taskId) || job?.phase === 'blocked') void host.acknowledge(taskId).catch(() => {}).then(kick);
      else if (job?.phase !== 'failed') return;
      blocked.delete(taskId);
      jobs.delete(taskId);
      emit();
    },
  };
}
