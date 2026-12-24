import AsyncStorage from '@react-native-async-storage/async-storage';
import {AgentGatewayError, callAgent, newRequestId} from '../native/agent';
import {record} from '../model/session';
import {pendingKey, retireAcceptedSubmission, unconfirmedArchivePrefix, type PendingSubmission} from './submission';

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
/**
 * Text not saved yet. [replaces]: it was typed while another message was being sent, so it takes the
 * place of whatever that send left in the saved draft ([unsaved]: with an edit that never reached it).
 */
type Edit = {text: string; baseText: string; recoveryId?: string; replaces?: {unsaved?: Edit}};
/** The message being sent from the draft of [slot], and the text typed for the next one meanwhile. */
type Outgoing = {slot: ComposerDraft; next: string};

type ComposerParams = {
  'composer/read': {threadId: string};
  'composer/write': {threadId: string; revision: string; text: string};
  'composer/import': {threadId: string; text: string};
  'composer/move': {threadId: string; revision: string; targetThreadId: string};
  'composer/preserveDraft': {threadId: string; recoveryId: string; text: string};
  'composer/handoff': {threadId: string; handoffId: string; text: string};
};

/** The text typed while the draft of [thread] still holds a message of unknown outcome ([ComposerDraft.hold]). */
const nextTextKey = (thread: string) => `taku.agent.nextText.v1.${thread}`;
const legacyDraftKey = (thread: string) => `taku.agent.draft.v1.${thread || 'new'}`;
const legacyDraftMatches = (text: string | null, pending: ComposerSubmission | undefined, thread: string) =>
  text !== null && pending?.threadId === thread && pending.draftRevision === undefined && text.trim() === pending.text;

export const isDraftRevisionConflict = (problem: unknown) =>
  problem instanceof AgentGatewayError && problem.code === 'DRAFT_REVISION_CONFLICT';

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

export class ComposerDraft {
  private saved?: ComposerSnapshot;
  private edit?: Edit;
  private outgoing?: Outgoing;
  /** The saved draft is a message handed to the gateway whose outcome is not known yet. */
  private held = false;
  /** The edit [nextTextKey] holds; undefined when nothing is stored there. */
  private storedNext?: Edit;
  private importedLegacy: boolean;
  private operations = Promise.resolve();
  private saving?: Promise<ComposerSnapshot>;

  readonly threadId: string;
  /** [brandNew]: no earlier version of the app can have left a draft here, so none is looked for among all stored keys. */
  constructor(threadId: string, brandNew = false) { this.threadId = threadId; this.importedLegacy = brandNew; }

  /** The text the composer shows. */
  get text() { return this.outgoing ? this.outgoing.next : this.edit?.text ?? this.saved?.text ?? ''; }
  /** The draft as saved natively, which holds a message until its delivery is settled. */
  get snapshot() { return this.saved; }
  /** The draft the composer shows: what a send took along already belongs to its message, not to the next one. */
  get shown(): ComposerSnapshot | undefined {
    return this.saved && (this.outgoing || this.edit?.replaces)
      ? {...this.saved, text: this.text, attachments: [], plugins: [], quote: null} : this.saved;
  }
  get sending() { return this.outgoing !== undefined; }
  /** The composer shows text for after a message whose outcome is not known, not that message. */
  get holdsNext() { return this.held && this.edit !== undefined; }

  /**
   * The saved draft was handed to the gateway. Until [settle] nothing writes it: a retry must find
   * the exact revision it names, and a late receipt may only clear the message it belongs to. Text
   * typed meanwhile is stored apart.
   */
  hold(): void {
    this.held = true;
    if (this.edit) this.edit.replaces ??= {};
  }

  /**
   * The one way out of [hold], once the message is delivered, refused or given up: [removePending]
   * drops its record, then the text typed meanwhile takes the place of what is left in the draft.
   */
  settle(removePending: () => Promise<void>): Promise<{saveError?: unknown}> {
    return this.enqueue(async () => {
      await removePending();
      this.held = false;
      return this.saveEdit();
    });
  }

  /** From here on the draft is the message being sent, and what is typed is the next one, until [endSend]. */
  beginSend(): Outgoing { return this.outgoing = {slot: this, next: ''}; }

  /**
   * The send is over, delivered or not. Text typed meanwhile stays and replaces what is left in the
   * saved draft; without any, the composer shows that draft again: empty, or the message not sent.
   * Returns whether there is text left to save.
   */
  endSend(): boolean {
    const next = this.outgoing?.next ?? '';
    this.outgoing = undefined;
    if (next.trim()) this.edit = {text: next, baseText: '', replaces: {unsaved: this.edit}};
    return this.edit !== undefined;
  }

