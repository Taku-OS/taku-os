import {list, record, string, type Json, type SessionView} from './session.ts';
import {parseMainReply} from './genuiCompose.ts';
import {sameMainReplySource} from './genui.ts';

export interface SessionCursor {brokerEpoch: string; afterSeq: number}
export interface SessionEvent {
  schema: 'taku.session-events/1';
  brokerEpoch: string;
  threadId: string;
  seq: number;
  method: string;
  params: Json;
}
interface StreamTurn {data: Json; itemIds: string[]; items: Record<string, Json>}
export interface SessionStream {
  threadId: string;
  brokerEpoch: string;
  seq: number;
  revision: number;
  ready: boolean;
  needsResync: boolean;
  thread: Json;
  turnIds: string[];
  turns: Record<string, StreamTurn>;
}

export function emptySessionStream(threadId: string): SessionStream {
  return {threadId, brokerEpoch: '', seq: 0, revision: 0, ready: false, needsResync: false,
    thread: {id: threadId}, turnIds: [], turns: {}};
}

function normalizeTurn(value: unknown, fallback: string): StreamTurn {
  const data = record(value), items: Record<string, Json> = {}, itemIds: string[] = [];
  list(data.items).forEach((raw, index) => {
    const item = record(raw), id = string(item.id) || `item-${index}`;
    if (!items[id]) itemIds.push(id);
    items[id] = {...item, id};
  });
  return {data: {...data, id: string(data.id) || fallback}, itemIds, items};
}

/** The model's public reasoning summary, as it is written (SESSION_STREAMING.md). */
const REASONING_SUMMARY_DELTA = 'item/reasoning/summaryTextDelta';
const MAX_SUMMARY_PARTS = 64;

/**
 * A snapshot is the whole thread, yet a relay may leave a reasoning summary out of it: one that
 * predates this event, or one that keeps only the newest summaries. A record without a `summary`
 * field keeps the summary this client was already given for the same record; an empty `summary`
 * is the relay saying there is none.
 */
function keepShownReasoning(turn: StreamTurn, before: SessionStream): StreamTurn {
  const shown = before.turns[string(turn.data.id)];
  if (!shown) return turn;
  let items = turn.items;
  for (const id of turn.itemIds) {
    const item = turn.items[id], prior = shown.items[id];
    if (item.type !== 'reasoning' || item.summary !== undefined || prior?.type !== 'reasoning' || !list(prior.summary).length) continue;
    if (items === turn.items) items = {...turn.items};
    items[id] = {...item, summary: prior.summary};
  }
  return items === turn.items ? turn : {...turn, items};
}

function upsertItem(turn: StreamTurn, item: Json): StreamTurn {
  const id = string(item.id);
  if (!id) return turn;
  return {...turn, itemIds: turn.items[id] ? turn.itemIds : [...turn.itemIds, id], items: {...turn.items, [id]: item}};
}

// Match LiveCallRepository.decorate. Native turn order is authoritative, including ties.
function placeCalls(ids: string[], turns: SessionStream['turns']): string[] {
  const calls = ids.filter(id => id.startsWith('live-call:'));
  if (!calls.length) return ids;
  const started = (id: string) => Number(turns[id].items[id]?.startedAt || turns[id].data.startedAtMs || 0);
  calls.sort((a, b) => started(a) - started(b));
  const ordered: string[] = [];
  let index = 0;
  for (const id of ids) {
    if (id.startsWith('live-call:')) continue;
    const data = turns[id].data;
    const time = [data.startedAtMs, data.startedAt, data.createdAt, data.timestamp, data.completedAt]
      .map(Number).find(n => n > 0) || 0;
    const ms = time < 100_000_000_000 ? time * 1000 : time;
    while (index < calls.length && started(calls[index]) < ms) ordered.push(calls[index++]);
    ordered.push(id);
  }
  return ordered.concat(calls.slice(index));
}

