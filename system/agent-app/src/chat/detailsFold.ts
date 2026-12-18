/**
 * The taku_service card's Details, free of React Native. The card takes its opened or folded
 * height in one layout and only the details' opacity moves. Opening lays them out, then fades them
 * in; folding fades them out while they still hold their room, then lays the card out without them,
 * so nothing moves under a finger during a fade. With Remove animations on there is no fade.
 */

export const DETAILS_FADE = {inMs: 150, outMs: 100} as const;

/** [open]: what the user last asked for. [laidOut]: the details take room in the card (open, or fading out). */
export interface DetailsFold {
  open: boolean;
  laidOut: boolean;
}

export type DetailsFoldEvent = {type: 'toggle'; still: boolean} | {type: 'fadedOut'};

export const FOLDED: DetailsFold = {open: false, laidOut: false};

export function reduceDetailsFold(state: DetailsFold, event: DetailsFoldEvent): DetailsFold {
  switch (event.type) {
    case 'toggle':
      return state.open ? {open: false, laidOut: !event.still} : {open: true, laidOut: true};
    case 'fadedOut':
      // Reopened during the fade: the details stay.
      return state.open ? state : FOLDED;
  }
}

/**
 * The fade toward where the details are heading; none once they have left. With Remove animations
 * on it takes 0 ms, which lands it at once: details fading out when the setting turns on still leave.
 */
export function detailsFade(state: DetailsFold, still: boolean): {to: 0 | 1; ms: number} | null {
  if (!state.laidOut) return null;
  return {to: state.open ? 1 : 0, ms: still ? 0 : state.open ? DETAILS_FADE.inMs : DETAILS_FADE.outMs};
}
