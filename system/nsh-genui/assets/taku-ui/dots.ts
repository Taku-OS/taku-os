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

/** The sign called [name]. One that is not known has no dots: nothing on the phone checks what a card asks for. */
export function dotSign(name: DotSignName | undefined): DotSign {
  const charge = CHARGES[name as keyof typeof CHARGES];
  const shape = charge ? "bolt" : (LABELS[name as keyof typeof LABELS] ?? name);
  const rows = SHAPES[shape as keyof typeof SHAPES] ?? [];
  const first = (places: number) => ORIGINS[shape as keyof typeof SHAPES] ?? (10 - places) / 2 + 0.5;
  const dots = new Map<string, Dot>();
  rows.forEach((row, line) => [...row].forEach((dot, column) => {
    if (dot !== "#") return;
    const [x, y] = [first(row.length) + column, first(rows.length) + line];
    dots.set(`${x} ${y}`, { x, y, height: ((rows.length - line - 0.5) * 100) / rows.length });
  }));
  return { dots, ...(charge ?? { level: 100, tone: "primary" }) };
}
