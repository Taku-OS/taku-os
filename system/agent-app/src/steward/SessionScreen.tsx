/**
 * One Codex or Claude Code session from a paired environment (Option A layout, Direction A
 * details). On the phone it is the `TakuStewardSession` root of StewardSessionActivity (its own
 * light window, see SessionRoot.tsx).
 * Everything shown is the bridge's session; the composer sends the next message with the Model /
 * Reasoning / Speed picked in its sheet.
 */
import React, {useEffect, useMemo, useRef, useState} from 'react';
import {ActivityIndicator, Animated, Image, Linking, Pressable, ScrollView, StyleSheet, Text, TextInput, View} from 'react-native';
import {SafeAreaView, useSafeAreaInsets} from 'react-native-safe-area-context';
import * as Clipboard from 'expo-clipboard';
import Svg, {Defs, LinearGradient, Rect, Stop} from 'react-native-svg';
import {
  permissionModeKind, permissionModeLabel, providerName,
  type ActivityStep, type Provider, type PendingApproval, type PendingQuestion, type SessionDetail, type SessionMessage,
} from './contract.ts';
import {Icon, ProviderMark, ProviderTile, type IconName} from './icons';
import {pickImage, type PickedImage} from './native.ts';
import {
  ago, approvalMeta, cleanTitle, clock, deliveryNote, elapsed, liveSteps, modelPillLabel, sessionKey, statusColor, statusLabel, DELIVERY_NOTE_MS,
} from './presentation.ts';
import {actionError, SPRING, UndoBar, useNow} from './SessionCards';
import {allowSessionLabel, DeclineSheet, DiffSheet, ModelSheet, InWindowSheets} from './SessionSheets';
import {StewardMarkdown} from './StewardMarkdown';
import {steward, useSteward} from './store.ts';
import {approvalClass, effectiveMode, isBusy, type ModelChoice, type QueuedMessage} from './runtime.ts';
import {DiffNumbers, IconButton, Notice, PillButton, ink, type, ui} from './ui';
import {useTakuFonts} from '../theme/useTakuFonts';

const idPattern = /^[A-Za-z0-9._:@-]{1,160}$/;

function Backdrop() {
  return <Svg style={StyleSheet.absoluteFill} preserveAspectRatio="none" viewBox="0 0 100 100">
    <Defs>
      <LinearGradient id="steward-bg" x1="0" y1="0" x2="0" y2="1">
        <Stop offset="0" stopColor="#A8BDE2"/><Stop offset="0.45" stopColor="#C9D4E6"/><Stop offset="1" stopColor="#E6E9EF"/>
      </LinearGradient>
    </Defs>
    <Rect x="0" y="0" width="100" height="100" fill="url(#steward-bg)"/>
  </Svg>;
}

/** The A-version light canvas; the session window's theme starts on the same #C6D3E8. */
export const SESSION_CANVAS = '#C6D3E8';

export function StewardSessionScreen({computerId, sessionId, openDiff, onBack}: {
  computerId: string; sessionId: string; openDiff: boolean; onBack: () => void;
}) {
  const [fonts, fontError] = useTakuFonts();
  const valid = idPattern.test(computerId) && idPattern.test(sessionId);
  return <View style={{flex: 1, backgroundColor: SESSION_CANVAS}}>
    <Backdrop/>
    {!fonts && !fontError ? <ActivityIndicator style={{flex: 1}} color={ink.secondary}/>
      : valid ? <InWindowSheets.Provider value={true}>
        <Session key={sessionKey(computerId, sessionId)} computerId={computerId} sessionId={sessionId} openDiff={openDiff} goBack={onBack}/>
      </InWindowSheets.Provider>
      : <SafeAreaView style={{flex: 1, padding: 16}}><Notice tone="error" text="Session not found"/></SafeAreaView>}
  </View>;
}

