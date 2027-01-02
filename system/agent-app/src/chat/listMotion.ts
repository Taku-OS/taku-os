/**
 * How the sidebar's list moves when its rows change: a row that goes fades out where it was, then the
 * rows that stay glide from where they were to where they are, and a row that comes fades in once there
 * is room. So no two rows are ever drawn over each other. Pure geometry in dp, free of React.
 */

/** A row of the list; [height] until it has been laid out. */
export interface ListRow {key: string; height: number}

/** Where the rows are on screen, by key, with the list's header at `''`. */
export interface Placement {tops: ReadonlyMap<string, number>; scroll: number}

export interface ListMove {
  /** How far each row that stays is from its new place as the change shows. */
  shifts: Map<string, number>;
  /** The rows that come and the rows that go; one that passes others on its way to a new place does both. */
  arriving: string[];
  leaving: string[];
}

/** The list's own measures: the space above its header and below its last row, and between rows. */
export interface ListFrame {top: number; bottom: number; gap: number; viewport: number}

/** What the list has reported of itself: the scroll offset, and the heights of its header and rows. */
export class ListGeometry {
  scroll = 0;
  header = 0;
  private heights = new Map<string, number>();

  setScroll(offset: number): void { this.scroll = offset; }
  setHeader(height: number): void { this.header = height; }
  measured(key: string, height: number): void { this.heights.set(key, height); }
  height(row: ListRow): number { return this.heights.get(row.key) ?? row.height; }

  /**
   * Where [rows] are, scrolled to [scroll] or as far as they reach: a list that gets shorter than its
   * scroll offset is pulled back by the system in the same frame.
   */
  place(rows: readonly ListRow[], frame: ListFrame, scroll = this.scroll): Placement {
    const inside: [string, number][] = [['', frame.top]];
    let y = frame.top + this.header;
    for (const row of rows) {
      y += frame.gap;
      inside.push([row.key, y]);
      y += this.height(row);
    }
    const reached = Math.min(scroll, Math.max(0, y + frame.bottom - frame.viewport));
    return {tops: new Map(inside.map(([key, top]) => [key, top - reached])), scroll: reached};
  }
}

type Run = {key: string; rest: Run | null};

/** The most of [keys] that stand in the same order in [before]. */
function inOrder(keys: readonly string[], before: ReadonlyMap<string, number>): Set<string> {
  const rank = new Map([...before.keys()].map((key, index) => [key, index]));
  // For each length, the run of it that ends earliest in [before].
  const runs: Run[] = [];
  for (const key of keys) {
    const at = runs.findIndex(run => rank.get(run.key)! > rank.get(key)!), length = at < 0 ? runs.length : at;
    runs[length] = {key, rest: runs[length - 1] ?? null};
  }
  const kept: string[] = [];
  for (let run: Run | null | undefined = runs.at(-1); run; run = run.rest) kept.unshift(run.key);
  return new Set(kept);
}

/** What becomes of the rows from [before] to [after]. The [lifted] one never glides: its card shows where it goes. */
export function listMove(before: Placement, after: Placement, lifted: string | null = null): ListMove {
  const stay = inOrder([...after.tops.keys()].filter(key => key !== lifted && before.tops.has(key)), before.tops);
  const shifts = new Map<string, number>();
  for (const key of stay) {
    const shift = before.tops.get(key)! - after.tops.get(key)!;
    if (Math.abs(shift) > 0.5) shifts.set(key, shift);
  }
  return {shifts, arriving: [...after.tops.keys()].filter(key => !stay.has(key)), leaving: [...before.tops.keys()].filter(key => !stay.has(key))};
}

/** How a row shows one change of its list; times in ms from the change. */
export interface RowMotion {
  /** Tells one change from the next. */
  change: number;
  /** How far from its new place it was (dp): it waits there for [wait] and then moves for [move]. */
  shift: number;
  /** For [fade]: in, from halfway through the move of the others, or out, at once. */
  fades: 'in' | 'out' | null;
  wait: number; move: number; fade: number;
}

const MOVE_MS = 280, ARRIVE_MS = 150;
/** How long a row that goes takes to fade out; the others close up right after. */
export const LEAVE_MS = 90;

/** What a row that goes does, or its card in its place. */
export const leavingMotion = (change: number): RowMotion => ({change, shift: 0, fades: 'out', wait: 0, move: 0, fade: LEAVE_MS});

/** A row lifted out of the list: its card [travels] to its new place, or else fades out where it is, as a row that goes. */
export interface LiftedRow {key: string; travels: boolean}

/**
 * What the rows do for [move]. Without [moving] (the system's reduced motion) they only fade: the others
 * step to their places once what goes has faded, and what comes fades in then.
 */
export function rowMotions({shifts, arriving, leaving}: ListMove, {change, moving, lifted, unsettled}: {
  change: number; moving: boolean; lifted: LiftedRow | null;
  /** The rows still on their way from the change before: one this change leaves alone is at rest at once. */
  unsettled: Iterable<string>;
}): Map<string, RowMotion> {
  const travels = (key: string) => !!lifted?.travels && key === lifted.key;
  const timing = {change, wait: leaving.some(key => !travels(key)) ? LEAVE_MS : 0, move: moving ? MOVE_MS : 0, fade: ARRIVE_MS};
  const motions = new Map<string, RowMotion>(), there: RowMotion = {change, shift: 0, fades: null, wait: 0, move: 0, fade: 0};
  for (const key of unsettled) motions.set(key, there);
  for (const [key, shift] of shifts) motions.set(key, {...timing, shift, fades: null});
  for (const key of arriving) motions.set(key, travels(key) ? there : {...timing, shift: 0, fades: 'in'});
  return motions;
}
