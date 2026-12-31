// Exercise the generated page script with a controlled debounce clock and a mock WebMessage channel.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import vm from 'node:vm';
import { webcrypto } from 'node:crypto';

let selected = '', onChange, pending;
const events = [];
const context = {
  document: {
    documentElement: { setAttribute() {} },
    addEventListener(name, fn) { if (name === 'selectionchange') onChange = fn; },
  },
  testBridge: {
    addEventListener() {},
    postMessage(raw) { if (!raw.startsWith('ready:')) events.push(JSON.parse(raw).selection); },
  },
  location: new URL('https://example.com/'),
  addEventListener() {},
  getSelection() { return selected; },
  setTimeout(fn) { pending = fn; return 1; },
  clearTimeout() { pending = null; },
  fetch, btoa, crypto: webcrypto,
};
context.window = context.top = context;
vm.runInNewContext(readFileSync(process.argv[2], 'utf8'), context);
function select(text, activeElement = null) {
  selected = text;
  context.document.activeElement = activeElement;
  onChange();
  pending();
}
select('');
select('中文');
select('中文');
select('');
select('');
select('中文');
select('x');
for (const editor of [{tagName: 'INPUT'}, {tagName: 'TEXTAREA'}, {isContentEditable: true}]) {
  select('  new   text  ');
  select('private', editor);
  select('more private', editor);
}
assert.deepEqual(events, ['中文', '', '中文', '', 'new text', '', 'new text', '', 'new text', '']);
console.log('Surf selection, collapse, reselect and editor exclusion passed');
