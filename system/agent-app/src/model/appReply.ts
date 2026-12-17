import {fromMarkdown} from 'mdast-util-from-markdown';
import {localAppReply, type LocalAppReceipt} from './localAppReply.ts';

export interface WebAppReceipt {project: string; revision: string}
interface AppReply {text: string; localApp?: LocalAppReceipt; webApp?: WebAppReceipt}

const tag = 'taku-web-app:';
const receipt = /^([a-z][a-z0-9-]{0,47})@([0-9a-f]{64})$/;
const prefix = /^[a-z][a-z0-9-]{0,47}(?:@[0-9a-f]{0,63})?$/;

/** Only a terminal, standalone line can name a local version. Android verifies it against the store. */
export function appReply(text: string, active: boolean, interrupted: boolean, webReady: boolean): AppReply {
  const trimmed = text.trimEnd();
  const start = trimmed.lastIndexOf('\n') + 1;
  const line = trimmed.slice(start);
  const value = line.startsWith(tag) ? line.slice(tag.length) : '';
  const match = receipt.exec(value);
  const partial = (active || (interrupted && line.startsWith(tag))) && !!line && (tag.startsWith(line) || prefix.test(value));
  if (!match && !partial) return localAppReply(text, active, interrupted);
  const body = text.slice(0, start);
  // The native reader joins blocks with a single newline. Parse the receipt as its own block
  // so a preceding list cannot swallow it as a continuation. An unclosed code fence still wins.
  if (fromMarkdown(`${body}\n${line}`).children.at(-1)?.type !== 'paragraph') return {text};
  if (active) return {text: body};
  return match && !interrupted && webReady
    ? {text: body.trimEnd(), webApp: {project: match[1], revision: match[2]}}
    : {text: body.trimEnd()};
}
