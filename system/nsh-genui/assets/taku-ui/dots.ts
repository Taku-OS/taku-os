/**
 * The signs of `TakuDotGlyph` and where their dots stand. Nothing here draws or knows a component, so it can be
 * tested by itself.
 */

/**
 * The design's Dot Matrix Icons, nine by nine or ten by ten dots, one character each. The empty rows and columns
 * are part of a sign: they say where it stands in its frame.
 */
const SHAPES = {
  sun: ["....#....", ".#.....#.", "...###...", "..#####..", "#.#####.#", "..#####..", "...###...", ".#.....#.", "....#...."],
  "partly-cloudy": ["...#......", "#.....#...", "..###.....", ".#####....", ".......##.", ".###..####", "##########", "##########", ".########.", ".........."],
  cloud: ["..........", "..........", ".....###..", ".##.#####.", "##########", "##########", "##########", ".########.", "..........", ".........."],
  rain: ["..........", ".....###..", ".##.#####.", "##########", "##########", ".########.", "..........", "..#..#..#.", ".#..#..#..", ".........."],
  snow: ["....#....", "..#.#.#..", ".##.#.##.", "...###...", "#########", "...###...", ".##.#.##.", "..#.#.#..", "....#...."],
  bolt: [".....#....", "....##....", "...###....", "..####....", ".########.", ".########.", "....####..", "....###...", "....##....", "....#....."],
  wind: ["..........", "..........", "......##..", ".......#..", "#######...", "..........", "########..", "........#.", ".......#..", ".........."],
  fog: ["..........", "..........", ".#####.##.", "..........", ".##..####.", "..........", ".#####.##.", "..........", "..#####...", ".........."],
  moon: ["..##...#..", ".##...###.", ".##....#..", "###.......", "####......", "#####...#.", ".########.", ".#######..", "...###....", ".........."],
  sunrise: [".........", ".........", "....#....", ".#..#..#.", "..#...#..", "...###...", "..#####..", "#.#####.#", "........."],
  sunset: [".........", ".........", "....#....", ".#..#..#.", "..#...#..", ".........", "...###...", "#.#####.#", "........."],
  sleep: ["..##..###.", ".##....#..", ".##...###.", "###.......", "####......", "#####...#.", ".########.", ".#######..", "...###....", ".........."],
  heart: ["..........", ".##....##.", "####..####", "##########", "##########", ".########.", "..######..", "...####...", "....##....", ".........."],
  focus: ["...####...", ".##....##.", ".#.####.#.", "#.#....#.#", "#.#.##.#.#", "#.#.##.#.#", "#.#....#.#", ".#.####.#.", ".##....##.", "...####..."],
  humidity: ["....#....", "....#....", "...###...", "..#####..", ".#######.", ".#######.", ".#######.", "..#####..", "...###..."],
  leaf: ["......####", "...#######", "..########", ".#####.###", ".###..####", ".###..####", ".##.#####.", "..#.####..", ".#........", "#........."],
  flame: ["....#.....", "...##.....", "...###....", "..####.#..", ".#####.##.", ".#####.##.", ".########.", ".###.####.", "..##..##..", "...####..."],
  energy: ["..........", "......##..", ".....##...", "....##....", "...######.", "..######..", "....###...", "...##.....", "..##......", ".........."],
  lamp: ["..........", "....##....", "...####...", "...#..#...", "..#....#..", ".#......#.", ".########.", "...#..#...", "....##....", ".........."],
  "air-conditioner": ["..........", "..######..", ".#......#.", ".#.####.#.", "..##..##..", "...#.#....", ".#.#.#.#..", "..#..#.#..", "......#...", ".........."],
  ball: ["..#####..", ".#..#..#.", "#..#....#", "#..#....#", "#...#...#", "#....#..#", "#....#..#", ".#..#..#.", "..#####.."],
  golf: ["..#......", "..##.....", "..####...", "..###....", "..#......", "..#......", "..#......", "..#...#..", "#######.."],
  hockey: ["......##.", ".....#...", "....#....", "...#.....", "..##.....", "###......", ".........", "....####.", "........."],
  racing: ["##.#.#.#.", "#.#.#.#.#", "##.#.#.#.", "#.#.#.#.#", "#........", "#........", "#........", "#........", "........."],
  trophy: [".........", "..#####..", "#########", "#.#####.#", ".#######.", "..#####..", "...###...", "....#....", "..#####.."],
  run: [".....##..", ".....##..", ".........", "..####...", ".#..##.#.", "....###..", "...#.#...", "###...#..", "......#.."],
  walk: [".....##...", ".....##...", "..........", "...###....", "..#.##....", "..#.#.##..", "....##....", "...#.#....", "..#...#...", "..#...#..."],
  plane: ["....#....", "...###...", "...###...", "...###...", "#########", "#########", "...###...", "...###...", "..#####.."],
  train: ["..#####..", ".#######.", ".#.....#.", ".#.....#.", ".#######.", ".##.#.##.", ".#######.", ".#.....#.", "........."],
  car: [".........", ".........", "..####...", ".#....#..", "#########", "#########", "#########", ".##...##.", "........."],
  pin: ["...###...", "..##.##..", ".##...##.", ".#..#..#.", ".#.....#.", ".##...##.", "..##.##..", "...###...", "....#...."],
  file: [".#####...", ".#....#..", ".#...###.", ".#.....#.", ".#.###.#.", ".#.....#.", ".#.##..#.", ".#.....#.", ".#######."],
  lock: ["..........", "...####...", "..#....#..", "..#....#..", ".########.", ".###..###.", ".###..###.", ".########.", ".########.", ".........."],
  quote: [".........", "..##..##.", ".###.###.", ".###.###.", "..##..##.", "...#...#.", "..#...#..", ".........", "........."],
};

