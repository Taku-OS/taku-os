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
/** Reasoning summaries and commands come as Markdown or shell text; a status line shows them plain. */
const plain = (line: string) => line.replace(/^[#>\-*\s]+/, '').replace(/[*_`]+/g, '').trim();
const lines = (text: string) => text.split('\n').map(plain).filter(Boolean);

/** One line of what the current step is about, or '' when there is nothing more to say than its name. */
export function workDetail(step: WorkStep, block: Pick<MessageBlock, 'thinking' | 'progress'>): string {
  if (step.kind === 'tool') return clip(lines(step.activity.text)[0] ?? '');
  if (step.kind === 'thinking') return clip(lines(block.thinking?.text ?? '').at(-1) ?? '');
  return clip(lines(block.progress ?? '').at(-1) ?? '');
}

export interface TrailRow {
  id: string;
  kind: 'thinking' | 'tool';
  title: string;
  detail: string;
  status: Activity['status'];
}

/** What this reply did, oldest first: its reasoning, then each tool call with what it ran. Empty when it did nothing but answer. */
export function workTrail(block: Pick<MessageBlock, 'id' | 'activity' | 'thinking'>, translate: (key: string) => string): TrailRow[] {
  const rows: TrailRow[] = [];
  const thought = lines(block.thinking?.text ?? '');
  if (thought.length) rows.push({id: `${block.id}/thinking`, kind: 'thinking', title: translate('workThought'),
    detail: clip(thought.join('\n'), 600), status: block.thinking?.active ? 'running' : 'completed'});
  for (const item of block.activity) rows.push({id: item.id, kind: 'tool', title: activityName(item, translate),
    detail: clip(lines(item.text).slice(0, 3).join('\n'), 300), status: item.status});
  return rows;
}
