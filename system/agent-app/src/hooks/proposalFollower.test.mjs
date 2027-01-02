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
    waiting: through('waiting', () => bus.repository.waiting()),
    authorize: through('authorize', (...args) => bus.repository.authorize(...args)),
    acknowledge: through('acknowledge', taskId => bus.repository.acknowledge(taskId)),
    log: through('log', limit => { state.logLimit = limit; return bus.repository.log(limit, true); }),
    confirm: through('confirm', (...args) => bus.repository.confirm(...args)),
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
  const card = id => board().views.find(item => item.id === id);
  return {state, bus, follower, board, count, pending, tick, card, view: source => board().views.find(item => item.binding.source === source)};
}

test('a bus nobody subscribed to is asked for its status only, once a minute', async () => {
  const {follower, state, board, count, pending, tick} = setup({preset: 'empty'});
  follower.follow();
  await settle();
  assert.deepEqual(state.calls, ['status']);
  assert.deepEqual(board(), {views: [], ready: true});
  assert.equal(pending()[0].ms, IDLE_POLL_MS);
  await tick();
  assert.deepEqual([count('status'), count('waiting'), count('log')], [2, 0, 0]);
  // Nothing changed, so nothing is published again.
  assert.equal(state.boards.length, 1);
});

test('open proposals arrive with the events that made them due, from one log read', async () => {
  const {follower, state, board, count, pending, tick, view} = setup();
  follower.follow();
  await settle();
  assert.deepEqual(state.calls, ['status', 'waiting', 'log']);
  assert.equal(state.logLimit, LOG_LIMIT);
  assert.deepEqual(board().views.map(item => [item.binding.source, item.threadId, item.phase, item.events.length, item.missing]), [
    ['notification', FIXTURE_MAIN_THREAD, 'open', 2, 0], ['calendar', FIXTURE_MAIN_THREAD, 'open', 1, 0], ['thread', FIXTURE_TASK_THREAD, 'open', 1, 0]]);
  assert.equal(view('calendar').events[0].payload.title, 'Design review');
  assert.equal(view('calendar').expiresAt, view('calendar').createdAt + 86400000);
  assert.equal(pending()[0].ms, OPEN_POLL_MS);
  // While proposals are open they are read directly; their events are not fetched again.
  await tick();
  assert.deepEqual([count('status'), count('waiting'), count('log')], [1, 2, 1]);
  assert.equal(state.boards.length, 1);
});

test('Confirm queues the job on the bus and follows it until its reply is in the conversation', async () => {
  const {follower, bus, board, count, pending, tick, view, card} = setup();
  follower.follow();
  await settle();
  const taskId = view('calendar').id;
  const confirmed = follower.confirm(card(taskId), 'once');
  // The card shows the choice being sent before the bus answers.
  assert.equal(view('calendar').phase, 'confirming');
  assert.equal(await confirmed, true);
  await settle();
  assert.equal(view('calendar').phase, 'queued');
  assert.equal((await bus.repository.waiting()).value.proposals.some(item => item.taskId === taskId), false);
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
  const {follower, count, view, card} = setup();
  follower.follow();
  await settle();
  const taskId = view('calendar').id;
  const [first, second, third] = [follower.confirm(card(taskId), 'once'), follower.confirm(card(taskId), 'once'), follower.decline(card(taskId))];
  assert.deepEqual(await Promise.all([first, second, third]), [true, false, false]);
  assert.deepEqual([count('confirm'), count('decline')], [1, 0]);
  assert.equal(await follower.confirm({...view('thread'), id: '404'}, 'once'), false);
});

test('Dismiss declines the proposal on the bus and the card leaves', async () => {
  const {follower, bus, board, view, card} = setup();
  follower.follow();
  await settle();
  const taskId = view('notification').id;
  assert.equal(await follower.decline(card(taskId)), true);
  await settle();
  assert.deepEqual(board().views.map(item => item.binding.source), ['calendar', 'thread']);
  assert.equal((await bus.repository.waiting()).value.proposals.length, 2);
  // The bus refuses a second answer: nothing ran, and nothing can run later.
  assert.equal((await bus.repository.confirm(taskId, 1, false)).code, 'CLOSED');
});

