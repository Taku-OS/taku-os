import React, {memo, useCallback, useEffect, useLayoutEffect, useMemo, useReducer, useRef, useState, type ReactNode} from 'react';
import {ActivityIndicator, Alert, Animated, AppState, BackHandler, FlatList, Image, Keyboard, KeyboardAvoidingView, Platform, Pressable, ScrollView, StyleSheet, Text, TextInput, ToastAndroid, useWindowDimensions, View} from 'react-native';
import type {NativeScrollEvent, NativeSyntheticEvent, StyleProp, ViewStyle} from 'react-native';
import {useSafeAreaInsets} from 'react-native-safe-area-context';
import {useLocales} from 'expo-localization';
import {useRouter} from 'expo-router';
import {StatusBar} from 'expo-status-bar';
import Svg, {Defs, LinearGradient, Rect, Stop} from 'react-native-svg';
import {AssistantBubble, ComposerGlassRim, QuickStarts} from '../chat/ChatSurfaces';
import {useLiveTalk} from '../chat/useLiveTalk';
import {liveProviderTarget, liveToastForError, liveVideoErrorToast, type LiveToastInfo} from '../chat/liveVideo';
import {LiveCallScreen} from '../chat/LiveCallScreen';
import {LiveEventPrompt} from '../chat/LiveEventPrompt';
import {FLOATING_CARD_HEIGHT, LiveFloatingCard, floatingCardGlass} from '../chat/LiveFloatingCard';
import {LiveToast, type LiveToastPayload} from '../chat/LiveToast';
import {LiveCallDetailSheet, LiveCallRecordRow} from '../chat/LiveCallRecord';
import * as Haptics from 'expo-haptics';
import {containsChinese, layout} from '../theme';
import {languageFor, textFor, type Language, type TextKey} from '../i18n';
import {finishedEventCalls, projectWorkspaces, sentImageId, type Json, type LiveCallRecord, type MessagePart, type SessionView, type ThreadSummary, type WorkspaceView} from '../model/session';
import {Icon, IconButton} from './Icon';
import {createChatPresentation, type ChatMessageBlock} from '../model/chatPresentation';
import {serviceConfirm} from '../model/serviceConfirm';
import {NativeRequestsCard, PendingCard, ServiceConfirmCard} from '../chat/QuestionCards';
import {chatInk as colors, Label, StatusDot} from '../chat/ChatLabel';
import {useRowsMoved} from '../chat/useRowsMoved';
import {slideSidebarIn, slideSidebarOut} from '../chat/sidebarSlide';
import {turnError, turnErrorKey} from '../model/turnError';
import {runtimeFailureMessage, taskMessage} from '../model/taskMessage';
import {FIRST_RESPONSE_TIMEOUT_MS, type OptimisticSubmission} from '../model/optimisticChat';
import {WorkingDots} from '../chat/WorkingDots';
import {workStatusText, workStep} from '../chat/workStatus';
import {callAgent, gatewayLoad, onImeInsets, showKeyboard, type PanelTarget} from '../native/agent';
import {useChatBackdrop} from '../chat/useChatBackdrop';
import {ReplyMenu, type ReplyMenuTarget} from './ReplyMenu';
import {cardPanelActions, pinCardToPanels} from '../hooks/useGenUi';
import {cardId} from '../model/genuiStore';
import {presentationRequest} from '../model/genui';
import {QuoteChip, SentQuote} from '../chat/QuoteViews';
import {EdgeBlur} from '../native/EdgeBlur';
import {ChatIcon} from '../chat/ChatIcon';
import {chatBlur, chatColors, getChatAppearance, homeColors, chatMetrics, chatTitle, chatType, themedStyles} from '../chat/chatTheme';
import {chatText, type ChatTextKey} from '../chat/chatText';
import {FloatingControlGlass, TakuThemeProvider} from '../design-system';
import {taskOrder} from '../chat/homeModel';
import type {ArchiveRefusal} from '../hooks/taskEditor';
import {RoundButton} from '../chat/ChatOverlays';
import {LocalAppCard} from '../chat/LocalAppCard';
import {WebAppCard} from '../chat/WebAppCard';
import {NshGenUiSurface} from './NshGenUiSurface';
import {genuiGetView, type NshProjectRef} from '../model/nshGenUi';
import {useDictation, type DictationFailure} from '../chat/useDictation';
import {dictationFailureText, dictationSetupText, failureOf, insertDictation, type DictationSetup, type DraftSelection} from '../chat/dictationText';
import {useReplySpeechState, useVoiceChatFocus} from '../chat/useVoiceChatFocus';
import {stopReplySpeech} from '../native/voice';
import {openAiSetup} from '../native/aiSetup';
import {allowMicrophone} from '../native/deviceSettings';
import {DictationBar} from './DictationBar';
import {ChatSidebar, type ChatSidebarActions} from '../chat/ChatSidebar';
import {TakuBotAvatar, type TakuBotState} from '../chat/TakuBotAvatar';
import {takuBotState} from '../chat/takuBotState';
import {PanelContextChip, PanelEditPrompt, usePanelTitle} from '../chat/PanelEditing';
import {TaskStrip, taskStatusLabel} from '../chat/TaskStrip';
import {TaskExpandedCard} from '../chat/TaskExpandedCard';
import {SentImage} from '../chat/SentImage';
import {stepText} from '../chat/taskStep';
import {TaskCard, TaskDoneCard} from '../chat/TaskCard';
import {ProposalCard} from '../chat/ProposalCard';
import {EventWakeMarker} from '../chat/EventWakeMarker';
import {isMainConversation, partitionThreads, threadOf, type SettleTaskThread} from '../model/singleChat';
import {DRAWER_TASKS, STRIP_TASKS, pinnedTasks, taskCards, taskQuote, type TaskState} from '../model/taskStatus';
import {useTaskStatuses} from '../hooks/useTaskStatuses';
import {useProactiveProposals} from '../hooks/useProactiveProposals';
import {needsAnswer, proposalsFor} from '../model/proactiveEvents';
import {sheetSpace, type ImeGeometry} from '../model/sheetGeometry';
import {emptyPreview, PREVIEW_FRESH_MS, PREVIEW_LOAD_TIMEOUT_MS, PREVIEW_REFRESH_MS, previewReducer} from '../model/preview';
import {rowDemand, sameBand, visibleBand, type CardDemand, type RowBand} from '../chat/cardDemand';
import {answerAndFollow, createChatScrollState, createScrollIntent, followTicket, nextScrollIntent, distanceFromBottom, findPinnedTurn, findSentUser, knownUsers, type KnownUsers, PIN_SETTLE_MS, pinnedSpacerHeight, reduceChatScroll, sameChatScrollState, type ChatScrollEffect, type ChatScrollEvent, type ChatScrollState, type ScrollIntentEvent} from '../chat/chatScroll';
import {ATTACH_MENU_RADIUS, AttachMenu, PluginChip, PluginSuggestions, type AttachChoice} from '../chat/ComposerMenus';
import {ComposerInput} from '../chat/ComposerInput';
import {nextCaretState, sameFrame, samePoint, type CaretState, type Frame, type Point} from '../chat/renderStability';
import {ChromeIcon} from '../chat/ChromeIcon';
import {insertMentionTrigger, mentionAt, removeMention} from '../chat/pluginMention';
import type {ComposerAttachment, ComposerPlugin, ComposerQuote, ComposerRecovery} from '../hooks/composerDraft';
import type {PluginRepository} from '../plugins/contracts';
import {attachmentPreviewUri} from '../native/composerPicker';
import type {ComposerPickerKind} from '../native/composerPicker';

export interface AgentChatScreenProps {
  session: SessionView | null;
  threads: ThreadSummary[] | null;
  /** The Tasks put away, the latest used first. */
  archivedThreads: ThreadSummary[];
  workspaces: WorkspaceView[];
  /** The conversation's history is still loading. */
  loading: boolean;
  /** The saved draft is being restored (or restored again after it failed); the composer waits for it. */
  restoring?: boolean;
  busy: boolean;
  /** False until the conversation's saved draft is restored; draft actions wait for it (BUG-0058). */
  draftReady?: boolean;
  /** A message is on its way, whatever is opened meanwhile. */
  sending?: boolean;
  /** The entry takes the text of the next message although an action runs. */
  acceptsNext?: boolean;
  error?: string;
  historyError?: string;
  workspaceError?: string;
  draft: string;
  draftSessionId: string;
  draftRevision: string | null;
  attachments: readonly ComposerAttachment[];
  recovery: readonly ComposerRecovery[];
  onRestoreSavedDraft: (id: string) => void;
  onPickAttachment: (kind: ComposerPickerKind) => void;
  onRemoveAttachment: (id: string) => void;
  /** Plugins attached to the next message with `@` (Figma 1-3); the native draft owns them. */
  plugins: readonly ComposerPlugin[];
  /** Adds a plugin; the `@query` it was picked with ([mention]: the text with and without it) goes once the draft took the plugin. Resolves whether it did. */
  onAddPlugin: (pluginId: string, mention?: {text: string; without: string}) => Promise<boolean>;
  /** Whether the draft takes attachments, plugins or a quote now; if not, the user is told why. */
  canChangeExtras?: () => boolean;
  onRemovePlugin: (pluginId: string) => void;
  /** What the next message replies to (long press → Quote); the native draft owns it. */
  quote?: ComposerQuote | null;
  onQuote?: (quote: ComposerQuote) => void;
  onClearQuote?: () => void;
  /** The panel the next send edits (Edit with Taku, Figma 4-1), and removing it from the composer. */
  panelTarget?: PanelTarget | null;
  onDetachPanel?: () => void;
  /** Open with the sidebar showing (the Panels page's menu button returns here). */
  initialSidebar?: boolean;
  /** Where `@` suggestions come from; the native plugin manager (as Plugin Market) by default. */
  pluginRepository?: PluginRepository;
  conversationKey?: string;
  /** Increments whenever a conversation is opened from outside the chat (e.g. the island card). */
  externalOpens?: number;
  /** Calls [listener] as each outside open arrives, before [externalOpens] renders; returns its removal. */
  onExternalOpen?: (listener: () => void) => () => void;
  optimisticSubmissions?: readonly OptimisticSubmission[];
  pendingSubmission?: {threadId: string; text: string; requestId: string; action: 'sendMessage' | 'steer' | 'continue'} | null;
  /** The open conversation takes no message yet, new, retried or released: TAKU's conversation before it is confirmed, or its runtime state on its way. */
  deliveryHeld?: boolean;
  onRetrySubmission: () => void;
  onContinueWithoutResending: () => void;
  onRestoreFailedTask: (taskId: string) => void;
  onDismissFailedTask?: (taskId: string) => void;
  onDraftChange: (value: string) => void;
  onDictationDraftChange: (value: string, expected: {threadId: string; revision: string; text: string}) => Promise<boolean>;
  onSend: () => void;
  onStop: () => void;
  onSelectThread: (id: string, page?: string) => void;
  primaryThreadId?: string;
  isMainChat?: boolean;
  onSelectMainChat?: () => void;
  /** TAKU carries on in a new conversation, taking the given unsent request along as a draft. */
  onStartMainAfresh?: (carry?: string, taskId?: string) => void;
  /** Opens the New task page at once; its thread is created with its first message. */
  onNewTask: () => void;
  /** The Task whose archive can still be undone; '' for none. */
  undoableArchive?: string;
  /** Why an archive that waited did not happen, each time one did not. */
  archiveRefusal?: {reason: ArchiveRefusal} | null;
  onArchiveTask: ChatSidebarActions['archiveTask'];
  onUndoArchive: ChatSidebarActions['undoArchive'];
  onSettleArchive: ChatSidebarActions['settleArchive'];
  onRestoreTask: ChatSidebarActions['restoreTask'];
  onDeleteTask: ChatSidebarActions['deleteTask'];
  onPinTaskToTop: ChatSidebarActions['pinTaskToTop'];
  /** Follow a newly bound call only while the chat still owns the route. */
  onLiveThread: (id: string, isLatestCall: () => boolean) => void;
  /** Awaited before a Live call starts on the New task page, whose thread the call creates; told how the start ended. */
  onBeforeTaskCall: () => Promise<SettleTaskThread>;
  onRefresh: () => void;
  /** Resolves true once the runtime took the answer. */
  onAnswer: (key: string, response: Json) => Promise<boolean>;
  onOpenWorkspace: (workspace: WorkspaceView) => void;
  onClose: () => void;
  /** Reads the Task list and the archived Tasks again. Stable across renders. */
  onOpenHistory?: () => void;
  /** The conversation is on screen (the app is in front and its Activity started). */
  visible?: boolean;
  renderMarkdown?: (text: string, active: boolean, itemId: string) => ReactNode;
  /**
   * Generated cards render through the app; the chat only places them in order with the text.
   * `demand` is the row's share of native demand: visible on screen, preload in the bounded band
   * around it, or null once it is scrolled away.
   */
  renderCard?: (part: MessagePart, language: Language, demand: CardDemand) => ReactNode;
  /** Collapse (2-1 → 1-1): hand the conversation to the home Dynamic Island. */
  onCollapse?: () => void;
}

/** A missing fal key is fixable from the chat: the prompt opens the fal connection card (Figma 2-5). */
const voiceSetup: Record<DictationSetup, () => void> = {
  falKeyMissing: () => { openAiSetup('fal'); },
  micPermission: () => { void allowMicrophone(); },
};

function promptVoiceSetup(ct: ReturnType<typeof chatText>, reason: DictationSetup) {
  const {title, message, action} = dictationSetupText[reason];
  Alert.alert(ct(title), ct(message), [
    {text: ct('cancel'), style: 'cancel'},
    {text: ct(action), onPress: voiceSetup[reason]},
  ]);
}

function OriginalRequestPreview({text, language}: {text: string; language: Language}) {
  const [expanded, setExpanded] = useState(false), t = textFor(language);
  return <>
    <Pressable accessibilityRole="button" accessibilityState={{expanded}} accessibilityLabel={t(expanded ? 'hideOriginalRequest' : 'showOriginalRequest')}
      onPress={() => setExpanded(!expanded)} style={styles.pendingPreviewToggle}>
      <Label role="caption" numberOfLines={2} style={styles.flex}>{expanded ? t('originalRequest') : text}</Label>
      <Icon name={expanded ? 'chevron_down' : 'chevron_right'} size={16} color={colors.secondary}/>
    </Pressable>
    {expanded && <ScrollView style={styles.pendingPreviewExpanded} nestedScrollEnabled keyboardShouldPersistTaps="handled"><Label selectable role="caption">{text}</Label></ScrollView>}
  </>;
}