function Session({computerId, sessionId, openDiff, goBack}: {computerId: string; sessionId: string; openDiff: boolean; goBack: () => void}) {
  const key = sessionKey(computerId, sessionId);
  const computer = useSteward(state => state.computers.find(c => c.computerId === computerId));
  const loaded = useSteward(state => state.loaded);
  const entry = useSteward(state => state.details[key]);
  const listed = useSteward(state => state.live[computerId]?.sessions.find(s => s.id === sessionId));
  const stored = useSteward(state => state.choices[key]);
  const mark = useSteward(state => state.marks[key]);
  const grant = useSteward(state => state.grants[key]);
  const queued = useSteward(state => state.outbox[key]);
  const delivery = useSteward(state => state.delivery[key]);
  const autoApproved = useSteward(state => state.autoApproved[key]);
  const insets = useSafeAreaInsets();
  const now = useNow();
  const [diffOpen, setDiffOpen] = useState(false);
  const [modelOpen, setModelOpen] = useState(false);
  const [menu, setMenu] = useState<'more' | 'title' | 'rename' | null>(null);
  const [headBottom, setHeadBottom] = useState(58);
  const [undo, setUndo] = useState<{id: number; title: string; undo: () => void} | null>(null);
  // The composer keeps its text per session on this phone until it is sent.
  const [draft, setDraftText] = useState(() => steward.draft(computerId, sessionId));
  const setDraft = (value: string) => { setDraftText(value); steward.saveDraft(computerId, sessionId, value); };
  const [declining, setDeclining] = useState<PendingApproval | null>(null);
  const [noteSeen, setNoteSeen] = useState(0);
  const [images, setImages] = useState<PickedImage[]>([]);
  const [busy, setBusy] = useState<string | null>(null);
  const [error, setError] = useState('');
  const [loadError, setLoadError] = useState('');
  const input = useRef<React.ComponentRef<typeof TextInput>>(null);
  const scroll = useRef<React.ComponentRef<typeof ScrollView>>(null);
  const diffShown = useRef(false);
  useEffect(() => {
    let current = true;
    // Stored drafts may still be loading on a cold start; one typed meanwhile wins.
    void steward.draftsReady.then(() => { if (current) setDraftText(value => value || steward.draft(computerId, sessionId)); });
    return () => { current = false; steward.flushDrafts(); };
  }, [computerId, sessionId]);
  // Steering and Sent notes fade after a moment; Queued stays while anything waits.
  const noteShown = !!delivery && delivery.kind !== 'queued' && delivery.at > noteSeen;
  useEffect(() => {
    if (!noteShown || !delivery) return;
    const timer = setTimeout(() => setNoteSeen(delivery.at), DELIVERY_NOTE_MS);
    return () => clearTimeout(timer);
  }, [noteShown, delivery]);
  useEffect(() => {
    if (!computer) return;
    const release = steward.watch(computerId, sessionId);
    steward.loadDetail(computerId, sessionId).then(() => setLoadError(''), e => setLoadError(actionError(e)));
    return release;
  }, [computer, computerId, sessionId]);
  const detail: SessionDetail | null = entry?.detail ?? null;
  const session = detail?.session ?? listed ?? null;
  useEffect(() => {
    if (openDiff && detail && !diffShown.current) { diffShown.current = true; setDiffOpen(true); }
  }, [openDiff, detail]);
  const choice: ModelChoice = stored ?? {model: session?.model ?? '', reasoningEffort: session?.reasoningEffort ?? '', speed: session?.speed ?? ''};
  const mode = effectiveMode(stored, session, grant);
  const bridgeModes = !!detail?.capabilities.permissionModes.length;
  const lastAssistant = useMemo(() => [...(detail?.messages ?? [])].reverse().find(m => m.role === 'assistant')?.id, [detail?.messages]);

  if (loaded && !computer) return <SafeAreaView style={{flex: 1, padding: 16}}>
    <Header title="Session" subtitle="" onBack={goBack}/>
    <Notice tone="error" text="No longer paired with this environment"/>
  </SafeAreaView>;
  if (!session) return <SafeAreaView style={{flex: 1, padding: 16}}>
    <Header title="Session" subtitle={computer?.name ?? ''} onBack={goBack}/>
    {loadError ? <Notice tone="error" text={loadError} action="Retry" onAction={() => {
      steward.loadDetail(computerId, sessionId).then(() => setLoadError(''), e => setLoadError(actionError(e)));
    }}/> : <ActivityIndicator style={{marginTop: 40}} color={ink.secondary}/>}
  </SafeAreaView>;

  const name = computer?.name ?? '';
  const running = session.status === 'running';
  // This phone's name for the session wins over the agent's; the environment's record stays.
  const title = mark?.customTitle || session.title;
  const path = (typeof session.worktree === 'string' && session.worktree) || session.cwd || session.project;
  const settled = !!mark?.settledAt;
  const settle = () => {
    if (settled) { steward.restore(computerId, sessionId); return; }
    const back = steward.settle(computerId, sessionId);
    setUndo({id: Date.now(), title, undo: back});
  };
  const send = async () => {
    const text = draft.trim();
    if (!text && !images.length) return;
    setBusy('send'); setError('');
    try {
      // While the agent works, the bridge steers the run with it, or this phone queues it for when it ends.
      await steward.send(computerId, sessionId, {
        text, images: images.map(image => ({mime: image.mime, data: image.data})),
        model: choice.model || undefined, reasoningEffort: choice.reasoningEffort || undefined, speed: choice.speed || undefined,
        permissionMode: bridgeModes && stored?.permissionMode ? stored.permissionMode : undefined,
      });
      setDraft(''); setImages([]);
      steward.flushDrafts();
      setTimeout(() => scroll.current?.scrollToEnd({animated: true}), 250);
    } catch (e) { setError(actionError(e)); } finally { setBusy(null); }
  };
  const stop = async () => {
    setBusy('stop'); setError('');
    try { await steward.stopRun(computerId, sessionId); } catch (e) { setError(actionError(e)); } finally { setBusy(null); }
  };
  const addImage = async () => {
    setError('');
    try {
      const image = await pickImage();
      if (image) setImages(current => [...current, image].slice(0, 4));
    } catch (e) { setError(e instanceof Error ? e.message : 'The photo couldn’t be added.'); }
  };
  const decide = async (decision: 'allow_once' | 'allow_session', approval: PendingApproval) => {
    setBusy(decision); setError('');
    try { await steward.approve(computerId, sessionId, decision, approval.id); } catch (e) { setError(actionError(e)); } finally { setBusy(null); }
  };
  const answer = async (question: PendingQuestion, ids: string[], note: string) => {
    setBusy('answer'); setError('');
    try { await steward.answer(computerId, sessionId, ids, note, question.id); } catch (e) { setError(actionError(e)); } finally { setBusy(null); }
  };
  const canSend = !!draft.trim() || images.length > 0;
  const waiting = (queued ?? []).filter(item => item.state !== 'failed').length;
  const steps = liveSteps(detail?.activity ?? [], session);
  const modelLabel = modelPillLabel(session.provider, choice.model, choice.reasoningEffort, choice.speed);
  return <View style={{flex: 1, paddingTop: insets.top, paddingBottom: insets.bottom}}>
    <View onLayout={e => setHeadBottom(e.nativeEvent.layout.y + e.nativeEvent.layout.height)}>
      <Header title={title} subtitle={[settled ? 'Settled' : statusLabel(session.status), session.project, name].filter(Boolean).join(' · ')} onBack={goBack}
        provider={session.provider} dot={settled ? ink.tertiary : statusColor(session.status)}
        onTitle={() => setMenu(m => m === 'title' ? null : 'title')} onMore={() => setMenu(m => m === 'more' ? null : 'more')}/>
    </View>
    <ScrollView horizontal showsHorizontalScrollIndicator={false} style={{flexGrow: 0}} contentContainerStyle={styles.chips}>
      {session.branch ? <View style={styles.chip}><Icon name="branch" size={14} color={ink.muted} strokeWidth={2}/>
        <Text style={type(12.5, 'mono', '#3D423D', 1.2)}>{session.branch}</Text></View> : null}
      {session.worktree ? <View style={styles.chip}><Icon name="layers" size={14} color={ink.muted} strokeWidth={2}/>
        <Text style={type(13, 'regular', '#3D423D', 1.2)}>Worktree</Text></View> : null}
      {session.prUrl ? <Pressable accessibilityRole="link" accessibilityLabel={`Open ${session.prLabel || 'pull request'}`}
        onPress={() => { void Linking.openURL(session.prUrl).catch(() => {}); }} style={styles.chip}>
        <Icon name="arrowUpRight" size={14} color={ink.muted} strokeWidth={2}/>
        <Text style={type(13, 'regular', '#3D423D', 1.2)}>{session.prLabel || 'Pull request'}</Text>
      </Pressable> : null}
      {/* The permission mode is always visible; tapping it opens the sheet where it switches. */}
      <Pressable accessibilityRole="button" accessibilityLabel={`Permissions: ${permissionModeLabel(mode)}. Change`} onPress={() => setModelOpen(true)}
        style={[styles.chip, permissionModeKind(mode) === 'auto' && styles.chipAuto]}>
        <Icon name="shield" size={14} color={permissionModeKind(mode) === 'auto' ? ink.okInk : ink.muted} strokeWidth={2}/>
        <Text style={type(13, 'regular', permissionModeKind(mode) === 'auto' ? ink.okInk : '#3D423D', 1.2)}>
          {permissionModeLabel(mode)}{grant?.labels.length && !grant.all ? ` · ${grant.labels.length === 1 ? grant.labels[0] : `${grant.labels.length} allowed`}` : ''}
        </Text>
      </Pressable>
    </ScrollView>
    <ScrollView ref={scroll} style={{flex: 1}} contentContainerStyle={styles.feed} keyboardShouldPersistTaps="handled"
      onContentSizeChange={() => { if (!entry || entry.at > Date.now() - 1500) scroll.current?.scrollToEnd({animated: false}); }}>
      {loadError && !detail ? <Notice tone="error" text={loadError}/> : null}
      {entry?.error ? <Notice tone="error" text={`${name} didn’t answer`} action="Retry"
        onAction={() => { void steward.loadDetail(computerId, sessionId).catch(() => {}); }}/> : null}
      {!detail ? <ActivityIndicator style={{marginTop: 32}} color={ink.secondary}/> : null}
      {detail?.messages.map(message => <MessageView key={message.id} message={message} provider={session.provider}
        withChanges={message.id === lastAssistant ? detail : null} onReviewDiff={() => setDiffOpen(true)}/>)}
      {autoApproved && autoApproved.at > now - 120_000 ? <Text style={[type(12.5, 'regular', ink.okInk, 1.4), styles.system]}>
        {`Auto-approved · ${autoApproved.label || 'request'}`}
      </Text> : null}
      {detail?.pendingApproval ? <ApprovalCard approval={detail.pendingApproval} busy={busy} onDecide={decide}
        onDecline={() => setDeclining(detail.pendingApproval)}/> : null}
      {detail?.pendingQuestion ? <QuestionCard question={detail.pendingQuestion} busy={busy === 'answer'} onAnswer={answer}/> : null}
      {running ? <StepStrip steps={steps} provider={session.provider}/> : null}
    </ScrollView>
    <View style={styles.dock}>
      <Composer queued={queued ?? []} note={noteShown && delivery ? deliveryNote(delivery.kind) : waiting ? deliveryNote('queued', waiting) : ''}
        steering={noteShown && delivery?.kind === 'steer'}
        onCancel={id => steward.cancelQueued(computerId, sessionId, id)} onRetry={id => steward.retryQueued(computerId, sessionId, id)}/>
      {images.length ? <ScrollView horizontal showsHorizontalScrollIndicator={false} contentContainerStyle={{gap: 8, paddingBottom: 4}}>
        {images.map((image, index) => <View key={index}>
          <Image source={{uri: `data:${image.mime};base64,${image.data}`}} style={styles.thumb}/>
          <Pressable accessibilityLabel="Remove photo" onPress={() => setImages(current => current.filter((_, i) => i !== index))} style={styles.thumbRemove}>
            <Icon name="close" size={12} color="#FFFFFF" strokeWidth={2.4}/>
          </Pressable>
        </View>)}
      </ScrollView> : null}
      <TextInput ref={input} value={draft} onChangeText={setDraft} placeholder="" multiline
        style={[type(16, 'regular', ink.primary, 1.4), styles.input]} accessibilityLabel="Message"/>
      <View style={[ui.row, {gap: 4}]}>
        <IconButton icon="plus" label="Add a photo" size={40} fill="rgba(18,20,18,0.05)" onPress={() => { void addImage(); }}/>
        <Pressable accessibilityRole="button" accessibilityLabel={`Model ${modelLabel}`} onPress={() => setModelOpen(true)} style={styles.modelPill}>
          <ProviderMark provider={session.provider} size={16}/>
          <Text numberOfLines={1} adjustsFontSizeToFit minimumFontScale={0.8}
            style={[type(13, 'medium', ink.primary, 1.2), {flexShrink: 1, minWidth: 0}]}>
            {modelLabel}
          </Text>
          <Icon name="chevronDown" size={14} color={ink.muted}/>
        </Pressable>
        <View style={{flex: 1}}/>
        {running && !canSend ? <IconButton icon="stop" label="Stop" size={40} fill="#1B1B1B" color="#FFFFFF" onPress={() => { void stop(); }}/>
          : <Pressable accessibilityRole="button" accessibilityLabel={isBusy(session) ? 'Send now, steering or queued' : 'Send'}
            disabled={!canSend || busy === 'send'} onPress={() => { void send(); }}
            style={[styles.send, canSend && {backgroundColor: '#1B1B1B'}]}>
            {busy === 'send' ? <ActivityIndicator size="small" color="#FFFFFF"/> : <Icon name="arrowUp" size={20} color={canSend ? '#FFFFFF' : '#6B7276'} strokeWidth={2}/>}
          </Pressable>}
      </View>
      {error ? <Text style={[type(13, 'regular', ink.del, 1.35), {paddingHorizontal: 4, paddingTop: 6}]}>{error}</Text> : null}
    </View>
    <UndoBar message={undo} bottom={insets.bottom + 96} onHide={() => setUndo(null)}
      onUndo={() => { const current = undo; setUndo(null); current?.undo(); }}/>
    {menu ? <Pressable style={StyleSheet.absoluteFill} onPress={() => setMenu(null)} accessibilityLabel="Close menu"/> : null}
    <TitleCard open={menu === 'title' || menu === 'rename'} startEditing={menu === 'rename'} top={headBottom + 2} title={title} provider={session.provider}
      label={[providerName(session.provider), name, session.project].filter(Boolean).join(' · ')}
      meta={[session.updatedAt ? `Updated ${ago(session.updatedAt, now).toLowerCase()}` : '', session.branch].filter(Boolean).join(' · ')}
      onRename={next => steward.rename(computerId, sessionId, next)} onClose={() => setMenu(null)}/>
    <Pop open={menu === 'more'} style={[styles.menu, {top: headBottom - 6}]} origin="right">
      {session.diffStat || detail?.diff?.files.length ? <MenuItem icon="diff" label="Changes" onPress={() => { setMenu(null); setDiffOpen(true); }}
        trailing={session.diffStat ? <DiffNumbers added={session.diffStat.added} removed={session.diffStat.removed} size={12}/> : null}/> : null}
      {path ? <>
        <View style={styles.path}>
          <View style={[ui.row, {gap: 6}]}>
            <Icon name="folder" size={14} color={ink.muted}/>
            <Text style={type(12, 'regular', ink.muted, 1.3)}>{`${session.worktree ? 'Worktree' : 'Folder'}${name ? ` on ${name}` : ''}`}</Text>
          </View>
          <Text selectable style={[type(12, 'mono', '#2C3440', 1.45), {marginTop: 3}]}>{path}</Text>
        </View>
        <MenuItem icon="copy" label="Copy path" onPress={() => { setMenu(null); void Clipboard.setStringAsync(path); }}/>
        <View style={styles.menuDivider}/>
      </> : null}
      <MenuItem icon="pencil" label="Rename" onPress={() => setMenu('rename')}/>
      <MenuItem icon="refresh" label="Refresh" onPress={() => { setMenu(null); void steward.loadDetail(computerId, sessionId).catch(() => {}); }}/>
      {session.branch ? <MenuItem icon="branch" label="Copy branch name" onPress={() => { setMenu(null); void Clipboard.setStringAsync(session.branch); }}/> : null}
      {session.prUrl ? <MenuItem icon="arrowUpRight" label={`Open ${session.prLabel || 'pull request'}`} onPress={() => { setMenu(null); void Linking.openURL(session.prUrl).catch(() => {}); }}/> : null}
      <View style={styles.menuDivider}/>
      {running ? <MenuItem icon="stop" label="Stop the run" onPress={() => { setMenu(null); void stop(); }}/> : null}
      <MenuItem icon={settled ? 'restore' : 'archive'} label={settled ? 'Restore from Settled' : 'Settle'} quiet onPress={() => { setMenu(null); settle(); }}/>
    </Pop>
    <DiffSheet visible={diffOpen} onClose={() => setDiffOpen(false)} detail={detail}
      onAskForChanges={() => { setDiffOpen(false); setTimeout(() => input.current?.focus(), 300); }}/>
    <ModelSheet visible={modelOpen} onClose={() => setModelOpen(false)} detail={detail} computerName={name} choice={{...choice, permissionMode: stored?.permissionMode}}
      onChange={next => steward.setChoice(computerId, sessionId, next)} mode={mode} grant={grant}
      onMode={next => steward.setPermissionMode(computerId, sessionId, next, choice)} onRevoke={() => steward.revokeGrants(computerId, sessionId)}/>
    <DeclineSheet approval={declining} onClose={() => setDeclining(null)}
      onDecline={async reason => { if (declining) await steward.approve(computerId, sessionId, 'deny', declining.id, reason); }}/>
  </View>;
}

