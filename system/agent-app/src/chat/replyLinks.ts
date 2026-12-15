/**
 * Web links inside a reply card's styled text (issue #131 F03): a title, subtitle or caption line is
 * drawn as plain text, not Markdown, so `[label](https://…)` showed its syntax and nothing opened.
 * This splits such text into runs; a link run shows its label (a bare URL its short form, so a long
 * address never stretches the card) and opens its full URL. Only web addresses become links; any
 * other scheme keeps its words. Pure, for tests.
 */
import {isWebUrl, shortUrlLabel, trimBare} from '../native/MarkdownLinks.ts';

export type TextRun = {text: string; url?: string};

// `[label](url)`, also with `<url>`, spaces or full-width （） around it; or a bare http(s) URL ending at
// whitespace, quotes, angle brackets or CJK punctuation (as MarkdownLinks reads them).
const LINK = String.raw`(?<!\\)\[([^\[\]\n]{1,300})\][ \t]*[(（][ \t]*<?(https?:\/\/[^\n<>（）()]*?)>?[ \t]*[)）]`;
const BARE = String.raw`(?<![A-Za-z0-9])https?:\/\/[^\s<>"'\x60　-〿！-／：-＠［-｀｛-･]+`;
const PATTERN = new RegExp(`${LINK}|${BARE}`, 'gi');

export function linkRuns(text: string): TextRun[] {
  const runs: TextRun[] = [];
  const push = (run: TextRun) => {
    if (!run.text) return;
    const last = runs.at(-1);
    if (last && !last.url && !run.url) last.text += run.text; else runs.push(run);
  };
  let copied = 0;
  for (const match of text.matchAll(PATTERN)) {
    const start = match.index, [found, label, target] = match;
    push({text: text.slice(copied, start)});
    if (target !== undefined) {
      const url = target.trim().replace(/ +/g, '%20');
      const words = label.trim();
      push(isWebUrl(url) ? {text: isWebUrl(words) ? shortUrlLabel(words) : words, url} : {text: words});
      copied = start + found.length;
      continue;
    }
    const url = trimBare(found);
    push(isWebUrl(url) ? {text: shortUrlLabel(url), url} : {text: url});
    copied = start + url.length;
  }
  push({text: text.slice(copied)});
  return runs;
}

export const hasLinks = (runs: TextRun[]) => runs.some(run => run.url);
