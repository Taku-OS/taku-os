/** One page's reads ([createReadQueue]). */
export type ReadQueue = {read(): Promise<void>; poll(): Promise<void>; invalidate(): void};

/** What one read ended with. */
export type ReadOutcome<T> = {value: T} | {error: unknown};

/**
 * One page read at a time, without losing a refresh. A refresh ([read]) asked for while another read is in flight runs once
 * more after it (overlapping requests coalesce into that one trailing read), and every caller's promise
 * settles when the trailing read has. An answer is applied only if nothing newer was asked for or shown
 * since its request went out ([invalidate], used for a write's reply or a changed key), so an older reply
 * can never overwrite a newer one.
 */
export function createReadQueue<T>(fetch: () => Promise<T>, apply: (outcome: ReadOutcome<T>) => void): ReadQueue {
  let generation = 0;
  let again = false;
  let running: Promise<void> | null = null;
  // Always asynchronous, even if fetch throws at once, so a drain never ends before `running` holds it.
  const request = async () => fetch();

  const drain = async () => {
    try {
      do {
        again = false;
        const asked = generation;
        let outcome: ReadOutcome<T>;
        try {
          outcome = {value: await request()};
        } catch (error) {
          outcome = {error};
        }
        if (asked === generation) apply(outcome);
      } while (again);
    } finally {
      running = null;
    }
  };

  /** Reads now, or once more after the read in flight (whose answer is then stale and dropped). */
  const read = (): Promise<void> => {
    generation += 1;
    if (running) {
      again = true;
      return running;
    }
    running = drain();
    return running;
  };
  return {
    read,
    /** A periodic or foreground read: skipped while one is in flight, whose answer is just as fresh. */
    poll: (): Promise<void> => running ?? read(),
    /** Drop the old answer and any queued refresh when leaving the page or showing a newer write. */
    invalidate: () => {
      generation += 1;
      again = false;
    },
  };
}
