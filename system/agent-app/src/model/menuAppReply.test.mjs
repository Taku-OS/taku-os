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

test('a partial receipt hidden while streaming stays hidden after an interruption', () => {
  for (let length = 1; length <= receipt.length; length++) {
    assert.deepEqual(menuAppReply(`Ready.\n${receipt.slice(0, length)}`, true, false), {text: 'Ready.\n'});
    assert.deepEqual(menuAppReply(`Ready.\n${receipt.slice(0, length)}`, false, true), {text: 'Ready.'}, 'interrupted at ' + length);
  }
  assert.deepEqual(menuAppReply('Ready.\ntaku-', false, false), {text: 'Ready.\ntaku-'});
});
