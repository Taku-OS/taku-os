/**
 * My projects' bottom sheets (Direction A): Changes (git diff), Model / Reasoning / Speed /
 * Permissions, Decline with a reason, and New session. Each sheet is two layers that move on their own: the scrim stays put and only fades,
 * the white body slides up from the bottom edge and back down before the sheet disappears. The
 * body follows a drag on its handle and the scrim fades with it.
 */
import React, {useContext, useEffect, useMemo, useRef, useState} from 'react';
import {
  ActivityIndicator, Animated, BackHandler, Easing, Keyboard, Linking, Modal, PanResponder, Pressable, ScrollView, StyleSheet, Text, TextInput, View, useWindowDimensions,
  type DimensionValue,
} from 'react-native';
import {useSafeAreaInsets} from 'react-native-safe-area-context';
import {
  effortLabel, fullModelName, providerName, speedLabel,
  type BridgeProject, type Capabilities, type DiffFile, type PendingApproval, type Provider, type SessionDetail,
} from './contract.ts';
import {diffLineText, diffWidths, modelChoices, permissionChoices} from './presentation.ts';
import {actionError} from './errors.ts';
import {Icon, ProviderTile, type IconName} from './icons';
import {approvalClass, type ModelChoice, type SessionGrant} from './runtime.ts';
import {steward, useSteward} from './store.ts';
import {DiffNumbers, IconButton, Notice, PillButton, ink, type, ui} from './ui';
import {stewardStyles} from './palette.ts';

const MAX_LINES_PER_FILE = 400;

/** v4 sheet motion: the scrim fades in place, the body travels on its own curve. */
export const SHEET_MOTION = {
  scrimIn: 200, scrimOut: 200, bodyIn: 440, bodyOut: 260,
  /** Release past this drag (dp), or faster than [closeVelocity], closes the sheet. */
  closeDistance: 110, closeVelocity: 0.55,
} as const;
const SHEET_IN = Easing.bezier(0.32, 0.72, 0, 1);
const SHEET_OUT = Easing.bezier(0.4, 0, 0.9, 0.55);

// Session sheets share their activity's window so Android can destroy both together.
export const InWindowSheets = React.createContext(false);

/** Whether a handle drag that ended at [dy] with [vy] closes the sheet. */
export function dragCloses(dy: number, vy: number): boolean {
  return dy > SHEET_MOTION.closeDistance || vy > SHEET_MOTION.closeVelocity;
}