/** A snapshot replaces the generation, including historical IDs; never merge live and rollout IDs. */
export function reduceSessionEvent(state: SessionStream, value: unknown): SessionStream {
  const event = record(value), method = string(event.method), params = record(event.params);
  if (event.schema !== 'taku.session-events/1' || event.threadId !== state.threadId) return state;
  const brokerEpoch = string(event.brokerEpoch), seq = event.seq;
  if (!brokerEpoch || typeof seq !== 'number' || !Number.isSafeInteger(seq) || seq < 0)
    return {...state, ready: false, needsResync: true};
  if (method === 'session/heartbeat') return state;
  // Out of band: a reaction decided after its message arrived repeats the last sequence and is
  // applied in place; an unknown message waits for the next snapshot, which carries it.
  if (method === 'session/reaction') {
    if (state.needsResync || brokerEpoch !== state.brokerEpoch) return state;
    const turn = state.turns[string(params.turnId)], item = turn?.items[string(params.itemId)];
    if (!turn || !item || item.type !== 'userMessage') return state;
    const reaction = typeof params.reaction === 'string' ? params.reaction : '';
    return {...state, turns: {...state.turns, [string(params.turnId)]: upsertItem(turn, {...item, reaction})}, revision: state.revision + 1};
  }
  // Out of band: a Live Talk call record saved or retitled after hangup updates the chat in place.
  if (method === 'session/liveCall') {
    if (state.needsResync || brokerEpoch !== state.brokerEpoch) return state;
    const call = record(params.call), callId = string(call.callId);
    if (!callId) return state;
    const turnId = `live-call:${callId}`;
    const existing = state.turns[turnId] || normalizeTurn({id: turnId, status: 'completed'}, turnId);
    const nextItem = {...call, type: 'liveCall', id: turnId};
    if (state.turns[turnId] && JSON.stringify(existing.items[turnId]) === JSON.stringify(nextItem)) return state;
    const updated = upsertItem(existing, nextItem);
    const turnIds = state.turns[turnId] ? state.turnIds : [...state.turnIds, turnId];
    const turns = {...state.turns, [turnId]: updated};
    return {...state, turnIds: placeCalls(turnIds, turns), turns, revision: state.revision + 1};
  }
  if (method === 'session/resync') return {...state, ready: false, needsResync: true};
  if (method === 'session/snapshot') {
    const thread = record(params.thread);
    if (thread.id !== state.threadId) return {...state, ready: false, needsResync: true};
    // Ignore a delayed duplicate snapshot once newer increments have been applied.
    if (brokerEpoch === state.brokerEpoch && seq < state.seq && !state.needsResync) return state;
    const turnIds: string[] = [], turns: Record<string, StreamTurn> = {};
    list(thread.turns).forEach((raw, index) => {
      const turn = keepShownReasoning(normalizeTurn(raw, `turn-${index}`), state), id = string(turn.data.id);
      if (!turns[id]) turnIds.push(id);
      turns[id] = turn;
    });
    return {...state, brokerEpoch, seq, thread, turnIds: placeCalls(turnIds, turns), turns, ready: true, needsResync: false, revision: state.revision + 1};
  }
  if (state.needsResync) return state;
  if (method === 'session/ready') {
    return state.brokerEpoch === brokerEpoch && state.seq === seq
      ? {...state, ready: true} : {...state, ready: false, needsResync: true};
  }
  if (state.brokerEpoch !== brokerEpoch) return {...state, ready: false, needsResync: true};
  if (seq <= state.seq) return state;
  if (seq !== state.seq + 1) return {...state, ready: false, needsResync: true};
  let next = {...state, seq, ready: true};
  if (method === 'thread/name/updated') return {...next, thread: {...state.thread, name: params.threadName ?? params.name}, revision: state.revision + 1};
  if (method === 'thread/status/changed') return {...next, thread: {...state.thread, status: params.status}, revision: state.revision + 1};
  const sourceTurn = record(params.turn);
  const turnId = string(params.turnId) || string(sourceTurn.id);
  if (!turnId) return next;
  const existing = state.turns[turnId];
  let turn = existing || normalizeTurn({id: turnId, status: 'inProgress'}, turnId);
  const source = record(params.item), itemId = string(source.id) || string(params.itemId);
  if (method === 'session/reply') {
    const reply = parseMainReply(params.reply, state.threadId, turnId), items = list(params.items).map(record);
    if (!reply || !Array.isArray(params.items) || !items.length
      || items.some(item => typeof item.id !== 'string' || !reply.provenance.sourceItemIds.includes(item.id) || item.type !== 'agentMessage'
        || item.replyId !== undefined && item.replyId !== reply.id || item.text !== (item.replyId === reply.id ? reply.readableText : ''))
      || items.filter(item => item.replyId === reply.id).length !== 1 || new Set(items.map(item => item.id)).size !== items.length)
      return {...state, ready: false, needsResync: true};
    const prior = parseMainReply(record(turn.data.mainReplies)[reply.id], state.threadId, turnId);
    if (prior && !sameMainReplySource(prior, reply)) return {...state, ready: false, needsResync: true};
    if (prior && prior.revision >= reply.revision) return next;
    turn = {...turn, data: {...turn.data, mainReplies: {...record(turn.data.mainReplies), [reply.id]: reply}}};
    for (const item of items) turn = upsertItem(turn, {...turn.items[string(item.id)], ...item});
  } else if (method === 'item/agentMessage/delta' && itemId) {
    const prior = turn.items[itemId];
    // Completed text is authoritative even if a late source notification has a newer relay seq.
    if (prior?._streamCompleted === true || prior?.replyId
      || Object.values(record(turn.data.mainReplies)).some(reply => list(record(record(reply).provenance).sourceItemIds).includes(itemId))) return next;
    turn = upsertItem(turn, {...prior, id: itemId, type: 'agentMessage',
      text: string(prior?.text) + string(params.delta), _streamCompleted: false});
  } else if (method === REASONING_SUMMARY_DELTA && itemId) {
    const prior = turn.items[itemId], delta = string(params.delta);
    // A completed summary is authoritative, and a summary only ever belongs to a reasoning record.
    if (!delta || prior?._streamCompleted === true || prior && prior.type !== 'reasoning') return next;
    const index = typeof params.summaryIndex === 'number' && Number.isSafeInteger(params.summaryIndex)
      && params.summaryIndex >= 0 && params.summaryIndex < MAX_SUMMARY_PARTS ? params.summaryIndex : 0;
    const summary = list(prior?.summary).map(string);
    while (summary.length <= index) summary.push('');
    summary[index] += delta;
    turn = upsertItem(turn, {...prior, id: itemId, type: 'reasoning', summary, _streamCompleted: false});
  } else if ((method === 'item/started' || method === 'item/completed') && itemId) {
    const prior = turn.items[itemId], completed = method === 'item/completed';
    if (!completed && prior?._streamCompleted === true) return next;
    turn = upsertItem(turn, {...prior, ...source, id: itemId,
      ...(prior?.replyId ? {text: prior.text, replyId: prior.replyId} : {}),
      // Started can follow a delta during recovery; metadata must not erase the prefix.
      ...(!completed && typeof prior?.text === 'string' ? {text: prior.text} : {}),
      ...(!completed && list(prior?.summary).length ? {summary: prior?.summary} : {}),
      _streamCompleted: completed});
  } else if (method === 'turn/started' || method === 'turn/completed') {
    const completed = method === 'turn/completed';
    turn = {...turn, data: {...turn.data, ...sourceTurn,
      status: sourceTurn.status || (completed ? 'completed' : 'inProgress')}};
    // A terminal turn may carry only its last message, not the whole item history.
    for (const raw of list(sourceTurn.items)) {
      const item = record(raw), id = string(item.id), prior = turn.items[id];
      turn = upsertItem(turn, {...prior, ...item,
        ...(prior?.replyId ? {text: prior.text, replyId: prior.replyId} : {}),
        ...(!completed && typeof prior?.text === 'string' ? {text: prior.text} : {}),
        _streamCompleted: completed || prior?._streamCompleted === true});
    }
    if (completed) {
      turn = {...turn, items: Object.fromEntries(turn.itemIds.map(id => [id, {...turn.items[id], _streamCompleted: true}]))};
    }
  } else return next;
  const turns = {...state.turns, [turnId]: turn};
  const ids = existing ? state.turnIds : [...state.turnIds, turnId];
  next = {...next, revision: state.revision + 1, turns,
    turnIds: !existing || method.startsWith('turn/') ? placeCalls(ids, turns) : ids};
  return next;
}