/** A popover that scales in from its corner and fades (title card, ··· menu). */
function Pop({open, style, origin, children}: {open: boolean; style: React.ComponentProps<typeof View>['style']; origin: 'right' | 'top'; children: React.ReactNode}) {
  const [show] = useState(() => new Animated.Value(0));
  const [mounted, setMounted] = useState(open);
  if (open && !mounted) setMounted(true);
  useEffect(() => {
    Animated.timing(show, {toValue: open ? 1 : 0, duration: open ? 240 : 160, easing: SPRING, useNativeDriver: true})
      .start(({finished}) => { if (finished && !open) setMounted(false); });
  }, [open, show]);
  if (!mounted) return null;
  return <Animated.View pointerEvents={open ? 'auto' : 'none'} style={[style, {opacity: show, transformOrigin: origin === 'right' ? 'right top' : 'center top',
    transform: origin === 'right' ? [{scale: show.interpolate({inputRange: [0, 1], outputRange: [0.92, 1]})}]
      : [{translateY: show.interpolate({inputRange: [0, 1], outputRange: [-6, 0]})}, {scale: show.interpolate({inputRange: [0, 1], outputRange: [0.97, 1]})}]}]}>
    {children}
  </Animated.View>;
}

/** Tapping the title: the whole name, with Rename (in place) and Copy. */
function TitleCard({open, startEditing, top, title, provider, label, meta, onRename, onClose}: {
  open: boolean; startEditing: boolean; top: number; title: string; provider: 'codex' | 'claude'; label: string; meta: string;
  onRename: (title: string) => void; onClose: () => void;
}) {
  const [editing, setEditing] = useState(false);
  const [value, setValue] = useState(title);
  const [copied, setCopied] = useState(false);
  const [shown, setShown] = useState(open);
  // Each opening starts from the current name; closing leaves editing.
  if (open !== shown) {
    setShown(open);
    if (open) { setValue(title); setCopied(false); setEditing(startEditing); } else setEditing(false);
  }
  const save = () => {
    const next = cleanTitle(value);
    if (next && next !== title) onRename(next);
    setEditing(false);
  };
  return <Pop open={open} style={[styles.titleCard, {top}]} origin="top">
    <View style={[ui.row, {gap: 8}]}>
      <ProviderMark provider={provider} size={16}/>
      <Text numberOfLines={1} style={[type(12.5, 'regular', ink.muted, 1.3), {flex: 1}]}>{label}</Text>
    </View>
    {editing ? <>
      <TextInput value={value} onChangeText={setValue} autoFocus selectTextOnFocus multiline submitBehavior="blurAndSubmit" returnKeyType="done"
        onSubmitEditing={save} accessibilityLabel="Session name" style={[type(16, 'regular', ink.primary, 1.4), styles.titleField]}/>
      <View style={[ui.row, {gap: 8, marginTop: 14, justifyContent: 'flex-end'}]}>
        <PillButton label="Cancel" variant="secondary" size="sm" onPress={() => setEditing(false)}/>
        <PillButton label="Save" size="sm" disabled={!cleanTitle(value)} onPress={save}/>
      </View>
    </> : <>
      <Text selectable accessibilityRole="header" style={[type(19, 'display', ink.primary, 1.3), {marginTop: 6}]}>{title}</Text>
      {meta ? <Text numberOfLines={1} style={[type(13, 'regular', ink.muted, 1.35), {marginTop: 8}]}>{meta}</Text> : null}
      <View style={[ui.row, {gap: 8, marginTop: 14}]}>
        <PillButton label="Rename" icon="pencil" variant="secondary" size="sm" onPress={() => setEditing(true)}/>
        <View style={{flex: 1}}/>
        <PillButton label={copied ? 'Copied' : 'Copy'} icon={copied ? 'check' : 'copy'} variant="secondary" size="sm"
          onPress={() => { void Clipboard.setStringAsync(title).then(() => setCopied(true)); }}/>
        <IconButton icon="close" label="Close" size={36} onPress={onClose}/>
      </View>
    </>}
  </Pop>;
}

