import test from 'node:test';
import {fixtureClient} from './test/bridgeAuth.mjs';
import assert from 'node:assert/strict';
import {BridgeError} from './client.ts';
import {islandReady, islandSessions, islandSnapshot} from './island.ts';
import {StewardRuntime, parseStoredComputers} from './runtime.ts';

/** A fake bridge per base URL: routes answer JSON, `down` hosts refuse to connect. */
function bridges(routes) {
  const calls = [];
  const fetchImpl = async (url, init) => {
    calls.push({url, method: init.method, headers: init.headers, body: init.body ? JSON.parse(init.body) : undefined});
    const base = Object.keys(routes).find(prefix => url.startsWith(prefix));
    const host = base && routes[base];
    if (!host || host.down) throw new TypeError('Network request failed');
    const path = url.slice(base.length);
    const answer = host[`${init.method} ${path.split('?')[0]}`] ?? (path.split('?')[0] === '/api/info' ? {computerId: 'mbp', proof: 'paired-proof'} : null);
    if (!answer) return {ok: false, status: 404, text: async () => JSON.stringify({error: {code: 'NOT_FOUND', message: 'no route'}})};
    const value = typeof answer === 'function' ? answer(init.body ? JSON.parse(init.body) : undefined) : answer;
    return {ok: (value.status ?? 200) < 300, status: value.status ?? 200, text: async () => JSON.stringify(value.json ?? value)};
  };
  return {calls, fetchImpl};
}

function runtime({stored = [], routes = {}, now = () => Date.UTC(2026, 10, 30, 9, 42)} = {}) {
  const net = bridges(routes);
  const notified = [], cancelled = [], resolved = [], streams = [];
  let saved = stored;
  const openStream = (url, handlers) => { const s = {url, handlers, closed: false, close() { s.closed = true; }}; streams.push(s); return s; };
  const steward = new StewardRuntime({
    readComputers: async () => saved,
    removeComputer: async id => { saved = saved.filter(c => c.computerId !== id); },
    makeClient: computer => fixtureClient(saved.find(c => c.computerId === computer.computerId).lastUrl, net.fetchImpl, openStream),
    notify: (trigger, computerId) => notified.push({trigger, computerId}),
    cancelNotification: (computerId, sessionId, request) => {
      const key = `${computerId}/${sessionId}`;
      cancelled.push(key);
      if (request) resolved.push([key, request]);
    },
    now,
  });
  return {steward, net, notified, cancelled, resolved, streams, replace: next => { saved = next; }};
}

const mbp = {computerId: 'mbp', name: 'MacBook Pro', version: 'fixture-v1', lastUrl: 'http://mbp.local:47928'};
const sessions = list => ({computer: {computerId: 'mbp', name: 'MacBook Pro'}, sessions: list});

test('starting reads native pairings and opens one stream each', async t => {
  const {steward, streams} = runtime({stored: [mbp], routes: {'http://mbp.local:47928': {'GET /api/sessions': sessions([{id: 's1', status: 'running'}])}}});
  t.after(() => steward.stop());
  await steward.start();
  await steward.refresh('mbp');
  assert.equal(steward.state.loaded, true);
  assert.equal(steward.computer('mbp').version, 'fixture-v1');
  assert.equal(streams.length, 1);
  assert.equal(streams[0].url, 'http://mbp.local:47928/api/events');
  assert.equal(steward.state.live.mbp.online, true);
  assert.deepEqual(steward.scopedSessions().map(s => [s.computerName, s.session.id]), [['MacBook Pro', 's1']]);
});

test('notification triggers interrupt once per event, only for the four kinds and never when stale', async t => {
  const now = Date.UTC(2026, 10, 30, 9, 42);
  let pending = 'ap-1';
  const {steward, notified} = runtime({stored: [mbp], now: () => now, routes: {[mbp.lastUrl]: {
    'GET /api/sessions': sessions([]),
    'GET /api/sessions/s1': () => ({session: {id: 's1', status: pending ? 'needs_you' : 'idle'},
      pendingApproval: pending ? {id: pending} : null}),
  }}});
  t.after(() => steward.stop());
  await steward.start();
  const trigger = (extra) => steward.onEvent('mbp', {event: 'notification_trigger', id: '', data: JSON.stringify({
    createdAt: new Date(now).toISOString(), eventId: 'e1', approvalId: 'ap-1', kind: 'approval_requested', sessionId: 's1', provider: 'claude', computerName: 'MacBook Pro', project: 'billing-service',
    title: 'Add idempotency keys', body: 'Claude Code wants to run npx prisma migrate dev.', ...extra})});
  trigger();
  trigger();
  trigger({eventId: 'e2', kind: 'session_running'});
  trigger({eventId: 'e3', createdAt: new Date(now - 60 * 60_000).toISOString()});
  await new Promise(resolve => setImmediate(resolve));
  pending = 'ap-2';
  trigger({eventId: 'replaced'});
  await new Promise(resolve => setImmediate(resolve));
  pending = null;
  trigger({eventId: 'resolved'});
  trigger({eventId: 'no-date', createdAt: null});
  await new Promise(resolve => setImmediate(resolve));
  steward.onEvent('mbp', {event: 'message', id: '', data: JSON.stringify({type: 'notification_trigger', data: {createdAt: new Date(now).toISOString(), eventId: 'e4', kind: 'review_ready', sessionId: 's2'}})});
  assert.deepEqual(notified.map(n => [n.computerId, n.trigger.eventId, n.trigger.primaryAction.label]),
    [['mbp', 'e1', 'Approve once'], ['mbp', 'e4', 'Review diff']]);
});

