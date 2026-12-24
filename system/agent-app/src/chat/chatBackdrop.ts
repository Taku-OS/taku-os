import {chatBlur, chatColors, subscribeChatAppearance} from './chatTheme';

export type BackdropSpec = {sigmaDp: number; tint: string; fallback: string};

/** The native window call (native/agent `setWindowBackdrop`): a blur and tint, or null to remove it. */
export type BackdropSink = (backdrop: BackdropSpec | null) => Promise<void>;

/** Schedules the deferred release when the last screen unmounts; defaults to a microtask. */
export type ReleaseScheduler = (run: () => void) => void;

/** Schedules another try after a rejected window call; defaults to a timer. */
export type RetryScheduler = (run: () => void, delayMs: number) => void;

/** Waits before each retry of a rejected backdrop. Once spent, the next screen or appearance tries afresh. */
export const BACKDROP_RETRY_DELAYS_MS: readonly number[] = [50, 250, 1000];

// Route transitions under Expo Router's <Slot/> unmount the outgoing screen before mounting the
// incoming one in the same React commit. Deferring release by one microtask lets the incoming
// screen inherit the live window backdrop without tearing down blur flags and rebuilding them.
let backdropUsers = 0;
let following: (() => void) | null = null;
let sink: BackdropSink | null = null;
let retryLater: RetryScheduler = setTimeout;
/** The backdrop the window confirmed; null while that is unknown (a call under way or rejected). */
let applied: BackdropSpec | null = null;
/** The newest window call still unanswered. An older call's outcome no longer says what the window shows. */
let inFlight: {spec: BackdropSpec} | null = null;
let waitingRetry: {spec: BackdropSpec} | null = null;
let retries = 0;
let releaseToken = 0;

const currentSpec = (): BackdropSpec => ({
  sigmaDp: chatBlur.backdropSigma,
  tint: chatColors.backdropTintArgb,
  fallback: chatColors.backdropFallback,
});

const sameSpec = (a: BackdropSpec | null, b: BackdropSpec | null): boolean =>
  a === b || (a !== null && b !== null && a.sigmaDp === b.sigmaDp && a.tint === b.tint && a.fallback === b.fallback);

const forgetWindowState = () => {
  applied = null;
  inFlight = null;
  waitingRetry = null;
  retries = 0;
};

const sendBackdrop = (spec: BackdropSpec) => {
  const attempt = {spec};
  applied = null;
  waitingRetry = null;
  inFlight = attempt;
  void sink?.(spec).then(() => {
    if (inFlight !== attempt) return;
    inFlight = null;
    applied = spec;
    retries = 0;
  }, () => {
    if (inFlight !== attempt) return;
    inFlight = null;
    retryBackdrop(spec);
  });
};

const retryBackdrop = (spec: BackdropSpec) => {
  if (backdropUsers === 0 || retries >= BACKDROP_RETRY_DELAYS_MS.length) return;
  const retry = {spec};
  waitingRetry = retry;
  retryLater(() => {
    if (waitingRetry === retry && backdropUsers > 0) sendBackdrop(spec);
  }, BACKDROP_RETRY_DELAYS_MS[retries++]);
};

/** The window's blur and tint for the active appearance (Dark: a dark tint over σ 12; Light: a white frost). */
const applyBackdrop = () => {
  if (backdropUsers === 0) return;
  // Before the duplicate check: a screen that inherits a call still under way gets its own retries,
  // even when the screen before it spent them all on that call.
  retries = 0;
  const next = currentSpec();
  if (sameSpec(inFlight ? inFlight.spec : applied, next)) return;
  sendBackdrop(next);
};

/**
 * Takes the window backdrop for one screen and answers how to let it go; the last screen to let go
 * removes it once the current commit settles without another backdrop-holding screen mounting.
 * While it is held, a change of appearance re-tints it at once, so the page on screen never keeps
 * the other appearance's backdrop under its new colors, and a call the window rejects is tried again
 * ([BACKDROP_RETRY_DELAYS_MS]). [set] and [scheduleRetry] are taken by the first screen.
 */
export function holdChatBackdrop(set: BackdropSink, scheduleRelease: ReleaseScheduler = queueMicrotask,
  scheduleRetry: RetryScheduler = setTimeout): () => void {
  if (backdropUsers === 0 && sink !== set) {
    following?.();
    following = null;
    forgetWindowState();
    sink = set;
    retryLater = scheduleRetry;
  }
  backdropUsers += 1;
  releaseToken += 1;
  following ??= subscribeChatAppearance(applyBackdrop);
  applyBackdrop();
  let held = true;
  return () => {
    if (!held) return;
    held = false;
    backdropUsers -= 1;
    if (backdropUsers > 0) return;
    const token = ++releaseToken;
    const targetSink = sink;
    scheduleRelease(() => {
      if (backdropUsers > 0 || token !== releaseToken || sink !== targetSink) return;
      following?.();
      following = null;
      forgetWindowState();
      void targetSink?.(null).catch(() => {});
    });
  };
}