function MenuItem({icon, label, onPress, trailing, quiet}: {
  icon: 'copy' | 'refresh' | 'file' | 'arrowUpRight' | 'stop' | 'diff' | 'pencil' | 'branch' | 'archive' | 'restore';
  label: string; onPress: () => void; trailing?: React.ReactNode; quiet?: boolean;
}) {
  return <Pressable accessibilityRole="menuitem" onPress={onPress} style={({pressed}) => [styles.menuItem, pressed && {backgroundColor: 'rgba(0,0,0,0.045)'}]}>
    <Icon name={icon} size={19} color={quiet ? '#77716A' : ink.secondary}/>
    <Text style={[type(15, 'regular', quiet ? '#5A4F45' : ink.primary, 1.3), {flex: 1}]}>{label}</Text>
    {trailing}
  </Pressable>;
}

function Header({title, subtitle, onBack, provider, dot, onTitle, onMore}: {
  title: string; subtitle: string; onBack: () => void; provider?: 'codex' | 'claude'; dot?: string;
  onTitle?: () => void; onMore?: () => void;
}) {
  return <View style={styles.head}>
    <IconButton icon="arrowLeft" label="Back" fill="rgba(255,255,255,0.72)" onPress={onBack}/>
    {provider ? <ProviderMark provider={provider} size={28}/> : null}
    <Pressable accessibilityRole="button" accessibilityLabel={`${title}. Show the full title`} disabled={!onTitle} onPress={onTitle}
      style={({pressed}) => [styles.title, pressed && {backgroundColor: 'rgba(255,255,255,0.35)'}]}>
      <Text numberOfLines={2} style={type(15.75, 'medium', ink.primary, 1.22)}>{title}</Text>
      {subtitle ? <View style={[ui.row, {gap: 6, marginTop: 2}]}>
        {dot ? <View style={{width: 7, height: 7, borderRadius: 3.5, backgroundColor: dot}}/> : null}
        <Text numberOfLines={1} style={[type(13, 'regular', ink.muted, 1.3), {flexShrink: 1}]}>{subtitle}</Text>
      </View> : null}
    </Pressable>
    {onMore ? <IconButton icon="moreVertical" label="More" onPress={onMore}/> : null}
  </View>;
}

