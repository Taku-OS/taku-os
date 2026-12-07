// My projects v4: Needs you + Recent + Settled, the phone-side marks (name, unread, settled) and
// how a settled session comes back on its own.
import test from 'node:test';
import {fixtureAuth} from './test/bridgeAuth.mjs';
import assert from 'node:assert/strict';
import {BridgeClient} from './client.ts';
import {StewardRuntime, parseStoredMarks} from './runtime.ts';
import {
  PANEL_HEIGHTS, TILE, approvalMeta, clampTrayOffset, cleanTitle, needDot, needKind, needLine, panelZones, settledLabel, shouldResurface, showBottomFade,
  panelFeedbackBottom, swipeClaims, swipeRelease, zoneHeights, UNDO_HEIGHT,
} from './presentation.ts';
import {rowPanHandlers} from './rowGesture.ts';
import {departures, liveDepartures, MOTION, playMotion, withLeaving} from './motionPlan.ts';

const scoped = (id, status, extra = {}, mark) => ({computerId: 'mbp', computerName: 'MacBook Pro', mark, session: {
  id, provider: 'codex', title: id, project: 'payments-api', cwd: '', branch: '', worktree: '', status, attentionKind: null, reason: '', summary: '',
  updatedAt: 0, model: '', reasoningEffort: '', speed: '', diffStat: null, testSummary: '', prLabel: '', prUrl: '', ...extra}});

test('interrupted motion settles, while a replaced motion cannot settle the new one', () => {
  const active = {current: null};
  const completions = [];
  const animation = () => {
    let onEnd;
    return {start: finish => { onEnd = finish; }, stop: () => onEnd({finished: false})};
  };
  playMotion(active, animation(), MOTION.enter, () => completions.push('enter'));
  const leave = animation();
  playMotion(active, leave, MOTION.leave, () => completions.push('leave'));
  assert.deepEqual(completions, []);
  leave.stop();
  assert.deepEqual(completions, ['leave']);
  assert.equal(active.current, null);

  const enter = animation();
  playMotion(active, enter, MOTION.enter, () => completions.push('new enter'));
  enter.stop();
  assert.deepEqual(completions, ['leave', 'new enter']);
});

test('a motion that never reports completion settles after its grace period', t => {
  t.mock.timers.enable({apis: ['setTimeout']});
  const active = {current: null};
  let settled = 0;
  playMotion(active, {start() {}, stop() {}}, MOTION.enter, () => settled++);
  t.mock.timers.tick(MOTION.enter + 179);
  assert.equal(settled, 0);
  t.mock.timers.tick(1);
  assert.equal(settled, 1);
  assert.equal(active.current, null);
});

test('departures expire individually after an off-screen move or reset', () => {
  const key = item => item;
  const grace = MOTION.leave + 180;
  const needs = departures(['question'], [], key, [], 1000);
  const after = ['question', 'approval'];
  const reset = departures(['old', ...after], after, key, [], 1000);
  const recent = departures(after, ['question', 'replacement'], key, reset, 1200);
  assert.deepEqual(withLeaving([], liveDepartures(needs, 1000 + grace - 1), key).map(row => row.key), ['question']);
  assert.deepEqual(withLeaving([], liveDepartures(needs, 1000 + grace), key), []);
  assert.deepEqual(liveDepartures(recent, 1000 + grace).map(row => row.key), ['approval']);
  assert.deepEqual(withLeaving(['question', 'replacement'], liveDepartures(recent, 1200 + grace), key)
    .map(row => [row.key, row.leaving]), [['question', false], ['replacement', false]]);
});

test('the tray returns to the top once two Recent tiles fit after a shrink', () => {
  const twoTiles = 2 * 56 + 2 * TILE.inset + TILE.gap;
  assert.equal(clampTrayOffset(640, PANEL_HEIGHTS.recent, 240), 240);
  assert.equal(clampTrayOffset(420, PANEL_HEIGHTS.recent, 240), 134);
  assert.equal(clampTrayOffset(twoTiles, twoTiles, 240), 0);
  assert.equal(clampTrayOffset(twoTiles, PANEL_HEIGHTS.recent, 240), 0);
});

