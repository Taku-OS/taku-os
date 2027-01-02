/**
 * What the user has just done to a Task in the sidebar, shown before the broker's own lists say so.
 * An edit lies over the lists until the broker has carried it out (then it goes into the lists
 * themselves) or refused it (then it is lifted off). One per Task: the newest replaces the one before.
 */
import type {ThreadSummary} from './session.ts';

export type TaskEdit = {kind: 'pin'; pinned: boolean} | {kind: 'delete'}
  /** The Task as the list it moves to shows it. */
  | {kind: 'archive' | 'restore'; thread: ThreadSummary};
export type TaskEdits = Readonly<Record<string, TaskEdit>>;

/** The list as [edits] leave it; the same array when they change nothing in it. */
export function editThreads(threads: ThreadSummary[], edits: TaskEdits): ThreadSummary[] {
  return Object.entries(edits).reduce((rows, [id, edit]) => edit.kind === 'pin' ? pinnedIn(rows, id, edit.pinned)
    : edit.kind === 'restore' ? listedIn(rows, edit.thread) : withoutThread(rows, id), threads);
}

/** The archived Tasks as [edits] leave them; the same array when they change nothing in it. */
export function editArchived(archived: ThreadSummary[], edits: TaskEdits): ThreadSummary[] {
  return Object.entries(edits).reduce((rows, [id, edit]) => edit.kind === 'pin' ? rows
    : edit.kind === 'archive' ? listedIn(rows, edit.thread) : withoutThread(rows, id), archived);
}

const withoutThread = (rows: ThreadSummary[], id: string) => rows.some(row => row.id === id) ? rows.filter(row => row.id !== id) : rows;

const pinnedIn = (rows: ThreadSummary[], id: string, pinnedToTop: boolean) => rows.some(row => row.id === id && row.pinnedToTop !== pinnedToTop)
  ? rows.map(row => row.id === id ? {...row, pinnedToTop} : row) : rows;

/** [thread] in its place: both lists are in the order the broker gives them, the latest used first. */
function listedIn(rows: ThreadSummary[], thread: ThreadSummary): ThreadSummary[] {
  if (rows.some(row => row.id === thread.id)) return rows;
  const later = rows.findIndex(row => row.updatedAt < thread.updatedAt);
  return later < 0 ? [...rows, thread] : [...rows.slice(0, later), thread, ...rows.slice(later)];
}
