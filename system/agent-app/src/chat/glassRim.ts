/**
 * The Figma GLASS edge as Taku draws it (light −45°, intensity 0.8; measured on side task 1725:5528 /
 * 1725:5685 at 12×). The highlight follows where each part of the edge faces, not where it sits:
 * brightest where the outline faces the light (upper left), a weaker reflection opposite (lower
 * right), nothing on the two edges facing across it, and gone about 1 dp inside the edge. A straight
 * edge faces one way along its whole length, so the composer's top edge is evenly lit. Pure geometry,
 * free of React, for tests.
 */

/** White opacity where the outline faces the light, and the reflection opposite. */
export const GLASS_LIGHT = {lit: 0.3, far: 0.2} as const;
/**
 * The highlight's depth as bands from the edge inward ({inset} is each band's centre line, dp): full
 * at the edge, under half at 0.55 dp, nearly gone by 0.9 dp (12× render: 91 → 64 → 40 → body).
 */
export const RIM_BANDS = [
  {inset: 0.2, width: 0.4, share: 1},
  {inset: 0.55, width: 0.3, share: 0.45},
  {inset: 0.8, width: 0.2, share: 0.15},
] as const;
/** Light angle (degrees, counter-clockwise from the right, as Figma's −45° light falls from the upper left). */
const LIGHT = 135;
/**
 * An edge turned this far from the light (as a cosine) is dark: Figma keeps ~58 % at 45° and nothing
 * by 75°, so the light falls off linearly in the cosine above this floor.
 */
const DARK_BELOW = 0.3;
/** Each 90° corner is drawn in this many arcs, each shaded by the way its middle faces. */
const CORNER_STEPS = 18;
/** Thinner than this a segment is not drawn. */
const MIN_ALPHA = 0.004;

/** The rim's opacity where the outline's outward normal points at [normal] degrees. */
export function rimAlpha(normal: number): number {
  const facing = (deg: number) => Math.max(0, (Math.cos(deg * Math.PI / 180) - DARK_BELOW) / (1 - DARK_BELOW));
  return GLASS_LIGHT.lit * facing(normal - LIGHT) + GLASS_LIGHT.far * facing(normal - LIGHT - 180);
}

export type RimSegment = {d: string; alpha: number};

const n = (value: number) => Math.round(value * 1000) / 1000;

/**
 * The outline of a [width] × [height] shape with corner [radius], [inset] dp inside its edge, cut into
 * segments that each face one way: four straight edges (left out where the corners meet) and
 * eighteen arcs per corner. Each carries the rim's opacity for that facing, times [share].
 */
export function rimSegments(width: number, height: number, radius: number, inset: number, share = 1): RimSegment[] {
  if (!(width > 2 * inset) || !(height > 2 * inset)) return [];
  const r = Math.max(inset, Math.min(radius, width / 2, height / 2));
  const arc = r - inset;
  const out: RimSegment[] = [];
  const push = (d: string, normal: number) => {
    const alpha = rimAlpha(normal) * share;
    if (alpha >= MIN_ALPHA) out.push({d, alpha: n(alpha)});
  };
  // Straight edges: top (faces up, 90°), right (0°), bottom (270°), left (180°).
  if (width - 2 * r > 0.01) {
    push(`M${n(r)} ${n(inset)}H${n(width - r)}`, 90);
    push(`M${n(r)} ${n(height - inset)}H${n(width - r)}`, 270);
  }
  if (height - 2 * r > 0.01) {
    push(`M${n(width - inset)} ${n(r)}V${n(height - r)}`, 0);
    push(`M${n(inset)} ${n(r)}V${n(height - r)}`, 180);
  }
  if (arc <= 0) return out;
  // Corners as [centre x, centre y, first facing]: each sweeps 90° counter-clockwise in facing.
  const corners: [number, number, number][] = [[width - r, r, 0], [r, r, 90], [r, height - r, 180], [width - r, height - r, 270]];
  for (const [cx, cy, start] of corners) {
    for (let step = 0; step < CORNER_STEPS; step++) {
      const from = start + 90 * step / CORNER_STEPS, to = start + 90 * (step + 1) / CORNER_STEPS;
      const point = (deg: number) => `${n(cx + arc * Math.cos(deg * Math.PI / 180))} ${n(cy - arc * Math.sin(deg * Math.PI / 180))}`;
      // Screen y runs down, so a counter-clockwise turn in facing is sweep flag 0.
      push(`M${point(from)}A${n(arc)} ${n(arc)} 0 0 0 ${point(to)}`, (from + to) / 2);
    }
  }
  return out;
}
