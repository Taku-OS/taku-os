import test from 'node:test';
import assert from 'node:assert/strict';
import {createTaskEditor, RECHECK_MAX_MS, RECHECK_MS, UNDO_MS} from './taskEditor.ts';
import {editArchived, editThreads} from '../model/taskEdits.ts';

const deferred = () => { let resolve, reject; const promise = new Promise((yes, no) => { resolve = yes; reject = no; }); return {promise, resolve, reject}; };
const thread = (id, extra = {}) => ({id, title: id, pinnedToTop: false, updatedAt: 0, ...extra});

/** The broker's lists and an editor over them, its timers in the test's hands; [shown] and [put] are what the sidebar draws. */
function world(...threads) {
  const answers = [], timers = [];
  const state = {threads, archived: [], edits: {}, undoable: '', open: '', working: new Set(), sent: [], refusals: [], rereads: 0, answers, timers,
    /** What the broker says when it is asked again, one after the other; in the end that it is done. */
    checks: [],
    /** Set to a promise, the broker carries out what it took (or resolves what became of it instead), answers a request, or says whether a Task is at work, only once that resolves. */
    busy: Promise.resolve(), answering: Promise.resolve(), asking: Promise.resolve(),
    shown: () => editThreads(state.threads, state.edits), ids: () => state.shown().map(row => row.id),
    put: () => editArchived(state.archived, state.edits).map(row => row.id),
    archive: id => state.editor.archive(state.shown().find(row => row.id === id)),
    /** Lets the running wait end. */
    elapse: async () => { for (const timer of timers.splice(0)) if (!timer.cancelled) timer.run(); await settle(); }};
  state.editor = createTaskEditor({
    pin: (id, pinned) => { const answer = deferred(); answers.push({id, pinned, ...answer}); return answer.promise; },
    submit: async (id, target) => { state.sent.push([id, target]); const {busy} = state; await state.answering; if (state.offline) throw new Error('offline'); if (state.refusal) throw Object.assign(new Error('refused'), {code: state.refusal}); return {done: busy.then(outcome => outcome ?? 'reached'), check: async () => state.checks.shift() ?? 'reached'}; },
    work: async id => { await state.asking; if (state.unreadable) throw new Error('offline'); return state.unknown ? 'unknown' : state.working.has(id) ? 'busy' : 'idle'; },
    leave: id => { if (state.open === id) state.open = 'main'; },
    confirm: edits => { state.threads = editThreads(state.threads, edits); state.archived = editArchived(state.archived, edits); },
    reread: () => { state.rereads++; },
    publish: (edits, undoable) => { state.edits = edits; state.undoable = undoable; },
    refused: reason => state.refusals.push(reason),
    schedule: (run, ms) => { const timer = {run, ms, cancelled: false}; timers.push(timer); return timer; },
    cancel: timer => { timer.cancelled = true; },
  });
  return state;
}
const settle = async () => { for (let i = 0; i < 20; i++) await Promise.resolve(); };
const pinned = state => state.shown().filter(row => row.pinnedToTop).map(row => row.id);

test('a pin shows at once, stays while an older list comes in, and belongs to the list once saved', async () => {
  const state = world(thread('a'), thread('b'));
  const done = state.editor.pin('b', true);
  assert.deepEqual(pinned(state), ['b']);
  state.threads = [thread('b'), thread('a')];
  assert.deepEqual(pinned(state), ['b'], 'a listing from before the pin does not undo it');
  state.answers[0].resolve();
  await done;
  assert.deepEqual([pinned(state), state.edits, state.threads[0].pinnedToTop], [['b'], {}, true]);
});

test('a pin the broker could not save is taken back and reported', async () => {
  const state = world(thread('a'));
  const done = state.editor.pin('a', true);
  state.answers[0].reject(new Error('PIN_NOT_SAVED'));
  await assert.rejects(done, /PIN_NOT_SAVED/);
  assert.deepEqual([pinned(state), state.edits], [[], {}]);
});

