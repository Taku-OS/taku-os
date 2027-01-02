import test from 'node:test';
import assert from 'node:assert/strict';
import {panelsByTurn, parsePanelPage} from './panel.ts';

const record = (panelId, patch = {}) => ({panelId, originThreadId: 'thread', matterId: `nsh:${panelId}`, sourceVersion: 1,
  metadataRevision: 0, title: panelId, position: 0, createdAt: 1, updatedAt: 1, ...patch});
const read = items => parsePanelPage({items, nextCursor: null, listRevision: 1}).items;

test('a panel carries the turns that made and last changed it, and none where no turn did', () => {
  const [made, pinned, odd] = read([
    record('a', {createdTurnId: 'turn-1', updatedTurnId: 'turn-4'}),
    record('b'),
    record('c', {createdTurnId: '', updatedTurnId: 7}),
  ]);
  assert.equal(made.createdTurnId, 'turn-1');
  assert.equal(made.updatedTurnId, 'turn-4');
  for (const panel of [pinned, odd]) {
    assert.equal('createdTurnId' in panel, false);
    assert.equal('updatedTurnId' in panel, false);
  }
});

test('a reply leads to the panels its turn made or changed, in Home\'s order, and to no other conversation\'s', () => {
  const panels = read([
    record('later', {position: 2, createdTurnId: 'turn-1'}),
    record('first', {position: 1, createdTurnId: 'turn-1', updatedTurnId: 'turn-3'}),
    record('both', {position: 3, createdTurnId: 'turn-2', updatedTurnId: 'turn-2'}),
    record('other', {originThreadId: 'elsewhere', createdTurnId: 'turn-1'}),
    record('pinned', {matterId: 'thread/card'}),
  ]);
  const turns = panelsByTurn(panels, 'thread');
  const shown = turnId => (turns.get(turnId) ?? []).map(({panel, made}) => [panel.panelId, made]);
  assert.deepEqual(shown('turn-1'), [['first', true], ['later', true]]);
  assert.deepEqual(shown('turn-3'), [['first', false]], 'the turn that changed it leads to it too');
  assert.deepEqual(shown('turn-2'), [['both', true]], 'made and changed in one answer is one card');
  assert.deepEqual([...turns.keys()].sort(), ['turn-1', 'turn-2', 'turn-3']);
  assert.equal(panelsByTurn(panels, '').size, 0);
  assert.deepEqual([...panelsByTurn(panels, 'elsewhere').keys()], ['turn-1']);
});
