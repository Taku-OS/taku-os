/** `TakuFeedCard` root: renders one FeedCard body (`taku.feed-card/1`) for the native Home shell. */
import React, {Component, createContext, useCallback, useContext, useEffect, useMemo, useRef, useState, type ComponentType, type ReactNode, type RefObject} from 'react';
import {StyleSheet, View, type GestureResponderEvent} from 'react-native';
import {JSONUIProvider, Renderer, createStateStore, type Spec} from '@json-render/react-native';
import type {StateStore} from '@json-render/core';
import {repairFeedSpec, validateFeedSpec, type FeedIssue, type FeedSpec} from './feedCatalog';
import {FeedActionError, FeedBackdrop, feedRegistry} from './feedRegistry';
import {FeedStatus, FeedText} from './feedVisual';
import {CardSurfaceContext, CardThemeContext} from './cardTheme';
import {createCardStore} from './cardStore';
import {cardInput, dispatchAction, getCard, getCardState, onCardChanged, onCardState, reportCardHeight, reportCardIssues, selectCardElement, touchCard, type DispatchResult} from './native';

export type FeedCard = {
  schema: 'taku.feed-card/1'; id: string; summary: string;
  source: {id: string; app: string; package?: string; icon?: string};
  layout?: {span?: 'full' | 'half'; surface?: 'card' | 'control'};
  ui: {catalog: string; spec: Spec; state?: Record<string, unknown>};
  actions?: Record<string, {pending?: boolean; label?: string; intent: {type: string}}>;
  /** Present on live cards (CONTRACT.md "Live cards"). */
  live?: {status?: 'writing' | 'skeleton' | 'attaching' | 'ready' | 'failed'; writing?: boolean; attaching?: boolean};
  [key: string]: unknown;
};

export function parseFeedCard(json: string | null): FeedCard | null {
  if (!json) return null;
  try {
    const card = JSON.parse(json);
    return card?.schema === 'taku.feed-card/1' && card.ui?.spec ? card as FeedCard : null;
  } catch { return null; }
}

function Summary({text}: {text: string}) {
  return <FeedText text={text} tone="secondary"/>;
}

/** A spec that validated can still throw while rendering; fall back to the card summary, never blank. */
class CardBoundary extends Component<{fallback: string; children: ReactNode}, {failed: boolean}> {
  state = {failed: false};
  static getDerivedStateFromError() { return {failed: true}; }
  componentDidCatch(error: unknown) { console.warn('[feed] card render failed; showing summary', error); }
  render() { return this.state.failed ? <Summary text={this.props.fallback}/> : this.props.children; }
}

// ---- Pointing at an element of a draft ---------------------------------------------------------

export type SelectedElement = {id: string; type: string; props: Record<string, unknown>};
export type ElementRect = {x: number; y: number; width: number; height: number};
type Box = {getBoundingClientRect?: () => ElementRect; children?: ArrayLike<Box>};
type Target = {id: string; node: Box | null};

const LONG_PRESS_MS = 500;
const SLOP_DP = 10;

/** Set while a live card is shown: element wrappers tell the card which of them the finger is on. */
const Pending = createContext<FeedCard['actions']>(undefined);
const Selecting = createContext<{ids: Map<unknown, string>; touched: (target: Target) => void} | null>(null);

/**
 * Around one spec element of a draft. `display: contents` gives the wrapper no box, so the element
 * lays out exactly as it does without it; it only sits on the touch's bubbling path.
 */
function SelectTarget({element, children}: {element: {children?: unknown}; children: ReactNode}) {
  const selecting = useContext(Selecting);
  const actions = useContext(Pending);
  const node = useRef<React.ComponentRef<typeof View>>(null);
  const id = selecting?.ids.get(element.children);
  if (!selecting || id === undefined) return children;
  const control = element as {type?: string; props?: {flex?: number}};
  const button = ['Button', 'IconButton', 'Link', 'SlideToAct'].includes(control.type ?? '') && actions?.[id];
  return <View ref={node} style={button ? {flex: control.props?.flex, opacity: button.pending ? 0.6 : 1} : styles.contents} onTouchStart={() => selecting.touched({id, node: node.current as unknown as Box | null})}>{children}</View>;
}