test('Pin and Unpin of one Task reach the broker one after the other and end as the last one, shown at once', async () => {
  const state = world(thread('a'));
  const first = state.editor.pin('a', true), second = state.editor.pin('a', false);
  await settle();
  assert.deepEqual([state.answers.map(answer => answer.pinned), pinned(state)], [[true], []], 'the second one waits');
  state.answers[0].resolve();
  await first; await settle();
  assert.deepEqual([state.answers.map(answer => answer.pinned), pinned(state)], [[true, false], []], 'the answer to the first does not lift off the second');
  state.answers[1].resolve();
  await second;
  assert.deepEqual([pinned(state), state.threads[0].pinnedToTop, state.edits, state.rereads], [[], false, {}, 0]);
});

test('a second pin change that fails goes back to what the first one saved, and the lists are read again', async () => {
  const state = world(thread('a'));
  const first = state.editor.pin('a', true), second = state.editor.pin('a', false);
  state.answers[0].resolve();
  await first; await settle();
  state.answers[1].reject(new Error('PIN_NOT_SAVED'));
  await assert.rejects(second, /PIN_NOT_SAVED/);
  assert.deepEqual([pinned(state), state.edits, state.rereads], [['a'], {}, 1]);
});

test('a second pin change goes out and is saved although the first one failed', async () => {
  const state = world(thread('a', {pinnedToTop: true}));
  const first = state.editor.pin('a', false), second = state.editor.pin('a', true), third = state.editor.pin('a', false);
  state.answers[0].reject(new Error('PIN_NOT_SAVED'));
  await assert.rejects(first, /PIN_NOT_SAVED/); await settle();
  assert.deepEqual([state.answers.length, pinned(state)], [2, []], 'what the user wants last stays shown');
  state.answers[1].resolve(); await second; await settle();
  state.answers[2].resolve(); await third;
  assert.deepEqual([pinned(state), state.edits], [[], {}]);
});

test('pin changes of different Tasks do not wait for each other', async () => {
  const state = world(thread('a'), thread('b'));
  const first = state.editor.pin('a', true), second = state.editor.pin('b', true);
  assert.deepEqual(state.answers.map(answer => answer.id), ['a', 'b']);
  state.answers[1].resolve(); await second;
  state.answers[0].resolve(); await first;
  assert.deepEqual([pinned(state), state.edits], [['a', 'b'], {}]);
});

test('edits that change nothing keep the same list', () => {
  const rows = [thread('a')];
  assert.equal(editThreads(rows, {}), rows);
  assert.equal(editThreads(rows, {a: {kind: 'pin', pinned: false}, gone: {kind: 'pin', pinned: true}}), rows);
});

test('an archived Task is among the archived at once but goes to the broker only when the time to undo is over', async () => {
  const state = world(thread('a', {pinnedToTop: true}), thread('b'));
  state.archive('a');
  assert.deepEqual([state.ids(), state.put(), state.undoable, state.sent, state.timers[0].ms], [['b'], ['a'], 'a', [], UNDO_MS]);
  await state.elapse();
  assert.deepEqual([state.ids(), state.put(), state.undoable, state.sent, state.edits], [['b'], ['a'], '', [['a', 'archive']], {}]);
  assert.equal(state.archived[0].pinnedToTop, false, 'archiving ends the pin');
});

test('a Task keeps its place in both lists while the broker, which lists it nowhere, is still at it', async () => {
  const state = world(thread('a', {updatedAt: 2}), thread('b', {updatedAt: 1})), broker = deferred();
  state.archived = [thread('x', {updatedAt: 3}), thread('y', {updatedAt: 1})];
  state.busy = broker.promise;
  state.archive('a');
  await state.elapse();
  state.threads = [thread('b', {updatedAt: 1})];
  assert.deepEqual([state.sent.length, state.ids(), state.put()], [1, ['b'], ['x', 'a', 'y']]);
  broker.resolve(); await settle();
  assert.deepEqual([state.edits, state.archived.map(row => row.id)], [{}, ['x', 'a', 'y']]);
});

