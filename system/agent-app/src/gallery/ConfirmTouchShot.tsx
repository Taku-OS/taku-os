/**
 * `?confirm=bill|batch`, in a development build only (app/components.tsx): a broker card at the end
 * of a real list, for the touch probe in tests/confirm-touch-device. The cards, Confirm's guard and
 * the rows' clock are the chat's own (QuestionCards, useRowsMoved); the list follows and browses
 * through the chat's reducer and marks a move wherever the chat does; the keyboard reaches it as
 * on the chat (onImeInsets, sheetSpace); the sidebar slides on the native driver, takes no touch
 * while it leaves and stamps the rows when it is gone. Answers go to a counter, never to a service.
 *
 * The probe line at the top lists what JS received, in order, and never moves the list: its
 * accessibility label is the JSON the probe reads (movedAt at full precision, the counts, the
 * Details and sidebar states and the last 40 events, each numbered).
 */
import React, {useCallback, useEffect, useLayoutEffect, useRef, useState, useSyncExternalStore, type RefObject} from 'react';
import {Animated, FlatList, LogBox, Platform, Pressable, StyleSheet, Text, TextInput, View, useWindowDimensions,
  type NativeScrollEvent, type NativeSyntheticEvent} from 'react-native';
import {useSafeAreaInsets} from 'react-native-safe-area-context';
import {chatInk, Label} from '../chat/ChatLabel';
import {answerAndFollow, createChatScrollState, createScrollIntent, distanceFromBottom, followTicket, nextScrollIntent,
  reduceChatScroll, type ChatScrollEvent, type ScrollIntentEvent} from '../chat/chatScroll';
import {chatMetrics, themedStyles} from '../chat/chatTheme';
import {ConfirmTouchLog, PendingCard, ServiceConfirmCard, type ConfirmTouchEvent} from '../chat/QuestionCards';
import {slideSidebarIn, slideSidebarOut} from '../chat/sidebarSlide';
import {useRowsMoved} from '../chat/useRowsMoved';
import {onImeInsets, showKeyboard} from '../native/agent';
import {serviceConfirm} from '../model/serviceConfirm';
import {serviceBatchQuestion, serviceCallQuestion} from '../model/serviceConfirmFixture';
import type {Json} from '../model/session';
import {sheetSpace, type ImeGeometry} from '../model/sheetGeometry';

type DetailsState = 'folded' | 'open' | 'fading';
type SidebarState = 'closed' | 'open' | 'closing';
type Entry = {n: number; type: string; js: number} & Record<string, unknown>;

interface ProbeView {
  seq: number;
  log: Entry[];
  counts: {confirm: number; modify: number; cancel: number};
  details: DetailsState;
  sidebar: SidebarState;
  keyboard: boolean;
}

const LOG_SIZE = 40;

/** What the probe line shows, kept outside React so a touch is listed the moment JS receives it. */
function createProbeStore() {
  let view: ProbeView = {seq: 0, log: [], counts: {confirm: 0, modify: 0, cancel: 0}, details: 'folded', sidebar: 'closed', keyboard: false};
  const listeners = new Set<() => void>();
  const publish = (next: ProbeView) => { view = next; listeners.forEach(listener => listener()); };
  const push = (type: string, fields: Record<string, unknown> = {}, change: Partial<ProbeView> = {}) => {
    const n = view.seq + 1;
    publish({...view, ...change, seq: n, log: [...view.log.slice(1 - LOG_SIZE), {n, type, js: performance.now(), ...fields}]});
  };
  return {
    subscribe: (listener: () => void) => { listeners.add(listener); return () => { listeners.delete(listener); }; },
    get: () => view,
    push,
    /** Confirm's guard: each event with the Details and sidebar as they were when JS received it. */
    touch: (event: ConfirmTouchEvent) => push(event.type, {...event, details: view.details, sidebar: view.sidebar}),
    answered: (decision: string) => {
      const key = decision === 'confirm' || decision === 'modify' || decision === 'cancel' ? decision : null;
      push('answer', {decision}, key ? {counts: {...view.counts, [key]: view.counts[key] + 1}} : {});
    },
    /** A tap on Details: open from folded, fading out from open until the card next lays out. */
    details: () => {
      const next: DetailsState = view.details === 'folded' ? 'open' : 'fading';
      push('details', {state: next}, {details: next});
    },
    /** The card's own move: the layout that ends a fade-out leaves the Details folded. */
    cardMoved: (movedAt: number) => {
      const folded = view.details === 'fading';
      push('card', {movedAt, ...(folded ? {foldLaidOut: true} : {})}, folded ? {details: 'folded'} : {});
    },
    sidebar: (state: SidebarState, fields: Record<string, unknown> = {}) => push('sidebar', {state, ...fields}, {sidebar: state}),
    keyboard: (visible: boolean) => push('keyboard', {visible}, {keyboard: visible}),
  };
}

