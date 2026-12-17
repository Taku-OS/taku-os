import test from 'node:test';
import assert from 'node:assert/strict';
import {localAppReply} from './localAppReply.ts';

const id = '0123456789abcdef'.repeat(2);
const menu = `org.agentos.localapp.menu.m${id}`, figurine = `org.agentos.localapp.figurine.f${id}`;

test('each app kit receipt names its own kind of app', () => {
  assert.deepEqual(localAppReply(`Your menu is ready.\n\ntaku-menu-app:${menu}`, false, false),
    {text: 'Your menu is ready.', localApp: {kind: 'menu', packageName: menu}});
  assert.deepEqual(localAppReply(`Your figurine is ready.\ntaku-figurine-app:${figurine}\n`, false, false),
    {text: 'Your figurine is ready.', localApp: {kind: 'figurine', packageName: figurine}});
  assert.deepEqual(localAppReply(`taku-figurine-app:${figurine}`, false, false), {text: '', localApp: {kind: 'figurine', packageName: figurine}});
});

test('a receipt on the last line follows a list, quote or heading without joining it', () => {
  for (const [kind, packageName] of [['menu', menu], ['figurine', figurine]]) {
    const receipt = `taku-${kind}-app:${packageName}`;
    for (const body of ['- Built.\n- Ready.', '1. Ready.', '> Ready.', '## Ready', 'Done.\n\n```sh\nbuild\n```']) {
      assert.deepEqual(localAppReply(`${body}\n${receipt}`, false, false), {text: body, localApp: {kind, packageName}}, body);
    }
  }
});

test('a receipt inside a code or HTML block is shown as written, even while streaming', () => {
  const receipt = `taku-figurine-app:${figurine}`;
  for (const text of [`\`\`\`\n${receipt}`, `Built:\n\n~~~text\n${receipt}\n`, `<pre>\n${receipt}`]) {
    assert.deepEqual(localAppReply(text, false, false), {text}, text);
    assert.deepEqual(localAppReply(text, true, false), {text}, text);
  }
});

test('a receipt whose tag and package disagree, or that is not the last line, is plain text', () => {
  for (const text of [`taku-menu-app:${figurine}`, `taku-figurine-app:${menu}`, `taku-figurine-app:${figurine}0`,
    `taku-figurine-app:${figurine.toUpperCase()}`, `taku-figurine-app:${figurine}\nMore text`, `See taku-figurine-app:${figurine}`,
    `\`\`\`text\ntaku-figurine-app:${figurine}\n\`\`\``, 'taku-figurine-app:org.agentos.localapp.figurine.fxyz']) {
    assert.deepEqual(localAppReply(text, false, false), {text}, text);
  }
});

test('a partial receipt is hidden while streaming and after an interruption, and never opens an app', () => {
  for (const receipt of [`taku-menu-app:${menu}`, `taku-figurine-app:${figurine}`]) {
    for (let length = 1; length <= receipt.length; length++) {
      assert.deepEqual(localAppReply(`Ready.\n${receipt.slice(0, length)}`, true, false), {text: 'Ready.\n'});
    }
    for (let length = 1; length <= receipt.length; length++) {
      assert.deepEqual(localAppReply(`Ready.\n${receipt.slice(0, length)}`, false, true), {text: 'Ready.'}, 'interrupted at ' + length);
    }
  }
  assert.deepEqual(localAppReply('Ready.\ntaku-', false, false), {text: 'Ready.\ntaku-'});
});
