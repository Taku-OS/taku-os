import {useCallback, useEffect, useMemo, useRef, useState} from 'react';
import {AppState, BackHandler} from 'react-native';
import AsyncStorage from '@react-native-async-storage/async-storage';
import {useLocales} from 'expo-localization';
import {getPanel} from '../panels/client';
import {callAgent, closeAgent, consumePanelLaunch, conversationRoute, isPanelLaunchConsumed, launchPanelTarget, launchThreadId, newRequestId, onOpenThread, selectConversation, setHandoffCandidate, subscribeSession, watchConversationVisible, AgentGatewayError, type PanelTarget} from '../native/agent';
import {runtimeFailureMessage} from '../model/taskMessage';
import {handoffCandidate, sendInFlight} from '../model/islandHandoff';
import {checkRemoval, removalDone, submitRemoval, type RemovalOutcome} from '../native/sessionRemovals';
import {editArchived, editThreads, type TaskEdits} from '../model/taskEdits';
import {taskState, taskWork} from '../model/taskStatus';
import {createTaskEditor, type ArchiveRefusal} from './taskEditor';
import {onComposerAttachment, pickComposerAttachment, type ComposerPickerKind} from '../native/composerPicker';
import {continuedSessionRoot, dismissedSessionRoot, projectSession, projectThreads, projectWorkspaces, record, string, NATIVE_PENDING, type Json, type SessionView, type ThreadSummary, type WorkspaceView} from '../model/session';
import {isAcceptedReceipt, isNotSentReceipt, pendingKey, preserveAndReleaseUnconfirmed, unconfirmedArchivePrefix, type PendingSubmission} from './submission';
import {ComposerDraft, findFirstMove, forgetFirstMove, isDraftRevisionConflict, isEmptyDraft, lookupPending, parseComposerSnapshot, storeFirstMove, submissionTarget,
  type ComposerAttachment, type ComposerPlugin, type ComposerQuote, type ComposerRecovery, type ComposerSnapshot, type ComposerSubmission, type FirstMove, type Reconciled, type Sending} from './composerDraft';
import {sameThreads, sameWorkspaces} from '../chat/renderStability';
import {readCurrent, restoreConversation, retryingRead, type RetryingRead} from './readLifecycle';
import {sessionReadOptions} from './sessionRead';
import {emptySessionStream, reduceSessionBatch, retainSessionBlocks, streamCursor, streamSessionRoot, sessionRootForDisplay, reconcileStreamHistory} from '../model/sessionStream';
import {acceptOptimisticReceipt, beginOptimisticSubmission, reconcileOptimisticSubmission, recordReceiptStartFailure, recoverQueuedSubmission, FIRST_RESPONSE_TIMEOUT_MS, type OptimisticSubmission} from '../model/optimisticChat';
import {isMainConversation, NEW_TASK, resolveSingleChatStartup, shouldClaimPrimaryThread, threadOf, type SettleTaskThread} from '../model/singleChat';
import {NO_PRIMARY_THREAD, PRIMARY_THREAD} from './primaryThread';
import {appendHomeDrafts} from '../chat/homeDraft';

let nextTaskPage = 0;
const GUARDED_PRIMARY = 'taku.agent.guardedPrimary.v1';
const SELECTED = 'taku.agent.selected.v1';
/** A conversation to open once the running action ends, with the Panel it is opened for; the latest request wins. */
type PendingOpen = {id: string; target: PanelTarget | null; open: () => void};
/** The thread a page's first message goes to, with its [move] there until the page has gone on in it. */
type FirstThread = {id: string; move?: FirstMove};

/** The stored guard that keeps a new task from becoming TAKU's conversation, with what storage and startup held before it. */
type PrimaryGuard = {key: string; previous: string | null; legacySelected: string | null};
/**
 * The attempts to create a New task thread, by a first message or by a call that creates its own.
 * They outlive the screen that began them, so the one mounted next shares them.
 * [created]: the threads New task got here, which the startup rule never takes for TAKU's conversation.
 * [unnamed]: one may exist whose ID never came (a lost answer, a call that creates its own).
 * [creating] counts the attempts that have not ended: a listing may already show their thread under
 * an ID not known yet. [relist] asks again for the listing that could not decide meanwhile.
 * [guard] is the one those attempts share while it can still be taken back: until one of them may
 * have created a thread, or TAKU's conversation is set. [guardSteps] keeps its reads and writes in order.
 */
const newTasks = {created: new Set<string>(), unnamed: false, creating: 0, relist: undefined as (() => void) | undefined,
  guard: undefined as PrimaryGuard | undefined, guardSteps: Promise.resolve()};

function inGuardOrder<T>(step: () => Promise<T>): Promise<T> {
  const done = newTasks.guardSteps.then(step);
  newTasks.guardSteps = done.then(() => {}, () => {});
  return done;
}

/** Ends one attempt. The guard is taken back when every attempt it covered was refused. */
const settleTaskThread: SettleTaskThread = outcome => inGuardOrder(async () => {
  if (outcome !== 'refused') {
    if (outcome === 'unnamed') newTasks.unnamed = true;
    else newTasks.created.add(outcome.id);
    newTasks.guard = undefined;
  } else if (newTasks.creating === 1 && newTasks.guard) {
    const {key, previous} = newTasks.guard;
    newTasks.guard = undefined;
    // A guard that cannot be taken back only keeps a restart from promoting a conversation.
    await (previous === null ? AsyncStorage.removeItem(key) : AsyncStorage.setItem(key, previous)).catch(() => {});
  }
  if (--newTasks.creating) return;
  const relist = newTasks.relist;
  newTasks.relist = undefined;
  relist?.();
});

/** Refusals that say an earlier attempt's thread can no longer take the first message. */
const FIRST_THREAD_SPENT = ['THREAD_UNAVAILABLE', 'DRAFT_TARGET_OCCUPIED'];

/** The assistant's record of TAKU's conversation: an ID, '' for none yet, null when unset, undefined when unreadable. */
const sharedMainThread = (value: unknown): string | null | undefined =>
  value === null ? null : typeof value === 'string' ? value : undefined;
async function readMainThread(): Promise<string | null | undefined> {
  try {
    return sharedMainThread((await callAgent('readMainThread')).threadId);
  } catch {
    return undefined;
  }
}
/** The conversation list (null when it could not be read) and the assistant's record of TAKU's conversation. */
type ThreadListing = {threads: ThreadSummary[] | null; mainThread: string | null | undefined};
/** How long a message waits for its archived Task to come back; it stays the draft when that takes longer, and other pages open again. */
const RESTORE_WAIT_MS = 30_000;
/** A failed draft restore is retried on its own at most this many times, after 1, 2 and 4 seconds. */
const DRAFT_RETRIES = 3;
const DRAFT_RETRY_MS = 1000;
const scheduleRetry = (retry: () => void, delayMs: number) => {
  const timer = setTimeout(retry, delayMs);
  return () => clearTimeout(timer);
};
/** [selected] is TAKU's conversation opened from this app's own copy ([held]) before a listing confirmed it. */
const primaryHeld = (selected: string, held: string | null) => held !== null && held === selected;
/**
 * [selected] takes no message yet, new or retried: TAKU's conversation before a listing confirmed
 * it ([primaryHeld]), or an existing conversation whose runtime state has not arrived (its first
 * session read not yet back, or a pending first frame, whose full read follows at once). A streamed
 * snapshot shows the history sooner but carries no runtime state, so only that read releases it.
 * A conversation without a thread (TAKU's empty one, New task) has no such read.
 */
const deliveryHeld = (selected: string, held: string | null, session: SessionView | null, firstReadSettled: boolean) =>
  primaryHeld(selected, held) || Boolean(threadOf(selected)) && (!firstReadSettled || session?.id === selected && session.nativePending);
/** A continue publishes one new task: optimistic correlation treats it as a fresh message. */
type ChatSubmission = {threadId: string; requestId: string; text: string; action: 'sendMessage' | 'steer'; expectedTurnId?: string};
const asChatSubmission = (pending: PendingSubmission): ChatSubmission => ({
  threadId: pending.threadId, requestId: pending.requestId, text: pending.text,
  action: pending.action === 'continue' ? 'sendMessage' : pending.action, expectedTurnId: pending.expectedTurnId});
const unconfirmedArchiveKey = (threadId: string, requestId: string) => `${unconfirmedArchivePrefix(threadId)}${requestId}`;

/** Gateway failures after which a submission may still be in flight (as HomeComposer.deliveryCouldBeUnknown). */
const deliveryMayBeUnknown = ['GATEWAY_UNAVAILABLE', 'NATIVE_UNAVAILABLE', 'INVALID_RESPONSE', 'RUNTIME_UNAVAILABLE',
  'RESULT_EXPIRED', 'RESULT_TOO_LARGE', 'RESPONSE_TOO_LARGE', 'DRAFT_SAVE_FAILED'];
const definitelyRefused = (problem: unknown): problem is AgentGatewayError =>
  problem instanceof AgentGatewayError && /^[A-Z][A-Z_]{2,80}$/.test(problem.code) && !deliveryMayBeUnknown.includes(problem.code);
/** The gateway answered that [requestId] was not submitted and never will be. */
class NotSubmitted extends AgentGatewayError {
  readonly requestId: string;
  constructor(requestId: string, code: string) { super('Request was not submitted', code); this.requestId = requestId; }
}

/**
 * The Panel's current source version once its last update has settled; an edit bound to an older
 * version would be refused as stale. Waits up to ~10 s for an update still being applied.
 */
async function settledSourceVersion(panelId: string): Promise<number> {
  for (let attempt = 0; attempt < 20; attempt++) {
    const detail = await getPanel(panelId);
    if (detail.updateReceipt?.outcome !== 'pending') return detail.panel.sourceVersion;
    await new Promise(resolve => setTimeout(resolve, 500));
  }
  throw new AgentGatewayError('The last Panel change is still being applied', 'PANEL_UPDATE_PENDING');
}

const EMPTY_WORKSPACES: WorkspaceView[] = [];
const EMPTY_OPTIMISTIC: OptimisticSubmission[] = [];
const EMPTY_ATTACHMENTS: readonly ComposerAttachment[] = [];
const EMPTY_PLUGINS: readonly ComposerPlugin[] = [];
const EMPTY_RECOVERY: readonly ComposerRecovery[] = [];

