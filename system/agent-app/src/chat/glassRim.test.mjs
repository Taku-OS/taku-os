import test from 'node:test';
import assert from 'node:assert/strict';
import {GLASS_LIGHT, RIM_BANDS, rimAlpha, rimSegments} from './glassRim.ts';

test('the rim is lit where the edge faces the upper-left light, weaker opposite, dark across it', () => {
  assert.equal(Math.round(rimAlpha(135) * 100), Math.round(GLASS_LIGHT.lit * 100));
  assert.equal(Math.round(rimAlpha(315) * 100), Math.round(GLASS_LIGHT.far * 100));
  assert.ok(rimAlpha(45) < 1e-9 && rimAlpha(225) < 1e-9);
  // An edge 45° off the light, like the composer's straight top, keeps a bit over half (12× render: ~0.58).
  assert.ok(rimAlpha(90) / GLASS_LIGHT.lit > 0.5 && rimAlpha(90) / GLASS_LIGHT.lit < 0.65);
  assert.ok(Math.abs(rimAlpha(90) / GLASS_LIGHT.lit - rimAlpha(270) / GLASS_LIGHT.far) < 1e-9);
  // 75° from the light is dark already, as in the render (no glow beside the dark diagonal).
  assert.ok(rimAlpha(135 + 75) < 1e-9 && rimAlpha(135 - 75) < 1e-9);
});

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
