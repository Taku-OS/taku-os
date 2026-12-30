/**
 * How a number turns to its next value: what room each of its characters has at every moment, worked out before
 * anything moves. All of it follows one progress from 0 to 1, and the number is laid out as wide as its places are
 * then. So what stands beside it, in the number's own row or in one around it, is never out of step with it, and a
 * place that comes or goes is never drawn over another. What all places give and take adds up to one way from the width
 * the number had to the one it will have, never wider than both but where a wider digit goes by.
 */

/** How wide each of some texts is laid out, see `extents`. */
export type Widths = Readonly<Record<string, number>>;

/** A character and its place on the reel it stands on. The reel shows the slot it is at, and turns up to higher ones. */
export interface Glyph {
  slot: number;
  text: string;
  /** How wide it is laid out alone. */
  width: number;
}

/** What a value is at some moments of the progress, the first at 0 and the last at 1, and in a straight line between them. */
type Course = readonly (readonly [progress: number, value: number])[];

/** One place of a number: a digit, a separator between them, or all that is printed before or after it. */
export interface Place {
  /**
   * Where it is counted from the decimal point, which has 0 whether it is written or not, so that the same place of two
   * numbers has the same key. What is printed around the number is without end away from it.
   */
  key: number;
  glyphs: Glyph[];
  /** The slot the reel shows when it sets off, and when it is there. */
  from: number;
  to: number;
  /** How much farther on than its character is wide the next place begins, as it sets off and when it is there. */
  gap: readonly [from: number, to: number];
  /** How far on the next place begins. A place that comes has all its room before it is seen, and one that goes keeps it until it is not. */
  room: (progress: number) => number;
  /** Of its ink. */
  alpha: Course;
}

/** Sets off fast and lands slowly, so a number can be read before it rests. */
export const LAND: [number, number, number, number] = [0.4, 0.28, 0.23, 1];
/** A step of one takes 280 ms, one of sixty or more 620. */
export const countingTime = (distance: number) => 280 + 340 * Math.min(1, Math.log(Math.max(1, Math.abs(distance))) / Math.log(60));
/** A turn straight to what the digits are now. */
export const TURN_MS = 320;

/** What goes is gone in the first third, and what comes is seen in the last: never both. */
const GONE = 0.35;
/** The part of the window's height in which characters come and go, above and below where any of them reaches. */
export const SOFT_EDGE = 0.12;

/** From [from] to [to], both kept outside of the stretch from [start] to [end]. */
const between = (from: number, to: number, start: number, end: number): Course => [[0, from], [start, from], [end, to], [1, to]];

const mixed = (from: number, to: number, part: number) => from + (to - from) * part;

/** How much of a change that takes the stretch from [start] to [end] is done at [progress]: it sets off and ends at rest. */
const swell = (progress: number, start = 0, end = 1) => Math.sin((Math.PI / 2) * Math.min(1, Math.max(0, (progress - start) / (end - start)))) ** 2;

/** How much is seen of a character that is [away] slots from the middle of its window. That of two neighbors is 1 in all. */
const visible = (away: number) => 1 - swell(Math.abs(away));

/** The value of [course] at [progress]. */
export function along(course: Course, progress: number): number {
  const next = Math.min(course.length - 1, Math.max(1, course.findIndex(([at]) => at >= progress)));
  const [[start, from], [end, to]] = [course[next - 1]!, course[next]!];
  return start === end ? to : mixed(from, to, (progress - start) / (end - start));
}

/** How far the curve of a CSS `cubic-bezier` is once [part] of its time has gone. */
export function eased([x1, y1, x2, y2]: readonly [number, number, number, number], part: number): number {
  const at = (one: number, two: number, way: number) => 3 * one * way * (1 - way) ** 2 + 3 * two * way ** 2 * (1 - way) + way ** 3;
  let [low, high] = [0, 1];
  for (let halving = 0; halving < 20; halving++) {
    const middle = (low + high) / 2;
    if (at(x1, x2, middle) < part) low = middle;
    else high = middle;
  }
  return at(y1, y2, high);
}

/** A number and what is printed around it: "¥", "45,000", " GB". Nothing for a text without a digit. */
export function numeral(text: string) {
  const [, before = "", number, after = ""] = /^(\D*)(\d(?:[^]*\d)?)(\D*)$/.exec(text) ?? [];
  if (number === undefined) return undefined;
  const plain = /^[\d,]*(?:\.(\d+))?$/.exec(number);
  const value = plain ? Number(number.replaceAll(",", "")) * (/[-−]\s*\D?$/.test(before) ? -1 : 1) : undefined;
  return { before, number, after, value, decimals: plain?.[1]?.length ?? 0 };
}