export function useAgentController() {
  const [session, setSession] = useState<SessionView | null>(null);
  // The conversation can be ready before its history index. Only a successful listing can be empty.
  const [threads, setThreads] = useState<ThreadSummary[] | null>(null);
  const [workspaces, setWorkspaces] = useState<WorkspaceView[]>(EMPTY_WORKSPACES);
  const [selected, setSelected] = useState('');
  const [primaryThreadId, setPrimaryThreadId] = useState('');
  const [conversationKey, setConversationKey] = useState('new');
  const [optimisticSubmissions, setOptimisticSubmissions] = useState<OptimisticSubmission[]>(EMPTY_OPTIMISTIC);
  const visibleOptimisticSubmissions = useMemo(() => {
    if (!optimisticSubmissions.length) return EMPTY_OPTIMISTIC;
    const matched = optimisticSubmissions.filter(request => request.threadId === selected);
    return matched.length ? matched : EMPTY_OPTIMISTIC;
  }, [optimisticSubmissions, selected]);
  const [draft, setDraft] = useState('');
  const [draftSnapshot, setDraftSnapshot] = useState<ComposerSnapshot>();
  const [loading, setLoading] = useState(true);
  // Whether the open conversation's first session read came back ([deliveryHeld]); the guard of a
  // send or retry reads the ref between renders ([deliveryHeldNow]).
  const [firstReadSettled, setFirstReadSettledState] = useState(false);
  const firstReadSettledRef = useRef(false);
  const setFirstReadSettled = useCallback((value: boolean) => { firstReadSettledRef.current = value; setFirstReadSettledState(value); }, []);
  const [restoring, setRestoring] = useState(true);
  /** A message is on its way, from the tap on Send or Retry to the end of that action, whatever is opened meanwhile. */
  const [sending, setSending] = useState(false);
  /** The entry on screen takes the next message although an action runs: not on a page that is only waiting to be left. */
  const [acceptsNext, setAcceptsNextState] = useState(false);
  const acceptsNextRef = useRef(false);
  const setAcceptsNext = useCallback((value: boolean) => {
    acceptsNextRef.current = value;
    if (mounted.current) setAcceptsNextState(value);
  }, []);
  const [pendingSubmission, setPendingSubmission] = useState<ComposerSubmission | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [draftError, setDraftError] = useState('');
  const [readError, setReadError] = useState('');
  const [selectionError, setSelectionError] = useState('');
  const [historyError, setHistoryError] = useState('');
  const [workspaceError, setWorkspaceError] = useState('');
  const [refreshRevision, setRefreshRevision] = useState(0);
  const [visible, setVisible] = useState(false);
  // Counts conversations opened from outside the chat (island, Feed, Panels), the current one
  // included, so the screen can leave Taku Home for the conversation it was asked to show.
  const [externalOpens, setExternalOpens] = useState(0);
  // Told of an outside open as it arrives, before the count renders: a receipt landing in between
  // must already see the conversation reopened.
  const [externalOpenListeners] = useState(() => new Set<() => void>());
  const onExternalOpen = useCallback((listener: () => void) => {
    externalOpenListeners.add(listener);
    return () => { externalOpenListeners.delete(listener); };
  }, [externalOpenListeners]);
  const locale = useLocales()[0]?.languageCode;
  const zh = locale === 'zh';
  const mounted = useRef(true), generation = useRef(0), navigationRevision = useRef(0), actionRunning = useRef(false);
  const selectedRef = useRef(''), primaryThreadRef = useRef(''), draftRef = useRef(''), sessionRef = useRef<SessionView | null>(null), taskRef = useRef<Json>({});
  const streamRef = useRef({state: emptySessionStream(''), healthy: false, failed: false});
  const sidebandRef = useRef<Json>({});
  const [drafts] = useState(() => new Map<string, ComposerDraft>());
  const navigationWrites = useRef(Promise.resolve());
  const selectionWrites = useRef(Promise.resolve());
  const historyRevision = useRef(0);
  const pendingOpen = useRef<PendingOpen | null>(null);
  /** A Live binding that arrived while an action ran ([followLiveThread]); a [pendingOpen] replaces it. */
  const pendingLiveThread = useRef<(() => Promise<void>) | null>(null);
  const isNavigationCurrent = useCallback((revision: number) =>
    mounted.current && navigationRevision.current === revision && pendingOpen.current === null, []);
  /** The native route the chat last chose ([nameConversation]); a different one is an outside request not announced yet. */
  const followedRoute = useRef('');
  /** By the page a first message is sent from ('' or [NEW_TASK]): the thread its next attempt goes to. */
  const firstThreads = useRef(new Map<string, FirstThread>());
  /** A floating call can reopen the exact page it came from. */
  const newTaskPage = useRef('');
  const launchFailure = useRef<unknown>(null);
  /** Navigation context only: the panel whose original conversation this send continues. */
  const panelTarget = useRef<PanelTarget | null>(null);
  // The chat shows the attached panel (Figma 4-1); the ref stays the source the send path reads.
  const [attachedPanel, setAttachedPanel] = useState<PanelTarget | null>(null);
  const assignPanelTarget = useCallback((target: PanelTarget | null) => { panelTarget.current = target; setAttachedPanel(target); }, []);
  // Launches this screen has already continued: editing stays on that Panel, each further edit bound
  // to its current source version, until the user removes the chip or leaves the conversation.
  const continuedLaunches = useRef(new Set<string>());
  const [continuedLaunch, setContinuedLaunch] = useState('');
  const draftReady = useRef(false);
  /** The open selection's draft restore, retried on its own timer, and sooner by a session read, a return to the app or a Home draft. */
  const draftRestore = useRef<{ticket: number; read: RetryingRead} | null>(null);
  /** Advances on every write of TAKU's conversation here ([adoptPrimaryThread]), so an older listing never replaces it. */
  const primaryRevision = useRef(0);
  /**
   * TAKU's conversation as this app last saw it, opened before the assistant's record confirmed it:
   * no send, retry, Home draft or Market plugin goes there until then, since TAKU may be another
   * conversation. Only [settleProvisionalPrimary] ends it.
   */
  const unconfirmedPrimary = useRef<string | null>(null);
  const [heldPrimary, setHeldPrimary] = useState<string | null>(null);
  const holdUnconfirmedPrimary = useCallback((id: string | null) => {
    unconfirmedPrimary.current = id;
    if (mounted.current) setHeldPrimary(id);
  }, []);
  /**
   * This app's record of TAKU's conversation read at startup (null: never recorded, '': none yet),
   * with the conversation open before then, for an assistant that has no record of its own: the
   * first latest listing to answer while nothing set TAKU here since resolves it ([adoptUnrecordedPrimary]).
   */
  const startupPrimary = useRef<{local: string | null; legacySelected: string | null; revision: number} | null>(null);
  /**
   * Requests from outside the chat for the next message: Ask Taku text from Home, a plugin from the
   * Plugin Market. Each waits for the conversation it goes into ([applyIncoming]), then is applied once.
   * The plugin is bound to the conversation its first attempt went to ([openConversationId], null before it).
   */
  const incoming = useRef<{drafts: string[]; plugin: {id: string; conversation: string | null} | null}>({drafts: [], plugin: null});
  const [incomingArrivals, setIncomingArrivals] = useState(0);
  const addingIncomingPlugin = useRef(false);
  /** The message a failed plugin or quote change showed, which that draft's next successful change clears. */
  const composerChangeError = useRef('');
  /** The selection (its generation) whose opening read already asked for a first frame: once per selection, not per return to the app. */
  const firstFrameAsked = useRef(-1);
  // The screen's copy of draftReady, and whether the last restore failed rather than still running.
  const [draftAvailable, setDraftAvailable] = useState(false);
  const draftFailed = useRef(false);
  const optimisticRef = useRef<OptimisticSubmission[]>([]);
  sessionRef.current = session;

  const updateOptimistic = useCallback((update: (requests: OptimisticSubmission[]) => OptimisticSubmission[]) => {
    const next = update(optimisticRef.current);
    if (next.length === optimisticRef.current.length && next.every((request, index) => request === optimisticRef.current[index])) return;
    optimisticRef.current = next;
    if (mounted.current) setOptimisticSubmissions(next);
  }, []);

  const reconcileOptimistic = useCallback((view: SessionView) => {
    updateOptimistic(requests => {
      const next = requests.map(request => request.threadId === view.id ? reconcileOptimisticSubmission(request, view) : request);
      const recovered = recoverQueuedSubmission(view, next);
      return recovered ? [...next, recovered] : next;
    });
  }, [updateOptimistic]);

  useEffect(() => {
    const waiting = optimisticSubmissions.filter(request => request.state === 'sending' || request.state === 'accepted');
    if (!waiting.length) return;
    const deadline = Math.min(...waiting.map(request => request.startedAt + FIRST_RESPONSE_TIMEOUT_MS));
    const timer = setTimeout(() => updateOptimistic(requests => requests.map(request =>
      reconcileOptimisticSubmission(request, sessionRef.current?.id === request.threadId ? sessionRef.current : null))), Math.max(0, deadline - Date.now()));
    return () => clearTimeout(timer);
  }, [optimisticSubmissions, updateOptimistic]);

  const message = useCallback((problem: unknown) => {
    const code = problem instanceof AgentGatewayError ? problem.code : '';
    const messages: Record<string, [string, string]> = {
      THREAD_UNAVAILABLE: ['This conversation is unavailable. Choose another conversation or try refreshing.', '此会话暂不可用，请刷新或选择其他会话。'],
      TURN_CHANGED: ['The turn has changed. Refresh before sending this requirement.', '当前轮次已变化，请刷新后再发送补充要求。'],
      THREAD_QUEUED: ['This conversation already has a queued task. Wait for it to start.', '此会话已有排队中的任务，请稍候。'],
      THREAD_BUSY: ['This conversation is already working. Refresh to add a requirement to its active turn.', '此会话正在执行，请刷新后向当前轮次补充要求。'],
      TURN_STARTED: ['The queued task has started. Refresh to stop the active turn.', '排队任务已开始执行，请刷新后停止当前轮次。'],
      BUSY: ['Agent is busy. Please try again.', 'Agent 正忙，请稍后重试。'],
      RUNTIME_UNAVAILABLE: ['The Agent service is unavailable. Open Settings to check the connection.', 'Agent 服务暂不可用，请打开设置检查连接。'],
      RUNTIME_NOT_INSTALLED: ['The selected agent runtime is not installed or needs repair after an update. Open Taku AI to install it or choose another runtime.', '所选 Agent 运行时未安装或需要在更新后修复。请打开 Taku AI 安装，或选择其他运行时。'],
      HISTORY_UNAVAILABLE: ['Conversation history could not refresh. Please try again.', '会话列表暂未刷新，请稍后重试。'],
      WORKSPACE_UNAVAILABLE: ['Workspace preview is temporarily unavailable.', '工作区预览暂不可用。'],
      DRAFT_RESTORE_UNAVAILABLE: ['Your saved draft could not be restored. Refresh before sending.', '暂时无法恢复已保存的草稿，请刷新后再发送。'],
      DRAFT_SAVE_UNAVAILABLE: ['Your draft could not be saved. Please try again.', '草稿暂时无法保存，请重试。'],
      DRAFT_REVISION_CONFLICT: ['The saved draft changed elsewhere. Your edits are still here. Review the other draft before sending.', '已保存的草稿在其他界面发生变化。此处的编辑仍保留，请核对另一份草稿后再发送。'],
      SCREENSHOT_UNAVAILABLE: ['Screenshot unavailable. Send again; your draft is preserved.', '截图已不可用，请重新发送。草稿已保留。'],
      UNKNOWN_DELIVERY: ['Delivery is not confirmed. Your draft is saved; do not submit it as a new request.', '发送状态尚未确认。草稿已保存，请勿作为新请求重复提交。'],
      PENDING_DIFFERENT: ['A previous message still needs confirmation. Use “Retry original request”; your new draft will be retained.', '上一条消息尚未确认，请使用“重试原请求”。新的草稿会保留。'],
      QUEUED: ['Your message is queued. You can add a requirement once execution starts.', '消息正在排队，开始执行后可补充要求。'],
      NO_TURN: ['There is no active turn to stop.', '当前没有正在执行的轮次。'],
      TASK_FAILURE_CHANGED: ['The task has changed. Refresh before restoring its request.', '任务状态已变化，请刷新后再恢复原请求。'],
      DRAFT_NOT_EMPTY: ['Your newer draft has been kept. Save or clear it before restoring this request.', '已保留你正在编辑的新草稿，请先保存或清空，再恢复原请求。'],
      NO_FAILED_PROMPT: ['The original request is unavailable. Its failure record is still shown.', '原请求内容暂不可用，失败记录仍会保留显示。'],
      SOURCE_THREAD_NOT_FOUND: ['The panel\u2019s original conversation is unavailable. Open the panel from its list to check its source.', '该面板的原对话已不可用，请从面板列表检查其来源。'],
      SOURCE_CHANGED: ['The panel source changed before this request was sent. Open the panel again for its current source.', '发送前面板来源已变化，请重新打开面板以使用当前来源。'],
      SOURCE_UNAVAILABLE: ['The panel source is unavailable right now. Your text is kept.', '面板来源暂时不可用，内容已保留。'],
      PANEL_NOT_FOUND: ['This panel no longer exists. Reopen it from the Panels list.', '该面板已不存在，请从面板列表重新打开。'],
      PANEL_CONTRACT_MISMATCH: ['Update the Assistant to continue editing this panel.', '请更新 Assistant 后继续修改此面板。'],
      VERSION_CONFLICT: ['The panel changed on another surface. Review it before sending again.', '面板在另一个界面已变化，请核对后再发送。'],
      IDEMPOTENCY_CONFLICT: ['A different request already used this request ID. Start a new message.', '另一个请求已使用此请求 ID，请重新发送。'],
      ATTACHMENT_TOO_LARGE: ['Attachments must be at most 20 MB. Larger files were not added.', '附件不能超过 20 MB，过大的文件未添加。'],
      ATTACHMENT_LIMIT: ['A message can carry up to 8 attachments. The rest were not added.', '每条消息最多 8 个附件，其余未添加。'],
      CAMERA_PERMISSION_DENIED: ['Camera access is off. Allow it for Taku Agent in system settings to take a photo.', '相机权限已关闭。请在系统设置中允许 Taku Agent 使用相机后再拍照。'],
      ATTACHMENT_UNREADABLE: ['That file could not be read. Choose another file.', '无法读取该文件，请选择其他文件。'],
      ATTACHMENT_UNAVAILABLE: ['That attachment is no longer available. Add it again.', '该附件已不可用，请重新添加。'],
      PLUGIN_UNAVAILABLE: ['That plugin is not installed and enabled. Check it in Plugin Market.', '该插件未安装或未启用，请在插件市场中检查。'],
      PLUGIN_LIMIT: ['A message can use up to 4 plugins.', '每条消息最多使用 4 个插件。'],
      PANEL_UPDATE_PENDING: ['The last Panel change is still being applied. Send again in a moment.', '上一次面板修改仍在应用中，请稍后再发送。'],
      ATTACHMENT_ACCESS_DENIED: ['Taku could not get access to that file. Choose it again.', 'Taku 无法访问该文件，请重新选择。'],
      DRAFT_TARGET_OCCUPIED: ['That conversation already has content. Your draft stays here.', '该会话已有内容，草稿仍保留在此处。'],
      PICKER_UNAVAILABLE: ['The attachment picker could not open. Please try again.', '无法打开附件选择器，请重试。'],
      PICKER_BUSY: ['An attachment picker is already open.', '附件选择器已经打开。'],
    };
    return messages[code]?.[zh ? 1 : 0] || runtimeFailureMessage(zh ? 'zh' : 'en', code) || (zh ? '暂时无法连接 Agent。内容已保留，请重试。' : 'Could not reach Agent. Your content is retained; please try again.');
  }, [zh]);
  const messageRef = useRef(message);
  messageRef.current = message;

  const composer = useCallback((id: string) => {
    let slot = drafts.get(id);
    if (!slot) { slot = new ComposerDraft(id, id === NEW_TASK); drafts.set(id, slot); }
    return slot;
  }, [drafts]);

  const showDraft = useCallback((text: string) => {
    draftRef.current = text;
    setDraft(text);
  }, []);

  /** The one way a draft reaches the composer; one of a conversation not open stays out of it. */
  const showSlot = useCallback((slot: ComposerDraft) => {
    if (!mounted.current || selectedRef.current !== slot.threadId) return;
    const {text, shown, request} = slot.holder;
    showDraft(text);
    setDraftSnapshot(draftReady.current ? shown : undefined);
    setPendingSubmission(request ?? null);
  }, [showDraft]);

  const flushDraft = useCallback(async (slot: ComposerDraft) => {
    const ticket = generation.current;
    const isCurrent = () => mounted.current && generation.current === ticket && selectedRef.current === slot.threadId;
    try {
      await slot.holder.flush();
      if (isCurrent()) { showSlot(slot); setDraftError(''); }
    } catch (problem) {
      if (isCurrent()) {
        if (isDraftRevisionConflict(problem)) showSlot(slot);
        const code = isDraftRevisionConflict(problem) ? 'DRAFT_REVISION_CONFLICT' : 'DRAFT_SAVE_UNAVAILABLE';
        setDraftError(messageRef.current(new AgentGatewayError('Draft save failed', code)));
      }
      throw problem;
    }
  }, [showSlot]);

  const saveDraft = useCallback(async (id: string, value: string) => {
    const slot = composer(id);
    slot.holder.setText(value);
    showDraft(value);
    await flushDraft(slot);
  }, [composer, flushDraft, showDraft]);

  const draftSelection = generation.current;
  const updateDraft = useCallback((value: string) => {
    if (generation.current !== draftSelection || selectedRef.current !== selected) return false;
    if (!acceptsNextRef.current && (!draftReady.current || actionRunning.current)) return false;
    void saveDraft(selected, value).catch(() => {});
    return true;
  }, [draftSelection, saveDraft, selected]);

  const applyDictation = useCallback(async (value: string, expected: {threadId: string; revision: string; text: string}) => {
    if (!draftReady.current || actionRunning.current || generation.current !== draftSelection ||
        selectedRef.current !== expected.threadId || draftRef.current !== expected.text) return false;
    const slot = composer(expected.threadId);
    const applied = await slot.applyDictation(value, expected);
    if (generation.current === draftSelection) showSlot(slot);
    return applied;
  }, [composer, draftSelection, showSlot]);

  const syncNativeSelection = useCallback((id: string, ticket: number) => {
    const resume = navigationWrites.current.catch(() => {}).then(async () => {
      // The chat reads the session itself; the selection alone is written here.
      if (threadOf(id) && mounted.current && generation.current === ticket) await callAgent('resumeThread', {threadId: id, selectOnly: true});
    });
    navigationWrites.current = resume;
    return resume;
  }, []);

  /** The conversation on screen: its thread, '' for TAKU's empty one, or this one New task page. */
  const openConversationId = useCallback(() =>
    selectedRef.current === NEW_TASK ? newTaskPage.current : selectedRef.current, []);

  /**
   * Tells the native side which conversation the chat shows. A request from outside that arrived after
   * [since] is newer and keeps its place, with its Panel: it opens as soon as it is announced.
   */
  const nameConversation = useCallback((id: string, since = followedRoute.current) => {
    const route = selectConversation(threadOf(id) || null, since);
    if (route) followedRoute.current = route;
    return Boolean(route);
  }, []);

  /** Shows what [ComposerDraft.reconcile] found out: the request that is over, the one that owns the draft now, and the next message. */
  const showReconciled = useCallback((slot: ComposerDraft, {settled, saveError, pendingReceipt}: Reconciled) => {
    if (settled) {
      const {request, receipt} = settled;
      updateOptimistic(requests => requests.flatMap(item => item.requestId !== request.requestId ? [item]
        : isAcceptedReceipt(request, receipt) ? [reconcileOptimisticSubmission(acceptOptimisticReceipt(item, receipt), sessionRef.current)]
          : isNotSentReceipt(request, receipt) ? [{...item, state: 'failed', nonDeliverable: true}] : []));
    }
    if (!mounted.current || selectedRef.current !== slot.threadId) return;
    const pending = slot.request;
    if (pending) {
      const unconfirmed = messageRef.current(new AgentGatewayError('Unconfirmed delivery', 'UNKNOWN_DELIVERY'));
      if (!slot.sending) {
        const restoreFailure = (row: OptimisticSubmission) => {
          if (!pendingReceipt || !isAcceptedReceipt(pending, pendingReceipt) || row.requestId !== pending.requestId) return row;
          const recorded = recordReceiptStartFailure(row, pendingReceipt);
          return recorded === row ? row : reconcileOptimisticSubmission(recorded, null);
        };
        updateOptimistic(requests => requests.some(request => request.requestId === pending.requestId)
          ? pendingReceipt ? requests.map(restoreFailure) : requests
          : [...requests, restoreFailure({...beginOptimisticSubmission(asChatSubmission(pending), null), startedAt: pending.startedAt || Date.now(),
            baselineBlockIds: pending.baselineBlockIds || [], baselineTurnIds: pending.baselineTurnIds || [],
            correlationPending: !pending.baselineBlockIds, state: 'failed', errorKey: 'replyFailed', error: unconfirmed})]);
        setError(unconfirmed);
      }
    } else if (settled) {
      const waiting = ['UNKNOWN_DELIVERY', 'PENDING_DIFFERENT'].map(code => messageRef.current(new AgentGatewayError('Settled', code)));
      setError(current => waiting.includes(current) ? '' : current);
    }
    setDraftError(saveError ? messageRef.current(saveError) : '');
    showSlot(slot);
  }, [showSlot, updateOptimistic]);

  /** Continues [source], which [move] brought to its target as [moved]; the page it left starts over with a new draft. */
  const continueInTarget = useCallback(async (source: ComposerDraft, move: FirstMove, moved: ComposerSnapshot) => {
    const target = composer(move.target);
    target.takeOver(source, moved, move);
    await target.claimNext(source, move);
    drafts.delete(move.source);
  }, [composer, drafts]);

  /**
   * Finds out where an unfinished [move] left its draft, for either end of it, and brings what was
   * typed after that message there too. Until this is done neither end saves that text as its draft.
   */
  const settleFirstMove = useCallback(async (move: FirstMove, isCurrent: () => boolean): Promise<ComposerSnapshot | undefined> => {
    const source = composer(move.source), moved = await source.movedInto(move);
    if (!isCurrent()) return;
    if (moved) {
      await continueInTarget(source, move, moved);
      return moved;
    }
    await forgetFirstMove(move);
    firstThreads.current.set(move.source, {id: move.target});
  }, [composer, continueInTarget]);

  /**
   * Restores [id]'s saved draft for selection [ticket]: the native draft, and what became of a
   * request still pending there, read under the request ID it already has. Nothing is submitted or
   * given a new request ID here. Resolves whether the draft is ready for this selection, or the
   * draft as the thread that turned out to hold it has it ([FirstThread]).
   */
  const restoreDraft = useCallback(async (id: string, slot: ComposerDraft, ticket: number): Promise<boolean | {moved: ComposerSnapshot}> => {
    const isCurrent = () => mounted.current && generation.current === ticket;
    let restored: boolean | {moved: ComposerSnapshot} = false;
    setRestoring(true);
    await readCurrent({
      isCurrent,
      read: async () => {
        await selectionWrites.current;
        if (!isCurrent()) return;
        const move = firstThreads.current.get(id)?.move ?? await findFirstMove(id);
        if (!isCurrent()) return;
        const moved = move && await settleFirstMove(move, isCurrent);
        if (!isCurrent()) return;
        return moved && move.source === id ? {moved} : slot.restore();
      },
      accept: result => {
        if (!result) return;
        if ('moved' in result) { restored = result; return; }
        // A restore that succeeds, the first or a retry, clears the restore failure it replaces.
        draftFailed.current = false;
        draftReady.current = true;
        setDraftAvailable(true);
        // The page [id]'s first message came from has gone on here: its next message is another one's first.
        for (const [source, first] of firstThreads.current) if (first.move?.target === id) firstThreads.current.delete(source);
        showReconciled(slot, result);
        restored = true;
      },
      // A missing receipt read must never enable a new request ID. Release the spinner, keep Send guarded.
      reject: () => {
        draftFailed.current = true;
        setDraftError(messageRef.current(new AgentGatewayError('Draft restore failed', 'DRAFT_RESTORE_UNAVAILABLE')));
      },
      settled: () => setRestoring(false),
    });
    return restored;
  }, [settleFirstMove, showReconciled]);

  /**
   * Retries the open selection's failed draft restore (on its session read, a return to the app, or
   * a Home draft that is waiting for it). At most [DRAFT_RETRIES] times, each after its pause.
   */
  const retryDraftRestore = useCallback(() => {
    const restore = draftRestore.current;
    if (!mounted.current || !restore || restore.ticket !== generation.current || draftReady.current) return;
    void restore.read.retry();
  }, []);

  const select = useCallback(async function open(id: string, preserveConversationKey = false): Promise<void> {
    if (!mounted.current) return;
    if (panelTarget.current && panelTarget.current.originThreadId !== id) assignPanelTarget(null);
    const ticket = ++generation.current;
    // The previous selection's restore, and the retry it may have scheduled, end here.
    draftRestore.current?.read.cancel();
    const slot = composer(id);
    draftReady.current = false; draftFailed.current = false; setDraftAvailable(false); setRestoring(true); setPendingSubmission(null);
    selectedRef.current = id;
    if (!preserveConversationKey) setConversationKey(openConversationId() || 'new');
    streamRef.current = {state: emptySessionStream(id), healthy: false, failed: false};
    sidebandRef.current = {};
    setSelected(id); setSession(null); sessionRef.current = null; taskRef.current = {};
    // Reopening the already-selected thread also invalidates the previous polling ticket.
    setRefreshRevision(value => value + 1);
    setWorkspaces(prev => prev.length ? EMPTY_WORKSPACES : prev); setWorkspaceError(''); setError(''); setReadError(''); setSelectionError(''); setLoading(Boolean(threadOf(id))); setFirstReadSettled(false);
    setDraftError('');
    showDraft(slot.holder.text);
    setDraftSnapshot(undefined);
    // Native settings and the frontend keep the same selected conversation.
    // A slow earlier resume must finish before a later selection writes the preference.
    void syncNativeSelection(id, ticket).catch(e => {
      if (mounted.current && generation.current === ticket) setSelectionError(messageRef.current(e));
    });
    selectionWrites.current = selectionWrites.current.catch(() => {}).then(async () => {
      if (mounted.current && generation.current === ticket) await AsyncStorage.setItem(SELECTED, threadOf(id));
    });
    const read = retryingRead(async () => {
      const restored = await restoreDraft(id, slot, ticket);
      if (typeof restored === 'boolean') return restored;
      if (!mounted.current || generation.current !== ticket || pendingOpen.current) return false;
      // The first message is in its thread already, unsent: the page goes on there.
      updateOptimistic(requests => requests.filter(request => request.threadId !== id));
      const {moved} = restored;
      nameConversation(moved.threadId);
      // Not left to the restore that opening it starts: another choice may drop that one.
      void composer(moved.threadId).reconcile().catch(() => {});
      await open(moved.threadId, true);
      return true;
    }, {retries: DRAFT_RETRIES, pauseMs: failures => DRAFT_RETRY_MS * 2 ** (failures - 1), now: () => Date.now(), schedule: scheduleRetry});
    draftRestore.current = {ticket, read};
    await read.run();
  }, [assignPanelTarget, composer, nameConversation, openConversationId, restoreDraft, setFirstReadSettled, showDraft, syncNativeSelection, updateOptimistic]);

  /** Takes [id] as TAKU's conversation on this screen only; what storage holds stays, an open attempt's guard included. */
  const showPrimaryThread = useCallback((id: string) => {
    primaryRevision.current++;
    primaryThreadRef.current = id;
    if (mounted.current) setPrimaryThreadId(id);
  }, []);

  /**
   * The one writer of TAKU's conversation here, whether this app set it or followed the assistant's
   * record. '' is stored too (as NO_PRIMARY_THREAD): it says TAKU was started afresh and has no
   * thread until its next first message creates one, which a restart must not mistake for a device
   * that never had a main conversation.
   */
  const adoptPrimaryThread = useCallback((id: string) => {
    showPrimaryThread(id);
    // What a guard replaced is older than this.
    newTasks.guard = undefined;
    void AsyncStorage.setItem(PRIMARY_THREAD, id || NO_PRIMARY_THREAD).catch(() => {});
  }, [showPrimaryThread]);

  /**
   * The one place the hold on TAKU's conversation opened from this app's copy ends. [confirmed]: the
   * latest listing, or the assistant's own record, named TAKU's conversation; when that is another
   * one and the held conversation is still on screen, it opens first, so Home text and plugins
   * waiting for it go there. So does the confirmed one when startup has opened nothing yet (it waits
   * for its own, older listing): that listing's answer no longer matters. Otherwise the user (or
   * this app) chose where to go, and nothing moves.
   */
  const settleProvisionalPrimary = useCallback((confirmed: boolean) => {
    const held = unconfirmedPrimary.current;
    if (held === null || !mounted.current) return;
    const target = primaryThreadRef.current, nothingOpened = draftRestore.current === null;
    const opening = confirmed && (target !== held || nothingOpened) && selectedRef.current === held ? select(target) : null;
    holdUnconfirmedPrimary(null);
    void opening?.catch(e => { if (mounted.current && selectedRef.current === target) setError(messageRef.current(e)); });
  }, [holdUnconfirmedPrimary, select]);

  /**
   * Sets TAKU's own thread here and in the assistant's record, the one Home's bottom entry and the
   * side-key overlay follow (BUG-0063). Set here, it leaves nothing for a listing to confirm.
   */
  const persistPrimaryThread = useCallback((id: string) => {
    adoptPrimaryThread(id);
    void callAgent('setMainThread', {threadId: id}).catch(() => {});
    settleProvisionalPrimary(false);
  }, [adoptPrimaryThread, settleProvisionalPrimary]);

  /**
   * TAKU's conversation as Home or an agent may have set it since (the bottom entry claims TAKU's
   * new conversation when it has none): followed here without writing it back. [main] was read
   * when TAKU's conversation here was at [revision]; one set here since then stays. With [listed]
   * it must be one of those rows; without, the assistant already checked it (readMainThread).
   */
  const followMainThread = useCallback((listed: readonly ThreadSummary[] | null, main: string | null | undefined, revision: number) => {
    if (typeof main !== 'string' || !mounted.current || main === primaryThreadRef.current || primaryRevision.current !== revision) return;
    if (main && listed && !listed.some(thread => thread.id === main)) return;
    adoptPrimaryThread(main);
  }, [adoptPrimaryThread]);

  /**
   * TAKU's conversation when the assistant has no record of it (an older install, or its record left
   * the list): this app's copy while [threads] still has it, carried over to the assistant once;
   * otherwise the startup rule's pick from [threads], or none yet, recorded here and there. Only
   * while nothing set TAKU's conversation here since startup. Resolves whether TAKU's conversation is
   * settled: this app's copy is never confirmed without a listing that has it, nor anything while a
   * new task's thread is being created, which [threads] may show already: [relist] is called after that.
   */
  const adoptUnrecordedPrimary = useCallback((threads: readonly ThreadSummary[] | null, relist: () => void) => {
    // A listing answering after the screen went away records nothing.
    if (!mounted.current) return false;
    const copy = startupPrimary.current;
    if (!copy || primaryRevision.current !== copy.revision) return true;
    if (newTasks.creating) { newTasks.relist = relist; return false; }
    const local = copy.local;
    if (local && !threads) return false;
    startupPrimary.current = null;
    const id = local !== null && (local === '' || threads?.some(thread => thread.id === local)) ? local
      : resolveSingleChatStartup({storedPrimaryId: null, legacySelectedId: copy.legacySelected,
        // The conversation open before this start is older than any new task; no other is sure to be.
        threads: (threads ?? []).filter(({id}) => newTasks.unnamed ? id === copy.legacySelected : !newTasks.created.has(id))}).primaryThreadId;
    // A device that never recorded TAKU and has no conversation has nothing to record.
    if (local === null && !id && !newTasks.created.size && !newTasks.unnamed) return true;
    if (id !== primaryThreadRef.current) adoptPrimaryThread(id);
    if (local) void AsyncStorage.removeItem(GUARDED_PRIMARY).catch(() => {});
    void callAgent('setMainThread', {threadId: id}).catch(() => {});
    return true;
  }, [adoptPrimaryThread]);

  /**
   * Reads the conversation list and TAKU's conversation with it. Only the latest listing answers:
   * an older one never moves TAKU's conversation or ends its hold, since a newer one is on its way.
   */
  const loadThreads = useCallback(async function load(): Promise<ThreadListing> {
    const ticket = ++historyRevision.current, revision = primaryRevision.current;
    const latest = () => historyRevision.current === ticket;
    let listed: Json | null = null, threads: ThreadSummary[] | null = null;
    try {
      listed = await callAgent('listThreads');
      threads = projectThreads(listed);
    } catch {
      if (mounted.current && latest())
        setHistoryError(messageRef.current(new AgentGatewayError('History list unavailable', 'HISTORY_UNAVAILABLE')));
    }
    if (threads && mounted.current && latest()) {
      setThreads(prev => sameThreads(prev, threads) ? prev : threads);
      setHistoryError('');
    }
    // The listing names TAKU's conversation by the assistant's rule; an older assistant, or one
    // whose list could not be read, is asked on its own.
    const mainThread = threads && listed && 'mainThread' in listed ? sharedMainThread(listed.mainThread) : await readMainThread();
    if (latest()) {
      // An unreadable record, or none with an unreadable listing, confirms nothing: the hold stays
      // until a later listing settles TAKU's conversation.
      if (typeof mainThread === 'string') {
        startupPrimary.current = null;
        followMainThread(threads, mainThread, revision);
        settleProvisionalPrimary(true);
      } else if (mainThread === null && adoptUnrecordedPrimary(threads, () => { if (mounted.current) void load(); })) settleProvisionalPrimary(true);
    }
    return {threads, mainThread};
  }, [adoptUnrecordedPrimary, followMainThread, settleProvisionalPrimary]);

  /** Reads the conversation list again; stable, so a view may call it from an effect. */
  const refreshThreads = useCallback(() => { void loadThreads(); }, [loadThreads]);

  /** The archived Tasks, read when the sidebar opens and after each change of theirs; the last ones read stay when a read fails. */
  const [archived, setArchived] = useState<ThreadSummary[]>([]);
  const archivedRead = useRef(0);
  const loadArchived = useCallback(async () => {
    const ticket = ++archivedRead.current;
    const listed = await callAgent('manageAssistant', {operation: 'threads/list', archived: true}).then(projectThreads).catch(() => null);
    if (listed && mounted.current && archivedRead.current === ticket) setArchived(prev => sameThreads(prev, listed) ? prev : listed);
  }, []);
  const readTaskLists = useCallback(() => { refreshThreads(); void loadArchived(); }, [refreshThreads, loadArchived]);

  /**
   * The open conversation is read once the user has it on screen with no turn running: on opening
   * it, and again each time a reply finishes while they watch. The broker keeps the mark
   * (`markThreadRead`), so the sidebar's unread dot and an agent's `threads/list` agree.
   */
  const readMark = useRef('');
  const readThread = session && session.id === selected && session.ready && !session.running ? selected : '';
  const readTurn = session?.turnIds.at(-1) ?? '';
  useEffect(() => {
    if (!visible || !readThread) return;
    const key = `${readThread}/${readTurn}`;
    if (readMark.current === key) return;
    readMark.current = key;
    setThreads(rows => rows?.some(row => row.id === readThread && row.unread)
      ? rows.map(row => row.id === readThread ? {...row, unread: false} : row) : rows);
    void callAgent('markThreadRead', {threadId: readThread}).catch(() => { if (readMark.current === key) readMark.current = ''; });
  }, [visible, readThread, readTurn]);

  const hide = useCallback(() => {
    const saved = draftReady.current ? composer(selectedRef.current).flush() : Promise.resolve();
    void saved.catch(() => {}).then(() => closeAgent()).catch(e => {
      if (mounted.current) setError(messageRef.current(e));
    });
  }, [composer]);

  // Native reads this when the chat stops: a running turn goes to the island (BUG-0027).
  // The chat's own message row exists from the tap, so leaving right after Send still hands off.
  const candidate = handoffCandidate(threadOf(selected), session, pendingSubmission?.threadId ?? null, optimisticSubmissions);
  const handoffThread = candidate?.threadId ?? '', handoffTurn = candidate?.turnId ?? '', handoffTask = candidate?.taskId ?? '';
  const handoffKnown = candidate?.knownTurnIds ? JSON.stringify(candidate.knownTurnIds) : '';
  const handoffSending = sendInFlight(selected, optimisticSubmissions);
  useEffect(() => {
    setHandoffCandidate({threadId: handoffThread, turnId: handoffTurn, taskId: handoffTask, knownTurnIds: handoffKnown, sending: handoffSending});
  }, [handoffThread, handoffTurn, handoffTask, handoffKnown, handoffSending]);
  useEffect(() => () => setHandoffCandidate({threadId: '', turnId: '', taskId: '', knownTurnIds: '', sending: false}), []);

  useEffect(() => {
    const back = BackHandler.addEventListener('hardwareBackPress', () => { hide(); return true; });
    return () => back.remove();
  }, [hide]);

  useEffect(() => {
    mounted.current = true;
    let appActive = AppState.currentState === 'active', conversationStarted = false;
    const updateVisibility = () => setVisible(appActive && conversationStarted);
    const listener = AppState.addEventListener('change', state => { appActive = state === 'active'; updateVisibility(); });
    const visibility = watchConversationVisible(started => { conversationStarted = started; updateVisibility(); });
    const openListener = onOpenThread((id, target, problem) => {
      ++navigationRevision.current;
      for (const listener of externalOpenListeners) listener();
      setExternalOpens(count => count + 1);
      if (problem) {
        pendingOpen.current = null;
        launchFailure.current = problem;
        setError(messageRef.current(problem));
        return;
      }
      launchFailure.current = null;
      // The route names the conversation to open: nothing waits for a listing to confirm it.
      settleProvisionalPrimary(false);
      // Its Panel is attached as it opens, so what the running action still does to its own conversation leaves it alone.
      const open = () => {
        assignPanelTarget(target);
        void select(id).catch(e => { if (mounted.current && selectedRef.current === id) setError(messageRef.current(e)); });
      };
      if (actionRunning.current) pendingOpen.current = {id, target, open};
      else open();
    });
    const initialGeneration = generation.current;
    followedRoute.current = conversationRoute();
    void (async () => {
      try {
        // Which conversation is TAKU is learned first, whatever the user opens meanwhile.
        const localPrimary = await inGuardOrder(async () => {
          const [storedPrimary, storedSelected, storedGuarded] = await Promise.all([
            AsyncStorage.getItem(PRIMARY_THREAD), AsyncStorage.getItem(SELECTED), AsyncStorage.getItem(GUARDED_PRIMARY),
          ]);
          if (!mounted.current) return;
          // An attempt an earlier screen began can still be refused: its guard is not a record.
          const {guard} = newTasks;
          const recordedPrimary = guard?.key === PRIMARY_THREAD ? guard.previous : storedPrimary;
          const guarded = guard?.key === GUARDED_PRIMARY ? guard.previous : storedGuarded;
          // null: never recorded (an upgrade). '': TAKU was started afresh and has no thread yet.
          const local = recordedPrimary === NO_PRIMARY_THREAD ? '' : recordedPrimary;
          if (local && guarded === local) newTasks.unnamed = true;
          if (local) showPrimaryThread(local);
          // A task opened before a restart can itself be the last selection.
          const legacySelected = guard ? guard.legacySelected : newTasks.unnamed ? null : storedSelected;
          startupPrimary.current = {local, legacySelected, revision: primaryRevision.current};
          return local;
        });
        const target = await launchPanelTarget();
        if (!mounted.current) return;
        if (generation.current !== initialGeneration) { refreshThreads(); return; }
        assignPanelTarget(target);
        const explicitRoute = panelTarget.current?.originThreadId || launchThreadId();
        // The assistant's record (shared with Home and the side key) wins. It comes with the
        // conversation list, which can take long while a task runs, so a route or this app's own
        // copy opens at once and the listing settles TAKU's conversation meanwhile ([loadThreads]).
        const opening = explicitRoute || localPrimary || '';
        // Opened on this app's own copy, or on the empty conversation while it has none: sends, Home
        // drafts and plugins there wait until the latest listing settles TAKU's conversation, which
        // opens the conversation TAKU now is if it moved, left the list or was set since.
        if (!explicitRoute) holdUnconfirmedPrimary(opening);
        const listing = loadThreads();
        if (opening) {
          await restoreConversation({
            preferred: opening,
            list: async () => (await listing).threads ?? [],
            select,
            isCurrent: () => mounted.current && generation.current === initialGeneration,
            onListError: () => { /* The history index owns its separate error state. */ },
          });
          return;
        }
        // Nothing to open before the listing: TAKU's conversation as it settled, or the empty one.
        await listing;
        if (!mounted.current || generation.current !== initialGeneration) return;
        await select(primaryThreadRef.current);
      } catch (problem) {
        if (mounted.current && generation.current === initialGeneration) {
          setError(messageRef.current(problem));
          launchFailure.current = problem;
          setLoading(false); setRestoring(false);
        }
      }
    })();
    return () => {
      mounted.current = false;
      draftRestore.current?.read.cancel();
      // This is a request-generation counter, not a rendered node reference.
      // eslint-disable-next-line react-hooks/exhaustive-deps
      ++generation.current;
      listener.remove(); visibility.remove(); openListener.remove();
    };
    // Locale changes do not recreate the session or discard a draft.
  }, [assignPanelTarget, externalOpenListeners, holdUnconfirmedPrimary, loadThreads, refreshThreads, select, settleProvisionalPrimary, showPrimaryThread]);

  useEffect(() => {
    if (!threadOf(selected) || !visible) return;
    let cancelled = false, retry: ReturnType<typeof setTimeout> | undefined;
    let subscription: {remove(): void} | undefined, failures = 0;
    const ticket = generation.current;
    const isCurrent = () => !cancelled && mounted.current && generation.current === ticket;
    const reconnect = () => {
      subscription?.remove(); subscription = undefined;
      streamRef.current.healthy = false;
      streamRef.current.failed = failures >= 3 && Boolean(streamRef.current.state.brokerEpoch);
      if (streamRef.current.failed) setReadError(messageRef.current(new AgentGatewayError('Session stream unavailable', 'RUNTIME_UNAVAILABLE')));
      if (isCurrent()) retry = setTimeout(connect, Math.min(5000, 250 * 2 ** Math.min(failures++, 4)));
    };
    const connect = () => {
      if (!isCurrent()) return;
      try {
        subscription = subscribeSession(selected, streamCursor(streamRef.current.state), batch => {
          if (!isCurrent()) return;
          const before = streamRef.current.state;
          const next = batch.requiresResync ? {...before, needsResync: true, ready: false}
            : reduceSessionBatch(before, batch.events);
          sidebandRef.current = reconcileStreamHistory(before, next, sidebandRef.current);
          streamRef.current = {state: next, healthy: next.ready && !next.needsResync && !batch.closed, failed: false};
          if (next.needsResync) { reconnect(); return; }
          if (next.ready && next.revision !== before.revision) {
            const view = retainSessionBlocks(projectSession(streamSessionRoot(next, sidebandRef.current)), sessionRef.current);
            reconcileOptimistic(view);
            sessionRef.current = view; setSession(view); setLoading(false);
          }
          if (next.ready && batch.events.length) {
            failures = 0;
            if (record(sidebandRef.current.native).ready === true) setReadError('');
          }
          if (batch.closed) reconnect();
        });
      } catch { reconnect(); }
    };
    connect();
    return () => {
      cancelled = true;
      if (retry) clearTimeout(retry);
      subscription?.remove();
      streamRef.current.healthy = false;
    };
  }, [selected, visible, refreshRevision, reconcileOptimistic]);

  useEffect(() => {
    if (!threadOf(selected) || !visible) return;
    let cancelled = false, timer: ReturnType<typeof setTimeout> | undefined;
    // afterPending: a first frame came without its runtime state, so the next read, at once, is a full one.
    let cacheFirst = true, hydrate = true, failures = 0, afterPending = false;
    const ticket = generation.current;
    const isCurrent = () => !cancelled && mounted.current && generation.current === ticket;
    const poll = async () => {
      const first = cacheFirst;
      let pending = false;
      await readCurrent({
        isCurrent,
        read: async () => {
          const readOptions = sessionReadOptions({attached: Boolean(streamRef.current.state.brokerEpoch),
            streamFailed: streamRef.current.failed, sideband: sidebandRef.current, cacheFirst,
            hydrate: hydrate || !(sessionRef.current?.historyComplete || sessionRef.current?.knownEmpty),
            ready: sessionRef.current?.ready === true, running: sessionRef.current?.running === true,
            firstFrame: firstFrameAsked.current !== ticket, afterPending});
          const streamBeforeRead = streamRef.current.state;
          const result = await callAgent('readSession', {threadId: selected, ...readOptions});
          if (record(result.thread).id !== selected) throw new AgentGatewayError('Session identity changed', 'THREAD_UNAVAILABLE');
          return {result, streamBeforeRead};
        },
        accept: ({result, streamBeforeRead}) => {
          cacheFirst = false;
          failures = 0;
          // A first frame is asked for once per selection: a pending one is followed by one full read,
          // never another first frame, even after leaving the app and coming back.
          pending = result.nativeStatus === NATIVE_PENDING;
          firstFrameAsked.current = ticket;
          afterPending = pending;
          // A status-only response never replaces history, even if the pipe closed in flight.
          const previous = sidebandRef.current;
          const merged = result.statusOnly === true ? {...previous, task: result.task, request: result.request, runtime: result.runtime, ...result, thread: previous.thread} : result;
          // Only the read that brought it says the runtime state is still pending.
          if (!pending) delete merged.nativeStatus;
          sidebandRef.current = merged;
          taskRef.current = record(result.task);
          const stream = streamRef.current;
          // A full read that began before a broker restart cannot reintroduce the old
          // generation's completeness proof after the new empty snapshot arrived.
          sidebandRef.current = reconcileStreamHistory(streamBeforeRead, stream.state, sidebandRef.current);
          const root = sessionRootForDisplay(stream.state, sidebandRef.current);
          const next = retainSessionBlocks(projectSession(root), sessionRef.current);
          reconcileOptimistic(next);
          hydrate = !(next.historyComplete || next.knownEmpty);
          sessionRef.current = next;
          setSession(next);
          if (next.ready) setSelectionError('');
          // A pending first frame is not a runtime failure: its full read follows at once.
          setReadError(pending || next.ready && !stream.failed ? '' : messageRef.current(new AgentGatewayError('Runtime unavailable', 'RUNTIME_UNAVAILABLE')));
          retryDraftRestore();
        },
        reject: problem => { ++failures; afterPending = false; setReadError(messageRef.current(problem)); },
        settled: () => { setLoading(false); setFirstReadSettled(true); },
      });
      if (isCurrent()) timer = setTimeout(poll, failures ? Math.min(15000, 2500 * failures)
        : pending || first && !cacheFirst && hydrate && sessionRef.current?.ready ? 0 : sessionRef.current?.running ? 1000 : 3500);
    };
    void poll();
    return () => { cancelled = true; if (timer) clearTimeout(timer); };
  }, [selected, visible, refreshRevision, reconcileOptimistic, retryDraftRestore, setFirstReadSettled]);

  // Back in the app, a draft that could not be restored is tried again, and one that was may have been
  // sent, settled or changed by Home or an agent meanwhile. A running action reconciles its own.
  useEffect(() => {
    if (!visible) return;
    if (!draftReady.current) { retryDraftRestore(); return; }
    if (actionRunning.current) return;
    const ticket = generation.current, slot = composer(selectedRef.current);
    void slot.reconcile().then(result => { if (generation.current === ticket) showReconciled(slot, result); }, () => {});
  }, [composer, visible, retryDraftRestore, showReconciled]);

  useEffect(() => {
    if (!threadOf(selected) || !visible) return;
    let cancelled = false, timer: ReturnType<typeof setTimeout> | undefined, failures = 0;
    const ticket = generation.current;
    const isCurrent = () => !cancelled && mounted.current && generation.current === ticket;
    const poll = async () => {
      await readCurrent({
        isCurrent,
        read: async () => projectWorkspaces(await callAgent('getWorkspaces', {threadId: selected})),
        accept: screens => {
          failures = 0;
          const filtered = screens.filter(screen => screen.threadId === selected);
          setWorkspaces(prev => sameWorkspaces(prev, filtered) ? prev : (filtered.length ? filtered : EMPTY_WORKSPACES));
          setWorkspaceError('');
        },
        reject: () => {
          ++failures;
          setWorkspaces(prev => prev.length ? EMPTY_WORKSPACES : prev);
          setWorkspaceError(messageRef.current(new AgentGatewayError('Workspace unavailable', 'WORKSPACE_UNAVAILABLE')));
        },
      });
      // One catalog read at a time. Chat/history latency cannot delay the five-second preview lease.
      if (isCurrent()) timer = setTimeout(poll, failures ? Math.min(15000, 2500 * failures) : 1000);
    };
    void poll();
    return () => { cancelled = true; if (timer) clearTimeout(timer); };
  }, [selected, visible, refreshRevision]);

  /** Resolves true once [operation] completed; false when another action held it off or it threw. */
  const run = useCallback(async (operation: () => Promise<void>): Promise<boolean> => {
    if (actionRunning.current) return false;
    actionRunning.current = true; setBusy(true);
    setError('');
    try { await operation(); return true; }
    catch (e) {
      if (!mounted.current) return false;
      // A draft that could not be restored is the restore's own error, which its retry clears.
      if (e instanceof AgentGatewayError && e.code === 'DRAFT_RESTORE_UNAVAILABLE') setDraftError(message(e));
      else setError(message(e));
      if (e instanceof AgentGatewayError && ['TURN_STARTED', 'THREAD_BUSY', 'THREAD_QUEUED'].includes(e.code)) setRefreshRevision(v => v + 1);
      return false;
    }
    finally {
      // Still part of the action: the page a Live binding leaves takes no edit or send meanwhile.
      for (let follow = pendingLiveThread.current; follow; follow = pendingLiveThread.current) {
        pendingLiveThread.current = null;
        await follow();
      }
      actionRunning.current = false;
      if (mounted.current) {
        setBusy(false);
        const next = pendingOpen.current?.open;
        pendingOpen.current = null;
        next?.();
      }
    }
  }, [message]);

  /**
   * Draft actions need the restored draft. Without it they stop before run(), which clears the
   * error: a failed restore keeps its message instead of vanishing while nothing happens, which
   * also uncovered the older error under it (BUG-0058).
   */
  const draftBlocked = useCallback(() => {
    if (draftReady.current) return false;
    if (draftFailed.current && mounted.current) setDraftError(messageRef.current(new AgentGatewayError('Draft restore failed', 'DRAFT_RESTORE_UNAVAILABLE')));
    return true;
  }, []);

  /** The one guard of a new message and of an unconfirmed one retried or released ([deliveryHeld]). */
  const deliveryHeldNow = useCallback(() => deliveryHeld(selectedRef.current, unconfirmedPrimary.current, sessionRef.current, firstReadSettledRef.current), []);

  /**
   * The one guard of what goes with the next message (attachments, plugins, a quote): it is kept in
   * the saved draft, which takes none while it belongs to a message whose delivery is not confirmed.
   * Asked before anything opens or changes, and says why not.
   */
  const canChangeExtras = useCallback(() => {
    if (draftBlocked() || actionRunning.current) return false;
    if (!composer(selectedRef.current).request) return true;
    if (mounted.current) setError(messageRef.current(new AgentGatewayError('The draft belongs to an unconfirmed message', 'PENDING_DIFFERENT')));
    return false;
  }, [composer, draftBlocked]);

  const changeAttachments = useCallback((operation: (draft: ComposerSnapshot) => Promise<ComposerSnapshot | null>) => !canChangeExtras() ? Promise.resolve() : run(async () => {
    const id = selectedRef.current, ticket = generation.current, slot = composer(id);
    try { await slot.mutate(operation); }
    catch (problem) {
      if (isDraftRevisionConflict(problem)) await slot.restore();
      throw problem;
    } finally {
      if (generation.current === ticket) showSlot(slot);
    }
  }), [canChangeExtras, composer, run, showSlot]);

  const pickAttachment = useCallback(async (kind: ComposerPickerKind) => {
    let refused = '';
    await changeAttachments(async snapshot => {
      const result = await pickComposerAttachment(kind, snapshot.threadId, snapshot.revision);
      if (result === null) return null;
      if (!result.ok) throw new AgentGatewayError(result.message || result.code, result.code);
      refused = result.partial ?? '';
      return parseComposerSnapshot(result.result, snapshot.threadId);
    });
    // Some of a multiple selection was attached; say why the rest was not.
    if (refused && mounted.current) setError(messageRef.current(new AgentGatewayError(refused, refused)));
  }, [changeAttachments]);

  useEffect(() => {
    // The picker outlived the screen that opened it; show the draft the selection went into.
    const subscription = onComposerAttachment(threadId => {
      if (threadId !== selectedRef.current || !draftReady.current) return;
      const ticket = generation.current, slot = composer(threadId);
      void slot.restore().then(result => {
        if (generation.current === ticket) showReconciled(slot, result);
      }, () => {});
    });
    return () => subscription.remove();
  }, [composer, showReconciled]);

  const removeAttachment = useCallback((attachmentId: string) => changeAttachments(async ({threadId, revision}) =>
    parseComposerSnapshot(await callAgent('composer/removeAttachment', {threadId, expectedRevision: revision, attachmentId}), threadId)), [changeAttachments]);
  // Plugins picked with `@` live in the native draft beside its attachments, so an agent reads
  // and changes the same selection the chip shows.
  // A plugin chip changes while the user types: it goes through the draft's own queue, never the
  // busy action lock, so the input stays editable and keeps the keyboard (issue #52 item 2).
  /** Resolves whether the draft took the change: false when it could take none yet ([canChangeExtras]) or it failed. */
  const changePlugins = useCallback(async (operation: (draft: ComposerSnapshot) => Promise<ComposerSnapshot | null>) => {
    if (!canChangeExtras()) return false;
    const id = selectedRef.current, ticket = generation.current, slot = composer(id);
    try {
      await slot.mutate(operation);
      // A change that went through clears the failure an earlier one showed (an add refused as BUSY, then retried).
      if (mounted.current && composerChangeError.current) {
        const shown = composerChangeError.current;
        composerChangeError.current = '';
        setError(current => current === shown ? '' : current);
      }
      return true;
    } catch (problem) {
      if (isDraftRevisionConflict(problem)) await slot.restore().catch(() => {});
      if (mounted.current) { composerChangeError.current = messageRef.current(problem); setError(composerChangeError.current); }
      return false;
    } finally {
      if (generation.current === ticket) showSlot(slot);
    }
  }, [canChangeExtras, composer, showSlot]);
  /**
   * Adds a plugin and, only once the draft took it, removes the `@query` it was picked with:
   * [mention] is the whole text at that moment and without the query. Text changed since stays.
   */
  const addPlugin = useCallback(async (pluginId: string, mention?: {text: string; without: string}) => {
    const slot = composer(selectedRef.current);
    const added = await changePlugins(async ({threadId, revision}) =>
      parseComposerSnapshot(await callAgent('composer/plugin/add', {threadId, expectedRevision: revision, pluginId}), threadId));
    if (added && mention && slot.text === mention.text) {
      slot.setText(mention.without);
      showSlot(slot);
      await flushDraft(slot).catch(() => {});
    }
    return added;
  }, [changePlugins, composer, flushDraft, showSlot]);
  const removePlugin = useCallback((pluginId: string) => changePlugins(async ({threadId, revision}) =>
    parseComposerSnapshot(await callAgent('composer/plugin/remove', {threadId, expectedRevision: revision, pluginId}), threadId)), [changePlugins]);
  /**
   * Applies the outside requests waiting for the open conversation once it can take them: its draft
   * restored, no action running, and not TAKU's conversation from this app's own copy before the
   * assistant's record confirmed it. Home text is appended to what the user typed; a plugin counts
   * as applied only once the draft took it, and one plugin add runs at a time.
   */
  const applyIncoming = useCallback(() => {
    if (!mounted.current || !draftReady.current || actionRunning.current || primaryHeld(selectedRef.current, unconfirmedPrimary.current)) return;
    const queued = incoming.current;
    if (queued.drafts.length) {
      const drafts = queued.drafts;
      queued.drafts = [];
      void saveDraft(selectedRef.current, appendHomeDrafts(draftRef.current, drafts)).catch(() => {});
    }
    const plugin = queued.plugin;
    if (!plugin || addingIncomingPlugin.current) return;
    // A plugin the draft refused is tried again only in the conversation it was first added to.
    // For New task that is this one page: sent, left or opened again, the plugin does not follow.
    if (plugin.conversation === null) plugin.conversation = openConversationId();
    else if (plugin.conversation !== openConversationId()) return;
    // Queued until the message before it is settled.
    if (composer(selectedRef.current).request) return;
    addingIncomingPlugin.current = true;
    void addPlugin(plugin.id).then(added => {
      addingIncomingPlugin.current = false;
      if (incoming.current.plugin !== plugin) {
        // Another plugin arrived while this one was added: apply it now.
        if (incoming.current.plugin && mounted.current) setIncomingArrivals(count => count + 1);
      } else if (added) incoming.current.plugin = null;
    });
  }, [addPlugin, composer, openConversationId, saveDraft]);
  // A failed plugin add is tried again as the conversation, an action or the app's visibility changes.
  useEffect(applyIncoming, [applyIncoming, incomingArrivals, selected, draftAvailable, busy, heldPrimary, visible, pendingSubmission]);
  /** Ask Taku from Home: editable text for the next message, never sent by itself (issue #35). */
  const receiveDraft = useCallback((text: string) => {
    if (!text.trim()) return;
    incoming.current.drafts = [...incoming.current.drafts, text];
    setIncomingArrivals(count => count + 1);
    // A draft that could not be restored is tried again as one arrives, so the request is not stuck.
    retryDraftRestore();
  }, [retryDraftRestore]);
  /** Chat with Taku from the Plugin Market: that plugin goes with the next message. */
  const receivePlugin = useCallback((pluginId: string) => {
    incoming.current.plugin = {id: pluginId, conversation: null};
    setIncomingArrivals(count => count + 1);
  }, []);
  // A quote (long press → Quote) is draft state like a plugin chip, through the same queue.
  const setQuote = useCallback((quote: ComposerQuote) => changePlugins(async ({threadId, revision}) =>
    parseComposerSnapshot(await callAgent('composer/quote/set', {threadId, expectedRevision: revision, quote}), threadId)), [changePlugins]);
  const clearQuote = useCallback(() => changePlugins(async ({threadId, revision, quote}) => quote
    ? parseComposerSnapshot(await callAgent('composer/quote/clear', {threadId, expectedRevision: revision}), threadId) : null), [changePlugins]);

  /**
   * Until startup confirms a local thread, keep it eligible but forbid promoting a newly created
   * task if it turns out to be archived.
   */
  const protectPrimary = useCallback(async () => {
    if (newTasks.guard) return;
    const local = primaryThreadRef.current, revision = primaryRevision.current, startup = startupPrimary.current;
    if (local && startup?.revision !== revision) return;
    const key = local ? GUARDED_PRIMARY : PRIMARY_THREAD, value = local || NO_PRIMARY_THREAD;
    const previous = await AsyncStorage.getItem(key);
    if (revision !== primaryRevision.current || previous === value) return;
    newTasks.guard = {key, previous, legacySelected: startup?.legacySelected ?? null};
    try { await AsyncStorage.setItem(key, value); }
    catch (problem) { newTasks.guard = undefined; throw problem; }
  }, []);

  /**
   * Begins one attempt to create a New task thread: once this resolves, the guard is stored. Until
   * the attempt is settled no listing decides which conversation is TAKU.
   */
  const beginTaskThread = useCallback(async (): Promise<SettleTaskThread> => {
    newTasks.creating++;
    try { await inGuardOrder(protectPrimary); }
    catch (problem) { await settleTaskThread('refused'); throw problem; }
    return settleTaskThread;
  }, [protectPrimary]);

  /**
   * Creates the thread of a first message sent from [source]. TAKU claims its own, also in place of
   * one that can no longer take the message ([replaced]); a new task's never becomes TAKU's.
   */
  const createFirstThread = useCallback(async (source: string, replaced = '') => {
    const request = async () => {
      const id = string(record((await callAgent('createThread')).thread).id);
      if (!id) throw new AgentGatewayError('Missing session ID');
      return id;
    };
    let id: string;
    if (source === NEW_TASK) {
      const settle = await beginTaskThread();
      try { id = await request(); }
      catch (problem) {
        await settle(definitelyRefused(problem) ? 'refused' : 'unnamed');
        throw problem;
      }
      await settle({id});
    } else {
      id = await request();
      if (shouldClaimPrimaryThread(primaryThreadRef.current === replaced ? '' : primaryThreadRef.current, false)) persistPrimaryThread(id);
    }
    drafts.set(id, new ComposerDraft(id, true));
    firstThreads.current.set(source, {id});
    return id;
  }, [beginTaskThread, drafts, persistPrimaryThread]);

  /**
   * Moves the draft of [source], a page without a thread, at [revision] into the thread [target],
   * with what was typed after it. A refusal leaves both on the page. When the outcome is unknown, or
   * what was typed could not follow yet, the page finds them again.
   */
  const moveDraft = useCallback(async (source: string, target: string, revision: string, nav: number) => {
    const slot = composer(source), move: FirstMove = {source, sourceRevision: revision, target, handoffId: newRequestId()};
    await storeFirstMove(move);
    let moved: ComposerSnapshot | null | undefined, problem: unknown;
    try { moved = await slot.move(move); }
    catch (failure) {
      problem = failure;
      moved = definitelyRefused(failure) ? null : await slot.movedInto(move).catch(() => undefined);
    }
    if (moved === null) {
      await forgetFirstMove(move);
      throw problem;
    }
    if (moved) try {
      await continueInTarget(slot, move, moved);
      firstThreads.current.delete(source);
      return moved;
    } catch (failure) { problem = failure; }
    firstThreads.current.set(source, {id: target, move});
    // Nothing is edited or sent until the draft is found.
    if (isNavigationCurrent(nav)) await select(source, true);
    throw problem;
  }, [composer, continueInTarget, isNavigationCurrent, select]);

  /**
   * Puts a first message sent from TAKU's empty conversation or the New task page ([source]) into its
   * thread, created now or left by an attempt that failed. The delivery survives a change of destination.
   */
  const create = useCallback(async (source: string, nav: number, move: {revision: string; requestId: string}) => {
    const earlier = firstThreads.current.get(source)?.id;
    let id = earlier ?? await createFirstThread(source), draft: ComposerSnapshot;
    try { draft = await moveDraft(source, id, move.revision, nav); }
    catch (problem) {
      if (!earlier || firstThreads.current.get(source)?.move
          || !(problem instanceof AgentGatewayError) || !FIRST_THREAD_SPENT.includes(problem.code)) throw problem;
      id = await createFirstThread(source, earlier);
      draft = await moveDraft(source, id, move.revision, nav);
    }
    // Earlier attempts that never got a thread stay behind with the page they failed on.
    updateOptimistic(requests => requests.filter(request => request.requestId === move.requestId || request.threadId !== source)
      .map(request => request.requestId === move.requestId ? {...request, threadId: id} : request));
    if (isNavigationCurrent(nav)) await select(id, true);
    // Draft hydration can outlive this navigation, even when a panel reopens the very same thread.
    const superseded = !isNavigationCurrent(nav) || selectedRef.current !== id;
    if (!superseded) nameConversation(id);
    if (mounted.current) refreshThreads();
    return {id, draft, superseded};
  }, [createFirstThread, isNavigationCurrent, moveDraft, nameConversation, refreshThreads, select, updateOptimistic]);

  /** Resolves once a Task takes messages, which an archived one does only when it is verified to be back; rejects when it is not. Set where Tasks are edited. */
  const ensureRestored = useRef<(id: string) => Promise<void>>(async () => {});

  /** Hands [pending] to the gateway, or finds out what became of it. Returns only once it was accepted; [conduct] settles the draft. */
  const deliver = useCallback(async (pending: ComposerSubmission, lookupOnly = false) => {
    const id = pending.threadId, ticket = generation.current;
    const isCurrent = () => mounted.current && generation.current === ticket && selectedRef.current === id;
    const params = {threadId: id, requestId: pending.requestId};
    const submitOnce = async (): Promise<Json> => {
      try { await ensureRestored.current(id); }
      catch (failure) { return {...params, state: 'notSent', code: failure instanceof AgentGatewayError ? failure.code : 'REMOVAL_NOT_SAVED'}; }
      try {
        return await callAgent('composer/submit', {...params, ...submissionTarget(pending), revision: pending.draftRevision, attachmentIds: pending.attachmentIds,
          ...(pending.pluginIds?.length ? {pluginIds: pending.pluginIds} : {}), ...(pending.quoteId ? {quoteId: pending.quoteId} : {})});
      } catch (failure) {
        const receipt = await lookupPending(pending);
        // The gateway answered with a refusal and holds no reservation: whatever the reason
        // (busy, a stale draft or panel, an unavailable model), the request was not sent. A
        // transport failure proves nothing, since the submission may still be reserved after the
        // lookup; it stays unconfirmed, and retrying resubmits it under the same request ID.
        if (receipt.state === 'missing' && definitelyRefused(failure))
          return {...params, state: 'notSent', code: failure.code};
        return receipt;
      }
    };
    let receipt = lookupOnly ? await lookupPending(pending) : await submitOnce();
    // The gateway never reserved this composer request. Its request ID makes the submission
    // idempotent, so sending it again settles it instead of leaving it unconfirmed forever.
    if (lookupOnly && receipt.state === 'missing' && pending.attachmentIds) receipt = await submitOnce();
    if (isNotSentReceipt(pending, receipt)) {
      updateOptimistic(requests => requests.map(request => request.requestId === pending.requestId
        ? {...request, state: 'failed', nonDeliverable: true, errorKey: 'replyFailed', errorCode: undefined,
          error: messageRef.current(new AgentGatewayError('Request was not submitted', string(receipt.code)))} : request));
      throw new NotSubmitted(pending.requestId, string(receipt.code));
    }
    if (!isAcceptedReceipt(pending, receipt)) throw new AgentGatewayError('Unknown delivery', 'UNKNOWN_DELIVERY');
    if (pending.action === 'continue') {
      const continuation = string(receipt.taskId);
      if (isCurrent() && continuation && sessionRef.current?.taskFailure && sessionRef.current.taskId !== continuation) {
        sidebandRef.current = continuedSessionRoot(sidebandRef.current, continuation);
        taskRef.current = record(sidebandRef.current.task);
        const next = retainSessionBlocks(projectSession(sessionRootForDisplay(streamRef.current.state, sidebandRef.current)), sessionRef.current);
        sessionRef.current = next;
        setSession(next);
      }
      const launchId = pending.panel!.launchId;
      await consumePanelLaunch(launchId);
      continuedLaunches.current.add(launchId);
      setContinuedLaunch(launchId);
    }
    updateOptimistic(requests => requests.map(request => request.requestId === pending.requestId
      ? reconcileOptimisticSubmission(acceptOptimisticReceipt(request, receipt), sessionRef.current) : request));
  }, [updateOptimistic]);

  /**
   * Runs one [delivery] of [slot]'s message, new or retried: the only way into [ComposerDraft.beginSend]
   * and out of it again. However the delivery ends, the draft is reconciled before the action does.
   */
  const conduct = useCallback(async (slot: ComposerDraft, requestId: string, delivery: (current: Sending) => Promise<void>) => {
    const current = slot.beginSend();
    setSending(true);
    setAcceptsNext(true);
    showSlot(slot);
    let failure: {problem: unknown} | undefined, result: Reconciled = {};
    const fail = (problem: unknown) => {
      failure = {problem};
      updateOptimistic(requests => requests.map(request => request.requestId === requestId
        ? reconcileOptimisticSubmission({...request, state: 'failed', nonDeliverable: request.nonDeliverable || !current.request,
          error: message(problem), errorCode: undefined, errorKey: 'replyFailed'}, sessionRef.current) : request));
    };
    try { await delivery(current); }
    catch (problem) { fail(problem); }
    // The message may be in its thread by now.
    const {slot: draft} = current;
    if (firstThreads.current.get(draft.threadId)?.move) draft.leaveSend();
    else try {
      result = await draft.reconcile({ended: true, over: failure?.problem instanceof NotSubmitted ? failure.problem.requestId : undefined});
    } catch { /* Kept with its owner; opening the conversation or returning to it reconciles it again. */ }
    if (mounted.current) setSending(false);
    setAcceptsNext(false);
    const {settled, saveError} = result;
    if (failure && settled && isAcceptedReceipt(settled.request, settled.receipt)) {
      // The receipt came after the delivery had given up on it.
      failure = undefined;
      showReconciled(draft, {settled, saveError});
    } else {
      if (!failure && draft.request?.requestId === requestId) fail(new AgentGatewayError('Unknown delivery', 'UNKNOWN_DELIVERY'));
      if (saveError && mounted.current && selectedRef.current === draft.threadId) setDraftError(messageRef.current(saveError));
      showSlot(draft);
    }
    if (failure) throw failure.problem;
    if (mounted.current) setRefreshRevision(v => v + 1);
    void loadThreads();
  }, [loadThreads, message, setAcceptsNext, showReconciled, showSlot, updateOptimistic]);

  const submit = useCallback(async (text: string) => {
    if (launchFailure.current) throw launchFailure.current;
    if (!draftReady.current) return;
    let id = selectedRef.current;
    const slot = composer(id);
    // Text whose save failed earlier has to be the saved draft before it can be sent.
    if (slot.hasNext && !slot.request) await flushDraft(slot);
    const draft = slot.shown;
    if ((!text && !draft?.attachments.length) || text.length > 16000) return;
    const current = sessionRef.current;
    const existingPending = slot.request;
    if (existingPending && (slot.hasNext || existingPending.text !== text)) throw new AgentGatewayError('Pending message differs', 'PENDING_DIFFERENT');
    if (!existingPending && ['queued', 'running'].includes(string(taskRef.current.state)) && !current?.activeTurnId)
      throw new AgentGatewayError('Task is queued', 'QUEUED');
    if (!existingPending && !current?.activeTurnId && optimisticRef.current.some(request => request.threadId === id
      && (request.state === 'sending' || request.state === 'accepted' || request.state === 'timedOut')))
      throw new AgentGatewayError('Task is queued', 'QUEUED');
    if (!existingPending && optimisticRef.current.some(request => request.threadId === id && !request.userBlockId
      && !request.nonDeliverable && !['failed', 'stopped'].includes(request.state)))
      throw new AgentGatewayError('Previous message is awaiting its native record', 'QUEUED');
    if (panelTarget.current && isPanelLaunchConsumed(panelTarget.current.launchId) && !continuedLaunches.current.has(panelTarget.current.launchId))
      assignPanelTarget(null);
    const target = panelTarget.current;
    const continuing = !!target && !!id && target.originThreadId === id && !existingPending;
    let pending: ComposerSubmission = existingPending || {threadId: id, text, requestId: newRequestId(),
      action: continuing ? 'continue' : current?.activeTurnId ? 'steer' : 'sendMessage',
      ...(continuing && target ? {panel: {panelId: target.panelId, expectedSourceVersion: target.sourceVersion, launchId: target.launchId}} : {}),
      ...(!continuing && current?.activeTurnId ? {expectedTurnId: current.activeTurnId} : {})};
    const requestId = pending.requestId;
    // The quote the composer shows now is the one this send carries (its id is fixed after the flush).
    const draftQuote = draft?.quote;
    const sendingQuote = !existingPending && draftQuote ? {kind: draftQuote.kind, id: draftQuote.id, text: draftQuote.text, ...(draftQuote.title ? {title: draftQuote.title} : {})} : undefined;
    const optimistic = beginOptimisticSubmission(asChatSubmission(pending), current);
    if (!existingPending)
      pending = {...pending, startedAt: optimistic.startedAt, baselineBlockIds: optimistic.baselineBlockIds, baselineTurnIds: optimistic.baselineTurnIds};
    // Publish both chat rows, and empty the composer they came from, before the first storage, thread-creation or gateway await.
    updateOptimistic(requests => {
      const previous = requests.find(request => request.requestId === requestId);
      return previous ? requests.map(request => request === previous
        ? {...request, state: 'sending', startedAt: Date.now(), error: undefined, errorCode: undefined, errorKey: undefined} : request)
        : [...requests, {...optimistic, ...(sendingQuote ? {quote: sendingQuote} : {})}];
    });
    const nav = navigationRevision.current;
    await conduct(slot, requestId, async current => {
      let sentDraft: ComposerSnapshot = await slot.saveSent();
      setDraftError('');
      if (!threadOf(id)) {
        const created = await create(id, nav, {revision: sentDraft.revision, requestId});
        // The new conversation opened here must have its draft restored before anything is sent to it.
        if (!created.superseded && !draftReady.current) throw new AgentGatewayError('Draft restore failed', 'DRAFT_RESTORE_UNAVAILABLE');
        ({id, draft: sentDraft} = created);
        if (created.superseded) setAcceptsNext(false);
      }
      pending = {...pending, threadId: id};
      if (!existingPending) {
        if (sentDraft.text.trim() !== text) throw new AgentGatewayError('Draft changed before submission', 'DRAFT_REVISION_CONFLICT');
        pending.draftRevision = sentDraft.revision;
        pending.attachmentIds = sentDraft.attachments.map(item => item.id);
        pending.pluginIds = sentDraft.plugins.map(item => item.id);
        if (sentDraft.quote) pending.quoteId = sentDraft.quote.id;
        // A further edit of a Panel this screen already updated binds to the Panel's current version.
        if (pending.panel && continuedLaunches.current.has(pending.panel.launchId))
          pending.panel = {...pending.panel, expectedSourceVersion: await settledSourceVersion(pending.panel.panelId)};
      }
      const existing = await AsyncStorage.getItem(pendingKey(id));
      if (existing) {
        const stored = JSON.parse(existing) as ComposerSubmission;
        if (stored.threadId !== id || stored.text !== text || stored.requestId !== pending.requestId)
          throw new AgentGatewayError('Pending message differs', 'PENDING_DIFFERENT');
        pending = stored;
      } else {
        // Persist BEFORE crossing IPC; an interrupted UI can only retry the same request ID.
        await AsyncStorage.setItem(pendingKey(id), JSON.stringify(pending));
      }
      current.request = pending;
      showSlot(current.slot);
      await deliver(pending, Boolean(existingPending || existing));
    });
  }, [assignPanelTarget, composer, conduct, create, deliver, flushDraft, setAcceptsNext, showSlot, updateOptimistic]);

  const send = useCallback(() => draftBlocked() || deliveryHeldNow() ? Promise.resolve() : run(() => submit(draftRef.current.trim())),
    [deliveryHeldNow, draftBlocked, run, submit]);

  const retrySubmission = useCallback(() => draftBlocked() || deliveryHeldNow() ? Promise.resolve() : run(async () => {
    const slot = composer(selectedRef.current), pending = slot.request;
    if (!pending) { showSlot(slot); return; }
    updateOptimistic(requests => requests.map(request => request.requestId === pending.requestId
      ? {...request, state: 'sending', startedAt: Date.now(), error: undefined, errorCode: undefined, errorKey: undefined} : request));
    await conduct(slot, pending.requestId, () => deliver(pending, true));
  }), [composer, conduct, deliver, deliveryHeldNow, draftBlocked, run, showSlot, updateOptimistic]);

  const continueWithoutResending = useCallback(() => draftBlocked() || deliveryHeldNow() ? Promise.resolve() : run(async () => {
    const id = selectedRef.current, slot = composer(id), pending = slot.request;
    if (!pending) { showSlot(slot); return; }
    if (pending.requestId !== pendingSubmission?.requestId) throw new AgentGatewayError('Pending message changed', 'PENDING_DIFFERENT');
    if (pending.attachmentIds) {
      try { await callAgent('composer/release', {threadId: id, requestId: pending.requestId}); }
      catch (error) { if (!(error instanceof AgentGatewayError) || error.code !== 'REQUEST_UNAVAILABLE') throw error; }
    } else {
      const stored = await AsyncStorage.getItem(pendingKey(id)), archive = unconfirmedArchiveKey(id, pending.requestId);
      if (stored) await preserveAndReleaseUnconfirmed(stored, {
        readPending: () => AsyncStorage.getItem(pendingKey(id)),
        readArchive: () => AsyncStorage.getItem(archive),
        writeArchive: value => AsyncStorage.setItem(archive, value),
        removePending: () => AsyncStorage.removeItem(pendingKey(id)),
      });
    }
    showReconciled(slot, await slot.restore(pending.requestId));
  }), [composer, deliveryHeldNow, draftBlocked, pendingSubmission, run, showReconciled, showSlot]);

  const restoreFailedTask = useCallback((taskId: string) => changeAttachments(async ({threadId, revision}) => {
    if (sessionRef.current?.id !== threadId || sessionRef.current.taskFailure?.taskId !== taskId)
      throw new AgentGatewayError('Task changed', 'TASK_FAILURE_CHANGED');
    return parseComposerSnapshot(await callAgent('composer/restoreTask', {threadId, expectedRevision: revision, taskId}), threadId);
  }), [changeAttachments]);

  // Closing the card is for good: the conversation stops pointing at the failed task (composer/dismissTask).
  const dismissFailedTask = useCallback((taskId: string) => run(async () => {
    const current = sessionRef.current;
    if (!current?.id || current.taskFailure?.taskId !== taskId) throw new AgentGatewayError('Task changed', 'TASK_FAILURE_CHANGED');
    await callAgent('composer/dismissTask', {threadId: current.id, taskId});
    // A refresh during the call may already show a newer task; only the closed one is cleared.
    if (sessionRef.current?.id !== current.id || sessionRef.current.taskFailure?.taskId !== taskId) return;
    sidebandRef.current = dismissedSessionRoot(sidebandRef.current, taskId);
    taskRef.current = {};
    const next = retainSessionBlocks(projectSession(sessionRootForDisplay(streamRef.current.state, sidebandRef.current)), sessionRef.current);
    sessionRef.current = next;
    setSession(next);
  }), [run]);

  const restoreSavedDraft = useCallback((recoveryId: string) => changeAttachments(async ({threadId, revision}) =>
    parseComposerSnapshot(await callAgent('composer/restore', {threadId, expectedRevision: revision, recoveryId}), threadId)), [changeAttachments]);

  const stop = useCallback(() => run(async () => {
    const current = sessionRef.current, task = taskRef.current;
    if (current?.activeTurnId) await callAgent('interrupt', {threadId: current.id, turnId: current.activeTurnId});
    else if (task.id && ['queued', 'running'].includes(string(task.state))) await callAgent('cancelQueued', {threadId: selectedRef.current, taskId: task.id});
    else throw new AgentGatewayError('No active turn', 'NO_TURN');
    setRefreshRevision(v => v + 1);
  }), [run]);

  const refresh = useCallback(() => run(async () => {
    const ticket = generation.current;
    if (launchFailure.current) {
      try {
        const target = await launchPanelTarget(true);
        if (!mounted.current || generation.current !== ticket) return;
        assignPanelTarget(target);
        launchFailure.current = null;
        const id = target?.originThreadId || launchThreadId() || selectedRef.current;
        await select(id);
        if (pendingOpen.current?.id === id && pendingOpen.current.target?.launchId === target?.launchId) pendingOpen.current = null;
      } catch (problem) {
        launchFailure.current = problem;
        throw problem;
      }
      return;
    }
    if (!mounted.current || generation.current !== ticket) return;
    void loadThreads();
    await select(selectedRef.current);
  }), [assignPanelTarget, loadThreads, run, select]);

  /**
   * Opens the conversation the user chose, once a running action ends: that action keeps its
   * conversation until then. The native side is told at once, so that whatever arrives from outside
   * later is newer. [choice] is read again as it opens, since TAKU may get its thread meanwhile.
   */
  const openChosen = useCallback((choice: () => string, page?: string) => {
    ++navigationRevision.current;
    const chosen = choice();
    nameConversation(chosen, conversationRoute());
    const open = () => {
      const id = choice();
      if (id !== chosen) nameConversation(id);
      if (id === NEW_TASK) newTaskPage.current = page ?? `new-task/${++nextTaskPage}`;
      assignPanelTarget(null);
      launchFailure.current = null;
      void select(id).catch(e => { if (selectedRef.current === id) setError(messageRef.current(e)); });
    };
    if (actionRunning.current) pendingOpen.current = {id: chosen, target: null, open};
    else open();
  }, [assignPanelTarget, nameConversation, select]);

  /**
   * Opens the thread the Live call on this page got. A binding is automatic: only the route this chat
   * already follows can yield to it, and only while no newer call replaced its own ([isLatestCall]).
   * A running action keeps its page, so the binding waits for its end and then opens only if the page
   * and the route are still those it arrived at. What is on the page unsent goes along; a draft the
   * thread cannot take keeps the page open.
   */
  const followLiveThread = useCallback((id: string, isLatestCall: () => boolean) => {
    const source = selectedRef.current;
    if (threadOf(source) || pendingOpen.current) return;
    const page = openConversationId(), nav = navigationRevision.current, route = followedRoute.current;
    const isExpected = () => openConversationId() === page && isNavigationCurrent(nav) && isLatestCall();
    const open = () => {
      settleProvisionalPrimary(false);
      ++navigationRevision.current;
      void select(id).catch(e => { if (selectedRef.current === id) setError(messageRef.current(e)); });
    };
    const follow = () => { if (isExpected() && nameConversation(id, route)) open(); };
    pendingLiveThread.current = async () => {
      if (!isExpected()) return;
      if (!draftReady.current) { follow(); return; }
      try {
        const slot = composer(source);
        await slot.flush();
        const draft = slot.snapshot;
        if (!draft || isEmptyDraft(draft)) { follow(); return; }
        if (!isExpected() || conversationRoute() !== route) return;
        await moveDraft(source, id, draft.revision, nav);
      } catch (problem) {
        if (isNavigationCurrent(nav)) setError(messageRef.current(problem));
        return;
      }
      // Attempts that never got a thread stay behind with the page they failed on.
      updateOptimistic(requests => requests.filter(request => request.threadId !== source));
      if (!isNavigationCurrent(nav)) return;
      // A newer call took the page over during the move: it stays for that call, without the draft that left it.
      if (!isLatestCall()) { await select(source, true); return; }
      // The page is empty now, so it is left even when a newer route is about to be announced.
      nameConversation(id, route);
      open();
    };
    // On an idle page the move is an action of its own, so nothing is edited or sent during it.
    if (!actionRunning.current) void run(async () => {});
  }, [composer, isNavigationCurrent, moveDraft, nameConversation, openConversationId, run, select, settleProvisionalPrimary, updateOptimistic]);

  /** The New task page. Nothing is created for it until its first message ([create]). */
  const openNewTask = useCallback(() => openChosen(() => NEW_TASK), [openChosen]);

  /** TAKU's own thread, or the empty conversation while it has none. A Task is never promoted. */
  const selectMainChat = useCallback(() => openChosen(() => primaryThreadRef.current), [openChosen]);

  // What the user does to a Task in the sidebar shows at once and lies over the list until the broker answers.
  const [taskEdits, setTaskEdits] = useState<{edits: TaskEdits; undoable: string}>({edits: {}, undoable: ''});
  const [archiveRefusal, setArchiveRefusal] = useState<{reason: ArchiveRefusal} | null>(null);
  const [taskEditor] = useState(() => createTaskEditor({
    // A mark in the broker's own list record (ThreadActivity), which agents set the same way.
    pin: (id, pinned) => callAgent('manageAssistant', {operation: 'thread/pinToTop/set', threadId: id, pinned}),
    submit: async (id, target) => {
      const receipt = await submitRemoval(id, target, {requireIdle: target === 'archive'});
      if (!receipt.accepted) throw new AgentGatewayError('The removal was not saved', 'REMOVAL_NOT_SAVED');
      const request = {threadId: id, target, requestId: receipt.requestId};
      return {done: removalDone(request, receipt), check: () => checkRemoval(request)};
    },
    work: async id => taskWork(taskState(await callAgent('readSession', {threadId: id, statusOnly: true}), id)),
    leave: id => { if (selectedRef.current === id) selectMainChat(); },
    confirm: edits => {
      setThreads(rows => rows && editThreads(rows, edits));
      setArchived(rows => editArchived(rows, edits));
      refreshThreads();
      if (Object.values(edits).some(edit => edit.kind !== 'pin')) void loadArchived();
    },
    reread: readTaskLists,
    publish: (edits, undoable) => setTaskEdits({edits, undoable}),
    refused: reason => setArchiveRefusal({reason}),
  }));
  const shownThreads = useMemo(() => threads && editThreads(threads, taskEdits.edits), [threads, taskEdits]);
  const shownArchived = useMemo(() => editArchived(archived, taskEdits.edits), [archived, taskEdits]);
  const shownArchivedRef = useRef(shownArchived);
  shownArchivedRef.current = shownArchived;
  useEffect(() => {
    /** The list shows a Task among the others before its restore has ended, so the restore itself is asked. */
    const restoreEnded = async (id: string) => {
      const restore = taskEditor.restoring(id);
      if (!restore) return;
      let timer: ReturnType<typeof setTimeout> | undefined;
      const late = new Promise<RemovalOutcome>(resolve => { timer = setTimeout(() => resolve('pending'), RESTORE_WAIT_MS); });
      const outcome = await Promise.race([restore, late]).finally(() => clearTimeout(timer));
      if (outcome === 'reached') return;
      throw new AgentGatewayError('The conversation is not back', outcome === 'pending' ? 'RESTORE_UNCONFIRMED' : 'THREAD_UNAVAILABLE');
    };
    ensureRestored.current = async id => {
      await restoreEnded(id);
      const task = shownArchivedRef.current.find(row => row.id === id);
      if (!task) return;
      // A refusal is heard of from the restore it ends.
      taskEditor.restore(task).catch(() => {});
      await restoreEnded(id);
    };
  }, [taskEditor]);
  // An archive waits for an undo only while the user is here to undo it.
  useEffect(() => {
    if (!visible) void taskEditor.settleArchive();
  }, [visible, taskEditor]);

  /**
   * TAKU continues in a new conversation: the way out when its own thread can no longer answer
   * (a request there failed, or the runtime no longer has that thread). Nothing is removed: the
   * conversation it leaves stays in the list as a Task, and TAKU's next first message creates and
   * claims its new thread. [carry] is the request that failed there; it comes along as a draft
   * unless one is already waiting in the new conversation.
   */
  const startMainAfresh = useCallback((carry = '', taskId?: string) => {
    void run(async () => {
      const source = selectedRef.current, session = sessionRef.current;
      if (taskId !== undefined && (session?.id !== source || session.taskFailure?.taskId !== taskId))
        throw new AgentGatewayError('Task changed', 'TASK_FAILURE_CHANGED');
      // Whatever is opened from outside while this runs is newer: it opens afterwards, with its Panel.
      const nav = navigationRevision.current, route = conversationRoute();
      const restoreAttachments = session?.taskFailure?.hasAttachments && taskId !== undefined;
      const move = await findFirstMove('');
      if (move) await settleFirstMove(move, () => true);
      firstThreads.current.delete('');
      const fresh = composer('');
      await fresh.restore();
      const freshEmpty = !fresh.text.trim() && !fresh.snapshot?.attachments.length && !fresh.snapshot?.plugins.length && !fresh.snapshot?.quote;
      const freshRevision = fresh.snapshot?.revision;
      if (restoreAttachments && freshEmpty) {
        await fresh.mutate(async ({revision}) => parseComposerSnapshot(
          await callAgent('composer/restoreTask', {threadId: source, expectedRevision: revision, taskId, afresh: true}), ''));
      }
      persistPrimaryThread('');
      nameConversation('', route);
      assignPanelTarget(null);
      if (navigationRevision.current === nav) launchFailure.current = null;
      await select('');
      if (!restoreAttachments && carry.trim() && freshEmpty && selectedRef.current === '' &&
          fresh.snapshot?.revision === freshRevision && !fresh.text.trim()) await saveDraft('', carry);
      // A Panel that failed to open meanwhile still says so.
      if (launchFailure.current) throw launchFailure.current;
    });
  }, [assignPanelTarget, composer, nameConversation, persistPrimaryThread, run, saveDraft, select, settleFirstMove]);

  const onRetrySubmission = useCallback(() => { void retrySubmission(); }, [retrySubmission]);
  const onContinueWithoutResending = useCallback(() => { void continueWithoutResending(); }, [continueWithoutResending]);
  const onRestoreFailedTask = useCallback((taskId: string) => { void restoreFailedTask(taskId); }, [restoreFailedTask]);
  const onDismissFailedTask = useCallback((taskId: string) => { void dismissFailedTask(taskId); }, [dismissFailedTask]);
  const onDetachPanel = useCallback(() => {
    const target = panelTarget.current;
    if (!target) return;
    assignPanelTarget(null);
    void consumePanelLaunch(target.launchId).catch(() => {});
  }, [assignPanelTarget]);
  const onRemovePlugin = useCallback((pluginId: string) => { void removePlugin(pluginId); }, [removePlugin]);
  const onQuote = useCallback((quote: ComposerQuote) => { void setQuote(quote); }, [setQuote]);
  const onClearQuote = useCallback(() => { void clearQuote(); }, [clearQuote]);
  const onSend = useCallback(() => { void send(); }, [send]);
  const onStop = useCallback(() => { void stop(); }, [stop]);
  const onSelectThread = useCallback((id: string, page?: string) => {
    // The user chose this conversation: nothing waits for a listing to confirm it.
    settleProvisionalPrimary(false);
    openChosen(() => id, page);
  }, [openChosen, settleProvisionalPrimary]);
  const onRefresh = useCallback(() => { void refresh(); }, [refresh]);
  const onAnswer = useCallback((key: string, response: Json) => run(async () => {
    await callAgent('answer', {threadId: selectedRef.current, key, response});
    setRefreshRevision(v => v + 1);
  }), [run]);
  const onOpenWorkspace = useCallback((screen: WorkspaceView) => {
    void run(async () => {
      await callAgent('openWorkspace', {threadId: screen.threadId, screenKey: screen.screenKey, generation: screen.generation});
    });
  }, [run]);

  return {
    session, threads: shownThreads, workspaces, loading, restoring, busy,
    draftReady: draftAvailable, sending, acceptsNext, error: draftError || error || selectionError || readError, draft,
    historyError, workspaceError, visible,
    primaryThreadId, isMainChat: isMainConversation(selected, primaryThreadId),
    draftSessionId: selected, pendingSubmission, conversationKey, externalOpens, onExternalOpen,
    /** The open conversation takes no message yet, new, retried or released ([deliveryHeld]). */
    deliveryHeld: deliveryHeld(selected, heldPrimary, session, firstReadSettled),
    optimisticSubmissions: visibleOptimisticSubmissions,
    onRetrySubmission,
    onContinueWithoutResending,
    onRestoreFailedTask,
    onDismissFailedTask,
    onDraftChange: updateDraft,
    draftRevision: draftSnapshot?.revision ?? null,
    attachments: draftSnapshot?.attachments ?? EMPTY_ATTACHMENTS,
    plugins: draftSnapshot?.plugins ?? EMPTY_PLUGINS,
    quote: draftSnapshot?.quote ?? null,
    recovery: draftSnapshot?.recovery ?? EMPTY_RECOVERY,
    onRestoreSavedDraft: restoreSavedDraft,
    onPickAttachment: pickAttachment,
    onRemoveAttachment: removeAttachment,
    /** The panel the next send edits (Edit with Taku), when it belongs to the open conversation. */
    panelTarget: attachedPanel && attachedPanel.originThreadId === selected
      && (continuedLaunch === attachedPanel.launchId || !isPanelLaunchConsumed(attachedPanel.launchId)) ? attachedPanel : null,
    /** Removing the panel chip: the launch is spent, so later sends are ordinary messages. */
    onDetachPanel,
    canChangeExtras,
    onAddPlugin: addPlugin,
    onIncomingDraft: receiveDraft,
    onIncomingPlugin: receivePlugin,
    onRemovePlugin,
    onQuote,
    onClearQuote,
    onDictationDraftChange: applyDictation,
    onSend, onStop,
    onSelectThread,
    onSelectMainChat: selectMainChat,
    onStartMainAfresh: startMainAfresh,
    onNewTask: openNewTask,
    onArchiveTask: taskEditor.archive, onUndoArchive: taskEditor.undoArchive, onSettleArchive: taskEditor.settleArchive,
    undoableArchive: taskEdits.undoable, archiveRefusal,
    archivedThreads: shownArchived, onRestoreTask: taskEditor.restore,
    onDeleteTask: taskEditor.remove,
    onPinTaskToTop: taskEditor.pin,
    onBeforeTaskCall: beginTaskThread,
    onLiveThread: followLiveThread,
    onRefresh,
    onOpenHistory: readTaskLists,
    onAnswer,
    onOpenWorkspace,
    onClose: hide,
  };
}
