import test from 'node:test';
import assert from 'node:assert/strict';
import {createNativePluginRepository, registryInstalledNames} from './nativeRepository.ts';

const record = {
  id: 'org.example.settings', enabled: true, state: 'started', generation: 'generation-1',
  manifest: {name: 'Settings example', version: '1.0.0', capabilities: ['settings'], permissions: [], skills: []},
  registrations: {tools: [{name: 'hello'}], skills: ['skills/example/SKILL.md']},
};

test('manager records map into the marketplace contract', async () => {
  const seen = [];
  const repository = createNativePluginRepository(async (action, params) => {
    seen.push([action, params]);
    if (params.operation === 'list') return {ok: true, result: [record]};
    if (params.operation === 'show') return {ok: true, result: record};
    return {ok: true, result: {}};
  });
  const installed = await repository.listInstalled();
  assert.deepEqual(installed.value.map(item => [item.id, item.name, item.installed, item.enabled]), [
    ['org.example.settings', 'Settings example', true, true],
  ]);
  const details = await repository.getDetails(record.id);
  assert.deepEqual(details.value.tools, ['hello']);
  assert.deepEqual(details.value.skills, ['skills/example/SKILL.md']);
  assert.equal(details.value.fingerprint, 'generation-1');
  assert.equal((await repository.enable(record.id)).ok, true);
  assert.deepEqual(seen.map(([, params]) => params.operation), ['list', 'show', 'enable']);
});

const listing = {
  source: {id: 'community', name: 'Taku-OS/taku-os-plugins', url: 'https://github.com/Taku-OS/taku-os-plugins'},
  revision: 'abc123', stale: false,
  plugins: [
    {name: 'taku-hello-world', version: '1.0.1', description: 'Greets', author: 'Taku OS', capabilities: ['return a local greeting'], permissions: [],
      index: 'index/taku-hello-world/1.0.1.json', sha256: 'f'.repeat(64)},
    {name: 'Not.A.Name', version: '1.0.0'},
  ],
};

test('the community repository listing becomes catalog entries with details, never installed', async () => {
  const seen = [];
  const repository = createNativePluginRepository(async (_action, params) => {
    seen.push(params);
    if (params.operation === 'market') return {ok: true, result: listing};
    return {ok: false, error: {code: 'NOT_FOUND', message: 'unknown'}};
  });
  const catalog = await repository.listCatalog();
  assert.deepEqual(catalog.value.items.map(item => [item.id, item.installed, item.trust, item.category, item.author]), [
    ['taku-hello-world', false, 'community', 'community', 'Taku OS'],
  ]);
  assert.equal(catalog.value.offline, false);
  const details = await repository.getDetails('taku-hello-world');
  assert.equal(details.value.sourceUrl, 'https://github.com/Taku-OS/taku-os-plugins/blob/abc123/index/taku-hello-world/1.0.1.json');
  assert.deepEqual(details.value.capabilities, ['return a local greeting']);
  assert.equal((await repository.install('taku-hello-world')).code, 'UNAVAILABLE');
  assert.deepEqual(seen.map(params => params.operation), ['market']);
  assert.equal((await repository.getDetails('missing-plugin')).code, 'NOT_FOUND');
});

test('a community entry is Installed when the Codex plugin registry has it, unknown when that read fails', async () => {
  const market = async (_action, params) => params.operation === 'market' ? {ok: true, result: listing} : {ok: false, error: {code: 'NOT_FOUND'}};
  const registry = {marketplaces: [{name: 'taku-creator-local', plugins: [
    {id: 'taku-hello-world@taku-creator-local', installed: true}, {id: 'other@taku-creator-local', installed: false}]}]};
  assert.deepEqual([...registryInstalledNames(registry)], ['taku-hello-world']);
  const installed = createNativePluginRepository(market, async () => registry);
  assert.equal((await installed.listCatalog()).value.items[0].registryInstalled, true);
  const missing = createNativePluginRepository(market, async () => ({marketplaces: []}));
  assert.equal((await missing.listCatalog()).value.items[0].registryInstalled, false);
  const unread = createNativePluginRepository(market, async () => { throw new Error('busy'); });
  const catalog = await unread.listCatalog();
  assert.equal(catalog.ok, true, 'the listing does not depend on the registry');
  assert.equal(catalog.value.items[0].registryInstalled, undefined, 'nothing is claimed');
});

test('an unreachable repository keeps its error code; a stale listing reads as offline', async () => {
  const down = createNativePluginRepository(async () => ({ok: false, error: {code: 'OFFLINE', message: 'network down'}}));
  assert.equal((await down.listCatalog()).code, 'OFFLINE');
  const stale = createNativePluginRepository(async () => ({ok: true, result: {...listing, stale: true}}));
  assert.equal((await stale.listCatalog()).value.offline, true);
});

test('manager errors and unavailable transport preserve stable error codes', async () => {
  const repository = createNativePluginRepository(async (_action, params) => {
    if (params.operation === 'list') return {ok: false, error: {code: 'USAGE', message: 'bad operation'}};
    throw new Error('host offline');
  });
  assert.deepEqual(await repository.listInstalled(), {ok: false, code: 'INVALID_ARGUMENT', message: 'bad operation'});
  assert.equal((await repository.enable('x')).code, 'UNAVAILABLE');
  assert.equal((await repository.importLocal()).code, 'UNAVAILABLE');
});