test('row capture keeps the full drag across grant and release, even for one fast move', () => {
  const event = (x, y = 30) => ({nativeEvent: {pageX: x, pageY: y}});
  let base = 0;
  const moved = [], finished = [];
  const handlers = rowPanHandlers({
    enabled: () => true, offset: () => base, grab: () => base,
    move: value => moved.push(value), finish: value => finished.push(value),
  });
  assert.equal(handlers.onStartShouldSetPanResponderCapture(event(200)), false);
  assert.equal(handlers.onMoveShouldSetPanResponderCapture(event(204)), false);
  assert.equal(handlers.onMoveShouldSetPanResponderCapture(event(192, 54)), false);
  assert.equal(handlers.onMoveShouldSetPanResponderCapture(event(249)), false);
  assert.equal(handlers.onMoveShouldSetPanResponderCapture(event(144)), true);
  handlers.onPanResponderGrant(event(144), {dx: 0});
  handlers.onPanResponderRelease(event(144), {dx: 0, vx: -2});
  assert.deepEqual(moved, [-56]);
  assert.deepEqual(finished, ['reveal']);

  base = -88;
  handlers.onStartShouldSetPanResponderCapture(event(100));
  assert.equal(handlers.onMoveShouldSetPanResponderCapture(event(130)), true);
  handlers.onPanResponderGrant(event(130));
  handlers.onPanResponderMove(event(172));
  handlers.onPanResponderRelease(event(172));
  assert.deepEqual(moved.slice(1), [-58, -16]);
  assert.equal(finished.at(-1), 'close');

  base = 0;
  handlers.onStartShouldSetPanResponderCapture(event(230));
  handlers.onPanResponderGrant(event(205));
  assert.equal(handlers.onPanResponderTerminationRequest(), false);
  handlers.onPanResponderTerminate();
  assert.equal(finished.at(-1), 'close');
  handlers.onStartShouldSetPanResponderCapture(event(230));
  handlers.onPanResponderGrant(event(205));
  handlers.onPanResponderRelease(event(70));
  assert.equal(finished.at(-1), 'settle');
});

test('the bottom pill clears Home and a concurrent Undo bar for each inset', () => {
  for (const inset of [0, 150, 174]) {
    const alone = panelFeedbackBottom(inset, false);
    const both = panelFeedbackBottom(inset, true);
    assert.ok(alone.toast >= Math.max(24, inset - 12));
    assert.equal(both.undo, alone.undo);
    assert.ok(both.toast - 8 > both.undo + UNDO_HEIGHT, 'clear even at the start of the entrance animation');
  }
});

test('only Needs you, Recent and Settled: approvals, questions, failed runs and unread need a person', () => {
  const zones = panelZones([
    scoped('approve', 'needs_you', {attentionKind: 'approval', updatedAt: 5}),
    scoped('ask', 'needs_you', {attentionKind: 'question', updatedAt: 7}),
    scoped('broke', 'failed', {updatedAt: 6, summary: 'Stopped · state lock held'}),
    scoped('unread', 'idle', {updatedAt: 1}, {markedUnread: true}),
    scoped('idle-new', 'idle', {updatedAt: 9}),
    scoped('review', 'review', {updatedAt: 8, diffStat: {files: 2, added: 30, removed: 4}}),
    scoped('run-old', 'running', {updatedAt: 2}),
    scoped('run-new', 'running', {updatedAt: 3}),
    scoped('gone-1', 'idle', {updatedAt: 4}, {settledAt: 100}),
    scoped('gone-2', 'needs_you', {attentionKind: 'approval', updatedAt: 4}, {settledAt: 200, settledWhileWaiting: true}),
  ]);
  assert.deepEqual(Object.keys(zones), ['needsYou', 'recent', 'settled']);
  assert.deepEqual(zones.needsYou.map(s => s.session.id), ['ask', 'broke', 'approve', 'unread']);
  // Running sessions stay on top of Recent, then newest first; review is no longer its own section.
  assert.deepEqual(zones.recent.map(s => s.session.id), ['run-new', 'run-old', 'idle-new', 'review']);
  assert.deepEqual(zones.settled.map(s => s.session.id), ['gone-2', 'gone-1']);
  assert.deepEqual(zones.needsYou.map(needKind), ['question', 'failed', 'approval', 'unread']);
});

