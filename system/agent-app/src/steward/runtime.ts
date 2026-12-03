/**
 * The one My projects runtime of the JavaScript process. Taku Home's Feed card and Panel and the
 * session page all read this store, so a computer is polled, streamed and notified once however
 * many surfaces show it. Paired computers persist (AsyncStorage in the app); the live session
 * lists are a disposable cache of the bridges and never stand in for them: a computer that does
 * not answer shows as offline with its last list, never as invented data.
 */
import {createStore, type StoreApi} from 'zustand/vanilla';
import {
  mergeSteps, parseActivity, parseSession, parseStep, parseTrigger, permissionModeKind, record, text,
  type AgentInfo, type ApprovalDecision, type ActivityStep, type BridgeInfo, type BridgeProject, type Delivery, type NotificationTrigger,
  type PairResult, type PendingApproval, type SessionDetail, type SessionSummary,
} from './contract.ts';
import {BridgeClient, BridgeError, type MessageInput, type NewSessionInput} from './client.ts';
import type {SseConnection, SseHandlers, SseMessage} from './sse.ts';
import {cleanTitle, sessionKey, shouldResurface, type ScopedSession, type SessionMark} from './presentation.ts';

export interface ComputerRecord {
  computerId: string; name: string; os: string; location: string; token: string;
  /** Pairing origin and the optional mDNS origin verified during USB pairing. */
  pairedUrl: string; lanUrl: string; lastUrl: string; agents: AgentInfo[]; pairedAt: number;
}
export interface ComputerLive {
  online: boolean; checkedAt: number; syncedAt: number; error: string; streaming: boolean; sessions: SessionSummary[];
}
export interface ModelChoice {
  model: string; reasoningEffort: string; speed: string;
  /** The permission mode picked on this phone; empty keeps the session's own. */
  permissionMode?: string;
}
/**
 * What Allow session (or Auto) lets this phone approve on its own for one session, when the bridge
 * has no session-wide decision of its own: every request ([all]) or requests of the same kind.
 * Kept in memory only: it ends with the session or the app process.
 */
export interface SessionGrant {all: boolean; classes: string[]; labels: string[]}
/** A message written while the agent was busy, sent by this phone when the run ends. */
export interface QueuedMessage {id: string; input: MessageInput; at: number; state: 'queued' | 'sending' | 'failed'; error: string}
export type ApprovalOutcome = 'approved' | 'allowed_session' | 'declined';
export interface StewardState {
  loaded: boolean;
  computers: ComputerRecord[];
  live: Record<string, ComputerLive>;
  details: Record<string, {detail: SessionDetail; at: number; error: string}>;
  /** The Model / Reasoning / Speed picked for a session's next message. */
  choices: Record<string, ModelChoice>;
  /** This phone's names, unread marks and settled state per `${computerId}/${sessionId}`. */
  marks: Record<string, SessionMark>;
  /** When a settled session last came back on its own (not kept across restarts). */
  resurfaced: Record<string, number>;
  /** Allow session / Auto grants the phone applies itself, per session key. */
  grants: Record<string, SessionGrant>;
  /** Messages waiting for a busy session, per session key. */
  outbox: Record<string, QueuedMessage[]>;
  /** How the last message was taken, for the composer's short Steering / Queued / Sent note. */
  delivery: Record<string, {kind: Delivery; at: number}>;
  /** The last request this phone approved on its own under a grant. */
  autoApproved: Record<string, {approvalId: string; label: string; at: number}>;
}

export interface StewardDeps {
  readComputers(): Promise<string | null>;
  writeComputers(json: string): Promise<void>;
  /** The phone-side session marks; absent in callers that keep none. */
  readMarks?(): Promise<string | null>;
  writeMarks?(json: string): Promise<void>;
  /** Unsent composer text per session; absent in callers that keep none. */
  readDrafts?(): Promise<string | null>;
  writeDrafts?(json: string): Promise<void>;
  makeClient(baseUrl: string, token: string | null): BridgeClient;
  openStream(url: string, headers: Record<string, string>, handlers: SseHandlers, lastEventId?: string): SseConnection;
  notify(trigger: NotificationTrigger, computerId: string): void;
  cancelNotification(computerId: string, sessionId: string, resolved?: true | string): void;
  mirror(computers: {computerId: string; name: string; token: string; pairedUrl: string; urls: string[]}[]): void;
  now(): number;
}

const POLL_MS = 20_000;
const WATCH_POLL_MS = 6_000;
const MAX_BACKOFF_MS = 30_000;
/** A replayed trigger older than this is history, not an interruption. */
const STALE_TRIGGER_MS = 15 * 60_000;
/** The bridge sends a heartbeat every 15 s: this long without a byte means a dead socket. */
const STALE_STREAM_MS = 40_000;
/** Back in the foreground, a stream this quiet is replaced rather than trusted. */
const RESUME_STALE_MS = 20_000;
const WATCHDOG_MS = 10_000;
const DRAFT_WRITE_MS = 400;

export const emptyLive = (): ComputerLive => ({online: false, checkedAt: 0, syncedAt: 0, error: '', streaming: false, sessions: []});

export function parseStoredComputers(raw: string | null): ComputerRecord[] {
  if (!raw) return [];
  try {
    const value = JSON.parse(raw);
    if (!Array.isArray(value)) return [];
    return value.map(record).filter(c => text(c.computerId) && text(c.token)).map(c => ({
      computerId: text(c.computerId), name: text(c.name) || 'Environment', os: text(c.os), location: text(c.location), token: text(c.token),
      lanUrl: text(c.lanUrl), pairedUrl: text(c.pairedUrl) || (Array.isArray(c.urls) ? text(c.urls[0]) : ''),
      lastUrl: text(c.lastUrl),
      agents: Array.isArray(c.agents) ? c.agents as AgentInfo[] : [], pairedAt: typeof c.pairedAt === 'number' ? c.pairedAt : 0,
    }));
  } catch { return []; }
}

export function parseStoredMarks(raw: string | null): Record<string, SessionMark> {
  if (!raw) return {};
  try {
    const value = record(JSON.parse(raw));
    const marks: Record<string, SessionMark> = {};
    for (const [key, item] of Object.entries(value)) {
      const mark = cleanMark(record(item));
      if (key.includes('/') && mark) marks[key] = mark;
    }
    return marks;
  } catch { return {}; }
}

