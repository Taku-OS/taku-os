import test from 'node:test';
import assert from 'node:assert/strict';
import {
  compactModelName, fullModelName, normalizeBaseUrl, parseDetail, parseHunk, parseInfo, parsePairingQr, parseProjects, parseSessions, parseTrigger, statusOf,
} from './contract.ts';

test('session lists keep the bridge fields and survive missing ones', () => {
  const [full, bare] = parseSessions({sessions: [
    {id: 's1', provider: 'claude', title: 'Add idempotency keys to invoice webhooks', project: 'billing-service', branch: 'feat/idempotency-keys',
      status: 'needs_you', attentionKind: 'approval', reason: 'Claude Code wants to run a database migration.', updatedAt: '2026-11-30T09:40:00Z',
      model: 'gpt-6.2-sol', reasoningEffort: 'high', speed: 'standard', diffStat: {files: 4, added: 184, removed: 42}, prLabel: 'PR #482', prUrl: 'https://github.com/o/r/pull/482'},
    {id: 's2'},
    {title: 'no id'},
  ]});
  assert.equal(full.provider, 'claude');
  assert.equal(full.status, 'needs_you');
  assert.equal(full.attentionKind, 'approval');
  assert.deepEqual(full.diffStat, {files: 4, added: 184, removed: 42});
  assert.equal(full.updatedAt, Date.parse('2026-11-30T09:40:00Z'));
  assert.equal(full.prUrl, 'https://github.com/o/r/pull/482');
  assert.equal(bare.provider, 'codex');
  assert.equal(bare.status, 'idle');
  assert.equal(bare.attentionKind, null);
  assert.equal(bare.diffStat, null);
});

test('only an attention session carries an attention kind, and statuses normalise', () => {
  const [running] = parseSessions([{id: 'x', status: 'running', attentionKind: 'approval'}]);
  assert.equal(running.attentionKind, null);
  assert.equal(statusOf('needs-you'), 'needs_you');
  assert.equal(statusOf('ready_to_review'), 'review');
  assert.equal(statusOf('nonsense'), 'idle');
});

test('a plain http PR link is not offered as a link', () => {
  const [session] = parseSessions([{id: 'x', prUrl: 'http://example.com/pr/1'}]);
  assert.equal(session.prUrl, '');
});

test('session detail reads approvals, questions, capabilities and both hunk shapes', () => {
  const detail = parseDetail({
    session: {id: 's1', provider: 'codex', status: 'review'},
    messages: [{id: 'm1', role: 'user', text: 'Add backoff', images: [{mime: 'image/png', data: 'AAAA'}]}, {id: 'm2', role: 'assistant', content: [{type: 'text', text: 'Done.'}]}, {id: 'm3', role: 'assistant', text: ''}],
    pendingApproval: {id: 'a1', command: ['npx', 'prisma', 'migrate', 'dev'], detail: 'Writes prisma/migrations'},
    pendingQuestion: {id: 'q1', text: 'Keep Recharts?', options: [{id: 'keep', label: 'Keep Recharts'}, 'Move to visx'], multiSelect: false},
    diff: {branch: 'fix/webhook-retry', baseBranch: 'main', files: [
      {path: 'src/webhooks/retry.ts', hunks: ['@@ -12,3 +12,4 @@ deliver(event)\n const res = await post(url);\n-if (!res.ok) throw new Error();\n+if (res.ok) return done();\n+retry();\n']},
      {path: 'b.ts', added: 1, removed: 0, hunks: [{header: '@@ -1,1 +1,2 @@', lines: [{kind: 'context', text: 'a'}, {kind: 'add', text: 'b'}]}]},
    ]},
    capabilities: {models: ['gpt-6.2-sol'], reasoningEfforts: ['low', 'medium', 'high', 'xhigh'], speeds: ['standard', 'fast']},
  });
  assert.equal(detail.messages.length, 2);
  assert.equal(detail.messages[0].images[0].uri, 'data:image/png;base64,AAAA');
  assert.equal(detail.messages[1].text, 'Done.');
  assert.equal(detail.pendingApproval.desktopOnly, true);
  assert.equal(detail.pendingApproval.command, 'npx prisma migrate dev');
  assert.deepEqual(detail.pendingQuestion.options.map(o => o.id), ['keep', 'Move to visx']);
  const [retry, other] = detail.diff.files;
  assert.equal(retry.added, 2);
  assert.equal(retry.removed, 1);
  assert.deepEqual(retry.hunks[0].lines.map(l => [l.kind, l.oldLine, l.newLine]),
    [['context', 12, 12], ['del', 13, null], ['add', null, 13], ['add', null, 14]]);
  assert.equal(other.hunks[0].lines[1].newLine, 2);
  assert.deepEqual(detail.capabilities.reasoningEfforts.map(e => e.label), ['Low', 'Medium', 'High', 'Extra high']);
  // Speeds and permission modes carry no explanatory sub-line; Fast reads by its bolt instead.
  assert.deepEqual(detail.capabilities.speeds.map(e => [e.label, e.detail]), [['Standard', ''], ['Fast', '']]);
});

