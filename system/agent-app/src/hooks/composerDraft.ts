import AsyncStorage from '@react-native-async-storage/async-storage';
import {AgentGatewayError, callAgent, consumePanelLaunch, isPanelLaunchConsumed, newRequestId} from '../native/agent';
import {record, type Json} from '../model/session';
import {NEW_TASK} from '../model/singleChat';
import {isAcceptedReceipt, isNotSentReceipt, pendingKey, retireAcceptedSubmission, unconfirmedArchivePrefix, type PendingSubmission} from './submission';

export type ComposerAttachment = {id: string; name: string; mime: string; size: number};
/** A plugin the user attached to the next message (`@` in the composer); the native draft owns it. */
export type ComposerPlugin = {id: string; name: string};
/**
 * The earlier item the next message replies to (long press → Quote): one of the user's messages,
 * a Taku reply, a task card or a generated card. The native draft owns it (`composer/quote/set`).
 */
export type ComposerQuote = {id: string; kind: 'message' | 'reply' | 'task' | 'card'; text: string; title?: string};
export type ComposerRecovery = {id: string; text: string; status: string; attachments: ComposerAttachment[]};
export type ComposerSnapshot = {
  threadId: string; revision: string; text: string; attachments: ComposerAttachment[]; plugins: ComposerPlugin[]; quote: ComposerQuote | null;
  recovery: ComposerRecovery[]; pending?: ComposerSubmission;
};
export type ComposerSubmission = PendingSubmission & {draftRevision?: string; attachmentIds?: string[]; pluginIds?: string[]; quoteId?: string};
/** Text of the saved draft not saved yet. */
type Edit = {text: string; baseText: string; recoveryId?: string};
/**
 * The next message, typed while the saved draft belongs to another one. `edited`: it began as that
 * message and was never emptied, so changing it back undoes the edit. `fresh`: it is a message of its
 * own, whatever it says. It becomes the saved draft under [handoffId], one per text, so a repeat applies it once.
 * [version] grows with every edit, also across a move: of two stored copies the higher one is what was typed last.
 */
type Next = {text: string; origin: 'edited' | 'fresh'; handoffId: string; version: number};
/** A send on its way. [slot] is the draft it is sent from, which changes as a first message moves into its thread. */
export type Sending = {state: 'sending'; slot: ComposerDraft; request?: ComposerSubmission};
/** The message the saved draft belongs to. Until it is settled nothing else writes that draft. */
type Owner = Sending | {state: 'unconfirmed'; request: ComposerSubmission};
/** A request that no longer holds the draft, with its last receipt, and why the text typed since could not be saved. */
export type Reconciled = {pendingReceipt?: Json; settled?: {request: ComposerSubmission; receipt: Json}; saveError?: unknown};

/**
 * The move of a first message's draft, stored before the native move and until its outcome is known
 * and the next message has followed it. That one is claimed under [handoffId], so the source and the
 * target page reach the same result however often either repeats it.
 */
export type FirstMove = {source: string; sourceRevision: string; target: string; handoffId: string};

type ComposerParams = {
  'composer/read': {threadId: string};
  'composer/write': {threadId: string; revision: string; text: string};
  'composer/import': {threadId: string; text: string};
  'composer/move': {threadId: string; revision: string; targetThreadId: string};
  'composer/preserveDraft': {threadId: string; recoveryId: string; text: string};
  'composer/handoff': {threadId: string; handoffId: string; text: string};
};

const nextTextKey = (thread: string) => `taku.agent.nextText.v1.${thread}`;
const firstMoveKey = (source: string) => `taku.agent.firstMove.v1.${source}`;
const legacyDraftKey = (thread: string) => `taku.agent.draft.v1.${thread || 'new'}`;
const legacyDraftMatches = (text: string | null, pending: ComposerSubmission | undefined, thread: string) =>
  text !== null && pending?.threadId === thread && pending.draftRevision === undefined && text.trim() === pending.text;

