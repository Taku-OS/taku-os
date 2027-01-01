import type {AccountText, AccountTextKey} from '../i18n/accounts';

/** `accounts/read`: `code` and `url` are present only while a sign-in is pending, `failure` only after one failed. */
export type AccountStatus = {connected: boolean; phase: string; kind: string; plan: string; failure: string; code: string; url: string};

/** What went wrong with one action, and the account state it was met in. */
export type SignInProblem = {text: string; phase: string | undefined; failure: string | undefined};

const failureText: Record<string, AccountTextKey> = {
  network: 'phaseUnreachable',
  blocked: 'phaseBlocked',
  expired: 'phaseExpired',
  unavailable: 'phaseUnavailable',
};

export const problemIn = (status: AccountStatus | null, text: string): SignInProblem =>
  ({text, phase: status?.phase, failure: status?.failure});

/** The [problem]'s words while the account is still in the state it was met in; a later state speaks for itself. */
export function currentProblem(status: AccountStatus, problem: SignInProblem | null): string {
  return problem && problem.phase === status.phase && problem.failure === status.failure ? problem.text : '';
}

/**
 * The one line above the sign-in buttons: the problem with the last action, else why the last
 * sign-in failed, else the invitation to sign in. Never two reasons at once.
 */
export function signInLine(status: AccountStatus, problem: SignInProblem | null, t: AccountText): {line: string; failed: boolean} {
  const current = currentProblem(status, problem);
  if (current) return {line: current, failed: true};
  if (status.phase !== 'failed') return {line: t('signInPrompt'), failed: false};
  return {line: t(failureText[status.failure] ?? 'phaseFailed'), failed: true};
}
