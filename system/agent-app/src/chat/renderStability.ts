import type {ThreadSummary, WorkspaceView} from '../model/session';

export type Point = {x: number; y: number};
export type Frame = {x: number; y: number; width: number; height: number};
export type Size = {width: number; height: number};
export type GlassRect = {x: number; y: number; width: number; height: number; radius: number; sigma: number};
export type CaretState = {threadId: string; caret: number};

export const samePoint = (a: Point | null, b: Point | null): boolean =>
  a === b || (a !== null && b !== null && a.x === b.x && a.y === b.y);

export const sameFrame = (a: Frame | null, b: Frame | null): boolean =>
  a === b || (a !== null && b !== null && a.x === b.x && a.y === b.y && a.width === b.width && a.height === b.height);

export const sameSize = (a: Size, b: Size): boolean =>
  a.width === b.width && a.height === b.height;

export function sameWorkspaces(a: readonly WorkspaceView[], b: readonly WorkspaceView[]): boolean {
  if (a === b) return true;
  if (a.length !== b.length) return false;
  for (let i = 0; i < a.length; i++) {
    const x = a[i], y = b[i];
    if (x === y) continue;
    if (x.threadId !== y.threadId || x.screenKey !== y.screenKey || x.generation !== y.generation
      || x.packageName !== y.packageName || x.title !== y.title || x.status !== y.status
      || x.controlOwner !== y.controlOwner || x.previewUri !== y.previewUri || x.displayId !== y.displayId) {
      return false;
    }
  }
  return true;
}

export function sameThreads(a: readonly ThreadSummary[] | null, b: readonly ThreadSummary[] | null): boolean {
  if (a === b) return true;
  if (!a || !b || a.length !== b.length) return false;
  for (let i = 0; i < a.length; i++) {
    const x = a[i], y = b[i];
    if (x === y) continue;
    if (x.id !== y.id || x.title !== y.title || x.preview !== y.preview || x.updatedAt !== y.updatedAt
      || x.lastUserText !== y.lastUserText || x.lastReplyText !== y.lastReplyText
      || x.activityAt !== y.activityAt || x.unread !== y.unread || x.working !== y.working
      || x.pinnedToTop !== y.pinnedToTop) {
      return false;
    }
  }
  return true;
}

/**
 * Caret state only drives `@mention` suggestions while typing. Skipping `setCaretAt` when the
 * draft contains no `@` avoids an extra re-render on every keystroke while still letting refs
 * track the exact selection for `+ -> Plugins` and dictation.
 */
export function nextCaretState(previous: CaretState | null, threadId: string, caret: number, draftText: string): CaretState | null {
  if (!draftText.includes('@')) return previous === null ? null : null;
  if (previous && previous.threadId === threadId && previous.caret === caret) return previous;
  return {threadId, caret};
}

export function flattenGlass(glass: GlassRect | readonly GlassRect[] | null | undefined): number[] | null {
  if (!glass) return null;
  const cards = Array.isArray(glass) ? glass : [glass];
  if (!cards.length) return null;
  return cards.flatMap(card => [card.x, card.y, card.width, card.height, card.radius, card.sigma]);
}