export const isDraftRevisionConflict = (problem: unknown) =>
  problem instanceof AgentGatewayError && problem.code === 'DRAFT_REVISION_CONFLICT';

const hasCode = (problem: unknown, code: string) => problem instanceof AgentGatewayError && problem.code === code;

async function readNext(thread: string): Promise<Next | undefined> {
  const stored = await AsyncStorage.getItem(nextTextKey(thread));
  return stored ? JSON.parse(stored) as Next : undefined;
}

export const storeFirstMove = (move: FirstMove) => AsyncStorage.setItem(firstMoveKey(move.source), JSON.stringify(move));
export const forgetFirstMove = (move: FirstMove) => AsyncStorage.removeItem(firstMoveKey(move.source));
/** The unfinished move [thread] is either end of. */
export async function findFirstMove(thread: string): Promise<FirstMove | undefined> {
  for (const source of ['', NEW_TASK]) {
    const stored = await AsyncStorage.getItem(firstMoveKey(source));
    if (!stored) continue;
    const move = JSON.parse(stored) as FirstMove;
    if (move.source === thread || move.target === thread) return move;
  }
}

/** What a submission acts on besides its draft. */
export const submissionTarget = (pending: ComposerSubmission) => ({
  action: pending.action,
  ...(pending.expectedTurnId ? {expectedTurnId: pending.expectedTurnId} : {}),
  ...(pending.action === 'continue' ? {panelId: pending.panel?.panelId, expectedSourceVersion: pending.panel?.expectedSourceVersion} : {}),
});
export const lookupPending = (pending: ComposerSubmission) => callAgent('composer/receipt', {
  threadId: pending.threadId, requestId: pending.requestId,
  ...(pending.attachmentIds ? {} : {text: pending.text, ...submissionTarget(pending)}),
});

async function composerCall<A extends keyof ComposerParams>(
  action: A, params: ComposerParams[A],
): Promise<ComposerSnapshot> {
  const result = record(await callAgent(action, params));
  const threadId = 'targetThreadId' in params ? params.targetThreadId : params.threadId;
  return parseComposerSnapshot(result, threadId);
}

export function parseComposerSnapshot(value: unknown, threadId: string): ComposerSnapshot {
  const result = record(value);
  if (result.threadId !== threadId || typeof result.revision !== 'string' || typeof result.text !== 'string' || !Array.isArray(result.attachments))
    throw new AgentGatewayError('Invalid composer draft snapshot');
  const recovery = Array.isArray(result.recovery) ? result.recovery.map(value => {
    const item = record(value);
    if (typeof item.id !== 'string' || typeof item.text !== 'string' || typeof item.status !== 'string' || !Array.isArray(item.attachments))
      throw new AgentGatewayError('Invalid composer recovery entry');
    return {id: item.id, text: item.text, status: item.status, attachments: parseAttachments(item.attachments)};
  }) : [];
  const pending = Array.isArray(result.pendingReceipts) && result.pendingReceipts.length
    ? parsePending(result.pendingReceipts[0], threadId) : undefined;
  // A runtime from before plugin attachments reports none.
  const plugins = Array.isArray(result.plugins) ? parsePlugins(result.plugins) : [];
  // …and one from before quotes, none.
  const quote = parseQuote(result.quote);
  return {threadId, revision: result.revision, text: result.text, attachments: parseAttachments(result.attachments), plugins, quote, recovery, pending};
}

