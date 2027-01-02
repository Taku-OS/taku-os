import test from 'node:test';
import assert from 'node:assert/strict';
import {createNativeEventsRepository, unavailableEventsRepository} from './proactiveEventsRepository.ts';
import {FIXTURE_MAIN_THREAD, FIXTURE_TASK_THREAD} from './proactiveEventsFixture.ts';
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
  await repository.waiting();
  await repository.log(50, false);
  await repository.log(9999, true);
  await repository.save({id: 'bnd_1', expectedRevision: 2, enabled: false, label: undefined});
  await repository.save({id: 'bnd_1', doNotDisturb: null});
  await repository.save({threadId: FIXTURE_MAIN_THREAD, cron: {expr: '0 8 * * 1-5'}, instructions: 'Plan my day.'});
  await repository.authorize({id: 'bnd_3', revision: 4, decision: 0}, 'proposal');
  await repository.authorize({id: 'bnd_3', revision: 4, decision: 2}, 'preauthorized', 'ask');
  await repository.remove('bnd_5');
  await repository.confirm('1796376601000', 2, false);
  await repository.confirm('1796376601000', 2, true);
  await repository.decline('1796376601001');
  await repository.acknowledge('1796376601002');
  assert.deepEqual(calls, [
    ['status', '{}'], ['list', '{}'], ['list', `{"threadId":"${FIXTURE_TASK_THREAD}"}`], ['proposals', '{}'],
    ['log', '{"limit":50}'], ['log', '{"limit":200,"payloads":true}'],
    ['set', '{"id":"bnd_1","expectedRevision":2,"enabled":false}'],
    // Quiet hours off is an explicit null: the only thing the bus removes a window for.
    ['set', '{"id":"bnd_1","doNotDisturb":null}'],
    ['set', `{"threadId":"${FIXTURE_MAIN_THREAD}","cron":{"expr":"0 8 * * 1-5"},"instructions":"Plan my day."}`],
    ['authorize', '{"id":"bnd_3","authorization":"proposal","expectedRevision":4,"expectedDecision":0}'],
    ['authorize', '{"id":"bnd_3","authorization":"preauthorized","permissionMode":"ask","expectedRevision":4,"expectedDecision":2}'],
    ['delete', '{"id":"bnd_5"}'],
    ['confirm', '{"taskId":"1796376601000","expectedRevision":2}'], ['confirm', '{"taskId":"1796376601000","expectedRevision":2,"always":true}'],
    ['decline', '{"taskId":"1796376601001"}'], ['acknowledge', '{"taskId":"1796376601002"}'],
  ]);
});

test('what can be checked on the device is refused before it crosses IPC', async () => {
  const {calls, repository} = gateway();
  for (const result of [
    await repository.bindings('thread'), await repository.save({id: '../bnd_1', enabled: false}), await repository.save({threadId: FIXTURE_MAIN_THREAD}),
    await repository.remove('1'), await repository.authorize({id: '', revision: 1, decision: 0}, 'proposal'), await repository.confirm('../task', 1, false), await repository.confirm('1', 0, true), await repository.decline(''), await repository.acknowledge(''),
  ]) assert.deepEqual([result.ok, result.code], [false, 'INVALID_ARGUMENT']);
  // Switching a source on with no conversation to wake has its own explanation.
  assert.equal((await repository.save({source: 'calendar', matchKey: '*'})).code, 'NO_CONVERSATION');
  assert.deepEqual(calls, []);
});

test('answers are validated and gateway failures keep a code the screens explain', async () => {
  const valid = gateway({list: busAnswers.list, proposals: busAnswers.proposals, set: busAnswers.saved});
  assert.equal((await valid.repository.bindings()).value.length, 7);
  assert.equal((await valid.repository.waiting()).value.proposals.length, 4);
  assert.equal((await valid.repository.save({id: 'bnd_1', enabled: true})).value.id, 'bnd_1');
  const broken = gateway({list: {bindings: [{id: 'bnd_1'}]}, status: {schema: 'other'}, confirm: {state: 'queued'}, set: {}});
  for (const result of [await broken.repository.bindings(), await broken.repository.status(), await broken.repository.confirm('1', 1, false), await broken.repository.save({id: 'bnd_1'})])
    assert.deepEqual([result.ok, result.code], [false, 'INVALID_RESPONSE']);
  const failing = gateway({list: failure('UNSUPPORTED_ACTION'), set: failure('EVENT_BINDING_STALE_REVISION'), confirm: failure('EVENT_PROPOSAL_NOT_OPEN'),
    status: failure('USER_LOCKED'), authorize: failure('UI_CONFIRMATION_REQUIRED'), log: new Error('socket closed'), delete: failure('EVENT_BINDING_NOT_FOUND')});
  assert.equal((await failing.repository.bindings()).code, 'UNSUPPORTED');
  assert.equal((await failing.repository.save({id: 'bnd_1', enabled: true})).code, 'STALE');
  assert.equal((await failing.repository.confirm('1', 1, false)).code, 'CLOSED');
  assert.equal((await failing.repository.status()).code, 'LOCKED');
  assert.equal((await failing.repository.authorize({id: 'bnd_3', revision: 1, decision: 0}, 'preauthorized')).code, 'PERMISSION_DENIED');
  assert.equal((await failing.repository.log(10, false)).code, 'UNAVAILABLE');
  assert.equal((await failing.repository.remove('bnd_1')).code, 'NOT_FOUND');
  assert.equal((await unavailableEventsRepository.bindings()).code, 'UNAVAILABLE');
});
