import test from 'node:test';
import assert from 'node:assert/strict';
import {createCitationChecks} from './citationChecks.ts';

const key = n => ({turnId: 't' + n, replyId: 'r' + n, replyRevision: 1});

test('only visible replies cost work, duplicate rows share a check and batches run serially', {timeout: 3000}, async () => {
  const batches = [], received = [];
  const ready = Promise.withResolvers(), done = Promise.withResolvers();
  let inFlight = 0, peak = 0;
  const check = createCitationChecks(async (thread, replies) => {
    batches.push([thread, replies.length]);
    peak = Math.max(peak, ++inFlight);
    await new Promise(resolve => setImmediate(resolve));
    inFlight--;
    return replies.map(r => r.replyId === 'r1' ? null : r.replyId === 'r2' ? 0 : 1);
  }, () => ready.promise);
  const record = value => {
    received.push(value);
    if (received.length === 66) done.resolve();
  };
  const unsubscribe = Array.from({length: 500}, (_, i) => check('a', key(i + 100), record));
  for (let i = 0; i < 64; ++i) check('a', key(i), record);
  check('a', key(1), record);
  check('b', key(1), record);
  unsubscribe.forEach(cancel => cancel());
  ready.resolve();
  await done.promise;
  assert.deepEqual(batches, [['a', 32], ['a', 32], ['b', 1]]);
  assert.equal(peak, 1);
  assert.deepEqual(received.slice(0, 5), [1, null, null, 0, 1]);
  assert.equal(received.at(-1), null);
});

test('a recycled row ignores in-flight counts and checks the new revision', {timeout: 3000}, async () => {
  const started = Promise.withResolvers(), finish = Promise.withResolvers(), done = Promise.withResolvers();
  const counts = [];
  const check = createCitationChecks(async (_, [reply]) => {
    if (reply.replyRevision === 1) {
      started.resolve();
      await finish.promise;
      return [1];
    }
    return [0];
  }, async () => {});
  const cancel = check('a', key(1), n => counts.push(n));
  await started.promise;
  cancel();
  check('a', {...key(1), replyRevision: 2}, n => { counts.push(n); done.resolve(); });
  finish.resolve();
  await done.promise;
  assert.deepEqual(counts, [0]);
});
