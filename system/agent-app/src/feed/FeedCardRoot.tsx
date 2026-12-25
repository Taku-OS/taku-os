/** `TakuFeedCard` root: renders one FeedCard body (`taku.feed-card/1`) using NSH GenUI (`taku-nsh-1`) or readable fallback for historical records. */
import React, {Component, useCallback, useEffect, useMemo, useState, type ReactNode} from 'react';
import {StyleSheet, View} from 'react-native';
import {JSONUIProvider, Renderer, createStateStore, type Spec} from '@json-render/react-native';
import {validateFeedSpec} from './feedCatalog';
import {FeedActionError, FeedBackdrop, feedRegistry} from './feedRegistry';
import {FeedStatus, FeedText} from './feedVisual';
import {CardSurfaceContext, CardThemeContext} from './cardTheme';
import {dispatchAction, getCard, onCardChanged, reportCardHeight, type DispatchResult} from './native';

import {extractNshProjectRef, type NshProjectRef} from '../model/nshGenUi';
import {NshGenUiSurface} from '../components/NshGenUiSurface';

export type FeedCard = {
  schema: 'taku.feed-card/1';
  id: string;
  summary: string;
  source: {id: string; app: string; package?: string; icon?: string};
  layout?: {span?: 'full' | 'half'; surface?: 'card' | 'control' | 'media'};
  ui: {
    catalog: string;
    project?: Partial<NshProjectRef>;
    spec?: Spec;
    state?: Record<string, unknown>;
  };
  actions?: Record<string, {label?: string; intent: {type: string}}>;
  [key: string]: unknown;
};

