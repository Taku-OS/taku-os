import test from 'node:test';
import assert from 'node:assert/strict';
import {chatPresentation, createChatPresentation} from './chatPresentation.ts';
import {beginOptimisticSubmission, reconcileOptimisticSubmission} from './optimisticChat.ts';
import {projectSession} from './session.ts';
import {retainSessionBlocks} from './sessionStream.ts';

const request = {id: 'turn/u', turnId: 'turn', role: 'user', text: 'Check Clock', attachments: ['image'], activity: [], status: 'stopped', active: false};
const reply = {id: 'turn/after/u', turnId: 'turn', role: 'assistant', text: '', attachments: [], activity: [], status: 'stopped', active: false};

test('an empty native interruption stays with its request; task history remains intact', () => {
  const session = projectSession({thread: {id: 'clock', turns: [{id: 'turn', status: 'interrupted', items: [
    {id: 'u', type: 'userMessage', content: [{type: 'text', text: 'Check Clock'}]},
  ]}]}, native: {}, historyComplete: true});
  const nativeSnapshot = structuredClone(session.blocks);
  const chat = chatPresentation(session.blocks);
  assert.equal(chat.length, 1);
  assert.equal(chat[0].requestStopped, true);
  assert.equal(chat[0].text, 'Check Clock');
  assert.equal(chat[0].id, session.blocks[0].id);
  assert.deepEqual(session.blocks, nativeSnapshot);
  assert.equal(session.blocks.length, 2);
});

test('partial answers, tool history and attachments are never folded away', () => {
  for (const payload of [{text: 'Found Clock'}, {activity: [{id: 'tool'}]}, {attachments: ['image']},
    {parts: [{id: 'turn/reply', text: '', active: false, replyState: {phase: 'interrupted', code: 'TURN_INTERRUPTED'}}]}]) {
    const blocks = [request, {...reply, ...payload}];
    assert.deepEqual(chatPresentation(blocks), blocks);
  }
});

test('missing, unrelated or intervening requests retain a visible interruption', () => {
  for (const blocks of [[reply], [{...request, turnId: 'other'}, reply], [request, {...reply, id: 'partial', text: 'Checking'}, reply]]) {
    assert.deepEqual(chatPresentation(blocks), blocks);
  }
});

test('active, failed, completed and inconsistent states are not treated as empty interruptions', () => {
  for (const patch of [{active: true}, {status: 'failed'}, {status: 'completed'}, {status: 'running'}, {status: 'waiting'}]) {
    const blocks = [request, {...reply, ...patch}];
    assert.deepEqual(chatPresentation(blocks), blocks);
  }
  const mismatched = [{...request, status: 'completed'}, reply];
  assert.deepEqual(chatPresentation(mismatched), mismatched);
});

test('a reply stopped while thinking keeps what it thought instead of folding into its request', () => {
  const session = projectSession({thread: {id: 'clock', turns: [{id: 'turn', status: 'interrupted', items: [
    {id: 'u', type: 'userMessage', content: [{type: 'text', text: 'Check Clock'}]},
    {id: 'r', type: 'reasoning', summary: ['Looking for the Clock app'], content: []},
  ]}]}, native: {}, historyComplete: true});
  const chat = chatPresentation(session.blocks);
  assert.equal(chat.length, 2);
  assert.equal(chat[0].requestStopped, undefined);
  assert.equal(chat[1].status, 'stopped');
  assert.equal(chat[1].thinking.text, 'Looking for the Clock app');
});

const turnOf = (id, status, prompt, answer) => ({id, status, items: [
  {id: `${id}-u`, type: 'userMessage', content: [{type: 'text', text: prompt}]},
  ...(answer ? [{id: `${id}-a`, type: 'agentMessage', text: answer}] : []),
]});
const threadOf = turns => projectSession({thread: {id: 'chat', turns}, native: {}, historyComplete: true});
const send = (view, requestId, text) => beginOptimisticSubmission({threadId: 'chat', requestId, text, action: 'sendMessage'}, view, 100);

test('streaming the second turn keeps every row of the finished first turn', () => {
  const present = createChatPresentation();
  const done = turnOf('one', 'completed', 'First', 'First answer');
  let session = threadOf([done]);
  const first = reconcileOptimisticSubmission(send(threadOf([]), 'r1', 'First'), session, 200);
  assert.equal(first.state, 'settled');
  let second = send(session, 'r2', 'Second');
  const history = present(session.blocks, [first, second]).slice(0, 2);
  assert.deepEqual(history.map(block => block.id), ['optimistic/r1/user', 'optimistic/r1/assistant']);

  let streamed;
  for (const answer of ['', 'S', 'Sec', 'Second answer']) {
    session = retainSessionBlocks(threadOf([done, turnOf('two', 'inProgress', 'Second', answer)]), session);
    second = reconcileOptimisticSubmission(second, session, 300);
    const rows = present(session.blocks, [first, second]);
    assert.equal(rows.length, 4);
    assert.ok(rows[0] === history[0] && rows[1] === history[1], `the first turn was rebuilt at ${JSON.stringify(answer)}`);
    assert.equal(rows[3].id, 'optimistic/r2/assistant');
    assert.equal(rows[3].text, answer);
    assert.notEqual(rows[3], streamed);
    streamed = rows[3];
  }
  assert.deepEqual(present(session.blocks, [first, second]), chatPresentation(session.blocks, [first, second]));
});

test('a waiting local row keeps its identity until its send state changes', () => {
  const present = createChatPresentation();
  const request = send(null, 'r', 'Hello');
  const waiting = present([], [request]);
  assert.equal(present([], [{...request}]), waiting);
  const failed = present([], [{...request, state: 'failed', error: 'offline'}]);
  assert.equal(failed[0], waiting[0]);
  assert.notEqual(failed[1], waiting[1]);
  assert.equal(failed[1].responseError, 'offline');
  assert.deepEqual(present([], []), []);
});