test('an archived Task goes back to its place among the others; a refused one stays archived', async () => {
  const state = world(thread('b', {updatedAt: 3}), thread('c', {updatedAt: 1}));
  state.archived = [thread('a', {updatedAt: 2})];
  state.offline = true;
  await assert.rejects(state.editor.restore(state.archived[0]), /offline/);
  assert.deepEqual([state.ids(), state.put(), state.edits], [['b', 'c'], ['a'], {}]);
  state.offline = false;
  const done = state.editor.restore(state.archived[0]);
  assert.equal(state.rereads, 1, 'the broker may carry out what it failed to answer for');
  assert.deepEqual([state.ids(), state.put()], [['b', 'a', 'c'], []]);
  await done; await settle();
  assert.deepEqual([state.sent.at(-1), state.threads.map(row => row.id), state.archived, state.edits], [['a', 'restore'], ['b', 'a', 'c'], [], {}]);
});

test('restoring a Task whose archive still waits is undoing it; one the broker is still archiving is restored after that', async () => {
  const state = world(thread('a'), thread('b')), broker = deferred();
  state.archive('a');
  await state.editor.restore(thread('a'));
  assert.deepEqual([state.ids(), state.undoable, state.sent], [['a', 'b'], '', []]);
  state.archive('a');
  state.busy = broker.promise;
  await state.elapse();
  const done = state.editor.restore(thread('a'));
  await settle();
  assert.deepEqual([state.ids().sort(), state.put(), state.sent], [['a', 'b'], [], [['a', 'archive']]], 'back at once, and not sent while the broker would refuse it');
  broker.resolve(); await done; await settle();
  assert.deepEqual([state.sent.at(-1), state.ids().sort(), state.put(), state.edits], [['a', 'restore'], ['a', 'b'], [], {}]);
});

test('a Task restored in the moment its archive goes out stays: the archive does not follow the restore', async () => {
  const state = world(thread('a'), thread('b')), answer = deferred();
  state.asking = answer.promise;
  state.archive('a');
  await state.elapse();
  assert.deepEqual([state.undoable, state.sent], ['', []], 'no longer waiting, not sent yet');
  const done = state.editor.restore(thread('a'));
  await settle();
  assert.deepEqual([state.ids().sort(), state.put()], [['a', 'b'], []]);
  answer.resolve(); await done; await settle();
  assert.deepEqual([state.sent, state.ids().sort(), state.put(), state.edits, state.refusals], [[['a', 'restore']], ['a', 'b'], [], {}, []]);
});

test('archiving and restoring a Task wait for what was done to it before; other Tasks do not wait', async () => {
  const state = world(thread('a'), thread('b')), archiving = deferred(), restoring = deferred();
  state.busy = archiving.promise;
  state.archive('a');
  await state.elapse();
  const restored = state.editor.restore(thread('a'));
  state.archive('a');
  await state.elapse();
  await state.editor.remove('b');
  assert.deepEqual(state.sent, [['a', 'archive'], ['b', 'delete']]);
  state.busy = restoring.promise;
  archiving.resolve(); await restored; await settle();
  assert.deepEqual(state.sent.slice(2), [['a', 'restore']]);
  state.busy = Promise.resolve();
  restoring.resolve(); await settle();
  assert.deepEqual([state.sent.slice(3), state.ids(), state.put(), state.edits], [[['a', 'archive']], [], ['a'], {}]);
});

test('a delete does not wait for the broker to finish an archive, nor for a restore that does: both give way to it', async () => {
  for (const restores of [false, true]) {
    const state = world(thread('a'), thread('b')), archiving = deferred(), deleting = deferred();
    state.busy = archiving.promise;
    state.archive('a');
    await state.elapse();
    const restored = restores && state.editor.restore(thread('a'));
    state.busy = deleting.promise;
    let taken = false;
    void state.editor.remove('a').then(() => { taken = true; });
    await settle();
    assert.deepEqual([taken, state.sent, state.ids(), state.put()], [true, [['a', 'archive'], ['a', 'delete']], ['b'], []]);
    // The archive's request ends with the deletion that took its place, seen a moment later than that.
    deleting.resolve(); await settle();
    archiving.resolve('superseded'); await restored; await settle();
    assert.deepEqual([state.sent.length, state.ids(), state.put(), state.archived, state.edits, state.refusals], [2, ['b'], [], [], {}, []]);
  }
});

