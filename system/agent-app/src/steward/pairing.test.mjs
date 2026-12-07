import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {BridgeClient, BridgeError} from './client.ts';
import {parseInfo} from './contract.ts';
import {discoveryCode, isRejectedPairingCode, watchPairingDiscovery} from './pairing.ts';

const loopback = 'http://127.0.0.1:47928';
const ready = parseInfo({computerId: 'macbook', pairingActive: true, lanUrls: []});
const onboarding = readFileSync(new URL('./Onboarding.tsx', import.meta.url), 'utf8');

test('discovery only opens pairing automatically after the setup prompt has been copied', () => {
  assert.equal(discoveryCode(ready, '', new Set(), []), '');
  assert.equal(discoveryCode(ready, '012345', new Set(), []), '012345');
  assert.equal(discoveryCode({...ready, pairingActive: false}, '012345', new Set(), []), undefined);
  assert.equal(discoveryCode(ready, '012345', new Set(), [ready]), undefined);
  assert.match(onboarding, /discoveryCode\(info, copied \? code : '', dismissed, computers\)/);
  assert.match(onboarding, /if \(info && pairingCode\) \{\s*onFound\(DEFAULT_BRIDGE_URL, info, pairingCode\)/);
  assert.match(onboarding, /onPress=\{\(\) => onFound\(DEFAULT_BRIDGE_URL, ready, ''\)\}/);
});

test('returning to Connect skips the dismissed environment even after another copy', () => {
  const dismissed = new Set([ready.computerId]);
  assert.equal(discoveryCode(ready, '', dismissed, []), undefined);
  assert.equal(discoveryCode(ready, '654321', dismissed, []), undefined);
  assert.equal(discoveryCode({...ready, computerId: 'other'}, '654321', dismissed, []), '654321');
  assert.match(onboarding, /<ConnectStep dismissed=\{dismissed\}/);
  assert.match(onboarding, /setDismissed\(current => new Set\(\[\.\.\.current, step\.info\.computerId\]\)\);\s*setStep\(\{kind: 'connect'\}\)/);
});

test('a rejected code can be replaced and editing stays available after entering six digits', async () => {
  const bridge = new BridgeClient(loopback, null, async () => ({
    ok: false, status: 401, text: async () => '{"error":"The pairing code is invalid or has expired."}',
  }));
  await assert.rejects(bridge.pair('012345', 'Pixel'), isRejectedPairingCode);
  assert.equal(isRejectedPairingCode(new BridgeError('Unavailable', 'TIMEOUT')), false);
  assert.match(onboarding, /const \[editing, setEditing\] = useState\(initialCode\.length !== 6\)/);
  assert.match(onboarding, /\{editing \? <TextInput value=\{code\} onChangeText=\{value => \{ setCode\(value\.replace\(\/\\D\/g, ''\)\.slice\(0, 6\)\)/);
  assert.match(onboarding, /<Pressable onPress=\{\(\) => setEditing\(true\)\}[^>]*>[\s\S]+?>Edit code<\/Text>/);
  assert.match(onboarding, /if \(isRejectedPairingCode\(e\)\) \{\s*setCode\(''\);\s*setEditing\(true\);/);
});

test('a setup probe that never answers exits at 15 seconds and a late response cannot open pairing', async t => {
  t.mock.timers.enable({apis: ['setTimeout']});
  let resolve;
  const actions = [];
  watchPairingDiscovery(() => new Promise(r => { resolve = r; }),
    () => { actions.push('pair'); return true; }, () => actions.push('manual'));
  t.mock.timers.tick(15_000);
  resolve(ready);
  await new Promise(r => setImmediate(r));
  assert.deepEqual(actions, ['manual']);
  assert.match(onboarding, /copied \? \(\) => \{ setCopiedCode\(''\); setManual\(true\); \}/);
  assert.match(onboarding, /title="Pair with a QR code"/);
});
