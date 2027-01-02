import type {Language} from '../i18n';
import type {ProactiveTextKey} from '../i18n/proactive.ts';
import {taskMessage} from '../model/taskMessage.ts';
import type {BlockedRun, GrantReach, ProposalView} from '../model/proactiveEvents.ts';

/** A yes the user can give, the widest first. */
export interface ProposalChoice {reach: GrantReach; label: ProactiveTextKey}

/**
 * Whether allowing its schedule can help a run that stopped: it lacked a permission, and the schedule
 * is not allowed yet. Signing in or confirming an action is not the schedule's to grant.
 */
export const allowingHelps = ({binding, reason}: Pick<BlockedRun, 'binding' | 'reason'>): boolean =>
  !!binding.cron && binding.authorization === 'proposal' && reason.code === 'EVENT_NEEDS_PERMISSION';

/**
 * The ways to say yes to a card, the same in the chat and over a Live call. Only a schedule can be
 * allowed from now on.
 */
export function proposalChoices(view: ProposalView): ProposalChoice[] {
  const {phase, kind, binding, reason} = view;
  if (phase === 'queued' || phase === 'running' || phase === 'failed') return [];
  const allow: ProposalChoice = {reach: 'always', label: 'allowAlways'};
  if (reason) return allowingHelps({binding, reason}) ? [allow] : [];
  const always = binding.cron && binding.authorization === 'proposal' ? [allow] : [];
  if (kind === 'grant') return always;
  return [...always, {reach: 'once', label: binding.cron ? 'allowOnce' : 'confirm'}];
}

/** Why a run ended, in the user's language, with the detail the run recorded. */
export function proposalReason({reason}: Pick<ProposalView, 'reason'>, language: Language): string {
  if (!reason) return '';
  const message = taskMessage(language, reason.code, reason.message);
  return reason.detail && !message.includes(reason.detail) ? `${message}${language === 'zh' ? '' : ' '}${reason.detail}` : message;
}