function MessageView({message, provider, withChanges, onReviewDiff}: {
  message: SessionMessage; provider: 'codex' | 'claude'; withChanges: SessionDetail | null; onReviewDiff: () => void;
}) {
  if (message.role === 'user') return <View style={{marginTop: 6}}>
    {message.images.length ? <View style={[ui.row, {gap: 6, alignSelf: 'flex-end', flexWrap: 'wrap', justifyContent: 'flex-end', maxWidth: '86%'}]}>
      {message.images.map((image, index) => <Image key={index} source={image} style={styles.messageImage}/>)}
    </View> : null}
    {message.text.trim() ? <View style={styles.userBubble}><Text selectable style={type(15.5, 'regular', ink.primary, 1.45)}>{message.text}</Text></View> : null}
    {message.createdAt ? <Text style={[type(12.5, 'regular', ink.muted, 1.3), styles.userTime]}>{clock(message.createdAt)}</Text> : null}
  </View>;
  if (message.role === 'system') return <Text style={[type(12.5, 'regular', ink.muted, 1.4), {textAlign: 'center', marginTop: 14}]}>{message.text}</Text>;
  const session = withChanges?.session;
  const files = withChanges?.diff?.files ?? [];
  const stat = session?.diffStat;
  return <View>
    <View style={[ui.row, {gap: 8, marginTop: 18, paddingLeft: 2}]}>
      <ProviderTile provider={provider} size={24}/>
      <Text style={type(15, 'medium', ink.primary, 1.3)}>{providerName(provider)}</Text>
      {message.createdAt ? <Text style={type(13, 'regular', ink.muted, 1.3)}>{clock(message.createdAt)}</Text> : null}
    </View>
    <View style={styles.agentCard}>
      {message.images.length ? <View style={[ui.row, {gap: 6, flexWrap: 'wrap', marginBottom: 10}]}>
        {message.images.map((image, index) => <Image key={index} source={image} style={styles.messageImage}/>)}
      </View> : null}
      {message.text.trim() ? <StewardMarkdown text={message.text}/> : null}
      {stat && session ? <View style={styles.changes}>
        <View style={[ui.row, {gap: 8, paddingHorizontal: 14, paddingTop: 12, paddingBottom: 8}]}>
          <Icon name="file" size={18}/>
          <Text style={[type(14, 'medium', ink.primary, 1.3), {flex: 1}]}>{stat.files === 1 ? '1 file changed' : `${stat.files} files changed`}</Text>
          <DiffNumbers added={stat.added} removed={stat.removed} size={12.5}/>
        </View>
        {files.slice(0, 6).map(file => <View key={file.path} style={[ui.row, {gap: 8, minHeight: 30, paddingHorizontal: 14}]}>
          <Text numberOfLines={1} ellipsizeMode="head" style={[type(12.5, 'mono', '#2C3440', 1.3), {flex: 1}]}>{file.path}</Text>
          <DiffNumbers added={file.added} removed={file.removed} size={12}/>
        </View>)}
        {files.length > 6 ? <Text style={[type(12.5, 'regular', ink.muted, 1.3), {paddingHorizontal: 14, paddingBottom: 4}]}>{`${files.length - 6} more`}</Text> : null}
        {session.testSummary ? <View style={styles.tests}>
          <Icon name="checkCircle" size={16} color={ink.okInk}/>
          <Text style={type(13.5, 'regular', ink.okInk, 1.3)}>{session.testSummary}</Text>
        </View> : <View style={{height: 8}}/>}
      </View> : null}
      {stat && session ? <View style={[ui.row, {gap: 8, marginTop: 12}]}>
        <PillButton label="Review diff" onPress={onReviewDiff}/>
        {session.prUrl ? <PillButton label={session.prLabel || 'Pull request'} trailing="arrowUpRight" variant="secondary"
          onPress={() => { void Linking.openURL(session.prUrl); }}/> : null}
      </View> : null}
    </View>
  </View>;
}