export function parseFeedCard(json: string | null): FeedCard | null {
  if (!json) return null;
  try {
    const card = JSON.parse(json);
    if (card?.schema !== 'taku.feed-card/1' || !card.ui) return null;
    if (card.ui.catalog === 'taku-nsh-1' && card.ui.project) return card as FeedCard;
    // Historical legacy cards are still parseable strictly to render their stored readable summary.
    if (typeof card.summary === 'string' && card.summary.trim().length > 0) return card as FeedCard;
    return null;
  } catch {
    return null;
  }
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

/** The existing Connector flow needs its interactive actions, including email replies. */
function ConnectorCardView({card, spec, onDispatch, onHeight}: {
  card: FeedCard;
  spec: Spec;
  onDispatch: (actionId: string, values: Record<string, unknown>) => Promise<DispatchResult>;
  onHeight?: (height: number) => void;
}) {
  const stateKey = JSON.stringify(card.ui.state ?? {});
  // A republished card with new initial state starts from that state.
  // eslint-disable-next-line react-hooks/exhaustive-deps
  const store = useMemo(() => createStateStore(JSON.parse(stateKey)), [card.id, stateKey]);
  const [actionError, setActionError] = useState<string | null>(null);
  const issues = useMemo(() => card.ui.catalog === 'taku-feed-1'
    ? validateFeedSpec(spec, card.ui.state ?? {}, new Set(Object.keys(card.actions ?? {})))
    : [{element: '(card)', message: `unsupported catalog ${card.ui.catalog}`}], [card, spec]);
  useEffect(() => { if (issues.length) console.warn(`[feed] ${card.id} spec rejected`, issues); }, [card.id, issues]);
  const handlers = useMemo(() => ({
    dispatch: async (params: Record<string, unknown>) => {
      const actionId = String(params.actionId ?? '');
      const select = Array.isArray(params.select) ? params.select.filter((p): p is string => typeof p === 'string') : [];
      const values = Object.fromEntries(select.map(path => [path, store.get(path) ?? null]));
      const result = await onDispatch(actionId, values);
      if (!result.ok) throw new Error(result.message);
    },
  }), [onDispatch, store]);
  const half = card.layout?.span === 'half';
  // Text is drawn on the light glass surface, or over the photo of a media card.
  const backdrop = (card.layout as {surface?: string} | undefined)?.surface === 'media' ? 'photo' : 'light';
  // Feed cards are always the light variant (cardTheme.ts).
  return <View collapsable={false} style={[styles.root, half && styles.half]} onLayout={e => onHeight?.(e.nativeEvent.layout.height)}>
    <CardThemeContext.Provider value="light"><CardSurfaceContext.Provider value="feed"><FeedActionError.Provider value={setActionError}>
      {issues.length ? <Summary text={card.summary}/> : <CardBoundary key={card.id} fallback={card.summary}>
        <JSONUIProvider registry={feedRegistry} store={store} handlers={handlers}>
          <FeedBackdrop.Provider value={backdrop}>
            <Renderer spec={spec} registry={feedRegistry} includeStandard={false}/>
          </FeedBackdrop.Provider>
        </JSONUIProvider>
      </CardBoundary>}
    </FeedActionError.Provider></CardSurfaceContext.Provider></CardThemeContext.Provider>
    {actionError ? <View style={styles.error}><FeedStatus text={actionError} state="error"/></View> : null}
  </View>;
}

function SummaryFallback({text}: {text: string}) {
  return (
    <View style={styles.fallback} testID="feed-legacy-summary">
      <FeedText text={text || 'Card content is unavailable.'} tone="secondary"/>
    </View>
  );
}

/** Pure card body: renders NSH project via SurfaceControlViewHost, or readable fallback for legacy cards. */
export function FeedCardView({card, onDispatch, onHeight}: {
  card: FeedCard;
  onDispatch: (actionId: string, values: Record<string, unknown>) => Promise<DispatchResult>;
  onHeight?: (height: number) => void;
}) {
  if (card.source?.id === 'agent' && card.id.startsWith('rec.connector.') && card.ui.catalog === 'taku-feed-1' && card.ui.spec) {
    return <ConnectorCardView card={card} spec={card.ui.spec} onDispatch={onDispatch} onHeight={onHeight}/>;
  }
  return <NshCardView card={card} onHeight={onHeight}/>;
}

function NshCardView({card, onHeight}: {card: FeedCard; onHeight?: (height: number) => void}) {
  const project = useMemo(() => {
    if (card.ui.catalog !== 'taku-nsh-1') return null;
    const raw = card.ui.project ?? {};
    return extractNshProjectRef({
      schema: 'taku.nsh-genui/1',
      presentationRef: raw.presentationRef ?? `feed:${card.id}`,
      projectId: raw.projectId,
      projectRevision: raw.projectRevision ?? 1,
      artifactKey: raw.artifactKey,
      buildId: raw.buildId,
      params: raw.params ?? card.ui.state,
      fallbackText: card.summary,
    });
  }, [card]);

  const half = card.layout?.span === 'half';
  return (
    <View
      collapsable={false}
      style={[styles.root, half && styles.half]}
      onLayout={(e) => onHeight?.(e.nativeEvent.layout.height)}
    >
      <CardThemeContext.Provider value="light">
        <CardSurfaceContext.Provider value="feed">
          {project ? (
            <NshGenUiSurface
              project={project}
              surface="feed"
              height={half ? 180 : 280}
              fallbackText={card.summary}
            />
          ) : (
            <SummaryFallback text={card.summary}/>
          )}
        </CardSurfaceContext.Provider>
      </CardThemeContext.Provider>
    </View>
  );
}

/** Registered with AppRegistry as `TakuFeedCard`; initial props `{cardId}`. */
export default function FeedCardRoot({cardId}: {cardId: string}) {
  const [version, setVersion] = useState(0);
  // eslint-disable-next-line react-hooks/exhaustive-deps
  const card = useMemo(() => parseFeedCard(getCard(cardId)), [cardId, version]);
  useEffect(() => {
    const subscription = onCardChanged(cardId, () => setVersion((v) => v + 1));
    return () => subscription.remove();
  }, [cardId]);
  const onDispatch = useCallback((actionId: string, values: Record<string, unknown>) => dispatchAction(cardId, actionId, values), [cardId]);
  const onHeight = useCallback((height: number) => reportCardHeight(cardId, Math.ceil(height)), [cardId]);
  if (!card) return <View style={styles.root} onLayout={e => onHeight(e.nativeEvent.layout.height)}/>;
  return <FeedCardView card={card} onDispatch={onDispatch} onHeight={onHeight}/>;
}

const styles = StyleSheet.create({
  root: {backgroundColor: 'transparent', alignSelf: 'stretch'},
  half: {aspectRatio: 1},
  fallback: {padding: 12},
  error: {marginTop: 8},
});
