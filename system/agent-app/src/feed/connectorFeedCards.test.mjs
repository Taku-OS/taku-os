import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';

// Cards of automatic reminders exactly as the Home Feed receives them from the task service
// (ConnectorFeed in system/assistant): a card that suggests an email reply and one that only dismisses.
// The host test there fails when they differ from this file; this test checks what the
// Home Feed's card root needs to render them.
const cards = JSON.parse(readFileSync(new URL('./fixtures/connectorFeedCards.json', import.meta.url), 'utf8'));
const ID = /^rec\.connector\.[a-z][a-z0-9-]{1,39}\.[0-9a-f]{20}$/;
// reply-email is the Home's FeedCard.Intent.ReplyEmail: Taku's reply sheet, only on these cards (CONTRACT.md).
const INTENTS = {'ask-taku': ['prompt'], 'open-url': ['url'], 'open-app': ['package'], 'reply-email': ['app', 'threadId', 'to', 'subject', 'text'], dismiss: [], none: []};

test('the fixture holds a card with a suggested reply and one without', () => {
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
    // 1 + the Feed agent's score (0 to 1) + a small share of the time (FeedRank): the scale a conversation's card is on at 1.5.
    assert.ok(Number.isFinite(card.rank) && card.rank > 1 && card.rank < 2.1);
    assert.ok(card.createdAt > 0 && card.expiresAt > card.createdAt);
    // The publication revision the Home's action frames and the reply sheet name (FeedEvent.revisionOf).
    assert.ok(Number.isInteger(card.revision) && card.revision > 0);
    assert.ok(card.pin.label.length <= 24 && (card.pin.detail ?? '').length <= 32 && card.pin.icon.kind === 'pixel');
    assert.equal(card.ui.catalog, 'taku-nsh-1');
    assert.deepEqual(Object.keys(card.ui).sort(), ['catalog', 'project'], 'no body of the retired format');
    const {project} = card.ui;
    for (const field of ['projectId', 'artifactKey']) assert.ok(typeof project[field] === 'string' && project[field], field);
    assert.ok(Number.isInteger(project.projectRevision) && project.projectRevision > 0);
    assert.equal(project.presentationRef, `feed:${card.id}`);
    // The body labels its buttons from the card's own actions.
    assert.deepEqual(project.params.actions, Object.fromEntries(Object.entries(card.actions).map(([id, action]) => [id, {label: action.label}])));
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