test('unread uses the same orange dot as approvals and questions; a failed run stays red', () => {
  assert.equal(needDot('unread'), '#FF5A1F');
  assert.equal(needDot('approval'), '#FF5A1F');
  assert.equal(needDot('question'), '#FF5A1F');
  assert.equal(needDot('failed'), '#D13B2C');
  assert.equal(needLine(scoped('a', 'needs_you', {attentionKind: 'approval'}), 'approval'), 'payments-api · Wants to run a command');
  assert.equal(needLine(scoped('q', 'needs_you', {attentionKind: 'question'}), 'question'), 'payments-api · Asks a question');
  assert.equal(needLine(scoped('f', 'failed', {summary: 'Stopped · state lock held'}), 'failed'), 'payments-api · Stopped · state lock held');
  assert.equal(needLine(scoped('u', 'idle'), 'unread'), 'payments-api · Marked unread');
});

test('tray heights: 212 collapsed, 336 with a tile open, Recent 286 or 428 alone, Settled 44 and 230', () => {
  assert.deepEqual(zoneHeights(3, false), {needs: 212, recent: 286});
  assert.deepEqual(zoneHeights(3, true), {needs: 336, recent: 286});
  assert.deepEqual(zoneHeights(0, false), {needs: 0, recent: 428});
  assert.equal(PANEL_HEIGHTS.settledBar, 44);
  assert.equal(PANEL_HEIGHTS.settledOpen, 230);
  // Three 56 dp tiles, their gaps and the tray inset still leave the top of a fourth in view.
  const visible = (height, tile = 56) => (height - TILE.inset) / (tile + TILE.gap);
  assert.ok(visible(PANEL_HEIGHTS.needsCollapsed) > 3.1 && visible(PANEL_HEIGHTS.needsCollapsed) < 3.5);
  assert.ok(visible(PANEL_HEIGHTS.recent) > 4.3 && visible(PANEL_HEIGHTS.recent) < 4.7);
  assert.deepEqual(TILE, {radius: 16, gap: 7, inset: 8, trayRadius: 24});
});

test('a row claims only a clear leftward drag, and the fade never covers a row being settled', () => {
  assert.equal(swipeClaims(-12, 3), true);
  assert.equal(swipeClaims(-12, 11), false, 'diagonal drags stay with the card scroll');
  assert.equal(swipeClaims(-6, 0), false, 'under 8 dp is still a tap');
  assert.equal(swipeClaims(40, 0), false, 'a rightward drag stays with Home’s pager');
  assert.equal(swipeClaims(12, 0, -88), true, 'an open row can be dragged closed');
  assert.equal(swipeRelease(-160), 'settle');
  assert.equal(swipeRelease(-60), 'reveal');
  assert.equal(swipeRelease(-30), 'close');
  assert.equal(showBottomFade(600, 195, 0, false), true);
  assert.equal(showBottomFade(600, 195, 405, false), false, 'scrolled to the bottom');
  assert.equal(showBottomFade(600, 195, 0, true), false, 'a row shows its Settle button');
  assert.equal(showBottomFade(150, 195, 0, false), false, 'everything fits');
});

test('a settled session comes back on news only', () => {
  const at = {settledAt: 10, settledBaselineUpdatedAt: 500};
  assert.equal(shouldResurface(undefined, scoped('x', 'idle', {updatedAt: 900}).session), false);
  assert.equal(shouldResurface(at, scoped('x', 'idle', {updatedAt: 500}).session), false);
  assert.equal(shouldResurface(at, scoped('x', 'idle', {updatedAt: 501}).session), true);
  assert.equal(shouldResurface(at, scoped('x', 'needs_you', {attentionKind: 'approval', updatedAt: 500}).session), true);
  assert.equal(shouldResurface({...at, settledWhileWaiting: true}, scoped('x', 'needs_you', {updatedAt: 500}).session), false);
});

