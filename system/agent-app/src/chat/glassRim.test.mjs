import test from 'node:test';
import assert from 'node:assert/strict';
import {RIM_BANDS, rimSegments} from './glassRim.ts';

test('a pill lights each straight edge evenly and draws its round ends in facing arcs', () => {
  const segments = rimSegments(380, 64, 32, 0.25);
  const straight = segments.filter(segment => !segment.d.includes('A'));
  assert.deepEqual(straight.map(segment => segment.d), ['M32 0.25H348', 'M32 63.75H348'], 'top and bottom only: the ends are all curve');
  assert.ok(straight[0].alpha > straight[1].alpha, 'the top faces nearer the light than the bottom');
  const arcs = segments.filter(segment => segment.d.includes('A'));
  assert.ok(arcs.length > 0 && arcs.length < 72, 'arcs facing away from the light are left out');
  assert.ok(Math.max(...arcs.map(arc => arc.alpha)) > straight[0].alpha, 'the upper-left curve is the brightest part');
});

test('a 40 dp circle is all corner; the deeper bands keep their share', () => {
  const [edge, deeper] = RIM_BANDS;
  const outer = rimSegments(40, 40, 20, edge.inset), inner = rimSegments(40, 40, 20, deeper.inset, deeper.share);
  assert.ok(outer.every(segment => segment.d.includes('A')));
  assert.equal(outer.length, inner.length);
  outer.forEach((segment, index) => assert.ok(Math.abs(inner[index].alpha - segment.alpha * deeper.share) < 0.002));
  assert.ok(RIM_BANDS.every((band, index) => index === 0 || band.share < RIM_BANDS[index - 1].share), 'the light fades inward');
  assert.deepEqual(rimSegments(0, 40, 20, 0.25), []);
});
