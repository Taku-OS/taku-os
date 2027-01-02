// BUG-0057: the broker's task message codes, the messages it writes and the GUI's translations
// stay in step. A broker message without a GUI translation would show in English again.
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import test from 'node:test';
import {RUNTIME_START_FAILURES, runtimeFailureMessage, taskMessage} from '../system/agent-app/src/model/taskMessage.ts';

const read = path => readFileSync(new URL(`../${path}`, import.meta.url), 'utf8');
const broker = read('system/assistant/broker/org/agentos/lab/TaskBroker.java');
const runtime = read('system/assistant/broker/org/agentos/lab/CodexAppServer.java');
const execution = read('system/assistant/broker/org/agentos/lab/TaskExecution.java');
const causes = read('system/assistant/broker/org/agentos/lab/TurnFailure.java');
const startFailures = read('system/assistant/broker/org/agentos/lab/RuntimeStartFailure.java');
const eventOutcome = read('system/assistant/broker/org/agentos/lab/EventOutcome.java');
const eventJobs = read('system/assistant/broker/org/agentos/lab/ProactiveEventJobs.java');
const gui = read('system/agent-app/src/model/taskMessage.ts');

const brokerConstants = new Map(
  [...broker.matchAll(/private static final String ([A-Z_]+) = "((?:[^"\\]|\\.)*)";/g)].map(([, name, value]) => [name, value]),
);
const messageCodesBlock = /MESSAGE_CODES = Map\.ofEntries\(([\s\S]*?)\);/.exec(broker)?.[1] ?? '';
const entries = [...messageCodesBlock.matchAll(/Map\.entry\((?:"((?:[^"\\]|\\.)*)"|([A-Z_]+)), "([A-Z_]+)"\)/g)]
  .map(([, literal, constant, code]) => ({message: literal ?? brokerConstants.get(constant) ?? '', code}));
const startFailureCodes = [...startFailures.matchAll(/^\s+([A-Z][A-Z0-9_]*)\(/gm)].map(([, code]) => code);
const eventObstacleCodes = [...eventOutcome.matchAll(/^\s+(EVENT_[A-Z0-9_]+)\(/gm)].map(([, code]) => code);
// A wake the bus closed before it ran: its record is written with its code beside the message.
const eventClosings = [...eventJobs.matchAll(/, ([A-Z_]+), Map\.of\("messageCode", "([A-Z_]+)"\)/g)]
  .map(([, constant, code]) => ({code, message: new RegExp(`static final String ${constant} = "([^"]*)";`).exec(eventJobs)?.[1]}));
const block = name => gui.slice(gui.indexOf(`const ${name}`), gui.indexOf('};', gui.indexOf(`const ${name}`)));
const codesIn = text => new Set([...text.matchAll(/^\s+([A-Z_]+): \[/gm)].map(([, code]) => code));
const brokerNotes = new Set([...(/NOTE_CODES = Map\.of\(([^;]*)\);/.exec(broker)?.[1] ?? '').matchAll(/"([A-Z_]+)"/g)].map(([, code]) => code));

test('every broker message code has a GUI translation and vice versa', () => {
  assert.ok(entries.length >= 10, 'MESSAGE_CODES was found');
  assert.ok(startFailureCodes.includes('RUNTIME_NOT_INSTALLED'), 'RuntimeStartFailure was found');
  assert.ok(eventObstacleCodes.includes('EVENT_NEEDS_PERMISSION'), 'EventOutcome.Obstacle was found');
  assert.ok(eventClosings.some(closing => closing.code === 'EVENT_PROPOSAL_EXPIRED'), 'ProactiveEventJobs closings were found');
  assert.deepEqual(
    new Set([...entries.map(entry => entry.code), ...startFailureCodes, ...eventObstacleCodes, ...eventClosings.map(closing => closing.code)]),
    codesIn(block('MESSAGES')),
  );
});

test('an event proposal that closed by itself reads the same in the record and in the English GUI', () => {
  for (const {code, message} of eventClosings) {
    assert.equal(taskMessage('en', code, message), message);
    assert.notEqual(taskMessage('zh', code, message), message);
  }
});

test('the GUI treats exactly the broker\'s runtime start failures as never delivered', () => {
  assert.deepEqual(RUNTIME_START_FAILURES, new Set(startFailureCodes));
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
