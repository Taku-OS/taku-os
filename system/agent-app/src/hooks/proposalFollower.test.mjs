import test from 'node:test';
import assert from 'node:assert/strict';
import {ACTIVE_POLL_MS, createProposalFollower, IDLE_POLL_MS, LOG_LIMIT, OPEN_POLL_MS, QUIET_POLL_MS} from './proposalFollower.ts';
import {createFixtureEventBus, FIXTURE_MAIN_THREAD, FIXTURE_NOW, FIXTURE_TASK_THREAD} from '../model/proactiveEventsFixture.ts';
import {eventFailure, SNOOZE_MS} from '../model/proactiveEvents.ts';

const settle = async () => { for (let i = 0; i < 40; i++) await Promise.resolve(); };

/** The sample bus behind the follower's host, with its clock, timers and saved folds under the test's control. */
function setup(seed = {}, overrides = {}) {
  const state = {now: FIXTURE_NOW, calls: [], timers: [], boards: [], saved: [], stored: seed.snoozes ?? {}};
  const bus = createFixtureEventBus({preset: seed.preset, now: () => state.now});
  const count = name => state.calls.filter(call => call === name).length;
  const through = (name, run) => (...args) => { state.calls.push(name); return run(...args); };
  const host = {
    status: through('status', () => bus.repository.status()),
    proposals: through('proposals', () => bus.repository.proposals()),
    log: through('log', limit => { state.logLimit = limit; return bus.repository.log(limit, true); }),
    confirm: through('confirm', taskId => bus.repository.confirm(taskId)),
    decline: through('decline', taskId => bus.repository.decline(taskId)),
    task: through('task', taskId => bus.task(taskId)),
    loadSnoozes: async () => state.stored,
    saveSnoozes: async snoozes => { state.saved.push(snoozes); },
    publish: board => state.boards.push(board),
    now: () => state.now,
    schedule: (run, ms) => { const timer = {run, ms, cancelled: false}; state.timers.push(timer); return timer; },
    cancel: timer => { timer.cancelled = true; },
    ...overrides,
  };
  const follower = createProposalFollower(host);
  const board = () => state.boards[state.boards.length - 1];
  const pending = () => state.timers.filter(timer => !timer.cancelled);
  /** Fires the one pending timer, as the clock reaching it would. */
  const tick = async (advance = 0) => {
    const [timer] = pending();
    assert.equal(pending().length, 1, 'exactly one read is scheduled');
    timer.cancelled = true;
    state.now += advance || timer.ms;
    timer.run();
    await settle();
  };
  return {state, bus, follower, board, count, pending, tick, view: source => board().views.find(item => item.binding.source === source)};
}

test('a bus nobody subscribed to is asked for its status only, once a minute', async () => {
  const {follower, state, board, count, pending, tick} = setup({preset: 'empty'});
  follower.follow();
  await settle();
  assert.deepEqual(state.calls, ['status']);
  assert.deepEqual(board(), {views: [], ready: true});
  assert.equal(pending()[0].ms, IDLE_POLL_MS);
  await tick();
  assert.deepEqual([count('status'), count('proposals'), count('log')], [2, 0, 0]);
  // Nothing changed, so nothing is published again.
  assert.equal(state.boards.length, 1);
});

test('open proposals arrive with the events that made them due, from one log read', async () => {
  const {follower, state, board, count, pending, tick, view} = setup();
  follower.follow();
  await settle();
  assert.deepEqual(state.calls, ['status', 'proposals', 'log']);
  assert.equal(state.logLimit, LOG_LIMIT);
  assert.deepEqual(board().views.map(item => [item.binding.source, item.threadId, item.phase, item.events.length, item.missing]), [
    ['notification', FIXTURE_MAIN_THREAD, 'open', 2, 0], ['calendar', FIXTURE_MAIN_THREAD, 'open', 1, 0], ['thread', FIXTURE_TASK_THREAD, 'open', 1, 0]]);
  assert.equal(view('calendar').events[0].payload.title, 'Design review');
  assert.equal(view('calendar').expiresAt, view('calendar').createdAt + 86400000);
  assert.equal(pending()[0].ms, OPEN_POLL_MS);
  // While proposals are open they are read directly; their events are not fetched again.
  await tick();
  assert.deepEqual([count('status'), count('proposals'), count('log')], [1, 2, 1]);
  assert.equal(state.boards.length, 1);
});