export function Sheet({visible, onClose, top, maxHeight, header, children}: {
  visible: boolean; onClose: () => void; top?: number; maxHeight?: DimensionValue; header?: React.ReactNode; children: React.ReactNode;
}) {
  const insets = useSafeAreaInsets();
  const {height: screen} = useWindowDimensions();
  const inWindow = useContext(InWindowSheets);
  const [mounted, setMounted] = useState(visible);
  if (visible && !mounted) setMounted(true);
  const [scrim] = useState(() => new Animated.Value(0));
  const [lift] = useState(() => new Animated.Value(screen));
  const bodyHeight = useRef(screen);
  const closing = useRef(onClose);
  useEffect(() => { closing.current = onClose; });
  useEffect(() => {
    if (!mounted || !inWindow) return;
    const back = BackHandler.addEventListener('hardwareBackPress', () => {
      closing.current();
      return true;
    });
    return () => back.remove();
  }, [inWindow, mounted]);
  useEffect(() => {
    if (!mounted) return;
    if (inWindow) Keyboard.dismiss();
    if (visible) {
      lift.setValue(bodyHeight.current + 30);
      scrim.setValue(0);
    }
    const motion = Animated.parallel([
      Animated.timing(scrim, {toValue: visible ? 1 : 0, duration: visible ? SHEET_MOTION.scrimIn : SHEET_MOTION.scrimOut,
        easing: Easing.out(Easing.quad), useNativeDriver: true}),
      Animated.timing(lift, {toValue: visible ? 0 : bodyHeight.current + 30, duration: visible ? SHEET_MOTION.bodyIn : SHEET_MOTION.bodyOut,
        easing: visible ? SHEET_IN : SHEET_OUT, useNativeDriver: true}),
    ]);
    motion.start(({finished}) => { if (finished && !visible) setMounted(false); });
    return () => motion.stop();
  }, [inWindow, lift, mounted, scrim, visible]);
  // The responder reads bodyHeight and closing only while a drag runs.
  // eslint-disable-next-line react-hooks/refs
  const drag = useMemo(() => PanResponder.create({
    onStartShouldSetPanResponder: () => true,
    onMoveShouldSetPanResponder: (_e, g) => Math.abs(g.dy) > 4,
    onPanResponderTerminationRequest: () => false,
    onPanResponderGrant: () => { lift.stopAnimation(); scrim.stopAnimation(); },
    onPanResponderMove: (_e, g) => {
      const dy = g.dy > 0 ? g.dy : g.dy * 0.16;
      lift.setValue(dy);
      scrim.setValue(Math.max(0, 1 - Math.max(0, dy) / bodyHeight.current));
    },
    onPanResponderRelease: (_e, g) => {
      if (dragCloses(g.dy, g.vy)) { closing.current(); return; }
      Animated.parallel([
        Animated.timing(lift, {toValue: 0, duration: 300, easing: SHEET_IN, useNativeDriver: true}),
        Animated.timing(scrim, {toValue: 1, duration: 200, useNativeDriver: true}),
      ]).start();
    },
    onPanResponderTerminate: () => {
      Animated.parallel([
        Animated.timing(lift, {toValue: 0, duration: 300, easing: SHEET_IN, useNativeDriver: true}),
        Animated.timing(scrim, {toValue: 1, duration: 200, useNativeDriver: true}),
      ]).start();
    },
  }), [lift, scrim]);
  if (!mounted) return null;
  const content = <View style={[sheet.fill, inWindow && sheet.inWindow]} accessibilityViewIsModal={inWindow}>
      {/* Layer 1: the scrim, fixed full screen, only its opacity changes. */}
      <Animated.View style={[sheet.scrim, {opacity: scrim}]}>
        <Pressable style={StyleSheet.absoluteFill} onPress={onClose} accessibilityLabel="Close"/>
      </Animated.View>
      {/* Layer 2: the white body, sliding on its own. */}
      <Animated.View onLayout={e => { bodyHeight.current = e.nativeEvent.layout.height; }}
        style={[sheet.body, top !== undefined && {top: top + insets.top, bottom: 0, position: 'absolute', left: 0, right: 0}, maxHeight !== undefined && {maxHeight},
          {paddingBottom: Math.max(insets.bottom, 16), transform: [{translateY: lift}]}]}>
        {/* The handle and the title drag the body; the scrim follows. */}
        <View {...drag.panHandlers} style={sheet.handle}>
          <View accessibilityLabel="Drag down to close" style={sheet.grab}/>
          {header}
        </View>
        {children}
      </Animated.View>
    </View>;
  if (inWindow) return content;
  return <Modal visible transparent animationType="none" onRequestClose={onClose} statusBarTranslucent navigationBarTranslucent>
    {content}
  </Modal>;
}

export function SheetTitle({title, detail, mono, onClose}: {title: string; detail?: string; mono?: boolean; onClose: () => void}) {
  return <View style={[ui.row, {gap: 10, paddingHorizontal: 4, paddingBottom: 12}]}>
    <View style={{flex: 1, minWidth: 0}}>
      <Text style={type(22, 'display', ink.primary, 1.15)}>{title}</Text>
      {detail ? <Text numberOfLines={1} style={type(13, mono ? 'mono' : 'regular', ink.muted, 1.4)}>{detail}</Text> : null}
    </View>
    <IconButton icon="close" label="Close" onPress={onClose}/>
  </View>;
}

// ---- Changes ------------------------------------------------------------------------------

/** The file's hunks cut to [MAX_LINES_PER_FILE] lines in total; a long file counts the lines left out. */
function visibleHunks(file: DiffFile): DiffFile['hunks'] {
  const out: DiffFile['hunks'] = [];
  let left = MAX_LINES_PER_FILE;
  for (const hunk of file.hunks) {
    if (left <= 0) break;
    out.push({...hunk, lines: hunk.lines.slice(0, left)});
    left -= Math.min(left, hunk.lines.length);
  }
  return out;
}