test('a choice the gateway refused keeps the card open and says which one', async () => {
  let fail = true;
  const {follower, bus, view, card} = setup({}, {
    confirm: (...args) => fail ? Promise.resolve(eventFailure('UNAVAILABLE')) : bus.repository.confirm(...args),
    decline: () => Promise.reject(new Error('IPC lost')),
  });
  follower.follow();
  await settle();
  const taskId = view('calendar').id;
  assert.equal(await follower.confirm(card(taskId), 'once'), false);
  await settle();
  assert.deepEqual([view('calendar').phase, view('calendar').refused], ['open', 'confirm']);
  assert.equal(await follower.decline(card(taskId)), false);
  await settle();
  assert.deepEqual([view('calendar').phase, view('calendar').refused], ['open', 'decline']);
  // The next attempt clears the note and goes through.
  fail = false;
  assert.equal(await follower.confirm(card(taskId), 'once'), true);
  await settle();
  assert.deepEqual([view('calendar').phase, view('calendar').refused], ['queued', '']);
});

test('a proposal answered somewhere else is no longer this card’s to answer', async () => {
  const {follower, bus, board, view, tick, card} = setup();
  follower.follow();
  await settle();
  const calendar = view('calendar').id, digest = view('notification').id;
  // An Agent confirms one through open access; the next read drops its card.
  await bus.repository.confirm(calendar, 1, false);
  await tick();
  assert.deepEqual(board().views.map(item => item.binding.source), ['notification', 'thread']);
  // And one is declined between two reads: Confirm finds it closed and the card leaves without a note.
  await bus.repository.decline(digest);
  assert.equal(await follower.confirm(card(digest), 'once'), false);
  await settle();
  assert.deepEqual(board().views.map(item => [item.binding.source, item.refused]), [['thread', '']]);
});

test('“Later” folds the card on this device only: the bus still holds the proposal open', async () => {
  const {follower, bus, state, pending, tick, view} = setup();
  follower.follow();
  await settle();
  const taskId = view('calendar').id;
  assert.equal(follower.snooze(taskId), true);
  await settle();
  assert.equal(view('calendar').snoozedUntil, FIXTURE_NOW + SNOOZE_MS);
  assert.deepEqual(state.saved[state.saved.length - 1], {[taskId]: FIXTURE_NOW + SNOOZE_MS});
  assert.equal((await bus.repository.waiting()).value.proposals.some(item => item.taskId === taskId), true);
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
  const taskId = first.view('calendar').id;
  const {follower, state, view} = setup({snoozes: {[taskId]: FIXTURE_NOW + 30 * 60000, 1796000000000: FIXTURE_NOW + 30 * 60000, 1796000000001: FIXTURE_NOW - 1}});
  follower.follow();
  await settle();
  assert.equal(view('calendar').snoozedUntil, FIXTURE_NOW + 30 * 60000);
  assert.equal(view('notification').snoozedUntil, 0);
  assert.deepEqual(state.saved[state.saved.length - 1], {[taskId]: FIXTURE_NOW + 30 * 60000});
});

test('a proposal about to close cannot be put off, and a confirmed one drops its fold', async () => {
  const {follower, state, view, card} = setup();
  follower.follow();
  await settle();
  const taskId = view('calendar').id;
  state.now = view('calendar').expiresAt - 8 * 60000;
  assert.equal(follower.snooze(taskId), false);
  assert.equal(view('calendar').snoozedUntil, 0);
  state.now = FIXTURE_NOW;
  assert.equal(follower.snooze(taskId), true);
  await settle();
  assert.equal(await follower.confirm(card(taskId), 'once'), true);
  await settle();
  assert.deepEqual([view('calendar').phase, view('calendar').snoozedUntil], ['queued', 0]);
  assert.deepEqual(state.saved[state.saved.length - 1], {});
});