function parsePending(value: unknown, threadId: string): ComposerSubmission {
  const item = record(value);
  const {requestId, text, revision, action, attachmentIds, pluginIds, quoteId, expectedTurnId, panelId, expectedSourceVersion} = item;
  if (item.threadId !== threadId || typeof requestId !== 'string' || typeof text !== 'string' || typeof revision !== 'string' ||
      (action !== 'sendMessage' && action !== 'steer' && action !== 'continue') || !Array.isArray(attachmentIds) ||
      !attachmentIds.every(id => typeof id === 'string')) throw new AgentGatewayError('Invalid composer request');
  const pending: ComposerSubmission = {threadId, requestId, text, action, draftRevision: revision, attachmentIds};
  if (Array.isArray(pluginIds) && pluginIds.every(id => typeof id === 'string')) pending.pluginIds = pluginIds;
  if (typeof quoteId === 'string') pending.quoteId = quoteId;
  if (typeof expectedTurnId === 'string') pending.expectedTurnId = expectedTurnId;
  if (typeof panelId === 'string' && typeof expectedSourceVersion === 'number') pending.panel = {panelId, expectedSourceVersion, launchId: ''};
  return pending;
}

function parseAttachments(items: unknown[]): ComposerAttachment[] {
  return items.map(value => {
    const item = record(value);
    if (typeof item.id !== 'string' || typeof item.name !== 'string' || typeof item.mime !== 'string' || typeof item.size !== 'number')
      throw new AgentGatewayError('Invalid composer attachment');
    return {id: item.id, name: item.name, mime: item.mime, size: item.size};
  });
}

const quoteKinds = new Set(['message', 'reply', 'task', 'card']);

export function parseQuote(value: unknown): ComposerQuote | null {
  if (value === null || value === undefined) return null;
  const item = record(value);
  if (typeof item.id !== 'string' || typeof item.kind !== 'string' || !quoteKinds.has(item.kind) || typeof item.text !== 'string')
    throw new AgentGatewayError('Invalid composer quote');
  return {id: item.id, kind: item.kind as ComposerQuote['kind'], text: item.text, ...(typeof item.title === 'string' ? {title: item.title} : {})};
}

function parsePlugins(items: unknown[]): ComposerPlugin[] {
  return items.map(value => {
    const item = record(value);
    if (typeof item.id !== 'string' || typeof item.name !== 'string') throw new AgentGatewayError('Invalid composer plugin');
    return {id: item.id, name: item.name};
  });
}

const sameIds = (a: readonly {id: string}[], b: readonly {id: string}[]) => a.length === b.length && a.every((item, index) => item.id === b[index].id);
export const isEmptyDraft = ({text, attachments, plugins, quote}: ComposerSnapshot) =>
  !text && !attachments.length && !plugins.length && !quote;
/** Whether a message sent from [a] and one sent from [b] would be the same. */
const sameMessage = (a: ComposerSnapshot, b: ComposerSnapshot) =>
  a.text === b.text && sameIds(a.attachments, b.attachments) && sameIds(a.plugins, b.plugins) && a.quote?.id === b.quote?.id;

/** The request stored for [thread], or undefined when the record can be neither retried nor given up. */
function storedRequest(stored: string, thread: string): ComposerSubmission | undefined {
  let request: ComposerSubmission;
  try { request = JSON.parse(stored) as ComposerSubmission; } catch { return; }
  if (request?.threadId === thread && typeof request.text === 'string' && typeof request.requestId === 'string') return request;
}

/**
 * The draft of one conversation: [saved] as native holds it, [edit] its text not saved yet, [owner]
 * the message it was handed over with, and [next] the message typed after that one. Every change of
 * owner goes through [beginSend] and [reconcile], and only without an owner does [next] take the
 * saved draft's place.
 */
export class ComposerDraft {
  private saved?: ComposerSnapshot;
  private edit?: Edit;
  private owner?: Owner;
  private next?: Next;
  /** The version of the last [next], which outlives it. */
  private version = 0;
  private importedLegacy: boolean;
  private operations = Promise.resolve();
  /** Apart from [operations], so that a native call that hangs never keeps [next] from being stored. */
  private nextWrites = Promise.resolve();
  private saving?: Promise<void>;
  /** The draft that [takeOver] continued this one in, for good: the page it belonged to starts over with a new one. */
  private successor?: ComposerDraft;
  /** The [next] this draft's own key was last confirmed to hold. */
  private stored?: Next;
  /** The move [takeOver] continued, until [releaseNext] ends it: so long the source's key keeps every edit this one's has not confirmed. */
  private arrival?: {source: ComposerDraft; move: FirstMove};
  private claiming?: Promise<void>;