test('Confirm queues the job on the bus and follows it until its reply is in the conversation', async () => {
  const {follower, bus, board, count, pending, tick, view} = setup();
  follower.follow();
  await settle();
  const taskId = view('calendar').taskId;
  const confirmed = follower.confirm(taskId);
  // The card shows the choice being sent before the bus answers.
  assert.equal(view('calendar').phase, 'confirming');
  assert.equal(await confirmed, true);
  await settle();
  assert.equal(view('calendar').phase, 'queued');
  assert.equal((await bus.repository.proposals()).value.some(item => item.taskId === taskId), false);
  assert.equal(pending()[0].ms, ACTIVE_POLL_MS);
  await tick();
  assert.equal(view('calendar').phase, 'running');
  await tick();
  // Completed: the card leaves, the other proposals stay.
  assert.equal(view('calendar'), undefined);
  assert.deepEqual(board().views.map(item => item.binding.source), ['notification', 'thread']);
  assert.equal(count('confirm'), 1);
  assert.equal(pending()[0].ms, OPEN_POLL_MS);
});

test('a second tap while a choice is on its way sends nothing more', async () => {
  const {follower, count, view} = setup();
  follower.follow();
  await settle();
  const taskId = view('calendar').taskId;
  const [first, second, third] = [follower.confirm(taskId), follower.confirm(taskId), follower.decline(taskId)];
  assert.deepEqual(await Promise.all([first, second, third]), [true, false, false]);
  assert.deepEqual([count('confirm'), count('decline')], [1, 0]);
  assert.equal(await follower.confirm('404'), false);
});

test('Dismiss declines the proposal on the bus and the card leaves', async () => {
  const {follower, bus, board, view} = setup();
  follower.follow();
  await settle();
  const taskId = view('notification').taskId;
  assert.equal(await follower.decline(taskId), true);
  await settle();
  assert.deepEqual(board().views.map(item => item.binding.source), ['calendar', 'thread']);
  assert.equal((await bus.repository.proposals()).value.length, 2);
  // The bus refuses a second answer: nothing ran, and nothing can run later.
  assert.equal((await bus.repository.confirm(taskId)).code, 'CLOSED');
});

test('a choice the gateway refused keeps the card open and says which one', async () => {
  let fail = true;
  const {follower, bus, view} = setup({}, {
    confirm: taskId => fail ? Promise.resolve(eventFailure('UNAVAILABLE')) : bus.repository.confirm(taskId),
    decline: () => Promise.reject(new Error('IPC lost')),
  });
  follower.follow();
  await settle();
  const taskId = view('calendar').taskId;
  assert.equal(await follower.confirm(taskId), false);
  await settle();
  assert.deepEqual([view('calendar').phase, view('calendar').refused], ['open', 'confirm']);
  assert.equal(await follower.decline(taskId), false);
  await settle();
  assert.deepEqual([view('calendar').phase, view('calendar').refused], ['open', 'decline']);
  // The next attempt clears the note and goes through.
  fail = false;
  assert.equal(await follower.confirm(taskId), true);
  await settle();
  assert.deepEqual([view('calendar').phase, view('calendar').refused], ['queued', '']);
});

test('a proposal answered somewhere else is no longer this card’s to answer', async () => {
  const {follower, bus, board, view, tick} = setup();
  follower.follow();
  await settle();
  const calendar = view('calendar').taskId, digest = view('notification').taskId;
  // An Agent confirms one through open access; the next read drops its card.
  await bus.repository.confirm(calendar);
  await tick();
  assert.deepEqual(board().views.map(item => item.binding.source), ['notification', 'thread']);
  // And one is declined between two reads: Confirm finds it closed and the card leaves without a note.
  await bus.repository.decline(digest);
  assert.equal(await follower.confirm(digest), false);
  await settle();
  assert.deepEqual(board().views.map(item => [item.binding.source, item.refused]), [['thread', '']]);
});

