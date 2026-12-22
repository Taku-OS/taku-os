import {chatBlur, chatColors, subscribeChatAppearance} from './chatTheme';

/** The native window call (native/agent `setWindowBackdrop`): a blur and tint, or null to remove it. */
export type BackdropSink = (backdrop: {sigmaDp: number; tint: string; fallback: string} | null) => Promise<void>;

// Route changes can briefly mount two chat-styled screens in the shared React host.
// Their common backdrop must survive until the last screen releases it.
let backdropUsers = 0;
let following: (() => void) | null = null;
let sink: BackdropSink | null = null;

/** The window's blur and tint for the active appearance (Dark: a dark tint over σ 12; Light: a white frost). */
const applyBackdrop = () =>
  void sink?.({sigmaDp: chatBlur.backdropSigma, tint: chatColors.backdropTintArgb, fallback: chatColors.backdropFallback}).catch(() => {});

/**
 * Takes the window backdrop for one screen and answers how to let it go; the last screen to let go
 * removes it. While it is held, a change of appearance re-tints it at once, so the page on screen
 * never keeps the other appearance's backdrop under its new colors. [set] is taken by the first screen.
 */
export function holdChatBackdrop(set: BackdropSink): () => void {
  if (backdropUsers === 0) sink = set;
  backdropUsers += 1;
  following ??= subscribeChatAppearance(applyBackdrop);
  applyBackdrop();
  let held = true;
  return () => {
    if (!held) return;
    held = false;
    backdropUsers -= 1;
    if (backdropUsers > 0) return;
    following?.();
    following = null;
    void sink?.(null).catch(() => {});
  };
}
