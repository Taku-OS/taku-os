/**
 * Where a Settings dialog fits (`InlineDialog`), in dp. The keyboard is taken off once, here, as the
 * part of the dialog's host that it covers (`useImeBottom`): a host Android has already resized for the
 * keyboard is measured shorter and has nothing covered, so its height is not reduced again.
 */
export function dialogSpace({hostHeight, keyboard, insetTop, insetBottom, margin}: {
  hostHeight: number; keyboard: number; insetTop: number; insetBottom: number; margin: number;
}): {paddingTop: number; paddingBottom: number; maxHeight: number} {
  const paddingTop = insetTop + margin;
  // The keyboard covers the navigation bar, so the larger of the two counts, not their sum.
  const paddingBottom = Math.max(insetBottom, keyboard) + margin;
  return {paddingTop, paddingBottom, maxHeight: Math.max(0, hostHeight - paddingTop - paddingBottom)};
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

/**
 * The smallest scroll from [offset] that shows a field, with up to [margin] around it. A field taller
 * than the viewport shows its end: the input and its error rather than its label.
 */
export function revealOffset({offset, viewport, top, height, margin}: {
  offset: number; viewport: number; top: number; height: number; margin: number;
}): number {
  const around = Math.min(margin, Math.max(0, (viewport - height) / 2));
  const showsEnd = top + height + around - viewport;
  const showsStart = top - around;
  return Math.max(0, showsEnd, Math.min(offset, showsStart));
}