test('titles, approval lines and settled dates', () => {
  assert.equal(cleanTitle('  Fix   the\nwebhook  retries '), 'Fix the webhook retries');
  assert.equal(cleanTitle('   '), '');
  assert.equal(approvalMeta({cwd: '~/code/payments-api', risk: 'medium'}), '~/code/payments-api · Medium risk');
  assert.equal(approvalMeta({cwd: '', risk: ''}), '');
  const now = new Date(2026, 11, 1, 9, 42).getTime();
  assert.equal(settledLabel(now - 60_000, now), 'today');
  assert.equal(settledLabel(new Date(2026, 10, 30, 22, 0).getTime(), now), 'yesterday');
  assert.equal(settledLabel(new Date(2026, 10, 18, 12, 0).getTime(), now), 'Nov 18');
});

// ---- Runtime ---------------------------------------------------------------------------------

/** Bridge times are epoch milliseconds; small numbers would read as seconds. */
const T = Date.UTC(2026, 10, 30, 8, 0);
const mbp = {computerId: 'mbp', name: 'MacBook Pro', token: 'secret', urls: ['http://mbp.local:47928'], lastUrl: 'http://mbp.local:47928'};

function runtime({list, marks = null, clock = {t: Date.UTC(2026, 11, 1, 9, 42)}}) {
  const calls = [];
  let savedMarks = marks;
  const fetchImpl = async (url, init) => {
    calls.push({url, method: init.method});
    const path = url.slice('http://mbp.local:47928'.length).split('?')[0];
    const body = path.split('?')[0] === '/api/info' ? {computerId: 'mbp', proof: 'paired-proof'}
      : path === '/api/sessions' ? {computer: {computerId: 'mbp', name: 'MacBook Pro'}, sessions: list()}
      : path.startsWith('/api/sessions/') ? {session: list().find(s => `/api/sessions/${s.id}` === path)} : null;
    if (!body) return {ok: false, status: 404, text: async () => '{}'};
    return {ok: true, status: 200, text: async () => JSON.stringify(body)};
  };
  const steward = new StewardRuntime({
    readComputers: async () => JSON.stringify([mbp]),
    writeComputers: async () => {},
    readMarks: async () => savedMarks,
    writeMarks: async json => { savedMarks = json; },
    makeClient: (baseUrl, token) => new BridgeClient(baseUrl, token, fetchImpl, 500, fixtureAuth),
    openStream: () => ({close() {}}),
    notify: () => {}, cancelNotification: () => {}, mirror: () => {},
    now: () => clock.t,
  });
  return {steward, calls, clock, marks: () => JSON.parse(savedMarks ?? '{}')};
}

const zonesOf = steward => {
  const zones = panelZones(steward.scopedSessions());
  return Object.fromEntries(Object.entries(zones).map(([zone, items]) => [zone, items.map(s => s.session.id)]));
};

test('rename keeps a phone-side name per computer/session, never sent to the environment', async t => {
  const {steward, calls, marks} = runtime({list: () => [{id: 's1', title: 'Untitled', status: 'idle', updatedAt: 1}]});
  t.after(() => steward.stop());
  await steward.start();
  await steward.refresh('mbp');
  const before = calls.length;
  steward.rename('mbp', 's1', '  Webhook   retries ');
  assert.equal(steward.scopedSessions()[0].session.title, 'Webhook retries');
  assert.deepEqual(marks(), {'mbp/s1': {customTitle: 'Webhook retries'}});
  assert.equal(calls.length, before, 'renaming never reaches the bridge');
  await steward.refresh('mbp');
  assert.equal(steward.scopedSessions()[0].session.title, 'Webhook retries', 'a new list keeps the name');
  steward.rename('mbp', 's1', ' ');
  assert.equal(steward.scopedSessions()[0].session.title, 'Untitled');
  assert.deepEqual(marks(), {});
});

