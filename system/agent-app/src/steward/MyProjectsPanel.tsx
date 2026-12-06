/**
 * `TakuMyProjects` root: the built-in My projects page of Taku Home's pager (v4). Compose owns the
 * page slot and the status-bar inset; this root draws the header, the environment chips and the
 * two zones, Needs you and Recent, each a soft glass tray of separate rounded session tiles that
 * scrolls on its own, with the Settled drawer right under Recent; the onboarding shows when nothing
 * is paired. There is deliberately no ask bar at the bottom: a new session starts from the compose
 * button beside ···, in its own sheet. Rows move between zones with [AutoHeight] (heights tweened
 * here, not LayoutAnimation, which snaps inside Android's nested scroll views).
 */
import React, {useEffect, useMemo, useRef, useState, useSyncExternalStore} from 'react';
import {Alert, Animated, Keyboard, Pressable, ScrollView, StyleSheet, Text, View} from 'react-native';
import {SafeAreaProvider} from 'react-native-safe-area-context';
import {Icon, ProviderTile} from './icons';
import {AutoHeight, useLeavingList, type ShownRow} from './Motion';
import {openSessionPage, relayPair, watchPairings} from './native.ts';
import {Onboarding} from './Onboarding';
import {RelayPanel} from './RelayPanel';
import {NewSessionSheet} from './SessionSheets';
import {isSettled, panelFeedbackBottom, panelZones, plural, sessionKey, syncedLine, zoneHeights, PANEL_HEIGHTS, TILE, type ScopedSession} from './presentation.ts';
import {
  EASE, NeedsRow, RecentRow, RenameDialog, RowMenu, SettledRow, Toast, UndoBar, ZoneCard, useNow,
  type MenuItemSpec, type RowHandlers, type SwipeState, type Zone, type ZoneScrollHandle,
} from './SessionCards';
import {steward, useProjectsOverview} from './store.ts';
import {Dot, IconButton, Notice, PillButton, ink, type, ui} from './ui';

type ProjectsOverview = ReturnType<typeof useProjectsOverview>;

// `computer` is one environment's Connected page; `back` is where its Done returns (the session
// list right after pairing, the environment list when opened from there).
type PanelView = {kind: 'relay'} | {kind: 'list'} | {kind: 'onboarding'} | {kind: 'computers'} | {kind: 'computer'; computerId: string; back: 'list' | 'computers'};

const keyOf = (scoped: ScopedSession) => sessionKey(scoped.computerId, scoped.session.id);

function allSessions(state: ProjectsOverview): ScopedSession[] {
  return steward.scopedSessions(state);
}

function subscribeToKeyboard(change: () => void) {
  const show = Keyboard.addListener('keyboardDidShow', change);
  const hide = Keyboard.addListener('keyboardDidHide', change);
  return () => { show.remove(); hide.remove(); };
}

export default function MyProjectsPanel(props: {topInset?: number; bottomInset?: number}) {
  return <SafeAreaProvider><MyProjectsPanelContent {...props}/></SafeAreaProvider>;
}

