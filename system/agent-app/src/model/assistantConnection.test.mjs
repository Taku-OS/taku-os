import assert from 'node:assert/strict';
import test from 'node:test';
import {defaultEngine, engineRows, defaultSelection, accountsSummary, connectionChoices, connectionSummary, connectionWarnings, isAgy, showsMagpieStatus} from './assistantConnection.ts';

const magpieModels = [{id: 'group/route-assistant', name: 'Assistant route'}];
const agyReady = {installed: true, state: 'ready', models: [{id: 'gemini-3.8-flash', name: 'Gemini 3.8 Flash'}, {id: 'gemini-4-pro', name: 'Gemini 4 Pro'}], efforts: []};
const connection = (patch = {}) => ({mode: 'openai', model: '', models: magpieModels, running: true, message: 'Local gateway is ready', version: '0.1.2204', agy: agyReady, ...patch});

test('Gemini direct is a third connection beside ChatGPT and Magpie', () => {
  const rows = connectionChoices(connection());
  assert.deepEqual(rows.map(row => row.key), ['openai', 'agy:gemini-3.8-flash', 'agy:gemini-4-pro', 'magpie:group/route-assistant']);
  assert.deepEqual(rows[1].select, {mode: 'agy_acp', model: 'gemini-3.8-flash'});
  assert.deepEqual(rows[3].select, {mode: 'magpie', model: 'group/route-assistant'});
  assert.equal(rows[0].selected, true);
});

test('the selected agy model is checked; Magpie stays selectable for switching back', () => {
  const rows = connectionChoices(connection({mode: 'agy_acp', model: 'gemini-4-pro'}));
  assert.deepEqual(rows.filter(row => row.selected).map(row => row.key), ['agy:gemini-4-pro']);
  assert.ok(rows.some(row => row.key.startsWith('magpie:') && row.select?.mode === 'magpie'));
});

test('an agy profile that is not signed in leads to Accounts instead of switching', () => {
  const rows = connectionChoices(connection({agy: {installed: true, state: 'needs_login', models: []}}));
  const agy = rows.find(row => row.key === 'agy');
  assert.equal(agy.select, null);
  assert.match(agy.sub, /Sign in/);
  assert.equal(connectionChoices(connection({agy: {installed: false, state: 'agy_missing', models: []}})).some(row => row.key.startsWith('agy')), false, 'no agy row without agy');
  // Already on agy while its status is still loading: the current model stays visible and checked.
  const loading = connectionChoices(connection({mode: 'agy_acp', model: 'gemini-4-pro', agy: {installed: true, state: 'checking', models: []}}));
  assert.equal(loading.find(row => row.key === 'agy:gemini-4-pro')?.selected, true);
});

test('agy_acp hides Magpie and Codex status and errors', () => {
  assert.equal(isAgy('agy_acp'), true);
  assert.equal(showsMagpieStatus('agy_acp'), false);
  assert.equal(showsMagpieStatus('magpie'), true);
  assert.deepEqual(connectionWarnings(connection({mode: 'agy_acp', model: 'gemini-4-pro', models: [], running: false})), [], 'Magpie being down is not an agy error');
  assert.equal(connectionWarnings(connection({mode: 'magpie', model: 'gone', models: []})).length, 2, 'Magpie warnings stay for Magpie');
  assert.equal(accountsSummary('agy_acp', false).includes('Magpie'), false);
  assert.match(accountsSummary('magpie', false), /Magpie unavailable/);
});

test('summaries name the connection', () => {
  assert.equal(connectionSummary('agy_acp', 'gemini-4-pro'), 'Gemini (Antigravity) · gemini-4-pro');
  assert.equal(connectionSummary('agy_acp'), 'Gemini (Antigravity) · direct');
  assert.equal(connectionSummary('magpie'), 'Magpie model service');
  assert.equal(connectionSummary('openai'), 'ChatGPT subscription');
  assert.equal(connectionSummary(undefined), 'Connection status unavailable');
});

