import {
  eventFailure,
  isThreadId,
  normalizeEventError,
  parseAcknowledge,
  parseBindings,
  parseConfirm,
  parseDecline,
  parseDelete,
  parseEvents,
  parseSavedBinding,
  parseStatus,
  parseWaiting,
  type EventBindingSpec,
  type EventOperation,
  type EventParams,
  type EventResult,
  type ProactiveEventsRepository,
} from './proactiveEvents.ts';

/**
 * The gateway's `events` action: `callAgent('events', {operation, args})` from `src/native/agent.ts`.
 * It resolves with the bus's answer and throws `AgentGatewayError` on `{ok:false}`.
 */
export type CallEventGateway = (operation: EventOperation, args: Record<string, unknown>) => Promise<unknown>;

const MAX_LOG = 200;
const TASK = /^\d{1,19}$/;
const BINDING = /^[a-z]+_\d+$/;

function errorCode(error: unknown): unknown {
  return error && typeof error === 'object' && 'code' in error ? (error as {code?: unknown}).code : undefined;
}
function errorMessage(error: unknown): string {
  return error instanceof Error ? error.message : String(error);
}

/** The keys of a binding body that carry a value: an absent option is left out, a null one (quiet hours off) is sent. */
function body(spec: EventBindingSpec): Record<string, unknown> {
  return Object.fromEntries(Object.entries(spec).filter(([, value]) => value !== undefined));
}

/**
 * Native gateway repository. Requests are serialized exactly as `EventParams` (no extra keys,
 * optional keys omitted), what can be checked here is refused before it crosses IPC, and every
 * answer is validated before a screen sees it.
 */
export function createNativeEventsRepository(call: CallEventGateway): ProactiveEventsRepository {
  async function run<O extends EventOperation, T>(operation: O, args: EventParams[O], parse: (raw: unknown) => EventResult<T>): Promise<EventResult<T>> {
    let raw: unknown;
    try {
      raw = await call(operation, args as Record<string, unknown>);
    } catch (error) {
      return eventFailure(normalizeEventError(errorCode(error)), errorMessage(error));
    }
    return parse(raw);
  }
  return {
    status: () => run('status', {}, parseStatus),
    async bindings(threadId) {
      if (threadId !== undefined && !isThreadId(threadId)) return eventFailure('INVALID_ARGUMENT', 'Invalid conversation');
      return run('list', threadId ? {threadId} : {}, parseBindings);
    },
    waiting: () => run('proposals', {}, parseWaiting),
    log(limit, payloads) {
      const bounded = Math.max(1, Math.min(Number.isFinite(limit) ? Math.floor(limit) : MAX_LOG, MAX_LOG));
      return run('log', payloads ? {limit: bounded, payloads: true} : {limit: bounded}, parseEvents);
    },
    async save(spec) {
      // A new binding names its conversation and what it listens to; an update names the binding.
      if (spec.id === undefined) {
        if (!isThreadId(spec.threadId)) return eventFailure('NO_CONVERSATION', 'A subscription needs a conversation');
        if (!spec.cron && (!spec.source || !spec.matchKey)) return eventFailure('INVALID_ARGUMENT', 'A subscription needs a source and a key');
      } else if (!BINDING.test(spec.id)) return eventFailure('INVALID_ARGUMENT', 'Invalid subscription');
      return run('set', body(spec), parseSavedBinding);
    },
    async remove(id) {
      if (!BINDING.test(id)) return eventFailure('INVALID_ARGUMENT', 'Invalid subscription');
      return run('delete', {id}, parseDelete);
    },
    async authorize({id, revision, decision}, authorization, permissionMode) {
      if (!BINDING.test(id) || !(revision > 0)) return eventFailure('INVALID_ARGUMENT', 'Invalid subscription');
      return run('authorize', {id, authorization, ...(permissionMode ? {permissionMode} : {}), expectedRevision: revision, expectedDecision: decision}, parseSavedBinding);
    },
    async confirm(taskId, expectedRevision, always) {
      if (!TASK.test(taskId) || !(expectedRevision > 0)) return eventFailure('INVALID_ARGUMENT', 'Invalid proposal');
      return run('confirm', always ? {taskId, expectedRevision, always} : {taskId, expectedRevision}, parseConfirm);
    },
    async decline(taskId) {
      if (!TASK.test(taskId)) return eventFailure('INVALID_ARGUMENT', 'Invalid proposal');
      return run('decline', {taskId}, parseDecline);
    },
    async acknowledge(taskId) {
      if (!TASK.test(taskId)) return eventFailure('INVALID_ARGUMENT', 'Invalid run');
      return run('acknowledge', {taskId}, parseAcknowledge);
    },
  };
}

async function unavailable<T>(): Promise<EventResult<T>> {
  return eventFailure('UNAVAILABLE', 'The event bus is not connected');
}
/** For surfaces without the native gateway (the web gallery before a fixture is chosen). */
export const unavailableEventsRepository: ProactiveEventsRepository = {
  status: unavailable, bindings: unavailable, waiting: unavailable, log: unavailable, save: unavailable,
  remove: unavailable, authorize: unavailable, confirm: unavailable, decline: unavailable, acknowledge: unavailable,
};