function MyProjectsPanelContent({bottomInset = 150}: {topInset?: number; bottomInset?: number}) {
  const state = useProjectsOverview();
  const [view, setView] = useState<PanelView>({kind: 'list'});
  const [filter, setFilter] = useState<string>('all');
  const [menu, setMenu] = useState(false);
  const [composing, setComposing] = useState(false);
  const [started, setStarted] = useState<{id: number; value: string} | null>(null);
  const now = useNow();
  const sessions = useMemo(() => allSessions(state), [state]);
  const unpaired = state.loaded && !state.computers.length;
  const effective: PanelView = unpaired && view.kind === 'list' ? {kind: 'onboarding'} : view;
  useEffect(() => {
    const openPending = () => { if (relayPair.pending()) setView({kind: 'relay'}); };
    const subscription = watchPairings(openPending);
    openPending();
    return () => subscription?.remove();
  }, []);
  const close = () => { const pending = relayPair.pending(); if (pending) relayPair.clear(pending.id); setView({kind: 'list'}); };
  const title = effective.kind === 'computers' ? 'Environments' : effective.kind === 'relay' ? 'Taku Relay' : 'My projects';
  const page = useRef<React.ComponentRef<typeof ScrollView>>(null);
  const onboardingScroll = useRef<React.ComponentRef<typeof ScrollView>>(null);
  const [onboardingHeight, setOnboardingHeight] = useState(0);
  const keyboardVisible = useSyncExternalStore(subscribeToKeyboard, () => Keyboard.isVisible());
  const onboarding = effective.kind === 'onboarding' || effective.kind === 'computer';
  return <View style={styles.page}>
    <View style={styles.head}>
      <Text accessibilityRole="header" style={type(24, 'display', ink.primary, 1.05)}>{title}</Text>
      {effective.kind === 'list' ? <View style={[ui.row, {gap: 2}]}>
        {state.computers.length ? <IconButton icon="compose" label="New session" size={40} fill="rgba(255,255,255,0.62)" onPress={() => { setMenu(false); setComposing(true); }}/> : null}
        <IconButton icon="more" label="My projects menu" onPress={() => setMenu(open => !open)}/>
      </View>
        : unpaired && effective.kind === 'onboarding' ? <View style={{width: 44, height: 44}}/>
        : <IconButton icon="close" label="Close" onPress={close}/>}
    </View>
    {!state.loaded ? <View style={{flex: 1}}/>
      : effective.kind === 'list' ? <Sessions state={state} sessions={sessions} filter={filter} onFilter={setFilter} now={now}
        bottomInset={bottomInset} page={page} notice={started}/>
      : <ScrollView ref={onboardingScroll} style={{flex: 1}}
        onLayout={event => setOnboardingHeight(event.nativeEvent.layout.height)}
        contentContainerStyle={[styles.scroll, {paddingBottom: (onboarding && keyboardVisible ? 0 : bottomInset) + 24}]}
        keyboardShouldPersistTaps="handled">
        {/* Right after pairing, stay on the Connected page so the folders can be shared before Done. */}
        {effective.kind === 'onboarding' ? <Onboarding scroll={onboardingScroll} viewportHeight={onboardingHeight}
          keyboardVisible={keyboardVisible} onDone={close} onRelay={() => setView({kind: 'relay'})} onPaired={computerId => setView({kind: 'computer', computerId, back: 'list'})}/>
          : effective.kind === 'computer' ? <Onboarding key={effective.computerId} initial={{computerId: effective.computerId}}
            scroll={onboardingScroll} viewportHeight={onboardingHeight} keyboardVisible={keyboardVisible}
            onDone={() => setView(effective.back === 'list' ? {kind: 'list'} : {kind: 'computers'})}/>
          : effective.kind === 'relay' ? <RelayPanel onPaired={computerId => setView({kind: 'computer', computerId, back: 'list'})}/>
          : <Computers state={state} onRelay={() => setView({kind: 'relay'})} onOpen={computerId => setView({kind: 'computer', computerId, back: 'computers'})} onAdd={() => setView({kind: 'onboarding'})}/>}
      </ScrollView>}
    {menu && effective.kind === 'list' ? <>
      <Pressable style={StyleSheet.absoluteFill} onPress={() => setMenu(false)} accessibilityLabel="Close menu"/>
      <View style={styles.menu}>
        {[
          {label: 'New session', icon: 'compose' as const, run: () => setComposing(true)},
          {label: 'Connect an environment', icon: 'plus' as const, run: () => setView({kind: 'onboarding'})},
          {label: 'Refresh', icon: 'refresh' as const, run: () => { void steward.refreshAll(); }},
          {label: 'Manage environments', icon: 'laptop' as const, run: () => setView({kind: 'computers'})},
        ].map(item => <Pressable key={item.label} accessibilityRole="menuitem" onPress={() => { setMenu(false); item.run(); }}
          style={({pressed}) => [styles.menuItem, pressed && {backgroundColor: 'rgba(0,0,0,0.05)'}]}>
          <Icon name={item.icon} size={18} color={ink.secondary}/>
          <Text style={type(15, 'regular')}>{item.label}</Text>
        </Pressable>)}
      </View>
    </> : null}
    <NewSessionSheet visible={composing} onClose={() => setComposing(false)} onStarted={(computerId, sessionId) => {
      setComposing(false);
      // The new session opens in its own window; where there is none (web), the list shows it.
      if (!openSessionPage(computerId, sessionId)) setStarted({id: Date.now(), value: 'Session started'});
    }}/>
  </View>;
}