/**
 * Where the first row and column of a sign stand, in tenths of its frame, when not where its grid puts them: the
 * design draws the storm and the three charges from 1.5 of 40, not from 2.
 */
const ORIGINS: { [shape in keyof typeof SHAPES]?: number } = { bolt: 0.375 };

/** What the design's page writes below a shape that has another name here. */
const LABELS = {
  clear: "sun", cloudy: "cloud", storm: "bolt", "clear-night": "moon", activity: "heart", "air-quality": "leaf", heating: "flame",
  "ball-sport": "ball", "motor-racing": "racing", flight: "plane", transit: "train", place: "pin", receipt: "file", summary: "quote",
} as const satisfies Record<string, keyof typeof SHAPES>;

/** The bolt as a charge: how much of it is lit, from below, and in which color. */
const CHARGES = {
  "power-low": { level: 40, tone: "brand" },
  "power-medium": { level: 50, tone: "warning" },
  "power-high": { level: 80, tone: "positive" },
} as const;

export type DotSignName = keyof typeof SHAPES | keyof typeof LABELS | keyof typeof CHARGES;
export const DOT_SIGN_NAMES = [SHAPES, LABELS, CHARGES].flatMap((named) => Object.keys(named)) as DotSignName[];

/** Where a dot stands, in tenths of the frame, and how high up the sign it is, from 0 to 100. */
export interface Dot {
  x: number;
  y: number;
  height: number;
}

export interface DotSign {
  /** By where they are, which is how two signs know the ones they share. */
  dots: Map<string, Dot>;
  /** The dots up to it from below are lit. */
  level: number;
  tone: "primary" | (typeof CHARGES)[keyof typeof CHARGES]["tone"];
}

/** The dots of [rows], one character each and "#" where a dot stands: of ten places the first is at 0.5, of nine at 1. */
function placed(rows: readonly string[], origin?: number): Map<string, Dot> {
  const first = (places: number) => origin ?? (10 - places) / 2 + 0.5;
  const dots = new Map<string, Dot>();
  rows.forEach((row, line) => [...row].forEach((dot, column) => {
    if (dot !== "#") return;
    const [x, y] = [first(row.length) + column, first(rows.length) + line];
    dots.set(`${x} ${y}`, { x, y, height: ((rows.length - line - 0.5) * 100) / rows.length });
  }));
  return dots;
}

/** What [named] itself holds under [name], which may be anything: every object also answers to "constructor". */
const own = <T extends object>(named: T, name: unknown): T[keyof T] | undefined =>
  (typeof name === "string" && Object.prototype.hasOwnProperty.call(named, name) ? named[name as keyof T] : undefined);

/** The sign called [name]. One that is not known, or is no text at all, has no dots: nothing on the phone checks what a card asks for. */
export function dotSign(name: unknown): DotSign {
  const charge = own(CHARGES, name);
  const shape = charge ? "bolt" : (own(LABELS, name) ?? name);
  return { dots: placed(own(SHAPES, shape) ?? [], own(ORIGINS, shape)), ...(charge ?? { level: 100, tone: "primary" }) };
}

/** The squares a sign is drawn on. Never nine one way and ten the other: the dots would stand between those of every other sign. */
const GRIDS = [9, 10] as const;

/**
 * The rows of a sign a card draws itself, as they are drawn: at most ten, of at most ten places each, "#" where a
 * dot stands and "." for anything else. Counted in characters as they are read, so that a place is one whatever was
 * written in it; what is no list has no rows and what is no text is an empty one.
 */
export function dotLines(rows: unknown): string[] {
  const most = GRIDS[1];
  // No character takes more than two units of a text, so the ten are among the first twenty.
  const places = (row: string) => Array.from(row.slice(0, most * 2)).slice(0, most).map((place) => (place === "#" ? "#" : ".")).join("");
  return (Array.isArray(rows) ? rows.slice(0, most) : []).map((row) => (typeof row === "string" ? places(row) : ""));
}

/**
 * A sign a card draws itself, as the named ones are written: a row of characters for each row of dots, "#" where
 * one stands. It is put on the design's grid whatever is given: nine by nine, or ten by ten once a row or the
 * number of rows needs the tenth place; what is smaller stands in the middle, and what is beyond the tenth is left out.
 */
export function dotRows(rows: unknown): DotSign {
  const lines = dotLines(rows);
  const widest = Math.max(0, ...lines.map((line) => line.length));
  const grid = Math.max(lines.length, widest) > GRIDS[0] ? GRIDS[1] : GRIDS[0];
  const [above, before] = [Math.floor((grid - lines.length) / 2), Math.floor((grid - widest) / 2)];
  const square = Array.from({ length: grid }, (_, line) => (".".repeat(before) + (lines[line - above] ?? "")).padEnd(grid, "."));
  return { dots: placed(square), level: 100, tone: "primary" };
}

/**
 * What a glyph is asked to show, as one text, so that two of them are told apart: the rows of a sign of its own,
 * which begin as no name does, or else its name. A name that is no text is none.
 */
export const dotKey = (name: unknown, rows: unknown): string | undefined =>
  (Array.isArray(rows) ? `\n${dotLines(rows).join("\n")}` : typeof name === "string" ? name : undefined);

/** The sign a [key] of `dotKey` stands for. */
export const dotKeySign = (key: string | undefined): DotSign => (key?.startsWith("\n") ? dotRows(key.slice(1).split("\n")) : dotSign(key));
