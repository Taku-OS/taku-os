/**
 * Figma corner smoothing as an SVG path: the same squircle as the Android renderer
 * (system/design-system/android/glass/.../SmoothCorners.kt). Each corner is a cubic out of the
 * straight edge, a circular arc of the corner radius through 90° × (1 − smoothing) and the mirrored
 * cubic into the next edge. Where a side is too short, smoothing shrinks, so a pill stays round.
 */
export interface SmoothCorner {
  /** The arc's radius: the corner radius, at most half the shorter side. */
  radius: number;
  /** How far from the corner, along each edge, the curve leaves the straight line. */
  extent: number;
  a: number;
  b: number;
  c: number;
  d: number;
  /** The arc's sweep in degrees: 90 without smoothing. */
  arcSweep: number;
  /** The smoothing actually applied after fitting the shape. */
  smoothing: number;
}

const rad = (degrees: number) => (degrees * Math.PI) / 180;

export function smoothCorner(width: number, height: number, radius: number, smoothing: number): SmoothCorner {
  const budget = Math.max(Math.min(width, height) / 2, 0);
  const r = Math.min(Math.max(radius, 0), budget);
  if (r <= 0) return {radius: 0, extent: 0, a: 0, b: 0, c: 0, d: 0, arcSweep: 90, smoothing: 0};
  const s = Math.max(0, Math.min(Math.min(Math.max(smoothing, 0), 1), budget / r - 1));
  const p = Math.min((1 + s) * r, budget);
  const arcSweep = 90 * (1 - s);
  const arcSection = Math.sin(rad(arcSweep / 2)) * r * Math.SQRT2;
  const alpha = (90 - arcSweep) / 2;
  const p3ToP4 = r * Math.tan(rad(alpha / 2));
  const beta = 45 * s;
  const c = p3ToP4 * Math.cos(rad(beta));
  const d = c * Math.tan(rad(beta));
  const b = (p - arcSection - c - d) / 3;
  return {radius: r, extent: p, a: 2 * b, b, c, d, arcSweep, smoothing: s};
}

const n = (value: number) => Number(value.toFixed(3));

/**
 * The outline of a `width` × `height` rectangle with smoothed corners of `radius`, inset by
 * `inset` on every side (a stroke of width w drawn inside the edge uses inset w / 2).
 */
export function smoothRectPath(width: number, height: number, radius: number, smoothing: number, inset = 0): string {
  const left = inset, top = inset, right = width - inset, bottom = height - inset;
  if (right <= left || bottom <= top) return '';
  const k = smoothCorner(right - left, bottom - top, Math.max(radius - inset, 0), smoothing);
  if (k.radius <= 0) return `M${n(left)} ${n(top)}H${n(right)}V${n(bottom)}H${n(left)}Z`;
  const {extent: p, a, b, c, d, radius: r} = k;
  const arc = (x: number, y: number) => `A${n(r)} ${n(r)} 0 0 1 ${n(x)} ${n(y)}`;
  const cubic = (...points: number[]) => `C${points.map(n).join(' ')}`;
  return [
    `M${n(left + p)} ${n(top)}`, `L${n(right - p)} ${n(top)}`,
    cubic(right - p + a, top, right - p + a + b, top, right - p + a + b + c, top + d),
    arc(right - d, top + p - a - b - c),
    cubic(right, top + p - a - b, right, top + p - a, right, top + p),
    `L${n(right)} ${n(bottom - p)}`,
    cubic(right, bottom - p + a, right, bottom - p + a + b, right - d, bottom - p + a + b + c),
    arc(right - p + a + b + c, bottom - d),
    cubic(right - p + a + b, bottom, right - p + a, bottom, right - p, bottom),
    `L${n(left + p)} ${n(bottom)}`,
    cubic(left + p - a, bottom, left + p - a - b, bottom, left + p - a - b - c, bottom - d),
    arc(left + d, bottom - p + a + b + c),
    cubic(left, bottom - p + a + b, left, bottom - p + a, left, bottom - p),
    `L${n(left)} ${n(top + p)}`,
    cubic(left, top + p - a, left, top + p - a - b, left + d, top + p - a - b - c),
    arc(left + p - a - b - c, top + d),
    cubic(left + p - a - b, top, left + p - a, top, left + p, top),
    'Z',
  ].join('');
}
