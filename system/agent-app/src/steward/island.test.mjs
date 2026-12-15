import test from 'node:test';
import assert from 'node:assert/strict';
import {ISLAND_OFFLINE_GRACE_MS, ISLAND_SESSION_LIMIT, islandReady, islandSessions, islandSnapshot} from './island.ts';

const NOW = Date.UTC(2026, 11, 2, 9, 0);
const session = (id, status, extra = {}) => ({
  id, provider: 'claude', title: `Title ${id}`, project: `project-${id}`, cwd: '', branch: '', worktree: false, status,
  attentionKind: null, reason: '', summary: '', updatedAt: NOW - 1000, model: '', reasoningEffort: '', speed: '',
  diffStat: null, testSummary: '', prLabel: '', prUrl: '', permissionMode: '', ...extra,
});
const live = (sessions, extra = {}) => ({online: true, checkedAt: NOW, syncedAt: NOW, error: '', streaming: true, sessions, ...extra});
const state = (sessions, extra = {}) => ({
  loaded: true, computers: [{computerId: 'mbp', name: 'MacBook Pro', version: 'fixture-v1'}], live: {mbp: live(sessions)}, marks: {}, grants: {}, details: {}, ...extra,
});

const waiting = (id, attentionKind = 'approval', extra = {}) => session(id, 'needs_you', {attentionKind, ...extra});

test('only approvals and questions reach the island', () => {
  const rows = islandSessions(state([
    session('a', 'running'), session('b', 'idle'), session('c', 'review'), session('d', 'failed'),
    waiting('e'), waiting('q', 'question'), waiting('unknown', null),
  ]), NOW);
  assert.deepEqual(rows.map(r => [r.sessionId, r.status, r.attention]), [['e', 'needs_you', 'approval'], ['q', 'needs_you', 'question']]);
  assert.deepEqual(rows[0], {computerId: 'mbp', sessionId: 'e', provider: 'claude', pairingVersion: 'fixture-v1', title: 'Title e', summary: '', requestId: '', approvalId: '',
    status: 'needs_you', attention: 'approval', updatedAt: NOW - 1000});
});

test('island sessions carry each session provider through to the snapshot', () => {
  const rows = islandSessions(state([
    waiting('c', 'approval', {provider: 'codex', updatedAt: NOW}),
    waiting('a', 'question', {provider: 'claude', updatedAt: NOW - 1000}),
  ]), NOW);
  assert.deepEqual(rows.map(r => [r.sessionId, r.provider]), [['c', 'codex'], ['a', 'claude']]);
  assert.deepEqual(JSON.parse(islandSnapshot(state([waiting('c', 'approval', {provider: 'codex'})]), NOW)).sessions[0].provider, 'codex');
});

test('a list with only running or settled statuses tells native to cancel the island', () => {
  const sample = state([session('a', 'running'), session('b', 'review'), session('c', 'idle')]);
  assert.deepEqual(JSON.parse(islandSnapshot(sample, NOW)), {synced: {mbp: NOW}, sessions: []});
});

test('waiting sessions are newest first; the list is bounded', () => {
  const many = Array.from({length: 20}, (_, i) => waiting(`a${i}`, 'approval', {updatedAt: NOW - i * 1000}));
  const rows = islandSessions(state([...many, waiting('q', 'question', {updatedAt: NOW + 1000})]), NOW);
  assert.equal(rows.length, ISLAND_SESSION_LIMIT);
  assert.deepEqual(rows.slice(0, 3).map(r => r.sessionId), ['q', 'a0', 'a1']);
});

test('only approvals handled by the phone stay off the island', () => {
  const grant = {all: true, classes: [], labels: []};
  const grants = {'mbp/a': grant, 'mbp/b': grant, 'mbp/c': grant, 'mbp/d': {all: false, classes: [], labels: ['Allowed on desktop']}};
  const needsDesktop = waiting('c');
  const details = {'mbp/a': {detail: {session: waiting('a'), pendingApproval: {id: 'ok', command: 'npm test', desktopOnly: false, allowSessionEligible: true, risk: 'medium'}}},
    'mbp/c': {detail: {session: needsDesktop, pendingApproval: {id: 'desktop-approval', command: 'npm test', desktopOnly: true}}}};
  const rows = islandSessions(state([waiting('a'), waiting('b', 'question'), needsDesktop, waiting('d')], {grants, details}), NOW);
  assert.deepEqual(rows.map(r => [r.sessionId, r.summary]), [['b', ''], ['c', 'npm test'], ['d', '']]);
  assert.equal(rows[1].requestId, 'desktop-approval');
  assert.equal(rows[1].approvalId, '');
});

test('the island uses the session title and the current question or command', () => {
  const a = waiting('a', 'approval', {reason: 'The bridge description'});
  const b = waiting('b', null);
  const old = waiting('old', 'approval', {reason: 'Current fallback'});
  const details = {
    'mbp/a': {detail: {session: a, pendingApproval: {id: 'allow-1', command: 'npm test', title: 'Run the tests', desktopOnly: false}}},
    'mbp/b': {detail: {session: b, pendingQuestion: {id: 'question-1', text: 'Use A or B?'}}},
    'mbp/old': {detail: {session: {...old, updatedAt: NOW - 2000}, pendingApproval: {command: 'old command'}}},
  };
  const rows = islandSessions(state([a, b, old], {details, marks: {'mbp/a': {customTitle: '  Refunds   fix '}}}), NOW);
  assert.deepEqual(rows.map(r => [r.title, r.summary]), [['Refunds fix', 'npm test'], ['Title b', 'Use A or B?'], ['Title old', 'Current fallback']]);
  assert.deepEqual(rows.map(r => [r.requestId, r.approvalId]), [['allow-1', 'allow-1'], ['question-1', ''], ['', '']]);
});

test('a computer that stopped answering leaves after the grace period', () => {
  const offline = (syncedAt) => state([], {live: {mbp: live([waiting('a')], {online: false, syncedAt})}});
  assert.equal(islandSessions(offline(NOW - 30_000), NOW).length, 1);
  assert.equal(islandSessions(offline(NOW - ISLAND_OFFLINE_GRACE_MS - 1), NOW).length, 0);
  assert.deepEqual(JSON.parse(islandSnapshot(offline(NOW - ISLAND_OFFLINE_GRACE_MS - 1), NOW)).synced, {});
});

test('nothing is mirrored until every computer has been read once', () => {
  assert.equal(islandReady({...state([]), loaded: false}), false);
  assert.equal(islandReady(state([], {live: {mbp: live([], {checkedAt: 0})}})), false);
  assert.equal(islandReady(state([])), true);
  assert.equal(islandReady({loaded: true, computers: [], live: {}, marks: {}, grants: {}, details: {}}), true);
});
