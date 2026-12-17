import {View} from 'react-native';
import Svg, {G, Path} from 'react-native-svg';
import {iconGlyphs, type IconName} from '../../../design-system/generated/icons';
import {useTakuTheme} from './theme';

export type {IconName};

export interface TakuIconProps {
  name: IconName;
  /** Rendered size; the glyph is drawn on a 24 grid and scales. Components use 14-24. */
  size?: number;
  /** Glyph color; defaults to the theme's primary icon color (Icon Context: Default). */
  color?: string;
  accessibilityLabel?: string;
}

/** A design-system glyph. Icons are monochrome: color them with an icon or label role, never per path. */
export function TakuIcon({name, size = 24, color, accessibilityLabel}: TakuIconProps) {
  const {colors} = useTakuTheme();
  const glyph = iconGlyphs[name];
  const fill = color ?? colors.icons.primary;
  // Accessibility belongs on a View: react-native-svg passes unknown props to the web DOM.
  return (
    <View accessible={!!accessibilityLabel} accessibilityLabel={accessibilityLabel} accessibilityRole={accessibilityLabel ? 'image' : undefined}
      importantForAccessibility={accessibilityLabel ? 'yes' : 'no-hide-descendants'} accessibilityElementsHidden={!accessibilityLabel}>
      <Svg width={size} height={size} viewBox="0 0 24 24">
        <G transform={`translate(${glyph.translate[0]} ${glyph.translate[1]})`}>
          {glyph.paths.map((path, index) => (
            <Path key={index} d={path.d} fill={fill} fillRule={'evenOdd' in path ? 'evenodd' : 'nonzero'} />
          ))}
        </G>
      </Svg>
    </View>
  );
}
