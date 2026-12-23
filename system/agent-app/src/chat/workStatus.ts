/**
 * The live work status under a reply (BUG-0061): one short line naming what Taku is doing right
 * now, after the nine-dot loader, with one line of detail under it (the command, the query, the
 * newest line of reasoning). It follows the work step by step and is gone once the turn ends.
 * The steps themselves stay behind it as a trail the user may open, during the turn and after.
 */
import {activityName, type Activity, type MessageBlock} from '../model/session.ts';

export type WorkStep = {kind: 'tool'; activity: Activity} | {kind: 'thinking'} | {kind: 'working'};

/** What the reply is doing now, or null when nothing should show (finished, or its text is streaming). */
type WorkBlock = Pick<MessageBlock, 'role' | 'active' | 'status' | 'activity' | 'parts' | 'thinking' | 'progress'>;

export function workStep(block: WorkBlock): WorkStep | null {
  if (block.role !== 'assistant' || !block.active || ['completed', 'failed', 'stopped'].includes(block.status)) return null;
  // Text being written is its own progress.
  if (block.parts.some(part => part.active && part.text)) return null;
  for (let i = block.activity.length - 1; i >= 0; i--) {
    if (block.activity[i].status === 'running') return {kind: 'tool', activity: block.activity[i]};
  }
  if (block.thinking?.active) return {kind: 'thinking'};
  return {kind: 'working'};
}

export function workStatusText(step: WorkStep, translate: (key: string) => string): string {
  if (step.kind === 'tool') return translate('workStep').replace('{step}', () => activityName(step.activity, translate));
  return translate(step.kind === 'thinking' ? 'workThinking' : 'working');
}

const DETAIL_MAX = 140;
const clip = (text: string, max = DETAIL_MAX) => { const chars = Array.from(text); return chars.length > max ? `${chars.slice(0, max - 1).join('')}…` : text; };
/** Reasoning summaries come as Markdown; the status shows them plain. */
const plain = (line: string) => line.replace(/^[#>\-*\s]+/, '').replace(/[*_`]+/g, '').trim();
const thoughtLines = (text: string) => text.split('\n').map(plain).filter(Boolean);
/** Everything else keeps its characters: in a command or a path, `*`, `_` and a backtick mean something. */
const rawLines = (text: string) => text.split('\n').filter(line => line.trim());

/** One line of what the current step is about, or '' when there is nothing more to say than its name. */
export function workDetail(step: WorkStep, block: Pick<MessageBlock, 'thinking' | 'progress'>): string {
  if (step.kind === 'tool') return clip(rawLines(step.activity.text)[0] ?? '');
  if (step.kind === 'thinking') return clip(thoughtLines(block.thinking?.text ?? '').at(-1) ?? '');
  return clip(rawLines(block.progress ?? '').at(-1) ?? '');
}

export interface TrailRow {
  id: string;
  kind: 'thinking' | 'tool';
  title: string;
  detail: string;
  status: Activity['status'];
}

/** What this reply did, in the order it happened: reasoning, and tool calls with what they ran. Empty when it only answered. */
export function workTrail(block: Pick<MessageBlock, 'trail'>, translate: (key: string) => string): TrailRow[] {
  return (block.trail ?? []).flatMap((step): TrailRow[] => {
    if (step.kind === 'tool') return [{id: step.activity.id, kind: 'tool', title: activityName(step.activity, translate),
      detail: clip(rawLines(step.activity.text).slice(0, 3).join('\n'), 300), status: step.activity.status}];
    const thought = thoughtLines(step.text);
    return thought.length ? [{id: step.id, kind: 'thinking', title: translate('workThought'),
      detail: clip(thought.join('\n'), 600), status: step.active ? 'running' : 'completed'}] : [];
  });
}