test('an answered approval removes its lock-screen card and island request', async t => {
  let status = 'needs_you';
  const {steward, cancelled, resolved} = runtime({stored: [mbp], routes: {'http://mbp.local:47928': {
    'GET /api/sessions': () => sessions([{id: 's1', status, attentionKind: 'approval'}]),
  }}});
  t.after(() => steward.stop());
  await steward.start();
  await steward.refresh('mbp');
  assert.deepEqual(cancelled, []);
  status = 'running';
  await steward.refresh('mbp');
  assert.deepEqual(cancelled, ['mbp/s1']);
  assert.deepEqual(resolved, [['mbp/s1', true]]);
});

test('an approval already waiting at startup gets its exact command and action without an event', async t => {
  const row = {id: 's1', title: 'Fix the markdown preview', status: 'needs_you', attentionKind: 'approval', updatedAt: '2026-11-30T09:42:00Z'};
  const {steward, cancelled, resolved} = runtime({stored: [mbp], routes: {[mbp.lastUrl]: {
    'GET /api/sessions': sessions([row]),
    'GET /api/sessions/s1': {session: row, pendingApproval: {id: 'approval-1', command: 'npm test', desktopOnly: false}},
    'POST /api/sessions/s1/approve': {ok: true},
  }}});
  t.after(() => steward.stop());
  await steward.start();
  await steward.refresh('mbp');
  await new Promise(resolve => setImmediate(resolve));
  assert.deepEqual(islandSessions(steward.state, Date.UTC(2026, 10, 30, 9, 42)).map(s => [s.title, s.summary, s.approvalId]),
    [['Fix the markdown preview', 'npm test', 'approval-1']]);
  const release = steward.watch('mbp', 's1');
  t.after(release);
  assert.deepEqual(cancelled, ['mbp/s1']);
  assert.deepEqual(resolved, []);
  await steward.approve('mbp', 's1', 'allow_once', 'approval-1');
  assert.deepEqual(resolved, [['mbp/s1', 'approval-1']]);
});

test('a computer that answers nothing is offline with its last list, never replaced', async t => {
  const routes = {'http://mbp.local:47928': {'GET /api/sessions': sessions([{id: 's1', status: 'running'}])}};
  const {steward} = runtime({stored: [mbp], routes});
  t.after(() => steward.stop());
  await steward.start();
  await steward.refresh('mbp');
  routes['http://mbp.local:47928'] = {down: true};
  await assert.rejects(steward.refresh('mbp'), error => error instanceof BridgeError && error.code === 'UNREACHABLE');
  assert.equal(steward.state.live.mbp.online, false);
  assert.deepEqual(steward.state.live.mbp.sessions.map(s => s.id), ['s1']);
});

test('approve submits only the displayed approval, posts allow_once and clears the card', async t => {
  const {steward, net, cancelled} = runtime({stored: [mbp], routes: {'http://mbp.local:47928': {
    'GET /api/sessions': sessions([]),
    'GET /api/sessions/s1': {session: {id: 's1', status: 'needs_you'}, pendingApproval: {id: 'ap-7', command: 'npx prisma migrate dev'}},
    'POST /api/sessions/s1/approve': {ok: true},
    'POST /api/sessions/s1/message': {ok: true},
  }}});
  t.after(() => steward.stop());
  await steward.start();
  await assert.rejects(steward.approve('mbp', 's1', 'allow_once'), {code: 'NO_PENDING_APPROVAL'});
  await steward.approve('mbp', 's1', 'allow_once', 'ap-7');
  assert.ok(!net.calls.some(call => call.url.endsWith('/sessions/s1')));
  const approve = net.calls.find(c => c.url.endsWith('/approve'));
  assert.deepEqual(approve.body, {approvalId: 'ap-7', decision: 'allow_once'});
  assert.ok(cancelled.includes('mbp/s1'));
  await steward.send('mbp', 's1', {text: 'Use exponential backoff', images: [{mime: 'image/jpeg', data: 'AAA'}], model: 'gpt-6.2-sol', reasoningEffort: 'high', speed: 'fast'});
  assert.deepEqual(net.calls.find(c => c.url.endsWith('/message')).body,
    {text: 'Use exponential backoff', images: [{mime: 'image/jpeg', data: 'AAA'}], model: 'gpt-6.2-sol', reasoningEffort: 'high', speed: 'fast'});
});