  /** Continues what [source] holds in memory, once its saved draft moved here as [moved]. */
  takeOver(source: ComposerDraft, moved: ComposerSnapshot): void {
    this.saved = moved;
    if (source.edit) this.edit = source.edit;
    if (source.outgoing) { this.outgoing = source.outgoing; this.outgoing.slot = this; }
    source.edit = source.outgoing = undefined;
  }

  mutate(operation: (snapshot: ComposerSnapshot) => Promise<ComposerSnapshot | null>): Promise<boolean> {
    return this.enqueue(async () => {
      if (this.held) throw new AgentGatewayError('The draft belongs to an unconfirmed message', 'PENDING_DIFFERENT');
      const snapshot = await this.writeEdits();
      const result = await operation(snapshot);
      if (!result) return false;
      this.acceptWrite(result);
      return true;
    });
  }

  applyDictation(text: string, expected: {revision: string; text: string}): Promise<boolean> {
    return this.enqueue(async () => {
      if (this.held) {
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

  restore(): Promise<{saveError?: unknown}> {
    return this.enqueue(async () => {
      const key = legacyDraftKey(this.threadId);
      const legacy = this.importedLegacy ? null : await AsyncStorage.getItem(key);
      let awaitingLegacyReceipt = false;
      if (legacy && this.threadId) {
        const stored = await AsyncStorage.getItem(pendingKey(this.threadId));
        if (stored) {
          try { awaitingLegacyReceipt = legacyDraftMatches(legacy, JSON.parse(stored), this.threadId); }
          catch { awaitingLegacyReceipt = true; }
        }
      }
      if (legacy && !awaitingLegacyReceipt) await composerCall('composer/import', {threadId: this.threadId, text: legacy});
      if (!this.importedLegacy) {
        const prefix = unconfirmedArchivePrefix(this.threadId);
        for (const name of await AsyncStorage.getAllKeys()) {
          if (!name.startsWith(prefix)) continue;
          const requestId = name.slice(prefix.length);
          if (!/^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/.test(requestId)) continue;
          const stored = await AsyncStorage.getItem(name);
          if (!stored) continue;
          let request: ReturnType<typeof record>;
          try { request = record(JSON.parse(stored)); } catch { continue; }
          if (request.threadId !== this.threadId || request.requestId !== requestId || typeof request.text !== 'string') continue;
          const migrated = await composerCall('composer/preserveDraft', {threadId: this.threadId, recoveryId: requestId, text: request.text});
          if (migrated.recovery.some(entry => entry.id === requestId && entry.text === request.text) && await AsyncStorage.getItem(name) === stored)
            await AsyncStorage.removeItem(name);
        }
      }
      this.saved = await this.read();
      await this.restoreHold();
      const sourceChanged = legacy !== null && !awaitingLegacyReceipt && await AsyncStorage.getItem(key) !== legacy;
      if (legacy !== null && !awaitingLegacyReceipt && !sourceChanged) await AsyncStorage.removeItem(key);
      this.importedLegacy = !awaitingLegacyReceipt && !sourceChanged;
      return this.saveEdit();
    });
  }

  /** Finds again, after a restart, a message left without an outcome and the text typed after it. */
  private async restoreHold(): Promise<void> {
    const stored = await AsyncStorage.getItem(pendingKey(this.threadId));
    let pending = this.saved?.pending;
    // One that cannot be read can be neither retried nor given up, so it must not hold the draft.
    if (stored) try { pending = JSON.parse(stored) as ComposerSubmission; } catch { pending = undefined; }
    // A request from before native drafts had revisions never owned this one.
    if (pending?.threadId === this.threadId && pending.attachmentIds) this.hold();
    if (this.edit || this.outgoing) return;
    const next = await AsyncStorage.getItem(nextTextKey(this.threadId));
    if (!next) return;
    const {text, handoffId} = JSON.parse(next) as {text: string; handoffId: string};
    this.edit = this.storedNext = {text, baseText: '', recoveryId: handoffId, replaces: {}};
  }

  private async saveEdit(): Promise<{saveError?: unknown}> {
    if (!this.edit && !this.storedNext) return {};
    try { await this.writeEdits(); return {}; }
    catch (saveError) { return {saveError}; }
  }

  setText(text: string): void {
    if (this.outgoing) { this.outgoing.next = text; return; }
    const baseText = this.edit?.baseText ?? this.saved?.text ?? '';
    // Changed back to the held message itself: there is no other text to keep.
    this.edit = this.held && text && text === baseText ? undefined
      : {text, baseText, replaces: this.edit?.replaces ?? (this.held ? {} : undefined)};
  }

  private acceptWrite(snapshot: ComposerSnapshot, edit?: Edit): void {
    this.saved = snapshot;
    if (this.edit === edit) this.edit = undefined;
    else if (this.edit) { this.edit.baseText = snapshot.text; this.edit.replaces = undefined; }
  }

  flush(): Promise<ComposerSnapshot> {
    if (!this.saving) this.saving = this.enqueue(async () => {
      try {
        let snapshot: ComposerSnapshot;
        do { snapshot = await this.writeEdits(); } while (this.edit !== this.storedNext);
        return snapshot;
      } finally { this.saving = undefined; }
    });
    return this.saving;
  }

  private async writeEdits(): Promise<ComposerSnapshot> {
    if (!this.saved) throw new AgentGatewayError('Draft is unavailable', 'DRAFT_RESTORE_UNAVAILABLE');
    if (this.held) {
      await this.storeNext();
      return this.saved;
    }
    let refreshed = false;
    while (this.edit) {
      const edit = this.edit;
      if (edit.replaces) {
        // Emptied again before it was saved: nothing takes the place of the message not sent.
        if (edit.text.trim()) await this.replaceSaved(edit, edit.replaces);
        else {
          await this.forgetNext();
          if (this.edit === edit) this.edit = edit.replaces.unsaved;
        }
        continue;
      }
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
    await this.forgetNext();
    return this.saved;
  }

  /** Stores the text typed after a held message under the id it is handed to the saved draft with, so a repeat applies it once. */
  private async storeNext(): Promise<void> {
    while (this.edit !== this.storedNext) {
      const edit = this.edit;
      if (edit?.text.trim()) {
        edit.recoveryId ??= newRequestId();
        await AsyncStorage.setItem(nextTextKey(this.threadId), JSON.stringify({text: edit.text, handoffId: edit.recoveryId}));
      } else await AsyncStorage.removeItem(nextTextKey(this.threadId));
      this.storedNext = edit;
    }
  }

  private async forgetNext(): Promise<void> {
    if (!this.storedNext) return;
    await AsyncStorage.removeItem(nextTextKey(this.threadId));
    this.storedNext = undefined;
  }

  /** Saves [edit] in place of the draft a send left; the native side keeps that one, attachments included, for recovery. */
  private async replaceSaved(edit: Edit, replaces: {unsaved?: Edit}): Promise<void> {
    if (replaces.unsaved) {
      const {text, recoveryId = newRequestId()} = replaces.unsaved;
      replaces.unsaved.recoveryId = recoveryId;
      this.saved = await composerCall('composer/preserveDraft', {threadId: this.threadId, recoveryId, text});
      replaces.unsaved = undefined;
    }
    edit.recoveryId ??= newRequestId();
    const snapshot = await composerCall('composer/handoff', {threadId: this.threadId, handoffId: edit.recoveryId, text: edit.text});
    await this.forgetNext();
    this.acceptWrite(snapshot, edit);
  }

  move(revision: string, targetThreadId: string): Promise<ComposerSnapshot> {
    return this.enqueue(async () => {
      const target = await composerCall('composer/move', {threadId: this.threadId, revision, targetThreadId});
      this.saved = undefined;
      return target;
    });
  }

  /**
   * The draft a [move] left in [targetThreadId] although its answer never came, or null when that
   * thread does not hold it. Only asked before anything else reads or changes this draft.
   */
  movedInto(targetThreadId: string, revision: string): Promise<ComposerSnapshot | null> {
    return this.enqueue(async () => {
      // A failed reply is not proof of a move. The source must also have been emptied
      // at a different revision. After a restart only the two native slots remain.
      const [source, target] = await Promise.all([this.read(), composerCall('composer/read', {threadId: targetThreadId})]);
      if (source.revision === revision || !isEmptyDraft(source) || !target.revision || isEmptyDraft(target) || (this.saved && !sameMessage(target, this.saved))) return null;
      return target;
    });
  }

  retireAccepted(pending: ComposerSubmission, removePending: () => Promise<void>): Promise<void> {
    return this.enqueue(async () => {
      const legacyKey = legacyDraftKey(this.threadId);
      if (pending.draftRevision === undefined && legacyDraftMatches(await AsyncStorage.getItem(legacyKey), pending, this.threadId))
        await AsyncStorage.removeItem(legacyKey);
      const snapshot = this.saved = await this.read();
      await retireAcceptedSubmission(pending, {
        readDraft: async () => !this.edit && snapshot.revision === pending.draftRevision ? snapshot.text : null,
        writeDraft: async text => {
          if (this.edit) return;
          try {
            this.acceptWrite(await composerCall('composer/write', {threadId: this.threadId, revision: snapshot.revision, text}));
          } catch (problem) {
            if (!isDraftRevisionConflict(problem)) throw problem;
            this.saved = await this.read();
          }
        },
        removePending,
      });
    });
  }
}
