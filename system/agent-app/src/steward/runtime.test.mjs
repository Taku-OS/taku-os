import test from 'node:test';
import {fixtureAuth} from './test/bridgeAuth.mjs';
import assert from 'node:assert/strict';
import {BridgeClient, BridgeError} from './client.ts';
import {islandSessions} from './island.ts';
import {StewardRuntime, candidateUrls, parseStoredComputers} from './runtime.ts';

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
  const notified = [], cancelled = [], resolved = [], mirrored = [], streams = [];
  let saved = JSON.stringify(stored);
  const steward = new StewardRuntime({
    readComputers: async () => saved,
    writeComputers: async json => { saved = json; },
    makeClient: (baseUrl, token) => new BridgeClient(baseUrl, token, net.fetchImpl, 500, fixtureAuth),
    openStream: (url, headers, handlers) => { const s = {url, headers, handlers, closed: false, close() { s.closed = true; }}; streams.push(s); return s; },
    notify: (trigger, computerId) => notified.push({trigger, computerId}),
    cancelNotification: (computerId, sessionId, request) => {
      const key = `${computerId}/${sessionId}`;
      cancelled.push(key);
      if (request) resolved.push([key, request]);
    },
    mirror: computers => mirrored.push(computers),
    now,
  });
  return {steward, net, notified, cancelled, resolved, mirrored, streams, saved: () => JSON.parse(saved)};
}

const mbp = {computerId: 'mbp', name: 'MacBook Pro', token: 'secret', urls: ['http://mbp.local:47928'], lastUrl: 'http://mbp.local:47928'};
const sessions = list => ({computer: {computerId: 'mbp', name: 'MacBook Pro'}, sessions: list});