test('a delete goes out once the broker has answered the request before it, whatever the answer', async () => {
  for (const offline of [false, true]) {
    const state = world(thread('a'), thread('b')), answer = deferred();
    state.answering = answer.promise;
    state.archive('a');
    await state.elapse();
    const deleted = state.editor.remove('a');
    await settle();
    assert.deepEqual(state.sent, [['a', 'archive']]);
    state.offline = offline;
    answer.resolve(); await deleted.catch(() => {}); await settle();
    assert.deepEqual([state.sent, state.ids()], [[['a', 'archive'], ['a', 'delete']], offline ? ['a', 'b'] : ['b']]);
  }
});

test('an archive whose Task is deleted while it is asked about does not follow the delete', async () => {
  const state = world(thread('a'), thread('b')), asked = deferred(), answer = deferred();
  state.asking = asked.promise;
  state.archive('a');
  await state.elapse();
  state.answering = answer.promise;
  const deleted = state.editor.remove('a');
  asked.resolve(); await settle();
  answer.resolve(); await deleted; await settle();
  assert.deepEqual([state.sent, state.ids(), state.put(), state.edits, state.refusals], [[['a', 'delete']], ['b'], [], {}, []]);
});

test('an archive that comes due while its Task is being deleted is dropped with it', async () => {
  const state = world(thread('a'), thread('b')), broker = deferred();
  state.busy = broker.promise;
  state.archive('a');
  const deleted = state.editor.remove('a');
  await state.elapse();
  broker.resolve(); await deleted; await settle();
  assert.deepEqual([state.sent, state.ids(), state.put(), state.edits], [[['a', 'delete']], ['b'], [], {}]);
});

test('deleting a Task whose archive still waits deletes it and nothing else', async () => {
  const state = world(thread('a'), thread('b'));
  state.archive('a');
  await state.editor.remove('a');
  await state.elapse();
  assert.deepEqual([state.ids(), state.put(), state.undoable, state.sent], [['b'], [], '', [['a', 'delete']]]);
});

test('undo brings the Task back to the list as it was, pin included, and nothing is sent; TAKU stays open', async () => {
  const state = world(thread('a', {pinnedToTop: true}), thread('b'));
  state.open = 'a';
  state.archive('a');
  assert.equal(state.open, 'main');
  state.editor.undoArchive();
  await state.elapse();
  assert.deepEqual([state.ids(), pinned(state), state.open, state.undoable, state.sent], [['a', 'b'], ['a'], 'main', '', []]);
});

test('archiving another Task sends the one before at once; the new one waits its own time', async () => {
  const state = world(thread('a'), thread('b'), thread('c'));
  state.archive('a');
  state.archive('b');
  await settle();
  assert.deepEqual([state.ids(), state.undoable, state.sent], [['c'], 'b', [['a', 'archive']]]);
  state.editor.undoArchive();
  await state.elapse();
  assert.deepEqual([state.ids(), state.sent.length], [['b', 'c'], 1], 'the first one is archived whatever happens to the second');
});

test('leaving sends the waiting archive once', async () => {
  const state = world(thread('a'));
  state.archive('a');
  await state.editor.settleArchive();
  await state.editor.settleArchive();
  await state.elapse();
  assert.deepEqual(state.sent, [['a', 'archive']]);
});

test('a Task that started working again is not archived but put back, and so is one the broker did not take', async () => {
  const state = world(thread('a'));
  state.working.add('a');
  state.archive('a');
  await state.elapse();
  assert.deepEqual([state.ids(), state.sent, state.refusals.splice(0)], [['a'], [], ['atWork']]);
  state.working.clear(); state.offline = true;
  state.archive('a');
  await state.elapse();
  assert.deepEqual([state.ids(), state.sent, state.refusals], [['a'], [['a', 'archive']], ['failed']]);
});

test('an archive whose Task cannot be shown to be idle is not sent: the Task is back in the list', async () => {
  for (const doubt of ['unknown', 'unreadable']) {
    const state = world(thread('a', {pinnedToTop: true}));
    state[doubt] = true;
    state.archive('a');
    await state.elapse();
    assert.deepEqual([state.ids(), pinned(state), state.put(), state.sent, state.edits, state.refusals], [['a'], ['a'], [], [], {}, ['unconfirmed']], doubt);
  }
});