const DIGITS = "0123456789";
const isDigit = (character: string | undefined) => character !== undefined && /^\d$/.test(character);

/** The places [text] is made of, from its first to its last. */
function pieces(text: string): { key: number; text: string }[] {
  const { before, number, after, decimals } = numeral(text)!;
  const point = decimals > 0 ? number.length - 1 - decimals : number.length;
  return [
    { key: Infinity, text: before },
    ...[...number].map((character, index) => ({ key: point - index, text: character })),
    { key: -Infinity, text: after },
  ].filter((piece) => piece.text !== "");
}

/** Whether one number can turn to the other: with the same around them, and nothing between their digits but separators. */
export function alike(shown: string, next: string): boolean {
  const [old, now] = [numeral(shown), numeral(next)];
  return !!old && !!now && old.before === now.before && old.after === now.after && !/[^\d,.:/]/.test(old.number + now.number);
}

/**
 * The texts to lay out to know where each place of [text] stands in it: each alone, and with all that leads up to it. And
 * every digit where the number [passes] those between, since each of them is to have its room as it goes by.
 * A character's own width does not say how far on the next one is, since that is also a matter of the letter spacing,
 * which a line has only between its characters, and of the two characters that meet.
 */
export function extents(text: string, passes: boolean): string[] {
  let led = "";
  return [...pieces(text).flatMap((piece) => [piece.text, (led += piece.text)]), ...(passes ? DIGITS : "")];
}

/** The places of [text] with the room each has in it: up to where the next one begins. */
function placed(text: string, widths: Widths) {
  let led = "";
  const standing = pieces(text).map((piece) => ({ ...piece, start: widths[(led += piece.text)]! - widths[piece.text]! }));
  return new Map(standing.map(({ key, text: piece, start }, index) => [key, { text: piece, room: (standing[index + 1]?.start ?? widths[text]!) - start }] as const));
}

/** A place at rest, as it stands in a text. */
function still(key: number, text: string, room: number, width: number): Place {
  const gap = room - width;
  return { key, glyphs: [{ slot: 0, text, width }], from: 0, to: 0, gap: [gap, gap], room: () => room, alpha: [[0, 1], [1, 1]] };
}

/** The texts to lay out to know how wide [text], and any number like it, is with its digits `evenly` set. */
export function evens(text: string): string[] {
  const { before = "", after = "" } = numeral(text) ?? {};
  return [...DIGITS, "00", ...",.:/", before, after].filter(Boolean);
}

/**
 * [text] as it stands while it follows a finger: every digit in the middle of a place as wide as the widest of them, so
 * that numbers with as many digits are all as wide, and the rest in the room it takes by itself. Nothing where [widths]
 * does not have its `evens` yet, or where it is no number that turns.
 */
export function evenly(text: string, widths: Widths): Place[] | undefined {
  if (!alike(text, text) || !evens(text).every((each) => each in widths)) return undefined;
  const widest = Math.max(...[...DIGITS].map((digit) => widths[digit]!));
  const spacing = widths["00"]! - 2 * widths["0"]!;
  return pieces(text).map(({ key, text: piece }, index, all) => {
    const gap = index < all.length - 1 ? spacing : 0;
    return { ...still(key, piece, (isDigit(piece) ? widest : widths[piece]!) + gap, widths[piece]!), gap: [gap, gap] };
  });
}

/**
 * [place] where it is at [progress], with nothing on its reel but what is in its window then. That can be nothing at
 * all, where the place was on its way in or out: then only what is left of its room still counts.
 */
function halted(place: Place, progress: number): Place {
  const at = mixed(place.from, place.to, progress);
  const [gap, room, alpha] = [mixed(...place.gap, progress), place.room(progress), along(place.alpha, progress)];
  return {
    key: place.key,
    glyphs: place.glyphs.filter(({ slot }) => Math.abs(slot - at) < 1),
    from: at,
    to: at,
    gap: [gap, gap],
    room: () => room,
    alpha: [[0, alpha], [1, alpha]],
  };
}

/** How far its characters, each in the middle of its place, stand from where the place begins: as much as they are narrower than it, on both sides. */
export const inset = (place: Pick<Place, "gap" | "room">, width: number, progress: number) => (place.room(progress) - mixed(...place.gap, progress) - width) / 2;

/**
 * The room of a place whose reel turns while it goes the [way] from the room it had to the one it will have. A character
 * that is wider than that and goes by gets what it lacks as far as it is seen, and all of it in the middle of the window.
 * What is seen of it as the reel sets off has its part of the room already.
 */
