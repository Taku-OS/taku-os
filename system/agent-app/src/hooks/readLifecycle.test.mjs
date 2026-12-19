import test from 'node:test';
import assert from 'node:assert/strict';
import {restoreConversation, readCurrent, retryingRead} from './readLifecycle.ts';

const deferred = () => {
  let resolve, reject;
  const promise = new Promise((yes, no) => { resolve = yes; reject = no; });
  return {promise, resolve, reject};
};

test('an explicit conversation and local draft restore without waiting for the history index', async () => {
  const index = deferred(), selected = [], failures = [];
  await restoreConversation({preferred: 'known-thread', list: () => index.promise,
    select: async id => { selected.push(id); }, isCurrent: () => true, onListError: error => failures.push(error)});
  assert.deepEqual(selected, ['known-thread']);
  index.reject(new Error('index unavailable'));
  await Promise.resolve();
  assert.equal(failures.length, 1);
  assert.deepEqual(selected, ['known-thread']);
});

test('a failed index still restores the unsent local new-conversation draft', async () => {
  const selected = [], failures = [];
  await restoreConversation({preferred: '', list: async () => { throw new Error('offline'); },
    select: async id => { selected.push(id); }, isCurrent: () => true, onListError: error => failures.push(error)});
  assert.deepEqual(selected, ['']);
  assert.equal(failures.length, 1);
});

test('an index completing after explicit navigation does not select an older route', async () => {
  const index = deferred(), selected = [];
  let current = true;
  const restoring = restoreConversation({preferred: '', list: () => index.promise,
    select: async id => { selected.push(id); }, isCurrent: () => current, onListError: () => {}});
  current = false;
  index.resolve([{id: 'old-thread'}]);
  await restoring;
  assert.deepEqual(selected, []);
});

test('an already superseded startup route neither reloads history nor selects a conversation', async () => {
  const calls = [];
  await restoreConversation({preferred: 'old-route', list: async () => { calls.push('list'); return []; },
    select: async id => { calls.push(id); }, isCurrent: () => false, onListError: () => {}});
  assert.deepEqual(calls, []);
});

test('a local receipt read failure releases restoration without accepting a draft or enabling Send', async () => {
  let restoring = true, draftReady = false;
  const errors = [];
  await readCurrent({read: async () => { throw new Error('storage unavailable'); }, isCurrent: () => true,
    accept: () => { draftReady = true; }, reject: error => errors.push(error), settled: () => { restoring = false; }});
  assert.equal(restoring, false);
  assert.equal(draftReady, false);
  assert.equal(errors.length, 1);
});

test('late success and failure from a previous thread are both ignored', async () => {
  for (const fail of [false, true]) {
    const pending = deferred(), calls = [];
    let current = true;
    const reading = readCurrent({read: () => pending.promise, isCurrent: () => current,
      accept: value => calls.push(value), reject: error => calls.push(error), settled: () => calls.push('settled')});
    current = false;
    if (fail) pending.reject(new Error('old error')); else pending.resolve('old history');
    await reading;
    assert.deepEqual(calls, []);
  }
});


/** A read whose attempts the test answers one by one, on a clock the test moves. */
function retried(retries = 3) {
  const attempts = [];
  let time = 0;
  const read = retryingRead(() => { const attempt = deferred(); attempts.push(attempt); return attempt.promise; },
    {retries, pauseMs: failures => 1000 * 2 ** (failures - 1), now: () => time});
  return {read, attempts, advance: ms => { time += ms; }};
}

test('a retrying read is never retried before it failed, nor after it succeeded', async () => {
  const {read, attempts, advance} = retried();
  assert.equal(read.retry(), null);
  const first = read.run();
  assert.equal(read.retry(), first, 'a trigger while it runs joins the attempt');
  assert.equal(read.run(), first);
  attempts[0].resolve(true); await first;
  advance(60_000);
  assert.equal(read.retry(), null);
  assert.equal(attempts.length, 1);
});

test('a failed read is retried at most three times, each only after its growing pause', async () => {
  const {read, attempts, advance} = retried();
  const first = read.run(); attempts[0].resolve(false); await first;
  for (const pause of [1000, 2000, 4000]) {
    advance(pause - 1);
    assert.equal(read.retry(), null, 'asking again sooner does not run it early');
    advance(1);
    const retry = read.retry();
    assert.ok(retry);
    assert.equal(read.retry(), retry, 'triggers while a retry runs join it');
    attempts.at(-1).reject(new Error('BUSY')); await retry;
  }
  advance(60_000);
  assert.equal(read.retry(), null, 'the retries are spent');
  assert.equal(attempts.length, 4);
});

test('a retry that succeeds ends the retries', async () => {
  const {read, attempts, advance} = retried();
  const first = read.run(); attempts[0].resolve(false); await first;
  advance(1000);
  const retry = read.retry(); attempts[1].resolve(true); await retry;
  advance(60_000);
  assert.equal(read.retry(), null);
  assert.equal(attempts.length, 2);
});
