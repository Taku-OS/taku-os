import test from 'node:test';
import assert from 'node:assert/strict';
import {createNativeEventsRepository, unavailableEventsRepository} from './proactiveEventsRepository.ts';
import {createFixtureEventBus, FIXTURE_MAIN_THREAD, FIXTURE_NOW, FIXTURE_TASK_THREAD} from './proactiveEventsFixture.ts';
import {cadenceSpec, defaultBindingSpec, quietHoursSpecs, quietHoursState} from './proactiveEvents.ts';
import {busAnswers} from './proactiveEventsBusAnswers.mjs';

const copy = value => JSON.parse(JSON.stringify(value));
/** A gateway that records each call's exact body and answers from a table. */
function gateway(answers = {}) {
  const calls = [];
  const call = async (operation, args) => {
    calls.push([operation, JSON.stringify(args)]);
    const answer = answers[operation];
    if (answer instanceof Error) throw answer;
    return copy(answer ?? {});
  };
  return {calls, repository: createNativeEventsRepository(call)};
}
const failure = code => Object.assign(new Error(code), {code});

test('each request is serialized exactly as the bus accepts it: no extra keys, optional keys left out', async () => {
  const {calls, repository} = gateway({status: busAnswers.status, list: busAnswers.list, proposals: busAnswers.proposals, log: busAnswers.log,
    set: busAnswers.saved, authorize: busAnswers.saved, delete: busAnswers.deleted, confirm: busAnswers.confirm, decline: busAnswers.decline});
  await repository.status();
  await repository.bindings();
  await repository.bindings(FIXTURE_TASK_THREAD);
  await repository.proposals();
  await repository.log(50, false);
  await repository.log(9999, true);
  await repository.save({id: 'bnd_1', expectedRevision: 2, enabled: false, label: undefined});
  await repository.save({id: 'bnd_1', doNotDisturb: null});
  await repository.save({threadId: FIXTURE_MAIN_THREAD, cron: {expr: '0 8 * * 1-5'}, instructions: 'Plan my day.'});
  await repository.authorize('bnd_3', 'proposal');
  await repository.authorize('bnd_3', 'preauthorized', 'ask', 4);
  await repository.remove('bnd_5');
  await repository.confirm('1796376601000');
  await repository.confirm('1796376601000', 'readOnly');
  await repository.decline('1796376601001');
  assert.deepEqual(calls, [
    ['status', '{}'], ['list', '{}'], ['list', `{"threadId":"${FIXTURE_TASK_THREAD}"}`], ['proposals', '{}'],
    ['log', '{"limit":50}'], ['log', '{"limit":200,"payloads":true}'],
    ['set', '{"id":"bnd_1","expectedRevision":2,"enabled":false}'],
    // Quiet hours off is an explicit null: the only thing the bus removes a window for.
    ['set', '{"id":"bnd_1","doNotDisturb":null}'],
    ['set', `{"threadId":"${FIXTURE_MAIN_THREAD}","cron":{"expr":"0 8 * * 1-5"},"instructions":"Plan my day."}`],
    ['authorize', '{"id":"bnd_3","authorization":"proposal"}'],
    ['authorize', '{"id":"bnd_3","authorization":"preauthorized","permissionMode":"ask","expectedRevision":4}'],
    ['delete', '{"id":"bnd_5"}'],
    ['confirm', '{"taskId":"1796376601000"}'], ['confirm', '{"taskId":"1796376601000","permissionMode":"readOnly"}'],
    ['decline', '{"taskId":"1796376601001"}'],
  ]);
});

test('what can be checked on the device is refused before it crosses IPC', async () => {
  const {calls, repository} = gateway();
  for (const result of [
    await repository.bindings('thread'), await repository.save({id: '../bnd_1', enabled: false}), await repository.save({threadId: FIXTURE_MAIN_THREAD}),
    await repository.remove('1'), await repository.authorize('', 'proposal'), await repository.confirm('../task'), await repository.decline(''),
  ]) assert.deepEqual([result.ok, result.code], [false, 'INVALID_ARGUMENT']);
  // Switching a source on with no conversation to wake has its own explanation.
  assert.equal((await repository.save({source: 'calendar', matchKey: '*'})).code, 'NO_CONVERSATION');
  assert.deepEqual(calls, []);
});

test('answers are validated and gateway failures keep a code the screens explain', async () => {
  const valid = gateway({list: busAnswers.list, proposals: busAnswers.proposals, set: busAnswers.saved});
  assert.equal((await valid.repository.bindings()).value.length, 7);
  assert.equal((await valid.repository.proposals()).value.length, 4);
  assert.equal((await valid.repository.save({id: 'bnd_1', enabled: true})).value.id, 'bnd_1');
  const broken = gateway({list: {bindings: [{id: 'bnd_1'}]}, status: {schema: 'other'}, confirm: {state: 'queued'}, set: {}});
  for (const result of [await broken.repository.bindings(), await broken.repository.status(), await broken.repository.confirm('1'), await broken.repository.save({id: 'bnd_1'})])
    assert.deepEqual([result.ok, result.code], [false, 'INVALID_RESPONSE']);
  const failing = gateway({list: failure('UNSUPPORTED_ACTION'), set: failure('EVENT_BINDING_STALE_REVISION'), confirm: failure('EVENT_PROPOSAL_NOT_OPEN'),
    status: failure('USER_LOCKED'), log: new Error('socket closed'), delete: failure('EVENT_BINDING_NOT_FOUND')});
  assert.equal((await failing.repository.bindings()).code, 'UNSUPPORTED');
  assert.equal((await failing.repository.save({id: 'bnd_1', enabled: true})).code, 'STALE');
  assert.equal((await failing.repository.confirm('1')).code, 'CLOSED');
  assert.equal((await failing.repository.status()).code, 'LOCKED');
  assert.equal((await failing.repository.log(10, false)).code, 'UNAVAILABLE');
  assert.equal((await failing.repository.remove('bnd_1')).code, 'NOT_FOUND');
  assert.equal((await unavailableEventsRepository.bindings()).code, 'UNAVAILABLE');
});