test('native pairing projections deduplicate computers without retaining credentials', () => {
  const result = parseStoredComputers([{...mbp, token: 'legacy'}, {...mbp, relay: true, version: 'v2'}]);
  assert.equal(result.length, 1);
  assert.equal(result[0].relay, true);
  assert.equal(result[0].version, 'v2');
  assert.ok(!Object.hasOwn(result[0], 'token'));
});

test('stale approval refreshes and never submits the replacement', async t => {
  const image = '/api/sessions/s1/images/' + 'a'.repeat(24);
  const {steward, net} = runtime({stored: [mbp], routes: {[mbp.lastUrl]: {
    'GET /api/sessions': sessions([]),
    'GET /api/sessions/s1': {session: {id: 's1'}, messages: [{images: [{url: image}]}], pendingApproval: {id: 'B'}},
    'POST /api/sessions/s1/approve': {status: 409},
  }}});
  t.after(() => steward.stop());
  await steward.start();
  await assert.rejects(steward.approve('mbp', 's1', 'allow_once', 'A'), {code: 'STALE_APPROVAL'});
  assert.deepEqual(net.calls.filter(call => call.method === 'POST').map(call => call.body.approvalId), ['A']);
  const [{detail}] = Object.values(steward.state.details);
  assert.equal(detail.pendingApproval.id, 'B');
  assert.deepEqual(detail.messages[0].images[0], {uri: 'content://fixture' + image});
});

test('changing the native pairing generation drops an old stream and cached approval', async t => {
  const {steward, replace, streams} = runtime({stored: [mbp], routes: {[mbp.lastUrl]: {'GET /api/sessions': sessions([])}}});
  t.after(() => steward.stop());
  await steward.start();
  await steward.refresh('mbp');
  steward.store.setState({grants: {'mbp/s': {all: true, classes: [], labels: []}}});
  replace([{...mbp, version: 'fixture-v2'}]);
  await steward.syncPairings();
  assert.equal(streams[0].closed, true);
  assert.deepEqual(steward.state.grants, {});
  assert.equal(steward.computer('mbp').version, 'fixture-v2');
});

test('losing the Relay account keeps the LAN rows and sync time in the island snapshot', async t => {
  const relay = {computerId: 'relay', name: 'Relay desktop', version: 'relay-v1', relay: true, lastUrl: 'https://relay.example.com'};
  const now = Date.UTC(2026, 10, 30, 9, 42);
  const {steward, replace, resolved} = runtime({stored: [mbp, relay], now: () => now, routes: {
    [mbp.lastUrl]: {'GET /api/sessions': sessions([{id: 'lan-task', status: 'needs_you', attentionKind: 'question'}])},
    [relay.lastUrl]: {'GET /api/sessions': sessions([{id: 'relay-task', status: 'needs_you', attentionKind: 'question'}])},
  }});
  t.after(() => steward.stop());
  await steward.start();
  await Promise.all([steward.refresh('mbp'), steward.refresh('relay')]);
  assert.equal(islandReady(steward.state), true);
  const before = JSON.parse(islandSnapshot(steward.state, now));
  assert.equal(before.sessions.length, 2);

  const pending = Promise.withResolvers();
  replace(pending.promise);
  const refresh = steward.syncPairings(true);
  assert.deepEqual(steward.state.computers.map(c => c.computerId), ['mbp']);
  assert.equal(steward.state.live.relay, undefined);
  replace([mbp]); pending.resolve([mbp]);
  await refresh;
  assert.equal(islandReady(steward.state), true);
  assert.deepEqual(JSON.parse(islandSnapshot(steward.state, now)), {
    synced: {mbp: before.synced.mbp},
    sessions: before.sessions.filter(row => row.computerId === 'mbp'),
  });
  assert.deepEqual(resolved, [['relay/relay-task', true]]);
});

test('unpair clears cards, drafts, grants and queued work only for that pairing', async t => {
  const {steward, resolved} = runtime({stored: [mbp], routes: {[mbp.lastUrl]: {'GET /api/sessions': sessions([{id: 's', status: 'idle'}])}}});
  t.after(() => steward.stop());
  await steward.start();
  await steward.refresh('mbp');
  steward.saveDraft('mbp', 's', 'old');
  const slices = ['marks', 'choices', 'grants', 'outbox', 'details', 'delivery', 'autoApproved', 'resurfaced'];
  for (const slice of slices) steward.store.setState({[slice]: {'mbp/s': {}, 'other/s': {}}});
  await steward.removeComputer('mbp');
  assert.deepEqual(resolved, [['mbp/s', true]]);
  assert.deepEqual(steward.state.computers, []);
  assert.equal(steward.draft('mbp', 's'), '');
  for (const slice of slices) assert.deepEqual(Object.keys(steward.state[slice]), ['other/s']);
});
