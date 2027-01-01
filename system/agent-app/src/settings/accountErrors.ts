import type {AccountText, AccountTextKey} from '../i18n/accounts';

const errorKeys: Record<string, AccountTextKey> = {
  INVALID_CREDENTIAL: 'errorInvalidCredential',
  SECRET_EMPTY: 'enterKey',
  LOGIN_UNREACHABLE: 'phaseUnreachable',
  LOGIN_BLOCKED: 'phaseBlocked',
  LOGIN_UNAVAILABLE: 'phaseUnavailable',
  TASK_RUNNING: 'errorLoginTaskRunning',
  ACCOUNT_UNAVAILABLE: 'statusUnavailable',
  ACCOUNT_CANCEL_FAILED: 'errorCancel',
  KEY_OPERATION_FAILED: 'errorKeyOperation',
  USER_UNAVAILABLE: 'errorUser',
  AGY_SIGN_IN_REQUIRED: 'errorAgySignIn',
  AGY_STATUS_CHECKING: 'errorAgyChecking',
  AGY_MODEL_UNAVAILABLE: 'errorAgyModel',
  MAGPIE_AGY_UNSUPPORTED: 'errorAgyUnsupported',
  AGY_NOT_INSTALLED: 'agyMissing',
  AGY_UNAVAILABLE: 'errorAgy',
  AGY_OPERATION_FAILED: 'errorAgy',
  SIGN_IN_NOT_PENDING: 'errorAgy',
  TASKS_RUNNING: 'errorTasksRunning',
  // TakuAuthManager, through the Taku account.
  ERR_INVALID_CREDENTIALS: 'errorTakuCredentials',
  ERR_INVALID_ARGUMENT: 'errorTakuCredentials',
  ERR_TRANSIENT_OFFLINE: 'errorTakuOffline',
  ERR_USER_LOCKED: 'errorTakuLocked',
  ERR_ALREADY_SIGNED_IN: 'errorTakuSignedIn',
  ERR_TOKEN_EXPIRED: 'errorTakuExpired',
  ERR_NOT_SIGNED_IN: 'takuSignedOut',
  TAKU_PASSWORD_EMPTY: 'takuEnterPassword',
  TAKU_EMAIL_EMPTY: 'takuEnterEmail',
  TAKU_EMAIL_INVALID: 'errorTakuEmail',
  TAKU_CODE_EMPTY: 'takuEnterCode',
  ERR_EMAIL_CODE_INVALID: 'errorTakuCode',
  ERR_ACCOUNT_NOT_FOUND: 'errorTakuNoAccount',
  ERR_RATE_LIMITED: 'errorTakuRateLimited',
  BROWSER_UNAVAILABLE: 'browserRequired',
};

/** A failed account call, said for people. */
export function accountFailure(problem: unknown, t: AccountText): string {
  const code = problem instanceof Error ? problem.message : String(problem);
  const gatewayCode = problem instanceof Error ? (problem as {code?: string}).code : undefined;
  return t(errorKeys[code] ?? (gatewayCode ? errorKeys[gatewayCode] : undefined) ?? 'errorGeneric');
}
