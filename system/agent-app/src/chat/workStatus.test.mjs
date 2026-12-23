import test from 'node:test';
import assert from 'node:assert/strict';
import {projectSession} from '../model/session.ts';
import {textFor} from '../i18n/index.ts';
import {workStatusText, workStep} from './workStatus.ts';

// BUG-0061: "First say Checking now. Read the battery, then the Android version, then report both."
const user = {id: 'u', type: 'userMessage', content: [{type: 'text', text: 'First say Checking now. Then read the battery and the Android version.'}]};
const checking = {id: 'c', type: 'agentMessage', phase: 'commentary', text: 'Checking now.'};
const battery = status => ({id: 't1', type: 'commandExecution', command: 'dumpsys battery', status});
const version = status => ({id: 't2', type: 'commandExecution', command: 'getprop ro.build.version.release', status});
const answer = {id: 'a', type: 'agentMessage', phase: 'final_answer', text: 'Battery: 97%\nAndroid version: 17'};
const reply = (items, running = true) => projectSession({thread: {id: 'thread', turns: [{id: 'turn', status: running ? 'inProgress' : 'completed',
  items: [user, ...items]}]}, native: running ? {activeTurnId: 'turn'} : {}}).blocks[1];
const status = (block, language = 'zh') => { const step = workStep(block); return step && workStatusText(step, key => textFor(language)(key)); };

test('the status follows each step as it happens and only the answer is shown', () => {
  assert.equal(status(reply([])), '处理中…');
  assert.equal(status(reply([checking, battery('inProgress')])), '运行命令中…');
  assert.equal(status(reply([checking, battery('inProgress')]), 'en'), 'Run command…');
  assert.equal(status(reply([checking, battery('completed'), version('completed')])), '处理中…', 'between steps');
  const done = reply([checking, battery('completed'), version('completed'), answer], false);
  assert.deepEqual(done.parts.map(part => part.text), ['Battery: 97%\nAndroid version: 17'], 'the progress message is not shown');
  assert.equal(done.text, 'Battery: 97%\nAndroid version: 17');
});

test('nothing is shown once the turn has ended, nor while the answer itself is being written', () => {
  assert.equal(workStep(reply([checking, battery('completed'), answer], false)), null);
  assert.equal(workStep({...reply([checking, battery('failed')]), status: 'failed'}), null);
  const streaming = reply([checking, battery('completed'), {id: 'a', type: 'agentMessage', phase: 'final_answer', text: 'Battery: 9'}]);
  assert.equal(streaming.parts.at(-1).active, true);
  assert.equal(workStep(streaming), null);
});

test('reasoning in progress reads as thinking', () => {
  const thinking = projectSession({thread: {id: 'thread', turns: [{id: 'turn', status: 'inProgress',
    items: [user, {id: 'r', type: 'reasoning', summary: ['Planning']}]}]}, native: {activeTurnId: 'turn'}}).blocks[1];
  assert.equal(thinking.thinking?.active, true);
  assert.equal(status(thinking, 'en'), 'Thinking…');
  assert.equal(status(thinking), '思考中…');
});

test('a finished reply without an answer shows its last progress message instead of nothing', () => {
  const unanswered = reply([checking, battery('completed')], false);
  assert.deepEqual(unanswered.parts.map(part => part.text), ['Checking now.']);
  assert.deepEqual(reply([checking, battery('inProgress')]).parts, [], 'not while the turn is still running');
});

test('the status carries one line of detail: the command, the newest reasoning line, the progress message', async () => {
  const {workDetail, workTrail} = await import('./workStatus.ts');
  const running = reply([checking, battery('inProgress')]);
  assert.equal(workDetail(workStep(running), running), 'dumpsys battery');
  const between = reply([checking, battery('completed')]);
  assert.equal(between.progress, 'Checking now.');
  assert.equal(workDetail(workStep(between), between), 'Checking now.');
  const thinking = projectSession({thread: {id: 'thread', turns: [{id: 'turn', status: 'inProgress',
    items: [user, {id: 'r', type: 'reasoning', summary: ['**Planning**\n\nRead the battery first']}]}]}, native: {activeTurnId: 'turn'}}).blocks[1];
  assert.equal(workDetail(workStep(thinking), thinking), 'Read the battery first');
  assert.equal(workDetail({kind: 'working'}, reply([])), '');
  assert.deepEqual(workTrail(running, key => textFor('zh')(key)).map(row => [row.kind, row.title, row.detail, row.status]),
    [['tool', '运行命令', 'dumpsys battery', 'running']]);
});

test('the steps stay available after the turn, and the answer is still the only body', async () => {
  const {workTrail} = await import('./workStatus.ts');
  const done = reply([checking, battery('completed'), version('completed'), answer], false);
  assert.deepEqual(workTrail(done, key => textFor('en')(key)).map(row => row.detail), ['dumpsys battery', 'getprop ro.build.version.release']);
  assert.deepEqual(done.parts.map(part => part.text), ['Battery: 97%\nAndroid version: 17']);
  assert.deepEqual(workTrail(reply([answer], false), key => textFor('en')(key)), []);
  // A progress message promoted to the reply (no answer followed) is not repeated as detail.
  assert.equal(reply([checking], false).progress, undefined);
});