/** [held]: the conversation takes no message yet, so its unconfirmed one can be neither retried nor released. */
function PendingSubmissionCard({text, language, held, onRetry, onContinue}: {text: string; language: Language; held: boolean; onRetry: () => void; onContinue: () => void}) {
  const t = textFor(language);
  return <View style={styles.pendingSubmission}>
    <Label role="meta">{t('deliveryUnconfirmed')}</Label>
    <Label role="caption" style={styles.secondary}>{t('retryOriginalExplanation')}</Label>
    <OriginalRequestPreview text={text} language={language}/>
    <Pressable testID="retry-original-submission" accessibilityRole="button" accessibilityLabel={t('retryOriginalRequest')} accessibilityState={{disabled: held}}
      disabled={held} onPress={onRetry} style={[styles.pendingRetry, held && styles.sendDisabled]}>
      <Icon name="refresh" size={16} color={chatColors.icon}/><Label role="meta">{t('retryOriginalRequest')}</Label>
    </Pressable>
    <Label role="caption" style={styles.secondary}>{t('continueUnconfirmedExplanation')}</Label>
    <Pressable testID="continue-unconfirmed" accessibilityRole="button" accessibilityLabel={t('continueWithoutResending')} accessibilityState={{disabled: held}}
      disabled={held} onPress={onContinue} style={[styles.pendingRetry, held && styles.sendDisabled]}>
      <Label role="meta">{t('continueWithoutResending')}</Label>
    </Pressable>
  </View>;
}

/**
 * [afresh] is offered on TAKU's own conversation only: when a request fails there, TAKU can carry
 * on in a new conversation instead of leaving the user with a main conversation that cannot answer.
 */
function FailedTaskCard({failure, language, busy, draftReady, onRestore, onDismiss, afresh}: {failure: {taskId: string; message: string; messageCode?: string; messageNotes?: readonly string[]; prompt: string}; language: Language; busy: boolean; draftReady: boolean; onRestore: (taskId: string) => void;
  onDismiss?: (taskId: string) => void; afresh?: {label: string; hint: string; run: () => void}}) {
  const t = textFor(language);
  return <View testID="failed-task-card" style={styles.pendingSubmission}>
    <View style={styles.failedTaskHeader}>
      <Label role="meta" style={{color: colors.error, flex: 1}}>{t('taskFailed')}</Label>
      {/* Closing is for good (composer/dismissTask); the task's record stays in Task details. */}
      {onDismiss && <IconButton testID="dismiss-failed-task" name="close" label={t('dismissFailedTask')} color={chatColors.icon}
        disabled={busy} onPress={() => onDismiss(failure.taskId)}/>}
    </View>
    {!!failure.message && <Label selectable role="meta">{taskMessage(language, failure.messageCode, failure.message, failure.messageNotes)}</Label>}
    {!!failure.prompt && <OriginalRequestPreview text={failure.prompt} language={language}/>}
    <Label role="caption" style={styles.secondary}>{t(busy || draftReady ? 'restoreDraftExplanation' : 'restoreNeedsDraft')}</Label>
    <Pressable testID="restore-failed-task" accessibilityRole="button" accessibilityLabel={t('restoreFailedRequest')}
      accessibilityState={{disabled: busy || !draftReady}} disabled={busy || !draftReady} onPress={() => onRestore(failure.taskId)}
      style={[styles.pendingRetry, (busy || !draftReady) && styles.sendDisabled]}>
      <Icon name="arrow_left" size={16} color={chatColors.icon}/><Label role="meta">{t('restoreFailedRequest')}</Label>
    </Pressable>
    {afresh && <>
      <Label role="caption" style={styles.secondary}>{afresh.hint}</Label>
      <Pressable testID="continue-afresh" accessibilityRole="button" accessibilityLabel={afresh.label} accessibilityState={{disabled: busy}} disabled={busy}
        onPress={afresh.run} style={[styles.pendingRetry, busy && styles.sendDisabled]}>
        <ChatIcon name="plus" size={16} color={chatColors.icon}/><Label role="meta">{afresh.label}</Label>
      </Pressable>
    </>}
  </View>;
}

const statusKey: Record<string, TextKey> = {running: 'working', completed: 'completed', failed: 'failed', stopped: 'stopped', waiting: 'waiting', unknown: 'unknown'};

type ViewHandle = React.ComponentRef<typeof View>;

const hasBody = (block: ChatMessageBlock) => !!block.text || !!block.parts?.some(part => part.card || part.localApp || part.webApp || part.replyState);


function ChatTurnNshSurface({threadId, turnId, status, active}: {threadId: string; turnId: string; status: string; active: boolean}) {
  const [project, setProject] = useState<NshProjectRef | null>(null);
  useEffect(() => {
    if (!threadId || !turnId || turnId.startsWith('optimistic/')) return;
    let alive = true;
    const load = async () => {
      try {
        const view = await genuiGetView(`chat:${threadId}:${turnId}`);
        if (!alive) return;
        if (view.projectId && view.artifactKey && view.projectRevision > 0) {
          setProject({
            schema: 'taku.nsh-genui/1',
            presentationRef: view.presentationRef,
            projectId: view.projectId,
            projectRevision: view.projectRevision,
            artifactKey: view.artifactKey,
            ...(view.buildId ? {buildId: view.buildId} : {}),
            ...(view.params ? {params: view.params} : {}),
            fallbackText: view.fallbackText,
          });
        }
      } catch {
        // turn has no NSH GenUI binding
      }
    };
    void load();
    if (!active) return () => { alive = false; };
    const timer = setInterval(() => { void load(); }, 1500);
    return () => { alive = false; clearInterval(timer); };
  }, [active, status, threadId, turnId]);
  if (!project) return null;
  return <NshGenUiSurface project={project} surface="chat" height={420} fallbackText={project.fallbackText}/>;
}

const blockKey = (block: ChatMessageBlock) => block.id;

const HEADER_CONTROL_SIZE = 40;
const ARCHIVE_REFUSED: Record<ArchiveRefusal, ChatTextKey> = {atWork: 'archiveAtWork', unconfirmed: 'archiveUnconfirmed', failed: 'taskActionFailed'};

const MessageBody = memo(function MessageBody({block, language, maxBubbleWidth, renderMarkdown, renderCard, demand}: {block: ChatMessageBlock; language: Language; maxBubbleWidth: number; renderMarkdown?: AgentChatScreenProps['renderMarkdown']; renderCard?: AgentChatScreenProps['renderCard']; demand: CardDemand}) {
  return <View style={styles.messageParts}>
    {!renderMarkdown && !!block.text && <AssistantBubble maxWidth={maxBubbleWidth}><Label style={styles.replyText}>{block.text}</Label></AssistantBubble>}
    {block.parts.map(part => <React.Fragment key={part.id}>
      {renderMarkdown && (part.card && renderCard ? renderCard(part, language, demand) : <>
        {!!part.text && <AssistantBubble maxWidth={maxBubbleWidth}>{renderMarkdown(part.text, part.active, part.id)}</AssistantBubble>}
        {part.replyState && <Label role="meta" style={styles.secondary}>{textFor(language)(part.replyState.phase === 'interrupted' ? 'cardReplyInterrupted'
          : part.replyState.phase === 'failed' ? 'cardPresentationFailed' : 'cardUpdating')}</Label>}
      </>)}
      {part.localApp && <LocalAppCard key={part.localApp.packageName} app={part.localApp} language={language}/>}
      {part.webApp && <WebAppCard key={`${part.webApp.project}@${part.webApp.revision}`} app={part.webApp} language={language}/>}
    </React.Fragment>)}
  </View>;
});

/** What Taku is doing now: the nine-dot loader and one short line, updated step by step (BUG-0061). */
function WorkStatus({text}: {text: string}) {
  return <View testID="work-status" accessible accessibilityRole="progressbar" accessibilityLabel={text} accessibilityState={{busy: true}}
    accessibilityLiveRegion="polite" style={styles.workStatus}>
    <WorkingDots/>
    <Label role="meta" numberOfLines={1} style={[styles.secondary, styles.workStatusText]}>{text}</Label>
  </View>;
}

const Message = memo(function Message({block, sessionId, language, maxBubbleWidth, fontScale, renderMarkdown, renderCard, demand, onLongPressReply, onOpenLiveCall}: {block: ChatMessageBlock; sessionId: string; language: Language; maxBubbleWidth: number; fontScale: number; renderMarkdown?: AgentChatScreenProps['renderMarkdown']; renderCard?: AgentChatScreenProps['renderCard']; demand: CardDemand; onLongPressReply?: (block: ChatMessageBlock, body: ViewHandle) => void; onOpenLiveCall?: (record: LiveCallRecord) => void}) {
  const mine = useRef<ViewHandle>(null);
  const t = textFor(language);
  const body = useRef<ViewHandle>(null);
  const hasText = Boolean(block.text.trim());
  // Live reasoning is its own sign of work. Between its end and the first word of the reply the
  // dots return, whether or not a request is tracked for this reply.
  const waiting = block.role === 'assistant' && block.active && !['failed', 'stopped'].includes(block.status)
    && !hasBody(block) && !block.activity.length && !block.thinking?.active;
  // A restored turn/started snapshot can precede both its user item and task metadata.
  // Bound even that native-only placeholder; never fabricate a request to track it.
  const untrackedPending = waiting && block.responsePending === undefined;
  // The timeout belongs to the block it was started for; a different block starts unexpired.
  const [timedOutBlock, setTimedOutBlock] = useState<string | null>(null);
  const untrackedTimeout = timedOutBlock === block.id;
  useEffect(() => {
    if (!untrackedPending) return;
    const id = block.id;
    const timer = setTimeout(() => setTimedOutBlock(id), FIRST_RESPONSE_TIMEOUT_MS);
    return () => clearTimeout(timer);
  }, [block.id, untrackedPending]);
  if (block.liveCall) {
    return <LiveCallRecordRow record={block.liveCall} language={language} onPress={call => onOpenLiveCall?.(call)}/>;
  }
  if (block.role === 'user') {
    // A turn the event bus started has no message from the user: the stream marks what woke TAKU.
    if (block.eventWake) return <EventWakeMarker frame={block.eventWake} language={language}/>;
    // Long press opens Quote / Copy / Select over the bubble (iMessage), as on Taku's replies.
    const longPress = () => { if (mine.current) onLongPressReply?.(block, mine.current); };
    const bubble = <Pressable ref={mine} testID={`user-message-${block.id}`} style={styles.userBubble}
      disabled={!block.text || !onLongPressReply} onLongPress={longPress}
      accessibilityActions={block.text ? [{name: 'longpress', label: t('copy')}] : undefined} onAccessibilityAction={longPress}>
      {!!block.text && <Text style={[chatType.bodyLg(containsChinese(block.text)), styles.userText]}>{block.text}</Text>}
      {block.attachments.map((name, i) => {
        // A sent image shows itself (issue #131 F04); a file or plugin keeps its name.
        const image = sentImageId(name);
        return image ? <SentImage key={`${name}-${i}`} fileId={image} language={language}/>
          : <Label key={`${name}-${i}`} role="caption" style={styles.attachment}>{name === 'image' ? t('image') : name}</Label>;
      })}
      {block.requestStopped && <Label role="caption" style={styles.secondary}>{t('requestStopped')}</Label>}
    </Pressable>;
    const quoted = block.quote && <SentQuote quote={block.quote} language={language}/>;
    return <View style={styles.userWrap}>{block.reaction ? <View>
      <View style={styles.userWrapReacted}>{bubble}</View>
      <View testID={`reaction-${block.id}`} accessible accessibilityLabel={`${t('reactionLabel')} ${block.reaction}`} style={styles.reaction}>
        <Svg pointerEvents="none" style={StyleSheet.absoluteFill} width="100%" height="100%">
          <Defs><LinearGradient id="reaction-frost" x1="0%" y1="0%" x2="0%" y2="100%">
            <Stop offset="0" stopColor={chatColors.bubble} stopOpacity={0.32}/>
            <Stop offset="1" stopColor={chatColors.bubble} stopOpacity={0.12}/>
          </LinearGradient></Defs>
          <Rect width="100%" height="100%" fill="url(#reaction-frost)"/>
        </Svg>
        <View pointerEvents="none" style={styles.reactionTint}/>
        <Text allowFontScaling={false} style={styles.reactionText}>{block.reaction}</Text>
      </View>
    </View> : bubble}{quoted}</View>;
  }
  // Long press opens Copy / Select once the reply text is final (or a primary card while streaming).
  const canCopy = !!block.text && (!block.active || block.parts.some(part => part.card?.kind === 'primary'));
  const responseError = (block.responseError && taskMessage(language, block.responseErrorCode, block.responseError)) || (block.responseErrorKey ? t(block.responseErrorKey) : untrackedPending && untrackedTimeout ? t('replyTimeout') : '');
  const pending = !responseError && ((block.responsePending ?? untrackedPending) || waiting && !!block.thinking);
  const showState = !responseError && (block.status === 'failed' || block.status === 'stopped');
  // While the turn runs, one line says what Taku is doing; finished tool calls are not listed.
  const step = responseError ? null : workStep(block) ?? (pending && !hasBody(block) ? {kind: 'working' as const} : null);
  return <View style={styles.assistant}>
    {(hasBody(block) || !!responseError) && <Pressable ref={body} testID={`reply-body-${block.id}`} style={{minHeight: 26 * fontScale}}
      disabled={!canCopy || !onLongPressReply} onLongPress={() => { if (body.current) onLongPressReply?.(block, body.current); }}
      accessibilityActions={canCopy ? [{name: 'longpress', label: t('copy')}] : undefined}
      onAccessibilityAction={() => { if (body.current) onLongPressReply?.(block, body.current); }}>
      {hasBody(block) && <MessageBody block={block} language={language} maxBubbleWidth={maxBubbleWidth} renderMarkdown={renderMarkdown} renderCard={renderCard} demand={demand}/>}
      {!!responseError && <Label accessibilityLiveRegion="polite" role="meta" style={{color: colors.error}}>{responseError}</Label>}
    </Pressable>}
    {!!sessionId && !!block.turnId && (
      <ChatTurnNshSurface threadId={sessionId} turnId={block.turnId} status={block.status} active={Boolean(block.active)}/>
    )}
    {step && <WorkStatus text={workStatusText(step, key => t(key as TextKey))}/>}
    {showState && <View style={styles.stateRow}><Label role="meta" style={{color: block.status === 'failed' ? colors.error : colors.secondary}}>{t(block.status === 'stopped' ? (hasText || block.activity.length ? 'responseStopped' : 'requestStopped') : statusKey[block.status])}</Label></View>}
  </View>;
});

