import {connectionTextFor, engineFailure, type ConnectionKey} from '../i18n/connections.ts';
/**
 * The chat banner's view of a failed turn (BUG-0055). The runtime keeps the provider's full
 * error, which the Agent and CLI read as is; the banner leads with a short localized summary and
 * keeps the full text behind "Show details", so a gateway's diagnostics (loopback URLs, whole
 * model catalogs) never take over the conversation.
 */
export type TurnErrorKind = 'model' | 'auth' | 'rateLimit' | 'context' | 'network' | 'server' | 'other';

export type TurnError = {
  kind: TurnErrorKind;
  /** One or two lines for the banner. */
  summary: string;
  /** The full error for the details view; empty when the summary already is the whole error. */
  detail: string;
};

/** A plain error at most this long, without a URL, is shown as it is. */
const SHORT_ERROR = 160;

const KINDS: [TurnErrorKind, RegExp][] = [
  ['model', /knows no model|model[_ ]not[_ ]found|unknown model|no such model|model .{0,80}(?:does not exist|is not available|unavailable|not supported)/i],
  ['auth', /\b(?:401|403)\b|unauthori[sz]ed|forbidden|invalid[_ ]api[_ ]key|incorrect api key|authentication|not signed in/i],
  ['rateLimit', /\b429\b|rate[_ -]?limit|too many requests|insufficient[_ ]quota|quota exceeded|usage limit/i],
  ['context', /context[_ ](?:length|window)|maximum context|too many tokens|prompt is too long|input is too long/i],
  ['network', /connection (?:refused|reset|closed)|econnrefused|econnreset|timed? ?out|unreachable|failed to connect|could not connect|stream disconnected|network error|\bdns\b/i],
  ['server', /\b5\d\d\b|internal server error|bad gateway|service unavailable|gateway timeout|overloaded/i],
];

// Each fits the banner's two lines on a phone.
const SUMMARIES: Record<TurnErrorKind, ConnectionKey> = {
  model: 'turnModel', auth: 'turnAuth', rateLimit: 'turnRateLimit', context: 'turnContext',
  network: 'turnNetwork', server: 'turnServer', other: 'turnOther',
};

export function turnErrorKind(raw: string): TurnErrorKind {
  for (const [kind, pattern] of KINDS) if (pattern.test(raw)) return kind;
  return 'other';
}

export function turnError(raw: string, zh: boolean): TurnError {
  const text = raw.trim();
  const kind = turnErrorKind(text);
  const t = connectionTextFor(zh ? 'zh' : 'en');
  const translated = engineFailure(text, t);
  if (translated) return {kind, summary: translated, detail: ''};
  // Short, plain messages (often written by Taku itself) already read well.
  if (kind === 'other' && text.length <= SHORT_ERROR && !/https?:\/\/|\n/.test(text)) return {kind, summary: text, detail: ''};
  return {kind, summary: t(SUMMARIES[kind]), detail: text};
}

/**
 * Identifies one runtime error for dismissal (BUG-0056): the conversation, its latest turn and
 * the text. The runtime keeps a turn's error until the next turn starts, so a refresh reads the
 * same key and stays dismissed, while a later failure, even with the same text, shows again.
 */
export function turnErrorKey(threadId: string | undefined, turnIds: readonly string[] | undefined, error: string): string {
  if (!error) return '';
  return [threadId ?? '', turnIds?.[turnIds.length - 1] ?? '', error].join('\n');
}