/** Keeps only meaningful fields; null when nothing is left to remember. */
function cleanMark(value: Record<string, unknown>): SessionMark | null {
  const mark: SessionMark = {};
  const title = typeof value.customTitle === 'string' ? cleanTitle(value.customTitle) : '';
  if (title) mark.customTitle = title;
  if (value.markedUnread === true) mark.markedUnread = true;
  if (typeof value.settledAt === 'number' && value.settledAt > 0) {
    mark.settledAt = value.settledAt;
    mark.settledBaselineUpdatedAt = typeof value.settledBaselineUpdatedAt === 'number' ? value.settledBaselineUpdatedAt : 0;
    if (value.settledWhileWaiting === true) mark.settledWhileWaiting = true;
  }
  return Object.keys(mark).length ? mark : null;
}

export function parseStoredDrafts(raw: string | null): Record<string, string> {
  if (!raw) return {};
  try {
    const value = record(JSON.parse(raw));
    return Object.fromEntries(Object.entries(value).filter(([key, draft]) => key.includes('/') && typeof draft === 'string' && draft.trim())
      .map(([key, draft]) => [key, (draft as string).slice(0, 20_000)]));
  } catch { return {}; }
}

const RUNNERS = ['npm', 'npx', 'pnpm', 'pnpx', 'yarn', 'bun', 'bunx', 'uv', 'uvx', 'poetry', 'cargo', 'go', 'git', 'make', 'python', 'python3', 'node', 'docker', 'kubectl'];

/**
 * The kind of request an approval is, for Allow session: commands by their program (and the
 * runner's subcommand: `npm test`, `git push`), everything else by its title.
 */