export function reduceSessionBatch(state: SessionStream, events: unknown[]): SessionStream {
  return events.reduce<SessionStream>(reduceSessionEvent, state);
}

export function streamCursor(state: SessionStream): SessionCursor | undefined {
  return state.brokerEpoch && !state.needsResync ? {brokerEpoch: state.brokerEpoch, afterSeq: state.seq} : undefined;
}

/** Sideband polls supply task/approval state; streamed text and active-turn status own their revision. */
export function streamSessionRoot(state: SessionStream, sideband: Json): Json {
  const turns = state.turnIds.map(id => {
    const turn = state.turns[id];
    return {...turn.data, items: turn.itemIds.map(itemId => turn.items[itemId])};
  });
  const active = [...turns].reverse().find(turn => ['inProgress', 'in_progress'].includes(string(record(turn).status)));
  const projection = record(state.thread._projection);
  return {...sideband, thread: {...state.thread, turns},
    native: {...record(sideband.native), activeTurnId: active ? string(record(active).id) : ''},
    ...(typeof projection.historyComplete === 'boolean' ? {historyComplete: projection.historyComplete} : {}),
    totalTurns: turns.length};
}

/** History completeness is a proof for one broker generation, not a property of a thread ID. */
export function reconcileStreamHistory(before: SessionStream, next: SessionStream, sideband: Json): Json {
  const epochChanged = Boolean(before.brokerEpoch && next.brokerEpoch !== before.brokerEpoch);
  const knownTurnsMissing = Boolean(next.brokerEpoch) && sideband.historyComplete === true && list(record(sideband.thread).turns)
    .some(turn => !next.turns[string(record(turn).id)]);
  if (!epochChanged && !knownTurnsMissing) return sideband;
  return {...sideband, historyComplete: false, knownEmpty: false, historyStatus: 'unknown'};
}

