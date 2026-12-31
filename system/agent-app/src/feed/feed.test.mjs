import test from 'node:test';
import assert from 'node:assert/strict';
import {existsSync, readFileSync} from 'node:fs';
import {fileURLToPath} from 'node:url';
import {IMAGE_REFERENCE} from './imageReference.ts';

const assetRoot = fileURLToPath(new URL('../../modules/taku-home/android/src/main/assets/feed/', import.meta.url));
const sample = JSON.parse(readFileSync(`${assetRoot}sample-feed.json`, 'utf8'));
const ID = /^[A-Za-z0-9._:-]{1,96}$/;
const SOURCES = new Set(['sample', 'agent', 'recommendation', 'system']);
const INTENTS = {'ask-taku': ['prompt'], 'open-app': ['package'], 'open-url': ['url'], dismiss: [], none: []};

function strings(node, found = []) {
  if (typeof node === 'string') found.push(node);
  else if (Array.isArray(node)) node.forEach(item => strings(item, found));
  else if (node && typeof node === 'object') Object.values(node).forEach(item => strings(item, found));
  return found;
}

test('image references are network images or bundled assets, never another URI scheme', () => {
  for (const image of ['https://example.com/diagram.svg?revision=2#view', 'https://example.com/photo.webp', 'asset:feed/icons/heart.svg']) assert.match(image, IMAGE_REFERENCE);
  for (const image of ['http://example.com/photo.png', 'http://192.168.1.20:8080/photo.png', 'http://printer.local/diagram.svg', 'data:image/png;base64,AAAA', 'file:///tmp/photo.png', 'javascript:alert(1)', 'asset:feed/../photo.png']) assert.doesNotMatch(image, IMAGE_REFERENCE);
});

for (const card of sample.cards) {
  test(`${card.id} follows taku.feed-card/1`, () => {
    assert.equal(card.schema, 'taku.feed-card/1');
    assert.match(card.id, ID);
    assert.ok(SOURCES.has(card.source.id), 'source.id');
    assert.ok(card.source.app, 'source.app');
    assert.ok(['full', 'half'].includes(card.layout.span));
    assert.ok(['card', 'control'].includes(card.layout.surface));
    assert.equal(typeof card.rank, 'number');
    assert.ok(Number.isInteger(card.createdAt) && new Date(card.createdAt).toISOString().startsWith('2026-10-29'), 'createdAt on 2026-10-29');
    assert.ok(card.expiresAt === null || Number.isInteger(card.expiresAt));
    assert.equal(typeof card.pinned, 'boolean');
    assert.ok(card.summary?.trim(), 'summary');
    const {pin} = card;
    assert.ok(pin.label ? pin.label.length <= 24 : !!pin.value, 'pin.label, or a value instead');
    assert.ok(!pin.detail || pin.detail.length <= 32);
    assert.ok(!pin.value || pin.value.length <= 12);
    if (pin.icon.kind === 'image') assert.ok(['circle', 'rounded'].includes(pin.icon.shape ?? 'circle'));
    else { assert.equal(pin.icon.kind, 'pixel'); assert.ok(pin.icon.glyph); }
    if (pin.trailing) assert.ok(card.actions[pin.trailing.actionId], 'pin.trailing.actionId names an action');
    for (const [id, action] of Object.entries(card.actions)) {
      const fields = INTENTS[action.intent.type];
      assert.ok(fields, `${id}: intent type ${action.intent.type}`);
      for (const field of fields) assert.ok(action.intent[field], `${id}: intent.${field}`);
      if (action.intent.type === 'open-url') assert.match(action.intent.url, /^https:\/\//);
    }
    assert.equal(card.ui.catalog, 'taku-nsh-1');
  });

  test(`${card.id} says what its body is for and names no compiled project`, () => {
    const {brief, params, project} = card.ui;
    assert.ok(brief.trim() && brief.length <= 1000, 'ui.brief');
    assert.ok(params && typeof params === 'object', 'ui.params');
    assert.equal(project, undefined, 'a project exists only on the device that compiled it');
  });

  test(`${card.id} asset references exist`, () => {
    for (const ref of strings(card).filter(value => value.startsWith('asset:'))) {
      assert.match(ref, /^asset:feed\/(?!.*\.\.)/, ref);
      assert.ok(existsSync(assetRoot + ref.slice('asset:feed/'.length)), `${ref} is bundled`);
    }
  });
}
