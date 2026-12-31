/**
 * My projects v4 pieces shared by the Panel: the swipeable rows of Needs you, Recent and Settled,
 * the Needs you accordion (an approval, question, failed run or unread session opens in place
 * into its full card), the glass trays of separate rounded session tiles that scroll on their own,
 * the Undo bar and the long-press menu with Rename.
 */
import {approvalClass} from './runtime.ts';
import React, {useEffect, useMemo, useRef, useState} from 'react';
import {
  ActivityIndicator, Animated, Easing, Modal, PanResponder, Platform, Pressable, ScrollView, StyleSheet, Text, TextInput, View,
  type LayoutChangeEvent, type NativeScrollEvent, type NativeSyntheticEvent,
} from 'react-native';
import Svg, {Defs, LinearGradient, Rect, Stop} from 'react-native-svg';
import * as Haptics from 'expo-haptics';
import {providerName, type PendingApproval, type PendingQuestion} from './contract.ts';
import {Icon, ProviderTile, type IconName} from './icons';
import {openSessionPage} from './native.ts';
import {useReducedMotion} from '../hooks/useReducedMotion';
import {FadeIn} from './Motion';
import {MOTION, playMotion} from './motionPlan.ts';
import {DeclineSheet} from './SessionSheets';
import {
  ago, approvalMeta, clampTrayOffset, cleanTitle, needDot, needKind, needLine, rowDetail, sessionKey, settledLabel, showBottomFade,
  SWIPE, TILE, UNDO_HEIGHT, type NeedKind, type ScopedSession,
} from './presentation.ts';
import {steward, useSteward} from './store.ts';
import {rowPanHandlers} from './rowGesture.ts';
import {actionError} from './errors.ts';
import {DiffNumbers, PillButton, ink, type, ui} from './ui';
import {pick, stewardStyles} from './palette.ts';

export function useNow(intervalMs = 30_000): number {
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    const timer = setInterval(() => setNow(Date.now()), intervalMs);
    return () => clearInterval(timer);
  }, [intervalMs]);
  return now;
}

export {actionError};

/** v4 tokens beyond the shared ink. */
export const v4 = stewardStyles(() => pick({
  apricot: ['#FBF2EB', '#33291F'], errFill: ['#FBECE9', '#3C2320'], errInk: ['#8A2A1B', '#FFB3A4'], readFill: ['#F2F4F7', '#303236'],
  stone: ['#77716A', '#77716A'], restore: ['#5F7A92', '#5F7A92'], runFill: ['#E4EDF5', '#22323F'], runInk: ['#2F5873', '#A9D0EC'],
  hair: ['rgba(0,0,0,0.06)', 'rgba(255,255,255,0.1)'], ink3: ['rgba(0,0,0,0.48)', 'rgba(255,255,255,0.58)'], flash: ['#FFF1E8', '#4A3022'],
  tray: ['rgba(255,255,255,0.48)', 'rgba(255,255,255,0.07)'], trayEdge: ['rgba(255,255,255,0.65)', 'rgba(255,255,255,0.1)'],
  tileEdge: ['rgba(15,23,42,0.045)', 'rgba(255,255,255,0.06)'], tileOpenEdge: ['rgba(255,90,31,0.16)', 'rgba(255,90,31,0.4)'],
  mist: ['#EAEFF6', '#2B2F36'],
}));
export const SPRING = Easing.bezier(0.32, 0.72, 0, 1);
export const EASE = Easing.bezier(0.2, 0.8, 0.2, 1);

export type Zone = 'needs' | 'recent' | 'settled';

// ---- Small marks ---------------------------------------------------------------------------

/** A 7 dp dot with a soft 3 dp halo that does not take layout room. */
function HaloDot({color, halo}: {color: string; halo: string}) {
  return <View style={[cards.halo, {backgroundColor: halo}]}><View style={[cards.dot, {backgroundColor: color}]}/></View>;
}

function RunDot() {
  const [pulse] = useState(() => new Animated.Value(1));
  useEffect(() => {
    const loop = Animated.loop(Animated.sequence([
      Animated.timing(pulse, {toValue: 0.35, duration: 800, easing: Easing.inOut(Easing.ease), useNativeDriver: true}),
      Animated.timing(pulse, {toValue: 1, duration: 800, easing: Easing.inOut(Easing.ease), useNativeDriver: true}),
    ]));
    loop.start();
    return () => loop.stop();
  }, [pulse]);
  return <Animated.View style={[cards.dot, {backgroundColor: ink.run, opacity: pulse}]}/>;
}

function BranchLine({project, branch}: {project: string; branch: string}) {
  return <View style={[ui.row, {gap: 6, minWidth: 0}]}>
    {project ? <Text numberOfLines={1} style={[type(13, 'regular', ink.secondary, 1.35), {flexShrink: 1}]}>{project}</Text> : null}
    {project && branch ? <Text style={type(13, 'regular', ink.tertiary, 1.35)}>·</Text> : null}
    {branch ? <View style={[ui.row, {gap: 4, flexShrink: 1}]}>
      <Icon name="branch" size={13} color={ink.secondary} strokeWidth={2}/>
      <Text numberOfLines={1} style={[type(12, 'mono', ink.secondary, 1.35), {flexShrink: 1}]}>{branch}</Text>
    </View> : null}
  </View>;
}

// ---- The swipeable row frame ---------------------------------------------------------------

export interface SwipeState {key: string; zone: Zone}

/**
 * One session tile: its own rounded white square that clips its Settle (Restore in Settled) layer,
 * so a drag clearly left moves only this tile; past [SWIPE.settle] it settles at once; hold for the
 * menu. Vertical drags stay with the tray's own scroll and a rightward drag stays with Home's pager.
 */
