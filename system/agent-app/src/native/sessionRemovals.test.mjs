import test from 'node:test';
import assert from 'node:assert/strict';
import {replaceModules} from '../testing/replaceModules.mjs';

const runtime = {asked: [], answer: null};
globalThis[Symbol.for('taku.session-removals-test')] = runtime;
await replaceModules(import.meta.url, [['./agent', `data:text/javascript,${encodeURIComponent(`
  const runtime = globalThis[Symbol.for('taku.session-removals-test')];
  export const callAgent = async (action, {operation, ...params}) => { runtime.asked.push(params); return runtime.answer(params); };`)}`]]);
const {checkRemoval, removalDone, submitRemoval} = await import('./sessionRemovals.ts');

const request = {threadId: 'a', target: 'restore', requestId: 'r1'};
const receipt = (extra = {}) => ({threadId: 'a', requestId: 'r1', target: 'restore', accepted: true, completed: true, targetReached: true, outcome: '', ...extra});
const unavailable = {threadId: 'a', status: 'unavailable', completed: false};
const waiting = receipt({completed: false, targetReached: false});

/** Time passes only as it is waited for. */
test.beforeEach(t => {
  const real = {now: Date.now, setTimeout: globalThis.setTimeout};
  let now = 0;
  Date.now = () => now;
  globalThis.setTimeout = (run, ms) => { now += ms; queueMicrotask(run); };
  runtime.asked = []; runtime.answer = () => waiting; runtime.now = () => now;
  t.after(() => { Date.now = real.now; globalThis.setTimeout = real.setTimeout; });
});

test('a request counts as carried out only when its own record is saved, completed and reached', async () => {
  for (const [now, outcome] of [
    [receipt(), 'reached'],
    [waiting, 'pending'],
    [receipt({completed: false}), 'pending'],
    [receipt({accepted: false, phase: 'persistence'}), 'pending'],
    [receipt({targetReached: false}), 'pending'],
    [receipt({targetReached: false, outcome: 'no_record'}), 'noRecord'],
    [receipt({target: 'delete'}), 'superseded'],
    [receipt({target: 'delete', completed: false}), 'superseded'],
    [receipt({requestId: 'r2'}), 'superseded'],
    [receipt({threadId: 'b'}), 'pending'],
  ]) {
    runtime.answer = () => now;
    assert.equal(await checkRemoval(request), outcome, JSON.stringify(now));
  }
  runtime.answer = () => { throw new Error('offline'); };
  assert.equal(await checkRemoval(request), 'pending');
});

test('a receipt that is not available is looked for in the current record, and proves nothing without one', async () => {
  runtime.answer = () => unavailable;
  assert.equal(await checkRemoval(request), 'pending');
  assert.deepEqual(runtime.asked, [{action: 'get', threadId: 'a', requestId: 'r1'}, {action: 'get', threadId: 'a'}]);
  runtime.answer = ({requestId}) => requestId ? unavailable : receipt({requestId: 'r2', target: 'delete'});
  assert.equal(await checkRemoval(request), 'superseded');
  runtime.answer = ({requestId}) => requestId ? unavailable : receipt({requestId: 'r2'});
  assert.equal(await checkRemoval(request), 'superseded', 'the same target, but somebody else asked');
});

test('a request without an ID cannot claim a different receipt for the same target', async () => {
  const nameless = {...request, requestId: undefined};
  runtime.answer = () => receipt();
  assert.equal(await removalDone(nameless, {...unavailable, accepted: true, completed: true, targetReached: true}), 'superseded');
  assert.deepEqual(runtime.asked, [{action: 'get', threadId: 'a'}]);
  runtime.answer = () => receipt({target: 'archive'});
  assert.equal(await checkRemoval(nameless), 'superseded');
});

test('a broker that is not done after 30 seconds leaves the request pending, and can still be asked', async () => {
  assert.equal(await removalDone(request, waiting), 'pending');
  assert.ok(runtime.now() >= 30_000 && runtime.asked.length > 1);
  runtime.answer = () => receipt();
  assert.equal(await checkRemoval(request), 'reached');
});

test('a request is followed until it is over, a deletion that takes it over included', async () => {
  const answers = [waiting, unavailable, unavailable, receipt()];
  runtime.answer = () => answers.shift();
  assert.equal(await removalDone(request, waiting), 'reached');
  const upgraded = [waiting, receipt({target: 'delete', completed: false})];
  runtime.answer = () => upgraded.shift();
  assert.equal(await removalDone(request, waiting), 'superseded');
});

test('an answer to the submission that names another target is no success, however complete', async () => {
  assert.equal(await removalDone(request, receipt({target: 'delete'})), 'superseded');
  assert.equal(await removalDone(request, receipt()), 'reached');
  assert.deepEqual(runtime.asked, [], 'both are known from the submission');
});

test('a removal goes to the durable records, an archive with its condition', async () => {
  await submitRemoval('a', 'delete');
  await submitRemoval('a', 'archive', {requireIdle: true});
  assert.deepEqual(runtime.asked, [{action: 'submit', threadId: 'a', target: 'delete'}, {action: 'submit', threadId: 'a', target: 'archive', requireIdle: true}]);
});
