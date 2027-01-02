import {
  isClockTime, isThreadId, schedulePattern,
  type EventCadence, type EventOperation, type ProactiveEventsRepository,
} from './proactiveEvents.ts';
import {createNativeEventsRepository} from './proactiveEventsRepository.ts';

/**
 * Deterministic, in-memory stand-in for the task service's event bus, for the component gallery and
 * unit tests only. It answers the gateway's `events` operations in the bus's own JSON (the shapes
 * `ProactiveEvents.control` returns) and with its error codes, so the real repository, parsers and
 * screens run against it unchanged. It is never used as a fallback for a failed native call, and
 * its sample conversations, apps and messages are invented.
 */

export const FIXTURE_NOW = Date.UTC(2026, 11, 4, 9, 30);
export const FIXTURE_MAIN_THREAD = '11111111-1111-4111-8111-111111111111';
export const FIXTURE_TASK_THREAD = '22222222-2222-4222-8222-222222222222';
export const FIXTURE_ZONE = 'Asia/Shanghai';

type Row = Record<string, unknown>;
type Seed = {
  /** Sample content language; interface copy still follows the device. */
  language?: 'en' | 'zh';
  /** `empty`: a bus nobody has subscribed to yet. */
  preset?: 'busy' | 'empty';
  now?: () => number;
  /** Every call of these operations fails with the code, to exercise error states. */
  failures?: Partial<Record<EventOperation, string>>;
};

export class FixtureBusError extends Error {
  readonly code: string;
  constructor(code: string) {
    super(code);
    this.name = 'FixtureBusError';
    this.code = code;
  }
}

const sample = {
  en: {
    plan: 'Weekday plan',
    planNote: 'Plan my day from the calendar and flag anything that clashes.', build: 'Build results',
    wechat: 'WeChat', dinner: 'Weekend dinner', dinnerText: 'Lin: Is 7 pm on Saturday OK? We can book the corner table.',
    slack: 'Slack', launch: '#launch', launchText: 'Maya: the release notes need one more pass before Friday.',
    review: 'Design review', room: 'Room 4F', work: 'Work', booked: 'Booked the 19:00 table for four at Sora.',
    reply: 'Reply to Maya', replyText: 'You said you would send the deck after lunch.', office: 'office',
  },
  zh: {
    plan: '工作日计划',
    planNote: '根据日历安排今天，并指出有冲突的地方。', build: '构建结果',
    wechat: '微信', dinner: '周末饭局', dinnerText: '小林：周六晚上 7 点可以吗？可以订靠窗那桌。',
    slack: 'Slack', launch: '#launch', launchText: 'Maya：发布说明周五前还要再过一遍。',
    review: '设计评审', room: '4F 会议室', work: '工作', booked: '已订好 Sora 19:00 的四人桌。',
    reply: '回复 Maya', replyText: '你说过午饭后会把幻灯片发过去。', office: '公司',
  },
};

/** The sample conversations: TAKU's own, and one Task an agent subscribed from. */
export const fixtureThreads = (language: 'en' | 'zh' = 'en'): {id: string; title: string}[] => [
  {id: FIXTURE_MAIN_THREAD, title: 'TAKU'}, {id: FIXTURE_TASK_THREAD, title: language === 'zh' ? '发布检查清单' : 'Release checklist'}];

export interface FixtureEventBus {
  /** The gateway's `events {operation, args}` action. Rejects with `{code}` as the gateway does. */
  call(operation: EventOperation, args: Record<string, unknown>): Promise<unknown>;
  /** The gateway's `readTaskDetail` for a confirmed proposal: queued, then running, then completed. */
  task(taskId: string): Promise<{taskId: string; state: string; prompt: string; message: string}>;
  /** Makes a proposal due, as the bus's timer would. */
  propose(bindingId: string, eventIds: string[]): string;
  /** Puts an open proposal off on the bus, as its notification does. */
  hold(taskId: string): void;
  /** Its time came: the same proposal asks again, with a new answer window. */
  resurface(taskId: string): void;
  /** An agent's own `subscribe` of a schedule: it asks the user for a grant at once. */
  schedule(spec: {threadId: string; cron: {expr: string; timeZone?: string}; label: string; instructions: string; requestedScope?: unknown}): string;
  /** Ends a confirmed or preauthorized run of [bindingId] because it needs the user. */
  block(bindingId: string, reason: {code: string; detail: string; message: string}): string;
  repository: ProactiveEventsRepository;
}