test('a snoozed proposal that returns has a new deadline, on its card and for “Later”', async () => {
  const {follower, state, bus, tick, view, board} = setup();
  follower.follow();
  await settle();
  const {id, createdAt} = view('notification');
  // Put off and back between two reads: only its deadline tells the card apart.
  state.now += 2 * 3600000;
  bus.hold(id);
  bus.resurface(id);
  const boards = state.boards.length;
  await tick();
  assert.equal(state.boards.length, boards + 1);
  assert.equal(view('notification').expiresAt, FIXTURE_NOW + 26 * 3600000);
  // More than a day after it was made it returns from a longer one.
  bus.hold(id);
  await tick();
  assert.equal(view('notification'), undefined);
  state.now = createdAt + 25 * 3600000;
  bus.resurface(id);
  const returned = state.now;
  await tick();
  assert.deepEqual([view('notification').createdAt, view('notification').expiresAt], [createdAt, returned + 24 * 3600000]);
  assert.deepEqual(board().views.map(item => item.createdAt), board().views.map(item => item.createdAt).toSorted((a, b) => a - b), 'its place is still by when it was made');
  assert.equal(follower.snooze(id), true);
  assert.equal(view('notification').snoozedUntil, state.now + SNOOZE_MS);
});

test('a run that failed keeps its card and the task’s own message until it is dismissed', async () => {
  const states = ['queued', 'failed'];
  const {follower, count, pending, tick, view, card} = setup({}, {task: async () => ({state: states.shift() ?? 'failed', message: 'The model connection was lost.'})});
  follower.follow();
  await settle();
  const taskId = view('calendar').id;
  await follower.confirm(card(taskId), 'once');
  await settle();
  assert.equal(view('calendar').phase, 'queued');
  await tick();
  assert.deepEqual([view('calendar').phase, view('calendar').reason.message], ['failed', 'The model connection was lost.']);
  // A failed run is not read again, and no longer keeps the fast pace.
  assert.equal(pending()[0].ms, OPEN_POLL_MS);
  await tick();
  assert.equal(count('confirm'), 1);
  follower.dismiss(taskId);
  assert.equal(view('calendar'), undefined);
  // Dismissing only removes a failed card; an open proposal is answered, never just hidden.
  follower.dismiss(view('notification').id);
  assert.equal(view('notification').phase, 'open');
});

test('a job whose record cannot be read is not claimed to be running', async () => {
  const {follower, tick, view} = setup({}, {task: () => Promise.reject(new Error('TASK_UNAVAILABLE'))});
  follower.follow();
  await settle();
  await follower.confirm(view('calendar'), 'once');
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
  assert.equal(count('waiting'), 3);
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
  const {follower, bus, board, tick} = setup({}, {waiting: () => fail ? Promise.resolve(eventFailure('UNAVAILABLE')) : bus.repository.waiting()});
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
  assert.deepEqual([count('waiting'), count('log')], [0, 0]);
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
  for (const proposal of (await bus.repository.waiting()).value.proposals) await bus.repository.decline(proposal.taskId);
  follower.follow();
  await settle();
  assert.deepEqual([board().views.length, count('waiting'), pending()[0].ms], [0, 0, QUIET_POLL_MS]);
  // A proposal that becomes due is picked up by the next read.
  const [binding] = (await bus.repository.bindings()).value.filter(item => item.source === 'calendar');
  bus.propose(binding.id, ['evt_9']);
  await tick();
  assert.deepEqual([board().views.length, count('waiting'), pending()[0].ms], [1, 1, OPEN_POLL_MS]);
});

const schedule = {threadId: FIXTURE_TASK_THREAD, cron: {expr: '30 11 * * 1-5', timeZone: 'Asia/Shanghai'}, label: 'Lunch', instructions: 'Find lunch nearby.',
  requestedScope: {capabilities: ['background_apps', 'web_lookup'], packages: ['com.example.food']}};
const signIn = {code: 'EVENT_NEEDS_SIGN_IN', detail: 'Example Food', message: 'This scheduled task needs you to sign in first. Example Food'};
const noPermission = {code: 'EVENT_NEEDS_PERMISSION', detail: 'Example Food', message: 'This scheduled task is not allowed to do what it needs. Example Food'};
const bindingOf = async (bus, id) => (await bus.repository.bindings()).value.find(item => item.id === id);

