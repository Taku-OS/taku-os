import type {MessageBlock} from './session';
import {hasResponse, type OptimisticSubmission, type ResponseErrorKey} from './optimisticChat.ts';

export type ChatMessageBlock = MessageBlock & {requestStopped?: boolean; responsePending?: boolean; responseError?: string; responseErrorCode?: string; responseErrorKey?: ResponseErrorKey};

/** Shared by every local row, so an unchanged row compares equal field by field. */
const NOTHING: never[] = [];

function optimisticBlocks(blocks: readonly MessageBlock[], requests: readonly OptimisticSubmission[]): ChatMessageBlock[] {
  const result: ChatMessageBlock[] = [...blocks];
  for (const [requestIndex, request] of requests.entries()) {
    const prefix = `optimistic/${request.requestId}`;
    const base = {turnId: request.turnId || prefix, parts: NOTHING, attachments: NOTHING, activity: NOTHING, status: 'running' as const, active: false};
    let userIndex = result.findIndex(block => block.id === request.userBlockId);
    let assistantIndex = result.findIndex(block => block.id === request.assistantBlockId);
    // A broker resnapshot can temporarily omit history. It is not a cancellation.
    if (request.state === 'settled' && assistantIndex < 0) continue;
    if (userIndex < 0) {
      const nextRequests = requests.slice(requestIndex + 1);
      const nextNativeIndex = result.findIndex(block => nextRequests.some(next => block.id === next.userBlockId || block.id === next.assistantBlockId));
      // A failed local attempt remains before the next request when its native rows arrive.
      userIndex = assistantIndex >= 0 ? assistantIndex : nextNativeIndex >= 0 ? nextNativeIndex : result.length;
      result.splice(userIndex, 0, {...base, id: `${prefix}/user`, role: 'user', text: request.text, ...(request.quote ? {quote: request.quote} : {})});
      if (assistantIndex >= 0) ++assistantIndex;
    } else result[userIndex] = {...result[userIndex], id: `${prefix}/user`};
    if (assistantIndex < 0) {
      assistantIndex = userIndex + 1;
      result.splice(assistantIndex, 0, {...base, id: `${prefix}/assistant`, role: 'assistant', text: '', active: true});
    }
    const assistant = result[assistantIndex];
    const responsePending = !hasResponse(assistant) && (request.state === 'sending' || request.state === 'accepted');
    const failed = !hasResponse(assistant) && (request.state === 'failed' || request.state === 'timedOut');
    const stopped = request.state === 'stopped' && !hasResponse(assistant);
    if (stopped) result[userIndex] = {...result[userIndex], status: 'stopped', active: false};
    result[assistantIndex] = {...assistant, id: `${prefix}/assistant`, responsePending,
      ...(failed ? {status: 'failed', active: false, responseError: request.error, responseErrorCode: request.errorCode, responseErrorKey: request.errorKey || 'replyFailed'} : {}),
      ...(stopped ? {status: 'stopped', active: false} : {})};
  }
  return result;
}

/** Keep an empty interrupted response with its request, without changing native/task history. */
export function chatPresentation(blocks: readonly MessageBlock[], requests: readonly OptimisticSubmission[] = []): ChatMessageBlock[] {
  const result: ChatMessageBlock[] = [];
  for (const block of optimisticBlocks(blocks, requests)) {
    const request = result[result.length - 1];
    const emptyStoppedReply = block.role === 'assistant' && block.status === 'stopped' && !block.active && !block.thinking
      && !block.text.trim() && !block.activity.length && !block.attachments.length && !block.parts?.some(part => part.card || part.replyState);
    if (emptyStoppedReply && request?.role === 'user' && request.turnId === block.turnId
      && request.status === 'stopped' && !request.active && !request.requestStopped) {
      result[result.length - 1] = {...request, requestStopped: true};
    } else {
      result.push(block);
    }
  }
  return result;
}

function sameBlock(a: ChatMessageBlock, b: ChatMessageBlock): boolean {
  const keys = Object.keys(a) as (keyof ChatMessageBlock)[];
  return keys.length === Object.keys(b).length && keys.every(key => Object.hasOwn(b, key) && a[key] === b[key]);
}

/**
 * A stretch of the conversation, from one user message up to the next, that nothing after it can
 * change: every submission that touches its blocks belongs to it and touches no other block.
 * The ends count from the start of the conversation.
 */
interface SettledTurn {blocksEnd: number; requestsEnd: number; rowsEnd: number}

const blockIdsOf = (request: OptimisticSubmission): string[] =>
  [request.userBlockId, request.assistantBlockId].filter(id => id !== undefined);

/** The last submission from [start] on that names each block. */
function claimsFrom(requests: readonly OptimisticSubmission[], start: number): Map<string, number> {
  const claims = new Map<string, number>();
  for (let index = start; index < requests.length; index++) for (const id of blockIdsOf(requests[index])) claims.set(id, index);
  return claims;
}