function FileDiff({file, open, onToggle, width}: {file: DiffFile; open: boolean; onToggle: () => void; width: number}) {
  const hunks = useMemo(() => visibleHunks(file), [file]);
  const widths = useMemo(() => diffWidths(hunks, width), [hunks, width]);
  const hidden = file.hunks.reduce((n, h) => n + h.lines.length, 0) - MAX_LINES_PER_FILE;
  return <View style={diff.file}>
    <Pressable accessibilityRole="button" accessibilityState={{expanded: open}} accessibilityLabel={`${file.path}, ${file.added} added, ${file.removed} removed`}
      onPress={onToggle} style={diff.fileHead}>
      <Icon name={open ? 'chevronDown' : 'chevronRight'} size={16} color={ink.muted}/>
      <Text numberOfLines={1} ellipsizeMode="head" style={[type(12.5, 'mono', ink.primary, 1.3), {flex: 1}]}>{file.path}</Text>
      <DiffNumbers added={file.added} removed={file.removed} size={12}/>
    </Pressable>
    {/* Every row gets the file's full width, so a long line scrolls sideways in one piece. */}
    {open ? file.hunks.length ? <ScrollView horizontal nestedScrollEnabled directionalLockEnabled showsHorizontalScrollIndicator={widths.row > width}
      persistentScrollbar={widths.row > width} overScrollMode="never">
      <View style={{width: widths.row}}>
        {hunks.map((hunk, index) => {
          return <View key={index} style={diff.hunk}>
            {hunk.header ? <Text style={[type(11.5, 'mono', ink.hunkText, 1.6), diff.hunkHead]}>{hunk.header}</Text> : null}
            {hunk.lines.map((line, row) => <View key={row} style={[diff.line, {width: widths.row}, line.kind === 'add' && diff.add, line.kind === 'del' && diff.del]}>
              <Text style={[type(11.5, 'mono', ink.muted, 1.6), diff.number, {width: widths.number}]}>{line.newLine ?? line.oldLine ?? ''}</Text>
              <Text style={[type(11.5, 'mono', line.kind === 'add' ? ink.addText : line.kind === 'del' ? ink.errorText : ink.primary, 1.6), diff.sign]}>
                {line.kind === 'add' ? '+' : line.kind === 'del' ? '−' : ' '}
              </Text>
              <Text style={[type(11.5, 'mono', line.kind === 'add' ? ink.addText : line.kind === 'del' ? ink.errorText : ink.primary, 1.6), diff.code,
                {width: widths.row - widths.number - 14}]}>{diffLineText(line.text)}</Text>
            </View>)}
          </View>;
        })}
        {hidden > 0 ? <Text style={[type(12, 'mono', ink.muted, 1.4), {padding: 12}]}>{`${hidden} more ${hidden === 1 ? 'line' : 'lines'}`}</Text> : null}
      </View>
    </ScrollView> : <Text style={[type(12.5, 'regular', ink.muted, 1.4), {paddingHorizontal: 14, paddingBottom: 12}]}>No line changes</Text>
      : null}
  </View>;
}

