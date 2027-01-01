/**
 * The wash that lets text be read on a photograph, for `TakuCoverText`. Nothing here draws or knows a component,
 * so it can be tested by itself.
 */

/** How far white text has to stand from what is behind it: WCAG AA for normal text, which the design asks of the large title too. */
export const COVER_CONTRAST = 4.5;
/** How much of the wash there is where the text begins and at the lower edge, unless the picture needs more. */
export const COVER_WASH = { text: 0.4, end: 0.62 };
/** Deeper than this a wash is a flat footer, and the picture below the text is gone. */
const DEEPEST = { text: 0.86, end: 0.94 };
/** Darker than this a color has no hue left to keep. */
const DARKEST = 0.06;
/** A picture nothing is known of is taken for a light one. */
const UNKNOWN: Rgb = [191, 191, 191];

export type Rgb = [number, number, number];

export interface CoverWash {
  /** Six digits, the picture's hue. */
  color: string;
  /** Its share where the text begins, from 0 to 1, and at the lower edge. */
  text: number;
  end: number;
}

/** The color "#7A5C3E" or "7a5c3e" names; nothing for anything else. */
export function shadeOf(shade: unknown): Rgb | undefined {
  const digits = typeof shade === "string" ? /^#?([0-9a-f]{6})$/i.exec(shade.trim())?.[1] : undefined;
  return digits ? [0, 2, 4].map((at) => parseInt(digits.slice(at, at + 2), 16)) as Rgb : undefined;
}

const hex = (color: Rgb) => `#${color.map((part) => Math.round(part).toString(16).padStart(2, "0")).join("")}`;

/** WCAG's relative luminance. */
export function luminance(color: Rgb): number {
  const [red, green, blue] = color.map((part) => {
    const share = part / 255;
    return share <= 0.04045 ? share / 12.92 : ((share + 0.055) / 1.055) ** 2.4;
  }) as Rgb;
  return 0.2126 * red + 0.7152 * green + 0.0722 * blue;
}

/** How far white text stands from [ground], from 1 to 21. */
export const onWhite = (ground: Rgb): number => 1.05 / (luminance(ground) + 0.05);

/** [over] at [alpha] on [under], as the screen blends them. */
export const blend = (over: Rgb, under: Rgb, alpha: number): Rgb => over.map((part, at) => part * alpha + under[at]! * (1 - alpha)) as Rgb;

/** Hue in turns, saturation and lightness from 0 to 1. */
export function hsl([red, green, blue]: Rgb): [number, number, number] {
  const [r, g, b] = [red / 255, green / 255, blue / 255];
  const [most, least] = [Math.max(r, g, b), Math.min(r, g, b)];
  const lightness = (most + least) / 2;
  const spread = most - least;
  if (spread === 0) return [0, 0, lightness];
  const saturation = spread / (1 - Math.abs(2 * lightness - 1));
  const hue = most === r ? ((g - b) / spread + 6) % 6 : most === g ? (b - r) / spread + 2 : (r - g) / spread + 4;
  return [hue / 6, saturation, lightness];
}

function rgb(hue: number, saturation: number, lightness: number): Rgb {
  const chroma = (1 - Math.abs(2 * lightness - 1)) * saturation;
  const part = (shift: number) => {
    const k = (shift + hue * 12) % 12;
    return (lightness - (chroma / 2) * Math.max(-1, Math.min(k - 3, 9 - k, 1))) * 255;
  };
  return [part(0), part(8), part(4)];
}

/**
 * The wash for a picture whose representative color is [shade]. It keeps the picture's hue and is no lighter than
 * the picture. It is made darker before there is more of it, and of both only as much as white text needs where it
 * begins, on the picture's own color. The photo itself may differ from this estimate.
 */
export function coverWash(shade: unknown, sampled?: unknown): CoverWash {
  const custom = shadeOf(shade);
  const photo = shadeOf(sampled);
  if (!custom && photo) {
    // Keep the original gradient strength. Only the caption shader decides
    // whether the photo needs extra dimming, independently of this tint.
    // Scale all channels together: a near-white cream must stay nearly neutral.
    const lightness = (Math.max(...photo) + Math.min(...photo)) / 2;
    const scale = lightness > 102 ? 102 / lightness : 1;
    return { color: hex(photo.map((channel) => channel * scale) as Rgb), ...COVER_WASH };
  }
  const picture = custom ?? UNKNOWN;
  const [hue, saturation, lightness] = hsl(picture);
  // In hundredths, so that what is found is what is said: the wash is made of whole steps of both.
  const [lightest, deepest] = [Math.round(Math.min(lightness, 0.5) * 100), Math.round(DEEPEST.text * 100)];
  const darkest = Math.min(lightest, Math.round(DARKEST * 100));
  for (let text = Math.round(COVER_WASH.text * 100); ; text += 2) {
    for (let light = lightest; light >= darkest; light--) {
      const wash = rgb(hue, saturation, light / 100).map(Math.round) as Rgb;
      if (onWhite(blend(wash, picture, text / 100)) >= COVER_CONTRAST || (light === darkest && text >= deepest)) {
        return { color: hex(wash), text: text / 100, end: Math.min(Math.round(DEEPEST.end * 100), text + Math.round((COVER_WASH.end - COVER_WASH.text) * 100)) / 100 };
      }
    }
  }
}

// Extra opacity under the original wash, only for an exceptionally bright caption.
// A light shade can already give the picture enough contrast on its own.
export function brightCoverDim(wash: CoverWash): number {
  const tint = shadeOf(wash.color)!;
  for (let percent = 0; percent < 100; percent++) {
    const level = 255 * (1 - percent / 100);
    if (onWhite(blend(tint, [level, level, level], wash.text)) >= COVER_CONTRAST) return percent / 100;
  }
  return 1;
}

// One decision for the entire caption. Sample the blurred photograph before tinting,
// so an isolated highlight or an inaccurate shade cannot flatten an ordinary photo.
export const COVER_EFFECT = `
struct Uniforms { start: f32, caption: f32, dim: f32, }
fn rowLight(y: f32) -> f32 {
  let row = sample_content(vec2f(0.15, y)).rgb + sample_content(vec2f(0.5, y)).rgb + sample_content(vec2f(0.85, y)).rgb;
  return dot(row / 3.0, vec3f(0.2126, 0.7152, 0.0722));
}
fn shade(uv: vec2f) -> vec4f {
  let photo = sample_content(uv);
  if (uv.y <= uniforms.start || uniforms.dim == 0.0) { return photo; }
  let top = rowLight(mix(uniforms.caption, 1.0, 0.25));
  let bottom = rowLight(mix(uniforms.caption, 1.0, 0.75));
  let bright = smoothstep(0.88, 0.96, (top + bottom) / 2.0);
  if (bright == 0.0) { return photo; }
  let ramp = smoothstep(uniforms.start, max(uniforms.start + 0.001, uniforms.caption), uv.y);
  return vec4f(photo.rgb * (1.0 - uniforms.dim * bright * ramp), photo.a);
}
`;
