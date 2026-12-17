import test from 'node:test';
import assert from 'node:assert/strict';
import {smoothCorner, smoothRectPath} from './smoothCorners.ts';
import {overColor, parseColor} from './color.ts';

const near = (actual, expected, message) => assert.ok(Math.abs(actual - expected) < 0.01, `${message}: ${actual} != ${expected}`);

test('60% smoothing on a card matches the Kotlin geometry (SmoothCornersCheck)', () => {
  const card = smoothCorner(240, 168, 24, 0.6);
  near(card.extent, 38.4, 'extent');
  near(card.arcSweep, 36, 'arc sweep');
  const plain = smoothCorner(240, 168, 24, 0);
  near(plain.extent, 24, 'no smoothing keeps the radius');
  near(plain.a + plain.b + plain.c + plain.d, 0, 'no smoothing has no easing');
  const pill = smoothCorner(120, 40, 9999, 0.6);
  near(pill.radius, 20, 'pill radius');
  near(pill.smoothing, 0, 'a pill has no room to smooth');
  const tight = smoothCorner(100, 56, 24, 0.6);
  near(tight.extent, 28, 'a short side caps the extent');
  assert.ok(tight.smoothing < 0.6, 'and shrinks the smoothing');
});

test('the SVG outline is closed and its arcs end where the next cubic begins', () => {
  for (const [w, h, r] of [[240, 168, 24], [332, 152, 40], [40, 40, 9999], [300, 56, 16]]) {
    const d = smoothRectPath(w, h, r, 0.6);
    assert.match(d, /^M/);
    assert.match(d, /Z$/);
    const k = smoothCorner(w, h, r, 0.6);
    assert.equal(d.match(/A/g).length, 4, 'four corner arcs');
    // The first arc ends at (w - d, p - a - b - c) as SmoothCorners.kt computes from the angle.
    const end = (-45 + k.arcSweep / 2) * Math.PI / 180;
    const x = w - k.radius + k.radius * Math.cos(end), y = k.radius + k.radius * Math.sin(end);
    const arc = /A[\d.]+ [\d.]+ 0 0 1 ([\d.]+) ([\d.]+)/.exec(d);
    near(Number(arc[1]), x, 'arc end x');
    near(Number(arc[2]), y, 'arc end y');
  }
  assert.equal(smoothRectPath(0, 10, 4, 0.6), '');
  assert.equal(smoothRectPath(10, 10, 0, 0.6), 'M0 0H10V10H0Z');
});

test('an inset outline is a stroke drawn inside the edge', () => {
  assert.match(smoothRectPath(100, 60, 0, 0.6, 0.5), /^M0.5 0.5H99.5V59.5H0.5Z$/);
});

test('stacked fills compose like Figma layers', () => {
  assert.deepEqual(parseColor('rgba(255, 255, 255, 0.64)'), [255, 255, 255, 0.64]);
  assert.deepEqual(parseColor('#1B1B1BCC'), [27, 27, 27, 0.8]);
  assert.equal(overColor('rgba(255, 255, 255, 0.5)', 'rgba(0, 0, 0, 0.5)'), 'rgba(170, 170, 170, 0.75)');
  assert.equal(overColor('transparent', 'rgba(10, 20, 30, 1)'), 'rgba(10, 20, 30, 1)');
  assert.equal(overColor('transparent', 'transparent'), 'rgba(0, 0, 0, 0)');
});