function SwipeRow({rowKey, zone, open = false, swipe, setSwipe, enabled = true, flash, onAction, children}: {
  rowKey: string; zone: Zone; open?: boolean; swipe: SwipeState | null; setSwipe: (next: SwipeState | null) => void;
  enabled?: boolean; flash?: number; onAction: () => void; children: React.ReactNode;
}) {
  const [x] = useState(() => new Animated.Value(0));
  const offset = useRef(0);
  const width = useRef(360);
  // Gesture callbacks outlive renders; they read the latest values from this box.
  const live = useRef({enabled, setSwipe, onAction, zone});
  useEffect(() => { live.current = {enabled, setSwipe, onAction, zone}; });
  const [glow] = useState(() => new Animated.Value(0));
  const to = (value: number, duration = 340, done?: () => void) => {
    offset.current = value;
    Animated.timing(x, {toValue: value, duration, easing: SPRING, useNativeDriver: false}).start(done ? ({finished}) => { if (finished) done(); } : undefined);
  };
  // Another row opening, or a tap elsewhere, puts this one back.
  const mine = swipe?.key === rowKey;
  useEffect(() => { if (!mine && offset.current !== 0) to(0); });
  useEffect(() => {
    // Only a session that came back moments ago flashes; a later remount stays calm.
    if (!flash || Date.now() - flash > 10_000) return;
    glow.setValue(1);
    Animated.timing(glow, {toValue: 0, duration: 1600, delay: 450, easing: Easing.out(Easing.quad), useNativeDriver: false}).start();
  }, [flash, glow]);
  // The responder's callbacks read live.current and offset.current only while a gesture runs.
  // eslint-disable-next-line react-hooks/refs
  const responder = useMemo(() => PanResponder.create(rowPanHandlers({
    enabled: () => live.current.enabled,
    offset: () => offset.current,
    grab: () => {
      // This value uses the JS driver so an interrupted reveal has its current position immediately.
      x.stopAnimation(value => { offset.current = value; });
      live.current.setSwipe({key: rowKey, zone: live.current.zone});
      return offset.current;
    },
    move: next => {
      if (next > 0) next *= 0.12;
      x.setValue(Math.max(-width.current, Math.min(30, next)));
    },
    finish: where => {
      if (where === 'settle') {
        to(-(width.current + 12), 200, () => { live.current.setSwipe(null); live.current.onAction(); });
      } else if (where === 'reveal') {
        to(-SWIPE.button);
      } else {
        to(0);
        live.current.setSwipe(null);
      }
    },
  // x is a stable Animated.Value and `to` only drives it; everything else is read through refs.
  // eslint-disable-next-line react-hooks/exhaustive-deps
  })), [rowKey, x]);
  const restore = zone === 'settled';
  return <View style={[cards.tile, open && cards.tileOpen]} onLayout={(e: LayoutChangeEvent) => { width.current = e.nativeEvent.layout.width; }}
    nativeID={enabled ? `steward-swipe-${mine ? 'open' : 'row'}:${rowKey}` : undefined}
    {...responder.panHandlers}>
    <View style={[cards.under, {backgroundColor: restore ? v4.restore : v4.stone}]}>
      <Pressable accessibilityRole="button" accessibilityLabel={restore ? 'Restore' : 'Settle'} style={cards.underButton}
        onPress={() => { setSwipe(null); onAction(); }}>
        <Icon name={restore ? 'restore' : 'archive'} size={20} color="#FFFFFF"/>
        <Text style={type(12.5, 'medium', '#FFFFFF', 1.2)}>{restore ? 'Restore' : 'Settle'}</Text>
      </Pressable>
    </View>
    <Animated.View style={[cards.fg, {transform: [{translateX: x}]}]}>
      {/* The flash colour runs on the JS driver, so it lives on its own layer under the row. */}
      <Animated.View pointerEvents="none" style={[cards.glow, {backgroundColor: glow.interpolate({inputRange: [0, 1], outputRange: [ink.tile, v4.flash]})}]}/>
      {children}
    </Animated.View>
    {/* The tile's hairline edge sits on top, so it frames the white face and the Settle layer alike. */}
    <View pointerEvents="none" style={[cards.tileEdge, open && {borderColor: v4.tileOpenEdge}]}/>
  </View>;
}

// ---- Row bodies ----------------------------------------------------------------------------

export interface RowHandlers {
  swipe: SwipeState | null;
  setSwipe: (next: SwipeState | null) => void;
  /** Long press: the row's window frame for the menu. */
  onMenu: (scoped: ScopedSession, zone: Zone, top: number, height: number) => void;
  onSettle: (scoped: ScopedSession) => void;
  onRestore: (scoped: ScopedSession) => void;
  onMarkRead: (scoped: ScopedSession) => void;
  /** Tapping anywhere while a row shows its button only closes it. */
  guard: () => boolean;
}

/** Pressable with the v4 hold: 480 ms opens the menu, measured where the row sits on screen. */
function HoldPressable({onPress, onHold, label, style, children}: {
  onPress: () => void; onHold: (top: number, height: number) => void; label: string;
  style?: React.ComponentProps<typeof Pressable>['style']; children: React.ReactNode;
}) {
  const ref = useRef<React.ComponentRef<typeof View>>(null);
  const hold = () => {
    if (Platform.OS === 'android') void Haptics.performAndroidHapticsAsync(Haptics.AndroidHaptics.Long_Press).catch(() => {});
    ref.current?.measureInWindow((_x, y, _w, h) => onHold(y, h));
  };
  return <Pressable ref={ref} accessibilityRole="button" accessibilityLabel={label} delayLongPress={480} onPress={onPress}
    accessibilityActions={[{name: 'longpress', label: 'More actions'}]}
    onAccessibilityAction={() => ref.current?.measureInWindow((_x, y, _w, h) => onHold(y, h))}
    onLongPress={hold}
    style={style}>
    {children}
  </Pressable>;
}

