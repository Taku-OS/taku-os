/**
 * The drafts of the two conversations without a thread: TAKU before its first message, and the New
 * task page. TAKU's is the blank native draft (''), which it shares with Home's entry; the page has
 * its own ([NEW_TASK]), so neither ever shows or sends the other's words.
 *
 * Attachments are the exception. They reach a created thread only by `composer/move`, which leaves
 * from the blank native draft alone, so that draft keeps the page's attachments too. It holds one
 * conversation's at a time, and [lent] records whether they are the page's.
 */
import AsyncStorage from '@react-native-async-storage/async-storage';
import {AgentGatewayError} from '../native/agent';
import {NEW_TASK} from '../model/singleChat';
import {ComposerDraft, composerCall, writeWords, type ComposerSnapshot, type DraftWords} from './composerDraft';

const LENT = 'taku.agent.newTaskAttachments.v1';
const NO_WORDS: DraftWords = {text: '', plugins: [], quote: null};
type Change = (snapshot: ComposerSnapshot) => Promise<ComposerSnapshot | null>;

function atRevision(draft: ComposerSnapshot, revision: string): ComposerSnapshot {
  if (draft.revision !== revision) throw new AgentGatewayError('The draft changed before it was moved', 'DRAFT_REVISION_CONFLICT');
  return draft;
}
/** [draft] without the words that just went to a new thread. A failure leaves them here as well, and never stops that thread's send. */
const cleared = (draft: ComposerSnapshot) => writeWords(draft, NO_WORDS).catch(() => draft);

/** TAKU's draft while it has no thread, and the holder of the New task page's attachments. */
export class BlankDraft extends ComposerDraft {
  private lent = false;
  private readonly takuHasThread: () => boolean;

  constructor(takuHasThread: () => boolean) { super(''); this.takuHasThread = takuHasThread; }

  get lentToNewTask() { return this.lent; }
  get newTaskAttachments() { return this.lent ? this.saved?.attachments ?? [] : []; }
  override get snapshot() { return this.saved && this.lent ? {...this.saved, attachments: []} : this.saved; }

  /** Reads whose attachments the draft holds; the draft itself is restored apart. */
  async readLent(): Promise<boolean> { return this.lent = await AsyncStorage.getItem(LENT) !== null; }

  private async lend(lent: boolean): Promise<void> {
    if (lent) await AsyncStorage.setItem(LENT, '1');
    else await AsyncStorage.removeItem(LENT);
    this.lent = lent;
  }

  override async restore() {
    await this.readLent();
    return super.restore();
  }

  override mutateAttachments(operation: Change) { return this.mutateFor(false, operation); }

  /** Changes the attachments for the New task page ([newTask]) or TAKU, refused while the other one's are here. */
  async mutateFor(newTask: boolean, operation: Change): Promise<boolean> {
    await this.restore();
    if (this.lent !== newTask) {
      // Once TAKU has a thread no page but New task shows this draft: what was left here surfaces there.
      if (this.saved?.attachments.length && !(newTask && this.takuHasThread()))
        throw new AgentGatewayError('The other new conversation holds attachments', 'ATTACHMENTS_ELSEWHERE');
      await this.lend(newTask);
    }
    try { return await this.mutate(operation); }
    finally { if (this.lent && !this.saved?.attachments.length) await this.lend(false); }
  }

  override move(revision: string, target: string): Promise<ComposerSnapshot> {
    if (!this.lent) return super.move(revision, target);
    // The attachments here are the New task page's: only TAKU's words go.
    return this.enqueue(async () => {
      const own = atRevision(await this.read(), revision);
      const moved = await writeWords(await composerCall('composer/read', {threadId: target}), own);
      this.saved = await cleared(own);
      return moved;
    });
  }

  /** Moves the New task page's attachments to [target] with the page's [words]; TAKU's words stay. */
  moveNewTask(words: DraftWords, target: string): Promise<ComposerSnapshot> {
    return this.enqueue(async () => {
      const own = await this.read();
      try {
        const {revision} = await writeWords(own, words);
        const moved = await composerCall('composer/move', {threadId: '', revision, targetThreadId: target});
        await this.lend(false);
        return moved;
      } finally {
        try { this.saved = await writeWords(await this.read(), own); }
        catch { if (own.text) this.setText(own.text); /* Saved again by the next restore. */ }
      }
    });
  }
}

/** The New task page's draft: its own words, with the attachments the blank draft holds for it. */
export class NewTaskDraft extends ComposerDraft {
  private readonly blank: BlankDraft;

  constructor(blank: BlankDraft) { super(NEW_TASK, true); this.blank = blank; }

  override get snapshot() { return this.saved && {...this.saved, attachments: this.blank.newTaskAttachments}; }

  override async restore() {
    if (await this.blank.readLent()) await this.blank.restore();
    return super.restore();
  }

  override mutateAttachments(operation: Change) { return this.blank.mutateFor(true, operation); }

  override move(revision: string, target: string): Promise<ComposerSnapshot> {
    return this.enqueue(async () => {
      const own = atRevision(await this.read(), revision);
      const moved = this.blank.newTaskAttachments.length ? await this.blank.moveNewTask(own, target)
        : await writeWords(await composerCall('composer/read', {threadId: target}), own);
      this.saved = await cleared(own);
      return moved;
    });
  }
}