test('mark as unread moves a Recent session into Needs you; opening it reads it', async t => {
  const {steward, marks} = runtime({list: () => [{id: 's1', status: 'idle', updatedAt: 1}, {id: 's2', status: 'running', updatedAt: 2}]});
  t.after(() => steward.stop());
  await steward.start();
  await steward.refresh('mbp');
  assert.deepEqual(zonesOf(steward), {needsYou: [], recent: ['s2', 's1'], settled: []});
  steward.setUnread('mbp', 's1', true);
  assert.deepEqual(zonesOf(steward), {needsYou: ['s1'], recent: ['s2'], settled: []});
  assert.deepEqual(marks(), {'mbp/s1': {markedUnread: true}});
  steward.setUnread('mbp', 's1', false);
  assert.deepEqual(zonesOf(steward).needsYou, []);
  steward.setUnread('mbp', 's1', true);
  const release = steward.watch('mbp', 's1');
  release();
  assert.deepEqual(zonesOf(steward), {needsYou: [], recent: ['s2', 's1'], settled: []});
  assert.deepEqual(marks(), {});
});

test('settle, undo, restore, and settled sessions float back on new activity', async t => {
  let list = [
    {id: 's1', status: 'idle', updatedAt: T + 100},
    {id: 's2', status: 'idle', updatedAt: T + 200},
    {id: 's3', status: 'needs_you', attentionKind: 'approval', updatedAt: T + 300},
  ];
  const {steward, clock, marks} = runtime({list: () => list});
  t.after(() => steward.stop());
  await steward.start();
  await steward.refresh('mbp');
  steward.setUnread('mbp', 's1', true);
  const undo = steward.settle('mbp', 's1');
  assert.deepEqual(zonesOf(steward), {needsYou: ['s3'], recent: ['s2'], settled: ['s1']});
  assert.deepEqual(marks()['mbp/s1'], {settledAt: clock.t, settledBaselineUpdatedAt: T + 100}, 'settling reads it');
  undo();
  assert.deepEqual(zonesOf(steward).needsYou, ['s3', 's1'], 'undo restores the exact mark, unread included');
  assert.deepEqual(marks()['mbp/s1'], {markedUnread: true});

  steward.settle('mbp', 's1');
  steward.settle('mbp', 's2');
  steward.settle('mbp', 's3');
  assert.deepEqual(zonesOf(steward).settled.sort(), ['s1', 's2', 's3']);
  await steward.refresh('mbp');
  assert.deepEqual(zonesOf(steward).settled.sort(), ['s1', 's2', 's3'], 'nothing new, nothing moves');

  // s1 gets a newer update, s2 a fresh question; s3 keeps waiting on the approval it was settled with.
  clock.t += 60_000;
  list = [
    {id: 's1', status: 'running', updatedAt: T + 150},
    {id: 's2', status: 'needs_you', attentionKind: 'question', updatedAt: T + 200},
    {id: 's3', status: 'needs_you', attentionKind: 'approval', updatedAt: T + 300},
  ];
  await steward.refresh('mbp');
  assert.deepEqual(zonesOf(steward), {needsYou: ['s2'], recent: ['s1'], settled: ['s3']});
  assert.equal(steward.state.resurfaced['mbp/s1'], clock.t);
  assert.equal(marks()['mbp/s1'], undefined);
  steward.restore('mbp', 's3');
  assert.deepEqual(zonesOf(steward).settled, []);
  assert.deepEqual(marks(), {});
});

test('marks survive a restart, and forgetting an environment forgets its marks', async t => {
  const stored = JSON.stringify({'mbp/s1': {customTitle: 'Renamed', settledAt: 5, settledBaselineUpdatedAt: T + 9, junk: 1}, bad: {customTitle: 'x'}});
  assert.deepEqual(parseStoredMarks(stored), {'mbp/s1': {customTitle: 'Renamed', settledAt: 5, settledBaselineUpdatedAt: T + 9}});
  assert.deepEqual(parseStoredMarks('not json'), {});
  const {steward, marks} = runtime({list: () => [{id: 's1', title: 'Agent title', status: 'idle', updatedAt: T + 9}], marks: stored});
  t.after(() => steward.stop());
  await steward.start();
  await steward.refresh('mbp');
  assert.equal(steward.scopedSessions()[0].session.title, 'Renamed');
  assert.deepEqual(zonesOf(steward).settled, ['s1']);
  await steward.removeComputer('mbp');
  assert.deepEqual(steward.state.marks, {});
  assert.deepEqual(marks(), {});
});