  readonly threadId: string;
  /** [brandNew]: no earlier version of the app can have left a draft here, so none is looked for among all stored keys. */
  constructor(threadId: string, brandNew = false) { this.threadId = threadId; this.importedLegacy = brandNew; }

  /** The draft that holds what this one's page shows and takes what is typed there. */
  get holder(): ComposerDraft { return this.successor ?? this; }
  /** The text the composer shows. */
  get text() { return this.next?.text ?? (this.sending ? '' : this.edit?.text ?? this.saved?.text ?? ''); }
  /** The draft as saved natively, which holds a message until its delivery is settled. */
  get snapshot() { return this.saved; }
  /** The draft the composer shows: what a send took along already belongs to its message, not to the next one. */
  get shown(): ComposerSnapshot | undefined {
    return this.saved && (this.sending || this.next)
      ? {...this.saved, text: this.text, attachments: [], plugins: [], quote: null} : this.saved;
  }
  get sending() { return this.owner?.state === 'sending'; }
  /** The request the saved draft was handed over with, while that is not settled. */
  get request() { return this.owner?.request; }
  /** The composer shows the message after the saved draft's. */
  get hasNext() { return this.next !== undefined; }

  /** From here on the draft is the message being sent, and what is typed is the next one, until [reconcile] ends it. */
  beginSend(): Sending {
    const sending: Sending = {state: 'sending', slot: this, request: this.request};
    this.owner = sending;
    return sending;
  }

  /** Ends a send whose draft may be in another thread by now: whichever end finds it goes on from there. */
  leaveSend(): void { if (this.sending) this.own(this.request); }

  /**
   * The one way an owner is confirmed, replaced or let go: opening the conversation, returning to the
   * app, and the end of a send, retry or release all come here. A request native registered and no
   * longer waits for is settled, whoever settled it; so is [over], which was refused or given up.
   * One native never registered, or whose state cannot be read, keeps the draft. Without an owner the
   * next message then takes the draft's place. A send in progress is left alone unless it [ended].
   */
  reconcile({ended = false, over}: {ended?: boolean; over?: string} = {}): Promise<Reconciled> {
    return this.enqueue(async () => {
      let settled: Reconciled['settled'];
      for (let conflicted = false; ; conflicted = true) {
        settled = await this.settleOwner(ended, over) ?? settled;
        if (this.owner) return {settled};
        try { await this.saveEdits(); return {settled}; }
        catch (saveError) {
          // Another surface submitted first: its request owns the draft, and the next message waits for it.
          if (conflicted || !hasCode(saveError, 'PENDING_DIFFERENT')) return {settled, saveError};
        }
      }
    });
  }

  private async settleOwner(ended: boolean, over?: string): Promise<Reconciled['settled']> {
    if (this.sending && !ended) { this.saved = await this.read(); return; }
    let settled: Reconciled['settled'], request: ComposerSubmission | undefined;
    try {
      const key = pendingKey(this.threadId), stored = await AsyncStorage.getItem(key);
      const forget = async () => { if (stored && await AsyncStorage.getItem(key) === stored) await AsyncStorage.removeItem(key); };
      request = stored ? storedRequest(stored, this.threadId) : this.request;
      if (stored && !request) await forget();
      if (!request) request = (this.saved = await this.read()).pending;
      if (request) {
        const receipt = await this.settledReceipt(request, over, forget);
        if (receipt && !request.attachmentIds) await this.importLegacy();
        const {pending} = this.saved = await this.read();
        if (pending?.requestId === request.requestId) request = {...request, text: pending.text};
        else if (receipt) {
          await forget();
          settled = {request, receipt};
          request = pending;
        }
      }
    } catch (problem) {
      if (ended) this.leaveSend();
      throw problem;
    }
    // A send that began meanwhile is the owner now.
    if (ended || !this.sending) this.own(request);
    return settled;
  }