function ApprovalCard({approval, busy, onDecide, onDecline}: {
  approval: PendingApproval; busy: string | null; onDecide: (decision: 'allow_once' | 'allow_session', approval: PendingApproval) => void; onDecline: () => void;
}) {
  return <View style={[styles.agentCard, {marginTop: 14}]}>
    <View style={styles.ask}>
      <View style={[ui.row, {gap: 6}]}>
        <Icon name="shield" size={16} color={ink.orangeInk}/>
        <Text style={type(12.5, 'medium', ink.orangeInk, 1.3)}>{approval.desktopOnly ? 'Confirm on desktop' : approval.title || 'Wants to run a command'}</Text>
      </View>
      {approval.command ? <Text selectable style={[type(13, 'mono', '#2A2622', 1.5), {marginTop: 6}]}>{approval.command}</Text> : null}
      {approvalMeta(approval) ? <Text style={[type(12, 'mono', 'rgba(0,0,0,0.5)', 1.4), {marginTop: 6}]}>{approvalMeta(approval)}</Text> : null}
      {approval.detail ? <Text style={[type(12.5, 'regular', 'rgba(0,0,0,0.52)', 1.4), {marginTop: 6}]}>{approval.detail}</Text> : null}
    </View>
    <View style={[ui.row, {gap: 8, marginTop: 12}]}>
      <PillButton label="Decline" variant="secondary" disabled={!!busy} onPress={onDecline} style={{flex: 1}}/>
      {!approval.desktopOnly && <PillButton label="Approve once" busy={busy === 'allow_once'} disabled={!!busy} onPress={() => onDecide('allow_once', approval)} style={{flex: 1}}/>}
    </View>
    {approvalClass(approval) ? <PillButton label={allowSessionLabel(approval)} icon="shield" variant="outline" size="sm" busy={busy === 'allow_session'}
      disabled={!!busy} onPress={() => onDecide('allow_session', approval)} style={{marginTop: 8}}/> : null}
  </View>;
}

const STEP_ICONS: Record<ActivityStep['kind'], IconName> = {
  command: 'terminal', edit: 'pencil', read: 'file', search: 'search', tool: 'sparkles', thinking: 'sparkles',
};

/** While a run goes: its latest steps (command, file, search…), the newest one live with its time. */
function StepStrip({steps, provider}: {steps: ActivityStep[]; provider: Provider}) {
  const now = useNow(1000);
  const [show] = useState(() => new Animated.Value(0));
  const latest = steps.at(-1)?.id ?? '';
  useEffect(() => {
    show.setValue(0);
    Animated.timing(show, {toValue: 1, duration: 260, easing: SPRING, useNativeDriver: true}).start();
  }, [latest, show]);
  if (!steps.length) return <View style={[ui.row, {gap: 8, marginTop: 16, marginLeft: 6}]}>
    <ActivityIndicator size="small" color={ink.run}/>
    <Text style={type(13.5, 'regular', ink.muted, 1.3)}>{`${providerName(provider)} is working`}</Text>
  </View>;
  return <View accessibilityLiveRegion="polite" style={styles.steps}>
    {steps.map((step, index) => {
      const last = index === steps.length - 1;
      const live = last && step.status === 'running';
      const row = <View style={[ui.row, {gap: 9, minHeight: 28}]}>
        <View style={styles.stepIcon}>
          {live ? <ActivityIndicator size="small" color={ink.run} style={{transform: [{scale: 0.72}]}}/>
            : <Icon name={step.status === 'failed' ? 'alert' : STEP_ICONS[step.kind]} size={15} color={step.status === 'failed' ? ink.del : last ? ink.primary : ink.tertiary}/>}
        </View>
        <Text numberOfLines={1} style={[type(step.kind === 'command' ? 12.5 : 13.5, step.kind === 'command' ? 'mono' : 'regular', last ? ink.primary : ink.muted, 1.3), {flex: 1}]}>
          {step.label}
        </Text>
        {live && elapsed(step.at, now) ? <Text style={type(12, 'mono', ink.muted, 1.3)}>{elapsed(step.at, now)}</Text>
          : !live && step.status === 'done' && last ? <Icon name="check" size={14} color={ink.okInk}/> : null}
      </View>;
      return last ? <Animated.View key={step.id} style={{opacity: show, transform: [{translateY: show.interpolate({inputRange: [0, 1], outputRange: [6, 0]})}]}}>{row}</Animated.View>
        : <View key={step.id}>{row}</View>;
    })}
  </View>;
}

