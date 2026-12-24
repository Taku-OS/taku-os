import {chatBlur, chatColors, subscribeChatAppearance} from './chatTheme';

export type BackdropSpec = {sigmaDp: number; tint: string; fallback: string};

/** The native window call (native/agent `setWindowBackdrop`): a blur and tint, or null to remove it. */
export type BackdropSink = (backdrop: BackdropSpec | null) => Promise<void>;

/** Schedules the deferred release when the last screen unmounts; defaults to a microtask. */
export type ReleaseScheduler = (run: () => void) => void;

// Route transitions under Expo Router's <Slot/> unmount the outgoing screen before mounting the
// incoming one in the same React commit. Deferring release by one microtask lets the incoming
// screen inherit the live window backdrop without tearing down blur flags and rebuilding them.
let backdropUsers = 0;
let following: (() => void) | null = null;
let sink: BackdropSink | null = null;
let applied: BackdropSpec | null = null;
let releaseToken = 0;

const currentSpec = (): BackdropSpec => ({
  sigmaDp: chatBlur.backdropSigma,
  tint: chatColors.backdropTintArgb,
  fallback: chatColors.backdropFallback,
});

const sameSpec = (a: BackdropSpec | null, b: BackdropSpec | null): boolean =>
  a === b || (a !== null && b !== null && a.sigmaDp === b.sigmaDp && a.tint === b.tint && a.fallback === b.fallback);

/** The window's blur and tint for the active appearance (Dark: a dark tint over σ 12; Light: a white frost). */
const applyBackdrop = () => {
  if (backdropUsers === 0) return;
  const next = currentSpec();
  if (sameSpec(applied, next)) return;
  applied = next;
  void sink?.(next).catch(() => {});
};

/**
 * Takes the window backdrop for one screen and answers how to let it go; the last screen to let go
 * removes it once the current commit settles without another backdrop-holding screen mounting.
 * While it is held, a change of appearance re-tints it at once, so the page on screen never keeps
 * the other appearance's backdrop under its new colors. [set] is taken by the first screen.
 */
export function holdChatBackdrop(set: BackdropSink, scheduleRelease: ReleaseScheduler = queueMicrotask): () => void {
  if (backdropUsers === 0 && sink !== set) {
    following?.();
    following = null;
    applied = null;
    sink = set;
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
      applied = null;
      void targetSink?.(null).catch(() => {});
    });
  };
}
