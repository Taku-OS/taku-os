import test from 'node:test';
import assert from 'node:assert/strict';
import {applyMatterSnapshot, applyPresentation, canSyncMatter, ensureCard, getCard} from './genuiStore.ts';
import {mainReply, matter, matterSnapshot, primary} from './mainReplyFixtures.mjs';

const block = (id, kind, patch = {}) => ({id, kind, title: '', text: '', value: {type: 'text', value: null}, image: '', url: '', items: [], config: {}, ...patch});
const request = (key, summary = 'Current source') => ({version: 2, key, mode: 'card', title: 'Reading notes', summary,
  blocks: [block('notes', 'input', {value: {type: 'text', value: 'Source note'}})], actions: []});
const snapshot = (id, revision, ui, extra = {}) => ({schema: 'taku.matter/1', matterId: id, revision, request: ui,
  presentation: {kind: 'matter', request: ui, sourceId: 'native-source'}, meta: {sourceId: 'native-source'}, commands: {}, ...extra});

test('a newer reply revision replaces the data and an older one cannot return', () => {
  const first = mainReply('update-thread', 'update-lifecycle'), id = ensureCard('update-thread', primary(first));
  const next = mainReply('update-thread', first.key, 2, 'streaming', {request: {...first.card.request, summary: 'More information'}});
  assert.equal(applyPresentation(id, primary(next)), true);
  assert.equal(getCard(id).request.summary, 'More information');
  const final = mainReply('update-thread', first.key, 3, 'completed', {request: next.card.request});
  assert.equal(applyPresentation(id, primary(final)), true);
  assert.equal(applyPresentation(id, primary(next)), false);
  assert.equal(getCard(id).presentation.reply.lifecycle.phase, 'completed');
});

test('the pin directory and the business content merge on their own revisions', () => {
  const ui = request('independent-revisions'), id = ensureCard('revisions-thread', matter(ui, 'source'));
  const pin = (panelId, listRevision) => ({canPin: true, panelId, source: {kind: 'matter', matterId: id}, listRevision});
  assert.equal(applyMatterSnapshot(snapshot(id, 3, ui, {pin: pin(null, 4)})), true);
  assert.equal(getCard(id).hydrated, true);
  assert.equal(getCard(id).nativeRevision, 3);
  assert.deepEqual(getCard(id).pin, pin(null, 4));

  // A directory-only change keeps the business revision and must still be visible.
  applyMatterSnapshot(snapshot(id, 3, ui, {pin: pin('panel-1', 5)}));
  assert.equal(getCard(id).pin.panelId, 'panel-1');
  assert.equal(getCard(id).nativeRevision, 3);

  // A pre-pin read arriving after the commit event cannot undo the pin.
  applyMatterSnapshot(snapshot(id, 3, ui, {pin: pin(null, 4)}));
  assert.deepEqual(getCard(id).pin, pin('panel-1', 5));

  // Unpin is likewise monotonic; a late old pin event cannot resurrect its page.
  applyMatterSnapshot(snapshot(id, 3, ui, {pin: pin(null, 6)}));
  applyMatterSnapshot(snapshot(id, 3, ui, {pin: pin('panel-1', 5)}));
  assert.deepEqual(getCard(id).pin, pin(null, 6));

  // An older business revision never rewinds newer content.
  applyMatterSnapshot(snapshot(id, 4, request(ui.key, 'Newer source')));
  assert.equal(applyMatterSnapshot(snapshot(id, 2, request(ui.key, 'Older source'))), true);
  assert.equal(getCard(id).request.summary, 'Newer source');
});

test('historical native snapshots lose their decoration without being changed', () => {
  const ui = request('historical-native'), id = ensureCard('historical-native-thread', matter(ui, 'source'));
  const historical = request(ui.key, 'Fresh native source');
  historical.blocks[0].config = {tone: 'dark', supportingColor: '#123', gradient: ['#123', '#456']};
  const incoming = snapshot(id, 7, historical);
  const before = structuredClone(incoming);
  assert.equal(applyMatterSnapshot(incoming), true);
  assert.deepEqual(getCard(id).request.blocks[0].config, {});
  assert.equal(getCard(id).request.summary, 'Fresh native source');
  assert.deepEqual(getCard(id).meta, {sourceId: 'native-source'});
  assert.equal(getCard(id).nativeRevision, 7);
  assert.deepEqual(incoming, before);
});

test('an unfinished reply never asks for its saved state, and a late snapshot keeps its phase', () => {
  for (const phase of ['failed', 'interrupted', 'streaming']) {
    const reply = mainReply(`terminal-${phase}`, phase, 1, phase), id = ensureCard(`terminal-${phase}`, primary(reply));
    assert.equal(canSyncMatter(getCard(id).presentation), false);
    applyMatterSnapshot(matterSnapshot(reply));
    assert.equal(getCard(id).presentation.reply.lifecycle.phase, phase);
  }
});
