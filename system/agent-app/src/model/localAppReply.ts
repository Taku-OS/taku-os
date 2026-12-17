import {fromMarkdown} from 'mdast-util-from-markdown';

export type LocalAppKind = 'menu' | 'figurine';
export interface LocalAppReceipt {kind: LocalAppKind; packageName: string}

// An app kit build prints `<tag><package>`, the package in the local app installer's reserved
// namespace with a 32-digit hexadecimal ID, and the Agent ends its reply with that line.
const receipts: readonly {kind: LocalAppKind; tag: string; prefix: string}[] = [
  {kind: 'menu', tag: 'taku-menu-app:', prefix: 'taku-menu-app:org.agentos.localapp.menu.m'},
  {kind: 'figurine', tag: 'taku-figurine-app:', prefix: 'taku-figurine-app:org.agentos.localapp.figurine.f'},
];

function receiptOf(line: string): LocalAppReceipt | undefined {
  for (const {kind, tag, prefix} of receipts) {
    if (line.startsWith(prefix) && /^[a-f0-9]{32}$/.test(line.slice(prefix.length))) return {kind, packageName: line.slice(tag.length)};
  }
  return undefined;
}

/** The start of a receipt that is still being written. */
const isPartialReceipt = (line: string) => !!line && receipts.some(({prefix}) =>
  prefix.startsWith(line) || (line.startsWith(prefix) && /^[a-f0-9]{0,31}$/.test(line.slice(prefix.length))));

interface MarkdownNode {type: string; position?: {start: {line: number}; end: {line: number}}; children?: MarkdownNode[]}

// A receipt the Agent quotes in a code or HTML block is shown as written.
function verbatimAt(node: MarkdownNode, line: number): boolean {
  if (!node.position || node.position.start.line > line || node.position.end.line < line) return false;
  return node.type === 'code' || node.type === 'html' || !!node.children?.some(child => verbatimAt(child, line));
}

/**
 * A reply without its trailing app receipt, and the app the receipt names once the reply is
 * complete. The receipt is the reply's last line on its own, whatever block the Markdown above
 * it ends with. While the reply streams, and after it was interrupted, a partial receipt line is
 * hidden too, so what was hidden while streaming never reappears as text.
 */
export function localAppReply(text: string, active: boolean, interrupted: boolean): {text: string; localApp?: LocalAppReceipt} {
  const trimmed = text.trimEnd();
  const lastLineStart = trimmed.lastIndexOf('\n') + 1;
  const lastLine = trimmed.slice(lastLineStart);
  const localApp = receiptOf(lastLine);
  const partial = (active || interrupted) && isPartialReceipt(lastLine);
  if (!localApp && !partial) return {text};
  if (verbatimAt(fromMarkdown(trimmed), trimmed.split('\n').length)) return {text};
  const body = text.slice(0, lastLineStart);
  if (active) return {text: body};
  return localApp && !interrupted ? {text: body.trimEnd(), localApp} : {text: body.trimEnd()};
}