function WorkspacePreview({uri, language, style}: {uri: string; language: Language; style?: StyleProp<ViewStyle>}) {
  const [state, dispatch] = useReducer(previewReducer, undefined, emptyPreview);
  const [viewport, setViewport] = useState({width: 0, height: 0});
  const t = textFor(language);
  useEffect(() => {
    const tick = () => {if (AppState.currentState === 'active') dispatch({type: 'tick', now: Date.now(), uri});};
    tick();
    const timer = setInterval(tick, PREVIEW_REFRESH_MS);
    const lifecycle = AppState.addEventListener('change', status => {
      dispatch({type: 'hide'});
      if (status === 'active') tick();
    });
    return () => {clearInterval(timer); lifecycle.remove();};
  }, [uri]);
  const expiry = Math.min(
    state.visible?.loadedAt !== null && state.visible ? state.visible.loadedAt + PREVIEW_FRESH_MS : Infinity,
    state.pending ? state.pending.requestedAt + PREVIEW_LOAD_TIMEOUT_MS : Infinity,
  );
  useEffect(() => {
    if (!Number.isFinite(expiry)) return;
    const timer = setTimeout(() => {
      if (AppState.currentState === 'active') dispatch({type: 'tick', now: Date.now(), uri});
    }, Math.max(1, expiry - Date.now()));
    return () => clearTimeout(timer);
  }, [expiry, uri]);
  const frames = [state.visible, state.pending].filter(frame => frame !== null);
  const unavailable = state.failed || !uri || uri.startsWith('data:') && state.inlineConsumed && !state.visible && !state.pending;
  return <View style={[styles.preview, style]} onLayout={event => setViewport({width: event.nativeEvent.layout.width, height: event.nativeEvent.layout.height})}>
    {frames.map(frame => {
      const scale = Number.isFinite(frame.width) && Number.isFinite(frame.height) && frame.width > 0 && frame.height > 0 && viewport.width > 0 && viewport.height > 0
        ? Math.max(viewport.width / frame.width, viewport.height / frame.height) : null;
      // Each Image retains its source. Promote the loaded back buffer without reloading it.
      const imageFrame = scale !== null
        ? {position: 'absolute' as const, top: 0, left: (viewport.width - frame.width * scale) / 2,
          width: frame.width * scale, height: frame.height * scale}
        : StyleSheet.absoluteFill;
      return <Image key={frame.id} source={{uri: frame.uri}} resizeMode="contain" fadeDuration={0}
        style={[imageFrame, state.visible?.id !== frame.id && {opacity: 0}]} onLoad={event => {
          if (AppState.currentState !== 'active') return;
          const {width, height} = event.nativeEvent.source;
          dispatch({type: 'loaded', id: frame.id, now: Date.now(), width, height});
        }} onError={() => dispatch({type: 'error', id: frame.id, now: Date.now()})}/>;
    })}
    {!state.visible && <View style={styles.previewPlaceholder}>{!unavailable && <ActivityIndicator color={colors.white}/>}<Label role="meta" style={styles.previewPlaceholderText}>{t(unavailable ? 'previewUnavailable' : 'loadingPreview')}</Label></View>}
  </View>;
}

function WorkspaceCard({workspace, language, onPress}: {workspace: WorkspaceView; language: Language; onPress: () => void}) {
  const t = textFor(language), identity = `${workspace.threadId}/${workspace.screenKey}/${workspace.generation}/${workspace.previewUri}`;
  return <Pressable accessibilityRole="button" accessibilityLabel={`${t('viewScreen')}: ${workspace.title || workspace.packageName}`} onPress={onPress} style={styles.workspace}>
    <View style={styles.workspaceHeading}><StatusDot color={colors.muted}/><Label role="caption" numberOfLines={1} style={styles.workspaceTitle}>{workspace.title || workspace.packageName || t('virtualScreen')}</Label><Icon name="expand" size={16} color={colors.white}/></View>
    <WorkspacePreview key={identity} uri={workspace.previewUri} language={language}/>
  </Pressable>;
}

/** [opens] is the outside-open count when the layer was shown; a later outside open hides it. */
type Layer = {kind: 'sidebar'; opens: number; closing?: boolean};

/** A stable numeric toast id for a derived toast key (negative, so it never meets a manual toast's id). */
function toastIdOf(key: string): number {
  let hash = 0;
  for (let i = 0; i < key.length; i++) hash = (hash * 31 + key.charCodeAt(i)) | 0;
  return -1 - (hash >>> 1);
}

