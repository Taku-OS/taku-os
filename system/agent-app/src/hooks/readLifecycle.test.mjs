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


/** A read whose attempts the test answers one by one, on a clock the test moves; [timers] are its scheduled retries, fired by the test. */
function retried(retries = 3) {
  const attempts = [], timers = [];
  let time = 0;
  const read = retryingRead(() => { const attempt = deferred(); attempts.push(attempt); return attempt.promise; },
    {retries, pauseMs: failures => 1000 * 2 ** (failures - 1), now: () => time,
      schedule: (fire, delayMs) => { const timer = {fire, delayMs, cancelled: false}; timers.push(timer); return () => { timer.cancelled = true; }; }});
  return {read, attempts, timers, advance: ms => { time += ms; }};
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

test('each failure with retries left schedules its retry for the end of its pause, which runs it unasked', async () => {
  const {read, attempts, timers} = retried();
  const first = read.run(); attempts[0].resolve(false); await first;
  for (const [index, pause] of [1000, 2000, 4000].entries()) {
    assert.equal(timers.length, index + 1);
    assert.equal(timers[index].delayMs, pause);
    timers[index].fire();
    assert.equal(attempts.length, index + 2, 'the timer runs the retry');
    attempts.at(-1).resolve(false); await new Promise(resolve => setImmediate(resolve));
  }
  assert.equal(timers.length, 3, 'no retry is scheduled once they are spent');
});

test('an attempt started before the timer takes its place, and a success schedules nothing', async () => {
  const {read, attempts, timers, advance} = retried();
  const first = read.run(); attempts[0].resolve(false); await first;
  advance(1000);
  const retry = read.retry();
  assert.equal(timers[0].cancelled, true, 'the asked-for retry replaces the scheduled one');
  attempts[1].resolve(true); await retry;
  assert.equal(timers.length, 1);
  assert.equal(attempts.length, 2);
});

test('a cancelled read never fires its scheduled retry, nor schedules one after an attempt still running', async () => {
  const {read, attempts, timers, advance} = retried();
  const first = read.run(); attempts[0].resolve(false); await first;
  read.cancel();
  assert.equal(timers[0].cancelled, true);
  timers[0].fire();
  advance(60_000);
  assert.equal(read.retry(), null);
  assert.equal(attempts.length, 1);

  const other = retried();
  const running = other.read.run();
  other.read.cancel();
  other.attempts[0].resolve(false); await running;
  assert.equal(other.timers.length, 0);
});
