// BUG-0057: the broker's task message codes, the messages it writes and the GUI's translations
// stay in step. A broker message without a GUI translation would show in English again.
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import test from 'node:test';
import {isRuntimeStartFailure, runtimeFailureMessage, taskMessage} from '../system/agent-app/src/model/taskMessage.ts';

const read = path => readFileSync(new URL(`../${path}`, import.meta.url), 'utf8');
const broker = read('system/assistant/broker/org/agentos/lab/TaskBroker.java');
const runtime = read('system/assistant/broker/org/agentos/lab/CodexAppServer.java');
const execution = read('system/assistant/broker/org/agentos/lab/TaskExecution.java');
const causes = read('system/assistant/broker/org/agentos/lab/TurnFailure.java');
const startFailures = read('system/assistant/broker/org/agentos/lab/RuntimeStartFailure.java');
const gui = read('system/agent-app/src/model/taskMessage.ts');

const entries = [...broker.matchAll(/Map\.entry\("((?:[^"\\]|\\.)*)", "([A-Z_]+)"\)/g)].map(([, message, code]) => ({message, code}));
const startFailureCodes = [...startFailures.matchAll(/^\s*(RUNTIME_[A-Z_]+)\("/gm)].map(([, code]) => code);
const block = name => gui.slice(gui.indexOf(`const ${name}`), gui.indexOf('};', gui.indexOf(`const ${name}`)));
const codesIn = text => new Set([...text.matchAll(/^\s+([A-Z_]+): \[/gm)].map(([, code]) => code));
const brokerNotes = new Set([...(/NOTE_CODES = Map\.of\(([^;]*)\);/.exec(broker)?.[1] ?? '').matchAll(/"([A-Z_]+)"/g)].map(([, code]) => code));

test('every broker message code has a GUI translation and vice versa', () => {
  assert.ok(entries.length >= 10, 'MESSAGE_CODES was found');
  assert.ok(startFailureCodes.includes('RUNTIME_NOT_INSTALLED'), 'RuntimeStartFailure was found');
  assert.deepEqual(new Set([...entries.map(entry => entry.code), ...startFailureCodes]), codesIn(block('MESSAGES')));
});

test('the GUI treats exactly the broker\'s runtime start failures as never delivered', () => {
  assert.deepEqual([...codesIn(block('MESSAGES'))].filter(isRuntimeStartFailure).sort(), [...startFailureCodes].sort());
});

test('every safe runtime failure code has a bilingual GUI translation', () => {
  const failureCodes = new Set([...causes.matchAll(/^\s*(TURN_[A-Z_]+)\("/gm)].map(([, code]) => code));
  assert.ok(failureCodes.has('TURN_USAGE_LIMIT'));
  assert.deepEqual(failureCodes, codesIn(block('TURN_FAILURE_MESSAGES')));
});

test('the failure card and banner use the same localized broker diagnostic', () => {
  const raw = '[TURN_SESSION_BUDGET] The current session budget has been reached.';
  for (const language of ['en', 'zh']) {
    const summary = runtimeFailureMessage(language, 'TURN_SESSION_BUDGET');
    assert.ok(summary);
    assert.equal(taskMessage(language, 'TURN_SESSION_BUDGET', raw), summary);
    assert.notEqual(taskMessage(language, 'TURN_FAILED', raw), summary);
  }
  assert.equal(runtimeFailureMessage('en', 'TURN_UNKNOWN_NEW_CODE'), undefined);
  assert.equal(taskMessage('en', 'TURN_UNKNOWN_NEW_CODE', raw), raw);
});

test('every note the broker appends has a GUI translation and vice versa', () => {
  assert.ok(brokerNotes.size >= 2, 'NOTE_CODES was found');
  assert.deepEqual(brokerNotes, codesIn(block('NOTES')));
});

test('every coded message is text the broker actually writes', () => {
  const sources = broker.replace(/MESSAGE_CODES[\s\S]*?\);/, '') + runtime + execution;
  for (const {message} of entries) assert.ok(sources.includes(`"${message}"`), `not written anywhere: ${message}`);
});
