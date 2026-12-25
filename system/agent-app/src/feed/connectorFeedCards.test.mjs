import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {validateFeedSpec} from './feedCatalog.ts';

// Cards of automatic reminders exactly as the Home Feed receives them from the task service
// (ConnectorFeed in system/assistant): the Feed agent's design example and a card it published.
// The host test there fails when they differ from this file; this test checks them with the Home
// Feed's own validator, which the task service cannot run.
const cards = JSON.parse(readFileSync(new URL('./fixtures/connectorFeedCards.json', import.meta.url), 'utf8'));
const ID = /^rec\.connector\.[a-z][a-z0-9-]{1,39}\.[0-9a-f]{20}$/;
// reply-email is the Home's FeedCard.Intent.ReplyEmail: Taku's reply sheet, only on these cards (CONTRACT.md).
const INTENTS = {'ask-taku': ['prompt'], 'open-url': ['url'], 'open-app': ['package'], 'reply-email': ['app', 'threadId', 'to', 'subject', 'text'], dismiss: [], none: []};

test('the fixture holds the design example and a published card', () => {
  assert.equal(cards.length, 2);
  assert.deepEqual(cards.map(card => card.source.app), ['Gmail', 'Gmail']);
});

for (const card of cards) {
  test(`automatic reminders card ${card.id} is a valid Home Feed card`, () => {
    assert.equal(card.schema, 'taku.feed-card/1');
    assert.match(card.id, ID);
    assert.equal(card.source.id, 'agent');
    assert.deepEqual(card.layout, {span: 'full', surface: 'card'});
    assert.equal(card.pinned, false);
    assert.ok(card.summary.length > 0 && card.summary.length <= 200);
    assert.ok(Number.isFinite(card.rank) && card.rank > 1 && card.rank < 1.5);
    assert.ok(card.createdAt > 0 && card.expiresAt > card.createdAt);
    // The publication revision the Home's action frames and the reply sheet name (FeedEvent.revisionOf).
    assert.ok(Number.isInteger(card.revision) && card.revision > 0);
    assert.ok(card.pin.label.length <= 24 && (card.pin.detail ?? '').length <= 32 && card.pin.icon.kind === 'pixel');
    assert.equal(card.ui.catalog, 'taku-feed-1');
    assert.deepEqual(validateFeedSpec(card.ui.spec, card.ui.state, new Set(Object.keys(card.actions))), []);
    for (const [id, action] of Object.entries(card.actions)) {
      assert.ok(action.label.length > 0 && action.label.length <= 32, id);
      const fields = INTENTS[action.intent.type];
      assert.ok(fields, `${id}: ${action.intent.type}`);
      for (const field of fields) assert.equal(typeof action.intent[field], 'string', `${id}.${field}`);
      if (action.intent.type === 'open-url') assert.ok(action.intent.url.startsWith('https://'), id);
      if (action.intent.type === 'reply-email') {
        assert.deepEqual(Object.keys(action.intent).sort(), ['app', 'subject', 'text', 'threadId', 'to', 'type'], id);
        assert.equal(action.intent.app, 'gmail', id);
        assert.match(action.intent.to, /^[^\s@]+@[^\s@]+\.[^\s@]+$/, id);
      }
    }
    // The task service's own fields stay out of the Feed's card.
    for (const field of ['score', 'kind', 'showAt']) assert.equal(field in card, false, field);
  });
}
