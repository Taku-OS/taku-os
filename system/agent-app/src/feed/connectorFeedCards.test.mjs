import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {validateFeedSpec} from './feedCatalog.ts';

// The cards the task service makes from a connected app's events (ConnectorFeed in system/assistant),
// exactly as its host test generates them: that test fails when they differ from this file, and
// this one checks them with the Home Feed's own validator, which the task service cannot run.
const cards = JSON.parse(readFileSync(new URL('./fixtures/connectorFeedCards.json', import.meta.url), 'utf8'));
const ID = /^rec\.connector\.[a-z][a-z0-9-]{1,39}\.[0-9a-f]{20}$/;
const INTENTS = {'ask-taku': ['prompt'], 'open-url': ['url'], dismiss: []};

test('connector cards cover an email, a direct message, an event and a page', () => {
  assert.deepEqual(cards.map(card => card.source.app), ['Gmail', 'Slack', 'Google Calendar', 'Notion']);
});

for (const card of cards) {
  test(`connector card of ${card.source.app} is a valid Home Feed card`, () => {
    assert.equal(card.schema, 'taku.feed-card/1');
    assert.match(card.id, ID);
    assert.equal(card.source.id, 'agent');
    assert.deepEqual(card.layout, {span: 'full', surface: 'card'});
    assert.equal(card.pinned, false);
    assert.ok(card.summary.length > 0 && card.summary.length <= 200);
    assert.ok(card.expiresAt > card.createdAt);
    assert.ok(card.pin.label.length <= 24 && card.pin.detail.length <= 32 && card.pin.icon.kind === 'pixel');
    assert.equal(card.ui.catalog, 'taku-feed-1');
    assert.deepEqual(validateFeedSpec(card.ui.spec, card.ui.state, new Set(Object.keys(card.actions))), []);
    for (const [id, action] of Object.entries(card.actions)) {
      assert.ok(action.label.length > 0 && action.label.length <= 32, id);
      const fields = INTENTS[action.intent.type];
      assert.ok(fields, `${id}: ${action.intent.type}`);
      for (const field of fields) assert.equal(typeof action.intent[field], 'string', `${id}.${field}`);
      if (action.intent.type === 'open-url') assert.ok(action.intent.url.startsWith('https://'), id);
    }
  });
}