/** One 36 dp chip per environment (All first) when there is more than one; a quiet label otherwise. */
function Switcher({state, sessions, filter, onFilter}: {state: ProjectsOverview; sessions: ScopedSession[]; filter: string; onFilter: (id: string) => void}) {
  const open = sessions.filter(s => !isSettled(s));
  if (state.computers.length < 2 && filter === 'all') {
    // One environment needs no switcher; its name and state still show.
    const computer = state.computers[0];
    if (!computer) return null;
    const online = state.live[computer.computerId]?.online ?? false;
    return <View style={[ui.row, styles.single]}>
      <Icon name="laptop" size={16} color={ink.secondary}/>
      <Text style={type(13.5, 'medium', ink.primary, 1.3)}>{computer.name}</Text>
      <Dot color={online ? ink.ok : ink.tertiary}/>
      <Text style={type(13, 'regular', ink.secondary, 1.3)}>{online ? plural(open.length, 'session') : 'offline'}</Text>
    </View>;
  }
  const chips = [{id: 'all', label: 'All', count: open.length, online: null as boolean | null},
    ...state.computers.map(c => ({id: c.computerId, label: c.name, count: open.filter(s => s.computerId === c.computerId).length,
      online: state.live[c.computerId]?.online ?? false}))];
  return <ScrollView horizontal showsHorizontalScrollIndicator={false} style={{flexGrow: 0, marginHorizontal: -16}} contentContainerStyle={styles.chips}>
    {chips.map(chip => {
      const on = filter === chip.id;
      return <Pressable key={chip.id} accessibilityRole="tab" accessibilityState={{selected: on}}
        accessibilityLabel={`${chip.label}, ${plural(chip.count, 'session')}`} onPress={() => onFilter(chip.id)}
        style={[styles.chip, on && styles.chipOn, chip.id === 'all' && {paddingLeft: 14}]}>
        {chip.online !== null ? <Icon name="laptop" size={16} color={on ? 'rgba(255,255,255,0.68)' : ink.secondary}/> : null}
        <Text numberOfLines={1} style={type(13.5, 'regular', on ? '#FFFFFF' : ink.primary, 1.2)}>{chip.label}</Text>
        {chip.online === false ? <Dot color={on ? 'rgba(255,255,255,0.5)' : ink.tertiary} size={6}/> : null}
        <Text style={type(13.5, 'regular', on ? 'rgba(255,255,255,0.68)' : ink.tertiary, 1.2)}>{chip.count}</Text>
      </Pressable>;
    })}
  </ScrollView>;
}

function Section({title, count}: {title: string; count?: number}) {
  return <View style={styles.sec}>
    <Text style={type(14, 'semibold', ink.sectionInk, 1.3)}>{title}</Text>
    {count !== undefined ? <Text style={type(13, 'regular', ink.sectionCount, 1.3)}>{count}</Text> : null}
  </View>;
}

