import {fromMarkdown} from 'mdast-util-from-markdown';

const tag = 'taku-menu-app:';
const prefix = `${tag}org.agentos.localapp.menu.m`;

const isReceipt = (line: string) => line.startsWith(prefix) && /^[a-f0-9]{32}$/.test(line.slice(prefix.length));

/** The start of a receipt that is still being written. */
const isPartialReceipt = (line: string) => !!line
  && (prefix.startsWith(line) || (line.startsWith(prefix) && /^[a-f0-9]{0,31}$/.test(line.slice(prefix.length))));

interface MarkdownNode {type: string; position?: {start: {line: number}; end: {line: number}}; children?: MarkdownNode[]}

// A receipt the Agent quotes in a code or HTML block is shown as written.
function verbatimAt(node: MarkdownNode, line: number): boolean {
  if (!node.position || node.position.start.line > line || node.position.end.line < line) return false;
  return node.type === 'code' || node.type === 'html' || !!node.children?.some(child => verbatimAt(child, line));
}

/**
 * A reply without its trailing menu app receipt, and the package the receipt names once the reply
 * is complete. The receipt is the reply's last line on its own, whatever block the Markdown above
 * it ends with. While the reply streams, and after it was interrupted, a partial receipt line is
 * hidden too, so what was hidden while streaming never reappears as text.
 */
export function menuAppReply(text: string, active: boolean, interrupted: boolean): {text: string; menuAppPackage?: string} {
  const trimmed = text.trimEnd();
  const lastLineStart = trimmed.lastIndexOf('\n') + 1;
  const lastLine = trimmed.slice(lastLineStart);
  const complete = isReceipt(lastLine);
  const partial = (active || interrupted) && isPartialReceipt(lastLine);
  if (!complete && !partial) return {text};
  if (verbatimAt(fromMarkdown(trimmed), trimmed.split('\n').length)) return {text};
  const body = text.slice(0, lastLineStart);
  if (active) return {text: body};
  return complete && !interrupted ? {text: body.trimEnd(), menuAppPackage: lastLine.slice(tag.length)} : {text: body.trimEnd()};
}
