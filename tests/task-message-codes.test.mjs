// BUG-0057: the broker's task message codes, the messages it writes and the GUI's translations
// stay in step. A broker message without a GUI translation would show in English again.
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import test from 'node:test';

const read = path => readFileSync(new URL(`../${path}`, import.meta.url), 'utf8');
const broker = read('system/assistant/broker/org/agentos/lab/TaskBroker.java');
const runtime = read('system/assistant/broker/org/agentos/lab/CodexAppServer.java');
const gui = read('system/agent-app/src/model/taskMessage.ts');

const entries = [...broker.matchAll(/Map\.entry\("((?:[^"\\]|\\.)*)", "([A-Z_]+)"\)/g)].map(([, message, code]) => ({message, code}));
const guiCodes = new Set([...gui.matchAll(/^\s+([A-Z_]+): \[/gm)].map(([, code]) => code));

test('every broker message code has a GUI translation and vice versa', () => {
  assert.ok(entries.length >= 10, 'MESSAGE_CODES was found');
  assert.deepEqual(new Set(entries.map(entry => entry.code)), guiCodes);
});

test('every coded message is text the broker actually writes', () => {
  const sources = broker.replace(/MESSAGE_CODES[\s\S]*?\);/, '') + runtime;
  for (const {message} of entries) assert.ok(sources.includes(`"${message}"`), `not written anywhere: ${message}`);
});