export function DiffSheet({visible, onClose, detail, onAskForChanges}: {
  visible: boolean; onClose: () => void; detail: SessionDetail | null; onAskForChanges: () => void;
}) {
  const {width} = useWindowDimensions();
  const [closed, setClosed] = useState<Record<string, boolean>>({});
  const session = detail?.session;
  const files = detail?.diff?.files ?? [];
  const added = files.reduce((n, f) => n + f.added, 0) || session?.diffStat?.added || 0;
  const removed = files.reduce((n, f) => n + f.removed, 0) || session?.diffStat?.removed || 0;
  const count = files.length || session?.diffStat?.files || 0;
  const branch = detail?.diff?.branch || session?.branch || '';
  const base = detail?.diff?.baseBranch;
  return <Sheet visible={visible} onClose={onClose} top={44}
    header={<SheetTitle title="Changes" detail={branch ? `${branch}${base ? ` → ${base}` : ''}` : undefined} mono onClose={onClose}/>}>
    <View style={[ui.row, {gap: 10, paddingHorizontal: 4, paddingBottom: 12}]}>
      <Text style={type(13, 'mono', ink.muted, 1.3)}>{`${count === 1 ? '1 file' : `${count} files`} · `}</Text>
      <DiffNumbers added={added} removed={removed} size={13}/>
      <View style={{flex: 1}}/>
      {session?.testSummary ? <View style={[ui.row, {gap: 6}]}>
        <Icon name="checkCircle" size={18} color={ink.okInk}/>
        <Text style={type(13.5, 'regular', ink.okInk, 1.3)}>{session.testSummary}</Text>
      </View> : null}
    </View>
    <ScrollView style={{flex: 1}} contentContainerStyle={{paddingBottom: 96}}>
      {files.length ? files.map((file, index) => <FileDiff key={file.path} file={file} width={width - 32}
        open={!(closed[file.path] ?? index > 0)} onToggle={() => setClosed(c => ({...c, [file.path]: !(c[file.path] ?? index > 0)}))}/>)
        : <Text style={[type(14, 'regular', ink.secondary, 1.45), {padding: 8}]}>
          {count ? 'Line changes not loaded yet' : 'No changes yet'}
        </Text>}
    </ScrollView>
    <View style={diff.foot}>
      <PillButton label="Ask for changes" variant="secondary" onPress={onAskForChanges} style={{flex: 1}}/>
      {session?.prUrl ? <PillButton label={`Open ${session.prLabel || 'PR'}`} trailing="arrowUpRight" style={{flex: 1}}
        onPress={() => { void Linking.openURL(session.prUrl).catch(() => {}); }}/> : <PillButton label="Done" onPress={onClose} style={{flex: 1}}/>}
    </View>
  </Sheet>;
}

// ---- Model --------------------------------------------------------------------------------

/** One-line segmented control; the label (and an optional glyph) says it all. */
function Segments({items, value, onChange}: {items: {id: string; label: string; icon?: IconName}[]; value: string; onChange: (id: string) => void}) {
  return <View style={model.seg}>
    {items.map(item => {
      const on = item.id === value;
      return <Pressable key={item.id} accessibilityRole="radio" accessibilityState={{selected: on}} accessibilityLabel={item.label}
        onPress={() => onChange(item.id)} style={[model.segItem, on && model.segOn]}>
        {item.icon ? <Icon name={item.icon} size={14} color={on ? ink.onInverse : ink.chipText} strokeWidth={2}/> : null}
        <Text numberOfLines={1} style={[type(13, 'regular', on ? ink.onInverse : ink.chipText, 1.2), model.segmentText]}>{item.label}</Text>
      </Pressable>;
    })}
  </View>;
}

/** Fast carries a bolt, so Speed reads at a glance. */
export const speedIcon = (id: string): IconName | undefined => id.toLowerCase() === 'fast' ? 'bolt' : undefined;

