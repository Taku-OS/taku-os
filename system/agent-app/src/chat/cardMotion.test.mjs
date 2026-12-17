import test from 'node:test';
import assert from 'node:assert/strict';
import {confirmPress, FOLD, FOLDED, foldDuration, foldPath, openPath, reduceFold, restingDistance} from './cardMotion.ts';

const band = {visibleTop: 96, visibleBottom: 700};

test('Details take the chat drawer timings, and a reversal only retraces what it covered', () => {
  assert.equal(foldDuration(0, 1), FOLD.openMs);
  assert.equal(foldDuration(1, 0), FOLD.closeMs);
  assert.equal(FOLD.openMs, 280);
  assert.equal(FOLD.closeMs, 220);
  // Folded again 40 % of the way open: 40 % of the folding time.
  assert.equal(foldDuration(0.4, 0), Math.round(FOLD.closeMs * 0.4));
  assert.equal(foldDuration(0.4, 1), Math.round(FOLD.openMs * 0.6));
});

test('opening moves the list only as far as the opened card needs, never past where it can rest', () => {
  // The card fits above the composer even open: the list stays.
  assert.deepEqual(openPath({...band, offset: 1000, cardBottom: 400, triggerTop: 300, detailsHeight: 200, reach: {open: 1200, folded: 1000}}),
    {base: 1000, span: 0});
  // The card sits on the composer at the end of the list: the list rises with the details, to the new end.
  assert.deepEqual(openPath({...band, offset: 1000, cardBottom: 700, triggerTop: 560, detailsHeight: 260, reach: {open: 1260, folded: 1000}}),
    {base: 1000, span: 260});
  // Details taller than the room above: the Details row stops under the title row.
  assert.deepEqual(openPath({...band, offset: 1000, cardBottom: 700, triggerTop: 400, detailsHeight: 900, reach: {open: 1900, folded: 1000}}),
    {base: 1000, span: 304});
  // A pinned turn's spacer takes the details: the content's end does not move, nor does the list.
  assert.deepEqual(openPath({...band, offset: 1000, cardBottom: 700, triggerTop: 560, detailsHeight: 260, reach: {open: 1000, folded: 1000}}),
    {base: 1000, span: 0});
});

test('folding brings the list back only to where it can rest without the details', () => {
  // At the end of the list: it comes back by the details, the card's bottom stays on the composer.
  assert.deepEqual(foldPath(1260, {open: 1260, folded: 1000}), {base: 1000, span: 260});
  // Read further up: the list stays.
  assert.deepEqual(foldPath(600, {open: 1260, folded: 1000}), {base: 600, span: 0});
  // Content shorter than the viewport once folded: back to the top, not past it.
  assert.deepEqual(foldPath(120, {open: 120, folded: -140}), {base: 0, span: 120});
});

test('the list rests as far from its end as the card left it', () => {
  const reach = {open: 1260, folded: 1000};
  assert.equal(restingDistance(reach, true, 1260), 0);
  assert.equal(restingDistance(reach, false, 1000), 0);
  assert.equal(restingDistance(reach, true, 1000), 260);
  assert.equal(restingDistance({open: 120, folded: -140}, false, 0), 0);
});

test('a reversed motion does not end the reversal', () => {
  const opening = reduceFold(FOLDED, {type: 'toggle'});
  assert.deepEqual(opening, {open: true, motion: 1, runs: 1});
  // Tapped again mid-motion: the first motion's end arrives late and changes nothing.
  const folding = reduceFold(opening, {type: 'toggle'});
  assert.deepEqual(folding, {open: false, motion: 2, runs: 2});
  assert.equal(reduceFold(folding, {type: 'settled', motion: 1}), folding);
  assert.deepEqual(reduceFold(folding, {type: 'settled', motion: 2}), {open: false, motion: null, runs: 2});
});

/**
 * A finger on Confirm as RN's Pressability takes it: the Pressable is offered the gesture only as it
 * starts (onStartShouldSetResponder, refused while disabled; there is no offer on move), and the
 * release calls the onPress the Pressable has by then. An accessibility click is refused while disabled.
 */
function touch(atStart) {
  const taken = !atStart.disabled;
  return {release: atRelease => { if (taken) atRelease.onPress(); }};
}
const click = props => { if (!props.disabled) props.onPress(); };

test('Confirm takes no touch that starts or lifts while the Details move', () => {
  let confirmed = 0;
  const confirm = () => { confirmed += 1; };
  const moving = reduceFold(FOLDED, {type: 'toggle'});
  const rested = reduceFold(moving, {type: 'settled', motion: moving.motion});

  // Down while the card opens, up once it rests: the press never was Confirm's.
  touch(confirmPress(moving, false, confirm)).release(confirmPress(rested, false, confirm));
  assert.equal(confirmed, 0);
  // Down at rest, up while the card folds again.
  touch(confirmPress(rested, false, confirm)).release(confirmPress(reduceFold(rested, {type: 'toggle'}), false, confirm));
  assert.equal(confirmed, 0);
  click(confirmPress(moving, false, confirm));
  assert.equal(confirmed, 0);

  // At rest, a press and a click confirm; busy, nothing does.
  touch(confirmPress(rested, false, confirm)).release(confirmPress(rested, false, confirm));
  click(confirmPress(rested, false, confirm));
  assert.equal(confirmed, 2);
  touch(confirmPress(rested, true, confirm)).release(confirmPress(rested, true, confirm));
  assert.equal(confirmed, 2);
});
