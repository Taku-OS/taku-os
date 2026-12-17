import test from 'node:test';
import assert from 'node:assert/strict';
import {menuAppReply} from './menuAppReply.ts';

const menu = `org.agentos.localapp.menu.m${'0123456789abcdef'.repeat(2)}`;
const receipt = `taku-menu-app:${menu}`;

test('a receipt on the last line follows a list, quote or heading without joining it', () => {
  for (const body of ['- Built.\n- Ready.', '1. Ready.', '> Ready.', '## Ready', 'Done.\n\n```sh\nbuild\n```']) {
    assert.deepEqual(menuAppReply(`${body}\n${receipt}`, false, false), {text: body, menuAppPackage: menu}, body);
  }
});

test('a receipt inside a code or HTML block is shown as written, even while streaming', () => {
  for (const text of [`\`\`\`\n${receipt}`, `Built:\n\n~~~text\n${receipt}\n`, `<pre>\n${receipt}`]) {
    assert.deepEqual(menuAppReply(text, false, false), {text}, text);
    assert.deepEqual(menuAppReply(text, true, false), {text}, text);
  }
});

test('only the line still being written hides while streaming, and only while it could become a receipt', () => {
  for (let length = 1; length <= receipt.length; length++) {
    assert.deepEqual(menuAppReply(`Ready.\n${receipt.slice(0, length)}`, true, false), {text: 'Ready.\n'}, 'streaming at ' + length);
  }
  for (const text of ['Ready.\ntaku-\n', 'Ready.\nt\n', 'Ready.\ntaku- ', 'Ready.\ntaku-menu-app: ', 'Ready.\ntask']) {
    assert.deepEqual(menuAppReply(text, true, false), {text}, JSON.stringify(text));
  }
});

test('a complete receipt stays hidden while streaming until other text follows it', () => {
  for (const text of [`Ready.\n${receipt}\n`, `Ready.\n${receipt} `, `Ready.\n${receipt}\r\n\n`]) {
    assert.deepEqual(menuAppReply(text, true, false), {text: 'Ready.\n'}, JSON.stringify(text));
  }
  assert.deepEqual(menuAppReply(`Ready.\n${receipt}\n`, false, false), {text: 'Ready.', menuAppPackage: menu});
  for (const text of [`Ready.\n${receipt}\nMore.`, `Ready.\n${receipt} more`, `Ready.\n${receipt}\n\n- More`]) {
    assert.deepEqual(menuAppReply(text, true, false), {text}, JSON.stringify(text));
    assert.deepEqual(menuAppReply(text, false, false), {text}, JSON.stringify(text));
  }
});

// main showed these as written once the reply was over, and so does this.
test('a finished or interrupted reply keeps a last line that only starts like a receipt', () => {
  for (const text of ['Ready.\ntaku-', 'Ready.\ntaku-\n', 'Ready.\nt\n', 'Ready.\nt']) {
    for (const interrupted of [false, true]) assert.deepEqual(menuAppReply(text, false, interrupted), {text}, `${JSON.stringify(text)} interrupted=${interrupted}`);
  }
});

// main hid this one after an interruption; an unfinished receipt is ordinary text now.
test('an interrupted reply shows a partial receipt that already has its tag', () => {
  for (const text of [`Ready.\n${receipt.slice(0, -4)}`, `Ready.\n${receipt.slice(0, -4)}\n`]) {
    for (const interrupted of [false, true]) assert.deepEqual(menuAppReply(text, false, interrupted), {text}, `${JSON.stringify(text)} interrupted=${interrupted}`);
  }
});

test('only a complete receipt on a finished reply opens a card; an interrupted one is hidden without a card', () => {
  assert.deepEqual(menuAppReply(`Ready.\r\n\r\n${receipt}\n`, false, false), {text: 'Ready.', menuAppPackage: menu});
  assert.deepEqual(menuAppReply(`Ready.\n${receipt}`, false, true), {text: 'Ready.'});
});
