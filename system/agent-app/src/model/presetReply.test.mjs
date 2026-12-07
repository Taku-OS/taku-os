import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {parseMainReply, parseUiView, rejectReason} from './genuiCompose.ts';
import {cardState, parseUiRequest, selectedLabels, templateSpec} from './genui.ts';
import {PRESETS, PRESET_NAMES, checkedChoices, defaultChoice, presetComponents} from './presets.ts';
import {catalog} from './genuiCatalog.ts';
import {feedComponents} from '../feed/feedCatalog.ts';
import {cardThemeFor} from '../feed/cardTheme.ts';

// Written by the broker's MainReplyHostTest from a real `preset` record; both sides check this file.
const fixture = JSON.parse(readFileSync(new URL('./presetReplyFixture.json', import.meta.url), 'utf8'));
const thread = fixture.provenance.threadId, request = fixture.card.request;
const clone = value => JSON.parse(JSON.stringify(value));

test('the broker-built preset reply is admitted as a primary card', () => {
  assert.ok(parseMainReply(fixture, thread, fixture.provenance.turnId));
  assert.equal(rejectReason(fixture.card.view.spec, request), '');
});

test('the app lays out a preset request exactly as the broker does', () => {
  assert.deepEqual(templateSpec(request), fixture.card.view.spec);
});

test('preset data is checked by its component schema on the client too', () => {
  const broken = clone(fixture);
  delete broken.card.request.blocks[0].data.items[0].title;
  assert.equal(parseUiView(broken.card.view, broken.card.request), null);
  assert.equal(parseMainReply(broken, thread), null);
});

test('only a preset block names a preset and carries data', () => {
  const variants = [
    r => { delete r.blocks[0].data; },
    r => { r.blocks[1].data = {}; },
    r => { r.blocks[0].config.preset = 'boarding_pass'; },
    r => { delete r.blocks[0].config.preset; },
    r => { r.blocks[0].data = []; },
  ];
  for (const change of variants) {
    const r = clone(request);
    change(r);
    assert.equal(parseUiRequest(r), null, String(change));
  }
  assert.ok(parseUiRequest(request));
});

test('card images are a source URL, a sent image or a bundled asset', () => {
  for (const image of ['https://example.com/a.jpg', 'taku-media://attachment/0f8fad5b-d9cb-469f-a165-70867728950e', `taku-media://crop/${'a'.repeat(64)}`, `taku-media://cache/${'b'.repeat(64)}`, 'taku-media://app-icon/com.ubercab', 'asset:feed/presets/flight-sky.jpg']) {
    const r = clone(request);
    r.blocks[0].data.items[0].image = image;
    assert.ok(parseUiView({...fixture.card.view}, r), image);
  }
  for (const image of ['http://example.com/a.jpg', 'file:///sdcard/a.jpg', 'asset:feed/../secret', 'taku-media://cache/x', `taku-media://map/${'c'.repeat(64)}`, 'taku-media://app-icon/../secret', 'taku-media://app-icon/ubercab']) {
    const r = clone(request);
    r.blocks[0].data.items[0].image = image;
    assert.equal(parseUiView({...fixture.card.view}, r), null, image);
  }
});

test('a preset starts on its recommended item and sends that item', () => {
  const data = request.blocks[0].data;
  assert.equal(defaultChoice('hotel_list', data), 'lake');
  assert.equal(defaultChoice('hotel_list', {...data, recommended: 'missing'}), 'cozy');
  assert.equal(defaultChoice('flight', {}), null);
  const state = cardState(request);
  state.ui = {...state.ui, collections: {'answer-choice': {selectedItemIds: ['cozy']}}};
  assert.deepEqual(selectedLabels(state, ['/ui/collections/answer-choice/selectedItemIds']), ['Cozy Cabin']);
});

test('every preset is one component in both catalogs', () => {
  for (const name of PRESET_NAMES) {
    const component = PRESETS[name].component;
    assert.ok(presetComponents[component], component);
    assert.ok(catalog.data.components[component], `chat ${component}`);
    assert.ok(feedComponents[component], `feed ${component}`);
  }
});