function Sessions({state, sessions, filter, onFilter, now, bottomInset, page, notice}: {
  state: ProjectsOverview; sessions: ScopedSession[]; filter: string; onFilter: (id: string) => void; now: number;
  bottomInset: number; page: React.RefObject<React.ComponentRef<typeof ScrollView> | null>; notice: {id: number; value: string} | null;
}) {
  // Where this list sits on screen, so the long-press menu lines up with the held row.
  const box = useRef<React.ComponentRef<typeof View>>(null);
  const [frame, setFrame] = useState({top: 0, height: 800});
  const shown = filter === 'all' ? sessions : sessions.filter(s => s.computerId === filter);
  const zones = panelZones(shown);
  const computers = filter === 'all' ? state.computers : state.computers.filter(c => c.computerId === filter);
  const offline = computers.filter(c => state.live[c.computerId] && !state.live[c.computerId].online && state.live[c.computerId].checkedAt);
  const synced = Math.max(0, ...computers.map(c => state.live[c.computerId]?.syncedAt ?? 0));
  const checking = computers.every(c => !state.live[c.computerId]?.checkedAt);

  const [openKey, setOpenKey] = useState<string | null>(null);
  const [swipe, setSwipe] = useState<SwipeState | null>(null);
  const [settledOpen, setSettledOpen] = useState(false);
  const [undo, setUndo] = useState<{id: number; title: string; undo: () => void} | null>(null);
  const [toast, setToast] = useState<{id: number; value: string} | null>(null);
  const [lastNotice, setLastNotice] = useState(notice);
  if (notice !== lastNotice) {
    setLastNotice(notice);
    if (notice) setToast(notice);
  }
  const feedback = panelFeedbackBottom(bottomInset, !!undo);
  const [menuTarget, setMenuTarget] = useState<{scoped: ScopedSession; zone: Zone; top: number; height: number} | null>(null);
  const [renaming, setRenaming] = useState<ScopedSession | null>(null);
  const needsCard = useRef<ZoneScrollHandle>(null);
  const rowTops = useRef(new Map<string, number>());
  const say = (value: string) => setToast({id: Date.now(), value});

  // A session leaving a zone folds away where it stood while it grows into the next one.
  const [needsRows, needsLeft] = useLeavingList(zones.needsYou, keyOf);
  const [recentRows, recentLeft] = useLeavingList(zones.recent, keyOf);
  const [settledRows, settledLeft] = useLeavingList(zones.settled, keyOf);
  const openNeeds = openKey && zones.needsYou.some(s => sessionKey(s.computerId, s.session.id) === openKey) ? openKey : null;
  const heights = zoneHeights(zones.needsYou.length, !!openNeeds);
  // The section's outer AutoHeight folds the last tray away. Keep its inner scroll viewport stable during that fold.
  const needsLimit = heights.needs || (needsRows.some(row => row.key === openKey) ? PANEL_HEIGHTS.needsOpen : PANEL_HEIGHTS.needsCollapsed);
  const toggle = (key: string) => {
    const next = openNeeds === key ? null : key;
    setOpenKey(next);
    if (next) {
      // Bring the opened tile to the top of Needs you, keeping the tray's inset above it.
      const scrollTo = () => needsCard.current?.scrollTo((rowTops.current.get(next) ?? 0) - TILE.inset);
      setTimeout(scrollTo, 60);
      setTimeout(scrollTo, 400);
    }
  };
  const handlers: RowHandlers = {
    swipe,
    setSwipe,
    guard: () => { if (!swipe) return false; setSwipe(null); return true; },
    onMenu: (scoped, zone, top, height) => { setSwipe(null); setMenuTarget({scoped, zone, top: top - frame.top, height}); },
    onSettle: scoped => {
      if (openKey === sessionKey(scoped.computerId, scoped.session.id)) setOpenKey(null);
      const back = steward.settle(scoped.computerId, scoped.session.id);
      setUndo({id: Date.now(), title: scoped.session.title, undo: back});
    },
    onRestore: scoped => {
      steward.restore(scoped.computerId, scoped.session.id);
      say(scoped.session.status === 'needs_you' || scoped.session.status === 'failed' || scoped.mark?.markedUnread ? 'Back in Needs you' : 'Back in Recent');
    },
    onMarkRead: scoped => {
      steward.setUnread(scoped.computerId, scoped.session.id, false);
      say('Marked as read');
    },
  };
  const menuItems = (target: {scoped: ScopedSession; zone: Zone}): (MenuItemSpec | '-')[] => target.zone === 'settled'
    ? [{id: 'rename', icon: 'pencil', label: 'Rename'}, {id: 'restore', icon: 'restore', label: 'Restore'}]
    : [{id: 'rename', icon: 'pencil', label: 'Rename'},
      target.scoped.mark?.markedUnread ? {id: 'read', icon: 'reply', label: 'Mark as read'} : {id: 'unread', icon: 'unread', label: 'Mark as unread'},
      '-', {id: 'settle', icon: 'archive', label: 'Settle', quiet: true}];
  const pick = (id: string) => {
    const target = menuTarget;
    setMenuTarget(null);
    if (!target) return;
    const {scoped} = target;
    setTimeout(() => {
      if (id === 'rename') setRenaming(scoped);
      else if (id === 'restore') handlers.onRestore(scoped);
      else if (id === 'settle') handlers.onSettle(scoped);
      else if (id === 'read') handlers.onMarkRead(scoped);
      else if (id === 'unread') {
        steward.setUnread(scoped.computerId, scoped.session.id, true);
        say('Marked as unread');
      }
    }, 140);
  };
  const empty = !checking && !shown.length && !offline.length;
  // A session settled earlier that came back on its own flashes once in its new zone.
  const flashed = (scoped: ScopedSession) => state.resurfaced[sessionKey(scoped.computerId, scoped.session.id)];
  return <View ref={box} style={{flex: 1}} onLayout={() => box.current?.measureInWindow((_x, top, _w, height) => setFrame({top, height}))}>
    <ScrollView ref={page} style={{flex: 1}} contentContainerStyle={[styles.scroll, {paddingBottom: bottomInset + 24}]}
      keyboardShouldPersistTaps="handled" onScrollBeginDrag={() => { if (swipe) setSwipe(null); }}>
      <Switcher state={state} sessions={sessions} filter={filter} onFilter={onFilter}/>
      {checking ? <Text style={[type(15, 'regular', ink.intro, 1.45), styles.intro]}>Checking your environments…</Text> : null}
      {offline.map(c => <View key={c.computerId} style={{marginTop: 12}}>
        <Notice tone="error" text={`${c.name} is offline`} action="Retry"
          onAction={() => { void steward.refresh(c.computerId).catch(() => {}); }}/>
      </View>)}
      {empty ? <View style={[ui.card, {marginTop: 18}]}>
        <Text style={type(16, 'medium')}>No sessions yet</Text>
      </View> : null}
      {needsRows.length ? <AutoHeight animateChanges={false} appear={allEntering(needsRows)} leaving={!zones.needsYou.length}>
        <Section title="Needs you" count={zones.needsYou.length}/>
        <ZoneCard ref={needsCard} maxHeight={needsLimit} swiping={swipe?.zone === 'needs'} fadeHeight={openNeeds ? 18 : 30}>
          {needsRows.map(({key, item: scoped, leaving, entering}) => <View key={key} onLayout={e => { rowTops.current.set(key, e.nativeEvent.layout.y); }}>
            {/* An approved session keeps its open card while it folds out of Needs you. */}
            <AutoHeight appear={entering} leaving={leaving} onLeft={() => needsLeft(key)} changeKey={(leaving ? openKey : openNeeds) === key}>
              <NeedsRow scoped={scoped} now={now} open={(leaving ? openKey : openNeeds) === key} onToggle={() => toggle(key)}
                flash={flashed(scoped)} handlers={handlers}/>
            </AutoHeight>
          </View>)}
        </ZoneCard>
      </AutoHeight> : null}
      {shown.length && zones.recent.length + zones.needsYou.length ? <View>
        <Section title="Recent" count={zones.recent.length}/>
        <ZoneCard maxHeight={heights.recent} swiping={swipe?.zone === 'recent'}>
          {recentRows.length ? recentRows.map(({key, item: scoped, leaving, entering}) => <AutoHeight key={key} appear={entering} leaving={leaving}
            onLeft={() => recentLeft(key)}>
            <RecentRow scoped={scoped} now={now} flash={flashed(scoped)} handlers={handlers}/>
          </AutoHeight>)
            : <Text style={[type(14, 'regular', ink.secondary, 1.4), {paddingVertical: 10, paddingHorizontal: 8}]}>Nothing else open</Text>}
        </ZoneCard>
      </View> : null}
      {settledRows.length ? <SettledDrawer open={settledOpen} count={zones.settled.length} swiping={swipe?.zone === 'settled'}
        appear={allEntering(settledRows)} leaving={!zones.settled.length}
        onToggle={() => {
          setSettledOpen(open => !open);
          if (!settledOpen) setTimeout(() => page.current?.scrollToEnd({animated: true}), 400);
        }}>
        {settledRows.map(({key, item: scoped, leaving, entering}) => <AutoHeight key={key} appear={entering} leaving={leaving}
          onLeft={() => settledLeft(key)}>
          <SettledRow scoped={scoped} now={now} handlers={handlers}/>
        </AutoHeight>)}
      </SettledDrawer> : null}
      {synced && !empty ? <Text style={[type(12.5, 'regular', '#55627A', 1.4), {marginTop: 14, marginHorizontal: 4}]}>
        {syncedLine(synced, computers.filter(c => state.live[c.computerId]?.online).map(c => c.name))}
      </Text> : null}
    </ScrollView>
    <UndoBar message={undo} bottom={feedback.undo} onHide={() => setUndo(null)}
      onUndo={() => { const current = undo; setUndo(null); current?.undo(); }}/>
    <Toast text={toast} bottom={feedback.toast}/>
    <RowMenu target={menuTarget} items={menuTarget ? menuItems(menuTarget) : []} now={now} frameHeight={frame.height}
      onPick={pick} onClose={() => setMenuTarget(null)}/>
    <RenameDialog target={renaming} onClose={() => setRenaming(null)} onSaved={() => say('Renamed')}/>
  </View>;
}