export function approvalClass(approval: PendingApproval | null): {id: string; label: string} | null {
  if (!approval?.allowSessionEligible || approval.desktopOnly || !['low', 'medium'].includes(approval.risk)) return null;
  if (/[&;|<>$\x60\r\n]/.test(approval.command)) return null;
  if (approval.tool) return {id: 'tool:' + approval.tool, label: approval.tool};
  const raw = approval.command.trim();
  const wrapper = /^(?:(?:\/usr)?\/bin\/)?(?:bash|sh|zsh) -l?c (['"])([^'"\r\n]*)\1$/.exec(raw);
  const command = wrapper?.[2] ?? raw;
  if (!/^[\w./:-]+(?:[ \t]+[\w./:@%+=,-]+)*$/.test(command)) return null;
  const [program, subcommand] = command.split(/[ \t]+/);
  const executable = program.replace(/^(?:\/usr)?\/bin\/(?=[^/]+$)/, '');
  const label = RUNNERS.includes(executable.split('/').pop()!) && subcommand && !subcommand.startsWith('-')
    ? executable + ' ' + subcommand : executable;
  return {id: 'command:' + label, label};
}

export function grantCovers(grant: SessionGrant | undefined, approval: PendingApproval | null): boolean {
  const kind = approvalClass(approval);
  return !!kind && !!grant && (grant.all || grant.classes.includes(kind.id));
}

/** The mode a session runs in as this phone sees it: the pick here, an Auto grant, the bridge's, else Approval. */
export function effectiveMode(choice: ModelChoice | undefined, session: Pick<SessionSummary, 'permissionMode'> | null, grant?: SessionGrant): string {
  return choice?.permissionMode || (grant?.all ? 'auto' : '') || session?.permissionMode || 'approval';
}

/** Whether a session can't take a new turn right now (a run is going or waiting on the person). */
export const isBusy = (session: Pick<SessionSummary, 'status'> | null | undefined): boolean =>
  session?.status === 'running' || session?.status === 'needs_you';

const loopbackOrigin = /^https?:\/\/(?:127\.0\.0\.1|localhost|\[::1\])(?::\d+)?$/i;
const localOrigin = /^https?:\/\/[a-z0-9.-]+\.local(?::\d+)?$/i;

// Only USB pairings can also use their explicitly verified mDNS endpoint.
export function candidateUrls(computer: Pick<ComputerRecord, 'pairedUrl'> & Partial<Pick<ComputerRecord, 'lanUrl' | 'lastUrl'>>): string[] {
  try {
    const origin = new URL(computer.pairedUrl);
    if (!['http:', 'https:'].includes(origin.protocol) || origin.origin !== computer.pairedUrl) return [];
    const urls = [origin.origin];
    if (loopbackOrigin.test(origin.origin) && computer.lanUrl && localOrigin.test(computer.lanUrl)) urls.push(computer.lanUrl);
    return computer.lastUrl === urls[1] ? urls.reverse() : urls;
  } catch { return []; }
}

export class StewardRuntime {
  readonly store: StoreApi<StewardState>;
  private started = false;
  private loading: Promise<void> | null = null;
  private poll: ReturnType<typeof setInterval> | null = null;
  private streams = new Map<string, {connection: SseConnection | null; retry: ReturnType<typeof setTimeout> | null; backoff: number; lastActivity: number}>();
  /** The last SSE event id per computer, so a new stream resumes where the old one stopped. */
  private cursors = new Map<string, string>();
  private watchdog: ReturnType<typeof setInterval> | null = null;
  /** Per computer: false once its bridge refused `allow_session` (the phone then grants it itself). */
  private sessionDecision = new Map<string, boolean>();
  private handledRequests = new Set<string>();
  private requestReads = new Set<string>();
  private flushing = new Set<string>();
  private drafts = new Map<string, string>();
  private draftTimer: ReturnType<typeof setTimeout> | null = null;
  /** Resolves once stored drafts are read. */
  draftsReady: Promise<void> = Promise.resolve();
  private verified = new Map<string, {token: string; url: string; until: number}>();
  private foreground = true;
  private refreshes = new Map<string, Promise<void>>();
  private refreshTimers = new Map<string, ReturnType<typeof setTimeout>>();
  private watchers = new Map<string, {count: number; timer: ReturnType<typeof setInterval> | null}>();
  private notified = new Set<string>();

  private readonly deps: StewardDeps;

  constructor(deps: StewardDeps) {
    this.deps = deps;
    this.store = createStore<StewardState>(() => ({loaded: false, computers: [], live: {}, details: {}, choices: {}, marks: {}, resurfaced: {},
      grants: {}, outbox: {}, delivery: {}, autoApproved: {}}));
  }

  get state(): StewardState { return this.store.getState(); }

  /** Loads paired computers once and keeps them synced for the life of the process. */
  start(): Promise<void> {
    if (!this.loading) {
      if (this.deps.readDrafts) {
        this.draftsReady = this.deps.readDrafts().then(parseStoredDrafts, () => ({} as Record<string, string>)).then(stored => {
          // A draft typed before the read finished wins over the stored one.
          for (const [key, draft] of Object.entries(stored)) if (!this.drafts.has(key)) this.drafts.set(key, draft);
        });
      }
      const marks = this.deps.readMarks ? this.deps.readMarks().then(parseStoredMarks, () => ({})) : Promise.resolve({});
      this.loading = Promise.all([this.deps.readComputers(), marks]).then(([raw, stored]) => {
        const computers = parseStoredComputers(raw);
        // A mark set before the read finished wins over the stored one.
        this.store.setState({loaded: true, computers, marks: {...stored, ...this.state.marks},
          live: Object.fromEntries(computers.map(c => [c.computerId, this.state.live[c.computerId] ?? emptyLive()]))});
        this.mirror();
      }, () => { this.store.setState({loaded: true}); });
    }
    return this.loading.then(() => {
      if (this.started) return;
      this.started = true;
      void this.refreshAll();
      this.poll = setInterval(() => { if (this.foreground) void this.refreshIdle(); }, POLL_MS);
      this.watchdog = setInterval(() => this.checkStreams(), WATCHDOG_MS);
    });
  }

  stop(): void {
    this.started = false;
    if (this.poll) clearInterval(this.poll);
    this.poll = null;
    if (this.watchdog) clearInterval(this.watchdog);
    this.watchdog = null;
    this.flushDrafts();
    for (const id of [...this.streams.keys()]) this.disconnect(id);
    for (const timer of this.refreshTimers.values()) clearTimeout(timer);
    this.refreshTimers.clear();
    for (const watcher of this.watchers.values()) if (watcher.timer) clearInterval(watcher.timer);
    this.watchers.clear();
  }

  computer(computerId: string): ComputerRecord | undefined {
    return this.state.computers.find(c => c.computerId === computerId);
  }

  /** Every session of every paired computer, with its computer's name, this phone's mark and name. */
  scopedSessions(state: Pick<StewardState, 'computers' | 'live' | 'marks'> = this.state, computerId?: string): ScopedSession[] {
    return state.computers.filter(c => !computerId || c.computerId === computerId).flatMap(c =>
      (state.live[c.computerId]?.sessions ?? []).map(session => {
        const mark = state.marks?.[sessionKey(c.computerId, session.id)];
        return {computerId: c.computerId, computerName: c.name, mark,
          session: mark?.customTitle ? {...session, title: mark.customTitle} : session};
      }));
  }

  // ---- Pairing ---------------------------------------------------------------------------

  /** Saves a confirmed pairing and starts following that computer. */
  async addComputer(baseUrl: string, result: PairResult): Promise<ComputerRecord> {
    const info = result.computer;
    const computerId = info.computerId;
    if (!computerId || !candidateUrls({pairedUrl: baseUrl}).length) throw new BridgeError('Invalid pairing response', 'PAIRING_FAILED');
    let lanUrl = '';
    if (loopbackOrigin.test(baseUrl)) {
      const candidates = [...new Set(info.lanUrls)].filter(url => localOrigin.test(url)).slice(0, 4);
      lanUrl = await Promise.any(candidates.map(async url => {
        await this.deps.makeClient(url, result.token).verifyPeer(computerId);
        return url;
      })).catch(() => '');
    }
    const record: ComputerRecord = {
      computerId, name: info.name, os: info.os, location: info.location, token: result.token,
      pairedUrl: baseUrl, lanUrl, lastUrl: lanUrl || baseUrl, agents: info.agents, pairedAt: this.deps.now(),
    };
    const computers = [...this.state.computers.filter(c => c.computerId !== computerId), record];
    this.store.setState({computers, live: {...this.state.live, [computerId]: this.state.live[computerId] ?? emptyLive()}});
    await this.persist();
    if (this.started) {
      this.disconnect(computerId);
    }
    await this.refresh(computerId).catch(() => {});
    return record;
  }

  async removeComputer(computerId: string): Promise<void> {
    this.disconnect(computerId);
    const prefix = computerId + '/';
    const remaining = <T>(map: Record<string, T>) => Object.fromEntries(Object.entries(map).filter(([key]) => !key.startsWith(prefix)));
    const state = this.state;
    const sessions = new Set([...(state.live[computerId]?.sessions ?? []).map(s => s.id),
      ...Object.keys(state.details).filter(key => key.startsWith(prefix)).map(key => key.slice(prefix.length))]);
    for (const id of sessions) this.deps.cancelNotification(computerId, id, true);
    const live = {...state.live};
    delete live[computerId];
    this.verified.delete(computerId);
    this.cursors.delete(computerId);
    this.sessionDecision.delete(computerId);
    for (const key of this.handledRequests) if (key.startsWith(prefix)) this.handledRequests.delete(key);
    this.store.setState({computers: state.computers.filter(c => c.computerId !== computerId), live,
      marks: remaining(state.marks), details: remaining(state.details), grants: remaining(state.grants),
      choices: remaining(state.choices), outbox: remaining(state.outbox), autoApproved: remaining(state.autoApproved),
      delivery: remaining(state.delivery), resurfaced: remaining(state.resurfaced)});
    await this.persist();
    this.persistMarks();
    await this.draftsReady;
    for (const key of this.drafts.keys()) if (key.startsWith(prefix)) this.saveDraft(computerId, key.slice(prefix.length), '');
    this.flushDrafts();
  }

  private async persist(): Promise<void> {
    this.mirror();
    await this.deps.writeComputers(JSON.stringify(this.state.computers));
  }

  private mirror(): void {
    this.deps.mirror(this.state.computers.map(c => ({computerId: c.computerId, name: c.name, token: c.token, pairedUrl: c.pairedUrl, urls: candidateUrls(c)})));
  }

  private updateComputer(computerId: string, change: Partial<ComputerRecord>): void {
    let changed = false;
    const computers = this.state.computers.map(c => {
      if (c.computerId !== computerId) return c;
      const next = {...c, ...change};
      changed = JSON.stringify(next) !== JSON.stringify(c);
      return next;
    });
    if (!changed) return;
    this.store.setState({computers});
    void this.persist().catch(() => {});
  }

  private setLive(computerId: string, change: Partial<ComputerLive>): void {
    if (!this.computer(computerId)) return;
    const current = this.state.live[computerId] ?? emptyLive();
    this.store.setState({live: {...this.state.live, [computerId]: {...current, ...change}}});
  }

  // ---- Requests --------------------------------------------------------------------------

  /** Runs [call] against the computer, moving to the next address when one is unreachable. */
  async withClient<T>(computerId: string, call: (client: BridgeClient) => Promise<T>): Promise<T> {
    const computer = this.computer(computerId);
    if (!computer) throw new BridgeError('This environment is no longer paired', 'NOT_PAIRED');
    let failure: unknown = null;
    for (const url of candidateUrls(computer)) {
      try {
        const verified = this.verified.get(computerId);
        if (verified?.url !== url || verified.token !== computer.token || verified.until <= this.deps.now()) {
          await this.deps.makeClient(url, computer.token).verifyPeer(computerId);
          this.verified.set(computerId, {url, token: computer.token, until: this.deps.now() + 60_000});
        }
        if (this.computer(computerId)?.token !== computer.token) throw new BridgeError('Pairing changed', 'NOT_PAIRED');
      } catch (error) {
        failure = error;
        continue;
      }
      try {
        const client = this.deps.makeClient(url, computer.token);
        const result = await call(client);
        if (this.computer(computerId)?.token !== computer.token) throw new BridgeError('Pairing changed', 'NOT_PAIRED');
        if (url !== this.computer(computerId)?.lastUrl) {
          this.updateComputer(computerId, {lastUrl: url});
          this.disconnect(computerId);
        }
        this.connect(computerId, client);
        return result;
      } catch (error) {
        failure = error;
        this.verified.delete(computerId);
        if (!(error instanceof BridgeError) || !['UNREACHABLE', 'TIMEOUT'].includes(error.code)) throw error;
      }
    }
    throw failure ?? new BridgeError('The environment is unreachable', 'UNREACHABLE');
  }

  background(): void { this.foreground = false; this.flushDrafts(); }

  private async refreshIdle(): Promise<void> {
    await Promise.all(this.state.computers.filter(c => !this.state.live[c.computerId]?.streaming)
      .map(c => this.refresh(c.computerId).catch(() => {})));
  }

  async refreshAll(): Promise<void> {
    await Promise.all(this.state.computers.map(c => this.refresh(c.computerId).catch(() => {})));
  }

  /** Rereads one computer's session list; concurrent callers share the read in flight. */
  refresh(computerId: string): Promise<void> {
    const running = this.refreshes.get(computerId);
    if (running) return running;
    const read = this.withClient(computerId, client => client.sessions()).then(({computer, sessions}) => {
      if (!this.computer(computerId)) return;
      if (computer) this.adoptInfo(computerId, computer);
      this.applySessions(computerId, sessions);
      this.setLive(computerId, {online: true, error: '', checkedAt: this.deps.now(), syncedAt: this.deps.now()});
    }, error => {
      if (!this.computer(computerId)) return;
      this.setLive(computerId, {online: false, checkedAt: this.deps.now(), error: error instanceof BridgeError ? error.code : 'UNREACHABLE'});
      throw error;
    }).finally(() => { this.refreshes.delete(computerId); });
    this.refreshes.set(computerId, read);
    return read;
  }

  private adoptInfo(computerId: string, info: BridgeInfo): void {
    const computer = this.computer(computerId);
    if (!computer) return;
    this.updateComputer(computerId, {
      name: info.name || computer.name, os: info.os || computer.os, location: info.location || computer.location,
      agents: info.agents.length ? info.agents : computer.agents,
    });
  }

  private applySessions(computerId: string, sessions: SessionSummary[]): void {
    const before = this.state.live[computerId]?.sessions ?? [];
    for (const old of before) {
      const next = sessions.find(s => s.id === old.id);
      // An answered approval or question no longer interrupts anyone.
      if (old.status === 'needs_you' && next?.status !== 'needs_you') this.deps.cancelNotification(computerId, old.id, true);
    }
    this.setLive(computerId, {sessions});
    this.resurface(computerId, sessions);
    for (const session of sessions) {
      const key = sessionKey(computerId, session.id);
      if (this.state.outbox[key]?.some(item => item.state === 'queued') && !isBusy(session)) void this.flushOutbox(computerId, session.id);
      // The session list has no command, options or approval ID for requests already waiting at startup.
      const entry = this.state.details[key];
      if (session.status === 'needs_you' && session.attentionKind
        && (entry?.detail.session.updatedAt !== session.updatedAt || entry.detail.session.attentionKind !== session.attentionKind || entry.error)
        && !this.requestReads.has(key)) {
        this.requestReads.add(key);
        void this.loadDetail(computerId, session.id).catch(() => {}).finally(() => this.requestReads.delete(key));
      }
    }
  }

  /** Settled sessions with news from the environment float back into Needs you or Recent. */
  private resurface(computerId: string, sessions: SessionSummary[]): void {
    const back = sessions.filter(s => shouldResurface(this.state.marks[sessionKey(computerId, s.id)], s));
    if (!back.length) return;
    let marks = this.state.marks;
    const resurfaced = {...this.state.resurfaced};
    for (const session of back) {
      const key = sessionKey(computerId, session.id);
      marks = withMark(marks, key, {settledAt: undefined});
      resurfaced[key] = this.deps.now();
    }
    this.store.setState({marks, resurfaced});
    this.persistMarks();
  }

  private upsertSession(computerId: string, session: SessionSummary): void {
    const sessions = this.state.live[computerId]?.sessions ?? [];
    const exists = sessions.some(s => s.id === session.id);
    this.applySessions(computerId, exists ? sessions.map(s => s.id === session.id ? session : s) : [session, ...sessions]);
  }

  // ---- Event stream ----------------------------------------------------------------------

  private connect(computerId: string, client: BridgeClient): void {
    const computer = this.computer(computerId);
    if (!computer || !this.started) return;
    const slot = this.streams.get(computerId) ?? {connection: null, retry: null, backoff: 2000, lastActivity: 0};
    this.streams.set(computerId, slot);
    if (slot.connection || slot.retry) return;
    slot.lastActivity = this.deps.now();
    slot.connection = this.deps.openStream(client.eventsUrl(), client.headersFor('GET', '/api/events'), {
      onOpen: () => {
        slot.backoff = 2000;
        slot.lastActivity = this.deps.now();
        this.setLive(computerId, {streaming: true, online: true});
        void this.refresh(computerId).catch(() => {});
      },
      onMessage: message => {
        if (message.id) this.cursors.set(computerId, message.id);
        this.onEvent(computerId, message);
      },
      onActivity: lastEventId => {
        slot.lastActivity = this.deps.now();
        if (lastEventId) this.cursors.set(computerId, lastEventId);
      },
      onClose: (_status, rotated) => {
        slot.connection = null;
        if (!this.computer(computerId) || !this.started) return;
        this.setLive(computerId, {streaming: false});
        if (!rotated) this.verified.delete(computerId);
        this.reconnect(computerId, rotated);
      },
    }, this.cursors.get(computerId) || undefined);
  }

  private reconnect(computerId: string, immediate = false): void {
    const slot = this.streams.get(computerId);
    if (!this.started || !slot || slot.connection || slot.retry) return;
    const delay = immediate ? 0 : slot.backoff;
    if (!immediate) slot.backoff = Math.min(MAX_BACKOFF_MS, slot.backoff * 2);
    slot.retry = setTimeout(() => {
      slot.retry = null;
      // Re-establish the stream even in the background. onOpen reconciles the session list once.
      void this.withClient(computerId, async () => {}).catch(() => this.reconnect(computerId));
    }, delay);
  }

  /** Exposed for tests: the event id the next stream to [computerId] resumes from. */
  cursor(computerId: string): string { return this.cursors.get(computerId) ?? ''; }

  /** Replaces a stream that has gone silent (no heartbeat): a half-open socket after a network switch. */
  checkStreams(): void {
    for (const [computerId, slot] of [...this.streams]) {
      if (slot.connection && this.deps.now() - slot.lastActivity > STALE_STREAM_MS) {
        slot.connection.close();
        slot.connection = null;
        this.verified.delete(computerId);
        this.setLive(computerId, {streaming: false});
        this.reconnect(computerId, true);
      }
    }
  }

  /**
   * Back in the foreground (or the network changed): probe at once instead of waiting out a
   * backoff, and replace any stream that has been quiet; it resumes from its last event id.
   */
  resume(): void {
    this.foreground = true;
    for (const [computerId, slot] of [...this.streams]) {
      slot.backoff = 2000;
      if (slot.retry) {
        clearTimeout(slot.retry);
        slot.retry = null;
      } else if (slot.connection && this.deps.now() - slot.lastActivity > RESUME_STALE_MS) {
        this.disconnect(computerId);
        this.setLive(computerId, {streaming: false});
      }
    }
    void this.refreshIdle();
  }

  private disconnect(computerId: string): void {
    const slot = this.streams.get(computerId);
    if (!slot) return;
    this.streams.delete(computerId);
    if (slot.retry) clearTimeout(slot.retry);
    slot.connection?.close();
  }

  /** Exposed for tests: one decoded SSE message from [computerId]'s bridge. */
  onEvent(computerId: string, message: SseMessage): void {
    let data: unknown = null;
    try { data = message.data ? JSON.parse(message.data) : null; } catch { return; }
    const payload = record(data);
    const type = message.event !== 'message' ? message.event : text(payload.type);
    const body = type === text(payload.type) && payload.data !== undefined ? record(payload.data) : payload;
    if (type === 'notification_trigger') {
      const trigger = parseTrigger(body);
      if (trigger) this.trigger(computerId, trigger, body);
      return;
    }
    if (type === 'session_activity' || type === 'session_step') {
      const sessionId = text(body.sessionId);
      const steps = body.steps ?? body.activity ? parseActivity(body.steps ?? body.activity) : [parseStep(body.step ?? body, 0)].filter((s): s is ActivityStep => !!s);
      if (sessionId && steps.length) this.addSteps(computerId, sessionId, steps);
      return;
    }
    if (type === 'session_updated') {
      const session = parseSession(body.session ?? (body.id ? body : null));
      if (session) this.upsertSession(computerId, session);
      const sessionId = session?.id ?? text(body.sessionId);
      this.scheduleRefresh(computerId);
      if (sessionId && this.watchers.has(sessionKey(computerId, sessionId))) void this.loadDetail(computerId, sessionId).catch(() => {});
    }
  }

  private trigger(computerId: string, event: NotificationTrigger, body: Record<string, unknown>): void {
    if (this.notified.has(event.eventId)) return;
    this.notified.add(event.eventId);
    if (this.notified.size > 512) this.notified.delete(this.notified.values().next().value!);
    const key = sessionKey(computerId, event.sessionId);
    const trigger = {...event, sessionTitle: cleanTitle(this.state.marks[key]?.customTitle || event.sessionTitle
      || this.session(computerId, event.sessionId)?.title || event.title)};
    const at = Date.parse(text(body.createdAt ?? body.at));
    if (!Number.isFinite(at) || this.deps.now() - at > STALE_TRIGGER_MS) return;
    if (trigger.kind === 'approval_requested' || trigger.kind === 'question_asked') {
      const requestId = trigger.kind === 'approval_requested' ? trigger.approvalId : text(body.questionId);
      if (!requestId) return;
      // The list event has only a session ID. Verify the current request before interrupting on replay.
      void this.loadDetail(computerId, trigger.sessionId).then(detail => {
        const currentId = trigger.kind === 'approval_requested' ? detail.pendingApproval?.id : detail.pendingQuestion?.id;
        if (this.session(computerId, trigger.sessionId)?.status !== 'needs_you' || currentId !== requestId ||
            this.handledRequests.has(key + '#' + requestId)) return;
        this.deps.notify(trigger, computerId);
      }).catch(() => {});
      return;
    }
    if (this.watchers.has(key)) return;
    this.deps.notify(trigger, computerId);
  }

  private addSteps(computerId: string, sessionId: string, steps: ActivityStep[]): void {
    const key = sessionKey(computerId, sessionId);
    const entry = this.state.details[key];
    if (!entry) return;
    this.store.setState({details: {...this.state.details, [key]: {...entry, detail: {...entry.detail, activity: mergeSteps(entry.detail.activity, steps)}}}});
  }

  private scheduleRefresh(computerId: string): void {
    if (this.refreshTimers.has(computerId)) return;
    this.refreshTimers.set(computerId, setTimeout(() => {
      this.refreshTimers.delete(computerId);
      void this.refresh(computerId).catch(() => {});
    }, 400));
  }

  // ---- Sessions --------------------------------------------------------------------------

  async loadDetail(computerId: string, sessionId: string): Promise<SessionDetail> {
    const key = sessionKey(computerId, sessionId);
    try {
      const detail = await this.withClient(computerId, client => client.session(sessionId));
      // Steps streamed in for a run still going stay until the bridge reports its own.
      const previous = this.state.details[key]?.detail;
      if (!detail.activity.length && previous?.activity.length && detail.session.status === 'running') detail.activity = previous.activity;
      this.store.setState({details: {...this.state.details, [key]: {detail, at: this.deps.now(), error: ''}}});
      this.upsertSession(computerId, detail.session);
      this.maybeAutoApprove(computerId, sessionId, detail);
      return detail;
    } catch (error) {
      const current = this.state.details[key];
      if (current) this.store.setState({details: {...this.state.details, [key]: {...current, error: error instanceof BridgeError ? error.code : 'UNREACHABLE'}}});
      throw error;
    }
  }

  /** Keeps a session's detail fresh while a page shows it (the page does the first read); returns the release. */
  watch(computerId: string, sessionId: string): () => void {
    const key = sessionKey(computerId, sessionId);
    const watcher = this.watchers.get(key) ?? {count: 0, timer: null};
    watcher.count++;
    if (!watcher.timer) watcher.timer = setInterval(() => {
      // The stream already pushes updates; polling only covers a computer without one.
      if (this.foreground && !this.state.live[computerId]?.streaming) void this.loadDetail(computerId, sessionId).catch(() => {});
    }, WATCH_POLL_MS);
    this.watchers.set(key, watcher);
    this.deps.cancelNotification(computerId, sessionId);
    // Looking at the session once reads it.
    this.setUnread(computerId, sessionId, false);
    return () => {
      watcher.count--;
      if (watcher.count > 0) return;
      if (watcher.timer) clearInterval(watcher.timer);
      this.watchers.delete(key);
    };
  }

  private async act<T>(computerId: string, sessionId: string, call: (client: BridgeClient) => Promise<T>, resolvedRequest?: string): Promise<T> {
    const result = await this.withClient(computerId, call);
    if (resolvedRequest) this.handledRequests.add(`${sessionKey(computerId, sessionId)}#${resolvedRequest}`);
    this.deps.cancelNotification(computerId, sessionId, resolvedRequest);
    await Promise.all([
      this.refresh(computerId).catch(() => {}),
      this.state.details[sessionKey(computerId, sessionId)] ? this.loadDetail(computerId, sessionId).catch(() => {}) : null,
    ]);
    return result;
  }

  /**
   * Approve once, Allow session or Decline (with an optional reason for the agent) for the request
   * shown, by its id only. Allow session uses the bridge's own session decision when it has one;
   * otherwise it approves this request and the phone approves the same kind for the rest of the
   * session (never a desktop-only request).
   */
  async approve(computerId: string, sessionId: string, decision: ApprovalDecision, approvalId: string, reason?: string): Promise<ApprovalOutcome> {
    if (!approvalId) throw new BridgeError('Open the session to see the current request', 'NO_PENDING_APPROVAL');
    try {
      if (decision === 'allow_session') {
        await this.allowSession(computerId, sessionId, approvalId);
        return 'allowed_session';
      }
      await this.act(computerId, sessionId, client => client.approve(sessionId, approvalId, decision, reason), approvalId);
      return decision === 'deny' ? 'declined' : 'approved';
    } catch (error) {
      if (error instanceof BridgeError && error.status === 409) {
        await Promise.allSettled([this.refresh(computerId), this.loadDetail(computerId, sessionId)]);
        throw new BridgeError('This approval has expired. Check the current request.', 'STALE_APPROVAL', 409);
      }
      throw error;
    }
  }

  private async allowSession(computerId: string, sessionId: string, approvalId: string): Promise<void> {
    const key = sessionKey(computerId, sessionId);
    const shown = this.state.details[key]?.detail;
    const listed = shown?.capabilities.approvalDecisions ?? [];
    const bridgeHasIt = listed.length ? listed.includes('allow_session') : this.sessionDecision.get(computerId) !== false;
    const approval = shown?.pendingApproval?.id === approvalId ? shown.pendingApproval : null;
    const kind = approvalClass(approval);
    if (!kind) throw new BridgeError('Approve this request individually.', 'INDIVIDUAL_APPROVAL', 403);
    if (bridgeHasIt) {
      try {
        await this.act(computerId, sessionId, client => client.approve(sessionId, approvalId, 'allow_session'), approvalId);
        this.sessionDecision.set(computerId, true);
        this.addGrant(key, kind, true, /* remoteOnly */ true);
        return;
      } catch (error) {
        // Only a bridge that doesn't know the decision falls back; anything else is a real failure.
        if (!(error instanceof BridgeError) || (error.status !== 400 && error.status !== 422)) throw error;
        this.sessionDecision.set(computerId, false);
      }
    }
    await this.act(computerId, sessionId, client => client.approve(sessionId, approvalId, 'allow_once'), approvalId);
    this.addGrant(key, kind);
  }

  private addGrant(key: string, kind: {id: string; label: string} | 'all', on = true, remoteOnly = false): void {
    const current = this.state.grants[key] ?? {all: false, classes: [], labels: []};
    const next: SessionGrant = kind === 'all' ? {...current, all: on}
      : remoteOnly
        ? (current.labels.includes(kind.label) ? current : {...current, labels: [...current.labels, kind.label]})
        : current.classes.includes(kind.id) ? current : {...current, classes: [...current.classes, kind.id], labels: [...current.labels, kind.label]};
    const grants = {...this.state.grants};
    if (next.all || next.classes.length || next.labels.length) grants[key] = next; else delete grants[key];
    this.store.setState({grants});
  }

  /** Stops approving on this phone's behalf and revokes bridge-side session grants when supported. */
  revokeGrants(computerId: string, sessionId: string): void {
    const grants = {...this.state.grants};
    delete grants[sessionKey(computerId, sessionId)];
    this.store.setState({grants});
    void this.withClient(computerId, client => client.revokeGrants(sessionId)).catch(() => {});
  }

  /** Approves [detail]'s request once when a grant covers it; true when it did (or already is). */
  private maybeAutoApprove(computerId: string, sessionId: string, detail: SessionDetail): boolean {
    const key = sessionKey(computerId, sessionId);
    const approval = detail.pendingApproval;
    if (!approval || !grantCovers(this.state.grants[key], approval)) return false;
    const attempt = `${key}#${approval.id}`;
    if (this.handledRequests.has(attempt)) return true;
    this.handledRequests.add(attempt);
    void this.act(computerId, sessionId, client => client.approve(sessionId, approval.id, 'allow_once'), approval.id).then(() => {
      this.store.setState({autoApproved: {...this.state.autoApproved, [key]: {approvalId: approval.id, label: approval.command || approval.title, at: this.deps.now()}}});
    }, () => { /* the request stays in Needs you for the person */ });
    return true;
  }

  /**
   * Switches the permission mode. A bridge that lists modes gets it with the next message; for
   * one that doesn't, Auto makes this phone approve the session's requests itself (Approval stops it).
   */
  setPermissionMode(computerId: string, sessionId: string, mode: string, base: ModelChoice): void {
    const key = sessionKey(computerId, sessionId);
    this.store.setState({choices: {...this.state.choices, [key]: {...base, permissionMode: mode}}});
    const detail = this.state.details[key]?.detail;
    if (detail?.capabilities.permissionModes.length) {
      void this.withClient(computerId, client => client.patchSession(sessionId, {permissionMode: mode})).catch(() => {});
      return;
    }
    this.addGrant(key, 'all', permissionModeKind(mode) === 'auto');
    if (detail) this.maybeAutoApprove(computerId, sessionId, detail);
  }

  async answer(computerId: string, sessionId: string, selectedOptionIds: string[], note?: string, questionId?: string): Promise<void> {
    const id = questionId ?? (await this.loadDetail(computerId, sessionId)).pendingQuestion?.id;
    if (!id) throw new BridgeError('The question was already answered', 'NO_PENDING_QUESTION');
    await this.act(computerId, sessionId, client => client.answer(sessionId, id, selectedOptionIds, note), id);
  }

  private session(computerId: string, sessionId: string): SessionSummary | undefined {
    return this.state.live[computerId]?.sessions.find(s => s.id === sessionId) ?? this.state.details[sessionKey(computerId, sessionId)]?.detail.session;
  }

  /**
   * Sends the next message. While the agent is busy, a bridge that takes it live steers the run;
   * one that refuses (409, already active) gets it queued here and sent when the run ends.
   */
  async send(computerId: string, sessionId: string, input: MessageInput): Promise<Delivery> {
    const key = sessionKey(computerId, sessionId);
    const busy = isBusy(this.session(computerId, sessionId));
    if (busy && this.state.outbox[key]?.some(item => item.state !== 'failed')) {
      // Keep the order: behind what is already waiting.
      this.enqueue(key, input);
      return 'queued';
    }
    try {
      const said = await this.act(computerId, sessionId, client => client.send(sessionId, input));
      const kind: Delivery = said || (busy ? 'steer' : 'sent');
      this.store.setState({delivery: {...this.state.delivery, [key]: {kind, at: this.deps.now()}}});
      return kind;
    } catch (error) {
      if (error instanceof BridgeError && error.status === 409 && (busy || /active|running|busy/i.test(error.message))) {
        this.enqueue(key, input);
        void this.refresh(computerId).catch(() => {});
        return 'queued';
      }
      throw error;
    }
  }

  private enqueue(key: string, input: MessageInput): void {
    const item: QueuedMessage = {id: `q${this.deps.now().toString(36)}${Math.random().toString(36).slice(2, 6)}`, input, at: this.deps.now(), state: 'queued', error: ''};
    this.store.setState({outbox: {...this.state.outbox, [key]: [...(this.state.outbox[key] ?? []), item]},
      delivery: {...this.state.delivery, [key]: {kind: 'queued', at: this.deps.now()}}});
  }

  private setOutbox(key: string, change: (items: QueuedMessage[]) => QueuedMessage[]): void {
    const items = change(this.state.outbox[key] ?? []);
    const outbox = {...this.state.outbox};
    if (items.length) outbox[key] = items; else delete outbox[key];
    this.store.setState({outbox});
  }

  /** Drops a queued message before it is sent. */
  cancelQueued(computerId: string, sessionId: string, id: string): void {
    this.setOutbox(sessionKey(computerId, sessionId), items => items.filter(item => item.id !== id || item.state === 'sending'));
  }

  /** Puts a failed queued message back in line and tries to send it now. */
  retryQueued(computerId: string, sessionId: string, id: string): void {
    this.setOutbox(sessionKey(computerId, sessionId), items => items.map(item => item.id === id ? {...item, state: 'queued', error: ''} : item));
    if (!isBusy(this.session(computerId, sessionId))) void this.flushOutbox(computerId, sessionId);
  }

  /** Sends the oldest queued message once the session is free; the rest wait for the next turn to end. */
  async flushOutbox(computerId: string, sessionId: string): Promise<void> {
    const key = sessionKey(computerId, sessionId);
    const next = this.state.outbox[key]?.find(item => item.state === 'queued');
    if (!next || this.flushing.has(key)) return;
    this.flushing.add(key);
    this.setOutbox(key, items => items.map(item => item.id === next.id ? {...item, state: 'sending'} : item));
    try {
      await this.withClient(computerId, client => client.send(sessionId, next.input));
      this.setOutbox(key, items => items.filter(item => item.id !== next.id));
      this.store.setState({delivery: {...this.state.delivery, [key]: {kind: 'sent', at: this.deps.now()}}});
    } catch (error) {
      const busy = error instanceof BridgeError && error.status === 409;
      this.setOutbox(key, items => items.map(item => item.id === next.id
        ? {...item, state: busy ? 'queued' : 'failed', error: busy ? '' : error instanceof Error ? error.message : 'Not sent'} : item));
    } finally {
      this.flushing.delete(key);
    }
    this.deps.cancelNotification(computerId, sessionId);
    await Promise.all([
      this.refresh(computerId).catch(() => {}),
      this.state.details[key] ? this.loadDetail(computerId, sessionId).catch(() => {}) : null,
    ]);
  }

  /** Starts a new Codex or Claude Code session in a shared folder; returns its id. */
  async createSession(computerId: string, input: NewSessionInput): Promise<string> {
    const sessionId = await this.withClient(computerId, client => client.createSession(input));
    await Promise.allSettled([this.refresh(computerId), this.loadDetail(computerId, sessionId)]);
    return sessionId;
  }

  // ---- Drafts (this phone only) -----------------------------------------------------------

  draft(computerId: string, sessionId: string): string {
    return this.drafts.get(sessionKey(computerId, sessionId)) ?? '';
  }

  /** Remembers the composer's text; an empty one forgets it. Written shortly after typing stops. */
  saveDraft(computerId: string, sessionId: string, value: string): void {
    const key = sessionKey(computerId, sessionId);
    if ((this.drafts.get(key) ?? '') === value) return;
    if (value.trim()) this.drafts.set(key, value); else this.drafts.delete(key);
    if (this.draftTimer) clearTimeout(this.draftTimer);
    this.draftTimer = setTimeout(() => this.flushDrafts(), DRAFT_WRITE_MS);
  }

  /** Writes pending drafts now (leaving the page, going to the background). */
  flushDrafts(): void {
    if (!this.draftTimer) return;
    clearTimeout(this.draftTimer);
    this.draftTimer = null;
    void this.deps.writeDrafts?.(JSON.stringify(Object.fromEntries(this.drafts))).catch(() => {});
  }

  async stopRun(computerId: string, sessionId: string): Promise<void> {
    await this.act(computerId, sessionId, client => client.stop(sessionId));
  }

  setChoice(computerId: string, sessionId: string, choice: ModelChoice): void {
    this.store.setState({choices: {...this.state.choices, [sessionKey(computerId, sessionId)]: choice}});
  }

  // ---- This phone's marks (never written to the environment) ----------------------------

  mark(computerId: string, sessionId: string): SessionMark | undefined {
    return this.state.marks[sessionKey(computerId, sessionId)];
  }

  private setMark(key: string, change: Partial<SessionMark>): void {
    const marks = withMark(this.state.marks, key, change);
    if (marks === this.state.marks) return;
    this.store.setState({marks});
    this.persistMarks();
  }

  private persistMarks(): void {
    void this.deps.writeMarks?.(JSON.stringify(this.state.marks)).catch(() => {});
  }

  /** Renames the session on this phone; an empty name brings back the agent's own title. */
  rename(computerId: string, sessionId: string, title: string): void {
    this.setMark(sessionKey(computerId, sessionId), {customTitle: cleanTitle(title) || undefined});
  }

  setUnread(computerId: string, sessionId: string, unread: boolean): void {
    this.setMark(sessionKey(computerId, sessionId), {markedUnread: unread || undefined});
  }

  /**
   * Moves the session to Settled until the environment reports something newer; returns the undo,
   * which puts back exactly the mark it had.
   */
  settle(computerId: string, sessionId: string): () => void {
    const key = sessionKey(computerId, sessionId);
    const previous = this.state.marks[key];
    const session = this.state.live[computerId]?.sessions.find(s => s.id === sessionId);
    this.setMark(key, {settledAt: this.deps.now(), settledBaselineUpdatedAt: session?.updatedAt ?? 0,
      settledWhileWaiting: session?.status === 'needs_you' || undefined, markedUnread: undefined});
    return () => {
      const marks = {...this.state.marks};
      if (previous) marks[key] = previous; else delete marks[key];
      this.store.setState({marks});
      this.persistMarks();
    };
  }

  restore(computerId: string, sessionId: string): void {
    this.setMark(sessionKey(computerId, sessionId), {settledAt: undefined});
  }

  async projects(computerId: string): Promise<BridgeProject[]> {
    return this.withClient(computerId, client => client.projects());
  }

  async setProjectShared(computerId: string, projectId: string, shared: boolean): Promise<BridgeProject[]> {
    const projects = await this.withClient(computerId, client => client.setProjectShared(projectId, shared));
    void this.refresh(computerId).catch(() => {});
    return projects;
  }
}

/** [marks] with [change] merged into [key]; the same object when nothing changes. */
function withMark(marks: Record<string, SessionMark>, key: string, change: Partial<SessionMark>): Record<string, SessionMark> {
  const current = marks[key] ?? {};
  const merged: Record<string, unknown> = {...current, ...change};
  if (change.settledAt === undefined && 'settledAt' in change) {
    delete merged.settledBaselineUpdatedAt;
    delete merged.settledWhileWaiting;
  }
  const next = cleanMark(merged);
  if (JSON.stringify(next ?? {}) === JSON.stringify(marks[key] ?? {})) return marks;
  const out = {...marks};
  if (next) out[key] = next; else delete out[key];
  return out;
}
