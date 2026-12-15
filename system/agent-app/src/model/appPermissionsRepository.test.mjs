import test from 'node:test';
import assert from 'node:assert/strict';
import {unavailablePermissionsRepository} from './appPermissions.ts';
import {createNativeAppPermissionsRepository} from './appPermissionsRepository.ts';

const validSnapshot = {revision: 1, mode: 'deny', allowRootInYolo: false, apps: [], recentEvents: []};

function recordingGateway(response = validSnapshot) {
  const calls = [];
  const call = async (action, params) => {
    // The native module receives JSON; serialize to catch undefined keys that JSON would drop silently.
    calls.push([action, JSON.parse(JSON.stringify(params)), Object.keys(params)]);
    return typeof response === 'function' ? response(action, params) : response;
  };
  return {calls, call};
}

class GatewayError extends Error {
  constructor(message, code) { super(message); this.code = code; }
}

test('requests are serialized exactly as the gateway contract, with optional keys omitted', async () => {
  const {calls, call} = recordingGateway();
  const repository = createNativeAppPermissionsRepository(call);
  await repository.read();
  await repository.read('   ');
  await repository.read('  habit ');
  await repository.read('x'.repeat(500));
  await repository.setMode('auto');
  await repository.setMode('yolo', true);
  await repository.setMode('manual', false);
  await repository.setScope('com.user.habittracker', 'memory.read', true);
  await repository.reset('com.user.habittracker');
  assert.deepEqual(calls.map(([action, params]) => [action, params]), [
    ['readAppPermissions', {}],
    ['readAppPermissions', {}],
    ['readAppPermissions', {query: 'habit'}],
    ['readAppPermissions', {query: 'x'.repeat(200)}],
    ['setAppPermissionMode', {mode: 'auto'}],
    ['setAppPermissionMode', {mode: 'yolo', allowRootInYolo: true}],
    ['setAppPermissionMode', {mode: 'manual', allowRootInYolo: false}],
    ['setAppPermissionScope', {packageName: 'com.user.habittracker', scope: 'memory.read', allowed: true}],
    ['resetAppPermission', {packageName: 'com.user.habittracker'}],
  ]);
  assert.deepEqual(calls[4][2], ['mode'], 'no undefined allowRootInYolo key reaches the gateway allowlist');
});

test('invalid arguments are rejected before reaching the gateway', async () => {
  const {calls, call} = recordingGateway();
  const repository = createNativeAppPermissionsRepository(call);
  const results = [
    await repository.setMode('open'),
    await repository.setMode('manual', true),
    await repository.setMode('yolo', 'true'),
    await repository.setScope('bad package!', 'memory.read', true),
    await repository.setScope('com.a', 'memory.delete', true),
    await repository.setScope('com.a', 'memory.read', 'yes'),
    await repository.reset(''),
  ];
  assert.deepEqual(results.map(result => result.code), Array(7).fill('INVALID_ARGUMENT'));
  assert.equal(calls.length, 0);
});

test('responses are validated and gateway failures keep stable codes and messages', async () => {
  const invalid = createNativeAppPermissionsRepository(recordingGateway({...validSnapshot, mode: 'everything'}).call);
  assert.equal((await invalid.read()).code, 'INVALID_RESPONSE');

  const thrown = (error) => createNativeAppPermissionsRepository(async () => { throw error; });
  assert.deepEqual(await thrown(new GatewayError('UNSUPPORTED_ACTION', 'UNSUPPORTED_ACTION')).read(),
    {ok: false, code: 'UNSUPPORTED', message: 'UNSUPPORTED_ACTION'});
  assert.equal((await thrown(new GatewayError('Taku device controls require the installed Android app', 'NATIVE_UNAVAILABLE')).read()).code, 'UNAVAILABLE');
  assert.equal((await thrown(new GatewayError('PERMISSION_DENIED', 'PERMISSION_DENIED')).setScope('com.a', 'taku.root', true)).code, 'PERMISSION_DENIED');
  assert.deepEqual(await thrown(new Error('socket closed')).reset('com.a'), {ok: false, code: 'UNAVAILABLE', message: 'socket closed'});
  assert.equal((await thrown('plain failure').read()).message, 'plain failure');

  assert.equal((await unavailablePermissionsRepository.read()).code, 'UNAVAILABLE');
  assert.equal((await unavailablePermissionsRepository.setScope('com.a', 'memory.read', true)).code, 'UNAVAILABLE');
});