export function AgentChatScreen(props: AgentChatScreenProps) {
  const router = useRouter();
  const locales = useLocales(), language = languageFor(locales[0]?.languageTag), t = textFor(language), ct = chatText(language), insets = useSafeAreaInsets();
  const dimensions = useWindowDimensions();
  const [measuredHostHeight, setMeasuredHostHeight] = useState<number | null>(null);
  const nativeIme = Platform.OS === 'android' && Number(Platform.Version) >= 30;
  const [imeGeometry, setImeGeometry] = useState<ImeGeometry | null>(null);
  const [legacyKeyboardVisible, setKeyboardVisible] = useState(() => Keyboard.isVisible());
  const keyboardVisible = nativeIme ? imeGeometry?.visible === true : legacyKeyboardVisible;
  useEffect(() => {
    if (nativeIme) {
      const subscription = onImeInsets(setImeGeometry);
      return () => subscription.remove();
    }
    const show = Keyboard.addListener(Platform.OS === 'ios' ? 'keyboardWillShow' : 'keyboardDidShow', () => setKeyboardVisible(true));
    const hide = Keyboard.addListener(Platform.OS === 'ios' ? 'keyboardWillHide' : 'keyboardDidHide', () => setKeyboardVisible(false));
    const lifecycle = AppState.addEventListener('change', state => {
      if (state === 'active') setKeyboardVisible(Keyboard.isVisible());
    });
    return () => {show.remove(); hide.remove(); lifecycle.remove();};
  }, [nativeIme]);
  // An outside open (island card, Feed, Panel) shows that conversation, and dismisses any open navigation overlay.
  const externalOpens = props.externalOpens ?? 0;
  const [openedLayer, setLayer] = useState<Layer | null>(() => props.initialSidebar ? {kind: 'sidebar', opens: externalOpens} : null);
  const layer = openedLayer?.opens === externalOpens ? openedLayer : null;
  // The sidebar pushes in from the left while the conversation slides right (0 closed, 1 open).
  const [drawer] = useState(() => new Animated.Value(props.initialSidebar ? 1 : 0));
  useChatBackdrop();
  // Taku Home lists panels; opening one hands off to the desktop.
  const [inputHeight, setInputHeight] = useState(0);
  const [composerBox, setComposerBox] = useState(64);
  // Where the composer sits over the list (its stack, then the composer inside it), for its glass backdrop.
  const [stackFrame, setStackFrame] = useState<Point | null>(null);
  const [composerFrame, setComposerFrame] = useState<Frame | null>(null);
  const maxBubbleWidth = Math.max(0, dimensions.width - chatMetrics.side * 2 - chatMetrics.bubbleMinInset);
  // The draft's length when it first wrapped in the pill: the composer stays stacked until the text
  // is cleared or well shorter, since the stacked line is wider and would otherwise flip it back.
  const [stackedAt, setStackedAt] = useState<number | null>(null);
  // Android uses one complete native geometry snapshot, never KAV's asynchronously resized child.
  const space = sheetSpace(nativeIme ? imeGeometry : null, measuredHostHeight ?? dimensions.height, 0);
  // Full host height; the keyboard covers its bottom `space.bottom` dp. Absolutely placed children
  // ignore the host's padding, so the composer and the list add that overlap themselves.
  const hostHeight = space.available + space.bottom;
  const oneLineHeight = Math.max(40, 24 * dimensions.fontScale + 16) + 2;
  const wrapped = inputHeight > oneLineHeight;
  const multilineComposer = props.draft.includes('\n') || wrapped;
  // Figma 2-1: the title row sits under the status bar; the composer floats 40 dp above the screen
  // bottom (16 dp above the gesture bar). Figma 1-3: 16 dp above the keyboard.
  const headerBottom = insets.top + chatMetrics.header;
  const composerBottom = (keyboardVisible ? 16 : insets.bottom + 16) + space.bottom;
  const composerTop = hostHeight - composerBottom - composerBox;
  const scroll = useRef<FlatList<ChatMessageBlock>>(null);
  const [scrollState, setScrollState] = useState<ChatScrollState>(() => createChatScrollState());
  const scrollStateRef = useRef<ChatScrollState>(scrollState);
  const pinSettleUntil = useRef<number>(0);
  const preSendRef = useRef<KnownUsers>(knownUsers([]));
  const scrollMetrics = useRef({contentHeight: 0, viewportHeight: 0, offsetY: 0});
  // An outside open dismisses the sidebar at once; the conversation is back in place, its rows just moved.
  const {movedAt, markMoved} = useRowsMoved(!!layer, drawer);
  const [turnHeights, setTurnHeights] = useState({key: '', user: 0, assistant: 0, footer: 0});
  const input = useRef<React.ComponentRef<typeof TextInput>>(null);
  const [demandBand, setDemandBand] = useState<RowBand | null>(null);
  // RN forbids replacing these handlers on the fly, so they live for the screen's lifetime.
  const [viewability] = useState(() => ({
    viewabilityConfig: {itemVisiblePercentThreshold: 10},
    onViewableItemsChanged: ({viewableItems}: {viewableItems: readonly {index?: number | null}[]}) => {
      const next = visibleBand(viewableItems.map(item => item.index));
      setDemandBand(previous => sameBand(previous, next) ? previous : next);
    },
  }));
  // Only a finger (a drag, or the fling right after it) moves the list as the user; see nextScrollIntent.
  const scrollIntent = useRef(createScrollIntent());
  const markScroll = (event: ScrollIntentEvent) => { scrollIntent.current = nextScrollIntent(scrollIntent.current, event); };
  const positions = useRef<Record<string, {y: number; follow: boolean}>>({});
  const restoreY = useRef<number | null>(null);
  // Read at effect time (a re-pin can run before the render that binds the anchor commits).
  const pinGeometry = useRef<{blocks: readonly ChatMessageBlock[]; topPadding: number}>({blocks: [], topPadding: 0});
  // The native ScrollView's own end, not VirtualizedList.scrollToEnd: that one computes the offset from
  // JS cell metrics and the list's visible length, which are still empty right after a conversation
  // opens, so "the end" lands near the top and nothing later corrects it.
  const scrollToEnd = useCallback((animated: boolean) => {
    const native = scroll.current?.getNativeScrollRef();
    if (native) native.scrollToEnd({animated});
    else scroll.current?.scrollToEnd({animated});
  }, []);
  const applyScrollEffect = useCallback((effect: ChatScrollEffect) => {
    if (effect === 'none') return;
    scrollIntent.current = createScrollIntent();
    if (effect === 'toPinAnimated') {
      const turn = findPinnedTurn(pinGeometry.current.blocks, scrollStateRef.current.anchor);
      if (turn) {
        scroll.current?.scrollToIndex({index: turn.userIndex, viewPosition: 0, viewOffset: pinGeometry.current.topPadding, animated: true});
        return;
      }
    }
    scrollToEnd(effect !== 'toBottomInstant');
  }, [scrollToEnd]);
  const dispatchScroll = useCallback((event: ChatScrollEvent) => {
    const {state: next, effect} = reduceChatScroll(scrollStateRef.current, event);
    scrollStateRef.current = next;
    setScrollState(previous => sameChatScrollState(previous, next) ? previous : next);
    applyScrollEffect(effect);
  }, [applyScrollEffect]);
  const sessionId = props.session?.id || '';
  const resolvedPrimaryId = props.primaryThreadId ?? '';
  const isMainChat = props.isMainChat ?? isMainConversation(sessionId, resolvedPrimaryId);
  const {mainThread, taskThreads} = useMemo(() => partitionThreads(props.threads ?? [], resolvedPrimaryId), [props.threads, resolvedPrimaryId]);
  const sidebarOpen = layer?.kind === 'sidebar';
  // TAKU follows the newest Tasks' status while it is on screen; the open sidebar follows its longer
  // list, on a Task's page too, and also TAKU itself, whose Taku Bot it shows (R02: a TAKU turn
  // that ended under the open sidebar kept the working badge until the sidebar was opened again).
  // On TAKU's own page too: leaving it or coming back, its status is known before a session says it.
  const mainId = sidebarOpen ? mainThread?.id ?? '' : '';
  const followedTasks = useMemo(() => [...(mainId ? [mainId] : []),
    // The sidebar shows pinned Tasks first however old they are, so it follows those first too.
    ...(sidebarOpen ? taskOrder(taskThreads).slice(0, DRAWER_TASKS) : taskThreads.slice(0, STRIP_TASKS)).map(thread => thread.id)], [taskThreads, sidebarOpen, mainId]);
  const visible = props.visible ?? true;
  // Following starts once the open conversation has loaded, never during its restore.
  const tasks = useTaskStatuses(followedTasks, visible && (isMainChat || sidebarOpen) && !props.loading, props.session);
  // Taku Bot in the sidebar: the main conversation working, or holding a reply the user has not read.
  // Its live status, when followed, is newer than the list's: the badge leaves "working" as the turn
  // ends, and the list read that follows (below) brings its unread reply.
  const mainBotState: TakuBotState = takuBotState({isMainChat, running: isMainChat && props.session?.ready ? props.session.running : undefined,
    listed: mainThread, live: tasks.board.states[mainId]?.status});
  const pinned = useMemo(() => pinnedTasks(taskThreads, tasks.board), [taskThreads, tasks.board]);
  // A followed Task that stops working may have left an unread reply: its card needs the list's word.
  // So does TAKU followed from a Task's page, once the turn the list saw working has ended.
  const finishedTasks = followedTasks.filter(id => tasks.board.states[id]?.atWork === false
    && (id !== mainThread?.id || !isMainChat && !!mainThread.working)).join(',');
  const {onOpenHistory, onStartMainAfresh} = props;
  // TAKU may start or finish a Task during its own turn, and anything may have while the chat was
  // away or on a Task's page: read the Task list again when a TAKU turn ends, when the chat returns
  // to the screen and when the user comes back to TAKU. On those events only, never on a timer:
  // every listing is a broker control request that leaves a record on the phone.
  const mainTurnRunning = isMainChat && !!props.session?.running;
  const listedOnce = useRef(false);
  useEffect(() => {
    if (!visible || mainTurnRunning) return;
    let current = true;
    // The first listing is the controller's own, at startup. Nobody waits on the later ones, so
    // they go when the conversation leaves the gateway room.
    if (listedOnce.current) void gatewayLoad.quiet().then(() => { if (current) onOpenHistory?.(); });
    listedOnce.current = true;
    return () => { current = false; };
  }, [visible, mainTurnRunning, isMainChat, onOpenHistory, finishedTasks]);
  // Requests the cards cannot answer in place are handled on the pending-requests page.
  const openRequests = (requestKey?: string) => router.push({pathname: '/assistant-management',
    params: {section: 'requests', ...(sessionId ? {threadId: sessionId} : {}), ...(requestKey ? {requestKey} : {})}});
  const live = useLiveTalk(props.draftSessionId, props.loading, props.onSelectThread, props.onBeforeTaskCall,
    props.conversationKey, props.onLiveThread);
  // What the event bus holds for the user: read while a conversation is on screen, like the Task statuses.
  // A call keeps the conversation at work for its whole length, so what ended within it is told apart here.
  const eventCalls = useMemo(() => finishedEventCalls(props.session?.blocks ?? []), [props.session?.blocks]);
  const callTasks = live.state?.tasks ?? (live.state?.task ? [live.state.task] : []);
  const proactive = useProactiveProposals(visible && !props.loading, live.open || !!props.session?.running,
    [sessionId, eventCalls, ...callTasks.map(task => `${task.taskId}:${task.state}`)].join(' '));
  const pendingSubmission = props.pendingSubmission?.threadId === props.draftSessionId ? props.pendingSubmission : null;
  const viewKey = `${props.conversationKey ?? sessionId}/chat`;
  // Entering Panel editing follows the latest turn, so Taku's question and its suggestions show above
  // the composer even in a conversation whose reading position was restored (issue #52 item 5).
  const panelLaunch = props.panelTarget?.launchId ?? '';
  useEffect(() => {
    if (panelLaunch) positions.current[viewKey] = {y: 0, follow: true};
    const position = positions.current[viewKey];
    const browsing = !!(position && !position.follow);
    pinSettleUntil.current = 0;
    scrollIntent.current = createScrollIntent();
    dispatchScroll({type: 'reset', browsing, view: viewKey});
    restoreY.current = browsing && position ? position.y : null;
    if (browsing && position) requestAnimationFrame(() => {
      if (restoreY.current === position.y && scrollStateRef.current.mode === 'browsing') {
        scrollIntent.current = createScrollIntent();
        scroll.current?.scrollToOffset({offset: position.y, animated: false});
      }
    });
    if (panelLaunch) requestAnimationFrame(() => { if (scrollStateRef.current.mode === 'following') scrollToEnd(false); });
  }, [viewKey, panelLaunch, dispatchScroll, scrollToEnd]);
  // Opened again from outside, the conversation on screen keeps its place; an answer given before
  // no longer hands the list back to following. Taken as the open arrives, not after it renders,
  // so a receipt landing in between already finds its ticket spent.
  const {onExternalOpen} = props;
  useEffect(() => onExternalOpen?.(() => dispatchScroll({type: 'reopened'})), [onExternalOpen, dispatchScroll]);
  const activeTurnHeights = turnHeights.key === viewKey ? turnHeights : {key: viewKey, user: 0, assistant: 0, footer: 0};
  const workspaces = useMemo(() => props.workspaces.filter(w => w.threadId === sessionId), [props.workspaces, sessionId]);
  const blocks = props.session?.blocks || [];
  const [presentChat] = useState(createChatPresentation);
  const visibleBlocks = useMemo(() => presentChat(props.session?.blocks || [], props.optimisticSubmissions),
    [presentChat, props.session?.blocks, props.optimisticSubmissions]);
  // A runtime turn error stays in the conversation's state until the next turn starts, so a
  // refresh reads it again; dismissing hides that error for that turn only. A later failure,
  // even with the same text, is a new turn and shows again (BUG-0056).
  const [dismissedError, setDismissedError] = useState('');
  const taskFailure = props.session?.taskFailure;
  const latestTurnId = props.session?.turnIds.at(-1);
  const failureSummary = latestTurnId && latestTurnId === props.session?.taskTurnId
    ? runtimeFailureMessage(language, taskFailure?.messageCode) : undefined;
  const sessionError = props.session?.error || '';
  const errorKey = props.error ? '' : turnErrorKey(props.session?.id, props.session?.turnIds, sessionError);
  const error = props.error || (errorKey && errorKey === dismissedError ? '' : sessionError);
  // Refresh shares the controller's one action at a time: while one runs, it shows progress
  // instead of looking tappable and ignoring the tap.
  const refreshing = props.busy || props.loading || !!props.restoring;
  const draftReady = props.draftReady ?? true;
  // Composer controls change the saved draft: they wait for its restore, not for the history.
  const composerHeld = props.busy || !!props.restoring;
  // The latest turn's task card and banner share the broker's safe diagnostic when available.
  // Older task records still use the existing, bounded runtime error display.
  const summary = props.error || failureSummary;
  const banner = !error ? null : summary ? {summary, detail: ''} : turnError(error, language === 'zh');
  const [errorExpanded, setErrorExpanded] = useState(false);
  const [errorHeight, setErrorHeight] = useState(0);
  const [previousError, setPreviousError] = useState(error);
  // Reset before rendering a different error, without an effect-driven second commit.
  if (previousError !== error) {
    setPreviousError(error);
    setErrorExpanded(false);
  }
  // No thread is open: a new task, a fresh device, or TAKU started afresh. Its first message creates the thread.
  const newConversation = props.session?.knownEmpty || (!props.session && !props.loading && !error && !threadOf(props.draftSessionId));
  // The 2-1 greeting opens the conversation, unless it is still loading or its history is unknown.
  // Issue #32 C2: the greeting is the empty state of a new conversation, not a line above messages.
  const greeting = visibleBlocks.length === 0 && !!newConversation && !props.panelTarget;
  // The Task row and the Task cards belong to TAKU's own page only.
  const onMainPage = isMainChat && !live.fullscreen;
  const stripShown = onMainPage && pinned.length > 0;
  // A pinned Task opened in place (1-1 / 1-2): gone with the row, under the sidebar, or once it stops working.
  // It belongs to the run it was opened on: once that run ends, the same Task working again later
  // does not reopen it.
  const [expandedTask, setExpandedTask] = useState<{id: string; run: string} | null>(null);
  const [stoppingTask, setStoppingTask] = useState<string | null>(null);
  const expanded = stripShown && !layer && expandedTask ? pinned.find(item => item.thread.id === expandedTask.id
    && (item.state.runId ?? '') === expandedTask.run) ?? null : null;
  const expandedId = expanded?.thread.id ?? null;
  // Its live screen, when it drives one: the same workspace preview as the chat's screen cards.
  const [taskScreens, setTaskScreens] = useState<{threadId: string; screen: WorkspaceView | null}>({threadId: '', screen: null});
  useEffect(() => {
    if (!expandedId) return;
    let current = true;
    const read = () => void callAgent('getWorkspaces', {threadId: expandedId}).then(result => {
      if (!current) return;
      const screen = projectWorkspaces(result).find(item => item.threadId === expandedId && !!item.previewUri) ?? null;
      setTaskScreens(previous => previous.threadId === expandedId && previous.screen?.previewUri === screen?.previewUri
        && previous.screen?.generation === screen?.generation ? previous : {threadId: expandedId, screen});
    }, () => {});
    read();
    const timer = setInterval(read, 5000);
    return () => { current = false; clearInterval(timer); };
  }, [expandedId]);
  const taskScreen = expandedId && taskScreens.threadId === expandedId ? taskScreens.screen : null;
  useEffect(() => {
    if (!expandedId) return;
    const back = BackHandler.addEventListener('hardwareBackPress', () => { setExpandedTask(null); return true; });
    return () => back.remove();
  }, [expandedId]);
  /** Stop: the running turn is interrupted, a task still queued is cancelled; the board follows. */
  const stopTask = (threadId: string, state: TaskState) => {
    setStoppingTask(threadId);
    const stopped = state.turnId ? callAgent('interrupt', {threadId, turnId: state.turnId})
      : state.queuedTaskId ? callAgent('cancelQueued', {threadId, taskId: state.queuedTaskId}) : Promise.resolve();
    void stopped.then(() => setExpandedTask(null), () => {
      if (Platform.OS === 'android') ToastAndroid.show(t('failed'), ToastAndroid.SHORT);
    }).finally(() => setStoppingTask(null));
  };
  /** Ask Taku: the Task, as the composer's `task` quote, in TAKU's own draft (the strip shows only on TAKU). */
  const askAboutTask = (threadId: string, title: string, state: TaskState) => {
    const status = `${ct('inProgress')} · ${stepText(state.step, key => t(key as TextKey))}`;
    props.onQuote?.(taskQuote(threadId, title, status, state.plan));
    setExpandedTask(null);
    requestAnimationFrame(() => input.current?.focus());
  };
  const cards = onMainPage ? taskCards(taskThreads, tasks.board, {allowOnce: t('allowOnce'), decline: t('decline')}) : [];
  // Proposals show on the page of the conversation they would wake; TAKU's own page gathers them all.
  const proposals = useMemo(() => proposalsFor(proactive.board.views, {threadId: sessionId, main: isMainChat}),
    [proactive.board.views, sessionId, isMainChat]);
  // A call goes on over any page, so it carries every conversation's questions. The floating call leaves
  // the page in view, so it leaves out those the page already shows.
  const livePrompts = useMemo(() => live.open ? proposalsFor(proactive.board.views, {threadId: '', main: true})
    .filter(view => needsAnswer(view) && !(live.floating && proposals.includes(view))) : [],
  [live.open, live.floating, proactive.board.views, proposals]);
  const [livePromptHeight, setLivePromptHeight] = useState(0);
  const [livePromptId, setLivePromptId] = useState('');
  // Their times ("Starts in 12 min", a fold's end) follow the clock while any is shown.
  const [proposalClock, setProposalClock] = useState(() => Date.now());
  const showsProposals = proposals.length > 0 || livePrompts.length > 0;
  useEffect(() => {
    if (!showsProposals) return;
    const timer = setInterval(() => setProposalClock(Date.now()), 30_000);
    return () => clearInterval(timer);
  }, [showsProposals]);
  // Where the conversation starts: under the title row, and under the Task row when it shows.
  const contentTop = headerBottom + (stripShown ? chatMetrics.strip : 0);
  // The conversation starts under the banner at whatever height it has, never beneath it.
  // The floating Live call card covers the list's top; the first message starts below it.
  const listTopPadding = contentTop + (banner ? Math.max(errorHeight, 56) : 0) + (live.floating ? FLOATING_CARD_HEIGHT + 8 + (livePrompts.length > 0 ? livePromptHeight + 8 : 0) : 0);
  // Layout effects run before the passive effect that binds a sent message and before its rAF re-pin.
  useLayoutEffect(() => { pinGeometry.current = {blocks: visibleBlocks, topPadding: listTopPadding}; }, [visibleBlocks, listTopPadding]);
  const pinnedTurn = useMemo(() => findPinnedTurn(visibleBlocks, scrollState.anchor), [visibleBlocks, scrollState.anchor]);
  const pinnedSpacer = pinnedTurn
    ? pinnedSpacerHeight({
        viewportHeight: Math.max(0, composerTop - listTopPadding),
        userHeight: activeTurnHeights.user,
        assistantHeight: activeTurnHeights.assistant,
        footerHeight: activeTurnHeights.footer,
        itemGap: chatMetrics.itemGap,
      })
    : 0;
  useEffect(() => {
    if (!scrollState.pendingSend) return;
    const lastUser = findSentUser(visibleBlocks, preSendRef.current);
    if (!lastUser) return;
    pinSettleUntil.current = Date.now() + PIN_SETTLE_MS;
    dispatchScroll({type: 'anchorBound', userId: lastUser.id, turnId: lastUser.turnId});
    requestAnimationFrame(() => {
      if (scrollStateRef.current.mode === 'pinned' && !scrollIntent.current.byUser) applyScrollEffect('toPinAnimated');
    });
  }, [scrollState.pendingSend, visibleBlocks, dispatchScroll, applyScrollEffect]);
  // The Task row appearing or leaving moves the conversation by its height. While the user reads
  // history on the same page, the list moves with it so the line under their eyes stays put.
  // (Following re-applies the content end and a pinned turn re-aligns to the new top by themselves.)
  const stripLayout = useRef({viewKey, shown: stripShown});
  useEffect(() => {
    const previous = stripLayout.current;
    stripLayout.current = {viewKey, shown: stripShown};
    const position = positions.current[viewKey];
    if (previous.viewKey !== viewKey || previous.shown === stripShown || scrollStateRef.current.mode !== 'browsing' || !position || position.follow) return;
    const y = Math.max(0, position.y + (stripShown ? chatMetrics.strip : -chatMetrics.strip));
    positions.current[viewKey] = {y, follow: false};
    scrollIntent.current = createScrollIntent();
    scroll.current?.scrollToOffset({offset: y, animated: false});
  }, [stripShown, viewKey]);
  // The title row names where the user is: TAKU, or the open Task ("New task" until the runtime names it, side task 1725:5703).
  const pageTitle = isMainChat ? ct('mainChatTitle')
    : props.session?.title || props.threads?.find(thread => thread.id === props.draftSessionId)?.title || ct('newTask');
  const composerHint = ct(isMainChat ? 'messageTaku' : 'replyInTask');
  const onScroll = (event: NativeSyntheticEvent<NativeScrollEvent>) => {
    const {contentOffset, contentSize, layoutMeasurement} = event.nativeEvent;
    markMoved();
    scrollMetrics.current = {contentHeight: contentSize.height, viewportHeight: layoutMeasurement.height, offsetY: contentOffset.y};
    if (restoreY.current !== null) return;
    const dist = distanceFromBottom(contentSize.height, layoutMeasurement.height, contentOffset.y);
    dispatchScroll({type: 'scrolled', distance: dist, byUser: scrollIntent.current.byUser, spacerActive: pinnedSpacer > 0});
    if (scrollIntent.current.byUser) {
      positions.current[viewKey] = {y: contentOffset.y, follow: scrollStateRef.current.mode === 'following'};
    }
  };
  const sendAndFollow = () => {
    // Dismiss the keyboard and pin the newly sent user message to the top of the viewport.
    preSendRef.current = knownUsers(visibleBlocks);
    scrollIntent.current = createScrollIntent();
    restoreY.current = null;
    positions.current[viewKey] = {y: 0, follow: true};
    pinSettleUntil.current = Date.now() + PIN_SETTLE_MS;
    setTurnHeights(previous => {
      const base = previous.key === viewKey ? previous : {key: viewKey, user: 0, assistant: 0, footer: 0};
      return base.user === 0 && base.assistant === 0 ? base : {...base, user: 0, assistant: 0};
    });
    Keyboard.dismiss();
    dispatchScroll({type: 'sent'});
    props.onSend();
  };
  const scrollToLatest = () => {
    pinSettleUntil.current = 0;
    scrollIntent.current = createScrollIntent();
    restoreY.current = null;
    positions.current[viewKey] = {y: 0, follow: true};
    dispatchScroll({type: 'tappedToBottom'});
  };
  const browse = () => dispatchScroll({type: 'browse'});
  // The ticket is taken as the answer goes, from the latest state: what the user does until its receipt counts.
  const answer = (key: string, response: Json) => {
    void answerAndFollow(followTicket(scrollStateRef.current), () => props.onAnswer(key, response), dispatchScroll);
  };
  const collapseChat = () => { cancelDictation(); stopReading(); (props.onCollapse ?? props.onClose)(); };
  const openSidebar = () => {
    cancelDictation();
    stopReading();
    props.onOpenHistory?.();
    Keyboard.dismiss();
    setReplyMenu(null);
    setLayer({kind: 'sidebar', opens: externalOpens});
    slideSidebarIn(drawer);
  };
  const closeSidebar = useCallback(() => {
    // The drawer stays mounted during its exit. Its buttons must not accept a second tap then.
    setLayer(current => current && {...current, closing: true});
    slideSidebarOut(drawer, () => setLayer(null));
  }, [drawer, setLayer]);
  const selectMainChat = () => {
    if (props.onSelectMainChat) props.onSelectMainChat();
    else if (mainThread) props.onSelectThread(mainThread.id);
  };
  // BUG-0062: a Task opened from TAKU's own page (its card, the pinned row) leads back to TAKU from
  // its title row; one opened from the Task list, or from outside the chat (island, Feed, a Panel),
  // keeps the menu, one tap back to that list. The mark names the Task and the outside open it
  // came after, so any other way in clears it.
  const [openedFromTaku, setOpenedFromTaku] = useState<{id: string; opens: number} | null>(null);
  const selectTaskThread = (id: string, fromTaku = false) => {
    setOpenedFromTaku(fromTaku ? {id, opens: externalOpens} : null);
    props.onSelectThread(id);
  };
  const {onSelectThread} = props;
  // The chosen conversation starts loading at once and slides in with the sidebar's exit.
  const openSidebarTask = useCallback((id: string) => {
    setOpenedFromTaku(null);
    onSelectThread(id);
    closeSidebar();
  }, [setOpenedFromTaku, onSelectThread, closeSidebar]);
  // The sidebar's entry rows are memoized on these.
  const openPanels = useCallback(() => { setLayer(null); router.push('/panels'); }, [setLayer, router]);
  const openPlugins = useCallback(() => { setLayer(null); router.push('/plugin-market'); }, [setLayer, router]);
  const openConnectors = useCallback(() => { setLayer(null); router.push('/connectors'); }, [setLayer, router]);
  const backToTaku = !isMainChat && !!props.draftSessionId && openedFromTaku?.id === props.draftSessionId
    && openedFromTaku.opens === externalOpens;
  const running = props.session?.running;
  const hasDraft = !!props.draft.trim() || props.attachments.length > 0;
  // The "+" menu (1-1) belongs to the conversation it was opened in.
  const [attachMenu, setAttachMenu] = useState<string | null>(null);
  // Where the open "+" card sits, so the conversation behind it frosts (Figma GLASS) instead of reading through.
  const [attachFrame, setAttachFrameState] = useState<Frame | null>(null);
  const setAttachFrame = useCallback((frame: Frame | null) => {
    setAttachFrameState(prev => sameFrame(prev, frame) ? prev : frame);
  }, []);
  const attachOpen = attachMenu === props.draftSessionId;
  const [inputFocused, setInputFocused] = useState(false);
  const [caretAt, setCaretAt] = useState<CaretState | null>(null);
  // A mention the user dismissed with Back stays closed until its `@` changes.
  const [dismissedMention, setDismissedMention] = useState<string | null>(null);
  // Only a send in flight or a queued task holds the send button back, and a conversation whose
  // history or draft has not arrived: what it sends (a message or a steer) depends on both.
  const sendHeld = composerHeld || props.loading || !!props.session?.queued;
  // An open conversation that takes no message yet (TAKU unconfirmed, or its first read or runtime state on its way).
  const sendBlocked = sendHeld || !!props.deliveryHeld;
  const [insertedCaret, setInsertedCaret] = useState<{threadId: string; text: string; caret: number} | null>(null);
  const selection = useRef<{threadId: string; range: DraftSelection} | null>(null);
  const voiceOwner = useRef<string | null>(null);
  const setVoiceOwner = useCallback((owner: string | null) => { voiceOwner.current = owner; }, []);
  const voiceEnabled = !props.loading && !props.restoring && !layer;
  const {draftSessionId, draftRevision, draft, onDraftChange} = props;
  // A quick start opens the composer with a line the user finishes; nothing is sent for them.
  const startWith = useCallback((prompt: string) => {
    onDraftChange(prompt);
    setInsertedCaret({threadId: draftSessionId, text: prompt, caret: prompt.length});
    input.current?.focus();
  }, [onDraftChange, setInsertedCaret, draftSessionId]);
  const draftNow = useRef({threadId: draftSessionId, revision: draftRevision, text: draft});
  const latestDraftText = useRef(draft);
  useEffect(() => {
    draftNow.current = {threadId: draftSessionId, revision: draftRevision, text: draft};
    latestDraftText.current = draft;
  }, [draftSessionId, draftRevision, draft]);
  const onVoiceFailure = (reason: DictationFailure) => {
    if (reason === 'falKeyMissing' || reason === 'micPermission') { promptVoiceSetup(ct, reason); return; }
    if (Platform.OS === 'android') ToastAndroid.show(ct(dictationFailureText[reason]), ToastAndroid.SHORT);
  };
  // Native voice knows conversations by thread: one without a thread is ''.
  const voiceThread = threadOf(props.draftSessionId);
  const dictation = useDictation(voiceThread, voiceOwner, () => {
    const {threadId, revision, text} = draftNow.current;
    if (!voiceEnabled || props.busy || live.active || revision === null) return null;
    const range = selection.current?.threadId === threadId ? selection.current.range : {start: text.length, end: text.length};
    return heard => {
      const current = draftNow.current;
      if (current.threadId !== threadId) return;
      if (current.revision !== revision || current.text !== text) { onVoiceFailure('draftChanged'); return; }
      const inserted = insertDictation(text, range, heard);
      if (inserted.text.length > 16_000) { onVoiceFailure('draftFull'); return; }
      void props.onDictationDraftChange(inserted.text, {threadId, revision, text}).then(applied => {
        if (draftNow.current.threadId !== threadId) return;
        if (applied) setInsertedCaret({threadId, ...inserted});
        else onVoiceFailure('draftChanged');
      }).catch(() => onVoiceFailure('draftChanged'));
    };
  }, onVoiceFailure);
  const dictating = dictation.phase !== 'idle';
  const {cancel: cancelDictation} = dictation;
  useVoiceChatFocus(voiceThread, !layer, setVoiceOwner, cancelDictation);
  const speech = useReplySpeechState();
  const speaking = speech?.threadId === props.draftSessionId && speech.phase !== 'failed' ? speech : null;
  useEffect(() => {
    if (speech?.threadId === props.draftSessionId && speech.phase === 'failed' && Platform.OS === 'android')
      ToastAndroid.show(chatText(language)('replySpeechUnavailable'), ToastAndroid.SHORT);
  }, [speech, props.draftSessionId, language]);
  const {archiveRefusal} = props;
  useEffect(() => {
    if (archiveRefusal && Platform.OS === 'android')
      ToastAndroid.show(chatText(language)(ARCHIVE_REFUSED[archiveRefusal.reason]), ToastAndroid.SHORT);
  }, [archiveRefusal, language]);
  const stopReading = () => { if (speaking) void stopReplySpeech(speaking.threadId, speaking.replyId).catch(() => {}); };
  const voice = live.open ? live.state : null;
  const [manualToast, setManualToast] = useState<LiveToastPayload | null>(null);
  const [dismissedToastId, setDismissedToastId] = useState<string | null>(null);
  const [selectedCall, setSelectedCall] = useState<LiveCallRecord | null>(null);
  const toastSeq = useRef(0);
  /** The tap-to-fix button of a Live toast: the fal key card, the microphone permission, Taku Audio, or the assistant screenshots switch. */
  const liveToastContent = (info: LiveToastInfo, provider?: string | null): Omit<LiveToastPayload, 'id'> => {
    const target = liveProviderTarget(provider);
    const related = ['audioSettings', 'manageKey', 'addKey', 'fal'].includes(info.action ?? '');
    const prefix = target && related ? target.name + ' · ' : '';
    return {message: prefix + chatText(language)(info.key), ...liveToastFix(info, target?.key)};
  };
  const liveToastFix = (info: LiveToastInfo, key?: string): Pick<LiveToastPayload, 'actionLabel' | 'onAction'> => {
    const tChat = chatText(language);
    switch (info.action) {
      case 'fal': return {actionLabel: tChat('liveAddKey'),
        onAction: () => router.push({pathname: '/system-ai', params: {section: 'voice-keys', from: 'fal'}})};
      case 'microphone': return {actionLabel: tChat('allowMicrophone'), onAction: () => { void allowMicrophone(); }};
      case 'manageKey':
      case 'addKey': return {actionLabel: tChat(info.action === 'addKey' ? 'liveAddKey' : 'liveManageKey'),
        onAction: () => router.push({pathname: '/system-ai', params: {section: 'voice-keys', from: key ?? ''}})};
      case 'audioSettings': return {actionLabel: tChat('liveOpenAudioSettings'),
        onAction: () => router.push('/system-ai?section=live-provider')};
      case 'screenshotSettings': return {actionLabel: tChat('liveOpenScreenshotSettings'), onAction: () => router.push('/system-ai')};
      default: return {};
    }
  };
  const surfaceLiveError = (code: string | null | undefined, setup?: 'fal' | null) => {
    const info = liveToastForError(code, setup);
    if (!info) return;
    setManualToast({id: ++toastSeq.current, ...liveToastContent(info, live.state?.provider)});
  };
  // A derived toast keeps one key, and one id, for as long as its cause lasts: later snapshots of the same
  // state neither restart its timer nor bring it back once dismissed.
  const derivedToast: {key: string; payload: LiveToastPayload} | null = (() => {
    const s = live.state;
    if (!s) return null;
    const derived = (key: string, info: LiveToastInfo) => dismissedToastId === key ? null
      : {key, payload: {id: toastIdOf(key), ...liveToastContent(info, s.provider)}};
    if (s.lifecycle === 'closed' && (s.error || s.setup === 'fal')) {
      const info = liveToastForError(s.error, s.setup);
      return info ? derived(`close:${s.sessionId}`, info) : null;
    }
    const videoInfo = liveVideoErrorToast(s);
    return videoInfo ? derived(`video:${s.sessionId}:${s.video?.reason ?? ''}`, videoInfo) : null;
  })();
  const liveToast = manualToast ?? derivedToast?.payload ?? null;
  const dismissLiveToast = (id: number) => {
    if (manualToast?.id === id) setManualToast(null);
    else if (derivedToast?.payload.id === id) setDismissedToastId(derivedToast.key);
  };
  const selectVideoSource = (target: 'none' | 'screen') => {
    void live.setVideo(target).catch(err => surfaceLiveError(err?.code ?? 'VIDEO_FAILED'));
  };
  const beginLiveTalk = () => {
    void live.start().catch(err => {
      if (err?.code) surfaceLiveError(err.code);
      else onVoiceFailure(failureOf(err?.code));
    });
  };
  const caret = insertedCaret?.threadId === props.draftSessionId && insertedCaret.text === props.draft ? insertedCaret.caret : null;
  // Figma 1-2: an `@` at a word start in the focused composer opens the plugin suggestions.
  const caretNow = caretAt?.threadId === props.draftSessionId ? Math.min(caretAt.caret, props.draft.length) : props.draft.length;
  const typedMention = inputFocused && !dictating && !live.fullscreen && !composerHeld && !pendingSubmission ? mentionAt(props.draft, caretNow) : null;
  const mentionKey = typedMention ? `${props.draftSessionId}/${typedMention.start}` : null;
  const mention = typedMention && mentionKey !== dismissedMention ? typedMention : null;
  const placeCaret = (text: string, at: number) => {
    setInsertedCaret({threadId: props.draftSessionId, text, caret: at});
    setCaretAt({threadId: props.draftSessionId, caret: at});
  };
  // Picking a plugin replaces the typed `@query` with the plugin's chip (Figma 1-3), once the draft took it.
  const pickPlugin = (pluginId: string) => {
    if (!mention) return;
    const next = removeMention(props.draft, mention);
    setDismissedMention(mentionKey);
    void props.onAddPlugin(pluginId, {text: props.draft, without: next.text}).then(added => {
      if (added) placeCaret(next.text, next.caret);
      setDismissedMention(null);
    });
    // Picking keeps the user writing: the composer stays focused with its keyboard (issue #52 item 2).
    input.current?.focus();
  };
  const canChangeExtras = () => props.canChangeExtras?.() ?? true;
  const chooseAttachment = (choice: AttachChoice) => {
    setAttachMenu(null);
    if (choice !== 'plugins') { props.onPickAttachment(choice); return; }
    if (!canChangeExtras()) return;
    // Plugins types the `@` itself, so the suggestions open where the user was writing.
    const cursor = selection.current?.threadId === props.draftSessionId
      ? Math.min(selection.current.range.end, props.draft.length) : caretNow;
    const next = insertMentionTrigger(props.draft, cursor);
    props.onDraftChange(next.text);
    placeCaret(next.text, next.caret);
    setDismissedMention(null);
    input.current?.focus();
  };
  useEffect(() => {
    if (!dictating) return;
    const back = BackHandler.addEventListener('hardwareBackPress', () => { cancelDictation(); return true; });
    return () => back.remove();
  }, [dictating, cancelDictation]);
  useEffect(() => {
    if (!live.fullscreen) return;
    // Spec B 2.2: hardware Back minimizes fullscreen Live into the floating card instead of hanging up.
    const back = BackHandler.addEventListener('hardwareBackPress', () => { live.minimize(); return true; });
    return () => back.remove();
  }, [live]);
  // Back: the drawer closes itself first (TaskDrawer), then Taku Home returns to the conversation.
  useEffect(() => {
    if (!layer) return;
    // Registered once per layer, so the sidebar's own Back (leaving its search) stays on top of it.
    const back = BackHandler.addEventListener('hardwareBackPress', () => { closeSidebar(); return true; });
    return () => back.remove();
  }, [layer, closeSidebar]);
  useEffect(() => {
    if (!attachMenu && !mentionKey) return;
    const back = BackHandler.addEventListener('hardwareBackPress', () => {
      if (attachMenu) setAttachMenu(null);
      else if (mentionKey && mentionKey !== dismissedMention) setDismissedMention(mentionKey);
      else return false;
      return true;
    });
    return () => back.remove();
  }, [attachMenu, mentionKey, dismissedMention]);
  const [replyMenu, setReplyMenu] = useState<ReplyMenuTarget | null>(null);
  const sessionIdRef = useRef(sessionId);
  useEffect(() => { sessionIdRef.current = sessionId; }, [sessionId]);
  // Long press on a message, a reply (a generated card among them) or a task card: Quote / Copy / Select.
  const openItemMenu = useCallback((item: Omit<ReplyMenuTarget, 'x' | 'y' | 'width' | 'height' | 'threadId'>, view: ViewHandle) => {
    void Haptics.performAndroidHapticsAsync(Haptics.AndroidHaptics.Long_Press).catch(() => {});
    const threadId = draftNow.current.threadId;
    view.measureInWindow((x, y, width, height) => setReplyMenu({...item, threadId, x, y, width, height}));
  }, []);
  const openReplyMenu = useCallback((block: ChatMessageBlock, view: ViewHandle) => {
    if (block.role === 'user') { openItemMenu({id: block.id, text: block.text, kind: 'message'}, view); return; }
    const card = block.parts.find(part => part.card && !part.superseded)?.card;
    // Pin to Panels: a panel reply's card that is not pinned yet (cardPanelActions), offered only here.
    const currentSessionId = sessionIdRef.current;
    const id = card && currentSessionId ? cardId(currentSessionId, presentationRequest(card).key) : '';
    const pinnable = id ? cardPanelActions(id)?.pinned === false : false;
    openItemMenu({id: block.id, text: block.text, kind: card ? 'card' : 'reply', ...(pinnable ? {pinCardId: id} : {})}, view);
  }, [openItemMenu]);
  const pinToPanels = (id: string) => {
    void pinCardToPanels(id).then(() => { if (Platform.OS === 'android') ToastAndroid.show(ct('pinned'), ToastAndroid.SHORT); },
      () => { if (Platform.OS === 'android') ToastAndroid.show(ct('panelActionFailed'), ToastAndroid.SHORT); });
  };
  const openTaskMenu = (thread: {id: string; title: string}, text: string, view: ViewHandle) =>
    openItemMenu({id: thread.id, text: text || thread.title, kind: 'task', title: thread.title || ct('task')}, view);
  const quoteItem = (target: ReplyMenuTarget) => {
    // Quote ids are the item's own id in the runtime's id alphabet.
    const id = target.id.replace(/[^A-Za-z0-9_.:/@-]/g, '_').slice(0, 200) || 'item';
    props.onQuote?.({id, kind: target.kind, text: target.text, ...(target.title ? {title: target.title} : {})});
    requestAnimationFrame(() => input.current?.focus());
  };
  const closeReplyMenu = useCallback(() => setReplyMenu(null), []);
  // Figma 1-2 / 1-3: with an `@` open or a plugin attached, the composer stacks its entry row over its actions.
  const panelTarget = props.panelTarget ?? null;
  const panelTitle = usePanelTitle(panelTarget?.panelId);
  const composerExpanded = !dictating && (!!mention || props.plugins.length > 0 || !!panelTarget || !!props.quote);
  const stackedActive = stackedAt !== null && Boolean(props.draft.trim()) && (multilineComposer || props.draft.length >= stackedAt * 0.7);
  // A message that wraps stacks the composer too (Figma 1-5 1754:2606): its text full width on top,
  // the actions below, one 32 dp rounded rectangle growing upward over the conversation.
  const composerStacked = composerExpanded || (!dictating && stackedActive);
  // The composer is glass as well: the messages it covers show only blurred under it (1-5), as under
  // the "+" menu, which takes the backdrop while it is open.
  // The Live call card floats just under the title row (the Duo call card's place).
  const floatingCardTop = headerBottom + 8;
  const livePrompt = <LiveEventPrompt views={livePrompts} shownId={livePromptId} onShow={setLivePromptId} now={proposalClock} language={language}
    onConfirm={(shown, reach) => { void proactive.confirm(shown, reach); }} onDecline={shown => { void proactive.decline(shown); }} onClear={proactive.dismiss}/>;
  const composerGlass = useMemo(() => stackFrame && composerFrame ? {x: stackFrame.x + composerFrame.x, y: stackFrame.y + composerFrame.y,
    width: composerFrame.width, height: composerFrame.height, radius: !composerStacked && multilineComposer ? 24 : 32, sigma: chatBlur.glassSigma} : null,
  [stackFrame, composerFrame, composerStacked, multilineComposer]);
  const hasFloatingVoiceCard = live.floating && Boolean(voice);
  const edgeGlass = useMemo(() => {
    if (live.fullscreen) return null;
    const primary = attachOpen && attachFrame ? {...attachFrame, radius: ATTACH_MENU_RADIUS, sigma: chatBlur.glassSigma} : composerGlass;
    const floating = hasFloatingVoiceCard ? floatingCardGlass(floatingCardTop, dimensions.width, chatBlur.menuSigma) : null;
    const cards = [primary, floating].filter((card): card is NonNullable<typeof card> => card !== null);
    return cards.length ? cards : null;
  }, [live.fullscreen, attachOpen, attachFrame, composerGlass, hasFloatingVoiceCard, floatingCardTop, dimensions.width]);
  const listContentStyle = useMemo(() => [styles.messages,
    {paddingTop: listTopPadding, paddingBottom: hostHeight - composerTop + chatMetrics.itemGap}], [listTopPadding, hostHeight, composerTop]);
  const {renderMarkdown, renderCard} = props;
  const {fontScale} = dimensions;
  const rowLanguage: Language = language === 'zh' ? 'zh' : 'en';
  const renderMessageItem = useCallback(({item: block, index}: {item: ChatMessageBlock; index: number}) => {
    // Reasoning is not shown (BUG-0061); while it runs, the work status says Taku is thinking.
    const messageNode = <Message block={block} sessionId={sessionId} language={rowLanguage} maxBubbleWidth={maxBubbleWidth} fontScale={fontScale}
      renderMarkdown={renderMarkdown} renderCard={renderCard}
      demand={rowDemand(demandBand, index)} onLongPressReply={openReplyMenu} onOpenLiveCall={setSelectedCall}/>;
    if (pinnedTurn && (block.id === pinnedTurn.userId || block.id === pinnedTurn.assistantId)) {
      const roleKey = block.id === pinnedTurn.userId ? 'user' : 'assistant';
      return <View onLayout={event => {
        const h = Math.round(event.nativeEvent.layout.height);
        setTurnHeights(previous => {
          const base = previous.key === viewKey ? previous : {key: viewKey, user: 0, assistant: 0, footer: 0};
          return base[roleKey] === h ? previous : {...base, [roleKey]: h};
        });
      }}>{messageNode}</View>;
    }
    return messageNode;
  }, [demandBand, fontScale, maxBubbleWidth, openReplyMenu, pinnedTurn, renderCard, renderMarkdown, rowLanguage, sessionId, setSelectedCall, viewKey]);
  // A suggestion starts the request in the composer; the user still sends it.
  const suggestEdit = (text: string) => {
    props.onDraftChange(text);
    placeCaret(text, text.length);
    input.current?.focus();
  };
  const plusButton = <Pressable testID="composer-tools" accessibilityRole="button" accessibilityLabel={ct('attachMenu')}
    accessibilityState={{expanded: attachMenu === props.draftSessionId, disabled: composerHeld}}
    disabled={composerHeld} onPress={() => setAttachMenu(attachMenu !== props.draftSessionId && canChangeExtras() ? props.draftSessionId : null)}
    style={({pressed}) => [styles.composerAction, pressed && styles.pressed]}>
    <ChromeIcon name="plus" size={18}/>
  </Pressable>;
  const messageInput = <ComposerInput key={props.conversationKey ?? props.draftSessionId} ref={input} testID="message-input" accessibilityLabel={running ? t('addRequirement') : composerHint}
    stacked={composerStacked} availableHeight={space.available - insets.top}
    placeholder={props.plugins.length ? '' : running ? t('addRequirement') : composerHint}
    placeholderTextColor={chatColors.placeholder} value={props.draft} onChangeText={value => {
      latestDraftText.current = value;
      props.onDraftChange(value);
    }} textAlignVertical={multilineComposer || composerStacked ? 'top' : 'center'}
    selection={caret === null ? undefined : {start: caret, end: caret}}
    onSelectionChange={event => {
      const range = event.nativeEvent.selection;
      selection.current = {threadId: props.draftSessionId, range};
      setCaretAt(prev => nextCaretState(prev, props.draftSessionId, range.end, latestDraftText.current));
      if (caret !== null && range.start === caret && range.end === caret) setInsertedCaret(null);
    }}
    // Backspace at the very start of the entry removes the last attached plugin, as with a chip.
    onKeyPress={event => {
      const range = selection.current?.threadId === props.draftSessionId ? selection.current.range : null;
      const last = props.plugins.at(-1);
      if (event.nativeEvent.key === 'Backspace' && last && range?.start === 0 && range.end === 0) props.onRemovePlugin(last.id);
    }}
    editable={props.acceptsNext || !composerHeld && draftReady} onFocus={() => { setInputFocused(true); void showKeyboard().catch(() => {}); }}
    onBlur={() => setInputFocused(false)}
    onLayout={event => {
      const height = event.nativeEvent.layout.height;
      setInputHeight(height);
      const nextWraps = props.draft.includes('\n') || height > oneLineHeight;
      setStackedAt(at => {
        const active = at !== null && Boolean(props.draft.trim()) && (nextWraps || props.draft.length >= at * 0.7);
        if (active) return at;
        return nextWraps && !composerExpanded ? props.draft.length : null;
      });
    }}
    style={chatType.bodyLg(language === 'zh' || containsChinese(props.draft))} maxLength={16000}/>;
  const trailingActions = <>
    {(running || props.session?.queued) && <Pressable testID="stop-turn" accessibilityRole="button" accessibilityLabel={t(props.session?.queued ? 'cancelQueued' : 'stop')}
      accessibilityState={{disabled: props.busy}} disabled={props.busy} onPress={props.onStop}
      style={({pressed}) => [styles.composerAction, styles.stop, props.busy && styles.sendDisabled, pressed && styles.stopPressed]}><View style={styles.stopGlyph}/></Pressable>}
    {speaking && <Pressable testID="stop-reply-speech" accessibilityRole="button" accessibilityLabel={ct('replySpeechStop')}
      onPress={stopReading} style={({pressed}) => [styles.composerAction, styles.stop, pressed && styles.stopPressed]}><View style={styles.stopGlyph}/></Pressable>}
    <Pressable testID="voice-input" accessibilityRole="button" accessibilityLabel={ct('voice')} accessibilityHint={ct('voiceSettingsHint')}
      accessibilityState={{disabled: sendHeld || props.draftRevision === null || !voiceEnabled}} disabled={sendHeld || props.draftRevision === null || !voiceEnabled}
      onLongPress={() => router.push('/system-ai?section=voice-input')}
      onPress={dictation.start} style={({pressed}) => [styles.composerAction, pressed && styles.pressed]}><ChromeIcon name="mic" size={18}/></Pressable>
    {hasDraft && <Pressable testID="send-message" accessibilityRole="button" accessibilityLabel={t('send')} accessibilityState={{busy: props.busy, disabled: sendBlocked}}
      onPress={() => { if (!sendBlocked) sendAndFollow(); }} style={({pressed}) => [styles.composerAction, styles.send, pressed && {opacity: 0.8}]}>
      {/* Figma 1-3 send (node 1:3663): #1B1B1B arrow on Main/Brand (issue #32 C3). */}
      {props.busy ? <ActivityIndicator size="small" color={homeColors.icon}/> : <ChatIcon name="arrowUp" color={homeColors.icon} size={18}/>}
    </Pressable>}
    {!hasDraft && !props.sending && <Pressable testID="live-talk-start" accessibilityRole="button" accessibilityLabel={ct('liveTalk')}
      disabled={!voiceEnabled || props.busy} onPress={() => {
        Keyboard.dismiss();
        beginLiveTalk();
      }} style={styles.composerAction}><ChromeIcon name="voice" size={18}/></Pressable>}
  </>;
  // Design-system components in the chat follow its own appearance setting, not the device's.
  return <TakuThemeProvider appearance={getChatAppearance()}><KeyboardAvoidingView style={styles.flex} behavior="padding" enabled={!nativeIme && keyboardVisible}
    onLayout={event => {if (nativeIme) setMeasuredHostHeight(event.nativeEvent.layout.height);}}>
    <StatusBar style={live.fullscreen || getChatAppearance() === 'dark' ? 'light' : 'dark'}/>
    <View style={[styles.host, nativeIme && {paddingBottom: space.bottom}]}
      onLayout={event => {if (!nativeIme) setMeasuredHostHeight(event.nativeEvent.layout.height);}}>
    <View style={StyleSheet.absoluteFill} pointerEvents={layer ? 'none' : 'box-none'} importantForAccessibility={layer ? 'no-hide-descendants' : 'auto'}>
    <Animated.View style={[StyleSheet.absoluteFill, {transform: [{translateX: drawer.interpolate({inputRange: [0, 1], outputRange: [0, dimensions.width]})}]}]} pointerEvents="box-none">
    {/* The conversation runs under the title row and the composer; both edges blur and fade. Under
        the Task row it is gone by the capsules' lower edge, so a message never shows through them.
        Both backgrounds use the same bands: the light one's (full only at the screen's very top,
        σ 12) left text legible under the title (it read as no blur at all). */}
    <EdgeBlur style={StyleSheet.absoluteFill} topSharp={contentTop + (stripShown ? 12 : 0)} topFull={stripShown ? contentTop - 8 : insets.top}
      bottomSharp={composerTop} bottomFull={hostHeight - space.bottom}
      sigma={chatBlur.chromeSigma} fade uniformSigma={live.fullscreen || replyMenu || expanded ? chatBlur.menuSigma : 0}
      glass={edgeGlass}>
    <FlatList key={viewKey} ref={scroll} data={visibleBlocks} keyExtractor={blockKey} style={styles.flex}
      contentContainerStyle={listContentStyle}
      initialNumToRender={12} maxToRenderPerBatch={8} windowSize={7} removeClippedSubviews={false}
      onScroll={onScroll} scrollEventThrottle={32}
      // The list's own height (first layout, host or IME resize) re-applies the current mode, as content changes do.
      onLayout={event => {
        const height = event.nativeEvent.layout.height;
        if (Math.abs(height - scrollMetrics.current.viewportHeight) < 1) return;
        markMoved();
        scrollMetrics.current.viewportHeight = height;
        if (restoreY.current !== null) return;
        const {contentHeight, offsetY} = scrollMetrics.current;
        dispatchScroll({type: 'contentResized', withinPinSettle: Date.now() <= pinSettleUntil.current,
          distance: contentHeight > 0 ? distanceFromBottom(contentHeight, height, offsetY) : undefined, spacerActive: pinnedSpacer > 0});
      }}
      // An unmeasured pinned row (rare: it is the newest row) falls back to the content end.
      onScrollToIndexFailed={() => { scrollIntent.current = createScrollIntent(); scrollToEnd(true); }}
      // A drag spends an answer's ticket as it starts, before its first scroll reaches onScroll.
      onScrollBeginDrag={() => {markScroll('dragBegin'); pinSettleUntil.current = 0; dispatchScroll({type: 'dragBegin'});}}
      onScrollEndDrag={event => {onScroll(event); markScroll('dragEnd');}}
      onMomentumScrollBegin={() => markScroll('momentumBegin')}
      onMomentumScrollEnd={event => {onScroll(event); markScroll('momentumEnd');}}
      extraData={demandBand} onViewableItemsChanged={viewability.onViewableItemsChanged}
      viewabilityConfig={viewability.viewabilityConfig}
      keyboardShouldPersistTaps="handled" keyboardDismissMode="on-drag" onContentSizeChange={(_w, height) => {
        markMoved();
        scrollMetrics.current.contentHeight = height;
        if (restoreY.current !== null && blocks.length) { scrollIntent.current = createScrollIntent(); scroll.current?.scrollToOffset({offset: restoreY.current, animated: false}); restoreY.current = null; return; }
        const {viewportHeight, offsetY} = scrollMetrics.current;
        const dist = viewportHeight > 0 ? distanceFromBottom(height, viewportHeight, offsetY) : undefined;
        dispatchScroll({type: 'contentResized', withinPinSettle: Date.now() <= pinSettleUntil.current, distance: dist, spacerActive: pinnedSpacer > 0});
      }}
      ListEmptyComponent={taskFailure || newConversation ? undefined : props.loading ? <View style={styles.empty}><ActivityIndicator color={colors.secondary}/><Label role="meta" style={styles.secondary}>{t('loading')}</Label></View> : <View style={styles.empty}>
        <Icon name="tako" size={40}/><Label role="context" style={styles.center}>{t('historyUnknown')}</Label>
        <Label role="meta" style={[styles.secondary, styles.center]}>{t('historyIncomplete')}</Label>
        <Pressable accessibilityRole="button" onPress={props.onRefresh} style={styles.emptyRefresh}><Label role="meta">{t('refresh')}</Label></Pressable>
        {/* TAKU's own conversation cannot be read: the user is never left without a main conversation. */}
        {isMainChat && !!props.draftSessionId && onStartMainAfresh && <Pressable testID="continue-afresh" accessibilityRole="button"
          onPress={() => onStartMainAfresh()} style={styles.emptyRefresh}><Label role="meta">{ct('continueAfresh')}</Label></Pressable>}
      </View>}
      ListHeaderComponent={<View style={styles.stack}>
      {greeting && <AssistantBubble><Text style={[chatType.bodyLg(language === 'zh'), styles.replyText]}>{ct(isMainChat ? 'greeting' : 'taskGreeting')}</Text></AssistantBubble>}
      {greeting && onMainPage && !props.draft && !props.loading && <QuickStarts language={language} onStart={startWith}/>}
      {!props.session?.historyComplete && blocks.length > 0 && <Label role="caption" style={[styles.secondary, styles.historyHint]}>{t('historyIncomplete')}</Label>}
      </View>}
      renderItem={renderMessageItem}
      ListFooterComponent={<View>
      <View style={styles.stack} onLayout={event => {
        const h = Math.round(event.nativeEvent.layout.height);
        setTurnHeights(previous => {
          const base = previous.key === viewKey ? previous : {key: viewKey, user: 0, assistant: 0, footer: 0};
          return base.footer === h ? previous : {...base, footer: h};
        });
      }}>
      {!!props.workspaceError && <Label role="meta" style={styles.secondary}>{props.workspaceError}</Label>}
      {workspaces.map(workspace => <WorkspaceCard key={`${workspace.screenKey}/${workspace.generation}`} workspace={workspace} language={language} onPress={() => props.onOpenWorkspace(workspace)}/>)}
      {cards.map(card => card.status === 'done'
        ? <TaskDoneCard key={card.thread.id} language={language} threadId={card.thread.id} title={card.thread.title || ct('task')}
          summary={card.thread.lastReplyText} onView={() => selectTaskThread(card.thread.id, true)}
          onLongPress={view => openTaskMenu({id: card.thread.id, title: card.thread.title || ct('task')}, card.thread.lastReplyText, view)}/>
        : <TaskCard key={card.thread.id} language={language} threadId={card.thread.id} title={card.thread.title || ct('task')}
        status={card.status} askedKey={card.decision?.key ?? ''} prompt={card.decision?.prompt ?? ''} options={card.decision?.options ?? []} answer={card.answer}
        onChoose={option => tasks.answer(card.thread.id, card.decision?.key ?? '', option.label, option.response)}
        onView={() => selectTaskThread(card.thread.id, true)}
        onLongPress={view => openTaskMenu({id: card.thread.id, title: card.thread.title || ct('task')},
          [card.status === 'done' ? '' : taskStatusLabel(card.status, language).text, card.decision?.prompt ?? ''].filter(Boolean).join('\n'), view)}/>)}
      {proposals.map(view => {
        const own = view.threadId === sessionId;
        const thread = own ? undefined : props.threads?.find(item => item.id === view.threadId);
        return <ProposalCard key={view.id} language={language} view={view} now={Math.max(proposalClock, view.createdAt)}
          conversation={own ? '' : view.threadId === resolvedPrimaryId ? chatTitle : thread?.title || ct('task')}
          onConfirm={reach => proactive.confirm(view, reach)} onDismiss={() => proactive.decline(view)}
          onLater={() => { const folded = proactive.snooze(view.id); if (folded) setProposalClock(Date.now()); return folded; }}
          onShow={() => proactive.show(view.id)} onClear={() => proactive.dismiss(view.id)}
          onView={own || !thread ? undefined : () => selectTaskThread(view.threadId)}
          onManage={() => router.push('/proactive-events')}/>;
      })}
      {props.session?.questions.map(question => {
        const service = serviceConfirm(question);
        return service ? <ServiceConfirmCard key={question.key} question={question} card={service} language={language} busy={props.busy}
          movedAt={movedAt} markMoved={markMoved} onBrowse={browse} onAnswer={answer}/>
          : <PendingCard key={question.key} question={question} language={language} busy={props.busy} movedAt={movedAt} markMoved={markMoved}
            onAnswer={answer} onOpenRequest={() => openRequests(question.key)}/>;
      })}
      {!!props.session?.nativeOnlyRequests && <NativeRequestsCard language={language} onOpen={() => openRequests()}/>}
      {/* A scheduled run says why it stopped on its own card. */}
      {taskFailure && !proposals.some(view => view.id === taskFailure.taskId && view.reason) && <FailedTaskCard key={taskFailure.taskId} failure={taskFailure} language={language} busy={composerHeld} draftReady={draftReady} onRestore={props.onRestoreFailedTask} onDismiss={props.onDismissFailedTask}
        afresh={isMainChat && sessionId && onStartMainAfresh ? {label: ct('continueAfresh'), hint: ct('continueAfreshHint'), run: () => onStartMainAfresh(taskFailure.prompt, taskFailure.taskId)} : undefined}/>}
      {props.recovery.map(entry => <View key={entry.id} style={styles.pendingSubmission}>
        {!!entry.text && <OriginalRequestPreview text={entry.text} language={language}/>}
        {entry.attachments.map(item => <Label key={item.id} role="caption">{item.name}</Label>)}
        <Pressable testID="restore-saved-draft" accessibilityRole="button" accessibilityState={{disabled: composerHeld || !draftReady}}
          disabled={composerHeld || !draftReady} style={[styles.pendingRetry, !draftReady && styles.sendDisabled]}
          onPress={() => props.onRestoreSavedDraft(entry.id)}><Label role="meta">{language === 'zh' ? '恢复已保存草稿' : 'Restore saved draft'}</Label></Pressable>
      </View>)}
      {panelTarget && !running && !props.session?.queued && !pendingSubmission && <PanelEditPrompt language={language} onSuggest={suggestEdit}/>}
      {pendingSubmission && !props.busy && <PendingSubmissionCard key={`${pendingSubmission.threadId}/${pendingSubmission.requestId}`} text={pendingSubmission.text} language={language}
        held={!!props.deliveryHeld} onRetry={props.onRetrySubmission} onContinue={props.onContinueWithoutResending}/>}
      </View>
      {pinnedSpacer > 0 && <View testID="pinned-turn-spacer" style={{height: pinnedSpacer}}/>}
      </View>}/>
    </EdgeBlur>
    {/* 1-1 Settings/Scrim (Content/600 over the list's light blur) behind an opened pinned Task; a tap closes it. */}
    {expanded && <Pressable testID="task-expanded-scrim" accessibilityRole="button" accessibilityLabel={t('close')}
      onPress={() => setExpandedTask(null)} style={[StyleSheet.absoluteFill, styles.taskScrim]}/>}
    {/* Glass title row ("Single Chat Flow" 1-0 / side task 1725:5516): the sidebar menu on TAKU and on a Task alike (TAKU is the sidebar's first row), centred title, collapse to the island. */}
    {!live.fullscreen && <View style={[styles.header, {top: insets.top}]} pointerEvents="box-none">
      {/* Keep the main title centered independently of the two floating controls. */}
      {isMainChat
        ? <View testID="chat-title" accessible accessibilityRole="header" accessibilityLabel={pageTitle} style={styles.titleCenter} pointerEvents="none">
          <View style={styles.titlePill}>
            <FloatingControlGlass diameter={HEADER_CONTROL_SIZE} backdropBlurred pill/>
            <TakuBotAvatar state={mainBotState === 'working' ? 'working' : 'idle'} size={24} badge={false}/>
            <Text numberOfLines={1} style={[chatType.bodyLgMedium(containsChinese(pageTitle)), styles.titleLabel]}>{pageTitle}</Text>
          </View>
        </View>
        : <Text testID="chat-title" accessibilityRole="header" numberOfLines={1} style={[chatType.bodyXlMedium(containsChinese(pageTitle)), styles.title]}>{pageTitle}</Text>}
      <RoundButton testID={backToTaku ? 'return-main-chat' : 'open-history'} size={HEADER_CONTROL_SIZE} backdropBlurred
        icon={backToTaku ? 'chevron' : 'burgerTitle'} iconSize={18} label={ct(backToTaku ? 'backToTaku' : 'openMenu')}
        expanded={backToTaku ? undefined : sidebarOpen}
        onPress={backToTaku ? () => { setOpenedFromTaku(null); selectMainChat(); } : openSidebar}/>
      <RoundButton testID="collapse-chat" size={HEADER_CONTROL_SIZE} backdropBlurred icon="collapse" iconSize={18}
        label={ct('collapseToIsland')} onPress={collapseChat}/>
    </View>}
    {!live.fullscreen && stripShown && !expanded && <TaskStrip language={language} top={headerBottom}
      onOpen={id => setExpandedTask({id, run: pinned.find(item => item.thread.id === id)?.state.runId ?? ''})}
      tasks={pinned.map(item => ({id: item.thread.id, title: item.thread.title || ct('newTask'), ...(item.step ? {step: item.step} : {})}))}/>}
    {expanded && <TaskExpandedCard key={expanded.thread.id} language={language} top={headerBottom} title={expanded.thread.title || ct('newTask')}
      step={expanded.state.step} plan={expanded.state.plan} stopping={stoppingTask === expanded.thread.id}
      preview={taskScreen ? <WorkspacePreview key={`${taskScreen.screenKey}/${taskScreen.generation}/${taskScreen.previewUri}`} uri={taskScreen.previewUri}
        language={language} style={styles.taskPreview}/> : null}
      onStop={() => stopTask(expanded.thread.id, expanded.state)}
      onEnter={() => { setExpandedTask(null); selectTaskThread(expanded.thread.id, true); }}
      onAsk={() => askAboutTask(expanded.thread.id, expanded.thread.title || ct('newTask'), expanded.state)}/>}
    {!!banner && <View style={[styles.errorBar, {top: contentTop}]} onLayout={event => setErrorHeight(event.nativeEvent.layout.height)}>
      <View style={styles.error}>
        <Label role="meta" accessibilityLiveRegion="polite" numberOfLines={banner.detail && !errorExpanded ? 2 : undefined} style={styles.errorText}>{banner.summary}</Label>
        {!!banner.detail && <Pressable accessibilityRole="button" accessibilityState={{expanded: errorExpanded}} accessibilityLabel={t(errorExpanded ? 'hideDetails' : 'showDetails')}
          onPress={() => setErrorExpanded(!errorExpanded)} hitSlop={8} style={styles.errorToggle}>
          <Icon name={errorExpanded ? 'chevron_down' : 'chevron_right'} size={18} color={colors.error}/>
        </Pressable>}
        {refreshing
          ? <View style={styles.errorAction} accessible accessibilityRole="progressbar" accessibilityLabel={t('loading')}><ActivityIndicator size="small" color={chatColors.icon}/></View>
          : <IconButton name="refresh" label={t('refresh')} color={chatColors.icon} onPress={props.onRefresh}/>}
        {!!errorKey && <IconButton testID="dismiss-error" name="close" label={t('dismissError')} color={chatColors.icon} onPress={() => setDismissedError(errorKey)}/>}
      </View>
      {errorExpanded && !!banner.detail && <ScrollView style={styles.errorDetail} contentContainerStyle={styles.errorDetailContent} nestedScrollEnabled>
        <Label selectable role="caption" style={styles.errorText}>{banner.detail}</Label>
      </ScrollView>}
    </View>}
    {live.floating && voice && (
      <LiveFloatingCard
        voice={voice}
        language={language}
        top={floatingCardTop}
        onExpand={live.expand}
        onToggleVideo={selectVideoSource}
        onToggleMic={() => { void live.toggleMic().catch(err => surfaceLiveError(err?.code)); }}
        onHangup={live.stop}
      />
    )}
    {live.floating && voice && livePrompts.length > 0 && <View style={[styles.livePrompt, {top: floatingCardTop + FLOATING_CARD_HEIGHT + 8}]} pointerEvents="box-none"
      onLayout={event => setLivePromptHeight(Math.round(event.nativeEvent.layout.height))}>{livePrompt}</View>}
    {live.fullscreen && voice ? (
      <LiveCallScreen
        prompt={livePrompts.length > 0 ? livePrompt : null}
        voice={voice}
        language={language}
        insetTop={insets.top}
        insetBottom={insets.bottom}
        screenWidth={dimensions.width}
        onOpenSidebar={openSidebar}
        onMinimize={live.minimize}
        onToggleVideo={selectVideoSource}
        onToggleMic={() => { void live.toggleMic().catch(err => surfaceLiveError(err?.code)); }}
        onHangup={live.stop}
      />
    ) : <>
    {scrollState.showToBottom && visibleBlocks.length > 0 && (
      <Pressable testID="scroll-to-bottom" accessibilityRole="button"
        accessibilityLabel={language === 'zh' ? '回到底部' : 'Scroll to bottom'}
        onPress={scrollToLatest}
        style={({pressed}) => [styles.scrollToBottom, {bottom: composerBottom + composerBox + 12}, pressed && styles.pressed]}>
        <Icon name="chevron_down" size={18} color={chatColors.icon}/>
      </Pressable>
    )}
    <View style={[styles.composerStack, {bottom: composerBottom}]}
      onLayout={event => {
        const {x, y, height} = event.nativeEvent.layout;
        setComposerBox(Math.round(height));
        const nextPoint = {x, y};
        setStackFrame(prev => samePoint(prev, nextPoint) ? prev : nextPoint);
      }}>
    {!dictating && props.attachments.length > 0 && <ScrollView horizontal style={styles.attachmentStrip} keyboardShouldPersistTaps="handled">
      {props.attachments.map(item => <Pressable key={item.id} accessibilityRole="button" disabled={composerHeld}
        accessibilityLabel={`${language === 'zh' ? '移除附件' : 'Remove attachment'} ${item.name}`} onPress={() => props.onRemoveAttachment(item.id)} style={styles.attachmentChip}>
        {item.mime.startsWith('image/') && <Image source={{uri: attachmentPreviewUri(props, item.id)}} resizeMode="cover" style={styles.attachmentThumb}/>}
        <Label role="meta" numberOfLines={1} style={styles.attachmentLabel}>{item.name}</Label><Icon name="close" size={16} color={chatColors.icon}/>
      </Pressable>)}
    </ScrollView>}
    {/* One tree for both layouts: the input keeps its place, so an `@` never remounts it or drops the keyboard. */}
    <View style={[styles.composer, composerStacked ? styles.composerExpanded : multilineComposer && !dictating && styles.composerMultiline]}
      onLayout={event => {
        const {x, y, width, height} = event.nativeEvent.layout;
        const nextFrame = {x, y, width, height};
        setComposerFrame(prev => sameFrame(prev, nextFrame) ? prev : nextFrame);
      }}>
      <ComposerGlassRim multiline={!composerStacked && multilineComposer && !dictating}/>
      {composerExpanded && panelTarget && <PanelContextChip title={panelTitle} language={language} disabled={composerHeld}
        onRemove={props.onDetachPanel}/>}
      {composerExpanded && props.quote && <QuoteChip quote={props.quote} language={language} disabled={composerHeld}
        onRemove={() => props.onClearQuote?.()}/>}
      <View style={composerStacked ? styles.composerEntry : [styles.composerRow, {alignItems: multilineComposer && !dictating ? 'flex-end' : 'center'}]}>
        {!composerStacked && !dictating && plusButton}
        {/* Chips get their own row; the text then uses the composer's full width below them (issue #52 item 4). */}
        {composerExpanded && props.plugins.length > 0 && <View style={styles.chipRow}>
          {props.plugins.map(plugin => <PluginChip key={plugin.id} plugin={plugin} language={language} disabled={composerHeld}
            onRemove={() => props.onRemovePlugin(plugin.id)}/>)}
        </View>}
        {dictating ? <DictationBar transcript={dictation.transcript} placeholder={ct('listening')} levels={dictation.levels}
          finishing={dictation.phase === 'finishing'} stopLabel={ct('stopVoice')} onStop={dictation.stop}/> : messageInput}
        {!composerStacked && !dictating && trailingActions}
      </View>
      {composerStacked && <View style={styles.composerActions}>{plusButton}<View style={styles.composerTrailing}>{trailingActions}</View></View>}
    </View>
    </View>
    {mention && attachMenu !== props.draftSessionId && <PluginSuggestions language={language} query={mention.query}
      bottom={composerBottom + composerBox + 8} exclude={props.plugins.map(plugin => plugin.id)} repository={props.pluginRepository}
      onPick={plugin => pickPlugin(plugin.id)}/>}
    {attachMenu === props.draftSessionId && <AttachMenu language={language} bottom={composerBottom + composerBox + 8}
      attachmentLimit={props.attachments.length >= 8} onChoose={chooseAttachment} onClose={() => setAttachMenu(null)} onFrame={setAttachFrame}/>}
    </>}
    {replyMenu?.threadId === props.draftSessionId && <ReplyMenu target={replyMenu} language={language} top={contentTop} bottom={composerTop} screenWidth={dimensions.width}
      renderMarkdown={props.renderMarkdown} onClose={closeReplyMenu} onQuote={quoteItem} onPin={pinToPanels}/>}
    <LiveToast toast={liveToast} top={insets.top + 60} onDismiss={dismissLiveToast}/>
    </Animated.View>
    </View>
    <LiveCallDetailSheet record={selectedCall} language={language} insetBottom={insets.bottom} onClose={() => setSelectedCall(null)}/>
    {layer?.kind === 'sidebar' && <Animated.View pointerEvents={layer.closing ? 'none' : 'auto'}
      style={[StyleSheet.absoluteFill, {transform: [{translateX: drawer.interpolate({inputRange: [0, 1], outputRange: [-dimensions.width, 0]})}]}]}>
      <ChatSidebar language={language} threads={props.threads} archived={props.archivedThreads} threadId={sessionId} primaryThreadId={resolvedPrimaryId} isMainChat={isMainChat}
        mainState={mainBotState} taskStates={tasks.board.states} undoableArchive={props.undoableArchive} historyError={props.historyError} insets={insets}
        imeBottom={keyboardVisible ? space.bottom : insets.bottom}
        actions={{
          openThread: openSidebarTask,
          // A running action may have another conversation waiting to open: choosing TAKU replaces it.
          openMainChat: () => { setOpenedFromTaku(null); if (!isMainChat || props.busy) selectMainChat(); closeSidebar(); },
          newChat: () => { setOpenedFromTaku(null); props.onNewTask(); closeSidebar(); },
          openSettings: () => { setLayer(null); router.push('/system-ai'); },
          openPanels, openPlugins, openConnectors,
          archiveTask: props.onArchiveTask, undoArchive: props.onUndoArchive, settleArchive: props.onSettleArchive,
          restoreTask: props.onRestoreTask, deleteTask: props.onDeleteTask, pinTaskToTop: props.onPinTaskToTop, checkTask: tasks.check,
          close: closeSidebar,
        }}/>
    </Animated.View>}
    </View>
  </KeyboardAvoidingView></TakuThemeProvider>;
}