test('hunk lines from raw patches drop the no-newline marker', () => {
  const hunk = parseHunk('@@ -1 +1 @@\n-a\n+b\n\\ No newline at end of file\n');
  assert.deepEqual(hunk.lines.map(l => l.kind), ['del', 'add']);
});

test('only the four interrupting event kinds become notification triggers', () => {
  const base = {eventId: 'e1', sessionId: 's1', provider: 'claude', computerName: 'MacBook Pro', project: 'billing-service', body: 'Wants to run a migration.'};
  assert.equal(parseTrigger({...base, kind: 'approval_requested'}).primaryAction.id, 'open_session');
  assert.equal(parseTrigger({...base, kind: 'approval_requested', approvalId: 'a1'}).primaryAction.label, 'Approve once');
  assert.equal(parseTrigger({...base, kind: 'approval_requested', approvalId: 'a1', desktopOnly: true}).primaryAction.id, 'open_session');
  assert.equal(parseTrigger({...base, kind: 'review_ready'}).primaryAction.label, 'Review diff');
  assert.equal(parseTrigger({...base, kind: 'question_asked'}).secondaryAction.label, 'Open session');
  assert.equal(parseTrigger({...base, kind: 'question_asked', questionId: 'q1'}).requestId, 'q1');
  assert.equal(parseTrigger({...base, kind: 'run_failed', primaryAction: {id: 'open_session', label: 'See what happened'}}).primaryAction.label, 'See what happened');
  for (const kind of ['session_running', 'running_summary', '', undefined]) assert.equal(parseTrigger({...base, kind}), null);
  assert.equal(parseTrigger({...base, kind: 'approval_requested', eventId: ''}), null);
});

test('bridge info, projects and pairing addresses', () => {
  const info = parseInfo({computerId: 'mbp', name: 'MacBook Pro', os: 'macOS', pairingActive: true,
    agents: ['codex', {provider: 'claude', signedIn: false, detail: 'Finishing setup'}, 'codex'], lanUrls: ['http://mbp.local:47928', 'ftp://nope']});
  assert.deepEqual(info.agents.map(a => [a.provider, a.signedIn]), [['codex', true], ['claude', false]]);
  assert.deepEqual(info.lanUrls, ['http://mbp.local:47928']);
  assert.deepEqual(parseProjects({projects: [{path: '/Users/me/billing-service', shared: false}, {id: 'web', name: 'web-dashboard'}]})
    .map(p => [p.id, p.name, p.shared]), [['/Users/me/billing-service', 'billing-service', false], ['web', 'web-dashboard', true]]);
  assert.equal(normalizeBaseUrl('macbook-pro.local'), 'http://macbook-pro.local:47928');
  assert.equal(normalizeBaseUrl('http://192.168.1.4:5000/api/info'), 'http://192.168.1.4:5000');
  assert.equal(normalizeBaseUrl(''), '');
  assert.deepEqual(parsePairingQr('taku-bridge://pair?url=http%3A%2F%2Fmbp.local%3A47928&code=482913'), {baseUrl: 'http://mbp.local:47928', code: '482913'});
  assert.deepEqual(parsePairingQr('{"url":"http://127.0.0.1:47928","code":"482 913"}'), {baseUrl: 'http://127.0.0.1:47928', code: '482913'});
  assert.equal(parsePairingQr('https://example.com'), null);
});

test('bridge image paths belong to the displayed session, including image-only messages', () => {
  const id = 'codex:one';
  const url = '/api/sessions/codex%3Aone/images/' + 'a'.repeat(24);
  const detail = parseDetail({session: {id}, messages: [
    {images: [{url}]}, {text: 'Screenshot', images: [{url}]},
    ...[url.replace('one', 'two'), url + '/..', 'https://other/inbox.png'].map(url => ({images: [{url}]})),
  ]});
  assert.deepEqual(detail.messages.map(m => [m.text, m.images]), [['', [{uri: url}]], ['Screenshot', [{uri: url}]]]);
});

test('worktree names and booleans survive session and diff parsing', () => {
  for (const worktree of [true, false, 'feature-one']) {
    const detail = parseDetail({session: {id: 'one', worktree}, diff: {worktree, files: []}});
    assert.equal(detail.session.worktree, worktree);
    assert.equal(detail.diff.worktree, worktree);
  }
});

test('the Model sheet keeps full model names while the composer pill shortens Claude', () => {
  assert.equal(fullModelName('Claude Opus 5.5'), 'Claude Opus 5.5');
  assert.equal(fullModelName('claude-sonnet-5-5'), 'Claude Sonnet 5.5');
  assert.equal(fullModelName('claude-haiku-5-5-20261001'), 'Claude Haiku 5.5');
  assert.equal(fullModelName('GPT-6.2-Sol'), 'GPT-6.2-Sol');
  assert.equal(compactModelName('Claude Opus 5.5'), 'Opus 5.5');
  assert.equal(compactModelName('claude-opus-5-5'), 'Opus 5.5');
});
