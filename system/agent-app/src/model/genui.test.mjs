import test from 'node:test';
import assert from 'node:assert/strict';
import {isStateCardItem, parseUiRequest} from './genui.ts';
import {projectSession} from './session.ts';
import {retainSessionBlocks} from './sessionStream.ts';

const item = (id, label, value = {type: 'text', value: null}, url = '') => ({id, label, value, detail: '', url, image: '', icon: ''});
const block = (id, kind, fields = {}) => ({id, kind, title: '', text: '', value: {type: 'text', value: null}, image: '', url: '', items: [], config: {}, ...fields});
const coat = () => ({
  version: 2, key: 'coat-compare', mode: 'panel', title: 'Wool coat', summary: 'Lowest $139',
  blocks: [
    block('offers', 'collection', {title: 'Black Friday', config: {layout: 'table'}, items: [item('uniqlo', 'Uniqlo', {type: 'money', value: '13900', currency: 'USD', scale: 2}, 'https://example.com/u'), item('zara', 'Zara', {type: 'money', value: '14900', currency: 'USD', scale: 2})]}),
    block('size', 'choices', {title: 'Size', items: [item('medium', 'M'), item('large', 'L')]}),
  ],
  actions: [{id: 'watch', label: 'Watch price', reply: 'Tell me when it drops under $145', style: 'primary'}],
});

test('state-card images require HTTPS at both block and item levels', () => {
  for (const image of ['https://example.com/photo.png', 'http://example.com/photo.png']) {
    const top = coat(); top.blocks[0].image = image;
    const nested = coat(); nested.blocks[0].items[0].image = image;
    assert.equal(parseUiRequest(top) !== null, image.startsWith('https:'));
    assert.equal(parseUiRequest(nested) !== null, image.startsWith('https:'));
  }
});

test('only valid V2 data becomes a card; old shapes cannot resume actions', () => {
  assert.deepEqual(parseUiRequest(coat()), coat());
  for (const patch of [{version: 1}, {version: undefined}, {key: 'Coat Compare'}, {mode: 'widget'}, {blocks: []}, {actions: 'none'},
    {blocks: [block('offers', 'prices')]}, {blocks: [block('offers', 'collection', {items: [item('bad', 'x', {type: 'text', value: ''}, 'javascript:alert(1)')]})]},
    {blocks: [block('same', 'text'), block('same', 'text')]}, {actions: [{id: 'pay', label: 'Pay', reply: '', style: 'primary'}]}]) {
    assert.equal(parseUiRequest({...coat(), ...patch}), null, JSON.stringify(patch));
  }
});

test('with_state_card is recognized only in the taku_phone namespace', () => {
  assert.ok(isStateCardItem({type: 'dynamicToolCall', tool: 'taku_phone__with_state_card', namespace: 'taku_phone'}));
  assert.ok(isStateCardItem({type: 'dynamicToolCall', tool: 'taku_phone.with_state_card'}));
  assert.ok(!isStateCardItem({type: 'dynamicToolCall', tool: 'other.with_state_card'}));
  assert.ok(!isStateCardItem({type: 'mcpToolCall', tool: 'taku_phone__with_state_card'}));
});

const water = () => ({version: 2, layout: 'generate', key: 'water', mode: 'card', title: 'Water', summary: '', actions: [], blocks: [
  block('glasses', 'input', {title: 'Glasses today', value: {type: 'number', value: 0}, config: {editor: 'range', min: 0, max: 8}}),
  block('goal', 'text', {text: 'Goal 8 glasses'}),
]});

test('historical decoration is removed without changing source facts or its input', () => {
  const original = {...water(), blocks: [
    block('glasses', 'input', {value: {type: 'number', value: 0}, config: {editor: 'number', tone: 'dark', supportingColor: '#123C5F', gradient: ['#459EF6', '#F1F8FC']}}),
    block('enabled', 'input', {value: {type: 'boolean', value: false}, config: {editor: 'toggle'}}),
    block('camera', 'media', {value: {type: 'text', value: null}, config: {mediaType: 'camera', imageFilter: 'mono', filterStrength: 0, analysisPrompt: 'Frame the subject'}}),
  ]};
  const before = structuredClone(original), parsed = parseUiRequest(original);
  assert.ok(parsed);
  assert.deepEqual(original, before);
  assert.deepEqual(parsed.blocks[0].config, {editor: 'number'});
  assert.equal(parsed.blocks[0].value, original.blocks[0].value);
  assert.equal(parsed.blocks[1], original.blocks[1]);
  assert.equal(parsed.blocks[2], original.blocks[2]);
  assert.equal(parsed.blocks[0].value.value, 0);
  assert.equal(parsed.blocks[1].value.value, false);
  assert.equal(parsed.blocks[2].value.value, null);
  assert.equal(parseUiRequest(parsed), parsed, 'current requests retain their identity');
  for (const config of [{tone: 'blue'}, {tone: null}, {supportingColor: 'x'.repeat(81)}, {supportingColor: 0},
    {gradient: ['x'.repeat(81)]}, {gradient: Array(9).fill('')}, {gradient: [false]}, {gradient: null},
    {tone: 'light', unrelated: true}, {tone: 'light', editor: 'invented'}]) {
    assert.equal(parseUiRequest({...water(), blocks: [block('legacy', 'text', {config})]}), null);
  }
  for (const config of [{tone: 'light'}, {supportingColor: ''}, {gradient: []}, {gradient: Array(8).fill('x'.repeat(80))}]) {
    assert.deepEqual(parseUiRequest({...water(), blocks: [block('legacy', 'text', {config})]}).blocks[0].config, {});
  }
});

const stateCard = (id, args, status = 'completed') => ({id, type: 'dynamicToolCall', tool: 'taku_phone__with_state_card', namespace: 'taku_phone', status, success: status !== 'failed', arguments: args});
const thread = turns => ({thread: {id: 'thread', turns}, historyComplete: true});
const turn = (id, items) => ({id, status: 'completed', items: [{id: `${id}-u`, type: 'userMessage', content: [{type: 'text', text: 'compare'}]}, ...items]});

test('a completed V2 card renders with answer text and is not Activity', () => {
  const view = projectSession(thread([turn('t1', [{id: 'm1', type: 'agentMessage', text: 'Here are the prices.'}, stateCard('c1', coat())])]));
  const reply = view.blocks.find(b => b.role === 'assistant');
  assert.deepEqual(reply.parts.map(p => p.card ? 'card' : p.text), ['Here are the prices.', 'card']);
  assert.equal(reply.activity.length, 0);
});

test('later same-key calls supersede old cards and identity retention sees the update', () => {
  const first = projectSession(thread([turn('t1', [stateCard('c1', coat())])]));
  const update = {...coat(), summary: 'Lowest $129'};
  const second = retainSessionBlocks(projectSession(thread([turn('t1', [stateCard('c1', coat())]), turn('t2', [stateCard('c2', update), stateCard('bad', {key: 'x'}, 'failed')])])), first);
  assert.deepEqual(second.blocks.flatMap(b => b.parts.filter(p => p.card)).map(p => [p.id, !!p.superseded]), [['t1/c1', true], ['t2/c2', false]]);
  assert.equal(second.blocks.at(-1).activity.length, 1);
});