/** The compact line every zone shares: tile, dot, title, one quiet line and the right column. */
export function CompactLine({scoped, zone, now, kind, settled}: {scoped: ScopedSession; zone: Zone; now: number; kind: NeedKind | null; settled?: boolean}) {
  const {session} = scoped;
  const running = session.status === 'running';
  const strong = zone === 'needs';
  const sub = zone === 'needs' && kind ? needLine(scoped, kind)
    : zone === 'settled' ? [session.project, `Settled ${settledLabel(scoped.mark?.settledAt ?? 0, now)}`].filter(Boolean).join(' · ')
    : rowDetail(scoped) || scoped.computerName;
  return <View style={[cards.ci, settled && {minHeight: 50, paddingVertical: 5}]}>
    <ProviderTile provider={session.provider} size={28} style={settled ? {opacity: 0.85} : undefined}/>
    <View style={{flex: 1, minWidth: 0}}>
      <View style={[ui.row, {gap: 7, minWidth: 0}]}>
        {zone === 'needs' && kind ? <HaloDot color={needDot(kind)} halo={kind === 'failed' ? 'rgba(209,59,44,0.14)' : 'rgba(255,90,31,0.15)'}/>
          : zone === 'recent' && running ? <RunDot/> : null}
        <Text numberOfLines={1} style={[type(settled ? 14.5 : 15, strong ? 'semibold' : 'medium', settled ? ink.settledTitle : ink.primary, 1.3), {flexShrink: 1}]}>
          {session.title}
        </Text>
      </View>
      <Text numberOfLines={1} style={[type(12.5, 'regular', ink.secondary, 1.3), {marginTop: 2}]}>{sub}</Text>
    </View>
    {zone === 'needs' ? <View style={cards.rt}>
      <Text style={type(12.5, 'regular', v4.ink3, 1.3)}>{ago(session.updatedAt, now)}</Text>
      <Icon name="chevronDown" size={14} color={ink.chevron} strokeWidth={2}/>
    </View> : zone === 'settled' ? null
      : running ? <View style={cards.runTag}><Text style={type(11.5, 'semibold', v4.runInk, 1.2)}>Running</Text></View>
      : session.diffStat ? <View style={cards.rt}>
        <DiffNumbers added={session.diffStat.added} removed={session.diffStat.removed} size={12}/>
        <Text style={type(11.5, 'regular', v4.ink3, 1.3)}>{ago(session.updatedAt, now)}</Text>
      </View>
      : <Text style={type(12.5, 'regular', v4.ink3, 1.3)}>{ago(session.updatedAt, now)}</Text>}
  </View>;
}

function AskBox({tone = 'ask', icon, label, children}: {tone?: 'ask' | 'err' | 'read'; icon: IconName; label: string; children: React.ReactNode}) {
  const fill = tone === 'err' ? v4.errFill : tone === 'read' ? v4.readFill : v4.apricot;
  const color = tone === 'err' ? v4.errInk : tone === 'read' ? ink.readLabel : ink.orangeInk;
  return <View style={[cards.ask, {backgroundColor: fill}]}>
    <View style={[ui.row, {gap: 6}]}>
      <Icon name={icon} size={16} color={color}/>
      <Text style={type(12.5, 'medium', color, 1.3)}>{label}</Text>
    </View>
    {children}
  </View>;
}

export function ApprovalBlock({approval, reason}: {approval: PendingApproval | null; reason: string}) {
  const meta = approval ? approvalMeta(approval) : '';
  return <AskBox icon="shield" label={approval?.desktopOnly ? 'Confirm on desktop' : approval?.title || 'Wants to run a command'}>
    {approval?.command ? <Text selectable style={[type(13, 'mono', ink.askText, 1.5), {marginTop: 5}]}>{approval.command}</Text>
      : <Text style={[type(15, 'regular', ink.askText, 1.4), {marginTop: 5}]}>{reason || 'Waiting for approval'}</Text>}
    {meta ? <Text numberOfLines={2} style={[type(12, 'mono', ink.note, 1.4), {marginTop: 5}]}>{meta}</Text> : null}
    {approval?.detail ? <Text style={[type(12, 'regular', ink.note, 1.35), {marginTop: 4}]}>{approval.detail}</Text> : null}
  </AskBox>;
}

function QuestionBlock({question, reason}: {question: PendingQuestion | null; reason: string}) {
  return <AskBox icon="question" label={question?.multiSelect ? 'Asks · choose any' : 'Asks'}>
    <Text style={[type(15, 'regular', ink.askText, 1.4), {marginTop: 5}]}>{question?.text || reason || 'Question'}</Text>
  </AskBox>;
}

/**
 * A Needs you row's open card: who and where, the title, then the one thing it is waiting on and
 * the actions that settle it here. Approve once always sends the approval id shown in this card.
 */
