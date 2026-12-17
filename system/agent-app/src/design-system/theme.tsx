import {createContext, useContext, useMemo, type ReactNode} from 'react';
import {useColorScheme, type TextStyle} from 'react-native';
import {colors, glass, opacity, radius, shadow, shape, size, space, text, type ColorScheme, type TakuColors, type TextStyleName} from '../../../design-system/generated/tokens';

export type Appearance = ColorScheme | 'system';

export interface TakuTheme {
  scheme: ColorScheme;
  colors: TakuColors;
  glass: (typeof glass)[ColorScheme];
}

const ThemeContext = createContext<Appearance>('system');

/**
 * Sets the appearance for everything below it. `system` (the default, also without a provider)
 * follows the device's light or dark setting; `light` or `dark` pins one, e.g. for a surface that
 * is always dark.
 */
export function TakuThemeProvider({appearance = 'system', children}: {appearance?: Appearance; children: ReactNode}) {
  return <ThemeContext.Provider value={appearance}>{children}</ThemeContext.Provider>;
}

/** The current appearance's semantic colors and glass recipe. */
export function useTakuTheme(): TakuTheme {
  const appearance = useContext(ThemeContext);
  const system = useColorScheme();
  const scheme: ColorScheme = appearance === 'system' ? (system === 'dark' ? 'dark' : 'light') : appearance;
  return useMemo(() => ({scheme, colors: colors[scheme], glass: glass[scheme]}), [scheme]);
}

const CJK = /[\u2E80-\u2FDF\u3000-\u303F\u3040-\u30FF\u3400-\u4DBF\u4E00-\u9FFF\uF900-\uFAFF\uFF00-\uFFEF]/;

/** Whether [value] has Chinese, Japanese or full-width characters, which the Latin faces lack. */
export const containsCjk = (value: string): boolean => CJK.test(value);

/**
 * A design-system text style as a React Native style. CJK text uses Noto Sans SC at the same
 * size and line height (Medium for weights above 400) without the Latin tracking.
 */
export function textStyle(name: TextStyleName, cjk = false): TextStyle {
  const [group, step] = name.split('/') as [keyof typeof text, string];
  const style = (text[group] as Record<string, TextStyle & {fontFamily: string}>)[step];
  if (!style) throw new Error(`Unknown Taku text style: ${name}`);
  if (!cjk) return {...style, includeFontPadding: false};
  const medium = style.fontFamily !== 'TakuBody' && style.fontFamily !== 'TakuDisplay' && style.fontFamily !== 'TakuCode';
  return {...style, fontFamily: medium ? 'TakuChineseMedium' : 'TakuChinese', letterSpacing: 0, includeFontPadding: false};
}

export {colors, glass, opacity, radius, shadow, shape, size, space, text};
export type {ColorScheme, TakuColors, TextStyleName};