test('the hosting surface picks the card theme, never the model', () => {
  assert.equal(cardThemeFor('chat', 'dark'), 'dark');
  assert.equal(cardThemeFor('chat', 'light'), 'light');
  assert.equal(cardThemeFor('panel', 'dark'), 'light');
  assert.equal(cardThemeFor('feed', 'dark'), 'light');
});

test('every gallery sample is valid preset data and an admitted card', async () => {
  const {SAMPLES, sampleRequest} = await import('../gallery/presetSamples.ts');
  assert.equal(new Set(SAMPLES.map(sample => sample.name)).size, PRESET_NAMES.length);
  for (const sample of SAMPLES) {
    const parsed = PRESETS[sample.name].data.safeParse(sample.data);
    assert.ok(parsed.success, `${sample.name}: ${parsed.error?.message}`);
    const r = sampleRequest(sample);
    assert.ok(parseUiRequest(r), sample.name);
    assert.equal(rejectReason(templateSpec(r), r), '', sample.name);
  }
});

test('a Panel reply with several modules is admitted and laid out as the broker does', () => {
  const panel = JSON.parse(readFileSync(new URL('./panelReplyFixture.json', import.meta.url), 'utf8'));
  assert.ok(parseMainReply(panel, panel.provenance.threadId, panel.provenance.turnId));
  assert.deepEqual(templateSpec(panel.card.request), panel.card.view.spec);
  const modules = panel.card.request.blocks.filter(block => block.kind === 'preset');
  assert.deepEqual(modules.map(block => block.config.span), ['full', 'half', 'half', 'full', 'full']);
  assert.deepEqual(modules.find(block => block.id === 'flight').config.actions, ['detail']);
});

test('a checklist module starts ticked as its data says, and keeps the user\'s ticks', () => {
  const panel = JSON.parse(readFileSync(new URL('./panelReplyFixture.json', import.meta.url), 'utf8'));
  const request = parseUiRequest(panel.card.request);
  assert.deepEqual(checkedChoices('checklist', request.blocks.find(block => block.id === 'todo').data), ['jr']);
  assert.equal(defaultChoice('checklist', request.blocks.find(block => block.id === 'todo').data), null);
  assert.equal(request.blocks.find(block => block.id === 'todo-choice').config.multi, true);
  assert.deepEqual(cardState(request).ui.collections['todo-choice'].selectedItemIds, ['jr']);
  assert.deepEqual(cardState(request).ui.collections['days-choice'].selectedItemIds, []);
  // Unticking everything is a choice of its own, not a return to the data's marks.
  assert.deepEqual(cardState(request, {collections: {'todo-choice': {selectedItemIds: []}}}).ui.collections['todo-choice'].selectedItemIds, []);
  assert.deepEqual(cardState(request, {collections: {'todo-choice': {selectedItemIds: ['yen', 'jr']}}}).ui.collections['todo-choice'].selectedItemIds, ['yen', 'jr']);
});

test('a Feed card may be one preset with its dispatch buttons', async () => {
  const {validateFeedSpec} = await import('../feed/feedCatalog.ts');
  const spec = {root: 'card', elements: {
    card: {type: 'OrderItemPreset', props: {data: {brand: 'Starbucks', item: {name: 'Iced Latte', image: 'asset:feed/starbucks/iced-latte.webp'},
      options: [{id: 'tall', label: 'Tall'}, {id: 'grande', label: 'Grande'}], total: '$5.5'}, selection: {$bindState: '/ui/size'}}, children: ['order']},
    order: {type: 'Button', props: {label: 'Order now', variant: 'primary'}, children: [], on: {press: {action: 'dispatch', params: {actionId: 'orderNow', select: ['/ui/size']}}}}}};
  assert.deepEqual(validateFeedSpec(spec, {ui: {size: ['tall']}}, new Set(['orderNow'])), []);
  spec.elements.card.props.data.item.image = 'http://example.com/latte.jpg';
  assert.ok(validateFeedSpec(spec, {}, new Set(['orderNow'])).length > 0);
});
