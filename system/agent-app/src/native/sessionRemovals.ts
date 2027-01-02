import {callAgent} from './agent';

/** `restore` brings an archived conversation back into the list. */
export type RemovalTarget = 'archive' | 'delete' | 'restore';
/** The broker's record of a request. One it no longer has, or never had, is answered without a `requestId`. */
export type RemovalReceipt = {
  threadId: string; requestId: string; target: RemovalTarget; accepted: boolean; completed: boolean;
  phase: string; targetReached: boolean; outcome?: string; cleanedCount: number; resourceCount: number;
};
/** What was asked for: the target as the user chose it, which the broker's record may no longer have. */
export type RemovalRequest = {threadId: string; target: RemovalTarget; requestId: string};
/**
 * What became of a request. Only `reached` says that it was carried out; `pending` that nobody can
 * say yet; `noRecord` that there was no such conversation; `superseded` that another request took its place.
 */
export type RemovalOutcome = 'reached' | 'pending' | 'noRecord' | 'superseded';

const ASK_EVERY_MS = 300, ASK_FOR_MS = 30_000;

const removals = (params: Record<string, unknown>) => callAgent<RemovalReceipt>('manageAssistant', {operation: 'sessions/removals', ...params});

/**
 * Archives, deletes or restores a conversation: the one path from this app into the broker's durable
 * removal records, which agents write through the same `sessions/removals`. `accepted` says the request
 * is on disk; the broker then hides the conversation from both lists until it has carried it out.
 * With [requireIdle] an archive is refused rather than stop anything (`THREAD_BUSY`, `THREAD_QUEUED`,
 * `SESSION_IDLE_UNCONFIRMED`): the broker checks and accepts in one step.
 */
export function submitRemoval(threadId: string, target: RemovalTarget, {requireIdle = false} = {}): Promise<RemovalReceipt> {
  return removals({action: 'submit', threadId, target, ...(requireIdle ? {requireIdle} : {})});
}

/** A deletion takes an unfinished request over under the same request ID, so the target has to match as well. */
function outcomeOf({threadId, target, requestId}: RemovalRequest, now: RemovalReceipt): RemovalOutcome {
  if (!now.requestId || now.threadId !== threadId) return 'pending';
  // A record for the same target may predate this submission. Without its ID, reread both lists and withhold delivery.
  if (now.target !== target || now.requestId !== requestId) return 'superseded';
  if (!now.accepted || !now.completed) return 'pending';
  return now.targetReached ? 'reached' : now.outcome === 'no_record' ? 'noRecord' : 'pending';
}

/** Asks the broker once what became of [request]; `pending` when it cannot say. Never rejects. */
export async function checkRemoval(request: RemovalRequest): Promise<RemovalOutcome> {
  const {threadId, requestId} = request;
  try {
    let now = await removals({action: 'get', threadId, ...(requestId ? {requestId} : {})});
    // Asked for by its ID, a request that another one replaced is merely unavailable: the conversation's current record tells.
    if (requestId && !now.requestId) now = await removals({action: 'get', threadId});
    return outcomeOf(request, now);
  } catch { return 'pending'; }
}

/**
 * Follows [request], answered with [receipt], closely until the broker is done with it. It gives up after
 * a while with `pending`: a cleanup that keeps failing is retried by the broker for as long as it takes.
 */
export async function removalDone(request: RemovalRequest, receipt: RemovalReceipt): Promise<RemovalOutcome> {
  const until = Date.now() + ASK_FOR_MS;
  let outcome = outcomeOf(request, receipt);
  while (outcome === 'pending' && Date.now() < until) {
    await new Promise(resolve => setTimeout(resolve, ASK_EVERY_MS));
    outcome = await checkRemoval(request);
  }
  return outcome;
}
