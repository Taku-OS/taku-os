/**
 * Where a Settings dialog fits (`InlineDialog`), in dp. The host's height is measured by JavaScript and the
 * keyboard by the native side, at different moments, so the keyboard comes in as a position
 * (`useKeyboardTop`): only the part of the host below it is covered, and a host Android has already
 * resized for the keyboard has none. Where even [minHeight] does not fit, the card keeps it and gives up
 * the space above it first, then the space below: it never collapses to nothing.
 */
export function dialogSpace({hostHeight, keyboardTop, insetTop, insetBottom, margin, minHeight}: {
  hostHeight: number; keyboardTop: number | null; insetTop: number; insetBottom: number; margin: number; minHeight: number;
}): {paddingTop: number; paddingBottom: number; maxHeight: number} {
  // The keyboard covers the navigation bar, so it replaces that inset.
  const covered = keyboardTop === null ? insetBottom : Math.max(0, hostHeight - keyboardTop);
  const maxHeight = Math.max(Math.min(minHeight, hostHeight), hostHeight - insetTop - covered - 2 * margin);
  const paddingBottom = Math.min(covered + margin, hostHeight - maxHeight);
  return {paddingTop: hostHeight - maxHeight - paddingBottom, paddingBottom, maxHeight};
}

/**
 * Whether the title and buttons can stay in place while the content between them scrolls. Where that
 * would leave the content less than [minBody] (landscape with the keyboard, very large text), the whole
 * card scrolls instead. [frame] is the card's own padding and gaps.
 */
export function pinsDialogActions({maxHeight, title, actions, frame, minBody}: {
  maxHeight: number; title: number; actions: number; frame: number; minBody: number;
}): boolean {
  return maxHeight - title - actions - frame >= minBody;
}

/** Which end of a field shows when all of it does not fit: the input is at its start, the error at its end. */
export type RevealAlign = 'start' | 'end';

/**
 * The smallest scroll from [offset] that shows a field, with up to [margin] around it. A field taller
 * than the viewport shows its [align] end.
 */
export function revealOffset({offset, viewport, top, height, margin, align}: {
  offset: number; viewport: number; top: number; height: number; margin: number; align: RevealAlign;
}): number {
  const around = Math.min(margin, Math.max(0, (viewport - height) / 2));
  const showsEnd = top + height + around - viewport;
  const showsStart = top - around;
  return Math.max(0, align === 'end'
    ? Math.max(showsEnd, Math.min(offset, showsStart))
    : Math.min(showsStart, Math.max(offset, showsEnd)));
}