test('one list has exactly one selection, scoped by the caller', () => {
  const conn = connection({mode: 'openai', claude:{state:'needs_login'}});
  const chat = engineRows(conn, 'agy_acp');
  const defaults = engineRows(conn, defaultEngine(conn.mode));
  assert.deepEqual(chat.map(r => r.title), ['Codex', 'Antigravity', 'Claude Code']);
  assert.deepEqual(chat.filter(r => r.checked).map(r => r.engine), ['agy_acp']);
  assert.deepEqual(defaults.filter(r => r.checked).map(r => r.engine), ['codex']);
  assert.equal(chat[2].state, 'needs_login');
  assert.equal(engineRows(conn, undefined).some(r => r.checked), false);
  assert.equal(defaultEngine('magpie'), 'codex');
  assert.equal(defaultEngine('unrecognized'), undefined);
});

test('default changes preserve the Codex route and cannot select disconnected adapters', () => {
  const magpie = connection({mode: 'agy_acp', codex: 'magpie', codexModel: magpieModels[0].id});
  assert.deepEqual(defaultSelection('codex', magpie), {mode: 'magpie', model: magpieModels[0].id});
  assert.equal(defaultSelection('codex', {...magpie, models: []}), null);
  assert.equal(defaultSelection('agy_acp', connection({agy: {installed:true,state:'needs_login'}})), null);
  assert.deepEqual(defaultSelection('agy_acp', connection()), {mode:'agy_acp',model:'gemini-3.8-flash'});
  assert.equal(defaultSelection('claude_acp', connection({claude:{state:'needs_login'}})), null);
  assert.deepEqual(defaultSelection('claude_acp', connection({claude:{state:'ready'}})), {mode:'claude_acp',model:''});
  assert.equal(connectionSummary('claude_acp'), 'Claude Code');
  assert.deepEqual(connectionWarnings(connection({mode:'claude_acp', models:[]})), []);
});

test('the broker drives picker order, scope and auth actions for a fourth engine', () => {
  const sample = {id:'sample_acp', name:'Sample', subtitle:'External', transport:'acp', setup:'provisioned',
    modelSelection:'native', connections:['provisioned'], capabilities:['chat','default'], state:'ready'};
  const native = {id:'codex', name:'Codex', subtitle:'ChatGPT', transport:'app-server', setup:'codex',
    modelSelection:'connection', connections:['chatgpt'], capabilities:['default'], state:'configured'};
  const conn = connection({runtimes:[sample, native], mode:sample.id});
  assert.deepEqual(engineRows(conn, sample.id).map(row => row.title), ['Sample']);
  assert.deepEqual(engineRows(conn, sample.id, 'default').map(row => row.title), ['Sample','Codex']);
  assert.equal(engineRows(conn,sample.id)[0].checked, true);
  assert.equal(engineRows(conn,sample.id)[0].setup, 'provisioned');
  assert.equal(defaultEngine(conn.mode),sample.id);
  assert.deepEqual(defaultSelection(sample.id,conn),{mode:sample.id,model:''});
  assert.equal(defaultSelection('claude_acp',conn),null);
  const signedOut = {...conn, runtimes:[{...sample,state:'needs_login'}]};
  assert.equal(defaultSelection(sample.id,signedOut),null);
  assert.equal(engineRows(signedOut)[0].state,'needs_login');
  const chatOnly = {...conn, runtimes:[{...sample,capabilities:['chat']}]};
  assert.equal(defaultSelection(sample.id,chatOnly),null);
  assert.deepEqual(engineRows(chatOnly,undefined,'default'),[]);
  for (const runtimes of [[],null,[sample,sample],[{...sample,id:'other'}],[{...sample,setup:'codex'}]]) {
    assert.deepEqual(engineRows({...conn,runtimes}),[]);
    assert.equal(defaultSelection('codex',{...conn,runtimes}),null);
  }
});
