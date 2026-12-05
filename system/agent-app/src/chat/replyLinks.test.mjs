import test from 'node:test';
import assert from 'node:assert/strict';
import {hasLinks, linkRuns} from './replyLinks.ts';

test('plain text stays one run', () => {
  assert.deepEqual(linkRuns('No links here.'), [{text: 'No links here.'}]);
  assert.equal(hasLinks(linkRuns('No links here.')), false);
});

test('a Markdown link shows its label and opens its URL (#131 F03)', () => {
  assert.deepEqual(linkRuns('[打开示例页面](https://example.org/)'), [{text: '打开示例页面', url: 'https://example.org/'}]);
  assert.deepEqual(linkRuns('See [the guide](https://example.org/docs) first.'),
    [{text: 'See '}, {text: 'the guide', url: 'https://example.org/docs'}, {text: ' first.'}]);
  // Full-width parentheses and spaces in the address, as agents write them.
  assert.deepEqual(linkRuns('[示例]（https://example.org/a b）'), [{text: '示例', url: 'https://example.org/a%20b'}]);
});

test('a long bare URL opens in full but shows a short label, so it never widens the card', () => {
  const url = 'https://example.org/visual-acceptance/abcdefghijklmnopqrstuvwxyz0123456789abcdefghijklmnopqrstuvwxyz0123456789';
  const runs = linkRuns(`${url}。下一句`);
  assert.equal(runs[0].url, url);
  assert.ok(runs[0].text.length <= 45, runs[0].text);
  assert.deepEqual(runs[1], {text: '。下一句'});
  assert.deepEqual(linkRuns('Visit https://example.org/x.'), [{text: 'Visit '}, {text: 'example.org/x', url: 'https://example.org/x'}, {text: '.'}]);
});

test('only web addresses become links', () => {
  assert.deepEqual(linkRuns('[run](javascript:alert(1))'), [{text: '[run](javascript:alert(1))'}]);
  assert.equal(hasLinks(linkRuns('file:///sdcard/a.txt and mailto:a@b.c')), false);
});