test('a schedule an agent just made asks at once, before any run is due, and allowing it starts nothing', async () => {
  const {follower, bus, state, count, pending, view} = setup({preset: 'empty'});
  follower.follow();
  await settle();
  assert.equal(pending()[0].ms, IDLE_POLL_MS);
  // While the conversation works it is looked for closely; the moment its turn ends, at once.
  follower.attend(true);
  await settle();
  assert.equal(pending()[0].ms, OPEN_POLL_MS);
  const id = bus.schedule(schedule);
  follower.attend(false);
  await settle();
  const card = view('cron');
  assert.deepEqual([card.id, card.kind, card.phase, card.threadId, card.events], [`${id}@1`, 'grant', 'open', FIXTURE_TASK_THREAD, []]);
  assert.deepEqual(card.binding.requestedScope, schedule.requestedScope);
  assert.equal(await follower.confirm(card, 'always'), true);
  await settle();
  assert.equal(view('cron'), undefined);
  assert.equal((await bindingOf(bus, id)).authorization, 'preauthorized');
  assert.equal(count('confirm'), 0);
  assert.ok(state.calls.includes('authorize'));
});

test('“Not now” leaves the schedule asking before each run, and is not asked again', async () => {
  const {follower, bus, view} = setup({preset: 'empty'});
  const id = bus.schedule(schedule);
  follower.follow();
  await settle();
  assert.equal(await follower.decline(view('cron')), true);
  await settle();
  assert.equal(view('cron'), undefined);
  const binding = await bindingOf(bus, id);
  assert.deepEqual([binding.authorization, binding.enabled, binding.revision], ['proposal', true, 1]);
});

test('a yes covers the run or the schedule the card showed, and no other', async () => {
  const {follower, bus, board, card} = setup({preset: 'empty'});
  const lunch = bus.schedule(schedule), dinner = bus.schedule({...schedule, label: 'Dinner'});
  const lunchRun = bus.propose(lunch, []), dinnerRun = bus.propose(dinner, []);
  follower.follow();
  await settle();
  // Once: the run is queued and its schedule still asks next time.
  assert.equal(await follower.confirm(card(lunchRun), 'once'), true);
  await settle();
  assert.equal((await bindingOf(bus, lunch)).authorization, 'proposal');
  // Always: this schedule runs by itself from now on; the other one keeps its own answer.
  assert.equal(await follower.confirm(card(dinnerRun), 'always'), true);
  await settle();
  assert.deepEqual([(await bindingOf(bus, lunch)).authorization, (await bindingOf(bus, dinner)).authorization], ['proposal', 'preauthorized']);
  assert.deepEqual(board().views.map(item => item.id).sort(), [lunchRun, dinnerRun].sort());
});

test('a schedule that changed after its card was drawn is not allowed by that card', async () => {
  const {follower, bus, view} = setup({preset: 'empty'});
  const id = bus.schedule(schedule);
  follower.follow();
  await settle();
  const shown = view('cron');
  await bus.repository.save({id, expectedRevision: 1, instructions: 'Something else.'});
  assert.equal(await follower.confirm(shown, 'always'), false);
  await settle();
  assert.equal((await bindingOf(bus, id)).authorization, 'proposal');
  assert.equal(view('cron'), undefined);
});

test('a refresh reads at once while the conversation stays at work', async () => {
  const {follower, bus, count, pending, view} = setup({preset: 'empty'});
  follower.attend(true);
  follower.follow();
  await settle();
  bus.schedule(schedule);
  follower.attend(true);
  await settle();
  assert.equal(view('cron'), undefined, 'still at work is no news');
  follower.refresh();
  await settle();
  assert.equal(view('cron').kind, 'grant');
  assert.deepEqual([count('status'), pending().length, pending()[0].ms], [2, 1, OPEN_POLL_MS]);
  follower.stop();
  follower.refresh();
  await settle();
  assert.equal(count('status'), 2, 'nothing is read off screen');
});