function NeedsCard({scoped, kind, now, onCollapse, onHold, onMarkRead}: {
  scoped: ScopedSession; kind: NeedKind; now: number; onCollapse: () => void; onHold: (top: number, height: number) => void; onMarkRead: () => void;
}) {
  const {computerId, computerName, session} = scoped;
  const entry = useSteward(state => state.details[sessionKey(computerId, session.id)]);
  const detail = entry?.detail;
  const [busy, setBusy] = useState<string | null>(null);
  const [error, setError] = useState('');
  const [done, setDone] = useState('');
  const [picked, setPicked] = useState<string[]>([]);
  useEffect(() => {
    // The list carries the reason; the exact command, question or reply comes from the session.
    void steward.loadDetail(computerId, session.id).catch(() => {});
  }, [computerId, session.id, session.updatedAt]);
  const open = () => { openSessionPage(computerId, session.id); };
  const run = async (label: string, call: () => Promise<void>, doneText: string) => {
    setBusy(label); setError('');
    try { await call(); setDone(doneText); } catch (e) { setError(actionError(e)); } finally { setBusy(null); }
  };
  const question = kind === 'question' || (kind === 'approval' && !!detail?.pendingQuestion && !detail?.pendingApproval);
  // A desktop-only approval is never approved from the phone; only the id shown here is sent.
  const approvalId = detail?.pendingApproval?.desktopOnly ? undefined : detail?.pendingApproval?.id;
  const [declining, setDeclining] = useState<PendingApproval | null>(null);
  const approve = (id: string) => run('approve', () => steward.approve(computerId, session.id, 'allow_once', id).then(() => {}),
    'Approved once');
  const allowSession = (id: string) => run('session', () => steward.approve(computerId, session.id, 'allow_session', id).then(() => {}),
    'Allowed for this session');
  const decline = async (approval: PendingApproval, reason: string) => {
    await steward.approve(computerId, session.id, 'deny', approval.id, reason);
    setDone(reason ? 'Declined · reason sent' : 'Declined');
  };
  const answer = (ids: string[]) => run(ids.join(','), () => steward.answer(computerId, session.id, ids, undefined, detail?.pendingQuestion?.id),
    'Answered');
  const options = detail?.pendingQuestion?.options ?? [];
  const multi = !!detail?.pendingQuestion?.multiSelect;
  const reply = useMemo(() => [...(detail?.messages ?? [])].reverse().find(m => m.role === 'assistant' && m.text.trim()), [detail?.messages]);
  const failure = session.reason || session.summary || [...(detail?.messages ?? [])].reverse().find(m => m.text.trim())?.text || '';
  return <View style={cards.xc}>
    <HoldPressable label={`Collapse ${session.title}`} onPress={onCollapse} onHold={onHold} style={cards.xcTop}>
      <ProviderTile provider={session.provider} size={20}/>
      <Text style={[type(13, 'medium', ink.primary, 1.3), {marginLeft: 2}]}>{providerName(session.provider)}</Text>
      <Text numberOfLines={1} style={[type(13, 'regular', ink.secondary, 1.3), {flexShrink: 1}]}>{`· ${computerName} · ${ago(session.updatedAt, now)}`}</Text>
      <View style={{flex: 1}}/>
      <View style={cards.collapse}><Icon name="chevronUp" size={16} color={v4.ink3} strokeWidth={2}/></View>
    </HoldPressable>
    <Text numberOfLines={2} style={[type(19, 'display', ink.primary, 1.17), {marginTop: 6, marginBottom: 2}]}>{session.title}</Text>
    <BranchLine project={session.project} branch={session.branch}/>
    {done ? <View style={cards.done}>
      <Icon name="checkCircle" size={18} color={ink.okInk}/>
      <Text style={[type(14, 'regular', ink.okInk, 1.35), {flex: 1}]}>{done}</Text>
    </View>
    : kind === 'failed' ? <>
      <AskBox tone="err" icon="alert" label="Stopped with an error">
        {failure ? <Text numberOfLines={4} selectable style={[type(12.5, 'mono', ink.failureText, 1.5), {marginTop: 5}]}>{failure}</Text> : null}
      </AskBox>
      <View style={cards.acts}><PillButton label="Open session" onPress={open} style={cards.act}/></View>
    </>
    : kind === 'unread' ? <>
      <AskBox tone="read" icon="reply" label={reply?.createdAt ? `Latest reply · ${ago(reply.createdAt, now)}` : 'Latest reply'}>
        {entry || session.summary ? <Text numberOfLines={4} style={[type(14.5, 'regular', ink.replyText, 1.4), {marginTop: 5}]}>
          {reply?.text.replace(/\s+/g, ' ').trim() || session.summary || 'No new reply'}
        </Text> : <ActivityIndicator style={{marginTop: 8, alignSelf: 'flex-start'}} size="small" color={ink.secondary}/>}
      </AskBox>
      <View style={cards.acts}>
        <PillButton label="Mark as read" variant="secondary" onPress={onMarkRead} style={cards.act}/>
        <PillButton label="Open session" onPress={open} style={cards.act}/>
      </View>
    </>
    : question ? <>
      <QuestionBlock question={detail?.pendingQuestion ?? null} reason={session.reason}/>
      {options.length ? <View style={cards.options}>
        {options.map(option => {
          const on = picked.includes(option.id);
          return <Pressable key={option.id} accessibilityRole={multi ? 'checkbox' : 'button'} accessibilityState={{checked: on}} disabled={!!busy}
            onPress={() => multi ? setPicked(current => on ? current.filter(id => id !== option.id) : [...current, option.id]) : answer([option.id])}
            style={({pressed}) => [cards.option, (on || pressed || busy === option.id) && cards.optionOn]}>
            {busy === option.id ? <ActivityIndicator size="small" color={ink.onInverse}/>
              : <Text style={type(14, 'regular', on || busy === option.id ? ink.onInverse : ink.primary, 1.2)}>{option.label}</Text>}
          </Pressable>;
        })}
      </View> : null}
      <View style={cards.acts}>
        <PillButton label="Open session" variant="secondary" onPress={open} style={cards.act}/>
        {multi && picked.length ? <PillButton label="Send" busy={busy === picked.join(',')} onPress={() => answer(picked)} style={cards.act}/> : null}
      </View>
    </>
    : <>
      <ApprovalBlock approval={detail?.pendingApproval ?? null} reason={session.reason}/>
      <View style={cards.acts}>
        <PillButton label="Open session" variant="secondary" onPress={open} style={cards.act}/>
        {approvalId && <PillButton label="Approve once" onPress={() => approve(approvalId)} busy={busy === 'approve'} disabled={!!busy} style={cards.act}/>}
      </View>
      {/* The quieter decisions: allow the same kind for the rest of the session, or decline with a reason. */}
      {detail?.pendingApproval ? <View style={cards.minor}>
        {approvalId && approvalClass(detail.pendingApproval) ? <Pressable accessibilityRole="button" accessibilityLabel="Allow for this session" disabled={!!busy} hitSlop={4}
          onPress={() => allowSession(approvalId)} style={({pressed}) => [cards.minorButton, pressed && {opacity: 0.6}]}>
          {busy === 'session' ? <ActivityIndicator size="small" color={ink.secondary}/> : <Icon name="shield" size={15} color={ink.secondary}/>}
          <Text style={type(13.5, 'medium', ink.secondary, 1.2)}>Allow session</Text>
        </Pressable> : null}
        <View style={{flex: 1}}/>
        <Pressable accessibilityRole="button" accessibilityLabel="Decline" disabled={!!busy} hitSlop={4}
          onPress={() => setDeclining(detail.pendingApproval)} style={({pressed}) => [cards.minorButton, pressed && {opacity: 0.6}]}>
          <Icon name="close" size={15} color={v4.errInk}/>
          <Text style={type(13.5, 'medium', v4.errInk, 1.2)}>Decline</Text>
        </Pressable>
      </View> : null}
    </>}
    <DeclineSheet approval={declining} onClose={() => setDeclining(null)}
      onDecline={reason => declining ? decline(declining, reason) : Promise.resolve()}/>
    {error ? <Text style={[type(13, 'regular', ink.del, 1.35), {marginTop: 10}]}>{error}</Text> : null}
  </View>;
}