type ProbeStore = ReturnType<typeof createProbeStore>;

const SAMPLE = [
  'Here is the plan: one model per image, saved to this phone when it is ready.',
  'The first image is a plush character; the second keeps its pose and colours.',
  'Both run on your Taku account. Nothing starts until you confirm.',
  'You can open the details to see every parameter the call sends.',
];
const rows = Array.from({length: 10}, (_, i) => ({id: `row-${i}`, text: SAMPLE[i % SAMPLE.length]}));

export default function ConfirmTouchShot({variant}: {variant: 'bill' | 'batch'}) {
  const insets = useSafeAreaInsets(), {width, height} = useWindowDimensions();
  const [store] = useState(createProbeStore);
  const [question] = useState(() => variant === 'batch' ? serviceBatchQuestion() : serviceCallQuestion());
  const bill = serviceConfirm(question);
  // A development build's warning bar would sit over the composer the probe taps.
  useEffect(() => {
    LogBox.ignoreAllLogs(true);
    return () => LogBox.ignoreAllLogs(false);
  }, []);
  // The sidebar over the conversation: open, or sliding out with no touch, until it is gone.
  const [layer, setLayer] = useState<{closing: boolean} | null>(null);
  const [drawer] = useState(() => new Animated.Value(0));
  const {movedAt, markMoved} = useRowsMoved(!!layer, drawer);
  // After useRowsMoved's own layout effect: the stamp the sidebar's leaving left.
  useLayoutEffect(() => { if (!layer) store.sidebar('closed', {movedAt: movedAt.current}); }, [layer, store, movedAt]);
  const nativeIme = Platform.OS === 'android' && Number(Platform.Version) >= 30;
  const [ime, setIme] = useState<ImeGeometry | null>(null);
  useEffect(() => {
    if (!nativeIme) return;
    const subscription = onImeInsets(setIme);
    return () => subscription.remove();
  }, [nativeIme]);
  const keyboard = !!ime?.visible;
  useEffect(() => { store.keyboard(keyboard); }, [keyboard, store]);
  const space = sheetSpace(nativeIme ? ime : null, height, 0);

  const list = useRef<FlatList<(typeof rows)[number]>>(null);
  const scrollState = useRef(createChatScrollState(false, `confirm-touch/${variant}`));
  const intent = useRef(createScrollIntent());
  const metrics = useRef({contentHeight: 0, viewportHeight: 0, offsetY: 0});
  const markScroll = (event: ScrollIntentEvent) => { intent.current = nextScrollIntent(intent.current, event); };
  const dispatchScroll = useCallback((event: ChatScrollEvent) => {
    const {state, effect} = reduceChatScroll(scrollState.current, event);
    scrollState.current = state;
    if (effect === 'none') return;
    intent.current = createScrollIntent();
    const native = list.current?.getNativeScrollRef();
    if (native) native.scrollToEnd({animated: effect !== 'toBottomInstant'});
    else list.current?.scrollToEnd({animated: effect !== 'toBottomInstant'});
  }, []);
  const onScroll = (event: NativeSyntheticEvent<NativeScrollEvent>) => {
    const {contentOffset, contentSize, layoutMeasurement} = event.nativeEvent;
    markMoved();
    metrics.current = {contentHeight: contentSize.height, viewportHeight: layoutMeasurement.height, offsetY: contentOffset.y};
    dispatchScroll({type: 'scrolled', distance: distanceFromBottom(contentSize.height, layoutMeasurement.height, contentOffset.y),
      byUser: intent.current.byUser, spacerActive: false});
  };
  // One dp more or less above the card: the rows move as under a streaming reply.
  const [grown, setGrown] = useState(false);
  const nudge = () => { store.push('nudge'); setGrown(value => !value); };
  const answer = (key: string, response: Json) => {
    void answerAndFollow(followTicket(scrollState.current), async () => { store.answered(String(response.decision ?? '')); return true; }, dispatchScroll);
  };
  const browse = () => { dispatchScroll({type: 'browse'}); store.details(); };
  const cardMoved = () => { markMoved(); store.cardMoved(movedAt.current); };
  const openSidebar = () => { setLayer({closing: false}); store.sidebar('open'); slideSidebarIn(drawer); };
  const closeSidebar = () => {
    setLayer(current => current && {closing: true});
    store.sidebar('closing');
    slideSidebarOut(drawer, () => setLayer(null));
  };

  return <ConfirmTouchLog.Provider value={store.touch}>
    <View style={[styles.root, {paddingTop: insets.top}]}>
      <ProbeLine store={store} movedAt={movedAt} variant={variant}/>
      <View style={[styles.flex, {paddingBottom: space.bottom}]}>
        <Animated.View pointerEvents={layer ? 'none' : 'box-none'} importantForAccessibility={layer ? 'no-hide-descendants' : 'auto'}
          style={[styles.flex, {transform: [{translateX: drawer.interpolate({inputRange: [0, 1], outputRange: [0, width]})}]}]}>
          <View style={styles.controls}>
            <Pressable accessibilityRole="button" accessibilityLabel="Probe: nudge" onPress={nudge} style={styles.control}><Label role="meta">Move rows</Label></Pressable>
            <Pressable accessibilityRole="button" accessibilityLabel="Probe: open sidebar" onPress={openSidebar} style={styles.control}><Label role="meta">Sidebar</Label></Pressable>
          </View>
          <FlatList ref={list} data={rows} keyExtractor={row => row.id} style={styles.flex} contentContainerStyle={styles.rows}
            renderItem={({item}) => <Label style={styles.row}>{item.text}</Label>}
            ListFooterComponent={<View>
              <View style={{height: grown ? 2 : 1}}/>
              {bill
                ? <ServiceConfirmCard question={question} card={bill} language="en" busy={false} movedAt={movedAt} markMoved={cardMoved}
                  onBrowse={browse} onAnswer={answer}/>
                : <PendingCard question={question} language="en" busy={false} movedAt={movedAt} markMoved={cardMoved}
                  onAnswer={answer} onOpenRequest={() => {}}/>}
            </View>}
            keyboardShouldPersistTaps="handled" keyboardDismissMode="on-drag" scrollEventThrottle={32} onScroll={onScroll}
            onLayout={event => {
              const viewport = event.nativeEvent.layout.height;
              if (Math.abs(viewport - metrics.current.viewportHeight) < 1) return;
              markMoved();
              metrics.current.viewportHeight = viewport;
              store.push('listResized', {height: viewport, movedAt: movedAt.current});
              const {contentHeight, offsetY} = metrics.current;
              dispatchScroll({type: 'contentResized', withinPinSettle: false,
                distance: contentHeight > 0 ? distanceFromBottom(contentHeight, viewport, offsetY) : undefined});
            }}
            onContentSizeChange={(_width, content) => {
              markMoved();
              metrics.current.contentHeight = content;
              const {viewportHeight, offsetY} = metrics.current;
              dispatchScroll({type: 'contentResized', withinPinSettle: false,
                distance: viewportHeight > 0 ? distanceFromBottom(content, viewportHeight, offsetY) : undefined});
            }}
            onScrollBeginDrag={() => { markScroll('dragBegin'); dispatchScroll({type: 'dragBegin'}); store.push('dragBegin'); }}
            onScrollEndDrag={event => { onScroll(event); markScroll('dragEnd'); }}
            onMomentumScrollBegin={() => markScroll('momentumBegin')}
            onMomentumScrollEnd={event => { onScroll(event); markScroll('momentumEnd'); }}/>
          {/* As on the chat: above the navigation bar, and on the keyboard while it is up (space.bottom). */}
          <TextInput accessibilityLabel="Probe: message" placeholder="Message" placeholderTextColor={chatInk.muted}
            onFocus={() => { void showKeyboard().catch(() => {}); }} style={[styles.composer, {marginBottom: 8 + (keyboard ? 0 : insets.bottom)}]}/>
        </Animated.View>
        {layer && <Animated.View pointerEvents={layer.closing ? 'none' : 'auto'}
          style={[StyleSheet.absoluteFill, styles.sidebar, {transform: [{translateX: drawer.interpolate({inputRange: [0, 1], outputRange: [-width, 0]})}]}]}>
          <Pressable accessibilityRole="button" accessibilityLabel="Probe: close sidebar" onPress={closeSidebar} style={styles.control}>
            <Label role="meta">Close</Label>
          </Pressable>
        </Animated.View>}
      </View>
    </View>
  </ConfirmTouchLog.Provider>;
}