export function ModelSheet({visible, onClose, detail, computerName, choice, onChange, mode, onMode, grant, onRevoke}: {
  visible: boolean; onClose: () => void; detail: SessionDetail | null; computerName: string; choice: ModelChoice; onChange: (choice: ModelChoice) => void;
  mode: string; onMode: (mode: string) => void; grant?: SessionGrant; onRevoke: () => void;
}) {
  if (!detail) return null;
  const {session} = detail;
  const caps: Capabilities = detail.capabilities;
  const models = modelChoices(session.provider, caps.models, session.model, choice.model);
  // The sheet names each model in full ("Claude Opus 5.5"); only the composer pill shortens it.
  const labels = new Map(caps.models.map(item => [item.id, item.label]));
  const efforts = caps.reasoningEfforts.length ? caps.reasoningEfforts : choice.reasoningEffort ? [{id: choice.reasoningEffort, label: effortLabel(choice.reasoningEffort), detail: ''}] : [];
  const speeds = (caps.speeds.length ? caps.speeds : choice.speed ? [{id: choice.speed, label: speedLabel(choice.speed), detail: ''}] : [])
    .map(item => ({...item, icon: speedIcon(item.id)}));
  const permissions = permissionChoices(caps, mode);
  return <Sheet visible={visible} onClose={onClose} maxHeight="92%" header={<SheetTitle title="Model" onClose={onClose}/>}>
    <ScrollView style={{flexShrink: 1}} showsVerticalScrollIndicator={false}>
    <View style={model.group}>
      {models.map((item, index) => {
        const on = item.id === choice.model;
        return <Pressable key={item.id} accessibilityRole="radio" accessibilityState={{selected: on}} accessibilityHint={item.detail || undefined}
          onPress={() => onChange({...choice, model: item.id})} style={[model.row, index > 0 && model.divider]}>
          <ProviderTile provider={session.provider} size={32}/>
          <View style={{flex: 1, minWidth: 0}}>
            <Text numberOfLines={1} style={type(15, 'medium', ink.primary, 1.3)}>{fullModelName(labels.get(item.id) || item.label)}</Text>
            <Text numberOfLines={1} style={type(13, 'regular', ink.muted, 1.35)}>{`${providerName(session.provider)} · ${computerName}`}</Text>
          </View>
          {on ? <Icon name="check" size={20}/> : null}
        </Pressable>;
      })}
      {!models.length ? <Text style={[type(14, 'regular', ink.secondary, 1.4), {padding: 14}]}>No models listed</Text> : null}
    </View>
    {efforts.length ? <>
      <Text style={[type(13, 'regular', ink.muted, 1.3), model.label]}>Reasoning</Text>
      <Segments items={efforts} value={choice.reasoningEffort} onChange={id => onChange({...choice, reasoningEffort: id})}/>
    </> : null}
    {speeds.length ? <>
      <Text style={[type(13, 'regular', ink.muted, 1.3), model.label]}>Speed</Text>
      <Segments items={speeds} value={choice.speed} onChange={id => onChange({...choice, speed: id})}/>
    </> : null}
    <Text style={[type(13, 'regular', ink.muted, 1.3), model.label]}>Permissions</Text>
    <Segments items={permissions.items} value={permissions.selected} onChange={onMode}/>
    {grant?.labels.length ? <View style={[model.group, model.grant]}>
      <Icon name="shield" size={18} color={ink.okInk}/>
      <View style={{flex: 1, minWidth: 0}}>
        <Text style={type(13.5, 'medium', ink.primary, 1.3)}>Allowed for this session</Text>
        <Text numberOfLines={2} style={type(12.5, 'mono', ink.muted, 1.4)}>{grant.labels.join(', ')}</Text>
      </View>
      <PillButton label="Stop" variant="secondary" size="sm" onPress={onRevoke}/>
    </View> : null}
    </ScrollView>
  </Sheet>;
}

// ---- Decline with a reason ----------------------------------------------------------------

const DECLINE_REASONS = ['Not this command', 'Try a safer way', 'Ask me first'];

/** Decline, optionally with a reason the agent receives. */
export function DeclineSheet({approval, onClose, onDecline}: {
  approval: PendingApproval | null; onClose: () => void; onDecline: (reason: string) => Promise<void>;
}) {
  const [reason, setReason] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [shownFor, setShownFor] = useState<string | null>(null);
  // Each request starts from an empty reason.
  if ((approval?.id ?? null) !== shownFor) {
    setShownFor(approval?.id ?? null);
    if (approval) { setReason(''); setError(''); setBusy(false); }
  }
  const submit = async () => {
    setBusy(true); setError('');
    try { await onDecline(reason.trim()); onClose(); } catch (e) { setError(actionError(e)); } finally { setBusy(false); }
  };
  return <Sheet visible={!!approval} onClose={onClose} header={<SheetTitle title="Decline" detail={approval?.command || approval?.title || 'This request'}
    mono={!!approval?.command} onClose={onClose}/>}>
    <View style={[ui.row, {gap: 8, flexWrap: 'wrap'}]}>
      {DECLINE_REASONS.map(item => <Pressable key={item} accessibilityRole="button" onPress={() => setReason(item)}
        style={({pressed}) => [decline.chip, (reason === item || pressed) && decline.chipOn]}>
        <Text style={type(13.5, 'regular', reason === item ? ink.onInverse : ink.primary, 1.2)}>{item}</Text>
      </Pressable>)}
    </View>
    <TextInput value={reason} onChangeText={setReason} placeholder="Reason (optional)" placeholderTextColor={ink.tertiary} multiline maxLength={2000}
      accessibilityLabel="Reason for declining" style={[type(15, 'regular', ink.primary, 1.4), decline.field]}/>
    {error ? <Text style={[type(13, 'regular', ink.del, 1.35), {marginTop: 8, marginHorizontal: 4}]}>{error}</Text> : null}
    <View style={[ui.row, {gap: 8, marginTop: 14}]}>
      <PillButton label="Cancel" variant="secondary" onPress={onClose} style={{flex: 1}}/>
      <PillButton label={reason.trim() ? 'Decline and send' : 'Decline'} busy={busy} onPress={() => { void submit(); }} style={{flex: 1}}/>
    </View>
  </Sheet>;
}