  /** The receipt of [request] once nothing waits for it any more, unless native still lists it as pending. */
  private async settledReceipt(request: ComposerSubmission, over: string | undefined, forget: () => Promise<void>): Promise<Json | undefined> {
    const {threadId, requestId} = request, key = {threadId, requestId};
    try {
      const receipt = request.attachmentIds ? await callAgent('composer/settle', key) : await lookupPending(request);
      const accepted = isAcceptedReceipt(request, receipt), launchId = request.panel?.launchId;
      if (accepted && launchId && !isPanelLaunchConsumed(launchId)) await consumePanelLaunch(launchId);
      if (request.attachmentIds) return receipt;
      if (accepted) await this.retireLegacy(request, forget);
      else if (requestId === over || isNotSentReceipt(request, receipt)) await forget();
      else return;
      return receipt;
    } catch (problem) {
      // Never registered: only a refusal or the user can say that it is over.
      if (requestId === over && hasCode(problem, 'REQUEST_UNAVAILABLE')) return {...key, state: 'missing'};
    }
  }

  private own(request: ComposerSubmission | undefined): void {
    this.owner = request && {state: 'unconfirmed', request};
    if (!request || !this.edit) return;
    // Another surface submitted the draft while it was edited here: the edit is the next message.
    if (!this.next && this.edit.text !== this.saved?.text) {
      this.next = this.newNext(this.edit.text, this.edit.text ? 'edited' : 'fresh');
      void this.storeNext().catch(() => {});
    }
    this.edit = undefined;
  }

  /**
   * Continues what [source] holds in memory, once its saved draft moved here as [moved]. Its page may
   * stay open while [claimNext] stores that here, so from now on this is the [holder] of what is typed there.
   */
  takeOver(source: ComposerDraft, moved: ComposerSnapshot, move: FirstMove): void {
    this.arrival = {source, move};
    this.saved = moved;
    this.edit ??= source.edit;
    this.owner ??= source.owner;
    if (this.owner?.state === 'sending') this.owner.slot = this;
    this.resumeNext(source.next && {...source.next, handoffId: move.handoffId});
    source.saved = source.edit = source.owner = source.next = undefined;
    source.successor = this;
  }

  /**
   * Makes the next message kept for [source] this draft's, then forgets [move]. That is over only when
   * the newest edit is stored here with nothing left at the source, so one typed while the source is
   * being cleared goes round again. A restart at any point, or a write here that hangs or fails, finds
   * what was typed last. Repeating it after an interruption changes nothing.
   */
  claimNext(source: ComposerDraft, move: FirstMove): Promise<void> {
    this.claiming ??= this.claim(source, move).finally(() => { this.claiming = undefined; });
    return this.claiming;
  }

  private async claim(source: ComposerDraft, move: FirstMove): Promise<void> {
    if (!this.next) {
      await source.nextWrites;
      const [left, claimed] = await Promise.all([readNext(source.threadId), readNext(this.threadId)]);
      this.resumeNext(left && (!claimed || left.version > claimed.version) ? {...left, handoffId: move.handoffId} : claimed);
    }
    do await this.writeNext(); while (!await source.releaseNext(this, move));
  }

  mutate(operation: (snapshot: ComposerSnapshot) => Promise<ComposerSnapshot | null>): Promise<boolean> {
    return this.enqueue(async () => {
      if (this.owner) throw new AgentGatewayError('The draft belongs to an unconfirmed message', 'PENDING_DIFFERENT');
      const result = await operation(await this.saveEdits());
      if (!result) return false;
      this.acceptWrite(result);
      return true;
    });
  }