type RegistryComponent = ComponentType<{element: {children?: unknown}; [key: string]: unknown}>;
/** json-render has no per-element hook; its registry is a plain map of components, so each entry is wrapped. */
const selectableRegistry = Object.fromEntries(Object.entries(feedRegistry as unknown as Record<string, RegistryComponent>).map(([type, Inner]) => {
  const Selectable = (props: {element: {children?: unknown}}) => <SelectTarget element={props.element}><Inner {...props}/></SelectTarget>;
  Selectable.displayName = `Selectable(${type})`;
  return [type, Selectable];
})) as unknown as typeof feedRegistry;

/** Bounds of an element in dp inside the card: the union of what its wrapper holds. */
function boundsIn(root: Box | null, node: Box | null): ElementRect | null {
  try {
    const origin = root?.getBoundingClientRect?.();
    if (!origin || !node) return null;
    const boxes = Array.from(node.children ?? [], child => child.getBoundingClientRect?.()).filter((r): r is ElementRect => !!r && (r.width > 0 || r.height > 0));
    if (!boxes.length) return null;
    const left = Math.min(...boxes.map(r => r.x)), top = Math.min(...boxes.map(r => r.y));
    const right = Math.max(...boxes.map(r => r.x + r.width)), bottom = Math.max(...boxes.map(r => r.y + r.height));
    const dp = (value: number) => Math.round(value * 10) / 10;
    return {x: dp(left - origin.x), y: dp(top - origin.y), width: dp(right - left), height: dp(bottom - top)};
  } catch { return null; }
}

/**
 * Long press inside a draft selects the element under the finger; the same element again, or the
 * card's own space (its root element), clears it. It watches touches without becoming their
 * responder, so presses and scrolling go on as before; what the held finger would press on release
 * is skipped (`held`).
 */
function useSelection(spec: FeedSpec, onSelect: ((element: SelectedElement | null, rect: ElementRect | null) => void) | undefined,
  rootRef: RefObject<React.ComponentRef<typeof View> | null>, heldRef: RefObject<boolean>, pendingId?: string) {
  const touch = useRef<{target: Target | null; timer?: ReturnType<typeof setTimeout>; x: number; y: number}>({target: null, x: 0, y: 0});
  const selected = useRef<string | null>(null);
  const cancel = useCallback(() => { clearTimeout(touch.current.timer); touch.current.timer = undefined; }, []);
  useEffect(() => { selected.current = null; return cancel; }, [spec, cancel]);
  const context = useMemo(() => !onSelect ? null : {
    ids: new Map<unknown, string>(Object.entries(spec.elements).map(([id, element]) => [element.children, id])),
    // Handlers run innermost first: the first to report is the element under the finger.
    touched: (target: Target) => { touch.current.target ??= target; },
  }, [spec, onSelect]);
  const handlers = useMemo(() => !onSelect ? {} : {
    onTouchStart: (event: GestureResponderEvent) => {
      const {target} = touch.current;
      touch.current.target = null;
      cancel();
      heldRef.current = false;
      if (event.nativeEvent.touches.length > 1) return;
      if (pendingId) touchCard(pendingId, target?.id ?? '', JSON.stringify(boundsIn(rootRef.current, target?.node ?? null)));
      touch.current.x = event.nativeEvent.pageX;
      touch.current.y = event.nativeEvent.pageY;
      touch.current.timer = setTimeout(() => {
        touch.current.timer = undefined;
        heldRef.current = true;
        const element = target && target.id !== spec.root ? spec.elements[target.id] : undefined;
        if (!target || !element || target.id === selected.current) { selected.current = null; onSelect(null, null); return; }
        selected.current = target.id;
        const whole = rootRef.current as unknown as Box | null, size = whole?.getBoundingClientRect?.();
        onSelect({id: target.id, type: element.type, props: element.props ?? {}},
          boundsIn(whole, target.node) ?? {x: 0, y: 0, width: size?.width ?? 0, height: size?.height ?? 0});
      }, LONG_PRESS_MS);
    },
    onTouchMove: (event: GestureResponderEvent) => {
      if (Math.abs(event.nativeEvent.pageX - touch.current.x) > SLOP_DP || Math.abs(event.nativeEvent.pageY - touch.current.y) > SLOP_DP) cancel();
    },
    onTouchEnd: cancel,
    onTouchCancel: cancel,
  }, [spec, onSelect, cancel, rootRef, heldRef, pendingId]);
  return {context, handlers};
}