/** The next run of a schedule the page can word, on this device's clock; an hour ahead for any other expression. */
function nextFire(expr: string, now: number): number {
  const pattern = schedulePattern(expr);
  if (pattern.kind === 'custom') return now + 3_600_000;
  const start = new Date(now);
  for (let day = 0; day < 8; day++) {
    const at = new Date(start.getFullYear(), start.getMonth(), start.getDate() + day, pattern.hour, pattern.minute, 0, 0);
    const weekday = at.getDay();
    const matches = pattern.kind === 'daily' || (pattern.kind === 'weekdays' ? weekday >= 1 && weekday <= 5 : pattern.days.includes(weekday));
    if (matches && at.getTime() > now) return at.getTime();
  }
  return now + 3_600_000;
}

export function createFixtureEventBus(seed: Seed = {}): FixtureEventBus {
  const now = seed.now ?? (() => FIXTURE_NOW);
  const s = sample[seed.language ?? 'en'];
  let seq = 1;
  const bindings = new Map<string, Row>();
  const events: Row[] = [];
  const deliveries: {bindingId: string; state: 'pending' | 'buffered'}[] = [];
  const wakes: Row[] = [];
  const reads = new Map<string, number>();

  const fail = (code: string): never => { throw new FixtureBusError(code); };

  /** `ProactiveEventBus.setBinding`, for the fields the page writes. */
  function set(spec: Row): Row {
    const allowed = ['id', 'threadId', 'source', 'matchKey', 'cadence', 'debounceMs', 'batchWindowMs', 'quietWindowMs', 'doNotDisturb', 'cron', 'label',
      'instructions', 'enabled', 'authorization', 'permissionMode', 'expectedRevision', 'expectedDecision', 'requestedScope'];
    if (Object.keys(spec).some(key => !allowed.includes(key))) fail('UNSUPPORTED_PARAMETER');
    const before = typeof spec.id === 'string' && spec.id ? bindings.get(spec.id) ?? fail('EVENT_BINDING_NOT_FOUND') : null;
    if (before && 'expectedRevision' in spec && spec.expectedRevision !== before.revision) fail('EVENT_BINDING_STALE_REVISION');
    if (before && 'authorization' in spec && !('expectedRevision' in spec)) fail('EVENT_REVISION_REQUIRED');
    if (before?.once) fail('EVENT_WAIT_IMMUTABLE');
    const threadId = before ? before.threadId : spec.threadId;
    if (!isThreadId(threadId)) fail('EVENT_THREAD_INVALID');
    const cronSpec = spec.cron && typeof spec.cron === 'object' ? spec.cron as Row : null;
    const cronBinding = !!cronSpec || !!before?.cron;
    const source = cronBinding ? 'cron' : String(spec.source ?? before?.source ?? '');
    if (!/^[a-z][a-z0-9_.-]{1,63}$/.test(source)) fail('EVENT_SOURCE_INVALID');
    if (!cronBinding && (source === 'cron' || source === 'timer')) fail('EVENT_SOURCE_RESERVED');
    const cadence = String(spec.cadence ?? before?.cadence ?? 'immediate') as EventCadence;
    if (!['immediate', 'batch', 'silent_buffer'].includes(cadence)) fail('EVENT_CADENCE_INVALID');
    if (!before && [...bindings.values()].filter(binding => binding.threadId === threadId).length >= 32) fail('EVENT_BINDING_CAPACITY');
    const id = before ? String(before.id) : `bnd_${seq++}`;
    const matchKey = cronBinding ? id : String(spec.matchKey ?? before?.matchKey ?? '');
    if (matchKey !== '*' && !/^[A-Za-z0-9_.:@/+=-]{1,120}$/.test(matchKey)) fail('EVENT_MATCH_KEY_INVALID');
    // Any change withdraws a grant unless the edit states it again; without a grant a new binding asks first.
    const authorization = String(spec.authorization ?? 'proposal');
    const permissionMode = String(spec.permissionMode ?? before?.permissionMode ?? 'readOnly');
    if (!['preauthorized', 'proposal'].includes(authorization)) fail('EVENT_AUTHORIZATION_INVALID');
    if (!['readOnly', 'ask'].includes(permissionMode)) fail('EVENT_PERMISSION_MODE_INVALID');
    let batch = Number(spec.batchWindowMs ?? before?.batchWindowMs ?? 0);
    const quiet = Number(spec.quietWindowMs ?? before?.quietWindowMs ?? 0);
    if (cadence === 'batch' && batch === 0 && quiet === 0) batch = 60_000;
    const binding: Row = {
      id, threadId, source, matchKey, cadence, debounceMs: 0, batchWindowMs: cadence === 'batch' ? batch : 0, quietWindowMs: cadence === 'batch' ? quiet : 0,
      authorization, permissionMode, label: String(spec.label ?? before?.label ?? '').trim(), instructions: String(spec.instructions ?? before?.instructions ?? ''),
      enabled: typeof spec.enabled === 'boolean' ? spec.enabled : before?.enabled ?? true, once: false,
      createdBy: before ? before.createdBy : 'user', createdAt: before ? before.createdAt : now(), updatedAt: now(), revision: before ? Number(before.revision) + 1 : 1,
    };
    binding.requestedScope = spec.requestedScope ?? before?.requestedScope ?? {capabilities: [], packages: []};
    const window = 'doNotDisturb' in spec ? spec.doNotDisturb : before?.doNotDisturb;
    if (window !== null && window !== undefined) {
      const value = window as Row;
      if (!isClockTime(value.start) || !isClockTime(value.end) || value.start === value.end) fail('EVENT_DND_INVALID');
      binding.doNotDisturb = {start: value.start, end: value.end, timeZone: String(value.timeZone ?? FIXTURE_ZONE)};
    }
    if (cronBinding) {
      const cron = cronSpec ?? before?.cron as Row;
      const expr = String(cron.expr ?? '').trim().split(/\s+/).join(' ');
      if (expr.split(' ').length !== 5 || !/^[\d*,/ -]+$/.test(expr) || expr.split(' ').some((part, index) => /^\d+$/.test(part) && Number(part) > [59, 23, 31, 12, 7][index])) fail('EVENT_CRON_INVALID');
      binding.cron = {expr, timeZone: String(cron.timeZone ?? FIXTURE_ZONE), nextFireAt: nextFire(expr, now()),
        lastFiredAt: before?.cron ? (before.cron as Row).lastFiredAt : 0};
    }
    bindings.set(id, binding);
    if (!binding.enabled) for (let i = deliveries.length - 1; i >= 0; i--) if (deliveries[i].bindingId === id && deliveries[i].state === 'pending') deliveries.splice(i, 1);
    return binding;
  }

  function event(source: string, matchKey: string, payload: Row, producer: Row, agoMs: number): string {
    const id = `evt_${seq++}`;
    events.push({id, source, matchKey, dedupeKey: '', payload, receivedAt: now() - agoMs, producer});
    return id;
  }

  function propose(bindingId: string, eventIds: string[], agoMs = 0): string {
    const binding = bindings.get(bindingId) ?? fail('EVENT_BINDING_NOT_FOUND');
    const taskId = String(now() - agoMs + wakes.length);
    wakes.push({taskId, kind: 'proposal', state: 'proposed', bindingId, threadId: binding.threadId, eventIds, createdAt: now() - agoMs, proposedAt: now() - agoMs, binding: {...binding}});
    return taskId;
  }

  if (seed.preset !== 'empty') {
    const quiet = {start: '22:30', end: '07:30'};
    const memory = {kind: 'firstParty', id: 'org.agentos.memory', threadId: ''};
    const notification = set({threadId: FIXTURE_MAIN_THREAD, source: 'notification', matchKey: '*', cadence: 'batch', batchWindowMs: 300_000, quietWindowMs: 60_000,
      authorization: 'proposal', doNotDisturb: quiet});
    const calendar = set({threadId: FIXTURE_MAIN_THREAD, source: 'calendar', matchKey: '*', authorization: 'proposal', doNotDisturb: quiet});
    set({threadId: FIXTURE_MAIN_THREAD, source: 'subagent', matchKey: '*', authorization: 'preauthorized', doNotDisturb: quiet});
    const nudges = set({threadId: FIXTURE_MAIN_THREAD, source: 'memory_nudge', matchKey: '*', cadence: 'silent_buffer', authorization: 'proposal', doNotDisturb: quiet});
    const plan = set({threadId: FIXTURE_MAIN_THREAD, cron: {expr: '0 8 * * 1-5'}, label: s.plan, instructions: s.planNote, authorization: 'preauthorized', doNotDisturb: quiet});
    (plan.cron as Row).lastFiredAt = now() - 9.5 * 3_600_000;
    // The sources above are as the page creates them (no stored label). This one an agent asked
    // for from inside a Task, with its own label: an agent's bindings always ask first.
    const build = set({threadId: FIXTURE_TASK_THREAD, source: 'thread', matchKey: 'build-done', authorization: 'proposal', label: s.build, doNotDisturb: quiet});
    build.createdBy = 'agent';

    event('cron', String(plan.id), {scheduledFor: new Date(now() - 9.5 * 3_600_000).toISOString(), expr: '0 8 * * 1-5', timeZone: FIXTURE_ZONE}, {kind: 'cron', id: '', threadId: ''}, 9.5 * 3_600_000);
    event('subagent', 'completed', {taskId: '1796300000000', status: 'completed', summary: s.booked, parentTaskId: '', threadId: FIXTURE_TASK_THREAD, finishedAt: now() - 62 * 60_000},
      {kind: 'firstParty', id: 'broker', threadId: FIXTURE_TASK_THREAD}, 62 * 60_000);
    const nudge = event('memory_nudge', 'memory:followup', {origin: 'memory', nudgeId: 15, kind: 'followup', title: s.reply, summary: s.replyText, anchor: 'com.slack', createdAt: now() - 40 * 60_000}, memory, 40 * 60_000);
    deliveries.push({bindingId: String(nudges.id), state: 'buffered'});
    const slack = event('notification', 'com.slack', {packageName: 'com.slack', appName: s.slack, title: s.launch, text: s.launchText, postedAt: now() - 4 * 60_000}, memory, 4 * 60_000);
    const wechat = event('notification', 'com.tencent.mm', {packageName: 'com.tencent.mm', appName: s.wechat, title: s.dinner, text: s.dinnerText, conversation: s.dinner, postedAt: now() - 3 * 60_000}, memory, 3 * 60_000);
    const review = event('calendar', 'cal-3', {eventId: 42, title: s.review, begin: now() + 12 * 60_000, end: now() + 72 * 60_000, allDay: false, startsInMinutes: 14,
      location: s.room, calendarName: s.work, attendees: [{name: 'Zile', status: 'accepted'}], attendeeCount: 4}, {kind: 'firstParty', id: 'org.agentos.assistant', threadId: ''}, 2 * 60_000);
    const built = event('thread', 'build-done', {result: 'green', branch: 'main'}, {kind: 'thread', id: '', threadId: FIXTURE_MAIN_THREAD}, 90_000);
    void nudge;
    propose(String(notification.id), [slack, wechat], 2 * 60_000);
    propose(String(calendar.id), [review], 110_000);
    propose(String(build.id), [built], 80_000);
  }

  const counts = (id: unknown, state: 'pending' | 'buffered') => deliveries.filter(delivery => delivery.bindingId === id && delivery.state === state).length;
  const listed = (threadId?: unknown) => [...bindings.values()].filter(binding => !threadId || binding.threadId === threadId)
    .sort((a, b) => Number(a.createdAt) - Number(b.createdAt) || Number(String(a.id).slice(4)) - Number(String(b.id).slice(4)))
    .map(binding => ({...binding, pending: counts(binding.id, 'pending'), buffered: counts(binding.id, 'buffered')}));
  const open = () => wakes.filter(wake => wake.state === 'proposed' || wake.state === 'snoozed');
  /** A schedule with a run that asks, now or later, asks through that run. */
  const grants = () => [...bindings.values()].filter(binding => binding.grantPending && !open().some(wake => wake.bindingId === binding.id));
  /** The newest run of a binding, where nothing else of it waits. One changed or allowed since has answered what the run asked. */
  const blocked = () => wakes.filter(item => item.outcome === 'needs_user' && !item.acknowledgedAt
    && wakes.filter(other => other.bindingId === item.bindingId).pop() === item && !bindings.get(String(item.bindingId))?.grantPending
    && bindings.get(String(item.bindingId))?.revision === (item.binding as Row).revision);
  /** One answer to what a binding asks: its schedule, and every run that waits for the same yes or no. */
  function answer(binding: Row, state: 'confirmed' | 'declined') {
    for (const item of open()) if (item.bindingId === binding.id && (item.binding as Row).revision === binding.revision)
      Object.assign(item, {state, permissionMode: binding.permissionMode, settledAt: now()});
  }
  /** The question was answered without changing the binding: an answer that saw it open comes too late. */
  function answered(binding: Row) {
    delete binding.grantPending;
    binding.decision = Number(binding.decision ?? 0) + 1;
  }
  const wake = (taskId: unknown): Row => wakes.find(item => item.taskId === taskId) ?? fail('EVENT_WAKE_NOT_FOUND');

  async function call(operation: EventOperation, args: Record<string, unknown>): Promise<unknown> {
    const failure = seed.failures?.[operation];
    if (failure) fail(failure);
    // The gateway serializes requests: a value that does not survive JSON never reaches the bus.
    const input = JSON.parse(JSON.stringify(args)) as Row;
    switch (operation) {
      case 'status':
        return {schema: 'taku.events.status/1', bindings: bindings.size, events: events.length, pendingDeliveries: deliveries.filter(d => d.state === 'pending').length,
          bufferedDeliveries: deliveries.filter(d => d.state === 'buffered').length, openProposals: open().length, pendingGrants: grants().length, blockedRuns: blocked().length,
          limits: {bindingsPerConversation: 32, bindings: 256, payloadBytes: 8192, eventsPerWake: 50, bufferedPerConversation: 200, sourceEventsPerMinute: 120,
            conversationEmitsPerHour: 30, agentWaitWakesPerDay: 24, waitMs: [60_000, 86_400_000], debounceMs: 10_000, immediateCeilingMs: 30_000,
            batchWindowMs: [10_000, 21_600_000], quietWindowMs: [5_000, 3_600_000], retentionMs: 604_800_000, proposalTtlMs: 86_400_000, cronCatchUpMs: 1_800_000},
          firstPartySources: [
            {source: 'notification', producers: ['org.agentos.memory'], bindableBy: 'user'},
            {source: 'location_arrival', producers: ['org.agentos.environment.arrival'], bindableBy: 'user'},
            {source: 'calendar', producers: ['org.agentos.assistant'], bindableBy: 'user'},
            {source: 'subagent', producers: ['broker'], bindableBy: 'user_or_agent'},
            {source: 'memory_nudge', producers: ['org.agentos.memory', 'org.agentos.proactivity'], bindableBy: 'user'},
          ]};
      case 'list': return {bindings: listed(input.threadId)};
      case 'set': return {binding: {...set(input)}};
      case 'delete': {
        if (!bindings.has(String(input.id))) fail('EVENT_BINDING_NOT_FOUND');
        const dropped = deliveries.filter(delivery => delivery.bindingId === input.id).length;
        for (let i = deliveries.length - 1; i >= 0; i--) if (deliveries[i].bindingId === input.id) deliveries.splice(i, 1);
        bindings.delete(String(input.id));
        return {deleted: input.id, droppedDeliveries: dropped};
      }
      case 'authorize': {
        const binding = bindings.get(String(input.id)) ?? fail('EVENT_BINDING_NOT_FOUND');
        const yes = input.authorization === 'preauthorized', decision = Number(binding.decision ?? 0);
        if (Number(input.expectedRevision) > 0 && input.expectedRevision !== binding.revision) fail('EVENT_BINDING_STALE_REVISION');
        if ((yes || 'expectedDecision' in input) && Number(input.expectedDecision ?? 0) !== decision) fail('EVENT_BINDING_STALE_REVISION');
        if (!['preauthorized', 'proposal'].includes(String(input.authorization))) fail('EVENT_AUTHORIZATION_INVALID');
        if (yes && !(Number(input.expectedRevision) > 0)) fail('EVENT_REVISION_REQUIRED');
        const permissionMode = String(input.permissionMode ?? binding.permissionMode);
        if (!['readOnly', 'ask'].includes(permissionMode)) fail('EVENT_PERMISSION_MODE_INVALID');
        if (yes) answer(binding, 'confirmed');
        else if (binding.grantPending) { answer(binding, 'declined'); answered(binding); }
        // Saying no to a schedule that never had a grant only answers its question.
        if (input.authorization !== binding.authorization || yes || permissionMode !== binding.permissionMode) {
          Object.assign(binding, {authorization: input.authorization, permissionMode, revision: Number(binding.revision) + 1, updatedAt: now()});
          delete binding.grantPending;
          delete binding.decision;
        }
        return {binding: {...binding}};
      }
      case 'proposals': return {proposals: open().map(item => ({...item})), grants: grants().map(item => ({...item})), blocked: blocked().map(item => ({...item}))};
      case 'confirm': {
        const item = wake(input.taskId);
        if (!open().includes(item)) fail('EVENT_PROPOSAL_NOT_OPEN');
        const binding = bindings.get(String(item.bindingId));
        if (!(Number(input.expectedRevision) > 0)) fail('EVENT_REVISION_REQUIRED');
        if (!binding || binding.revision !== input.expectedRevision || binding.revision !== (item.binding as Row).revision) return fail('EVENT_BINDING_STALE_REVISION');
        const permissionMode = String(binding.permissionMode);
        answered(binding);
        if (input.always === true) {
          Object.assign(binding, {authorization: 'preauthorized', revision: Number(binding.revision) + 1, updatedAt: now()});
          delete binding.decision;
          item.binding = {...binding};
        }
        Object.assign(item, {state: 'confirmed', permissionMode, settledAt: now()});
        return {taskId: item.taskId, state: 'queued', permissionMode};
      }
      case 'decline': {
        const item = wake(input.taskId);
        if (!open().includes(item)) fail('EVENT_PROPOSAL_NOT_OPEN');
        Object.assign(item, {state: 'declined', settledAt: now()});
        const binding = bindings.get(String(item.bindingId));
        if (binding) answered(binding);
        return {taskId: item.taskId, state: 'declined'};
      }
      case 'acknowledge': {
        const item = wake(input.taskId);
        if (item.state !== 'finished') fail('EVENT_WAKE_NOT_FINISHED');
        item.acknowledgedAt = now();
        return {taskId: item.taskId, state: 'acknowledged'};
      }
      case 'log': {
        const limit = Math.max(1, Math.min(Number(input.limit ?? 50), 200));
        return {events: events.slice().reverse().slice(0, limit).map(item => {
          const {payload, ...rest} = item;
          return input.payloads === true ? {...rest, payload} : rest;
        })};
      }
      default: return fail('EVENT_ACTION_INVALID');
    }
  }

  return {
    call,
    async task(taskId) {
      const item = wakes.find(candidate => candidate.taskId === taskId);
      if (!item || open().includes(item)) throw new FixtureBusError('TASK_NOT_FOUND');
      const read = (reads.get(taskId) ?? 0) + 1;
      reads.set(taskId, read);
      const state = item.state === 'declined' ? 'cancelled' : read === 1 ? 'queued' : read === 2 ? 'running' : 'completed';
      return {taskId, state, prompt: '', message: state === 'queued' ? 'Event wake queued; awaiting execution.' : ''};
    },
    propose: (bindingId, eventIds) => propose(bindingId, eventIds),
    hold(taskId) { wake(taskId).state = 'snoozed'; },
    resurface(taskId) { Object.assign(wake(taskId), {state: 'proposed', proposedAt: now()}); },
    schedule(spec) {
      return String(Object.assign(set(spec), {createdBy: 'agent', grantPending: true}).id);
    },
    block(bindingId, reason) {
      const taskId = propose(bindingId, []);
      Object.assign(wake(taskId), {state: 'finished', outcome: 'needs_user', reason, settledAt: now()});
      // It ran, so its schedule has its answer: allowed, or for this run only.
      const binding = bindings.get(bindingId);
      if (binding?.grantPending) answered(binding);
      return taskId;
    },
    repository: createNativeEventsRepository(call),
  };
}

/** The gallery's repository on the sample bus. */
export function createFixtureEventsRepository(seed: Seed = {}): ProactiveEventsRepository {
  return createFixtureEventBus(seed).repository;
}