function passing({ glyphs, from, to, gap }: Pick<Place, "glyphs" | "from" | "to" | "gap">, way: Place["room"]): Place["room"] {
  const others = glyphs.flatMap(({ slot, width }) => {
    const already = visible(slot - from);
    return slot === to || already === 1 ? [] : [{ slot, width, already }];
  });
  return (progress) => {
    const [room, at] = [way(progress), mixed(from, to, progress)];
    return others.reduce((sum, { slot, width, already }) => {
      const more = Math.max(0, (visible(slot - at) - already) / (1 - already));
      return sum + more * Math.max(0, width + mixed(...gap, progress) - room);
    }, room);
  };
}

/** Sends the reel of [place] on to [digit], up or down, past the digits between them where the number [passes] those. */
function sendOn(place: Place, digit: string, widths: Widths, rises: boolean, passes: boolean): Place {
  const step = rises ? 1 : -1;
  const ahead = place.glyphs.find(({ slot, text }) => text === digit && (slot - place.from) * step >= 0);
  if (ahead) return { ...place, to: ahead.slot };
  const glyphs = [...place.glyphs];
  let last = glyphs.reduce((end, glyph) => ((glyph.slot - end.slot) * step > 0 ? glyph : end));
  do {
    const next = passes && isDigit(last.text) ? String((Number(last.text) + step + 10) % 10) : digit;
    last = { slot: last.slot + step, text: next, width: widths[next]! };
    glyphs.push(last);
  } while (last.text !== digit);
  return { ...place, glyphs, to: last.slot };
}

/**
 * From the number [shown], or from where [running] is at [progress], to [next], which is `alike`, in the order the places
 * stand. [widths] has the `extents` of [next], and of [shown] where nothing runs. Nothing where a separator would take
 * the place of another one, or of a digit: that is printed at once.
 */
export function turnTo(shown: string, next: string, widths: Widths, passes: boolean, running?: { places: Place[]; progress: number }): Place[] | undefined {
  const [old, now] = [numeral(shown)!, numeral(next)!];
  const will = placed(next, widths);
  const rises = old.value === undefined || now.value === undefined || now.value >= old.value;
  // Below zero a number that rises counts down.
  const up = now.value !== undefined && now.value < 0 ? !rises : rises;
  const before = new Map(running
    ? running.places.map((place) => [place.key, halted(place, running.progress)] as const)
    : [...placed(shown, widths)].map(([key, { text, room }]) => [key, still(key, text, room, widths[text]!)] as const));
  const seen = (key: number) => {
    const place = before.get(key);
    return place !== undefined && along(place.alpha, 0) > 0;
  };
  /** What the places that go give back in all, and what those that are not seen yet take. */
  const given = [...before].reduce((sum, [key, place]) => (will.has(key) ? sum : sum + place.room(0)), 0);
  const taken = [...will].reduce((sum, [key, { room }]) => (seen(key) ? sum : sum + room - (before.get(key)?.room(0) ?? 0)), 0);
  // So much changes hands while neither is seen. All the rest goes one way, in the time the places that come or go leave it.
  const traded = Math.max(0, Math.min(given, taken));
  const [opens, closed] = [given > taken ? GONE : 0, taken > given ? 1 - GONE : 1];
  const way = (from: number, to: number, all = 0) => {
    const part = all > 0 ? traded / all : 0;
    return (progress: number) => mixed(from, to, mixed(swell(progress, opens, closed), swell(progress, GONE, 1 - GONE), part));
  };
  const places: Place[] = [];
  for (const key of [...new Set([...before.keys(), ...will.keys()])].sort((one, other) => (one < other ? 1 : -1))) {
    const [stood, comes] = [before.get(key), will.get(key)];
    const [had, alpha] = stood ? [stood.room(0), along(stood.alpha, 0)] : [0, 0];
    if (comes === undefined) {
      const leaves = isDigit(stood!.glyphs[0]?.text) ? stood!.from + (up ? 1 : -1) : stood!.from;
      places.push({ ...stood!, to: leaves, room: way(had, 0, given), alpha: between(alpha, 0, 0, GONE) });
      continue;
    }
    const { text, room: full } = comes;
    if (stood?.glyphs.length && !isDigit(text) && !stood.glyphs.some((glyph) => glyph.text === text)) return undefined;
    const own = widths[text]!;
    const reel = !stood?.glyphs.length
      ? { glyphs: [{ slot: 0, text, width: own }], from: isDigit(text) ? (up ? -1 : 1) : 0, to: 0 }
      : isDigit(text) ? sendOn(stood, text, widths, up, passes) : stood;
    const gap = [stood?.gap[0] ?? full - own, full - own] as const;
    const room = passing({ ...reel, gap }, way(had, full, seen(key) ? 0 : taken));
    places.push({ key, ...reel, gap, room, alpha: between(alpha, 1, 1 - GONE, 1) });
  }
  return places;
}
