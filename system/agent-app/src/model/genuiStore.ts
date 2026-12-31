import {createStore} from 'zustand/vanilla';
import {parseMainReply, parseUiRequest, presentationRequest, presentationSourceId, sameMainReplySource, type CardPresentation, type UiRequest} from './genui.ts';
import {record, type Json} from './session.ts';
import {parsePinCapability, type PinCapability} from './panel.ts';

export const canSyncMatter = (presentation: CardPresentation): boolean => presentation.kind === 'matter' || presentation.reply.lifecycle.phase === 'completed';

interface GenUiCardState {
  id: string;
  threadId: string;
  presentation: CardPresentation;
  request: UiRequest;
  sourceId: string;
  meta: Json;
  hydrated: boolean;
  hydrationError: string;
  /** The native business revision; the pin directory has its own. */
  nativeRevision: number;
  pin: PinCapability | null;
  syncError: string;
}

interface GenUiState {cards: Record<string, GenUiCardState>}

/** One owner for a card's source data and pin state across recycled chat rows and panels. */
export const genUiStore = createStore<GenUiState>()(() => ({cards: {}}));

export const cardId = (threadId: string, key: string) => `${threadId}/${key}`;
export const getCard = (id: string) => genUiStore.getState().cards[id];

export function updateCard(id: string, update: (card: GenUiCardState) => GenUiCardState): void {
  genUiStore.setState(state => {
    const current = state.cards[id];
    if (!current) return state;
    const next = update(current);
    return next === current ? state : {cards: {...state.cards, [id]: next}};
  });
}

export function ensureCard(threadId: string, presentation: CardPresentation): string {
  const request = presentationRequest(presentation), id = cardId(threadId, request.key);
  if (getCard(id)) return id;
  genUiStore.setState(current => ({cards: {...current.cards, [id]: {
    id, threadId, presentation, request, sourceId: presentationSourceId(presentation), meta: {},
    hydrated: false, hydrationError: '', nativeRevision: 0, pin: null, syncError: '',
  }}}));
  return id;
}

/** A newer revision of the same reply, or another source of the same matter, replaces the card's data. */
export function applyPresentation(id: string, presentation: CardPresentation): boolean {
  let changed = false;
  updateCard(id, current => {
    const request = presentationRequest(presentation), sourceId = presentationSourceId(presentation);
    if (presentation.kind === 'primary') {
      const reply = presentation.reply, previous = current.presentation;
      if (previous.kind !== 'primary' || !sameMainReplySource(previous.reply, reply) || reply.revision <= previous.reply.revision) return current;
      changed = true;
      return {...current, presentation, request, sourceId, nativeRevision: 0, meta: {}};
    }
    if (current.presentation.kind === 'primary' || !sourceId || current.sourceId === sourceId) return current;
    changed = true;
    return {...current, presentation, request, sourceId};
  });
  return changed;
}

/** Native snapshots carry the presentation identity; the client validates it like any other reply. */
export function parseMatterPresentation(raw: unknown, threadId: string): CardPresentation | null {
  const value = record(raw);
  if (value.kind === 'primary') {
    const reply = parseMainReply(value.reply, threadId);
    return reply?.card ? {kind: 'primary', reply: {...reply, card: reply.card}} : null;
  }
  if (value.kind !== 'matter') return null;
  const request = parseUiRequest(value.request);
  return request ? {kind: 'matter', request, sourceId: typeof value.sourceId === 'string' ? value.sourceId : ''} : null;
}

/**
 * One native snapshot carries two independently versioned projections. A directory-only change must
 * not be discarded because the business revision did not move.
 */
export function applyMatterSnapshot(value: unknown): boolean {
  const snapshot = record(value);
  if (snapshot.schema !== 'taku.matter/1' || typeof snapshot.matterId !== 'string'
    || typeof snapshot.revision !== 'number' || !Number.isSafeInteger(snapshot.revision)) return false;
  const id = snapshot.matterId, revision = snapshot.revision;
  if (!getCard(id)) return false;

  const pin = parsePinCapability(snapshot.pin);
  if (pin) updateCard(id, card => {
    // Lease events and explicit reads may finish out of order. Directory state has
    // its own revision even when the business revision is unchanged.
    if (card.pin && pin.listRevision < card.pin.listRevision) return card;
    return JSON.stringify(pin) === JSON.stringify(card.pin) ? card : {...card, pin};
  });

  const request = parseUiRequest(snapshot.request), current = getCard(id);
  if (!request || request.key !== current.request.key) return false;
  if (!current.hydrated || current.hydrationError) updateCard(id, card => ({...card, hydrated: true, hydrationError: ''}));
  if (revision <= current.nativeRevision) return true;
  const presentation = parseMatterPresentation(snapshot.presentation, current.threadId);
  if (presentation?.kind === 'primary') applyPresentation(id, presentation);
  updateCard(id, card => {
    const accepted = {...card, nativeRevision: revision, syncError: ''};
    if (presentation?.kind !== card.presentation.kind) return accepted;
    const meta = record(snapshot.meta);
    return presentation.kind === 'matter'
      ? {...accepted, meta, presentation, request: presentation.request, sourceId: presentation.sourceId || card.sourceId}
      : {...accepted, meta};
  });
  return true;
}
