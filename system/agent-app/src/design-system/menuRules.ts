/**
 * Menu Divider Rules (Figma 4144:540): "Two items use no divider. With more than two items insert
 * one divider before Delete or other destructive actions." Ordinary items never get dividers.
 *
 * @param destructive whether each item, in order, is destructive (destructive items go last)
 * @returns the index of the item the single divider goes before, or -1 for none
 */
export function menuDividerBefore(destructive: readonly boolean[]): number {
  if (destructive.length <= 2) return -1;
  const first = destructive.indexOf(true);
  return first > 0 ? first : -1;
}
