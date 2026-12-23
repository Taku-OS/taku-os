import type {TextStyle} from 'react-native';
import {colors as design, palette} from '../../../design-system/generated/tokens';
import {getChatAppearance, themed} from '../chat/chatTheme';

// App roles read from the shared design system (system/design-system), light appearance. Each
// role keeps the value it had under the previous handoff; dark appearance and the move to the
// library's components follow screen by screen.
const light = design.light;
export const colors = {
  page: light.backgrounds.secondary, surface: light.backgrounds.primary, ink: light.labels.solid,
  secondary: light.labels.tertiary, muted: light.labels.quaternary, border: light.separators.default,
  subtle: light.fills.tagBackground, control: light.fills.controlBackground,
  brand: light.accents.brand, white: palette.neutral['0'],
  attention: light.status.low, successDot: light.status.positive, overlay: light.overlays.scrimSubtle,
  // The Lift accents, error tints and strong success have no design-system role: app style variables.
  sage: '#C4DFCB', peach: '#F3CEB9', lavender: '#D8D5F1', mist: '#C5DCEF', rose: '#F0C9CF', sand: '#ECE5CF',
  error: '#CC2A4A', errorSurface: 'rgba(204,42,74,.08)', success: '#36A246',
  // The previous switch drawing's off track; the library's Toggle uses separators.default.
  switchOff: palette.black.a16,
};
export const layout = {gutter: 16, gap: 12, touch: 48, glyph: 20, radius: 16, buttonRadius: 6};
export type TypeRole = 'heading' | 'context' | 'body' | 'label' | 'meta' | 'caption';
export function typography(role: TypeRole = 'body', chinese = false): TextStyle {
  const size = {heading: 24, context: 18, body: 16, label: 16, meta: 14, caption: 12}[role];
  const base = {color: colors.ink, includeFontPadding: false, letterSpacing: chinese ? 0 : -size / 100};
  const font = chinese ? 'TakuChinese' : 'TakuBody';
  const medium = chinese ? 'TakuChineseMedium' : 'TakuBodyMedium';
  switch (role) {
    case 'heading': return {...base, fontFamily: chinese ? font : 'TakuDisplay', fontSize: 24, lineHeight: chinese ? 31.2 : 25.2};
    case 'context': return {...base, fontFamily: medium, fontSize: 18, lineHeight: 27.9};
    case 'label': return {...base, fontFamily: medium, fontSize: 16, lineHeight: 24};
    case 'meta': return {...base, fontFamily: font, fontSize: 14, lineHeight: 19.88};
    case 'caption': return {...base, fontFamily: font, fontSize: 12, lineHeight: 15.6};
    default: return {...base, fontFamily: font, fontSize: 16, lineHeight: 24};
  }
}
export const containsChinese = (text: string): boolean => /[\u3400-\u9fff]/.test(text);

/**
 * [colors]' roles in the app's appearance (Settings › Appearance › Theme, the chat's), for screens
 * opened from Settings that keep their own layout: the same names, design-system values in light
 * and dark. Read it at render time or through `themed(...)` style sheets.
 */
export const appColors: Record<keyof typeof colors, string> = themed<Record<keyof typeof colors, string>>(() => {
  if (getChatAppearance() === 'light') return colors;
  const dark = design.dark;
  return {
    ...colors,
    page: dark.backgrounds.primary, surface: dark.backgrounds.secondary, ink: dark.labels.solid,
    secondary: dark.labels.tertiary, muted: dark.labels.quaternary, border: dark.separators.default,
    subtle: dark.fills.tagBackground, control: dark.fills.controlBackground, overlay: dark.overlays.scrim,
    sage: 'rgba(196,223,203,.24)', peach: 'rgba(243,206,185,.24)', lavender: 'rgba(216,213,241,.24)', mist: 'rgba(197,220,239,.2)',
    rose: 'rgba(240,201,207,.24)', sand: 'rgba(236,229,207,.2)', error: dark.accents.red, errorSurface: 'rgba(241,78,66,.14)',
    switchOff: palette.white.a16,
  };
});

/** [typography] with the text color of [appColors]. */
export function appTypography(role: TypeRole = 'body', chinese = false): TextStyle {
  return {...typography(role, chinese), color: appColors.ink};
}