/** A Needs you row: compact until tapped, then its full card in place (one open at a time). */
export function NeedsRow({scoped, now, open, onToggle, flash, handlers}: {
  scoped: ScopedSession; now: number; open: boolean; onToggle: () => void; flash?: number; handlers: RowHandlers;
}) {
  const kind = needKind(scoped) ?? 'approval';
  const key = sessionKey(scoped.computerId, scoped.session.id);
  const hold = (top: number, height: number) => handlers.onMenu(scoped, 'needs', top, height);
  const tap = () => { if (!handlers.guard()) onToggle(); };
  return <SwipeRow rowKey={key} zone="needs" open={open} swipe={handlers.swipe} setSwipe={handlers.setSwipe} enabled={!open} flash={flash}
    onAction={() => handlers.onSettle(scoped)}>
    {open ? <FadeIn><NeedsCard scoped={scoped} kind={kind} now={now} onCollapse={tap} onHold={hold} onMarkRead={() => handlers.onMarkRead(scoped)}/></FadeIn>
      : <HoldPressable label={`${scoped.session.title}, ${needLine(scoped, kind)}`} onPress={tap} onHold={hold}
        style={({pressed}) => pressed && cards.pressed}>
        <CompactLine scoped={scoped} zone="needs" now={now} kind={kind}/>
      </HoldPressable>}
  </SwipeRow>;
}

/** A Recent row: opens the session window. */
export function RecentRow({scoped, now, flash, handlers}: {scoped: ScopedSession; now: number; flash?: number; handlers: RowHandlers}) {
  const key = sessionKey(scoped.computerId, scoped.session.id);
  return <SwipeRow rowKey={key} zone="recent" swipe={handlers.swipe} setSwipe={handlers.setSwipe} flash={flash}
    onAction={() => handlers.onSettle(scoped)}>
    <HoldPressable label={`${scoped.session.title}, ${rowDetail(scoped)}`} onPress={() => { if (!handlers.guard()) openSessionPage(scoped.computerId, scoped.session.id); }}
      onHold={(top, height) => handlers.onMenu(scoped, 'recent', top, height)} style={({pressed}) => pressed && cards.pressed}>
      <CompactLine scoped={scoped} zone="recent" now={now} kind={null}/>
    </HoldPressable>
  </SwipeRow>;
}

/** A Settled row: Restore on the right (or drag left to restore). */
export function SettledRow({scoped, now, handlers}: {scoped: ScopedSession; now: number; handlers: RowHandlers}) {
  const key = sessionKey(scoped.computerId, scoped.session.id);
  return <SwipeRow rowKey={key} zone="settled" swipe={handlers.swipe} setSwipe={handlers.setSwipe} onAction={() => handlers.onRestore(scoped)}>
    <HoldPressable label={`${scoped.session.title}, settled`} onPress={() => { if (!handlers.guard()) openSessionPage(scoped.computerId, scoped.session.id); }}
      onHold={(top, height) => handlers.onMenu(scoped, 'settled', top, height)} style={({pressed}) => pressed && cards.pressed}>
      <View style={ui.row}>
        <View style={{flex: 1, minWidth: 0}}><CompactLine scoped={scoped} zone="settled" now={now} kind={null} settled/></View>
        <Pressable accessibilityRole="button" accessibilityLabel={`Restore ${scoped.session.title}`} hitSlop={6}
          onPress={() => { if (!handlers.guard()) handlers.onRestore(scoped); }} style={({pressed}) => [cards.restore, pressed && {opacity: 0.7}]}>
          <Icon name="restore" size={15} color={ink.primary}/>
          <Text style={type(13, 'medium', ink.primary, 1.2)}>Restore</Text>
        </Pressable>
      </View>
    </HoldPressable>
  </SwipeRow>;
}

// ---- The glass tray that scrolls on its own ---------------------------------------------------

/** A scroll hint in the tray's own misty tone, never a white bar over the glass or a tile's edge. */
function Fade({edge, height}: {edge: 'top' | 'bottom'; height: number}) {
  const id = `steward-fade-${edge}`;
  return <View pointerEvents="none" style={[cards.fade, edge === 'top' ? {top: 0} : {bottom: 0}, {height}]}>
    <Svg width="100%" height="100%" preserveAspectRatio="none" viewBox="0 0 10 10">
      <Defs><LinearGradient id={id} x1="0" y1="0" x2="0" y2="1">
        <Stop offset="0" stopColor={v4.mist} stopOpacity={edge === 'top' ? 0.9 : 0}/>
        <Stop offset="1" stopColor={v4.mist} stopOpacity={edge === 'top' ? 0 : 0.9}/>
      </LinearGradient></Defs>
      <Rect x="0" y="0" width="10" height="10" fill={`url(#${id})`}/>
    </Svg>
  </View>;
}

export interface ZoneScrollHandle {scrollTo(y: number): void}

/**
 * A soft glass tray whose session tiles scroll inside it ([maxHeight]), nested in the page's
 * scroll; each tile is its own rounded white square, 7 dp apart, 8 dp in from the tray's edge. A
 * misty hint shows more tiles below and hides at the bottom and while a tile shows its Settle
 * button. [flat] drops the tray (the Settled drawer draws its own) and the top inset under its bar.
 */