test('a due run is the one question of its schedule, and “Not now” answers both', async () => {
  const {follower, bus, board, card} = setup({preset: 'empty'});
  const id = bus.schedule(schedule);
  follower.follow();
  await settle();
  assert.deepEqual(board().views.map(item => item.kind), ['grant']);
  const run = bus.propose(id, []);
  follower.refresh();
  await settle();
  assert.deepEqual(board().views.map(item => [item.id, item.kind]), [[run, 'wake']]);
  assert.equal(await follower.decline(card(run)), true);
  await settle();
  assert.deepEqual(board().views, []);
  assert.equal((await bindingOf(bus, id)).authorization, 'proposal');
});

test('a run that needs the user keeps its card, with the reason, until it is answered', async () => {
  const {follower, bus, count, tick, view, card} = setup({preset: 'empty'}, {task: async () => ({state: 'needs_user', message: signIn.message, messageCode: signIn.code, messageDetail: signIn.detail})});
  const id = bus.schedule(schedule);
  await bus.repository.authorize({id, revision: 1, decision: 0}, 'proposal');
  const run = bus.propose(id, []);
  follower.follow();
  await settle();
  await follower.confirm(card(run), 'once');
  await settle();
  await tick();
  assert.deepEqual([view('cron').id, view('cron').phase, view('cron').reason], [run, 'blocked', signIn]);
  // A run nobody watched from here is reported the same way, from the bus.
  const other = setup({preset: 'empty'});
  const plan = other.bus.schedule(schedule);
  await other.bus.repository.authorize({id: plan, revision: 1, decision: 0}, 'proposal');
  const stopped = other.bus.block(plan, noPermission);
  other.follower.follow();
  await settle();
  assert.deepEqual([other.view('cron').id, other.view('cron').phase, other.view('cron').reason], [stopped, 'blocked', noPermission]);
  // It can be allowed again from the card, which answers it.
  assert.equal(await other.follower.confirm(other.card(stopped), 'always'), true);
  await settle();
  assert.equal(other.view('cron'), undefined);
  assert.equal((await bindingOf(other.bus, plan)).authorization, 'preauthorized');
  // Or only acknowledged, on the bus too, so no other page shows it again.
  const again = other.bus.block(plan, signIn);
  await other.tick();
  other.follower.dismiss(again);
  await settle();
  assert.equal(other.view('cron'), undefined);
  assert.equal((await other.bus.repository.waiting()).value.blocked.length, 0);
  assert.equal(other.count('acknowledge'), 1);
  assert.equal(count('acknowledge'), 0);
});

const needsUser = {state: 'needs_user', message: signIn.message, messageCode: signIn.code, messageDetail: signIn.detail};

test('a run that ended is forgotten once its schedule asks again, and does not come back with the answer', async () => {
  for (const [end, put] of [['failed', false], ['needs_user', false], ['failed', true], ['needs_user', true]]) {
    const {follower, bus, board, tick, card} = setup({preset: 'empty'}, {task: async () => end === 'failed' ? {state: 'failed', message: 'Lost.'} : needsUser});
    const id = bus.schedule(schedule), first = bus.propose(id, []);
    follower.follow();
    await settle();
    await follower.confirm(card(first), 'once');
    await settle();
    await tick();
    assert.deepEqual(board().views.map(item => item.id), [first], `${end}: the run says why it ended`);
    const next = bus.propose(id, []);
    // Put off on the bus it shows nothing, and is still the newer run.
    if (put) bus.hold(next);
    await tick();
    assert.deepEqual(board().views.map(item => item.id), put ? [] : [next], `${end}, put off ${put}: one card for one schedule`);
    if (!put) assert.equal(await follower.decline(card(next)), true);
    await settle();
    await tick();
    assert.deepEqual(board().views, [], `${end}, put off ${put}: the old card stays gone`);
  }
});

test('while a run works, the next question of its schedule is the one card; the run is still followed', async () => {
  const states = ['running', 'running', 'failed'];
  const {follower, bus, board, tick, card} = setup({preset: 'empty'}, {task: async () => ({state: states.shift() ?? 'failed', message: 'Lost.'})});
  const id = bus.schedule(schedule), first = bus.propose(id, []);
  follower.follow();
  await settle();
  await follower.confirm(card(first), 'once');
  await settle();
  assert.deepEqual(board().views.map(item => [item.id, item.phase]), [[first, 'running']]);
  const next = bus.propose(id, []);
  await tick();
  assert.deepEqual(board().views.map(item => item.id), [next]);
  await tick();
  assert.equal(await follower.decline(card(next)), true);
  await settle();
  assert.deepEqual(board().views, [], 'a run that failed behind a newer question is not news after it');
});

