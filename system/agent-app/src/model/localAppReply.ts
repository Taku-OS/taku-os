import {fromMarkdown} from 'mdast-util-from-markdown';

export type LocalAppKind = 'menu' | 'figurine';
export interface LocalAppReceipt {kind: LocalAppKind; packageName: string}

// An app kit build prints `<tag><package>`, the package in the local app installer's reserved
// namespace with a 32-digit hexadecimal ID, and the Agent ends its reply with that line.
const receipts: readonly {kind: LocalAppKind; tag: string; prefix: string}[] = [
  {kind: 'menu', tag: 'taku-menu-app:', prefix: 'taku-menu-app:org.agentos.localapp.menu.m'},
  {kind: 'figurine', tag: 'taku-figurine-app:', prefix: 'taku-figurine-app:org.agentos.localapp.figurine.f'},
];

/** The receipt tags this chat reads; its manifest declares them (`org.agentos.agent.LOCAL_APP_RECEIPTS`). */
export const localAppReceiptTags = receipts.map(({tag}) => tag);

function receiptOf(line: string): LocalAppReceipt | undefined {
  for (const {kind, tag, prefix} of receipts) {
    if (line.startsWith(prefix) && /^[a-f0-9]{32}$/.test(line.slice(prefix.length))) return {kind, packageName: line.slice(tag.length)};
  }
  return undefined;
}

/** A receipt, or the start of one, on a line nothing has followed yet: no newline, no space. */
const isReceiptInProgress = (line: string) => !!line && receipts.some(({prefix}) =>
  prefix.startsWith(line) || (line.startsWith(prefix) && /^[a-f0-9]{0,32}$/.test(line.slice(prefix.length))));

interface MarkdownNode {type: string; position?: {start: {line: number}; end: {line: number}}; children?: MarkdownNode[]}

// A receipt the Agent quotes in a code or HTML block is shown as written.
function verbatimAt(node: MarkdownNode, line: number): boolean {
  if (!node.position || node.position.start.line > line || node.position.end.line < line) return false;
  return node.type === 'code' || node.type === 'html' || !!node.children?.some(child => verbatimAt(child, line));
}
const lastLineIsVerbatim = (text: string) => verbatimAt(fromMarkdown(text), text.split('\n').length);

/** A reply's complete trailing receipt and where it starts, unless its last line is not one. */
function trailingReceipt(text: string): {start: number; localApp: LocalAppReceipt} | undefined {
  const trimmed = text.trimEnd();
  const start = trimmed.lastIndexOf('\n') + 1;
  const localApp = receiptOf(trimmed.slice(start));
  return localApp && !lastLineIsVerbatim(trimmed) ? {start, localApp} : undefined;
}

/**
 * A reply without its trailing app receipt, and the app the receipt names once the reply is
 * complete. The receipt is the reply's last line on its own, whatever block the Markdown above
 * it ends with. While the reply streams, a complete receipt stays hidden until other text follows
 * it, and an incomplete line stays hidden only while it could still become one: a newline or space
 * after it shows it as written. A finished or interrupted reply hides only a complete receipt, so
 * no ordinary text is ever taken for one.
 */
export function localAppReply(text: string, active: boolean, interrupted: boolean): {text: string; localApp?: LocalAppReceipt} {
  const receipt = trailingReceipt(text);
  if (active) {
    if (receipt) return {text: text.slice(0, receipt.start)};
    const lineStart = text.lastIndexOf('\n') + 1;
    if (!isReceiptInProgress(text.slice(lineStart)) || lastLineIsVerbatim(text)) return {text};
    return {text: text.slice(0, lineStart)};
  }
  if (!receipt) return {text};
  const body = text.slice(0, receipt.start).trimEnd();
  return interrupted ? {text: body} : {text: body, localApp: receipt.localApp};
}