  applyDictation(text: string, expected: {revision: string; text: string}): Promise<boolean> {
    return this.enqueue(async () => {
      if (this.owner || this.next) {
        if (this.text !== expected.text) return false;
        this.setText(text);
        await this.storeNext();
        return true;
      }
      if (this.edit || this.saved?.revision !== expected.revision || this.saved.text !== expected.text) return false;
      try {
        this.acceptWrite(await composerCall('composer/write', {threadId: this.threadId, revision: expected.revision, text}));
        return true;
      } catch (problem) {
        if (!isDraftRevisionConflict(problem)) throw problem;
        this.saved = await this.read();
        return false;
      }
    });
  }

  private enqueue<T>(operation: () => Promise<T>): Promise<T> {
    const next = this.operations.then(operation);
    this.operations = next.then(() => {}, () => {});
    return next;
  }

  private read() { return composerCall('composer/read', {threadId: this.threadId}); }

  /** Reads the draft and what this app stored beside it, then [reconcile]s the two. */
  async restore(over?: string): Promise<Reconciled> {
    await this.enqueue(async () => {
      await this.importLegacy();
      await this.nextWrites;
      if (this.edit || this.next) return;
      this.resumeNext(await readNext(this.threadId));
    });
    const result = await this.reconcile({over});
    const pending = this.request;
    if (!pending || this.sending) return result;
    // Settlement may be unavailable even though the task has already failed. Only read its
    // receipt here. The unconfirmed request still owns the draft until reconciliation succeeds.
    const receipt = await lookupPending(pending).catch(() => undefined);
    return receipt && isAcceptedReceipt(pending, receipt) ? {...result, pendingReceipt: receipt} : result;
  }

  /** Brings along what an earlier version of the app stored; its draft waits while the receipt of the request it was sent with is out. */
  private async importLegacy(): Promise<void> {
    if (this.importedLegacy) return;
    const key = legacyDraftKey(this.threadId), legacy = await AsyncStorage.getItem(key);
    let awaitingReceipt = false;
    if (legacy && this.threadId) {
      const stored = await AsyncStorage.getItem(pendingKey(this.threadId));
      awaitingReceipt = stored !== null && legacyDraftMatches(legacy, storedRequest(stored, this.threadId), this.threadId);
    }
    if (legacy && !awaitingReceipt) await composerCall('composer/import', {threadId: this.threadId, text: legacy});
    const prefix = unconfirmedArchivePrefix(this.threadId);
    for (const name of await AsyncStorage.getAllKeys()) {
      if (!name.startsWith(prefix)) continue;
      const requestId = name.slice(prefix.length);
      if (!/^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/.test(requestId)) continue;
      const stored = await AsyncStorage.getItem(name);
      if (!stored) continue;
      const request = storedRequest(stored, this.threadId);
      if (request?.requestId !== requestId) continue;
      const migrated = await composerCall('composer/preserveDraft', {threadId: this.threadId, recoveryId: requestId, text: request.text});
      if (migrated.recovery.some(entry => entry.id === requestId && entry.text === request.text) && await AsyncStorage.getItem(name) === stored)
        await AsyncStorage.removeItem(name);
    }
    const sourceChanged = legacy !== null && !awaitingReceipt && await AsyncStorage.getItem(key) !== legacy;
    if (legacy !== null && !awaitingReceipt && !sourceChanged) await AsyncStorage.removeItem(key);
    this.importedLegacy = !awaitingReceipt && !sourceChanged;
  }

  setText(text: string): void {
    if (!this.owner && !this.next) { this.edit = {text, baseText: this.edit?.baseText ?? this.saved?.text ?? ''}; return; }
    const edited = text !== '' && this.owner?.state === 'unconfirmed' && this.next?.origin !== 'fresh';
    // Changed back to the unconfirmed message itself: there is no other message to keep.
    this.next = edited && text === this.saved?.text ? undefined : this.newNext(text, edited ? 'edited' : 'fresh');
  }

  private newNext(text: string, origin: Next['origin']): Next {
    return {text, origin, handoffId: newRequestId(), version: ++this.version};
  }

