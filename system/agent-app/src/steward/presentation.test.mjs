import test from 'node:test';
import assert from 'node:assert/strict';
import {ago, attentionAction, attentionLine, feedHeadline, feedRows, groupSessions, modelChoices, modelPillLabel, numberWord, rowDetail, syncedLine} from './presentation.ts';

const session = (id, status, extra = {}) => ({computerId: 'mbp', computerName: 'MacBook Pro', session: {
  id, provider: 'codex', title: id, project: 'payments-api', cwd: '', branch: '', worktree: '', status, attentionKind: null, reason: '', summary: '',
  updatedAt: 0, model: '', reasoningEffort: '', speed: '', diffStat: null, testSummary: '', prLabel: '', prUrl: '', ...extra}});

const sample = [
  session('a', 'needs_you', {attentionKind: 'approval', provider: 'claude', reason: 'Claude Code wants to run a database migration.', updatedAt: 2}),
  session('b', 'needs_you', {attentionKind: 'question', reason: 'Codex has a question about the usage charts', updatedAt: 3}),
  session('c', 'running'), session('d', 'running'), session('e', 'running'),
  session('f', 'review', {prLabel: 'PR #482', testSummary: '128 passed'}), session('g', 'review'),
  session('h', 'idle'),
];

test('Feed card headline and lines read like Direction A', () => {
  const groups = groupSessions(sample);
  assert.equal(feedHeadline(groups), 'Two agents need you.');
  assert.deepEqual(groups.needsYou.map(s => s.session.id), ['b', 'a']);
  assert.equal(attentionLine(groups.needsYou[1]), 'Claude Code wants to run a database migration.');
  assert.equal(attentionLine(groups.needsYou[0]), 'Codex has a question about the usage charts.');
  assert.equal(attentionAction(groups.needsYou[0].session), 'Answer');
  assert.equal(attentionAction(groups.needsYou[1].session), 'Approve');
  assert.equal(feedHeadline(groupSessions([session('x', 'needs_you')])), 'One agent needs you.');
  assert.equal(feedHeadline(groupSessions([session('x', 'running')])), 'One agent is working.');
  assert.equal(feedHeadline(groupSessions([])), 'All quiet.');
});

test('Feed shows up to two failed sessions with Failed labels when there is no approval or question', () => {
  const failures = [session('older', 'failed'), session('newest', 'failed', {updatedAt: 6}), session('second', 'failed', {updatedAt: 5})];
  const groups = groupSessions([...failures, session('working', 'running')]);
  assert.equal(feedHeadline(groupSessions([failures[0]])), 'One session failed');
  assert.equal(feedHeadline(groups), 'Three sessions failed');
  assert.deepEqual(feedRows(groups).map(({session}) => [session.id, attentionAction(session)]), [['newest', 'Failed'], ['second', 'Failed']]);
  const mixed = groupSessions([...sample, ...failures]);
  assert.equal(feedHeadline(mixed), 'Two agents need you.');
  assert.deepEqual(feedRows(mixed).map(({session}) => session.id), ['b', 'a']);
});

test('the composer model label shortens Claude names and only includes Fast', () => {
  assert.equal(modelPillLabel('claude', 'Claude Opus 5.5', 'high', 'standard'), 'Opus 5.5 · High');
  assert.equal(modelPillLabel('claude', 'Claude Sonnet 5.5', 'high', ''), 'Sonnet 5.5 · High');
  assert.equal(modelPillLabel('claude', 'claude-opus-5-5', '', 'standard'), 'Opus 5.5');
  assert.equal(modelPillLabel('codex', 'gpt-6.2-sol', 'high', 'fast'), 'gpt-6.2-sol · High · Fast');
});

test('the Model sheet keeps Codex 6.2 and 6.1 plus the actual and selected models', () => {
  const models = ['gpt-5.6-luna', 'gpt-5.6-sol', 'gpt-6.0-sol', 'gpt-6-sol', 'gpt-6.1-terra', 'gpt-6.2-sol']
    .map(id => ({id, label: id, detail: ''}));
  assert.deepEqual(modelChoices('codex', models, 'gpt-5.6-luna', 'gpt-6.0-luna').map(({id}) => id),
    ['gpt-5.6-luna', 'gpt-6.1-terra', 'gpt-6.2-sol', 'gpt-6.0-luna']);
  assert.deepEqual(modelChoices('claude', [{id: 'opus', label: 'Claude Opus 5.5', detail: 'Default'}], 'opus', 'opus'),
    [{id: 'opus', label: 'Opus 5.5', detail: 'Default'}]);
});

test('rows, times and sync line', () => {
  assert.equal(rowDetail(sample[5]), 'payments-api · PR #482 · 128 passed');
  assert.equal(rowDetail(session('r', 'running', {summary: 'xcodebuild test 214/380'})), 'payments-api · xcodebuild test 214/380');
  const now = Date.UTC(2026, 10, 30, 9, 42);
  assert.equal(ago(now - 20_000, now), 'Just now');
  assert.equal(ago(now - 2 * 60_000, now), '2 min');
  assert.equal(ago(now - 12 * 60_000, now, 'short'), '12m');
  assert.equal(ago(now - 3 * 3600_000, now, 'short'), '3h');
  assert.equal(ago(0, now), '');
  assert.equal(numberWord(2), 'Two');
  assert.equal(numberWord(12), '12');
  assert.match(syncedLine(new Date(2026, 10, 30, 9, 42).getTime(), ['MacBook Pro', 'Mac Studio']), /^Synced 9:42 · MacBook Pro, Mac Studio$/);
});
