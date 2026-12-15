/**
 * A pinned Task capsule's second line (Figma 1-0 1725:1990): a 14 dp glyph for the kind of work and
 * a few words for the step itself. The words are the turn's own reasoning heading when it has one
 * ("Searching for hotels"), else the name the chat gives the tool at work, else "Working". The glyph
 * is the web for searching and browsing, Panels for building a panel or card, the pencil otherwise.
 */
import {activityName, stepActivity} from '../model/session.ts';
import type {TaskStep} from '../model/taskStatus.ts';

export type StepIcon = 'stepWeb' | 'stepPanel' | 'stepEdit';

const WEB = /surf|browser|web|search|internet/i;
const PANEL = /panel|card|genui|generate_?ui|matter|widget/i;
const names = (step: TaskStep) => `${step.tool} ${step.server} ${step.namespace}`;

export function stepIcon(step: TaskStep | undefined): StepIcon {
  if (!step) return 'stepEdit';
  if (step.type === 'webSearch' || WEB.test(names(step))) return 'stepWeb';
  if (PANEL.test(names(step))) return 'stepPanel';
  return 'stepEdit';
}

export function stepText(step: TaskStep | undefined, translate: (key: string) => string): string {
  const plain = (text: string) => text.replace(/[….]+$/, '').trim();
  if (!step) return plain(translate('working'));
  if (step.title) return step.title;
  if (step.type === 'reasoning') return plain(translate('workThinking'));
  if (step.type === 'agentMessage') return plain(translate('working'));
  return plain(activityName(stepActivity(step), translate));
}
