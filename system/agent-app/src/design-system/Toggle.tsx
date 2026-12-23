import {Pressable, View, type StyleProp, type ViewStyle} from 'react-native';
import {hitSlopFor} from './Button';
import {opacity, radius, size, space, useTakuTheme} from './theme';

export type ToggleSize = keyof typeof size.toggle;

export interface ToggleProps {
  value: boolean;
  onValueChange?: (value: boolean) => void;
  size?: ToggleSize;
  disabled?: boolean;
  /** Required when the toggle is not inside a labelled row. */
  accessibilityLabel?: string;
  style?: StyleProp<ViewStyle>;
}

/** The settings switch: brand track with a solid thumb when on, separator track with a background thumb when off. */
export function Toggle({value, onValueChange, size: toggleSize = 'medium', disabled = false, accessibilityLabel, style}: ToggleProps) {
  const {colors} = useTakuTheme();
  const metrics = size.toggle[toggleSize];
  return (
    <Pressable onPress={() => onValueChange?.(!value)} disabled={disabled} accessibilityRole="switch" accessibilityLabel={accessibilityLabel}
      accessibilityState={{checked: value, disabled}} hitSlop={{top: hitSlopFor(metrics.height), bottom: hitSlopFor(metrics.height), left: 8, right: 8}}
      style={[{width: metrics.width, height: metrics.height, borderRadius: radius.full, padding: space.tight,
        backgroundColor: value ? colors.accents.brand : colors.separators.default,
        alignItems: value ? 'flex-end' : 'flex-start', justifyContent: 'center',
        opacity: disabled ? opacity.toggleDisabled : 1}, style]}>
      <View style={{width: metrics.thumb, height: metrics.thumb, borderRadius: radius.full,
        backgroundColor: value ? colors.labels.solid : colors.backgrounds.primary}} />
    </Pressable>
  );
}
