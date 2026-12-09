/**
 * The Panel's motion model, free of React: which rows are leaving a zone (so they can fold away in
 * place instead of vanishing), and the shared timings. Android's LayoutAnimation often snaps
 * instead of animating inside nested scroll views, so the Panel animates heights itself.
 */

/** One curve for everything that moves between zones or changes height. */
export const MOTION = {move: 320, enter: 300, leave: 240, fade: 180} as const;
const MOTION_GRACE = 180;

type ActiveMotion = {current: (() => void) | null};

/** Finish even if the host pauses the animation driver. A replacement owns the final values. */
export function playMotion(
  active: ActiveMotion,
  animation: {start(onEnd: () => void): void; stop(): void},
  duration: number,
  settle: () => void,
): () => void {
  active.current?.();
  const complete = () => {
    if (active.current !== cancel) return;
    cancel();
    settle();
  };
  const timer = setTimeout(complete, duration + MOTION_GRACE);
  const cancel = () => {
    if (active.current !== cancel) return;
    active.current = null;
    clearTimeout(timer);
    animation.stop();
  };
  active.current = cancel;
  animation.start(complete);
  return cancel;
}

export interface Leaving<T> {key: string; item: T; index: number; expiresAt: number}
export interface Shown<T> {key: string; item: T; leaving: boolean}

export function liveDepartures<T>(leaving: Leaving<T>[], now: number): Leaving<T>[] {
  return leaving.filter(entry => entry.expiresAt > now);
}

/**
 * Rows that were in [before] but are gone from [after], with where they stood, added to the ones
 * already leaving; a row that came back stops leaving.
 */
export function departures<T>(before: T[], after: T[], keyOf: (item: T) => string, current: Leaving<T>[] = [], now = Date.now()): Leaving<T>[] {
  const present = new Set(after.map(keyOf));
  const kept = liveDepartures(current, now).filter(entry => !present.has(entry.key));
  const expiresAt = now + MOTION.leave + MOTION_GRACE;
  const gone = before.map((item, index) => ({key: keyOf(item), item, index, expiresAt}))
    .filter(entry => !present.has(entry.key) && !kept.some(k => k.key === entry.key));
  return [...kept, ...gone];
}

/** [items] in order with each leaving row put back where it stood, marked so it can fold away. */
export function withLeaving<T>(items: T[], leaving: Leaving<T>[], keyOf: (item: T) => string): Shown<T>[] {
  const out: Shown<T>[] = items.map(item => ({key: keyOf(item), item, leaving: false}));
  const present = new Set(out.map(entry => entry.key));
  for (const entry of [...leaving].sort((a, b) => a.index - b.index)) {
    if (present.has(entry.key)) continue;
    out.splice(Math.min(entry.index, out.length), 0, {key: entry.key, item: entry.item, leaving: true});
  }
  return out;
}
