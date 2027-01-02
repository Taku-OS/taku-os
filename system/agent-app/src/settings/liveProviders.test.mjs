import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import test from 'node:test';
import {hasSettingsText, settingsTextFor} from '../i18n/settings.ts';
import {liveAccountPage, liveProblem, selectedLiveProfile} from './liveProviders.ts';

const contract = readFileSync(new URL('../../../audio-engine/contract/org/agentos/audio/AudioContract.kt', import.meta.url), 'utf8');
const ids = Object.fromEntries([...contract.matchAll(/const val (LIVE_\w+) = "([^"]+)"/g)].map(([, name, id]) => [name, id]));
/** `[profileId, account]` of every Live model Taku Audio registers. */
const registered = [...contract.matchAll(/^ +LiveProfile\((LIVE_\w+), "[^"]*", "[^"]*", "(\w+)"/gm)].map(([, name, account]) => [ids[name], account]);
const live = {profiles: registered.map(([profileId, account]) => ({profileId, account, configured: false}))};

test('Settings names every registered Live model and what it needs', () => {
  assert.equal(registered.length, 6);
  for (const [id] of registered) for (const key of [`live.${id}`, `live.${id}.note`]) assert.ok(hasSettingsText(key), key);
  const missing = registered.map(([profileId, account]) => [account, liveProblem({profileId, account, configured: false})]);
  assert.deepEqual(Object.fromEntries(missing), {chatgpt: 'liveSignInMissing', qwen: 'liveKeyMissing', moss: 'liveKeyMissing', gemini: 'liveKeyMissing',
    fal: 'liveKeyMissing', local: 'liveServerMissing'});
  for (const [profileId, account] of registered) assert.equal(liveProblem({profileId, account, configured: true}), null);
});

test('a saved model this version does not know is reported, not taken for Grok or the first one', () => {
  for (const profileId of ['future-live', '']) {
    const selected = selectedLiveProfile({...live, profileId});
    assert.equal(selected, null);
    assert.equal(liveProblem(selected), 'liveUnsupported');
  }
  for (const [profileId] of registered) assert.equal(selectedLiveProfile({...live, profileId}).profileId, profileId);
});

test('each model leads to its own login, key or server', () => {
  const page = account => liveAccountPage({profileId: 'x', account, configured: false});
  assert.deepEqual(page('chatgpt'), {name: 'runtime', params: {id: 'codex'}});
  for (const account of ['qwen', 'moss', 'gemini', 'fal', 'local']) assert.deepEqual(page(account), {name: 'account', params: {from: 'voice', key: account}});
});

test('Skydive says that its interface is unofficial and leaves the main assistant alone', () => {
  assert.match(settingsTextFor('en')('live.skydive.notice'), /unofficial.*main assistant/s);
  assert.match(settingsTextFor('zh')('live.skydive.notice'), /非官方.*主助手/s);
});