/** "Allow `npm test` for this session" for the session page's approval card. */
export function allowSessionLabel(approval: PendingApproval): string {
  const kind = approvalClass(approval);
  return kind?.id.startsWith('command:') ? `Allow ${kind.label} for this session` : 'Allow for this session';
}

// ---- New session --------------------------------------------------------------------------

/**
 * Starts Codex or Claude Code from the phone (`POST /api/sessions`): an online environment (the
 * only one is picked already), one of its shared folders, the agent and the first message. On
 * success the caller opens the new session; on failure the error shows and nothing typed is lost.
 */
export function NewSessionSheet({visible, onClose, onStarted}: {
  visible: boolean; onClose: () => void; onStarted: (computerId: string, sessionId: string) => void;
}) {
  const computers = useSteward(state => state.computers);
  const live = useSteward(state => state.live);
  const [computerId, setComputerId] = useState('');
  const online = computers.filter(c => live[c.computerId]?.online);
  const computer = computers.find(c => c.computerId === computerId) ?? online[0] ?? computers[0];
  const [folders, setFolders] = useState<{computerId: string; list: BridgeProject[]; error: string} | null>(null);
  const [projectId, setProjectId] = useState('');
  const [provider, setProvider] = useState<Provider | ''>('');
  const [text, setText] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [attempt, setAttempt] = useState(0);
  const target = visible ? computer?.computerId ?? '' : '';
  useEffect(() => {
    if (!target) return;
    let current = true;
    steward.projects(target).then(list => { if (current) setFolders({computerId: target, list, error: ''}); },
      e => { if (current) setFolders({computerId: target, list: [], error: actionError(e)}); });
    return () => { current = false; };
  }, [target, attempt]);
  const loaded = folders?.computerId === computer?.computerId ? folders : null;
  const shared = (loaded?.list ?? []).filter(p => p.shared && p.path);
  const project = shared.find(p => p.id === projectId) ?? shared[0];
  const agents = (computer?.agents ?? []).filter(a => a.signedIn).map(a => a.provider);
  const offered: Provider[] = agents.length ? agents : ['codex', 'claude'];
  const agent: Provider = provider && offered.includes(provider) ? provider : project?.provider && offered.includes(project.provider) ? project.provider : offered[0];
  const isOnline = !!computer && !!live[computer.computerId]?.online;
  const canStart = !!computer && !!project && !!text.trim() && !busy;
  const start = async () => {
    if (!computer || !project) return;
    setBusy(true); setError('');
    try {
      const sessionId = await steward.createSession(computer.computerId, {provider: agent, cwd: project.path, text: text.trim()});
      setText('');
      onStarted(computer.computerId, sessionId);
    } catch (e) { setError(actionError(e)); } finally { setBusy(false); }
  };
  return <Sheet visible={visible} onClose={onClose} maxHeight="92%" header={<SheetTitle title="New session" detail={computer ? `${computer.name}${isOnline ? '' : ' · offline'}` : undefined} onClose={onClose}/>}>
    <ScrollView style={{flexShrink: 1}} keyboardShouldPersistTaps="handled" showsVerticalScrollIndicator={false}>
      {computers.length > 1 ? <>
        <Text style={[type(13, 'regular', ink.muted, 1.3), fresh.label]}>Environment</Text>
        <ScrollView horizontal showsHorizontalScrollIndicator={false} contentContainerStyle={{gap: 8}}>
          {computers.map(c => {
            const on = c.computerId === computer?.computerId;
            const up = !!live[c.computerId]?.online;
            return <Pressable key={c.computerId} accessibilityRole="radio" accessibilityState={{selected: on}} onPress={() => { setComputerId(c.computerId); setProjectId(''); }}
              style={[fresh.chip, on && fresh.chipOn]}>
              <Icon name="laptop" size={16} color={on ? ink.onInverseSoft : ink.secondary}/>
              <Text numberOfLines={1} style={type(13.5, 'regular', on ? ink.onInverse : ink.primary, 1.2)}>{c.name}</Text>
              <View style={[fresh.dot, {backgroundColor: up ? ink.ok : on ? ink.onInverseFaint : ink.tertiary}]}/>
            </Pressable>;
          })}
        </ScrollView>
      </> : null}
      {computer && !isOnline ? <View style={{marginTop: 10}}><Notice tone="error" text={`${computer.name} is offline`} action="Retry"
        onAction={() => { void steward.refresh(computer.computerId).catch(() => {}); setAttempt(n => n + 1); }}/></View> : null}
      <Text style={[type(13, 'regular', ink.muted, 1.3), fresh.label]}>Project</Text>
      <View style={model.group}>
        {!loaded ? <ActivityIndicator style={{padding: 16}} color={ink.secondary}/>
          : loaded.error ? <View style={{padding: 10}}><Notice tone="error" text={loaded.error} action="Retry" onAction={() => setAttempt(n => n + 1)}/></View>
          : !shared.length ? <Text style={[type(14, 'regular', ink.secondary, 1.4), {padding: 14}]}>No shared folders yet</Text>
          : shared.map((item, index) => {
            const on = item.id === project?.id;
            return <Pressable key={item.id} accessibilityRole="radio" accessibilityState={{selected: on}} onPress={() => setProjectId(item.id)}
              style={[model.row, {minHeight: 54}, index > 0 && {borderTopWidth: StyleSheet.hairlineWidth, borderTopColor: ink.line}]}>
              <Icon name="folder" size={20} color={ink.secondary}/>
              <View style={{flex: 1, minWidth: 0}}>
                <Text numberOfLines={1} style={type(14.5, 'medium', ink.primary, 1.3)}>{item.name}</Text>
                <Text numberOfLines={1} ellipsizeMode="head" style={type(12, 'mono', ink.muted, 1.35)}>{item.path}</Text>
              </View>
              {on ? <Icon name="check" size={20}/> : null}
            </Pressable>;
          })}
      </View>
      <Text style={[type(13, 'regular', ink.muted, 1.3), fresh.label]}>Agent</Text>
      <View style={model.seg}>
        {offered.map(id => {
          const on = id === agent;
          return <Pressable key={id} accessibilityRole="radio" accessibilityState={{selected: on}} accessibilityLabel={providerName(id)}
            onPress={() => setProvider(id)} style={[model.segItem, {flexDirection: 'row', gap: 8}, on && model.segOn]}>
            <ProviderTile provider={id} size={22}/>
            <Text style={type(14, 'regular', on ? ink.onInverse : ink.chipText, 1.2)}>{providerName(id)}</Text>
          </Pressable>;
        })}
      </View>
    </ScrollView>
    <TextInput value={text} onChangeText={setText} multiline placeholder={`What should ${providerName(agent)} do?`} placeholderTextColor={ink.tertiary}
      accessibilityLabel="First message" maxLength={120_000} style={[type(15.5, 'regular', ink.primary, 1.4), fresh.input]}/>
    {error ? <Text style={[type(13, 'regular', ink.del, 1.35), {marginTop: 8, marginHorizontal: 4}]}>{error}</Text> : null}
    <PillButton label="Start session" icon="send" busy={busy} disabled={!canStart} onPress={() => { void start(); }} style={{marginTop: 12}}/>
  </Sheet>;
}

