/**
 * The emailed-code sign-in as TakuAuthManager reports it (`emailCode` in `takuAccountRead`):
 * sends and checks run on its account worker, so a call returns at once and this tells how it
 * ended. `resendAt` (epoch ms) is when another code may be sent; until then a send repeats nothing.
 */
export type TakuEmailCode = {
  email: string;
  state: 'idle' | 'sending' | 'sent' | 'verifying' | 'failed' | string;
  error: string | null;
  resendAt: number;
};

/** The address as TakuAuthManager stores it. */
export function normalizeTakuEmail(address: string): string {
  return address.trim().toLowerCase();
}

/** Whether the account worker is still sending or checking a code. */
export function emailCodeWorking(code: TakuEmailCode | null | undefined): boolean {
  return code?.state === 'sending' || code?.state === 'verifying';
}

/** Whole seconds before another code may be sent; 0 once it may. */
export function resendSeconds(resendAt: number, now: number): number {
  return Math.max(0, Math.ceil((resendAt - now) / 1000));
}

/**
 * Whether sending to [address] would only repeat the code already sent to [sentTo]: the shared
 * check for the Resend button and the email field's keyboard Send, which then focuses the code.
 */
export function codeStillFresh(address: string, sentTo: string, resendAt: number, now: number): boolean {
  return !!sentTo && normalizeTakuEmail(address) === sentTo && resendSeconds(resendAt, now) > 0;
}