/** Above the field: messages waiting for the run to end (cancel or retry each), or how the last one went. */
function Composer({queued, note, steering, onCancel, onRetry}: {
  queued: QueuedMessage[]; note: string; steering: boolean; onCancel: (id: string) => void; onRetry: (id: string) => void;
}) {
  if (!queued.length && !note) return null;
  return <View style={{gap: 6, paddingHorizontal: 2, paddingBottom: 6}}>
    {queued.map(item => <View key={item.id} style={[styles.queued, item.state === 'failed' && styles.queuedFailed]}>
      <Icon name={item.state === 'failed' ? 'alert' : 'clock'} size={15} color={item.state === 'failed' ? ink.del : ink.muted}/>
      <Text numberOfLines={1} style={[type(13.5, 'regular', ink.primary, 1.3), {flex: 1}]}>{item.input.text || 'Photo'}</Text>
      {item.state === 'sending' ? <ActivityIndicator size="small" color={ink.secondary}/>
        : item.state === 'failed' ? <Pressable accessibilityRole="button" accessibilityLabel="Retry" hitSlop={8} onPress={() => onRetry(item.id)}>
          <Text style={type(13, 'medium', ink.primary, 1.2)}>Retry</Text>
        </Pressable> : null}
      {item.state !== 'sending' ? <Pressable accessibilityRole="button" accessibilityLabel="Remove queued message" hitSlop={8} onPress={() => onCancel(item.id)}>
        <Icon name="close" size={15} color={ink.muted}/>
      </Pressable> : null}
    </View>)}
    {note ? <View accessibilityLiveRegion="polite" style={[ui.row, {gap: 6, paddingHorizontal: 4}]}>
      <Icon name={steering ? 'send' : queued.length ? 'clock' : 'check'} size={14} color={steering ? ink.run : ink.muted}/>
      <Text numberOfLines={1} style={[type(12.5, 'regular', steering ? ink.run : ink.muted, 1.3), {flexShrink: 1}]}>{note}</Text>
    </View> : null}
  </View>;
}

function QuestionCard({question, busy, onAnswer}: {question: PendingQuestion; busy: boolean; onAnswer: (q: PendingQuestion, ids: string[], note: string) => void}) {
  const [picked, setPicked] = useState<string[]>([]);
  const [note, setNote] = useState('');
  const toggle = (id: string) => setPicked(current => question.multiSelect
    ? current.includes(id) ? current.filter(x => x !== id) : [...current, id] : [id]);
  return <View style={[styles.agentCard, {marginTop: 14}]}>
    <View style={styles.ask}>
      <View style={[ui.row, {gap: 6}]}>
        <Icon name="question" size={16} color={ink.orangeInk}/>
        <Text style={type(12.5, 'medium', ink.orangeInk, 1.3)}>{question.multiSelect ? 'Asks · choose any' : 'Asks'}</Text>
      </View>
      <Text style={[type(15, 'regular', '#2A2622', 1.4), {marginTop: 6}]}>{question.text}</Text>
    </View>
    {question.options.map(option => {
      const on = picked.includes(option.id);
      return <Pressable key={option.id} accessibilityRole={question.multiSelect ? 'checkbox' : 'radio'} accessibilityState={{checked: on}}
        onPress={() => toggle(option.id)} style={[styles.option, on && styles.optionOn]}>
        <View style={[question.multiSelect ? styles.checkbox : styles.radio, on && styles.markOn]}>
          {on ? <Icon name="check" size={12} color="#FFFFFF" strokeWidth={2.6}/> : null}
        </View>
        <View style={{flex: 1}}>
          <Text style={type(15, 'regular', ink.primary, 1.35)}>{option.label}</Text>
          {option.description ? <Text style={type(12.5, 'regular', ink.muted, 1.35)}>{option.description}</Text> : null}
        </View>
      </Pressable>;
    })}
    <TextInput value={note} onChangeText={setNote} placeholder={question.options.length ? 'Add a note (optional)' : 'Your answer'}
      placeholderTextColor={ink.tertiary} multiline style={[type(15, 'regular', ink.primary, 1.4), styles.note]} accessibilityLabel="Answer note"/>
    <PillButton label="Send answer" busy={busy} disabled={question.options.length ? !picked.length : !note.trim()}
      onPress={() => onAnswer(question, picked, note)} style={{marginTop: 10}}/>
  </View>;
}

