/**
 * Settings › Keyboard writes, kept apart from the page so each failure order can be tested. The keyboard's
 * settings owner is `content://org.agentos.inputmethod.ai-replies`; the keyboard's AI access is
 * Models › AI access › Keyboard (`manageSystemAi setApp ime`).
 */
export type KeyboardOwners<T> = {
  keyboard: (request: Record<string, unknown>) => Promise<T>;
  setImeAccess: (enabled: boolean) => Promise<unknown>;
};

/**
 * The reply-suggestions switch is one operation over both owners. Turning it on saves the keyboard setting
 * and, when the keyboard has no AI access, turns that on too. If the access write fails, the keyboard goes
 * back to off (as it was), and the access error is thrown for the page to show; if the keyboard write fails,
 * access is never touched. Turning it off leaves AI access as it is.
 */
export async function switchReplies<T>(owners: KeyboardOwners<T>, enabled: boolean, imeBlocked: boolean): Promise<T> {
  const next = await owners.keyboard({action: 'configure', enabled});
  if (!enabled || !imeBlocked) return next;
  try {
    await owners.setImeAccess(true);
  } catch (problem) {
    await owners.keyboard({action: 'configure', enabled: false}).catch(() => undefined);
    throw problem;
  }
  return next;
}

/**
 * One app on or off, applied by the keyboard against its latest list (`setApp`), so an app removed by an
 * Agent while the page is open is not put back by a toggle of another app.
 */
export function toggleApp<T>(owners: Pick<KeyboardOwners<T>, 'keyboard'>, pkg: string, allowed: boolean): Promise<T> {
  return owners.keyboard({action: 'setApp', package: pkg, allowed});
}
