/**
 * How the taku_service card's Details open and fold, free of React and Reanimated: the timings,
 * where the chat list goes in the same frames, and when Confirm takes a press. The functions marked
 * as worklets also run on the UI thread, where the card measures itself and scrolls the list.
 */
import {chatMotion} from './chatTheme';

/**
 * The chat drawer's timings and curve: 280 ms to open, 220 ms to fold, zero overshoot. Opening
 * fades the details in after 45 % of the way; folding has them gone by 30 %. With Remove
 * animations on, the card and the list land at once and only the details fade, for 150 ms: in
 * once the card has opened, out before it folds.
 */
export const FOLD = {
  openMs: chatMotion.drawerMs, closeMs: chatMotion.drawerCloseMs, ease: chatMotion.drawerEase,
  fadeInFrom: 0.45, fadeOutBy: 0.3, reducedFadeMs: 150,
} as const;

/** A fold from progress [from] to [to] takes its share of the full time: a reversal retraces only what it covered. */
export function foldDuration(from: number, to: number): number {
  'worklet';
  return Math.round((to > from ? FOLD.openMs : FOLD.closeMs) * Math.abs(to - from));
}

/** The list's offset at open progress p is base + span × p, for one motion and any reversal of it. */
export interface ListPath {
  base: number;
  span: number;
}

/** How far the list's content reaches below its viewport once the card rests open, and folded (may be negative). */
export interface RestingReach {
  open: number;
  folded: number;
}

/** Where the card and the readable band are, in the list's coordinates, as the details start to open. */
export interface OpenGeometry {
  offset: number;
  cardBottom: number;
  triggerTop: number;
  detailsHeight: number;
  /** Under the title row, and above the composer by one item gap. */
  visibleTop: number;
  visibleBottom: number;
  reach: RestingReach;
}

/**
 * Opening moves the list up just enough for the whole card to show above the composer: none when
 * it fits, the details' full height when the card sits on the composer. It never lifts the
 * Details row under the title row (the rest is read by scrolling on), nor past where the list can rest.
 */
export function openPath(geometry: OpenGeometry): ListPath {
  'worklet';
  const {offset, cardBottom, triggerTop, detailsHeight, visibleTop, visibleBottom, reach} = geometry;
  const needed = Math.max(0, cardBottom + detailsHeight - visibleBottom);
  const span = Math.min(needed, Math.max(0, triggerTop - visibleTop), Math.max(0, reach.open - offset));
  return {base: offset, span};
}

/** Folding brings the list back only as far as it must to rest without the details: the card's bottom stays put on the composer. */
export function foldPath(offset: number, reach: RestingReach): ListPath {
  'worklet';
  const span = Math.max(0, offset - Math.max(0, reach.folded));
  return {base: offset - span, span};
}

/** How far the list rests from its end once the card rests (open or folded) with the list at [offset]. */
export function restingDistance(reach: RestingReach, open: boolean, offset: number): number {
  'worklet';
  return Math.max(0, (open ? reach.open : reach.folded) - offset);
}

/**
 * Where the Details are heading, and the motion in flight (numbered, so the end of a motion that a
 * second tap reversed is not taken for the end of the reversal); null once the card rests.
 */
export interface FoldState {
  open: boolean;
  motion: number | null;
  runs: number;
}

export type FoldEvent = {type: 'toggle'} | {type: 'settled'; motion: number};

export const FOLDED: FoldState = {open: false, motion: null, runs: 0};

export function reduceFold(state: FoldState, event: FoldEvent): FoldState {
  switch (event.type) {
    case 'toggle':
      return {open: !state.open, motion: state.runs + 1, runs: state.runs + 1};
    case 'settled':
      return state.motion === event.motion ? {...state, motion: null} : state;
  }
}

/**
 * Confirm's Pressable props as the card is now. Confirm spends credits, so while the card moves it
 * takes no touch and looks the same. Disabled refuses a gesture as it starts, and a Pressable is
 * offered a gesture only then: one that starts mid-motion never becomes its press, even if it lifts
 * once the card rests. A press that started at rest and lifts mid-motion does nothing.
 */
export function confirmPress(state: FoldState, busy: boolean, confirm: () => void): {disabled: boolean; onPress: () => void} {
  const rests = state.motion === null;
  return {disabled: busy || !rests, onPress: () => { if (rests) confirm(); }};
}