const sheet = stewardStyles(() => StyleSheet.create({
  fill: {flex: 1, justifyContent: 'flex-end'},
  inWindow: {...StyleSheet.absoluteFill, zIndex: 10},
  scrim: {position: 'absolute', top: 0, left: 0, right: 0, bottom: 0, backgroundColor: ink.scrim},
  body: {paddingHorizontal: 16, borderTopLeftRadius: 30, borderTopRightRadius: 30, backgroundColor: ink.sheet,
    shadowColor: '#14202D', shadowOpacity: 0.2, shadowRadius: 24, shadowOffset: {width: 0, height: -6}, elevation: 16},
  handle: {paddingTop: 10},
  grab: {width: 36, height: 5, borderRadius: 4, alignSelf: 'center', marginBottom: 12, backgroundColor: ink.switchOff},
}));

const diff = stewardStyles(() => StyleSheet.create({
  file: {borderRadius: 18, backgroundColor: ink.tile, overflow: 'hidden', marginBottom: 8},
  fileHead: {flexDirection: 'row', alignItems: 'center', gap: 8, minHeight: 48, paddingLeft: 14, paddingRight: 12},
  hunk: {borderTopWidth: StyleSheet.hairlineWidth, borderTopColor: ink.edge},
  hunkHead: {paddingHorizontal: 14, paddingVertical: 4, backgroundColor: ink.hunkFill, flexShrink: 0},
  line: {flexDirection: 'row'},
  add: {backgroundColor: ink.addFill},
  del: {backgroundColor: ink.errorFill},
  number: {textAlign: 'right', paddingRight: 8, flexShrink: 0},
  sign: {width: 14, flexShrink: 0},
  code: {flexShrink: 0, paddingRight: 12},
  foot: {position: 'absolute', left: 0, right: 0, bottom: 0, flexDirection: 'row', gap: 8, paddingHorizontal: 16, paddingTop: 12, paddingBottom: 28,
    backgroundColor: ink.sheetFoot},
}));

