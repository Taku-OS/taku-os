import test from 'node:test';
import assert from 'node:assert/strict';
import {LEAVE_MS, leavingMotion, ListGeometry, listMove, rowMotions} from './listMotion.ts';

const frame = {top: 100, bottom: 100, gap: 8, viewport: 600};
const rows = (...keys) => keys.map(key => ({key, height: 72}));
/** A list with a 200 dp header, scrolled to [scroll]. */
const list = (scroll = 0) => { const geometry = new ListGeometry(); geometry.setHeader(200); geometry.setScroll(scroll); return geometry; };

test('rows stand below the header by their measured heights, or their expected ones until then', () => {
  const geometry = list(10);
  geometry.measured('a', 48);
  assert.deepEqual([...geometry.place(rows('a', 'b', 'c'), frame).tops], [['', 90], ['a', 298], ['b', 354], ['c', 434]]);
});

test('the rows that keep their order glide; one that passes them goes and comes', () => {
  const geometry = list(), before = geometry.place(rows('a', 'b', 'c'), frame), after = geometry.place(rows('c', 'a', 'b'), frame);
  const move = listMove(before, after);
  assert.deepEqual([[...move.shifts], move.arriving, move.leaving], [[['a', -80], ['b', -80]], ['c'], ['c']]);
});

test('a row that goes leaves its place to the ones below; one that comes is new', () => {
  const geometry = list(), before = geometry.place(rows('a', 'b', 'c'), frame), after = geometry.place(rows('a', 'c', 'd'), frame);
  const move = listMove(before, after);
  assert.deepEqual([[...move.shifts], move.arriving, move.leaving], [[['c', 80]], ['d'], ['b']]);
});

test('a list scrolled to its end is pulled back as it gets shorter: every row, the header too, starts from where it was', () => {
  // 100 + 200 + 5 × 80 + 100 = 800 in a 600 viewport: scrolled to its end at 200, then 80 shorter.
  const geometry = list(200), before = geometry.place(rows('a', 'b', 'c', 'd', 'e'), frame), after = geometry.place(rows('a', 'b', 'c', 'd'), frame);
  assert.deepEqual([before.scroll, after.scroll], [200, 120]);
  const move = listMove(before, after);
  assert.deepEqual([...move.shifts], [['', -80], ['a', -80], ['b', -80], ['c', -80], ['d', -80]]);
  for (const moving of [true, false]) {
    const played = rowMotions(move, {change: 1, moving, lifted: null, unsettled: []});
    assert.deepEqual(played.get(''), played.get('a'), 'the header keeps with its rows');
  }
});

/** What the rows do as [before] becomes [after]. */
const motions = (before, after, options = {}) => {
  const geometry = list(), {lifted = null} = options;
  return rowMotions(listMove(geometry.place(before, frame), geometry.place(after, frame), lifted?.key), {change: 7, moving: true, lifted, unsettled: [], ...options});
};
const THERE = {change: 7, shift: 0, fades: null, wait: 0, move: 0, fade: 0};

test('the rows below one that leaves wait until it is gone, and one that comes fades in while they move', () => {
  const left = motions(rows('a', 'b', 'c'), rows('a', 'c'));
  assert.deepEqual([[...left.keys()], left.get('c').shift, left.get('c').wait, left.get('c').fades], [['c'], 80, leavingMotion(7).fade, null]);
  const came = motions(rows('a', 'c'), rows('a', 'b', 'c'));
  assert.deepEqual([came.get('c').shift, came.get('c').wait, came.get('b').shift, came.get('b').fades], [-80, 0, 0, 'in']);
  assert.ok([...left.values(), ...came.values()].every(motion => motion.change === 7 && motion.move > 0));
});

test('a row still on its way from the change before is at rest at once when the next one leaves it alone', () => {
  const next = motions(rows('a', 'b', 'c'), rows('a', 'b'), {unsettled: ['a', 'c']});
  assert.deepEqual(next.get('a'), THERE);
  assert.equal(motions(rows('a', 'b', 'c'), rows('b', 'c'), {unsettled: ['c']}).get('c').shift, 80, 'one it moves starts from where that change was taking it');
});