/** A zone whose rows all arrived after the Panel was shown grows in with them. */
function allEntering(rows: ShownRow<ScopedSession>[]): boolean {
  return rows.length > 0 && rows.every(row => row.entering);
}

/** Settled: a 44 dp glass bar under Recent that opens in place into the same glass tray of tiles. */
function SettledDrawer({open, count, swiping, appear, leaving, onToggle, children}: {
  open: boolean; count: number; swiping: boolean; appear: boolean; leaving: boolean; onToggle: () => void; children: React.ReactNode;
}) {
  const [turn] = useState(() => new Animated.Value(open ? 1 : 0));
  useEffect(() => {
    Animated.timing(turn, {toValue: open ? 1 : 0, duration: 300, easing: EASE, useNativeDriver: true}).start();
  }, [open, turn]);
  // The tray stays mounted while it folds shut, then goes.
  const [tray, setTray] = useState(open);
  if (open && !tray) setTray(true);
  return <AutoHeight animateChanges={false} appear={appear} leaving={leaving} style={[styles.settled, open && styles.settledOpen]}>
    <Pressable accessibilityRole="button" accessibilityState={{expanded: open}} accessibilityLabel={`Settled, ${plural(count, 'session')}`}
      onPress={onToggle} style={styles.settledBar}>
      <Icon name="archive" size={17} color="#5B677A"/>
      <Text style={type(14, 'semibold', ink.sectionInk, 1.3)}>Settled</Text>
      <Text style={type(14, 'regular', '#5B677A', 1.3)}>{`· ${plural(count, 'session')}`}</Text>
      <View style={{flex: 1}}/>
      <Animated.View style={{transform: [{rotate: turn.interpolate({inputRange: [0, 1], outputRange: ['0deg', '180deg']})}]}}>
        <Icon name="chevronDown" size={16} color="#5B677A" strokeWidth={2}/>
      </Animated.View>
    </Pressable>
    {tray ? <AutoHeight appear={open} leaving={!open} onLeft={() => setTray(false)}>
      <ZoneCard flat maxHeight={PANEL_HEIGHTS.settledOpen - PANEL_HEIGHTS.settledBar} swiping={swiping}>{children}</ZoneCard>
    </AutoHeight> : null}
  </AutoHeight>;
}