test('on the sample bus the page’s own writes do what the bus’s rules say', async () => {
  const bus = createFixtureEventBus({now: () => FIXTURE_NOW});
  const {repository} = bus;
  const status = (await repository.status()).value;
  const before = (await repository.bindings()).value;
  assert.deepEqual(before.map(binding => [binding.source, binding.cadence, binding.authorization, binding.createdBy, binding.label]), [
    ['notification', 'batch', 'proposal', 'user', ''], ['calendar', 'immediate', 'proposal', 'user', ''], ['subagent', 'immediate', 'preauthorized', 'user', ''],
    ['memory_nudge', 'silent_buffer', 'proposal', 'user', ''], ['cron', 'immediate', 'preauthorized', 'user', 'Weekday plan'], ['thread', 'immediate', 'proposal', 'agent', 'Build results']]);
  assert.equal(quietHoursState(before).kind, 'uniform');

  // Switching a private source on creates one binding for TAKU's conversation that asks first and only reads.
  const arrival = (await repository.save(defaultBindingSpec('location_arrival', FIXTURE_MAIN_THREAD, status))).value;
  assert.deepEqual([arrival.threadId, arrival.matchKey, arrival.authorization, arrival.permissionMode, arrival.enabled, arrival.revision],
    [FIXTURE_MAIN_THREAD, '*', 'proposal', 'readOnly', true, 1]);

  // Pausing drops nothing but its pending deliveries; a stale revision is refused and the binding stays as it was.
  const paused = (await repository.save({id: arrival.id, expectedRevision: arrival.revision, enabled: false})).value;
  assert.deepEqual([paused.enabled, paused.revision], [false, 2]);
  assert.equal((await repository.save({id: arrival.id, expectedRevision: 1, enabled: true})).code, 'STALE');
  assert.equal((await repository.bindings()).value.find(binding => binding.id === arrival.id).enabled, false);

  // Silent and back to a digest: the bus cleared the digest's timers, so the page sends them again.
  const [notification] = before;
  const silent = (await repository.save(cadenceSpec(notification, 'silent_buffer'))).value;
  assert.deepEqual([silent.cadence, silent.batchWindowMs, silent.quietWindowMs], ['silent_buffer', 0, 0]);
  const digest = (await repository.save(cadenceSpec(silent, 'batch', {batchWindowMs: notification.batchWindowMs, quietWindowMs: notification.quietWindowMs}))).value;
  assert.deepEqual([digest.cadence, digest.batchWindowMs, digest.quietWindowMs], ['batch', 300000, 60000]);

  // Quiet hours for every subscription, then off: each binding is written against the revision that was read.
  let current = (await repository.bindings()).value;
  assert.equal(quietHoursState(current).kind, 'mixed');
  for (const spec of quietHoursSpecs(current, {start: '23:00', end: '06:30'})) assert.equal((await repository.save(spec)).ok, true);
  current = (await repository.bindings()).value;
  assert.deepEqual(quietHoursState(current), {kind: 'uniform', window: {start: '23:00', end: '06:30', timeZone: 'Asia/Shanghai'}, total: 7});
  for (const spec of quietHoursSpecs(current, null)) assert.equal((await repository.save(spec)).ok, true);
  assert.deepEqual(quietHoursState((await repository.bindings()).value), {kind: 'none', total: 7});
  assert.equal((await repository.save({id: notification.id, doNotDisturb: {start: '22:00', end: '22:00'}})).code, 'INVALID_QUIET_HOURS');

  // "Run by itself" and "Act after asking" are the bus's authorize; full permission does not exist.
  const auto = (await repository.authorize(notification.id, 'preauthorized', 'ask')).value;
  assert.deepEqual([auto.authorization, auto.permissionMode], ['preauthorized', 'ask']);
  assert.equal((await repository.authorize(notification.id, 'preauthorized', 'full')).code, 'INVALID_ARGUMENT');

  // A schedule, and a schedule the bus cannot run.
  const schedule = (await repository.save({threadId: FIXTURE_MAIN_THREAD, cron: {expr: '30 7 * * *'}, instructions: 'Read me the headlines.'})).value;
  assert.deepEqual([schedule.source, schedule.matchKey, schedule.cron.expr, schedule.cron.nextFireAt > FIXTURE_NOW], ['cron', schedule.id, '30 7 * * *', true]);
  assert.equal((await repository.save({threadId: FIXTURE_MAIN_THREAD, cron: {expr: '61 8 * * *'}})).code, 'INVALID_SCHEDULE');

  // Deleting removes the binding; a second delete says it is gone.
  assert.deepEqual((await repository.remove(arrival.id)).value, {deleted: arrival.id, droppedDeliveries: 0});
  assert.equal((await repository.remove(arrival.id)).code, 'NOT_FOUND');

  // A proposal is answered once.
  const [first, second] = (await repository.proposals()).value;
  assert.deepEqual((await repository.confirm(first.taskId)).value, {taskId: first.taskId, state: 'queued', permissionMode: 'readOnly'});
  assert.equal((await repository.confirm(first.taskId)).code, 'CLOSED');
  assert.deepEqual((await repository.decline(second.taskId)).value, {taskId: second.taskId, state: 'declined'});
  assert.equal((await repository.decline('404')).code, 'NOT_FOUND');
  assert.equal((await repository.proposals()).value.length, 1);
});