/**
 * The probe line: fixed in size above the list, so nothing it shows moves a row. It shows movedAt,
 * the counts and states and the latest event; its accessibility label carries the whole log.
 */
function ProbeLine({store, movedAt, variant}: {store: ProbeStore; movedAt: RefObject<number>; variant: string}) {
  const view = useSyncExternalStore(store.subscribe, store.get);
  // movedAt is a ref every move writes; the line reads it once a frame.
  const [moved, setMoved] = useState(0);
  useEffect(() => {
    let frame = 0;
    const read = () => { setMoved(movedAt.current); frame = requestAnimationFrame(read); };
    frame = requestAnimationFrame(read);
    return () => cancelAnimationFrame(frame);
  }, [movedAt]);
  const report = JSON.stringify({probe: 'confirm-touch', variant, movedAt: moved, seq: view.seq, counts: view.counts,
    details: view.details, sidebar: view.sidebar, keyboard: view.keyboard, log: view.log});
  return <View accessible accessibilityLabel={report} pointerEvents="none" style={styles.probe}>
    <Text numberOfLines={1} style={styles.probeText}>{`movedAt ${moved} · seq ${view.seq}`}</Text>
    <Text numberOfLines={1} style={styles.probeText}>{`confirm ${view.counts.confirm} · modify ${view.counts.modify} · cancel ${view.counts.cancel}`}</Text>
    <Text numberOfLines={1} style={styles.probeText}>{`details ${view.details} · sidebar ${view.sidebar} · keyboard ${view.keyboard ? 'on' : 'off'}`}</Text>
    <Text numberOfLines={1} style={styles.probeText}>{view.log.length ? describe(view.log[view.log.length - 1]) : ''}</Text>
  </View>;
}

