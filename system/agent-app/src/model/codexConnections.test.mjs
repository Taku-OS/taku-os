import test from 'node:test';
import assert from 'node:assert/strict';
import {activeService, choicesFor, keyMetadata} from './codexConnections.ts';

const form = {kind:'custom', protocol:'chat', baseUrl:'https://relay.example/v1/', model:''};
test('switching to official discards the previous relay and model', () => {
  assert.deepEqual(keyMetadata({...form, kind:'openai', model:'prior'}), {kind:'openai'});
  assert.deepEqual(keyMetadata(form), {kind:'custom', protocol:'chat', baseUrl:'https://relay.example/v1'});
  assert.deepEqual(keyMetadata({...form, protocol:'responses', model:'org/model'}), {
    kind:'custom', protocol:'responses', baseUrl:'https://relay.example/v1', model:'org/model'});
});
test('invalid API destinations and model IDs are rejected before secret entry', () => {
  for (const baseUrl of ['http://relay.example/v1','https://a@relay.example','https://relay.example/?q=x',
    'https://relay.example/#fragment','https://relay.example/v1/chat/completions','https://relay.example/v1/responses',
    'https://relay.example/v1/../test','https://relay.example/v1//test']) {
    assert.throws(() => keyMetadata({...form,baseUrl}), /INVALID_BASE_URL/);
  }
  for (const model of ['../m','m//other','a?b','a b']) assert.throws(() => keyMetadata({...form,model}), /INVALID_MODEL_ID/);
});
test('only models belonging to the selected provider can be picked', () => {
  const service = {id:'relay', host:'one.example', kind:'custom', protocol:'chat', activeModel:'relay/alpha'};
  const connection = {mode:'agy_acp', codex:'magpie', models:[{id:'relay/alpha'},{id:'relay/org/beta'},{id:'relay-other/alpha'}]};
  assert.deepEqual(choicesFor(service,connection,'ALP'), [{id:'relay/alpha',label:'alpha',active:true}]);
  assert.equal(choicesFor(service,connection,'')[1].label,'org/beta');
  assert.equal(activeService({connection,services:[service]}),service);
  assert.equal(activeService({connection,services:[]}), 'advanced');
  assert.equal(activeService({connection:{...connection,codex:'openai'},services:[service]}), 'account');
});
