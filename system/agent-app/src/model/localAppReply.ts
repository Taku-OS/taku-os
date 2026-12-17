import {fromMarkdown} from 'mdast-util-from-markdown';

export type LocalAppKind = 'menu' | 'figurine';
export interface LocalAppReceipt {kind: LocalAppKind; packageName: string}

// An app kit build prints `<tag><package>`, the package in the local app installer's reserved
// namespace with a 32-digit hexadecimal ID, and the Agent ends its reply with that line.
const receipts: readonly {kind: LocalAppKind; tag: string; prefix: string}[] = [
  {kind: 'menu', tag: 'taku-menu-app:', prefix: 'taku-menu-app:org.agentos.localapp.menu.m'},
  {kind: 'figurine', tag: 'taku-figurine-app:', prefix: 'taku-figurine-app:org.agentos.localapp.figurine.f'},
];

/**
 * A reply without its trailing app receipt, and the app the receipt names once the reply is
 * complete. While the reply streams (or after it was interrupted mid-receipt) a partial receipt
 * line is hidden too, so it never flashes as text.
 */
export function localAppReply(text: string, active: boolean, interrupted: boolean): {text: string; localApp?: LocalAppReceipt} {
  const trimmed = text.trimEnd();
  const lastLineStart = trimmed.lastIndexOf('\n') + 1;
  const lastLine = trimmed.slice(lastLineStart);
  const hidePartial = active || (interrupted && receipts.some(({tag}) => lastLine.startsWith(tag)));
  let localApp: LocalAppReceipt | undefined, partial = false;
  for (const {kind, tag, prefix} of receipts) {
    const suffix = lastLine.startsWith(prefix) ? lastLine.slice(prefix.length) : null;
    if (suffix?.length === 32 && /^[a-f0-9]+$/.test(suffix)) localApp = {kind, packageName: lastLine.slice(tag.length)};
    partial ||= hidePartial && !!lastLine && (prefix.startsWith(lastLine) || (suffix !== null && /^[a-f0-9]{0,31}$/.test(suffix)));
  }
  if ((!localApp && !partial) || fromMarkdown(trimmed).children.at(-1)?.type !== 'paragraph') return {text};
  const body = text.slice(0, lastLineStart);
  if (active) return {text: body};
  return localApp && !interrupted ? {text: body.trimEnd(), localApp} : {text: body.trimEnd()};
}