/** Unversioned disk polls can lag a received delta. Once attached, only the relay owns text. */
export function sessionRootForDisplay(state: SessionStream, sideband: Json): Json {
  return state.brokerEpoch ? streamSessionRoot(state, sideband) : sideband;
}

function sameQuote(a: SessionView['blocks'][number]['quote'], b: SessionView['blocks'][number]['quote']): boolean {
  return a === b || (!!a && !!b && a.kind === b.kind && a.id === b.id && a.title === b.title && a.text === b.text);
}

function sameEventWake(a: SessionView['blocks'][number]['eventWake'], b: SessionView['blocks'][number]['eventWake']): boolean {
  return a === b || (!!a && !!b && JSON.stringify(a) === JSON.stringify(b));
}

function sameQuestions(a: SessionView['questions'], b: SessionView['questions']): boolean {
  if (a === b) return true;
  if (a.length !== b.length) return false;
  return a.every((q, i) => {
    const other = b[i];
    return q === other || (q.key === other.key && q.method === other.method && JSON.stringify(q.params) === JSON.stringify(other.params));
  });
}

function sameTaskFailure(a: SessionView['taskFailure'], b: SessionView['taskFailure']): boolean {
  if (a === b) return true;
  if (!a || !b) return false;
  return a.taskId === b.taskId && a.message === b.message && a.messageCode === b.messageCode
    && a.prompt === b.prompt && a.hasAttachments === b.hasAttachments && a.turnStarted === b.turnStarted
    && a.messageNotes.length === b.messageNotes.length && a.messageNotes.every((note, i) => note === b.messageNotes[i]);
}

/**
 * Keep completed React card/part identities when only the current item changes, and return [prior]
 * itself when a sideband poll or snapshot produced an identical [SessionView] so React bails out.
 */