export const ZoneCard = React.forwardRef<ZoneScrollHandle, {
  maxHeight: number; swiping: boolean; fadeHeight?: number; children: React.ReactNode; flat?: boolean;
}>(function ZoneCard({maxHeight, swiping, fadeHeight = 30, children, flat}, ref) {
  const scroll = useRef<React.ComponentRef<typeof ScrollView>>(null);
  const [metrics, setMetrics] = useState({content: 0, view: 0, y: 0});
  // The tray grows and shrinks (a tile opening, Recent taking Needs you's room) on the same curve as its tiles.
  const [limit] = useState(() => new Animated.Value(maxHeight));
  const resizing = useRef<(() => void) | null>(null);
  useEffect(() => {
    return playMotion(resizing, Animated.timing(limit, {
      toValue: maxHeight, duration: MOTION.move, easing: EASE, useNativeDriver: false,
    }), MOTION.move, () => limit.setValue(maxHeight));
  }, [maxHeight, limit]);
  React.useImperativeHandle(ref, () => ({scrollTo: (y: number) => scroll.current?.scrollTo({y: Math.max(0, y), animated: true})}), []);
  const onScroll = (e: NativeSyntheticEvent<NativeScrollEvent>) => {
    const {contentOffset, contentSize, layoutMeasurement} = e.nativeEvent;
    setMetrics({content: contentSize.height, view: layoutMeasurement.height, y: contentOffset.y});
  };
  const y = clampTrayOffset(metrics.content, metrics.view, metrics.y);
  useEffect(() => {
    // Android skips its content-shrink clamp while the view is hidden.
    if (metrics.view > 0 && metrics.y - y > 0.5) scroll.current?.scrollTo({y, animated: false});
  }, [metrics.content, metrics.view, metrics.y, y]);
  const bottom = showBottomFade(metrics.content, metrics.view, y, swiping);
  return <View style={[flat ? null : cards.tray]}>
    <Animated.ScrollView ref={scroll} nestedScrollEnabled style={{maxHeight: limit}} contentContainerStyle={flat ? cards.listFlat : cards.list} showsVerticalScrollIndicator={false}
      overScrollMode="never" scrollEventThrottle={32} onScroll={onScroll}
      onLayout={e => { const view = e.nativeEvent.layout.height; setMetrics(m => ({...m, view})); }}
      onContentSizeChange={(_w, content) => setMetrics(m => ({...m, content}))}>
      {children}
    </Animated.ScrollView>
    {y > 2 ? <Fade edge="top" height={16}/> : null}
    {bottom ? <Fade edge="bottom" height={fadeHeight}/> : null}
    {/* The tray's white inner edge is drawn over its content so it takes no room from the 8 dp inset. */}
    {flat ? null : <View pointerEvents="none" style={cards.trayEdge}/>}
  </View>;
});

// ---- Undo bar, toast, long-press menu, rename -------------------------------------------------

/** What an Undo bar says and how long it waits: a settled session waits 3 s, a disconnected computer 5 s. */
export interface UndoMessage {id: number; text: string; detail?: string; icon?: IconName; duration: number; undo: () => void}

export const settledUndo = (title: string, undo: () => void): UndoMessage =>
  ({id: Date.now(), text: 'Settled', detail: title, icon: 'archive', duration: 3000, undo});

/** The Undo bar under the cards, with a line that drains over the message's own wait. */
export function UndoBar({message, onUndo, onHide, bottom}: {message: UndoMessage | null; onUndo: () => void; onHide: () => void; bottom: number}) {
  const [show] = useState(() => new Animated.Value(0));
  const [line] = useState(() => new Animated.Value(1));
  const reduced = useReducedMotion();
  const hide = useRef(onHide);
  useEffect(() => { hide.current = onHide; });
  useEffect(() => {
    if (!message) return;
    show.setValue(0); line.setValue(1);
    Animated.timing(show, {toValue: 1, duration: reduced ? 0 : 320, easing: SPRING, useNativeDriver: true}).start();
    Animated.timing(line, {toValue: 0, duration: message.duration, easing: Easing.linear, useNativeDriver: true}).start();
    const timer = setTimeout(() => {
      Animated.timing(show, {toValue: 0, duration: reduced ? 0 : 200, useNativeDriver: true}).start(() => hide.current());
    }, message.duration);
    return () => clearTimeout(timer);
  }, [message, show, line, reduced]);
  if (!message) return null;
  return <Animated.View accessibilityLiveRegion="polite" style={[cards.undo, {bottom, opacity: show,
    transform: [{translateY: show.interpolate({inputRange: [0, 1], outputRange: [18, 0]})}]}]}>
    {message.icon ? <Icon name={message.icon} size={18} color="rgba(255,255,255,0.7)"/> : null}
    <Text numberOfLines={1} style={[type(14, 'regular', '#FFFFFF', 1.3), {flex: 1}]}>
      {message.text}{message.detail ? <Text style={{color: 'rgba(255,255,255,0.66)'}}>{` · ${message.detail}`}</Text> : null}
    </Text>
    <Pressable accessibilityRole="button" accessibilityLabel="Undo" onPress={onUndo} style={({pressed}) => [cards.undoButton, pressed && {opacity: 0.7}]}>
      <Text style={type(14, 'semibold', '#FFFFFF', 1.2)}>Undo</Text>
    </Pressable>
    <Animated.View style={[cards.undoLine, {transform: [{scaleX: line}]}]}/>
  </Animated.View>;
}

/** A short confirmation pill above the Home entry and any active Undo bar. */
export function Toast({text, bottom}: {text: {id: number; value: string} | null; bottom: number}) {
  const [show] = useState(() => new Animated.Value(0));
  useEffect(() => {
    if (!text) return;
    show.setValue(0);
    const animation = Animated.sequence([
      Animated.timing(show, {toValue: 1, duration: 200, useNativeDriver: true}),
      Animated.delay(1500),
      Animated.timing(show, {toValue: 0, duration: 200, useNativeDriver: true}),
    ]);
    animation.start();
    return () => animation.stop();
  }, [text, show]);
  if (!text) return null;
  return <Animated.View pointerEvents="none" accessibilityLiveRegion="polite" style={[cards.toast, {bottom, opacity: show,
    transform: [{translateY: show.interpolate({inputRange: [0, 1], outputRange: [8, 0]})}]}]}>
    <Text numberOfLines={1} style={type(14, 'regular', ink.onInverse, 1.3)}>{text.value}</Text>
  </Animated.View>;
}

export interface MenuItemSpec {id: string; icon: IconName; label: string; quiet?: boolean}

/**
 * The long-press menu: the held row lifts above a light scrim and the menu opens under it (above
 * when there is no room). Tapping outside closes it.
 */