test('a lifted row whose card travels is in its new place at once, and the others move with the card', () => {
  const pinned = motions(rows('a', 'b', 'c'), rows('c', 'a', 'b'), {lifted: {key: 'c', travels: true}, unsettled: ['c']});
  assert.deepEqual([pinned.get('c'), pinned.get('a').shift, pinned.get('a').wait], [THERE, -80, 0]);
});

test('one whose card fades out where it is goes like any other: the others wait for that', () => {
  const pinned = motions(rows('a', 'b', 'c'), rows('c', 'a', 'b'), {lifted: {key: 'c', travels: false}});
  assert.deepEqual([pinned.get('a').wait, pinned.get('c').shift, pinned.get('c').fades], [LEAVE_MS, 0, 'in']);
});

test('under reduced motion nothing travels: rows step to their places once what leaves is gone, and what comes fades in then', () => {
  const still = motions(rows('a', 'b', 'c'), rows('c', 'a', 'b'), {moving: false, lifted: {key: 'c', travels: false}});
  assert.deepEqual([still.get('c').shift, still.get('c').fades, still.get('a').shift], [0, 'in', -80]);
  assert.ok([...still.values()].every(motion => motion.move === 0 && motion.wait === LEAVE_MS));
});

// As RowMotionView plays them, with the drawer's curve.
const ease = share => { let s = 0.5; for (let step = 0.25; step > 1e-6; step /= 2) s += 3 * (1 - s) ** 2 * s * 0.22 + 3 * (1 - s) * s ** 2 * 0.36 + s ** 3 < share ? step : -step; return 1 - (1 - s) ** 3; };
const share = (ms, of) => of <= 0 ? +(ms >= 0) : Math.min(1, Math.max(0, ms / of));
const played = ({shift, fades, wait, move, fade}, ms) => ({
  offset: ms < wait ? shift : shift * (1 - ease(share(ms - wait, move))),
  alpha: fades === 'in' ? share(ms - wait - move / 2, fade) : fades === 'out' ? 1 - share(ms, fade) : 1,
});

// Run all 400 randomized layouts with TAKU_MOTION_STRESS=1 bun test ./src/chat/listMotion.test.mjs
if (process.env.TAKU_MOTION_STRESS === '1') test('no two rows are ever drawn over each other, whatever becomes of the list', () => {
  let seed = 1;
  const random = n => { seed = seed * 48271 % 2147483647; return seed % n; };
  const PADDING = 12, keys = [...'abcdefgh'];
  for (let round = 0; round < 400; round++) {
    const some = () => { const left = [...keys]; return Array.from({length: random(9)}, () => left.splice(random(left.length), 1)[0]); };
    const geometry = list(random(300)), before = some(), after = round % 2 ? some() : [...before].sort(() => random(3) - 1);
    for (const key of keys) geometry.measured(key, 48 + random(40));
    const from = geometry.place(rows(...before), frame), to = geometry.place(rows(...after), frame), move = listMove(from, to);
    const plays = rowMotions(move, {change: 1, moving: round % 3 > 0, lifted: null, unsettled: []});
    const text = (key, top) => ({key, top: top + PADDING, bottom: top + geometry.height({key, height: 72}) - PADDING});
    for (let ms = 0; ms <= 600; ms += 8) {
      const drawn = [
        ...move.leaving.map(key => ({...text(key, from.tops.get(key)), alpha: played(leavingMotion(1), ms).alpha})),
        ...after.map(key => { const {offset, alpha} = played(plays.get(key) ?? THERE, ms); return {...text(key, to.tops.get(key) + offset), alpha}; }),
      ].filter(row => row.alpha > 0).sort((a, b) => a.top - b.top);
      for (let i = 1; i < drawn.length; i++) assert.ok(drawn[i].top >= drawn[i - 1].bottom, `${before} → ${after} at ${ms} ms: ${drawn[i].key} over ${drawn[i - 1].key}`);
    }
  }
});