const styles = StyleSheet.create({
  head: {flexDirection: 'row', alignItems: 'center', gap: 8, minHeight: 58, paddingTop: 4, paddingBottom: 4, paddingLeft: 12, paddingRight: 6},
  title: {flex: 1, minWidth: 0, paddingHorizontal: 4, paddingVertical: 3, borderRadius: 12},
  titleCard: {position: 'absolute', left: 12, right: 12, paddingTop: 16, paddingHorizontal: 16, paddingBottom: 14, borderRadius: 24,
    backgroundColor: 'rgba(255,255,255,0.985)', shadowColor: '#14202D', shadowOpacity: 0.24, shadowRadius: 24, shadowOffset: {width: 0, height: 12}, elevation: 12},
  titleField: {marginTop: 10, minHeight: 72, maxHeight: 140, paddingHorizontal: 14, paddingVertical: 12, borderRadius: 16, backgroundColor: '#F1F3F6',
    textAlignVertical: 'top'},
  path: {paddingTop: 8, paddingHorizontal: 12, paddingBottom: 6},
  menuDivider: {height: 1, marginVertical: 4, marginHorizontal: 10, backgroundColor: 'rgba(0,0,0,0.06)'},
  chips: {flexDirection: 'row', alignItems: 'center', gap: 6, paddingHorizontal: 16, paddingTop: 2, paddingBottom: 8},
  chip: {flexDirection: 'row', alignItems: 'center', gap: 5, height: 32, paddingLeft: 9, paddingRight: 10, borderRadius: 16, backgroundColor: 'rgba(255,255,255,0.62)'},
  chipAuto: {backgroundColor: 'rgba(226,240,230,0.9)'},
  system: {textAlign: 'center', marginTop: 14, marginHorizontal: 12},
  steps: {marginTop: 14, paddingVertical: 8, paddingHorizontal: 12, borderRadius: 18, backgroundColor: 'rgba(255,255,255,0.55)',
    borderWidth: 1, borderColor: 'rgba(255,255,255,0.6)'},
  stepIcon: {width: 20, height: 20, alignItems: 'center', justifyContent: 'center'},
  queued: {flexDirection: 'row', alignItems: 'center', gap: 8, minHeight: 36, paddingHorizontal: 12, borderRadius: 14, backgroundColor: 'rgba(18,20,18,0.05)'},
  queuedFailed: {backgroundColor: '#FBEAE7'},
  feed: {paddingHorizontal: 16, paddingTop: 4, paddingBottom: 24},
  userBubble: {alignSelf: 'flex-end', maxWidth: '86%', marginTop: 6, paddingHorizontal: 16, paddingVertical: 12, borderRadius: 22, borderBottomRightRadius: 6,
    backgroundColor: 'rgba(255,255,255,0.82)'},
  userTime: {alignSelf: 'flex-end', marginTop: 6, marginRight: 6},
  messageImage: {width: 132, height: 132, borderRadius: 14, backgroundColor: 'rgba(0,0,0,0.06)'},
  agentCard: {marginTop: 8, padding: 16, borderRadius: 24, backgroundColor: 'rgba(255,255,255,0.74)', borderWidth: 1, borderColor: 'rgba(255,255,255,0.7)'},
  changes: {marginTop: 6, borderRadius: 18, backgroundColor: 'rgba(232,237,244,0.8)', overflow: 'hidden'},
  tests: {flexDirection: 'row', alignItems: 'center', gap: 8, marginTop: 6, paddingHorizontal: 14, paddingVertical: 10,
    borderTopWidth: StyleSheet.hairlineWidth, borderTopColor: 'rgba(0,0,0,0.08)'},
  ask: {paddingHorizontal: 14, paddingVertical: 12, borderRadius: 16, backgroundColor: ink.askFill},
  option: {flexDirection: 'row', alignItems: 'center', gap: 12, marginTop: 8, paddingHorizontal: 12, paddingVertical: 10, borderRadius: 14, backgroundColor: 'rgba(0,0,0,0.04)'},
  optionOn: {backgroundColor: 'rgba(0,0,0,0.08)'},
  radio: {width: 20, height: 20, borderRadius: 10, borderWidth: 1.5, borderColor: 'rgba(0,0,0,0.32)', alignItems: 'center', justifyContent: 'center'},
  checkbox: {width: 20, height: 20, borderRadius: 6, borderWidth: 1.5, borderColor: 'rgba(0,0,0,0.32)', alignItems: 'center', justifyContent: 'center'},
  markOn: {backgroundColor: '#1B1B1B', borderColor: '#1B1B1B'},
  note: {marginTop: 10, minHeight: 44, paddingHorizontal: 14, paddingVertical: 10, borderRadius: 14, backgroundColor: 'rgba(0,0,0,0.04)'},
  dock: {marginHorizontal: 12, marginBottom: 8, paddingTop: 10, paddingBottom: 8, paddingLeft: 12, paddingRight: 10, borderRadius: 28,
    backgroundColor: 'rgba(255,255,255,0.9)', borderWidth: 1, borderColor: 'rgba(255,255,255,0.9)',
    shadowColor: '#283E60', shadowOpacity: 0.18, shadowRadius: 24, shadowOffset: {width: 0, height: 10}, elevation: 6},
  input: {minHeight: 44, maxHeight: 140, paddingHorizontal: 4, paddingTop: 8, paddingBottom: 10},
  thumb: {width: 56, height: 56, borderRadius: 12, backgroundColor: 'rgba(0,0,0,0.06)'},
  thumbRemove: {position: 'absolute', top: -6, right: -6, width: 22, height: 22, borderRadius: 11, backgroundColor: '#1B1B1B', alignItems: 'center', justifyContent: 'center'},
  modelPill: {flexDirection: 'row', alignItems: 'center', gap: 6, height: 40, paddingLeft: 9, paddingRight: 10, borderRadius: 20,
    backgroundColor: 'rgba(18,20,18,0.05)', flexShrink: 1, minWidth: 0},
  send: {width: 40, height: 40, borderRadius: 20, alignItems: 'center', justifyContent: 'center', backgroundColor: 'rgba(18,20,18,0.08)'},
  menu: {position: 'absolute', right: 10, width: 262, padding: 6, borderRadius: 22, backgroundColor: 'rgba(255,255,255,0.985)',
    shadowColor: '#14202D', shadowOpacity: 0.24, shadowRadius: 24, shadowOffset: {width: 0, height: 12}, elevation: 12},
  menuItem: {flexDirection: 'row', alignItems: 'center', gap: 12, minHeight: 46, paddingHorizontal: 12, borderRadius: 14},
});