export function RowMenu({target, items, now, frameHeight, onPick, onClose}: {
  target: {scoped: ScopedSession; zone: Zone; top: number; height: number} | null; items: (MenuItemSpec | '-')[]; now: number;
  frameHeight: number; onPick: (id: string) => void; onClose: () => void;
}) {
  const [show] = useState(() => new Animated.Value(0));
  useEffect(() => {
    if (!target) return;
    show.setValue(0);
    Animated.timing(show, {toValue: 1, duration: 240, easing: SPRING, useNativeDriver: true}).start();
  }, [target, show]);
  if (!target) return null;
  const menuHeight = items.reduce((h, item) => h + (item === '-' ? 9 : 46), 12);
  const below = target.top + target.height + 8;
  const menuTop = below + menuHeight > frameHeight - 16 ? Math.max(56, target.top - menuHeight - 8) : below;
  const kind = target.zone === 'needs' ? needKind(target.scoped) : null;
  return <View style={StyleSheet.absoluteFill}>
    <Animated.View style={[StyleSheet.absoluteFill, {backgroundColor: ink.scrimSoft, opacity: show}]}>
      <Pressable style={StyleSheet.absoluteFill} onPress={onClose} accessibilityLabel="Close menu"/>
    </Animated.View>
    <Animated.View pointerEvents="none" style={[cards.peek, {top: target.top, opacity: show,
      transform: [{scale: show.interpolate({inputRange: [0, 1], outputRange: [0.98, 1.015]})}]}]}>
      <CompactLine scoped={target.scoped} zone={target.zone} now={now} kind={kind} settled={target.zone === 'settled'}/>
    </Animated.View>
    <Animated.View accessibilityRole="menu" style={[cards.menu, {top: menuTop, opacity: show,
      transform: [{scale: show.interpolate({inputRange: [0, 1], outputRange: [0.92, 1]})}]}]}>
      {items.map((item, index) => item === '-' ? <View key={`d${index}`} style={cards.menuDivider}/>
        : <Pressable key={item.id} accessibilityRole="menuitem" onPress={() => onPick(item.id)}
          style={({pressed}) => [cards.menuItem, pressed && {backgroundColor: ink.pressed}]}>
          <Icon name={item.icon} size={19} color={item.quiet ? v4.stone : ink.secondary}/>
          <Text style={type(15, 'regular', item.quiet ? ink.quietText : ink.primary, 1.3)}>{item.label}</Text>
        </Pressable>)}
    </Animated.View>
  </View>;
}

/** Rename session: one field, Save keeps it on this phone (the environment's record stays). */
export function RenameDialog({target, onClose, onSaved}: {
  target: ScopedSession | null; onClose: () => void; onSaved?: (title: string) => void;
}) {
  return <NameDialog visible={!!target} title="Rename session" initial={target?.session.title ?? ''} label="Session name"
    subtitle={target ? [target.session.project, `${providerName(target.session.provider)} on ${target.computerName}`].filter(Boolean).join(' · ') : ''}
    onClose={onClose} onSave={title => {
      if (!target) return;
      steward.rename(target.computerId, target.session.id, title);
      onSaved?.(title);
    }}/>;
}

/**
 * One field in a dialog over a light scrim: Save hands over the cleaned name when it changed.
 * [busy] keeps the dialog open while the caller's save is in flight; [error] says why it didn't.
 */
export function NameDialog({visible, title, subtitle, initial, label, maxLength, busy, error, onSave, onClose}: {
  visible: boolean; title: string; subtitle?: string; initial: string; label: string; maxLength?: number; busy?: boolean; error?: string;
  onSave: (name: string) => void; onClose: () => void;
}) {
  const [value, setValue] = useState('');
  const [opened, setOpened] = useState(false);
  // Each opening starts from the current name.
  if (visible !== opened) {
    setOpened(visible);
    if (visible) setValue(initial);
  }
  const [show] = useState(() => new Animated.Value(0));
  const reduced = useReducedMotion();
  useEffect(() => {
    if (!visible) return;
    show.setValue(0);
    Animated.timing(show, {toValue: 1, duration: reduced ? 0 : 260, easing: SPRING, useNativeDriver: true}).start();
  }, [visible, show, reduced]);
  const save = () => {
    const name = cleanTitle(value);
    if (!name || busy) return;
    if (name === initial) { onClose(); return; }
    onSave(name);
  };
  return <Modal visible={visible} transparent animationType="none" onRequestClose={onClose} statusBarTranslucent navigationBarTranslucent>
    <Animated.View style={[StyleSheet.absoluteFill, {backgroundColor: ink.scrim, opacity: show}]}>
      <Pressable style={StyleSheet.absoluteFill} onPress={onClose} accessibilityLabel="Cancel"/>
    </Animated.View>
    {visible ? <Animated.View accessibilityViewIsModal style={[cards.dialog, {opacity: show,
      transform: [{translateY: show.interpolate({inputRange: [0, 1], outputRange: [10, 0]})}, {scale: show.interpolate({inputRange: [0, 1], outputRange: [0.97, 1]})}]}]}>
      <Text accessibilityRole="header" style={type(21, 'display', ink.primary, 1.2)}>{title}</Text>
      {subtitle ? <Text numberOfLines={1} style={[type(13, 'regular', ink.secondary, 1.35), {marginTop: 4}]}>{subtitle}</Text> : null}
      <TextInput value={value} onChangeText={setValue} autoFocus selectTextOnFocus multiline blurOnSubmit returnKeyType="done" onSubmitEditing={save}
        editable={!busy} maxLength={maxLength} accessibilityLabel={label} style={[type(16, 'regular', ink.primary, 1.4), cards.field]}/>
      {error ? <Text accessibilityLiveRegion="polite" style={[type(13, 'regular', ink.del, 1.35), {marginTop: 8}]}>{error}</Text> : null}
      <View style={[ui.row, {gap: 8, marginTop: 14}]}>
        <PillButton label="Cancel" variant="secondary" onPress={onClose} style={{flex: 1}}/>
        <PillButton label="Save" onPress={save} busy={busy} disabled={!cleanTitle(value)} style={{flex: 1}}/>
      </View>
    </Animated.View> : null}
  </Modal>;
}