/** What is rendered for one card version: the repaired spec and what validation still finds in it. */
function checkCard(card: FeedCard, state: Record<string, unknown>): {spec: FeedSpec; issues: FeedIssue[]} {
  if (card.ui.catalog !== 'taku-feed-1') return {spec: card.ui.spec as FeedSpec, issues: [{element: '(card)', message: `unsupported catalog ${card.ui.catalog}`}]};
  try {
    const spec = JSON.parse(JSON.stringify(card.ui.spec)) as FeedSpec;
    const notes = repairFeedSpec(spec, state, card.actions);
    if (notes.length) console.info(`[feed] ${card.id} repaired`, notes);
    return {spec, issues: validateFeedSpec(spec, state, new Set(Object.keys(card.actions ?? {})))};
  } catch (error) {
    return {spec: card.ui.spec as FeedSpec, issues: [{element: '(spec)', message: error instanceof Error ? error.message : String(error)}]};
  }
}

/**
 * Pure card body: shared by the native root and the web gallery. Without `store` it keeps the
 * card's state in memory (gallery, tests); the native root passes its adapter over `CardState`.
 */
export function FeedCardView({card, onDispatch, onHeight, store: external, onIssues, onSelect}: {
  card: FeedCard;
  onDispatch: (actionId: string, values: Record<string, unknown>) => Promise<DispatchResult>;
  onHeight?: (height: number) => void;
  store?: StateStore;
  /** Called once per card version with what validation found (empty when sound). */
  onIssues?: (issues: FeedIssue[]) => void;
  /** Given for a live card: long press selects an element, or clears the selection with nulls. */
  onSelect?: (element: SelectedElement | null, rect: ElementRect | null) => void;
}) {
  const stateKey = JSON.stringify(card.ui.state ?? {});
  // A republished card with new initial state starts from that state.
  // eslint-disable-next-line react-hooks/exhaustive-deps
  const memory = useMemo(() => external ? null : createStateStore(JSON.parse(stateKey)), [external, card.id, stateKey]);
  const store = external ?? memory!;
  const [actionError, setActionError] = useState<string | null>(null);
  // One check per card version, against the state realised at that moment; state changes alone do not repeat it.
  const {spec, issues} = useMemo(() => checkCard(card, store.getSnapshot()), [card, store]);
  useEffect(() => {
    if (issues.length) console.warn(`[feed] ${card.id} spec rejected`, issues);
    onIssues?.(issues);
  }, [card.id, issues, onIssues]);
  const root = useRef<React.ComponentRef<typeof View>>(null);
  /** True from the moment a long press fires until the next touch begins. */
  const held = useRef(false);
  const {context: selecting, handlers: touches} = useSelection(spec, onSelect, root, held, card.live && card.live.status !== 'ready' ? card.id : undefined);
  // While a long press holds the finger down, its release must not also press or toggle what is under it.
  const guarded = useMemo<StateStore>(() => !onSelect ? store : {
    ...store,
    set: (path, value) => { if (!held.current) store.set(path, value); },
    update: updates => { if (!held.current) store.update(updates); },
  }, [store, onSelect, held]);
  const handlers = useMemo(() => ({
    dispatch: async (params: Record<string, unknown>) => {
      if (held.current) return;
      const actionId = String(params.actionId ?? '');
      const select = Array.isArray(params.select) ? params.select.filter((p): p is string => typeof p === 'string') : [];
      const values = Object.fromEntries(select.map(path => [path, store.get(path) ?? null]));
      const result = await onDispatch(actionId, values);
      if (!result.ok) throw new Error(result.message);
    },
  }), [onDispatch, store, held]);
  const half = card.layout?.span === 'half';
  // Text is drawn on the light glass surface, or over the photo of a media card.
  const backdrop = (card.layout as {surface?: string} | undefined)?.surface === 'media' ? 'photo' : 'light';
  const registry = selecting ? selectableRegistry : feedRegistry;
  // Feed cards are always the light variant (cardTheme.ts).
  return <View ref={root} collapsable={false} style={[styles.root, half && styles.half]} onLayout={e => onHeight?.(e.nativeEvent.layout.height)} {...touches}>
    <CardThemeContext.Provider value="light"><CardSurfaceContext.Provider value="feed"><FeedActionError.Provider value={setActionError}>
      {issues.length ? <Summary text={card.summary}/> : <CardBoundary key={card.id} fallback={card.summary}>
        <JSONUIProvider registry={registry} store={guarded} handlers={handlers}>
          <FeedBackdrop.Provider value={backdrop}><Selecting.Provider value={selecting}><Pending.Provider value={card.actions}>
            <Renderer spec={spec as Spec} registry={registry} includeStandard={false}/>
          </Pending.Provider></Selecting.Provider></FeedBackdrop.Provider>
        </JSONUIProvider>
      </CardBoundary>}
    </FeedActionError.Provider></CardSurfaceContext.Provider></CardThemeContext.Provider>
    {actionError ? <View style={styles.error}><FeedStatus text={actionError} state="error"/></View> : null}
  </View>;
}