const styles = themedStyles(() => StyleSheet.create({
  host: {flex: 1},
  root: {flex: 1, backgroundColor: colors.page}, flex: {flex: 1}, center: {textAlign: 'center'}, secondary: {color: colors.secondary},
  // Figma 2-1: 64 dp title row (16 dp padding around 32 dp buttons), title centred.
  header: {position: 'absolute', left: 0, right: 0, height: chatMetrics.header, paddingHorizontal: chatMetrics.side, flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between'},
  pressed: {backgroundColor: chatColors.fillControl},
  title: {position: 'absolute', left: 64, right: 64, textAlign: 'center', color: chatColors.textPrimary},
  titleCenter: {position: 'absolute', left: 64, right: 64, alignItems: 'center'},
  titlePill: {height: HEADER_CONTROL_SIZE, maxWidth: '100%', flexDirection: 'row', alignItems: 'center', gap: 8, paddingLeft: 10, paddingRight: 14},
  titleLabel: {color: chatColors.textPrimary, flexShrink: 1},
  modalHeader: {minHeight: 56, paddingLeft: layout.gutter, paddingRight: 4, flexDirection: 'row', alignItems: 'center', borderBottomWidth: StyleSheet.hairlineWidth, borderBottomColor: colors.border},
  headerTitle: {flex: 1, minWidth: 0, marginRight: 8}, messages: {paddingHorizontal: chatMetrics.side, gap: chatMetrics.itemGap}, stack: {gap: layout.gap},
  userText: {color: chatColors.userText},
  replyText: {color: chatColors.textSecondary}, livePrompt: {position: 'absolute', left: chatMetrics.side, right: chatMetrics.side, zIndex: 30},
  errorBar: {position: 'absolute', left: 0, right: 0, backgroundColor: colors.errorSurface},
  empty: {alignItems: 'center', justifyContent: 'center', paddingHorizontal: 24, paddingVertical: 64, gap: 16}, emptyRefresh: {minHeight: 48, justifyContent: 'center', paddingHorizontal: 16},
  // Figma 2-1 bubble: 8 dp padding, 16 dp corners but the bottom-right, Content/100. A short message
  // shrinks to its text as in the frame; a long one uses the width up to a 48 dp left margin
  // instead of the frame's 129 dp column (issue #32 C4).
  userWrap: {alignItems: 'flex-end', paddingLeft: chatMetrics.bubbleMinInset}, userBubble: {backgroundColor: chatColors.bubble, padding: 8, borderRadius: 16, borderBottomRightRadius: 4, gap: 8},
  attachment: {color: chatColors.userText},
  // Figma 297:462: the 32 × 24 badge starts 8 dp above the bubble's bottom edge.
  userWrapReacted: {paddingBottom: 16},
  reaction: {position: 'absolute', right: 8, bottom: 0, width: 32, height: 24, borderRadius: 12,
    alignItems: 'center', justifyContent: 'center', backgroundColor: chatColors.backdropFallback, overflow: 'hidden'},
  reactionTint: {...StyleSheet.absoluteFill, borderRadius: 12, borderWidth: 2,
    borderColor: chatColors.reactionRing, backgroundColor: chatColors.reactionFill},
  reactionText: {...chatType.bodyLg(), color: '#FFFFFF'}, assistant: {gap: chatMetrics.replyGap}, messageParts: {gap: chatMetrics.replyGap},
  // Live work status (BUG-0061): the 16dp nine-dot loader, then one line of what Taku is doing.
  workStatus: {flexDirection: 'row', alignItems: 'center', gap: 10, minHeight: 28, alignSelf: 'flex-start', maxWidth: '100%'},
  workStatusText: {flexShrink: 1, lineHeight: 20},
  stateRow: {flexDirection: 'row', alignItems: 'center', gap: 8, minHeight: 28}, historyHint: {color: colors.muted},
  workspace: {backgroundColor: chatColors.surfaceRaised, borderRadius: 16, padding: 8, gap: 8}, workspaceHeading: {minHeight: 28, flexDirection: 'row', alignItems: 'center', gap: 8, paddingHorizontal: 4},
  // 1-1 1725:2765: an opened Task's screen, 200 dp, Rounded/2xl; and the scrim behind the card.
  taskPreview: {flex: 1, aspectRatio: undefined, maxHeight: undefined, borderRadius: 16}, taskScrim: {backgroundColor: 'rgba(0,0,0,0.48)'},
  workspaceTitle: {color: colors.white, flex: 1}, preview: {width: '100%', aspectRatio: 1.6, maxHeight: 244, backgroundColor: '#252525', overflow: 'hidden', borderRadius: 12},
  previewPlaceholder: {flex: 1, alignItems: 'center', justifyContent: 'center', gap: 12}, previewPlaceholderText: {color: '#CCCCCC'},
  error: {flexDirection: 'row', minHeight: 56, paddingLeft: 16, alignItems: 'center'}, errorText: {flex: 1, color: colors.error},
  errorToggle: {width: 32, height: 48, alignItems: 'center', justifyContent: 'center'},
  errorAction: {width: 48, height: 48, alignItems: 'center', justifyContent: 'center'},
  // Details scroll inside a bounded box so a long diagnostic never covers the conversation.
  errorDetail: {maxHeight: 160}, errorDetailContent: {paddingHorizontal: 16, paddingBottom: 12},
  // Figma 2-1 field: Surface/900 pill, 12 dp padding, 48 dp ambient shadow, 16 dp from the sides.
  composerStack: {position: 'absolute', left: chatMetrics.side, right: chatMetrics.side, gap: 8},
  scrollToBottom: {position: 'absolute', alignSelf: 'center', width: 36, height: 36, borderRadius: 18,
    alignItems: 'center', justifyContent: 'center', backgroundColor: chatColors.composer,
    borderWidth: 1, borderColor: chatColors.hairline, boxShadow: `0px 3px 12px 0px ${chatColors.shadow}`},
  attachmentStrip: {flexGrow: 0},
  attachmentChip: {flexDirection: 'row', alignItems: 'center', gap: 8, minHeight: 44, paddingHorizontal: 12, marginRight: 8, borderRadius: 16, backgroundColor: chatColors.surfaceRaised},
  attachmentLabel: {maxWidth: 180},
  attachmentThumb: {width: 36, height: 36, borderRadius: 8, marginLeft: -4, backgroundColor: chatColors.fillControl},
  composer: {minHeight: 64, flexDirection: 'row', backgroundColor: chatColors.composer,
    borderRadius: 32, padding: 12, gap: 0},
  composerAction: {width: 40, height: 40, borderRadius: 20, alignItems: 'center', justifyContent: 'center', flexShrink: 0},
  // Several lines: a rounded rectangle (Rounded/3xl) instead of the one-line pill.
  composerMultiline: {borderRadius: 24},
  // Figma 1-2 / 1-3 (1482:1184, 1482:1241): 32 dp corners, 12 dp padding, entry row over a 40 dp action row.
  composerExpanded: {flexDirection: 'column', alignItems: 'stretch', borderRadius: 32, gap: 12},
  composerEntry: {flexDirection: 'column', alignItems: 'stretch', gap: 8, minHeight: 40},
  chipRow: {flexDirection: 'row', flexWrap: 'wrap', alignItems: 'center', gap: 8},
  composerRow: {flex: 1, flexDirection: 'row', alignSelf: 'stretch', minWidth: 0},
  composerActions: {flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', height: 40},
  composerTrailing: {flexDirection: 'row', alignItems: 'center'},
  // Figma 1-3 send: Main/Brand circle with the white arrow.
  send: {backgroundColor: chatColors.send},
  sendDisabled: {opacity: 0.35},
  // The stop control (as Figma 1-5's stop): a solid 40 dp disc with a 12 dp rounded square.
  stop: {backgroundColor: chatColors.stopFill}, stopPressed: {opacity: 0.8},
  stopGlyph: {width: 12, height: 12, borderRadius: 4, backgroundColor: chatColors.stopGlyph},
  historyList: {padding: 16, gap: 8}, historyItem: {padding: 16, borderRadius: 12, gap: 4, minHeight: 64}, historySelected: {backgroundColor: colors.surface},
  advancedControls: {minHeight: 48, marginHorizontal: 16, marginTop: 8, paddingHorizontal: 12, paddingVertical: 8, flexDirection: 'row', alignItems: 'center', gap: 12, borderRadius: 8, backgroundColor: colors.surface},
  failedTaskHeader: {flexDirection: 'row', alignItems: 'center', gap: 8, marginVertical: -8},
  pendingSubmission: {padding: 16, gap: 8, borderRadius: 16, borderColor: colors.border, borderWidth: 1, backgroundColor: colors.surface},
  pendingPreviewToggle: {minHeight: 48, flexDirection: 'row', alignItems: 'center', gap: 8}, pendingPreviewExpanded: {maxHeight: 96},
  pendingRetry: {minHeight: 48, flexDirection: 'row', alignItems: 'center', justifyContent: 'flex-start', gap: 8, paddingHorizontal: 8, borderRadius: 6, backgroundColor: colors.control},
}));
