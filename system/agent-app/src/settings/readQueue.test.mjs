import test from 'node:test';
import assert from 'node:assert/strict';
import {createReadQueue} from './readQueue.ts';

/** A gateway whose answers the test releases one by one. */
function gateway() {
  const pending = [];
  return {
    pending,
    fetch: () => new Promise((resolve, reject) => pending.push({resolve, reject})),
    async answer(value) { pending.shift().resolve(value); await new Promise(done => setTimeout(done, 0)); },
  };
}

test('a refresh asked for during an in-flight read runs after it, and the older answer is dropped', async () => {
  // RuntimePage: a foreground runtime/list read is in flight when the user installs; the post-install
  // refresh must still discover the download without another app-state event.
  const remote = gateway();
  const shown = [];
  const queue = createReadQueue(remote.fetch, outcome => shown.push(outcome.value));
  const foreground = queue.read();
  const afterInstall = queue.read();
  assert.equal(remote.pending.length, 1, 'one read at a time');
  await remote.answer('available');
  assert.deepEqual(shown, [], 'the pre-install answer is stale');
  assert.equal(remote.pending.length, 1, 'the trailing read went out');
  await remote.answer('downloading');
  await Promise.all([foreground, afterInstall]);
  assert.deepEqual(shown, ['downloading']);
});

test('overlapping requests coalesce into one trailing read', async () => {
  const remote = gateway();
  const shown = [];
  const queue = createReadQueue(remote.fetch, outcome => shown.push(outcome.value));
  const reads = [queue.read(), queue.read(), queue.read(), queue.read()];
  await remote.answer(1);
  await remote.answer(2);
  await Promise.all(reads);
  assert.equal(remote.pending.length, 0, 'two reads for four requests');
  assert.deepEqual(shown, [2]);
});

test('a write reply shown during a read is not overwritten by that older read', async () => {
  const remote = gateway();
  const shown = [];
  const queue = createReadQueue(remote.fetch, outcome => shown.push(outcome.value));
  const read = queue.read();
  queue.invalidate(); // show(reply)
  await remote.answer('before the write');
  await read;
  assert.deepEqual(shown, []);
  // A later read is applied as usual.
  const next = queue.read();
  await remote.answer('after');
  await next;
  assert.deepEqual(shown, ['after']);
});

test('failures are reported like answers and a stale failure is dropped', async () => {
  const remote = gateway();
  const outcomes = [];
  const queue = createReadQueue(remote.fetch, outcome => outcomes.push('error' in outcome ? 'failed' : outcome.value));
  const first = queue.read();
  remote.pending.shift().reject(new Error('offline'));
  await first;
  assert.deepEqual(outcomes, ['failed']);
  const second = queue.read();
  const third = queue.read();
  remote.pending.shift().reject(new Error('stale'));
  await new Promise(done => setTimeout(done, 0));
  await remote.answer('back');
  await Promise.all([second, third]);
  assert.deepEqual(outcomes, ['failed', 'back']);
});

test('polls never starve the page: a poll during a read neither repeats nor drops it', async () => {
  // A gateway slower than the poll interval still updates the page.
  const remote = gateway();
  const shown = [];
  const queue = createReadQueue(remote.fetch, outcome => shown.push(outcome.value));
  const first = queue.poll();
  const ticks = [queue.poll(), queue.poll()];
  await remote.answer('slow');
  await Promise.all([first, ...ticks]);
  assert.equal(remote.pending.length, 0);
  assert.deepEqual(shown, ['slow']);
  // A refresh during a poll still gets its own read.
  const poll = queue.poll();
  const refresh = queue.read();
  await remote.answer('old');
  await remote.answer('new');
  await Promise.all([poll, refresh]);
  assert.deepEqual(shown, ['slow', 'new']);
});

test('a fetch that throws at once is a failure, not a stuck queue', async () => {
  let calls = 0;
  const outcomes = [];
  const queue = createReadQueue(() => { calls += 1; if (calls === 1) throw new Error('no bridge'); return Promise.resolve('ok'); },
    outcome => outcomes.push('error' in outcome ? 'failed' : outcome.value));
  await queue.read();
  await queue.poll();
  assert.deepEqual(outcomes, ['failed', 'ok']);
});

test('leaving the page also cancels a trailing read queued during an older poll', async () => {
  const remote = gateway();
  const shown = [];
  const queue = createReadQueue(remote.fetch, result => shown.push(result));
  const poll = queue.poll();
  const refresh = queue.read();
  queue.invalidate();
  await remote.answer('stale');
  assert.equal(remote.pending.length, 0);
  await Promise.all([poll, refresh]);
  assert.deepEqual(shown, []);
});
