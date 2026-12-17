import {fromMarkdown} from 'mdast-util-from-markdown';

const tag = 'taku-menu-app:';
const prefix = `${tag}org.agentos.localapp.menu.m`;

const isReceipt = (line: string) => line.startsWith(prefix) && /^[a-f0-9]{32}$/.test(line.slice(prefix.length));

/** A receipt, or the start of one, on a line nothing has followed yet: no newline, no space. */
const isReceiptInProgress = (line: string) => !!line
  && (prefix.startsWith(line) || (line.startsWith(prefix) && /^[a-f0-9]{0,32}$/.test(line.slice(prefix.length))));

interface MarkdownNode {type: string; position?: {start: {line: number}; end: {line: number}}; children?: MarkdownNode[]}

// A receipt the Agent quotes in a code or HTML block is shown as written.
function verbatimAt(node: MarkdownNode, line: number): boolean {
  if (!node.position || node.position.start.line > line || node.position.end.line < line) return false;
  return node.type === 'code' || node.type === 'html' || !!node.children?.some(child => verbatimAt(child, line));
}
const lastLineIsVerbatim = (text: string) => verbatimAt(fromMarkdown(text), text.split('\n').length);

/** Where a reply's complete trailing receipt starts, or -1 when its last line is not one. */
function receiptStart(text: string): number {
  const trimmed = text.trimEnd();
  const start = trimmed.lastIndexOf('\n') + 1;
  return isReceipt(trimmed.slice(start)) && !lastLineIsVerbatim(trimmed) ? start : -1;
}

/** Whether a reply ends with a complete menu app receipt, finished or not; such a reply is a menu app reply. */
export const endsWithMenuReceipt = (text: string) => receiptStart(text) >= 0;

/**
 * A reply without its trailing menu app receipt, and the package the receipt names once the reply
 * is complete. The receipt is the reply's last line on its own, whatever block the Markdown above
 * it ends with. While the reply streams, a complete receipt stays hidden until other text follows
 * it, and an incomplete line stays hidden only while it could still become one: a newline or space
 * after it shows it as written. A finished or interrupted reply hides only a complete receipt, so
 * no ordinary text is ever taken for one.
 */
export function menuAppReply(text: string, active: boolean, interrupted: boolean): {text: string; menuAppPackage?: string} {
  if (active) {
    const start = receiptStart(text);
    if (start >= 0) return {text: text.slice(0, start)};
    const lineStart = text.lastIndexOf('\n') + 1;
    if (!isReceiptInProgress(text.slice(lineStart)) || lastLineIsVerbatim(text)) return {text};
    return {text: text.slice(0, lineStart)};
  }
  const start = receiptStart(text);
  if (start < 0) return {text};
  const body = text.slice(0, start).trimEnd();
  return interrupted ? {text: body} : {text: body, menuAppPackage: text.trimEnd().slice(start + tag.length)};
}