export function retainSessionBlocks(next: SessionView, prior: SessionView | null): SessionView {
  if (!prior || prior.id !== next.id) return next;
  const old = new Map(prior.blocks.map(block => [block.id, block]));
  next.blocks = next.blocks.map(block => {
    const previous = old.get(block.id);
    if (!previous) return block;
    const oldParts = new Map(previous.parts.map(part => [part.id, part]));
    block.parts = block.parts.map(part => {
      const before = oldParts.get(part.id);
      return before && before.text === part.text && before.active === part.active && before.superseded === part.superseded
        && before.localApp?.packageName === part.localApp?.packageName
        && before.webApp?.project === part.webApp?.project && before.webApp?.revision === part.webApp?.revision
        && (before.replyState === part.replyState || JSON.stringify(before.replyState) === JSON.stringify(part.replyState))
        && (before.card === part.card || JSON.stringify(before.card) === JSON.stringify(part.card)) ? before : part;
    });
    const sameActivity = previous.activity.length === block.activity.length && block.activity.every((item, i) => {
      const oldItem = previous.activity[i];
      return oldItem.id === item.id && oldItem.type === item.type && oldItem.titleKey === item.titleKey
        && oldItem.name === item.name && oldItem.node === item.node && oldItem.text === item.text && oldItem.status === item.status;
    });
    const was = previous.thinking, now = block.thinking;
    const sameThinking = was === now || !!was && !!now && was.id === now.id && was.text === now.text && was.active === now.active
      && was.startedAtMs === now.startedAtMs && was.durationMs === now.durationMs;
    // The same thinking keeps its object, so a reply whose only change is its text never re-renders it.
    if (sameThinking && was) block.thinking = was;
    const sameLiveCall = previous.liveCall === block.liveCall || (!!previous.liveCall && !!block.liveCall
      && previous.liveCall.callId === block.liveCall.callId && previous.liveCall.title === block.liveCall.title
      && previous.liveCall.durationSec === block.liveCall.durationSec && previous.liveCall.endReason === block.liveCall.endReason
      && previous.liveCall.transcript.length === block.liveCall.transcript.length);
    return sameThinking && sameLiveCall && previous.turnId === block.turnId && previous.role === block.role
      && previous.text === block.text && previous.active === block.active && previous.status === block.status
      && previous.reaction === block.reaction && sameQuote(previous.quote, block.quote) && sameEventWake(previous.eventWake, block.eventWake)
      && previous.parts.length === block.parts.length && block.parts.every((part, i) => part === previous.parts[i])
      && sameActivity && previous.attachments.length === block.attachments.length
      && block.attachments.every((attachment, i) => attachment === previous.attachments[i]) ? previous : block;
  });
  const blocksUnchanged = prior.blocks.length === next.blocks.length
    && next.blocks.every((block, i) => block === prior.blocks[i]);
  if (blocksUnchanged) next.blocks = prior.blocks;
  const turnIdsUnchanged = prior.turnIds.length === next.turnIds.length
    && next.turnIds.every((id, i) => id === prior.turnIds[i]);
  if (turnIdsUnchanged) next.turnIds = prior.turnIds;
  const questionsUnchanged = sameQuestions(prior.questions, next.questions);
  if (questionsUnchanged) next.questions = prior.questions;
  const failureUnchanged = sameTaskFailure(prior.taskFailure, next.taskFailure);
  if (failureUnchanged) next.taskFailure = prior.taskFailure;
  if (blocksUnchanged && turnIdsUnchanged && questionsUnchanged && failureUnchanged
    && prior.title === next.title && prior.running === next.running && prior.activeTurnId === next.activeTurnId
    && prior.ready === next.ready && prior.nativePending === next.nativePending && prior.error === next.error
    && prior.historyComplete === next.historyComplete && prior.knownEmpty === next.knownEmpty
    && prior.historyStatus === next.historyStatus && prior.totalTurns === next.totalTurns
    && prior.nativeOnlyRequests === next.nativeOnlyRequests && prior.queued === next.queued
    && prior.taskId === next.taskId && prior.taskState === next.taskState
    && prior.taskPrompt === next.taskPrompt && prior.taskTurnId === next.taskTurnId) {
    return prior;
  }
  return next;
}