function Computers({state, onOpen, onAdd, onRelay}: {state: ProjectsOverview; onOpen: (computerId: string) => void; onAdd: () => void; onRelay: () => void}) {
  const remove = (computerId: string, name: string) => Alert.alert(`Remove ${name}?`, undefined,
    [{text: 'Cancel', style: 'cancel'}, {text: 'Remove', style: 'destructive', onPress: () => { void steward.removeComputer(computerId); }}]);
  return <View style={{marginTop: 12, gap: 10}}>
    {state.computers.map(c => {
      const live = state.live[c.computerId];
      return <View key={c.computerId} style={ui.card}>
        <Pressable onPress={() => onOpen(c.computerId)} accessibilityRole="button" accessibilityLabel={`${c.name} settings`} style={[ui.row, {gap: 12}]}>
          <View style={styles.laptop}><Icon name="laptop" size={24} color={ink.secondary}/></View>
          <View style={{flex: 1, minWidth: 0}}>
            <Text numberOfLines={1} style={type(18, 'display', ink.primary, 1.2)}>{c.name}</Text>
            <View style={[ui.row, {gap: 6}]}>
              <Dot color={live?.online ? ink.ok : ink.tertiary}/>
              <Text style={type(13, 'regular', ink.secondary, 1.35)}>
                {[c.location, live?.online ? plural(live.sessions.length, 'session') : 'offline'].filter(Boolean).join(' · ')}
              </Text>
            </View>
          </View>
          <View style={[ui.row, {gap: 4}]}>{c.agents.map(a => <ProviderTile key={a.provider} provider={a.provider} size={24}/>)}</View>
          <Icon name="chevronRight" size={20} color={ink.secondary}/>
        </Pressable>
        <View style={[ui.row, {gap: 8, marginTop: 14}]}>
          <PillButton label="Shared folders" variant="secondary" size="sm" onPress={() => onOpen(c.computerId)} style={{flex: 1}}/>
          {c.relay ? <PillButton label="Relay settings" variant="outline" size="sm" onPress={onRelay} style={{flex: 1}}/> :
            <PillButton label="Remove" variant="outline" size="sm" onPress={() => remove(c.computerId, c.name)} style={{flex: 1}}/>}
        </View>
      </View>;
    })}
    <PillButton label="Manage Taku Relay" variant="secondary" onPress={onRelay}/>
    <PillButton label="Connect an environment" icon="plus" onPress={onAdd} style={{marginTop: 4}}/>
  </View>;
}

