/** Color arithmetic for design-system fills. Pure, so tests and every platform share it. */
const RGBA = /^rgba?\(\s*([\d.]+)\s*,\s*([\d.]+)\s*,\s*([\d.]+)\s*(?:,\s*([\d.]+)\s*)?\)$/;

export function parseColor(color: string): [number, number, number, number] {
  if (color === 'transparent') return [0, 0, 0, 0];
  const rgba = RGBA.exec(color);
  if (rgba) return [Number(rgba[1]), Number(rgba[2]), Number(rgba[3]), rgba[4] === undefined ? 1 : Number(rgba[4])];
  const hex = /^#([0-9a-f]{6})([0-9a-f]{2})?$/i.exec(color);
  if (hex) {
    const value = parseInt(hex[1], 16);
    return [value >> 16, (value >> 8) & 255, value & 255, hex[2] ? parseInt(hex[2], 16) / 255 : 1];
  }
  throw new Error(`Unsupported color: ${color}`);
}

/** [top] drawn over [bottom] (source-over) as one color, for fills Figma stacks under one effect. */
export function overColor(top: string, bottom: string): string {
  const [tr, tg, tb, ta] = parseColor(top);
  const [br, bg, bb, ba] = parseColor(bottom);
  const a = ta + ba * (1 - ta);
  if (a <= 0) return 'rgba(0, 0, 0, 0)';
  const mix = (t: number, b: number) => Math.round((t * ta + b * ba * (1 - ta)) / a);
  return `rgba(${mix(tr, br)}, ${mix(tg, bg)}, ${mix(tb, bb)}, ${Number(a.toFixed(4))})`;
}