function describe(entry: Entry): string {
  const at = typeof entry.at === 'number' ? ` at ${entry.at}` : '';
  const verdict = entry.verdict === true ? ' taken' : entry.verdict === false ? ' refused' : '';
  const judged = typeof entry.movedAt === 'number' ? ` movedAt ${entry.movedAt}` : '';
  const through = entry.goesThrough === true ? ' goes through' : entry.goesThrough === false ? ' refused' : '';
  return `#${entry.n} ${entry.type}${at}${judged}${verdict}${through} · js ${entry.js.toFixed(3)}`;
}

const styles = themedStyles(() => StyleSheet.create({
  root: {flex: 1, backgroundColor: chatInk.page}, flex: {flex: 1},
  probe: {height: 76, overflow: 'hidden', paddingHorizontal: chatMetrics.side, paddingVertical: 8, gap: 2, backgroundColor: chatInk.surface},
  probeText: {fontFamily: 'TakuCode', fontSize: 11, lineHeight: 15, color: chatInk.ink},
  controls: {height: 56, flexDirection: 'row', gap: 8, alignItems: 'center', paddingHorizontal: chatMetrics.side},
  control: {minHeight: 48, justifyContent: 'center', paddingHorizontal: 16, borderRadius: 24, backgroundColor: chatInk.control},
  rows: {paddingHorizontal: chatMetrics.side, gap: chatMetrics.itemGap, paddingBottom: chatMetrics.itemGap},
  row: {color: chatInk.secondary},
  composer: {height: 56, marginHorizontal: chatMetrics.side, marginTop: 8, paddingHorizontal: 16, borderRadius: 28,
    backgroundColor: chatInk.surface, color: chatInk.ink},
  sidebar: {backgroundColor: chatInk.surface, paddingTop: 64, paddingHorizontal: chatMetrics.side},
}));