test('“Later” folds the card on this device only: the bus still holds the proposal open', async () => {
  const {follower, bus, state, pending, tick, view} = setup();
  follower.follow();
  await settle();
  const taskId = view('calendar').taskId;
  assert.equal(follower.snooze(taskId), true);
  await settle();
  assert.equal(view('calendar').snoozedUntil, FIXTURE_NOW + SNOOZE_MS);
  assert.deepEqual(state.saved[state.saved.length - 1], {[taskId]: FIXTURE_NOW + SNOOZE_MS});
  assert.equal((await bus.repository.proposals()).value.some(item => item.taskId === taskId), true);
  assert.deepEqual(state.calls.filter(call => call === 'confirm' || call === 'decline'), []);
  // "Show now" unfolds it at once.
  follower.show(taskId);
  assert.equal(view('calendar').snoozedUntil, 0);
  assert.deepEqual(state.saved[state.saved.length - 1], {});
  // Folded again, it unfolds by itself when its hour is over, even between two regular reads.
  assert.equal(follower.snooze(taskId), true);
  await settle();
  assert.equal(pending()[0].ms, OPEN_POLL_MS);
  await tick(SNOOZE_MS - 4000);
  assert.equal(view('calendar').snoozedUntil, FIXTURE_NOW + SNOOZE_MS);
  assert.equal(pending()[0].ms, 4050);
  await tick();
  assert.equal(view('calendar').snoozedUntil, 0);
  assert.deepEqual(state.saved[state.saved.length - 1], {});
});

test('folds are restored after a restart, and those of closed proposals are forgotten', async () => {
  const first = setup();
  first.follower.follow();
  await settle();
  const taskId = first.view('calendar').taskId;
  const {follower, state, view} = setup({snoozes: {[taskId]: FIXTURE_NOW + 30 * 60000, 1796000000000: FIXTURE_NOW + 30 * 60000, 1796000000001: FIXTURE_NOW - 1}});
  follower.follow();
  await settle();
  assert.equal(view('calendar').snoozedUntil, FIXTURE_NOW + 30 * 60000);
  assert.equal(view('notification').snoozedUntil, 0);
  assert.deepEqual(state.saved[state.saved.length - 1], {[taskId]: FIXTURE_NOW + 30 * 60000});
});

test('a proposal about to close cannot be put off, and a confirmed one drops its fold', async () => {
  const {follower, state, view} = setup();
  follower.follow();
  await settle();
  const taskId = view('calendar').taskId;
  state.now = view('calendar').expiresAt - 8 * 60000;
  assert.equal(follower.snooze(taskId), false);
  assert.equal(view('calendar').snoozedUntil, 0);
  state.now = FIXTURE_NOW;
  assert.equal(follower.snooze(taskId), true);
  await settle();
  assert.equal(await follower.confirm(taskId), true);
  await settle();
  assert.deepEqual([view('calendar').phase, view('calendar').snoozedUntil], ['queued', 0]);
  assert.deepEqual(state.saved[state.saved.length - 1], {});
});

test('a run that failed keeps its card and the task’s own message until it is dismissed', async () => {
  const states = ['queued', 'failed'];
  const {follower, count, pending, tick, view} = setup({}, {task: async () => ({state: states.shift() ?? 'failed', message: 'The model connection was lost.'})});
  follower.follow();
  await settle();
  const taskId = view('calendar').taskId;
  await follower.confirm(taskId);
  await settle();
  assert.equal(view('calendar').phase, 'queued');
  await tick();
  assert.deepEqual([view('calendar').phase, view('calendar').message], ['failed', 'The model connection was lost.']);
  // A failed run is not read again, and no longer keeps the fast pace.
  assert.equal(pending()[0].ms, OPEN_POLL_MS);
  await tick();
  assert.equal(count('confirm'), 1);
  follower.dismiss(taskId);
  assert.equal(view('calendar'), undefined);
  // Dismissing only removes a failed card; an open proposal is answered, never just hidden.
  follower.dismiss(view('notification').taskId);
  assert.equal(view('notification').phase, 'open');
});

