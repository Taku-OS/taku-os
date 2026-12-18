import test from 'node:test';
import assert from 'node:assert/strict';
import {createCitationChecks, watchCitationSources} from './citationChecks.ts';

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

test('three BUSY responses recover on the fourth read without remounting or reviving canceled rows', {timeout: 3000}, async () => {
  const first = Promise.withResolvers(), done = Promise.withResolvers();
  const batches = [], seen = [];
  const check = createCitationChecks(async (_, replies) => {
    batches.push(replies.map(r => r.replyId));
    if (batches.length === 1) first.resolve();
    if (batches.length <= 3) throw {code: 'BUSY'};
    return [1];
  }, async () => {}, [10, 20, 40]);
  const cancel = check('a', key(1), value => seen.push(value));
  check('a', key(2), value => { seen.push(value); done.resolve(); });
  await first.promise;
  cancel();
  await done.promise;
  assert.deepEqual(batches, [['r1', 'r2'], ['r2'], ['r2'], ['r2']]);
  assert.deepEqual(seen, [1]);
});

test('exhausted reads signal failure separately from null and can be retried manually', {timeout: 3000}, async () => {
  const seen = [], failed = Promise.withResolvers(), retried = Promise.withResolvers();
  let calls = 0;
  const check = createCitationChecks(async thread => {
    if (thread === 'b') return [null];
    if (++calls <= 2) throw new Error('unreachable');
    return [2];
  }, async () => {}, [10]);
  const cancel = check('a', key(1), value => { seen.push(value); failed.resolve(); });
  check('b', key(2), value => seen.push(value));
  await failed.promise;
  assert.deepEqual(seen, [null, 'failed']);
  cancel();
  check('a', key(1), retried.resolve);
  assert.equal(await retried.promise, 2);
  assert.equal(calls, 3);
});

test('open sources keep the original indices and ignore a late result after close', {timeout: 3000}, async () => {
  const late = Promise.withResolvers(), started = Promise.withResolvers();
  const indices = [];
  let calls = 0;
  const close = watchCitationSources(async () => {
    if (++calls === 1) return {items: [{index: 1}]};
    started.resolve();
    return late.promise;
  }, current => indices.push([...current]), () => assert.fail('unexpected error'), 5);
  await started.promise;
  close();
  late.resolve({items: []});
  await new Promise(resolve => setImmediate(resolve));
  assert.deepEqual(indices, [[1]]);
  assert.equal(calls, 2);
});