const styles = StyleSheet.create({
  page: {flex: 1, backgroundColor: 'transparent'},
  head: {flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', minHeight: 52, paddingTop: 6, paddingLeft: 18, paddingRight: 12},
  scroll: {paddingHorizontal: 16},
  intro: {marginTop: 18, marginHorizontal: 2},
  single: {gap: 8, marginTop: 6, alignSelf: 'flex-start', paddingHorizontal: 12, minHeight: 36, borderRadius: 18, backgroundColor: 'rgba(255,255,255,0.62)'},
  chips: {gap: 8, paddingTop: 6, paddingBottom: 2, paddingHorizontal: 16},
  chip: {flexDirection: 'row', alignItems: 'center', gap: 7, height: 36, paddingLeft: 11, paddingRight: 13, borderRadius: 18,
    backgroundColor: 'rgba(255,255,255,0.62)'},
  chipOn: {backgroundColor: '#1B1B1B'},
  sec: {flexDirection: 'row', alignItems: 'baseline', gap: 8, marginTop: 16, marginBottom: 8, marginHorizontal: 4},
  settled: {marginTop: 12, borderRadius: 22, overflow: 'hidden', backgroundColor: 'rgba(255,255,255,0.52)', borderWidth: 1, borderColor: 'rgba(255,255,255,0.55)'},
  settledOpen: {borderRadius: TILE.trayRadius, backgroundColor: 'rgba(255,255,255,0.48)', borderColor: 'rgba(255,255,255,0.65)'},
  settledBar: {flexDirection: 'row', alignItems: 'center', gap: 8, height: 42, paddingLeft: 16, paddingRight: 14},
  menu: {position: 'absolute', top: 52, right: 12, minWidth: 220, paddingVertical: 6, borderRadius: 18, backgroundColor: 'rgba(255,255,255,0.97)',
    shadowColor: '#14202D', shadowOpacity: 0.18, shadowRadius: 18, shadowOffset: {width: 0, height: 8}, elevation: 8},
  menuItem: {flexDirection: 'row', alignItems: 'center', gap: 12, minHeight: 48, paddingHorizontal: 16},
  laptop: {width: 44, height: 44, borderRadius: 13, backgroundColor: '#EEF1F5', alignItems: 'center', justifyContent: 'center'},
});