test('starting loads paired computers, mirrors them natively and opens one stream each', async t => {
  const {steward, mirrored, streams} = runtime({stored: [mbp], routes: {'http://mbp.local:47928': {'GET /api/sessions': sessions([{id: 's1', status: 'running'}])}}});
  t.after(() => steward.stop());
  await steward.start();
  await steward.refresh('mbp');
  assert.equal(steward.state.loaded, true);
  assert.deepEqual(mirrored.at(-1), [{computerId: 'mbp', name: 'MacBook Pro', token: 'secret', pairedUrl: mbp.lastUrl, urls: [mbp.lastUrl]}]);
  assert.equal(streams.length, 1);
  assert.equal(streams[0].url, 'http://mbp.local:47928/api/events');
  assert.equal(streams[0].headers.Authorization, 'Taku1 fixture GET /api/events');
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

test('LAN pairing never sends credentials to loopback or discovered addresses', async t => {
  const loopback = 'http://127.0.0.1:47928';
  const {steward, net, mirrored} = runtime({stored: [{...mbp, lastUrl: loopback, urls: [mbp.lastUrl, loopback]}],
    routes: {[mbp.lastUrl]: {down: true}, [loopback]: {'GET /api/info': {computerId: 'mbp'}}}});
  t.after(() => steward.stop());
  await steward.start();
  await assert.rejects(steward.refresh('mbp'));
  assert.deepEqual(mirrored.at(-1)[0].urls, [mbp.lastUrl]);
  assert.ok(net.calls.every(call => call.url.startsWith(mbp.lastUrl) && !call.headers.Authorization));
});

test('a loopback peer with the right public id and no proof receives no credentials', async t => {
  const url = 'http://127.0.0.1:47928';
  const {steward, net} = runtime({stored: [{...mbp, pairedUrl: url}], routes: {[url]: {'GET /api/info': {computerId: 'mbp'}}}});
  t.after(() => steward.stop());
  await steward.start();
  await assert.rejects(steward.refresh('mbp'), {code: 'WRONG_ENVIRONMENT'});
  assert.ok(net.calls.length);
  assert.ok(net.calls.every(call => call.url.startsWith(url + '/api/info?') && !call.headers.Authorization));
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
  assert.equal(approve.headers.Authorization, 'Taku1 fixture POST /api/sessions/s1/approve');
  assert.ok(cancelled.includes('mbp/s1'));
  await steward.send('mbp', 's1', {text: 'Use exponential backoff', images: [{mime: 'image/jpeg', data: 'AAA'}], model: 'gpt-6.2-sol', reasoningEffort: 'high', speed: 'fast'});
  assert.deepEqual(net.calls.find(c => c.url.endsWith('/message')).body,
    {text: 'Use exponential backoff', images: [{mime: 'image/jpeg', data: 'AAA'}], model: 'gpt-6.2-sol', reasoningEffort: 'high', speed: 'fast'});
});

test('pairing saves the computer with its addresses and the bridge error codes survive', async t => {
  const {steward, saved} = runtime({routes: {'http://127.0.0.1:47928': {'GET /api/sessions': sessions([])}}});
  t.after(() => steward.stop());
  await steward.start();
  await steward.addComputer('http://127.0.0.1:47928', {token: 'tok', computer: {computerId: 'mbp', name: 'MacBook Pro', os: 'macOS', agents: [],
    version: '1', pairingActive: false, lanUrls: ['http://mbp.local:47928'], location: 'Office'}, projects: []});
  assert.equal(saved()[0].pairedUrl, 'http://127.0.0.1:47928');
  assert.deepEqual(candidateUrls(saved()[0]), ['http://127.0.0.1:47928']);
  assert.deepEqual(parseStoredComputers('{"bad":1}'), []);
  const client = new BridgeClient('http://x', 't', async () => ({ok: false, status: 409, text: async () => '{"error":{"code":"INVALID_CODE","message":"Wrong code"}}'}));
  await assert.rejects(client.pair('000000', 'Pixel'), error => error.code === 'INVALID_CODE' && error.message === 'Wrong code' && error.status === 409);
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
  assert.deepEqual(detail.messages[0].images[0], {uri: mbp.lastUrl + image, headers: {Authorization: 'Taku1 fixture GET ' + image}});
});

test('USB pairing saves only an mDNS alias that proved it owns the pairing secret', async t => {
  const usb = 'http://127.0.0.1:47928';
  const wrong = 'http://wrong.local:47928';
  const {steward, net, saved} = runtime({routes: {[usb]: {'GET /api/sessions': sessions([])},
    [wrong]: {'GET /api/info': {computerId: 'mbp'}}, [mbp.lastUrl]: {'GET /api/sessions': sessions([])}}});
  t.after(() => steward.stop());
  await steward.start();
  await steward.addComputer(usb, {token: 'test-secret', computer: {computerId: 'mbp', agents: [], lanUrls: [wrong, mbp.lastUrl]}});
  assert.deepEqual(candidateUrls(saved()[0]), [mbp.lastUrl, usb]);
  assert.ok(net.calls.filter(c => c.url.startsWith(wrong)).every(c => !c.headers.Authorization));
});

test('unpair clears cards, drafts, grants and queued work only for that pairing', async t => {
  const {steward, resolved, mirrored} = runtime({stored: [mbp], routes: {[mbp.lastUrl]: {'GET /api/sessions': sessions([{id: 's', status: 'idle'}])}}});
  t.after(() => steward.stop());
  await steward.start();
  await steward.refresh('mbp');
  steward.saveDraft('mbp', 's', 'old');
  const slices = ['marks', 'choices', 'grants', 'outbox', 'details', 'delivery', 'autoApproved', 'resurfaced'];
  for (const slice of slices) steward.store.setState({[slice]: {'mbp/s': {}, 'other/s': {}}});
  await steward.removeComputer('mbp');
  assert.deepEqual(resolved, [['mbp/s', true]]);
  assert.deepEqual(mirrored.at(-1), []);
  assert.equal(steward.draft('mbp', 's'), '');
  for (const slice of slices) assert.deepEqual(Object.keys(steward.state[slice]), ['other/s']);
});
