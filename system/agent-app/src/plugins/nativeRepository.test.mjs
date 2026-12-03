import test from 'node:test';
import assert from 'node:assert/strict';
import {createNativePluginRepository} from './nativeRepository.ts';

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

test('manager errors and unavailable transport preserve stable error codes', async () => {
  const repository = createNativePluginRepository(async (_action, params) => {
    if (params.operation === 'list') return {ok: false, error: {code: 'USAGE', message: 'bad operation'}};
    throw new Error('host offline');
  });
  assert.deepEqual(await repository.listInstalled(), {ok: false, code: 'INVALID_ARGUMENT', message: 'bad operation'});
  assert.equal((await repository.enable('x')).code, 'UNAVAILABLE');
  assert.equal((await repository.importLocal()).code, 'UNAVAILABLE');
});

const listing = {
  featuredPluginIds: ['figma@openai-curated'],
  marketplaces: [
    {name: 'openai-curated', path: '/data/codex/plugins/marketplace.json', plugins: [
      {id: 'figma@openai-curated', name: 'figma', installed: true, enabled: true, localVersion: '1.2.0',
        interface: {displayName: 'Figma', shortDescription: 'Read and edit design', developerName: 'Figma', category: 'Design'}},
      {id: 'linear@openai-curated', name: 'linear', installed: false, enabled: false,
        interface: {displayName: 'Linear', shortDescription: 'Plan and build products', category: 'Productivity'}},
    ]},
    {name: 'taku-creator-local', path: null, plugins: [{id: 'draft@taku-creator-local', name: 'draft', installed: false}]},
  ],
};

function codexRepository(seen, answer = () => listing) {
  return createNativePluginRepository(async (action, params) => {
    seen.push([action, params]);
    if (action === 'pluginManager') return {ok: true, result: [record]};
    return params.operation === 'plugin/list' ? answer() : {mcpReloaded: true};
  });
}

test('the catalog is every Codex marketplace plugin, installed or not; the @ list stays God Mode', async () => {
  const seen = [];
  const repository = codexRepository(seen);
  const catalog = await repository.listCatalog();
  assert.deepEqual(catalog.value.items.map(item => [item.id, item.name, item.installed, item.enabled, item.recommended, item.category, item.description]), [
    ['figma@openai-curated', 'Figma', true, true, true, 'Design', 'Read and edit design'],
    ['linear@openai-curated', 'Linear', false, undefined, false, 'Productivity', 'Plan and build products'],
    ['draft@taku-creator-local', 'draft', false, undefined, false, '', ''],
  ]);
  assert.equal(catalog.value.items[0].author, 'Figma');
  assert.equal(catalog.value.items[1].author, 'openai-curated');
  assert.deepEqual((await repository.listInstalled()).value.map(item => item.id), ['org.example.settings']);
  assert.deepEqual(seen.map(([action, params]) => [action, params.operation]), [['manageAssistant', 'plugin/list'], ['pluginManager', 'list']]);
});

test('Codex plugins install from their marketplace path and change through plugin/* operations', async () => {
  const seen = [];
  const repository = codexRepository(seen);
  assert.equal((await repository.install('linear@openai-curated')).ok, true);
  assert.equal((await repository.disable('figma@openai-curated')).ok, true);
  assert.equal((await repository.enable('figma@openai-curated')).ok, true);
  assert.equal((await repository.remove('figma@openai-curated')).ok, true);
  assert.equal((await repository.reload('figma@openai-curated')).code, 'UNAVAILABLE');
  assert.equal((await repository.install('draft@taku-creator-local')).code, 'UNAVAILABLE');
  assert.equal((await repository.install('missing@openai-curated')).code, 'NOT_FOUND');
  const changes = seen.filter(([, params]) => params.operation !== 'plugin/list').map(([action, params]) => [action, params]);
  assert.deepEqual(changes, [
    ['manageAssistant', {operation: 'plugin/install', pluginName: 'linear', marketplacePath: '/data/codex/plugins/marketplace.json'}],
    ['manageAssistant', {operation: 'plugin/set-enabled', pluginId: 'figma@openai-curated', enabled: false}],
    ['manageAssistant', {operation: 'plugin/set-enabled', pluginId: 'figma@openai-curated', enabled: true}],
    ['manageAssistant', {operation: 'plugin/uninstall', pluginId: 'figma@openai-curated'}],
  ]);
  const details = await repository.getDetails('figma@openai-curated');
  assert.deepEqual([details.value.name, details.value.version, details.value.skills, details.value.license], ['Figma', '1.2.0', [], '']);
});

test('a refused Codex call keeps its gateway code', async () => {
  const repository = codexRepository([], () => { throw Object.assign(new Error('Taku Agent is unavailable'), {code: 'UNAVAILABLE'}); });
  assert.equal((await repository.listCatalog()).code, 'UNAVAILABLE');
  const missing = createNativePluginRepository(async () => { throw Object.assign(new Error('gone'), {code: 'PLUGIN_NOT_FOUND'}); });
  assert.equal((await missing.remove('figma@openai-curated')).code, 'NOT_FOUND');
});
