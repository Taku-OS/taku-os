/** How the numbers a card is handed are read. A card is not type checked, so one can arrive as anything. */

/** What a card is handed as a number: one, or a text that is one. */
export const amount = (value: unknown): number | undefined => {
  const number = typeof value === "string" && value.trim() ? Number(value) : value;
  return typeof number === "number" && Number.isFinite(number) ? number : undefined;
};

/** How large a card asks for something to be, or [usual] where that is no length: "sm", 0, less than nothing, without end. */
export const sized = (asked: unknown, usual: number): number => {
  const size = amount(asked);
  return size !== undefined && size > 0 ? size : usual;
};

/** How much [value] is of [max], from 0 to 100: none where it is no number, and of 100 where [max] is no number above zero. */
export const percent = (value: unknown, max?: unknown): number => {
  const [part, whole] = [amount(value) ?? 0, sized(max, 100)];
  // Of 100 it is a percentage already, and dividing would take a little off some: 57.5 / 100 * 100 is less than 57.5.
  if (whole === 100) return Math.min(100, Math.max(0, part));
  // Divided first, as 100 times a very large number is without end.
  return Math.min(1, Math.max(0, part / whole)) * 100;
};