  /** Goes on from a [stored] next message, unless a newer one was typed meanwhile. */
  private resumeNext(stored: Next | undefined): void {
    if (!stored) return;
    this.next ??= stored;
    this.version = Math.max(this.version, stored.version);
  }

  private acceptWrite(snapshot: ComposerSnapshot, edit?: Edit): void {
    this.saved = snapshot;
    if (this.edit === edit) this.edit = undefined;
    else if (this.edit) this.edit.baseText = snapshot.text;
  }

  /** Saves what the composer shows where it belongs now: beside the draft while that has an owner, else as the draft. */
  async flush(): Promise<void> {
    if (this.owner) { await this.storeNext(); return; }
    if (this.next) {
      await this.storeNext();
      const {saveError} = await this.reconcile();
      if (saveError) throw saveError;
      return;
    }
    this.saving ??= this.enqueue(async () => {
      try { do { await this.writeEdits(); } while (this.edit); }
      finally { this.saving = undefined; }
    });
    return this.saving;
  }

  /** Saves the last keystrokes of the message being sent and returns the draft it is sent from. */
  saveSent(): Promise<ComposerSnapshot> { return this.enqueue(() => this.writeEdits()); }

  /** Only without an owner: puts the next message in the draft's place, then saves what was typed since. */
  private async saveEdits(): Promise<ComposerSnapshot> {
    if (!this.next) return this.writeEdits();
    await this.handOverNext();
    const snapshot = await this.writeEdits();
    await this.storeNext();
    return snapshot;
  }

  /** The native side keeps the draft displaced here, attachments included, for recovery. */
  private async handOverNext(): Promise<void> {
    // Until a move is over a copy may be stored at either end, so not even an emptied message is let go.
    if (await findFirstMove(this.threadId)) throw new AgentGatewayError('The draft may be in another thread', 'DRAFT_SAVE_UNAVAILABLE');
    // Its record goes before the move is over: an edit typed meanwhile may still have to be stored here.
    if (this.arrival) await this.claimNext(this.arrival.source, this.arrival.move);
    // Read only now, as it may have been typed anew while the move was looked up.
    const {next} = this;
    // Emptied again before it was saved: nothing takes the place of the message not sent.
    if (next?.text.trim()) {
      if (this.edit) {
        const {text, recoveryId = newRequestId()} = this.edit;
        this.edit.recoveryId = recoveryId;
        this.saved = await composerCall('composer/preserveDraft', {threadId: this.threadId, recoveryId, text});
        this.edit = undefined;
      }
      this.saved = await composerCall('composer/handoff', {threadId: this.threadId, handoffId: next.handoffId, text: next.text});
      if (this.next !== next) this.edit = {text: this.text, baseText: this.saved.text};
    }
    this.next = undefined;
  }

  private async writeEdits(): Promise<ComposerSnapshot> {
    if (!this.saved) throw new AgentGatewayError('Draft is unavailable', 'DRAFT_RESTORE_UNAVAILABLE');
    let refreshed = false;
    while (this.edit) {
      const edit = this.edit;
      if (edit.text === this.saved.text) { this.edit = undefined; break; }
      if (edit.baseText !== this.saved.text) {
        edit.recoveryId ??= newRequestId();
        this.saved = await composerCall('composer/preserveDraft', {threadId: this.threadId, recoveryId: edit.recoveryId, text: edit.text});
        if (this.edit === edit) this.edit = undefined;
        throw new AgentGatewayError('Composer edit saved for recovery', 'DRAFT_REVISION_CONFLICT');
      }
      try {
        this.acceptWrite(await composerCall('composer/write', {threadId: this.threadId, revision: this.saved.revision, text: edit.text}), edit);
      } catch (problem) {
        if (!isDraftRevisionConflict(problem) || refreshed) throw problem;
        this.saved = await this.read();
        refreshed = true;
        continue;
      }
      refreshed = false;
    }
    return this.saved;
  }