test('a job whose record cannot be read is not claimed to be running', async () => {
  const {follower, tick, view} = setup({}, {task: () => Promise.reject(new Error('TASK_UNAVAILABLE'))});
  follower.follow();
  await settle();
  await follower.confirm(view('calendar').taskId);
  await settle();
  assert.equal(view('calendar').phase, 'queued');
  await tick();
  assert.equal(view('calendar'), undefined);
});

test('events that already left the log are counted, not invented, and not asked for twice', async () => {
  const {follower, bus, count, tick, view} = setup({}, {log: async () => ({ok: true, value: []})});
  follower.follow();
  await settle();
  assert.deepEqual([view('notification').events.length, view('notification').missing], [0, 2]);
  await tick();
  await tick();
  assert.equal(count('proposals'), 3);
  // A new proposal with events not looked up yet is read once more.
  const [binding] = (await bus.repository.bindings()).value.filter(item => item.source === 'subagent');
  bus.propose(binding.id, ['evt_new']);
  let logs = 0;
  const second = setup({}, {log: async () => { logs++; return {ok: true, value: []}; }});
  second.follower.follow();
  await settle();
  await second.tick();
  assert.equal(logs, 1);
});

test('one missed read keeps what was known; a second in a row means it no longer is', async () => {
  let fail = false;
  const {follower, bus, board, tick} = setup({}, {proposals: () => fail ? Promise.resolve(eventFailure('UNAVAILABLE')) : bus.repository.proposals()});
  follower.follow();
  await settle();
  assert.equal(board().views.length, 3);
  fail = true;
  await tick();
  assert.deepEqual([board().views.length, board().ready], [3, true]);
  await tick();
  assert.deepEqual(board(), {views: [], ready: false});
  // Once the bus answers again the proposals are back: none was lost, only unknown.
  fail = false;
  await tick();
  assert.deepEqual([board().views.length, board().ready], [3, true]);
});

test('a host that throws instead of answering costs one read, not the follower', async () => {
  let broken = true;
  const {follower, bus, board, pending, tick} = setup({}, {status: () => broken ? Promise.reject(new Error('bridge gone')) : bus.repository.status()});
  follower.follow();
  await settle();
  assert.deepEqual([board(), pending().length], [undefined, 1]);
  broken = false;
  await tick();
  assert.equal(board().views.length, 3);
});

test('an Assistant without the events action is asked once, then left alone until the chat returns', async () => {
  let supported = false;
  const {follower, bus, board, count, tick} = setup({}, {status: () => supported ? bus.repository.status() : Promise.resolve(eventFailure('UNSUPPORTED'))});
  follower.follow();
  await settle();
  assert.equal(board(), undefined);
  await tick();
  await tick();
  assert.deepEqual([count('proposals'), count('log')], [0, 0]);
  supported = true;
  follower.stop();
  follower.follow();
  await settle();
  assert.equal(board().views.length, 3);
});

test('stopping halts the reads, and an answer that arrives afterwards publishes nothing', async () => {
  let release;
  const held = new Promise(resolve => { release = resolve; });
  const {follower, bus, state, pending} = setup({}, {status: async () => { await held; return bus.repository.status(); }});
  follower.follow();
  await settle();
  follower.stop();
  release();
  await settle();
  assert.deepEqual([state.boards.length, pending().length], [0, 0]);
  // Following twice starts one reader, not two.
  follower.follow();
  follower.follow();
  await settle();
  assert.equal(pending().length, 1);
});

test('sources that are on but quiet are checked with one status read at a slower pace', async () => {
  const {follower, bus, board, count, pending, tick} = setup();
  for (const proposal of (await bus.repository.proposals()).value) await bus.repository.decline(proposal.taskId);
  follower.follow();
  await settle();
  assert.deepEqual([board().views.length, count('proposals'), pending()[0].ms], [0, 0, QUIET_POLL_MS]);
  // A proposal that becomes due is picked up by the next read.
  const [binding] = (await bus.repository.bindings()).value.filter(item => item.source === 'calendar');
  bus.propose(binding.id, ['evt_9']);
  await tick();
  assert.deepEqual([board().views.length, count('proposals'), pending()[0].ms], [1, 1, OPEN_POLL_MS]);
});