const decline = stewardStyles(() => StyleSheet.create({
  chip: {minHeight: 36, paddingHorizontal: 14, borderRadius: 18, alignItems: 'center', justifyContent: 'center', backgroundColor: ink.tile,
    borderWidth: 1, borderColor: ink.line},
  chipOn: {backgroundColor: ink.inverse, borderColor: ink.inverse},
  field: {marginTop: 12, minHeight: 84, maxHeight: 160, paddingHorizontal: 14, paddingVertical: 12, borderRadius: 16, backgroundColor: ink.tile,
    textAlignVertical: 'top'},
}));

const fresh = stewardStyles(() => StyleSheet.create({
  label: {marginTop: 14, marginBottom: 8, marginHorizontal: 6},
  chip: {flexDirection: 'row', alignItems: 'center', gap: 7, height: 38, paddingLeft: 11, paddingRight: 13, borderRadius: 19, backgroundColor: ink.tile},
  chipOn: {backgroundColor: ink.inverse},
  dot: {width: 6, height: 6, borderRadius: 3},
  input: {marginTop: 14, minHeight: 88, maxHeight: 180, paddingHorizontal: 14, paddingVertical: 12, borderRadius: 18, backgroundColor: ink.tile,
    textAlignVertical: 'top'},
}));

const model = stewardStyles(() => StyleSheet.create({
  group: {borderRadius: 20, backgroundColor: ink.tile, overflow: 'hidden'},
  row: {flexDirection: 'row', alignItems: 'center', gap: 12, minHeight: 60, paddingVertical: 8, paddingHorizontal: 14},
  divider: {borderTopWidth: StyleSheet.hairlineWidth, borderTopColor: ink.line},
  label: {marginTop: 14, marginBottom: 6, marginHorizontal: 6},
  seg: {flexDirection: 'row', padding: 4, gap: 4, borderRadius: 16, backgroundColor: ink.tile},
  segItem: {flex: 1, flexDirection: 'row', gap: 5, minHeight: 44, borderRadius: 12, alignItems: 'center', justifyContent: 'center', paddingVertical: 4},
  segOn: {backgroundColor: ink.segmentOn},
  segmentText: {textAlign: 'center'},
  grant: {flexDirection: 'row', alignItems: 'center', gap: 8, marginTop: 8, paddingVertical: 6, paddingHorizontal: 10},
}));