test('an archive the broker refuses for work that began after the Task was asked is taken back, and says why', async () => {
  for (const [code, reason] of [['THREAD_BUSY', 'atWork'], ['THREAD_QUEUED', 'atWork'], ['SESSION_IDLE_UNCONFIRMED', 'unconfirmed'], ['GATEWAY_UNAVAILABLE', 'failed']]) {
    const state = world(thread('a'));
    state.refusal = code;
    state.archive('a');
    await state.elapse();
    assert.deepEqual([state.ids(), state.put(), state.sent, state.edits, state.refusals, state.rereads], [['a'], [], [['a', 'archive']], {}, [reason], 1], code);
  }
});

test('a deleted Task leaves once the broker took it; a refused one stays', async () => {
  const state = world(thread('a'), thread('b'));
  state.open = 'a'; state.offline = true;
  await assert.rejects(state.editor.remove('a'), /offline/);
  assert.deepEqual([state.ids(), state.open], [['a', 'b'], 'a']);
  state.offline = false;
  await state.editor.remove('a'); await settle();
  assert.deepEqual([state.ids(), state.open, state.edits], [['b'], 'main', {}]);
});

test('a restore is known from before its Task shows among the others until it is verified, and not after', async () => {
  const state = world(thread('b')), answer = deferred(), broker = deferred();
  state.archived = [thread('a')];
  state.answering = answer.promise; state.busy = broker.promise;
  const restored = state.editor.restore(state.archived[0]), known = state.editor.restoring('a');
  assert.deepEqual([state.put(), !!known, state.editor.restoring('b')], [[], true, undefined]);
  let outcome;
  void known.then(end => { outcome = end; });
  answer.resolve(); await restored; await settle();
  assert.deepEqual([outcome, state.editor.restoring('a') === known], [undefined, true], 'taken is not done');
  broker.resolve(); await settle();
  assert.deepEqual([outcome, state.editor.restoring('a'), state.edits], ['reached', undefined, {}]);
});

test('a refused restore rejects for whoever waits for it, and is over', async () => {
  const state = world(thread('b'));
  state.archived = [thread('a')]; state.offline = true;
  const restored = state.editor.restore(state.archived[0]), waited = state.editor.restoring('a');
  await assert.rejects(restored, /offline/);
  await assert.rejects(waited, /offline/);
  assert.deepEqual([state.editor.restoring('a'), state.put()], [undefined, ['a']]);
});

test('a request nobody can say the end of keeps its edit and is asked about again, less and less often', async () => {
  const state = world(thread('b'));
  state.archived = [thread('a')];
  state.busy = Promise.resolve('pending');
  state.checks = ['pending', 'pending', 'pending', 'pending'];
  await state.editor.restore(state.archived[0]); await settle();
  const waits = [];
  while (state.timers.length) {
    assert.deepEqual([state.ids().sort(), state.put(), state.archived.length, !!state.editor.restoring('a')], [['a', 'b'], [], 1, true], 'nothing is confirmed');
    waits.push(state.timers[0].ms);
    await state.elapse();
  }
  assert.deepEqual(waits, [RECHECK_MS, 2 * RECHECK_MS, 4 * RECHECK_MS, RECHECK_MAX_MS, RECHECK_MAX_MS]);
  assert.deepEqual([state.ids().sort(), state.archived, state.edits, state.editor.restoring('a')], [['a', 'b'], [], {}, undefined]);
});

test('a request that was replaced or found no conversation is taken back, and both lists are read again', async () => {
  for (const outcome of ['superseded', 'noRecord']) for (const late of [false, true]) {
    const state = world(thread('b'));
    state.archived = [thread('a')];
    state.busy = Promise.resolve(late ? 'pending' : outcome);
    state.checks = [outcome];
    await state.editor.restore(state.archived[0]);
    const waited = state.editor.restoring('a');
    await settle(); await state.elapse();
    assert.deepEqual([await waited, state.threads.map(row => row.id), state.edits, state.rereads], [outcome, ['b'], {}, 1]);
  }
});