/**
 * Where in [requests] the submissions of a turn made of [blocks] end, given that they start at
 * [start]; or -1 when the turn cannot be projected on its own: a submission reaches outside it, or
 * two submissions claim the same block.
 */
function requestsEndOf(blocks: readonly MessageBlock[], requests: readonly OptimisticSubmission[], start: number, claims: ReadonlyMap<string, number>): number {
  const own = new Set(blocks.map(block => block.id));
  const requestsEnd = Math.max(start, ...blocks.map(block => (claims.get(block.id) ?? -1) + 1));
  const claimed = requests.slice(start, requestsEnd).flatMap(blockIdsOf);
  return claimed.every(id => own.has(id)) && new Set(claimed).size === claimed.length ? requestsEnd : -1;
}

/** The length of the common start of two lists, up to [limit]. */
function sharedLength(a: readonly unknown[], b: readonly unknown[], limit: number): number {
  let length = 0;
  while (length < limit && length < b.length && a[length] === b[length]) length++;
  return length;
}

/**
 * [chatPresentation] for one mounted conversation list, with the same result. Blocks and submissions
 * are immutable, so a turn that settled ([SettledTurn]) keeps its rows until one of its own objects is
 * replaced: a streamed delta searches and projects only the turns after the last settled one. Rows
 * projected again but equal to the last ones keep their identity, so only a changed message re-renders.
 */
export function createChatPresentation(): typeof chatPresentation {
  let shown: ChatMessageBlock[] = [];
  let settledBlocks: readonly MessageBlock[] = [];
  let settledRequests: readonly OptimisticSubmission[] = [];
  const turns: SettledTurn[] = [];
  /** The settled turn each native block id is first found in. */
  const turnOfBlock = new Map<string, number>();
  const end = (): SettledTurn => turns.at(-1) ?? {blocksEnd: 0, requestsEnd: 0, rowsEnd: 0};

  const reopenLastTurn = () => {
    const {blocksEnd} = end();
    turns.pop();
    for (const block of settledBlocks.slice(end().blocksEnd, blocksEnd))
      if (turnOfBlock.get(block.id) === turns.length) turnOfBlock.delete(block.id);
  };

  /** Reopens every settled turn that the new blocks or submissions replace, extend or refer to. */
  const reopenChangedTurns = (blocks: readonly MessageBlock[], requests: readonly OptimisticSubmission[]) => {
    const sameBlocks = sharedLength(settledBlocks, blocks, end().blocksEnd);
    // A turn ends where the next user message starts; anything else there continues it.
    while (turns.length && (end().blocksEnd > sameBlocks
      || end().blocksEnd < blocks.length && blocks[end().blocksEnd].role !== 'user')) reopenLastTurn();
    // A settled submission whose blocks are all missing shows nothing (a resnapshot left it out).
    const present = new Set(blocks.slice(end().blocksEnd).map(block => block.id));
    const live = requests.filter(request => request.state !== 'settled'
      || blockIdsOf(request).some(id => turnOfBlock.has(id) || present.has(id)));
    const sameRequests = sharedLength(settledRequests, live, end().requestsEnd);
    while (end().requestsEnd > sameRequests) reopenLastTurn();
    const referred = live.slice(end().requestsEnd).flatMap(blockIdsOf).map(id => turnOfBlock.get(id) ?? turns.length);
    const firstReferred = Math.min(turns.length, ...referred);
    while (turns.length > firstReferred) reopenLastTurn();
    return live;
  };

  return (blocks, requests = []) => {
    const live = reopenChangedTurns(blocks, requests);
    const settledRows = end().rowsEnd;
    const before = new Map(shown.slice(settledRows).map(block => [block.id, block]));
    const next = shown.slice(0, settledRows);
    const project = (blocksEnd: number, requestsEnd: number) => {
      const start = end();
      for (const block of chatPresentation(blocks.slice(start.blocksEnd, blocksEnd), live.slice(start.requestsEnd, requestsEnd))) {
        const previous = before.get(block.id);
        next.push(previous && sameBlock(previous, block) ? previous : block);
      }
    };
    const claims = claimsFrom(live, end().requestsEnd);
    for (let index = end().blocksEnd + 1; index < blocks.length; index++) {
      if (blocks[index].role !== 'user') continue;
      const turnBlocks = blocks.slice(end().blocksEnd, index);
      const requestsEnd = requestsEndOf(turnBlocks, live, end().requestsEnd, claims);
      if (requestsEnd < 0) break;
      project(index, requestsEnd);
      for (const block of turnBlocks) if (!turnOfBlock.has(block.id)) turnOfBlock.set(block.id, turns.length);
      turns.push({blocksEnd: index, requestsEnd, rowsEnd: next.length});
    }
    project(blocks.length, live.length);
    settledBlocks = blocks;
    settledRequests = live;
    if (next.length !== shown.length || next.some((block, index) => block !== shown[index])) shown = next;
    return shown;
  };
}