const cards = stewardStyles(() => StyleSheet.create({
  tray: {borderRadius: TILE.trayRadius, backgroundColor: v4.tray, overflow: 'hidden'},
  trayEdge: {position: 'absolute', top: 0, left: 0, right: 0, bottom: 0, borderRadius: TILE.trayRadius, borderWidth: 1, borderColor: v4.trayEdge},
  list: {padding: TILE.inset, gap: TILE.gap},
  // Inside the Settled drawer's 1 dp glass border, so 7 + 1 lines up with the trays' 8 dp inset.
  listFlat: {paddingHorizontal: TILE.inset - 1, paddingBottom: TILE.inset - 1, gap: TILE.gap},
  fade: {position: 'absolute', left: 0, right: 0},
  tile: {borderRadius: TILE.radius, overflow: 'hidden', backgroundColor: ink.tile,
    shadowColor: '#283E60', shadowOpacity: 0.08, shadowRadius: 6, shadowOffset: {width: 0, height: 2}, elevation: 1},
  tileOpen: {shadowOpacity: 0.16, shadowRadius: 14, shadowOffset: {width: 0, height: 6}, elevation: 3},
  tileEdge: {position: 'absolute', top: 0, left: 0, right: 0, bottom: 0, borderRadius: TILE.radius, borderWidth: 1, borderColor: v4.tileEdge},
  under: {position: 'absolute', top: 0, left: 0, right: 0, bottom: 0, flexDirection: 'row', justifyContent: 'flex-end'},
  underButton: {width: SWIPE.button, alignItems: 'center', justifyContent: 'center', gap: 3},
  fg: {backgroundColor: ink.tile},
  glow: {position: 'absolute', top: 0, left: 0, right: 0, bottom: 0},
  pressed: {backgroundColor: ink.tilePressed},
  ci: {flexDirection: 'row', alignItems: 'center', gap: 12, minHeight: 56, paddingVertical: 7, paddingHorizontal: 14},
  rt: {alignItems: 'flex-end', gap: 1},
  runTag: {height: 22, paddingHorizontal: 8, borderRadius: 11, backgroundColor: v4.runFill, alignItems: 'center', justifyContent: 'center'},
  halo: {width: 13, height: 13, borderRadius: 6.5, marginHorizontal: -3, alignItems: 'center', justifyContent: 'center'},
  dot: {width: 7, height: 7, borderRadius: 3.5},
  restore: {flexDirection: 'row', alignItems: 'center', gap: 5, height: 30, paddingLeft: 10, paddingRight: 12, marginRight: 14, borderRadius: 15,
    backgroundColor: ink.chip},
  xc: {paddingTop: 12, paddingHorizontal: 16, paddingBottom: 14},
  xcTop: {flexDirection: 'row', alignItems: 'center', gap: 6, minHeight: 26},
  collapse: {width: 26, height: 26, borderRadius: 13, alignItems: 'center', justifyContent: 'center', backgroundColor: ink.washLight},
  ask: {marginTop: 10, paddingTop: 10, paddingHorizontal: 13, paddingBottom: 11, borderRadius: 16},
  acts: {flexDirection: 'row', gap: 8, marginTop: 10},
  minor: {flexDirection: 'row', alignItems: 'center', marginTop: 6, marginHorizontal: -6},
  minorButton: {flexDirection: 'row', alignItems: 'center', gap: 6, minHeight: 36, paddingHorizontal: 8, borderRadius: 18},
  act: {flex: 1, minHeight: 42},
  options: {flexDirection: 'row', flexWrap: 'wrap', gap: 8, marginTop: 10},
  option: {minHeight: 38, paddingHorizontal: 14, borderRadius: 19, alignItems: 'center', justifyContent: 'center', backgroundColor: ink.tile,
    borderWidth: 1, borderColor: ink.rule},
  optionOn: {backgroundColor: ink.inverse, borderColor: ink.inverse},
  done: {flexDirection: 'row', alignItems: 'center', gap: 8, minHeight: 44, marginTop: 12},
  undo: {position: 'absolute', left: 16, right: 16, height: UNDO_HEIGHT, flexDirection: 'row', alignItems: 'center', gap: 10, paddingLeft: 16, paddingRight: 6,
    borderRadius: 18, overflow: 'hidden', backgroundColor: 'rgba(30,33,38,0.96)',
    shadowColor: '#14202D', shadowOpacity: 0.35, shadowRadius: 18, shadowOffset: {width: 0, height: 10}, elevation: 10},
  undoButton: {height: 40, paddingHorizontal: 16, borderRadius: 13, alignItems: 'center', justifyContent: 'center', backgroundColor: 'rgba(255,255,255,0.12)'},
  undoLine: {position: 'absolute', left: 0, right: 0, bottom: 0, height: 2, backgroundColor: 'rgba(255,255,255,0.4)', transformOrigin: 'left center'},
  toast: {position: 'absolute', alignSelf: 'center', maxWidth: 320, paddingHorizontal: 16, paddingVertical: 10, borderRadius: 99, backgroundColor: ink.inverse},
  // Lines up with the held tile: page gutter 16 + tray inset 8, same 16 dp corners.
  peek: {position: 'absolute', left: 16 + TILE.inset, right: 16 + TILE.inset, borderRadius: TILE.radius, backgroundColor: ink.tile, overflow: 'hidden',
    shadowColor: '#14202D', shadowOpacity: 0.28, shadowRadius: 20, shadowOffset: {width: 0, height: 12}, elevation: 12},
  menu: {position: 'absolute', right: 22, width: 236, padding: 6, borderRadius: 20, backgroundColor: ink.popover, transformOrigin: 'right top',
    shadowColor: '#14202D', shadowOpacity: 0.3, shadowRadius: 24, shadowOffset: {width: 0, height: 14}, elevation: 14},
  menuItem: {flexDirection: 'row', alignItems: 'center', gap: 12, minHeight: 46, paddingHorizontal: 12, borderRadius: 14},
  menuDivider: {height: 1, marginVertical: 4, marginHorizontal: 10, backgroundColor: ink.chip},
  dialog: {position: 'absolute', left: 22, right: 22, top: '24%', paddingTop: 20, paddingHorizontal: 18, paddingBottom: 16, borderRadius: 28,
    backgroundColor: ink.tile, shadowColor: '#14202D', shadowOpacity: 0.35, shadowRadius: 30, shadowOffset: {width: 0, height: 18}, elevation: 18},
  // Fields inside a card take the 8 dp inner radius, concentric with the card's corners.
  field: {marginTop: 14, minHeight: 48, maxHeight: 120, paddingHorizontal: 14, paddingVertical: 12, borderRadius: 8, backgroundColor: ink.field},
}));