/** Registered with AppRegistry as `TakuFeedCard`; initial props `{cardId}`. */
export default function FeedCardRoot({cardId}: {cardId: string}) {
  const [version, setVersion] = useState(0);
  // version is the change signal from onCardChanged; the card itself is read from native, and one
  // card version is one distinct JSON text.
  // eslint-disable-next-line react-hooks/exhaustive-deps
  const json = useMemo(() => getCard(cardId), [cardId, version]);
  const card = useMemo(() => parseFeedCard(json), [json]);
  const store = useMemo(() => createCardStore({
    read: () => getCardState(cardId),
    write: (path, valueJson) => cardInput(cardId, path, valueJson),
    // Only consulted while native keeps no state for the card (an older build).
    initial: () => parseFeedCard(getCard(cardId))?.ui.state ?? {},
  }), [cardId]);
  useEffect(() => {
    const changed = onCardChanged(cardId, () => { setVersion(v => v + 1); store.refresh(); });
    const state = onCardState(cardId, () => store.refresh());
    return () => { changed.remove(); state.remove(); };
  }, [cardId, store]);
  const onDispatch = useCallback((actionId: string, values: Record<string, unknown>) => dispatchAction(cardId, actionId, values), [cardId]);
  const onHeight = useCallback((height: number) => reportCardHeight(cardId, Math.ceil(height)), [cardId]);
  const onIssues = useCallback((issues: FeedIssue[]) => reportCardIssues(cardId, JSON.stringify(issues)), [cardId]);
  const onSelect = useCallback((element: SelectedElement | null, rect: ElementRect | null) =>
    selectCardElement(cardId, JSON.stringify(element), JSON.stringify(element ? rect : null)), [cardId]);
  if (!card) return <View style={styles.root} onLayout={e => onHeight(e.nativeEvent.layout.height)}/>;
  return <FeedCardView card={card} onDispatch={onDispatch} onHeight={onHeight} store={store} onIssues={onIssues}
    onSelect={card.live ? onSelect : undefined}/>;
}

const styles = StyleSheet.create({
  root: {backgroundColor: 'transparent', alignSelf: 'stretch'},
  half: {aspectRatio: 1},
  error: {marginTop: 8},
  contents: {display: 'contents'},
});