test('a choice on its way holds for the schedule, whichever of its cards is on screen', async () => {
  let release;
  const held = new Promise(resolve => { release = resolve; });
  const {follower, bus, count, tick, view, card} = setup({preset: 'empty'}, {authorize: async () => { await held; return eventFailure('UNAVAILABLE'); }});
  const id = bus.schedule(schedule);
  follower.follow();
  await settle();
  const answer = follower.confirm(view('cron'), 'always');
  const run = bus.propose(id, []);
  await tick();
  assert.deepEqual([view('cron').id, view('cron').phase], [run, 'confirming']);
  assert.equal(await follower.confirm(card(run), 'once'), false, 'not a second answer to the same question');
  release();
  assert.equal(await answer, false);
  await settle();
  assert.deepEqual([view('cron').id, view('cron').phase, view('cron').refused, count('confirm')], [run, 'open', 'confirm', 0]);
});

test('a card answered elsewhere cannot answer again', async () => {
  for (const kind of ['confirm', 'decline']) {
    const {follower, bus, view} = setup({preset: 'empty'});
    const id = bus.schedule(schedule);
    follower.follow();
    await settle();
    const card = view('cron');
    await bus.repository.decline(bus.propose(id, []));
    assert.equal(await (kind === 'confirm' ? follower.confirm(card, 'always') : follower.decline(card)), false);
    await settle();
    const binding = await bindingOf(bus, id);
    assert.deepEqual([binding.authorization, binding.revision, binding.decision, view('cron')], ['proposal', 1, 1, undefined]);
  }
});

test('an answer belongs to the card it was given on, also while a refresh is already ahead of the screen', async () => {
  for (const change of ['blocked', 'revision', 'decision', 'grant']) {
    let ahead = null, release;
    const held = new Promise(resolve => { release = resolve; });
    const {follower, bus, state, tick, count, view} = setup({preset: 'empty'}, {
      waiting: () => ahead ? Promise.resolve({ok: true, value: ahead}) : bus.repository.waiting(),
      log: async () => { await held; return {ok: true, value: []}; },
    });
    const id = bus.schedule(schedule), run = change === 'grant' ? '' : bus.propose(id, []);
    follower.follow();
    await settle();
    const shown = view('cron'), {value} = await bus.repository.waiting();
    const [proposal] = value.proposals, newer = {...shown.binding, ...(change === 'revision' ? {revision: 2} : change === 'decision' ? {decision: 1} : {})};
    const wake = {...(proposal ?? {taskId: '1796376609999', bindingId: id, threadId: shown.threadId, createdAt: FIXTURE_NOW}), binding: newer, eventIds: ['evt_unread']};
    ahead = {proposals: change === 'blocked' ? [] : [wake], held: [], grants: [], blocked: change === 'blocked' ? [{...wake, reason: signIn}] : []};
    // The read has its answer and still waits for the events: the screen shows the card from before.
    await tick();
    assert.equal(view('cron'), shown, change);
    assert.equal(shown.id, run || `${id}@1`);
    for (const reach of ['once', 'always']) assert.equal(await follower.confirm(shown, reach), false, `${change}: ${reach}`);
    assert.equal(await follower.decline(shown), false, change);
    const sent = () => state.calls.filter(call => ['authorize', 'confirm', 'decline'].includes(call));
    assert.deepEqual(sent(), [], `${change}: nothing is sent for a question that is gone`);
    release();
    await settle();
    assert.equal(view('cron').phase, change === 'blocked' ? 'blocked' : 'open');
    assert.equal(await follower.confirm(shown, 'once'), false, `${change}: nor once the new card is there`);
    assert.deepEqual(sent(), []);
    // The card that is on screen now takes its own answer.
    if (change === 'blocked') {
      assert.equal(await follower.confirm(view('cron'), 'always'), true);
      assert.deepEqual([count('authorize'), count('confirm')], [1, 0]);
    }
  }
});