  /** Stores the next message, or its absence, where a restart looks for its newest edit: during a move either end will do. */
  private async storeNext(): Promise<void> {
    if (!this.arrival) return this.writeNext();
    const {source, move} = this.arrival;
    await Promise.any([source.retainNext(this, move), this.writeNext()]);
  }

  /** Writes the next message under this draft's key as its [holder] has it when the write's turn comes. */
  private writeNext(): Promise<void> {
    return this.enqueueNextWrite(async () => {
      const {next} = this.holder, key = nextTextKey(this.threadId);
      await (next ? AsyncStorage.setItem(key, JSON.stringify(next)) : AsyncStorage.removeItem(key));
      this.stored = next;
    });
  }

  /**
   * Keeps [target]'s next message under this draft's key while [target]'s own lacks it. [move] goes
   * with it in one write, as without that record a restart would not look here.
   */
  private retainNext(target: ComposerDraft, move: FirstMove): Promise<void> {
    return this.enqueueNextWrite(async () => {
      const {next} = target;
      if (!next || next === target.stored || target.arrival?.source !== this) return;
      await AsyncStorage.multiSet([[nextTextKey(this.threadId), JSON.stringify(next)], [firstMoveKey(move.source), JSON.stringify(move)]]);
    });
  }

  /**
   * Clears what a restart would find here of [move], and ends it, unless [target] has an edit its own
   * key lacks. Resolves whether it ended. One typed during the removal is kept here again by the
   * [retainNext] waiting behind it.
   */
  private releaseNext(target: ComposerDraft, move: FirstMove): Promise<boolean> {
    return this.enqueueNextWrite(async () => {
      if (target.next !== target.stored) return false;
      await AsyncStorage.multiRemove([nextTextKey(this.threadId), firstMoveKey(move.source)]);
      if (target.next !== target.stored) return false;
      target.arrival = undefined;
      return true;
    });
  }

  private enqueueNextWrite<T>(operation: () => Promise<T>): Promise<T> {
    const write = this.nextWrites.then(operation);
    this.nextWrites = write.then(() => {}, () => {});
    return write;
  }

  move({sourceRevision, target}: FirstMove): Promise<ComposerSnapshot> {
    return this.enqueue(() => composerCall('composer/move', {threadId: this.threadId, revision: sourceRevision, targetThreadId: target}));
  }

  /**
   * The draft [move] left in its target although its answer never came, or null when it did not
   * happen. Only asked before anything else reads or changes this draft.
   */
  movedInto({sourceRevision, target: targetThreadId}: FirstMove): Promise<ComposerSnapshot | null> {
    return this.enqueue(async () => {
      if (this.successor) return this.successor.read();
      // A failed reply is not proof of a move. The source must also have been emptied at a different
      // revision, and the target, which was new, written to. After a restart only the two native slots remain.
      const [source, target] = await Promise.all([this.read(), composerCall('composer/read', {threadId: targetThreadId})]);
      const moved = source.revision !== sourceRevision && isEmptyDraft(source) && target.revision !== '';
      return moved && (!this.saved || sameMessage(target, this.saved)) ? target : null;
    });
  }

  private async retireLegacy(request: ComposerSubmission, removePending: () => Promise<void>): Promise<void> {
    const legacyKey = legacyDraftKey(this.threadId);
    if (legacyDraftMatches(await AsyncStorage.getItem(legacyKey), request, this.threadId)) await AsyncStorage.removeItem(legacyKey);
    const {revision, text} = await this.read();
    await retireAcceptedSubmission(request, {
      readDraft: async () => revision === request.draftRevision ? text : null,
      writeDraft: async cleared => {
        try { await composerCall('composer/write', {threadId: this.threadId, revision, text: cleared}); }
        catch (problem) { if (!isDraftRevisionConflict(problem)) throw problem; }
      },
      removePending,
    });
  }
}
