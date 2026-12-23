import {Text as NativeText, type TextProps} from 'react-native';
import {containsCjk, textStyle, useTakuTheme, type TakuColors, type TextStyleName} from './theme';

export type LabelColor = keyof Omit<TakuColors['labels'], 'inverse'>;

export interface TakuTextProps extends TextProps {
  /** A design-system text style, named like Figma: `body/16`, `label/16-tall`, `emphasis/24`. */
  variant?: TextStyleName;
  /** A label role, or any color; defaults to `primary`. */
  color?: LabelColor | (string & {});
}

/**
 * Text in a design-system style and label color. Chinese, Japanese and full-width strings switch
 * to Noto Sans SC at the same size and line height.
 */
export function TakuText({variant = 'body/16', color = 'primary', style, children, ...props}: TakuTextProps) {
  const {colors} = useTakuTheme();
  const plain = (Array.isArray(children) ? children : [children]).filter((part) => typeof part === 'string' || typeof part === 'number').join('');
  const cjk = containsCjk(plain);
  const resolved = (colors.labels as Record<string, unknown>)[color];
  return (
    <NativeText {...props} style={[textStyle(variant, cjk), {color: typeof resolved === 'string' ? resolved : color}, style]}>
      {children}
    </NativeText>
  );
}
