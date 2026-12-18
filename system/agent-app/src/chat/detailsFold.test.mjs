import test from 'node:test';
import assert from 'node:assert/strict';
import {DETAILS_FADE, detailsFade, FOLDED, reduceDetailsFold} from './detailsFold.ts';

const toggle = (state, still = false) => reduceDetailsFold(state, {type: 'toggle', still});

test('opening lays the details out at once and fades them in; folding fades them out in place, then lays the card out without them', () => {
  const opened = toggle(FOLDED);
  assert.deepEqual(opened, {open: true, laidOut: true});
  assert.deepEqual(detailsFade(opened, false), {to: 1, ms: DETAILS_FADE.inMs});
  assert.equal(DETAILS_FADE.inMs, 150);

  // While they fade out they keep their room: Confirm under them does not move.
  const folding = toggle(opened);
  assert.deepEqual(folding, {open: false, laidOut: true});
  assert.deepEqual(detailsFade(folding, false), {to: 0, ms: DETAILS_FADE.outMs});
  assert.equal(DETAILS_FADE.outMs, 100);
  assert.equal(reduceDetailsFold(folding, {type: 'fadedOut'}), FOLDED);
  assert.equal(detailsFade(FOLDED, false), null);
});

test('a tap mid-fade turns the fade around; reopening while they fade out keeps them laid out', () => {
  // Folded again during the fade-in: they fade out from where they are.
  const folding = toggle(toggle(FOLDED));
  // Reopened during the fade-out: still laid out, so the card does not grow again and the list is not moved.
  const reopened = toggle(folding);
  assert.deepEqual(reopened, {open: true, laidOut: true});
  assert.equal(folding.laidOut, true);
  assert.deepEqual(detailsFade(reopened, false), {to: 1, ms: DETAILS_FADE.inMs});
  // The interrupted fade-out ending late leaves them open.
  assert.equal(reduceDetailsFold(reopened, {type: 'fadedOut'}), reopened);
});

test('with Remove animations on the details come and go in the same layout', () => {
  const opened = toggle(FOLDED, true);
  assert.deepEqual(opened, {open: true, laidOut: true});
  const folded = toggle(opened, true);
  assert.deepEqual(folded, {open: false, laidOut: false});
  assert.equal(detailsFade(folded, true), null);
  // Turned on mid-fade-out: the fade lands at once and the details still leave.
  const folding = toggle(toggle(FOLDED));
  assert.equal(reduceDetailsFold(folding, {type: 'fadedOut'}), FOLDED);
});

test('with Remove animations on every fade the details can be in takes 0 ms, so no timing runs', () => {
  const opening = toggle(FOLDED);
  const folding = toggle(opening);
  const reopened = toggle(folding);
  for (const [state, to] of [[opening, 1], [folding, 0], [reopened, 1], [toggle(FOLDED, true), 1]]) {
    assert.deepEqual(detailsFade(state, true), {to, ms: 0});
  }
});
