/** Restore local conversation context independently of the optional history index. */
export async function restoreConversation<T extends {id: string}>(options: {
  preferred: string;
  list: () => Promise<T[]>;
  select: (id: string) => Promise<void>;
  isCurrent: () => boolean;
  onListError: (error: unknown) => void;
}): Promise<void> {
  const {preferred, list, select, isCurrent, onListError} = options;
  if (!isCurrent()) return;
  if (preferred) {
    // A slow index must not delay an explicit route or its saved draft.
    void list().catch(onListError);
    await select(preferred);
    return;
  }
  let items: T[] = [];
  try { items = await list(); } catch (error) { onListError(error); }
  // Even an unavailable index must release restoration of the local new-chat draft.
  if (isCurrent()) await select(items[0]?.id || '');
}

/** Each independent read owns its errors; late results cannot mutate another route. */
export async function readCurrent<T>(options: {
  read: () => Promise<T>;
  isCurrent: () => boolean;
  accept: (value: T) => void;
  reject: (error: unknown) => void;
  settled?: () => void;
}): Promise<void> {
  try {
    const value = await options.read();
    if (options.isCurrent()) options.accept(value);
  } catch (error) {
    if (options.isCurrent()) options.reject(error);
  } finally {
    if (options.isCurrent()) options.settled?.();
  }
}

/** A read the controller may repeat on its own after it failed (see [retryingRead]). */
export interface RetryingRead {
  /** Runs the read now, or joins the attempt already running. */
  run(): Promise<void>;
  /**
   * Runs it again after a failure: joins an attempt already running, and does nothing once it
   * succeeded, once [retries] retries were spent, or before the pause after the last failure ends.
   */
  retry(): Promise<void> | null;
}

/**
 * One read at a time, retried at most [policy.retries] times after its first failure, each retry
 * at least [policy.pauseMs] after the failure before it. Asking again sooner (every poll may ask)
 * neither runs it early nor resets the count. [attempt] resolves whether the read succeeded.
 */
export function retryingRead(attempt: () => Promise<boolean>, policy: {
  retries: number;
  pauseMs: (failures: number) => number;
  now: () => number;
}): RetryingRead {
  let running: Promise<void> | null = null, failures = 0, succeeded = false, retryAt = 0;
  const run = () => running ??= attempt().catch(() => false).then(ok => {
    running = null;
    if (ok) { succeeded = true; return; }
    failures++;
    retryAt = policy.now() + policy.pauseMs(failures);
  });
  return {
    run,
    retry: () => running ?? (succeeded || failures === 0 || failures > policy.retries || policy.now() < retryAt ? null : run()),
  };
}
